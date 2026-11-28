package bili.dongsz.howtogo.place;

import bili.dongsz.howtogo.road.RoadNetwork;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/**
 * Pure Java chunk and box editing operations for {@link AdminDivision} boundaries.
 * Shared between Xaero's World Map overlay, the standalone fallback map, and offline tests.
 */
public final class AdminDivisionEditor {

    public static final int POLYGON_TO_CHUNK_LIMIT = 16384;
    public static final int MAX_BOX_CHUNKS = 16384;

    private static final int[] PALETTE = {
            0x3B82F6, // blue
            0x10B981, // emerald
            0xF59E0B, // amber
            0xEF4444, // red
            0x8B5CF6, // violet
            0x06B6D4, // cyan
            0xEC4899, // pink
            0x84CC16, // lime
            0xF97316, // orange
            0x14B8A6, // teal
            0x6366F1, // indigo
            0xEAB308  // yellow
    };

    private AdminDivisionEditor() {
    }

    public static int colorRgbFor(int divisionId) {
        return PALETTE[Math.floorMod(divisionId, PALETTE.length)];
    }

    /** Returns every chunk key in the square brush centred at (cx, cz) with half-size {@code radius}. */
    public static List<Long> brushChunks(int cx, int cz, int radius) {
        int r = Math.max(0, radius);
        int side = r * 2 + 1;
        List<Long> out = new ArrayList<>(side * side);
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                out.add(AdminDivision.chunkKey(cx + dx, cz + dz));
            }
        }
        return out;
    }

    /** Exact number of chunks covered by the axis-aligned chunk box between two corners. */
    public static long boxChunkCount(int cx1, int cz1, int cx2, int cz2) {
        long w = Math.abs((long) cx2 - (long) cx1) + 1L;
        long h = Math.abs((long) cz2 - (long) cz1) + 1L;
        return w * h;
    }

    /** Returns every chunk key inside the inclusive box between (cx1, cz1) and (cx2, cz2), capped at {@code maxChunks}. */
    public static List<Long> boxChunks(int cx1, int cz1, int cx2, int cz2, int maxChunks) {
        if (maxChunks <= 0) {
            return List.of();
        }
        int loX = Math.min(cx1, cx2);
        int hiX = Math.max(cx1, cx2);
        int loZ = Math.min(cz1, cz2);
        int hiZ = Math.max(cz1, cz2);
        List<Long> out = new ArrayList<>();
        for (int cx = loX; cx <= hiX; cx++) {
            for (int cz = loZ; cz <= hiZ; cz++) {
                out.add(AdminDivision.chunkKey(cx, cz));
                if (out.size() >= maxChunks) {
                    return out;
                }
            }
        }
        return out;
    }

    /** Returns the direct parent division of {@code division} if present in {@code net}, or {@code null}. */
    public static AdminDivision directParent(RoadNetwork net, AdminDivision division) {
        if (net == null || division == null || !division.hasParent()) {
            return null;
        }
        return net.division(division.parentId());
    }

    /**
     * Walks {@code parentId} links from {@code division} upward (up to 8 hops, guarded against
     * cycles) and returns existing ancestors ordered from direct parent to highest ancestor.
     */
    public static List<AdminDivision> ancestors(RoadNetwork net, AdminDivision division) {
        if (net == null || division == null || !division.hasParent()) {
            return List.of();
        }
        List<AdminDivision> chain = new ArrayList<>();
        Set<Integer> visited = new HashSet<>();
        visited.add(division.id());
        int currentParentId = division.parentId();
        for (int hop = 0; hop < 8 && currentParentId > 0; hop++) {
            if (!visited.add(currentParentId)) {
                break;
            }
            AdminDivision parent = net.division(currentParentId);
            if (parent == null) {
                break;
            }
            chain.add(parent);
            currentParentId = parent.parentId();
        }
        return chain;
    }

    /** Returns true when chunk (cx, cz) lies inside every ancestor of {@code division} (or has none). */
    public static boolean isChunkAllowedFor(RoadNetwork net, AdminDivision division, int cx, int cz) {
        for (AdminDivision ancestor : ancestors(net, division)) {
            if (!ancestor.containsChunk(cx, cz)) {
                return false;
            }
        }
        return true;
    }

    /** Returns true if at least one chunk in the box is allowed for {@code division} (or box exceeds cap). */
    public static boolean hasAllowedChunk(RoadNetwork net, AdminDivision division,
                                          int minCx, int maxCx, int minCz, int maxCz) {
        if (division == null || !division.hasParent()) {
            return true;
        }
        List<AdminDivision> chain = ancestors(net, division);
        if (chain.isEmpty()) {
            return true;
        }
        if (boxChunkCount(minCx, minCz, maxCx, maxCz) > MAX_BOX_CHUNKS) {
            return true;
        }
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                boolean allowed = true;
                for (AdminDivision ancestor : chain) {
                    if (!ancestor.containsChunk(cx, cz)) {
                        allowed = false;
                        break;
                    }
                }
                if (allowed) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Filters {@code footprint} to only chunks contained by every ancestor of {@code division}. */
    public static List<Long> filterFootprintToParents(RoadNetwork net, AdminDivision division,
                                                      Collection<Long> footprint) {
        if (footprint == null || footprint.isEmpty()) {
            return List.of();
        }
        List<AdminDivision> chain = ancestors(net, division);
        List<Long> filtered = new ArrayList<>(footprint.size());
        for (Long key : footprint) {
            if (key == null) {
                continue;
            }
            if (!chain.isEmpty()) {
                int cx = AdminDivision.chunkX(key);
                int cz = AdminDivision.chunkZ(key);
                boolean allowed = true;
                for (AdminDivision ancestor : chain) {
                    if (!ancestor.containsChunk(cx, cz)) {
                        allowed = false;
                        break;
                    }
                }
                if (!allowed) {
                    continue;
                }
            }
            filtered.add(key);
        }
        return filtered;
    }

    /** Returns the first ancestor (closest first) that does not contain chunk (cx, cz), or {@code null}. */
    public static AdminDivision blockingAncestorAt(RoadNetwork net, AdminDivision division, int cx, int cz) {
        for (AdminDivision ancestor : ancestors(net, division)) {
            if (!ancestor.containsChunk(cx, cz)) {
                return ancestor;
            }
        }
        return null;
    }

    /**
     * Returns the first ancestor with no assigned area yet, or else the direct parent, or
     * {@code null} if {@code division} has no resolved parent in {@code net}.
     */
    public static AdminDivision blockingParentFor(RoadNetwork net, AdminDivision division) {
        List<AdminDivision> chain = ancestors(net, division);
        if (chain.isEmpty()) {
            return null;
        }
        for (AdminDivision ancestor : chain) {
            if (!ancestor.hasArea()) {
                return ancestor;
            }
        }
        return chain.get(0);
    }

    /**
     * Filters and ranks candidate upper-level divisions for a child of {@code childLevel}
     * (excluding {@code selfId}) against multi-token queries across name, transliterated pinyin,
     * level labels, and ancestor names.
     */
    public static List<AdminDivision> filterParentCandidates(
            RoadNetwork net,
            int selfId,
            AdminDivision.Level childLevel,
            String query,
            Function<AdminDivision.Level, String> levelLabelFn,
            Function<String, String> transliterateFn) {
        if (net == null || childLevel == null) {
            return List.of();
        }
        String trimmed = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String trimmedNoSpace = trimmed.replace(" ", "");
        String[] tokens = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");

        record ScoredCandidate(AdminDivision division, int score) {
        }
        List<ScoredCandidate> matched = new ArrayList<>();
        for (AdminDivision div : net.divisions()) {
            if (div == null || div.id() == selfId || !div.level().isHigherThan(childLevel)) {
                continue;
            }
            if (tokens.length == 0) {
                matched.add(new ScoredCandidate(div, 0));
                continue;
            }
            StringBuilder ownSb = new StringBuilder();
            appendSearchText(ownSb, div.name(), transliterateFn);
            String ownText = ownSb.toString();

            StringBuilder fullSb = new StringBuilder(ownText);
            fullSb.append(' ').append(div.level().id().toLowerCase(Locale.ROOT));
            if (levelLabelFn != null) {
                String lbl = levelLabelFn.apply(div.level());
                if (lbl != null) {
                    fullSb.append(' ').append(lbl.toLowerCase(Locale.ROOT));
                }
            }
            for (AdminDivision anc : ancestors(net, div)) {
                appendSearchText(fullSb, anc.name(), transliterateFn);
            }
            String fullText = fullSb.toString();
            if (!containsAllTokens(fullText, tokens)) {
                continue;
            }

            int score;
            String rawLower = div.name().toLowerCase(Locale.ROOT);
            String latin = transliterateFn != null ? transliterateFn.apply(div.name()) : null;
            String latinLower = latin != null ? latin.toLowerCase(Locale.ROOT) : "";
            String latinNoSpace = latinLower.replace(" ", "");
            if (rawLower.startsWith(trimmed)
                    || (!latinLower.isEmpty() && (latinLower.startsWith(trimmed)
                            || latinNoSpace.startsWith(trimmedNoSpace)))) {
                score = 0;
            } else if (containsAllTokens(ownText, tokens)) {
                score = 1;
            } else {
                score = 2;
            }
            matched.add(new ScoredCandidate(div, score));
        }

        matched.sort(Comparator.comparingInt(ScoredCandidate::score)
                .thenComparing((a, b) -> Integer.compare(
                        b.division().level().rank(), a.division().level().rank()))
                .thenComparing((a, b) -> a.division().name().compareToIgnoreCase(b.division().name()))
                .thenComparingInt(a -> a.division().id()));

        List<AdminDivision> out = new ArrayList<>(matched.size());
        for (ScoredCandidate sc : matched) {
            out.add(sc.division());
        }
        return out;
    }

    private static void appendSearchText(StringBuilder sb, String text,
                                         Function<String, String> transliterateFn) {
        if (text == null || text.isEmpty()) {
            return;
        }
        sb.append(' ').append(text.toLowerCase(Locale.ROOT));
        if (transliterateFn != null) {
            String latin = transliterateFn.apply(text);
            if (latin != null && !latin.isEmpty()) {
                String lower = latin.toLowerCase(Locale.ROOT);
                sb.append(' ').append(lower);
                String compact = lower.replace(" ", "");
                if (!compact.equals(lower)) {
                    sb.append(' ').append(compact);
                }
            }
        }
    }

    private static boolean containsAllTokens(String haystack, String[] tokens) {
        for (String token : tokens) {
            if (!token.isEmpty() && !haystack.contains(token)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Paints or erases a collection of chunk keys on {@code level}.
     * When painting, clips chunks to {@code targetId}'s parent/ancestor boundaries, adds them
     * to {@code targetId} (converting polygon-only targets first), and carves them out of
     * overlapping sibling divisions at the same level so borders stay clean.
     */
    public static boolean applyChunks(RoadNetwork net, AdminDivision.Level level, int targetId,
                                      Collection<Long> footprint, boolean erase) {
        if (net == null || level == null || footprint == null || footprint.isEmpty()) {
            return false;
        }
        boolean anyChanged = false;
        if (!erase) {
            AdminDivision target = net.division(targetId);
            if (target == null || target.level() != level) {
                return false;
            }
            List<Long> allowed = filterFootprintToParents(net, target, footprint);
            if (allowed.isEmpty()) {
                return false;
            }
            Set<Long> updatedTargetChunks = target.hasChunks()
                    ? new LinkedHashSet<>(target.chunks())
                    : new LinkedHashSet<>(filterFootprintToParents(
                            net, target, target.coveredChunks(POLYGON_TO_CHUNK_LIMIT)));
            boolean targetChanged = !target.hasChunks();
            for (Long key : allowed) {
                if (updatedTargetChunks.add(key)) {
                    targetChanged = true;
                }
            }
            if (targetChanged) {
                net.putDivision(target.withChunks(updatedTargetChunks));
                anyChanged = true;
            }
            for (AdminDivision sibling : new ArrayList<>(net.divisions())) {
                if (sibling == null || sibling.id() == targetId || sibling.level() != level) {
                    continue;
                }
                if (removeFootprint(net, sibling, allowed)) {
                    anyChanged = true;
                }
            }
            return anyChanged;
        }

        for (AdminDivision div : new ArrayList<>(net.divisions())) {
            if (div == null || div.level() != level) {
                continue;
            }
            if (removeFootprint(net, div, footprint)) {
                anyChanged = true;
            }
        }
        return anyChanged;
    }

    private static boolean removeFootprint(RoadNetwork net, AdminDivision div, Collection<Long> footprint) {
        boolean hits = false;
        for (Long key : footprint) {
            if (key != null && div.containsChunk(AdminDivision.chunkX(key), AdminDivision.chunkZ(key))) {
                hits = true;
                break;
            }
        }
        if (!hits) {
            return false;
        }
        Set<Long> remaining = div.hasChunks()
                ? new LinkedHashSet<>(div.chunks())
                : div.coveredChunks(POLYGON_TO_CHUNK_LIMIT);
        boolean modified = !div.hasChunks();
        for (Long key : footprint) {
            if (key != null && remaining.remove(key)) {
                modified = true;
            }
        }
        if (modified) {
            net.putDivision(div.withChunks(remaining));
        }
        return modified;
    }
}
