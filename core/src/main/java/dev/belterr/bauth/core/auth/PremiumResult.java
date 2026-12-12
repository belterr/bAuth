package dev.belterr.bauth.core.auth;

/** Result of a premium operation. */
public enum PremiumResult {
    SUCCESS,
    NOT_REGISTERED,
    /** The account is already in the requested state. */
    UNCHANGED,
    /** The account is not premium (or no longer waiting to become premium). */
    NOT_PREMIUM,
    /** Mojang verified a different premium account than the one linked to this name. */
    OTHER_ACCOUNT,
    /** The Mojang account is already linked to another bAuth account. */
    LINKED_ELSEWHERE,
    /** Turning premium off would leave the account without any way to log in. */
    NO_PASSWORD
}
