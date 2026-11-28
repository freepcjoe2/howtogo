package bili.dongsz.howtogo.client;

import bili.dongsz.howtogo.RoadConfig;
import bili.dongsz.howtogo.road.RoadChains;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.road.RoadSegment;
import bili.dongsz.howtogo.route.Destination;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
// 26.1 moved the vertex-format types into the renderpearl API; this file only ever carried the import and nothing here names VertexFormat.
import com.mojang.blaze3d.vertex.VertexFormat;
// 1.21.6 replaced the GUI's PoseStack with JOML's 2D matrix stack.
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
// 1.21.9 dissolved RenderStateShard; this file only ever carried the import.
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.util.FormattedCharSequence;
import net.minecraftforge.client.event.RenderGuiEvent;

import static bili.dongsz.howtogo.client.HudDraw.*;

import java.util.ArrayList;
import java.util.List;

/**
 * In-game navigation overlay: a corner panel with a mini-map and the trip readout under it, shown whenever a destination is set and no screen is open.
 * The mini-map draws this mod's own road data rather than borrowing Xaero's rendering: the Minimap is an optional dependency and may not be installed at all.
 * Two layouts: in hud display mode the panel draws map and readout together; in xaero_minimap mode the map half is Xaero's and this class draws NavCompactHud, a readout-only card. Both take one NavHudReadout read once at the top of the frame, so switching modes cannot make the trip read differently.
 * The panel is not a screen: its presence is one static UiMotion Slide driven to 1 while a trip exists, and the fade is applied to the theme's colours. It keeps drawing for the few frames after a trip ends, then stops entirely -- see VANISHED.
 */
public final class NavHudRenderer {

    // ------------------------------------------------------------------ layout

    private static final int MARGIN = 6;
    private static final int PADDING = 6;
    private static final int HEADER_HEIGHT = 12;
    /** Left gutter of the readout, left clear for the turn arrow. */
    private static final int READOUT_TEXT_X = 26;
    /**
     * Height of the readout block when nothing extra is being said.
     */
    private static final int READOUT_HEIGHT = 52;
    /**
     * Height of the readout block while the narrator hint is up.
     */
    private static final int READOUT_HINT_HEIGHT = 74;
    /** Top of the narrator hint line inside the readout block. */
    private static final int READOUT_HINT_Y = 51;
    /** The narrator hint is wrapped, and two lines is all the block has room for. */
    private static final int NARRATOR_HINT_LINES = 2;
    private static final int NARRATOR_HINT_LINE_HEIGHT = 11;
    private static final int CORNER_RADIUS = 4;

    /** Default half the world span the mini-map covers at 1.0x zoom, in blocks. */
    private static final double BASE_VIEW_RADIUS = 170.0;

    /** Height of one line of the panel's font, for the label boxes. */
    private static final int LABEL_HEIGHT = 9;

    // ----------------------------------------------------------------- strokes

    private static final double ROAD_THICKNESS = 1.0;
    private static final double ROUTE_THICKNESS = 2.6;

    /**
     * Half the width of a public transport line's stroke, in GUI pixels. Thinner than a road's half pixel, because a line marks a service and the roads beside it must stay readable; the same figure Xaero's minimap overlay uses.
     */
    private static final double LINE_HALF_WIDTH_PX = 0.35;

    /** A line is map content rather than the trip, so it is drawn a little softer than the route. */
    private static final int LINE_ALPHA = 0xC8;

    // ------------------------------------------------------------------- motion

    /**
     * Below this the panel has no visible pixel left, so the frame stops drawing it outright. Not a rounding guard: it is what makes an idle overlay cost one null check per frame and keeps a panel at alpha two from painting over its corner.
     */
    static final float VANISHED = 0.01F;

    /**
     * Whether the panel is on screen, as a value travelling between 0 and 1.
     * Static because a HUD is not a screen: there is no instance to hang a state on and nothing to construct. One slide for the whole overlay, driven by the one question the renderer asks -- is there a trip -- and read once per frame.
     * Out-cubic on UiMotion HUD: a HUD is furniture rather than a window, so it arrives and leaves more softly. Vertical only, by HUD_RISE: a card this small reads as sliding into its corner, while horizontal travel would fight Xaero's map in the same corner.
     */
    private static final UiMotion.Slide presence =
            new UiMotion.Slide(UiMotion.Easing.OUT_CUBIC, 0.0F, UiMotion.HUD);

