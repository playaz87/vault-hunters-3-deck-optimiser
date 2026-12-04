package vhdeckopt.client;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiComponent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import vhdeckopt.Network;
import vhdeckopt.vault.VaultAdapter;

/**
 * Hooks the Card Binder screen from outside: slides it to the bottom-right
 * corner and draws our boxes around it (see BinderLayout) with the Best column
 * and preview in them (BestPanel), draws one extra button on it that opens
 * the old panel, and, while the
 * optimizer is open, draws that instead of the binder and swallows input. The
 * binder container itself stays open and untouched. Sent to the server: a
 * request for the binder's cards and for the cores in the chest beside it
 * when the optimizer opens (if the server has the mod), and the Apply
 * request, only when the player confirms it.
 */
public final class ClientHooks {
    private static final int BUTTON_X = 227;
    private static final int BUTTON_Y = 41;
    private static final int BUTTON_W = 28;
    private static final int BUTTON_H = 13;
    private static final int KEY_ESCAPE = 256;
    static final int REQUIRED_COLOUR = 0xFFFFC000;

    private static final BinderCache CACHE = new BinderCache();
    private static OptimizerOverlay overlay;
    /** The Best column and preview, always on while the binder is open (and slid into the corner). */
    private static final BestPanel BEST = new BestPanel(CACHE);
    /** Where the mouse was this frame, for drawing our boxes (the background event does not carry it). */
    private static int mouseX;
    private static int mouseY;
    /** True while we draw the binder screen ourselves with the mouse moved away (see onDrawPre). */
    private static boolean redrawing;

    private ClientHooks() {
    }

    private static AbstractContainerScreen<?> binder(Screen screen) {
        return screen instanceof AbstractContainerScreen<?> container && VaultAdapter.isBinder(container.getMenu()) ? container : null;
    }

    private static void closeOverlay() {
        if (overlay != null) {
            overlay.close();
            overlay = null;
            // Back to the binder: Best searches again, with any weights changed in the panel.
            AbstractContainerScreen<?> screen = binder(Minecraft.getInstance().screen);
            if (screen != null && BinderLayout.isPlaced(screen)) {
                BEST.restart();
            }
        }
    }

