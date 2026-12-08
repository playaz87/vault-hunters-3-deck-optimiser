package vhdeckopt.search;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;

/**
 * Simulated annealing with restarts, each finished by a greedy pass that
 * stops when no single move improves the layout. Returns the distinct local
 * optima found, best first.
 *
 * Required cards (Problem.required) are put into every starting layout, in
 * the slots where they cost the least score, and no move may take them out.
 * The group target (Problem.groupMinimum, such as a Bounty core's resource
 * cards) works the same way for any mix of the group's kinds.
 *
 * Each restart is independent, so restarts can run on several threads at once:
 * {@link #restart} runs one, {@link #merge} combines their results. A Problem
 * is used by one thread at a time; give each thread its own.
 */
public final class Annealer {
    public record Result(int[] layout, double score) {
    }

    /** Tiny preference for layouts that need fewer cards moved, to break ties. */
    private static final double CHANGE_PENALTY = 1.0e-6;
    /**
     * Tiny preference for filled slots, larger than CHANGE_PENALTY: an empty
     * slot never beats a card that costs nothing (an arcane card nothing else
     * can replace, say), even though filling it counts as a change. Swapping
     * one card for another that scores the same is still not worth a move.
     */
    private static final double FILL_BONUS = 2.0e-6;

    private final Problem problem;
    private final int slots;
    private final int kinds;
    private final int[] current;
    /** Fewest copies of each kind a layout must hold, capped at how many exist. */
    private final int[] required;
    /** Group cards every layout keeps: groupMinimum, or fewer if that many could not be placed. */
    private int groupTarget;
    private final Random random;
    private final BooleanSupplier cancelled;

    private int[] layout;
    private int[] left;
    private double value;

    private Annealer(Problem problem, long seed, BooleanSupplier cancelled) {
        this.problem = problem;
        this.slots = problem.slotCount();
        this.kinds = problem.kindCount();
        this.current = problem.current().clone();
        this.required = new int[this.kinds];
        for (int kind = 0; kind < this.kinds; kind++) {
            this.required[kind] = Math.max(0, Math.min(problem.required(kind), problem.available(kind)));
        }
        this.random = new Random(seed);
        this.cancelled = cancelled;
    }

    /** How many copies of the kind the layout being worked on holds. */
    private int used(int kind) {
        return this.problem.available(kind) - this.left[kind];
    }

    /**
     * How many required copies a layout is missing: 0 when every required card
     * is in it. Above 0 means some required cards had no slot they may go in.
     */
    public static int missingRequired(Problem problem, int[] layout) {
        int[] used = new int[problem.kindCount()];
        for (int kind : layout) {
            if (kind >= 0) {
                used[kind]++;
            }
        }
        int missing = 0;
        for (int kind = 0; kind < used.length; kind++) {
            int need = Math.min(problem.required(kind), problem.available(kind));
            missing += Math.max(0, need - used[kind]);
        }
        return missing;
    }

    /** Runs every restart one after another on this thread. */
    public static List<Result> run(Problem problem, int iterations, int restarts, long seed,
                                   BooleanSupplier cancelled, DoubleConsumer progress) {
        List<Result> found = new ArrayList<>();
        if (problem.slotCount() == 0) {
            return found;
        }
        for (int r = 0; r < restarts && !cancelled.getAsBoolean(); r++) {
            final int done = r;
            found.add(restart(problem, iterations, r, seed, cancelled, p -> progress.accept((done + p) / restarts)));
        }
        progress.accept(1.0);
        return merge(problem, found);
    }

    /**
     * One restart: restart 0 starts from the deck as it is, the others from a
     * random layout. Returns the layout found with its internal objective (not
     * yet the plain score: pass the results to {@link #merge}).
     */
    public static Result restart(Problem problem, int iterations, int index, long seed,
                                 BooleanSupplier cancelled, DoubleConsumer progress) {
        return restart(problem, iterations, Integer.MAX_VALUE, index, seed, cancelled, progress);
    }

