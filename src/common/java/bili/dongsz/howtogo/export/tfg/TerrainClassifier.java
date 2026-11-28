package bili.dongsz.howtogo.export.tfg;

import bili.dongsz.howtogo.export.tfg.BlockMetadataResolver.BlockCategory;
import bili.dongsz.howtogo.export.tfg.BlockMetadataResolver.ResolvedBlock;

/**
 * Classifies Minecraft 1.20.1 & TerraFirmaCraft / TerraFirmaGreg surface blocks
 * strictly from live block metadata (tags, MapColor, fluids) + water depth, disregarding biomes.
 */
public final class TerrainClassifier {
    private TerrainClassifier() {}

    /**
     * Backward-compatible signature delegating to HeuristicBlockMetadataResolver.
     */
    public static byte classify(String biomeId, String surfaceBlockId, int y, int waterDepth) {
        ResolvedBlock resolved = HeuristicBlockMetadataResolver.INSTANCE.resolve(surfaceBlockId, null);
        return classify(biomeId, resolved, y, waterDepth);
    }

    public static byte classify(String biomeId, ResolvedBlock resolved, int y, int waterDepth) {
        BlockCategory cat = resolved != null ? resolved.category() : BlockCategory.NONE;
        String blockId = resolved != null ? resolved.blockId() : "";
        int mapColorId = resolved != null ? resolved.mapColorId() : 0;

        // 1. Lava / magma
        if (cat == BlockCategory.LAVA || (resolved != null && resolved.isLava())) {
            return TerrainCover.LAVA_MAGMA;
        }

        // 2. Real fluid water bodies (depth-based, disregarding river/ocean biomes)
        if ((resolved != null && resolved.isWater()) || waterDepth > 0 || cat == BlockCategory.WATER) {
            if (waterDepth >= 10 || (resolved != null && resolved.isSaltWater() && waterDepth >= 6)) {
                return TerrainCover.DEEP_WATER;
            }
            return TerrainCover.WATER;
        }

        // 3. Snow & Ice (strictly block-driven)
        if (cat == BlockCategory.SNOW) {
            return TerrainCover.SNOW_PEAK;
        }
        if (cat == BlockCategory.ICE) {
            return TerrainCover.ICE_FROZEN;
        }

        // 4. Tree canopies & logs
        if (cat == BlockCategory.LEAVES_CONIFER) {
            return TerrainCover.TAIGA;
        }
        if (cat == BlockCategory.LEAVES_TROPICAL) {
            return blockId.contains("mangrove") ? TerrainCover.SWAMP : TerrainCover.JUNGLE;
        }
        if (cat == BlockCategory.LEAVES_DECIDUOUS || cat == BlockCategory.LOGS) {
            if (blockId.contains("willow")) {
                return TerrainCover.SWAMP;
            }
            return TerrainCover.FOREST;
        }

        // 5. Crops, farmland, orchards
        if (cat == BlockCategory.CROPS_FARMLAND) {
            return TerrainCover.FARMLAND_CROPS;
        }

        // 6. Player-built structures & roads / GregTech industrial blocks
        if (cat == BlockCategory.URBAN_BUILT) {
            return TerrainCover.URBAN_BUILT;
        }

        // 7. Swamp / Wetland surface blocks
        if (cat == BlockCategory.SWAMP_PLANT || cat == BlockCategory.MUD_PEAT) {
            return TerrainCover.SWAMP;
        }

        // 8. Terracotta / Red sand
        if (cat == BlockCategory.TERRACOTTA) {
            return TerrainCover.BADLANDS;
        }

        // 9. Sand & Sandstone (actual sandy blocks only; never override grass/dirt/gravel/rock)
        if (cat == BlockCategory.SAND) {
            return y <= 67 ? TerrainCover.BEACH_SAND : TerrainCover.DESERT;
        }

        // 10. Exposed bedrock / mountain rock / gravel
        if (cat == BlockCategory.ROCK_STONE) {
            return TerrainCover.MOUNTAIN_ROCK;
        }

        // 11. Dry savanna / steppe grass
        if (cat == BlockCategory.DRY_GRASS) {
            return TerrainCover.SAVANNA;
        }

        // 12. Grasslands
        if (cat == BlockCategory.GRASS) {
            return TerrainCover.PLAINS;
        }

        // 13. Exposed soil / dirt / clay
        if (cat == BlockCategory.DIRT_SOIL) {
            return TerrainCover.DIRT_SOIL;
        }

        // 14. Final MapColor fallback for unknown mod blocks
        if (mapColorId == 8) return TerrainCover.SNOW_PEAK;
        if (mapColorId == 5) return TerrainCover.ICE_FROZEN;
        if (mapColorId == 2) return TerrainCover.DESERT;
        if (mapColorId == 10 || mapColorId == 34) return TerrainCover.DIRT_SOIL;
        if (mapColorId == 7 || mapColorId == 19 || mapColorId == 27) return TerrainCover.FOREST;
        if (mapColorId == 11 || mapColorId == 59) return TerrainCover.MOUNTAIN_ROCK;

        return TerrainCover.PLAINS;
    }
}
