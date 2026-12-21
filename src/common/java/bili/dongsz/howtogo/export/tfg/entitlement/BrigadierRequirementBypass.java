package bili.dongsz.howtogo.export.tfg.entitlement;

import com.mojang.brigadier.tree.CommandNode;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Thread-scoped Brigadier {@link CommandNode} requirement bypass.
 * <p>
 * Modded commands (e.g. FTB Essentials {@code /home}, FTB Ranks, Forge {@code PermissionAPI})
 * attach custom {@code Predicate<CommandSourceStack>} requirements to Brigadier nodes that ignore
 * {@code source.withPermission(level)}. Wrapping those node predicates lazily and idempotently
 * allows an authorized entitlement execution (or {@code /sudo}) to bypass {@code canUse(source)}
 * strictly for the executing player, thread, and entitled subtree without mutating persistent
 * player permissions or leaking to unrelated commands.
 */
public final class BrigadierRequirementBypass {

    private static final Field REQUIREMENT_FIELD = resolveRequirementField();
    private static final ThreadLocal<BypassScope> ACTIVE_BYPASS = new ThreadLocal<>();

    public record BypassScope(
        UUID playerUuid,
        Integer scopedPermissionLevel,
        Set<CommandNode<?>> allowedNodes
    ) {
        boolean matches(UUID candidateUuid, CommandNode<?> node) {
            if (candidateUuid == null || !candidateUuid.equals(playerUuid)) {
                return false;
            }
            return allowedNodes == null || allowedNodes.contains(node);
        }
    }

    private static final class BypassAwarePredicate<S> implements Predicate<S> {
        private final Predicate<S> delegate;
        private final CommandNode<S> ownerNode;
        private final Function<S, UUID> uuidExtractor;

        BypassAwarePredicate(
            Predicate<S> delegate,
            CommandNode<S> ownerNode,
            Function<S, UUID> uuidExtractor
        ) {
            this.delegate = delegate;
            this.ownerNode = ownerNode;
            this.uuidExtractor = uuidExtractor;
        }

        @Override
        public boolean test(S source) {
            BypassScope scope = ACTIVE_BYPASS.get();
            if (scope != null && source != null) {
                UUID uuid = uuidExtractor.apply(source);
                if (scope.matches(uuid, ownerNode)) {
                    return true;
                }
            }
            return delegate == null || delegate.test(source);
        }
    }

    private BrigadierRequirementBypass() {
    }

    private static Field resolveRequirementField() {
        try {
            Field f = CommandNode.class.getDeclaredField("requirement");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException err) {
            throw new IllegalStateException("Unable to access CommandNode.requirement field", err);
        }
    }

    /**
     * Lazily and idempotently wraps {@code rootNode}, all descendant children, and any redirect
     * targets, returning the exact {@link CommandNode} set covered by this subtree.
     */
    public static <S> Set<CommandNode<?>> ensureSubtreeWrapped(
        CommandNode<S> rootNode,
        Function<S, UUID> uuidExtractor
    ) {
        Set<CommandNode<?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        if (rootNode != null) {
            visitAndWrap(rootNode, uuidExtractor, visited);
        }
        return visited;
    }

    /**
     * Lazily and idempotently wraps the entire command tree rooted at {@code root} (for {@code /sudo}).
     */
    public static <S> Set<CommandNode<?>> ensureTreeWrapped(
        CommandNode<S> root,
        Function<S, UUID> uuidExtractor
    ) {
        return ensureSubtreeWrapped(root, uuidExtractor);
    }

    @SuppressWarnings("unchecked")
    private static <S> void visitAndWrap(
        CommandNode<S> node,
        Function<S, UUID> uuidExtractor,
        Set<CommandNode<?>> visited
    ) {
        if (node == null || !visited.add(node)) {
            return;
        }
        try {
            Object rawReq = REQUIREMENT_FIELD.get(node);
            if (!(rawReq instanceof BypassAwarePredicate<?>)) {
                Predicate<S> existing = (Predicate<S>) rawReq;
                REQUIREMENT_FIELD.set(node, new BypassAwarePredicate<>(existing, node, uuidExtractor));
            }
        } catch (IllegalAccessException err) {
            throw new IllegalStateException("Failed wrapping CommandNode.requirement", err);
        }
        for (CommandNode<S> child : node.getChildren()) {
            visitAndWrap(child, uuidExtractor, visited);
        }
        if (node.getRedirect() != null) {
            visitAndWrap(node.getRedirect(), uuidExtractor, visited);
        }
    }

    public static <T> T runWithBypass(
        UUID playerUuid,
        Integer scopedPermissionLevel,
        Set<CommandNode<?>> allowedNodes,
        Supplier<T> action
    ) {
        BypassScope previous = ACTIVE_BYPASS.get();
        ACTIVE_BYPASS.set(new BypassScope(playerUuid, scopedPermissionLevel, allowedNodes));
        try {
            return action.get();
        } finally {
            if (previous == null) {
                ACTIVE_BYPASS.remove();
            } else {
                ACTIVE_BYPASS.set(previous);
            }
        }
    }

    public static Integer getScopedPermissionLevel(UUID playerUuid) {
        if (playerUuid == null) {
            return null;
        }
        BypassScope scope = ACTIVE_BYPASS.get();
        if (scope == null || !playerUuid.equals(scope.playerUuid())) {
            return null;
        }
        return scope.scopedPermissionLevel();
    }
}
