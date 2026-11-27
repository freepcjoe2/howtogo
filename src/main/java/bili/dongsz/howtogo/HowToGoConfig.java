package bili.dongsz.howtogo;

import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

final class HowToGoConfig {

    private HowToGoConfig() {
    }

    static void registerClient(FMLJavaModLoadingContext context) {
        context.registerConfig(ModConfig.Type.CLIENT, RoadConfig.SPEC);
    }
}
