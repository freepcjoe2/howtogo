package bili.dongsz.howtogo.export.tfg;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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

            // 4. Valid POST -> 200 OK {"ok":true} and UTF-8 message delivered
            HttpResponse<String> okResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/chat/send"))
                    .header("Authorization", "Bearer super-secret-token")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(validBody, StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, okResp.statusCode());
            assertEquals("{\"ok\":true}", okResp.body());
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

            // 6. Oversized payload (> 16 KiB) -> 413
            String oversized = "{\"id\":\"big\",\"senderIgn\":\"Alice\",\"content\":\"" + "a".repeat(20_000) + "\"}";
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
