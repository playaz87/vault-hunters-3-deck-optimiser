package vhdeckopt.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraftforge.fml.loading.FMLPaths;
import vhdeckopt.vault.VaultAdapter;

/**
 * The dev card report: every card the deck types may use, sorted by how its
 * value depends on where it sits (VaultAdapter.cardShape). It says how much
 * of the scoring plain maths could do (fixed and count cards, then neighbour
 * cards) and how much only Vault's own scoring can (Greed and anything we
 * cannot read). Written to config/vhdeckopt-cards.csv, one line per card,
 * and summed on the dev panel's speed page.
 *
 * It reports the cores too: every core in your own decks and in the core
 * trials (the cores you carry or keep by the binder, each tried in your
 * decks), sorted by what their value for a card depends on
 * (VaultAdapter.coreShapes). Written to config/vhdeckopt-cores.csv.
 */
final class CardReport {
    static final String FILE_NAME = "vhdeckopt-cards.csv";
    static final String CORES_FILE_NAME = "vhdeckopt-cores.csv";
    /** The core shapes in the order the page lists them. */
    static final List<String> CORE_SHAPES = List.of(VaultAdapter.CORE_PER_CARD, VaultAdapter.CORE_COUNT, VaultAdapter.CORE_SLOT,
        VaultAdapter.CORE_RESOURCE, VaultAdapter.CORE_NONE, VaultAdapter.SHAPE_VAULT);
    /** The shapes in the order the page lists them. */
    static final List<String> SHAPES = List.of(VaultAdapter.SHAPE_FIXED, VaultAdapter.SHAPE_COUNT, VaultAdapter.SHAPE_NEIGHBOUR,
        VaultAdapter.SHAPE_VAULT, VaultAdapter.SHAPE_NONE);

    /** One distinct card. */
    record Line(String name, int tier, int copies, VaultAdapter.CardShape shape) {
    }

    /** One distinct core (same name, kind and value), with the decks it is in. */
    record Core(VaultAdapter.CoreShape shape, List<String> decks) {
    }

    private static CardReport last;

    private final List<Line> lines;
    private final List<Core> cores;
    /** Per shape: {distinct cards, copies}. */
    private final Map<String, int[]> totals = new LinkedHashMap<>();
    /** Per core shape: distinct cores. */
    private final Map<String, Integer> coreTotals = new LinkedHashMap<>();
    private final String error;

    private CardReport(List<Line> lines, List<Core> cores, String error) {
        this.lines = lines;
        this.cores = cores;
        this.error = error;
        for (String shape : CORE_SHAPES) {
            this.coreTotals.put(shape, 0);
        }
        for (Core core : cores) {
            this.coreTotals.merge(core.shape.shape(), 1, Integer::sum);
        }
        for (String shape : SHAPES) {
            this.totals.put(shape, new int[2]);
        }
        for (Line line : lines) {
            int[] total = this.totals.computeIfAbsent(line.shape.shape(), k -> new int[2]);
            total[0]++;
            total[1] += line.copies;
        }
    }

    /** The last report made since the game started, or null. */
    static CardReport last() {
        return last;
    }

    static Path file() {
        return FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
    }

    /**
     * Reports the cards of every deck type read in this queue (they share one
     * pool; a card is listed once, with the most copies any deck type may use).
     * Client thread. Returns a reason when there is nothing to report, else null.
     */
    static String make(SearchQueue queue) {
        if (queue == null) {
            return "No decks to read cards from.";
        }
        Map<String, Line> byId = new LinkedHashMap<>();
        for (SearchQueue.Deck deck : List.copyOf(queue.decks())) {
            if (!deck.choice.isPreview() || !deck.captured()) {
                continue;
            }
            VaultAdapter.DeckProblem problem = deck.problem;
            for (int kind = 0; kind < problem.kindCount(); kind++) {
                String id = problem.kindId(kind);
                Line known = byId.get(id);
                int copies = problem.available(kind);
                if (known == null) {
                    VaultAdapter.CardShape shape = VaultAdapter.cardShape(problem.kindStack(kind));
                    byId.put(id, new Line(problem.kindStack(kind).getHoverName().getString(), shape.tier(), copies, shape));
                } else if (copies > known.copies) {
                    byId.put(id, new Line(known.name, known.tier, copies, known.shape));
                }
            }
        }
        if (byId.isEmpty()) {
            return "No deck types read yet.";
        }
        List<Line> lines = new ArrayList<>(byId.values());
        lines.sort((a, b) -> {
            int shape = Integer.compare(SHAPES.indexOf(a.shape.shape()), SHAPES.indexOf(b.shape.shape()));
            return shape != 0 ? shape : a.name.compareToIgnoreCase(b.name);
        });
        // Cores: your own decks' and the core trials'. A core is listed once, with every deck it is in.
        Map<String, Core> coresByKey = new LinkedHashMap<>();
        for (SearchQueue.Deck deck : List.copyOf(queue.decks())) {
            if (deck.choice.isPreview()) {
                continue;
            }
            for (VaultAdapter.CoreShape shape : VaultAdapter.coreShapes(deck.choice)) {
                String key = shape.name() + "|" + shape.kind() + "|" + shape.value();
                coresByKey.computeIfAbsent(key, k -> new Core(shape, new ArrayList<>())).decks.add(deck.choice.label());
            }
        }
        List<Core> cores = new ArrayList<>(coresByKey.values());
        cores.sort((a, b) -> {
            int shape = Integer.compare(CORE_SHAPES.indexOf(a.shape.shape()), CORE_SHAPES.indexOf(b.shape.shape()));
            return shape != 0 ? shape : a.shape.name().compareToIgnoreCase(b.shape.name());
        });
        String error = null;
        try {
            write(lines);
            writeCores(cores);
        } catch (IOException e) {
            error = "Could not write the report files in config/: " + e.getMessage();
        }
        last = new CardReport(lines, cores, error);
        return null;
    }

    private static void writeCores(List<Core> cores) throws IOException {
        List<String> out = new ArrayList<>();
        out.add("shape,core,kind,value,decks,in");
        for (Core core : cores) {
            out.add(String.join(",", core.shape.shape(), csv(core.shape.name()), core.shape.kind(),
                String.valueOf(core.shape.value()), String.valueOf(core.decks.size()), csv(String.join("; ", core.decks))));
        }
        Files.write(FMLPaths.CONFIGDIR.get().resolve(CORES_FILE_NAME), out, StandardCharsets.UTF_8);
    }

    private static void write(List<Line> lines) throws IOException {
        List<String> out = new ArrayList<>();
        out.add("shape,card,tier,copies,detail");
        for (Line line : lines) {
            out.add(String.join(",", line.shape.shape(), csv(line.name), String.valueOf(line.tier), String.valueOf(line.copies),
                csv(line.shape.detail())));
        }
        Files.write(file(), out, StandardCharsets.UTF_8);
    }

    private static String csv(String text) {
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    /** {distinct cards, copies} of this shape. */
    int[] total(String shape) {
        return this.totals.getOrDefault(shape, new int[2]);
    }

    int cards() {
        return this.lines.size();
    }

    /** Distinct cores of this shape. */
    int coreTotal(String shape) {
        return this.coreTotals.getOrDefault(shape, 0);
    }

    int coreCount() {
        return this.cores.size();
    }

    String error() {
        return this.error;
    }
}
