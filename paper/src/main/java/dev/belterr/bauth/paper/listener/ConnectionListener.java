package dev.belterr.bauth.paper.listener;

import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;
import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.auth.AuthResult;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.core.auth.LinkChannel;
import dev.belterr.bauth.core.auth.LinkResult;
import dev.belterr.bauth.core.auth.ReconnectSessions;
import dev.belterr.bauth.paper.command.PasswordPrompt;
import dev.belterr.bauth.paper.config.AuthMode;
import dev.belterr.bauth.api.LoginMethod;
import dev.belterr.bauth.paper.api.LoginEvents;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.config.PluginSettings;
import dev.belterr.bauth.paper.dialog.AuthDialogs;
import dev.belterr.bauth.paper.hook.BedrockDetector;
import dev.belterr.bauth.paper.link.LinkRequirement;
import dev.belterr.bauth.paper.premium.AutoLogin;
import io.papermc.paper.connection.PlayerCommonConnection;
import io.papermc.paper.connection.PlayerConfigurationConnection;
import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.event.connection.PlayerConnectionValidateLoginEvent;
import io.papermc.paper.event.connection.configuration.AsyncPlayerConnectionConfigureEvent;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import java.net.SocketAddress;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.slf4j.Logger;

/**
 * Authenticates each connection before the player enters the world.
 *
 * <p>State is kept per connection, identified by its socket address (IP and port), which is the
 * same in the login, configuration and play phases.
 */
public final class ConnectionListener implements Listener {

    /** Margin for internal lookups; not the time the player has. */
    private static final long INTERNAL_TIMEOUT_SECONDS = 15;

    /**
     * Least time to type a code sent by email or Discord, counted from when it was sent: the player
     * has to go and read it.
     */
    public static final java.time.Duration SENT_CODE_TIME = java.time.Duration.ofMinutes(3);

    private final AuthService service;
    private final AuthSessions sessions;
    private final ReconnectSessions reconnect;
    private final dev.belterr.bauth.paper.api.AccountActions actions;
    private final AuthDialogs dialogs;
    private final Messages messages;
    private final PluginSettings settings;
    private final BedrockDetector bedrock;
    private final PasswordChangeHandler passwordChange;
    private final PasswordPrompt passwordPrompt;
    private final LinkRequirement links;
    private final AutoLogin autoLogin;
    private final Logger logger;

    /** A button pressed in a dialog, with what the dialog's fields held. */
    private record Click(Key action, DialogResponseView response) {
    }

    /** Dialog answer each connection is waiting for in the configuration phase. */
    private final Map<SocketAddress, CompletableFuture<Click>> pending = new ConcurrentHashMap<>();

    /**
     * Connections that joined without a password (session, premium, Bedrock), with the message
     * they get on reaching the world.
     */
    private final Map<SocketAddress, String> joinMessages = new ConcurrentHashMap<>();

    /** How each connection logged in during configuration: the API's events wait for the join. */
    private final Map<SocketAddress, Login> joinLogins = new ConcurrentHashMap<>();

    private record Login(LoginMethod method, boolean createdAccount) {
    }

    public ConnectionListener(
            AuthService service,
            AuthSessions sessions,
            ReconnectSessions reconnect,
            dev.belterr.bauth.paper.api.AccountActions actions,
            AuthDialogs dialogs,
            Messages messages,
            PluginSettings settings,
            BedrockDetector bedrock,
            PasswordChangeHandler passwordChange,
            PasswordPrompt passwordPrompt,
            LinkRequirement links,
            AutoLogin autoLogin,
            Logger logger) {
        this.service = service;
        this.sessions = sessions;
        this.reconnect = reconnect;
        this.actions = actions;
        this.dialogs = dialogs;
        this.messages = messages;
        this.settings = settings;
        this.bedrock = bedrock;
        this.passwordChange = passwordChange;
        this.passwordPrompt = passwordPrompt;
        this.links = links;
        this.autoLogin = autoLogin;
        this.logger = logger;
    }

