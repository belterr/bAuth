package dev.belterr.bauth.core.auth;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Authentication rules.
 *
 * @param namePattern expression a Java player name must match
 * @param attemptsPerMinute password attempts allowed per IP per minute
 * @param codesPerIp emails or Discord messages with a code (to link, unlink or recover) one IP can
 *     ask for in 10 minutes
 */
public record AuthSettings(
        int minPasswordLength,
        int maxPasswordLength,
        Pattern namePattern,
        int attemptsPerMinute,
        int maxAccountsPerIp,
        Set<String> ipLimitExempt,
        boolean twoFactorAlways,
        int codesPerIp) {

    /** Five codes per IP every 10 minutes. */
    public AuthSettings(int minPasswordLength, int maxPasswordLength, Pattern namePattern, int attemptsPerMinute,
            int maxAccountsPerIp, Set<String> ipLimitExempt, boolean twoFactorAlways) {
        this(minPasswordLength, maxPasswordLength, namePattern, attemptsPerMinute, maxAccountsPerIp, ipLimitExempt,
                twoFactorAlways, 5);
    }

    /** Asks for the second factor only from a new IP. */
    public AuthSettings(int minPasswordLength, int maxPasswordLength, Pattern namePattern, int attemptsPerMinute,
            int maxAccountsPerIp, Set<String> ipLimitExempt) {
        this(minPasswordLength, maxPasswordLength, namePattern, attemptsPerMinute, maxAccountsPerIp, ipLimitExempt,
                false);
    }

    public AuthSettings {
        if (minPasswordLength < 1 || maxPasswordLength < minPasswordLength) {
            throw new IllegalArgumentException("Invalid password lengths");
        }
        if (attemptsPerMinute < 1) {
            throw new IllegalArgumentException("attemptsPerMinute must be at least 1");
        }
        if (codesPerIp < 1) {
            throw new IllegalArgumentException("codesPerIp must be at least 1");
        }
        if (maxAccountsPerIp < 0) {
            throw new IllegalArgumentException("maxAccountsPerIp cannot be negative");
        }
        ipLimitExempt = Set.copyOf(ipLimitExempt);
    }

    public static AuthSettings defaults() {
        return new AuthSettings(8, 64, Pattern.compile("^[a-zA-Z0-9_]{3,16}$"), 10, 3, Set.of());
    }
}
