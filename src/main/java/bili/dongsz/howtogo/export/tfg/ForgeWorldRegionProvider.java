package bili.dongsz.howtogo.export.tfg;

import bili.dongsz.howtogo.export.ExportBounds;
import bili.dongsz.howtogo.export.MapExportPayloadBuilder;
import bili.dongsz.howtogo.export.tfg.BlockMetadataResolver.ResolvedBlock;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.road.RoadSegment;
import bili.dongsz.howtogo.road.RoadStorage;
import bili.dongsz.howtogo.sync.RoadSyncCodec;
import bili.dongsz.howtogo.sync.RoadSyncConfig;
import bili.dongsz.howtogo.sync.RoadSyncServer;
import bili.dongsz.howtogo.webmap.RoadMapSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified Forge 1.20.1 RegionProvider supplying:
 * - Full 512x512 TFGT v3 terrain regions (.mca + optional non-generating live chunk overlay)
 * - HowToGo semi-vector roadmaps (RoadMapSnapshot v3)
 * - HowToGo Administration Maps (Region > Province > City > District hierarchy + POIs)
 * Dedicated-server safe: zero client-class imports.
 */
public final class ForgeWorldRegionProvider implements RegionProvider {
    private static final Pattern MCA_PATTERN = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.mca$");

    private record MemoizedJson(String keySignature, JsonSnapshot snapshot) {}

    private record CreateRailExport(
        int version,
        List<RoadSegment> segments,
        List<MapExportPayloadBuilder.ExternalStation> stations
    ) {
        static final CreateRailExport EMPTY = new CreateRailExport(Integer.MIN_VALUE, List.of(), List.of());

        List<RoadMapSnapshot.ReadOnlyLayer> layers() {
            return segments.isEmpty()
                ? List.of()
                : List.of(new RoadMapSnapshot.ReadOnlyLayer("CREATE", segments));
        }
    }

    private final MinecraftServer server;
    private final ConcurrentHashMap<String, MemoizedJson> roadmapCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, MemoizedJson> adminMapCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CreateRailExport> createRailCache = new ConcurrentHashMap<>();

    public ForgeWorldRegionProvider(MinecraftServer server) {
        this.server = server;
    }

    public Path getSnapshotDirectory() {
        return server.getWorldPath(LevelResource.ROOT).resolve("tfgonline-cache");
    }

    @Override
    public void invalidateCaches() {
        roadmapCache.clear();
        adminMapCache.clear();
        createRailCache.clear();
    }

    @Override
    public Map<String, Object> getStatusMetadata() {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("minecraftVersion", server.getServerVersion());
        meta.put("worldName", server.getWorldData().getLevelName());
        meta.put("liveOverlay", RoadSyncConfig.webExportIncludeLiveLoadedChunks());
        meta.put("exportLandscape", RoadSyncConfig.webExportLandscape());
        meta.put("exportRoads", RoadSyncConfig.webExportRoads());
        meta.put("exportCreateRails", RoadSyncConfig.webExportCreateRails());
        meta.put("exportDivisions", RoadSyncConfig.webExportDivisions());
        meta.put("boundsEnabled", RoadSyncConfig.webExportBoundsEnabled());
        return meta;
    }

