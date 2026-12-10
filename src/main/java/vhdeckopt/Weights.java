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
    /**
     * Offer the cards inside your other decks (equipped, inventory) as spare
     * cards. Off by default: Apply cannot take cards out of another deck.
     */
    public boolean useOtherDecks = false;
    /** How many layouts the Preview and Active boxes list: 3 or 5 (the toggle in the JEI row). */
    public int layoutRows = 3;
    /** A deck with a Bounty core keeps the resource cards it needs (on), or the search ignores the condition (off). */
    public boolean aimForBounty = true;
    /**
     * Search threads. 0 means automatic: half the processor threads, about one
     * per real core (two threads sharing a core each run at about half speed,
     * so more threads only make each run slower), at least one.
     */
    public int threads = 0;
    /**
     * Score layouts with the fast scorer: Vault's rules in plain arrays, about
     * a hundred times quicker, checked against Vault's own scoring for each
     * deck before it is used (a deck it cannot do, or that does not match,
     * uses Vault's scoring). Every score shown is still Vault's. Off: Vault
     * scores every layout, as before 1.1.2.
     */
    public boolean fastScorer = true;
    /** With the fast scorer, steps per run (quick and full) are multiplied by this: the time it saves buys better searches. */
    public int fastSteps = 10;

    /** How many search threads to use. */
    public int threadCount() {
        if (this.threads > 0) {
            return this.threads;
        }
        return Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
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
        return this.defaultWeight;
    }

    /** Whether the player has set this attribute's weight (rather than it using the default). */
    public boolean isSet(String attribute) {
        return this.weights.containsKey(attribute);
    }

    /** Whether any weight has been set by the player (the rest use the default). */
    public boolean anySet() {
        return !this.weights.isEmpty();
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
        loaded.layoutRows = loaded.layoutRows == 5 ? 5 : 3;
        loaded.fastSteps = Math.max(1, Math.min(100, loaded.fastSteps));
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
