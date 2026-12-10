package vhdeckopt.client;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiComponent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.world.item.ItemStack;
import vhdeckopt.Network;
import vhdeckopt.Weights;
import vhdeckopt.search.Annealer;
import vhdeckopt.search.AutoCap;
import vhdeckopt.search.Scoring;
import vhdeckopt.search.Shortlist;
import vhdeckopt.vault.VaultAdapter;

/**
 * The strip above the binder: a box above each deck, and the stats above the
 * binder itself.
 *
 * Preview layouts (gold), above the preview: the best three layouts of the
 * deck type or core trial picked in Best, with their gains over your Active
 * deck as it is. The picked row (#1 to start) is the one in the preview. Its
 * Apply is always greyed: you craft that deck, or socket that core, yourself.
 *
 * Active layouts (the Active deck's colour), above Vault's deck area: your
 * deck as it is, then up to three better layouts. Clicking one shows it in
 * the preview spot, every slot that changes outlined; Vault's own deck area
 * always shows the deck as it is. Apply moves the cards for the picked layout
 * (#1 if none is picked), after a second click to confirm. Whichever box was
 * clicked last has the preview spot.
 *
 * Stats, above the binder: the weights and caps every search uses, and a
 * value column for each deck (Active: now, and the layout Apply would use;
 * Preview: its picked layout). "All" lists every stat a card can give;
 * "Active" the ones you have weighted plus any either deck has. Stats that
 * are not numbers, like an ability's level, are left out here and in
 * scoring. A changed weight or cap lights Re-run; nothing searches again
 * until you press it.
 */
final class ActiveStrip {
    private static final int WHITE = 0xFFFFFF;
    private static final int GREY = 0x9A9AA2;
    private static final int DIM = 0x6A6C74;
    private static final int GREEN = 0x60E060;
    private static final int RED = 0xFF6060;
    private static final int ORANGE = 0xFFA040;
    private static final int GOLD = BinderLayout.GOLD & 0xFFFFFF;
    private static final int ROW = 11;
    private static final int KEY_ESCAPE = 256;
    private static final int KEY_ENTER = 257;
    private static final int KEY_KEYPAD_ENTER = 335;
    private static final int KEY_BACKSPACE = 259;
    /** The binder's own columns start 50 across from its corner point; the stats sit above them. */
    private static final int STATS_LEFT = 52;

    /** Whether the stats list shows every stat (true) or only the active ones; null until first decided. */
    private static Boolean showAll;

    private record Region(int x, int y, int w, int h, Runnable action) {
        boolean contains(double mouseX, double mouseY) {
            return mouseX >= this.x && mouseX < this.x + this.w && mouseY >= this.y && mouseY < this.y + this.h;
        }
    }

    /** A layout of a deck: its cards per slot, its totals, the game's wording, and how many slots change. */
    private record View(int[] layout, double[] totals, Map<String, String> display, int changes) {
    }

    /** In the Preview box: its picked layout (#1 unless another row is picked), for the preview. */
    record GoldPick(int deck, int[] layout, List<Component> text, int number, double gain, boolean rough) {
    }

    /** What the preview shows for a picked layout of your Active deck. */
    record LayoutPreview(VaultAdapter.DeckProblem problem, int[] layout, int[] current, List<Component> text, ItemStack icon,
                         int number, double gain, int moves, String name) {
    }

    /**
     * A box's middle, between its heading and Apply: a list of items (rows,
     * lines, the cores), scrolled a whole item at a time, so nothing is drawn
     * cut in half. place(h) for each item in order: where to draw it, or NONE
     * when it is scrolled off or does not fit.
     */
    private static final class Scroller {
        static final int NONE = Integer.MIN_VALUE;
        int first;
        private int top;
        private int bottom;
        private int y;
        private int item;
        private int shown;
        private boolean below;

        void begin(int top, int bottom) {
            this.top = top;
            this.bottom = bottom;
            this.y = top;
            this.item = 0;
            this.shown = 0;
            this.below = false;
        }

        int place(int h) {
            int index = this.item++;
            if (index < this.first) {
                return NONE;
            }
            if (this.below || this.y + h > this.bottom) {
                this.below = true;
                return NONE;
            }
            int at = this.y;
            this.y += h;
            this.shown++;
            return at;
        }

        void scroll(int direction) {
            if (direction > 0 && this.below) {
                this.first++;
            } else if (direction < 0 && this.first > 0) {
                this.first--;
            }
        }

        /** After the items: keeps the list in range, and draws a scroll bar when there is more above or below. */
        void end(PoseStack pose, int barX) {
            if (this.first > 0 && this.first >= this.item) {
                this.first = Math.max(0, this.item - 1);
            }
            if (this.first == 0 && !this.below) {
                return;
            }
            int barH = this.bottom - this.top;
            int total = Math.max(1, this.item);
            int thumbH = Math.max(6, barH * Math.max(1, this.shown) / total);
            int thumbY = this.top + (barH - thumbH) * this.first / Math.max(1, total - Math.max(1, this.shown));
            GuiComponent.fill(pose, barX, this.top, barX + 2, this.bottom, 0xFF2B2B33);
            GuiComponent.fill(pose, barX, Math.min(thumbY, this.bottom - thumbH), barX + 2, Math.min(thumbY, this.bottom - thumbH) + thumbH, 0xFF9A9AA8);
        }
    }

    /**
     * One box's layouts. The Active box: row 0 is the deck as it is, then the
     * better layouts. The Preview box: row 0 is your Active deck as it is (the
     * gains are measured from it, but it is not listed), then the preview
     * deck's best three, better than yours or not.
     */
    private final class Box {
        final boolean gold;
        SearchQueue shownQueue;
        int shownSubject = -1;
        int shownVersion = -1;
        VaultAdapter.DeckProblem problem;
        VaultAdapter.Evaluator evaluator;
        Scoring scoring;
        final List<View> views = new ArrayList<>();
        /** The picked row (1 to 3), or 0 for none (the Preview box always has one once it has layouts). */
        int selected;
        int hiddenTies;
        /** How many of the rows after the first beat the deck as it is (the rest are below it). */
        int betterCount;
        String error;
        int textFor = -1;
        int textVersion = -1;
        List<Component> text = List.of();
        /** Preview box: your Active deck as it is, in its own stats, and the scoring for it. */
        double[] nowTotals;
        VaultAdapter.DeckProblem nowProblem;
        Scoring nowScoring;
        final Scroller scroller = new Scroller();

        Box(boolean gold) {
            this.gold = gold;
        }

        void reset() {
            this.shownQueue = null;
            this.shownSubject = -1;
            this.shownVersion = -1;
            this.problem = null;
            this.views.clear();
            this.selected = 0;
            this.textFor = -1;
            this.error = null;
            this.nowTotals = null;
            this.nowProblem = null;
            this.nowScoring = null;
            this.scroller.first = 0;
        }

        /** Picks up the deck once it is read, and its layouts whenever the search has new ones. */
        void collect(SearchQueue queue, int subject, SearchQueue.Deck mine) {
            if (queue != this.shownQueue || (subject != this.shownSubject && this.shownSubject >= 0)) {
                this.reset();
                this.shownQueue = queue;
            }
            if (queue == null || subject < 0) {
                return;
            }
            SearchQueue.Deck deck = queue.deck(subject);
            if (!deck.captured() || (this.gold && mine != null && !mine.captured())) {
                return;
            }
            if (this.problem != deck.problem || subject != this.shownSubject) {
                this.shownSubject = subject;
                this.scroller.first = 0;
                this.selected = 0;
                this.textFor = -1;
                this.problem = deck.problem;
                this.evaluator = deck.viewEvaluator;
                if (this.gold && mine != null) {
                    this.nowProblem = mine.problem;
                    this.nowTotals = mine.viewEvaluator.totals(mine.problem.current());
                } else {
                    this.nowProblem = null;
                    this.nowTotals = null;
                }
                this.rebuildScoring();
                this.shownVersion = -1;
                if (!this.gold) {
                    ActiveStrip.this.applyArmed = false;
                }
            }
            if (deck.version == this.shownVersion) {
                return;
            }
            this.shownVersion = deck.version;
            this.views.clear();
            this.hiddenTies = 0;
            this.betterCount = 0;
            this.error = null;
            if (!this.gold) {
                ActiveStrip.this.applyArmed = false;
            }
            int[] now = this.problem.current();
            try {
                this.views.add(this.gold ? this.yoursNow(mine) : view(this.evaluator, this.problem, now));
                List<Annealer.Result> results = deck.best();
                if (results != null) {
                    // Preview: its best three, better than yours or not.
                    double currentScore = this.gold || !deck.currentMeetsTargets ? Double.NEGATIVE_INFINITY : this.nowScore();
                    List<Shortlist.Entry<int[]>> entries = new ArrayList<>();
                    for (Annealer.Result result : results) {
                        int[] layout = result.layout();
                        entries.add(new Shortlist.Entry<>(layout, this.scoring.score(this.evaluator.totals(layout)), changes(layout, now)));
                    }
                    if (this.gold) {
                        Shortlist.Outcome<int[]> outcome = Shortlist.of(currentScore, entries, ActiveStrip.this.layoutRows());
                        this.hiddenTies = outcome.hiddenTies();
                        for (int[] layout : outcome.better()) {
                            this.views.add(view(this.evaluator, this.problem, layout));
                        }
                    } else {
                        // Your deck: always layoutRows() rows when found, the better ones first, then the
                        // closest below yours (to step back to, or compare), as Apply can use any of them.
                        Shortlist.Filled<int[]> filled = Shortlist.fill(currentScore, entries, ActiveStrip.this.layoutRows());
                        this.hiddenTies = filled.hiddenTies();
                        this.betterCount = filled.better().size();
                        for (int[] layout : filled.better()) {
                            this.views.add(view(this.evaluator, this.problem, layout));
                        }
                        for (int[] layout : filled.worse()) {
                            this.views.add(view(this.evaluator, this.problem, layout));
                        }
                    }
                }
            } catch (RuntimeException e) {
                this.error = "Could not show the layouts: " + e;
            }
            if (this.selected >= this.views.size()) {
                this.selected = 0;
            }
            if (this.gold && this.selected == 0 && this.views.size() > 1) {
                this.selected = 1;
            }
        }

