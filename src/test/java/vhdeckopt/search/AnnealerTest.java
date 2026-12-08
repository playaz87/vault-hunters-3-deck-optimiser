package vhdeckopt.search;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class AnnealerTest {
    /**
     * A 4x4 grid. Kind 0 is a "scaler" worth 1 per plain card (kind 1) in its
     * row or column; kind 1 is worth 1; kind 2 is junk worth -5. Kind 3 may only
     * go in slot 15 and is worth 3 there.
     * Pool: one scaler, 20 plain, 3 junk, 1 special.
     * Optimum: special in slot 15, scaler anywhere else, plain everywhere else.
     * Scaler not sharing a line with slot 15: 6 plain neighbours -> 6 + 14 + 3 = 23.
     */
    private static final class Grid implements Problem {
        final int[] start = new int[16];

        Grid() {
            java.util.Arrays.fill(this.start, -1);
            this.start[0] = 2;
            this.start[1] = 2;
            this.start[5] = 1;
        }

        public int slotCount() {
            return 16;
        }

        public int kindCount() {
            return 4;
        }

        public int available(int kind) {
            return new int[]{1, 20, 3, 1}[kind];
        }

        public boolean allowed(int slot, int kind) {
            return (kind == 3) == (slot == 15);
        }

        public int[] current() {
            return this.start;
        }

        public double score(int[] layout) {
            double total = 0.0;
            for (int slot = 0; slot < 16; slot++) {
                switch (layout[slot]) {
                    case 1 -> total += 1.0;
                    case 2 -> total -= 5.0;
                    case 3 -> total += 3.0;
                    case 0 -> {
                        for (int other = 0; other < 16; other++) {
                            boolean line = other / 4 == slot / 4 || other % 4 == slot % 4;
                            if (other != slot && line && layout[other] == 1) {
                                total += 1.0;
                            }
                        }
                    }
                    default -> {
                    }
                }
            }
            return total;
        }
    }

    @Test
    void findsKnownOptimum() {
        Grid grid = new Grid();
        List<Annealer.Result> results = Annealer.run(grid, 4000, 4, 42L, () -> false, p -> {
        });
        assertFalse(results.isEmpty());
        Annealer.Result best = results.get(0);
        assertEquals(23.0, best.score(), 1.0e-9);
        assertEquals(3, best.layout()[15]);
        for (int i = 1; i < results.size(); i++) {
            assertTrue(results.get(i - 1).score() >= results.get(i).score() - 1.0e-3);
        }
    }

    @Test
    void respectsCountsAndSlotRules() {
        Grid grid = new Grid();
        for (Annealer.Result result : Annealer.run(grid, 2000, 3, 7L, () -> false, p -> {
        })) {
            int[] used = new int[4];
            for (int slot = 0; slot < 16; slot++) {
                int kind = result.layout()[slot];
                if (kind >= 0) {
                    used[kind]++;
                    assertTrue(grid.allowed(slot, kind));
                }
            }
            for (int kind = 0; kind < 4; kind++) {
                assertTrue(used[kind] <= grid.available(kind));
            }
        }
    }

    @Test
    void keepsAnAlreadyOptimalLayout() {
        Problem flat = new Problem() {
            final int[] start = {0, 1, -1};

            public int slotCount() {
                return 3;
            }

            public int kindCount() {
                return 2;
            }

            public int available(int kind) {
                return 1;
            }

            public boolean allowed(int slot, int kind) {
                return true;
            }

            public int[] current() {
                return this.start;
            }

            public double score(int[] layout) {
                double total = 0.0;
                for (int kind : layout) {
                    total += kind >= 0 ? 1.0 : 0.0;
                }
                return total;
            }
        };
        List<Annealer.Result> results = Annealer.run(flat, 500, 1, 1L, () -> false, p -> {
        });
        assertArrayEquals(new int[]{0, 1, -1}, results.get(0).layout());
    }

    /**
     * Four open slots. Kind 0 is worth 1 each (four exist). Kind 1 is a
     * "resource card": worth nothing, one exists. Kind 2 is worth 1 but may only
     * go in slot 0. Kind 3 may go nowhere.
     */
    private static final class Pool implements Problem {
        final int[] need;
        final int[] start = {-1, -1, -1, -1};

        Pool(int... need) {
            this.need = need;
        }

        public int slotCount() {
            return 4;
        }

        public int kindCount() {
            return 4;
        }

        public int available(int kind) {
            return new int[]{4, 1, 1, 1}[kind];
        }

        public boolean allowed(int slot, int kind) {
            return kind == 2 ? slot == 0 : kind != 3;
        }

        public int required(int kind) {
            return kind < this.need.length ? this.need[kind] : 0;
        }

        public int[] current() {
            return this.start;
        }

        public double score(int[] layout) {
            double total = 0.0;
            for (int kind : layout) {
                total += kind == 0 || kind == 2 ? 1.0 : 0.0;
            }
            return total;
        }
    }

    private static int count(int[] layout, int kind) {
        int n = 0;
        for (int k : layout) {
            if (k == kind) {
                n++;
            }
        }
        return n;
    }

    @Test
    void withoutRequirementsAWorthlessCardIsLeftOut() {
        for (Annealer.Result result : Annealer.run(new Pool(), 2000, 3, 5L, () -> false, p -> {
        })) {
            assertEquals(0, count(result.layout(), 1));
        }
    }

    @Test
    void keepsARequiredCardThatScoresNothing() {
        Pool pool = new Pool(0, 1);
        List<Annealer.Result> results = Annealer.run(pool, 2000, 4, 11L, () -> false, p -> {
        });
        assertFalse(results.isEmpty());
        for (Annealer.Result result : results) {
            assertEquals(1, count(result.layout(), 1), "the required card is in every layout");
            assertEquals(0, Annealer.missingRequired(pool, result.layout()));
        }
        assertEquals(3.0, results.get(0).score(), 1.0e-9);
    }

    @Test
    void putsARequiredCardInTheOnlySlotItFits() {
        Pool pool = new Pool(0, 1, 1);
        for (Annealer.Result result : Annealer.run(pool, 2000, 3, 13L, () -> false, p -> {
        })) {
            assertEquals(2, result.layout()[0]);
            assertEquals(1, count(result.layout(), 1));
        }
    }

    @Test
    void reportsARequiredCardWithNowhereToGo() {
        Pool pool = new Pool(0, 0, 0, 1);
        List<Annealer.Result> results = Annealer.run(pool, 500, 2, 17L, () -> false, p -> {
        });
        assertFalse(results.isEmpty());
        assertEquals(1, Annealer.missingRequired(pool, results.get(0).layout()));
        assertEquals(4.0, results.get(0).score(), 1.0e-9);
    }

    @Test
    void neverAsksForMoreCopiesThanExist() {
        Pool pool = new Pool(0, 5);
        for (Annealer.Result result : Annealer.run(pool, 1000, 2, 19L, () -> false, p -> {
        })) {
            assertEquals(1, count(result.layout(), 1));
            assertEquals(0, Annealer.missingRequired(pool, result.layout()));
        }
    }

    @Test
    void stopsWhenCancelled() {
        List<Annealer.Result> results = Annealer.run(new Grid(), 1_000_000, 50, 3L, () -> true, p -> {
        });
        assertTrue(results.isEmpty());
    }

    /**
     * Two slots. Slot 0 only takes kind 1 (like an arcane slot); kinds 1 and 2
     * score nothing. Kind 0 scores 1 and only fits slot 1.
     */
    private static final class Arcane implements Problem {
        final int[] start;

        Arcane(int... start) {
            this.start = start;
        }

        public int slotCount() {
            return 2;
        }

        public int kindCount() {
            return 3;
        }

        public int available(int kind) {
            return 1;
        }

        public boolean allowed(int slot, int kind) {
            return slot == 0 ? kind != 0 : kind == 0;
        }

        public int[] current() {
            return this.start;
        }

        public double score(int[] layout) {
            return layout[1] == 0 ? 1.0 : 0.0;
        }
    }

    @Test
    void fillsASlotNothingElseCanUseEvenWithACardWorthNothing() {
        for (Annealer.Result result : Annealer.run(new Arcane(-1, -1), 500, 3, 9L, () -> false, p -> {
        })) {
            assertTrue(result.layout()[0] >= 0, "the arcane slot is filled");
            assertEquals(0, result.layout()[1]);
        }
    }

    @Test
    void neverSwapsOneWorthlessCardForAnother() {
        List<Annealer.Result> results = Annealer.run(new Arcane(2, 0), 500, 1, 3L, () -> false, p -> {
        });
        assertArrayEquals(new int[]{2, 0}, results.get(0).layout());
    }

    @Test
    void restartsRunSeparatelyMergeLikeOneRun() {
        Grid grid = new Grid();
        List<Annealer.Result> raw = new java.util.ArrayList<>();
        for (int r = 0; r < 4; r++) {
            raw.add(Annealer.restart(grid, 4000, r, 42L, () -> false, p -> {
            }));
        }
        List<Annealer.Result> merged = Annealer.merge(grid, raw);
        List<Annealer.Result> run = Annealer.run(grid, 4000, 4, 42L, () -> false, p -> {
        });
        assertEquals(run.size(), merged.size());
        for (int i = 0; i < run.size(); i++) {
            assertArrayEquals(run.get(i).layout(), merged.get(i).layout());
            assertEquals(run.get(i).score(), merged.get(i).score(), 1.0e-9);
        }
        for (int i = 1; i < merged.size(); i++) {
            assertTrue(merged.get(i - 1).score() >= merged.get(i).score(), "best first");
        }
    }

    @Test
    void oneCleanUpPassIsNeverBetterThanAFullCleanUp() {
        Grid grid = new Grid();
        for (int r = 0; r < 4; r++) {
            Annealer.Result quick = Annealer.restart(grid, 300, 1, r, 7L, () -> false, p -> {
            });
            Annealer.Result full = Annealer.restart(grid, 300, Integer.MAX_VALUE, r, 7L, () -> false, p -> {
            });
            assertTrue(full.score() >= quick.score() - 1.0e-12, "the full clean-up continues from where one pass stops");
        }
    }

    @Test
    void countsTheRunsThatEndedOnTheBestScore() {
        List<Annealer.Result> raw = List.of(
            new Annealer.Result(new int[]{1, 2}, 0.0),
            new Annealer.Result(new int[]{2, 1}, 0.0),
            new Annealer.Result(new int[]{1, 2}, 0.0),
            new Annealer.Result(new int[]{0, 0}, 0.0));
        List<Annealer.Result> merged = List.of(
            new Annealer.Result(new int[]{1, 2}, 5.0),
            new Annealer.Result(new int[]{2, 1}, 5.0),
            new Annealer.Result(new int[]{0, 0}, 3.0));
        assertEquals(3, Annealer.agreeing(raw, merged), "two runs on the best layout, one on an equal mirror");
    }

    /**
     * Six slots. Kind 0 scores 1 a copy (6 copies). Kinds 1 and 2 are
     * "resource" cards that score nothing (copies set per test).
     */
    private static final class Bounty implements Problem {
        final int minimum;
        final int resourceCopies;

        Bounty(int minimum, int resourceCopies) {
            this.minimum = minimum;
            this.resourceCopies = resourceCopies;
        }

        public int slotCount() {
            return 6;
        }

        public int kindCount() {
            return 3;
        }

        public int available(int kind) {
            return kind == 0 ? 6 : this.resourceCopies;
        }

        public boolean allowed(int slot, int kind) {
            return true;
        }

        public int groupMinimum() {
            return this.minimum;
        }

        public boolean inGroup(int kind) {
            return kind != 0;
        }

        public int[] current() {
            return new int[]{-1, -1, -1, -1, -1, -1};
        }

        public double score(int[] layout) {
            double score = 0;
            for (int kind : layout) {
                if (kind == 0) {
                    score += 1;
                }
            }
            return score;
        }
    }

    @Test
    void withoutATargetResourceCardsAreLeftOut() {
        Annealer.Result best = Annealer.run(new Bounty(0, 3), 2000, 3, 5L, () -> false, p -> {
        }).get(0);
        assertEquals(0, Annealer.groupCount(new Bounty(0, 3), best.layout()));
    }

    @Test
    void aBountyTargetKeepsEnoughResourceCardsOfAnyKind() {
        Bounty problem = new Bounty(4, 3);
        for (Annealer.Result result : Annealer.run(problem, 2000, 4, 11L, () -> false, p -> {
        })) {
            assertEquals(4, Annealer.groupCount(problem, result.layout()), "exactly the target: more would cost score");
        }
    }

    @Test
    void keepsAsManyAsExistWhenTheTargetCannotBeMet() {
        Bounty problem = new Bounty(5, 2);
        Annealer.Result best = Annealer.run(problem, 2000, 3, 2L, () -> false, p -> {
        }).get(0);
        assertEquals(4, Annealer.groupCount(problem, best.layout()), "both copies of both resource kinds");
    }
}
