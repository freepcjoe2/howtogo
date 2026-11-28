package bili.dongsz.howtogo.export.tfg;

import bili.dongsz.howtogo.export.ExportBounds;
import bili.dongsz.howtogo.export.MapExportPayloadBuilder;
import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.PlaceAddressRecord;
import bili.dongsz.howtogo.road.PlaceKind;
import bili.dongsz.howtogo.road.RoadClass;
import bili.dongsz.howtogo.road.RoadDirection;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.road.RoadNode;
import bili.dongsz.howtogo.road.RoadSegment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * JUnit 5 tests for the merged tfg-online/helper TFGT v3 terrain engine and the rewritten
 * unified pull HTTP server (Terrain + Roadmap + Administration Map).
 */
class TfgHelperCoreTest {

    @Test
    void classifierRecognizesVanillaAndModdedSurfaceBlocks() {
        assertEquals(TerrainCover.WATER, TerrainClassifier.classify("tfc:river", "minecraft:water", 60, 4));
        assertEquals(TerrainCover.DEEP_WATER, TerrainClassifier.classify("minecraft:deep_ocean", "minecraft:water", 30, 24));
        assertEquals(TerrainCover.PLAINS, TerrainClassifier.classify("tfc:beach", "tfc:grass/loam", 64, 0));
        assertEquals(TerrainCover.DIRT_SOIL, TerrainClassifier.classify("tfc:shore", "tfc:dirt/loam", 64, 0));
        assertEquals(TerrainCover.MOUNTAIN_ROCK, TerrainClassifier.classify("tfc:shore", "tfc:rock/raw/basalt", 64, 0));
        assertEquals(TerrainCover.FARMLAND_CROPS, TerrainClassifier.classify("tfc:plains", "tfc:crop/rice", 65, 0));
        assertEquals(TerrainCover.DIRT_SOIL, TerrainClassifier.classify("tfc:beach", "tfc:sand/brown", 64, 0));
        assertEquals(TerrainCover.MOUNTAIN_ROCK, TerrainClassifier.classify("tfc:beach", "tfc:sand/black", 64, 0));
        assertEquals(TerrainCover.TAIGA, TerrainClassifier.classify("tfc:plains", "tfc:wood/leaves/pine", 88, 0));
        assertEquals(TerrainCover.JUNGLE, TerrainClassifier.classify("tfc:plains", "tfc:wood/leaves/kapok", 72, 0));
        assertEquals(TerrainCover.FOREST, TerrainClassifier.classify("tfc:rolling_hills", "afc:wood/leaves/oak", 76, 0));
        assertEquals(TerrainCover.DESERT, TerrainClassifier.classify("minecraft:desert", "tfc:sand/yellow", 68, 0));
        assertEquals(TerrainCover.BEACH_SAND, TerrainClassifier.classify("tfc:plains", "tfc:sand/yellow", 64, 0));
        assertEquals(TerrainCover.MOUNTAIN_ROCK, TerrainClassifier.classify("tfc:mountains", "tfc:rock/raw/basalt", 165, 0));
        assertEquals(TerrainCover.SNOW_PEAK, TerrainClassifier.classify("minecraft:jagged_peaks", "minecraft:snow_block", 165, 0));
        assertEquals(TerrainCover.URBAN_BUILT, TerrainClassifier.classify("tfc:plains", "tfc:rock/bricks/granite", 68, 0));
        assertEquals(TerrainCover.URBAN_BUILT, TerrainClassifier.classify("tfc:plains", "gtceu:steel_machine_casing", 68, 0));
        assertEquals(TerrainCover.FARMLAND_CROPS, TerrainClassifier.classify("tfc:plains", "tfc:farmland/loam", 65, 0));
    }

