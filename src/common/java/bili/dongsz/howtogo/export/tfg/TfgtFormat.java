package bili.dongsz.howtogo.export.tfg;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Compact TFGT binary encoder/decoder supporting full 512x512 (1x1 block/cell) gzipped
 * TFGT v3 (6 planar arrays: cover, heightLo, heightHi, waterDepth, mapColor, floorMapColor)
 * with backward compatibility for legacy TFGT v1 and v2 payloads.
 */
public final class TfgtFormat {
    public static final int TERRAIN_RESOLUTION_16X16 = 512;
    public static final int TERRAIN_RESOLUTION_4X4 = 128;
    public static final int TERRAIN_RESOLUTION_1X1 = 32;

    public static final int TERRAIN_RESOLUTION = TERRAIN_RESOLUTION_16X16;
    public static final int TERRAIN_V1_RESOLUTION = TERRAIN_RESOLUTION_4X4;
    public static final int REGION_BLOCKS = 512;
    public static final int BLOCKS_PER_CELL = 1;
    public static final int HEADER_BYTES = 20;
    public static final int CELL_COUNT = TERRAIN_RESOLUTION * TERRAIN_RESOLUTION; // 262144
    public static final int BYTE_LENGTH = HEADER_BYTES + CELL_COUNT * 3; // Legacy v2 raw size

    public static final byte VERSION_V1 = 1;
    public static final byte VERSION_V2 = 2;
    public static final byte VERSION_V3 = 3;
    public static final byte VERSION = VERSION_V3;
    public static final byte FLAG_GZIP = 1;

    private TfgtFormat() {}

    public static final class RegionData {
        public final int rx;
        public final int rz;
        public final int resolution;
        public final long generatedAtSec;
        public final byte[] cover;
        public final byte[] height;
        public final short[] heightExact;
        public final byte[] waterDepth;
        public final byte[] mapColor;
        public final byte[] floorMapColor;

        public RegionData(int rx, int rz, long generatedAtSec, byte[] cover, byte[] height, byte[] waterDepth) {
            this(rx, rz, TERRAIN_RESOLUTION, generatedAtSec, cover, height, waterDepth);
        }

        public RegionData(
            int rx,
            int rz,
            int resolution,
            long generatedAtSec,
            byte[] cover,
            byte[] height,
            byte[] waterDepth
        ) {
            this(
                rx,
                rz,
                resolution,
                generatedAtSec,
                cover,
                height,
                decodeHeightArray(height),
                waterDepth,
                synthesizeMapColorArray(cover),
                synthesizeFloorMapColorArray(cover, waterDepth)
            );
        }

        public RegionData(
            int rx,
            int rz,
            int resolution,
            long generatedAtSec,
            byte[] cover,
            byte[] height,
            short[] heightExact,
            byte[] waterDepth,
            byte[] mapColor,
            byte[] floorMapColor
        ) {
            if (!isValidResolution(resolution)) {
                throw new IllegalArgumentException("Unsupported TFGT resolution: " + resolution);
            }
            int expectedCells = resolution * resolution;
            if (
                cover.length != expectedCells
                    || height.length != expectedCells
                    || heightExact.length != expectedCells
                    || waterDepth.length != expectedCells
                    || mapColor.length != expectedCells
                    || floorMapColor.length != expectedCells
            ) {
                throw new IllegalArgumentException("Expected " + expectedCells + " cells in each terrain array");
            }
            this.rx = rx;
            this.rz = rz;
            this.resolution = resolution;
            this.generatedAtSec = generatedAtSec;
            this.cover = cover;
            this.height = height;
            this.heightExact = heightExact;
            this.waterDepth = waterDepth;
            this.mapColor = mapColor;
            this.floorMapColor = floorMapColor;
        }
    }

    private static boolean isValidResolution(int res) {
        return res == TERRAIN_RESOLUTION_1X1 || res == TERRAIN_RESOLUTION_4X4 || res == TERRAIN_RESOLUTION_16X16;
    }

    public static int clampY(int y) {
        return Math.max(-64, Math.min(320, y));
    }

    public static byte encodeHeight(int y) {
        int clamped = clampY(y);
        int encoded = Math.round(((clamped + 64) / 384.0f) * 255.0f);
        return (byte) Math.max(0, Math.min(255, encoded));
    }

    public static double decodeHeight(byte b) {
        int unsigned = b & 0xFF;
        return -64.0 + (unsigned / 255.0) * 384.0;
    }