    /**
     * How far the panel has come this frame, 0 to 1; set once by draw and read by every colour below.
     * A field rather than one more parameter: the fade reaches the sheet, its edge, the map's geometry and a dozen strings, and threading it through nine private methods would change nine signatures to say one thing. One reader, on the render thread in the frame that set it.
     */
    private static float open = 1.0F;

    /**
     * The last reading that had a trip behind it, kept for the frames in which the trip has ended but the panel has not finished leaving -- a fade-out should show the panel leaving with its last words, not an emptied sheet.
     * One reference, replaced on every frame that has a trip and dropped the moment the panel is fully gone, which is what lets idle frames return early.
     */
    private static NavHudReadout lastReadout;

    /**
     * Where the progress bar is drawn, chasing the readout's fraction rather than being it: trip progress moves in steps as waypoints are passed, and a bar that jumped by those steps reads as a counter.
     */
    private static float progressShown;

    private NavHudRenderer() {
    }

    // The two loaders hand the HUD pass different things.
// NeoForge posts an event carrying the graphics object; Fabric's HudRenderCallback takes it plus a partial tick. Only the parameter list and where the graphics object comes from differ, so the body is shared. Fabric took a float through 1.20.x and a DeltaTracker from 1.21 on, so the second parameter is a third axis; the three conditions are independent.
public static void onRenderGui(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (Screens.of(mc) != null || mc.player == null || mc.level == null) {
            return;
        }
        // A trip that has just ended is not a reason to stop drawing: the panel fades out over the next frames, and draw() decides once the slide has advanced. What must not be deferred is the world having gone away.
        draw(event.getGuiGraphics(), mc);
    }

    // -------------------------------------------------------------------- panel

    /**
     * How far this frame's layout has faded in, which layout it is, and the readout it draws.
     * Decided once, here, rather than inside either layout: the panel and the compact card are alternatives, and a frame that started one must not change its mind halfway down. NavMapMode effective() is also the only thing that knows why the answer might not be the configured one.
     * Presence is decided before either layout is entered, which is what produces the frames after a trip has ended.
     */
    private static void draw(GuiGraphics graphics, Minecraft mc) {
        boolean navigating = Navigation.target() != null;
        if (navigating) {
            // Read before the branch: both layouts need it, and one value means the arrow, the words and the progress bar describe the same instant.
            lastReadout = NavHudReadout.of();
        }
        NavHudReadout readout = lastReadout;
        if (readout == null) {
            // No trip has been read out yet this session, so there is nothing to fade out of and nothing to draw. This is the whole cost of a game with no navigation running.
            return;
        }
        MapDisplayMode mode = NavMapMode.effective();
        if (mode == MapDisplayMode.HUD) {
            open = presence.to(navigating ? 1.0F : 0.0F).eased();
            if (open < VANISHED) {
                // Gone, and asked for nothing: no geometry is projected, no text measured, nothing drawn over the corner. The bar is put back to nothing so the next trip starts empty instead of running backwards down from the last finish, and the reading is dropped so the frames after are as cheap as the ones before.
                forgetProgress();
                lastReadout = null;
                return;
            }
            drawPanel(graphics, mc, readout);
        } else {
            // The compact card owns the slide for its own corner: this frame only decides that the card is the layout in force.
            NavCompactHud.draw(graphics, mc, readout);
        }
    }

    private static int mapSize() {
        return RoadConfig.hudMapSize();
    }

    private static double viewRadius() {
        return BASE_VIEW_RADIUS / RoadConfig.hudMapZoom();
    }

