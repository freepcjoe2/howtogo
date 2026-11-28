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
 * Always downloads matching dimensions automatically on multiplayer servers (never auto-overwriting
 * singleplayer worlds); OPs push updates manually via {@code /htg upload}.
 */
public final class RoadSyncClient {

    private static final long REQUEST_RETRY_MS = 10_000L;
    private static final AtomicInteger NEXT_UPLOAD_ID = new AtomicInteger(1);

    private static final Map<String, RoadSyncNet.ManifestEntry> SERVER_MANIFEST = new LinkedHashMap<>();
    private static final Map<String, String> SYNCED_HASHES = new HashMap<>();
    private static final Map<String, String> FAILED_HASHES = new HashMap<>();
    private static final Map<Integer, IncomingTransfer> INCOMING = new HashMap<>();

    private static Object activeConnection;
    private static boolean serverAvailable;
    private static boolean serverEnabled;
    private static String inFlightDimension;
    private static String inFlightSha;
    private static long inFlightSentAtMs;
    private static String pendingUploadDimension;
    private static String pendingUploadSha;

    private RoadSyncClient() {
    }

    public static void onClientTick() {
        Minecraft mc = Minecraft.getInstance();
        Object conn = mc.getConnection();
        if (conn == null) {
            if (activeConnection != null || serverAvailable) {
                resetSession();
            }
            return;
        }
        if (conn != activeConnection) {
            resetSession();
            activeConnection = conn;
        }
        if (mc.level == null) {
            return;
        }
        requestMissingIfNeeded(mc);
    }

    private static void resetSession() {
        activeConnection = null;
        serverAvailable = false;
        serverEnabled = false;
        SERVER_MANIFEST.clear();
        SYNCED_HASHES.clear();
        FAILED_HASHES.clear();
        INCOMING.clear();
        clearInFlight();
        pendingUploadDimension = null;
        pendingUploadSha = null;
    }

    private static void clearInFlight() {
        inFlightDimension = null;
        inFlightSha = null;
        inFlightSentAtMs = 0L;
    }

    public static void onManifest(RoadSyncNet.SyncManifestS2C msg) {
        Minecraft mc = Minecraft.getInstance();
        Object conn = mc.getConnection();
        if (conn != null && conn != activeConnection) {
            resetSession();
            activeConnection = conn;
        }
        serverAvailable = true;
        serverEnabled = msg.enabled();
        SERVER_MANIFEST.clear();
        for (RoadSyncNet.ManifestEntry entry : msg.entries()) {
            SERVER_MANIFEST.put(entry.dimensionId(), entry);
        }

        if (inFlightDimension != null) {
            RoadSyncNet.ManifestEntry activeEntry = SERVER_MANIFEST.get(inFlightDimension);
            if (activeEntry == null || !activeEntry.sha256().equals(inFlightSha)) {
                clearInFlight();
            }
        }
        FAILED_HASHES.entrySet().removeIf(failed -> {
            RoadSyncNet.ManifestEntry entry = SERVER_MANIFEST.get(failed.getKey());
            return entry == null || !entry.sha256().equals(failed.getValue());
        });

        requestMissingIfNeeded(mc);
    }

    private static void requestMissingIfNeeded(Minecraft mc) {
        // Never auto-overwrite singleplayer local roads.
        if (!serverAvailable || !serverEnabled || mc.hasSingleplayerServer() || mc.level == null) {
            return;
        }
        String dim = RoadStore.currentDimensionId();
        if (dim == null) {
            return;
        }
        RoadSyncNet.ManifestEntry entry = SERVER_MANIFEST.get(dim);
        if (entry == null) {
            return;
        }
        if (entry.sha256().equals(SYNCED_HASHES.get(dim))
                || entry.sha256().equals(FAILED_HASHES.get(dim))) {
            return;
        }
        String localSha = RoadStore.currentFileSha256(dim);
        if (entry.sha256().equals(localSha)) {
            SYNCED_HASHES.put(dim, entry.sha256());
            return;
        }
        long now = System.currentTimeMillis();
        if (dim.equals(inFlightDimension) && entry.sha256().equals(inFlightSha)
                && now - inFlightSentAtMs < REQUEST_RETRY_MS) {
            return;
        }
        inFlightDimension = dim;
        inFlightSha = entry.sha256();
        inFlightSentAtMs = now;
        RoadSyncNet.sendToServer(new RoadSyncNet.SyncRequestC2S(dim));
    }

    public static void onChunk(RoadSyncNet.SyncChunkS2C msg) {
        if (msg.totalChunks() <= 0 || msg.chunkIndex() < 0 || msg.chunkIndex() >= msg.totalChunks()) {
            INCOMING.remove(msg.transferId());
            if (msg.dimensionId() != null && msg.dimensionId().equals(inFlightDimension)) {
                clearInFlight();
            }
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
            if (msg.dimensionId().equals(inFlightDimension)) {
                clearInFlight();
            }
            return;
        }
        transfer.bytes.writeBytes(msg.data());
        transfer.nextIndex++;
        if (transfer.nextIndex < transfer.totalChunks) {
            return;
        }
        INCOMING.remove(msg.transferId());
        if (transfer.dimensionId.equals(inFlightDimension)) {
            clearInFlight();
        }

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
            FAILED_HASHES.put(transfer.dimensionId, transfer.sha256);
            HowToGo.LOGGER.warn("[HowToGo] sync | failed receiving roads for {}: {}",
                    transfer.dimensionId, e.toString());
            say(Component.translatable("command.howtogo.sync.receive_failed",
                    transfer.dimensionId, String.valueOf(e.getMessage())));
            return;
        }

        if (RoadStore.applySynced(transfer.dimensionId, raw, parsed)) {
            SYNCED_HASHES.put(transfer.dimensionId, transfer.sha256);
            FAILED_HASHES.remove(transfer.dimensionId);
            say(Component.translatable("command.howtogo.sync.applied",
                    transfer.dimensionId, parsed.nodeCount(), parsed.segmentCount()));
        }
    }

    public static void onUploadResult(RoadSyncNet.SyncUploadResultS2C msg) {
        if (msg.success() && pendingUploadDimension != null && pendingUploadSha != null) {
            SYNCED_HASHES.put(pendingUploadDimension, pendingUploadSha);
            FAILED_HASHES.remove(pendingUploadDimension);
        }
        pendingUploadDimension = null;
        pendingUploadSha = null;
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
        lines.add(Component.translatable("command.howtogo.sync.status.active", SERVER_MANIFEST.size()));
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

    public static Component uploadCurrent() {
        if (!serverAvailable) {
            return Component.translatable("command.howtogo.sync.status.unavailable");
        }
        if (!serverEnabled) {
            return Component.translatable("command.howtogo.sync.status.disabled");
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && !mc.player.hasPermissions(1)) {
            return Component.translatable("command.howtogo.sync.upload.op_required");
        }
        String dim = RoadStore.currentDimensionId();
        if (dim == null) {
            return Component.translatable("command.howtogo.sync.no_dimension");
        }
        RoadStore.saveNow();
        RoadNetwork network = RoadStore.get();
        if (network.nodeCount() == 0 && network.segmentCount() == 0 && network.divisionCount() == 0) {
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
        pendingUploadDimension = dim;
        pendingUploadSha = RoadSyncCodec.sha256Hex(raw);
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
