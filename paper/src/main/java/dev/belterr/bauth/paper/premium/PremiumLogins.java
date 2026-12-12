package dev.belterr.bauth.paper.premium;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.account.PremiumMode;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.DomainNames;
import dev.belterr.bauth.core.auth.PremiumResult;
import dev.belterr.bauth.core.premium.MojangNames;
import dev.belterr.bauth.core.premium.UuidType;
import dev.belterr.bauth.paper.config.Messages;
import java.net.SocketAddress;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.slf4j.Logger;

/**
 * Decides which names need Mojang's verification and remembers the connections that passed it.
 *
 * <p>A connection logs in without a password only if, on that same connection, Mojang verified
 * the client and the account is linked to that Mojang account. Never by name or IP alone.
 * Connections are keyed by their socket address, which stays the same in every phase, and every
 * entry also names the player it was made for: it never applies to another name.
 *
 * <p>On a single server the verification is bAuth's own handshake. In network mode it is the
 * bAuth proxy's online-mode login, which the proxy attests in a signed ticket
 * ({@link #attested}); the rest is the same.
 */
public final class PremiumLogins implements PremiumHandshake.Policy, Listener {

    private static final long LOOKUP_SECONDS = 15;

    private final AuthService service;
    private final Messages messages;
    private final Logger logger;

    /** Verified in the handshake, waiting for the pre-login event. */
    private final Map<SocketAddress, MojangSessions.VerifiedProfile> handshakes = new ConcurrentHashMap<>();

    /** A verified connection and the name it joined with. */
    private record Verified(String name, MojangSessions.VerifiedProfile profile, long atMillis) {
        Verified(String name, MojangSessions.VerifiedProfile profile) {
            this(name, profile, System.currentTimeMillis());
        }
    }

    /**
     * Longer than any login (time limit plus the code step). An entry is normally cleared when the
     * player leaves; this only covers a connection that ended before joining the world.
     */
    private static final long ENTRY_MILLIS = TimeUnit.MINUTES.toMillis(30);

    /** Verified for an account waiting to become premium: linked after a password login. */
    private final Map<SocketAddress, Verified> pendingLinks = new ConcurrentHashMap<>();

    /** Passed the pre-login event: these connections log in without a password. */
    private final Map<SocketAddress, Verified> verified = new ConcurrentHashMap<>();

    /** Names by join address or protected names: connections whose premium account was just created. */
    private final Map<SocketAddress, Verified> registered = new ConcurrentHashMap<>();

    /** Protected names: asks Mojang about names without an account; {@code null} if not done here. */
    private final MojangNames premiumNames;
    /** Protected names: a verified name without an account gets a premium account. */
    private final boolean protectNames;
    /** Whether Floodgate is on this server, so connections with its data are left to it. */
    private final boolean floodgate;
    /** The UUID of accounts created as premium here; in network mode the proxy chooses it. */
    private final UuidType uuidType;
    /** Told the old name of an account that followed a premium name change. */
    private volatile Consumer<String> renamed = oldName -> { };

    /**
     * @param premiumNames asks Mojang about names without an account ({@code premium.protect-names}
     *     on a single server), or {@code null}
     * @param protectNames whether {@code premium.protect-names} is on: a verified connection whose
     *     name has no account gets a premium account (in network mode the proxy asks Mojang)
     * @param floodgate whether Floodgate is installed on this server
     * @param uuidType the UUID of accounts created as premium ({@code premium.uuid-type})
     */
    public PremiumLogins(AuthService service, Messages messages, Logger logger, MojangNames premiumNames,
            boolean protectNames, boolean floodgate, UuidType uuidType) {
        this.service = service;
        this.messages = messages;
        this.logger = logger;
        this.premiumNames = premiumNames;
        this.protectNames = protectNames;
        this.floodgate = floodgate;
        this.uuidType = uuidType;
    }