        /** The Preview box's row 0: your Active deck as it is, its stats moved over by name (a stat it lacks is 0). */
        private View yoursNow(SearchQueue.Deck mine) {
            List<String> keys = this.problem.attributeKeys();
            double[] totals = new double[keys.size()];
            Map<String, String> display = Map.of();
            if (mine != null && this.nowTotals != null) {
                List<String> mineKeys = mine.problem.attributeKeys();
                for (int i = 0; i < keys.size(); i++) {
                    int at = mineKeys.indexOf(keys.get(i));
                    totals[i] = at >= 0 ? this.nowTotals[at] : 0.0;
                }
                display = mine.viewEvaluator.display(mine.problem.current());
            }
            return new View(this.problem.current().clone(), totals, display, 0);
        }

        /** The score the gains are measured from: your Active deck as it is. */
        double nowScore() {
            if (this.gold) {
                return this.nowScoring == null || this.nowTotals == null ? 0.0 : this.nowScoring.score(this.nowTotals);
            }
            return this.views.isEmpty() ? 0.0 : this.scoring.score(this.views.get(0).totals());
        }

        /** The row Apply, the preview and the value column go by: the picked one, else #1, else none (0). */
        int target() {
            return this.selected > 0 && this.selected < this.views.size() ? this.selected : this.views.size() > 1 ? 1 : 0;
        }

        boolean ready() {
            return this.problem != null && !this.views.isEmpty();
        }

        void refreshText(View view) {
            if (this.textFor != this.selected || this.textVersion != this.shownVersion) {
                this.textFor = this.selected;
                this.textVersion = this.shownVersion;
                try {
                    this.text = this.evaluator.deckText(view.layout());
                } catch (RuntimeException e) {
                    this.text = List.of(new TextComponent("Could not build the deck's text: " + e));
                }
            }
        }

        void rebuildScoring() {
            if (this.problem != null) {
                this.scoring = ActiveStrip.this.scoringFor(this.problem);
            }
            if (this.nowProblem != null) {
                this.nowScoring = ActiveStrip.this.scoringFor(this.nowProblem);
            }
        }
    }

    private final Minecraft mc = Minecraft.getInstance();
    private final BestPanel owner;
    private final List<Region> regions = new ArrayList<>();
    private final Box active = new Box(false);
    private final Box preview = new Box(true);

    /** The deck the stats list was ordered for, and its numeric stats in name order. */
    private VaultAdapter.DeckProblem orderFor;
    private List<Integer> numericOrder = List.of();
    private int scroll;

    private String editKey;
    private boolean editCap;
    private String editText = "";

    private boolean applyArmed;
    private boolean applying;
    private String notice;
    private boolean noticeGood;

    private List<Component> tooltip;
    /** The plan of cores picked in the Active box (its queue index), shown in the preview spot; -1 for none. */
    private int selectedPlan = -1;
    private int planTextFor = -1;
    private int planTextVersion = -1;
    private List<Component> planText = List.of();
    /** Where the tooltip's right edge goes (left of the button it is about), or null to follow the mouse. */
    private Integer tooltipRight;

    ActiveStrip(BestPanel owner) {
        this.owner = owner;
    }

    /** A new search started: forget the old decks' layouts. */
    void reset() {
        this.active.reset();
        this.preview.reset();
        this.selectedPlan = -1;
        this.applyArmed = false;
        this.editKey = null;
    }

    // ---- Keeping up with the search ----

    private void collect() {
        SearchQueue queue = this.owner.queue();
        int activeIndex = this.owner.activeIndex();
        int goldIndex = queue == null ? -1 : this.owner.selectedIndex();
        if (queue != null) {
            // What you picked last is searched first: the gold deck, else your Active deck.
            int focus = goldIndex >= 0 ? goldIndex : activeIndex;
            if (focus >= 0 && queue.focusIndex() != focus) {
                queue.focus(focus, this.owner.weights());
            }
        }
        if (queue != null) {
            // What you are looking at gets a deeper search once its full search is done: the gold deck,
            // your Active deck and the plans listed for it.
            queue.refine(goldIndex, this.owner.weights());
            queue.refine(activeIndex, this.owner.weights());
            for (BestPanel.PlanView plan : this.owner.activePlans()) {
                queue.refine(plan.index(), this.owner.weights());
            }
        }
        SearchQueue.Deck mine = queue != null && activeIndex >= 0 ? queue.deck(activeIndex) : null;
        this.active.collect(queue, activeIndex, null);
        this.preview.collect(queue, goldIndex, mine);
        if (showAll == null && (this.active.problem != null || this.preview.problem != null)) {
            // First time: every stat, until some weight has been set.
            showAll = !this.owner.weights().anySet();
        }
    }

    /** Picked in Active layouts: the layout for the preview spot, or null when none is picked there. */
    LayoutPreview preview() {
        Box box = this.active;
        SearchQueue queue = this.owner.queue();
        if (this.selectedPlan >= 0 && queue != null && this.selectedPlan < queue.decks().size()) {
            // A plan of cores: your deck with them socketed, in its best layout.
            SearchQueue.Deck deck = queue.deck(this.selectedPlan);
            List<Annealer.Result> best = deck.best();
            if (!deck.captured() || best == null || best.isEmpty()) {
                return null;
            }
            int[] layout = best.get(0).layout();
            if (this.planTextFor != this.selectedPlan || this.planTextVersion != deck.version) {
                this.planTextFor = this.selectedPlan;
                this.planTextVersion = deck.version;
                try {
                    this.planText = deck.viewEvaluator.deckText(layout);
                } catch (RuntimeException e) {
                    this.planText = List.of(new TextComponent("Could not build the deck's text: " + e));
                }
            }
            double gain = 0.0;
            for (BestPanel.PlanView plan : this.owner.activePlans()) {
                if (plan.index() == this.selectedPlan) {
                    gain = plan.gain();
                }
            }
            ItemStack icon = this.owner.activeIndex() < 0 ? ItemStack.EMPTY : queue.deck(this.owner.activeIndex()).choice.icon();
            return new LayoutPreview(deck.problem, layout, deck.problem.current(), this.planText, icon, 0, gain,
                changes(layout, deck.problem.current()), "+ " + deck.choice.core());
        }
        if (box.selected <= 0 || box.selected >= box.views.size() || box.problem == null) {
            return null;
        }
        View view = box.views.get(box.selected);
        box.refreshText(view);
        double gain = box.scoring.score(view.totals()) - box.nowScore();
        ItemStack icon = queue == null || this.owner.activeIndex() < 0 ? ItemStack.EMPTY : queue.deck(this.owner.activeIndex()).choice.icon();
        return new LayoutPreview(box.problem, view.layout(), box.problem.current(), box.text, icon, box.selected, gain, view.changes(),
            "Layout #" + box.selected);
    }

    /** How many layouts the Preview and Active boxes list (3 or 5). */
    private int layoutRows() {
        return this.owner.weights().layoutRows;
    }

