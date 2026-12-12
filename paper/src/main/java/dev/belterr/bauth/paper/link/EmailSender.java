package dev.belterr.bauth.paper.link;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Sends plain-text emails through an SMTP server, on its own thread: a slow mail server must never
 * hold up the database thread or a login.
 */
public final class EmailSender implements AutoCloseable {

    /** How the connection to the SMTP server is protected. */
    public enum Security {
        /** No encryption: only for a server on the same machine or network. */
        NONE,
        /** Plain connection upgraded with STARTTLS, which is required (usually port 587). */
        STARTTLS,
        /** TLS from the start (usually port 465). */
        SSL;

        public static Security parse(String text) {
            return switch (text.toLowerCase(Locale.ROOT)) {
                case "none" -> NONE;
                case "starttls" -> STARTTLS;
                case "ssl", "tls" -> SSL;
                default -> throw new IllegalArgumentException(
                        "email.security must be none, starttls or ssl, not '" + text + "'");
            };
        }
    }

    /**
     * @param username empty to send without logging in
     * @param from sender, for example {@code "My Server <no-reply@example.com>"}
     */
    public record Settings(String host, int port, Security security, String username, String password, String from) {
    }

    private static final String TIMEOUT_MILLIS = "10000";

    private final Settings settings;
    private final InternetAddress from;
    private final ExecutorService executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(100), runnable -> {
                Thread thread = new Thread(runnable, "bAuth-Mail");
                thread.setDaemon(true);
                return thread;
            });

    /** @throws IllegalArgumentException if the sender address is not valid */
    public EmailSender(Settings settings) {
        this.settings = settings;
        try {
            this.from = new InternetAddress(settings.from(), true);
        } catch (MessagingException e) {
            throw new IllegalArgumentException("email.from is not a valid address: " + settings.from(), e);
        }
    }

    /** Completes when the SMTP server accepted the message; fails if it did not. */
    public CompletableFuture<Void> send(String to, String subject, String body) {
        if (to.indexOf('\r') >= 0 || to.indexOf('\n') >= 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Line break in the address"));
        }
        try {
            return CompletableFuture.runAsync(() -> deliver(to, subject, body), executor);
        } catch (RejectedExecutionException e) {
            return CompletableFuture.failedFuture(new IllegalStateException("Too many emails waiting", e));
        }
    }

    private void deliver(String to, String subject, String body) {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        // Jakarta Mail finds its providers through the context class loader; inside a plugin that
        // must be the plugin's own, which also sees the libraries Paper downloaded for it.
        thread.setContextClassLoader(EmailSender.class.getClassLoader());
        try {
            MimeMessage message = new MimeMessage(session());
            message.setFrom(from);
            message.setRecipient(Message.RecipientType.TO, new InternetAddress(to, true));
            message.setSubject(subject, "UTF-8");
            message.setText(body, "UTF-8");
            Transport.send(message);
        } catch (MessagingException e) {
            throw new IllegalStateException("The SMTP server did not accept the email: " + e.getMessage(), e);
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    private Session session() {
        Properties properties = new Properties();
        boolean ssl = settings.security() == Security.SSL;
        String protocol = ssl ? "smtps" : "smtp";
        properties.setProperty("mail.transport.protocol", protocol);
        String prefix = "mail." + protocol + ".";
        properties.setProperty(prefix + "host", settings.host());
        properties.setProperty(prefix + "port", Integer.toString(settings.port()));
        properties.setProperty(prefix + "connectiontimeout", TIMEOUT_MILLIS);
        properties.setProperty(prefix + "timeout", TIMEOUT_MILLIS);
        properties.setProperty(prefix + "writetimeout", TIMEOUT_MILLIS);
        boolean login = !settings.username().isEmpty();
        properties.setProperty(prefix + "auth", Boolean.toString(login));
        if (settings.security() == Security.STARTTLS) {
            properties.setProperty(prefix + "starttls.enable", "true");
            // Never fall back to sending the password and the codes in the clear.
            properties.setProperty(prefix + "starttls.required", "true");
        }
        if (settings.security() != Security.NONE) {
            properties.setProperty(prefix + "ssl.checkserveridentity", "true");
        }
        Authenticator authenticator = login ? new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(settings.username(), settings.password());
            }
        } : null;
        return Session.getInstance(properties, authenticator);
    }

    @Override
    public void close() {
        executor.shutdown();
    }
}
