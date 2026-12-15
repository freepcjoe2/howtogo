package bili.dongsz.howtogo.export.tfg;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Data models and bounded TTL deduplicator for TFG Online two-way live chat bridging.
 */
public final class TfgChatModels {

    private TfgChatModels() {
    }

    /**
     * A web-originated chat message received via direct push ({@code POST /api/v1/chat/send})
     * or fallback outbox poll ({@code GET /api/v1/server/chat/outbox}).
     */
    public record WebChatMessage(
        String id,
        long seq,
        String senderIgn,
        String senderDisplayName,
        String senderEmail,
        String hoverText,
        String content,
        String createdAt
    ) {
    }

    /**
     * A Minecraft-originated chat or system event sent to {@code POST /api/v1/server/chat/ingest}.
     */
    public record ChatIngestItem(
        String externalId,
        String kind,
        String senderIgn,
        String senderUuid,
        String content,
        String sentAt
    ) {
    }

    /**
     * Bounded, thread-safe in-memory cache of recently broadcast web message IDs to prevent
     * duplicates between direct push and fallback outbox polling.
     */
    public static final class WebChatDeduplicator {
        private final int maxEntries;
        private final long ttlMs;
        private final LinkedHashMap<String, Long> seen = new LinkedHashMap<>(64, 0.75f, false);

        public WebChatDeduplicator() {
            this(500, 10L * 60L * 1000L);
        }

        public WebChatDeduplicator(int maxEntries, long ttlMs) {
            this.maxEntries = Math.max(1, maxEntries);
            this.ttlMs = Math.max(1_000L, ttlMs);
        }

        /**
         * Atomically checks whether {@code id} has already been delivered within the TTL window.
         *
         * @return {@code true} if this ID is new and has now been marked delivered;
         *         {@code false} if it is null/blank or was already seen recently.
         */
        public synchronized boolean tryMarkDelivered(String id, long nowMs) {
            if (id == null || id.isBlank()) {
                return false;
            }
            pruneExpired(nowMs);
            if (seen.containsKey(id)) {
                return false;
            }
            seen.put(id, nowMs);
            while (seen.size() > maxEntries) {
                Iterator<Map.Entry<String, Long>> it = seen.entrySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                } else {
                    break;
                }
            }
            return true;
        }

        public synchronized int size() {
            return seen.size();
        }

        public synchronized void clear() {
            seen.clear();
        }

        private void pruneExpired(long nowMs) {
            long cutoff = nowMs - ttlMs;
            Iterator<Map.Entry<String, Long>> it = seen.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Long> entry = it.next();
                if (entry.getValue() < cutoff) {
                    it.remove();
                } else {
                    // Insertion-ordered by timestamp; remaining entries are newer.
                    break;
                }
            }
        }
    }
}
