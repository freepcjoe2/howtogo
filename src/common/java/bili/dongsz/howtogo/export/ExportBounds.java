package bili.dongsz.howtogo.export;

/**
 * Axis-aligned world block bounding box for partial map exports across terrain,
 * roadmap, and administration map endpoints.
 */
public record ExportBounds(int minX, int maxX, int minZ, int maxZ) {

    public static ExportBounds of(int x1, int x2, int z1, int z2) {
        return new ExportBounds(Math.min(x1, x2), Math.max(x1, x2), Math.min(z1, z2), Math.max(z1, z2));
    }

    public boolean contains(int x, int z) {
        return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }

    public boolean intersectsRegion(int rx, int rz) {
        int rMinX = rx * 512;
        int rMinZ = rz * 512;
        int rMaxX = rMinX + 511;
        int rMaxZ = rMinZ + 511;
        return rMaxX >= minX && rMinX <= maxX && rMaxZ >= minZ && rMinZ <= maxZ;
    }

    public String signature() {
        return minX + "," + maxX + "," + minZ + "," + maxZ;
    }
}