    /** The number of layouts to list changed: both boxes rebuild their rows. */
    void layoutRowsChanged() {
        this.active.shownVersion = -1;
        this.preview.shownVersion = -1;
    }

    /** Hides the Active layout or plan in the preview spot (a deck type was picked, or the marker clicked). */
    void clearPreview() {
        this.active.selected = 0;
        this.selectedPlan = -1;
    }

    /** The Preview box's picked layout, or null (no gold deck, or nothing found yet). */
    GoldPick goldPick() {
        Box box = this.preview;
        if (box.problem == null || box.selected <= 0 || box.selected >= box.views.size()) {
            return null;
        }
        View view = box.views.get(box.selected);
        box.refreshText(view);
        SearchQueue queue = this.owner.queue();
        boolean rough = queue == null || queue.deck(box.shownSubject).full == null;
        return new GoldPick(box.shownSubject, view.layout(), box.text, box.selected, box.scoring.score(view.totals()) - box.nowScore(), rough);
    }

    private void pickActive(int index) {
        Box box = this.active;
        box.selected = index == 0 || index == box.selected ? 0 : index;
        this.selectedPlan = -1;
    }

    private void pickPreview(int index) {
        if (index > 0 && index == this.preview.selected && this.owner.goldShown()) {
            // The shown row again: out of the preview spot, as with an Active layout (still picked, to come back).
            this.owner.hideGold();
            return;
        }
        if (index > 0) {
            this.preview.selected = index;
            // The preview spot goes back to the gold deck, shown again if it was hidden.
            this.owner.showGold();
        }
    }

    private void pickPlan(int index) {
        this.selectedPlan = index == this.selectedPlan ? -1 : index;
        this.active.selected = 0;
    }

    private static View view(VaultAdapter.Evaluator evaluator, VaultAdapter.DeckProblem problem, int[] layout) {
        return new View(layout.clone(), evaluator.totals(layout), evaluator.display(layout), changes(layout, problem.current()));
    }

    private static int changes(int[] layout, int[] current) {
        int changes = 0;
        for (int slot = 0; slot < layout.length; slot++) {
            if (layout[slot] != current[slot]) {
                changes++;
            }
        }
        return changes;
    }

    /** The scoring the boxes are shown with: the current weights and caps, numbers only. */
    private Scoring scoringFor(VaultAdapter.DeckProblem problem) {
        List<String> keys = problem.attributeKeys();
        double[] weights = new double[keys.size()];
        double[] caps = new double[keys.size()];
        Map<String, AutoCap> autoCaps = this.owner.autoCaps();
        for (int i = 0; i < keys.size(); i++) {
            weights[i] = problem.isNumeric(i) ? this.owner.weights().get(keys.get(i)) : 0.0;
            caps[i] = AutoCap.capFor(this.owner.weights().cap(keys.get(i)), autoCaps.get(keys.get(i)));
        }
        return new Scoring(weights, problem.norms(), caps);
    }

    // ---- Input ----

    boolean mouseClicked(double mouseX, double mouseY) {
        boolean wasEditing = this.editKey != null;
        for (Region region : this.regions) {
            if (region.contains(mouseX, mouseY)) {
                OptimizerOverlay.click();
                boolean wasArmed = this.applyArmed;
                if (!this.applying) {
                    this.notice = null;
                }
                if (wasEditing) {
                    this.commitEdit();
                }
                region.action().run();
                if (wasArmed) {
                    this.applyArmed = false;
                }
                return true;
            }
        }
        if (wasEditing) {
            this.commitEdit();
        }
        this.applyArmed = false;
        return false;
    }

    /** Mouse wheel over the stats list scrolls it. */
    boolean scroll(double delta, double mouseX, double mouseY, AbstractContainerScreen<?> screen) {
        if (mouseY >= 0 && mouseY < this.bottom(screen)) {
            for (Box box : List.of(this.preview, this.active)) {
                int left = box == this.preview ? this.previewBoxX(screen) : this.activeBoxX(screen);
                if (mouseX >= left && mouseX < left + this.boxW()) {
                    box.scroller.scroll(delta > 0 ? -1 : 1);
                    return true;
                }
            }
        }
        int x = this.statsX(screen);
        if (mouseX >= x && mouseX < x + this.statsW(screen) && mouseY >= 0 && mouseY < this.bottom(screen)) {
            this.scroll -= (int) Math.signum(delta) * 2;
            return true;
        }
        return false;
    }

    /** True when the key was used for typing a number (the binder must not see it). */
    boolean keyPressed(int key) {
        if (this.editKey == null) {
            return false;
        }
        if (key == KEY_ESCAPE) {
            this.editKey = null;
        } else if (key == KEY_ENTER || key == KEY_KEYPAD_ENTER) {
            this.commitEdit();
        } else if (key == KEY_BACKSPACE && !this.editText.isEmpty()) {
            this.editText = this.editText.substring(0, this.editText.length() - 1);
        }
        return true;
    }

    /** True when the character went into a number being typed. */
    boolean charTyped(char c) {
        if (this.editKey == null) {
            return false;
        }
        if (this.editText.length() < 12 && (Character.isDigit(c) || c == '.' || c == '-')) {
            this.editText += c;
        }
        return true;
    }

    boolean editing() {
        return this.editKey != null;
    }

    private void startEdit(String key, boolean cap) {
        this.editKey = key;
        this.editCap = cap;
        Weights weights = this.owner.weights();
        Double value = cap ? weights.cap(key) : Double.valueOf(weights.get(key));
        this.editText = value == null ? "" : OptimizerOverlay.number(value);
    }

    /** Saves what was typed. An empty cap removes the cap; anything unreadable changes nothing. */
    private void commitEdit() {
        String key = this.editKey;
        this.editKey = null;
        if (key == null) {
            return;
        }
        String text = this.editText.trim();
        Weights weights = this.owner.weights();
        try {
            if (this.editCap) {
                weights.setCap(key, text.isEmpty() ? null : Double.parseDouble(text));
            } else if (!text.isEmpty()) {
                weights.set(key, Double.parseDouble(text));
            }
        } catch (NumberFormatException e) {
            return;
        }
        this.weightsChanged();
    }

    private void nudge(String key, int direction) {
        double step = Screen.hasShiftDown() ? 1.0 : 0.25;
        Weights weights = this.owner.weights();
        weights.set(key, weights.get(key) + direction * step);
        this.weightsChanged();
    }

    private void weightsChanged() {
        this.owner.weightsChanged();
        this.active.rebuildScoring();
        this.preview.rebuildScoring();
    }

    private void apply(View view) {
        if (!this.applyArmed) {
            this.applyArmed = true;
            return;
        }
        this.applyArmed = false;
        this.applying = true;
        this.notice = "Asking the server to move the cards...";
        this.noticeGood = true;
        VaultAdapter.DeckProblem problem = this.active.problem;
        Network.CHANNEL.sendToServer(new Network.Apply(this.owner.menu().containerId, problem.where(),
            problem.wanted(problem.current()), problem.wanted(view.layout())));
    }

    void applyResult(boolean applied, String text) {
        this.applying = false;
        this.notice = text;
        this.noticeGood = applied;
    }

    private boolean serverHasMod() {
        return ClientHooks.serverProblem() == null;
    }

    // ---- Where the panes go ----

    /** The Preview box: above the preview, the same width. */
    private int previewBoxX(AbstractContainerScreen<?> screen) {
        return BinderLayout.previewLeft(screen);
    }

    /** The Active box: above Vault's deck area and stats box, the same width. */
    private int activeBoxX(AbstractContainerScreen<?> screen) {
        return screen.getGuiLeft() + BinderLayout.STATS_LEFT;
    }

    private int boxW() {
        return BinderLayout.PREVIEW_W;
    }

    /** The stats: above the binder, to the screen's edge. */
    private int statsX(AbstractContainerScreen<?> screen) {
        return screen.getGuiLeft() + STATS_LEFT;
    }

    private int statsW(AbstractContainerScreen<?> screen) {
        return screen.width - BinderLayout.MARGIN - this.statsX(screen);
    }

    /** The bottom of the strip, just above Vault's page tabs. */
    private int bottom(AbstractContainerScreen<?> screen) {
        return screen.getGuiTop() + BinderLayout.STRIP_BOTTOM;
    }

    // ---- Drawing ----

    /** The strip's three panes. Called just after Vault's background, like the Best column. */
    void render(PoseStack pose, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        this.collect();
        this.regions.clear();
        this.tooltip = null;
        this.tooltipRight = null;
        Font font = this.mc.font;
        this.drawPreviewBox(pose, font, screen, mouseX, mouseY);
        this.drawActiveBox(pose, font, screen, mouseX, mouseY);
        this.drawStats(pose, font, screen, mouseX, mouseY);
    }

