package net.ibizsys.runtime.backend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import net.ibizsys.central.cloud.core.spring.rt.util.TransactionalUtil;
import net.ibizsys.runtime.util.ASFutureActionBase;
import net.ibizsys.runtime.util.ActionSessionManager;
import net.ibizsys.runtime.util.ITransactionalUtil;

/** Exercises Spring propagation and synchronization without opening a database. */
public final class SysBackendTaskTransactionFixture implements AutoCloseable {
    public final List<String> events = new ArrayList<>();
    private final ITransactionalUtil previous = ActionSessionManager.getTransactionalUtil();
    private final Manager manager = new Manager();

    public SysBackendTaskTransactionFixture() {
        ActionSessionManager.setTransactionalUtil(new TransactionalUtil() {
            @Override
            protected org.springframework.transaction.PlatformTransactionManager getRealPlatformTransactionManager() {
                return manager;
            }
        });
    }

    public ASFutureActionBase future(String name) {
        return new ASFutureActionBase() {
            @Override
            public void commit() {
                events.add(name + "-commit");
            }

            @Override
            public void rollback() {
                events.add(name + "-rollback");
            }
        };
    }

    public Object currentTransaction() {
        return manager.current.get();
    }

    public void assertClean() {
        assertNull(currentTransaction());
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertTrue(TransactionSynchronizationManager.getResourceMap().isEmpty());
    }

    @Override
    public void close() {
        ActionSessionManager.setTransactionalUtil(previous);
        assertClean();
    }

    private static final class State {
        final int id;
        boolean rollbackOnly;

        State(int id) {
            this.id = id;
        }
    }

    private static final class Transaction implements SmartTransactionObject {
        State state;

        Transaction(State state) {
            this.state = state;
        }

        @Override
        public boolean isRollbackOnly() {
            return state != null && state.rollbackOnly;
        }

        @Override
        public void flush() {
        }
    }

    private final class Manager extends AbstractPlatformTransactionManager {
        final ThreadLocal<State> current = new ThreadLocal<>();
        int sequence;

        @Override
        protected Object doGetTransaction() {
            return new Transaction(current.get());
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return ((Transaction)transaction).state != null;
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            State state = new State(++sequence);
            ((Transaction)transaction).state = state;
            current.set(state);
            events.add("begin-" + state.id);
        }

        @Override
        protected Object doSuspend(Object transaction) {
            Transaction holder = (Transaction)transaction;
            State state = holder.state;
            holder.state = null;
            current.remove();
            events.add("suspend-" + state.id);
            return state;
        }

        @Override
        protected void doResume(Object transaction, Object suspendedResources) {
            State state = (State)suspendedResources;
            ((Transaction)transaction).state = state;
            current.set(state);
            events.add("resume-" + state.id);
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            events.add("transaction-commit-" + ((Transaction)status.getTransaction()).state.id);
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            events.add("transaction-rollback-" + ((Transaction)status.getTransaction()).state.id);
        }

        @Override
        protected void doSetRollbackOnly(DefaultTransactionStatus status) {
            ((Transaction)status.getTransaction()).state.rollbackOnly = true;
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            current.remove();
        }
    }
}
