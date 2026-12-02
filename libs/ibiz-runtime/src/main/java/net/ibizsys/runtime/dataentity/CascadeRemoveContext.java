package net.ibizsys.runtime.dataentity;

import java.util.Objects;

import net.ibizsys.model.dataentity.der.IPSDER1NBase;
import net.ibizsys.model.dataentity.der.IPSDERBase;
import net.ibizsys.runtime.dataentity.der.DERRemoveActionTypes;
import net.ibizsys.runtime.util.ActionSession;
import net.ibizsys.runtime.util.ActionSessionManager;

/**
 * Read-only evidence that a child remove belongs to the current parent cascade.
 */
public final class CascadeRemoveContext {
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    private CascadeRemoveContext() {
    }

    static Scope open(IDataEntityRuntime parent, Object parentKey,
            IPSDER1NBase relation, IDataEntityRuntime child) {
        ActionSession session = ActionSessionManager.getCurrentSession();
        boolean active = matches(session, parent, parentKey, relation, child);
        Scope previous = CURRENT.get();
        Scope scope = new Scope(previous, session, parent, parentKey,
                active ? relation : null, child, active);
        // An invalid nested cascade masks an outer grant until it leaves.
        if (active || previous != null) {
            CURRENT.set(scope);
            scope.installed = true;
        }
        return scope;
    }

    private static boolean matches(ActionSession session, IDataEntityRuntime parent,
            Object parentKey, IPSDER1NBase relation, IDataEntityRuntime child) {
        if (session == null || parent == null || parentKey == null || relation == null || child == null) {
            return false;
        }
        try {
            return parent.getSystemRuntime() != null
                    && parent.getSystemRuntime() == child.getSystemRuntime()
                    && relation.getId() != null && !relation.getId().isEmpty()
                    && parent.getId() != null && !parent.getId().isEmpty()
                    && child.getId() != null && !child.getId().isEmpty()
                    && relation.getRemoveActionType() == DERRemoveActionTypes.DELETE
                    && Objects.equals(parent.getId(), relation.getMajorPSDataEntityMust().getId())
                    && Objects.equals(child.getId(), relation.getMinorPSDataEntityMust().getId());
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public static boolean isActive(IDataEntityRuntime parent, Object parentKey,
            IPSDERBase relation, IDataEntityRuntime child) {
        Scope scope = CURRENT.get();
        return scope != null && scope.active && !scope.closed
                && scope.session == ActionSessionManager.getCurrentSession()
                && scope.parent == parent && scope.child == child
                && Objects.equals(scope.parentKey, parentKey)
                && relationMatches(scope.parent, scope.child, scope.relationId, relation);
    }

    private static boolean relationMatches(IDataEntityRuntime parent,
            IDataEntityRuntime child, String relationId, IPSDERBase relation) {
        if (!(relation instanceof IPSDER1NBase)
                || !Objects.equals(relationId, relation.getId())
                || ((IPSDER1NBase) relation).getRemoveActionType() != DERRemoveActionTypes.DELETE) {
            return false;
        }
        try {
            return Objects.equals(parent.getId(), relation.getMajorPSDataEntityMust().getId())
                    && Objects.equals(child.getId(), relation.getMinorPSDataEntityMust().getId());
        } catch (RuntimeException ex) {
            return false;
        }
    }

    static final class Scope implements AutoCloseable {
        private final Scope previous;
        private final Thread owner = Thread.currentThread();
        private final ActionSession session;
        private final IDataEntityRuntime parent;
        private final Object parentKey;
        private final String relationId;
        private final IDataEntityRuntime child;
        private final boolean active;
        private boolean installed;
        private boolean closed;

        private Scope(Scope previous, ActionSession session, IDataEntityRuntime parent,
                Object parentKey, IPSDERBase relation, IDataEntityRuntime child, boolean active) {
            this.previous = previous;
            this.session = session;
            this.parent = parent;
            this.parentKey = parentKey;
            this.relationId = relation == null ? null : relation.getId();
            this.child = child;
            this.active = active;
        }

        @Override
        public void close() {
            if (owner != Thread.currentThread()) {
                throw new IllegalStateException("Cascade scope belongs to another thread");
            }
            if (closed) {
                return;
            }
            if (!installed) {
                closed = true;
                return;
            }
            if (CURRENT.get() != this) {
                CURRENT.remove();
                closed = true;
                throw new IllegalStateException("Cascade scopes must close in order");
            }
            closed = true;
            if (previous == null || previous.closed) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
