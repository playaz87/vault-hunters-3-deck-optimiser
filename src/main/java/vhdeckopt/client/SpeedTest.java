package vhdeckopt.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.loading.FMLPaths;
import vhdeckopt.search.Problem;
import vhdeckopt.search.SpeedRun;
import vhdeckopt.vault.VaultAdapter;

/**
 * The dev speed tests: times a full search of every deck type (the dev
 * panel's previews, the same deck types Best shows; not your own decks or the
 * core trials), one deck at a time on one thread of its own, while every
 * other search waits (SearchQueue.hold), so the numbers are fair and
 * comparable. Each deck gets the panel's runs and steps per full search and a
 * fixed seed, so two test runs on the same cards search the same way. Each
 * finished deck adds a line to config/vhdeckopt-speed.csv, and the dev panel
 * lists them. The test runs its own searches: it uses only the panel's decks.
 *
 * Only one test runs at a time; the last one's results stay for the panel.
 */
final class SpeedTest {
    /** Same seed every time: the same cards and settings give the same search. */
    static final long SEED = 20261209L;
    static final String FILE_NAME = "vhdeckopt-speed.csv";
    private static final String HEADER = "run,version,variant,deck,slots,kinds,cards,attributes,runs,steps,"
        + "wall_ms,score_calls,score_ms,us_per_call,score_share,repeat_share,best_score,agreed,runs_done,cancelled,vault_calls,"
        + "settings,note";

    /**
     * One deck's result for one variant. stats is null when the variant did not
     * run (the fast scorer could not handle the deck, or did not match Vault);
     * note says why, or how the fast scorer's check went.
     */
    record Row(String deck, SpeedRun.Variant variant, int slots, int kinds, int cards, int attributes, SpeedRun.Stats stats,
               String settings, String note) {
    }

    /**
     * One deck to time: made on the client thread (its evaluators must be).
     * fast is null when the fast scorer cannot do this deck; why says why.
     */
    private record Job(String label, VaultAdapter.DeckProblem deck, Problem problem, VaultAdapter.Evaluator evaluator,
                       vhdeckopt.search.FastScorer fast, Problem fastProblem, String why, String settings) {
    }

    /** The best score ever found for a deck under the same settings (from the file and this test), by deck and settings. */
    private final java.util.Map<String, Double> known = new java.util.concurrent.ConcurrentHashMap<>();

    /** Which decks a test times. */
    enum DeckSet {
        /** The dev panel's previews: an empty deck of each type, no cores (what Best shows). */
        TYPES("deck types"),
        /**
         * Every deck type that takes cores, with all its sockets filled from
         * your stat cores (one of each kind, in the order Best lists them,
         * count cores first): what Best's core hunts search most. The
         * baseline only: the cache is settled.
         */
        TYPES_CORES("types + cores");

        final String label;

        DeckSet(String label) {
            this.label = label;
        }

        /** The variants a test of this set runs, the baseline first (the cache is settled: not run). */
        List<SpeedRun.Variant> variants() {
            return List.of(SpeedRun.Variant.BASELINE, SpeedRun.Variant.FAST, SpeedRun.Variant.FAST_LONG);
        }
    }

    private static SpeedTest last;
    /** The set the next test times (picked on the page). */
    private static volatile DeckSet deckSet = DeckSet.TYPES;

    static DeckSet deckSet() {
        return deckSet;
    }

    /** Switches between the two sets; not while a test runs. */
    static void nextDeckSet() {
        if (!running()) {
            deckSet = deckSet == DeckSet.TYPES ? DeckSet.TYPES_CORES : DeckSet.TYPES;
        }
    }

    private final List<Row> rows = new CopyOnWriteArrayList<>();
    private final String runId = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    private final long started = System.nanoTime();
    private final int total;
    private volatile boolean cancelled;
    private volatile boolean running = true;
    private volatile String status = "Waiting for the other searches to stop";
    private volatile String error;
    private volatile long finishedNanos;
    /** The file's header has been checked against this version's (search thread only). */
    private boolean headerChecked;

    /** The variants this test runs, each deck in turn: the baseline first, then each idea. */
    private final List<SpeedRun.Variant> variants;

    private SpeedTest(int decks, List<SpeedRun.Variant> variants) {
        this.total = decks * variants.size();
        this.variants = variants;
    }

