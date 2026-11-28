package bili.dongsz.howtogo.sync;

import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

import java.util.List;

/**
 * Common/server configuration for server-to-client road network sync and HTTPS website export
 * (config/howtogo-common.toml). Kept separate from RoadConfig so dedicated servers never load
 * client-only classes.
 */
public final class RoadSyncConfig {

    public static final ForgeConfigSpec SPEC;

    private static final ForgeConfigSpec.BooleanValue SYNC_ENABLED;
    private static final ForgeConfigSpec.IntValue POLL_INTERVAL_SECONDS;
    private static final ForgeConfigSpec.IntValue UPLOAD_PERMISSION_LEVEL;
    private static final ForgeConfigSpec.IntValue MAX_NETWORK_BYTES;

    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_ENABLED;
    private static final ForgeConfigSpec.ConfigValue<String> WEB_EXPORT_ENDPOINT_URL;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_ALLOW_INSECURE_HTTP;
    private static final ForgeConfigSpec.ConfigValue<String> WEB_EXPORT_AUTH_TOKEN;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_INTERVAL_MINUTES;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_STARTUP_DELAY_SECONDS;
    private static final ForgeConfigSpec.ConfigValue<List<? extends String>> WEB_EXPORT_DIMENSIONS;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_LANDSCAPE;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_ROADS;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_DIVISIONS;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_MAX_TILE_RADIUS_REGIONS;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_BOUNDS_ENABLED;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_BOUNDS_MIN_X;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_BOUNDS_MAX_X;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_BOUNDS_MIN_Z;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_BOUNDS_MAX_Z;
    private static final ForgeConfigSpec.BooleanValue WEB_EXPORT_ONLY_REGIONS_NEAR_ROADS;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_ROAD_TILE_PADDING_REGIONS;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_REQUEST_TIMEOUT_SECONDS;
    private static final ForgeConfigSpec.IntValue WEB_EXPORT_COMMAND_PERMISSION_LEVEL;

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

        builder.comment("Scheduled HTTPS push of landscape region PNG tiles and road networks to an external website (e.g., Cloudflare Worker + D1).")
                .push("web_export");

        WEB_EXPORT_ENABLED = builder
                .comment("Whether the server periodically exports landscape tiles and road networks over HTTPS.")
                .define("enabled", false);

        WEB_EXPORT_ENDPOINT_URL = builder
                .comment("Base HTTPS endpoint URL (for example: https://example.com/api/howtogo). Trailing slashes are trimmed.")
                .define("endpoint_url", "");

        WEB_EXPORT_ALLOW_INSECURE_HTTP = builder
                .comment("Allow plain http:// endpoint URLs for local testing only. Keep false in production.")
                .define("allow_insecure_http", false);

        WEB_EXPORT_AUTH_TOKEN = builder
                .comment("Bearer token sent in the Authorization header (Authorization: Bearer <token>).")
                .define("auth_token", "");

        WEB_EXPORT_INTERVAL_MINUTES = builder
                .comment("How often (in minutes) incremental exports run. Default 120 (every 2 hours).")
                .defineInRange("interval_minutes", 120, 1, 10_080);

        WEB_EXPORT_STARTUP_DELAY_SECONDS = builder
                .comment("Delay after server start (in seconds) before the first scheduled export runs.")
                .defineInRange("startup_delay_seconds", 60, 0, 3600);

        WEB_EXPORT_DIMENSIONS = builder
                .comment("Dimensions to export. Empty ([]) exports every loaded server dimension automatically (including TerraFirmaCraft/Beneath/Ad Astra).")
                .defineListAllowEmpty(List.of("dimensions"),
                        List::of,
                        element -> element instanceof String s && !s.isBlank());

        WEB_EXPORT_LANDSCAPE = builder
                .comment("Whether to render and upload 512x512 landscape PNG tiles from world .mca region files.")
                .define("export_landscape", true);

        WEB_EXPORT_ROADS = builder
                .comment("Whether to upload RoadMapSnapshot JSON road networks from config/howtogo/server/.")
                .define("export_roads", true);

        WEB_EXPORT_DIVISIONS = builder
                .comment("Whether to include administrative divisions (and resolved POI addresses) in exported roads.json.")
                .define("export_divisions", true);

        WEB_EXPORT_MAX_TILE_RADIUS_REGIONS = builder
                .comment("Maximum region radius |rx|, |rz| from origin to export (0 = unlimited).")
                .defineInRange("max_tile_radius_regions", 0, 0, 512);

