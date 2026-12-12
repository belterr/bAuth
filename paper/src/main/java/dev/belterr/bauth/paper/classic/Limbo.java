package dev.belterr.bauth.paper.classic;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.core.limbo.LimboSnapshot;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * Classic-mode limbo: until they log in, players have an empty inventory and stand at the spawn.
 *
 * <p>The rule that keeps items safe: at every moment the player's items are either in their
 * player data file or in the limbo snapshot in the database.
 *
 * <ul>
 *   <li>Entering: the snapshot is written first, only if the player has none yet, and the inventory
 *       is emptied only after the database confirms it.
 *   <li>Restoring: set the contents (never add), teleport back, save the player data file, and only
 *       then delete the snapshot. Restoring twice gives the same result.
 *   <li>Enter and restore for the same player run one after the other, so a fast login cannot
 *       restore before the snapshot exists.
 * </ul>
 */
public final class Limbo implements Listener {

    private static final int DELETE_ATTEMPTS = 3;

    private final Plugin plugin;
    private final AuthService service;
    private final AuthSessions sessions;
    private final boolean teleportToSpawn;
    private final Logger logger;

    /** Players with a session who were dead when their snapshot was due back. */
    private final Set<UUID> afterRespawn = ConcurrentHashMap.newKeySet();

    /** Last limbo operation of each player; the next one waits for it. */
    private final Map<UUID, CompletableFuture<Void>> chains = new ConcurrentHashMap<>();

    public Limbo(Plugin plugin, AuthService service, AuthSessions sessions, boolean teleportToSpawn, Logger logger) {
        this.plugin = plugin;
        this.service = service;
        this.sessions = sessions;
        this.teleportToSpawn = teleportToSpawn;
        this.logger = logger;
    }

    private void chain(UUID id, Supplier<CompletableFuture<Void>> operation) {
        chains.compute(id, (key, previous) -> {
            CompletableFuture<Void> start = previous == null ? CompletableFuture.completedFuture(null) : previous;
            return start.handle((ignored, failure) -> null).thenCompose(ignored -> operation.get());
        });
    }

