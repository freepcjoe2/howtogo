package bili.dongsz.howtogo.client;

import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.AdminDivisionEditor;
import bili.dongsz.howtogo.road.RoadNetwork;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;

/**
 * Client-side state for painting and box-assigning {@link AdminDivision} chunks directly
 * on Xaero's World Map, with undo support and right-drag map panning.
 */
public final class DivisionEditSession {

    public enum Tool {
        BRUSH,
        BOX
    }

    private static final int[] BRUSH_RADII = {0, 1, 2};
    private static final int MAX_UNDO = 20;
    private static final int MAP_AWAY_GRACE_TICKS = 20;

    private static boolean active;
    private static Screen returnScreen;

    private static AdminDivision.Level activeLevel = AdminDivision.Level.DISTRICT;
    private static int selectedId;
    private static Tool tool = Tool.BRUSH;
    private static boolean eraseMode;
    private static int brushIndex;

    private static final Deque<RoadNetwork> undoStack = new ArrayDeque<>();
    private static boolean pendingUndoUsed;

    private static boolean draggingLeft;
    private static boolean dragErasing;
    private static int boxStartCx;
    private static int boxStartCz;
    private static int boxEndCx;
    private static int boxEndCz;
    private static long lastPaintedKey = Long.MIN_VALUE;

    private static double cursorWorldX;
    private static double cursorWorldZ;
    private static boolean cursorValid;

    private static Screen panScreen;
    private static int mapAwayTicks;

    private static Component status;
    private static boolean statusError;
    private static long statusUntil;

    private DivisionEditSession() {
    }

    public static void openOnXaeroMap(Screen parent, int initialDivisionId) {
        RoadEditSession.setActive(false);
        resetInteractionState();
        active = true;
        returnScreen = parent;

        AdminDivision initial = initialDivisionId > 0 ? RoadStore.get().division(initialDivisionId) : null;
        if (initial != null) {
            activeLevel = initial.level();
            selectedId = initial.id();
        }
        ensureValidSelection();

        if (!DivisionMapXaero.openWorldMap(parent)) {
            deactivate();
            Screens.set(new AdminDivisionMapScreen(parent, initialDivisionId));
        }
    }

    public static void toggleFromWorldMap() {
        if (active) {
            deactivate();
            return;
        }
        RoadEditSession.setActive(false);
        resetInteractionState();
        active = true;
        returnScreen = null;
        ensureValidSelection();
    }

    public static void openManagerScreen() {
        Screen back = returnScreen;
        deactivate();
        if (back instanceof AdminDivisionScreen) {
            Screens.set(back);
        } else {
            Screens.set(new AdminDivisionScreen(null));
        }
    }

    public static void focusDivision(AdminDivision.Level level, int divisionId) {
        if (level != null) {
            activeLevel = level;
        }
        selectedId = divisionId;
        ensureValidSelection();
    }

    public static void onDivisionDeleted(int divisionId) {
        if (selectedId == divisionId) {
            selectedId = 0;
        }
        ensureValidSelection();
    }

    public static void openCreatePopup() {
        endMapPan();
        draggingLeft = false;
        DivisionPopupScreen.openCreate(Screens.current(), activeLevel);
    }

    public static void openEditPopup() {
        AdminDivision sel = selectedDivision();
        if (sel == null) {
            setStatus(Component.translatable("screen.howtogo.division_map.select_first"), true);
            return;
        }
        endMapPan();
        draggingLeft = false;
        DivisionPopupScreen.openEdit(Screens.current(), sel);
    }

    public static void exit() {
        Screen back = returnScreen;
        deactivate();
        if (back != null && RoadEditHandler.isXaeroScreen(Screens.current())) {
            Screens.set(back);
        }
    }

    public static void deactivate() {
        endMapPan();
        resetInteractionState();
        active = false;
        returnScreen = null;
        status = null;
        statusUntil = 0L;
    }

