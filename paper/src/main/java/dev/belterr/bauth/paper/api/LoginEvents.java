package dev.belterr.bauth.paper.api;

import dev.belterr.bauth.api.LoginMethod;
import dev.belterr.bauth.api.event.BAuthLoginEvent;
import dev.belterr.bauth.api.event.BAuthRegisterEvent;
import dev.belterr.bauth.paper.premium.AutoLogin;
import org.bukkit.entity.Player;

/** Fires the public API's login events. Call only from the player's own thread. */
public final class LoginEvents {

    private LoginEvents() {
    }

    /**
     * How a login without a password happened, or how a password login happened when
     * {@code automatic} is {@code null}.
     */
    public static LoginMethod method(AutoLogin.Outcome automatic, boolean register, boolean recovered) {
        if (register) {
            return LoginMethod.REGISTRATION;
        }
        if (automatic == null) {
            return recovered ? LoginMethod.RECOVERY : LoginMethod.PASSWORD;
        }
        return switch (automatic) {
            case PREMIUM, PREMIUM_REGISTERED -> LoginMethod.PREMIUM;
            case BEDROCK, BEDROCK_REGISTERED -> LoginMethod.BEDROCK;
            case NETWORK -> LoginMethod.NETWORK;
            case NONE, TOO_MANY_ACCOUNTS -> throw new IllegalArgumentException("not a login: " + automatic);
        };
    }

    /** Whether this login created the account. */
    public static boolean createdAccount(AutoLogin.Outcome automatic, boolean register) {
        return register || automatic == AutoLogin.Outcome.BEDROCK_REGISTERED
                || automatic == AutoLogin.Outcome.PREMIUM_REGISTERED;
    }

    /** Fires {@link BAuthRegisterEvent} first if the login created the account. */
    public static void fire(Player player, LoginMethod method, boolean createdAccount) {
        if (createdAccount) {
            new BAuthRegisterEvent(player).callEvent();
        }
        new BAuthLoginEvent(player, method).callEvent();
    }
}
