package dev.belterr.bauth.core.auth;

/** Result of linking, unlinking or sending a code by email or Discord. */
public enum LinkResult {
    /** A code was sent. */
    SENT,
    /** A code sent less than a minute ago is still valid: it was not sent again. */
    ALREADY_SENT,
    SUCCESS,
    NOT_REGISTERED,
    /** Not a valid email address or Discord user. */
    INVALID_TARGET,
    ALREADY_LINKED,
    NOT_LINKED,
    /** That email or Discord account is already linked to as many accounts as allowed. */
    TOO_MANY_ACCOUNTS,
    WRONG_CODE,
    /** No code is waiting, or it expired. */
    NO_CODE,
    THROTTLED,
    /** The account already uses another second factor. */
    FACTOR_IN_USE,
    /** The channel is off, or the message could not be sent. */
    UNAVAILABLE
}