    List<SpeedRun.Variant> variants() {
        return this.variants;
    }

    /** The test running now or the last one finished, or null if none has run since the game started. */
    static SpeedTest last() {
        return last;
    }

    static boolean running() {
        return last != null && last.running;
    }

    static Path file() {
        return FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
    }

    /**
     * Starts a test of the chosen set of decks in the dev panel's queue.
     * Client thread: it makes each deck's evaluator here. Returns a reason
     * when it cannot start, else null.
     */
    static String start(SearchQueue queue, vhdeckopt.Weights weights, List<VaultAdapter.StatCore> statCores) {
        if (running()) {
            return "A speed test is already running.";
        }
        if (queue == null) {
            return "No decks to test.";
        }
        DeckSet set = deckSet;
        List<SearchQueue.Deck> types = new ArrayList<>();
        int unread = 0;
        for (SearchQueue.Deck deck : List.copyOf(queue.decks())) {
            if (deck.choice.isPreview()) {
                types.add(deck);
                if (!deck.captured() && deck.captureError == null) {
                    unread++;
                }
            }
        }
        if (types.isEmpty()) {
            return "No deck types in the deck list.";
        }
        if (unread > 0) {
            return "Still reading the decks: " + unread + " to go. Try again in a moment.";
        }
        List<Job> jobs = new ArrayList<>();
        if (set == DeckSet.TYPES) {
            for (SearchQueue.Deck deck : types) {
                if (deck.captured() && deck.scoring != null) {
                    jobs.add(job(deck));
                }
            }
        } else {
            if (statCores.isEmpty()) {
                return "No stat cores in your inventory or the chest by the binder.";
            }
            // Count cores first (they tie every Stat card to the whole deck: the hard case), then Best's order.
            List<ItemStack> cores = new ArrayList<>();
            for (VaultAdapter.StatCore core : statCores) {
                if (VaultAdapter.isCountCore(core.core())) {
                    cores.add(core.core());
                }
            }
            for (VaultAdapter.StatCore core : statCores) {
                if (!VaultAdapter.isCountCore(core.core())) {
                    cores.add(core.core());
                }
            }
            for (SearchQueue.Deck type : types) {
                int sockets = Math.min(type.choice.sockets(), cores.size());
                if (sockets <= 0) {
                    continue;
                }
                // Read here like any deck the queue searches, but not added to its list: only this test uses it.
                SearchQueue.Deck deck = new SearchQueue.Deck(-1, VaultAdapter.withCores(type.choice, cores.subList(0, sockets)));
                queue.capture(deck, weights);
                if (deck.captured() && deck.scoring != null) {
                    jobs.add(job(deck));
                }
            }
        }
        if (jobs.isEmpty()) {
            return set == DeckSet.TYPES ? "None of the deck types could be read." : "No deck type takes cores, or none could be read.";
        }
        SpeedTest test = new SpeedTest(jobs.size(), set.variants());
        last = test;
        int steps = queue.iterations();
        int runs = queue.runCount();
        SearchQueue.hold(true);
        Thread thread = new Thread(() -> test.run(jobs, steps, runs), "vhdeckoptimizer-speedtest");
        thread.setDaemon(true);
        thread.start();
        return null;
    }

    /** A deck to time, with its fast scorer if it has one. Client thread. */
    private static Job job(SearchQueue.Deck deck) {
        VaultAdapter.Evaluator evaluator = deck.problem.newEvaluator();
        Problem problem = SearchQueue.searchProblem(deck, evaluator);
        StringBuilder why = new StringBuilder();
        // Built on its own evaluator: building places cards, and the search's evaluator must start clean.
        vhdeckopt.search.FastScorer fast = deck.problem.newEvaluator().fastScorer(why);
        Problem fastProblem = fast == null ? null : fast.problem(problem, deck.scoring);
        return new Job(deck.choice.label(), deck.problem, problem, evaluator, fast, fastProblem, why.toString(),
            deck.scoring.fingerprint());
    }

    /** Stops the running test after the deck it is on (that deck is not written). */
    static void stop() {
        if (last != null) {
            last.cancelled = true;
        }
    }

