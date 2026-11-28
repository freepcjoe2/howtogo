package bili.dongsz.howtogo.export;

import bili.dongsz.howtogo.export.tfg.RegionProvider;
import bili.dongsz.howtogo.export.tfg.TfgtFormat;
import bili.dongsz.howtogo.place.AddressFormatMode;
import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.AdminDivisionEditor;
import bili.dongsz.howtogo.place.ResolvedPlaceAddress;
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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java builders for bounds-filtered HowToGo Roadmap (RoadMapSnapshot v3 JSON) and
 * Administration Map (hierarchical Region > Province > City > District JSON) export payloads.
 */
public final class MapExportPayloadBuilder {

    public static final int ADMIN_MAP_FORMAT_VERSION = 1;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private MapExportPayloadBuilder() {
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
     * Collects "rx,rz" 512x512 region keys touched by any node, segment, or division in network,
     * expanded by paddingRegions in both X and Z.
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

        RoadNetwork working = source == null ? new RoadNetwork() : source;
        RoadNetwork filtered = filterNetworkByBounds(working, bounds);
        List<RoadMapSnapshot.Place> poiPlaces = extractPoiPlaces(filtered);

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
                List.of(),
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

        RoadNetwork working = source == null ? new RoadNetwork() : source;
        RoadNetwork filtered = filterNetworkByBounds(working, bounds);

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
