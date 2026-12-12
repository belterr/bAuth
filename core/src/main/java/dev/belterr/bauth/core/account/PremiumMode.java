package dev.belterr.bauth.core.account;

/** Whether joining with an account's name needs Mojang's verification. Stored as its code. */
public enum PremiumMode {
    /** Joins with a password, like any offline player. */
    OFFLINE(0),
    /**
     * The player asked to become premium. The next join is verified with Mojang. If Mojang
     * confirms it and the player then logs in with the password on that same connection, the
     * account becomes {@link #PREMIUM}; if Mojang does not confirm it, it goes back to
     * {@link #OFFLINE}. Mojang only proves who owns the name there, so the password is still needed:
     * a command alone never hands the account to whoever holds the name on Mojang.
     */
    PENDING(1),
    /** Only a client that Mojang verifies as the linked premium account can join with this name. */
    PREMIUM(2);

    private final int code;

    PremiumMode(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static PremiumMode fromCode(int code) {
        for (PremiumMode mode : values()) {
            if (mode.code == code) {
                return mode;
            }
        }
        throw new IllegalArgumentException("Unknown premium mode " + code);
    }
}
