package bili.dongsz.howtogo.client;

import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraftforge.client.event.ScreenEvent;
// The left button comes from MouseButton: the number changed at 26.3, and a literal 0 meant no

/**
 * The map's switches, drawn from the screen rather than inside the map.
 * The map's element renderer cannot keep the panel on top because vertex buffers flush in submission order; screen render events draw after the map finishes, and screen mouse events give screen coordinates.
 * Offered only with the world map open and the editor closed -- filtering is reading, not editing.
 * Loader differences live in the four entry points and register(): NeoForge events are global and cancel to claim a click; Fabric events are per-screen and return false to claim, and have no drag event, so the drag is stepped from render.
 */
public final class MapFilterOverlay {

    /** Left mouse button, read from MouseButton because 26.3 changed its number (0 now means no button). */
    private static final int MOUSE_LEFT = MouseButton.LEFT;

    private static final int BAR_PAD = 4;
    private static final int BAR_GAP = 4;
    private static final int BAR_BTN_H = 15;
    private static final int BAR_H = BAR_BTN_H + BAR_PAD * 2;

    /** Panel grab point, as an offset from the panel corner, while the title is held. */
    private static double grabX;
    private static double grabY;
    private static boolean held;
    private static boolean moved;

    private MapFilterOverlay() {
    }

    // Attaches the panel to each map screen as it is initialised; called once from the client
    // The same registration from 1.21.9 on, where mouse callbacks take a MouseButtonEvent instead

    /** Whether the panel is offered: the world map without the editor. */
    private static boolean offered(Screen screen) {
        return screen != null && !RoadEditSession.isActive()
                && !DivisionEditSession.isActive() && RoadEditHandler.isMapScreen(screen);
    }

    private static boolean roadModeBarOffered(Screen screen) {
        return screen != null && RoadEditSession.isActive()
                && !DivisionEditSession.isActive() && RoadEditHandler.isMapScreen(screen);
    }

    private static int[] roadModeBarMetrics(Font font) {
        String doneLabel = Component.translatable("screen.howtogo.road_map.done").getString();
        String divLabel = Component.translatable("screen.howtogo.map_divisions_edit").getString();
        int doneW = Math.max(46, font.width(doneLabel) + 12);
        int divW = Math.max(66, font.width(divLabel) + 12);
        int barW = BAR_PAD * 2 + doneW + BAR_GAP + divW;
        Window window = Minecraft.getInstance().getWindow();
        int x = Mth.clamp(MapFilter.panelX(), 4, Math.max(4, window.getGuiScaledWidth() - barW - 4));
        int y = Mth.clamp(MapFilter.panelY(), 4, Math.max(4, window.getGuiScaledHeight() - BAR_H - 4));
        return new int[]{x, y, barW, BAR_H, doneW, divW};
    }

    static boolean isCursorOverRoadModeBar() {
        if (!roadModeBarOffered(Screens.current())) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        Window window = mc.getWindow();
        int rawW = Math.max(1, window.getScreenWidth());
        int rawH = Math.max(1, window.getScreenHeight());
        double mx = mc.mouseHandler.xpos() * window.getGuiScaledWidth() / (double) rawW;
        double my = mc.mouseHandler.ypos() * window.getGuiScaledHeight() / (double) rawH;
        int[] b = roadModeBarMetrics(mc.font);
        return mx >= b[0] - 1 && mx < b[0] + b[2] + 1 && my >= b[1] - 1 && my < b[1] + b[3] + 1;
    }

    /** Draws the panel over the finished screen, so nothing the map drew can cover it. */
    public static void onScreenRender(ScreenEvent.Render.Post event) {
        if (offered(event.getScreen())) {
            drawPanel(event.getGuiGraphics(), event.getMouseX(), event.getMouseY());
            return;
        }
        if (roadModeBarOffered(event.getScreen())) {
            drawRoadModeBar(event.getGuiGraphics(), event.getMouseX(), event.getMouseY());
        }
    }

    private static void drawPanel(GuiGraphics graphics, int mouseX, int mouseY) {
        // The panel draws in plain screen coordinates, so the GUI matrix starts from identity
        graphics.pose().pushPose();
        graphics.pose().last().pose().identity();
        graphics.pose().last().normal().identity();
        MapFilterPanel.draw(graphics, mouseX, mouseY);
        graphics.pose().popPose();
    }

    private static void drawRoadModeBar(GuiGraphics graphics, int mouseX, int mouseY) {
        graphics.pose().pushPose();
        graphics.pose().last().pose().identity();
        graphics.pose().last().normal().identity();

        Font font = Minecraft.getInstance().font;
        int[] b = roadModeBarMetrics(font);
        int x = b[0];
        int y = b[1];
        int w = b[2];
        int h = b[3];
        int doneW = b[4];
        int divW = b[5];

        graphics.fill(x - 1, y - 1, x + w + 1, y + h + 1, UiTheme.overlayEdge());
        graphics.fill(x, y, x + w, y + h, UiTheme.overlayPanel());

        int bx1 = x + BAR_PAD;
        int by = y + BAR_PAD;
        boolean hoverDone = mouseX >= bx1 && mouseX < bx1 + doneW && mouseY >= by && mouseY < by + BAR_BTN_H;
        graphics.fill(bx1, by, bx1 + doneW, by + BAR_BTN_H,
                hoverDone ? UiTheme.accentHover() : UiTheme.accent());
        String doneLabel = Component.translatable("screen.howtogo.road_map.done").getString();
        graphics.drawString(font, doneLabel, bx1 + (doneW - font.width(doneLabel)) / 2,
                by + (BAR_BTN_H - 8) / 2, UiTheme.onSelection(), false);

        int bx2 = bx1 + doneW + BAR_GAP;
        boolean hoverDiv = mouseX >= bx2 && mouseX < bx2 + divW && mouseY >= by && mouseY < by + BAR_BTN_H;
        graphics.fill(bx2, by, bx2 + divW, by + BAR_BTN_H,
                hoverDiv ? UiTheme.buttonHover() : UiTheme.button());
        String divLabel = Component.translatable("screen.howtogo.map_divisions_edit").getString();
        graphics.drawString(font, divLabel, bx2 + (divW - font.width(divLabel)) / 2,
                by + (BAR_BTN_H - 8) / 2, UiTheme.onButton(), false);

        graphics.pose().popPose();
    }

