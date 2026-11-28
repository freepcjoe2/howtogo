package bili.dongsz.howtogo.client;

import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.AdminDivisionEditor;
import bili.dongsz.howtogo.road.RoadNetwork;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * In-game manager for per-dimension administrative divisions (Region > Province > City > District).
 * Opened from Settings or {@code /htg divisions}. Changes write directly to {@link RoadStore}
 * so they persist per dimension and travel with {@code /htg upload} server sync.
 */
public final class AdminDivisionScreen extends Screen {

    private static final int PAD = 10;
    private static final int GAP = 6;
    private static final int TITLE_HEIGHT = 16;
    private static final int LINE_HEIGHT = 10;
    private static final int ROW_HEIGHT = 22;
    private static final int FIELD_HEIGHT = 16;
    private static final int BUTTON_HEIGHT = 18;
    private static final int SMALL_BUTTON_HEIGHT = 16;
    private static final int DELETE_WIDTH = 34;
    private static final int EDITOR_HEIGHT = 96;

    private final Screen parent;

    private int panelX;
    private int panelY;
    private int panelW;
    private int panelH;
    private int listX;
    private int listY;
    private int listW;
    private int listH;
    private int editorY;
    private int footerY;

    private List<AdminDivision> items = List.of();
    private int scroll;
    private int selectedId;
    private int armedDeleteId;

    private String draftName = "";
    private AdminDivision.Level draftLevel = AdminDivision.Level.DISTRICT;
    private int draftParentId;
    private String draftMinX = "";
    private String draftMinZ = "";
    private String draftMaxX = "";
    private String draftMaxZ = "";
    private int origMinX;
    private int origMinZ;
    private int origMaxX;
    private int origMaxZ;
    private int[] origXs;
    private int[] origZs;
    private java.util.Set<Long> origChunks = java.util.Set.of();
    private boolean refreshSelectionOnInit;

    private EditBox nameField;
    private EditBox minXField;
    private EditBox minZField;
    private EditBox maxXField;
    private EditBox maxZField;

    private PanelButton chunkMapButton;
    private List<PanelButton> rowButtons = List.of();
    private List<PanelButton> editorButtons = List.of();
    private List<PanelButton> footerButtons = List.of();

    private record ParentOption(int id, String title, String subtitle) {
    }

    private Component status;
    private boolean statusError;
    private long statusUntil;
    private float open = 1.0F;

    private boolean parentPickerOpen;
    private String parentSearchQuery = "";
    private int parentPickerScroll;
    private int parentPickerHighlight;
    private List<ParentOption> parentOptions = List.of();
    private EditBox parentSearchField;
    private PanelButton parentPickerCloseButton;
    private int pickerX;
    private int pickerY;
    private int pickerW;
    private int pickerH;
    private int pickerListY;
    private int pickerListH;

