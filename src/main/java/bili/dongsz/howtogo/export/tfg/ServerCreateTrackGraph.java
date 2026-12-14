package bili.dongsz.howtogo.export.tfg;

import bili.dongsz.howtogo.HowToGo;
import bili.dongsz.howtogo.road.RoadClass;
import bili.dongsz.howtogo.road.RoadCurve;
import bili.dongsz.howtogo.road.RoadSegment;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.fml.ModList;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Dedicated-server-safe reflective reader for Create's common/server {@code GlobalRailwayManager}
 * ({@code com.simibubi.create.Create.RAILWAYS}). Zero client-class imports and zero compile-time
 * dependency on Create.
 *
 * <p>Reads every {@code TrackGraph} persisted in Create's server railway manager for a given
 * dimension, including smooth Bezier curves and {@code GlobalStation} positions/names, even when
 * chunks are unloaded. Always executes graph traversal on the Minecraft server thread.
 */
public final class ServerCreateTrackGraph {

    private static final String MOD_ID = "create";

    private static final String CREATE_MAIN = "com.simibubi.create.Create";
    private static final String RAILWAY_MANAGER = "com.simibubi.create.content.trains.GlobalRailwayManager";
    private static final String TRACK_GRAPH = "com.simibubi.create.content.trains.graph.TrackGraph";
    private static final String TRACK_NODE = "com.simibubi.create.content.trains.graph.TrackNode";
    private static final String NODE_LOCATION = "com.simibubi.create.content.trains.graph.TrackNodeLocation";
    private static final String TRACK_EDGE = "com.simibubi.create.content.trains.graph.TrackEdge";
    private static final String EDGE_POINT_TYPE = "com.simibubi.create.content.trains.graph.EdgePointType";
    private static final String EDGE_POINT = "com.simibubi.create.content.trains.signal.SingleBlockEntityEdgePoint";
    private static final String GLOBAL_STATION = "com.simibubi.create.content.trains.station.GlobalStation";

    private static final int MAX_CURVE_VERTICES = 24;
    private static final double CURVE_VERTEX_SPACING = 2.0;
    private static final double ENDS_MATCH_BLOCKS = 4.0;
    private static final int SYNTHETIC_RAIL_ID_BASE = 1_000_000_000;

    private static volatile boolean resolved;
    private static volatile boolean available;
    private static volatile boolean warned;

    private static Field railwaysField;
    private static Field trackNetworksField;
    private static Field versionField;
    private static Method getNodesMethod;
    private static Method locateNodeMethod;
    private static Method getConnectionsFromMethod;
    private static Method getPointsMethod;
    private static Field graphNameField;
    private static Object stationType;
    private static Class<?> nodeLocationClass;
    private static Class<?> trackGraphClass;
    private static Method nodeGetNetIdMethod;
    private static Method locationGetLocationMethod;
    private static Method locationGetDimensionMethod;
    private static Method edgeIsTurnMethod;
    private static Method edgeGetLengthMethod;
    private static Method edgeGetPositionMethod;
    private static Class<?> stationClass;
    private static Field stationNameField;
    private static Method stationBlockPosMethod;
    private static Method stationDimensionMethod;

    private ServerCreateTrackGraph() {
    }

    public record Station(int x, int y, int z, String name) {
    }

    public record Edge(int from, int to, double[] polyline, String graphName) {
    }

    public record Snapshot(
        int version,
        int graphs,
        int curves,
        double[] nodeX,
        double[] nodeY,
        double[] nodeZ,
        List<Edge> edges,
        List<Station> stations
    ) {
        public static final Snapshot EMPTY = new Snapshot(
            0, 0, 0, new double[0], new double[0], new double[0], List.of(), List.of()
        );

        public boolean isEmpty() {
            return edges.isEmpty() && stations.isEmpty();
        }
    }

    public static boolean available() {
        resolve();
        return available;
    }

    /** Returns Create's GlobalRailwayManager version counter, or Integer.MIN_VALUE if unavailable. */
    public static int version() {
        if (!available()) {
            return Integer.MIN_VALUE;
        }
        try {
            Object manager = railwaysField.get(null);
            return manager == null ? Integer.MIN_VALUE : versionField.getInt(manager);
        } catch (ReflectiveOperationException | RuntimeException e) {
            warnUnavailable(e);
            return Integer.MIN_VALUE;
        }
    }