    List<Component> tooltip() {
        return this.tooltip;
    }

    /** Where the tooltip's right edge must end, or null to draw it at the mouse as usual. */
    Integer tooltipRight() {
        return this.tooltipRight;
    }

    boolean over(double mouseX, double mouseY) {
        for (Region region : this.regions) {
            if (region.contains(mouseX, mouseY)) {
                return true;
            }
        }
        return false;
    }

    /** For the status icon in the bottom row: what has been read and how far the search has got. */
    List<Component> statusLines() {
        List<Component> lines = new ArrayList<>();
        lines.add(new TextComponent("Status"));
        BinderCache cache = this.owner.cache();
        lines.add(new TextComponent("§7" + (cache.whole() ? "Read the whole binder: " + cache.size() + " cards."
            : ClientHooks.serverSendsBinder() ? "Reading the binder: " + cache.size() + " cards so far."
            : "Binder pages seen: " + cache.pagesSeen() + "/" + VaultAdapter.binderPages(this.owner.menu()) + ". Flip pages to read the rest.")));
        if (this.owner.decksRead() != null) {
            lines.add(new TextComponent("§7" + this.owner.decksRead()));
        }
        String where = ClientHooks.chestWhere(this.owner.menu());
        if (where != null && !where.isEmpty()) {
            lines.add(new TextComponent("§7Cores from " + where + "."));
        }
        SearchQueue queue = this.owner.queue();
        if (queue != null) {
            int n = queue.decks().size();
            lines.add(new TextComponent("§7Searched: quick " + queue.quickDoneCount() + "/" + n + ", full " + queue.fullDoneCount() + "/" + n + "."));
        }
        String hunts = this.owner.coreHuntStatus();
        if (hunts != null) {
            lines.add(new TextComponent("§7" + hunts));
        }
        String server = ClientHooks.serverProblem();
        if (server != null && !server.startsWith("Checking")) {
            lines.add(new TextComponent("§6" + server));
        }
        if (this.notice != null) {
            lines.add(new TextComponent((this.noticeGood ? "§a" : "§c") + this.notice));
        }
        return lines;
    }

    /** A box's frame, in its deck's colour. */
    private static void frame(PoseStack pose, int x, int top, int w, int bottom, int colour) {
        GuiComponent.fill(pose, x, top, x + w, top + 1, colour);
        GuiComponent.fill(pose, x, bottom - 1, x + w, bottom, colour);
        GuiComponent.fill(pose, x, top, x + 1, bottom, colour);
        GuiComponent.fill(pose, x + w - 1, top, x + w, bottom, colour);
    }

    /** The plan hunt's progress bar: what it is on, filled as far as it has got (dim while it waits its turn). */
    private static void bar(PoseStack pose, Font font, int x, int y, int w, BestPanel.HuntProgress progress) {
        GuiComponent.fill(pose, x, y + 1, x + w, y + 9, 0xFF2B2B33);
        GuiComponent.fill(pose, x, y + 1, x + (int) (w * Math.max(0.0, Math.min(1.0, progress.done()))), y + 9,
            progress.running() ? 0xFF3A7F94 : 0xFF34404A);
        String text = progress.text() + (progress.running() ? " " + (int) (progress.done() * 100) + "%" : "");
        font.draw(pose, font.plainSubstrByWidth(text, w - 4), x + 3, y + 1, progress.running() ? WHITE : GREY);
    }

    /**
     * "refining..." at the right end of a box's title while any of these decks'
     * deeper searches (see SearchQueue.refine) is still to finish, with how far
     * it has got on hover.
     */
    private void refiningMark(PoseStack pose, Font font, int right, int y, SearchQueue queue, List<Integer> decks, int mouseX,
                              int mouseY) {
        if (queue == null) {
            return;
        }
        int waiting = 0;
        double done = 0.0;
        for (int index : decks) {
            if (index < 0 || index >= queue.decks().size()) {
                continue;
            }
            SearchQueue.Deck deck = queue.deck(index);
            if (deck.refining()) {
                waiting++;
                done += deck.full == null ? 0.0 : deck.refineProgress();
            }
        }
        if (waiting == 0) {
            return;
        }
        // The dots move, so it reads as still working.
        String label = "refining" + ".".repeat(1 + (int) (System.currentTimeMillis() / 400L % 3));
        int lw = font.width("refining...");
        this.small(pose, font, label, right - lw * 3 / 4, y + 1, GREY, lw);
        if (inside(mouseX, mouseY, right - lw * 3 / 4, y, lw * 3 / 4, 9)) {
            this.tooltip = List.of(new TextComponent("Still searching deeper"),
                new TextComponent("§7What you are looking at gets a longer search once the full"),
                new TextComponent("§7one is done: a better layout may still turn up here."),
                new TextComponent("§7" + (int) (100 * done / waiting) + "% done" + (waiting > 1 ? " (" + waiting + " decks)" : "")));
        }
    }

    /** Whether the Active deck's deeper search is still to finish (Apply says so). */
    private boolean activeRefining() {
        SearchQueue queue = this.owner.queue();
        int index = this.owner.activeIndex();
        return queue != null && index >= 0 && index < queue.decks().size() && queue.deck(index).refining();
    }

    /** A search's progress bar, for a deck whose full search is not done. */
    private static void progress(PoseStack pose, Font font, int x, int y, int w, SearchQueue.Deck deck, boolean rough) {
        double done = deck.fullProgress();
        GuiComponent.fill(pose, x, y + 1, x + w, y + 9, 0xFF2B2B33);
        GuiComponent.fill(pose, x, y + 1, x + (int) (w * Math.min(1.0, done)), y + 9, 0xFF3A7F94);
        String status = !deck.fullRunning() ? "Waiting for a search thread"
            : "Searching " + (int) (done * 100) + "%" + (rough ? ", rough so far" : "");
        font.draw(pose, font.plainSubstrByWidth(status, w - 4), x + 3, y + 1, WHITE);
    }

