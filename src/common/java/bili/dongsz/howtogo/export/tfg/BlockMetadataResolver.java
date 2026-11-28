package bili.dongsz.howtogo.export.tfg;

import java.util.Map;

/**
 * Pure Java abstraction resolving a block state entry (name + properties) to
 * Minecraft MapColor ID (0..61), fluid flags, explore scatter flag, and semantic category.
 * Live Forge implementations populate these via BuiltInRegistries, Tags, and BlockState.getMapColor.
 */
public interface BlockMetadataResolver {
    enum BlockCategory {
        NONE,
        WATER,
        LAVA,
        SNOW,
        ICE,
        LEAVES_DECIDUOUS,
        LEAVES_CONIFER,
        LEAVES_TROPICAL,
        LOGS,
        CROPS_FARMLAND,
        SWAMP_PLANT,
        MUD_PEAT,
        URBAN_BUILT,
        SAND,
        TERRACOTTA,
        GRASS,
        DRY_GRASS,
        DIRT_SOIL,
        ROCK_STONE,
        SCATTER
    }

    record ResolvedBlock(
        String blockId,
        int mapColorId,
        boolean isAir,
        boolean isWater,
        boolean isSaltWater,
        boolean isLava,
        boolean isExploreScatter,
        BlockCategory category
    ) {
        public static final ResolvedBlock AIR = new ResolvedBlock(
            "minecraft:air",
            0,
            true,
            false,
            false,
            false,
            true,
            BlockCategory.NONE
        );
    }

    ResolvedBlock resolve(String blockId, Map<String, String> properties);
}
