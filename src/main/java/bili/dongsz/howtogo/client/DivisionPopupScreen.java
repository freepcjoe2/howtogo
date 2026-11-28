package bili.dongsz.howtogo.client;

import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.AdminDivisionEditor;
import bili.dongsz.howtogo.road.RoadNetwork;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * In-map modal popup over Xaero's World Map to create, rename, change level/parent, or delete
 * an {@link AdminDivision} without leaving the chunk editor.
 */
public final class DivisionPopupScreen extends Screen implements ParentBackdrop {

    private static final int PAD = 10;
    private static final int GAP = 6;
    private static final int TITLE_HEIGHT = 12;
    private static final int FIELD_HEIGHT = 16;
    private static final int SMALL_BTN_HEIGHT = 15;
    private static final int BUTTON_HEIGHT = 18;
    private static final int ROW_HEIGHT = 20;
    private static final int ERROR_HEIGHT = 10;

    private record ParentOption(int id, String title, String subtitle) {
    }

    private final Screen parent;
    private final AdminDivision editing;
    private final int editingId;

    private String draftName;
    private AdminDivision.Level draftLevel;
    private int draftParentId;
    private String parentSearchQuery = "";
    private boolean armedDelete;
    private Component error;
    private float open = 1.0F;

    private EditBox nameField;
    private EditBox parentSearchField;
    private List<PanelButton> levelButtons = List.of();
    private List<PanelButton> footerButtons = List.of();
    private List<ParentOption> parentOptions = List.of();
    private int parentScroll;

    private int cardX;
    private int cardY;
    private int cardW;
    private int cardH;
    private int contentX;
    private int contentW;
    private int titleY;
    private int nameY;
    private int levelY;
    private int parentHeaderY;
    private int parentListY;
    private int parentListH;
    private int errorY;
    private int buttonY;

    private DivisionPopupScreen(Screen parent, AdminDivision editing, AdminDivision.Level initialLevel) {
        super(Component.translatable(editing == null
                ? "screen.howtogo.division_map.popup_create_title"
                : "screen.howtogo.division_map.popup_edit_title"));
        this.parent = parent;
        this.editing = editing;
        this.editingId = editing == null ? 0 : editing.id();
        this.draftName = editing == null ? "" : editing.name();
        this.draftLevel = editing != null
                ? editing.level()
                : (initialLevel == null ? AdminDivision.Level.DISTRICT : initialLevel);
        this.draftParentId = editing == null ? 0 : editing.parentId();
    }

    public static void openCreate(Screen parent, AdminDivision.Level initialLevel) {
        Screens.set(new DivisionPopupScreen(parent, null, initialLevel));
    }

    public static void openEdit(Screen parent, AdminDivision existing) {
        if (existing == null) {
            return;
        }
        Screens.set(new DivisionPopupScreen(parent, existing, existing.level()));
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        if (nameField != null) {
            draftName = nameField.getValue();
        }
        if (parentSearchField != null) {
            parentSearchQuery = parentSearchField.getValue();
        }

        cardW = Math.min(320, Math.max(220, this.width - 24));
        cardH = Math.min(286, Math.max(210, this.height - 24));
        cardX = (this.width - cardW) / 2;
        cardY = (this.height - cardH) / 2;
        contentX = cardX + PAD;
        contentW = cardW - PAD * 2;

        int y = cardY + PAD;
        titleY = y;
        y += TITLE_HEIGHT + 4;
        nameY = y;
        y += FIELD_HEIGHT + 5;
        levelY = y;
        y += SMALL_BTN_HEIGHT + 6;
        parentHeaderY = y;
        y += 11;

        buttonY = cardY + cardH - PAD - BUTTON_HEIGHT;
        errorY = buttonY - ERROR_HEIGHT - 3;

        nameField = new EditBox(this.font, contentX, nameY, contentW, FIELD_HEIGHT,
                Component.translatable("screen.howtogo.divisions.name"));
        nameField.setMaxLength(32);
        nameField.setHint(Component.translatable("screen.howtogo.divisions.name_hint"));
        nameField.setValue(draftName == null ? "" : draftName);
        addRenderableWidget(nameField);

        buildLevelButtons();
        buildFooterButtons();

        if (draftLevel != AdminDivision.Level.REGION) {
            int searchY = y;
            parentListY = searchY + FIELD_HEIGHT + 4;
            parentListH = Math.max(ROW_HEIGHT * 2, errorY - 4 - parentListY);
            parentSearchField = new EditBox(this.font, contentX, searchY, contentW, FIELD_HEIGHT,
                    Component.translatable("screen.howtogo.divisions.parent_search_hint"));
            parentSearchField.setMaxLength(48);
            parentSearchField.setHint(Component.translatable("screen.howtogo.divisions.parent_search_hint"));
            parentSearchField.setValue(parentSearchQuery == null ? "" : parentSearchQuery);
            parentSearchField.setResponder(q -> {
                parentSearchQuery = q;
                parentScroll = 0;
                refreshParentOptions();
            });
            addRenderableWidget(parentSearchField);
            refreshParentOptions();
        } else {
            parentSearchField = null;
            parentListY = y + 4;
            parentListH = Math.max(20, errorY - 4 - parentListY);
            parentOptions = List.of();
        }

        setInitialFocus(nameField);
    }

