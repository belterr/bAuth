package dev.belterr.bauth.paper.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.belterr.bauth.api.BAuthApi;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.core.auth.LinkChannel;
import dev.belterr.bauth.core.auth.LinkResult;
import dev.belterr.bauth.core.auth.ReconnectSessions;
import dev.belterr.bauth.core.importer.AuthMeImporter;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.importer.AuthMeSource;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/** The {@code /bauth} admin command. */
public final class BAuthCommand {

    private static final String ADMIN_PERMISSION = "bauth.admin";
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final Plugin plugin;
    private final BAuthApi api;
    private final AuthService service;
    private final AuthSessions sessions;
    private final ReconnectSessions reconnect;
    private final Messages messages;
    private final Logger logger;

    public BAuthCommand(
            Plugin plugin,
            BAuthApi api,
            AuthService service,
            AuthSessions sessions,
            ReconnectSessions reconnect,
            Messages messages,
            dev.belterr.bauth.paper.link.EmailSender email,
            dev.belterr.bauth.paper.api.AccountActions actions,
            Logger logger) {
        this.actions = actions;
        this.email = email;
        this.plugin = plugin;
        this.api = api;
        this.service = service;
        this.sessions = sessions;
        this.reconnect = reconnect;
        this.messages = messages;
        this.logger = logger;
    }

    private final dev.belterr.bauth.paper.api.AccountActions actions;
    /** {@code null} when email is off. */
    private final dev.belterr.bauth.paper.link.EmailSender email;

