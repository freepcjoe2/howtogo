// The two loaders build the same nine commands; only the source type and registration differ (NeoForge: RegisterClientCommandsEvent with CommandSourceStack; Fabric: ClientCommandManager with FabricClientCommandSource).
// The class is written twice rather than conditioned inside, because the source type appears in nine signatures. The command names, bodies and messages are identical in both halves.
package bili.dongsz.howtogo;

import bili.dongsz.howtogo.api.SelfChecks;
import bili.dongsz.howtogo.client.AdminDivisionScreen;
import bili.dongsz.howtogo.client.DestinationScreen;
import bili.dongsz.howtogo.client.MapDataScreen;
import bili.dongsz.howtogo.client.MapDataTransfer;
import bili.dongsz.howtogo.client.MapImportScreen;
import bili.dongsz.howtogo.client.Narration;
import bili.dongsz.howtogo.client.Navigation;
import bili.dongsz.howtogo.client.PlaceAddressView;
import bili.dongsz.howtogo.client.RoadStore;
import bili.dongsz.howtogo.client.RoadSyncClient;
import bili.dongsz.howtogo.client.Screens;
import bili.dongsz.howtogo.client.SelfTest;
import bili.dongsz.howtogo.client.WorldFiles;
import bili.dongsz.howtogo.place.AdminDivision;
import bili.dongsz.howtogo.place.ResolvedPlaceAddress;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.route.Destination;
import bili.dongsz.howtogo.store.RoutePreferenceStore;
import bili.dongsz.howtogo.worlddata.WorldArchive;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The mod's own commands: open the terminal, end the trip, switch how you are travelling.
 * Client commands because everything they do is state this client keeps and means nothing to the server: no round trip, no server-side mod, no permission, so a player on someone else's server gets the same commands.
 * Opening a screen is deferred a tick: a command runs inside the chat screen's handling of the typed line, so a screen opened from there is replaced again when the chat screen closes.
 */
public final class HowToGoCommand {

    private static final String ROOT = "howtogo";
    private static final String ALIAS = "htg";

    /** Work deferred out of command handling to the next client tick. */
    private static Runnable pending;

    private HowToGoCommand() {
    }

    /**
     * Registers the commands on the client's own dispatcher, so the tree is rebuilt whenever the client is -- a reconnect or a server change -- and never goes stale.
     */
    public static void onRegisterClientCommands(RegisterClientCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        // Registered twice rather than redirected: a redirect would put one node in two trees, and the dispatcher is rebuilt from scratch each time, so a second build costs nothing.
        dispatcher.register(tree(ROOT));
        dispatcher.register(tree(ALIAS));
    }

    /** Runs whatever a command had to leave for the next tick. */
    public static void tick() {
        Runnable action = pending;
        if (action == null) {
            return;
        }
        pending = null;
        try {
            action.run();
        } catch (Throwable t) {
            // This runs in the client tick, where a failure would take the game down; a screen that will not open is not worth that.
            HowToGo.LOGGER.error("[HowToGo] opening a screen from a command failed", t);
        }
    }

