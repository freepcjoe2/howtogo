package bili.dongsz.howtogo.export.tfg;

import bili.dongsz.howtogo.export.MapExportPayloadBuilder;
import bili.dongsz.howtogo.webmap.RoadMapSnapshot;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-dependency embedded HTTP pull server built on JDK HttpServer serving:
 * - Gzipped TFGT v3 terrain snapshots (/api/v1/regions...)
 * - HowToGo semi-vector RoadMapSnapshot v3 JSON (/api/v1/roadmap, /api/v1/roads)
 * - HowToGo Administration Map JSON (/api/v1/admin-map, /api/v1/divisions)
 * with Bearer auth, CORS headers, ETag/304 conditional requests, disk snapshot caching, and periodic refresh.
 */
public final class HelperHttpServer {
    public static final int MAX_CHAT_BODY_BYTES = 16 * 1024;

    @FunctionalInterface
    public interface InboundChatHandler {
        void onInboundChat(TfgChatModels.WebChatMessage message);
    }

    private static final Pattern SAFE_DIM_PATTERN = Pattern.compile("^[a-zA-Z0-9_.:-]+$");
    private static final Pattern REGION_PATH_PATTERN =
        Pattern.compile("^/api/v1/regions/([^/]+)/(-?\\d+)/(-?\\d+)$");
    private static final Pattern ROADMAP_DIM_PATTERN =
        Pattern.compile("^/api/v1/(?:roadmap|roads)/([^/]+)$");
    private static final Pattern ADMIN_MAP_DIM_PATTERN =
        Pattern.compile("^/api/v1/(?:admin-map|divisions)/([^/]+)$");

    private record CacheEntry(byte[] bytes, String etag, long expiresAtMs) {}

    private final String bindAddress;
    private final int port;
    private final String authToken;
    private final long cacheTtlMs;
    private final RegionProvider provider;
    private final Path snapshotDir;
    private final int snapshotIntervalSeconds;
    private final List<String> snapshotDimensions;

    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final Object snapshotLock = new Object();
    private final long startedAtMs = System.currentTimeMillis();

    private volatile InboundChatHandler inboundChatHandler;

    private HttpServer server;
    private ExecutorService executor;
    private ScheduledExecutorService snapshotScheduler;

    public HelperHttpServer(
        String bindAddress,
        int port,
        String authToken,
        int cacheTtlSeconds,
        RegionProvider provider
    ) {
        this(bindAddress, port, authToken, cacheTtlSeconds, provider, null, 0, List.of("overworld"));
    }

    public HelperHttpServer(
        String bindAddress,
        int port,
        String authToken,
        int cacheTtlSeconds,
        RegionProvider provider,
        Path snapshotDir,
        int snapshotIntervalSeconds,
        List<String> snapshotDimensions
    ) {
        this.bindAddress = (bindAddress == null || bindAddress.isBlank()) ? "0.0.0.0" : bindAddress.trim();
        this.port = port;
        this.authToken = authToken == null ? "" : authToken.trim();
        this.cacheTtlMs = Math.max(5_000L, cacheTtlSeconds * 1000L);
        this.provider = provider;
        this.snapshotDir = snapshotDir;
        this.snapshotIntervalSeconds = Math.max(0, snapshotIntervalSeconds);
        this.snapshotDimensions = snapshotDimensions == null ? List.of() : List.copyOf(snapshotDimensions);
    }

    public synchronized void start() throws IOException {
        if (server != null) return;
        if (snapshotDir != null) {
            Files.createDirectories(snapshotDir);
        }

        server = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
        executor = Executors.newFixedThreadPool(4, runnable -> {
            Thread t = new Thread(runnable, "howtogo-helper-http");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(executor);
        server.createContext("/", this::handleRequest);
        server.start();

        if (snapshotDir != null && snapshotIntervalSeconds > 0) {
            snapshotScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread t = new Thread(runnable, "howtogo-helper-snapshot");
                t.setDaemon(true);
                return t;
            });
            snapshotScheduler.scheduleWithFixedDelay(
                this::runSnapshotPassSafe,
                5L,
                snapshotIntervalSeconds,
                TimeUnit.SECONDS
            );
        }
    }

