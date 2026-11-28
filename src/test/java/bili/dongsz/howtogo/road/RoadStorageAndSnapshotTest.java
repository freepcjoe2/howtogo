package bili.dongsz.howtogo.road;

import bili.dongsz.howtogo.export.RegionLandscapeRenderer;
import bili.dongsz.howtogo.export.WebExportManager;
import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.AdminDivisionEditor;
import bili.dongsz.howtogo.place.PlaceAddressRecord;
import bili.dongsz.howtogo.webmap.RoadMapSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RoadStorageAndSnapshotTest {

    @Test
    void jsonAndDiskRoundTripPreservesNetworkAndDivisions(@TempDir Path tempDir) {
        RoadNetwork network = new RoadNetwork();
        RoadNode origin = network.addNode(10, 70, 20, RoadNode.Type.POI, "Sky Harbor");
        origin.setPlaceKind(PlaceKind.AIRPORT);
        origin.setAddress(PlaceAddressRecord.of("1", "Runway Blvd", "Bay", "Joe City", "", ""));
        RoadNode dest = network.addNode(410, 72, 20, RoadNode.Type.POI, "Downtown");
        dest.setPlaceKind(PlaceKind.PLACE);

        RoadSegment air = network.newSegment(RoadClass.AIR, 70, 2);
        air.setRoadId(network.allocateRoadId());
        air.addVertex(origin.x(), origin.z());
        air.addVertex(dest.x(), dest.z());
        air.setFromNode(origin.id());
        air.setToNode(dest.id());
        air.setName("Shuttle Airway");
        air.setDirection(RoadDirection.FORWARD);
        air.setLayer(2);
        network.addSegment(air);

        network.putDivision(AdminDivision.ofRect(network.allocateDivisionId(),
                AdminDivision.Level.CITY, "Joe City", 0, -200, -200, 600, 600));

        String json = RoadStorage.toJson(network);
        RoadNetwork parsed = RoadStorage.parseJson(json);
        assertEquals(2, parsed.nodeCount());
        assertEquals(1, parsed.segmentCount());
        assertEquals(1, parsed.divisionCount());

        Path file = tempDir.resolve("overworld.json");
        assertTrue(RoadStorage.save(file, network));
        RoadNetwork loaded = RoadStorage.load(file);

        RoadNode loadedOrigin = loaded.node(origin.id());
        assertNotNull(loadedOrigin);
        assertEquals(PlaceKind.AIRPORT, loadedOrigin.placeKind());
        assertEquals("Joe City", loadedOrigin.address().city());

        RoadSegment loadedSeg = loaded.segment(air.id());
        assertNotNull(loadedSeg);
        assertEquals(RoadClass.AIR, loadedSeg.roadClass());
        assertEquals(RoadDirection.FORWARD, loadedSeg.direction());
        assertEquals(2, loadedSeg.layer());
        assertEquals("Shuttle Airway", loadedSeg.name());

        RoadMapSnapshot snapshot = RoadMapSnapshot.of(
                "test-world", "minecraft:overworld", loaded, Map.of(RoadClass.AIR, 0xFF38BDF8));
        assertEquals(2, snapshot.nodes().size());
        assertEquals(1, snapshot.segments().size());
        assertTrue(snapshot.toJson(0L).contains("\"version\":" + RoadMapSnapshot.FORMAT_VERSION));
    }

    @Test
    void chunkDivisionRoundTripsThroughJsonAndContainsAssignedChunks() {
        RoadNetwork network = new RoadNetwork();
        AdminDivision district = AdminDivision.ofChunks(
                network.allocateDivisionId(),
                AdminDivision.Level.DISTRICT,
                "Old Town",
                0,
                List.of(AdminDivision.chunkKey(-2, 3), AdminDivision.chunkKey(1, 0)));
        network.putDivision(district);

        String json = RoadStorage.toJson(network);
        RoadNetwork parsed = RoadStorage.parseJson(json);

        AdminDivision loaded = parsed.division(district.id());
        assertNotNull(loaded);
        assertTrue(loaded.hasChunks());
        assertEquals(2, loaded.chunkCount());
        assertTrue(loaded.hasChunk(-2, 3));
        assertTrue(loaded.hasChunk(1, 0));
        assertTrue(loaded.contains(-32.0, 48.0));
        assertFalse(loaded.contains(0.0, 0.0));
    }

    @Test
    void snapshotAndWebExportBoundsIncludeAndClipDivisionsAndPlaceAddresses() {
        RoadNetwork network = new RoadNetwork();
        AdminDivision city = AdminDivision.ofChunks(
                1, AdminDivision.Level.CITY, "Joe City", 0,
                List.of(AdminDivision.chunkKey(0, 0), AdminDivision.chunkKey(5, 0)));
        AdminDivision insidePoly = AdminDivision.ofRect(
                2, AdminDivision.Level.DISTRICT, "Harbor", city.id(), 0, 0, 31, 31);
        AdminDivision outsidePoly = AdminDivision.ofRect(
                3, AdminDivision.Level.DISTRICT, "Far Out", 0, 400, 400, 460, 460);
        AdminDivision orphanedParentCity = AdminDivision.ofRect(
                4, AdminDivision.Level.CITY, "Far City", 0, 500, 500, 600, 600);
        AdminDivision childWithOrphanedParent = AdminDivision.ofRect(
                5, AdminDivision.Level.DISTRICT, "Border Ward", orphanedParentCity.id(),
                10, 10, 20, 20);
        network.putDivision(city);
        network.putDivision(insidePoly);
        network.putDivision(outsidePoly);
        network.putDivision(orphanedParentCity);
        network.putDivision(childWithOrphanedParent);

        RoadMapSnapshot.Place poi = new RoadMapSnapshot.Place(
                "1", "Harbor Gate", 8, 64, 8, "PLACE", "howtogo",
                List.of(), false, "", false,
                new RoadMapSnapshot.Address("12", "Dock Rd", "Harbor", "Joe City", "", "",
                        "12 Dock Rd, Harbor, Joe City", "Joe City Harbor Dock Rd 12号"));

        RoadMapSnapshot fullSnapshot = RoadMapSnapshot.of(
                "world", "minecraft:overworld", network, Map.of(), List.of(),
                RoadMapSnapshot.DARK_THEME, List.of(poi));
        assertEquals(5, fullSnapshot.divisionCount());
        assertEquals("city", fullSnapshot.divisions().get(0).levelId());
        String expectedColor = String.format("#%06X", AdminDivisionEditor.colorRgbFor(1) & 0xFFFFFF);
        assertEquals(expectedColor, fullSnapshot.divisions().get(0).color());
        assertEquals(4, fullSnapshot.divisions().get(0).chunks().length);
        assertEquals(8, fullSnapshot.divisions().get(1).points().length);

        String json = fullSnapshot.toJson(1234L);
        assertTrue(json.contains("\"divisions\":5"));
        assertTrue(json.contains("\"levelId\":\"city\""));
        assertTrue(json.contains("\"color\":\"" + expectedColor + "\""));
        assertTrue(json.contains("\"chunks\":[[0,0],[5,0]]"));
        assertTrue(json.contains("\"points\":[[0,0],[31,0],[31,31],[0,31]]"));
        assertTrue(json.contains("\"address\":{\"streetNumber\":\"12\""));
        assertTrue(json.contains("\"city\":\"Joe City\""));

        RegionLandscapeRenderer.BlockBounds bounds = RegionLandscapeRenderer.BlockBounds.of(-16, 40, -16, 40);
        RoadNetwork clipped = WebExportManager.filterNetworkByBounds(network, bounds);
        assertEquals(3, clipped.divisionCount());
        AdminDivision clippedCity = clipped.division(1);
        assertNotNull(clippedCity);
        assertEquals(1, clippedCity.chunkCount());
        assertTrue(clippedCity.hasChunk(0, 0));
        assertFalse(clippedCity.hasChunk(5, 0));
        assertNotNull(clipped.division(2));
        assertNull(clipped.division(3));
        assertNull(clipped.division(4));
        AdminDivision clippedChild = clipped.division(5);
        assertNotNull(clippedChild);
        assertEquals(0, clippedChild.parentId());
    }

    @Test
    void parseJsonRejectsBlankAndMalformedInput() {
        assertThrows(IllegalArgumentException.class, () -> RoadStorage.parseJson(""));
        assertThrows(IllegalArgumentException.class, () -> RoadStorage.parseJson("{not valid json"));
    }
}
