package bili.dongsz.howtogo.sync;

import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

import java.util.ArrayList;
import java.util.List;

/**
 * Common/server configuration for server-to-client road network sync and the embedded pull-based
 * HTTP map export server (config/howtogo-common.toml, with optional TFG_HELPER_* env overrides).
 * Kept separate from RoadConfig so dedicated servers never load client-only classes.
 */
public final class RoadSyncConfig {

    public static final ForgeConfigSpec SPEC;

    private static final ForgeConfigSpec.BooleanValue SYNC_ENABLED;
    private static final ForgeConfigSpec.IntValue POLL_INTERVAL_SECONDS;
    private static final ForgeConfigSpec.IntValue UPLOAD_PERMISSION_LEVEL;
    private static final ForgeConfigSpec.IntValue MAX_NETWORK_BYTES;

    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_ENABLED;
    private static final ForgeConfigSpec.ConfigValue<String> WEB_EXPORT_BIND_ADDRESS;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_PORT;
    private static final ForgeConfigSpec.ConfigValue<String> WEB_EXPORT_AUTH_TOKEN;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_CACHE_TTL_SECONDS;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_SNAPSHOT_INTERVAL_SECONDS;
    private static final ForgeConfigSpec.ConfigValue<List<? extends String>> WEB_EXPORT_SNAPSHOT_DIMENSIONS;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_INCLUDE_LIVE_LOADED_CHUNKS;
    private static final ForgeConfigSpec.ConfigValue<List<? extends String>> WEB_EXPORT_DIMENSIONS;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_LANDSCAPE;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_ROADS;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_CREATE_RAILS;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_DIVISIONS;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_MAX_TILE_RADIUS_REGIONS;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_BOUNDS_ENABLED;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_BOUNDS_MIN_X;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_BOUNDS_MAX_X;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_BOUNDS_MIN_Z;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_BOUNDS_MAX_Z;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_ONLY_REGIONS_NEAR_ROADS;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_ROAD_TILE_PADDING_REGIONS;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_COMMAND_PERMISSION_LEVEL;
    private static final ForgeConfigSpec.ConfigValue<String> WEB_APP_URL;
    private static final ForgeConfigSpec.ConfigValue<String> CHAT_TRANSPORT_MODE;
    private static final ForgeConfigSpec.BooleanValue CHAT_BRIDGE_ENABLED;
    private static final ForgeConfigSpec.IntValue CHAT_BUFFER_SIZE;
    private static final ForgeConfigSpec.IntValue CHAT_OUTBOX_POLL_INTERVAL_SECONDS;
    private static final ForgeConfigSpec.BooleanValue CHAT_BRIDGE_SYSTEM_EVENTS;

    private static final ForgeConfigSpec.BooleanValue ENTITLEMENTS_ENABLED;
    private static final ForgeConfigSpec.IntValue SUDO_PERMISSION_LEVEL;
    private static final ForgeConfigSpec.BooleanValue ENTITLEMENTS_PUSH_DELTAS_ENABLED;
    private static final ForgeConfigSpec.IntValue ENTITLEMENT_SCRIPT_MAX_INSTRUCTIONS;
    private static final ForgeConfigSpec.IntValue ENTITLEMENT_SCRIPT_MAX_WALL_MS;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();

        builder.comment("Server-to-client road network synchronization settings.")
                .push("sync");

        SYNC_ENABLED = builder
                .comment("Whether this server syncs road networks from config/howtogo/server/ to connecting HowToGo clients.")
                .define("enabled", true);

        POLL_INTERVAL_SECONDS = builder
                .comment("How often (in seconds) the server checks config/howtogo/server/ for updated road files.")
                .defineInRange("poll_interval_seconds", 5, 1, 300);

        UPLOAD_PERMISSION_LEVEL = builder
                .comment("Minimum OP permission level required to upload road networks via /htg upload.")
                .defineInRange("upload_permission_level", 2, 1, 4);

        MAX_NETWORK_BYTES = builder
                .comment("Maximum uncompressed road network JSON size per dimension in bytes (default 8 MiB).")
                .defineInRange("max_network_bytes", 8 * 1024 * 1024, 65_536, 32 * 1024 * 1024);

