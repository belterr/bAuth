package dev.belterr.bauth.api;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;

/**
 * Entry point of the bAuth public API. It is stable: within a major version, methods
 * are only added, never changed or removed.
 *
 * <p>Get it with {@link #get()} once bAuth is enabled (declare {@code depend: [bAuth]} or
 * {@code softdepend} in your {@code plugin.yml}). Compile against the {@code bauth-api} jar with
 * {@code compileOnly}; do not shade it into your plugin.
 *
 * <p>Every method may be called from any thread. The futures never complete on bAuth's own
 * database thread, so a slow callback cannot hold up logins.
 *
 * <p>The API never exposes passwords, hashes, second-factor secrets, email addresses or Discord IDs.
 */
public interface BAuthApi {

    /** The running bAuth, or empty if it is not enabled. */
    static Optional<BAuthApi> get() {
        return Optional.ofNullable(Bukkit.getServicesManager().load(BAuthApi.class));
    }

    /** Version of the running plugin. */
    String version();

    /**
     * Whether this online player has logged in on this server. A logged-in player who must still
     * link an email or Discord account ({@code link.required}) counts as logged in, though they are
     * restricted until they link it. {@code false} for players who are not online.
     */
    boolean isAuthenticated(UUID playerId);

    /** Whether an account exists for this name, in any capitalization. */
    CompletableFuture<Boolean> isRegistered(String name);

    /** The account of this name, in any capitalization. */
    CompletableFuture<Optional<AccountInfo>> account(String name);
}