    /** Preview layouts, in gold, above the preview: the gold deck's best three; Apply always greyed. */
    private void drawPreviewBox(PoseStack pose, Font font, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        Box box = this.preview;
        int left = this.previewBoxX(screen);
        int top = 2;
        int bottom = this.bottom(screen);
        frame(pose, left, top, this.boxW(), bottom, BinderLayout.GOLD);
        int x = left + 5;
        int w = this.boxW() - 10;
        int y = top + 5;
        font.draw(pose, "Preview layouts", x, y, GOLD);
        SearchQueue queue = this.owner.queue();
        int gold = queue == null ? -1 : this.owner.selectedIndex();
        this.refiningMark(pose, font, x + w, y, queue, gold < 0 ? List.of() : List.of(gold), mouseX, mouseY);
        y += 11;
        String why;
        if (gold < 0) {
            font.draw(pose, font.plainSubstrByWidth("Pick a deck type in Best.", w), x, y, GREY);
            why = "Pick a deck type in Best to see its layouts here.";
        } else {
            why = "A deck you don't have: craft it (and socket its cores at an anvil), put it in the binder's slot,"
                + " then use Apply in the Active box.";
            font.draw(pose, font.plainSubstrByWidth("for " + this.owner.selectedName(), w), x, y, GREY);
            y += 11;
            SearchQueue.Deck deck = queue.deck(gold);
            if (!box.ready() || box.shownSubject != gold) {
                font.draw(pose, font.plainSubstrByWidth(deck.captureError != null ? deck.captureError : "Reading the deck...", w), x, y, GREY);
            } else {
                double nowScore = box.nowScore();
                boolean plain = this.owner.activeIndex() < 0;
                this.small(pose, font, plain ? "scores (no Active deck)" : "gains vs your Active deck (" + OptimizerOverlay.number(nowScore) + ")", x, y, DIM, w);
                y += 11;
                // The rest scrolls (mouse wheel), between here and Apply.
                Scroller list = box.scroller;
                list.begin(y, bottom - 27);
                for (int i = 1; i < box.views.size(); i++) {
                    int ry = list.place(ROW);
                    if (ry == Scroller.NONE) {
                        continue;
                    }
                    View view = box.views.get(i);
                    boolean hover = inside(mouseX, mouseY, x - 2, ry - 1, w + 4, ROW);
                    boolean picked = i == box.selected;
                    if (picked || hover) {
                        GuiComponent.fill(pose, x - 2, ry - 2, x + w + 2, ry + ROW - 2, picked ? (GOLD | 0x40000000) : 0x20FFFFFF);
                    }
                    double score = box.scoring.score(view.totals());
                    double gain = score - nowScore;
                    font.draw(pose, "#" + i, x, ry, WHITE);
                    String scoreText = OptimizerOverlay.number(score);
                    font.draw(pose, scoreText, x + 78 - font.width(scoreText), ry, WHITE);
                    if (!plain) {
                        font.draw(pose, (gain >= 0 ? "+" : "") + OptimizerOverlay.number(gain), x + 84, ry, gain > 0 ? GREEN : gain < 0 ? RED : GREY);
                    }
                    final int index = i;
                    this.regions.add(new Region(x - 2, ry - 1, w + 4, ROW, () -> this.pickPreview(index)));
                    if (hover) {
                        this.tooltip = List.of(new TextComponent(picked && this.active.selected == 0 ? "In the preview." : "Click to see it in the preview."));
                    }
                }
                if (deck.full == null) {
                    int ly = list.place(ROW);
                    if (ly != Scroller.NONE) {
                        progress(pose, font, x, ly, w, deck, box.views.size() > 1);
                    }
                } else if (box.views.size() == 1) {
                    int ly = list.place(ROW);
                    if (ly != Scroller.NONE) {
                        font.draw(pose, "No layouts found for it.", x, ly, GREY);
                    }
                }
                if (box.selected > 0 && box.selected < box.views.size()) {
                    // Previews use every card you have, your decks' too: say how many the picked one
                    // takes from your Active deck, and from your other decks.
                    int activeIndex = this.owner.activeIndex();
                    String yours = activeIndex >= 0 ? queue.deck(activeIndex).choice.label() : "";
                    int[] layout = box.views.get(box.selected).layout();
                    int fromDecks = box.problem.fromOtherDecks(layout, yours);
                    int fromYours = activeIndex >= 0 ? box.problem.fromOtherDecks(layout, "") - fromDecks : 0;
                    String why2 = "Previews use every card you have, including those in your other decks"
                        + " (the binder slot's, your Curio, your inventory's). Your Active deck only uses them with the"
                        + " two-card switch on (bottom left), and Apply can't take cards out of a deck: move them into"
                        + " the binder first.";
                    if (fromYours > 0) {
                        int ly = list.place(ROW + 3);
                        if (ly != Scroller.NONE) {
                            font.draw(pose, font.plainSubstrByWidth("#" + box.selected + ": " + fromYours + " from "
                                + this.owner.activeDescription(), w), x, ly + 3, this.owner.activeColour() & 0xFFFFFF);
                            if (inside(mouseX, mouseY, x, ly + 2, w, ROW)) {
                                this.tooltip = wrap(font, why2, 220);
                            }
                        }
                    }
                    int ly = list.place(fromYours > 0 ? ROW : ROW + 3);
                    if (ly != Scroller.NONE) {
                        int ty = fromYours > 0 ? ly : ly + 3;
                        String text = (fromYours > 0 ? "    " : "#" + box.selected + ": ") + (fromDecks == 0 ? "none from your other decks"
                            : fromDecks + (fromDecks == 1 ? " card" : " cards") + " from your other decks");
                        font.draw(pose, font.plainSubstrByWidth(text, w), x, ty, fromDecks == 0 ? GREY : WHITE);
                        if (inside(mouseX, mouseY, x, ty - 1, w, ROW)) {
                            this.tooltip = wrap(font, why2, 220);
                        }
                    }
                }
                if (box.error != null) {
                    int ly = list.place(ROW);
                    if (ly != Scroller.NONE) {
                        font.draw(pose, font.plainSubstrByWidth(box.error, w), x, ly, RED);
                    }
                }
                list.end(pose, left + this.boxW() - 4);
            }
        }
        this.greyApply(pose, font, x, bottom - 24, w, why, mouseX, mouseY);
    }

    /** Active layouts, in the Active deck's colour, above Vault's deck area: the deck as it is, better layouts, Apply. */
    private void drawActiveBox(PoseStack pose, Font font, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        Box box = this.active;
        int colour = this.owner.activeColour();
        int left = this.activeBoxX(screen);
        int top = 2;
        int bottom = this.bottom(screen);
        frame(pose, left, top, this.boxW(), bottom, colour);
        int x = left + 5;
        int w = this.boxW() - 10;
        int y = top + 5;
        font.draw(pose, "Active layouts", x, y, colour & 0xFFFFFF);
        SearchQueue queue = this.owner.queue();
        int activeIndex = this.owner.activeIndex();
        if (activeIndex >= 0) {
            List<Integer> looked = new ArrayList<>();
            looked.add(activeIndex);
            for (BestPanel.PlanView plan : this.owner.activePlans()) {
                looked.add(plan.index());
            }
            this.refiningMark(pose, font, x + w, y, queue, looked, mouseX, mouseY);
        }
        y += 11;
        if (queue == null || activeIndex < 0) {
            boolean waiting = this.owner.activeWaiting();
            font.draw(pose, font.plainSubstrByWidth(queue == null ? "Reading the decks..." : waiting ? "The deck in the binder:" : "No Active deck.", w), x, y, GREY);
            if (waiting) {
                font.draw(pose, font.plainSubstrByWidth(this.owner.waitingWhen(), w), x, y + 11, GREY);
            } else if (queue != null) {
                font.draw(pose, font.plainSubstrByWidth("Click Binder, Equipt or Held Deck.", w), x, y + 11, GREY);
            }
            this.greyApply(pose, font, x, bottom - 24, w, this.owner.activeWaiting() ? "Not searched yet: put down what you're carrying." : "No Active deck.", mouseX, mouseY);
            return;
        }
        SearchQueue.Deck deck = queue.deck(activeIndex);
        font.draw(pose, font.plainSubstrByWidth("for " + this.owner.activeDescription(), w), x, y, GREY);
        y += 14;
        if (!box.ready()) {
            font.draw(pose, font.plainSubstrByWidth(deck.captureError != null ? deck.captureError : "Reading your deck...", w), x, y, GREY);
            this.greyApply(pose, font, x, bottom - 24, w, "Reading your deck...", mouseX, mouseY);
            return;
        }
        // Between here and Apply, everything scrolls (mouse wheel): the rows, the lines under them, the cores.
        Scroller list = box.scroller;
        list.begin(y, bottom - 27);
        double currentScore = box.nowScore();
        for (int i = 0; i < box.views.size(); i++) {
            if (i == box.betterCount + 1 && deck.full != null) {
                // The rows below your deck from here.
                int dy = list.place(ROW);
                if (dy != Scroller.NONE) {
                    font.draw(pose, font.plainSubstrByWidth(box.betterCount == 0 ? "Yours is best. Next best:" : "Below yours:", w), x, dy, GREY);
                }
            }
            int ry = list.place(ROW);
            if (ry == Scroller.NONE) {
                continue;
            }
            View view = box.views.get(i);
            boolean hover = inside(mouseX, mouseY, x - 2, ry - 1, w + 4, ROW);
            boolean picked = i > 0 && i == box.selected;
            if (picked || hover) {
                GuiComponent.fill(pose, x - 2, ry - 2, x + w + 2, ry + ROW - 2, picked ? (colour & 0xFFFFFF) | 0x40000000 : 0x20FFFFFF);
            }
            double score = box.scoring.score(view.totals());
            font.draw(pose, i == 0 ? "Current" : "#" + i, x, ry, WHITE);
            String scoreText = OptimizerOverlay.number(score);
            font.draw(pose, scoreText, x + 78 - font.width(scoreText), ry, WHITE);
            if (i > 0) {
                double gain = score - currentScore;
                font.draw(pose, (gain >= 0 ? "+" : "") + OptimizerOverlay.number(gain), x + 84, ry, gain > 0 ? GREEN : gain < 0 ? RED : GREY);
                String moves = view.changes() + (view.changes() == 1 ? " move" : " moves");
                this.small(pose, font, moves, x + w - font.width(moves) * 0.75F, ry + 1, GREY, w);
            }
            final int index = i;
            this.regions.add(new Region(x - 2, ry - 1, w + 4, ROW, () -> this.pickActive(index)));
            if (hover && i > 0) {
                this.tooltip = List.of(new TextComponent(i == box.selected ? "Click to hide it from the preview." : "Click to see it in the preview."));
            }
        }
        if (deck.full == null) {
            int ly = list.place(ROW);
            if (ly != Scroller.NONE) {
                progress(pose, font, x, ly, w, deck, box.views.size() > 1);
            }
        } else if (box.views.size() == 1) {
            int ly = list.place(ROW);
            if (ly != Scroller.NONE) {
                font.draw(pose, "Already the best layout found.", x, ly, GREY);
            }
        }
        if (box.hiddenTies > 0 && deck.full != null) {
            int ly = list.place(ROW);
            if (ly != Scroller.NONE) {
                font.draw(pose, box.hiddenTies + (box.hiddenTies == 1 ? " equal layout hidden" : " equal layouts hidden"), x, ly, GREY);
                if (inside(mouseX, mouseY, x, ly - 1, w, ROW)) {
                    this.tooltip = List.of(new TextComponent("Layouts with exactly the same score"),
                        new TextComponent("§7as one shown or as your deck, such as its mirror"),
                        new TextComponent("§7image. Only the one with the fewest moves is shown."));
                }
            }
        }
        // What Apply did, or the box's error, the whole of it on hover.
        String line = this.notice != null ? this.notice : box.error;
        if (line != null) {
            int ly = list.place(ROW);
            if (ly != Scroller.NONE) {
                int lineColour = this.notice != null ? (this.noticeGood ? GREEN : RED) : RED;
                font.draw(pose, font.plainSubstrByWidth(line, w), x, ly, lineColour);
                if (inside(mouseX, mouseY, x, ly - 1, w, ROW) && font.width(line) > w) {
                    this.tooltip = List.of(new TextComponent(line));
                }
            }
        }
        if (box.views.size() > 1 && box.selected == 0) {
            int ly = list.place(ROW);
            if (ly != Scroller.NONE) {
                font.draw(pose, font.plainSubstrByWidth("Click one to see it in the preview.", w), x, ly, DIM);
            }
        }
        this.drawActiveCores(pose, font, list, x, w, colour, mouseX, mouseY);
        list.end(pose, left + this.boxW() - 4);
        this.drawApply(pose, font, x, bottom - 24, w, deck, colour, mouseX, mouseY);
    }

