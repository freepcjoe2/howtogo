package bili.dongsz.howtogo;

import bili.dongsz.howtogo.api.ApiBootstrap;
import bili.dongsz.howtogo.api.ClientScheduler;
import bili.dongsz.howtogo.client.AddonRoadStore;
import bili.dongsz.howtogo.client.AutoSelfTest;
import bili.dongsz.howtogo.client.MapFilterOverlay;
import bili.dongsz.howtogo.client.MtrClientData;
import bili.dongsz.howtogo.client.MtrOverlayToggles;
import bili.dongsz.howtogo.client.Narration;
import bili.dongsz.howtogo.client.NavHudRenderer;
import bili.dongsz.howtogo.client.NavMapMode;
import bili.dongsz.howtogo.client.Navigation;
import bili.dongsz.howtogo.client.PlaceDetailStore;
import bili.dongsz.howtogo.client.RailTrackStore;
import bili.dongsz.howtogo.client.RoadEditHandler;
import bili.dongsz.howtogo.client.RoadEditSession;
import bili.dongsz.howtogo.client.RoadLayer;
import bili.dongsz.howtogo.client.RoadStore;
import bili.dongsz.howtogo.client.RoadWeaverLayer;
import bili.dongsz.howtogo.client.TransitLineStore;
import bili.dongsz.howtogo.export.WebExportManager;
import bili.dongsz.howtogo.store.RoutePreferenceStore;
import bili.dongsz.howtogo.sync.RoadSyncConfig;
import bili.dongsz.howtogo.sync.RoadSyncNet;
import bili.dongsz.howtogo.sync.RoadSyncServer;
import bili.dongsz.howtogo.webmap.WebMapService;
import com.mojang.logging.LogUtils;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;

/**
 * Entry point.
 * This mod is client-only: roads are stored client-side and rendering, editing and routing are all client concerns.
 */
@Mod(HowToGo.MODID)
public final class HowToGo {

    public static final String MODID = "howtogo";
    public static final Logger LOGGER = LogUtils.getLogger();

    /**
     * Writes one of the mod's own diagnostics, only when RoadConfig.debugLog() is on.
     * A diagnostic describes how the mod is working (per-second rail line, map frame cost, route arithmetic); warnings and errors stay on the logger directly.
     */
    public static void diagnostic(String format, Object... args) {
        if (FMLEnvironment.dist == Dist.CLIENT && RoadConfig.debugLog()) {
            LOGGER.info(format, args);
        }
    }

    /**
     * Writes one of the mod's ordinary progress lines, only when RoadConfig.logInfo() is on.
     * The periodic lines -- autosaves, data re-reads, route recalculations, the editing mode's on and off notes -- and the one-off lifecycle lines alike go through here, so the settings screen's log switch quiets the whole mod with one answer while warnings and errors stay on the logger directly. Diagnostics keep their own gate: turning info off never hides a line the debug switch explicitly asked for.
     */
    public static void logInfo(String format, Object... args) {
        if (FMLEnvironment.dist != Dist.CLIENT || RoadConfig.logInfo()) {
            LOGGER.info(format, args);
        }
    }

