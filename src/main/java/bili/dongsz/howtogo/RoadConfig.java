// The config, in the two shapes the loaders offer.
// NeoForge generates the file from a ForgeConfigSpec, with a screen built from it.
// Fabric has no config service, so the same keys are parsed from a TOML file.
// The accessor surface is identical; only storage, loading and defaults differ.
package bili.dongsz.howtogo;

import bili.dongsz.howtogo.client.HudAnchor;
import bili.dongsz.howtogo.client.MapDisplayMode;
import bili.dongsz.howtogo.client.RoadLabelStyle;
import bili.dongsz.howtogo.client.UiTheme;
import bili.dongsz.howtogo.road.ColorHex;
import bili.dongsz.howtogo.road.RoadClass;
import bili.dongsz.howtogo.route.RoutePreference;
import bili.dongsz.howtogo.route.RoutePreferences;
import bili.dongsz.howtogo.route.TravelMode;
import bili.dongsz.howtogo.transit.TransitLine;
import net.minecraftforge.common.ForgeConfigSpec;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;

/**
 * Client configuration, written to config/howtogo-client.toml and reloadable through the mod config UI. Every value here is taste or drawing-dependent; nothing is hard-coded in the algorithms.
 */
public final class RoadConfig {

    public static final ForgeConfigSpec SPEC;

    private static final Map<RoadClass, ForgeConfigSpec.DoubleValue> ON_ROAD_TOLERANCE =
            new EnumMap<>(RoadClass.class);

    /**
     * The colour each class of road and each kind of transit line is drawn in, as two sections of the same shape.
     * Separate because they answer different questions: the colour of a railway on the ground and of a rail line over it are deliberately different, and changing one is not asking for the other.
     */
    private static final ColorSection ROAD_COLORS =
            new ColorSection("road_colors", RoadClass::color);
    private static final ColorSection LINE_COLORS =
            new ColorSection("transit_line_colors", RoadConfig::defaultTransitLineColor);

    /**
     * One "colour per class" section: its values, and the parsed number cached against the text.
     * Caching matters because a road colour is read once per segment per frame, so the text is parsed once. The raw string is what says whether the parse still holds, so a config-screen change takes effect next frame.
     * Concurrent because these are read from several threads and writing the same value twice is harmless.
     */
    private static final class ColorSection {

        private final String name;
        private final ToIntFunction<RoadClass> defaults;
        private final Map<RoadClass, ForgeConfigSpec.ConfigValue<String>> values =
                new EnumMap<>(RoadClass.class);
        private final Map<RoadClass, ParsedColor> parsed = new ConcurrentHashMap<>();
        /**
         * The bad text last reported per class, so one broken entry is one warning and not one per frame.
         */
        private final Map<RoadClass, String> reported = new ConcurrentHashMap<>();

        ColorSection(String name, ToIntFunction<RoadClass> defaults) {
            this.name = name;
            this.defaults = defaults;
        }

        void define(ForgeConfigSpec.Builder builder, Iterable<RoadClass> classes) {
            for (RoadClass roadClass : classes) {
                String key = keyOf(roadClass);
                values.put(roadClass, builder
                        .translation("howtogo.configuration." + name + "." + key)
                        .define(key, ColorHex.formatRgb(defaults.applyAsInt(roadClass))));
            }
        }

        /** The configured colour of one class, or its default while there is no usable value. */
        int get(RoadClass roadClass) {
            ForgeConfigSpec.ConfigValue<String> value = values.get(roadClass);
            int fallback = defaults.applyAsInt(roadClass);
            if (value == null) {
                return fallback;
            }
            String text;
            try {
                text = value.get();
            } catch (IllegalStateException notLoadedYet) {
                return fallback;
            }
            if (text == null) {
                // A config value with no entry cannot be produced by this format, but this is read
                text = "";
            }
            ParsedColor cached = parsed.get(roadClass);
            if (cached != null && Objects.equals(cached.text(), text)) {
                return cached.argb();
            }
            Integer read = ColorHex.parseOrNull(text);
            if (read == null) {
                if (!Objects.equals(reported.put(roadClass, text), text)) {
                    HowToGo.LOGGER.warn("[HowToGo] {}.{} is not a colour: '{}'; using {}",
                            name, keyOf(roadClass), text, ColorHex.formatRgb(fallback));
                }
                read = fallback;
            } else {
                // Fixed since the last visit: a later breakage earns its own warning rather
                reported.remove(roadClass);
            }
            parsed.put(roadClass, new ParsedColor(text, read));
            return read;
        }

        private static String keyOf(RoadClass roadClass) {
            return roadClass.name().toLowerCase(Locale.ROOT);
        }
    }

    /** A written colour and the number it was read as, kept together so they cannot disagree. */
    private record ParsedColor(String text, int argb) {
    }

