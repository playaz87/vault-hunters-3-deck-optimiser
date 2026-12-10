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
        + "wall_ms,score_calls,score_ms,us_per_call,score_share,repeat_share,best_score,agreed,runs_done,cancelled,vault_calls";

    /** One deck's result for one variant. */
    record Row(String deck, SpeedRun.Variant variant, int slots, int kinds, int cards, int attributes, SpeedRun.Stats stats) {
    }

    /** One deck to time: made on the client thread (its evaluator must be). */
    private record Job(String label, VaultAdapter.DeckProblem deck, Problem problem) {
    }

    /** Which decks a test times. */
    enum DeckSet {
        /** The dev panel's previews: an empty deck of each type, no cores (what Best shows). */
        TYPES("deck types"),
        /** Your own decks with their cores, and the core trials (each with a core added). */
        CORES("with cores");

        final String label;

        DeckSet(String label) {
            this.label = label;
        }

        boolean includes(SearchQueue.Deck deck) {
            return this == TYPES ? deck.choice.isPreview() : !deck.choice.isPreview();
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
            deckSet = deckSet == DeckSet.TYPES ? DeckSet.CORES : DeckSet.TYPES;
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

    private SpeedTest(int total) {
        this.total = total;
    }

    /** The variants every test runs, each deck in turn: the baseline first, then each idea. */
    static List<SpeedRun.Variant> variants() {
        return List.of(SpeedRun.Variant.values());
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
    static String start(SearchQueue queue) {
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
            if (set.includes(deck)) {
                types.add(deck);
                if (!deck.captured() && deck.captureError == null) {
                    unread++;
                }
            }
        }
        if (types.isEmpty()) {
            return set == DeckSet.TYPES ? "No deck types in the deck list." : "No decks of yours or core trials in the deck list.";
        }
        if (unread > 0) {
            return "Still reading the decks: " + unread + " to go. Try again in a moment.";
        }
        List<Job> jobs = new ArrayList<>();
        for (SearchQueue.Deck deck : types) {
            if (deck.captured() && deck.scoring != null) {
                jobs.add(new Job(deck.choice.label(), deck.problem, SearchQueue.searchProblem(deck, deck.problem.newEvaluator())));
            }
        }
        if (jobs.isEmpty()) {
            return "None of those decks could be read.";
        }
        SpeedTest test = new SpeedTest(jobs.size() * variants().size());
        last = test;
        int steps = queue.iterations();
        int runs = queue.runCount();
        SearchQueue.hold(true);
        Thread thread = new Thread(() -> test.run(jobs, steps, runs), "vhdeckoptimizer-speedtest");
        thread.setDaemon(true);
        thread.start();
        return null;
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
            outer:
            for (int i = 0; i < jobs.size(); i++) {
                Job job = jobs.get(i);
                for (SpeedRun.Variant variant : variants()) {
                    if (this.cancelled) {
                        break outer;
                    }
                    this.status = "Deck " + (i + 1) + "/" + jobs.size() + " (" + variant.id() + "): " + job.label;
                    SpeedRun.Stats stats = SpeedRun.run(job.problem, steps, runs, SEED, () -> this.cancelled, variant);
                    if (stats.cancelled()) {
                        break outer;
                    }
                    Row row = new Row(job.label, variant, job.deck.slotCount(), job.deck.kindCount(), job.deck.totalCards(),
                        job.deck.attributeKeys().size(), stats);
                    this.rows.add(row);
                    this.write(row, steps, runs);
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
        lines.add(String.join(",",
            this.runId, version(), row.variant.id(), csv(row.deck), String.valueOf(row.slots), String.valueOf(row.kinds),
            String.valueOf(row.cards), String.valueOf(row.attributes), String.valueOf(runs), String.valueOf(steps),
            number(s.wallNanos() / 1.0e6), String.valueOf(s.scoreCalls()), number(s.scoreNanos() / 1.0e6),
            number(s.microsPerCall()), number(s.scoreShare()), number(s.repeatShare()), number(s.bestScore()),
            String.valueOf(s.agree()), String.valueOf(s.runs()), String.valueOf(s.cancelled()), String.valueOf(s.vaultCalls())));
        Files.write(path, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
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
