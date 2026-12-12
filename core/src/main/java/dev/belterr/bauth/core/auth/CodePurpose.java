package dev.belterr.bauth.core.auth;

/** What a sent code is for. A code only works for its own purpose and account. */
public enum CodePurpose {
    /** The second step of a login. */
    LOGIN,
    /** Proves the player receives messages at a new email or Discord account. */
    LINK,
    /** Proves the player still receives messages at the email or Discord account being removed. */
    UNLINK,
    /** Turns off the second factor. */
    DISABLE,
    /** Sets a new password for a player who forgot it. */
    RECOVER
}