        WEB_EXPORT_BOUNDS_ENABLED = builder
                .comment("If true, only export landscape pixels, road segments, and POIs inside [bounds_min_x..bounds_max_x, bounds_min_z..bounds_max_z].")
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
                .comment("If true, only export landscape region tiles that contain (or lie within road_tile_padding_regions of) drawn HowToGo roads/POIs.")
                .define("only_regions_near_roads", false);

        WEB_EXPORT_ROAD_TILE_PADDING_REGIONS = builder
                .comment("Number of extra 512x512 region tiles around roads/POIs to include when only_regions_near_roads = true.")
                .defineInRange("road_tile_padding_regions", 1, 0, 16);

        WEB_EXPORT_REQUEST_TIMEOUT_SECONDS = builder
                .comment("HTTP request timeout in seconds for each tile/manifest upload.")
                .defineInRange("request_timeout_seconds", 30, 5, 300);

        WEB_EXPORT_COMMAND_PERMISSION_LEVEL = builder
                .comment("Minimum OP permission level required to run /htgexport.")
                .defineInRange("command_permission_level", 2, 0, 4);

        builder.pop();
        SPEC = builder.build();
    }

    private RoadSyncConfig() {
    }

    public static void register(FMLJavaModLoadingContext context) {
        context.registerConfig(ModConfig.Type.COMMON, SPEC);
    }

    public static boolean enabled() {
        return SYNC_ENABLED.get();
    }

    public static int pollIntervalSeconds() {
        return POLL_INTERVAL_SECONDS.get();
    }

    public static int uploadPermissionLevel() {
        return UPLOAD_PERMISSION_LEVEL.get();
    }

    public static int maxNetworkBytes() {
        return MAX_NETWORK_BYTES.get();
    }

    public static boolean webExportEnabled() {
        return WEB_EXPORT_ENABLED.get();
    }

    public static String webExportEndpointUrl() {
        String value = WEB_EXPORT_ENDPOINT_URL.get();
        return value == null ? "" : value.trim();
    }

    public static boolean webExportAllowInsecureHttp() {
        return WEB_EXPORT_ALLOW_INSECURE_HTTP.get();
    }

    public static String webExportAuthToken() {
        String value = WEB_EXPORT_AUTH_TOKEN.get();
        return value == null ? "" : value.trim();
    }

    public static int webExportIntervalMinutes() {
        return WEB_EXPORT_INTERVAL_MINUTES.get();
    }

    public static int webExportStartupDelaySeconds() {
        return WEB_EXPORT_STARTUP_DELAY_SECONDS.get();
    }

    public static List<String> webExportDimensions() {
        return List.copyOf(WEB_EXPORT_DIMENSIONS.get());
    }

    public static boolean webExportLandscape() {
        return WEB_EXPORT_LANDSCAPE.get();
    }

    public static boolean webExportRoads() {
        return WEB_EXPORT_ROADS.get();
    }

    public static boolean webExportDivisions() {
        if (!SPEC.isLoaded()) {
            return true;
        }
        return WEB_EXPORT_DIVISIONS.get();
    }

    public static int webExportMaxTileRadiusRegions() {
        return WEB_EXPORT_MAX_TILE_RADIUS_REGIONS.get();
    }

    public static boolean webExportBoundsEnabled() {
        return WEB_EXPORT_BOUNDS_ENABLED.get();
    }

    public static int webExportBoundsMinX() {
        return WEB_EXPORT_BOUNDS_MIN_X.get();
    }

    public static int webExportBoundsMaxX() {
        return WEB_EXPORT_BOUNDS_MAX_X.get();
    }

    public static int webExportBoundsMinZ() {
        return WEB_EXPORT_BOUNDS_MIN_Z.get();
    }

    public static int webExportBoundsMaxZ() {
        return WEB_EXPORT_BOUNDS_MAX_Z.get();
    }

    public static boolean webExportOnlyRegionsNearRoads() {
        return WEB_EXPORT_ONLY_REGIONS_NEAR_ROADS.get();
    }

    public static int webExportRoadTilePaddingRegions() {
        return WEB_EXPORT_ROAD_TILE_PADDING_REGIONS.get();
    }

    public static int webExportRequestTimeoutSeconds() {
        return WEB_EXPORT_REQUEST_TIMEOUT_SECONDS.get();
    }

    public static int webExportCommandPermissionLevel() {
        return WEB_EXPORT_COMMAND_PERMISSION_LEVEL.get();
    }
}