    /** The interface theme; see uiTheme() and UiTheme. */
    private static final ForgeConfigSpec.EnumValue<UiTheme.Mode> UI_THEME;
    /**
     * Where the map half of navigation is drawn: this mod's own panel, or Xaero's Minimap.
     * See mapDisplayMode() for the fallback rule. An enum so the config screen cycles the two answers rather than accepting a misspelling, and the file holds the constant name.
     */
    private static final ForgeConfigSpec.EnumValue<MapDisplayMode> MAP_DISPLAY_MODE;
    /**
     * How a road's own label is drawn: its name, its sign, or both.
     * An enum for the same reason as MAP_DISPLAY_MODE: no spelling to get wrong.
     */
    private static final ForgeConfigSpec.EnumValue<RoadLabelStyle> ROAD_LABEL_STYLE;
    private static final ForgeConfigSpec.BooleanValue UI_ANIMATIONS;
    private static final ForgeConfigSpec.EnumValue<HudAnchor> COMPACT_HUD_ANCHOR;
    private static final ForgeConfigSpec.IntValue COMPACT_HUD_OFFSET_X;
    private static final ForgeConfigSpec.IntValue COMPACT_HUD_OFFSET_Y;
    private static final ForgeConfigSpec.ConfigValue<String> DEFAULT_TRAVEL_MODE;
    private static final ForgeConfigSpec.ConfigValue<String> ROUTE_PREFERENCE;
    private static final ForgeConfigSpec.ConfigValue<List<? extends String>> AVOID_ROAD_CLASSES;
    private static final ForgeConfigSpec.BooleanValue PREFER_MAJOR_ROADS;
    private static final ForgeConfigSpec.BooleanValue FALL_BACK_TO_WALKING_WHEN_SLOWER;
    private static final ForgeConfigSpec.BooleanValue TRANSIT_MIXED;
    private static final ForgeConfigSpec.DoubleValue TRANSIT_WAIT_SECONDS;
    private static final ForgeConfigSpec.BooleanValue TRANSIT_BOARD_ONLY;
    private static final ForgeConfigSpec.BooleanValue VOICE_ANNOUNCEMENTS;
    private static final ForgeConfigSpec.BooleanValue STRAIGHT_ANNOUNCEMENTS;
    private static final ForgeConfigSpec.BooleanValue CREATE_TRAIN_TRACKS;
    private static final ForgeConfigSpec.ConfigValue<List<? extends String>> CREATE_TRACK_BLOCK_IDS;
    private static final ForgeConfigSpec.ConfigValue<List<? extends String>> CREATE_STATION_BLOCK_IDS;
    private static final ForgeConfigSpec.IntValue CREATE_TRACK_SCAN_RADIUS;
    private static final ForgeConfigSpec.DoubleValue STATION_SNAP_BLOCKS;
    /**
     * How far a walker may cross open country that no road covers, in blocks.
     * The first and last hop is always walked -- a player standing in a field is a walk from the road, not a routing failure -- so this bounds the middle of a trip, and only on the surface. Cars and rides have their own rules in TravelMode because their limits come from road width and platform distance, not taste.
     */
    private static final ForgeConfigSpec.DoubleValue WALK_OFFROAD_BLOCKS;
    private static final ForgeConfigSpec.IntValue CREATE_TRACK_CHUNKS_PER_SECOND;
    private static final ForgeConfigSpec.BooleanValue DEBUG_LOG;
    private static final ForgeConfigSpec.BooleanValue LOG_INFO;
    private static final ForgeConfigSpec.BooleanValue WEBMAP_AUTO_START;
    private static final ForgeConfigSpec.IntValue WEBMAP_PORT;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();

        builder.comment(
                        "The colour each class of road is drawn in.",
                        "Written as \"#RRGGBB\", or as \"#AARRGGBB\" when the road is meant to be",
                        "translucent, which is the order Java writes an ARGB number in. A value that",
                        "is not a colour is ignored once and the class keeps its own default.",
                        "This is the colour of the class everywhere it is drawn: the world map, the",
                        "navigation panel's map, the destination picker's map, the map's own legend",
                        "and the browser map. The browser map is served the colours with the roads, so",
                        "it follows a reload at once; the world map reads this every frame, so a",
                        "change made in the config screen shows up without a restart.")
                .translation("howtogo.configuration.road_colors")
                .push("road_colors");
        ROAD_COLORS.define(builder, List.of(RoadClass.values()));
        builder.pop();

        builder.comment(
                        "The colour each kind of public transport line is drawn in.",
                        "A line's kind is the road it runs on -- rail, water, ice, road or air -- and it is",
                        "the colour of the line itself and of the stop markers it owns on the world",
                        "map, not the colour of the track underneath it (that is road_colors above).",
                        "The same format as road_colors: \"#RRGGBB\" or \"#AARRGGBB\", and a value that",
                        "is not a colour is ignored once in favour of the kind's own.")
                .translation("howtogo.configuration.transit_line_colors")
                .push("transit_line_colors");
        LINE_COLORS.define(builder, TransitLine.kinds());
        builder.pop();

        builder.comment(
                        "How far from the drawn line still counts as being on the road, in blocks.",
                        "A route is only re-planned once the player is further out than the tolerance",
                        "of the road they are meant to be on. Wide roads deserve a wider tolerance",
                        "than footpaths, which is why this is per class rather than a single number.")
                .translation("howtogo.configuration.on_road_tolerance_blocks")
                .push("on_road_tolerance_blocks");
        for (RoadClass roadClass : RoadClass.values()) {
            String key = roadClass.name().toLowerCase(Locale.ROOT);
            ON_ROAD_TOLERANCE.put(roadClass, builder
                    .translation("howtogo.configuration.on_road_tolerance_blocks." + key)
                    .defineInRange(key, defaultTolerance(roadClass), 1.0, 128.0));
        }
        builder.pop();

        // Fourth in the file deliberately: after the three lists a player tunes once and before
        UI_THEME = builder.comment(
                        "Which style this mod's interfaces are drawn in.",
                        "",
                        "\"dark\" is the black style the mod has always had. \"light\" is the white one:",
                        "white sheets, near-black text and the blue of Google Maps for anything that can",
                        "be acted on, which keeps the same simple, flat, text-and-hairline look the dark",
                        "style has.",
                        "",
                        "\"auto\" -- the default -- follows the world: the white style while the sky is",
                        "bright and the black one once it is dark, and always the black one in the",
                        "Nether, the End and any other dimension that declares no sky. It asks the game",
                        "for the same sky-brightness value the sky itself is shaded by, so it turns over",
                        "when the sun does, and a thunderstorm darkens the interface along with the",
                        "world.",
                        "",
                        "This is a client setting: nothing here is sent to a server and nothing in the",
                        "world changes. A change takes effect on the next frame drawn, in every screen",
                        "this mod opens -- including the navigation panel and the destination page on",
                        "MCphone -- so there is no restart and no need to reload the world.")
                .translation("howtogo.configuration.ui_theme")
                .defineEnum("ui_theme", UiTheme.Mode.AUTO);

