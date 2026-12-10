package vhdeckopt.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleConsumer;
import vhdeckopt.Weights;
import vhdeckopt.search.Annealer;
import vhdeckopt.search.AutoCap;
import vhdeckopt.search.Problem;
import vhdeckopt.search.Scoring;
import vhdeckopt.vault.VaultAdapter;

/**
 * Searches every deck on offer in the background and keeps the results, so
 * switching decks is instant once a deck has been searched.
 *
 * Order of work, whatever is picked first always jumping the queue:
 *  1. the full search of the deck on screen (the focus): when it needs a
 *     thread and none is free, runs on other decks stop and go back in the
 *     queue, to start over later;
 *  2. a quick pass over every deck (one short run each), for rough numbers;
 *  3. full searches of the player's own decks (not previews or core trials),
 *     or of every deck when made with fullForAll (the Best column).
 * Otherwise previews and core trials get a full search once they are picked.
 *
 * The unit of work is one restart of one deck, so a full search spreads over
 * all the threads. Each thread scores on its own Evaluator (Vault's scoring is
 * not thread-safe); evaluators are made on the client thread and lent out.
 *
 * Changing weights, caps or required cards calls {@link #restart}: results
 * are thrown away and everything is queued again.
 */
final class SearchQueue {
    /** One deck on offer, in the order of the deck picker. */
    static final class Deck {
        final int index;
        final VaultAdapter.DeckChoice choice;
        VaultAdapter.DeckProblem problem;
        /** For drawing on the client thread only. */
        VaultAdapter.Evaluator viewEvaluator;
        String captureError;

        // Set on the client thread when (re)queued; read by the search threads.
        volatile Scoring scoring;
        volatile int[] required;
        /** Resource cards to keep for a Bounty core, 0 for none or when the target is off. */
        volatile int resourceMinimum;
        /** The deck as it is holds every required card and meets the Bounty target. */
        volatile boolean currentMeetsTargets = true;
        volatile double currentScore;

        // Guarded by the queue.
        private final Deque<VaultAdapter.Evaluator> free = new ArrayDeque<>();
        private int evaluators;
        private boolean quickAssigned;
        private int fullAssigned;
        /** Runs of the full search that gave way to the focus, to run again. */
        private final Deque<Integer> retry = new ArrayDeque<>();
        private int fullDone;
        private final List<Annealer.Result> fullRaw = new ArrayList<>();
        private double[] fullParts = new double[0];
        private long fullStart;
        /** Thread time of the full search's runs that counted, and of runs stopped and run again (for the Best log). */
        private long fullWork;
        private long fullWasted;

        volatile List<Annealer.Result> quick;
        volatile List<Annealer.Result> full;
        volatile long quickNanos;
        volatile long fullNanos;
        /** Runs of the full search that ended on the best score, out of fullRuns. */
        volatile int fullAgree;
        volatile int fullRuns;
        /** Results of this search generation; bumped when results change, so the panel knows to redraw. */
        volatile int version;

        /**
         * A deck searched in the background (a core mix Best is trying): only
         * once everything else is done, not counted in the progress, and only
         * a quick pass until it is picked for a full search (or looked at).
         */
        volatile boolean background;
        volatile boolean quickOnly;
        /** How far the running quick pass has got, 0 to 1. */
        volatile double quickPart;

        /**
         * The fast scorer for this deck (built when the deck is read), or null
         * when it is off or cannot do this deck (fastWhy says why).
         */
        volatile vhdeckopt.search.FastScorer fast;
        volatile String fastWhy = "";
        /** FAST_UNCHECKED until a search thread has checked it against Vault, then FAST_OK or FAST_FAILED. */
        volatile int fastState = FAST_UNCHECKED;
        final Object fastLock = new Object();

        /**
         * A deeper search once the full one is done, for a deck you are looking
         * at (in the preview or the Active box): as many runs again, each with
         * REFINE_STEPS times the steps. Its results join the full search's.
         */
        volatile boolean refineWanted;
        volatile boolean refined;
        private int refineAssigned;
        private int refineDone;
        private final Deque<Integer> refineRetry = new ArrayDeque<>();
        private final List<Annealer.Result> refineRaw = new ArrayList<>();
        private double[] refineParts = new double[0];

        /** Whether a deeper search is wanted and not finished yet (its full search may still be running). */
        boolean refining() {
            return this.refineWanted && !this.refined && this.captureError == null;
        }

        /** How far the deeper search has got, 0 to 1. */
        synchronized double refineProgress() {
            double sum = 0.0;
            for (double part : this.refineParts) {
                sum += part;
            }
            return this.refineParts.length == 0 ? 0.0 : sum / this.refineParts.length;
        }

        /** Whether this deck's searches score with the fast scorer. */
        boolean usesFast() {
            return this.fast != null && this.fastState == FAST_OK;
        }

        Deck(int index, VaultAdapter.DeckChoice choice) {
            this.index = index;
            this.choice = choice;
        }

        boolean captured() {
            return this.problem != null;
        }

        /** Real decks get a full search without being picked. */
        boolean own() {
            return !this.choice.isPreview() && !this.choice.isCoreTrial();
        }

