package dev.belterr.bauth.paper.classic;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * What a classic-mode player without a session sees and hears: other players hidden both ways
 * (also from the tab list), their health, hunger and experience shown as full and zero, and the
 * sounds of the login. Nothing here changes the player's data: the hiding is per plugin, so other
 * plugins' hidden players stay hidden, and the statistics are only what the client is told.
 */
public final class LimboView {

    /**
     * @param prompt played when the player is asked to log in, register or enter a code, or {@code null}
     * @param failure played after a wrong password or code, or {@code null}
     * @param success played on logging in, or {@code null}
     */
    public record Sounds(Key prompt, Key failure, Key success) {

        public static final Sounds NONE = new Sounds(null, null, null);
    }

    private static final long REFRESH_TICKS = 20;

    private final Plugin plugin;
    private final boolean hidePlayers;
    private final boolean hideStats;
    private final Sounds sounds;

    /** Players without a session, and the task that keeps their statistics hidden. */
    private final Map<UUID, Player> waiting = new ConcurrentHashMap<>();
    private final Map<UUID, ScheduledTask> refresh = new ConcurrentHashMap<>();

    public LimboView(Plugin plugin, boolean hidePlayers, boolean hideStats, Sounds sounds) {
        this.plugin = plugin;
        this.hidePlayers = hidePlayers;
        this.hideStats = hideStats;
        this.sounds = sounds;
    }

    /**
     * A player joined. Call it on their thread, from the join event, so a hidden player is never
     * added to anyone's tab list.
     *
     * @param withoutSession whether they still have to log in
     */
    public void joined(Player player, boolean withoutSession) {
        if (withoutSession) {
            enter(player);
        } else if (hidePlayers) {
            for (Player other : plugin.getServer().getOnlinePlayers()) {
                if (other.getUniqueId().equals(player.getUniqueId())) {
                    continue;
                }
                if (waiting.containsKey(other.getUniqueId())) {
                    hideBothWays(player, other);
                } else if (!other.canSee(player)) {
                    // Left over from when they last left without a session (see quit). Showing
                    // only takes back this plugin's hiding; another plugin's stays.
                    onThreadOf(other, () -> other.showPlayer(plugin, player));
                }
            }
        }
    }

    private void enter(Player player) {
        UUID id = player.getUniqueId();
        if (waiting.putIfAbsent(id, player) != null) {
            return;
        }
        if (hidePlayers) {
            for (Player other : plugin.getServer().getOnlinePlayers()) {
                if (!other.getUniqueId().equals(id)) {
                    hideBothWays(player, other);
                }
            }
        }
        if (hideStats) {
            hideStats(player);
            // Again on the next tick: the server sends the real values once on its first tick
            // after the join.
            ScheduledTask task = player.getScheduler().runAtFixedRate(
                    plugin, repeat -> hideStats(player), null, 1, REFRESH_TICKS);
            if (task != null) {
                refresh.put(id, task);
            }
        }
    }

    /** The player got a session: they see the others and are seen again. Call it on their thread. */
    public void left(Player player) {
        UUID id = player.getUniqueId();
        if (waiting.remove(id) == null) {
            return;
        }
        stopRefresh(id);
        if (hideStats) {
            player.sendHealthUpdate();
            player.sendExperienceChange(player.getExp(), player.getLevel());
        }
        if (hidePlayers) {
            for (Player other : plugin.getServer().getOnlinePlayers()) {
                // Someone else still without a session stays hidden.
                if (!other.getUniqueId().equals(id) && !waiting.containsKey(other.getUniqueId())) {
                    showBothWays(player, other);
                }
            }
        }
    }

    /**
     * The player left the server. The others keep hiding them until they join again with a session:
     * showing a player who is leaving would send them to everyone's tab list once more.
     */
    public void quit(Player player) {
        UUID id = player.getUniqueId();
        if (waiting.remove(id) != null) {
            stopRefresh(id);
        }
    }

    public void prompt(Player player) {
        play(player, sounds.prompt());
    }

    public void failure(Player player) {
        play(player, sounds.failure());
    }

    public void success(Player player) {
        play(player, sounds.success());
    }

    private static void play(Player player, Key sound) {
        if (sound != null) {
            player.playSound(Sound.sound(sound, Sound.Source.MASTER, 1f, 1f), Sound.Emitter.self());
        }
    }

    private void stopRefresh(UUID id) {
        ScheduledTask task = refresh.remove(id);
        if (task != null) {
            task.cancel();
        }
    }

    /** Full health and hunger, no experience: only what the client is told. */
    private static void hideStats(Player player) {
        AttributeInstance max = player.getAttribute(Attribute.MAX_HEALTH);
        player.sendHealthUpdate(max == null ? 20 : max.getValue(), 20, 5f);
        player.sendExperienceChange(0f, 0);
    }

    /**
     * Each side runs on its own player's thread: the viewer's hidden list belongs to the viewer.
     * {@code player} is the caller, already on its thread.
     */
    private void hideBothWays(Player player, Player other) {
        player.hidePlayer(plugin, other);
        onThreadOf(other, () -> other.hidePlayer(plugin, player));
    }

    private void showBothWays(Player player, Player other) {
        player.showPlayer(plugin, other);
        onThreadOf(other, () -> other.showPlayer(plugin, player));
    }

    /**
     * Runs on the other player's thread: right away if this thread owns them (always on Paper), so a
     * player who joins is never added to their tab list first.
     */
    private void onThreadOf(Player other, Runnable action) {
        if (plugin.getServer().isOwnedByCurrentRegion(other)) {
            action.run();
        } else {
            other.getScheduler().run(plugin, task -> action.run(), null);
        }
    }
}
