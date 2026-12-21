package bili.dongsz.howtogo.export.tfg;

import bili.dongsz.howtogo.export.MapExportPayloadBuilder;
import bili.dongsz.howtogo.export.tfg.entitlement.HelperCrypto;
import bili.dongsz.howtogo.webmap.RoadMapSnapshot;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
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
import java.util.ArrayList;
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
    public static final int PROTOCOL_VERSION = 4;
    public static final int MIN_CLIENT_PROTOCOL_VERSION = 2;
    public static final int MAX_CHAT_BODY_BYTES = 128 * 1024;
    public static final int MAX_CHAT_BATCH_SIZE = 50;
    public static final int MAX_VERIFY_BODY_BYTES = 16 * 1024;
    public static final int MAX_ENTITLEMENT_BODY_BYTES = 2 * 1024 * 1024;

    public record EntitlementHttpResponse(int status, JsonObject body) {
    }

    public interface EntitlementHandler {
        EntitlementHttpResponse onUpsert(JsonObject payload);
        EntitlementHttpResponse onRevoke(JsonObject payload);
        EntitlementHttpResponse onGrant(JsonObject payload);
        EntitlementHttpResponse onPullDeltas();
        EntitlementHttpResponse onAckDeltas(JsonObject payload);
        EntitlementHttpResponse onReconcile(JsonObject payload);
        EntitlementHttpResponse onEvaluateDisplay(JsonObject payload);
    }

    @FunctionalInterface
    public interface InboundChatHandler {
        boolean onInboundChat(TfgChatModels.WebChatMessage message);
    }

    public record IgnVerifyResultPayload(
        boolean ok,
        String minecraftUsername,
        String minecraftUuid,
        String displayName,
        String code,
        String message
    ) {
    }

    @FunctionalInterface
    public interface IgnVerifyResultHandler {
        boolean onVerifyResult(IgnVerifyResultPayload payload);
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
    private final HelperCrypto.InMemoryNonceStore entitlementNonceStore = new HelperCrypto.InMemoryNonceStore();
    private final Object snapshotLock = new Object();
    private final long startedAtMs = System.currentTimeMillis();

    private volatile String modVersion;
    private volatile InboundChatHandler inboundChatHandler;
    private volatile TfgChatEventBuffer chatEventBuffer;
    private volatile TfgIgnVerifyStore ignVerifyStore;
    private volatile IgnVerifyResultHandler ignVerifyResultHandler;
    private volatile EntitlementHandler entitlementHandler;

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

    public void setModVersion(String modVersion) {
        this.modVersion = (modVersion == null || modVersion.isBlank()) ? null : modVersion.trim();
    }

    public String getModVersion() {
        return resolveModVersion(provider != null ? provider.getStatusMetadata() : null);
    }

    public void setInboundChatHandler(InboundChatHandler handler) {
        this.inboundChatHandler = handler;
    }

    public boolean hasInboundChatHandler() {
        return this.inboundChatHandler != null;
    }

    public void setChatEventBuffer(TfgChatEventBuffer buffer) {
        this.chatEventBuffer = buffer;
    }

    public boolean hasChatEventBuffer() {
        return this.chatEventBuffer != null;
    }

    public void setIgnVerifyStore(TfgIgnVerifyStore store) {
        this.ignVerifyStore = store;
    }

    public boolean hasIgnVerifyStore() {
        return this.ignVerifyStore != null;
    }

    public void setIgnVerifyResultHandler(IgnVerifyResultHandler handler) {
        this.ignVerifyResultHandler = handler;
    }

    public boolean hasIgnVerifyResultHandler() {
        return this.ignVerifyResultHandler != null;
    }

    public void setEntitlementHandler(EntitlementHandler handler) {
        this.entitlementHandler = handler;
    }

    public boolean hasEntitlementHandler() {
        return this.entitlementHandler != null;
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

            String rawQuery = exchange.getRequestURI().getRawQuery();
            String pathWithQuery = (rawQuery != null && !rawQuery.isEmpty())
                ? (path + "?" + rawQuery)
                : path;

            if (path.startsWith("/api/v1/entitlements/")) {
                handleEntitlementRequest(exchange, method, path, pathWithQuery, rawQuery);
                return;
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

            if ("/api/v1/ign-verify/claim".equals(path)) {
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
                handleIgnVerifyClaim(exchange);
                return;
            }

            if ("/api/v1/ign-verify/result".equals(path)) {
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
                handleIgnVerifyResult(exchange);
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

            if ("/api/v1/version".equals(path)) {
                handleVersion(exchange, isHead);
                return;
            }

            if ("/api/v1/chat/events".equals(path)) {
                handleChatEvents(exchange, isHead, rawQuery);
                return;
            }

            if ("/api/v1/dimensions".equals(path)) {
                handleDimensions(exchange, isHead);
                return;
            }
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
        Map<String, Object> meta = provider != null ? provider.getStatusMetadata() : null;
        String resolvedModVersion = resolveModVersion(meta);

        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"mode\":\"forge\",\"server\":\"howtogo\"")
          .append(",\"modVersion\":\"").append(escapeJson(resolvedModVersion)).append('"')
          .append(",\"protocolVersion\":").append(PROTOCOL_VERSION)
          .append(",\"formatVersion\":").append(TfgtFormat.VERSION_V3)
          .append(",\"resolution\":").append(TfgtFormat.TERRAIN_RESOLUTION)
          .append(",\"roadmapVersion\":").append(RoadMapSnapshot.FORMAT_VERSION)
          .append(",\"adminMapVersion\":").append(MapExportPayloadBuilder.ADMIN_MAP_FORMAT_VERSION)
          .append(",\"snapshotIntervalSec\":").append(snapshotIntervalSeconds)
          .append(",\"uptimeSec\":").append(uptimeSec);

        boolean terrainCap = true;
        boolean roadmapCap = true;
        boolean adminCap = true;
        if (meta != null) {
            for (Map.Entry<String, Object> e : meta.entrySet()) {
                String key = e.getKey();
                if ("modVersion".equals(key) || "protocolVersion".equals(key)) {
                    continue;
                }
                sb.append(",\"").append(escapeJson(key)).append("\":");
                Object v = e.getValue();
                if (v == null) sb.append("null");
                else if (v instanceof Number || v instanceof Boolean) sb.append(v);
                else sb.append('"').append(escapeJson(String.valueOf(v))).append('"');
            }
            if (meta.get("exportLandscape") instanceof Boolean b) terrainCap = b;
            if (meta.get("exportRoads") instanceof Boolean b) roadmapCap = b;
            if (meta.get("exportDivisions") instanceof Boolean b) adminCap = b;
        }
        boolean entitlementsCap = entitlementHandler != null && hasAuthToken();
        sb.append(",\"capabilities\":{\"terrain\":").append(terrainCap)
          .append(",\"roadmap\":").append(roadmapCap)
          .append(",\"adminMap\":").append(adminCap)
          .append(",\"chatBridge\":").append(inboundChatHandler != null)
          .append(",\"chatPull\":").append(chatEventBuffer != null)
          .append(",\"ignVerifyPull\":").append(ignVerifyStore != null)
          .append(",\"entitlements\":").append(entitlementsCap)
          .append(",\"encryptedTransport\":").append(entitlementsCap)
          .append("}}");
        sendJson(exchange, 200, isHead, sb.toString());
    }

    private void handleVersion(HttpExchange exchange, boolean isHead) throws IOException {
        Map<String, Object> meta = provider != null ? provider.getStatusMetadata() : null;
        String resolvedModVersion = resolveModVersion(meta);

        boolean terrainCap = true;
        boolean roadmapCap = true;
        boolean adminCap = true;
        if (meta != null) {
            if (meta.get("exportLandscape") instanceof Boolean b) terrainCap = b;
            if (meta.get("exportRoads") instanceof Boolean b) roadmapCap = b;
            if (meta.get("exportDivisions") instanceof Boolean b) adminCap = b;
        }

        boolean entitlementsCap = entitlementHandler != null && hasAuthToken();
        StringBuilder sb = new StringBuilder(320);
        sb.append("{\"ok\":true,\"server\":\"howtogo\"")
          .append(",\"modVersion\":\"").append(escapeJson(resolvedModVersion)).append('"')
          .append(",\"protocolVersion\":").append(PROTOCOL_VERSION)
          .append(",\"minClientProtocolVersion\":").append(MIN_CLIENT_PROTOCOL_VERSION)
          .append(",\"capabilities\":{\"terrain\":").append(terrainCap)
          .append(",\"roadmap\":").append(roadmapCap)
          .append(",\"adminMap\":").append(adminCap)
          .append(",\"chatBridge\":").append(inboundChatHandler != null)
          .append(",\"chatPull\":").append(chatEventBuffer != null)
          .append(",\"ignVerifyPull\":").append(ignVerifyStore != null)
          .append(",\"entitlements\":").append(entitlementsCap)
          .append(",\"encryptedTransport\":").append(entitlementsCap)
          .append("}}");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        sendJson(exchange, 200, isHead, sb.toString());
    }

    private String resolveModVersion(Map<String, Object> meta) {
        String explicit = this.modVersion;
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        if (meta != null && meta.get("modVersion") != null) {
            String fromMeta = String.valueOf(meta.get("modVersion")).trim();
            if (!fromMeta.isEmpty()) {
                return fromMeta;
            }
        }
        return "unknown";
    }

    private void handleChatEvents(HttpExchange exchange, boolean isHead, String rawQuery) throws IOException {
        TfgChatEventBuffer buffer = this.chatEventBuffer;
        if (buffer == null) {
            sendJson(exchange, 503, isHead,
                "{\"ok\":false,\"error\":{\"code\":\"CHAT_BRIDGE_DISABLED\",\"message\":\"Chat pull bridge is disabled on this server\"}}");
            return;
        }

        long afterSeq = 0L;
        String rawAfterSeq = parseQueryParam(rawQuery, "afterSeq");
        if (rawAfterSeq != null && !rawAfterSeq.isBlank()) {
            try {
                afterSeq = Long.parseLong(rawAfterSeq.trim());
            } catch (NumberFormatException err) {
                sendJson(exchange, 400, isHead,
                    "{\"ok\":false,\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Invalid afterSeq parameter\"}}");
                return;
            }
            if (afterSeq < 0L) {
                sendJson(exchange, 400, isHead,
                    "{\"ok\":false,\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"afterSeq must be non-negative\"}}");
                return;
            }
        }

        int limit = TfgChatEventBuffer.DEFAULT_PAGE_LIMIT;
        String rawLimit = parseQueryParam(rawQuery, "limit");
        if (rawLimit != null && !rawLimit.isBlank()) {
            try {
                int parsed = Integer.parseInt(rawLimit.trim());
                limit = Math.max(1, Math.min(TfgChatEventBuffer.MAX_PAGE_LIMIT, parsed));
            } catch (NumberFormatException err) {
                sendJson(exchange, 400, isHead,
                    "{\"ok\":false,\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Invalid limit parameter\"}}");
                return;
            }
        }

        TfgChatEventBuffer.EventPage page = buffer.queryAfter(afterSeq, limit);
        String etag = "\"chat-" + page.bufferEpoch() + "-" + page.latestSeq() + "\"";

        if (!page.hasMore()
            && page.messages().isEmpty()
            && afterSeq >= page.latestSeq()
            && matchesIfNoneMatch(exchange, etag)) {
            exchange.getResponseHeaders().set("ETag", etag);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(304, -1);
            return;
        }

        StringBuilder sb = new StringBuilder(256 + page.messages().size() * 192);
        sb.append("{\"ok\":true")
          .append(",\"bufferEpoch\":\"").append(escapeJson(page.bufferEpoch())).append('"')
          .append(",\"oldestSeq\":").append(page.oldestSeq())
          .append(",\"latestSeq\":").append(page.latestSeq())
          .append(",\"hasMore\":").append(page.hasMore())
          .append(",\"messages\":[");
        List<TfgChatEventBuffer.ChatEvent> messages = page.messages();
        for (int i = 0; i < messages.size(); i++) {
            if (i > 0) sb.append(',');
            TfgChatEventBuffer.ChatEvent ev = messages.get(i);
            sb.append("{\"seq\":").append(ev.seq())
              .append(",\"externalId\":\"").append(escapeJson(ev.externalId())).append('"')
              .append(",\"kind\":\"").append(escapeJson(ev.kind())).append('"')
              .append(",\"senderIgn\":\"").append(escapeJson(ev.senderIgn())).append('"')
              .append(",\"senderUuid\":");
            if (ev.senderUuid() != null) {
                sb.append('"').append(escapeJson(ev.senderUuid())).append('"');
            } else {
                sb.append("null");
            }
            sb.append(",\"content\":\"").append(escapeJson(ev.content())).append('"')
              .append(",\"sentAt\":\"").append(escapeJson(ev.sentAt())).append("\"}");
        }
        sb.append("]}");

        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        sendBytes(
            exchange,
            200,
            isHead,
            "application/json; charset=utf-8",
            page.hasMore() ? null : etag,
            null,
            "no-store",
            body
        );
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
                "{\"error\":{\"code\":\"PAYLOAD_TOO_LARGE\",\"message\":\"Request body exceeds limit\"}}");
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

        JsonObject obj = parsed.getAsJsonObject();
        if (obj.has("messages")) {
            JsonElement messagesEl = obj.get("messages");
            if (messagesEl == null || !messagesEl.isJsonArray()) {
                sendJson(exchange, 400, false,
                    "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Expected messages to be a JSON array\"}}");
                return;
            }
            JsonArray arr = messagesEl.getAsJsonArray();
            if (arr.size() > MAX_CHAT_BATCH_SIZE) {
                sendJson(exchange, 400, false,
                    "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Batch exceeds maximum of 50 messages\"}}");
                return;
            }
            List<TfgChatModels.WebChatMessage> parsedBatch = new ArrayList<>(arr.size());
            for (JsonElement el : arr) {
                if (el == null || !el.isJsonObject()) {
                    sendJson(exchange, 400, false,
                        "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Each item in messages must be a JSON object\"}}");
                    return;
                }
                TfgChatModels.WebChatMessage msg = TfgOnlineClient.parseWebChatMessage(el.getAsJsonObject());
                if (msg == null) {
                    sendJson(exchange, 400, false,
                        "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Missing or invalid required fields (id, senderIgn, content)\"}}");
                    return;
                }
                parsedBatch.add(msg);
            }
            int delivered = 0;
            for (TfgChatModels.WebChatMessage msg : parsedBatch) {
                if (handler.onInboundChat(msg)) {
                    delivered++;
                }
            }
            sendJson(exchange, 200, false, "{\"ok\":true,\"delivered\":" + delivered + "}");
            return;
        }

        TfgChatModels.WebChatMessage message = TfgOnlineClient.parseWebChatMessage(obj);
        if (message == null) {
            sendJson(exchange, 400, false,
                "{\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Missing or invalid required fields (id, senderIgn, content)\"}}");
            return;
        }

        int delivered = handler.onInboundChat(message) ? 1 : 0;
        sendJson(exchange, 200, false, "{\"ok\":true,\"delivered\":" + delivered + "}");
    }

    private void handleIgnVerifyClaim(HttpExchange exchange) throws IOException {
        TfgIgnVerifyStore store = this.ignVerifyStore;
        if (store == null) {
            sendJson(exchange, 503, false,
                "{\"ok\":false,\"error\":{\"code\":\"IGN_VERIFY_DISABLED\",\"message\":\"IGN verification pull is disabled on this server\"}}");
            return;
        }

        byte[] bodyBytes = readLimitedBody(exchange.getRequestBody(), MAX_VERIFY_BODY_BYTES);
        if (bodyBytes == null) {
            sendJson(exchange, 413, false,
                "{\"ok\":false,\"error\":{\"code\":\"PAYLOAD_TOO_LARGE\",\"message\":\"Request body exceeds limit\"}}");
            return;
        }

        JsonObject obj = parseRequestJsonObject(bodyBytes);
        if (obj == null) {
            sendJson(exchange, 400, false,
                "{\"ok\":false,\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Malformed JSON object\"}}");
            return;
        }

        String rawCode = jsonStringOrNull(obj, "code");
        String normalizedCode = TfgChatFormat.normalizeVerificationCode(rawCode);
        if (normalizedCode.isEmpty()) {
            sendJson(exchange, 400, false,
                "{\"ok\":false,\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Missing or blank verification code\"}}");
            return;
        }

        TfgIgnVerifyStore.Claim claim = store.consume(normalizedCode);
        if (claim == null) {
            sendJson(exchange, 404, false,
                "{\"ok\":false,\"error\":{\"code\":\"CLAIM_NOT_FOUND\",\"message\":\"No pending claim for this code\"}}");
            return;
        }

        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"ok\":true")
          .append(",\"code\":\"").append(escapeJson(claim.code())).append('"')
          .append(",\"minecraftUsername\":\"").append(escapeJson(claim.minecraftUsername())).append('"')
          .append(",\"minecraftUuid\":\"").append(escapeJson(claim.minecraftUuid())).append('"')
          .append(",\"submittedAt\":\"").append(escapeJson(claim.submittedAt())).append("\"}");
        sendJson(exchange, 200, false, sb.toString());
    }

    private void handleEntitlementRequest(
        HttpExchange exchange,
        String method,
        String path,
        String pathWithQuery,
        String rawQuery
    ) throws IOException {
        if (exchange.getRequestHeaders().containsKey("Authorization")
            || parseQueryParam(rawQuery, "token") != null
            || parseQueryParam(rawQuery, "secret") != null) {
            sendJson(exchange, 401, false,
                "{\"ok\":false,\"error\":{\"code\":\"BEARER_NOT_ALLOWED\",\"message\":\"v4 entitlement endpoints require AES-256-GCM encrypted transport without Bearer tokens\"}}");
            return;
        }
        if (!hasAuthToken()) {
            sendJson(exchange, 503, false,
                "{\"ok\":false,\"error\":{\"code\":\"HELPER_TOKEN_NOT_CONFIGURED\",\"message\":\"auth_token is not configured\"}}");
            return;
        }
        EntitlementHandler handler = this.entitlementHandler;
        if (handler == null) {
            sendJson(exchange, 503, false,
                "{\"ok\":false,\"error\":{\"code\":\"ENTITLEMENTS_DISABLED\",\"message\":\"Entitlements are disabled on this server\"}}");
            return;
        }

        boolean isDeltasGet = "/api/v1/entitlements/deltas".equals(path);
        boolean isKnownPost = "/api/v1/entitlements/upsert".equals(path)
            || "/api/v1/entitlements/revoke".equals(path)
            || "/api/v1/entitlements/grants".equals(path)
            || "/api/v1/entitlements/deltas/ack".equals(path)
            || "/api/v1/entitlements/reconcile".equals(path)
            || "/api/v1/entitlements/display".equals(path);
        if (!isDeltasGet && !isKnownPost) {
            sendJson(exchange, 404, false,
                "{\"ok\":false,\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"Route not found\"}}");
            return;
        }
        if (isDeltasGet && !"GET".equalsIgnoreCase(method)) {
            sendJson(exchange, 405, false,
                "{\"ok\":false,\"error\":{\"code\":\"METHOD_NOT_ALLOWED\",\"message\":\"Use GET\"}}");
            return;
        }
        if (isKnownPost && !"POST".equalsIgnoreCase(method)) {
            sendJson(exchange, 405, false,
                "{\"ok\":false,\"error\":{\"code\":\"METHOD_NOT_ALLOWED\",\"message\":\"Use POST\"}}");
            return;
        }

        byte[] bodyBytes = readLimitedBody(exchange.getRequestBody(), MAX_ENTITLEMENT_BODY_BYTES);
        if (bodyBytes == null) {
            sendJson(exchange, 413, false,
                "{\"ok\":false,\"error\":{\"code\":\"PAYLOAD_TOO_LARGE\",\"message\":\"Request body exceeds limit\"}}");
            return;
        }

        Map<String, String> flatHeaders = new java.util.HashMap<>();
        for (Map.Entry<String, List<String>> e : exchange.getRequestHeaders().entrySet()) {
            if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                flatHeaders.put(e.getKey(), e.getValue().get(0));
            }
        }

        HelperCrypto.DecryptedRequest decrypted;
        try {
            decrypted = HelperCrypto.decryptRequestEnvelope(
                authToken,
                method,
                pathWithQuery,
                flatHeaders,
                bodyBytes,
                entitlementNonceStore
            );
        } catch (HelperCrypto.HelperCryptoException err) {
            sendJson(exchange, err.status(), false,
                "{\"ok\":false,\"error\":{\"code\":\"" + escapeJson(err.code())
                    + "\",\"message\":\"" + escapeJson(err.getMessage()) + "\"}}");
            return;
        }

        EntitlementHttpResponse res;
        try {
            if (isDeltasGet) {
                res = handler.onPullDeltas();
            } else {
                if (decrypted.payload() == null || !decrypted.payload().isJsonObject()) {
                    JsonObject errObj = new JsonObject();
                    errObj.addProperty("ok", false);
                    JsonObject err = new JsonObject();
                    err.addProperty("code", "BAD_REQUEST");
                    err.addProperty("message", "Expected decrypted JSON object");
                    errObj.add("error", err);
                    res = new EntitlementHttpResponse(400, errObj);
                } else {
                    JsonObject payloadObj = decrypted.payload().getAsJsonObject();
                    res = switch (path) {
                        case "/api/v1/entitlements/upsert" -> handler.onUpsert(payloadObj);
                        case "/api/v1/entitlements/revoke" -> handler.onRevoke(payloadObj);
                        case "/api/v1/entitlements/grants" -> handler.onGrant(payloadObj);
                        case "/api/v1/entitlements/deltas/ack" -> handler.onAckDeltas(payloadObj);
                        case "/api/v1/entitlements/reconcile" -> handler.onReconcile(payloadObj);
                        case "/api/v1/entitlements/display" -> handler.onEvaluateDisplay(payloadObj);
                        default -> new EntitlementHttpResponse(404, new JsonObject());
                    };
                }
            }
        } catch (Exception err) {
            JsonObject errObj = new JsonObject();
            errObj.addProperty("ok", false);
            JsonObject inner = new JsonObject();
            inner.addProperty("code", "INTERNAL_ERROR");
            inner.addProperty("message", err.getMessage() != null ? err.getMessage() : "Internal error");
            errObj.add("error", inner);
            res = new EntitlementHttpResponse(500, errObj);
        }

        try {
            HelperCrypto.EncryptedEnvelope encRes = HelperCrypto.encryptResponseEnvelope(
                authToken,
                res.status(),
                method,
                pathWithQuery,
                decrypted.timestamp(),
                decrypted.nonce(),
                res.body()
            );
            Headers respHeaders = exchange.getResponseHeaders();
            for (Map.Entry<String, String> h : encRes.headers().entrySet()) {
                respHeaders.set(h.getKey(), h.getValue());
            }
            exchange.sendResponseHeaders(res.status(), encRes.body().length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(encRes.body());
            }
        } catch (HelperCrypto.HelperCryptoException err) {
            sendJson(exchange, 500, false,
                "{\"ok\":false,\"error\":{\"code\":\"" + escapeJson(err.code())
                    + "\",\"message\":\"" + escapeJson(err.getMessage()) + "\"}}");
        }
    }

    private void handleIgnVerifyResult(HttpExchange exchange) throws IOException {
        IgnVerifyResultHandler handler = this.ignVerifyResultHandler;
        if (handler == null) {
            sendJson(exchange, 503, false,
                "{\"ok\":false,\"error\":{\"code\":\"IGN_VERIFY_DISABLED\",\"message\":\"IGN verification result delivery is disabled on this server\"}}");
            return;
        }

        byte[] bodyBytes = readLimitedBody(exchange.getRequestBody(), MAX_VERIFY_BODY_BYTES);
        if (bodyBytes == null) {
            sendJson(exchange, 413, false,
                "{\"ok\":false,\"error\":{\"code\":\"PAYLOAD_TOO_LARGE\",\"message\":\"Request body exceeds limit\"}}");
            return;
        }

        JsonObject obj = parseRequestJsonObject(bodyBytes);
        if (obj == null) {
            sendJson(exchange, 400, false,
                "{\"ok\":false,\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Malformed JSON object\"}}");
            return;
        }

        JsonElement okEl = obj.get("ok");
        if (okEl == null || !okEl.isJsonPrimitive() || !okEl.getAsJsonPrimitive().isBoolean()) {
            sendJson(exchange, 400, false,
                "{\"ok\":false,\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"Missing boolean ok field\"}}");
            return;
        }

        String minecraftUsername = jsonStringOrNull(obj, "minecraftUsername");
        String minecraftUuid = jsonStringOrNull(obj, "minecraftUuid");
        if ((minecraftUsername == null || minecraftUsername.isBlank())
            && (minecraftUuid == null || minecraftUuid.isBlank())) {
            sendJson(exchange, 400, false,
                "{\"ok\":false,\"error\":{\"code\":\"BAD_REQUEST\",\"message\":\"At least one of minecraftUuid or minecraftUsername is required\"}}");
            return;
        }

        IgnVerifyResultPayload payload = new IgnVerifyResultPayload(
            okEl.getAsBoolean(),
            minecraftUsername != null ? minecraftUsername.trim() : null,
            minecraftUuid != null ? minecraftUuid.trim() : null,
            jsonStringOrNull(obj, "displayName"),
            jsonStringOrNull(obj, "code"),
            jsonStringOrNull(obj, "message")
        );

        boolean notified = handler.onVerifyResult(payload);
        sendJson(exchange, 200, false, "{\"ok\":true,\"notified\":" + notified + "}");
    }

    private static JsonObject parseRequestJsonObject(byte[] bodyBytes) {
        String rawJson = new String(bodyBytes, StandardCharsets.UTF_8);
        try {
            JsonElement parsed = JsonParser.parseString(rawJson);
            return (parsed != null && parsed.isJsonObject()) ? parsed.getAsJsonObject() : null;
        } catch (JsonParseException err) {
            return null;
        }
    }

    private static String jsonStringOrNull(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) {
            return null;
        }
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return null;
        }
        return el.getAsString();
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
        headers.set("Access-Control-Allow-Headers",
            "Authorization, Content-Type, If-None-Match, X-Protocol-Version, X-Timestamp, X-Nonce, X-Content-Encoding, X-Auth-Tag");
        headers.set("Access-Control-Expose-Headers",
            "ETag, X-HowToGo-Content-Hash, X-Protocol-Version, X-Timestamp, X-Nonce, X-Content-Encoding");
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
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