        /** How far the full search has got, 0 to 1. */
        synchronized double fullProgress() {
            if (this.full != null) {
                return 1.0;
            }
            double sum = 0.0;
            for (double part : this.fullParts) {
                sum += part;
            }
            return this.fullParts.length == 0 ? 0.0 : sum / this.fullParts.length;
        }

        synchronized boolean fullRunning() {
            return this.full == null && this.fullAssigned > 0;
        }

        /** Whether the quick pass is running now (picked up by a search thread, not done). */
        boolean quickRunning() {
            return this.quickAssigned && this.quick == null;
        }

        /** The best results so far: the full search's if done, else the quick pass's, else none. */
        List<Annealer.Result> best() {
            List<Annealer.Result> full = this.full;
            return full != null ? full : this.quick;
        }
    }

    private record Unit(Deck deck, boolean full, int restart, VaultAdapter.Evaluator evaluator, Problem problem, int generation,
                        boolean refine) {
    }

    /** A refining run's steps, as a multiple of a full search run's. */
    private static final int REFINE_STEPS = 3;

    static final int FAST_UNCHECKED = 0;
    static final int FAST_OK = 1;
    static final int FAST_FAILED = 2;
    /**
     * Random layouts the fast scorer is checked on per deck in a real search
     * (the speed tests use 2000): a few hundredths of a second of Vault's time.
     * The layouts each run ends on are checked too (see run).
     */
    private static final int FAST_CHECK_LAYOUTS = 300;

    /**
     * Set while the dev speed tests run: every queue's search threads stop
     * their runs (to run again later) and take no new work, so the timings are
     * fair. Queues made while it is set wait too.
     */
    private static volatile boolean held;
    /** Runs going on in every queue, to know when holding has taken effect. */
    private static final java.util.concurrent.atomic.AtomicInteger RUNNING = new java.util.concurrent.atomic.AtomicInteger();

    /** Holds or releases every queue's search threads (see held). Waiting threads look again within 200 ms. */
    static void hold(boolean on) {
        held = on;
    }

    /** Runs going on now, in every queue. */
    static int runningEverywhere() {
        return RUNNING.get();
    }

    private final List<Deck> decks = new ArrayList<>();
    private final List<VaultAdapter.DeckChoice> choices;
    private final List<VaultAdapter.Sourced> spare;
    /** Caps worked out from the game, by attribute key. */
    private final Map<String, AutoCap> autoCaps;
    private final List<Thread> threads = new ArrayList<>();
    private final int iterations;
    private final int restarts;
    private final int quickIterations;
    /** Build and use the fast scorer (Weights.fastScorer), and the steps multiplier with it. */
    private final boolean useFast;
    private final int fastSteps;
    private final boolean useOtherDecks;
    /** Every deck gets a full search without being picked, previews too (the Best column's squares). */
    private final boolean fullForAll;
    /** Weighted stats only: required cards and the Bounty resource-card target are ignored (the Best column). */
    private final boolean statsOnly;
    /** Extra cards for previews only: the cards in your own deck, which you would move into the new one. */
    private List<VaultAdapter.Sourced> previewCards = List.of();
    /** Your decks, for cards from your other decks; null to use the decks searched. */
    private List<VaultAdapter.DeckChoice> otherDecks;
    private final long seed = System.nanoTime();

    private volatile int generation;
    private volatile int focus;
    /** How many runs on other decks should give way now, so the focus gets threads (set under the queue's lock). */
    private final java.util.concurrent.atomic.AtomicInteger yieldSlots = new java.util.concurrent.atomic.AtomicInteger();
    /** Threads that stopped for the focus and have not yet taken new work: they count as on their way to it. */
    private final java.util.concurrent.atomic.AtomicInteger onTheirWay = new java.util.concurrent.atomic.AtomicInteger();
    private boolean closed;
    private int nextCapture;
    private long quickStart;
    private volatile long quickPassNanos;
    /** Client-thread time spent reading decks, in total. */
    private volatile long captureNanos;
    /** Every finished search goes to the Best log (BestLog); set for Best's queue only. */
    private volatile boolean logged;
    /** When begin() ran, as a clock time: groups the log's lines by queue. */
    private String session = "";

    SearchQueue(List<VaultAdapter.DeckChoice> choices, List<VaultAdapter.Sourced> spare, Map<String, AutoCap> autoCaps, Weights weights) {
        this(choices, spare, autoCaps, weights, false, false);
    }

    /**
     * As above. With fullForAll, every deck gets a full search after the quick
     * pass, not just your own; with statsOnly, required cards and the Bounty
     * target are left out of every search.
     */
    SearchQueue(List<VaultAdapter.DeckChoice> choices, List<VaultAdapter.Sourced> spare, Map<String, AutoCap> autoCaps, Weights weights,
                boolean fullForAll, boolean statsOnly) {
        this.fullForAll = fullForAll;
        this.statsOnly = statsOnly;
        this.choices = choices;
        this.spare = spare;
        this.autoCaps = autoCaps;
        this.iterations = weights.iterations;
        this.restarts = weights.restartCount();
        this.quickIterations = weights.quickIterations;
        this.useFast = weights.fastScorer;
        this.fastSteps = weights.fastSteps;
        this.useOtherDecks = weights.useOtherDecks;
        for (int i = 0; i < choices.size(); i++) {
            this.decks.add(new Deck(i, choices.get(i)));
        }
        int count = weights.threadCount();
        for (int i = 0; i < count; i++) {
            Thread thread = new Thread(this::work, "vhdeckoptimizer-search-" + (i + 1));
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            this.threads.add(thread);
        }
    }

