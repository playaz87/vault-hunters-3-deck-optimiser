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
 * not flip through its pages. Both channels are optional on both sides, so a
 * client with the mod can join a server without it (Apply is then unavailable
 * and the binder is read page by page) and the other way round. The binder
 * channel is separate so a server with an older copy of the mod, which does
 * not know these messages, is simply seen as not having it.
 */
public final class Network {
    private static final Logger LOGGER = LogManager.getLogger("vhdeckoptimizer");
    private static final int MAX_SLOTS = 54;

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
        new ResourceLocation(VhDeckOptimizer.MOD_ID, "main"), () -> "1", version -> true, version -> true);
    public static final SimpleChannel BINDER = NetworkRegistry.newSimpleChannel(
        new ResourceLocation(VhDeckOptimizer.MOD_ID, "binder"), () -> "1", version -> true, version -> true);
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

    /** Client to server: make the deck in this open binder match this layout. */
    public record Apply(int containerId, List<VaultAdapter.Wanted> layout) {
        void write(FriendlyByteBuf buffer) {
            buffer.writeVarInt(this.containerId);
            buffer.writeVarInt(this.layout.size());
            for (VaultAdapter.Wanted slot : this.layout) {
                buffer.writeVarInt(slot.x());
                buffer.writeVarInt(slot.y());
                buffer.writeNbt(slot.card());
            }
        }

        static Apply read(FriendlyByteBuf buffer) {
            int containerId = buffer.readVarInt();
            int size = buffer.readVarInt();
            if (size < 0 || size > MAX_SLOTS) {
                throw new IllegalArgumentException("Bad layout size " + size);
            }
            List<VaultAdapter.Wanted> layout = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                int x = buffer.readVarInt();
                int y = buffer.readVarInt();
                CompoundTag card = buffer.readNbt();
                layout.add(new VaultAdapter.Wanted(x, y, card));
            }
            return new Apply(containerId, layout);
        }

        void handle(Supplier<NetworkEvent.Context> context) {
            context.get().enqueueWork(() -> {
                ServerPlayer player = context.get().getSender();
                if (player == null) {
                    return;
                }
                String refused;
                try {
                    refused = VaultAdapter.apply(player, this.containerId, this.layout);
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
