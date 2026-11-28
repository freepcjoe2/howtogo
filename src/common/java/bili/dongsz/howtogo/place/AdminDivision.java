package bili.dongsz.howtogo.place;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * An administrative division boundary in a dimension (region, province, city, or district).
 * Pure Java with 2D (x, z) polygon containment so common storage, resolution, and offline checks
 * run without Minecraft classes.
 */
public final class AdminDivision {

    /**
     * Administrative hierarchy from largest (REGION) to smallest (DISTRICT).
     */
    public enum Level {
        REGION("region", 0),
        PROVINCE("province", 1),
        CITY("city", 2),
        DISTRICT("district", 3);

        private final String id;
        private final int rank;

        Level(String id, int rank) {
            this.id = id;
            this.rank = rank;
        }

        public String id() {
            return id;
        }

        public int rank() {
            return rank;
        }

        public boolean isHigherThan(Level other) {
            return other != null && this.rank < other.rank;
        }

        public Level next() {
            Level[] values = values();
            return values[(ordinal() + 1) % values.length];
        }

        public static Level byId(String id) {
            if (id == null || id.isBlank()) {
                return null;
            }
            String trimmed = id.trim();
            for (Level level : values()) {
                if (level.id.equalsIgnoreCase(trimmed) || level.name().equalsIgnoreCase(trimmed)) {
                    return level;
                }
            }
            return null;
        }
    }

    private static final double EPSILON = 1.0E-9;

    private final int id;
    private final Level level;
    private final String name;
    private final int parentId;
    private final int[] xs;
    private final int[] zs;
    private final Set<Long> chunks;
    private final int minX;
    private final int maxX;
    private final int minZ;
    private final int maxZ;
    private final double area;

    public AdminDivision(int id, Level level, String name, int parentId, int[] xs, int[] zs) {
        this(id, level, name, parentId, xs, zs, null);
    }

    public AdminDivision(int id, Level level, String name, int parentId,
                         int[] xs, int[] zs, Collection<Long> chunkKeys) {
        this.id = id;
        this.level = level == null ? Level.DISTRICT : level;
        this.name = name == null ? "" : name.strip();
        this.parentId = parentId > 0 && parentId != id ? parentId : 0;

        if (chunkKeys != null && !chunkKeys.isEmpty()) {
            List<Long> sorted = new ArrayList<>();
            for (Long key : chunkKeys) {
                if (key != null) {
                    sorted.add(key);
                }
            }
            sorted.sort(Long::compare);
            this.chunks = Collections.unmodifiableSet(new LinkedHashSet<>(sorted));
        } else {
            this.chunks = Set.of();
        }

        int count = (xs != null && zs != null) ? Math.min(xs.length, zs.length) : 0;
        int loX = Integer.MAX_VALUE;
        int hiX = Integer.MIN_VALUE;
        int loZ = Integer.MAX_VALUE;
        int hiZ = Integer.MIN_VALUE;
        double totalArea = 0.0;

        if (count < 3) {
            this.xs = new int[0];
            this.zs = new int[0];
        } else {
            this.xs = Arrays.copyOf(xs, count);
            this.zs = Arrays.copyOf(zs, count);
            double shoelace = 0.0;
            for (int i = 0; i < count; i++) {
                int x1 = this.xs[i];
                int z1 = this.zs[i];
                int next = (i + 1) % count;
                int x2 = this.xs[next];
                int z2 = this.zs[next];
                loX = Math.min(loX, x1);
                hiX = Math.max(hiX, x1);
                loZ = Math.min(loZ, z1);
                hiZ = Math.max(hiZ, z1);
                shoelace += (double) x1 * z2 - (double) x2 * z1;
            }
            totalArea += Math.abs(shoelace) * 0.5;
        }

        if (!this.chunks.isEmpty()) {
            for (long key : this.chunks) {
                int cMinX = chunkX(key) * 16;
                int cMinZ = chunkZ(key) * 16;
                loX = Math.min(loX, cMinX);
                hiX = Math.max(hiX, cMinX + 15);
                loZ = Math.min(loZ, cMinZ);
                hiZ = Math.max(hiZ, cMinZ + 15);
            }
            totalArea += this.chunks.size() * 256.0;
        }

        if (loX == Integer.MAX_VALUE) {
            this.minX = 0;
            this.maxX = 0;
            this.minZ = 0;
            this.maxZ = 0;
            this.area = 0.0;
        } else {
            this.minX = loX;
            this.maxX = hiX;
            this.minZ = loZ;
            this.maxZ = hiZ;
            this.area = totalArea;
        }
    }

