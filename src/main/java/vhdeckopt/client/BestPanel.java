package vhdeckopt.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiComponent;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.loading.FMLPaths;
import vhdeckopt.Weights;
import vhdeckopt.search.Annealer;
import vhdeckopt.search.AutoCap;
import vhdeckopt.search.Shortlist;
import vhdeckopt.vault.VaultAdapter;

/**
 * The Best column and the preview, always shown while the binder is open
 * (see BinderLayout for where things go).
 *
 * Best searches your Active deck (the one in the binder's deck slot, else the
 * one you have equipped) and a fresh deck of every type you have unlocked, in
 * the background, and shows one square per type with the gain of its best
 * layout over your Active deck as it is now. A "~" number is rough, from the
 * quick pass; it turns green or red once that type's full search is done.
 * Your Active deck is searched first, then a quick pass of every type, then a
 * full search of each; a square you click jumps the queue.
 *
 * Clicking a square previews that type: its best layout, drawn to the left of
 * Vault's deck area at the same size, with the deck's own text underneath
 * level with Vault's, and its name and gain below that. Nothing previewed when
 * the binder opens. A preview is only a look: nothing here moves cards.
 *
 * The search starts once the server has sent the whole binder (or straight
 * away if it cannot), and again when a different deck goes into the slot or
 * the binder's cards change. Weights and caps are the ones saved by the
 * panel Best opens.
 */
final class BestPanel {
    private static final int WHITE = 0xFFFFFF;
    private static final int GREY = 0x9A9AA2;
    private static final int DIM = 0x6A6C74;
    private static final int GREEN = 0x60E060;
    private static final int RED = 0xFF6060;
    private static final int ROUGH_GREEN = 0x5E8F5E;
    private static final int ROUGH_RED = 0x9F6060;
    private static final int GOLD = BinderLayout.GOLD & 0xFFFFFF;
    private static final int CYAN = BinderLayout.CYAN & 0xFFFFFF;
    private static final int SQUARE = 22;
    private static final int PITCH_X = 30;
    private static final int PITCH_Y = 33;
    /** A row of deck types with a core line under each square (the best cores found). */
    private static final int PITCH_Y_CORES = 42;
    /** The core colour: a lighter, punchier green than a gain. */
    private static final int CORE_GREEN = 0x9DFF6E;
    /** Best core mixes per deck type: how many get a quick search (from the sort), and then a full one. */
    private static final int QUICK_MIXES = 5;
    private static final int FULL_MIXES = 2;
    /**
     * Your Active deck's plans that get a full search: as many as the Active
     * box lists (the three best), so none of them is a quick pass's rough
     * number. A full search with the fast scorer costs about a second.
     */
    private static final int FULL_PLANS = 3;
    /** Scoring mixes runs on the game's thread: at most this much of each tick. */
    private static final long SORT_BUDGET = 4_000_000L;
    private static final int CELL = 18;
    /** Ticks a new deck must sit in the slot before Best searches again. */
    private static final int SETTLE_TICKS = 10;
    /** Ticks to wait for the server's copy of the binder before searching without it. */
    private static final int WAIT_FOR_BINDER = 100;

    private record Region(int x, int y, int w, int h, Runnable action) {
        boolean contains(double mouseX, double mouseY) {
            return mouseX >= this.x && mouseX < this.x + this.w && mouseY >= this.y && mouseY < this.y + this.h;
        }
    }

    private final Minecraft mc = Minecraft.getInstance();
    private final BinderCache cache;
    private final Path configFile = FMLPaths.CONFIGDIR.get().resolve("vhdeckoptimizer.json");
    private final List<Region> regions = new ArrayList<>();
    /** The strip above the binder: stats, the Active deck's layouts and Apply, status. */
    private final ActiveStrip strip = new ActiveStrip(this);

    private AbstractContainerMenu menu;
    private boolean started;
    private int waited;
    /** Ticks until Best searches again (a new deck in the slot, new binder cards); -1 for none. */
    private int restartIn = -1;
    /** The deck in the binder's slot when the search started, and as last seen. */
    /** Your decks by place (see VaultAdapter.yourDecks) when the search started, and as last seen. */
    private List<ItemStack> decksAtStart = List.of();
    private List<ItemStack> decksSeen = List.of();
    /** The same, as deck signatures: what the decks are, whatever Vault did to their NBT. */
    private List<String> signaturesAtStart = List.of();
    private List<String> signaturesSeen = List.of();
    /**
     * Finished searches of decks that were Active (and their core trials), kept
     * while nothing forces a fresh start, so switching back to one is instant.
     * By signature, place and the other-decks switch (see activeKey).
     */
    private final Map<String, SearchQueue.Deck> activeCache = new java.util.HashMap<>();
    /** The pending search must start from scratch (cards or cores changed, or Apply moved cards). */
    private boolean restartFull;

    private Weights weights = new Weights();
    private Map<String, AutoCap> autoCaps = Map.of();
    /** Where the previews' extra cards came from, for the status column. */
    private String decksRead;
    /** Weights or caps changed since the last search: Re-run lights up. */
    private boolean settingsChanged;
    private SearchQueue queue;
    /** The Active deck's index in the queue, or -1 when there is none. */
    private int active = -1;
    /** The queue indices of the deck types, in decks.json order. */
    private final List<Integer> squares = new ArrayList<>();
    /** The stat cores tried in your Active deck: their queue indices, and each trial with its core. */
    private final List<Integer> coreSquares = new ArrayList<>();
    private final Map<Integer, VaultAdapter.CoreTrial> coreTrials = new java.util.HashMap<>();
    /** Stat cores you carry or keep in the chest by the binder: Best's Cores row, for the gold deck. */
    private List<VaultAdapter.StatCore> statCores = List.of();
    /** The cores picked for the gold deck, in socket order (kept across searches, like the gold deck). */
    private List<ItemStack> goldCores = new ArrayList<>();
    /** Gold decks with cores, added to the search as they are picked: key to queue index. */
    private final Map<String, Integer> comboIndex = new java.util.HashMap<>();

    /** A deck type with some of your stat cores, as a deck in the search. */
    private record Combo(List<ItemStack> cores, int index) {
    }

    /**
     * The hunt for one deck type's best cores. 1. Sort: every mix of your stat
     * cores (up to its sockets, one of each kind) scored on its core-less best
     * layout; quick, a little each tick. 2. The top QUICK_MIXES get a quick
     * search each, in the background (a core can want a different layout).
     * 3. The top FULL_MIXES of those get a full search. The best found is the
     * bracketed number under the square.
     */
    private static final class CoreHunt {
        final String typeLabel;
        final List<int[]> mixes;
        final double[] scores;
        int cursor;
        int[] layout;
        VaultAdapter.Evaluator evaluator;
        long sortNanos;
        final List<Combo> searched = new ArrayList<>();
        boolean fullPicked;

        CoreHunt(String typeLabel, List<int[]> mixes) {
            this.typeLabel = typeLabel;
            this.mixes = mixes;
            this.scores = new double[mixes.size()];
        }

        boolean sorted() {
            return this.cursor >= this.mixes.size();
        }
    }

    /** By the deck type's queue index. */
    private final Map<Integer, CoreHunt> hunts = new java.util.LinkedHashMap<>();

    /** A plan of cores for your Active deck, as a deck in the search; key is its cache key (see activeCache). */
    private record PlanDeck(List<ItemStack> cores, int index, String key) {
    }

    /**
     * The hunt for what to socket into your Active deck, by Vault's rules (see
     * VaultAdapter.corePlans): every plan scored on the deck's best layout, the
     * top QUICK_MIXES searched quickly, the best FULL_PLANS of those in full;
     * the same steps as CoreHunt.
     */
    private static final class PlanHunt {
        final List<List<ItemStack>> plans;
        final double[] scores;
        int cursor;
        int[] layout;
        VaultAdapter.Evaluator evaluator;
        final List<PlanDeck> searched = new ArrayList<>();
        boolean fullPicked;

        PlanHunt(List<List<ItemStack>> plans) {
            this.plans = plans;
            this.scores = new double[plans.size()];
        }

        boolean sorted() {
            return this.cursor >= this.plans.size();
        }
    }

    private PlanHunt planHunt;
    /** Your Active deck's sockets: {free, used, all}. */
    private int[] activeSockets = {0, 0, 0};

    /** A plan for the Active box: its deck, cores, total gain, the part a re-layout alone gives, and whether still rough. */
    record PlanView(int index, List<ItemStack> cores, double gain, double layoutAlone, boolean rough) {
    }
    /** For the status: mixes scored, and how long that took. */
    private int mixesScored;
    private long mixesNanos;
    /** What the preview shows: "type:<id>" or "core:<label>" ("" for none); kept across searches. */
    private String selectedKey = "";
    /**
     * The gold deck is picked but not in the preview spot: its holder was
     * clicked, or an Active layout shown there ended. It comes back only when
     * clicked again (its square in Best, a Preview layouts row, its cores).
     */
    private boolean goldHidden;
    /** Whether the preview spot showed an Active layout last frame (see render). */
    private boolean hadLayoutPreview;
    private String message;

    // The previewed layout and its text, rebuilt only when its results change.
    private SearchQueue shownQueue;
    private int shownDeck = -1;
    private int shownVersion = -1;
    private int[] shownLayout;
    private List<Component> shownText = List.of();

    private List<Component> tooltip;
    /** How far the preview's deck text is scrolled, and what it was scrolled for (reset when the preview changes). */
    /** A text box's scroll: how far down it is, and how many rows show of how many lines (for the wheel). */
    private static final class Scroll {
        int offset;
        int rows;
        int lines;
    }

    private final Scroll previewScroll = new Scroll();
    private final Scroll coverScroll = new Scroll();
    private String textScrollFor = "";
    /** Whether the preview's text box was drawn this frame, and where (for the mouse wheel). */

    /**
     * Which of your decks is Active: "none", "slot" (the binder's deck slot),
     * "curio", or "inv:<n>" (the n-th deck in your inventory). Each opening
     * starts with none; only a click (or a deck put into the binder's slot) picks one.
     */
    private String activeKey = "none";
    /** activeKey as the running search started with it (see tick). */
    private String activeKeyAtStart = "none";
    /**
     * A deck went into the binder's slot while something is on the cursor: it is
     * shown as Active at once, and searched once the cursor is empty.
     */
    private boolean activeWaiting;
    /** Where the Active deck actually is (a picked deck may be gone): SLOT, CURIO, INVENTORY or NONE. */
    private String placement = "NONE";
    private VaultAdapter.DeckChoice curioDeck;
    private final List<VaultAdapter.DeckChoice> inventoryDecks = new ArrayList<>();
    /** Whether the list of your inventory decks is open. */
    private boolean listOpen;
    /** Clickable things drawn after Vault (the list): checked before the others. */
    private final List<Region> overRegions = new ArrayList<>();
    /** The Active deck's own text, for when it is drawn over Vault's deck area. */
    private int coverVersion = -1;
    private SearchQueue coverQueue;
    private List<Component> coverText = List.of();

    BestPanel(BinderCache cache) {
        this.cache = cache;
    }

    /** The binder has opened: ask for its cards and wait for them before searching. */
    void open(AbstractContainerMenu menu) {
        this.close();
        this.menu = menu;
        this.started = false;
        this.waited = 0;
        this.vaultDeckHidden = false;
        this.columnScroll = 0;
        // Each time the binder opens, nothing is Active (Vault's deck in the slot stays hidden) until you pick a deck.
        this.activeKey = "none";
        this.activeKeyAtStart = "none";
        this.placement = "NONE";
        this.goldHidden = false;
        this.hadLayoutPreview = false;
        this.listOpen = false;
        this.restartIn = -1;
        this.restartFull = false;
        this.message = "Reading the binder...";
        ClientHooks.requestBinder();
        ClientHooks.requestCores();
    }

    boolean isFor(AbstractContainerMenu menu) {
        return this.menu == menu;
    }

    /** Stops the search (the binder closed, or the old panel opened over it). */
    void close() {
        if (this.queue != null) {
            this.queue.close();
            this.queue = null;
        }
        this.started = false;
        this.shownQueue = null;
    }

    /** Searches again from scratch: settings or cards changed elsewhere. */
    void restart() {
        if (this.menu != null) {
            this.start();
        }
    }

    /** The cores in the chest by the binder have arrived (or changed): try them too. */
    void coresArrived() {
        if (this.started) {
            this.restartIn = SETTLE_TICKS;
            this.restartFull = true;
        }
    }

    /** The server's copy of the whole binder has arrived. */
    void binderArrived() {
        if (this.started) {
            this.restartIn = SETTLE_TICKS;
            this.restartFull = true;
        }
    }

    void tick() {
        if (this.menu == null) {
            return;
        }
        if (!this.started) {
            this.waited++;
            boolean serverSends = ClientHooks.serverSendsBinder();
            if (this.cache.whole() || (!serverSends && this.waited >= SETTLE_TICKS) || this.waited >= WAIT_FOR_BINDER) {
                this.start();
            }
            return;
        }
        // Your decks (slot, Curio, inventory): a change searches again, once it settles. Putting
        // everything back as it was calls that off (unless something else needs the search).
        List<ItemStack> now = VaultAdapter.yourDecks(this.menu, this.mc.player);
        if (!sameStacks(now, this.decksSeen)) {
            // Something changed: compare what the decks are (signatures), not their NBT, which
            // Vault rewrites when a deck goes into the binder's slot.
            String slotBefore = this.signaturesSeen.isEmpty() ? "" : this.signaturesSeen.get(0);
            this.decksSeen = copies(now);
            this.signaturesSeen = signatures(now);
            String slotNow = this.signaturesSeen.isEmpty() ? "" : this.signaturesSeen.get(0);
            if (!slotNow.equals(slotBefore)) {
                // A deck put into the binder's slot becomes Active; taking the Active one out leaves none.
                // Either shows at once (Vault's view of the slot, the icons); the search waits for an empty cursor.
                if (!slotNow.isEmpty()) {
                    this.activeKey = "slot";
                    this.switchNow("SLOT");
                } else if (this.activeKey.equals("slot")) {
                    this.activeKey = "none";
                    this.switchNow("NONE");
                }
            }
            if (this.signaturesSeen.equals(this.signaturesAtStart) && this.activeKey.equals(this.activeKeyAtStart)) {
                if (!this.restartFull) {
                    this.restartIn = -1;
                }
            } else {
                this.restartIn = Math.max(this.restartIn, SETTLE_TICKS);
            }
        }
        // Nothing starts while something is on the cursor: a deck being carried is in none of
        // your places yet, and would be missed (its type gone from Best until the next search).
        boolean carrying = !this.menu.getCarried().isEmpty();
        if (this.restartIn > 0 && !carrying && --this.restartIn == 0) {
            this.restartIn = -1;
            // The same decks, only moved: the deck types keep their results (they use every card you have).
            boolean keep = !this.restartFull && !this.settingsChanged && sameDecks(this.signaturesSeen, this.signaturesAtStart);
            this.restartFull = false;
            this.start(keep ? this.queue : null);
            return;
        }
        if (this.queue != null) {
            // Read the decks a few at a time, so the binder never freezes.
            this.queue.captureSome(this.weights, 8_000_000L);
            this.huntPlans();
            this.huntCores();
        }
    }

    // ---- Best cores for each deck type ----

    /** Each tick: moves the hunts on (see CoreHunt), within SORT_BUDGET. */
    private void huntCores() {
        if (this.statCores.isEmpty()) {
            return;
        }
        long until = System.nanoTime() + SORT_BUDGET;
        for (int index : this.squares) {
            SearchQueue.Deck deck = this.queue.deck(index);
            int sockets = Math.max(0, deck.choice.sockets());
            if (sockets == 0 || deck.full == null || deck.scoring == null) {
                continue;
            }
            CoreHunt hunt = this.hunts.get(index);
            if (hunt == null) {
                List<Annealer.Result> best = deck.best();
                if (best == null || best.isEmpty()) {
                    continue;
                }
                hunt = new CoreHunt(deck.choice.label(), mixes(this.statCores.size(), sockets));
                hunt.layout = best.get(0).layout().clone();
                hunt.evaluator = deck.problem.newEvaluator();
                this.hunts.put(index, hunt);
            }
            if (!hunt.sorted()) {
                if (System.nanoTime() >= until) {
                    return;
                }
                this.sortSome(hunt, deck, until);
                if (!hunt.sorted()) {
                    return;
                }
                this.searchTop(index, hunt, deck);
            } else if (!hunt.fullPicked) {
                this.pickFull(hunt);
            }
        }
    }