    /**
     * Reads Create's server railway graph for {@code canonicalDimensionId} on the Minecraft server
     * thread to avoid concurrent modification with Create's tick loop.
     */
    public static Snapshot readOnServerThread(MinecraftServer server, String canonicalDimensionId) {
        if (server == null || !server.isRunning() || canonicalDimensionId == null || !available()) {
            return Snapshot.EMPTY;
        }
        if (server.isSameThread()) {
            return readUnsafe(canonicalDimensionId);
        }
        CompletableFuture<Snapshot> fut = server.submit(() -> readUnsafe(canonicalDimensionId));
        try {
            Snapshot snap = fut.get(5, TimeUnit.SECONDS);
            return snap != null ? snap : Snapshot.EMPTY;
        } catch (Exception e) {
            HowToGo.LOGGER.warn("[HowToGo] export | timed out reading Create server track graph for {}: {}",
                canonicalDimensionId, e.toString());
            return Snapshot.EMPTY;
        }
    }

    /**
     * Converts a Create track graph snapshot into {@link RoadClass#RAIL} segments with precise
     * Bezier display curves. Deterministic ordering so HTTP ETag hashes stay stable.
     */
    public static List<RoadSegment> toRailSegments(Snapshot snapshot) {
        if (snapshot == null || snapshot.edges().isEmpty()) {
            return List.of();
        }
        double[] nodeY = snapshot.nodeY();
        List<RoadSegment> segments = new ArrayList<>(snapshot.edges().size());
        int nextId = SYNTHETIC_RAIL_ID_BASE;

        for (Edge edge : snapshot.edges()) {
            double[] polyline = edge.polyline();
            if (polyline == null || polyline.length < 4) {
                continue;
            }
            int vertices = polyline.length / 2;
            int y = (edge.from() >= 0 && edge.from() < nodeY.length && edge.to() >= 0 && edge.to() < nodeY.length)
                ? (int) Math.round((nodeY[edge.from()] + nodeY[edge.to()]) * 0.5)
                : 64;

            RoadSegment seg = new RoadSegment(nextId++, RoadClass.RAIL, y, vertices);
            List<double[]> display = new ArrayList<>(vertices);
            for (int v = 0; v < vertices; v++) {
                double px = polyline[v * 2];
                double pz = polyline[v * 2 + 1];
                seg.addVertex((int) Math.round(px), (int) Math.round(pz));
                display.add(new double[]{px, pz});
            }
            if (seg.length() < 1e-6) {
                continue;
            }
            if (edge.graphName() != null && !edge.graphName().isBlank()) {
                seg.setName(edge.graphName());
            }
            RoadCurve curve = RoadCurve.precise(display);
            if (curve != null) {
                seg.setCurve(curve);
            }
            segments.add(seg);
        }
        return segments;
    }