    private static void drawPanel(GuiGraphics graphics, Minecraft mc, NavHudReadout readout) {
        int mapSize = mapSize();
        int panelWidth = mapSize + PADDING * 2;
        int screenWidth = mc.getWindow().getGuiScaledWidth();
        int panelHeight = panelHeight(readout, mapSize);
        // Floored at MARGIN so a very narrow window cannot push the panel off the left edge.
        int panelX = Math.max(MARGIN, screenWidth - panelWidth - MARGIN);
        int panelY = MARGIN;

        // The card slides up into its corner while it arrives, and the push is taken here rather than in draw(): draw() is where the frame decides the panel is gone, and a push taken before that early return would have to be unwound. Vertical only -- the panel hangs beside Xaero's own map, and a card coming in sideways would fight that layout. HudDraw beginBlock inside the mini-map pushes its own pose; the matrix nests.
        UiMotion.pushFrame(graphics, 0.0F, (1.0F - open) * UiMotion.HUD_RISE);

        // The theme's sheet colour with a soft edge, drawn as rounded spans so the corners are not a raw rectangle. The sheet is translucent in both styles -- over the world it has to be, or the panel would be a hole punched in the scene. The fade is applied to the theme's colour rather than a second copy of it.
        fillRounded(graphics, panelX, panelY, panelX + panelWidth, panelY + panelHeight,
                CORNER_RADIUS, UiMotion.fade(UiTheme.panel(), open));
        outlineRounded(graphics, panelX, panelY, panelX + panelWidth, panelY + panelHeight,
                CORNER_RADIUS, UiMotion.fade(UiTheme.panelEdge(), open));

        int contentX = panelX + PADDING;
        int headerY = panelY + PADDING;
        drawHeader(graphics, mc, contentX, headerY, mapSize, readout);

        int mapX = contentX;
        int mapY = headerY + HEADER_HEIGHT;
        graphics.fill(mapX - 1, mapY - 1, mapX + mapSize + 1, mapY + mapSize + 1,
                UiMotion.fade(UiTheme.panelEdge(), open));
        graphics.fill(mapX, mapY, mapX + mapSize, mapY + mapSize,
                UiMotion.fade(UiTheme.mapBackdrop(), open));
        drawMiniMap(graphics, mc, mapX, mapY, mapSize, viewRadius());

        drawInfo(graphics, mc, contentX, mapY + mapSize + PADDING, mapSize, readout);

        // Last, and unconditional within this method: every nothing-to-draw exit is taken in draw() before drawPanel is entered, so this pairing cannot be skipped.
        UiMotion.popFrame(graphics);
    }

    /**
     * Height of the whole panel. The map is sized by config; the readout under it is as tall as what it actually holds.
     */
    private static int panelHeight(NavHudReadout readout, int mapSize) {
        int readoutHeight = readout.narratorHint() != null ? READOUT_HINT_HEIGHT : READOUT_HEIGHT;
        return PADDING * 2 + HEADER_HEIGHT + mapSize + readoutHeight;
    }

    private static void drawHeader(GuiGraphics graphics, Minecraft mc, int x, int y, int mapSize,
                                   NavHudReadout readout) {
        if (readout.destinationName() == null) {
            return;
        }
        String label = readout.headerLabel();
        graphics.drawString(mc.font, mc.font.plainSubstrByWidth(label, mapSize),
                x, y, UiMotion.fade(UiTheme.header(), open), false);
    }

    // ------------------------------------------------------------------ mini-map