    private static void resetInteractionState() {
        draggingLeft = false;
        dragErasing = false;
        pendingUndoUsed = false;
        lastPaintedKey = Long.MIN_VALUE;
        cursorValid = false;
        mapAwayTicks = 0;
    }

    public static void tick() {
        if (!active) {
            return;
        }
        Screen current = Screens.current();
        if (RoadEditHandler.isXaeroScreen(current) || current instanceof DivisionPopupScreen) {
            mapAwayTicks = 0;
            return;
        }
        mapAwayTicks++;
        if (mapAwayTicks >= MAP_AWAY_GRACE_TICKS) {
            deactivate();
        }
    }

    public static boolean isActive() {
        return active;
    }

    public static AdminDivision.Level activeLevel() {
        return activeLevel;
    }

    public static void setActiveLevel(AdminDivision.Level level) {
        if (level == null || activeLevel == level) {
            return;
        }
        activeLevel = level;
        selectedId = 0;
        ensureValidSelection();
    }

    public static int selectedId() {
        ensureValidSelection();
        return selectedId;
    }

    public static AdminDivision selectedDivision() {
        ensureValidSelection();
        if (selectedId <= 0) {
            return null;
        }
        AdminDivision div = RoadStore.get().division(selectedId);
        return div != null && div.level() == activeLevel ? div : null;
    }

    public static AdminDivision selectedParent() {
        return AdminDivisionEditor.directParent(RoadStore.get(), selectedDivision());
    }

    public static void setSelectedId(int id) {
        selectedId = id;
    }

    public static Tool tool() {
        return tool;
    }

    public static void setTool(Tool nextTool) {
        if (nextTool != null && !draggingLeft) {
            tool = nextTool;
        }
    }

    public static void toggleTool() {
        if (!draggingLeft) {
            tool = (tool == Tool.BRUSH) ? Tool.BOX : Tool.BRUSH;
        }
    }

    public static boolean isEraseMode() {
        return eraseMode;
    }

    public static void setEraseMode(boolean erase) {
        eraseMode = erase;
    }

    public static int brushRadius() {
        return BRUSH_RADII[brushIndex];
    }

    public static int brushSide() {
        return brushRadius() * 2 + 1;
    }

    public static void cycleBrush() {
        brushIndex = (brushIndex + 1) % BRUSH_RADII.length;
    }

    public static void setBrushIndex(int index) {
        if (index >= 0 && index < BRUSH_RADII.length) {
            brushIndex = index;
        }
    }

    public static boolean isDraggingLeft() {
        return draggingLeft;
    }

    public static boolean isDraggingBox() {
        return draggingLeft && tool == Tool.BOX;
    }

    public static boolean dragErasing() {
        return dragErasing;
    }

    public static int boxMinCx() {
        return Math.min(boxStartCx, boxEndCx);
    }

    public static int boxMaxCx() {
        return Math.max(boxStartCx, boxEndCx);
    }

    public static int boxMinCz() {
        return Math.min(boxStartCz, boxEndCz);
    }

    public static int boxMaxCz() {
        return Math.max(boxStartCz, boxEndCz);
    }

    public static boolean isCursorValid() {
        return cursorValid;
    }

    public static double cursorWorldX() {
        return cursorWorldX;
    }

    public static double cursorWorldZ() {
        return cursorWorldZ;
    }

    public static int cursorChunkX() {
        return AdminDivision.blockToChunk(cursorWorldX);
    }

    public static int cursorChunkZ() {
        return AdminDivision.blockToChunk(cursorWorldZ);
    }

    public static boolean isPanningMap() {
        return panScreen != null;
    }

    public static boolean canUndo() {
        return !undoStack.isEmpty();
    }

    public static List<AdminDivision> divisionsAtActiveLevel() {
        List<AdminDivision> out = new ArrayList<>();
        for (AdminDivision div : RoadStore.get().divisions()) {
            if (div != null && div.level() == activeLevel) {
                out.add(div);
            }
        }
        out.sort(Comparator.comparingInt(AdminDivision::id));
        return out;
    }

