package bili.dongsz.howtogo.export.tfg.entitlement;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Asynchronous unified JSONL audit logger for `/sudo`, entitlement command decisions, and HTTP sync events.
 * Performs zero blocking I/O on the Minecraft server tick thread.
 */
public final class EntitlementAuditLogger {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final Path logFile;
    private final Consumer<String> infoLogger;
    private final ExecutorService writerExecutor;

    public EntitlementAuditLogger(Path logFile, Consumer<String> infoLogger) {
        this.logFile = logFile;
        this.infoLogger = infoLogger;
        this.writerExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "howtogo-entitlement-audit");
            t.setDaemon(true);
            return t;
        });
    }

    public void logSudo(String actorName, String actorUuid, String rawCommand, boolean succeeded, String detail) {
        JsonObject entry = baseEntry("sudo");
        entry.addProperty("actor", actorName);
        if (actorUuid != null) entry.addProperty("actor_uuid", actorUuid);
        entry.addProperty("command", rawCommand);
        entry.addProperty("ok", succeeded);
        if (detail != null) entry.addProperty("detail", detail);
        enqueue(entry);
        if (infoLogger != null) {
            infoLogger.accept("[HowToGo] [audit:sudo] actor=" + actorName + " ok=" + succeeded + " cmd=/" + rawCommand);
        }
    }

    public void logCommandDecision(
        String playerName,
        String playerUuid,
        String normalizedCommand,
        String entitlementId,
        String outcome,
        String reason
    ) {
        JsonObject entry = baseEntry("entitlement_eval");
        entry.addProperty("player", playerName);
        entry.addProperty("player_uuid", playerUuid);
        entry.addProperty("command", normalizedCommand);
        if (entitlementId != null) entry.addProperty("entitlement_id", entitlementId);
        entry.addProperty("outcome", outcome);
        if (reason != null && !reason.isBlank()) entry.addProperty("reason", reason);
        enqueue(entry);
        if (infoLogger != null) {
            infoLogger.accept(
                "[HowToGo] [audit:entitlement] player=" + playerName
                    + " outcome=" + outcome
                    + (entitlementId != null ? " ent=" + entitlementId : "")
                    + " cmd=/" + normalizedCommand
                    + (reason != null && !reason.isBlank() ? " reason=" + reason : "")
            );
        }
    }

    public void logSyncEvent(String action, String detail) {
        JsonObject entry = baseEntry("sync");
        entry.addProperty("action", action);
        if (detail != null) entry.addProperty("detail", detail);
        enqueue(entry);
    }

    public void stop() {
        writerExecutor.shutdown();
        try {
            writerExecutor.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static JsonObject baseEntry(String kind) {
        JsonObject entry = new JsonObject();
        entry.addProperty("ts", Instant.now().toString());
        entry.addProperty("kind", kind);
        return entry;
    }

    private void enqueue(JsonObject entry) {
        if (logFile == null || writerExecutor.isShutdown()) {
            return;
        }
        String line = GSON.toJson(entry) + "\n";
        writerExecutor.execute(() -> {
            try {
                Path parent = logFile.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(
                    logFile,
                    line,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
                );
            } catch (IOException ignored) {
            }
        });
    }
}