    private void buildLevelButtons() {
        AdminDivision.Level[] levels = AdminDivision.Level.values();
        List<PanelButton> built = new ArrayList<>(levels.length);
        int gap = 3;
        int cellW = (contentW - gap * (levels.length - 1)) / levels.length;
        int x = contentX;
        for (int i = 0; i < levels.length; i++) {
            AdminDivision.Level lvl = levels[i];
            int w = (i == levels.length - 1) ? (contentX + contentW - x) : cellW;
            built.add(new PanelButton(x, levelY, w, SMALL_BTN_HEIGHT,
                    Component.translatable("screen.howtogo.divisions.level." + lvl.id()),
                    lvl == draftLevel ? PanelButton.Kind.PRIMARY : PanelButton.Kind.NEUTRAL,
                    () -> selectLevel(lvl)));
            x += w + gap;
        }
        levelButtons = built;
    }

    private void buildFooterButtons() {
        if (editing == null) {
            int half = (contentW - GAP) / 2;
            footerButtons = List.of(
                    new PanelButton(contentX, buttonY, half, BUTTON_HEIGHT,
                            Component.translatable("screen.howtogo.divisions.add"),
                            PanelButton.Kind.PRIMARY, this::save),
                    new PanelButton(contentX + half + GAP, buttonY, contentW - half - GAP, BUTTON_HEIGHT,
                            Component.translatable("gui.cancel"),
                            PanelButton.Kind.NEUTRAL, this::onClose));
        } else {
            int third = (contentW - GAP * 2) / 3;
            footerButtons = List.of(
                    new PanelButton(contentX, buttonY, third, BUTTON_HEIGHT,
                            Component.translatable("screen.howtogo.divisions.save"),
                            PanelButton.Kind.PRIMARY, this::save),
                    new PanelButton(contentX + third + GAP, buttonY, third, BUTTON_HEIGHT,
                            Component.translatable(armedDelete
                                    ? "screen.howtogo.categories.delete_confirm"
                                    : "screen.howtogo.categories.delete"),
                            armedDelete ? PanelButton.Kind.DANGER : PanelButton.Kind.NEUTRAL,
                            this::deleteClicked),
                    new PanelButton(contentX + (third + GAP) * 2, buttonY,
                            contentW - (third + GAP) * 2, BUTTON_HEIGHT,
                            Component.translatable("gui.cancel"),
                            PanelButton.Kind.NEUTRAL, this::onClose));
        }
    }

    private void selectLevel(AdminDivision.Level level) {
        if (draftLevel == level) {
            return;
        }
        draftLevel = level;
        if (draftParentId > 0) {
            AdminDivision parentDiv = RoadStore.get().division(draftParentId);
            if (parentDiv == null || !parentDiv.level().isHigherThan(draftLevel)) {
                draftParentId = 0;
            }
        }
        parentScroll = 0;
        armedDelete = false;
        rebuildUi();
    }

    private void rebuildUi() {
        clearWidgets();
        init();
    }

    private void refreshParentOptions() {
        List<AdminDivision> matches = AdminDivisionEditor.filterParentCandidates(
                RoadStore.get(), editingId, draftLevel, parentSearchQuery,
                DivisionPopupScreen::levelLabel, Pinyin::latin);

        List<ParentOption> out = new ArrayList<>(matches.size() + 1);
        String noneLabel = Component.translatable("screen.howtogo.divisions.parent_none").getString();
        String trimmed = parentSearchQuery == null ? "" : parentSearchQuery.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()
                || "none".contains(trimmed)
                || noneLabel.toLowerCase(Locale.ROOT).contains(trimmed)) {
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
        clampParentScroll();
    }

    private int visibleParentRows() {
        return Math.max(1, parentListH / ROW_HEIGHT);
    }

