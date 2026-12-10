package vhdeckopt.search;

import java.util.Arrays;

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

    private final int slots;
    private final int attributes;
    /** Per kind, its entries that give a numeric stat. */
    private final Entry[][] entries;

    public FastScorer(int slots, int attributes, Entry[][] entries) {
        this.slots = slots;
        this.attributes = attributes;
        this.entries = entries;
    }

    public int attributeCount() {
        return this.attributes;
    }

    /** The totals for a layout (indexed by slot, a kind or -1), written into out. */
    public void totals(int[] layout, double[] out) {
        Arrays.fill(out, 0.0);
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
                    out[entry.attrs[i]] += times * applied(entry.values[i], entry.types[i], 1.0F);
                }
            }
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
                FastScorer.this.totals(layout, totals);
                return scoring.score(totals);
            }
        };
    }
}
