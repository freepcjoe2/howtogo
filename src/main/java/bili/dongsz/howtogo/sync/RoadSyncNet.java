package bili.dongsz.howtogo.sync;

import bili.dongsz.howtogo.HowToGo;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Optional Forge SimpleChannel for server-to-client road network sync.
 * Both client and server accept missing channels so modded clients can still join vanilla/unmodded
 * servers and vice versa.
 */
public final class RoadSyncNet {

    private static final String PROTOCOL_VERSION = "1";

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(HowToGo.MODID, "sync"),
            () -> PROTOCOL_VERSION,
            NetworkRegistry.acceptMissingOr(PROTOCOL_VERSION),
            NetworkRegistry.acceptMissingOr(PROTOCOL_VERSION));

    private static boolean registered;

    private RoadSyncNet() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        int id = 0;

        CHANNEL.registerMessage(id++, SyncManifestS2C.class,
                SyncManifestS2C::encode, SyncManifestS2C::decode, SyncManifestS2C::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));

        CHANNEL.registerMessage(id++, SyncRequestC2S.class,
                SyncRequestC2S::encode, SyncRequestC2S::decode, SyncRequestC2S::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));

        CHANNEL.registerMessage(id++, SyncChunkS2C.class,
                SyncChunkS2C::encode, SyncChunkS2C::decode, SyncChunkS2C::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));

        CHANNEL.registerMessage(id++, SyncUploadChunkC2S.class,
                SyncUploadChunkC2S::encode, SyncUploadChunkC2S::decode, SyncUploadChunkC2S::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));

        CHANNEL.registerMessage(id++, SyncUploadResultS2C.class,
                SyncUploadResultS2C::encode, SyncUploadResultS2C::decode, SyncUploadResultS2C::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
    }

    public static boolean isRemotePresent(ServerPlayer player) {
        if (player == null || player.connection == null) {
            return false;
        }
        Connection conn = player.connection.connection;
        return conn != null && CHANNEL.isRemotePresent(conn);
    }

    public static void sendToPlayer(ServerPlayer player, Object packet) {
        if (isRemotePresent(player)) {
            CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), packet);
        }
    }

    public static void sendToServer(Object packet) {
        CHANNEL.sendToServer(packet);
    }

    public record ManifestEntry(String dimensionId, String sha256, int rawBytes, int nodeCount, int segmentCount) {
    }

    public record SyncManifestS2C(boolean enabled, List<ManifestEntry> entries) {

        static void encode(SyncManifestS2C msg, FriendlyByteBuf buf) {
            buf.writeBoolean(msg.enabled);
            buf.writeVarInt(msg.entries.size());
            for (ManifestEntry entry : msg.entries) {
                buf.writeUtf(entry.dimensionId, 256);
                buf.writeUtf(entry.sha256, 64);
                buf.writeVarInt(entry.rawBytes);
                buf.writeVarInt(entry.nodeCount);
                buf.writeVarInt(entry.segmentCount);
            }
        }

        static SyncManifestS2C decode(FriendlyByteBuf buf) {
            boolean enabled = buf.readBoolean();
            int count = Math.min(256, Math.max(0, buf.readVarInt()));
            List<ManifestEntry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String dim = buf.readUtf(256);
                String hash = buf.readUtf(64);
                int rawBytes = buf.readVarInt();
                int nodes = buf.readVarInt();
                int segments = buf.readVarInt();
                entries.add(new ManifestEntry(dim, hash, rawBytes, nodes, segments));
            }
            return new SyncManifestS2C(enabled, entries);
        }

        static void handle(SyncManifestS2C msg, Supplier<NetworkEvent.Context> ctxSupplier) {
            NetworkEvent.Context ctx = ctxSupplier.get();
            ctx.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> bili.dongsz.howtogo.client.RoadSyncClient.onManifest(msg)));
            ctx.setPacketHandled(true);
        }
    }

    public record SyncRequestC2S(String dimensionId) {

        static void encode(SyncRequestC2S msg, FriendlyByteBuf buf) {
            buf.writeUtf(msg.dimensionId, 256);
        }

        static SyncRequestC2S decode(FriendlyByteBuf buf) {
            return new SyncRequestC2S(buf.readUtf(256));
        }

        static void handle(SyncRequestC2S msg, Supplier<NetworkEvent.Context> ctxSupplier) {
            NetworkEvent.Context ctx = ctxSupplier.get();
            ctx.enqueueWork(() -> RoadSyncServer.onRequest(ctx.getSender(), msg));
            ctx.setPacketHandled(true);
        }
    }

    public record SyncChunkS2C(int transferId, String dimensionId, String sha256,
                               int chunkIndex, int totalChunks, byte[] data) {

        static void encode(SyncChunkS2C msg, FriendlyByteBuf buf) {
            buf.writeVarInt(msg.transferId);
            buf.writeUtf(msg.dimensionId, 256);
            buf.writeUtf(msg.sha256, 64);
            buf.writeVarInt(msg.chunkIndex);
            buf.writeVarInt(msg.totalChunks);
            buf.writeByteArray(msg.data);
        }

        static SyncChunkS2C decode(FriendlyByteBuf buf) {
            int transferId = buf.readVarInt();
            String dim = buf.readUtf(256);
            String sha = buf.readUtf(64);
            int chunkIndex = buf.readVarInt();
            int totalChunks = buf.readVarInt();
            byte[] data = buf.readByteArray(RoadSyncCodec.MAX_WIRE_CHUNK_BYTES);
            return new SyncChunkS2C(transferId, dim, sha, chunkIndex, totalChunks, data);
        }

        static void handle(SyncChunkS2C msg, Supplier<NetworkEvent.Context> ctxSupplier) {
            NetworkEvent.Context ctx = ctxSupplier.get();
            ctx.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> bili.dongsz.howtogo.client.RoadSyncClient.onChunk(msg)));
            ctx.setPacketHandled(true);
        }
    }

    public record SyncUploadChunkC2S(int transferId, String dimensionId,
                                     int chunkIndex, int totalChunks, byte[] data) {

        static void encode(SyncUploadChunkC2S msg, FriendlyByteBuf buf) {
            buf.writeVarInt(msg.transferId);
            buf.writeUtf(msg.dimensionId, 256);
            buf.writeVarInt(msg.chunkIndex);
            buf.writeVarInt(msg.totalChunks);
            buf.writeByteArray(msg.data);
        }

        static SyncUploadChunkC2S decode(FriendlyByteBuf buf) {
            int transferId = buf.readVarInt();
            String dim = buf.readUtf(256);
            int chunkIndex = buf.readVarInt();
            int totalChunks = buf.readVarInt();
            byte[] data = buf.readByteArray(RoadSyncCodec.MAX_WIRE_CHUNK_BYTES);
            return new SyncUploadChunkC2S(transferId, dim, chunkIndex, totalChunks, data);
        }

        static void handle(SyncUploadChunkC2S msg, Supplier<NetworkEvent.Context> ctxSupplier) {
            NetworkEvent.Context ctx = ctxSupplier.get();
            ctx.enqueueWork(() -> RoadSyncServer.onUploadChunk(ctx.getSender(), msg));
            ctx.setPacketHandled(true);
        }
    }

    public record SyncUploadResultS2C(boolean success, String messageKey, String arg1, String arg2) {

        static void encode(SyncUploadResultS2C msg, FriendlyByteBuf buf) {
            buf.writeBoolean(msg.success);
            buf.writeUtf(msg.messageKey, 128);
            buf.writeUtf(msg.arg1, 256);
            buf.writeUtf(msg.arg2, 256);
        }

        static SyncUploadResultS2C decode(FriendlyByteBuf buf) {
            boolean success = buf.readBoolean();
            String key = buf.readUtf(128);
            String a1 = buf.readUtf(256);
            String a2 = buf.readUtf(256);
            return new SyncUploadResultS2C(success, key, a1, a2);
        }

        static void handle(SyncUploadResultS2C msg, Supplier<NetworkEvent.Context> ctxSupplier) {
            NetworkEvent.Context ctx = ctxSupplier.get();
            ctx.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> bili.dongsz.howtogo.client.RoadSyncClient.onUploadResult(msg)));
            ctx.setPacketHandled(true);
        }
    }
}
