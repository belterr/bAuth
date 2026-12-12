package fr.xephi.authme.events;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;

/** Never fired by the bridge. */
public class FirstSpawnTeleportEvent extends AbstractTeleportEvent {

    public FirstSpawnTeleportEvent(Player player, Location to) {
        super(false, player, to);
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