    int threadCount() {
        return this.threads.size();
    }

    /** Writes every finished search to the Best log. Call before begin(). */
    void logToBestLog() {
        this.logged = true;
    }

    /** Seconds since begin(), for the Best log. */
    double sinceBegin() {
        return (System.nanoTime() - this.quickStart) / 1.0e9;
    }

    String session() {
        return this.session;
    }

    /** What a deck is, for the Best log. */
    static String what(Deck deck) {
        VaultAdapter.DeckChoice choice = deck.choice;
        if (choice.isCoreTrial()) {
            return "your deck + cores";
        }
        if (!choice.isPreview()) {
            return "your deck";
        }
        if (choice.cores() == null || choice.cores().isEmpty()) {
            return "deck type";
        }
        return deck.background ? "core mix" : "gold deck";
    }

    private void logSearch(Deck deck, boolean full, double wallMs, double workMs, double wastedMs, List<Annealer.Result> results,
                           int agreed) {
        this.logSearch(deck, full, wallMs, workMs, wastedMs, results, agreed, full ? "full" : "quick");
    }

    private void logSearch(Deck deck, boolean full, double wallMs, double workMs, double wastedMs, List<Annealer.Result> results,
                           int agreed, String search) {
        if (!this.logged || deck.problem == null) {
            return;
        }
        int cores = deck.choice.cores() == null ? 0 : deck.choice.cores().size();
        BestLog.add(new BestLog.Entry(this.session, this.sinceBegin(), search, what(deck), deck.choice.label(),
            deck.problem.slotCount(), deck.problem.kindCount(), cores, full ? this.restarts : 1,
            full ? this.iterations : this.quickIterations, wallMs, workMs, wastedMs,
            results == null || results.isEmpty() ? Double.NaN : results.get(0).score(), agreed, this.threads.size(), 0,
            deck.usesFast() ? "fast x" + this.fastSteps : "vault" + (deck.fastWhy.isEmpty() ? "" : ": " + deck.fastWhy)));
    }

    /** Runs per full search. */
    int runCount() {
        return this.restarts;
    }

    /** Steps per run of the full search. */
    int iterations() {
        return this.iterations;
    }

    List<Deck> decks() {
        return this.decks;
    }

    Deck deck(int index) {
        return this.decks.get(index);
    }

    /** Starts the search threads. Call once, after the first deck has been captured. */
    void begin() {
        this.quickStart = System.nanoTime();
        this.session = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
        for (Thread thread : this.threads) {
            thread.start();
        }
    }

    void close() {
        synchronized (this) {
            this.closed = true;
            this.generation++;
            this.notifyAll();
        }
    }

    // ---- Client thread ----

    /**
     * Reads one deck (its slots, cards and the spare cards) and queues it.
     * Client thread only: it reads item stacks and the player's inventory.
     */
    void capture(Deck deck, Weights weights) {
        if (deck.captured() || deck.captureError != null) {
            return;
        }
        long started = System.nanoTime();
        try {
            List<VaultAdapter.Sourced> pool = this.spare;
            boolean otherDecks = this.useOtherDecks;
            if (deck.choice.isPreview() && !this.previewCards.isEmpty()) {
                pool = new ArrayList<>(this.spare);
                pool.addAll(this.previewCards);
                // The previews already have every deck's cards.
                otherDecks = false;
            }
            VaultAdapter.DeckProblem problem = VaultAdapter.capture(deck.choice, this.otherDecks != null ? this.otherDecks : this.choices,
                pool, otherDecks);
            if (problem == null) {
                deck.captureError = "Could not read that deck.";
                return;
            }
            deck.viewEvaluator = problem.newEvaluator();
            if (this.useFast) {
                // Built here (it reads the cards through Vault's code: client thread), checked on a search thread.
                StringBuilder why = new StringBuilder();
                deck.fast = problem.newEvaluator().fastScorer(why);
                deck.fastWhy = deck.fast == null ? why.toString() : "";
            } else {
                deck.fastWhy = "fast scorer off";
            }
            deck.problem = problem;
            this.prepare(deck, weights);
            synchronized (this) {
                this.addEvaluators(deck, this.searchedInFull(deck) || deck.index == this.focus ? this.fullWorkers() : 1);
                this.updateYield();
                this.notifyAll();
            }
        } catch (RuntimeException e) {
            deck.captureError = "Could not read the deck: " + e;
        } finally {
            this.captureNanos += System.nanoTime() - started;
        }
    }

    /** Client-thread time spent reading decks so far. */
    long captureNanos() {
        return this.captureNanos;
    }

    /** Captures decks not yet read, for up to budgetNanos. Returns true while some are left. */
    boolean captureSome(Weights weights, long budgetNanos) {
        long until = System.nanoTime() + budgetNanos;
        while (this.nextCapture < this.decks.size() && System.nanoTime() < until) {
            this.capture(this.decks.get(this.nextCapture++), weights);
        }
        return this.nextCapture < this.decks.size();
    }

