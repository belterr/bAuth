package dev.belterr.bauth.paper.link;

import dev.belterr.bauth.core.auth.CodePurpose;
import dev.belterr.bauth.core.auth.CodeSender;
import dev.belterr.bauth.core.auth.LinkChannel;
import dev.belterr.bauth.core.security.SentCodes;
import dev.belterr.bauth.paper.config.Messages;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.slf4j.Logger;

/** Sends codes by email or Discord, with the texts of the language file. */
public final class LinkSender implements CodeSender {

    /** {@code null} when email is off. */
    private final EmailSender email;
    /** {@code null} when Discord is off. */
    private final DiscordClient discord;
    private final Messages messages;
    private final String server;
    private final Logger logger;

    public LinkSender(EmailSender email, DiscordClient discord, Messages messages, String server, Logger logger) {
        this.email = email;
        this.discord = discord;
        this.messages = messages;
        this.server = server;
        this.logger = logger;
    }

    @Override
    public boolean supports(LinkChannel channel) {
        return channel == LinkChannel.EMAIL ? email != null : discord != null;
    }

    @Override
    public CompletableFuture<Void> send(LinkChannel channel, String target, String accountName, String code,
            CodePurpose purpose) {
        String kind = purpose.name().toLowerCase(Locale.ROOT);
        var placeholders = new net.kyori.adventure.text.minimessage.tag.resolver.TagResolver[] {
            Placeholder.unparsed("name", accountName),
            Placeholder.unparsed("code", code),
            Placeholder.unparsed("server", server),
            Placeholder.unparsed("minutes", Long.toString(SentCodes.VALID.toMinutes()))
        };
        CompletableFuture<Void> sent = channel == LinkChannel.EMAIL
                ? email.send(target, messages.plain("email.subject-" + kind, placeholders),
                        messages.plain("email.body-" + kind, placeholders))
                : discord.sendDirectMessage(target, messages.plain("discord.message-" + kind, placeholders));
        // Neither the code nor the address goes to the log.
        return sent.whenComplete((ignored, failure) -> {
            if (failure != null) {
                logger.warn("Could not send a code to {} by {}: {}", accountName,
                        channel.name().toLowerCase(Locale.ROOT), withoutAddresses(failure));
            }
        });
    }

    /** The reason of a failure, without email addresses (mail servers often repeat them). */
    static String withoutAddresses(Throwable failure) {
        Throwable cause = failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null
                ? failure.getCause() : failure;
        // The message alone when there is one: the plugin's own failures explain themselves.
        String text = cause.getMessage() == null || cause.getMessage().isBlank()
                ? cause.getClass().getSimpleName() : cause.getMessage();
        return text.replaceAll("[^\\s<>\"',;:/]+@[^\\s<>\"',;/]+\\.[^\\s<>\"',;/]+", "<address>");
    }
}
