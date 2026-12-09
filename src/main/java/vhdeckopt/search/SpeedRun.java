package vhdeckopt.search;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Times one full search of a problem for the dev speed tests: every restart,
 * one after another on the calling thread, then the merge, as the real search
 * does it split over threads. Counts every score call, the time spent inside
 * them (Vault's scoring), and how many of the layouts scored had been scored
 * before (what a score cache could save). Plain Java, no game types.
 *
 * Each idea to speed the search up is a Variant, timed against the baseline
 * on the same decks with the same seed.
 */
public final class SpeedRun {
    /** A way of running the search, for comparing against the baseline. */
    public enum Variant {
        /** The search as it is. */
        BASELINE("baseline"),
        /**
         * Each layout is scored once per deck's search; a layout seen again
         * takes the score from a map, keyed by the layout itself (a hash alone
         * could mix two layouts up). The same scores come back, so the search
         * runs exactly as the baseline's: same layouts, same best score.
         */
        CACHE("cache");

        private final String id;

        Variant(String id) {
            this.id = id;
        }

        public String id() {
            return this.id;
        }
    }

    /**
     * @param wallNanos   the whole search, start to finish
     * @param scoreCalls  layouts scored (asked for by the search)
     * @param scoreNanos  time spent inside the problem's score, a cache's lookups included
     * @param distinct    different layouts among those scored
     * @param bestScore   the best layout's plain score (NaN if none)
     * @param agree       runs that ended on the best score
     * @param runs        runs finished
     * @param cancelled   stopped before every run finished
     * @param vaultCalls  layouts the real scoring was asked for (fewer than scoreCalls with a cache)
     */
    public record Stats(long wallNanos, long scoreCalls, long scoreNanos, long distinct, double bestScore, int agree, int runs,
                        boolean cancelled, long vaultCalls) {
        /** The share of score calls that repeated a layout already scored, 0 to 1. */
        public double repeatShare() {
            return this.scoreCalls == 0 ? 0.0 : 1.0 - (double) this.distinct / this.scoreCalls;
        }

        /** The share of the whole time spent inside the score, 0 to 1. */
        public double scoreShare() {
            return this.wallNanos == 0 ? 0.0 : Math.min(1.0, (double) this.scoreNanos / this.wallNanos);
        }

        /** Average time of one score call, in microseconds. */
        public double microsPerCall() {
            return this.scoreCalls == 0 ? 0.0 : this.scoreNanos / 1000.0 / this.scoreCalls;
        }
    }

    private SpeedRun() {
    }

    /** Runs restarts of iterations each with this seed, as Annealer.run would, and measures it. */
    public static Stats run(Problem problem, int iterations, int restarts, long seed, BooleanSupplier cancelled) {
        return run(problem, iterations, restarts, seed, cancelled, Variant.BASELINE);
    }

    /** As above, run the variant's way. */
    public static Stats run(Problem problem, int iterations, int restarts, long seed, BooleanSupplier cancelled, Variant variant) {
        Counting counting = new Counting(problem, variant == Variant.CACHE);
        long started = System.nanoTime();
        List<Annealer.Result> raw = new ArrayList<>();
        boolean stopped = false;
        for (int r = 0; r < restarts; r++) {
            if (cancelled.getAsBoolean()) {
                stopped = true;
                break;
            }
            raw.add(Annealer.restart(counting, iterations, r, seed, cancelled, p -> {
            }));
        }
        stopped |= cancelled.getAsBoolean();
        List<Annealer.Result> merged = Annealer.merge(counting, raw);
        long wall = System.nanoTime() - started;
        return new Stats(wall, counting.calls, counting.nanos, counting.distinct(),
            merged.isEmpty() ? Double.NaN : merged.get(0).score(), Annealer.agreeing(raw, merged), raw.size(), stopped,
            counting.vaultCalls);
    }

    /**
     * A 64-bit hash of a layout, for counting the different layouts: every
     * card mixed in fully (MurmurHash3's finaliser), so layouts that differ a
     * little still get unrelated hashes. Used to count only, never as a cache key.
     */
    static long hash(int[] layout) {
        long h = 0x9E3779B97F4A7C15L;
        for (int kind : layout) {
            h = mix(h + (kind + 2L) * 0xC2B2AE3D27D4EB4FL);
        }
        return mix(h ^ layout.length);
    }

    private static long mix(long h) {
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }

    /** A layout as a map key: compared card by card. */
    private static final class Key {
        private final int[] layout;
        private final int hash;

        Key(int[] layout) {
            this.layout = layout.clone();
            this.hash = java.util.Arrays.hashCode(this.layout);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && key.hash == this.hash && java.util.Arrays.equals(key.layout, this.layout);
        }

        @Override
        public int hashCode() {
            return this.hash;
        }
    }

    /** Passes everything through, counting and timing score calls; with a cache, scores each layout once. */
    private static final class Counting implements Problem {
        private final Problem inner;
        /** Layouts seen, by hash: counts the repeats. Kept in every variant (untimed), so it weighs on all alike. */
        private final Set<Long> seen = new HashSet<>();
        /** Scores by layout, or null for no cache. */
        private final Map<Key, Double> cache;
        private long calls;
        private long nanos;
        private long vaultCalls;

        Counting(Problem inner, boolean cache) {
            this.inner = inner;
            this.cache = cache ? new HashMap<>() : null;
        }

        long distinct() {
            return this.seen.size();
        }

        public int slotCount() {
            return this.inner.slotCount();
        }

        public int kindCount() {
            return this.inner.kindCount();
        }

        public int available(int kind) {
            return this.inner.available(kind);
        }

        public boolean allowed(int slot, int kind) {
            return this.inner.allowed(slot, kind);
        }

        public int required(int kind) {
            return this.inner.required(kind);
        }

        public int groupMinimum() {
            return this.inner.groupMinimum();
        }

        public boolean inGroup(int kind) {
            return this.inner.inGroup(kind);
        }

        public int[] current() {
            return this.inner.current();
        }

        public double score(int[] layout) {
            this.calls++;
            this.seen.add(hash(layout));
            if (this.cache != null) {
                // The lookup is part of what the cache costs, so it is timed.
                long started = System.nanoTime();
                Key key = new Key(layout);
                Double known = this.cache.get(key);
                double score;
                if (known != null) {
                    score = known;
                } else {
                    score = this.inner.score(layout);
                    this.vaultCalls++;
                    this.cache.put(key, score);
                }
                this.nanos += System.nanoTime() - started;
                return score;
            }
            long started = System.nanoTime();
            double score = this.inner.score(layout);
            this.nanos += System.nanoTime() - started;
            this.vaultCalls++;
            return score;
        }
    }
}
