package bili.dongsz.howtogo.route;

import bili.dongsz.howtogo.road.RoadClass;
import bili.dongsz.howtogo.road.RoadDirection;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.road.RoadNode;
import bili.dongsz.howtogo.road.RoadSegment;
import bili.dongsz.howtogo.transit.LineStop;
import bili.dongsz.howtogo.transit.TransitLine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RoadRouterTest {

    private static RoadSegment connect(RoadNetwork network, RoadNode from, RoadNode to,
                                       RoadClass roadClass, String name) {
        RoadSegment seg = network.newSegment(roadClass, 64, 2);
        seg.addVertex(from.x(), from.z());
        seg.addVertex(to.x(), to.z());
        seg.setFromNode(from.id());
        seg.setToNode(to.id());
        if (name != null) {
            seg.setName(name);
        }
        return network.addSegment(seg);
    }

    @Test
    void walkModeRoutesAirwaysDirectlyWithFastEta() {
        RoadNetwork network = new RoadNetwork();
        RoadNode start = network.addNode(0, 64, 0, RoadNode.Type.POI, "Origin Airport");
        RoadNode end = network.addNode(1000, 64, 0, RoadNode.Type.POI, "Destination Airport");
        connect(network, start, end, RoadClass.AIR, "Skyway 1");
        // Slower parallel ground road (~178s vs 40s by air)
        connect(network, start, end, RoadClass.ROAD, "Ground Road");

        Route fastest = RoadRouter.findRoute(network, 0, 0, 1000, 0, "Destination Airport",
                TravelMode.WALK, RoutePreferences.DEFAULTS);
        assertTrue(fastest.isPresent(), "Expected direct AIR route under unified routing");
        assertEquals(40.0, fastest.estimatedSeconds(), 1.0,
                "Expected 1000 blocks at 25 b/s AIR speed (~40s)");

        Route avoidingAir = RoadRouter.findRoute(network, 0, 0, 1000, 0, "Destination Airport",
                TravelMode.WALK,
                new RoutePreferences(RoutePreference.FASTEST_TIME, Set.of(RoadClass.AIR), false));
        assertTrue(avoidingAir.isPresent(), "Expected fallback to Ground Road when avoiding AIR");
        assertTrue(avoidingAir.estimatedSeconds() > 150.0,
                "Ground road ETA should be significantly slower than AIR");
    }

    @Test
    void walkModeSupportsWaterAndIceDirectly() {
        RoadNetwork waterNet = new RoadNetwork();
        RoadNode w1 = waterNet.addNode(0, 64, 0, RoadNode.Type.POI, "Pier A");
        RoadNode w2 = waterNet.addNode(400, 64, 0, RoadNode.Type.POI, "Pier B");
        connect(waterNet, w1, w2, RoadClass.WATER, "Canal");

        Route waterRoute = RoadRouter.findRoute(waterNet, 0, 0, 400, 0, "Pier B");
        assertTrue(waterRoute.isPresent());
        assertEquals(50.0, waterRoute.estimatedSeconds(), 1.0);

        RoadNetwork iceNet = new RoadNetwork();
        RoadNode i1 = iceNet.addNode(0, 64, 0, RoadNode.Type.POI, "Ice Gate A");
        RoadNode i2 = iceNet.addNode(400, 64, 0, RoadNode.Type.POI, "Ice Gate B");
        connect(iceNet, i1, i2, RoadClass.ICE, "Ice Track");

        Route iceRoute = RoadRouter.findRoute(iceNet, 0, 0, 400, 0, "Ice Gate B");
        assertTrue(iceRoute.isPresent());
    }

    @Test
    void respectsOneWayAndClosedSegments() {
        RoadNetwork network = new RoadNetwork();
        RoadNode a = network.addNode(0, 64, 0, RoadNode.Type.POI, "A");
        RoadNode b = network.addNode(200, 64, 0, RoadNode.Type.POI, "B");
        RoadSegment seg = connect(network, a, b, RoadClass.ROAD, "One Way St");
        seg.setDirection(RoadDirection.FORWARD);

        assertTrue(RoadRouter.findRoute(network, 0, 0, 200, 0, "B").isPresent());
        assertFalse(RoadRouter.findRoute(network, 200, 0, 0, 0, "A").isPresent(),
                "Reverse travel along FORWARD one-way segment must fail");

        seg.setClosed(true);
        assertFalse(RoadRouter.findRoute(network, 0, 0, 200, 0, "B").isPresent(),
                "Closed segment must not be routed");
    }

    @Test
    void linePlannerRequiresExplicitTransitLinesAndDoesNotSynthesizeAirLines() {
        RoadNetwork network = new RoadNetwork();
        RoadNode a = network.addNode(0, 64, 0, RoadNode.Type.POI, "North Field");
        RoadNode b = network.addNode(800, 64, 0, RoadNode.Type.POI, "South Field");
        connect(network, a, b, RoadClass.AIR, "Airway");

        Trip implicit = LinePlanner.plan(network, List.of(), 0, 0, 800, 0, "South Field",
                RoutePreferences.DEFAULTS);
        assertFalse(implicit.isPresent(),
                "LinePlanner must not synthesize implicit AIR transit lines when none are defined");

        RoadNetwork railNet = new RoadNetwork();
        RoadNode r1 = railNet.addNode(0, 64, 0, RoadNode.Type.POI, "Central Station");
        RoadNode r2 = railNet.addNode(800, 64, 0, RoadNode.Type.POI, "Harbor Station");
        connect(railNet, r1, r2, RoadClass.RAIL, "Main Line Track");

        TransitLine line = new TransitLine("line-1", "Line 1", RoadClass.RAIL);
        line.addStop(LineStop.ofPlace(r1.id(), r1.name(), r1.x(), r1.z()));
        line.addStop(LineStop.ofPlace(r2.id(), r2.name(), r2.x(), r2.z()));

        Trip explicitTrip = LinePlanner.plan(railNet, List.of(line), 0, 0, 800, 0,
                "Harbor Station", RoutePreferences.DEFAULTS);
        assertTrue(explicitTrip.isPresent(),
                "Explicit RAIL TransitLine must still produce a valid journey");
        assertEquals(1, explicitTrip.rides().size());
    }
}
