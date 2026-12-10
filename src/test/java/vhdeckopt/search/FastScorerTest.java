package vhdeckopt.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class FastScorerTest {
    /**
     * Three slots in a row. Kind 0: a plain card, 2 of attribute 0. Kind 1: an
     * Evolving card, 1 of attribute 0 for each counted entry in its row; its
     * filter counts kind 0's one entry and kind 1's one entry. Kind 2: 3 of
     * attribute 1 as an int, which the filter does not count.
     */
    private static FastScorer row() {
        int[][] around = {{1, 2}, {0, 2}, {0, 1}};
        FastScorer.Filter filter = new FastScorer.Filter(around, new int[]{1, 1, 0});
        FastScorer.Entry plain = new FastScorer.Entry(new int[]{0}, new double[]{2.0}, new byte[]{FastScorer.FLOAT}, null);
        FastScorer.Entry evolving = new FastScorer.Entry(new int[]{0}, new double[]{1.0}, new byte[]{FastScorer.FLOAT},
            new FastScorer.Filter[]{filter});
        FastScorer.Entry other = new FastScorer.Entry(new int[]{1}, new double[]{3.0}, new byte[]{FastScorer.INT}, null);
        return new FastScorer(3, 2, new FastScorer.Entry[][]{{plain}, {evolving}, {other}});
    }

    @Test
    void addsPlainCardsAndCountsNeighbours() {
        double[] out = new double[2];
        row().totals(new int[]{1, 0, 0}, out);
        // Evolving sees two plain cards (2 entries): 2 x 1; the plain cards 2 + 2.
        assertEquals(6.0, out[0], 1e-9);
        assertEquals(0.0, out[1], 1e-9);
        row().totals(new int[]{1, 2, -1}, out);
        // Kind 2 is not counted by the filter, and an empty slot counts nothing: the Evolving card gives nothing.
        assertEquals(0.0, out[0], 1e-9);
        assertEquals(3.0, out[1], 1e-9);
        row().totals(new int[]{1, 1, 0}, out);
        // Each Evolving card counts the other one and the plain card: 2 each, plus 2.
        assertEquals(6.0, out[0], 1e-9);
    }

    @Test
    void mergesWithTheStatsOwnRule() {
        FastScorer.Entry plain = new FastScorer.Entry(new int[]{0}, new double[]{0.05}, new byte[]{FastScorer.DOUBLE}, null);
        java.util.function.DoubleBinaryOperator compound = (x, y) -> x + y + x * y;
        FastScorer scorer = new FastScorer(2, 1, new FastScorer.Entry[][]{{plain}}, new java.util.function.DoubleBinaryOperator[]{compound});
        double[] out = new double[1];
        scorer.totals(new int[]{0, 0}, out);
        assertEquals(0.1025, out[0], 1e-12);
        // A rule that refuses keeps the values apart, and the total is their sum, as Vault's list is.
        FastScorer apart = new FastScorer(2, 1, new FastScorer.Entry[][]{{plain}},
            new java.util.function.DoubleBinaryOperator[]{(x, y) -> Double.NaN});
        apart.totals(new int[]{0, 0}, out);
        assertEquals(0.1, out[0], 1e-12);
        // The same through a Problem (its own working space) and again (the space is cleared each time).
        Scoring scoring = new Scoring(new double[]{1.0}, new double[]{1.0}, new double[]{Double.NaN});
        Problem problem = scorer.problem(shape(), scoring);
        assertEquals(0.1025, problem.score(new int[]{0, 0, -1}), 1e-12);
        assertEquals(0.1025, problem.score(new int[]{0, 0, -1}), 1e-12);
    }

    @Test
    void coresMultiplyAsVaultsDo() {
        // Kind 0: a red Stat card, 1.0; kind 1: a green Stat card, 1.0; kind 2: a red Foil card (not Stat), 1.0.
        FastScorer.Entry one = new FastScorer.Entry(new int[]{0}, new double[]{1.0}, new byte[]{FastScorer.FLOAT}, null);
        FastScorer.Entry[][] entries = {{one}, {one}, {one}};
        long red = 1L;
        long green = 2L;
        float[][] table = {{1.5F, 1.5F, 1.0F}, {1.5F, 1.5F, 1.0F}, {1.5F, 1.5F, 1.0F}};
        FastScorer.Cores cores = new FastScorer.Cores(new FastScorer.Core[]{
            new FastScorer.Core(FastScorer.COLOURS, 0.1F, null),
            new FastScorer.Core(FastScorer.NON_FOIL, 0.05F, null),
            new FastScorer.Core(FastScorer.TABLE, 0.0F, table)},
            new long[]{red, green, red}, new boolean[]{true, true, false}, new boolean[]{true, true, false},
            new boolean[]{true, true, false});
        FastScorer scorer = new FastScorer(3, 1, entries, new java.util.function.DoubleBinaryOperator[1], cores);
        double[] out = new double[1];
        scorer.totals(new int[]{0, 1, 2}, out);
        // Two colours, two non-foil cards: each Stat card 1 x (1 + 0.1 x 2) x (1 + 0.05 x 2) x 1.5, in float; the Foil card 1.
        float each = 1.0F * (1.0F + 0.1F * 2.0F) * (1.0F + 0.05F * 2.0F) * 1.5F;
        assertEquals(2.0 * each + 1.0, out[0], 1e-6);
        // One colour, one non-foil card.
        scorer.totals(new int[]{0, -1, 2}, out);
        float alone = 1.0F * (1.0F + 0.1F) * (1.0F + 0.05F) * 1.5F;
        assertEquals(alone + 1.0, out[0], 1e-6);
    }

    @Test
    void roundsLikeVault() {
        assertEquals(3.0, FastScorer.applied(3.7, FastScorer.INT, 1.0F), 0.0);
        assertEquals((double) (float) 0.1, FastScorer.applied(0.1, FastScorer.FLOAT, 1.0F), 0.0);
        assertEquals(0.1, FastScorer.applied(0.1, FastScorer.DOUBLE, 1.0F), 0.0);
    }

    /** The row as a Problem: one copy of each kind, any slot. */
    private static Problem shape() {
        return new Problem() {
            public int slotCount() {
                return 3;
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
                return new int[]{-1, -1, -1};
            }

            public double score(int[] layout) {
                return 0.0;
            }
        };
    }

    @Test
    void theCheckPassesWhenBothAgreeAndNamesTheStatWhenNot() {
        FastScorer fast = row();
        java.util.function.Function<int[], double[]> same = layout -> {
            double[] out = new double[2];
            fast.totals(layout, out);
            return out;
        };
        SpeedRun.Check good = SpeedRun.check(shape(), same, fast, new boolean[]{true, true}, 50, 1L);
        assertTrue(good.ok());
        assertEquals(51, good.layouts());
        // "Vault" gives one more of attribute 1 whenever kind 2 is in: the check must catch it there.
        java.util.function.Function<int[], double[]> off = layout -> {
            double[] out = same.apply(layout);
            for (int kind : layout) {
                if (kind == 2) {
                    out[1] += 1.0;
                }
            }
            return out;
        };
        SpeedRun.Check bad = SpeedRun.check(shape(), off, fast, new boolean[]{true, true}, 50, 1L);
        assertFalse(bad.ok());
        assertEquals(1, bad.attribute());
        // Not compared, not counted against it.
        assertTrue(SpeedRun.check(shape(), off, fast, new boolean[]{true, false}, 50, 1L).ok());
    }

    @Test
    void theFastVariantEndsOnVaultsScores() {
        FastScorer fast = row();
        Scoring scoring = new Scoring(new double[]{1.0, 1.0}, new double[]{1.0, 1.0}, new double[]{Double.NaN, Double.NaN});
        double[] totals = new double[2];
        Problem vault = new Problem() {
            public int slotCount() {
                return 3;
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
                return new int[]{-1, -1, -1};
            }

            public double score(int[] layout) {
                fast.totals(layout, totals);
                return scoring.score(totals);
            }
        };
        SpeedRun.Stats base = SpeedRun.run(vault, 3000, 3, 5L, () -> false, SpeedRun.Variant.BASELINE);
        SpeedRun.Stats quick = SpeedRun.run(vault, 3000, 3, 5L, () -> false, SpeedRun.Variant.FAST, fast.problem(vault, scoring));
        assertEquals(base.bestScore(), quick.bestScore(), 1e-9);
        // Vault scored only the merge: one layout per run.
        assertEquals(3, quick.vaultCalls());
    }
}