    /** Makes this deck the one on screen: its full search goes first, and other runs give way to it. */
    void focus(int index, Weights weights) {
        Deck deck = this.decks.get(index);
        this.capture(deck, weights);
        synchronized (this) {
            this.focus = index;
            // Looked at: no longer a background deck, and it gets its full search.
            deck.background = false;
            deck.quickOnly = false;
            if (deck.captured()) {
                this.addEvaluators(deck, this.fullWorkers());
            }
            this.updateYield();
            this.notifyAll();
        }
    }

    /**
     * Adds a deck to search while the queue runs (a deck type with cores picked
     * in Best). Client thread. Returns its index; it is read and searched like
     * the rest (make it the focus to have it searched first).
     */
    int add(VaultAdapter.DeckChoice choice) {
        synchronized (this) {
            int index = this.decks.size();
            this.decks.add(new Deck(index, choice));
            return index;
        }
    }

    /** As add, for a deck searched in the background: a quick pass only, after everything else (see wantFull). */
    int addBackground(VaultAdapter.DeckChoice choice) {
        synchronized (this) {
            int index = this.add(choice);
            Deck deck = this.decks.get(index);
            deck.background = true;
            deck.quickOnly = true;
            return index;
        }
    }

    /** A background deck gets its full search too (still after everything else). */
    void wantFull(int index, Weights weights) {
        Deck deck = this.decks.get(index);
        this.capture(deck, weights);
        synchronized (this) {
            deck.quickOnly = false;
            if (deck.captured()) {
                this.addEvaluators(deck, this.fullWorkers());
            }
            this.notifyAll();
        }
    }

    /** The number of background decks, those with a quick pass, and those with a full search wanted and done. */
    int[] backgroundCounts() {
        int[] n = new int[4];
        for (Deck deck : this.decks) {
            if (deck.background) {
                n[0]++;
                n[1] += deck.quick != null ? 1 : 0;
                n[2] += deck.quickOnly ? 0 : 1;
                n[3] += !deck.quickOnly && deck.full != null ? 1 : 0;
            }
        }
        return n;
    }

    /** Whether your decks' own searches may use cards from your other decks (fixed when the queue was made). */
    boolean usesOtherDecks() {
        return this.useOtherDecks;
    }

    /** The deck on screen, whose full search goes first. */
    int focusIndex() {
        return this.focus;
    }

    /**
     * Takes over the finished results of the same deck from an earlier queue
     * (call before begin), so it is not searched again. Only a deck whose
     * quick and full searches are both done; anything else is searched as usual.
     */
    void adopt(int index, Deck old) {
        Deck deck = this.decks.get(index);
        if (old.problem == null || old.quick == null || (old.full == null && !old.quickOnly) || deck.captured()) {
            return;
        }
        synchronized (this) {
            deck.background = old.background;
            deck.quickOnly = old.quickOnly;
            deck.problem = old.problem;
            deck.viewEvaluator = old.viewEvaluator;
            deck.scoring = old.scoring;
            deck.required = old.required;
            deck.resourceMinimum = old.resourceMinimum;
            deck.currentMeetsTargets = old.currentMeetsTargets;
            deck.currentScore = old.currentScore;
            deck.quick = old.quick;
            deck.full = old.full;
            deck.quickNanos = old.quickNanos;
            deck.fullNanos = old.fullNanos;
            deck.fullAgree = old.fullAgree;
            deck.fullRuns = old.fullRuns;
            // A deeper search already done comes along; one not done is started again if still wanted.
            deck.refineWanted = old.refineWanted;
            deck.refined = old.refined;
            deck.quickAssigned = true;
            deck.fullAssigned = old.full != null ? this.restarts : 0;
            deck.fullDone = old.full != null ? this.restarts : 0;
            deck.version = old.version + 1;
        }
    }

    /** Settings changed: drop every result and search everything again. */
    void restart(Weights weights) {
        synchronized (this) {
            this.generation++;
            for (Deck deck : this.decks) {
                deck.quickAssigned = false;
                deck.quickPart = 0.0;
                deck.fullAssigned = 0;
                deck.fullDone = 0;
                deck.retry.clear();
                deck.fullRaw.clear();
                deck.fullParts = new double[0];
                deck.quick = null;
                deck.full = null;
                deck.refined = false;
                deck.refineAssigned = 0;
                deck.refineDone = 0;
                deck.refineRetry.clear();
                deck.refineRaw.clear();
                deck.refineParts = new double[0];
                deck.version++;
            }
            this.quickStart = System.nanoTime();
            this.quickPassNanos = 0;
        }
        for (Deck deck : this.decks) {
            if (deck.captured()) {
                this.prepare(deck, weights);
            }
        }
        synchronized (this) {
            // A deck taken over from an earlier queue has no evaluators of its own yet.
            for (Deck deck : this.decks) {
                if (deck.captured()) {
                    this.addEvaluators(deck, this.searchedInFull(deck) || deck.index == this.focus ? this.fullWorkers() : 1);
                }
            }
            this.updateYield();
            this.notifyAll();
        }
    }

