package bili.dongsz.howtogo.export.tfg.entitlement;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe, disk-persisted bundle instance store and delta outbox (Schema v2 / Protocol v4).
 * All disk writes are atomically staged and executed on a dedicated background I/O thread.
 */
public final class EntitlementStore {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private static final Comparator<EntitlementModels.EntitlementRecord> CANDIDATE_ORDER =
        Comparator.comparingInt(EntitlementModels.EntitlementRecord::priority).reversed()
            .thenComparing(EntitlementModels.EntitlementRecord::id);

    private final Path dataDir;
    private final Path entitlementsFile;
    private final Path outboxFile;
    private final Object lock = new Object();

    private final Map<String, EntitlementModels.EntitlementRecord> instances = new LinkedHashMap<>();
    private final Set<String> appliedGrantIds = new LinkedHashSet<>();
    private final List<EntitlementModels.EntitlementDelta> outbox = new ArrayList<>();

    private final ExecutorService ioExecutor;
    private final AtomicBoolean storeFlushScheduled = new AtomicBoolean(false);
    private final AtomicBoolean outboxFlushScheduled = new AtomicBoolean(false);

    public EntitlementStore(Path dataDir) {
        this.dataDir = dataDir;
        this.entitlementsFile = dataDir.resolve("entitlements.json");
        this.outboxFile = dataDir.resolve("entitlement_outbox.json");
        this.ioExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "howtogo-entitlement-io");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        synchronized (lock) {
            loadStoreFromDisk();
            loadOutboxFromDisk();
        }
    }

    public void stop() {
        flushNowSync();
        ioExecutor.shutdown();
        try {
            ioExecutor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    public record GrantResult(boolean found, boolean duplicate, Integer remainingUses) {
    }

    public EntitlementModels.EntitlementRecord upsert(EntitlementModels.EntitlementRecord record) {
        synchronized (lock) {
            EntitlementModels.EntitlementRecord existing = instances.get(record.id());
            if (existing != null && existing.version() > record.version()) {
                return existing;
            }
            instances.put(record.id(), record);
            scheduleStoreFlush();
            return record;
        }
    }

    public boolean revoke(String id, String revokedAt, Integer version) {
        synchronized (lock) {
            EntitlementModels.EntitlementRecord existing = instances.get(id);
            if (existing == null) {
                return false;
            }
            String effectiveRevokedAt = (revokedAt == null || revokedAt.isBlank())
                ? Instant.now().toString()
                : revokedAt.trim();
            int nextVersion = version != null ? Math.max(existing.version(), version) : existing.version() + 1;
            EntitlementModels.EntitlementRecord updated = existing.withUpdates(
                existing.remainingUses(),
                existing.state(),
                effectiveRevokedAt,
                nextVersion,
                Instant.now().toString()
            );
            instances.put(id, updated);
            scheduleStoreFlush();
            return true;
        }
    }

    public GrantResult applyGrant(String grantId, String instanceId, int delta, String timestampUtc) {
        synchronized (lock) {
            EntitlementModels.EntitlementRecord existing = instances.get(instanceId);
            if (existing == null) {
                return new GrantResult(false, false, null);
            }
            if (appliedGrantIds.contains(grantId)) {
                return new GrantResult(true, true, existing.remainingUses());
            }
            appliedGrantIds.add(grantId);
            int base = existing.remainingUses() != null ? existing.remainingUses() : 0;
            int nextUses = Math.max(0, base + delta);
            String ts = (timestampUtc == null || timestampUtc.isBlank())
                ? Instant.now().toString()
                : timestampUtc.trim();
            EntitlementModels.EntitlementRecord updated = existing.withUpdates(
                nextUses,
                existing.state(),
                existing.revokedAt(),
                existing.version(),
                ts
            );
            instances.put(instanceId, updated);
            scheduleStoreFlush();
            return new GrantResult(true, false, nextUses);
        }
    }

    public int reconcile(List<EntitlementModels.EntitlementRecord> incoming) {
        synchronized (lock) {
            Map<String, List<EntitlementModels.EntitlementDelta>> pendingByInst = new HashMap<>();
            for (EntitlementModels.EntitlementDelta d : outbox) {
                pendingByInst.computeIfAbsent(d.instanceId(), k -> new ArrayList<>()).add(d);
            }

            instances.clear();
            int count = 0;
            if (incoming != null) {
                for (EntitlementModels.EntitlementRecord rec : incoming) {
                    EntitlementModels.EntitlementRecord adjusted = rec;
                    List<EntitlementModels.EntitlementDelta> localDeltas = pendingByInst.get(rec.id());
                    if (localDeltas != null && !localDeltas.isEmpty()) {
                        Integer uses = adjusted.remainingUses();
                        Map<String, Object> state = adjusted.state();
                        for (EntitlementModels.EntitlementDelta d : localDeltas) {
                            uses = EntitlementModels.applyUsageDelta(uses, d.usageDelta());
                            state = EntitlementModels.applyStatePatch(state, d.statePatch());
                        }
                        adjusted = adjusted.withUpdates(
                            uses,
                            state,
                            adjusted.revokedAt(),
                            adjusted.version(),
                            adjusted.updatedAt()
                        );
                    }
                    instances.put(adjusted.id(), adjusted);
                    count++;
                }
            }
            scheduleStoreFlush();
            return count;
        }
    }

    public List<EntitlementModels.EntitlementRecord> findActiveForPlayerAndRoot(
        String playerUuid,
        String normalizedRoot,
        long nowUtcMs
    ) {
        String canonicalUuid;
        try {
            canonicalUuid = CommandNormalizer.normalizeUuid(playerUuid);
        } catch (IllegalArgumentException err) {
            return List.of();
        }
        synchronized (lock) {
            List<EntitlementModels.EntitlementRecord> matches = new ArrayList<>();
            for (EntitlementModels.EntitlementRecord r : instances.values()) {
                if (r.targetPlayerUuid().equals(canonicalUuid)
                    && r.matchesRoot(normalizedRoot)
                    && r.isActive(nowUtcMs)) {
                    matches.add(r);
                }
            }
            matches.sort(CANDIDATE_ORDER);
            return matches;
        }
    }

    public Set<String> getActiveRootsForPlayer(String playerUuid, long nowUtcMs) {
        String canonicalUuid;
        try {
            canonicalUuid = CommandNormalizer.normalizeUuid(playerUuid);
        } catch (IllegalArgumentException err) {
            return Set.of();
        }
        synchronized (lock) {
            Set<String> roots = new LinkedHashSet<>();
            for (EntitlementModels.EntitlementRecord r : instances.values()) {
                if (r.targetPlayerUuid().equals(canonicalUuid) && r.isActive(nowUtcMs)) {
                    roots.addAll(r.rootCommands());
                }
            }
            return roots;
        }
    }

    public List<EntitlementModels.EntitlementRecord> getPlayerEntitlements(String playerUuid) {
        String canonicalUuid;
        try {
            canonicalUuid = CommandNormalizer.normalizeUuid(playerUuid);
        } catch (IllegalArgumentException err) {
            return List.of();
        }
        synchronized (lock) {
            List<EntitlementModels.EntitlementRecord> out = new ArrayList<>();
            for (EntitlementModels.EntitlementRecord r : instances.values()) {
                if (r.targetPlayerUuid().equals(canonicalUuid)) {
                    out.add(r);
                }
            }
            out.sort(CANDIDATE_ORDER);
            return out;
        }
    }

    public List<EntitlementModels.EntitlementRecord> getActiveInstancesForPlayer(
        String playerUuid,
        long nowUtcMs
    ) {
        String canonicalUuid;
        try {
            canonicalUuid = CommandNormalizer.normalizeUuid(playerUuid);
        } catch (IllegalArgumentException err) {
            return List.of();
        }
        synchronized (lock) {
            List<EntitlementModels.EntitlementRecord> out = new ArrayList<>();
            for (EntitlementModels.EntitlementRecord r : instances.values()) {
                if (r.targetPlayerUuid().equals(canonicalUuid) && r.isActive(nowUtcMs)) {
                    out.add(r);
                }
            }
            out.sort(CANDIDATE_ORDER);
            return out;
        }
    }

    public EntitlementModels.EntitlementRecord getById(String id) {
        synchronized (lock) {
            return instances.get(id);
        }
    }

    public int size() {
        synchronized (lock) {
            return instances.size();
        }
    }

    public int outboxSize() {
        synchronized (lock) {
            return outbox.size();
        }
    }

    /**
     * Atomically applies staged mutations to the live bundle instance and appends the delta to the outbox.
     * Returns whether the instance became depleted ({@code remainingUses == 0}).
     */
    public boolean commitExecutionDelta(
        String instanceId,
        EntitlementModels.TransactionalDiffBuffer diffBuffer,
        long nowUtcMs
    ) {
        synchronized (lock) {
            EntitlementModels.EntitlementRecord existing = instances.get(instanceId);
            if (existing == null || !diffBuffer.hasMutations()) {
                return false;
            }
            EntitlementModels.EntitlementDelta delta = diffBuffer.buildDelta(instanceId, nowUtcMs);
            Integer nextUses = EntitlementModels.applyUsageDelta(existing.remainingUses(), delta.usageDelta());
            Map<String, Object> nextState = EntitlementModels.applyStatePatch(
                existing.state(),
                delta.statePatch()
            );
            EntitlementModels.EntitlementRecord updated = existing.withUpdates(
                nextUses,
                nextState,
                existing.revokedAt(),
                existing.version(),
                delta.timestampUtc()
            );
            instances.put(instanceId, updated);
            outbox.add(delta);
            scheduleStoreFlush();
            scheduleOutboxFlush();
            return nextUses != null && nextUses <= 0;
        }
    }

    public List<EntitlementModels.EntitlementDelta> peekOutbox(int maxItems) {
        synchronized (lock) {
            if (outbox.isEmpty()) {
                return List.of();
            }
            int count = Math.min(Math.max(1, maxItems), outbox.size());
            return List.copyOf(outbox.subList(0, count));
        }
    }

    public int ackOutbox(Collection<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) {
            return 0;
        }
        Set<String> ackSet = new HashSet<>(eventIds);
        synchronized (lock) {
            int before = outbox.size();
            outbox.removeIf(d -> ackSet.contains(d.eventId()));
            int removed = before - outbox.size();
            if (removed > 0) {
                scheduleOutboxFlush();
            }
            return removed;
        }
    }

    public void flushNowSync() {
        String storeJson;
        String outboxJson;
        synchronized (lock) {
            storeFlushScheduled.set(false);
            outboxFlushScheduled.set(false);
            storeJson = serializeStoreLocked();
            outboxJson = serializeOutboxLocked();
        }
        writeAtomic(entitlementsFile, storeJson);
        writeAtomic(outboxFile, outboxJson);
    }

    private void scheduleStoreFlush() {
        if (storeFlushScheduled.compareAndSet(false, true) && !ioExecutor.isShutdown()) {
            ioExecutor.execute(() -> {
                storeFlushScheduled.set(false);
                String json;
                synchronized (lock) {
                    json = serializeStoreLocked();
                }
                writeAtomic(entitlementsFile, json);
            });
        }
    }

    private void scheduleOutboxFlush() {
        if (outboxFlushScheduled.compareAndSet(false, true) && !ioExecutor.isShutdown()) {
            ioExecutor.execute(() -> {
                outboxFlushScheduled.set(false);
                String json;
                synchronized (lock) {
                    json = serializeOutboxLocked();
                }
                writeAtomic(outboxFile, json);
            });
        }
    }

    private String serializeStoreLocked() {
        JsonObject root = new JsonObject();
        root.addProperty("schema_version", EntitlementModels.WIRE_SCHEMA_VERSION);
        JsonArray entArr = new JsonArray();
        for (EntitlementModels.EntitlementRecord r : instances.values()) {
            entArr.add(r.toJson());
        }
        root.add("instances", entArr);
        JsonArray grantArr = new JsonArray();
        for (String gid : appliedGrantIds) {
            grantArr.add(gid);
        }
        root.add("applied_grant_ids", grantArr);
        return GSON.toJson(root);
    }

    private String serializeOutboxLocked() {
        JsonObject root = new JsonObject();
        JsonArray arr = new JsonArray();
        for (EntitlementModels.EntitlementDelta d : outbox) {
            arr.add(d.toJson());
        }
        root.add("deltas", arr);
        return GSON.toJson(root);
    }

    private void loadStoreFromDisk() {
        if (!Files.isRegularFile(entitlementsFile)) {
            return;
        }
        try {
            String raw = Files.readString(entitlementsFile, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            int schemaVer = root.has("schema_version") && root.get("schema_version").isJsonPrimitive()
                ? root.get("schema_version").getAsInt()
                : 1;
            if (schemaVer < EntitlementModels.WIRE_SCHEMA_VERSION) {
                Path backup = dataDir.resolve("entitlements.v3.bak.json");
                Files.copy(entitlementsFile, backup, StandardCopyOption.REPLACE_EXISTING);
                return;
            }
            JsonElement entEl = root.get("instances");
            if (entEl != null && entEl.isJsonArray()) {
                for (JsonElement item : entEl.getAsJsonArray()) {
                    if (item != null && item.isJsonObject()) {
                        EntitlementModels.EntitlementRecord rec =
                            EntitlementModels.EntitlementRecord.fromJson(item.getAsJsonObject());
                        instances.put(rec.id(), rec);
                    }
                }
            }
            JsonElement grantsEl = root.get("applied_grant_ids");
            if (grantsEl != null && grantsEl.isJsonArray()) {
                for (JsonElement item : grantsEl.getAsJsonArray()) {
                    if (item != null && item.isJsonPrimitive()) {
                        appliedGrantIds.add(item.getAsString());
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void loadOutboxFromDisk() {
        if (!Files.isRegularFile(outboxFile)) {
            return;
        }
        try {
            String raw = Files.readString(outboxFile, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            JsonElement deltasEl = root.get("deltas");
            if (deltasEl != null && deltasEl.isJsonArray()) {
                for (JsonElement item : deltasEl.getAsJsonArray()) {
                    if (item != null && item.isJsonObject()) {
                        outbox.add(EntitlementModels.EntitlementDelta.fromJson(item.getAsJsonObject()));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void writeAtomic(Path target, String content) {
        if (target == null) {
            return;
        }
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException err) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
        }
    }
}
