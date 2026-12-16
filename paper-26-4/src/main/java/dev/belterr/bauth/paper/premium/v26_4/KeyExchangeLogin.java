package dev.belterr.bauth.paper.premium.v26_4;

import dev.belterr.bauth.core.premium.LoginEncryption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.login.ClientboundApplyOptionsPacket;
import net.minecraft.network.protocol.login.ClientboundKeyPacket;
import net.minecraft.network.protocol.login.ConnectionOptionsPacket;
import net.minecraft.network.protocol.login.ServerboundKeyPacket;
import net.minecraft.network.protocol.login.ServerboundOptionsAppliedPacket;
import net.minecraft.util.crypto.PublicPeerInfo;
import net.minecraft.util.crypto.SessionCommonInfo;
import net.minecraft.util.crypto.SessionKeyExchange;
import net.minecraft.util.crypto.SessionKeys;
import net.minecraft.util.crypto.StreamCryptoUtils;

/**
 * Both sides derive the keys from an X25519 exchange. The connection stays in clear until the
 * server tells the client to encrypt, and the server starts when the client says that it did.
 */
final class KeyExchangeLogin implements LoginEncryption {

    /** The name the server gives itself; it is part of what both sides sign. */
    private static final String SERVER_NAME = "server";

    private final SessionKeyExchange exchange;
    private SessionKeys keys;
    private StreamCryptoUtils.IVPair ivs;

    /** A key pair of its own for every login: the server's shared one is not made for other threads. */
    KeyExchangeLogin(SecureRandom random) {
        SessionCommonInfo info = new SessionCommonInfo(
                SharedConstants.getCurrentVersion().protocolVersion(), random.nextLong(), true);
        exchange = new SessionKeyExchange(
                info, SessionKeyExchange.DEFAULT_SERVER_SIDE, SERVER_NAME, SessionKeyExchange.createKeyPair(random));
    }

    @Override
    public Object request() {
        SessionCommonInfo info = exchange.commonInfo();
        return new ClientboundKeyPacket(info.salt(), SERVER_NAME, exchange.publicKey(), info.authenticationRequested());
    }

    @Override
    public String answer(Object connection, Object packet, String name) throws Exception {
        ServerboundKeyPacket answer = (ServerboundKeyPacket) packet;
        SessionKeys derived = exchange.createSessionKeys(new PublicPeerInfo(answer.clientKey(), name));
        byte[] signature = derived.computeIntegrityDigest();
        if (!MessageDigest.isEqual(signature, answer.signature())) {
            throw new GeneralSecurityException("wrong signature");
        }
        keys = derived;
        ivs = new StreamCryptoUtils.IVGenerator(signature).generatePair();
        return derived.computeKeysAuthenticationDigest();
    }

    @Override
    public Object turnOn() {
        return new ClientboundApplyOptionsPacket(ConnectionOptionsPacket.FLAG_ENCRYPTION);
    }

    @Override
    public boolean confirm(Object connection, Object packet) throws Exception {
        if (!(packet instanceof ServerboundOptionsAppliedPacket)) {
            return false;
        }
        ((Connection) connection).setEncryptionKey(
                keys.inboundStreamKey(SessionKeyExchange.DEFAULT_SERVER_SIDE), ivs.clientToServer(),
                keys.outboundStreamKey(SessionKeyExchange.DEFAULT_SERVER_SIDE), ivs.serverToClient());
        return true;
    }
}
