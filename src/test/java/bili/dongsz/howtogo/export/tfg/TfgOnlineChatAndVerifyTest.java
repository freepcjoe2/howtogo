package bili.dongsz.howtogo.export.tfg;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java unit and loopback HTTP integration tests for TFG Online IGN verification
 * ({@code /ign-verify}) and two-way live server chat bridging.
 */
class TfgOnlineChatAndVerifyTest {

    @Test
    void formatAndSanitizationMatchSpec() {
        assertEquals("Hello world!", TfgChatFormat.sanitizeChatContent("  \u00a7bHello\u00a7r\n\tworld!\u0000  "));
        assertEquals("Plain text", TfgChatFormat.sanitizeChatContent("\u00a7x\u00a7lPlain\u00a7 text"));
        assertEquals("Steve", TfgChatFormat.sanitizeIgn("\u00a7bSteve\r\n"));

        // Hover lines: full
        String[] full = TfgChatFormat.buildHoverLines("AliceTFG", "Alice Ferrous", "alice@example.com");
        assertArrayEquals(
            new String[]{"AliceTFG", "Alice Ferrous (alice@example.com)", "Sent via TFG Online"},
            full
        );

        // Hover lines: missing email -> no empty ()
        String[] noEmail = TfgChatFormat.buildHoverLines("AliceTFG", "Alice Ferrous", null);
        assertArrayEquals(
            new String[]{"AliceTFG", "Alice Ferrous", "Sent via TFG Online"},
            noEmail
        );
        String[] blankEmail = TfgChatFormat.buildHoverLines("AliceTFG", "Alice Ferrous", "   ");
        assertArrayEquals(
            new String[]{"AliceTFG", "Alice Ferrous", "Sent via TFG Online"},
            blankEmail
        );

        // Hover lines: missing displayName -> falls back to IGN
        String[] noName = TfgChatFormat.buildHoverLines("AliceTFG", null, "alice@example.com");
        assertArrayEquals(
            new String[]{"AliceTFG", "AliceTFG (alice@example.com)", "Sent via TFG Online"},
            noName
        );
        String[] neither = TfgChatFormat.buildHoverLines("AliceTFG", "", "");
        assertArrayEquals(
            new String[]{"AliceTFG", "AliceTFG", "Sent via TFG Online"},
            neither
        );

        // Verification code normalization & validation
        assertEquals("internet tale outcome", TfgChatFormat.normalizeVerificationCode("  Internet   TALE\tOutcome "));
        assertTrue(TfgChatFormat.isValidThreeWordCode("  Internet   tale   outcome  "));
        assertFalse(TfgChatFormat.isValidThreeWordCode("only two"));
        assertFalse(TfgChatFormat.isValidThreeWordCode("one two three four"));
        assertFalse(TfgChatFormat.isValidThreeWordCode("bad1 word here"));
        assertFalse(TfgChatFormat.isValidThreeWordCode(""));
    }

    @Test
    void deduplicatorBoundsSizeAndExpiresByTtl() {
        TfgChatModels.WebChatDeduplicator dedup = new TfgChatModels.WebChatDeduplicator(3, 10_000L);

        assertTrue(dedup.tryMarkDelivered("id-1", 1_000L));
        assertFalse(dedup.tryMarkDelivered("id-1", 2_000L));
        assertFalse(dedup.tryMarkDelivered("   ", 2_000L));
        assertTrue(dedup.tryMarkDelivered("id-2", 2_000L));
        assertTrue(dedup.tryMarkDelivered("id-3", 3_000L));
        assertEquals(3, dedup.size());

        // Inserting 4th evicts oldest (id-1)
        assertTrue(dedup.tryMarkDelivered("id-4", 4_000L));
        assertEquals(3, dedup.size());
        assertTrue(dedup.tryMarkDelivered("id-1", 5_000L));

        // After TTL expires, old IDs are pruned and accepted again
        assertTrue(dedup.tryMarkDelivered("id-4", 20_000L));
        assertEquals(1, dedup.size());
    }

