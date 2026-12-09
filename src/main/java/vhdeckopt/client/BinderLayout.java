package vhdeckopt.client;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiComponent;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

/**
 * Where everything goes on the Card Binder screen: Vault's binder is slid to
 * the bottom-right corner, above the row JEI keeps its two buttons in, which
 * leaves a column on the left (Best, later Betterer), a strip above the
 * binder (stats, layouts, status) and room to the left of Vault's deck area
 * for our preview of a deck.
 *
 * Every position here is measured from the binder's corner point (its
 * leftPos and topPos), never from Vault's deck area, which changes size with
 * the deck in the slot and is gone when the slot is empty. Vault lays out
 * every part of its screen from that corner point too (CardBinderScreen's
 * own numbers, relative to it):
 *
 * - page tabs: 18 above it
 * - binder storage: 50 to 226 across, 0 to 114 down
 * - player inventory: 50 to 226 across, 115 to 205 down
 * - deck stats box (shown with a deck in the slot): -127 to 49 across, 115 to 205 down
 * - deck area: up to 176 wide, ending at 49 across and 114 down, growing up and left
 * - the binder's deck slot: 221 to 251 across
 *
 * Our preview marker and Your decks sit at 228 to 250 across (above and
 * under the deck slot), and the Active toggle at 254 to 268, so the group
 * ends at 271.
 */
final class BinderLayout {
    /** Vault's extent, from the corner point. */
    static final int VAULT_TOP = -18;
    static final int VAULT_BOTTOM = 205;
    static final int VAULT_RIGHT = 271;
    static final int STATS_LEFT = -127;
    static final int STATS_RIGHT = 49;
    static final int STATS_TOP = 115;

    /** Our preview: a copy of Vault's deck area and stats box, to their left. */
    static final int GAP = 4;
    static final int PREVIEW_W = STATS_RIGHT - STATS_LEFT;
    static final int PREVIEW_LEFT = STATS_LEFT - GAP - PREVIEW_W;
    static final int PREVIEW_RIGHT = STATS_LEFT - GAP;
    /**
     * The bottom of the strip above (stats, layouts), one line for all three
     * boxes: one unit above the binder's selected page tab, the highest thing in
     * the row (measured in game at about 17 above the corner point; the tallest
     * deck's frame starts lower, at 7 above).
     */
    static final int STRIP_BOTTOM = -18;
    /** The name line under both stats boxes. */
    static final int NAME_TOP = VAULT_BOTTOM + 2;
    static final int NAME_H = 14;
    static final int GROUP_BOTTOM = NAME_TOP + NAME_H;

    /**
     * The preview's tab: the preview tray's top-left corner raised like a folder
     * tab, where no deck has cards (the 6-tall decks are at most 7 wide, the
     * 9-wide at most 5 tall, so the first two cells of the top row are always
     * free). It holds the preview marker in a sunken socket. Clear of the strip
     * above (1 unit), of a 7-wide deck's frame to its right (3) and of a 9 by 5
     * deck's frame under the socket (1).
     */
    static final int TAB_LEFT = PREVIEW_LEFT - 1;
    static final int TAB_RIGHT = -274;
    static final int TAB_TOP = -17;
    /** The preview marker, in the tab's socket. */
    static final int MARKER_X = -301;
    static final int MARKER_Y = -13;
    static final int MARKER_SIZE = 22;
    /**
     * Your decks, under the binder's deck slot and on down beside the inventory:
     * the slot's deck, then Curio, then Inventory, each with a label under it.
     */
    static final int DECKS_X = 228;
    static final int SLOT_Y = 44;
    static final int CURIO_Y = 84;
    static final int INVENTORY_Y = 124;
    /** The Active toggle, a tall button in the margin right of Your decks. */
    static final int TOGGLE_X = 254;
    static final int TOGGLE_W = 14;
    static final int TOGGLE_TOP = 13;
    static final int TOGGLE_BOTTOM = VAULT_BOTTOM;
    static final int DECK_SQUARE = 22;
    /** Vault's deck area and stats box, which a picked Curio or inventory deck is drawn over. */
    static final int COVER_TOP = VAULT_TOP;
    static final int DECK_BOTTOM = STATS_TOP - 1;