    public static AdminDivision ownerAtChunk(int cx, int cz) {
        if (selectedId > 0) {
            AdminDivision sel = RoadStore.get().division(selectedId);
            if (sel != null && sel.level() == activeLevel && sel.containsChunk(cx, cz)) {
                return sel;
            }
        }
        for (AdminDivision div : RoadStore.get().divisions()) {
            if (div != null && div.level() == activeLevel && div.containsChunk(cx, cz)) {
                return div;
            }
        }
        return null;
    }

    public static Component statusMessage() {
        if (status != null && System.currentTimeMillis() < statusUntil) {
            return status;
        }
        return null;
    }

    public static boolean statusIsError() {
        return statusError;
    }

    public static void updateCursor(double worldX, double worldZ) {
        if (!Double.isFinite(worldX) || !Double.isFinite(worldZ)) {
            return;
        }
        cursorWorldX = worldX;
        cursorWorldZ = worldZ;
        cursorValid = true;
        if (draggingLeft) {
            int cx = AdminDivision.blockToChunk(worldX);
            int cz = AdminDivision.blockToChunk(worldZ);
            if (tool == Tool.BOX) {
                boxEndCx = cx;
                boxEndCz = cz;
            } else {
                applyBrushAtChunk(cx, cz);
            }
        }
    }

    public static void beginLeftAction(boolean shiftHeld) {
        if (!active || !cursorValid) {
            return;
        }
        boolean erasing = eraseMode || shiftHeld;
        ensureValidSelection();
        if (!erasing && selectedId <= 0) {
            setStatus(Component.translatable("screen.howtogo.division_map.select_first"), true);
            return;
        }

        pushUndoSnapshot();
        pendingUndoUsed = false;
        draggingLeft = true;
        dragErasing = erasing;

        int cx = AdminDivision.blockToChunk(cursorWorldX);
        int cz = AdminDivision.blockToChunk(cursorWorldZ);
        if (tool == Tool.BOX) {
            boxStartCx = cx;
            boxEndCx = cx;
            boxStartCz = cz;
            boxEndCz = cz;
        } else {
            lastPaintedKey = Long.MIN_VALUE;
            applyBrushAtChunk(cx, cz);
        }
    }

    public static void endLeftAction() {
        if (!draggingLeft) {
            return;
        }
        draggingLeft = false;
        if (tool == Tool.BOX) {
            long count = AdminDivisionEditor.boxChunkCount(boxStartCx, boxStartCz, boxEndCx, boxEndCz);
            if (count > AdminDivisionEditor.MAX_BOX_CHUNKS) {
                setStatus(Component.translatable("screen.howtogo.division_map.box_too_large",
                        AdminDivisionEditor.MAX_BOX_CHUNKS), true);
            } else {
                List<Long> box = AdminDivisionEditor.boxChunks(
                        boxStartCx, boxStartCz, boxEndCx, boxEndCz, AdminDivisionEditor.MAX_BOX_CHUNKS);
                if (!dragErasing) {
                    AdminDivision target = selectedDivision();
                    List<Long> allowed = AdminDivisionEditor.filterFootprintToParents(
                            RoadStore.get(), target, box);
                    if (allowed.isEmpty()) {
                        showBlockedByParentStatus(target);
                    } else if (AdminDivisionEditor.applyChunks(
                            RoadStore.get(), activeLevel, selectedId, allowed, false)) {
                        pendingUndoUsed = true;
                        RoadStore.markDirty();
                        if (allowed.size() < box.size()) {
                            AdminDivision blocker = AdminDivisionEditor.blockingParentFor(
                                    RoadStore.get(), target);
                            if (blocker != null) {
                                setStatus(Component.translatable(
                                        "screen.howtogo.division_map.clipped_to_parent",
                                        allowed.size(), blocker.name()), false);
                            }
                        }
                    }
                } else if (AdminDivisionEditor.applyChunks(
                        RoadStore.get(), activeLevel, selectedId, box, true)) {
                    pendingUndoUsed = true;
                    RoadStore.markDirty();
                }
            }
        }
        lastPaintedKey = Long.MIN_VALUE;
        if (!pendingUndoUsed && !undoStack.isEmpty()) {
            undoStack.removeFirst();
        }
    }

