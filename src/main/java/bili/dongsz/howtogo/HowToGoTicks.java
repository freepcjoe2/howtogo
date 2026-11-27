package bili.dongsz.howtogo;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;

final class HowToGoTicks {

    private HowToGoTicks() {
    }

    static void onClientTick(Runnable work) {
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent event) -> {
            if (event.phase == TickEvent.Phase.END) {
                work.run();
            }
        });
    }
}
