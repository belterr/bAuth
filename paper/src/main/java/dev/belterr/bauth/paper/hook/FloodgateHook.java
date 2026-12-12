package dev.belterr.bauth.paper.hook;

import org.geysermc.floodgate.api.FloodgateApi;

/** Access to the Floodgate API. Must only be loaded when Floodgate is installed. */
final class FloodgateHook {

    private FloodgateHook() {
    }

    static BedrockDetector create() {
        FloodgateApi api = FloodgateApi.getInstance();
        return api::isFloodgatePlayer;
    }
}