    /** Packs chunk coordinates (chunkX, chunkZ) into a 64-bit key. */
    public static long chunkKey(int chunkX, int chunkZ) {
        return (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    public static int chunkX(long key) {
        return (int) (key >> 32);
    }

    public static int chunkZ(long key) {
        return (int) key;
    }

    /** Converts a world block coordinate to its containing 16-block chunk coordinate. */
    public static int blockToChunk(double coord) {
        return Math.floorDiv((int) Math.floor(coord), 16);
    }

    /** Creates an axis-aligned rectangular division from two opposite world corners. */
    public static AdminDivision ofRect(int id, Level level, String name, int parentId,
                                       int x1, int z1, int x2, int z2) {
        int loX = Math.min(x1, x2);
        int hiX = Math.max(x1, x2);
        int loZ = Math.min(z1, z2);
        int hiZ = Math.max(z1, z2);
        return new AdminDivision(
                id, level, name, parentId,
                new int[]{loX, hiX, hiX, loX},
                new int[]{loZ, loZ, hiZ, hiZ},
                null);
    }

    /** Creates a chunk-assigned division from packed {@link #chunkKey(int, int)} entries. */
    public static AdminDivision ofChunks(int id, Level level, String name, int parentId,
                                         Collection<Long> chunkKeys) {
        return new AdminDivision(id, level, name, parentId, null, null, chunkKeys);
    }

    public int id() {
        return id;
    }

    public Level level() {
        return level;
    }

    public String name() {
        return name;
    }

    public int parentId() {
        return parentId;
    }

    public boolean hasParent() {
        return parentId > 0;
    }

    public int vertexCount() {
        return xs.length;
    }

    public int[] xs() {
        return xs.clone();
    }

    public int[] zs() {
        return zs.clone();
    }

    public boolean hasArea() {
        return !chunks.isEmpty() || (xs.length >= 3 && zs.length == xs.length);
    }

    public boolean hasChunks() {
        return !chunks.isEmpty();
    }

    public int chunkCount() {
        return chunks.size();
    }

    public Set<Long> chunks() {
        return chunks;
    }

    public boolean hasChunk(int chunkX, int chunkZ) {
        return chunks.contains(chunkKey(chunkX, chunkZ));
    }

    public boolean containsChunk(int chunkX, int chunkZ) {
        if (hasChunk(chunkX, chunkZ)) {
            return true;
        }
        return containsPolygon(chunkX * 16 + 8.0, chunkZ * 16 + 8.0);
    }

    /**
     * Returns the set of chunk keys covered by this division (directly if chunk-backed,
     * or sampled at chunk centres for polygon divisions up to {@code maxChunks}).
     */
    public Set<Long> coveredChunks(int maxChunks) {
        if (!chunks.isEmpty()) {
            return new LinkedHashSet<>(chunks);
        }
        Set<Long> covered = new LinkedHashSet<>();
        if (xs.length < 3 || maxChunks <= 0) {
            return covered;
        }
        int loCx = Math.floorDiv(minX, 16);
        int hiCx = Math.floorDiv(maxX, 16);
        int loCz = Math.floorDiv(minZ, 16);
        int hiCz = Math.floorDiv(maxZ, 16);
        for (int cx = loCx; cx <= hiCx; cx++) {
            for (int cz = loCz; cz <= hiCz; cz++) {
                if (containsPolygon(cx * 16 + 8.0, cz * 16 + 8.0)) {
                    covered.add(chunkKey(cx, cz));
                    if (covered.size() >= maxChunks) {
                        return covered;
                    }
                }
            }
        }
        return covered;
    }

    public int minX() {
        return minX;
    }

    public int maxX() {
        return maxX;
    }

    public int minZ() {
        return minZ;
    }

    public int maxZ() {
        return maxZ;
    }

    public double area() {
        return area;
    }

    /** Whether this division is an axis-aligned 4-corner rectangle matching its bounds. */
    public boolean isAxisAlignedRectangle() {
        if (xs.length != 4) {
            return false;
        }
        for (int i = 0; i < 4; i++) {
            boolean xEdge = xs[i] == minX || xs[i] == maxX;
            boolean zEdge = zs[i] == minZ || zs[i] == maxZ;
            if (!xEdge || !zEdge) {
                return false;
            }
        }
        return true;
    }

    /**
     * Tests whether world point (px, pz) lies inside or on the boundary of this division.
     */
    public boolean contains(double px, double pz) {
        if (!chunks.isEmpty() && chunks.contains(chunkKey(blockToChunk(px), blockToChunk(pz)))) {
            return true;
        }
        return containsPolygon(px, pz);
    }

    private boolean containsPolygon(double px, double pz) {
        if (xs.length < 3 || px < minX || px > maxX || pz < minZ || pz > maxZ) {
            return false;
        }
        boolean inside = false;
        int n = xs.length;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double xi = xs[i];
            double zi = zs[i];
            double xj = xs[j];
            double zj = zs[j];
            if (onSegment(px, pz, xi, zi, xj, zj)) {
                return true;
            }
            boolean intersects = ((zi > pz) != (zj > pz))
                    && (px < (xj - xi) * (pz - zi) / (zj - zi) + xi);
            if (intersects) {
                inside = !inside;
            }
        }
        return inside;
    }

    private static boolean onSegment(double px, double pz, double ax, double az, double bx, double bz) {
        if (px < Math.min(ax, bx) - EPSILON || px > Math.max(ax, bx) + EPSILON
                || pz < Math.min(az, bz) - EPSILON || pz > Math.max(az, bz) + EPSILON) {
            return false;
        }
        double cross = (px - ax) * (bz - az) - (pz - az) * (bx - ax);
        return Math.abs(cross) <= EPSILON * (Math.abs(bx - ax) + Math.abs(bz - az) + 1.0);
    }

    public AdminDivision withParentId(int newParentId) {
        return new AdminDivision(id, level, name, newParentId, xs, zs, chunks);
    }

    public AdminDivision withChunks(Collection<Long> newChunks) {
        return ofChunks(id, level, name, parentId, newChunks);
    }

    public AdminDivision copy() {
        return new AdminDivision(id, level, name, parentId, xs, zs, chunks);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof AdminDivision that)) {
            return false;
        }
        return id == that.id && parentId == that.parentId && level == that.level
                && Objects.equals(name, that.name)
                && Arrays.equals(xs, that.xs)
                && Arrays.equals(zs, that.zs)
                && Objects.equals(chunks, that.chunks);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(id, level, name, parentId, chunks);
        result = 31 * result + Arrays.hashCode(xs);
        result = 31 * result + Arrays.hashCode(zs);
        return result;
    }

    @Override
    public String toString() {
        return "AdminDivision#" + id + "[" + level.id + ", " + name
                + ", parent=" + parentId + ", chunks=" + chunks.size()
                + ", bounds=(" + minX + "," + minZ + ")..(" + maxX + "," + maxZ + ")]";
    }
}
