package bili.dongsz.howtogo.export;

import bili.dongsz.howtogo.export.tfg.RegionProvider;
import bili.dongsz.howtogo.export.tfg.ServerCreateTrackGraph;
import bili.dongsz.howtogo.road.PlaceKind;
import bili.dongsz.howtogo.road.RoadClass;
import bili.dongsz.howtogo.road.RoadEditor;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.road.RoadNode;
import bili.dongsz.howtogo.road.RoadSegment;
import bili.dongsz.howtogo.webmap.RoadMapSnapshot;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests directly matching every issue reported in ROADMAP_RAW_DATA_REPORT.md:
 * missing Create railways & stations, orphan non-POI ENDPOINT nodes, zero-length degenerate
 * segments, unnamed continuation segments, and RoadEditor source fixes.
 */
class RoadmapSanitizationAndRailExportTest {

    private static RoadSegment putSeg(
            RoadNetwork net,
            int id,
            RoadClass cls,
            int y,
            RoadNode from,
            RoadNode to,
            String name) {
        RoadSegment seg = new RoadSegment(id, cls, y, 2);
        seg.addVertex(from.x(), from.z());
        seg.addVertex(to.x(), to.z());
        seg.setFromNode(from.id());
        seg.setToNode(to.id());
        if (name != null) {
            seg.setName(name);
        }
        net.putSegment(seg);
        return seg;
    }

    @Test
    void exportsCreateRailSegmentsAndDeduplicatesStations() {
        RoadNetwork net = new RoadNetwork();
        // Manual Derek Center Train Station POI at (1044, 64, 6817)
        RoadNode manualStation = new RoadNode(213, 1044, 64, 6817, RoadNode.Type.POI, "Derek Center Train Station");
        manualStation.setPlaceKind(PlaceKind.STATION);
        net.putNode(manualStation);

        // Orphan ENDPOINT #212 at the exact same coordinates
        RoadNode orphanEndpoint = new RoadNode(212, 1044, 64, 6817, RoadNode.Type.ENDPOINT, null);
        net.putNode(orphanEndpoint);

        // Simulated Create track graph snapshot with straight + curved track and two Create stations
        ServerCreateTrackGraph.Snapshot createSnap = new ServerCreateTrackGraph.Snapshot(
                7,
                1,
                1,
                new double[]{1000.0, 1044.0, 1200.0},
                new double[]{64.0, 64.0, 65.0},
                new double[]{6817.0, 6817.0, 6840.0},
                List.of(
                        new ServerCreateTrackGraph.Edge(0, 1,
                                new double[]{1000.0, 6817.0, 1044.0, 6817.0}, "Central Rail"),
                        new ServerCreateTrackGraph.Edge(1, 2,
                                new double[]{1044.0, 6817.0, 1120.0, 6822.0, 1200.0, 6840.0}, "Central Rail")
                ),
                List.of(
                        // Within 8 blocks of manual station #213 -> must be deduplicated
                        new ServerCreateTrackGraph.Station(1045, 64, 6817, "Derek Center"),
                        // Distinct station -> must be exported
                        new ServerCreateTrackGraph.Station(1200, 65, 6840, "North Junction")
                )
        );

        List<RoadSegment> railSegments = ServerCreateTrackGraph.toRailSegments(createSnap);
        assertEquals(2, railSegments.size());
        assertEquals(RoadClass.RAIL, railSegments.get(0).roadClass());
        assertNotNull(railSegments.get(1).curve());

        List<MapExportPayloadBuilder.ExternalStation> extStations = List.of(
                new MapExportPayloadBuilder.ExternalStation(1045, 64, 6817, "Derek Center", "create_station"),
                new MapExportPayloadBuilder.ExternalStation(1200, 65, 6840, "North Junction", "create_station")
        );

        RegionProvider.JsonSnapshot snap = MapExportPayloadBuilder.buildRoadmap(
                "world",
                "minecraft:overworld",
                net,
                false,
                null,
                1000L,
                List.of(new RoadMapSnapshot.ReadOnlyLayer("CREATE", railSegments)),
                extStations
        );

        String json = new String(snap.bytes(), StandardCharsets.UTF_8);

        // Orphan ENDPOINT #212 must be pruned; only POI #213 remains in nodes[]
        assertFalse(json.contains("\"id\":212,"), "Orphan ENDPOINT #212 should be pruned: " + json);
        assertTrue(json.contains("\"id\":213,"), "Manual station POI #213 should remain");
        assertTrue(json.contains("\"nodes\":1,\"segments\":2,\"places\":2"), "Expected 1 node, 2 rail segments, 2 places: " + json);

        // Both RAIL segments exported with source="CREATE", negative IDs, curve geometry, and graph name
        assertTrue(json.contains("\"id\":-1,\"roadClass\":\"RAIL\""));
        assertTrue(json.contains("\"id\":-2,\"roadClass\":\"RAIL\""));
        assertTrue(json.contains("\"source\":\"CREATE\""));
        assertTrue(json.contains("\"name\":\"Central Rail\""));
        assertTrue(json.contains("\"curve\":["));

        // Places contains manual #213 + deduplicated "North Junction" (NOT duplicate "Derek Center")
        assertTrue(json.contains("\"name\":\"Derek Center Train Station\""));
        assertTrue(json.contains("\"name\":\"North Junction\""));
        assertFalse(json.contains("\"name\":\"Derek Center\""), "Nearby Create station should be deduplicated");
        assertTrue(json.contains("\"source\":\"create_station\""));
        assertTrue(json.contains("\"id\":\"create:1200,6840\""));

        // Bounds clipping applies to read-only rail layers and external stations
        ExportBounds clip = ExportBounds.of(990, 1060, 6800, 6830);
        RegionProvider.JsonSnapshot clipped = MapExportPayloadBuilder.buildRoadmap(
                "world",
                "minecraft:overworld",
                net,
                false,
                clip,
                1000L,
                List.of(new RoadMapSnapshot.ReadOnlyLayer("CREATE", railSegments)),
                extStations
        );
        String clippedJson = new String(clipped.bytes(), StandardCharsets.UTF_8);
        assertTrue(clippedJson.contains("\"name\":\"Derek Center Train Station\""));
        assertFalse(clippedJson.contains("\"name\":\"North Junction\""), "Out-of-bounds station should be clipped");
        assertTrue(clippedJson.contains("\"places\":1"), "Expected 1 place inside clip bounds: " + clippedJson);

        // regionsNearNetwork accounts for Create rail segments too
        Set<String> regions = MapExportPayloadBuilder.regionsNearNetwork(new RoadNetwork(), railSegments, 0);
        assertTrue(regions.contains(MapExportPayloadBuilder.regionKey(
                Math.floorDiv(1200, 512), Math.floorDiv(6840, 512))));
    }