    /**
     * The rotating mini-map: the roads and rails, the transit line strokes, the route and the places.
     */
    private static void drawMiniMap(GuiGraphics graphics, Minecraft mc, int mapX, int mapY,
                                    int mapSize, double viewRadius) {
        double playerX = mc.player.getX();
        double playerZ = mc.player.getZ();
        double scale = mapSize / (viewRadius * 2.0);
        double centerX = mapX + mapSize / 2.0;
        double centerY = mapY + mapSize / 2.0;

        // Rotate so the direction the player faces points up, as navigation apps do. Minecraft yaw 0 faces south (+Z); rotating world deltas by (PI - yaw) sends that forward vector to screen (0, -1).
        double theta = Math.PI - Math.toRadians(mc.player.getYRot());
        double cos = Math.cos(theta);
        double sin = Math.sin(theta);

        double minX = mapX;
        double minY = mapY;
        double maxX = mapX + mapSize;
        double maxY = mapY + mapSize;

        // Everything in this block is geometry rather than a theme colour, so its share of the fade is the alpha each emitter already takes. Rounded rather than truncated, so a half-open panel's map is not a shade darker than the sheet around it.
        int solid = (int) (0xFF * open + 0.5F);
        int pale = (int) (0x9A * open + 0.5F);

        // The mini-map is one drawing block. Before 1.21.6 that meant a live vertex consumer reached through the pose; from 1.21.6 on the same block collects into a deferred batch the GUI renderer plays back at the end of the frame. HudDraw beginBlock hides which.
        HudDraw.Drawing drawing = HudDraw.beginBlock(graphics);
        HudDraw.VertexSink last = drawing.sink;

        // The map is rotated to the player's heading, so a corner is sqrt(2) times its half-width away in world blocks; the guard has to cover the corners. At the old bound of half-width plus forty, a road visible in a corner was thrown away for being too far from the player.
        double reach = viewRadius * Math.sqrt(2.0) + 8;
        // The same projection the old per-edge loops did, as one affine map, so the stroke pass can join each road's bends instead of leaving a notch at every one.
        double m00 = cos * scale;
        double m01 = -sin * scale;
        double m10 = sin * scale;
        double m11 = cos * scale;
        double m02 = centerX - playerX * m00 - playerZ * m01;
        double m12 = centerY - playerX * m10 - playerZ * m11;
        RoadNetwork network = RoadStore.get();
        emitNetwork(last, network, m00, m01, m02, m10, m11, m12,
                ROAD_THICKNESS * 0.5, pale, minX, minY, maxX, maxY);

        // Create / Steam 'n' Rails tracks drawn with the roads and culled by the same reach.
        emitNetwork(last, RailTrackStore.network(), m00, m01, m02, m10, m11, m12,
                ROAD_THICKNESS * 0.5, pale, minX, minY, maxX, maxY);

        // The public transport lines, under the route, so a journey can be read off the mini-map without opening the full map. No line names here, for the reason above. The same strokes RoadElementRenderer transitStrokesFor draws, thinned to the zoom; the player's switch hides them as it does everywhere.
        if (MapFilter.showsLines()) {
            emitTransitLines(last, Navigation.linesInPlay(), m00, m01, m02, m10, m11, m12,
                    LINE_HALF_WIDTH_PX, (int) (LINE_ALPHA * open + 0.5F), minX, minY, maxX, maxY);
        }

        // The live route, in the ink each stretch calls for: behind the player grey, ahead blue where walked and the line's own colour where ridden. The split is made per stretch inside the drawing, so a journey is coloured the whole way along instead of one mode's colour hiding the others.
        HudDraw.RouteInk ink = Navigation.routeInk();
        if (ink.isPresent()) {
            HudDraw.emitRouteInk(last, ink, Navigation.travelled(), UiTheme.routeDone(),
                    m00, m01, m02, m10, m11, m12, ROUTE_THICKNESS * 0.5, solid,
                    minX, minY, maxX, maxY);
        }

        double originX = Navigation.tripOriginX();
        double originZ = Navigation.tripOriginZ();
        if (!Double.isNaN(originX)) {
            emitMarker(last, screenX(originX - playerX, originZ - playerZ, cos, sin, scale, centerX),
                    screenY(originX - playerX, originZ - playerZ, cos, sin, scale, centerY),
                    UiMotion.fade(UiTheme.origin(), open), minX, minY, maxX, maxY);
        }
        Destination destination = Navigation.target();
        if (destination != null) {
            emitMarker(last,
                    screenX(destination.x() - playerX, destination.z() - playerZ, cos, sin, scale, centerX),
                    screenY(destination.x() - playerX, destination.z() - playerZ, cos, sin, scale, centerY),
                    UiMotion.fade(UiTheme.destination(), open), minX, minY, maxX, maxY);
        }

        drawPlayerArrow(last, centerX, centerY);

        // Every place gets its marker on the mini-map too, so places can be seen while travelling without opening anything. The same list and marker shape as the world map, in the theme's place colour, at this map's smaller size.
        for (Destination place : Destinations.places()) {
            emitPlaceMarkerClipped(last,
                    screenX(place.x() - playerX, place.z() - playerZ, cos, sin, scale, centerX),
                    screenY(place.x() - playerX, place.z() - playerZ, cos, sin, scale, centerY),
                    minX, minY, maxX, maxY);
        }

        drawMiniMapLabels(graphics, mc, network, playerX, playerZ, cos, sin, scale, centerX, centerY,
                viewRadius, minX, minY, maxX, maxY);

        // North indicator: with the map rotated to the player's heading, up is not north.
        double northX = sin;
        double northY = -cos;
        double markerX = centerX + northX * (mapSize / 2.0 - 7);
        double markerY = centerY + northY * (mapSize / 2.0 - 7);
        if (markerX >= minX && markerX <= maxX && markerY >= minY && markerY <= maxY) {
            drawNorthMarker(graphics, mc, markerX, markerY);
        }

        HudDraw.endBlock(graphics, drawing);
    }

