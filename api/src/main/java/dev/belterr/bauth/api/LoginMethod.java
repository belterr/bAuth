package dev.belterr.bauth.api;

/** How a player logged in. Values may be added in later versions: handle unknown ones. */
public enum LoginMethod {
    /** With the account's password (and the second factor, if asked). */
    PASSWORD,
    /** Right after creating the account with a password. */
    REGISTRATION,
    /** Without a password, with a session from a recent login from the same IP. */
    SESSION,
    /** Without a password, verified by Mojang as the linked premium account. */
    PREMIUM,
    /** Without a password, confirmed by Floodgate as the linked Bedrock player. */
    BEDROCK,
    /**
     * Without a password, because the player logged in on another server of the network (network
     * mode with the bAuth proxy). Fired on every server they move to.
     */
    NETWORK,
    /** With a new password set through a recovery code. */
    RECOVERY,
    /**
     * Logged in by another plugin, without a password or second factor (through the AuthMe
     * compatibility bridge's {@code forceLogin} or {@code forceRegister}).
     */
    FORCED
}
