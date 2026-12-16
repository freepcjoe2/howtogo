package bili.dongsz.howtogo.export.tfg.entitlement;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Evaluates declarative entitlement conditions (logical AND) using the transactional diff buffer.
 */
public final class EntitlementConditionEvaluator {

    private static final String COOLDOWN_KEY = "_tfg_cooldown_last_ms";
    private static final String SLIDING_WINDOW_KEY = "_tfg_window_timestamps";

    public record ConditionOutcome(boolean ok, String failureReason) {
        public static ConditionOutcome pass() {
            return new ConditionOutcome(true, null);
        }

        public static ConditionOutcome fail(String reason) {
            return new ConditionOutcome(false, reason);
        }
    }

    private EntitlementConditionEvaluator() {
    }

    public static ConditionOutcome evaluateAll(
        List<EntitlementModels.EntitlementCondition> conditions,
        EntitlementModels.ExecutionContext ctx,
        EntitlementModels.TransactionalDiffBuffer buffer
    ) {
        if (conditions == null || conditions.isEmpty()) {
            return ConditionOutcome.pass();
        }
        for (EntitlementModels.EntitlementCondition cond : conditions) {
            ConditionOutcome single = evaluateOne(cond, ctx, buffer);
            if (!single.ok()) {
                return single;
            }
        }
        return ConditionOutcome.pass();
    }

    private static ConditionOutcome evaluateOne(
        EntitlementModels.EntitlementCondition cond,
        EntitlementModels.ExecutionContext ctx,
        EntitlementModels.TransactionalDiffBuffer buffer
    ) {
        if (cond == null || cond.type() == null) {
            return ConditionOutcome.fail("Malformed condition");
        }
        return switch (cond.type()) {
            case "regex" -> evalRegex(cond, ctx);
            case "exact" -> evalExact(cond, ctx);
            case "arg_count" -> evalArgCount(cond, ctx);
            case "world_time" -> evalWorldTime(cond, ctx);
            case "weather" -> evalWeather(cond, ctx);
            case "dimension" -> evalDimension(cond, ctx);
            case "player_tags" -> evalPlayerTags(cond, ctx);
            case "cooldown" -> evalCooldown(cond, ctx, buffer);
            case "sliding_window" -> evalSlidingWindow(cond, ctx, buffer);
            default -> ConditionOutcome.fail("Unsupported condition type: " + cond.type());
        };
    }

    private static ConditionOutcome evalRegex(
        EntitlementModels.EntitlementCondition cond,
        EntitlementModels.ExecutionContext ctx
    ) {
        if (cond.pattern() == null || cond.pattern().isEmpty()) {
            return ConditionOutcome.fail("Regex condition missing pattern");
        }
        int flags = 0;
        if (cond.flags() != null) {
            for (int i = 0; i < cond.flags().length(); i++) {
                char c = cond.flags().charAt(i);
                switch (c) {
                    case 'i' -> flags |= Pattern.CASE_INSENSITIVE;
                    case 'm' -> flags |= Pattern.MULTILINE;
                    case 's' -> flags |= Pattern.DOTALL;
                    case 'u' -> flags |= Pattern.UNICODE_CASE;
                    default -> {
                    }
                }
            }
        }
        try {
            Pattern pattern = Pattern.compile(cond.pattern(), flags);
            if (!pattern.matcher(ctx.command()).find()) {
                return ConditionOutcome.fail("Command did not match regex /" + cond.pattern() + "/");
            }
            return ConditionOutcome.pass();
        } catch (PatternSyntaxException err) {
            return ConditionOutcome.fail("Invalid regex pattern: " + err.getDescription());
        }
    }

    private static ConditionOutcome evalExact(
        EntitlementModels.EntitlementCondition cond,
        EntitlementModels.ExecutionContext ctx
    ) {
        List<String> allowed = cond.commands();
        if (allowed == null || allowed.isEmpty()) {
            return ConditionOutcome.fail("Exact condition has no allowed commands");
        }
        for (String candidate : allowed) {
            String normalized = CommandNormalizer.normalize(candidate).command();
            if (normalized.equals(ctx.command())) {
                return ConditionOutcome.pass();
            }
        }
        return ConditionOutcome.fail("Command '" + ctx.command() + "' not in exact allowed list");
    }

    private static ConditionOutcome evalArgCount(
        EntitlementModels.EntitlementCondition cond,
        EntitlementModels.ExecutionContext ctx
    ) {
        int count = ctx.args().size();
        if (cond.min() != null && count < cond.min()) {
            return ConditionOutcome.fail("Argument count " + count + " < min " + cond.min());
        }
        if (cond.max() != null && count > cond.max()) {
            return ConditionOutcome.fail("Argument count " + count + " > max " + cond.max());
        }
        return ConditionOutcome.pass();
    }

