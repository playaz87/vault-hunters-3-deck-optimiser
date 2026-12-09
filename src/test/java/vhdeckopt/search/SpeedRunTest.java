package vhdeckopt.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class SpeedRunTest {
    /** Six slots, three kinds worth 1, 2 and 3, two copies each: best uses every card, 3+3+2+2+1+1 = 12. */
    private static final class Simple implements Problem {
        public int slotCount() {
            return 6;
        }

        public int kindCount() {
            return 3;
        }

        public int available(int kind) {
            return 2;
        }

        public boolean allowed(int slot, int kind) {
            return true;
        }

        public int[] current() {
            return new int[]{-1, -1, -1, -1, -1, -1};
        }

        public double score(int[] layout) {
            double total = 0.0;
            for (int kind : layout) {
                total += kind + 1;
            }
            return total;
        }
    }

    @Test
    void findsWhatTheSearchFinds() {
        Problem problem = new Simple();
        List<Annealer.Result> plain = Annealer.run(problem, 500, 3, 42L, () -> false, p -> {
        });
        SpeedRun.Stats stats = SpeedRun.run(problem, 500, 3, 42L, () -> false);
        assertEquals(plain.get(0).score(), stats.bestScore(), 1e-9);
        assertEquals(12.0, stats.bestScore(), 1e-9);
        assertEquals(3, stats.runs());
        assertFalse(stats.cancelled());
    }

    @Test
    void countsCallsAndRepeats() {
        SpeedRun.Stats stats = SpeedRun.run(new Simple(), 2000, 2, 1L, () -> false);
        // Not every step is scored: picks that break the rules (no copy left) are skipped unscored.
        assertTrue(stats.scoreCalls() > 100);
        assertTrue(stats.distinct() > 0 && stats.distinct() <= stats.scoreCalls());
        // A tiny problem revisits layouts all the time.
        assertTrue(stats.repeatShare() > 0.3);
        assertTrue(stats.scoreShare() >= 0.0 && stats.scoreShare() <= 1.0);
    }

    @Test
    void theCacheSearchesExactlyAsTheBaselineWithFewerRealScores() {
        SpeedRun.Stats base = SpeedRun.run(new Simple(), 2000, 3, 7L, () -> false, SpeedRun.Variant.BASELINE);
        SpeedRun.Stats cache = SpeedRun.run(new Simple(), 2000, 3, 7L, () -> false, SpeedRun.Variant.CACHE);
        assertEquals(base.bestScore(), cache.bestScore(), 0.0);
        assertEquals(base.agree(), cache.agree());
        assertEquals(base.scoreCalls(), cache.scoreCalls());
        assertEquals(base.distinct(), cache.distinct());
        // Every repeat came from the cache.
        assertEquals(base.distinct(), cache.vaultCalls());
        assertEquals(base.scoreCalls(), base.vaultCalls());
        assertTrue(cache.vaultCalls() < cache.scoreCalls());
    }

    @Test
    void stopsWhenCancelled() {
        SpeedRun.Stats stats = SpeedRun.run(new Simple(), 500, 5, 1L, () -> true);
        assertTrue(stats.cancelled());
        assertEquals(0, stats.runs());
    }

    @Test
    void hashTellsLayoutsApart() {
        assertEquals(SpeedRun.hash(new int[]{0, 1, -1}), SpeedRun.hash(new int[]{0, 1, -1}));
        assertNotEquals(SpeedRun.hash(new int[]{0, 1, -1}), SpeedRun.hash(new int[]{1, 0, -1}));
        assertNotEquals(SpeedRun.hash(new int[]{0, -1}), SpeedRun.hash(new int[]{-1, 0}));
    }
}
