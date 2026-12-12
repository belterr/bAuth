package fr.xephi.authme.events;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;

/**
 * Fired when an account is deleted (from bAuth's unregister event), asynchronously, whether or
 * not its player is online.
 */
public class UnregisterByAdminEvent extends AbstractUnregisterEvent {

    private final String playerName;
    private final CommandSender initiator;

    public UnregisterByAdminEvent(Player player, String playerName, boolean isAsync, CommandSender initiator) {
        super(player, isAsync);
        this.playerName = playerName;
        this.initiator = initiator;
    }

    public String getPlayerName() {
        return playerName;
    }

    /** Always {@code null}: bAuth does not say who deleted the account. */
    public CommandSender getInitiator() {
        return initiator;
    }

    private static final HandlerList HANDLERS = new HandlerList();

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }
}
