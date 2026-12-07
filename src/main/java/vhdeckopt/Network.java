package vhdeckopt;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import vhdeckopt.client.ClientHooks;
import vhdeckopt.vault.VaultAdapter;

/**
 * Messages between the client and a server that has the mod. On the main
 * channel: applying a layout (the client asks, the server answers). On the
 * binder channel: reading every card in the open binder, so the player need
 * not flip through its pages. On the cores channel: reading the deck cores in
 * the first chest beside the binder. Every channel is optional on both sides,
 * so a client with the mod can join a server without it (Apply is then
 * unavailable and the binder is read page by page) and the other way round.
 * Each feature has its own channel so a server with an older copy of the mod,
 * which does not know its messages, is simply seen as not having it.
 */
public final class Network {
    private static final Logger LOGGER = LogManager.getLogger("vhdeckoptimizer");
    private static final int MAX_SLOTS = 54;

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
        new ResourceLocation(VhDeckOptimizer.MOD_ID, "main"), () -> "1", version -> true, version -> true);
    public static final SimpleChannel BINDER = NetworkRegistry.newSimpleChannel(
        new ResourceLocation(VhDeckOptimizer.MOD_ID, "binder"), () -> "1", version -> true, version -> true);
    public static final SimpleChannel CORES = NetworkRegistry.newSimpleChannel(
        new ResourceLocation(VhDeckOptimizer.MOD_ID, "cores"), () -> "1", version -> true, version -> true);
    /**
     * Which version of these messages each side speaks. Bump it whenever a
     * message changes shape. A client and server that differ still connect
     * (nobody is refused), but Apply is greyed out with the reason; see Hello.
     */
    public static final int PROTOCOL = 2;
    /** Its own channel, so a server from before the check simply does not have it. */
    public static final SimpleChannel HELLO = NetworkRegistry.newSimpleChannel(
        new ResourceLocation(VhDeckOptimizer.MOD_ID, "hello"), () -> "1", version -> true, version -> true);
    /** More cores than a chest holds: a message claiming more is refused. */
    private static final int MAX_CORES = 1_000;
    /** Cards per binder message, well under the game's size limit for one message even for cards with a lot of data. */
    private static final int CARDS_PER_PART = 32;
    /** More cards than any binder holds: a message claiming more is refused. */
    private static final int MAX_BINDER_CARDS = 100_000;

    private Network() {
    }

    public static void register() {
        CHANNEL.registerMessage(0, Apply.class, Apply::write, Apply::read, Apply::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(1, Result.class, Result::write, Result::read, Result::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        BINDER.registerMessage(0, BinderRequest.class, BinderRequest::write, BinderRequest::read, BinderRequest::handle,
            Optional.of(NetworkDirection.PLAY_TO_SERVER));
        BINDER.registerMessage(1, BinderPart.class, BinderPart::write, BinderPart::read, BinderPart::handle,
            Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CORES.registerMessage(0, CoresRequest.class, CoresRequest::write, CoresRequest::read, CoresRequest::handle,
            Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CORES.registerMessage(1, ChestCores.class, ChestCores::write, ChestCores::read, ChestCores::handle,
            Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        HELLO.registerMessage(0, Hello.class, Hello::write, Hello::read, Hello::handle, Optional.empty());
    }

    /**
     * Both ways: which PROTOCOL the sender speaks. The client says hello when a
     * binder opens; the server answers with its own. The client greys Apply
     * out unless they match.
     */
    public record Hello(int protocol) {
        void write(FriendlyByteBuf buffer) {
            buffer.writeVarInt(this.protocol);
        }

        static Hello read(FriendlyByteBuf buffer) {
            return new Hello(buffer.readVarInt());
        }

        void handle(Supplier<NetworkEvent.Context> context) {
            NetworkEvent.Context ctx = context.get();
            ServerPlayer player = ctx.getSender();
            if (player != null) {
                ctx.enqueueWork(() -> HELLO.send(PacketDistributor.PLAYER.with(() -> player), new Hello(PROTOCOL)));
            } else {
                ctx.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClientHooks.serverProtocol(this.protocol)));
            }
            ctx.setPacketHandled(true);
        }
    }

    /** Client to server: send me the deck cores in the first chest beside this open binder. */
    public record CoresRequest(int containerId) {
        void write(FriendlyByteBuf buffer) {
            buffer.writeVarInt(this.containerId);
        }

        static CoresRequest read(FriendlyByteBuf buffer) {
            return new CoresRequest(buffer.readVarInt());
        }

        void handle(Supplier<NetworkEvent.Context> context) {
            context.get().enqueueWork(() -> {
                ServerPlayer player = context.get().getSender();
                if (player == null) {
                    return;
                }
                VaultAdapter.ChestCores found;
                try {
                    found = VaultAdapter.chestCores(player, this.containerId);
                } catch (RuntimeException e) {
                    LOGGER.error("Looking for cores beside the card binder for {} failed", player.getGameProfile().getName(), e);
                    return;
                }
                // Always answered, so the client knows the search is done (no chest: no cores, where = "").
                CORES.send(PacketDistributor.PLAYER.with(() -> player), new ChestCores(this.containerId,
                    found == null ? "" : found.where(), found == null ? List.of() : found.cores()));
            });
            context.get().setPacketHandled(true);
        }
    }

    /** Server to client: the cores in the first chest beside the binder, and where it is ("" if none was found). */
    public record ChestCores(int containerId, String where, List<ItemStack> cores) {
        void write(FriendlyByteBuf buffer) {
            buffer.writeVarInt(this.containerId);
            buffer.writeUtf(this.where, 128);
            buffer.writeVarInt(this.cores.size());
            for (ItemStack core : this.cores) {
                buffer.writeNbt(core.save(new CompoundTag()));
            }
        }

        static ChestCores read(FriendlyByteBuf buffer) {
            int containerId = buffer.readVarInt();
            String where = buffer.readUtf(128);
            int size = buffer.readVarInt();
            if (size < 0 || size > MAX_CORES) {
                throw new IllegalArgumentException("Bad core count " + size);
            }
            List<ItemStack> cores = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                CompoundTag tag = buffer.readNbt();
                if (tag != null) {
                    cores.add(ItemStack.of(tag));
                }
            }
            return new ChestCores(containerId, where, cores);
        }

        void handle(Supplier<NetworkEvent.Context> context) {
            context.get().enqueueWork(() ->
                DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClientHooks.chestCores(this.containerId, this.where, this.cores)));
            context.get().setPacketHandled(true);
        }
    }

    /** Client to server: send me every card in this open binder. */
    public record BinderRequest(int containerId) {
        void write(FriendlyByteBuf buffer) {
            buffer.writeVarInt(this.containerId);
        }

        static BinderRequest read(FriendlyByteBuf buffer) {
            return new BinderRequest(buffer.readVarInt());
        }

        void handle(Supplier<NetworkEvent.Context> context) {
            context.get().enqueueWork(() -> {
                ServerPlayer player = context.get().getSender();
                if (player == null) {
                    return;
                }
                List<VaultAdapter.Seen> cards;
                try {
                    cards = VaultAdapter.binderCards(player, this.containerId);
                } catch (RuntimeException e) {
                    LOGGER.error("Reading the card binder for {} failed", player.getGameProfile().getName(), e);
                    return;
                }
                if (cards == null) {
                    return;
                }
                // In parts, so a full binder never makes one message too big. An empty binder still gets one (empty) part.
                for (int start = 0; start == 0 || start < cards.size(); start += CARDS_PER_PART) {
                    List<VaultAdapter.Seen> part = cards.subList(start, Math.min(cards.size(), start + CARDS_PER_PART));
                    BINDER.send(PacketDistributor.PLAYER.with(() -> player), new BinderPart(this.containerId, cards.size(), new ArrayList<>(part)));
                }
            });
            context.get().setPacketHandled(true);
        }
    }

    /** Server to client: some of the cards in the open binder (total: how many there are in all). */
    public record BinderPart(int containerId, int total, List<VaultAdapter.Seen> cards) {
        void write(FriendlyByteBuf buffer) {
            buffer.writeVarInt(this.containerId);
            buffer.writeVarInt(this.total);
            buffer.writeVarInt(this.cards.size());
            for (VaultAdapter.Seen card : this.cards) {
                buffer.writeVarInt(card.index());
                buffer.writeNbt(card.stack().save(new CompoundTag()));
            }
        }

        static BinderPart read(FriendlyByteBuf buffer) {
            int containerId = buffer.readVarInt();
            int total = buffer.readVarInt();
            int size = buffer.readVarInt();
            if (total < 0 || total > MAX_BINDER_CARDS || size < 0 || size > CARDS_PER_PART) {
                throw new IllegalArgumentException("Bad binder part: " + size + " of " + total);
            }
            List<VaultAdapter.Seen> cards = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                int index = buffer.readVarInt();
                CompoundTag tag = buffer.readNbt();
                cards.add(new VaultAdapter.Seen(index, tag == null ? ItemStack.EMPTY : ItemStack.of(tag)));
            }
            return new BinderPart(containerId, total, cards);
        }

        void handle(Supplier<NetworkEvent.Context> context) {
            context.get().enqueueWork(() ->
                DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClientHooks.binderPart(this.containerId, this.total, this.cards)));
            context.get().setPacketHandled(true);
        }
    }

    /**
     * Client to server: with this binder open, make one of my decks match this
     * layout. where: the binder's slot, the Curio slot or an inventory slot (see
     * VaultAdapter.WHERE_BINDER); expected: the deck's cards as the client saw them.
     */
    public record Apply(int containerId, int where, List<VaultAdapter.Wanted> expected, List<VaultAdapter.Wanted> layout) {
        void write(FriendlyByteBuf buffer) {
            buffer.writeVarInt(this.containerId);
            buffer.writeVarInt(this.where);
            writeSlots(buffer, this.expected);
            writeSlots(buffer, this.layout);
        }

        private static void writeSlots(FriendlyByteBuf buffer, List<VaultAdapter.Wanted> slots) {
            buffer.writeVarInt(slots.size());
            for (VaultAdapter.Wanted slot : slots) {
                buffer.writeVarInt(slot.x());
                buffer.writeVarInt(slot.y());
                buffer.writeNbt(slot.card());
            }
        }

        private static List<VaultAdapter.Wanted> readSlots(FriendlyByteBuf buffer) {
            int size = buffer.readVarInt();
            if (size < 0 || size > MAX_SLOTS) {
                throw new IllegalArgumentException("Bad layout size " + size);
            }
            List<VaultAdapter.Wanted> slots = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                int x = buffer.readVarInt();
                int y = buffer.readVarInt();
                CompoundTag card = buffer.readNbt();
                slots.add(new VaultAdapter.Wanted(x, y, card));
            }
            return slots;
        }

        static Apply read(FriendlyByteBuf buffer) {
            try {
                int containerId = buffer.readVarInt();
                int where = buffer.readVarInt();
                List<VaultAdapter.Wanted> expected = readSlots(buffer);
                return new Apply(containerId, where, expected, readSlots(buffer));
            } catch (RuntimeException e) {
                // A client on another version of this mod, with Apply in another shape: answered
                // politely in handle, rather than the connection dropping on a bad packet.
                buffer.skipBytes(buffer.readableBytes());
                return new Apply(-1, VaultAdapter.WHERE_NOWHERE, List.of(), null);
            }
        }

        void handle(Supplier<NetworkEvent.Context> context) {
            context.get().enqueueWork(() -> {
                ServerPlayer player = context.get().getSender();
                if (player == null) {
                    return;
                }
                String refused;
                if (this.layout == null) {
                    CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), new Result(false,
                        "Your copy of the deck optimiser does not match the server's: put the same jar on both."));
                    return;
                }
                try {
                    refused = VaultAdapter.apply(player, this.containerId, this.where, this.expected, this.layout);
                } catch (RuntimeException e) {
                    LOGGER.error("Applying a deck layout for {} failed", player.getGameProfile().getName(), e);
                    refused = "Server error: " + e;
                }
                CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), new Result(refused == null, refused == null ? "Layout applied." : refused));
            });
            context.get().setPacketHandled(true);
        }
    }

    /** Server to client: whether the layout was applied, and if not, why. */
    public record Result(boolean applied, String text) {
        void write(FriendlyByteBuf buffer) {
            buffer.writeBoolean(this.applied);
            buffer.writeUtf(this.text, 512);
        }

        static Result read(FriendlyByteBuf buffer) {
            return new Result(buffer.readBoolean(), buffer.readUtf(512));
        }

        void handle(Supplier<NetworkEvent.Context> context) {
            context.get().enqueueWork(() ->
                DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClientHooks.applyResult(this.applied, this.text)));
            context.get().setPacketHandled(true);
        }
    }
}
