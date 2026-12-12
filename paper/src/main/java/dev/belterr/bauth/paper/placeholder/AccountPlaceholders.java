package dev.belterr.bauth.paper.placeholder;

import dev.belterr.bauth.api.AccountInfo;
import dev.belterr.bauth.api.BAuthApi;
import dev.belterr.bauth.api.event.BAuthLoginEvent;
import dev.belterr.bauth.api.event.BAuthRegisterEvent;
import dev.belterr.bauth.api.event.BAuthUnregisterEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * The values of bAuth's placeholders ({@code %bauth_<name>%}), without any PlaceholderAPI
 * type so it can be tested alone.
 *
 * <p>Scoreboards and tab lists ask for placeholders many times a second and from any thread, so a
 * value never waits for the database or touches the player: {@code logged_in} comes from the
 * sessions in memory, and the account fields from a copy per online player. The copy is loaded at
 * join, again after the player logs in or registers, and in the background when a request finds
 * it older than {@link #REFRESH}, which covers every other way an account changes ({@code /2fa},
 * {@code /premium}, admin commands, another server of the network), one load at a time per player.
 * Nothing about IPs or email addresses is offered.
 */
public final class AccountPlaceholders implements Listener {

    /** How old the copy of an account may be before a request loads it again. */
    public static final Duration REFRESH = Duration.ofSeconds(10);

    /** Every placeholder, without the {@code bauth_} prefix. */
    public static final List<String> NAMES = List.of("logged_in", "registered", "premium", "bedrock", "two_factor",
            "email_linked", "discord_linked", "registered_date", "last_login_date", "version");

    /** How booleans and dates are written: PlaceholderAPI's settings, which the owner may change. */
    public record Format(String yes, String no, Function<Instant, String> date) {
    }

    private static final class Entry {
        final String name;
        /** Null until the first load ends. */
        volatile Optional<AccountInfo> account;
        volatile long loadedAt;
        final AtomicBoolean loading = new AtomicBoolean();
        /** A change came while loading: the load in flight may have read the account before it. */
        final AtomicBoolean again = new AtomicBoolean();

        Entry(String name) {
            this.name = name;
        }
    }

    private final BAuthApi api;
    private final LongSupplier nanoTime;
    private final Map<UUID, Entry> online = new ConcurrentHashMap<>();

    public AccountPlaceholders(BAuthApi api) {
        this(api, System::nanoTime);
    }

    AccountPlaceholders(BAuthApi api, LongSupplier nanoTime) {
        this.api = api;
        this.nanoTime = nanoTime;
    }

    /**
     * @param playerId the player asked about, or null when there is none (only {@code version} answers then)
     * @return the value; empty for a player who is not online or whose account is still loading; null for a
     *         name that is not one of bAuth's placeholders, which PlaceholderAPI leaves as it was written
     */
    public String value(UUID playerId, String params, Format format) {
        String name = params == null ? "" : params.toLowerCase(java.util.Locale.ROOT);
        if (!NAMES.contains(name)) {
            return null;
        }
        if (name.equals("version")) {
            return api.version();
        }
        if (playerId == null) {
            return "";
        }
        if (name.equals("logged_in")) {
            return bool(api.isAuthenticated(playerId), format);
        }
        Entry entry = online.get(playerId);
        if (entry == null) {
            return "";
        }
        if (nanoTime.getAsLong() - entry.loadedAt > REFRESH.toNanos()) {
            load(entry, false);
        }
        Optional<AccountInfo> account = entry.account;
        if (account == null) {
            return "";
        }
        if (name.equals("registered")) {
            return bool(account.isPresent(), format);
        }
        if (account.isEmpty()) {
            return name.endsWith("_date") ? "" : format.no();
        }
        AccountInfo info = account.get();
        return switch (name) {
            case "premium" -> bool(info.premium(), format);
            case "bedrock" -> bool(info.bedrock(), format);
            case "two_factor" -> bool(info.twoFactor(), format);
            case "email_linked" -> bool(info.emailLinked(), format);
            case "discord_linked" -> bool(info.discordLinked(), format);
            case "registered_date" -> format.date().apply(info.registeredAt());
            case "last_login_date" -> info.lastLoginAt().map(format.date()).orElse("");
            default -> null;
        };
    }

    private static String bool(boolean value, Format format) {
        return value ? format.yes() : format.no();
    }

    /** Starts copying the account of a player who joined. */
    void track(UUID playerId, String name) {
        Entry entry = new Entry(name);
        online.put(playerId, entry);
        load(entry, false);
    }

    void forget(UUID playerId) {
        online.remove(playerId);
    }

    /** Loads the account of a player again now, after something changed it. */
    void changed(UUID playerId) {
        Entry entry = online.get(playerId);
        if (entry != null) {
            load(entry, true);
        }
    }

    void changed(String name) {
        online.forEach((id, entry) -> {
            if (entry.name.equalsIgnoreCase(name)) {
                load(entry, true);
            }
        });
    }

    /**
     * One load at a time per player; a failed one keeps the last copy until the next refresh. A
     * change during a load ({@code changed}) starts one more load when it ends.
     */
    private void load(Entry entry, boolean change) {
        if (!entry.loading.compareAndSet(false, true)) {
            if (change) {
                entry.again.set(true);
                // The load may have ended between the two lines: then nobody would see the flag.
                if (entry.loading.compareAndSet(false, true)) {
                    entry.again.set(false);
                } else {
                    return;
                }
            } else {
                return;
            }
        }
        CompletableFuture<Optional<AccountInfo>> lookup;
        try {
            lookup = api.account(entry.name);
        } catch (RuntimeException e) {
            entry.loadedAt = nanoTime.getAsLong();
            entry.loading.set(false);
            return;
        }
        lookup.whenComplete((account, failure) -> {
            if (failure == null) {
                entry.account = account;
            }
            entry.loadedAt = nanoTime.getAsLong();
            entry.loading.set(false);
            if (entry.again.getAndSet(false)) {
                load(entry, false);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        track(event.getPlayer().getUniqueId(), event.getPlayer().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        forget(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onLogin(BAuthLoginEvent event) {
        changed(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRegister(BAuthRegisterEvent event) {
        changed(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onUnregister(BAuthUnregisterEvent event) {
        changed(event.getName());
    }
}
