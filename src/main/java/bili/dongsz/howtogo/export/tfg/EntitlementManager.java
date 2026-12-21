package bili.dongsz.howtogo.export.tfg;

import bili.dongsz.howtogo.HowToGo;
import bili.dongsz.howtogo.export.tfg.entitlement.BrigadierRequirementBypass;
import bili.dongsz.howtogo.export.tfg.entitlement.CommandNormalizer;
import bili.dongsz.howtogo.export.tfg.entitlement.EntitlementAuditLogger;
import bili.dongsz.howtogo.export.tfg.entitlement.EntitlementDeltaPusher;
import bili.dongsz.howtogo.export.tfg.entitlement.EntitlementEvaluator;
import bili.dongsz.howtogo.export.tfg.entitlement.EntitlementModels;
import bili.dongsz.howtogo.export.tfg.entitlement.EntitlementScriptRuntime;
import bili.dongsz.howtogo.export.tfg.entitlement.EntitlementStore;
import bili.dongsz.howtogo.sync.RoadSyncConfig;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandRuntimeException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.fml.loading.FMLPaths;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Forge 1.20.1 server-side integration for the TFG Online Entitlement System and consolidated
 * {@code /sudo} command. Dedicated-server safe: zero client-class imports.
 */
public final class EntitlementManager {

    private static final ThreadLocal<Boolean> BYPASS_ENTITLEMENTS = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final ConcurrentHashMap<UUID, Set<String>> LAST_SYNCED_ROOTS = new ConcurrentHashMap<>();

    private static volatile MinecraftServer activeServer;
    private static volatile EntitlementStore store;
    private static volatile EntitlementAuditLogger auditLogger;
    private static volatile EntitlementScriptRuntime scriptRuntime;
    private static volatile EntitlementDeltaPusher deltaPusher;
    private static volatile EntitlementEvaluator evaluator;
    private static int tickCounter;
    private static boolean registered;

    private EntitlementManager() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        MinecraftForge.EVENT_BUS.addListener(EntitlementManager::onServerStarted);
        MinecraftForge.EVENT_BUS.addListener(EntitlementManager::onServerStopping);
        MinecraftForge.EVENT_BUS.addListener(EntitlementManager::onRegisterCommands);
        MinecraftForge.EVENT_BUS.addListener(EntitlementManager::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(EntitlementManager::onPlayerLoggedOut);
    }

    public static HelperHttpServer.EntitlementHandler createHttpHandler() {
        if (!RoadSyncConfig.entitlementsEnabled()) {
            return null;
        }
        return new HttpHandlerImpl();
    }

    private static synchronized void onServerStarted(ServerStartedEvent event) {
        activeServer = event.getServer();
        LAST_SYNCED_ROOTS.clear();
        tickCounter = 0;

        Path dataDir = FMLPaths.CONFIGDIR.get().resolve("tfgonline_helper");
        EntitlementStore newStore = new EntitlementStore(dataDir);
        newStore.start();

        EntitlementAuditLogger newAudit = new EntitlementAuditLogger(
            dataDir.resolve("audit.log"),
            msg -> HowToGo.LOGGER.info("{}", msg)
        );

        EntitlementScriptRuntime newRuntime = EntitlementScriptRuntime.createDefault(
            RoadSyncConfig.entitlementScriptMaxInstructions(),
            RoadSyncConfig.entitlementScriptMaxWallMs()
        );

        EntitlementDeltaPusher newPusher = new EntitlementDeltaPusher(
            newStore,
            newAudit,
            RoadSyncConfig::webAppUrl,
            RoadSyncConfig::webExportAuthToken,
            RoadSyncConfig::entitlementsPushEnabled
        );

        store = newStore;
        auditLogger = newAudit;
        scriptRuntime = newRuntime;
        deltaPusher = newPusher;
        evaluator = new EntitlementEvaluator(newStore, newRuntime, newPusher, newAudit);

        HowToGo.LOGGER.info(
            "[HowToGo] entitlements | initialized (dir={}, loaded={}, outbox={}, rhino={})",
            dataDir,
            newStore.size(),
            newStore.outboxSize(),
            newRuntime.isAvailable() ? "ready" : "unavailable"
        );
    }

    private static synchronized void onServerStopping(ServerStoppingEvent event) {
        if (deltaPusher != null) {
            deltaPusher.stop();
            deltaPusher = null;
        }
        if (store != null) {
            store.stop();
            store = null;
        }
        if (auditLogger != null) {
            auditLogger.stop();
            auditLogger = null;
        }
        evaluator = null;
        scriptRuntime = null;
        LAST_SYNCED_ROOTS.clear();
        activeServer = null;
    }

    private static void onRegisterCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        int sudoPerm = RoadSyncConfig.sudoPermissionLevel();

        dispatcher.register(Commands.literal("sudo")
            .requires(source -> source.hasPermission(sudoPerm))
            .then(Commands.argument("command", StringArgumentType.greedyString())
                .executes(ctx -> executeSudo(ctx.getSource(), StringArgumentType.getString(ctx, "command"))))
            .executes(ctx -> {
                ctx.getSource().sendFailure(
                    Component.literal("Usage: /sudo <command>").withStyle(ChatFormatting.RED)
                );
                return 0;
            }));