    public static byte coverToFallbackMapColor(byte cover) {
        return switch (cover) {
            case TerrainCover.VOID -> 0;
            case TerrainCover.DEEP_WATER, TerrainCover.WATER, TerrainCover.RIVER -> 12; // WATER
            case TerrainCover.BEACH_SAND, TerrainCover.DESERT -> 2; // SAND
            case TerrainCover.BADLANDS -> 15; // COLOR_ORANGE
            case TerrainCover.PLAINS -> 1; // GRASS
            case TerrainCover.SAVANNA -> 27; // COLOR_GREEN
            case TerrainCover.FOREST, TerrainCover.TAIGA, TerrainCover.JUNGLE, TerrainCover.SWAMP -> 7; // PLANT
            case TerrainCover.MOUNTAIN_ROCK -> 11; // STONE
            case TerrainCover.SNOW_PEAK -> 8; // SNOW
            case TerrainCover.URBAN_BUILT -> 13; // WOOD
            case TerrainCover.FARMLAND_CROPS -> 10; // DIRT
            case TerrainCover.DIRT_SOIL -> 10; // DIRT
            case TerrainCover.LAVA_MAGMA -> 4; // FIRE
            case TerrainCover.ICE_FROZEN -> 5; // ICE
            default -> 1;
        };
    }

    private static short[] decodeHeightArray(byte[] height) {
        short[] out = new short[height.length];
        for (int i = 0; i < height.length; i++) {
            out[i] = (short) Math.round(decodeHeight(height[i]));
        }
        return out;
    }

    private static byte[] synthesizeMapColorArray(byte[] cover) {
        byte[] out = new byte[cover.length];
        for (int i = 0; i < cover.length; i++) {
            out[i] = coverToFallbackMapColor(cover[i]);
        }
        return out;
    }

    private static byte[] synthesizeFloorMapColorArray(byte[] cover, byte[] waterDepth) {
        byte[] out = new byte[cover.length];
        for (int i = 0; i < cover.length; i++) {
            int depth = waterDepth[i] & 0xFF;
            if (depth > 0 || cover[i] == TerrainCover.WATER || cover[i] == TerrainCover.DEEP_WATER || cover[i] == TerrainCover.RIVER) {
                out[i] = (cover[i] == TerrainCover.DEEP_WATER || depth >= 10) ? (byte) 11 : (byte) 2;
            }
        }
        return out;
    }

    private static byte[] buildV3Payload(RegionData data) {
        int cells = data.resolution * data.resolution;
        byte[] payload = new byte[cells * 6];
        System.arraycopy(data.cover, 0, payload, 0, cells);
        int loOff = cells;
        int hiOff = cells * 2;
        for (int i = 0; i < cells; i++) {
            int shifted = clampY(data.heightExact[i]) + 64;
            payload[loOff + i] = (byte) (shifted & 0xFF);
            payload[hiOff + i] = (byte) ((shifted >>> 8) & 0xFF);
        }
        System.arraycopy(data.waterDepth, 0, payload, cells * 3, cells);
        System.arraycopy(data.mapColor, 0, payload, cells * 4, cells);
        System.arraycopy(data.floorMapColor, 0, payload, cells * 5, cells);
        return payload;
    }

