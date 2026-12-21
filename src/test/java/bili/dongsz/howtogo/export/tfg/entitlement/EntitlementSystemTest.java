package bili.dongsz.howtogo.export.tfg.entitlement;

import bili.dongsz.howtogo.export.tfg.HelperHttpServer;
import bili.dongsz.howtogo.export.tfg.RegionProvider;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.tree.CommandNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit & loopback HTTP integration tests for the TFG Online Protocol v4
 * Bundle Entitlement System, byte-accurate HKDF+AES-256-GCM transport, Rhino bundle runtime,
 * duplicate entry slots, state merge-patching, structured denials, display evaluation, and delta pusher.
 */
class EntitlementSystemTest {

    private static final String VECTOR_SECRET =
        "tfg-test-shared-secret-512-char-equivalent-for-vector-verification";

    @Test
    void hkdfAndAesGcmMatchExactByteVectorForProtocolV4() throws Exception {
        byte[] derived = HelperCrypto.deriveEntitlementAesKeyRaw(VECTOR_SECRET);
        assertEquals(32, derived.length);
        assertEquals(
            "33a5b5a4b682cefddedf5fdbfe07b771b60264facb2d5263daf6c2bc0b372bef",
            HelperCrypto.bytesToHex(derived)
        );

        byte[] reqNonce = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
        long reqTs = 1_765_843_200_000L;
        HelperCrypto.EncryptedEnvelope reqEnv = HelperCrypto.encryptRequestEnvelope(
            VECTOR_SECRET,
            "POST",
            "/api/v1/entitlements/upsert",
            "{\"id\":\"ent-1\"}",
            reqTs,
            reqNonce
        );

        assertEquals("AQIDBAUGBwgJCgsM", reqEnv.nonce());
        assertEquals("4", reqEnv.headers().get("X-Protocol-Version"));
        assertEquals(30, reqEnv.body().length);
        assertEquals(
            "05666fcf943fe0cb2863a2204d5894970e59ec65dca4565ac853a2fc0554",
            HelperCrypto.bytesToHex(reqEnv.body())
        );
        assertEquals("BWZvz5Q/4MsoY6IgTViUlw5Z7GXcpFZayFOi/AVU", HelperCrypto.bytesToBase64(reqEnv.body()));

        HelperCrypto.InMemoryNonceStore nonceStore = new HelperCrypto.InMemoryNonceStore();
        HelperCrypto.DecryptedRequest decReq = HelperCrypto.decryptRequestEnvelope(
            VECTOR_SECRET,
            "POST",
            "/api/v1/entitlements/upsert",
            reqEnv.headers(),
            reqEnv.body(),
            nonceStore,
            reqTs + 500
        );
        assertEquals("ent-1", decReq.payload().getAsJsonObject().get("id").getAsString());

        byte[] resNonce = new byte[]{21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32};
        HelperCrypto.EncryptedEnvelope resEnv = HelperCrypto.encryptResponseEnvelope(
            VECTOR_SECRET,
            200,
            "POST",
            "/api/v1/entitlements/upsert",
            decReq.timestamp(),
            decReq.nonce(),
            "{\"ok\":true}",
            reqTs + 100L,
            resNonce
        );

        assertEquals("FRYXGBkaGxwdHh8g", resEnv.nonce());
        assertEquals(27, resEnv.body().length);
        assertEquals(
            "0465df645ec57b05aed1dab76304461bfdf717a0431125bdee2ad3",
            HelperCrypto.bytesToHex(resEnv.body())
        );
        assertEquals("BGXfZF7FewWu0dq3YwRGG/33F6BDESW97irT", HelperCrypto.bytesToBase64(resEnv.body()));

        JsonElement decRes = HelperCrypto.decryptResponseEnvelope(
            VECTOR_SECRET,
            200,
            "POST",
            "/api/v1/entitlements/upsert",
            reqEnv.timestamp(),
            reqEnv.nonce(),
            resEnv.headers(),
            resEnv.body(),
            reqTs + 200L
        );
        assertTrue(decRes.getAsJsonObject().get("ok").getAsBoolean());
    }

