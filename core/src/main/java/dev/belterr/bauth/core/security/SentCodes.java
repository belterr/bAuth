package dev.belterr.bauth.core.security;

import dev.belterr.bauth.core.auth.CodePurpose;
import dev.belterr.bauth.core.auth.LinkChannel;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Codes sent by email or Discord, kept in memory: 6 digits, valid 10 minutes, single use, 3
 * tries. Each is bound to one account and one purpose. One send per account and purpose per
 * minute, unless the last one was used.
 */
public final class SentCodes {

    public static final Duration VALID = Duration.ofMinutes(10);
    public static final int TRIES = 3;
    public static final Duration RESEND_AFTER = Duration.ofMinutes(1);

    /** A code waiting to be used. {@code target} is where it was sent. */
    public record Code(String value, CodePurpose purpose, LinkChannel channel, String target, Instant expires, int tries) {
    }

    private final SecureRandom random;
    private final Map<String, Code> codes = new HashMap<>();
    private final Map<String, Instant> lastSent = new HashMap<>();

    public SentCodes(SecureRandom random) {
        this.random = random;
    }

    private static String key(String account, CodePurpose purpose) {
        return account.toLowerCase(Locale.ROOT) + "/" + purpose;
    }

    /**
     * Creates a code, replacing any earlier one for the same purpose.
     *
     * @return empty if the account was sent a code for this purpose less than a minute ago
     */
    public synchronized Optional<String> issue(String account, CodePurpose purpose, LinkChannel channel, String target,
            Instant now) {
        String name = key(account, purpose);
        Instant previous = lastSent.get(name);
        if (previous != null && now.isBefore(previous.plus(RESEND_AFTER))) {
            return Optional.empty();
        }
        String value = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        codes.put(key(account, purpose), new Code(value, purpose, channel, target, now.plus(VALID), TRIES));
        lastSent.put(name, now);
        return Optional.of(value);
    }

    /** The valid code waiting for this purpose, if any. */
    public synchronized Optional<Code> pending(String account, CodePurpose purpose, Instant now) {
        String key = key(account, purpose);
        Code code = codes.get(key);
        if (code != null && !now.isBefore(code.expires())) {
            codes.remove(key);
            code = null;
        }
        return Optional.ofNullable(code);
    }

    /** Forgets a code, for example one that could not be delivered. */
    public synchronized void discard(String account, CodePurpose purpose) {
        codes.remove(key(account, purpose));
        lastSent.remove(key(account, purpose));
    }

    /**
     * Uses a code. A wrong guess spends one of its tries; a right one removes it.
     *
     * @return the code if {@code typed} is right, or empty
     */
    public synchronized Optional<Code> use(String account, CodePurpose purpose, String typed, Instant now) {
        Optional<Code> found = pending(account, purpose, now);
        if (found.isEmpty() || typed == null) {
            return Optional.empty();
        }
        Code code = found.get();
        String key = key(account, purpose);
        String clean = typed.strip().replace(" ", "");
        if (MessageDigest.isEqual(code.value().getBytes(), clean.getBytes())) {
            codes.remove(key);
            // Used: the next one may go out at once (a player who logs in again soon).
            lastSent.remove(key);
            return Optional.of(code);
        }
        if (code.tries() <= 1) {
            codes.remove(key);
        } else {
            codes.put(key, new Code(code.value(), code.purpose(), code.channel(), code.target(), code.expires(),
                    code.tries() - 1));
        }
        return Optional.empty();
    }

    public synchronized void cleanUp(Instant now) {
        codes.values().removeIf(code -> !now.isBefore(code.expires()));
        lastSent.values().removeIf(sent -> !now.isBefore(sent.plus(RESEND_AFTER)));
    }
}
