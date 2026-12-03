package vhdeckopt.client;

import com.mojang.blaze3d.systems.RenderSystem;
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
import net.minecraft.world.inventory.Slot;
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
 * the "Now -> #n" column and the moves marked on Vault's own deck area.
 *
 * Stats: the weights and caps every search uses, saved for both panels. "All"
 * lists every stat a card can give; "Active" only the weighted ones your deck
 * or the selected layout has (the default once any weight has been set). Stats that are not numbers, like an
 * ability's level, are left out here and in scoring. A changed weight or cap
 * lights Re-run; nothing searches again until you press it.
 *
 * Best layouts: your deck as it is, then up to three better layouts. Clicking
 * one marks its moves on Vault's deck area: an outline on each slot that
 * changes, with the card going in shown small in its corner. Apply moves the
 * cards for the selected layout, after a second click to confirm, and only
 * for the deck in the binder's slot: never a previewed type.
 */
final class ActiveStrip {
    private static final int WHITE = 0xFFFFFF;
    private static final int GREY = 0x9A9AA2;
    private static final int DIM = 0x6A6C74;
    private static final int GREEN = 0x60E060;
    private static final int RED = 0xFF6060;
    private static final int ORANGE = 0xFFA040;
    private static final int GOLD = BinderLayout.GOLD & 0xFFFFFF;
    private static final int CYAN = BinderLayout.CYAN & 0xFFFFFF;
    private static final int ROW = 11;
    private static final int MAX_LAYOUTS = 3;
    private static final int CELL = 18;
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
    private int selected;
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
        if (queue == null || active < 0) {
            return;
        }
        SearchQueue.Deck deck = queue.deck(active);
        if (!deck.captured()) {
            return;
        }
        if (this.problem != deck.problem) {
            this.problem = deck.problem;
            this.evaluator = deck.viewEvaluator;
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
            this.views.add(this.view(now));
            List<Annealer.Result> results = deck.best();
            if (results != null) {
                double currentScore = deck.currentMeetsTargets ? this.scoring.score(this.views.get(0).totals()) : Double.NEGATIVE_INFINITY;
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
        this.selected = this.views.size() > 1 ? 1 : 0;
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
        List<String> keys = this.problem.attributeKeys();
        double[] weights = new double[keys.size()];
        double[] caps = new double[keys.size()];
        Map<String, AutoCap> autoCaps = this.owner.autoCaps();
        for (int i = 0; i < keys.size(); i++) {
            weights[i] = this.problem.isNumeric(i) ? this.owner.weights().get(keys.get(i)) : 0.0;
            caps[i] = AutoCap.capFor(this.owner.weights().cap(keys.get(i)), autoCaps.get(keys.get(i)));
        }
        this.scoring = new Scoring(weights, this.problem.norms(), caps);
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
        Network.CHANNEL.sendToServer(new Network.Apply(this.owner.menu().containerId, this.problem.wanted(view.layout())));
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
        Font font = this.mc.font;
        this.drawStats(pose, font, screen, mouseX, mouseY);
        this.drawLayouts(pose, font, screen, mouseX, mouseY);
        this.drawStatus(pose, font, screen);
    }

    List<Component> tooltip() {
        return this.tooltip;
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
                new TextComponent("§7Active: the weighted stats your deck or the"),
                new TextComponent("§7selected layout has. A stat weighted 0 is ignored."));
        } else if (inside(mouseX, mouseY, x + w - 44, y, 44, 14)) {
            this.tooltip = changed
                ? List.of(new TextComponent("Search again with the changed weights and caps"))
                : List.of(new TextComponent("Search again"), new TextComponent("§7Lights up once a weight or cap has changed."));
        }
        y += 18;
        font.draw(pose, this.editKey != null ? "Enter saves, Esc cancels. Empty cap: none." : "Click a weight or cap to type it.", x, y, GREY);
        y += 12;

