package bili.dongsz.howtogo.export.tfg.entitlement;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Deterministic command normalization & UUID/root-command canonicalization matching TFG Online.
 */
public final class CommandNormalizer {

    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+");
    private static final Pattern RAW_UUID_HEX = Pattern.compile("^[0-9a-fA-F]{32}$");

    public record NormalizedCommand(String command, String root, List<String> args) {
    }

    private CommandNormalizer() {
    }

    /**
     * Strips leading '/', trims whitespace, and collapses internal whitespace runs to a single space.
     * Deliberately preserves {@code minecraft:} namespace prefixes and distinguishes explicit aliases.
     */
    public static NormalizedCommand normalize(String rawInput) {
        if (rawInput == null) {
            return new NormalizedCommand("", "", List.of());
        }
        String s = rawInput.trim();
        while (s.startsWith("/")) {
            s = s.substring(1).trim();
        }
        if (s.isEmpty()) {
            return new NormalizedCommand("", "", List.of());
        }
        String collapsed = WHITESPACE_RUN.matcher(s).replaceAll(" ");
        String[] parts = collapsed.split(" ");
        String root = parts[0].toLowerCase(Locale.ROOT);
        List<String> args = parts.length > 1
            ? List.copyOf(Arrays.asList(parts).subList(1, parts.length))
            : List.of();
        return new NormalizedCommand(collapsed, root, args);
    }

    /**
     * Normalizes a Minecraft UUID into lowercase dashed 8-4-4-4-12 canonical form.
     */
    public static String normalizeUuid(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("UUID cannot be null");
        }
        String hex = raw.trim().replace("-", "").toLowerCase(Locale.ROOT);
        if (!RAW_UUID_HEX.matcher(hex).matches()) {
            throw new IllegalArgumentException("Invalid Minecraft UUID: " + raw);
        }
        return hex.substring(0, 8)
            + "-" + hex.substring(8, 12)
            + "-" + hex.substring(12, 16)
            + "-" + hex.substring(16, 20)
            + "-" + hex.substring(20);
    }

    /**
     * Normalizes explicit root command literals (lowercase, deduplicated, preserving order).
     */
    public static List<String> normalizeRootCommands(Collection<String> commands) {
        if (commands == null || commands.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String cmd : commands) {
            if (cmd == null) {
                continue;
            }
            String cleaned = cmd.trim();
            while (cleaned.startsWith("/")) {
                cleaned = cleaned.substring(1).trim();
            }
            cleaned = cleaned.toLowerCase(Locale.ROOT);
            if (cleaned.isEmpty() || WHITESPACE_RUN.matcher(cleaned).find()) {
                continue;
            }
            seen.add(cleaned);
        }
        return List.copyOf(new ArrayList<>(seen));
    }
}
