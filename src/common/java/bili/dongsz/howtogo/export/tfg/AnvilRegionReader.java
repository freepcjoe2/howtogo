package bili.dongsz.howtogo.export.tfg;

import bili.dongsz.howtogo.export.tfg.BlockMetadataResolver.ResolvedBlock;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Reads Minecraft 1.20.1 Anvil .mca region files directly into full 512x512 (1x1 block)
 * TFGT v3 RegionData by walking columns top-down cleanly for both Explore and FTB modes
 * (preventing surface plants/pebbles from turning dry land into water depth speckles).
 */
public final class AnvilRegionReader {
    private AnvilRegionReader() {}

    public static byte[] readFileToTfgt(Path filePath, int rx, int rz) throws IOException {
        byte[] raw = Files.readAllBytes(filePath);
        return TfgtFormat.encode(readBuffer(raw, rx, rz));
    }

    public static TfgtFormat.RegionData readBuffer(byte[] mcaBytes, int rx, int rz) throws IOException {
        return readBuffer(mcaBytes, rx, rz, HeuristicBlockMetadataResolver.INSTANCE, false);
    }

    public static TfgtFormat.RegionData readBuffer(
        byte[] mcaBytes,
        int rx,
        int rz,
        BlockMetadataResolver resolver
    ) throws IOException {
        return readBuffer(mcaBytes, rx, rz, resolver, false);
    }

    private static final class PaletteView {
        final List<?> palette;
        final long[] data;
        final int bitsPerEntry;
        final ResolvedBlock[] resolvedBlocks;

        PaletteView(List<?> palette, long[] data, int bitsPerEntry, BlockMetadataResolver resolver) {
            this.palette = palette;
            this.data = data;
            this.bitsPerEntry = bitsPerEntry;
            if (resolver != null) {
                this.resolvedBlocks = new ResolvedBlock[palette.size()];
                for (int i = 0; i < palette.size(); i++) {
                    Object entry = palette.get(i);
                    if (entry instanceof Map<?, ?> blockMap && blockMap.get("Name") instanceof String name) {
                        Map<String, String> props = extractProperties(blockMap.get("Properties"));
                        this.resolvedBlocks[i] = resolver.resolve(name, props);
                    } else {
                        this.resolvedBlocks[i] = ResolvedBlock.AIR;
                    }
                }
            } else {
                this.resolvedBlocks = null;
            }
        }

        int getPaletteIndex(int index) {
            if (palette.size() == 1 || data == null || data.length == 0) {
                return 0;
            }
            int palIdx = NbtReader.readPackedLongEntry(data, bitsPerEntry, index);
            if (palIdx < 0 || palIdx >= palette.size()) return 0;
            return palIdx;
        }

        ResolvedBlock getResolvedBlock(int index) {
            return resolvedBlocks != null ? resolvedBlocks[getPaletteIndex(index)] : ResolvedBlock.AIR;
        }
    }

    private static Map<String, String> extractProperties(Object rawProps) {
        if (!(rawProps instanceof Map<?, ?> propMap) || propMap.isEmpty()) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : propMap.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
        return out;
    }

    private static final class ParsedSection {
        final PaletteView blocks;

        ParsedSection(PaletteView blocks) {
            this.blocks = blocks;
        }
    }

