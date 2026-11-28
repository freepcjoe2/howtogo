package bili.dongsz.howtogo.export.tfg;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.MapColor;

import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Live Forge 1.20.1 BlockMetadataResolver querying BuiltInRegistries.BLOCK,
 * BlockState.getMapColor(), BlockState.getFluidState(), and BlockState.getTags()
 * across Vanilla, Forge, TerraFirmaCraft, ArborFirmaCraft, GregTech CEu, Firmalife, and Beneath.
 * Dedicated-server safe: zero client-class imports.
 */
public final class ForgeBlockMetadataResolver implements BlockMetadataResolver {
    public static final ForgeBlockMetadataResolver INSTANCE = new ForgeBlockMetadataResolver();

    private final ConcurrentHashMap<BlockState, ResolvedBlock> stateCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, BlockState> stringToStateCache = new ConcurrentHashMap<>();

    private ForgeBlockMetadataResolver() {}

    public void clearCache() {
        stateCache.clear();
        stringToStateCache.clear();
    }

    @Override
    public ResolvedBlock resolve(String blockId, Map<String, String> properties) {
        if (blockId == null || blockId.isEmpty()) {
            return ResolvedBlock.AIR;
        }
        if (properties == null || properties.isEmpty()) {
            BlockState state = stringToStateCache.computeIfAbsent(blockId, id -> lookupState(id, null));
            if (state != null) {
                return resolveState(state);
            }
            return HeuristicBlockMetadataResolver.INSTANCE.resolve(blockId, null);
        }

        StringBuilder keySb = new StringBuilder(blockId);
        for (Map.Entry<String, String> entry : properties.entrySet()) {
            String k = entry.getKey();
            if ("waterlogged".equals(k) || "snowy".equals(k) || "level".equals(k) || "age".equals(k) || "half".equals(k)) {
                keySb.append('|').append(k).append('=').append(entry.getValue());
            }
        }
        BlockState state = stringToStateCache.computeIfAbsent(keySb.toString(), ignored -> lookupState(blockId, properties));
        if (state != null) {
            return resolveState(state);
        }
        return HeuristicBlockMetadataResolver.INSTANCE.resolve(blockId, properties);
    }

    public ResolvedBlock resolveState(BlockState state) {
        if (state == null) {
            return ResolvedBlock.AIR;
        }
        return stateCache.computeIfAbsent(state, ForgeBlockMetadataResolver::inspectState);
    }

    private static BlockState lookupState(String blockId, Map<String, String> properties) {
        ResourceLocation rl = ResourceLocation.tryParse(blockId);
        if (rl == null) return null;
        Optional<Block> opt = BuiltInRegistries.BLOCK.getOptional(rl);
        if (opt.isEmpty()) return null;

        Block block = opt.get();
        BlockState state = block.defaultBlockState();
        if (properties != null && !properties.isEmpty()) {
            StateDefinition<Block, BlockState> def = block.getStateDefinition();
            for (Map.Entry<String, String> entry : properties.entrySet()) {
                Property<?> prop = def.getProperty(entry.getKey());
                if (prop != null && entry.getValue() != null) {
                    state = applyProperty(state, prop, entry.getValue());
                }
            }
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState applyProperty(
        BlockState state,
        Property<T> prop,
        String rawValue
    ) {
        Optional<T> val = prop.getValue(rawValue);
        return val.isPresent() ? state.trySetValue(prop, val.get()) : state;
    }

    private static ResolvedBlock inspectState(BlockState state) {
        String blockId;
        try {
            ResourceLocation rl = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            blockId = rl.toString();

            if (state.isAir()) {
                return ResolvedBlock.AIR;
            }

            int mapColorId = 0;
            try {
                MapColor mc = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                if (mc != null) {
                    mapColorId = mc.id;
                }
            } catch (Throwable ignored) {
                try {
                    MapColor def = state.getBlock().defaultMapColor();
                    mapColorId = def != null ? def.id : 0;
                } catch (Throwable ignored2) {
                    mapColorId = -1;
                }
            }

            boolean fluidWater = false;
            boolean fluidLava = false;
            String fluidId = "";
            try {
                FluidState fluid = state.getFluidState();
                if (fluid != null && !fluid.isEmpty()) {
                    fluidWater = fluid.is(FluidTags.WATER);
                    fluidLava = fluid.is(FluidTags.LAVA);
                    ResourceLocation flRl = BuiltInRegistries.FLUID.getKey(fluid.getType());
                    if (flRl != null) {
                        fluidId = flRl.toString();
                    }
                }
            } catch (Throwable ignored) {
                // Leave fluid metadata empty and fall back to name/tag heuristics
            }

            Set<String> tagIds = new HashSet<>();
            try {
                state.getTags().forEach(tagKey -> tagIds.add(tagKey.location().toString()));
            } catch (Throwable ignored) {
                // Leave tag set empty if tags are not yet bound during early lifecycle
            }

            boolean blocksMotion = mapColorId > 0;
            try {
                blocksMotion = state.canOcclude() || mapColorId > 0;
            } catch (Throwable ignored) {
                blocksMotion = mapColorId > 0;
            }

            return HeuristicBlockMetadataResolver.resolveWithTags(
                blockId,
                tagIds,
                mapColorId,
                null,
                fluidWater,
                fluidLava,
                fluidId,
                false,
                blocksMotion
            );
        } catch (Throwable err) {
            return HeuristicBlockMetadataResolver.INSTANCE.resolve(
                BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(),
                null
            );
        }
    }
}
