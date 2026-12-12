package fr.xephi.authme.api.v3;

import dev.belterr.bauth.paper.compat.AuthMeBackend;
import fr.xephi.authme.AuthMe;

/** Lets the bridge plugin set up {@link AuthMeApi}, whose constructor is not public. Not part of AuthMe's API. */
public final class AuthMeApiAccess {

    private AuthMeApiAccess() {
    }

    public static void install(AuthMe plugin, AuthMeBackend backend) {
        AuthMeApi.install(new AuthMeApi(plugin, backend));
    }

    public static void uninstall() {
        AuthMeApi.install(null);
    }
}
