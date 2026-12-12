package dev.belterr.bauth.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;
import org.jetbrains.annotations.NotNull;

/**
 * A player created an account on this server, with a password or, for a Bedrock player confirmed
 * by Floodgate, without one. Fired on the player's thread once they are in the world, right before
 * the {@link BAuthLoginEvent} of that same login.
 */
public final class BAuthRegisterEvent extends PlayerEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    public BAuthRegisterEvent(@NotNull Player player) {
        super(player);
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
