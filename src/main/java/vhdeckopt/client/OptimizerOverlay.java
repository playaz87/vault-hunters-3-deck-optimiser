package vhdeckopt.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiComponent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.loading.FMLPaths;
import vhdeckopt.Network;
import vhdeckopt.Weights;
import vhdeckopt.search.Annealer;
import vhdeckopt.search.AutoCap;
import vhdeckopt.search.Problem;
import vhdeckopt.search.Scoring;
import vhdeckopt.search.Shortlist;
import vhdeckopt.vault.VaultAdapter;

/**
 * The optimizer panel drawn over the Card Binder: a list of the best layouts
 * found, the required cards, the deck grid for the selected layout, and on the
 * right either every attribute with its weight, cap and totals, the deck's own
 * stat text for the current and the selected layout, or every deck with its
 * search results. Every deck is searched in the background (SearchQueue), so
 * switching decks shows results at once. Immediate-mode: each frame redraws
 * everything and records the clickable regions.
 */
final class OptimizerOverlay {
    private static final int WHITE = 0xFFFFFF;
    private static final int GREY = 0xA0A0A0;
    private static final int YELLOW = 0xFFD040;
    private static final int GREEN = 0x60E060;
    private static final int RED = 0xFF6060;
    private static final int ORANGE = 0xFFA040;
    private static final int TRIAL = 0xA0FFA0;
    private static final int CELL = 18;
    private static final int ROW = 11;
    private static final int TEXT_ROW = 10;
    private static final int LEFT_W = 170;
    private static final int MAX_LAYOUTS = 5;
    private static final int BAR_Y = 4;
    private static final int DECK_Y = 23;
    private static final int TOP = 38;
    private static final int KEY_ESCAPE = 256;
    private static final int KEY_ENTER = 257;
    private static final int KEY_BACKSPACE = 259;
    private static final int KEY_KEYPAD_ENTER = 335;

    /** One layout shown in the list. Index 0 is always the deck as it is now. */
    private static final class View {
        final int[] layout;
        final double[] totals;
        final Map<String, String> display;
        final List<Component> deckText;
        final int changes;

        View(int[] layout, double[] totals, Map<String, String> display, List<Component> deckText, int changes) {
            this.layout = layout;
            this.totals = totals;
            this.display = display;
            this.deckText = deckText;
            this.changes = changes;
        }
    }

    private record Region(int x, int y, int w, int h, Runnable action) {
    }

    private final Minecraft mc = Minecraft.getInstance();
    private final BinderCache cache;
    private final Path configFile = FMLPaths.CONFIGDIR.get().resolve("vhdeckoptimizer.json");
    private final List<View> views = new ArrayList<>();
    private final List<Region> regions = new ArrayList<>();

    private Weights weights = new Weights();
    private Scoring scoring;
    private AbstractContainerMenu menu;
    private List<VaultAdapter.DeckChoice> choices = List.of();
    private int choice;
    private VaultAdapter.DeckProblem problem;
    private VaultAdapter.Evaluator evaluator;
    /** The problem the last search ran on, kept to check required cards. */
    private Problem searched;
    private List<Integer> attributeOrder = List.of();
    private String message;
    private int selected;
    private int scroll;
    /** Weights, caps or required cards changed since the last search. */
    private boolean settingsChanged;
    /** The right-hand side shows the deck's own stat text instead of the attribute table. */
    private boolean statsView;
    /** Apply is a two-click action: the first click arms it, the second sends. */
    private boolean applyArmed;
    private boolean applying;
    private String notice;
    private boolean noticeGood;
    private int rescanIn = -1;
    private boolean closeRequested;

    /** A number being typed into the attribute table: which attribute, and its weight or its cap. */
    private String editKey;
    private boolean editCap;
    private String editText = "";

    /** Caps worked out from the game for the stats it limits, by attribute key. Read with the decks. */
    private Map<String, AutoCap> autoCaps = Map.of();
    /** Searches every deck in the background. A new one is made each time the decks are read. */
    private SearchQueue queue;
    /** The deck version the layout list was built from, to notice new results. */
    private int shownVersion = -1;
    /** The layouts shown come from the quick pass: the full search is still running. */
    private boolean rough;
    /** Layouts left out because they score the same as one shown or as the deck itself. */
    private int hiddenTies;
    /** The right-hand side lists every deck with its search results. */
    private boolean decksView;
    /** The right-hand side shows the dev speed tests (SpeedTest). */
    private boolean speedView;
    private String error;

    OptimizerOverlay(BinderCache cache) {
        this.cache = cache;
    }

    static void click() {
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
    }

    /** Finds the decks on offer and opens the first (binder slot, else equipped, else inventory, else a preview). */
    void start(AbstractContainerMenu menu) {
        this.menu = menu;
        this.rescanIn = -1;
        this.weights = Weights.load(this.configFile);
        String previous = this.choices.isEmpty() ? null : this.choices.get(this.choice).label();
        this.choices = VaultAdapter.deckChoices(menu, this.mc.player, ClientHooks.chestCores(menu));
        this.choice = 0;
        for (int i = 0; i < this.choices.size(); i++) {
            if (this.choices.get(i).label().equals(previous)) {
                this.choice = i;
            }
        }
        if (this.queue != null) {
            this.queue.close();
            this.queue = null;
        }
        this.autoCaps = readAutoCaps(this.mc.player);
        if (!this.choices.isEmpty()) {
            List<VaultAdapter.Sourced> spare = new ArrayList<>();
            if (this.mc.player != null) {
                for (ItemStack stack : this.mc.player.getInventory().items) {
                    if (VaultAdapter.isCard(stack)) {
                        spare.add(new VaultAdapter.Sourced(stack.copy(), "Inventory"));
                    }
                }
            }
            spare.addAll(this.cache.sourced());
            this.queue = new SearchQueue(this.choices, spare, this.autoCaps, this.weights);
            this.queue.focus(this.choice, this.weights);
            this.queue.begin();
        }
        this.load();
    }

    private void pick(int direction) {
        if (!this.choices.isEmpty()) {
            this.open(Math.floorMod(this.choice + direction, this.choices.size()));
        }
    }

    /** The game's limit for each capped stat, what the player already has, and the equipped deck's share of it. */
    static Map<String, AutoCap> readAutoCaps(Player player) {
        Map<String, Double> deck = VaultAdapter.equippedDeckTotals(player);
        Map<String, AutoCap> caps = new HashMap<>();
        for (Map.Entry<String, VaultAdapter.GameCap> entry : VaultAdapter.gameCaps(player).entrySet()) {
            VaultAdapter.GameCap game = entry.getValue();
            caps.put(entry.getKey(), new AutoCap(game.limit(), game.total(), deck.getOrDefault(entry.getKey(), 0.0)));
        }
        return caps;
    }

    /** Shows this deck; its full search jumps the queue. */
    private void open(int index) {
        this.choice = index;
        if (this.queue != null) {
            this.queue.focus(index, this.weights);
        }
        this.load();
    }

    void tick() {
        if (this.rescanIn > 0 && --this.rescanIn == 0) {
            this.rescanIn = -1;
            this.start(this.menu);
        }
        if (this.queue != null) {
            // Read the other decks a few at a time, so opening the panel never freezes the game.
            this.queue.captureSome(this.weights, 8_000_000L);
        }
    }

    private boolean serverHasMod() {
        return ClientHooks.serverProblem() == null;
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
        Network.CHANNEL.sendToServer(new Network.Apply(this.menu.containerId, VaultAdapter.WHERE_BINDER, List.of(), this.problem.wanted(view.layout)));
    }

    void applyResult(boolean applied, String text) {
        this.applying = false;
        this.notice = text;
        this.noticeGood = applied;
        if (applied) {
            // Read everything again: from the server's fresh copy of the binder when it can send one
            // (its arrival restarts the panel), else once the server's slot updates have arrived.
            ClientHooks.requestBinder();
            this.rescanIn = ClientHooks.serverSendsBinder() ? 60 : 10;
        }
    }

    /** Shows the chosen deck as it is, with whatever results the background search has for it. */
    private void load() {
        this.applyArmed = false;
        this.editKey = null;
        this.views.clear();
        this.problem = null;
        this.searched = null;
        this.message = null;
        this.error = null;
        this.selected = 0;
        if (!this.decksView) {
            this.scroll = 0;
        }
        this.shownVersion = -1;
        this.rough = false;
        this.hiddenTies = 0;
        if (this.choices.isEmpty() || this.queue == null) {
            this.message = "No card deck found. Put one in the binder's deck slot, or equip one.";
            return;
        }
        SearchQueue.Deck deck = this.queue.deck(this.choice);
        if (!deck.captured()) {
            this.message = deck.captureError != null ? deck.captureError : "Reading the deck...";
            return;
        }
        this.problem = deck.problem;
        this.evaluator = deck.viewEvaluator;
        this.searched = SearchQueue.problem(deck);
        this.rebuildScoring();
        try {
            this.views.add(this.view(this.problem.current()));
        } catch (RuntimeException e) {
            this.problem = null;
            this.message = "Could not read the deck: " + e;
            return;
        }
        List<String> keys = this.problem.attributeKeys();
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparing(i -> pretty(keys.get(i))));
        this.attributeOrder = order;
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