    private static ConditionOutcome evalWorldTime(
        EntitlementModels.EntitlementCondition cond,
        EntitlementModels.ExecutionContext ctx
    ) {
        String mode = cond.mode() == null ? "" : cond.mode().toLowerCase(Locale.ROOT);
        EntitlementModels.WorldSnapshot world = ctx.world();
        return switch (mode) {
            case "day" -> world.isDay()
                ? ConditionOutcome.pass()
                : ConditionOutcome.fail("World time is not day");
            case "night" -> world.isNight()
                ? ConditionOutcome.pass()
                : ConditionOutcome.fail("World time is not night");
            case "range" -> {
                int[] range = cond.range();
                if (range == null || range.length < 2) {
                    yield ConditionOutcome.fail("World time range missing bounds");
                }
                long tod = Math.floorMod(world.dayTime(), 24_000L);
                int start = range[0];
                int end = range[1];
                boolean inWindow = start <= end
                    ? (tod >= start && tod <= end)
                    : (tod >= start || tod <= end);
                yield inWindow
                    ? ConditionOutcome.pass()
                    : ConditionOutcome.fail("World time " + tod + " outside [" + start + ".." + end + "]");
            }
            default -> ConditionOutcome.fail("Invalid world_time mode: " + cond.mode());
        };
    }

    private static ConditionOutcome evalWeather(
        EntitlementModels.EntitlementCondition cond,
        EntitlementModels.ExecutionContext ctx
    ) {
        String allowed = cond.allowed() == null ? "" : cond.allowed().toLowerCase(Locale.ROOT);
        EntitlementModels.WorldSnapshot w = ctx.world();
        return switch (allowed) {
            case "clear" -> (!w.isRaining() && !w.isThundering())
                ? ConditionOutcome.pass()
                : ConditionOutcome.fail("Weather is not clear");
            case "rain" -> w.isRaining()
                ? ConditionOutcome.pass()
                : ConditionOutcome.fail("Weather is not raining");
            case "thunder" -> w.isThundering()
                ? ConditionOutcome.pass()
                : ConditionOutcome.fail("Weather is not thundering");
            default -> ConditionOutcome.fail("Invalid weather constraint: " + cond.allowed());
        };
    }

    private static ConditionOutcome evalDimension(
        EntitlementModels.EntitlementCondition cond,
        EntitlementModels.ExecutionContext ctx
    ) {
        List<String> dims = cond.dimensions();
        if (dims == null || dims.isEmpty()) {
            return ConditionOutcome.fail("Dimension condition has no dimensions");
        }
        String playerDim = ctx.player().dimension();
        for (String d : dims) {
            if (d != null && d.trim().equals(playerDim)) {
                return ConditionOutcome.pass();
            }
        }
        return ConditionOutcome.fail("Dimension '" + playerDim + "' not permitted");
    }

    private static ConditionOutcome evalPlayerTags(
        EntitlementModels.EntitlementCondition cond,
        EntitlementModels.ExecutionContext ctx
    ) {
        Set<String> tags = new HashSet<>(ctx.player().tags());
        if (cond.requiredAll() != null) {
            for (String req : cond.requiredAll()) {
                if (req != null && !req.isBlank() && !tags.contains(req.trim())) {
                    return ConditionOutcome.fail("Missing required player tag: " + req);
                }
            }
        }
        if (cond.requiredAny() != null && !cond.requiredAny().isEmpty()) {
            boolean matched = false;
            for (String req : cond.requiredAny()) {
                if (req != null && !req.isBlank() && tags.contains(req.trim())) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return ConditionOutcome.fail("Player lacks any required tag");
            }
        }
        return ConditionOutcome.pass();
    }

    private static ConditionOutcome evalCooldown(
        EntitlementModels.EntitlementCondition cond,
        EntitlementModels.ExecutionContext ctx,
        EntitlementModels.TransactionalDiffBuffer buffer
    ) {
        int seconds = cond.seconds() != null ? cond.seconds() : 0;
        if (seconds <= 0) {
            return ConditionOutcome.pass();
        }
        long cooldownMs = seconds * 1000L;
        Object raw = buffer.getCustomData(COOLDOWN_KEY);
        if (raw instanceof Number n) {
            long lastMs = n.longValue();
            long elapsed = ctx.nowUtcMs() - lastMs;
            if (elapsed < cooldownMs) {
                long remainingSec = (long) Math.ceil((cooldownMs - elapsed) / 1000.0);
                return ConditionOutcome.fail("Cooldown active (" + remainingSec + "s remaining)");
            }
        }
        buffer.setCustomData(COOLDOWN_KEY, ctx.nowUtcMs());
        buffer.recordCooldownState("lastUsedAtMs", ctx.nowUtcMs());
        return ConditionOutcome.pass();
    }

    private static ConditionOutcome evalSlidingWindow(
        EntitlementModels.EntitlementCondition cond,
        EntitlementModels.ExecutionContext ctx,
        EntitlementModels.TransactionalDiffBuffer buffer
    ) {
        int limit = cond.limit() != null ? cond.limit() : 1;
        int windowSec = cond.windowSeconds() != null ? cond.windowSeconds() : 60;
        long cutoff = ctx.nowUtcMs() - (windowSec * 1000L);

        List<Long> recent = new ArrayList<>();
        Object raw = buffer.getCustomData(SLIDING_WINDOW_KEY);
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Number n) {
                    long ts = n.longValue();
                    if (ts > cutoff) {
                        recent.add(ts);
                    }
                }
            }
        }
        if (recent.size() >= limit) {
            return ConditionOutcome.fail("Sliding window limit reached (" + limit + " / " + windowSec + "s)");
        }
        recent.add(ctx.nowUtcMs());
        buffer.setCustomData(SLIDING_WINDOW_KEY, recent);
        buffer.recordCooldownState("usageTimestamps", recent);
        return ConditionOutcome.pass();
    }
}
