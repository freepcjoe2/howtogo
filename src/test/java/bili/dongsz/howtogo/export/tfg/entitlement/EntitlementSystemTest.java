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
 * Comprehensive unit & loopback HTTP integration tests for the TFG Online Protocol v3
 * Entitlement System, byte-accurate HKDF+AES-256-GCM transport, conditions, Rhino sandbox,
 * store/outbox persistence, and delta pusher.
 */
class EntitlementSystemTest {

    private static final String VECTOR_SECRET =
        "tfg-test-shared-secret-512-char-equivalent-for-vector-verification";

    @Test
    void hkdfAndAesGcmMatchExactByteVectorFromSpec() throws Exception {
        byte[] derived = HelperCrypto.deriveEntitlementAesKeyRaw(VECTOR_SECRET);
        assertEquals(32, derived.length);
        assertEquals(
            "149373c692fe93603e88b612fff5143060fe3a2364dc2ed443d0f08227b12d2b",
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
        assertEquals(30, reqEnv.body().length);
        assertEquals(
            "51b815017bfac28d5b5a4e6e7300029b4f0cac9a175f60c25c5f3ebb3622",
            HelperCrypto.bytesToHex(reqEnv.body())
        );
        assertEquals("UbgVAXv6wo1bWk5ucwACm08MrJoXX2DCXF8+uzYi", HelperCrypto.bytesToBase64(reqEnv.body()));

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
            "e2fdb51304747b05f97a9d31285c236e6127c1cb79624ca131cd97",
            HelperCrypto.bytesToHex(resEnv.body())
        );
        assertEquals("4v21EwR0ewX5ep0xKFwjbmEnwct5YkyhMc2X", HelperCrypto.bytesToBase64(resEnv.body()));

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

        // 1. Empty-body GET with X-Auth-Tag succeeds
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

        // 2. Nonce replay within 60s window rejected with 401 NONCE_REPLAY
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

        // 3. AAD mismatch rejected with 401 DECRYPTION_FAILED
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

        // 4. Timestamp skew > 30s rejected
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
    void storePersistsGrantsOutboxAndReconcilesAcrossRestart(@TempDir Path tempDir) {
        EntitlementStore store = new EntitlementStore(tempDir);
        store.start();

        EntitlementModels.EntitlementRecord rec = sampleEntitlement(
            "ent-1", "550e8400-e29b-41d4-a716-446655440000", List.of("tp"), 100, 2, "success", 5, List.of(), null
        );
        store.upsert(rec);

        EntitlementStore.GrantResult g1 = store.applyGrant("grant-1", "ent-1", 3, "2026-12-15T00:00:00Z");
        assertTrue(g1.found());
        assertFalse(g1.duplicate());
        assertEquals(8, g1.remainingUses());

        // Duplicate grant_id is idempotent
        EntitlementStore.GrantResult gDup = store.applyGrant("grant-1", "ent-1", 3, "2026-12-15T00:00:01Z");
        assertTrue(gDup.duplicate());
        assertEquals(8, gDup.remainingUses());

        // Commit execution delta
        EntitlementModels.TransactionalDiffBuffer buf = new EntitlementModels.TransactionalDiffBuffer(store.getById("ent-1"));
        assertTrue(buf.consumeUse(1));
        buf.setCustomData("lastUsedAtMs", 1765843200000L);
        assertFalse(store.commitExecutionDelta("ent-1", buf, 1765843200000L));
        assertEquals(7, store.getById("ent-1").remainingUses());
        assertEquals(1, store.outboxSize());

        store.stop();

        // Reload from disk and verify persistent grant dedup + outbox
        EntitlementStore reloaded = new EntitlementStore(tempDir);
        reloaded.start();
        assertEquals(7, reloaded.getById("ent-1").remainingUses());
        assertEquals(1, reloaded.outboxSize());
        assertTrue(reloaded.applyGrant("grant-1", "ent-1", 3, "2026-12-15T00:00:02Z").duplicate());

        // Reconcile preserves unacked delta effect
        EntitlementModels.EntitlementRecord serverCopy = sampleEntitlement(
            "ent-1", "550e8400-e29b-41d4-a716-446655440000", List.of("tp"), 100, 2, "success", 8, List.of(), null
        );
        reloaded.reconcile(List.of(serverCopy));
        assertEquals(7, reloaded.getById("ent-1").remainingUses());
        reloaded.stop();
    }

    @Test
    void conditionsMetadataIsNotDoubleEvaluatedInJava(@TempDir Path tempDir) {
        EntitlementStore store = new EntitlementStore(tempDir);
        store.start();
        RhinoEntitlementEngine rhino = new RhinoEntitlementEngine();
        EntitlementEvaluator evaluator = new EntitlementEvaluator(store, rhino, null, null);

        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        List<EntitlementModels.EntitlementCondition> metadataConds = List.of(
            cond("{\"type\":\"cooldown\",\"seconds\":10}"),
            cond("{\"type\":\"sliding_window\",\"limit\":2,\"window_seconds\":15}")
        );
        // Compiled script_js matching TFG Online's compiler output (writes cond_cooldown_0 & cond_window_0)
        String compiledScript = """
            function evaluate(ctx) {
              var lastCd = ctx.entitlement.getCustomData("cond_cooldown_0");
              if (typeof lastCd === "number" && ctx.nowUtcMs - lastCd < 10000) {
                return { ok: false, reason: "Cooldown active" };
              }
              ctx.entitlement.setCustomData("cond_cooldown_0", ctx.nowUtcMs);
              return { ok: true };
            }
            """;
        EntitlementModels.EntitlementRecord rec = sampleEntitlement(
            "ent-gamemode", uuid, List.of("gamemode"), 100, 2, "success", 5, metadataConds, compiledScript
        );
        store.upsert(rec);

        EntitlementModels.PlayerSnapshot player = new EntitlementModels.PlayerSnapshot(
            uuid, "Steve", "minecraft:overworld", 0, 64, 0, "survival", List.of(), false
        );
        EntitlementModels.WorldSnapshot world = new EntitlementModels.WorldSnapshot(
            6000L, 6000L, true, false, false, false
        );

        long t0 = 1_765_843_200_000L;
        EntitlementModels.ExecutionContext ctx1 = new EntitlementModels.ExecutionContext(
            "gamemode creative", "gamemode", List.of("creative"), t0, player, world, List.of(rec)
        );
        EntitlementEvaluator.EvaluationResult res1 = evaluator.evaluateAndExecute(
            ctx1,
            perm -> new EntitlementEvaluator.DispatchOutcome(1, null, "ok")
        );
        assertEquals(EntitlementEvaluator.Status.EXECUTED, res1.status());

        EntitlementModels.EntitlementRecord after1 = store.getById("ent-gamemode");
        assertEquals(4, after1.remainingUses());
        assertTrue(after1.customData().containsKey("cond_cooldown_0"));
        assertFalse(after1.customData().containsKey("_tfg_cooldown_last_ms"));
        assertFalse(after1.customData().containsKey("_tfg_window_timestamps"));

        // Immediate second attempt 2s later is rejected by Rhino's cond_cooldown_0 (not double-counted)
        EntitlementModels.ExecutionContext ctx2 = new EntitlementModels.ExecutionContext(
            "gamemode survival", "gamemode", List.of("survival"), t0 + 2_000L, player, world, List.of(after1)
        );
        EntitlementEvaluator.EvaluationResult res2 = evaluator.evaluateAndExecute(
            ctx2,
            perm -> new EntitlementEvaluator.DispatchOutcome(1, null, "ok")
        );
        assertEquals(EntitlementEvaluator.Status.DENIED, res2.status());
        assertEquals(4, store.getById("ent-gamemode").remainingUses());
        store.stop();
    }

    @Test
    void brigadierRequirementBypassEnablesCustomRequiresCommandsWithoutLeakingToOtherCommands() throws Exception {
        record TestSource(UUID uuid, int perm, boolean hasRankFlag) {
            TestSource withPerm(int p) {
                return new TestSource(uuid, p, hasRankFlag);
            }
        }

        UUID playerUuid = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        UUID otherUuid = UUID.fromString("660e8400-e29b-41d4-a716-446655440000");

        CommandDispatcher<TestSource> dispatcher = new CommandDispatcher<>();
        dispatcher.register(
            LiteralArgumentBuilder.<TestSource>literal("home")
                .requires(s -> false) // simulates FTB Essentials / FTB Ranks custom predicate
                .executes(c -> 1)
                .then(LiteralArgumentBuilder.<TestSource>literal("set")
                    .requires(s -> false)
                    .executes(c -> 2))
        );
        dispatcher.register(
            LiteralArgumentBuilder.<TestSource>literal("gamemode")
                .requires(s -> s.perm() >= 2 && s.hasRankFlag())
                .then(RequiredArgumentBuilder.<TestSource, String>argument("mode", StringArgumentType.word())
                    .executes(c -> 1))
        );
        dispatcher.register(
            LiteralArgumentBuilder.<TestSource>literal("secret")
                .requires(s -> false)
                .executes(c -> 1)
        );

        TestSource nonOp = new TestSource(playerUuid, 0, false);
        TestSource otherNonOp = new TestSource(otherUuid, 0, false);

        // Without bypass, both /home and /gamemode (even with perm=2) fail because of custom predicates
        assertFalse(dispatcher.getRoot().getChild("home").canUse(nonOp));
        assertFalse(dispatcher.getRoot().getChild("gamemode").canUse(nonOp.withPerm(2)));

        // Wrap /home and /gamemode subtrees
        Set<CommandNode<?>> homeNodes = BrigadierRequirementBypass.ensureSubtreeWrapped(
            dispatcher.getRoot().getChild("home"), TestSource::uuid
        );
        Set<CommandNode<?>> gamemodeNodes = BrigadierRequirementBypass.ensureSubtreeWrapped(
            dispatcher.getRoot().getChild("gamemode"), TestSource::uuid
        );

        // Inside /home bypass: /home and /home set parse & execute, /secret and other players stay denied
        int homeResult = BrigadierRequirementBypass.runWithBypass(playerUuid, 2, homeNodes, () -> {
            assertEquals(2, BrigadierRequirementBypass.getScopedPermissionLevel(playerUuid));
            assertFalse(dispatcher.getRoot().getChild("secret").canUse(nonOp));
            assertFalse(dispatcher.getRoot().getChild("home").canUse(otherNonOp));
            try {
                ParseResults<TestSource> p1 = dispatcher.parse("home", nonOp.withPerm(2));
                assertNotNull(p1.getContext().getCommand());
                int r1 = dispatcher.execute(p1);
                ParseResults<TestSource> p2 = dispatcher.parse("home set", nonOp.withPerm(2));
                int r2 = dispatcher.execute(p2);
                return r1 + r2;
            } catch (Exception err) {
                throw new RuntimeException(err);
            }
        });
        assertEquals(3, homeResult);
        assertNull(BrigadierRequirementBypass.getScopedPermissionLevel(playerUuid));
        assertFalse(dispatcher.getRoot().getChild("home").canUse(nonOp));

        // Inside /gamemode bypass: /gamemode creative parses & executes
        int gmResult = BrigadierRequirementBypass.runWithBypass(playerUuid, 2, gamemodeNodes, () -> {
            try {
                ParseResults<TestSource> p = dispatcher.parse("gamemode creative", nonOp.withPerm(2));
                return dispatcher.execute(p);
            } catch (Exception err) {
                throw new RuntimeException(err);
            }
        });
        assertEquals(1, gmResult);
        assertFalse(dispatcher.getRoot().getChild("gamemode").canUse(nonOp.withPerm(2)));
    }

    @Test
    void rhinoEngineExecutesScriptsEnforcesSandboxAndBudgets() {
        RhinoEntitlementEngine engine = new RhinoEntitlementEngine(20_000, 50L);
        assertTrue(engine.isAvailable());

        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        EntitlementModels.PlayerSnapshot player = new EntitlementModels.PlayerSnapshot(
            uuid, "Steve", "minecraft:overworld", 10, 64, 20, "survival", List.of("supporter"), false
        );
        EntitlementModels.WorldSnapshot world = new EntitlementModels.WorldSnapshot(
            6000L, 6000L, true, false, false, false
        );

        // 1. Read-your-own-writes + grantPermissionLevel override + script cache
        String script = """
            function evaluate(ctx) {
              if (!ctx.world.isDay || ctx.player.tags.indexOf("supporter") === -1) {
                return { ok: false, reason: "Requires daytime & supporter tag" };
              }
              if (!ctx.entitlement.consumeUse(1)) {
                return { ok: false, reason: "Out of uses" };
              }
              ctx.entitlement.setCustomData("lastCmd", ctx.command);
              if (ctx.entitlement.getCustomData("lastCmd") !== ctx.command) {
                return { ok: false, reason: "Read-your-own-writes failed" };
              }
              return { ok: true, grantPermissionLevel: 3 };
            }
            """;

        EntitlementModels.EntitlementRecord ent = sampleEntitlement(
            "ent-js", uuid, List.of("gamemode"), 100, 2, "success", 3, List.of(), script
        );
        EntitlementModels.ExecutionContext ctx = new EntitlementModels.ExecutionContext(
            "gamemode spectator", "gamemode", List.of("spectator"), 1_765_843_200_000L, player, world, List.of(ent)
        );
        EntitlementModels.TransactionalDiffBuffer buf = new EntitlementModels.TransactionalDiffBuffer(ent);

        EntitlementModels.ScriptEvaluationResult res = engine.evaluate(ent, ctx, buf);
        assertTrue(res.ok());
        assertTrue(res.hasGrantPermissionLevelOverride());
        assertEquals(3, res.grantPermissionLevel());
        assertEquals(2, buf.getRemainingUses());
        assertEquals("gamemode spectator", buf.getCustomData("lastCmd"));
        assertEquals(1, engine.getCachedScriptCount());

        // 2. ClassShutter / stripped globals blocks Java reflection
        String escapeScript = """
            function evaluate(ctx) {
              var cls = java.lang.Runtime.getRuntime();
              return { ok: true };
            }
            """;
        EntitlementModels.EntitlementRecord escapeEnt = sampleEntitlement(
            "ent-escape", uuid, List.of("gamemode"), 100, 2, "success", null, List.of(), escapeScript
        );
        EntitlementModels.ScriptEvaluationResult escapeRes =
            engine.evaluate(escapeEnt, ctx, new EntitlementModels.TransactionalDiffBuffer(escapeEnt));
        assertFalse(escapeRes.ok());

        // 3. Infinite loop (even wrapped in try/catch) is aborted by instruction budget
        String loopScript = """
            function evaluate(ctx) {
              try {
                while (true) {}
              } catch (e) {
                return { ok: true };
              }
              return { ok: true };
            }
            """;
        EntitlementModels.EntitlementRecord loopEnt = sampleEntitlement(
            "ent-loop", uuid, List.of("gamemode"), 100, 2, "success", null, List.of(), loopScript
        );
        EntitlementModels.ScriptEvaluationResult loopRes =
            engine.evaluate(loopEnt, ctx, new EntitlementModels.TransactionalDiffBuffer(loopEnt));
        assertFalse(loopRes.ok());
        assertNotNull(loopRes.reason());
        assertTrue(loopRes.reason().contains("budget"));
    }

    @Test
    void evaluatorHandlesPriorityFallthroughRollbackAndDeductOn(@TempDir Path tempDir) throws Exception {
        EntitlementStore store = new EntitlementStore(tempDir);
        store.start();
        EntitlementAuditLogger audit = new EntitlementAuditLogger(tempDir.resolve("audit.log"), null);
        RhinoEntitlementEngine rhino = new RhinoEntitlementEngine();
        EntitlementEvaluator evaluator = new EntitlementEvaluator(store, rhino, null, audit);

        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        // Higher priority entitlement fails script, lower priority succeeds
        EntitlementModels.EntitlementRecord high = sampleEntitlement(
            "ent-high", uuid, List.of("tp"), 200, 2, "success", 5, List.of(),
            "function evaluate(ctx) { ctx.entitlement.consumeUse(1); return { ok: false, reason: 'SECRET_AUDIT_REASON' }; }"
        );
        EntitlementModels.EntitlementRecord low = sampleEntitlement(
            "ent-low", uuid, List.of("tp"), 100, 2, "success", 2, List.of(), null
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

        // Failed command execution (result == 0) under deduct_on = "success" rolls back low's usage!
        EntitlementEvaluator.EvaluationResult failedExec = evaluator.evaluateAndExecute(
            ctx,
            perm -> new EntitlementEvaluator.DispatchOutcome(0, null)
        );
        assertEquals(EntitlementEvaluator.Status.EXECUTED, failedExec.status());
        assertEquals("ent-low", failedExec.matchedEntitlementId());
        assertEquals(5, store.getById("ent-high").remainingUses());
        assertEquals(2, store.getById("ent-low").remainingUses());

        // Successful command execution (result == 1) deducts 1 use from ent-low
        EntitlementEvaluator.EvaluationResult okExec = evaluator.evaluateAndExecute(
            ctx,
            perm -> new EntitlementEvaluator.DispatchOutcome(1, null)
        );
        assertEquals(EntitlementEvaluator.Status.EXECUTED, okExec.status());
        assertEquals(1, store.getById("ent-low").remainingUses());
        assertEquals(1, store.outboxSize());

        audit.stop();
        store.stop();
        String auditContent = Files.readString(tempDir.resolve("audit.log"), StandardCharsets.UTF_8);
        assertTrue(auditContent.contains("SECRET_AUDIT_REASON"));
    }

    @Test
    void helperHttpServerAndDeltaPusherRoundTripOverEncryptedV3(@TempDir Path tempDir) throws Exception {
        EntitlementStore store = new EntitlementStore(tempDir);
        store.start();
        String secret = "shared-v3-secret-token";

        RegionProvider minimalProvider = new RegionProvider() {
            @Override public List<DimensionInfo> listDimensions() { return List.of(); }
            @Override public List<RegionSummary> listRegions(String dimensionId) { return List.of(); }
            @Override public byte[] readRegionTfgt(String dimensionId, int rx, int rz) { return null; }
            @Override public Map<String, Object> getStatusMetadata() { return Map.of("worldName", "Test"); }
        };

        HelperHttpServer srv = new HelperHttpServer("127.0.0.1", 0, secret, 60, minimalProvider);
        srv.setModVersion("0.4.6");
        srv.setEntitlementHandler(new HelperHttpServer.EntitlementHandler() {
            @Override
            public HelperHttpServer.EntitlementHttpResponse onUpsert(JsonObject payload) {
                EntitlementModels.EntitlementRecord rec =
                    EntitlementModels.EntitlementRecord.fromJson(payload.getAsJsonObject("entitlement"));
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
                EntitlementStore.GrantResult gr = store.applyGrant(
                    payload.get("grant_id").getAsString(),
                    payload.get("entitlement_id").getAsString(),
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
                for (JsonElement el : payload.getAsJsonArray("entitlements")) {
                    list.add(EntitlementModels.EntitlementRecord.fromJson(el.getAsJsonObject()));
                }
                int count = store.reconcile(list);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("reconciled_count", count);
                return new HelperHttpServer.EntitlementHttpResponse(200, res);
            }
        });
        srv.start();

        // Mock TFG Online inbound endpoint for EntitlementDeltaPusher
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

            // 1. /api/v1/version reports protocolVersion 3 & capabilities
            HttpResponse<String> verResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/version"))
                    .header("Authorization", "Bearer " + secret)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, verResp.statusCode());
            assertTrue(verResp.body().contains("\"protocolVersion\":3"));
            assertTrue(verResp.body().contains("\"entitlements\":true"));
            assertTrue(verResp.body().contains("\"encryptedTransport\":true"));

            // 2. Bearer header on v3 endpoint is rejected with 401
            HttpResponse<String> bearerRejected = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/entitlements/deltas"))
                    .header("Authorization", "Bearer " + secret)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, bearerRejected.statusCode());
            assertTrue(bearerRejected.body().contains("BEARER_NOT_ALLOWED"));

            // 3. Encrypted POST /api/v1/entitlements/upsert
            EntitlementModels.EntitlementRecord ent = sampleEntitlement(
                "ent-http", "550e8400-e29b-41d4-a716-446655440000", List.of("tp"), 100, 2, "success", 4, List.of(), null
            );
            JsonObject upsertBody = new JsonObject();
            upsertBody.add("entitlement", ent.toJson());
            JsonObject upsertRes = sendEncrypted(client, base, secret, "POST", "/api/v1/entitlements/upsert", upsertBody);
            assertTrue(upsertRes.get("ok").getAsBoolean());
            assertEquals("ent-http", upsertRes.get("id").getAsString());

            // 4. Encrypted POST /api/v1/entitlements/grants
            JsonObject grantBody = new JsonObject();
            grantBody.addProperty("grant_id", "g-http-1");
            grantBody.addProperty("entitlement_id", "ent-http");
            grantBody.addProperty("delta", 2);
            JsonObject grantRes = sendEncrypted(client, base, secret, "POST", "/api/v1/entitlements/grants", grantBody);
            assertEquals(6, grantRes.get("remaining_uses").getAsInt());

            // 5. Commit local delta -> pull via GET /deltas -> ack via POST /deltas/ack
            EntitlementModels.TransactionalDiffBuffer buf =
                new EntitlementModels.TransactionalDiffBuffer(store.getById("ent-http"));
            buf.consumeUse(1);
            store.commitExecutionDelta("ent-http", buf, System.currentTimeMillis());

            JsonObject pullRes = sendEncrypted(client, base, secret, "GET", "/api/v1/entitlements/deltas", null);
            assertEquals(1, pullRes.getAsJsonArray("deltas").size());
            String evId = pullRes.getAsJsonArray("deltas").get(0).getAsJsonObject().get("event_id").getAsString();

            JsonObject ackBody = new JsonObject();
            JsonArray ackIds = new JsonArray();
            ackIds.add(evId);
            ackBody.add("event_ids", ackIds);
            JsonObject ackRes = sendEncrypted(client, base, secret, "POST", "/api/v1/entitlements/deltas/ack", ackBody);
            assertEquals(1, ackRes.get("acked_count").getAsInt());
            assertEquals(0, store.outboxSize());

            // 6. Test EntitlementDeltaPusher pushing to mockWeb
            EntitlementModels.TransactionalDiffBuffer buf2 =
                new EntitlementModels.TransactionalDiffBuffer(store.getById("ent-http"));
            buf2.consumeUse(1);
            store.commitExecutionDelta("ent-http", buf2, System.currentTimeMillis());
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
            secret, resp.statusCode(), method, pathWithQuery,
            env.timestamp(), env.nonce(), flatHeaders, resp.body()
        );
        return dec.getAsJsonObject();
    }

    private static EntitlementModels.EntitlementCondition cond(String json) {
        return EntitlementModels.EntitlementCondition.fromJson(JsonParser.parseString(json).getAsJsonObject());
    }

    private static EntitlementModels.EntitlementRecord sampleEntitlement(
        String id,
        String uuid,
        List<String> roots,
        int priority,
        Integer permLevel,
        String deductOn,
        Integer remainingUses,
        List<EntitlementModels.EntitlementCondition> conditions,
        String scriptJs
    ) {
        return new EntitlementModels.EntitlementRecord(
            id,
            uuid,
            "Steve",
            roots,
            priority,
            permLevel,
            deductOn,
            "Admin",
            "2026-12-15T00:00:00Z",
            null,
            null,
            "Test",
            remainingUses,
            conditions,
            scriptJs,
            null,
            1,
            Map.of(),
            null,
            1,
            "2026-12-15T00:00:00Z"
        );
    }
}