    private View view(int[] layout) {
        int changes = changes(layout, this.problem.current());
        List<Component> text;
        try {
            text = this.evaluator.deckText(layout);
        } catch (RuntimeException e) {
            text = List.of(new TextComponent("Could not build the deck's text: " + e));
        }
        return new View(layout.clone(), this.evaluator.totals(layout), this.evaluator.display(layout), text, changes);
    }

    /** Builds the scoring from the current weights and caps. Call after either changes. */
    private void rebuildScoring() {
        List<String> keys = this.problem.attributeKeys();
        double[] weights = new double[keys.size()];
        double[] caps = new double[keys.size()];
        for (int i = 0; i < keys.size(); i++) {
            weights[i] = this.weights.get(keys.get(i));
            caps[i] = AutoCap.capFor(this.weights.cap(keys.get(i)), this.autoCaps.get(keys.get(i)));
        }
        this.scoring = new Scoring(weights, this.problem.norms(), caps);
    }

    /** Required cards that are not among the known cards at all (not in any deck, page seen or inventory). */
    private int requiredUnknown() {
        int unknown = 0;
        for (String id : RequiredCards.all().keySet()) {
            if (this.problem.kindOf(id) < 0) {
                unknown++;
            }
        }
        return unknown;
    }

    /** Searches every deck again with the current weights, caps and required cards. */
    private void rerun() {
        if (this.queue == null) {
            return;
        }
        this.settingsChanged = false;
        this.queue.restart(this.weights);
        this.shownVersion = -1;
        SearchQueue.Deck deck = this.queue.deck(this.choice);
        if (deck.captured()) {
            this.searched = SearchQueue.problem(deck);
        }
    }

    void close() {
        // A speed test only runs while this panel is open: closing it lets Best search again.
        SpeedTest.stop();
        if (this.queue != null) {
            this.queue.close();
            this.queue = null;
        }
    }

    /** The full search of the deck on screen has finished. */
    private boolean searchDone() {
        return this.queue != null && this.queue.deck(this.choice).full != null;
    }

    /** Rebuilds the layout list when the background search has new results for the deck on screen. */
    private void collect() {
        if (this.queue == null) {
            return;
        }
        SearchQueue.Deck deck = this.queue.deck(this.choice);
        if (this.problem == null) {
            if (!deck.captured()) {
                return;
            }
            this.load();
            if (this.problem == null) {
                return;
            }
        }
        int version = deck.version;
        if (version == this.shownVersion) {
            return;
        }
        this.shownVersion = version;
        List<Annealer.Result> results = deck.best();
        this.rough = deck.full == null;
        while (this.views.size() > 1) {
            this.views.remove(this.views.size() - 1);
        }
        this.hiddenTies = 0;
        this.selected = 0;
        if (results == null) {
            return;
        }
        int[] now = this.problem.current();
        // A deck missing a required card or its Bounty target is no bar to beat: list
        // the best layouts that meet them, even if they score less than the deck now.
        double currentScore = SearchQueue.meetsTargets(this.searched, now)
            ? this.scoring.score(this.views.get(0).totals) : Double.NEGATIVE_INFINITY;
        List<Shortlist.Entry<int[]>> entries = new ArrayList<>();
        try {
            for (Annealer.Result result : results) {
                int[] layout = result.layout();
                entries.add(new Shortlist.Entry<>(layout, this.scoring.score(this.evaluator.totals(layout)), changes(layout, now)));
            }
            Shortlist.Outcome<int[]> outcome = Shortlist.of(currentScore, entries, MAX_LAYOUTS);
            this.hiddenTies = outcome.hiddenTies();
            for (int[] layout : outcome.better()) {
                this.views.add(this.view(layout));
            }
        } catch (RuntimeException e) {
            this.error = "Could not show the results: " + e;
        }
        this.selected = this.views.size() > 1 ? 1 : 0;
    }

    void scroll(double delta, double mouseX, double mouseY) {
        if (inside(mouseX, mouseY, 8, DECK_Y - 1, LEFT_W + 60, 12)) {
            this.pick(delta > 0 ? -1 : 1);
        } else {
            this.scroll -= (int) Math.signum(delta) * 3;
        }
    }

    /** Returns true when the overlay should close. */
    boolean mouseClicked(double mouseX, double mouseY) {
        boolean wasEditing = this.editKey != null;
        for (int i = this.regions.size() - 1; i >= 0; i--) {
            Region region = this.regions.get(i);
            if (mouseX >= region.x && mouseX < region.x + region.w && mouseY >= region.y && mouseY < region.y + region.h) {
                click();
                boolean wasArmed = this.applyArmed;
                if (!this.applying) {
                    this.notice = null;
                }
                if (wasEditing) {
                    this.commitEdit();
                }
                region.action.run();
                if (wasArmed) {
                    this.applyArmed = false;
                }
                return this.closeRequested;
            }
        }
        if (wasEditing) {
            this.commitEdit();
        }
        return this.closeRequested;
    }

    // ---- Typing a weight or a cap ----

    private void startEdit(String key, boolean cap) {
        this.editKey = key;
        this.editCap = cap;
        Double value = cap ? this.weights.cap(key) : Double.valueOf(this.weights.get(key));
        this.editText = value == null ? "" : number(value);
    }

    /** Returns true when the key was used for typing (the caller must not act on it). */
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

    void charTyped(char c) {
        if (this.editKey != null && this.editText.length() < 12 && (Character.isDigit(c) || c == '.' || c == '-')) {
            this.editText += c;
        }
    }

    /** Saves what was typed. An empty cap removes the cap; anything unreadable changes nothing. */
    private void commitEdit() {
        String key = this.editKey;
        this.editKey = null;
        if (key == null || this.problem == null) {
            return;
        }
        String text = this.editText.trim();
        try {
            if (this.editCap) {
                this.weights.setCap(key, text.isEmpty() ? null : Double.parseDouble(text));
            } else if (!text.isEmpty()) {
                this.weights.set(key, Double.parseDouble(text));
            }
        } catch (NumberFormatException e) {
            return;
        }
        this.weights.save(this.configFile);
        this.rebuildScoring();
        this.settingsChanged = true;
    }

    private void nudge(String key, int direction) {
        double step = Screen.hasShiftDown() ? 1.0 : 0.25;
        this.weights.set(key, this.weights.get(key) + direction * step);
        this.weights.save(this.configFile);
        this.rebuildScoring();
        this.settingsChanged = true;
    }

    private void toggleRequired(String id) {
        RequiredCards.toggle(id);
        this.settingsChanged = true;
    }

    private void adjustRequired(String id, int delta) {
        RequiredCards.adjust(id, delta);
        this.settingsChanged = true;
    }

    // ---- Drawing ----

