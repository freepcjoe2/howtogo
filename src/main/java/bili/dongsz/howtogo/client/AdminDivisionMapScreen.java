package bili.dongsz.howtogo.client;

import bili.dongsz.howtogo.RoadConfig;
import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.AdminDivisionEditor;
import bili.dongsz.howtogo.road.RoadClass;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.route.Destination;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Interactive 2D chunk-assignment map for {@link AdminDivision} boundaries.
 * Displays roads, rails, places, and the 16x16 chunk grid so players can visually paint
 * or erase chunks for Region, Province, City, and District layers without typing coordinates.
 */
public final class AdminDivisionMapScreen extends Screen {

    private static final int PAD = 10;
    private static final int GAP = 6;
    private static final int HEADER_HEIGHT = 20;
    private static final int ROW_HEIGHT = 18;
    private static final int BUTTON_HEIGHT = 16;
    private static final int SMALL_BUTTON_HEIGHT = 15;
    private static final int MAP_CONTROL_SIZE = 14;
    private static final int MAP_CONTROL_GAP = 3;

    private static final double MIN_SCALE = 0.08;
    private static final double MAX_SCALE = 4.0;
    private static final double DEFAULT_SCALE = 0.75;
    private static final double ZOOM_STEP = 1.18;
    private static final float CAMERA_FOLLOW_SECONDS = 0.075F;

    private static final int[] BRUSH_RADII = {0, 1, 2};

    private final Screen parent;

    private AdminDivision.Level activeLevel = AdminDivision.Level.DISTRICT;
    private int selectedId;
    private boolean boxMode;
    private boolean eraseMode;
    private int brushIndex;
    private int listScroll;
    private String newNameDraft = "";

    private List<AdminDivision> levelDivisions = List.of();
    private EditBox newNameField;
    private List<PanelButton> levelButtons = List.of();
    private List<PanelButton> toolButtons = List.of();
    private PanelButton createButton;

    private int panelX;
    private int panelY;
    private int panelW;
    private int panelH;
    private int sidebarX;
    private int sidebarW;
    private int listY;
    private int listH;
    private int createY;
    private int mapX;
    private int mapY;
    private int mapW;
    private int mapH;

    private double centerX;
    private double centerZ;
    private double scale = DEFAULT_SCALE;
    private double targetX;
    private double targetZ;
    private double targetLogScale = Math.log(DEFAULT_SCALE);
    private boolean viewInitialised;

    private boolean painting;
    private boolean dragErasing;
    private int boxStartCx;
    private int boxStartCz;
    private int boxEndCx;
    private int boxEndCz;
    private boolean panning;
    private long lastPaintedKey = Long.MIN_VALUE;

    private Component status;
    private boolean statusError;
    private long statusUntil;
    private float open = 1.0F;
    private float surface = 1.0F;

