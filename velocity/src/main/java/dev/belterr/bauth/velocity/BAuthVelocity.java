package dev.belterr.bauth.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.command.CommandExecuteEvent;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.player.GameProfileRequestEvent;
import com.velocitypowered.api.event.player.KickedFromServerEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.util.GameProfile;
import dev.belterr.bauth.core.network.NetworkTokens;
import dev.belterr.bauth.core.network.NetworkTokens.Claims;
import dev.belterr.bauth.core.network.NetworkTokens.Purpose;
import dev.belterr.bauth.core.network.Nonces;
import dev.belterr.bauth.core.storage.RemoteAccountRepository;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.slf4j.Logger;

/**
 * Network mode on the proxy. It remembers which players logged in on a backend (the backend says
 * so with a signed message), keeps the others on the login servers, and before each connection to a
 * server gives a logged-in player a short-lived signed ticket that lets them in there without
 * logging in again.
 *
 * <p>The state lives only in memory and only for the proxy connection: leaving the proxy, or a
 * proxy restart, means logging in again.
 */
@Plugin(id = "bauth", name = "bAuth", version = BuildInfo.VERSION,
        description = "Network mode for bAuth: log in once per network.", url = "https://github.com/belterr/bAuth",
        authors = {"bAuth contributors"},
        dependencies = {@Dependency(id = "floodgate", optional = true)})
public final class BAuthVelocity {

    static final MinecraftChannelIdentifier CHANNEL = MinecraftChannelIdentifier.from(NetworkTokens.CHANNEL);

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path folder;
    private final Set<UUID> loggedIn = ConcurrentHashMap.newKeySet();
    private final Nonces nonces = new Nonces(Clock.systemUTC());
    private ProxySettings settings;
    private NetworkTokens tokens;
    /** {@code null} unless premium login is on. */
    private PremiumGate premium;
    private RemoteAccountRepository accounts;
    private ExecutorService database;
    private BedrockCheck bedrock = uniqueId -> false;

    @Inject
    public BAuthVelocity(ProxyServer proxy, Logger logger, @DataDirectory Path folder) {
        this.proxy = proxy;
        this.logger = logger;
        this.folder = folder;
    }

    @Subscribe
    public void onInitialize(ProxyInitializeEvent event) throws Exception {
        try {
            settings = ProxySettings.load(folder);
            tokens = new NetworkTokens(NetworkTokens.loadOrCreateKey(folder.resolve("network.key"), new SecureRandom()),
                    Clock.systemUTC(), new SecureRandom());
            if (settings.premium()) {
                openPremium();
            }
        } catch (Exception e) {
            // Without the plugin anyone could move to any server without logging in.
            logger.error("bAuth failed to start. Stopping the proxy so the network is not left unprotected.", e);
            proxy.shutdown(Component.text("bAuth failed to start"));
            throw e;
        }
        proxy.getChannelRegistrar().register(CHANNEL);
        bedrock = BedrockCheck.detect(proxy);
        if (proxy.getPluginManager().getPlugin("floodgate").isPresent()) {
            logger.info("Floodgate detected: the backends are told which players Floodgate confirms as Bedrock");
        }
        if (proxy.getConfiguration().isOnlineMode()) {
            logger.warn("online-mode is true in velocity.toml: bAuth accounts are for offline-mode networks, "
                    + "and players will get online UUIDs that differ from the ones their accounts were made with");
        }
        for (String name : settings.authServers()) {
            if (proxy.getServer(name).isEmpty()) {
                logger.warn("auth-servers names {}, which is not a server in velocity.toml", name);
            }
        }
        proxy.getScheduler().buildTask(this, nonces::cleanUp).repeat(1, TimeUnit.MINUTES).schedule();
        if (premium != null) {
            proxy.getScheduler().buildTask(this, premium::cleanUp).repeat(5, TimeUnit.SECONDS).schedule();
        }
        logger.info("bAuth network mode is on. Copy {} to plugins/bAuth/network.key on every backend server.",
                folder.resolve("network.key"));
    }