    private static Snapshot readUnsafe(String canonicalDimensionId) {
        if (!available()) {
            return Snapshot.EMPTY;
        }
        try {
            Object manager = railwaysField.get(null);
            if (manager == null) {
                return Snapshot.EMPTY;
            }
            int version = versionField.getInt(manager);
            Object networks = trackNetworksField.get(manager);
            if (!(networks instanceof Map<?, ?> graphs) || graphs.isEmpty()) {
                return new Snapshot(version, 0, 0, new double[0], new double[0], new double[0],
                    List.of(), List.of());
            }

            List<Double> xs = new ArrayList<>();
            List<Double> ys = new ArrayList<>();
            List<Double> zs = new ArrayList<>();
            List<Edge> edges = new ArrayList<>();
            List<Station> stations = new ArrayList<>();
            int curves = 0;
            int graphCount = 0;

            // Sort graphs deterministically by key string so snapshot order & ETags stay stable
            List<Map.Entry<?, ?>> sortedGraphs = new ArrayList<>(graphs.entrySet());
            sortedGraphs.sort(Comparator.comparing(e -> String.valueOf(e.getKey())));

            for (Map.Entry<?, ?> graphEntry : sortedGraphs) {
                Object graph = graphEntry.getValue();
                if (graph == null || !trackGraphClass.isInstance(graph)) {
                    continue;
                }
                graphCount++;
                String graphName = readGraphName(graph);

                Object nodes = getNodesMethod.invoke(graph);
                if (!(nodes instanceof Set<?> locations)) {
                    continue;
                }

                Map<Integer, Integer> byId = new HashMap<>();
                List<Object> graphNodes = new ArrayList<>();
                List<Integer> graphIndices = new ArrayList<>();

                // Collect matching nodes in this dimension and sort by netId for deterministic ordering
                record LocatedNode(int netId, Object node, Vec3 pos) {}
                List<LocatedNode> located = new ArrayList<>();
                for (Object location : locations) {
                    if (!nodeLocationClass.isInstance(location) || !inDimension(location, canonicalDimensionId)) {
                        continue;
                    }
                    Object node = locateNodeMethod.invoke(graph, location);
                    if (node == null) {
                        continue;
                    }
                    Object netId = nodeGetNetIdMethod.invoke(node);
                    if (!(netId instanceof Integer id)) {
                        continue;
                    }
                    located.add(new LocatedNode(id, node, nodePosition(location)));
                }
                located.sort(Comparator.comparingInt(LocatedNode::netId));

                for (LocatedNode ln : located) {
                    if (byId.containsKey(ln.netId())) {
                        continue;
                    }
                    xs.add(ln.pos().x);
                    ys.add(ln.pos().y);
                    zs.add(ln.pos().z);
                    int index = xs.size() - 1;
                    byId.put(ln.netId(), index);
                    graphNodes.add(ln.node());
                    graphIndices.add(index);
                }

                for (int n = 0; n < graphNodes.size(); n++) {
                    Object node = graphNodes.get(n);
                    int index = graphIndices.get(n);
                    Object connections = getConnectionsFromMethod.invoke(graph, node);
                    if (!(connections instanceof Map<?, ?> neighbours)) {
                        continue;
                    }
                    List<Map.Entry<Integer, Object>> sortedNeighbours = new ArrayList<>();
                    for (Map.Entry<?, ?> entry : neighbours.entrySet()) {
                        Object other = entry.getKey();
                        Object edge = entry.getValue();
                        if (other == null || edge == null) {
                            continue;
                        }
                        Object otherNetId = nodeGetNetIdMethod.invoke(other);
                        if (!(otherNetId instanceof Integer otherId)) {
                            continue;
                        }
                        Integer otherIndex = byId.get(otherId);
                        if (otherIndex == null || otherIndex <= index) {
                            continue;
                        }
                        sortedNeighbours.add(Map.entry(otherIndex, edge));
                    }
                    sortedNeighbours.sort(Comparator.comparingInt(Map.Entry::getKey));

                    for (Map.Entry<Integer, Object> entry : sortedNeighbours) {
                        int otherIndex = entry.getKey();
                        Object edge = entry.getValue();
                        double[] polyline = geometry(graph, edge,
                            new double[]{xs.get(index), zs.get(index)},
                            new double[]{xs.get(otherIndex), zs.get(otherIndex)});
                        if (polyline.length < 4) {
                            continue;
                        }
                        if (Boolean.TRUE.equals(edgeIsTurnMethod.invoke(edge))) {
                            curves++;
                        }
                        edges.add(new Edge(index, otherIndex, polyline, graphName));
                    }
                }

                Object points = getPointsMethod.invoke(graph, stationType);
                if (points instanceof Collection<?> edgePoints) {
                    for (Object point : edgePoints) {
                        if (!stationClass.isInstance(point)) {
                            continue;
                        }
                        Station station = station(point, canonicalDimensionId);
                        if (station != null) {
                            stations.add(station);
                        }
                    }
                }
            }

            stations.sort(Comparator.comparing((Station s) -> s.name() == null ? "" : s.name())
                .thenComparingInt(Station::x)
                .thenComparingInt(Station::z));

            double[] nodeX = new double[xs.size()];
            double[] nodeY = new double[ys.size()];
            double[] nodeZ = new double[zs.size()];
            for (int i = 0; i < nodeX.length; i++) {
                nodeX[i] = xs.get(i);
                nodeY[i] = ys.get(i);
                nodeZ[i] = zs.get(i);
            }
            return new Snapshot(version, graphCount, curves, nodeX, nodeY, nodeZ,
                List.copyOf(edges), List.copyOf(stations));
        } catch (ReflectiveOperationException | RuntimeException e) {
            warnUnavailable(e);
            return Snapshot.EMPTY;
        }
    }