    @Test
    void collapsesZeroLengthStubAndPreservesPortRoadConnectivity() {
        // Reproduces Port Rd. #179 (ROAD 101->102) + #180 (zero-length PATH 102->15) + #181 (PATH 15->103)
        RoadNetwork net = new RoadNetwork();
        RoadNode n101 = new RoadNode(101, 1009, 65, 6659, RoadNode.Type.ENDPOINT, null);
        RoadNode n102 = new RoadNode(102, 1006, 65, 6657, RoadNode.Type.ENDPOINT, null);
        RoadNode n15 = new RoadNode(15, 1006, 64, 6657, RoadNode.Type.JUNCTION, null);
        RoadNode n103 = new RoadNode(103, 1000, 64, 6651, RoadNode.Type.ENDPOINT, null);
        net.putNode(n101);
        net.putNode(n102);
        net.putNode(n15);
        net.putNode(n103);

        putSeg(net, 179, RoadClass.ROAD, 65, n101, n102, "Port Rd.");
        putSeg(net, 180, RoadClass.PATH, 65, n102, n15, "Port Rd.");
        putSeg(net, 181, RoadClass.PATH, 64, n15, n103, null);

        RoadNetwork clean = MapExportPayloadBuilder.sanitizeNetworkForExport(net);

        // Zero-length segment #180 dropped
        assertNull(clean.segment(180));
        assertEquals(2, clean.segmentCount());

        // #179 now connects directly to surviving canonical node #15
        RoadSegment s179 = clean.segment(179);
        RoadSegment s181 = clean.segment(181);
        assertNotNull(s179);
        assertNotNull(s181);
        assertEquals(15, s179.toNode());
        assertEquals(15, s181.fromNode());
        assertNull(clean.node(102), "Merged duplicate node #102 should be pruned");

        // Port Rd. is purely ROAD, and unnamed PATH #181 does NOT falsely inherit "Port Rd."
        assertEquals("Port Rd.", s179.name());
        assertEquals(RoadClass.ROAD, s179.roadClass());
        assertNull(s181.name());
    }

