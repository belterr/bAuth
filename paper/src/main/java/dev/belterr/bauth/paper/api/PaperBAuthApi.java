package dev.belterr.bauth.paper.api;

import dev.belterr.bauth.api.AccountInfo;
import dev.belterr.bauth.api.BAuthApi;
import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.account.PremiumMode;
import dev.belterr.bauth.core.account.TwoFactor;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import java.net.SocketAddress;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Function;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * The public API on Paper and Folia. Keeps its own index of online players so
 * {@link #isAuthenticated} needs no server thread.
 */
public final class PaperBAuthApi implements BAuthApi, Listener {

    private record Online(SocketAddress connection, String name) {
    }

    private final String version;
    private final AuthService service;
    private final AuthSessions sessions;
    private final Map<UUID, Online> online = new ConcurrentHashMap<>();

    public PaperBAuthApi(String version, AuthService service, AuthSessions sessions) {
        this.version = Objects.requireNonNull(version, "version");
        this.service = service;
        this.sessions = sessions;
    }

    @Override
    public String version() {
        return version;
    }

    @Override
    public boolean isAuthenticated(UUID playerId) {
        Online player = online.get(Objects.requireNonNull(playerId, "playerId"));
        return player != null && sessions.isAuthenticated(player.connection(), player.name());
    }

    @Override
    public CompletableFuture<Boolean> isRegistered(String name) {
        Objects.requireNonNull(name, "name");
        return offDatabase(service.find(name), Optional::isPresent);
    }

    @Override
    public CompletableFuture<Optional<AccountInfo>> account(String name) {
        Objects.requireNonNull(name, "name");
        return offDatabase(service.find(name), account -> account.map(PaperBAuthApi::info));
    }

    /**
     * Completes on the common pool, also when the lookup fails: {@code thenApplyAsync} would
     * complete a failure on the thread that failed the lookup, the database thread, so a slow
     * callback of another plugin could hold up logins.
     */
    static <T, R> CompletableFuture<R> offDatabase(CompletableFuture<T> lookup, Function<T, R> mapping) {
        return lookup.handleAsync((value, failure) -> {
            if (failure != null) {
                throw failure instanceof CompletionException completion ? completion : new CompletionException(failure);
            }
            return mapping.apply(value);
        }, ForkJoinPool.commonPool());
    }

    static AccountInfo info(Account account) {
        return new AccountInfo(
                account.name(),
                account.uniqueId(),
                account.registeredAt(),
                Optional.ofNullable(account.lastLogin()),
                account.premiumMode() == PremiumMode.PREMIUM,
                account.bedrockId() != null,
                account.twoFactor() != TwoFactor.NONE,
                account.email() != null,
                account.discordId() != null);
    }

    // LOWEST: before other plugins' join listeners, which may ask about this player.
    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        online.put(player.getUniqueId(), new Online(player.getConnection().getAddress(), player.getName()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        // Only this connection's entry: a newer one with the same UUID may already be in.
        online.remove(player.getUniqueId(), new Online(player.getConnection().getAddress(), player.getName()));
    }
}
