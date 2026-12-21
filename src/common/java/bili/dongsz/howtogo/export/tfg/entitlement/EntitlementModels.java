package bili.dongsz.howtogo.export.tfg.entitlement;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Wire-compatible data models (Protocol v4 / Bundle Schema v2) and transactional diff buffer
 * for the TFG Online Entitlement System.
 */
public final class EntitlementModels {

    public static final int WIRE_SCHEMA_VERSION = 2;
    private static final int MAX_DENIAL_MESSAGE_CHARS = 240;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private EntitlementModels() {
    }

    public record BundleEntrySlot(
        int slotIndex,
        String slotId,
        String entryId,
        String name,
        String type,
        String deductOn,
        String scriptJs,
        String scriptHash,
        int scriptApiVersion,
        Map<String, Object> metadata,
        Map<String, Object> slotMetadata
    ) {
        public BundleEntrySlot(
            int slotIndex,
            String slotId,
            String entryId,
            String name,
            String type,
            Map<String, Object> metadata,
            Map<String, Object> slotMetadata
        ) {
            this(slotIndex, slotId, entryId, name, type, null, null, null, 2, metadata, slotMetadata);
        }
        public List<String> commandRoots() {
            if (!"command".equalsIgnoreCase(type) || metadata == null) {
                return List.of();
            }
            Object raw = metadata.get("rootCommands");
            if (!(raw instanceof List<?> list) || list.isEmpty()) {
                return List.of();
            }
            List<String> strings = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item != null) {
                    strings.add(String.valueOf(item));
                }
            }
            return CommandNormalizer.normalizeRootCommands(strings);
        }

        public Integer grantPermissionLevelOrDefault(int defaultLevel) {
            if (metadata == null || !metadata.containsKey("grantPermissionLevel")) {
                return defaultLevel;
            }
            Object raw = metadata.get("grantPermissionLevel");
            if (raw == null) {
                return null;
            }
            if (raw instanceof Number n) {
                return Math.max(0, Math.min(4, n.intValue()));
            }
            return defaultLevel;
        }

        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("slot_index", slotIndex);
            obj.addProperty("slot_id", slotId);
            obj.addProperty("entry_id", entryId);
            obj.addProperty("name", name);
            obj.addProperty("type", type);
            addNullableString(obj, "deduct_on", deductOn);
            addNullableString(obj, "script_js", scriptJs);
            addNullableString(obj, "script_hash", scriptHash);
            obj.addProperty("script_api_version", scriptApiVersion);
            obj.add("metadata", mapToJsonObject(metadata));
            obj.add("slot_metadata", mapToJsonObject(slotMetadata));
            return obj;
        }

        public static BundleEntrySlot fromJson(JsonObject obj, int fallbackIndex) {
            int slotIndex = optInt(obj, "slot_index", fallbackIndex);
            String slotId = optStringOrDefault(obj, "slot_id", UUID.randomUUID().toString());
            String entryId = requireNonBlankString(obj, "entry_id");
            String name = optStringOrDefault(obj, "name", entryId);
            String type = optStringOrDefault(obj, "type", "command").toLowerCase(Locale.ROOT);
            String deductOnRaw = optString(obj, "deduct_on");
            String deductOn = deductOnRaw != null
                ? ("attempt".equalsIgnoreCase(deductOnRaw) ? "attempt" : "success")
                : null;
            String scriptJs = optString(obj, "script_js");
            String scriptHash = optString(obj, "script_hash");
            int scriptApiVersion = optInt(obj, "script_api_version", 2);
            Map<String, Object> metadata = obj.has("metadata") && obj.get("metadata").isJsonObject()
                ? jsonObjectToMap(obj.getAsJsonObject("metadata"))
                : Map.of();
            Map<String, Object> slotMetadata = obj.has("slot_metadata") && obj.get("slot_metadata").isJsonObject()
                ? jsonObjectToMap(obj.getAsJsonObject("slot_metadata"))
                : Map.of();
            return new BundleEntrySlot(
                slotIndex,
                slotId,
                entryId,
                name,
                type,
                deductOn,
                scriptJs,
                scriptHash,
                scriptApiVersion,
                Collections.unmodifiableMap(metadata),
                Collections.unmodifiableMap(slotMetadata)
            );
        }
    }

    public record EntitlementRecord(
        String id,
        String bundleId,
        String bundleName,
        String targetPlayerUuid,
        String targetPlayerIgn,
        int priority,
        String deductOn,
        String grantedBy,
        String grantedAt,
        String validFrom,
        String validUntil,
        String reason,
        Integer remainingUses,
        Map<String, Object> defaultState,
        Map<String, Object> state,
        List<BundleEntrySlot> entries,
        String scriptJs,
        String scriptHash,
        int scriptApiVersion,
        String revokedAt,
        int version,
        String updatedAt
    ) {
        public boolean isActive(long nowUtcMs) {
            if (revokedAt != null && !revokedAt.isBlank()) {
                return false;
            }
            if (validFrom != null && !validFrom.isBlank()) {
                Long fromMs = parseIsoInstantMs(validFrom);
                if (fromMs != null && nowUtcMs < fromMs) {
                    return false;
                }
            }
            if (validUntil != null && !validUntil.isBlank()) {
                Long untilMs = parseIsoInstantMs(validUntil);
                if (untilMs != null && nowUtcMs >= untilMs) {
                    return false;
                }
            }
            return remainingUses == null || remainingUses > 0;
        }

        public Set<String> rootCommands() {
            Set<String> roots = new LinkedHashSet<>();
            if (entries != null) {
                for (BundleEntrySlot slot : entries) {
                    roots.addAll(slot.commandRoots());
                }
            }
            return roots;
        }

        public List<BundleEntrySlot> matchingCommandSlots(String normalizedRoot) {
            if (normalizedRoot == null || normalizedRoot.isEmpty() || entries == null) {
                return List.of();
            }
            List<BundleEntrySlot> matched = new ArrayList<>();
            for (BundleEntrySlot slot : entries) {
                if ("command".equalsIgnoreCase(slot.type()) && slot.commandRoots().contains(normalizedRoot)) {
                    matched.add(slot);
                }
            }
            return List.copyOf(matched);
        }

        public boolean matchesRoot(String normalizedRoot) {
            return !matchingCommandSlots(normalizedRoot).isEmpty();
        }

        public EntitlementRecord withUpdates(
            Integer newRemainingUses,
            Map<String, Object> newState,
            String newRevokedAt,
            int newVersion,
            String newUpdatedAt
        ) {
            return new EntitlementRecord(
                id,
                bundleId,
                bundleName,
                targetPlayerUuid,
                targetPlayerIgn,
                priority,
                deductOn,
                grantedBy,
                grantedAt,
                validFrom,
                validUntil,
                reason,
                newRemainingUses,
                defaultState,
                newState == null ? Map.of() : Collections.unmodifiableMap(deepCopyMap(newState)),
                entries,
                scriptJs,
                scriptHash,
                scriptApiVersion,
                newRevokedAt,
                newVersion,
                newUpdatedAt
            );
        }

        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("schema_version", WIRE_SCHEMA_VERSION);
            obj.addProperty("id", id);
            obj.addProperty("bundle_id", bundleId);
            obj.addProperty("bundle_name", bundleName);
            obj.addProperty("target_player_uuid", targetPlayerUuid);
            addNullableString(obj, "target_player_ign", targetPlayerIgn);
            obj.addProperty("priority", priority);
            obj.addProperty("deduct_on", deductOn);
            obj.addProperty("granted_by", grantedBy);
            obj.addProperty("granted_at", grantedAt);
            addNullableString(obj, "valid_from", validFrom);
            addNullableString(obj, "valid_until", validUntil);
            addNullableString(obj, "reason", reason);
            if (remainingUses == null) {
                obj.add("remaining_uses", JsonNull.INSTANCE);
            } else {
                obj.addProperty("remaining_uses", remainingUses);
            }
            obj.add("default_state", mapToJsonObject(defaultState));
            obj.add("state", mapToJsonObject(state));
            JsonArray entriesArr = new JsonArray();
            if (entries != null) {
                for (BundleEntrySlot slot : entries) {
                    entriesArr.add(slot.toJson());
                }
            }
            obj.add("entries", entriesArr);
            addNullableString(obj, "script_js", scriptJs);
            addNullableString(obj, "script_hash", scriptHash);
            obj.addProperty("script_api_version", scriptApiVersion);
            addNullableString(obj, "revoked_at", revokedAt);
            obj.addProperty("version", version);
            obj.addProperty("updated_at", updatedAt);
            return obj;
        }

        public static EntitlementRecord fromJson(JsonObject obj) {
            if (obj == null) {
                throw new IllegalArgumentException("Bundle instance JSON object cannot be null");
            }
            String id = requireNonBlankString(obj, "id");
            String bundleId = optStringOrDefault(obj, "bundle_id", id);
            String bundleName = optStringOrDefault(obj, "bundle_name", bundleId);
            String uuid = CommandNormalizer.normalizeUuid(requireNonBlankString(obj, "target_player_uuid"));
            String ign = optString(obj, "target_player_ign");

            int priority = optInt(obj, "priority", 100);
            String deductOnRaw = optString(obj, "deduct_on");
            String deductOn = "attempt".equalsIgnoreCase(deductOnRaw) ? "attempt" : "success";
            String grantedBy = optStringOrDefault(obj, "granted_by", "TFG Online");
            String grantedAt = optStringOrDefault(obj, "granted_at", Instant.now().toString());
            String validFrom = optString(obj, "valid_from");
            String validUntil = optString(obj, "valid_until");
            String reason = optString(obj, "reason");
            Integer remainingUses = optNullableInt(obj, "remaining_uses");
            if (remainingUses != null && remainingUses < 0) {
                remainingUses = 0;
            }

            Map<String, Object> defaultState = obj.has("default_state") && obj.get("default_state").isJsonObject()
                ? jsonObjectToMap(obj.getAsJsonObject("default_state"))
                : Map.of();

            Map<String, Object> state = obj.has("state") && obj.get("state").isJsonObject()
                ? jsonObjectToMap(obj.getAsJsonObject("state"))
                : Map.of();

            List<BundleEntrySlot> entries = new ArrayList<>();
            JsonElement entriesEl = obj.get("entries");
            if (entriesEl != null && entriesEl.isJsonArray()) {
                int idx = 0;
                for (JsonElement el : entriesEl.getAsJsonArray()) {
                    if (el != null && el.isJsonObject()) {
                        entries.add(BundleEntrySlot.fromJson(el.getAsJsonObject(), idx));
                        idx++;
                    }
                }
            }
            if (entries.isEmpty()) {
                throw new IllegalArgumentException("Bundle instance must contain at least one entry");
            }

            String scriptJs = optString(obj, "script_js");
            String scriptHash = optString(obj, "script_hash");
            int scriptApiVersion = optInt(obj, "script_api_version", 2);
            String revokedAt = optString(obj, "revoked_at");
            int version = optInt(obj, "version", 1);
            String updatedAt = optStringOrDefault(obj, "updated_at", grantedAt);

            return new EntitlementRecord(
                id,
                bundleId,
                bundleName,
                uuid,
                ign,
                priority,
                deductOn,
                grantedBy,
                grantedAt,
                validFrom,
                validUntil,
                reason,
                remainingUses,
                Collections.unmodifiableMap(defaultState),
                Collections.unmodifiableMap(state),
                List.copyOf(entries),
                scriptJs,
                scriptHash,
                scriptApiVersion,
                revokedAt,
                version,
                updatedAt
            );
        }
    }

    public record EntitlementDelta(
        String eventId,
        String instanceId,
        int usageDelta,
        Map<String, Object> statePatch,
        List<JsonObject> displaySnapshot,
        String timestampUtc
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("event_id", eventId);
            obj.addProperty("instance_id", instanceId);
            obj.addProperty("usage_delta", usageDelta);
            if (statePatch == null) {
                obj.add("state_patch", JsonNull.INSTANCE);
            } else {
                obj.add("state_patch", mapToJsonObject(statePatch));
            }
            if (displaySnapshot == null) {
                obj.add("display_snapshot", JsonNull.INSTANCE);
            } else {
                JsonArray arr = new JsonArray();
                for (JsonObject el : displaySnapshot) {
                    arr.add(el);
                }
                obj.add("display_snapshot", arr);
            }
            obj.addProperty("timestamp_utc", timestampUtc);
            return obj;
        }

        public static EntitlementDelta fromJson(JsonObject obj) {
            String eventId = requireNonBlankString(obj, "event_id");
            String instanceId = optString(obj, "instance_id");
            if (instanceId == null || instanceId.isBlank()) {
                instanceId = requireNonBlankString(obj, "entitlement_id");
            }
            int usageDelta = optInt(obj, "usage_delta", 0);
            Map<String, Object> patch = obj.has("state_patch") && obj.get("state_patch").isJsonObject()
                ? jsonObjectToMap(obj.getAsJsonObject("state_patch"))
                : null;
            List<JsonObject> display = null;
            if (obj.has("display_snapshot") && obj.get("display_snapshot").isJsonArray()) {
                display = new ArrayList<>();
                for (JsonElement el : obj.getAsJsonArray("display_snapshot")) {
                    if (el != null && el.isJsonObject()) {
                        display.add(el.getAsJsonObject());
                    }
                }
            }
            String ts = optStringOrDefault(obj, "timestamp_utc", Instant.now().toString());
            return new EntitlementDelta(eventId, instanceId, usageDelta, patch, display, ts);
        }
    }

    public record PlayerSnapshot(
        String uuid,
        String name,
        String dimension,
        double x,
        double y,
        double z,
        String gameMode,
        List<String> tags,
        boolean isOp
    ) {
    }

    public record WorldSnapshot(
        long dayTime,
        long gameTime,
        boolean isDay,
        boolean isNight,
        boolean isRaining,
        boolean isThundering
    ) {
    }

    public record ExecutionContext(
        String command,
        String root,
        List<String> args,
        long nowUtcMs,
        PlayerSnapshot player,
        WorldSnapshot world,
        List<EntitlementRecord> playerInstances
    ) {
    }

    public record DenialFeedback(
        String message,
        String code,
        String tone
    ) {
        public static DenialFeedback of(String message, String code, String tone) {
            if (message == null || message.isBlank()) {
                return null;
            }
            String cleaned = message.replaceAll("[\\r\\n]+", " ").trim();
            if (cleaned.length() > MAX_DENIAL_MESSAGE_CHARS) {
                cleaned = cleaned.substring(0, MAX_DENIAL_MESSAGE_CHARS - 3) + "...";
            }
            String normalizedTone = switch (tone == null ? "error" : tone.trim().toLowerCase(Locale.ROOT)) {
                case "warning", "info" -> tone.trim().toLowerCase(Locale.ROOT);
                default -> "error";
            };
            String normalizedCode = (code == null || code.isBlank()) ? null : code.trim();
            return new DenialFeedback(cleaned, normalizedCode, normalizedTone);
        }
    }

    public record ScriptEvaluationResult(
        boolean ok,
        DenialFeedback denial,
        boolean hasGrantPermissionLevelOverride,
        Integer grantPermissionLevel,
        String deductOnOverride
    ) {
        public static ScriptEvaluationResult allowed() {
            return new ScriptEvaluationResult(true, null, false, null, null);
        }

        public static ScriptEvaluationResult denied(String message) {
            return new ScriptEvaluationResult(false, DenialFeedback.of(message, null, "error"), false, null, null);
        }

        public static ScriptEvaluationResult denied(DenialFeedback denial) {
            return new ScriptEvaluationResult(false, denial, false, null, null);
        }
    }

    /**
     * Per-invocation transactional buffer supporting whole-state mutation, RFC 7396 merge-patch
     * diffing, and atomic rollback.
     */
    public static final class TransactionalDiffBuffer {
        private final Integer initialRemainingUses;
        private Integer stagedRemainingUses;
        private boolean usesModified;
        private final Map<String, Object> initialState;
        private Map<String, Object> workingState;
        private List<JsonObject> displaySnapshot;

        public TransactionalDiffBuffer(EntitlementRecord record) {
            this.initialRemainingUses = record.remainingUses();
            this.stagedRemainingUses = record.remainingUses();
            this.initialState = deepCopyMap(record.state());
            this.workingState = deepCopyMap(record.state());
        }

        public TransactionalDiffBuffer fork() {
            TransactionalDiffBuffer copy = new TransactionalDiffBuffer(
                this.initialRemainingUses,
                this.stagedRemainingUses,
                this.usesModified,
                this.initialState,
                this.workingState
            );
            return copy;
        }

        public void adoptFrom(TransactionalDiffBuffer child) {
            this.stagedRemainingUses = child.stagedRemainingUses;
            this.usesModified = !equalsNullable(this.initialRemainingUses, this.stagedRemainingUses);
            this.workingState = deepCopyMap(child.workingState);
        }

        private TransactionalDiffBuffer(
            Integer initialRemainingUses,
            Integer stagedRemainingUses,
            boolean usesModified,
            Map<String, Object> initialState,
            Map<String, Object> workingState
        ) {
            this.initialRemainingUses = initialRemainingUses;
            this.stagedRemainingUses = stagedRemainingUses;
            this.usesModified = usesModified;
            this.initialState = deepCopyMap(initialState);
            this.workingState = deepCopyMap(workingState);
        }

        public Integer getRemainingUses() {
            return stagedRemainingUses;
        }

        public void setRemainingUses(Integer value) {
            this.stagedRemainingUses = value == null ? null : Math.max(0, value);
            this.usesModified = !equalsNullable(this.initialRemainingUses, this.stagedRemainingUses);
        }

        public boolean consumeUse(int amount) {
            if (amount <= 0) {
                return false;
            }
            if (stagedRemainingUses == null) {
                return true;
            }
            if (stagedRemainingUses < amount) {
                return false;
            }
            stagedRemainingUses = stagedRemainingUses - amount;
            usesModified = !equalsNullable(initialRemainingUses, stagedRemainingUses);
            return true;
        }

        public Map<String, Object> getWorkingState() {
            return workingState;
        }

        public void replaceState(Map<String, Object> nextState) {
            this.workingState = nextState == null ? new LinkedHashMap<>() : deepCopyMap(nextState);
        }

        public void setDisplaySnapshot(List<JsonObject> displaySnapshot) {
            this.displaySnapshot = displaySnapshot == null ? null : List.copyOf(displaySnapshot);
        }

        public Map<String, Object> computeStatePatch() {
            Map<String, Object> patch = new LinkedHashMap<>();
            for (String oldKey : initialState.keySet()) {
                if (!workingState.containsKey(oldKey)) {
                    patch.put(oldKey, null);
                }
            }
            for (Map.Entry<String, Object> e : workingState.entrySet()) {
                String key = e.getKey();
                Object newVal = e.getValue();
                if (!initialState.containsKey(key) || !Objects.equals(initialState.get(key), newVal)) {
                    patch.put(key, deepCopyValue(newVal));
                }
            }
            return patch;
        }

        public boolean isUsesModified() {
            return usesModified;
        }

        public boolean hasMutations() {
            return usesModified || !computeStatePatch().isEmpty();
        }

        public int computeUsageDelta() {
            if (initialRemainingUses == null || stagedRemainingUses == null) {
                return 0;
            }
            return stagedRemainingUses - initialRemainingUses;
        }

        public EntitlementRecord previewRecord(EntitlementRecord base, long nowUtcMs) {
            return base.withUpdates(
                stagedRemainingUses,
                workingState,
                base.revokedAt(),
                base.version(),
                Instant.ofEpochMilli(nowUtcMs).toString()
            );
        }

        public EntitlementDelta buildDelta(String instanceId, long nowUtcMs) {
            Map<String, Object> patch = computeStatePatch();
            return new EntitlementDelta(
                UUID.randomUUID().toString(),
                instanceId,
                computeUsageDelta(),
                patch.isEmpty() ? null : patch,
                displaySnapshot,
                Instant.ofEpochMilli(nowUtcMs).toString()
            );
        }

        private static boolean equalsNullable(Integer a, Integer b) {
            return a == null ? b == null : a.equals(b);
        }
    }

    public static List<JsonObject> sanitizeDisplayList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<JsonObject> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Object rawType = map.get("type");
            if (rawType == null) continue;
            String type = String.valueOf(rawType).trim();
            Object rawLabel = map.get("label");
            if (rawLabel == null || String.valueOf(rawLabel).isBlank()) continue;
            String label = String.valueOf(rawLabel).trim();

            if ("percentage".equals(type)) {
                Object rawVal = map.get("value");
                if (!(rawVal instanceof Number n) || !Double.isFinite(n.doubleValue())) continue;
                double clamped = Math.max(0.0, Math.min(100.0, n.doubleValue()));
                JsonObject obj = new JsonObject();
                obj.addProperty("type", "percentage");
                if (map.get("id") != null) obj.addProperty("id", String.valueOf(map.get("id")));
                obj.addProperty("label", label);
                obj.addProperty("value", clamped);
                if (map.get("detail") != null) obj.addProperty("detail", String.valueOf(map.get("detail")));
                out.add(obj);
            } else if ("sliding_window".equals(type)) {
                String status = map.get("status") != null ? String.valueOf(map.get("status")).trim() : "available";
                if (!"available".equals(status) && !"full".equals(status) && !"depleted".equals(status)) {
                    status = "available";
                }
                JsonObject obj = new JsonObject();
                obj.addProperty("type", "sliding_window");
                if (map.get("id") != null) obj.addProperty("id", String.valueOf(map.get("id")));
                obj.addProperty("label", label);
                obj.addProperty("status", status);
                Object renewal = map.get("nextRenewalAt");
                if (renewal == null) {
                    obj.add("nextRenewalAt", JsonNull.INSTANCE);
                } else if (renewal instanceof Number n && Double.isFinite(n.doubleValue())) {
                    obj.addProperty("nextRenewalAt", n.longValue());
                } else {
                    obj.addProperty("nextRenewalAt", String.valueOf(renewal));
                }
                if (map.get("used") instanceof Number u) obj.addProperty("used", u);
                if (map.get("limit") instanceof Number lim) obj.addProperty("limit", lim);
                if (map.get("detail") != null) obj.addProperty("detail", String.valueOf(map.get("detail")));
                out.add(obj);
            }
        }
        return out;
    }

    public static Map<String, Object> applyStatePatch(
        Map<String, Object> current,
        Map<String, Object> patch
    ) {
        Map<String, Object> next = deepCopyMap(current);
        if (patch == null) {
            return next;
        }
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            if (entry.getValue() == null) {
                next.remove(entry.getKey());
            } else {
                next.put(entry.getKey(), deepCopyValue(entry.getValue()));
            }
        }
        return next;
    }

    public static Integer applyUsageDelta(Integer currentRemainingUses, int usageDelta) {
        if (currentRemainingUses == null) {
            return null;
        }
        return Math.max(0, currentRemainingUses + usageDelta);
    }

    public static Long parseIsoInstantMs(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(iso.trim()).toEpochMilli();
        } catch (DateTimeParseException err) {
            return null;
        }
    }

    public static Map<String, Object> jsonObjectToMap(JsonObject obj) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (obj == null) {
            return out;
        }
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            out.put(entry.getKey(), jsonElementToJava(entry.getValue()));
        }
        return out;
    }

    public static Object jsonElementToJava(JsonElement el) {
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (el.isJsonPrimitive()) {
            JsonPrimitive p = el.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isString()) return p.getAsString();
            if (p.isNumber()) {
                double d = p.getAsDouble();
                if (Double.isFinite(d) && d == Math.rint(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                    long l = p.getAsLong();
                    if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                        return (int) l;
                    }
                    return l;
                }
                return d;
            }
        }
        if (el.isJsonArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonElement item : el.getAsJsonArray()) {
                list.add(jsonElementToJava(item));
            }
            return list;
        }
        if (el.isJsonObject()) {
            return jsonObjectToMap(el.getAsJsonObject());
        }
        return null;
    }

    public static JsonObject mapToJsonObject(Map<String, Object> map) {
        JsonObject obj = new JsonObject();
        if (map == null) {
            return obj;
        }
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            obj.add(entry.getKey(), javaToJsonElement(entry.getValue()));
        }
        return obj;
    }

    public static JsonElement javaToJsonElement(Object val) {
        if (val == null) {
            return JsonNull.INSTANCE;
        }
        if (val instanceof JsonElement je) {
            return je;
        }
        if (val instanceof Boolean b) {
            return new JsonPrimitive(b);
        }
        if (val instanceof Number n) {
            return new JsonPrimitive(n);
        }
        if (val instanceof String s) {
            return new JsonPrimitive(s);
        }
        if (val instanceof Map<?, ?> map) {
            JsonObject obj = new JsonObject();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getKey() != null) {
                    obj.add(String.valueOf(e.getKey()), javaToJsonElement(e.getValue()));
                }
            }
            return obj;
        }
        if (val instanceof List<?> list) {
            JsonArray arr = new JsonArray();
            for (Object item : list) {
                arr.add(javaToJsonElement(item));
            }
            return arr;
        }
        return GSON.toJsonTree(val);
    }

    public static Map<String, Object> deepCopyMap(Map<String, Object> src) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (src == null) {
            return copy;
        }
        for (Map.Entry<String, Object> e : src.entrySet()) {
            copy.put(e.getKey(), deepCopyValue(e.getValue()));
        }
        return copy;
    }

    public static Object deepCopyValue(Object val) {
        if (val == null || val instanceof Boolean || val instanceof Number || val instanceof String) {
            return val;
        }
        if (val instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getKey() != null) {
                    out.put(String.valueOf(e.getKey()), deepCopyValue(e.getValue()));
                }
            }
            return out;
        }
        if (val instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(deepCopyValue(item));
            }
            return out;
        }
        return String.valueOf(val);
    }

    private static void addNullableString(JsonObject obj, String key, String value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }

    private static String requireNonBlankString(JsonObject obj, String key) {
        String s = optString(obj, key);
        if (s == null || s.isBlank()) {
            throw new IllegalArgumentException("Missing required field: " + key);
        }
        return s.trim();
    }

    private static String optString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) return null;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
        return el.getAsString();
    }

    private static String optStringOrDefault(JsonObject obj, String key, String def) {
        String s = optString(obj, key);
        return (s == null || s.isBlank()) ? def : s;
    }

    private static int optInt(JsonObject obj, String key, int def) {
        Integer v = optNullableInt(obj, key);
        return v != null ? v : def;
    }

    private static Integer optNullableInt(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) return null;
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
        return el.getAsInt();
    }
}