    public synchronized void stop() {
        if (snapshotScheduler != null) {
            snapshotScheduler.shutdownNow();
            snapshotScheduler = null;
        }
        if (server != null) {
            server.stop(1);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        cache.clear();
    }

    public void clearCache() {
        cache.clear();
        if (provider != null) {
            provider.invalidateCaches();
        }
    }

    public synchronized boolean isRunning() {
        return server != null;
    }

    public int getBoundPort() {
        return server != null ? server.getAddress().getPort() : port;
    }

    public String getBindAddress() {
        return bindAddress;
    }

    public int getSnapshotIntervalSeconds() {
        return snapshotIntervalSeconds;
    }

    public boolean hasAuthToken() {
        return !authToken.isEmpty();
    }

    public void setInboundChatHandler(InboundChatHandler handler) {
        this.inboundChatHandler = handler;
    }

    public boolean hasInboundChatHandler() {
        return this.inboundChatHandler != null;
    }

    /**
     * Generates fresh compact TFGT v3 snapshots (and optional roadmap/admin-map JSON caches)
     * for all discovered regions in configured dimensions.
     */
    public int triggerSnapshotNow() {
        synchronized (snapshotLock) {
            if (provider != null) {
                provider.invalidateCaches();
            }
            int written = 0;
            for (String dim : resolveSnapshotTargets()) {
                try {
                    List<RegionProvider.RegionSummary> regions = provider.listRegions(dim);
                    for (RegionProvider.RegionSummary reg : regions) {
                        try {
                            byte[] bytes = provider.readRegionTfgt(dim, reg.rx(), reg.rz());
                            if (bytes == null) continue;
                            String etag = computeEtag(reg.rx(), reg.rz(), bytes);
                            long expiresAt = System.currentTimeMillis() + cacheTtlMs;
                            cache.put(cacheKey(dim, reg.rx(), reg.rz()), new CacheEntry(bytes, etag, expiresAt));
                            writeSnapshotToDisk(safeDimName(dim), "r." + reg.rx() + "." + reg.rz() + ".tfgt", bytes);
                            written++;
                        } catch (Throwable err) {
                            System.err.println("[howtogo-export] Snapshot failed for " + dim + " r." + reg.rx() + "." + reg.rz() + ": " + err);
                        }
                    }
                    RegionProvider.JsonSnapshot roadmap = provider.readRoadmap(dim, true);
                    if (roadmap != null) {
                        writeSnapshotToDisk(safeDimName(dim), "roadmap.json", roadmap.bytes());
                    }
                    RegionProvider.JsonSnapshot adminMap = provider.readAdminMap(dim);
                    if (adminMap != null) {
                        writeSnapshotToDisk(safeDimName(dim), "admin-map.json", adminMap.bytes());
                    }
                } catch (Throwable err) {
                    System.err.println("[howtogo-export] Failed listing regions for " + dim + ": " + err);
                }
            }
            return written;
        }
    }

    private Set<String> resolveSnapshotTargets() {
        boolean wildcard = snapshotDimensions.isEmpty() || snapshotDimensions.contains("*");
        if (!wildcard) {
            return new LinkedHashSet<>(snapshotDimensions);
        }
        LinkedHashSet<String> resolved = new LinkedHashSet<>();
        try {
            for (RegionProvider.DimensionInfo info : provider.listDimensions()) {
                if (info.id() != null && !info.id().isBlank()) {
                    resolved.add(info.id());
                }
            }
        } catch (IOException ignored) {
        }
        if (resolved.isEmpty()) {
            resolved.add("overworld");
        }
        return resolved;
    }

    private void runSnapshotPassSafe() {
        try {
            triggerSnapshotNow();
        } catch (Throwable ignored) {
            // Keep scheduler alive across transient IO errors
        }
    }

    private void handleRequest(HttpExchange exchange) throws IOException {
        try {
            addCorsHeaders(exchange.getResponseHeaders());
            String method = exchange.getRequestMethod();
            if ("OPTIONS".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            String path = exchange.getRequestURI().getRawPath();
            if (path == null) {
                path = exchange.getRequestURI().getPath();
            }
            if (path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }

            if ("/api/v1/chat/send".equals(path)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    sendJson(exchange, 405, "HEAD".equalsIgnoreCase(method),
                        "{\"error\":{\"code\":\"METHOD_NOT_ALLOWED\",\"message\":\"Use POST\"}}");
                    return;
                }
                if (!isAuthorized(exchange)) {
                    sendJson(exchange, 401, false,
                        "{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"Invalid Bearer token\"}}");
                    return;
                }
                handleInboundChatSend(exchange);
                return;
            }

            boolean isHead = "HEAD".equalsIgnoreCase(method);
            if (!"GET".equalsIgnoreCase(method) && !isHead) {
                sendJson(exchange, 405, isHead,
                    "{\"error\":{\"code\":\"METHOD_NOT_ALLOWED\",\"message\":\"Use GET or HEAD\"}}");
                return;
            }

            if ("/health".equals(path)) {
                handleHealth(exchange, isHead);
                return;
            }

            if (!isAuthorized(exchange)) {
                sendJson(exchange, 401, isHead,
                    "{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"Invalid Bearer token\"}}");
                return;
            }

            if ("/api/v1/dimensions".equals(path)) {
                handleDimensions(exchange, isHead);
                return;
            }

            String rawQuery = exchange.getRequestURI().getRawQuery();
            if ("/api/v1/regions".equals(path)) {
                String dim = parseDimensionParam(rawQuery);
                if (dim == null) {
                    sendJson(exchange, 400, isHead,
                        "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Invalid dimension identifier\"}}");
                    return;
                }
                List<RegionProvider.RegionSummary> regions = provider.listRegions(dim);
                StringBuilder sb = new StringBuilder();
                sb.append("{\"dimensionId\":\"").append(escapeJson(dim)).append("\",\"regions\":[");
                for (int i = 0; i < regions.size(); i++) {
                    if (i > 0) sb.append(',');
                    RegionProvider.RegionSummary r = regions.get(i);
                    sb.append("{\"rx\":").append(r.rx())
                      .append(",\"rz\":").append(r.rz())
                      .append(",\"source\":\"").append(escapeJson(r.source())).append('"')
                      .append(",\"updatedAt\":\"").append(escapeJson(r.updatedAt())).append("\"}");
                }
                sb.append("]}");
                sendJson(exchange, 200, isHead, sb.toString());
                return;
            }

            Matcher regMatcher = REGION_PATH_PATTERN.matcher(path);
            if (regMatcher.matches()) {
                String dim = decodeAndValidateDim(regMatcher.group(1));
                if (dim == null) {
                    sendJson(exchange, 400, isHead,
                        "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Invalid dimension identifier\"}}");
                    return;
                }
                int rx = Integer.parseInt(regMatcher.group(2));
                int rz = Integer.parseInt(regMatcher.group(3));
                handleRegionTile(exchange, isHead, dim, rx, rz);
                return;
            }

            if ("/api/v1/roadmap".equals(path) || "/api/v1/roads".equals(path)) {
                String dim = parseDimensionParam(rawQuery);
                if (dim == null) {
                    sendJson(exchange, 400, isHead,
                        "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Invalid dimension identifier\"}}");
                    return;
                }
                boolean includeDivs = parseBooleanParam(rawQuery, "includeDivisions", true);
                handleRoadmap(exchange, isHead, dim, includeDivs);
                return;
            }

            Matcher roadmapDimMatcher = ROADMAP_DIM_PATTERN.matcher(path);
            if (roadmapDimMatcher.matches()) {
                String dim = decodeAndValidateDim(roadmapDimMatcher.group(1));
                if (dim == null) {
                    sendJson(exchange, 400, isHead,
                        "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Invalid dimension identifier\"}}");
                    return;
                }
                boolean includeDivs = parseBooleanParam(rawQuery, "includeDivisions", true);
                handleRoadmap(exchange, isHead, dim, includeDivs);
                return;
            }

            if ("/api/v1/admin-map".equals(path) || "/api/v1/divisions".equals(path)) {
                String dim = parseDimensionParam(rawQuery);
                if (dim == null) {
                    sendJson(exchange, 400, isHead,
                        "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Invalid dimension identifier\"}}");
                    return;
                }
                handleAdminMap(exchange, isHead, dim);
                return;
            }

            Matcher adminDimMatcher = ADMIN_MAP_DIM_PATTERN.matcher(path);
            if (adminDimMatcher.matches()) {
                String dim = decodeAndValidateDim(adminDimMatcher.group(1));
                if (dim == null) {
                    sendJson(exchange, 400, isHead,
                        "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Invalid dimension identifier\"}}");
                    return;
                }
                handleAdminMap(exchange, isHead, dim);
                return;
            }

            sendJson(exchange, 404, isHead,
                "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"Route not found\"}}");
        } catch (Exception err) {
            String msg = err.getMessage() == null ? "Internal server error" : err.getMessage();
            sendJson(
                exchange,
                500,
                "HEAD".equalsIgnoreCase(exchange.getRequestMethod()),
                "{\"error\":{\"code\":\"INTERNAL_ERROR\",\"message\":\"" + escapeJson(msg) + "\"}}"
            );
        } finally {
            exchange.close();
        }
    }

    private void handleHealth(HttpExchange exchange, boolean isHead) throws IOException {
        long uptimeSec = Math.max(0L, (System.currentTimeMillis() - startedAtMs) / 1000L);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"mode\":\"forge\",\"server\":\"howtogo\"")
          .append(",\"formatVersion\":").append(TfgtFormat.VERSION_V3)
          .append(",\"resolution\":").append(TfgtFormat.TERRAIN_RESOLUTION)
          .append(",\"roadmapVersion\":").append(RoadMapSnapshot.FORMAT_VERSION)
          .append(",\"adminMapVersion\":").append(MapExportPayloadBuilder.ADMIN_MAP_FORMAT_VERSION)
          .append(",\"snapshotIntervalSec\":").append(snapshotIntervalSeconds)
          .append(",\"uptimeSec\":").append(uptimeSec);

        Map<String, Object> meta = provider.getStatusMetadata();
        boolean terrainCap = true;
        boolean roadmapCap = true;
        boolean adminCap = true;
        if (meta != null) {
            for (Map.Entry<String, Object> e : meta.entrySet()) {
                sb.append(",\"").append(escapeJson(e.getKey())).append("\":");
                Object v = e.getValue();
                if (v == null) sb.append("null");
                else if (v instanceof Number || v instanceof Boolean) sb.append(v);
                else sb.append('"').append(escapeJson(String.valueOf(v))).append('"');
            }
            if (meta.get("exportLandscape") instanceof Boolean b) terrainCap = b;
            if (meta.get("exportRoads") instanceof Boolean b) roadmapCap = b;
            if (meta.get("exportDivisions") instanceof Boolean b) adminCap = b;
        }
        sb.append(",\"capabilities\":{\"terrain\":").append(terrainCap)
          .append(",\"roadmap\":").append(roadmapCap)
          .append(",\"adminMap\":").append(adminCap)
          .append(",\"chatBridge\":").append(inboundChatHandler != null).append("}}");
        sendJson(exchange, 200, isHead, sb.toString());
    }