    public AdminDivisionScreen(Screen parent) {
        super(Component.translatable("screen.howtogo.divisions.title"));
        this.parent = parent;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        liftDrafts();
        panelW = Math.min(480, this.width - 16);
        panelH = Math.min(420, this.height - 16);
        panelX = (this.width - panelW) / 2;
        panelY = (this.height - panelH) / 2;

        int innerW = panelW - PAD * 2;
        listX = panelX + PAD;
        listW = innerW;
        listY = panelY + PAD + TITLE_HEIGHT + 12;
        footerY = panelY + panelH - PAD - BUTTON_HEIGHT;
        int statusH = LINE_HEIGHT + 4;
        editorY = footerY - GAP - statusH - EDITOR_HEIGHT;
        listH = Math.max(ROW_HEIGHT * 2, editorY - GAP - listY);

        reloadItems();
        if (refreshSelectionOnInit) {
            refreshSelectionOnInit = false;
            if (selectedId > 0) {
                AdminDivision refreshed = RoadStore.get().division(selectedId);
                if (refreshed != null) {
                    draftName = refreshed.name();
                    draftLevel = refreshed.level();
                    draftParentId = refreshed.parentId();
                    syncCoordsFrom(refreshed);
                }
            }
        }
        clampScroll();

        int row1Y = editorY + 11;
        int row2Y = row1Y + FIELD_HEIGHT + 5;
        int row3Y = row2Y + SMALL_BUTTON_HEIGHT + 5;

        int nameW = Math.max(90, innerW - 156);
        nameField = new EditBox(this.font, listX, row1Y, nameW, FIELD_HEIGHT,
                Component.translatable("screen.howtogo.divisions.name"));
        nameField.setMaxLength(32);
        nameField.setHint(Component.translatable("screen.howtogo.divisions.name_hint"));
        nameField.setValue(draftName);
        addRenderableWidget(nameField);

        int hereW = 64;
        int coordAvail = innerW - hereW - 4;
        int coordW = Math.max(30, (coordAvail - 12) / 4);
        int cx = listX;
        minXField = coordBox(cx, row3Y, coordW, "screen.howtogo.divisions.min_x", draftMinX);
        cx += coordW + 4;
        minZField = coordBox(cx, row3Y, coordW, "screen.howtogo.divisions.min_z", draftMinZ);
        cx += coordW + 4;
        maxXField = coordBox(cx, row3Y, coordW, "screen.howtogo.divisions.max_x", draftMaxX);
        cx += coordW + 4;
        maxZField = coordBox(cx, row3Y, coordW, "screen.howtogo.divisions.max_z", draftMaxZ);

        String mapLabel = Component.translatable("screen.howtogo.divisions.chunk_map").getString();
        int mapBtnW = Math.max(66, this.font.width(mapLabel) + 14);
        chunkMapButton = new PanelButton(panelX + panelW - PAD - mapBtnW, panelY + PAD - 2,
                mapBtnW, 16, Component.translatable("screen.howtogo.divisions.chunk_map"),
                PanelButton.Kind.PRIMARY, this::openChunkMap);

        buildRowButtons();
        buildEditorButtons(row1Y, row2Y, row3Y, nameW, innerW, hereW);
        buildFooterButtons(innerW);
        initParentPicker();
    }

    private void initParentPicker() {
        if (!parentPickerOpen) {
            parentSearchField = null;
            parentPickerCloseButton = null;
            return;
        }
        pickerW = Math.min(320, Math.max(200, panelW - 24));
        pickerH = Math.min(270, Math.max(150, panelH - 24));
        pickerX = panelX + (panelW - pickerW) / 2;
        pickerY = panelY + (panelH - pickerH) / 2;
        int searchY = pickerY + PAD + 14;
        pickerListY = searchY + FIELD_HEIGHT + 5;
        pickerListH = Math.max(ROW_HEIGHT * 2, pickerY + pickerH - PAD - pickerListY);

        parentPickerCloseButton = new PanelButton(pickerX + pickerW - PAD - 16, pickerY + PAD - 2,
                16, 14, Component.literal("×"), PanelButton.Kind.NEUTRAL, this::closeParentPicker);

        parentSearchField = new EditBox(this.font, pickerX + PAD, searchY, pickerW - PAD * 2, FIELD_HEIGHT,
                Component.translatable("screen.howtogo.divisions.parent_search_hint"));
        parentSearchField.setMaxLength(48);
        parentSearchField.setHint(Component.translatable("screen.howtogo.divisions.parent_search_hint"));
        parentSearchField.setValue(parentSearchQuery);
        parentSearchField.setResponder(q -> {
            parentSearchQuery = q;
            parentPickerScroll = 0;
            parentPickerHighlight = 0;
            refreshParentCandidates();
        });
        addWidget(parentSearchField);
        setFocused(parentSearchField);
        parentSearchField.setFocused(true);

        refreshParentCandidates();
    }

    private void openChunkMap() {
        refreshSelectionOnInit = true;
        DivisionEditSession.openOnXaeroMap(this, selectedId);
    }

    private EditBox coordBox(int x, int y, int w, String hintKey, String initial) {
        EditBox box = new EditBox(this.font, x, y, w, FIELD_HEIGHT, Component.translatable(hintKey));
        box.setMaxLength(10);
        box.setHint(Component.translatable(hintKey));
        box.setValue(initial == null ? "" : initial);
        addRenderableWidget(box);
        return box;
    }

    private void liftDrafts() {
        if (nameField != null) {
            draftName = nameField.getValue();
        }
        if (minXField != null) {
            draftMinX = minXField.getValue();
        }
        if (minZField != null) {
            draftMinZ = minZField.getValue();
        }
        if (maxXField != null) {
            draftMaxX = maxXField.getValue();
        }
        if (maxZField != null) {
            draftMaxZ = maxZField.getValue();
        }
    }