    @Override
    public List<DimensionInfo> listDimensions() throws IOException {
        Map<String, RoadSyncServer.ExportedRoadData> roadSnapshots = RoadSyncServer.snapshotRoadsForExport();
        LinkedHashSet<String> canonicalIds = new LinkedHashSet<>();

        for (ServerLevel level : server.getAllLevels()) {
            canonicalIds.add(level.dimension().location().toString());
        }
        for (String roadDim : roadSnapshots.keySet()) {
            canonicalIds.add(canonicalizeDimensionId(roadDim));
        }

        ExportBounds bounds = currentBounds();
        boolean landscapeEnabled = RoadSyncConfig.webExportLandscape();
        boolean roadsEnabled = RoadSyncConfig.webExportRoads();
        boolean divisionsEnabled = RoadSyncConfig.webExportDivisions();

        List<DimensionInfo> result = new ArrayList<>();
        for (String dimId : canonicalIds) {
            if (!isDimensionAllowed(dimId)) {
                continue;
            }
            RoadNetwork net = parseFilteredNetwork(dimId, roadSnapshots.get(dimId), bounds);
            CreateRailExport rails = roadsEnabled ? readCreateRailExport(dimId) : CreateRailExport.EMPTY;
            List<RoadMapSnapshot.ReadOnlyLayer> filteredRailLayers = MapExportPayloadBuilder.filterReadOnlyLayersByBounds(
                rails.layers(), bounds);
            int railSegments = 0;
            List<RoadSegment> railSegList = new ArrayList<>();
            for (RoadMapSnapshot.ReadOnlyLayer layer : filteredRailLayers) {
                railSegments += layer.segments().size();
                railSegList.addAll(layer.segments());
            }

            int regionCount = landscapeEnabled ? listRegionsInternal(dimId, net, railSegList).size() : 0;
            int nodes = roadsEnabled && net != null ? net.nodeCount() : 0;
            int segments = (roadsEnabled && net != null ? net.segmentCount() : 0) + (roadsEnabled ? railSegments : 0);
            int places = MapExportPayloadBuilder.mergeExternalStations(
                net != null ? net : new RoadNetwork(),
                net != null ? MapExportPayloadBuilder.extractPoiPlaces(net) : List.of(),
                rails.stations(),
                bounds
            ).size();
            int divisions = divisionsEnabled && net != null ? net.divisionCount() : 0;

            boolean hasTerrain = landscapeEnabled && regionCount > 0;
            boolean hasRoadmap = roadsEnabled && (resolveLevel(dimId) != null || roadSnapshots.containsKey(dimId) || railSegments > 0);
            boolean hasDivisions = divisionsEnabled && (resolveLevel(dimId) != null || roadSnapshots.containsKey(dimId));

            result.add(new DimensionInfo(
                dimId,
                toShortId(dimId),
                RoadSyncCodec.sanitizeDimension(dimId),
                hasTerrain,
                hasRoadmap,
                hasDivisions,
                regionCount,
                nodes,
                segments,
                places,
                divisions
            ));
        }
        return result;
    }

    @Override
    public List<RegionSummary> listRegions(String dimensionId) throws IOException {
        if (!RoadSyncConfig.webExportLandscape()) {
            return List.of();
        }
        String canonicalDim = canonicalizeDimensionId(dimensionId);
        if (!isDimensionAllowed(canonicalDim)) {
            return List.of();
        }
        RoadNetwork net = RoadSyncConfig.webExportOnlyRegionsNearRoads()
            ? parseFilteredNetwork(canonicalDim, RoadSyncServer.snapshotRoadsForExport().get(canonicalDim), currentBounds())
            : null;
        List<RoadSegment> railSegs = RoadSyncConfig.webExportOnlyRegionsNearRoads()
            ? readCreateRailExport(canonicalDim).segments()
            : List.of();
        return listRegionsInternal(canonicalDim, net, railSegs);
    }

    private List<RegionSummary> listRegionsInternal(
        String canonicalDim,
        RoadNetwork roadNetForFilter,
        List<RoadSegment> extraSegments
    ) throws IOException {
        Path regionDir = resolveRegionDir(canonicalDim);
        if (regionDir == null || !Files.isDirectory(regionDir)) {
            return List.of();
        }

        int maxRadius = RoadSyncConfig.webExportMaxTileRadiusRegions();
        ExportBounds bounds = currentBounds();
        Set<String> allowedNearRoads = RoadSyncConfig.webExportOnlyRegionsNearRoads()
            ? MapExportPayloadBuilder.regionsNearNetwork(
                roadNetForFilter != null ? roadNetForFilter : new RoadNetwork(),
                extraSegments,
                RoadSyncConfig.webExportRoadTilePaddingRegions())
            : null;

        List<RegionSummary> regions = new ArrayList<>();
        try (var stream = Files.list(regionDir)) {
            stream.forEach(p -> {
                if (!Files.isRegularFile(p)) return;
                Matcher m = MCA_PATTERN.matcher(p.getFileName().toString());
                if (!m.matches()) return;
                try {
                    long size = Files.size(p);
                    if (size <= 8192L) return;
                    int rx = Integer.parseInt(m.group(1));
                    int rz = Integer.parseInt(m.group(2));
                    if (!isRegionPermitted(rx, rz, maxRadius, bounds, allowedNearRoads)) {
                        return;
                    }
                    String updated = Instant.ofEpochMilli(Files.getLastModifiedTime(p).toMillis()).toString();
                    regions.add(new RegionSummary(rx, rz, "forge", updated));
                } catch (IOException | NumberFormatException ignored) {
                    // Skip unreadable region file
                }
            });
        }
        regions.sort(Comparator.comparingInt(RegionSummary::rx).thenComparingInt(RegionSummary::rz));
        return regions;
    }