    @Test
    void propagatesRoadNamesAlongChainsAndCollinearGridContinuationsWithoutOvernaming() {
        RoadNetwork net = new RoadNetwork();

        // 1. Derek Ave. (x=1023) crossing Cave Blvd (z=6754), N 4th St. (z=6737), N 5th St. (z=6722), N 6th St. (z=6706)
        RoadNode nDerekSouth = new RoadNode(40, 1023, 63, 6770, RoadNode.Type.ENDPOINT, null);
        RoadNode n50 = new RoadNode(50, 1023, 63, 6754, RoadNode.Type.JUNCTION, null);
        RoadNode n65 = new RoadNode(65, 1023, 63, 6737, RoadNode.Type.JUNCTION, null);
        RoadNode n201 = new RoadNode(201, 1023, 63, 6722, RoadNode.Type.JUNCTION, null);
        RoadNode n205 = new RoadNode(205, 1023, 63, 6706, RoadNode.Type.JUNCTION, null);
        RoadNode nCaveW = new RoadNode(41, 1006, 63, 6754, RoadNode.Type.ENDPOINT, null);
        RoadNode nCaveE = new RoadNode(42, 1038, 63, 6754, RoadNode.Type.ENDPOINT, null);
        RoadNode n51 = new RoadNode(51, 1006, 72, 6722, RoadNode.Type.JUNCTION, null);
        RoadNode n5W = new RoadNode(53, 975, 72, 6722, RoadNode.Type.ENDPOINT, null);
        RoadNode nHyN = new RoadNode(54, 1006, 63, 6706, RoadNode.Type.ENDPOINT, null);
        RoadNode nHyS = new RoadNode(55, 1006, 63, 6737, RoadNode.Type.ENDPOINT, null);
        RoadNode n206 = new RoadNode(206, 1038, 63, 6722, RoadNode.Type.ENDPOINT, null);
        for (RoadNode n : List.of(nDerekSouth, n50, n65, n201, n205, nCaveW, nCaveE, n51, n5W, nHyN, nHyS, n206)) {
            net.putNode(n);
        }
        putSeg(net, 10, RoadClass.ROAD, 63, nDerekSouth, n50, "Derek Ave.");
        putSeg(net, 11, RoadClass.ROAD, 63, nCaveW, n50, "Cave Blvd");
        putSeg(net, 12, RoadClass.ROAD, 63, n50, nCaveE, "Cave Blvd");
        putSeg(net, 145, RoadClass.ROAD, 63, n50, n65, null);
        putSeg(net, 295, RoadClass.ROAD, 63, n65, n201, null);
        putSeg(net, 298, RoadClass.ROAD, 63, n201, n205, null);

        // N 5th St. continuing east across HyJoeJin Ave. and Derek Ave. (with Y changing 72 -> 63, same layer 0)
        putSeg(net, 20, RoadClass.ROAD, 72, n5W, n51, "N 5th St.");
        putSeg(net, 21, RoadClass.ROAD, 63, nHyS, n51, "HyJoeJin Ave.");
        putSeg(net, 22, RoadClass.ROAD, 63, n51, nHyN, "HyJoeJin Ave.");
        putSeg(net, 285, RoadClass.ROAD, 72, n51, n201, null);
        putSeg(net, 299, RoadClass.ROAD, 63, n201, n206, null);

        // 2. W 5th St. continuing north across crossing PATH #238/#239 into spur #237
        RoadNode nW5S = new RoadNode(60, 942, 65, 6754, RoadNode.Type.ENDPOINT, null);
        RoadNode n52 = new RoadNode(52, 942, 72, 6722, RoadNode.Type.JUNCTION, null);
        RoadNode n204 = new RoadNode(204, 942, 72, 6706, RoadNode.Type.ENDPOINT, null);
        RoadNode n153 = new RoadNode(153, 942, 65, 6605, RoadNode.Type.JUNCTION, null);
        RoadNode n152 = new RoadNode(152, 942, 65, 6591, RoadNode.Type.ENDPOINT, null);
        RoadNode n114 = new RoadNode(114, 950, 65, 6609, RoadNode.Type.ENDPOINT, null);
        RoadNode n116 = new RoadNode(116, 937, 65, 6609, RoadNode.Type.ENDPOINT, null);
        for (RoadNode n : List.of(nW5S, n52, n204, n153, n152, n114, n116)) {
            net.putNode(n);
        }
        putSeg(net, 30, RoadClass.ROAD, 65, nW5S, n52, "W 5th St.");
        putSeg(net, 292, RoadClass.ROAD, 72, n52, n204, null);
        putSeg(net, 293, RoadClass.ROAD, 72, n204, n153, null);
        putSeg(net, 237, RoadClass.ROAD, 65, n153, n152, null);
        putSeg(net, 238, RoadClass.PATH, 65, n114, n153, null);
        putSeg(net, 239, RoadClass.PATH, 65, n153, n116, null);

        // 3. Airport West Rd. winding degree-2 chain ending at Airport Rd. (PATH)
        RoadNode nAW0 = new RoadNode(167, 824, 66, 6815, RoadNode.Type.ENDPOINT, null);
        RoadNode n168 = new RoadNode(168, 835, 66, 6830, RoadNode.Type.ENDPOINT, null);
        RoadNode n169 = new RoadNode(169, 840, 66, 6825, RoadNode.Type.ENDPOINT, null);
        RoadNode n170 = new RoadNode(170, 840, 66, 6775, RoadNode.Type.ENDPOINT, null);
        RoadNode n193 = new RoadNode(193, 913, 66, 6754, RoadNode.Type.ENDPOINT, null);
        RoadNode nAirEnd = new RoadNode(194, 942, 66, 6754, RoadNode.Type.ENDPOINT, null);
        for (RoadNode n : List.of(nAW0, n168, n169, n170, n193, nAirEnd)) {
            net.putNode(n);
        }
        putSeg(net, 254, RoadClass.ROAD, 66, nAW0, n168, "Airport West Rd.");
        putSeg(net, 255, RoadClass.ROAD, 66, n168, n169, null);
        putSeg(net, 256, RoadClass.ROAD, 66, n169, n170, null);
        putSeg(net, 281, RoadClass.ROAD, 66, n170, n193, null);
        putSeg(net, 282, RoadClass.PATH, 66, n193, nAirEnd, "Airport Rd.");

        // 4. Unnamed isolated grid (Grand Bay Mansion) must stay unnamed
        RoadNode g1 = new RoadNode(154, 784, 97, 6593, RoadNode.Type.ENDPOINT, null);
        RoadNode g2 = new RoadNode(155, 799, 97, 6593, RoadNode.Type.ENDPOINT, null);
        net.putNode(g1);
        net.putNode(g2);
        putSeg(net, 240, RoadClass.ROAD, 97, g1, g2, null);

        // 5. Conflicting opposite names meeting an unnamed middle segment must stay unnamed
        RoadNode c1 = new RoadNode(300, 0, 64, 0, RoadNode.Type.ENDPOINT, null);
        RoadNode c2 = new RoadNode(301, 20, 64, 0, RoadNode.Type.ENDPOINT, null);
        RoadNode c3 = new RoadNode(302, 40, 64, 0, RoadNode.Type.ENDPOINT, null);
        RoadNode c4 = new RoadNode(303, 60, 64, 0, RoadNode.Type.ENDPOINT, null);
        for (RoadNode n : List.of(c1, c2, c3, c4)) {
            net.putNode(n);
        }
        putSeg(net, 400, RoadClass.ROAD, 64, c1, c2, "West St");
        putSeg(net, 401, RoadClass.ROAD, 64, c2, c3, null);
        putSeg(net, 402, RoadClass.ROAD, 64, c3, c4, "East St");

        RoadNetwork clean = MapExportPayloadBuilder.sanitizeNetworkForExport(net);

        // Derek Ave. straight north continuation
        assertEquals("Derek Ave.", clean.segment(145).name());
        assertEquals("Derek Ave.", clean.segment(295).name());
        assertEquals("Derek Ave.", clean.segment(298).name());

        // N 5th St. straight east continuation
        assertEquals("N 5th St.", clean.segment(285).name());
        assertEquals("N 5th St.", clean.segment(299).name());

        // W 5th St. straight north continuation including spur #237, while crossing PATH stays unnamed
        assertEquals("W 5th St.", clean.segment(292).name());
        assertEquals("W 5th St.", clean.segment(293).name());
        assertEquals("W 5th St.", clean.segment(237).name());
        assertNull(clean.segment(238).name());
        assertNull(clean.segment(239).name());

        // Airport West Rd. winding ROAD chain stops at PATH Airport Rd.
        assertEquals("Airport West Rd.", clean.segment(255).name());
        assertEquals("Airport West Rd.", clean.segment(256).name());
        assertEquals("Airport West Rd.", clean.segment(281).name());
        assertEquals("Airport Rd.", clean.segment(282).name());

        // Isolated grid & conflicting middle segment remain unnamed
        assertNull(clean.segment(240).name());
        assertNull(clean.segment(401).name());
    }

