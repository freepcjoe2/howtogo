package bili.dongsz.howtogo.export.tfg.entitlement;

import com.google.gson.JsonObject;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Pure-Java implementation of bundle-based entitlement evaluation (Protocol v4),
 * priority fallthrough, scoped elevation, structured denial feedback, and transactional commit/rollback.
 */
public final class EntitlementEvaluator {

    public enum Status {
        NO_CANDIDATES,
        EXECUTED,
        DENIED
    }

    public record DispatchOutcome(int commandResult, Exception thrownException, String parseDiagnostics) {
        public DispatchOutcome(int commandResult, Exception thrownException) {
            this(commandResult, thrownException, null);
        }
    }

    @FunctionalInterface
    public interface CommandExecutor {
        DispatchOutcome execute(Integer effectivePermissionLevel);
    }

    public record EvaluationResult(
        Status status,
        String matchedInstanceId,
        boolean depleted,
        int commandResult,
        Exception thrownException,
        EntitlementModels.DenialFeedback denial
    ) {
        public static EvaluationResult noCandidates() {
            return new EvaluationResult(Status.NO_CANDIDATES, null, false, 0, null, null);
        }

        public static EvaluationResult denied(EntitlementModels.DenialFeedback denial) {
            return new EvaluationResult(Status.DENIED, null, false, 0, null, denial);
        }

        public static EvaluationResult executed(
            String instanceId,
            boolean depleted,
            int commandResult,
            Exception thrownException
        ) {
            return new EvaluationResult(Status.EXECUTED, instanceId, depleted, commandResult, thrownException, null);
        }
    }

    private final EntitlementStore store;
    private final EntitlementScriptRuntime scriptRuntime;
    private final EntitlementDeltaPusher deltaPusher;
    private final EntitlementAuditLogger auditLogger;

    public EntitlementEvaluator(
        EntitlementStore store,
        EntitlementScriptRuntime scriptRuntime,
        EntitlementDeltaPusher deltaPusher,
        EntitlementAuditLogger auditLogger
    ) {
        this.store = store;
        this.scriptRuntime = scriptRuntime;
        this.deltaPusher = deltaPusher;
        this.auditLogger = auditLogger;
    }