    private void openPremium() {
        if (proxy.getConfiguration().isOnlineMode()) {
            throw new IllegalStateException("premium.enabled needs online-mode = false in velocity.toml: the proxy "
                    + "verifies only the premium names itself");
        }
        ProxySettings.Database storage = settings.storage();
        accounts = RemoteAccountRepository.open(
                storage.isPostgresql() ? RemoteAccountRepository.Dialect.POSTGRESQL : RemoteAccountRepository.Dialect.MYSQL,
                storage.url(), storage.connectionProperties(), storage.tablePrefix());
        database = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "bAuth database");
            thread.setDaemon(true);
            return thread;
        });
        premium = new PremiumGate(accounts, database, settings, Clock.systemUTC(), logger);
        String mojang = System.getProperty("mojang.sessionserver");
        if (mojang != null) {
            logger.warn("Premium logins are verified against {} instead of Mojang", mojang);
        }
        logger.info("Premium login is on: accounts are read from {} at {}", storage.type(), storage.url());
    }

    @Subscribe
    public void onShutdown(ProxyShutdownEvent event) {
        if (database != null) {
            database.shutdown();
            try {
                database.awaitTermination(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (accounts != null) {
            accounts.close();
        }
    }

    @Subscribe
    public EventTask onPreLogin(PreLoginEvent event) {
        return premium == null ? null : premium.onPreLogin(event);
    }

    @Subscribe
    public EventTask onGameProfile(GameProfileRequestEvent event) {
        return premium == null ? null : premium.onGameProfile(event);
    }

    @Subscribe
    public void onLogin(LoginEvent event) {
        if (premium != null) {
            premium.onLogin(event);
        }
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        if (premium != null) {
            premium.onPostLogin(event.getPlayer());
        }
    }

    public boolean isLoggedIn(Player player) {
        return loggedIn.contains(player.getUniqueId());
    }

    /**
     * Last, to see the server the connection will really go to. A ticket is made for every
     * connection of a logged-in player and for no one else.
     */
    @Subscribe(priority = Short.MIN_VALUE)
    public void onPreConnect(ServerPreConnectEvent event) {
        Player player = event.getPlayer();
        removeTicket(player);
        Optional<RegisteredServer> target = event.getResult().getServer();
        if (!event.getResult().isAllowed() || target.isEmpty()) {
            return;
        }
        if (isLoggedIn(player)) {
            addTicket(player, NetworkTokens.PROPERTY, tokens.sign(Purpose.TICKET, player.getUsername(), player.getUniqueId()));
            addBedrockToken(player);
            return;
        }
        if (player.getCurrentServer().isPresent()) {
            // Not logged in yet: stays where it is (normally the server asking for the password).
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            player.sendMessage(Component.text(settings.message("log-in-first"), NamedTextColor.RED));
            return;
        }
        if (!settings.authServers().isEmpty() && !isAuthServer(target.get())) {
            Optional<RegisteredServer> login = settings.authServers().stream().sorted()
                    .map(proxy::getServer).flatMap(Optional::stream).findFirst();
            if (login.isEmpty()) {
                event.setResult(ServerPreConnectEvent.ServerResult.denied());
                player.disconnect(Component.text(settings.message("no-auth-server"), NamedTextColor.RED));
                return;
            }
            event.setResult(ServerPreConnectEvent.ServerResult.allowed(login.get()));
        }
        // Verified by Mojang here, not logged in: the backend decides what that is worth.
        Optional<UUID> mojang = premium == null ? Optional.empty() : premium.mojangId(player);
        if (mojang.isPresent()) {
            addTicket(player, NetworkTokens.PROPERTY, tokens.sign(Purpose.PREMIUM, player.getUsername(),
                    player.getUniqueId(), mojang.get().toString()));
        }
        addBedrockToken(player);
    }

    /**
     * On every connection of a player Floodgate confirms here, logged in or not: the backend
     * usually has no Floodgate of its own, and needs to know for as long as the player is there.
     */
    private void addBedrockToken(Player player) {
        if (bedrock.isBedrock(player.getUniqueId())) {
            addTicket(player, NetworkTokens.BEDROCK_PROPERTY,
                    tokens.sign(Purpose.BEDROCK, player.getUsername(), player.getUniqueId()));
        }
    }

    private static void addTicket(Player player, String property, String token) {
        List<GameProfile.Property> properties = new ArrayList<>(player.getGameProfileProperties());
        properties.add(new GameProfile.Property(property, token, ""));
        player.setGameProfileProperties(properties);
    }

    private boolean isAuthServer(RegisteredServer server) {
        return settings.authServers().contains(server.getServerInfo().getName());
    }

    /** The ticket was for that one connection: it does not stay in the profile. */
    @Subscribe
    public void onConnected(ServerConnectedEvent event) {
        removeTicket(event.getPlayer());
    }

    private static void removeTicket(Player player) {
        List<GameProfile.Property> properties = player.getGameProfileProperties();
        if (properties.stream().anyMatch(BAuthVelocity::isOurs)) {
            List<GameProfile.Property> kept = new ArrayList<>(properties);
            kept.removeIf(BAuthVelocity::isOurs);
            player.setGameProfileProperties(kept);
        }
    }

    private static boolean isOurs(GameProfile.Property property) {
        return property.getName().equals(NetworkTokens.PROPERTY) || property.getName().equals(NetworkTokens.BEDROCK_PROPERTY);
    }

    /**
     * A player kicked before logging in (wrong password, time out) is disconnected with that
     * reason, instead of being sent to another server.
     *
     * <p>A backend that ends a session sends {@code LOGOUT} right before the kick, but Velocity
     * handles events asynchronously, so the kick can be handled first (seen in the network suite).
     * For a logged-in player the decision waits a moment for a {@code LOGOUT} still in flight.
     */
    @Subscribe(priority = Short.MIN_VALUE)
    public EventTask onKicked(KickedFromServerEvent event) {
        if (!isLoggedIn(event.getPlayer())) {
            disconnect(event);
            return null;
        }
        return EventTask.resumeWhenComplete(CompletableFuture.runAsync(() -> {
            if (!isLoggedIn(event.getPlayer())) {
                disconnect(event);
            }
        }, CompletableFuture.delayedExecutor(KICK_GRACE_MILLIS, TimeUnit.MILLISECONDS)));
    }

    /** How long a kick of a logged-in player waits for a {@code LOGOUT} sent just before it. */
    private static final long KICK_GRACE_MILLIS = 500;

    private void disconnect(KickedFromServerEvent event) {
        event.setResult(KickedFromServerEvent.DisconnectPlayer.create(
                event.getServerKickReason().orElse(Component.text(settings.message("log-in-first")))));
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        loggedIn.remove(event.getPlayer().getUniqueId());
        if (premium != null) {
            premium.onDisconnect(event.getPlayer());
        }
    }

    /** Proxy commands (like /server) wait for the login; the backend's own commands go through. */
    @Subscribe(priority = Short.MAX_VALUE)
    public void onCommand(CommandExecuteEvent event) {
        CommandSource source = event.getCommandSource();
        if (!(source instanceof Player player) || isLoggedIn(player)) {
            return;
        }
        String root = event.getCommand().strip().split(" ", 2)[0].toLowerCase(Locale.ROOT);
        if (proxy.getCommandManager().hasCommand(root)) {
            event.setResult(CommandExecuteEvent.CommandResult.denied());
            player.sendMessage(Component.text(settings.message("log-in-first"), NamedTextColor.RED));
        }
    }

    /**
     * Messages on the bAuth channel never reach the other side. They count only when a backend
     * sent them about the player of that connection, signed with the network key.
     */
    @Subscribe(priority = Short.MAX_VALUE)
    public void onMessage(PluginMessageEvent event) {
        if (!event.getIdentifier().equals(CHANNEL)) {
            return;
        }
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        if (!(event.getSource() instanceof ServerConnection connection)) {
            if (event.getSource() instanceof Player player) {
                logger.warn("{} sent a message on the bAuth channel: ignored", player.getUsername());
            }
            return;
        }
        Player player = connection.getPlayer();
        String token = new String(event.getData(), StandardCharsets.UTF_8);
        Optional<Claims> claims = tokens.verify(token, Purpose.LOGIN).or(() -> tokens.verify(token, Purpose.LOGOUT));
        String server = connection.getServerInfo().getName();
        if (claims.isEmpty()) {
            logger.warn("Ignored a message about {} from server {}: not valid (does it have this proxy's network.key?)",
                    player.getUsername(), server);
            return;
        }
        if (!claims.get().name().equals(player.getUsername()) || !claims.get().uniqueId().equals(player.getUniqueId())) {
            logger.warn("Ignored a message from server {}: it was about another player", server);
            return;
        }
        if (!nonces.firstTime(claims.get().nonce())) {
            logger.warn("Ignored a repeated message about {} from server {}", player.getUsername(), server);
            return;
        }
        if (claims.get().purpose() == Purpose.LOGIN) {
            if (loggedIn.add(player.getUniqueId())) {
                logger.info("{} logged in on {} and can move between servers", player.getUsername(), server);
            }
        } else if (loggedIn.remove(player.getUniqueId())) {
            logger.info("{} lost their session on {}", player.getUsername(), server);
        }
    }
}
