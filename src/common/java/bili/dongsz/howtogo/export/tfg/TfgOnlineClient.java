package bili.dongsz.howtogo.export.tfg;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java outbound HTTP(S) client for TFG Online server endpoints:
 * <ul>
 *   <li>{@code POST /api/v1/server/ign-verify}</li>
 *   <li>{@code POST /api/v1/server/chat/ingest}</li>
 *   <li>{@code GET  /api/v1/server/chat/outbox}</li>
 *   <li>{@code POST /api/v1/server/chat/outbox}</li>
 * </ul>
 * All calls use UTF-8 JSON encoding and bounded connect/request timeouts.
 */
public final class TfgOnlineClient {

    public static final int MAX_INGEST_BATCH_SIZE = 50;
    public static final int MAX_ACK_BATCH_SIZE = 100;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final String baseUrl;
    private final String authToken;
    private final Duration requestTimeout;
    private final HttpClient httpClient;

    public TfgOnlineClient(String baseUrl, String authToken) {
        this(baseUrl, authToken, Duration.ofSeconds(5), Duration.ofSeconds(7));
    }

    public TfgOnlineClient(String baseUrl, String authToken, Duration connectTimeout, Duration requestTimeout) {
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.authToken = authToken == null ? "" : authToken.trim();
        this.requestTimeout = requestTimeout == null ? Duration.ofSeconds(7) : requestTimeout;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public boolean isConfigured() {
        return !baseUrl.isEmpty();
    }

    public IgnVerifyResult verifyIgn(String code, String minecraftUsername, String minecraftUuid) {
        if (!isConfigured()) {
            return IgnVerifyResult.networkError("TFG Online web_app_url is not configured");
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("code", code);
        payload.addProperty("minecraftUsername", minecraftUsername);
        if (minecraftUuid != null && !minecraftUuid.isBlank()) {
            payload.addProperty("minecraftUuid", minecraftUuid.trim());
        }

        HttpRequest request = newRequestBuilder("/api/v1/server/ign-verify")
            .header("Content-Type", "application/json; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload), StandardCharsets.UTF_8))
            .build();

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            JsonObject body = parseJsonObject(response.body());
            if (status == 200 && body != null && booleanOrFalse(body, "ok")) {
                return new IgnVerifyResult(
                    true,
                    false,
                    status,
                    stringOrNull(body, "userId"),
                    stringOrNull(body, "displayName"),
                    stringOrNull(body, "minecraftUsername"),
                    stringOrNull(body, "minecraftUuid"),
                    stringOrNull(body, "verifiedAt"),
                    null,
                    null
                );
            }
            ErrorBody err = extractError(body, status);
            return new IgnVerifyResult(
                false,
                false,
                status,
                null,
                null,
                null,
                null,
                null,
                err.code(),
                err.message()
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return IgnVerifyResult.networkError("Interrupted while contacting TFG Online");
        } catch (IOException | IllegalArgumentException e) {
            return IgnVerifyResult.networkError(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    public IngestResult ingestChatMessages(List<TfgChatModels.ChatIngestItem> items) {
        if (!isConfigured()) {
            return IngestResult.failure(0, "NOT_CONFIGURED", "TFG Online web_app_url is not configured");
        }
        if (items == null || items.isEmpty()) {
            return new IngestResult(true, 200, 0, 0, null, null);
        }

        int totalInserted = 0;
        int totalSkipped = 0;

        for (int start = 0; start < items.size(); start += MAX_INGEST_BATCH_SIZE) {
            int end = Math.min(items.size(), start + MAX_INGEST_BATCH_SIZE);
            List<TfgChatModels.ChatIngestItem> chunk = items.subList(start, end);

            JsonArray arr = new JsonArray();
            for (TfgChatModels.ChatIngestItem item : chunk) {
                JsonObject obj = new JsonObject();
                if (item.externalId() != null && !item.externalId().isBlank()) {
                    obj.addProperty("externalId", item.externalId());
                }
                obj.addProperty("kind", item.kind() != null && !item.kind().isBlank() ? item.kind() : "chat");
                obj.addProperty("senderIgn", item.senderIgn());
                if (item.senderUuid() != null && !item.senderUuid().isBlank()) {
                    obj.addProperty("senderUuid", item.senderUuid());
                }
                obj.addProperty("content", item.content());
                if (item.sentAt() != null && !item.sentAt().isBlank()) {
                    obj.addProperty("sentAt", item.sentAt());
                }
                arr.add(obj);
            }
            JsonObject payload = new JsonObject();
            payload.add("messages", arr);

            HttpRequest request = newRequestBuilder("/api/v1/server/chat/ingest")
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload), StandardCharsets.UTF_8))
                .build();

            try {
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                JsonObject body = parseJsonObject(response.body());
                if (status >= 200 && status < 300) {
                    totalInserted += intOrZero(body, "inserted");
                    totalSkipped += intOrZero(body, "skipped");
                } else {
                    ErrorBody err = extractError(body, status);
                    return IngestResult.failure(status, err.code(), err.message());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return IngestResult.failure(0, "INTERRUPTED", "Interrupted while ingesting chat");
            } catch (IOException | IllegalArgumentException e) {
                return IngestResult.failure(0, "NETWORK_ERROR", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            }
        }

        return new IngestResult(true, 200, totalInserted, totalSkipped, null, null);
    }

    public OutboxFetchResult fetchChatOutbox(int limit, boolean autoAck) {
        if (!isConfigured()) {
            return OutboxFetchResult.failure(0, "NOT_CONFIGURED", "TFG Online web_app_url is not configured");
        }
        int clampedLimit = Math.max(1, Math.min(50, limit));
        String path = "/api/v1/server/chat/outbox?limit=" + clampedLimit + (autoAck ? "&ack=1" : "");

        HttpRequest request = newRequestBuilder(path)
            .GET()
            .build();

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            JsonObject body = parseJsonObject(response.body());
            if (status == 200 && body != null) {
                List<TfgChatModels.WebChatMessage> messages = new ArrayList<>();
                JsonElement messagesEl = body.get("messages");
                if (messagesEl != null && messagesEl.isJsonArray()) {
                    for (JsonElement el : messagesEl.getAsJsonArray()) {
                        if (!el.isJsonObject()) continue;
                        TfgChatModels.WebChatMessage parsed = parseWebChatMessage(el.getAsJsonObject());
                        if (parsed != null) {
                            messages.add(parsed);
                        }
                    }
                }
                return new OutboxFetchResult(true, status, messages, null, null);
            }
            ErrorBody err = extractError(body, status);
            return OutboxFetchResult.failure(status, err.code(), err.message());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return OutboxFetchResult.failure(0, "INTERRUPTED", "Interrupted while fetching chat outbox");
        } catch (IOException | IllegalArgumentException e) {
            return OutboxFetchResult.failure(0, "NETWORK_ERROR", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    public OutboxAckResult ackChatOutbox(List<String> ids) {
        if (!isConfigured()) {
            return OutboxAckResult.failure(0, "NOT_CONFIGURED", "TFG Online web_app_url is not configured");
        }
        if (ids == null || ids.isEmpty()) {
            return new OutboxAckResult(true, 200, 0, null, null);
        }

        int totalAcked = 0;
        for (int start = 0; start < ids.size(); start += MAX_ACK_BATCH_SIZE) {
            int end = Math.min(ids.size(), start + MAX_ACK_BATCH_SIZE);
            JsonArray arr = new JsonArray();
            for (int i = start; i < end; i++) {
                String id = ids.get(i);
                if (id != null && !id.isBlank()) {
                    arr.add(id.trim());
                }
            }
            if (arr.isEmpty()) continue;

            JsonObject payload = new JsonObject();
            payload.add("ids", arr);

            HttpRequest request = newRequestBuilder("/api/v1/server/chat/outbox")
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload), StandardCharsets.UTF_8))
                .build();

            try {
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                JsonObject body = parseJsonObject(response.body());
                if (status >= 200 && status < 300) {
                    totalAcked += intOrZero(body, "acknowledged");
                } else {
                    ErrorBody err = extractError(body, status);
                    return OutboxAckResult.failure(status, err.code(), err.message());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return OutboxAckResult.failure(0, "INTERRUPTED", "Interrupted while acknowledging outbox");
            } catch (IOException | IllegalArgumentException e) {
                return OutboxAckResult.failure(0, "NETWORK_ERROR", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            }
        }

        return new OutboxAckResult(true, 200, totalAcked, null, null);
    }

    /**
     * Parses a JSON object matching the inbound {@code POST /api/v1/chat/send} or outbox message schema.
     * Returns {@code null} if required fields ({@code id}, {@code senderIgn}, {@code content}) are missing or blank.
     */
    public static TfgChatModels.WebChatMessage parseWebChatMessage(JsonObject obj) {
        if (obj == null) return null;
        String id = stringOrNull(obj, "id");
        String rawIgn = stringOrNull(obj, "senderIgn");
        String rawContent = stringOrNull(obj, "content");
        if (id == null || id.isBlank() || rawIgn == null || rawContent == null) {
            return null;
        }
        String ign = TfgChatFormat.sanitizeIgn(rawIgn);
        String content = TfgChatFormat.sanitizeChatContent(rawContent);
        if (ign.isEmpty() || content.isEmpty()) {
            return null;
        }
        long seq = longOrZero(obj, "seq");
        String displayName = stringOrNull(obj, "senderDisplayName");
        String email = stringOrNull(obj, "senderEmail");
        String hoverText = stringOrNull(obj, "hoverText");
        String createdAt = stringOrNull(obj, "createdAt");
        return new TfgChatModels.WebChatMessage(
            id.trim(),
            seq,
            ign,
            displayName,
            email,
            hoverText,
            content,
            createdAt
        );
    }

    private HttpRequest.Builder newRequestBuilder(String pathAndQuery) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery))
            .timeout(requestTimeout)
            .header("Accept", "application/json");
        if (!authToken.isEmpty()) {
            builder.header("Authorization", "Bearer " + authToken);
        }
        return builder;
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    private static JsonObject parseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            JsonElement el = JsonParser.parseString(raw);
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (JsonParseException ignored) {
            return null;
        }
    }

    private static ErrorBody extractError(JsonObject body, int status) {
        if (body != null && body.has("error") && body.get("error").isJsonObject()) {
            JsonObject err = body.getAsJsonObject("error");
            String code = stringOrNull(err, "code");
            String msg = stringOrNull(err, "message");
            return new ErrorBody(
                code != null ? code : ("HTTP_" + status),
                msg != null ? msg : ("HTTP " + status)
            );
        }
        return new ErrorBody("HTTP_" + status, "HTTP " + status);
    }

    private static String stringOrNull(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) return null;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
        return el.getAsString();
    }

    private static boolean booleanOrFalse(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) return false;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return false;
        try {
            return el.getAsBoolean();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static int intOrZero(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) return 0;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return 0;
        try {
            return el.getAsInt();
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    private static long longOrZero(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) return 0L;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return 0L;
        try {
            return el.getAsLong();
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }

    private record ErrorBody(String code, String message) {
    }

    public record IgnVerifyResult(
        boolean ok,
        boolean networkError,
        int httpStatus,
        String userId,
        String displayName,
        String minecraftUsername,
        String minecraftUuid,
        String verifiedAt,
        String errorCode,
        String errorMessage
    ) {
        public static IgnVerifyResult networkError(String message) {
            return new IgnVerifyResult(false, true, 0, null, null, null, null, null, "NETWORK_ERROR", message);
        }
    }

    public record IngestResult(
        boolean ok,
        int httpStatus,
        int inserted,
        int skipped,
        String errorCode,
        String errorMessage
    ) {
        public static IngestResult failure(int status, String code, String message) {
            return new IngestResult(false, status, 0, 0, code, message);
        }
    }

    public record OutboxFetchResult(
        boolean ok,
        int httpStatus,
        List<TfgChatModels.WebChatMessage> messages,
        String errorCode,
        String errorMessage
    ) {
        public static OutboxFetchResult failure(int status, String code, String message) {
            return new OutboxFetchResult(false, status, List.of(), code, message);
        }
    }

    public record OutboxAckResult(
        boolean ok,
        int httpStatus,
        int acknowledged,
        String errorCode,
        String errorMessage
    ) {
        public static OutboxAckResult failure(int status, String code, String message) {
            return new OutboxAckResult(false, status, 0, code, message);
        }
    }
}
