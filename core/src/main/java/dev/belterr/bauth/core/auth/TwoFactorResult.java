package dev.belterr.bauth.core.auth;

/** Result of turning a second factor on or off. */
public enum TwoFactorResult {
    SUCCESS,
    NOT_REGISTERED,
    /** The account already has a second factor. */
    ALREADY_ON,
    /** The account has no second factor. */
    NOT_ON,
    /** No setup was started, or it expired. */
    NO_SETUP,
    WRONG_CODE,
    THROTTLED,
    /** The stored secret cannot be read (for example, the key file changed). */
    UNAVAILABLE
}
