package dev.belterr.bauth.paper.network;

import dev.belterr.bauth.core.network.BackendMessages;
import dev.belterr.bauth.core.network.BackendMessages.Kind;
import dev.belterr.bauth.core.network.NetworkTokens;
import dev.belterr.bauth.core.network.Nonces;
import dev.belterr.bauth.core.network.RedisLink;
import dev.belterr.bauth.paper.api.AccountActions;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * Account changes between the servers of the network, through Redis: what this server sends when an
 * account is deleted or its password replaced here, and what it does when another one says so.
 */
public final class BackendBus implements AccountActions.Broadcast, AutoCloseable {

    private final Plugin plugin;
    private final BackendMessages messages;
    private final AccountActions actions;
    private final Logger logger;
    private final RedisLink link;
    /** Whether the last state logged was a failure, so a long outage is logged once, not every retry. */
    private final AtomicBoolean down = new AtomicBoolean();

    public BackendBus(Plugin plugin, RedisLink.Settings settings, NetworkTokens tokens, AccountActions actions,
            Logger logger) {
        this.plugin = plugin;
        byte[] id = new byte[8];
        new java.security.SecureRandom().nextBytes(id);
        this.messages = new BackendMessages(tokens, new Nonces(Clock.systemUTC()), HexFormat.of().formatHex(id));
        this.actions = actions;
        this.logger = logger;
        this.link = new RedisLink(settings, this::received, new RedisLink.Events() {
            @Override
            public void subscribed() {
                if (down.getAndSet(false)) {
                    logger.info("Connected to Redis again ({})", settings);
                } else {
                    logger.info("Connected to Redis ({}): account changes reach the other servers of the network", settings);
                }
            }

            @Override
            public void lost(Exception cause, Duration retryIn) {
                if (!down.getAndSet(true)) {
                    logger.warn("No connection to Redis ({}): {}. Account changes on other servers do not reach this one "
                            + "until it is back; trying again", settings, cause.getMessage());
                }
            }
        });
    }

    public void start() {
        link.start();
    }

    @Override
    public void deleted(String name) {
        publish(Kind.DELETED, name);
    }

    @Override
    public void passwordReplaced(String name) {
        publish(Kind.PASSWORD_REPLACED, name);
    }

    private void publish(Kind kind, String name) {
        link.publish(messages.encode(kind, name)).whenComplete((receivers, failure) -> {
            if (failure != null) {
                logger.warn("Could not tell the other servers through Redis that {}'s {}: {}", name,
                        kind == Kind.DELETED ? "account was deleted" : "password was replaced", failure.getMessage());
            }
        });
    }

    /** On Redis's thread. */
    private void received(String text) {
        BackendMessages.Received received = messages.decode(text);
        if (received.refusal() != null) {
            switch (received.refusal()) {
                case OWN -> { }
                case INVALID -> logger.warn("Ignored a message from Redis: it is not valid (another network key, or "
                        + "too old). Is something else publishing on this channel?");
                case REPEATED -> logger.warn("Ignored a message from Redis that was already received");
            }
            return;
        }
        String name = received.message().name();
        if (received.message().kind() == Kind.DELETED) {
            logger.info("{}'s account was deleted on another server of the network: its session here ends", name);
            actions.deletedElsewhere(name);
        } else {
            logger.info("{}'s password was replaced on another server of the network: no stored session here", name);
            actions.passwordReplacedElsewhere(name);
        }
    }

    public void cleanUp() {
        messages.cleanUp();
    }

    @Override
    public void close() {
        link.close();
    }
}
