package bili.dongsz.howtogo;

import java.nio.file.Path;
import net.minecraftforge.fml.loading.FMLPaths;

/**
 * The loader-provided directories this mod writes into.
 */
public final class GamePaths {

    private GamePaths() {
    }

    /** The game's config directory: .minecraft/config on a normal install. */
    public static Path configDir() {
        return FMLPaths.CONFIGDIR.get();
    }

    /** This mod's own directory inside it, where the per-save data files live. */
    public static Path modConfigDir() {
        return configDir().resolve(HowToGo.MODID);
    }
}
