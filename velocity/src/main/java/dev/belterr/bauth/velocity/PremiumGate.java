package dev.belterr.bauth.velocity;

import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.ResultedEvent;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.player.GameProfileRequestEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.util.GameProfile;
import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.account.AccountRepository;
import dev.belterr.bauth.core.account.PremiumMode;
import dev.belterr.bauth.core.premium.MojangNames;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.slf4j.Logger;

/**
 * Premium login on the proxy: the names whose account turned it on are verified by Mojang in
 * Velocity's own online-mode login ({@code forceOnlineMode}), one connection at a time, while the
 * proxy stays in offline mode for everyone else. The rules are the ones of the single-server
 * handshake:
 *
 * <ul>
 *   <li>Only registered names, with their exact capitalization, are ever sent to Mojang, and,
 *       with {@code premium.protect-names}, names without an account that a premium Minecraft
 *       account has, written as Mojang writes them; another capitalization of such a name is
 *       turned away, and so is every new name while Mojang cannot say.
 *   <li>A premium account can only join verified; failing the verification disconnects it.
 *   <li>An account waiting to become premium ({@code PENDING}) is verified once: if that fails,
 *       the request is dropped and the player joins with the password, so nobody locks themselves
 *       out. Velocity reports no failure, only success, so a verification that did not finish in
 *       {@link #TRIAL_SECONDS}, or before the same name connects again, counts as failed.
 * </ul>
 *
 * <p>A verification is not a login. The proxy only attests it to the backend, which logs the
 * player in, asks for the second factor or links a waiting account, as it would after its own
 * handshake.
 */
final class PremiumGate {

    static final long TRIAL_SECONDS = 30;
    /** How long a verified connection waits to become a player. */
    private static final long VERIFIED_SECONDS = 60;

    private record Trial(String name, long startedAtMillis) {
    }

    private record VerifiedConnection(UUID mojangId, long atMillis) {
    }

    private final AccountRepository accounts;
    /** The repository is not thread-safe: every call goes through this one thread. */
    private final ExecutorService database;
    private final ProxySettings settings;
    private final Clock clock;
    private final Logger logger;
    /** Verifications of waiting accounts in progress, by normalized name. */
    private final Map<String, Trial> trials = new ConcurrentHashMap<>();
    /** Verified by Mojang, until the connection becomes a player. */
    private final Map<InetSocketAddress, VerifiedConnection> verifiedConnections = new ConcurrentHashMap<>();
    /** Players Mojang verified, with their Mojang UUID, for as long as they are connected. */
    private final Map<UUID, UUID> verifiedPlayers = new ConcurrentHashMap<>();
    /** Protected names: asks Mojang about names without an account; {@code null} if off. */
    private final MojangNames premiumNames;
    /** Verified connections whose account could not be read: they are turned away at login. */
    private final Set<InetSocketAddress> unresolved = ConcurrentHashMap.newKeySet();

    PremiumGate(AccountRepository accounts, ExecutorService database, ProxySettings settings, Clock clock, Logger logger) {
        this.accounts = accounts;
        this.database = database;
        this.settings = settings;
        this.clock = clock;
        this.logger = logger;
        this.premiumNames = settings.protectNames() ? MojangNames.create() : null;
        if (premiumNames != null && premiumNames.isOverridden()) {
            logger.warn("Premium names are looked up at {} instead of Mojang", premiumNames.base());
        }
    }

