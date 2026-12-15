package bili.dongsz.howtogo.export;

import bili.dongsz.howtogo.export.tfg.RegionProvider;
import bili.dongsz.howtogo.export.tfg.TfgtFormat;
import bili.dongsz.howtogo.place.AddressFormatMode;
import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.AdminDivisionEditor;
import bili.dongsz.howtogo.place.PlaceKeys;
import bili.dongsz.howtogo.place.ResolvedPlaceAddress;
import bili.dongsz.howtogo.road.PlaceKind;
import bili.dongsz.howtogo.road.RoadChains;
import bili.dongsz.howtogo.road.RoadClass;
import bili.dongsz.howtogo.road.RoadCurve;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.road.RoadNode;
import bili.dongsz.howtogo.road.RoadSegment;
import bili.dongsz.howtogo.webmap.RoadMapSnapshot;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java builders for bounds-filtered HowToGo Roadmap (RoadMapSnapshot v3 JSON) and
 * Administration Map (hierarchical Region > Province > City > District JSON) export payloads.
 */
public final class MapExportPayloadBuilder {

    public static final int ADMIN_MAP_FORMAT_VERSION = 1;

    private static final double MIN_SEGMENT_LENGTH = 1e-6;
    private static final double COLLINEAR_COS_THRESHOLD = Math.cos(Math.toRadians(20.0));
    private static final double STATION_DEDUPE_DISTANCE_SQ = 8.0 * 8.0;
    private static final int MAX_NAME_PROPAGATION_PASSES = 64;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /**
     * External read-only transit station (for example a Create {@code GlobalStation}) merged into
     * roadmap {@code places[]} when no manual HowToGo station POI already occupies the spot.
     */
    public record ExternalStation(int x, int y, int z, String name, String source) {
    }

    private MapExportPayloadBuilder() {
    }

    /**
     * Produces a clean, export-ready deep copy of {@code source}:
     * <ol>
     *   <li>Collapses degenerate zero-length segments (remapping coincident endpoint nodes so graph
     *       connectivity is preserved and stub segments of another road class do not pollute roads).</li>
     *   <li>Prunes isolated non-POI nodes ({@code ENDPOINT}/{@code JUNCTION}) with zero connected
     *       segments while keeping all {@code POI} landmarks intact, and reconciles non-POI node types.</li>
     *   <li>Propagates road names from named segments to unnamed segments along unambiguous
     *       {@link RoadChains} chains and straight collinear same-class/same-layer continuations
     *       across grid intersections, without ever overwriting an explicit existing name.</li>
     * </ol>
     */
    public static RoadNetwork sanitizeNetworkForExport(RoadNetwork source) {
        if (source == null) {
            return new RoadNetwork();
        }

        // 1. Identify zero-length segments and union-find coincident endpoints they bridge.
        Map<Integer, RoadNode> sourceNodes = new HashMap<>();
        for (RoadNode node : source.nodes()) {
            sourceNodes.put(node.id(), node);
        }
        Map<Integer, Integer> parent = new HashMap<>();
        for (RoadNode node : sourceNodes.values()) {
            parent.put(node.id(), node.id());
        }

        List<RoadSegment> sortedSegments = new ArrayList<>(source.segments());
        sortedSegments.sort(Comparator.comparingInt(RoadSegment::id));

        for (RoadSegment seg : sortedSegments) {
            if (!isDegenerateSegment(seg)) {
                continue;
            }
            int fromId = seg.fromNode();
            int toId = seg.toNode();
            if (fromId != RoadSegment.NO_NODE && toId != RoadSegment.NO_NODE && fromId != toId) {
                RoadNode a = sourceNodes.get(fromId);
                RoadNode b = sourceNodes.get(toId);
                if (a != null && b != null && a.x() == b.x() && a.z() == b.z()) {
                    unionNodes(parent, sourceNodes, fromId, toId);
                }
            }
        }

        // 2. Copy non-degenerate segments with remapped endpoints and track node degrees.
        RoadNetwork clean = new RoadNetwork();
        Map<Integer, Integer> nodeDegree = new HashMap<>();
        for (RoadSegment seg : sortedSegments) {
            if (isDegenerateSegment(seg)) {
                continue;
            }
            RoadSegment copy = seg.copy();
            int fromId = copy.fromNode();
            if (fromId != RoadSegment.NO_NODE && parent.containsKey(fromId)) {
                fromId = findRoot(parent, fromId);
                copy.setFromNode(fromId);
            }
            int toId = copy.toNode();
            if (toId != RoadSegment.NO_NODE && parent.containsKey(toId)) {
                toId = findRoot(parent, toId);
                copy.setToNode(toId);
            }
            clean.putSegment(copy);
            if (fromId != RoadSegment.NO_NODE) {
                nodeDegree.merge(fromId, 1, Integer::sum);
            }
            if (toId != RoadSegment.NO_NODE) {
                nodeDegree.merge(toId, 1, Integer::sum);
            }
        }

        // 3. Copy surviving nodes: keep all POIs and only non-POI nodes attached to at least one segment.
        List<RoadNode> sortedNodes = new ArrayList<>(sourceNodes.values());
        sortedNodes.sort(Comparator.comparingInt(RoadNode::id));
        for (RoadNode node : sortedNodes) {
            if (node.type() == RoadNode.Type.POI) {
                clean.putNode(node.copy());
                continue;
            }
            if (findRoot(parent, node.id()) != node.id()) {
                continue;
            }
            int deg = nodeDegree.getOrDefault(node.id(), 0);
            if (deg <= 0) {
                continue;
            }
            RoadNode copy = node.copy();
            copy.setType(deg >= 3 ? RoadNode.Type.JUNCTION : RoadNode.Type.ENDPOINT);
            clean.putNode(copy);
        }

        for (AdminDivision div : source.divisions()) {
            if (div != null) {
                clean.putDivision(div.copy());
            }
        }

        // 4. Propagate road names along degree-2 chains and unambiguous straight grid continuations.
        propagateRoadNames(clean);
        return clean;
    }

