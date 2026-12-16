package dev.belterr.bauth.paper.premium.v26_4;

import dev.belterr.bauth.core.premium.LoginEncryption;
import io.papermc.paper.configuration.GlobalConfiguration;
import java.security.SecureRandom;

/** Minecraft 26.4. Loaded by name, only on servers that have its classes. */
public final class Version implements LoginEncryption.Version {

    private final SecureRandom random = new SecureRandom();

    @Override
    public LoginEncryption start() {
        return new KeyExchangeLogin(random);
    }

    @Override
    public boolean behindBungeeCord() {
        return GlobalConfiguration.get().proxies.bungeeCord.enabled;
    }
}
