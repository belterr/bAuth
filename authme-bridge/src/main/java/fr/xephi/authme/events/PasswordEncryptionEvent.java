package fr.xephi.authme.events;

import fr.xephi.authme.security.crypts.EncryptionMethod;
import org.bukkit.event.HandlerList;

/** Never fired by the bridge: bAuth always hashes with Argon2id. */
public class PasswordEncryptionEvent extends CustomEvent {

    private EncryptionMethod method;

    public PasswordEncryptionEvent(EncryptionMethod method) {
        super(false);
        this.method = method;
    }

    public EncryptionMethod getMethod() {
        return method;
    }

    public void setMethod(EncryptionMethod method) {
        this.method = method;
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
