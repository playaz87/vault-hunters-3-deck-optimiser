package vhdeckopt.search;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Times one full search of a problem for the dev speed tests: every restart,
 * one after another on the calling thread, then the merge, as the real search
 * does it split over threads. Counts every score call, the time spent inside
 * them (Vault's scoring), and how many of the layouts scored had been scored
 * before (what a score cache could save). Plain Java, no game types.
 */
public final class SpeedRun {
    /**
     * @param wallNanos   the whole search, start to finish
     * @param scoreCalls  layouts scored
     * @param scoreNanos  time spent inside the problem's score
     * @param distinct    different layouts among those scored
     * @param bestScore   the best layout's plain score (NaN if none)
     * @param agree       runs that ended on the best score
     * @param runs        runs finished
     * @param cancelled   stopped before every run finished
     */
    public record Stats(long wallNanos, long scoreCalls, long scoreNanos, long distinct, double bestScore, int agree, int runs,
                        boolean cancelled) {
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
        Counting counting = new Counting(problem);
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
        return new Stats(wall, counting.calls, counting.nanos, counting.seen.size(),
            merged.isEmpty() ? Double.NaN : merged.get(0).score(), Annealer.agreeing(raw, merged), raw.size(), stopped);
    }

    /** A 64-bit hash of a layout (FNV-1a over its ints): two different layouts sharing one is very unlikely. */
    static long hash(int[] layout) {
        long h = 0xcbf29ce484222325L;
        for (int kind : layout) {
            h ^= kind;
            h *= 0x100000001b3L;
        }
        return h;
    }

    /** Passes everything through, counting and timing score calls. */
    private static final class Counting implements Problem {
        private final Problem inner;
        private final Set<Long> seen = new HashSet<>();
        private long calls;
        private long nanos;

        Counting(Problem inner) {
            this.inner = inner;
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
            this.seen.add(hash(layout));
            long started = System.nanoTime();
            double score = this.inner.score(layout);
            this.nanos += System.nanoTime() - started;
            this.calls++;
            return score;
        }
    }
}
