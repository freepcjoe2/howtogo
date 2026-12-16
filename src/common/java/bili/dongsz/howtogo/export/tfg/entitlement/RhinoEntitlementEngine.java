package bili.dongsz.howtogo.export.tfg.entitlement;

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
 * Sandboxed {@code dev.latvian.mods.rhino} execution engine for pre-compiled entitlement scripts.
 * Enforces strict ClassShutter + WrapFactory lockdown, per-invocation instruction & wall-time
 * budgets, compiled-script caching by {@code script_hash}, and transactional diff buffering.
 */
public final class RhinoEntitlementEngine implements EntitlementScriptRuntime {

    public static final int DEFAULT_MAX_INSTRUCTIONS = 50_000;
    public static final long DEFAULT_MAX_WALL_MS = 25L;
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
        EntitlementModels.EntitlementRecord entitlement,
        EntitlementModels.ExecutionContext context,
        EntitlementModels.TransactionalDiffBuffer diffBuffer
    ) {
        String scriptJs = entitlement.scriptJs();
        if (scriptJs == null || scriptJs.isBlank()) {
            return EntitlementModels.ScriptEvaluationResult.allowed();
        }

        String cacheKey = (entitlement.scriptHash() != null && !entitlement.scriptHash().isBlank())
            ? entitlement.scriptHash().trim()
            : sha256Hex(scriptJs);

        SandboxedContext cx = new SandboxedContext(maxInstructions, maxWallNanos);
        try {
            ScriptableObject scope = cx.initSafeStandardObjects();
            stripDangerousGlobals(scope, cx);

            Script compiled = compiledCache.get(cacheKey);
            if (compiled == null) {
                compiled = cx.compileString(scriptJs, "entitlement-" + entitlement.id() + ".js", 1, null);
                compiledCache.put(cacheKey, compiled);
            }

            compiled.exec(cx, scope);

            Object evalFnObj = ScriptableObject.getProperty(scope, "evaluate", cx);
            if (!(evalFnObj instanceof Function evalFn)) {
                return EntitlementModels.ScriptEvaluationResult.denied("Script does not define evaluate(ctx)");
            }

            Scriptable jsCtx = buildJsContext(cx, scope, entitlement, context, diffBuffer);
            Object rawResult = evalFn.call(cx, scope, scope, new Object[]{jsCtx});
            return parseEvaluationResult(cx, rawResult);
        } catch (ScriptBudgetExceededError err) {
            return EntitlementModels.ScriptEvaluationResult.denied(err.getMessage());
        } catch (Throwable err) {
            String msg = err.getMessage();
            return EntitlementModels.ScriptEvaluationResult.denied(
                "Script error: " + (msg != null && !msg.isBlank() ? msg : err.getClass().getSimpleName())
            );
        }
    }

    public int getCachedScriptCount() {
        return compiledCache.size();
    }

    private static void stripDangerousGlobals(ScriptableObject scope, Context cx) {
        String[] blocked = {
            "eval", "Packages", "java", "javax", "org", "com", "edu", "net",
            "JavaImporter", "JavaAdapter", "importClass", "importPackage", "getClass"
        };
        for (String name : blocked) {
            ScriptableObject.deleteProperty(scope, name, cx);
        }
    }

    private static Scriptable buildJsContext(
        Context cx,
        Scriptable scope,
        EntitlementModels.EntitlementRecord entitlement,
        EntitlementModels.ExecutionContext context,
        EntitlementModels.TransactionalDiffBuffer diffBuffer
    ) {
        Scriptable jsCtx = cx.newObject(scope);
        putReadOnly(cx, jsCtx, "command", context.command());
        putReadOnly(cx, jsCtx, "root", context.root());
        putReadOnly(cx, jsCtx, "args", toJsArray(cx, scope, context.args()));
        putReadOnly(cx, jsCtx, "nowUtcMs", (double) context.nowUtcMs());

        // ctx.player
        EntitlementModels.PlayerSnapshot p = context.player();
        Scriptable jsPlayer = cx.newObject(scope);
        putReadOnly(cx, jsPlayer, "uuid", p.uuid());
        putReadOnly(cx, jsPlayer, "name", p.name());
        putReadOnly(cx, jsPlayer, "dimension", p.dimension());
        putReadOnly(cx, jsPlayer, "x", p.x());
        putReadOnly(cx, jsPlayer, "y", p.y());
        putReadOnly(cx, jsPlayer, "z", p.z());
        putReadOnly(cx, jsPlayer, "gameMode", p.gameMode());
        putReadOnly(cx, jsPlayer, "tags", toJsArray(cx, scope, p.tags()));
        putReadOnly(cx, jsPlayer, "isOp", p.isOp());
        putReadOnly(cx, jsCtx, "player", jsPlayer);

        // ctx.world
        EntitlementModels.WorldSnapshot w = context.world();
        Scriptable jsWorld = cx.newObject(scope);
        putReadOnly(cx, jsWorld, "dayTime", (double) w.dayTime());
        putReadOnly(cx, jsWorld, "gameTime", (double) w.gameTime());
        putReadOnly(cx, jsWorld, "isDay", w.isDay());
        putReadOnly(cx, jsWorld, "isNight", w.isNight());
        putReadOnly(cx, jsWorld, "isRaining", w.isRaining());
        putReadOnly(cx, jsWorld, "isThundering", w.isThundering());
        putReadOnly(cx, jsCtx, "world", jsWorld);

        // ctx.entitlement (ActiveEntitlementHandle with transactional diff buffer)
        Scriptable jsEnt = cx.newObject(scope);
        putReadOnly(cx, jsEnt, "id", entitlement.id());
        putReadOnly(cx, jsEnt, "priority", entitlement.priority());
        putReadOnly(cx, jsEnt, "rootCommands", toJsArray(cx, scope, entitlement.rootCommands()));
        ScriptableObject.putProperty(jsEnt, "remainingUses", diffBuffer.getRemainingUses(), cx);
        putReadOnly(cx, jsEnt, "validFrom", entitlement.validFrom());
        putReadOnly(cx, jsEnt, "validUntil", entitlement.validUntil());
        putReadOnly(cx, jsEnt, "grantedBy", entitlement.grantedBy());
        ScriptableObject.putProperty(
            jsEnt, "customData", javaToJs(cx, scope, diffBuffer.getCurrentCustomDataView(), 0), cx
        );

        ScriptableObject.putProperty(jsEnt, "setRemainingUses", new BaseFunction() {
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
                ScriptableObject.putProperty(jsEnt, "remainingUses", diffBuffer.getRemainingUses(), callCx);
                return Undefined.instance;
            }
        }, cx);

        ScriptableObject.putProperty(jsEnt, "consumeUse", new BaseFunction() {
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
                ScriptableObject.putProperty(jsEnt, "remainingUses", diffBuffer.getRemainingUses(), callCx);
                return ok;
            }
        }, cx);

        ScriptableObject.putProperty(jsEnt, "getCustomData", new BaseFunction() {
            @Override
            public Object call(Context callCx, Scriptable callScope, Scriptable thisObj, Object[] args) {
                if (args == null || args.length == 0 || args[0] == null || Undefined.isUndefined(args[0])) {
                    return Undefined.instance;
                }
                String key = String.valueOf(args[0]);
                Object val = diffBuffer.getCustomData(key);
                if (val == null) {
                    return Undefined.instance;
                }
                return javaToJs(callCx, callScope, val, 0);
            }
        }, cx);

        ScriptableObject.putProperty(jsEnt, "setCustomData", new BaseFunction() {
            @Override
            public Object call(Context callCx, Scriptable callScope, Scriptable thisObj, Object[] args) {
                if (args == null || args.length < 2 || args[0] == null || Undefined.isUndefined(args[0])) {
                    return Undefined.instance;
                }
                String key = String.valueOf(args[0]);
                Object javaVal = jsToJava(callCx, args[1], 0);
                diffBuffer.setCustomData(key, javaVal);
                ScriptableObject.putProperty(
                    jsEnt, "customData",
                    javaToJs(callCx, callScope, diffBuffer.getCurrentCustomDataView(), 0),
                    callCx
                );
                return Undefined.instance;
            }
        }, cx);

        ScriptableObject.putProperty(jsEnt, "deleteCustomData", new BaseFunction() {
            @Override
            public Object call(Context callCx, Scriptable callScope, Scriptable thisObj, Object[] args) {
                if (args == null || args.length < 1 || args[0] == null || Undefined.isUndefined(args[0])) {
                    return Undefined.instance;
                }
                String key = String.valueOf(args[0]);
                diffBuffer.deleteCustomData(key);
                ScriptableObject.putProperty(
                    jsEnt, "customData",
                    javaToJs(callCx, callScope, diffBuffer.getCurrentCustomDataView(), 0),
                    callCx
                );
                return Undefined.instance;
            }
        }, cx);

        putReadOnly(cx, jsCtx, "entitlement", jsEnt);

        // ctx.entitlements (read-only summary array)
        List<EntitlementModels.EntitlementRecord> list = context.playerEntitlements();
        Object[] summaryArr = new Object[list.size()];
        for (int i = 0; i < list.size(); i++) {
            EntitlementModels.EntitlementRecord r = list.get(i);
            Scriptable s = cx.newObject(scope);
            putReadOnly(cx, s, "id", r.id());
            putReadOnly(cx, s, "priority", r.priority());
            putReadOnly(cx, s, "rootCommands", toJsArray(cx, scope, r.rootCommands()));
            putReadOnly(cx, s, "remainingUses", r.remainingUses());
            putReadOnly(cx, s, "customData", javaToJs(cx, scope, r.customData(), 0));
            summaryArr[i] = s;
        }
        putReadOnly(cx, jsCtx, "entitlements", cx.newArray(scope, summaryArr));
        return jsCtx;
    }

    private static EntitlementModels.ScriptEvaluationResult parseEvaluationResult(Context cx, Object rawResult) {
        if (!(rawResult instanceof Scriptable resObj) || Undefined.isUndefined(rawResult)) {
            return EntitlementModels.ScriptEvaluationResult.denied("evaluate(ctx) must return an object");
        }

        Object okVal = ScriptableObject.getProperty(resObj, "ok", cx);
        boolean ok = Boolean.TRUE.equals(okVal);

        Object reasonVal = ScriptableObject.getProperty(resObj, "reason", cx);
        String reason = (reasonVal == null || reasonVal == Scriptable.NOT_FOUND || Undefined.isUndefined(reasonVal))
            ? null
            : String.valueOf(reasonVal);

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

        return new EntitlementModels.ScriptEvaluationResult(ok, reason, hasPermOverride, permOverride);
    }

    private static void putReadOnly(Context cx, Scriptable obj, String name, Object value) {
        ScriptableObject.putProperty(obj, name, value, cx);
    }

    private static Scriptable toJsArray(Context cx, Scriptable scope, List<String> items) {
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
            throw new SecurityException("Java object access is disabled in entitlement scripts");
        }

        @Override
        public Scriptable wrapJavaClass(Context cx, Scriptable scope, Class<?> javaClass) {
            throw new SecurityException("Java class access is disabled in entitlement scripts");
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