        if (this.problem == null) {
            font.draw(pose, font.plainSubstrByWidth(this.owner.activeIndex() < 0 ? "No deck to show stats for." : "Reading your deck...", w), x, y, GREY);
            return;
        }
        int nameW = 70;
        int minusX = x + nameW + 2;
        int weightX = minusX + 8;
        int plusX = weightX + 26;
        int capX = plusX + 9;
        int valueX = capX + 28;
        View current = this.views.isEmpty() ? null : this.views.get(0);
        View shown = this.views.isEmpty() ? null : this.views.get(Math.min(this.selected, this.views.size() - 1));
        font.draw(pose, "Stat", x, y, WHITE);
        font.draw(pose, "Weight", weightX - 4, y, WHITE);
        font.draw(pose, "Cap", capX + 4, y, WHITE);
        String head = shown == null || shown == current ? "Now" : "Now → #" + this.selected;
        font.draw(pose, head, valueX, y, CYAN);
        y += ROW + 1;

        List<String> keys = this.problem.attributeKeys();
        // Active: the weighted stats your deck or the selected layout actually has.
        List<Integer> rows = new ArrayList<>();
        for (int attribute : this.numericOrder) {
            boolean has = current != null && (current.totals()[attribute] != 0.0 || shown.totals()[attribute] != 0.0);
            if (all || this.owner.weights().get(keys.get(attribute)) != 0.0 && has) {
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
                this.small(pose, font, values + (over ? "*" : ""), valueX, ry + 1, colour, x + w - valueX);
                if (hover && !inside(mouseX, mouseY, minusX, ry - 1, valueX - minusX, ROW)) {
                    List<Component> lines = new ArrayList<>();
                    lines.add(new TextComponent(OptimizerOverlay.pretty(key)));
                    lines.add(new TextComponent("§7Now: §f" + current.display().getOrDefault(key, OptimizerOverlay.number(before))));
                    if (shown != current) {
                        lines.add(new TextComponent("§7Layout #" + this.selected + ": §f" + shown.display().getOrDefault(key, OptimizerOverlay.number(after))));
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
            String more = (this.scroll + 1) + "-" + Math.min(rows.size(), this.scroll + visible) + " of " + rows.size();
            this.small(pose, font, more, x + w - font.width(more) * 0.75F, 9, DIM, w);
        }
    }

    private void drawLayouts(PoseStack pose, Font font, AbstractContainerScreen<?> screen, int mouseX, int mouseY) {
        int x = this.layoutsX(screen);
        int w = this.layoutsW();
        int top = 2;
        int bottom = this.bottom(screen);
        // A blue frame: this pane is about the Active deck, like the marks on it below.
        GuiComponent.fill(pose, x - 4, top, x + w + 4, top + 1, BinderLayout.CYAN);
        GuiComponent.fill(pose, x - 4, bottom - 1, x + w + 4, bottom, BinderLayout.CYAN);
        GuiComponent.fill(pose, x - 4, top, x - 3, bottom, BinderLayout.CYAN);
        GuiComponent.fill(pose, x + w + 3, top, x + w + 4, bottom, BinderLayout.CYAN);
        int y = top + 5;
        font.draw(pose, "Best layouts", x, y, CYAN);
        y += 11;
        SearchQueue queue = this.owner.queue();
        int active = this.owner.activeIndex();
        if (queue == null || active < 0) {
            font.draw(pose, font.plainSubstrByWidth(queue == null ? "Reading the decks..." : "No deck in the slot, none equipped.", w), x, y, GREY);
            return;
        }
        SearchQueue.Deck deck = queue.deck(active);
        font.draw(pose, deck.choice.inBinder() ? "for the deck in the slot" : "for your equipped deck", x, y, GREY);
        y += 14;
        if (this.problem == null || this.views.isEmpty()) {
            font.draw(pose, font.plainSubstrByWidth(deck.captureError != null ? deck.captureError : "Reading your deck...", w), x, y, GREY);
            return;
        }
        double currentScore = this.scoring.score(this.views.get(0).totals());
        for (int i = 0; i < this.views.size(); i++) {
            View view = this.views.get(i);
            boolean hover = inside(mouseX, mouseY, x - 2, y - 1, w + 4, ROW);
            if (i == this.selected || hover) {
                GuiComponent.fill(pose, x - 2, y - 2, x + w + 2, y + ROW - 2, i == this.selected ? 0x405BC8E8 : 0x20FFFFFF);
            }
            double score = this.scoring.score(view.totals());
            font.draw(pose, i == 0 ? "Current" : "#" + i, x, y, WHITE);
            String scoreText = OptimizerOverlay.number(score);
            font.draw(pose, scoreText, x + 78 - font.width(scoreText), y, WHITE);
            if (i > 0) {
                double gain = score - currentScore;
                font.draw(pose, (gain >= 0 ? "+" : "") + OptimizerOverlay.number(gain), x + 84, y, gain > 0 ? GREEN : gain < 0 ? RED : GREY);
                String moves = view.changes() + (view.changes() == 1 ? " move" : " moves");
                font.draw(pose, moves, x + w - font.width(moves), y, GREY);
            }
            final int index = i;
            this.regions.add(new Region(x - 2, y - 1, w + 4, ROW, () -> this.selected = index));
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
            font.draw(pose, "Already the best layout found.", x, y, GREY);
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
        if (this.selected > 0) {
            font.draw(pose, font.plainSubstrByWidth("Its moves are marked on your deck below.", w), x, y + 2, DIM);
        }
        if (this.error != null) {
            font.draw(pose, font.plainSubstrByWidth(this.error, w), x, bottom - 36, RED);
        }
        this.drawApply(pose, font, x, bottom - 24, w, deck, mouseX, mouseY);
    }

    /** Apply: only for a better layout of the deck in the binder's slot, once its full search is done. */
    private void drawApply(PoseStack pose, Font font, int x, int y, int w, SearchQueue.Deck deck, int mouseX, int mouseY) {
        int h = 18;
        View target = this.selected > 0 && this.selected < this.views.size() ? this.views.get(this.selected) : null;
        String why = null;
        if (target == null) {
            why = this.views.size() > 1 ? "Pick a layout first." : "Nothing better to apply.";
        } else if (deck.full == null) {
            why = "Wait for the search to finish.";
        } else if (!this.problem.inBinder()) {
            why = "Only the deck in the binder's slot can be rearranged.";
        } else if (this.problem.borrowedNeeded(target.layout()) > 0) {
            why = "This layout uses cards from your other decks: move them into the binder first.";
        } else if (!this.serverHasMod()) {
            why = "The server does not have this mod: move the cards by hand.";
        } else if (this.applying) {
            why = "Moving the cards...";
        }
        boolean hover = inside(mouseX, mouseY, x, y, w, h);
        if (why == null) {
            double gain = this.scoring.score(target.totals()) - this.scoring.score(this.views.get(0).totals());
            String label = this.applyArmed ? "Confirm: move " + target.changes() + " slots"
                : "Apply #" + this.selected + " §a+" + OptimizerOverlay.number(gain) + " §7(" + target.changes()
                + (target.changes() == 1 ? " move)" : " moves)");
            GuiComponent.fill(pose, x, y, x + w, y + h, this.applyArmed ? 0xFFFFC040 : BinderLayout.CYAN);
            GuiComponent.fill(pose, x + 1, y + 1, x + w - 1, y + h - 1, hover ? 0xFF4A4E60 : 0xFF3B3E4E);
            font.draw(pose, label, x + (w - font.width(label)) / 2.0F, y + 5, WHITE);
            this.regions.add(new Region(x, y, w, h, () -> this.apply(target)));
            if (hover) {
                this.tooltip = List.of(new TextComponent("Have the server move the cards into layout #" + this.selected),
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
                this.tooltip = List.of(new TextComponent(why));
            }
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

    /**
     * Over Vault's own deck area: the selected layout's moves. Each slot that
     * changes gets a blue outline, with the card going in shown small in its
     * corner (a dark square when the slot empties). Drawn after Vault, above
     * its cards. Only for the deck in the binder's slot.
     */
    void renderMoves(PoseStack pose, AbstractContainerScreen<?> screen) {
        if (this.problem == null || !this.problem.inBinder() || this.selected <= 0 || this.selected >= this.views.size()
            || !(this.owner.menu() instanceof iskallia.vault.container.CardBinderContainer binder)) {
            return;
        }
        List<? extends Slot> deckSlots = binder.getDeckSlots();
        int minSlotX = Integer.MAX_VALUE;
        int minSlotY = Integer.MAX_VALUE;
        for (Slot slot : deckSlots) {
            if (slot.isActive()) {
                minSlotX = Math.min(minSlotX, slot.x);
                minSlotY = Math.min(minSlotY, slot.y);
            }
        }
        if (minSlotX == Integer.MAX_VALUE) {
            return;
        }
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        for (int slot = 0; slot < this.problem.slotCount(); slot++) {
            minX = Math.min(minX, this.problem.slotX(slot));
            minY = Math.min(minY, this.problem.slotY(slot));
        }
        int[] layout = this.views.get(this.selected).layout();
        int[] now = this.problem.current();
        for (int slot = 0; slot < layout.length; slot++) {
            if (layout[slot] == now[slot]) {
                continue;
            }
            int sx = minSlotX + (this.problem.slotX(slot) - minX) * CELL;
            int sy = minSlotY + (this.problem.slotY(slot) - minY) * CELL;
            if (!hasSlotAt(deckSlots, sx, sy)) {
                continue;
            }
            int x = screen.getGuiLeft() + sx;
            int y = screen.getGuiTop() + sy;
            // Above Vault's cards (about z 100-150), below tooltips (z 400).
            pose.pushPose();
            pose.translate(0.0, 0.0, 180.0);
            GuiComponent.fill(pose, x - 1, y - 1, x + 17, y, BinderLayout.CYAN);
            GuiComponent.fill(pose, x - 1, y + 16, x + 17, y + 17, BinderLayout.CYAN);
            GuiComponent.fill(pose, x - 1, y, x, y + 16, BinderLayout.CYAN);
            GuiComponent.fill(pose, x + 16, y, x + 17, y + 16, BinderLayout.CYAN);
            GuiComponent.fill(pose, x + 8, y + 8, x + 17, y + 17, BinderLayout.CYAN);
            GuiComponent.fill(pose, x + 9, y + 9, x + 16, y + 16, 0xFF1C1D23);
            pose.popPose();
            if (layout[slot] >= 0) {
                this.renderItem(this.problem.kindStack(layout[slot]), x + 9, y + 9, 0.4375F, 100.0F);
            }
        }
    }

    private static boolean hasSlotAt(List<? extends Slot> slots, int x, int y) {
        for (Slot slot : slots) {
            if (slot.isActive() && slot.x == x && slot.y == y) {
                return true;
            }
        }
        return false;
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
            GuiComponent.fill(pose, x, y - 2, x + w, y - 1, BinderLayout.CYAN);
            GuiComponent.fill(pose, x, y + 8, x + w, y + 9, BinderLayout.CYAN);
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

    private void renderItem(ItemStack stack, int x, int y, float scale, float z) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        PoseStack view = RenderSystem.getModelViewStack();
        view.pushPose();
        view.translate(x, y, z);
        view.scale(scale, scale, 1.0F);
        RenderSystem.applyModelViewMatrix();
        this.mc.getItemRenderer().renderAndDecorateItem(stack, 0, 0);
        view.popPose();
        RenderSystem.applyModelViewMatrix();
    }
}
