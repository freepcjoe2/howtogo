package bili.dongsz.howtogo.sync;

import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

/**
 * Common/server configuration for server-to-client road network sync (config/howtogo-common.toml).
 * Kept separate from RoadConfig so dedicated servers never load client-only classes.
 */
public final class RoadSyncConfig {

    public static final ForgeConfigSpec SPEC;

    private static final ForgeConfigSpec.BooleanValue SYNC_ENABLED;
    private static final ForgeConfigSpec.IntValue POLL_INTERVAL_SECONDS;
    private static final ForgeConfigSpec.IntValue UPLOAD_PERMISSION_LEVEL;
    private static final ForgeConfigSpec.IntValue MAX_NETWORK_BYTES;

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
                .comment("Minimum OP permission level required to upload road networks via /htg sync upload.")
                .defineInRange("upload_permission_level", 2, 0, 4);

        MAX_NETWORK_BYTES = builder
                .comment("Maximum uncompressed road network JSON size per dimension in bytes (default 8 MiB).")
                .defineInRange("max_network_bytes", 8 * 1024 * 1024, 65_536, 32 * 1024 * 1024);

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
}
