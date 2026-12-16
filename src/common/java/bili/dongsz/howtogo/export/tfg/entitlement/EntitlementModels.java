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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Wire-compatible data models and transactional diff buffer for the Entitlement System.
 */
public final class EntitlementModels {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private EntitlementModels() {
    }

    public record EntitlementRecord(
        String id,
        String targetPlayerUuid,
        String targetPlayerIgn,
        List<String> rootCommands,
        int priority,
        Integer grantPermissionLevel,
        String deductOn,
        String grantedBy,
        String grantedAt,
        String validFrom,
        String validUntil,
        String reason,
        Integer remainingUses,
        List<EntitlementCondition> conditions,
        String scriptJs,
        String scriptHash,
        int scriptApiVersion,
        Map<String, Object> customData,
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

        public boolean matchesRoot(String normalizedRoot) {
            return normalizedRoot != null && !normalizedRoot.isEmpty() && rootCommands.contains(normalizedRoot);
        }

        public EntitlementRecord withUpdates(
            Integer newRemainingUses,
            Map<String, Object> newCustomData,
            String newRevokedAt,
            int newVersion,
            String newUpdatedAt
        ) {
            return new EntitlementRecord(
                id,
                targetPlayerUuid,
                targetPlayerIgn,
                rootCommands,
                priority,
                grantPermissionLevel,
                deductOn,
                grantedBy,
                grantedAt,
                validFrom,
                validUntil,
                reason,
                newRemainingUses,
                conditions,
                scriptJs,
                scriptHash,
                scriptApiVersion,
                newCustomData == null ? Map.of() : deepCopyMap(newCustomData),
                newRevokedAt,
                newVersion,
                newUpdatedAt
            );
        }

        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("id", id);
            obj.addProperty("target_player_uuid", targetPlayerUuid);
            addNullableString(obj, "target_player_ign", targetPlayerIgn);
            JsonArray rootsArr = new JsonArray();
            for (String r : rootCommands) {
                rootsArr.add(r);
            }
            obj.add("root_commands", rootsArr);
            obj.addProperty("priority", priority);
            if (grantPermissionLevel == null) {
                obj.add("grant_permission_level", JsonNull.INSTANCE);
            } else {
                obj.addProperty("grant_permission_level", grantPermissionLevel);
            }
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
            JsonArray condArr = new JsonArray();
            for (EntitlementCondition c : conditions) {
                condArr.add(c.toJson());
            }
            obj.add("conditions", condArr);
            addNullableString(obj, "script_js", scriptJs);
            addNullableString(obj, "script_hash", scriptHash);
            obj.addProperty("script_api_version", scriptApiVersion);
            obj.add("custom_data", mapToJsonObject(customData));
            addNullableString(obj, "revoked_at", revokedAt);
            obj.addProperty("version", version);
            obj.addProperty("updated_at", updatedAt);
            return obj;
        }