    /** The bottom row, kept clear: JEI's buttons sit in its corners. */
    static final int JEI_ROW = 28;
    /** Room left clear at each end of that row for JEI's button. */
    static final int JEI_CLEAR = 30;
    /** The old panel's button ("All decks (dev)"), at the right end of that row. */
    static final int DEV_W = 90;
    static final int DEV_H = 18;
    static final int MARGIN = 4;

    static final int GOLD = 0xFFF5C23C;
    /** The Active deck's colour, by where it is: the binder slot, your Curio slot, your inventory. */
    static final int CYAN = 0xFF5BC8E8;
    static final int MAGENTA = 0xFFD45AD8;
    static final int PINK = 0xFFFF6B9A;
    private static final int PANEL = 0xE0101018;
    private static final int EDGE = 0xFF3A3B46;
    private static final int GREY = 0xFF9A9AA2;

    /** The binder screen we slid, if it is still open. */
    private static AbstractContainerScreen<?> placed;
    /** The binder screen in blind-o mode (GUI scale 4, none of ours but Kenny), if it is still open. */
    private static AbstractContainerScreen<?> placedBlind;
    /** Blind-o mode: Vault's binder alone at GUI scale 4. */
    static final int BLIND_SCALE = 4;
    /** Vault's own right edge (its deck slot), without our column and toggle. */
    private static final int VAULT_OWN_RIGHT = 255;

    private BinderLayout() {
    }

    /** A box of ours on the screen, in screen coordinates; drawn ones get a panel, the rest are only kept clear of clicks. */
    record Box(int x, int y, int w, int h, String title, String note, int colour, boolean drawn) {
        boolean contains(double mouseX, double mouseY) {
            return mouseX >= this.x && mouseX < this.x + this.w && mouseY >= this.y && mouseY < this.y + this.h;
        }
    }

    /**
     * Slides the binder screen to the bottom-right corner. Called each time
     * Vault builds the screen (opening it, resizing the window), since that
     * puts the binder back in the middle. On a screen too small for our
     * layout the binder stays where Vault puts it.
     */
    static void place(AbstractContainerScreen<?> screen) {
        placedBlind = null;
        if (ClientHooks.blind()) {
            // Blind-o mode: Vault's binder alone at GUI scale 4, in the bottom-right corner when it
            // fits there (else where Vault puts it).
            placed = null;
            placedBlind = screen;
            int left = screen.width - MARGIN - VAULT_OWN_RIGHT;
            int top = screen.height - JEI_ROW - GROUP_BOTTOM;
            if (fitsBlind(screen.width, screen.height) && moveTo(screen, left, top)
                && screen instanceof iskallia.vault.client.gui.framework.screen.AbstractElementContainerScreen<?> elements) {
                elements.requestLayout();
            }
            return;
        }
        int left = screen.width - MARGIN - VAULT_RIGHT;
        int top = screen.height - JEI_ROW - GROUP_BOTTOM;
        // Written for GUI scale 3 (see ClientHooks.forceScale): at any other scale, the old button only.
        if (!fits(screen.width, screen.height)
            || net.minecraft.client.Minecraft.getInstance().getWindow().getGuiScale() != BINDER_SCALE) {
            placed = null;
            return;
        }
        if (!moveTo(screen, left, top)) {
            placed = null;
            return;
        }
        if (screen instanceof iskallia.vault.client.gui.framework.screen.AbstractElementContainerScreen<?> elements) {
            elements.requestLayout();
        }
        placed = screen;
    }

