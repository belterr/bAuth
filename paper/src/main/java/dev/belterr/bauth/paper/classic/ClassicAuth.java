package dev.belterr.bauth.paper.classic;

import dev.belterr.bauth.core.auth.AuthResult;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.core.auth.LinkResult;
import dev.belterr.bauth.core.auth.ReconnectSessions;
import dev.belterr.bauth.api.LoginMethod;
import dev.belterr.bauth.paper.api.LoginEvents;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.config.PluginSettings;
import dev.belterr.bauth.paper.link.LinkRequirement;
import dev.belterr.bauth.paper.network.NetworkMode;
import dev.belterr.bauth.paper.listener.ConnectionListener;
import dev.belterr.bauth.paper.premium.AutoLogin;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.net.SocketAddress;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.title.Title;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * Classic mode: the player enters the world without a session and opens one with {@code /login} or
 * {@code /register}. The restrictions in the meantime live in {@link ClassicRestrictions}.
 */
public final class ClassicAuth implements Listener {

    private static final long REMINDER_TICKS = 10 * 20;

    private final Plugin plugin;
    private final AuthService service;
    private final AuthSessions sessions;
    /** {@code null} when limbo is disabled. */
    private final Limbo limbo;
    private final LimboView view;
    private final ReconnectSessions reconnect;
    private final dev.belterr.bauth.paper.api.AccountActions actions;
    private final Messages messages;
    private final PluginSettings settings;
    private final AutoLogin autoLogin;
    private final LinkRequirement links;
    /** {@code null} outside network mode. */
    private final NetworkMode network;
    private final Logger logger;

    /** State of each connection that has not logged in yet. */
    private final Map<SocketAddress, Pending> pending = new ConcurrentHashMap<>();

    private static final class Pending {
        /** Only one password attempt at a time per connection. */
        final AtomicBoolean busy = new AtomicBoolean();
        /** Only touched from the player's thread. */
        int failures;
        volatile boolean registered;
        /** The first step passed; the login waits for the second factor's code ({@code /code}). */
        volatile boolean awaitingCode;
        /** The login without a password waiting for the code, or {@code null} after a password. */
        volatile AutoLogin.Outcome codeOutcome;
        /** {@code "totp"}, {@code "email"} or {@code "discord"}: where the code comes from. */
        volatile String codeChannel = "totp";
        /** The password was replaced with a recovery code: the login is a recovery. */
        volatile boolean recovered;
        /** The account can get a recovery code ({@code /recover}). */
        volatile boolean canRecover;
        /** Where the recovery code went, or {@code null} before {@code /recover}. */
        volatile String recoveryChannel;
        /** When the timeout kick fires, in {@link System#nanoTime()} terms. */
        volatile long deadline;
        volatile ScheduledTask timeout;
        volatile ScheduledTask reminder;
        volatile ScheduledTask countdown;

        void cancelTasks() {
            for (ScheduledTask task : new ScheduledTask[] {timeout, reminder, countdown}) {
                if (task != null) {
                    task.cancel();
                }
            }
        }
    }

    public ClassicAuth(
            Plugin plugin,
            AuthService service,
            AuthSessions sessions,
            ReconnectSessions reconnect,
            dev.belterr.bauth.paper.api.AccountActions actions,
            Limbo limbo,
            LimboView view,
            Messages messages,
            PluginSettings settings,
            AutoLogin autoLogin,
            LinkRequirement links,
            NetworkMode network,
            Logger logger) {
        this.plugin = plugin;
        this.network = network;
        this.service = service;
        this.sessions = sessions;
        this.limbo = limbo;
        this.view = view;
        this.reconnect = reconnect;
        this.actions = actions;
        this.messages = messages;
        this.settings = settings;
        this.autoLogin = autoLogin;
        this.links = links;
        this.logger = logger;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        SocketAddress key = key(player);
        if (sessions.isAuthenticated(key, player.getName())) {
            view.joined(player, false);
            return;
        }
        Pending state = new Pending();
        pending.put(key, state);
        view.joined(player, true);

        startTimeout(player, key, state);

        service.find(player.getName()).whenComplete((account, failure) ->
                player.getScheduler().run(plugin, task -> {
                    if (failure != null) {
                        logger.error("Could not look up the account of {}", player.getName(), failure);
                        player.kick(messages.get("kick.internal"));
                        return;
                    }
                    if (pending.get(key) != state) {
                        return; // Already logged in or left.
                    }
                    state.registered = account.isPresent();
                    state.canRecover = account.isPresent() && service.recoveryChannel(account.get()) != null;
                    tryAutoLogin(player, key, state);
                }, null));
    }