    /** Decides, off the network thread, whether this connection goes through Mojang. */
    EventTask onPreLogin(PreLoginEvent event) {
        // Floodgate (before this) forces offline mode for Bedrock players: they cannot answer
        // Mojang's encryption, so they are never verified here, whatever their name.
        if (!event.getResult().isAllowed() || event.getResult().isForceOfflineMode()) {
            return null;
        }
        String name = event.getUsername();
        // The database lookup runs on its own thread; Mojang is asked off it, so a slow answer
        // never holds up other logins.
        CompletableFuture<Void> work = CompletableFuture.supplyAsync(() -> decide(event, name), database)
                .thenCompose(unregistered -> unregistered && premiumNames != null
                        ? protect(event, name) : CompletableFuture.<Void>completedFuture(null))
                .exceptionally(failure -> {
                    // Fail closed: without the lookup a premium name could join as an offline client.
                    logger.error("Could not check the account of {}", name, failure);
                    deny(event, "internal");
                    return null;
                });
        return EventTask.resumeWhenComplete(work);
    }

    private void deny(PreLoginEvent event, String messageKey) {
        event.setResult(PreLoginEvent.PreLoginComponentResult.denied(
                Component.text(settings.message(messageKey), NamedTextColor.RED)));
    }

    /** Protected names: a name without an account that a premium account has must be verified as it. */
    private CompletableFuture<Void> protect(PreLoginEvent event, String name) {
        return premiumNames.lookup(name).handle((premiumName, failure) -> {
            if (failure != null) {
                // Fail closed: letting it register unchecked could hand a premium name to an offline player.
                Throwable cause = failure instanceof java.util.concurrent.CompletionException ? failure.getCause() : failure;
                logger.warn("Rejected {}: could not check with Mojang whether the name is premium ({})", name,
                        cause.getMessage());
                deny(event, "premium-name-unchecked");
            } else if (premiumName.isPresent() && !premiumName.get().equals(name)) {
                // The official launcher always sends the name as Mojang writes it: this is not its owner.
                logger.info("Rejected {}: the name belongs to the premium account {}", name, premiumName.get());
                deny(event, "premium-name");
            } else if (premiumName.isPresent()) {
                event.setResult(PreLoginEvent.PreLoginComponentResult.forceOnlineMode());
            }
            return null;
        });
    }

    /** @return whether the name has no account */
    private boolean decide(PreLoginEvent event, String name) {
        Trial unfinished = trials.remove(Account.normalize(name));
        Optional<Account> found = accounts.findByName(name);
        if (found.isEmpty()) {
            // Never sent to Mojang, unless premium names are protected.
            return true;
        }
        Account account = found.get();
        if (account.premiumMode() == PremiumMode.PENDING && (unfinished != null || !account.name().equals(name))) {
            // The last verification never finished, or this is another capitalization, which can
            // never be linked: the request is dropped, as on a single server.
            accounts.updatePremium(account.name(), PremiumMode.OFFLINE, account.premiumId());
            logger.info("{} could not be verified as premium ({}): premium login stays off", account.name(),
                    unfinished != null ? "the last attempt did not finish" : "another capitalization");
            return false;
        }
        if (!account.name().equals(name)) {
            if (account.premiumMode() == PremiumMode.PREMIUM) {
                // Verified first, as on a single server: the owner may have changed the
                // capitalization of their name on Mojang, which the backend follows. Anyone else
                // is turned away by the backend.
                event.setResult(PreLoginEvent.PreLoginComponentResult.forceOnlineMode());
            }
            return false;
        }
        switch (account.premiumMode()) {
            case PREMIUM -> event.setResult(PreLoginEvent.PreLoginComponentResult.forceOnlineMode());
            case PENDING -> {
                trials.put(Account.normalize(name), new Trial(name, clock.millis()));
                event.setResult(PreLoginEvent.PreLoginComponentResult.forceOnlineMode());
            }
            case OFFLINE -> {
            }
        }
        return false;
    }