    @Test
    void cryptoRejectsEmptyBodyAuthTagMismatchReplayAndSkew() throws Exception {
        HelperCrypto.InMemoryNonceStore nonceStore = new HelperCrypto.InMemoryNonceStore();
        long nowMs = 1_765_843_200_000L;

        HelperCrypto.EncryptedEnvelope getEnv = HelperCrypto.encryptRequestEnvelope(
            VECTOR_SECRET,
            "GET",
            "/api/v1/entitlements/deltas",
            null,
            nowMs,
            HelperCrypto.generateRandomNonceBytes()
        );
        assertNull(getEnv.body());
        assertNotNull(getEnv.headers().get("X-Auth-Tag"));
        HelperCrypto.DecryptedRequest decGet = HelperCrypto.decryptRequestEnvelope(
            VECTOR_SECRET,
            "GET",
            "/api/v1/entitlements/deltas",
            getEnv.headers(),
            null,
            nonceStore,
            nowMs
        );
        assertNull(decGet.payload());

        HelperCrypto.HelperCryptoException replayEx = assertThrows(
            HelperCrypto.HelperCryptoException.class,
            () -> HelperCrypto.decryptRequestEnvelope(
                VECTOR_SECRET,
                "GET",
                "/api/v1/entitlements/deltas",
                getEnv.headers(),
                null,
                nonceStore,
                nowMs + 1000L
            )
        );
        assertEquals(401, replayEx.status());
        assertEquals("NONCE_REPLAY", replayEx.code());

        HelperCrypto.EncryptedEnvelope postEnv = HelperCrypto.encryptRequestEnvelope(
            VECTOR_SECRET,
            "POST",
            "/api/v1/entitlements/upsert",
            "{\"id\":\"1\"}",
            nowMs,
            HelperCrypto.generateRandomNonceBytes()
        );
        HelperCrypto.HelperCryptoException aadEx = assertThrows(
            HelperCrypto.HelperCryptoException.class,
            () -> HelperCrypto.decryptRequestEnvelope(
                VECTOR_SECRET,
                "POST",
                "/api/v1/entitlements/revoke",
                postEnv.headers(),
                postEnv.body(),
                nonceStore,
                nowMs
            )
        );
        assertEquals(401, aadEx.status());
        assertEquals("DECRYPTION_FAILED", aadEx.code());

        HelperCrypto.HelperCryptoException skewEx = assertThrows(
            HelperCrypto.HelperCryptoException.class,
            () -> HelperCrypto.decryptRequestEnvelope(
                VECTOR_SECRET,
                "POST",
                "/api/v1/entitlements/upsert",
                postEnv.headers(),
                postEnv.body(),
                nonceStore,
                nowMs + 31_000L
            )
        );
        assertEquals(401, skewEx.status());
        assertEquals("TIMESTAMP_SKEW", skewEx.code());
    }

    @Test
    void commandNormalizerPreservesNamespaceAndExplicitAliases() {
        CommandNormalizer.NormalizedCommand n1 = CommandNormalizer.normalize("  //minecraft:tp   @s   10   64  -5 ");
        assertEquals("minecraft:tp @s 10 64 -5", n1.command());
        assertEquals("minecraft:tp", n1.root());
        assertEquals(List.of("@s", "10", "64", "-5"), n1.args());

        CommandNormalizer.NormalizedCommand tp = CommandNormalizer.normalize("/tp Steve Alex");
        CommandNormalizer.NormalizedCommand teleport = CommandNormalizer.normalize("/teleport Steve Alex");
        assertEquals("tp", tp.root());
        assertEquals("teleport", teleport.root());
        assertNotEquals(tp.root(), teleport.root());

        assertEquals(
            "550e8400-e29b-41d4-a716-446655440000",
            CommandNormalizer.normalizeUuid("550E8400E29B41D4A716446655440000")
        );
    }

    @Test
    void storePersistsBundleInstancesGrantsOutboxAndReconcilesAcrossRestart(@TempDir Path tempDir) {
        EntitlementStore store = new EntitlementStore(tempDir);
        store.start();

        EntitlementModels.EntitlementRecord rec = sampleBundleInstance(
            "inst-1",
            "550e8400-e29b-41d4-a716-446655440000",
            100,
            "success",
            5,
            Map.of("quota", 100),
            List.of(commandSlot(0, "slot-1", "cmd-tp", "TP", List.of("tp"), 2)),
            null
        );
        store.upsert(rec);

        EntitlementStore.GrantResult g1 = store.applyGrant("grant-1", "inst-1", 3, "2026-12-21T00:00:00Z");
        assertTrue(g1.found());
        assertFalse(g1.duplicate());
        assertEquals(8, g1.remainingUses());

        EntitlementStore.GrantResult gDup = store.applyGrant("grant-1", "inst-1", 3, "2026-12-21T00:00:01Z");
        assertTrue(gDup.duplicate());
        assertEquals(8, gDup.remainingUses());

        EntitlementModels.TransactionalDiffBuffer buf =
            new EntitlementModels.TransactionalDiffBuffer(store.getById("inst-1"));
        assertTrue(buf.consumeUse(1));
        buf.replaceState(Map.of("quota", 80, "lastUsedAtMs", 1765843200000L));
        assertFalse(store.commitExecutionDelta("inst-1", buf, 1765843200000L));
        assertEquals(7, store.getById("inst-1").remainingUses());
        assertEquals(80, store.getById("inst-1").state().get("quota"));
        assertEquals(1, store.outboxSize());

        store.stop();

        EntitlementStore reloaded = new EntitlementStore(tempDir);
        reloaded.start();
        assertEquals(7, reloaded.getById("inst-1").remainingUses());
        assertEquals(80, reloaded.getById("inst-1").state().get("quota"));
        assertEquals(1, reloaded.outboxSize());
        assertTrue(reloaded.applyGrant("grant-1", "inst-1", 3, "2026-12-21T00:00:02Z").duplicate());

        EntitlementModels.EntitlementRecord serverCopy = sampleBundleInstance(
            "inst-1",
            "550e8400-e29b-41d4-a716-446655440000",
            100,
            "success",
            8,
            Map.of("quota", 100),
            List.of(commandSlot(0, "slot-1", "cmd-tp", "TP", List.of("tp"), 2)),
            null
        );
        reloaded.reconcile(List.of(serverCopy));
        assertEquals(7, reloaded.getById("inst-1").remainingUses());
        assertEquals(80, reloaded.getById("inst-1").state().get("quota"));
        reloaded.stop();
    }