    /**
     * Road names on the mini-map, so a route can be read without opening the full map.
     * Only named roads: most of a fresh network is unnamed, and a placeholder on all of them would bury the names that exist. Labels that do not fit inside the panel, or that would overprint one already placed, are dropped.
     * Whether a road is the piece that carries the name comes from the grouping, and the road is culled against the panel before it is asked: asking chainContaining per named road built an index of the whole network and was the panel's dominant cost and its largest source of garbage.
     */
    private static void drawMiniMapLabels(GuiGraphics graphics, Minecraft mc, RoadNetwork network,
                                          double playerX, double playerZ, double cos, double sin,
                                          double scale, double centerX, double centerY,
                                          double viewRadius, double minX, double minY,
                                          double maxX, double maxY) {
        List<double[]> placed = new ArrayList<>();
        RoadChains.Grouping grouping = RoadChains.cachedGrouping(network);
        for (RoadSegment segment : network.segments()) {
            String name = segment.name();
            if (name == null) {
                continue;
            }
            double[] mid = segment.midpoint();
            if (Math.abs(mid[0] - playerX) > viewRadius || Math.abs(mid[1] - playerZ) > viewRadius) {
                continue;
            }
            if (!grouping.carriesLabel(segment)) {
                continue;
            }
            double x = screenX(mid[0] - playerX, mid[1] - playerZ, cos, sin, scale, centerX);
            double y = screenY(mid[0] - playerX, mid[1] - playerZ, cos, sin, scale, centerY);

            // Along the line, with the angle taken through this map's own rotation: the panel turns with the player, so a road's screen direction is not its world direction. The linear part of the transform gives the screen direction; the centre and the scale cancel out of the angle.
            int last = segment.vertexCount() - 1;
            double wdx = segment.x(last) - segment.x(0);
            double wdz = segment.z(last) - segment.z(0);
            float angle = HudDraw.labelAngle(wdx * cos - wdz * sin, wdx * sin + wdz * cos);

            int width = mc.font.width(name);
            double[] extents = HudDraw.rotatedExtents(width, LABEL_HEIGHT, angle);
            // The box that is actually painted: the text stays centred on the same point, so rotating it does not shift it off the road.
            double centreY = y - 4 + LABEL_HEIGHT / 2.0;
            double boxX = x - extents[0] / 2.0;
            double boxY = centreY - extents[1] / 2.0;
            if (boxX < minX + 1 || boxX + extents[0] > maxX - 1
                    || boxY < minY + 1 || boxY + extents[1] > maxY - 1) {
                continue;
            }
            boolean clash = false;
            for (double[] other : placed) {
                if (boxX < other[0] + other[2] && other[0] < boxX + extents[0]
                        && boxY < other[1] + other[3] && other[1] < boxY + extents[1]) {
                    clash = true;
                    break;
                }
            }
            if (clash) {
                continue;
            }
            placed.add(new double[] {boxX, boxY, extents[0], extents[1]});

            // Road names take the map-label colour rather than the readout's: the map is the backdrop, so a name on it has to sit under the trip text in weight.
            // A rotated label. 1.21.6 moved the GUI matrix stack from a PoseStack to JOML's Matrix3x2fStack: for a 2D translate-and-rotate the two are the same operation under the new name.
            PoseStack pose = graphics.pose();
            pose.pushPose();
            pose.translate(x, centreY, 0.0);
            pose.mulPose(Axis.ZP.rotation(angle));
            graphics.drawString(mc.font, name, -width / 2, -4,
                    UiMotion.fade(UiTheme.mapLabel(), open), false);
            pose.popPose();
        }
    }