    /** Called with the old name after an account follows a premium name change, to clean up after it. */
    public void onRenamed(Consumer<String> renamed) {
        this.renamed = renamed;
    }

    /**
     * Registered names are verified as their account says. A name without an account joins as
     * offline and can register, unless names are protected: then a name that belongs to a premium
     * Minecraft account must be verified, with the capitalization Mojang gives it.
     */
    @Override
    public CompletableFuture<PremiumHandshake.Join> decide(String name, String host) {
        if (floodgate && PremiumHandshake.hasFloodgateData(host)) {
            // Floodgate, after this handler, takes the connection over: a Bedrock player (its name
            // may equal a premium one) or invalid data it refuses. Never verified here.
            return CompletableFuture.completedFuture(
                    new PremiumHandshake.Join(PremiumHandshake.Mode.OFFLINE, name, PremiumHandshake.Reason.ACCOUNT));
        }
        DomainNames names = service.domainNames();
        if (names != null) {
            // By address: verified by Mojang through a premium address, offline everywhere else.
            // The account's premium mode does not matter: the tag keeps the two kinds of names apart.
            boolean premium = names.isPremiumHost(host);
            return CompletableFuture.completedFuture(new PremiumHandshake.Join(
                    premium ? PremiumHandshake.Mode.REQUIRED : PremiumHandshake.Mode.OFFLINE,
                    names.joinName(name, premium), PremiumHandshake.Reason.ADDRESS));
        }
        return service.find(name).thenCompose(account -> {
            if (account.isPresent()) {
                PremiumHandshake.Mode mode = switch (account.get().premiumMode()) {
                    case PREMIUM -> PremiumHandshake.Mode.REQUIRED;
                    case PENDING -> PremiumHandshake.Mode.TRIAL;
                    case OFFLINE -> PremiumHandshake.Mode.OFFLINE;
                };
                return CompletableFuture.completedFuture(new PremiumHandshake.Join(mode, name, PremiumHandshake.Reason.ACCOUNT));
            }
            if (premiumNames == null) {
                return CompletableFuture.completedFuture(
                        new PremiumHandshake.Join(PremiumHandshake.Mode.OFFLINE, name, PremiumHandshake.Reason.ACCOUNT));
            }
            return premiumNames.lookup(name).handle((premiumName, failure) -> protectedJoin(name, premiumName, failure));
        });
    }

    /** Protected names: how a name without an account joins, from Mojang's answer. */
    private PremiumHandshake.Join protectedJoin(String name, Optional<String> premiumName, Throwable failure) {
        if (failure != null) {
            // Fail closed: letting it register unchecked could hand a premium name to an offline player.
            Throwable cause = failure instanceof java.util.concurrent.CompletionException ? failure.getCause() : failure;
            logger.warn("Rejected {}: could not check with Mojang whether the name is premium ({})", name, cause.getMessage());
            return PremiumHandshake.Join.refused(name, "kick.premium-name-unchecked");
        }
        if (premiumName.isEmpty()) {
            return new PremiumHandshake.Join(PremiumHandshake.Mode.OFFLINE, name, PremiumHandshake.Reason.ACCOUNT);
        }
        if (!premiumName.get().equals(name)) {
            // The official launcher always sends the name as Mojang writes it: this is not its owner.
            logger.info("Rejected {}: the name belongs to the premium account {}", name, premiumName.get());
            return PremiumHandshake.Join.refused(name, "kick.premium-name");
        }
        return new PremiumHandshake.Join(PremiumHandshake.Mode.REQUIRED, name, PremiumHandshake.Reason.PREMIUM_NAME);
    }

    @Override
    public void verified(SocketAddress address, String requestedName, MojangSessions.VerifiedProfile profile) {
        handshakes.put(address, profile);
    }