    /**
     * Takes and consumes a press on the panel, switch or title, so the map does not also act: a fallen-through press would place a road or start a drag under the panel.
     */
    public static void onMousePressed(ScreenEvent.MouseButtonPressed.Pre event) {
        if (event.getButton() == MOUSE_LEFT && roadModeBarOffered(event.getScreen())
                && pressRoadModeBar(event.getMouseX(), event.getMouseY())) {
            event.setCanceled(true);
            return;
        }
        if (pressPanel(event.getScreen(), event.getMouseX(), event.getMouseY(), event.getButton())) {
            event.setCanceled(true);
        }
    }

    private static boolean pressRoadModeBar(double mouseX, double mouseY) {
        int[] b = roadModeBarMetrics(Minecraft.getInstance().font);
        if (mouseX < b[0] - 1 || mouseX >= b[0] + b[2] + 1
                || mouseY < b[1] - 1 || mouseY >= b[1] + b[3] + 1) {
            return false;
        }
        int bx1 = b[0] + BAR_PAD;
        int by = b[1] + BAR_PAD;
        int doneW = b[4];
        int divW = b[5];
        if (mouseY >= by && mouseY < by + BAR_BTN_H) {
            if (mouseX >= bx1 && mouseX < bx1 + doneW) {
                RoadEditSession.setActive(false);
            } else {
                int bx2 = bx1 + doneW + BAR_GAP;
                if (mouseX >= bx2 && mouseX < bx2 + divW) {
                    DivisionEditSession.toggleFromWorldMap();
                }
            }
        }
        return true;
    }

    private static boolean pressPanel(Screen screen, double mouseX, double mouseY, int button) {
        if (button != MOUSE_LEFT || !offered(screen)) {
            return false;
        }
        net.minecraft.client.gui.Font font = Minecraft.getInstance().font;
        if (!MapFilterPanel.covers(font, mouseX, mouseY)) {
            return false;
        }
        MapFilterPanel.Toggle title = MapFilterPanel.titleToggle(font, mouseX, mouseY);
        if (title != null) {
            // The title rolls the panel up and moves it; which a press means is decided on release.
            grabX = MapFilter.panelX() - mouseX;
            grabY = MapFilter.panelY() - mouseY;
            held = true;
            moved = false;
        } else {
            MapFilterPanel.Toggle pressed = MapFilterPanel.pressed(font, mouseX, mouseY);
            if (pressed != null) {
                pressed.flip().run();
            }
        }
        return true;
    }

    /** A drag with the title held moves the panel; the map is told nothing. */
    private static void stepDrag(Screen screen, double mouseX, double mouseY) {
        if (!held || !offered(screen)) {
            return;
        }
        if (Math.abs(mouseX - (MapFilter.panelX() - grabX)) > 2
                || Math.abs(mouseY - (MapFilter.panelY() - grabY)) > 2) {
            moved = true;
        }
        Minecraft minecraft = Minecraft.getInstance();
        int[] bounds = MapFilterPanel.bounds(minecraft.font);
        com.mojang.blaze3d.platform.Window window = minecraft.getWindow();
        MapFilter.movePanel((int) Math.round(mouseX + grabX), (int) Math.round(mouseY + grabY),
                window.getGuiScaledWidth(), window.getGuiScaledHeight(), bounds[2], bounds[3]);
    }

    // NeoForge's drag entry point; Fabric steps the drag from the render callback instead.
    public static void onMouseDragged(ScreenEvent.MouseDragged.Pre event) {
        if (!held || !offered(event.getScreen())) {
            return;
        }
        stepDrag(event.getScreen(), event.getMouseX(), event.getMouseY());
        event.setCanceled(true);
    }

    /** Releasing the title either finishes a move or rolls the panel up. */
    public static void onMouseReleased(ScreenEvent.MouseButtonReleased.Pre event) {
        if (releasePanel(event.getMouseX(), event.getMouseY(), event.getButton())) {
            event.setCanceled(true);
        }
    }

    private static boolean releasePanel(double mouseX, double mouseY, int button) {
        if (!held || button != MOUSE_LEFT) {
            return false;
        }
        held = false;
        if (moved) {
            // Written when a drag ends, not on every pixel of it.
            MapFilter.keepPanelPosition();
            return true;
        }
        MapFilterPanel.Toggle title = MapFilterPanel.titleToggle(Minecraft.getInstance().font,
                mouseX, mouseY);
        if (title != null) {
            title.flip().run();
        }
        return true;
    }
}
