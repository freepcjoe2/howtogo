package bili.dongsz.howtogo.export.tfg.entitlement;

import com.google.gson.JsonObject;
import dev.latvian.mods.rhino.BaseFunction;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Script;
import dev.latvian.mods.rhino.Scriptable;
import dev.latvian.mods.rhino.ScriptableObject;
import dev.latvian.mods.rhino.Undefined;
import dev.latvian.mods.rhino.WrapFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code dev.latvian.mods.rhino} execution engine for pre-compiled bundle scripts (API v2).
 * Trusted authoring model: standard JS features are permitted while JVM reflection is blocked
 * via ClassShutter + WrapFactory and runaway loops are guarded by instruction/wall-time budgets.
 */
public final class RhinoEntitlementEngine implements EntitlementScriptRuntime {

    public static final int DEFAULT_MAX_INSTRUCTIONS = 500_000;
    public static final long DEFAULT_MAX_WALL_MS = 100L;
    private static final int MAX_CACHED_SCRIPTS = 256;
    private static final int MAX_CONVERSION_DEPTH = 16;

    private final int maxInstructions;
    private final long maxWallNanos;
    private final Map<String, Script> compiledCache;

    public RhinoEntitlementEngine() {
        this(DEFAULT_MAX_INSTRUCTIONS, DEFAULT_MAX_WALL_MS);
    }

