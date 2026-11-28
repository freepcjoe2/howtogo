package bili.dongsz.howtogo.client;

import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.AdminDivisionEditor;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.client.event.ScreenEvent;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;

/**
 * Floating screen-space controls and labels rendered over Xaero's World Map when
 * {@link DivisionEditSession} is active. Mirrors {@link MapFilterOverlay}'s post-render
 * screen-space architecture so controls sit cleanly above map tiles and roads.
 */
public final class DivisionMapOverlay {

    private static final int PANEL_X = 8;
    private static final int PANEL_Y = 8;
    private static final int PANEL_W = 166;
    private static final int PAD = 6;
    private static final int ROW_H = 14;
    private static final int BTN_H = 15;
    private static final int MAX_LIST_ROWS = 8;
    private static final int GAP = 3;

    private static int listScroll;
    private static int cachedPanelBottom = 260;

    private DivisionMapOverlay() {
    }

    private record ControlRect(int x, int y, int w, int h, String label, boolean active,
                               boolean danger, Runnable action) {
        boolean hit(double mx, double my) {
            return mx >= x && mx < x + w && my >= y && my < y + h;
        }
    }

    private static final class Layout {
        final int panelX = PANEL_X;
        final int panelY = PANEL_Y;
        final int panelW = PANEL_W;
        int panelH;
        int listX;
        int listY;
        int listW;
        int listH;
        int visibleRows;
        List<AdminDivision> divisions = List.of();
        final List<ControlRect> buttons = new ArrayList<>();
    }

    private static Layout buildLayout() {
        Layout layout = new Layout();
        int innerW = layout.panelW - PAD * 2;
        int x = layout.panelX + PAD;
        int y = layout.panelY + PAD;

        // Title line + gap.
        y += 12;

        // 2x2 level switcher.
        AdminDivision.Level[] levels = AdminDivision.Level.values();
        int halfW = (innerW - GAP) / 2;
        int rightW = innerW - halfW - GAP;
        AdminDivision.Level activeLevel = DivisionEditSession.activeLevel();
        for (int i = 0; i < levels.length; i++) {
            AdminDivision.Level lvl = levels[i];
            int col = i % 2;
            int row = i / 2;
            int bx = col == 0 ? x : x + halfW + GAP;
            int bw = col == 0 ? halfW : rightW;
            int by = y + row * (BTN_H + GAP);
            String label = Component.translatable("screen.howtogo.divisions.level." + lvl.id()).getString();
            layout.buttons.add(new ControlRect(bx, by, bw, BTN_H, label, lvl == activeLevel, false,
                    () -> {
                        DivisionEditSession.setActiveLevel(lvl);
                        listScroll = 0;
                    }));
        }
        y += 2 * (BTN_H + GAP) + 2;

        // Scrollable division list at the active level.
        layout.divisions = DivisionEditSession.divisionsAtActiveLevel();
        layout.visibleRows = Math.max(3, Math.min(MAX_LIST_ROWS,
                Math.max(3, layout.divisions.size())));
        int maxScroll = Math.max(0, layout.divisions.size() - layout.visibleRows);
        listScroll = Mth.clamp(listScroll, 0, maxScroll);
        layout.listX = x;
        layout.listY = y;
        layout.listW = innerW;
        layout.listH = layout.visibleRows * ROW_H;
        y += layout.listH + 5;

        // CRUD row: + New | Edit.
        layout.buttons.add(new ControlRect(x, y, halfW, BTN_H,
                Component.translatable("screen.howtogo.division_map.create_btn").getString(),
                false, false,
                DivisionEditSession::openCreatePopup));
        layout.buttons.add(new ControlRect(x + halfW + GAP, y, rightW, BTN_H,
                Component.translatable("screen.howtogo.division_map.edit_btn").getString(),
                false, false,
                DivisionEditSession::openEditPopup));
        y += BTN_H + GAP + 2;

        // Tool row: Brush | Box.
        DivisionEditSession.Tool tool = DivisionEditSession.tool();
        layout.buttons.add(new ControlRect(x, y, halfW, BTN_H,
                Component.translatable("screen.howtogo.division_map.tool_brush").getString(),
                tool == DivisionEditSession.Tool.BRUSH, false,
                () -> DivisionEditSession.setTool(DivisionEditSession.Tool.BRUSH)));
        layout.buttons.add(new ControlRect(x + halfW + GAP, y, rightW, BTN_H,
                Component.translatable("screen.howtogo.division_map.tool_box").getString(),
                tool == DivisionEditSession.Tool.BOX, false,
                () -> DivisionEditSession.setTool(DivisionEditSession.Tool.BOX)));
        y += BTN_H + GAP;

        // Mode row: Paint | Erase.
        boolean erasing = DivisionEditSession.isEraseMode();
        layout.buttons.add(new ControlRect(x, y, halfW, BTN_H,
                Component.translatable("screen.howtogo.division_map.paint").getString(),
                !erasing, false,
                () -> DivisionEditSession.setEraseMode(false)));
        layout.buttons.add(new ControlRect(x + halfW + GAP, y, rightW, BTN_H,
                Component.translatable("screen.howtogo.division_map.erase").getString(),
                erasing, true,
                () -> DivisionEditSession.setEraseMode(true)));
        y += BTN_H + GAP;

        // Brush size + Undo row.
        int side = DivisionEditSession.brushSide();
        layout.buttons.add(new ControlRect(x, y, halfW, BTN_H,
                Component.translatable("screen.howtogo.division_map.brush", side, side).getString(),
                false, false,
                DivisionEditSession::cycleBrush));
        layout.buttons.add(new ControlRect(x + halfW + GAP, y, rightW, BTN_H,
                Component.translatable("screen.howtogo.division_map.undo").getString(),
                DivisionEditSession.canUndo(), false,
                DivisionEditSession::undo));
        y += BTN_H + GAP + 2;

        // Footer row: Manage | Done.
        layout.buttons.add(new ControlRect(x, y, halfW, BTN_H,
                Component.translatable("screen.howtogo.division_map.manage").getString(),
                false, false,
                DivisionEditSession::openManagerScreen));
        layout.buttons.add(new ControlRect(x + halfW + GAP, y, rightW, BTN_H,
                Component.translatable("screen.howtogo.division_map.done").getString(),
                true, false,
                DivisionEditSession::exit));
        y += BTN_H + PAD;

        layout.panelH = y - layout.panelY;
        cachedPanelBottom = y;
        return layout;
    }