        builder.pop();

        builder.comment("Embedded HTTP pull-API server serving TFGT v3 terrain, semi-vector Roadmaps, and Administration Maps (for Cloudflare Workers & web frontends).")
                .push("web_export");

        WEB_EXPORT_ENABLED = builder
                .comment("Whether to run the embedded HTTP map export server on startup (overridden by TFG_HELPER_ENABLED).")
                .define("enabled", false);

        WEB_EXPORT_BIND_ADDRESS = builder
                .comment("Bind address for the embedded HTTP server (overridden by TFG_HELPER_BIND).")
                .define("bind_address", "0.0.0.0");

        WEB_EXPORT_PORT = builder
                .comment("HTTP port exposed for Cloudflare Workers / web clients (overridden by TFG_HELPER_PORT).")
                .defineInRange("port", 8788, 1, 65535);

        WEB_EXPORT_AUTH_TOKEN = builder
                .comment("Optional Bearer secret required in 'Authorization: Bearer <token>' (overridden by TFG_HELPER_TOKEN).")
                .define("auth_token", "");

        WEB_EXPORT_CACHE_TTL_SECONDS = builder
                .comment("In-memory and disk snapshot cache TTL in seconds for TFGT v3 payloads (default 7200 = 2 hours).")
                .defineInRange("cache_ttl_seconds", 7200, 30, 86400);

        WEB_EXPORT_SNAPSHOT_INTERVAL_SECONDS = builder
                .comment("Interval in seconds between background TFGT v3 & JSON snapshot pre-bake passes (0 disables background passes; default 7200; overridden by TFG_HELPER_SNAPSHOT_INTERVAL_SECONDS).")
                .defineInRange("snapshot_interval_seconds", 7200, 0, 86400);

        WEB_EXPORT_SNAPSHOT_DIMENSIONS = builder
                .comment("Dimensions pre-baked during each background snapshot pass (e.g. [\"overworld\"], or [\"*\"] for all permitted dimensions).")
                .defineList("snapshot_dimensions",
                        List.of("overworld"),
                        element -> element instanceof String s && !s.isBlank());

        WEB_EXPORT_INCLUDE_LIVE_LOADED_CHUNKS = builder
                .comment("Overlay currently loaded in-memory server chunks on top of saved .mca region files when reading terrain.")
                .define("include_live_loaded_chunks", true);

        WEB_EXPORT_DIMENSIONS = builder
                .comment("Permitted dimensions to expose over HTTP. Empty ([]) exposes every loaded server dimension automatically.")
                .defineListAllowEmpty(List.of("dimensions"),
                        List::of,
                        element -> element instanceof String s && !s.isBlank());

        WEB_EXPORT_LANDSCAPE = builder
                .comment("Whether to expose 512x512 TFGT v3 terrain endpoints (/api/v1/regions...).")
                .define("export_landscape", true);

        WEB_EXPORT_ROADS = builder
                .comment("Whether to expose RoadMapSnapshot v3 JSON endpoints (/api/v1/roadmap, /api/v1/roads).")
                .define("export_roads", true);

        WEB_EXPORT_CREATE_RAILS = builder
                .comment("Whether to include Create / Steam 'n' Rails tracks and train stations from Create's server railway graph in /api/v1/roadmap when Create is installed.")
                .define("export_create_rails", true);

        WEB_EXPORT_DIVISIONS = builder
                .comment("Whether to expose Administration Map endpoints (/api/v1/admin-map, /api/v1/divisions) and include divisions in roadmap responses.")
                .define("export_divisions", true);

        WEB_EXPORT_MAX_TILE_RADIUS_REGIONS = builder
                .comment("Maximum region radius |rx|, |rz| from origin to serve (0 = unlimited).")
                .defineInRange("max_tile_radius_regions", 0, 0, 512);

        WEB_EXPORT_BOUNDS_ENABLED = builder
                .comment("If true, clip served TFGT pixels, roadmap segments/POIs, and administration divisions to [bounds_min_x..bounds_max_x, bounds_min_z..bounds_max_z].")
                .define("bounds_enabled", false);

