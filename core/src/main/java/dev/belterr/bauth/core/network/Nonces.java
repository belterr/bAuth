package dev.belterr.bauth.core.network;

import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Nonces of tokens already accepted, kept for as long as such a token could still be valid, so the
 * same token is never accepted twice.
 */
public final class Nonces {

    /** A token stays acceptable for its age limit plus the clock skew allowed in the future. */
    private static final Duration KEEP = NetworkTokens.MAX_AGE.plus(NetworkTokens.CLOCK_SKEW);
    /** Above this many, new tokens are refused rather than letting the map grow. */
    private static final int LIMIT = 100_000;

    private final Clock clock;
    private final Map<String, Long> seen = new ConcurrentHashMap<>();

    public Nonces(Clock clock) {
        this.clock = clock;
    }

    /** Records the nonce; {@code false} if it was already seen (or there are too many to track). */
    public boolean firstTime(String nonce) {
        long now = clock.millis();
        if (seen.size() >= LIMIT) {
            cleanUp(now);
            if (seen.size() >= LIMIT) {
                return false;
            }
        }
        return seen.putIfAbsent(nonce, now + KEEP.toMillis()) == null;
    }

    public void cleanUp() {
        cleanUp(clock.millis());
    }

    private void cleanUp(long now) {
        for (Iterator<Long> it = seen.values().iterator(); it.hasNext();) {
            if (it.next() < now) {
                it.remove();
            }
        }
    }
}