    void render(PoseStack pose, Screen screen, int mouseX, int mouseY) {
        this.collect();
        this.regions.clear();
        Font font = this.mc.font;
        int width = screen.width;
        int height = screen.height;
        List<Component> tooltip = null;

        GuiComponent.fill(pose, 0, 0, width, height, 0xF0101018);

        // Buttons sit at the top: other mods (JEI) draw their own buttons along the bottom edge.
        int barX = 8;
        if (this.problem != null) {
            int rerunW = this.settingsChanged ? 104 : 50;
            if (inside(mouseX, mouseY, barX, BAR_Y, rerunW, 14)) {
                tooltip = List.of(new TextComponent("Search every deck again with the current settings"),
                    new TextComponent("§7Changed weights, caps and required cards only"),
                    new TextComponent("§7count once you Re-run."));
            }
            barX += this.button(pose, barX, BAR_Y, rerunW, this.settingsChanged ? "Re-run (changes)" : "Re-run",
                mouseX, mouseY, this::rerun) + 4;
            String view = this.statsView ? "Weights" : "Deck stats";
            if (inside(mouseX, mouseY, barX, BAR_Y, 64, 14)) {
                tooltip = this.statsView
                    ? List.of(new TextComponent("Show the attribute table: weights, caps and totals"))
                    : List.of(new TextComponent("Show the stats as the deck itself lists them"),
                        new TextComponent("§7Current deck beside the selected layout."));
            }
            barX += this.button(pose, barX, BAR_Y, 64, view, mouseX, mouseY, () -> {
                this.statsView = !this.statsView;
                this.decksView = false;
                this.speedView = false;
                this.scroll = 0;
            }) + 4;
        }
        if (this.queue != null) {
            if (inside(mouseX, mouseY, barX, BAR_Y, 56, 14)) {
                tooltip = List.of(new TextComponent("Every deck with its search results"),
                    new TextComponent("§7A ~ marks a rough number from the quick pass;"),
                    new TextComponent("§7it is replaced once that deck has a full search."),
                    new TextComponent("§7Click a deck to open it."));
            }
            barX += this.button(pose, barX, BAR_Y, 56, this.decksView ? "Back" : "All decks", mouseX, mouseY, () -> {
                this.decksView = !this.decksView;
                this.speedView = false;
                this.scroll = 0;
            }) + 4;
            if (inside(mouseX, mouseY, barX, BAR_Y, 66, 14)) {
                tooltip = List.of(new TextComponent("Dev: time the search of every deck type"),
                    new TextComponent("§7Results also go to config/" + SpeedTest.FILE_NAME + "."));
            }
            barX += this.button(pose, barX, BAR_Y, 66, this.speedView ? "Back" : "Speed tests", mouseX, mouseY, () -> {
                this.speedView = !this.speedView;
                this.decksView = false;
                this.scroll = 0;
            }) + 4;
        }
        barX += this.button(pose, barX, BAR_Y, 50, "Close", mouseX, mouseY, () -> this.closeRequested = true) + 4;

        // Apply: only for a suggestion for the deck in the binder, and only if the server has this mod too.
        if (this.problem != null && this.searchDone() && !this.applying && this.selected > 0 && this.selected < this.views.size()) {
            View target = this.views.get(this.selected);
            VaultAdapter.DeckChoice chosen = this.problem.choice();
            int borrowed = this.problem.borrowedNeeded(target.layout);
            boolean possible = this.problem.inBinder() && this.serverHasMod() && borrowed == 0;
            String label = !possible ? "Apply" : this.applyArmed ? "Confirm: move " + target.changes + " slots" : "Apply #" + this.selected;
            int applyW = Math.max(60, font.width(label) + 12);
            if (inside(mouseX, mouseY, barX, BAR_Y, applyW, 14)) {
                tooltip = chosen.isCoreTrial()
                    ? List.of(new TextComponent("This is a trial of the " + chosen.core() + "."),
                        new TextComponent("§7Socket the core into the deck at an anvil first,"),
                        new TextComponent("§7then press Best again and pick the deck itself."))
                    : !this.problem.inBinder()
                    ? List.of(new TextComponent("Only the deck in the binder's deck slot can be rearranged."),
                        new TextComponent("§7Put this deck in that slot and press Best again."))
                    : borrowed > 0
                    ? List.of(new TextComponent("This layout uses " + borrowed + (borrowed == 1 ? " card" : " cards") + " from your other decks."),
                        new TextComponent("§7Apply cannot take cards out of another deck. Move them"),
                        new TextComponent("§7into the binder first, then press Best again."))
                    : !this.serverHasMod()
                    ? List.of(new TextComponent(String.valueOf(ClientHooks.serverProblem())))
                    : List.of(new TextComponent("Have the server move the cards into layout #" + this.selected),
                        new TextComponent("§7Cards come from the deck, the binder and your inventory."),
                        new TextComponent("§7Cards leaving the deck go into the binder."),
                        new TextComponent("§7Either everything moves or nothing does. Click twice to confirm."));
            }
            if (possible) {
                barX += this.button(pose, barX, BAR_Y, applyW, label, mouseX, mouseY, () -> this.apply(target)) + 8;
            } else {
                GuiComponent.fill(pose, barX, BAR_Y, barX + applyW, BAR_Y + 14, 0xFF2B2B33);
                font.draw(pose, label, barX + (applyW - font.width(label)) / 2.0F, BAR_Y + 3, 0x707070);
                barX += applyW + 8;
            }
        } else {
            barX += 4;
        }

        // Deck picker.
        font.draw(pose, "Deck", 8, DECK_Y, YELLOW);
        if (!this.choices.isEmpty()) {
            this.smallButton(pose, 34, DECK_Y - 1, "<", mouseX, mouseY, () -> this.pick(-1));
            this.smallButton(pose, 46, DECK_Y - 1, ">", mouseX, mouseY, () -> this.pick(1));
            VaultAdapter.DeckChoice chosen = this.choices.get(this.choice);
            String name = chosen.label() + "  §8" + (this.choice + 1) + "/" + this.choices.size();
            int colour = chosen.isPreview() ? 0x9FD0FF : chosen.isCoreTrial() ? TRIAL : WHITE;
            this.renderItem(chosen.icon(), 60, DECK_Y - 1, 0.625F);
            font.draw(pose, font.plainSubstrByWidth(name, width - 80), 72, DECK_Y, colour);
            if (inside(mouseX, mouseY, 8, DECK_Y - 1, LEFT_W + 60, 12)) {
                List<Component> lines = new ArrayList<>();
                lines.add(new TextComponent("Choose which deck to optimize"));
                lines.add(new TextComponent("§7Your own decks come first, each followed by a trial"));
                lines.add(new TextComponent("§7of every core in your inventory it could take (green)."));
                lines.add(new TextComponent("§7Then an empty deck of every type in the pack, to"));
                lines.add(new TextComponent("§7compare shapes (blue). Previews have no cores."));
                if (chosen.coreRollsSlots()) {
                    lines.add(new TextComponent("§6This core picks its slots at random when socketed."));
                    lines.add(new TextComponent("§6The trial used one roll, so the real deck may differ."));
                }
                lines.add(new TextComponent("§8Click < > or scroll here."));
                tooltip = lines;
            }
        }

        int bottom = height - 16;
        if (this.problem == null) {
            font.draw(pose, this.message == null ? "" : this.message, 8, TOP, YELLOW);
            if (tooltip != null) {
                screen.renderComponentTooltip(pose, tooltip, mouseX, mouseY);
            }
            return;
        }

        String pool = this.problem.totalCards() + " cards known (" + this.problem.kindCount() + " distinct), " + this.cache.size()
            + (this.cache.whole() ? " from the whole binder"
            : ClientHooks.serverSendsBinder() ? " from the binder so far (reading the rest)"
            : " from binder pages " + this.cache.pagesSeen() + "/" + VaultAdapter.binderPages(this.menu))
            + (ClientHooks.chestCores(this.menu).isEmpty() ? "" : ", cores from " + ClientHooks.chestWhere(this.menu));
        if (this.notice != null) {
            font.draw(pose, font.plainSubstrByWidth(this.notice, Math.max(0, width - barX - 8)), barX, BAR_Y + 3, this.noticeGood ? GREEN : RED);
        } else {
            font.draw(pose, font.plainSubstrByWidth(pool, Math.max(0, width - barX - 8)), barX, BAR_Y + 3, GREY);
        }

        View current = this.views.get(0);
        View shown = this.views.get(Math.min(this.selected, this.views.size() - 1));
        double currentScore = this.scoring.score(current.totals);

        // Layout list.
        int x = 8;
        int y = TOP;
        font.draw(pose, "Layouts by weighted score", x, y, YELLOW);
        y += ROW + 1;
        for (int i = 0; i < this.views.size(); i++) {
            View view = this.views.get(i);
            boolean hover = inside(mouseX, mouseY, x, y, LEFT_W, ROW);
            if (i == this.selected || hover) {
                GuiComponent.fill(pose, x, y - 1, x + LEFT_W, y + ROW - 1, i == this.selected ? 0x50FFFFFF : 0x25FFFFFF);
            }
            double score = this.scoring.score(view.totals);
            font.draw(pose, i == 0 ? (this.problem.choice().isPreview() ? "Empty" : "Current") : "#" + i, x + 2, y, WHITE);
            String scoreText = number(score);
            font.draw(pose, scoreText, x + 86 - font.width(scoreText), y, WHITE);
            if (i > 0) {
                double gain = score - currentScore;
                font.draw(pose, (gain >= 0 ? "+" : "") + number(gain), x + 92, y, gain > 0 ? GREEN : gain < 0 ? RED : GREY);
                String moves = view.changes + (view.changes == 1 ? " slot" : " slots");
                font.draw(pose, moves, x + LEFT_W - 2 - font.width(moves), y, GREY);
            }
            final int index = i;
            this.regions.add(new Region(x, y - 1, LEFT_W, ROW, () -> this.selected = index));
            y += ROW;
        }
        SearchQueue.Deck searching = this.queue.deck(this.choice);
        if (searching.full == null) {
            double progress = searching.fullProgress();
            GuiComponent.fill(pose, x, y + 1, x + LEFT_W, y + 9, 0xFF2B2B33);
            GuiComponent.fill(pose, x, y + 1, x + (int) (LEFT_W * Math.min(1.0, progress)), y + 9, 0xFF7C6FB0);
            String status = !searching.fullRunning() ? "Waiting for a search thread"
                : "Searching " + (int) (progress * 100) + "%" + (this.rough && this.views.size() > 1 ? ", rough so far" : "");
            font.draw(pose, status, x + 3, y + 1, WHITE);
            y += ROW;
        } else if (this.views.size() == 1) {
            font.draw(pose, this.problem.choice().isPreview() ? "No layout found." : "Already the best layout found.", x + 2, y, GREY);
            y += ROW;
        }
        if (this.hiddenTies > 0 && searching.full != null) {
            font.draw(pose, this.hiddenTies + (this.hiddenTies == 1 ? " equal layout hidden" : " equal layouts hidden"), x + 2, y, GREY);
            if (inside(mouseX, mouseY, x, y - 1, LEFT_W, ROW)) {
                tooltip = List.of(new TextComponent("Layouts with exactly the same score"),
                    new TextComponent("§7as one shown or as your deck, such as its mirror"),
                    new TextComponent("§7image. Only the one with the fewest moves is shown."));
            }
            y += ROW;
        }
        if (this.error != null) {
            font.draw(pose, font.plainSubstrByWidth(this.error, width - 16), x, bottom - ROW, RED);
        }

        // Required cards.
        y += 4;
        List<Component> requiredTip = this.drawRequired(pose, font, x, y, mouseX, mouseY, shown);
        if (requiredTip != null) {
            tooltip = requiredTip;
        }
        y = this.requiredBottom;

        // Deck grid for the selected layout.
        y += 6;
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        for (int slot = 0; slot < this.problem.slotCount(); slot++) {
            minX = Math.min(minX, this.problem.slotX(slot));
            minY = Math.min(minY, this.problem.slotY(slot));
        }
        int[] now = this.problem.current();
        for (int slot = 0; slot < this.problem.slotCount(); slot++) {
            int cx = x + (this.problem.slotX(slot) - minX) * CELL;
            int cy = y + (this.problem.slotY(slot) - minY) * CELL;
            int kind = shown.layout[slot];
            boolean changed = kind != now[slot];
            if (changed) {
                GuiComponent.fill(pose, cx - 1, cy - 1, cx + CELL - 1, cy + CELL - 1, 0xFF000000 | YELLOW);
            }
            GuiComponent.fill(pose, cx, cy, cx + CELL - 2, cy + CELL - 2, this.problem.slotArcane(slot) ? 0xFF3B2A55 : 0xFF2B2B33);
            boolean required = kind >= 0 && RequiredCards.count(this.problem.kindId(kind)) > 0;
            if (kind >= 0) {
                this.mc.getItemRenderer().renderAndDecorateItem(this.problem.kindStack(kind), cx, cy);
                final String id = this.problem.kindId(kind);
                this.regions.add(new Region(cx, cy, CELL - 2, CELL - 2, () -> this.toggleRequired(id)));
            }
            if (required) {
                // A gold corner marks a required card, drawn above the item.
                pose.pushPose();
                pose.translate(0.0, 0.0, 300.0);
                GuiComponent.fill(pose, cx + CELL - 6, cy, cx + CELL - 2, cy + 4, ClientHooks.REQUIRED_COLOUR);
                pose.popPose();
            }
            if (inside(mouseX, mouseY, cx, cy, CELL - 2, CELL - 2)) {
                tooltip = new ArrayList<>();
                if (kind >= 0) {
                    tooltip.addAll(screen.getTooltipFromItem(this.problem.kindStack(kind)));
                    tooltip.add(new TextComponent("§8Found in: " + this.problem.kindSources(kind)));
                    if (this.problem.kindBorrowed(kind)) {
                        tooltip.add(new TextComponent("§6Some copies are in your other decks: Apply cannot move those."));
                    }
                    tooltip.add(new TextComponent(required ? "§6Required. Click to stop requiring it." : "§7Click to require this card in every layout."));
                } else {
                    tooltip.add(new TextComponent(this.problem.slotArcane(slot) ? "Empty arcane slot" : "Empty slot"));
                }
                if (changed) {
                    String was = now[slot] < 0 ? "empty" : this.problem.kindStack(now[slot]).getHoverName().getString();
                    tooltip.add(new TextComponent("§eChange: this slot currently holds " + was));
                }
            }
        }

        // Right-hand side.
        int tableX = x + LEFT_W + 8;
        List<Component> rightTip = this.speedView
            ? this.drawSpeed(pose, font, tableX, width, bottom, mouseX, mouseY)
            : this.decksView
            ? this.drawDecks(pose, font, tableX, width, bottom, mouseX, mouseY)
            : this.statsView
            ? this.drawDeckStats(pose, font, tableX, width, bottom, current, shown)
            : this.drawAttributes(pose, font, tableX, width, bottom, mouseX, mouseY, current, shown);
        if (rightTip != null) {
            tooltip = rightTip;
        }

        // Bottom edge: a hint only, kept clear of the corners where other mods put buttons.
        String hint = this.editKey != null
            ? "Type a number. Enter saves, Esc cancels. An empty cap removes the cap."
            : "Suggestions only. Yellow = slot to change. Click a card to require it. Click a weight or cap to type it. Esc closes.";
        font.draw(pose, font.plainSubstrByWidth(hint, Math.max(0, width - 64)), 32, height - 12, GREY);

        if (tooltip != null) {
            screen.renderComponentTooltip(pose, tooltip, mouseX, mouseY);
        }
    }