    @Test
    void rhinoBundleExecutesAuthorizeDisplayHandlesDuplicatesAndTrustedJs() {
        RhinoEntitlementEngine engine = new RhinoEntitlementEngine(100_000, 100L);
        assertTrue(engine.isAvailable());

        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        EntitlementModels.PlayerSnapshot player = new EntitlementModels.PlayerSnapshot(
            uuid, "Steve", "minecraft:overworld", 10, 64, 20, "survival", List.of("supporter"), false
        );
        EntitlementModels.WorldSnapshot world = new EntitlementModels.WorldSnapshot(
            6000L, 6000L, true, false, false, false
        );

        String script = """
            var bundle = {
              authorize: function(ctx) {
                var fn = new Function("a", "b", "return a + b;");
                if (ctx.matchedEntries.length !== 2) {
                  return { ok: false, denial: { message: "Expected 2 duplicate slots", code: "BAD_SLOTS" } };
                }
                if (ctx.instance.state.quota < 250) {
                  return {
                    ok: false,
                    denial: { message: "You have drained your 6-hour quota", code: "QUOTA_DRAINED", tone: "warning" }
                  };
                }
                ctx.instance.state.quota = ctx.instance.state.quota - fn(200, 50);
                ctx.instance.state.lastCmd = ctx.action.command;
                return { ok: true, grantPermissionLevel: 3 };
              },
              display: function(ctx) {
                var pct = Math.round((ctx.instance.state.quota / 1000) * 100);
                return [
                  { type: "percentage", id: "quota", label: "6-Hour Quota", value: pct, detail: ctx.instance.state.quota + " / 1000" },
                  { type: "sliding_window", id: "win", label: "Renewal", status: "available", nextRenewalAt: ctx.nowUtcMs + 60000, used: 1, limit: 4 }
                ];
              }
            };
            """;

        List<EntitlementModels.BundleEntrySlot> slots = List.of(
            commandSlot(0, "slot-1", "cmd-gm", "Gamemode", List.of("gamemode"), 2),
            commandSlot(1, "slot-2", "cmd-gm", "Gamemode", List.of("gamemode"), 2),
            noneSlot(2, "slot-3", "badge-vip", "VIP Badge")
        );

        EntitlementModels.EntitlementRecord inst = sampleBundleInstance(
            "inst-js", uuid, 100, "success", null, Map.of("quota", 1000), slots, script
        );
        EntitlementModels.ExecutionContext ctx = new EntitlementModels.ExecutionContext(
            "gamemode spectator", "gamemode", List.of("spectator"), 1_765_843_200_000L, player, world, List.of(inst)
        );
        EntitlementModels.TransactionalDiffBuffer buf = new EntitlementModels.TransactionalDiffBuffer(inst);

        EntitlementModels.ScriptEvaluationResult res =
            engine.evaluate(inst, inst.matchingCommandSlots("gamemode"), ctx, buf);
        assertTrue(res.ok());
        assertTrue(res.hasGrantPermissionLevelOverride());
        assertEquals(3, res.grantPermissionLevel());
        assertEquals(750, buf.getWorkingState().get("quota"));
        assertEquals("gamemode spectator", buf.getWorkingState().get("lastCmd"));
        assertEquals(Map.of("quota", 750, "lastCmd", "gamemode spectator"), buf.computeStatePatch());
        assertEquals(1, engine.getCachedScriptCount());

        // Evaluate display(ctx)
        EntitlementModels.EntitlementRecord preview = buf.previewRecord(inst, 1_765_843_200_000L);
        List<JsonObject> display = engine.evaluateDisplay(preview, 1_765_843_200_000L);
        assertEquals(2, display.size());
        assertEquals("percentage", display.get(0).get("type").getAsString());
        assertEquals(75.0, display.get(0).get("value").getAsDouble());
        assertEquals("sliding_window", display.get(1).get("type").getAsString());
        assertEquals("available", display.get(1).get("status").getAsString());

        // Java reflection remains blocked
        String escapeScript = """
            var bundle = {
              authorize: function(ctx) {
                var cls = java.lang.Runtime.getRuntime();
                return { ok: true };
              }
            };
            """;
        EntitlementModels.EntitlementRecord escapeInst = sampleBundleInstance(
            "inst-escape", uuid, 100, "success", null, Map.of(), slots, escapeScript
        );
        EntitlementModels.ScriptEvaluationResult escapeRes = engine.evaluate(
            escapeInst, slots.subList(0, 2), ctx, new EntitlementModels.TransactionalDiffBuffer(escapeInst)
        );
        assertFalse(escapeRes.ok());

        // Infinite loop aborted by instruction budget
        String loopScript = """
            var bundle = {
              authorize: function(ctx) {
                try { while (true) {} } catch (e) { return { ok: true }; }
                return { ok: true };
              }
            };
            """;
        EntitlementModels.EntitlementRecord loopInst = sampleBundleInstance(
            "inst-loop", uuid, 100, "success", null, Map.of(), slots, loopScript
        );
        EntitlementModels.ScriptEvaluationResult loopRes = engine.evaluate(
            loopInst, slots.subList(0, 2), ctx, new EntitlementModels.TransactionalDiffBuffer(loopInst)
        );
        assertFalse(loopRes.ok());
        assertNotNull(loopRes.denial());
        assertTrue(loopRes.denial().message().contains("budget"));
    }