    /** (Re)starts the time limit to log in; the code step gets a full one of its own. */
    private void startTimeout(Player player, SocketAddress key, Pending state) {
        startTimeout(player, key, state, settings.loginTimeout());
    }

    /** @param time the login timeout, or longer to read a code sent by email or Discord */
    private void startTimeout(Player player, SocketAddress key, Pending state, Duration time) {
        if (state.timeout != null) {
            state.timeout.cancel();
        }
        long timeoutTicks = time.toSeconds() * 20;
        state.deadline = System.nanoTime() + time.toNanos();
        state.timeout = player.getScheduler().runDelayed(plugin, task -> {
            if (!sessions.isAuthenticated(key)) {
                player.kick(messages.get("kick.timeout"));
            }
        }, null, timeoutTicks);
    }

    /** Premium and Bedrock players skip the password; everyone else goes on as usual. */
    private void tryAutoLogin(Player player, SocketAddress key, Pending state) {
        state.busy.set(true); // No /login at the same time as this.
        autoLogin.check(key, player.getName(), player.getUniqueId(), ip(player)).whenComplete((check, failure) ->
                player.getScheduler().run(plugin, task -> {
                    state.busy.set(false);
                    if (pending.get(key) != state) {
                        return;
                    }
                    if (failure != null) {
                        logger.error("Could not check the automatic login of {}", player.getName(), failure);
                        player.kick(messages.get("kick.internal"));
                        return;
                    }
                    AutoLogin.Outcome outcome = check.outcome();
                    switch (outcome) {
                        case TOO_MANY_ACCOUNTS -> player.kick(messages.error(AuthResult.TOO_MANY_ACCOUNTS));
                        case NONE -> {
                            if (state.registered && autoLogin.mayResume(key, player.getName())
                                    && reconnect.canResume(player.getName(), ReconnectSessions.ipOf(key))) {
                                resume(player, key, state);
                            } else {
                                startPrompting(player, state);
                            }
                        }
                        default -> {
                            if (check.needsCode()) {
                                enterCodeStep(player, key, state, outcome, true);
                            } else {
                                loggedIn(player, key, state, false, outcome);
                            }
                        }
                    }
                }, null));
    }

    /** Passwordless entry with a valid session; restricted in the meantime. */
    private void resume(Player player, SocketAddress key, Pending state) {
        state.busy.set(true); // No /login at the same time as this.
        service.resume(player.getName(), ip(player)).whenComplete((exists, failure) ->
                player.getScheduler().run(plugin, task -> {
                    state.busy.set(false);
                    if (pending.get(key) != state) {
                        return;
                    }
                    if (failure != null || !Boolean.TRUE.equals(exists)) {
                        if (failure != null) {
                            logger.error("Could not restore the session of {}", player.getName(), failure);
                        }
                        startPrompting(player, state); // Make them use the password.
                        return;
                    }
                    openSession(player, key, state, LoginMethod.SESSION, false, () -> {
                        player.sendMessage(messages.get("session.resumed"));
                        logger.info("{} rejoined with their session from {}", player.getName(), ip(player));
                    });
                }, null));
    }

    /**
     * Another plugin logs the player in (AuthMe's {@code forceLogin}): no password and no second
     * factor, but a waiting premium link is not completed and mandatory linking still applies.
     * The account is looked up again, so one created a moment ago by another plugin counts, and a
     * name without an account is never logged in. If a check of the player's is running (the
     * automatic login right after joining, a password), it waits for it to end. Ignored if the
     * player is not waiting to log in.
     *
     * @param createdAccount the account was just created for them: fires the register event too
     */
    public void forceLogin(Player player, boolean createdAccount) {
        player.getScheduler().run(plugin, task -> {
            Pending state = pending.get(key(player));
            if (state != null) {
                service.forcedLogin(player.getName(), ip(player)).whenComplete((exists, failure) ->
                        player.getScheduler().run(plugin, next -> finishForcedLogin(player, state, createdAccount,
                                failure == null && Boolean.TRUE.equals(exists)), null));
            }
        }, null);
    }

