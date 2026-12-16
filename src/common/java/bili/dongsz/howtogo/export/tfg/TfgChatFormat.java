package bili.dongsz.howtogo.export.tfg;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Pure-Java sanitization, hover tooltip, and verification-code formatting helpers
 * shared between the TFG Online HTTP client, embedded server, and Forge chat bridge.
 */
public final class TfgChatFormat {

    public static final String SENT_VIA_LINE = "Sent via TFG Online";
    public static final int MAX_INGEST_CONTENT_LENGTH = 512;
    public static final int MAX_SENDER_IGN_LENGTH = 32;

    private static final Pattern SECTION_CODE_PATTERN = Pattern.compile("\u00a7[0-9a-fk-orxA-FK-ORX]");
    private static final Pattern LINE_BREAK_PATTERN = Pattern.compile("[\\r\\n\\t]+");
    private static final Pattern CONTROL_CHAR_PATTERN = Pattern.compile("[\\u0000-\\u001f\\u007f]");
    private static final Pattern MULTI_SPACE_PATTERN = Pattern.compile("\\s+");
    private static final Pattern VERIFY_WORD_PATTERN = Pattern.compile("^[a-z]{2,20}$");

    private TfgChatFormat() {
    }

    /**
     * Strips Minecraft {@code §} formatting sequences and control characters so text is
     * single-line plain literal text safe for both Minecraft {@code Component.literal} and web UI.
     */
    public static String sanitizeChatContent(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String cleaned = SECTION_CODE_PATTERN.matcher(raw).replaceAll("");
        cleaned = cleaned.replace("\u00a7", "");
        cleaned = LINE_BREAK_PATTERN.matcher(cleaned).replaceAll(" ");
        cleaned = CONTROL_CHAR_PATTERN.matcher(cleaned).replaceAll("");
        cleaned = MULTI_SPACE_PATTERN.matcher(cleaned).replaceAll(" ");
        return cleaned.trim();
    }

    /**
     * Sanitizes a player IGN or sender label, capping to {@link #MAX_SENDER_IGN_LENGTH} chars.
     */
    public static String sanitizeIgn(String raw) {
        String cleaned = sanitizeChatContent(raw);
        if (cleaned.length() > MAX_SENDER_IGN_LENGTH) {
            return cleaned.substring(0, MAX_SENDER_IGN_LENGTH);
        }
        return cleaned;
    }

    /**
     * Sanitizes and caps outbound chat content to {@link #MAX_INGEST_CONTENT_LENGTH} chars.
     */
    public static String sanitizeIngestContent(String raw) {
        String cleaned = sanitizeChatContent(raw);
        if (cleaned.length() > MAX_INGEST_CONTENT_LENGTH) {
            return cleaned.substring(0, MAX_INGEST_CONTENT_LENGTH);
        }
        return cleaned;
    }

    /**
     * Formats a command-broadcast chat message (such as console {@code /say} or {@code /me})
     * into plain single-line text capped to {@link #MAX_INGEST_CONTENT_LENGTH} chars.
     */
    public static String formatBroadcastCommandChat(String senderName, String rawMessage, boolean isEmote) {
        String message = sanitizeIngestContent(rawMessage);
        if (message.isEmpty()) {
            return "";
        }
        String sender = sanitizeIgn(senderName);
        if (sender.isEmpty()) {
            sender = "Server";
        }
        String formatted = isEmote ? ("* " + sender + " " + message) : ("[" + sender + "] " + message);
        if (formatted.length() > MAX_INGEST_CONTENT_LENGTH) {
            return formatted.substring(0, MAX_INGEST_CONTENT_LENGTH);
        }
        return formatted;
    }

    /**
     * Builds the exact 3-line hover tooltip lines for a TFG Online web chat sender:
     * <ol>
     *   <li>{@code [IGN]}</li>
     *   <li>{@code [JoeAuth Account Name] ([email])} (or {@code [JoeAuth Account Name]} when email is empty)</li>
     *   <li>{@code Sent via TFG Online}</li>
     * </ol>
     */
    public static String[] buildHoverLines(String senderIgn, String senderDisplayName, String senderEmail) {
        String ign = sanitizeIgn(senderIgn);
        String displayName = sanitizeChatContent(senderDisplayName);
        if (displayName.isEmpty()) {
            displayName = ign;
        }
        String email = sanitizeChatContent(senderEmail);
        String accountLine = email.isEmpty() ? displayName : (displayName + " (" + email + ")");
        return new String[]{ign, accountLine, SENT_VIA_LINE};
    }

    /**
     * Normalizes a player-entered {@code /ign-verify} code by trimming, lowercasing,
     * and collapsing consecutive whitespace into single spaces.
     */
    public static String normalizeVerificationCode(String raw) {
        if (raw == null) {
            return "";
        }
        return MULTI_SPACE_PATTERN.matcher(raw.trim().toLowerCase(Locale.ROOT)).replaceAll(" ");
    }

    /**
     * Returns {@code true} iff {@code raw} normalizes to a valid 3-word verification phrase.
     */
    public static boolean isValidThreeWordCode(String raw) {
        String normalized = normalizeVerificationCode(raw);
        if (normalized.isEmpty()) {
            return false;
        }
        String[] parts = normalized.split(" ");
        if (parts.length != 3) {
            return false;
        }
        for (String part : parts) {
            if (!VERIFY_WORD_PATTERN.matcher(part).matches()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Maps a TFG Online {@code /api/v1/server/ign-verify} error result to a clear player-facing message.
     */
    public static String formatIgnVerifyError(TfgOnlineClient.IgnVerifyResult result) {
        if (result == null || result.networkError()) {
            return "Verification service is temporarily unavailable. Please try again later.";
        }
        String code = result.errorCode() != null ? result.errorCode() : "";
        String serverMsg = sanitizeChatContent(result.errorMessage());

        return switch (result.httpStatus()) {
            case 400 -> "Invalid verification code. Usage: /ign-verify <word1> <word2> <word3>";
            case 403 -> !serverMsg.isEmpty()
                ? serverMsg
                : "This verification code belongs to a different bound IGN on TFG Online.";
            case 404 -> "Verification code is invalid or has already been used.";
            case 409 -> !serverMsg.isEmpty()
                ? serverMsg
                : "This Minecraft username is already verified by another TFG Online account.";
            case 410 -> "Verification code has expired. Generate a new code on your TFG Online /profile page.";
            case 401, 503 -> "Verification service is temporarily unavailable. Please try again later.";
            default -> {
                if ("INVALID_CODE_FORMAT".equals(code) || "VALIDATION_ERROR".equals(code)) {
                    yield "Invalid verification code. Usage: /ign-verify <word1> <word2> <word3>";
                }
                if ("IGN_MISMATCH".equals(code) && !serverMsg.isEmpty()) {
                    yield serverMsg;
                }
                if ("CODE_NOT_FOUND".equals(code)) {
                    yield "Verification code is invalid or has already been used.";
                }
                if ("IGN_ALREADY_VERIFIED".equals(code) && !serverMsg.isEmpty()) {
                    yield serverMsg;
                }
                if ("CODE_EXPIRED".equals(code)) {
                    yield "Verification code has expired. Generate a new code on your TFG Online /profile page.";
                }
                yield "Verification service is temporarily unavailable. Please try again later.";
            }
        };
    }
}
