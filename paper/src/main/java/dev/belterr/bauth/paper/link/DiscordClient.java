package dev.belterr.bauth.paper.link;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * The few calls to Discord's REST API that bAuth needs, with a bot token: open a direct message
 * with a user, send it, and find a member of a guild by username. No gateway connection.
 *
 * <p>The address can be changed with the system property {@code bauth.discord-api}.
 */
public final class DiscordClient {

    private static final String DEFAULT_BASE = "https://discord.com";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    /** @param guildId the server where players are looked up by username; empty for IDs only */
    public record Settings(String token, String guildId) {
    }

    private final Settings settings;
    private final String base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    public DiscordClient(Settings settings) {
        if (settings.token().isBlank()) {
            throw new IllegalArgumentException("discord.token is empty");
        }
        this.settings = settings;
        String override = System.getProperty("bauth.discord-api");
        this.base = (override == null || override.isBlank() ? DEFAULT_BASE : override.replaceAll("/+$", "")) + "/api/v10";
    }

    public boolean isOverridden() {
        return !base.startsWith(DEFAULT_BASE);
    }

    public String base() {
        return base;
    }

    /** Sends a direct message from the bot. Fails if the user cannot receive it. */
    public CompletableFuture<Void> sendDirectMessage(String userId, String content) {
        JsonObject open = new JsonObject();
        open.addProperty("recipient_id", userId);
        return call("POST", "/users/@me/channels", open).thenCompose(channel -> {
            String id = channel.getAsJsonObject().get("id").getAsString();
            JsonObject message = new JsonObject();
            message.addProperty("content", content);
            return call("POST", "/channels/" + URLEncoder.encode(id, StandardCharsets.UTF_8) + "/messages", message);
        }).thenApply(ignored -> null);
    }

    /**
     * The user ID of a member of the configured guild with exactly this username (any case). A
     * text that is already an ID is returned as is.
     */
    public CompletableFuture<Optional<String>> findUser(String text) {
        String query = text.strip();
        if (query.matches("[0-9]{15,21}")) {
            return CompletableFuture.completedFuture(Optional.of(query));
        }
        if (settings.guildId().isBlank() || query.isEmpty()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        String path = "/guilds/" + URLEncoder.encode(settings.guildId(), StandardCharsets.UTF_8)
                + "/members/search?limit=10&query=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
        return call("GET", path, null).thenApply(members -> {
            for (JsonElement member : members.getAsJsonArray()) {
                JsonObject user = member.getAsJsonObject().getAsJsonObject("user");
                if (user != null && query.toLowerCase(Locale.ROOT).equals(
                        user.get("username").getAsString().toLowerCase(Locale.ROOT))) {
                    return Optional.of(user.get("id").getAsString());
                }
            }
            return Optional.empty();
        });
    }

    private CompletableFuture<JsonElement> call(String method, String path, JsonObject body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(TIMEOUT)
                .header("Authorization", "Bot " + settings.token())
                .header("User-Agent", "DiscordBot (bAuth, 1.0)");
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
        }
        return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
            if (response.statusCode() / 100 != 2) {
                // The token never goes into the message.
                throw new IllegalStateException("Discord answered " + response.statusCode() + " to " + method + " "
                        + path.replaceAll("[?].*", "") + ": " + abbreviate(response.body()));
            }
            String text = response.body();
            return text == null || text.isBlank() ? JsonParser.parseString("{}") : JsonParser.parseString(text);
        });
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > 200 ? text.substring(0, 200) : text;
    }
}