    @Override
    public byte[] readRegionTfgt(String dimensionId, int rx, int rz) throws IOException {
        if (!RoadSyncConfig.webExportLandscape()) {
            return null;
        }
        String canonicalDim = canonicalizeDimensionId(dimensionId);
        if (!isDimensionAllowed(canonicalDim)) {
            return null;
        }
        ExportBounds bounds = currentBounds();
        Set<String> allowedNearRoads = null;
        if (RoadSyncConfig.webExportOnlyRegionsNearRoads()) {
            RoadNetwork net = parseFilteredNetwork(
                canonicalDim,
                RoadSyncServer.snapshotRoadsForExport().get(canonicalDim),
                bounds);
            allowedNearRoads = MapExportPayloadBuilder.regionsNearNetwork(
                net != null ? net : new RoadNetwork(),
                readCreateRailExport(canonicalDim).segments(),
                RoadSyncConfig.webExportRoadTilePaddingRegions());
        }
        if (!isRegionPermitted(rx, rz, RoadSyncConfig.webExportMaxTileRadiusRegions(), bounds, allowedNearRoads)) {
            return null;
        }

        Path regionDir = resolveRegionDir(canonicalDim);
        Path mcaFile = regionDir != null ? regionDir.resolve("r." + rx + "." + rz + ".mca") : null;
        ServerLevel level = resolveLevel(canonicalDim);
        boolean hasCeiling = level != null
            ? level.dimensionType().hasCeiling()
            : (canonicalDim.contains("nether") || canonicalDim.contains("beneath"));

        TfgtFormat.RegionData data = null;
        if (mcaFile != null && Files.isRegularFile(mcaFile) && Files.size(mcaFile) > 8192L) {
            byte[] raw = Files.readAllBytes(mcaFile);
            data = AnvilRegionReader.readBuffer(
                raw,
                rx,
                rz,
                ForgeBlockMetadataResolver.INSTANCE,
                hasCeiling
            );
        }

        if (RoadSyncConfig.webExportIncludeLiveLoadedChunks() && level != null) {
            data = overlayLoadedChunks(level, rx, rz, data);
        }

        if (data == null) return null;
        if (bounds != null) {
            clipRegionToBounds(data, bounds);
        }
        return TfgtFormat.encode(data);
    }

