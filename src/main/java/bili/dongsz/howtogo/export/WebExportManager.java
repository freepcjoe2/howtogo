package bili.dongsz.howtogo.export;

import bili.dongsz.howtogo.HowToGo;
import bili.dongsz.howtogo.export.tfg.EntitlementManager;
import bili.dongsz.howtogo.export.tfg.ForgeBlockMetadataResolver;
import bili.dongsz.howtogo.export.tfg.ForgeWorldRegionProvider;
import bili.dongsz.howtogo.export.tfg.HelperHttpServer;
import bili.dongsz.howtogo.export.tfg.TfgOnlineBridge;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.sync.RoadSyncConfig;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.fml.ModList;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages the embedded pull-based HTTP export server (merged from tfg-online/helper) serving
 * TFGT v3 terrain snapshots, HowToGo semi-vector roadmaps, and Administration Maps.
 * Dedicated-server safe: zero client-class imports.
 */
public final class WebExportManager {

    private static final AtomicBoolean SNAPSHOT_RUNNING = new AtomicBoolean(false);

    private static MinecraftServer activeServer;
    private static ForgeWorldRegionProvider regionProvider;
    private static HelperHttpServer httpServer;
    private static boolean registered;

    private static volatile RefreshSummary lastSummary;

    private WebExportManager() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        MinecraftForge.EVENT_BUS.addListener(WebExportManager::onServerStarted);
        MinecraftForge.EVENT_BUS.addListener(WebExportManager::onServerStopping);
        MinecraftForge.EVENT_BUS.addListener(WebExportManager::onRegisterCommands);
    }

    public static RoadNetwork filterNetworkByBounds(RoadNetwork source, ExportBounds bounds) {
        return MapExportPayloadBuilder.filterNetworkByBounds(source, bounds);
    }

    public static Set<String> regionsNearNetwork(RoadNetwork network, int paddingRegions) {
        return MapExportPayloadBuilder.regionsNearNetwork(network, paddingRegions);
    }

    private static synchronized void onServerStarted(ServerStartedEvent event) {
        activeServer = event.getServer();
        SNAPSHOT_RUNNING.set(false);
        ForgeBlockMetadataResolver.INSTANCE.clearCache();
        regionProvider = new ForgeWorldRegionProvider(activeServer);

        if (RoadSyncConfig.webExportEnabled()) {
            startHttpServer();
        } else {
            HowToGo.LOGGER.info("[HowToGo] export | embedded HTTP pull server disabled (set [web_export].enabled = true or TFG_HELPER_ENABLED=true)");
        }
    }

    private static synchronized void onServerStopping(ServerStoppingEvent event) {
        stopHttpServer();
        regionProvider = null;
        activeServer = null;
        SNAPSHOT_RUNNING.set(false);
    }

    private static synchronized boolean startHttpServer() {
        if (activeServer == null) {
            return false;
        }
        if (httpServer != null && httpServer.isRunning()) {
            return true;
        }
        if (regionProvider == null) {
            regionProvider = new ForgeWorldRegionProvider(activeServer);
        }

        String bind = RoadSyncConfig.webExportBindAddress();
        int port = RoadSyncConfig.webExportPort();
        String token = RoadSyncConfig.webExportAuthToken();
        int cacheTtl = RoadSyncConfig.webExportCacheTtlSeconds();
        int snapshotInterval = RoadSyncConfig.webExportSnapshotIntervalSeconds();
        List<String> snapshotDims = RoadSyncConfig.webExportSnapshotDimensions();

        try {
            ForgeBlockMetadataResolver.INSTANCE.clearCache();
            regionProvider.invalidateCaches();
            httpServer = new HelperHttpServer(
                bind,
                port,
                token,
                cacheTtl,
                regionProvider,
                regionProvider.getSnapshotDirectory(),
                snapshotInterval,
                snapshotDims
            );
            httpServer.setModVersion(resolveModVersion());
            httpServer.setInboundChatHandler(TfgOnlineBridge.createInboundHttpHandler());
            httpServer.setChatEventBuffer(TfgOnlineBridge.getChatEventBuffer(activeServer));
            httpServer.setIgnVerifyStore(TfgOnlineBridge.getIgnVerifyStore());
            httpServer.setIgnVerifyResultHandler(TfgOnlineBridge.createIgnVerifyResultHandler());
            httpServer.setEntitlementHandler(EntitlementManager.createHttpHandler());
            httpServer.start();
            HowToGo.LOGGER.info(
                "[HowToGo] export | HTTP server listening on http://{}:{} (protocol=v{}, modVersion={}, auth={}, transport={}, chatBridge={}, chatPull={}, ignVerifyPull={}, entitlements={}, TFGT v3 + roadmap + admin-map, snapshotInterval={}s)",
                httpServer.getBindAddress(),
                httpServer.getBoundPort(),
                HelperHttpServer.PROTOCOL_VERSION,
                httpServer.getModVersion(),
                token != null && !token.isBlank() ? "bearer" : "open",
                RoadSyncConfig.chatTransportMode(),
                httpServer.hasInboundChatHandler() ? "on" : "off",
                httpServer.hasChatEventBuffer() ? "on" : "off",
                httpServer.hasIgnVerifyStore() ? "on" : "off",
                httpServer.hasEntitlementHandler() ? "on" : "off",
                snapshotInterval
            );
            return true;
        } catch (IOException | RuntimeException err) {
            HowToGo.LOGGER.error("[HowToGo] export | failed to start HTTP server on {}:{}", bind, port, err);
            httpServer = null;
            return false;
        }
    }

    private static synchronized void stopHttpServer() {
        if (httpServer != null) {
            httpServer.stop();
            httpServer = null;
            HowToGo.LOGGER.info("[HowToGo] export | HTTP server stopped.");
        }
    }

    private static void onRegisterCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        int perm = RoadSyncConfig.webExportCommandPermissionLevel();

        dispatcher.register(Commands.literal("htgexport")
            .requires(source -> source.hasPermission(perm))
            .executes(ctx -> statusCommand(ctx.getSource()))
            .then(Commands.literal("status").executes(ctx -> statusCommand(ctx.getSource())))
            .then(Commands.literal("refresh").executes(ctx -> refreshCommand(ctx.getSource(), false)))
            .then(Commands.literal("now").executes(ctx -> refreshCommand(ctx.getSource(), false)))
            .then(Commands.literal("full").executes(ctx -> refreshCommand(ctx.getSource(), true)))
            .then(Commands.literal("start").executes(ctx -> startCommand(ctx.getSource())))
            .then(Commands.literal("stop").executes(ctx -> stopCommand(ctx.getSource()))));

        dispatcher.register(Commands.literal("tfghelper")
            .requires(source -> source.hasPermission(perm))
            .executes(ctx -> statusCommand(ctx.getSource()))
            .then(Commands.literal("status").executes(ctx -> statusCommand(ctx.getSource())))
            .then(Commands.literal("refresh").executes(ctx -> refreshCommand(ctx.getSource(), false))));
    }

    private static int statusCommand(CommandSourceStack source) {
        HelperHttpServer srv = httpServer;
        boolean running = srv != null && srv.isRunning();
        String bind = running ? srv.getBindAddress() : RoadSyncConfig.webExportBindAddress();
        int port = running ? srv.getBoundPort() : RoadSyncConfig.webExportPort();
        String auth = RoadSyncConfig.webExportAuthToken().isBlank() ? "open" : "bearer";
        String boundsDesc = RoadSyncConfig.webExportBoundsEnabled()
            ? ExportBounds.of(
                RoadSyncConfig.webExportBoundsMinX(), RoadSyncConfig.webExportBoundsMaxX(),
                RoadSyncConfig.webExportBoundsMinZ(), RoadSyncConfig.webExportBoundsMaxZ()).signature()
            : "off";
        String nearRoadsDesc = RoadSyncConfig.webExportOnlyRegionsNearRoads()
            ? ("pad=" + RoadSyncConfig.webExportRoadTilePaddingRegions())
            : "off";

        String webUrlDesc = RoadSyncConfig.isOutboundPushEnabled() ? RoadSyncConfig.webAppUrl() : "off(pull)";
        String chatBridgeDesc = RoadSyncConfig.chatBridgeEnabled()
            ? ("on(mode=" + RoadSyncConfig.chatTransportMode()
                + ",buf=" + RoadSyncConfig.chatBufferSize()
                + ",sys=" + RoadSyncConfig.chatBridgeSystemEvents() + ")")
            : "off";

        source.sendSuccess(() -> Component.literal(String.format(
            "[HowToGo] export-http: %s (%s:%d, protocol=v%d, auth=%s, TFGT v3 512x512 + roadmap + admin-map) | interval=%ds | bounds=%s | nearRoads=%s | chatBridge=%s | entitlements=%s | outbound=%s | refreshing=%s",
            running ? "running" : "stopped",
            bind,
            port,
            HelperHttpServer.PROTOCOL_VERSION,
            auth,
            RoadSyncConfig.webExportSnapshotIntervalSeconds(),
            boundsDesc,
            nearRoadsDesc,
            chatBridgeDesc,
            RoadSyncConfig.entitlementsEnabled() ? "on" : "off",
            webUrlDesc,
            SNAPSHOT_RUNNING.get()
        )), false);

        RefreshSummary summary = lastSummary;
        if (summary != null) {
            source.sendSuccess(() -> Component.literal(summary.formatLine()), false);
        }
        return 1;
    }

    private static int startCommand(CommandSourceStack source) {
        if (httpServer != null && httpServer.isRunning()) {
            source.sendSuccess(() -> Component.literal(String.format(
                "[HowToGo] export-http already running on %s:%d",
                httpServer.getBindAddress(), httpServer.getBoundPort())), false);
            return 1;
        }
        if (!startHttpServer()) {
            source.sendFailure(Component.literal("[HowToGo] Failed to start export HTTP server; check server logs."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal(String.format(
            "[HowToGo] Export HTTP server listening on http://%s:%d",
            httpServer.getBindAddress(), httpServer.getBoundPort())), true);
        return 1;
    }

    private static int stopCommand(CommandSourceStack source) {
        if (httpServer == null || !httpServer.isRunning()) {
            source.sendFailure(Component.literal("[HowToGo] Export HTTP server is not running."));
            return 0;
        }
        stopHttpServer();
        source.sendSuccess(() -> Component.literal("[HowToGo] Export HTTP server stopped."), true);
        return 1;
    }

    private static int refreshCommand(CommandSourceStack source, boolean clearCaches) {
        HelperHttpServer active = httpServer;
        if (active == null || !active.isRunning()) {
            source.sendFailure(Component.literal("[HowToGo] Export HTTP server is not running (run /htgexport start or enable [web_export])."));
            return 0;
        }
        if (!SNAPSHOT_RUNNING.compareAndSet(false, true)) {
            source.sendFailure(Component.literal("[HowToGo] Snapshot refresh is already running."));
            return 0;
        }

        UUID requesterUuid = source.getEntity() instanceof ServerPlayer player ? player.getUUID() : null;
        source.sendSuccess(() -> Component.literal(clearCaches
            ? "[HowToGo] Clearing caches and rebuilding TFGT v3 + roadmap + admin-map snapshots..."
            : "[HowToGo] Starting TFGT v3 + roadmap + admin-map snapshot refresh..."), true);

        CompletableFuture.runAsync(() -> {
            long startNs = System.nanoTime();
            try {
                if (clearCaches) {
                    ForgeBlockMetadataResolver.INSTANCE.clearCache();
                    active.clearCache();
                }
                int written = active.triggerSnapshotNow();
                long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
                RefreshSummary summary = new RefreshSummary(System.currentTimeMillis(), durationMs, written, null);
                lastSummary = summary;
                HowToGo.LOGGER.info("[HowToGo] {}", summary.formatLine());
                notifyRequester(requesterUuid, "[HowToGo] " + summary.formatLine());
            } catch (Throwable err) {
                long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
                String msg = err.getMessage() != null ? err.getMessage() : err.toString();
                RefreshSummary summary = new RefreshSummary(System.currentTimeMillis(), durationMs, 0, msg);
                lastSummary = summary;
                HowToGo.LOGGER.warn("[HowToGo] export refresh failed after {} ms: {}", durationMs, msg, err);
                notifyRequester(requesterUuid, "[HowToGo] export refresh failed: " + msg);
            } finally {
                SNAPSHOT_RUNNING.set(false);
            }
        });
        return 1;
    }

    private static void notifyRequester(UUID playerUuid, String text) {
        MinecraftServer server = activeServer;
        if (playerUuid == null || server == null) {
            return;
        }
        server.execute(() -> {
            ServerPlayer player = server.getPlayerList().getPlayer(playerUuid);
            if (player != null) {
                player.sendSystemMessage(Component.literal(text));
            }
        });
    }

    private static String resolveModVersion() {
        try {
            if (ModList.get() != null) {
                return ModList.get().getModContainerById(HowToGo.MODID)
                    .map(container -> container.getModInfo().getVersion().toString())
                    .orElse("unknown");
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    private record RefreshSummary(long timestampMs, long durationMs, int writtenRegions, String error) {
        String formatLine() {
            if (error != null) {
                return String.format("export refresh failed after %d ms: %s", durationMs, error);
            }
            return String.format("export refresh finished in %d ms: %d TFGT v3 region(s) + JSON snapshots cached",
                durationMs, writtenRegions);
        }
    }
}