    /** Each tick: moves your Active deck's plan hunt on (see PlanHunt), within SORT_BUDGET. */
    private void huntPlans() {
        if (this.active < 0 || this.statCores.isEmpty()) {
            return;
        }
        SearchQueue.Deck deck = this.queue.deck(this.active);
        if (deck.full == null || deck.scoring == null) {
            return;
        }
        PlanHunt hunt = this.planHunt;
        if (hunt == null) {
            List<Annealer.Result> best = deck.best();
            if (best == null || best.isEmpty()) {
                return;
            }
            hunt = new PlanHunt(VaultAdapter.corePlans(deck.choice, this.statCores, this.activeSockets));
            hunt.layout = best.get(0).layout().clone();
            hunt.evaluator = deck.problem.newEvaluator();
            this.planHunt = hunt;
        }
        if (!hunt.sorted()) {
            long until = System.nanoTime() + SORT_BUDGET;
            long start = System.nanoTime();
            try {
                while (!hunt.sorted() && System.nanoTime() < until) {
                    hunt.evaluator.planCores(hunt.plans.get(hunt.cursor), 0L);
                    hunt.scores[hunt.cursor] = deck.scoring.score(hunt.evaluator.totals(hunt.layout));
                    hunt.cursor++;
                    this.mixesScored++;
                }
            } catch (RuntimeException e) {
                hunt.cursor = hunt.plans.size();
                java.util.Arrays.fill(hunt.scores, Double.NEGATIVE_INFINITY);
            }
            this.mixesNanos += System.nanoTime() - start;
            if (!hunt.sorted()) {
                return;
            }
            hunt.evaluator = null;
            this.searchPlans(hunt, deck);
        } else if (!hunt.fullPicked) {
            List<PlanDeck> ready = new ArrayList<>();
            for (PlanDeck plan : hunt.searched) {
                SearchQueue.Deck planDeck = this.queue.deck(plan.index());
                if (planDeck.captureError != null) {
                    continue;
                }
                if (planDeck.quick == null) {
                    return;
                }
                ready.add(plan);
            }
            ready.sort((a, b) -> Double.compare(bestScore(this.queue.deck(b.index())), bestScore(this.queue.deck(a.index()))));
            for (int i = 0; i < Math.min(FULL_PLANS, ready.size()); i++) {
                this.queue.wantFull(ready.get(i).index(), this.weights);
            }
            hunt.fullPicked = true;
        }
    }