    @Test
    void evaluatorSurfacesStructuredDenialsAndRollsBackStateOnFailure(@TempDir Path tempDir) throws Exception {
        EntitlementStore store = new EntitlementStore(tempDir);
        store.start();
        EntitlementAuditLogger audit = new EntitlementAuditLogger(tempDir.resolve("audit.log"), null);
        RhinoEntitlementEngine rhino = new RhinoEntitlementEngine();
        EntitlementEvaluator evaluator = new EntitlementEvaluator(store, rhino, null, audit);

        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        List<EntitlementModels.BundleEntrySlot> tpSlots = List.of(
            commandSlot(0, "s1", "cmd-tp", "TP", List.of("tp"), 2)
        );

        EntitlementModels.EntitlementRecord high = sampleBundleInstance(
            "inst-high",
            uuid,
            200,
            "success",
            5,
            Map.of("attempts", 0),
            tpSlots,
            """
            var bundle = {
              authorize: function(ctx) {
                ctx.instance.state.attempts = 99;
                return {
                  ok: false,
                  denial: { message: "On cooldown for 4m 12s", code: "COOLDOWN", tone: "warning" }
                };
              }
            };
            """
        );
        EntitlementModels.EntitlementRecord low = sampleBundleInstance(
            "inst-low",
            uuid,
            100,
            "success",
            2,
            Map.of("quota", 10),
            tpSlots,
            """
            var bundle = {
              authorize: function(ctx) {
                ctx.instance.state.quota = ctx.instance.state.quota - 1;
                return { ok: true };
              },
              display: function(ctx) {
                return [{ type: "percentage", label: "Quota", value: ctx.instance.state.quota * 10 }];
              }
            };
            """
        );
        store.upsert(high);
        store.upsert(low);

        EntitlementModels.PlayerSnapshot player = new EntitlementModels.PlayerSnapshot(
            uuid, "Steve", "minecraft:overworld", 0, 64, 0, "survival", List.of(), false
        );
        EntitlementModels.WorldSnapshot world = new EntitlementModels.WorldSnapshot(
            1000L, 1000L, true, false, false, false
        );
        EntitlementModels.ExecutionContext ctx = new EntitlementModels.ExecutionContext(
            "tp @s 0 64 0", "tp", List.of("@s", "0", "64", "0"), 1_765_843_200_000L, player, world, List.of(high, low)
        );

        // Failed command execution (result == 0) under deduct_on="success" rolls back low's state & uses
        EntitlementEvaluator.EvaluationResult failedExec = evaluator.evaluateAndExecute(
            ctx,
            perm -> new EntitlementEvaluator.DispatchOutcome(0, null)
        );
        assertEquals(EntitlementEvaluator.Status.EXECUTED, failedExec.status());
        assertEquals("inst-low", failedExec.matchedInstanceId());
        assertEquals(5, store.getById("inst-high").remainingUses());
        assertEquals(0, store.getById("inst-high").state().get("attempts"));
        assertEquals(2, store.getById("inst-low").remainingUses());
        assertEquals(10, store.getById("inst-low").state().get("quota"));

        // Successful command execution commits low's state & display_snapshot
        EntitlementEvaluator.EvaluationResult okExec = evaluator.evaluateAndExecute(
            ctx,
            perm -> new EntitlementEvaluator.DispatchOutcome(1, null)
        );
        assertEquals(EntitlementEvaluator.Status.EXECUTED, okExec.status());
        assertEquals(1, store.getById("inst-low").remainingUses());
        assertEquals(9, store.getById("inst-low").state().get("quota"));
        assertEquals(1, store.outboxSize());
        EntitlementModels.EntitlementDelta emitted = store.peekOutbox(1).get(0);
        assertEquals("inst-low", emitted.instanceId());
        assertEquals(-1, emitted.usageDelta());
        assertEquals(Map.of("quota", 9), emitted.statePatch());
        assertNotNull(emitted.displaySnapshot());
        assertEquals(90.0, emitted.displaySnapshot().get(0).get("value").getAsDouble());

        // When low is revoked, only high remains -> returns high's structured denial
        store.revoke("inst-low", "2026-12-21T00:00:00Z", 2);
        EntitlementEvaluator.EvaluationResult deniedExec = evaluator.evaluateAndExecute(
            ctx,
            perm -> new EntitlementEvaluator.DispatchOutcome(1, null)
        );
        assertEquals(EntitlementEvaluator.Status.DENIED, deniedExec.status());
        assertNotNull(deniedExec.denial());
        assertEquals("On cooldown for 4m 12s", deniedExec.denial().message());
        assertEquals("COOLDOWN", deniedExec.denial().code());
        assertEquals("warning", deniedExec.denial().tone());

        audit.stop();
        store.stop();
        String auditContent = Files.readString(tempDir.resolve("audit.log"), StandardCharsets.UTF_8);
        assertTrue(auditContent.contains("On cooldown for 4m 12s"));
    }