    @Test
    void webChatComponentRendersExactAquaUsernameAndThreeLineHoverCard() throws Exception {
        TfgChatModels.WebChatMessage msg = new TfgChatModels.WebChatMessage(
            "550e8400-e29b-41d4-a716-446655440000",
            42L,
            "AliceTFG",
            "Alice Ferrous",
            "alice@example.com",
            "AliceTFG\nAlice Ferrous (alice@example.com)\nSent via TFG Online",
            "\u00a7cHeading to Eastgate Ironworks now!\n你好 \"world\"",
            "2026-12-15 02:46:00"
        );

        Object rendered = Class.forName("bili.dongsz.howtogo.export.tfg.TfgOnlineBridge")
            .getMethod("buildWebChatComponent", TfgChatModels.WebChatMessage.class)
            .invoke(null, msg);
        assertNotNull(rendered);
        String visible = (String) rendered.getClass().getMethod("getString").invoke(rendered);
        assertEquals("<AliceTFG> Heading to Eastgate Ironworks now! 你好 \"world\"", visible);

        @SuppressWarnings("unchecked")
        List<Object> siblings = (List<Object>) rendered.getClass().getMethod("getSiblings").invoke(rendered);
        assertEquals(4, siblings.size());

        // "<" plain default
        assertEquals("<", siblings.get(0).getClass().getMethod("getString").invoke(siblings.get(0)));
        Object openStyle = siblings.get(0).getClass().getMethod("getStyle").invoke(siblings.get(0));
        assertNull(openStyle.getClass().getMethod("getColor").invoke(openStyle));
        assertNull(openStyle.getClass().getMethod("getHoverEvent").invoke(openStyle));

        // "AliceTFG" AQUA (#55FFFF) + 3-line HoverEvent.Action.SHOW_TEXT
        Object ignPart = siblings.get(1);
        assertEquals("AliceTFG", ignPart.getClass().getMethod("getString").invoke(ignPart));
        Object ignStyle = ignPart.getClass().getMethod("getStyle").invoke(ignPart);
        Object ignColor = ignStyle.getClass().getMethod("getColor").invoke(ignStyle);
        assertNotNull(ignColor);
        assertEquals(0x55FFFF, ignColor.getClass().getMethod("getValue").invoke(ignColor));

        Object hover = ignStyle.getClass().getMethod("getHoverEvent").invoke(ignStyle);
        assertNotNull(hover);
        Object action = hover.getClass().getMethod("getAction").invoke(hover);
        assertEquals("show_text", action.getClass().getMethod("getName").invoke(action));
        Object tooltip = hover.getClass().getMethod("getValue", action.getClass()).invoke(hover, action);
        assertNotNull(tooltip);
        assertEquals(
            "AliceTFG\nAlice Ferrous (alice@example.com)\nSent via TFG Online",
            tooltip.getClass().getMethod("getString").invoke(tooltip)
        );

        // "> " and message plain default without hover
        assertEquals("> ", siblings.get(2).getClass().getMethod("getString").invoke(siblings.get(2)));
        assertEquals(
            "Heading to Eastgate Ironworks now! 你好 \"world\"",
            siblings.get(3).getClass().getMethod("getString").invoke(siblings.get(3))
        );
        Object msgStyle = siblings.get(3).getClass().getMethod("getStyle").invoke(siblings.get(3));
        assertNull(msgStyle.getClass().getMethod("getColor").invoke(msgStyle));
        assertNull(msgStyle.getClass().getMethod("getHoverEvent").invoke(msgStyle));
    }

