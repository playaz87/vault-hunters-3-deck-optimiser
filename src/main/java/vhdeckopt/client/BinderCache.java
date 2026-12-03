package vhdeckopt.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import vhdeckopt.vault.VaultAdapter;

/**
 * Remembers the cards in the open Card Binder, keyed by the binder's storage
 * index. When the server has the mod, it sends every card at once (see
 * {@link #receive}) and the cache holds the whole binder. Otherwise the
 * client is only sent the page on screen, so cards are collected as the
 * player flips pages. The cache lasts while one binder screen stays open. If
 * a page is seen to differ from what is remembered, the binder has changed:
 * the cache resets itself, and asks the server for a fresh copy when it had one.
 */
final class BinderCache {
    private static final int SLOTS_PER_PAGE = 38;
    /** Ticks a page must look the same before it is trusted (slot contents arrive after the page flip). */
    private static final int SETTLE_TICKS = 6;

    private final Map<Integer, ItemStack> cards = new TreeMap<>();
    private final Set<Integer> pages = new TreeSet<>();
    private AbstractContainerMenu menu;
    private List<VaultAdapter.Seen> last = List.of();
    private int lastPage = -1;
    private int stableTicks;
    /** The cache holds every card in the binder, as the server sent it. */
    private boolean whole;
    /** Cards arriving from the server, kept apart until the last part arrives. */
    private final Map<Integer, ItemStack> arriving = new TreeMap<>();
    private int arrivingTotal = -1;
    /** Called when the server's copy is found to be out of date. */
    private Runnable onStale = () -> {
    };

    void onStale(Runnable action) {
        this.onStale = action;
    }

    void observe(AbstractContainerMenu current) {
        if (current != this.menu) {
            this.clear();
            this.menu = current;
        }
        List<VaultAdapter.Seen> seen = VaultAdapter.visibleBinderCards(current);
        int page = VaultAdapter.binderPage(current);
        if (page != this.lastPage || !same(seen, this.last)) {
            this.stableTicks = 0;
        } else if (this.stableTicks < SETTLE_TICKS) {
            this.stableTicks++;
            if (this.stableTicks == SETTLE_TICKS) {
                this.commit(seen, page);
            }
        }
        this.last = seen;
        this.lastPage = page;
    }

    private void commit(List<VaultAdapter.Seen> seen, int page) {
        for (VaultAdapter.Seen slot : seen) {
            ItemStack known = this.cards.get(slot.index());
            // Empty slots are ignored here: the binder pads the last page with empty
            // storage slots, and those must not wipe the cards remembered from earlier pages.
            if (known != null && VaultAdapter.isCard(slot.stack()) && !ItemStack.matches(known, slot.stack())) {
                // The binder's contents moved under us; everything remembered may be stale.
                boolean hadWhole = this.whole;
                this.cards.clear();
                this.pages.clear();
                this.whole = false;
                if (hadWhole) {
                    this.onStale.run();
                }
                break;
            }
        }
        for (VaultAdapter.Seen slot : seen) {
            if (VaultAdapter.isCard(slot.stack())) {
                this.cards.put(slot.index(), slot.stack());
            }
        }
        this.pages.add(page);
    }

    private static boolean same(List<VaultAdapter.Seen> a, List<VaultAdapter.Seen> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i).index() != b.get(i).index() || !ItemStack.matches(a.get(i).stack(), b.get(i).stack())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Takes part of the server's copy of this binder. The parts arrive in
     * order; once all total cards are in, they replace everything remembered.
     * Returns true when that last part arrives.
     */
    boolean receive(AbstractContainerMenu current, int total, List<VaultAdapter.Seen> part) {
        if (current != this.menu) {
            this.clear();
            this.menu = current;
        }
        if (this.arrivingTotal != total || this.arriving.size() >= total) {
            // The first part of a new copy.
            this.arriving.clear();
            this.arrivingTotal = total;
        }
        for (VaultAdapter.Seen card : part) {
            if (VaultAdapter.isCard(card.stack())) {
                this.arriving.put(card.index(), card.stack());
            }
        }
        if (this.arriving.size() < total) {
            return false;
        }
        this.cards.clear();
        this.cards.putAll(this.arriving);
        this.arriving.clear();
        this.arrivingTotal = -1;
        this.whole = true;
        return true;
    }

    /** Whether the cache holds every card in the binder, from the server. */
    boolean whole() {
        return this.whole;
    }

    void clear() {
        this.whole = false;
        this.arriving.clear();
        this.arrivingTotal = -1;
        this.cards.clear();
        this.pages.clear();
        this.last = List.of();
        this.lastPage = -1;
        this.stableTicks = 0;
    }

    int pagesSeen() {
        return this.pages.size();
    }

    int size() {
        return this.cards.size();
    }

    List<VaultAdapter.Sourced> sourced() {
        List<VaultAdapter.Sourced> out = new ArrayList<>();
        this.cards.forEach((index, stack) -> out.add(new VaultAdapter.Sourced(stack, "Binder p." + (index / SLOTS_PER_PAGE + 1))));
        return out;
    }
}
