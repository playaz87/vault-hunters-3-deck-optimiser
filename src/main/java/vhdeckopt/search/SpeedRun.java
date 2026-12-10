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
        CACHE("cache"),
        /**
         * The search scores with the fast scorer (plain arrays, Vault's rules);
         * the layouts it finds are scored by Vault at the end, so the best
         * score is Vault's. Run only once the fast scorer has matched Vault's
         * totals on a sample of layouts (see check).
         */
        FAST("fast"),
        /**
         * The fast scorer with ten times the steps per run: what the time it
         * saves could buy instead, a search that more often finds the best.
         */
        FAST_LONG("fast x10");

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
     * @param finalDiff   with the fast scorer: the largest difference between its score and Vault's on the
     *                    layouts the runs ended on (NaN otherwise)
     */
    public record Stats(long wallNanos, long scoreCalls, long scoreNanos, long distinct, double bestScore, int agree, int runs,
                        boolean cancelled, long vaultCalls, double finalDiff) {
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

    /** As above, run the variant's way (not FAST: that needs the fast scorer's problem too). */
    public static Stats run(Problem problem, int iterations, int restarts, long seed, BooleanSupplier cancelled, Variant variant) {
        return run(problem, iterations, restarts, seed, cancelled, variant, null);
    }

    /**
     * As above. With FAST, the search scores with fast and the results are
     * scored by problem (Vault) at the end; vaultCalls then counts only those.
     */
    public static Stats run(Problem problem, int iterations, int restarts, long seed, BooleanSupplier cancelled, Variant variant,
                            Problem fast) {
        boolean useFast = variant == Variant.FAST || variant == Variant.FAST_LONG;
        if (useFast && fast == null) {
            throw new IllegalArgumentException("FAST needs the fast scorer's problem");
        }
        Counting counting = new Counting(useFast ? fast : problem, variant == Variant.CACHE);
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
        // With the fast scorer, Vault scores what the runs found: the best score is always Vault's.
        List<Annealer.Result> merged = Annealer.merge(useFast ? problem : counting, raw);
        long wall = System.nanoTime() - started;
        double finalDiff = Double.NaN;
        if (useFast) {
            // Untimed: how far the fast score is from Vault's on exactly the layouts that matter.
            finalDiff = 0.0;
            for (Annealer.Result result : raw) {
                finalDiff = Math.max(finalDiff, Math.abs(fast.score(result.layout()) - problem.score(result.layout())));
            }
        }
        return new Stats(wall, counting.calls, counting.nanos, counting.distinct(),
            merged.isEmpty() ? Double.NaN : merged.get(0).score(), Annealer.agreeing(raw, merged), raw.size(), stopped,
            useFast ? raw.size() : counting.vaultCalls, finalDiff);
    }

    /**
     * The fast scorer checked against Vault on sample layouts.
     *
     * @param layouts   layouts compared
     * @param maxDiff   the largest difference in any compared total, relative to max(1, |Vault's total|)
     * @param attribute the attribute it was in (-1 if none differed)
     * @param ok        every compared total within TOLERANCE
     */
    public record Check(int layouts, double maxDiff, int attribute, boolean ok, int[] worstLayout) {
    }

    /** Vault adds in float, we add in double: a difference up to this (relative) is rounding, not a mistake. */
    public static final double TOLERANCE = 1.0e-5;

    /**
     * Compares the fast scorer's totals with Vault's on the deck as it is and
     * on random legal layouts: every total of an attribute marked in compare,
     * not just the weighted score, so a mistake in a stat with no weight is
     * found too.
     */
    public static Check check(Problem shape, java.util.function.Function<int[], double[]> vaultTotals, FastScorer fast,
                              boolean[] compare, int samples, long seed) {
        java.util.Random random = new java.util.Random(seed);
        double[] mine = new double[fast.attributeCount()];
        double worst = 0.0;
        int worstAttribute = -1;
        int[] worstLayout = null;
        for (int n = 0; n <= samples; n++) {
            int[] layout = n == 0 ? shape.current().clone() : randomLayout(shape, random);
            double[] theirs = vaultTotals.apply(layout);
            fast.totals(layout, mine);
            for (int a = 0; a < Math.min(theirs.length, mine.length); a++) {
                if (a < compare.length && !compare[a]) {
                    continue;
                }
                double diff = Math.abs(theirs[a] - mine[a]) / Math.max(1.0, Math.abs(theirs[a]));
                if (diff > worst) {
                    worst = diff;
                    worstAttribute = a;
                    worstLayout = layout;
                }
            }
        }
        return new Check(samples + 1, worst, worstAttribute, worst <= TOLERANCE, worstLayout);
    }

    /** A random legal layout: each slot, in random order, gets a kind that may go there with a copy left, or stays empty (1 in 5). */
    static int[] randomLayout(Problem shape, java.util.Random random) {
        int slots = shape.slotCount();
        int kinds = shape.kindCount();
        int[] layout = new int[slots];
        java.util.Arrays.fill(layout, -1);
        int[] left = new int[kinds];
        for (int kind = 0; kind < kinds; kind++) {
            left[kind] = shape.available(kind);
        }
        List<Integer> order = new ArrayList<>();
        for (int slot = 0; slot < slots; slot++) {
            order.add(slot);
        }
        java.util.Collections.shuffle(order, random);
        for (int slot : order) {
            if (kinds == 0 || random.nextInt(5) == 0) {
                continue;
            }
            int start = random.nextInt(kinds);
            for (int i = 0; i < kinds; i++) {
                int kind = (start + i) % kinds;
                if (left[kind] > 0 && shape.allowed(slot, kind)) {
                    layout[slot] = kind;
                    left[kind]--;
                    break;
                }
            }
        }
        return layout;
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
