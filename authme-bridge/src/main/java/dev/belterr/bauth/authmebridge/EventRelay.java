package dev.belterr.bauth.authmebridge;

import dev.belterr.bauth.api.event.BAuthLoginEvent;
import dev.belterr.bauth.api.event.BAuthRegisterEvent;
import dev.belterr.bauth.api.event.BAuthUnregisterEvent;
import fr.xephi.authme.events.LoginEvent;
import fr.xephi.authme.events.RegisterEvent;
import fr.xephi.authme.events.UnregisterByAdminEvent;
import org.bukkit.Server;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/** Repeats bAuth's events as AuthMe's, on the same thread. */
public final class EventRelay implements Listener {

    private final Server server;

    public EventRelay(Server server) {
        this.server = server;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onLogin(BAuthLoginEvent event) {
        new LoginEvent(event.getPlayer()).callEvent();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRegister(BAuthRegisterEvent event) {
        new RegisterEvent(event.getPlayer()).callEvent();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onUnregister(BAuthUnregisterEvent event) {
        new UnregisterByAdminEvent(server.getPlayerExact(event.getName()), event.getName(), true, null).callEvent();
    }
}
