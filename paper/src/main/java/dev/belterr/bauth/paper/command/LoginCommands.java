package dev.belterr.bauth.paper.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.belterr.bauth.paper.classic.ClassicAuth;
import dev.belterr.bauth.paper.config.Messages;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.slf4j.Logger;

/**
 * {@code /login <password>} and {@code /register <password> <repeat>}, for classic mode.
 *
 * <p>The command line never reaches the server log thanks to
 * {@link dev.belterr.bauth.paper.log.CommandLogFilter}. Any error is caught here so the server does
 * not log it together with the command text.
 */
public final class LoginCommands {

    private static final String PASSWORD = "password";
    private static final String PASSWORDS = "passwords";

    private final ClassicAuth auth;
    private final Messages messages;
    private final Logger logger;

    public LoginCommands(ClassicAuth auth, Messages messages, Logger logger) {
        this.auth = auth;
        this.messages = messages;
        this.logger = logger;
    }

    public LiteralCommandNode<CommandSourceStack> login() {
        return Commands.literal("login")
                .executes(context -> usage(context, "classic.login-usage"))
                .then(Commands.argument(PASSWORD, StringArgumentType.greedyString())
                        .executes(context -> run(context, player ->
                                auth.login(player, StringArgumentType.getString(context, PASSWORD)))))
                .build();
    }

    public LiteralCommandNode<CommandSourceStack> code() {
        return Commands.literal("code")
                .executes(context -> usage(context, "classic.code-usage"))
                .then(Commands.argument(PASSWORD, StringArgumentType.greedyString())
                        .executes(context -> run(context, player ->
                                auth.code(player, StringArgumentType.getString(context, PASSWORD)))))
                .build();
    }

    /**
     * {@code /recover} sends a code to the account's email or Discord account;
     * {@code /recover <code> <password> <password>} sets a new password with it.
     */
    public LiteralCommandNode<CommandSourceStack> recover() {
        return Commands.literal("recover")
                .executes(context -> run(context, auth::startRecovery))
                .then(Commands.argument(PASSWORDS, StringArgumentType.greedyString())
                        .executes(context -> run(context, player -> {
                            String[] parts = StringArgumentType.getString(context, PASSWORDS).strip().split("\\s+");
                            if (parts.length != 3) {
                                player.sendMessage(messages.get("classic.recover-usage"));
                                return;
                            }
                            auth.recover(player, parts[0], parts[1], parts[2]);
                        })))
                .build();
    }

    public LiteralCommandNode<CommandSourceStack> register() {
        return Commands.literal("register")
                .executes(context -> usage(context, "classic.register-usage"))
                .then(Commands.argument(PASSWORDS, StringArgumentType.greedyString())
                        .executes(context -> run(context, player -> {
                            String[] parts = StringArgumentType.getString(context, PASSWORDS).strip().split("\\s+");
                            if (parts.length != 2) {
                                player.sendMessage(messages.get("classic.register-usage"));
                                return;
                            }
                            auth.register(player, parts[0], parts[1]);
                        })))
                .build();
    }

    private int usage(CommandContext<CommandSourceStack> context, String key) {
        context.getSource().getSender().sendMessage(messages.get(key));
        return Command.SINGLE_SUCCESS;
    }

    private int run(CommandContext<CommandSourceStack> context, java.util.function.Consumer<Player> action) {
        CommandSender sender = context.getSource().getSender();
        if (!(sender instanceof Player player)) {
            sender.sendMessage(messages.get("command.players-only"));
            return Command.SINGLE_SUCCESS;
        }
        try {
            action.accept(player);
        } catch (RuntimeException e) {
            // Without the command text: it contains the password.
            logger.error("Error in a login command from {}: {}", player.getName(), e.getClass().getName());
            player.sendMessage(messages.get("error.internal"));
        }
        return Command.SINGLE_SUCCESS;
    }
}
