package dev.belterr.bauth.core.limbo;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * What a classic-mode player had before entering limbo: their position and their inventory,
 * serialized by the platform. Keyed by UUID because offline names that differ only in case have
 * different player data files.
 *
 * @param world world name, or {@code null} if unknown
 * @param inventory platform-specific serialized inventory contents
 */
public record LimboSnapshot(
        UUID uniqueId,
        String world,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        byte[] inventory,
        Instant savedAt) {

    public LimboSnapshot {
        Objects.requireNonNull(uniqueId, "uniqueId");
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(savedAt, "savedAt");
    }

    @Override
    public String toString() {
        return "LimboSnapshot[uniqueId=" + uniqueId + ", world=" + world + ", bytes=" + inventory.length + "]";
    }
}
