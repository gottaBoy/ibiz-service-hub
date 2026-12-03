package net.ibizsys.runtime.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ActionSessionRequiresNewTest {
    private final ITransactionalUtil previous = ActionSessionManager.getTransactionalUtil();

    @AfterEach
    void restoreTransactions() {
        ActionSessionManager.setTransactionalUtil(previous);
    }

    @Test
    void successfulRequiresNewCommitsItsCallbacksAndRetainsTheParentsList() throws Throwable {
        installTransactions();
        ActionSession session = new ActionSession();
        List<String> events = new ArrayList<>();
        session.registerFutureAction(callbacks("parent", events, null, null));
        assertEquals("child result", session.execute(args -> {
            session.registerFutureAction(callbacks("child", events, null, null));
            return "child result";
        }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW));
        assertEquals(Arrays.asList("transaction-commit", "child-commit"), events);
        session.close(true);
        assertEquals(Arrays.asList("transaction-commit", "child-commit", "parent-commit"), events);
    }

    @Test
    void callbackFailureAfterTransactionCommitDoesNotRunRollbackAndRestoresParentsList() {
        installTransactions();
        ActionSession session = new ActionSession();
        session.setInTransaction(true);
        List<String> events = new ArrayList<>();
        RuntimeException expected = new IllegalStateException("committed callback failed");
        session.registerFutureAction(callbacks("parent", events, null, null));
        assertSame(expected, assertThrows(RuntimeException.class,
                () -> session.execute(args -> {
                    session.registerFutureAction(callbacks("child", events, expected, null));
                    return "committed";
                }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW)));
        assertEquals(Arrays.asList("transaction-commit", "child-commit"), events);
        assertTrue(session.isInTransaction());
        session.close(true);
        assertEquals(Arrays.asList("transaction-commit", "child-commit", "parent-commit"), events);
    }

    @Test
    void actionFailurePreservesOriginalAndSuppressesRollbackCallbackFailure() {
        installTransactions();
        ActionSession session = new ActionSession();
        List<String> events = new ArrayList<>();
        Throwable original = new Exception("transaction action failed");
        RuntimeException secondary = new IllegalStateException("rollback callback failed");
        session.registerFutureAction(callbacks("parent", events, null, null));
        Throwable actual = assertThrows(Throwable.class,
                () -> session.execute(args -> {
                    session.registerFutureAction(callbacks("child", events, null, secondary));
                    throw original;
                }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW));
        assertSame(original, actual);
        assertEquals(1, actual.getSuppressed().length);
        assertSame(secondary, actual.getSuppressed()[0]);
        assertEquals(Arrays.asList("transaction-rollback", "child-rollback"), events);
        session.close(false);
        assertEquals(Arrays.asList("transaction-rollback", "child-rollback", "parent-rollback"), events);
    }

    @Test
    void rollbackErrorStillRestoresParentsListWithoutSelfSuppression() {
        installTransactions();
        ActionSession session = new ActionSession();
        List<String> events = new ArrayList<>();
        AssertionError shared = new AssertionError("same failure");
        session.registerFutureAction(callbacks("parent", events, null, null));
        assertSame(shared, assertThrows(AssertionError.class,
                () -> session.execute(args -> {
                    session.registerFutureAction(callbacks("child", events, null, shared));
                    throw shared;
                }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW)));
        assertEquals(0, shared.getSuppressed().length);
        session.close(true);
        assertEquals(Arrays.asList("transaction-rollback", "child-rollback", "parent-commit"), events);
    }

    private void installTransactions() {
        ActionSessionManager.setTransactionalUtil((ITransactionalUtil) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ITransactionalUtil.class},
                (proxy, method, args) -> {
                    assertEquals("required_new", method.getName());
                    IAction action = (IAction) args[0];
                    try {
                        Object value = action.execute((Object[]) args[1]);
                        transactionEvents.add("transaction-commit");
                        return value;
                    } catch (Throwable failure) {
                        transactionEvents.add("transaction-rollback");
                        throw failure;
                    }
                }));
    }

    private List<String> transactionEvents;

    private ASFutureActionBase callbacks(
            String name, List<String> events, RuntimeException commitFailure, Throwable rollbackFailure) {
        transactionEvents = events;
        return new ASFutureActionBase() {
            @Override
            public void commit() {
                events.add(name + "-commit");
                if (commitFailure != null) throw commitFailure;
            }

            @Override
            public void rollback() {
                events.add(name + "-rollback");
                if (rollbackFailure instanceof Error) throw (Error) rollbackFailure;
                if (rollbackFailure instanceof RuntimeException) throw (RuntimeException) rollbackFailure;
            }
        };
    }
}
