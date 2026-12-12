package dev.belterr.bauth.core.account;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

/**
 * Registered account.
 *
 * @param id internal key; 0 if not saved yet
 * @param uniqueId UUID the player plays with
 * @param name name as registered, with its original case
 * @param passwordHash hash in PHC format, or {@link #NO_PASSWORD}
 * @param lastIp last IP with a successful login; may be {@code null}
 * @param lastLogin last successful login; may be {@code null}
 * @param premiumMode whether joining with this name needs Mojang's verification
 * @param premiumId Mojang UUID of the premium account linked to this one; may be {@code null}
 * @param bedrockId Floodgate UUID of the Bedrock player linked to this one; may be {@code null}
 * @param email linked email, in lowercase; may be {@code null}
 * @param discordId linked Discord user ID; may be {@code null}
 * @param twoFactor the second factor asked after the first step of a login
 * @param totpSecret the authenticator app's secret, encrypted; may be {@code null}
 * @param totpStep the last accepted TOTP time step: that code and older ones are rejected
 */
public record Account(
        long id,
        UUID uniqueId,
        String name,
        String passwordHash,
        String registrationIp,
        Instant registeredAt,
        String lastIp,
        Instant lastLogin,
        PremiumMode premiumMode,
        UUID premiumId,
        UUID bedrockId,
        String email,
        String discordId,
        TwoFactor twoFactor,
        String totpSecret,
        long totpStep) {

    /**
     * Stored instead of a hash in accounts created without a password, such as those of Bedrock
     * players. No password matches it.
     */
    public static final String NO_PASSWORD = "!";

    public Account {
        if (premiumMode == null) {
            premiumMode = PremiumMode.OFFLINE;
        }
        if (twoFactor == null) {
            twoFactor = TwoFactor.NONE;
        }
    }

    /** An account with no second factor and no email or Discord link. */
    public Account(
            long id,
            UUID uniqueId,
            String name,
            String passwordHash,
            String registrationIp,
            Instant registeredAt,
            String lastIp,
            Instant lastLogin,
            PremiumMode premiumMode,
            UUID premiumId,
            UUID bedrockId) {
        this(id, uniqueId, name, passwordHash, registrationIp, registeredAt, lastIp, lastLogin,
                premiumMode, premiumId, bedrockId, null, null, TwoFactor.NONE, null, 0);
    }

    /** An account with no premium or Bedrock link. */
    public Account(
            long id,
            UUID uniqueId,
            String name,
            String passwordHash,
            String registrationIp,
            Instant registeredAt,
            String lastIp,
            Instant lastLogin) {
        this(id, uniqueId, name, passwordHash, registrationIp, registeredAt, lastIp, lastLogin,
                PremiumMode.OFFLINE, null, null);
    }

    /** Normalized form of a name, used as the unique key. */
    public static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    public String normalizedName() {
        return normalize(name);
    }

    /** Whether the account has a password it can log in with. */
    public boolean hasPassword() {
        return !NO_PASSWORD.equals(passwordHash);
    }

    @Override
    public String toString() {
        // Neither the hash nor the secret may end up in a log by accident.
        return "Account[id=" + id + ", name=" + name + ", premium=" + premiumMode + ", twoFactor=" + twoFactor + "]";
    }
}
