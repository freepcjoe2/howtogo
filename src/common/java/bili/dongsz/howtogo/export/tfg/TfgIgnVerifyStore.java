package bili.dongsz.howtogo.export.tfg;

import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Pure-Java bounded, TTL-expiring in-memory claim store for single-port pull {@code /ign-verify}.
 *
 * <p>Players submit their 3-word verification phrase in-game ({@code /ign-verify <w1> <w2> <w3>}),
 * which stores an identity-bound claim keyed by normalized code. TFG Online later consumes the
 * claim over the inbound helper HTTP port via {@code POST /api/v1/ign-verify/claim}.
 */
public final class TfgIgnVerifyStore {

    public static final int DEFAULT_MAX_ENTRIES = 256;
    public static final long DEFAULT_TTL_MS = 15L * 60L * 1000L;

    public record Claim(
        String code,
        String minecraftUsername,
        String minecraftUuid,
        String submittedAt,
        long createdAtMs
    ) {
    }

    private final int maxEntries;
    private final long ttlMs;
    private final LongSupplier clockMs;
    private final LinkedHashMap<String, Claim> claims = new LinkedHashMap<>(32, 0.75f, false);

    public TfgIgnVerifyStore() {
        this(DEFAULT_MAX_ENTRIES, DEFAULT_TTL_MS, System::currentTimeMillis);
    }

    public TfgIgnVerifyStore(int maxEntries, long ttlMs, LongSupplier clockMs) {
        this.maxEntries = Math.max(1, maxEntries);
        this.ttlMs = Math.max(1_000L, ttlMs);
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    /**
     * Records a pending verification claim for the given normalized 3-word code and canonical
     * player identity from {@code ServerPlayer.getGameProfile()}.
     *
     * @return the stored {@link Claim}, or {@code null} if inputs are invalid.
     */
    public synchronized Claim submit(String rawCode, String minecraftUsername, String minecraftUuid) {
        String normalizedCode = TfgChatFormat.normalizeVerificationCode(rawCode);
        if (!TfgChatFormat.isValidThreeWordCode(normalizedCode)) {
            return null;
        }
        if (minecraftUsername == null || minecraftUsername.isBlank()
            || minecraftUuid == null || minecraftUuid.isBlank()) {
            return null;
        }
        long now = clockMs.getAsLong();
        pruneExpired(now);

        Claim claim = new Claim(
            normalizedCode,
            minecraftUsername.trim(),
            minecraftUuid.trim(),
            Instant.ofEpochMilli(now).toString(),
            now
        );
        // Remove first so re-insertion refreshes insertion order for LRU/oldest eviction and TTL pruning.
        claims.remove(normalizedCode);
        claims.put(normalizedCode, claim);
        while (claims.size() > maxEntries) {
            Iterator<Map.Entry<String, Claim>> it = claims.entrySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            } else {
                break;
            }
        }
        return claim;
    }

    /**
     * Atomically consumes and returns the active claim matching {@code rawCode}, or {@code null}
     * if no non-expired claim exists for that code.
     */
    public synchronized Claim consume(String rawCode) {
        long now = clockMs.getAsLong();
        pruneExpired(now);
        String normalizedCode = TfgChatFormat.normalizeVerificationCode(rawCode);
        if (normalizedCode.isEmpty()) {
            return null;
        }
        return claims.remove(normalizedCode);
    }

    public synchronized int size() {
        pruneExpired(clockMs.getAsLong());
        return claims.size();
    }

    public synchronized void clear() {
        claims.clear();
    }

    private void pruneExpired(long nowMs) {
        long cutoff = nowMs - ttlMs;
        Iterator<Map.Entry<String, Claim>> it = claims.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Claim> entry = it.next();
            if (entry.getValue().createdAtMs() < cutoff) {
                it.remove();
            } else {
                // Insertion-ordered by createdAtMs; remaining entries are newer.
                break;
            }
        }
    }
}