    private static LiteralArgumentBuilder<CommandSourceStack> tree(String name) {
        return Commands.literal(name)
                .executes(HowToGoCommand::help)
                .then(Commands.literal("terminal")
                        .executes(HowToGoCommand::terminal))
                .then(Commands.literal("stop")
                        .executes(HowToGoCommand::stop))
                .then(Commands.literal("selftest")
                        .executes(HowToGoCommand::selfTest))
                .then(Commands.literal("data")
                        .executes(HowToGoCommand::mapData))
                .then(Commands.literal("export")
                        .executes(HowToGoCommand::mapExport))
                .then(Commands.literal("import")
                        .executes(HowToGoCommand::mapImportOpen)
                        .then(Commands.argument("archive", StringArgumentType.greedyString())
                                .executes(HowToGoCommand::mapImportFile)))
                .then(Commands.literal("upload")
                        .executes(HowToGoCommand::upload))
                .then(Commands.literal("sync")
                        .executes(HowToGoCommand::syncStatus)
                        .then(Commands.literal("status")
                                .executes(HowToGoCommand::syncStatus)))
                .then(Commands.literal("divisions")
                        .executes(HowToGoCommand::divisionsScreen))
                .then(Commands.literal("division")
                        .executes(HowToGoCommand::divisionsList)
                        .then(Commands.literal("list")
                                .executes(HowToGoCommand::divisionsList))
                        .then(Commands.literal("here")
                                .executes(HowToGoCommand::divisionsHere))
                        .then(Commands.literal("add")
                                .then(Commands.argument("level", StringArgumentType.word())
                                        .suggests((context, builder) -> {
                                            for (AdminDivision.Level level : AdminDivision.Level.values()) {
                                                builder.suggest(level.id());
                                            }
                                            return builder.buildFuture();
                                        })
                                        .then(Commands.argument("x1", IntegerArgumentType.integer())
                                                .then(Commands.argument("z1", IntegerArgumentType.integer())
                                                        .then(Commands.argument("x2", IntegerArgumentType.integer())
                                                                .then(Commands.argument("z2", IntegerArgumentType.integer())
                                                                        .then(Commands.argument("name", StringArgumentType.greedyString())
                                                                                .executes(HowToGoCommand::divisionAdd))))))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("id", IntegerArgumentType.integer(1))
                                        .executes(HowToGoCommand::divisionRemove))))
                .then(Commands.literal("tts")
                        .executes(HowToGoCommand::ttsToggle)
                        .then(Commands.literal("on").executes(ctx -> ttsSet(ctx, true)))
                        .then(Commands.literal("off").executes(ctx -> ttsSet(ctx, false)))
                        .then(Commands.literal("test").executes(HowToGoCommand::ttsTest)))
                .then(Commands.literal("voice")
                        .executes(HowToGoCommand::ttsToggle)
                        .then(Commands.literal("on").executes(ctx -> ttsSet(ctx, true)))
                        .then(Commands.literal("off").executes(ctx -> ttsSet(ctx, false)))
                        .then(Commands.literal("test").executes(HowToGoCommand::ttsTest)));
    }

    /** Says what the command does rather than doing something surprising with no arguments. */
    private static int help(CommandContext<CommandSourceStack> context) {
        // One argument per placeholder, all the same string: the lang line spells each subcommand out in full, and a shortfall makes the whole line fail to format and shows the raw pattern.
        String root = "/" + ROOT;
        say(context, Component.translatable("command.howtogo.help",
                root, root, root, root, root, root, root, root, root, root));
        return 1;
    }

    /**
     * Opens the destination picker, the same screen the main screen's button opens. The parent screen is read on the tick the screen is built, so whatever the player is looking at then is what it returns to.
     */
    private static int terminal(CommandContext<CommandSourceStack> context) {
        pending = () -> {
            Minecraft minecraft = Minecraft.getInstance();
            Screens.set(new DestinationScreen(Screens.of(minecraft)));
        };
        say(context, Component.translatable("command.howtogo.terminal"));
        return 1;
    }

    /**
     * Opens the map transfer screen: export this world's map, or import one over it. Deferred a tick like terminal(), for the same reason.
     */
    private static int mapData(CommandContext<CommandSourceStack> context) {
        pending = () -> {
            Minecraft minecraft = Minecraft.getInstance();
            Screens.set(new MapDataScreen(Screens.of(minecraft)));
        };
        say(context, Component.translatable("command.howtogo.mapdata"));
        return 1;
    }

    /** howtogo import without a file: the same screen, which is the one that lists archives. */
    private static int mapImportOpen(CommandContext<CommandSourceStack> context) {
        pending = () -> {
            Minecraft minecraft = Minecraft.getInstance();
            Screens.set(new MapDataScreen(Screens.of(minecraft)));
        };
        say(context, Component.translatable("command.howtogo.import.open"));
        return 1;
    }