    private static boolean isDegenerateSegment(RoadSegment seg) {
        return seg == null || seg.vertexCount() < 2 || seg.length() < MIN_SEGMENT_LENGTH;
    }

    private static int findRoot(Map<Integer, Integer> parent, int id) {
        int cur = id;
        while (parent.containsKey(cur) && parent.get(cur) != cur) {
            cur = parent.get(cur);
        }
        int walk = id;
        while (parent.containsKey(walk) && parent.get(walk) != cur) {
            int next = parent.get(walk);
            parent.put(walk, cur);
            walk = next;
        }
        return cur;
    }

    private static void unionNodes(Map<Integer, Integer> parent, Map<Integer, RoadNode> nodes, int a, int b) {
        int ra = findRoot(parent, a);
        int rb = findRoot(parent, b);
        if (ra == rb) {
            return;
        }
        RoadNode na = nodes.get(ra);
        RoadNode nb = nodes.get(rb);
        int keep = chooseCanonicalNode(na, nb);
        int drop = keep == ra ? rb : ra;
        parent.put(drop, keep);
    }

    private static int chooseCanonicalNode(RoadNode a, RoadNode b) {
        boolean aPoi = a.type() == RoadNode.Type.POI;
        boolean bPoi = b.type() == RoadNode.Type.POI;
        if (aPoi != bPoi) {
            return aPoi ? a.id() : b.id();
        }
        boolean aNamed = a.name() != null && !a.name().isBlank();
        boolean bNamed = b.name() != null && !b.name().isBlank();
        if (aNamed != bNamed) {
            return aNamed ? a.id() : b.id();
        }
        return Math.min(a.id(), b.id());
    }

