package bili.dongsz.howtogo.export.tfg.entitlement;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Asynchronous MC -&gt; Web encrypted delta pusher.
 * Immediately attempts to push committed execution deltas to {@code POST /api/v1/server/entitlements/deltas};
 * if outbound HTTPS is unavailable or disabled, deltas remain safely in the disk outbox for pull/ack.
 */
public final class EntitlementDeltaPusher {

    public static final String DELTAS_PATH = "/api/v1/server/entitlements/deltas";
    public static final int MAX_BATCH_SIZE = 500;

    public record FlushResult(boolean ok, int sentCount, int ackedCount, String message) {
    }

    private final EntitlementStore store;
    private final EntitlementAuditLogger auditLogger;
    private final Supplier<String> webAppUrlSupplier;
    private final Supplier<String> tokenSupplier;
    private final Supplier<Boolean> pushEnabledSupplier;
    private final HttpClient httpClient;
    private final ExecutorService executor;
    private final AtomicBoolean flushQueued = new AtomicBoolean(false);

    public EntitlementDeltaPusher(
        EntitlementStore store,
        EntitlementAuditLogger auditLogger,
        Supplier<String> webAppUrlSupplier,
        Supplier<String> tokenSupplier,
        Supplier<Boolean> pushEnabledSupplier
    ) {
        this.store = store;
        this.auditLogger = auditLogger;
        this.webAppUrlSupplier = webAppUrlSupplier;
        this.tokenSupplier = tokenSupplier;
        this.pushEnabledSupplier = pushEnabledSupplier;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "howtogo-entitlement-push");
            t.setDaemon(true);
            return t;
        });
    }

    public void triggerAsyncFlush() {
        if (!Boolean.TRUE.equals(pushEnabledSupplier.get()) || executor.isShutdown()) {
            return;
        }
        if (flushQueued.compareAndSet(false, true)) {
            executor.execute(() -> {
                flushQueued.set(false);
                flushSync();
            });
        }
    }

    public CompletableFuture<FlushResult> flushNowAsync() {
        if (executor.isShutdown()) {
            return CompletableFuture.completedFuture(new FlushResult(false, 0, 0, "Pusher is shut down"));
        }
        return CompletableFuture.supplyAsync(this::flushSync, executor);
    }

    public FlushResult flushSync() {
        List<EntitlementModels.EntitlementDelta> pending = store.peekOutbox(MAX_BATCH_SIZE);
        if (pending.isEmpty()) {
            return new FlushResult(true, 0, 0, "Outbox is empty");
        }
        String baseUrl = normalizeBaseUrl(webAppUrlSupplier.get());
        String secret = tokenSupplier.get() == null ? "" : tokenSupplier.get().trim();
        if (baseUrl.isEmpty() || secret.isEmpty()) {
            return new FlushResult(false, 0, 0, "web_app_url or auth_token not configured; deltas retained in outbox");
        }

        try {
            JsonObject payload = new JsonObject();
            JsonArray arr = new JsonArray();
            for (EntitlementModels.EntitlementDelta d : pending) {
                arr.add(d.toJson());
            }
            payload.add("deltas", arr);

            HelperCrypto.EncryptedEnvelope reqEnv = HelperCrypto.encryptRequestEnvelope(
                secret,
                "POST",
                DELTAS_PATH,
                payload
            );

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(baseUrl + DELTAS_PATH))
                .timeout(Duration.ofSeconds(8))
                .POST(HttpRequest.BodyPublishers.ofByteArray(reqEnv.body()));
            for (Map.Entry<String, String> h : reqEnv.headers().entrySet()) {
                reqBuilder.header(h.getKey(), h.getValue());
            }

            HttpResponse<byte[]> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray());
            int status = resp.statusCode();

            Map<String, String> respHeaders = new HashMap<>();
            resp.headers().map().forEach((k, v) -> {
                if (v != null && !v.isEmpty()) {
                    respHeaders.put(k, v.get(0));
                }
            });

            if (status != 200) {
                String msg = "HTTP " + status;
                if (auditLogger != null) {
                    auditLogger.logSyncEvent("push_deltas_failed", msg);
                }
                return new FlushResult(false, pending.size(), 0, msg);
            }

            JsonElement decoded = HelperCrypto.decryptResponseEnvelope(
                secret,
                status,
                "POST",
                DELTAS_PATH,
                reqEnv.timestamp(),
                reqEnv.nonce(),
                respHeaders,
                resp.body()
            );

            if (!decoded.isJsonObject()) {
                return new FlushResult(false, pending.size(), 0, "Invalid JSON response");
            }
            JsonObject obj = decoded.getAsJsonObject();
            List<String> ackedIds = new ArrayList<>();
            JsonElement ackEl = obj.get("acked_event_ids");
            if (ackEl != null && ackEl.isJsonArray()) {
                for (JsonElement idEl : ackEl.getAsJsonArray()) {
                    if (idEl != null && idEl.isJsonPrimitive()) {
                        ackedIds.add(idEl.getAsString());
                    }
                }
            }
            int removed = store.ackOutbox(ackedIds);
            if (auditLogger != null) {
                auditLogger.logSyncEvent("push_deltas_ok", "sent=" + pending.size() + " acked=" + removed);
            }
            return new FlushResult(true, pending.size(), removed, "Synced " + removed + " delta(s)");
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            return new FlushResult(false, pending.size(), 0, "Interrupted");
        } catch (Exception err) {
            String msg = err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName();
            if (auditLogger != null) {
                auditLogger.logSyncEvent("push_deltas_error", msg);
            }
            return new FlushResult(false, pending.size(), 0, msg);
        }
    }

    public void stop() {
        executor.shutdown();
        try {
            executor.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }
}