    /**
     * Your Active deck's own cores, by Vault's rules (a free socket for a new
     * kind, or a better roll of a kind it has): its sockets; with two or more
     * free (or an upgrade to go with a new core), the three best plans of what
     * to socket, each with its gain over your deck as it is (the split on
     * hover; click to see it in the preview); then each core alone. Items of
     * the box's list.
     */
    private void drawActiveCores(PoseStack pose, Font font, Scroller list, int x, int w, int colour, int mouseX, int mouseY) {
        int[] sockets = this.owner.activeSockets();
        int ly = list.place(10);
        if (ly != Scroller.NONE) {
            this.small(pose, font, "Cores (Vault's rules): " + sockets[1] + " of " + sockets[2] + " sockets used, " + sockets[0] + " free",
                x, ly + 2, colour & 0xFFFFFF, w);
        }
        if (this.owner.showPlans()) {
            List<BestPanel.PlanView> plans = this.owner.activePlans();
            String status = this.owner.planStatus();
            if (plans.isEmpty() && status != null) {
                int sy = list.place(ROW);
                if (sy != Scroller.NONE) {
                    this.small(pose, font, status, x, sy + 2, GREY, w);
                }
            }
            BestPanel.HuntProgress progress = this.owner.planProgress();
            if (progress != null && plans.isEmpty()) {
                // Nothing to show yet: the bar first, so it is clear it is working.
                int by = list.place(ROW);
                if (by != Scroller.NONE) {
                    bar(pose, font, x, by, w, progress);
                }
                progress = null;
            }
            for (BestPanel.PlanView plan : plans) {
                int py = list.place(ROW);
                if (py == Scroller.NONE) {
                    continue;
                }
                StringBuilder names = new StringBuilder();
                for (ItemStack core : plan.cores()) {
                    names.append(names.length() == 0 ? "+ " : " + ").append(core.getHoverName().getString());
                }
                boolean hover = inside(mouseX, mouseY, x - 2, py - 1, w + 4, ROW);
                boolean picked = plan.index() == this.selectedPlan;
                if (picked || hover) {
                    GuiComponent.fill(pose, x - 2, py - 2, x + w + 2, py + ROW - 2, picked ? (colour & 0xFFFFFF) | 0x40000000 : 0x20FFFFFF);
                }
                String gain = (plan.rough() ? "~" : "") + (plan.gain() >= 0 ? "+" : "") + OptimizerOverlay.number(plan.gain());
                int gainW = font.width(gain);
                font.draw(pose, font.plainSubstrByWidth(names.toString(), w - gainW - 4), x, py, WHITE);
                font.draw(pose, gain, x + w - gainW, py, plan.gain() > 0 ? GREEN : plan.gain() < 0 ? RED : GREY);
                final int index = plan.index();
                this.regions.add(new Region(x - 2, py - 1, w + 4, ROW, () -> this.pickPlan(index)));
                if (hover) {
                    List<Component> lines = new ArrayList<>();
                    lines.add(new TextComponent("Socket " + names.substring(2)));
                    lines.add(new TextComponent("§7Your deck with them, in its best layout: §a" + gain + "§7 over your deck as it is."));
                    double cores = plan.gain() - plan.layoutAlone();
                    lines.add(new TextComponent("§7  Your best layout without new cores: §f+" + OptimizerOverlay.number(plan.layoutAlone())));
                    lines.add(new TextComponent("§7  What the cores add, and the layout they allow: §f" + (cores >= 0 ? "+" : "")
                        + OptimizerOverlay.number(cores)));
                    if (plan.rough()) {
                        lines.add(new TextComponent("§8Rough, from a quick search: it may change."));
                    }
                    lines.add(new TextComponent("§7" + (picked ? "Click to hide it from the preview." : "Click to see it in the preview.")
                        + " Socket them at an anvil, then come back to rearrange."));
                    this.tooltip = lines;
                }
            }
            if (progress != null) {
                // Plans found so far are rough: the bar under them shows the rest coming.
                int by = list.place(ROW);
                if (by != Scroller.NONE) {
                    bar(pose, font, x, by, w, progress);
                }
            }
            int ey = list.place(10);
            if (ey != Scroller.NONE) {
                this.small(pose, font, "Each alone", x, ey + 2, GREY, w);
            }
        }
        List<Integer> trials = this.owner.activeCoreTrials();
        if (trials.isEmpty()) {
            if (!this.owner.showPlans()) {
                int ny = list.place(ROW);
                if (ny != Scroller.NONE) {
                    this.small(pose, font, "None: it needs a free socket, or a better core.", x, ny + 2, GREY, w);
                }
            }
            return;
        }
        int s = 18;
        int pitch = 22;
        int y = list.place(s + 11);
        if (y == Scroller.NONE) {
            return;
        }
        for (int i = 0; i < trials.size() && (i + 1) * pitch <= w + 4; i++) {
            int index = trials.get(i);
            VaultAdapter.CoreTrial trial = this.owner.coreTrial(index);
            if (trial == null) {
                continue;
            }
            int sx = x + i * pitch;
            boolean hover = inside(mouseX, mouseY, sx, y, s, s);
            boolean picked = index == this.selectedPlan;
            GuiComponent.fill(pose, sx, y, sx + s, y + s, picked ? colour : hover ? 0xFF9A9AA8 : 0xFF55566A);
            GuiComponent.fill(pose, sx + 1, y + 1, sx + s - 1, y + s - 1, 0xFF2A2B33);
            this.owner.renderItem(trial.core(), sx + 1, y + 1, 1.0F);
            BestPanel.Gain gain = this.owner.trialGain(index);
            float gw = font.width(gain.text()) * 0.75F;
            this.small(pose, font, gain.text(), sx + s / 2.0F - gw / 2.0F, y + s + 2, gain.colour(), pitch + 8);
            this.regions.add(new Region(sx, y, s, s, () -> this.pickPlan(index)));
            if (hover) {
                List<Component> lines = new ArrayList<>(this.owner.itemTooltip(trial.core()));
                lines.add(new TextComponent("§8" + (trial.fromChest() ? "In the chest by the binder." : "In your inventory.")));
                lines.add(new TextComponent(gain.known() ? "§7Your deck with it socketed, best layout: " + gain.text() : "§7Searching..."));
                if (trial.trial().coreRollsSlots()) {
                    lines.add(new TextComponent("§6Picks its slots at random when socketed: yours may differ."));
                }
                lines.add(new TextComponent("§7" + (picked ? "Click to hide it from the preview." : "Click to see it in the preview.")
                    + " Socket it at an anvil, then come back."));
                this.tooltip = lines;
            }
        }
    }