    private void clampParentScroll() {
        int max = Math.max(0, parentOptions.size() - visibleParentRows());
        parentScroll = Math.max(0, Math.min(max, parentScroll));
    }

    private void ensureParentSelectedVisible() {
        for (int i = 0; i < parentOptions.size(); i++) {
            if (parentOptions.get(i).id() == draftParentId) {
                int rows = visibleParentRows();
                if (i < parentScroll) {
                    parentScroll = i;
                } else if (i >= parentScroll + rows) {
                    parentScroll = i - rows + 1;
                }
                break;
            }
        }
        clampParentScroll();
    }

    private void save() {
        String name = nameField != null ? nameField.getValue().strip()
                : (draftName == null ? "" : draftName.strip());
        if (name.isEmpty()) {
            error = Component.translatable("screen.howtogo.divisions.error_name");
            return;
        }
        RoadNetwork net = RoadStore.get();
        int validatedParent = draftParentId;
        if (validatedParent > 0) {
            AdminDivision parentDiv = net.division(validatedParent);
            if (parentDiv == null || parentDiv.id() == editingId
                    || !parentDiv.level().isHigherThan(draftLevel)) {
                validatedParent = 0;
            }
        }

        AdminDivision updated;
        if (editing == null) {
            int id = net.allocateDivisionId();
            updated = AdminDivision.ofChunks(id, draftLevel, name, validatedParent, Set.of());
        } else {
            updated = new AdminDivision(editing.id(), draftLevel, name, validatedParent,
                    editing.xs(), editing.zs(), editing.chunks());
        }
        net.putDivision(updated);
        RoadStore.markDirty();
        DivisionEditSession.focusDivision(updated.level(), updated.id());
        onClose();
    }

