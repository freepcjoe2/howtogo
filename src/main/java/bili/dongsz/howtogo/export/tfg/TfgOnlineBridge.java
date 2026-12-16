package bili.dongsz.howtogo.export.tfg;

import bili.dongsz.howtogo.HowToGo;
import bili.dongsz.howtogo.sync.RoadSyncConfig;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.EventPriority;

import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Forge 1.20.1 server-side integration for TFG Online:
 * <ul>
 *   <li>{@code /ign-verify <word1> <word2> <word3>} in-game IGN ownership verification</li>
 *   <li>Two-way live server chat bridge (Minecraft &harr; TFG Online {@code /chat})</li>
 * </ul>
 * Dedicated-server safe: zero client-class imports.
 */
public final class TfgOnlineBridge {

    private static final long VERIFY_COOLDOWN_MS = 3_000L;

    private static final ConcurrentHashMap<UUID, Long> VERIFY_COOLDOWNS = new ConcurrentHashMap<>();
    private static final TfgIgnVerifyStore IGN_VERIFY_STORE = new TfgIgnVerifyStore();
    private static final TfgChatModels.WebChatDeduplicator FALLBACK_DEDUPLICATOR = new TfgChatModels.WebChatDeduplicator();

    private static volatile MinecraftServer activeServer;
    private static volatile TfgChatEventBuffer chatEventBuffer;
    private static volatile TfgChatBridgeEngine chatEngine;
    private static volatile ExecutorService verifyExecutor;
    private static volatile CachedClient cachedVerifyClient;
    private static boolean registered;

    private record CachedClient(String baseUrl, String token, TfgOnlineClient client) {
    }