    /**
     * As above, with at most maxSweeps passes of the final clean-up. The
     * clean-up tries every single move (each swap, each card in each slot) and
     * repeats until none helps; on a big deck that costs more than the run
     * itself, so a quick run can stop it after one pass.
     */
    public static Result restart(Problem problem, int iterations, int maxSweeps, int index, long seed,
                                 BooleanSupplier cancelled, DoubleConsumer progress) {
        Annealer annealer = new Annealer(problem, seed + 7919L * index, cancelled);
        if (annealer.slots == 0) {
            return new Result(new int[0], 0.0);
        }
        annealer.start(index == 0 ? annealer.current.clone() : annealer.randomLayout());
        int[] best = annealer.anneal(iterations, done -> progress.accept(0.9 * done));
        annealer.start(best);
        annealer.greedy(maxSweeps);
        progress.accept(1.0);
        return new Result(annealer.layout.clone(), annealer.value);
    }

    /**
     * Combines restart results: drops repeats, puts the best first and replaces
     * the internal objective with the plain score. Calls problem.score, so run
     * it on the thread that owns that problem.
     */
    public static List<Result> merge(Problem problem, List<Result> raw) {
        List<Result> found = new ArrayList<>();
        for (Result result : raw) {
            if (result != null && found.stream().noneMatch(other -> Arrays.equals(other.layout, result.layout))) {
                found.add(result);
            }
        }
        found.sort((a, b) -> Double.compare(b.score, a.score));
        List<Result> out = new ArrayList<>();
        for (Result result : found) {
            out.add(new Result(result.layout, problem.score(result.layout)));
        }
        return out;
    }

    /**
     * How many runs ended on a layout scoring the same as the best one found
     * (within 1e-6). raw: the results of the runs; merged: the same after
     * {@link #merge}, best first. Many runs agreeing means the search is sure.
     */
    public static int agreeing(List<Result> raw, List<Result> merged) {
        if (merged.isEmpty()) {
            return 0;
        }
        double best = merged.get(0).score;
        int agree = 0;
        for (Result run : raw) {
            if (run == null) {
                continue;
            }
            for (Result found : merged) {
                if (Arrays.equals(found.layout, run.layout)) {
                    if (Math.abs(found.score - best) <= 1.0e-6) {
                        agree++;
                    }
                    break;
                }
            }
        }
        return agree;
    }

    /** How many cards of the target group a layout holds. */
    public static int groupCount(Problem problem, int[] layout) {
        int count = 0;
        for (int kind : layout) {
            if (kind >= 0 && problem.inGroup(kind)) {
                count++;
            }
        }
        return count;
    }

    private void start(int[] from) {
        this.layout = from;
        this.left = new int[this.kinds];
        for (int kind = 0; kind < this.kinds; kind++) {
            this.left[kind] = this.problem.available(kind);
        }
        for (int kind : from) {
            if (kind >= 0) {
                this.left[kind]--;
            }
        }
        this.placeRequired();
        this.placeGroup();
        // If not enough group cards fit, the search keeps as many as it managed.
        this.groupTarget = Math.min(this.problem.groupMinimum(), groupCount(this.problem, this.layout));
        this.value = this.objective();
    }

    /**
     * Adds group cards until the layout holds groupMinimum of them, one at a
     * time, each into the slot where it costs the least score. A slot holding
     * a required card that is not spare, or a group card, is never used.
     */
    private void placeGroup() {
        int minimum = this.problem.groupMinimum();
        while (minimum > 0 && groupCount(this.problem, this.layout) < minimum && !this.cancelled.getAsBoolean()) {
            int bestSlot = -1;
            int bestKind = -1;
            double bestValue = Double.NEGATIVE_INFINITY;
            for (int slot = 0; slot < this.slots; slot++) {
                int old = this.layout[slot];
                if (old >= 0 && (this.problem.inGroup(old) || this.used(old) <= this.required[old])) {
                    continue;
                }
                int kind = this.spareGroupKind(slot);
                if (kind < 0) {
                    continue;
                }
                this.replaceUnchecked(slot, kind);
                double next = this.objective();
                this.replaceUnchecked(slot, old);
                if (next > bestValue) {
                    bestValue = next;
                    bestSlot = slot;
                    bestKind = kind;
                }
            }
            if (bestSlot < 0) {
                return;
            }
            this.replaceUnchecked(bestSlot, bestKind);
        }
    }