    public LiteralCommandNode<CommandSourceStack> create() {
        return Commands.literal("bauth")
                .requires(source -> source.getSender().hasPermission(ADMIN_PERMISSION))
                .then(Commands.literal("version").executes(context -> {
                    context.getSource().getSender().sendMessage(messages.get(
                            "command.version", Placeholder.unparsed("version", api.version())));
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("monitor").executes(context -> {
                    new MonitorReport(messages).send(context.getSource().getSender(), service.timings().snapshot(), service.load());
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("account")
                        .then(Commands.argument("name", StringArgumentType.word()).executes(context -> {
                            account(context.getSource().getSender(), StringArgumentType.getString(context, "name"));
                            return Command.SINGLE_SUCCESS;
                        })))
                // Deleting an account or forcing a password is only allowed from the console.
                .then(Commands.literal("unregister")
                        .requires(BAuthCommand::isConsole)
                        .then(Commands.argument("name", StringArgumentType.word()).executes(context -> {
                            unregister(context.getSource().getSender(), StringArgumentType.getString(context, "name"));
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(Commands.literal("import")
                        .requires(BAuthCommand::isConsole)
                        .then(Commands.literal("authme").executes(context -> {
                            importAuthMe(context.getSource().getSender());
                            return Command.SINGLE_SUCCESS;
                        }))
                        .then(Commands.literal("sqlite").executes(context -> {
                            importSqlite(context.getSource().getSender());
                            return Command.SINGLE_SUCCESS;
                        })))
                // Premium on or off for an account, for example when its owner lost access.
                .then(Commands.literal("premium")
                        .requires(BAuthCommand::isConsole)
                        .then(Commands.argument("name", StringArgumentType.word())
                                .then(Commands.literal("on").executes(context -> {
                                    premium(context.getSource().getSender(),
                                            StringArgumentType.getString(context, "name"), true);
                                    return Command.SINGLE_SUCCESS;
                                }))
                                .then(Commands.literal("off").executes(context -> {
                                    premium(context.getSource().getSender(),
                                            StringArgumentType.getString(context, "name"), false);
                                    return Command.SINGLE_SUCCESS;
                                }))))
                // Checks the email settings by sending a message.
                .then(Commands.literal("email-test")
                        .requires(BAuthCommand::isConsole)
                        .then(Commands.argument("address", StringArgumentType.greedyString()).executes(context -> {
                            emailTest(context.getSource().getSender(),
                                    StringArgumentType.getString(context, "address").strip());
                            return Command.SINGLE_SUCCESS;
                        })))
                // For a player who lost their authenticator app.
                .then(Commands.literal("2fa")
                        .requires(BAuthCommand::isConsole)
                        .then(Commands.argument("name", StringArgumentType.word())
                                .then(Commands.literal("off").executes(context -> {
                                    twoFactorOff(context.getSource().getSender(),
                                            StringArgumentType.getString(context, "name"));
                                    return Command.SINGLE_SUCCESS;
                                }))))
                // For a player who lost access to the linked email or Discord account.
                .then(Commands.literal("unlink")
                        .requires(BAuthCommand::isConsole)
                        .then(Commands.argument("name", StringArgumentType.word())
                                .then(Commands.literal("email").executes(context -> {
                                    unlink(context.getSource().getSender(),
                                            StringArgumentType.getString(context, "name"), LinkChannel.EMAIL);
                                    return Command.SINGLE_SUCCESS;
                                }))
                                .then(Commands.literal("discord").executes(context -> {
                                    unlink(context.getSource().getSender(),
                                            StringArgumentType.getString(context, "name"), LinkChannel.DISCORD);
                                    return Command.SINGLE_SUCCESS;
                                }))))
                .then(Commands.literal("setpassword")
                        .requires(BAuthCommand::isConsole)
                        .then(Commands.argument("name", StringArgumentType.word())
                                .then(Commands.argument("password", StringArgumentType.greedyString())
                                        .executes(context -> {
                                            setPassword(
                                                    context.getSource().getSender(),
                                                    StringArgumentType.getString(context, "name"),
                                                    StringArgumentType.getString(context, "password"));
                                            return Command.SINGLE_SUCCESS;
                                        }))))
                .build();
    }

    private static boolean isConsole(CommandSourceStack source) {
        return source.getSender() instanceof ConsoleCommandSender;
    }

    private void account(CommandSender sender, String name) {
        service.find(name).whenComplete((account, failure) -> {
            if (failure != null) {
                fail(sender, "look up the account of " + name, failure);
            } else if (account.isEmpty()) {
                sender.sendMessage(messages.get("command.account-not-found", Placeholder.unparsed("name", name)));
            } else {
                sender.sendMessage(messages.get("command.account-info",
                        Placeholder.unparsed("name", account.get().name()),
                        Placeholder.unparsed("registered", format(account.get().registeredAt())),
                        Placeholder.unparsed("last-login", format(account.get().lastLogin())),
                        Placeholder.unparsed("last-ip", String.valueOf(account.get().lastIp()))));
                sender.sendMessage(messages.get("command.account-links",
                        Placeholder.unparsed("premium", account.get().premiumMode().name().toLowerCase(java.util.Locale.ROOT)),
                        Placeholder.unparsed("bedrock", account.get().bedrockId() == null ? "-" : "yes"),
                        Placeholder.unparsed("email", account.get().email() == null ? "-" : "yes"),
                        Placeholder.unparsed("discord", account.get().discordId() == null ? "-" : "yes"),
                        Placeholder.unparsed("two-factor",
                                account.get().twoFactor().name().toLowerCase(java.util.Locale.ROOT))));
            }
        });
    }

    private void unregister(CommandSender sender, String name) {
        actions.unregister(name).whenComplete((deleted, failure) -> {
            if (failure != null) {
                fail(sender, "delete the account of " + name, failure);
            } else if (deleted.isEmpty()) {
                sender.sendMessage(messages.get("command.account-not-found", Placeholder.unparsed("name", name)));
            } else {
                sender.sendMessage(messages.get("command.account-deleted", Placeholder.unparsed("name", name)));
            }
        });
    }

    /**
     * "on" only marks the account as waiting: like /premium, it becomes premium when the next join
     * is verified by Mojang, so a mistyped name cannot lock anyone out.
     */
    private void premium(CommandSender sender, String name, boolean on) {
        (on ? service.requestPremium(name) : service.setOffline(name)).whenComplete((result, failure) -> {
            if (failure != null) {
                fail(sender, "change the premium login of " + name, failure);
                return;
            }
            String key = switch (result) {
                case SUCCESS -> on ? "command.premium-set" : "command.premium-unset";
                case NOT_REGISTERED -> "command.account-not-found";
                case NO_PASSWORD -> "command.premium-no-password";
                default -> "command.premium-unchanged";
            };
            sender.sendMessage(messages.get(key, Placeholder.unparsed("name", name)));
        });
    }

    private void emailTest(CommandSender sender, String address) {
        if (email == null) {
            sender.sendMessage(messages.get("command.email-off"));
            return;
        }
        email.send(address, messages.plain("email.test-subject"), messages.plain("email.test-body"))
                .whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        logger.warn("The test email could not be sent: {}", failure.getMessage());
                        sender.sendMessage(messages.get("command.email-test-failed"));
                    } else {
                        sender.sendMessage(messages.get("command.email-test-sent"));
                    }
                });
    }

    private void twoFactorOff(CommandSender sender, String name) {
        service.adminDisableTwoFactor(name).whenComplete((result, failure) -> {
            if (failure != null) {
                fail(sender, "turn off the second factor of " + name, failure);
                return;
            }
            String key = switch (result) {
                case SUCCESS -> "command.two-factor-off";
                case NOT_REGISTERED -> "command.account-not-found";
                default -> "command.two-factor-not-on";
            };
            sender.sendMessage(messages.get(key, Placeholder.unparsed("name", name)));
        });
    }

    private void unlink(CommandSender sender, String name, LinkChannel channel) {
        String suffix = channel.name().toLowerCase(java.util.Locale.ROOT);
        service.adminUnlink(name, channel).whenComplete((unlink, failure) -> {
            if (failure != null) {
                fail(sender, "remove the " + suffix + " link of " + name, failure);
                return;
            }
            if (unlink.result() == LinkResult.SUCCESS) {
                logger.info("The {} link of {} was removed from the console{}", suffix, name,
                        unlink.twoFactorOff() ? ", with the second factor that used it" : "");
            }
            String key = switch (unlink.result()) {
                case SUCCESS -> unlink.twoFactorOff() ? "command.unlinked-two-factor-" + suffix : "command.unlinked-" + suffix;
                case NOT_REGISTERED -> "command.account-not-found";
                default -> "command.not-linked-" + suffix;
            };
            sender.sendMessage(messages.get(key, Placeholder.unparsed("name", name)));
        });
    }

    private void setPassword(CommandSender sender, String name, String password) {
        actions.setPassword(name, password).whenComplete((result, failure) -> {
            if (failure != null) {
                fail(sender, "change the password of " + name, failure);
            } else if (result.isSuccess()) {
                sender.sendMessage(messages.get("command.password-set", Placeholder.unparsed("name", name)));
            } else {
                sender.sendMessage(messages.error(result));
            }
        });
    }

    /**
     * Copies the accounts of AuthMe, read from {@code plugins/AuthMe}. Names that already have an
     * bAuth account are left as they are, so running it twice is harmless.
     */
    private void importAuthMe(CommandSender sender) {
        Path folder = plugin.getDataFolder().toPath().getParent().resolve("AuthMe");
        AuthMeSource source;
        try {
            source = AuthMeSource.load(folder);
        } catch (IllegalStateException e) {
            sender.sendMessage(messages.get("command.import-not-found",
                    Placeholder.unparsed("folder", folder.toString())));
            return;
        }
        sender.sendMessage(messages.get("command.import-started",
                Placeholder.unparsed("source", source.describe())));
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            AuthMeImporter.Result result;
            try (Connection connection = source.open()) {
                result = AuthMeImporter.read(connection, source.schema(), Instant.now());
            } catch (SQLException | RuntimeException e) {
                logger.error("Could not read the AuthMe accounts from {}", source.describe(), e);
                sender.sendMessage(messages.get("command.import-failed",
                        Placeholder.unparsed("reason", String.valueOf(e.getMessage()))));
                return;
            }
            service.importAccounts(result.accounts()).whenComplete((saved, failure) -> {
                if (failure != null) {
                    fail(sender, "save the imported AuthMe accounts", failure);
                    return;
                }
                sender.sendMessage(messages.get("command.import-done",
                        Placeholder.unparsed("imported", String.valueOf(saved)),
                        Placeholder.unparsed("skipped", String.valueOf(result.accounts().size() - saved)),
                        Placeholder.unparsed("invalid", String.valueOf(result.invalid()))));
                if (!result.unsupported().isEmpty()) {
                    List<String> names = result.unsupported();
                    String shown = String.join(", ", names.subList(0, Math.min(20, names.size())))
                            + (names.size() > 20 ? ", ..." : "");
                    sender.sendMessage(messages.get("command.import-unsupported",
                            Placeholder.unparsed("count", String.valueOf(names.size())),
                            Placeholder.unparsed("names", shown)));
                }
            });
        });
    }

    /** Copies the accounts of the local bauth.db to the configured database server. */
    private void importSqlite(CommandSender sender) {
        service.copyLocalAccounts().whenComplete((copied, failure) -> {
            if (failure != null) {
                fail(sender, "copy the local accounts to the database server", failure);
            } else if (copied < 0) {
                sender.sendMessage(messages.get("command.import-sqlite-not-remote"));
            } else {
                sender.sendMessage(messages.get("command.import-sqlite-done",
                        Placeholder.unparsed("copied", String.valueOf(copied))));
            }
        });
    }

    private void fail(CommandSender sender, String action, Throwable failure) {
        logger.error("Could not {}", action, failure);
        sender.sendMessage(messages.get("error.internal"));
    }

    private static String format(Instant instant) {
        return instant == null ? "-" : DATE.format(instant);
    }
}
