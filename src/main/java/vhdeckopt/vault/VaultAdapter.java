package vhdeckopt.vault;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import iskallia.vault.container.CardBinderContainer;
import iskallia.vault.container.inventory.CardDeckContainer;
import iskallia.vault.core.vault.VaultUtils;
import iskallia.vault.integration.IntegrationCurios;
import iskallia.vault.core.card.Card;
import iskallia.vault.core.card.CardDeck;
import iskallia.vault.core.card.CardEntry;
import iskallia.vault.core.card.CardNeighborType;
import iskallia.vault.core.card.CardPos;
import iskallia.vault.core.card.modifier.card.CardModifier;
import iskallia.vault.core.card.modifier.card.GearCardModifier;
import iskallia.vault.core.card.modifier.card.GreedCardModifier;
import iskallia.vault.core.card.modifier.deck.BountyDeckModifier;
import iskallia.vault.core.card.modifier.deck.DeckModifier;
import iskallia.vault.core.card.modifier.deck.DummyDeckModifier;
import iskallia.vault.core.card.modifier.deck.GlobalDeckModifier;
import iskallia.vault.core.card.modifier.deck.ISlotModifier;
import iskallia.vault.core.card.modifier.deck.NonFoilEfficiencyDeckModifier;
import iskallia.vault.core.card.modifier.deck.ResourceDoubleDeckModifier;
import iskallia.vault.core.card.modifier.deck.ResourceRequirementDeckModifier;
import iskallia.vault.core.card.modifier.deck.StatEfficiencyDeckModifier;
import iskallia.vault.core.random.JavaRandom;
import iskallia.vault.gear.attribute.VaultGearAttribute;
import iskallia.vault.gear.attribute.VaultGearAttributeInstance;
import iskallia.vault.gear.attribute.VaultGearModifier;
import iskallia.vault.gear.attribute.type.VaultGearAttributeTypeMerger;
import iskallia.vault.init.ModGearAttributes;
import iskallia.vault.item.CardDeckItem;
import iskallia.vault.item.CardItem;
import iskallia.vault.item.DeckSocketItem;
import iskallia.vault.snapshot.AttributeSnapshot;
import iskallia.vault.snapshot.AttributeSnapshotHelper;
import iskallia.vault.util.calc.AttributeLimitHelper;
import java.io.Reader;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.fml.loading.FMLPaths;
import top.theillusivec4.curios.api.CuriosApi;
import top.theillusivec4.curios.api.SlotResult;

/**
 * The only class that touches the Vault mod (iskallia.vault.*). Its internals
 * are not a stable API, so when the pack updates this is the file to fix.
 *
 * Built against the_vault 1.18.2-21.6.1-remastered.6956. What it relies on:
 *  - CardBinderContainer: slots, CardSlot.getContainerIndex(), CardDeckInputSlot,
 *    getCurrentPage(), getTotalPages()
 *  - AttributeLimitHelper.get*Limit(entity) and AttributeSnapshotHelper
 *    .getSnapshot(entity).getAttributeValue(attribute, floatSum()), for the
 *    automatic caps (ModGearAttributes COOLDOWN_REDUCTION, BLOCK, RESISTANCE,
 *    DURABILITY_WEAR_REDUCTION, AREA_OF_EFFECT, LUCKY_HIT_CHANCE)
 *  - CardDeckItem.getCardDeck(stack); an equipped deck is found through Curios
 *  - CardItem.getCard(stack) / create(card), card NBT under the stack's "data" tag
 *  - CardDeck: getSlots, getCards, getCard, setCard, getSnapshotAttributes; new CardPos(x, y[, "Arcane"])
 *  - Server-side apply: CardBinderContainer.getDeckContainer() with getSlotMapping()
 *    (slot index = x + y * 9), CardSlot.container (the binder's storage), and the
 *    private CardBinderContainer.refreshAfterStorageChange() by reflection
 *  - config/the_vault/card/decks.json: values.<id>.name and .layout[].value / .weight
 *  - CardEntry.getModifier().getSnapshotAttributes(tier)
 *  - Arcane rule: slots whose CardPos.allowedGroups has "Arcane" take only cards
 *    with the "Arcane" group, and other slots refuse them (DeckSlot.mayPlace)
 *  - Deck cores: DeckSocketItem.getDeckModifier(stack); CardDeck.getModifiers,
 *    getSocketCount, getMatchingModifier, addModifier(modifier, JavaRandom),
 *    getModifiersOfType; DeckModifier.isBetter; CardDeckItem.setCardDeck.
 *    The socketing rule copies DeckSocketAnvilRecipe.onCraft. Cores implementing
 *    ISlotModifier roll their slots when socketed.
 *  - BountyDeckModifier.writeNbt() "resourcesNeeded": the resource cards a
 *    Bounty core needs; the game counts cards whose entries have the
 *    "Resource" group (Card.hasGroup)
 *  - CardDeck.addText(lines, lines.size(), flag, tick): the deck tooltip, as
 *    CardDeckItem.appendHoverText calls it
 */
public final class VaultAdapter {
    private static final String ARCANE = "Arcane";
    /** The card group a Bounty core counts. */
    private static final String RESOURCE = "Resource";

    private VaultAdapter() {
    }

    public static boolean isBinder(AbstractContainerMenu menu) {
        return menu instanceof CardBinderContainer;
    }

    public static boolean isCard(ItemStack stack) {
        return !stack.isEmpty() && stack.getItem() instanceof CardItem;
    }

    /** A storage slot of the binder as shown on the current page. The stack may be empty. */
    public record Seen(int index, ItemStack stack) {
    }

    public static List<Seen> visibleBinderCards(AbstractContainerMenu menu) {
        List<Seen> seen = new ArrayList<>();
        for (Slot slot : menu.slots) {
            if (slot instanceof CardBinderContainer.CardSlot cardSlot && cardSlot.isActive() && cardSlot.getContainerIndex() >= 0) {
                seen.add(new Seen(cardSlot.getContainerIndex(), cardSlot.getItem().copy()));
            }
        }
        return seen;
    }

    public static int binderPage(AbstractContainerMenu menu) {
        return ((CardBinderContainer) menu).getCurrentPage();
    }

    public static int binderPages(AbstractContainerMenu menu) {
        return ((CardBinderContainer) menu).getTotalPages();
    }

    /**
     * SERVER SIDE. Every card in the storage of the binder the player has
     * open, with its storage index, or null if that binder is no longer open.
     */
    public static List<Seen> binderCards(ServerPlayer player, int containerId) {
        if (!(player.containerMenu instanceof CardBinderContainer menu) || menu.containerId != containerId || !menu.stillValid(player)) {
            return null;
        }
        Container storage = binderStorage(menu);
        List<Seen> out = new ArrayList<>();
        if (storage == null) {
            return out;
        }
        for (int i = 0; i < storage.getContainerSize(); i++) {
            ItemStack stack = storage.getItem(i);
            if (isCard(stack)) {
                out.add(new Seen(i, stack.copy()));
            }
        }
        return out;
    }

    /** The deck cores found in one chest beside the binder, and where that chest is. */
    public record ChestCores(String where, List<ItemStack> cores) {
    }