    /** A group kind with a copy left that may go in this slot (the one with most copies left), or -1. */
    private int spareGroupKind(int slot) {
        int best = -1;
        for (int kind = 0; kind < this.kinds; kind++) {
            if (this.left[kind] > 0 && this.problem.inGroup(kind) && this.problem.allowed(slot, kind)
                && (best < 0 || this.left[kind] > this.left[best])) {
                best = kind;
            }
        }
        return best;
    }

    /**
     * Adds any required copies the layout is missing, one at a time, each into
     * the slot where it costs the least score. A slot holding a required card
     * that is not spare is never used. Copies with no usable slot are skipped.
     */
    private void placeRequired() {
        for (int kind = 0; kind < this.kinds; kind++) {
            while (this.used(kind) < this.required[kind] && !this.cancelled.getAsBoolean()) {
                int bestSlot = -1;
                double bestValue = Double.NEGATIVE_INFINITY;
                for (int slot = 0; slot < this.slots; slot++) {
                    int old = this.layout[slot];
                    if (old == kind || !this.problem.allowed(slot, kind) || old >= 0 && this.used(old) <= this.required[old]) {
                        continue;
                    }
                    this.replaceUnchecked(slot, kind);
                    double next = this.objective();
                    this.replaceUnchecked(slot, old);
                    if (next > bestValue) {
                        bestValue = next;
                        bestSlot = slot;
                    }
                }
                if (bestSlot < 0) {
                    break;
                }
                this.replaceUnchecked(bestSlot, kind);
            }
        }
    }

    private double objective() {
        int changed = 0;
        int filled = 0;
        for (int slot = 0; slot < this.slots; slot++) {
            if (this.layout[slot] != this.current[slot]) {
                changed++;
            }
            if (this.layout[slot] >= 0) {
                filled++;
            }
        }
        return this.problem.score(this.layout) - CHANGE_PENALTY * changed + FILL_BONUS * filled;
    }

    private int[] randomLayout() {
        int[] out = new int[this.slots];
        Arrays.fill(out, -1);
        int[] remaining = new int[this.kinds];
        for (int kind = 0; kind < this.kinds; kind++) {
            remaining[kind] = this.problem.available(kind);
        }
        for (int slot = 0; slot < this.slots; slot++) {
            for (int attempt = 0; attempt < 8 && this.kinds > 0; attempt++) {
                int kind = this.random.nextInt(this.kinds);
                if (remaining[kind] > 0 && this.problem.allowed(slot, kind)) {
                    out[slot] = kind;
                    remaining[kind]--;
                    break;
                }
            }
        }
        return out;
    }

    /** One random move. Returns {slotA, oldA, slotB, oldB} or null if the pick was not legal. */
    private int[] randomMove() {
        int roll = this.random.nextInt(100);
        int a = this.random.nextInt(this.slots);
        if (roll < 45 && this.slots > 1) {
            int b = this.random.nextInt(this.slots);
            return this.swap(a, b) ? new int[]{a, this.layout[b], b, this.layout[a]} : null;
        } else if (roll < 90 && this.kinds > 0) {
            int old = this.layout[a];
            return this.replace(a, this.random.nextInt(this.kinds)) ? new int[]{a, old, -1, -1} : null;
        } else {
            int old = this.layout[a];
            return this.replace(a, -1) ? new int[]{a, old, -1, -1} : null;
        }
    }

    private boolean swap(int a, int b) {
        int ka = this.layout[a];
        int kb = this.layout[b];
        if (a == b || ka == kb) {
            return false;
        }
        if (ka >= 0 && !this.problem.allowed(b, ka) || kb >= 0 && !this.problem.allowed(a, kb)) {
            return false;
        }
        this.layout[a] = kb;
        this.layout[b] = ka;
        return true;
    }

