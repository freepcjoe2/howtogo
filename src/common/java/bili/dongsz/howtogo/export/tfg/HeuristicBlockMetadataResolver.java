package bili.dongsz.howtogo.export.tfg;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java block classifier and MapColor resolver supporting vanilla 1.20.1, TFC, AFC,
 * GregTech CEu Modern, Firmalife, Beneath, Create, Ad Astra, and arbitrary modded blocks.
 * Shared statically by ForgeBlockMetadataResolver (which supplies live tags and MapColor.id).
 */
public final class HeuristicBlockMetadataResolver implements BlockMetadataResolver {
    public static final HeuristicBlockMetadataResolver INSTANCE = new HeuristicBlockMetadataResolver();

    private final ConcurrentHashMap<String, ResolvedBlock> cache = new ConcurrentHashMap<>();

    private HeuristicBlockMetadataResolver() {}

    @Override
    public ResolvedBlock resolve(String blockId, Map<String, String> properties) {
        if (blockId == null || blockId.isEmpty()) {
            return ResolvedBlock.AIR;
        }
        String normId = blockId.toLowerCase(Locale.ROOT);
        boolean waterlogged = properties != null && "true".equalsIgnoreCase(String.valueOf(properties.get("waterlogged")));
        String key = waterlogged ? normId + "|wl" : normId;
        return cache.computeIfAbsent(key, ignored ->
            resolveWithTags(normId, Collections.emptySet(), -1, properties, false, false, "", false, false)
        );
    }

    /**
     * Unified resolution helper shared by ForgeBlockMetadataResolver (with live tags & MapColor)
     * and offline heuristic Anvil reading.
     */
    public static ResolvedBlock resolveWithTags(
        String rawBlockId,
        Set<String> tagIds,
        int knownMapColorId,
        Map<String, String> properties,
        boolean fluidIsWaterTag,
        boolean fluidIsLavaTag,
        String rawFluidId,
        boolean isAirState,
        boolean blocksMotion
    ) {
        if (rawBlockId == null || rawBlockId.isEmpty()) {
            return ResolvedBlock.AIR;
        }
        String id = rawBlockId.toLowerCase(Locale.ROOT);
        String fluidId = rawFluidId == null ? "" : rawFluidId.toLowerCase(Locale.ROOT);

        if (isAirState || id.equals("minecraft:air") || id.equals("minecraft:cave_air") || id.equals("minecraft:void_air")) {
            return ResolvedBlock.AIR;
        }

        boolean waterlogged = properties != null && "true".equalsIgnoreCase(String.valueOf(properties.get("waterlogged")));
        boolean isSubmergedWaterPlant = id.contains("seagrass")
            || id.contains("kelp")
            || id.contains("seaweed")
            || id.contains("eelgrass")
            || id.contains("laminaria")
            || id.contains("sea_pickle")
            || id.contains("coral")
            || id.contains("water_plant")
            || hasTag(tagIds, "tfc:sea_bush_plantable_in")
            || hasTag(tagIds, "minecraft:underwater_bonemeals");

        boolean isLava = fluidIsLavaTag
            || id.equals("minecraft:lava")
            || id.contains("magma")
            || fluidId.contains("lava")
            || fluidId.contains("magma");

        boolean isSaltWater = id.contains("salt_water")
            || fluidId.contains("salt_water")
            || hasTag(tagIds, "tfc:salt_water");

        boolean isWater = !isLava && (
            fluidIsWaterTag
                || waterlogged
                || isSubmergedWaterPlant
                || id.equals("minecraft:water")
                || id.equals("minecraft:bubble_column")
                || id.contains("spring_water")
                || id.contains("salt_water")
                || id.contains("river_water")
                || id.contains("fresh_water")
                || id.contains(":fluid/water")
                || fluidId.contains("water")
                || hasTag(tagIds, "minecraft:water")
                || hasTag(tagIds, "tfc:any_water")
                || hasTag(tagIds, "tfc:fresh_water")
        );

        if (isWater) {
            int mc = (knownMapColorId > 0) ? knownMapColorId : 12; // WATER
            return new ResolvedBlock(id, mc, false, true, isSaltWater, false, false, BlockCategory.WATER);
        }

        if (isLava) {
            int mc = (knownMapColorId > 0) ? knownMapColorId : 4; // FIRE
            return new ResolvedBlock(id, mc, false, false, false, true, false, BlockCategory.LAVA);
        }

        BlockCategory category = classifyCategory(id, tagIds, knownMapColorId, blocksMotion);
        int resolvedMapColor = (knownMapColorId >= 0) ? knownMapColorId : inferMapColorId(id, category);

        boolean scatter = isExploreScatterBlock(id, tagIds, category, resolvedMapColor, blocksMotion);
        return new ResolvedBlock(id, resolvedMapColor, false, false, false, false, scatter, category);
    }