        dispatcher.register(Commands.literal("entitlement")
            .requires(source -> source.hasPermission(Commands.LEVEL_GAMEMASTERS))
            .then(Commands.literal("sync")
                .executes(ctx -> executeEntitlementSync(ctx.getSource())))
            .then(Commands.literal("status")
                .executes(ctx -> executeEntitlementStatus(ctx.getSource()))));
    }

    private static int executeSudo(CommandSourceStack source, String rawCommand) {
        String trimmed = rawCommand == null ? "" : rawCommand.trim();
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1).trim();
        }
        if (trimmed.isEmpty()) {
            source.sendFailure(Component.literal("Usage: /sudo <command>").withStyle(ChatFormatting.RED));
            return 0;
        }

        MinecraftServer server = source.getServer();
        String actorName = source.getTextName();
        UUID actorUuidObj = extractPlayerUuid(source);
        String actorUuid = actorUuidObj != null ? actorUuidObj.toString() : null;

        final String sudoCmd = trimmed;
        CommandSourceStack elevatedSource = source.withPermission(Commands.LEVEL_OWNERS);
        BrigadierRequirementBypass.ensureTreeWrapped(
            server.getCommands().getDispatcher().getRoot(),
            EntitlementManager::extractPlayerUuid
        );
        BYPASS_ENTITLEMENTS.set(Boolean.TRUE);
        try {
            int res = actorUuidObj != null
                ? BrigadierRequirementBypass.runWithBypass(
                    actorUuidObj,
                    Commands.LEVEL_OWNERS,
                    null,
                    () -> server.getCommands().performPrefixedCommand(elevatedSource, sudoCmd)
                )
                : server.getCommands().performPrefixedCommand(elevatedSource, sudoCmd);
            if (auditLogger != null) {
                auditLogger.logSudo(actorName, actorUuid, sudoCmd, res > 0, "result=" + res);
            }
            return res;
        } catch (Exception err) {
            if (auditLogger != null) {
                auditLogger.logSudo(actorName, actorUuid, sudoCmd, false, err.getMessage());
            }
            throw err;
        } finally {
            BYPASS_ENTITLEMENTS.set(Boolean.FALSE);
        }
    }

    private static int executeEntitlementSync(CommandSourceStack source) {
        EntitlementDeltaPusher pusher = deltaPusher;
        if (pusher == null) {
            source.sendFailure(Component.literal("[HowToGo] Entitlement system is not initialized."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("[HowToGo] Flushing entitlement delta outbox..."), false);
        MinecraftServer server = source.getServer();
        UUID requesterUuid = source.getEntity() instanceof ServerPlayer sp ? sp.getUUID() : null;

        pusher.flushNowAsync().thenAccept(result -> server.execute(() -> {
            Component msg = Component.literal(
                "[HowToGo] Entitlement sync: " + (result.ok() ? "OK" : "FAILED")
                    + " (sent=" + result.sentCount()
                    + ", acked=" + result.ackedCount()
                    + ") - " + result.message()
            ).withStyle(result.ok() ? ChatFormatting.GREEN : ChatFormatting.YELLOW);

            if (requesterUuid != null) {
                ServerPlayer player = server.getPlayerList().getPlayer(requesterUuid);
                if (player != null) {
                    player.sendSystemMessage(msg);
                }
            } else {
                source.sendSuccess(() -> msg, false);
            }
        }));
        return 1;
    }

    private static int executeEntitlementStatus(CommandSourceStack source) {
        EntitlementStore s = store;
        EntitlementScriptRuntime rt = scriptRuntime;
        int entCount = s != null ? s.size() : 0;
        int outboxCount = s != null ? s.outboxSize() : 0;
        String rhinoStatus = rt != null && rt.isAvailable() ? "ready" : "unavailable";
        String webUrl = RoadSyncConfig.webAppUrl().isBlank() ? "off" : RoadSyncConfig.webAppUrl();

        source.sendSuccess(() -> Component.literal(
            "[HowToGo] entitlements=" + (RoadSyncConfig.entitlementsEnabled() ? "on" : "off")
                + " | records=" + entCount
                + " | outbox=" + outboxCount
                + " | rhino=" + rhinoStatus
                + " | push=" + (RoadSyncConfig.entitlementsPushEnabled() ? webUrl : "off")
        ), false);
        return 1;
    }

    public static Integer getScopedPermissionLevel(ServerPlayer player) {
        if (player == null) {
            return null;
        }
        return BrigadierRequirementBypass.getScopedPermissionLevel(player.getUUID());
    }

    /**
     * Mixin hook at {@code Commands#performCommand} HEAD.
     * Returns {@code null} when vanilla/other-mod execution should proceed untouched, or an integer
     * command return code when the entitlement system handled (or denied) the invocation.
     */
    public static Integer tryHandlePerformCommand(
        Commands commands,
        ParseResults<CommandSourceStack> originalParse,
        String rawCommand
    ) {
        if (Boolean.TRUE.equals(BYPASS_ENTITLEMENTS.get())) {
            return null;
        }
        if (!RoadSyncConfig.entitlementsEnabled()) {
            return null;
        }
        EntitlementEvaluator eval = evaluator;
        EntitlementStore currentStore = store;
        if (eval == null || currentStore == null || originalParse == null) {
            return null;
        }

        CommandSourceStack source = originalParse.getContext().getSource();
        if (!(source.getEntity() instanceof ServerPlayer player)) {
            return null;
        }

        String rawInput = (rawCommand != null && !rawCommand.isBlank())
            ? rawCommand
            : originalParse.getReader().getString();
        CommandNormalizer.NormalizedCommand normalized = CommandNormalizer.normalize(rawInput);
        if (normalized.root().isEmpty()) {
            return null;
        }

        CommandDispatcher<CommandSourceStack> dispatcher = commands.getDispatcher();
        CommandNode<CommandSourceStack> rootNode = findRootNode(dispatcher.getRoot(), normalized.root());

        // Section 4.2 & 5.3 step 1: Vanilla permission check first!
        if (passesVanillaPermissionCheck(dispatcher, source, originalParse, normalized.command(), rootNode, player)) {
            return null;
        }

        long nowMs = System.currentTimeMillis();
        EntitlementModels.ExecutionContext execCtx = buildExecutionContext(player, normalized, currentStore, nowMs);

        EntitlementEvaluator.EvaluationResult result = eval.evaluateAndExecute(execCtx, effectivePerm -> {
            Set<CommandNode<?>> allowedNodes = BrigadierRequirementBypass.ensureSubtreeWrapped(
                rootNode,
                EntitlementManager::extractPlayerUuid
            );
            CommandSourceStack scopedSource = effectivePerm != null
                ? source.withPermission(effectivePerm)
                : source;

            BYPASS_ENTITLEMENTS.set(Boolean.TRUE);
            try {
                return BrigadierRequirementBypass.runWithBypass(
                    player.getUUID(),
                    effectivePerm,
                    allowedNodes,
                    () -> {
                        ParseResults<CommandSourceStack> dispatchParse =
                            dispatcher.parse(normalized.command(), scopedSource);
                        String parseDiag = describeParse(dispatchParse);
                        if (dispatchParse.getContext().getCommand() == null || dispatchParse.getReader().canRead()) {
                            HowToGo.LOGGER.warn(
                                "[HowToGo] entitlements | dispatch parse incomplete for {} (cmd='/{}', effectivePerm={}, {})",
                                player.getGameProfile().getName(),
                                normalized.command(),
                                effectivePerm,
                                parseDiag
                            );
                        }
                        try {
                            int code = dispatcher.execute(dispatchParse);
                            if (code <= 0) {
                                HowToGo.LOGGER.info(
                                    "[HowToGo] entitlements | command returned {} for {} (cmd='/{}', {})",
                                    code,
                                    player.getGameProfile().getName(),
                                    normalized.command(),
                                    parseDiag
                                );
                            }
                            return new EntitlementEvaluator.DispatchOutcome(code, null, parseDiag);
                        } catch (Exception err) {
                            HowToGo.LOGGER.info(
                                "[HowToGo] entitlements | command threw {} for {} (cmd='/{}', {}): {}",
                                err.getClass().getSimpleName(),
                                player.getGameProfile().getName(),
                                normalized.command(),
                                parseDiag,
                                err.getMessage()
                            );
                            return new EntitlementEvaluator.DispatchOutcome(0, err, parseDiag);
                        }
                    }
                );
            } finally {
                BYPASS_ENTITLEMENTS.set(Boolean.FALSE);
            }
        });

        if (result.status() == EntitlementEvaluator.Status.NO_CANDIDATES) {
            return null;
        }

        if (result.status() == EntitlementEvaluator.Status.EXECUTED) {
            if (result.thrownException() != null) {
                sendCommandFailure(source, normalized.command(), result.thrownException());
                return 0;
            }
            if (result.depleted()) {
                syncPlayerCommandsOnServerThread(player);
            }
            return result.commandResult();
        }

        // Structured denial message when provided by bundle script, otherwise uniform vanilla-style failure.
        EntitlementModels.DenialFeedback denial = result.denial();
        if (denial != null && denial.message() != null && !denial.message().isBlank()) {
            ChatFormatting color = switch (denial.tone()) {
                case "warning" -> ChatFormatting.GOLD;
                case "info" -> ChatFormatting.AQUA;
                default -> ChatFormatting.RED;
            };
            player.sendSystemMessage(Component.literal(denial.message()).withStyle(color));
        } else {
            player.sendSystemMessage(
                Component.translatable("commands.help.failed").withStyle(ChatFormatting.RED)
            );
        }
        return 0;
    }

    private static boolean passesVanillaPermissionCheck(
        CommandDispatcher<CommandSourceStack> dispatcher,
        CommandSourceStack source,
        ParseResults<CommandSourceStack> originalParse,
        String normalizedCommand,
        CommandNode<CommandSourceStack> rootNode,
        ServerPlayer player
    ) {
        if (originalParse.getContext().getCommand() != null && !originalParse.getReader().canRead()) {
            return true;
        }
        if (rootNode == null) {
            return true;
        }
        if (!rootNode.canUse(source)) {
            return false;
        }
        // Root is usable by vanilla permissions; verify whether failure is due to an elevated/restricted sub-node.
        Set<CommandNode<?>> allowedNodes = BrigadierRequirementBypass.ensureSubtreeWrapped(
            rootNode,
            EntitlementManager::extractPlayerUuid
        );
        ParseResults<CommandSourceStack> bypassedParse = BrigadierRequirementBypass.runWithBypass(
            player.getUUID(),
            Commands.LEVEL_OWNERS,
            allowedNodes,
            () -> dispatcher.parse(normalizedCommand, source.withPermission(Commands.LEVEL_OWNERS))
        );
        int origDepth = originalParse.getContext().getNodes().size();
        int elevDepth = bypassedParse.getContext().getNodes().size();
        boolean elevHasCommand = bypassedParse.getContext().getCommand() != null && !bypassedParse.getReader().canRead();
        boolean origHasCommand = originalParse.getContext().getCommand() != null && !originalParse.getReader().canRead();
        if ((elevHasCommand && !origHasCommand) || elevDepth > origDepth) {
            return false;
        }
        return true;
    }

    private static CommandNode<CommandSourceStack> findRootNode(
        RootCommandNode<CommandSourceStack> root,
        String normalizedRoot
    ) {
        if (root == null || normalizedRoot == null || normalizedRoot.isEmpty()) {
            return null;
        }
        CommandNode<CommandSourceStack> exact = root.getChild(normalizedRoot);
        if (exact != null) {
            return exact;
        }
        for (CommandNode<CommandSourceStack> child : root.getChildren()) {
            if (child.getName().equalsIgnoreCase(normalizedRoot)) {
                return child;
            }
        }
        return null;
    }

    private static UUID extractPlayerUuid(CommandSourceStack source) {
        if (source != null && source.getEntity() instanceof ServerPlayer player) {
            return player.getUUID();
        }
        return null;
    }

    private static String describeParse(ParseResults<CommandSourceStack> parse) {
        if (parse == null) {
            return "parse=null";
        }
        int nodes = parse.getContext().getNodes().size();
        boolean hasCmd = parse.getContext().getCommand() != null;
        String remaining = parse.getReader().getRemaining();
        StringBuilder exSb = new StringBuilder();
        for (Map.Entry<CommandNode<CommandSourceStack>, CommandSyntaxException> e : parse.getExceptions().entrySet()) {
            if (exSb.length() > 0) exSb.append("; ");
            exSb.append(e.getKey().getName()).append(':').append(e.getValue().getMessage());
        }
        return "nodes=" + nodes
            + ",hasCmd=" + hasCmd
            + ",remaining='" + remaining + "'"
            + (exSb.length() > 0 ? ",exceptions={" + exSb + "}" : "");
    }

    private static void sendCommandFailure(CommandSourceStack source, String commandLabel, Exception err) {
        if (err instanceof CommandRuntimeException cre) {
            source.sendFailure(cre.getComponent());
            return;
        }
        if (err instanceof CommandSyntaxException cse) {
            source.sendFailure(ComponentUtils.fromMessage(cse.getRawMessage()));
            if (cse.getInput() != null && cse.getCursor() >= 0) {
                int cursor = Math.min(cse.getInput().length(), cse.getCursor());
                MutableComponent detail = Component.empty()
                    .withStyle(ChatFormatting.GRAY)
                    .withStyle(style -> style.withClickEvent(
                        new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/" + commandLabel)
                    ));
                if (cursor > 10) {
                    detail.append(CommonComponents.ELLIPSIS);
                }
                detail.append(cse.getInput().substring(Math.max(0, cursor - 10), cursor));
                if (cursor < cse.getInput().length()) {
                    detail.append(
                        Component.literal(cse.getInput().substring(cursor))
                            .withStyle(ChatFormatting.RED, ChatFormatting.UNDERLINE)
                    );
                }
                detail.append(
                    Component.translatable("command.context.here")
                        .withStyle(ChatFormatting.RED, ChatFormatting.ITALIC)
                );
                source.sendFailure(detail);
            }
            return;
        }
        MutableComponent msg = Component.literal(
            err.getMessage() == null ? err.getClass().getName() : err.getMessage()
        );
        source.sendFailure(
            Component.translatable("command.failed").withStyle(style ->
                style.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, msg)))
        );
    }

    private static EntitlementModels.ExecutionContext buildExecutionContext(
        ServerPlayer player,
        CommandNormalizer.NormalizedCommand normalized,
        EntitlementStore currentStore,
        long nowMs
    ) {
        ServerLevel level = player.serverLevel();
        String dimId = level.dimension().location().toString();
        String gameMode = player.gameMode.getGameModeForPlayer().getName();
        List<String> tags = List.copyOf(player.getTags());
        boolean isOp = player.hasPermissions(Commands.LEVEL_GAMEMASTERS);

        EntitlementModels.PlayerSnapshot playerSnap = new EntitlementModels.PlayerSnapshot(
            player.getUUID().toString(),
            player.getGameProfile().getName(),
            dimId,
            player.getX(),
            player.getY(),
            player.getZ(),
            gameMode,
            tags,
            isOp
        );

        EntitlementModels.WorldSnapshot worldSnap = new EntitlementModels.WorldSnapshot(
            level.getDayTime(),
            level.getGameTime(),
            level.isDay(),
            level.isNight(),
            level.isRaining(),
            level.isThundering()
        );

        List<EntitlementModels.EntitlementRecord> allPlayerEnts =
            currentStore.getPlayerEntitlements(player.getUUID().toString());

        return new EntitlementModels.ExecutionContext(
            normalized.command(),
            normalized.root(),
            normalized.args(),
            nowMs,
            playerSnap,
            worldSnap,
            allPlayerEnts
        );
    }

    private static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !RoadSyncConfig.entitlementsEnabled()) {
            return;
        }
        tickCounter++;
        if (tickCounter % 20 != 0) {
            return;
        }
        MinecraftServer server = activeServer;
        EntitlementStore currentStore = store;
        if (server == null || currentStore == null || !server.isRunning()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            Set<String> activeNow = currentStore.getActiveRootsForPlayer(player.getUUID().toString(), nowMs);
            Set<String> prev = LAST_SYNCED_ROOTS.put(player.getUUID(), activeNow);
            if (prev != null && !prev.equals(activeNow)) {
                server.getCommands().sendCommands(player);
            }
        }
    }

    private static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            LAST_SYNCED_ROOTS.remove(player.getUUID());
        }
    }

    private static void syncPlayerCommandsByUuid(String rawUuid) {
        MinecraftServer server = activeServer;
        if (server == null || rawUuid == null || rawUuid.isBlank()) {
            return;
        }
        try {
            UUID uuid = UUID.fromString(CommandNormalizer.normalizeUuid(rawUuid));
            server.execute(() -> {
                ServerPlayer player = server.getPlayerList().getPlayer(uuid);
                if (player != null && !player.hasDisconnected()) {
                    syncPlayerCommandsOnServerThread(player);
                }
            });
        } catch (IllegalArgumentException ignored) {
        }
    }

    private static void syncAllOnlinePlayers() {
        MinecraftServer server = activeServer;
        if (server == null) {
            return;
        }
        server.execute(() -> {
            if (!server.isRunning()) {
                return;
            }
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (!player.hasDisconnected()) {
                    syncPlayerCommandsOnServerThread(player);
                }
            }
        });
    }

    private static void syncPlayerCommandsOnServerThread(ServerPlayer player) {
        MinecraftServer server = activeServer;
        EntitlementStore currentStore = store;
        if (server == null || player == null || player.hasDisconnected()) {
            return;
        }
        if (currentStore != null) {
            LAST_SYNCED_ROOTS.put(
                player.getUUID(),
                currentStore.getActiveRootsForPlayer(player.getUUID().toString(), System.currentTimeMillis())
            );
        }
        server.getCommands().sendCommands(player);
    }

    /**
     * Mixin hook for {@code Commands#sendCommands(ServerPlayer)}:
     * merges vanilla-accessible nodes first, then exposes every active entitled root node AND
     * all of its descendant sub-nodes regardless of {@code canUse} / runtime conditions / scripts.
     */
    public static void mergeEntitledRootNodes(
        CommandNode<CommandSourceStack> sourceNode,
        CommandNode<SharedSuggestionProvider> resultNode,
        Map<CommandNode<CommandSourceStack>, CommandNode<SharedSuggestionProvider>> map,
        CommandSourceStack source,
        Command<SharedSuggestionProvider> execute,
        Function<SuggestionProvider<CommandSourceStack>, SuggestionProvider<SharedSuggestionProvider>> makeAskServer
    ) {
        net.minecraftforge.server.command.CommandHelper.mergeCommandNode(
            sourceNode, resultNode, map, source, execute, makeAskServer
        );

        if (!RoadSyncConfig.entitlementsEnabled()) {
            return;
        }
        EntitlementStore currentStore = store;
        if (currentStore == null || !(source.getEntity() instanceof ServerPlayer player)) {
            return;
        }

        long nowMs = System.currentTimeMillis();
        Set<String> entitledRoots = currentStore.getActiveRootsForPlayer(player.getUUID().toString(), nowMs);
        LAST_SYNCED_ROOTS.put(player.getUUID(), entitledRoots);
        if (entitledRoots.isEmpty()) {
            return;
        }

        for (String rootName : entitledRoots) {
            CommandNode<CommandSourceStack> child = sourceNode instanceof RootCommandNode<CommandSourceStack> root
                ? findRootNode(root, rootName)
                : sourceNode.getChild(rootName);
            if (child == null) {
                continue;
            }
            CommandNode<SharedSuggestionProvider> existing = map.get(child);
            if (existing == null) {
                existing = convertNodeTreeUnrestricted(child, map, execute, makeAskServer);
                resultNode.addChild(existing);
            } else {
                mergeDescendantNodesUnrestricted(child, existing, map, execute, makeAskServer);
            }
        }
    }

    private static void mergeDescendantNodesUnrestricted(
        CommandNode<CommandSourceStack> sourceNode,
        CommandNode<SharedSuggestionProvider> targetNode,
        Map<CommandNode<CommandSourceStack>, CommandNode<SharedSuggestionProvider>> map,
        Command<SharedSuggestionProvider> execute,
        Function<SuggestionProvider<CommandSourceStack>, SuggestionProvider<SharedSuggestionProvider>> makeAskServer
    ) {
        for (CommandNode<CommandSourceStack> child : sourceNode.getChildren()) {
            CommandNode<SharedSuggestionProvider> existing = map.get(child);
            if (existing == null) {
                existing = convertNodeTreeUnrestricted(child, map, execute, makeAskServer);
                targetNode.addChild(existing);
            } else {
                mergeDescendantNodesUnrestricted(child, existing, map, execute, makeAskServer);
            }
        }
    }

    private static CommandNode<SharedSuggestionProvider> convertNodeTreeUnrestricted(
        CommandNode<CommandSourceStack> sourceNode,
        Map<CommandNode<CommandSourceStack>, CommandNode<SharedSuggestionProvider>> map,
        Command<SharedSuggestionProvider> execute,
        Function<SuggestionProvider<CommandSourceStack>, SuggestionProvider<SharedSuggestionProvider>> makeAskServer
    ) {
        ArgumentBuilder<SharedSuggestionProvider, ?> builder;
        if (sourceNode instanceof LiteralCommandNode<CommandSourceStack> lit) {
            builder = LiteralArgumentBuilder.literal(lit.getLiteral());
        } else if (sourceNode instanceof ArgumentCommandNode<CommandSourceStack, ?> arg) {
            RequiredArgumentBuilder<SharedSuggestionProvider, ?> req =
                RequiredArgumentBuilder.argument(arg.getName(), arg.getType());
            if (arg.getCustomSuggestions() != null) {
                req.suggests(makeAskServer.apply(arg.getCustomSuggestions()));
            }
            builder = req;
        } else {
            throw new IllegalStateException("Unsupported CommandNode type: " + sourceNode.getClass().getName());
        }

        if (sourceNode.getCommand() != null) {
            builder.executes(execute);
        }
        if (sourceNode.getRedirect() != null) {
            CommandNode<SharedSuggestionProvider> redirectTarget = map.get(sourceNode.getRedirect());
            if (redirectTarget == null) {
                redirectTarget = convertNodeTreeUnrestricted(sourceNode.getRedirect(), map, execute, makeAskServer);
            }
            builder.forward(redirectTarget, sourceNode.getRedirectModifier() != null ? ctx -> List.of() : null, sourceNode.isFork());
        }

        CommandNode<SharedSuggestionProvider> built = builder.build();
        map.put(sourceNode, built);

        for (CommandNode<CommandSourceStack> child : sourceNode.getChildren()) {
            CommandNode<SharedSuggestionProvider> convertedChild = map.get(child);
            if (convertedChild == null) {
                convertedChild = convertNodeTreeUnrestricted(child, map, execute, makeAskServer);
            }
            built.addChild(convertedChild);
        }
        return built;
    }

    /**
     * Mixin hook for {@code ServerGamePacketListenerImpl#handleCustomCommandSuggestions}:
     * parses suggestions with scoped requirement bypass + elevated permission when the player
     * holds an active entitlement for the command's root.
     */
    public static ParseResults<CommandSourceStack> parseSuggestionsWithEntitlementBypass(
        CommandDispatcher<CommandSourceStack> dispatcher,
        StringReader reader,
        CommandSourceStack source,
        String rawCommand
    ) {
        if (!RoadSyncConfig.entitlementsEnabled() || !(source.getEntity() instanceof ServerPlayer player)) {
            return dispatcher.parse(reader, source);
        }
        EntitlementStore currentStore = store;
        if (currentStore == null) {
            return dispatcher.parse(reader, source);
        }
        CommandNormalizer.NormalizedCommand norm = CommandNormalizer.normalize(rawCommand);
        if (norm.root().isEmpty()) {
            return dispatcher.parse(reader, source);
        }
        List<EntitlementModels.EntitlementRecord> active = currentStore.findActiveForPlayerAndRoot(
            player.getUUID().toString(),
            norm.root(),
            System.currentTimeMillis()
        );
        if (active.isEmpty()) {
            return dispatcher.parse(reader, source);
        }
        CommandNode<CommandSourceStack> rootNode = findRootNode(dispatcher.getRoot(), norm.root());
        if (rootNode == null) {
            return dispatcher.parse(reader, source.withPermission(Commands.LEVEL_OWNERS));
        }
        Set<CommandNode<?>> allowedNodes = BrigadierRequirementBypass.ensureSubtreeWrapped(
            rootNode,
            EntitlementManager::extractPlayerUuid
        );
        return BrigadierRequirementBypass.runWithBypass(
            player.getUUID(),
            Commands.LEVEL_OWNERS,
            allowedNodes,
            () -> dispatcher.parse(reader, source.withPermission(Commands.LEVEL_OWNERS))
        );
    }

    private static final class HttpHandlerImpl implements HelperHttpServer.EntitlementHandler {

        @Override
        public HelperHttpServer.EntitlementHttpResponse onUpsert(JsonObject payload) {
            EntitlementStore s = store;
            if (s == null) {
                return errorResponse(503, "ENTITLEMENTS_DISABLED", "Entitlement store is not active");
            }
            JsonElement entEl = payload.has("instance") ? payload.get("instance") : payload.get("entitlement");
            if (entEl == null || !entEl.isJsonObject()) {
                return errorResponse(400, "BAD_REQUEST", "Missing instance object");
            }
            try {
                EntitlementModels.EntitlementRecord rec =
                    EntitlementModels.EntitlementRecord.fromJson(entEl.getAsJsonObject());
                EntitlementModels.EntitlementRecord stored = s.upsert(rec);
                syncPlayerCommandsByUuid(stored.targetPlayerUuid());
                if (auditLogger != null) {
                    auditLogger.logSyncEvent("upsert", "id=" + stored.id() + " version=" + stored.version());
                }
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("id", stored.id());
                res.addProperty("version", stored.version());
                EntitlementScriptRuntime rt = scriptRuntime;
                if (rt != null) {
                    JsonArray displayArr = new JsonArray();
                    for (JsonObject el : rt.evaluateCombinedDisplay(stored, System.currentTimeMillis())) {
                        displayArr.add(el);
                    }
                    res.add("display_snapshot", displayArr);
                }
                return new HelperHttpServer.EntitlementHttpResponse(200, res);
            } catch (IllegalArgumentException err) {
                return errorResponse(400, "VALIDATION_ERROR", err.getMessage());
            }
        }

        @Override
        public HelperHttpServer.EntitlementHttpResponse onRevoke(JsonObject payload) {
            EntitlementStore s = store;
            if (s == null) {
                return errorResponse(503, "ENTITLEMENTS_DISABLED", "Entitlement store is not active");
            }
            String id = optString(payload, "id");
            if (id == null || id.isBlank()) {
                return errorResponse(400, "BAD_REQUEST", "Missing entitlement id");
            }
            EntitlementModels.EntitlementRecord existing = s.getById(id.trim());
            String revokedAt = optString(payload, "revoked_at");
            Integer version = payload.has("version") && payload.get("version").isJsonPrimitive()
                ? payload.get("version").getAsInt()
                : null;
            boolean revoked = s.revoke(id.trim(), revokedAt, version);
            if (!revoked) {
                return errorResponse(404, "NOT_FOUND", "Entitlement not found");
            }
            if (existing != null) {
                syncPlayerCommandsByUuid(existing.targetPlayerUuid());
            }
            if (auditLogger != null) {
                auditLogger.logSyncEvent("revoke", "id=" + id.trim());
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("id", id.trim());
            return new HelperHttpServer.EntitlementHttpResponse(200, res);
        }

        @Override
        public HelperHttpServer.EntitlementHttpResponse onGrant(JsonObject payload) {
            EntitlementStore s = store;
            if (s == null) {
                return errorResponse(503, "ENTITLEMENTS_DISABLED", "Entitlement store is not active");
            }
            String grantId = optString(payload, "grant_id");
            String instanceId = optString(payload, "instance_id");
            if (instanceId == null || instanceId.isBlank()) {
                instanceId = optString(payload, "entitlement_id");
            }
            if (grantId == null || grantId.isBlank() || instanceId == null || instanceId.isBlank()) {
                return errorResponse(400, "BAD_REQUEST", "Missing grant_id or instance_id");
            }
            if (!payload.has("delta") || !payload.get("delta").isJsonPrimitive()) {
                return errorResponse(400, "BAD_REQUEST", "Missing integer delta");
            }
            int delta = payload.get("delta").getAsInt();
            String ts = optString(payload, "timestamp_utc");

            EntitlementStore.GrantResult grantRes = s.applyGrant(grantId.trim(), instanceId.trim(), delta, ts);
            if (!grantRes.found()) {
                return errorResponse(404, "NOT_FOUND", "Entitlement instance not found");
            }
            EntitlementModels.EntitlementRecord rec = s.getById(instanceId.trim());
            if (rec != null) {
                syncPlayerCommandsByUuid(rec.targetPlayerUuid());
            }
            if (auditLogger != null) {
                auditLogger.logSyncEvent(
                    "grant",
                    "grant_id=" + grantId.trim() + " inst=" + instanceId.trim() + " dup=" + grantRes.duplicate()
                );
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("duplicate", grantRes.duplicate());
            if (grantRes.remainingUses() != null) {
                res.addProperty("remaining_uses", grantRes.remainingUses());
            }
            return new HelperHttpServer.EntitlementHttpResponse(200, res);
        }

        @Override
        public HelperHttpServer.EntitlementHttpResponse onPullDeltas() {
            EntitlementStore s = store;
            if (s == null) {
                return errorResponse(503, "ENTITLEMENTS_DISABLED", "Entitlement store is not active");
            }
            List<EntitlementModels.EntitlementDelta> deltas = s.peekOutbox(EntitlementDeltaPusher.MAX_BATCH_SIZE);
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            JsonArray arr = new JsonArray();
            for (EntitlementModels.EntitlementDelta d : deltas) {
                arr.add(d.toJson());
            }
            res.add("deltas", arr);
            return new HelperHttpServer.EntitlementHttpResponse(200, res);
        }

        @Override
        public HelperHttpServer.EntitlementHttpResponse onAckDeltas(JsonObject payload) {
            EntitlementStore s = store;
            if (s == null) {
                return errorResponse(503, "ENTITLEMENTS_DISABLED", "Entitlement store is not active");
            }
            JsonElement idsEl = payload.get("event_ids");
            if (idsEl == null || !idsEl.isJsonArray()) {
                return errorResponse(400, "BAD_REQUEST", "Missing event_ids array");
            }
            List<String> ids = new ArrayList<>();
            for (JsonElement el : idsEl.getAsJsonArray()) {
                if (el != null && el.isJsonPrimitive()) {
                    ids.add(el.getAsString());
                }
            }
            int ackedCount = s.ackOutbox(ids);
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("acked_count", ackedCount);
            return new HelperHttpServer.EntitlementHttpResponse(200, res);
        }

        @Override
        public HelperHttpServer.EntitlementHttpResponse onReconcile(JsonObject payload) {
            EntitlementStore s = store;
            if (s == null) {
                return errorResponse(503, "ENTITLEMENTS_DISABLED", "Entitlement store is not active");
            }
            JsonElement listEl = payload.has("instances") ? payload.get("instances") : payload.get("entitlements");
            if (listEl == null || !listEl.isJsonArray()) {
                return errorResponse(400, "BAD_REQUEST", "Missing instances array");
            }
            try {
                List<EntitlementModels.EntitlementRecord> incoming = new ArrayList<>();
                for (JsonElement el : listEl.getAsJsonArray()) {
                    if (el != null && el.isJsonObject()) {
                        incoming.add(EntitlementModels.EntitlementRecord.fromJson(el.getAsJsonObject()));
                    }
                }
                int count = s.reconcile(incoming);
                syncAllOnlinePlayers();
                if (auditLogger != null) {
                    auditLogger.logSyncEvent("reconcile", "count=" + count);
                }
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("reconciled_count", count);
                return new HelperHttpServer.EntitlementHttpResponse(200, res);
            } catch (IllegalArgumentException err) {
                return errorResponse(400, "VALIDATION_ERROR", err.getMessage());
            }
        }

        @Override
        public HelperHttpServer.EntitlementHttpResponse onEvaluateDisplay(JsonObject payload) {
            EntitlementStore s = store;
            EntitlementScriptRuntime rt = scriptRuntime;
            if (s == null || rt == null) {
                return errorResponse(503, "ENTITLEMENTS_DISABLED", "Entitlement runtime is not active");
            }
            String rawUuid = optString(payload, "player_uuid");
            if (rawUuid == null || rawUuid.isBlank()) {
                return errorResponse(400, "BAD_REQUEST", "Missing player_uuid");
            }
            long nowMs = payload.has("now_utc_ms") && payload.get("now_utc_ms").isJsonPrimitive()
                ? payload.get("now_utc_ms").getAsLong()
                : System.currentTimeMillis();

            java.util.Set<String> filterIds = null;
            if (payload.has("instance_ids") && payload.get("instance_ids").isJsonArray()) {
                filterIds = new java.util.HashSet<>();
                for (JsonElement el : payload.getAsJsonArray("instance_ids")) {
                    if (el != null && el.isJsonPrimitive()) {
                        filterIds.add(el.getAsString());
                    }
                }
            }

            List<EntitlementModels.EntitlementRecord> active = s.getActiveInstancesForPlayer(rawUuid, nowMs);
            JsonObject displays = new JsonObject();
            for (EntitlementModels.EntitlementRecord inst : active) {
                if (filterIds != null && !filterIds.contains(inst.id())) {
                    continue;
                }
                JsonArray arr = new JsonArray();
                for (JsonObject el : rt.evaluateCombinedDisplay(inst, nowMs)) {
                    arr.add(el);
                }
                displays.add(inst.id(), arr);
            }

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("evaluated_at_ms", nowMs);
            res.add("displays", displays);
            return new HelperHttpServer.EntitlementHttpResponse(200, res);
        }

        private static HelperHttpServer.EntitlementHttpResponse errorResponse(int status, String code, String msg) {
            JsonObject root = new JsonObject();
            root.addProperty("ok", false);
            JsonObject err = new JsonObject();
            err.addProperty("code", code);
            err.addProperty("message", msg);
            root.add("error", err);
            return new HelperHttpServer.EntitlementHttpResponse(status, root);
        }

        private static String optString(JsonObject obj, String key) {
            if (obj == null || !obj.has(key)) return null;
            JsonElement el = obj.get(key);
            if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
            return el.getAsString();
        }
    }
}