    private TfgOnlineBridge() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        MinecraftForge.EVENT_BUS.addListener(TfgOnlineBridge::onServerStarted);
        MinecraftForge.EVENT_BUS.addListener(TfgOnlineBridge::onServerStopping);
        MinecraftForge.EVENT_BUS.addListener(TfgOnlineBridge::onRegisterCommands);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, TfgOnlineBridge::onServerChat);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, TfgOnlineBridge::onLivingDeath);
        MinecraftForge.EVENT_BUS.addListener(TfgOnlineBridge::onPlayerLoggedIn);
        MinecraftForge.EVENT_BUS.addListener(TfgOnlineBridge::onPlayerLoggedOut);
    }

    /**
     * Returns an inbound HTTP handler for {@link HelperHttpServer} when chat bridging is enabled,
     * or {@code null} when disabled.
     */
    public static HelperHttpServer.InboundChatHandler createInboundHttpHandler() {
        if (!RoadSyncConfig.chatBridgeEnabled()) {
            return null;
        }
        return TfgOnlineBridge::onInboundHttpChat;
    }

    /**
     * Returns the active disk-backed chat pull ring buffer when chat bridging is enabled,
     * or {@code null} when disabled.
     */
    public static synchronized TfgChatEventBuffer getChatEventBuffer(MinecraftServer server) {
        if (!RoadSyncConfig.chatBridgeEnabled()) {
            return null;
        }
        if (chatEventBuffer == null && server != null) {
            startChatEventBuffer(server);
        }
        return chatEventBuffer;
    }

    /**
     * Returns the in-memory 15-minute TTL claim store for {@code POST /api/v1/ign-verify/claim}.
     */
    public static TfgIgnVerifyStore getIgnVerifyStore() {
        return IGN_VERIFY_STORE;
    }

    /**
     * Returns the in-game feedback delivery handler for {@code POST /api/v1/ign-verify/result}.
     */
    public static HelperHttpServer.IgnVerifyResultHandler createIgnVerifyResultHandler() {
        return TfgOnlineBridge::onIgnVerifyResult;
    }

    private static synchronized void onServerStarted(ServerStartedEvent event) {
        activeServer = event.getServer();
        VERIFY_COOLDOWNS.clear();
        IGN_VERIFY_STORE.clear();
        FALLBACK_DEDUPLICATOR.clear();

        if (RoadSyncConfig.chatBridgeEnabled()) {
            startChatEventBuffer(activeServer);
        }
        startChatEngine();
    }

    private static synchronized void onServerStopping(ServerStoppingEvent event) {
        stopChatEngine();
        stopChatEventBuffer();
        if (verifyExecutor != null) {
            verifyExecutor.shutdownNow();
            verifyExecutor = null;
        }
        cachedVerifyClient = null;
        IGN_VERIFY_STORE.clear();
        FALLBACK_DEDUPLICATOR.clear();
        VERIFY_COOLDOWNS.clear();
        activeServer = null;
    }

    private static synchronized void startChatEventBuffer(MinecraftServer server) {
        stopChatEventBuffer();
        if (server == null || !RoadSyncConfig.chatBridgeEnabled()) {
            return;
        }
        Path cacheFile = server.getWorldPath(LevelResource.ROOT)
            .resolve("tfgonline-cache")
            .resolve("chat-events.jsonl");
        int capacity = RoadSyncConfig.chatBufferSize();
        TfgChatEventBuffer buffer = new TfgChatEventBuffer(
            capacity,
            cacheFile,
            TfgChatEventBuffer.DEFAULT_FLUSH_DEBOUNCE_MS,
            (msg, err) -> {
                if (err != null) {
                    HowToGo.LOGGER.warn("{}", msg, err);
                } else {
                    HowToGo.LOGGER.warn("{}", msg);
                }
            }
        );
        buffer.start();
        chatEventBuffer = buffer;
    }

    private static synchronized void stopChatEventBuffer() {
        if (chatEventBuffer != null) {
            chatEventBuffer.stop();
            chatEventBuffer = null;
        }
    }

    private static synchronized void startChatEngine() {
        stopChatEngine();
        if (!RoadSyncConfig.chatBridgeEnabled()) {
            HowToGo.LOGGER.info("[HowToGo] tfg-online | live chat bridge disabled via config");
            return;
        }

        boolean outboundEnabled = RoadSyncConfig.isOutboundPushEnabled();
        String mode = RoadSyncConfig.chatTransportMode();
        TfgOnlineClient client = outboundEnabled
            ? new TfgOnlineClient(RoadSyncConfig.webAppUrl(), RoadSyncConfig.webExportAuthToken())
            : null;
        int pollSeconds = outboundEnabled ? RoadSyncConfig.chatOutboxPollIntervalSeconds() : 0;

        TfgChatBridgeEngine engine = new TfgChatBridgeEngine(
            client,
            pollSeconds,
            TfgOnlineBridge::dispatchBroadcastToServer,
            msg -> HowToGo.LOGGER.info("{}", msg),
            (msg, err) -> {
                if (err != null) {
                    HowToGo.LOGGER.warn("{}", msg, err);
                } else {
                    HowToGo.LOGGER.warn("{}", msg);
                }
            }
        );
        engine.start();
        chatEngine = engine;

        if (outboundEnabled && client != null && client.isConfigured()) {
            HowToGo.LOGGER.info(
                "[HowToGo] tfg-online | chat bridge active (mode={}, webUrl={}, outboxPoll={}s, bufferSize={}, systemEvents={})",
                mode,
                client.getBaseUrl(),
                pollSeconds,
                RoadSyncConfig.chatBufferSize(),
                RoadSyncConfig.chatBridgeSystemEvents()
            );
        } else {
            HowToGo.LOGGER.info(
                "[HowToGo] tfg-online | chat bridge active in single-port pull mode (zero outbound HTTP, bufferSize={}, systemEvents={})",
                RoadSyncConfig.chatBufferSize(),
                RoadSyncConfig.chatBridgeSystemEvents()
            );
        }
    }

    private static synchronized void stopChatEngine() {
        if (chatEngine != null) {
            chatEngine.stop();
            chatEngine = null;
        }
    }

    private static void onRegisterCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal("ign-verify")
            .requires(source -> source.hasPermission(0))
            .then(Commands.argument("code", StringArgumentType.greedyString())
                .executes(ctx -> executeIgnVerify(ctx.getSource(), StringArgumentType.getString(ctx, "code"))))
            .executes(ctx -> {
                ctx.getSource().sendFailure(
                    Component.literal("Usage: /ign-verify <word1> <word2> <word3>").withStyle(ChatFormatting.RED)
                );
                return 0;
            }));
    }

    private static int executeIgnVerify(CommandSourceStack source, String rawCode) {
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            source.sendFailure(
                Component.literal("Only an online player in-game can run /ign-verify.").withStyle(ChatFormatting.RED)
            );
            return 0;
        }

        String normalizedCode = TfgChatFormat.normalizeVerificationCode(rawCode);
        if (!TfgChatFormat.isValidThreeWordCode(normalizedCode)) {
            player.sendSystemMessage(
                Component.literal("Invalid verification code format. Usage: /ign-verify <word1> <word2> <word3>")
                    .withStyle(ChatFormatting.RED)
            );
            return 0;
        }

        UUID playerUuid = player.getUUID();
        long now = System.currentTimeMillis();
        Long lastAttempt = VERIFY_COOLDOWNS.get(playerUuid);
        if (lastAttempt != null && (now - lastAttempt) < VERIFY_COOLDOWN_MS) {
            player.sendSystemMessage(
                Component.literal("Please wait a few seconds before trying /ign-verify again.")
                    .withStyle(ChatFormatting.RED)
            );
            return 0;
        }
        VERIFY_COOLDOWNS.put(playerUuid, now);

        // Identity comes exclusively from the executing ServerPlayer's GameProfile, never from user arguments.
        String canonicalIgn = player.getGameProfile().getName();
        UUID profileUuid = player.getGameProfile().getId() != null ? player.getGameProfile().getId() : playerUuid;
        String uuidStr = profileUuid.toString();

        if (!RoadSyncConfig.isOutboundPushEnabled()) {
            TfgIgnVerifyStore.Claim stored = IGN_VERIFY_STORE.submit(normalizedCode, canonicalIgn, uuidStr);
            if (stored == null) {
                player.sendSystemMessage(
                    Component.literal("Invalid verification code format. Usage: /ign-verify <word1> <word2> <word3>")
                        .withStyle(ChatFormatting.RED)
                );
                return 0;
            }
            player.sendSystemMessage(
                Component.literal("Verification code submitted — check your TFG Online Profile page to complete.")
                    .withStyle(ChatFormatting.AQUA)
            );
            return 1;
        }

        if ("hybrid".equals(RoadSyncConfig.chatTransportMode())) {
            IGN_VERIFY_STORE.submit(normalizedCode, canonicalIgn, uuidStr);
        }

        TfgOnlineClient client = getVerifyClient();
        ExecutorService exec = getOrCreateVerifyExecutor();
        MinecraftServer server = activeServer != null ? activeServer : source.getServer();
        if (exec == null || exec.isShutdown() || server == null) {
            player.sendSystemMessage(
                Component.literal("IGN verification service is temporarily unavailable. Please try again later.")
                    .withStyle(ChatFormatting.RED)
            );
            return 0;
        }

        player.sendSystemMessage(
            Component.literal("Verifying your IGN with TFG Online...").withStyle(ChatFormatting.GRAY)
        );

        exec.execute(() -> {
            TfgOnlineClient.IgnVerifyResult result = client.verifyIgn(normalizedCode, canonicalIgn, uuidStr);
            if (!result.ok() && (result.networkError() || result.httpStatus() == 401 || result.httpStatus() >= 500)) {
                HowToGo.LOGGER.warn(
                    "[HowToGo] /ign-verify failed for {} ({}): status={}, code={}, message={}",
                    canonicalIgn, uuidStr, result.httpStatus(), result.errorCode(), result.errorMessage()
                );
            }
            server.execute(() -> deliverIgnVerifyFeedback(server, playerUuid, canonicalIgn, result));
        });

        return 1;
    }

    private static synchronized ExecutorService getOrCreateVerifyExecutor() {
        if (verifyExecutor == null || verifyExecutor.isShutdown()) {
            verifyExecutor = Executors.newFixedThreadPool(2, runnable -> {
                Thread t = new Thread(runnable, "howtogo-tfg-verify");
                t.setDaemon(true);
                return t;
            });
        }
        return verifyExecutor;
    }

    private static boolean onIgnVerifyResult(HelperHttpServer.IgnVerifyResultPayload payload) {
        MinecraftServer server = activeServer;
        if (server == null || payload == null || !server.isRunning()) {
            return false;
        }
        try {
            return server.submit(() -> deliverPullIgnVerifyResultOnServerThread(server, payload))
                .get(3, TimeUnit.SECONDS);
        } catch (Exception err) {
            HowToGo.LOGGER.warn("[HowToGo] Failed delivering /ign-verify result feedback: {}", err.getMessage());
            return false;
        }
    }

    private static boolean deliverPullIgnVerifyResultOnServerThread(
        MinecraftServer server,
        HelperHttpServer.IgnVerifyResultPayload payload
    ) {
        ServerPlayer target = null;
        if (payload.minecraftUuid() != null && !payload.minecraftUuid().isBlank()) {
            try {
                UUID uuid = UUID.fromString(payload.minecraftUuid().trim());
                target = server.getPlayerList().getPlayer(uuid);
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (target == null && payload.minecraftUsername() != null && !payload.minecraftUsername().isBlank()) {
            String wantedName = payload.minecraftUsername().trim();
            for (ServerPlayer candidate : server.getPlayerList().getPlayers()) {
                if (candidate.getGameProfile().getName().equalsIgnoreCase(wantedName)) {
                    target = candidate;
                    break;
                }
            }
        }
        if (target == null || target.hasDisconnected()) {
            return false;
        }

        String text = TfgChatFormat.sanitizeChatContent(payload.message());
        if (text.isEmpty()) {
            if (payload.ok()) {
                String ign = payload.minecraftUsername() != null && !payload.minecraftUsername().isBlank()
                    ? TfgChatFormat.sanitizeIgn(payload.minecraftUsername())
                    : target.getGameProfile().getName();
                String displayName = TfgChatFormat.sanitizeChatContent(payload.displayName());
                text = displayName.isEmpty()
                    ? ("Verified as " + ign + " on TFG Online.")
                    : ("Verified as " + ign + " on TFG Online (" + displayName + ").");
            } else {
                text = "IGN verification failed. Please check your TFG Online Profile page.";
            }
        }

        target.sendSystemMessage(
            Component.literal(text).withStyle(payload.ok() ? ChatFormatting.GREEN : ChatFormatting.RED)
        );
        return true;
    }

    private static void deliverIgnVerifyFeedback(
        MinecraftServer server,
        UUID playerUuid,
        String fallbackIgn,
        TfgOnlineClient.IgnVerifyResult result
    ) {
        ServerPlayer target = server.getPlayerList().getPlayer(playerUuid);
        if (target == null || target.hasDisconnected()) {
            return;
        }

        if (result.ok()) {
            String verifiedIgn = (result.minecraftUsername() != null && !result.minecraftUsername().isBlank())
                ? result.minecraftUsername()
                : fallbackIgn;
            String displayName = (result.displayName() != null && !result.displayName().isBlank())
                ? result.displayName()
                : "TFG Online";
            target.sendSystemMessage(
                Component.literal("IGN verified! " + verifiedIgn + " is now linked to your TFG Online account (" + displayName + ").")
                    .withStyle(ChatFormatting.GREEN)
            );
            return;
        }

        String feedback = TfgChatFormat.formatIgnVerifyError(result);
        target.sendSystemMessage(Component.literal(feedback).withStyle(ChatFormatting.RED));
    }

    private static TfgOnlineClient getVerifyClient() {
        String url = RoadSyncConfig.webAppUrl();
        String token = RoadSyncConfig.webExportAuthToken();
        CachedClient current = cachedVerifyClient;
        if (current != null && current.baseUrl().equals(url) && current.token().equals(token)) {
            return current.client();
        }
        TfgOnlineClient fresh = new TfgOnlineClient(url, token);
        cachedVerifyClient = new CachedClient(url, token, fresh);
        return fresh;
    }

    private static void onServerChat(ServerChatEvent event) {
        if (!RoadSyncConfig.chatBridgeEnabled()) {
            return;
        }
        ServerPlayer player = event.getPlayer();
        if (player == null) {
            return;
        }
        String rawText = event.getRawText();
        if (rawText == null || rawText.isBlank()) {
            rawText = event.getMessage() != null ? event.getMessage().getString() : "";
        }
        String content = TfgChatFormat.sanitizeIngestContent(rawText);
        if (content.isEmpty()) {
            return;
        }
        String ign = TfgChatFormat.sanitizeIgn(player.getGameProfile().getName());
        if (ign.isEmpty()) {
            return;
        }
        recordOutgoingChatEvent(new TfgChatModels.ChatIngestItem(
            UUID.randomUUID().toString(),
            "chat",
            ign,
            player.getUUID().toString(),
            content,
            Instant.now().toString()
        ));
    }

    private static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        if (!RoadSyncConfig.chatBridgeEnabled() || !RoadSyncConfig.chatBridgeSystemEvents()) {
            return;
        }
        String ign = TfgChatFormat.sanitizeIgn(player.getGameProfile().getName());
        if (ign.isEmpty()) {
            return;
        }
        recordOutgoingChatEvent(new TfgChatModels.ChatIngestItem(
            UUID.randomUUID().toString(),
            "join",
            ign,
            player.getUUID().toString(),
            ign + " joined the game",
            Instant.now().toString()
        ));
    }

    private static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        VERIFY_COOLDOWNS.remove(player.getUUID());
        if (!RoadSyncConfig.chatBridgeEnabled() || !RoadSyncConfig.chatBridgeSystemEvents()) {
            return;
        }
        String ign = TfgChatFormat.sanitizeIgn(player.getGameProfile().getName());
        if (ign.isEmpty()) {
            return;
        }
        recordOutgoingChatEvent(new TfgChatModels.ChatIngestItem(
            UUID.randomUUID().toString(),
            "leave",
            ign,
            player.getUUID().toString(),
            ign + " left the game",
            Instant.now().toString()
        ));
    }

    private static void onLivingDeath(LivingDeathEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        if (!RoadSyncConfig.chatBridgeEnabled() || !RoadSyncConfig.chatBridgeSystemEvents()) {
            return;
        }
        String ign = TfgChatFormat.sanitizeIgn(player.getGameProfile().getName());
        if (ign.isEmpty()) {
            return;
        }
        String deathText;
        try {
            deathText = player.getCombatTracker().getDeathMessage().getString();
        } catch (Throwable ignored) {
            deathText = ign + " died";
        }
        String content = TfgChatFormat.sanitizeIngestContent(deathText);
        if (content.isEmpty()) {
            content = ign + " died";
        }
        recordOutgoingChatEvent(new TfgChatModels.ChatIngestItem(
            UUID.randomUUID().toString(),
            "death",
            ign,
            player.getUUID().toString(),
            content,
            Instant.now().toString()
        ));
    }

    /**
     * Captures {@code /say} and {@code /me} command broadcasts (including {@code [Server]} console chat).
     */
    public static void onBroadcastCommandChat(
        PlayerChatMessage message,
        CommandSourceStack source,
        ChatType.Bound boundChatType
    ) {
        if (!RoadSyncConfig.chatBridgeEnabled() || message == null || source == null) {
            return;
        }
        String rawText = message.decoratedContent() != null
            ? message.decoratedContent().getString()
            : message.signedContent();
        boolean isEmote = boundChatType != null
            && boundChatType.chatType() != null
            && boundChatType.chatType().chat() != null
            && "chat.type.emote".equals(boundChatType.chatType().chat().translationKey());

        String senderIgn;
        String senderUuid;
        if (source.getEntity() instanceof ServerPlayer player) {
            senderIgn = TfgChatFormat.sanitizeIgn(player.getGameProfile().getName());
            senderUuid = player.getUUID().toString();
        } else {
            senderIgn = TfgChatFormat.sanitizeIgn(source.getTextName());
            if (senderIgn.isEmpty()) {
                senderIgn = "Server";
            }
            senderUuid = null;
        }

        String formatted = TfgChatFormat.formatBroadcastCommandChat(senderIgn, rawText, isEmote);
        if (formatted.isEmpty()) {
            return;
        }
        recordOutgoingChatEvent(new TfgChatModels.ChatIngestItem(
            UUID.randomUUID().toString(),
            "system",
            senderIgn,
            senderUuid,
            formatted,
            Instant.now().toString()
        ));
    }

    private static void recordOutgoingChatEvent(TfgChatModels.ChatIngestItem item) {
        if (item == null) {
            return;
        }
        TfgChatEventBuffer buffer = chatEventBuffer;
        if (buffer != null) {
            buffer.append(item);
        }
        TfgChatBridgeEngine engine = chatEngine;
        if (engine != null && engine.isRunning() && RoadSyncConfig.isOutboundPushEnabled()) {
            engine.enqueueOutbound(item);
        }
    }

    private static boolean onInboundHttpChat(TfgChatModels.WebChatMessage message) {
        TfgChatBridgeEngine engine = chatEngine;
        if (engine != null) {
            return engine.handleInboundMessage(message);
        }
        if (message == null || message.id() == null || message.id().isBlank()) {
            return false;
        }
        if (!FALLBACK_DEDUPLICATOR.tryMarkDelivered(message.id(), System.currentTimeMillis())) {
            return false;
        }
        dispatchBroadcastToServer(message);
        return true;
    }

    private static void dispatchBroadcastToServer(TfgChatModels.WebChatMessage message) {
        MinecraftServer server = activeServer;
        if (server == null || message == null) {
            return;
        }
        server.execute(() -> broadcastWebChatOnServerThread(server, message));
    }

    private static void broadcastWebChatOnServerThread(MinecraftServer server, TfgChatModels.WebChatMessage message) {
        MutableComponent chatLine = buildWebChatComponent(message);
        if (chatLine == null) {
            return;
        }
        String ign = TfgChatFormat.sanitizeIgn(message.senderIgn());
        String content = TfgChatFormat.sanitizeChatContent(message.content());
        HowToGo.LOGGER.info("[TFG Online] <{}> {}", ign, content);
        // Uses system broadcast (never synthetic player chat) so ServerChatEvent is never triggered (loop prevention).
        server.getPlayerList().broadcastSystemMessage(chatLine, false);
    }

    /**
     * Builds the exact in-game Minecraft chat component for a TFG Online web chat message:
     * {@code <Player_IGN> Message} where {@code Player_IGN} is styled {@link ChatFormatting#AQUA}
     * with a 3-line JoeAuth {@link HoverEvent.Action#SHOW_TEXT} tooltip.
     */
    public static MutableComponent buildWebChatComponent(TfgChatModels.WebChatMessage message) {
        if (message == null) {
            return null;
        }
        String ign = TfgChatFormat.sanitizeIgn(message.senderIgn());
        String content = TfgChatFormat.sanitizeChatContent(message.content());
        if (ign.isEmpty() || content.isEmpty()) {
            return null;
        }

        String[] hoverLines = TfgChatFormat.buildHoverLines(
            ign,
            message.senderDisplayName(),
            message.senderEmail()
        );

        MutableComponent tooltip = Component.empty()
            .append(Component.literal(hoverLines[0]).withStyle(ChatFormatting.AQUA))
            .append(Component.literal("\n"))
            .append(Component.literal(hoverLines[1]).withStyle(ChatFormatting.WHITE))
            .append(Component.literal("\n"))
            .append(Component.literal(hoverLines[2]).withStyle(ChatFormatting.GRAY));

        MutableComponent ignComponent = Component.literal(ign)
            .withStyle(style -> style
                .withColor(ChatFormatting.AQUA)
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, tooltip)));

        return Component.empty()
            .append(Component.literal("<"))
            .append(ignComponent)
            .append(Component.literal("> "))
            .append(Component.literal(content));
    }
}
