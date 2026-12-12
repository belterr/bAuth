package dev.belterr.bauth.core.auth;

/** What happens to a player that Floodgate confirmed as Bedrock. */
public enum BedrockResult {
    /** A new account was created for them, without a password. */
    REGISTERED,
    /** Their account is linked to this Bedrock player: they are logged in. */
    LOGGED_IN,
    /**
     * The name has an account that is not linked to this Bedrock player, such as a Java account
     * or one registered before the link existed: they must log in with its password.
     */
    NEEDS_PASSWORD,
    /** The maximum number of accounts has already been registered from that IP. */
    TOO_MANY_ACCOUNTS
}