    /** The sort's top plans become decks with a quick search (a plan of one core is the trial already there). */
    private void searchPlans(PlanHunt hunt, SearchQueue.Deck deck) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < hunt.plans.size(); i++) {
            if (hunt.scores[i] > Double.NEGATIVE_INFINITY) {
                order.add(i);
            }
        }
        order.sort((a, b) -> Double.compare(hunt.scores[b], hunt.scores[a]));
        String base = activeKey(deck.choice, this.queue.usesOtherDecks());
        for (int i = 0; i < order.size() && hunt.searched.size() < QUICK_MIXES; i++) {
            List<ItemStack> cores = hunt.plans.get(order.get(i));
            int index = -1;
            if (cores.size() == 1) {
                for (int trial : this.coreSquares) {
                    if (ItemStack.matches(this.coreTrials.get(trial).core(), cores.get(0))) {
                        index = trial;
                    }
                }
            }
            String key = "";
            if (index < 0) {
                VaultAdapter.DeckChoice choice = VaultAdapter.corePlan(deck.choice, cores);
                if (choice == null) {
                    continue;
                }
                key = base + "|plan|" + choice.label();
                index = this.queue.addBackground(choice);
                SearchQueue.Deck kept = this.activeCache.get(key);
                if (kept != null) {
                    this.queue.adopt(index, kept);
                }
            }
            hunt.searched.add(new PlanDeck(cores, index, key));
        }
    }

    /** Your Active deck's sockets: {free, used, all}. */
    int[] activeSockets() {
        return this.activeSockets;
    }

    /**
     * Whether the Active box shows plans (else only each core alone): two or
     * more free sockets, or a plan of more than one core (an upgrade and an add).
     */
    boolean showPlans() {
        if (this.activeSockets[0] >= 2) {
            return true;
        }
        PlanHunt hunt = this.planHunt;
        if (hunt != null) {
            for (List<ItemStack> plan : hunt.plans) {
                if (plan.size() > 1) {
                    return true;
                }
            }
        }
        return false;
    }

    /** What the plan hunt is doing, for the Active box while there is nothing to show; null once there are plans. */
    String planStatus() {
        PlanHunt hunt = this.planHunt;
        if (this.statCores.isEmpty()) {
            return "No stat cores with you or in the chest.";
        }
        if (hunt == null) {
            return "Waiting for your deck's own search...";
        }
        if (hunt.plans.isEmpty()) {
            return "Nothing it can take: no free socket, and no better core.";
        }
        return null;
    }

    /** How far the plan hunt has got: what it is on, how much is done (0 to 1), and whether a search thread is on it. */
    record HuntProgress(String text, double done, boolean running) {
    }

    /** The plan hunt's progress, for a bar in the Active box; null when it is done (or has nothing to do). */
    HuntProgress planProgress() {
        PlanHunt hunt = this.planHunt;
        if (this.queue == null || this.active < 0 || this.statCores.isEmpty()) {
            return null;
        }
        if (hunt == null) {
            SearchQueue.Deck deck = this.queue.deck(this.active);
            return new HuntProgress("Waiting for your deck's own search", deck.fullProgress(), deck.fullRunning());
        }
        if (hunt.plans.isEmpty()) {
            return null;
        }
        if (!hunt.sorted()) {
            return new HuntProgress("Scoring " + hunt.plans.size() + " plans", hunt.cursor / (double) hunt.plans.size(), true);
        }
        if (hunt.searched.isEmpty()) {
            return null;
        }
        double sum = 0.0;
        int done = 0;
        int count = 0;
        boolean running = false;
        if (!hunt.fullPicked) {
            for (PlanDeck plan : hunt.searched) {
                SearchQueue.Deck deck = this.queue.deck(plan.index());
                count++;
                if (deck.quick != null || deck.captureError != null) {
                    sum += 1.0;
                    done++;
                } else {
                    sum += deck.quickPart;
                    running |= deck.quickRunning();
                }
            }
            return new HuntProgress("Quick searches " + done + "/" + count + (running ? "" : ", waiting for the other searches"),
                sum / Math.max(1, count), running);
        }
        for (PlanDeck plan : hunt.searched) {
            SearchQueue.Deck deck = this.queue.deck(plan.index());
            if (deck.quickOnly || deck.captureError != null) {
                continue;
            }
            count++;
            if (deck.full != null) {
                done++;
            }
            sum += deck.fullProgress();
            running |= deck.fullRunning();
        }
        if (count == 0 || done == count) {
            return null;
        }
        return new HuntProgress("Full searches " + done + "/" + count + (running ? "" : ", waiting for the other searches"),
            sum / count, running);
    }

    /** The best plans found so far, at most three, best first. */
    List<PlanView> activePlans() {
        PlanHunt hunt = this.planHunt;
        if (hunt == null || this.queue == null || this.active < 0) {
            return List.of();
        }
        SearchQueue.Deck activeDeck = this.queue.deck(this.active);
        if (!activeDeck.captured()) {
            return List.of();
        }
        double now = activeDeck.currentScore;
        double layoutAlone = Math.max(0.0, bestScore(activeDeck) - now);
        List<PlanView> out = new ArrayList<>();
        for (PlanDeck plan : hunt.searched) {
            SearchQueue.Deck deck = this.queue.deck(plan.index());
            double score = bestScore(deck);
            if (score > Double.NEGATIVE_INFINITY) {
                boolean rough = deck.full == null;
                out.add(new PlanView(plan.index(), plan.cores(), score - now, layoutAlone, rough));
            }
        }
        out.sort((a, b) -> Double.compare(b.gain(), a.gain()));
        return out.size() > 3 ? out.subList(0, 3) : out;
    }

    /** Every mix of n cores (by position), from 1 to most of them. */
    private static List<int[]> mixes(int n, int most) {
        List<int[]> out = new ArrayList<>();
        for (int size = 1; size <= Math.min(n, most); size++) {
            int[] pick = new int[size];
            for (int i = 0; i < size; i++) {
                pick[i] = i;
            }
            while (true) {
                out.add(pick.clone());
                int i = size - 1;
                while (i >= 0 && pick[i] == n - size + i) {
                    i--;
                }
                if (i < 0) {
                    break;
                }
                pick[i]++;
                for (int j = i + 1; j < size; j++) {
                    pick[j] = pick[j - 1] + 1;
                }
            }
        }
        return out;
    }

    private List<ItemStack> coresOf(int[] mix) {
        List<ItemStack> cores = new ArrayList<>(mix.length);
        for (int i : mix) {
            cores.add(this.statCores.get(i).core());
        }
        return cores;
    }

    /** 1. Scores mixes on the type's core-less best layout until the time is up. */
    private void sortSome(CoreHunt hunt, SearchQueue.Deck deck, long until) {
        long start = System.nanoTime();
        try {
            while (!hunt.sorted() && System.nanoTime() < until) {
                hunt.evaluator.setCores(this.coresOf(hunt.mixes.get(hunt.cursor)), 0L);
                hunt.scores[hunt.cursor] = deck.scoring.score(hunt.evaluator.totals(hunt.layout));
                hunt.cursor++;
                this.mixesScored++;
            }
        } catch (RuntimeException e) {
            // A mix the game's code would not take: none of this type's mixes are tried.
            hunt.cursor = hunt.mixes.size();
            java.util.Arrays.fill(hunt.scores, Double.NEGATIVE_INFINITY);
        }
        long spent = System.nanoTime() - start;
        hunt.sortNanos += spent;
        this.mixesNanos += spent;
        if (hunt.sorted()) {
            hunt.evaluator = null;
            // Dev: the sort of this type's mixes, on the client thread in slices of SORT_BUDGET per tick.
            BestLog.add(new BestLog.Entry(this.queue.session(), this.queue.sinceBegin(), "sort", "core mixes", hunt.typeLabel,
                deck.problem.slotCount(), deck.problem.kindCount(), 0, 0, 0, Double.NaN, hunt.sortNanos / 1.0e6, 0.0,
                Double.NaN, 0, 1, hunt.mixes.size(), "vault"));
        }
    }

    private String comboKey(int typeIndex, List<ItemStack> cores) {
        StringBuilder key = new StringBuilder(this.key(typeIndex));
        for (ItemStack core : cores) {
            key.append('|').append(core.getTag());
        }
        return key.toString();
    }

    /** 2. The sort's top mixes become decks with a quick search, in the background. */
    private void searchTop(int typeIndex, CoreHunt hunt, SearchQueue.Deck deck) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < hunt.mixes.size(); i++) {
            if (hunt.scores[i] > Double.NEGATIVE_INFINITY) {
                order.add(i);
            }
        }
        order.sort((a, b) -> Double.compare(hunt.scores[b], hunt.scores[a]));
        for (int i = 0; i < Math.min(QUICK_MIXES, order.size()); i++) {
            List<ItemStack> cores = this.coresOf(hunt.mixes.get(order.get(i)));
            String key = this.comboKey(typeIndex, cores);
            Integer index = this.comboIndex.get(key);
            if (index == null) {
                index = this.queue.addBackground(VaultAdapter.withCores(deck.choice, cores));
                this.comboIndex.put(key, index);
            }
            hunt.searched.add(new Combo(cores, index));
        }
    }

    /** 3. Once their quick searches are in, the best FULL_MIXES get a full search. */
    private void pickFull(CoreHunt hunt) {
        List<Combo> ready = new ArrayList<>();
        for (Combo combo : hunt.searched) {
            SearchQueue.Deck deck = this.queue.deck(combo.index());
            if (deck.captureError != null) {
                continue;
            }
            if (deck.quick == null) {
                return;
            }
            ready.add(combo);
        }
        ready.sort((a, b) -> Double.compare(bestScore(this.queue.deck(b.index())), bestScore(this.queue.deck(a.index()))));
        for (int i = 0; i < Math.min(FULL_MIXES, ready.size()); i++) {
            this.queue.wantFull(ready.get(i).index(), this.weights);
        }
        hunt.fullPicked = true;
    }

    private static double bestScore(SearchQueue.Deck deck) {
        List<Annealer.Result> results = deck.best();
        return results == null || results.isEmpty() ? Double.NEGATIVE_INFINITY : results.get(0).score();
    }

    /** The best mix found so far for a deck type, or null (none searched yet). */
    private Combo bestCombo(CoreHunt hunt) {
        Combo best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Combo combo : hunt.searched) {
            double score = bestScore(this.queue.deck(combo.index()));
            if (score > bestScore) {
                bestScore = score;
                best = combo;
            }
        }
        return best;
    }

    /** Whether the hunt has more to do: the sort, quick searches, or full ones. */
    private boolean huntRough(CoreHunt hunt) {
        if (!hunt.fullPicked) {
            return true;
        }
        for (Combo combo : hunt.searched) {
            SearchQueue.Deck deck = this.queue.deck(combo.index());
            if (!deck.quickOnly && deck.full == null && deck.captureError == null) {
                return true;
            }
        }
        return false;
    }

    /** For the status: how the hunts are getting on, or null when there are none. */
    String coreHuntStatus() {
        if (this.queue == null || this.hunts.isEmpty()) {
            return null;
        }
        int[] n = this.queue.backgroundCounts();
        return "Core mixes: " + this.mixesScored + " scored in " + (this.mixesNanos / 1_000_000L) + " ms; quick "
            + n[1] + "/" + n[0] + ", full " + n[3] + "/" + n[2] + ".";
    }

    private static boolean sameCores(List<VaultAdapter.StatCore> a, List<VaultAdapter.StatCore> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!ItemStack.matches(a.get(i).core(), b.get(i).core())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Only your Active deck changed: the hunts' mixes keep their results (their
     * cards are every card you have, whichever deck is Active).
     */
    private void carryHunts(SearchQueue previous, Map<Integer, CoreHunt> oldHunts) {
        for (CoreHunt old : oldHunts.values()) {
            if (!old.sorted() || old.searched.isEmpty()) {
                continue;
            }
            int typeIndex = -1;
            for (int index : this.squares) {
                if (this.queue.deck(index).choice.label().equals(old.typeLabel)) {
                    typeIndex = index;
                }
            }
            if (typeIndex < 0) {
                continue;
            }
            CoreHunt hunt = new CoreHunt(old.typeLabel, old.mixes);
            System.arraycopy(old.scores, 0, hunt.scores, 0, old.scores.length);
            hunt.cursor = old.cursor;
            hunt.sortNanos = old.sortNanos;
            hunt.fullPicked = old.fullPicked;
            for (Combo combo : old.searched) {
                SearchQueue.Deck oldDeck = previous.deck(combo.index());
                int index = this.queue.addBackground(oldDeck.choice);
                this.queue.adopt(index, oldDeck);
                if (!oldDeck.quickOnly) {
                    this.queue.wantFull(index, this.weights);
                }
                this.comboIndex.put(this.comboKey(typeIndex, combo.cores()), index);
                hunt.searched.add(new Combo(combo.cores(), index));
            }
            this.hunts.put(typeIndex, hunt);
        }
    }

    /** The bracketed number clicked: that type with those cores into the gold deck. */
    private void loadCombo(int typeIndex, Combo combo) {
        OptimizerOverlay.click();
        this.selectedKey = this.key(typeIndex);
        this.goldCores = new ArrayList<>(combo.cores());
        this.showGold();
    }

    private static List<ItemStack> copies(List<ItemStack> stacks) {
        List<ItemStack> out = new ArrayList<>(stacks.size());
        for (ItemStack stack : stacks) {
            out.add(stack.copy());
        }
        return out;
    }

    /** The same stacks in the same places. */
    private static boolean sameStacks(List<ItemStack> a, List<ItemStack> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!ItemStack.matches(a.get(i), b.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static List<String> signatures(List<ItemStack> stacks) {
        List<String> out = new ArrayList<>(stacks.size());
        for (ItemStack stack : stacks) {
            out.add(VaultAdapter.deckSignature(stack));
        }
        return out;
    }

    /** The same decks (by signature), wherever they are now. */
    private static boolean sameDecks(List<String> a, List<String> b) {
        List<String> left = new ArrayList<>();
        for (String signature : b) {
            if (!signature.isEmpty()) {
                left.add(signature);
            }
        }
        for (String signature : a) {
            if (!signature.isEmpty() && !left.remove(signature)) {
                return false;
            }
        }
        return left.isEmpty();
    }

    /** The cache key for a deck that was Active: what it is, where it is, and whether it may borrow cards. */
    private static String activeKey(VaultAdapter.DeckChoice choice, boolean otherDecks) {
        return VaultAdapter.deckSignature(choice.stack()) + "|" + choice.where() + "|" + otherDecks;
    }

    /** Keeps the finished searches of the Active deck (and its core trials) of the search being replaced. */
    private void keepActive(SearchQueue previous) {
        if (this.active < 0 || this.active >= previous.decks().size()) {
            return;
        }
        SearchQueue.Deck deck = previous.deck(this.active);
        String key = activeKey(deck.choice, previous.usesOtherDecks());
        if (deck.quick != null && deck.full != null) {
            this.activeCache.put(key, deck);
        }
        for (int index : this.coreSquares) {
            SearchQueue.Deck trial = previous.deck(index);
            if (trial.quick != null && trial.full != null) {
                this.activeCache.put(key + "|core|" + trial.choice.label(), trial);
            }
        }
        if (this.planHunt != null) {
            for (PlanDeck plan : this.planHunt.searched) {
                SearchQueue.Deck planDeck = previous.deck(plan.index());
                if (!plan.key().isEmpty() && planDeck.quick != null && (planDeck.full != null || planDeck.quickOnly)) {
                    this.activeCache.put(plan.key(), planDeck);
                }
            }
        }
    }

    /**
     * Shows a new Active deck (or none) before its search starts: the old Active
     * deck's results are kept for later, and nothing is shown for the new one
     * until it is searched.
     */
    private void switchNow(String placement) {
        if (this.queue != null) {
            this.keepActive(this.queue);
        }
        this.active = -1;
        this.planHunt = null;
        this.placement = placement;
        this.activeWaiting = placement.equals("SLOT");
    }

    /** Whether the Active deck is shown but not searched yet (it waits for an empty cursor). */
    boolean activeWaiting() {
        return this.activeWaiting;
    }

    /** When a waiting Active deck will be searched. */
    String waitingWhen() {
        return this.menu != null && !this.menu.getCarried().isEmpty() ? "searched once your cursor is empty." : "starting its search...";
    }

    /** Reads the decks and starts searching them. */
    private void start() {
        this.start(null);
    }

    /**
     * As above. With previous (the search being replaced, when only the Active
     * deck changed), deck types it finished searching keep their results: their
     * cards are every card you have, whichever deck is Active.
     */
    private void start(SearchQueue previous) {
        if (previous == null) {
            // From scratch: what was kept was found with other cards, cores or weights.
            this.activeCache.clear();
        } else {
            this.keepActive(previous);
        }
        Map<Integer, CoreHunt> oldHunts = new java.util.LinkedHashMap<>(this.hunts);
        List<VaultAdapter.StatCore> oldCores = this.statCores;
        this.hunts.clear();
        this.close();
        this.started = true;
        this.message = null;
        this.weights = Weights.load(this.configFile);
        this.settingsChanged = false;
        this.strip.reset();
        this.decksAtStart = copies(VaultAdapter.yourDecks(this.menu, this.mc.player));
        this.decksSeen = this.decksAtStart;
        this.signaturesAtStart = signatures(this.decksAtStart);
        this.signaturesSeen = this.signaturesAtStart;
        this.active = -1;
        this.decksRead = null;
        this.squares.clear();
        this.coreSquares.clear();
        this.coreTrials.clear();
        this.comboIndex.clear();
        this.statCores = VaultAdapter.statCores(this.mc.player, ClientHooks.chestCores(this.menu));

        List<VaultAdapter.DeckChoice> all = VaultAdapter.deckChoices(this.menu, this.mc.player, List.of());
        List<VaultAdapter.DeckChoice> choices = new ArrayList<>();
        // Your decks: the binder slot's, your Curio slot's, and those in your inventory.
        VaultAdapter.DeckChoice slotChoice = null;
        this.curioDeck = null;
        this.inventoryDecks.clear();
        for (VaultAdapter.DeckChoice choice : all) {
            if (choice.isPreview() || choice.isCoreTrial()) {
                continue;
            }
            if (choice.inBinder()) {
                slotChoice = choice;
            } else if (choice.label().startsWith("Equipped")) {
                this.curioDeck = choice;
            } else if (choice.label().startsWith("Inventory")) {
                this.inventoryDecks.add(choice);
            }
        }
        // The Active deck: the one you picked, if it is still there; never another one in its place.
        VaultAdapter.DeckChoice activeDeck = null;
        this.placement = "NONE";
        if (this.activeKey.equals("slot") && slotChoice != null) {
            activeDeck = slotChoice;
            this.placement = "SLOT";
        } else if (this.activeKey.equals("curio") && this.curioDeck != null) {
            activeDeck = this.curioDeck;
            this.placement = "CURIO";
        } else if (this.activeKey.startsWith("inv:")) {
            int n = Integer.parseInt(this.activeKey.substring(4));
            if (n < this.inventoryDecks.size()) {
                activeDeck = this.inventoryDecks.get(n);
                this.placement = "INVENTORY";
            }
        }
        if (activeDeck == null) {
            this.activeKey = "none";
        }
        this.activeKeyAtStart = this.activeKey;
        this.activeWaiting = false;
        this.coverQueue = null;
        this.coverScroll.offset = 0;
        if (activeDeck != null) {
            this.active = 0;
            choices.add(activeDeck);
        }
        for (VaultAdapter.DeckChoice choice : all) {
            if (choice.isPreview()) {
                this.squares.add(choices.size());
                choices.add(choice);
            }
        }
        if (activeDeck != null) {
            // Stat cores you carry or keep in the chest by the binder, tried in your Active deck
            // (by Vault's rules: a free socket, or better than its own); shown in the Active box.
            for (VaultAdapter.CoreTrial trial : VaultAdapter.statCoreTrials(activeDeck, this.mc.player, ClientHooks.chestCores(this.menu))) {
                this.coreSquares.add(choices.size());
                this.coreTrials.put(choices.size(), trial);
                choices.add(trial.trial());
            }
        }
        if (choices.isEmpty()) {
            this.message = "No deck types found in the pack's decks.json.";
            return;
        }
        List<VaultAdapter.Sourced> spare = new ArrayList<>();
        if (this.mc.player != null) {
            for (ItemStack stack : this.mc.player.getInventory().items) {
                if (VaultAdapter.isCard(stack)) {
                    spare.add(new VaultAdapter.Sourced(stack.copy(), "Inventory"));
                }
            }
        }
        spare.addAll(this.cache.sourced());
        this.autoCaps = OptimizerOverlay.readAutoCaps(this.mc.player);
        // Stats only for now: required cards and the Bounty target are left out (see SearchQueue).
        this.queue = new SearchQueue(choices, spare, this.autoCaps, this.weights, true, true);
        // Dev: every search Best runs goes to config/vhdeckopt-best-log.csv (see BestLog).
        this.queue.logToBestLog();
        // Previews may use every card you have: the cards in all your decks (the binder's slot, the
        // one you wear, those in your inventory) exist whichever slot their deck is in. So this pool is
        // the same whichever deck is Active. Your Active deck's own layouts keep to the binder, your
        // inventory and its own cards: Apply cannot take cards out of another deck.
        List<VaultAdapter.Sourced> inDecks = new ArrayList<>();
        int slotCards = 0;
        int wornCards = 0;
        int inventoryCards = 0;
        int inventoryDecks = 0;
        for (VaultAdapter.DeckChoice choice : all) {
            if (choice.isPreview() || choice.isCoreTrial()) {
                continue;
            }
            List<ItemStack> cards = VaultAdapter.deckCards(choice);
            for (ItemStack card : cards) {
                inDecks.add(new VaultAdapter.Sourced(card, choice.label()));
            }
            if (choice.inBinder()) {
                slotCards += cards.size();
            } else if (choice.label().startsWith("Equipped")) {
                wornCards += cards.size();
            } else {
                inventoryCards += cards.size();
                inventoryDecks++;
            }
        }
        this.queue.previewCards(inDecks);
        if (previous != null) {
            for (int index : this.squares) {
                VaultAdapter.DeckChoice choice = this.queue.deck(index).choice;
                for (SearchQueue.Deck old : previous.decks()) {
                    if (old.choice.isPreview() && old.choice.label().equals(choice.label())) {
                        this.queue.adopt(index, old);
                        break;
                    }
                }
            }
            if (sameCores(oldCores, this.statCores)) {
                this.carryHunts(previous, oldHunts);
            }
        }
        this.planHunt = null;
        this.activeSockets = new int[]{0, 0, 0};
        if (this.active >= 0) {
            VaultAdapter.corePlans(this.queue.deck(this.active).choice, this.statCores, this.activeSockets);
        }
        if (this.active >= 0) {
            // A deck that was Active before, unchanged and in the same place: its search is already done.
            String key = activeKey(this.queue.deck(this.active).choice, this.queue.usesOtherDecks());
            SearchQueue.Deck kept = this.activeCache.get(key);
            if (kept != null) {
                this.queue.adopt(this.active, kept);
            }
            for (int index : this.coreSquares) {
                kept = this.activeCache.get(key + "|core|" + this.queue.deck(index).choice.label());
                if (kept != null) {
                    this.queue.adopt(index, kept);
                }
            }
        }
        List<VaultAdapter.DeckChoice> yourDecks = new ArrayList<>();
        for (VaultAdapter.DeckChoice choice : all) {
            if (!choice.isPreview() && !choice.isCoreTrial()) {
                yourDecks.add(choice);
            }
        }
        // For "Cards from my other decks": your Active deck's layouts may use them when it is on.
        this.queue.otherDecks(yourDecks);
        this.decksRead = "Read your decks: " + inDecks.size() + " cards (slot " + slotCards + ", Curio " + wornCards
            + ", " + inventoryDecks + (inventoryDecks == 1 ? " deck" : " decks") + " in your inventory " + inventoryCards + ").";
        // The Active deck's full search goes first; a square clicked later jumps the queue.
        int focus = this.selectedIndex();
        this.queue.focus(this.active >= 0 ? this.active : Math.max(focus, 0), this.weights);
        this.queue.begin();
    }

    /** The Active deck's colour: cyan in the binder slot, magenta in your Curio slot, pink in your inventory. */
    int activeColour() {
        return switch (this.placement) {
            case "CURIO" -> BinderLayout.MAGENTA;
            case "INVENTORY" -> BinderLayout.PINK;
            case "SLOT" -> BinderLayout.CYAN;
            default -> 0xFF55566A;
        };
    }

    /** "the deck in the slot", "your Curio deck", "your inventory deck". */
    String activeDescription() {
        return switch (this.placement) {
            case "CURIO" -> "your Curio deck";
            case "INVENTORY" -> "your inventory deck";
            case "SLOT" -> "the deck in the slot";
            default -> "no deck";
        };
    }

    /** The Active deck's label: "In binder: ...", "Curio: ...", "Inventory: ...". */
    private String activeLabel() {
        if (this.activeWaiting) {
            return "In binder: " + this.waitingWhen();
        }
        if (this.queue == null || this.active < 0) {
            return "No Active deck: click Binder, Equipt or Held Deck.";
        }
        String label = this.queue.deck(this.active).choice.label();
        return label.startsWith("Equipped: ") ? "Curio: " + label.substring("Equipped: ".length()) : label;
    }

    /**
     * The cyan trim on the binder deck slot's three open edges, one unit outside
     * Vault's frame and stepped round its two rounded corners: bright when its
     * deck is Active, dim otherwise. Solid colours (the dim one mixed with the
     * screen's grey), so nothing drawn around it can change how it blends.
     */
    private void drawSlotTrim(PoseStack pose, AbstractContainerScreen<?> screen) {
        net.minecraft.world.inventory.Slot slot = VaultAdapter.binderDeckSlot(this.menu);
        if (slot == null) {
            return;
        }
        // Vault's frame round the slot: its outline 5 out from the item on every side
        // (top row t, right column r, bottom row b), each corner cut by two steps.
        int t = screen.getGuiTop() + slot.y - 5;
        int b = screen.getGuiTop() + slot.y + 20;
        int r = screen.getGuiLeft() + slot.x + 20;
        int left = screen.getGuiLeft() + 226;
        int colour = this.placement.equals("SLOT") ? BinderLayout.CYAN : 0xFF4D8494;
        GuiComponent.fill(pose, left, t - 1, r - 1, t, colour);
        GuiComponent.fill(pose, r - 1, t, r, t + 1, colour);
        GuiComponent.fill(pose, r, t + 1, r + 1, t + 2, colour);
        GuiComponent.fill(pose, r + 1, t + 2, r + 2, b - 1, colour);
        GuiComponent.fill(pose, r, b - 1, r + 1, b, colour);
        GuiComponent.fill(pose, r - 1, b, r, b + 1, colour);
        GuiComponent.fill(pose, left, b + 1, r - 1, b + 2, colour);
    }

    /** The "?" drawn in the ghost grid's cells, columns 2 to 6 of 9. */
    private static final String[] GHOST_MARK = {".XXX.", "X...X", "...X.", "..X..", ".....", "..X.."};

    /**
     * The recessed tray where the Active deck goes, with a faint grid on Vault's
     * own card positions (so any deck's cards land on its cells), and a second
     * tray, with blank lines, for its text. The grid is the largest deck's
     * (decks.json: at most 9 wide and 6 tall), a full 9 by 6. Always there,
     * under the Active deck; with none, drawn over Vault's hidden deck, with a
     * "?" in the grid (mark).
     */
    private void drawTray(PoseStack pose, AbstractContainerScreen<?> screen, boolean mark) {
        this.drawTray(pose, screen, 0, mark, false);
    }

    /** A tray, dx across from the Active deck's: 0 for it, the preview's offset for the preview's. */
    private void drawTray(PoseStack pose, AbstractContainerScreen<?> screen, int dx, boolean mark, boolean tab) {
        int gx = screen.getGuiLeft() + dx;
        int gy = screen.getGuiTop();
        int left = gx + BinderLayout.STATS_LEFT;
        int right = gx + BinderLayout.STATS_RIGHT;
        int statsTop = BinderLayout.statsTop(screen);
        int statsBottom = BinderLayout.vaultBottom(screen);
        // The deck tray is Vault's frame for the largest deck (9 by 6): 7 out from its first card
        // (y = 108 - 6*18 = 0 from the corner point), so it starts at -7 and ends where the deck area does.
        // Each tray reaches one unit past Vault's deck area and text box on every side, into the
        // gaps round them, so a rim of it shows round the deck: a holder, not just a backing.
        recessed(pose, left - 1, gy - 8, right + 1, statsTop);
        recessed(pose, left - 1, statsTop, right + 1, statsBottom + 1);
        int[] bars = {110, 130, 90, 64};
        for (int i = 0; i < bars.length; i++) {
            int by = statsTop + 10 + i * 14;
            GuiComponent.fill(pose, left + 10, by, left + 10 + bars[i], by + 5, 0xFF2C2D36);
        }
        // Vault's card positions for a deck W wide and H tall: x = 42 - W*18 + column*18,
        // y = 108 - H*18 + row*18 from the corner point (see drawDeck); here W = 9, H = 6.
        int order = 0;
        for (int row = 0; row < 6; row++) {
            for (int column = 0; column < 9; column++) {
                if (tab && row == 0 && column < 2) {
                    // Under the tab: no deck has cards there.
                    continue;
                }
                int cx = gx + 42 - 9 * CELL + column * CELL - 1;
                int cy = gy + 108 - 6 * CELL + row * CELL - 1;
                int markColumn = column - 2;
                if (mark && markColumn >= 0 && markColumn < 5 && GHOST_MARK[row].charAt(markColumn) == 'X') {
                    // Brighter along the "?", fading from its top to its dot.
                    float a = 0.20F - order * 0.012F;
                    order++;
                    GuiComponent.fill(pose, cx, cy, cx + CELL - 1, cy + CELL - 1, ((int) (a * 0.6F * 255) << 24) | 0xFFFFFF);
                    int inner = CELL - 3;
                    for (int line = 0; line < inner; line++) {
                        float alpha = a * (1.0F - 0.55F * line / (inner - 1));
                        GuiComponent.fill(pose, cx + 1, cy + 1 + line, cx + CELL - 2, cy + 2 + line, ((int) (alpha * 255) << 24) | 0xFFFFFF);
                    }
                } else {
                    GuiComponent.fill(pose, cx, cy, cx + CELL - 1, cy + CELL - 1, 0x0DFFFFFF);
                    GuiComponent.fill(pose, cx + 1, cy + 1, cx + CELL - 2, cy + CELL - 2, 0x06FFFFFF);
                }
            }
        }
    }

    /** A panel sunk into the screen: dark top and left edges, light bottom and right. */
    private static void recessed(PoseStack pose, int x0, int y0, int x1, int y1) {
        GuiComponent.fill(pose, x0, y0, x1, y1, 0xFF1C1D24);
        GuiComponent.fill(pose, x0, y0, x1, y0 + 2, 0xFF0B0B0F);
        GuiComponent.fill(pose, x0, y0, x0 + 2, y1, 0xFF0B0B0F);
        GuiComponent.fill(pose, x0, y1 - 2, x1, y1, 0xFF3A3B46);
        GuiComponent.fill(pose, x1 - 2, y0, x1, y1, 0xFF3A3B46);
    }

    /** Whether Vault's own deck (cards and text) is hidden: always, unless the binder slot's deck is the Active one. */
    private boolean hidesVaultDeck() {
        return !this.placement.equals("SLOT");
    }

    /** Whether the Active deck is drawn over Vault's deck area (it is not the deck in the binder's slot). */
    private boolean covers() {
        return this.placement.equals("CURIO") || this.placement.equals("INVENTORY");
    }

    /** How far the Best column is scrolled (pixels), and its clip {right, top, bottom} as last drawn. */
    private int columnScroll;
    private int[] columnClip = {0, 0, 0};

    /** Whether Vault's deck slots are switched off by us (see syncVaultDeck). */
    private boolean vaultDeckHidden;

    /**
     * Before each frame: while a Curio or inventory deck is drawn over Vault's
     * deck area, Vault's own deck slots are switched off (on this side only), so
     * it draws nothing of the slot's deck there, whatever its shape: Vault
     * sizes its deck panel from the slots that are on, and skips it when none
     * are. Switched-off slots can't be clicked. Otherwise they are put back by
     * Vault's own rule (a slot is on when the slot's deck has it).
     */
    void syncVaultDeck(AbstractContainerScreen<?> screen) {
        if (!(this.menu instanceof iskallia.vault.container.CardBinderContainer binder) || screen.getMenu() != this.menu) {
            return;
        }
        boolean hide = BinderLayout.isPlaced(screen) && this.hidesVaultDeck();
        if (!hide && !this.vaultDeckHidden) {
            return;
        }
        List<iskallia.vault.container.inventory.CardDeckContainerMenu.DeckSlot> slots = binder.getDeckSlots();
        if (hide) {
            for (var slot : slots) {
                slot.setActive(false);
            }
        } else {
            var deck = binder.getDeckContainer();
            for (int i = 0; i < slots.size(); i++) {
                slots.get(i).setActive(deck != null && deck.getSlotMapping().containsKey(i));
            }
        }
        this.vaultDeckHidden = hide;
    }

    /** Makes a deck Active ("slot", "curio", "inv:<n>"); picking the Active one again leaves none Active. */
    private void pickActive(String key) {
        OptimizerOverlay.click();
        this.listOpen = false;
        this.activeKey = key.equals(this.activeKey) ? "none" : key;
        this.strip.clearPreview();
        // Only the Active deck changed: the deck types keep their results, unless the settings changed too.
        this.start(this.settingsChanged ? null : this.queue);
    }

    /** What a square previews, as a key that survives a new search. */
    private String key(int index) {
        return "type:" + this.queue.deck(index).choice.type();
    }

    /** What the preview shows: "type:<id>" (its cores aside), or "" for none. */
    String selectedKey() {
        return this.selectedKey;
    }

    /** The previewed deck type's or core's name, or "" for none. */
    String selectedName() {
        int index = this.selectedIndex();
        return index < 0 ? "" : this.previewName(index);
    }

    /** The queue index of the picked deck type's square (its cores aside), or -1. */
    private int baseIndex() {
        if (this.queue == null || this.selectedKey.isEmpty()) {
            return -1;
        }
        for (int index : this.squares) {
            if (this.key(index).equals(this.selectedKey)) {
                return index;
            }
        }
        return -1;
    }

    /**
     * The queue index of the gold deck: the picked deck type, with the cores
     * picked for it (added to the search the first time that mix is picked),
     * or -1.
     */
    int selectedIndex() {
        int base = this.baseIndex();
        if (base < 0 || this.goldCores.isEmpty()) {
            return base;
        }
        StringBuilder combo = new StringBuilder(this.selectedKey);
        for (ItemStack core : this.goldCores) {
            combo.append('|').append(core.getTag());
        }
        Integer index = this.comboIndex.get(combo.toString());
        if (index == null) {
            index = this.queue.add(VaultAdapter.withCores(this.queue.deck(base).choice, this.goldCores));
            this.comboIndex.put(combo.toString(), index);
        }
        return index;
    }

    /** The most sockets the picked deck type can have (0 if none, or nothing picked). */
    private int goldSockets() {
        int base = this.baseIndex();
        return base < 0 ? 0 : Math.max(0, this.queue.deck(base).choice.sockets());
    }

    private void select(int index) {
        OptimizerOverlay.click();
        String key = this.key(index);
        if (key.equals(this.selectedKey)) {
            // The picked one: shown again if it was hidden (or an Active layout had the spot), else unpicked.
            if (this.goldHidden || this.strip.preview() != null) {
                this.showGold();
            } else {
                this.unselect();
            }
            return;
        }
        this.selectedKey = key;
        // Its cores carry over, as many as fit.
        int sockets = this.goldSockets();
        if (this.goldCores.size() > sockets) {
            this.goldCores = new ArrayList<>(this.goldCores.subList(0, sockets));
        }
        this.showGold();
    }

    /** No gold deck: nothing in the preview from Best, its cores gone too. */
    private void unselect() {
        this.selectedKey = "";
        this.goldCores = new ArrayList<>();
        this.goldHidden = false;
    }

    /** The gold deck into the preview spot (over any Active layout there): it was just clicked. */
    void showGold() {
        this.goldHidden = false;
        this.hadLayoutPreview = false;
        this.strip.clearPreview();
    }

    /** The gold deck's holder (or its shown Preview layouts row) clicked: out of the preview spot, still picked, ready to come back. */
    void hideGold() {
        this.goldHidden = true;
    }

    /** Whether the gold deck is what the preview spot shows. */
    boolean goldShown() {
        return !this.selectedKey.isEmpty() && !this.goldHidden && this.strip.preview() == null;
    }

    /**
     * A core clicked in Best: into the gold deck. A plain click puts it in the
     * first socket (replacing what is there), shift-click in the next empty
     * socket. One of each kind, as in Vault.
     */
    private void clickCore(VaultAdapter.StatCore core, boolean shift) {
        int sockets = this.goldSockets();
        if (sockets == 0) {
            return;
        }
        List<ItemStack> cores = new ArrayList<>(this.goldCores);
        int at = -1;
        for (int i = 0; i < cores.size(); i++) {
            if (core.kind().equals(VaultAdapter.coreKind(cores.get(i)))) {
                at = i;
            }
        }
        if (shift) {
            if (at >= 0 || cores.size() >= sockets) {
                return;
            }
            cores.add(core.core());
        } else if (cores.isEmpty()) {
            cores.add(core.core());
        } else {
            if (at > 0) {
                return;
            }
            cores.set(0, core.core());
        }
        OptimizerOverlay.click();
        this.goldCores = cores;
        this.showGold();
    }

    /** A socket of the gold deck clicked: its core comes out. */
    private void clickSocket(int socket) {
        if (socket < this.goldCores.size()) {
            OptimizerOverlay.click();
            List<ItemStack> cores = new ArrayList<>(this.goldCores);
            cores.remove(socket);
            this.goldCores = cores;
            this.showGold();
        }
    }

    /** Your Active deck's core trials (Vault's rules), for the Active box: their queue indices. */
    List<Integer> activeCoreTrials() {
        return this.coreSquares;
    }

    VaultAdapter.CoreTrial coreTrial(int index) {
        return this.coreTrials.get(index);
    }

    /** A trial's gain over your Active deck as it is, as Best's squares show it. */
    Gain trialGain(int index) {
        SearchQueue.Deck activeDeck = this.active >= 0 ? this.queue.deck(this.active) : null;
        Double activeScore = activeDeck == null ? Double.valueOf(Double.NaN) : activeDeck.captured() ? Double.valueOf(activeDeck.currentScore) : null;
        return gain(this.queue.deck(index), activeScore);
    }

    // ---- For the strip above the binder ----

    SearchQueue queue() {
        return this.queue;
    }

    int activeIndex() {
        return this.active;
    }

    /** A read deck type's problem (for its list of stats), or null while none is read yet. */
    VaultAdapter.DeckProblem anyProblem() {
        if (this.queue == null) {
            return null;
        }
        for (int index : this.squares) {
            SearchQueue.Deck deck = this.queue.deck(index);
            if (deck.captured()) {
                return deck.problem;
            }
        }
        return null;
    }

    Weights weights() {
        return this.weights;
    }

    Map<String, AutoCap> autoCaps() {
        return this.autoCaps;
    }

    AbstractContainerMenu menu() {
        return this.menu;
    }

    BinderCache cache() {
        return this.cache;
    }

    String decksRead() {
        return this.decksRead;
    }

    boolean settingsChanged() {
        return this.settingsChanged;
    }

    /** A weight or cap changed: save it for both panels, and light Re-run. */
    void weightsChanged() {
        this.weights.save(this.configFile);
        this.settingsChanged = true;
    }

    /** Searches every deck again with the current weights and caps. */
    void rerun() {
        if (this.queue != null && (!this.hunts.isEmpty() || this.planHunt != null)) {
            // The core mixes were sorted with the old weights: start over.
            this.start();
        } else if (this.queue != null) {
            this.settingsChanged = false;
            // Kept searches were scored with the old weights.
            this.activeCache.clear();
            this.queue.restart(this.weights);
        }
    }

    /** The server's answer to Apply. When cards moved, read everything again. */
    void applyResult(boolean applied, String text) {
        this.strip.applyResult(applied, text);
        if (applied) {
            ClientHooks.requestBinder();
            this.restartIn = ClientHooks.serverSendsBinder() ? 60 : SETTLE_TICKS;
            this.restartFull = true;
        }
    }

    // ---- Input ----

    /** A click: true when it was ours (on our boxes or the preview marker), so Vault must not see it. */
    boolean mouseClicked(AbstractContainerScreen<?> screen, double mouseX, double mouseY) {
        for (Region region : this.overRegions) {
            if (region.contains(mouseX, mouseY)) {
                region.action().run();
                return true;
            }
        }
        boolean hidden = this.hidesVaultAt(screen, mouseX, mouseY);
        if (this.listOpen && !inside(mouseX, mouseY, screen.getGuiLeft() + BinderLayout.DECKS_X, screen.getGuiTop() + BinderLayout.INVENTORY_Y,
            BinderLayout.DECK_SQUARE, BinderLayout.DECK_SQUARE)) {
            this.listOpen = false;
        }
        if (this.strip.mouseClicked(mouseX, mouseY)) {
            return true;
        }
        for (Region region : this.regions) {
            if (region.contains(mouseX, mouseY)) {
                region.action().run();
                return true;
            }
        }
        return hidden || BinderLayout.over(screen, mouseX, mouseY);
    }

    boolean keyPressed(int key) {
        return this.strip.keyPressed(key);
    }

    boolean charTyped(char c) {
        return this.strip.charTyped(c);
    }

    boolean scroll(AbstractContainerScreen<?> screen, double delta, double mouseX, double mouseY) {
        if (!BinderLayout.isPlaced(screen)) {
            return false;
        }
        if (mouseX < this.columnClip[0] && mouseY >= this.columnClip[1] && mouseY < this.columnClip[2]) {
            this.columnScroll = Math.max(0, this.columnScroll - (int) Math.signum(delta) * 12);
            return true;
        }
        if (inside(mouseX, mouseY, BinderLayout.previewLeft(screen), BinderLayout.statsTop(screen),
            BinderLayout.previewRight(screen) - BinderLayout.previewLeft(screen), BinderLayout.vaultBottom(screen) - BinderLayout.statsTop(screen))) {
            if (this.previewScroll.lines > this.previewScroll.rows) {
                this.previewScroll.offset -= (int) Math.signum(delta);
            }
            return true;
        }
        if (this.covers() && inside(mouseX, mouseY, screen.getGuiLeft() + BinderLayout.STATS_LEFT, BinderLayout.statsTop(screen),
            BinderLayout.PREVIEW_W, BinderLayout.vaultBottom(screen) - BinderLayout.statsTop(screen))) {
            if (this.coverScroll.lines > this.coverScroll.rows) {
                this.coverScroll.offset -= (int) Math.signum(delta);
            }
            return true;
        }
        return this.strip.scroll(delta, mouseX, mouseY, screen);
    }

    /** Whether the mouse is over anything of ours. */
    boolean over(AbstractContainerScreen<?> screen, double mouseX, double mouseY) {
        if (this.strip.over(mouseX, mouseY) || this.hidesVaultAt(screen, mouseX, mouseY)) {
            return true;
        }
        for (Region region : this.regions) {
            if (region.contains(mouseX, mouseY)) {
                return true;
            }
        }
        return BinderLayout.over(screen, mouseX, mouseY);
    }

    // ---- Drawing ----

    /**
     * Draws the Best column, the preview and its name line. Called just after
     * Vault's background, so every part of the binder is drawn over it; the
     * tooltip, if any, is drawn later by renderTooltip.
     */
    void render(PoseStack pose, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        this.regions.clear();
        this.tooltip = null;
        if (!BinderLayout.isPlaced(screen)) {
            return;
        }
        Font font = this.mc.font;
        // The deck's tray, under everything Vault draws: the Active deck sits in it.
        this.drawTray(pose, screen, false);
        int columnW = BinderLayout.columnRight(screen);
        int x = 6;
        int y = 6;

        // Tabs: Best, and Betterer for later (under Best when the column is too narrow for both).
        this.tab(pose, font, x, y, 44, "Best", true);
        int bx = x + 48;
        if (bx + 56 > columnW - 4) {
            bx = x;
            y += 22;
        }
        this.tab(pose, font, bx, y, 56, "Betterer", false);
        if (bx + 62 + font.width("(later)") <= columnW - 4) {
            font.draw(pose, "(later)", bx + 62, y + 4, DIM);
        }
        y += 22;

        // Everything under the tabs scrolls (mouse wheel), clipped to the column above the bottom row,
        // so it fits however short or narrow the window. Out of sight is out of reach: no hover, no clicks.
        int clipTop = y - 2;
        int clipBottom = screen.height - BinderLayout.JEI_ROW - 2;
        boolean mouseIn = mouseX >= 0 && mouseX < columnW && mouseY >= clipTop && mouseY < clipBottom;
        int firstRegion = this.regions.size();
        com.mojang.blaze3d.platform.Window window = this.mc.getWindow();
        double guiScale = window.getGuiScale();
        RenderSystem.enableScissor(0, (int) (window.getHeight() - clipBottom * guiScale), (int) (columnW * guiScale),
            (int) ((clipBottom - clipTop) * guiScale));
        int end;
        try {
            end = this.drawColumn(pose, font, screen, x, y - this.columnScroll, columnW, mouseIn ? mouseX : -10000, mouseIn ? mouseY : -10000);
        } finally {
            RenderSystem.disableScissor();
        }
        for (int i = this.regions.size() - 1; i >= firstRegion; i--) {
            Region region = this.regions.get(i);
            int top = Math.max(region.y(), clipTop);
            int bottom = Math.min(region.y() + region.h(), clipBottom);
            if (bottom <= top) {
                this.regions.remove(i);
            } else if (top != region.y() || bottom != region.y() + region.h()) {
                this.regions.set(i, new Region(region.x(), top, region.w(), bottom - top, region.action()));
            }
        }
        int contentH = end - y + this.columnScroll;
        int viewH = clipBottom - clipTop;
        this.columnScroll = Math.max(0, Math.min(this.columnScroll, contentH - viewH + 4));
        this.columnClip = new int[]{columnW, clipTop, clipBottom};
        if (contentH > viewH) {
            // A scroll bar down the column's right edge.
            int thumbH = Math.max(8, viewH * viewH / contentH);
            int thumbY = clipTop + (viewH - thumbH) * this.columnScroll / Math.max(1, contentH - viewH + 4);
            GuiComponent.fill(pose, columnW - 3, clipTop, columnW - 1, clipBottom, 0xFF2B2B33);
            GuiComponent.fill(pose, columnW - 3, thumbY, columnW - 1, thumbY + thumbH, 0xFF9A9AA8);
        }
        SearchQueue queue = this.queue;
        if (queue == null) {
            this.drawPreviewTray(pose, screen, false, mouseX, mouseY);
            this.strip.render(pose, screen, mouseX, mouseY);
            return;
        }
        SearchQueue.Deck activeDeck = this.active >= 0 ? queue.deck(this.active) : null;
        Double activeScore = activeDeck == null ? Double.valueOf(Double.NaN) : activeDeck.captured() ? Double.valueOf(activeDeck.currentScore) : null;
        int selected = this.selectedIndex();

        this.drawJeiRow(pose, font, screen, mouseX, mouseY);
        this.drawYourDecks(pose, font, screen, mouseX, mouseY);

        // The strip first: it picks up the Active deck's layouts the preview may show.
        this.strip.render(pose, screen, mouseX, mouseY);
        // The preview spot: an Active layout picked last, else the gold deck.
        ActiveStrip.LayoutPreview layoutPreview = this.strip.preview();
        if (this.hadLayoutPreview && layoutPreview == null) {
            // An Active layout left the spot (hidden, unpicked, or its deck no longer Active): nothing takes its place.
            this.goldHidden = true;
        }
        this.hadLayoutPreview = layoutPreview != null;
        boolean showGold = selected >= 0 && !this.goldHidden;
        this.drawPreviewTray(pose, screen, layoutPreview != null || showGold, mouseX, mouseY);
        if (layoutPreview != null) {
            this.drawLayoutPreview(pose, font, screen, layoutPreview, mouseX, mouseY);
        } else if (showGold) {
            this.drawTypePreview(pose, font, screen, queue, queue.deck(selected), this.previewIcon(selected), this.previewName(selected),
                activeScore, mouseX, mouseY);
        }
    }

    /** Draws the tooltip for whatever of ours the mouse is over, above everything. */
    void renderTooltip(PoseStack pose, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        List<Component> lines = this.tooltip != null ? this.tooltip : this.strip.tooltip();
        if (lines == null) {
            return;
        }
        Integer right = this.tooltip != null ? null : this.strip.tooltipRight();
        if (right != null) {
            // The game draws a tooltip 12 right of the mouse, its box 3 wider each side:
            // pick the mouse x that ends the box at right.
            Font font = this.mc.font;
            int width = 0;
            for (Component line : lines) {
                width = Math.max(width, font.width(line.getString()));
            }
            mouseX = Math.max(-9, right - 3 - width - 12);
        }
        screen.renderComponentTooltip(pose, lines, mouseX, mouseY);
    }

    record Gain(String text, int colour, double value, boolean rough, boolean known) {
    }

    /** A deck type's gain over the Active deck: its best layout's score minus the Active deck's score as it is. */
    private static Gain gain(SearchQueue.Deck deck, Double activeScore) {
        if (deck.captureError != null) {
            return new Gain("!", RED, 0.0, false, false);
        }
        List<Annealer.Result> results = deck.best();
        if (!deck.captured() || results == null || activeScore == null) {
            return new Gain("...", DIM, 0.0, true, false);
        }
        double best = deck.currentMeetsTargets || results.isEmpty() ? deck.currentScore : Double.NEGATIVE_INFINITY;
        if (!results.isEmpty()) {
            best = Math.max(best, results.get(0).score());
        }
        boolean rough = deck.full == null;
        if (activeScore.isNaN()) {
            // No Active deck: its best score, not a gain.
            return new Gain((rough ? "~" : "") + OptimizerOverlay.number(best), rough ? GREY : WHITE, best, rough, true);
        }
        double gain = best - activeScore;
        String text = (rough ? "~" : "") + (gain >= 0 ? "+" : "") + OptimizerOverlay.number(gain);
        int colour = gain > Shortlist.EPSILON ? (rough ? ROUGH_GREEN : GREEN) : gain < -Shortlist.EPSILON ? (rough ? ROUGH_RED : RED) : GREY;
        return new Gain(text, colour, gain, rough, true);
    }

    /** One square: a deck type or a core, its icon, and its gain under it; gold when it is in the preview. */
    private void drawSquare(PoseStack pose, Font font, int sx, int sy, int index, ItemStack icon, boolean yours, Double activeScore,
                            SearchQueue.Deck activeDeck, int selected, int mouseX, int mouseY) {
        SearchQueue.Deck deck = this.queue.deck(index);
        boolean hover = inside(mouseX, mouseY, sx, sy, SQUARE, SQUARE);
        int edge = index == selected ? BinderLayout.GOLD : hover ? 0xFF9A9AA8 : 0xFF55566A;
        GuiComponent.fill(pose, sx, sy, sx + SQUARE, sy + SQUARE, edge);
        GuiComponent.fill(pose, sx + 1, sy + 1, sx + SQUARE - 1, sy + SQUARE - 1, 0xFF2A2B33);
        this.renderItem(icon, sx + 3, sy + 3, 1.0F);
        if (yours) {
            // Above the item: the Active deck's type.
            pose.pushPose();
            pose.translate(0.0, 0.0, 300.0);
            GuiComponent.fill(pose, sx + SQUARE - 6, sy + 2, sx + SQUARE - 2, sy + 6, this.activeColour());
            pose.popPose();
        }
        Gain gain = gain(deck, activeScore);
        this.small(pose, font, gain.text, sx + SQUARE / 2.0F, sy + SQUARE + 2, gain.colour);
        this.regions.add(new Region(sx, sy, SQUARE, SQUARE, () -> this.select(index)));
        if (hover) {
            this.tooltip = this.squareTooltip(index, deck, gain, activeDeck, index == selected);
        }
    }

    /**
     * Under a deck type's gain, in brackets and the core colour: the gain with
     * its best cores found (see CoreHunt); "~" while the hunt goes on, "(...)"
     * before anything is found. Click it to put that type and those cores in
     * the gold deck.
     */
    private void drawCoreLine(PoseStack pose, Font font, int sx, int sy, int typeIndex, Double activeScore, int mouseX, int mouseY) {
        CoreHunt hunt = this.hunts.get(typeIndex);
        Combo best = hunt == null ? null : this.bestCombo(hunt);
        String text;
        if (best == null || activeScore == null) {
            text = "(...)";
        } else {
            double score = bestScore(this.queue.deck(best.index()));
            if (activeScore.isNaN()) {
                text = "(" + (this.huntRough(hunt) ? "~" : "") + OptimizerOverlay.number(score) + ")";
            } else {
                double gain = score - activeScore;
                text = "(" + (this.huntRough(hunt) ? "~" : "") + (gain >= 0 ? "+" : "") + OptimizerOverlay.number(gain) + ")";
            }
        }
        this.small(pose, font, text, sx + SQUARE / 2.0F, sy, best == null ? DIM : CORE_GREEN);
        boolean hover = inside(mouseX, mouseY, sx - 4, sy - 1, SQUARE + 8, 9);
        if (best != null) {
            this.regions.add(new Region(sx - 4, sy - 1, SQUARE + 8, 9, () -> this.loadCombo(typeIndex, best)));
        }
        if (hover) {
            List<Component> lines = new ArrayList<>();
            lines.add(new TextComponent("Best cores for it"));
            if (best == null) {
                lines.add(new TextComponent(hunt == null ? "§7Waiting for its own search to finish." : "§7Trying your cores..."));
            } else {
                StringBuilder names = new StringBuilder();
                for (ItemStack core : best.cores()) {
                    names.append(names.length() == 0 ? "" : " + ").append(core.getHoverName().getString());
                }
                lines.add(new TextComponent("§a" + names + ": §f" + text));
                lines.add(new TextComponent("§7" + hunt.mixes.size() + " mixes of your cores scored on its best layout without cores;"));
                lines.add(new TextComponent("§7the top " + hunt.searched.size() + " searched quickly, the best " + FULL_MIXES + " of those in full."));
                if (this.huntRough(hunt)) {
                    lines.add(new TextComponent("§8Still searching: it may change."));
                }
                lines.add(new TextComponent("§7Click to put it, with those cores, in the gold deck."));
            }
            this.tooltip = lines;
        }
    }

    /** What the gold deck is called: "The Treasure Deck", or "The Treasure Deck + Crimson Core" with cores. */
    private String previewName(int index) {
        return typeName(this.queue.deck(index).choice);
    }

    private ItemStack previewIcon(int index) {
        return this.queue.deck(index).choice.icon();
    }

    /**
     * Your decks, in a column under the binder's deck slot: the slot's deck
     * (cyan), your Curio deck (magenta) and those in your inventory (pink, with
     * a count, and a list when there are 2 or more). Clicking one makes it
     * Active; clicking the Active one again goes back to the binder slot's
     * deck. Vault's own slot stays for putting decks in and taking them out.
     * Under Vault's stats box, the Active deck's label in its colour.
     */
    private void drawYourDecks(PoseStack pose, Font font, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        int left = screen.getGuiLeft();
        int top = screen.getGuiTop();
        int x = left + BinderLayout.DECKS_X;
        int s = BinderLayout.DECK_SQUARE;
        // The binder slot's deck (a copy of what is in Vault's slot, which stays for putting decks in and out).
        int sy = top + BinderLayout.SLOT_Y;
        ItemStack inSlot = VaultAdapter.binderDeck(this.menu);
        boolean slotActive = this.placement.equals("SLOT");
        this.deckSquare(pose, x, sy, inSlot, slotActive ? BinderLayout.CYAN : inside(mouseX, mouseY, x, sy, s, s) ? 0xFF9A9AA8 : 0xFF55566A);
        this.label(pose, font, "Binder", "Deck", x + s / 2.0F, sy + s + 1, slotActive ? BinderLayout.CYAN & 0xFFFFFF : GREY);
        if (!inSlot.isEmpty()) {
            this.regions.add(new Region(x, sy, s, s, () -> this.pickActive("slot")));
        }
        if (inside(mouseX, mouseY, x, sy, s, s)) {
            this.tooltip = inSlot.isEmpty() ? List.of(new TextComponent("Binder Deck"), new TextComponent("§7No deck in the binder's slot."))
                : List.of(new TextComponent("In binder: " + inSlot.getHoverName().getString()),
                    new TextComponent(slotActive ? "§7Your Active deck. Click to have none Active." : "§7Click to make it your Active deck."));
        }
        // Curio.
        int cy = top + BinderLayout.CURIO_Y;
        boolean curioActive = this.placement.equals("CURIO");
        this.deckSquare(pose, x, cy, this.curioDeck == null ? ItemStack.EMPTY : this.curioDeck.icon(),
            curioActive ? BinderLayout.MAGENTA : inside(mouseX, mouseY, x, cy, s, s) ? 0xFF9A9AA8 : 0xFF55566A);
        this.label(pose, font, "Equipt", "Deck", x + s / 2.0F, cy + s + 1, curioActive ? BinderLayout.MAGENTA & 0xFFFFFF : GREY);
        if (this.curioDeck != null) {
            this.regions.add(new Region(x, cy, s, s, () -> this.pickActive("curio")));
        }
        if (inside(mouseX, mouseY, x, cy, s, s)) {
            this.tooltip = this.curioDeck == null ? List.of(new TextComponent("Equipt Deck"), new TextComponent("§7No deck in your Curio slot."))
                : List.of(new TextComponent(this.curioDeck.label().replace("Equipped: ", "Curio: ")),
                    new TextComponent(curioActive ? "§7Your Active deck. Click to have none Active." : "§7Click to make it your Active deck."));
        }
        // Inventory: one deck toggles like Curio; with two or more, a click opens the list, where the
        // Active one is marked: pick another to switch, or the marked one again to have none Active.
        int iy = top + BinderLayout.INVENTORY_Y;
        boolean inventoryActive = this.placement.equals("INVENTORY");
        int count = this.inventoryDecks.size();
        ItemStack icon = ItemStack.EMPTY;
        if (inventoryActive && this.active >= 0) {
            icon = this.queue.deck(this.active).choice.icon();
        } else if (count > 0) {
            icon = this.inventoryDecks.get(0).icon();
        }
        this.deckSquare(pose, x, iy, icon, inventoryActive || this.listOpen ? BinderLayout.PINK
            : inside(mouseX, mouseY, x, iy, s, s) ? 0xFF9A9AA8 : 0xFF55566A);
        if (count > 1) {
            pose.pushPose();
            pose.translate(0.0, 0.0, 300.0);
            font.drawShadow(pose, String.valueOf(count), x + s - 2 - font.width(String.valueOf(count)), iy + s - 9, WHITE);
            pose.popPose();
        }
        this.label(pose, font, "Held", count > 1 ? "Decks" : "Deck", x + s / 2.0F, iy + s + 1, inventoryActive ? BinderLayout.PINK & 0xFFFFFF : GREY);
        if (count == 1) {
            this.regions.add(new Region(x, iy, s, s, () -> this.pickActive("inv:0")));
        } else if (count > 1) {
            this.regions.add(new Region(x, iy, s, s, () -> {
                OptimizerOverlay.click();
                this.listOpen = !this.listOpen;
            }));
        }
        if (inside(mouseX, mouseY, x, iy, s, s) && !this.listOpen) {
            this.tooltip = count == 0 ? List.of(new TextComponent("Held Deck"), new TextComponent("§7No decks in your inventory."))
                : count == 1 ? List.of(new TextComponent(this.inventoryDecks.get(0).label()),
                    new TextComponent(inventoryActive ? "§7Your Active deck. Click to have none Active." : "§7Click to make it your Active deck."))
                : inventoryActive ? List.of(new TextComponent(this.activeLabel()),
                    new TextComponent("§7Click for the list: pick another, or this one again to have none Active."))
                : List.of(new TextComponent(count + " decks in your inventory"), new TextComponent("§7Click to pick one."));
        }

        this.drawToggle(pose, font, screen, mouseX, mouseY);

        // The Active deck's label, under Vault's stats box.
        int lx = left + BinderLayout.STATS_LEFT;
        int ly = BinderLayout.nameTop(screen);
        int colour = this.activeColour();
        GuiComponent.fill(pose, lx, ly, lx + BinderLayout.PREVIEW_W, ly + BinderLayout.NAME_H, colour);
        GuiComponent.fill(pose, lx + 1, ly + 1, lx + BinderLayout.PREVIEW_W - 1, ly + BinderLayout.NAME_H - 1, 0xFF24252E);
        font.draw(pose, font.plainSubstrByWidth(this.activeLabel(), BinderLayout.PREVIEW_W - 8), lx + 4, ly + 3, colour & 0xFFFFFF);
    }

    private void deckSquare(PoseStack pose, int x, int y, ItemStack icon, int edge) {
        int s = BinderLayout.DECK_SQUARE;
        GuiComponent.fill(pose, x, y, x + s, y + s, edge);
        GuiComponent.fill(pose, x + 1, y + 1, x + s - 1, y + s - 1, icon.isEmpty() ? 0xFF1C1D23 : 0xFF2A2B33);
        this.renderItem(icon, x + (s - 16) / 2, y + (s - 16) / 2, 1.0F);
    }

    /**
     * Drawn after Vault, above it: a picked Curio or inventory deck over Vault's
     * deck area and stats box (replacing that view while it is Active), and the
     * list of your inventory decks when open. The mouse is kept away from Vault
     * underneath (see ClientHooks), so its tooltips and keys don't reach through.
     */
    void renderOver(PoseStack pose, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        this.overRegions.clear();
        if (!BinderLayout.isPlaced(screen)) {
            return;
        }
        Font font = this.mc.font;
        if (this.covers() && this.queue != null && this.active >= 0) {
            SearchQueue.Deck deck = this.queue.deck(this.active);
            int left = screen.getGuiLeft() + BinderLayout.STATS_LEFT;
            int right = screen.getGuiLeft() + BinderLayout.STATS_RIGHT;
            int deckBottom = screen.getGuiTop() + BinderLayout.DECK_BOTTOM;
            // Vault's cards sit at z 200 (their count text at 300) and tooltips at 400. With the depth test
            // on (it is off until something turns it on, like a tooltip) and ours at 310, ours covers
            // Vault's cards every frame and still goes under any tooltip.
            RenderSystem.enableDepthTest();
            pose.pushPose();
            pose.translate(0.0, 0.0, 310.0);
            // No backing: Vault's own deck is switched off underneath (see syncVaultDeck), so this sits on
            // the world like Vault's view does.
            if (!deck.captured()) {
                font.draw(pose, deck.captureError != null ? deck.captureError : "Reading the deck...", left + 4, deckBottom - 12, GREY);
            } else {
                if (this.coverQueue != this.queue || this.coverVersion != deck.version) {
                    this.coverQueue = this.queue;
                    this.coverVersion = deck.version;
                    try {
                        this.coverText = deck.viewEvaluator.deckText(deck.problem.current());
                    } catch (RuntimeException e) {
                        this.coverText = List.of(new TextComponent("Could not build the deck's text: " + e));
                    }
                }
                this.drawDeck(pose, font, screen, deck.problem, deck.problem.current(), null, this.activeColour(), this.coverText, mouseX, mouseY,
                    left, right, this.coverScroll, 220.0F);
            }
            pose.popPose();
        }
        RenderSystem.enableDepthTest();
        pose.pushPose();
        pose.translate(0.0, 0.0, 310.0);
        this.drawSlotTrim(pose, screen);
        if (this.placement.equals("NONE")) {
            // No Active deck: Vault's deck is switched off (see syncVaultDeck); the tray marks where a deck goes.
            this.drawTray(pose, screen, true);
        }
        pose.popPose();
        if (this.listOpen && this.inventoryDecks.size() > 1) {
            int[] list = this.listRect(screen);
            // Over the binder's cards, like the picked deck: depth test on, above their z 200-300.
            RenderSystem.enableDepthTest();
            pose.pushPose();
            pose.translate(0.0, 0.0, 320.0);
            GuiComponent.fill(pose, list[0], list[1], list[0] + list[2], list[1] + list[3], BinderLayout.PINK);
            GuiComponent.fill(pose, list[0] + 1, list[1] + 1, list[0] + list[2] - 1, list[1] + list[3] - 1, 0xFF1C1D23);
            pose.popPose();
            for (int i = 0; i < this.inventoryDecks.size(); i++) {
                VaultAdapter.DeckChoice choice = this.inventoryDecks.get(i);
                int ry = list[1] + 2 + i * 18;
                boolean picked = this.placement.equals("INVENTORY") && this.activeKey.equals("inv:" + i);
                boolean hover = inside(mouseX, mouseY, list[0] + 1, ry, list[2] - 2, 18);
                pose.pushPose();
                pose.translate(0.0, 0.0, 320.0);
                if (picked || hover) {
                    GuiComponent.fill(pose, list[0] + 1, ry, list[0] + list[2] - 1, ry + 18, picked ? 0x40FF6B9A : 0x20FFFFFF);
                }
                String name = choice.label().replace("Inventory: ", "");
                font.draw(pose, font.plainSubstrByWidth(name, list[2] - 26), list[0] + 22, ry + 5, picked ? BinderLayout.PINK & 0xFFFFFF : WHITE);
                pose.popPose();
                this.renderItemAt(choice.icon(), list[0] + 3, ry + 1, 230.0F);
                final int index = i;
                this.overRegions.add(new Region(list[0], ry, list[2], 18, () -> this.pickActive("inv:" + index)));
            }
        }
    }

    /** The list of inventory decks: to the left of the Inventory square, over the binder. {x, y, w, h}. */
    private int[] listRect(AbstractContainerScreen<?> screen) {
        int w = 130;
        int h = 4 + this.inventoryDecks.size() * 18;
        int x = screen.getGuiLeft() + BinderLayout.DECKS_X - 4 - w;
        int y = screen.getGuiTop() + BinderLayout.INVENTORY_Y;
        return new int[]{x, y, w, h};
    }

    /** Whether the mouse is over something of ours drawn on top of Vault (the picked deck, the list): Vault must not see it. */
    boolean hidesVaultAt(AbstractContainerScreen<?> screen, double mouseX, double mouseY) {
        if (!BinderLayout.isPlaced(screen)) {
            return false;
        }
        if (this.hidesVaultDeck() && inside(mouseX, mouseY, screen.getGuiLeft() + BinderLayout.STATS_LEFT, screen.getGuiTop() + BinderLayout.COVER_TOP,
            BinderLayout.PREVIEW_W, BinderLayout.VAULT_BOTTOM - BinderLayout.COVER_TOP)) {
            return true;
        }
        if (this.listOpen && this.inventoryDecks.size() > 1) {
            int[] list = this.listRect(screen);
            return inside(mouseX, mouseY, list[0], list[1], list[2], list[3]);
        }
        return false;
    }

    /**
     * The bottom row, between JEI's corner buttons: two small icons, their
     * words only on hover. Cards from my other decks: click to turn it on or
     * off (two cards, lit when on); your Active deck is searched again at once
     * with its new cards. Status: hover to read what has been read
     * and how far the search has got.
     */
    /** Kenny's face (from his skin: the 8 by 8 face with its hat layer), for the JEI row. */
    private static final net.minecraft.resources.ResourceLocation KENNY =
        new net.minecraft.resources.ResourceLocation(vhdeckopt.VhDeckOptimizer.MOD_ID, "textures/gui/kenny.png");

    /** Kenny's square: his face in a frame like the JEI row's other icons. */
    static void kennyIcon(PoseStack pose, int x, int y, int s, boolean hover) {
        GuiComponent.fill(pose, x, y, x + s, y + s, hover ? 0xFFFFFFFF : 0xFF9A9AA8);
        GuiComponent.fill(pose, x + 1, y + 1, x + s - 1, y + s - 1, 0xFF24252E);
        com.mojang.blaze3d.systems.RenderSystem.setShader(net.minecraft.client.renderer.GameRenderer::getPositionTexShader);
        com.mojang.blaze3d.systems.RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        com.mojang.blaze3d.systems.RenderSystem.setShaderTexture(0, KENNY);
        GuiComponent.blit(pose, x + 1, y + 1, s - 2, s - 2, 0.0F, 0.0F, 8, 8, 8, 8);
    }

    static List<Component> kennyTooltip() {
        // No spoilers before the click; once in it, what it is and the way back.
        return ClientHooks.blind()
            ? List.of(new TextComponent("Blind-o mode: on"), new TextComponent("§7Vault's binder alone, at GUI scale 4."),
                new TextComponent("§7Click Kenny to go back to the optimiser."))
            : List.of(new TextComponent("Blind-o mode"));
    }

    private void drawJeiRow(PoseStack pose, Font font, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        int s = BinderLayout.DEV_H;
        int y = screen.height - BinderLayout.JEI_ROW + 5;
        int x = BinderLayout.JEI_CLEAR;
        boolean on = this.weights.useOtherDecks;
        boolean hover = inside(mouseX, mouseY, x, y, s, s);
        GuiComponent.fill(pose, x, y, x + s, y + s, on ? 0xFFFFFFFF : hover ? 0xFF9A9AA8 : 0xFF55566A);
        GuiComponent.fill(pose, x + 1, y + 1, x + s - 1, y + s - 1, hover ? 0xFF4A4E60 : 0xFF24252E);
        // Two cards, one from another deck; dim when off.
        GuiComponent.fill(pose, x + 4, y + 3, x + 10, y + 12, on ? 0xFF3F7BD6 : 0xFF2A3F66);
        GuiComponent.fill(pose, x + 8, y + 6, x + 15, y + 16, 0xFF1A1C16);
        GuiComponent.fill(pose, x + 9, y + 7, x + 14, y + 15, on ? 0xFFB8323A : 0xFF5E2A2E);
        this.regions.add(new Region(x, y, s, s, () -> {
            OptimizerOverlay.click();
            this.weights.useOtherDecks = !this.weights.useOtherDecks;
            this.weights.save(this.configFile);
            // The card pools are set when a search starts, so start one now. It only changes your
            // Active deck's cards (and its core trials'): the deck types keep their results, as
            // when the Active deck changes, unless weights or caps changed since the last run.
            this.start(this.settingsChanged ? null : this.queue);
        }));
        if (hover) {
            this.tooltip = List.of(new TextComponent("Cards from my other decks: " + (on ? "§aon" : "§7off")),
                new TextComponent("§7On: your Active deck's layouts may use cards from your"),
                new TextComponent("§7other decks (Curio, inventory). Apply cannot take cards out"),
                new TextComponent("§7of another deck, so it is greyed out for layouts that need them."),
                new TextComponent("§7Previews always use every card you have."),
                new TextComponent("§7Click to turn it " + (on ? "off" : "on") + ": your deck is searched again at once."));
        }
        int sx = x + s + 4;
        boolean statusHover = inside(mouseX, mouseY, sx, y, s, s);
        GuiComponent.fill(pose, sx, y, sx + s, y + s, statusHover ? 0xFFFFFFFF : 0xFF9A9AA8);
        GuiComponent.fill(pose, sx + 1, y + 1, sx + s - 1, y + s - 1, statusHover ? 0xFF4A4E60 : 0xFF24252E);
        font.draw(pose, "i", sx + (s - font.width("i")) / 2.0F + 0.5F, y + 5, WHITE);
        this.regions.add(new Region(sx, y, s, s, () -> {
        }));
        if (statusHover) {
            this.tooltip = this.strip.statusLines();
        }
        // Kenny, left of the old panel's button: blind-o mode.
        int[] k = BinderLayout.kenny(screen);
        boolean kennyHover = inside(mouseX, mouseY, k[0], k[1], k[2], k[2]);
        kennyIcon(pose, k[0], k[1], k[2], kennyHover);
        this.regions.add(new Region(k[0], k[1], k[2], k[2], () -> {
            OptimizerOverlay.click();
            ClientHooks.toggleBlind(screen);
        }));
        if (kennyHover) {
            this.tooltip = kennyTooltip();
        }
        // How many layouts the Preview and Active boxes list: 3 or 5.
        int rx = sx + s + 4;
        int rows = this.weights.layoutRows;
        boolean rowsHover = inside(mouseX, mouseY, rx, y, s, s);
        GuiComponent.fill(pose, rx, y, rx + s, y + s, rowsHover ? 0xFFFFFFFF : 0xFF9A9AA8);
        GuiComponent.fill(pose, rx + 1, y + 1, rx + s - 1, y + s - 1, rowsHover ? 0xFF4A4E60 : 0xFF24252E);
        String count = String.valueOf(rows);
        font.draw(pose, count, rx + (s - font.width(count)) / 2.0F + 0.5F, y + 5, WHITE);
        this.regions.add(new Region(rx, y, s, s, () -> {
            OptimizerOverlay.click();
            this.weights.layoutRows = this.weights.layoutRows == 3 ? 5 : 3;
            this.weights.save(this.configFile);
            this.strip.layoutRowsChanged();
        }));
        if (rowsHover) {
            this.tooltip = List.of(new TextComponent("Layouts listed: " + rows),
                new TextComponent("§7How many layouts the Preview and Active boxes show."),
                new TextComponent("§7Click for " + (rows == 3 ? 5 : 3) + "."));
        }
    }

    private List<Component> squareTooltip(int index, SearchQueue.Deck deck, Gain gain, SearchQueue.Deck activeDeck, boolean selected) {
        List<Component> lines = new ArrayList<>();
        lines.add(new TextComponent(typeName(deck.choice)));
        int sockets = Math.max(0, deck.choice.sockets());
        int fewest = Math.max(0, deck.choice.socketsMin());
        lines.add(new TextComponent("§7" + (sockets == 0 ? "No sockets" : fewest < sockets
            ? fewest + " to " + sockets + " sockets (rolled when crafted)" : sockets + (sockets == 1 ? " socket" : " sockets"))));
        if (deck.captureError != null) {
            lines.add(new TextComponent("§c" + deck.captureError));
        } else if (!gain.known()) {
            lines.add(new TextComponent("§7Searching..."));
        } else {
            String against = activeDeck == null ? "nothing" : this.activeDescription();
            lines.add(new TextComponent("§7Best layout vs " + against + ": " + gain.text()));
            if (gain.rough()) {
                lines.add(new TextComponent(deck.fullRunning()
                    ? "§8Rough, from the quick pass: full search " + (int) (deck.fullProgress() * 100) + "%"
                    : "§8Rough, from the quick pass: full search queued"));
            } else if (deck.fullRuns > 0) {
                lines.add(new TextComponent("§8" + deck.fullAgree + " of " + deck.fullRuns + " runs agreed on the best."));
            }
        }
        lines.add(new TextComponent("§8That is an empty deck of this type, no cores, in its best layout."));
        lines.add(new TextComponent(selected ? "§7Click to hide the preview." : "§7Click to preview it beside your deck."));
        return lines;
    }

    /** An item's own tooltip, as the game shows it. */
    List<Component> itemTooltip(ItemStack stack) {
        return this.mc.screen instanceof AbstractContainerScreen<?> screen ? screen.getTooltipFromItem(stack) : List.of(stack.getHoverName());
    }

    /** "Preview: The Treasure Deck (24 slots, empty)" becomes "The Treasure Deck". */
    private static String typeName(VaultAdapter.DeckChoice choice) {
        String label = choice.label();
        if (label.startsWith("Preview: ")) {
            label = label.substring("Preview: ".length());
        }
        int bracket = label.lastIndexOf(" (");
        return bracket > 0 ? label.substring(0, bracket) : label;
    }

    /**
     * The previewed deck type or core trial: a gold marker beside the binder's
     * deck slot, its name and gain on the line under our stats box, and its
     * best layout (see drawMirror), all in gold. A core trial is your deck with
     * the core socketed: a look only, never applied.
     */
    private void drawTypePreview(PoseStack pose, Font font, AbstractContainerScreen<?> screen, SearchQueue queue, SearchQueue.Deck deck,
                                 ItemStack icon, String name, Double activeScore, int mouseX, int mouseY) {
        ActiveStrip.GoldPick pick = this.strip.goldPick();
        if (pick != null && pick.deck() != deck.index) {
            pick = null;
        }
        this.scrollFor(this.selectedKey + (pick == null ? "" : "#" + pick.number()));
        this.drawMarker(pose, screen, icon, BinderLayout.GOLD, "Previewing " + name, this::hideGold, mouseX, mouseY);

        if (pick != null) {
            // The Best layouts box is on this deck: show the row picked there.
            boolean plain = this.active < 0;
            String text = (pick.rough() ? "~" : "") + (pick.gain() >= 0 && !plain ? "+" : "") + OptimizerOverlay.number(pick.gain());
            int colour = plain ? WHITE : pick.gain() > Shortlist.EPSILON ? GREEN : pick.gain() < -Shortlist.EPSILON ? RED : GREY;
            this.drawNameLine(pose, font, screen, icon, name + " #" + pick.number(), GOLD, text, colour, BinderLayout.GOLD);
            this.drawMirror(pose, font, screen, deck.problem, pick.layout(), null, BinderLayout.GOLD, pick.text(), mouseX, mouseY);
            return;
        }
        Gain gain = gain(deck, activeScore);
        this.drawNameLine(pose, font, screen, icon, name, GOLD, gain.text(), gain.colour(), BinderLayout.GOLD);
        if (!deck.captured()) {
            font.draw(pose, deck.captureError != null ? deck.captureError : "Reading the deck...",
                BinderLayout.previewLeft(screen) + 4, BinderLayout.statsTop(screen) + 4, GREY);
            return;
        }
        this.refreshShown(queue, deck);
        this.drawMirror(pose, font, screen, deck.problem, this.shownLayout, null, BinderLayout.GOLD, this.shownText, mouseX, mouseY);
    }

    /**
     * A layout of your own deck, picked in the Best layouts list: drawn like a
     * type preview but in blue, with every slot that changes outlined, and its
     * name, gain and moves on the line below. Vault's own deck area beside it
     * still shows the deck as it is.
     */
    private void drawLayoutPreview(PoseStack pose, Font font, AbstractContainerScreen<?> screen, ActiveStrip.LayoutPreview preview,
                                   int mouseX, int mouseY) {
        this.scrollFor("layout:" + preview.name());
        this.drawMarker(pose, screen, preview.icon(), this.activeColour(), "Previewing " + preview.name() + " of your deck",
            this.strip::clearPreview, mouseX, mouseY);
        String gainText = (preview.gain() >= 0 ? "+" : "") + OptimizerOverlay.number(preview.gain())
            + " (" + preview.moves() + (preview.moves() == 1 ? " move)" : " moves)");
        this.drawNameLine(pose, font, screen, preview.icon(), preview.name(), this.activeColour() & 0xFFFFFF, gainText,
            preview.gain() > Shortlist.EPSILON ? GREEN : GREY, this.activeColour());
        boolean[] changed = new boolean[preview.layout().length];
        for (int slot = 0; slot < changed.length; slot++) {
            changed[slot] = preview.layout()[slot] != preview.current()[slot];
        }
        this.drawMirror(pose, font, screen, preview.problem(), preview.layout(), changed, this.activeColour(), preview.text(), mouseX, mouseY);
    }

    /**
     * The square under the old Best button, beside the binder's deck slot:
     * what the preview shows (gold for a deck type, blue for a layout of your
     * deck). Clicking it hides the preview.
     */
    /**
     * The preview's tray (a copy of the Active deck's, under the preview) and its
     * holder, the slot the preview marker sits in. With nothing previewed: the
     * "?" in the grid, the holder empty, and "No preview" on the name line.
     */
    private void drawPreviewTray(PoseStack pose, AbstractContainerScreen<?> screen, boolean previewing, int mouseX, int mouseY) {
        this.drawTray(pose, screen, BinderLayout.PREVIEW_LEFT - BinderLayout.STATS_LEFT, !previewing, true);
        // The tab: the tray's top-left corner raised, its edges running up and round (dark top and
        // left, light right), the tray's own top edge taken out under it so the two are one shape.
        int gx = screen.getGuiLeft();
        int gy = screen.getGuiTop();
        int l = gx + BinderLayout.TAB_LEFT;
        int r = gx + BinderLayout.TAB_RIGHT;
        int t = gy + BinderLayout.TAB_TOP;
        int trayTop = gy - 8;
        GuiComponent.fill(pose, l, t, r, trayTop + 2, 0xFF1C1D24);
        GuiComponent.fill(pose, l, t, r, t + 2, 0xFF0B0B0F);
        GuiComponent.fill(pose, l, t, l + 2, trayTop + 2, 0xFF0B0B0F);
        GuiComponent.fill(pose, r - 2, t, r, trayTop + 2, 0xFF3A3B46);
        // Its socket, sunk like Vault's slots, for the marker.
        int sx = gx + BinderLayout.MARKER_X - 1;
        int sy = gy + BinderLayout.MARKER_Y - 1;
        int ss = BinderLayout.MARKER_SIZE + 2;
        GuiComponent.fill(pose, sx, sy, sx + ss, sy + ss, 0xFF3A3B46);
        GuiComponent.fill(pose, sx, sy, sx + ss - 1, sy + ss - 1, 0xFF0B0B0F);
        GuiComponent.fill(pose, sx + 1, sy + 1, sx + ss - 1, sy + ss - 1, 0xFF15161C);
        if (!previewing) {
            this.drawNameLine(pose, this.mc.font, screen, ItemStack.EMPTY, "No preview", GREY, "", GREY, 0xFF55566A);
            if (inside(mouseX, mouseY, sx, sy, ss, ss)) {
                this.tooltip = List.of(new TextComponent("No preview"),
                    new TextComponent("§7Pick a deck type in Best, or a layout in the Preview or Active box."));
            }
        }
    }

    private void drawMarker(PoseStack pose, AbstractContainerScreen<?> screen, ItemStack icon, int edge, String what, Runnable hide,
                            int mouseX, int mouseY) {
        int mx = screen.getGuiLeft() + BinderLayout.MARKER_X;
        int my = screen.getGuiTop() + BinderLayout.MARKER_Y;
        int ms = BinderLayout.MARKER_SIZE;
        GuiComponent.fill(pose, mx, my, mx + ms, my + ms, edge);
        GuiComponent.fill(pose, mx + 1, my + 1, mx + ms - 1, my + ms - 1, 0xFF2A2B33);
        this.renderItem(icon, mx + (ms - 16) / 2, my + (ms - 16) / 2, 1.0F);
        this.regions.add(new Region(mx, my, ms, ms, () -> {
            OptimizerOverlay.click();
            hide.run();
        }));
        if (inside(mouseX, mouseY, mx, my, ms, ms)) {
            this.tooltip = List.of(new TextComponent(what), new TextComponent("§7Click to hide the preview."));
        }
    }

    /** A different preview starts its text at the top. */
    private void scrollFor(String what) {
        if (!what.equals(this.textScrollFor)) {
            this.textScrollFor = what;
            this.previewScroll.offset = 0;
        }
    }

    /** The line under our stats box: an icon, a name, and a number after it. */
    private void drawNameLine(PoseStack pose, Font font, AbstractContainerScreen<?> screen, ItemStack icon, String name, int nameColour,
                              String after, int afterColour, int edge) {
        int left = BinderLayout.previewLeft(screen);
        int right = BinderLayout.previewRight(screen);
        int nameTop = BinderLayout.nameTop(screen);
        GuiComponent.fill(pose, left, nameTop, right, nameTop + BinderLayout.NAME_H, edge);
        GuiComponent.fill(pose, left + 1, nameTop + 1, right - 1, nameTop + BinderLayout.NAME_H - 1, 0xFF24252E);
        this.renderItem(icon, left + 3, nameTop + 2, 0.625F);
        int nx = left + 16;
        String fitted = font.plainSubstrByWidth(name, right - nx - font.width(after) - 10);
        nx = font.draw(pose, fitted, nx, nameTop + 3, nameColour) + 4;
        font.draw(pose, after, nx, nameTop + 3, afterColour);
    }

    /**
     * A deck drawn beside Vault's deck area, right- and bottom-aligned with it
     * and hugging its cards at the same 18 per card, edged in the given colour;
     * slots marked in changed get an outline of that colour too. Under it, the
     * deck's own text in a box level with Vault's stats box. All placed from
     * the binder's corner point, so an empty slot moves nothing.
     */
    private void drawMirror(PoseStack pose, Font font, AbstractContainerScreen<?> screen, VaultAdapter.DeckProblem problem, int[] layout,
                            boolean[] changed, int edge, List<Component> text, int mouseX, int mouseY) {
        this.drawDeck(pose, font, screen, problem, layout, changed, edge, text, mouseX, mouseY, BinderLayout.previewLeft(screen),
            BinderLayout.previewRight(screen), this.previewScroll, 0.0F);
    }

    /**
     * A deck, hugging its cards at 18 per card, right-aligned at right and
     * bottom-aligned just above the stats boxes; under it, its text in a box
     * like Vault's from left to right. itemZ lifts the cards (above Vault's own,
     * when drawn over its deck area).
     */
    private void drawDeck(PoseStack pose, Font font, AbstractContainerScreen<?> screen, VaultAdapter.DeckProblem problem, int[] layout,
                          boolean[] changed, int edge, List<Component> text, int mouseX, int mouseY, int left, int right, Scroll scroll,
                          float itemZ) {
        int statsTop = BinderLayout.statsTop(screen);
        int statsBottom = BinderLayout.vaultBottom(screen);

        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (int slot = 0; slot < problem.slotCount(); slot++) {
            minX = Math.min(minX, problem.slotX(slot));
            minY = Math.min(minY, problem.slotY(slot));
            maxX = Math.max(maxX, problem.slotX(slot));
            maxY = Math.max(maxY, problem.slotY(slot));
        }
        // Where Vault puts a deck's cards (CardBinderContainer.updateDeckSlots), for a deck W wide and
        // H tall: x = 42 - W*18 + column*18, y = 108 - H*18 + row*18 from its corner point, so the
        // deck ends 49 across and 114 down. Ours is the same, shifted so it ends at right, so a deck
        // drawn over Vault's deck area lands on Vault's own pixels.
        int columns = maxX + 1;
        int rowsTall = maxY + 1;
        int baseX = right - 7 - columns * CELL;
        int baseY = statsTop - 1 - 6 - rowsTall * CELL;
        int firstX = baseX + minX * CELL;
        int firstY = baseY + minY * CELL;
        // Vault's frame: 7 out from the first card, (last - first) + 32 wide and + 31 tall.
        int fx = firstX - 7;
        int fy = firstY - 7;
        int frameW = (maxX - minX) * CELL + 32;
        int frameH = (maxY - minY) * CELL + 31;
        GuiComponent.fill(pose, fx, fy, fx + frameW, fy + frameH, edge);
        GuiComponent.fill(pose, fx + 1, fy + 1, fx + frameW - 1, fy + frameH - 1, 0xFFD9BE93);
        for (int slot = 0; slot < problem.slotCount(); slot++) {
            int ix = baseX + problem.slotX(slot) * CELL;
            int iy = baseY + problem.slotY(slot) * CELL;
            int cx = ix - 1;
            int cy = iy - 1;
            boolean moved = changed != null && slot < changed.length && changed[slot];
            if (moved) {
                GuiComponent.fill(pose, cx - 1, cy - 1, cx + CELL, cy + CELL, edge);
            }
            GuiComponent.fill(pose, cx, cy, cx + CELL - 1, cy + CELL - 1, problem.slotArcane(slot) ? 0xFF6A4C8A : 0xFF8B6B43);
            int kind = layout == null ? -1 : layout[slot];
            if (kind >= 0) {
                if (itemZ != 0.0F) {
                    this.renderItemAt(problem.kindStack(kind), ix, iy, itemZ);
                } else {
                    this.mc.getItemRenderer().renderAndDecorateItem(problem.kindStack(kind), ix, iy);
                }
            }
            if (inside(mouseX, mouseY, cx, cy, CELL - 1, CELL - 1)) {
                List<Component> lines = new ArrayList<>();
                if (kind >= 0) {
                    lines.addAll(screen.getTooltipFromItem(problem.kindStack(kind)));
                    lines.add(new TextComponent("§8Found in: " + problem.kindSources(kind)));
                } else {
                    lines.add(new TextComponent(problem.slotArcane(slot) ? "Empty arcane slot" : "Empty slot"));
                }
                if (moved) {
                    lines.add(new TextComponent("§bThis slot changes."));
                }
                this.tooltip = lines;
            }
        }
        if (layout == null) {
            font.draw(pose, "Searching...", fx + 7, fy - 10, GREY);
        }

        // Its text, in a box like Vault's: a scroll bar on the right when it runs long; the wheel scrolls it.
        GuiComponent.fill(pose, left, statsTop, right, statsBottom, edge);
        GuiComponent.fill(pose, left + 1, statsTop + 1, right - 1, statsBottom - 1, 0xFFC6C6C6);
        // The scroll bar as wide as Vault's own (12), 7 in from the box's right edge.
        int barW = 12;
        int barX = right - 7 - barW;
        GuiComponent.fill(pose, left + 6, statsTop + 6, barX - 2, statsBottom - 6, 0xFF8B8B8B);
        int textW = barX - 2 - (left + 9) - 2;
        List<FormattedCharSequence> lines = new ArrayList<>();
        for (Component line : text) {
            lines.addAll(font.split(line, textW));
        }
        int rows = Math.max(1, (statsBottom - 6 - (statsTop + 9)) / 10);
        scroll.rows = rows;
        scroll.lines = lines.size();
        scroll.offset = Math.max(0, Math.min(scroll.offset, Math.max(0, lines.size() - rows)));
        for (int row = 0; row < rows && row + scroll.offset < lines.size(); row++) {
            font.draw(pose, lines.get(row + scroll.offset), left + 9, statsTop + 9 + row * 10, WHITE);
        }
        int trackTop = statsTop + 6;
        int trackH = statsBottom - 6 - trackTop;
        // Drawing text switches the depth test off; back on, so a tooltip drawn earlier stays on top of the bar.
        RenderSystem.enableDepthTest();
        GuiComponent.fill(pose, barX, trackTop, barX + barW, trackTop + trackH, 0xFF6E6E6E);
        if (lines.size() > rows) {
            int thumbH = Math.max(8, trackH * rows / lines.size());
            int thumbY = trackTop + (trackH - thumbH) * scroll.offset / Math.max(1, lines.size() - rows);
            GuiComponent.fill(pose, barX, thumbY, barX + barW, thumbY + thumbH, 0xFF555555);
            GuiComponent.fill(pose, barX, thumbY, barX + barW - 1, thumbY + thumbH - 1, 0xFFDDDDDD);
            GuiComponent.fill(pose, barX + 1, thumbY + 1, barX + barW - 1, thumbY + thumbH - 1, 0xFFC6C6C6);
        }
    }

    /** Picks up the previewed deck's best layout and its text, when its results have changed. */
    private void refreshShown(SearchQueue queue, SearchQueue.Deck deck) {
        if (queue == this.shownQueue && deck.index == this.shownDeck && deck.version == this.shownVersion) {
            return;
        }
        this.shownQueue = queue;
        this.shownDeck = deck.index;
        this.shownVersion = deck.version;
        List<Annealer.Result> results = deck.best();
        if (results == null) {
            this.shownLayout = null;
            this.shownText = List.of();
            return;
        }
        int[] layout = results.isEmpty() ? deck.problem.current() : results.get(0).layout();
        this.shownLayout = layout.clone();
        try {
            this.shownText = deck.viewEvaluator.deckText(layout);
        } catch (RuntimeException e) {
            this.shownText = List.of(new TextComponent("Could not build the deck's text: " + e));
        }
    }

    private void tab(PoseStack pose, Font font, int x, int y, int w, String label, boolean on) {
        GuiComponent.fill(pose, x, y, x + w, y + 16, on ? BinderLayout.GOLD : 0xFF3A3B46);
        GuiComponent.fill(pose, x + 1, y + 1, x + w - 1, y + 15, on ? 0xFF3B3E4E : 0xFF24252E);
        font.draw(pose, label, x + (w - font.width(label)) / 2.0F, y + 4, on ? GOLD : DIM);
    }

    /** Text at three-quarter size, centred on cx. */
    /**
     * The Best column under its tabs: the deck types, the gold deck and its
     * sockets, the cores. Drawn from y down (scrolled: see render); returns
     * the y under the last thing drawn.
     */
    private int drawColumn(PoseStack pose, Font font, AbstractContainerScreen<?> screen, int x, int y, int columnW, int mouseX, int mouseY) {
        // The column narrows with the window: lines wrap rather than run into the boxes beside it.
        y = this.wrapped(pose, font, new TextComponent("Deck types you have unlocked"), x, y, columnW - 12, WHITE);
        SearchQueue queue = this.queue;
        if (queue == null) {
            font.draw(pose, font.plainSubstrByWidth(this.message == null ? "Reading the decks..." : this.message, columnW - 12), x, y, GREY);
            return y + 10;
        }
        SearchQueue.Deck activeDeck = this.active >= 0 ? queue.deck(this.active) : null;
        y = this.wrapped(pose, font, new TextComponent(this.activeWaiting ? "Your new deck: " + this.waitingWhen()
            : activeDeck == null ? "No Active deck: each type's best score, not a gain."
            : "Gain = best layout vs " + this.activeDescription() + "."), x, y, columnW - 12, GREY) + 3;

        Double activeScore = activeDeck == null ? Double.valueOf(Double.NaN) : activeDeck.captured() ? Double.valueOf(activeDeck.currentScore) : null;
        String activeType = activeDeck == null ? "" : activeDeck.choice.type();
        int selected = this.selectedIndex();
        int base = this.baseIndex();

        // The deck types, in rows by the most sockets each can have; a row only when some type has that many.
        java.util.TreeMap<Integer, List<Integer>> rows = new java.util.TreeMap<>();
        for (int index : this.squares) {
            rows.computeIfAbsent(Math.max(0, queue.deck(index).choice.sockets()), k -> new ArrayList<>()).add(index);
        }
        int labelW = 34;
        int perRow = Math.max(1, (columnW - 2 * x - labelW + (PITCH_X - SQUARE)) / PITCH_X);
        boolean coreLines = !this.statCores.isEmpty();
        int pitchY = coreLines ? PITCH_Y_CORES : PITCH_Y;
        for (Map.Entry<Integer, List<Integer>> row : rows.entrySet()) {
            font.draw(pose, row.getKey() + " core", x, y + 7, GREY);
            List<Integer> types = row.getValue();
            for (int i = 0; i < types.size(); i++) {
                int index = types.get(i);
                SearchQueue.Deck deck = queue.deck(index);
                boolean yours = deck.choice.type().equals(activeType) && !activeType.isEmpty();
                int sx = x + labelW + (i % perRow) * PITCH_X;
                int sy = y + (i / perRow) * pitchY;
                this.drawSquare(pose, font, sx, sy, index, deck.choice.icon(), yours, activeScore, activeDeck, base, mouseX, mouseY);
                if (coreLines && row.getKey() > 0) {
                    this.drawCoreLine(pose, font, sx, sy + SQUARE + 10, index, activeScore, mouseX, mouseY);
                }
            }
            y += ((types.size() + perRow - 1) / perRow) * pitchY;
        }
        y += 2;

        // The legend: gold, and the dot.
        net.minecraft.network.chat.MutableComponent legend = new TextComponent("Gold").withStyle(style -> style.withColor(GOLD))
            .append(new TextComponent(": in the preview.  ").withStyle(style -> style.withColor(GREY)))
            .append(new TextComponent("Dot").withStyle(style -> style.withColor(this.activeColour() & 0xFFFFFF)))
            .append(new TextComponent(": your deck's type.").withStyle(style -> style.withColor(GREY)));
        y = this.wrapped(pose, font, legend, x, y, columnW - 12, GREY) + 6;

        // The gold deck's sockets: the cores picked for it. Click one to take it out.
        int sockets = this.goldSockets();
        if (base < 0) {
            y = this.wrapped(pose, font, new TextComponent("Gold deck: pick a deck type above."), x, y, columnW - 12, GREY) + 4;
        } else {
            VaultAdapter.DeckChoice choice = queue.deck(base).choice;
            int fewest = Math.max(0, choice.socketsMin());
            String count = sockets == 0 ? "no sockets" : fewest < sockets ? fewest + "-" + sockets + " sockets" : sockets + (sockets == 1 ? " socket" : " sockets");
            net.minecraft.network.chat.MutableComponent line = new TextComponent("Gold deck: " + typeName(choice)).withStyle(style -> style.withColor(GOLD))
                .append(new TextComponent("  " + count).withStyle(style -> style.withColor(GREY)));
            y = this.wrapped(pose, font, line, x, y, columnW - 12, GOLD) + 2;
            for (int i = 0; i < sockets; i++) {
                int sx = x + i * PITCH_X;
                boolean filled = i < this.goldCores.size();
                boolean hover = inside(mouseX, mouseY, sx, y, SQUARE, SQUARE);
                GuiComponent.fill(pose, sx, y, sx + SQUARE, y + SQUARE, filled ? BinderLayout.GOLD : hover ? 0xFF9A9AA8 : 0xFF55566A);
                GuiComponent.fill(pose, sx + 1, y + 1, sx + SQUARE - 1, y + SQUARE - 1, filled ? 0xFF2A2B33 : 0xFF1C1D23);
                if (filled) {
                    this.renderItem(this.goldCores.get(i), sx + 3, y + 3, 1.0F);
                    final int socket = i;
                    this.regions.add(new Region(sx, y, SQUARE, SQUARE, () -> this.clickSocket(socket)));
                }
                if (hover) {
                    if (filled) {
                        List<Component> lines = new ArrayList<>(this.itemTooltip(this.goldCores.get(i)));
                        lines.add(new TextComponent("§7Click to take it out."));
                        this.tooltip = lines;
                    } else {
                        this.tooltip = List.of(new TextComponent("An empty socket"),
                            new TextComponent("§7Click a core below to put one in (shift-click: the next empty socket)."));
                    }
                }
            }
            if (sockets > 0) {
                y += SQUARE + 6;
            }
        }

        // Cores you carry or keep in the chest by the binder: only ever into the gold deck.
        net.minecraft.network.chat.MutableComponent heading = new TextComponent("Cores").withStyle(style -> style.withColor(WHITE))
            .append(new TextComponent(" into the gold deck: you carry, or in the chest").withStyle(style -> style.withColor(GREY)));
        y = this.wrapped(pose, font, heading, x, y, columnW - 12, WHITE) + 2;
        if (this.statCores.isEmpty()) {
            y = this.wrapped(pose, font, new TextComponent("No stat cores in your inventory or the chest by the binder."), x, y, columnW - 12, GREY) + 2;
        } else {
            boolean usable = sockets > 0;
            int corePerRow = Math.max(1, (columnW - 2 * x + (PITCH_X - SQUARE)) / PITCH_X);
            for (int i = 0; i < this.statCores.size(); i++) {
                VaultAdapter.StatCore core = this.statCores.get(i);
                int sx = x + (i % corePerRow) * PITCH_X;
                int sy = y + (i / corePerRow) * (SQUARE + 4);
                boolean in = false;
                for (ItemStack picked : this.goldCores) {
                    in |= core.kind().equals(VaultAdapter.coreKind(picked));
                }
                boolean hover = inside(mouseX, mouseY, sx, sy, SQUARE, SQUARE);
                GuiComponent.fill(pose, sx, sy, sx + SQUARE, sy + SQUARE, in ? BinderLayout.GOLD : hover && usable ? 0xFF9A9AA8 : 0xFF55566A);
                GuiComponent.fill(pose, sx + 1, sy + 1, sx + SQUARE - 1, sy + SQUARE - 1, 0xFF2A2B33);
                this.renderItem(core.core(), sx + 3, sy + 3, 1.0F);
                if (!usable) {
                    // Greyed: no gold deck (or it has no sockets) to put it in.
                    pose.pushPose();
                    pose.translate(0.0, 0.0, 300.0);
                    GuiComponent.fill(pose, sx + 1, sy + 1, sx + SQUARE - 1, sy + SQUARE - 1, 0xA01A1B22);
                    pose.popPose();
                } else {
                    this.regions.add(new Region(sx, sy, SQUARE, SQUARE, () -> this.clickCore(core, net.minecraft.client.gui.screens.Screen.hasShiftDown())));
                }
                if (hover) {
                    List<Component> lines = new ArrayList<>(this.itemTooltip(core.core()));
                    lines.add(new TextComponent("§8" + (core.fromChest() ? "In the chest by the binder." : "In your inventory.")));
                    if (VaultAdapter.coreRollsSlots(core.core())) {
                        lines.add(new TextComponent("§6Picks its slots at random when socketed: a real deck may differ."));
                    }
                    lines.add(new TextComponent(!usable ? (base < 0 ? "§7Pick a deck type above first." : "§7The gold deck has no sockets.")
                        : in ? "§7In the gold deck. Click its socket to take it out." : "§7Click: into the first socket. Shift-click: the next empty one."));
                    this.tooltip = lines;
                }
            }
            y += ((this.statCores.size() + corePerRow - 1) / corePerRow) * (SQUARE + 4);
            // At three-quarter size, wrapped to the column.
            for (net.minecraft.util.FormattedCharSequence hint : font.split(new TextComponent("Click: first socket. Shift-click: next empty one."),
                (int) ((columnW - 12) / 0.75F))) {
                pose.pushPose();
                pose.translate(x, y + 1, 0.0);
                pose.scale(0.75F, 0.75F, 1.0F);
                font.draw(pose, hint, 0, 0, GREY);
                pose.popPose();
                y += 8;
            }
            y += 2;
        }

        return y;
    }

    /** Text wrapped to maxW, a line every 10 pixels from y; returns the y under the last line. */
    private int wrapped(PoseStack pose, Font font, Component text, int x, int y, int maxW, int colour) {
        for (net.minecraft.util.FormattedCharSequence line : font.split(text, Math.max(20, maxW))) {
            font.draw(pose, line, x, y, colour);
            y += 10;
        }
        return y;
    }

    /**
     * The Active toggle, a tall button in the margin: INACTIVE in grey with no
     * Active deck; with one, ACTIVE in that deck's colour (the IN faded), and a
     * click leaves none Active. Clicking it inactive does nothing (yet).
     */
    private void drawToggle(PoseStack pose, Font font, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        int x = screen.getGuiLeft() + BinderLayout.TOGGLE_X;
        int y = screen.getGuiTop() + BinderLayout.TOGGLE_TOP;
        int w = BinderLayout.TOGGLE_W;
        int h = BinderLayout.TOGGLE_BOTTOM - BinderLayout.TOGGLE_TOP;
        boolean on = !this.placement.equals("NONE");
        int colour = this.activeColour();
        if (on) {
            GuiComponent.fill(pose, x, y, x + w, y + h, colour);
            GuiComponent.fill(pose, x + 1, y + 1, x + w - 1, y + h - 1, 0xFF24252E);
        } else {
            GuiComponent.fill(pose, x, y, x + w, y + h, 0xFF6A6A72);
            GuiComponent.fill(pose, x + 1, y + 1, x + w - 1, y + h - 1, 0xFF9A9AA2);
        }
        String word = "INACTIVE";
        int pitch = (h - 8) / word.length();
        int ly = y + (h - pitch * (word.length() - 1) - 8) / 2;
        for (int i = 0; i < word.length(); i++) {
            String letter = word.substring(i, i + 1);
            int letterColour = !on ? mutedCycle(i) : i < 2 ? 0x30FFFFFF : colour;
            font.draw(pose, letter, x + (w - font.width(letter)) / 2.0F + 0.5F, ly + i * pitch, letterColour);
        }
        if (on) {
            this.regions.add(new Region(x, y, w, h, () -> this.pickActive(this.activeKey)));
        }
        if (inside(mouseX, mouseY, x, y, w, h)) {
            this.tooltip = on ? List.of(new TextComponent(this.activeLabel()), new TextComponent("§7Active. Click to have none Active."))
                : List.of(new TextComponent("No Active deck"), new TextComponent("§7Click Binder, Equipt or Held Deck to pick one."));
        }
    }

    /** The three deck colours, muted halfway to the inactive grey: teal, plum, rose. */
    private static final int[] MUTED = {0x4A8197, 0x874A8F, 0x9C5370};
    /** One trip through the three, in milliseconds; each letter runs a little behind the one above. */
    private static final long CYCLE_MS = 10_000L;
    private static final long LETTER_LAG_MS = 500L;

    /** The colour of INACTIVE's letter i now: slowly cycling through the muted deck colours. */
    private static int mutedCycle(int letter) {
        long t = Math.floorMod(System.currentTimeMillis() - letter * LETTER_LAG_MS, CYCLE_MS);
        float phase = t * MUTED.length / (float) CYCLE_MS;
        int from = (int) phase;
        float f = phase - from;
        int a = MUTED[from % MUTED.length];
        int b = MUTED[(from + 1) % MUTED.length];
        int red = Math.round(((a >> 16) & 0xFF) * (1 - f) + ((b >> 16) & 0xFF) * f);
        int green = Math.round(((a >> 8) & 0xFF) * (1 - f) + ((b >> 8) & 0xFF) * f);
        int blue = Math.round((a & 0xFF) * (1 - f) + (b & 0xFF) * f);
        return 0xFF000000 | red << 16 | green << 8 | blue;
    }

    /** A two-line label in small text, centred on cx. */
    private void label(PoseStack pose, Font font, String first, String second, float cx, float y, int colour) {
        this.small(pose, font, first, cx, y, colour);
        this.small(pose, font, second, cx, y + 7, colour);
    }

    private void small(PoseStack pose, Font font, String text, float cx, float y, int colour) {
        pose.pushPose();
        pose.translate(cx, y, 0.0);
        pose.scale(0.75F, 0.75F, 1.0F);
        font.draw(pose, text, -font.width(text) / 2.0F, 0, colour);
        pose.popPose();
    }

    private static boolean inside(double mouseX, double mouseY, int x, int y, int w, int h) {
        return mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
    }

    /** Draws an item icon at the usual size, lifted by z (above Vault's own items). */
    private void renderItemAt(ItemStack stack, int x, int y, float z) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        PoseStack view = RenderSystem.getModelViewStack();
        view.pushPose();
        view.translate(0.0F, 0.0F, z);
        RenderSystem.applyModelViewMatrix();
        this.mc.getItemRenderer().renderAndDecorateItem(stack, x, y);
        view.popPose();
        RenderSystem.applyModelViewMatrix();
    }

    /** Draws an item icon, scaled (1 = the usual 16 pixels). */
    void renderItem(ItemStack stack, int x, int y, float scale) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        PoseStack view = RenderSystem.getModelViewStack();
        view.pushPose();
        view.translate(x, y, 0.0F);
        view.scale(scale, scale, 1.0F);
        RenderSystem.applyModelViewMatrix();
        this.mc.getItemRenderer().renderAndDecorateItem(stack, 0, 0);
        view.popPose();
        RenderSystem.applyModelViewMatrix();
    }
}