    private static BlockCategory classifyCategory(
        String id,
        Set<String> tags,
        int mapColorId,
        boolean blocksMotion
    ) {
        // 1. Snow & Ice (always preserve on Explore & FTB)
        if (
            hasTag(tags, "minecraft:snow")
                || hasTagSuffix(tags, "/snow")
                || id.contains("snow")
                || mapColorId == 8
        ) {
            return BlockCategory.SNOW;
        }
        if (
            hasTag(tags, "minecraft:ice")
                || hasTag(tags, "forge:ice")
                || hasTagSuffix(tags, "/ice")
                || isIceBlockId(id)
                || mapColorId == 5
        ) {
            return BlockCategory.ICE;
        }

        // 2. Swamp surface features (lily pads, cattails, mangroves, duckweed)
        if (
            id.contains("lily_pad")
                || id.contains("duckweed")
                || id.contains("cattail")
                || id.contains("water_lily")
                || id.contains("mangrove")
                || id.contains("papyrus")
        ) {
            return BlockCategory.SWAMP_PLANT;
        }

        // 3. Crops, Farmland & Orchard Berry Bushes
        if (
            hasTag(tags, "minecraft:crops")
                || hasTag(tags, "forge:crops")
                || hasTag(tags, "tfc:crops")
                || hasTag(tags, "tfc:wild_crops")
                || hasTag(tags, "tfc:farmland")
                || hasTag(tags, "tfc:berry_bushes")
                || hasTagSuffix(tags, "/crops")
                || id.contains("farmland")
                || id.contains("crop")
                || id.contains("berry_bush")
                || id.contains("planter")
        ) {
            return BlockCategory.CROPS_FARMLAND;
        }

        // 4. Tree Leaves & Canopies (by species -> conifer / tropical / deciduous)
        if (
            hasTag(tags, "minecraft:leaves")
                || hasTag(tags, "tfc:leaves")
                || hasTag(tags, "tfc:fruit_tree_leaves")
                || hasTagSuffix(tags, "/leaves")
                || id.contains("leaves")
                || id.contains("foliage")
                || id.contains("azalea")
                || id.contains("wart_block")
        ) {
            if (isConiferSpecies(id)) return BlockCategory.LEAVES_CONIFER;
            if (isTropicalSpecies(id)) return BlockCategory.LEAVES_TROPICAL;
            return BlockCategory.LEAVES_DECIDUOUS;
        }

        // 5. Tree Logs / Stems / Branches
        if (
            hasTag(tags, "minecraft:logs")
                || hasTag(tags, "tfc:logs")
                || hasTagSuffix(tags, "/logs")
                || id.contains("/log")
                || id.endsWith("_log")
                || id.endsWith("_wood")
                || id.contains("branch")
                || id.contains("crimson_stem")
                || id.contains("warped_stem")
        ) {
            // Fallen twigs on ground are decorative scatter
            if (id.contains("twig")) {
                return BlockCategory.SCATTER;
            }
            return BlockCategory.LOGS;
        }

        // 6. Decorative Ground Scatter (must come BEFORE grass/rock/plant matching!)
        if (isScatterByNameOrTag(id, tags, mapColorId, blocksMotion)) {
            return BlockCategory.SCATTER;
        }

        // 7. Urban / Player-Built / Industrial structures
        if (isBuiltOrIndustrial(id, tags)) {
            return BlockCategory.URBAN_BUILT;
        }

        // 8. Terracotta & Red Sand
        if (
            hasTag(tags, "minecraft:terracotta")
                || hasTagSuffix(tags, "/terracotta")
                || id.contains("terracotta")
                || id.contains("red_sand")
                || id.contains("sand/red")
                || id.contains("hematite")
        ) {
            return BlockCategory.TERRACOTTA;
        }

        // 9. TFC non-yellow sand colors -> soil/rock/grass; genuine sand -> SAND
        if (id.contains("sand/brown")) {
            return BlockCategory.DIRT_SOIL;
        }
        if (id.contains("sand/black")) {
            return BlockCategory.ROCK_STONE;
        }
        if (id.contains("sand/green")) {
            return BlockCategory.GRASS;
        }
        if (
            hasTag(tags, "minecraft:sand")
                || hasTag(tags, "forge:sand")
                || hasTag(tags, "tfc:sand")
                || hasTag(tags, "tfc:sandstone")
                || hasTagSuffix(tags, "/sand")
                || id.contains("sand")
                || mapColorId == 2
        ) {
            return BlockCategory.SAND;
        }

        // 10. Dry / Savanna / Steppe Grass
        if (
            hasTag(tags, "tfc:dry_grass")
                || id.contains("dry_grass")
                || id.contains("savanna_grass")
                || id.contains("arid_grass")
        ) {
            return BlockCategory.DRY_GRASS;
        }

        // 11. Grass blocks (Vanilla, TFC grass & clay_grass, Firmalife, Modded Turf)
        if (
            hasTag(tags, "tfc:grass")
                || hasTag(tags, "tfc:clay_grass")
                || hasTagSuffix(tags, "/grass")
                || id.contains("grass_block")
                || id.contains(":grass/")
                || id.contains(":clay_grass/")
                || id.contains("moss_block")
                || id.contains("mycelium")
                || id.contains("nylium")
                || id.contains("turf")
                || mapColorId == 1
        ) {
            return BlockCategory.GRASS;
        }

        // 12. Mud & Peat wetlands
        if (
            hasTag(tags, "tfc:mud")
                || hasTag(tags, "tfc:peat")
                || id.contains("mud")
                || id.contains("peat")
                || id.contains("bog")
        ) {
            return BlockCategory.MUD_PEAT;
        }

        // 13. Exposed Dirt, Soil, Clay, Podzol, Coarse Dirt, Rooted Dirt
        if (
            hasTag(tags, "minecraft:dirt")
                || hasTag(tags, "tfc:dirt")
                || hasTag(tags, "tfc:clay")
                || hasTag(tags, "forge:dirt")
                || hasTagSuffix(tags, "/dirt")
                || hasTagSuffix(tags, "/soil")
                || id.contains("dirt")
                || id.contains("loam")
                || id.contains("silt")
                || id.contains("soil")
                || id.contains("podzol")
                || id.contains("clay")
                || mapColorId == 10
                || mapColorId == 34
        ) {
            return BlockCategory.DIRT_SOIL;
        }

        // 14. Rock, Stone, Gravel, Ores, Basalt, Slate, Deepslate, Andesite
        if (
            hasTag(tags, "minecraft:base_stone_overworld")
                || hasTag(tags, "minecraft:base_stone_nether")
                || hasTag(tags, "forge:stone")
                || hasTag(tags, "forge:cobblestone")
                || hasTag(tags, "forge:gravel")
                || hasTag(tags, "forge:ores")
                || hasTag(tags, "tfc:rock")
                || hasTag(tags, "tfc:gravel")
                || hasTag(tags, "tfc:ores")
                || hasTag(tags, "tfc:can_collapse")
                || hasTag(tags, "tfc:can_start_collapse")
                || hasTagSuffix(tags, "/stone")
                || hasTagSuffix(tags, "/rock")
                || hasTagSuffix(tags, "/gravel")
                || hasTagSuffix(tags, "/ores")
                || id.contains("stone")
                || id.contains(":rock/")
                || id.contains("gravel")
                || id.contains("ore")
                || id.contains("granite")
                || id.contains("diorite")
                || id.contains("andesite")
                || id.contains("basalt")
                || id.contains("deepslate")
                || id.contains("schist")
                || id.contains("gneiss")
                || id.contains("slate")
                || id.contains("marble")
                || id.contains("quartzite")
                || id.contains("limestone")
                || id.contains("dolomite")
                || id.contains("chert")
                || id.contains("chalk")
                || id.contains("shale")
                || id.contains("rhyolite")
                || id.contains("gabbro")
                || id.contains("dacite")
                || id.contains("phyllite")
                || id.contains("conglomerate")
                || id.contains("obsidian")
                || mapColorId == 11
                || mapColorId == 59
        ) {
            return BlockCategory.ROCK_STONE;
        }

        // 15. Generic Plant fallback
        if (mapColorId == 7 || mapColorId == 19 || mapColorId == 27) {
            return BlockCategory.GRASS;
        }
        if (mapColorId == 14) {
            return BlockCategory.ROCK_STONE;
        }
        if (mapColorId == 13 || mapColorId == 6) {
            return BlockCategory.URBAN_BUILT;
        }

        return blocksMotion ? BlockCategory.ROCK_STONE : BlockCategory.SCATTER;
    }

