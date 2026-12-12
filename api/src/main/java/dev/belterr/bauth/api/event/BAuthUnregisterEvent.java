package dev.belterr.bauth.api.event;

import java.util.UUID;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

/**
 * An account was deleted ({@code /bauth unregister}), whether or not its player is online. The
 * player may already have been disconnected.
 *
 * <p>Asynchronous: fired off the server threads, so listeners must not touch the world. Fired only on
 * the server where the account was deleted, even if others share the database.
 */
public final class BAuthUnregisterEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final String name;
    private final UUID uniqueId;

    public BAuthUnregisterEvent(@NotNull String name, @NotNull UUID uniqueId) {
        super(true);
        this.name = name;
        this.uniqueId = uniqueId;
    }

    /** The name with the capitalization it was registered with. */
    public @NotNull String getName() {
        return name;
    }

    public @NotNull UUID getUniqueId() {
        return uniqueId;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
