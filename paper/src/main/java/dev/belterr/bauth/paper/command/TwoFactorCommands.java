package dev.belterr.bauth.paper.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.belterr.bauth.core.account.TwoFactor;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.core.auth.LinkChannel;
import dev.belterr.bauth.core.auth.LinkResult;
import dev.belterr.bauth.core.auth.TwoFactorResult;
import dev.belterr.bauth.core.security.Totp;
import dev.belterr.bauth.paper.config.Messages;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import java.util.Locale;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * {@code /2fa}: shows whether the account has a second factor; {@code /2fa totp} starts adding an
 * authenticator app, {@code /2fa confirm <code>} finishes it; {@code /2fa email} and
 * {@code /2fa discord} use a linked email or Discord account instead; {@code /2fa off <code>}
 * removes it ({@code /2fa off} first sends the code when it goes by email or Discord). Adding one
 * asks for the password again.
 *
 * <p>The lines with codes never reach the server log ({@link CommandNames#HIDDEN_FROM_LOG}).
 */
public final class TwoFactorCommands {

    private static final String CODE = "code";

    private final Plugin plugin;
    private final AuthService service;
    private final AuthSessions sessions;
    private final PasswordPrompt prompt;
    private final Messages messages;
    private final String issuer;
    private final Logger logger;

    public TwoFactorCommands(Plugin plugin, AuthService service, AuthSessions sessions, PasswordPrompt prompt,
            Messages messages, String issuer, Logger logger) {
        this.plugin = plugin;
        this.service = service;
        this.sessions = sessions;
        this.prompt = prompt;
        this.messages = messages;
        this.issuer = issuer;
        this.logger = logger;
    }

    public LiteralCommandNode<CommandSourceStack> create() {
        return Commands.literal("2fa")
                .executes(context -> run(context.getSource(), this::status))
                .then(Commands.literal("totp").executes(context -> run(context.getSource(),
                        player -> prompt.ask(player, "two-factor.password-reason", () -> startTotp(player)))))
                .then(Commands.literal("email").executes(context -> run(context.getSource(),
                        player -> useLink(player, LinkChannel.EMAIL))))
                .then(Commands.literal("discord").executes(context -> run(context.getSource(),
                        player -> useLink(player, LinkChannel.DISCORD))))
                .then(Commands.literal("confirm")
                        .executes(context -> run(context.getSource(),
                                player -> player.sendMessage(messages.get("two-factor.confirm-usage"))))
                        .then(Commands.argument(CODE, StringArgumentType.greedyString())
                                .executes(context -> run(context.getSource(),
                                        player -> confirm(player, StringArgumentType.getString(context, CODE))))))
                .then(Commands.literal("off")
                        .executes(context -> run(context.getSource(), this::sendDisableCode))
                        .then(Commands.argument(CODE, StringArgumentType.greedyString())
                                .executes(context -> run(context.getSource(),
                                        player -> off(player, StringArgumentType.getString(context, CODE))))))
                .build();
    }

    private int run(CommandSourceStack source, Consumer<Player> action) {
        if (!(source.getSender() instanceof Player player)) {
            source.getSender().sendMessage(messages.get("command.players-only"));
        } else if (sessions.isAuthenticated(player.getConnection().getAddress(), player.getName())) {
            action.accept(player);
        }
        return Command.SINGLE_SUCCESS;
    }

    private void status(Player player) {
        service.find(player.getName()).whenComplete((account, failure) -> {
            if (failure != null || account.isEmpty()) {
                reply(player, failure, messages.get("error.internal"));
            } else {
                reply(player, null, messages.get(account.get().twoFactor() == TwoFactor.NONE
                        ? "two-factor.status-off" : "two-factor.status-on"));
            }
        });
    }

    private void startTotp(Player player) {
        service.startTotp(player.getName()).whenComplete((start, failure) -> {
            if (failure != null) {
                reply(player, failure, messages.get("error.internal"));
                return;
            }
            switch (start.result()) {
                case SUCCESS -> {
                    String uri = Totp.uri(issuer, player.getName(), start.secret());
                    Component hover = messages.get("two-factor.click-to-copy");
                    reply(player, null, messages.get("two-factor.totp-setup",
                            Placeholder.component("secret", Component.text(start.secret())
                                    .clickEvent(ClickEvent.copyToClipboard(start.secret()))
                                    .hoverEvent(HoverEvent.showText(hover))),
                            Placeholder.component("link", messages.get("two-factor.link")
                                    .clickEvent(ClickEvent.copyToClipboard(uri))
                                    .hoverEvent(HoverEvent.showText(hover)))));
                }
                case ALREADY_ON -> reply(player, null, messages.get("two-factor.already-on"));
                case UNAVAILABLE -> reply(player, null, messages.get("two-factor.unavailable"));
                default -> reply(player, null, messages.get("error.internal"));
            }
        });
    }

    private void useLink(Player player, LinkChannel channel) {
        String suffix = channel.name().toLowerCase(Locale.ROOT);
        prompt.ask(player, "two-factor.password-reason", () ->
                service.useForTwoFactor(player.getName(), channel).whenComplete((result, failure) -> {
                    if (failure == null && result == LinkResult.SUCCESS) {
                        logger.info("{} turned on a second factor ({})", player.getName(), suffix);
                    }
                    reply(player, failure, failure != null ? messages.get("error.internal") : messages.get(switch (result) {
                        case SUCCESS -> "two-factor.enabled-" + suffix;
                        case NOT_LINKED -> "two-factor.link-first-" + suffix;
                        case FACTOR_IN_USE -> "two-factor.already-on";
                        case UNAVAILABLE -> "account.unavailable-" + suffix;
                        default -> "error.internal";
                    }));
                }));
    }

    /** {@code /2fa off} without a code: sends one if the factor is email or Discord. */
    private void sendDisableCode(Player player) {
        service.sendDisableCode(player.getName()).whenComplete((delivery, failure) -> {
            if (failure != null) {
                reply(player, failure, messages.get("error.internal"));
                return;
            }
            String key = switch (delivery.result()) {
                case SENT, ALREADY_SENT -> "two-factor.off-code-sent-"
                        + delivery.channel().name().toLowerCase(Locale.ROOT);
                case SUCCESS -> "two-factor.off-usage"; // Authenticator app: the code is in the app.
                case NOT_LINKED -> "two-factor.status-off";
                case THROTTLED -> "error.throttled";
                case UNAVAILABLE -> "account.unavailable-" + delivery.channel().name().toLowerCase(Locale.ROOT);
                default -> "error.internal";
            };
            reply(player, null, messages.get(key));
        });
    }

    private void confirm(Player player, String code) {
        service.confirmTotp(player.getName(), code).whenComplete((result, failure) -> {
            if (failure == null && result == TwoFactorResult.SUCCESS) {
                logger.info("{} turned on a second factor (authenticator app)", player.getName());
            }
            reply(player, failure, failure != null ? messages.get("error.internal") : messages.get(switch (result) {
                case SUCCESS -> "two-factor.enabled";
                case NO_SETUP -> "two-factor.no-setup";
                case WRONG_CODE -> "error.wrong-code";
                case THROTTLED -> "error.throttled";
                case ALREADY_ON -> "two-factor.already-on";
                default -> "error.internal";
            }));
        });
    }

    private void off(Player player, String code) {
        service.disableTwoFactor(player.getName(), code).whenComplete((result, failure) -> {
            if (failure == null && result == TwoFactorResult.SUCCESS) {
                logger.info("{} turned their second factor off", player.getName());
            }
            reply(player, failure, failure != null ? messages.get("error.internal") : messages.get(switch (result) {
                case SUCCESS -> "two-factor.disabled";
                case NOT_ON -> "two-factor.status-off";
                case WRONG_CODE -> "error.wrong-code";
                case THROTTLED -> "error.throttled";
                case UNAVAILABLE -> "two-factor.unavailable";
                default -> "error.internal";
            }));
        });
    }

    /** Sends the message on the player's own thread; logs the failure if there was one. */
    private void reply(Player player, Throwable failure, Component message) {
        if (failure != null) {
            logger.error("Second factor command of {} failed", player.getName(), failure);
        }
        player.getScheduler().run(plugin, task -> player.sendMessage(message), null);
    }
}
