package bili.dongsz.howtogo.export.tfg;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Pure-Java bounded in-memory ring buffer with asynchronous debounced JSONL disk persistence
 * for Minecraft &rarr; TFG Online pull-based chat sync ({@code GET /api/v1/chat/events}).
 *
 * <p>Appends happen in O(1) strictly in memory (never touching disk on the server tick thread),
 * reads serve directly from RAM, and dirty state is flushed asynchronously every ~5 seconds
 * (plus synchronously on {@link #stop()}).
 */
public final class TfgChatEventBuffer {

    public static final int DEFAULT_CAPACITY = 4096;
    public static final int MIN_CAPACITY = 16;
    public static final int MAX_CAPACITY = 65536;
    public static final int DEFAULT_PAGE_LIMIT = 50;
    public static final int MAX_PAGE_LIMIT = 100;
    public static final long DEFAULT_FLUSH_DEBOUNCE_MS = 5_000L;

    private static final Set<String> VALID_KINDS = Set.of("chat", "system", "join", "leave", "death");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    public record ChatEvent(
        long seq,
        String externalId,
        String kind,
        String senderIgn,
        String senderUuid,
        String content,
        String sentAt
    ) {
    }

    public record EventPage(
        String bufferEpoch,
        long oldestSeq,
        long latestSeq,
        boolean hasMore,
        List<ChatEvent> messages
    ) {
    }

    private record PersistSnapshot(
        String bufferEpoch,
        long nextSeq,
        List<ChatEvent> events
    ) {
    }

    private final int capacity;
    private final Path persistenceFile;
    private final long flushDebounceMs;
    private final BiConsumer<String, Throwable> logWarn;

    private final Object lock = new Object();
    private final ArrayDeque<ChatEvent> ring;
    private String bufferEpoch;
    private long nextSeq;
    private boolean dirty;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private ScheduledExecutorService ioScheduler;

    public TfgChatEventBuffer(int capacity, Path persistenceFile) {
        this(capacity, persistenceFile, DEFAULT_FLUSH_DEBOUNCE_MS, null);
    }

    public TfgChatEventBuffer(
        int capacity,
        Path persistenceFile,
        long flushDebounceMs,
        BiConsumer<String, Throwable> logWarn
    ) {
        this.capacity = Math.max(MIN_CAPACITY, Math.min(MAX_CAPACITY, capacity));
        this.persistenceFile = persistenceFile;
        this.flushDebounceMs = Math.max(50L, flushDebounceMs);
        this.logWarn = logWarn != null ? logWarn : (msg, err) -> {};
        this.ring = new ArrayDeque<>(Math.min(this.capacity, 256));
        this.bufferEpoch = UUID.randomUUID().toString();
        this.nextSeq = 1L;
        loadFromDisk();
    }

    public synchronized void start() {
        if (running.getAndSet(true)) {
            return;
        }
        if (persistenceFile != null) {
            ioScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread t = new Thread(runnable, "howtogo-chat-buffer-io");
                t.setDaemon(true);
                return t;
            });
        }
    }

    public synchronized void stop() {
        running.set(false);
        if (ioScheduler != null) {
            ioScheduler.shutdownNow();
            ioScheduler = null;
        }
        flushScheduled.set(false);
        flushNow();
    }

    public int getCapacity() {
        return capacity;
    }

    public String getBufferEpoch() {
        synchronized (lock) {
            return bufferEpoch;
        }
    }

    public long getLatestSeq() {
        synchronized (lock) {
            return Math.max(0L, nextSeq - 1L);
        }
    }

    public int size() {
        synchronized (lock) {
            return ring.size();
        }
    }

    /**
     * Appends a sanitized Minecraft chat or system event to the ring buffer in O(1) time.
     *
     * @return the newly assigned {@link ChatEvent}, or {@code null} if sender/content are blank.
     */
    public ChatEvent append(
        String externalId,
        String kind,
        String senderIgn,
        String senderUuid,
        String content,
        String sentAt
    ) {
        String normalizedKind = (kind != null && VALID_KINDS.contains(kind)) ? kind : "chat";
        String cleanIgn = TfgChatFormat.sanitizeIgn(senderIgn);
        if (cleanIgn.isEmpty() && "system".equals(normalizedKind)) {
            cleanIgn = "Server";
        }
        String cleanContent = TfgChatFormat.sanitizeIngestContent(content);
        if (cleanIgn.isEmpty() || cleanContent.isEmpty()) {
            return null;
        }
        String cleanExtId = (externalId != null && !externalId.isBlank())
            ? externalId.trim()
            : UUID.randomUUID().toString();
        String cleanUuid = (senderUuid != null && !senderUuid.isBlank()) ? senderUuid.trim() : null;
        String cleanSentAt = (sentAt != null && !sentAt.isBlank()) ? sentAt.trim() : Instant.now().toString();

        ChatEvent event;
        synchronized (lock) {
            long seq = nextSeq++;
            event = new ChatEvent(seq, cleanExtId, normalizedKind, cleanIgn, cleanUuid, cleanContent, cleanSentAt);
            ring.addLast(event);
            while (ring.size() > capacity) {
                ring.removeFirst();
            }
            dirty = true;
        }
        scheduleFlush();
        return event;
    }

    public ChatEvent append(TfgChatModels.ChatIngestItem item) {
        if (item == null) {
            return null;
        }
        return append(
            item.externalId(),
            item.kind(),
            item.senderIgn(),
            item.senderUuid(),
            item.content(),
            item.sentAt()
        );
    }

    /**
     * Queries buffered events with {@code seq > afterSeq} in strictly ascending {@code seq} order.
     * Pure in-memory operation.
     */
    public EventPage queryAfter(long afterSeq, int limit) {
        long safeAfter = Math.max(0L, afterSeq);
        int clampedLimit = Math.max(1, Math.min(MAX_PAGE_LIMIT, limit));

        synchronized (lock) {
            long oldestSeq = ring.isEmpty() ? 0L : ring.peekFirst().seq();
            long latestSeq = Math.max(0L, nextSeq - 1L);

            if (ring.isEmpty() || safeAfter >= latestSeq) {
                return new EventPage(bufferEpoch, oldestSeq, latestSeq, false, List.of());
            }

            List<ChatEvent> page = new ArrayList<>(Math.min(clampedLimit, ring.size()));
            boolean hasMore = false;
            for (ChatEvent ev : ring) {
                if (ev.seq() <= safeAfter) {
                    continue;
                }
                if (page.size() < clampedLimit) {
                    page.add(ev);
                } else {
                    hasMore = true;
                    break;
                }
            }
            return new EventPage(bufferEpoch, oldestSeq, latestSeq, hasMore, page);
        }
    }

    /**
     * Synchronously flushes dirty state to disk if a persistence file is configured.
     */
    public void flushNow() {
        flushScheduled.set(false);
        if (persistenceFile == null) {
            return;
        }
        PersistSnapshot snap;
        synchronized (lock) {
            if (!dirty) {
                return;
            }
            dirty = false;
            snap = new PersistSnapshot(bufferEpoch, nextSeq, new ArrayList<>(ring));
        }

        try {
            writeSnapshotToDisk(snap);
        } catch (IOException err) {
            synchronized (lock) {
                dirty = true;
            }
            logWarn.accept("[HowToGo] Failed persisting chat event buffer to " + persistenceFile + ": " + err.getMessage(), err);
        }
    }

    private void scheduleFlush() {
        if (persistenceFile == null) {
            return;
        }
        ScheduledExecutorService exec = this.ioScheduler;
        if (exec == null || exec.isShutdown() || !running.get()) {
            return;
        }
        if (flushScheduled.compareAndSet(false, true)) {
            try {
                exec.schedule(this::flushNow, flushDebounceMs, TimeUnit.MILLISECONDS);
            } catch (RuntimeException ignored) {
                flushScheduled.set(false);
            }
        }
    }

    private void writeSnapshotToDisk(PersistSnapshot snap) throws IOException {
        Path parent = persistenceFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = persistenceFile.resolveSibling(persistenceFile.getFileName() + ".tmp");
        try (BufferedWriter writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            JsonObject meta = new JsonObject();
            meta.addProperty("_meta", true);
            meta.addProperty("version", 1);
            meta.addProperty("bufferEpoch", snap.bufferEpoch());
            meta.addProperty("nextSeq", snap.nextSeq());
            writer.write(GSON.toJson(meta));
            writer.newLine();

            for (ChatEvent ev : snap.events()) {
                JsonObject obj = new JsonObject();
                obj.addProperty("seq", ev.seq());
                obj.addProperty("externalId", ev.externalId());
                obj.addProperty("kind", ev.kind());
                obj.addProperty("senderIgn", ev.senderIgn());
                if (ev.senderUuid() != null) {
                    obj.addProperty("senderUuid", ev.senderUuid());
                } else {
                    obj.add("senderUuid", null);
                }
                obj.addProperty("content", ev.content());
                obj.addProperty("sentAt", ev.sentAt());
                writer.write(GSON.toJson(obj));
                writer.newLine();
            }
        }
        try {
            Files.move(tmp, persistenceFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tmp, persistenceFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void loadFromDisk() {
        if (persistenceFile == null || !Files.isRegularFile(persistenceFile)) {
            return;
        }
        String loadedEpoch = null;
        long loadedNextSeq = 1L;
        long maxSeq = 0L;
        ArrayDeque<ChatEvent> loaded = new ArrayDeque<>();

        try (BufferedReader reader = Files.newBufferedReader(persistenceFile, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonObject obj;
                try {
                    JsonElement el = JsonParser.parseString(line);
                    if (el == null || !el.isJsonObject()) {
                        continue;
                    }
                    obj = el.getAsJsonObject();
                } catch (JsonParseException ignored) {
                    // Tolerate any truncated trailing line from an unclean server crash.
                    continue;
                }

                if (obj.has("_meta") && obj.get("_meta").isJsonPrimitive() && obj.get("_meta").getAsBoolean()) {
                    String epoch = stringOrNull(obj, "bufferEpoch");
                    if (epoch != null && !epoch.isBlank()) {
                        loadedEpoch = epoch.trim();
                    }
                    long ns = longOrZero(obj, "nextSeq");
                    if (ns > loadedNextSeq) {
                        loadedNextSeq = ns;
                    }
                    continue;
                }

                long seq = longOrZero(obj, "seq");
                String extId = stringOrNull(obj, "externalId");
                String kind = stringOrNull(obj, "kind");
                String senderIgn = stringOrNull(obj, "senderIgn");
                String senderUuid = stringOrNull(obj, "senderUuid");
                String content = stringOrNull(obj, "content");
                String sentAt = stringOrNull(obj, "sentAt");
                if (seq <= 0 || senderIgn == null || senderIgn.isBlank() || content == null || content.isBlank()) {
                    continue;
                }
                if (extId == null || extId.isBlank()) {
                    extId = UUID.randomUUID().toString();
                }
                if (kind == null || !VALID_KINDS.contains(kind)) {
                    kind = "chat";
                }
                if (sentAt == null || sentAt.isBlank()) {
                    sentAt = Instant.now().toString();
                }
                if (senderUuid != null && senderUuid.isBlank()) {
                    senderUuid = null;
                }
                loaded.addLast(new ChatEvent(seq, extId, kind, senderIgn, senderUuid, content, sentAt));
                if (seq > maxSeq) {
                    maxSeq = seq;
                }
                while (loaded.size() > capacity) {
                    loaded.removeFirst();
                }
            }
        } catch (IOException err) {
            logWarn.accept("[HowToGo] Failed reading chat event buffer from " + persistenceFile + ": " + err.getMessage(), err);
            return;
        }

        synchronized (lock) {
            if (loadedEpoch != null) {
                this.bufferEpoch = loadedEpoch;
            }
            this.nextSeq = Math.max(loadedNextSeq, maxSeq + 1L);
            this.ring.clear();
            this.ring.addAll(loaded);
            this.dirty = false;
        }
    }

    private static String stringOrNull(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) {
            return null;
        }
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return null;
        }
        return el.getAsString();
    }

    private static long longOrZero(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) {
            return 0L;
        }
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return 0L;
        }
        try {
            return el.getAsLong();
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }
}