    /** Where drawRequired finished, for the grid below it. */
    private int requiredBottom;

    /**
     * The required cards: one icon each with its count, - and + to change it.
     * Returns a tooltip when the mouse is over something, else null.
     */
    private List<Component> drawRequired(PoseStack pose, Font font, int x, int y, int mouseX, int mouseY, View shown) {
        List<Component> tooltip = null;
        int unknown = this.requiredUnknown();
        int missing = this.searched == null ? 0 : Annealer.missingRequired(this.searched, shown.layout);
        String head = "Required cards";
        font.draw(pose, head, x, y, YELLOW);
        int headW = font.width(head);
        if (missing > 0 && shown != this.views.get(0)) {
            font.draw(pose, missing + " did not fit", x + headW + 6, y, RED);
        } else if (unknown > 0) {
            font.draw(pose, unknown + " not found", x + headW + 6, y, ORANGE);
        }
        if (inside(mouseX, mouseY, x, y - 1, LEFT_W, ROW)) {
            tooltip = List.of(new TextComponent("Cards every suggested layout must hold"),
                new TextComponent("§7Alt+click a card in the binder or your inventory,"),
                new TextComponent("§7or click one in the grid below. Then Re-run."),
                new TextComponent("§7Use - and + for more than one copy."),
                new TextComponent("§7\"Did not fit\": no free slot of the right kind (arcane)."),
                new TextComponent("§7\"Not found\": not in a deck, a binder page you have"),
                new TextComponent("§7seen, or your inventory."));
        }
        y += ROW + 1;
        int column = 0;
        boolean any = false;
        for (Map.Entry<String, Integer> entry : RequiredCards.all().entrySet()) {
            int kind = this.problem.kindOf(entry.getKey());
            if (kind < 0) {
                continue;
            }
            any = true;
            int cx = x + column * 42;
            this.mc.getItemRenderer().renderAndDecorateItem(this.problem.kindStack(kind), cx, y);
            final String id = entry.getKey();
            String count = "x" + entry.getValue();
            font.draw(pose, count, cx + 17, y + 1, entry.getValue() > this.problem.available(kind) ? RED : WHITE);
            this.smallButton(pose, cx + 17, y + 9, "-", mouseX, mouseY, () -> this.adjustRequired(id, -1));
            this.smallButton(pose, cx + 28, y + 9, "+", mouseX, mouseY, () -> this.adjustRequired(id, 1));
            if (inside(mouseX, mouseY, cx, y, 16, 16)) {
                List<Component> lines = new ArrayList<>(this.mc.screen == null ? List.of()
                    : this.mc.screen.getTooltipFromItem(this.problem.kindStack(kind)));
                lines.add(new TextComponent("§6Required: " + entry.getValue() + " of " + this.problem.available(kind) + " known"));
                tooltip = lines;
            }
            column++;
            if ((column + 1) * 42 > LEFT_W) {
                column = 0;
                y += CELL + 2;
            }
        }
        if (!any) {
            font.draw(pose, "None. Alt+click cards to add.", x + 2, y, GREY);
            y += ROW;
        } else if (column > 0) {
            y += CELL + 2;
        }

        // A Bounty core's condition: keep enough resource cards (on by default).
        int needed = this.problem.resourceMinimum();
        if (needed > 0) {
            int have = 0;
            int known = 0;
            for (int kind = 0; kind < this.problem.kindCount(); kind++) {
                if (this.problem.isResource(kind)) {
                    known += this.problem.available(kind);
                }
            }
            for (int kind : shown.layout) {
                if (kind >= 0 && this.problem.isResource(kind)) {
                    have++;
                }
            }
            boolean on = this.weights.aimForBounty;
            String label = "Bounty: " + have + "/" + needed + " resource cards";
            font.draw(pose, label, x, y + 1, !on ? GREY : have >= needed ? GREEN : ORANGE);
            int toggleX = x + font.width(label) + 4;
            if (inside(mouseX, mouseY, x, y, LEFT_W, ROW)) {
                List<Component> lines = new ArrayList<>();
                lines.add(new TextComponent("The deck's Bounty core needs at least " + needed + " resource cards"));
                lines.add(new TextComponent(on ? "§7On: every layout keeps that many (any mix), then the"
                    : "§7Off: the search ignores the condition and goes for stats."));
                if (on) {
                    lines.add(new TextComponent("§7search makes the best of the other slots."));
                }
                lines.add(new TextComponent("§7You have " + known + " resource cards known."
                    + (known < needed ? " §6Not enough: it keeps them all." : "")));
                lines.add(new TextComponent("§7Click on/off to switch, then Re-run."));
                tooltip = lines;
            }
            this.button(pose, toggleX, y, 22, on ? "on" : "off", mouseX, mouseY, () -> {
                this.weights.aimForBounty = !this.weights.aimForBounty;
                this.weights.save(this.configFile);
                this.settingsChanged = true;
            });
            y += ROW + 3;
        }
        // Cards inside the player's other decks: off by default, since Apply cannot move them.
        if (this.ownDeckCount() > 1) {
            boolean on = this.weights.useOtherDecks;
            String label = "Cards from my other decks";
            font.draw(pose, label, x, y + 1, on ? WHITE : GREY);
            int toggleX = x + font.width(label) + 4;
            if (inside(mouseX, mouseY, x, y, LEFT_W, ROW)) {
                tooltip = List.of(new TextComponent("Let layouts use the cards in your other decks"),
                    new TextComponent("§7(the equipped one, or decks in your inventory)."),
                    new TextComponent("§7Off by default: Apply cannot take cards out of"),
                    new TextComponent("§7another deck, so you would move them by hand."),
                    new TextComponent("§7Switching reads every deck again."));
            }
            this.button(pose, toggleX, y, 22, on ? "on" : "off", mouseX, mouseY, () -> {
                this.weights.useOtherDecks = !this.weights.useOtherDecks;
                this.weights.save(this.configFile);
                this.start(this.menu);
            });
            y += ROW + 3;
        }
        this.requiredBottom = y;
        return tooltip;
    }