    private static boolean isScatterByNameOrTag(
        String id,
        Set<String> tags,
        int mapColorId,
        boolean blocksMotion
    ) {
        if (mapColorId == 0 && !blocksMotion) return true;
        if (
            hasTag(tags, "tfc:single_block_replaceable")
                || hasTag(tags, "tfc:loose_rocks")
                || hasTag(tags, "tfc:twigs")
                || hasTag(tags, "tfc:fallen_leaves")
                || hasTag(tags, "tfc:plants")
                || hasTag(tags, "minecraft:flowers")
                || hasTag(tags, "minecraft:small_flowers")
                || hasTag(tags, "minecraft:tall_flowers")
                || hasTag(tags, "minecraft:saplings")
                || hasTag(tags, "minecraft:replaceable_by_trees")
        ) {
            return true;
        }
        return id.contains("tfc:plant/")
            || id.contains("groundcover")
            || id.contains("/loose")
            || id.contains("loose_rock")
            || id.contains("twig")
            || id.contains("pebble")
            || id.contains("fallen_leaves")
            || id.contains("short_grass")
            || id.contains("tall_grass")
            || id.equals("minecraft:grass")
            || id.contains("fern")
            || id.contains("dead_bush")
            || id.contains("dandelion")
            || id.contains("poppy")
            || id.contains("flower")
            || id.contains("sapling")
            || id.contains("mushroom")
            || id.contains("vine")
            || id.contains("torch")
            || id.contains("bamboo_sapling")
            || id.contains("wild_");
    }

