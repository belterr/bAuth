package dev.belterr.bauth.paper.classic;

import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.paper.command.CommandNames;
import dev.belterr.bauth.paper.link.LinkRequirement;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.Set;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;

/**
 * What a player cannot do in classic mode while they have no session, and in both modes while
 * they must link an email or Discord account ({@link LinkRequirement}).
 *
 * <p>Everything depends on the connection's session: whoever is not in {@link AuthSessions} is
 * restricted, with no gap between entering the world and the plugin marking them as pending. The
 * link requirement is recorded before the session is opened.
 */
public final class ClassicRestrictions implements Listener {

    private final AuthSessions sessions;
    /** {@code null} in dialog mode, where everyone in the world has a session. */
    private final ClassicAuth auth;
    private final LinkRequirement links;
    private final Set<String> allowedCommands;

    public ClassicRestrictions(AuthSessions sessions, ClassicAuth auth, LinkRequirement links,
            Set<String> configuredCommands) {
        this.sessions = sessions;
        this.auth = auth;
        this.links = links;
        this.allowedCommands = configuredCommands;
    }

    private boolean noSession(Player player) {
        return !sessions.isAuthenticated(player.getConnection().getAddress());
    }

    private boolean restricted(Player player) {
        return noSession(player) || links.mustLink(player.getName());
    }

    private void remind(Player player) {
        if (noSession(player)) {
            if (auth != null) {
                auth.remind(player);
            }
        } else {
            links.remind(player);
        }
    }

    private boolean restricted(Entity entity) {
        return entity instanceof Player player && restricted(player);
    }

    private void deny(Cancellable event, Player player) {
        if (restricted(player)) {
            event.setCancelled(true);
        }
    }

    /** Falling is allowed, so someone who disconnected mid-air is not left floating; nothing else. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (!event.hasChangedPosition() || !restricted(event.getPlayer())) {
            return;
        }
        Location from = event.getFrom();
        Location to = event.getTo();
        if (from.getX() != to.getX() || from.getZ() != to.getZ() || to.getY() > from.getY()) {
            Location fixed = to.clone();
            fixed.setX(from.getX());
            fixed.setZ(from.getZ());
            fixed.setY(Math.min(from.getY(), to.getY()));
            event.setTo(fixed);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        if (restricted(event.getPlayer())) {
            event.setCancelled(true);
            remind(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (!restricted(player)) {
            return;
        }
        String root = CommandNames.root(event.getMessage());
        boolean allowed = noSession(player)
                ? CommandNames.BEFORE_LOGIN.contains(root) || allowedCommands.contains(root)
                : CommandNames.WHILE_LINKING.contains(root);
        if (!allowed) {
            event.setCancelled(true);
            remind(player);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        deny(event, event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        deny(event, event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        deny(event, event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        deny(event, event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        deny(event, event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (restricted(event.getEntity())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSwapHands(PlayerSwapHandItemsEvent event) {
        deny(event, event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (restricted(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (restricted(event.getWhoClicked())) {
            event.setCancelled(true);
        }
    }

    /** Without a session nobody takes damage: an impostor could get the real account killed. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (restricted(event.getEntity())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        Entity damager = event.getDamager();
        if (damager instanceof Projectile projectile && projectile.getShooter() instanceof Entity shooter) {
            damager = shooter;
        }
        if (restricted(damager)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onTarget(EntityTargetLivingEntityEvent event) {
        if (restricted(event.getTarget())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onHunger(FoodLevelChangeEvent event) {
        if (restricted(event.getEntity())) {
            event.setCancelled(true);
        }
    }
}
