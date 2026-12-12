package dev.belterr.bauth.paper.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.belterr.bauth.core.account.PremiumMode;
import dev.belterr.bauth.core.auth.AuthService;
import dev.belterr.bauth.core.auth.AuthSessions;
import dev.belterr.bauth.core.auth.PremiumResult;
import dev.belterr.bauth.paper.config.Messages;
import dev.belterr.bauth.paper.network.NetworkMode;
import dev.belterr.bauth.paper.hook.BedrockDetector;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

/**
 * {@code /premium} and {@code /offline}. Each asks for {@code confirm} first. Turning premium on
 * only marks the account as waiting: it becomes premium when the next join is verified by Mojang
 * and the player logs in with the password on that join.
 */
public final class PremiumCommands {

    private final Plugin plugin;
    private final AuthService service;
    private final AuthSessions sessions;
    private final BedrockDetector bedrock;
    private final Messages messages;
    private final Logger logger;
    /** {@code null} outside network mode. */
    private final NetworkMode network;

    public PremiumCommands(Plugin plugin, AuthService service, AuthSessions sessions, BedrockDetector bedrock,
            Messages messages, NetworkMode network, Logger logger) {
        this.plugin = plugin;
        this.network = network;
        this.service = service;
        this.sessions = sessions;
        this.bedrock = bedrock;
        this.messages = messages;
        this.logger = logger;
    }

    public LiteralCommandNode<CommandSourceStack> premium() {
        return Commands.literal("premium")
                .executes(context -> {
                    withPlayer(context.getSource(), player -> premiumInfo(player));
                    return Command.SINGLE_SUCCESS;
                })
                .then(Commands.literal("confirm").executes(context -> {
                    withPlayer(context.getSource(), player -> premiumConfirm(player));
                    return Command.SINGLE_SUCCESS;
                }))
                .build();
    }

    public LiteralCommandNode<CommandSourceStack> offline() {
        return Commands.literal("offline")
                .executes(context -> {
                    withPlayer(context.getSource(), player -> offlineInfo(player));
                    return Command.SINGLE_SUCCESS;
                })
                .then(Commands.literal("confirm").executes(context -> {
                    withPlayer(context.getSource(), player -> offlineConfirm(player));
                    return Command.SINGLE_SUCCESS;
                }))
                .build();
    }

    private void withPlayer(CommandSourceStack source, java.util.function.Consumer<Player> action) {
        if (!(source.getSender() instanceof Player player)) {
            source.getSender().sendMessage(messages.get("command.players-only"));
            return;
        }
        if (!sessions.isAuthenticated(player.getConnection().getAddress(), player.getName())) {
            return; // Classic mode already blocks commands before logging in.
        }
        if (bedrock.isBedrock(player.getUniqueId())) {
            player.sendMessage(messages.get("premium.bedrock"));
            return;
        }
        action.accept(player);
    }

    private void premiumInfo(Player player) {
        service.find(player.getName()).whenComplete((account, failure) -> {
            if (failure != null || account.isEmpty()) {
                reply(player, failure, messages.get("error.internal"));
                return;
            }
            reply(player, null, switch (account.get().premiumMode()) {
                case PREMIUM -> messages.get("premium.already");
                case PENDING -> messages.get("premium.pending");
                case OFFLINE -> messages.get("premium.confirm", Placeholder.unparsed("name", player.getName()));
            });
        });
    }

    private void premiumConfirm(Player player) {
        service.requestPremium(player.getName()).whenComplete((result, failure) -> {
            if (failure != null || result == PremiumResult.NOT_REGISTERED) {
                reply(player, failure, messages.get("error.internal"));
            } else if (result == PremiumResult.SUCCESS) {
                logger.info("{} asked to turn premium login on; their next join will be verified with Mojang",
                        player.getName());
                player.getScheduler().run(plugin, task -> {
                    if (network != null) {
                        // Otherwise the proxy, which still has them as logged in, sends them to
                        // another server instead of letting them rejoin to be verified.
                        network.loggedOut(player);
                    }
                    player.kick(messages.get("kick.premium-pending"));
                }, null);
            } else if (result == PremiumResult.NO_PASSWORD) {
                reply(player, null, messages.get("premium.no-password"));
            } else {
                premiumInfo(player);
            }
        });
    }

    private void offlineInfo(Player player) {
        service.find(player.getName()).whenComplete((account, failure) -> {
            if (failure != null || account.isEmpty()) {
                reply(player, failure, messages.get("error.internal"));
            } else if (account.get().premiumMode() == PremiumMode.OFFLINE) {
                reply(player, null, messages.get("premium.offline-not-premium"));
            } else {
                reply(player, null, messages.get("premium.offline-confirm"));
            }
        });
    }

    private void offlineConfirm(Player player) {
        service.setOffline(player.getName()).whenComplete((result, failure) -> {
            if (failure != null) {
                reply(player, failure, messages.get("error.internal"));
                return;
            }
            switch (result) {
                case SUCCESS -> {
                    logger.info("{} turned premium login off", player.getName());
                    reply(player, null, messages.get("premium.offline-done"));
                }
                case NO_PASSWORD -> reply(player, null, messages.get("premium.offline-no-password"));
                default -> reply(player, null, messages.get("premium.offline-not-premium"));
            }
        });
    }

    /** Sends the message on the player's own thread; logs the failure if there was one. */
    private void reply(Player player, Throwable failure, Component message) {
        if (failure != null) {
            logger.error("Premium command of {} failed", player.getName(), failure);
        }
        player.getScheduler().run(plugin, task -> player.sendMessage(message), null);
    }
}
