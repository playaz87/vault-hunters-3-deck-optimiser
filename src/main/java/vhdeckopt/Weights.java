package vhdeckopt;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/** The user's settings, kept as plain JSON in config/vhdeckoptimizer.json. */
public final class Weights {
    /** Counts cards in the layout that give no stat of their own (resource and task cards). */
    public static final String NON_STAT_CARDS = "vhdeckoptimizer:non_stat_cards";
    /** Counts the socketed cores whose condition the layout meets (for example a Bounty core's resource cards). */
    public static final String CORE_CONDITIONS = "vhdeckoptimizer:core_conditions";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    /** The settings file format this version writes. Older files are brought up to date on load. */
    private static final int VERSION = 2;

    /** Format of the file this was read from; 0 for files written before it was recorded. */
    public int settingsVersion = 0;

    /** Weight for any attribute not listed in "weights". */
    public double defaultWeight = 1.0;
    /** Attribute id (for example "the_vault:armor") to weight. */
    public Map<String, Double> weights = new TreeMap<>();
    /**
     * Attribute id to the largest total that still counts towards the score,
     * in the same units as the totals the panel shows. Anything above the cap
     * is ignored, so the search stops stacking a stat that cannot go higher.
     */
    public Map<String, Double> caps = new TreeMap<>();
    /** Annealing steps per restart. */
    public int iterations = 20000;
    /**
     * Independent runs per full search; each can contribute one layout to the
     * list. 0 means automatic: one per search thread, at least 6.
     */
    public int restarts = 0;
    /** Annealing steps for the quick first pass over every deck (one run each). */
    public int quickIterations = 2000;
    /** Search threads. 0 means automatic: every processor core but two, at least one. */
    public int threads = 0;

    /** How many search threads to use. */
    public int threadCount() {
        if (this.threads > 0) {
            return this.threads;
        }
        return Math.max(1, Runtime.getRuntime().availableProcessors() - 2);
    }

    /** How many runs a full search makes. */
    public int restartCount() {
        if (this.restarts > 0) {
            return this.restarts;
        }
        return Math.max(6, this.threadCount());
    }

    public double get(String attribute) {
        Double weight = this.weights.get(attribute);
        if (weight != null) {
            return weight;
        }
        return NON_STAT_CARDS.equals(attribute) ? 0.0 : this.defaultWeight;
    }

    public void set(String attribute, double weight) {
        this.weights.put(attribute, Math.round(weight * 100.0) / 100.0);
    }

    /** The cap for this attribute, or null if it has none. */
    public Double cap(String attribute) {
        return this.caps.get(attribute);
    }

    /** Sets the cap, or removes it when cap is null. */
    public void setCap(String attribute, Double cap) {
        if (cap == null) {
            this.caps.remove(attribute);
        } else {
            this.caps.put(attribute, cap);
        }
    }

    public static Weights load(Path file) {
        if (Files.exists(file)) {
            try (Reader reader = Files.newBufferedReader(file)) {
                Weights loaded = GSON.fromJson(reader, Weights.class);
                if (loaded != null) {
                    return normalise(loaded);
                }
            } catch (Exception e) {
                // Unreadable file: fall back to defaults and leave the file alone.
            }
        }
        Weights fresh = new Weights();
        fresh.settingsVersion = VERSION;
        return fresh;
    }

    /** Fills in missing parts of settings read from a file, keeps numbers in range and updates old formats. */
    static Weights normalise(Weights loaded) {
        if (loaded.weights == null) {
            loaded.weights = new TreeMap<>();
        }
        if (loaded.caps == null) {
            loaded.caps = new TreeMap<>();
        }
        if (loaded.settingsVersion < 2) {
            // Files from before version 2 saved the old fixed default of 6 runs;
            // switch those to automatic (one run per thread).
            if (loaded.restarts == 6) {
                loaded.restarts = 0;
            }
            loaded.settingsVersion = VERSION;
        }
        loaded.iterations = Math.max(100, loaded.iterations);
        loaded.restarts = Math.max(0, loaded.restarts);
        loaded.quickIterations = Math.max(100, loaded.quickIterations);
        loaded.threads = Math.max(0, loaded.threads);
        return loaded;
    }

    public void save(Path file) {
        try (Writer writer = Files.newBufferedWriter(file)) {
            GSON.toJson(this, writer);
        } catch (Exception e) {
            // Not being able to save settings should never break the game.
        }
    }
}