    @Override
    public void failed(String requestedName, PremiumHandshake.Mode mode, PremiumHandshake.Reason reason,
            PremiumHandshake.Failure failure) {
        if (mode == PremiumHandshake.Mode.TRIAL) {
            // The client could not prove it owns the premium account: the request is dropped and
            // the account stays as it was, with its password.
            service.cancelPendingPremium(requestedName).whenComplete((result, error) -> {
                if (error != null) {
                    logger.error("Could not cancel the premium request of {}", requestedName, error);
                } else if (result == PremiumResult.SUCCESS) {
                    logger.info("{} could not be verified as premium ({}): premium login stays off",
                            requestedName, describe(failure));
                }
            });
        } else if (reason == PremiumHandshake.Reason.PREMIUM_NAME) {
            logger.info("Rejected {}: the name belongs to a premium Minecraft account and the connection could not "
                    + "be verified ({})", requestedName, describe(failure));
        } else {
            logger.info("Rejected {}: the name is premium and the connection could not be verified ({})",
                    requestedName, describe(failure));
        }
    }

    private static String describe(PremiumHandshake.Failure failure) {
        return switch (failure) {
            case REJECTED -> "Mojang did not confirm the account";
            case UNAVAILABLE -> "Mojang could not be reached";
            case LEFT -> "the client left during the verification";
        };
    }

    /** Runs first: the rest of the plugin sees the profile already set. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        MojangSessions.VerifiedProfile profile = handshakes.remove(event.getConnection().getAddress());
        if (profile != null) {
            accept(event, profile, true);
        }
    }

    /**
     * Network mode: the bAuth proxy verified this connection with Mojang and said so in a
     * ticket the caller already checked. Called from the caller's pre-login handler. The proxy
     * already chose the player's UUID, and its ticket is bound to it: it is never changed here.
     */
    public void attested(AsyncPlayerPreLoginEvent event, MojangSessions.VerifiedProfile profile) {
        accept(event, profile, false);
    }