        WEB_EXPORT_BOUNDS_MIN_X = builder
                .comment("Minimum world X block coordinate included when bounds_enabled = true.")
                .defineInRange("bounds_min_x", -2048, -30_000_000, 30_000_000);

        WEB_EXPORT_BOUNDS_MAX_X = builder
                .comment("Maximum world X block coordinate included when bounds_enabled = true.")
                .defineInRange("bounds_max_x", 2048, -30_000_000, 30_000_000);

        WEB_EXPORT_BOUNDS_MIN_Z = builder
                .comment("Minimum world Z block coordinate included when bounds_enabled = true.")
                .defineInRange("bounds_min_z", -2048, -30_000_000, 30_000_000);

        WEB_EXPORT_BOUNDS_MAX_Z = builder
                .comment("Maximum world Z block coordinate included when bounds_enabled = true.")
                .defineInRange("bounds_max_z", 2048, -30_000_000, 30_000_000);

        WEB_EXPORT_ONLY_REGIONS_NEAR_ROADS = builder
                .comment("If true, only expose terrain regions that contain (or lie within road_tile_padding_regions of) drawn HowToGo roads/POIs/divisions.")
                .define("only_regions_near_roads", false);

        WEB_EXPORT_ROAD_TILE_PADDING_REGIONS = builder
                .comment("Number of extra 512x512 regions around roads/POIs/divisions to expose when only_regions_near_roads = true.")
                .defineInRange("road_tile_padding_regions", 1, 0, 16);

        WEB_EXPORT_COMMAND_PERMISSION_LEVEL = builder
                .comment("Minimum OP permission level required to run /htgexport and /tfghelper.")
                .defineInRange("command_permission_level", 2, 0, 4);

        WEB_APP_URL = builder
                .comment("Optional base URL of the TFG Online web app for legacy outbound push/verify mode, e.g. \"https://tfg-online.joe-univer.se\" (no trailing slash; blank or pull transport mode disables all outbound HTTP requests; overridden by TFG_HELPER_WEB_URL or TFG_ONLINE_URL).")
                .define("web_app_url", "");

        CHAT_TRANSPORT_MODE = builder
                .comment("Transport mode for TFG Online live chat and /ign-verify: \"pull\" (default, single-port zero-outbound Protocol v2), \"push\" (legacy outbound), or \"hybrid\" (overridden by TFG_HELPER_TRANSPORT_MODE).")
                .define("chat_transport_mode", "pull");

        CHAT_BRIDGE_ENABLED = builder
                .comment("Whether to enable two-way live server chat bridging (in-game chat pull buffer and inbound web chat broadcast; overridden by TFG_HELPER_CHAT_BRIDGE_ENABLED).")
                .define("chat_bridge_enabled", true);

        CHAT_BUFFER_SIZE = builder
                .comment("Maximum number of Minecraft chat/system events retained in RAM and persisted to <world>/tfgonline-cache/chat-events.jsonl for GET /api/v1/chat/events (default 4096; overridden by TFG_HELPER_CHAT_BUFFER_SIZE).")
                .defineInRange("chat_buffer_size", 4096, 16, 65536);

        CHAT_OUTBOX_POLL_INTERVAL_SECONDS = builder
                .comment("Legacy fallback polling interval in seconds for /api/v1/server/chat/outbox when chat_transport_mode is \"push\" or \"hybrid\" and web_app_url is set (ignored in default \"pull\" mode; 0 disables polling; overridden by TFG_HELPER_CHAT_OUTBOX_POLL_SECONDS).")
                .defineInRange("chat_outbox_poll_interval_seconds", 5, 0, 300);

        CHAT_BRIDGE_SYSTEM_EVENTS = builder
                .comment("Whether to include player join, leave, and death system events in the TFG Online chat stream in addition to player chat (overridden by TFG_HELPER_CHAT_BRIDGE_SYSTEM_EVENTS).")
                .define("chat_bridge_system_events", true);

        builder.pop();

        builder.comment("TFG Online Entitlement System & consolidated /sudo command settings.")
                .push("entitlements");

