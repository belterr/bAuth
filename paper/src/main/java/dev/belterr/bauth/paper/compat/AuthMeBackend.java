package dev.belterr.bauth.paper.compat;

import dev.belterr.bauth.api.BAuthApi;
import dev.belterr.bauth.core.auth.AuthResult;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.paper.api.AccountActions;
import dev.belterr.bauth.paper.classic.ClassicAuth;
import dev.belterr.bauth.paper.config.Messages;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * What the AuthMe compatibility bridge ({@code bAuth-AuthMeBridge}) calls. Internal: it changes
 * with bAuth, and the bridge only runs with the bAuth version it was built with.
 *
 * <p>AuthMe's API is synchronous, so the reads here wait for the database, up to
 * {@link #TIMEOUT_SECONDS}, on whatever thread the other plugin called from: the one place where
 * bAuth waits for its database on a server thread. On a failure or a timeout they log it and
 * answer as for a missing account.
 */
public final class AuthMeBackend {

    static final long TIMEOUT_SECONDS = 5;

    /** An account as AuthMe's {@code AuthMePlayer} shows it. No email address. */
    public record Info(String name, UUID uniqueId, Instant registeredAt, String registrationIp, Instant lastLoginAt,
            String lastIp) {
    }

    private final Plugin plugin;
    private final BAuthApi api;
    private final AuthService service;
    private final AccountActions actions;
    /** {@code null} in dialog mode. */
    private final ClassicAuth classic;
    private final Messages messages;
    private final Logger logger;

    public AuthMeBackend(Plugin plugin, BAuthApi api, AuthService service, AccountActions actions,
            ClassicAuth classic, Messages messages, Logger logger) {
        this.plugin = plugin;
        this.api = api;
        this.service = service;
        this.actions = actions;
        this.classic = classic;
        this.messages = messages;
        this.logger = logger;
    }

    public String version() {
        return api.version();
    }

    public boolean isAuthenticated(Player player) {
        return player != null && api.isAuthenticated(player.getUniqueId());
    }

    public Optional<Info> account(String name) {
        return await(service.find(name), "read the account of " + name, Optional.<dev.belterr.bauth.core.account.Account>empty())
                .map(account -> new Info(account.name(), account.uniqueId(), account.registeredAt(),
                        account.registrationIp(), account.lastLogin(), account.lastIp()));
    }

    public boolean isRegistered(String name) {
        return account(name).isPresent();
    }

    public List<String> names() {
        return await(service.names(), "list the accounts", List.of());
    }

    public List<String> namesByLastIp(String ip) {
        return await(service.namesByLastIp(ip), "list the accounts of an IP", List.of());
    }

    public boolean checkPassword(String name, String password) {
        return await(service.verifyPassword(name, password), "check the password of " + name, false);
    }

    /** An account with the offline UUID of the name, for a player who has not joined yet. */
    public boolean register(String name, String password) {
        UUID offline = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        AuthResult result = await(service.adminRegister(name, offline, password, null), "register " + name,
                AuthResult.THROTTLED);
        if (result.isSuccess()) {
            logger.info("{} was registered by another plugin", name);
        }
        return result.isSuccess();
    }

    /** Logs in a player waiting to (classic mode). In dialog mode everyone in the world already is. */
    public void forceLogin(Player player) {
        if (classic != null && !isAuthenticated(player)) {
            classic.forceLogin(player, false);
        }
    }

    /** Creates the account of an online player; with {@code login}, logs them in too. */
    public void forceRegister(Player player, String password, boolean login) {
        InetSocketAddress address = player.getAddress();
        String ip = address == null ? null : address.getAddress().getHostAddress();
        service.adminRegister(player.getName(), player.getUniqueId(), password, ip).whenComplete((result, failure) -> {
            if (failure != null) {
                logger.error("Could not register {} for another plugin", player.getName(), failure);
            } else if (result.isSuccess()) {
                logger.info("{} was registered by another plugin", player.getName());
                if (login && classic != null) {
                    classic.forceLogin(player, true);
                }
            }
        });
    }

    /** Ends the session and disconnects: bAuth has no logged-out state inside the world. */
    public void forceLogout(Player player) {
        player.getScheduler().run(plugin, task -> {
            if (isAuthenticated(player)) {
                logger.info("{} was logged out by another plugin", player.getName());
                actions.endSession(player, messages.get("kick.logged-out"));
            }
        }, null);
    }

    public void unregister(String name) {
        actions.unregister(name).whenComplete((deleted, failure) -> {
            if (failure != null) {
                logger.error("Could not delete the account of {} for another plugin", name, failure);
            } else if (deleted.isPresent()) {
                logger.info("The account of {} was deleted by another plugin", name);
            }
        });
    }

    public void changePassword(String name, String password) {
        actions.setPassword(name, password).whenComplete((result, failure) -> {
            if (failure != null) {
                logger.error("Could not change the password of {} for another plugin", name, failure);
            } else if (result.isSuccess()) {
                logger.info("The password of {} was changed by another plugin", name);
            }
        });
    }

    private <T> T await(CompletableFuture<T> future, String what, T fallback) {
        try {
            return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fallback;
        } catch (Exception e) {
            logger.error("Could not {} for another plugin (AuthMe API)", what, e);
            return fallback;
        }
    }
}
