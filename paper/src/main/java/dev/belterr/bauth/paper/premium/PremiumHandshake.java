package dev.belterr.bauth.paper.premium;

import dev.belterr.bauth.core.premium.LoginEncryption;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelHandlerContext;
import io.papermc.paper.adventure.PaperAdventure;
import io.papermc.paper.network.ChannelInitializeListenerHolder;
import java.net.SocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.handshake.ClientIntentionPacket;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundKeyPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.slf4j.Logger;

/**
 * Verifies chosen connections with Mojang on a server in offline mode.
 *
 * <p>A handler placed before the server's own packet handler holds back the client's first login
 * packet. If the name has to be verified, it does what an online-mode server does: it sends the
 * encryption request, checks the client's key, asks Mojang whether that client joined and encrypts
 * the connection ({@link LoginEncryption}, which depends on the Minecraft version). Only then does it pass the held packet on, and the server carries on with its
 * usual offline login, now over an encrypted connection. The verified profile is handed to
 * {@link Policy#verified}, which sets it in {@code AsyncPlayerPreLoginEvent}.
 *
 * <p>Uses server internals: Paper has no API for this.
 */
public final class PremiumHandshake {

    /** How a name has to join. */
    public enum Mode {
        /** No verification: the usual offline login. */
        OFFLINE,
        /** Must be verified by Mojang; otherwise the connection is closed. */
        REQUIRED,
        /** Verified if the client can; if not, the usual offline login goes on. */
        TRIAL
    }

    /** Why a verification did not succeed. */
    public enum Failure {
        /** Mojang says this client did not join: it is not the owner of the name. */
        REJECTED,
        /** Mojang could not be reached. */
        UNAVAILABLE,
        /** The client closed the connection during the handshake, as an offline client does. */
        LEFT
    }

    /** Why a connection has to be verified: it decides the message when the verification fails. */
    public enum Reason {
        /** The account of the name is premium or waiting to become premium. */
        ACCOUNT,
        /** Names by join address: it joined through a premium address. */
        ADDRESS,
        /** The name has no account and belongs to a premium Minecraft account (protected names). */
        PREMIUM_NAME
    }

    /**
     * How a connection joins.
     *
     * @param name the name it joins with, which may differ from the one the client sent (names
     *     by join address); {@code null} if that name would be too long: the connection is closed
     * @param reason why it has to be verified
     * @param refusal the message key to close the connection with at once, or {@code null}
     */
    public record Join(Mode mode, String name, Reason reason, String refusal) {

        public Join(Mode mode, String name, Reason reason) {
            this(mode, name, reason, null);
        }

        /** Closes the connection with this message, without asking Mojang. */
        public static Join refused(String name, String messageKey) {
            return new Join(Mode.OFFLINE, name, Reason.PREMIUM_NAME, messageKey);
        }
    }

    /** What Floodgate puts in the handshake address of a Bedrock player (Floodgate's FloodgateCipher). */
    private static final String FLOODGATE_IDENTIFIER = "^Floodgate^";

    /**
     * Whether the handshake address carries Floodgate data. With Floodgate on this server, its
     * handler, which comes after this one, takes such a connection over: it either logs it in as a
     * Bedrock player, with its own name, or closes it if the data is not valid. So it is never one
     * to verify with Mojang (a Bedrock client cannot answer), whatever name it sent.
     */
    public static boolean hasFloodgateData(String host) {
        if (host == null) {
            return false;
        }
        for (String part : host.split(String.valueOf((char) 0))) {
            if (part.startsWith(FLOODGATE_IDENTIFIER)) {
                return true;
            }
        }
        return false;
    }

    /** What the plugin decides and learns. Calls may come from any thread. */
    public interface Policy {
        /**
         * @param name the name the client sent
         * @param host the address the client says it joined through (the handshake's host)
         */
        CompletableFuture<Join> decide(String name, String host);

        /** Mojang confirmed the client. {@code address} is the connection's socket address. */
        void verified(SocketAddress address, String requestedName, MojangSessions.VerifiedProfile profile);

        void failed(String requestedName, Mode mode, Reason reason, Failure failure);

        /**
         * A connection with this socket address sent its first login packet or closed. Whatever
         * was verified for an earlier connection with the same address must be dropped.
         */
        void forget(SocketAddress address);
    }

    private static final Key LISTENER_KEY = Key.key("bauth", "premium");
    private static final String HANDLER_NAME = "bauth_premium";