    /** How many of the player's own decks are on offer (binder, equipped, inventory). */
    private int ownDeckCount() {
        int n = 0;
        for (VaultAdapter.DeckChoice choice : this.choices) {
            if (!choice.isPreview() && !choice.isCoreTrial()) {
                n++;
            }
        }
        return n;
    }

    /** The attribute table: name, weight (- typed +), cap (typed), and totals. Returns a tooltip or null. */
    private List<Component> drawAttributes(PoseStack pose, Font font, int tableX, int width, int bottom, int mouseX, int mouseY,
                                           View current, View shown) {
        List<Component> tooltip = null;
        int nameW = Math.max(70, Math.min(150, width - tableX - 8 - 56 - 46 - 100));
        int weightX = tableX + nameW + 4;
        int capX = weightX + 58;
        int valueX = capX + 46;
        int tableY = TOP;
        font.draw(pose, "Attribute", tableX, tableY, YELLOW);
        font.draw(pose, "Weight", weightX + 8, tableY, YELLOW);
        font.draw(pose, "Cap", capX + 2, tableY, YELLOW);
        font.draw(pose, shown == current ? "Current" : "Current > selected", valueX, tableY, YELLOW);
        if (inside(mouseX, mouseY, capX, tableY - 1, 44, ROW)) {
            tooltip = List.of(new TextComponent("The largest total that still counts"),
                new TextComponent("§7Click a row's cap to type one, in the same units"),
                new TextComponent("§7as the totals beside it. Anything above the cap"),
                new TextComponent("§7scores nothing, so the search stops stacking it."),
                new TextComponent("§7Leave it empty for no cap. An orange * means"),
                new TextComponent("§7the selected layout is over the cap."),
                new TextComponent("§7Stats the game limits get a cap by themselves (grey):"),
                new TextComponent("§7the game's limit minus what your gear already gives."),
                new TextComponent("§7A typed cap (white) wins; empty it to go back."));
        }
        int rowsY = tableY + ROW + 1;
        int visible = Math.max(1, (bottom - 2 - rowsY) / ROW);
        this.scroll = Math.max(0, Math.min(this.scroll, Math.max(0, this.attributeOrder.size() - visible)));
        List<String> keys = this.problem.attributeKeys();
        for (int row = 0; row < visible && row + this.scroll < this.attributeOrder.size(); row++) {
            int attribute = this.attributeOrder.get(row + this.scroll);
            String key = keys.get(attribute);
            int ry = rowsY + row * ROW;
            boolean hover = inside(mouseX, mouseY, tableX, ry - 1, width - 8 - tableX, ROW);
            if (hover) {
                GuiComponent.fill(pose, tableX - 2, ry - 1, width - 8, ry + ROW - 1, 0x25FFFFFF);
            }
            double weight = this.weights.get(key);
            font.draw(pose, font.plainSubstrByWidth(pretty(key), nameW), tableX, ry, weight == 0.0 ? GREY : WHITE);

            this.smallButton(pose, weightX, ry - 1, "-", mouseX, mouseY, () -> this.nudge(key, -1));
            boolean editingWeight = key.equals(this.editKey) && !this.editCap;
            this.editableCell(pose, font, weightX + 11, ry, 32, editingWeight, number(weight), weight == 0.0 ? GREY : WHITE,
                () -> this.startEdit(key, false));
            this.smallButton(pose, weightX + 44, ry - 1, "+", mouseX, mouseY, () -> this.nudge(key, 1));

            Double typedCap = this.weights.cap(key);
            AutoCap autoCap = this.autoCaps.get(key);
            Double cap = typedCap != null ? typedCap : autoCap != null ? Double.valueOf(autoCap.left()) : null;
            boolean editingCap = key.equals(this.editKey) && this.editCap;
            this.editableCell(pose, font, capX, ry, 42, editingCap, cap == null ? "-" : number(cap), typedCap != null ? WHITE : GREY,
                () -> this.startEdit(key, true));

            double before = current.totals[attribute];
            double after = shown.totals[attribute];
            boolean over = this.scoring.overCap(attribute, after);
            String values = shown == current ? number(before) : number(before) + " > " + number(after);
            font.draw(pose, values + (over ? "*" : ""), valueX, ry, over ? ORANGE : after > before ? GREEN : after < before ? RED : GREY);

            if (hover && !inside(mouseX, mouseY, weightX, ry - 1, 104, ROW)) {
                tooltip = new ArrayList<>();
                tooltip.add(new TextComponent(pretty(key)));
                tooltip.add(new TextComponent("§8" + key));
                tooltip.add(new TextComponent("§7Current: §f" + current.display.getOrDefault(key, number(before))));
                if (shown != current) {
                    tooltip.add(new TextComponent("§7Selected: §f" + shown.display.getOrDefault(key, number(after))));
                }
                if (cap != null) {
                    tooltip.add(new TextComponent("§7Cap: §f" + number(cap) + (typedCap != null ? " §7(typed by you)" : " §7(automatic)")
                        + (over ? " §6(the selected layout is over it; only " + number(cap) + " counts)" : "")));
                    if (typedCap == null && autoCap != null) {
                        tooltip.add(new TextComponent("§7  The game's limit " + number(autoCap.limit()) + ", minus " + number(autoCap.fromGear())
                            + " from your gear and curios"));
                        tooltip.add(new TextComponent("§7  (your equipped deck's " + number(autoCap.deckShare()) + " is not counted)."));
                    }
                }
                tooltip.add(new TextComponent("§8Score = weight x " + (cap == null ? "total" : "min(total, cap)") + " / "
                    + number(this.problem.norms()[attribute]) + " (the best single card)"));
            }
        }
        if (this.attributeOrder.size() > visible) {
            String more = (this.scroll + 1) + "-" + Math.min(this.attributeOrder.size(), this.scroll + visible)
                + " of " + this.attributeOrder.size() + " (scroll)";
            font.draw(pose, more, width - 8 - font.width(more), DECK_Y, GREY);
        }
        return tooltip;
    }

    /** A number that turns into a text box when clicked. */
    private void editableCell(PoseStack pose, Font font, int x, int y, int w, boolean editing, String text, int colour, Runnable onClick) {
        if (editing) {
            GuiComponent.fill(pose, x, y - 2, x + w, y + 9, 0xFF000000);
            GuiComponent.fill(pose, x, y - 2, x + w, y - 1, 0xFF7C6FB0);
            GuiComponent.fill(pose, x, y + 8, x + w, y + 9, 0xFF7C6FB0);
            String shown = this.editText + ((System.currentTimeMillis() / 500) % 2 == 0 ? "_" : "");
            font.draw(pose, font.plainSubstrByWidth(shown, w - 2), x + 2, y, WHITE);
        } else {
            font.draw(pose, text, x + (w - font.width(text)) / 2.0F, y, colour);
            this.regions.add(new Region(x, y - 1, w, ROW, onClick));
        }
    }

