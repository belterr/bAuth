package dev.belterr.bauth.velocity;

import com.velocitypowered.api.proxy.ProxyServer;
import java.util.UUID;

/** Whether an online player is a Bedrock player confirmed by Floodgate on this proxy. */
@FunctionalInterface
interface BedrockCheck {

    boolean isBedrock(UUID uniqueId);

    /** Uses Floodgate if installed on the proxy; otherwise nobody is on Bedrock. */
    static BedrockCheck detect(ProxyServer proxy) {
        if (proxy.getPluginManager().getPlugin("floodgate").isEmpty()) {
            return uniqueId -> false;
        }
        // The class that touches the Floodgate API is only loaded if the plugin exists.
        return FloodgateCheck.create();
    }
}
