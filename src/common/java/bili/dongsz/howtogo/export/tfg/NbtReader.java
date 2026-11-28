package bili.dongsz.howtogo.export.tfg;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure Java big-endian Minecraft binary NBT reader + 1.16+ bit-packed long array unpacker.
 */
public final class NbtReader {
    private final byte[] bytes;
    private final ByteBuffer buf;
    private int pos = 0;

    private NbtReader(byte[] bytes) {
        this.bytes = bytes;
        this.buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseRootCompound(byte[] nbtBytes) throws IOException {
        NbtReader reader = new NbtReader(nbtBytes);
        int rootType = reader.readU8();
        if (rootType == 0) {
            return Map.of();
        }
        reader.readString(); // root tag name
        Object payload = reader.readPayload(rootType);
        if (payload instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return Map.of();
    }

    /**
     * Unpack an entry from a Minecraft 1.16+ padded 64-bit long array.
     */
    public static int readPackedLongEntry(long[] longs, int bitsPerEntry, int index) {
        if (longs == null || longs.length == 0 || bitsPerEntry <= 0 || index < 0) {
            return 0;
        }
        int entriesPerLong = 64 / bitsPerEntry;
        if (entriesPerLong <= 0) {
            return 0;
        }
        int longIdx = index / entriesPerLong;
        if (longIdx < 0 || longIdx >= longs.length) {
            return 0;
        }
        int subIdx = index % entriesPerLong;
        int shift = subIdx * bitsPerEntry;
        long mask = (bitsPerEntry >= 64) ? -1L : ((1L << bitsPerEntry) - 1L);
        return (int) ((longs[longIdx] >>> shift) & mask);
    }

    private int readU8() throws IOException {
        if (pos >= bytes.length) throw new EOFException("Unexpected EOF in NBT");
        return bytes[pos++] & 0xFF;
    }

    private byte readI8() throws IOException {
        if (pos >= bytes.length) throw new EOFException("Unexpected EOF in NBT");
        return bytes[pos++];
    }

    private short readI16() throws IOException {
        if (pos + 2 > bytes.length) throw new EOFException("Unexpected EOF in NBT");
        short v = buf.getShort(pos);
        pos += 2;
        return v;
    }

    private int readU16() throws IOException {
        return readI16() & 0xFFFF;
    }

    private int readI32() throws IOException {
        if (pos + 4 > bytes.length) throw new EOFException("Unexpected EOF in NBT");
        int v = buf.getInt(pos);
        pos += 4;
        return v;
    }

    private long readI64() throws IOException {
        if (pos + 8 > bytes.length) throw new EOFException("Unexpected EOF in NBT");
        long v = buf.getLong(pos);
        pos += 8;
        return v;
    }

    private float readF32() throws IOException {
        if (pos + 4 > bytes.length) throw new EOFException("Unexpected EOF in NBT");
        float v = buf.getFloat(pos);
        pos += 4;
        return v;
    }

    private double readF64() throws IOException {
        if (pos + 8 > bytes.length) throw new EOFException("Unexpected EOF in NBT");
        double v = buf.getDouble(pos);
        pos += 8;
        return v;
    }

    private String readString() throws IOException {
        int len = readU16();
        if (pos + len > bytes.length) throw new EOFException("Unexpected EOF reading NBT string");
        String s = new String(bytes, pos, len, StandardCharsets.UTF_8);
        pos += len;
        return s;
    }

    private Object readPayload(int tagType) throws IOException {
        switch (tagType) {
            case 0:
                return null;
            case 1:
                return readI8();
            case 2:
                return readI16();
            case 3:
                return readI32();
            case 4:
                return readI64();
            case 5:
                return readF32();
            case 6:
                return readF64();
            case 7: {
                int len = Math.max(0, readI32());
                if (pos + len > bytes.length) throw new EOFException("Unexpected EOF in byte array");
                byte[] arr = new byte[len];
                System.arraycopy(bytes, pos, arr, 0, len);
                pos += len;
                return arr;
            }
            case 8:
                return readString();
            case 9: {
                int elemType = readU8();
                int len = Math.max(0, readI32());
                List<Object> list = new ArrayList<>(len);
                for (int i = 0; i < len; i++) {
                    list.add(readPayload(elemType));
                }
                return list;
            }
            case 10: {
                Map<String, Object> obj = new LinkedHashMap<>();
                while (true) {
                    int childType = readU8();
                    if (childType == 0) break;
                    String childName = readString();
                    obj.put(childName, readPayload(childType));
                }
                return obj;
            }
            case 11: {
                int len = Math.max(0, readI32());
                int[] arr = new int[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = readI32();
                }
                return arr;
            }
            case 12: {
                int len = Math.max(0, readI32());
                long[] arr = new long[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = readI64();
                }
                return arr;
            }
            default:
                throw new IOException("Unknown NBT tag type: " + tagType);
        }
    }
}
