package bili.dongsz.howtogo.export.tfg;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Pure-Java asynchronous bridge engine for TFG Online two-way live server chat:
 * <ul>
 *   <li>Buffers outbound Minecraft chat/system events and micro-batches them to {@code POST /api/v1/server/chat/ingest}</li>
 *   <li>Deduplicates inbound web messages across direct push and fallback outbox polling</li>
 *   <li>Optionally polls {@code GET /api/v1/server/chat/outbox} and acknowledges delivered IDs</li>
 * </ul>
 * All network I/O runs strictly on daemon background threads with rate-limited error logging.
 */
public final class TfgChatBridgeEngine {

    private static final int MAX_QUEUE_SIZE = 256;
    private static final long FLUSH_DELAY_MS = 200L;
    private static final long ERROR_LOG_THROTTLE_MS = 60_000L;

    private final TfgOnlineClient client;
    private final int outboxPollIntervalSeconds;
    private final Consumer<TfgChatModels.WebChatMessage> onDeliverToGame;
    private final BiConsumer<String, Throwable> logWarn;
    private final Consumer<String> logInfo;

    private final TfgChatModels.WebChatDeduplicator deduplicator = new TfgChatModels.WebChatDeduplicator();
    private final ConcurrentLinkedQueue<TfgChatModels.ChatIngestItem> outboundQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger outboundQueueSize = new AtomicInteger(0);
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);

    private final AtomicLong lastIngestErrorLogMs = new AtomicLong(0L);
    private final AtomicLong lastOutboxErrorLogMs = new AtomicLong(0L);
    private final AtomicBoolean ingestFailing = new AtomicBoolean(false);
    private final AtomicBoolean outboxFailing = new AtomicBoolean(false);

    private ScheduledExecutorService scheduler;

    public TfgChatBridgeEngine(
        TfgOnlineClient client,
        int outboxPollIntervalSeconds,
        Consumer<TfgChatModels.WebChatMessage> onDeliverToGame,
        Consumer<String> logInfo,
        BiConsumer<String, Throwable> logWarn
    ) {
        this.client = client;
        this.outboxPollIntervalSeconds = Math.max(0, outboxPollIntervalSeconds);
        this.onDeliverToGame = onDeliverToGame;
        this.logInfo = logInfo != null ? logInfo : msg -> {};
        this.logWarn = logWarn != null ? logWarn : (msg, err) -> {};
    }

    public synchronized void start() {
        if (running.getAndSet(true)) {
            return;
        }
        if (client == null || !client.isConfigured()) {
            // Pull-only / zero-outbound mode: no outbound scheduler threads or polling tasks.
            return;
        }
        scheduler = Executors.newScheduledThreadPool(2, runnable -> {
            Thread t = new Thread(runnable, "howtogo-tfg-chat-bridge");
            t.setDaemon(true);
            return t;
        });

        if (outboxPollIntervalSeconds > 0) {
            scheduler.scheduleWithFixedDelay(
                this::pollOutboxOnceSafe,
                outboxPollIntervalSeconds,
                outboxPollIntervalSeconds,
                TimeUnit.SECONDS
            );
        }
    }

    public synchronized void stop() {
        if (!running.getAndSet(false)) {
            return;
        }
        // Best-effort final drain only if queue has items and client is configured, bounded by short shutdown.
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        outboundQueue.clear();
        outboundQueueSize.set(0);
        flushScheduled.set(false);
        deduplicator.clear();
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * Handles an inbound message received from direct HTTP push or outbox polling.
     *
     * @return {@code true} if the message was new and forwarded to {@code onDeliverToGame},
     *         {@code false} if it was a duplicate or invalid.
     */
    public boolean handleInboundMessage(TfgChatModels.WebChatMessage message) {
        if (message == null || message.id() == null || message.id().isBlank()) {
            return false;
        }
        if (!deduplicator.tryMarkDelivered(message.id(), System.currentTimeMillis())) {
            return false;
        }
        if (onDeliverToGame != null) {
            onDeliverToGame.accept(message);
        }
        return true;
    }

    /**
     * Enqueues a Minecraft chat/system event for asynchronous micro-batched ingest to TFG Online.
     * Never blocks the caller.
     */
    public void enqueueOutbound(TfgChatModels.ChatIngestItem item) {
        if (!running.get() || item == null || client == null || !client.isConfigured()) {
            return;
        }
        // Keep queue bounded so an offline web server never causes unbounded memory growth.
        while (outboundQueueSize.get() >= MAX_QUEUE_SIZE) {
            if (outboundQueue.poll() != null) {
                outboundQueueSize.decrementAndGet();
            } else {
                break;
            }
        }
        outboundQueue.offer(item);
        outboundQueueSize.incrementAndGet();
        scheduleFlush();
    }

    private void scheduleFlush() {
        ScheduledExecutorService exec = this.scheduler;
        if (exec == null || exec.isShutdown()) {
            return;
        }
        if (flushScheduled.compareAndSet(false, true)) {
            try {
                exec.schedule(this::flushOutboundSafe, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS);
            } catch (RuntimeException ignored) {
                flushScheduled.set(false);
            }
        }
    }

    /**
     * Package-private synchronous flush for deterministic testing and scheduler execution.
     */
    void flushOutboundSafe() {
        flushScheduled.set(false);
        if (client == null || !client.isConfigured()) {
            return;
        }
        try {
            while (true) {
                List<TfgChatModels.ChatIngestItem> batch = new ArrayList<>(TfgOnlineClient.MAX_INGEST_BATCH_SIZE);
                while (batch.size() < TfgOnlineClient.MAX_INGEST_BATCH_SIZE) {
                    TfgChatModels.ChatIngestItem item = outboundQueue.poll();
                    if (item == null) {
                        break;
                    }
                    outboundQueueSize.decrementAndGet();
                    batch.add(item);
                }
                if (batch.isEmpty()) {
                    return;
                }

                TfgOnlineClient.IngestResult result = client.ingestChatMessages(batch);
                if (!result.ok()) {
                    // One quick retry (idempotent thanks to externalId) for transient network hiccups
                    if (result.httpStatus() == 0 || result.httpStatus() >= 500) {
                        result = client.ingestChatMessages(batch);
                    }
                }
                if (result.ok()) {
                    if (ingestFailing.getAndSet(false)) {
                        logInfo.accept("[HowToGo] TFG Online chat ingest recovered.");
                    }
                } else {
                    ingestFailing.set(true);
                    logThrottled(
                        lastIngestErrorLogMs,
                        "[HowToGo] TFG Online chat ingest failed (status=" + result.httpStatus()
                            + ", code=" + result.errorCode() + "): " + result.errorMessage(),
                        null
                    );
                    // Drop remaining batches on this cycle if web is down, letting future messages try fresh.
                    return;
                }
            }
        } catch (Throwable err) {
            ingestFailing.set(true);
            logThrottled(lastIngestErrorLogMs, "[HowToGo] TFG Online chat ingest error: " + err.getMessage(), err);
        } finally {
            if (!outboundQueue.isEmpty() && running.get()) {
                scheduleFlush();
            }
        }
    }

    /**
     * Polls TFG Online's fallback outbox once, delivers any unseen messages, and acknowledges fetched IDs.
     */
    public void pollOutboxOnceSafe() {
        if (client == null || !client.isConfigured()) {
            return;
        }
        try {
            TfgOnlineClient.OutboxFetchResult fetch = client.fetchChatOutbox(25, false);
            if (!fetch.ok()) {
                outboxFailing.set(true);
                logThrottled(
                    lastOutboxErrorLogMs,
                    "[HowToGo] TFG Online chat outbox poll failed (status=" + fetch.httpStatus()
                        + ", code=" + fetch.errorCode() + "): " + fetch.errorMessage(),
                    null
                );
                return;
            }
            if (outboxFailing.getAndSet(false)) {
                logInfo.accept("[HowToGo] TFG Online chat outbox polling recovered.");
            }
            List<TfgChatModels.WebChatMessage> messages = fetch.messages();
            if (messages.isEmpty()) {
                return;
            }
            List<String> idsToAck = new ArrayList<>(messages.size());
            for (TfgChatModels.WebChatMessage msg : messages) {
                handleInboundMessage(msg);
                if (msg.id() != null && !msg.id().isBlank()) {
                    idsToAck.add(msg.id());
                }
            }
            if (!idsToAck.isEmpty()) {
                TfgOnlineClient.OutboxAckResult ack = client.ackChatOutbox(idsToAck);
                if (!ack.ok()) {
                    logThrottled(
                        lastOutboxErrorLogMs,
                        "[HowToGo] TFG Online chat outbox ack failed (status=" + ack.httpStatus()
                            + ", code=" + ack.errorCode() + "): " + ack.errorMessage(),
                        null
                    );
                }
            }
        } catch (Throwable err) {
            outboxFailing.set(true);
            logThrottled(lastOutboxErrorLogMs, "[HowToGo] TFG Online chat outbox poll error: " + err.getMessage(), err);
        }
    }

    private void logThrottled(AtomicLong lastLogMs, String message, Throwable err) {
        long now = System.currentTimeMillis();
        long prev = lastLogMs.get();
        if (now - prev >= ERROR_LOG_THROTTLE_MS && lastLogMs.compareAndSet(prev, now)) {
            logWarn.accept(message, err);
        }
    }
}