        ENTITLEMENTS_ENABLED = builder
                .comment("Whether the Entitlement System and Protocol v3 encrypted endpoints are enabled (overridden by TFG_HELPER_ENTITLEMENTS_ENABLED).")
                .define("enabled", true);

        SUDO_PERMISSION_LEVEL = builder
                .comment("Minimum OP permission level required to run /sudo <command> (overridden by TFG_HELPER_SUDO_PERMISSION_LEVEL).")
                .defineInRange("sudo_permission_level", 3, 0, 4);

        ENTITLEMENTS_PUSH_DELTAS_ENABLED = builder
                .comment("Whether to immediately push committed entitlement deltas to web_app_url/api/v1/server/entitlements/deltas (overridden by TFG_HELPER_ENTITLEMENTS_PUSH_ENABLED).")
                .define("push_deltas_enabled", true);

        ENTITLEMENT_SCRIPT_MAX_INSTRUCTIONS = builder
                .comment("Maximum Rhino instruction budget per entitlement script invocation.")
                .defineInRange("script_max_instructions", 500_000, 1_000, 5_000_000);

        ENTITLEMENT_SCRIPT_MAX_WALL_MS = builder
                .comment("Maximum wall-clock milliseconds per entitlement script invocation.")
                .defineInRange("script_max_wall_ms", 100, 5, 1000);