    /**
     * Mojang verified the connection: the player plays with their account's UUID, so they keep
     * their data, and Mojang's skin. As on a single server, a name without an account gets the
     * UUID {@code premium.uuid-type} says, and one whose Mojang account is linked to a premium
     * account under another name (a premium name change, which the backend follows) gets that
     * account's UUID.
     */
    EventTask onGameProfile(GameProfileRequestEvent event) {
        if (!event.isOnlineMode()) {
            return null;
        }
        String name = event.getUsername();
        trials.remove(Account.normalize(name));
        GameProfile mojang = event.getOriginalProfile();
        InetSocketAddress address = event.getConnection().getRemoteAddress();
        verifiedConnections.put(address, new VerifiedConnection(mojang.getId(), clock.millis()));
        UUID offline = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        CompletableFuture<Void> work = CompletableFuture
                .supplyAsync(() -> uniqueId(name, offline, mojang), database)
                .handle((uniqueId, failure) -> {
                    if (failure != null) {
                        // Never a guess: the wrong UUID would show the player someone else's data, or none.
                        logger.error("Could not read the account of {}: it is turned away", name, failure);
                        unresolved.add(address);
                        uniqueId = offline;
                    }
                    event.setGameProfile(new GameProfile(uniqueId, name, mojang.getProperties()));
                    return null;
                });
        return EventTask.resumeWhenComplete(work);
    }

    private UUID uniqueId(String name, UUID offline, GameProfile mojang) {
        Optional<Account> account = accounts.findByName(name);
        if (account.isPresent()) {
            // An account still waiting to become premium joins with the UUID it has played with so
            // far; the backend stores it when it links the account. The stored one may differ
            // until then, in accounts imported from AuthMe.
            return account.get().premiumMode() == PremiumMode.PREMIUM ? account.get().uniqueId() : offline;
        }
        Optional<Account> linked = accounts.findByPremiumId(mojang.getId());
        if (linked.isPresent() && linked.get().premiumMode() == PremiumMode.PREMIUM && name.equals(mojang.getName())) {
            return linked.get().uniqueId();
        }
        return settings.uuidType().forNewAccount(offline, mojang.getId());
    }

    /** Turns away a verified connection whose account could not be read. */
    void onLogin(LoginEvent event) {
        if (unresolved.remove(event.getPlayer().getRemoteAddress())) {
            event.setResult(ResultedEvent.ComponentResult.denied(
                    Component.text(settings.message("internal"), NamedTextColor.RED)));
        }
    }

    void onPostLogin(Player player) {
        VerifiedConnection verified = verifiedConnections.remove(player.getRemoteAddress());
        if (verified != null) {
            verifiedPlayers.put(player.getUniqueId(), verified.mojangId());
        }
    }

    void onDisconnect(Player player) {
        verifiedPlayers.remove(player.getUniqueId());
        verifiedConnections.remove(player.getRemoteAddress());
        unresolved.remove(player.getRemoteAddress());
    }

    /** The Mojang UUID this player was verified as, on this connection. */
    Optional<UUID> mojangId(Player player) {
        return Optional.ofNullable(verifiedPlayers.get(player.getUniqueId()));
    }

    /** Called every minute: verifications that never finished drop their account's request. */
    void cleanUp() {
        long now = clock.millis();
        if (premiumNames != null) {
            premiumNames.cleanUp();
        }
        for (Iterator<Map.Entry<String, Trial>> it = trials.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, Trial> entry = it.next();
            Trial trial = entry.getValue();
            if (now - trial.startedAtMillis() >= TRIAL_SECONDS * 1000 && trials.remove(entry.getKey(), trial)) {
                database.execute(() -> dropRequest(trial.name()));
            }
        }
        verifiedConnections.values().removeIf(verified -> now - verified.atMillis() > VERIFIED_SECONDS * 1000);
    }

    private void dropRequest(String name) {
        try {
            Optional<Account> account = accounts.findByName(name);
            if (account.isPresent() && account.get().premiumMode() == PremiumMode.PENDING) {
                accounts.updatePremium(account.get().name(), PremiumMode.OFFLINE, account.get().premiumId());
                logger.info("{} could not be verified as premium (the attempt did not finish): premium login stays off",
                        name);
            }
        } catch (RuntimeException e) {
            logger.error("Could not drop the premium request of {}", name, e);
        }
    }
}