    /**
     * SERVER SIDE. Looks at the 26 blocks around the open binder (the 3x3x3
     * cube it sits in the middle of), layer by layer from the bottom, for
     * storage holding a deck core. Stops at the first such storage and returns
     * its cores. Null if the binder is no longer open or no storage nearby
     * holds a core. Read-only: nothing is moved.
     */
    public static ChestCores chestCores(ServerPlayer player, int containerId) {
        if (!(player.containerMenu instanceof CardBinderContainer menu) || menu.containerId != containerId || !menu.stillValid(player)) {
            return null;
        }
        if (!(binderStorage(menu) instanceof BlockEntity binder) || binder.getLevel() == null) {
            return null;
        }
        Level level = binder.getLevel();
        BlockPos centre = binder.getBlockPos();
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dy == 0 && dz == 0) {
                        continue;
                    }
                    BlockEntity entity = level.getBlockEntity(centre.offset(dx, dy, dz));
                    List<ItemStack> cores = entity == null ? List.of() : coresIn(entity);
                    if (!cores.isEmpty()) {
                        return new ChestCores(side(dx, dy, dz), cores);
                    }
                }
            }
        }
        return null;
    }

    /** The deck cores in a block's storage, through Forge's item storage (vanilla and most modded storage), else as a plain container. */
    private static List<ItemStack> coresIn(BlockEntity entity) {
        List<ItemStack> stacks = new ArrayList<>();
        IItemHandler handler = entity.getCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, null).resolve().orElse(null);
        if (handler != null) {
            for (int i = 0; i < handler.getSlots(); i++) {
                stacks.add(handler.getStackInSlot(i));
            }
        } else if (entity instanceof Container container) {
            for (int i = 0; i < container.getContainerSize(); i++) {
                stacks.add(container.getItem(i));
            }
        }
        List<ItemStack> cores = new ArrayList<>();
        for (ItemStack stack : stacks) {
            if (isCore(stack)) {
                cores.add(stack.copy());
            }
        }
        return cores;
    }

    /** Where a block sits relative to the binder, in words: "below, to the north", "beside the binder". */
    private static String side(int dx, int dy, int dz) {
        List<String> parts = new ArrayList<>();
        if (dy != 0) {
            parts.add(dy > 0 ? "above" : "below");
        }
        String compass = (dz < 0 ? "north" : dz > 0 ? "south" : "") + (dx < 0 ? (dz != 0 ? "-west" : "west") : dx > 0 ? (dz != 0 ? "-east" : "east") : "");
        if (!compass.isEmpty()) {
            parts.add("to the " + compass);
        }
        return "the chest " + String.join(", ", parts) + " of the binder";
    }

    /** The binder's card storage (every page, not just the one on screen), or null. */
    private static Container binderStorage(CardBinderContainer menu) {
        for (Slot slot : menu.slots) {
            if (slot instanceof CardBinderContainer.CardSlot) {
                return slot.container;
            }
        }
        return null;
    }

    /** A card the player could use, and where it was seen. */
    public record Sourced(ItemStack stack, String source) {
    }

    /**
     * A deck the optimizer can be run for: a real deck item (in the binder,
     * equipped, or in the inventory), the same deck with a core from the
     * inventory socketed into it as a trial, or an empty deck of a type from
     * the pack's deck config, for trying a shape the player does not own.
     *
     * @param source the real deck item this choice comes from (the same object
     *               for a deck and its core trials); ItemStack.EMPTY for previews
     * @param core   the trial core's name, or null when no core is being tried
     * @param coreRollsSlots true when the core picks its slots at random when
     *               socketed, so the real result can differ from the trial
     * @param type   the deck type's id in decks.json ("starter", "merchant"), or "" if unknown
     * @param icon   the deck item to draw for it: the deck itself, or its type's deck for a preview
     * @param where  where the deck is, for Apply: WHERE_BINDER, WHERE_CURIO, its inventory slot (0 up),
     *               or WHERE_NOWHERE for previews and core trials
     * @param cores  for a preview: the cores socketed into it (picked in Best); empty otherwise
     * @param sockets    for a preview: the most sockets a deck of its type can have, from decks.json; -1 otherwise
     * @param socketsMin for a preview: the fewest (a crafted deck rolls between the two); -1 otherwise
     */
    public record DeckChoice(String label, ItemStack stack, String[] layout, boolean inBinder,
                             ItemStack source, String core, boolean coreRollsSlots, String type, ItemStack icon, int where,
                             List<ItemStack> cores, int sockets, int socketsMin) {
        public boolean isPreview() {
            return this.layout != null;
        }

        /** A real deck with a core added that it does not have yet. Only a what-if: it cannot be applied. */
        public boolean isCoreTrial() {
            return this.core != null;
        }
    }

    /** Where a deck is, for Apply: the binder's deck slot, the Curio slot, or (0 and up) an inventory slot. */
    public static final int WHERE_BINDER = -1;
    public static final int WHERE_CURIO = -2;
    /** Not a deck you have: a preview or a core trial. */
    public static final int WHERE_NOWHERE = Integer.MIN_VALUE;

    /** The deck in the binder's deck slot, or ItemStack.EMPTY. */
    /** The binder's deck slot (its x and y are from the screen's corner point), or null. */
    public static Slot binderDeckSlot(AbstractContainerMenu menu) {
        for (Slot slot : menu.slots) {
            if (slot instanceof CardBinderContainer.CardDeckInputSlot) {
                return slot;
            }
        }
        return null;
    }

    public static ItemStack binderDeck(AbstractContainerMenu menu) {
        for (Slot slot : menu.slots) {
            if (slot instanceof CardBinderContainer.CardDeckInputSlot && isDeck(slot.getItem())) {
                return slot.getItem();
            }
        }
        return ItemStack.EMPTY;
    }

    /**
     * Real decks first (binder slot, equipped, inventory), each followed by a
     * trial of every core in the inventory it could take, then every deck type
     * in the pack config.
     */
    public static List<DeckChoice> deckChoices(AbstractContainerMenu menu, Player player) {
        return deckChoices(menu, player, List.of());
    }

    /**
     * As above, also trying these cores (from the chest beside the binder).
     * A core matching one in the inventory is tried once, as the inventory's.
     */
    public static List<DeckChoice> deckChoices(AbstractContainerMenu menu, Player player, List<ItemStack> chestCores) {
        List<DeckChoice> real = new ArrayList<>();
        for (Slot slot : menu.slots) {
            if (slot instanceof CardBinderContainer.CardDeckInputSlot && isDeck(slot.getItem())) {
                real.add(real("In binder", slot.getItem(), true, WHERE_BINDER));
            }
        }
        List<ItemStack> cores = new ArrayList<>();
        if (player != null) {
            ItemStack equipped = equippedDeck(player);
            if (isDeck(equipped)) {
                real.add(real("Equipped", equipped, false, WHERE_CURIO));
            }
            List<ItemStack> items = player.getInventory().items;
            for (int i = 0; i < items.size(); i++) {
                if (isDeck(items.get(i))) {
                    real.add(real("Inventory", items.get(i), false, i));
                }
            }
            cores = cores(player.getInventory().items);
        }
        int carried = cores.size();
        List<ItemStack> all = new ArrayList<>(cores);
        all.addAll(chestCores);
        cores = cores(all);
        Set<ItemStack> fromChest = Collections.newSetFromMap(new IdentityHashMap<>());
        fromChest.addAll(cores.subList(Math.min(carried, cores.size()), cores.size()));
        List<DeckChoice> choices = new ArrayList<>();
        for (DeckChoice deck : real) {
            choices.add(deck);
            for (ItemStack core : cores) {
                DeckChoice trial = coreTrial(deck, core, fromChest.contains(core));
                if (trial != null) {
                    choices.add(trial);
                }
            }
        }
        Set<String> owned = new HashSet<>();
        for (DeckChoice deck : real) {
            owned.add(deck.type());
        }
        choices.addAll(configDecks(owned));
        return choices;
    }

    /**
     * Every deck you have, by place, live (not copies): the binder slot's, the
     * Curio slot's, then one entry per inventory slot (EMPTY where there is no
     * deck). Client side; for noticing when a deck is moved, added or taken away.
     */
    public static List<ItemStack> yourDecks(AbstractContainerMenu menu, Player player) {
        List<ItemStack> out = new ArrayList<>();
        out.add(binderDeck(menu));
        if (player != null) {
            ItemStack equipped = equippedDeck(player);
            out.add(isDeck(equipped) ? equipped : ItemStack.EMPTY);
            for (ItemStack stack : player.getInventory().items) {
                out.add(isDeck(stack) ? stack : ItemStack.EMPTY);
            }
        }
        return out;
    }

    /**
     * What a deck is, whatever its NBT looks like: its type, sockets, the card
     * in each slot (keyed as the search keys cards) and its cores. Vault
     * rewrites a deck's NBT each time it goes into the binder's slot, so two
     * stacks of the same deck need not match; their signatures do. "" for no deck.
     */
    public static String deckSignature(ItemStack stack) {
        if (!isDeck(stack)) {
            return "";
        }
        CardDeck deck = CardDeckItem.getCardDeck(stack).orElse(null);
        if (deck == null) {
            return "unreadable deck";
        }
        StringBuilder out = new StringBuilder(deckType(stack)).append('#').append(deck.getSocketCount());
        List<CardPos> slots = new ArrayList<>(deck.getSlots());
        slots.sort(Comparator.<CardPos>comparingInt(pos -> pos.y).thenComparingInt(pos -> pos.x));
        for (CardPos pos : slots) {
            out.append(';').append(pos.x).append(',').append(pos.y);
            Card card = deck.getCard(pos).orElse(null);
            if (card != null && !card.getEntries().isEmpty()) {
                out.append('=').append(cardKey(CardItem.create(card)));
            }
        }
        for (DeckModifier<?> modifier : deck.getModifiers()) {
            out.append('|').append(modifier.writeNbt().map(String::valueOf).orElse(String.valueOf(modifier.getId())));
        }
        return out.toString();
    }

    private static boolean isDeck(ItemStack stack) {
        return !stack.isEmpty() && stack.getItem() instanceof CardDeckItem
            && CardDeckItem.getCardDeck(stack).map(deck -> !deck.getSlots().isEmpty()).orElse(false);
    }

    private static DeckChoice real(String where, ItemStack stack, boolean inBinder, int slot) {
        ItemStack copy = stack.copy();
        return new DeckChoice(where + ": " + stack.getHoverName().getString(), copy, null, inBinder, copy, null, false,
            deckType(stack), copy, slot, List.of(), -1, -1);
    }

    /** A core tried in a deck: the trial deck, the core itself, and whether it came from the chest. */
    public record CoreTrial(DeckChoice trial, ItemStack core, boolean fromChest) {
    }

    /** A stat core you carry or keep in the chest by the binder: the item, where it is, and its kind (the game's id). */
    public record StatCore(ItemStack core, boolean fromChest, String kind) {
    }

    /**
     * The stat cores you carry and those in the chest by the binder: stat
     * cores only (not Bounty or the other resource cores, nor dummy ones), one
     * of each kind (the game's own idea of the same core: the same id),
     * keeping the better roll by the game's own test. Client side.
     */
    public static List<StatCore> statCores(Player player, List<ItemStack> chestCores) {
        List<ItemStack> candidates = new ArrayList<>();
        Set<ItemStack> fromChest = Collections.newSetFromMap(new IdentityHashMap<>());
        if (player != null) {
            candidates.addAll(player.getInventory().items);
        }
        for (ItemStack core : chestCores) {
            candidates.add(core);
            fromChest.add(core);
        }
        Map<String, ItemStack> best = new LinkedHashMap<>();
        Map<String, DeckModifier<?>> bestModifier = new HashMap<>();
        for (ItemStack stack : candidates) {
            if (!isCore(stack)) {
                continue;
            }
            DeckModifier<?> modifier = DeckSocketItem.getDeckModifier(stack).orElse(null);
            if (modifier == null || !isStatCore(modifier)) {
                continue;
            }
            String id = String.valueOf(modifier.getId());
            DeckModifier<?> kept = bestModifier.get(id);
            if (kept == null || modifier.isBetter(kept)) {
                best.put(id, stack);
                bestModifier.put(id, modifier);
            }
        }
        List<StatCore> out = new ArrayList<>();
        best.forEach((id, stack) -> out.add(new StatCore(stack.copy(), fromChest.contains(stack), id)));
        return out;
    }

    /** A core's kind: the game's id for it (two cores of a kind cannot share a deck). Null if not a core. */
    public static String coreKind(ItemStack stack) {
        if (!isCore(stack)) {
            return null;
        }
        DeckModifier<?> modifier = DeckSocketItem.getDeckModifier(stack).orElse(null);
        return modifier == null ? null : String.valueOf(modifier.getId());
    }

    /** Whether this core's value is set by the whole deck (Stat Efficiency: colours; Non-Foil Efficiency: non-foil cards). */
    public static boolean isCountCore(ItemStack stack) {
        DeckModifier<?> modifier = isCore(stack) ? DeckSocketItem.getDeckModifier(stack).orElse(null) : null;
        return modifier instanceof StatEfficiencyDeckModifier || modifier instanceof NonFoilEfficiencyDeckModifier;
    }

    /** Whether socketing this core picks its slots at random (so a real deck may differ from the preview). */
    public static boolean coreRollsSlots(ItemStack stack) {
        DeckModifier<?> modifier = isCore(stack) ? DeckSocketItem.getDeckModifier(stack).orElse(null) : null;
        return modifier instanceof ISlotModifier;
    }

    /**
     * A deck type (a preview) with these cores socketed: what you would get by
     * crafting it and socketing them. Up to its most sockets; the caller keeps
     * to one core of each kind.
     */
    public static DeckChoice withCores(DeckChoice type, List<ItemStack> cores) {
        if (!type.isPreview() || cores.isEmpty()) {
            return type;
        }
        List<ItemStack> copies = new ArrayList<>();
        StringBuilder names = new StringBuilder();
        boolean rolls = false;
        for (ItemStack core : cores) {
            copies.add(core.copy());
            names.append(" + ").append(core.getHoverName().getString());
            rolls |= coreRollsSlots(core);
        }
        String label = type.label();
        int bracket = label.lastIndexOf(" (");
        String head = bracket > 0 ? label.substring(0, bracket) : label;
        String tail = bracket > 0 ? label.substring(bracket) : "";
        return new DeckChoice(head + names + tail, ItemStack.EMPTY, type.layout(), false, ItemStack.EMPTY, null, rolls,
            type.type(), type.icon(), WHERE_NOWHERE, List.copyOf(copies), type.sockets(), type.socketsMin());
    }

    /**
     * Stat cores tried in one deck, for the Best column: the cores in your
     * inventory and those found in the chest by the binder, stat cores only
     * (not Bounty or the other resource cores, nor dummy ones), one of each
     * kind (the game's own idea of the same core: the same id), keeping the
     * better roll by the game's own test. Only cores the deck can take: a
     * free socket, or better than the matching core it has. Client side.
     */
    public static List<CoreTrial> statCoreTrials(DeckChoice deck, Player player, List<ItemStack> chestCores) {
        List<CoreTrial> out = new ArrayList<>();
        for (StatCore core : statCores(player, chestCores)) {
            DeckChoice trial = coreTrial(deck, core.core(), core.fromChest());
            if (trial != null) {
                out.add(new CoreTrial(trial, core.core(), core.fromChest()));
            }
        }
        return out;
    }

    /** A core that changes card stats: not Bounty or the other resource cores, nor a dummy. */
    private static boolean isStatCore(DeckModifier<?> modifier) {
        return !(modifier instanceof BountyDeckModifier)
            && !(modifier instanceof iskallia.vault.core.card.modifier.deck.ResourceDoubleDeckModifier)
            && !(modifier instanceof iskallia.vault.core.card.modifier.deck.ResourceRequirementDeckModifier)
            && !(modifier instanceof iskallia.vault.core.card.modifier.deck.DummyDeckModifier);
    }

    /** A deck core: a the_vault:deck_socket item holding a modifier. */
    private static boolean isCore(ItemStack stack) {
        return !stack.isEmpty() && stack.getItem() instanceof DeckSocketItem && DeckSocketItem.getDeckModifier(stack).isPresent();
    }

    /** The distinct deck cores (the_vault:deck_socket items holding a modifier) among these stacks. */
    private static List<ItemStack> cores(List<ItemStack> stacks) {
        Map<String, ItemStack> distinct = new LinkedHashMap<>();
        for (ItemStack stack : stacks) {
            if (isCore(stack)) {
                distinct.putIfAbsent(String.valueOf(stack.getTag()), stack);
            }
        }
        return new ArrayList<>(distinct.values());
    }

    /**
     * The deck with this core socketed into a copy of it, or null if the core
     * could not go in. Uses the anvil's rule: a core that matches one already in
     * the deck must be better than it and replaces it; any other core needs a
     * free socket.
     */
    private static DeckChoice coreTrial(DeckChoice deck, ItemStack core, boolean fromChest) {
        try {
            DeckModifier<?> modifier = DeckSocketItem.getDeckModifier(core).orElse(null);
            ItemStack copy = deck.stack().copy();
            CardDeck cards = CardDeckItem.getCardDeck(copy).orElse(null);
            if (modifier == null || cards == null) {
                return null;
            }
            DeckModifier<?> matching = cards.getMatchingModifier(modifier).orElse(null);
            boolean fits = matching == null ? cards.getModifiers().size() < cards.getSocketCount() : modifier.isBetter(matching);
            if (!fits) {
                return null;
            }
            // Rolled once here, so every evaluator scores the same trial deck.
            cards.addModifier(modifier, JavaRandom.ofNanoTime());
            CardDeckItem.setCardDeck(copy, cards);
            String name = core.getHoverName().getString();
            return new DeckChoice(deck.label() + " + " + name + (fromChest ? " (chest)" : ""), copy, null, false, deck.source(), name,
                modifier instanceof ISlotModifier, deck.type(), deck.icon(), WHERE_NOWHERE, List.of(), -1, -1);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * What you could socket into a deck you have, by Vault's rules: up to its
     * free sockets of cores of kinds it does not have yet, plus upgrades (a
     * better roll of a kind it has, which replaces it and needs no socket).
     * Every such plan, one core or more, from the stat cores given (one of
     * each kind). Each plan lists its cores in socketing order. {free, used,
     * sockets} go into counts if it is not null.
     */
    public static List<List<ItemStack>> corePlans(DeckChoice deck, List<StatCore> cores, int[] counts) {
        List<List<ItemStack>> out = new ArrayList<>();
        CardDeck cards = deck.stack().isEmpty() ? null : CardDeckItem.getCardDeck(deck.stack()).orElse(null);
        if (cards == null) {
            return out;
        }
        int used = cards.getModifiers().size();
        int free = Math.max(0, cards.getSocketCount() - used);
        if (counts != null && counts.length >= 3) {
            counts[0] = free;
            counts[1] = used;
            counts[2] = cards.getSocketCount();
        }
        List<ItemStack> adds = new ArrayList<>();
        List<ItemStack> upgrades = new ArrayList<>();
        for (StatCore core : cores) {
            DeckModifier<?> modifier = DeckSocketItem.getDeckModifier(core.core()).orElse(null);
            if (modifier == null) {
                continue;
            }
            DeckModifier<?> matching = cards.getMatchingModifier(modifier).orElse(null);
            if (matching == null) {
                adds.add(core.core());
            } else if (modifier.isBetter(matching)) {
                upgrades.add(core.core());
            }
        }
        // Every subset of the adds that fits, with every subset of the upgrades; never empty.
        List<List<ItemStack>> addSets = subsets(adds, free);
        List<List<ItemStack>> upgradeSets = subsets(upgrades, upgrades.size());
        for (List<ItemStack> a : addSets) {
            for (List<ItemStack> u : upgradeSets) {
                if (a.isEmpty() && u.isEmpty()) {
                    continue;
                }
                List<ItemStack> plan = new ArrayList<>(a);
                plan.addAll(u);
                out.add(plan);
            }
        }
        return out;
    }

    /** Every subset of items with at most most of them, the empty one included. */
    private static List<List<ItemStack>> subsets(List<ItemStack> items, int most) {
        List<List<ItemStack>> out = new ArrayList<>();
        out.add(List.of());
        for (ItemStack item : items) {
            int size = out.size();
            for (int i = 0; i < size; i++) {
                if (out.get(i).size() < most) {
                    List<ItemStack> bigger = new ArrayList<>(out.get(i));
                    bigger.add(item);
                    out.add(bigger);
                }
            }
        }
        return out;
    }

    /**
     * A deck you have with these cores socketed into a copy of it, one after
     * another by the anvil's rule (see coreTrial), or null if one would not go
     * in. A trial like coreTrial's, for several cores.
     */
    public static DeckChoice corePlan(DeckChoice deck, List<ItemStack> cores) {
        if (cores.size() == 1) {
            return coreTrial(deck, cores.get(0), false);
        }
        try {
            ItemStack copy = deck.stack().copy();
            CardDeck cards = CardDeckItem.getCardDeck(copy).orElse(null);
            if (cards == null) {
                return null;
            }
            StringBuilder names = new StringBuilder();
            boolean rolls = false;
            for (ItemStack core : cores) {
                DeckModifier<?> modifier = DeckSocketItem.getDeckModifier(core).orElse(null);
                if (modifier == null) {
                    return null;
                }
                DeckModifier<?> matching = cards.getMatchingModifier(modifier).orElse(null);
                boolean fits = matching == null ? cards.getModifiers().size() < cards.getSocketCount() : modifier.isBetter(matching);
                if (!fits) {
                    return null;
                }
                // Rolled once here, so every evaluator scores the same plan deck.
                cards.addModifier(modifier, JavaRandom.ofNanoTime());
                rolls |= modifier instanceof ISlotModifier;
                names.append(names.length() == 0 ? "" : " + ").append(core.getHoverName().getString());
            }
            CardDeckItem.setCardDeck(copy, cards);
            return new DeckChoice(deck.label() + " + " + names, copy, null, false, deck.source(), names.toString(),
                rolls, deck.type(), deck.icon(), WHERE_NOWHERE, List.of(), -1, -1);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Deck shapes from config/the_vault/card/decks.json: rows of characters where
     * 'O' is a slot and 'A' an arcane slot. Types whose layouts all have weight 0
     * cannot be obtained and are skipped, and so are types you have not
     * unlocked (see deckTypes). This is the client's copy of the file.
     */
    private static List<DeckChoice> configDecks(Set<String> owned) {
        List<DeckChoice> out = new ArrayList<>();
        Map<String, DeckType> types = deckTypes(owned);
        Path file = FMLPaths.CONFIGDIR.get().resolve("the_vault").resolve("card").resolve("decks.json");
        try (Reader reader = Files.newBufferedReader(file)) {
            JsonObject values = JsonParser.parseReader(reader).getAsJsonObject().getAsJsonObject("values");
            for (Map.Entry<String, JsonElement> type : values.entrySet()) {
                DeckType deckType = types.get(type.getKey());
                if (deckType == null || deckType.locked()) {
                    continue;
                }
                JsonObject entry = type.getValue().getAsJsonObject();
                String name = entry.has("name") ? entry.get("name").getAsString() : type.getKey();
                // Sockets: a number, or a range ({"min":1,"max":3}) a crafted deck rolls in.
                int socketsMin = 0;
                int sockets = 0;
                if (entry.has("socketCount")) {
                    JsonElement count = entry.get("socketCount");
                    if (count.isJsonObject()) {
                        JsonObject range = count.getAsJsonObject();
                        socketsMin = range.has("min") ? range.get("min").getAsInt() : 0;
                        sockets = range.has("max") ? range.get("max").getAsInt() : socketsMin;
                    } else if (count.isJsonPrimitive()) {
                        socketsMin = sockets = count.getAsInt();
                    }
                }
                JsonArray layouts = entry.getAsJsonArray("layout");
                int number = 0;
                for (JsonElement element : layouts) {
                    JsonObject layout = element.getAsJsonObject();
                    number++;
                    if (layout.has("weight") && layout.get("weight").getAsDouble() <= 0.0) {
                        continue;
                    }
                    JsonArray rows = layout.getAsJsonArray("value");
                    String[] lines = new String[rows.size()];
                    int slots = 0;
                    for (int row = 0; row < lines.length; row++) {
                        lines[row] = rows.get(row).getAsString();
                        for (char c : lines[row].toCharArray()) {
                            slots += c == 'O' || c == 'A' ? 1 : 0;
                        }
                    }
                    if (slots > 0) {
                        String variant = layouts.size() > 1 ? " #" + number : "";
                        out.add(new DeckChoice("Preview: " + name + variant + " (" + slots + " slots, empty)", ItemStack.EMPTY, lines, false,
                            ItemStack.EMPTY, null, false, type.getKey(), deckType.icon(), WHERE_NOWHERE, List.of(), sockets, socketsMin));
                    }
                }
            }
        } catch (Exception e) {
            // No readable deck config: only real decks are offered.
        }
        return out;
    }

    /**
     * A deck type from decks.json: its id, name, an icon (a deck of that type),
     * whether you have unlocked it, and what unlocks it.
     *
     * @param unlock    the recipe's discovery task, as the game names it ("Gold spent in Vendoors"), or null
     * @param craftable false for a type with no recipe (a drop or reward, like Cactus)
     */
    public record DeckType(String id, String name, ItemStack icon, boolean locked, String unlock, boolean craftable) {
    }

    /**
     * Every deck type in decks.json that has a layout you can get, in the
     * file's order. A craftable type is locked while its recipe's discovery
     * task is not done (read from the game's own client data). A type with no
     * recipe is locked until you own a deck of it (owned: the types of your
     * decks in the binder, equipped or in your inventory). Client side.
     */
    public static Map<String, DeckType> deckTypes(Set<String> owned) {
        Map<String, DeckType> out = new LinkedHashMap<>();
        Map<String, iskallia.vault.config.entry.recipe.ConfigDeckRecipe> recipes = new HashMap<>();
        Map<String, ItemStack> icons = new HashMap<>();
        try {
            for (iskallia.vault.config.entry.recipe.ConfigDeckRecipe recipe : iskallia.vault.init.ModConfigs.DECK_CRAFTING_RECIPES.getConfigRecipes()) {
                ItemStack output = recipe.makeRecipe().getOutput();
                String id = deckType(output);
                if (!id.isEmpty()) {
                    recipes.put(id, recipe);
                    icons.put(id, output.copy());
                }
            }
        } catch (Throwable t) {
            // No recipe config here: every type counts as a reward deck.
        }
        Path file = FMLPaths.CONFIGDIR.get().resolve("the_vault").resolve("card").resolve("decks.json");
        try (Reader reader = Files.newBufferedReader(file)) {
            JsonObject values = JsonParser.parseReader(reader).getAsJsonObject().getAsJsonObject("values");
            for (Map.Entry<String, JsonElement> type : values.entrySet()) {
                JsonObject entry = type.getValue().getAsJsonObject();
                boolean obtainable = false;
                for (JsonElement layout : entry.getAsJsonArray("layout")) {
                    JsonObject object = layout.getAsJsonObject();
                    obtainable |= !object.has("weight") || object.get("weight").getAsDouble() > 0.0;
                }
                if (!obtainable) {
                    continue;
                }
                String id = type.getKey();
                String name = entry.has("name") ? entry.get("name").getAsString() : id;
                boolean locked;
                String unlock = null;
                iskallia.vault.config.entry.recipe.ConfigDeckRecipe recipe = recipes.get(id);
                if (recipe == null) {
                    locked = !owned.contains(id);
                } else {
                    try {
                        locked = recipe.getDiscoveryTask() != null
                            && !iskallia.vault.client.data.ClientDiscoveredEntriesData.DeckRecipes.hasDiscovered(recipe.getId());
                        unlock = recipe.getDiscoveryTask() == null ? null : taskTitle(recipe);
                    } catch (Throwable t) {
                        locked = false;
                    }
                }
                ItemStack icon = icons.get(id);
                if (icon == null) {
                    // A deck item with its type set draws that type's model; with none it cycles through them all.
                    try {
                        icon = new ItemStack(iskallia.vault.init.ModItems.CARD_DECK);
                        CardDeckItem.setId(icon, id);
                    } catch (Throwable t) {
                        icon = ItemStack.EMPTY;
                    }
                }
                out.put(id, new DeckType(id, name, icon, locked, unlock, recipe != null));
            }
        } catch (Exception e) {
            // No readable deck config: no deck types.
        }
        return out;
    }

    /** The discovery task's title from the pack's recipes/deck_recipes.json ("Gold spent in Vendoors"), or null. */
    private static String taskTitle(iskallia.vault.config.entry.recipe.ConfigDeckRecipe recipe) {
        Path file = FMLPaths.CONFIGDIR.get().resolve("the_vault").resolve("recipes").resolve("deck_recipes.json");
        if (!Files.exists(file)) {
            return null;
        }
        try (Reader reader = Files.newBufferedReader(file)) {
            for (JsonElement element : JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("deckRecipes")) {
                JsonObject entry = element.getAsJsonObject();
                if (recipe.getId().toString().equals(entry.get("id").getAsString()) && entry.has("discoveryTask")) {
                    return entry.getAsJsonObject("discoveryTask").getAsJsonObject("renderer").getAsJsonObject("title").get("text").getAsString();
                }
            }
        } catch (Exception e) {
            // No title to show.
        }
        return null;
    }

    /** A deck item's type id ("starter"), or "" if it has none. */
    private static String deckType(ItemStack stack) {
        try {
            String id = CardDeckItem.getId(stack);
            return id == null ? "" : id;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static CardDeck buildDeck(DeckChoice choice) {
        if (!choice.isPreview()) {
            return CardDeckItem.getCardDeck(choice.stack()).orElse(null);
        }
        CardDeck deck = new CardDeck();
        for (int row = 0; row < choice.layout().length; row++) {
            String line = choice.layout()[row];
            for (int column = 0; column < line.length(); column++) {
                if (line.charAt(column) == 'O') {
                    deck.setCard(new CardPos(column, row), null);
                } else if (line.charAt(column) == 'A') {
                    deck.setCard(new CardPos(column, row, ARCANE), null);
                }
            }
        }
        if (choice.sockets() > 0) {
            deck.setSocketCount(choice.sockets());
        }
        // The cores picked for it, each a fresh copy. A core that picks its slots rolls them from
        // a seed fixed by the deck's name, so every copy of this deck (one per search thread) is the same.
        long seed = choice.label().hashCode();
        for (ItemStack core : choice.cores()) {
            DeckModifier<?> modifier = DeckSocketItem.getDeckModifier(core).orElse(null);
            if (modifier != null) {
                deck.addModifier(modifier, JavaRandom.ofScrambled(seed++));
            }
        }
        return deck;
    }

    /**
     * Copies everything needed out of the live game objects. Call on the client
     * thread. With useOtherDecks, the cards inside every other real deck in
     * "all" are offered as spare cards too (marked as borrowed: Apply cannot
     * take cards out of another deck). Returns null when the chosen deck
     * cannot be read.
     */
    public static DeckProblem capture(DeckChoice choice, List<DeckChoice> all, List<Sourced> spareCards, boolean useOtherDecks) {
        CardDeck live = buildDeck(choice);
        if (live == null || live.getSlots().isEmpty()) {
            return null;
        }

        DeckProblem problem = new DeckProblem(choice);
        List<CardPos> slots = new ArrayList<>(live.getSlots());
        slots.sort(Comparator.<CardPos>comparingInt(pos -> pos.y).thenComparingInt(pos -> pos.x));
        int[] current = new int[slots.size()];
        for (int slot = 0; slot < current.length; slot++) {
            CardPos pos = slots.get(slot);
            problem.slotX.add(pos.x);
            problem.slotY.add(pos.y);
            problem.slotArcane.add(pos.allowedGroups != null && pos.allowedGroups.contains(ARCANE));
            Card card = live.getCard(pos).orElse(null);
            current[slot] = card == null || card.getEntries().isEmpty() ? -1 : problem.addCard(CardItem.create(card), "This deck");
        }
        problem.current = current;
        for (BountyDeckModifier bounty : live.getModifiersOfType(BountyDeckModifier.class)) {
            problem.resourceMinimum = Math.max(problem.resourceMinimum, resourcesNeeded(bounty));
        }
        for (DeckChoice other : useOtherDecks ? all : List.<DeckChoice>of()) {
            // Core trials are copies of a real deck: their cards are that deck's cards, counted once.
            if (other.isPreview() || other.isCoreTrial() || other.source() == choice.source()) {
                continue;
            }
            CardDeck otherDeck = buildDeck(other);
            if (otherDeck != null) {
                for (Card card : otherDeck.getCards().values()) {
                    if (card != null && !card.getEntries().isEmpty()) {
                        int kind = problem.addCard(CardItem.create(card), other.label());
                        if (kind >= 0) {
                            problem.kinds.get(kind).borrowed++;
                        }
                    }
                }
            }
        }
        for (Sourced spare : spareCards) {
            problem.addCard(spare.stack(), spare.source());
        }
        problem.indexAttributes();
        return problem;
    }

    /** The cards in this deck, one stack each, or none when it cannot be read. Client side. */
    public static List<ItemStack> deckCards(DeckChoice choice) {
        List<ItemStack> out = new ArrayList<>();
        CardDeck deck = buildDeck(choice);
        if (deck != null) {
            for (Card card : deck.getCards().values()) {
                if (card != null && !card.getEntries().isEmpty()) {
                    out.add(CardItem.create(card));
                }
            }
        }
        return out;
    }

    /** A stat the game caps: its limit for this player, and the player's total of it from everything worn. */
    public record GameCap(double limit, double total) {
    }

    /**
     * CLIENT SIDE. The six stats the game caps, by attribute key: each one's
     * limit for this player (AttributeLimitHelper: a base, plus cap bonuses
     * from gear) and the player's current total of it. Both come from the
     * attribute snapshot the server sends the client, which covers gear and
     * curios, so the total includes the equipped deck. Empty if unreadable.
     */
    public static Map<String, GameCap> gameCaps(Player player) {
        Map<String, GameCap> caps = new HashMap<>();
        if (player == null) {
            return caps;
        }
        try {
            AttributeSnapshot snapshot = AttributeSnapshotHelper.getInstance().getSnapshot(player);
            putCap(caps, snapshot, ModGearAttributes.COOLDOWN_REDUCTION, AttributeLimitHelper.getCooldownReductionLimit(player));
            putCap(caps, snapshot, ModGearAttributes.BLOCK, AttributeLimitHelper.getBlockChanceLimit(player));
            putCap(caps, snapshot, ModGearAttributes.RESISTANCE, AttributeLimitHelper.getResistanceLimit(player));
            putCap(caps, snapshot, ModGearAttributes.DURABILITY_WEAR_REDUCTION, AttributeLimitHelper.getDurabilityWearReductionLimit(player));
            putCap(caps, snapshot, ModGearAttributes.AREA_OF_EFFECT, AttributeLimitHelper.getAreaOfEffectLimit(player));
            putCap(caps, snapshot, ModGearAttributes.LUCKY_HIT_CHANCE, AttributeLimitHelper.getLuckyHitChanceLimit(player));
        } catch (Throwable t) {
            caps.clear();
        }
        return caps;
    }

    private static void putCap(Map<String, GameCap> caps, AttributeSnapshot snapshot, VaultGearAttribute<Float> attribute, float limit) {
        Float total = snapshot.getAttributeValue(attribute, VaultGearAttributeTypeMerger.floatSum());
        caps.put(String.valueOf(attribute.getRegistryName()), new GameCap(limit, total == null ? 0.0 : total));
    }

    /** The equipped deck's own stat totals, by attribute key (what it adds to the player's totals). */
    public static Map<String, Double> equippedDeckTotals(Player player) {
        Map<String, Double> totals = new HashMap<>();
        if (player == null) {
            return totals;
        }
        try {
            ItemStack equipped = equippedDeck(player);
            if (isDeck(equipped)) {
                CardDeck deck = CardDeckItem.getCardDeck(equipped).orElse(null);
                if (deck != null) {
                    for (VaultGearAttributeInstance<?> instance : deck.getSnapshotAttributes()) {
                        totals.merge(String.valueOf(instance.getAttribute().getRegistryName()), numeric(instance.getValue()), Double::sum);
                    }
                }
            }
        } catch (Throwable t) {
            totals.clear();
        }
        return totals;
    }

    /** The resource cards a Bounty core needs ("at least N resource cards"), from its saved data. */
    private static int resourcesNeeded(BountyDeckModifier bounty) {
        try {
            return bounty.writeNbt().map(tag -> tag.getInt("resourcesNeeded")).orElse(0);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static ItemStack equippedDeck(Player player) {
        try {
            return CuriosApi.getCuriosHelper()
                .findFirstCurio(player, stack -> stack.getItem() instanceof CardDeckItem)
                .map(SlotResult::stack)
                .orElse(ItemStack.EMPTY);
        } catch (Throwable t) {
            return ItemStack.EMPTY;
        }
    }

    /** One deck slot of a layout to apply: its position and the identity of its card (null for empty). */
    public record Wanted(int x, int y, CompoundTag card) {
    }

    /**
     * SERVER SIDE. Rearranges one of the player's decks so it matches the
     * wanted layout, while the player has a binder open: the deck in the
     * binder's slot (where is WHERE_BINDER), the Curio deck (WHERE_CURIO) or
     * the deck in an inventory slot (0 and up). Cards come from the deck
     * itself, the binder's storage and the player's inventory; removed cards
     * go into the binder. A Curio or inventory deck must still hold exactly
     * the cards the client saw (expected), so a deck moved or changed in the
     * meantime is refused; it is changed in place, as Vault's own deck screen
     * does. Everything is checked before anything is moved: either the whole
     * layout is applied or nothing changes. Returns null on success, or the
     * reason it was refused.
     */
    public static String apply(ServerPlayer player, int containerId, int where, List<Wanted> expected, List<Wanted> wanted) {
        if (!(player.containerMenu instanceof CardBinderContainer menu) || menu.containerId != containerId || !menu.stillValid(player)) {
            return "The binder is no longer open.";
        }
        Container storage = binderStorage(menu);
        CardDeckContainer deckSlots;
        if (where == WHERE_BINDER) {
            deckSlots = menu.getDeckContainer();
            if (deckSlots == null || storage == null) {
                return "There is no deck in the binder's deck slot.";
            }
        } else {
            if (storage == null) {
                return "The binder is no longer open.";
            }
            if (VaultUtils.isVaultLevel(player.getLevel())) {
                return "Decks cannot be changed inside a vault.";
            }
            ItemStack deckStack = where == WHERE_CURIO ? curioDeckStack(player)
                : where >= 0 && where < player.getInventory().items.size() ? player.getInventory().items.get(where) : ItemStack.EMPTY;
            if (!isDeck(deckStack)) {
                return where == WHERE_CURIO ? "There is no deck in your Curio slot any more."
                    : "That deck is no longer in that inventory slot. Press Best again and retry.";
            }
            deckSlots = new CardDeckContainer(deckStack);
            if (!holds(deckSlots, expected)) {
                return "That deck has changed since it was read. Press Best again and retry.";
            }
        }

        // ---- Plan. Nothing is modified in this part. ----
        Map<Integer, CardPos> mapping = deckSlots.getSlotMapping();
        Map<Integer, CompoundTag> want = new HashMap<>();
        for (Wanted slot : wanted) {
            int index = slot.x() + slot.y() * 9;
            if (!mapping.containsKey(index) || want.containsKey(index)) {
                return "The deck in the binder has a different shape. Press Best again and retry.";
            }
            want.put(index, slot.card());
        }
        if (want.size() != mapping.size()) {
            return "The deck in the binder has a different shape. Press Best again and retry.";
        }

        List<Integer> changed = new ArrayList<>();
        List<ItemStack> leaving = new ArrayList<>();
        for (int index : new TreeSet<>(mapping.keySet())) {
            ItemStack now = deckSlots.getItem(index);
            if (!Objects.equals(cardKey(now), want.get(index))) {
                changed.add(index);
                if (!now.isEmpty()) {
                    leaving.add(now);
                }
            }
        }
        if (changed.isEmpty()) {
            return null;
        }

        Map<CompoundTag, Deque<Integer>> inStorage = new HashMap<>();
        int emptyStorage = 0;
        for (int i = 0; i < storage.getContainerSize(); i++) {
            ItemStack stack = storage.getItem(i);
            if (stack.isEmpty()) {
                emptyStorage++;
            } else {
                CompoundTag key = cardKey(stack);
                if (key != null) {
                    inStorage.computeIfAbsent(key, k -> new ArrayDeque<>()).add(i);
                }
            }
        }
        Inventory inventory = player.getInventory();
        int[] inventoryTaken = new int[inventory.items.size()];

        Map<Integer, ItemStack> fromDeck = new HashMap<>();
        Map<Integer, Integer> fromStorage = new HashMap<>();
        Map<Integer, Integer> fromInventory = new HashMap<>();
        for (int index : changed) {
            CompoundTag key = want.get(index);
            if (key == null) {
                continue;
            }
            Card card = new Card();
            card.readNbt(key.copy());
            CardPos pos = mapping.get(index);
            boolean arcaneSlot = pos.allowedGroups != null && pos.allowedGroups.contains(ARCANE);
            if (card.getEntries().isEmpty() || arcaneSlot != card.hasGroup(ARCANE)) {
                return "A card in this layout does not fit its slot.";
            }
            ItemStack moved = null;
            for (ItemStack candidate : leaving) {
                if (key.equals(cardKey(candidate))) {
                    moved = candidate;
                    break;
                }
            }
            if (moved != null) {
                leaving.remove(moved);
                fromDeck.put(index, moved);
                continue;
            }
            Deque<Integer> stored = inStorage.get(key);
            if (stored != null && !stored.isEmpty()) {
                fromStorage.put(index, stored.poll());
                continue;
            }
            boolean found = false;
            for (int i = 0; i < inventoryTaken.length && !found; i++) {
                ItemStack stack = inventory.items.get(i);
                if (stack.getCount() > inventoryTaken[i] && key.equals(cardKey(stack))) {
                    inventoryTaken[i]++;
                    fromInventory.put(index, i);
                    found = true;
                }
            }
            if (!found) {
                return "A card in this layout is no longer where it was. Press Best again and retry.";
            }
        }
        if (leaving.size() > emptyStorage + fromStorage.size()) {
            return "The binder has no room for the cards coming out of the deck.";
        }

        // ---- Commit. Cards taken out and not yet put somewhere are tracked in "held";
        // whatever is still held at the end, for any reason, goes to the player. ----
        Set<ItemStack> held = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            Map<Integer, ItemStack> placing = new HashMap<>(fromDeck);
            for (Map.Entry<Integer, Integer> take : fromStorage.entrySet()) {
                ItemStack stack = storage.getItem(take.getValue());
                storage.setItem(take.getValue(), ItemStack.EMPTY);
                held.add(stack);
                placing.put(take.getKey(), stack);
            }
            for (Map.Entry<Integer, Integer> take : fromInventory.entrySet()) {
                ItemStack stack = inventory.items.get(take.getValue()).split(1);
                held.add(stack);
                placing.put(take.getKey(), stack);
            }
            for (int index : changed) {
                ItemStack old = deckSlots.getItem(index);
                if (!old.isEmpty()) {
                    held.add(old);
                    deckSlots.setItem(index, ItemStack.EMPTY);
                }
            }
            for (Map.Entry<Integer, ItemStack> place : placing.entrySet()) {
                deckSlots.setItem(place.getKey(), place.getValue());
                held.remove(place.getValue());
            }
            int next = 0;
            for (ItemStack stack : new ArrayList<>(held)) {
                while (next < storage.getContainerSize() && !storage.getItem(next).isEmpty()) {
                    next++;
                }
                if (next >= storage.getContainerSize()) {
                    break;
                }
                storage.setItem(next, stack);
                held.remove(stack);
            }
            deckSlots.setChanged();
        } finally {
            for (ItemStack stack : held) {
                inventory.placeItemBackInInventory(stack);
            }
            if (storage instanceof BlockEntity blockEntity) {
                blockEntity.setChanged();
            }
            inventory.setChanged();
            refreshBinder(menu);
        }
        return null;
    }

    /** The deck in the Curio deck slot, live (not a copy), the way Vault's own deck screen finds it. */
    private static ItemStack curioDeckStack(Player player) {
        try {
            ItemStack stack = IntegrationCurios.getCurioItemStack(player, "deck", 0);
            return stack == null ? ItemStack.EMPTY : stack;
        } catch (Throwable t) {
            return ItemStack.EMPTY;
        }
    }

    /** Whether the deck holds exactly these cards, slot for slot (and has no other slots). */
    private static boolean holds(CardDeckContainer deckSlots, List<Wanted> expected) {
        Map<Integer, CardPos> mapping = deckSlots.getSlotMapping();
        Set<Integer> seen = new HashSet<>();
        for (Wanted slot : expected) {
            int index = slot.x() + slot.y() * 9;
            if (!mapping.containsKey(index) || !seen.add(index) || !Objects.equals(cardKey(deckSlots.getItem(index)), slot.card())) {
                return false;
            }
        }
        return seen.size() == mapping.size();
    }

    /** Makes the binder re-pack its storage and resend the page to the player, as it does after a click. */
    private static void refreshBinder(CardBinderContainer menu) {
        try {
            Method refresh = CardBinderContainer.class.getDeclaredMethod("refreshAfterStorageChange");
            refresh.setAccessible(true);
            refresh.invoke(menu);
        } catch (ReflectiveOperationException | RuntimeException e) {
            menu.broadcastChanges();
        }
    }

    private static double numeric(Object value) {
        return value instanceof Number number ? number.doubleValue() : 1.0;
    }

    private static <T> Component displayOf(VaultGearAttributeInstance<T> instance) {
        return instance.getAttribute().getReader().getDisplay(instance, VaultGearModifier.AffixType.PREFIX);
    }

    /**
     * A card's identity as text: identical cards give the same id wherever they
     * are. Null if the stack is not a real card. Used to remember required cards.
     */
    public static String cardId(ItemStack stack) {
        CompoundTag key = cardKey(stack);
        return key == null ? null : key.toString();
    }

    /**
     * A card's identity: its data after a read/write round trip through the Vault
     * code, so the same card compares equal whether it came from a deck, the
     * binder or an inventory, on the client or the server. Null if not a real card.
     */
    private static CompoundTag cardKey(ItemStack stack) {
        if (!isCard(stack)) {
            return null;
        }
        Card card = CardItem.getCard(stack);
        return card.getEntries().isEmpty() ? null : card.writeNbt().orElse(null);
    }

    // ---- The dev card report: how each card's value depends on where it sits ----

    /** Gives the same whatever else is in the deck and wherever it sits. */
    public static final String SHAPE_FIXED = "fixed";
    /** Depends on how many matching cards the whole deck holds, not where they sit. */
    public static final String SHAPE_COUNT = "count";
    /** Depends on matching cards in its row, column, around it and so on. */
    public static final String SHAPE_NEIGHBOUR = "neighbour";
    /** Only Vault's own scoring can say (a Greed card, a modifier of another kind, or one we cannot read). */
    public static final String SHAPE_VAULT = "vault-only";
    /** Gives no stats (resource and task cards, say). */
    public static final String SHAPE_NONE = "no stats";

    /**
     * A card's shape for the card report: which of the SHAPE_ kinds it is, and
     * what decided it (for example "scaler: ROW, COLUMN").
     */
    public record CardShape(String shape, String detail, int tier) {
    }

    /**
     * Reads a card's entries the way Vault scores them (CardEntry.getSnapshotAttributes):
     * a condition and a scaler, each a list of filters for the card's tier.
     * A filter with no neighbour types counts over the whole deck; one with
     * neighbour types counts around the card. Greed changes other cards'
     * values by position, so it is Vault-only.
     */
    public static CardShape cardShape(ItemStack stack) {
        if (!isCard(stack)) {
            return new CardShape(SHAPE_NONE, "not a card", 0);
        }
        int tier = 0;
        try {
            Card card = CardItem.getCard(stack);
            tier = card.getTier();
            boolean stats = false;
            boolean count = false;
            boolean neighbour = false;
            boolean vault = false;
            List<String> details = new ArrayList<>();
            for (CardEntry entry : card.getEntries()) {
                CardModifier<?> modifier = entry.getModifier();
                if (modifier == null) {
                    continue;
                }
                if (modifier instanceof GreedCardModifier) {
                    vault = true;
                    details.add("greed");
                    continue;
                }
                if (modifier.getSnapshotAttributes(tier).isEmpty()) {
                    continue;
                }
                stats = true;
                if (!(modifier instanceof GearCardModifier)) {
                    vault = true;
                    details.add(modifier.getClass().getSimpleName());
                    continue;
                }
                for (Object property : new Object[]{entry.getCondition(), entry.getScaler()}) {
                    if (property == null) {
                        continue;
                    }
                    String name = property == entry.getCondition() ? "condition" : "scaler";
                    List<?> filters = tierFilters(property, tier);
                    if (filters == null) {
                        vault = true;
                        details.add(name + ": unreadable");
                        continue;
                    }
                    for (Object filter : filters) {
                        java.lang.reflect.Field field = filter.getClass().getDeclaredField("neighborFilter");
                        field.setAccessible(true);
                        Set<?> around = (Set<?>) field.get(filter);
                        if (around == null) {
                            count = true;
                            details.add(name + ": whole deck");
                        } else {
                            neighbour = true;
                            details.add(name + ": " + around.stream().map(String::valueOf).sorted()
                                .collect(java.util.stream.Collectors.joining(" ")));
                        }
                    }
                }
            }
            String shape = vault ? SHAPE_VAULT : neighbour ? SHAPE_NEIGHBOUR : count ? SHAPE_COUNT : stats ? SHAPE_FIXED : SHAPE_NONE;
            return new CardShape(shape, String.join("; ", details), tier);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return new CardShape(SHAPE_VAULT, "unreadable: " + e, tier);
        }
    }

    // ---- The dev core report: how each core changes the cards' values ----

    /** Multiplies each card it applies to (by its colour or group) by the same amount, wherever it sits. */
    public static final String CORE_PER_CARD = "per card";
    /** Multiplies cards by an amount set by the whole deck (how many colours, how many non-foil cards). */
    public static final String CORE_COUNT = "count";
    /** Multiplies the cards in the slots it picked: depends on position (Empyreal). */
    public static final String CORE_SLOT = "slot";
    /** Resource cards only (Bounty and the like): no weighted stats. */
    public static final String CORE_RESOURCE = "resource";
    /** Does nothing to the cards' values. */
    public static final String CORE_NONE = "none";

    /**
     * One core in a deck, for the core report. Vault multiplies each card's
     * stats by the product of every core's getModifierValue for that card
     * (CardDeck.getModifierValue), so the shape says what that value depends on.
     */
    public record CoreShape(String name, String shape, float value, String kind) {
    }

    /** The cores in a deck (as it would be searched: a core trial with its core added), each with its shape. Client thread. */
    public static List<CoreShape> coreShapes(DeckChoice choice) {
        List<CoreShape> out = new ArrayList<>();
        try {
            CardDeck deck = buildDeck(choice);
            if (deck == null) {
                return out;
            }
            for (DeckModifier<?> modifier : deck.getModifiers()) {
                String shape = modifier instanceof ISlotModifier ? CORE_SLOT
                    : modifier instanceof GlobalDeckModifier ? CORE_PER_CARD
                    : modifier instanceof StatEfficiencyDeckModifier || modifier instanceof NonFoilEfficiencyDeckModifier ? CORE_COUNT
                    : modifier instanceof BountyDeckModifier || modifier instanceof ResourceDoubleDeckModifier
                        || modifier instanceof ResourceRequirementDeckModifier ? CORE_RESOURCE
                    : modifier instanceof DummyDeckModifier ? CORE_NONE
                    : SHAPE_VAULT;
                String name = modifier.getName() != null && !modifier.getName().isEmpty() ? modifier.getName()
                    : modifier.getId() != null ? modifier.getId() : modifier.getClass().getSimpleName();
                out.add(new CoreShape(name, shape, modifier.getModifierValue(), modifier.getClass().getSimpleName()));
            }
        } catch (RuntimeException e) {
            out.add(new CoreShape("unreadable: " + e, SHAPE_VAULT, Float.NaN, "?"));
        }
        return out;
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        java.lang.reflect.Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    /** A scaler's or condition's filters for this tier (its private filters map, read as Vault does), or null. */
    private static List<?> tierFilters(Object property, int tier) throws ReflectiveOperationException {
        java.lang.reflect.Field field = property.getClass().getDeclaredField("filters");
        field.setAccessible(true);
        Object map = field.get(property);
        if (!(map instanceof Map<?, ?>)) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<Integer, List<?>> filters = (Map<Integer, List<?>>) map;
        return CardEntry.getForTier(filters, tier).orElse(List.of());
    }

        /** One distinct card; identical cards share a kind and add to its count. */
    private static final class Kind {
        final ItemStack stack;
        final CompoundTag key;
        final boolean arcane;
        /** A resource card: counts towards a Bounty core's condition. */
        final boolean resource;
        final Map<String, Integer> sources = new LinkedHashMap<>();
        int count;
        /** Copies of count that sit in another of the player's decks. */
        int borrowed;

        Kind(ItemStack stack, CompoundTag key, boolean arcane, boolean resource) {
            this.stack = stack;
            this.key = key;
            this.arcane = arcane;
            this.resource = resource;
        }
    }

    /** A snapshot of one deck and the cards that could go in it. Holds no live game state. */
    public static final class DeckProblem {
        private final List<Integer> slotX = new ArrayList<>();
        private final List<Integer> slotY = new ArrayList<>();
        private final List<Boolean> slotArcane = new ArrayList<>();
        private final List<Kind> kinds = new ArrayList<>();
        private final Map<String, Integer> kindByKey = new LinkedHashMap<>();
        private final Map<VaultGearAttribute<?>, Integer> attributeIndex = new IdentityHashMap<>();
        private final List<String> attributeKeys = new ArrayList<>();
        /** Attributes some card gives as a number; the rest (ability level) only count as 1 each. */
        private final List<Boolean> numeric = new ArrayList<>();
        private double[] norms = new double[0];
        private int[] current = new int[0];
        /** Resource cards the deck's Bounty core needs, or 0 without one. */
        private int resourceMinimum;

        private final DeckChoice choice;

        private DeckProblem(DeckChoice choice) {
            this.choice = choice;
        }

        private int addCard(ItemStack stack, String source) {
            CompoundTag tag = cardKey(stack);
            if (tag == null) {
                return -1;
            }
            String key = tag.toString();
            Integer index = this.kindByKey.get(key);
            if (index == null) {
                ItemStack single = stack.copy();
                single.setCount(1);
                index = this.kinds.size();
                Card card = CardItem.getCard(stack);
                this.kinds.add(new Kind(single, tag, card.hasGroup(ARCANE), card.hasGroup(RESOURCE)));
                this.kindByKey.put(key, index);
            }
            Kind kind = this.kinds.get(index);
            kind.count += stack.getCount();
            kind.sources.merge(source, stack.getCount(), Integer::sum);
            return index;
        }

        /** Finds every attribute any card can give, and the largest single value of each. */
        private void indexAttributes() {
            List<Double> largest = new ArrayList<>();
            for (Kind kind : this.kinds) {
                try {
                    Card card = CardItem.getCard(kind.stack);
                    for (CardEntry entry : card.getEntries()) {
                        CardModifier<?> modifier = entry.getModifier();
                        if (modifier == null) {
                            continue;
                        }
                        for (VaultGearAttributeInstance<?> instance : modifier.getSnapshotAttributes(card.getTier())) {
                            Integer index = this.attributeIndex.get(instance.getAttribute());
                            if (index == null) {
                                index = this.attributeKeys.size();
                                this.attributeIndex.put(instance.getAttribute(), index);
                                this.attributeKeys.add(String.valueOf(instance.getAttribute().getRegistryName()));
                                this.numeric.add(false);
                                largest.add(0.0);
                            }
                            if (instance.getValue() instanceof Number) {
                                this.numeric.set(index, true);
                            }
                            largest.set(index, Math.max(largest.get(index), Math.abs(numeric(instance.getValue()))));
                        }
                    }
                } catch (RuntimeException e) {
                    // A card the Vault code cannot read is treated as giving nothing.
                }
            }
            this.norms = new double[largest.size()];
            for (int i = 0; i < this.norms.length; i++) {
                this.norms[i] = largest.get(i) > 0.0 ? largest.get(i) : 1.0;
            }
        }

        public int slotCount() {
            return this.slotX.size();
        }

        public int slotX(int slot) {
            return this.slotX.get(slot);
        }

        public int slotY(int slot) {
            return this.slotY.get(slot);
        }

        public boolean slotArcane(int slot) {
            return this.slotArcane.get(slot);
        }

        public int kindCount() {
            return this.kinds.size();
        }

        public int available(int kind) {
            return this.kinds.get(kind).count;
        }

        public int totalCards() {
            return this.kinds.stream().mapToInt(kind -> kind.count).sum();
        }

        public boolean allowed(int slot, int kind) {
            return this.slotArcane.get(slot) == this.kinds.get(kind).arcane;
        }

        public ItemStack kindStack(int kind) {
            return this.kinds.get(kind).stack;
        }

        /** The kind's card id, as given by VaultAdapter.cardId. */
        public String kindId(int kind) {
            return this.kinds.get(kind).key.toString();
        }

        /** The kind with this card id, or -1 if no known card has it. */
        public int kindOf(String cardId) {
            Integer kind = this.kindByKey.get(cardId);
            return kind == null ? -1 : kind;
        }

        /** The choice this problem was captured from. */
        public DeckChoice choice() {
            return this.choice;
        }

        /**
         * How many cards of the layout would have to come out of another of the
         * player's decks: copies beyond those in this deck, the binder and the
         * inventory. Apply cannot move those.
         */
        public int borrowedNeeded(int[] layout) {
            int[] used = new int[this.kinds.size()];
            for (int kind : layout) {
                if (kind >= 0) {
                    used[kind]++;
                }
            }
            int borrowed = 0;
            for (int kind = 0; kind < used.length; kind++) {
                Kind k = this.kinds.get(kind);
                borrowed += Math.max(0, used[kind] - (k.count - k.borrowed));
            }
            return borrowed;
        }

        /**
         * How many cards of the layout can only come out of one of your decks
         * (the binder slot's, your Curio, your inventory's), other than this
         * deck and the one labelled yours (your Active deck, whose cards it
         * could use too): the copies needed beyond those.
         */
        public int fromOtherDecks(int[] layout, String yours) {
            int[] used = new int[this.kinds.size()];
            for (int kind : layout) {
                if (kind >= 0) {
                    used[kind]++;
                }
            }
            int needed = 0;
            for (int kind = 0; kind < used.length; kind++) {
                if (used[kind] == 0) {
                    continue;
                }
                int inDecks = 0;
                for (Map.Entry<String, Integer> source : this.kinds.get(kind).sources.entrySet()) {
                    String where = source.getKey();
                    if (!where.equals(yours)
                        && (where.startsWith("In binder: ") || where.startsWith("Equipped: ") || where.startsWith("Inventory: "))) {
                        inDecks += source.getValue();
                    }
                }
                needed += Math.max(0, used[kind] - (this.kinds.get(kind).count - inDecks));
            }
            return needed;
        }

        /** Whether some copies of this kind sit in another of the player's decks. */
        public boolean kindBorrowed(int kind) {
            return this.kinds.get(kind).borrowed > 0;
        }

        /** For example "Deck x1, Binder p.3 x2". */
        public String kindSources(int kind) {
            StringBuilder out = new StringBuilder();
            this.kinds.get(kind).sources.forEach((source, count) -> {
                if (out.length() > 0) {
                    out.append(", ");
                }
                out.append(source).append(" x").append(count);
            });
            return out.toString();
        }

        public int[] current() {
            return this.current;
        }

        /** True when this deck sits in the binder's deck slot. */
        public boolean inBinder() {
            return this.choice.inBinder();
        }

        /** Where the deck is, for Apply (see DeckChoice.where). */
        public int where() {
            return this.choice.where();
        }

        /** Whether Apply can rearrange this deck: one you have, in the binder's slot, your Curio or your inventory. */
        public boolean canApply() {
            return this.choice.where() != WHERE_NOWHERE;
        }

        /** A layout in the form the server needs: each slot's position and card identity. */
        public List<Wanted> wanted(int[] layout) {
            List<Wanted> out = new ArrayList<>();
            for (int slot = 0; slot < layout.length; slot++) {
                out.add(new Wanted(this.slotX.get(slot), this.slotY.get(slot), layout[slot] < 0 ? null : this.kinds.get(layout[slot]).key));
            }
            return out;
        }

        /** Attribute ids, in the order used by Evaluator.totals(). */
        public List<String> attributeKeys() {
            return this.attributeKeys;
        }

        /** Whether this attribute is a number (not, for example, an ability's level, which names an ability). */
        public boolean isNumeric(int attribute) {
            return attribute < this.numeric.size() && this.numeric.get(attribute);
        }

        /** Resource cards the deck's Bounty core needs, or 0 if it has none. */
        public int resourceMinimum() {
            return this.resourceMinimum;
        }

        /** Whether this kind is a resource card (counts towards a Bounty core). */
        public boolean isResource(int kind) {
            return this.kinds.get(kind).resource;
        }

        /** Largest value a single card gives for each attribute; used to put attributes on one scale. */
        public double[] norms() {
            return this.norms;
        }

        /** Each evaluator owns a private deck copy, so use one per thread. */
        public Evaluator newEvaluator() {
            return new Evaluator(this);
        }
    }

    /**
     * Scores layouts by asking the Vault mod's own deck code. Not thread-safe:
     * one per thread. Make it on the client thread; it may then be used on another.
     */
    public static final class Evaluator {
        private final DeckProblem problem;
        private final CardDeck deck;
        private final CardPos[] positions;
        private final Card[][] copies;
        private final int[] used;

        /** The deck copy's own cores, as read, for planCores to start from. */
        private final List<DeckModifier<?>> ownCores;

        private Evaluator(DeckProblem problem) {
            this.problem = problem;
            // A fresh deck object per evaluator: real decks are re-read from the item's NBT.
            this.deck = buildDeck(problem.choice);
            this.ownCores = new ArrayList<>(this.deck.getModifiers());
            int slots = problem.slotCount();
            this.positions = new CardPos[slots];
            for (CardPos pos : this.deck.getSlots()) {
                for (int slot = 0; slot < slots; slot++) {
                    if (pos.x == problem.slotX(slot) && pos.y == problem.slotY(slot)) {
                        this.positions[slot] = pos;
                    }
                }
            }
            for (int slot = 0; slot < slots; slot++) {
                if (this.positions[slot] == null) {
                    throw new IllegalStateException("Deck copy is missing slot " + problem.slotX(slot) + "," + problem.slotY(slot));
                }
            }
            this.copies = new Card[problem.kindCount()][];
            for (int kind = 0; kind < this.copies.length; kind++) {
                this.copies[kind] = new Card[Math.min(problem.available(kind), slots)];
            }
            this.used = new int[problem.kindCount()];
        }

        /**
         * The Vault code counts neighbouring cards by object identity, so two
         * copies of the same card must be two separate Card objects.
         */
        private Card copy(int kind, int n) {
            if (this.copies[kind][n] == null) {
                ItemStack stack = this.problem.kinds.get(kind).stack;
                // Evaluators on several search threads read the same stacks: one at a time per stack.
                synchronized (stack) {
                    this.copies[kind][n] = CardItem.getCard(stack);
                }
            }
            return this.copies[kind][n];
        }

        private void place(int[] layout) {
            java.util.Arrays.fill(this.used, 0);
            for (int slot = 0; slot < layout.length; slot++) {
                int kind = layout[slot];
                this.deck.setCard(this.positions[slot], kind < 0 ? null : this.copy(kind, this.used[kind]++));
            }
        }

        /**
         * Swaps the cores in this evaluator's deck copy (its own cores out,
         * these in), for scoring one layout with many core mixes. A core that
         * picks its slots rolls them from the seed. Empty puts none back.
         */
        public void setCores(List<ItemStack> cores, long seed) {
            this.deck.clearModifiers();
            for (ItemStack core : cores) {
                DeckModifier<?> modifier = DeckSocketItem.getDeckModifier(core).orElse(null);
                if (modifier != null) {
                    this.deck.addModifier(modifier, JavaRandom.ofScrambled(seed++));
                }
            }
        }

        /**
         * The deck copy's own cores, then these socketed after them as the
         * anvil does (a better one of a kind replaces it), for scoring one
         * layout with many plans (see corePlans). Empty puts the deck back as it was.
         */
        public void planCores(List<ItemStack> cores, long seed) {
            this.deck.clearModifiers();
            for (DeckModifier<?> own : this.ownCores) {
                this.deck.addModifier(own, JavaRandom.ofScrambled(seed));
            }
            for (ItemStack core : cores) {
                DeckModifier<?> modifier = DeckSocketItem.getDeckModifier(core).orElse(null);
                if (modifier != null) {
                    this.deck.addModifier(modifier, JavaRandom.ofScrambled(seed++));
                }
            }
        }

        /**
         * The fast scorer for this deck: Vault's rules for these cards in plain
         * arrays (see FastScorer), or null with the reason in why when the deck
         * has something it does not do yet: cores, Greed, card conditions, or a
         * modifier other than a plain stat. Uses this evaluator's deck copy to
         * read the slots' neighbours, so call it before searching with it.
         */
        public vhdeckopt.search.FastScorer fastScorer(StringBuilder why) {
            try {
                int slots = this.problem.slotCount();
                int kinds = this.problem.kindCount();
                Card[] cards = new Card[kinds];
                for (int kind = 0; kind < kinds; kind++) {
                    cards[kind] = this.copy(kind, 0);
                }
                // Each slot's neighbours of each type, from Vault's own code, as slot indexes.
                int[] empty = new int[slots];
                java.util.Arrays.fill(empty, -1);
                this.place(empty);
                CardNeighborType[] types = CardNeighborType.values();
                List<List<Set<CardPos>>> raw = new ArrayList<>();
                for (CardNeighborType type : types) {
                    List<Set<CardPos>> perSlot = new ArrayList<>();
                    for (int slot = 0; slot < slots; slot++) {
                        perSlot.add(type.get(this.positions[slot], this.deck));
                    }
                    raw.add(perSlot);
                }
                // Which of those positions Vault finds a card at, asked of Vault itself: with a card in
                // just that slot, does its lookup find it? (An arcane slot is never found by a position
                // worked out from x and y, so an arcane card never counts for a neighbour type.)
                java.util.Map<CardPos, Integer> found = new IdentityHashMap<>();
                for (int slot = 0; slot < slots; slot++) {
                    int kind = -1;
                    for (int k = 0; k < kinds && kind < 0; k++) {
                        if (this.problem.allowed(slot, k)) {
                            kind = k;
                        }
                    }
                    if (kind < 0) {
                        // No card of yours may go here: it is always empty, so it never counts.
                        continue;
                    }
                    int[] one = empty.clone();
                    one[slot] = kind;
                    this.place(one);
                    for (List<Set<CardPos>> perSlot : raw) {
                        for (Set<CardPos> set : perSlot) {
                            for (CardPos pos : set) {
                                if (pos.x == this.positions[slot].x && pos.y == this.positions[slot].y && this.deck.getCard(pos).isPresent()) {
                                    found.put(pos, slot);
                                }
                            }
                        }
                    }
                }
                this.place(empty);
                int[][][] near = new int[types.length][slots][];
                for (int t = 0; t < types.length; t++) {
                    for (int slot = 0; slot < slots; slot++) {
                        near[t][slot] = raw.get(t).get(slot).stream().filter(found::containsKey).mapToInt(found::get).toArray();
                    }
                }
                vhdeckopt.search.FastScorer.Entry[][] entries = new vhdeckopt.search.FastScorer.Entry[kinds][];
                // Each stat's value type, as its cards give it: the merge rule is tried in that type.
                byte[] attrTypes = new byte[this.problem.attributeKeys.size()];
                java.util.Arrays.fill(attrTypes, (byte) -1);
                for (int kind = 0; kind < kinds; kind++) {
                    Card card = cards[kind];
                    int tier = card.getTier();
                    List<vhdeckopt.search.FastScorer.Entry> list = new ArrayList<>();
                    for (CardEntry entry : card.getEntries()) {
                        CardModifier<?> modifier = entry.getModifier();
                        if (modifier == null) {
                            continue;
                        }
                        if (modifier instanceof GreedCardModifier) {
                            why.append("a Greed card");
                            return null;
                        }
                        List<Integer> attrs = new ArrayList<>();
                        List<Double> values = new ArrayList<>();
                        List<Byte> valueTypes = new ArrayList<>();
                        for (VaultGearAttributeInstance<?> instance : modifier.getSnapshotAttributes(tier)) {
                            Integer index = this.problem.attributeIndex.get(instance.getAttribute());
                            Object value = instance.getValue();
                            byte type = value instanceof Float ? vhdeckopt.search.FastScorer.FLOAT
                                : value instanceof Double ? vhdeckopt.search.FastScorer.DOUBLE
                                : value instanceof Integer ? vhdeckopt.search.FastScorer.INT
                                : value instanceof Long ? vhdeckopt.search.FastScorer.LONG : -1;
                            if (index == null || type < 0) {
                                // Not a number (an ability's level): never weighted, so left out.
                                continue;
                            }
                            attrs.add(index);
                            values.add(((Number) value).doubleValue());
                            valueTypes.add(type);
                            if (attrTypes[index] < 0) {
                                attrTypes[index] = type;
                            }
                        }
                        if (attrs.isEmpty()) {
                            continue;
                        }
                        if (!(modifier instanceof GearCardModifier)) {
                            why.append("a ").append(modifier.getClass().getSimpleName());
                            return null;
                        }
                        if (entry.getCondition() != null) {
                            List<?> conditions = tierFilters(entry.getCondition(), tier);
                            if (conditions == null || !conditions.isEmpty()) {
                                why.append("a card with a condition");
                                return null;
                            }
                        }
                        vhdeckopt.search.FastScorer.Filter[] filters = null;
                        if (entry.getScaler() != null) {
                            List<?> scalerFilters = tierFilters(entry.getScaler(), tier);
                            if (scalerFilters == null) {
                                why.append("a scaler we cannot read");
                                return null;
                            }
                            filters = new vhdeckopt.search.FastScorer.Filter[scalerFilters.size()];
                            for (int f = 0; f < filters.length; f++) {
                                filters[f] = this.fastFilter(scalerFilters.get(f), cards, near, slots);
                            }
                        }
                        int[] a = new int[attrs.size()];
                        double[] v = new double[attrs.size()];
                        byte[] ty = new byte[attrs.size()];
                        for (int i = 0; i < a.length; i++) {
                            a[i] = attrs.get(i);
                            v[i] = values.get(i);
                            ty[i] = valueTypes.get(i);
                        }
                        list.add(new vhdeckopt.search.FastScorer.Entry(a, v, ty, filters));
                    }
                    entries[kind] = list.toArray(new vhdeckopt.search.FastScorer.Entry[0]);
                }
                java.util.function.DoubleBinaryOperator[] mergers =
                    new java.util.function.DoubleBinaryOperator[this.problem.attributeKeys.size()];
                for (Map.Entry<VaultGearAttribute<?>, Integer> stat : this.problem.attributeIndex.entrySet()) {
                    int index = stat.getValue();
                    if (attrTypes[index] >= 0) {
                        mergers[index] = mergerFor(stat.getKey(), attrTypes[index]);
                    }
                }
                vhdeckopt.search.FastScorer.Cores cores = this.fastCores(cards, slots, empty, why);
                if (cores == null) {
                    return null;
                }
                return new vhdeckopt.search.FastScorer(slots, this.problem.attributeKeys.size(), entries, mergers, cores);
            } catch (ReflectiveOperationException | RuntimeException e) {
                why.append("could not read the cards: ").append(e);
                return null;
            }
        }

        /**
         * The deck's cores for the fast scorer, in the deck's order, or null with
         * the reason in why for a core it does not know. A Global or slot core
         * (a dummy one, and the resource ones: Bounty, Resource Double, Resource
         * Requirement) does not depend on the rest of the layout: its value
         * for each kind in each slot is read from Vault. The count cores are
         * worked out per layout (FastScorer.multiplier), from what is recorded
         * here about each kind, as Vault's own code reads it.
         */
        private vhdeckopt.search.FastScorer.Cores fastCores(Card[] cards, int slots, int[] empty, StringBuilder why) {
            List<DeckModifier<?>> modifiers = new ArrayList<>(this.deck.getModifiers());
            int kinds = cards.length;
            vhdeckopt.search.FastScorer.Core[] cores = new vhdeckopt.search.FastScorer.Core[modifiers.size()];
            this.place(empty);
            for (int m = 0; m < cores.length; m++) {
                DeckModifier<?> modifier = modifiers.get(m);
                if (modifier instanceof StatEfficiencyDeckModifier) {
                    cores[m] = new vhdeckopt.search.FastScorer.Core(vhdeckopt.search.FastScorer.COLOURS, modifier.getModifierValue(), null);
                } else if (modifier instanceof NonFoilEfficiencyDeckModifier) {
                    cores[m] = new vhdeckopt.search.FastScorer.Core(vhdeckopt.search.FastScorer.NON_FOIL, modifier.getModifierValue(), null);
                } else if (modifier instanceof GlobalDeckModifier || modifier instanceof ISlotModifier || modifier instanceof DummyDeckModifier
                    || modifier instanceof BountyDeckModifier || modifier instanceof ResourceDoubleDeckModifier
                    || modifier instanceof ResourceRequirementDeckModifier) {
                    // The resource cores give every card 1 (from the jar): they change no stat. Read from Vault all the same.
                    float[][] table = new float[slots][kinds];
                    for (int slot = 0; slot < slots; slot++) {
                        for (int kind = 0; kind < kinds; kind++) {
                            table[slot][kind] = this.problem.allowed(slot, kind)
                                ? modifier.getModifierValue(cards[kind], this.positions[slot], this.deck) : 1.0F;
                        }
                    }
                    cores[m] = new vhdeckopt.search.FastScorer.Core(vhdeckopt.search.FastScorer.TABLE, 0.0F, table);
                } else {
                    why.append("a ").append(modifier.getClass().getSimpleName()).append(" core");
                    return null;
                }
            }
            long[] colours = new long[kinds];
            boolean[] stat = new boolean[kinds];
            boolean[] statOrEvo = new boolean[kinds];
            boolean[] nonFoil = new boolean[kinds];
            for (int kind = 0; kind < kinds; kind++) {
                Card card = cards[kind];
                for (CardEntry.Color colour : card.getColors()) {
                    colours[kind] |= 1L << colour.ordinal();
                }
                stat[kind] = card.getGroups().contains("Stat");
                statOrEvo[kind] = stat[kind] || card.getGroups().contains("Evolution");
                nonFoil[kind] = !card.getEntries().isEmpty() && !card.hasGroup("Foil");
            }
            return new vhdeckopt.search.FastScorer.Cores(cores, colours, stat, statOrEvo, nonFoil);
        }

        /**
         * How Vault merges two values of this stat (its comparator), for the
         * fast scorer: null when it just adds them (most stats, kept on the
         * fast path) or keeps every value apart (no comparator: the total is
         * their sum all the same); otherwise Vault's own merge, NaN where it
         * refuses. "Just adds" is found by trying a few pairs.
         */
        @SuppressWarnings("unchecked")
        private static java.util.function.DoubleBinaryOperator mergerFor(VaultGearAttribute<?> attribute, byte type) {
            iskallia.vault.gear.comparator.VaultGearAttributeComparator<Object> comparator =
                (iskallia.vault.gear.comparator.VaultGearAttributeComparator<Object>) attribute.getAttributeComparator();
            if (comparator == null) {
                return null;
            }
            java.util.function.DoubleBinaryOperator merger = (x, y) -> {
                Object merged = comparator.merge(boxed(x, type), boxed(y, type)).orElse(null);
                return merged instanceof Number number ? number.doubleValue() : Double.NaN;
            };
            double[][] pairs = {{0.05, 0.05}, {3.0, 4.0}, {1.5, 2.25}, {0.3, 0.7}, {-1.0, 2.0}, {12.0, 0.25}};
            for (double[] pair : pairs) {
                double got = merger.applyAsDouble(pair[0], pair[1]);
                double sum = ((Number) boxed(((Number) boxed(pair[0], type)).doubleValue() + ((Number) boxed(pair[1], type)).doubleValue(),
                    type)).doubleValue();
                if (Double.isNaN(got) || got != sum) {
                    return merger;
                }
            }
            return null;
        }

        private static Object boxed(double value, byte type) {
            switch (type) {
                case vhdeckopt.search.FastScorer.FLOAT:
                    return (float) value;
                case vhdeckopt.search.FastScorer.INT:
                    return (int) value;
                case vhdeckopt.search.FastScorer.LONG:
                    return (long) value;
                default:
                    return value;
            }
        }

        /** One scaler filter as Vault applies it (CardScaler.getFrequency and getFilteredCards). */
        private vhdeckopt.search.FastScorer.Filter fastFilter(Object filter, Card[] cards, int[][][] near, int slots)
            throws ReflectiveOperationException {
            Set<?> around = (Set<?>) field(filter, "neighborFilter");
            Set<?> tiers = (Set<?>) field(filter, "tierFilter");
            Set<?> colours = (Set<?>) field(filter, "colorFilter");
            Set<?> groups = (Set<?>) field(filter, "groupFilter");
            int[][] slotsAround = new int[slots][];
            for (int slot = 0; slot < slots; slot++) {
                java.util.LinkedHashSet<Integer> seen = new java.util.LinkedHashSet<>();
                if (around == null) {
                    // No neighbour types: every slot of the deck but its own.
                    for (int other = 0; other < slots; other++) {
                        if (other != slot) {
                            seen.add(other);
                        }
                    }
                } else {
                    for (Object type : around) {
                        for (int other : near[((CardNeighborType) type).ordinal()][slot]) {
                            seen.add(other);
                        }
                    }
                }
                slotsAround[slot] = seen.stream().mapToInt(Integer::intValue).toArray();
            }
            // Per kind: how many of its entries this filter counts (Vault counts entries, not cards).
            int[] match = new int[cards.length];
            for (int kind = 0; kind < cards.length; kind++) {
                Card card = cards[kind];
                if (tiers != null && !tiers.contains(card.getTier())) {
                    continue;
                }
                for (CardEntry entry : card.getEntries()) {
                    boolean colourOk = colours == null || colours.stream().anyMatch(c -> entry.getColors().contains(c));
                    boolean groupOk = groups == null || groups.stream().anyMatch(g -> entry.getGroups().contains(g));
                    if (colourOk && groupOk) {
                        match[kind]++;
                    }
                }
            }
            return new vhdeckopt.search.FastScorer.Filter(slotsAround, match);
        }

        /**
         * For the fast scorer's check report: card by card, what each slot of
         * this layout adds to one stat by Vault's own code (each entry's count
         * from its scaler and the values it gives) against the fast scorer's
         * count and values; lines that differ are marked. Then the stat's total
         * both ways, and Vault's total before its merge rule (a plain sum).
         */
        public List<String> explainStat(int[] layout, int attribute, vhdeckopt.search.FastScorer fast) {
            List<String> out = new ArrayList<>();
            double vaultTotal = this.totals(layout)[attribute];
            double plainSum = 0.0;
            double fastSum = 0.0;
            this.place(layout);
            for (int slot = 0; slot < layout.length; slot++) {
                if (layout[slot] < 0) {
                    continue;
                }
                CardPos pos = this.positions[slot];
                Card card = this.deck.getCard(pos).orElse(null);
                if (card == null) {
                    continue;
                }
                StringBuilder vault = new StringBuilder();
                double vaultValue = 0.0;
                for (CardEntry entry : card.getEntries()) {
                    int count = entry.getScaler() == null ? 1 : entry.getScaler().getFrequency(card.getTier(), pos, this.deck);
                    double given = 0.0;
                    boolean gives = false;
                    for (VaultGearAttributeInstance<?> instance : entry.getSnapshotAttributes(card.getTier(), pos, this.deck)) {
                        Integer index = this.problem.attributeIndex.get(instance.getAttribute());
                        if (index != null && index == attribute) {
                            given += numeric(instance.getValue());
                            gives = true;
                        }
                    }
                    if (gives || entry.getModifier() != null && entry.getModifier().getSnapshotAttributes(card.getTier()).stream()
                        .anyMatch(i -> java.util.Objects.equals(this.problem.attributeIndex.get(i.getAttribute()), attribute))) {
                        vault.append(" count ").append(count).append(" gives ").append(given);
                        vaultValue += given;
                    }
                }
                double fastValue = 0.0;
                StringBuilder mine = new StringBuilder();
                for (double[] part : fast.explain(layout, slot, attribute)) {
                    mine.append(" count ").append((int) part[0]).append(" x ").append(part[1]);
                    fastValue += part[0] * part[1];
                }
                if (vault.length() == 0 && mine.length() == 0) {
                    continue;
                }
                plainSum += vaultValue;
                fastSum += fastValue;
                boolean differs = Math.abs(vaultValue - fastValue) > 1.0e-6 * Math.max(1.0, Math.abs(vaultValue));
                List<String> detail = differs ? this.explainCounts(layout, slot, card, attribute, fast) : List.of();
                out.add((differs ? "DIFFERS " : "        ") + "slot " + pos.x + "," + pos.y
                    + (pos.allowedGroups == null || pos.allowedGroups.isEmpty() ? "" : " " + pos.allowedGroups) + " "
                    + card.getFirstName().getString() + " (tier " + card.getTier() + "): Vault" + vault + " = " + vaultValue
                    + " | fast" + mine + " = " + fastValue);
                out.addAll(detail);
            }
            out.add("total: Vault " + vaultTotal + " (plain sum of the cards' values " + plainSum + "), fast " + fastSum
                + (fast.hasMerger(attribute) ? " before its merge rule" : ""));
            return out;
        }

        /**
         * For a card that differs: each filter of its scaler (its neighbour
         * types and its tier, colour and group tests), the slots Vault's own
         * code picks for it (CardScaler.getFilteredCards) with the card in
         * each, and the slots the fast scorer counted.
         */
        private List<String> explainCounts(int[] layout, int slot, Card card, int attribute, vhdeckopt.search.FastScorer fast) {
            List<String> out = new ArrayList<>();
            CardPos pos = this.positions[slot];
            try {
                for (CardEntry entry : card.getEntries()) {
                    if (entry.getScaler() == null) {
                        continue;
                    }
                    List<?> filters = tierFilters(entry.getScaler(), card.getTier());
                    if (filters == null) {
                        out.add("    scaler filters unreadable");
                        continue;
                    }
                    for (int f = 0; f < filters.size(); f++) {
                        Object filter = filters.get(f);
                        out.add("    filter " + f + ": neighbours " + field(filter, "neighborFilter") + ", tiers " + field(filter, "tierFilter")
                            + ", colours " + field(filter, "colorFilter") + ", groups " + field(filter, "groupFilter"));
                        java.lang.reflect.Method picked = iskallia.vault.core.card.CardScaler.class.getDeclaredMethod("getFilteredCards",
                            CardPos.class, CardDeck.class, filter.getClass());
                        picked.setAccessible(true);
                        StringBuilder vault = new StringBuilder("      Vault's slots:");
                        for (Object o : (Set<?>) picked.invoke(null, pos, this.deck, filter)) {
                            CardPos at = (CardPos) o;
                            Card there = this.deck.getCard(at).orElse(null);
                            vault.append(" (").append(at.x).append(",").append(at.y)
                                .append(at.allowedGroups == null || at.allowedGroups.isEmpty() ? "" : " " + at.allowedGroups).append(" ")
                                .append(there == null ? "empty" : there.getFirstName().getString() + " t" + there.getTier()
                                    + " colours " + there.getColors() + " groups " + there.getGroups())
                                .append(")");
                        }
                        out.add(vault.toString());
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                out.add("    could not read Vault's filters: " + e);
            }
            StringBuilder mine = new StringBuilder("      fast counted:");
            for (int[] c : fast.counted(layout, slot, attribute)) {
                CardPos at = this.positions[c[1]];
                Card there = this.deck.getCard(at).orElse(null);
                mine.append(" (filter ").append(c[0]).append(": ").append(at.x).append(",").append(at.y).append(" ")
                    .append(there == null ? "?" : there.getFirstName().getString() + " t" + there.getTier()
                        + " colours " + there.getColors() + " groups " + there.getGroups())
                    .append(" x").append(c[2]).append(")");
            }
            out.add(mine.toString());
            return out;
        }

        /** Whether attribute i is a number (the fast scorer's check compares those totals). */
        public boolean[] numericAttributes() {
            boolean[] out = new boolean[this.problem.attributeKeys.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = this.problem.isNumeric(i);
            }
            return out;
        }

        /** Attribute totals for a layout, indexed like DeckProblem.attributeKeys(). */
        public double[] totals(int[] layout) {
            double[] totals = new double[this.problem.attributeKeys.size()];
            this.place(layout);
            for (VaultGearAttributeInstance<?> instance : this.deck.getSnapshotAttributes()) {
                Integer index = this.problem.attributeIndex.get(instance.getAttribute());
                if (index != null) {
                    totals[index] += numeric(instance.getValue());
                }
            }
            return totals;
        }

        /**
         * The deck's own tooltip text for a layout, exactly as the game builds it
         * (stats, card effects, sockets and modifiers). Client thread only.
         */
        public List<Component> deckText(int[] layout) {
            // Vault's text code changes some cards' own tooltip each time it runs (a task
            // card gains another "+" per call), so the text is built from fresh cards.
            Evaluator fresh = new Evaluator(this.problem);
            fresh.place(layout);
            List<Component> lines = new ArrayList<>();
            fresh.deck.addText(lines, lines.size(), TooltipFlag.Default.NORMAL, 0.0F);
            if (lines.isEmpty()) {
                // An empty deck has no text of its own: show at least its sockets.
                int sockets = fresh.deck.getSocketCount();
                int used = fresh.deck.getModifiers().size();
                lines.add(new TextComponent("Sockets: " + "●".repeat(Math.min(used, sockets)) + "○".repeat(Math.max(0, sockets - used))));
            }
            return lines;
        }

        /** The game's own wording for each attribute of a layout, keyed by attribute id. Client thread only. */
        public Map<String, String> display(int[] layout) {
            this.place(layout);
            Map<String, String> out = new LinkedHashMap<>();
            for (VaultGearAttributeInstance<?> instance : this.deck.getSnapshotAttributes()) {
                Component text = displayOf(instance);
                if (text != null) {
                    out.merge(String.valueOf(instance.getAttribute().getRegistryName()), text.getString(), (a, b) -> a + ", " + b);
                }
            }
            return out;
        }
    }
}