    /**
     * Rejects the connection before Paper kicks an online player with the same name, which
     * happens at the end of the login phase.
     */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return;
        }
        String name = event.getName();
        if (!bedrock.isBedrock(event.getUniqueId()) && !service.isValidName(name)) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.invalid-name"));
            return;
        }
        Optional<Account> account;
        try {
            account = service.find(name).get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.internal"));
            return;
        } catch (ExecutionException | TimeoutException e) {
            logger.error("Could not look up the account of {}", name, e);
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.internal"));
            return;
        }
        if (account.isPresent() && !AuthService.nameMatches(account.get(), name)) {
            // With different case the offline UUID would differ: it would be another player with the same account.
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    messages.get("kick.wrong-case", Placeholder.unparsed("name", account.get().name())));
            return;
        }
        if (sessions.isNameAuthenticated(name)) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, messages.get("kick.already-online"));
        }
    }

    /** Runs on one virtual thread per connection; the player stays in configuration until it finishes. */
    @EventHandler
    public void onConfigure(AsyncPlayerConnectionConfigureEvent event) {
        PlayerConfigurationConnection connection = event.getConnection();
        SocketAddress key = connection.getAddress();
        String name = connection.getProfile().getName();
        if (settings.mode() == AuthMode.CLASSIC) {
            return; // In classic mode authentication happens inside the world.
        }
        if (sessions.isAuthenticated(key, name)) {
            // Reconfiguration of a player who is already logged in.
            return;
        }
        // An entry with this address and a different name can only be a leftover from another connection.
        sessions.remove(key);
        try {
            authenticate(connection, key, name);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            connection.disconnect(messages.get("kick.internal"));
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            logger.error("Error authenticating {}", name, e);
            connection.disconnect(messages.get("kick.internal"));
        } finally {
            pending.remove(key);
        }
    }

    private void authenticate(PlayerConfigurationConnection connection, SocketAddress key, String name)
            throws InterruptedException, ExecutionException, TimeoutException {
        UUID uniqueId = connection.getProfile().getId();
        String ip = connection.getClientAddress().getAddress().getHostAddress();
        Audience audience = connection.getAudience();

        boolean isBedrock = bedrock.isBedrock(uniqueId);
        boolean registered = isRegistered(connection, name);
        if (!connection.isConnected()) {
            return;
        }
        AutoLogin.Check check = autoLogin.check(key, name, uniqueId, ip)
                .get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        AutoLogin.Outcome automatic = check.outcome();
        if (automatic == AutoLogin.Outcome.TOO_MANY_ACCOUNTS) {
            connection.disconnect(messages.error(AuthResult.TOO_MANY_ACCOUNTS));
            return;
        }
        if (automatic != AutoLogin.Outcome.NONE) {
            if (check.needsCode() && !askCode(connection, key, name, ip, isBedrock)) {
                return;
            }
            if (!openSession(key, name)) {
                connection.disconnect(messages.get("kick.already-online"));
            } else if (!connection.isConnected()) {
                sessions.remove(key);
            } else {
                joinLogins.put(key, new Login(LoginEvents.method(automatic, false, false),
                        LoginEvents.createdAccount(automatic, false)));
                String message = AutoLogin.messageKey(automatic);
                if (message != null) {
                    joinMessages.put(key, message);
                }
                logger.info("{} {} from {}", name, AutoLogin.describe(automatic), ip);
            }
            return;
        }
        if (registered && autoLogin.mayResume(key, name) && reconnect.canResume(name, ReconnectSessions.ipOf(key))
                && service.resume(name, ip).get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            if (!openSession(key, name)) {
                connection.disconnect(messages.get("kick.already-online"));
            } else if (!connection.isConnected()) {
                sessions.remove(key); // Same case as after checking a password.
            } else {
                joinLogins.put(key, new Login(LoginMethod.SESSION, false));
                joinMessages.put(key, "session.resumed");
                logger.info("{} rejoined with their session from {}", name, ip);
            }
            return;
        }
        long deadline = System.nanoTime() + settings.loginTimeout().toNanos();
        int failures = 0;
        Component error = null;

        while (failures < settings.maxAttempts()) {
            boolean canRecover = registered && canRecover(name);
            Click click = registered
                    ? await(connection, key, deadline, dialogs.login(error, isBedrock, canRecover),
                            AuthDialogs.LOGIN, AuthDialogs.FORGOT)
                    : await(connection, key, deadline, dialogs.register(error, isBedrock), AuthDialogs.REGISTER);
            if (click == null) {
                return; // Timed out (and disconnected) or the connection closed while we were waiting.
            }
            AuthResult result;
            boolean recovered = false;
            if (click.action().equals(AuthDialogs.FORGOT) && canRecover) {
                Recovery recovery = recover(connection, key, name, ip, isBedrock);
                if (recovery.result() == null) {
                    return;
                }
                if (recovery.result() == AuthResult.NOT_REGISTERED) {
                    error = recovery.error();
                    continue; // Back to the password, with the reason it could not start.
                }
                result = recovery.result();
                recovered = true;
            } else {
                DialogResponseView response = click.response();
                String password = AuthDialogs.text(response, AuthDialogs.PASSWORD);
                result = registered
                        ? service.login(name, password, ip).get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        : service.register(name, uniqueId, password, AuthDialogs.text(response, AuthDialogs.CONFIRM), ip)
                                .get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
            if (result == AuthResult.NEEDS_CODE) {
                // The password was right; the login is complete only with the second factor.
                if (!askCode(connection, key, name, ip, isBedrock)) {
                    return;
                }
                result = AuthResult.SUCCESS;
            }

            if (result.isSuccess()) {
                if (!openSession(key, name)) {
                    connection.disconnect(messages.get("kick.already-online"));
                    return;
                }
                // If the client dropped while the password was being checked, the disconnect was already
                // processed and nobody would remove this session: the name would stay locked.
                if (!connection.isConnected()) {
                    sessions.remove(key);
                    return;
                }
                audience.closeDialog();
                joinLogins.put(key, new Login(LoginEvents.method(null, !registered, recovered), !registered));
                logger.info("{} {} from {}", name,
                        recovered ? "logged in with a new password" : registered ? "logged in" : "registered", ip);
                // A waiting premium link needs the password itself, not a recovery code.
                if (registered && !recovered) {
                    String linked = autoLogin.afterPasswordLogin(key, name, uniqueId)
                            .get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    if (linked != null) {
                        joinMessages.put(key, linked);
                    }
                }
                return;
            }
            if (result == AuthResult.TOO_MANY_ACCOUNTS) {
                connection.disconnect(messages.error(result)); // There is nothing else they can do.
                return;
            }
            if (result == AuthResult.ALREADY_REGISTERED) {
                // Another connection registered the name in the meantime, perhaps with different case.
                registered = isRegistered(connection, name);
                if (!connection.isConnected()) {
                    return;
                }
            }
            if (result == AuthResult.WRONG_PASSWORD || result == AuthResult.THROTTLED) {
                failures++;
            }
            error = messages.error(result);
        }
        connection.disconnect(messages.get("kick.too-many-attempts"));
    }

    /**
     * Asks for the second factor's code until it is right, the attempts run out or time is up.
     *
     * @return {@code true} if the code was accepted and the login recorded; otherwise the
     *     connection was closed or is closing
     */
    private boolean askCode(PlayerConfigurationConnection connection, SocketAddress key, String name, String ip,
            boolean isBedrock) throws InterruptedException, ExecutionException, TimeoutException {
        AuthService.Delivery delivery = service.sendLoginCode(name).get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!delivered(delivery.result())) {
            // Fails closed: without the code nobody gets in, not even with the right password.
            logger.warn("Could not send the login code of {} by {}: {}", name, delivery.channel(), delivery.result());
            connection.disconnect(messages.get(
                    delivery.result() == LinkResult.THROTTLED ? "kick.code-wait" : "kick.code-not-sent"));
            return false;
        }
        String channel = channelName(delivery.channel());
        long deadline = System.nanoTime() + codeTime(delivery.channel() != null).toNanos();
        int failures = 0;
        Component error = null;
        while (failures < settings.maxAttempts()) {
            Click click = await(connection, key, deadline, dialogs.code(error, isBedrock, channel), AuthDialogs.CODE);
            if (click == null) {
                return false;
            }
            AuthResult result = service.verifyCode(name, AuthDialogs.text(click.response(), AuthDialogs.CODE_FIELD), ip)
                    .get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            switch (result) {
                case SUCCESS -> {
                    return true;
                }
                case CODE_UNAVAILABLE -> {
                    logger.error("Could not check the second factor of {}: its secret cannot be read. Was secret.key "
                            + "replaced? /bauth 2fa {} off turns it off.", name, name);
                    connection.disconnect(messages.get("kick.code-unavailable"));
                    return false;
                }
                case WRONG_CODE, THROTTLED -> failures++;
                default -> {
                    connection.disconnect(messages.get("kick.internal"));
                    return false;
                }
            }
            logger.info("{} entered a wrong code from {}", name, ip);
            error = messages.error(result);
        }
        connection.disconnect(messages.get("kick.too-many-codes"));
        return false;
    }

    /** What {@link #recover} ended with: a login result, or {@code NOT_REGISTERED} with an error to go back. */
    private record Recovery(AuthResult result, Component error) {
    }

    /**
     * "Forgot password?": sends a code to the account's email or Discord account, then asks for it
     * and a new password.
     *
     * @return {@code SUCCESS} or {@code NEEDS_CODE} once the password was replaced; a result of
     *     {@code null} if the connection was closed; {@code NOT_REGISTERED} with an error to show
     *     the password dialog again
     */
    private Recovery recover(PlayerConfigurationConnection connection, SocketAddress key, String name, String ip,
            boolean isBedrock) throws InterruptedException, ExecutionException, TimeoutException {
        AuthService.Delivery delivery = service.startRecovery(name, ip).get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!delivered(delivery.result())) {
            if (delivery.result() == LinkResult.UNAVAILABLE) {
                logger.warn("Could not send the recovery code of {} by {}", name, delivery.channel());
            }
            return new Recovery(AuthResult.NOT_REGISTERED, messages.get(
                    delivery.result() == LinkResult.THROTTLED ? "error.throttled" : "error.recovery-unavailable"));
        }
        logger.info("{} asked for a recovery code from {}", name, ip);
        String channel = channelName(delivery.channel());
        long deadline = System.nanoTime() + codeTime(true).toNanos();
        int failures = 0;
        Component error = null;
        while (failures < settings.maxAttempts()) {
            Click click = await(connection, key, deadline, dialogs.recover(error, isBedrock, channel), AuthDialogs.RECOVER);
            if (click == null) {
                return new Recovery(null, null);
            }
            DialogResponseView response = click.response();
            AuthResult result = service.finishRecovery(name, AuthDialogs.text(response, AuthDialogs.CODE_FIELD),
                    AuthDialogs.text(response, AuthDialogs.PASSWORD), AuthDialogs.text(response, AuthDialogs.CONFIRM), ip)
                    .get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (result == AuthResult.SUCCESS || result == AuthResult.NEEDS_CODE) {
                // Whoever had the old password must not come back with a stored session.
                actions.passwordRecovered(name);
                logger.info("{} replaced a forgotten password from {}", name, ip);
                return new Recovery(result, null);
            }
            if (result == AuthResult.WRONG_CODE || result == AuthResult.THROTTLED) {
                failures++;
            }
            error = messages.error(result);
        }
        connection.disconnect(messages.get("kick.too-many-codes"));
        return new Recovery(null, null);
    }

    /** Time to type a code: the login timeout, and at least {@link #SENT_CODE_TIME} for a sent one. */
    private java.time.Duration codeTime(boolean sent) {
        java.time.Duration timeout = settings.loginTimeout();
        return sent && timeout.compareTo(SENT_CODE_TIME) < 0 ? SENT_CODE_TIME : timeout;
    }

    /** Whether the account can get a recovery code now. */
    private boolean canRecover(String name) throws InterruptedException, ExecutionException, TimeoutException {
        Optional<Account> account = service.find(name).get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        return account.isPresent() && service.recoveryChannel(account.get()) != null;
    }

    private static boolean delivered(LinkResult result) {
        return result == LinkResult.SENT || result == LinkResult.ALREADY_SENT || result == LinkResult.SUCCESS;
    }

    /** {@code "totp"}, {@code "email"} or {@code "discord"}, for the dialog texts. */
    public static String channelName(LinkChannel channel) {
        return channel == null ? "totp" : channel.name().toLowerCase(Locale.ROOT);
    }

    /**
     * Shows a dialog and waits for one of its buttons. A click meant for an earlier dialog (a double
     * click) is ignored, so it cannot spend a try of this one.
     *
     * @return {@code null} if time ran out (the connection is then closed) or the connection closed
     */
    private Click await(PlayerConfigurationConnection connection, SocketAddress key, long deadline, Dialog dialog,
            Key... expected) throws InterruptedException, ExecutionException {
        connection.getAudience().showDialog(dialog);
        while (true) {
            CompletableFuture<Click> answer = new CompletableFuture<>();
            pending.put(key, answer);
            if (!connection.isConnected()) {
                return null;
            }
            Click click;
            try {
                click = answer.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                connection.disconnect(messages.get("kick.timeout"));
                return null;
            } catch (CancellationException e) {
                return null;
            }
            for (Key wanted : expected) {
                if (wanted.equals(click.action())) {
                    return click;
                }
            }
        }
    }

    /**
     * Opens the session. With mandatory linking, first records whether the account must link, so
     * the player is restricted from the first moment of the session.
     *
     * @return {@code false} if another connection already has a session with that name
     */
    private boolean openSession(SocketAddress key, String name)
            throws InterruptedException, ExecutionException, TimeoutException {
        if (links.enabled()) {
            links.update(name, service.find(name).get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS).orElse(null));
        }
        return sessions.authenticate(key, name);
    }

    /**
     * Checks whether the name has an account. If it has one with different case, disconnects: the
     * offline UUID would differ and two players would share the account.
     */
    private boolean isRegistered(PlayerConfigurationConnection connection, String name)
            throws InterruptedException, ExecutionException, TimeoutException {
        Optional<Account> account = service.find(name).get(INTERNAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (account.isPresent() && !AuthService.nameMatches(account.get(), name)) {
            connection.disconnect(
                    messages.get("kick.wrong-case", Placeholder.unparsed("name", account.get().name())));
        }
        return account.isPresent();
    }

    @EventHandler
    public void onClick(PlayerCustomClickEvent event) {
        Key action = event.getIdentifier();
        PlayerCommonConnection connection = event.getCommonConnection();
        if (action.equals(AuthDialogs.LOGIN) || action.equals(AuthDialogs.REGISTER) || action.equals(AuthDialogs.CODE)
                || action.equals(AuthDialogs.FORGOT) || action.equals(AuthDialogs.RECOVER)) {
            if (connection instanceof PlayerConfigurationConnection) {
                CompletableFuture<Click> answer = pending.get(connection.getAddress());
                if (answer != null) {
                    answer.complete(new Click(action, event.getDialogResponseView()));
                }
            }
        } else if (action.equals(AuthDialogs.CHANGE_PASSWORD)
                && connection instanceof PlayerGameConnection game) {
            passwordChange.handle(game.getPlayer(), event.getDialogResponseView());
        } else if (action.equals(AuthDialogs.CONFIRM_PASSWORD)
                && connection instanceof PlayerGameConnection game) {
            passwordPrompt.handle(game.getPlayer(), event.getDialogResponseView());
        }
    }

    /**
     * Second check, at the end of configuration: nobody enters the world without authenticating,
     * even if the dialog failed for some reason.
     */
    @EventHandler(priority = EventPriority.HIGH)
    public void onValidate(PlayerConnectionValidateLoginEvent event) {
        if (settings.mode() == AuthMode.DIALOG
                && event.getConnection() instanceof PlayerConfigurationConnection connection
                && !sessions.isAuthenticated(connection.getAddress(), connection.getProfile().getName())) {
            event.kickMessage(messages.get("kick.not-authenticated"));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        String message = joinMessages.remove(event.getPlayer().getConnection().getAddress());
        if (message != null) {
            event.getPlayer().sendMessage(messages.get(message));
        }
        if (settings.mode() == AuthMode.DIALOG) {
            links.start(event.getPlayer());
        }
        Login login = joinLogins.remove(event.getPlayer().getConnection().getAddress());
        if (login != null && event.getPlayer().isConnected()) {
            LoginEvents.fire(event.getPlayer(), login.method(), login.createdAccount());
        }
    }

    @EventHandler
    public void onClose(PlayerConnectionCloseEvent event) {
        forget(event.getSocketAddress());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        passwordPrompt.forget(event.getPlayer().getUniqueId());
        links.stop(event.getPlayer());
        forget(event.getPlayer().getConnection().getAddress());
    }

    private void forget(SocketAddress key) {
        CompletableFuture<Click> answer = pending.remove(key);
        if (answer != null) {
            answer.cancel(false);
        }
        joinMessages.remove(key);
        joinLogins.remove(key);
        // Whoever leaves while logged in can come back without a password from the same IP.
        String name = sessions.remove(key);
        if (name != null) {
            reconnect.remember(name, ReconnectSessions.ipOf(key));
        }
    }
}
