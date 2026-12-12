package fr.xephi.authme.events;

import org.bukkit.entity.Player;

/** Base of the unregister events. */
public abstract class AbstractUnregisterEvent extends CustomEvent {

    private final Player player;

    public AbstractUnregisterEvent(Player player, boolean isAsync) {
        super(isAsync);
        this.player = player;
    }

    /** The player, or {@code null} if they were not online. */
    public Player getPlayer() {
        return player;
    }
}