    /**
     * Whether a one-block piece of a road is wholly outside the reach box around the player.
     * Only a guard to keep far-away geometry out of the clipper; emitClipped does the clipping. The previous test asked whether either end was beyond the bound, which threw away a road running in from outside even though the part inside belonged on screen, so the bound is the map's own corner distance rather than its half-width -- too generous costs a handful of clipped quads, too strict costs a visible road.
     */
    private static boolean outsideReach(double ax, double az, double bx, double bz,
                                        double playerX, double playerZ, double reach) {
        return Math.min(ax, bx) > playerX + reach || Math.max(ax, bx) < playerX - reach
                || Math.min(az, bz) > playerZ + reach || Math.max(az, bz) < playerZ - reach;
    }

    /** A filled dart showing which way the player is facing: always up, given the rotation. */
    private static void drawPlayerArrow(HudDraw.VertexSink out,
                                        double cx, double cy) {
        double size = 4.5;
        emitQuad(out, 
                cx, cy - size,
                cx + size * 0.75, cy + size * 0.75,
                cx, cy + size * 0.3,
                cx - size * 0.75, cy + size * 0.75,
                UiMotion.fade(UiTheme.player(), open));
    }

    private static void drawNorthMarker(GuiGraphics graphics, Minecraft mc, double x, double y) {
        graphics.drawString(mc.font, "N", (int) Math.round(x) - 2, (int) Math.round(y) - 4,
                UiMotion.fade(UiTheme.text(), open), false);
    }

    // --------------------------------------------------------------------- info

    /**
     * The readout under the map, drawn from the value both layouts share.
     * The three branches are the readout's three answers: the arrival banner, the absence of a route, then the live trip. The two dead readings draw a straight arrow in their status colour, keeping the marker in the same cell so the block does not move when the state changes.
     */
    private static void drawInfo(GuiGraphics graphics, Minecraft mc, int x, int y, int mapSize,
                                 NavHudReadout readout) {
        Font font = mc.font;
        if (readout.destinationName() == null) {
            return;
        }

        if (readout.arrived()) {
            NavHudShapes.drawTurnArrow(graphics, x + 11, y + 12,
                    readout.arrowDegrees(), UiMotion.fade(readout.arrowColor(), open));
            graphics.drawString(font, readout.arrivalLine(),
                    x + READOUT_TEXT_X, y + 6, UiMotion.fade(readout.arrowColor(), open), false);
            graphics.drawString(font, readout.destinationName(), x + READOUT_TEXT_X, y + 18,
                    UiMotion.fade(UiTheme.textSecondary(), open), false);
        } else if (!readout.hasRoute()) {
            NavHudShapes.drawTurnArrow(graphics, x + 11, y + 12,
                    readout.arrowDegrees(), UiMotion.fade(readout.arrowColor(), open));
            graphics.drawString(font, readout.noRouteLine(),
                    x + READOUT_TEXT_X, y + 6, UiMotion.fade(readout.arrowColor(), open), false);
        } else {
            drawRouteReadout(graphics, mc, x, y, mapSize, readout);
        }

        // Last, and text, so nothing follows it through the quad consumer the arrow opened.
        drawNarratorHint(graphics, font, x, y + READOUT_HINT_Y, mapSize, readout);
    }

    /**
     * The turn, the distance, the progress bar and the remaining line: the live trip readout.
     * Transit and turn used to be two methods, each finding its own words and number; that work is in NavHudReadout now, and the only difference left is the marker at the left -- a stop square for a transit cue, a turn arrow otherwise. One row layout, so the two cannot drift into different spacing.
     */
    private static void drawRouteReadout(GuiGraphics graphics, Minecraft mc, int x, int y,
                                         int mapSize, NavHudReadout readout) {
        Font font = mc.font;
        if (readout.transit()) {
            // A square rather than an arrow: an arrow would claim a junction, and there is no junction being asked about -- the marker says a stop and nothing more.
            NavHudShapes.drawTransitMarker(graphics, x + 11, y + 12, open);
        } else {
            NavHudShapes.drawTurnArrow(graphics, x + 11, y + 12,
                    readout.arrowDegrees(), UiMotion.fade(readout.arrowColor(), open));
        }

        // Distance to the turn is the number that matters, so it gets the large treatment. Now has already been decided by the readout, at the same distance the spoken announcement uses.
        graphics.drawString(font, readout.distance(), x + READOUT_TEXT_X, y + 2,
                UiMotion.fade(UiTheme.textStrong(), open), false);
        graphics.drawString(font,
                font.plainSubstrByWidth(readout.instruction(), mapSize - READOUT_TEXT_X - 2),
                x + READOUT_TEXT_X, y + 14, UiMotion.fade(UiTheme.textSecondary(), open), false);

        drawTripProgress(graphics, font, x, y, y + 30, mapSize, readout);
    }