    /** Apply: a better layout of the Active deck, once its full search is done. */
    private void drawApply(PoseStack pose, Font font, int x, int y, int w, SearchQueue.Deck deck, int colour, int mouseX, int mouseY) {
        Box box = this.active;
        int h = 18;
        int number = box.target();
        View target = number > 0 ? box.views.get(number) : null;
        String why = null;
        if (target == null) {
            why = "Nothing better to apply.";
        } else if (deck.full == null) {
            why = "Wait for the search to finish.";
        } else if (!box.problem.canApply()) {
            why = "Apply only rearranges a deck you have: in the binder's slot, your Curio or your inventory.";
        } else if (box.problem.borrowedNeeded(target.layout()) > 0) {
            why = "This layout uses cards from your other decks: move them into the binder first.";
        } else if (!this.serverHasMod()) {
            why = ClientHooks.serverProblem();
        } else if (this.applying) {
            why = "Moving the cards...";
        }
        if (why != null) {
            this.greyApply(pose, font, x, y, w, why, mouseX, mouseY);
            return;
        }
        boolean hover = inside(mouseX, mouseY, x, y, w, h);
        double gain = box.scoring.score(target.totals()) - box.nowScore();
        boolean refining = this.activeRefining();
        String label = this.applyArmed ? (refining ? "Confirm: still refining" : "Confirm: move " + target.changes() + " slots")
            : "Apply #" + number + (gain >= 0 ? " §a+" : " §c") + OptimizerOverlay.number(gain) + " §7(" + target.changes()
            + (target.changes() == 1 ? " move)" : " moves)");
        GuiComponent.fill(pose, x, y, x + w, y + h, this.applyArmed ? 0xFFFFC040 : colour);
        GuiComponent.fill(pose, x + 1, y + 1, x + w - 1, y + h - 1, hover ? 0xFF4A4E60 : 0xFF3B3E4E);
        String fitted = font.width(label) > w - 4 ? font.plainSubstrByWidth(label, w - 4) : label;
        font.draw(pose, fitted, x + (w - font.width(fitted)) / 2.0F, y + 5, WHITE);
        this.regions.add(new Region(x, y, w, h, () -> this.apply(target)));
        if (hover) {
            // Left of the button, so its label (and the Confirm text) stays readable.
            this.tooltipRight = x - 3;
            List<Component> lines = new ArrayList<>(List.of(new TextComponent("Have the server move the cards into layout #" + number),
                new TextComponent("§7Cards come from the deck, the binder and your inventory."),
                new TextComponent("§7Cards leaving the deck go into the binder."),
                new TextComponent("§7Everything moves or nothing does. Click twice to confirm.")));
            if (refining) {
                lines.add(new TextComponent("§eStill refining: a better layout may turn up in a moment."));
                lines.add(new TextComponent("§eApply now, or wait for \"refining\" to go."));
            }
            this.tooltip = lines;
        }
    }

    /** A greyed Apply, the reason on hover (left of the button). */
    private void greyApply(PoseStack pose, Font font, int x, int y, int w, String why, int mouseX, int mouseY) {
        int h = 18;
        GuiComponent.fill(pose, x, y, x + w, y + h, 0xFF3A3B46);
        GuiComponent.fill(pose, x + 1, y + 1, x + w - 1, y + h - 1, 0xFF2B2B33);
        font.draw(pose, "Apply", x + (w - font.width("Apply")) / 2.0F, y + 5, 0x707070);
        if (inside(mouseX, mouseY, x, y, w, h)) {
            this.tooltipRight = x - 3;
            this.tooltip = wrap(font, why, 200);
        }
    }