    @SuppressWarnings("unchecked")
    public static TfgtFormat.RegionData readBuffer(
        byte[] mcaBytes,
        int rx,
        int rz,
        BlockMetadataResolver resolver,
        boolean hasCeiling
    ) throws IOException {
        if (mcaBytes == null || mcaBytes.length < 8192) {
            throw new IOException("Invalid .mca file: byte length < 8192");
        }
        BlockMetadataResolver effectiveResolver =
            resolver != null ? resolver : HeuristicBlockMetadataResolver.INSTANCE;

        ByteBuffer headerView = ByteBuffer.wrap(mcaBytes).order(ByteOrder.BIG_ENDIAN);
        byte[] cover = new byte[TfgtFormat.CELL_COUNT];
        byte[] height = new byte[TfgtFormat.CELL_COUNT];
        short[] heightExact = new short[TfgtFormat.CELL_COUNT];
        byte[] waterDepth = new byte[TfgtFormat.CELL_COUNT];
        byte[] mapColor = new byte[TfgtFormat.CELL_COUNT];
        byte[] floorMapColor = new byte[TfgtFormat.CELL_COUNT];

        for (int localCz = 0; localCz < 32; localCz++) {
            for (int localCx = 0; localCx < 32; localCx++) {
                int headerIdx = (localCx + localCz * 32) * 4;
                int loc = headerView.getInt(headerIdx);
                int sectorOffset = (loc >>> 8) & 0xFFFFFF;
                int sectorCount = loc & 0xFF;
                if (sectorOffset == 0 || sectorCount == 0) continue;

                int byteOffset = sectorOffset * 4096;
                if (byteOffset + 5 > mcaBytes.length) continue;

                int payloadLen = headerView.getInt(byteOffset);
                int compression = mcaBytes[byteOffset + 4] & 0xFF;
                int sliceStart = byteOffset + 5;
                int sliceEnd = Math.min(mcaBytes.length, byteOffset + 4 + payloadLen);
                if (sliceEnd <= sliceStart) continue;

                byte[] rawNbt = decompressChunk(mcaBytes, sliceStart, sliceEnd - sliceStart, compression);
                if (rawNbt == null) continue;

                Map<String, Object> parsed = NbtReader.parseRootCompound(rawNbt);
                Object levelObj = parsed.get("Level");
                Map<String, Object> root = levelObj instanceof Map<?, ?> m
                    ? (Map<String, Object>) m
                    : parsed;

                Object hmObj = root.get("Heightmaps");
                Map<String, Object> heightmaps = hmObj instanceof Map<?, ?> m
                    ? (Map<String, Object>) m
                    : null;

                Object secsObj = root.containsKey("sections") ? root.get("sections") : root.get("Sections");
                Map<Integer, ParsedSection> sectionMap = new HashMap<>();
                int minSectionY = 255;
                int maxSectionY = -255;
                if (secsObj instanceof List<?> secList) {
                    for (Object item : secList) {
                        if (item instanceof Map<?, ?> rawSec) {
                            Map<String, Object> sec = (Map<String, Object>) rawSec;
                            Object yVal = sec.get("Y");
                            if (yVal instanceof Number n) {
                                int sy = n.intValue();
                                PaletteView blocks = buildPaletteView(
                                    sec.get("block_states") instanceof Map<?, ?> bl ? (Map<String, Object>) bl : null,
                                    4,
                                    4096,
                                    effectiveResolver
                                );
                                if (blocks != null) {
                                    sectionMap.put(sy, new ParsedSection(blocks));
                                    if (sy < minSectionY) minSectionY = sy;
                                    if (sy > maxSectionY) maxSectionY = sy;
                                }
                            }
                        }
                    }
                }

                if (sectionMap.isEmpty()) continue;

                int minY = -64;
                Object yPosObj = root.get("yPos");
                if (yPosObj instanceof Number n) {
                    minY = n.intValue() * 16;
                } else if (minSectionY < 255) {
                    minY = minSectionY * 16;
                }
                int scanMinY = Math.max(minY, minSectionY * 16);
                int maxWorldY = Math.min(319, maxSectionY * 16 + 15);

                long[] worldSurface = asLongArray(
                    heightmaps != null
                        ? (heightmaps.containsKey("WORLD_SURFACE")
                            ? heightmaps.get("WORLD_SURFACE")
                            : heightmaps.get("MOTION_BLOCKING"))
                        : null
                );

                for (int bz = 0; bz < 16; bz++) {
                    int gz = localCz * 16 + bz;
                    int cellRow = gz * TfgtFormat.TERRAIN_RESOLUTION + localCx * 16;
                    int colRow = bz * 16;

                    for (int bx = 0; bx < 16; bx++) {
                        int cellIdx = cellRow + bx;
                        int colIndex = colRow + bx;

                        int wsVal = worldSurface != null ? NbtReader.readPackedLongEntry(worldSurface, 9, colIndex) : 0;
                        int startY = wsVal > 0 ? Math.min(maxWorldY, minY + wsVal - 1) : maxWorldY;
                        if (hasCeiling) {
                            startY = Math.min(startY, 125);
                        }

                        ColumnSample sample = sampleColumn(
                            sectionMap,
                            startY,
                            scanMinY,
                            bx,
                            bz,
                            hasCeiling
                        );

                        byte cellCover = TerrainClassifier.classify(
                            "",
                            sample.exploreBlock,
                            sample.expY,
                            sample.fluidDepth
                        );
                        int clampedY = TfgtFormat.clampY(sample.expY);

                        cover[cellIdx] = cellCover;
                        heightExact[cellIdx] = (short) clampedY;
                        height[cellIdx] = TfgtFormat.encodeHeight(clampedY);
                        waterDepth[cellIdx] = (byte) Math.min(255, sample.fluidDepth);
                        mapColor[cellIdx] = (byte) (sample.satMapColor & 0xFF);
                        floorMapColor[cellIdx] = (byte) (sample.floorMapColor & 0xFF);
                    }
                }
            }
        }

        return new TfgtFormat.RegionData(
            rx,
            rz,
            TfgtFormat.TERRAIN_RESOLUTION,
            System.currentTimeMillis() / 1000L,
            cover,
            height,
            heightExact,
            waterDepth,
            mapColor,
            floorMapColor
        );
    }

    public static final class ColumnSample {
        public final ResolvedBlock exploreBlock;
        public final int expY;
        public final int fluidDepth;
        public final int satMapColor;
        public final int floorMapColor;

        public ColumnSample(
            ResolvedBlock exploreBlock,
            int expY,
            int fluidDepth,
            int satMapColor,
            int floorMapColor
        ) {
            this.exploreBlock = exploreBlock;
            this.expY = expY;
            this.fluidDepth = fluidDepth;
            this.satMapColor = satMapColor;
            this.floorMapColor = floorMapColor;
        }
    }

