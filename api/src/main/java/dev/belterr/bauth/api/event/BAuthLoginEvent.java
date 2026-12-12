package dev.belterr.bauth.api.event;

import dev.belterr.bauth.api.LoginMethod;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;
import org.jetbrains.annotations.NotNull;

/**
 * A player logged in on this server: exactly once per login, after the second factor if it was
 * asked, and never for a wrong password or a player who was disconnected before finishing.
 *
 * <p>It is fired on the player's thread, once the player is in the world: right after joining when
 * they logged in before entering it (dialog mode, sessions, premium, Bedrock, network), or when
 * they finish logging in inside it (classic mode). A registration fires
 * {@link BAuthRegisterEvent} first, then this event with {@link LoginMethod#REGISTRATION}. In
 * network mode it is fired on every server the player moves to, with {@link LoginMethod#NETWORK}.
 *
 * <p>A player who must still link an email or Discord account is logged in, but restricted until
 * they do.
 */
public final class BAuthLoginEvent extends PlayerEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    private final LoginMethod method;

    public BAuthLoginEvent(@NotNull Player player, @NotNull LoginMethod method) {
        super(player);
        this.method = method;
    }

    public @NotNull LoginMethod getMethod() {
        return method;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
