package fr.xephi.authme.events;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;

/** Never fired by the bridge. */
public class SpawnTeleportEvent extends AbstractTeleportEvent {

    public SpawnTeleportEvent(Player player, Location to, boolean isAuthenticated) {
        super(false, player, to);
        this.isAuthenticated = isAuthenticated;
    }

    private final boolean isAuthenticated;

    public boolean isAuthenticated() {
        return isAuthenticated;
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