    /**
     * Guarded by the queue. How many runs on other decks should stop now: as
     * many as the focus has runs waiting that it has evaluators free for.
     */
    private void updateYield() {
        Deck focused = this.decks.get(this.focus);
        int waiting = 0;
        if (focused.captured() && focused.full == null) {
            waiting = Math.max(0, this.restarts - focused.fullAssigned) + focused.retry.size();
            waiting = Math.min(waiting, focused.free.size());
        }
        this.yieldSlots.set(Math.max(0, waiting - this.onTheirWay.get()));
    }

    /** A search thread asks whether its run should give way to the focus; true claims one of the places. */
    private boolean giveWay(Unit unit) {
        if (unit.deck.index != this.focus && this.yieldSlots.get() > 0 && this.yieldSlots.getAndDecrement() > 0) {
            this.onTheirWay.incrementAndGet();
            return true;
        }
        return false;
    }

    /** Builds a deck's scoring and required counts from the settings, and scores it as it is. */
    private void prepare(Deck deck, Weights weights) {
        List<String> keys = deck.problem.attributeKeys();
        double[] w = new double[keys.size()];
        double[] caps = new double[keys.size()];
        for (int i = 0; i < keys.size(); i++) {
            // Stats that are not numbers (an ability's level) are not scored.
            w[i] = deck.problem.isNumeric(i) ? weights.get(keys.get(i)) : 0.0;
            caps[i] = AutoCap.capFor(weights.cap(keys.get(i)), this.autoCaps.get(keys.get(i)));
        }
        Scoring scoring = new Scoring(w, deck.problem.norms(), caps);
        int[] required = new int[deck.problem.kindCount()];
        for (Map.Entry<String, Integer> entry : this.statsOnly ? Map.<String, Integer>of().entrySet() : RequiredCards.all().entrySet()) {
            int kind = deck.problem.kindOf(entry.getKey());
            if (kind >= 0) {
                required[kind] = Math.min(entry.getValue(), deck.problem.available(kind));
            }
        }
        deck.scoring = scoring;
        deck.required = required;
        deck.resourceMinimum = weights.aimForBounty && !this.statsOnly ? deck.problem.resourceMinimum() : 0;
        deck.currentMeetsTargets = meetsTargets(problem(deck), deck.problem.current());
        deck.currentScore = scoring.score(deck.viewEvaluator.totals(deck.problem.current()));
    }

    /** Every deck you have, for "cards from my other decks" when only some are searched (call before begin). */
    void otherDecks(List<VaultAdapter.DeckChoice> decks) {
        this.otherDecks = List.copyOf(decks);
    }

    /** Cards offered to previews only (call before begin). */
    void previewCards(List<VaultAdapter.Sourced> cards) {
        this.previewCards = List.copyOf(cards);
    }

    /** Whether this deck gets a full search without being picked. */
    private boolean searchedInFull(Deck deck) {
        return (this.fullForAll || deck.own()) && !deck.quickOnly;
    }

    /** Decks that have finished their full search. */
    int fullDoneCount() {
        int n = 0;
        for (Deck deck : this.decks) {
            if (deck.full != null && !deck.background) {
                n++;
            }
        }
        return n;
    }

    private int fullWorkers() {
        return Math.max(1, Math.min(this.restarts, this.threads.size()));
    }

    /** Guarded by the queue. Evaluators are made here, on the client thread. */
    private void addEvaluators(Deck deck, int wanted) {
        while (deck.evaluators < wanted) {
            deck.free.add(deck.problem.newEvaluator());
            deck.evaluators++;
        }
    }

    /**
     * Whether a layout holds every required card and the Bounty target's
     * resource cards. When the deck as it is does not, a layout that does is
     * worth showing even if it scores less.
     */
    static boolean meetsTargets(Problem problem, int[] layout) {
        return Annealer.missingRequired(problem, layout) == 0 && Annealer.groupCount(problem, layout) >= problem.groupMinimum();
    }

    /** A Problem that scores this deck as its searches do, on this evaluator (for the speed tests). */
    static Problem searchProblem(Deck deck, VaultAdapter.Evaluator evaluator) {
        return problem(deck.problem, evaluator, deck.scoring, deck.required, deck.resourceMinimum);
    }

    /** A Problem the panel can check required cards against (it never scores). */
    static Problem problem(Deck deck) {
        return problem(deck.problem, null, deck.scoring, deck.required, deck.resourceMinimum);
    }

    private static Problem problem(VaultAdapter.DeckProblem deck, VaultAdapter.Evaluator evaluator, Scoring scoring, int[] required,
                                   int resourceMinimum) {
        return new Problem() {
            public int slotCount() {
                return deck.slotCount();
            }

            public int kindCount() {
                return deck.kindCount();
            }

            public int available(int kind) {
                return deck.available(kind);
            }

            public boolean allowed(int slot, int kind) {
                return deck.allowed(slot, kind);
            }

            public int required(int kind) {
                return required[kind];
            }

            public int groupMinimum() {
                return resourceMinimum;
            }

            public boolean inGroup(int kind) {
                return deck.isResource(kind);
            }

            public int[] current() {
                return deck.current();
            }

            public double score(int[] layout) {
                return scoring.score(evaluator.totals(layout));
            }
        };
    }