    @Test
    void nbtAndAnvilMcaV3AndLegacyV1DecodeCleanly() throws Exception {
        byte[] nbt = buildUniformColumnChunkNbt("tfc:conifer_forest", "tfc:grass/loam", 88);
        Map<String, Object> root = NbtReader.parseRootCompound(nbt);
        assertEquals(-4, ((Number) root.get("yPos")).intValue());

        byte[] mca = buildSingleChunkMca(nbt, 0, 0);
        TfgtFormat.RegionData data = AnvilRegionReader.readBuffer(mca, -1, 2);
        assertEquals(TfgtFormat.TERRAIN_RESOLUTION_16X16, data.resolution);

        byte[] encoded = TfgtFormat.encode(data);
        assertEquals(TfgtFormat.VERSION_V3, encoded[4]);
        assertTrue(encoded.length < 32768, "gzipped TFGT v3 should be compact: " + encoded.length);

        TfgtFormat.RegionData decoded = TfgtFormat.decode(encoded);
        assertEquals(-1, decoded.rx);
        assertEquals(2, decoded.rz);
        assertEquals(512, decoded.resolution);
        assertEquals(TerrainCover.PLAINS, decoded.cover[0]);
        assertEquals(88, decoded.heightExact[0]);
        assertEquals(1, decoded.mapColor[0] & 0xFF);
        assertEquals(TerrainCover.VOID, decoded.cover[TfgtFormat.CELL_COUNT - 1]);

        int v1Cells = TfgtFormat.TERRAIN_V1_RESOLUTION * TfgtFormat.TERRAIN_V1_RESOLUTION;
        TfgtFormat.RegionData v1Data = new TfgtFormat.RegionData(
            0, 0, TfgtFormat.TERRAIN_V1_RESOLUTION, 1700000000L,
            new byte[v1Cells], new byte[v1Cells], new byte[v1Cells]
        );
        v1Data.cover[0] = TerrainCover.RIVER;
        byte[] v1Encoded = TfgtFormat.encodeV1(v1Data);
        TfgtFormat.RegionData v1Decoded = TfgtFormat.decode(v1Encoded);
        assertEquals(128, v1Decoded.resolution);
        assertEquals(TerrainCover.RIVER, v1Decoded.cover[0]);
        assertEquals(12, v1Decoded.mapColor[0] & 0xFF);
    }

    @Test
    void columnScanPreventsScatterWaterDepthAndResolvesSeafloor() throws Exception {
        byte[] grassPlantNbt = buildLayeredChunkNbt(
            "tfc:plains",
            65,
            Map.of(
                65, "tfc:plant/short_grass",
                64, "tfc:grass/loam",
                63, "tfc:rock/raw/granite"
            )
        );
        TfgtFormat.RegionData dryData = AnvilRegionReader.readBuffer(buildSingleChunkMca(grassPlantNbt, 0, 0), 0, 0);
        assertEquals(0, dryData.waterDepth[0] & 0xFF);
        assertEquals(TerrainCover.PLAINS, dryData.cover[0]);
        assertEquals(64, dryData.heightExact[0]);
        assertEquals(0, dryData.floorMapColor[0] & 0xFF);

        byte[] oceanNbt = buildLayeredChunkNbt(
            "tfc:ocean",
            63,
            Map.of(
                63, "tfc:fluid/salt_water",
                62, "tfc:fluid/salt_water",
                61, "tfc:fluid/salt_water",
                60, "tfc:fluid/salt_water",
                59, "tfc:fluid/salt_water",
                58, "tfc:sand/yellow"
            )
        );
        TfgtFormat.RegionData seaData = AnvilRegionReader.readBuffer(buildSingleChunkMca(oceanNbt, 0, 0), 0, 0);
        assertEquals(5, seaData.waterDepth[0] & 0xFF);
        assertEquals(TerrainCover.WATER, seaData.cover[0]);
        assertEquals(12, seaData.mapColor[0] & 0xFF);
        assertEquals(2, seaData.floorMapColor[0] & 0xFF);

        byte[] peakNbt = buildLayeredChunkNbt(
            "tfc:mountains",
            71,
            Map.of(
                71, "tfc:rock/loose/basalt",
                70, "tfc:rock/raw/basalt"
            )
        );
        TfgtFormat.RegionData rockData = AnvilRegionReader.readBuffer(buildSingleChunkMca(peakNbt, 0, 0), 0, 0);
        assertEquals(0, rockData.waterDepth[0] & 0xFF);
        assertEquals(TerrainCover.MOUNTAIN_ROCK, rockData.cover[0]);
        assertEquals(70, rockData.heightExact[0]);
    }