    private void run(List<Job> jobs, int steps, int runs) {
        try {
            // Let the runs going on stop (they run again later), so they do not share the CPU with the test.
            long waitUntil = System.nanoTime() + 30_000_000_000L;
            while (SearchQueue.runningEverywhere() > 0 && System.nanoTime() < waitUntil && !this.cancelled) {
                Thread.sleep(20L);
            }
            // Each deck runs every variant back to back, so they are timed under the same conditions.
            this.readKnown();
            outer:
            for (int i = 0; i < jobs.size(); i++) {
                Job job = jobs.get(i);
                // The fast scorer is checked once per deck; both fast variants go by it.
                SpeedRun.Check checked = null;
                for (SpeedRun.Variant variant : this.variants) {
                    if (this.cancelled) {
                        break outer;
                    }
                    this.status = "Deck " + (i + 1) + "/" + jobs.size() + " (" + variant.id() + "): " + job.label;
                    String note = "";
                    SpeedRun.Stats stats = null;
                    int variantSteps = variant == SpeedRun.Variant.FAST_LONG ? steps * 10 : steps;
                    if (variant == SpeedRun.Variant.FAST || variant == SpeedRun.Variant.FAST_LONG) {
                        if (job.fast == null) {
                            note = "not run: " + job.why;
                        } else {
                            // Checked against Vault before it is trusted: every numeric total, the deck as it is and random layouts.
                            boolean firstCheck = checked == null;
                            if (firstCheck) {
                                checked = SpeedRun.check(job.problem, job.evaluator::totals, job.fast,
                                    job.evaluator.numericAttributes(), CHECK_LAYOUTS, SEED);
                            }
                            SpeedRun.Check check = checked;
                            String diff = String.format(Locale.ROOT, "%.1e", check.maxDiff());
                            if (!check.ok()) {
                                note = "not run: differs from Vault by " + diff + " in "
                                    + job.deck.attributeKeys().get(check.attribute()) + " (see " + CHECK_FILE + ")";
                                if (firstCheck) {
                                    this.report(job, check);
                                }
                            } else {
                                note = "matched Vault on " + check.layouts() + " layouts (largest difference " + diff + ")";
                                stats = SpeedRun.run(job.problem, variantSteps, runs, SEED, () -> this.cancelled, variant, job.fastProblem);
                                if (stats != null && !stats.cancelled()) {
                                    note += String.format(Locale.ROOT, "; on the layouts found, fast and Vault differ by up to %.1e",
                                        stats.finalDiff());
                                }
                            }
                        }
                    } else {
                        stats = SpeedRun.run(job.problem, steps, runs, SEED, () -> this.cancelled, variant);
                    }
                    if (stats != null && stats.cancelled()) {
                        break outer;
                    }
                    Row row = new Row(job.label, variant, job.deck.slotCount(), job.deck.kindCount(), job.deck.totalCards(),
                        job.deck.attributeKeys().size(), stats, job.settings, note);
                    this.rows.add(row);
                    if (stats != null) {
                        this.known.merge(row.deck + "|" + row.settings, stats.bestScore(), Math::max);
                    }
                    this.write(row, variantSteps, runs);
                }
            }
            this.status = this.cancelled ? "Stopped after " + this.rows.size() + "/" + this.total + " runs" : "Done";
        } catch (InterruptedException e) {
            this.status = "Stopped";
        } catch (Throwable t) {
            this.error = "Speed test failed: " + t;
            this.status = "Failed";
        } finally {
            this.finishedNanos = System.nanoTime() - this.started;
            this.running = false;
            SearchQueue.hold(false);
        }
    }