    @SubscribeEvent
    public static void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        AbstractContainerScreen<?> screen = binder(Minecraft.getInstance().screen);
        if (screen == null) {
            closeOverlay();
            BinderLayout.forget();
            BEST.close();
            return;
        }
        CACHE.observe(screen.getMenu());
        if (overlay != null) {
            overlay.tick();
        } else if (BinderLayout.isPlaced(screen)) {
            BEST.tick();
        }
    }

    static {
        CACHE.onStale(ClientHooks::requestBinder);
    }

    /** Whether the server has a copy of the mod that can send the binder's cards. */
    static boolean serverSendsBinder() {
        Minecraft mc = Minecraft.getInstance();
        return mc.getConnection() != null && Network.BINDER.isRemotePresent(mc.getConnection().getConnection());
    }

    /** Asks the server for every card in the open binder, if it can send them. */
    static void requestBinder() {
        AbstractContainerScreen<?> screen = binder(Minecraft.getInstance().screen);
        if (screen != null && serverSendsBinder()) {
            Network.BINDER.sendToServer(new Network.BinderRequest(screen.getMenu().containerId));
        }
    }

    /** The cores the server found in the first chest beside the open binder, and where; empty when none. */
    private static List<ItemStack> foundCores = List.of();
    private static String chestWhere = "";
    private static int chestFor = -1;

    /** Whether the server has a copy of the mod that can send the cores beside the binder. */
    static boolean serverSendsCores() {
        Minecraft mc = Minecraft.getInstance();
        return mc.getConnection() != null && Network.CORES.isRemotePresent(mc.getConnection().getConnection());
    }

    /** Asks the server for the cores in the first chest beside the open binder, if it can send them. */
    static void requestCores() {
        AbstractContainerScreen<?> screen = binder(Minecraft.getInstance().screen);
        if (screen != null && serverSendsCores()) {
            Network.CORES.sendToServer(new Network.CoresRequest(screen.getMenu().containerId));
        }
    }

    /** The cores found beside this open binder (empty if none, or not yet known). */
    static List<ItemStack> chestCores(AbstractContainerMenu menu) {
        return menu != null && menu.containerId == chestFor ? foundCores : List.of();
    }

    /** Where those cores are, in words ("" if none were found). */
    static String chestWhere(AbstractContainerMenu menu) {
        return menu != null && menu.containerId == chestFor ? chestWhere : "";
    }

    /** Called when the server answers a cores request. */
    public static void chestCores(int containerId, String where, List<ItemStack> cores) {
        AbstractContainerScreen<?> screen = binder(Minecraft.getInstance().screen);
        if (screen == null || screen.getMenu().containerId != containerId) {
            return;
        }
        boolean changed = chestFor != containerId || !where.equals(chestWhere) || cores.size() != foundCores.size();
        foundCores = List.copyOf(cores);
        chestWhere = where;
        chestFor = containerId;
        if (changed && overlay != null) {
            // Read everything again, with the core trials these cores make.
            overlay.start(screen.getMenu());
        } else if (changed) {
            BEST.coresArrived();
        }
    }

    /** Called with each part of the binder's cards the server sends. */
    public static void binderPart(int containerId, int total, List<VaultAdapter.Seen> cards) {
        AbstractContainerScreen<?> screen = binder(Minecraft.getInstance().screen);
        if (screen == null || screen.getMenu().containerId != containerId) {
            return;
        }
        if (CACHE.receive(screen.getMenu(), total, cards)) {
            // The whole binder is in: read everything again with it.
            if (overlay != null) {
                overlay.start(screen.getMenu());
            } else {
                BEST.binderArrived();
            }
        }
    }

    /** Called when the server answers an Apply request. */
    public static void applyResult(boolean applied, String text) {
        if (overlay == null) {
            BEST.applyResult(applied, text);
            return;
        }
        if (overlay != null) {
            overlay.applyResult(applied, text);
        }
    }

    /** Each time Vault builds the binder screen (opening, resizing), slide it to the corner. */
    @SubscribeEvent
    public static void onInit(ScreenEvent.InitScreenEvent.Post event) {
        AbstractContainerScreen<?> screen = binder(event.getScreen());
        if (screen != null) {
            BinderLayout.place(screen);
            if (BinderLayout.isPlaced(screen) && !BEST.isFor(screen.getMenu())) {
                BEST.open(screen.getMenu());
            }
        }
    }

    /** Our boxes go in just after Vault's background, under every part of the binder and its tooltips. */
    @SubscribeEvent
    public static void onBackground(ScreenEvent.BackgroundDrawnEvent event) {
        AbstractContainerScreen<?> screen = binder(event.getScreen());
        if (screen != null && overlay == null) {
            BinderLayout.render(event.getPoseStack(), screen);
            BEST.render(event.getPoseStack(), screen, mouseX, mouseY);
        }
    }

    @SubscribeEvent
    public static void onDrawPre(ScreenEvent.DrawScreenEvent.Pre event) {
        if (redrawing) {
            // Our own redraw with the mouse moved away (below): let it through as it is.
            return;
        }
        mouseX = event.getMouseX();
        mouseY = event.getMouseY();
        AbstractContainerScreen<?> screen = binder(event.getScreen());
        if (screen == null) {
            return;
        }
        if (overlay != null) {
            event.setCanceled(true);
        } else if (BEST.hidesVaultAt(screen, mouseX, mouseY)) {
            // The mouse is over something of ours drawn on top of Vault (a picked deck over its deck
            // area, the list of inventory decks). Draw the screen as if the mouse were elsewhere, so
            // Vault shows no highlight or tooltip under ours and has no slot under the mouse for keys.
            event.setCanceled(true);
            redrawing = true;
            try {
                net.minecraftforge.client.ForgeHooksClient.drawScreen(screen, event.getPoseStack(), -1000, -1000, Minecraft.getInstance().getFrameTime());
            } catch (Throwable t) {
                // Without that hook: draw it ourselves, then our part after it.
                screen.render(event.getPoseStack(), -1000, -1000, Minecraft.getInstance().getFrameTime());
                drawAfterVault(event.getPoseStack(), screen);
            } finally {
                redrawing = false;
            }
        }
    }

    @SubscribeEvent
    public static void onDrawPost(ScreenEvent.DrawScreenEvent.Post event) {
        AbstractContainerScreen<?> screen = binder(event.getScreen());
        if (screen == null) {
            return;
        }
        if (overlay != null) {
            overlay.render(event.getPoseStack(), screen, event.getMouseX(), event.getMouseY());
            return;
        }
        drawAfterVault(event.getPoseStack(), screen);
    }

    /**
     * Ours, drawn after Vault: a picked deck over its deck area and the list of
     * inventory decks, the old panel's button, then whichever tooltip of ours
     * the mouse is over. Uses the real mouse, even during the redraw above.
     */
    private static void drawAfterVault(PoseStack pose, AbstractContainerScreen<?> screen) {
        if (BinderLayout.isPlaced(screen)) {
            BEST.renderOver(pose, screen, mouseX, mouseY);
        }
        // The old panel's button: "All decks (dev)" in the JEI row once the binder is slid into the
        // corner, else the old "Best" button beside the deck slot.
        int[] button = buttonRect(screen);
        int x = button[0];
        int y = button[1];
        boolean hover = overButton(screen, mouseX, mouseY);
        boolean placed = BinderLayout.isPlaced(screen);
        GuiComponent.fill(pose, x, y, x + button[2], y + button[3], placed ? 0xFF55566A : 0xFF000000);
        GuiComponent.fill(pose, x + 1, y + 1, x + button[2] - 1, y + button[3] - 1,
            hover ? (placed ? 0xFF4A4E60 : 0xFF7C6FB0) : (placed ? 0xFF2B2B33 : 0xFF4A4A58));
        Minecraft mc = Minecraft.getInstance();
        String label = placed ? "All decks (dev)" : "Best";
        mc.font.draw(pose, label, x + (button[2] - mc.font.width(label)) / 2.0F, y + (button[3] - 8) / 2.0F, placed ? 0x9A9AA2 : 0xFFFFFF);
        if (hover) {
            List<Component> lines = List.of(
                new TextComponent("The old optimizer panel"),
                new TextComponent("§7Kept for comparing numbers. Escape comes back here."));
            screen.renderComponentTooltip(pose, lines, mouseX, mouseY);
        } else if (placed) {
            BEST.renderTooltip(pose, screen, mouseX, mouseY);
        }
    }

    /** Where the old panel's button is: {x, y, width, height}. */
    private static int[] buttonRect(AbstractContainerScreen<?> screen) {
        if (BinderLayout.isPlaced(screen)) {
            return new int[]{BinderLayout.devX(screen), BinderLayout.devY(screen), BinderLayout.DEV_W, BinderLayout.DEV_H};
        }
        return new int[]{screen.getGuiLeft() + BUTTON_X, screen.getGuiTop() + BUTTON_Y, BUTTON_W, BUTTON_H};
    }

    private static boolean overButton(AbstractContainerScreen<?> screen, double mouseX, double mouseY) {
        int[] button = buttonRect(screen);
        return mouseX >= button[0] && mouseX < button[0] + button[2] && mouseY >= button[1] && mouseY < button[1] + button[3];
    }

    @SubscribeEvent
    public static void onMouseClicked(ScreenEvent.MouseClickedEvent.Pre event) {
        AbstractContainerScreen<?> screen = binder(event.getScreen());
        if (screen == null) {
            return;
        }
        if (overlay != null) {
            if (overlay.mouseClicked(event.getMouseX(), event.getMouseY())) {
                closeOverlay();
            }
            event.setCanceled(true);
        } else if (event.getButton() == 0 && overButton(screen, event.getMouseX(), event.getMouseY())) {
            OptimizerOverlay.click();
            BEST.close();
            overlay = new OptimizerOverlay(CACHE);
            overlay.start(screen.getMenu());
            requestBinder();
            requestCores();
            event.setCanceled(true);
        } else if (BinderLayout.isPlaced(screen) && event.getButton() == 0 ? BEST.mouseClicked(screen, event.getMouseX(), event.getMouseY())
            : BEST.over(screen, event.getMouseX(), event.getMouseY())) {
            // Ours. To Vault a click on our boxes is a click outside its window, which would drop a carried card.
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onMouseReleased(ScreenEvent.MouseReleasedEvent.Pre event) {
        AbstractContainerScreen<?> screen = binder(event.getScreen());
        if (screen != null && (overlay != null || BEST.over(screen, event.getMouseX(), event.getMouseY()))) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onMouseDrag(ScreenEvent.MouseDragEvent.Pre event) {
        AbstractContainerScreen<?> screen = binder(event.getScreen());
        if (screen != null && (overlay != null || BEST.over(screen, event.getMouseX(), event.getMouseY()))) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onMouseScroll(ScreenEvent.MouseScrollEvent.Pre event) {
        AbstractContainerScreen<?> screen = binder(event.getScreen());
        if (screen == null) {
            return;
        }
        if (overlay != null) {
            overlay.scroll(event.getScrollDelta(), event.getMouseX(), event.getMouseY());
            event.setCanceled(true);
        } else if (BEST.scroll(screen, event.getScrollDelta(), event.getMouseX(), event.getMouseY())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onKeyPressed(ScreenEvent.KeyboardKeyPressedEvent.Pre event) {
        if (binder(event.getScreen()) == null) {
            return;
        }
        if (overlay != null) {
            // While a number is being typed, the overlay takes the keys (Escape cancels the edit).
            if (!overlay.keyPressed(event.getKeyCode()) && event.getKeyCode() == KEY_ESCAPE) {
                closeOverlay();
            }
            event.setCanceled(true);
        } else if (BEST.keyPressed(event.getKeyCode())) {
            // A weight or cap being typed in the stats list takes the keys; Escape cancels it, not the binder.
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onKeyReleased(ScreenEvent.KeyboardKeyReleasedEvent.Pre event) {
        if (overlay != null && binder(event.getScreen()) != null) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onCharTyped(ScreenEvent.KeyboardCharTypedEvent.Pre event) {
        if (binder(event.getScreen()) == null) {
            return;
        }
        if (overlay != null) {
            overlay.charTyped(event.getCodePoint());
            event.setCanceled(true);
        } else if (BEST.charTyped(event.getCodePoint())) {
            event.setCanceled(true);
        }
    }
}