    /**
     * @param chooseUuid whether this server chooses the UUID the player plays with: the account's,
     *     or for a new account the one {@code premium.uuid-type} says. Not in network mode.
     */
    private void accept(AsyncPlayerPreLoginEvent event, MojangSessions.VerifiedProfile profile, boolean chooseUuid) {
        SocketAddress address = event.getConnection().getAddress();
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return;
        }
        String name = event.getName();
        try {
            Optional<Account> account = service.find(name).get(LOOKUP_SECONDS, TimeUnit.SECONDS);
            if (account.isEmpty()) {
                if (service.domainNames() != null || protectNames) {
                    registerVerified(event, profile, chooseUuid);
                }
                return; // Otherwise, deleted since the handshake: joins like any other name.
            }
            if (!account.get().name().equals(name)) {
                // The owner may have changed the capitalization of their name on Mojang.
                Optional<AuthService.Renamed> renamed = followNameChange(event, profile);
                if (renamed.isPresent()) {
                    loggedInRenamed(event, profile, renamed.get(), chooseUuid);
                    return;
                }
                // Another capitalization: it is rejected later, and it must never be linked.
                if (account.get().premiumMode() == PremiumMode.PENDING) {
                    service.cancelPendingPremium(name);
                }
                return;
            }
            if (account.get().premiumMode() == PremiumMode.OFFLINE && service.domainNames() != null) {
                // By address, an account with a password: the same as /premium, so the password
                // is asked once and then the account is linked.
                service.requestPremium(name).get(LOOKUP_SECONDS, TimeUnit.SECONDS);
                pendingLinks.put(address, new Verified(name, profile));
                return;
            }
            if (account.get().premiumMode() == PremiumMode.PENDING) {
                // Mojang proved who owns the name there, not who owns this account: the password
                // decides. The link is made after it, on this same connection.
                pendingLinks.put(address, new Verified(name, profile));
                return;
            }
            PremiumResult result = service.confirmPremium(name, profile.id(), event.getAddress().getHostAddress())
                    .get(LOOKUP_SECONDS, TimeUnit.SECONDS);
            if (result == PremiumResult.SUCCESS) {
                setProfile(event, profile, chooseUuid ? account.get().uniqueId() : event.getUniqueId());
                verified.put(address, new Verified(name, profile));
            } else if (result == PremiumResult.OTHER_ACCOUNT) {
                logger.warn("Rejected {}: Mojang verified the premium account {}, but the name is linked to another one",
                        name, profile.id());
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.premium-other-account"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.internal"));
        } catch (ExecutionException | TimeoutException e) {
            logger.error("Could not check the premium account of {}", name, e);
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.internal"));
        }
    }

    /**
     * Names by join address or protected names: a verified name without an account gets a premium
     * account without a password, and logs in.
     */
    private void registerVerified(AsyncPlayerPreLoginEvent event, MojangSessions.VerifiedProfile profile,
            boolean chooseUuid) throws InterruptedException, ExecutionException, TimeoutException {
        String name = event.getName();
        boolean byAddress = service.domainNames() != null;
        if (!byAddress && !profile.name().equals(name)) {
            // Protected names only verify the name exactly as Mojang writes it; another
            // capitalization would take the name from its owner's launcher.
            logger.warn("Rejected {}: Mojang verified the premium account {} as {}", name, profile.id(), profile.name());
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.premium-name"));
            return;
        }
        UUID uniqueId = chooseUuid ? uuidType.forNewAccount(event.getUniqueId(), profile.id()) : event.getUniqueId();
        AuthService.PremiumRegistration result = service.registerPremium(
                name, uniqueId, profile.id(), event.getAddress().getHostAddress())
                .get(LOOKUP_SECONDS, TimeUnit.SECONDS);
        switch (result) {
            case REGISTERED -> {
                logger.info(byAddress ? "{} registered as premium (Mojang UUID {}), joining through a premium address"
                        : "{} registered as premium (Mojang UUID {}): the name belongs to that premium account", name, profile.id());
                setProfile(event, profile, uniqueId);
                Verified entry = new Verified(name, profile);
                verified.put(event.getConnection().getAddress(), entry);
                registered.put(event.getConnection().getAddress(), entry);
            }
            case TAKEN -> { } // Registered in the meantime: joins like any other name.
            case LINKED_ELSEWHERE -> {
                Optional<AuthService.Renamed> renamed = followNameChange(event, profile);
                if (renamed.isPresent()) {
                    loggedInRenamed(event, profile, renamed.get(), chooseUuid);
                    return;
                }
                logger.warn("Rejected {}: the premium account {} is already linked to another name", name, profile.id());
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.premium-linked-elsewhere"));
            }
            case TOO_MANY_ACCOUNTS -> event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    messages.error(dev.belterr.bauth.core.auth.AuthResult.TOO_MANY_ACCOUNTS));
        }
    }

    /**
     * The verified Mojang account is linked to a premium account with another name: its owner
     * changed their name on Mojang. Only followed if the name joining is the one Mojang gives
     * (with the premium tag, by join address); the new name must have no account.
     */
    private Optional<AuthService.Renamed> followNameChange(AsyncPlayerPreLoginEvent event,
            MojangSessions.VerifiedProfile profile) throws InterruptedException, ExecutionException, TimeoutException {
        String name = event.getName();
        DomainNames names = service.domainNames();
        String mojangName = names == null ? profile.name() : names.joinName(profile.name(), true);
        if (!name.equals(mojangName)) {
            return Optional.empty();
        }
        return service.followNameChange(name, profile.id()).get(LOOKUP_SECONDS, TimeUnit.SECONDS);
    }

    /** After a premium name change: the player logs in as the account, with its UUID and data. */
    private void loggedInRenamed(AsyncPlayerPreLoginEvent event, MojangSessions.VerifiedProfile profile,
            AuthService.Renamed renamed, boolean chooseUuid) {
        String name = event.getName();
        Account account = renamed.account();
        logger.info("{} changed their premium name to {} (Mojang UUID {}): the account was renamed and keeps UUID {}",
                renamed.oldName(), name, profile.id(), account.uniqueId());
        if (!chooseUuid && !account.uniqueId().equals(event.getUniqueId())) {
            logger.warn("The bAuth proxy gave {} the UUID {} instead of the account's {}: update the proxy's bAuth",
                    name, event.getUniqueId(), account.uniqueId());
        }
        setProfile(event, profile, chooseUuid ? account.uniqueId() : event.getUniqueId());
        verified.put(event.getConnection().getAddress(), new Verified(name, profile));
        this.renamed.accept(renamed.oldName());
    }

    /** Whether the premium account of this connection was created when it joined. */
    public boolean wasRegistered(SocketAddress address, String name) {
        Verified entry = registered.get(address);
        return entry != null && entry.name().equals(name);
    }

    /**
     * After a password login on this connection: if Mojang verified it for an account waiting to
     * become premium, links the account now.
     *
     * @param uniqueId the UUID the player is playing with, which the account keeps as premium
     * @return the message for the player, or {@code null} if nothing happened
     */
    public CompletableFuture<String> afterPasswordLogin(SocketAddress address, String name, UUID uniqueId) {
        Verified entry = pendingLinks.remove(address);
        if (entry == null || !entry.name().equals(name)) {
            return CompletableFuture.completedFuture(null);
        }
        MojangSessions.VerifiedProfile profile = entry.profile();
        return service.linkPremium(name, profile.id(), uniqueId).thenApply(result -> switch (result) {
            case SUCCESS -> {
                logger.info("{} turned premium login on (Mojang UUID {})", name, profile.id());
                yield "premium.linked";
            }
            case LINKED_ELSEWHERE -> {
                logger.warn("{} could not become premium: the premium account {} is already linked to another name",
                        name, profile.id());
                service.cancelPendingPremium(name);
                yield "premium.linked-elsewhere";
            }
            default -> null;
        });
    }
    /**
     * The player plays with the account's UUID (for an account made with a password, the one the
     * server already used for the name, so they keep their inventory and data), and Mojang's skin.
     */
    private static void setProfile(AsyncPlayerPreLoginEvent event, MojangSessions.VerifiedProfile profile, UUID uniqueId) {
        PlayerProfile replaced = Bukkit.createProfile(uniqueId, event.getName());
        for (MojangSessions.Property property : profile.properties()) {
            replaced.setProperty(new ProfileProperty(property.name(), property.value(), property.signature()));
        }
        event.setPlayerProfile(replaced);
    }

    /**
     * Whether Mojang verified this connection for an account waiting to become premium. Such a
     * connection must log in with the password, even with a session, or the link never happens.
     */
    public boolean awaitsPassword(SocketAddress address, String name) {
        Verified entry = pendingLinks.get(address);
        return entry != null && entry.name().equals(name);
    }

    /** Whether Mojang verified this connection for the premium account linked to its name. */
    public boolean isVerified(SocketAddress address, String name) {
        Verified entry = verified.get(address);
        return entry != null && entry.name().equals(name);
    }

    /**
     * Behind a proxy there is no handshake to clear the entries when the connection closes: a
     * player leaving clears them here (on a single server too, harmlessly).
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        forget(event.getPlayer().getConnection().getAddress());
    }

    /** Called every minute. */
    public void cleanUp() {
        if (premiumNames != null) {
            premiumNames.cleanUp();
        }
        long oldest = System.currentTimeMillis() - ENTRY_MILLIS;
        pendingLinks.values().removeIf(entry -> entry.atMillis() < oldest);
        verified.values().removeIf(entry -> entry.atMillis() < oldest);
        registered.values().removeIf(entry -> entry.atMillis() < oldest);
    }

    /** A connection started or ended: nothing verified before can apply to it. */
    @Override
    public void forget(SocketAddress address) {
        handshakes.remove(address);
        pendingLinks.remove(address);
        verified.remove(address);
        registered.remove(address);
    }
}
