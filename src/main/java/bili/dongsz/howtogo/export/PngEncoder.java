package bili.dongsz.howtogo.export;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Pure-Java 8-bit RGBA PNG encoder using only java.util.zip so dedicated headless servers never
 * require AWT/ImageIO graphics libraries.
 */
public final class PngEncoder {

    private static final byte[] PNG_SIGNATURE = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    private static final byte[] TYPE_IHDR = new byte[]{'I', 'H', 'D', 'R'};
    private static final byte[] TYPE_IDAT = new byte[]{'I', 'D', 'A', 'T'};
    private static final byte[] TYPE_IEND = new byte[]{'I', 'E', 'N', 'D'};

    private PngEncoder() {
    }

    /**
     * Encodes width * height RGBA pixels (4 bytes per pixel, top-to-bottom row-major) into a
     * valid PNG byte array.
     */
    public static byte[] encodeRgba(int width, int height, byte[] rgba) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("width and height must be positive");
        }
        int expected = Math.multiplyExact(Math.multiplyExact(width, height), 4);
        if (rgba == null || rgba.length != expected) {
            throw new IllegalArgumentException("expected " + expected + " RGBA bytes, got "
                    + (rgba == null ? 0 : rgba.length));
        }

        int stride = width * 4;
        byte[] raw = new byte[(stride + 1) * height];
        for (int y = 0; y < height; y++) {
            int dstRow = y * (stride + 1);
            raw[dstRow] = 0; // Filter type 0 (None)
            System.arraycopy(rgba, y * stride, raw, dstRow + 1, stride);
        }

        byte[] compressed = zlibCompress(raw);

        ByteArrayOutputStream out = new ByteArrayOutputStream(
                PNG_SIGNATURE.length + 25 + compressed.length + 24);
        try {
            out.write(PNG_SIGNATURE);
            ByteBuffer ihdr = ByteBuffer.allocate(13);
            ihdr.putInt(width);
            ihdr.putInt(height);
            ihdr.put((byte) 8); // bit depth
            ihdr.put((byte) 6); // color type RGBA
            ihdr.put((byte) 0); // compression method: deflate
            ihdr.put((byte) 0); // filter method: adaptive
            ihdr.put((byte) 0); // interlace: none
            writeChunk(out, TYPE_IHDR, ihdr.array());
            writeChunk(out, TYPE_IDAT, compressed);
            writeChunk(out, TYPE_IEND, new byte[0]);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return out.toByteArray();
    }

    private static byte[] zlibCompress(byte[] raw) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try {
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, raw.length / 4));
            byte[] buf = new byte[16_384];
            while (!deflater.finished()) {
                int count = deflater.deflate(buf);
                if (count > 0) {
                    out.write(buf, 0, count);
                } else if (deflater.needsInput()) {
                    break;
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static void writeChunk(ByteArrayOutputStream out, byte[] type, byte[] data) throws IOException {
        writeInt(out, data.length);
        out.write(type);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(type);
        crc.update(data);
        writeInt(out, (int) crc.getValue());
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }
}