    /** Runs on the player's thread; completes without running if the player is gone. */
    private CompletableFuture<Void> onPlayerThread(Player player, Runnable action) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        boolean scheduled = player.getScheduler().run(plugin, task -> {
            try {
                action.run();
            } finally {
                done.complete(null);
            }
        }, () -> done.complete(null)) != null;
        if (!scheduled) {
            done.complete(null);
        }
        return done;
    }

    /**
     * Puts a player without a session in limbo. Call it on the player's thread.
     *
     * @param stillWaiting tells, on the player's thread, whether they still have no session
     */
    public void enter(Player player, BooleanSupplier stillWaiting) {
        UUID id = player.getUniqueId();
        Location at = player.getLocation();
        LimboSnapshot snapshot = new LimboSnapshot(
                id,
                at.getWorld() == null ? null : at.getWorld().getName(),
                at.getX(), at.getY(), at.getZ(), at.getYaw(), at.getPitch(),
                ItemStack.serializeItemsAsBytes(player.getInventory().getContents()),
                Instant.now());
        chain(id, () -> service.saveLimbo(snapshot).handle((stored, failure) -> failure).thenCompose(failure -> {
            if (failure != null) {
                // Without a stored copy the inventory is not touched.
                logger.error("Could not save the limbo snapshot of {}; their inventory stays as it is",
                        player.getName(), failure);
                return CompletableFuture.completedFuture(null);
            }
            return onPlayerThread(player, () -> {
                if (!stillWaiting.getAsBoolean()) {
                    return; // Logged in meanwhile: the restore that follows puts everything back.
                }
                player.getInventory().clear();
                player.setItemOnCursor(null);
                // A dead player cannot be teleported; respawning takes them to a spawn anyway.
                if (teleportToSpawn && !player.isDead()) {
                    player.teleportAsync(plugin.getServer().getWorlds().getFirst().getSpawnLocation())
                            .whenComplete((moved, error) -> {
                                if (error != null || !Boolean.TRUE.equals(moved)) {
                                    logger.warn("Could not send {} to the spawn", player.getName(), error);
                                }
                            });
                }
            });
        }));
    }

    /** Gives a player who just got a session back what they had before limbo, if anything. */
    public void restore(Player player) {
        UUID id = player.getUniqueId();
        chain(id, () -> service.findLimbo(id).handle((found, failure) -> {
            if (failure != null) {
                logger.error("Could not read the limbo snapshot of {}; it is kept for the next login",
                        player.getName(), failure);
                return Optional.<LimboSnapshot>empty();
            }
            return found;
        }).thenCompose(found -> found.isEmpty()
                ? CompletableFuture.<Void>completedFuture(null)
                : restore(player, found.get())));
    }

    private CompletableFuture<Void> restore(Player player, LimboSnapshot snapshot) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        boolean scheduled = player.getScheduler().run(plugin, task -> {
            if (player.isDead()) {
                // Respawning gives a new, empty inventory: restoring now would lose the items.
                // The snapshot stays and is restored after the respawn.
                afterRespawn.add(snapshot.uniqueId());
                done.complete(null);
                return;
            }
            try {
                ItemStack[] items = ItemStack.deserializeItemsFromBytes(snapshot.inventory());
                player.getInventory().setContents(items);
            } catch (RuntimeException e) {
                // Keep the snapshot: deleting it would lose the items for good.
                logger.error("Could not restore the inventory of {}; the snapshot is kept", player.getName(), e);
                done.complete(null);
                return;
            }
            World world = snapshot.world() == null ? null : plugin.getServer().getWorld(snapshot.world());
            CompletableFuture<Boolean> back;
            if (world == null) {
                logger.warn("The world '{}' of {} no longer exists; they stay where they are",
                        snapshot.world(), player.getName());
                back = CompletableFuture.completedFuture(false);
            } else {
                back = player.teleportAsync(new Location(
                        world, snapshot.x(), snapshot.y(), snapshot.z(), snapshot.yaw(), snapshot.pitch()));
            }
            back.whenComplete((moved, failure) -> player.getScheduler().run(plugin, saveTask -> {
                // The file on disk must hold the items before the snapshot goes away.
                player.saveData();
                deleteSnapshot(player.getName(), snapshot.uniqueId(), 1).whenComplete((v, f) -> done.complete(null));
            }, () -> done.complete(null)));
        }, () -> done.complete(null)) != null;
        if (!scheduled) {
            done.complete(null);
        }
        return done;
    }

    /**
     * A snapshot left behind would later overwrite real progress, so a failed delete is retried and
     * reported as an error.
     */
    private CompletableFuture<Void> deleteSnapshot(String name, UUID id, int attempt) {
        return service.deleteLimbo(id).handle((deleted, failure) -> failure).thenCompose(failure -> {
            if (failure == null) {
                return CompletableFuture.completedFuture(null);
            }
            if (attempt >= DELETE_ATTEMPTS) {
                logger.error("Could not delete the limbo snapshot of {} after restoring it. Delete the row "
                        + "with unique_id {} from the limbo table, or it will overwrite their inventory on "
                        + "their next login", name, id, failure);
                return CompletableFuture.completedFuture(null);
            }
            logger.warn("Could not delete the limbo snapshot of {}; retrying", name, failure);
            return deleteSnapshot(name, id, attempt + 1);
        });
    }

    /** Anyone who joins with a session (dialog mode, or a mode change) gets a leftover snapshot back. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (sessions.isAuthenticated(player.getConnection().getAddress())) {
            restore(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerPostRespawnEvent event) {
        Player player = event.getPlayer();
        if (afterRespawn.remove(player.getUniqueId())) {
            restore(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        afterRespawn.remove(id); // The snapshot stays in the database for the next login.
        CompletableFuture<Void> last = chains.get(id);
        if (last != null && last.isDone()) {
            chains.remove(id, last);
        }
    }
}