    private static boolean isExploreScatterBlock(
        String id,
        Set<String> tags,
        BlockCategory category,
        int mapColorId,
        boolean blocksMotion
    ) {
        if (category == BlockCategory.SCATTER) return true;
        if (
            category == BlockCategory.WATER
                || category == BlockCategory.LAVA
                || category == BlockCategory.SNOW
                || category == BlockCategory.ICE
                || category == BlockCategory.LEAVES_DECIDUOUS
                || category == BlockCategory.LEAVES_CONIFER
                || category == BlockCategory.LEAVES_TROPICAL
                || category == BlockCategory.LOGS
                || category == BlockCategory.CROPS_FARMLAND
                || category == BlockCategory.SWAMP_PLANT
                || category == BlockCategory.URBAN_BUILT
        ) {
            return false;
        }
        if (mapColorId == 0) return true;
        return !blocksMotion && (hasTag(tags, "minecraft:replaceable") || id.contains("carpet_moss"));
    }

    private static boolean isBuiltOrIndustrial(String id, Set<String> tags) {
        if (
            hasTag(tags, "minecraft:planks")
                || hasTag(tags, "minecraft:stone_bricks")
                || hasTag(tags, "minecraft:wooden_slabs")
                || hasTag(tags, "minecraft:wooden_stairs")
                || hasTag(tags, "minecraft:wool")
                || hasTag(tags, "minecraft:fences")
                || hasTag(tags, "minecraft:walls")
                || hasTag(tags, "minecraft:doors")
                || hasTag(tags, "minecraft:rails")
                || hasTag(tags, "tfc:rock_bricks")
                || hasTag(tags, "tfc:rock_smooth")
                || hasTag(tags, "tfc:rock_chiseled")
                || hasTag(tags, "tfc:fire_bricks")
                || hasTag(tags, "tfc:wattle")
                || hasTag(tags, "tfc:thatch")
                || hasTag(tags, "forge:glass")
                || hasTag(tags, "forge:storage_blocks")
                || hasTag(tags, "forge:chests")
                || hasTagSuffix(tags, "/bricks")
                || hasTagSuffix(tags, "/planks")
                || hasTagSuffix(tags, "/concrete")
                || hasTagSuffix(tags, "/glass")
        ) {
            return true;
        }
        return id.contains("brick")
            || id.contains("concrete")
            || id.contains("planks")
            || id.contains("asphalt")
            || id.contains("cobble_road")
            || id.contains("/smooth/")
            || id.contains("polished_")
            || id.contains("chiseled")
            || id.contains("wattle")
            || id.contains("thatch")
            || id.contains("shingle")
            || id.contains("roof")
            || id.contains("rail")
            || id.contains("machine")
            || id.contains("casing")
            || id.contains("pipe")
            || id.contains("boiler")
            || id.contains("hatch")
            || id.contains("gtceu:")
            || id.contains("create:")
            || id.contains("glass")
            || id.contains("carpet")
            || id.contains("wool")
            || id.contains("lantern")
            || id.contains("furnace")
            || id.contains("anvil")
            || id.contains("crucible")
            || id.contains("barrel")
            || id.contains("chest")
            || id.contains("bed_")
            || id.endsWith("_bed")
            || id.contains("slab")
            || id.contains("stairs")
            || id.contains("wall")
            || id.contains("fence")
            || id.contains("tile");
    }

