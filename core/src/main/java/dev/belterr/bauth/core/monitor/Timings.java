package dev.belterr.bauth.core.monitor;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * How long bAuth's main operations take: for each one, the count, the average and the slowest,
 * over the last minute and since the start. Thread-safe; recording is a few additions under a lock.
 */
public final class Timings {

    /** The last minute is kept as one bucket per second. */
    private static final int SECONDS = 60;
    private static final long SECOND = 1_000_000_000L;

    public enum Metric {
        /** Running one database task on the database thread. */
        DATABASE_RUN,
        /** Waiting on the database thread's queue before running. */
        DATABASE_WAIT,
        /** Running one hashing task (a password check or a new hash). */
        HASHING_RUN,
        /** Waiting on the hashing pool's queue before running. */
        HASHING_WAIT,
        /** A login with a password, from the request to the answer. */
        LOGIN,
        /** A registration, from the request to the answer. */
        REGISTER
    }

    /** Totals of one metric. Times are in nanoseconds; {@code count} 0 means nothing was measured. */
    public record Stats(long count, long totalNanos, long maxNanos) {

        static final Stats EMPTY = new Stats(0, 0, 0);

        public long averageNanos() {
            return count == 0 ? 0 : totalNanos / count;
        }

        Stats plus(long count, long totalNanos, long maxNanos) {
            return new Stats(this.count + count, this.totalNanos + totalNanos, Math.max(this.maxNanos, maxNanos));
        }
    }

    /** One metric over the last minute and since the start. */
    public record Snapshot(Stats lastMinute, Stats sinceStart) {
    }

    private final LongSupplier nanoTime;
    private final long start;
    private final Map<Metric, Series> series = new EnumMap<>(Metric.class);

    public Timings(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.start = nanoTime.getAsLong();
        for (Metric metric : Metric.values()) {
            series.put(metric, new Series());
        }
    }

    public long now() {
        return nanoTime.getAsLong();
    }

    /** Records an operation that started at {@code startedAt} (from {@link #now()}) and ends now. */
    public void recordSince(Metric metric, long startedAt) {
        record(metric, now() - startedAt);
    }

    public void record(Metric metric, long nanos) {
        long second = second();
        Series target = series.get(metric);
        synchronized (target) {
            target.add(second, Math.max(0, nanos));
        }
    }

    public Snapshot snapshot(Metric metric) {
        long second = second();
        Series target = series.get(metric);
        synchronized (target) {
            return target.snapshot(second);
        }
    }

    public Map<Metric, Snapshot> snapshot() {
        Map<Metric, Snapshot> all = new EnumMap<>(Metric.class);
        for (Metric metric : Metric.values()) {
            all.put(metric, snapshot(metric));
        }
        return all;
    }

    private long second() {
        return Math.floorDiv(now() - start, SECOND);
    }

    private static final class Series {
        private final long[] bucketSecond = new long[SECONDS];
        private final long[] counts = new long[SECONDS];
        private final long[] totals = new long[SECONDS];
        private final long[] maxima = new long[SECONDS];
        private Stats sinceStart = Stats.EMPTY;

        Series() {
            java.util.Arrays.fill(bucketSecond, -1);
        }

        void add(long second, long nanos) {
            int slot = Math.floorMod(second, SECONDS);
            if (bucketSecond[slot] != second) {
                bucketSecond[slot] = second;
                counts[slot] = 0;
                totals[slot] = 0;
                maxima[slot] = 0;
            }
            counts[slot]++;
            totals[slot] += nanos;
            maxima[slot] = Math.max(maxima[slot], nanos);
            sinceStart = sinceStart.plus(1, nanos, nanos);
        }

        Snapshot snapshot(long second) {
            Stats minute = Stats.EMPTY;
            for (int slot = 0; slot < SECONDS; slot++) {
                long age = second - bucketSecond[slot];
                if (bucketSecond[slot] >= 0 && age >= 0 && age < SECONDS) {
                    minute = minute.plus(counts[slot], totals[slot], maxima[slot]);
                }
            }
            return new Snapshot(minute, sinceStart);
        }
    }
}