    public AdminDivisionMapScreen(Screen parent, int initialDivisionId) {
        super(Component.translatable("screen.howtogo.division_map.title"));
        this.parent = parent;
        AdminDivision initial = initialDivisionId > 0 ? RoadStore.get().division(initialDivisionId) : null;
        if (initial != null) {
            this.activeLevel = initial.level();
            this.selectedId = initial.id();
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        if (newNameField != null) {
            newNameDraft = newNameField.getValue();
        }
        double guiScale = RoadConfig.guiMapScale();
        int scaledMaxW = Math.max(320, (int) Math.round(680 * guiScale));
        int scaledMaxH = Math.max(240, (int) Math.round(440 * guiScale));
        panelW = Math.min(this.width - 16, scaledMaxW);
        panelH = Math.min(this.height - 16, scaledMaxH);
        panelX = (this.width - panelW) / 2;
        panelY = (this.height - panelH) / 2;

        sidebarX = panelX + PAD;
        sidebarW = Math.max(120, Math.min(168, panelW / 3));
        int contentTop = panelY + PAD + HEADER_HEIGHT;

        mapX = sidebarX + sidebarW + GAP;
        mapY = contentTop;
        mapW = Math.max(80, panelX + panelW - PAD - mapX);
        mapH = Math.max(80, panelY + panelH - PAD - mapY);

        int backY = panelY + panelH - PAD - BUTTON_HEIGHT;
        int brushY = backY - 4 - SMALL_BUTTON_HEIGHT;
        int modeY = brushY - 4 - SMALL_BUTTON_HEIGHT;
        int toolY = modeY - 4 - SMALL_BUTTON_HEIGHT;
        createY = toolY - 6 - 16;
        listY = contentTop + 12;
        listH = Math.max(ROW_HEIGHT * 2, createY - 6 - listY);

        reloadLevelDivisions();
        clampListScroll();

        int newBtnW = 36;
        int nameW = Math.max(48, sidebarW - newBtnW - 4);
        newNameField = new EditBox(this.font, sidebarX, createY, nameW, 16,
                Component.translatable("screen.howtogo.divisions.name"));
        newNameField.setMaxLength(32);
        newNameField.setHint(Component.translatable("screen.howtogo.division_map.new_hint"));
        newNameField.setValue(newNameDraft);
        addRenderableWidget(newNameField);

        createButton = new PanelButton(sidebarX + nameW + 4, createY, newBtnW, 16,
                Component.translatable("screen.howtogo.division_map.create_btn"),
                PanelButton.Kind.PRIMARY, this::createQuickDivision);

        buildLevelButtons();
        buildToolButtons(toolY, modeY, brushY, backY);

        if (!viewInitialised) {
            viewInitialised = true;
            AdminDivision focus = selectedId > 0 ? RoadStore.get().division(selectedId) : null;
            if (focus != null && focus.hasArea()) {
                centerX = (focus.minX() + focus.maxX()) * 0.5;
                centerZ = (focus.minZ() + focus.maxZ()) * 0.5;
            } else {
                var player = Minecraft.getInstance().player;
                centerX = player != null ? player.getX() : 0.0;
                centerZ = player != null ? player.getZ() : 0.0;
            }
        }
        targetX = centerX;
        targetZ = centerZ;
        targetLogScale = Math.log(scale);
    }

    private void buildLevelButtons() {
        AdminDivision.Level[] levels = AdminDivision.Level.values();
        List<PanelButton> built = new ArrayList<>(levels.length);
        int gap = 3;
        int totalW = 0;
        int[] widths = new int[levels.length];
        Component[] labels = new Component[levels.length];
        for (int i = 0; i < levels.length; i++) {
            labels[i] = Component.translatable("screen.howtogo.divisions.level." + levels[i].id());
            widths[i] = Math.max(38, font.width(labels[i].getString()) + 10);
            totalW += widths[i];
            if (i > 0) {
                totalW += gap;
            }
        }
        int x = panelX + panelW - PAD - totalW;
        int y = panelY + PAD - 2;
        for (int i = 0; i < levels.length; i++) {
            AdminDivision.Level level = levels[i];
            built.add(new PanelButton(x, y, widths[i], 15, labels[i],
                    level == activeLevel ? PanelButton.Kind.PRIMARY : PanelButton.Kind.NEUTRAL,
                    () -> switchLevel(level)));
            x += widths[i] + gap;
        }
        levelButtons = built;
    }

    private void buildToolButtons(int toolY, int modeY, int brushY, int backY) {
        int half = (sidebarW - 4) / 2;
        int brushRadius = BRUSH_RADII[brushIndex];
        int side = brushRadius * 2 + 1;
        Component brushLabel = Component.translatable("screen.howtogo.division_map.brush",
                side, side);
        toolButtons = List.of(
                new PanelButton(sidebarX, toolY, half, SMALL_BUTTON_HEIGHT,
                        Component.translatable("screen.howtogo.division_map.tool_brush"),
                        !boxMode ? PanelButton.Kind.PRIMARY : PanelButton.Kind.NEUTRAL,
                        () -> setBoxMode(false)),
                new PanelButton(sidebarX + half + 4, toolY, sidebarW - half - 4, SMALL_BUTTON_HEIGHT,
                        Component.translatable("screen.howtogo.division_map.tool_box"),
                        boxMode ? PanelButton.Kind.PRIMARY : PanelButton.Kind.NEUTRAL,
                        () -> setBoxMode(true)),
                new PanelButton(sidebarX, modeY, half, SMALL_BUTTON_HEIGHT,
                        Component.translatable("screen.howtogo.division_map.paint"),
                        !eraseMode ? PanelButton.Kind.PRIMARY : PanelButton.Kind.NEUTRAL,
                        () -> setEraseMode(false)),
                new PanelButton(sidebarX + half + 4, modeY, sidebarW - half - 4, SMALL_BUTTON_HEIGHT,
                        Component.translatable("screen.howtogo.division_map.erase"),
                        eraseMode ? PanelButton.Kind.DANGER : PanelButton.Kind.NEUTRAL,
                        () -> setEraseMode(true)),
                new PanelButton(sidebarX, brushY, sidebarW, SMALL_BUTTON_HEIGHT,
                        brushLabel, PanelButton.Kind.NEUTRAL, this::cycleBrush),
                new PanelButton(sidebarX, backY, sidebarW, BUTTON_HEIGHT,
                        Component.translatable("screen.howtogo.settings.back"),
                        PanelButton.Kind.NEUTRAL, this::onClose)
        );
    }

    private void switchLevel(AdminDivision.Level level) {
        if (activeLevel == level) {
            return;
        }
        activeLevel = level;
        selectedId = 0;
        listScroll = 0;
        rebuildUi();
    }

    private void setBoxMode(boolean box) {
        boxMode = box;
        rebuildUi();
    }

    private void setEraseMode(boolean erase) {
        eraseMode = erase;
        rebuildUi();
    }

    private void cycleBrush() {
        brushIndex = (brushIndex + 1) % BRUSH_RADII.length;
        rebuildUi();
    }

    private void rebuildUi() {
        clearWidgets();
        init();
    }

    private void reloadLevelDivisions() {
        List<AdminDivision> matching = new ArrayList<>();
        for (AdminDivision div : RoadStore.get().divisions()) {
            if (div != null && div.level() == activeLevel) {
                matching.add(div);
            }
        }
        matching.sort(Comparator.comparingInt(AdminDivision::id));
        levelDivisions = matching;

        if (selectedId > 0) {
            boolean found = false;
            for (AdminDivision div : matching) {
                if (div.id() == selectedId) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                selectedId = 0;
            }
        }
        if (selectedId == 0 && !matching.isEmpty()) {
            selectedId = matching.get(0).id();
        }
    }

    private void createQuickDivision() {
        String name = newNameField != null ? newNameField.getValue().strip() : "";
        if (name.isEmpty()) {
            setStatus(Component.translatable("screen.howtogo.divisions.error_name"), true);
            return;
        }
        RoadNetwork net = RoadStore.get();
        int id = net.allocateDivisionId();
        AdminDivision created = AdminDivision.ofChunks(id, activeLevel, name, 0, Set.of());
        net.putDivision(created);
        RoadStore.markDirty();
        selectedId = id;
        eraseMode = false;
        newNameDraft = "";
        if (newNameField != null) {
            newNameField.setValue("");
        }
        setStatus(Component.translatable("screen.howtogo.divisions.saved", name), false);
        rebuildUi();
    }

    private int visibleRows() {
        return Math.max(1, listH / ROW_HEIGHT);
    }

    private void clampListScroll() {
        int max = Math.max(0, levelDivisions.size() - visibleRows());
        listScroll = Mth.clamp(listScroll, 0, max);
    }

    private void setStatus(Component msg, boolean error) {
        status = msg;
        statusError = error;
        statusUntil = System.currentTimeMillis() + 3000L;
    }

    private boolean insideMap(double mouseX, double mouseY) {
        return mouseX >= mapX && mouseX < mapX + mapW && mouseY >= mapY && mouseY < mapY + mapH;
    }

    private double worldXAt(double screenX) {
        return centerX + (screenX - (mapX + mapW / 2.0)) / scale;
    }

    private double worldZAt(double screenY) {
        return centerZ + (screenY - (mapY + mapH / 2.0)) / scale;
    }

    private double screenX(double worldX) {
        return mapX + mapW / 2.0 + (worldX - centerX) * scale;
    }

    private double screenY(double worldZ) {
        return mapY + mapH / 2.0 + (worldZ - centerZ) * scale;
    }

    private void zoomAtCenter(double factor) {
        double next = Mth.clamp(Math.exp(targetLogScale) * factor, MIN_SCALE, MAX_SCALE);
        targetLogScale = Math.log(next);
    }

    private void recenterOnPlayer() {
        var player = Minecraft.getInstance().player;
        if (player != null) {
            targetX = player.getX();
            targetZ = player.getZ();
        }
        targetLogScale = Math.log(DEFAULT_SCALE);
    }

    private int mapControlX(int index) {
        int totalW = MAP_CONTROL_SIZE * 3 + MAP_CONTROL_GAP * 2;
        return mapX + mapW - 4 - totalW + index * (MAP_CONTROL_SIZE + MAP_CONTROL_GAP);
    }

    private int mapControlY() {
        return mapY + 4;
    }

    private boolean handleMapControlClick(double mouseX, double mouseY) {
        int cy = mapControlY();
        if (mouseY < cy || mouseY >= cy + MAP_CONTROL_SIZE) {
            return false;
        }
        for (int i = 0; i < 3; i++) {
            int cx = mapControlX(i);
            if (mouseX >= cx && mouseX < cx + MAP_CONTROL_SIZE) {
                switch (i) {
                    case 0 -> zoomAtCenter(1.0 / ZOOM_STEP);
                    case 1 -> zoomAtCenter(ZOOM_STEP);
                    case 2 -> recenterOnPlayer();
                }
                return true;
            }
        }
        return false;
    }

    private AdminDivision selectedDivision() {
        if (selectedId <= 0) {
            return null;
        }
        AdminDivision div = RoadStore.get().division(selectedId);
        return div != null && div.level() == activeLevel ? div : null;
    }

    private AdminDivision selectedParent() {
        return AdminDivisionEditor.directParent(RoadStore.get(), selectedDivision());
    }

    private void showBlockedByParentStatus(AdminDivision target) {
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

    private void applyBrushAtScreenPos(double mouseX, double mouseY) {
        if (!insideMap(mouseX, mouseY)) {
            return;
        }
        int cx = AdminDivision.blockToChunk(worldXAt(mouseX));
        int cz = AdminDivision.blockToChunk(worldZAt(mouseY));
        long centerKey = AdminDivision.chunkKey(cx, cz);
        if (centerKey == lastPaintedKey) {
            return;
        }
        lastPaintedKey = centerKey;

        boolean erasing = eraseMode || Screen.hasShiftDown();
        if (!erasing && selectedId <= 0) {
            setStatus(Component.translatable("screen.howtogo.division_map.select_first"), true);
            return;
        }
        List<Long> footprint = AdminDivisionEditor.brushChunks(cx, cz, BRUSH_RADII[brushIndex]);
        if (!erasing) {
            AdminDivision target = selectedDivision();
            List<Long> allowed = AdminDivisionEditor.filterFootprintToParents(
                    RoadStore.get(), target, footprint);
            if (allowed.isEmpty()) {
                showBlockedByParentStatus(target);
                return;
            }
            footprint = allowed;
        }
        if (AdminDivisionEditor.applyChunks(RoadStore.get(), activeLevel, selectedId, footprint, erasing)) {
            RoadStore.markDirty();
            reloadLevelDivisions();
        }
    }

    private static int baseColorFor(AdminDivision div) {
        return AdminDivisionEditor.colorRgbFor(div.id());
    }

    private static int withAlpha(int rgb, int alpha) {
        return (Mth.clamp(alpha, 0, 255) << 24) | (rgb & 0xFFFFFF);
    }

    private AdminDivision ownerAtChunk(int cx, int cz) {
        if (selectedId > 0) {
            AdminDivision sel = RoadStore.get().division(selectedId);
            if (sel != null && sel.level() == activeLevel && sel.containsChunk(cx, cz)) {
                return sel;
            }
        }
        for (AdminDivision div : levelDivisions) {
            if (div.containsChunk(cx, cz)) {
                return div;
            }
        }
        return null;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == MouseButton.LEFT) {
            for (PanelButton btn : levelButtons) {
                if (btn.click(mouseX, mouseY)) {
                    return true;
                }
            }
            if (createButton != null && createButton.click(mouseX, mouseY)) {
                return true;
            }
            for (PanelButton btn : toolButtons) {
                if (btn.click(mouseX, mouseY)) {
                    return true;
                }
            }
            if (mouseX >= sidebarX && mouseX < sidebarX + sidebarW
                    && mouseY >= listY && mouseY < listY + listH) {
                int index = listScroll + (int) ((mouseY - listY) / ROW_HEIGHT);
                if (index >= 0 && index < levelDivisions.size()) {
                    selectedId = levelDivisions.get(index).id();
                    return true;
                }
            }
            if (insideMap(mouseX, mouseY)) {
                if (handleMapControlClick(mouseX, mouseY)) {
                    return true;
                }
                dragErasing = eraseMode || Screen.hasShiftDown();
                if (!dragErasing && selectedId <= 0) {
                    setStatus(Component.translatable("screen.howtogo.division_map.select_first"), true);
                    return true;
                }
                painting = true;
                if (boxMode) {
                    boxStartCx = AdminDivision.blockToChunk(worldXAt(mouseX));
                    boxStartCz = AdminDivision.blockToChunk(worldZAt(mouseY));
                    boxEndCx = boxStartCx;
                    boxEndCz = boxStartCz;
                } else {
                    lastPaintedKey = Long.MIN_VALUE;
                    applyBrushAtScreenPos(mouseX, mouseY);
                }
                return true;
            }
        } else if ((button == MouseButton.RIGHT || button == InputConstants.MOUSE_BUTTON_MIDDLE)
                && insideMap(mouseX, mouseY)) {
            panning = true;
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (panning && (button == MouseButton.RIGHT || button == InputConstants.MOUSE_BUTTON_MIDDLE)) {
            centerX -= dragX / scale;
            centerZ -= dragY / scale;
            targetX = centerX;
            targetZ = centerZ;
            return true;
        }
        if (painting && button == MouseButton.LEFT) {
            if (boxMode) {
                if (insideMap(mouseX, mouseY)) {
                    boxEndCx = AdminDivision.blockToChunk(worldXAt(mouseX));
                    boxEndCz = AdminDivision.blockToChunk(worldZAt(mouseY));
                }
            } else {
                applyBrushAtScreenPos(mouseX, mouseY);
            }
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (button == MouseButton.LEFT && painting) {
            painting = false;
            lastPaintedKey = Long.MIN_VALUE;
            if (boxMode) {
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
                            RoadStore.markDirty();
                            reloadLevelDivisions();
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
                        RoadStore.markDirty();
                        reloadLevelDivisions();
                    }
                }
            }
            return true;
        }
        if ((button == MouseButton.RIGHT || button == InputConstants.MOUSE_BUTTON_MIDDLE) && panning) {
            panning = false;
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollY) {
        if (scrollY == 0) {
            return super.mouseScrolled(mouseX, mouseY, scrollY);
        }
        if (mouseX >= sidebarX && mouseX < sidebarX + sidebarW
                && mouseY >= listY && mouseY < listY + listH) {
            int max = Math.max(0, levelDivisions.size() - visibleRows());
            int next = Mth.clamp(listScroll - (int) Math.signum(scrollY), 0, max);
            if (next != listScroll) {
                listScroll = next;
                return true;
            }
            return true;
        }
        if (insideMap(mouseX, mouseY)) {
            double worldX = worldXAt(mouseX);
            double worldZ = worldZAt(mouseY);
            double next = Mth.clamp(Math.exp(targetLogScale) * Math.pow(ZOOM_STEP, scrollY),
                    MIN_SCALE, MAX_SCALE);
            targetLogScale = Math.log(next);
            targetX = worldX - (mouseX - (mapX + mapW / 2.0)) / next;
            targetZ = worldZ - (mouseY - (mapY + mapH / 2.0)) / next;
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollY);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if ((keyCode == InputConstants.KEY_RETURN || keyCode == InputConstants.KEY_NUMPADENTER)
                && newNameField != null && newNameField.isFocused()) {
            createQuickDivision();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void onClose() {
        Screens.set(parent);
    }

    @Override
    public void renderBackground(GuiGraphics graphics) {
    }

    private void stepCamera() {
        if (!UiMotion.on() || panning) {
            centerX = targetX;
            centerZ = targetZ;
            scale = Math.exp(targetLogScale);
            return;
        }
        centerX = UiMotion.chase(centerX, targetX, CAMERA_FOLLOW_SECONDS, 0.01);
        centerZ = UiMotion.chase(centerZ, targetZ, CAMERA_FOLLOW_SECONDS, 0.01);
        scale = Math.exp(UiMotion.chase(Math.log(scale), targetLogScale, CAMERA_FOLLOW_SECONDS, 0.001));
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        UiMotion.ScreenState motion = UiMotion.of(this);
        open = motion.opacity();
        surface = motion.surface();
        stepCamera();

        UiMotion.pushFrame(graphics, 0.0F, motion.offsetY(UiMotion.RISE, UiMotion.FALL));
        graphics.fill(-UiMotion.SCRIM_MARGIN, -UiMotion.SCRIM_MARGIN,
                this.width + UiMotion.SCRIM_MARGIN, this.height + UiMotion.SCRIM_MARGIN,
                UiMotion.fade(UiTheme.dim(), surface));
        HudDraw.fillRounded(graphics, panelX, panelY, panelX + panelW, panelY + panelH, 5,
                UiMotion.fade(UiTheme.panel(), surface));
        HudDraw.outlineRounded(graphics, panelX, panelY, panelX + panelW, panelY + panelH, 5,
                UiMotion.fade(UiTheme.panelEdge(), surface));

        graphics.drawString(font, this.title, panelX + PAD, panelY + PAD,
                UiMotion.fade(UiTheme.title(), open), false);
        graphics.drawString(font,
                Component.translatable("screen.howtogo.divisions.level." + activeLevel.id()),
                sidebarX, listY - 11, UiMotion.fade(UiTheme.header(), open), false);

        drawSidebarList(graphics, mouseX, mouseY);
        super.render(graphics, mouseX, mouseY, partialTick);

        for (PanelButton btn : levelButtons) {
            btn.render(graphics, font, mouseX, mouseY);
        }
        if (createButton != null) {
            createButton.render(graphics, font, mouseX, mouseY);
        }
        for (PanelButton btn : toolButtons) {
            btn.render(graphics, font, mouseX, mouseY);
        }

        drawMap(graphics, mouseX, mouseY);
        drawMapOverlayText(graphics, mouseX, mouseY);
        UiMotion.popFrame(graphics);
    }

    private void drawSidebarList(GuiGraphics graphics, int mouseX, int mouseY) {
        if (levelDivisions.isEmpty()) {
            graphics.drawString(font,
                    PlaceText.ellipsis(font,
                            Component.translatable("screen.howtogo.division_map.empty_level").getString(),
                            sidebarW - 4),
                    sidebarX + 2, listY + 4, UiMotion.fade(UiTheme.textMuted(), open), false);
            return;
        }
        int maxIndex = Math.min(levelDivisions.size(), listScroll + visibleRows());
        for (int i = listScroll; i < maxIndex; i++) {
            AdminDivision div = levelDivisions.get(i);
            int rowY = listY + (i - listScroll) * ROW_HEIGHT;
            boolean hovered = mouseX >= sidebarX && mouseX < sidebarX + sidebarW
                    && mouseY >= rowY && mouseY < rowY + ROW_HEIGHT;
            boolean selected = div.id() == selectedId;
            if (selected || hovered) {
                int bg = selected ? UiTheme.rowActiveTint() : UiTheme.rowHoverTint();
                graphics.fill(sidebarX, rowY, sidebarX + sidebarW, rowY + ROW_HEIGHT - 1,
                        UiMotion.fade(bg, open));
            }
            int swatch = UiMotion.fade(withAlpha(baseColorFor(div), 255), open);
            graphics.fill(sidebarX + 3, rowY + 5, sidebarX + 10, rowY + 12, swatch);

            String countText = div.hasChunks()
                    ? Component.translatable("screen.howtogo.division_map.count_chunks",
                            div.chunkCount()).getString()
                    : (div.hasArea()
                            ? Component.translatable("screen.howtogo.division_map.count_rect").getString()
                            : "0");
            int countW = font.width(countText);
            int nameMaxW = Math.max(24, sidebarW - 18 - countW);
            graphics.drawString(font, PlaceText.ellipsis(font, div.name(), nameMaxW),
                    sidebarX + 13, rowY + 5, UiMotion.fade(UiTheme.textStrong(), open), false);
            graphics.drawString(font, countText, sidebarX + sidebarW - 3 - countW, rowY + 5,
                    UiMotion.fade(UiTheme.textMuted(), open), false);
        }
    }

    private void drawMap(GuiGraphics graphics, int mouseX, int mouseY) {
        int edge = UiMotion.fade(UiTheme.mapEdge(), surface);
        graphics.fill(mapX, mapY, mapX + mapW, mapY + mapH,
                UiMotion.fade(UiTheme.mapBackdrop(), surface));
        graphics.fill(mapX, mapY, mapX + mapW, mapY + 1, edge);
        graphics.fill(mapX, mapY + mapH - 1, mapX + mapW, mapY + mapH, edge);
        graphics.fill(mapX, mapY, mapX + 1, mapY + mapH, edge);
        graphics.fill(mapX + mapW - 1, mapY, mapX + mapW, mapY + mapH, edge);

        int clipL = mapX + 1;
        int clipT = mapY + 1;
        int clipR = mapX + mapW - 1;
        int clipB = mapY + mapH - 1;

        double worldLeft = worldXAt(clipL);
        double worldRight = worldXAt(clipR);
        double worldTop = worldZAt(clipT);
        double worldBottom = worldZAt(clipB);

        HudDraw.Drawing drawing = HudDraw.beginBlock(graphics);
        HudDraw.VertexSink sink = drawing.sink;

        // 1. Selected parent boundary reference + chunk-backed / legacy polygon divisions at active level.
        AdminDivision parentDiv = selectedParent();
        if (parentDiv != null && parentDiv.hasArea()) {
            int parentRgb = 0xFACC15;
            int parentFill = withAlpha(parentRgb, (int) (26 * open));
            int parentBorderAlpha = (int) (225 * open);
            int parentBorder = withAlpha(parentRgb, parentBorderAlpha);
            double parentBorderHalf = 1.4;
            if (parentDiv.hasChunks()) {
                for (long key : parentDiv.chunks()) {
                    int cx = AdminDivision.chunkX(key);
                    int cz = AdminDivision.chunkZ(key);
                    double x1 = cx * 16.0;
                    double z1 = cz * 16.0;
                    double x2 = x1 + 16.0;
                    double z2 = z1 + 16.0;
                    if (x2 < worldLeft || x1 > worldRight || z2 < worldTop || z1 > worldBottom) {
                        continue;
                    }
                    double sx1 = screenX(x1);
                    double sy1 = screenY(z1);
                    double sx2 = screenX(x2);
                    double sy2 = screenY(z2);
                    emitClippedRect(sink, sx1, sy1, sx2, sy2, parentFill, clipL, clipT, clipR, clipB);

                    if (!parentDiv.hasChunk(cx, cz - 1)) {
                        emitClippedLine(sink, sx1, sy1, sx2, sy1, parentBorderHalf, parentBorder,
                                parentBorderAlpha, clipL, clipT, clipR, clipB);
                    }
                    if (!parentDiv.hasChunk(cx, cz + 1)) {
                        emitClippedLine(sink, sx1, sy2, sx2, sy2, parentBorderHalf, parentBorder,
                                parentBorderAlpha, clipL, clipT, clipR, clipB);
                    }
                    if (!parentDiv.hasChunk(cx - 1, cz)) {
                        emitClippedLine(sink, sx1, sy1, sx1, sy2, parentBorderHalf, parentBorder,
                                parentBorderAlpha, clipL, clipT, clipR, clipB);
                    }
                    if (!parentDiv.hasChunk(cx + 1, cz)) {
                        emitClippedLine(sink, sx2, sy1, sx2, sy2, parentBorderHalf, parentBorder,
                                parentBorderAlpha, clipL, clipT, clipR, clipB);
                    }
                }
            } else {
                double sx1 = screenX(parentDiv.minX());
                double sy1 = screenY(parentDiv.minZ());
                double sx2 = screenX(parentDiv.maxX() + 1.0);
                double sy2 = screenY(parentDiv.maxZ() + 1.0);
                emitClippedRect(sink, sx1, sy1, sx2, sy2, parentFill, clipL, clipT, clipR, clipB);
                emitClippedLine(sink, sx1, sy1, sx2, sy1, parentBorderHalf, parentBorder,
                        parentBorderAlpha, clipL, clipT, clipR, clipB);
                emitClippedLine(sink, sx1, sy2, sx2, sy2, parentBorderHalf, parentBorder,
                        parentBorderAlpha, clipL, clipT, clipR, clipB);
                emitClippedLine(sink, sx1, sy1, sx1, sy2, parentBorderHalf, parentBorder,
                        parentBorderAlpha, clipL, clipT, clipR, clipB);
                emitClippedLine(sink, sx2, sy1, sx2, sy2, parentBorderHalf, parentBorder,
                        parentBorderAlpha, clipL, clipT, clipR, clipB);
            }
        }

        for (AdminDivision div : levelDivisions) {
            int rgb = baseColorFor(div);
            boolean selected = div.id() == selectedId;
            int fillAlpha = (int) ((selected ? 110 : 62) * open);
            int borderAlpha = (int) ((selected ? 235 : 165) * open);
            int fillArgb = withAlpha(rgb, fillAlpha);
            int borderArgb = withAlpha(rgb, borderAlpha);

            if (div.hasChunks()) {
                for (long key : div.chunks()) {
                    int cx = AdminDivision.chunkX(key);
                    int cz = AdminDivision.chunkZ(key);
                    double x1 = cx * 16.0;
                    double z1 = cz * 16.0;
                    double x2 = x1 + 16.0;
                    double z2 = z1 + 16.0;
                    if (x2 < worldLeft || x1 > worldRight || z2 < worldTop || z1 > worldBottom) {
                        continue;
                    }
                    double sx1 = screenX(x1);
                    double sy1 = screenY(z1);
                    double sx2 = screenX(x2);
                    double sy2 = screenY(z2);
                    emitClippedRect(sink, sx1, sy1, sx2, sy2, fillArgb, clipL, clipT, clipR, clipB);

                    double borderHalf = selected ? 0.9 : 0.6;
                    if (!div.hasChunk(cx, cz - 1)) {
                        emitClippedLine(sink, sx1, sy1, sx2, sy1, borderHalf, borderArgb, borderAlpha,
                                clipL, clipT, clipR, clipB);
                    }
                    if (!div.hasChunk(cx, cz + 1)) {
                        emitClippedLine(sink, sx1, sy2, sx2, sy2, borderHalf, borderArgb, borderAlpha,
                                clipL, clipT, clipR, clipB);
                    }
                    if (!div.hasChunk(cx - 1, cz)) {
                        emitClippedLine(sink, sx1, sy1, sx1, sy2, borderHalf, borderArgb, borderAlpha,
                                clipL, clipT, clipR, clipB);
                    }
                    if (!div.hasChunk(cx + 1, cz)) {
                        emitClippedLine(sink, sx2, sy1, sx2, sy2, borderHalf, borderArgb, borderAlpha,
                                clipL, clipT, clipR, clipB);
                    }
                }
            } else if (div.hasArea()) {
                double sx1 = screenX(div.minX());
                double sy1 = screenY(div.minZ());
                double sx2 = screenX(div.maxX() + 1.0);
                double sy2 = screenY(div.maxZ() + 1.0);
                emitClippedRect(sink, sx1, sy1, sx2, sy2, withAlpha(rgb, (int) (46 * open)),
                        clipL, clipT, clipR, clipB);
                double borderHalf = selected ? 1.0 : 0.65;
                emitClippedLine(sink, sx1, sy1, sx2, sy1, borderHalf, borderArgb, borderAlpha,
                        clipL, clipT, clipR, clipB);
                emitClippedLine(sink, sx1, sy2, sx2, sy2, borderHalf, borderArgb, borderAlpha,
                        clipL, clipT, clipR, clipB);
                emitClippedLine(sink, sx1, sy1, sx1, sy2, borderHalf, borderArgb, borderAlpha,
                        clipL, clipT, clipR, clipB);
                emitClippedLine(sink, sx2, sy1, sx2, sy2, borderHalf, borderArgb, borderAlpha,
                        clipL, clipT, clipR, clipB);
            }
        }

        // 2. 16x16 chunk grid lines when chunks are large enough on screen.
        if (16.0 * scale >= 5.0) {
            int gridAlpha = (int) (0x2A * open);
            int gridColor = withAlpha(UiTheme.light() ? 0x000000 : 0xFFFFFF, gridAlpha);
            int loCx = AdminDivision.blockToChunk(worldLeft);
            int hiCx = AdminDivision.blockToChunk(worldRight) + 1;
            int loCz = AdminDivision.blockToChunk(worldTop);
            int hiCz = AdminDivision.blockToChunk(worldBottom) + 1;
            for (int cx = loCx; cx <= hiCx; cx++) {
                double gx = screenX(cx * 16.0);
                if (gx >= clipL && gx <= clipR) {
                    HudDraw.emitLine(sink, gx, clipT, gx, clipB, 0.5, gridColor, gridAlpha);
                }
            }
            for (int cz = loCz; cz <= hiCz; cz++) {
                double gy = screenY(cz * 16.0);
                if (gy >= clipT && gy <= clipB) {
                    HudDraw.emitLine(sink, clipL, gy, clipR, gy, 0.5, gridColor, gridAlpha);
                }
            }
        }

        // 3. Roads, rails, and places for geographic reference.
        int stroke = (int) (0xB8 * open);
        double m00 = scale;
        double m02 = mapX + mapW / 2.0 - centerX * scale;
        double m11 = scale;
        double m12 = mapY + mapH / 2.0 - centerZ * scale;
        HudDraw.emitNetwork(sink, RoadStore.get(), m00, 0, m02, 0, m11, m12,
                1.6, stroke, clipL, clipT, clipR, clipB, AdminDivisionMapScreen::roadHalfWidth);
        HudDraw.emitNetwork(sink, RailTrackStore.network(), m00, 0, m02, 0, m11, m12,
                1.6, stroke, clipL, clipT, clipR, clipB, AdminDivisionMapScreen::roadHalfWidth);

        for (Destination place : Destinations.places()) {
            double px = screenX(place.x());
            double py = screenY(place.z());
            if (px >= clipL && px < clipR && py >= clipT && py < clipB) {
                HudDraw.emitPlaceMarker(sink, px, py, 2.0, UiMotion.fade(UiTheme.place(), open));
            }
        }

        drawPlayerArrow(sink, clipL, clipT, clipR, clipB);

        // 4. Hovered brush or active box footprint preview.
        if ((painting && boxMode) || insideMap(mouseX, mouseY)) {
            int minCx;
            int maxCx;
            int minCz;
            int maxCz;
            boolean erasing;
            if (painting && boxMode) {
                minCx = Math.min(boxStartCx, boxEndCx);
                maxCx = Math.max(boxStartCx, boxEndCx);
                minCz = Math.min(boxStartCz, boxEndCz);
                maxCz = Math.max(boxStartCz, boxEndCz);
                erasing = dragErasing;
            } else {
                int cx = AdminDivision.blockToChunk(worldXAt(mouseX));
                int cz = AdminDivision.blockToChunk(worldZAt(mouseY));
                int radius = boxMode ? 0 : BRUSH_RADII[brushIndex];
                minCx = cx - radius;
                maxCx = cx + radius;
                minCz = cz - radius;
                maxCz = cz + radius;
                erasing = eraseMode || Screen.hasShiftDown();
            }
            double sx1 = screenX(minCx * 16.0);
            double sy1 = screenY(minCz * 16.0);
            double sx2 = screenX((maxCx + 1) * 16.0);
            double sy2 = screenY((maxCz + 1) * 16.0);
            int baseCursorColor = erasing ? UiTheme.danger() : UiTheme.accent();
            if (!erasing && !AdminDivisionEditor.hasAllowedChunk(
                    RoadStore.get(), selectedDivision(), minCx, maxCx, minCz, maxCz)) {
                baseCursorColor = UiTheme.error();
            }
            int cursorArgb = UiMotion.fade(baseCursorColor, open);
            int cursorAlpha = (cursorArgb >>> 24) & 0xFF;
            if (painting && boxMode) {
                emitClippedRect(sink, sx1, sy1, sx2, sy2,
                        withAlpha(cursorArgb, (int) (80 * open)),
                        clipL, clipT, clipR, clipB);
            }
            emitClippedLine(sink, sx1, sy1, sx2, sy1, 1.0, cursorArgb, cursorAlpha, clipL, clipT, clipR, clipB);
            emitClippedLine(sink, sx1, sy2, sx2, sy2, 1.0, cursorArgb, cursorAlpha, clipL, clipT, clipR, clipB);
            emitClippedLine(sink, sx1, sy1, sx1, sy2, 1.0, cursorArgb, cursorAlpha, clipL, clipT, clipR, clipB);
            emitClippedLine(sink, sx2, sy1, sx2, sy2, 1.0, cursorArgb, cursorAlpha, clipL, clipT, clipR, clipB);
        }

        HudDraw.endBlock(graphics, drawing);
    }

    private void drawMapOverlayText(GuiGraphics graphics, int mouseX, int mouseY) {
        // Division labels centered in their bounds when inside map viewport.
        for (AdminDivision div : levelDivisions) {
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
            int sx = (int) Math.round(screenX(cxWorld));
            int sy = (int) Math.round(screenY(czWorld));
            int tw = font.width(div.name());
            int lx = sx - tw / 2;
            int ly = sy - 4;
            if (lx >= mapX + 4 && lx + tw <= mapX + mapW - 4 && ly >= mapY + 18 && ly <= mapY + mapH - 24) {
                graphics.drawString(font, div.name(), lx, ly,
                        UiMotion.fade(UiTheme.mapLabelStrong(), open), true);
            }
        }

        // Top-right map zoom / recenter pills.
        int cy = mapControlY();
        String[] symbols = {"-", "+", "◎"};
        int textY = cy + (MAP_CONTROL_SIZE - 8) / 2;
        for (int i = 0; i < 3; i++) {
            int cx = mapControlX(i);
            boolean hovered = mouseX >= cx && mouseX < cx + MAP_CONTROL_SIZE
                    && mouseY >= cy && mouseY < cy + MAP_CONTROL_SIZE;
            HudDraw.fillRounded(graphics, cx, cy, cx + MAP_CONTROL_SIZE, cy + MAP_CONTROL_SIZE, 2,
                    UiMotion.fade(hovered ? UiTheme.buttonHover() : UiTheme.mapButton(), open));
            int sw = font.width(symbols[i]);
            graphics.drawString(font, symbols[i], cx + (MAP_CONTROL_SIZE - sw) / 2, textY,
                    UiMotion.fade(UiTheme.icon(), open), false);
        }
        String zoomText = Math.round((scale / DEFAULT_SCALE) * 100.0) + "%";
        int zoomW = font.width(zoomText);
        int zoomX = mapControlX(0) - MAP_CONTROL_GAP - zoomW - 2;
        if (zoomX > mapX + 4) {
            graphics.drawString(font, zoomText, zoomX, textY,
                    UiMotion.fade(UiTheme.textMuted(), open), false);
        }

        // Bottom status / hover readout inside map frame.
        Component bottomMsg;
        int bottomColor;
        if (status != null && System.currentTimeMillis() < statusUntil) {
            bottomMsg = status;
            bottomColor = statusError ? UiTheme.error() : UiTheme.okSoft();
        } else if (insideMap(mouseX, mouseY)) {
            double wx = worldXAt(mouseX);
            double wz = worldZAt(mouseY);
            int cx = AdminDivision.blockToChunk(wx);
            int cz = AdminDivision.blockToChunk(wz);
            boolean erasingNow = eraseMode || Screen.hasShiftDown();
            AdminDivision blocker = !erasingNow
                    ? AdminDivisionEditor.blockingAncestorAt(RoadStore.get(), selectedDivision(), cx, cz)
                    : null;
            if (blocker != null) {
                bottomMsg = Component.translatable("screen.howtogo.division_map.hover_outside_parent",
                        cx, cz, blocker.name());
                bottomColor = UiTheme.error();
            } else {
                AdminDivision owner = ownerAtChunk(cx, cz);
                String ownerName = owner != null
                        ? owner.name()
                        : Component.translatable("screen.howtogo.division_map.unassigned").getString();
                bottomMsg = Component.translatable("screen.howtogo.division_map.hover",
                        cx, cz, (int) Math.floor(wx), (int) Math.floor(wz), ownerName);
                bottomColor = UiTheme.textStrong();
            }
        } else {
            bottomMsg = Component.translatable("screen.howtogo.division_map.hint");
            bottomColor = UiTheme.textMuted();
        }
        graphics.drawString(font, PlaceText.ellipsis(font, bottomMsg.getString(), mapW - 8),
                mapX + 4, mapY + mapH - 11, UiMotion.fade(bottomColor, open), true);
    }

    private void drawPlayerArrow(HudDraw.VertexSink sink, int clipL, int clipT, int clipR, int clipB) {
        var player = Minecraft.getInstance().player;
        if (player == null) {
            return;
        }
        double sx = screenX(player.getX());
        double sy = screenY(player.getZ());
        if (sx < clipL || sx >= clipR || sy < clipT || sy >= clipB) {
            return;
        }
        double yaw = Math.toRadians(player.getYRot());
        double fx = -Math.sin(yaw);
        double fz = Math.cos(yaw);
        double px = -fz;
        double pz = fx;
        HudDraw.emitTriangle(sink,
                sx + fx * 5.0, sy + fz * 5.0,
                sx - fx * 2.5 + px * 2.8, sy - fz * 2.5 + pz * 2.8,
                sx - fx * 2.5 - px * 2.8, sy - fz * 2.5 - pz * 2.8,
                UiMotion.fade(UiTheme.player(), open));
    }

    private static void emitClippedRect(HudDraw.VertexSink sink,
                                        double x1, double y1, double x2, double y2,
                                        int argb, int clipL, int clipT, int clipR, int clipB) {
        double cx1 = Math.max(clipL, Math.min(x1, x2));
        double cy1 = Math.max(clipT, Math.min(y1, y2));
        double cx2 = Math.min(clipR, Math.max(x1, x2));
        double cy2 = Math.min(clipB, Math.max(y1, y2));
        if (cx2 <= cx1 || cy2 <= cy1) {
            return;
        }
        HudDraw.emitQuad(sink, cx1, cy1, cx2, cy1, cx2, cy2, cx1, cy2, argb);
    }

    private static void emitClippedLine(HudDraw.VertexSink sink,
                                        double x1, double y1, double x2, double y2,
                                        double halfWidth, int argb, int alpha,
                                        int clipL, int clipT, int clipR, int clipB) {
        if (Math.max(x1, x2) < clipL || Math.min(x1, x2) > clipR
                || Math.max(y1, y2) < clipT || Math.min(y1, y2) > clipB) {
            return;
        }
        double cx1 = Mth.clamp(x1, clipL, clipR);
        double cy1 = Mth.clamp(y1, clipT, clipB);
        double cx2 = Mth.clamp(x2, clipL, clipR);
        double cy2 = Mth.clamp(y2, clipT, clipB);
        HudDraw.emitLine(sink, cx1, cy1, cx2, cy2, halfWidth, argb, alpha);
    }

    private static double roadHalfWidth(RoadClass roadClass) {
        return switch (roadClass) {
            case HIGHWAY -> 2.4;
            case ROAD -> 1.8;
            case PATH -> 1.2;
            case RAIL -> 1.0;
            case WATER -> 2.0;
            case ICE -> 1.5;
            case AIR -> 1.6;
        };
    }
}