    private static boolean offered(Screen screen) {
        return DivisionEditSession.isActive() && RoadEditHandler.isMapScreen(screen);
    }

    static boolean isCursorOverPanel() {
        Minecraft mc = Minecraft.getInstance();
        Window window = mc.getWindow();
        int rawW = Math.max(1, window.getScreenWidth());
        int rawH = Math.max(1, window.getScreenHeight());
        double mx = mc.mouseHandler.xpos() * window.getGuiScaledWidth() / (double) rawW;
        double my = mc.mouseHandler.ypos() * window.getGuiScaledHeight() / (double) rawH;
        return mx >= PANEL_X - 2 && mx < PANEL_X + PANEL_W + 2
                && my >= PANEL_Y - 2 && my < cachedPanelBottom + 2;
    }

    private static boolean covers(Layout layout, double mouseX, double mouseY) {
        return mouseX >= layout.panelX - 1 && mouseX < layout.panelX + layout.panelW + 1
                && mouseY >= layout.panelY - 1 && mouseY < layout.panelY + layout.panelH + 1;
    }

    public static void onScreenRender(ScreenEvent.Render.Post event) {
        if (!offered(event.getScreen())) {
            return;
        }
        draw(event.getGuiGraphics(), event.getMouseX(), event.getMouseY());
    }