    private void handleInboundChatSend(HttpExchange exchange) throws IOException {
        InboundChatHandler handler = this.inboundChatHandler;
        if (handler == null) {
            sendJson(exchange, 503, false,
                "{\"error\":{\"code\":\"CHAT_BRIDGE_DISABLED\",\"message\":\"Chat bridge is disabled on this server\"}}");
            return;
        }

        byte[] bodyBytes = readLimitedBody(exchange.getRequestBody(), MAX_CHAT_BODY_BYTES);
        if (bodyBytes == null) {
            sendJson(exchange, 413, false,
                "{\"error\":{\"code\":\"PAYLOAD_TOO_LARGE\",\"message\":\"Request body exceeds 16 KiB limit\"}}");
            return;
        }

        String rawJson = new String(bodyBytes, StandardCharsets.UTF_8);
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(rawJson);
        } catch (JsonParseException err) {
            sendJson(exchange, 400, false,
                "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Malformed JSON payload\"}}");
            return;
        }

        if (parsed == null || !parsed.isJsonObject()) {
            sendJson(exchange, 400, false,
                "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Expected a JSON object\"}}");
            return;
        }

        TfgChatModels.WebChatMessage message = TfgOnlineClient.parseWebChatMessage(parsed.getAsJsonObject());
        if (message == null) {
            sendJson(exchange, 400, false,
                "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Missing or invalid required fields (id, senderIgn, content)\"}}");
            return;
        }

