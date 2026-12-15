package bili.dongsz.howtogo.export.tfg;

import bili.dongsz.howtogo.HowToGo;
import bili.dongsz.howtogo.sync.RoadSyncConfig;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.EventPriority;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    private static volatile MinecraftServer activeServer;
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

    private static synchronized void onServerStarted(ServerStartedEvent event) {
        activeServer = event.getServer();
        VERIFY_COOLDOWNS.clear();

        verifyExecutor = Executors.newFixedThreadPool(2, runnable -> {
            Thread t = new Thread(runnable, "howtogo-tfg-verify");
            t.setDaemon(true);
            return t;
        });

        startChatEngine();
    }

    private static synchronized void onServerStopping(ServerStoppingEvent event) {
        stopChatEngine();
        if (verifyExecutor != null) {
            verifyExecutor.shutdownNow();
            verifyExecutor = null;
        }
        cachedVerifyClient = null;
        VERIFY_COOLDOWNS.clear();
        activeServer = null;
    }

    private static synchronized void startChatEngine() {
        stopChatEngine();
        if (!RoadSyncConfig.chatBridgeEnabled()) {
            HowToGo.LOGGER.info("[HowToGo] tfg-online | live chat bridge disabled via config");
            return;
        }

        String webUrl = RoadSyncConfig.webAppUrl();
        String token = RoadSyncConfig.webExportAuthToken();
        int pollSeconds = RoadSyncConfig.chatOutboxPollIntervalSeconds();

        TfgOnlineClient client = new TfgOnlineClient(webUrl, token);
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

        if (client.isConfigured()) {
            HowToGo.LOGGER.info(
                "[HowToGo] tfg-online | chat bridge active (webUrl={}, outboxPoll={}s, systemEvents={})",
                client.getBaseUrl(),
                pollSeconds,
                RoadSyncConfig.chatBridgeSystemEvents()
            );
        } else {
            HowToGo.LOGGER.info(
                "[HowToGo] tfg-online | outbound chat ingest & outbox polling inactive (set [web_export].web_app_url or TFG_HELPER_WEB_URL)"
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

        TfgOnlineClient client = getVerifyClient();
        if (!client.isConfigured()) {
            HowToGo.LOGGER.warn("[HowToGo] /ign-verify invoked by {}, but [web_export].web_app_url / TFG_HELPER_WEB_URL is not configured.",
                player.getGameProfile().getName());
            player.sendSystemMessage(
                Component.literal("IGN verification service is temporarily unavailable. Please contact a server administrator.")
                    .withStyle(ChatFormatting.RED)
            );
            return 0;
        }

        ExecutorService exec = verifyExecutor;
        MinecraftServer server = activeServer != null ? activeServer : source.getServer();
        if (exec == null || exec.isShutdown() || server == null) {
            player.sendSystemMessage(
                Component.literal("IGN verification service is temporarily unavailable. Please try again later.")
                    .withStyle(ChatFormatting.RED)
            );
            return 0;
        }

        // Identity comes exclusively from the executing ServerPlayer, never from user arguments.
        String canonicalIgn = player.getGameProfile().getName();
        String uuidStr = playerUuid.toString();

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
        TfgChatBridgeEngine engine = chatEngine;
        if (engine == null || !engine.isRunning() || !RoadSyncConfig.chatBridgeEnabled()) {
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
        engine.enqueueOutbound(new TfgChatModels.ChatIngestItem(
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
        TfgChatBridgeEngine engine = chatEngine;
        if (engine == null || !engine.isRunning()
            || !RoadSyncConfig.chatBridgeEnabled()
            || !RoadSyncConfig.chatBridgeSystemEvents()) {
            return;
        }
        String ign = TfgChatFormat.sanitizeIgn(player.getGameProfile().getName());
        if (ign.isEmpty()) {
            return;
        }
        engine.enqueueOutbound(new TfgChatModels.ChatIngestItem(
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
        TfgChatBridgeEngine engine = chatEngine;
        if (engine == null || !engine.isRunning()
            || !RoadSyncConfig.chatBridgeEnabled()
            || !RoadSyncConfig.chatBridgeSystemEvents()) {
            return;
        }
        String ign = TfgChatFormat.sanitizeIgn(player.getGameProfile().getName());
        if (ign.isEmpty()) {
            return;
        }
        engine.enqueueOutbound(new TfgChatModels.ChatIngestItem(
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
        TfgChatBridgeEngine engine = chatEngine;
        if (engine == null || !engine.isRunning()
            || !RoadSyncConfig.chatBridgeEnabled()
            || !RoadSyncConfig.chatBridgeSystemEvents()) {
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
        engine.enqueueOutbound(new TfgChatModels.ChatIngestItem(
            UUID.randomUUID().toString(),
            "death",
            ign,
            player.getUUID().toString(),
            content,
            Instant.now().toString()
        ));
    }

    private static void onInboundHttpChat(TfgChatModels.WebChatMessage message) {
        TfgChatBridgeEngine engine = chatEngine;
        if (engine != null) {
            engine.handleInboundMessage(message);
        } else {
            dispatchBroadcastToServer(message);
        }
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
