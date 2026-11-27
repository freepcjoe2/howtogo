package bili.dongsz.howtogo.export;

import bili.dongsz.howtogo.HowToGo;
import bili.dongsz.howtogo.sync.RoadSyncCodec;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.MapColor;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Read-only Anvil (.mca) top-down terrain renderer.
 * Never opens region files for writing or modifies world locks, making it safe to run in the
 * background alongside a live Forge 1.20.1 server. Outputs 512x512 RGBA PNG tiles (1 px = 1 block).
 */
public final class RegionLandscapeRenderer {

    public static final int TILE_SIZE = 512;
    private static final int REGION_CHUNKS = 32;
    private static final int SECTOR_BYTES = 4096;
    private static final int NETHER_CEILING_Y = 127;

    private static final int BRIGHT_LOW = 180;
    private static final int BRIGHT_NORMAL = 220;
    private static final int BRIGHT_HIGH = 255;

    private RegionLandscapeRenderer() {
    }

    /** Surface visual properties resolved for one block ID. */
    public record BlockSurface(int rgb, boolean none, boolean water) {
        public static final BlockSurface AIR = new BlockSurface(0, true, false);
    }

    /** Rendered landscape tile ready for HTTPS upload. */
    public record RenderedTile(int rx, int rz, int populatedChunks, byte[] pngBytes, String sha256) {
    }

    /** Inclusive world block bounding box (XZ) for partial-map exports. */
    public record BlockBounds(int minX, int maxX, int minZ, int maxZ) {
        public static BlockBounds of(int x1, int x2, int z1, int z2) {
            return new BlockBounds(
                    Math.min(x1, x2), Math.max(x1, x2),
                    Math.min(z1, z2), Math.max(z1, z2));
        }

        public boolean contains(int wx, int wz) {
            return wx >= minX && wx <= maxX && wz >= minZ && wz <= maxZ;
        }

        public boolean intersectsRegion(int rx, int rz) {
            int minRx = Math.floorDiv(minX, TILE_SIZE);
            int maxRx = Math.floorDiv(maxX, TILE_SIZE);
            int minRz = Math.floorDiv(minZ, TILE_SIZE);
            int maxRz = Math.floorDiv(maxZ, TILE_SIZE);
            return rx >= minRx && rx <= maxRx && rz >= minRz && rz <= maxRz;
        }

        public String signature() {
            return minX + "," + maxX + "," + minZ + "," + maxZ;
        }
    }

    /**
     * Builds a cached block-id -> BlockSurface resolver backed by BuiltInRegistries.BLOCK.
     * Safe to reuse across an export run.
     */
    public static Function<String, BlockSurface> registryResolver() {
        Map<String, BlockSurface> cache = new ConcurrentHashMap<>();
        return blockId -> cache.computeIfAbsent(blockId, RegionLandscapeRenderer::resolveFromRegistry);
    }

    private static BlockSurface resolveFromRegistry(String blockId) {
        if (blockId == null || blockId.isBlank()) {
            return BlockSurface.AIR;
        }
        ResourceLocation loc = ResourceLocation.tryParse(blockId);
        if (loc == null) {
            return BlockSurface.AIR;
        }
        Block block = BuiltInRegistries.BLOCK.getOptional(loc).orElse(null);
        if (block == null) {
            return BlockSurface.AIR;
        }
        boolean isTfcWater = blockId.startsWith("tfc:fluid/") && blockId.contains("water");
        boolean isWater = isTfcWater || "minecraft:water".equals(blockId) || blockId.endsWith(":water");
        MapColor mapColor = block.defaultMapColor();
        if (mapColor == null || mapColor == MapColor.NONE || mapColor.id == 0) {
            if (isTfcWater) {
                return new BlockSurface(MapColor.WATER.col & 0xFFFFFF, false, true);
            }
            return BlockSurface.AIR;
        }
        isWater = isWater || mapColor == MapColor.WATER;
        return new BlockSurface(mapColor.col & 0xFFFFFF, false, isWater);
    }

    /**
     * Renders one Anvil region file (r.<rx>.<rz>.mca) into a 512x512 RGBA PNG.
     * Returns null when the region file contains no readable populated chunks.
     */
    public static RenderedTile renderRegion(Path mcaPath, int rx, int rz, boolean hasCeiling,
                                            Function<String, BlockSurface> blockResolver) throws IOException {
        return renderRegion(mcaPath, rx, rz, hasCeiling, blockResolver, null);
    }