    /**
     * Puts kind (or -1 for empty) into the slot, returning the old card to the
     * pool. Refused if it would leave fewer copies of a required card than needed.
     */
    private boolean replace(int slot, int kind) {
        int old = this.layout[slot];
        if (old == kind) {
            return false;
        }
        if (kind >= 0 && (this.left[kind] <= 0 || !this.problem.allowed(slot, kind))) {
            return false;
        }
        if (old >= 0 && this.used(old) <= this.required[old]) {
            return false;
        }
        if (old >= 0 && this.problem.inGroup(old) && (kind < 0 || !this.problem.inGroup(kind))
            && groupCount(this.problem, this.layout) <= this.groupTarget) {
            return false;
        }
        if (old >= 0) {
            this.left[old]++;
        }
        if (kind >= 0) {
            this.left[kind]--;
        }
        this.layout[slot] = kind;
        return true;
    }

    private void undo(int[] move) {
        if (move[2] >= 0) {
            this.layout[move[0]] = move[1];
            this.layout[move[2]] = move[3];
        } else {
            this.replaceUnchecked(move[0], move[1]);
        }
    }

    private void replaceUnchecked(int slot, int kind) {
        int old = this.layout[slot];
        if (old >= 0) {
            this.left[old]++;
        }
        if (kind >= 0) {
            this.left[kind]--;
        }
        this.layout[slot] = kind;
    }

    private int[] anneal(int iterations, DoubleConsumer progress) {
        // Starting temperature: the typical size of a score change from this layout.
        double sum = 0.0;
        int samples = 0;
        for (int i = 0; i < 60; i++) {
            int[] move = this.randomMove();
            if (move != null) {
                double delta = Math.abs(this.objective() - this.value);
                this.undo(move);
                if (delta > 1.0e-9) {
                    sum += delta;
                    samples++;
                }
            }
        }
        double hot = samples == 0 ? 1.0 : sum / samples;
        double cold = hot * 1.0e-3;

        int[] best = this.layout.clone();
        double bestValue = this.value;
        for (int i = 0; i < iterations; i++) {
            if ((i & 255) == 0) {
                if (this.cancelled.getAsBoolean()) {
                    break;
                }
                progress.accept((double) i / iterations);
            }
            int[] move = this.randomMove();
            if (move == null) {
                continue;
            }
            double temperature = hot * Math.pow(cold / hot, (double) i / iterations);
            double next = this.objective();
            double delta = next - this.value;
            if (delta >= 0.0 || this.random.nextDouble() < Math.exp(delta / temperature)) {
                this.value = next;
                if (next > bestValue) {
                    bestValue = next;
                    best = this.layout.clone();
                }
            } else {
                this.undo(move);
            }
        }
        return best;
    }

    /** Takes any single improving move until none is left. */
    private void greedy(int maxSweeps) {
        boolean improved = true;
        for (int sweep = 0; improved && sweep < maxSweeps && !this.cancelled.getAsBoolean(); sweep++) {
            improved = false;
            for (int a = 0; a < this.slots; a++) {
                for (int b = a + 1; b < this.slots; b++) {
                    if (this.swap(a, b)) {
                        improved |= this.keepIfBetter(new int[]{a, this.layout[b], b, this.layout[a]});
                    }
                }
                for (int kind = -1; kind < this.kinds; kind++) {
                    int old = this.layout[a];
                    if (this.replace(a, kind)) {
                        improved |= this.keepIfBetter(new int[]{a, old, -1, -1});
                    }
                }
                if (this.cancelled.getAsBoolean()) {
                    return;
                }
            }
        }
    }

    private boolean keepIfBetter(int[] move) {
        double next = this.objective();
        if (next > this.value + 1.0e-12) {
            this.value = next;
            return true;
        }
        this.undo(move);
        return false;
    }
}