    // ---- Progress, for the panel ----

    int capturedCount() {
        int n = 0;
        for (Deck deck : this.decks) {
            if (deck.captured()) {
                n++;
            }
        }
        return n;
    }

    int quickDoneCount() {
        int n = 0;
        for (Deck deck : this.decks) {
            if (deck.quick != null && !deck.background) {
                n++;
            }
        }
        return n;
    }

    int ownCount() {
        int n = 0;
        for (Deck deck : this.decks) {
            if (deck.own()) {
                n++;
            }
        }
        return n;
    }

    int ownFullDoneCount() {
        int n = 0;
        for (Deck deck : this.decks) {
            if (deck.own() && deck.full != null) {
                n++;
            }
        }
        return n;
    }

    /** How long the quick pass over every deck took, or how long it has been running. */
    long quickPassNanos() {
        long done = this.quickPassNanos;
        return done > 0 ? done : System.nanoTime() - this.quickStart;
    }

    boolean quickPassDone() {
        return this.quickPassNanos > 0;
    }

    // ---- Search threads ----

    private void work() {
        boolean gaveWay = false;
        while (true) {
            Unit unit;
            synchronized (this) {
                if (gaveWay) {
                    // Here now: no longer on the way.
                    this.onTheirWay.decrementAndGet();
                    gaveWay = false;
                }
                unit = this.next();
                this.updateYield();
                while (unit == null && !this.closed) {
                    try {
                        // While held, nothing wakes the threads when it ends: look again now and then.
                        this.wait(held ? 200L : 0L);
                    } catch (InterruptedException e) {
                        return;
                    }
                    unit = this.next();
                    this.updateYield();
                }
                if (this.closed) {
                    return;
                }
                RUNNING.incrementAndGet();
            }
            gaveWay = this.run(unit);
        }
    }

    /** Guarded by the queue: the most useful piece of work an idle thread can do now, or null. */
    private Unit next() {
        if (this.closed || held) {
            return null;
        }
        Deck focused = this.decks.get(this.focus);
        Unit unit = this.fullUnit(focused);
        if (unit != null) {
            return unit;
        }
        unit = this.quickUnit(focused);
        if (unit != null) {
            return unit;
        }
        // Then the deeper searches of what you are looking at.
        for (Deck deck : this.decks) {
            unit = this.refineUnit(deck);
            if (unit != null) {
                return unit;
            }
        }
        for (Deck deck : this.decks) {
            unit = deck.background ? null : this.quickUnit(deck);
            if (unit != null) {
                return unit;
            }
        }
        for (Deck deck : this.decks) {
            if (!deck.background && this.searchedInFull(deck)) {
                unit = this.fullUnit(deck);
                if (unit != null) {
                    return unit;
                }
            }
        }
        // Then the background decks (core mixes): quick passes, then the full searches picked.
        for (Deck deck : this.decks) {
            unit = deck.background ? this.quickUnit(deck) : null;
            if (unit != null) {
                return unit;
            }
        }
        for (Deck deck : this.decks) {
            if (deck.background && !deck.quickOnly) {
                unit = this.fullUnit(deck);
                if (unit != null) {
                    return unit;
                }
            }
        }
        return null;
    }

    private Unit quickUnit(Deck deck) {
        if (!deck.captured() || deck.quickAssigned || deck.quick != null || deck.free.isEmpty()) {
            return null;
        }
        deck.quickAssigned = true;
        VaultAdapter.Evaluator evaluator = deck.free.poll();
        return new Unit(deck, false, 0, evaluator, problem(deck.problem, evaluator, deck.scoring, deck.required, deck.resourceMinimum), this.generation,
            false);
    }

    private Unit fullUnit(Deck deck) {
        if (!deck.captured() || deck.full != null || (deck.fullAssigned >= this.restarts && deck.retry.isEmpty()) || deck.free.isEmpty()) {
            return null;
        }
        if (deck.fullAssigned == 0) {
            deck.fullParts = new double[this.restarts];
            deck.fullRaw.clear();
            deck.fullDone = 0;
            deck.fullStart = System.nanoTime();
            deck.fullWork = 0L;
            deck.fullWasted = 0L;
        }
        VaultAdapter.Evaluator evaluator = deck.free.poll();
        int restart = deck.retry.isEmpty() ? deck.fullAssigned++ : deck.retry.poll();
        if (deck.index == this.focus) {
            this.updateYield();
        }
        return new Unit(deck, true, restart, evaluator, problem(deck.problem, evaluator, deck.scoring, deck.required, deck.resourceMinimum), this.generation,
            false);
    }

    /** Guarded by the queue: a run of a deck's deeper search, once its full search is done, or null. */
    private Unit refineUnit(Deck deck) {
        if (!deck.refineWanted || deck.refined || !deck.captured() || deck.full == null || deck.free.isEmpty()
            || (deck.refineAssigned >= this.restarts && deck.refineRetry.isEmpty())) {
            return null;
        }
        if (deck.refineAssigned == 0 && deck.refineRetry.isEmpty()) {
            deck.refineParts = new double[this.restarts];
            deck.refineRaw.clear();
            deck.refineDone = 0;
        }
        VaultAdapter.Evaluator evaluator = deck.free.poll();
        // Restart numbers after the full search's: other random starts.
        int run = deck.refineRetry.isEmpty() ? deck.refineAssigned++ : deck.refineRetry.poll();
        return new Unit(deck, true, this.restarts + run, evaluator, problem(deck.problem, evaluator, deck.scoring, deck.required,
            deck.resourceMinimum), this.generation, true);
    }

