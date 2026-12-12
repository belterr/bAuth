package dev.belterr.bauth.core.network;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Short-lived messages signed with the network key (HMAC-SHA256), between the bAuth proxy plugin
 * and the bAuth backends. Each one names the player it is about, when it was made and a random
 * nonce, so it cannot be moved to another player and a backend can refuse to see it twice.
 *
 * <p>No dependencies on Paper or Velocity: both sides use this class.
 */
public final class NetworkTokens {

    /** What a token says. */
    public enum Purpose {
        /** Proxy to backend: this player already logged in on the network. */
        TICKET,
        /** Backend to proxy: this player just logged in here. */
        LOGIN,
        /** Backend to proxy: this player no longer has a session (the account was deleted). */
        LOGOUT,
        /**
         * Proxy to backend: Mojang verified this connection, in the proxy's online-mode login, as
         * the premium account in {@link Claims#detail()}. Not a login: the backend decides.
         */
        PREMIUM,
        /**
         * Backend to the other backends, through Redis: this account was deleted. {@link Claims#detail()}
         * is the sending server's random id, so it can ignore its own message.
         */
        ACCOUNT_DELETED,
        /** Backend to the other backends, through Redis: this account's password was replaced. Same detail. */
        PASSWORD_REPLACED,
        /**
         * Proxy to backend: Floodgate on the proxy confirmed this connection as a Bedrock player.
         * Sent in its own profile property, {@link #BEDROCK_PROPERTY}, next to any other ticket.
         * Not a login: the backend treats the player as if its own Floodgate had confirmed them.
         */
        BEDROCK
    }

    /**
     * @param detail what the purpose needs besides the player: the Mojang UUID for
     *     {@link Purpose#PREMIUM}, empty otherwise
     */
    public record Claims(Purpose purpose, String name, UUID uniqueId, long issuedAtMillis, String nonce, String detail) {
    }

    /** Plugin message channel, and the name of the profile property that carries a ticket. */
    public static final String CHANNEL = "bauth:network";
    public static final String PROPERTY = "bauth";
    /** The profile property of a {@link Purpose#BEDROCK} token. */
    public static final String BEDROCK_PROPERTY = "bauth-bedrock";

    public static final int KEY_BYTES = 32;
    /** How old a token may be when it arrives. */
    public static final Duration MAX_AGE = Duration.ofSeconds(60);
    /** How far in the future its time may be, for clocks of different machines. */
    public static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    private static final String VERSION = "1";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final SecretKeySpec key;
    private final Clock clock;
    private final SecureRandom random;

    public NetworkTokens(byte[] key, Clock clock, SecureRandom random) {
        if (key.length != KEY_BYTES) {
            throw new IllegalArgumentException("The network key must have " + KEY_BYTES + " bytes");
        }
        this.key = new SecretKeySpec(key.clone(), "HmacSHA256");
        this.clock = clock;
        this.random = random;
    }

    public String sign(Purpose purpose, String name, UUID uniqueId) {
        return sign(purpose, name, uniqueId, "");
    }

    /** @param detail signed with the rest; it may not contain line breaks */
    public String sign(Purpose purpose, String name, UUID uniqueId, String detail) {
        if (detail.indexOf('\n') >= 0 || name.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("Token fields may not contain line breaks");
        }
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String body = String.join("\n", purpose.name(), name, uniqueId.toString(),
                Long.toString(clock.millis()), HexFormat.of().formatHex(nonce), detail);
        String encoded = ENCODER.encodeToString(body.getBytes(StandardCharsets.UTF_8));
        return VERSION + "." + encoded + "." + ENCODER.encodeToString(mac(encoded));
    }

    /**
     * The token's claims if it is well formed, signed with this key, has the expected purpose and
     * is recent. Whether its nonce was already seen is up to the caller ({@link Nonces}).
     */
    public Optional<Claims> verify(String token, Purpose expected) {
        if (token == null) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || !parts[0].equals(VERSION)) {
            return Optional.empty();
        }
        byte[] signature;
        String[] fields;
        try {
            signature = DECODER.decode(parts[2]);
            fields = new String(DECODER.decode(parts[1]), StandardCharsets.UTF_8).split("\n", -1);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        // Constant time, so the signature cannot be guessed byte by byte.
        if (!MessageDigest.isEqual(mac(parts[1]), signature) || fields.length != 6) {
            return Optional.empty();
        }
        try {
            Purpose purpose = Purpose.valueOf(fields[0]);
            UUID uniqueId = UUID.fromString(fields[2]);
            long issued = Long.parseLong(fields[3]);
            long now = clock.millis();
            if (purpose != expected || issued > now + CLOCK_SKEW.toMillis() || issued < now - MAX_AGE.toMillis()
                    || fields[4].isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new Claims(purpose, fields[1], uniqueId, issued, fields[4], fields[5]));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private byte[] mac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(data.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    /** Reads the key file, or creates it with a new random key. Used by the proxy. */
    public static byte[] loadOrCreateKey(Path file, SecureRandom random) throws IOException {
        if (Files.exists(file)) {
            return loadKey(file);
        }
        byte[] key = new byte[KEY_BYTES];
        random.nextBytes(key);
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.writeString(file, Base64.getEncoder().encodeToString(key) + "\n", StandardCharsets.US_ASCII,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try {
            Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            // Windows: the file inherits the folder's permissions.
        }
        return key;
    }

    /** Reads a key file copied from the proxy. Used by the backends, which never create one. */
    public static byte[] loadKey(Path file) throws IOException {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(Files.readString(file, StandardCharsets.US_ASCII).strip());
        } catch (IllegalArgumentException e) {
            throw new IOException(file + " is not a valid network key", e);
        }
        if (key.length != KEY_BYTES) {
            throw new IOException(file + " is not a valid network key");
        }
        return key;
    }
}
