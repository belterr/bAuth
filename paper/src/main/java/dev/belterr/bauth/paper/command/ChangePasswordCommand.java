package dev.belterr.bauth.paper.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.dialog.AuthDialogs;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import java.net.InetSocketAddress;
import java.util.function.Consumer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * {@code /changepassword}. In dialog mode it takes no arguments and opens a dialog, so the
 * password goes through neither the command system nor the server log. In classic mode, for
 * clients that may not show dialogs, it is {@code /changepassword <current> <new> <new>}, like
 * {@code /register}; a password with a space cannot be given this way. Also, in classic mode,
 * {@code /password <password>} answers {@link PasswordPrompt}.
 *
 * <p>The lines never reach the server log ({@link CommandNames#HIDDEN_FROM_LOG}). Any error is
 * caught here so the server does not log it together with the command text.
 */
public final class ChangePasswordCommand {

    private static final String PASSWORDS = "passwords";

    private final Plugin plugin;
    private final AuthService service;
    private final AuthSessions sessions;
    private final AuthDialogs dialogs;
    private final PasswordPrompt prompt;
    private final Messages messages;
    private final boolean classic;
    private final Logger logger;

    public ChangePasswordCommand(Plugin plugin, AuthService service, AuthSessions sessions, AuthDialogs dialogs,
            PasswordPrompt prompt, Messages messages, boolean classic, Logger logger) {
        this.plugin = plugin;
        this.service = service;
        this.sessions = sessions;
        this.dialogs = dialogs;
        this.prompt = prompt;
        this.messages = messages;
        this.classic = classic;
        this.logger = logger;
    }

    public LiteralCommandNode<CommandSourceStack> changePassword() {
        var root = Commands.literal("changepassword");
        if (!classic) {
            return root.executes(context -> run(context.getSource(),
                    player -> player.showDialog(dialogs.changePassword(null)))).build();
        }
        return root
                .executes(context -> run(context.getSource(),
                        player -> player.sendMessage(messages.get("classic.changepassword-usage"))))
                .then(Commands.argument(PASSWORDS, StringArgumentType.greedyString())
                        .executes(context -> run(context.getSource(), player -> {
                            String[] parts = StringArgumentType.getString(context, PASSWORDS).strip().split("\\s+");
                            if (parts.length != 3) {
                                player.sendMessage(messages.get("classic.changepassword-usage"));
                                return;
                            }
                            change(player, parts[0], parts[1], parts[2]);
                        })))
                .build();
    }

    /** {@code /password <password>}: classic mode only. */
    public LiteralCommandNode<CommandSourceStack> password() {
        return Commands.literal("password")
                .executes(context -> run(context.getSource(),
                        player -> player.sendMessage(messages.get("classic.password-usage"))))
                .then(Commands.argument(PASSWORDS, StringArgumentType.greedyString())
                        .executes(context -> run(context.getSource(),
                                player -> prompt.answer(player, StringArgumentType.getString(context, PASSWORDS).strip()))))
                .build();
    }

    private void change(Player player, String current, String password, String confirmation) {
        InetSocketAddress address = player.getAddress();
        String ip = address == null ? "unknown" : address.getAddress().getHostAddress();
        service.changePassword(player.getName(), current, password, confirmation, ip)
                .whenComplete((result, failure) -> player.getScheduler().run(plugin, task -> {
                    if (failure != null) {
                        logger.error("Error changing the password of {}", player.getName(), failure);
                        player.sendMessage(messages.get("error.internal"));
                    } else if (result.isSuccess()) {
                        player.sendMessage(messages.get("command.password-changed"));
                        logger.info("{} changed their password", player.getName());
                    } else {
                        player.sendMessage(messages.error(result));
                    }
                }, null));
    }

    private int run(CommandSourceStack source, Consumer<Player> action) {
        try {
            if (!(source.getSender() instanceof Player player)) {
                source.getSender().sendMessage(messages.get("command.players-only"));
            } else if (sessions.isAuthenticated(player.getConnection().getAddress(), player.getName())) {
                action.accept(player);
            }
        } catch (RuntimeException e) {
            logger.error("The password command failed", e);
            source.getSender().sendMessage(messages.get("error.internal"));
        }
        return Command.SINGLE_SUCCESS;
    }
}