    /**
     * Asks for a deeper search of this deck once its full search is done (it is
     * in the preview or the Active box). Client thread; cheap to call every frame.
     */
    void refine(int index, Weights weights) {
        if (index < 0 || index >= this.decks.size()) {
            return;
        }
        Deck deck = this.decks.get(index);
        if (deck.refineWanted) {
            return;
        }
        this.capture(deck, weights);
        synchronized (this) {
            deck.refineWanted = true;
            deck.quickOnly = false;
            if (deck.captured()) {
                this.addEvaluators(deck, this.fullWorkers());
            }
            this.notifyAll();
        }
    }

    /** Runs one piece of work; true when it stopped early to give way to the focus. */
    private boolean run(Unit unit) {
        Deck deck = unit.deck;
        long started = System.nanoTime();
        Annealer.Result result = null;
        List<Annealer.Result> merged = null;
        boolean[] gaveWay = {false};
        // Stopped because the speed tests hold every queue: run again later, like giving way.
        boolean[] heldOut = {false};
        java.util.function.BooleanSupplier stop = () -> {
            if (this.stale(unit)) {
                return true;
            }
            if (heldOut[0] || held) {
                heldOut[0] = true;
                return true;
            }
            if (!gaveWay[0] && this.giveWay(unit)) {
                gaveWay[0] = true;
            }
            return gaveWay[0];
        };
        try {
            DoubleConsumer progress = unit.refine ? p -> {
                synchronized (deck) {
                    double[] parts = deck.refineParts;
                    int run = unit.restart - this.restarts;
                    if (!this.stale(unit) && run >= 0 && run < parts.length) {
                        parts[run] = p;
                    }
                }
            } : unit.full ? p -> {
                synchronized (deck) {
                    double[] parts = deck.fullParts;
                    if (!this.stale(unit) && unit.restart < parts.length) {
                        parts[unit.restart] = p;
                    }
                }
            } : p -> {
                if (!this.stale(unit)) {
                    deck.quickPart = p;
                }
            };
            // A quick run gets one clean-up pass; on a big deck the full clean-up costs more than the run.
            // The fast scorer once it has been checked against Vault for this deck, with more steps for the time it saves.
            Problem searchWith = this.fastProblem(unit);
            int steps = (unit.full ? this.iterations : this.quickIterations) * (unit.refine ? REFINE_STEPS : 1);
            if (searchWith != unit.problem) {
                steps *= this.fastSteps;
            }
            result = Annealer.restart(searchWith, steps, unit.full ? Integer.MAX_VALUE : 1, unit.restart,
                this.seed + 104729L * deck.index, stop, progress);
            if (searchWith != unit.problem && result != null && !this.stale(unit) && !gaveWay[0] && !heldOut[0]) {
                // The layout this run ended on, scored both ways: should they ever part, this deck goes back to Vault.
                double mine = searchWith.score(result.layout());
                double vault = unit.problem.score(result.layout());
                if (Math.abs(mine - vault) > vhdeckopt.search.SpeedRun.TOLERANCE * Math.max(1.0, Math.abs(vault))) {
                    deck.fastState = FAST_FAILED;
                    deck.fastWhy = "differed from Vault on a layout found";
                }
            }
            if (!unit.full && !this.stale(unit) && !gaveWay[0] && !heldOut[0]) {
                merged = Annealer.merge(unit.problem, List.of(result));
            }
        } catch (Throwable t) {
            result = null;
        }

        List<Annealer.Result> toMerge = null;
        List<Annealer.Result> toRefine = null;
        /** The full search's list as it stands (a deck taken over from an earlier queue has no runs of its own). */
        List<Annealer.Result> refineKeep = null;
        long spent = System.nanoTime() - started;
        boolean quickDone = false;
        synchronized (this) {
            if (unit.generation == this.generation && (gaveWay[0] || heldOut[0])) {
                // Stopped for the focus (or held): run it again later, from the start.
                if (unit.refine) {
                    deck.refineRetry.add(unit.restart - this.restarts);
                    synchronized (deck) {
                        int run = unit.restart - this.restarts;
                        if (run >= 0 && run < deck.refineParts.length) {
                            deck.refineParts[run] = 0.0;
                        }
                    }
                } else if (unit.full) {
                    deck.fullWasted += spent;
                    deck.retry.add(unit.restart);
                    synchronized (deck) {
                        if (unit.restart < deck.fullParts.length) {
                            deck.fullParts[unit.restart] = 0.0;
                        }
                    }
                } else {
                    deck.quickAssigned = false;
                    deck.quickPart = 0.0;
                }
            } else if (unit.generation == this.generation) {
                if (unit.refine) {
                    if (result != null) {
                        deck.refineRaw.add(result);
                    }
                    deck.refineDone++;
                    if (deck.refineDone >= this.restarts) {
                        toRefine = new ArrayList<>(deck.fullRaw);
                        toRefine.addAll(deck.refineRaw);
                        refineKeep = deck.full == null ? List.of() : new ArrayList<>(deck.full);
                    }
                } else if (unit.full) {
                    deck.fullWork += spent;
                    if (result != null) {
                        deck.fullRaw.add(result);
                    }
                    deck.fullDone++;
                    if (deck.fullDone >= this.restarts) {
                        toMerge = new ArrayList<>(deck.fullRaw);
                    }
                } else {
                    deck.quick = merged == null ? List.of() : merged;
                    deck.quickNanos = System.nanoTime() - started;
                    deck.version++;
                    quickDone = true;
                    if (this.quickPassNanos == 0 && this.everyDeckQuick()) {
                        this.quickPassNanos = System.nanoTime() - this.quickStart;
                    }
                }
            }
        }
        if (toMerge != null) {
            // Merging scores the results, so it runs on this thread's own evaluator, outside the lock.
            List<Annealer.Result> fullResults;
            int agree = 0;
            try {
                fullResults = Annealer.merge(unit.problem, toMerge);
                agree = Annealer.agreeing(toMerge, fullResults);
            } catch (Throwable t) {
                fullResults = List.of();
            }
            boolean fullDone = false;
            synchronized (this) {
                if (unit.generation == this.generation) {
                    deck.fullAgree = agree;
                    deck.fullRuns = toMerge.size();
                    deck.full = fullResults;
                    deck.fullNanos = System.nanoTime() - deck.fullStart;
                    deck.version++;
                    fullDone = true;
                }
            }
            if (fullDone) {
                // Written outside the lock: a file write must not hold up the other search threads.
                this.logSearch(deck, true, deck.fullNanos / 1.0e6, deck.fullWork / 1.0e6, deck.fullWasted / 1.0e6, fullResults, agree);
            }
        }
        if (quickDone) {
            this.logSearch(deck, false, spent / 1.0e6, spent / 1.0e6, 0.0, deck.quick, 0);
        }
        if (toRefine != null) {
            // The full search's runs and the deeper ones together, scored by Vault: the list can only get better.
            List<Annealer.Result> refinedResults = null;
            int agree = 0;
            try {
                List<Annealer.Result> all = new ArrayList<>(toRefine);
                all.addAll(refineKeep);
                refinedResults = Annealer.merge(unit.problem, all);
                // Agreement counts runs only, not the list kept.
                agree = Annealer.agreeing(toRefine, refinedResults);
            } catch (Throwable t) {
                refinedResults = null;
            }
            boolean refinedNow = false;
            synchronized (this) {
                if (unit.generation == this.generation) {
                    if (refinedResults != null && !refinedResults.isEmpty()) {
                        deck.full = refinedResults;
                        deck.fullAgree = agree;
                        deck.fullRuns = toRefine.size();
                    }
                    deck.refined = true;
                    deck.version++;
                    refinedNow = true;
                }
            }
            if (refinedNow) {
                this.logSearch(deck, true, spent / 1.0e6, spent / 1.0e6, 0.0, deck.full, agree, "refine");
            }
        }
        synchronized (this) {
            deck.free.add(unit.evaluator);
            this.updateYield();
            this.notifyAll();
        }
        RUNNING.decrementAndGet();
        return gaveWay[0];
    }