    @Test
    void helperHttpServerHandlesInboundChatSendWithAuthValidationAndLimits() throws Exception {
        RegionProvider minimalProvider = new RegionProvider() {
            @Override public List<DimensionInfo> listDimensions() { return List.of(); }
            @Override public List<RegionSummary> listRegions(String dimensionId) { return List.of(); }
            @Override public byte[] readRegionTfgt(String dimensionId, int rx, int rz) { return null; }
            @Override public Map<String, Object> getStatusMetadata() { return Map.of("worldName", "Test"); }
        };

        List<TfgChatModels.WebChatMessage> received = new CopyOnWriteArrayList<>();
        HelperHttpServer srv = new HelperHttpServer("127.0.0.1", 0, "super-secret-token", 60, minimalProvider);
        srv.setInboundChatHandler(received::add);
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getBoundPort();
            HttpClient client = HttpClient.newHttpClient();

            // 1. /health reports chatBridge capability
            HttpResponse<String> health = client.send(
                HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, health.statusCode());
            assertTrue(health.body().contains("\"chatBridge\":true"));

            // 2. Method enforcement: GET /api/v1/chat/send -> 405; POST /api/v1/dimensions -> 405
            HttpResponse<String> getChat = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer super-secret-token")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(405, getChat.statusCode());

            HttpResponse<String> postDims = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/dimensions"))
                    .header("Authorization", "Bearer super-secret-token")
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(405, postDims.statusCode());

            // 3. Auth enforcement: missing or wrong Bearer token -> 401
            String validBody = """
                {
                  "id": "550e8400-e29b-41d4-a716-446655440000",
                  "seq": 42,
                  "senderIgn": "AliceTFG",
                  "senderDisplayName": "Alice Ferrous",
                  "senderEmail": "alice@example.com",
                  "hoverText": "AliceTFG\\nAlice Ferrous (alice@example.com)\\nSent via TFG Online",
                  "content": "Heading to Eastgate Ironworks now! — 测试",
                  "createdAt": "2026-12-15 02:46:00"
                }
                """;
            HttpResponse<String> unauth = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(validBody, StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, unauth.statusCode());

            HttpResponse<String> wrongAuth = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer wrong-token")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(validBody, StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, wrongAuth.statusCode());

            // 4. Valid POST -> 200 OK {"ok":true,"delivered":1} and UTF-8 message delivered
            HttpResponse<String> okResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer super-secret-token")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(validBody, StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, okResp.statusCode());
            assertEquals("{\"ok\":true,\"delivered\":1}", okResp.body());
            assertEquals(1, received.size());
            assertEquals("550e8400-e29b-41d4-a716-446655440000", received.get(0).id());
            assertEquals(42L, received.get(0).seq());
            assertEquals("AliceTFG", received.get(0).senderIgn());
            assertEquals("Alice Ferrous", received.get(0).senderDisplayName());
            assertEquals("alice@example.com", received.get(0).senderEmail());
            assertEquals("Heading to Eastgate Ironworks now! — 测试", received.get(0).content());

            // 5. Malformed JSON & missing required fields -> 400
            HttpResponse<String> badJson = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer super-secret-token")
                    .POST(HttpRequest.BodyPublishers.ofString("{not-json"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(400, badJson.statusCode());

            HttpResponse<String> missingFields = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer super-secret-token")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"1\",\"senderIgn\":\"Alice\"}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(400, missingFields.statusCode());

            // 6. Oversized payload (> MAX_CHAT_BODY_BYTES) -> 413
            String oversized = "{\"id\":\"big\",\"senderIgn\":\"Alice\",\"content\":\""
                + "a".repeat(HelperHttpServer.MAX_CHAT_BODY_BYTES + 1024) + "\"}";
            HttpResponse<String> tooLarge = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer super-secret-token")
                    .POST(HttpRequest.BodyPublishers.ofString(oversized, StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(413, tooLarge.statusCode());

            // 7. Disabled handler -> 503 and /health reports chatBridge:false
            srv.setInboundChatHandler(null);
            HttpResponse<String> disabled = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer super-secret-token")
                    .POST(HttpRequest.BodyPublishers.ofString(validBody, StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(503, disabled.statusCode());

            HttpResponse<String> healthOff = client.send(
                HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertTrue(healthOff.body().contains("\"chatBridge\":false"));
        } finally {
            srv.stop();
        }
    }

    @Test
    void outboundClientAndBridgeEngineHandleIgnVerifyIngestOutboxAndDeduplication() throws Exception {
        String expectedAuth = "Bearer helper-secret-123";
        AtomicReference<String> lastVerifyAuth = new AtomicReference<>();
        AtomicReference<String> lastVerifyBody = new AtomicReference<>();
        List<String> ingestedBodies = Collections.synchronizedList(new ArrayList<>());
        List<String> ackedBodies = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch ingestLatch = new CountDownLatch(1);

        HttpServer mockWeb = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockWeb.createContext("/api/v1/server/ign-verify", ex -> {
            lastVerifyAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastVerifyBody.set(reqBody);

            String resp;
            int status;
            if (reqBody.contains("\"code\":\"internet tale outcome\"")) {
                status = 200;
                resp = """
                    {"ok":true,"verified":true,"userId":"u-1","displayName":"Alice Ferrous",
                     "minecraftUsername":"AliceTFG","minecraftUuid":"069a79f4-44e9-4726-a5be-fca90e38aaf5",
                     "verifiedAt":"2026-12-15 02:45:00"}
                    """;
            } else if (reqBody.contains("\"code\":\"wrong ign code\"")) {
                status = 403;
                resp = "{\"error\":{\"code\":\"IGN_MISMATCH\",\"message\":\"This code belongs to IGN \\\"Alice\\\", not \\\"Bob\\\".\"}}";
            } else if (reqBody.contains("\"code\":\"expired old code\"")) {
                status = 410;
                resp = "{\"error\":{\"code\":\"CODE_EXPIRED\",\"message\":\"Verification code has expired.\"}}";
            } else if (reqBody.contains("\"code\":\"used missing code\"")) {
                status = 404;
                resp = "{\"error\":{\"code\":\"CODE_NOT_FOUND\",\"message\":\"Code not found.\"}}";
            } else if (reqBody.contains("\"code\":\"taken ign code\"")) {
                status = 409;
                resp = "{\"error\":{\"code\":\"IGN_ALREADY_VERIFIED\",\"message\":\"Already verified by another account.\"}}";
            } else {
                status = 400;
                resp = "{\"error\":{\"code\":\"INVALID_CODE_FORMAT\",\"message\":\"Must be 3 words\"}}";
            }
            sendMockJson(ex, status, resp);
        });

        mockWeb.createContext("/api/v1/server/chat/ingest", ex -> {
            assertEquals(expectedAuth, ex.getRequestHeaders().getFirst("Authorization"));
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            ingestedBodies.add(reqBody);
            ingestLatch.countDown();
            sendMockJson(ex, 200, "{\"ok\":true,\"inserted\":1,\"skipped\":0}");
        });

        mockWeb.createContext("/api/v1/server/chat/outbox", ex -> {
            assertEquals(expectedAuth, ex.getRequestHeaders().getFirst("Authorization"));
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                String outboxResp = """
                    {
                      "ok": true,
                      "messages": [
                        {
                          "id": "msg-already-pushed",
                          "seq": 10,
                          "senderIgn": "AliceTFG",
                          "senderDisplayName": "Alice Ferrous",
                          "senderEmail": "alice@example.com",
                          "hoverText": "AliceTFG\\nAlice Ferrous (alice@example.com)\\nSent via TFG Online",
                          "content": "Already delivered via push!",
                          "createdAt": "2026-12-15 02:46:00"
                        },
                        {
                          "id": "msg-outbox-only",
                          "seq": 11,
                          "senderIgn": "BobTFG",
                          "senderDisplayName": "Bob Builder",
                          "senderEmail": null,
                          "hoverText": "BobTFG\\nBob Builder\\nSent via TFG Online",
                          "content": "Delivered via outbox fallback!",
                          "createdAt": "2026-12-15 02:46:05"
                        }
                      ]
                    }
                    """;
                sendMockJson(ex, 200, outboxResp);
            } else if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                ackedBodies.add(reqBody);
                sendMockJson(ex, 200, "{\"ok\":true,\"acknowledged\":2}");
            } else {
                sendMockJson(ex, 405, "{\"error\":{\"code\":\"METHOD_NOT_ALLOWED\",\"message\":\"Use GET or POST\"}}");
            }
        });

        mockWeb.start();
        try {
            String baseUrl = "http://127.0.0.1:" + mockWeb.getAddress().getPort() + "/";
            TfgOnlineClient client = new TfgOnlineClient(baseUrl, "helper-secret-123");
            assertEquals("http://127.0.0.1:" + mockWeb.getAddress().getPort(), client.getBaseUrl());

            // 1. IGN Verify: Happy Path
            TfgOnlineClient.IgnVerifyResult ok = client.verifyIgn(
                "internet tale outcome", "AliceTFG", "069a79f4-44e9-4726-a5be-fca90e38aaf5");
            assertTrue(ok.ok());
            assertEquals(200, ok.httpStatus());
            assertEquals("Alice Ferrous", ok.displayName());
            assertEquals("AliceTFG", ok.minecraftUsername());
            assertEquals(expectedAuth, lastVerifyAuth.get());
            assertTrue(lastVerifyBody.get().contains("\"code\":\"internet tale outcome\""));
            assertTrue(lastVerifyBody.get().contains("\"minecraftUsername\":\"AliceTFG\""));
            assertTrue(lastVerifyBody.get().contains("\"minecraftUuid\":\"069a79f4-44e9-4726-a5be-fca90e38aaf5\""));

            // 2. IGN Verify: Error mapping (403, 410, 404, 409, 400, networkError)
            TfgOnlineClient.IgnVerifyResult mismatch = client.verifyIgn("wrong ign code", "Bob", null);
            assertFalse(mismatch.ok());
            assertEquals(403, mismatch.httpStatus());
            assertTrue(TfgChatFormat.formatIgnVerifyError(mismatch).contains("Alice"));

            TfgOnlineClient.IgnVerifyResult expired = client.verifyIgn("expired old code", "AliceTFG", null);
            assertEquals(410, expired.httpStatus());
            assertTrue(TfgChatFormat.formatIgnVerifyError(expired).toLowerCase().contains("expired"));

            TfgOnlineClient.IgnVerifyResult notFound = client.verifyIgn("used missing code", "AliceTFG", null);
            assertEquals(404, notFound.httpStatus());
            assertTrue(TfgChatFormat.formatIgnVerifyError(notFound).toLowerCase().contains("invalid"));

            TfgOnlineClient.IgnVerifyResult conflict = client.verifyIgn("taken ign code", "AliceTFG", null);
            assertEquals(409, conflict.httpStatus());
            assertTrue(TfgChatFormat.formatIgnVerifyError(conflict).contains("Already verified"));

            TfgOnlineClient.IgnVerifyResult badFormat = client.verifyIgn("bad", "AliceTFG", null);
            assertEquals(400, badFormat.httpStatus());
            assertTrue(TfgChatFormat.formatIgnVerifyError(badFormat).contains("/ign-verify"));

            assertTrue(
                TfgChatFormat.formatIgnVerifyError(TfgOnlineClient.IgnVerifyResult.networkError("timeout"))
                    .toLowerCase().contains("temporarily unavailable")
            );

            // 3. Bridge Engine: Outbound micro-batch ingest + Push/Outbox deduplication
            List<TfgChatModels.WebChatMessage> deliveredToGame = new CopyOnWriteArrayList<>();
            TfgChatBridgeEngine engine = new TfgChatBridgeEngine(
                client,
                0, // manually trigger pollOutboxOnceSafe for deterministic test
                deliveredToGame::add,
                msg -> {},
                (msg, err) -> fail("Unexpected bridge warning: " + msg, err)
            );
            engine.start();
            try {
                // Outbound MC -> Web (including quotes, backslashes, and CJK UTF-8)
                engine.enqueueOutbound(new TfgChatModels.ChatIngestItem(
                    "ext-uuid-1", "chat", "Steve", "069a79f4-44e9-4726-a5be-fca90e38aaf5",
                    "Anyone have kaolin clay? \"yes\" \\ 中文", "2026-12-15T02:45:10Z"
                ));
                assertTrue(ingestLatch.await(5, TimeUnit.SECONDS), "Ingest batch should flush within 5s");
                assertEquals(1, ingestedBodies.size());
                String batchJson = ingestedBodies.get(0);
                assertTrue(batchJson.contains("\"externalId\":\"ext-uuid-1\""));
                assertTrue(batchJson.contains("\"kind\":\"chat\""));
                assertTrue(batchJson.contains("\"senderIgn\":\"Steve\""));
                assertTrue(batchJson.contains("Anyone have kaolin clay? \\\"yes\\\" \\\\ 中文"));

                // Simulate direct push arriving FIRST for msg-already-pushed
                assertTrue(engine.handleInboundMessage(new TfgChatModels.WebChatMessage(
                    "msg-already-pushed", 10L, "AliceTFG", "Alice Ferrous", "alice@example.com",
                    null, "Already delivered via push!", "2026-12-15 02:46:00"
                )));
                assertEquals(1, deliveredToGame.size());

                // Now run fallback outbox poll containing BOTH msg-already-pushed and msg-outbox-only
                engine.pollOutboxOnceSafe();

                // Only msg-outbox-only should be newly broadcast; total = 2 (no duplicate!)
                assertEquals(2, deliveredToGame.size());
                assertEquals("msg-already-pushed", deliveredToGame.get(0).id());
                assertEquals("msg-outbox-only", deliveredToGame.get(1).id());

                // BOTH IDs must be acknowledged so D1 pending queue is cleared
                assertEquals(1, ackedBodies.size());
                assertTrue(ackedBodies.get(0).contains("\"msg-already-pushed\""));
                assertTrue(ackedBodies.get(0).contains("\"msg-outbox-only\""));
            } finally {
                engine.stop();
            }
        } finally {
            mockWeb.stop(0);
        }
    }

    @Test
    void versionAndHealthEndpointsReportProtocolV2AndCapabilities() throws Exception {
        RegionProvider provider = minimalProvider();
        HelperHttpServer srv = new HelperHttpServer("127.0.0.1", 0, "v2-secret", 60, provider);
        srv.setModVersion("0.4.4");
        srv.setInboundChatHandler(msg -> true);
        srv.setChatEventBuffer(new TfgChatEventBuffer(64, null));
        srv.setIgnVerifyStore(new TfgIgnVerifyStore());
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getBoundPort();
            HttpClient client = HttpClient.newHttpClient();

            // 1. GET /api/v1/version requires Bearer auth
            HttpResponse<String> unauth = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/version")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, unauth.statusCode());

            // 2. GET /api/v1/version returns Protocol v2 metadata & capabilities
            HttpResponse<String> verResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/version"))
                    .header("Authorization", "Bearer v2-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, verResp.statusCode());
            String verBody = verResp.body();
            assertTrue(verBody.contains("\"ok\":true"));
            assertTrue(verBody.contains("\"server\":\"howtogo\""));
            assertTrue(verBody.contains("\"modVersion\":\"0.4.4\""));
            assertTrue(verBody.contains("\"protocolVersion\":4"));
            assertTrue(verBody.contains("\"minClientProtocolVersion\":2"));
            assertTrue(verBody.contains("\"terrain\":true"));
            assertTrue(verBody.contains("\"roadmap\":true"));
            assertTrue(verBody.contains("\"adminMap\":true"));
            assertTrue(verBody.contains("\"chatBridge\":true"));
            assertTrue(verBody.contains("\"chatPull\":true"));
            assertTrue(verBody.contains("\"ignVerifyPull\":true"));

            // 3. HEAD /api/v1/version succeeds with Content-Length
            HttpResponse<Void> headVer = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/version"))
                    .header("Authorization", "Bearer v2-secret")
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build(),
                HttpResponse.BodyHandlers.discarding()
            );
            assertEquals(200, headVer.statusCode());
            assertTrue(headVer.headers().firstValueAsLong("Content-Length").orElse(0L) > 0L);

            // 4. Public GET /health also exposes protocolVersion, modVersion, chatPull, ignVerifyPull
            HttpResponse<String> healthResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, healthResp.statusCode());
            String healthBody = healthResp.body();
            assertTrue(healthBody.contains("\"protocolVersion\":4"));
            assertTrue(healthBody.contains("\"modVersion\":\"0.4.4\""));
            assertTrue(healthBody.contains("\"chatBridge\":true"));
            assertTrue(healthBody.contains("\"chatPull\":true"));
            assertTrue(healthBody.contains("\"ignVerifyPull\":true"));

            // 5. Disabling pull handlers flips capabilities to false
            srv.setChatEventBuffer(null);
            srv.setIgnVerifyStore(null);
            HttpResponse<String> verOffResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/version"))
                    .header("Authorization", "Bearer v2-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertTrue(verOffResp.body().contains("\"chatPull\":false"));
            assertTrue(verOffResp.body().contains("\"ignVerifyPull\":false"));
        } finally {
            srv.stop();
        }
    }

    @Test
    void chatEventsPullSupportsPaginationEtag304PersistenceEvictionAndLoopPrevention(@TempDir Path tempDir) throws Exception {
        Path cacheFile = tempDir.resolve("tfgonline-cache").resolve("chat-events.jsonl");
        TfgChatEventBuffer buffer = new TfgChatEventBuffer(TfgChatEventBuffer.DEFAULT_CAPACITY, cacheFile);
        buffer.start();

        List<TfgChatModels.WebChatMessage> inboundDelivered = new CopyOnWriteArrayList<>();
        HelperHttpServer srv = new HelperHttpServer("127.0.0.1", 0, "pull-secret", 60, minimalProvider());
        srv.setChatEventBuffer(buffer);
        srv.setInboundChatHandler(inboundDelivered::add);
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getBoundPort();
            HttpClient client = HttpClient.newHttpClient();

            // 1. Auth required
            HttpResponse<String> unauth = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/events")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, unauth.statusCode());

            // 2. Empty initial poll + ETag / 304 Not Modified
            HttpResponse<String> emptyResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/events"))
                    .header("Authorization", "Bearer pull-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, emptyResp.statusCode());
            String emptyBody = emptyResp.body();
            assertTrue(emptyBody.contains("\"ok\":true"));
            String epoch = extractJsonString(emptyBody, "bufferEpoch");
            assertFalse(epoch.isBlank());
            assertTrue(emptyBody.contains("\"oldestSeq\":0"));
            assertTrue(emptyBody.contains("\"latestSeq\":0"));
            assertTrue(emptyBody.contains("\"hasMore\":false"));
            assertTrue(emptyBody.contains("\"messages\":[]"));
            String emptyEtag = emptyResp.headers().firstValue("ETag").orElse("");
            assertFalse(emptyEtag.isEmpty());

            HttpResponse<String> empty304 = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/events?afterSeq=0&limit=50"))
                    .header("Authorization", "Bearer pull-secret")
                    .header("If-None-Match", emptyEtag)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(304, empty304.statusCode());

            // 3. Append events and verify pagination (limit=2 -> hasMore=true, then remainder -> hasMore=false + ETag)
            buffer.append("ext-1", "chat", "Steve", "069a79f4-44e9-4726-a5be-fca90e38aaf5",
                "Anyone have kaolin clay?", "2026-12-15T04:10:12Z");
            buffer.append("ext-2", "join", "Alex", "11111111-2222-3333-4444-555555555555",
                "Alex joined the game", "2026-12-15T04:10:15Z");
            buffer.append("ext-3", "system", "Server", null,
                "Backup finished", "2026-12-15T04:10:20Z");

            HttpResponse<String> page1Resp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/events?afterSeq=0&limit=2"))
                    .header("Authorization", "Bearer pull-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, page1Resp.statusCode());
            assertTrue(page1Resp.headers().firstValue("ETag").isEmpty(), "ETag omitted when hasMore=true");
            String page1Body = page1Resp.body();
            assertEquals(epoch, extractJsonString(page1Body, "bufferEpoch"));
            assertTrue(page1Body.contains("\"oldestSeq\":1"));
            assertTrue(page1Body.contains("\"latestSeq\":3"));
            assertTrue(page1Body.contains("\"hasMore\":true"));
            assertTrue(page1Body.contains("\"seq\":1,\"externalId\":\"ext-1\""));
            assertTrue(page1Body.contains("\"senderIgn\":\"Steve\""));
            assertTrue(page1Body.contains("\"seq\":2,\"externalId\":\"ext-2\",\"kind\":\"join\""));
            assertFalse(page1Body.contains("\"externalId\":\"ext-3\""));

            HttpResponse<String> page2Resp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/events?afterSeq=2&limit=500"))
                    .header("Authorization", "Bearer pull-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, page2Resp.statusCode());
            String latestEtag = page2Resp.headers().firstValue("ETag").orElse("");
            assertFalse(latestEtag.isEmpty());
            String page2Body = page2Resp.body();
            assertTrue(page2Body.contains("\"hasMore\":false"));
            assertTrue(page2Body.contains("\"seq\":3,\"externalId\":\"ext-3\",\"kind\":\"system\""));
            assertTrue(page2Body.contains("\"senderUuid\":null"));
            assertFalse(page2Body.contains("\"externalId\":\"ext-2\""));

            // 4. Conditional poll at afterSeq=3 with matching ETag -> 304 Not Modified
            HttpResponse<String> caughtUp304 = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/events?afterSeq=3&limit=50"))
                    .header("Authorization", "Bearer pull-secret")
                    .header("If-None-Match", latestEtag)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(304, caughtUp304.statusCode());

            // 5. Loop prevention: POST /api/v1/chat/send does NOT append to pull buffer
            String webMsgJson = """
                {"id":"web-1","seq":99,"senderIgn":"WebUser","content":"Hello from web!"}
                """;
            HttpResponse<String> sendResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer pull-secret")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(webMsgJson, StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, sendResp.statusCode());
            assertEquals(1, inboundDelivered.size());
            assertEquals(3L, buffer.getLatestSeq());

            // 6. New event busts ETag and returns 200 OK
            buffer.append("ext-4", "death", "Steve", "069a79f4-44e9-4726-a5be-fca90e38aaf5",
                "Steve fell from a high place", "2026-12-15T04:11:00Z");
            HttpResponse<String> newEventResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/events?afterSeq=3&limit=50"))
                    .header("Authorization", "Bearer pull-secret")
                    .header("If-None-Match", latestEtag)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, newEventResp.statusCode());
            assertTrue(newEventResp.body().contains("\"seq\":4,\"externalId\":\"ext-4\",\"kind\":\"death\""));

            // 7. Invalid query parameters -> 400
            HttpResponse<String> badSeq = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/events?afterSeq=-5"))
                    .header("Authorization", "Bearer pull-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(400, badSeq.statusCode());
        } finally {
            srv.stop();
            buffer.stop();
        }

        // 8. Disk persistence across restarts (including resilience to a truncated trailing line)
        assertTrue(Files.isRegularFile(cacheFile));
        String savedEpoch = buffer.getBufferEpoch();
        Files.writeString(cacheFile, "{\"seq\":999,\"truncated", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        TfgChatEventBuffer reloaded = new TfgChatEventBuffer(TfgChatEventBuffer.DEFAULT_CAPACITY, cacheFile);
        assertEquals(savedEpoch, reloaded.getBufferEpoch());
        assertEquals(4L, reloaded.getLatestSeq());
        assertEquals(4, reloaded.size());
        TfgChatEventBuffer.ChatEvent fifth = reloaded.append("ext-5", "leave", "Alex",
            "11111111-2222-3333-4444-555555555555", "Alex left the game", "2026-12-15T04:12:00Z");
        assertNotNull(fifth);
        assertEquals(5L, fifth.seq());

        // 9. Ring buffer eviction preserves latest capacity events
        TfgChatEventBuffer small = new TfgChatEventBuffer(16, null);
        for (int i = 1; i <= 25; i++) {
            small.append("id-" + i, "chat", "Steve", null, "msg " + i, "2026-12-15T04:00:00Z");
        }
        assertEquals(16, small.size());
        TfgChatEventBuffer.EventPage evictedPage = small.queryAfter(0, 100);
        assertEquals(10L, evictedPage.oldestSeq());
        assertEquals(25L, evictedPage.latestSeq());
        assertEquals(16, evictedPage.messages().size());
        assertEquals(10L, evictedPage.messages().get(0).seq());
    }

    @Test
    void batchChatSendDeduplicatesAndZeroOutboundModeMakesNoNetworkCalls() throws Exception {
        List<TfgChatModels.WebChatMessage> delivered = new CopyOnWriteArrayList<>();
        // Pull-only / zero-outbound engine (client == null)
        TfgChatBridgeEngine pullOnlyEngine = new TfgChatBridgeEngine(
            null,
            5,
            delivered::add,
            msg -> {},
            (msg, err) -> fail("Zero-outbound engine must never log network warnings: " + msg, err)
        );
        pullOnlyEngine.start();

        HelperHttpServer srv = new HelperHttpServer("127.0.0.1", 0, "batch-secret", 60, minimalProvider());
        srv.setInboundChatHandler(pullOnlyEngine::handleInboundMessage);
        srv.start();
        try {
            // Enqueueing outbound & forcing flush/poll in pull-only mode must perform zero HTTP calls
            pullOnlyEngine.enqueueOutbound(new TfgChatModels.ChatIngestItem(
                "ext-zero", "chat", "Steve", null, "Should not push outbound", "2026-12-15T04:00:00Z"));
            pullOnlyEngine.flushOutboundSafe();
            pullOnlyEngine.pollOutboxOnceSafe();

            String base = "http://127.0.0.1:" + srv.getBoundPort();
            HttpClient client = HttpClient.newHttpClient();

            // 1. Batch payload with duplicate ID -> delivered = 2
            String batchBody = """
                {
                  "messages": [
                    {"id":"b-1","seq":1,"senderIgn":"Alice","content":"First"},
                    {"id":"b-2","seq":2,"senderIgn":"Bob","content":"Second"},
                    {"id":"b-1","seq":1,"senderIgn":"Alice","content":"Duplicate first"}
                  ]
                }
                """;
            HttpResponse<String> batchResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer batch-secret")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(batchBody, StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, batchResp.statusCode());
            assertEquals("{\"ok\":true,\"delivered\":2}", batchResp.body());
            assertEquals(2, delivered.size());

            // 2. Re-sending single already-delivered message -> delivered = 0
            HttpResponse<String> dupSingle = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer batch-secret")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"id\":\"b-2\",\"seq\":2,\"senderIgn\":\"Bob\",\"content\":\"Second\"}",
                        StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, dupSingle.statusCode());
            assertEquals("{\"ok\":true,\"delivered\":0}", dupSingle.body());
            assertEquals(2, delivered.size());

            // 3. Batch > 50 items -> 400
            StringBuilder tooMany = new StringBuilder("{\"messages\":[");
            for (int i = 0; i < 51; i++) {
                if (i > 0) tooMany.append(',');
                tooMany.append("{\"id\":\"m-").append(i).append("\",\"senderIgn\":\"A\",\"content\":\"hi\"}");
            }
            tooMany.append("]}");
            HttpResponse<String> overLimit = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer batch-secret")
                    .POST(HttpRequest.BodyPublishers.ofString(tooMany.toString(), StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(400, overLimit.statusCode());
            assertEquals(2, delivered.size());
        } finally {
            srv.stop();
            pullOnlyEngine.stop();
        }
    }

    @Test
    void ignVerifyPullClaimAndResultEndpointsFollowProtocolV2Spec() throws Exception {
        AtomicLong clock = new AtomicLong(1_765_772_100_000L);
        TfgIgnVerifyStore store = new TfgIgnVerifyStore(256, TfgIgnVerifyStore.DEFAULT_TTL_MS, clock::get);
        List<HelperHttpServer.IgnVerifyResultPayload> feedbackReceived = new CopyOnWriteArrayList<>();

        HelperHttpServer srv = new HelperHttpServer("127.0.0.1", 0, "verify-secret", 60, minimalProvider());
        srv.setIgnVerifyStore(store);
        srv.setIgnVerifyResultHandler(payload -> {
            feedbackReceived.add(payload);
            return "Steve".equalsIgnoreCase(payload.minecraftUsername());
        });
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getBoundPort();
            HttpClient client = HttpClient.newHttpClient();

            // 1. Auth & method enforcement on claim/result
            HttpResponse<String> unauthClaim = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/ign-verify/claim"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"code\":\"internet tale outcome\"}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, unauthClaim.statusCode());

            HttpResponse<String> getClaim = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/ign-verify/claim"))
                    .header("Authorization", "Bearer verify-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(405, getClaim.statusCode());

            // 2. Claim before player runs /ign-verify -> 404 CLAIM_NOT_FOUND
            HttpResponse<String> missingResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/ign-verify/claim"))
                    .header("Authorization", "Bearer verify-secret")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"code\":\"internet tale outcome\"}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(404, missingResp.statusCode());
            assertTrue(missingResp.body().contains("\"ok\":false"));
            assertTrue(missingResp.body().contains("\"code\":\"CLAIM_NOT_FOUND\""));

            // 3. Player submits /ign-verify -> claim succeeds once (200) and consumes entry (second -> 404)
            TfgIgnVerifyStore.Claim submitted = store.submit(
                "  Internet   TALE  Outcome ",
                "Steve",
                "069a79f4-44e9-4726-a5be-fca90e38aaf5"
            );
            assertNotNull(submitted);
            assertEquals("internet tale outcome", submitted.code());

            HttpResponse<String> claimOk = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/ign-verify/claim"))
                    .header("Authorization", "Bearer verify-secret")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"code\":\"  INTERNET tale   outcome \"}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, claimOk.statusCode());
            String claimBody = claimOk.body();
            assertTrue(claimBody.contains("\"ok\":true"));
            assertTrue(claimBody.contains("\"code\":\"internet tale outcome\""));
            assertTrue(claimBody.contains("\"minecraftUsername\":\"Steve\""));
            assertTrue(claimBody.contains("\"minecraftUuid\":\"069a79f4-44e9-4726-a5be-fca90e38aaf5\""));
            assertFalse(extractJsonString(claimBody, "submittedAt").isBlank());

            HttpResponse<String> claimReplay = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/ign-verify/claim"))
                    .header("Authorization", "Bearer verify-secret")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"code\":\"internet tale outcome\"}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(404, claimReplay.statusCode());

            // 4. Claim TTL expiration (>15 minutes) -> 404
            assertNotNull(store.submit("alpha beta gamma", "Steve", "069a79f4-44e9-4726-a5be-fca90e38aaf5"));
            clock.addAndGet(TfgIgnVerifyStore.DEFAULT_TTL_MS + 1_000L);
            HttpResponse<String> expiredClaim = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/ign-verify/claim"))
                    .header("Authorization", "Bearer verify-secret")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"code\":\"alpha beta gamma\"}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(404, expiredClaim.statusCode());

            // 5. POST /api/v1/ign-verify/result (online player -> notified:true; offline -> notified:false)
            String okFeedback = """
                {
                  "ok": true,
                  "minecraftUsername": "Steve",
                  "minecraftUuid": "069a79f4-44e9-4726-a5be-fca90e38aaf5",
                  "displayName": "Steve Display",
                  "message": "Verified as Steve on TFG Online (Steve Display)."
                }
                """;
            HttpResponse<String> resOnline = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/ign-verify/result"))
                    .header("Authorization", "Bearer verify-secret")
                    .POST(HttpRequest.BodyPublishers.ofString(okFeedback, StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, resOnline.statusCode());
            assertEquals("{\"ok\":true,\"notified\":true}", resOnline.body());

            String errFeedback = """
                {
                  "ok": false,
                  "minecraftUsername": "OfflinePlayer",
                  "minecraftUuid": "11111111-2222-3333-4444-555555555555",
                  "code": "IGN_MISMATCH",
                  "message": "This code belongs to another IGN."
                }
                """;
            HttpResponse<String> resOffline = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/ign-verify/result"))
                    .header("Authorization", "Bearer verify-secret")
                    .POST(HttpRequest.BodyPublishers.ofString(errFeedback, StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, resOffline.statusCode());
            assertEquals("{\"ok\":true,\"notified\":false}", resOffline.body());
            assertEquals(2, feedbackReceived.size());
            assertTrue(feedbackReceived.get(0).ok());
            assertFalse(feedbackReceived.get(1).ok());
            assertEquals("IGN_MISMATCH", feedbackReceived.get(1).code());

            // 6. Malformed result payload -> 400
            HttpResponse<String> badResult = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/ign-verify/result"))
                    .header("Authorization", "Bearer verify-secret")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"ok\":true}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(400, badResult.statusCode());
        } finally {
            srv.stop();
        }

        // 7. Store capacity bound (evicts oldest beyond maxEntries)
        TfgIgnVerifyStore bounded = new TfgIgnVerifyStore(2, TfgIgnVerifyStore.DEFAULT_TTL_MS, clock::get);
        assertNotNull(bounded.submit("one two three", "P1", "uuid-1"));
        assertNotNull(bounded.submit("four five six", "P2", "uuid-2"));
        assertNotNull(bounded.submit("seven eight nine", "P3", "uuid-3"));
        assertEquals(2, bounded.size());
        assertNull(bounded.consume("one two three"));
        assertNotNull(bounded.consume("four five six"));
        assertNotNull(bounded.consume("seven eight nine"));
    }

    @Test
    void consoleAndBroadcastCommandChatFormatsAndPullsViaChatEvents(@TempDir Path tempDir) throws Exception {
        assertEquals(
            "[Server] Restarting in 5 minutes!",
            TfgChatFormat.formatBroadcastCommandChat("Server", "\u00a7cRestarting in 5 minutes!\n", false)
        );
        assertEquals(
            "[Server] Hello",
            TfgChatFormat.formatBroadcastCommandChat("   ", "Hello", false)
        );
        assertEquals(
            "* Server waves hello",
            TfgChatFormat.formatBroadcastCommandChat("Server", "waves hello", true)
        );
        assertEquals("", TfgChatFormat.formatBroadcastCommandChat("Server", "   ", false));

        TfgChatEventBuffer buffer = new TfgChatEventBuffer(16, tempDir.resolve("chat-events.jsonl"));
        buffer.start();
        HelperHttpServer srv = new HelperHttpServer("127.0.0.1", 0, "chat-secret", 60, minimalProvider());
        srv.setChatEventBuffer(buffer);
        srv.start();
        try {
            String formatted = TfgChatFormat.formatBroadcastCommandChat("Server", "Maintenance soon", false);
            TfgChatEventBuffer.ChatEvent ev = buffer.append(new TfgChatModels.ChatIngestItem(
                "srv-msg-1",
                "system",
                "Server",
                null,
                formatted,
                "2026-12-16T00:00:00Z"
            ));
            assertNotNull(ev);
            assertEquals("system", ev.kind());
            assertEquals("Server", ev.senderIgn());
            assertNull(ev.senderUuid());
            assertEquals("[Server] Maintenance soon", ev.content());

            String base = "http://127.0.0.1:" + srv.getBoundPort();
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/events?afterSeq=0"))
                    .header("Authorization", "Bearer chat-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, resp.statusCode());
            assertTrue(resp.body().contains("\"kind\":\"system\""));
            assertTrue(resp.body().contains("\"senderIgn\":\"Server\""));
            assertTrue(resp.body().contains("\"[Server] Maintenance soon\""));
        } finally {
            srv.stop();
            buffer.stop();
        }
    }

    private static String extractJsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\":\"([^\"]*)\"").matcher(json);
        assertTrue(m.find(), "Missing string field '" + key + "' in " + json);
        return m.group(1);
    }

    private static RegionProvider minimalProvider() {
        return new RegionProvider() {
            @Override public List<DimensionInfo> listDimensions() { return List.of(); }
            @Override public List<RegionSummary> listRegions(String dimensionId) { return List.of(); }
            @Override public byte[] readRegionTfgt(String dimensionId, int rx, int rz) { return null; }
            @Override public Map<String, Object> getStatusMetadata() { return Map.of("worldName", "Test"); }
        };
    }

    private static void sendMockJson(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        } finally {
            ex.close();
        }
    }
}