    private static ColumnSample sampleColumn(
        Map<Integer, ParsedSection> sectionMap,
        int startY,
        int minY,
        int bx,
        int bz,
        boolean hasCeiling
    ) {
        int y = startY;
        if (hasCeiling) {
            boolean foundAir = false;
            while (y >= minY) {
                ResolvedBlock b = getBlockAt(sectionMap, y, bx, bz);
                if (b.isAir()) {
                    foundAir = true;
                    break;
                }
                y--;
            }
            if (!foundAir) {
                y = startY;
            }
        }

        int satMapColor = 0;
        int satY = startY;
        boolean foundSat = false;

        ResolvedBlock exploreBlock = ResolvedBlock.AIR;
        int expY = startY;
        boolean foundExplore = false;

        int fluidDepth = 0;
        int floorMapColor = 0;

        int curSecY = Integer.MIN_VALUE;
        ParsedSection curSec = null;

        while (y >= minY) {
            int secY = Math.floorDiv(y, 16);
            if (secY != curSecY) {
                curSecY = secY;
                curSec = sectionMap.get(secY);
            }
            if (curSec == null || curSec.blocks == null) {
                y = secY * 16 - 1;
                continue;
            }

            int localY = y - secY * 16;
            ResolvedBlock block = curSec.blocks.getResolvedBlock(localY * 256 + bz * 16 + bx);

            if (!foundSat && (block.mapColorId() != 0 || block.isWater() || block.isLava())) {
                satMapColor = block.isWater() ? 12 : (block.isLava() ? 4 : block.mapColorId());
                satY = y;
                foundSat = true;
            }

            if (!foundExplore && !block.isExploreScatter()) {
                exploreBlock = block;
                expY = y;
                foundExplore = true;

                if (block.isWater() || block.isLava()) {
                    int fy = y - 1;
                    fluidDepth = 1;
                    while (fy >= minY) {
                        int fSecY = Math.floorDiv(fy, 16);
                        if (fSecY != curSecY) {
                            curSecY = fSecY;
                            curSec = sectionMap.get(fSecY);
                        }
                        if (curSec == null || curSec.blocks == null) {
                            break;
                        }
                        ResolvedBlock below = curSec.blocks.getResolvedBlock((fy - fSecY * 16) * 256 + bz * 16 + bx);
                        if (below.isWater() || below.isLava()) {
                            fluidDepth++;
                            fy--;
                        } else if (below.mapColorId() != 0 || !below.isAir()) {
                            floorMapColor = below.mapColorId() > 0 ? below.mapColorId() : 11;
                            break;
                        } else {
                            break;
                        }
                    }
                    if (!foundSat) {
                        satMapColor = block.isWater() ? 12 : 4;
                        satY = y;
                        foundSat = true;
                    }
                    break;
                }
            }

            if (foundSat && foundExplore) {
                break;
            }
            y--;
        }

        if (!foundExplore) {
            expY = foundSat ? satY : startY;
        }
        return new ColumnSample(exploreBlock, expY, fluidDepth, satMapColor, floorMapColor);
    }

    private static ResolvedBlock getBlockAt(
        Map<Integer, ParsedSection> sectionMap,
        int y,
        int bx,
        int bz
    ) {
        int secY = Math.floorDiv(y, 16);
        ParsedSection sec = sectionMap.get(secY);
        if (sec == null || sec.blocks == null) return ResolvedBlock.AIR;
        int localY = y - secY * 16;
        return sec.blocks.getResolvedBlock(localY * 256 + bz * 16 + bx);
    }

    private static PaletteView buildPaletteView(
        Map<String, Object> container,
        int minBits,
        int countTotal,
        BlockMetadataResolver resolver
    ) {
        if (container == null) return null;
        Object palObj = container.get("palette");
        if (!(palObj instanceof List<?> palette) || palette.isEmpty()) return null;
        long[] data = asLongArray(container.get("data"));
        int bpe = minBits;
        if (palette.size() > 1 && data != null && data.length > 0) {
            bpe = Math.max(minBits, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
            while (bpe < 16) {
                int perLong = 64 / bpe;
                if (perLong > 0 && ((countTotal + perLong - 1) / perLong) <= data.length) {
                    break;
                }
                bpe++;
            }
        }
        return new PaletteView(palette, data, bpe, resolver);
    }

    private static byte[] decompressChunk(byte[] src, int offset, int len, int compression) {
        try {
            if (compression == 1) {
                try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(src, offset, len))) {
                    return gis.readAllBytes();
                }
            } else if (compression == 2) {
                try (InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(src, offset, len))) {
                    return iis.readAllBytes();
                }
            } else if (compression == 3) {
                byte[] out = new byte[len];
                System.arraycopy(src, offset, out, 0, len);
                return out;
            }
        } catch (IOException ignored) {
            return null;
        }
        return null;
    }

    private static long[] asLongArray(Object obj) {
        return obj instanceof long[] arr ? arr : null;
    }
}