    @Override
    public JsonSnapshot readRoadmap(String dimensionId, boolean includeDivisions) throws IOException {
        if (!RoadSyncConfig.webExportRoads()) {
            return null;
        }
        String canonicalDim = canonicalizeDimensionId(dimensionId);
        if (!isDimensionAllowed(canonicalDim)) {
            return null;
        }
        Map<String, RoadSyncServer.ExportedRoadData> roadSnapshots = RoadSyncServer.snapshotRoadsForExport();
        RoadSyncServer.ExportedRoadData roadData = roadSnapshots.get(canonicalDim);
        if (roadData == null && resolveLevel(canonicalDim) == null) {
            return null;
        }

        boolean effectiveDivs = includeDivisions && RoadSyncConfig.webExportDivisions();
        boolean exportCreateRails = RoadSyncConfig.webExportCreateRails();
        ExportBounds bounds = currentBounds();
        CreateRailExport rails = exportCreateRails ? readCreateRailExport(canonicalDim) : CreateRailExport.EMPTY;
        String dataSha = roadData != null ? roadData.sha256() : "empty";
        String boundsSig = bounds != null ? bounds.signature() : "unbounded";
        String cacheKey = canonicalDim + "|divs=" + effectiveDivs;
        String sig = dataSha + "|" + boundsSig + "|" + effectiveDivs
            + "|rails=" + exportCreateRails + ":" + rails.version() + ":" + rails.segments().size() + ":" + rails.stations().size();

        MemoizedJson cached = roadmapCache.get(cacheKey);
        if (cached != null && cached.keySignature.equals(sig)) {
            return cached.snapshot;
        }

        RoadNetwork parsed = parseRawNetwork(roadData);
        JsonSnapshot snapshot = MapExportPayloadBuilder.buildRoadmap(
            server.getWorldData().getLevelName(),
            canonicalDim,
            parsed,
            effectiveDivs,
            bounds,
            System.currentTimeMillis(),
            rails.layers(),
            rails.stations()
        );
        roadmapCache.put(cacheKey, new MemoizedJson(sig, snapshot));
        return snapshot;
    }

    private CreateRailExport readCreateRailExport(String canonicalDim) {
        if (!RoadSyncConfig.webExportCreateRails() || !ServerCreateTrackGraph.available()) {
            return CreateRailExport.EMPTY;
        }
        int currentVersion = ServerCreateTrackGraph.version();
        CreateRailExport cached = createRailCache.get(canonicalDim);
        if (cached != null && cached.version() == currentVersion) {
            return cached;
        }
        ServerCreateTrackGraph.Snapshot snapshot = ServerCreateTrackGraph.readOnServerThread(server, canonicalDim);
        List<RoadSegment> railSegments = ServerCreateTrackGraph.toRailSegments(snapshot);
        List<MapExportPayloadBuilder.ExternalStation> stations = new ArrayList<>(snapshot.stations().size());
        for (ServerCreateTrackGraph.Station st : snapshot.stations()) {
            stations.add(new MapExportPayloadBuilder.ExternalStation(
                st.x(), st.y(), st.z(), st.name(), "create_station"));
        }
        CreateRailExport built = new CreateRailExport(
            snapshot.version(),
            List.copyOf(railSegments),
            List.copyOf(stations)
        );
        createRailCache.put(canonicalDim, built);
        return built;
    }

    @Override
    public JsonSnapshot readAdminMap(String dimensionId) throws IOException {
        if (!RoadSyncConfig.webExportDivisions()) {
            return null;
        }
        String canonicalDim = canonicalizeDimensionId(dimensionId);
        if (!isDimensionAllowed(canonicalDim)) {
            return null;
        }
        Map<String, RoadSyncServer.ExportedRoadData> roadSnapshots = RoadSyncServer.snapshotRoadsForExport();
        RoadSyncServer.ExportedRoadData roadData = roadSnapshots.get(canonicalDim);
        if (roadData == null && resolveLevel(canonicalDim) == null) {
            return null;
        }

        ExportBounds bounds = currentBounds();
        String dataSha = roadData != null ? roadData.sha256() : "empty";
        String boundsSig = bounds != null ? bounds.signature() : "unbounded";
        String sig = dataSha + "|" + boundsSig;

        MemoizedJson cached = adminMapCache.get(canonicalDim);
        if (cached != null && cached.keySignature.equals(sig)) {
            return cached.snapshot;
        }

        RoadNetwork parsed = parseRawNetwork(roadData);
        JsonSnapshot snapshot = MapExportPayloadBuilder.buildAdminMap(
            server.getWorldData().getLevelName(),
            canonicalDim,
            parsed,
            bounds,
            System.currentTimeMillis()
        );
        adminMapCache.put(canonicalDim, new MemoizedJson(sig, snapshot));
        return snapshot;
    }