    private static void applyBrushAtChunk(int cx, int cz) {
        long key = AdminDivision.chunkKey(cx, cz);
        if (key == lastPaintedKey) {
            return;
        }
        lastPaintedKey = key;
        List<Long> footprint = AdminDivisionEditor.brushChunks(cx, cz, brushRadius());
        if (!dragErasing) {
            AdminDivision target = selectedDivision();
            List<Long> allowed = AdminDivisionEditor.filterFootprintToParents(
                    RoadStore.get(), target, footprint);
            if (allowed.isEmpty()) {
                showBlockedByParentStatus(target);
                return;
            }
            footprint = allowed;
        }
        if (AdminDivisionEditor.applyChunks(RoadStore.get(), activeLevel, selectedId, footprint, dragErasing)) {
            pendingUndoUsed = true;
            RoadStore.markDirty();
        }
    }

    private static void showBlockedByParentStatus(AdminDivision target) {
        AdminDivision blocker = AdminDivisionEditor.blockingParentFor(RoadStore.get(), target);
        if (blocker == null) {
            return;
        }
        if (!blocker.hasArea()) {
            setStatus(Component.translatable("screen.howtogo.division_map.parent_empty", blocker.name()), true);
        } else {
            setStatus(Component.translatable("screen.howtogo.division_map.outside_parent", blocker.name()), true);
        }
    }

    public static void undo() {
        if (draggingLeft || undoStack.isEmpty()) {
            return;
        }
        RoadNetwork prev = undoStack.removeFirst();
        RoadStore.get().replaceWith(prev);
        RoadStore.markDirty();
        ensureValidSelection();
    }

    public static void beginMapPan() {
        if (panScreen != null) {
            endMapPan();
        }
        Screen screen = Screens.current();
        if (screen == null) {
            return;
        }
        double[] cursor = scaledCursor();
        panScreen = screen;
        screen.mouseClicked(cursor[0], cursor[1], MouseButton.LEFT);
    }

    public static void endMapPan() {
        Screen screen = panScreen;
        if (screen == null) {
            return;
        }
        panScreen = null;
        double[] cursor = scaledCursor();
        if (Screens.current() == screen) {
            screen.mouseReleased(cursor[0], cursor[1], MouseButton.LEFT);
        }
    }

    private static void pushUndoSnapshot() {
        undoStack.addFirst(RoadStore.get().deepCopy());
        while (undoStack.size() > MAX_UNDO) {
            undoStack.removeLast();
        }
    }

    private static void ensureValidSelection() {
        if (selectedId > 0) {
            AdminDivision current = RoadStore.get().division(selectedId);
            if (current != null && current.level() == activeLevel) {
                return;
            }
            selectedId = 0;
        }
        for (AdminDivision div : RoadStore.get().divisions()) {
            if (div != null && div.level() == activeLevel) {
                selectedId = div.id();
                return;
            }
        }
    }

    private static void setStatus(Component msg, boolean error) {
        status = msg;
        statusError = error;
        statusUntil = System.currentTimeMillis() + 3000L;
    }

    private static double[] scaledCursor() {
        Minecraft minecraft = Minecraft.getInstance();
        Window window = minecraft.getWindow();
        int rawWidth = Math.max(1, window.getScreenWidth());
        int rawHeight = Math.max(1, window.getScreenHeight());
        double x = minecraft.mouseHandler.xpos() * window.getGuiScaledWidth() / (double) rawWidth;
        double y = minecraft.mouseHandler.ypos() * window.getGuiScaledHeight() / (double) rawHeight;
        return new double[]{x, y};
    }
}
