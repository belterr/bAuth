package dev.belterr.bauth.core.auth;

import dev.belterr.bauth.core.account.Account;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sessions for rejoining without a password: whoever leaves while logged in can reconnect from
 * the same IP for a while.
 *
 * <p>They live in memory: a server restart clears them.
 */
public final class ReconnectSessions {

    private record Entry(String ip, Instant expires) {
    }

    private final Duration duration;
    private final Clock clock;
    private final Map<String, Entry> byName = new ConcurrentHashMap<>();
    /** Names whose next quit must not leave a session, because it was revoked while the player was online. */
    private final Set<String> skipNext = ConcurrentHashMap.newKeySet();

    /** @param duration zero or negative disables sessions */
    public ReconnectSessions(Duration duration, Clock clock) {
        this.duration = duration;
        this.clock = clock;
    }

    public boolean enabled() {
        return duration.isPositive();
    }

    /** Stores the session of someone who just left while logged in. */
    public void remember(String name, String ip) {
        String key = Account.normalize(name);
        if (skipNext.remove(key) || !enabled() || ip == null) {
            return;
        }
        byName.put(key, new Entry(ip, clock.instant().plus(duration)));
    }

    /** Whether that name can join without a password from that IP. */
    public boolean canResume(String name, String ip) {
        String key = Account.normalize(name);
        Entry entry = byName.get(key);
        if (entry == null || ip == null) {
            return false;
        }
        if (!clock.instant().isBefore(entry.expires())) {
            byName.remove(key, entry);
            return false;
        }
        return entry.ip().equals(ip);
    }

    /**
     * Revokes the stored session of that name, for example after changing its password.
     *
     * @param online whether the player is online and logged in; then their next quit does not
     *     leave a session either
     */
    public void revoke(String name, boolean online) {
        String key = Account.normalize(name);
        byName.remove(key);
        if (online) {
            skipNext.add(key);
        } else {
            skipNext.remove(key);
        }
    }

    /** IP of a connection address, or {@code null} if it is not an IP address. */
    public static String ipOf(SocketAddress address) {
        return address instanceof InetSocketAddress inet && inet.getAddress() != null
                ? inet.getAddress().getHostAddress()
                : null;
    }

    /** Removes expired sessions. */
    public void cleanUp() {
        Instant now = clock.instant();
        byName.values().removeIf(entry -> !now.isBefore(entry.expires()));
    }
}