    private void finishForcedLogin(Player player, Pending state, boolean createdAccount, boolean exists) {
        SocketAddress key = key(player);
        if (!exists || pending.get(key) != state) {
            return; // No account, or already logged in or gone.
        }
        if (state.busy.get()) {
            player.getScheduler().runDelayed(plugin,
                    task -> finishForcedLogin(player, state, createdAccount, true), null, 5);
            return;
        }
        state.registered = true;
        openSession(player, key, state, LoginMethod.FORCED, createdAccount, () -> {
            player.sendMessage(messages.get("classic.logged-in"));
            logger.info("{} was logged in by another plugin from {}", player.getName(), ip(player));
        });
    }

    private void startPrompting(Player player, Pending state) {
        if (limbo != null) {
            SocketAddress key = key(player);
            limbo.enter(player, () -> pending.get(key) == state);
        }
        remind(player, state);
        view.prompt(player);
        state.reminder = player.getScheduler().runAtFixedRate(
                plugin, repeat -> remind(player, state), null, REMINDER_TICKS, REMINDER_TICKS);
        if (settings.titles()) {
            String kind = state.awaitingCode ? "code" : state.registered ? "login" : "register";
            player.showTitle(Title.title(
                    messages.get("classic.title-" + kind),
                    messages.get("classic.subtitle-" + kind),
                    Title.Times.times(Duration.ZERO, settings.loginTimeout(), Duration.ofMillis(500))));
            state.countdown = player.getScheduler().runAtFixedRate(
                    plugin, repeat -> countdown(player, state), null, 1, 20);
        }
    }

    /** Action bar with the seconds left before the timeout kick. */
    private void countdown(Player player, Pending state) {
        long left = Math.max(0, (state.deadline - System.nanoTime() + 999_999_999L) / 1_000_000_000L);
        player.sendActionBar(messages.get("classic.countdown", Placeholder.unparsed("seconds", Long.toString(left))));
    }

