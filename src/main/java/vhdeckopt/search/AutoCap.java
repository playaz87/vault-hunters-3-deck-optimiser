package vhdeckopt.search;

/**
 * A cap worked out from the game rather than typed: the game's limit for a
 * stat, the player's total of it from everything worn, and how much of that
 * total the equipped deck gives. The deck being optimized replaces the
 * equipped one, so its share is not counted against it: the deck may add
 * limit - (total - deckShare) before more stops helping.
 */
public record AutoCap(double limit, double total, double deckShare) {
    /** What the deck may add before the game's limit is reached; never below 0. */
    public double left() {
        return Math.max(0.0, this.limit - (this.total - this.deckShare));
    }

    /** What the player's gear and curios give, not counting the equipped deck. */
    public double fromGear() {
        return this.total - this.deckShare;
    }

    /** The cap to score with: a typed cap wins, then an automatic one, else none (NaN). */
    public static double capFor(Double typed, AutoCap auto) {
        if (typed != null) {
            return typed;
        }
        return auto == null ? Double.NaN : auto.left();
    }
}