    /** Words split into lines no wider than maxW, for a tooltip that has to fit beside a box. */
    private static List<Component> wrap(Font font, String text, int maxW) {
        List<Component> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : text.split(" ")) {
            String next = line.length() == 0 ? word : line + " " + word;
            if (line.length() > 0 && font.width(next) > maxW) {
                lines.add(new TextComponent(line.toString()));
                line = new StringBuilder(word);
            } else {
                line = new StringBuilder(next);
            }
        }
        if (line.length() > 0) {
            lines.add(new TextComponent(line.toString()));
        }
        return lines;
    }

    /** The stats, above the binder: weights and caps, a value column for the Active deck and one for the preview. */
    private void drawStats(PoseStack pose, Font font, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        int x = this.statsX(screen);
        int w = this.statsW(screen);
        int y = 5;
        int bottom = this.bottom(screen);
        font.draw(pose, "Stats", x, y + 3, WHITE);
        boolean all = Boolean.TRUE.equals(showAll);
        this.button(pose, font, x + 32, y, 24, "All", all, mouseX, mouseY, () -> {
            showAll = true;
            this.scroll = 0;
        });
        this.button(pose, font, x + 58, y, 38, "Active", !all, mouseX, mouseY, () -> {
            showAll = false;
            this.scroll = 0;
        });
        boolean changed = this.owner.settingsChanged();
        this.button(pose, font, x + w - 44, y, 44, "Re-run", changed, mouseX, mouseY, this.owner::rerun);
        if (inside(mouseX, mouseY, x + 32, y, 64, 14)) {
            this.tooltip = List.of(new TextComponent("All: every stat a card can give."),
                new TextComponent("§7Active: every stat you have weighted, even if neither"),
                new TextComponent("§7deck has it yet, and any other stat either deck has."),
                new TextComponent("§7A stat weighted 0 is left out and ignored."));
        } else if (inside(mouseX, mouseY, x + w - 44, y, 44, 14)) {
            this.tooltip = changed
                ? List.of(new TextComponent("Search again with the changed weights and caps"))
                : List.of(new TextComponent("Search again"), new TextComponent("§7Lights up once a weight or cap has changed."));
        }
        y += 18;
        font.draw(pose, font.plainSubstrByWidth(this.editKey != null ? "Enter saves, Esc cancels." : "Click a weight or cap to type it.", w), x, y, GREY);
        y += 12;

        // The list follows the Active deck's stats, else the preview's (no Active deck).
        // With neither, any read deck type's stats: the weights can be set before a deck is picked.
        Box main = this.active.ready() ? this.active : this.preview.ready() ? this.preview : null;
        VaultAdapter.DeckProblem problem = main != null ? main.problem : this.owner.anyProblem();
        if (problem == null) {
            font.draw(pose, font.plainSubstrByWidth("Reading the decks...", w), x, y, GREY);
            return;
        }
        if (problem != this.orderFor) {
            this.orderFor = problem;
            List<String> keys = problem.attributeKeys();
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < keys.size(); i++) {
                if (problem.isNumeric(i)) {
                    order.add(i);
                }
            }
            order.sort(Comparator.comparing(i -> OptimizerOverlay.pretty(keys.get(i))));
            this.numericOrder = order;
        }
        int nameW = 66;
        int minusX = x + nameW + 2;
        int weightX = minusX + 8;
        int plusX = weightX + 26;
        int capX = plusX + 9;
        int activeX = capX + 24;
        int previewX = activeX + 46;
        boolean hasActive = this.active.ready();
        View current = hasActive ? this.active.views.get(0) : null;
        int activeTarget = hasActive ? this.active.target() : 0;
        View shown = hasActive ? this.active.views.get(activeTarget) : null;
        boolean hasPreview = this.preview.ready() && this.preview.target() > 0;
        int previewTarget = hasPreview ? this.preview.target() : 0;
        View gold = hasPreview ? this.preview.views.get(previewTarget) : null;
        List<String> goldKeys = hasPreview ? this.preview.problem.attributeKeys() : List.of();

        font.draw(pose, "Stat", x, y, WHITE);
        font.draw(pose, "Weight", weightX - 4, y, WHITE);
        font.draw(pose, "Cap", capX + 2, y, WHITE);
        this.small(pose, font, !hasActive ? "-" : shown == current ? "Now" : "Now→#" + activeTarget, activeX, y + 1, this.owner.activeColour() & 0xFFFFFF, 44);
        this.small(pose, font, hasPreview ? "#" + previewTarget : "-", previewX, y + 1, GOLD, x + w - previewX);
        if (inside(mouseX, mouseY, activeX, y - 1, x + w - activeX, ROW)) {
            this.tooltip = List.of(new TextComponent("The values"),
                new TextComponent("§7Left: your Active deck now, and the layout Apply would use."),
                new TextComponent("§7Right (gold): the layout picked in Preview layouts."));
        }
        y += ROW + 1;

        List<String> keys = problem.attributeKeys();
        // Active: every stat you have weighted yourself (not 0), whether a deck has it or not, so you
        // can always re-weight it; and any other stat either deck (or a shown layout) has, at the default weight.
        List<Integer> rows = new ArrayList<>();
        for (int attribute : this.numericOrder) {
            String key = keys.get(attribute);
            double weight = this.owner.weights().get(key);
            boolean has = main == this.active && (current.totals()[attribute] != 0.0 || shown.totals()[attribute] != 0.0);
            if (!has && gold != null) {
                int at = goldKeys.indexOf(key);
                has = at >= 0 && gold.totals()[at] != 0.0;
            }
            boolean active = weight != 0.0 && (this.owner.weights().isSet(key) || has);
            if (all || active) {
                rows.add(attribute);
            }
        }
        int visible = Math.max(1, (bottom - 2 - y) / ROW);
        this.scroll = Math.max(0, Math.min(this.scroll, Math.max(0, rows.size() - visible)));
        if (rows.isEmpty()) {
            font.draw(pose, font.plainSubstrByWidth("None of your weighted stats: press All.", w), x, y, GREY);
        }
        for (int row = 0; row < visible && row + this.scroll < rows.size(); row++) {
            int attribute = rows.get(row + this.scroll);
            String key = keys.get(attribute);
            int ry = y + row * ROW;
            boolean hover = inside(mouseX, mouseY, x, ry - 1, w, ROW);
            if (hover) {
                GuiComponent.fill(pose, x - 2, ry - 1, x + w, ry + ROW - 1, 0x25FFFFFF);
            }
            double weight = this.owner.weights().get(key);
            font.draw(pose, font.plainSubstrByWidth(OptimizerOverlay.pretty(key), nameW), x, ry, weight == 0.0 ? GREY : WHITE);
            this.smallButton(pose, font, minusX, ry - 1, "-", mouseX, mouseY, () -> this.nudge(key, -1));
            this.editableCell(pose, font, weightX, ry, 25, key.equals(this.editKey) && !this.editCap,
                OptimizerOverlay.number(weight), weight == 0.0 ? GREY : WHITE, () -> this.startEdit(key, false));
            this.smallButton(pose, font, plusX, ry - 1, "+", mouseX, mouseY, () -> this.nudge(key, 1));
            Double typedCap = this.owner.weights().cap(key);
            AutoCap autoCap = this.owner.autoCaps().get(key);
            Double cap = typedCap != null ? typedCap : autoCap != null ? Double.valueOf(autoCap.left()) : null;
            this.editableCell(pose, font, capX, ry, 22, key.equals(this.editKey) && this.editCap,
                cap == null ? "-" : OptimizerOverlay.number(cap), typedCap != null ? WHITE : GREY, () -> this.startEdit(key, true));
            boolean overActive = false;
            double before = 0.0;
            double after = 0.0;
            if (main == this.active) {
                before = current.totals()[attribute];
                after = shown.totals()[attribute];
                overActive = this.active.scoring.overCap(attribute, after);
                String values = shown == current ? OptimizerOverlay.number(before)
                    : OptimizerOverlay.number(before) + "→" + OptimizerOverlay.number(after);
                int valueColour = overActive ? ORANGE : after > before ? GREEN : after < before ? RED : GREY;
                this.small(pose, font, values + (overActive ? "*" : ""), activeX, ry + 1, valueColour, 44);
            }
            Double goldValue = null;
            boolean overGold = false;
            if (gold != null) {
                int at = goldKeys.indexOf(key);
                goldValue = at >= 0 ? gold.totals()[at] : 0.0;
                overGold = at >= 0 && this.preview.scoring.overCap(at, goldValue);
                this.small(pose, font, OptimizerOverlay.number(goldValue) + (overGold ? "*" : ""), previewX, ry + 1,
                    overGold ? ORANGE : GOLD, x + w - previewX);
            }
            if (hover && !inside(mouseX, mouseY, minusX, ry - 1, activeX - minusX, ROW)) {
                List<Component> lines = new ArrayList<>();
                lines.add(new TextComponent(OptimizerOverlay.pretty(key)));
                if (main == this.active) {
                    lines.add(new TextComponent("§7Now: §f" + current.display().getOrDefault(key, OptimizerOverlay.number(before))));
                    if (shown != current) {
                        lines.add(new TextComponent("§7Layout #" + activeTarget + ": §f" + shown.display().getOrDefault(key, OptimizerOverlay.number(after))));
                    }
                }
                if (goldValue != null) {
                    lines.add(new TextComponent("§6Preview #" + previewTarget + ": §f" + gold.display().getOrDefault(key, OptimizerOverlay.number(goldValue))));
                }
                if (cap != null) {
                    lines.add(new TextComponent("§7Cap: §f" + OptimizerOverlay.number(cap) + (typedCap != null ? " §7(typed by you)" : " §7(automatic)")
                        + (overActive || overGold ? " §6(over it; only " + OptimizerOverlay.number(cap) + " counts)" : "")));
                    if (typedCap == null && autoCap != null) {
                        lines.add(new TextComponent("§7  The game's limit " + OptimizerOverlay.number(autoCap.limit()) + ", minus "
                            + OptimizerOverlay.number(autoCap.fromGear()) + " from your gear and curios."));
                    }
                }
                lines.add(new TextComponent("§8Score = weight x " + (cap == null ? "total" : "min(total, cap)") + " / "
                    + OptimizerOverlay.number(problem.norms()[attribute]) + " (the best single card)"));
                this.tooltip = lines;
            }
        }
        if (rows.size() > visible) {
            // A scroll bar down the right edge: there is more below (or above).
            int barTop = y - 1;
            int barH = visible * ROW;
            int thumbH = Math.max(6, barH * visible / rows.size());
            int thumbY = barTop + (barH - thumbH) * this.scroll / Math.max(1, rows.size() - visible);
            GuiComponent.fill(pose, x + w - 2, barTop, x + w, barTop + barH, 0xFF2B2B33);
            GuiComponent.fill(pose, x + w - 2, thumbY, x + w, thumbY + thumbH, 0xFF9A9AA8);
        }
    }

    // ---- Small drawing helpers ----

    private void button(PoseStack pose, Font font, int x, int y, int w, String label, boolean on, int mouseX, int mouseY, Runnable action) {
        boolean hover = inside(mouseX, mouseY, x, y, w, 14);
        GuiComponent.fill(pose, x, y, x + w, y + 14, on ? 0xFF9A9AA8 : 0xFF3A3B46);
        GuiComponent.fill(pose, x + 1, y + 1, x + w - 1, y + 13, hover ? 0xFF4A4E60 : on ? 0xFF3B3E4E : 0xFF24252E);
        font.draw(pose, label, x + (w - font.width(label)) / 2.0F, y + 3, on ? WHITE : DIM);
        this.regions.add(new Region(x, y, w, 14, action));
    }

    private void smallButton(PoseStack pose, Font font, int x, int y, String label, int mouseX, int mouseY, Runnable action) {
        boolean hover = inside(mouseX, mouseY, x, y, 7, 10);
        GuiComponent.fill(pose, x, y, x + 7, y + 10, hover ? 0xFF4A4E60 : 0xFF2B2B33);
        font.draw(pose, label, x + (7 - font.width(label)) / 2.0F + 0.5F, y + 1, WHITE);
        this.regions.add(new Region(x, y, 7, 10, action));
    }

    /** A number that turns into a text box when clicked. */
    private void editableCell(PoseStack pose, Font font, int x, int y, int w, boolean editing, String text, int colour, Runnable onClick) {
        if (editing) {
            GuiComponent.fill(pose, x, y - 2, x + w, y + 9, 0xFF000000);
            GuiComponent.fill(pose, x, y - 2, x + w, y - 1, this.owner.activeColour());
            GuiComponent.fill(pose, x, y + 8, x + w, y + 9, this.owner.activeColour());
            String shown = this.editText + ((System.currentTimeMillis() / 500) % 2 == 0 ? "_" : "");
            font.draw(pose, font.plainSubstrByWidth(shown, w - 2), x + 2, y, WHITE);
        } else {
            String fitted = font.width(text) > w ? font.plainSubstrByWidth(text, w) : text;
            font.draw(pose, fitted, x + (w - font.width(fitted)) / 2.0F, y, colour);
            this.regions.add(new Region(x, y - 1, w, ROW, onClick));
        }
    }

    /** Text at three-quarter size, cut to fit maxW (in full-size pixels). */
    private void small(PoseStack pose, Font font, String text, float x, float y, int colour, int maxW) {
        String fitted = font.plainSubstrByWidth(text, (int) (maxW / 0.75F));
        pose.pushPose();
        pose.translate(x, y, 0.0);
        pose.scale(0.75F, 0.75F, 1.0F);
        font.draw(pose, fitted, 0, 0, colour);
        pose.popPose();
    }

    private static boolean inside(double mouseX, double mouseY, int x, int y, int w, int h) {
        return mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
    }
}
