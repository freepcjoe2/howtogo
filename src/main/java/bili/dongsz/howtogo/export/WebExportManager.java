package bili.dongsz.howtogo.export;

import bili.dongsz.howtogo.HowToGo;
import bili.dongsz.howtogo.place.AddressFormatMode;
import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.ResolvedPlaceAddress;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.road.RoadNode;
import bili.dongsz.howtogo.road.RoadSegment;
import bili.dongsz.howtogo.road.RoadStorage;
import bili.dongsz.howtogo.sync.RoadSyncCodec;
import bili.dongsz.howtogo.sync.RoadSyncConfig;
import bili.dongsz.howtogo.sync.RoadSyncServer;
import bili.dongsz.howtogo.webmap.RoadMapSnapshot;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Schedules and executes periodic (default 2h) incremental exports of world landscape tiles
 * and server road networks over HTTPS to external hosts (such as Cloudflare Worker + D1).
 * Dedicated-server safe: zero client-class imports.
 */
public final class WebExportManager {

    private static final String STATE_FILENAME = "web_export_state.json";
    private static final Pattern MCA_NAME = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.mca$");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static final AtomicBoolean EXPORT_RUNNING = new AtomicBoolean(false);

    private static MinecraftServer activeServer;
    private static ExecutorService executor;
    private static int ticksUntilNextRun;
    private static boolean registered;

    private static volatile RunSummary lastSummary;

    private WebExportManager() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        MinecraftForge.EVENT_BUS.addListener(WebExportManager::onServerStarted);
        MinecraftForge.EVENT_BUS.addListener(WebExportManager::onServerStopping);
        MinecraftForge.EVENT_BUS.addListener(WebExportManager::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(WebExportManager::onRegisterCommands);
    }