    public HowToGo(FMLJavaModLoadingContext context) {
        IEventBus modEventBus = context.getModEventBus();
        RoadSyncConfig.register(context);
        RoadSyncNet.register();
        RoadSyncServer.register();
        WebExportManager.register();
        DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClientInit.register(context, modEventBus));
    }

    private static final class ClientInit {

        private static void register(FMLJavaModLoadingContext context, IEventBus modEventBus) {
            // Xaero's render pipeline is registered only after Xaero builds its handler, so poll
            HowToGoTicks.onClientTick(RoadLayer::onClientTick);
            // Polls Xaero's Minimap for overlay registration and logs which display mode is in force
            HowToGoTicks.onClientTick(NavMapMode::onClientTick);
            // The addon API's tick jobs, in this order: drain the deferred queue, then post
            HowToGoTicks.onClientTick(ClientScheduler::tick);
            HowToGoTicks.onClientTick(ApiBootstrap::fireOnce);
            HowToGoTicks.onClientTick(RoadStore::tick);
            HowToGoTicks.onClientTick(bili.dongsz.howtogo.client.RoadSyncClient::onClientTick);
            // After the roads: the unlinked reading asks the road network which places still exist.
            HowToGoTicks.onClientTick(PlaceDetailStore::tick);
            HowToGoTicks.onClientTick(TransitLineStore::tick);
            HowToGoTicks.onClientTick(RailTrackStore::tick);
            // RoadWeaver's roads, from its client map snapshot or its own store while hosting.
            HowToGoTicks.onClientTick(RoadWeaverLayer::tick);
            HowToGoTicks.onClientTick(MtrClientData::tick);
            // Addon layers: one version comparison per source per tick, re-read only when it moves.
            HowToGoTicks.onClientTick(AddonRoadStore::tick);
            HowToGoTicks.onClientTick(RoadEditSession::tick);
            // The main screen's key is for the world rather than a screen, so it is read from the tick.
            HowToGoTicks.onClientTick(RoadEditHandler::tickMainMenuKey);
            // MTR Map Overlay sets its two map toggles only at runtime, so their last state
            HowToGoTicks.onClientTick(MtrOverlayToggles::tick);
            // The browser map's server, if the config starts it: waits for a loaded world, since
            HowToGoTicks.onClientTick(WebMapService::tick);
            HowToGoTicks.onClientTick(Navigation::tick);
            // Command deferral: a screen cannot open from inside the command that asked
            HowToGoTicks.onClientTick(HowToGoCommand::tick);
            // Client commands: opening the terminal, ending the trip and switching travel mode need no
            MinecraftForge.EVENT_BUS.addListener(HowToGoCommand::onRegisterClientCommands);
            // Ticked rather than drawn: the readout is recomputed per frame, and the HUD does not run
            HowToGoTicks.onClientTick(Narration::tick);
            // The in-game self-test when a launcher asked for one: see AutoSelfTest
            HowToGoTicks.onClientTick(AutoSelfTest::tick);
            MinecraftForge.EVENT_BUS.addListener(NavHudRenderer::onRenderGui);

            // Key edits arrive as screen events and edits as low-level input events; the paths are not
            MinecraftForge.EVENT_BUS.addListener(RoadEditHandler::onMouseButton);
            MinecraftForge.EVENT_BUS.addListener(RoadEditHandler::onMouseButtonReleased);
            MinecraftForge.EVENT_BUS.addListener(RoadEditHandler::onScreenKeyPressed);
            MinecraftForge.EVENT_BUS.addListener(RoadEditHandler::onScreenKeyReleased);
            MinecraftForge.EVENT_BUS.addListener(RoadEditHandler::onScreenOpening);
            // The map switches are a screen overlay, so nothing the map draws can cover them.
            MinecraftForge.EVENT_BUS.addListener(MapFilterOverlay::onScreenRender);
            MinecraftForge.EVENT_BUS.addListener(MapFilterOverlay::onMousePressed);
            MinecraftForge.EVENT_BUS.addListener(MapFilterOverlay::onMouseDragged);
            MinecraftForge.EVENT_BUS.addListener(MapFilterOverlay::onMouseReleased);

            modEventBus.addListener(RoadEditHandler::onRegisterKeyMappings);
            // A config save must reach the values this mod caches.
            modEventBus.addListener((ModConfigEvent.Reloading event) -> {
                Navigation.reloadConfiguredMode();
                RoutePreferenceStore.load();
                // RoadWeaverLayer bakes its source class, so a change to this key must make it re-read.
                RoadWeaverLayer.invalidate();
            });
            // Client setup runs after config is read, so this is where the configured travel mode
            modEventBus.addListener((FMLClientSetupEvent event) -> {
                Navigation.loadConfiguredMode();
                RoutePreferenceStore.load();
            });
            HowToGoConfig.registerClient(context);

            logInfo("[HowToGo] constructed");
        }
    }
}
