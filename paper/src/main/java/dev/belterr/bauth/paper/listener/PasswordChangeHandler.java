package dev.belterr.bauth.paper.listener;

import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.dialog.AuthDialogs;
import io.papermc.paper.dialog.DialogResponseView;
import java.net.InetSocketAddress;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/** Handles the password change dialog response from an in-game player. */
public final class PasswordChangeHandler {

    private final Plugin plugin;
    private final AuthService service;
    private final AuthDialogs dialogs;
    private final Messages messages;
    private final Logger logger;

    public PasswordChangeHandler(
            Plugin plugin, AuthService service, AuthDialogs dialogs, Messages messages, Logger logger) {
        this.plugin = plugin;
        this.service = service;
        this.dialogs = dialogs;
        this.messages = messages;
        this.logger = logger;
    }

    public void handle(Player player, DialogResponseView response) {
        InetSocketAddress address = player.getAddress();
        String ip = address == null ? "unknown" : address.getAddress().getHostAddress();
        service.changePassword(
                        player.getName(),
                        AuthDialogs.text(response, AuthDialogs.CURRENT),
                        AuthDialogs.text(response, AuthDialogs.PASSWORD),
                        AuthDialogs.text(response, AuthDialogs.CONFIRM),
                        ip)
                .whenComplete((result, failure) ->
                        // Back on the player's thread, which on Folia is their region's thread.
                        player.getScheduler().run(plugin, task -> {
                            if (failure != null) {
                                logger.error("Error changing the password of {}", player.getName(), failure);
                                player.sendMessage(messages.get("error.internal"));
                            } else if (result.isSuccess()) {
                                player.sendMessage(messages.get("command.password-changed"));
                                logger.info("{} changed their password", player.getName());
                            } else {
                                player.showDialog(dialogs.changePassword(messages.error(result)));
                            }
                        }, null));
    }
}