    private static void draw(GuiGraphics graphics, int mouseX, int mouseY) {
        graphics.pose().pushPose();
        graphics.pose().last().pose().identity();
        graphics.pose().last().normal().identity();

        Minecraft mc = Minecraft.getInstance();
        Font font = mc.font;
        int screenW = mc.getWindow().getGuiScaledWidth();
        int screenH = mc.getWindow().getGuiScaledHeight();
        Layout layout = buildLayout();

        // 1. Draw division centroid labels on the Xaero map (avoiding overlap with the left panel).
        if (MapViewState.isValid()) {
            for (AdminDivision div : layout.divisions) {
                if (!div.hasArea()) {
                    continue;
                }
                double cxWorld;
                double czWorld;
                if (div.hasChunks()) {
                    double sumX = 0.0;
                    double sumZ = 0.0;
                    for (long key : div.chunks()) {
                        sumX += AdminDivision.chunkX(key) * 16.0 + 8.0;
                        sumZ += AdminDivision.chunkZ(key) * 16.0 + 8.0;
                    }
                    cxWorld = sumX / div.chunkCount();
                    czWorld = sumZ / div.chunkCount();
                } else {
                    cxWorld = (div.minX() + div.maxX()) * 0.5;
                    czWorld = (div.minZ() + div.maxZ()) * 0.5;
                }
                int sx = (int) Math.round(MapViewState.toScreenX(cxWorld));
                int sy = (int) Math.round(MapViewState.toScreenZ(czWorld)) - 4;
                int tw = font.width(div.name());
                int lx = sx - tw / 2;
                if (lx < layout.panelX + layout.panelW + 8 || lx + tw > screenW - 8
                        || sy < 10 || sy > screenH - 28) {
                    continue;
                }
                graphics.drawString(font, div.name(), lx, sy, 0xFFF4F8FF, true);
            }
        }

        // 2. Draw floating left control panel.
        int px1 = layout.panelX;
        int py1 = layout.panelY;
        int px2 = px1 + layout.panelW;
        int py2 = py1 + layout.panelH;
        graphics.fill(px1 - 1, py1 - 1, px2 + 1, py2 + 1, UiTheme.overlayEdge());
        graphics.fill(px1, py1, px2, py2, UiTheme.overlayPanel());

        graphics.drawString(font, Component.translatable("screen.howtogo.division_map.title"),
                px1 + PAD, py1 + PAD, UiTheme.title(), false);

        // Division list inside the panel.
        int selectedId = DivisionEditSession.selectedId();
        graphics.fill(layout.listX, layout.listY, layout.listX + layout.listW,
                layout.listY + layout.listH, 0x30000000);
        if (layout.divisions.isEmpty()) {
            String empty = Component.translatable("screen.howtogo.division_map.empty_level").getString();
            graphics.drawString(font, PlaceText.ellipsis(font, empty, layout.listW - 6),
                    layout.listX + 3, layout.listY + 4, UiTheme.textMuted(), false);
        } else {
            int maxIndex = Math.min(layout.divisions.size(), listScroll + layout.visibleRows);
            for (int i = listScroll; i < maxIndex; i++) {
                AdminDivision div = layout.divisions.get(i);
                int ry = layout.listY + (i - listScroll) * ROW_H;
                boolean rowHovered = mouseX >= layout.listX && mouseX < layout.listX + layout.listW
                        && mouseY >= ry && mouseY < ry + ROW_H;
                boolean selected = div.id() == selectedId;
                if (selected || rowHovered) {
                    graphics.fill(layout.listX, ry, layout.listX + layout.listW, ry + ROW_H - 1,
                            selected ? UiTheme.rowActiveTint() : UiTheme.rowHoverTint());
                }
                int swatch = (0xFF << 24) | AdminDivisionEditor.colorRgbFor(div.id());
                graphics.fill(layout.listX + 2, ry + 3, layout.listX + 8, ry + 10, swatch);

                String count = div.hasChunks()
                        ? Component.translatable("screen.howtogo.division_map.count_chunks",
                                div.chunkCount()).getString()
                        : (div.hasArea()
                                ? Component.translatable("screen.howtogo.division_map.count_rect").getString()
                                : "0");
                int cw = font.width(count);
                int maxNameW = Math.max(20, layout.listW - 16 - cw);
                graphics.drawString(font, PlaceText.ellipsis(font, div.name(), maxNameW),
                        layout.listX + 11, ry + 3, UiTheme.text(), false);
                graphics.drawString(font, count, layout.listX + layout.listW - 3 - cw, ry + 3,
                        UiTheme.textMuted(), false);
            }
        }

        for (ControlRect btn : layout.buttons) {
            boolean hovered = btn.hit(mouseX, mouseY);
            int bg;
            int fg;
            if (btn.active) {
                bg = btn.danger
                        ? (hovered ? UiTheme.dangerHover() : UiTheme.danger())
                        : (hovered ? UiTheme.accentHover() : UiTheme.accent());
                fg = UiTheme.onSelection();
            } else {
                bg = hovered ? UiTheme.buttonHover() : UiTheme.button();
                fg = UiTheme.onButton();
            }
            graphics.fill(btn.x, btn.y, btn.x + btn.w, btn.y + btn.h, bg);
            String text = font.plainSubstrByWidth(btn.label, btn.w - 4);
            graphics.drawString(font, text, btn.x + (btn.w - font.width(text)) / 2,
                    btn.y + (btn.h - 8) / 2, fg, false);
        }

        // 3. Bottom status readout bar across the bottom of the map.
        Component topLine;
        int topColor;
        Component transientStatus = DivisionEditSession.statusMessage();
        if (transientStatus != null) {
            topLine = transientStatus;
            topColor = DivisionEditSession.statusIsError() ? UiTheme.error() : UiTheme.okSoft();
        } else if (DivisionEditSession.isDraggingBox()) {
            int w = DivisionEditSession.boxMaxCx() - DivisionEditSession.boxMinCx() + 1;
            int h = DivisionEditSession.boxMaxCz() - DivisionEditSession.boxMinCz() + 1;
            long total = AdminDivisionEditor.boxChunkCount(
                    DivisionEditSession.boxMinCx(), DivisionEditSession.boxMinCz(),
                    DivisionEditSession.boxMaxCx(), DivisionEditSession.boxMaxCz());
            topLine = Component.translatable("screen.howtogo.division_map.box_status", w, h, total);
            topColor = DivisionEditSession.dragErasing() ? UiTheme.danger() : UiTheme.accent();
        } else if (DivisionEditSession.isCursorValid() && !covers(layout, mouseX, mouseY)) {
            int cx = DivisionEditSession.cursorChunkX();
            int cz = DivisionEditSession.cursorChunkZ();
            int bx = (int) Math.floor(DivisionEditSession.cursorWorldX());
            int bz = (int) Math.floor(DivisionEditSession.cursorWorldZ());
            boolean erasingNow = DivisionEditSession.isEraseMode() || Screen.hasShiftDown();
            AdminDivision blocker = !erasingNow
                    ? AdminDivisionEditor.blockingAncestorAt(
                            RoadStore.get(), DivisionEditSession.selectedDivision(), cx, cz)
                    : null;
            if (blocker != null) {
                topLine = Component.translatable("screen.howtogo.division_map.hover_outside_parent",
                        cx, cz, blocker.name());
                topColor = UiTheme.error();
            } else {
                AdminDivision owner = DivisionEditSession.ownerAtChunk(cx, cz);
                String ownerName = owner != null
                        ? owner.name()
                        : Component.translatable("screen.howtogo.division_map.unassigned").getString();
                topLine = Component.translatable("screen.howtogo.division_map.hover",
                        cx, cz, bx, bz, ownerName);
                topColor = UiTheme.text();
            }
        } else {
            topLine = null;
            topColor = UiTheme.text();
        }

        Component hintLine = Component.translatable("screen.howtogo.division_map.xaero_hint");
        int barLeft = Math.max(8, layout.panelX + layout.panelW + 8);
        int barRight = screenW - 8;
        int barWidth = barRight - barLeft;
        if (barWidth > 120) {
            int lines = topLine != null ? 2 : 1;
            int barH = lines * 10 + 6;
            int barTop = screenH - 6 - barH;
            graphics.fill(barLeft - 1, barTop - 1, barRight + 1, barTop + barH + 1,
                    UiTheme.overlayEdge());
            graphics.fill(barLeft, barTop, barRight, barTop + barH, UiTheme.overlayPanel());
            int ty = barTop + 3;
            if (topLine != null) {
                graphics.drawString(font, PlaceText.ellipsis(font, topLine.getString(), barWidth - 8),
                        barLeft + 4, ty, topColor, false);
                ty += 10;
            }
            graphics.drawString(font, PlaceText.ellipsis(font, hintLine.getString(), barWidth - 8),
                    barLeft + 4, ty, UiTheme.textMuted(), false);
        }

        graphics.pose().popPose();
    }

