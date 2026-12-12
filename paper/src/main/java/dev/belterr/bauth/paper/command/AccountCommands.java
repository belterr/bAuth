package dev.belterr.bauth.paper.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.belterr.bauth.core.account.Account;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.core.auth.LinkChannel;
import dev.belterr.bauth.core.auth.LinkResult;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.link.DiscordClient;
import dev.belterr.bauth.paper.link.LinkRequirement;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import java.net.InetSocketAddress;
import java.util.Locale;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * {@code /account}: the email and Discord account linked to the player's account, which can
 * recover it and be its second factor.
 *
 * <ul>
 *   <li>{@code /account}: what is linked.
 *   <li>{@code /account email <address>} and {@code /account discord <user>}: ask for the password,
 *       then send a code there; {@code /account confirm <code>} links it.
 *   <li>{@code /account unlink email|discord}: asks for the password, then sends a code there;
 *       {@code /account unlink email|discord <code>} removes it.
 * </ul>
 *
 * <p>The lines never reach the server log ({@link CommandNames#HIDDEN_FROM_LOG}).
 */
public final class AccountCommands {

    private static final String ARGUMENT = "value";

    private final Plugin plugin;
    private final AuthService service;
    private final AuthSessions sessions;
    private final PasswordPrompt prompt;
    private final Messages messages;
    /** {@code null} when Discord is disabled. */
    private final DiscordClient discord;
    private final LinkRequirement links;
    private final Logger logger;

    public AccountCommands(Plugin plugin, AuthService service, AuthSessions sessions, PasswordPrompt prompt,
            Messages messages, DiscordClient discord, LinkRequirement links, Logger logger) {
        this.plugin = plugin;
        this.service = service;
        this.sessions = sessions;
        this.prompt = prompt;
        this.messages = messages;
        this.discord = discord;
        this.links = links;
        this.logger = logger;
    }

    public LiteralCommandNode<CommandSourceStack> create() {
        return Commands.literal("account")
                .executes(context -> run(context.getSource(), this::status))
                .then(withArgument("email", "account.email-usage", this::linkEmail))
                .then(withArgument("discord", "account.discord-usage", this::linkDiscord))
                .then(withArgument("confirm", "account.confirm-usage", this::confirm))
                .then(Commands.literal("unlink")
                        .executes(context -> run(context.getSource(),
                                player -> player.sendMessage(messages.get("account.unlink-usage"))))
                        .then(withOptionalCode("email", LinkChannel.EMAIL))
                        .then(withOptionalCode("discord", LinkChannel.DISCORD)))
                .build();
    }

    private LiteralArgumentBuilder<CommandSourceStack> withArgument(String name, String usageKey,
            java.util.function.BiConsumer<Player, String> action) {
        return Commands.literal(name)
                .executes(context -> run(context.getSource(), player -> player.sendMessage(messages.get(usageKey))))
                .then(Commands.argument(ARGUMENT, StringArgumentType.greedyString())
                        .executes(context -> run(context.getSource(),
                                player -> action.accept(player, StringArgumentType.getString(context, ARGUMENT).strip()))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> withOptionalCode(String name, LinkChannel channel) {
        return Commands.literal(name)
                .executes(context -> run(context.getSource(), player -> startUnlink(player, channel)))
                .then(Commands.argument(ARGUMENT, StringArgumentType.greedyString())
                        .executes(context -> run(context.getSource(),
                                player -> confirmUnlink(player, channel,
                                        StringArgumentType.getString(context, ARGUMENT).strip()))));
    }

    private int run(CommandSourceStack source, Consumer<Player> action) {
        if (!(source.getSender() instanceof Player player)) {
            source.getSender().sendMessage(messages.get("command.players-only"));
        } else if (sessions.isAuthenticated(player.getConnection().getAddress(), player.getName())) {
            try {
                action.accept(player);
            } catch (RuntimeException e) {
                // Without the command text: it may contain a code or an address.
                logger.error("Error in /account from {}: {}", player.getName(), e.getClass().getName());
                player.sendMessage(messages.get("error.internal"));
            }
        }
        return Command.SINGLE_SUCCESS;
    }

    private void status(Player player) {
        service.find(player.getName()).whenComplete((account, failure) -> {
            if (failure != null || account.isEmpty()) {
                reply(player, failure, messages.get("error.internal"));
                return;
            }
            Account found = account.get();
            Component none = messages.get("account.none");
            reply(player, null, messages.get("account.status",
                    Placeholder.component("email", found.email() == null ? none : Component.text(maskEmail(found.email()))),
                    Placeholder.component("discord", found.discordId() == null ? none : Component.text(found.discordId())),
                    Placeholder.component("two-factor", messages.get("account.factor-"
                            + found.twoFactor().name().toLowerCase(Locale.ROOT)))));
        });
    }

    /** {@code alex@example.com} gives {@code a***@example.com}: enough to recognize it. */
    static String maskEmail(String email) {
        int at = email.indexOf('@');
        return at <= 0 ? "***" : email.charAt(0) + "***" + email.substring(at);
    }

    private void linkEmail(Player player, String address) {
        if (AuthService.normalizeEmail(address) == null) {
            player.sendMessage(messages.get("account.invalid-email"));
            return;
        }
        if (!service.canSend(LinkChannel.EMAIL)) {
            player.sendMessage(messages.get("account.unavailable-email"));
            return;
        }
        prompt.ask(player, "account.password-reason-link", () -> startLink(player, LinkChannel.EMAIL, address));
    }

    private void linkDiscord(Player player, String user) {
        if (discord == null || !service.canSend(LinkChannel.DISCORD)) {
            player.sendMessage(messages.get("account.unavailable-discord"));
            return;
        }
        // Looked up only after the password, so nobody can use the server to search Discord freely.
        prompt.ask(player, "account.password-reason-link", () ->
                discord.findUser(user).whenComplete((id, failure) -> player.getScheduler().run(plugin, task -> {
                    if (failure != null) {
                        logger.warn("Could not look up a Discord user for {}: {}", player.getName(),
                                failure.getMessage());
                        player.sendMessage(messages.get("account.unavailable-discord"));
                    } else if (id.isEmpty()) {
                        player.sendMessage(messages.get("account.discord-not-found"));
                    } else {
                        startLink(player, LinkChannel.DISCORD, id.get());
                    }
                }, null)));
    }

    private void startLink(Player player, LinkChannel channel, String target) {
        service.startLink(player.getName(), channel, target, ip(player)).whenComplete((result, failure) ->
                reply(player, failure, failure != null ? messages.get("error.internal")
                        : linkMessage(result, channel, "account.code-sent-")));
    }

    private void confirm(Player player, String code) {
        service.confirmLink(player.getName(), code).whenComplete((linking, failure) -> {
            if (failure == null && linking.result() == LinkResult.SUCCESS) {
                logger.info("{} linked their {}", player.getName(), describe(linking.channel()));
                // Frees a player who had to link, at once.
                service.find(player.getName()).thenAccept(account -> account.ifPresent(found ->
                        player.getScheduler().run(plugin, task -> links.linked(player, found), null)));
            }
            reply(player, failure, failure != null ? messages.get("error.internal")
                    : linkMessage(linking.result(), linking.channel(), "account.linked-"));
        });
    }

    private void startUnlink(Player player, LinkChannel channel) {
        refuseIfRequired(player, channel, () -> prompt.ask(player, "account.password-reason-unlink", () ->
                service.startUnlink(player.getName(), channel, ip(player)).whenComplete((result, failure) ->
                        reply(player, failure, failure != null ? messages.get("error.internal")
                                : linkMessage(result, channel, "account.unlink-code-sent-")))));
    }

    /** Runs {@code action} unless the server requires the link that would be removed. */
    private void refuseIfRequired(Player player, LinkChannel channel, Runnable action) {
        if (!links.enabled()) {
            action.run();
            return;
        }
        service.find(player.getName()).whenComplete((account, failure) -> player.getScheduler().run(plugin, task -> {
            if (failure != null || account.isEmpty()) {
                reply(player, failure, messages.get("error.internal"));
            } else if (links.blocksUnlink(channel, account.get())) {
                player.sendMessage(messages.get("account.unlink-required"));
            } else {
                action.run();
            }
        }, null));
    }

    private void confirmUnlink(Player player, LinkChannel channel, String code) {
        // Checked again: the other link may have been removed since the code was sent.
        refuseIfRequired(player, channel, () -> confirmUnlink(player, code));
    }

    private void confirmUnlink(Player player, String code) {
        service.confirmUnlink(player.getName(), code).whenComplete((linking, failure) -> {
            if (failure == null && linking.result() == LinkResult.SUCCESS) {
                logger.info("{} unlinked their {}", player.getName(), describe(linking.channel()));
            }
            reply(player, failure, failure != null ? messages.get("error.internal")
                    : linkMessage(linking.result(), linking.channel(), "account.unlinked-"));
        });
    }

    /**
     * The message for a link result.
     *
     * @param successPrefix key prefix for {@code SENT} or {@code SUCCESS}, followed by the channel
     */
    private Component linkMessage(LinkResult result, LinkChannel channel, String successPrefix) {
        String suffix = channel == null ? "email" : channel.name().toLowerCase(Locale.ROOT);
        return messages.get(switch (result) {
            case SENT, SUCCESS -> successPrefix + suffix;
            case ALREADY_SENT -> "account.already-sent";
            case INVALID_TARGET -> channel == LinkChannel.DISCORD ? "account.discord-not-found" : "account.invalid-email";
            case ALREADY_LINKED -> "account.already-linked-" + suffix;
            case NOT_LINKED -> "account.not-linked-" + suffix;
            case TOO_MANY_ACCOUNTS -> "account.too-many-accounts-" + suffix;
            case WRONG_CODE -> "error.wrong-code";
            case NO_CODE -> "account.no-code";
            case THROTTLED -> "error.throttled";
            case FACTOR_IN_USE -> "two-factor.already-on";
            case UNAVAILABLE -> "account.unavailable-" + suffix;
            case NOT_REGISTERED -> "error.internal";
        });
    }

    private static String describe(LinkChannel channel) {
        return channel == LinkChannel.DISCORD ? "Discord account" : "email";
    }

    private static String ip(Player player) {
        InetSocketAddress address = player.getAddress();
        return address == null ? "unknown" : address.getAddress().getHostAddress();
    }

    private void reply(Player player, Throwable failure, Component message) {
        if (failure != null) {
            logger.error("Account command of {} failed", player.getName(), failure);
        }
        player.getScheduler().run(plugin, task -> player.sendMessage(message), null);
    }
}