    /**
     * Renders one Anvil region file (r.<rx>.<rz>.mca) into a 512x512 RGBA PNG, optionally
     * masking pixels outside bounds to transparent (alpha = 0). Returns null if no visible pixels remain.
     */
    public static RenderedTile renderRegion(Path mcaPath, int rx, int rz, boolean hasCeiling,
                                            Function<String, BlockSurface> blockResolver,
                                            BlockBounds bounds) throws IOException {
        if (mcaPath == null || !Files.isRegularFile(mcaPath)) {
            return null;
        }
        if (bounds != null && !bounds.intersectsRegion(rx, rz)) {
            return null;
        }
        Function<String, BlockSurface> resolver = blockResolver != null ? blockResolver : registryResolver();

        boolean[] populated = new boolean[TILE_SIZE * TILE_SIZE];
        int[] surfaceRgb = new int[TILE_SIZE * TILE_SIZE];
        int[] surfaceY = new int[TILE_SIZE * TILE_SIZE];
        int[] waterDepth = new int[TILE_SIZE * TILE_SIZE];
        int populatedChunks = 0;

        try (FileChannel channel = FileChannel.open(mcaPath, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            if (fileSize < SECTOR_BYTES * 2L) {
                return null;
            }
            ByteBuffer locBuf = ByteBuffer.allocate(SECTOR_BYTES);
            if (!readFully(channel, locBuf, 0L)) {
                return null;
            }
            locBuf.flip();
            int[] locations = new int[REGION_CHUNKS * REGION_CHUNKS];
            for (int i = 0; i < locations.length; i++) {
                locations[i] = locBuf.getInt();
            }

            Path regionDir = mcaPath.getParent();
            for (int cz = 0; cz < REGION_CHUNKS; cz++) {
                for (int cx = 0; cx < REGION_CHUNKS; cx++) {
                    int entry = locations[cx + cz * REGION_CHUNKS];
                    int sectorOffset = entry >>> 8;
                    int sectorCount = entry & 0xFF;
                    if (sectorOffset < 2 || sectorCount == 0) {
                        continue;
                    }
                    long offsetBytes = (long) sectorOffset * SECTOR_BYTES;
                    if (offsetBytes + 5 > fileSize) {
                        continue;
                    }
                    CompoundTag chunkTag = readChunkTag(channel, fileSize, offsetBytes, regionDir, rx, rz, cx, cz);
                    if (chunkTag == null) {
                        continue;
                    }
                    if (sampleChunk(chunkTag, cx, cz, hasCeiling, resolver,
                            populated, surfaceRgb, surfaceY, waterDepth)) {
                        populatedChunks++;
                    }
                }
            }
        }

        if (populatedChunks == 0) {
            return null;
        }

        int worldX0 = rx * TILE_SIZE;
        int worldZ0 = rz * TILE_SIZE;
        int visiblePixels = 0;
        byte[] rgba = new byte[TILE_SIZE * TILE_SIZE * 4];
        for (int pz = 0; pz < TILE_SIZE; pz++) {
            int rowBase = pz * TILE_SIZE;
            int wz = worldZ0 + pz;
            for (int px = 0; px < TILE_SIZE; px++) {
                int idx = rowBase + px;
                if (!populated[idx]) {
                    continue;
                }
                if (bounds != null && !bounds.contains(worldX0 + px, wz)) {
                    continue;
                }
                visiblePixels++;
                int rgb = surfaceRgb[idx];
                int depth = waterDepth[idx];
                int mod;
                if (depth > 0) {
                    mod = depth <= 2 ? BRIGHT_HIGH : (depth <= 6 ? BRIGHT_NORMAL : BRIGHT_LOW);
                } else {
                    int y = surfaceY[idx];
                    int northY = (pz > 0 && populated[idx - TILE_SIZE]) ? surfaceY[idx - TILE_SIZE] : y;
                    if (y > northY) {
                        mod = BRIGHT_HIGH;
                    } else if (y < northY) {
                        mod = BRIGHT_LOW;
                    } else {
                        mod = BRIGHT_NORMAL;
                    }
                }
                int out = idx * 4;
                rgba[out] = (byte) (((rgb >>> 16) & 0xFF) * mod / 255);
                rgba[out + 1] = (byte) (((rgb >>> 8) & 0xFF) * mod / 255);
                rgba[out + 2] = (byte) ((rgb & 0xFF) * mod / 255);
                rgba[out + 3] = (byte) 0xFF;
            }
        }

        if (visiblePixels == 0) {
            return null;
        }

        byte[] png = PngEncoder.encodeRgba(TILE_SIZE, TILE_SIZE, rgba);
        String sha256 = RoadSyncCodec.sha256Hex(png);
        return new RenderedTile(rx, rz, populatedChunks, png, sha256);
    }

    private static CompoundTag readChunkTag(FileChannel channel, long fileSize, long offsetBytes,
                                            Path regionDir, int rx, int rz, int cx, int cz) {
        try {
            ByteBuffer header = ByteBuffer.allocate(5);
            if (!readFully(channel, header, offsetBytes)) {
                return null;
            }
            header.flip();
            int length = header.getInt();
            int compressionType = header.get() & 0xFF;
            if (length <= 0) {
                return null;
            }

            if ((compressionType & 0x80) != 0) {
                int externalType = compressionType & 0x7F;
                if (regionDir == null) {
                    return null;
                }
                int worldCx = (rx << 5) + cx;
                int worldCz = (rz << 5) + cz;
                Path mcc = regionDir.resolve("c." + worldCx + "." + worldCz + ".mcc");
                if (!Files.isRegularFile(mcc)) {
                    return null;
                }
                byte[] compressed = Files.readAllBytes(mcc);
                return decompressChunk(compressed, externalType);
            }

            int payloadLen = length - 1;
            if (payloadLen <= 0 || offsetBytes + 5L + payloadLen > fileSize) {
                return null;
            }
            ByteBuffer payload = ByteBuffer.allocate(payloadLen);
            if (!readFully(channel, payload, offsetBytes + 5L)) {
                return null;
            }
            return decompressChunk(payload.array(), compressionType);
        } catch (IOException | RuntimeException e) {
            HowToGo.LOGGER.debug("[HowToGo] web-export | skipping unreadable chunk ({},{}) in r.{}.{}.mca: {}",
                    cx, cz, rx, rz, e.toString());
            return null;
        }
    }

    private static CompoundTag decompressChunk(byte[] bytes, int compressionType) throws IOException {
        InputStream raw = new ByteArrayInputStream(bytes);
        InputStream stream = switch (compressionType) {
            case 1 -> new GZIPInputStream(raw);
            case 2 -> new InflaterInputStream(raw);
            case 3 -> raw;
            default -> throw new IOException("unsupported chunk compression type " + compressionType);
        };
        try (DataInputStream nbtIn = new DataInputStream(stream)) {
            return NbtIo.read(nbtIn);
        }
    }

    private static boolean sampleChunk(CompoundTag chunkTag, int cx, int cz, boolean hasCeiling,
                                       Function<String, BlockSurface> resolver,
                                       boolean[] populated, int[] surfaceRgb, int[] surfaceY, int[] waterDepth) {
        ListTag sectionsTag = chunkTag.getList("sections", Tag.TAG_COMPOUND);
        if (sectionsTag.isEmpty()) {
            return false;
        }

        List<SectionSlice> slices = new ArrayList<>(sectionsTag.size());
        for (int i = 0; i < sectionsTag.size(); i++) {
            CompoundTag secTag = sectionsTag.getCompound(i);
            if (!secTag.contains("block_states", Tag.TAG_COMPOUND)) {
                continue;
            }
            CompoundTag blockStates = secTag.getCompound("block_states");
            ListTag paletteTag = blockStates.getList("palette", Tag.TAG_COMPOUND);
            if (paletteTag.isEmpty()) {
                continue;
            }
            int secY = secTag.getByte("Y");
            BlockSurface[] palette = new BlockSurface[paletteTag.size()];
            boolean allNone = true;
            for (int p = 0; p < paletteTag.size(); p++) {
                String blockName = paletteTag.getCompound(p).getString("Name");
                BlockSurface surface = resolver.apply(blockName);
                if (surface == null) {
                    surface = BlockSurface.AIR;
                }
                palette[p] = surface;
                if (!surface.none()) {
                    allNone = false;
                }
            }
            long[] data = palette.length > 1 ? blockStates.getLongArray("data") : null;
            int bits = palette.length <= 1 ? 0 : Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.length - 1));
            int perLong = bits == 0 ? 0 : 64 / bits;
            long mask = bits == 0 ? 0L : (1L << bits) - 1L;
            slices.add(new SectionSlice(secY, palette, data, bits, perLong, mask, allNone));
        }