    /**
     * Encodes compact gzipped TFGT v3 binary payload (default).
     */
    public static byte[] encode(RegionData data) {
        byte[] header = buildHeader(VERSION_V3, data, FLAG_GZIP);
        byte[] payload = buildV3Payload(data);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(65536, payload.length / 4));
        try {
            baos.write(header);
            try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
                gzip.write(payload);
            }
            return baos.toByteArray();
        } catch (IOException err) {
            throw new IllegalStateException("Failed to gzip TFGT payload", err);
        }
    }

    /**
     * Encodes uncompressed TFGT v3 binary payload.
     */
    public static byte[] encodeUncompressed(RegionData data) {
        byte[] payload = buildV3Payload(data);
        byte[] out = new byte[HEADER_BYTES + payload.length];
        System.arraycopy(buildHeader(VERSION_V3, data, (byte) 0), 0, out, 0, HEADER_BYTES);
        System.arraycopy(payload, 0, out, HEADER_BYTES, payload.length);
        return out;
    }

    /**
     * Encodes legacy 128x128 TFGT v1 binary payload (used in backward-compatibility tests).
     */
    public static byte[] encodeV1(RegionData data) {
        if (data.resolution != TERRAIN_V1_RESOLUTION) {
            throw new IllegalArgumentException("TFGT v1 requires resolution " + TERRAIN_V1_RESOLUTION);
        }
        int cells = TERRAIN_V1_RESOLUTION * TERRAIN_V1_RESOLUTION;
        byte[] out = new byte[HEADER_BYTES + cells * 3];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        out[0] = 'T';
        out[1] = 'F';
        out[2] = 'G';
        out[3] = 'T';
        out[4] = VERSION_V1;
        out[5] = (byte) TERRAIN_V1_RESOLUTION;
        buf.putShort(6, (short) 0);
        buf.putInt(8, data.rx);
        buf.putInt(12, data.rz);
        buf.putInt(16, (int) (data.generatedAtSec & 0xFFFFFFFFL));

        int off = HEADER_BYTES;
        System.arraycopy(data.cover, 0, out, off, cells);
        off += cells;
        System.arraycopy(data.height, 0, out, off, cells);
        off += cells;
        System.arraycopy(data.waterDepth, 0, out, off, cells);
        return out;
    }

    private static byte[] buildHeader(byte version, RegionData data, byte flags) {
        byte[] out = new byte[HEADER_BYTES];
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        out[0] = 'T';
        out[1] = 'F';
        out[2] = 'G';
        out[3] = 'T';
        out[4] = version;
        out[5] = flags;
        buf.putShort(6, (short) data.resolution);
        buf.putInt(8, data.rx);
        buf.putInt(12, data.rz);
        buf.putInt(16, (int) (data.generatedAtSec & 0xFFFFFFFFL));
        return out;
    }

    public static RegionData decode(byte[] input) {
        if (input == null || input.length < HEADER_BYTES) {
            throw new IllegalArgumentException("Invalid TFGT byte length");
        }
        if (input[0] != 'T' || input[1] != 'F' || input[2] != 'G' || input[3] != 'T') {
            throw new IllegalArgumentException("Invalid TFGT magic header");
        }

        byte version = input[4];
        ByteBuffer buf = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN);
        int rx = buf.getInt(8);
        int rz = buf.getInt(12);
        long generatedAtSec = buf.getInt(16) & 0xFFFFFFFFL;

        int flags;
        int resolution;
        if (version == VERSION_V1) {
            flags = 0;
            resolution = input[5] & 0xFF;
            if (resolution != TERRAIN_V1_RESOLUTION) {
                throw new IllegalArgumentException("Unsupported TFGT v1 resolution: " + resolution);
            }
        } else if (version == VERSION_V2 || version == VERSION_V3) {
            flags = input[5] & 0xFF;
            resolution = buf.getShort(6) & 0xFFFF;
            if (!isValidResolution(resolution)) {
                throw new IllegalArgumentException("Unsupported TFGT resolution: " + resolution);
            }
        } else {
            throw new IllegalArgumentException("Unsupported TFGT version: " + version);
        }

        byte[] payload;
        if ((flags & FLAG_GZIP) != 0) {
            try (GZIPInputStream gis = new GZIPInputStream(
                new ByteArrayInputStream(input, HEADER_BYTES, input.length - HEADER_BYTES)
            )) {
                payload = gis.readAllBytes();
            } catch (IOException err) {
                throw new IllegalArgumentException("Invalid gzipped TFGT payload", err);
            }
        } else {
            int bodyLen = input.length - HEADER_BYTES;
            payload = new byte[bodyLen];
            System.arraycopy(input, HEADER_BYTES, payload, 0, bodyLen);
        }

        int cells = resolution * resolution;
        if (version == VERSION_V3) {
            if (payload.length != cells * 6) {
                throw new IllegalArgumentException("Invalid TFGT v3 planar payload length: " + payload.length);
            }
            byte[] cover = new byte[cells];
            byte[] height = new byte[cells];
            short[] heightExact = new short[cells];
            byte[] waterDepth = new byte[cells];
            byte[] mapColor = new byte[cells];
            byte[] floorMapColor = new byte[cells];

            System.arraycopy(payload, 0, cover, 0, cells);
            int loOff = cells;
            int hiOff = cells * 2;
            for (int i = 0; i < cells; i++) {
                int shifted = (payload[loOff + i] & 0xFF) | ((payload[hiOff + i] & 0xFF) << 8);
                int y = clampY(shifted - 64);
                heightExact[i] = (short) y;
                height[i] = encodeHeight(y);
            }
            System.arraycopy(payload, cells * 3, waterDepth, 0, cells);
            System.arraycopy(payload, cells * 4, mapColor, 0, cells);
            System.arraycopy(payload, cells * 5, floorMapColor, 0, cells);
            return new RegionData(rx, rz, resolution, generatedAtSec, cover, height, heightExact, waterDepth, mapColor, floorMapColor);
        }

        if (payload.length != cells * 3) {
            throw new IllegalArgumentException("Invalid TFGT planar payload length: " + payload.length);
        }

        byte[] cover = new byte[cells];
        byte[] height = new byte[cells];
        byte[] waterDepth = new byte[cells];
        System.arraycopy(payload, 0, cover, 0, cells);
        System.arraycopy(payload, cells, height, 0, cells);
        System.arraycopy(payload, cells * 2, waterDepth, 0, cells);

        return new RegionData(rx, rz, resolution, generatedAtSec, cover, height, waterDepth);
    }
}