    private TfgtFormat.RegionData overlayLoadedChunks(
        ServerLevel level,
        int rx,
        int rz,
        TfgtFormat.RegionData existing
    ) {
        if (!server.isRunning()) {
            return existing;
        }
        final TfgtFormat.RegionData base = existing != null
            ? existing
            : new TfgtFormat.RegionData(
                rx,
                rz,
                TfgtFormat.TERRAIN_RESOLUTION,
                System.currentTimeMillis() / 1000L,
                new byte[TfgtFormat.CELL_COUNT],
                new byte[TfgtFormat.CELL_COUNT],
                new short[TfgtFormat.CELL_COUNT],
                new byte[TfgtFormat.CELL_COUNT],
                new byte[TfgtFormat.CELL_COUNT],
                new byte[TfgtFormat.CELL_COUNT]
            );

        CompletableFuture<Boolean> fut = server.submit(() -> {
            ServerChunkCache chunkSource = level.getChunkSource();
            boolean modified = false;
            boolean hasCeiling = level.dimensionType().hasCeiling();
            int minY = level.getMinBuildHeight();
            int maxY = level.getMaxBuildHeight() - 1;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            for (int localCz = 0; localCz < 32; localCz++) {
                int cz = rz * 32 + localCz;
                for (int localCx = 0; localCx < 32; localCx++) {
                    int cx = rx * 32 + localCx;
                    // Strictly non-generating lookup of already-loaded chunks
                    LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
                    if (chunk == null) continue;
                    modified = true;

                    for (int bz = 0; bz < 16; bz++) {
                        int wz = cz * 16 + bz;
                        int gz = localCz * 16 + bz;
                        int cellRow = gz * TfgtFormat.TERRAIN_RESOLUTION + localCx * 16;

                        for (int bx = 0; bx < 16; bx++) {
                            int wx = cx * 16 + bx;
                            int cellIdx = cellRow + bx;

                            int startY = Math.min(maxY, chunk.getHeight(Heightmap.Types.WORLD_SURFACE, bx, bz));
                            if (hasCeiling) {
                                startY = Math.min(startY, 125);
                            }

                            int y = startY;
                            if (hasCeiling) {
                                boolean foundAir = false;
                                while (y >= minY) {
                                    pos.set(wx, y, wz);
                                    if (chunk.getBlockState(pos).isAir()) {
                                        foundAir = true;
                                        break;
                                    }
                                    y--;
                                }
                                if (!foundAir) y = startY;
                            }

                            int satMapColor = 0;
                            boolean foundSat = false;
                            ResolvedBlock exploreBlock = ResolvedBlock.AIR;
                            int expY = startY;
                            boolean foundExplore = false;
                            int fluidDepth = 0;
                            int floorMapColor = 0;

                            while (y >= minY) {
                                pos.set(wx, y, wz);
                                ResolvedBlock block = ForgeBlockMetadataResolver.INSTANCE.resolveState(chunk.getBlockState(pos));

                                if (!foundSat && (block.mapColorId() != 0 || block.isWater() || block.isLava())) {
                                    satMapColor = block.isWater() ? 12 : (block.isLava() ? 4 : block.mapColorId());
                                    foundSat = true;
                                }

                                if (!foundExplore && !block.isExploreScatter()) {
                                    exploreBlock = block;
                                    expY = y;
                                    foundExplore = true;

                                    if (block.isWater() || block.isLava()) {
                                        int fy = y - 1;
                                        fluidDepth = 1;
                                        while (fy >= minY) {
                                            pos.set(wx, fy, wz);
                                            ResolvedBlock below = ForgeBlockMetadataResolver.INSTANCE.resolveState(chunk.getBlockState(pos));
                                            if (below.isWater() || below.isLava()) {
                                                fluidDepth++;
                                                fy--;
                                            } else if (below.mapColorId() != 0 || !below.isAir()) {
                                                floorMapColor = below.mapColorId() > 0 ? below.mapColorId() : 11;
                                                break;
                                            } else {
                                                break;
                                            }
                                        }
                                        if (!foundSat) {
                                            satMapColor = block.isWater() ? 12 : 4;
                                            foundSat = true;
                                        }
                                        break;
                                    }
                                }

                                if (foundSat && foundExplore) {
                                    break;
                                }
                                y--;
                            }

                            byte cellCover = TerrainClassifier.classify("", exploreBlock, expY, fluidDepth);
                            int clampedY = TfgtFormat.clampY(expY);

                            base.cover[cellIdx] = cellCover;
                            base.heightExact[cellIdx] = (short) clampedY;
                            base.height[cellIdx] = TfgtFormat.encodeHeight(clampedY);
                            base.waterDepth[cellIdx] = (byte) Math.min(255, fluidDepth);
                            base.mapColor[cellIdx] = (byte) (satMapColor & 0xFF);
                            base.floorMapColor[cellIdx] = (byte) (floorMapColor & 0xFF);
                        }
                    }
                }
            }
            return modified;
        });

        try {
            boolean modified = fut.get(10, TimeUnit.SECONDS);
            return (existing != null || modified) ? base : null;
        } catch (Exception ignored) {
            return existing;
        }
    }