    private void reloadItems() {
        List<AdminDivision> list = new ArrayList<>(RoadStore.get().divisions());
        list.sort(Comparator.comparingInt((AdminDivision d) -> d.level().rank())
                .thenComparingInt(AdminDivision::id));
        items = list;
        if (selectedId > 0 && RoadStore.get().division(selectedId) == null) {
            selectedId = 0;
        }
        if (draftParentId > 0) {
            AdminDivision parentDiv = RoadStore.get().division(draftParentId);
            if (parentDiv == null || !parentDiv.level().isHigherThan(draftLevel)) {
                draftParentId = 0;
            }
        }
    }

    private int visibleRows() {
        return Math.max(1, listH / ROW_HEIGHT);
    }

    private void clampScroll() {
        int max = Math.max(0, items.size() - visibleRows());
        scroll = Math.max(0, Math.min(max, scroll));
    }

    private void buildRowButtons() {
        List<PanelButton> built = new ArrayList<>();
        int maxIndex = Math.min(items.size(), scroll + visibleRows());
        for (int i = scroll; i < maxIndex; i++) {
            AdminDivision div = items.get(i);
            int rowY = listY + (i - scroll) * ROW_HEIGHT;
            boolean armed = div.id() == armedDeleteId;
            built.add(new PanelButton(
                    listX + listW - 6 - DELETE_WIDTH,
                    rowY + (ROW_HEIGHT - SMALL_BUTTON_HEIGHT) / 2,
                    DELETE_WIDTH, SMALL_BUTTON_HEIGHT,
                    Component.translatable(armed
                            ? "screen.howtogo.categories.delete_confirm"
                            : "screen.howtogo.categories.delete"),
                    armed ? PanelButton.Kind.DANGER : PanelButton.Kind.NEUTRAL,
                    () -> deleteClicked(div.id())));
        }
        rowButtons = built;
    }

    private void buildEditorButtons(int row1Y, int row2Y, int row3Y, int nameW, int innerW, int hereW) {
        List<PanelButton> built = new ArrayList<>();
        int levelX = listX + nameW + 4;
        int levelW = innerW - nameW - 4;
        built.add(new PanelButton(levelX, row1Y, levelW, SMALL_BUTTON_HEIGHT,
                Component.translatable("screen.howtogo.divisions.level_btn", levelLabel(draftLevel)),
                PanelButton.Kind.NEUTRAL, this::cycleLevel));

        built.add(new PanelButton(listX, row2Y, innerW, SMALL_BUTTON_HEIGHT,
                Component.translatable("screen.howtogo.divisions.parent_btn", parentLabel(draftParentId)),
                PanelButton.Kind.NEUTRAL, this::openParentPicker));

        built.add(new PanelButton(listX + innerW - hereW, row3Y, hereW, SMALL_BUTTON_HEIGHT,
                Component.translatable("screen.howtogo.divisions.here"),
                PanelButton.Kind.NEUTRAL, () -> seedAroundPlayer(128)));
        editorButtons = built;
    }

    private void buildFooterButtons(int innerW) {
        int third = (innerW - GAP * 2) / 3;
        footerButtons = List.of(
                new PanelButton(listX, footerY, third, BUTTON_HEIGHT,
                        Component.translatable(selectedId > 0
                                ? "screen.howtogo.divisions.save"
                                : "screen.howtogo.divisions.add"),
                        PanelButton.Kind.PRIMARY, this::saveOrAdd),
                new PanelButton(listX + third + GAP, footerY, third, BUTTON_HEIGHT,
                        Component.translatable("screen.howtogo.divisions.new"),
                        PanelButton.Kind.NEUTRAL, this::startNew),
                new PanelButton(listX + (third + GAP) * 2, footerY, innerW - (third + GAP) * 2, BUTTON_HEIGHT,
                        Component.translatable("screen.howtogo.settings.back"),
                        PanelButton.Kind.NEUTRAL, this::onClose));
    }

    private void rebuildUi() {
        liftDrafts();
        clearWidgets();
        init();
    }

    private void cycleLevel() {
        draftLevel = draftLevel.next();
        if (draftParentId > 0) {
            AdminDivision parentDiv = RoadStore.get().division(draftParentId);
            if (parentDiv == null || !parentDiv.level().isHigherThan(draftLevel)) {
                draftParentId = 0;
            }
        }
        rebuildUi();
    }