    /**
     * Every deck with its search results and timings: the best score found, the
     * gain over your equipped deck as it is now, and how long each search took.
     * A ~ marks a rough number from the quick pass. Click a deck to open it.
     */
    private List<Component> drawDecks(PoseStack pose, Font font, int tableX, int width, int bottom, int mouseX, int mouseY) {
        List<Component> tooltip = null;
        SearchQueue queue = this.queue;
        List<SearchQueue.Deck> decks = queue.decks();

        // The equipped deck as it is now is what every deck is compared with (else your first own deck).
        SearchQueue.Deck reference = null;
        for (SearchQueue.Deck deck : decks) {
            if (deck.captured() && deck.own()) {
                if (reference == null) {
                    reference = deck;
                }
                if (deck.choice.label().startsWith("Equipped")) {
                    reference = deck;
                    break;
                }
            }
        }
        double referenceScore = reference == null ? 0.0 : reference.currentScore;

        font.draw(pose, "All decks", tableX, TOP, YELLOW);
        String quick = "Quick pass " + queue.quickDoneCount() + "/" + decks.size() + (queue.quickPassDone() ? " in " : ", ")
            + seconds(queue.quickPassNanos()) + (queue.quickPassDone() ? "" : " so far");
        String full = "Your decks in full " + queue.ownFullDoneCount() + "/" + queue.ownCount();
        String threads = queue.threadCount() + (queue.threadCount() == 1 ? " thread, " : " threads, ") + queue.runCount() + " runs per full search";
        String read = "Read " + queue.capturedCount() + "/" + decks.size() + " (" + seconds(queue.captureNanos()) + ")";
        font.draw(pose, font.plainSubstrByWidth(read + "  ·  " + quick + "  ·  " + full + "  ·  " + threads, width - 8 - tableX - 54),
            tableX + 54, TOP, GREY);

        int nameW = Math.max(80, width - 8 - tableX - 5 * 52);
        int bestX = tableX + nameW + 4;
        int gainX = bestX + 52;
        int agreeX = gainX + 52;
        int quickX = agreeX + 52;
        int fullX = quickX + 52;
        int headY = TOP + ROW + 1;
        font.draw(pose, "Deck", tableX, headY, YELLOW);
        font.draw(pose, "Best", bestX, headY, YELLOW);
        font.draw(pose, "vs yours", gainX, headY, YELLOW);
        font.draw(pose, "Agreed", agreeX, headY, YELLOW);
        font.draw(pose, "Quick", quickX, headY, YELLOW);
        font.draw(pose, "Full", fullX, headY, YELLOW);
        if (inside(mouseX, mouseY, gainX, headY - 1, 52, ROW)) {
            tooltip = List.of(new TextComponent("Best score found minus your deck's score as it is"),
                new TextComponent("§7Compared with " + (reference == null ? "nothing yet" : reference.choice.label())));
        } else if (inside(mouseX, mouseY, agreeX, headY - 1, 52, ROW)) {
            tooltip = List.of(new TextComponent("Runs of the full search that ended on the best score"),
                new TextComponent("§7Most runs agreeing: the best is very likely as good"),
                new TextComponent("§7as it gets. Scattered: longer runs might find better."));
        } else if (inside(mouseX, mouseY, quickX, headY - 1, 104, ROW)) {
            tooltip = List.of(new TextComponent("How long each search took"),
                new TextComponent("§7Quick: one short run, for every deck."),
                new TextComponent("§7Full: every run, split over the threads. Your own"),
                new TextComponent("§7decks get one by themselves; others when opened."));
        }

        int rowsY = headY + ROW + 1;
        int visible = Math.max(1, (bottom - 2 - rowsY) / ROW);
        this.scroll = Math.max(0, Math.min(this.scroll, Math.max(0, decks.size() - visible)));
        for (int row = 0; row < visible && row + this.scroll < decks.size(); row++) {
            SearchQueue.Deck deck = decks.get(row + this.scroll);
            int ry = rowsY + row * ROW;
            boolean hover = inside(mouseX, mouseY, tableX, ry - 1, width - 8 - tableX, ROW);
            if (deck.index == this.choice || hover) {
                GuiComponent.fill(pose, tableX - 2, ry - 1, width - 8, ry + ROW - 1, deck.index == this.choice ? 0x50FFFFFF : 0x25FFFFFF);
            }
            int colour = deck.choice.isPreview() ? 0x9FD0FF : deck.choice.isCoreTrial() ? TRIAL : WHITE;
            this.renderItem(deck.choice.icon(), tableX, ry - 1, 0.625F);
            font.draw(pose, font.plainSubstrByWidth(deck.choice.label(), nameW - 12), tableX + 12, ry, colour);

            List<Annealer.Result> results = deck.best();
            if (deck.captureError != null) {
                font.draw(pose, "could not read", bestX, ry, RED);
            } else if (results != null && deck.captured()) {
                double best = deck.currentMeetsTargets || results.isEmpty() ? deck.currentScore : Double.NEGATIVE_INFINITY;
                if (!results.isEmpty()) {
                    best = Math.max(best, results.get(0).score());
                }
                boolean isRough = deck.full == null;
                font.draw(pose, (isRough ? "~" : "") + number(best), bestX, ry, isRough ? GREY : WHITE);
                double gain = best - referenceScore;
                String gainText = (gain >= 0 ? "+" : "") + number(gain);
                font.draw(pose, (isRough ? "~" : "") + gainText, gainX, ry,
                    gain > Shortlist.EPSILON ? (isRough ? 0x60A060 : GREEN) : gain < -Shortlist.EPSILON ? (isRough ? 0xA06060 : RED) : GREY);
            } else {
                font.draw(pose, deck.captured() ? "..." : "reading", bestX, ry, GREY);
            }
            if (deck.full != null && deck.fullRuns > 0) {
                font.draw(pose, deck.fullAgree + "/" + deck.fullRuns, agreeX, ry, GREY);
            }
            if (deck.quick != null) {
                font.draw(pose, millis(deck.quickNanos), quickX, ry, GREY);
            }
            if (deck.full != null) {
                font.draw(pose, seconds(deck.fullNanos), fullX, ry, GREY);
            } else if (deck.fullRunning()) {
                font.draw(pose, (int) (deck.fullProgress() * 100) + "%", fullX, ry, 0x9F8FE0);
            }
            // V: this deck is searched with Vault's own scoring, not the fast scorer.
            boolean onVault = deck.captured() && (deck.fast == null || deck.fastState == SearchQueue.FAST_FAILED);
            if (onVault) {
                font.draw(pose, "V", width - 8 - font.width("V"), ry, ORANGE);
                if (inside(mouseX, mouseY, width - 8 - font.width("V") - 2, ry - 1, font.width("V") + 4, ROW)) {
                    tooltip = List.of(new TextComponent("Searched with Vault's own scoring"),
                        new TextComponent("§7Not the fast scorer: " + deck.fastWhy));
                }
            }
            final int index = deck.index;
            this.regions.add(new Region(tableX, ry - 1, width - 8 - tableX, ROW, () -> this.open(index)));
        }
        if (decks.size() > visible) {
            String more = (this.scroll + 1) + "-" + Math.min(decks.size(), this.scroll + visible) + " of " + decks.size() + " (scroll)";
            font.draw(pose, more, width - 8 - font.width(more), DECK_Y, GREY);
        }
        return tooltip;
    }

    private static String millis(long nanos) {
        return Math.round(nanos / 1.0e6) + " ms";
    }

