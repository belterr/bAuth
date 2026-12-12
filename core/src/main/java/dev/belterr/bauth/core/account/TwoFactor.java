package dev.belterr.bauth.core.account;

/** The second factor an account asks for after the first step of a login. Stored as its code. */
public enum TwoFactor {
    NONE(0),
    /** A code from an authenticator app (RFC 6238). */
    TOTP(1),
    /** A code sent to the linked email. */
    EMAIL(2),
    /** A code sent to the linked Discord account. */
    DISCORD(3);

    private final int code;

    TwoFactor(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static TwoFactor fromCode(int code) {
        for (TwoFactor factor : values()) {
            if (factor.code == code) {
                return factor;
            }
        }
        throw new IllegalArgumentException("Unknown second factor " + code);
    }
}
