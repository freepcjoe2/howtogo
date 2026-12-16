package bili.dongsz.howtogo.export.tfg.entitlement;

import java.util.List;

/**
 * Pure-Java implementation of Section 5.3 deterministic entitlement evaluation,
 * fallthrough, scoped elevation, and transactional commit/rollback.
 */
public final class EntitlementEvaluator {

    public enum Status {
        NO_CANDIDATES,
        EXECUTED,
        DENIED
    }

    public record DispatchOutcome(int commandResult, Exception thrownException) {
    }

    @FunctionalInterface
    public interface CommandExecutor {
        DispatchOutcome execute(Integer effectivePermissionLevel);
    }

    public record EvaluationResult(
        Status status,
        String matchedEntitlementId,
        boolean depleted,
        int commandResult,
        Exception thrownException
    ) {
        public static EvaluationResult noCandidates() {
            return new EvaluationResult(Status.NO_CANDIDATES, null, false, 0, null);
        }

        public static EvaluationResult denied() {
            return new EvaluationResult(Status.DENIED, null, false, 0, null);
        }

        public static EvaluationResult executed(
            String entitlementId,
            boolean depleted,
            int commandResult,
            Exception thrownException
        ) {
            return new EvaluationResult(Status.EXECUTED, entitlementId, depleted, commandResult, thrownException);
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

        for (EntitlementModels.EntitlementRecord ent : candidates) {
            EntitlementModels.TransactionalDiffBuffer diffBuffer = new EntitlementModels.TransactionalDiffBuffer(ent);

            EntitlementConditionEvaluator.ConditionOutcome condOutcome =
                EntitlementConditionEvaluator.evaluateAll(ent.conditions(), context, diffBuffer);
            if (!condOutcome.ok()) {
                audit(context, ent.id(), "candidate_rejected", condOutcome.failureReason());
                continue;
            }

            EntitlementModels.ScriptEvaluationResult scriptRes = EntitlementModels.ScriptEvaluationResult.allowed();
            if (ent.scriptJs() != null && !ent.scriptJs().isBlank()) {
                scriptRes = scriptRuntime.evaluate(ent, context, diffBuffer);
                if (!scriptRes.ok()) {
                    audit(context, ent.id(), "candidate_rejected", scriptRes.reason());
                    continue;
                }
            }

            // Default 1-use consumption for finite entitlements if script did not explicitly modify uses.
            if (ent.remainingUses() != null && !diffBuffer.isUsesModified()) {
                if (!diffBuffer.consumeUse(1)) {
                    audit(context, ent.id(), "candidate_rejected", "Insufficient remaining uses");
                    continue;
                }
            }

            Integer effectivePerm = scriptRes.hasGrantPermissionLevelOverride()
                ? scriptRes.grantPermissionLevel()
                : ent.grantPermissionLevel();
            if (effectivePerm != null) {
                effectivePerm = Math.max(0, Math.min(4, effectivePerm));
            }

            boolean attemptMode = "attempt".equalsIgnoreCase(ent.deductOn());
            boolean depleted = false;

            if (attemptMode) {
                depleted = commitAndPush(ent.id(), diffBuffer, context.nowUtcMs());
            }

            DispatchOutcome dispatch = executor.execute(effectivePerm);

            if (!attemptMode) {
                if (dispatch.thrownException() == null && dispatch.commandResult() > 0) {
                    depleted = commitAndPush(ent.id(), diffBuffer, context.nowUtcMs());
                } else {
                    audit(
                        context,
                        ent.id(),
                        "rolled_back",
                        dispatch.thrownException() != null
                            ? dispatch.thrownException().getMessage()
                            : "command returned " + dispatch.commandResult()
                    );
                    return EvaluationResult.executed(
                        ent.id(),
                        false,
                        dispatch.commandResult(),
                        dispatch.thrownException()
                    );
                }
            }

            audit(context, ent.id(), "authorized", scriptRes.reason());
            return EvaluationResult.executed(
                ent.id(),
                depleted,
                dispatch.commandResult(),
                dispatch.thrownException()
            );
        }

        return EvaluationResult.denied();
    }

    private boolean commitAndPush(
        String entitlementId,
        EntitlementModels.TransactionalDiffBuffer diffBuffer,
        long nowUtcMs
    ) {
        boolean depleted = store.commitExecutionDelta(entitlementId, diffBuffer, nowUtcMs);
        if (deltaPusher != null && diffBuffer.hasMutations()) {
            deltaPusher.triggerAsyncFlush();
        }
        return depleted;
    }

    private void audit(
        EntitlementModels.ExecutionContext ctx,
        String entitlementId,
        String outcome,
        String reason
    ) {
        if (auditLogger != null) {
            auditLogger.logCommandDecision(
                ctx.player().name(),
                ctx.player().uuid(),
                ctx.command(),
                entitlementId,
                outcome,
                reason
            );
        }
    }
}