    /**
     * Exports the current world's map and reports where the archive went. No confirmation because nothing is replaced -- the worst an accidental export costs is a file in the exports folder -- and the folder is a clickable open_file link.
     */
    private static int mapExport(CommandContext<CommandSourceStack> context) {
        try {
            WorldArchive.Packed packed = MapDataTransfer.exportNow();
            Component folder = Component.translatable("command.howtogo.export.open_folder")
                    .withStyle(Style.EMPTY
                            .withColor(ChatFormatting.AQUA)
                            .withUnderlined(true)
                            // Same event, same folder: the rule that rewrites the OPEN_URL site above also rewrites this one for the nodes that name a subclass per action.
                            .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_FILE,
                                    MapDataTransfer.exportsDirectory().toAbsolutePath().toString())));
            say(context, Component.translatable("command.howtogo.export.done",
                    packed.file.getFileName().toString(), packed.files,
                    MapDataTransfer.humanSize(packed.bytes), folder));
            return 1;
        } catch (IOException | RuntimeException failed) {
            HowToGo.LOGGER.warn("[HowToGo] map export failed: {}", failed.toString());
            context.getSource().sendFailure(
                    Component.translatable("command.howtogo.export.failed", MapDataTransfer.describe(failed)));
            return 0;
        }
    }

    /**
     * Reads an archive named on the command line and opens the overwrite warning for it. Reading it here makes a wrong path fail in chat, where the player typed it. The import itself still waits for the warning's button: a command line is not consent to overwrite a world.
     */
    private static int mapImportFile(CommandContext<CommandSourceStack> context) {
        String typed = StringArgumentType.getString(context, "archive");
        Path archive = Path.of(typed);
        if (!archive.isAbsolute()) {
            archive = Minecraft.getInstance().gameDirectory.toPath().resolve(archive);
        }
        archive = archive.normalize();
        try {
            WorldArchive.Contents contents = MapDataTransfer.inspect(archive);
            Path finalArchive = archive;
            pending = () -> {
                Minecraft minecraft = Minecraft.getInstance();
                Screens.set(new MapImportScreen(Screens.of(minecraft), Screens.of(minecraft),
                        finalArchive, contents));
            };
            say(context, Component.translatable("command.howtogo.import.confirm"));
            return 1;
        } catch (IOException | RuntimeException failed) {
            HowToGo.LOGGER.warn("[HowToGo] could not read map archive {}: {}", archive,
                    failed.toString());
            context.getSource().sendFailure(Component.translatable("command.howtogo.import.failed",
                    MapDataTransfer.describe(failed)));
            return 0;
        }
    }

    /**
     * Runs the mod's own checks against the open world and reports what they found: whether the roads the player drew are the roads the mod loaded, whether the lines can carry a journey across the world as it stands, and what the guidance would say on the way. It sets a destination and puts back the one being navigated, which is why this says so before it runs; see SelfTest.
     * The report goes to the log in full and to chat one line at a time. Checks contributed by other mods run after this mod's own and land in the same report.
     */
    private static int selfTest(CommandContext<CommandSourceStack> context) {
        List<String> lines;
        int failed = 0;
        try {
            List<SelfTest.Result> results = new ArrayList<>(SelfTest.run());
            for (SelfChecks.Outcome outcome : SelfChecks.runAll()) {
                results.add(new SelfTest.Result(outcome.name(), outcome.ok(), outcome.detail()));
            }
            lines = new ArrayList<>(results.size() + 2);
            for (SelfTest.Result result : results) {
                if (!result.ok()) {
                    failed++;
                }
                HowToGo.logInfo("[HowToGo] selftest | {} | {} | {}", result.ok() ? "ok" : "FAIL",
                        result.name(), result.detail());
                lines.add(Component.translatable(
                                result.ok() ? "command.howtogo.selftest.ok" : "command.howtogo.selftest.fail",
                                Component.translatable(result.name()), result.detail())
                        .getString());
            }
        } catch (RuntimeException | LinkageError broke) {
            // A check that throws is itself the answer; the command must not die with it, so the stack is written down and reported as a failure.
            HowToGo.LOGGER.error("[HowToGo] selftest could not run", broke);
            say(context, Component.translatable("command.howtogo.selftest.broken", String.valueOf(broke)));
            return 0;
        }
        say(context, Component.translatable("command.howtogo.selftest.header", failed,
                lines.size()));
        for (String line : lines) {
            say(context, Component.literal(line));
        }
        return failed == 0 ? 1 : 0;
    }

    /** Ends the trip, if there is one. */
    private static int stop(CommandContext<CommandSourceStack> context) {
        Destination target = Navigation.target();
        if (target == null) {
            say(context, Component.translatable("command.howtogo.stop.none"));
            return 0;
        }
        Navigation.clear();
        say(context, Component.translatable("command.howtogo.stop", target.name()));
        return 1;
    }

    private static int syncStatus(CommandContext<CommandSourceStack> context) {
        for (Component line : RoadSyncClient.statusLines()) {
            say(context, line);
        }
        return 1;
    }

    private static int upload(CommandContext<CommandSourceStack> context) {
        say(context, RoadSyncClient.uploadCurrent());
        return 1;
    }

    private static int divisionsScreen(CommandContext<CommandSourceStack> context) {
        pending = () -> {
            Minecraft minecraft = Minecraft.getInstance();
            Screens.set(new AdminDivisionScreen(Screens.of(minecraft)));
        };
        say(context, Component.translatable("command.howtogo.divisions.open"));
        return 1;
    }

    private static int divisionsList(CommandContext<CommandSourceStack> context) {
        RoadNetwork network = RoadStore.get();
        if (network.divisionCount() == 0) {
            say(context, Component.translatable("command.howtogo.division.empty"));
            return 1;
        }
        say(context, Component.translatable("command.howtogo.division.list_header",
                network.divisionCount()));
        for (AdminDivision div : network.divisions()) {
            say(context, Component.literal(String.format(Locale.ROOT,
                    "  #%d [%s] %s (%d,%d)..(%d,%d)%s",
                    div.id(), div.level().id(), div.name(),
                    div.minX(), div.minZ(), div.maxX(), div.maxZ(),
                    div.hasParent() ? " parent=#" + div.parentId() : "")));
        }
        return 1;
    }

    private static int divisionsHere(CommandContext<CommandSourceStack> context) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return 0;
        }
        int x = (int) Math.round(mc.player.getX());
        int z = (int) Math.round(mc.player.getZ());
        ResolvedPlaceAddress resolved = PlaceAddressView.resolveAt(x, z, null);
        String formatted = resolved.format(RoadConfig.addressFormatMode(),
                PlaceAddressView.preferEasternLocale());
        if (formatted.isEmpty()) {
            say(context, Component.translatable("command.howtogo.division.here_none", x, z));
        } else {
            say(context, Component.translatable("command.howtogo.division.here", x, z, formatted));
        }
        return 1;
    }

    private static int divisionAdd(CommandContext<CommandSourceStack> context) {
        String rawLevel = StringArgumentType.getString(context, "level");
        AdminDivision.Level level = AdminDivision.Level.byId(rawLevel);
        if (level == null) {
            context.getSource().sendFailure(
                    Component.translatable("command.howtogo.division.bad_level", rawLevel));
            return 0;
        }
        int x1 = IntegerArgumentType.getInteger(context, "x1");
        int z1 = IntegerArgumentType.getInteger(context, "z1");
        int x2 = IntegerArgumentType.getInteger(context, "x2");
        int z2 = IntegerArgumentType.getInteger(context, "z2");
        String name = StringArgumentType.getString(context, "name").strip();
        if (name.isEmpty()) {
            context.getSource().sendFailure(
                    Component.translatable("command.howtogo.division.bad_name"));
            return 0;
        }
        RoadNetwork network = RoadStore.get();
        int id = network.allocateDivisionId();
        AdminDivision div = AdminDivision.ofRect(id, level, name, 0, x1, z1, x2, z2);
        network.putDivision(div);
        RoadStore.markDirty();
        say(context, Component.translatable("command.howtogo.division.added",
                id, level.id(), name, div.minX(), div.minZ(), div.maxX(), div.maxZ()));
        return 1;
    }

    private static int divisionRemove(CommandContext<CommandSourceStack> context) {
        int id = IntegerArgumentType.getInteger(context, "id");
        if (RoadStore.get().removeDivision(id)) {
            RoadStore.markDirty();
            say(context, Component.translatable("command.howtogo.division.removed", id));
            return 1;
        }
        context.getSource().sendFailure(
                Component.translatable("command.howtogo.division.not_found", id));
        return 0;
    }

    private static int ttsToggle(CommandContext<CommandSourceStack> context) {
        return ttsSet(context, !RoutePreferenceStore.voiceAnnouncements());
    }

    private static int ttsSet(CommandContext<CommandSourceStack> context, boolean on) {
        RoutePreferenceStore.setVoiceAnnouncements(on);
        RoadConfig.setVoiceAnnouncements(on);
        RoadConfig.save();
        say(context, Component.translatable(on
                ? "command.howtogo.tts.on"
                : "command.howtogo.tts.off"));
        return 1;
    }

    private static int ttsTest(CommandContext<CommandSourceStack> context) {
        boolean ok = Narration.testVoice();
        say(context, Component.translatable(ok
                ? "screen.howtogo.settings.tts_test.ok"
                : "screen.howtogo.settings.tts_test.unavailable"));
        return ok ? 1 : 0;
    }

    private static void say(CommandContext<CommandSourceStack> context, Component message) {
        context.getSource().sendSuccess(() -> message, false);
    }
}