    /**
     * Sets the screen's corner point (vanilla's leftPos and topPos, which have
     * no setter). By their names first; if that fails, by finding the two int
     * fields that hold the current corner point. True when the screen reports
     * the new corner afterwards.
     */
    private static boolean moveTo(AbstractContainerScreen<?> screen, int left, int top) {
        try {
            ObfuscationReflectionHelper.setPrivateValue(AbstractContainerScreen.class, screen, left, "f_97735_");
            ObfuscationReflectionHelper.setPrivateValue(AbstractContainerScreen.class, screen, top, "f_97736_");
        } catch (RuntimeException e) {
            // Not under those names: look for them by value below.
        }
        if (screen.getGuiLeft() == left && screen.getGuiTop() == top) {
            return true;
        }
        try {
            java.lang.reflect.Field leftField = null;
            java.lang.reflect.Field topField = null;
            for (java.lang.reflect.Field field : AbstractContainerScreen.class.getDeclaredFields()) {
                if (field.getType() != int.class || java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.setAccessible(true);
                int value = field.getInt(screen);
                if (value == screen.getGuiLeft() && leftField == null) {
                    leftField = field;
                } else if (value == screen.getGuiTop() && topField == null) {
                    topField = field;
                }
            }
            if (leftField == null || topField == null) {
                return false;
            }
            leftField.setInt(screen, left);
            topField.setInt(screen, top);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
        return screen.getGuiLeft() == left && screen.getGuiTop() == top;
    }

    /** The binder screen has closed. */
    static void forget() {
        placed = null;
        placedBlind = null;
    }

    /** Whether a screen this big (in GUI units) has room for Vault's binder alone, in the corner (blind-o mode). */
    static boolean fitsBlind(int width, int height) {
        int left = width - MARGIN - VAULT_OWN_RIGHT;
        int top = height - JEI_ROW - GROUP_BOTTOM;
        return left + STATS_LEFT >= MARGIN && top + VAULT_TOP >= MARGIN;
    }

    /** Whether this screen is the binder in blind-o mode. */
    static boolean isBlind(AbstractContainerScreen<?> screen) {
        return screen != null && screen == placedBlind;
    }

    /** Kenny's square in the JEI row, left of where the old panel's button is: {x, y, size}. */
    static int[] kenny(AbstractContainerScreen<?> screen) {
        return new int[]{devX(screen) - 4 - DEV_H, devY(screen), DEV_H};
    }

    /** Whether this screen is the binder we slid into the corner. */
    /** The GUI scale everything here is laid out for. */
    static final int BINDER_SCALE = 3;

    /**
     * The narrowest the Best column may be: its rows wrap and it scrolls, and
     * the Betterer tab drops under Best when the two do not fit side by side.
     */
    static final int BEST_MIN = 104;

    /** Whether a screen this big (in GUI units) has room for the whole layout. */
    static boolean fits(int width, int height) {
        int left = width - MARGIN - VAULT_RIGHT;
        int top = height - JEI_ROW - GROUP_BOTTOM;
        return left + PREVIEW_LEFT >= BEST_MIN && top + VAULT_TOP >= 60;
    }

    /** The smallest window, in pixels, the layout fits at BINDER_SCALE: {width, height}. */
    static int[] minimumPixels() {
        int width = BEST_MIN - PREVIEW_LEFT + MARGIN + VAULT_RIGHT;
        int height = 60 - VAULT_TOP + JEI_ROW + GROUP_BOTTOM;
        return new int[]{width * BINDER_SCALE, height * BINDER_SCALE};
    }

    static boolean isPlaced(AbstractContainerScreen<?> screen) {
        return screen != null && screen == placed;
    }

    /** Our boxes on this screen; none unless the binder was slid. */
    static List<Box> boxes(AbstractContainerScreen<?> screen) {
        List<Box> out = new ArrayList<>();
        if (!isPlaced(screen)) {
            return out;
        }
        int left = screen.getGuiLeft();
        int top = screen.getGuiTop();
        int previewX = left + PREVIEW_LEFT;
        int bottom = screen.height - JEI_ROW;
        // The Best column: its content is drawn by BestPanel.
        out.add(new Box(0, 0, previewX - GAP, bottom, null, null, 0xFFFFFFFF, true));
        out.add(new Box(previewX, 0, screen.width - previewX, top + STRIP_BOTTOM,
            null, null, 0xFFFFFFFF, true));
        // The preview and its name line: drawn by BestPanel when a type is previewed, blank otherwise.
        out.add(new Box(previewX, top + VAULT_TOP, PREVIEW_W, VAULT_BOTTOM - VAULT_TOP, null, null, GOLD, false));
        out.add(new Box(previewX, top + NAME_TOP, PREVIEW_W, NAME_H, null, null, GOLD, false));
        // The Active toggle, drawn by BestPanel; kept here so a click on it never reaches Vault
        // (to Vault it is outside its window, where a click drops what the cursor carries).
        out.add(new Box(left + TOGGLE_X, top + TOGGLE_TOP, TOGGLE_W, TOGGLE_BOTTOM - TOGGLE_TOP, null, null, CYAN, false));
        // The Active deck's label line: drawn by BestPanel, in the Active deck's colour.
        out.add(new Box(left + STATS_LEFT, top + NAME_TOP, PREVIEW_W, NAME_H, null, null, CYAN, false));
        return out;
    }

    static int devX(AbstractContainerScreen<?> screen) {
        return screen.width - JEI_CLEAR - DEV_W;
    }

    static int devY(AbstractContainerScreen<?> screen) {
        return screen.height - JEI_ROW + 5;
    }

    /** The right edge of the Best column. */
    static int columnRight(AbstractContainerScreen<?> screen) {
        return screen.getGuiLeft() + PREVIEW_LEFT - GAP;
    }

    static int previewLeft(AbstractContainerScreen<?> screen) {
        return screen.getGuiLeft() + PREVIEW_LEFT;
    }

    static int previewRight(AbstractContainerScreen<?> screen) {
        return screen.getGuiLeft() + PREVIEW_RIGHT;
    }

    /** The top of both stats boxes (Vault's deck area ends just above it). */
    static int statsTop(AbstractContainerScreen<?> screen) {
        return screen.getGuiTop() + STATS_TOP;
    }

    /** The bottom of both stats boxes and of the inventory. */
    static int vaultBottom(AbstractContainerScreen<?> screen) {
        return screen.getGuiTop() + VAULT_BOTTOM;
    }

    static int nameTop(AbstractContainerScreen<?> screen) {
        return screen.getGuiTop() + NAME_TOP;
    }

    /** Whether the mouse is over one of our boxes (Vault must not get that click). */
    static boolean over(AbstractContainerScreen<?> screen, double mouseX, double mouseY) {
        for (Box box : boxes(screen)) {
            if (box.contains(mouseX, mouseY)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Our boxes, empty for now, each with its title. Drawn just after Vault's
     * background, before any part of the binder, so Vault's tooltips are drawn
     * over them and never cut off.
     */
    static void render(PoseStack pose, AbstractContainerScreen<?> screen) {
        Font font = Minecraft.getInstance().font;
        for (Box box : boxes(screen)) {
            if (!box.drawn()) {
                continue;
            }
            int x1 = box.x() + box.w();
            int y1 = box.y() + box.h();
            GuiComponent.fill(pose, box.x(), box.y(), x1, y1, PANEL);
            int edge = box.colour() == 0xFFFFFFFF ? EDGE : box.colour();
            GuiComponent.fill(pose, box.x(), box.y(), x1, box.y() + 1, edge);
            GuiComponent.fill(pose, box.x(), y1 - 1, x1, y1, edge);
            GuiComponent.fill(pose, box.x(), box.y(), box.x() + 1, y1, edge);
            GuiComponent.fill(pose, x1 - 1, box.y(), x1, y1, edge);
            if (box.title() == null) {
                continue;
            }
            if (box.h() < 20) {
                font.draw(pose, font.plainSubstrByWidth(box.title(), box.w() - 8), box.x() + 4, box.y() + 3, box.colour() & 0xFFFFFF);
            } else {
                font.draw(pose, font.plainSubstrByWidth(box.title(), box.w() - 10), box.x() + 5, box.y() + 5, box.colour() & 0xFFFFFF);
                if (box.note() != null) {
                    font.draw(pose, font.plainSubstrByWidth(box.note(), box.w() - 10), box.x() + 5, box.y() + 17, GREY & 0xFFFFFF);
                }
            }
        }
    }
}