    private static String readGraphName(Object graph) {
        if (graphNameField == null) {
            return null;
        }
        try {
            Object raw = graphNameField.get(graph);
            if (raw instanceof String text) {
                String trimmed = text.trim();
                // Ignore auto-generated UUID-style internal names if Create stores them
                if (!trimmed.isEmpty() && !trimmed.matches("^[0-9a-fA-F]{8}-[0-9a-fA-F-]{27}$")) {
                    return trimmed;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return null;
    }

    private static double[] geometry(Object graph, Object edge, double[] from, double[] to)
            throws ReflectiveOperationException {
        if (!Boolean.TRUE.equals(edgeIsTurnMethod.invoke(edge))) {
            return new double[]{from[0], from[1], to[0], to[1]};
        }
        double length = (Double) edgeGetLengthMethod.invoke(edge);
        int steps = (int) Math.ceil(length / CURVE_VERTEX_SPACING);
        steps = Math.max(1, Math.min(MAX_CURVE_VERTICES, steps));
        double[] samples = new double[(steps + 1) * 2];
        for (int i = 0; i <= steps; i++) {
            Vec3 point = (Vec3) edgeGetPositionMethod.invoke(edge, graph, i / (double) steps);
            samples[i * 2] = point.x;
            samples[i * 2 + 1] = point.z;
        }
        double[] oriented = orient(samples, from[0], from[1], to[0], to[1]);
        if (!endsMatch(oriented, from[0], from[1], to[0], to[1])) {
            return oriented;
        }
        int points = oriented.length / 2;
        if (points <= 2) {
            return new double[]{from[0], from[1], to[0], to[1]};
        }
        double[] pinned = new double[oriented.length];
        pinned[0] = from[0];
        pinned[1] = from[1];
        for (int i = 1; i < points - 1; i++) {
            pinned[i * 2] = oriented[i * 2];
            pinned[i * 2 + 1] = oriented[i * 2 + 1];
        }
        pinned[(points - 1) * 2] = to[0];
        pinned[(points - 1) * 2 + 1] = to[1];
        return pinned;
    }

    private static double[] orient(double[] polyline, double fromX, double fromZ, double toX, double toZ) {
        int points = polyline.length / 2;
        if (points < 2) {
            return polyline;
        }
        double headToFrom = distanceSq(polyline[0], polyline[1], fromX, fromZ);
        double headToTo = distanceSq(polyline[0], polyline[1], toX, toZ);
        if (headToTo >= headToFrom) {
            return polyline;
        }
        double[] flipped = new double[polyline.length];
        for (int i = 0; i < points; i++) {
            int source = (points - 1 - i) * 2;
            flipped[i * 2] = polyline[source];
            flipped[i * 2 + 1] = polyline[source + 1];
        }
        return flipped;
    }

    private static boolean endsMatch(double[] polyline, double fromX, double fromZ, double toX, double toZ) {
        int last = polyline.length - 2;
        return distanceSq(polyline[0], polyline[1], fromX, fromZ) <= ENDS_MATCH_BLOCKS * ENDS_MATCH_BLOCKS
            && distanceSq(polyline[last], polyline[last + 1], toX, toZ) <= ENDS_MATCH_BLOCKS * ENDS_MATCH_BLOCKS;
    }

    private static double distanceSq(double ax, double az, double bx, double bz) {
        double dx = ax - bx;
        double dz = az - bz;
        return dx * dx + dz * dz;
    }

    private static Vec3 nodePosition(Object location) {
        try {
            return (Vec3) locationGetLocationMethod.invoke(location);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return Vec3.ZERO;
        }
    }

    private static boolean inDimension(Object location, String canonicalDimensionId)
            throws ReflectiveOperationException {
        Object nodeDimension = locationGetDimensionMethod.invoke(location);
        return matchesDimension(nodeDimension, canonicalDimensionId);
    }

    private static boolean matchesDimension(Object dimKey, String canonicalDimensionId) {
        if (dimKey == null) {
            return true;
        }
        if (dimKey instanceof ResourceKey<?> key) {
            return key.location().toString().equalsIgnoreCase(canonicalDimensionId);
        }
        return dimKey.toString().equalsIgnoreCase(canonicalDimensionId);
    }

    private static Station station(Object point, String canonicalDimensionId)
            throws ReflectiveOperationException {
        Object pointDimension = stationDimensionMethod.invoke(point);
        if (pointDimension != null && !matchesDimension(pointDimension, canonicalDimensionId)) {
            return null;
        }
        Object pos = stationBlockPosMethod.invoke(point);
        if (!(pos instanceof BlockPos blockPos)) {
            return null;
        }
        Object name = stationNameField.get(point);
        String text = name instanceof String s && !s.isBlank() ? s.trim() : null;
        return new Station(blockPos.getX(), blockPos.getY(), blockPos.getZ(), text);
    }

    private static void resolve() {
        if (resolved) {
            return;
        }
        synchronized (ServerCreateTrackGraph.class) {
            if (resolved) {
                return;
            }
            bind();
        }
    }

    private static void bind() {
        try {
            if (ModList.get() == null || !ModList.get().isLoaded(MOD_ID)) {
                return;
            }
            Class<?> createMain = Class.forName(CREATE_MAIN);
            Class<?> manager = Class.forName(RAILWAY_MANAGER);
            trackGraphClass = Class.forName(TRACK_GRAPH);
            Class<?> node = Class.forName(TRACK_NODE);
            nodeLocationClass = Class.forName(NODE_LOCATION);
            Class<?> edge = Class.forName(TRACK_EDGE);
            Class<?> pointType = Class.forName(EDGE_POINT_TYPE);
            Class<?> edgePoint = Class.forName(EDGE_POINT);
            stationClass = Class.forName(GLOBAL_STATION);

            railwaysField = createMain.getField("RAILWAYS");
            trackNetworksField = manager.getField("trackNetworks");
            versionField = manager.getField("version");
            getNodesMethod = trackGraphClass.getMethod("getNodes");
            locateNodeMethod = trackGraphClass.getMethod("locateNode", nodeLocationClass);
            getConnectionsFromMethod = trackGraphClass.getMethod("getConnectionsFrom", node);
            getPointsMethod = trackGraphClass.getMethod("getPoints", pointType);
            try {
                graphNameField = trackGraphClass.getField("name");
            } catch (NoSuchFieldException ignored) {
                graphNameField = null;
            }
            stationType = pointType.getField("STATION").get(null);
            nodeGetNetIdMethod = node.getMethod("getNetId");
            locationGetLocationMethod = nodeLocationClass.getMethod("getLocation");
            locationGetDimensionMethod = nodeLocationClass.getMethod("getDimension");
            edgeIsTurnMethod = edge.getMethod("isTurn");
            edgeGetLengthMethod = edge.getMethod("getLength");
            edgeGetPositionMethod = edge.getMethod("getPosition", trackGraphClass, double.class);
            stationNameField = stationClass.getField("name");
            stationBlockPosMethod = edgePoint.getMethod("getBlockEntityPos");
            stationDimensionMethod = edgePoint.getMethod("getBlockEntityDimension");

            available = true;
            HowToGo.logInfo("[HowToGo] export | Create server track graph bound reflectively ({})", CREATE_MAIN);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            available = false;
            warnUnavailable(e);
        } finally {
            resolved = true;
        }
    }

    private static void warnUnavailable(Throwable cause) {
        if (warned) {
            return;
        }
        warned = true;
        HowToGo.LOGGER.warn("[HowToGo] export | Create server track graph unavailable ({}); "
            + "automatic RAIL export disabled", cause.toString());
    }
}