    /** Common part of every successful login, register or session resume. */
    private void authenticated(Player player, SocketAddress key, Pending state) {
        pending.remove(key, state);
        state.cancelTasks();
        if (limbo != null) {
            limbo.restore(player);
        }
        view.left(player);
        view.success(player);
        if (settings.titles()) {
            player.clearTitle();
            player.sendActionBar(Component.empty());
        }
        if (network != null) {
            network.loggedIn(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        links.stop(event.getPlayer());
        view.quit(event.getPlayer());
        Pending state = pending.remove(key(event.getPlayer()));
        if (state != null) {
            state.cancelTasks();
        }
    }

    /** Reminds the player without a session which command to use. */
    public void remind(Player player) {
        Pending state = pending.get(key(player));
        if (state != null) {
            remind(player, state);
        }
    }

    private void remind(Player player, Pending state) {
        if (state.awaitingCode) {
            player.sendMessage(messages.get("classic.code-prompt-" + state.codeChannel));
        } else if (state.recoveryChannel != null) {
            player.sendMessage(messages.get("classic.recover-prompt-" + state.recoveryChannel));
        } else if (state.registered) {
            player.sendMessage(messages.get("classic.login-prompt"));
            if (state.canRecover) {
                player.sendMessage(messages.get("classic.forgot-hint"));
            }
        } else {
            player.sendMessage(messages.get("classic.register-prompt"));
        }
    }

    /**
     * Goes to the second factor's step: sends the code first if it goes by email or Discord. If it
     * cannot be sent, nobody gets in (fails closed).
     *
     * @param automatic the login without a password waiting for the code, or {@code null}
     * @param first whether nothing was shown yet (a login without a password)
     */
    private void enterCodeStep(Player player, SocketAddress key, Pending state, AutoLogin.Outcome automatic,
            boolean first) {
        state.busy.set(true);
        service.sendLoginCode(player.getName()).whenComplete((delivery, failure) ->
                player.getScheduler().run(plugin, task -> {
                    state.busy.set(false);
                    if (pending.get(key) != state) {
                        return;
                    }
                    if (failure != null || !sent(delivery.result())) {
                        if (failure != null) {
                            logger.error("Could not send the login code of {}", player.getName(), failure);
                        } else {
                            logger.warn("Could not send the login code of {} by {}: {}", player.getName(),
                                    delivery.channel(), delivery.result());
                        }
                        player.kick(messages.get(failure == null && delivery.result() == LinkResult.THROTTLED
                                ? "kick.code-wait" : "kick.code-not-sent"));
                        return;
                    }
                    state.awaitingCode = true;
                    state.recoveryChannel = null;
                    state.codeOutcome = automatic;
                    state.codeChannel = ConnectionListener.channelName(delivery.channel());
                    state.failures = 0;
                    if (delivery.channel() != null) {
                        startTimeout(player, key, state, codeTime());
                    } else if (!first) {
                        startTimeout(player, key, state);
                    }
                    if (first) {
                        startPrompting(player, state);
                        return;
                    }
                    remind(player, state);
                    view.prompt(player);
                    if (settings.titles()) {
                        player.showTitle(Title.title(messages.get("classic.title-code"),
                                messages.get("classic.subtitle-code"),
                                Title.Times.times(Duration.ZERO, settings.loginTimeout(), Duration.ofMillis(500))));
                    }
                }, null));
    }

    /** The login timeout, and at least {@link ConnectionListener#SENT_CODE_TIME} to read a sent code. */
    private Duration codeTime() {
        return settings.loginTimeout().compareTo(ConnectionListener.SENT_CODE_TIME) < 0
                ? ConnectionListener.SENT_CODE_TIME : settings.loginTimeout();
    }

    private static boolean sent(LinkResult result) {
        return result == LinkResult.SENT || result == LinkResult.ALREADY_SENT || result == LinkResult.SUCCESS;
    }

    /** {@code /recover}: sends a recovery code to the account's email or Discord account. */
    public void startRecovery(Player player) {
        SocketAddress key = key(player);
        if (sessions.isAuthenticated(key)) {
            player.sendMessage(messages.get("classic.already-logged-in"));
            return;
        }
        Pending state = pending.get(key);
        if (state == null) {
            return;
        }
        if (state.awaitingCode || !state.registered) {
            remind(player, state);
            return;
        }
        if (!state.busy.compareAndSet(false, true)) {
            player.sendMessage(messages.get("classic.busy"));
            return;
        }
        service.startRecovery(player.getName(), ip(player)).whenComplete((delivery, failure) ->
                player.getScheduler().run(plugin, task -> {
                    state.busy.set(false);
                    if (pending.get(key) != state) {
                        return;
                    }
                    if (failure != null || !sent(delivery.result())) {
                        if (failure != null) {
                            logger.error("Could not send the recovery code of {}", player.getName(), failure);
                        } else if (delivery.result() == LinkResult.UNAVAILABLE) {
                            logger.warn("Could not send the recovery code of {} by {}", player.getName(),
                                    delivery.channel());
                        }
                        player.sendMessage(messages.get(failure == null && delivery.result() == LinkResult.THROTTLED
                                ? "error.throttled" : "error.recovery-unavailable"));
                        return;
                    }
                    logger.info("{} asked for a recovery code from {}", player.getName(), ip(player));
                    state.recoveryChannel = ConnectionListener.channelName(delivery.channel());
                    startTimeout(player, key, state, codeTime());
                    remind(player, state);
                }, null));
    }

    /** {@code /recover <code> <password> <password>}: replaces a forgotten password. */
    public void recover(Player player, String code, String password, String confirm) {
        SocketAddress key = key(player);
        Pending state = pending.get(key);
        if (state != null && state.recoveryChannel == null && !sessions.isAuthenticated(key)) {
            player.sendMessage(messages.get("classic.recover-first"));
            return;
        }
        attempt(player, false, false, true,
                () -> service.finishRecovery(player.getName(), code, password, confirm, ip(player)));
    }

    public void login(Player player, String password) {
        attempt(player, false, false, false, () -> service.login(player.getName(), password, ip(player)));
    }

    public void register(Player player, String password, String confirm) {
        attempt(player, true, false, false, () -> service.register(
                player.getName(), player.getUniqueId(), password, confirm, ip(player)));
    }

    /** {@code /code}: the second factor, after the first step of the login passed. */
    public void code(Player player, String code) {
        attempt(player, false, true, false, () -> service.verifyCode(player.getName(), code, ip(player)));
    }

    private void attempt(Player player, boolean register, boolean code, boolean recovery,
            Supplier<CompletableFuture<AuthResult>> action) {
        SocketAddress key = key(player);
        if (sessions.isAuthenticated(key)) {
            player.sendMessage(messages.get("classic.already-logged-in"));
            return;
        }
        Pending state = pending.get(key);
        if (state == null) {
            return;
        }
        if (state.awaitingCode != code) {
            // /login after the password was accepted, or /code before it.
            if (code) {
                player.sendMessage(messages.get("classic.no-code-needed"));
            } else {
                remind(player, state);
            }
            return;
        }
        if (!state.busy.compareAndSet(false, true)) {
            player.sendMessage(messages.get("classic.busy"));
            return;
        }
        CompletableFuture<AuthResult> result;
        try {
            result = action.get();
        } catch (RuntimeException e) {
            state.busy.set(false);
            logger.error("Error authenticating {}", player.getName(), e);
            player.sendMessage(messages.get("error.internal"));
            return;
        }
        result.whenComplete((outcome, failure) ->
                // Back on the player's thread. If they already left, the scheduler runs nothing and no
                // session is left without a connection.
                player.getScheduler().run(plugin, task -> {
                    state.busy.set(false);
                    if (pending.get(key) != state) {
                        return;
                    }
                    if (failure != null) {
                        logger.error("Error authenticating {}", player.getName(), failure);
                        player.sendMessage(messages.get("error.internal"));
                    } else if (code) {
                        finishCode(player, key, state, outcome);
                    } else if (recovery) {
                        finishRecovery(player, key, state, outcome);
                    } else {
                        finish(player, key, state, register, outcome);
                    }
                }, null));
    }

    /**
     * The login is complete: after a password ({@code automatic} is {@code null}) or without one,
     * and after the code if the account needed it.
     */
    private void loggedIn(Player player, SocketAddress key, Pending state, boolean register, AutoLogin.Outcome automatic) {
        loggedIn(player, key, state, register, automatic, true);
    }

    private void loggedIn(Player player, SocketAddress key, Pending state, boolean register, AutoLogin.Outcome automatic,
            boolean withPassword) {
        openSession(player, key, state, LoginEvents.method(automatic, register, state.recovered),
                LoginEvents.createdAccount(automatic, register),
                () -> announce(player, key, register, automatic, withPassword));
    }

    /**
     * Opens the session. With mandatory linking, first reads the account's links, so a player who
     * must link is restricted from the first moment of the session.
     */
    private void openSession(Player player, SocketAddress key, Pending state, LoginMethod method,
            boolean createdAccount, Runnable then) {
        if (!links.enabled()) {
            if (!sessions.authenticate(key, player.getName())) {
                player.kick(messages.get("kick.already-online"));
                return;
            }
            authenticated(player, key, state);
            then.run();
            LoginEvents.fire(player, method, createdAccount);
            return;
        }
        state.busy.set(true);
        service.find(player.getName()).whenComplete((account, failure) -> player.getScheduler().run(plugin, task -> {
            state.busy.set(false);
            if (pending.get(key) != state) {
                return;
            }
            if (failure != null) {
                logger.error("Could not look up the account of {}", player.getName(), failure);
                player.kick(messages.get("kick.internal"));
                return;
            }
            links.update(player.getName(), account.orElse(null));
            if (!sessions.authenticate(key, player.getName())) {
                player.kick(messages.get("kick.already-online"));
                return;
            }
            authenticated(player, key, state);
            then.run();
            links.start(player);
            LoginEvents.fire(player, method, createdAccount);
        }, null));
    }

    private void announce(Player player, SocketAddress key, boolean register, AutoLogin.Outcome automatic,
            boolean withPassword) {
        if (automatic != null) {
            String message = AutoLogin.messageKey(automatic);
            if (message != null) {
                player.sendMessage(messages.get(message));
            }
            logger.info("{} {} from {}", player.getName(), AutoLogin.describe(automatic), ip(player));
            return;
        }
        player.sendMessage(messages.get(register ? "classic.registered" : "classic.logged-in"));
        logger.info("{} {} from {}", player.getName(), register ? "registered" : "logged in", ip(player));
        if (!register && withPassword) {
            autoLogin.afterPasswordLogin(key, player.getName(), player.getUniqueId()).thenAccept(linked -> {
                if (linked != null) {
                    player.getScheduler().run(plugin, task -> player.sendMessage(messages.get(linked)), null);
                }
            });
        }
    }

    private void finishRecovery(Player player, SocketAddress key, Pending state, AuthResult outcome) {
        if (outcome == AuthResult.SUCCESS || outcome == AuthResult.NEEDS_CODE) {
            // Whoever had the old password must not come back with a stored session.
            actions.passwordRecovered(player.getName());
            logger.info("{} replaced a forgotten password from {}", player.getName(), ip(player));
            state.recovered = true;
            player.sendMessage(messages.get("classic.password-recovered"));
            if (outcome == AuthResult.SUCCESS) {
                // Not a password login: a waiting premium link is not completed by a recovery code.
                loggedIn(player, key, state, false, null, false);
            } else {
                enterCodeStep(player, key, state, null, false);
            }
            return;
        }
        if (outcome == AuthResult.WRONG_CODE || outcome == AuthResult.THROTTLED) {
            if (++state.failures >= settings.maxAttempts()) {
                player.kick(messages.get("kick.too-many-codes"));
                return;
            }
            view.failure(player);
        }
        player.sendMessage(messages.error(outcome));
    }

    private void finishCode(Player player, SocketAddress key, Pending state, AuthResult outcome) {
        switch (outcome) {
            case SUCCESS -> loggedIn(player, key, state, false, state.codeOutcome);
            case CODE_UNAVAILABLE -> {
                logger.error("Could not check the second factor of {}: its secret cannot be read. Was secret.key "
                        + "replaced? /bauth 2fa {} off turns it off.", player.getName(), player.getName());
                player.kick(messages.get("kick.code-unavailable"));
            }
            case WRONG_CODE, THROTTLED -> {
                logger.info("{} entered a wrong code from {}", player.getName(), ip(player));
                if (++state.failures >= settings.maxAttempts()) {
                    player.kick(messages.get("kick.too-many-codes"));
                } else {
                    view.failure(player);
                    player.sendMessage(messages.error(outcome));
                }
            }
            default -> player.sendMessage(messages.get("error.internal"));
        }
    }

    private void finish(Player player, SocketAddress key, Pending state, boolean register, AuthResult outcome) {
        if (outcome.isSuccess()) {
            loggedIn(player, key, state, register, null);
            return;
        }
        if (outcome == AuthResult.NEEDS_CODE) {
            // The password was right; the login is complete only with the second factor.
            player.sendMessage(messages.get("classic.password-right"));
            enterCodeStep(player, key, state, null, false);
            return;
        }
        if (outcome == AuthResult.TOO_MANY_ACCOUNTS) {
            player.kick(messages.error(outcome)); // There is nothing else they can do.
            return;
        }
        switch (outcome) {
            case ALREADY_REGISTERED -> state.registered = true;
            case NOT_REGISTERED -> state.registered = false;
            case WRONG_PASSWORD, THROTTLED -> state.failures++;
            default -> {
            }
        }
        if (state.failures >= settings.maxAttempts()) {
            player.kick(messages.get("kick.too-many-attempts"));
            return;
        }
        view.failure(player);
        player.sendMessage(messages.error(outcome));
        if (outcome == AuthResult.ALREADY_REGISTERED || outcome == AuthResult.NOT_REGISTERED) {
            remind(player, state);
        }
    }

    private static SocketAddress key(Player player) {
        return player.getConnection().getAddress();
    }

    private static String ip(Player player) {
        InetSocketAddress address = player.getAddress();
        return address == null ? "unknown" : address.getAddress().getHostAddress();
    }
}