    private void deleteClicked() {
        if (editing == null) {
            return;
        }
        if (!armedDelete) {
            armedDelete = true;
            buildFooterButtons();
            return;
        }
        if (RoadStore.get().removeDivision(editing.id())) {
            RoadStore.markDirty();
            DivisionEditSession.onDivisionDeleted(editing.id());
        }
        onClose();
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
        if (button == MouseButton.LEFT) {
            for (PanelButton btn : levelButtons) {
                if (btn.click(mouseX, mouseY)) {
                    return true;
                }
            }
            for (PanelButton btn : footerButtons) {
                if (btn.click(mouseX, mouseY)) {
                    return true;
                }
            }
            if (parentSearchField != null
                    && mouseX >= contentX && mouseX < contentX + contentW
                    && mouseY >= parentListY && mouseY < parentListY + parentListH) {
                int index = parentScroll + (int) ((mouseY - parentListY) / ROW_HEIGHT);
                if (index >= 0 && index < parentOptions.size()) {
                    draftParentId = parentOptions.get(index).id();
                    armedDelete = false;
                    error = null;
                    return true;
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollY) {
        if (parentSearchField != null && scrollY != 0
                && mouseX >= contentX && mouseX < contentX + contentW
                && mouseY >= parentListY && mouseY < parentListY + parentListH) {
            parentScroll -= (int) Math.signum(scrollY);
            clampParentScroll();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollY);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == InputConstants.KEY_ESCAPE) {
            onClose();
            return true;
        }
        if (keyCode == InputConstants.KEY_RETURN || keyCode == InputConstants.KEY_NUMPADENTER) {
            save();
            return true;
        }
        if (keyCode == InputConstants.KEY_TAB && parentSearchField != null) {
            if (getFocused() == nameField) {
                setFocused(parentSearchField);
                nameField.setFocused(false);
                parentSearchField.setFocused(true);
            } else {
                setFocused(nameField);
                parentSearchField.setFocused(false);
                nameField.setFocused(true);
            }
            return true;
        }
        if (parentSearchField != null && parentSearchField.isFocused() && !parentOptions.isEmpty()
                && (keyCode == InputConstants.KEY_UP || keyCode == InputConstants.KEY_DOWN)) {
            int curIdx = 0;
            for (int i = 0; i < parentOptions.size(); i++) {
                if (parentOptions.get(i).id() == draftParentId) {
                    curIdx = i;
                    break;
                }
            }
            int nextIdx = keyCode == InputConstants.KEY_UP
                    ? Math.max(0, curIdx - 1)
                    : Math.min(parentOptions.size() - 1, curIdx + 1);
            draftParentId = parentOptions.get(nextIdx).id();
            armedDelete = false;
            ensureParentSelectedVisible();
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

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        UiMotion.ScreenState motion = UiMotion.of(this);
        open = motion.opacity();
        if (parent != null) {
            try {
                parent.render(graphics, mouseX, mouseY, partialTick);
            } catch (Throwable ignored) {
            }
        }

        UiMotion.pushFrame(graphics, 0.0F, motion.offsetY(UiMotion.RISE, UiMotion.FALL));
        graphics.fill(-UiMotion.SCRIM_MARGIN, -UiMotion.SCRIM_MARGIN,
                this.width + UiMotion.SCRIM_MARGIN, this.height + UiMotion.SCRIM_MARGIN,
                UiMotion.fade(UiTheme.dim(), open));
        HudDraw.fillRounded(graphics, cardX, cardY, cardX + cardW, cardY + cardH, 5,
                UiMotion.fade(UiTheme.panelSolid(), open));
        HudDraw.outlineRounded(graphics, cardX, cardY, cardX + cardW, cardY + cardH, 5,
                UiMotion.fade(UiTheme.panelEdge(), open));

        graphics.drawString(font, this.title, contentX, titleY,
                UiMotion.fade(UiTheme.title(), open), false);
        String parentHeading = Component.translatable("screen.howtogo.divisions.parent_btn",
                parentLabel(draftParentId)).getString();
        graphics.drawString(font, PlaceText.ellipsis(font, parentHeading, contentW),
                contentX, parentHeaderY, UiMotion.fade(UiTheme.header(), open), false);

        super.render(graphics, mouseX, mouseY, partialTick);

        for (PanelButton btn : levelButtons) {
            btn.render(graphics, font, mouseX, mouseY);
        }
        for (PanelButton btn : footerButtons) {
            btn.render(graphics, font, mouseX, mouseY);
        }

        drawParentArea(graphics, mouseX, mouseY);

        if (error != null) {
            graphics.drawString(font, PlaceText.ellipsis(font, error.getString(), contentW),
                    contentX, errorY, UiMotion.fade(UiTheme.error(), open), false);
        }
        UiMotion.popFrame(graphics);
    }

    private void drawParentArea(GuiGraphics graphics, int mouseX, int mouseY) {
        if (draftLevel == AdminDivision.Level.REGION) {
            graphics.drawString(font,
                    PlaceText.ellipsis(font,
                            Component.translatable("screen.howtogo.divisions.parent_top_level").getString(),
                            contentW),
                    contentX, parentListY, UiMotion.fade(UiTheme.textMuted(), open), false);
            return;
        }
        graphics.fill(contentX, parentListY, contentX + contentW, parentListY + parentListH,
                UiMotion.fade(0x30000000, open));
        if (parentOptions.isEmpty()) {
            graphics.drawString(font,
                    PlaceText.ellipsis(font,
                            Component.translatable("screen.howtogo.divisions.parent_no_match").getString(),
                            contentW - 8),
                    contentX + 4, parentListY + 6, UiMotion.fade(UiTheme.textMuted(), open), false);
            return;
        }
        int maxIndex = Math.min(parentOptions.size(), parentScroll + visibleParentRows());
        int textW = Math.max(20, contentW - 8);
        for (int i = parentScroll; i < maxIndex; i++) {
            ParentOption opt = parentOptions.get(i);
            int rowY = parentListY + (i - parentScroll) * ROW_HEIGHT;
            boolean hovered = mouseX >= contentX && mouseX < contentX + contentW
                    && mouseY >= rowY && mouseY < rowY + ROW_HEIGHT;
            boolean active = opt.id() == draftParentId;
            if (active || hovered) {
                int bg = active ? UiTheme.rowActiveTint() : UiTheme.rowHoverTint();
                graphics.fill(contentX, rowY, contentX + contentW, rowY + ROW_HEIGHT - 1,
                        UiMotion.fade(bg, open));
            }
            if (opt.subtitle().isEmpty()) {
                graphics.drawString(font, PlaceText.ellipsis(font, opt.title(), textW),
                        contentX + 4, rowY + (ROW_HEIGHT - 8) / 2,
                        UiMotion.fade(UiTheme.textStrong(), open), false);
            } else {
                graphics.drawString(font, PlaceText.ellipsis(font, opt.title(), textW),
                        contentX + 4, rowY + 1, UiMotion.fade(UiTheme.textStrong(), open), false);
                graphics.drawString(font, PlaceText.ellipsis(font, "<- " + opt.subtitle(), textW),
                        contentX + 4, rowY + 10, UiMotion.fade(UiTheme.textMuted(), open), false);
            }
        }
    }
}