        // Right after the theme, the same kind of decision: how the interface looks rather
        UI_ANIMATIONS = builder.comment(
                        "Whether this mod's interfaces animate.",
                        "",
                        "On -- the default -- every screen this mod opens fades and rises into place,",
                        "every button and row changes state over about a tenth of a second instead of",
                        "in a single frame, panels unfold, lists travel to their new scroll position",
                        "and the navigation panel appears when a trip starts rather than blinking",
                        "into existence.",
                        "",
                        "Off makes every one of those an instantaneous change, exactly as the mod",
                        "behaved before it animated. Nothing else about the interface changes: the",
                        "same screens, the same controls, the same colours.",
                        "",
                        "It is a client setting and nothing in the world changes. A change takes",
                        "effect on the next frame -- including on the settings screen you are looking",
                        "at -- so it can be tried and undone without a restart.")
                .translation("howtogo.configuration.ui_animations")
                .define("ui_animations", true);

        MAP_DISPLAY_MODE = builder.comment(
                        "Where the map half of navigation is drawn.",
                        "",
                        "\"hud\" -- the default -- draws it in this mod's own navigation panel: a card",
                        "in the corner of the screen holding a small rotating map with the roads, the",
                        "route, the turn markers and the destination on it, and the trip readout under",
                        "it. This is the panel the mod has always had, and it works with nothing else",
                        "installed.",
                        "",
                        "\"xaero_minimap\" draws the map half on Xaero's Minimap instead: the route, the",
                        "turn markers and the destination are drawn over its map, and this mod's HUD",
                        "keeps only a small card carrying what a map cannot show -- the turn arrow, the",
                        "distance to the turn, what is left of the trip and the progress bar.",
                        "",
                        "The second answer needs Xaero's Minimap (id \"xaerominimap\") installed and",
                        "this build compiled against it. If either is missing, or if registering with",
                        "it fails, the first answer is used instead and one line in the log says what",
                        "was missing -- so a player who selects it and sees the panel keep its map can",
                        "find out why.",
                        "",
                        "This is a client setting: nothing here is sent to a server and nothing in the",
                        "world changes. On NeoForge a change takes effect on the next frame; the Fabric",
                        "file is read at startup, as every value in it is.")
                .translation("howtogo.configuration.map_display_mode")
                .defineEnum("map_display_mode", MapDisplayMode.defaultMode());

        // Right under the map display mode, the same question asked about the roads themselves
        ROAD_LABEL_STYLE = builder.comment(
                        "How a road's own label is drawn on the map.",
                        "",
                        "\"name\" -- the default -- prints the road's name along it, as the mod always",
                        "has.",
                        "",
                        "\"sign\" prints a small sign instead, when the road has one: a card in its",
                        "category's colour with the road's number in it, like a Chinese road sign.",
                        "A road with no number keeps its name, so unnumbered roads look unchanged.",
                        "",
                        "\"mixed\" puts both in one card: the number, and the name under it scaled to",
                        "fit inside the card.",
                        "",
                        "Categories and their colours are set in the category editor; this only",
                        "chooses which of the two a road shows.")
                .translation("howtogo.configuration.road_label_style")
                .defineEnum("road_label_style", RoadLabelStyle.defaultStyle());

        COMPACT_HUD_ANCHOR = builder.comment(
                        "Which corner the small readout-only card hangs from, in the",
                        "xaero_minimap display mode.",
                        "",
                        "The default is \"bottom_left\": Xaero's Minimap's own default corner is the",
                        "top-left, so putting the card at the bottom of the screen keeps the two off",
                        "each other, and the bottom edge is out of the way of everything at eye level.",
                        "A player whose chat history is long, or who has moved Xaero's Minimap to that",
                        "corner, can move the card with this and the two offsets below.",
                        "",
                        "The two offsets below move the card further in from its corner, in pixels at",
                        "the current GUI scale. Leaving them at zero keeps it at the standard margin,",
                        "which is what most installs want.")
                .translation("howtogo.configuration.compact_hud_anchor")
                .defineEnum("compact_hud_anchor", HudAnchor.defaultAnchor());

        COMPACT_HUD_OFFSET_X = builder.comment(
                        "How far the small readout card sits from its corner's edge, in pixels.",
                        "Zero is the standard screen margin. Positive values move it further from",
                        "that edge, into the screen. See compact_hud_anchor for which corner.")
                .translation("howtogo.configuration.compact_hud_offset_x")
                .defineInRange("compact_hud_offset_x", 0, -200, 200);

        COMPACT_HUD_OFFSET_Y = builder.comment(
                        "How far the small readout card sits from its corner's top or bottom edge,",
                        "in pixels. Zero is the standard screen margin; positive values move it",
                        "further from that edge, into the screen. See compact_hud_anchor.")
                .translation("howtogo.configuration.compact_hud_offset_y")
                .defineInRange("compact_hud_offset_y", 0, -200, 200);

        STATION_SNAP_BLOCKS = builder.comment(
                        "How close to a stop of the journey still counts as being at that stop, in",
                        "blocks. A station is a place and not a point: the platform a player waits on can",
                        "be a good many blocks from the track's centreline, and an interchange is several",
                        "such stops standing together. Inside this radius of any stop the journey calls",
                        "at, the player is treated as being at the station rather than off the route,",
                        "which is what keeps a platform, a car park and a connecting footbridge from",
                        "reading as a wrong turn. It also decides how far from a road or track a place",
                        "may stand and still be markable as a station.",
                        "It is not the reach the planner binds a stop to its line with: a stop's marked",
                        "point is placed on the line it belongs to at the nearest point within the line",
                        "editor's own station judgement (256 blocks), and the walk between the two is an",
                        "ordinary walking leg. So a station that stands off its railway is still served,",
                        "without this distance having to be raised to reach it.")
                .translation("howtogo.configuration.station_snap_blocks")
                .defineInRange("station_snap_blocks", 32.0, 1.0, 256.0);

