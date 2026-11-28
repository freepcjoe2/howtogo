package bili.dongsz.howtogo.export.tfg;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Abstraction supplying discovered dimensions, TFGT v3 terrain regions, HowToGo roadmaps,
 * and administrative division maps to the embedded HTTP server.
 */
public interface RegionProvider {
    record RegionSummary(int rx, int rz, String source, String updatedAt) {}

    record DimensionInfo(
        String id,
        String shortId,
        String slug,
        boolean hasTerrain,
        boolean hasRoadmap,
        boolean hasDivisions,
        int regionCount,
        int nodeCount,
        int segmentCount,
        int placeCount,
        int divisionCount
    ) {}

    record JsonSnapshot(byte[] bytes, String contentHash) {}

    List<RegionSummary> listRegions(String dimensionId) throws IOException;

    byte[] readRegionTfgt(String dimensionId, int rx, int rz) throws IOException;

    Map<String, Object> getStatusMetadata();

    default List<DimensionInfo> listDimensions() throws IOException {
        return List.of();
    }

    default JsonSnapshot readRoadmap(String dimensionId, boolean includeDivisions) throws IOException {
        return null;
    }

    default JsonSnapshot readAdminMap(String dimensionId) throws IOException {
        return null;
    }

    default void invalidateCaches() {}
}