    /**
     * The dev speed tests: a Run/Stop button, how far the test has got, and
     * one row per deck type timed. Returns a tooltip or null.
     */
    private List<Component> drawSpeed(PoseStack pose, Font font, int tableX, int width, int bottom, int mouseX, int mouseY) {
        List<Component> tooltip = null;
        SpeedTest test = SpeedTest.last();
        boolean running = test != null && test.isRunning();
        String title = "Speed tests (dev)";
        font.draw(pose, title, tableX, TOP, YELLOW);
        int buttonX = tableX + font.width(title) + 8;
        if (inside(mouseX, mouseY, buttonX, TOP - 3, 40, 14)) {
            tooltip = running
                ? List.of(new TextComponent("Stop the test"),
                    new TextComponent("§7The deck it is on is not written. Decks done stay in the file."))
                : List.of(new TextComponent("Time a full search of every deck in the set"),
                    new TextComponent("§7Pick the set with the Set button. One deck at a time, on one thread,"),
                    new TextComponent("§7with the same runs and steps as a full search and a fixed seed."),
                    new TextComponent("§7This panel stops searching while it runs, and carries on after."),
                    new TextComponent("§7Closing this panel stops it."),
                    new TextComponent("§7Each deck runs every variant back to back (the baseline, then"),
                    new TextComponent("§7each idea), each adding a line to config/" + SpeedTest.FILE_NAME + "."));
        }
        this.button(pose, buttonX, TOP - 3, 40, running ? "Stop" : "Run", mouseX, mouseY, () -> {
            if (SpeedTest.running()) {
                SpeedTest.stop();
            } else {
                String why = SpeedTest.start(this.queue, this.weights,
                    VaultAdapter.statCores(this.mc.player, ClientHooks.chestCores(this.menu)));
                if (why != null) {
                    this.notice = why;
                    this.noticeGood = false;
                }
            }
            this.scroll = 0;
        });
        int cardsX = buttonX + 44;
        if (inside(mouseX, mouseY, cardsX, TOP - 3, 44, 14)) {
            tooltip = List.of(new TextComponent("Sort the cards and cores by what their value depends on"),
                new TextComponent("§7Fixed: the same anywhere. Count: how many matching cards the whole deck"),
                new TextComponent("§7holds. Neighbour: matching cards around it (row, column, and so on)."),
                new TextComponent("§7Vault-only: Greed, or something we cannot read. No stats: resource cards."),
                new TextComponent("§7Cores: your decks' and the core trials', by what sets their value."),
                new TextComponent("§7One line each to config/" + CardReport.FILE_NAME + " and " + CardReport.CORES_FILE_NAME + "."));
        }
        this.button(pose, cardsX, TOP - 3, 44, "Cards", mouseX, mouseY, () -> {
            String why = CardReport.make(this.queue);
            if (why != null) {
                this.notice = why;
                this.noticeGood = false;
            }
        });

        int setX = cardsX + 48;
        String setLabel = "Set: " + SpeedTest.deckSet().label;
        int setW = font.width(setLabel) + 12;
        if (inside(mouseX, mouseY, setX, TOP - 3, setW, 14)) {
            tooltip = List.of(new TextComponent("Which decks Run times"),
                new TextComponent("§7Deck types: an empty deck of each type, no cores (what Best shows);"),
                new TextComponent("§7the baseline and each idea."),
                new TextComponent("§7Types + cores: each deck type that takes cores, every socket filled"),
                new TextComponent("§7from your stat cores (count cores first); the baseline only."),
                new TextComponent("§7Click to switch. Not while a test runs."));
        }
        this.button(pose, setX, TOP - 3, setW, setLabel, mouseX, mouseY, SpeedTest::nextDeckSet);

        int statusY = TOP + ROW + 3;
        CardReport cards = CardReport.last();
        if (cards != null) {
            StringBuilder line = new StringBuilder("Cards " + cards.cards() + ":");
            for (String shape : CardReport.SHAPES) {
                int[] total = cards.total(shape);
                line.append("  ").append(shape).append(" ").append(total[0]).append(" (").append(total[1]).append(")");
            }
            font.draw(pose, font.plainSubstrByWidth(line.toString(), width - 8 - tableX), tableX, statusY, WHITE);
            if (inside(mouseX, mouseY, tableX, statusY - 1, width - 8 - tableX, ROW)) {
                tooltip = List.of(new TextComponent("Different cards, with the copies in brackets"),
                    new TextComponent("§7Fixed and count cards are plain maths; neighbour cards need the"),
                    new TextComponent("§7cards around them; Vault-only cards need Vault's own scoring."),
                    new TextComponent("§7Each card is in config/" + CardReport.FILE_NAME + "."));
            }
            statusY += ROW;
            StringBuilder coreLine = new StringBuilder("Cores " + cards.coreCount() + ":");
            for (String shape : CardReport.CORE_SHAPES) {
                coreLine.append("  ").append(shape).append(" ").append(cards.coreTotal(shape));
            }
            font.draw(pose, font.plainSubstrByWidth(coreLine.toString(), width - 8 - tableX), tableX, statusY, WHITE);
            if (inside(mouseX, mouseY, tableX, statusY - 1, width - 8 - tableX, ROW)) {
                tooltip = List.of(new TextComponent("Different cores in your decks and the core trials"),
                    new TextComponent("§7Per card: the same for a card wherever it sits. Count: set by the"),
                    new TextComponent("§7whole deck (colours, non-foil cards). Slot: the slots it picked"),
                    new TextComponent("§7(Empyreal). Resource: resource cards only."),
                    new TextComponent("§7Each core is in config/" + CardReport.CORES_FILE_NAME + "."));
            }
            statusY += ROW;
            if (cards.error() != null) {
                font.draw(pose, font.plainSubstrByWidth(cards.error(), width - 8 - tableX), tableX, statusY, RED);
                statusY += ROW;
            }
        }
        if (test == null) {
            font.draw(pose, font.plainSubstrByWidth("Not run yet. Times are for one thread: Best splits each search over its threads.",
                width - 8 - tableX), tableX, statusY, GREY);
            return tooltip;
        }
        String status = test.status() + "  ·  " + seconds(test.nanos())
            + (!running && !test.rows().isEmpty() ? "  ·  added to config/" + SpeedTest.FILE_NAME : "");
        font.draw(pose, font.plainSubstrByWidth(status, width - 8 - tableX), tableX, statusY, running ? 0x9F8FE0 : GREY);
        if (test.error() != null) {
            statusY += ROW;
            font.draw(pose, font.plainSubstrByWidth(test.error(), width - 8 - tableX), tableX, statusY, RED);
        }

        int colW = 42;
        int nameW = Math.max(60, width - 8 - tableX - 8 * colW);
        int[] colX = new int[8];
        for (int i = 0; i < colX.length; i++) {
            colX[i] = tableX + nameW + i * colW;
        }
        String[] heads = {"Time", "Calls", "µs/call", "Vault", "Known", "Score", "Agreed", "vs base"};
        String[][] tips = {
            {"The whole search of this deck: every run, one after another", "§7Best splits the runs over its threads, so it finishes sooner."},
            {"Layouts scored", "§7Every step of every run, the clean-up and the merge."},
            {"Average time to score one layout", "§7Vault's own deck scoring plus our weights and caps;", "§7with a cache, its lookups too."},
            {"Share of the time spent scoring layouts", "§7The rest is the search itself. High means faster scoring", "§7is what would speed the search up."},
            {"Best known score for this deck", "§7The highest any run has found for it with the same settings", "§7(weights, caps and cards), in the file or this test."},
            {"Best layout's score (always Vault's)", "§7Green: as good as the best known. Orange: below it.", "§7Red: a variant found less than the baseline did on that deck."},
            {"Runs that ended on the best score", "§7Most agreeing: the best is very likely as good as it gets."},
            {"Time compared with the baseline on the same deck", "§7Below 1 is faster. Each deck runs every variant back to back."}};
        int headY = statusY + ROW + 2;
        font.draw(pose, "Deck", tableX, headY, YELLOW);
        for (int i = 0; i < heads.length; i++) {
            font.draw(pose, heads[i], colX[i], headY, YELLOW);
            if (inside(mouseX, mouseY, colX[i], headY - 1, colW, ROW)) {
                List<Component> lines = new ArrayList<>();
                for (String line : tips[i]) {
                    lines.add(new TextComponent(line));
                }
                tooltip = lines;
            }
        }

        List<SpeedTest.Row> rows = test.rows();
        List<vhdeckopt.search.SpeedRun.Variant> variants = test.variants();
        int rowsY = headY + ROW + 1;
        // The last lines are the totals, one per variant.
        int visible = Math.max(1, (bottom - 2 - rowsY) / ROW - variants.size());
        this.scroll = Math.max(0, Math.min(this.scroll, Math.max(0, rows.size() - visible)));
        int ry = rowsY;
        for (int i = 0; i < visible && i + this.scroll < rows.size(); i++, ry += ROW) {
            SpeedTest.Row row = rows.get(i + this.scroll);
            vhdeckopt.search.SpeedRun.Stats stats = row.stats();
            boolean base = row.variant() == vhdeckopt.search.SpeedRun.Variant.BASELINE;
            SpeedTest.Row baseRow = null;
            for (SpeedTest.Row other : rows) {
                if (other.deck().equals(row.deck()) && other.variant() == vhdeckopt.search.SpeedRun.Variant.BASELINE
                    && other.stats() != null) {
                    baseRow = other;
                }
            }
            double known = test.known(row);
            if (inside(mouseX, mouseY, tableX, ry - 1, width - 8 - tableX, ROW)) {
                GuiComponent.fill(pose, tableX - 2, ry - 1, width - 8, ry + ROW - 1, 0x25FFFFFF);
                if (tooltip == null) {
                    List<Component> lines = new ArrayList<>();
                    lines.add(new TextComponent(row.deck() + " (" + row.variant().id() + ")"));
                    lines.add(new TextComponent("§7" + row.slots() + " slots, " + row.cards() + " cards (" + row.kinds() + " different), "
                        + row.attributes() + " stats; settings " + row.settings()));
                    if (stats != null) {
                        lines.add(new TextComponent("§7" + stats.runs() + " runs, " + stats.scoreCalls() + " layouts scored, "
                            + stats.distinct() + " of them different, " + stats.vaultCalls() + " scored by Vault"));
                    }
                    if (!row.note().isEmpty()) {
                        lines.add(new TextComponent((stats == null ? "§c" : "§7") + row.note()));
                    }
                    tooltip = lines;
                }
            }
            String name = base ? row.deck() : "   " + row.variant().id();
            font.draw(pose, font.plainSubstrByWidth(name, nameW - 4), tableX, ry, base ? 0x9FD0FF : GREY);
            if (stats == null) {
                font.draw(pose, font.plainSubstrByWidth(row.note(), width - 8 - colX[0]), colX[0], ry, ORANGE);
                continue;
            }
            this.speedCells(pose, font, colX, ry, stats.wallNanos(), stats.scoreCalls(), stats.scoreNanos(), stats.distinct(), WHITE);
            if (!Double.isNaN(known)) {
                font.draw(pose, number(known), colX[4], ry, GREY);
            }
            boolean belowBase = baseRow != null && !base && stats.bestScore() < baseRow.stats().bestScore() - 1.0e-6;
            boolean atKnown = Double.isNaN(known) || stats.bestScore() >= known - 1.0e-6;
            font.draw(pose, number(stats.bestScore()), colX[5], ry, belowBase ? RED : atKnown ? GREEN : ORANGE);
            font.draw(pose, stats.agree() + "/" + stats.runs(), colX[6], ry, GREY);
            if (!base && baseRow != null) {
                this.versusBase(pose, font, colX[7], ry, stats.wallNanos(), baseRow.stats().wallNanos());
            }
        }
        if (!rows.isEmpty()) {
            ry = rowsY + Math.min(visible, rows.size()) * ROW + 1;
            GuiComponent.fill(pose, tableX, ry - 2, width - 8, ry - 1, 0xFF4A4A58);
            long baseWall = 0;
            for (vhdeckopt.search.SpeedRun.Variant variant : variants) {
                long wall = 0;
                long calls = 0;
                long scoreNanos = 0;
                long distinct = 0;
                int decks = 0;
                for (SpeedTest.Row row : rows) {
                    if (row.variant() == variant && row.stats() != null) {
                        wall += row.stats().wallNanos();
                        calls += row.stats().scoreCalls();
                        scoreNanos += row.stats().scoreNanos();
                        distinct += row.stats().distinct();
                        decks++;
                    }
                }
                if (decks == 0) {
                    continue;
                }
                boolean base = variant == vhdeckopt.search.SpeedRun.Variant.BASELINE;
                if (base) {
                    baseWall = wall;
                }
                font.draw(pose, font.plainSubstrByWidth("All " + decks + " · " + variant.id(), nameW - 4), tableX, ry, YELLOW);
                this.speedCells(pose, font, colX, ry, wall, calls, scoreNanos, distinct, YELLOW);
                if (!base && baseWall > 0) {
                    // Only decks both have finished count: a stopped test may leave the last deck without its variant.
                    long sameDecks = 0;
                    for (SpeedTest.Row row : rows) {
                        if (row.variant() == vhdeckopt.search.SpeedRun.Variant.BASELINE && row.stats() != null) {
                            for (SpeedTest.Row other : rows) {
                                if (other.variant() == variant && other.deck().equals(row.deck()) && other.stats() != null) {
                                    sameDecks += row.stats().wallNanos();
                                }
                            }
                        }
                    }
                    this.versusBase(pose, font, colX[7], ry, wall, sameDecks);
                }
                ry += ROW;
            }
        }
        if (rows.size() > visible) {
            String more = (this.scroll + 1) + "-" + Math.min(rows.size(), this.scroll + visible) + " of " + rows.size() + " (scroll)";
            font.draw(pose, more, width - 8 - font.width(more), DECK_Y, GREY);
        }
        return tooltip;
    }

