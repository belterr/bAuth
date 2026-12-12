package fr.xephi.authme.events;

import org.bukkit.event.Event;

/** Base of the AuthMe events. */
public abstract class CustomEvent extends Event {

    public CustomEvent() {
        super(false);
    }

    public CustomEvent(boolean isAsync) {
        super(isAsync);
    }
}
