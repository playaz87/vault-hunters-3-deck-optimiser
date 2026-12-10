package vhdeckopt.search;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Works out a layout's attribute totals the way Vault's deck code does, from
 * plain arrays: no game objects, no allocation per layout. Built once per
 * deck search (VaultAdapter.Evaluator.fastScorer), then used for every
 * layout the search tries. Plain Java, no game types.
 *
 * Vault's rule for one card entry (CardEntry.getSnapshotAttributes, then
 * CardDeck.getSnapshotAttributes): the modifier's attributes, repeated as
 * often as its scaler counts (1 without a scaler), each value multiplied by
 * the deck's value for that card (1 with no cores) and added to its
 * attribute's total. A scaler is a list of filters; each filter counts the
 * entries of the cards in its slots (around the card, or the whole deck)
 * that pass its tier, colour and group tests, and the counts add up.
 *
 * Adding a value to a stat's total is Vault's too: each stat has its own
 * merge rule (the attribute's comparator). Most just add; for the others a
 * merger is given, and values go into a short list the way Vault keeps them:
 * a new value merges into the first one that takes it, or starts a new one;
 * the total is the list's sum.
 */
public final class FastScorer {
    /** How Vault stores a value; it rounds each multiplied value to that type. */
    public static final byte FLOAT = 0;
    public static final byte DOUBLE = 1;
    public static final byte INT = 2;
    public static final byte LONG = 3;

    /**
     * One filter of a scaler, ready to count.
     *
     * @param around for each slot, the slots this filter looks at from there
     * @param match  for each kind, how many of its entries pass this filter's
     *               tier, colour and group tests (0 if none or the tier fails)
     */
    public record Filter(int[][] around, int[] match) {
    }

    /**
     * One entry of a card.
     *
     * @param attrs   attribute indexes, as in the totals
     * @param values  the modifier's value for each
     * @param types   FLOAT, DOUBLE, INT or LONG for each
     * @param filters the scaler's filters, or null for no scaler (counts as 1)
     */
    public record Entry(int[] attrs, double[] values, byte[] types, Filter[] filters) {
    }

    /** Values a stat with a merger may keep apart before the rest are just added (Vault keeps one or two). */
    private static final int KEPT = 8;

    private final int slots;
    private final int attributes;
    /** Per kind, its entries that give a numeric stat. */
    private final Entry[][] entries;
    /**
     * Per attribute, how Vault merges two values (NaN when it will not, and
     * keeps them apart), or null where it just adds them.
     */
    private final java.util.function.DoubleBinaryOperator[] mergers;
    private final boolean anyMerger;

    public FastScorer(int slots, int attributes, Entry[][] entries) {
        this(slots, attributes, entries, new java.util.function.DoubleBinaryOperator[attributes]);
    }

    public FastScorer(int slots, int attributes, Entry[][] entries, java.util.function.DoubleBinaryOperator[] mergers) {
        this.slots = slots;
        this.attributes = attributes;
        this.entries = entries;
        this.mergers = mergers;
        boolean any = false;
        for (java.util.function.DoubleBinaryOperator merger : mergers) {
            any |= merger != null;
        }
        this.anyMerger = any;
    }

    /** Working space for one thread's totals: the kept values of stats with a merger. */
    public final class Scratch {
        final double[] kept = new double[FastScorer.this.attributes * KEPT];
        final int[] count = new int[FastScorer.this.attributes];
    }

    public Scratch scratch() {
        return new Scratch();
    }

    public int attributeCount() {
        return this.attributes;
    }

    /** The totals for a layout (indexed by slot, a kind or -1), written into out. */
    public void totals(int[] layout, double[] out) {
        this.totals(layout, out, this.anyMerger ? new Scratch() : null);
    }

    /** As above, with this thread's working space (see scratch). */
    public void totals(int[] layout, double[] out, Scratch scratch) {
        Arrays.fill(out, 0.0);
        if (scratch != null) {
            Arrays.fill(scratch.count, 0);
        }
        for (int slot = 0; slot < this.slots; slot++) {
            int kind = layout[slot];
            if (kind < 0) {
                continue;
            }
            for (Entry entry : this.entries[kind]) {
                int times;
                if (entry.filters == null) {
                    times = 1;
                } else {
                    times = 0;
                    for (Filter filter : entry.filters) {
                        for (int other : filter.around[slot]) {
                            int otherKind = layout[other];
                            if (otherKind >= 0) {
                                times += filter.match[otherKind];
                            }
                        }
                    }
                }
                if (times == 0) {
                    continue;
                }
                for (int i = 0; i < entry.attrs.length; i++) {
                    int a = entry.attrs[i];
                    double value = applied(entry.values[i], entry.types[i], 1.0F);
                    java.util.function.DoubleBinaryOperator merger = this.mergers[a];
                    if (merger == null) {
                        out[a] += times * value;
                    } else {
                        // Vault merges each repeat on its own: with a rule other than adding, times x value is not the same.
                        for (int n = 0; n < times; n++) {
                            this.merge(a, value, merger, out, scratch);
                        }
                    }
                }
            }
        }
        if (this.anyMerger) {
            for (int a = 0; a < this.attributes; a++) {
                for (int i = 0; i < scratch.count[a]; i++) {
                    out[a] += scratch.kept[a * KEPT + i];
                }
            }
        }
    }

    /**
     * For the check's report: what the card in this slot adds to a stat, as
     * {times counted, value each} per entry giving that stat (times is 1
     * without a scaler). Empty if the slot is empty or gives none of it.
     */
    public List<double[]> explain(int[] layout, int slot, int attribute) {
        List<double[]> out = new ArrayList<>();
        int kind = layout[slot];
        if (kind < 0) {
            return out;
        }
        for (Entry entry : this.entries[kind]) {
            for (int i = 0; i < entry.attrs.length; i++) {
                if (entry.attrs[i] != attribute) {
                    continue;
                }
                int times = 1;
                if (entry.filters != null) {
                    times = 0;
                    for (Filter filter : entry.filters) {
                        for (int other : filter.around[slot]) {
                            if (layout[other] >= 0) {
                                times += filter.match[layout[other]];
                            }
                        }
                    }
                }
                out.add(new double[]{times, applied(entry.values[i], entry.types[i], 1.0F)});
            }
        }
        return out;
    }

    /**
     * For the check's report: the slots the card in this slot counts for a
     * stat, each as {filter number, other slot, entries counted there}.
     */
    public List<int[]> counted(int[] layout, int slot, int attribute) {
        List<int[]> out = new ArrayList<>();
        int kind = layout[slot];
        if (kind < 0) {
            return out;
        }
        for (Entry entry : this.entries[kind]) {
            boolean gives = false;
            for (int a : entry.attrs) {
                gives |= a == attribute;
            }
            if (!gives || entry.filters == null) {
                continue;
            }
            for (int f = 0; f < entry.filters.length; f++) {
                Filter filter = entry.filters[f];
                for (int other : filter.around[slot]) {
                    if (layout[other] >= 0 && filter.match[layout[other]] > 0) {
                        out.add(new int[]{f, other, filter.match[layout[other]]});
                    }
                }
            }
        }
        return out;
    }

    /** Whether this stat merges by Vault's own rule rather than by adding. */
    public boolean hasMerger(int attribute) {
        return this.mergers[attribute] != null;
    }

    /** Adds a value to a stat with a merger, as Vault does: into the first kept value that takes it, else kept apart. */
    private void merge(int a, double value, java.util.function.DoubleBinaryOperator merger, double[] out, Scratch scratch) {
        int base = a * KEPT;
        for (int i = 0; i < scratch.count[a]; i++) {
            double merged = merger.applyAsDouble(scratch.kept[base + i], value);
            if (!Double.isNaN(merged)) {
                scratch.kept[base + i] = merged;
                return;
            }
        }
        if (scratch.count[a] < KEPT) {
            scratch.kept[base + scratch.count[a]++] = value;
        } else {
            out[a] += value;
        }
    }

    /** A value multiplied as Vault does it (in float), then rounded to its type. */
    static double applied(double value, byte type, float multiplier) {
        switch (type) {
            case FLOAT:
                return (float) value * multiplier;
            case INT:
                return (int) ((float) value * multiplier);
            case LONG:
                return (long) ((float) value * multiplier);
            default:
                return value * multiplier;
        }
    }

    /** A Problem scoring with this, for one search thread (the totals array is reused). */
    public Problem problem(Problem shape, Scoring scoring) {
        double[] totals = new double[this.attributes];
        Scratch scratch = this.anyMerger ? new Scratch() : null;
        return new Problem() {
            public int slotCount() {
                return shape.slotCount();
            }

            public int kindCount() {
                return shape.kindCount();
            }

            public int available(int kind) {
                return shape.available(kind);
            }

            public boolean allowed(int slot, int kind) {
                return shape.allowed(slot, kind);
            }

            public int required(int kind) {
                return shape.required(kind);
            }

            public int groupMinimum() {
                return shape.groupMinimum();
            }

            public boolean inGroup(int kind) {
                return shape.inGroup(kind);
            }

            public int[] current() {
                return shape.current();
            }

            public double score(int[] layout) {
                FastScorer.this.totals(layout, totals, scratch);
                return scoring.score(totals);
            }
        };
    }
}
