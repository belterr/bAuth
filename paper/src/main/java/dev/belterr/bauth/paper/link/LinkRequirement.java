package dev.belterr.bauth.paper.link;

import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.auth.LinkChannel;
import dev.belterr.bauth.paper.config.Messages;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * Mandatory linking ({@code link.required}): a logged-in player whose account lacks the required
 * email or Discord link stays restricted, allowed only {@code /account}, until they link it or the
 * time limit kicks them.
 *
 * <p>The state is kept per account name and recomputed at every login, before the session is
 * opened, so there is no moment when the player is free.
 */
public final class LinkRequirement {

    /** What an account needs linked. */
    public enum Required {
        NONE, EMAIL, DISCORD, ANY;

        public static Required parse(String text) {
            return switch (text.strip().toLowerCase(Locale.ROOT)) {
                case "none", "" -> NONE;
                case "email" -> EMAIL;
                case "discord" -> DISCORD;
                case "any" -> ANY;
                default -> throw new IllegalArgumentException(
                        "link.required must be none, email, discord or any, not '" + text + "'");
            };
        }

        /** Whether an account with these links meets it. */
        public boolean satisfiedBy(String email, String discordId) {
            return switch (this) {
                case NONE -> true;
                case EMAIL -> email != null;
                case DISCORD -> discordId != null;
                case ANY -> email != null || discordId != null;
            };
        }
    }

    private static final long REMINDER_TICKS = 10 * 20;

    private final Plugin plugin;
    private final Required required;
    private final Duration timeLimit;
    private final Messages messages;
    private final Logger logger;
    /** Normalized names of accounts that must link before playing. */
    private final Set<String> mustLink = ConcurrentHashMap.newKeySet();
    private final Map<UUID, ScheduledTask[]> tasks = new ConcurrentHashMap<>();
    /** Set in network mode, after both exist. */
    private volatile dev.belterr.bauth.paper.network.NetworkMode network;

    public void useNetwork(dev.belterr.bauth.paper.network.NetworkMode network) {
        this.network = network;
    }

    public LinkRequirement(Plugin plugin, Required required, Duration timeLimit, Messages messages, Logger logger) {
        this.plugin = plugin;
        this.required = required;
        this.timeLimit = timeLimit;
        this.messages = messages;
        this.logger = logger;
    }

    public boolean enabled() {
        return required != Required.NONE;
    }

    /**
     * Records whether this account must link, from its current links. Called at every login,
     * before the session is opened.
     */
    public void update(String name, Account account) {
        if (enabled() && (account == null || !required.satisfiedBy(account.email(), account.discordId()))) {
            mustLink.add(Account.normalize(name));
        } else {
            mustLink.remove(Account.normalize(name));
        }
    }

    public boolean mustLink(String name) {
        return mustLink.contains(Account.normalize(name));
    }

    /**
     * Whether removing that link would leave the account without what is required, given the
     * other link it has.
     */
    public boolean blocksUnlink(LinkChannel channel, Account account) {
        String email = channel == LinkChannel.EMAIL ? null : account.email();
        String discord = channel == LinkChannel.DISCORD ? null : account.discordId();
        return !required.satisfiedBy(email, discord);
    }

    /** After a link was added: frees the player at once if it was what was missing. */
    public void linked(Player player, Account account) {
        if (!mustLink(player.getName())) {
            return;
        }
        update(player.getName(), account);
        if (!mustLink(player.getName())) {
            stop(player);
            player.sendMessage(messages.get("link.done"));
            logger.info("{} linked what this server requires and can play", player.getName());
        }
    }

    /** On entering the world: tells a player who must link what to do, and starts the time limit. */
    public void start(Player player) {
        if (!mustLink(player.getName())) {
            return;
        }
        stop(player);
        remind(player);
        ScheduledTask reminder = player.getScheduler().runAtFixedRate(
                plugin, task -> remind(player), null, REMINDER_TICKS, REMINDER_TICKS);
        ScheduledTask kick = player.getScheduler().runDelayed(plugin, task -> {
            if (mustLink(player.getName())) {
                if (network != null) {
                    // Otherwise the proxy would send them on to another server, where the time starts again.
                    network.loggedOut(player);
                }
                player.kick(messages.get("kick.link-timeout"));
            }
        }, null, Math.max(1, timeLimit.toSeconds() * 20));
        tasks.put(player.getUniqueId(), new ScheduledTask[] {reminder, kick});
    }

    public void remind(Player player) {
        player.sendMessage(messages.get("link.required-" + required.name().toLowerCase(Locale.ROOT),
                net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed(
                        "minutes", Long.toString(Math.max(1, timeLimit.toMinutes())))));
    }

    /** Stops the reminder and the time limit, for example when the player leaves. */
    public void stop(Player player) {
        ScheduledTask[] running = tasks.remove(player.getUniqueId());
        if (running != null) {
            for (ScheduledTask task : running) {
                if (task != null) {
                    task.cancel();
                }
            }
        }
    }
}
