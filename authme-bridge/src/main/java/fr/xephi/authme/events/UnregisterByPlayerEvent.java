package fr.xephi.authme.events;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;

/** Never fired by the bridge: bAuth players cannot delete their own account. */
public class UnregisterByPlayerEvent extends AbstractUnregisterEvent {

    public UnregisterByPlayerEvent(Player player, boolean isAsync) {
        super(player, isAsync);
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
