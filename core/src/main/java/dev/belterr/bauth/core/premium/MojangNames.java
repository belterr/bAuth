package dev.belterr.bauth.core.premium;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Asks Mojang whether a name belongs to a premium Minecraft account, and with which
 * capitalization. Used to keep offline players off premium names that have no account yet.
 *
 * <p>Answers are kept for {@link #CACHE_TIME}, so a name is asked about at most once in that time,
 * and only one request per name is in flight at once. The cache is bounded, because the names come
 * from whoever connects. Failures are not kept.
 *
 * <p>The address can be changed with the system property {@code bauth.profile-server}.
 */
public final class MojangNames {

    /** What Mojang allows in a name. Anything else is never asked about: it cannot be premium. */
    public static final Pattern MOJANG_NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");

    static final Duration CACHE_TIME = Duration.ofMinutes(10);
    static final int MAX_CACHED = 10_000;

    private static final String DEFAULT_BASE = "https://api.mojang.com";
    private static final Pattern NAME_FIELD = Pattern.compile("\"name\"\\s*:\\s*\"([A-Za-z0-9_]{1,16})\"");

    /** Mojang could not be reached, or answered something other than "found" or "not found". */
    public static final class UnavailableException extends IOException {
        private static final long serialVersionUID = 1L;

        public UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** An HTTP answer: status and body. */
    public record Answer(int status, String body) {
    }

    /** Fetches the profile of a name; fails with any exception if nothing came back. */
    @FunctionalInterface
    public interface Fetcher {
        CompletableFuture<Answer> fetch(String name);
    }

    private record Cached(Optional<String> name, long atMillis) {
    }

    private final Fetcher fetcher;
    private final Clock clock;
    private final String base;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Optional<String>>> inFlight = new ConcurrentHashMap<>();

    MojangNames(Fetcher fetcher, Clock clock, String base) {
        this.fetcher = fetcher;
        this.clock = clock;
        this.base = base;
    }

    /** Asks Mojang over HTTP, at {@code bauth.profile-server} if set. */
    public static MojangNames create() {
        String configured = System.getProperty("bauth.profile-server", DEFAULT_BASE);
        String base = configured.endsWith("/") ? configured.substring(0, configured.length() - 1) : configured;
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        Fetcher fetcher = name -> http.sendAsync(
                HttpRequest.newBuilder(URI.create(base + "/users/profiles/minecraft/" + name))
                        .timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> new Answer(response.statusCode(), response.body()));
        return new MojangNames(fetcher, Clock.systemUTC(), base);
    }

    /** Whether the address is not Mojang's, so it can be logged at startup. */
    public boolean isOverridden() {
        return !base.equals(DEFAULT_BASE);
    }

    public String base() {
        return base;
    }

    /**
     * Completes with the name as Mojang writes it if a premium account has it (in any
     * capitalization), empty if none does, and exceptionally with {@link UnavailableException} if
     * Mojang could not say.
     */
    public CompletableFuture<Optional<String>> lookup(String name) {
        if (!MOJANG_NAME.matcher(name).matches()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        String key = name.toLowerCase(Locale.ROOT);
        long now = clock.millis();
        Cached cached = cache.get(key);
        if (cached != null && now - cached.atMillis() < CACHE_TIME.toMillis()) {
            return CompletableFuture.completedFuture(cached.name());
        }
        CompletableFuture<Optional<String>> created = new CompletableFuture<>();
        CompletableFuture<Optional<String>> running = inFlight.putIfAbsent(key, created);
        if (running != null) {
            return running;
        }
        CompletableFuture<Answer> request;
        try {
            request = fetcher.fetch(key);
        } catch (RuntimeException e) {
            request = CompletableFuture.failedFuture(e);
        }
        request.handle((answer, failure) -> {
            if (failure != null) {
                throw new CompletionException(new UnavailableException("Mojang did not answer", failure));
            }
            return parse(answer);
        }).whenComplete((result, failure) -> {
            if (failure == null) {
                remember(key, result);
            }
            inFlight.remove(key, created);
            if (failure != null) {
                created.completeExceptionally(failure instanceof CompletionException ? failure.getCause() : failure);
            } else {
                created.complete(result);
            }
        });
        return created;
    }

    /** Only an explicit "found" or "not found" counts; anything else means Mojang could not say. */
    static Optional<String> parse(Answer answer) {
        if (answer.status() == 204 || (answer.status() == 404 && answer.body() != null
                && answer.body().contains("Couldn't find any profile"))) {
            return Optional.empty();
        }
        if (answer.status() == 200 && answer.body() != null) {
            Matcher matcher = NAME_FIELD.matcher(answer.body());
            if (matcher.find()) {
                return Optional.of(matcher.group(1));
            }
            throw new CompletionException(new UnavailableException("Mojang sent an unreadable answer", null));
        }
        throw new CompletionException(new UnavailableException("Mojang answered with status " + answer.status(), null));
    }

    private void remember(String key, Optional<String> result) {
        long now = clock.millis();
        if (cache.size() >= MAX_CACHED) {
            cache.values().removeIf(entry -> now - entry.atMillis() >= CACHE_TIME.toMillis());
            if (cache.size() >= MAX_CACHED) {
                cache.clear();
            }
        }
        cache.put(key, new Cached(result, now));
    }

    /** Called every minute: drops answers that are too old to use. */
    public void cleanUp() {
        long now = clock.millis();
        cache.values().removeIf(entry -> now - entry.atMillis() >= CACHE_TIME.toMillis());
    }
}