    public static void onMousePressed(ScreenEvent.MouseButtonPressed.Pre event) {
        if (!offered(event.getScreen())) {
            return;
        }
        double mx = event.getMouseX();
        double my = event.getMouseY();
        Layout layout = buildLayout();
        if (covers(layout, mx, my)) {
            if (event.getButton() == MouseButton.LEFT) {
                handlePanelClick(layout, mx, my);
            }
            event.setCanceled(true);
            return;
        }
        if (event.getButton() == MouseButton.LEFT) {
            if (MapViewState.isValid()) {
                DivisionEditSession.updateCursor(
                        MapViewState.toWorldX(mx), MapViewState.toWorldZ(my));
            }
            DivisionEditSession.beginLeftAction(Screen.hasShiftDown());
            event.setCanceled(true);
            return;
        }
        if (event.getButton() == MouseButton.RIGHT) {
            DivisionEditSession.beginMapPan();
            event.setCanceled(true);
        }
    }

    private static void handlePanelClick(Layout layout, double mx, double my) {
        for (ControlRect btn : layout.buttons) {
            if (btn.hit(mx, my)) {
                btn.action.run();
                return;
            }
        }
        if (mx >= layout.listX && mx < layout.listX + layout.listW
                && my >= layout.listY && my < layout.listY + layout.listH) {
            int index = listScroll + (int) ((my - layout.listY) / ROW_H);
            if (index >= 0 && index < layout.divisions.size()) {
                DivisionEditSession.setSelectedId(layout.divisions.get(index).id());
            }
        }
    }