        WALK_OFFROAD_BLOCKS = builder.comment(
                        "How far a walker may cross open country that no road covers, in blocks.",
                        "The first and last hop of a walking trip is walked whatever this says: a",
                        "player standing in a field is forty blocks from the road, not unroutable.",
                        "This number is the middle of a trip: the longest step from the end of one",
                        "road to the next when they do not quite meet. Only road ends can be left",
                        "this way, and only on the surface (storey 0), because a footpath on a bridge",
                        "and the one under it are not the same ground. Two ends of one road are not",
                        "joined this way: that road already connects them, and the straight chord",
                        "would cut across its own curve.",
                        "The upper bound is 256: a crossing longer than that is no longer a step off",
                        "the road, it is a route across the map, and the router does not look for one.",
                        "A car and a ride do not use this number. A car may only be as far from its",
                        "road's centre as the road is wide, and a ride may only be as far from its",
                        "line as a platform is from it (RoadRouter.platformReach; a station's marked",
                        "place standing further off is placed on the line and walked to).")
                .translation("howtogo.configuration.walk_offroad_blocks")
                .defineInRange("walk_offroad_blocks", 32.0, 0.0, 256.0);

        DEFAULT_TRAVEL_MODE = builder.comment(
                        "Travel mode navigation starts in, and the one the estimates are made for.",
                        "Valid ids: \"walk\" and \"transit\".")
                .translation("howtogo.configuration.default_travel_mode")
                .define("default_travel_mode", TravelMode.WALK.id());

        ROUTE_PREFERENCE = builder.comment(
                        "What a best route means.",
                        "\"fastest_time\" weighs every road by the pace the mode makes on it;",
                        "\"shortest_distance\" ignores pace and follows the shortest line of roads.",
                        "Valid ids: \"fastest_time\" and \"shortest_distance\".")
                .translation("howtogo.configuration.route_preference")
                .define("route_preference", RoutePreference.FASTEST_TIME.id());

        AVOID_ROAD_CLASSES = builder.comment(
                        "Road classes to keep out of the route entirely, for player and vehicle alike.",
                        "Valid ids: \"highway\", \"road\", \"path\", \"rail\", \"water\", \"ice\" and \"air\";",
                        "unknown entries are ignored. Empty by default.")
                // Water is what the list exists for, so it is what the config UI offers to add.
                .translation("howtogo.configuration.avoid_road_classes")
                .defineListAllowEmpty(List.of("avoid_road_classes"), java.util.Collections::emptyList,
                        element -> element instanceof String);

        PREFER_MAJOR_ROADS = builder.comment(
                        "Whether footpaths are discouraged rather than banned: they cost 1.6 times as",
                        "much and so are taken only when they are the only way through or genuinely",
                        "much shorter. Banning them outright would make trips unroutable for no",
                        "reason the player could see on the map.")
                .translation("howtogo.configuration.prefer_major_roads")
                .define("prefer_major_roads", false);

        FALL_BACK_TO_WALKING_WHEN_SLOWER = builder.comment(
                        "Whether a trip whose chosen mode comes out slower than walking, or finds no",
                        "route at all, is planned on foot instead, with the readout saying so.",
                        "A public transport journey that exists is never replaced this way: the walk",
                        "is offered as an alternative, not as a substitution.")
                .translation("howtogo.configuration.fall_back_to_walking_when_slower")
                .define("fall_back_to_walking_when_slower", true);

        TRANSIT_MIXED = builder.comment(
                        "Whether public transport mixes walking and lines.",
                        "On, a journey may walk between two lines' stops that do not form an",
                        "interchange -- a few hundred blocks along the walking network -- and the",
                        "middle of that walk is planned the way walking navigation plans it, never a",
                        "straight line between the two stops.",
                        "The mode stays line-first: a journey that rides at least one line is kept",
                        "even when walking the whole way would be quicker, because that is the mode",
                        "the player asked for. Walking the whole way is the fallback only when no",
                        "line can carry the trip. Off, a journey changes lines only where the two",
                        "stops stand at one interchange.")
                .translation("howtogo.configuration.transit_mixed")
                .define("transit_mixed", true);

        TRANSIT_WAIT_SECONDS = builder.comment(
                        "Seconds spent waiting for a service, charged once at every boarding -- the",
                        "first one included -- and again at every change of lines.",
                        "A line here has no timetable to read, so this is the average wait rather than",
                        "a departure time: a service that comes every two minutes is sixty. It is part",
                        "of the estimate as well as of the search, because a journey chosen for saving",
                        "forty seconds of walking and losing two minutes of waiting is not a journey",
                        "anyone would take. Zero is a valid answer for a network where the vehicles are",
                        "always there.")
                .translation("howtogo.configuration.transit_wait_seconds")
                .defineInRange("transit_wait_seconds", 60.0, 0.0, 3600.0);

        TRANSIT_BOARD_ONLY = builder.comment(
                        "Whether a public transport journey is guided by boarding and alighting only:",
                        "the readout and the voice name the station to get on at and the one to get off",
                        "at, and never call a turn. On by default, because a passenger on a line is being",
                        "carried: the only decisions left to them are which stop to get off at and, at a",
                        "change, which line to board, while the turns of the walk to the stop and away",
                        "from it are the walk's own and are still called. The destination picker carries",
                        "the same switch, for players who never open this file.")
                .translation("howtogo.configuration.transit_board_only")
                .define("transit_board_only", true);

