package bili.dongsz.howtogo.export.tfg.entitlement;

/**
 * Abstraction over the JavaScript entitlement script evaluator so the core mod
 * degrades gracefully if KubeJS/Rhino is not installed at runtime.
 */
public interface EntitlementScriptRuntime {

    boolean isAvailable();

    EntitlementModels.ScriptEvaluationResult evaluate(
        EntitlementModels.EntitlementRecord entitlement,
        EntitlementModels.ExecutionContext context,
        EntitlementModels.TransactionalDiffBuffer diffBuffer
    );

    static EntitlementScriptRuntime createDefault(int maxInstructions, long maxWallMs) {
        try {
            Class.forName("dev.latvian.mods.rhino.Context", false, EntitlementScriptRuntime.class.getClassLoader());
            return new RhinoEntitlementEngine(maxInstructions, maxWallMs);
        } catch (Throwable err) {
            return new UnavailableRuntime();
        }
    }

    final class UnavailableRuntime implements EntitlementScriptRuntime {
        @Override
        public boolean isAvailable() {
            return false;
        }

        @Override
        public EntitlementModels.ScriptEvaluationResult evaluate(
            EntitlementModels.EntitlementRecord entitlement,
            EntitlementModels.ExecutionContext context,
            EntitlementModels.TransactionalDiffBuffer diffBuffer
        ) {
            return EntitlementModels.ScriptEvaluationResult.denied(
                "Rhino runtime (KubeJS) is not installed on this server"
            );
        }
    }
}
