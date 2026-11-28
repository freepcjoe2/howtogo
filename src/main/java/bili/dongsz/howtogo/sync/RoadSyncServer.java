package bili.dongsz.howtogo.sync;

import bili.dongsz.howtogo.GamePaths;
import bili.dongsz.howtogo.HowToGo;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.road.RoadStorage;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Server-side road store and hot-reload broadcaster.
 * Reads per-dimension JSON road networks from config/howtogo/server/, polls for changes, serves
 * downloads on request, and accepts OP uploads. Safe on dedicated servers (zero client imports).
 */
public final class RoadSyncServer {

    private static final String DIMENSIONS_FILE = "dimensions.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type DIMENSIONS_TYPE = new TypeToken<Map<String, String>>() { }.getType();

    private static final AtomicInteger NEXT_TRANSFER_ID = new AtomicInteger(1);

    private static final Map<String, StoredDimension> DIMENSIONS = new LinkedHashMap<>();
    private static final Map<UUID, UploadBuffer> UPLOADS = new HashMap<>();

    private static MinecraftServer activeServer;
    private static int tickCounter;
    private static boolean registered;

    private RoadSyncServer() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        MinecraftForge.EVENT_BUS.addListener(RoadSyncServer::onServerStarted);
        MinecraftForge.EVENT_BUS.addListener(RoadSyncServer::onServerStopping);
        MinecraftForge.EVENT_BUS.addListener(RoadSyncServer::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(RoadSyncServer::onPlayerLogin);
        MinecraftForge.EVENT_BUS.addListener(RoadSyncServer::onPlayerChangedDimension);
        MinecraftForge.EVENT_BUS.addListener(RoadSyncServer::onPlayerLogout);
    }

    public static Path serverDirectory() {
        return GamePaths.modConfigDir().resolve("server");
    }

    /** Immutable snapshot of one server road dimension for HTTPS web export. */
    public record ExportedRoadData(String dimensionId, String sha256, byte[] rawBytes,
                                   int nodeCount, int segmentCount) {
    }

    /**
     * Rescans config/howtogo/server/ on the server thread and returns an immutable copy of all
     * loaded dimension road networks so background export threads never contend on DIMENSIONS.
     */
    public static synchronized Map<String, ExportedRoadData> snapshotRoadsForExport() {
        rescan(false);
        if (DIMENSIONS.isEmpty()) {
            return Map.of();
        }
        Map<String, ExportedRoadData> copy = new LinkedHashMap<>(DIMENSIONS.size());
        for (Map.Entry<String, StoredDimension> entry : DIMENSIONS.entrySet()) {
            StoredDimension dim = entry.getValue();
            copy.put(entry.getKey(), new ExportedRoadData(
                    dim.dimensionId,
                    dim.sha256,
                    dim.rawBytes.clone(),
                    dim.nodeCount,
                    dim.segmentCount));
        }
        return copy;
    }

    private static void onServerStarted(ServerStartedEvent event) {
        activeServer = event.getServer();
        tickCounter = 0;
        DIMENSIONS.clear();
        UPLOADS.clear();
        try {
            Files.createDirectories(serverDirectory());
        } catch (IOException e) {
            HowToGo.LOGGER.warn("[HowToGo] sync | could not create {}: {}",
                    serverDirectory(), e.toString());
        }
        rescan(false);
        if (!DIMENSIONS.isEmpty()) {
            HowToGo.LOGGER.info("[HowToGo] sync | loaded {} server road dimension(s) from {}",
                    DIMENSIONS.size(), serverDirectory());
        }
    }

    private static void onServerStopping(ServerStoppingEvent event) {
        activeServer = null;
        DIMENSIONS.clear();
        UPLOADS.clear();
        tickCounter = 0;
    }

