package bili.dongsz.howtogo.client;

import bili.dongsz.howtogo.HowToGo;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.world.entity.Entity;
import xaero.map.MapProcessor;
import xaero.map.WorldMapSession;

/**
 * Isolated helper to open Xaero's World Map {@code GuiMap} so callers stay decoupled
 * from Xaero classes if the optional world-map integration is absent.
 */
final class DivisionMapXaero {

    private DivisionMapXaero() {
    }

    static boolean openWorldMap(Screen parent) {
        try {
            WorldMapSession session = WorldMapSession.getCurrentSession();
            Minecraft mc = Minecraft.getInstance();
            if (session == null || !session.isUsable()
                    || session.getMapProcessor() == null || mc.player == null) {
                return false;
            }
            // Reflective construction avoids requiring xaerolib's internal ScreenBase on the compile classpath.
            Class<?> guiMapClass = Class.forName("xaero.map.gui.GuiMap");
            Object mapScreen = guiMapClass
                    .getConstructor(Screen.class, Screen.class, MapProcessor.class, Entity.class)
                    .newInstance(parent, null, session.getMapProcessor(), mc.player);
            if (mapScreen instanceof Screen screen) {
                Screens.set(screen);
                return true;
            }
            return false;
        } catch (Throwable t) {
            HowToGo.LOGGER.warn("[HowToGo] unable to open Xaero World Map for division editing", t);
            return false;
        }
    }
}