        if (slices.isEmpty()) {
            return false;
        }
        slices.sort(Comparator.comparingInt(SectionSlice::sectionY).reversed());

        int chunkX0 = cx * 16;
        int chunkZ0 = cz * 16;
        boolean anyColumn = false;

        for (int lz = 0; lz < 16; lz++) {
            int pz = chunkZ0 + lz;
            int rowBase = pz * TILE_SIZE;
            for (int lx = 0; lx < 16; lx++) {
                int px = chunkX0 + lx;
                int idx = rowBase + px;
                if (sampleColumn(slices, lx, lz, hasCeiling, idx, populated, surfaceRgb, surfaceY, waterDepth)) {
                    anyColumn = true;
                }
            }
        }
        return anyColumn;
    }

    private static boolean sampleColumn(List<SectionSlice> slices, int lx, int lz, boolean hasCeiling, int idx,
                                        boolean[] populated, int[] surfaceRgb, int[] surfaceY, int[] waterDepth) {
        boolean foundCeilingGap = !hasCeiling;
        int fallbackRgb = 0;
        int fallbackY = 0;
        boolean hasFallback = false;

        int pickedRgb = 0;
        int pickedY = 0;
        boolean pickedWater = false;
        boolean foundSurface = false;
        int depth = 0;

        sectionLoop:
        for (SectionSlice slice : slices) {
            int baseWorldY = slice.sectionY << 4;
            if (hasCeiling && baseWorldY >= NETHER_CEILING_Y) {
                continue;
            }
            if (slice.allNone) {
                if (!foundSurface) {
                    foundCeilingGap = true;
                    continue;
                }
                break sectionLoop;
            }

            for (int ly = 15; ly >= 0; ly--) {
                int worldY = baseWorldY + ly;
                if (hasCeiling && worldY >= NETHER_CEILING_Y) {
                    continue;
                }
                BlockSurface surface = slice.at(lx, ly, lz);

                if (foundSurface) {
                    if (pickedWater && surface.water()) {
                        depth++;
                        if (depth >= 16) {
                            break sectionLoop;
                        }
                        continue;
                    }
                    break sectionLoop;
                }

                if (surface.none()) {
                    foundCeilingGap = true;
                    continue;
                }

                if (!foundCeilingGap) {
                    if (!hasFallback) {
                        hasFallback = true;
                        fallbackRgb = surface.rgb();
                        fallbackY = worldY;
                    }
                    continue;
                }

                foundSurface = true;
                pickedRgb = surface.rgb();
                pickedY = worldY;
                pickedWater = surface.water();
                depth = pickedWater ? 1 : 0;
                if (!pickedWater) {
                    break sectionLoop;
                }
            }
        }

        if (!foundSurface && hasFallback) {
            foundSurface = true;
            pickedRgb = fallbackRgb;
            pickedY = fallbackY;
            depth = 0;
        }
        if (!foundSurface) {
            return false;
        }

        populated[idx] = true;
        surfaceRgb[idx] = pickedRgb;
        surfaceY[idx] = pickedY;
        waterDepth[idx] = depth;
        return true;
    }

    private static boolean readFully(FileChannel channel, ByteBuffer dst, long position) throws IOException {
        long pos = position;
        while (dst.hasRemaining()) {
            int n = channel.read(dst, pos);
            if (n < 0) {
                return false;
            }
            pos += n;
        }
        return true;
    }

    private record SectionSlice(int sectionY, BlockSurface[] palette, long[] data,
                                int bits, int perLong, long mask, boolean allNone) {

        BlockSurface at(int lx, int ly, int lz) {
            if (bits == 0 || data == null || data.length == 0) {
                return palette[0];
            }
            int blockIndex = (ly << 8) | (lz << 4) | lx;
            int longIdx = blockIndex / perLong;
            if (longIdx >= data.length) {
                return palette[0];
            }
            int shift = (blockIndex % perLong) * bits;
            int pIdx = (int) ((data[longIdx] >>> shift) & mask);
            if (pIdx < 0 || pIdx >= palette.length) {
                return BlockSurface.AIR;
            }
            return palette[pIdx];
        }
    }
}