    /**
     * Fills missing segment names along (a) same-class degree-2 {@link RoadChains} chains and
     * (b) unambiguous straight collinear same-class/same-layer continuations across intersections.
     * Existing explicit segment names are never overwritten, and conflicting candidates at opposite
     * ends are left unnamed rather than guessed.
     */
    private static void propagateRoadNames(RoadNetwork network) {
        List<RoadSegment> orderedSegments = new ArrayList<>(network.segments());
        orderedSegments.sort(Comparator.comparingInt(RoadSegment::id));
        if (orderedSegments.isEmpty()) {
            return;
        }

        Map<Integer, List<RoadSegment>> incident = new HashMap<>();
        for (RoadSegment seg : orderedSegments) {
            if (seg.fromNode() != RoadSegment.NO_NODE) {
                incident.computeIfAbsent(seg.fromNode(), k -> new ArrayList<>()).add(seg);
            }
            if (seg.toNode() != RoadSegment.NO_NODE && seg.toNode() != seg.fromNode()) {
                incident.computeIfAbsent(seg.toNode(), k -> new ArrayList<>()).add(seg);
            }
        }

        for (int pass = 0; pass < MAX_NAME_PROPAGATION_PASSES; pass++) {
            boolean changed = false;

            // Pass A: exact RoadChains chain propagation (mirrors in-game RoadChains.group).
            Set<Integer> visitedChains = new HashSet<>();
            for (RoadSegment seg : orderedSegments) {
                if (!visitedChains.add(seg.id())) {
                    continue;
                }
                List<Integer> chain = RoadChains.chainContaining(network, seg.id());
                if (chain.size() < 2) {
                    continue;
                }
                visitedChains.addAll(chain);

                String singleName = null;
                String singleKey = null;
                boolean conflict = false;
                boolean hasUnnamed = false;
                for (int id : chain) {
                    RoadSegment part = network.segment(id);
                    if (part == null) {
                        continue;
                    }
                    String partName = part.name();
                    if (partName == null || partName.isBlank()) {
                        hasUnnamed = true;
                        continue;
                    }
                    String norm = normalizeNameKey(partName);
                    if (singleKey == null) {
                        singleKey = norm;
                        singleName = partName.trim();
                    } else if (!singleKey.equals(norm)) {
                        conflict = true;
                        break;
                    }
                }
                if (!conflict && singleName != null && hasUnnamed) {
                    for (int id : chain) {
                        RoadSegment part = network.segment(id);
                        if (part != null && (part.name() == null || part.name().isBlank())) {
                            part.setName(singleName);
                            changed = true;
                        }
                    }
                }
            }

            // Pass B: synchronous wave of unambiguous straight collinear continuations across intersections.
            Map<Integer, String> waveAssignments = new LinkedHashMap<>();
            for (RoadSegment seg : orderedSegments) {
                if (seg.name() != null && !seg.name().isBlank()) {
                    continue;
                }
                String fromCand = uniqueCollinearNamedNeighbour(seg, seg.fromNode(), incident);
                String toCand = uniqueCollinearNamedNeighbour(seg, seg.toNode(), incident);
                if (fromCand != null && toCand != null) {
                    if (normalizeNameKey(fromCand).equals(normalizeNameKey(toCand))) {
                        waveAssignments.put(seg.id(), fromCand);
                    }
                } else if (fromCand != null) {
                    waveAssignments.put(seg.id(), fromCand);
                } else if (toCand != null) {
                    waveAssignments.put(seg.id(), toCand);
                }
            }
            for (Map.Entry<Integer, String> entry : waveAssignments.entrySet()) {
                RoadSegment seg = network.segment(entry.getKey());
                if (seg != null && (seg.name() == null || seg.name().isBlank())) {
                    seg.setName(entry.getValue());
                    changed = true;
                }
            }

            if (!changed) {
                break;
            }
        }
    }

    private static String uniqueCollinearNamedNeighbour(
            RoadSegment target,
            int nodeId,
            Map<Integer, List<RoadSegment>> incident) {
        if (nodeId == RoadSegment.NO_NODE) {
            return null;
        }
        List<RoadSegment> neighbours = incident.get(nodeId);
        if (neighbours == null || neighbours.size() < 2) {
            return null;
        }
        double[] targetOut = unitDirectionLeaving(target, nodeId);
        if (targetOut == null) {
            return null;
        }

        RoadSegment bestMatch = null;
        for (RoadSegment cand : neighbours) {
            if (cand.id() == target.id()) {
                continue;
            }
            if (cand.roadClass() != target.roadClass() || cand.layer() != target.layer()) {
                continue;
            }
            // Respect explicit manual road splits when roadId is set on target.
            if (target.roadId() != RoadSegment.NO_ROAD && cand.roadId() != target.roadId()) {
                continue;
            }
            double[] candOut = unitDirectionLeaving(cand, nodeId);
            if (candOut == null) {
                continue;
            }
            // Straight-through at nodeId means cand enters opposite to target's outgoing direction.
            double straightCos = -(candOut[0] * targetOut[0] + candOut[1] * targetOut[1]);
            if (straightCos >= COLLINEAR_COS_THRESHOLD) {
                if (bestMatch != null) {
                    // Ambiguous: multiple collinear candidates at this intersection.
                    return null;
                }
                bestMatch = cand;
            }
        }

        if (bestMatch == null || bestMatch.name() == null || bestMatch.name().isBlank()) {
            return null;
        }

        // Verify symmetry: target must also be the unique collinear continuation of bestMatch at nodeId.
        double[] matchOut = unitDirectionLeaving(bestMatch, nodeId);
        if (matchOut == null) {
            return null;
        }
        for (RoadSegment other : neighbours) {
            if (other.id() == bestMatch.id() || other.id() == target.id()) {
                continue;
            }
            if (other.roadClass() != bestMatch.roadClass() || other.layer() != bestMatch.layer()) {
                continue;
            }
            double[] otherOut = unitDirectionLeaving(other, nodeId);
            if (otherOut == null) {
                continue;
            }
            double cos = -(matchOut[0] * otherOut[0] + matchOut[1] * otherOut[1]);
            if (cos >= COLLINEAR_COS_THRESHOLD) {
                return null;
            }
        }

        return bestMatch.name().trim();
    }

