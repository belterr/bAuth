package fr.xephi.authme.events;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;

/** Fired when a player logs in (from bAuth's login event). */
public class LoginEvent extends CustomEvent {

    private final Player player;

    public LoginEvent(Player player) {
        super(false);
        this.player = player;
    }

    public Player getPlayer() {
        return player;
    }

    /** Always {@code true}. */
    public boolean isLogin() {
        return true;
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