    @Test
    void evaluatorRunsPerEntryAndBundleScriptsTogetherWithAtomicRollbackAndCombinedDisplay(@TempDir Path tempDir) {
        EntitlementStore store = new EntitlementStore(tempDir);
        store.start();
        RhinoEntitlementEngine rhino = new RhinoEntitlementEngine();
        EntitlementEvaluator evaluator = new EntitlementEvaluator(store, rhino, null, null);

        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        String entryScript = """
            var entry = {
              authorize: function(ctx) {
                if (ctx.action.args.length === 0) {
                  return { ok: false, denial: { message: "Entry requires a home name", code: "ENTRY_ARGS", tone: "warning" } };
                }
                ctx.instance.state["__entry_" + ctx.entry.slotId + "_last"] = ctx.action.args[0];
                return { ok: true };
              },
              display: function(ctx) {
                return [{ type: "sliding_window", id: "entry-win", label: "Home Entry", status: "available", nextRenewalAt: null }];
              }
            };
            """;
        String bundleScript = """
            var bundle = {
              authorize: function(ctx) {
                if (ctx.instance.state.quota < 10) {
                  return { ok: false, denial: { message: "Bundle quota exhausted", code: "BUNDLE_QUOTA", tone: "error" } };
                }
                ctx.instance.state.quota = ctx.instance.state.quota - 10;
                return { ok: true };
              },
              display: function(ctx) {
                return [{ type: "percentage", id: "bundle-quota", label: "Bundle Quota", value: ctx.instance.state.quota }];
              }
            };
            """;

        EntitlementModels.BundleEntrySlot entrySlot = new EntitlementModels.BundleEntrySlot(
            0,
            "slot-home",
            "cmd-home",
            "Home",
            "command",
            "success",
            entryScript,
            "entry-hash-home",
            2,
            Map.of("rootCommands", List.of("home"), "grantPermissionLevel", 2),
            Map.of()
        );

        EntitlementModels.EntitlementRecord inst = sampleBundleInstance(
            "inst-combo",
            uuid,
            100,
            "success",
            null,
            Map.of("quota", 50),
            List.of(entrySlot),
            bundleScript
        );
        store.upsert(inst);

        EntitlementModels.PlayerSnapshot player = new EntitlementModels.PlayerSnapshot(
            uuid, "Steve", "minecraft:overworld", 0, 64, 0, "survival", List.of(), false
        );
        EntitlementModels.WorldSnapshot world = new EntitlementModels.WorldSnapshot(
            1000L, 1000L, true, false, false, false
        );

        // 1. Entry denial blocks execution before bundle runs
        EntitlementModels.ExecutionContext badArgsCtx = new EntitlementModels.ExecutionContext(
            "home", "home", List.of(), 1_765_843_200_000L, player, world, List.of(inst)
        );
        EntitlementEvaluator.EvaluationResult entryDenied = evaluator.evaluateAndExecute(
            badArgsCtx, perm -> new EntitlementEvaluator.DispatchOutcome(1, null)
        );
        assertEquals(EntitlementEvaluator.Status.DENIED, entryDenied.status());
        assertEquals("Entry requires a home name", entryDenied.denial().message());
        assertEquals(50, store.getById("inst-combo").state().get("quota"));

        // 2. Both entry & bundle authorize, but command fails (result=0) -> atomic rollback of both
        EntitlementModels.ExecutionContext validCtx = new EntitlementModels.ExecutionContext(
            "home base", "home", List.of("base"), 1_765_843_200_000L, player, world, List.of(inst)
        );
        EntitlementEvaluator.EvaluationResult failedCmd = evaluator.evaluateAndExecute(
            validCtx, perm -> new EntitlementEvaluator.DispatchOutcome(0, null)
        );
        assertEquals(EntitlementEvaluator.Status.EXECUTED, failedCmd.status());
        assertEquals(50, store.getById("inst-combo").state().get("quota"));
        assertFalse(store.getById("inst-combo").state().containsKey("__entry_slot-home_last"));

        // 3. Command succeeds -> both entry & bundle mutations commit + combined display has 2 widgets
        EntitlementEvaluator.EvaluationResult okCmd = evaluator.evaluateAndExecute(
            validCtx, perm -> new EntitlementEvaluator.DispatchOutcome(1, null)
        );
        assertEquals(EntitlementEvaluator.Status.EXECUTED, okCmd.status());
        assertEquals(40, store.getById("inst-combo").state().get("quota"));
        assertEquals("base", store.getById("inst-combo").state().get("__entry_slot-home_last"));
        EntitlementModels.EntitlementDelta emitted = store.peekOutbox(1).get(0);
        assertNotNull(emitted.displaySnapshot());
        assertEquals(2, emitted.displaySnapshot().size());

        store.stop();
    }

