package dev.belterr.bauth.paper.premium;

import dev.belterr.bauth.core.premium.LoginEncryption;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.SecureRandom;
import javax.crypto.SecretKey;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.login.ClientboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundKeyPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.Crypt;

/**
 * Minecraft 26.3: the client sends the key encrypted with the server's RSA key, and both sides
 * encrypt from that packet on.
 */
final class LoginEncryption26_3 implements LoginEncryption {

    static final class Version implements LoginEncryption.Version {

        private final SecureRandom random = new SecureRandom();

        @Override
        public LoginEncryption start() {
            byte[] challenge = new byte[4];
            random.nextBytes(challenge);
            return new LoginEncryption26_3(challenge);
        }

        @Override
        public boolean behindBungeeCord() {
            return org.spigotmc.SpigotConfig.bungee;
        }
    }

    private final KeyPair keys = MinecraftServer.getServer().getKeyPair();
    private final byte[] challenge;

    private LoginEncryption26_3(byte[] challenge) {
        this.challenge = challenge;
    }

    @Override
    public Object request() {
        return new ClientboundHelloPacket("", keys.getPublic().getEncoded(), challenge, true);
    }

    @Override
    public String answer(Object connection, Object packet, String name) throws Exception {
        ServerboundKeyPacket answer = (ServerboundKeyPacket) packet;
        if (!answer.isChallengeValid(challenge, keys.getPrivate())) {
            throw new GeneralSecurityException("wrong challenge");
        }
        SecretKey secret = answer.getSecretKey(keys.getPrivate());
        String serverId = new BigInteger(Crypt.digestData("", keys.getPublic(), secret)).toString(16);
        ((Connection) connection).setEncryptionKey(secret);
        return serverId;
    }

    @Override
    public Object turnOn() {
        return null;
    }

    @Override
    public boolean confirm(Object connection, Object packet) {
        return false;
    }
}