    public EvaluationResult evaluateAndExecute(
        EntitlementModels.ExecutionContext context,
        CommandExecutor executor
    ) {
        List<EntitlementModels.EntitlementRecord> candidates = store.findActiveForPlayerAndRoot(
            context.player().uuid(),
            context.root(),
            context.nowUtcMs()
        );
        if (candidates.isEmpty()) {
            return EvaluationResult.noCandidates();
        }

        String candidateSummary = candidates.stream()
            .map(c -> c.id() + "(bundle=" + c.bundleName() + ",p=" + c.priority() + ")")
            .collect(Collectors.joining(","));
        audit(context, null, "candidates_matched", "candidates=[" + candidateSummary + "]");

        EntitlementModels.DenialFeedback primaryDenial = null;

        for (EntitlementModels.EntitlementRecord inst : candidates) {
            List<EntitlementModels.BundleEntrySlot> matchedSlots = inst.matchingCommandSlots(context.root());
            if (matchedSlots.isEmpty()) {
                continue;
            }

            EntitlementModels.TransactionalDiffBuffer diffBuffer =
                new EntitlementModels.TransactionalDiffBuffer(inst);

            EntitlementModels.ScriptEvaluationResult scriptRes = EntitlementModels.ScriptEvaluationResult.allowed();
            boolean hasScript = inst.scriptJs() != null && !inst.scriptJs().isBlank();
            if (hasScript) {
                scriptRes = scriptRuntime.evaluate(inst, matchedSlots, context, diffBuffer);
                if (!scriptRes.ok()) {
                    if (primaryDenial == null && scriptRes.denial() != null) {
                        primaryDenial = scriptRes.denial();
                    }
                    String denialDesc = scriptRes.denial() != null ? scriptRes.denial().message() : "rejected";
                    audit(
                        context,
                        inst.id(),
                        "candidate_rejected",
                        "scriptHash=" + inst.scriptHash() + " reason=" + denialDesc
                    );
                    continue;
                }
            }

            // Default 1-use consumption for finite instances if script did not explicitly modify uses.
            if (inst.remainingUses() != null && !diffBuffer.isUsesModified()) {
                if (!diffBuffer.consumeUse(1)) {
                    if (primaryDenial == null) {
                        primaryDenial = EntitlementModels.DenialFeedback.of(
                            "Insufficient remaining uses.", "INSUFFICIENT_USES", "error"
                        );
                    }
                    audit(context, inst.id(), "candidate_rejected", "Insufficient remaining uses");
                    continue;
                }
            }

            Integer effectivePerm = scriptRes.hasGrantPermissionLevelOverride()
                ? scriptRes.grantPermissionLevel()
                : matchedSlots.get(0).grantPermissionLevelOrDefault(2);
            if (effectivePerm != null) {
                effectivePerm = Math.max(0, Math.min(4, effectivePerm));
            }

            String effectiveDeductOn = scriptRes.deductOnOverride() != null
                ? scriptRes.deductOnOverride()
                : inst.deductOn();
            boolean attemptMode = "attempt".equalsIgnoreCase(effectiveDeductOn);
            boolean depleted = false;

            if (attemptMode) {
                depleted = commitAndPush(inst, diffBuffer, context.nowUtcMs());
            }

            DispatchOutcome dispatch = executor.execute(effectivePerm);
            String dispatchDiag = "scriptRan=" + hasScript
                + " effectivePerm=" + effectivePerm
                + " deductOn=" + effectiveDeductOn
                + " result=" + dispatch.commandResult()
                + (dispatch.parseDiagnostics() != null ? " parse=[" + dispatch.parseDiagnostics() + "]" : "")
                + (dispatch.thrownException() != null
                    ? " ex=" + dispatch.thrownException().getClass().getSimpleName() + ":" + dispatch.thrownException().getMessage()
                    : "");

            if (!attemptMode) {
                if (dispatch.thrownException() == null && dispatch.commandResult() > 0) {
                    depleted = commitAndPush(inst, diffBuffer, context.nowUtcMs());
                } else {
                    audit(context, inst.id(), "rolled_back", dispatchDiag);
                    return EvaluationResult.executed(
                        inst.id(),
                        false,
                        dispatch.commandResult(),
                        dispatch.thrownException()
                    );
                }
            }

            audit(context, inst.id(), "authorized", dispatchDiag);
            return EvaluationResult.executed(
                inst.id(),
                depleted,
                dispatch.commandResult(),
                dispatch.thrownException()
            );
        }

        String deniedReason = primaryDenial != null ? primaryDenial.message() : "all candidates rejected";
        audit(context, null, "denied", deniedReason + " for /" + context.command());
        return EvaluationResult.denied(primaryDenial);
    }

    private boolean commitAndPush(
        EntitlementModels.EntitlementRecord inst,
        EntitlementModels.TransactionalDiffBuffer diffBuffer,
        long nowUtcMs
    ) {
        if (!diffBuffer.hasMutations()) {
            return false;
        }
        if (inst.scriptJs() != null && !inst.scriptJs().isBlank()) {
            EntitlementModels.EntitlementRecord preview = diffBuffer.previewRecord(inst, nowUtcMs);
            List<JsonObject> displaySnap = scriptRuntime.evaluateDisplay(preview, nowUtcMs);
            diffBuffer.setDisplaySnapshot(displaySnap);
        }
        boolean depleted = store.commitExecutionDelta(inst.id(), diffBuffer, nowUtcMs);
        if (deltaPusher != null) {
            deltaPusher.triggerAsyncFlush();
        }
        return depleted;
    }

    private void audit(
        EntitlementModels.ExecutionContext ctx,
        String instanceId,
        String outcome,
        String reason
    ) {
        if (auditLogger != null) {
            auditLogger.logCommandDecision(
                ctx.player().name(),
                ctx.player().uuid(),
                ctx.command(),
                instanceId,
                outcome,
                reason
            );
        }
    }
}
