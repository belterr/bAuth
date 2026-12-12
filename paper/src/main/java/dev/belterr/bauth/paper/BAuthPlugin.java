package dev.belterr.bauth.paper;

import dev.belterr.bauth.api.BAuthApi;
import dev.belterr.bauth.paper.api.AccountActions;
import dev.belterr.bauth.paper.compat.AuthMeBackend;
import dev.belterr.bauth.paper.api.PaperBAuthApi;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.core.auth.ReconnectSessions;
import dev.belterr.bauth.core.security.Argon2idHasher;
import dev.belterr.bauth.core.security.SecretBox;
import dev.belterr.bauth.core.account.AccountRepository;
import dev.belterr.bauth.core.security.UpgradingHasher;
import dev.belterr.bauth.core.storage.RemoteAccountRepository;
import dev.belterr.bauth.core.storage.SplitAccountRepository;
import dev.belterr.bauth.core.storage.SqliteAccountRepository;
import dev.belterr.bauth.paper.config.StorageSettings;
import dev.belterr.bauth.paper.command.BAuthCommand;
import dev.belterr.bauth.paper.command.ChangePasswordCommand;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.config.PluginSettings;
import dev.belterr.bauth.paper.dialog.AuthDialogs;
import dev.belterr.bauth.paper.classic.ClassicAuth;
import dev.belterr.bauth.paper.classic.ClassicRestrictions;
import dev.belterr.bauth.paper.classic.Limbo;
import dev.belterr.bauth.paper.classic.LimboView;
import dev.belterr.bauth.paper.command.AccountCommands;
import dev.belterr.bauth.paper.command.LoginCommands;
import dev.belterr.bauth.paper.command.PasswordPrompt;
import dev.belterr.bauth.paper.config.AuthMode;
import dev.belterr.bauth.paper.hook.BedrockDetector;
import dev.belterr.bauth.paper.log.CommandLogFilter;
import dev.belterr.bauth.paper.listener.ConnectionListener;
import dev.belterr.bauth.paper.listener.PasswordChangeHandler;
import dev.belterr.bauth.paper.command.PremiumCommands;
import dev.belterr.bauth.paper.command.TwoFactorCommands;
import dev.belterr.bauth.paper.link.DiscordClient;
import dev.belterr.bauth.paper.link.EmailSender;
import dev.belterr.bauth.paper.link.LinkRequirement;
import dev.belterr.bauth.paper.link.LinkSender;
import dev.belterr.bauth.core.network.NetworkTokens;
import dev.belterr.bauth.paper.network.BackendBus;
import dev.belterr.bauth.paper.network.NetworkMode;
import dev.belterr.bauth.paper.premium.AutoLogin;
import dev.belterr.bauth.core.premium.MojangNames;
import dev.belterr.bauth.paper.premium.MojangSessions;
import dev.belterr.bauth.paper.premium.PremiumHandshake;
import dev.belterr.bauth.paper.premium.PremiumLogins;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.slf4j.Logger;

/** bAuth adapter for Paper and Folia. */
public final class BAuthPlugin extends JavaPlugin {

    private AuthService service;
    private CommandLogFilter logFilter;
    private Runnable placeholders;
    private BackendBus bus;
    private PremiumHandshake handshake;
    private EmailSender email;