    @Test
    void roadEditorPreventsOrphansZeroLengthStubsAndInheritsExtensionNames() {
        RoadNetwork net = new RoadNetwork();
        RoadEditor editor = new RoadEditor(net);

        // 1. Single draw click then placePoi must prune the abandoned ENDPOINT node (no #212 orphan)
        int orphanId = editor.addChainPoint(1044, 64, 6817, RoadSegment.NO_NODE);
        assertNotNull(net.node(orphanId));
        RoadEditor.PoiPlacement placed = editor.placePoi(1044, 64, 6817);
        assertTrue(placed.created());
        assertNull(net.node(orphanId), "Abandoned single-click ENDPOINT must be pruned on placePoi");
        assertEquals(1, net.nodeCount());

        // 2. Drawing on the exact same (x, z) must not create a zero-length segment
        int a = editor.addChainPoint(100, 64, 100, RoadSegment.NO_NODE);
        int same = editor.addChainPoint(100, 65, 100, RoadSegment.NO_NODE);
        assertEquals(a, same);
        assertEquals(0, net.segmentCount());

        // 3. Draw a named road and extend from its free end -> inherits name automatically
        int b = editor.addChainPoint(120, 64, 100, RoadSegment.NO_NODE);
        assertEquals(1, net.segmentCount());
        int firstSegId = net.segments().iterator().next().id();
        editor.setRoadName(firstSegId, "Airport West Rd.");
        editor.finishChain();

        // Resume drawing from node b (degree-1 endpoint) around a bend -> inherits "Airport West Rd."
        editor.addChainPoint(120, 64, 100, b);
        int c = editor.addChainPoint(130, 64, 115, RoadSegment.NO_NODE);
        assertEquals(2, net.segmentCount());
        for (RoadSegment seg : net.segments()) {
            assertEquals("Airport West Rd.", seg.name());
        }
        editor.finishChain();

        // 4. Add a cross street at b (turning ~90° at a degree-2 junction) -> must NOT inherit name
        editor.addChainPoint(120, 64, 100, b);
        int crossEnd = editor.addChainPoint(120, 64, 130, RoadSegment.NO_NODE);
        RoadSegment crossSeg = net.segments().stream()
                .filter(s -> (s.fromNode() == b && s.toNode() == crossEnd)
                        || (s.toNode() == b && s.fromNode() == crossEnd))
                .findFirst().orElseThrow();
        assertNull(crossSeg.name(), "Perpendicular cross street must not inherit road name");
        editor.finishChain();

        // 5. Deleting a node must prune neighbor nodes left with 0 segments
        editor.selectNode(b);
        assertTrue(editor.deleteSelection());
        assertNull(net.node(b));
        assertNull(net.node(a), "Orphaned endpoint a must be pruned after deleting b");
        assertNull(net.node(c), "Orphaned endpoint c must be pruned after deleting b");
        assertNull(net.node(crossEnd), "Orphaned endpoint crossEnd must be pruned after deleting b");
        // POI must survive
        assertNotNull(net.node(placed.nodeId()));
    }
}