    private void openParentPicker() {
        if (draftLevel == AdminDivision.Level.REGION) {
            setStatus(Component.translatable("screen.howtogo.divisions.parent_top_level"), false);
            return;
        }
        parentPickerOpen = true;
        parentSearchQuery = "";
        parentPickerScroll = 0;
        parentPickerHighlight = 0;
        rebuildUi();
    }

    private void closeParentPicker() {
        parentPickerOpen = false;
        parentSearchField = null;
        parentPickerCloseButton = null;
        rebuildUi();
    }

    private void selectParentOption(int parentId) {
        draftParentId = parentId;
        closeParentPicker();
    }

    private void refreshParentCandidates() {
        List<AdminDivision> matches = AdminDivisionEditor.filterParentCandidates(
                RoadStore.get(), selectedId, draftLevel, parentSearchQuery,
                AdminDivisionScreen::levelLabel, Pinyin::latin);

        List<ParentOption> out = new ArrayList<>(matches.size() + 1);
        String noneLabel = Component.translatable("screen.howtogo.divisions.parent_none").getString();
        String trimmedQuery = parentSearchQuery == null ? "" : parentSearchQuery.trim().toLowerCase(Locale.ROOT);
        if (trimmedQuery.isEmpty()
                || "none".contains(trimmedQuery)
                || noneLabel.toLowerCase(Locale.ROOT).contains(trimmedQuery)) {
            out.add(new ParentOption(0, noneLabel, ""));
        }

        RoadNetwork net = RoadStore.get();
        for (AdminDivision div : matches) {
            String title = "[" + levelLabel(div.level()) + "] " + div.name();
            List<AdminDivision> ancList = AdminDivisionEditor.ancestors(net, div);
            StringBuilder sub = new StringBuilder();
            for (int i = 0; i < ancList.size(); i++) {
                if (i > 0) {
                    sub.append(" <- ");
                }
                sub.append(ancList.get(i).name());
            }
            out.add(new ParentOption(div.id(), title, sub.toString()));
        }

        parentOptions = out;
        if (trimmedQuery.isEmpty() && draftParentId > 0) {
            for (int i = 0; i < parentOptions.size(); i++) {
                if (parentOptions.get(i).id() == draftParentId) {
                    parentPickerHighlight = i;
                    break;
                }
            }
        }
        if (parentOptions.isEmpty()) {
            parentPickerHighlight = 0;
        } else {
            parentPickerHighlight = Math.max(0, Math.min(parentOptions.size() - 1, parentPickerHighlight));
        }
        ensureHighlightVisible();
        clampParentPickerScroll();
    }

    private int pickerVisibleRows() {
        return Math.max(1, pickerListH / ROW_HEIGHT);
    }

    private void clampParentPickerScroll() {
        int max = Math.max(0, parentOptions.size() - pickerVisibleRows());
        parentPickerScroll = Math.max(0, Math.min(max, parentPickerScroll));
    }

    private void ensureHighlightVisible() {
        int rows = pickerVisibleRows();
        if (parentPickerHighlight < parentPickerScroll) {
            parentPickerScroll = parentPickerHighlight;
        } else if (parentPickerHighlight >= parentPickerScroll + rows) {
            parentPickerScroll = parentPickerHighlight - rows + 1;
        }
    }

    private void seedAroundPlayer(int radius) {
        Minecraft mc = Minecraft.getInstance();
        int px = mc.player != null ? (int) Math.round(mc.player.getX()) : 0;
        int pz = mc.player != null ? (int) Math.round(mc.player.getZ()) : 0;
        draftMinX = Integer.toString(px - radius);
        draftMinZ = Integer.toString(pz - radius);
        draftMaxX = Integer.toString(px + radius);
        draftMaxZ = Integer.toString(pz + radius);
        if (minXField != null) {
            minXField.setValue(draftMinX);
            minZField.setValue(draftMinZ);
            maxXField.setValue(draftMaxX);
            maxZField.setValue(draftMaxZ);
        }
    }

    private void clearCoordDrafts() {
        draftMinX = "";
        draftMinZ = "";
        draftMaxX = "";
        draftMaxZ = "";
        if (minXField != null) {
            minXField.setValue("");
            minZField.setValue("");
            maxXField.setValue("");
            maxZField.setValue("");
        }
    }

