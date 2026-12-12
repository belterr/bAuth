package dev.belterr.bauth.core.auth;

/** Result of an authentication operation. */
public enum AuthResult {
    SUCCESS,
    NOT_REGISTERED,
    ALREADY_REGISTERED,
    WRONG_PASSWORD,
    PASSWORD_TOO_SHORT,
    PASSWORD_TOO_LONG,
    PASSWORD_MISMATCH,
    /** Too many attempts from the same IP, or the server is overloaded. */
    THROTTLED,
    /** The maximum number of accounts has already been registered from that IP. */
    TOO_MANY_ACCOUNTS,
    /**
     * The first step was right, but the account has a second factor and this login needs it. The
     * login is not complete: nothing was recorded as a successful login.
     */
    NEEDS_CODE,
    WRONG_CODE,
    /** The second factor could not be checked, for example because its secret cannot be read. */
    CODE_UNAVAILABLE;

    public boolean isSuccess() {
        return this == SUCCESS;
    }
}