    /**
     * The Problem a unit searches with: the deck's fast scorer if it has one
     * and it matches Vault (checked here, once per deck, by the first thread
     * to need it; the others wait the few hundredths of a second), else
     * Vault's own scoring (unit.problem). The results are always scored by
     * Vault when merged.
     */
    private Problem fastProblem(Unit unit) {
        Deck deck = unit.deck;
        vhdeckopt.search.FastScorer fast = deck.fast;
        if (fast == null || deck.scoring == null) {
            return unit.problem;
        }
        synchronized (deck.fastLock) {
            if (deck.fastState == FAST_UNCHECKED) {
                try {
                    vhdeckopt.search.SpeedRun.Check check = vhdeckopt.search.SpeedRun.check(unit.problem, unit.evaluator::totals,
                        fast, unit.evaluator.numericAttributes(), FAST_CHECK_LAYOUTS, this.seed + deck.index);
                    deck.fastState = check.ok() ? FAST_OK : FAST_FAILED;
                    if (!check.ok()) {
                        deck.fastWhy = "differed from Vault in " + deck.problem.attributeKeys().get(check.attribute());
                    }
                } catch (RuntimeException e) {
                    deck.fastState = FAST_FAILED;
                    deck.fastWhy = "check failed: " + e;
                }
            }
        }
        return deck.fastState == FAST_OK ? fast.problem(unit.problem, deck.scoring) : unit.problem;
    }

    /** Every deck has its quick result, or could not be read. */
    private boolean everyDeckQuick() {
        for (Deck deck : this.decks) {
            if (deck.quick == null && deck.captureError == null && !deck.background) {
                return false;
            }
        }
        return true;
    }

    private boolean stale(Unit unit) {
        return unit.generation != this.generation;
    }
}