    public RhinoEntitlementEngine(int maxInstructions, long maxWallMs) {
        this.maxInstructions = Math.max(1_000, maxInstructions);
        this.maxWallNanos = Math.max(1L, maxWallMs) * 1_000_000L;
        this.compiledCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Script> eldest) {
                    return size() > MAX_CACHED_SCRIPTS;
                }
            }
        );
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public EntitlementModels.ScriptEvaluationResult evaluate(
        EntitlementModels.EntitlementRecord instance,
        List<EntitlementModels.BundleEntrySlot> matchedSlots,
        EntitlementModels.ExecutionContext context,
        EntitlementModels.TransactionalDiffBuffer diffBuffer
    ) {
        String scriptJs = instance.scriptJs();
        if (scriptJs == null || scriptJs.isBlank()) {
            return EntitlementModels.ScriptEvaluationResult.allowed();
        }
        if (matchedSlots == null || matchedSlots.isEmpty()) {
            return EntitlementModels.ScriptEvaluationResult.denied("No matching bundle entry for command");
        }

        String cacheKey = (instance.scriptHash() != null && !instance.scriptHash().isBlank())
            ? instance.scriptHash().trim()
            : sha256Hex(scriptJs);

        SandboxedContext cx = new SandboxedContext(maxInstructions, maxWallNanos);
        try {
            ScriptableObject scope = cx.initSafeStandardObjects();
            stripJavaReflectionGlobals(scope, cx);

            Script compiled = compiledCache.get(cacheKey);
            if (compiled == null) {
                compiled = cx.compileString(scriptJs, "bundle-" + instance.bundleId() + ".js", 1, null);
                compiledCache.put(cacheKey, compiled);
            }

            compiled.exec(cx, scope);

            Object bundleObj = ScriptableObject.getProperty(scope, "bundle", cx);
            if (!(bundleObj instanceof Scriptable bundleScriptable) || Undefined.isUndefined(bundleObj)) {
                return EntitlementModels.ScriptEvaluationResult.denied("Script does not define `bundle`");
            }
            Object authFnObj = ScriptableObject.getProperty(bundleScriptable, "authorize", cx);
            if (!(authFnObj instanceof Function authFn)) {
                return EntitlementModels.ScriptEvaluationResult.denied("`bundle.authorize` must be a function");
            }

            Scriptable jsInstance = buildJsInstanceHandle(cx, scope, instance, diffBuffer);
            Scriptable jsCtx = buildJsAuthorizeContext(
                cx, scope, instance, matchedSlots, context, jsInstance
            );
            Object rawResult = authFn.call(cx, scope, bundleScriptable, new Object[]{jsCtx});
            EntitlementModels.ScriptEvaluationResult evalRes = parseEvaluationResult(cx, rawResult);

            if (evalRes.ok()) {
                Object liveStateObj = ScriptableObject.getProperty(jsInstance, "state", cx);
                Object javaState = jsToJava(cx, liveStateObj, 0);
                if (javaState instanceof Map<?, ?> map) {
                    Map<String, Object> nextState = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : map.entrySet()) {
                        if (e.getKey() != null) {
                            nextState.put(String.valueOf(e.getKey()), e.getValue());
                        }
                    }
                    diffBuffer.replaceState(nextState);
                }
            }
            return evalRes;
        } catch (ScriptBudgetExceededError err) {
            return EntitlementModels.ScriptEvaluationResult.denied(err.getMessage());
        } catch (Throwable err) {
            String msg = err.getMessage();
            return EntitlementModels.ScriptEvaluationResult.denied(
                "Script error: " + (msg != null && !msg.isBlank() ? msg : err.getClass().getSimpleName())
            );
        }
    }

    @Override
    public EntitlementModels.ScriptEvaluationResult evaluateEntry(
        EntitlementModels.EntitlementRecord instance,
        EntitlementModels.BundleEntrySlot slot,
        List<EntitlementModels.BundleEntrySlot> matchedSlots,
        EntitlementModels.ExecutionContext context,
        EntitlementModels.TransactionalDiffBuffer diffBuffer
    ) {
        String scriptJs = slot.scriptJs();
        if (scriptJs == null || scriptJs.isBlank()) {
            return EntitlementModels.ScriptEvaluationResult.allowed();
        }
        String cacheKey = (slot.scriptHash() != null && !slot.scriptHash().isBlank())
            ? slot.scriptHash().trim()
            : sha256Hex(scriptJs);

        SandboxedContext cx = new SandboxedContext(maxInstructions, maxWallNanos);
        try {
            ScriptableObject scope = cx.initSafeStandardObjects();
            stripJavaReflectionGlobals(scope, cx);

            Script compiled = compiledCache.get(cacheKey);
            if (compiled == null) {
                compiled = cx.compileString(scriptJs, "entry-" + slot.entryId() + ".js", 1, null);
                compiledCache.put(cacheKey, compiled);
            }

            compiled.exec(cx, scope);

            Object handlerObj = ScriptableObject.getProperty(scope, "entry", cx);
            if (!(handlerObj instanceof Scriptable) || Undefined.isUndefined(handlerObj)) {
                handlerObj = ScriptableObject.getProperty(scope, "bundle", cx);
            }
            if (!(handlerObj instanceof Scriptable handlerScriptable) || Undefined.isUndefined(handlerObj)) {
                return EntitlementModels.ScriptEvaluationResult.denied("Entry script does not define `entry`");
            }
            Object authFnObj = ScriptableObject.getProperty(handlerScriptable, "authorize", cx);
            if (!(authFnObj instanceof Function authFn)) {
                return EntitlementModels.ScriptEvaluationResult.denied("`entry.authorize` must be a function");
            }

            Scriptable jsInstance = buildJsInstanceHandle(cx, scope, instance, diffBuffer);
            Scriptable jsCtx = buildJsAuthorizeContext(
                cx, scope, instance, matchedSlots, context, jsInstance
            );
            putProp(cx, jsCtx, "entry", slotToJs(cx, scope, slot));

            Object rawResult = authFn.call(cx, scope, handlerScriptable, new Object[]{jsCtx});
            EntitlementModels.ScriptEvaluationResult evalRes = parseEvaluationResult(cx, rawResult);

            if (evalRes.ok()) {
                Object liveStateObj = ScriptableObject.getProperty(jsInstance, "state", cx);
                Object javaState = jsToJava(cx, liveStateObj, 0);
                if (javaState instanceof Map<?, ?> map) {
                    Map<String, Object> nextState = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : map.entrySet()) {
                        if (e.getKey() != null) {
                            nextState.put(String.valueOf(e.getKey()), e.getValue());
                        }
                    }
                    diffBuffer.replaceState(nextState);
                }
            }
            return evalRes;
        } catch (ScriptBudgetExceededError err) {
            return EntitlementModels.ScriptEvaluationResult.denied(err.getMessage());
        } catch (Throwable err) {
            String msg = err.getMessage();
            return EntitlementModels.ScriptEvaluationResult.denied(
                "Entry script error: " + (msg != null && !msg.isBlank() ? msg : err.getClass().getSimpleName())
            );
        }
    }

    @Override
    public List<JsonObject> evaluateEntryDisplay(
        EntitlementModels.EntitlementRecord instance,
        EntitlementModels.BundleEntrySlot slot,
        long nowUtcMs
    ) {
        String scriptJs = slot.scriptJs();
        if (scriptJs == null || scriptJs.isBlank()) {
            return List.of();
        }
        String cacheKey = (slot.scriptHash() != null && !slot.scriptHash().isBlank())
            ? slot.scriptHash().trim()
            : sha256Hex(scriptJs);

        SandboxedContext cx = new SandboxedContext(maxInstructions, maxWallNanos);
        try {
            ScriptableObject scope = cx.initSafeStandardObjects();
            stripJavaReflectionGlobals(scope, cx);

            Script compiled = compiledCache.get(cacheKey);
            if (compiled == null) {
                compiled = cx.compileString(scriptJs, "entry-" + slot.entryId() + ".js", 1, null);
                compiledCache.put(cacheKey, compiled);
            }

            compiled.exec(cx, scope);

            Object handlerObj = ScriptableObject.getProperty(scope, "entry", cx);
            if (!(handlerObj instanceof Scriptable handlerScriptable) || Undefined.isUndefined(handlerObj)) {
                return List.of();
            }
            Object displayFnObj = ScriptableObject.getProperty(handlerScriptable, "display", cx);
            if (!(displayFnObj instanceof Function displayFn)) {
                return List.of();
            }

            Scriptable jsCtx = cx.newObject(scope);
            putProp(cx, jsCtx, "nowUtcMs", (double) nowUtcMs);
            putProp(cx, jsCtx, "entry", slotToJs(cx, scope, slot));

            Scriptable jsInst = cx.newObject(scope);
            putProp(cx, jsInst, "id", instance.id());
            putProp(cx, jsInst, "bundleId", instance.bundleId());
            putProp(cx, jsInst, "bundleName", instance.bundleName());
            putProp(cx, jsInst, "remainingUses", instance.remainingUses());
            putProp(cx, jsInst, "validFrom", instance.validFrom());
            putProp(cx, jsInst, "validUntil", instance.validUntil());
            putProp(cx, jsInst, "grantedBy", instance.grantedBy());
            putProp(cx, jsInst, "entries", slotsToJsArray(cx, scope, instance.entries()));
            putProp(cx, jsInst, "defaultState", javaToJs(cx, scope, instance.defaultState(), 0));
            putProp(cx, jsInst, "state", javaToJs(cx, scope, instance.state(), 0));
            putProp(cx, jsCtx, "instance", jsInst);

            Object rawDisplay = displayFn.call(cx, scope, handlerScriptable, new Object[]{jsCtx});
            Object javaDisplay = jsToJava(cx, rawDisplay, 0);
            return EntitlementModels.sanitizeDisplayList(javaDisplay);
        } catch (Throwable err) {
            return List.of();
        }
    }

    @Override
    public List<JsonObject> evaluateDisplay(
        EntitlementModels.EntitlementRecord instance,
        long nowUtcMs
    ) {
        String scriptJs = instance.scriptJs();
        if (scriptJs == null || scriptJs.isBlank()) {
            return List.of();
        }
        String cacheKey = (instance.scriptHash() != null && !instance.scriptHash().isBlank())
            ? instance.scriptHash().trim()
            : sha256Hex(scriptJs);

        SandboxedContext cx = new SandboxedContext(maxInstructions, maxWallNanos);
        try {
            ScriptableObject scope = cx.initSafeStandardObjects();
            stripJavaReflectionGlobals(scope, cx);

            Script compiled = compiledCache.get(cacheKey);
            if (compiled == null) {
                compiled = cx.compileString(scriptJs, "bundle-" + instance.bundleId() + ".js", 1, null);
                compiledCache.put(cacheKey, compiled);
            }

            compiled.exec(cx, scope);

            Object bundleObj = ScriptableObject.getProperty(scope, "bundle", cx);
            if (!(bundleObj instanceof Scriptable bundleScriptable) || Undefined.isUndefined(bundleObj)) {
                return List.of();
            }
            Object displayFnObj = ScriptableObject.getProperty(bundleScriptable, "display", cx);
            if (!(displayFnObj instanceof Function displayFn)) {
                return List.of();
            }

            Scriptable jsCtx = cx.newObject(scope);
            putProp(cx, jsCtx, "nowUtcMs", (double) nowUtcMs);

            Scriptable jsInst = cx.newObject(scope);
            putProp(cx, jsInst, "id", instance.id());
            putProp(cx, jsInst, "bundleId", instance.bundleId());
            putProp(cx, jsInst, "bundleName", instance.bundleName());
            putProp(cx, jsInst, "remainingUses", instance.remainingUses());
            putProp(cx, jsInst, "validFrom", instance.validFrom());
            putProp(cx, jsInst, "validUntil", instance.validUntil());
            putProp(cx, jsInst, "grantedBy", instance.grantedBy());
            putProp(cx, jsInst, "entries", slotsToJsArray(cx, scope, instance.entries()));
            putProp(cx, jsInst, "defaultState", javaToJs(cx, scope, instance.defaultState(), 0));
            putProp(cx, jsInst, "state", javaToJs(cx, scope, instance.state(), 0));
            putProp(cx, jsCtx, "instance", jsInst);

            Object rawDisplay = displayFn.call(cx, scope, bundleScriptable, new Object[]{jsCtx});
            Object javaDisplay = jsToJava(cx, rawDisplay, 0);
            return EntitlementModels.sanitizeDisplayList(javaDisplay);
        } catch (Throwable err) {
            return List.of();
        }
    }

    public int getCachedScriptCount() {
        return compiledCache.size();
    }

    private static void stripJavaReflectionGlobals(ScriptableObject scope, Context cx) {
        String[] blocked = {
            "Packages", "java", "javax", "org", "com", "edu", "net",
            "JavaImporter", "JavaAdapter", "importClass", "importPackage", "getClass"
        };
        for (String name : blocked) {
            ScriptableObject.deleteProperty(scope, name, cx);
        }
    }

    private static Scriptable buildJsInstanceHandle(
        Context cx,
        Scriptable scope,
        EntitlementModels.EntitlementRecord instance,
        EntitlementModels.TransactionalDiffBuffer diffBuffer
    ) {
        Scriptable jsInst = cx.newObject(scope);
        putProp(cx, jsInst, "id", instance.id());
        putProp(cx, jsInst, "bundleId", instance.bundleId());
        putProp(cx, jsInst, "bundleName", instance.bundleName());
        putProp(cx, jsInst, "priority", instance.priority());
        putProp(cx, jsInst, "remainingUses", diffBuffer.getRemainingUses());
        putProp(cx, jsInst, "validFrom", instance.validFrom());
        putProp(cx, jsInst, "validUntil", instance.validUntil());
        putProp(cx, jsInst, "grantedBy", instance.grantedBy());
        putProp(cx, jsInst, "entries", slotsToJsArray(cx, scope, instance.entries()));
        putProp(cx, jsInst, "defaultState", javaToJs(cx, scope, instance.defaultState(), 0));
        putProp(cx, jsInst, "state", javaToJs(cx, scope, diffBuffer.getWorkingState(), 0));

        ScriptableObject.putProperty(jsInst, "setState", new BaseFunction() {
            @Override
            public Object call(Context callCx, Scriptable callScope, Scriptable thisObj, Object[] args) {
                Object arg = args != null && args.length > 0 ? args[0] : null;
                Object javaVal = jsToJava(callCx, arg, 0);
                if (javaVal instanceof Map<?, ?> map) {
                    Map<String, Object> next = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : map.entrySet()) {
                        if (e.getKey() != null) {
                            next.put(String.valueOf(e.getKey()), e.getValue());
                        }
                    }
                    diffBuffer.replaceState(next);
                    putProp(callCx, jsInst, "state", javaToJs(callCx, callScope, diffBuffer.getWorkingState(), 0));
                }
                return Undefined.instance;
            }
        }, cx);

        ScriptableObject.putProperty(jsInst, "setRemainingUses", new BaseFunction() {
            @Override
            public Object call(Context callCx, Scriptable callScope, Scriptable thisObj, Object[] args) {
                Object arg = args != null && args.length > 0 ? args[0] : null;
                if (arg == null || Undefined.isUndefined(arg)) {
                    diffBuffer.setRemainingUses(null);
                } else if (arg instanceof Number n) {
                    diffBuffer.setRemainingUses((int) Math.floor(n.doubleValue()));
                } else {
                    throw new IllegalArgumentException("setRemainingUses expects a number or null");
                }
                putProp(callCx, jsInst, "remainingUses", diffBuffer.getRemainingUses());
                return Undefined.instance;
            }
        }, cx);

        ScriptableObject.putProperty(jsInst, "consumeUse", new BaseFunction() {
            @Override
            public Object call(Context callCx, Scriptable callScope, Scriptable thisObj, Object[] args) {
                int amount = 1;
                if (args != null && args.length > 0 && args[0] != null && !Undefined.isUndefined(args[0])) {
                    if (args[0] instanceof Number n) {
                        amount = (int) Math.floor(n.doubleValue());
                    } else {
                        return Boolean.FALSE;
                    }
                }
                boolean ok = diffBuffer.consumeUse(amount);
                putProp(callCx, jsInst, "remainingUses", diffBuffer.getRemainingUses());
                return ok;
            }
        }, cx);

        return jsInst;
    }

    private static Scriptable buildJsAuthorizeContext(
        Context cx,
        Scriptable scope,
        EntitlementModels.EntitlementRecord instance,
        List<EntitlementModels.BundleEntrySlot> matchedSlots,
        EntitlementModels.ExecutionContext context,
        Scriptable jsInstance
    ) {
        Scriptable jsCtx = cx.newObject(scope);

        // ctx.action
        Scriptable jsAction = cx.newObject(scope);
        putProp(cx, jsAction, "kind", "command");
        putProp(cx, jsAction, "command", context.command());
        putProp(cx, jsAction, "root", context.root());
        putProp(cx, jsAction, "args", toJsStringArray(cx, scope, context.args()));
        putProp(cx, jsCtx, "action", jsAction);

        putProp(cx, jsCtx, "nowUtcMs", (double) context.nowUtcMs());

        // ctx.player
        EntitlementModels.PlayerSnapshot p = context.player();
        Scriptable jsPlayer = cx.newObject(scope);
        putProp(cx, jsPlayer, "uuid", p.uuid());
        putProp(cx, jsPlayer, "name", p.name());
        putProp(cx, jsPlayer, "dimension", p.dimension());
        putProp(cx, jsPlayer, "x", p.x());
        putProp(cx, jsPlayer, "y", p.y());
        putProp(cx, jsPlayer, "z", p.z());
        putProp(cx, jsPlayer, "gameMode", p.gameMode());
        putProp(cx, jsPlayer, "tags", toJsStringArray(cx, scope, p.tags()));
        putProp(cx, jsPlayer, "isOp", p.isOp());
        putProp(cx, jsCtx, "player", jsPlayer);

        // ctx.world
        EntitlementModels.WorldSnapshot w = context.world();
        Scriptable jsWorld = cx.newObject(scope);
        putProp(cx, jsWorld, "dayTime", (double) w.dayTime());
        putProp(cx, jsWorld, "gameTime", (double) w.gameTime());
        putProp(cx, jsWorld, "isDay", w.isDay());
        putProp(cx, jsWorld, "isNight", w.isNight());
        putProp(cx, jsWorld, "isRaining", w.isRaining());
        putProp(cx, jsWorld, "isThundering", w.isThundering());
        putProp(cx, jsCtx, "world", jsWorld);

        // ctx.matchedEntries & ctx.entry
        Scriptable matchedArr = slotsToJsArray(cx, scope, matchedSlots);
        putProp(cx, jsCtx, "matchedEntries", matchedArr);
        putProp(cx, jsCtx, "entry", slotToJs(cx, scope, matchedSlots.get(0)));

        // ctx.instance
        putProp(cx, jsCtx, "instance", jsInstance);

        // ctx.instances (read-only summary array)
        List<EntitlementModels.EntitlementRecord> list = context.playerInstances();
        Object[] summaryArr = new Object[list.size()];
        for (int i = 0; i < list.size(); i++) {
            EntitlementModels.EntitlementRecord r = list.get(i);
            Scriptable s = cx.newObject(scope);
            putProp(cx, s, "id", r.id());
            putProp(cx, s, "bundleId", r.bundleId());
            putProp(cx, s, "bundleName", r.bundleName());
            putProp(cx, s, "priority", r.priority());
            putProp(cx, s, "remainingUses", r.remainingUses());
            putProp(cx, s, "entries", slotsToJsArray(cx, scope, r.entries()));
            putProp(cx, s, "state", javaToJs(cx, scope, r.state(), 0));
            summaryArr[i] = s;
        }
        putProp(cx, jsCtx, "instances", cx.newArray(scope, summaryArr));
        return jsCtx;
    }

    private static Scriptable slotsToJsArray(
        Context cx,
        Scriptable scope,
        List<EntitlementModels.BundleEntrySlot> slots
    ) {
        if (slots == null || slots.isEmpty()) {
            return cx.newArray(scope, new Object[0]);
        }
        Object[] arr = new Object[slots.size()];
        for (int i = 0; i < slots.size(); i++) {
            arr[i] = slotToJs(cx, scope, slots.get(i));
        }
        return cx.newArray(scope, arr);
    }

    private static Scriptable slotToJs(
        Context cx,
        Scriptable scope,
        EntitlementModels.BundleEntrySlot slot
    ) {
        Scriptable obj = cx.newObject(scope);
        putProp(cx, obj, "slotIndex", slot.slotIndex());
        putProp(cx, obj, "slotId", slot.slotId());
        putProp(cx, obj, "entryId", slot.entryId());
        putProp(cx, obj, "name", slot.name());
        putProp(cx, obj, "type", slot.type());
        putProp(cx, obj, "metadata", javaToJs(cx, scope, slot.metadata(), 0));
        putProp(cx, obj, "slotMetadata", javaToJs(cx, scope, slot.slotMetadata(), 0));
        return obj;
    }

    private static EntitlementModels.ScriptEvaluationResult parseEvaluationResult(Context cx, Object rawResult) {
        if (!(rawResult instanceof Scriptable resObj) || Undefined.isUndefined(rawResult)) {
            return EntitlementModels.ScriptEvaluationResult.denied("bundle.authorize(ctx) must return an object");
        }

        Object okVal = ScriptableObject.getProperty(resObj, "ok", cx);
        boolean ok = Boolean.TRUE.equals(okVal);

        if (ok) {
            boolean hasPermOverride = false;
            Integer permOverride = null;
            if (ScriptableObject.hasProperty(resObj, "grantPermissionLevel", cx)) {
                Object permVal = ScriptableObject.getProperty(resObj, "grantPermissionLevel", cx);
                if (!Undefined.isUndefined(permVal) && permVal != Scriptable.NOT_FOUND) {
                    hasPermOverride = true;
                    if (permVal == null) {
                        permOverride = null;
                    } else if (permVal instanceof Number n) {
                        int lvl = (int) Math.floor(n.doubleValue());
                        permOverride = Math.max(0, Math.min(4, lvl));
                    } else {
                        hasPermOverride = false;
                    }
                }
            }
            String deductOnOverride = null;
            Object deductVal = ScriptableObject.getProperty(resObj, "deductOn", cx);
            if (deductVal != null && deductVal != Scriptable.NOT_FOUND && !Undefined.isUndefined(deductVal)) {
                String d = String.valueOf(deductVal).trim();
                if ("success".equalsIgnoreCase(d) || "attempt".equalsIgnoreCase(d)) {
                    deductOnOverride = d.toLowerCase();
                }
            }
            return new EntitlementModels.ScriptEvaluationResult(
                true, null, hasPermOverride, permOverride, deductOnOverride
            );
        }

        EntitlementModels.DenialFeedback denial = null;
        Object denialVal = ScriptableObject.getProperty(resObj, "denial", cx);
        if (denialVal != null && denialVal != Scriptable.NOT_FOUND && !Undefined.isUndefined(denialVal)) {
            if (denialVal instanceof Scriptable dObj) {
                Object msgVal = ScriptableObject.getProperty(dObj, "message", cx);
                String msg = (msgVal == null || msgVal == Scriptable.NOT_FOUND || Undefined.isUndefined(msgVal))
                    ? null
                    : String.valueOf(msgVal);
                Object codeVal = ScriptableObject.getProperty(dObj, "code", cx);
                String code = (codeVal == null || codeVal == Scriptable.NOT_FOUND || Undefined.isUndefined(codeVal))
                    ? null
                    : String.valueOf(codeVal);
                Object toneVal = ScriptableObject.getProperty(dObj, "tone", cx);
                String tone = (toneVal == null || toneVal == Scriptable.NOT_FOUND || Undefined.isUndefined(toneVal))
                    ? "error"
                    : String.valueOf(toneVal);
                denial = EntitlementModels.DenialFeedback.of(msg, code, tone);
            } else {
                denial = EntitlementModels.DenialFeedback.of(String.valueOf(denialVal), null, "error");
            }
        } else {
            Object reasonVal = ScriptableObject.getProperty(resObj, "reason", cx);
            if (reasonVal != null && reasonVal != Scriptable.NOT_FOUND && !Undefined.isUndefined(reasonVal)) {
                denial = EntitlementModels.DenialFeedback.of(String.valueOf(reasonVal), null, "error");
            }
        }

        return EntitlementModels.ScriptEvaluationResult.denied(denial);
    }

    private static void putProp(Context cx, Scriptable obj, String name, Object value) {
        ScriptableObject.putProperty(obj, name, value, cx);
    }

    private static Scriptable toJsStringArray(Context cx, Scriptable scope, List<String> items) {
        Object[] arr = items == null ? new Object[0] : items.toArray();
        return cx.newArray(scope, arr);
    }

    private static Object javaToJs(Context cx, Scriptable scope, Object val, int depth) {
        if (depth > MAX_CONVERSION_DEPTH || val == null) {
            return null;
        }
        if (val instanceof Boolean || val instanceof Number || val instanceof String) {
            return val;
        }
        if (val instanceof Map<?, ?> map) {
            Scriptable obj = cx.newObject(scope);
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getKey() != null) {
                    ScriptableObject.putProperty(
                        obj, String.valueOf(e.getKey()), javaToJs(cx, scope, e.getValue(), depth + 1), cx
                    );
                }
            }
            return obj;
        }
        if (val instanceof List<?> list) {
            Object[] arr = new Object[list.size()];
            for (int i = 0; i < list.size(); i++) {
                arr[i] = javaToJs(cx, scope, list.get(i), depth + 1);
            }
            return cx.newArray(scope, arr);
        }
        return String.valueOf(val);
    }

    private static Object jsToJava(Context cx, Object val, int depth) {
        if (depth > MAX_CONVERSION_DEPTH || val == null || Undefined.isUndefined(val) || val == Scriptable.NOT_FOUND) {
            return null;
        }
        if (val instanceof Boolean || val instanceof String) {
            return val;
        }
        if (val instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && d == Math.rint(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                long l = n.longValue();
                if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                    return (int) l;
                }
                return l;
            }
            return d;
        }
        if (val instanceof NativeArray arr) {
            long len = arr.getLength();
            int safeLen = (int) Math.min(len, 10_000L);
            List<Object> list = new ArrayList<>(safeLen);
            for (int i = 0; i < safeLen; i++) {
                list.add(jsToJava(cx, arr.get(cx, i, arr), depth + 1));
            }
            return list;
        }
        if (val instanceof Scriptable obj) {
            Map<String, Object> map = new LinkedHashMap<>();
            Object[] ids = obj.getIds(cx);
            if (ids != null) {
                for (Object id : ids) {
                    String key = String.valueOf(id);
                    Object prop = obj.get(cx, key, obj);
                    if (prop != Scriptable.NOT_FOUND) {
                        map.put(key, jsToJava(cx, prop, depth + 1));
                    }
                }
            }
            return map;
        }
        return String.valueOf(val);
    }

    private static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8));
            return HelperCrypto.bytesToHex(digest);
        } catch (NoSuchAlgorithmException err) {
            return Integer.toHexString(text.hashCode());
        }
    }

    private static final class ScriptBudgetExceededError extends Error {
        ScriptBudgetExceededError(String message) {
            super(message);
        }
    }

    private static final class StrictWrapFactory extends WrapFactory {
        StrictWrapFactory() {
            setJavaPrimitiveWrap(false);
        }

        @Override
        public Scriptable wrapAsJavaObject(Context cx, Scriptable scope, Object javaObject, Class<?> staticType) {
            throw new SecurityException("Java object access is disabled in bundle scripts");
        }

        @Override
        public Scriptable wrapJavaClass(Context cx, Scriptable scope, Class<?> javaClass) {
            throw new SecurityException("Java class access is disabled in bundle scripts");
        }
    }

    private static final class SandboxedContext extends Context {
        private final int maxInstructions;
        private final long deadlineNs;
        private long totalInstructions;

        SandboxedContext(int maxInstructions, long maxWallNanos) {
            this.maxInstructions = maxInstructions;
            this.deadlineNs = System.nanoTime() + maxWallNanos;
            setGenerateObserverCount(true);
            setInstructionObserverThreshold(1_000);
            setClassShutter((fullClassName, type) -> false);
            setWrapFactory(new StrictWrapFactory());
        }

        @Override
        protected void observeInstructionCount(int instructionCount) {
            totalInstructions += instructionCount;
            if (totalInstructions > maxInstructions) {
                throw new ScriptBudgetExceededError(
                    "Script exceeded instruction budget (" + maxInstructions + ")"
                );
            }
            if (System.nanoTime() > deadlineNs) {
                throw new ScriptBudgetExceededError("Script exceeded execution wall-time budget");
            }
        }
    }
}
