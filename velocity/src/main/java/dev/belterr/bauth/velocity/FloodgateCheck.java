package dev.belterr.bauth.velocity;

import org.geysermc.floodgate.api.FloodgateApi;

/** Access to the Floodgate API on the proxy. Must only be loaded when Floodgate is installed. */
final class FloodgateCheck {

    private FloodgateCheck() {
    }

    static BedrockCheck create() {
        FloodgateApi api = FloodgateApi.getInstance();
        return api::isFloodgatePlayer;
    }
}