        builder.pop();
        SPEC = builder.build();
    }

    private RoadSyncConfig() {
    }

    public static void register(FMLJavaModLoadingContext context) {
        context.registerConfig(ModConfig.Type.COMMON, SPEC);
    }

    public static boolean enabled() {
        return !SPEC.isLoaded() || SYNC_ENABLED.get();
    }

    public static int pollIntervalSeconds() {
        return SPEC.isLoaded() ? POLL_INTERVAL_SECONDS.get() : 5;
    }

    public static int uploadPermissionLevel() {
        return SPEC.isLoaded() ? UPLOAD_PERMISSION_LEVEL.get() : 2;
    }

    public static int maxNetworkBytes() {
        return SPEC.isLoaded() ? MAX_NETWORK_BYTES.get() : 8 * 1024 * 1024;
    }

    public static boolean webExportEnabled() {
        String envEnabled = System.getenv("TFG_HELPER_ENABLED");
        if (envEnabled != null && !envEnabled.isBlank()) {
            return Boolean.parseBoolean(envEnabled.trim());
        }
        String envPort = System.getenv("TFG_HELPER_PORT");
        String envToken = System.getenv("TFG_HELPER_TOKEN");
        if ((envPort != null && !envPort.isBlank()) || (envToken != null && !envToken.isBlank())) {
            return true;
        }
        return SPEC.isLoaded() && WEB_EXPORT_ENABLED.get();
    }

    public static String webExportBindAddress() {
        String envBind = System.getenv("TFG_HELPER_BIND");
        if (envBind != null && !envBind.isBlank()) {
            return envBind.trim();
        }
        String value = SPEC.isLoaded() ? WEB_EXPORT_BIND_ADDRESS.get() : "0.0.0.0";
        return value == null || value.isBlank() ? "0.0.0.0" : value.trim();
    }

    public static int webExportPort() {
        String envPort = System.getenv("TFG_HELPER_PORT");
        if (envPort != null && !envPort.isBlank()) {
            try {
                int parsed = Integer.parseInt(envPort.trim());
                if (parsed >= 1 && parsed <= 65535) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return SPEC.isLoaded() ? WEB_EXPORT_PORT.get() : 8788;
    }

    public static String webExportAuthToken() {
        String envToken = System.getenv("TFG_HELPER_TOKEN");
        if (envToken != null && !envToken.isBlank()) {
            return envToken.trim();
        }
        String value = SPEC.isLoaded() ? WEB_EXPORT_AUTH_TOKEN.get() : "";
        return value == null ? "" : value.trim();
    }

    public static int webExportCacheTtlSeconds() {
        return SPEC.isLoaded() ? WEB_EXPORT_CACHE_TTL_SECONDS.get() : 7200;
    }

    public static int webExportSnapshotIntervalSeconds() {
        String envInterval = System.getenv("TFG_HELPER_SNAPSHOT_INTERVAL_SECONDS");
        if (envInterval != null && !envInterval.isBlank()) {
            try {
                int parsed = Integer.parseInt(envInterval.trim());
                if (parsed >= 0 && parsed <= 86400) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return SPEC.isLoaded() ? WEB_EXPORT_SNAPSHOT_INTERVAL_SECONDS.get() : 7200;
    }

    public static List<String> webExportSnapshotDimensions() {
        if (!SPEC.isLoaded()) {
            return List.of("overworld");
        }
        List<? extends String> raw = WEB_EXPORT_SNAPSHOT_DIMENSIONS.get();
        List<String> out = new ArrayList<>();
        if (raw != null) {
            for (String s : raw) {
                if (s != null && !s.isBlank()) {
                    out.add(s.trim());
                }
            }
        }
        return out.isEmpty() ? List.of("overworld") : out;
    }

    public static boolean webExportIncludeLiveLoadedChunks() {
        return !SPEC.isLoaded() || WEB_EXPORT_INCLUDE_LIVE_LOADED_CHUNKS.get();
    }

    public static List<String> webExportDimensions() {
        if (!SPEC.isLoaded()) {
            return List.of();
        }
        return List.copyOf(WEB_EXPORT_DIMENSIONS.get());
    }

    public static boolean webExportLandscape() {
        return !SPEC.isLoaded() || WEB_EXPORT_LANDSCAPE.get();
    }

    public static boolean webExportRoads() {
        return !SPEC.isLoaded() || WEB_EXPORT_ROADS.get();
    }

    public static boolean webExportCreateRails() {
        return !SPEC.isLoaded() || WEB_EXPORT_CREATE_RAILS.get();
    }

    public static boolean webExportDivisions() {
        return !SPEC.isLoaded() || WEB_EXPORT_DIVISIONS.get();
    }

    public static int webExportMaxTileRadiusRegions() {
        return SPEC.isLoaded() ? WEB_EXPORT_MAX_TILE_RADIUS_REGIONS.get() : 0;
    }

    public static boolean webExportBoundsEnabled() {
        return SPEC.isLoaded() && WEB_EXPORT_BOUNDS_ENABLED.get();
    }

    public static int webExportBoundsMinX() {
        return SPEC.isLoaded() ? WEB_EXPORT_BOUNDS_MIN_X.get() : -2048;
    }

    public static int webExportBoundsMaxX() {
        return SPEC.isLoaded() ? WEB_EXPORT_BOUNDS_MAX_X.get() : 2048;
    }

    public static int webExportBoundsMinZ() {
        return SPEC.isLoaded() ? WEB_EXPORT_BOUNDS_MIN_Z.get() : -2048;
    }

    public static int webExportBoundsMaxZ() {
        return SPEC.isLoaded() ? WEB_EXPORT_BOUNDS_MAX_Z.get() : 2048;
    }

    public static boolean webExportOnlyRegionsNearRoads() {
        return SPEC.isLoaded() && WEB_EXPORT_ONLY_REGIONS_NEAR_ROADS.get();
    }

    public static int webExportRoadTilePaddingRegions() {
        return SPEC.isLoaded() ? WEB_EXPORT_ROAD_TILE_PADDING_REGIONS.get() : 1;
    }

    public static int webExportCommandPermissionLevel() {
        return SPEC.isLoaded() ? WEB_EXPORT_COMMAND_PERMISSION_LEVEL.get() : 2;
    }

    public static String webAppUrl() {
        String envUrl = System.getenv("TFG_HELPER_WEB_URL");
        if (envUrl == null || envUrl.isBlank()) {
            envUrl = System.getenv("TFG_ONLINE_URL");
        }
        String raw = (envUrl != null && !envUrl.isBlank())
                ? envUrl
                : (SPEC.isLoaded() ? WEB_APP_URL.get() : "");
        return normalizeBaseUrl(raw);
    }

    public static String chatTransportMode() {
        String envMode = System.getenv("TFG_HELPER_TRANSPORT_MODE");
        if (envMode == null || envMode.isBlank()) {
            envMode = System.getenv("TFG_HELPER_CHAT_TRANSPORT_MODE");
        }
        String raw = (envMode != null && !envMode.isBlank())
                ? envMode
                : (SPEC.isLoaded() ? CHAT_TRANSPORT_MODE.get() : "pull");
        if (raw == null) {
            return "pull";
        }
        String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if ("push".equals(normalized) || "hybrid".equals(normalized) || "pull".equals(normalized)) {
            return normalized;
        }
        return "pull";
    }

    /**
     * Returns {@code true} only when legacy outbound HTTP push/poll/verify is explicitly enabled
     * via non-pull {@link #chatTransportMode()} AND a non-blank {@link #webAppUrl()}.
     */
    public static boolean isOutboundPushEnabled() {
        return !webAppUrl().isBlank() && !"pull".equals(chatTransportMode());
    }

    public static boolean chatBridgeEnabled() {
        String envVal = System.getenv("TFG_HELPER_CHAT_BRIDGE_ENABLED");
        if (envVal != null && !envVal.isBlank()) {
            return Boolean.parseBoolean(envVal.trim());
        }
        return !SPEC.isLoaded() || CHAT_BRIDGE_ENABLED.get();
    }

    public static int chatBufferSize() {
        String envVal = System.getenv("TFG_HELPER_CHAT_BUFFER_SIZE");
        if (envVal != null && !envVal.isBlank()) {
            try {
                int parsed = Integer.parseInt(envVal.trim());
                if (parsed >= 16 && parsed <= 65536) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return SPEC.isLoaded() ? CHAT_BUFFER_SIZE.get() : 4096;
    }

    public static int chatOutboxPollIntervalSeconds() {
        String envVal = System.getenv("TFG_HELPER_CHAT_OUTBOX_POLL_SECONDS");
        if (envVal != null && !envVal.isBlank()) {
            try {
                int parsed = Integer.parseInt(envVal.trim());
                if (parsed >= 0 && parsed <= 300) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return SPEC.isLoaded() ? CHAT_OUTBOX_POLL_INTERVAL_SECONDS.get() : 5;
    }

    public static boolean chatBridgeSystemEvents() {
        String envVal = System.getenv("TFG_HELPER_CHAT_BRIDGE_SYSTEM_EVENTS");
        if (envVal != null && !envVal.isBlank()) {
            return Boolean.parseBoolean(envVal.trim());
        }
        return !SPEC.isLoaded() || CHAT_BRIDGE_SYSTEM_EVENTS.get();
    }

    public static boolean entitlementsEnabled() {
        String envVal = System.getenv("TFG_HELPER_ENTITLEMENTS_ENABLED");
        if (envVal != null && !envVal.isBlank()) {
            return Boolean.parseBoolean(envVal.trim());
        }
        return !SPEC.isLoaded() || ENTITLEMENTS_ENABLED.get();
    }

    public static int sudoPermissionLevel() {
        String envVal = System.getenv("TFG_HELPER_SUDO_PERMISSION_LEVEL");
        if (envVal != null && !envVal.isBlank()) {
            try {
                int parsed = Integer.parseInt(envVal.trim());
                if (parsed >= 0 && parsed <= 4) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return SPEC.isLoaded() ? SUDO_PERMISSION_LEVEL.get() : 3;
    }

    public static boolean entitlementsPushEnabled() {
        String envVal = System.getenv("TFG_HELPER_ENTITLEMENTS_PUSH_ENABLED");
        if (envVal != null && !envVal.isBlank()) {
            return Boolean.parseBoolean(envVal.trim());
        }
        return !SPEC.isLoaded() || ENTITLEMENTS_PUSH_DELTAS_ENABLED.get();
    }

    public static int entitlementScriptMaxInstructions() {
        return SPEC.isLoaded() ? ENTITLEMENT_SCRIPT_MAX_INSTRUCTIONS.get() : 500_000;
    }

    public static int entitlementScriptMaxWallMs() {
        return SPEC.isLoaded() ? ENTITLEMENT_SCRIPT_MAX_WALL_MS.get() : 100;
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        return trimmed;
    }
}