    @Override
    public void onEnable() {
        Logger logger = getSLF4JLogger();

        try {
            saveDefaultConfig();
            PluginSettings settings = PluginSettings.load(getConfig());
            service = new AuthService(
                    openStorage(settings.storage(), logger),
                    // Accepts the hashes of accounts imported from other plugins and upgrades them.
                    new UpgradingHasher(new Argon2idHasher()),
                    settings.auth(),
                    // Encrypts the authenticator apps' secrets; without this file they cannot be read.
                    SecretBox.loadOrCreate(getDataFolder().toPath().resolve("secret.key"), new java.security.SecureRandom()));

            Messages messages = Messages.load(this, settings.auth(), settings.language(), logger);
            if (!settings.storage().isSqlite()) {
                int left = service.localAccountCount().get(30, TimeUnit.SECONDS);
                if (left > 0) {
                    // Those names are free in the database server: anyone could register them.
                    logger.warn("bauth.db still has {} accounts that are not in the {} database. "
                            + "Run /bauth import sqlite in the console to copy them.", left, settings.storage().type());
                }
            }
            AuthDialogs dialogs = new AuthDialogs(messages, settings.auth().maxPasswordLength());
            AuthSessions sessions = new AuthSessions();
            PaperBAuthApi api = new PaperBAuthApi(getPluginMeta().getVersion(), service, sessions);
            getServer().getPluginManager().registerEvents(api, this);
            ReconnectSessions reconnect = new ReconnectSessions(settings.sessionDuration(), Clock.systemUTC());
            BedrockDetector floodgate = BedrockDetector.detect(getServer());
            boolean floodgateInstalled = getServer().getPluginManager().getPlugin("floodgate") != null;
            if (floodgateInstalled) {
                logger.info("Floodgate detected: Bedrock players are identified through Floodgate");
            }

            PremiumLogins premium = null;
            // Behind the bAuth proxy, the proxy verifies premium players with Mojang; elsewhere
            // this server does, unless something in front of it makes that impossible.
            String premiumBlocker = settings.premium() && !settings.network() ? PremiumHandshake.incompatibility() : null;
            if (premiumBlocker != null) {
                logger.warn("Premium login is disabled: {}", premiumBlocker);
            }
            if (settings.premium() && settings.network()) {
                premium = new PremiumLogins(service, messages, logger, null, settings.protectNames(), floodgateInstalled,
                        settings.uuidType());
                getServer().getPluginManager().registerEvents(premium, this);
                logger.info("Premium logins are verified by the bAuth proxy: premium.enabled must be true in its "
                        + "config.yml too, or premium accounts cannot join");
                if (settings.protectNames()) {
                    logger.info("Premium names are protected by the bAuth proxy: premium.protect-names must be true "
                            + "in its config.yml too, or offline players can still register them");
                }
            } else if (settings.premium() && premiumBlocker == null) {
                MojangNames premiumNames = settings.protectNames() ? MojangNames.create() : null;
                premium = new PremiumLogins(service, messages, logger, premiumNames, settings.protectNames(), floodgateInstalled,
                        settings.uuidType());
                if (premiumNames != null) {
                    logger.info("Premium names are protected: a name without an account that belongs to a premium "
                            + "Minecraft account can only be taken by that account");
                    if (premiumNames.isOverridden()) {
                        logger.warn("Premium names are looked up at {} instead of Mojang", premiumNames.base());
                    }
                }
                MojangSessions mojang = new MojangSessions();
                handshake = new PremiumHandshake(premium, mojang, messages::get, logger);
                handshake.install();
                getServer().getPluginManager().registerEvents(premium, this);
                if (mojang.isOverridden()) {
                    logger.warn("Premium logins are verified against {} instead of Mojang", mojang.base());
                }
            }
            if (settings.protectNames() && premium == null) {
                // Without a verification, nobody could take a protected name: refuse instead.
                throw new IllegalStateException("premium.protect-names cannot work here: "
                        + (premiumBlocker != null ? premiumBlocker : "premium login is off"));
            }
            if (settings.domainNames() != null) {
                if (handshake == null) {
                    // Without this server's own handshake nothing would be verified or renamed.
                    throw new IllegalStateException("premium.by-address cannot work here: "
                            + (premiumBlocker != null ? premiumBlocker : "premium login is off"));
                }
                service.configureDomainNames(settings.domainNames());
                logger.info("Names by join address: premium accounts join through {}; everyone else joins as "
                        + "offline, with \"{}\" added to their name", settings.domainNames().premiumHosts(),
                        settings.domainNames().offlineTag());
            }
            boolean premiumEnabled = premium != null;
            NetworkMode network = settings.network() ? openNetwork(settings, sessions, premium, service, messages, logger) : null;
            // Behind the proxy, Floodgate is usually only on the proxy, which then vouches for Bedrock players.
            BedrockDetector bedrock = network == null ? floodgate
                    : uniqueId -> floodgate.isBedrock(uniqueId) || network.isBedrock(uniqueId);
            AutoLogin autoLogin = new AutoLogin(service, premium, bedrock, settings.bedrockAutoLogin(), network, logger);
            AccountActions actions = new AccountActions(this, service, sessions, reconnect, messages, network);
            if (premium != null) {
                premium.onRenamed(actions::renamed);
            }
            if (settings.redis() != null) {
                bus = new BackendBus(this, settings.redis(), network.tokens(), actions, logger);
                actions.useBroadcast(bus);
                bus.start();
            }

            EmailSender email = settings.email() == null ? null : new EmailSender(settings.email());
            this.email = email;
            DiscordClient discord = settings.discord() == null ? null : new DiscordClient(settings.discord());
            if (discord != null && discord.isOverridden()) {
                logger.warn("Discord messages go to {} instead of Discord", discord.base());
            }
            service.configureLinks(new LinkSender(email, discord, messages, settings.twoFactorIssuer(), logger),
                    settings.maxAccountsPerEmail(), settings.maxAccountsPerDiscord());
            PasswordPrompt passwordPrompt = new PasswordPrompt(this, service, dialogs, messages, bedrock,
                    settings.mode() == AuthMode.CLASSIC, logger);
            LinkRequirement links = new LinkRequirement(this, settings.linkRequired(), settings.linkTimeLimit(), messages, logger);
            links.useNetwork(network);
            if (links.enabled()) {
                logger.info("Every account must link: {}", settings.linkRequired().name().toLowerCase(java.util.Locale.ROOT));
            }

            getServer().getPluginManager().registerEvents(
                    new ConnectionListener(
                            service, sessions, reconnect, actions, dialogs, messages, settings,
                            bedrock,
                            new PasswordChangeHandler(this, service, dialogs, messages, logger),
                            passwordPrompt,
                            links,
                            autoLogin,
                            logger),
                    this);

            // Registered in both modes: whoever joins with a session gets a leftover snapshot back.
            Limbo limbo = new Limbo(this, service, sessions, settings.limboTeleport(), logger);
            getServer().getPluginManager().registerEvents(limbo, this);

            ClassicAuth classic = null;
            if (settings.mode() == AuthMode.CLASSIC) {
                classic = new ClassicAuth(this, service, sessions, reconnect, actions,
                        settings.limbo() ? limbo : null,
                        new LimboView(this, settings.hidePlayers(), settings.hideStats(), settings.sounds()), messages, settings, autoLogin, links, network, logger);
                getServer().getPluginManager().registerEvents(classic, this);
            }
            if (classic != null || links.enabled()) {
                // In dialog mode only players who must link are restricted.
                getServer().getPluginManager().registerEvents(
                        new ClassicRestrictions(sessions, classic, links, settings.allowedCommands()), this);
            }
            LoginCommands login = classic == null ? null : new LoginCommands(classic, messages, logger);

            // In both modes: in classic it hides /login and /register; in both, any command
            // from someone without a session.
            logFilter = new CommandLogFilter(name -> !sessions.isNameAuthenticated(name));
            logFilter.install();

            PremiumCommands premiumCommands = new PremiumCommands(this, service, sessions, bedrock, messages, network, logger);
            TwoFactorCommands twoFactor = new TwoFactorCommands(
                    this, service, sessions, passwordPrompt, messages, settings.twoFactorIssuer(), logger);
            AccountCommands account = new AccountCommands(this, service, sessions, passwordPrompt, messages, discord, links, logger);
            boolean linksEnabled = email != null || discord != null;
            ChangePasswordCommand changePassword = new ChangePasswordCommand(this, service, sessions, dialogs,
                    passwordPrompt, messages, settings.mode() == AuthMode.CLASSIC, logger);
            BAuthCommand admin = new BAuthCommand(this, api, service, sessions, reconnect, messages, email, actions, logger);
            getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
                event.registrar().register(admin.create(), messages.plain("command-description.bauth"));
                event.registrar().register(
                        changePassword.changePassword(),
                        messages.plain("command-description.changepassword"),
                        List.of("changepass"));
                if (login != null) {
                    event.registrar().register(changePassword.password(), messages.plain("command-description.password"));
                }
                // By address, premium depends on the address the player joins through, not on a command.
                if (premiumEnabled && settings.domainNames() == null) {
                    event.registrar().register(premiumCommands.premium(), messages.plain("command-description.premium"));
                    event.registrar().register(premiumCommands.offline(), messages.plain("command-description.offline"));
                }
                if (settings.twoFactor()) {
                    event.registrar().register(twoFactor.create(), messages.plain("command-description.2fa"));
                }
                if (linksEnabled) {
                    event.registrar().register(account.create(), messages.plain("command-description.account"));
                }
                if (login != null) {
                    event.registrar().register(login.code(), messages.plain("command-description.code"));
                    if (linksEnabled) {
                        event.registrar().register(login.recover(), messages.plain("command-description.recover"));
                    }
                    event.registrar().register(
                            login.login(), messages.plain("command-description.login"), List.of("l"));
                    event.registrar().register(
                            login.register(), messages.plain("command-description.register"), List.of("reg"));
                }
            });
            PremiumLogins premiumLogins = premium;
            getServer().getAsyncScheduler().runAtFixedRate(
                    this, task -> {
                        service.cleanUp();
                        reconnect.cleanUp();
                        if (premiumLogins != null) {
                            premiumLogins.cleanUp();
                        }
                        if (network != null) {
                            network.cleanUp();
                        }
                        if (bus != null) {
                            bus.cleanUp();
                        }
                    }, 1, 1, TimeUnit.MINUTES);
            // Last: other plugins only see the API once everything behind it is ready.
            getServer().getServicesManager().register(BAuthApi.class, api, this, ServicePriority.Normal);
            // For the AuthMe compatibility bridge, if it is installed.
            getServer().getServicesManager().register(AuthMeBackend.class,
                    new AuthMeBackend(this, api, service, actions, classic, messages, logger), this, ServicePriority.Normal);
            // %bauth_...% placeholders, if PlaceholderAPI is installed (softdepend: it is enabled first).
            if (getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
                dev.belterr.bauth.paper.placeholder.AccountPlaceholders values = new dev.belterr.bauth.paper.placeholder.AccountPlaceholders(api);
                getServer().getPluginManager().registerEvents(values, this);
                placeholders = dev.belterr.bauth.paper.placeholder.PlaceholderHook.register(getPluginMeta().getVersion(), values);
                if (placeholders != null) {
                    logger.info("PlaceholderAPI detected: %bauth_...% placeholders registered");
                } else {
                    logger.warn("PlaceholderAPI refused bAuth's placeholders");
                }
            }
        } catch (Throwable e) {
            // Without authentication anyone could join with any name: better not to start.
            logger.error("bAuth failed to start. Stopping the server so it is not left unprotected.", e);
            getServer().shutdown();
            return;
        }

        logger.info("bAuth {} enabled", getPluginMeta().getVersion());
    }

    @Override
    public void onDisable() {
        if (bus != null) {
            bus.close();
        }
        if (placeholders != null) {
            placeholders.run();
        }
        if (handshake != null) {
            handshake.uninstall();
        }
        if (logFilter != null) {
            logFilter.uninstall();
        }
        if (email != null) {
            email.close();
        }
        if (service != null) {
            service.close();
        }
    }

    /**
     * Network mode: the server only accepts tickets signed with the proxy's key, and only behind
     * Velocity's modern forwarding. Without forwarding every player would come from the proxy's IP,
     * and sessions, per-IP limits and the second factor's "new IP" would be shared by everyone.
     */
    private NetworkMode openNetwork(PluginSettings settings, AuthSessions sessions, PremiumLogins premium,
            AuthService service, Messages messages, Logger logger) throws java.io.IOException {
        if (!io.papermc.paper.configuration.GlobalConfiguration.get().proxies.velocity.enabled) {
            throw new IllegalStateException("network.enabled needs Velocity's modern forwarding: set proxies.velocity.enabled "
                    + "to true and the proxy's forwarding secret in config/paper-global.yml");
        }
        java.nio.file.Path keyFile = getDataFolder().toPath().resolve("network.key");
        if (!java.nio.file.Files.exists(keyFile)) {
            throw new IllegalStateException("network.enabled needs " + keyFile + ": copy plugins/bauth/network.key from "
                    + "the proxy, which creates it on its first start");
        }
        if (settings.storage().isSqlite()) {
            logger.warn("Network mode with SQLite: every server has its own accounts. Use a MySQL, MariaDB or PostgreSQL "
                    + "database shared by all the servers of the network.");
        }
        NetworkMode network = new NetworkMode(this,
                new NetworkTokens(NetworkTokens.loadKey(keyFile), Clock.systemUTC(), new java.security.SecureRandom()),
                sessions, premium, service, messages, Clock.systemUTC(), logger);
        getServer().getPluginManager().registerEvents(network, this);
        logger.info("Network mode: players logged in on another server of the network join without logging in again");
        return network;
    }

    private AccountRepository openStorage(StorageSettings storage, Logger logger) {
        SqliteAccountRepository local = SqliteAccountRepository.open(getDataFolder().toPath().resolve("bauth.db"));
        if (storage.isSqlite()) {
            return local;
        }
        try {
            RemoteAccountRepository remote = RemoteAccountRepository.open(
                    storage.isPostgresql()
                            ? RemoteAccountRepository.Dialect.POSTGRESQL
                            : RemoteAccountRepository.Dialect.MYSQL,
                    storage.url(), storage.connectionProperties(), storage.tablePrefix());
            logger.info("Accounts are stored in {} at {}", storage.type(), storage.url());
            return new SplitAccountRepository(remote, local);
        } catch (RuntimeException e) {
            local.close();
            throw e;
        }
    }
}
