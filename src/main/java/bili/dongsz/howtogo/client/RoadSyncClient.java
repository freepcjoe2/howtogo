package bili.dongsz.howtogo.client;

import bili.dongsz.howtogo.HowToGo;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.road.RoadStorage;
import bili.dongsz.howtogo.sync.RoadSyncCodec;
import bili.dongsz.howtogo.sync.RoadSyncConfig;
import bili.dongsz.howtogo.sync.RoadSyncNet;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Client-side state for server road network synchronization.
 * Automatically pulls matching dimensions when connected to a server that has sync data, unless
 * paused by the player via {@code /htg sync pause}.
 */
public final class RoadSyncClient {

    private static final AtomicInteger NEXT_UPLOAD_ID = new AtomicInteger(1);

    private static final Map<String, RoadSyncNet.ManifestEntry> SERVER_MANIFEST = new LinkedHashMap<>();
    private static final Map<String, String> SYNCED_HASHES = new HashMap<>();
    private static final Map<Integer, IncomingTransfer> INCOMING = new HashMap<>();

    private static Object activeConnection;
    private static boolean serverAvailable;
    private static boolean serverEnabled;
    private static boolean paused;

    private RoadSyncClient() {
    }

    public static void onClientTick() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.getConnection() == null) {
            resetSession();
            return;
        }
        Object conn = mc.getConnection();
        if (conn != activeConnection) {
            resetSession();
            activeConnection = conn;
        }
    }

    private static void resetSession() {
        activeConnection = null;
        serverAvailable = false;
        serverEnabled = false;
        paused = false;
        SERVER_MANIFEST.clear();
        SYNCED_HASHES.clear();
        INCOMING.clear();
    }

    public static void onManifest(RoadSyncNet.SyncManifestS2C msg) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() != null) {
            activeConnection = mc.getConnection();
        }
        serverAvailable = true;
        serverEnabled = msg.enabled();
        SERVER_MANIFEST.clear();
        for (RoadSyncNet.ManifestEntry entry : msg.entries()) {
            SERVER_MANIFEST.put(entry.dimensionId(), entry);
        }

        // Never auto-overwrite singleplayer local roads; singleplayer users can still use /htg sync pull.
        if (!serverEnabled || paused || mc.hasSingleplayerServer()) {
            return;
        }
        String dim = RoadStore.currentDimensionId();
        if (dim == null) {
            return;
        }
        RoadSyncNet.ManifestEntry entry = SERVER_MANIFEST.get(dim);
        if (entry != null && !entry.sha256().equals(SYNCED_HASHES.get(dim))) {
            RoadSyncNet.sendToServer(new RoadSyncNet.SyncRequestC2S(dim));
        }
    }

    public static void onChunk(RoadSyncNet.SyncChunkS2C msg) {
        if (msg.totalChunks() <= 0 || msg.chunkIndex() < 0 || msg.chunkIndex() >= msg.totalChunks()) {
            INCOMING.remove(msg.transferId());
            return;
        }
        IncomingTransfer transfer = INCOMING.get(msg.transferId());
        if (transfer == null || !transfer.dimensionId.equals(msg.dimensionId())
                || !transfer.sha256.equals(msg.sha256())
                || transfer.totalChunks != msg.totalChunks()) {
            transfer = new IncomingTransfer(msg.dimensionId(), msg.sha256(), msg.totalChunks());
            INCOMING.put(msg.transferId(), transfer);
        }
        if (msg.chunkIndex() != transfer.nextIndex) {
            INCOMING.remove(msg.transferId());
            return;
        }
        transfer.bytes.writeBytes(msg.data());
        transfer.nextIndex++;
        if (transfer.nextIndex < transfer.totalChunks) {
            return;
        }
        INCOMING.remove(msg.transferId());

        int maxBytes = RoadSyncConfig.maxNetworkBytes();
        byte[] raw;
        RoadNetwork parsed;
        try {
            raw = RoadSyncCodec.gunzip(transfer.bytes.toByteArray(), maxBytes);
            String sha = RoadSyncCodec.sha256Hex(raw);
            if (!sha.equals(transfer.sha256)) {
                throw new IOException("SHA-256 mismatch");
            }
            parsed = RoadStorage.parseJson(new String(raw, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            HowToGo.LOGGER.warn("[HowToGo] sync | failed receiving roads for {}: {}",
                    transfer.dimensionId, e.toString());
            say(Component.translatable("command.howtogo.sync.receive_failed",
                    transfer.dimensionId, String.valueOf(e.getMessage())));
            return;
        }

        if (RoadStore.applySynced(transfer.dimensionId, raw, parsed)) {
            SYNCED_HASHES.put(transfer.dimensionId, transfer.sha256);
            say(Component.translatable("command.howtogo.sync.applied",
                    transfer.dimensionId, parsed.nodeCount(), parsed.segmentCount()));
        }
    }

    public static void onUploadResult(RoadSyncNet.SyncUploadResultS2C msg) {
        Component text = switch (msg.messageKey()) {
            case "command.howtogo.sync.upload.done" ->
                    Component.translatable(msg.messageKey(), msg.arg1(), msg.arg2());
            case "command.howtogo.sync.upload.no_permission",
                    "command.howtogo.sync.upload.invalid",
                    "command.howtogo.sync.upload.too_large",
                    "command.howtogo.sync.upload.failed" ->
                    Component.translatable(msg.messageKey(), msg.arg1());
            default -> Component.translatable(msg.messageKey());
        };
        say(text);
    }

    public static List<Component> statusLines() {
        List<Component> lines = new ArrayList<>();
        if (!serverAvailable) {
            lines.add(Component.translatable("command.howtogo.sync.status.unavailable"));
            return lines;
        }
        if (!serverEnabled) {
            lines.add(Component.translatable("command.howtogo.sync.status.disabled"));
            return lines;
        }
        lines.add(Component.translatable(paused
                ? "command.howtogo.sync.status.paused"
                : "command.howtogo.sync.status.active", SERVER_MANIFEST.size()));
        String currentDim = RoadStore.currentDimensionId();
        for (RoadSyncNet.ManifestEntry entry : SERVER_MANIFEST.values()) {
            boolean synced = entry.sha256().equals(SYNCED_HASHES.get(entry.dimensionId()));
            String stateKey = synced ? "command.howtogo.sync.state.synced" : "command.howtogo.sync.state.pending";
            String marker = entry.dimensionId().equals(currentDim) ? " *" : "";
            lines.add(Component.translatable("command.howtogo.sync.status.entry",
                    entry.dimensionId() + marker,
                    entry.nodeCount(),
                    entry.segmentCount(),
                    MapDataTransfer.humanSize(entry.rawBytes()),
                    Component.translatable(stateKey)));
        }
        return lines;
    }

    public static Component pullNow() {
        if (!serverAvailable) {
            return Component.translatable("command.howtogo.sync.status.unavailable");
        }
        if (!serverEnabled) {
            return Component.translatable("command.howtogo.sync.status.disabled");
        }
        paused = false;
        String dim = RoadStore.currentDimensionId();
        if (dim == null) {
            return Component.translatable("command.howtogo.sync.no_dimension");
        }
        if (!SERVER_MANIFEST.containsKey(dim)) {
            return Component.translatable("command.howtogo.sync.no_server_dimension", dim);
        }
        RoadSyncNet.sendToServer(new RoadSyncNet.SyncRequestC2S(dim));
        return Component.translatable("command.howtogo.sync.pulling", dim);
    }

    public static Component pause() {
        paused = true;
        return Component.translatable("command.howtogo.sync.paused");
    }

    public static Component uploadCurrent() {
        if (!serverAvailable) {
            return Component.translatable("command.howtogo.sync.status.unavailable");
        }
        if (!serverEnabled) {
            return Component.translatable("command.howtogo.sync.status.disabled");
        }
        String dim = RoadStore.currentDimensionId();
        if (dim == null) {
            return Component.translatable("command.howtogo.sync.no_dimension");
        }
        RoadStore.saveNow();
        RoadNetwork network = RoadStore.get();
        if (network.nodeCount() == 0 && network.segmentCount() == 0) {
            return Component.translatable("command.howtogo.sync.upload.empty");
        }
        byte[] raw = RoadStorage.toJson(network).getBytes(StandardCharsets.UTF_8);
        int maxBytes = RoadSyncConfig.maxNetworkBytes();
        if (raw.length > maxBytes) {
            return Component.translatable("command.howtogo.sync.upload.too_large",
                    Integer.toString(maxBytes));
        }
        byte[] gz;
        try {
            gz = RoadSyncCodec.gzip(raw);
        } catch (IOException e) {
            return Component.translatable("command.howtogo.sync.upload.failed", e.toString());
        }
        int totalChunks = Math.max(1, (gz.length + RoadSyncCodec.CHUNK_SIZE - 1) / RoadSyncCodec.CHUNK_SIZE);
        int transferId = NEXT_UPLOAD_ID.getAndIncrement();
        for (int i = 0; i < totalChunks; i++) {
            int start = i * RoadSyncCodec.CHUNK_SIZE;
            int end = Math.min(gz.length, start + RoadSyncCodec.CHUNK_SIZE);
            byte[] slice = Arrays.copyOfRange(gz, start, end);
            RoadSyncNet.sendToServer(new RoadSyncNet.SyncUploadChunkC2S(
                    transferId, dim, i, totalChunks, slice));
        }
        return Component.translatable("command.howtogo.sync.upload.sending", dim,
                network.nodeCount(), network.segmentCount());
    }

    private static void say(Component message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.sendSystemMessage(message);
        }
    }

    private static final class IncomingTransfer {
        final String dimensionId;
        final String sha256;
        final int totalChunks;
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int nextIndex;

        IncomingTransfer(String dimensionId, String sha256, int totalChunks) {
            this.dimensionId = dimensionId;
            this.sha256 = sha256;
            this.totalChunks = totalChunks;
        }
    }
}
