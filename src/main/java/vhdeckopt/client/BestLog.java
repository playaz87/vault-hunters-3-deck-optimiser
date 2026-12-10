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
import net.minecraftforge.fml.loading.FMLPaths;

/**
 * The dev log of Best's own work: every search Best runs (and each core
 * hunt's sorting of its mixes) adds a line to config/vhdeckopt-best-log.csv
 * as it finishes, so we can see where Best's time goes in real use. It only
 * writes this file; nothing about the searches changes. Lines from the
 * search threads and the client thread go through one lock.
 */
final class BestLog {
    static final String FILE_NAME = "vhdeckopt-best-log.csv";
    private static final String HEADER = "time,session,since_open_s,search,what,deck,slots,kinds,cores,runs,steps,"
        + "wall_ms,work_ms,wasted_ms,best_score,agreed,threads,mixes,scorer";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    /** Set once a write fails, so a broken file does not cost every search a try. */
    private static boolean failed;
    /** The file's last header has been checked against this version's. */
    private static boolean headerChecked;

    private BestLog() {
    }

    /** One finished piece of work. Any thread. */
    record Entry(String session, double sinceOpenSeconds, String search, String what, String deck, int slots, int kinds,
                 int cores, int runs, int steps, double wallMs, double workMs, double wastedMs, double bestScore, int agreed,
                 int threads, int mixes, String scorer) {
    }

    static synchronized void add(Entry e) {
        if (failed) {
            return;
        }
        Path path = FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
        List<String> lines = new ArrayList<>();
        if (!Files.exists(path)) {
            lines.add(HEADER);
        } else if (!headerChecked) {
            // Lines from an older version have fewer columns: a new block under this version's header.
            try {
                String last = null;
                for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                    if (line.startsWith("time,")) {
                        last = line;
                    }
                }
                if (!HEADER.equals(last)) {
                    lines.add("");
                    lines.add(HEADER);
                }
            } catch (IOException ex) {
                failed = true;
                return;
            }
        }
        headerChecked = true;
        lines.add(String.join(",", LocalDateTime.now().format(TIME), e.session, number(e.sinceOpenSeconds), e.search,
            e.what, csv(e.deck), String.valueOf(e.slots), String.valueOf(e.kinds), String.valueOf(e.cores),
            String.valueOf(e.runs), String.valueOf(e.steps), number(e.wallMs), number(e.workMs), number(e.wastedMs),
            number(e.bestScore), String.valueOf(e.agreed), String.valueOf(e.threads), String.valueOf(e.mixes), csv(e.scorer)));
        try {
            Files.write(path, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ex) {
            failed = true;
        }
    }

    private static String number(double value) {
        return Double.isNaN(value) ? "" : String.format(Locale.ROOT, "%.3f", value);
    }

    private static String csv(String text) {
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }
}