    @Test
    void helperHttpServerAndDeltaPusherRoundTripOverEncryptedV4(@TempDir Path tempDir) throws Exception {
        EntitlementStore store = new EntitlementStore(tempDir);
        store.start();
        RhinoEntitlementEngine rhino = new RhinoEntitlementEngine();
        String secret = "shared-v4-secret-token";

        RegionProvider minimalProvider = new RegionProvider() {
            @Override public List<DimensionInfo> listDimensions() { return List.of(); }
            @Override public List<RegionSummary> listRegions(String dimensionId) { return List.of(); }
            @Override public byte[] readRegionTfgt(String dimensionId, int rx, int rz) { return null; }
            @Override public Map<String, Object> getStatusMetadata() { return Map.of("worldName", "Test"); }
        };

        HelperHttpServer srv = new HelperHttpServer("127.0.0.1", 0, secret, 60, minimalProvider);
        srv.setModVersion("0.4.8");
        srv.setEntitlementHandler(new HelperHttpServer.EntitlementHandler() {
            @Override
            public HelperHttpServer.EntitlementHttpResponse onUpsert(JsonObject payload) {
                JsonObject obj = payload.has("instance")
                    ? payload.getAsJsonObject("instance")
                    : payload.getAsJsonObject("entitlement");
                EntitlementModels.EntitlementRecord rec = EntitlementModels.EntitlementRecord.fromJson(obj);
                store.upsert(rec);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("id", rec.id());
                res.addProperty("version", rec.version());
                return new HelperHttpServer.EntitlementHttpResponse(200, res);
            }

            @Override
            public HelperHttpServer.EntitlementHttpResponse onRevoke(JsonObject payload) {
                boolean ok = store.revoke(payload.get("id").getAsString(), null, null);
                JsonObject res = new JsonObject();
                res.addProperty("ok", ok);
                return new HelperHttpServer.EntitlementHttpResponse(ok ? 200 : 404, res);
            }

            @Override
            public HelperHttpServer.EntitlementHttpResponse onGrant(JsonObject payload) {
                String instId = payload.has("instance_id")
                    ? payload.get("instance_id").getAsString()
                    : payload.get("entitlement_id").getAsString();
                EntitlementStore.GrantResult gr = store.applyGrant(
                    payload.get("grant_id").getAsString(),
                    instId,
                    payload.get("delta").getAsInt(),
                    null
                );
                JsonObject res = new JsonObject();
                res.addProperty("ok", gr.found());
                res.addProperty("duplicate", gr.duplicate());
                if (gr.remainingUses() != null) res.addProperty("remaining_uses", gr.remainingUses());
                return new HelperHttpServer.EntitlementHttpResponse(gr.found() ? 200 : 404, res);
            }

            @Override
            public HelperHttpServer.EntitlementHttpResponse onPullDeltas() {
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                JsonArray arr = new JsonArray();
                for (EntitlementModels.EntitlementDelta d : store.peekOutbox(500)) {
                    arr.add(d.toJson());
                }
                res.add("deltas", arr);
                return new HelperHttpServer.EntitlementHttpResponse(200, res);
            }

            @Override
            public HelperHttpServer.EntitlementHttpResponse onAckDeltas(JsonObject payload) {
                List<String> ids = new ArrayList<>();
                for (JsonElement el : payload.getAsJsonArray("event_ids")) {
                    ids.add(el.getAsString());
                }
                int acked = store.ackOutbox(ids);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("acked_count", acked);
                return new HelperHttpServer.EntitlementHttpResponse(200, res);
            }

            @Override
            public HelperHttpServer.EntitlementHttpResponse onReconcile(JsonObject payload) {
                List<EntitlementModels.EntitlementRecord> list = new ArrayList<>();
                JsonArray arr = payload.has("instances")
                    ? payload.getAsJsonArray("instances")
                    : payload.getAsJsonArray("entitlements");
                for (JsonElement el : arr) {
                    list.add(EntitlementModels.EntitlementRecord.fromJson(el.getAsJsonObject()));
                }
                int count = store.reconcile(list);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("reconciled_count", count);
                return new HelperHttpServer.EntitlementHttpResponse(200, res);
            }

            @Override
            public HelperHttpServer.EntitlementHttpResponse onEvaluateDisplay(JsonObject payload) {
                String uuid = payload.get("player_uuid").getAsString();
                long nowMs = payload.get("now_utc_ms").getAsLong();
                JsonObject displays = new JsonObject();
                for (EntitlementModels.EntitlementRecord inst : store.getActiveInstancesForPlayer(uuid, nowMs)) {
                    JsonArray arr = new JsonArray();
                    for (JsonObject el : rhino.evaluateDisplay(inst, nowMs)) {
                        arr.add(el);
                    }
                    displays.add(inst.id(), arr);
                }
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("evaluated_at_ms", nowMs);
                res.add("displays", displays);
                return new HelperHttpServer.EntitlementHttpResponse(200, res);
            }
        });
        srv.start();

        AtomicReference<String> seenAuthHeader = new AtomicReference<>();
        AtomicInteger webReceivedCount = new AtomicInteger(0);
        HelperCrypto.InMemoryNonceStore webNonceStore = new HelperCrypto.InMemoryNonceStore();
        HttpServer mockWeb = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockWeb.createContext("/api/v1/server/entitlements/deltas", exchange -> {
            seenAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            Map<String, String> flatHeaders = new HashMap<>();
            exchange.getRequestHeaders().forEach((k, v) -> {
                if (!v.isEmpty()) flatHeaders.put(k, v.get(0));
            });
            try {
                HelperCrypto.DecryptedRequest dec = HelperCrypto.decryptRequestEnvelope(
                    secret, "POST", "/api/v1/server/entitlements/deltas", flatHeaders, reqBytes, webNonceStore
                );
                JsonArray deltas = dec.payload().getAsJsonObject().getAsJsonArray("deltas");
                webReceivedCount.addAndGet(deltas.size());
                JsonArray ackIds = new JsonArray();
                for (JsonElement el : deltas) {
                    ackIds.add(el.getAsJsonObject().get("event_id").getAsString());
                }
                JsonObject resPayload = new JsonObject();
                resPayload.addProperty("ok", true);
                resPayload.add("acked_event_ids", ackIds);
                resPayload.addProperty("applied_count", deltas.size());

                HelperCrypto.EncryptedEnvelope encRes = HelperCrypto.encryptResponseEnvelope(
                    secret, 200, "POST", "/api/v1/server/entitlements/deltas",
                    dec.timestamp(), dec.nonce(), resPayload
                );
                encRes.headers().forEach((k, v) -> exchange.getResponseHeaders().set(k, v));
                exchange.sendResponseHeaders(200, encRes.body().length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(encRes.body());
                }
            } catch (Exception err) {
                exchange.sendResponseHeaders(401, -1);
            } finally {
                exchange.close();
            }
        });
        mockWeb.start();

        try {
            String base = "http://127.0.0.1:" + srv.getBoundPort();
            HttpClient client = HttpClient.newHttpClient();

            // 1. /api/v1/version reports protocolVersion 4
            HttpResponse<String> verResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/version"))
                    .header("Authorization", "Bearer " + secret)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, verResp.statusCode());
            assertTrue(verResp.body().contains("\"protocolVersion\":4"));
            assertTrue(verResp.body().contains("\"entitlements\":true"));

            // 2. Encrypted POST /api/v1/entitlements/upsert
            String script = """
                var bundle = {
                  authorize: function(ctx) { return { ok: true }; },
                  display: function(ctx) {
                    return [{ type: "percentage", label: "Quota", value: ctx.instance.state.pct }];
                  }
                };
                """;
            EntitlementModels.EntitlementRecord inst = sampleBundleInstance(
                "inst-http",
                "550e8400-e29b-41d4-a716-446655440000",
                100,
                "success",
                4,
                Map.of("pct", 80),
                List.of(commandSlot(0, "s1", "cmd-tp", "TP", List.of("tp"), 2)),
                script
            );
            JsonObject upsertBody = new JsonObject();
            upsertBody.add("instance", inst.toJson());
            JsonObject upsertRes = sendEncrypted(client, base, secret, "POST", "/api/v1/entitlements/upsert", upsertBody);
            assertTrue(upsertRes.get("ok").getAsBoolean());
            assertEquals("inst-http", upsertRes.get("id").getAsString());

            // 3. Encrypted POST /api/v1/entitlements/display
            JsonObject dispReq = new JsonObject();
            dispReq.addProperty("player_uuid", "550e8400-e29b-41d4-a716-446655440000");
            dispReq.addProperty("now_utc_ms", 1_765_843_200_000L);
            JsonObject dispRes = sendEncrypted(client, base, secret, "POST", "/api/v1/entitlements/display", dispReq);
            assertTrue(dispRes.get("ok").getAsBoolean());
            JsonArray instDisplay = dispRes.getAsJsonObject("displays").getAsJsonArray("inst-http");
            assertEquals(1, instDisplay.size());
            assertEquals(80.0, instDisplay.get(0).getAsJsonObject().get("value").getAsDouble());

            // 4. Encrypted POST /api/v1/entitlements/grants
            JsonObject grantBody = new JsonObject();
            grantBody.addProperty("grant_id", "g-http-1");
            grantBody.addProperty("instance_id", "inst-http");
            grantBody.addProperty("delta", 2);
            JsonObject grantRes = sendEncrypted(client, base, secret, "POST", "/api/v1/entitlements/grants", grantBody);
            assertEquals(6, grantRes.get("remaining_uses").getAsInt());

            // 5. Test EntitlementDeltaPusher pushing v4 delta to mockWeb
            EntitlementModels.TransactionalDiffBuffer buf =
                new EntitlementModels.TransactionalDiffBuffer(store.getById("inst-http"));
            buf.consumeUse(1);
            store.commitExecutionDelta("inst-http", buf, System.currentTimeMillis());
            assertEquals(1, store.outboxSize());

            EntitlementDeltaPusher pusher = new EntitlementDeltaPusher(
                store,
                null,
                () -> "http://127.0.0.1:" + mockWeb.getAddress().getPort(),
                () -> secret,
                () -> true
            );
            EntitlementDeltaPusher.FlushResult flushRes = pusher.flushNowAsync().get();
            assertTrue(flushRes.ok());
            assertEquals(1, flushRes.ackedCount());
            assertEquals(1, webReceivedCount.get());
            assertNull(seenAuthHeader.get());
            assertEquals(0, store.outboxSize());
            pusher.stop();
        } finally {
            mockWeb.stop(0);
            srv.stop();
            store.stop();
        }
    }

    private static JsonObject sendEncrypted(
        HttpClient client,
        String baseUrl,
        String secret,
        String method,
        String pathWithQuery,
        JsonObject payload
    ) throws Exception {
        HelperCrypto.EncryptedEnvelope env = HelperCrypto.encryptRequestEnvelope(secret, method, pathWithQuery, payload);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + pathWithQuery));
        env.headers().forEach(b::header);
        if ("GET".equals(method)) {
            b.GET();
        } else {
            b.POST(HttpRequest.BodyPublishers.ofByteArray(env.body()));
        }
        HttpResponse<byte[]> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, resp.statusCode(), "Expected 200 for " + method + " " + pathWithQuery);
        Map<String, String> flatHeaders = new HashMap<>();
        resp.headers().map().forEach((k, v) -> {
            if (!v.isEmpty()) flatHeaders.put(k, v.get(0));
        });
        JsonElement dec = HelperCrypto.decryptResponseEnvelope(
            secret, resp.statusCode(), method, pathWithQuery, env.timestamp(), env.nonce(), flatHeaders, resp.body()
        );
        return dec.getAsJsonObject();
    }

    private static EntitlementModels.BundleEntrySlot commandSlot(
        int index,
        String slotId,
        String entryId,
        String name,
        List<String> rootCommands,
        Integer grantPermissionLevel
    ) {
        Map<String, Object> meta = new HashMap<>();
        meta.put("rootCommands", rootCommands);
        meta.put("grantPermissionLevel", grantPermissionLevel);
        return new EntitlementModels.BundleEntrySlot(index, slotId, entryId, name, "command", meta, Map.of());
    }

    private static EntitlementModels.BundleEntrySlot noneSlot(
        int index,
        String slotId,
        String entryId,
        String name
    ) {
        return new EntitlementModels.BundleEntrySlot(index, slotId, entryId, name, "none", Map.of("badge", true), Map.of());
    }

    private static EntitlementModels.EntitlementRecord sampleBundleInstance(
        String id,
        String uuid,
        int priority,
        String deductOn,
        Integer remainingUses,
        Map<String, Object> state,
        List<EntitlementModels.BundleEntrySlot> entries,
        String scriptJs
    ) {
        return new EntitlementModels.EntitlementRecord(
            id,
            "bundle-1",
            "Sample Bundle",
            uuid,
            "Steve",
            priority,
            deductOn,
            "Admin",
            "2026-12-21T00:00:00Z",
            null,
            null,
            "Test",
            remainingUses,
            state,
            state,
            entries,
            scriptJs,
            scriptJs != null ? "hash-" + id : null,
            2,
            null,
            1,
            "2026-12-21T00:00:00Z"
        );
    }
}