    public static void onMouseDragged(ScreenEvent.MouseDragged.Pre event) {
        if (!DivisionEditSession.isActive() || !DivisionEditSession.isDraggingLeft()
                || event.getMouseButton() != MouseButton.LEFT
                || !RoadEditHandler.isMapScreen(event.getScreen())) {
            return;
        }
        if (MapViewState.isValid()) {
            DivisionEditSession.updateCursor(
                    MapViewState.toWorldX(event.getMouseX()),
                    MapViewState.toWorldZ(event.getMouseY()));
        }
        event.setCanceled(true);
    }

    public static void onMouseReleased(InputEvent.MouseButton.Post event) {
        if (event.getAction() != InputConstants.RELEASE || !DivisionEditSession.isActive()) {
            return;
        }
        if (event.getButton() == MouseButton.LEFT && DivisionEditSession.isDraggingLeft()) {
            DivisionEditSession.endLeftAction();
        } else if (event.getButton() == MouseButton.RIGHT && DivisionEditSession.isPanningMap()) {
            DivisionEditSession.endMapPan();
        }
    }

    public static void onMouseScrolled(ScreenEvent.MouseScrolled.Pre event) {
        if (!offered(event.getScreen()) || event.getScrollDelta() == 0.0) {
            return;
        }
        Layout layout = buildLayout();
        double mx = event.getMouseX();
        double my = event.getMouseY();
        if (mx >= layout.listX && mx < layout.listX + layout.listW
                && my >= layout.listY && my < layout.listY + layout.listH) {
            int max = Math.max(0, layout.divisions.size() - layout.visibleRows);
            listScroll = Mth.clamp(listScroll - (int) Math.signum(event.getScrollDelta()), 0, max);
            event.setCanceled(true);
        }
    }

    public static void onKeyPressed(ScreenEvent.KeyPressed.Pre event) {
        Screen screen = event.getScreen();
        if (!offered(screen) || RoadEditHandler.isTyping(screen)) {
            return;
        }
        int key = event.getKeyCode();
        if (Screen.hasControlDown() && key == GLFW.GLFW_KEY_Z) {
            DivisionEditSession.undo();
            event.setCanceled(true);
        } else if (key == GLFW.GLFW_KEY_B) {
            DivisionEditSession.toggleTool();
            event.setCanceled(true);
        } else if (key == GLFW.GLFW_KEY_E) {
            DivisionEditSession.setEraseMode(!DivisionEditSession.isEraseMode());
            event.setCanceled(true);
        } else if (key == GLFW.GLFW_KEY_1) {
            DivisionEditSession.setBrushIndex(0);
            event.setCanceled(true);
        } else if (key == GLFW.GLFW_KEY_2) {
            DivisionEditSession.setBrushIndex(1);
            event.setCanceled(true);
        } else if (key == GLFW.GLFW_KEY_3) {
            DivisionEditSession.setBrushIndex(2);
            event.setCanceled(true);
        }
    }
}
