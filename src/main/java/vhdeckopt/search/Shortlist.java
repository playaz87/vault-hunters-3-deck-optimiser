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

    /** better as in Outcome; worse: the closest layouts below the deck as it is, best first. */
    public record Filled<T>(List<T> better, List<T> worse, int hiddenTies) {
    }

    private Shortlist() {
    }

    /**
     * Always count layouts when there are that many: those that beat the deck
     * first (as of gives them), then the closest ones below it. The deck itself
     * and layouts scoring the same as it or as a listed one stay hidden.
     */
    public static <T> Filled<T> fill(double currentScore, List<Entry<T>> found, int count) {
        Outcome<T> outcome = of(currentScore, found, count);
        List<Entry<T>> sorted = new ArrayList<>(found);
        sorted.sort(Comparator.<Entry<T>>comparingDouble(e -> -e.score()).thenComparingInt(Entry::changes));
        List<Double> listed = new ArrayList<>();
        List<T> worse = new ArrayList<>();
        for (Entry<T> entry : sorted) {
            if (outcome.better().size() + worse.size() >= count) {
                break;
            }
            if (entry.changes() == 0 || entry.score() >= currentScore - EPSILON) {
                continue; // the deck as it is, one as good as it (listed, or a tie), or better (listed)
            }
            if (listed.stream().anyMatch(score -> Math.abs(score - entry.score()) <= EPSILON)) {
                continue;
            }
            listed.add(entry.score());
            worse.add(entry.item());
        }
        return new Filled<>(outcome.better(), worse, outcome.hiddenTies());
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