    private static void clipRegionToBounds(TfgtFormat.RegionData data, ExportBounds bounds) {
        int baseX = data.rx * TfgtFormat.REGION_BLOCKS;
        int baseZ = data.rz * TfgtFormat.REGION_BLOCKS;
        int res = data.resolution;
        for (int gz = 0; gz < res; gz++) {
            int wz = baseZ + gz;
            boolean zOut = wz < bounds.minZ() || wz > bounds.maxZ();
            int row = gz * res;
            for (int gx = 0; gx < res; gx++) {
                int wx = baseX + gx;
                if (zOut || wx < bounds.minX() || wx > bounds.maxX()) {
                    int idx = row + gx;
                    data.cover[idx] = TerrainCover.VOID;
                    data.height[idx] = 0;
                    data.heightExact[idx] = 0;
                    data.waterDepth[idx] = 0;
                    data.mapColor[idx] = 0;
                    data.floorMapColor[idx] = 0;
                }
            }
        }
    }

    private static boolean isRegionPermitted(
        int rx,
        int rz,
        int maxRadius,
        ExportBounds bounds,
        Set<String> allowedNearRoads
    ) {
        if (maxRadius > 0 && Math.max(Math.abs(rx), Math.abs(rz)) > maxRadius) {
            return false;
        }
        if (bounds != null && !bounds.intersectsRegion(rx, rz)) {
            return false;
        }
        return allowedNearRoads == null || allowedNearRoads.contains(MapExportPayloadBuilder.regionKey(rx, rz));
    }

    private ExportBounds currentBounds() {
        if (!RoadSyncConfig.webExportBoundsEnabled()) {
            return null;
        }
        return ExportBounds.of(
            RoadSyncConfig.webExportBoundsMinX(),
            RoadSyncConfig.webExportBoundsMaxX(),
            RoadSyncConfig.webExportBoundsMinZ(),
            RoadSyncConfig.webExportBoundsMaxZ()
        );
    }

    private boolean isDimensionAllowed(String canonicalDim) {
        List<String> configured = RoadSyncConfig.webExportDimensions();
        if (configured.isEmpty()) {
            return true;
        }
        Set<String> allowed = new HashSet<>();
        for (String entry : configured) {
            allowed.add(canonicalizeDimensionId(entry));
        }
        return allowed.contains(canonicalDim);
    }

    private RoadNetwork parseRawNetwork(RoadSyncServer.ExportedRoadData data) {
        if (data == null) {
            return new RoadNetwork();
        }
        return RoadStorage.parseJson(new String(data.rawBytes(), StandardCharsets.UTF_8));
    }

    private RoadNetwork parseFilteredNetwork(
        String canonicalDim,
        RoadSyncServer.ExportedRoadData data,
        ExportBounds bounds
    ) {
        if (data == null) {
            return null;
        }
        return MapExportPayloadBuilder.filterNetworkByBounds(
            MapExportPayloadBuilder.sanitizeNetworkForExport(parseRawNetwork(data)), bounds);
    }

