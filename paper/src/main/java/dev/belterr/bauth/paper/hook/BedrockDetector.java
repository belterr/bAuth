package dev.belterr.bauth.paper.hook;

import java.util.UUID;
import org.bukkit.Server;

/** Tells whether a connection belongs to a Bedrock player confirmed by Floodgate. */
@FunctionalInterface
public interface BedrockDetector {

    boolean isBedrock(UUID uniqueId);

    /** Uses Floodgate if installed; otherwise nobody is on Bedrock. */
    static BedrockDetector detect(Server server) {
        if (server.getPluginManager().getPlugin("floodgate") == null) {
            return uniqueId -> false;
        }
        // The class that touches the Floodgate API is only loaded if the plugin exists.
        return FloodgateHook.create();
    }
}