        VOICE_ANNOUNCEMENTS = builder.comment(
                        "Whether navigation events -- the trip being started, the turn ahead, the turn",
                        "now, arrival and going off route -- are spoken aloud. Off by default: speech",
                        "talks over whatever the client is already playing, and a phrase read out at",
                        "every junction is a taste not everyone shares. This is the only switch: the",
                        "client's own narrator setting is deliberately not consulted, so turning it on",
                        "is enough to hear something. The destination picker carries the same switch,",
                        "for players who never open this file.")
                .translation("howtogo.configuration.voice_announcements")
                .define("voice_announcements", false);

        STRAIGHT_ANNOUNCEMENTS = builder.comment(
                        "Whether a real junction the route carries straight through is called out.",
                        "On by default, because a crossing road is a decision the player can get wrong:",
                        "the readout's own \"continue straight\" says nothing about where that decision",
                        "is, so the junction gets a call with its distance and then a \"go straight\" as",
                        "the player reaches it. Off, the junctions are skipped and the readout goes back",
                        "to the distance-free \"continue straight\", which is what it did before this",
                        "call existed. Only the declared default: the settings screen's toggle keeps the",
                        "player's answer in the preference store, which falls back to this whenever",
                        "there is none.")
                .translation("howtogo.configuration.straight_announcements")
                .define("straight_announcements", true);

        CREATE_TRAIN_TRACKS = builder.comment(
                        "Whether Create's train tracks are read out of the loaded chunks and offered as",
                        "rail, and Create's train stations offered as destinations. No dependency is",
                        "needed in either direction: the blocks are recognised by their registry name,",
                        "so with Create absent the layer is simply empty and nothing else changes.",
                        "Read-only either way -- never saved with the roads, never editable -- and",
                        "turning this off empties the layer on the next client tick.")
                .translation("howtogo.configuration.create_train_tracks")
                .define("create_train_tracks", true);

        CREATE_TRACK_BLOCK_IDS = builder.comment(
                        "Block ids, #tags, or namespace:prefix* wildcards to read as track.",
                        "Includes Create tracks (#create:tracks) and Create: Steam 'n' Rails tracks (railways:track_*).",
                        "\"create:fake_track\" is ignored unless matched explicitly.")
                .translation("howtogo.configuration.create_track_block_ids")
                .defineListAllowEmpty(List.of("create_track_block_ids"),
                        () -> List.of("create:track", "#create:tracks", "railways:track_*"),
                        element -> element instanceof String);

        CREATE_STATION_BLOCK_IDS = builder.comment(
                        "Block ids, #tags, or namespace:prefix* wildcards whose positions become station destinations.",
                        "\"create:track_station\" is Create's Train Station.")
                .translation("howtogo.configuration.create_station_block_ids")
                .defineListAllowEmpty(List.of("create_station_block_ids"),
                        () -> List.of("create:track_station", "railways:track_station"),
                        element -> element instanceof String);

        CREATE_TRACK_SCAN_RADIUS = builder.comment(
                        "How far from the player, in blocks, chunks are read for tracks. A square rather",
                        "than a disc, because chunks are square. The cost of one pass grows with the",
                        "square of this, so a large radius makes a pass over the map take longer rather",
                        "than making any single moment heavier -- the work done at once is capped by",
                        "create_track_chunks_per_second.")
                .translation("howtogo.configuration.create_track_scan_radius")
                .defineInRange("create_track_scan_radius", 192, 16, 512);

        CREATE_TRACK_CHUNKS_PER_SECOND = builder.comment(
                        "How many chunks one second of the track scan may read, in a single batch once a",
                        "second. All of this feature's cost is here: a chunk holding no track costs one",
                        "palette test per section, and only a section whose palette does hold one is",
                        "walked block by block. At the default radius a batch of 20 sweeps the whole",
                        "square in about half a minute, nearest chunks first, and the chunk underfoot is",
                        "read every second whatever this says. Raise it to sweep sooner; lower it if a",
                        "batch ever shows up as a stutter.",
                        "The old key name was create_track_chunks_per_tick, which was a per-tick figure;",
                        "the name changed because the cadence did, so the old entry in an existing file",
                        "is no longer read.")
                .translation("howtogo.configuration.create_track_chunks_per_second")
                .defineInRange("create_track_chunks_per_second", 20, 1, 512);

        DEBUG_LOG = builder.comment(
                        "Whether this mod's own diagnostics are written to the log.",
                        "They are measurements of how the mod is working rather than reports about the",
                        "player: the rail layer's one line a second, the map's drawing cost, what an MTR",
                        "reading turned into, the arithmetic of a planned route, and the geometry of any",
                        "line drawn as a straight step. Every one of them is worth having while something",
                        "is being investigated, and none of them is worth a file that grows all session,",
                        "so they are off by default. Warnings and errors are not affected: a problem is",
                        "always reported.")
                .translation("howtogo.configuration.debug_log")
                .define("debug_log", false);

        LOG_INFO = builder.comment(
                        "Whether the mod's ordinary progress lines are written to the log.",
                        "These are the autosave, re-read and route reports, the editing mode's on and",
                        "off notes, and the one-off lifecycle lines: everything that is chatter once it",
                        "has been read once, and everything the settings screen's log switch exists to",
                        "quiet. On by default -- a mod that logs nothing at all is a mod you cannot",
                        "report a bug about -- and warnings and errors are not affected either way:",
                        "a problem is always reported.")
                .translation("howtogo.configuration.log_info")
                .define("log_info", true);