    /** A variant's time as a share of the baseline's: green when faster, red when slower. */
    private void versusBase(PoseStack pose, Font font, int x, int y, long wall, long baseWall) {
        if (baseWall <= 0) {
            return;
        }
        double ratio = (double) wall / baseWall;
        font.draw(pose, String.format(Locale.ROOT, "%.2f×", ratio), x, y, ratio < 0.98 ? GREEN : ratio > 1.02 ? RED : GREY);
    }

    /** Time, calls, µs per call and the share of time spent scoring, for one speed-test row (or the total). */
    private void speedCells(PoseStack pose, Font font, int[] colX, int y, long wall, long calls, long scoreNanos, long distinct, int colour) {
        font.draw(pose, String.format(Locale.ROOT, "%.1f s", wall / 1.0e9), colX[0], y, colour);
        font.draw(pose, calls >= 10_000 ? (calls / 1000) + "k" : String.valueOf(calls), colX[1], y, colour);
        font.draw(pose, calls == 0 ? "-" : String.format(Locale.ROOT, "%.1f", scoreNanos / 1000.0 / calls), colX[2], y, colour);
        font.draw(pose, wall == 0 ? "-" : Math.round(100.0 * Math.min(1.0, (double) scoreNanos / wall)) + "%", colX[3], y, colour);
    }

    private static String seconds(long nanos) {
        return String.format(Locale.ROOT, "%.2f s", nanos / 1.0e9);
    }

    /**
     * The deck's own tooltip text for the current deck and the selected layout,
     * side by side, as the game writes it. Returns a tooltip or null.
     */
    private List<Component> drawDeckStats(PoseStack pose, Font font, int tableX, int width, int bottom, View current, View shown) {
        int columnW = Math.max(60, (width - 8 - tableX - 8) / 2);
        int rightX = tableX + columnW + 8;
        font.draw(pose, this.problem.choice().isPreview() ? "Empty deck" : "Current deck", tableX, TOP, YELLOW);
        font.draw(pose, shown == current ? "(select a layout)" : "Layout #" + this.selected, rightX, TOP, YELLOW);
        List<FormattedCharSequence> left = wrap(font, current.deckText, columnW);
        List<FormattedCharSequence> right = shown == current ? List.of() : wrap(font, shown.deckText, columnW);
        int rowsY = TOP + ROW + 1;
        int visible = Math.max(1, (bottom - 2 - rowsY) / TEXT_ROW);
        int lines = Math.max(left.size(), right.size());
        this.scroll = Math.max(0, Math.min(this.scroll, Math.max(0, lines - visible)));
        for (int row = 0; row < visible; row++) {
            int line = row + this.scroll;
            int ry = rowsY + row * TEXT_ROW;
            if (line < left.size()) {
                font.draw(pose, left.get(line), tableX, ry, WHITE);
            }
            if (line < right.size()) {
                font.draw(pose, right.get(line), rightX, ry, WHITE);
            }
        }
        if (lines > visible) {
            String more = (this.scroll + 1) + "-" + Math.min(lines, this.scroll + visible) + " of " + lines + " lines (scroll)";
            font.draw(pose, more, width - 8 - font.width(more), DECK_Y, GREY);
        }
        return null;
    }

    private static List<FormattedCharSequence> wrap(Font font, List<Component> text, int width) {
        List<FormattedCharSequence> out = new ArrayList<>();
        for (Component line : text) {
            out.addAll(font.split(line, width));
        }
        return out;
    }

    private int button(PoseStack pose, int x, int y, int w, String label, int mouseX, int mouseY, Runnable action) {
        boolean hover = inside(mouseX, mouseY, x, y, w, 14);
        GuiComponent.fill(pose, x, y, x + w, y + 14, 0xFF000000);
        GuiComponent.fill(pose, x + 1, y + 1, x + w - 1, y + 13, hover ? 0xFF7C6FB0 : 0xFF4A4A58);
        this.mc.font.draw(pose, label, x + (w - this.mc.font.width(label)) / 2.0F, y + 3, WHITE);
        this.regions.add(new Region(x, y, w, 14, action));
        return w;
    }

    private void smallButton(PoseStack pose, int x, int y, String label, int mouseX, int mouseY, Runnable action) {
        boolean hover = inside(mouseX, mouseY, x, y, 10, 10);
        GuiComponent.fill(pose, x, y, x + 10, y + 10, hover ? 0xFF7C6FB0 : 0xFF4A4A58);
        this.mc.font.draw(pose, label, x + (10 - this.mc.font.width(label)) / 2.0F, y + 1, WHITE);
        this.regions.add(new Region(x, y, 10, 10, action));
    }

    private static boolean inside(double mouseX, double mouseY, int x, int y, int w, int h) {
        return mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
    }

    /** "the_vault:attack_damage" becomes "Attack Damage". */
    static String pretty(String key) {
        String path = key.substring(key.indexOf(':') + 1).replace('_', ' ').replace('/', ' ');
        StringBuilder out = new StringBuilder();
        for (String word : path.split(" ")) {
            if (!word.isEmpty()) {
                out.append(out.length() > 0 ? " " : "").append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
            }
        }
        return out.toString();
    }

    static String number(double value) {
        double size = Math.abs(value);
        String text = size >= 100.0 ? String.format(Locale.ROOT, "%.0f", value)
            : size >= 10.0 ? String.format(Locale.ROOT, "%.1f", value)
            : String.format(Locale.ROOT, "%.3f", value);
        if (text.contains(".")) {
            text = text.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return text.equals("-0") ? "0" : text;
    }

    /** Draws an item icon shrunk by scale (a 16-pixel item at 0.625 is 10 pixels, one text row). */
    private void renderItem(ItemStack stack, int x, int y, float scale) {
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
