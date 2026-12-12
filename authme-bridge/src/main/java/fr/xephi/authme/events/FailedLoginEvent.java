package fr.xephi.authme.events;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;

/** Never fired by the bridge. */
public class FailedLoginEvent extends CustomEvent {

    private final Player player;

    public FailedLoginEvent(Player player, boolean isAsync) {
        super(isAsync);
        this.player = player;
    }

    public Player getPlayer() {
        return player;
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