    private final Policy policy;
    private final MojangSessions mojang;
    private final Function<String, Component> messages;
    private final Logger logger;
    private final LoginEncryption.Version version;

    /** Only where {@link #incompatibility} is {@code null}. */
    public PremiumHandshake(Policy policy, MojangSessions mojang, Function<String, Component> messages, Logger logger) {
        this.policy = policy;
        this.mojang = mojang;
        this.messages = messages;
        this.logger = logger;
        this.version = serverVersion();
    }

    /** The login of the Minecraft version this server runs, or {@code null} if it is another one. */
    private static LoginEncryption.Version serverVersion() {
        ClassLoader loader = PremiumHandshake.class.getClassLoader();
        if (exists("net.minecraft.util.Crypt", loader)) {
            return new LoginEncryption26_3.Version();
        }
        if (!exists("net.minecraft.util.crypto.SessionKeyExchange", loader)) {
            return null;
        }
        try {
            // By name: it is compiled against another server than this class.
            return (LoginEncryption.Version) Class.forName(
                    "dev.belterr.bauth.paper.premium.v26_4.Version", true, loader).getConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("The plugin jar is incomplete", e);
        }
    }

    private static boolean exists(String name, ClassLoader loader) {
        try {
            Class.forName(name, false, loader);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /**
     * Why premium login cannot work on this server, or {@code null} if it can. An online-mode
     * server already verifies everyone, and behind a proxy the proxy talks to Mojang, not this server.
     */
    public static String incompatibility() {
        if (MinecraftServer.getServer().usesAuthentication()) {
            return "the server is in online mode, so every player is already verified by Mojang";
        }
        LoginEncryption.Version version = serverVersion();
        if (version == null) {
            return "this version of bAuth does not know the login of Minecraft "
                    + org.bukkit.Bukkit.getMinecraftVersion();
        }
        if (io.papermc.paper.configuration.GlobalConfiguration.get().proxies.velocity.enabled
                || version.behindBungeeCord()) {
            return "the server is behind a proxy; premium login has to be done by the proxy";
        }
        return null;
    }

    /** Adds the handler to every new connection. */
    public void install() {
        ChannelInitializeListenerHolder.addListener(LISTENER_KEY, this::inject);
    }

    public void uninstall() {
        ChannelInitializeListenerHolder.removeListener(LISTENER_KEY);
    }

    private void inject(Channel channel) {
        if (channel.pipeline().get(HandlerNames.PACKET_HANDLER) instanceof Connection) {
            channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, HANDLER_NAME, new Handler());
        }
    }

    private enum State { WAITING_HELLO, DECIDING, WAITING_KEY, CHECKING, ENCRYPTING, DONE }

    private final class Handler extends ChannelInboundHandlerAdapter {

        private State state = State.WAITING_HELLO;
        private ServerboundHelloPacket hello;
        /** The host of the handshake; {@code null} until it arrives. */
        private String host;
        /** The name the connection joins with. */
        private String joinName;
        private Reason reason = Reason.ACCOUNT;
        private Mode mode = Mode.OFFLINE;
        private LoginEncryption encryption;

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            switch (state) {
                case WAITING_HELLO -> {
                    if (msg instanceof ServerboundHelloPacket packet) {
                        onHello(ctx, packet);
                    } else if (msg instanceof ClientIntentionPacket intention) {
                        host = intention.hostName();
                        ctx.fireChannelRead(msg);
                    } else {
                        ctx.fireChannelRead(msg); // Handshake and status packets.
                    }
                }
                case WAITING_KEY -> {
                    if (msg instanceof ServerboundKeyPacket packet) {
                        onKey(ctx, packet);
                    } else {
                        kick(ctx, "kick.internal");
                    }
                }
                case ENCRYPTING -> onEncrypted(ctx, msg);
                case DECIDING, CHECKING -> kick(ctx, "kick.internal"); // The client must wait for us.
                case DONE -> ctx.fireChannelRead(msg);
            }
        }

        private void onHello(ChannelHandlerContext ctx, ServerboundHelloPacket packet) {
            policy.forget(ctx.channel().remoteAddress());
            state = State.DECIDING;
            hello = packet;
            policy.decide(packet.name(), host).whenComplete((result, failure) -> ctx.executor().execute(() -> {
                if (!ctx.channel().isActive()) {
                    return;
                }
                if (failure != null) {
                    logger.error("Could not decide how {} must join", packet.name(), failure);
                    kick(ctx, "kick.internal");
                    return;
                }
                if (result.refusal() != null) {
                    kick(ctx, result.refusal());
                    return;
                }
                if (result.name() == null) {
                    kick(ctx, "kick.name-too-long");
                    return;
                }
                mode = result.mode();
                joinName = result.name();
                reason = result.reason();
                if (mode == Mode.OFFLINE) {
                    passOn(ctx);
                    return;
                }
                encryption = version.start();
                state = State.WAITING_KEY;
                connection(ctx).send((Packet<?>) encryption.request());
            }));
        }

        private void onKey(ChannelHandlerContext ctx, ServerboundKeyPacket packet) {
            state = State.CHECKING;
            String serverId;
            try {
                serverId = encryption.answer(connection(ctx), packet, hello.name());
            } catch (Exception e) {
                logger.warn("Encryption handshake with {} failed: {}", hello.name(), e.toString());
                kick(ctx, "kick.internal");
                return;
            }
            String name = hello.name();
            SocketAddress address = ctx.channel().remoteAddress();
            mojang.hasJoined(name, serverId).whenComplete((profile, failure) -> ctx.executor().execute(() -> {
                if (!ctx.channel().isActive()) {
                    return; // channelInactive already reported it.
                }
                if (failure != null) {
                    Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
                    logger.warn("Could not verify {} with Mojang: {}", name, cause.getMessage());
                    finishFailed(ctx, Failure.UNAVAILABLE, "kick.premium-unavailable");
                } else if (profile.isEmpty() || !profile.get().name().equalsIgnoreCase(name)) {
                    finishFailed(ctx, Failure.REJECTED, switch (reason) {
                        case ACCOUNT -> "kick.premium-rejected";
                        case ADDRESS -> "kick.premium-address";
                        case PREMIUM_NAME -> "kick.premium-name";
                    });
                } else {
                    policy.verified(address, name, profile.get());
                    encryptAndPassOn(ctx);
                }
            }));
        }

        private void finishFailed(ChannelHandlerContext ctx, Failure failure, String kickKey) {
            Mode failedMode = mode;
            state = State.DONE;
            policy.failed(hello.name(), failedMode, reason, failure);
            if (failedMode == Mode.TRIAL) {
                encryptAndPassOn(ctx); // Carries on as an offline login, but encrypted.
            } else {
                kick(ctx, kickKey);
            }
        }

        private void encryptAndPassOn(ChannelHandlerContext ctx) {
            Object packet = encryption.turnOn();
            if (packet == null) {
                passOn(ctx);
                return;
            }
            state = State.ENCRYPTING;
            connection(ctx).send((Packet<?>) packet);
        }

        private void onEncrypted(ChannelHandlerContext ctx, Object msg) {
            try {
                if (encryption.confirm(connection(ctx), msg)) {
                    passOn(ctx);
                    return;
                }
            } catch (Exception e) {
                logger.warn("Could not encrypt the connection of {}: {}", hello.name(), e.toString());
            }
            kick(ctx, "kick.internal");
        }

        /**
         * Lets the server handle the held login packet. The handler stays, passing everything on,
         * so it can report when the connection closes.
         */
        private void passOn(ChannelHandlerContext ctx) {
            state = State.DONE;
            // The server logs the player in with this name and the offline UUID it gives it.
            ctx.fireChannelRead(joinName.equals(hello.name()) ? hello : new ServerboundHelloPacket(joinName, hello.profileId()));
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            if (state == State.WAITING_KEY) {
                policy.failed(hello.name(), mode, reason, Failure.LEFT);
            }
            state = State.DONE;
            policy.forget(ctx.channel().remoteAddress());
            super.channelInactive(ctx);
        }

        private void kick(ChannelHandlerContext ctx, String key) {
            state = State.DONE;
            Connection connection = connection(ctx);
            net.minecraft.network.chat.Component reason = PaperAdventure.asVanilla(messages.apply(key));
            if (connection.getPacketListener() instanceof ServerLoginPacketListenerImpl login) {
                login.disconnect(reason);
            } else {
                connection.disconnect(reason);
            }
        }

        private Connection connection(ChannelHandlerContext ctx) {
            return (Connection) ctx.pipeline().get(HandlerNames.PACKET_HANDLER);
        }
    }
}
