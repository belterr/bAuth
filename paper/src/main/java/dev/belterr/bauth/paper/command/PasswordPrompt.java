package dev.belterr.bauth.paper.command;

import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.auth.AuthResult;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.dialog.AuthDialogs;
import dev.belterr.bauth.paper.hook.BedrockDetector;
import io.papermc.paper.dialog.DialogResponseView;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * Asks a logged-in player for their password again before a change that could take the account
 * away from them: linking or unlinking an email or Discord account, or changing the second factor.
 * Someone at an unattended computer cannot make those changes. In dialog mode it asks in a dialog;
 * in classic mode, for clients that may not show dialogs, the player answers with
 * {@code /password <password>} within two minutes.
 *
 * <p>Accounts without a password (Bedrock players) skip it only if Floodgate confirms the player
 * and it is the Bedrock player linked to the account.
 */
public final class PasswordPrompt {

    private static final int MAX_TRIES = 3;
    private static final Duration CLASSIC_TIME = Duration.ofMinutes(2);

    private record Waiting(String reasonKey, Runnable action, int tries, Instant expires) {

        Waiting retry() {
            return new Waiting(reasonKey, action, tries + 1, expires);
        }
    }

    private final Plugin plugin;
    private final AuthService service;
    private final AuthDialogs dialogs;
    private final Messages messages;
    private final BedrockDetector bedrock;
    private final Logger logger;
    private final boolean classic;
    private final Map<UUID, Waiting> waiting = new ConcurrentHashMap<>();

    public PasswordPrompt(Plugin plugin, AuthService service, AuthDialogs dialogs, Messages messages,
            BedrockDetector bedrock, boolean classic, Logger logger) {
        this.classic = classic;
        this.plugin = plugin;
        this.service = service;
        this.dialogs = dialogs;
        this.messages = messages;
        this.bedrock = bedrock;
        this.logger = logger;
    }

    /**
     * Runs {@code action} on the player's thread once the password is confirmed.
     *
     * @param reasonKey message that says what the password is for
     */
    public void ask(Player player, String reasonKey, Runnable action) {
        service.find(player.getName()).whenComplete((account, failure) ->
                player.getScheduler().run(plugin, task -> {
                    if (failure != null || account.isEmpty()) {
                        if (failure != null) {
                            logger.error("Could not look up the account of {}", player.getName(), failure);
                        }
                        player.sendMessage(messages.get("error.internal"));
                        return;
                    }
                    if (Account.NO_PASSWORD.equals(account.get().passwordHash())) {
                        UUID id = player.getUniqueId();
                        if (bedrock.isBedrock(id) && id.equals(account.get().bedrockId())) {
                            action.run();
                        } else {
                            player.sendMessage(messages.get("command.needs-password"));
                        }
                        return;
                    }
                    if (classic) {
                        waiting.put(player.getUniqueId(),
                                new Waiting(reasonKey, action, 0, Instant.now().plus(CLASSIC_TIME)));
                        player.sendMessage(messages.get(reasonKey));
                        player.sendMessage(messages.get("classic.password-ask"));
                    } else {
                        waiting.put(player.getUniqueId(), new Waiting(reasonKey, action, 0, null));
                        player.showDialog(dialogs.confirmPassword(messages.get(reasonKey), null));
                    }
                }, null));
    }

    /** The answer to the dialog. */
    public void handle(Player player, DialogResponseView response) {
        Waiting entry = waiting.remove(player.getUniqueId());
        if (entry == null || entry.expires() != null) {
            return; // Answered twice, or the player left and came back.
        }
        check(player, entry, AuthDialogs.text(response, AuthDialogs.PASSWORD));
    }

    /** {@code /password <password>}, the answer in classic mode. */
    public void answer(Player player, String password) {
        Waiting entry = waiting.remove(player.getUniqueId());
        if (entry == null || entry.expires() == null || Instant.now().isAfter(entry.expires())) {
            player.sendMessage(messages.get("classic.password-nothing"));
            return;
        }
        check(player, entry, password);
    }

    private void check(Player player, Waiting entry, String password) {
        InetSocketAddress address = player.getAddress();
        String ip = address == null ? "unknown" : address.getAddress().getHostAddress();
        service.checkPassword(player.getName(), password, ip)
                .whenComplete((result, failure) -> player.getScheduler().run(plugin, task -> {
                    if (failure != null) {
                        logger.error("Could not check the password of {}", player.getName(), failure);
                        player.sendMessage(messages.get("error.internal"));
                    } else if (result == AuthResult.SUCCESS) {
                        entry.action().run();
                    } else if (entry.tries() + 1 >= MAX_TRIES || result == AuthResult.THROTTLED) {
                        if (entry.expires() == null) {
                            player.closeDialog();
                        }
                        player.sendMessage(messages.error(result));
                    } else {
                        waiting.put(player.getUniqueId(), entry.retry());
                        Component error = messages.error(result);
                        if (entry.expires() == null) {
                            player.showDialog(dialogs.confirmPassword(messages.get(entry.reasonKey()), error));
                        } else {
                            player.sendMessage(error);
                            player.sendMessage(messages.get("classic.password-ask"));
                        }
                    }
                }, null));
    }

    public void forget(UUID player) {
        waiting.remove(player);
    }
}
