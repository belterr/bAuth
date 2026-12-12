package dev.belterr.bauth.paper.premium;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Asks Mojang's session server whether a client really joined with a given server ID: the check
 * an online-mode server does, for one connection.
 *
 * <p>The address can be changed with the system property {@code bauth.session-server}.
 */
public final class MojangSessions {

    /** Profile returned by Mojang: the real UUID, the name with its capitalization, and the skin. */
    public record VerifiedProfile(UUID id, String name, List<Property> properties) {
        public VerifiedProfile {
            properties = List.copyOf(properties);
        }
    }

    /** A profile property, such as {@code textures}. */
    public record Property(String name, String value, String signature) {
    }

    /** Mojang could not be reached or answered with an error. */
    public static final class UnavailableException extends IOException {
        private static final long serialVersionUID = 1L;

        UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final String DEFAULT_BASE = "https://sessionserver.mojang.com";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String base;

    public MojangSessions() {
        this(System.getProperty("bauth.session-server", DEFAULT_BASE));
    }

    MojangSessions(String base) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    /** Whether the base address is not Mojang's, so it can be logged at startup. */
    public boolean isOverridden() {
        return !base.equals(DEFAULT_BASE);
    }

    public String base() {
        return base;
    }

    /**
     * Completes with the profile if Mojang confirms the join, empty if it does not, and
     * exceptionally with {@link UnavailableException} if Mojang could not answer.
     */
    public CompletableFuture<Optional<VerifiedProfile>> hasJoined(String name, String serverId) {
        URI uri = URI.create(base + "/session/minecraft/hasJoined?username="
                + URLEncoder.encode(name, StandardCharsets.UTF_8)
                + "&serverId=" + URLEncoder.encode(serverId, StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build();
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .handle((response, failure) -> {
                    if (failure != null) {
                        throw new CompletionException(new UnavailableException("Mojang did not answer", failure));
                    }
                    if (response.statusCode() == 204 || response.statusCode() == 403
                            || (response.statusCode() == 200 && response.body().isBlank())) {
                        return Optional.empty();
                    }
                    if (response.statusCode() != 200) {
                        throw new CompletionException(new UnavailableException(
                                "Mojang answered with status " + response.statusCode(), null));
                    }
                    try {
                        return Optional.of(parse(response.body()));
                    } catch (RuntimeException e) {
                        throw new CompletionException(new UnavailableException("Mojang sent an unreadable answer", e));
                    }
                });
    }

    static VerifiedProfile parse(String body) {
        JsonObject json = JsonParser.parseString(body).getAsJsonObject();
        UUID id = undashed(json.get("id").getAsString());
        String name = json.get("name").getAsString();
        List<Property> properties = new ArrayList<>();
        JsonElement list = json.get("properties");
        if (list instanceof JsonArray array) {
            for (JsonElement element : array) {
                JsonObject property = element.getAsJsonObject();
                JsonElement signature = property.get("signature");
                properties.add(new Property(
                        property.get("name").getAsString(),
                        property.get("value").getAsString(),
                        signature == null || signature.isJsonNull() ? null : signature.getAsString()));
            }
        }
        return new VerifiedProfile(id, name, properties);
    }

    static UUID undashed(String text) {
        if (text.length() != 32) {
            return UUID.fromString(text);
        }
        return UUID.fromString(text.substring(0, 8) + "-" + text.substring(8, 12) + "-" + text.substring(12, 16)
                + "-" + text.substring(16, 20) + "-" + text.substring(20));
    }
}