    /**
     * The progress bar and remaining time/distance under the instruction.
     */
    private static void drawTripProgress(GuiGraphics graphics, Font font, int x, int y, int barY,
                                         int mapSize, NavHudReadout readout) {
        // The bar is fed the eased fraction rather than the readout's own: trip progress moves in steps, and a bar that jumped by those steps would read as a counter instead of a journey.
        NavHudShapes.drawProgressBar(graphics, x, barY, mapSize, 5,
                smoothProgress(readout.progress()));

        int color = readout.offRoute() ? UiTheme.warn() : UiTheme.textSecondary();
        graphics.drawString(font, readout.remaining(), x, barY + 9, UiMotion.fade(color, open), false);
    }

    // ----------------------------------------------------------------- progress

    /**
     * The fraction the progress bar is drawn at, chasing the readout's own.
     * Here rather than in either layout because both draw the same bar from the same trip: a copy per layout would step whenever the player switched the map display mode.
     * Read exactly once per frame, by whichever layout drew the bar: a follow advances by this frame's delta each time it is read, so reading it twice runs the bar at double speed.
     */
    static float smoothProgress(double target) {
        progressShown = UiMotion.follow(progressShown, (float) target, UiMotion.FOLLOW_SECONDS);
        return progressShown;
    }

    /**
     * Puts the bar back at nothing, for a layout that has finished leaving the screen. Without this the next trip's bar would run backwards down from the last one's finish during its fade-in.
     */
    static void forgetProgress() {
        progressShown = 0.0F;
    }

    /**
     * Says why nothing is being spoken, when the player has asked for speech and cannot have it.
     * Only a speech engine that failed to load causes this, so it is rare -- but a toggle that looks on and produces nothing reads as a broken feature, and the log is not where a player looks. Wrapped rather than clipped: it is worded to fit one line at the panel's width, and the second line is there so a longer translation cannot be cut in half.
     * The note is part of the readout value because the panel's height depends on whether the rows exist; the wrapping stays here because the panel's width decides where they break.
     */
    private static void drawNarratorHint(GuiGraphics graphics, Font font, int x, int y, int mapSize,
                                         NavHudReadout readout) {
        if (readout.narratorHint() == null) {
            return;
        }
        List<FormattedCharSequence> lines = font.split(readout.narratorHint(), mapSize);
        int count = Math.min(NARRATOR_HINT_LINES, lines.size());
        for (int i = 0; i < count; i++) {
            graphics.drawString(font, lines.get(i), x, y + i * NARRATOR_HINT_LINE_HEIGHT,
                    UiMotion.fade(UiTheme.warn(), open), false);
        }
    }

    // ------------------------------------------------------------------ geometry

    private static double screenX(double dx, double dz, double cos, double sin,
                                  double scale, double centerX) {
        return centerX + (dx * cos - dz * sin) * scale;
    }

    private static double screenY(double dx, double dz, double cos, double sin,
                                  double scale, double centerY) {
        return centerY + (dx * sin + dz * cos) * scale;
    }

    /** Draws a marker, skipping it entirely when it falls outside the map. */
    private static void emitMarker(HudDraw.VertexSink out, double x, double y,
                                   int argb, double minX, double minY, double maxX, double maxY) {
        if (x < minX || x > maxX || y < minY || y > maxY) {
            return;
        }
        emitDisc(out, x, y, 2.6, argb, 0xFF);
    }

    /** A place's marker, skipped entirely when it falls outside the map. */
    private static void emitPlaceMarkerClipped(HudDraw.VertexSink out, double x,
                                              double y, double minX, double minY, double maxX,
                                              double maxY) {
        if (x < minX || x > maxX || y < minY || y > maxY) {
            return;
        }
        HudDraw.emitPlaceMarker(out, x, y, HudDraw.PLACE_MARKER_SMALL_PX * 0.5,
                UiMotion.fade(UiTheme.place(), open));
    }
}