    private void syncCoordsFrom(AdminDivision div) {
        origMinX = div.minX();
        origMinZ = div.minZ();
        origMaxX = div.maxX();
        origMaxZ = div.maxZ();
        origXs = div.xs();
        origZs = div.zs();
        origChunks = div.chunks();
        if (div.hasArea()) {
            draftMinX = Integer.toString(origMinX);
            draftMinZ = Integer.toString(origMinZ);
            draftMaxX = Integer.toString(origMaxX);
            draftMaxZ = Integer.toString(origMaxZ);
            if (minXField != null) {
                minXField.setValue(draftMinX);
                minZField.setValue(draftMinZ);
                maxXField.setValue(draftMaxX);
                maxZField.setValue(draftMaxZ);
            }
        } else {
            clearCoordDrafts();
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private void selectDivision(AdminDivision div) {
        selectedId = div.id();
        armedDeleteId = 0;
        draftName = div.name();
        draftLevel = div.level();
        draftParentId = div.parentId();
        if (nameField != null) {
            nameField.setValue(draftName);
        }
        syncCoordsFrom(div);
        rebuildUi();
    }

    private void startNew() {
        selectedId = 0;
        armedDeleteId = 0;
        draftName = "";
        draftParentId = 0;
        origXs = null;
        origZs = null;
        origChunks = java.util.Set.of();
        if (nameField != null) {
            nameField.setValue("");
        }
        clearCoordDrafts();
        rebuildUi();
    }

    private void saveOrAdd() {
        liftDrafts();
        String name = draftName == null ? "" : draftName.strip();
        if (name.isEmpty()) {
            setStatus(Component.translatable("screen.howtogo.divisions.error_name"), true);
            return;
        }

        RoadNetwork net = RoadStore.get();
        int id = selectedId > 0 ? selectedId : net.allocateDivisionId();
        AdminDivision updated;
        boolean allCoordsBlank = isBlank(draftMinX) && isBlank(draftMinZ)
                && isBlank(draftMaxX) && isBlank(draftMaxZ);
        if (allCoordsBlank) {
            updated = AdminDivision.ofChunks(id, draftLevel, name, draftParentId, java.util.Set.of());
        } else {
            Integer x1 = parseInt(draftMinX);
            Integer z1 = parseInt(draftMinZ);
            Integer x2 = parseInt(draftMaxX);
            Integer z2 = parseInt(draftMaxZ);
            if (x1 == null || z1 == null || x2 == null || z2 == null) {
                setStatus(Component.translatable("screen.howtogo.divisions.error_coords"), true);
                return;
            }
            if (selectedId > 0 && !origChunks.isEmpty()
                    && x1 == origMinX && z1 == origMinZ && x2 == origMaxX && z2 == origMaxZ) {
                updated = AdminDivision.ofChunks(id, draftLevel, name, draftParentId, origChunks);
            } else if (selectedId > 0 && origXs != null && origZs != null && origXs.length >= 3
                    && x1 == origMinX && z1 == origMinZ && x2 == origMaxX && z2 == origMaxZ) {
                updated = new AdminDivision(id, draftLevel, name, draftParentId, origXs, origZs);
            } else {
                updated = AdminDivision.ofRect(id, draftLevel, name, draftParentId, x1, z1, x2, z2);
            }
        }
        net.putDivision(updated);
        RoadStore.markDirty();
        selectedId = updated.id();
        syncCoordsFrom(updated);
        setStatus(Component.translatable("screen.howtogo.divisions.saved", name), false);
        rebuildUi();
    }

    private void deleteClicked(int id) {
        if (armedDeleteId == id) {
            armedDeleteId = 0;
            if (RoadStore.get().removeDivision(id)) {
                RoadStore.markDirty();
                if (selectedId == id) {
                    startNew();
                    return;
                }
            }
            rebuildUi();
            return;
        }
        armedDeleteId = id;
        buildRowButtons();
    }

    private void setStatus(Component msg, boolean error) {
        status = msg;
        statusError = error;
        statusUntil = System.currentTimeMillis() + 3000L;
    }

    private static Integer parseInt(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String levelLabel(AdminDivision.Level level) {
        return Component.translatable("screen.howtogo.divisions.level." + level.id()).getString();
    }

    private static String parentLabel(int parentId) {
        if (parentId <= 0) {
            return Component.translatable("screen.howtogo.divisions.parent_none").getString();
        }
        AdminDivision div = RoadStore.get().division(parentId);
        return div == null
                ? Component.translatable("screen.howtogo.divisions.parent_none").getString()
                : div.name() + " (" + levelLabel(div.level()) + ")";
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (parentPickerOpen) {
            if (button == MouseButton.LEFT) {
                if (parentPickerCloseButton != null && parentPickerCloseButton.click(mouseX, mouseY)) {
                    return true;
                }
                if (parentSearchField != null && parentSearchField.mouseClicked(mouseX, mouseY, button)) {
                    setFocused(parentSearchField);
                    parentSearchField.setFocused(true);
                    return true;
                }
                if (mouseX >= pickerX + PAD && mouseX < pickerX + pickerW - PAD
                        && mouseY >= pickerListY && mouseY < pickerListY + pickerListH) {
                    int index = parentPickerScroll + (int) ((mouseY - pickerListY) / ROW_HEIGHT);
                    if (index >= 0 && index < parentOptions.size()) {
                        selectParentOption(parentOptions.get(index).id());
                    }
                    return true;
                }
                if (mouseX < pickerX || mouseX >= pickerX + pickerW
                        || mouseY < pickerY || mouseY >= pickerY + pickerH) {
                    closeParentPicker();
                    return true;
                }
            }
            return true;
        }
        if (button == MouseButton.LEFT) {
            if (chunkMapButton != null && chunkMapButton.click(mouseX, mouseY)) {
                return true;
            }
            for (PanelButton btn : footerButtons) {
                if (btn.click(mouseX, mouseY)) {
                    return true;
                }
            }
            for (PanelButton btn : editorButtons) {
                if (btn.click(mouseX, mouseY)) {
                    return true;
                }
            }
            for (PanelButton btn : rowButtons) {
                if (btn.click(mouseX, mouseY)) {
                    return true;
                }
            }
            if (mouseX >= listX && mouseX < listX + listW && mouseY >= listY && mouseY < listY + listH) {
                int index = scroll + (int) ((mouseY - listY) / ROW_HEIGHT);
                if (index >= 0 && index < items.size()) {
                    selectDivision(items.get(index));
                    return true;
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollY) {
        if (parentPickerOpen) {
            if (scrollY != 0) {
                parentPickerScroll -= (int) Math.signum(scrollY);
                clampParentPickerScroll();
            }
            return true;
        }
        if (mouseX >= listX && mouseX < listX + listW && mouseY >= listY && mouseY < listY + listH && scrollY != 0) {
            int max = Math.max(0, items.size() - visibleRows());
            int next = Math.max(0, Math.min(max, scroll - (int) Math.signum(scrollY)));
            if (next != scroll) {
                scroll = next;
                buildRowButtons();
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, scrollY);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (parentPickerOpen) {
            if (keyCode == InputConstants.KEY_ESCAPE) {
                closeParentPicker();
                return true;
            }
            if (keyCode == InputConstants.KEY_UP) {
                if (!parentOptions.isEmpty()) {
                    parentPickerHighlight = Math.max(0, parentPickerHighlight - 1);
                    ensureHighlightVisible();
                }
                return true;
            }
            if (keyCode == InputConstants.KEY_DOWN) {
                if (!parentOptions.isEmpty()) {
                    parentPickerHighlight = Math.min(parentOptions.size() - 1, parentPickerHighlight + 1);
                    ensureHighlightVisible();
                }
                return true;
            }
            if (keyCode == InputConstants.KEY_RETURN || keyCode == InputConstants.KEY_NUMPADENTER) {
                if (!parentOptions.isEmpty()) {
                    int idx = Math.max(0, Math.min(parentOptions.size() - 1, parentPickerHighlight));
                    selectParentOption(parentOptions.get(idx).id());
                }
                return true;
            }
            if (parentSearchField != null) {
                parentSearchField.keyPressed(keyCode, scanCode, modifiers);
            }
            return true;
        }
        if (keyCode == InputConstants.KEY_RETURN || keyCode == InputConstants.KEY_NUMPADENTER) {
            saveOrAdd();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean charTyped(char codePoint, int modifiers) {
        if (parentPickerOpen) {
            if (parentSearchField != null) {
                parentSearchField.charTyped(codePoint, modifiers);
            }
            return true;
        }
        return super.charTyped(codePoint, modifiers);
    }

    @Override
    public void onClose() {
        Screens.set(parent);
    }

    @Override
    public void renderBackground(GuiGraphics graphics) {
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        UiMotion.ScreenState motion = UiMotion.of(this);
        open = motion.opacity();
        UiMotion.pushFrame(graphics, 0.0F, motion.offsetY(UiMotion.RISE, UiMotion.FALL));

        graphics.fill(-UiMotion.SCRIM_MARGIN, -UiMotion.SCRIM_MARGIN,
                this.width + UiMotion.SCRIM_MARGIN, this.height + UiMotion.SCRIM_MARGIN,
                UiMotion.fade(UiTheme.dim(), open));
        HudDraw.fillRounded(graphics, panelX, panelY, panelX + panelW, panelY + panelH, 5,
                UiMotion.fade(UiTheme.panel(), open));
        HudDraw.outlineRounded(graphics, panelX, panelY, panelX + panelW, panelY + panelH, 5,
                UiMotion.fade(UiTheme.panelEdge(), open));

        graphics.drawString(font, this.title, panelX + PAD, panelY + PAD,
                UiMotion.fade(UiTheme.title(), open), false);
        String dim = RoadStore.currentDimensionId();
        if (dim != null) {
            graphics.drawString(font, PlaceText.ellipsis(font, dim, listW),
                    listX, panelY + PAD + 14, UiMotion.fade(UiTheme.textMuted(), open), false);
        }
        graphics.fill(listX, listY - 3, listX + listW, listY - 2,
                UiMotion.fade(UiTheme.panelEdge(), open));

        drawList(graphics, mouseX, mouseY);

        graphics.fill(listX, editorY - 3, listX + listW, editorY - 2,
                UiMotion.fade(UiTheme.panelEdge(), open));
        graphics.drawString(font,
                Component.translatable(selectedId > 0
                        ? "screen.howtogo.divisions.editing"
                        : "screen.howtogo.divisions.creating"),
                listX, editorY, UiMotion.fade(UiTheme.header(), open), false);

        super.render(graphics, mouseX, mouseY, partialTick);

        if (chunkMapButton != null) {
            chunkMapButton.render(graphics, font, mouseX, mouseY);
        }
        for (PanelButton btn : rowButtons) {
            btn.render(graphics, font, mouseX, mouseY);
        }
        for (PanelButton btn : editorButtons) {
            btn.render(graphics, font, mouseX, mouseY);
        }
        for (PanelButton btn : footerButtons) {
            btn.render(graphics, font, mouseX, mouseY);
        }

        drawStatus(graphics);
        if (parentPickerOpen) {
            drawParentPicker(graphics, mouseX, mouseY, partialTick);
        }
        UiMotion.popFrame(graphics);
    }

    private void drawParentPicker(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(panelX, panelY, panelX + panelW, panelY + panelH,
                UiMotion.fade(0xB0000000, open));
        HudDraw.fillRounded(graphics, pickerX, pickerY, pickerX + pickerW, pickerY + pickerH, 5,
                UiMotion.fade(UiTheme.panelSolid(), open));
        HudDraw.outlineRounded(graphics, pickerX, pickerY, pickerX + pickerW, pickerY + pickerH, 5,
                UiMotion.fade(UiTheme.windowEdge(), open));

        graphics.drawString(font,
                PlaceText.ellipsis(font,
                        Component.translatable("screen.howtogo.divisions.parent_picker_title").getString(),
                        pickerW - PAD * 2 - 20),
                pickerX + PAD, pickerY + PAD, UiMotion.fade(UiTheme.title(), open), false);

        if (parentPickerCloseButton != null) {
            parentPickerCloseButton.render(graphics, font, mouseX, mouseY);
        }
        if (parentSearchField != null) {
            parentSearchField.render(graphics, mouseX, mouseY, partialTick);
        }

        int innerX = pickerX + PAD;
        int innerW = pickerW - PAD * 2;
        graphics.fill(innerX, pickerListY - 3, innerX + innerW, pickerListY - 2,
                UiMotion.fade(UiTheme.panelEdge(), open));

        if (parentOptions.isEmpty()) {
            graphics.drawString(font,
                    PlaceText.ellipsis(font,
                            Component.translatable("screen.howtogo.divisions.parent_no_match").getString(),
                            innerW - 8),
                    innerX + 4, pickerListY + 6, UiMotion.fade(UiTheme.textMuted(), open), false);
            return;
        }

        int maxIndex = Math.min(parentOptions.size(), parentPickerScroll + pickerVisibleRows());
        for (int i = parentPickerScroll; i < maxIndex; i++) {
            ParentOption opt = parentOptions.get(i);
            int rowY = pickerListY + (i - parentPickerScroll) * ROW_HEIGHT;
            boolean hovered = mouseX >= innerX && mouseX < innerX + innerW
                    && mouseY >= rowY && mouseY < rowY + ROW_HEIGHT;
            boolean active = opt.id() == draftParentId;
            boolean focused = i == parentPickerHighlight;
            if (active || hovered || focused) {
                int bg = active ? UiTheme.rowActiveTint() : UiTheme.rowHoverTint();
                graphics.fill(innerX, rowY, innerX + innerW, rowY + ROW_HEIGHT - 1,
                        UiMotion.fade(bg, open));
            }
            int textW = Math.max(20, innerW - 8);
            if (opt.subtitle().isEmpty()) {
                graphics.drawString(font, PlaceText.ellipsis(font, opt.title(), textW),
                        innerX + 4, rowY + (ROW_HEIGHT - 8) / 2,
                        UiMotion.fade(UiTheme.textStrong(), open), false);
            } else {
                graphics.drawString(font, PlaceText.ellipsis(font, opt.title(), textW),
                        innerX + 4, rowY + 2, UiMotion.fade(UiTheme.textStrong(), open), false);
                graphics.drawString(font, PlaceText.ellipsis(font, "<- " + opt.subtitle(), textW),
                        innerX + 4, rowY + 12, UiMotion.fade(UiTheme.textMuted(), open), false);
            }
        }
    }

    private void drawList(GuiGraphics graphics, int mouseX, int mouseY) {
        if (items.isEmpty()) {
            graphics.drawString(font,
                    Component.translatable("screen.howtogo.divisions.empty"),
                    listX + 4, listY + 6, UiMotion.fade(UiTheme.textMuted(), open), false);
            return;
        }
        int maxIndex = Math.min(items.size(), scroll + visibleRows());
        for (int i = scroll; i < maxIndex; i++) {
            AdminDivision div = items.get(i);
            int rowY = listY + (i - scroll) * ROW_HEIGHT;
            boolean hovered = mouseX >= listX && mouseX < listX + listW - DELETE_WIDTH - 8
                    && mouseY >= rowY && mouseY < rowY + ROW_HEIGHT;
            boolean selected = div.id() == selectedId;
            if (selected || hovered) {
                int bg = selected ? UiTheme.rowActiveTint() : UiTheme.rowHoverTint();
                graphics.fill(listX, rowY, listX + listW, rowY + ROW_HEIGHT - 1,
                        UiMotion.fade(bg, open));
            }
            String title = "[" + levelLabel(div.level()) + "] " + div.name();
            if (div.hasParent()) {
                AdminDivision p = RoadStore.get().division(div.parentId());
                if (p != null) {
                    title += "  <-  " + p.name();
                }
            }
            String bounds;
            if (div.hasChunks()) {
                bounds = Component.translatable("screen.howtogo.divisions.chunks_summary",
                        div.chunkCount(), div.minX(), div.minZ(), div.maxX(), div.maxZ()).getString();
            } else if (!div.hasArea()) {
                bounds = Component.translatable("screen.howtogo.divisions.no_area").getString();
            } else {
                bounds = "(" + div.minX() + ", " + div.minZ() + ") .. ("
                        + div.maxX() + ", " + div.maxZ() + ")";
            }
            int textRoom = Math.max(40, listW - DELETE_WIDTH - 16);
            graphics.drawString(font, PlaceText.ellipsis(font, title, textRoom),
                    listX + 4, rowY + 2, UiMotion.fade(UiTheme.textStrong(), open), false);
            graphics.drawString(font, PlaceText.ellipsis(font, bounds, textRoom),
                    listX + 4, rowY + 12, UiMotion.fade(UiTheme.textMuted(), open), false);
        }
    }

    private void drawStatus(GuiGraphics graphics) {
        Component shown = (status != null && System.currentTimeMillis() < statusUntil)
                ? status
                : Component.translatable("screen.howtogo.divisions.hint");
        int colour = (status != null && System.currentTimeMillis() < statusUntil)
                ? (statusError ? UiTheme.error() : UiTheme.okSoft())
                : UiTheme.textFaint();
        graphics.drawString(font, PlaceText.ellipsis(font, shown.getString(), listW),
                listX, footerY - LINE_HEIGHT - 4, UiMotion.fade(colour, open), false);
    }
}
