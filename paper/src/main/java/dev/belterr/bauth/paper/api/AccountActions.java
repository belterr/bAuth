package dev.belterr.bauth.paper.api;

import dev.belterr.bauth.api.event.BAuthUnregisterEvent;
import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.auth.AuthResult;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.core.auth.ReconnectSessions;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.network.NetworkMode;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Changes to accounts and sessions shared by the admin command and the AuthMe bridge, so both
 * end sessions, tell the proxy and fire the API's events the same way. With Redis, the same
 * changes made on another server of the network arrive here ({@link #deletedElsewhere},
 * {@link #passwordReplacedElsewhere}), and those made here are sent to the others.
 */
public final class AccountActions {

    /** Tells the other servers of the network; does nothing without Redis. */
    public interface Broadcast {
        Broadcast NONE = new Broadcast() {
            @Override
            public void deleted(String name) {
            }

            @Override
            public void passwordReplaced(String name) {
            }
        };

        void deleted(String name);

        void passwordReplaced(String name);
    }

    private final Plugin plugin;
    private final AuthService service;
    private final AuthSessions sessions;
    private final ReconnectSessions reconnect;
    private final Messages messages;
    /** {@code null} outside network mode. */
    private final NetworkMode network;
    private volatile Broadcast broadcast = Broadcast.NONE;

    public AccountActions(Plugin plugin, AuthService service, AuthSessions sessions, ReconnectSessions reconnect,
            Messages messages, NetworkMode network) {
        this.plugin = plugin;
        this.service = service;
        this.sessions = sessions;
        this.reconnect = reconnect;
        this.messages = messages;
        this.network = network;
    }

    public void useBroadcast(Broadcast broadcast) {
        this.broadcast = broadcast;
    }

    /**
     * Deletes the account, disconnects its player if online and fires
     * {@link BAuthUnregisterEvent}.
     *
     * @return the deleted account, or empty if there was none
     */
    public CompletableFuture<Optional<Account>> unregister(String name) {
        return service.unregisterAccount(name).thenApply(deleted -> {
            if (deleted.isEmpty()) {
                return deleted;
            }
            forgetDeleted(name);
            broadcast.deleted(name);
            // Off the database thread, so a slow listener cannot hold up logins.
            Account account = deleted.get();
            plugin.getServer().getAsyncScheduler().runNow(plugin, task ->
                    new BAuthUnregisterEvent(account.name(), account.uniqueId()).callEvent());
            return deleted;
        });
    }

    /** Sets a new password; anyone with a stored session will have to use it. */
    public CompletableFuture<AuthResult> setPassword(String name, String password) {
        return service.setPassword(name, password).thenApply(result -> {
            if (result.isSuccess()) {
                reconnect.revoke(name, sessions.isNameAuthenticated(name));
                broadcast.passwordReplaced(name);
            }
            return result;
        });
    }

    /**
     * A player replaced a forgotten password here: whoever had the old one must not come back with
     * a stored session, on this server or another.
     */
    public void passwordRecovered(String name) {
        reconnect.revoke(name, false);
        broadcast.passwordReplaced(name);
    }

    /**
     * The account was deleted on another server of the network: ends its session here, and
     * disconnects its player if they are on this server (which tells the proxy). The API's event
     * fired on the server where it was deleted, not here.
     */
    public void deletedElsewhere(String name) {
        forgetDeleted(name);
    }

    /**
     * An account followed a premium name change and no longer has this name: whatever was kept
     * for the old name ends, here and on the rest of the network, so it never applies to whoever
     * takes that name next.
     */
    public void renamed(String oldName) {
        forgetDeleted(oldName);
        broadcast.deleted(oldName);
    }

    /** The account's password was replaced on another server: no stored session here either. */
    public void passwordReplacedElsewhere(String name) {
        reconnect.revoke(name, sessions.isNameAuthenticated(name));
    }

    /** Ends the deleted account's session and stored session, and disconnects its player if online. */
    private void forgetDeleted(String name) {
        sessions.removeByName(name);
        reconnect.revoke(name, false);
        // This may run on the database thread or Redis's: hop to a server thread to find the
        // player and then to the player's own thread to kick them.
        plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
            Player online = plugin.getServer().getPlayerExact(name);
            if (online != null) {
                online.getScheduler().run(plugin, task -> endSession(online, messages.get("kick.unregistered")), null);
            }
        });
    }

    /**
     * Ends the player's session and disconnects them, without a stored session to come back with.
     * Call on the player's thread.
     */
    public void endSession(Player player, Component reason) {
        String name = sessions.remove(player.getConnection().getAddress());
        if (name != null) {
            reconnect.revoke(name, false);
        }
        if (network != null) {
            // Otherwise the proxy would send them on to another server, logged in.
            network.loggedOut(player);
        }
        player.kick(reason);
    }
}
