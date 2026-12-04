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
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.ItemStack;
import vhdeckopt.Network;
import vhdeckopt.Weights;
import vhdeckopt.search.Annealer;
import vhdeckopt.search.AutoCap;
import vhdeckopt.search.Scoring;
import vhdeckopt.search.Shortlist;
import vhdeckopt.vault.VaultAdapter;

/**
 * The strip above the binder, about your Active deck (the one in the binder's
 * slot, else your equipped deck): its stats, its best layouts and Apply, and a
 * status column. Blue marks everything about the Active deck: the layout list,
 * the "Now -> #n" column and a layout of it shown in the preview.
 *
 * Stats: the weights and caps every search uses, saved for both panels. "All"
 * lists every stat a card can give; "Active" only the weighted ones your deck
 * or the selected layout has (the default once any weight has been set). Stats that are not numbers, like an
 * ability's level, are left out here and in scoring. A changed weight or cap
 * lights Re-run; nothing searches again until you press it.
 *
 * Best layouts: your deck as it is, then up to three better layouts. Clicking
 * one shows it in the preview beside Vault's deck area, in blue, with every
 * slot that changes outlined; Vault's own deck area is left alone and always
 * shows the deck as it is. Apply moves the cards for the picked layout (#1 if
 * none is picked), after a second click to confirm, and only for the deck in
 * the binder's slot: never while a deck type is previewed.
 *
 * The square at the box's top right switches it between the Active deck and
 * the gold preview deck (a deck type or core picked in Best). Gold lists the
 * preview deck's best three layouts against your Active deck as it is (the
 * Now row and column); picking one shows it in the preview. Apply stays
 * greyed in gold. Picking a gold square switches to gold, hiding it switches
 * back.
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
    private static final int MAX_LAYOUTS = 3;
    private static final int KEY_ESCAPE = 256;
    private static final int KEY_ENTER = 257;
    private static final int KEY_KEYPAD_ENTER = 335;
    private static final int KEY_BACKSPACE = 259;

    /** Whether the stats list shows every stat (true) or only weighted ones; decided the first time, then kept. */
    private static Boolean showAll;

    private record Region(int x, int y, int w, int h, Runnable action) {
        boolean contains(double mouseX, double mouseY) {
            return mouseX >= this.x && mouseX < this.x + this.w && mouseY >= this.y && mouseY < this.y + this.h;
        }
    }

    /** A layout of the Active deck: its cards per slot, its totals, the game's wording, and how many slots change. */
    private record View(int[] layout, double[] totals, Map<String, String> display, int changes) {
    }

    /** In gold mode: the preview deck's picked layout (#1 unless another row is picked), for the preview. */
    record GoldPick(int deck, int[] layout, List<Component> text, int number, double gain, boolean rough) {
    }

    /** What the preview shows for a picked layout of your deck. */
    record LayoutPreview(VaultAdapter.DeckProblem problem, int[] layout, int[] current, List<Component> text, ItemStack icon,
                         int number, double gain, int moves) {
    }

    private final Minecraft mc = Minecraft.getInstance();
    private final BestPanel owner;
    private final List<Region> regions = new ArrayList<>();
    private final List<View> views = new ArrayList<>();

    private SearchQueue shownQueue;
    private int shownVersion = -1;
    private VaultAdapter.DeckProblem problem;
    private VaultAdapter.Evaluator evaluator;
    private Scoring scoring;
    private List<Integer> numericOrder = List.of();
    /** The layout shown in the preview (1 to 3), or 0 for none. */
    private int selected;
    private int textFor = -1;
    private int textVersion = -1;
    private List<Component> selectedText = List.of();
    private int hiddenTies;
    private int scroll;
    private String error;

    private String editKey;
    private boolean editCap;
    private String editText = "";

    private boolean applyArmed;
    private boolean applying;
    private String notice;
    private boolean noticeGood;

    private List<Component> tooltip;
    /** Where the tooltip's right edge goes (left of the button it is about), or null to follow the mouse. */
    private Integer tooltipRight;

    /** Whether the Best layouts box is on the gold preview deck rather than the Active deck. */
    private boolean gold;
    /** Best's preview key last seen: a new pick switches to gold, none switches back. */
    private String seenKey = "";
    /** The deck the box shows (Active or gold), and whether it was shown in gold. */
    private int shownSubject = -1;
    private boolean shownGold;
    /** In gold mode: your Active deck as it is, in its own stats, and the scoring for it. */
    private double[] nowTotals;
    private Scoring nowScoring;

    ActiveStrip(BestPanel owner) {
        this.owner = owner;
    }

    /** A new search started: forget the old deck's layouts. */
    void reset() {
        this.shownQueue = null;
        this.shownVersion = -1;
        this.problem = null;
        this.views.clear();
        this.selected = 0;
        this.textFor = -1;
        this.applyArmed = false;
        this.editKey = null;
    }

    // ---- Keeping up with the search ----

    /** Picks up the Active deck once it is read, and its layouts whenever the search has new ones. */
    private void collect() {
        SearchQueue queue = this.owner.queue();
        int active = this.owner.activeIndex();
        if (queue != this.shownQueue) {
            this.reset();
            this.shownQueue = queue;
        }
        String key = this.owner.selectedKey();
        if (!key.equals(this.seenKey)) {
            this.seenKey = key;
            this.gold = !key.isEmpty();
        }
        int goldIndex = this.owner.selectedIndex();
        if (this.gold && goldIndex < 0 && queue != null) {
            this.gold = false;
        }
        int subject = this.gold ? goldIndex : active;
        if (queue == null || subject < 0) {
            return;
        }
        if (queue.focusIndex() != subject) {
            // Whatever the Best layouts box shows is searched first.
            queue.focus(subject, this.owner.weights());
        }
        SearchQueue.Deck deck = queue.deck(subject);
        if (!deck.captured()) {
            return;
        }
        SearchQueue.Deck mine = active >= 0 ? queue.deck(active) : null;
        if (this.gold && mine != null && !mine.captured()) {
            return;
        }
        if (this.problem != deck.problem || subject != this.shownSubject || this.gold != this.shownGold) {
            this.shownSubject = subject;
            this.shownGold = this.gold;
            this.selected = 0;
            this.textFor = -1;
            this.applyArmed = false;
            this.problem = deck.problem;
            this.evaluator = deck.viewEvaluator;
            if (this.gold && mine != null) {
                this.nowTotals = mine.viewEvaluator.totals(mine.problem.current());
                this.nowScoring = this.scoringFor(mine.problem);
            } else {
                this.nowTotals = null;
                this.nowScoring = null;
            }
            this.rebuildScoring();
            List<String> keys = this.problem.attributeKeys();
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < keys.size(); i++) {
                if (this.problem.isNumeric(i)) {
                    order.add(i);
                }
            }
            order.sort(Comparator.comparing(i -> OptimizerOverlay.pretty(keys.get(i))));
            this.numericOrder = order;
            if (showAll == null) {
                // First time: every stat, until some weight has been set.
                showAll = !this.owner.weights().anySet();
            }
            this.shownVersion = -1;
        }
        if (deck.version == this.shownVersion) {
            return;
        }
        this.shownVersion = deck.version;
        this.views.clear();
        this.hiddenTies = 0;
        this.error = null;
        this.applyArmed = false;
        int[] now = this.problem.current();
        try {
            this.views.add(this.gold ? this.yoursNow(mine) : this.view(now));
            List<Annealer.Result> results = deck.best();
            if (results != null) {
                // Gold: the preview deck's best three, better than yours or not.
                double currentScore = this.gold || !deck.currentMeetsTargets ? Double.NEGATIVE_INFINITY : this.nowScore();
                List<Shortlist.Entry<int[]>> entries = new ArrayList<>();
                for (Annealer.Result result : results) {
                    int[] layout = result.layout();
                    entries.add(new Shortlist.Entry<>(layout, this.scoring.score(this.evaluator.totals(layout)), changes(layout, now)));
                }
                Shortlist.Outcome<int[]> outcome = Shortlist.of(currentScore, entries, MAX_LAYOUTS);
                this.hiddenTies = outcome.hiddenTies();
                for (int[] layout : outcome.better()) {
                    this.views.add(this.view(layout));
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

    /**
     * Gold mode's Now row: your Active deck as it is, its stats moved over to
     * the preview deck's list by name (a stat it lacks shows as 0).
     */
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
    private double nowScore() {
        if (this.gold) {
            return this.nowScoring == null || this.nowTotals == null ? 0.0 : this.nowScoring.score(this.nowTotals);
        }
        return this.views.isEmpty() ? 0.0 : this.scoring.score(this.views.get(0).totals());
    }

    /** In gold mode: the picked layout of the preview deck, or null (not gold, or nothing found yet). */
    GoldPick goldPick() {
        if (!this.gold || this.problem == null || this.selected <= 0 || this.selected >= this.views.size()) {
            return null;
        }
        View view = this.views.get(this.selected);
        this.refreshText(view);
        SearchQueue queue = this.owner.queue();
        boolean rough = queue == null || queue.deck(this.shownSubject).full == null;
        return new GoldPick(this.shownSubject, view.layout(), this.selectedText, this.selected,
            this.scoring.score(view.totals()) - this.nowScore(), rough);
    }

    private void refreshText(View view) {
        if (this.textFor != this.selected || this.textVersion != this.shownVersion) {
            this.textFor = this.selected;
            this.textVersion = this.shownVersion;
            try {
                this.selectedText = this.evaluator.deckText(view.layout());
            } catch (RuntimeException e) {
                this.selectedText = List.of(new TextComponent("Could not build the deck's text: " + e));
            }
        }
    }

    /** Flips the box between the Active deck and the gold preview deck (only with a gold deck picked). */
    private void toggleGold() {
        if (this.owner.selectedIndex() < 0) {
            return;
        }
        this.gold = !this.gold;
    }

    /** The layout Apply and the Now column go by: the picked one, else #1, else your deck as it is (0). */
    private int target() {
        return this.selected > 0 && this.selected < this.views.size() ? this.selected : this.views.size() > 1 ? 1 : 0;
    }

    /** The picked layout for the preview, or null when none is picked. */
    LayoutPreview preview() {
        if (this.gold || this.selected <= 0 || this.selected >= this.views.size() || this.problem == null) {
            return null;
        }
        View view = this.views.get(this.selected);
        this.refreshText(view);
        double gain = this.scoring.score(view.totals()) - this.nowScore();
        ItemStack icon = this.owner.queue() == null || this.owner.activeIndex() < 0 ? ItemStack.EMPTY
            : this.owner.queue().deck(this.owner.activeIndex()).choice.icon();
        return new LayoutPreview(this.problem, view.layout(), this.problem.current(), this.selectedText, icon, this.selected, gain, view.changes());
    }

    /** Hides a layout preview: a deck type is being previewed instead. */
    void clearPreview() {
        this.selected = 0;
    }

    private void pick(int index) {
        if (this.gold) {
            // Gold: the preview always shows one of the preview deck's layouts; your deck's row picks nothing.
            if (index > 0) {
                this.selected = index;
            }
            return;
        }
        if (index == 0 || index == this.selected) {
            this.selected = 0;
        } else {
            this.selected = index;
            this.owner.clearTypePreview();
        }
    }

    private View view(int[] layout) {
        return new View(layout.clone(), this.evaluator.totals(layout), this.evaluator.display(layout), changes(layout, this.problem.current()));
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

    /** The scoring the list is shown with: the current weights and caps, numbers only. */
    private void rebuildScoring() {
        if (this.problem == null) {
            return;
        }
        this.scoring = this.scoringFor(this.problem);
        SearchQueue queue = this.owner.queue();
        int active = this.owner.activeIndex();
        if (this.gold && queue != null && active >= 0 && queue.deck(active).captured()) {
            this.nowScoring = this.scoringFor(queue.deck(active).problem);
        }
    }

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
        int x = this.statsX(screen);
        if (mouseX >= x && mouseX < x + this.statsW() && mouseY >= 0 && mouseY < this.bottom(screen)) {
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
        this.rebuildScoring();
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
        Network.CHANNEL.sendToServer(new Network.Apply(this.owner.menu().containerId, this.problem.where(),
            this.problem.wanted(this.problem.current()), this.problem.wanted(view.layout())));
    }

    void applyResult(boolean applied, String text) {
        this.applying = false;
        this.notice = text;
        this.noticeGood = applied;
    }

    private boolean serverHasMod() {
        return this.mc.getConnection() != null && Network.CHANNEL.isRemotePresent(this.mc.getConnection().getConnection());
    }

    // ---- Where the panes go ----

    private int statsX(AbstractContainerScreen<?> screen) {
        return BinderLayout.previewLeft(screen) + 4;
    }

    private int statsW() {
        return 198;
    }

    private int layoutsX(AbstractContainerScreen<?> screen) {
        return this.statsX(screen) + this.statsW() + 8;
    }

    private int layoutsW() {
        return 182;
    }

    private int statusX(AbstractContainerScreen<?> screen) {
        return this.layoutsX(screen) + this.layoutsW() + 8;
    }

    /** The bottom of the strip, just above Vault's page tabs. */
    private int bottom(AbstractContainerScreen<?> screen) {
        return screen.getGuiTop() + BinderLayout.VAULT_TOP - BinderLayout.GAP;
    }

    // ---- Drawing ----

    /** The strip's three panes. Called just after Vault's background, like the Best column. */
    void render(PoseStack pose, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        this.collect();
        this.regions.clear();
        this.tooltip = null;
        this.tooltipRight = null;
        Font font = this.mc.font;
        this.drawStats(pose, font, screen, mouseX, mouseY);
        this.drawLayouts(pose, font, screen, mouseX, mouseY);
        this.drawStatus(pose, font, screen);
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

    private void drawStats(PoseStack pose, Font font, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        int x = this.statsX(screen);
        int w = this.statsW();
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
                new TextComponent("§7Active: every stat you have weighted, even if the deck"),
                new TextComponent("§7doesn't have it yet, and any other stat it has."),
                new TextComponent("§7A stat weighted 0 is left out and ignored."));
        } else if (inside(mouseX, mouseY, x + w - 44, y, 44, 14)) {
            this.tooltip = changed
                ? List.of(new TextComponent("Search again with the changed weights and caps"))
                : List.of(new TextComponent("Search again"), new TextComponent("§7Lights up once a weight or cap has changed."));
        }
        y += 18;
        font.draw(pose, this.editKey != null ? "Enter saves, Esc cancels." : "Click a weight or cap to type it.", x, y, GREY);
        y += 12;

        if (this.problem == null) {
            font.draw(pose, font.plainSubstrByWidth(this.owner.activeIndex() < 0 && !this.gold ? "No deck to show stats for." : "Reading your deck...", w), x, y, GREY);
            return;
        }
        int nameW = 70;
        int minusX = x + nameW + 2;
        int weightX = minusX + 8;
        int plusX = weightX + 26;
        int capX = plusX + 9;
        int valueX = capX + 28;
        View current = this.views.isEmpty() ? null : this.views.get(0);
        int target = this.target();
        View shown = this.views.isEmpty() ? null : this.views.get(target);
        font.draw(pose, "Stat", x, y, WHITE);
        font.draw(pose, "Weight", weightX - 4, y, WHITE);
        font.draw(pose, "Cap", capX + 4, y, WHITE);
        String head = shown == null || shown == current ? "Now" : "Now → #" + target;
        font.draw(pose, head, valueX, y, this.boxColour() & 0xFFFFFF);
        y += ROW + 1;

        List<String> keys = this.problem.attributeKeys();
        // Active: every stat you have weighted yourself (not 0), whether the deck has it or not, so you
        // can always re-weight it; and any other stat your deck or the shown layout has, at the default weight.
        List<Integer> rows = new ArrayList<>();
        for (int attribute : this.numericOrder) {
            String key = keys.get(attribute);
            double weight = this.owner.weights().get(key);
            boolean has = current != null && (current.totals()[attribute] != 0.0 || shown.totals()[attribute] != 0.0);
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
            this.editableCell(pose, font, capX, ry, 26, key.equals(this.editKey) && this.editCap,
                cap == null ? "-" : OptimizerOverlay.number(cap), typedCap != null ? WHITE : GREY, () -> this.startEdit(key, true));
            if (current != null) {
                double before = current.totals()[attribute];
                double after = shown.totals()[attribute];
                boolean over = this.scoring.overCap(attribute, after);
                String values = shown == current ? OptimizerOverlay.number(before)
                    : OptimizerOverlay.number(before) + "→" + OptimizerOverlay.number(after);
                int colour = over ? ORANGE : after > before ? GREEN : after < before ? RED : GREY;
                this.small(pose, font, values + (over ? "*" : ""), valueX, ry + 1, colour, x + w - 4 - valueX);
                if (hover && !inside(mouseX, mouseY, minusX, ry - 1, valueX - minusX, ROW)) {
                    List<Component> lines = new ArrayList<>();
                    lines.add(new TextComponent(OptimizerOverlay.pretty(key)));
                    lines.add(new TextComponent("§7Now: §f" + current.display().getOrDefault(key, OptimizerOverlay.number(before))));
                    if (shown != current) {
                        lines.add(new TextComponent("§7" + (this.gold ? "Preview #" : "Layout #") + target + ": §f" + shown.display().getOrDefault(key, OptimizerOverlay.number(after))));
                    }
                    if (cap != null) {
                        lines.add(new TextComponent("§7Cap: §f" + OptimizerOverlay.number(cap) + (typedCap != null ? " §7(typed by you)" : " §7(automatic)")
                            + (over ? " §6(over it; only " + OptimizerOverlay.number(cap) + " counts)" : "")));
                        if (typedCap == null && autoCap != null) {
                            lines.add(new TextComponent("§7  The game's limit " + OptimizerOverlay.number(autoCap.limit()) + ", minus "
                                + OptimizerOverlay.number(autoCap.fromGear()) + " from your gear and curios."));
                        }
                    }
                    lines.add(new TextComponent("§8Score = weight x " + (cap == null ? "total" : "min(total, cap)") + " / "
                        + OptimizerOverlay.number(this.problem.norms()[attribute]) + " (the best single card)"));
                    this.tooltip = lines;
                }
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

    private void drawLayouts(PoseStack pose, Font font, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        int x = this.layoutsX(screen);
        int w = this.layoutsW();
        int top = 2;
        int bottom = this.bottom(screen);
        // Framed in the colour of the deck it lists: the Active deck's, or gold for the preview deck.
        int colour = this.boxColour();
        GuiComponent.fill(pose, x - 4, top, x + w + 4, top + 1, colour);
        GuiComponent.fill(pose, x - 4, bottom - 1, x + w + 4, bottom, colour);
        GuiComponent.fill(pose, x - 4, top, x - 3, bottom, colour);
        GuiComponent.fill(pose, x + w + 3, top, x + w + 4, bottom, colour);
        int y = top + 5;
        font.draw(pose, "Best layouts", x, y, colour & 0xFFFFFF);
        this.drawModeSquare(pose, x + w - 9, top + 4, mouseX, mouseY);
        y += 11;
        SearchQueue queue = this.owner.queue();
        int subject = this.gold ? this.owner.selectedIndex() : this.owner.activeIndex();
        if (queue == null || subject < 0) {
            font.draw(pose, font.plainSubstrByWidth(queue == null ? "Reading the decks..." : "No deck in the slot, none equipped.", w), x, y, GREY);
            return;
        }
        SearchQueue.Deck deck = queue.deck(subject);
        String forWhat = this.gold ? "for " + this.owner.selectedName() + " (preview)" : "for " + this.owner.activeDescription();
        font.draw(pose, font.plainSubstrByWidth(forWhat, w - 12), x, y, GREY);
        y += 14;
        if (this.problem == null || this.views.isEmpty() || this.shownSubject != subject || this.shownGold != this.gold) {
            font.draw(pose, font.plainSubstrByWidth(deck.captureError != null ? deck.captureError : "Reading the deck...", w), x, y, GREY);
            return;
        }
        double currentScore = this.nowScore();
        for (int i = 0; i < this.views.size(); i++) {
            View view = this.views.get(i);
            boolean hover = inside(mouseX, mouseY, x - 2, y - 1, w + 4, ROW);
            boolean picked = i > 0 && i == this.selected;
            if (picked || (hover && !(this.gold && i == 0))) {
                GuiComponent.fill(pose, x - 2, y - 2, x + w + 2, y + ROW - 2, picked ? (colour & 0xFFFFFF) | 0x40000000 : 0x20FFFFFF);
            }
            double score = i == 0 ? currentScore : this.scoring.score(view.totals());
            font.draw(pose, i == 0 ? (this.gold ? "Yours now" : "Current") : "#" + i, x, y, i == 0 && this.gold ? (this.owner.activeColour() & 0xFFFFFF) : WHITE);
            String scoreText = OptimizerOverlay.number(score);
            font.draw(pose, scoreText, x + 78 - font.width(scoreText), y, WHITE);
            if (i > 0) {
                double gain = score - currentScore;
                font.draw(pose, (gain >= 0 ? "+" : "") + OptimizerOverlay.number(gain), x + 84, y, gain > 0 ? GREEN : gain < 0 ? RED : GREY);
                if (!this.gold) {
                    String moves = view.changes() + (view.changes() == 1 ? " move" : " moves");
                    font.draw(pose, moves, x + w - font.width(moves), y, GREY);
                }
            }
            final int index = i;
            if (!(this.gold && i == 0)) {
                this.regions.add(new Region(x - 2, y - 1, w + 4, ROW, () -> this.pick(index)));
            }
            if (hover && i > 0) {
                this.tooltip = List.of(new TextComponent(this.gold ? (i == this.selected ? "In the preview." : "Click to see it in the preview.")
                    : i == this.selected ? "Click to hide it from the preview." : "Click to see it in the preview."));
            } else if (hover && this.gold) {
                this.tooltip = List.of(new TextComponent("Your Active deck as it is"),
                    new TextComponent("§7The gains are measured from it."));
            }
            y += ROW;
        }
        if (deck.full == null) {
            double progress = deck.fullProgress();
            GuiComponent.fill(pose, x, y + 1, x + w, y + 9, 0xFF2B2B33);
            GuiComponent.fill(pose, x, y + 1, x + (int) (w * Math.min(1.0, progress)), y + 9, 0xFF3A7F94);
            String status = !deck.fullRunning() ? "Waiting for a search thread"
                : "Searching " + (int) (progress * 100) + "%" + (this.views.size() > 1 ? ", rough so far" : "");
            font.draw(pose, status, x + 3, y + 1, WHITE);
            y += ROW;
        } else if (this.views.size() == 1) {
            font.draw(pose, this.gold ? "No layouts found for it." : "Already the best layout found.", x, y, GREY);
            y += ROW;
        }
        if (this.hiddenTies > 0 && deck.full != null) {
            font.draw(pose, this.hiddenTies + (this.hiddenTies == 1 ? " equal layout hidden" : " equal layouts hidden"), x, y, GREY);
            if (inside(mouseX, mouseY, x, y - 1, w, ROW)) {
                this.tooltip = List.of(new TextComponent("Layouts with exactly the same score"),
                    new TextComponent("§7as one shown or as your deck, such as its mirror"),
                    new TextComponent("§7image. Only the one with the fewest moves is shown."));
            }
            y += ROW;
        }
        if (this.views.size() > 1 && this.selected == 0 && !this.gold) {
            font.draw(pose, font.plainSubstrByWidth("Click one to see it in the preview.", w), x, y + 2, DIM);
        }
        if (this.error != null) {
            font.draw(pose, font.plainSubstrByWidth(this.error, w), x, bottom - 36, RED);
        }
        this.drawApply(pose, font, x, bottom - 24, w, deck, mouseX, mouseY);
    }

    /** Apply: only for a better layout of the deck in the binder's slot, once its full search is done. */
    private void drawApply(PoseStack pose, Font font, int x, int y, int w, SearchQueue.Deck deck, int mouseX, int mouseY) {
        int h = 18;
        int number = this.target();
        View target = number > 0 ? this.views.get(number) : null;
        String why = null;
        if (this.gold) {
            why = "These are the gold preview deck's layouts: Apply only rearranges your Active deck. Switch back with the square at the top right.";
        } else if (target == null) {
            why = "Nothing better to apply.";
        } else if (this.owner.typePreviewed()) {
            why = "A deck type or a core is in the preview: Apply only rearranges your deck as it is. Hide the preview first.";
        } else if (deck.full == null) {
            why = "Wait for the search to finish.";
        } else if (!this.problem.canApply()) {
            why = "Apply only rearranges a deck you have: in the binder's slot, your Curio or your inventory.";
        } else if (this.problem.borrowedNeeded(target.layout()) > 0) {
            why = "This layout uses cards from your other decks: move them into the binder first.";
        } else if (!this.serverHasMod()) {
            why = "The server does not have this mod: move the cards by hand.";
        } else if (this.applying) {
            why = "Moving the cards...";
        }
        boolean hover = inside(mouseX, mouseY, x, y, w, h);
        if (why == null) {
            double gain = this.scoring.score(target.totals()) - this.nowScore();
            String label = this.applyArmed ? "Confirm: move " + target.changes() + " slots"
                : "Apply #" + number + " §a+" + OptimizerOverlay.number(gain) + " §7(" + target.changes()
                + (target.changes() == 1 ? " move)" : " moves)");
            GuiComponent.fill(pose, x, y, x + w, y + h, this.applyArmed ? 0xFFFFC040 : this.owner.activeColour());
            GuiComponent.fill(pose, x + 1, y + 1, x + w - 1, y + h - 1, hover ? 0xFF4A4E60 : 0xFF3B3E4E);
            font.draw(pose, label, x + (w - font.width(label)) / 2.0F, y + 5, WHITE);
            this.regions.add(new Region(x, y, w, h, () -> this.apply(target)));
            if (hover) {
                // Left of the button, so its label (and the Confirm text) stays readable.
                this.tooltipRight = x - 3;
                this.tooltip = List.of(new TextComponent("Have the server move the cards into layout #" + number),
                    new TextComponent("§7Cards come from the deck, the binder and your inventory."),
                    new TextComponent("§7Cards leaving the deck go into the binder."),
                    new TextComponent("§7Everything moves or nothing does. Click twice to confirm."));
            }
        } else {
            GuiComponent.fill(pose, x, y, x + w, y + h, 0xFF3A3B46);
            GuiComponent.fill(pose, x + 1, y + 1, x + w - 1, y + h - 1, 0xFF2B2B33);
            String label = "Apply";
            font.draw(pose, label, x + (w - font.width(label)) / 2.0F, y + 5, 0x707070);
            if (hover) {
                this.tooltipRight = x - 3;
                this.tooltip = List.of(new TextComponent(why));
            }
        }
    }

    /** The Best layouts box's colour: the Active deck's, or gold in gold mode. */
    private int boxColour() {
        return this.gold ? BinderLayout.GOLD : this.owner.activeColour();
    }

    /**
     * The mode switch, top right of the Best layouts box: filled with the
     * colour you would switch to (gold, or the Active deck's), greyed when no
     * gold deck is picked in Best.
     */
    private void drawModeSquare(PoseStack pose, int sx, int sy, int mouseX, int mouseY) {
        int s = 9;
        boolean can = this.owner.selectedIndex() >= 0;
        boolean hover = inside(mouseX, mouseY, sx, sy, s, s);
        int fill = !can ? 0xFF2B2B33 : this.gold ? this.owner.activeColour() : BinderLayout.GOLD;
        GuiComponent.fill(pose, sx, sy, sx + s, sy + s, hover ? 0xFFFFFFFF : can ? 0xFF9A9AA8 : 0xFF55566A);
        GuiComponent.fill(pose, sx + 1, sy + 1, sx + s - 1, sy + s - 1, fill);
        if (can) {
            this.regions.add(new Region(sx, sy, s, s, this::toggleGold));
        }
        if (hover) {
            this.tooltip = !can ? List.of(new TextComponent("Switch to the gold preview deck"), new TextComponent("§7Pick a deck type in Best first."))
                : this.gold ? List.of(new TextComponent("Back to your Active deck's layouts"))
                : List.of(new TextComponent("Switch to the gold preview deck's layouts"));
        }
    }

    private void drawStatus(PoseStack pose, Font font, AbstractContainerScreen<?> screen) {
        int x = this.statusX(screen);
        int w = screen.width - 6 - x;
        if (w < 40) {
            return;
        }
        int y = 8;
        font.draw(pose, "Status", x, y, WHITE);
        y += 14;
        List<Component> lines = new ArrayList<>();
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
        if (this.notice != null) {
            lines.add(new TextComponent((this.noticeGood ? "§a" : "§c") + this.notice));
        }
        for (Component line : lines) {
            for (FormattedCharSequence part : font.split(line, w)) {
                font.draw(pose, part, x, y, WHITE);
                y += 10;
            }
            y += 3;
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
