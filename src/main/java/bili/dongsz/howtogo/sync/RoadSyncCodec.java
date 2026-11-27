package bili.dongsz.howtogo.sync;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Compression, hashing, chunking, and filename helpers shared by server and client sync.
 * Uses only JDK classes so it is safe on both dedicated servers and clients.
 */
public final class RoadSyncCodec {

    /** Fits comfortably below Forge/Minecraft 1.20.1's 32 KiB C2S custom payload cap. */
    public static final int CHUNK_SIZE = 24_576;

    /** Maximum serialized byte length accepted in a single chunk packet. */
    public static final int MAX_WIRE_CHUNK_BYTES = 28_672;

    private RoadSyncCodec() {
    }

    public static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, raw.length / 4));
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(raw);
        }
        return out.toByteArray();
    }

    public static byte[] gunzip(byte[] compressed, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, compressed.length * 4));
        byte[] buf = new byte[4096];
        int total = 0;
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            int n;
            while ((n = gz.read(buf)) >= 0) {
                if (n == 0) {
                    continue;
                }
                total += n;
                if (total > maxBytes) {
                    throw new IOException("decompressed payload exceeds limit of " + maxBytes + " bytes");
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    public static String sha256Hex(byte[] raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(raw));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String sanitizeDimension(String dimensionId) {
        if (dimensionId == null || dimensionId.isBlank()) {
            return "unknown";
        }
        return dimensionId.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
