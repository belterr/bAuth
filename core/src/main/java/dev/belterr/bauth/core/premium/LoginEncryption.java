package dev.belterr.bauth.core.premium;

/**
 * The encrypted login of one connection, the part of premium login that changes with the Minecraft
 * version. Packets and connections are the server's own objects, so they are plain {@code Object}s
 * here. Every call comes from the connection's network thread.
 *
 * <p>In order: {@link #request}, {@link #answer}, then Mojang is asked, then {@link #turnOn} and, if
 * that returned a packet, {@link #confirm}.
 */
public interface LoginEncryption {

    /** What a Minecraft version offers. Implementations have a public constructor without parameters. */
    interface Version {

        LoginEncryption start();

        /** Whether the server is set up to receive its players from a BungeeCord proxy. */
        boolean behindBungeeCord();
    }

    /** The packet that asks the client for its key and to tell Mojang that it joins. */
    Object request();

    /**
     * Checks the client's key.
     *
     * @param name the name the client sent
     * @return the server ID the client gave Mojang
     * @throws Exception if the answer is not valid: the connection must be closed
     */
    String answer(Object connection, Object packet, String name) throws Exception;

    /**
     * Called when the login is going on, verified or not.
     *
     * @return the packet that tells the client to encrypt, after which {@link #confirm} must be
     *     called with its reply; {@code null} if the connection is encrypted already
     */
    Object turnOn();

    /**
     * Encrypts the connection if {@code packet} is the reply to {@link #turnOn}.
     *
     * @return whether it was
     */
    boolean confirm(Object connection, Object packet) throws Exception;
}