    /** Adds one line to the file, with the header first if the file is new. */
    private void write(Row row, int steps, int runs) throws IOException {
        Path path = file();
        List<String> lines = new ArrayList<>();
        if (!Files.exists(path)) {
            lines.add(HEADER);
        } else if (!this.headerChecked) {
            // Lines written by an older version have fewer columns: if the last header in the file is not
            // this version's, start a new block under this version's header.
            String lastHeader = null;
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (line.startsWith("run,")) {
                    lastHeader = line;
                }
            }
            if (!HEADER.equals(lastHeader)) {
                lines.add("");
                lines.add(HEADER);
            }
        }
        this.headerChecked = true;
        SpeedRun.Stats s = row.stats;
        String head = String.join(",", this.runId, version(), row.variant.id(), csv(row.deck), String.valueOf(row.slots),
            String.valueOf(row.kinds), String.valueOf(row.cards), String.valueOf(row.attributes), String.valueOf(runs),
            String.valueOf(steps));
        String numbers = s == null ? ",,,,,,,,,,"
            : String.join(",", number(s.wallNanos() / 1.0e6), String.valueOf(s.scoreCalls()), number(s.scoreNanos() / 1.0e6),
            number(s.microsPerCall()), number(s.scoreShare()), number(s.repeatShare()), number(s.bestScore()),
            String.valueOf(s.agree()), String.valueOf(s.runs()), String.valueOf(s.cancelled()), String.valueOf(s.vaultCalls()));
        lines.add(head + "," + numbers + "," + row.settings + "," + csv(row.note));
        Files.write(path, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * The best score of every deck in the file under each settings
     * fingerprint (lines from before fingerprints have none, so they count for
     * nothing). Reads the columns by the header above each block of lines.
     */
    private void readKnown() {
        Path path = file();
        if (!Files.exists(path)) {
            return;
        }
        try {
            List<String> header = null;
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                List<String> fields = splitCsv(line);
                if (line.startsWith("run,")) {
                    header = fields;
                    continue;
                }
                if (header == null) {
                    continue;
                }
                int deck = header.indexOf("deck");
                int best = header.indexOf("best_score");
                int settings = header.indexOf("settings");
                if (deck < 0 || best < 0 || settings < 0 || fields.size() <= Math.max(deck, Math.max(best, settings))) {
                    continue;
                }
                try {
                    double score = Double.parseDouble(fields.get(best));
                    this.known.merge(fields.get(deck) + "|" + fields.get(settings), score, Math::max);
                } catch (NumberFormatException e) {
                    // A variant that did not run: no score.
                }
            }
        } catch (IOException e) {
            // Without the history, best known starts from this test.
        }
    }

    /** One CSV line's fields: commas inside quotes stay, doubled quotes become one. */
    static List<String> splitCsv(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                out.add(field.toString());
                field.setLength(0);
            } else {
                field.append(c);
            }
        }
        out.add(field.toString());
        return out;
    }

    /** The best score found for this row's deck under its settings, in the file or this test; NaN if none. */
    double known(Row row) {
        return this.known.getOrDefault(row.deck + "|" + row.settings, Double.NaN);
    }

    static final String CHECK_FILE = "vhdeckopt-fastcheck.txt";
    /**
     * Random layouts the fast scorer is checked on per deck (plus the deck as
     * it is). Vault scores them in a few milliseconds each hundred, so many
     * cost little and catch rare arrangements.
     */
    static final int CHECK_LAYOUTS = 2000;

    /** Writes where the fast scorer and Vault part ways on the check's worst layout, card by card. Test thread. */
    private void report(Job job, SpeedRun.Check check) {
        List<String> lines = new ArrayList<>();
        lines.add("== " + this.runId + "  " + job.label + "  " + job.deck.attributeKeys().get(check.attribute())
            + String.format(Locale.ROOT, "  (relative difference %.2e)", check.maxDiff()));
        try {
            lines.addAll(job.evaluator.explainStat(check.worstLayout(), check.attribute(), job.fast));
        } catch (RuntimeException e) {
            lines.add("could not explain: " + e);
        }
        lines.add("");
        try {
            Files.write(FMLPaths.CONFIGDIR.get().resolve(CHECK_FILE), lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
        } catch (IOException e) {
            // The note still says it differed.
        }
    }

    /** The mod's version from its jar, or "dev" when run from the workspace. */
    private static String version() {
        String version = SpeedTest.class.getPackage().getImplementationVersion();
        return version == null ? "dev" : version;
    }

    private static String number(double value) {
        return String.format(Locale.ROOT, "%.4f", value);
    }

    /** A deck name as one CSV field: quoted, with quotes doubled. */
    private static String csv(String text) {
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    List<Row> rows() {
        return this.rows;
    }

    int total() {
        return this.total;
    }

    boolean isRunning() {
        return this.running;
    }

    String status() {
        return this.status;
    }

    String error() {
        return this.error;
    }

    /** How long the test has run, or took. */
    long nanos() {
        return this.running ? System.nanoTime() - this.started : this.finishedNanos;
    }
}