    private static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || activeServer == null || !RoadSyncConfig.enabled()) {
            return;
        }
        int intervalTicks = Math.max(20, RoadSyncConfig.pollIntervalSeconds() * 20);
        tickCounter++;
        if (tickCounter < intervalTicks) {
            return;
        }
        tickCounter = 0;
        rescan(true);
    }

    private static void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            sendManifest(player);
        }
    }

    private static void onPlayerChangedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            sendManifest(player);
        }
    }

    private static void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        UPLOADS.remove(event.getEntity().getUUID());
    }

    static void onRequest(ServerPlayer player, RoadSyncNet.SyncRequestC2S msg) {
        if (player == null || !RoadSyncConfig.enabled()) {
            return;
        }
        StoredDimension stored = DIMENSIONS.get(msg.dimensionId());
        if (stored == null) {
            return;
        }
        byte[] gz = stored.gzipBytes;
        int totalChunks = Math.max(1, (gz.length + RoadSyncCodec.CHUNK_SIZE - 1) / RoadSyncCodec.CHUNK_SIZE);
        int transferId = NEXT_TRANSFER_ID.getAndIncrement();
        for (int i = 0; i < totalChunks; i++) {
            int start = i * RoadSyncCodec.CHUNK_SIZE;
            int end = Math.min(gz.length, start + RoadSyncCodec.CHUNK_SIZE);
            byte[] slice = Arrays.copyOfRange(gz, start, end);
            RoadSyncNet.sendToPlayer(player, new RoadSyncNet.SyncChunkS2C(
                    transferId, stored.dimensionId, stored.sha256, i, totalChunks, slice));
        }
    }

    static void onUploadChunk(ServerPlayer player, RoadSyncNet.SyncUploadChunkC2S msg) {
        if (player == null) {
            return;
        }
        UUID playerId = player.getUUID();
        if (!RoadSyncConfig.enabled()) {
            UPLOADS.remove(playerId);
            if (msg.chunkIndex() == 0) {
                reply(player, false, "command.howtogo.sync.upload.disabled", "", "");
            }
            return;
        }
        int required = RoadSyncConfig.uploadPermissionLevel();
        if (!player.hasPermissions(required)) {
            UPLOADS.remove(playerId);
            if (msg.chunkIndex() == 0) {
                reply(player, false, "command.howtogo.sync.upload.no_permission",
                        Integer.toString(required), "");
            }
            return;
        }
        if (msg.dimensionId() == null || msg.dimensionId().isBlank()) {
            UPLOADS.remove(playerId);
            if (msg.chunkIndex() == 0) {
                reply(player, false, "command.howtogo.sync.upload.invalid", "missing dimension", "");
            }
            return;
        }
        int maxBytes = RoadSyncConfig.maxNetworkBytes();
        int maxChunks = Math.max(1, (maxBytes + RoadSyncCodec.CHUNK_SIZE - 1) / RoadSyncCodec.CHUNK_SIZE) + 2;
        if (msg.totalChunks() <= 0 || msg.totalChunks() > maxChunks
                || msg.chunkIndex() < 0 || msg.chunkIndex() >= msg.totalChunks()) {
            UPLOADS.remove(playerId);
            if (msg.chunkIndex() == 0) {
                reply(player, false, "command.howtogo.sync.upload.invalid", "bad chunk header", "");
            }
            return;
        }

        UploadBuffer buffer = UPLOADS.get(playerId);
        if (buffer == null || buffer.transferId != msg.transferId()
                || !buffer.dimensionId.equals(msg.dimensionId())
                || buffer.totalChunks != msg.totalChunks()) {
            if (msg.chunkIndex() != 0) {
                return;
            }
            buffer = new UploadBuffer(msg.transferId(), msg.dimensionId(), msg.totalChunks());
            UPLOADS.put(playerId, buffer);
        }
        if (msg.chunkIndex() != buffer.nextIndex) {
            UPLOADS.remove(playerId);
            reply(player, false, "command.howtogo.sync.upload.invalid", "out-of-order chunk", "");
            return;
        }
        if (buffer.bytes.size() + msg.data().length > maxBytes) {
            UPLOADS.remove(playerId);
            reply(player, false, "command.howtogo.sync.upload.too_large",
                    Integer.toString(maxBytes), "");
            return;
        }
        buffer.bytes.writeBytes(msg.data());
        buffer.nextIndex++;
        if (buffer.nextIndex < buffer.totalChunks) {
            return;
        }
        UPLOADS.remove(playerId);

        byte[] compressed = buffer.bytes.toByteArray();
        byte[] raw;
        RoadNetwork parsed;
        try {
            raw = RoadSyncCodec.gunzip(compressed, maxBytes);
            parsed = RoadStorage.parseJson(new String(raw, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            reply(player, false, "command.howtogo.sync.upload.invalid",
                    String.valueOf(e.getMessage()), "");
            return;
        }
        if (parsed.nodeCount() == 0 && parsed.segmentCount() == 0 && parsed.divisionCount() == 0) {
            reply(player, false, "command.howtogo.sync.upload.empty", "", "");
            return;
        }

        String sha256 = RoadSyncCodec.sha256Hex(raw);
        StoredDimension existing = DIMENSIONS.get(msg.dimensionId());
        if (existing != null && existing.sha256.equals(sha256)) {
            reply(player, false, "command.howtogo.sync.upload.unchanged", "", "");
            return;
        }

        Path target = targetFileForDimension(msg.dimensionId(), existing);
        try {
            Files.createDirectories(target.getParent());
            if (Files.isRegularFile(target)) {
                Path backup = target.resolveSibling(target.getFileName() + ".bak");
                Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
            }
            Path partial = target.resolveSibling(target.getFileName() + ".part");
            Files.write(partial, raw);
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);

            long mtime = Files.getLastModifiedTime(target).toMillis();
            DIMENSIONS.put(msg.dimensionId(), new StoredDimension(
                    msg.dimensionId(), target, mtime, raw.length, sha256,
                    raw, compressed, parsed.nodeCount(), parsed.segmentCount()));
        } catch (IOException e) {
            HowToGo.LOGGER.error("[HowToGo] sync | failed saving upload for {}",
                    msg.dimensionId(), e);
            reply(player, false, "command.howtogo.sync.upload.failed", e.toString(), "");
            return;
        }

        int notified = countSyncRecipients();
        String playerName = player.getGameProfile().getName();
        HowToGo.LOGGER.info("[HowToGo] sync | {} uploaded {} ({} nodes, {} segments); pushed to {} player(s)",
                playerName, msg.dimensionId(), parsed.nodeCount(), parsed.segmentCount(), notified);
        reply(player, true, "command.howtogo.sync.upload.done",
                msg.dimensionId(), Integer.toString(notified));
        broadcastManifest();

        if (activeServer != null) {
            Component notice = Component.translatable("command.howtogo.sync.broadcast",
                    playerName, msg.dimensionId());
            for (ServerPlayer online : activeServer.getPlayerList().getPlayers()) {
                if (RoadSyncNet.isRemotePresent(online)) {
                    online.sendSystemMessage(notice);
                }
            }
        }
    }

    private static void reply(ServerPlayer player, boolean success, String key, String arg1, String arg2) {
        RoadSyncNet.sendToPlayer(player, new RoadSyncNet.SyncUploadResultS2C(success, key, arg1, arg2));
    }

    private static Path targetFileForDimension(String dimensionId, StoredDimension existing) {
        if (existing != null && existing.file != null) {
            return existing.file;
        }
        Map<String, String> custom = readDimensionsMapping();
        String mapped = custom.get(dimensionId);
        if (mapped != null && !mapped.isBlank()) {
            return serverDirectory().resolve(mapped).normalize();
        }
        return serverDirectory().resolve(RoadSyncCodec.sanitizeDimension(dimensionId) + ".json");
    }

    private static void rescan(boolean broadcastIfChanged) {
        Path dir = serverDirectory();
        if (!Files.isDirectory(dir)) {
            boolean hadEntries = !DIMENSIONS.isEmpty();
            DIMENSIONS.clear();
            if (broadcastIfChanged && hadEntries) {
                broadcastManifest();
            }
            return;
        }

        Map<String, Path> candidates = discoverFiles(dir);
        boolean changed = !DIMENSIONS.keySet().equals(candidates.keySet());
        Map<String, StoredDimension> next = new LinkedHashMap<>();
        int maxBytes = RoadSyncConfig.maxNetworkBytes();

        for (Map.Entry<String, Path> entry : candidates.entrySet()) {
            String dimId = entry.getKey();
            Path file = entry.getValue();
            if (!Files.isRegularFile(file)) {
                continue;
            }
            try {
                long mtime = Files.getLastModifiedTime(file).toMillis();
                long size = Files.size(file);
                StoredDimension prev = DIMENSIONS.get(dimId);
                if (prev != null && prev.file.equals(file)
                        && prev.lastModified == mtime && prev.rawBytes.length == size) {
                    next.put(dimId, prev);
                    continue;
                }
                if (size > maxBytes) {
                    HowToGo.LOGGER.warn("[HowToGo] sync | skipping {} ({} bytes exceeds limit {})",
                            file.getFileName(), size, maxBytes);
                    if (prev != null) {
                        next.put(dimId, prev);
                    }
                    continue;
                }
                byte[] raw = Files.readAllBytes(file);
                RoadNetwork parsed = RoadStorage.parseJson(new String(raw, StandardCharsets.UTF_8));
                if (parsed.nodeCount() == 0 && parsed.segmentCount() == 0 && parsed.divisionCount() == 0) {
                    continue;
                }
                String sha = RoadSyncCodec.sha256Hex(raw);
                byte[] gz = RoadSyncCodec.gzip(raw);
                if (prev == null || !prev.sha256.equals(sha)) {
                    changed = true;
                }
                next.put(dimId, new StoredDimension(dimId, file, mtime, raw.length, sha,
                        raw, gz, parsed.nodeCount(), parsed.segmentCount()));
            } catch (IOException | RuntimeException e) {
                HowToGo.LOGGER.warn("[HowToGo] sync | could not read {}: {}",
                        file.getFileName(), e.toString());
                StoredDimension prev = DIMENSIONS.get(dimId);
                if (prev != null) {
                    next.put(dimId, prev);
                }
            }
        }

        DIMENSIONS.clear();
        DIMENSIONS.putAll(next);
        if (broadcastIfChanged && changed) {
            broadcastManifest();
        }
    }

    private static Map<String, Path> discoverFiles(Path dir) {
        Map<String, Path> result = new LinkedHashMap<>();
        Map<String, String> explicit = readDimensionsMapping();
        Set<Path> claimed = new HashSet<>();

        for (Map.Entry<String, String> entry : explicit.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            Path resolved = dir.resolve(entry.getValue()).normalize();
            if (resolved.startsWith(dir) && Files.isRegularFile(resolved)) {
                result.put(entry.getKey(), resolved);
                claimed.add(resolved);
            }
        }

        Map<String, String> knownStems = knownDimensionStems();
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path file : stream.toList()) {
                if (!Files.isRegularFile(file) || claimed.contains(file)) {
                    continue;
                }
                String name = file.getFileName().toString();
                if (!name.endsWith(".json") || name.equals(DIMENSIONS_FILE)) {
                    continue;
                }
                String dimId = resolveDimensionFromFilename(name, knownStems);
                if (dimId != null && !result.containsKey(dimId)) {
                    result.put(dimId, file);
                }
            }
        } catch (IOException e) {
            HowToGo.LOGGER.warn("[HowToGo] sync | could not list {}: {}", dir, e.toString());
        }
        return result;
    }

    private static Map<String, String> knownDimensionStems() {
        Map<String, String> stems = new HashMap<>();
        stems.put("minecraft_overworld", "minecraft:overworld");
        stems.put("minecraft_the_nether", "minecraft:the_nether");
        stems.put("minecraft_the_end", "minecraft:the_end");
        // TerraFirmaGreg dimensions whose namespaces or paths contain underscores
        stems.put("beneath_the_beneath", "beneath:the_beneath");
        stems.put("ad_astra_moon", "ad_astra:moon");
        stems.put("ad_astra_mars", "ad_astra:mars");
        stems.put("ad_astra_venus", "ad_astra:venus");
        stems.put("ad_astra_mercury", "ad_astra:mercury");
        stems.put("ad_astra_glacio", "ad_astra:glacio");
        stems.put("ad_astra_earth_orbit", "ad_astra:earth_orbit");
        if (activeServer != null) {
            for (ServerLevel level : activeServer.getAllLevels()) {
                String dim = level.dimension().location().toString();
                stems.put(RoadSyncCodec.sanitizeDimension(dim), dim);
            }
        }
        return stems;
    }

    private static String resolveDimensionFromFilename(String filename, Map<String, String> knownStems) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.equals("server_network.json")) {
            return "minecraft:overworld";
        }
        String stem;
        if (lower.startsWith("server_network.") && lower.endsWith(".json")) {
            stem = filename.substring("server_network.".length(), filename.length() - ".json".length());
        } else {
            stem = filename.substring(0, filename.length() - ".json".length());
        }
        String exact = knownStems.get(stem);
        if (exact != null) {
            return exact;
        }
        int underscore = stem.indexOf('_');
        if (underscore > 0 && underscore < stem.length() - 1) {
            return stem.substring(0, underscore) + ":" + stem.substring(underscore + 1);
        }
        return null;
    }

    private static Map<String, String> readDimensionsMapping() {
        Path file = serverDirectory().resolve(DIMENSIONS_FILE);
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Map<String, String> parsed = GSON.fromJson(reader, DIMENSIONS_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (IOException | RuntimeException e) {
            HowToGo.LOGGER.warn("[HowToGo] sync | could not read {}: {}", file, e.toString());
            return Map.of();
        }
    }

    private static RoadSyncNet.SyncManifestS2C buildManifest() {
        boolean enabled = RoadSyncConfig.enabled();
        if (!enabled) {
            return new RoadSyncNet.SyncManifestS2C(false, List.of());
        }
        List<RoadSyncNet.ManifestEntry> entries = new ArrayList<>(DIMENSIONS.size());
        for (StoredDimension dim : DIMENSIONS.values()) {
            entries.add(new RoadSyncNet.ManifestEntry(
                    dim.dimensionId, dim.sha256, dim.rawBytes.length, dim.nodeCount, dim.segmentCount));
        }
        return new RoadSyncNet.SyncManifestS2C(true, entries);
    }

    private static void sendManifest(ServerPlayer player) {
        if (!RoadSyncNet.isRemotePresent(player)) {
            return;
        }
        RoadSyncNet.sendToPlayer(player, buildManifest());
    }

    private static int countSyncRecipients() {
        if (activeServer == null) {
            return 0;
        }
        int count = 0;
        for (ServerPlayer player : activeServer.getPlayerList().getPlayers()) {
            if (RoadSyncNet.isRemotePresent(player)) {
                count++;
            }
        }
        return count;
    }

    private static int broadcastManifest() {
        if (activeServer == null) {
            return 0;
        }
        RoadSyncNet.SyncManifestS2C manifest = buildManifest();
        int sent = 0;
        for (ServerPlayer player : activeServer.getPlayerList().getPlayers()) {
            if (RoadSyncNet.isRemotePresent(player)) {
                RoadSyncNet.sendToPlayer(player, manifest);
                sent++;
            }
        }
        return sent;
    }

    private record StoredDimension(String dimensionId, Path file, long lastModified, int size,
                                   String sha256, byte[] rawBytes, byte[] gzipBytes,
                                   int nodeCount, int segmentCount) {
    }

    private static final class UploadBuffer {
        final int transferId;
        final String dimensionId;
        final int totalChunks;
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int nextIndex;

        UploadBuffer(int transferId, String dimensionId, int totalChunks) {
            this.transferId = transferId;
            this.dimensionId = dimensionId;
            this.totalChunks = totalChunks;
        }
    }
}
