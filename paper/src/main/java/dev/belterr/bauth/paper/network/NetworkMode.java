package dev.belterr.bauth.paper.network;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.account.PremiumMode;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.core.network.NetworkTokens;
import dev.belterr.bauth.core.network.NetworkTokens.Claims;
import dev.belterr.bauth.core.network.NetworkTokens.Purpose;
import dev.belterr.bauth.core.network.Nonces;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.premium.MojangSessions;
import dev.belterr.bauth.paper.premium.PremiumLogins;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * The backend side of network mode: reads the ticket the bAuth proxy plugin puts in the profile
 * of a player who already logged in on the network, and tells the proxy when a player logs in here
 * or loses their session.
 *
 * <p>The ticket is checked and removed before the login goes any further, so it never reaches other
 * plugins or other players (profile properties are sent to every client). A connection whose
 * ticket was valid can be logged in once, within {@link NetworkTokens#MAX_AGE}, by name and IP.
 *
 * <p>With premium logins on, the proxy does the Mojang verification (its online-mode login) and
 * attests it in a {@link Purpose#PREMIUM} ticket, which goes to {@link PremiumLogins} as if this
 * server had verified the connection itself. A premium account that arrives with neither kind of
 * ticket is turned away: the proxy should have verified it.
 *
 * <p>With Floodgate on the proxy, the proxy also says which connections are Bedrock players, in a
 * {@link Purpose#BEDROCK} token in its own property. This server then treats that player as
 * Bedrock while they are connected, as if its own Floodgate had confirmed them, so Floodgate is
 * not needed on the backends.
 */
public final class NetworkMode implements Listener {

    private record Vouched(String name, InetAddress address, long expiresAtMillis) {
    }

    private record BedrockMark(String name, long sinceMillis) {
    }

    private static final long LOOKUP_SECONDS = 15;
    /** A Bedrock mark of a player who is not online is dropped after this. */
    private static final long BEDROCK_UNJOINED_MILLIS = TimeUnit.MINUTES.toMillis(30);

    private final Plugin plugin;
    private final NetworkTokens tokens;
    private final Nonces nonces;
    private final AuthSessions sessions;
    private final Clock clock;
    private final Logger logger;
    /** {@code null} when premium logins are off on this server. */
    private final PremiumLogins premium;
    private final AuthService service;
    private final Messages messages;
    /** Connections with a valid ticket, by normalized name, waiting to be logged in. */
    private final Map<String, Vouched> vouched = new ConcurrentHashMap<>();
    /** Players the proxy confirmed as Bedrock, by UUID, for their latest connection. */
    private final Map<UUID, BedrockMark> bedrock = new ConcurrentHashMap<>();

    public NetworkMode(Plugin plugin, NetworkTokens tokens, AuthSessions sessions, PremiumLogins premium,
            AuthService service, Messages messages, Clock clock, Logger logger) {
        this.plugin = plugin;
        this.premium = premium;
        this.service = service;
        this.messages = messages;
        this.tokens = tokens;
        this.nonces = new Nonces(clock);
        this.sessions = sessions;
        this.clock = clock;
        this.logger = logger;
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, NetworkTokens.CHANNEL);
    }

    /** Before bAuth's own checks, so the ticket is gone whatever happens next. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        String name = event.getName();
        SocketAddress address = event.getConnection().getAddress();
        vouched.remove(Account.normalize(name));
        bedrock.remove(event.getUniqueId()); // Only this connection's own token counts.
        if (premium != null) {
            premium.forget(address); // A new connection: nothing verified before applies to it.
        }
        PlayerProfile profile = event.getPlayerProfile();
        List<String> tickets = profile.getProperties().stream()
                .filter(property -> property.getName().equals(NetworkTokens.PROPERTY))
                .map(ProfileProperty::getValue)
                .toList();
        List<String> bedrockTokens = profile.getProperties().stream()
                .filter(property -> property.getName().equals(NetworkTokens.BEDROCK_PROPERTY))
                .map(ProfileProperty::getValue)
                .toList();
        if (!tickets.isEmpty() || !bedrockTokens.isEmpty()) {
            profile.getProperties().removeIf(property -> property.getName().equals(NetworkTokens.PROPERTY)
                    || property.getName().equals(NetworkTokens.BEDROCK_PROPERTY));
            event.setPlayerProfile(profile);
        }
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return;
        }
        if (!bedrockTokens.isEmpty() && checkBedrock(event, bedrockTokens)) {
            bedrock.put(event.getUniqueId(), new BedrockMark(name, clock.millis()));
        }
        Claims claims = tickets.isEmpty() ? null : check(event, tickets);
        if (claims != null && claims.purpose() == Purpose.TICKET) {
            vouched.put(Account.normalize(name), new Vouched(name, event.getAddress(),
                    clock.millis() + NetworkTokens.MAX_AGE.toMillis()));
            return;
        }
        if (premium == null) {
            if (claims != null) {
                logger.warn("Ignored the premium ticket of {}: premium.enabled is false on this server", name);
            }
            return;
        }
        if (claims != null) {
            premium.attested(event, new MojangSessions.VerifiedProfile(UUID.fromString(claims.detail()), name,
                    event.getPlayerProfile().getProperties().stream()
                            .map(p -> new MojangSessions.Property(p.getName(), p.getValue(), p.getSignature()))
                            .toList()));
            return;
        }
        rejectUnverifiedPremium(event);
    }

    /** The ticket's claims if it is valid for this connection, or {@code null} with a warning. */
    private Claims check(AsyncPlayerPreLoginEvent event, List<String> tickets) {
        String name = event.getName();
        if (tickets.size() != 1) {
            logger.warn("Ignored the network tickets of {}: there were {}", name, tickets.size());
            return null;
        }
        String token = tickets.getFirst();
        Optional<Claims> claims = tokens.verify(token, Purpose.TICKET).or(() -> tokens.verify(token, Purpose.PREMIUM));
        String problem;
        if (claims.isEmpty()) {
            problem = "it is not valid (another network key, changed, or too old)";
        } else if (!claims.get().name().equals(name) || !claims.get().uniqueId().equals(event.getUniqueId())) {
            problem = "it was made for another player";
        } else if (claims.get().purpose() == Purpose.PREMIUM && !isUuid(claims.get().detail())) {
            problem = "it does not name a premium account";
        } else if (!nonces.firstTime(claims.get().nonce())) {
            problem = "it was already used";
        } else {
            return claims.get();
        }
        // The player is asked for the password as if there were no ticket.
        logger.warn("Ignored the network ticket of {}: {}", name, problem);
        return null;
    }

    /** Whether the proxy's Bedrock token is valid for this connection; if not, a warning says why. */
    private boolean checkBedrock(AsyncPlayerPreLoginEvent event, List<String> tokensFound) {
        String name = event.getName();
        String problem;
        Optional<Claims> claims = tokensFound.size() == 1
                ? tokens.verify(tokensFound.getFirst(), Purpose.BEDROCK) : Optional.empty();
        if (tokensFound.size() != 1) {
            problem = "there were " + tokensFound.size();
        } else if (claims.isEmpty()) {
            problem = "it is not valid (another network key, changed, or too old)";
        } else if (!claims.get().name().equals(name) || !claims.get().uniqueId().equals(event.getUniqueId())) {
            problem = "it was made for another player";
        } else if (!nonces.firstTime(claims.get().nonce())) {
            problem = "it was already used";
        } else {
            return true;
        }
        // Then only Floodgate on this server, if any, can say the player is on Bedrock.
        logger.warn("Ignored the Bedrock token of {}: {}", name, problem);
        return false;
    }

    /**
     * Whether the proxy confirmed this player as Bedrock on their current connection. Used with
     * this server's own Floodgate, if installed, wherever bAuth asks whether a player is on Bedrock.
     */
    public boolean isBedrock(UUID uniqueId) {
        return bedrock.containsKey(uniqueId);
    }

    private static boolean isUuid(String text) {
        try {
            UUID.fromString(text);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * A premium account joins only verified by Mojang. Behind the proxy that verification is the
     * proxy's: without its ticket the connection is turned away, never asked for the password.
     */
    private void rejectUnverifiedPremium(AsyncPlayerPreLoginEvent event) {
        String name = event.getName();
        try {
            Optional<Account> account = service.find(name).get(LOOKUP_SECONDS, TimeUnit.SECONDS);
            if (account.isPresent() && account.get().premiumMode() == PremiumMode.PREMIUM) {
                logger.warn("Rejected {}: the account is premium and the proxy did not verify the connection "
                        + "(is premium.enabled true in the proxy's config.yml?)", name);
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.premium-rejected"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.internal"));
        } catch (ExecutionException | TimeoutException e) {
            logger.error("Could not check the account of {}", name, e);
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.internal"));
        }
    }

    /**
     * Whether this connection came with a valid ticket, which is used up by asking. Called when
     * deciding how the player logs in, in both modes.
     */
    public boolean consume(String name, String ip) {
        Vouched entry = vouched.remove(Account.normalize(name));
        return entry != null && entry.name().equals(name) && entry.address().getHostAddress().equals(ip)
                && entry.expiresAtMillis() >= clock.millis();
    }

    /** The proxy's channel is registered a moment after joining: before that, a message is dropped. */
    @EventHandler
    public void onRegisterChannel(PlayerRegisterChannelEvent event) {
        if (event.getChannel().equals(NetworkTokens.CHANNEL)) {
            Player player = event.getPlayer();
            if (sessions.isAuthenticated(player.getConnection().getAddress(), player.getName())) {
                send(player, Purpose.LOGIN);
            }
        }
    }

    /** After a login in the world (classic mode); in dialog mode it happens before the channel exists. */
    public void loggedIn(Player player) {
        if (player.getListeningPluginChannels().contains(NetworkTokens.CHANNEL)) {
            send(player, Purpose.LOGIN);
        }
    }

    /** Before kicking a player whose session must not follow them to another server. */
    public void loggedOut(Player player) {
        if (player.getListeningPluginChannels().contains(NetworkTokens.CHANNEL)) {
            send(player, Purpose.LOGOUT);
        } else {
            logger.warn("Could not tell the proxy that {} lost their session: its channel is not open", player.getName());
        }
    }

    private void send(Player player, Purpose purpose) {
        String token = tokens.sign(purpose, player.getName(), player.getUniqueId());
        player.sendPluginMessage(plugin, NetworkTokens.CHANNEL, token.getBytes(StandardCharsets.UTF_8));
    }

    /** The network key's signer, also used for the messages between backends. */
    public NetworkTokens tokens() {
        return tokens;
    }

    public void cleanUp() {
        nonces.cleanUp();
        long now = clock.millis();
        for (Iterator<Vouched> it = vouched.values().iterator(); it.hasNext();) {
            if (it.next().expiresAtMillis() < now) {
                it.remove();
            }
        }
        // Every new connection with that UUID replaces its mark at pre-login, before anything asks;
        // this only frees the memory of players who left.
        bedrock.entrySet().removeIf(entry -> now - entry.getValue().sinceMillis() > BEDROCK_UNJOINED_MILLIS
                && plugin.getServer().getPlayer(entry.getKey()) == null);
    }
}