        WEBMAP_AUTO_START = builder.comment(
                        "Whether the browser map's local server is started as soon as a world is",
                        "loaded, rather than waiting for the /howtogo webmap command.",
                        "It listens on the two loopback addresses only -- 127.0.0.1 and ::1 -- and",
                        "there is deliberately no key that widens that to the network, so this is not",
                        "a switch about exposure, only about whether the port is open before the player",
                        "asks for it. Off by default: a mod that opens a listening socket without being",
                        "asked is a mod that shows up in a firewall list nobody asked for.")
                .translation("howtogo.configuration.webmap_auto_start")
                .define("webmap_auto_start", false);

        WEBMAP_PORT = builder.comment(
                        "The port the browser map is served on: http://127.0.0.1:<port>/",
                        "If it is taken, the nine ports above it are tried in turn and the address",
                        "actually bound is the one written into the chat message, so a bookmark can be",
                        "kept correct after a fallback. Set it to something memorable rather than to",
                        "something free: the port is a thing a player types.")
                .translation("howtogo.configuration.webmap_port")
                .defineInRange("webmap_port", 7573, 1024, 65535);

        SPEC = builder.build();
    }

    private RoadConfig() {
    }

    /**
     * Default tolerance before any configuration, per class.
     * A tolerance is not the road's width but how far off the drawn line still counts as on it, and the drawn line is one polyline through the middle. Too tight is the expensive mistake -- a driver on the far carriageway, a walker on the pavement or a boat off the centreline are still on their road -- while too wide only makes the reading vague until the next re-plan. Water is widest because a boat is not tied to a line at all; footpaths are tightest because eight blocks off a footpath is genuinely off it.
     */
    private static double defaultTolerance(RoadClass roadClass) {
        return switch (roadClass) {
            case HIGHWAY -> 24.0;
            case ROAD -> 16.0;
            case PATH -> 8.0;
            case RAIL -> 16.0;
            case WATER -> 32.0;
            case ICE -> 12.0;
            case AIR -> 48.0;
        };
    }

    /** Tolerance for the given class, falling back to a sane value before configs have loaded. */
    public static double onRoadTolerance(RoadClass roadClass) {
        ForgeConfigSpec.DoubleValue value = ON_ROAD_TOLERANCE.get(roadClass);
        if (value == null) {
            return defaultTolerance(roadClass);
        }
        try {
            return value.get();
        } catch (IllegalStateException notLoadedYet) {
            return defaultTolerance(roadClass);
        }
    }

    /**
     * The colour a class of road is drawn in, as road_colors.<class> says.
     * The class's own colour stands in when the entry is missing, has not been read or is not a colour; the last is reported once per value rather than once per drawn segment. See ColorHex.
     */
    public static int roadColor(RoadClass roadClass) {
        return ROAD_COLORS.get(roadClass);
    }

    /**
     * The colour a kind of public transport line is drawn in.
     * By kind rather than per line: a player who wants two rail lines told apart has made a railway map rather than a transport map. The track underneath keeps the road class's colour, so the pair reads as a service over ground. Same fallback and warning rules as roadColor.
     */
    public static int transitLineColor(RoadClass kind) {
        return LINE_COLORS.get(kind);
    }

    /**
     * The colour a transit line of a kind is drawn in when nothing is configured.
     * Deliberately not the road class's colour: a rail line in rail's orange would read as a piece of railway, and the map already draws the railway underneath. This is the palette used before line colours were configurable, so a player who touches nothing sees the map they always saw.
     */
    private static int defaultTransitLineColor(RoadClass kind) {
        if (kind == null) {
            return 0xFFB8E986;
        }
        return switch (kind) {
            case RAIL -> 0xFF8AB4FF;
            case WATER -> 0xFF3FA9F5;
            case ICE -> 0xFF9FE8FF;
            case AIR -> 0xFFC4B5FD;
            default -> 0xFFB8E986;
        };
    }

    public static Map<RoadClass, Integer> roadColors() {
        Map<RoadClass, Integer> colours = new EnumMap<>(RoadClass.class);
        for (RoadClass roadClass : RoadClass.values()) {
            colours.put(roadClass, roadColor(roadClass));
        }
        return Map.copyOf(colours);
    }

    /**
     * Configured starting travel mode, or null while the config has not been read.
     * Null rather than a default so the caller can tell "not read" from "says walk", and re-read once the value exists instead of pinning the default.
     */
    public static TravelMode defaultTravelMode() {
        try {
            return TravelMode.byId(DEFAULT_TRAVEL_MODE.get());
        } catch (IllegalStateException notLoadedYet) {
            return null;
        }
    }

    public static RoutePreference routePreference() {
        try {
            return RoutePreference.byId(ROUTE_PREFERENCE.get());
        } catch (IllegalStateException notLoadedYet) {
            return RoutePreference.FASTEST_TIME;
        }
    }

    /**
     * Classes the player asked to avoid, empty before the config is read.
     * Ids that name no class are dropped here, so an out-of-date or misspelled entry costs one entry and nothing else.
     */
    public static Set<RoadClass> avoidedRoadClasses() {
        List<? extends String> ids;
        try {
            ids = AVOID_ROAD_CLASSES.get();
        } catch (IllegalStateException notLoadedYet) {
            return Set.of();
        }
        if (ids == null || ids.isEmpty()) {
            return Set.of();
        }
        EnumSet<RoadClass> avoided = EnumSet.noneOf(RoadClass.class);
        for (String id : ids) {
            RoadClass roadClass = RoadClass.byId(id);
            if (roadClass != null) {
                avoided.add(roadClass);
            }
        }
        return avoided;
    }

    /** Whether minor roads are penalised; off before the config loads. */
    public static boolean preferMajorRoads() {
        try {
            return PREFER_MAJOR_ROADS.get();
        } catch (IllegalStateException notLoadedYet) {
            return false;
        }
    }

    /** Whether a slower-than-walking trip is replanned on foot; on before the config loads. */
    public static boolean fallBackToWalkingWhenSlower() {
        try {
            return FALL_BACK_TO_WALKING_WHEN_SLOWER.get();
        } catch (IllegalStateException notLoadedYet) {
            return true;
        }
    }

    /** Whether public transport may mix walking and lines; on before the config loads. */
    public static boolean transitMixed() {
        try {
            return TRANSIT_MIXED.get();
        } catch (IllegalStateException notLoadedYet) {
            return true;
        }
    }

    /**
     * Seconds of waiting one boarding of a service costs, or the declared default before the config is read.
     */
    public static double transitWaitSeconds() {
        try {
            return TRANSIT_WAIT_SECONDS.get();
        } catch (IllegalStateException notLoadedYet) {
            return 60.0;
        }
    }

    /**
     * Whether navigation events are spoken aloud; off before the config loads.
     * Only the declared default: the picker's switch writes its choice to the preference store, which re-seeds from here when there is no saved choice.
     */
    public static boolean voiceAnnouncements() {
        try {
            return VOICE_ANNOUNCEMENTS.get();
        } catch (IllegalStateException notLoadedYet) {
            return false;
        }
    }

    /**
     * Whether a real junction the route carries straight through is called out; on before the config loads.
     * Only the declared default: the settings toggle writes to the preference store, which falls back here. Route#maneuvers reads the store, so this is only the fallback for a player who never touched the setting.
     */
    public static boolean straightAnnouncements() {
        try {
            return STRAIGHT_ANNOUNCEMENTS.get();
        } catch (IllegalStateException notLoadedYet) {
            return true;
        }
    }

    /**
     * Whether a transit journey is guided by boarding and alighting only; on before the config loads.
     * Only the declared default; the picker's switch keeps the answer in the preference store. The value answered before load is the declared one, so nothing acts on the opposite of what the file says.
     */
    public static boolean transitBoardOnly() {
        try {
            return TRANSIT_BOARD_ONLY.get();
        } catch (IllegalStateException notLoadedYet) {
            return true;
        }
    }

    /**
     * Whether diagnostics are written to the log, off before the config loads. Read by HowToGo.diagnostic, the one gate every diagnostic line goes through.
     */
    public static boolean debugLog() {
        try {
            return DEBUG_LOG.get();
        } catch (IllegalStateException notLoadedYet) {
            return false;
        }
    }

    /**
     * Whether the mod's ordinary progress lines are written to the log, on before the config loads. Read by HowToGo.logInfo, the one gate every ordinary line goes through; the settings screen's log switch answers here, while warnings and errors stay on the logger directly.
     */
    public static boolean logInfo() {
        try {
            return LOG_INFO.get();
        } catch (IllegalStateException notLoadedYet) {
            return true;
        }
    }

    /**
     * How close to a stop of the journey counts as being at that stop, in blocks.
     * Inside this radius of any stop the journey calls at -- a platform, a second platform, the forecourt -- the player is at the station, not off the route.
     */
    public static double stationSnapBlocks() {
        try {
            return STATION_SNAP_BLOCKS.get();
        } catch (IllegalStateException notLoadedYet) {
            return 32.0;
        }
    }

    // How far a walker may cross open country between two road ends, in blocks; the first and last
    public static double walkOffroadBlocks() {
        try {
            return WALK_OFFROAD_BLOCKS.get();
        } catch (IllegalStateException notLoadedYet) {
            return 32.0;
        }
    }

    /**
     * The interface theme in force, or the declared default before the config is read.
     * One read in one place so every screen gets the same answer. UiTheme turns this mode plus the world's sky brightness into the palette pair. AUTO is the default: white by day and black by night is what a player would design, and it never looks out of place.
     */
    public static UiTheme.Mode uiTheme() {
        try {
            return UI_THEME.get();
        } catch (IllegalStateException notLoadedYet) {
            return UiTheme.Mode.AUTO;
        }
    }

    /**
     * Whether this mod's interfaces animate, on before the config is read.
     * Read by UiMotion once per frame per animated thing, so the body is the spec read alone. Default on, same as the JSON arm.
     */
    public static boolean uiAnimations() {
        try {
            return UI_ANIMATIONS.get();
        } catch (IllegalStateException notLoadedYet) {
            return true;
        }
    }

    /**
     * Where the map half of navigation is drawn, or the declared default before the config is read.
     * HUD is the default: existing behaviour, and the one mode that cannot be defeated by another mod being missing. This reports what the player asked for; NavMapMode decides what is possible and writes the fallback line.
     */
    public static MapDisplayMode mapDisplayMode() {
        try {
            return MAP_DISPLAY_MODE.get();
        } catch (IllegalStateException notLoadedYet) {
            return MapDisplayMode.defaultMode();
        }
    }

    /**
     * How a road's own label is drawn, or the declared default before the config is read.
     * NAME is the default, so an untouched install draws the map it always drew; a road with no number draws the same in every mode.
     */
    public static RoadLabelStyle roadLabelStyle() {
        try {
            return ROAD_LABEL_STYLE.get();
        } catch (IllegalStateException notLoadedYet) {
            return RoadLabelStyle.defaultStyle();
        }
    }

    /** Which corner the readout-only card hangs from, or the declared default before the config loads. */
    public static HudAnchor compactHudAnchor() {
        try {
            return COMPACT_HUD_ANCHOR.get();
        } catch (IllegalStateException notLoadedYet) {
            return HudAnchor.defaultAnchor();
        }
    }

    /** How far inside that corner's horizontal edge the card sits, in pixels. */
    public static int compactHudOffsetX() {
        try {
            return COMPACT_HUD_OFFSET_X.get();
        } catch (IllegalStateException notLoadedYet) {
            return 0;
        }
    }

    /** How far inside that corner's vertical edge the card sits, in pixels. */
    public static int compactHudOffsetY() {
        try {
            return COMPACT_HUD_OFFSET_Y.get();
        } catch (IllegalStateException notLoadedYet) {
            return 0;
        }
    }

    /**
     * The routing policy in force, read in one go so a single plan cannot be costed half by the old policy and half by the new after a reload.
     */
    public static RoutePreferences routePreferences() {
        return new RoutePreferences(routePreference(), avoidedRoadClasses(), preferMajorRoads());
    }


    /** Whether the track layer is on; on before the config loads. */
    public static boolean createTrainTracks() {
        try {
            return CREATE_TRAIN_TRACKS.get();
        } catch (IllegalStateException notLoadedYet) {
            return true;
        }
    }

    /** Block ids, tags, or wildcards to read as track, empty only when the config says so. */
    public static List<? extends String> createTrackBlockIds() {
        return configuredList(CREATE_TRACK_BLOCK_IDS,
                List.of("create:track", "#create:tracks", "railways:track_*"));
    }

    /** Block ids, tags, or wildcards whose positions become destinations. */
    public static List<? extends String> createStationBlockIds() {
        return configuredList(CREATE_STATION_BLOCK_IDS,
                List.of("create:track_station", "railways:track_station"));
    }

    /** Scan radius around the player in blocks, or the declared default before the config loads. */
    public static int createTrackScanRadius() {
        try {
            return CREATE_TRACK_SCAN_RADIUS.get();
        } catch (IllegalStateException notLoadedYet) {
            return 192;
        }
    }

    /** Chunks one second of the scan may read, or the declared default before the config loads. */
    public static int createTrackChunksPerSecond() {
        try {
            return CREATE_TRACK_CHUNKS_PER_SECOND.get();
        } catch (IllegalStateException notLoadedYet) {
            return 20;
        }
    }

    private static List<? extends String> configuredList(
            ForgeConfigSpec.ConfigValue<List<? extends String>> value, List<String> fallback) {
        try {
            List<? extends String> loaded = value.get();
            return loaded == null ? List.of() : loaded;
        } catch (IllegalStateException notLoadedYet) {
            return fallback;
        }
    }

    /** The port the browser map asks for, or the declared default before the config is read. */
    public static int webMapPort() {
        try {
            return WEBMAP_PORT.get();
        } catch (IllegalStateException notLoadedYet) {
            return 7573;
        }
    }

    /** Whether the browser map's server starts with the first world loaded; off before the config loads. */
    public static boolean webMapAutoStart() {
        try {
            return WEBMAP_AUTO_START.get();
        } catch (IllegalStateException notLoadedYet) {
            return false;
        }
    }

    // The settings screen writes through these instead of through the spec: one named method per

    public static void setUiTheme(UiTheme.Mode mode) {
        write(UI_THEME, mode == null ? UiTheme.Mode.AUTO : mode);
    }

    public static void setUiAnimations(boolean on) {
        write(UI_ANIMATIONS, on);
    }

    public static void setMapDisplayMode(MapDisplayMode mode) {
        write(MAP_DISPLAY_MODE, mode == null ? MapDisplayMode.defaultMode() : mode);
    }

    public static void setRoadLabelStyle(RoadLabelStyle style) {
        write(ROAD_LABEL_STYLE, style == null ? RoadLabelStyle.defaultStyle() : style);
    }

    public static void setCompactHudAnchor(HudAnchor anchor) {
        write(COMPACT_HUD_ANCHOR, anchor == null ? HudAnchor.defaultAnchor() : anchor);
    }

    public static void setCompactHudOffsetX(int pixels) {
        write(COMPACT_HUD_OFFSET_X, clamp(pixels, -200, 200));
    }

    public static void setCompactHudOffsetY(int pixels) {
        write(COMPACT_HUD_OFFSET_Y, clamp(pixels, -200, 200));
    }

    public static void setDefaultTravelMode(TravelMode mode) {
        write(DEFAULT_TRAVEL_MODE, (mode == null ? TravelMode.WALK : mode).id());
    }

    public static void setFallBackToWalkingWhenSlower(boolean on) {
        write(FALL_BACK_TO_WALKING_WHEN_SLOWER, on);
    }

    public static void setTransitMixed(boolean on) {
        write(TRANSIT_MIXED, on);
    }

    public static void setWalkOffroadBlocks(double blocks) {
        write(WALK_OFFROAD_BLOCKS, clamp(blocks, 0.0, 256.0));
    }

    public static void setStationSnapBlocks(double blocks) {
        write(STATION_SNAP_BLOCKS, clamp(blocks, 1.0, 256.0));
    }

    public static void setTransitWaitSeconds(double seconds) {
        write(TRANSIT_WAIT_SECONDS, clamp(seconds, 0.0, 3600.0));
    }

    public static void setCreateTrainTracks(boolean on) {
        write(CREATE_TRAIN_TRACKS, on);
    }

    public static void setWebMapAutoStart(boolean on) {
        write(WEBMAP_AUTO_START, on);
    }

    public static void setLogInfo(boolean on) {
        write(LOG_INFO, on);
    }

    /**
     * Writes one value, and does nothing before the file has been read.
     * ConfigValue#set assumes a loaded config and throws otherwise, so the guard lives here rather than in fifteen setters.
     */
    private static <T> void write(ForgeConfigSpec.ConfigValue<T> entry, T value) {
        if (SPEC.isLoaded()) {
            entry.set(value);
        }
    }

    /** Writes the spec to disk and fires the reload event the rest of the mod listens for. */
    public static void save() {
        if (SPEC.isLoaded()) {
            SPEC.save();
        }
    }

    /**
     * Kept for the one call site both arms share.
     * On this arm save() already fires ModConfigEvent.Reloading, whose listener re-reads the latched travel mode and invalidates RoadWeaver's layer -- the two things the JSON arm needs applyRuntimeChanges for.
     */
    public static void applyRuntimeChanges() {
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