        handler.onInboundChat(message);
        sendJson(exchange, 200, false, "{\"ok\":true}");
    }

    private static byte[] readLimitedBody(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[2048];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            baos.write(buf, 0, read);
        }
        return baos.toByteArray();
    }

    private void handleDimensions(HttpExchange exchange, boolean isHead) throws IOException {
        List<RegionProvider.DimensionInfo> dims = provider.listDimensions();
        StringBuilder sb = new StringBuilder();
        sb.append("{\"dimensions\":[");
        for (int i = 0; i < dims.size(); i++) {
            if (i > 0) sb.append(',');
            RegionProvider.DimensionInfo d = dims.get(i);
            sb.append("{\"id\":\"").append(escapeJson(d.id())).append('"')
              .append(",\"shortId\":\"").append(escapeJson(d.shortId())).append('"')
              .append(",\"slug\":\"").append(escapeJson(d.slug())).append('"')
              .append(",\"hasTerrain\":").append(d.hasTerrain())
              .append(",\"hasRoadmap\":").append(d.hasRoadmap())
              .append(",\"hasDivisions\":").append(d.hasDivisions())
              .append(",\"regionCount\":").append(d.regionCount())
              .append(",\"nodeCount\":").append(d.nodeCount())
              .append(",\"segmentCount\":").append(d.segmentCount())
              .append(",\"placeCount\":").append(d.placeCount())
              .append(",\"divisionCount\":").append(d.divisionCount())
              .append('}');
        }
        sb.append("]}");
        sendJson(exchange, 200, isHead, sb.toString());
    }

    private void handleRegionTile(HttpExchange exchange, boolean isHead, String dim, int rx, int rz) throws IOException {
        CacheEntry entry = getOrLoadRegion(dim, rx, rz);
        if (entry == null) {
            sendJson(exchange, 404, isHead,
                "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"Region not found\"}}");
            return;
        }
        if (matchesIfNoneMatch(exchange, entry.etag)) {
            exchange.getResponseHeaders().set("ETag", entry.etag);
            exchange.sendResponseHeaders(304, -1);
            return;
        }
        sendBytes(exchange, 200, isHead, "application/octet-stream", entry.etag, null,
            "public, max-age=1800", entry.bytes);
    }

    private void handleRoadmap(HttpExchange exchange, boolean isHead, String dim, boolean includeDivisions) throws IOException {
        RegionProvider.JsonSnapshot snap = provider.readRoadmap(dim, includeDivisions);
        if (snap == null) {
            sendJson(exchange, 404, isHead,
                "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"Roadmap not available for dimension\"}}");
            return;
        }
        String hash = snap.contentHash();
        String shortHash = hash.length() >= 16 ? hash.substring(0, 16) : hash;
        String etag = "\"roadmap-" + shortHash + "\"";
        if (matchesIfNoneMatch(exchange, etag)) {
            exchange.getResponseHeaders().set("ETag", etag);
            exchange.getResponseHeaders().set("X-HowToGo-Content-Hash", hash);
            exchange.sendResponseHeaders(304, -1);
            return;
        }
        sendBytes(exchange, 200, isHead, "application/json; charset=utf-8", etag, hash,
            "public, max-age=120", snap.bytes());
    }

    private void handleAdminMap(HttpExchange exchange, boolean isHead, String dim) throws IOException {
        RegionProvider.JsonSnapshot snap = provider.readAdminMap(dim);
        if (snap == null) {
            sendJson(exchange, 404, isHead,
                "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"Administration map not available for dimension\"}}");
            return;
        }
        String hash = snap.contentHash();
        String shortHash = hash.length() >= 16 ? hash.substring(0, 16) : hash;
        String etag = "\"adminmap-" + shortHash + "\"";
        if (matchesIfNoneMatch(exchange, etag)) {
            exchange.getResponseHeaders().set("ETag", etag);
            exchange.getResponseHeaders().set("X-HowToGo-Content-Hash", hash);
            exchange.sendResponseHeaders(304, -1);
            return;
        }
        sendBytes(exchange, 200, isHead, "application/json; charset=utf-8", etag, hash,
            "public, max-age=120", snap.bytes());
    }

    private CacheEntry getOrLoadRegion(String dim, int rx, int rz) throws IOException {
        String key = cacheKey(dim, rx, rz);
        long now = System.currentTimeMillis();
        CacheEntry cached = cache.get(key);
        if (cached != null && cached.expiresAtMs > now) {
            return cached;
        }

        byte[] diskBytes = readFreshSnapshotFromDisk(dim, rx, rz, now);
        if (diskBytes != null) {
            CacheEntry entry = new CacheEntry(diskBytes, computeEtag(rx, rz, diskBytes), now + cacheTtlMs);
            cache.put(key, entry);
            return entry;
        }

        byte[] bytes = provider.readRegionTfgt(dim, rx, rz);
        if (bytes == null) return null;

        writeSnapshotToDisk(safeDimName(dim), "r." + rx + "." + rz + ".tfgt", bytes);
        String etag = computeEtag(rx, rz, bytes);
        CacheEntry fresh = new CacheEntry(bytes, etag, now + cacheTtlMs);
        cache.put(key, fresh);
        return fresh;
    }

    private Path resolveSnapshotPath(String safeDim, String filename) {
        if (snapshotDir == null) return null;
        return snapshotDir.resolve(safeDim).resolve(filename);
    }

    private byte[] readFreshSnapshotFromDisk(String dim, int rx, int rz, long nowMs) {
        Path file = resolveSnapshotPath(safeDimName(dim), "r." + rx + "." + rz + ".tfgt");
        if (file == null || !Files.isRegularFile(file)) return null;
        try {
            long mtimeMs = Files.getLastModifiedTime(file).toMillis();
            long maxAgeMs = snapshotIntervalSeconds > 0
                ? Math.max(cacheTtlMs, snapshotIntervalSeconds * 1000L)
                : cacheTtlMs;
            if ((nowMs - mtimeMs) > maxAgeMs) return null;
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length < TfgtFormat.HEADER_BYTES || bytes[4] != TfgtFormat.VERSION_V3) {
                return null;
            }
            return bytes;
        } catch (IOException ignored) {
            return null;
        }
    }

    private void writeSnapshotToDisk(String safeDim, String filename, byte[] bytes) {
        Path target = resolveSnapshotPath(safeDim, filename);
        if (target == null) return;
        try {
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.write(tmp, bytes);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // Disk snapshot is best-effort acceleration
        }
    }

    private static String safeDimName(String dim) {
        return dim == null ? "unknown" : dim.replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    private static String cacheKey(String dim, int rx, int rz) {
        return dim + ":" + rx + "," + rz;
    }

    private boolean isAuthorized(HttpExchange exchange) {
        if (authToken.isEmpty()) return true;
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) return false;
        String provided = auth.substring("Bearer ".length()).trim();
        return MessageDigest.isEqual(
            provided.getBytes(StandardCharsets.UTF_8),
            authToken.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static boolean matchesIfNoneMatch(HttpExchange exchange, String etag) {
        String header = exchange.getRequestHeaders().getFirst("If-None-Match");
        if (header == null || header.isBlank()) return false;
        for (String candidate : header.split(",")) {
            String trimmed = candidate.trim();
            if ("*".equals(trimmed) || etag.equals(trimmed)) {
                return true;
            }
        }
        return false;
    }

    private static String computeEtag(int rx, int rz, byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(Character.forDigit((digest[i] >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return "\"tfgt-" + rx + "-" + rz + "-" + hex + "\"";
        } catch (NoSuchAlgorithmException e) {
            return "\"tfgt-" + rx + "-" + rz + "-" + data.length + "\"";
        }
    }

    private static void addCorsHeaders(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, HEAD, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Authorization, Content-Type, If-None-Match");
        headers.set("Access-Control-Expose-Headers", "ETag, X-HowToGo-Content-Hash");
    }

    private static void sendJson(HttpExchange exchange, int status, boolean isHead, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if (isHead) {
            exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    private static void sendBytes(
        HttpExchange exchange,
        int status,
        boolean isHead,
        String contentType,
        String etag,
        String contentHash,
        String cacheControl,
        byte[] body
    ) throws IOException {
        Headers h = exchange.getResponseHeaders();
        h.set("Content-Type", contentType);
        if (etag != null) h.set("ETag", etag);
        if (contentHash != null) h.set("X-HowToGo-Content-Hash", contentHash);
        if (cacheControl != null) h.set("Cache-Control", cacheControl);
        if (isHead) {
            h.set("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    private static String parseDimensionParam(String rawQuery) {
        String raw = parseQueryParam(rawQuery, "dim");
        if (raw == null || raw.isBlank()) {
            return "overworld";
        }
        return decodeAndValidateDim(raw);
    }

    private static String decodeAndValidateDim(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String decoded;
        try {
            decoded = URLDecoder.decode(raw, StandardCharsets.UTF_8).trim();
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (decoded.isEmpty() || decoded.contains("..") || !SAFE_DIM_PATTERN.matcher(decoded).matches()) {
            return null;
        }
        return decoded;
    }

    private static boolean parseBooleanParam(String rawQuery, String key, boolean defaultVal) {
        String val = parseQueryParam(rawQuery, key);
        if (val == null || val.isBlank()) return defaultVal;
        if ("false".equalsIgnoreCase(val) || "0".equals(val)) return false;
        if ("true".equalsIgnoreCase(val) || "1".equals(val)) return true;
        return defaultVal;
    }

    private static String parseQueryParam(String rawQuery, String key) {
        if (rawQuery == null || rawQuery.isEmpty()) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