    private static synchronized void onServerStarted(ServerStartedEvent event) {
        activeServer = event.getServer();
        EXPORT_RUNNING.set(false);
        executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "HowToGo-web-export");
            t.setDaemon(true);
            return t;
        });
        int delay = RoadSyncConfig.webExportStartupDelaySeconds();
        ticksUntilNextRun = delay > 0 ? delay * 20 : intervalTicks();
    }

    private static synchronized void onServerStopping(ServerStoppingEvent event) {
        activeServer = null;
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        EXPORT_RUNNING.set(false);
    }

    private static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || activeServer == null || !RoadSyncConfig.webExportEnabled()) {
            return;
        }
        if (EXPORT_RUNNING.get()) {
            return;
        }
        if (--ticksUntilNextRun <= 0) {
            ticksUntilNextRun = intervalTicks();
            triggerExport(false, null);
        }
    }

    private static void onRegisterCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal("htgexport")
                .requires(source -> source.hasPermission(RoadSyncConfig.webExportCommandPermissionLevel()))
                .executes(ctx -> statusCommand(ctx.getSource()))
                .then(Commands.literal("status")
                        .executes(ctx -> statusCommand(ctx.getSource())))
                .then(Commands.literal("now")
                        .executes(ctx -> triggerCommand(ctx.getSource(), false)))
                .then(Commands.literal("full")
                        .executes(ctx -> triggerCommand(ctx.getSource(), true))));
    }

    private static int statusCommand(CommandSourceStack source) {
        boolean enabled = RoadSyncConfig.webExportEnabled();
        String endpoint = RoadSyncConfig.webExportEndpointUrl();
        String shownEndpoint = endpoint.isBlank() ? "(unset)" : endpoint;
        String boundsDesc = RoadSyncConfig.webExportBoundsEnabled()
                ? RegionLandscapeRenderer.BlockBounds.of(
                        RoadSyncConfig.webExportBoundsMinX(), RoadSyncConfig.webExportBoundsMaxX(),
                        RoadSyncConfig.webExportBoundsMinZ(), RoadSyncConfig.webExportBoundsMaxZ()).signature()
                : "off";
        String nearRoadsDesc = RoadSyncConfig.webExportOnlyRegionsNearRoads()
                ? ("pad=" + RoadSyncConfig.webExportRoadTilePaddingRegions())
                : "off";
        source.sendSuccess(() -> Component.literal(String.format(
                "[HowToGo] web-export: %s | endpoint=%s | interval=%dm | bounds=%s | nearRoads=%s | running=%s",
                enabled ? "enabled" : "disabled",
                shownEndpoint,
                RoadSyncConfig.webExportIntervalMinutes(),
                boundsDesc,
                nearRoadsDesc,
                EXPORT_RUNNING.get())), false);
        RunSummary summary = lastSummary;
        if (summary != null) {
            source.sendSuccess(() -> Component.literal(summary.formatLine()), false);
        }
        return 1;
    }

    private static int triggerCommand(CommandSourceStack source, boolean forceFull) {
        if (activeServer == null) {
            source.sendFailure(Component.literal("[HowToGo] web-export: server is not active"));
            return 0;
        }
        String endpoint = RoadSyncConfig.webExportEndpointUrl();
        try {
            WebExportUploader.normalizeAndValidateEndpoint(endpoint, RoadSyncConfig.webExportAllowInsecureHttp());
        } catch (IllegalArgumentException invalid) {
            source.sendFailure(Component.literal("[HowToGo] web-export configuration error: " + invalid.getMessage()));
            return 0;
        }
        if (!RoadSyncConfig.webExportLandscape() && !RoadSyncConfig.webExportRoads()
                && !RoadSyncConfig.webExportDivisions()) {
            source.sendFailure(Component.literal("[HowToGo] web-export: export_landscape, export_roads, and export_divisions are all disabled"));
            return 0;
        }
        UUID requesterUuid = source.getEntity() instanceof ServerPlayer player ? player.getUUID() : null;
        if (!triggerExport(forceFull, requesterUuid)) {
            source.sendFailure(Component.literal("[HowToGo] web-export is already running"));
            return 0;
        }
        ticksUntilNextRun = intervalTicks();
        source.sendSuccess(() -> Component.literal(
                forceFull ? "[HowToGo] Started full HTTPS web export..." : "[HowToGo] Started incremental HTTPS web export..."), true);
        return 1;
    }

    private static int intervalTicks() {
        return Math.max(1, RoadSyncConfig.webExportIntervalMinutes()) * 60 * 20;
    }

    /** Captures immutable server-thread inputs and submits the export job to the background worker. */
    private static boolean triggerExport(boolean forceFull, UUID notifyPlayerUuid) {
        MinecraftServer server = activeServer;
        ExecutorService exec = executor;
        if (server == null || exec == null || exec.isShutdown()) {
            return false;
        }
        if (!EXPORT_RUNNING.compareAndSet(false, true)) {
            return false;
        }

        ExportJobInput input;
        try {
            input = captureJobInput(server, forceFull, notifyPlayerUuid);
        } catch (RuntimeException e) {
            EXPORT_RUNNING.set(false);
            HowToGo.LOGGER.warn("[HowToGo] web-export | failed to snapshot server state: {}", e.toString());
            return false;
        }

        try {
            exec.submit(() -> runExportJob(input));
            return true;
        } catch (RuntimeException rejected) {
            EXPORT_RUNNING.set(false);
            return false;
        }
    }

    private static ExportJobInput captureJobInput(MinecraftServer server, boolean forceFull, UUID notifyPlayerUuid) {
        String worldName = server.getWorldData().getLevelName();
        Path worldRoot = server.getWorldPath(LevelResource.ROOT);
        List<String> configured = RoadSyncConfig.webExportDimensions();
        Set<String> filter = configured.isEmpty() ? null : new HashSet<>(configured);

        List<DimensionTarget> targets = new ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            String dimId = level.dimension().location().toString();
            if (filter != null && !filter.contains(dimId)) {
                continue;
            }
            Path regionDir = DimensionType.getStorageFolder(level.dimension(), worldRoot).resolve("region");
            targets.add(new DimensionTarget(
                    dimId,
                    RoadSyncCodec.sanitizeDimension(dimId),
                    regionDir,
                    level.dimensionType().hasCeiling()));
        }

        boolean exportLandscape = RoadSyncConfig.webExportLandscape();
        boolean exportRoads = RoadSyncConfig.webExportRoads();
        boolean exportDivisions = RoadSyncConfig.webExportDivisions();
        boolean onlyNearRoads = RoadSyncConfig.webExportOnlyRegionsNearRoads();
        Map<String, RoadSyncServer.ExportedRoadData> roadSnapshots =
                (exportRoads || exportDivisions || onlyNearRoads)
                        ? RoadSyncServer.snapshotRoadsForExport()
                        : Map.of();

        RegionLandscapeRenderer.BlockBounds bounds = RoadSyncConfig.webExportBoundsEnabled()
                ? RegionLandscapeRenderer.BlockBounds.of(
                        RoadSyncConfig.webExportBoundsMinX(),
                        RoadSyncConfig.webExportBoundsMaxX(),
                        RoadSyncConfig.webExportBoundsMinZ(),
                        RoadSyncConfig.webExportBoundsMaxZ())
                : null;

        return new ExportJobInput(
                forceFull,
                System.currentTimeMillis(),
                worldName,
                targets,
                roadSnapshots,
                RoadSyncConfig.webExportEndpointUrl(),
                RoadSyncConfig.webExportAuthToken(),
                RoadSyncConfig.webExportAllowInsecureHttp(),
                RoadSyncConfig.webExportRequestTimeoutSeconds(),
                exportLandscape,
                exportRoads,
                exportDivisions,
                RoadSyncConfig.webExportMaxTileRadiusRegions(),
                bounds,
                onlyNearRoads,
                RoadSyncConfig.webExportRoadTilePaddingRegions(),
                RoadSyncServer.serverDirectory().resolve(STATE_FILENAME),
                notifyPlayerUuid);
    }

    private static void runExportJob(ExportJobInput job) {
        long startNs = System.nanoTime();
        int uploadedTiles = 0;
        int skippedTiles = 0;
        int uploadedRoads = 0;

        try {
            WebExportUploader uploader = new WebExportUploader(
                    job.endpointUrl, job.authToken, job.allowInsecureHttp, job.requestTimeoutSeconds);

            if (!job.exportLandscape && !job.exportRoads && !job.exportDivisions) {
                HowToGo.LOGGER.warn("[HowToGo] web-export | export_landscape, export_roads, and export_divisions are false; skipping");
                return;
            }

            String boundsSig = buildFilterSignature(job);
            WebExportState state = job.forceFull
                    ? WebExportState.fresh(uploader.baseUrl(), boundsSig)
                    : WebExportState.load(job.stateFile, uploader.baseUrl(), boundsSig);
            Function<String, RegionLandscapeRenderer.BlockSurface> blockResolver =
                    RegionLandscapeRenderer.registryResolver();

            List<Map<String, Object>> manifestDimensions = new ArrayList<>(job.targets.size());

            for (DimensionTarget target : job.targets) {
                checkNotInterrupted();
                WebExportState.DimensionState dimState = state.dimension(target.dimensionId);
                Map<String, Object> dimManifest = new LinkedHashMap<>();
                dimManifest.put("id", target.dimensionId);
                dimManifest.put("slug", target.slug);

                RoadSyncServer.ExportedRoadData roadData = job.roadSnapshots.get(target.dimensionId);
                RoadNetwork filteredNetwork = null;
                if (roadData != null) {
                    RoadNetwork parsed = RoadStorage.parseJson(
                            new String(roadData.rawBytes(), StandardCharsets.UTF_8));
                    filteredNetwork = filterNetworkByBounds(parsed, job.bounds);
                }

                if (job.exportLandscape) {
                    Set<String> allowedRegions = job.onlyRegionsNearRoads
                            ? regionsNearNetwork(filteredNetwork, job.roadTilePaddingRegions)
                            : null;
                    LandscapeResult landscape = exportLandscapeForDimension(
                            target, dimState, uploader, blockResolver,
                            job.maxTileRadiusRegions, job.bounds, allowedRegions, job.forceFull);
                    uploadedTiles += landscape.uploadedCount;
                    skippedTiles += landscape.skippedCount;
                    dimManifest.put("landscape", landscape.toManifestMap(target.slug));
                }

                if (job.exportRoads || job.exportDivisions) {
                    if (filteredNetwork != null) {
                        RoadNetwork exportedNetwork = selectExportNetwork(
                                filteredNetwork, job.exportRoads, job.exportDivisions);
                        RoadExportResult roadResult = exportRoadsForDimension(
                                target, exportedNetwork, dimState, uploader,
                                job.worldName, job.exportStartMs, job.forceFull);
                        if (roadResult.uploaded) {
                            uploadedRoads++;
                        }
                        dimManifest.put("roads", roadResult.toManifestMap(target.slug));
                    } else {
                        dimManifest.put("roads", null);
                    }
                }

                manifestDimensions.add(dimManifest);
                state.save(job.stateFile);
            }

            checkNotInterrupted();
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("protocolVersion", 1);
            manifest.put("exportedAtMs", job.exportStartMs);
            manifest.put("exportedAtIso", Instant.ofEpochMilli(job.exportStartMs).toString());
            manifest.put("worldName", job.worldName);
            manifest.put("tileSize", RegionLandscapeRenderer.TILE_SIZE);
            manifest.put("blocksPerPixel", 1);
            if (job.bounds != null) {
                Map<String, Integer> boundsMap = new LinkedHashMap<>();
                boundsMap.put("minX", job.bounds.minX());
                boundsMap.put("maxX", job.bounds.maxX());
                boundsMap.put("minZ", job.bounds.minZ());
                boundsMap.put("maxZ", job.bounds.maxZ());
                manifest.put("bounds", boundsMap);
            }
            manifest.put("dimensions", manifestDimensions);

            byte[] manifestBytes = GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8);
            String manifestSha = RoadSyncCodec.sha256Hex(manifestBytes);
            uploader.putManifest(manifestBytes, manifestSha);

            state.lastExportEpochMs = job.exportStartMs;
            state.save(job.stateFile);

            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            RunSummary summary = new RunSummary(job.exportStartMs, durationMs, uploadedTiles, skippedTiles, uploadedRoads, null);
            lastSummary = summary;
            HowToGo.LOGGER.info("[HowToGo] {}", summary.formatLine());
            notifyRequester(job.notifyPlayerUuid, "[HowToGo] " + summary.formatLine(), false);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            HowToGo.LOGGER.info("[HowToGo] web-export | cancelled on server shutdown");
        } catch (Throwable t) {
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            String err = t.getMessage() != null ? t.getMessage() : t.toString();
            RunSummary summary = new RunSummary(job.exportStartMs, durationMs, uploadedTiles, skippedTiles, uploadedRoads, err);
            lastSummary = summary;
            HowToGo.LOGGER.warn("[HowToGo] web-export failed after {} ms: {}", durationMs, err);
            notifyRequester(job.notifyPlayerUuid, "[HowToGo] web-export failed: " + err, true);
        } finally {
            EXPORT_RUNNING.set(false);
        }
    }

    private static LandscapeResult exportLandscapeForDimension(
            DimensionTarget target,
            WebExportState.DimensionState dimState,
            WebExportUploader uploader,
            Function<String, RegionLandscapeRenderer.BlockSurface> blockResolver,
            int maxTileRadius,
            RegionLandscapeRenderer.BlockBounds bounds,
            Set<String> allowedRegions,
            boolean forceFull) throws IOException, InterruptedException {

        List<RegionFileRef> regions = scanRegionFiles(target.regionDir, maxTileRadius, bounds, allowedRegions);
        List<ManifestTile> tiles = new ArrayList<>(regions.size());
        Set<String> presentKeys = new HashSet<>(regions.size());
        int uploaded = 0;
        int skipped = 0;

        for (RegionFileRef ref : regions) {
            checkNotInterrupted();
            String key = WebExportState.tileKey(ref.rx, ref.rz);
            presentKeys.add(key);

            long mtime = Files.getLastModifiedTime(ref.path).toMillis();
            long size = Files.size(ref.path);
            WebExportState.TileState cached = dimState.tiles.get(key);

            if (!forceFull && cached != null && cached.mcaLastModified == mtime
                    && cached.mcaSize == size && cached.pngSha256 != null && cached.pngBytes > 0) {
                tiles.add(new ManifestTile(ref.rx, ref.rz, cached.pngSha256, cached.pngBytes));
                skipped++;
                continue;
            }

            RegionLandscapeRenderer.RenderedTile rendered = RegionLandscapeRenderer.renderRegion(
                    ref.path, ref.rx, ref.rz, target.hasCeiling, blockResolver, bounds);
            if (rendered == null) {
                dimState.tiles.remove(key);
                continue;
            }

            boolean needsUpload = forceFull || cached == null || !rendered.sha256().equals(cached.pngSha256);
            if (needsUpload) {
                uploader.putTile(target.slug, rendered.rx(), rendered.rz(), rendered.pngBytes(), rendered.sha256());
                uploaded++;
            } else {
                skipped++;
            }

            dimState.tiles.put(key, new WebExportState.TileState(mtime, size, rendered.sha256(), rendered.pngBytes().length));
            tiles.add(new ManifestTile(rendered.rx(), rendered.rz(), rendered.sha256(), rendered.pngBytes().length));
        }

        dimState.tiles.keySet().retainAll(presentKeys);
        return new LandscapeResult(tiles, uploaded, skipped);
    }

    private static RoadExportResult exportRoadsForDimension(
            DimensionTarget target,
            RoadNetwork network,
            WebExportState.DimensionState dimState,
            WebExportUploader uploader,
            String worldName,
            long exportStartMs,
            boolean forceFull) throws IOException, InterruptedException {

        List<RoadMapSnapshot.Place> poiPlaces = extractPoiPlaces(network);
        RoadMapSnapshot snapshot = RoadMapSnapshot.of(
                worldName, target.dimensionId, network, Map.of(), List.of(), RoadMapSnapshot.DARK_THEME, poiPlaces);
        byte[] snapshotBytes = snapshot.toJson(exportStartMs).getBytes(StandardCharsets.UTF_8);
        String snapshotSha = RoadSyncCodec.sha256Hex(snapshotBytes);

        boolean uploaded = false;
        if (forceFull || !snapshotSha.equals(dimState.roadsSha256)) {
            uploader.putRoads(target.slug, snapshotBytes, snapshotSha);
            dimState.roadsSha256 = snapshotSha;
            uploaded = true;
        }
        return new RoadExportResult(snapshotSha, snapshotBytes.length,
                network.nodeCount(), network.segmentCount(), network.divisionCount(), uploaded);
    }

    private static RoadNetwork selectExportNetwork(RoadNetwork source,
                                                     boolean exportRoads,
                                                     boolean exportDivisions) {
        if (exportRoads && exportDivisions) {
            return source;
        }
        RoadNetwork selected = new RoadNetwork();
        if (exportRoads) {
            for (RoadNode node : source.nodes()) {
                selected.putNode(node.copy());
            }
            for (RoadSegment seg : source.segments()) {
                selected.putSegment(seg.copy());
            }
        }
        if (exportDivisions) {
            for (AdminDivision div : source.divisions()) {
                selected.putDivision(div.copy());
            }
        }
        return selected;
    }

    private static String buildFilterSignature(ExportJobInput job) {
        return (job.bounds != null ? job.bounds.signature() : "")
                + "|near=" + job.onlyRegionsNearRoads
                + "|pad=" + job.roadTilePaddingRegions
                + "|rad=" + job.maxTileRadiusRegions
                + "|roads=" + job.exportRoads
                + "|divs=" + job.exportDivisions;
    }

    /**
     * Returns a deep-copied subset of source containing only segments and POIs intersecting bounds
     * (plus endpoint nodes of kept segments). Returns source unchanged when bounds is null.
     */
    public static RoadNetwork filterNetworkByBounds(RoadNetwork source, RegionLandscapeRenderer.BlockBounds bounds) {
        if (source == null || bounds == null) {
            return source;
        }
        RoadNetwork filtered = new RoadNetwork();
        Set<Integer> keepNodeIds = new HashSet<>();

        for (RoadSegment seg : source.segments()) {
            boolean inside = false;
            int n = seg.vertexCount();
            for (int i = 0; i < n; i++) {
                if (bounds.contains(seg.x(i), seg.z(i))) {
                    inside = true;
                    break;
                }
            }
            if (!inside && seg.fromNode() != RoadSegment.NO_NODE) {
                RoadNode from = source.node(seg.fromNode());
                if (from != null && bounds.contains(from.x(), from.z())) {
                    inside = true;
                }
            }
            if (!inside && seg.toNode() != RoadSegment.NO_NODE) {
                RoadNode to = source.node(seg.toNode());
                if (to != null && bounds.contains(to.x(), to.z())) {
                    inside = true;
                }
            }
            if (!inside) {
                continue;
            }
            filtered.putSegment(seg.copy());
            if (seg.fromNode() != RoadSegment.NO_NODE) {
                keepNodeIds.add(seg.fromNode());
            }
            if (seg.toNode() != RoadSegment.NO_NODE) {
                keepNodeIds.add(seg.toNode());
            }
        }

        for (RoadNode node : source.nodes()) {
            if (keepNodeIds.contains(node.id())
                    || (node.type() == RoadNode.Type.POI && bounds.contains(node.x(), node.z()))) {
                filtered.putNode(node.copy());
            }
        }
        for (AdminDivision div : source.divisions()) {
            if (div.hasChunks()) {
                Set<Long> keptChunks = new LinkedHashSet<>();
                for (long key : div.chunks()) {
                    int cMinX = AdminDivision.chunkX(key) * 16;
                    int cMinZ = AdminDivision.chunkZ(key) * 16;
                    if (cMinX + 15 >= bounds.minX() && cMinX <= bounds.maxX()
                            && cMinZ + 15 >= bounds.minZ() && cMinZ <= bounds.maxZ()) {
                        keptChunks.add(key);
                    }
                }
                if (!keptChunks.isEmpty()) {
                    filtered.putDivision(div.withChunks(keptChunks));
                }
            } else if (div.hasArea()) {
                if (div.maxX() >= bounds.minX() && div.minX() <= bounds.maxX()
                        && div.maxZ() >= bounds.minZ() && div.minZ() <= bounds.maxZ()) {
                    filtered.putDivision(div.copy());
                }
            }
        }
        for (AdminDivision div : new ArrayList<>(filtered.divisions())) {
            if (div.hasParent() && filtered.division(div.parentId()) == null) {
                filtered.putDivision(div.withParentId(0));
            }
        }
        return filtered;
    }

    /**
     * Collects "rx,rz" region tile keys touched by any segment vertex or node in network, expanded
     * by paddingRegions in both X and Z.
     */
    public static Set<String> regionsNearNetwork(RoadNetwork network, int paddingRegions) {
        if (network == null) {
            return Set.of();
        }
        int pad = Math.max(0, paddingRegions);
        Set<String> allowed = new HashSet<>();
        for (RoadNode node : network.nodes()) {
            addRegionWithPadding(allowed, node.x(), node.z(), pad);
        }
        for (RoadSegment seg : network.segments()) {
            int n = seg.vertexCount();
            for (int i = 0; i < n; i++) {
                addRegionWithPadding(allowed, seg.x(i), seg.z(i), pad);
            }
        }
        return allowed;
    }

    private static void addRegionWithPadding(Set<String> target, int wx, int wz, int pad) {
        int baseRx = Math.floorDiv(wx, RegionLandscapeRenderer.TILE_SIZE);
        int baseRz = Math.floorDiv(wz, RegionLandscapeRenderer.TILE_SIZE);
        for (int drx = -pad; drx <= pad; drx++) {
            for (int drz = -pad; drz <= pad; drz++) {
                target.add(WebExportState.tileKey(baseRx + drx, baseRz + drz));
            }
        }
    }

    private static List<RoadMapSnapshot.Place> extractPoiPlaces(RoadNetwork network) {
        List<RoadMapSnapshot.Place> places = new ArrayList<>();
        for (RoadNode node : network.nodes()) {
            if (node.type() != RoadNode.Type.POI) {
                continue;
            }
            ResolvedPlaceAddress resolved = ResolvedPlaceAddress.resolve(
                    network, node.x(), node.z(), 32.0, node.address(), null);
            RoadMapSnapshot.Address snapshotAddr = resolved.hasStructuredFields()
                    ? new RoadMapSnapshot.Address(
                            resolved.streetNumber(),
                            resolved.street(),
                            resolved.district(),
                            resolved.city(),
                            resolved.province(),
                            resolved.region(),
                            resolved.format(AddressFormatMode.WESTERN_COMMA, false),
                            resolved.format(AddressFormatMode.EASTERN_HIERARCHY, true))
                    : null;
            places.add(new RoadMapSnapshot.Place(
                    Integer.toString(node.id()),
                    node.name(),
                    node.x(),
                    node.y(),
                    node.z(),
                    node.placeKind().name(),
                    "howtogo",
                    List.of(),
                    false,
                    "",
                    false,
                    snapshotAddr));
        }
        return places;
    }

    private static List<RegionFileRef> scanRegionFiles(Path regionDir, int maxTileRadius,
                                                       RegionLandscapeRenderer.BlockBounds bounds,
                                                       Set<String> allowedRegions) {
        if (regionDir == null || !Files.isDirectory(regionDir)) {
            return List.of();
        }
        List<RegionFileRef> refs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(regionDir)) {
            for (Path path : stream.toList()) {
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                Matcher m = MCA_NAME.matcher(path.getFileName().toString());
                if (!m.matches()) {
                    continue;
                }
                try {
                    int rx = Integer.parseInt(m.group(1));
                    int rz = Integer.parseInt(m.group(2));
                    if (maxTileRadius > 0 && Math.max(Math.abs(rx), Math.abs(rz)) > maxTileRadius) {
                        continue;
                    }
                    if (bounds != null && !bounds.intersectsRegion(rx, rz)) {
                        continue;
                    }
                    if (allowedRegions != null && !allowedRegions.contains(WebExportState.tileKey(rx, rz))) {
                        continue;
                    }
                    refs.add(new RegionFileRef(rx, rz, path));
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (IOException e) {
            HowToGo.LOGGER.warn("[HowToGo] web-export | could not list {}: {}", regionDir, e.toString());
        }
        refs.sort(Comparator.comparingInt(RegionFileRef::rx).thenComparingInt(RegionFileRef::rz));
        return refs;
    }

    private static void notifyRequester(UUID playerUuid, String text, boolean error) {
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

    private static void checkNotInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("web-export interrupted");
        }
    }

    private record DimensionTarget(String dimensionId, String slug, Path regionDir, boolean hasCeiling) {
    }

    private record RegionFileRef(int rx, int rz, Path path) {
    }

    private record ManifestTile(int rx, int rz, String sha256, int bytes) {
    }

    private record LandscapeResult(List<ManifestTile> tiles, int uploadedCount, int skippedCount) {
        Map<String, Object> toManifestMap(String dimSlug) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("tilePattern", "dimensions/" + dimSlug + "/tiles/{rx}/{rz}.png");
            out.put("tileCount", tiles.size());
            if (!tiles.isEmpty()) {
                int minRx = Integer.MAX_VALUE;
                int maxRx = Integer.MIN_VALUE;
                int minRz = Integer.MAX_VALUE;
                int maxRz = Integer.MIN_VALUE;
                List<Map<String, Object>> list = new ArrayList<>(tiles.size());
                for (ManifestTile t : tiles) {
                    minRx = Math.min(minRx, t.rx);
                    maxRx = Math.max(maxRx, t.rx);
                    minRz = Math.min(minRz, t.rz);
                    maxRz = Math.max(maxRz, t.rz);
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("rx", t.rx);
                    entry.put("rz", t.rz);
                    entry.put("sha256", t.sha256);
                    entry.put("bytes", t.bytes);
                    list.add(entry);
                }
                out.put("minRx", minRx);
                out.put("maxRx", maxRx);
                out.put("minRz", minRz);
                out.put("maxRz", maxRz);
                out.put("tiles", list);
            } else {
                out.put("tiles", List.of());
            }
            return out;
        }
    }

    private record RoadExportResult(String sha256, int bytes, int nodes, int segments,
                                    int divisions, boolean uploaded) {
        Map<String, Object> toManifestMap(String dimSlug) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("path", "dimensions/" + dimSlug + "/roads.json");
            out.put("sha256", sha256);
            out.put("bytes", bytes);
            out.put("nodes", nodes);
            out.put("segments", segments);
            out.put("divisions", divisions);
            return out;
        }
    }

    private record ExportJobInput(
            boolean forceFull,
            long exportStartMs,
            String worldName,
            List<DimensionTarget> targets,
            Map<String, RoadSyncServer.ExportedRoadData> roadSnapshots,
            String endpointUrl,
            String authToken,
            boolean allowInsecureHttp,
            int requestTimeoutSeconds,
            boolean exportLandscape,
            boolean exportRoads,
            boolean exportDivisions,
            int maxTileRadiusRegions,
            RegionLandscapeRenderer.BlockBounds bounds,
            boolean onlyRegionsNearRoads,
            int roadTilePaddingRegions,
            Path stateFile,
            UUID notifyPlayerUuid) {
    }

    private record RunSummary(long timestampMs, long durationMs, int uploadedTiles, int skippedTiles,
                              int uploadedRoads, String error) {
        String formatLine() {
            if (error != null) {
                return String.format("web-export failed after %d ms (tiles uploaded=%d, skipped=%d): %s",
                        durationMs, uploadedTiles, skippedTiles, error);
            }
            return String.format("web-export finished in %d ms: %d tile(s) uploaded, %d skipped, %d road dimension(s) uploaded",
                    durationMs, uploadedTiles, skippedTiles, uploadedRoads);
        }
    }
}
