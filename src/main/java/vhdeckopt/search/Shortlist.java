package vhdeckopt.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Picks which search results are worth showing. A layout is only listed if
 * it beats the deck as it is. Layouts that score the same as one already
 * listed (a mirror image of it, or the same cards in another order) are
 * hidden, keeping the one that needs the fewest cards moved.
 */
public final class Shortlist {
    /** Scores closer than this count as equal. */
    public static final double EPSILON = 1.0e-6;

    public record Entry<T>(T item, double score, int changes) {
    }

    /**
     * better: the layouts to show, best first. hiddenTies: layouts left out
     * because they score the same as the deck as it is or as a listed one.
     */
    public record Outcome<T>(List<T> better, int hiddenTies) {
        public boolean currentIsBest() {
            return this.better.isEmpty();
        }
    }

    private Shortlist() {
    }

    public static <T> Outcome<T> of(double currentScore, List<Entry<T>> found, int max) {
        List<Entry<T>> sorted = new ArrayList<>(found);
        sorted.sort(Comparator.<Entry<T>>comparingDouble(e -> -e.score()).thenComparingInt(Entry::changes));
        List<Entry<T>> kept = new ArrayList<>();
        int ties = 0;
        for (Entry<T> entry : sorted) {
            if (entry.changes() == 0) {
                continue; // the deck as it is
            }
            if (entry.score() <= currentScore + EPSILON) {
                if (entry.score() >= currentScore - EPSILON) {
                    ties++;
                }
                continue;
            }
            if (kept.stream().anyMatch(k -> Math.abs(k.score() - entry.score()) <= EPSILON)) {
                ties++;
                continue;
            }
            if (kept.size() < max) {
                kept.add(entry);
            }
        }
        List<T> items = new ArrayList<>();
        for (Entry<T> entry : kept) {
            items.add(entry.item());
        }
        return new Outcome<>(items, ties);
    }
}