    private static double[] unitDirectionLeaving(RoadSegment seg, int nodeId) {
        int n = seg.vertexCount();
        if (n < 2) {
            return null;
        }
        if (seg.fromNode() == nodeId) {
            int x0 = seg.x(0);
            int z0 = seg.z(0);
            for (int i = 1; i < n; i++) {
                double dx = seg.x(i) - x0;
                double dz = seg.z(i) - z0;
                double len = Math.hypot(dx, dz);
                if (len >= MIN_SEGMENT_LENGTH) {
                    return new double[]{dx / len, dz / len};
                }
            }
        } else if (seg.toNode() == nodeId) {
            int x0 = seg.x(n - 1);
            int z0 = seg.z(n - 1);
            for (int i = n - 2; i >= 0; i--) {
                double dx = seg.x(i) - x0;
                double dz = seg.z(i) - z0;
                double len = Math.hypot(dx, dz);
                if (len >= MIN_SEGMENT_LENGTH) {
                    return new double[]{dx / len, dz / len};
                }
            }
        }
        return null;
    }

    private static String normalizeNameKey(String name) {
        return name.trim().toLowerCase(Locale.ROOT).replace(".", "").replaceAll("\\s+", " ");
    }

    /**
     * Returns a deep-copied subset of source containing only segments, endpoint nodes,
     * POIs, and divisions intersecting bounds. Returns source unchanged when bounds is null.
     */
    public static RoadNetwork filterNetworkByBounds(RoadNetwork source, ExportBounds bounds) {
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
     * Filters read-only layers (such as Create railway segments) by bounds and removes degenerate
     * zero-length segments.
     */
    public static List<RoadMapSnapshot.ReadOnlyLayer> filterReadOnlyLayersByBounds(
            List<RoadMapSnapshot.ReadOnlyLayer> layers,
            ExportBounds bounds) {
        if (layers == null || layers.isEmpty()) {
            return List.of();
        }
        List<RoadMapSnapshot.ReadOnlyLayer> out = new ArrayList<>(layers.size());
        for (RoadMapSnapshot.ReadOnlyLayer layer : layers) {
            if (layer == null || layer.segments() == null || layer.segments().isEmpty()) {
                continue;
            }
            List<RoadSegment> kept = new ArrayList<>();
            for (RoadSegment seg : layer.segments()) {
                if (isDegenerateSegment(seg)) {
                    continue;
                }
                if (bounds != null && !segmentIntersectsBounds(seg, bounds)) {
                    continue;
                }
                kept.add(seg.copy());
            }
            if (!kept.isEmpty()) {
                out.add(new RoadMapSnapshot.ReadOnlyLayer(layer.source(), kept));
            }
        }
        return out;
    }

    private static boolean segmentIntersectsBounds(RoadSegment seg, ExportBounds bounds) {
        int n = seg.vertexCount();
        for (int i = 0; i < n; i++) {
            if (bounds.contains(seg.x(i), seg.z(i))) {
                return true;
            }
        }
        RoadCurve curve = seg.curve();
        if (curve != null) {
            for (int i = 0; i < curve.size(); i++) {
                if (bounds.contains((int) Math.round(curve.x(i)), (int) Math.round(curve.z(i)))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Collects "rx,rz" 512x512 region keys touched by any node, segment, or division in network,
     * expanded by paddingRegions in both X and Z.
     */
    public static Set<String> regionsNearNetwork(RoadNetwork network, int paddingRegions) {
        return regionsNearNetwork(network, List.of(), paddingRegions);
    }

    /**
     * Collects "rx,rz" 512x512 region keys touched by any node, segment, division in network, or
     * extra read-only segment (such as Create rails), expanded by paddingRegions in both X and Z.
     */
    public static Set<String> regionsNearNetwork(
            RoadNetwork network,
            Collection<RoadSegment> extraSegments,
            int paddingRegions) {
        int pad = Math.max(0, paddingRegions);
        Set<String> allowed = new HashSet<>();
        if (network != null) {
            for (RoadNode node : network.nodes()) {
                addRegionWithPadding(allowed, node.x(), node.z(), pad);
            }
            for (RoadSegment seg : network.segments()) {
                int n = seg.vertexCount();
                for (int i = 0; i < n; i++) {
                    addRegionWithPadding(allowed, seg.x(i), seg.z(i), pad);
                }
            }
            for (AdminDivision div : network.divisions()) {
                if (div.hasChunks()) {
                    for (long key : div.chunks()) {
                        int wx = AdminDivision.chunkX(key) * 16;
                        int wz = AdminDivision.chunkZ(key) * 16;
                        addRegionWithPadding(allowed, wx, wz, pad);
                    }
                } else if (div.hasArea()) {
                    int loRx = Math.floorDiv(div.minX(), TfgtFormat.REGION_BLOCKS) - pad;
                    int hiRx = Math.floorDiv(div.maxX(), TfgtFormat.REGION_BLOCKS) + pad;
                    int loRz = Math.floorDiv(div.minZ(), TfgtFormat.REGION_BLOCKS) - pad;
                    int hiRz = Math.floorDiv(div.maxZ(), TfgtFormat.REGION_BLOCKS) + pad;
                    for (int rx = loRx; rx <= hiRx; rx++) {
                        for (int rz = loRz; rz <= hiRz; rz++) {
                            allowed.add(regionKey(rx, rz));
                        }
                    }
                }
            }
        }
        if (extraSegments != null) {
            for (RoadSegment seg : extraSegments) {
                if (seg == null) {
                    continue;
                }
                int n = seg.vertexCount();
                for (int i = 0; i < n; i++) {
                    addRegionWithPadding(allowed, seg.x(i), seg.z(i), pad);
                }
            }
        }
        return allowed;
    }

    public static String regionKey(int rx, int rz) {
        return rx + "," + rz;
    }

    private static void addRegionWithPadding(Set<String> target, int wx, int wz, int pad) {
        int baseRx = Math.floorDiv(wx, TfgtFormat.REGION_BLOCKS);
        int baseRz = Math.floorDiv(wz, TfgtFormat.REGION_BLOCKS);
        for (int drx = -pad; drx <= pad; drx++) {
            for (int drz = -pad; drz <= pad; drz++) {
                target.add(regionKey(baseRx + drx, baseRz + drz));
            }
        }
    }

    /** Extracts POI landmarks from a RoadNetwork with resolved hierarchical addresses. */
    public static List<RoadMapSnapshot.Place> extractPoiPlaces(RoadNetwork network) {
        if (network == null) {
            return List.of();
        }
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
        places.sort(Comparator.comparing(RoadMapSnapshot.Place::name)
                .thenComparing(RoadMapSnapshot.Place::id));
        return places;
    }

    /**
     * Merges external transit stations (e.g. Create train stations) into {@code basePlaces},
     * clipping by {@code bounds} and skipping any station within 8 blocks horizontally of an
     * already-present {@code STATION} POI to prevent duplicate map pins.
     */
    public static List<RoadMapSnapshot.Place> mergeExternalStations(
            RoadNetwork network,
            List<RoadMapSnapshot.Place> basePlaces,
            List<ExternalStation> externalStations,
            ExportBounds bounds) {
        List<RoadMapSnapshot.Place> merged = new ArrayList<>(basePlaces == null ? List.of() : basePlaces);
        if (externalStations == null || externalStations.isEmpty()) {
            return merged;
        }
        for (ExternalStation st : externalStations) {
            if (st == null) {
                continue;
            }
            if (bounds != null && !bounds.contains(st.x(), st.z())) {
                continue;
            }
            boolean duplicate = false;
            for (RoadMapSnapshot.Place existing : merged) {
                if (PlaceKind.STATION.name().equalsIgnoreCase(existing.kind())) {
                    double dx = existing.x() - st.x();
                    double dz = existing.z() - st.z();
                    if (dx * dx + dz * dz <= STATION_DEDUPE_DISTANCE_SQ) {
                        duplicate = true;
                        break;
                    }
                }
            }
            if (duplicate) {
                continue;
            }
            String stationName = st.name() != null && !st.name().isBlank()
                    ? st.name().trim()
                    : "Station (" + st.x() + ", " + st.z() + ")";
            String sourceId = st.source() != null && !st.source().isBlank()
                    ? st.source().trim()
                    : "create_station";
            ResolvedPlaceAddress resolved = ResolvedPlaceAddress.resolve(
                    network, st.x(), st.z(), 32.0, null, null);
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
            merged.add(new RoadMapSnapshot.Place(
                    "create:" + PlaceKeys.createStationId(st.x(), st.z()),
                    stationName,
                    st.x(),
                    st.y(),
                    st.z(),
                    PlaceKind.STATION.name(),
                    sourceId,
                    List.of(),
                    false,
                    "",
                    false,
                    snapshotAddr));
        }
        merged.sort(Comparator.comparing(RoadMapSnapshot.Place::name)
                .thenComparing(RoadMapSnapshot.Place::id));
        return merged;
    }

    /**
     * Builds the Roadmap JSON payload (RoadMapSnapshot schema v3) plus a timestamp-independent
     * SHA-256 contentHash for stable HTTP ETags.
     */
    public static RegionProvider.JsonSnapshot buildRoadmap(
            String worldName,
            String dimensionId,
            RoadNetwork source,
            boolean includeDivisions,
            ExportBounds bounds,
            long generatedAtMs) {
        return buildRoadmap(worldName, dimensionId, source, includeDivisions, bounds,
                generatedAtMs, List.of(), List.of());
    }

    /**
     * Builds the Roadmap JSON payload (RoadMapSnapshot schema v3) including optional read-only
     * layers (such as Create railways) and external stations (such as Create train stations),
     * sanitized and clipped consistently by {@code bounds}.
     */
    public static RegionProvider.JsonSnapshot buildRoadmap(
            String worldName,
            String dimensionId,
            RoadNetwork source,
            boolean includeDivisions,
            ExportBounds bounds,
            long generatedAtMs,
            List<RoadMapSnapshot.ReadOnlyLayer> readOnlyLayers,
            List<ExternalStation> externalStations) {

        RoadNetwork sanitized = sanitizeNetworkForExport(source == null ? new RoadNetwork() : source);
        RoadNetwork filtered = filterNetworkByBounds(sanitized, bounds);
        List<RoadMapSnapshot.ReadOnlyLayer> filteredLayers = filterReadOnlyLayersByBounds(readOnlyLayers, bounds);
        List<RoadMapSnapshot.Place> poiPlaces = mergeExternalStations(
                filtered, extractPoiPlaces(filtered), externalStations, bounds);

        RoadNetwork exportNet = filtered;
        if (!includeDivisions && filtered.divisionCount() > 0) {
            RoadNetwork stripped = new RoadNetwork();
            for (RoadNode node : filtered.nodes()) {
                stripped.putNode(node.copy());
            }
            for (RoadSegment seg : filtered.segments()) {
                stripped.putSegment(seg.copy());
            }
            exportNet = stripped;
        }

        RoadMapSnapshot snapshot = RoadMapSnapshot.of(
                worldName == null ? "" : worldName,
                dimensionId,
                exportNet,
                Map.of(),
                filteredLayers,
                RoadMapSnapshot.DARK_THEME,
                poiPlaces);

        String canonicalJson = snapshot.toJson(0L);
        String contentHash = sha256Hex(canonicalJson.getBytes(StandardCharsets.UTF_8));
        byte[] body = snapshot.toJson(generatedAtMs).getBytes(StandardCharsets.UTF_8);
        return new RegionProvider.JsonSnapshot(body, contentHash);
    }

    /**
     * Builds the dedicated Administration Map JSON payload containing hierarchical divisions
     * (Region > Province > City > District), ancestor/child links, chunk & polygon geometry,
     * bounding boxes, level counts, and linked POI landmarks with resolved addresses.
     */
    public static RegionProvider.JsonSnapshot buildAdminMap(
            String worldName,
            String dimensionId,
            RoadNetwork source,
            ExportBounds bounds,
            long generatedAtMs) {

        RoadNetwork sanitized = sanitizeNetworkForExport(source == null ? new RoadNetwork() : source);
        RoadNetwork filtered = filterNetworkByBounds(sanitized, bounds);

        List<AdminDivision> divisions = new ArrayList<>();
        Map<Integer, AdminDivision> byId = new HashMap<>();
        for (AdminDivision div : filtered.divisions()) {
            if (div != null) {
                divisions.add(div);
                byId.put(div.id(), div);
            }
        }
        divisions.sort(Comparator.comparingInt((AdminDivision d) -> d.level().rank())
                .thenComparingInt(AdminDivision::id));

        Map<Integer, List<Integer>> childrenByParent = new HashMap<>();
        for (AdminDivision div : divisions) {
            if (div.hasParent() && byId.containsKey(div.parentId())) {
                childrenByParent.computeIfAbsent(div.parentId(), k -> new ArrayList<>()).add(div.id());
            }
        }
        for (List<Integer> list : childrenByParent.values()) {
            Collections.sort(list);
        }

        int minX = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;

        int[] levelCounts = new int[AdminDivision.Level.values().length];
        long totalChunks = 0;

        List<Map<String, Object>> divisionEntries = new ArrayList<>(divisions.size());
        for (AdminDivision div : divisions) {
            levelCounts[div.level().rank()]++;
            totalChunks += div.chunkCount();

            List<Integer> ancestors = buildAncestorChain(byId, div);
            List<Integer> childIds = childrenByParent.getOrDefault(div.id(), List.of());
            StringBuilder fullPath = new StringBuilder();
            for (int ancId : ancestors) {
                AdminDivision anc = byId.get(ancId);
                if (anc != null && !anc.name().isEmpty()) {
                    if (fullPath.length() > 0) {
                        fullPath.append(" > ");
                    }
                    fullPath.append(anc.name());
                }
            }
            if (!div.name().isEmpty()) {
                if (fullPath.length() > 0) {
                    fullPath.append(" > ");
                }
                fullPath.append(div.name());
            }

            if (div.hasArea()) {
                minX = Math.min(minX, div.minX());
                maxX = Math.max(maxX, div.maxX());
                minZ = Math.min(minZ, div.minZ());
                maxZ = Math.max(maxZ, div.maxZ());
            }

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", div.id());
            entry.put("level", div.level().name());
            entry.put("levelId", div.level().id());
            entry.put("levelRank", div.level().rank());
            entry.put("name", div.name());
            entry.put("parentId", div.parentId());
            entry.put("ancestors", ancestors);
            entry.put("childIds", childIds);
            entry.put("fullPath", fullPath.toString());
            entry.put("color", hexColor(AdminDivisionEditor.colorRgbFor(div.id())));
            String geometryType = div.hasChunks()
                    ? "chunks"
                    : (div.vertexCount() >= 3 ? "polygon" : "empty");
            entry.put("geometryType", geometryType);

            Map<String, Object> divBounds = new LinkedHashMap<>();
            divBounds.put("minX", div.minX());
            divBounds.put("minZ", div.minZ());
            divBounds.put("maxX", div.maxX());
            divBounds.put("maxZ", div.maxZ());
            entry.put("bounds", divBounds);

            Map<String, Object> center = new LinkedHashMap<>();
            center.put("x", div.hasArea() ? (div.minX() + div.maxX()) / 2 : 0);
            center.put("z", div.hasArea() ? (div.minZ() + div.maxZ()) / 2 : 0);
            entry.put("center", center);

            entry.put("area", div.area());
            entry.put("chunkCount", div.chunkCount());

            List<int[]> chunks = new ArrayList<>(div.chunkCount());
            for (long key : div.chunks()) {
                chunks.add(new int[]{AdminDivision.chunkX(key), AdminDivision.chunkZ(key)});
            }
            entry.put("chunks", chunks);

            int vCount = div.vertexCount();
            int[] xs = div.xs();
            int[] zs = div.zs();
            List<int[]> points = new ArrayList<>(vCount);
            for (int i = 0; i < vCount; i++) {
                points.add(new int[]{xs[i], zs[i]});
            }
            entry.put("points", points);
            divisionEntries.add(entry);
        }

        List<RoadMapSnapshot.Place> poiPlaces = extractPoiPlaces(filtered);
        List<Map<String, Object>> placeEntries = new ArrayList<>(poiPlaces.size());
        for (RoadMapSnapshot.Place place : poiPlaces) {
            if (bounds != null && !bounds.contains(place.x(), place.z())) {
                continue;
            }
            minX = Math.min(minX, place.x());
            maxX = Math.max(maxX, place.x());
            minZ = Math.min(minZ, place.z());
            maxZ = Math.max(maxZ, place.z());

            List<AdminDivision> matches = matchingDivisionsAt(divisions, place.x(), place.z());
            int primaryDivisionId = matches.isEmpty() ? 0 : matches.get(matches.size() - 1).id();
            List<Integer> divisionIds = matches.isEmpty()
                    ? List.of()
                    : buildCompleteDivisionIdChain(byId, matches);

            Map<String, Object> pe = new LinkedHashMap<>();
            pe.put("id", place.id());
            pe.put("name", place.name());
            pe.put("x", place.x());
            pe.put("y", place.y());
            pe.put("z", place.z());
            pe.put("kind", place.kind());
            pe.put("divisionId", primaryDivisionId);
            pe.put("divisionIds", divisionIds);
            if (place.address() != null) {
                RoadMapSnapshot.Address addr = place.address();
                Map<String, Object> addrMap = new LinkedHashMap<>();
                if (!addr.streetNumber().isEmpty()) addrMap.put("streetNumber", addr.streetNumber());
                if (!addr.street().isEmpty()) addrMap.put("street", addr.street());
                if (!addr.district().isEmpty()) addrMap.put("district", addr.district());
                if (!addr.city().isEmpty()) addrMap.put("city", addr.city());
                if (!addr.province().isEmpty()) addrMap.put("province", addr.province());
                if (!addr.region().isEmpty()) addrMap.put("region", addr.region());
                if (!addr.western().isEmpty()) addrMap.put("western", addr.western());
                if (!addr.eastern().isEmpty()) addrMap.put("eastern", addr.eastern());
                if (!addrMap.isEmpty()) {
                    pe.put("address", addrMap);
                }
            }
            placeEntries.add(pe);
        }

        boolean empty = divisionEntries.isEmpty() && placeEntries.isEmpty();
        Map<String, Object> boundsMap = new LinkedHashMap<>();
        boundsMap.put("minX", empty ? 0 : minX);
        boundsMap.put("minZ", empty ? 0 : minZ);
        boundsMap.put("maxX", empty ? 0 : maxX);
        boundsMap.put("maxZ", empty ? 0 : maxZ);

        List<Map<String, Object>> levelsList = new ArrayList<>(AdminDivision.Level.values().length);
        for (AdminDivision.Level lvl : AdminDivision.Level.values()) {
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("id", lvl.name());
            lm.put("levelId", lvl.id());
            lm.put("rank", lvl.rank());
            lm.put("count", levelCounts[lvl.rank()]);
            levelsList.add(lm);
        }

        Map<String, Object> byLevel = new LinkedHashMap<>();
        for (AdminDivision.Level lvl : AdminDivision.Level.values()) {
            byLevel.put(lvl.id(), levelCounts[lvl.rank()]);
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("totalDivisions", divisionEntries.size());
        stats.put("byLevel", byLevel);
        stats.put("totalChunks", totalChunks);
        stats.put("places", placeEntries.size());

        String canonicalJson = GSON.toJson(buildAdminMapRoot(
                0L, worldName, dimensionId, empty, boundsMap, levelsList, divisionEntries, placeEntries, stats));
        String contentHash = sha256Hex(canonicalJson.getBytes(StandardCharsets.UTF_8));
        byte[] body = GSON.toJson(buildAdminMapRoot(
                        generatedAtMs, worldName, dimensionId, empty, boundsMap, levelsList, divisionEntries, placeEntries, stats))
                .getBytes(StandardCharsets.UTF_8);
        return new RegionProvider.JsonSnapshot(body, contentHash);
    }

    private static Map<String, Object> buildAdminMapRoot(
            long generatedAtMs,
            String worldName,
            String dimensionId,
            boolean empty,
            Map<String, Object> boundsMap,
            List<Map<String, Object>> levelsList,
            List<Map<String, Object>> divisionEntries,
            List<Map<String, Object>> placeEntries,
            Map<String, Object> stats) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", ADMIN_MAP_FORMAT_VERSION);
        root.put("generatedAt", generatedAtMs);
        root.put("world", worldName == null ? "" : worldName);
        root.put("dimension", dimensionId == null || dimensionId.isBlank() ? "unknown" : dimensionId);
        root.put("empty", empty);
        root.put("bounds", boundsMap);
        root.put("levels", levelsList);
        root.put("divisions", divisionEntries);
        root.put("places", placeEntries);
        root.put("stats", stats);
        return root;
    }

    private static List<Integer> buildAncestorChain(Map<Integer, AdminDivision> byId, AdminDivision div) {
        List<Integer> bottomUp = new ArrayList<>();
        Set<Integer> visited = new HashSet<>();
        visited.add(div.id());
        int parentId = div.parentId();
        for (int hop = 0; hop < 8 && parentId > 0; hop++) {
            if (!visited.add(parentId)) {
                break;
            }
            AdminDivision parent = byId.get(parentId);
            if (parent == null) {
                break;
            }
            bottomUp.add(parent.id());
            parentId = parent.parentId();
        }
        Collections.reverse(bottomUp);
        return bottomUp;
    }

    private static List<AdminDivision> matchingDivisionsAt(List<AdminDivision> sortedDivisions, int x, int z) {
        List<AdminDivision> matches = new ArrayList<>();
        for (AdminDivision div : sortedDivisions) {
            if (div.contains(x, z)) {
                matches.add(div);
            }
        }
        matches.sort(Comparator.comparingInt((AdminDivision d) -> d.level().rank())
                .thenComparingDouble(AdminDivision::area)
                .thenComparingInt(AdminDivision::id));
        return matches;
    }

    private static List<Integer> buildCompleteDivisionIdChain(
            Map<Integer, AdminDivision> byId,
            List<AdminDivision> matches) {
        LinkedHashSet<Integer> ordered = new LinkedHashSet<>();
        for (AdminDivision m : matches) {
            for (int ancId : buildAncestorChain(byId, m)) {
                ordered.add(ancId);
            }
            ordered.add(m.id());
        }
        List<Integer> result = new ArrayList<>(ordered);
        result.sort(Comparator.comparingInt((Integer id) -> {
            AdminDivision d = byId.get(id);
            return d != null ? d.level().rank() : 99;
        }).thenComparingInt(Integer::intValue));
        return result;
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String hexColor(int rgb) {
        return String.format("#%06X", rgb & 0xFFFFFF);
    }
}
