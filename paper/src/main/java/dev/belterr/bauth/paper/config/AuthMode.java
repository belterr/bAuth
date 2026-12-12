package dev.belterr.bauth.paper.config;

/** How players authenticate. */
public enum AuthMode {
    /** Dialog in the configuration phase, before entering the world. */
    DIALOG,
    /** Players enter the world without a session and use {@code /login} or {@code /register}. */
    CLASSIC
}