    public static boolean isConiferSpecies(String id) {
        return id.contains("pine")
            || id.contains("spruce")
            || id.contains("douglas_fir")
            || id.contains("sequoia")
            || id.contains("cedar")
            || id.contains("redwood")
            || id.contains("cypress")
            || id.contains("hemlock")
            || id.contains("larch")
            || id.contains("tamarack")
            || id.contains("araucaria")
            || id.contains("_fir");
    }

    public static boolean isTropicalSpecies(String id) {
        return id.contains("kapok")
            || id.contains("palm")
            || id.contains("mangrove")
            || id.contains("mahogany")
            || id.contains("teak")
            || id.contains("rosewood")
            || id.contains("eucalyptus")
            || id.contains("rubber")
            || id.contains("jungle")
            || id.contains("banana")
            || id.contains("bamboo")
            || id.contains("acacia")
            || id.contains("baobab")
            || id.contains("tualang")
            || id.contains("ironwood")
            || id.contains("fig");
    }

    private static int inferMapColorId(String id, BlockCategory category) {
        return switch (category) {
            case NONE -> 0;
            case WATER -> 12;
            case LAVA -> 4;
            case SNOW -> 8;
            case ICE -> 5;
            case LEAVES_DECIDUOUS, LEAVES_CONIFER, LEAVES_TROPICAL, SWAMP_PLANT -> 7;
            case LOGS -> 13;
            case CROPS_FARMLAND -> 1;
            case MUD_PEAT -> 26;
            case URBAN_BUILT -> id.contains("iron") || id.contains("steel") || id.contains("gtceu:") ? 6 : 13;
            case SAND -> 2;
            case TERRACOTTA -> 15;
            case GRASS -> 1;
            case DRY_GRASS -> 27;
            case DIRT_SOIL -> 10;
            case ROCK_STONE -> id.contains("basalt") || id.contains("deepslate") || id.contains("slate") || id.contains("black") ? 59
                : (id.contains("chalk") || id.contains("marble") || id.contains("quartzite") || id.contains("diorite") ? 14 : 11);
            case SCATTER -> id.contains("rock") || id.contains("stone") ? 11 : 7;
        };
    }

    private static boolean isIceBlockId(String id) {
        return id.equals("minecraft:ice")
            || id.endsWith("_ice")
            || id.contains(":ice")
            || id.contains("/ice")
            || id.contains("ice_");
    }

    private static boolean hasTag(Set<String> tags, String exact) {
        return tags != null && tags.contains(exact);
    }

    private static boolean hasTagSuffix(Set<String> tags, String suffix) {
        if (tags == null || tags.isEmpty()) return false;
        for (String t : tags) {
            if (t.endsWith(suffix)) return true;
        }
        return false;
    }
}