    @Test
    void unifiedHttpServerServesTerrainRoadmapAndAdminMapWithAuthAndEtag(@TempDir Path tempSnapshotDir) throws Exception {
        byte[] sampleTfgt = TfgtFormat.encode(
            AnvilRegionReader.readBuffer(
                buildSingleChunkMca(
                    buildLayeredChunkNbt("tfc:river", 63, Map.of(
                        63, "minecraft:water",
                        62, "minecraft:water",
                        61, "minecraft:sand"
                    )),
                    0, 0
                ),
                -1, 2
            )
        );

        RoadNetwork network = buildSampleCityNetwork();
        RegionProvider.JsonSnapshot fullRoadmap = MapExportPayloadBuilder.buildRoadmap(
            "JoeCityWorld", "minecraft:overworld", network, true, null, 1_764_244_800_000L);
        RegionProvider.JsonSnapshot roadsOnly = MapExportPayloadBuilder.buildRoadmap(
            "JoeCityWorld", "minecraft:overworld", network, false, null, 1_764_244_800_000L);
        RegionProvider.JsonSnapshot adminMap = MapExportPayloadBuilder.buildAdminMap(
            "JoeCityWorld", "minecraft:overworld", network, null, 1_764_244_800_000L);

        RegionProvider provider = new RegionProvider() {
            private boolean isOverworld(String dim) {
                return "overworld".equals(dim) || "minecraft:overworld".equals(dim);
            }

            @Override
            public List<DimensionInfo> listDimensions() {
                return List.of(new DimensionInfo(
                    "minecraft:overworld", "overworld", "minecraft_overworld",
                    true, true, true, 1,
                    network.nodeCount(), network.segmentCount(), 2, network.divisionCount()
                ));
            }

            @Override
            public List<RegionSummary> listRegions(String dimensionId) {
                return isOverworld(dimensionId)
                    ? List.of(new RegionSummary(-1, 2, "forge", "2026-11-24T12:00:00Z"))
                    : List.of();
            }

            @Override
            public byte[] readRegionTfgt(String dimensionId, int rx, int rz) {
                return (isOverworld(dimensionId) && rx == -1 && rz == 2) ? sampleTfgt : null;
            }

            @Override
            public JsonSnapshot readRoadmap(String dimensionId, boolean includeDivisions) {
                if (!isOverworld(dimensionId)) return null;
                return includeDivisions ? fullRoadmap : roadsOnly;
            }

            @Override
            public JsonSnapshot readAdminMap(String dimensionId) {
                return isOverworld(dimensionId) ? adminMap : null;
            }

            @Override
            public Map<String, Object> getStatusMetadata() {
                return Map.of(
                    "minecraftVersion", "1.20.1",
                    "worldName", "JoeCityWorld",
                    "liveOverlay", true,
                    "exportLandscape", true,
                    "exportRoads", true,
                    "exportDivisions", true
                );
            }
        };

        HelperHttpServer srv = new HelperHttpServer(
            "127.0.0.1", 0, "test-secret", 7200, provider,
            tempSnapshotDir, 7200, List.of("overworld")
        );
        srv.start();
        try {
            int written = srv.triggerSnapshotNow();
            assertEquals(1, written);
            assertTrue(Files.isRegularFile(tempSnapshotDir.resolve("overworld").resolve("r.-1.2.tfgt")));
            assertTrue(Files.isRegularFile(tempSnapshotDir.resolve("overworld").resolve("roadmap.json")));
            assertTrue(Files.isRegularFile(tempSnapshotDir.resolve("overworld").resolve("admin-map.json")));

            int port = srv.getBoundPort();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + port;

            // 1. Health endpoint (public)
            HttpResponse<String> health = client.send(
                HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, health.statusCode());
            assertTrue(health.body().contains("\"ok\":true"));
            assertTrue(health.body().contains("\"server\":\"howtogo\""));
            assertTrue(health.body().contains("\"formatVersion\":3"));
            assertTrue(health.body().contains("\"roadmapVersion\":3"));
            assertTrue(health.body().contains("\"adminMapVersion\":1"));
            assertTrue(health.body().contains("\"adminMap\":true"));

            // 2. Auth enforcement
            HttpResponse<String> unauth = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/dimensions")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, unauth.statusCode());

            // 3. Dimensions index
            HttpResponse<String> dimsResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/dimensions"))
                    .header("Authorization", "Bearer test-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, dimsResp.statusCode());
            assertTrue(dimsResp.body().contains("\"id\":\"minecraft:overworld\""));
            assertTrue(dimsResp.body().contains("\"shortId\":\"overworld\""));
            assertTrue(dimsResp.body().contains("\"divisionCount\":4"));

            // 4. TFGT v3 region binary + ETag / 304
            HttpResponse<byte[]> reg = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/regions/overworld/-1/2"))
                    .header("Authorization", "Bearer test-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );
            assertEquals(200, reg.statusCode());
            assertEquals(sampleTfgt.length, reg.body().length);
            String regEtag = reg.headers().firstValue("ETag").orElse("");
            assertFalse(regEtag.isEmpty());

            HttpResponse<byte[]> reg304 = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/regions/overworld/-1/2"))
                    .header("Authorization", "Bearer test-secret")
                    .header("If-None-Match", regEtag)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );
            assertEquals(304, reg304.statusCode());

            // 5. Roadmap endpoints (/api/v1/roadmap, /api/v1/roadmap/:dim, ?includeDivisions=false)
            HttpResponse<String> roadmapResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/roadmap/minecraft:overworld"))
                    .header("Authorization", "Bearer test-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, roadmapResp.statusCode());
            String roadmapEtag = roadmapResp.headers().firstValue("ETag").orElse("");
            assertFalse(roadmapEtag.isEmpty());
            assertTrue(roadmapResp.body().contains("\"version\":3"));
            assertTrue(roadmapResp.body().contains("\"name\":\"Dock Rd\""));
            assertTrue(roadmapResp.body().contains("\"name\":\"Harbor Gate\""));
            assertTrue(roadmapResp.body().contains("\"divisions\":4"));

            HttpResponse<String> roadmapNoDivResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/roadmap?dim=overworld&includeDivisions=false"))
                    .header("Authorization", "Bearer test-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, roadmapNoDivResp.statusCode());
            assertTrue(roadmapNoDivResp.body().contains("\"divisions\":[]"));
            assertTrue(roadmapNoDivResp.body().contains("\"name\":\"Harbor Gate\""));
            assertNotEquals(roadmapEtag, roadmapNoDivResp.headers().firstValue("ETag").orElse(""));

            HttpResponse<String> roadmap304 = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/roads?dim=overworld"))
                    .header("Authorization", "Bearer test-secret")
                    .header("If-None-Match", roadmapEtag)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(304, roadmap304.statusCode());

            // 6. Administration Map endpoints (/api/v1/admin-map, /api/v1/divisions)
            HttpResponse<String> adminResp = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/admin-map?dim=minecraft:overworld"))
                    .header("Authorization", "Bearer test-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, adminResp.statusCode());
            String adminEtag = adminResp.headers().firstValue("ETag").orElse("");
            assertFalse(adminEtag.isEmpty());
            String adminBody = adminResp.body();
            assertTrue(adminBody.contains("\"version\":1"));
            assertTrue(adminBody.contains("\"world\":\"JoeCityWorld\""));
            assertTrue(adminBody.contains("\"totalDivisions\":4"));
            assertTrue(adminBody.contains("\"byLevel\":{\"region\":1,\"province\":1,\"city\":1,\"district\":1}"));
            assertTrue(adminBody.contains("\"fullPath\":\"East > Coastal > Joe City > Central\""));
            assertTrue(adminBody.contains("\"geometryType\":\"chunks\""));
            assertTrue(adminBody.contains("\"ancestors\":[1,2,3]"));
            assertTrue(adminBody.contains("\"divisionId\":4"));
            assertTrue(adminBody.contains("\"divisionIds\":[1,2,3,4]"));
            assertTrue(adminBody.contains("\"city\":\"Joe City\""));

            // Alias /api/v1/divisions/:dim + ETag 304
            HttpResponse<String> div304 = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/divisions/overworld"))
                    .header("Authorization", "Bearer test-secret")
                    .header("If-None-Match", adminEtag)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(304, div304.statusCode());

            // 7. Unknown dimension & invalid dim rejection
            HttpResponse<String> missingDim = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/admin-map?dim=minecraft:the_end"))
                    .header("Authorization", "Bearer test-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(404, missingDim.statusCode());

            HttpResponse<String> badDim = client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/admin-map?dim=..%2Fsecret"))
                    .header("Authorization", "Bearer test-secret")
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(400, badDim.statusCode());
        } finally {
            srv.stop();
        }
    }

    @Test
    void payloadBuilderClipsAdminMapByExportBounds() {
        RoadNetwork network = buildSampleCityNetwork();
        network.putDivision(AdminDivision.ofRect(99, AdminDivision.Level.REGION, "Far Away", 0,
            2000, 2000, 2500, 2500));

        ExportBounds bounds = ExportBounds.of(-64, 128, -64, 128);
        RegionProvider.JsonSnapshot boundedAdmin = MapExportPayloadBuilder.buildAdminMap(
            "JoeCityWorld", "minecraft:overworld", network, bounds, 100L);
        String body = new String(boundedAdmin.bytes(), StandardCharsets.UTF_8);

        assertTrue(body.contains("\"totalDivisions\":4"));
        assertFalse(body.contains("Far Away"));
        assertTrue(body.contains("Harbor Gate"));
        assertFalse(body.contains("East Station"));
    }

    private static RoadNetwork buildSampleCityNetwork() {
        RoadNetwork net = new RoadNetwork();
        AdminDivision region = AdminDivision.ofRect(1, AdminDivision.Level.REGION, "East", 0, -256, -256, 512, 512);
        AdminDivision province = AdminDivision.ofRect(2, AdminDivision.Level.PROVINCE, "Coastal", 1, -128, -128, 384, 384);
        AdminDivision city = AdminDivision.ofRect(3, AdminDivision.Level.CITY, "Joe City", 2, -64, -64, 256, 256);
        AdminDivision district = AdminDivision.ofChunks(4, AdminDivision.Level.DISTRICT, "Central", 3,
            List.of(AdminDivision.chunkKey(0, 0), AdminDivision.chunkKey(1, 0)));
        net.putDivision(region);
        net.putDivision(province);
        net.putDivision(city);
        net.putDivision(district);

        RoadNode p1 = net.addNode(8, 64, 8, RoadNode.Type.POI, "Harbor Gate");
        p1.setPlaceKind(PlaceKind.PLACE);
        p1.setAddress(PlaceAddressRecord.of("12", "Dock Rd", "", "", "", ""));

        RoadNode p2 = net.addNode(220, 68, 180, RoadNode.Type.POI, "East Station");
        p2.setPlaceKind(PlaceKind.STATION);

        RoadSegment seg = net.newSegment(RoadClass.HIGHWAY, 64, 0);
        seg.setRoadId(net.allocateRoadId());
        seg.setFromNode(p1.id());
        seg.setToNode(p2.id());
        seg.addVertex(8, 8);
        seg.addVertex(220, 180);
        seg.setName("Dock Rd");
        seg.setDirection(RoadDirection.TWO_WAY);
        net.addSegment(seg);
        return net;
    }

    private static byte[] buildUniformColumnChunkNbt(String biomeId, String blockName, int surfaceY) throws IOException {
        int secY = Math.floorDiv(surfaceY, 16);
        int baseSecY = secY * 16;
        return buildSectionChunkNbt(biomeId, surfaceY, secY, Map.of(surfaceY - baseSecY, blockName));
    }

    private static byte[] buildLayeredChunkNbt(String biomeId, int topY, Map<Integer, String> absYToBlock) throws IOException {
        int secY = Math.floorDiv(topY, 16);
        int baseSecY = secY * 16;
        LinkedHashMap<Integer, String> local = new LinkedHashMap<>();
        for (Map.Entry<Integer, String> e : absYToBlock.entrySet()) {
            int ly = e.getKey() - baseSecY;
            if (ly >= 0 && ly < 16) {
                local.put(ly, e.getValue());
            }
        }
        return buildSectionChunkNbt(biomeId, topY, secY, local);
    }

    private static byte[] buildSectionChunkNbt(String biomeId, int worldSurfaceTopY, int secY, Map<Integer, String> localYToBlock) throws IOException {
        List<String> palette = new ArrayList<>();
        palette.add("minecraft:air");
        for (String b : localYToBlock.values()) {
            if (!palette.contains(b)) palette.add(b);
        }

        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(Math.max(1, palette.size() - 1)));
        int perLong = 64 / bits;
        long[] packed = new long[(4096 + perLong - 1) / perLong];
        long mask = (1L << bits) - 1L;
        for (int ly = 0; ly < 16; ly++) {
            int palIdx = localYToBlock.containsKey(ly) ? palette.indexOf(localYToBlock.get(ly)) : 0;
            for (int bz = 0; bz < 16; bz++) {
                for (int bx = 0; bx < 16; bx++) {
                    int idx = ly * 256 + bz * 16 + bx;
                    int longIdx = idx / perLong;
                    int shift = (idx % perLong) * bits;
                    packed[longIdx] |= ((long) palIdx & mask) << shift;
                }
            }
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);

        dos.writeByte(10);
        writeNbtStr(dos, "");

        dos.writeByte(3);
        writeNbtStr(dos, "yPos");
        dos.writeInt(-4);

        dos.writeByte(10);
        writeNbtStr(dos, "Heightmaps");
        writeLongArray(dos, "WORLD_SURFACE", buildHeightmapLongs(worldSurfaceTopY));
        dos.writeByte(0);

        dos.writeByte(9);
        writeNbtStr(dos, "sections");
        dos.writeByte(10);
        dos.writeInt(1);

        dos.writeByte(1);
        writeNbtStr(dos, "Y");
        dos.writeByte(secY);

        dos.writeByte(10);
        writeNbtStr(dos, "biomes");
        dos.writeByte(9);
        writeNbtStr(dos, "palette");
        dos.writeByte(8);
        dos.writeInt(1);
        writeNbtStr(dos, biomeId);
        dos.writeByte(0);

        dos.writeByte(10);
        writeNbtStr(dos, "block_states");
        dos.writeByte(9);
        writeNbtStr(dos, "palette");
        dos.writeByte(10);
        dos.writeInt(palette.size());
        for (String name : palette) {
            dos.writeByte(8);
            writeNbtStr(dos, "Name");
            writeNbtStr(dos, name);
            dos.writeByte(0);
        }
        writeLongArray(dos, "data", packed);
        dos.writeByte(0);

        dos.writeByte(0);
        dos.writeByte(0);
        dos.flush();
        return baos.toByteArray();
    }

    private static void writeNbtStr(DataOutputStream dos, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        dos.writeShort(b.length);
        dos.write(b);
    }

    private static long[] buildHeightmapLongs(int absY) {
        long stored = absY - (-64) + 1;
        long[] longs = new long[37];
        for (int i = 0; i < 256; i++) {
            int longIdx = i / 7;
            int subIdx = i % 7;
            longs[longIdx] |= (stored & 0x1FFL) << (subIdx * 9);
        }
        return longs;
    }

    private static void writeLongArray(DataOutputStream dos, String name, long[] longs) throws IOException {
        dos.writeByte(12);
        writeNbtStr(dos, name);
        dos.writeInt(longs.length);
        for (long l : longs) {
            dos.writeLong(l);
        }
    }

    private static byte[] buildSingleChunkMca(byte[] chunkNbt, int cx, int cz) throws IOException {
        ByteArrayOutputStream compBaos = new ByteArrayOutputStream();
        try (DeflaterOutputStream def = new DeflaterOutputStream(compBaos)) {
            def.write(chunkNbt);
        }
        byte[] compressed = compBaos.toByteArray();
        int sectorCount = ((compressed.length + 5) + 4095) / 4096;
        byte[] mca = new byte[(2 + sectorCount) * 4096];
        ByteBuffer view = ByteBuffer.wrap(mca).order(ByteOrder.BIG_ENDIAN);

        int headerIdx = (cx + cz * 32) * 4;
        view.putInt(headerIdx, (2 << 8) | (sectorCount & 0xFF));

        int dataOff = 2 * 4096;
        view.putInt(dataOff, compressed.length + 1);
        mca[dataOff + 4] = 2;
        System.arraycopy(compressed, 0, mca, dataOff + 5, compressed.length);
        return mca;
    }
}