    public String canonicalizeDimensionId(String dimensionId) {
        if (dimensionId == null || dimensionId.isBlank() || "overworld".equalsIgnoreCase(dimensionId)) {
            return "minecraft:overworld";
        }
        String trimmed = dimensionId.trim();
        if ("the_nether".equalsIgnoreCase(trimmed)) {
            return "minecraft:the_nether";
        }
        if ("the_end".equalsIgnoreCase(trimmed)) {
            return "minecraft:the_end";
        }
        if ("beneath".equalsIgnoreCase(trimmed)) {
            for (ServerLevel level : server.getAllLevels()) {
                String id = level.dimension().location().toString();
                if ("beneath:the_beneath".equals(id)) {
                    return id;
                }
            }
            return "minecraft:the_nether";
        }

        Map<String, String> bySlugOrPath = new HashMap<>();
        for (ServerLevel level : server.getAllLevels()) {
            String full = level.dimension().location().toString();
            if (full.equalsIgnoreCase(trimmed)) {
                return full;
            }
            bySlugOrPath.put(RoadSyncCodec.sanitizeDimension(full), full);
            bySlugOrPath.putIfAbsent(level.dimension().location().getPath(), full);
        }
        String matched = bySlugOrPath.get(trimmed);
        if (matched != null) {
            return matched;
        }
        if (trimmed.contains(":")) {
            return trimmed;
        }
        return "minecraft:" + trimmed;
    }

    private static String toShortId(String canonicalDim) {
        return switch (canonicalDim) {
            case "minecraft:overworld" -> "overworld";
            case "minecraft:the_nether" -> "the_nether";
            case "minecraft:the_end" -> "the_end";
            case "beneath:the_beneath" -> "beneath";
            default -> canonicalDim;
        };
    }

    private ServerLevel resolveLevel(String dimensionId) {
        if ("minecraft:overworld".equals(dimensionId) || "overworld".equals(dimensionId)) {
            return server.getLevel(Level.OVERWORLD);
        }
        if ("minecraft:the_nether".equals(dimensionId) || "the_nether".equals(dimensionId)) {
            return server.getLevel(Level.NETHER);
        }
        if ("minecraft:the_end".equals(dimensionId) || "the_end".equals(dimensionId)) {
            return server.getLevel(Level.END);
        }

        ResourceLocation rl = dimensionId.contains(":")
            ? ResourceLocation.tryParse(dimensionId)
            : ResourceLocation.tryBuild("minecraft", dimensionId);
        if (rl == null) return null;
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, rl);
        return server.getLevel(key);
    }

    private Path resolveRegionDir(String canonicalDim) {
        Path worldRoot = server.getWorldPath(LevelResource.ROOT);
        ServerLevel level = resolveLevel(canonicalDim);
        if (level != null) {
            return DimensionType.getStorageFolder(level.dimension(), worldRoot).resolve("region");
        }
        if ("minecraft:overworld".equals(canonicalDim) || "overworld".equals(canonicalDim)) {
            return worldRoot.resolve("region");
        }
        if ("minecraft:the_nether".equals(canonicalDim) || "the_nether".equals(canonicalDim)) {
            Path dimNether = worldRoot.resolve("DIM-1").resolve("region");
            return Files.isDirectory(dimNether)
                ? dimNether
                : worldRoot.resolve("dimensions").resolve("minecraft").resolve("the_nether").resolve("region");
        }
        if ("minecraft:the_end".equals(canonicalDim) || "the_end".equals(canonicalDim)) {
            Path dimEnd = worldRoot.resolve("DIM1").resolve("region");
            return Files.isDirectory(dimEnd)
                ? dimEnd
                : worldRoot.resolve("dimensions").resolve("minecraft").resolve("the_end").resolve("region");
        }

        if (canonicalDim.contains(":")) {
            String[] parts = canonicalDim.split(":", 2);
            return worldRoot.resolve("dimensions").resolve(parts[0]).resolve(parts[1]).resolve("region");
        }
        return worldRoot.resolve("dimensions").resolve("minecraft").resolve(canonicalDim).resolve("region");
    }
}