        public static EntitlementRecord fromJson(JsonObject obj) {
            if (obj == null) {
                throw new IllegalArgumentException("Entitlement JSON object cannot be null");
            }
            String id = requireNonBlankString(obj, "id");
            String uuid = CommandNormalizer.normalizeUuid(requireNonBlankString(obj, "target_player_uuid"));
            String ign = optString(obj, "target_player_ign");

            List<String> rawRoots = new ArrayList<>();
            JsonElement rootsEl = obj.get("root_commands");
            if (rootsEl != null && rootsEl.isJsonArray()) {
                for (JsonElement el : rootsEl.getAsJsonArray()) {
                    if (el != null && el.isJsonPrimitive()) {
                        rawRoots.add(el.getAsString());
                    }
                }
            }
            List<String> roots = CommandNormalizer.normalizeRootCommands(rawRoots);
            if (roots.isEmpty()) {
                throw new IllegalArgumentException("root_commands must contain at least one command");
            }

            int priority = optInt(obj, "priority", 100);
            Integer grantPerm = optNullableInt(obj, "grant_permission_level");
            if (grantPerm != null) {
                grantPerm = Math.max(0, Math.min(4, grantPerm));
            }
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

            List<EntitlementCondition> conditions = new ArrayList<>();
            JsonElement condsEl = obj.get("conditions");
            if (condsEl != null && condsEl.isJsonArray()) {
                for (JsonElement el : condsEl.getAsJsonArray()) {
                    if (el != null && el.isJsonObject()) {
                        conditions.add(EntitlementCondition.fromJson(el.getAsJsonObject()));
                    }
                }
            }

            String scriptJs = optString(obj, "script_js");
            String scriptHash = optString(obj, "script_hash");
            int scriptApiVersion = optInt(obj, "script_api_version", 1);

            Map<String, Object> customData = new LinkedHashMap<>();
            JsonElement cdEl = obj.get("custom_data");
            if (cdEl != null && cdEl.isJsonObject()) {
                customData = jsonObjectToMap(cdEl.getAsJsonObject());
            }

            String revokedAt = optString(obj, "revoked_at");
            int version = optInt(obj, "version", 1);
            String updatedAt = optStringOrDefault(obj, "updated_at", grantedAt);

            return new EntitlementRecord(
                id,
                uuid,
                ign,
                roots,
                priority,
                grantPerm,
                deductOn,
                grantedBy,
                grantedAt,
                validFrom,
                validUntil,
                reason,
                remainingUses,
                List.copyOf(conditions),
                scriptJs,
                scriptHash,
                scriptApiVersion,
                Collections.unmodifiableMap(customData),
                revokedAt,
                version,
                updatedAt
            );
        }
    }

    public record EntitlementCondition(
        String type,
        String pattern,
        String flags,
        List<String> commands,
        Integer min,
        Integer max,
        String mode,
        int[] range,
        String allowed,
        List<String> dimensions,
        List<String> requiredAll,
        List<String> requiredAny,
        Integer seconds,
        Integer limit,
        Integer windowSeconds
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("type", type);
            switch (type) {
                case "regex" -> {
                    obj.addProperty("pattern", pattern);
                    if (flags != null) obj.addProperty("flags", flags);
                }
                case "exact" -> obj.add("commands", toJsonArray(commands));
                case "arg_count" -> {
                    if (min != null) obj.addProperty("min", min);
                    if (max != null) obj.addProperty("max", max);
                }
                case "world_time" -> {
                    obj.addProperty("mode", mode);
                    if (range != null && range.length == 2) {
                        JsonArray arr = new JsonArray();
                        arr.add(range[0]);
                        arr.add(range[1]);
                        obj.add("range", arr);
                    }
                }
                case "weather" -> obj.addProperty("allowed", allowed);
                case "dimension" -> obj.add("dimensions", toJsonArray(dimensions));
                case "player_tags" -> {
                    if (requiredAll != null) obj.add("requiredAll", toJsonArray(requiredAll));
                    if (requiredAny != null) obj.add("requiredAny", toJsonArray(requiredAny));
                }
                case "cooldown" -> {
                    if (seconds != null) obj.addProperty("seconds", seconds);
                }
                case "sliding_window" -> {
                    if (limit != null) obj.addProperty("limit", limit);
                    if (windowSeconds != null) obj.addProperty("window_seconds", windowSeconds);
                }
                default -> {
                }
            }
            return obj;
        }

        public static EntitlementCondition fromJson(JsonObject obj) {
            String type = requireNonBlankString(obj, "type").toLowerCase(Locale.ROOT);
            String pattern = optString(obj, "pattern");
            String flags = optString(obj, "flags");
            List<String> commands = optStringList(obj, "commands");
            Integer min = optNullableInt(obj, "min");
            Integer max = optNullableInt(obj, "max");
            String mode = optString(obj, "mode");
            int[] range = null;
            JsonElement rangeEl = obj.get("range");
            if (rangeEl != null && rangeEl.isJsonArray() && rangeEl.getAsJsonArray().size() >= 2) {
                JsonArray arr = rangeEl.getAsJsonArray();
                range = new int[]{arr.get(0).getAsInt(), arr.get(1).getAsInt()};
            }
            String allowed = optString(obj, "allowed");
            List<String> dimensions = optStringList(obj, "dimensions");
            List<String> requiredAll = optStringList(obj, "requiredAll");
            List<String> requiredAny = optStringList(obj, "requiredAny");
            Integer seconds = optNullableInt(obj, "seconds");
            Integer limit = optNullableInt(obj, "limit");
            Integer windowSeconds = optNullableInt(obj, "window_seconds");

            return new EntitlementCondition(
                type,
                pattern,
                flags,
                commands,
                min,
                max,
                mode,
                range,
                allowed,
                dimensions,
                requiredAll,
                requiredAny,
                seconds,
                limit,
                windowSeconds
            );
        }
    }

    public record EntitlementDelta(
        String eventId,
        String entitlementId,
        int usageDelta,
        Map<String, Object> customDataPatch,
        Map<String, Object> cooldownState,
        String timestampUtc
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("event_id", eventId);
            obj.addProperty("entitlement_id", entitlementId);
            obj.addProperty("usage_delta", usageDelta);
            if (customDataPatch == null) {
                obj.add("custom_data_patch", JsonNull.INSTANCE);
            } else {
                obj.add("custom_data_patch", mapToJsonObject(customDataPatch));
            }
            if (cooldownState == null) {
                obj.add("cooldown_state", JsonNull.INSTANCE);
            } else {
                obj.add("cooldown_state", mapToJsonObject(cooldownState));
            }
            obj.addProperty("timestamp_utc", timestampUtc);
            return obj;
        }

        public static EntitlementDelta fromJson(JsonObject obj) {
            String eventId = requireNonBlankString(obj, "event_id");
            String entitlementId = requireNonBlankString(obj, "entitlement_id");
            int usageDelta = optInt(obj, "usage_delta", 0);
            Map<String, Object> patch = obj.has("custom_data_patch") && obj.get("custom_data_patch").isJsonObject()
                ? jsonObjectToMap(obj.getAsJsonObject("custom_data_patch"))
                : null;
            Map<String, Object> cooldown = obj.has("cooldown_state") && obj.get("cooldown_state").isJsonObject()
                ? jsonObjectToMap(obj.getAsJsonObject("cooldown_state"))
                : null;
            String ts = optStringOrDefault(obj, "timestamp_utc", Instant.now().toString());
            return new EntitlementDelta(eventId, entitlementId, usageDelta, patch, cooldown, ts);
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
        List<EntitlementRecord> playerEntitlements
    ) {
    }

    public record ScriptEvaluationResult(
        boolean ok,
        String reason,
        boolean hasGrantPermissionLevelOverride,
        Integer grantPermissionLevel
    ) {
        public static ScriptEvaluationResult allowed() {
            return new ScriptEvaluationResult(true, null, false, null);
        }

        public static ScriptEvaluationResult denied(String reason) {
            return new ScriptEvaluationResult(false, reason, false, null);
        }
    }

    /**
     * Per-invocation transactional buffer supporting read-your-own-writes and atomic rollback.
     */
    public static final class TransactionalDiffBuffer {
        private final Integer initialRemainingUses;
        private Integer stagedRemainingUses;
        private boolean usesModified;
        private final Map<String, Object> workingCustomData;
        private final Map<String, Object> customDataPatch = new LinkedHashMap<>();
        private final Map<String, Object> cooldownState = new LinkedHashMap<>();

        public TransactionalDiffBuffer(EntitlementRecord record) {
            this.initialRemainingUses = record.remainingUses();
            this.stagedRemainingUses = record.remainingUses();
            this.workingCustomData = deepCopyMap(record.customData());
        }

        public Integer getRemainingUses() {
            return stagedRemainingUses;
        }

        public void setRemainingUses(Integer value) {
            if (value == null) {
                this.stagedRemainingUses = null;
            } else {
                this.stagedRemainingUses = Math.max(0, value);
            }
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

        public Object getCustomData(String key) {
            if (key == null) {
                return null;
            }
            return workingCustomData.get(key);
        }

        public void setCustomData(String key, Object value) {
            if (key == null || key.isEmpty()) {
                return;
            }
            Object copied = deepCopyValue(value);
            if (copied == null) {
                deleteCustomData(key);
                return;
            }
            workingCustomData.put(key, copied);
            customDataPatch.put(key, copied);
        }

        public void deleteCustomData(String key) {
            if (key == null || key.isEmpty()) {
                return;
            }
            workingCustomData.remove(key);
            customDataPatch.put(key, null);
        }

        public Map<String, Object> getCurrentCustomDataView() {
            return Collections.unmodifiableMap(workingCustomData);
        }

        public void recordCooldownState(String key, Object value) {
            if (key != null && !key.isEmpty()) {
                cooldownState.put(key, deepCopyValue(value));
            }
        }

        public boolean isUsesModified() {
            return usesModified;
        }

        public boolean hasMutations() {
            return usesModified || !customDataPatch.isEmpty() || !cooldownState.isEmpty();
        }

        public int computeUsageDelta() {
            if (initialRemainingUses == null || stagedRemainingUses == null) {
                return 0;
            }
            return stagedRemainingUses - initialRemainingUses;
        }

        public EntitlementDelta buildDelta(String entitlementId, long nowUtcMs) {
            return new EntitlementDelta(
                UUID.randomUUID().toString(),
                entitlementId,
                computeUsageDelta(),
                customDataPatch.isEmpty() ? null : deepCopyMap(customDataPatch),
                cooldownState.isEmpty() ? null : deepCopyMap(cooldownState),
                Instant.ofEpochMilli(nowUtcMs).toString()
            );
        }

        private static boolean equalsNullable(Integer a, Integer b) {
            return a == null ? b == null : a.equals(b);
        }
    }

    public static Map<String, Object> applyCustomDataPatch(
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

    @SuppressWarnings("unchecked")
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

    @SuppressWarnings("unchecked")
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

    private static JsonArray toJsonArray(List<String> items) {
        JsonArray arr = new JsonArray();
        if (items != null) {
            for (String s : items) {
                arr.add(s);
            }
        }
        return arr;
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

    private static List<String> optStringList(JsonObject obj, String key) {
        if (obj == null || !obj.has(key)) return null;
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonArray()) return null;
        List<String> out = new ArrayList<>();
        for (JsonElement item : el.getAsJsonArray()) {
            if (item != null && item.isJsonPrimitive()) {
                out.add(item.getAsString());
            }
        }
        return List.copyOf(out);
    }
}
