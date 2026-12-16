package bili.dongsz.howtogo.export.tfg.entitlement;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Byte-accurate Java implementation of TFG Online Protocol v3 transport security:
 * HKDF-SHA256 key derivation + AES-256-GCM authenticated encryption with AAD binding,
 * timestamp skew validation, and nonce replay protection.
 */
public final class HelperCrypto {

    public static final String PROTOCOL_VERSION = "3";
    public static final String HKDF_SALT = "tfg-online:entitlement:v3:salt";
    public static final String HKDF_INFO = "tfg-online:entitlement:v3:aes-256-gcm";
    public static final long TIMESTAMP_MAX_SKEW_MS = 30_000L;
    public static final long NONCE_REPLAY_TTL_MS = 60_000L;
    public static final int GCM_NONCE_BYTES = 12;
    public static final int GCM_TAG_BYTES = 16;
    public static final int GCM_TAG_BITS = 128;

    private static final Pattern TIMESTAMP_PATTERN = Pattern.compile("^\\d{10,16}$");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private HelperCrypto() {
    }

    public static final class HelperCryptoException extends Exception {
        private final int status;
        private final String code;

        public HelperCryptoException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }
    }

    public interface NonceStore {
        /**
         * Atomically records {@code nonce} if not already present (or expired).
         * Returns {@code true} if newly claimed, {@code false} if already seen (replay).
         */
        boolean checkAndStore(String nonce, long expiresAtMs, long nowMs);
    }

    public static final class InMemoryNonceStore implements NonceStore {
        private final ConcurrentHashMap<String, Long> seen = new ConcurrentHashMap<>();

        @Override
        public boolean checkAndStore(String nonce, long expiresAtMs, long nowMs) {
            seen.entrySet().removeIf(e -> e.getValue() <= nowMs);
            AtomicBoolean claimed = new AtomicBoolean(false);
            seen.compute(nonce, (k, existingExp) -> {
                if (existingExp != null && existingExp > nowMs) {
                    return existingExp;
                }
                claimed.set(true);
                return expiresAtMs;
            });
            return claimed.get();
        }
    }

    public record EncryptedEnvelope(
        Map<String, String> headers,
        byte[] body,
        String timestamp,
        String nonce
    ) {
    }

    public record DecryptedRequest(
        JsonElement payload,
        String timestamp,
        String nonce
    ) {
    }

    public static byte[] generateRandomNonceBytes() {
        byte[] iv = new byte[GCM_NONCE_BYTES];
        SECURE_RANDOM.nextBytes(iv);
        return iv;
    }

    public static String bytesToBase64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    public static byte[] base64ToBytes(String b64) throws HelperCryptoException {
        if (b64 == null) {
            throw new HelperCryptoException(400, "INVALID_BASE64", "Malformed base64 header value");
        }
        try {
            return Base64.getDecoder().decode(b64.trim());
        } catch (IllegalArgumentException err) {
            throw new HelperCryptoException(400, "INVALID_BASE64", "Malformed base64 header value");
        }
    }

    public static String bytesToHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >>> 4) & 0xF, 16));
            out.append(Character.forDigit(b & 0xF, 16));
        }
        return out.toString();
    }

    public static byte[] hexToBytes(String hex) {
        String s = hex.trim();
        if ((s.length() & 1) != 0) {
            throw new IllegalArgumentException("Odd hex length");
        }
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex char");
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /**
     * RFC 5869 HKDF-SHA256 (extract + single 32-byte expand step).
     */
    public static byte[] deriveEntitlementAesKeyRaw(String secret) throws HelperCryptoException {
        String trimmed = secret == null ? "" : secret.trim();
        if (trimmed.isEmpty()) {
            throw new HelperCryptoException(503, "HELPER_TOKEN_NOT_CONFIGURED", "MC_HELPER_TOKEN is not configured");
        }
        try {
            byte[] salt = HKDF_SALT.getBytes(StandardCharsets.UTF_8);
            byte[] ikm = trimmed.getBytes(StandardCharsets.UTF_8);
            byte[] info = HKDF_INFO.getBytes(StandardCharsets.UTF_8);

            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);

            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info);
            mac.update((byte) 0x01);
            return mac.doFinal();
        } catch (GeneralSecurityException err) {
            throw new HelperCryptoException(500, "KEY_DERIVATION_FAILED", "Failed to derive AES-256 key");
        }
    }

    public static byte[] buildRequestAad(
        String method,
        String pathWithQuery,
        String timestamp,
        String nonceBase64
    ) {
        String aad = method.toUpperCase(Locale.ROOT)
            + "\n" + pathWithQuery
            + "\n" + timestamp
            + "\n" + nonceBase64;
        return aad.getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] buildResponseAad(
        int status,
        String method,
        String pathWithQuery,
        String reqTimestamp,
        String reqNonceBase64,
        String resTimestamp,
        String resNonceBase64
    ) {
        String aad = "RESPONSE"
            + "\n" + status
            + "\n" + method.toUpperCase(Locale.ROOT)
            + "\n" + pathWithQuery
            + "\n" + reqTimestamp
            + "\n" + reqNonceBase64
            + "\n" + resTimestamp
            + "\n" + resNonceBase64;
        return aad.getBytes(StandardCharsets.UTF_8);
    }

    public static long validateTimestampWindow(String timestampHeader, long nowMs) throws HelperCryptoException {
        if (timestampHeader == null || !TIMESTAMP_PATTERN.matcher(timestampHeader.trim()).matches()) {
            throw new HelperCryptoException(401, "INVALID_TIMESTAMP", "Missing or malformed X-Timestamp header");
        }
        long ts;
        try {
            ts = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException err) {
            throw new HelperCryptoException(401, "INVALID_TIMESTAMP", "Missing or malformed X-Timestamp header");
        }
        if (Math.abs(nowMs - ts) > TIMESTAMP_MAX_SKEW_MS) {
            throw new HelperCryptoException(401, "TIMESTAMP_SKEW", "Request timestamp outside allowed 30000ms window");
        }
        return ts;
    }

    public record ParsedNonce(String nonceBase64, byte[] nonceBytes) {
    }

    public static ParsedNonce parseAndValidateNonceHeader(String nonceHeader) throws HelperCryptoException {
        if (nonceHeader == null || nonceHeader.trim().isEmpty()) {
            throw new HelperCryptoException(401, "MISSING_NONCE", "Missing X-Nonce header");
        }
        String normalized = nonceHeader.trim();
        byte[] nonceBytes = base64ToBytes(normalized);
        if (nonceBytes.length != GCM_NONCE_BYTES) {
            throw new HelperCryptoException(
                401,
                "INVALID_NONCE",
                "X-Nonce must decode to exactly " + GCM_NONCE_BYTES + " bytes"
            );
        }
        return new ParsedNonce(normalized, nonceBytes);
    }

    public static EncryptedEnvelope encryptRequestEnvelope(
        String secret,
        String method,
        String pathWithQuery,
        JsonElement payload
    ) throws HelperCryptoException {
        return encryptRequestEnvelope(
            secret,
            method,
            pathWithQuery,
            payload != null ? GSON.toJson(payload) : null,
            System.currentTimeMillis(),
            generateRandomNonceBytes()
        );
    }

    public static EncryptedEnvelope encryptRequestEnvelope(
        String secret,
        String method,
        String pathWithQuery,
        String jsonPayload,
        long nowMs,
        byte[] nonceBytes
    ) throws HelperCryptoException {
        if (nonceBytes == null || nonceBytes.length != GCM_NONCE_BYTES) {
            throw new IllegalArgumentException("Nonce must be " + GCM_NONCE_BYTES + " bytes");
        }
        String timestamp = Long.toString(nowMs);
        String nonce = bytesToBase64(nonceBytes);
        byte[] key = deriveEntitlementAesKeyRaw(secret);
        byte[] aad = buildRequestAad(method, pathWithQuery, timestamp, nonce);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/octet-stream, application/json");
        headers.put("X-Protocol-Version", PROTOCOL_VERSION);
        headers.put("X-Timestamp", timestamp);
        headers.put("X-Nonce", nonce);

        if (jsonPayload == null) {
            byte[] tag = aesGcmEncrypt(key, nonceBytes, aad, new byte[0]);
            headers.put("X-Auth-Tag", bytesToBase64(tag));
            return new EncryptedEnvelope(Collections.unmodifiableMap(headers), null, timestamp, nonce);
        }

        byte[] plaintext = jsonPayload.getBytes(StandardCharsets.UTF_8);
        byte[] encrypted = aesGcmEncrypt(key, nonceBytes, aad, plaintext);
        headers.put("Content-Type", "application/octet-stream");
        headers.put("X-Content-Encoding", "aes-256-gcm");
        return new EncryptedEnvelope(Collections.unmodifiableMap(headers), encrypted, timestamp, nonce);
    }

    public static DecryptedRequest decryptRequestEnvelope(
        String secret,
        String method,
        String pathWithQuery,
        Map<String, String> headers,
        byte[] body,
        NonceStore nonceStore
    ) throws HelperCryptoException {
        return decryptRequestEnvelope(secret, method, pathWithQuery, headers, body, nonceStore, System.currentTimeMillis());
    }

    public static DecryptedRequest decryptRequestEnvelope(
        String secret,
        String method,
        String pathWithQuery,
        Map<String, String> headers,
        byte[] body,
        NonceStore nonceStore,
        long nowMs
    ) throws HelperCryptoException {
        String proto = headerIgnoreCase(headers, "X-Protocol-Version");
        if (proto == null || !PROTOCOL_VERSION.equals(proto.trim())) {
            throw new HelperCryptoException(401, "INVALID_PROTOCOL_VERSION", "Expected X-Protocol-Version: 3");
        }

        String tsHeader = headerIgnoreCase(headers, "X-Timestamp");
        validateTimestampWindow(tsHeader, nowMs);
        String timestamp = tsHeader.trim();

        ParsedNonce parsedNonce = parseAndValidateNonceHeader(headerIgnoreCase(headers, "X-Nonce"));
        if (!nonceStore.checkAndStore(parsedNonce.nonceBase64(), nowMs + NONCE_REPLAY_TTL_MS, nowMs)) {
            throw new HelperCryptoException(401, "NONCE_REPLAY", "Duplicate X-Nonce rejected");
        }

        byte[] key = deriveEntitlementAesKeyRaw(secret);
        byte[] aad = buildRequestAad(method, pathWithQuery, timestamp, parsedNonce.nonceBase64());

        String authTagHeader = headerIgnoreCase(headers, "X-Auth-Tag");
        if ((body == null || body.length == 0) && authTagHeader != null && !authTagHeader.isBlank()) {
            byte[] tagBytes = base64ToBytes(authTagHeader);
            if (tagBytes.length != GCM_TAG_BYTES) {
                throw new HelperCryptoException(401, "DECRYPTION_FAILED", "Invalid X-Auth-Tag length");
            }
            try {
                aesGcmDecrypt(key, parsedNonce.nonceBytes(), aad, tagBytes);
                return new DecryptedRequest(null, timestamp, parsedNonce.nonceBase64());
            } catch (GeneralSecurityException err) {
                throw new HelperCryptoException(401, "DECRYPTION_FAILED", "AES-256-GCM authentication failed");
            }
        }

        if (body == null || body.length < GCM_TAG_BYTES) {
            throw new HelperCryptoException(400, "EMPTY_ENCRYPTED_BODY", "Encrypted request body is missing or truncated");
        }

        byte[] plaintextBytes;
        try {
            plaintextBytes = aesGcmDecrypt(key, parsedNonce.nonceBytes(), aad, body);
        } catch (GeneralSecurityException err) {
            throw new HelperCryptoException(401, "DECRYPTION_FAILED", "AES-256-GCM decryption or AAD verification failed");
        }

        JsonElement payload = parseStrictUtf8Json(plaintextBytes, 400);
        return new DecryptedRequest(payload, timestamp, parsedNonce.nonceBase64());
    }

    public static EncryptedEnvelope encryptResponseEnvelope(
        String secret,
        int status,
        String method,
        String pathWithQuery,
        String reqTimestamp,
        String reqNonce,
        JsonElement payload
    ) throws HelperCryptoException {
        return encryptResponseEnvelope(
            secret,
            status,
            method,
            pathWithQuery,
            reqTimestamp,
            reqNonce,
            GSON.toJson(payload),
            System.currentTimeMillis(),
            generateRandomNonceBytes()
        );
    }

    public static EncryptedEnvelope encryptResponseEnvelope(
        String secret,
        int status,
        String method,
        String pathWithQuery,
        String reqTimestamp,
        String reqNonce,
        String jsonPayload,
        long nowMs,
        byte[] nonceBytes
    ) throws HelperCryptoException {
        if (nonceBytes == null || nonceBytes.length != GCM_NONCE_BYTES) {
            throw new IllegalArgumentException("Nonce must be " + GCM_NONCE_BYTES + " bytes");
        }
        String resTimestamp = Long.toString(nowMs);
        String resNonce = bytesToBase64(nonceBytes);

        byte[] key = deriveEntitlementAesKeyRaw(secret);
        byte[] aad = buildResponseAad(
            status,
            method,
            pathWithQuery,
            reqTimestamp,
            reqNonce,
            resTimestamp,
            resNonce
        );

        byte[] plaintext = jsonPayload.getBytes(StandardCharsets.UTF_8);
        byte[] encrypted = aesGcmEncrypt(key, nonceBytes, aad, plaintext);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/octet-stream");
        headers.put("X-Protocol-Version", PROTOCOL_VERSION);
        headers.put("X-Content-Encoding", "aes-256-gcm");
        headers.put("X-Timestamp", resTimestamp);
        headers.put("X-Nonce", resNonce);
        headers.put("Cache-Control", "no-store");

        return new EncryptedEnvelope(Collections.unmodifiableMap(headers), encrypted, resTimestamp, resNonce);
    }

    public static JsonElement decryptResponseEnvelope(
        String secret,
        int status,
        String method,
        String pathWithQuery,
        String reqTimestamp,
        String reqNonce,
        Map<String, String> headers,
        byte[] body
    ) throws HelperCryptoException {
        return decryptResponseEnvelope(
            secret,
            status,
            method,
            pathWithQuery,
            reqTimestamp,
            reqNonce,
            headers,
            body,
            System.currentTimeMillis()
        );
    }

    public static JsonElement decryptResponseEnvelope(
        String secret,
        int status,
        String method,
        String pathWithQuery,
        String reqTimestamp,
        String reqNonce,
        Map<String, String> headers,
        byte[] body,
        long nowMs
    ) throws HelperCryptoException {
        String resTsHeader = headerIgnoreCase(headers, "X-Timestamp");
        validateTimestampWindow(resTsHeader, nowMs);
        String resTimestamp = resTsHeader.trim();

        ParsedNonce resNonce = parseAndValidateNonceHeader(headerIgnoreCase(headers, "X-Nonce"));
        if (body == null || body.length < GCM_TAG_BYTES) {
            throw new HelperCryptoException(502, "INVALID_HELPER_RESPONSE", "Encrypted helper response is truncated");
        }

        byte[] key = deriveEntitlementAesKeyRaw(secret);
        byte[] aad = buildResponseAad(
            status,
            method,
            pathWithQuery,
            reqTimestamp,
            reqNonce,
            resTimestamp,
            resNonce.nonceBase64()
        );

        byte[] plaintextBytes;
        try {
            plaintextBytes = aesGcmDecrypt(key, resNonce.nonceBytes(), aad, body);
        } catch (GeneralSecurityException err) {
            throw new HelperCryptoException(502, "DECRYPTION_FAILED", "Failed to decrypt helper response");
        }

        return parseStrictUtf8Json(plaintextBytes, 502);
    }

    private static JsonElement parseStrictUtf8Json(byte[] bytes, int errorStatus) throws HelperCryptoException {
        try {
            String text = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
            return JsonParser.parseString(text);
        } catch (CharacterCodingException | JsonParseException err) {
            throw new HelperCryptoException(errorStatus, "INVALID_JSON", "Decrypted payload is not valid UTF-8 JSON");
        }
    }

    private static byte[] aesGcmEncrypt(byte[] key, byte[] nonce, byte[] aad, byte[] plaintext)
        throws HelperCryptoException {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
            if (aad != null && aad.length > 0) {
                cipher.updateAAD(aad);
            }
            return cipher.doFinal(plaintext);
        } catch (GeneralSecurityException err) {
            throw new HelperCryptoException(500, "ENCRYPTION_FAILED", "AES-256-GCM encryption failed");
        }
    }

    private static byte[] aesGcmDecrypt(byte[] key, byte[] nonce, byte[] aad, byte[] ciphertextAndTag)
        throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
        if (aad != null && aad.length > 0) {
            cipher.updateAAD(aad);
        }
        return cipher.doFinal(ciphertextAndTag);
    }

    public static String headerIgnoreCase(Map<String, String> headers, String name) {
        if (headers == null || name == null) {
            return null;
        }
        String direct = headers.get(name);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
