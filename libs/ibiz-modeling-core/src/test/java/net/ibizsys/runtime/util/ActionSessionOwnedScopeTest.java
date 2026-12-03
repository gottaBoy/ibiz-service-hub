package net.ibizsys.runtime.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ActionSessionOwnedScopeTest {
    @AfterEach
    void clearThread() {
        ActionSessionManager.clearThreadState();
    }

    @Test
    void ownsAndClosesARootWithoutConsumingAReplacement() throws Throwable {
        List<String> events = new ArrayList<>();
        assertEquals("result", ActionSessionManager.executeSession("root", args -> {
            ActionSession root = ActionSessionManager.getCurrentSessionMust();
            root.registerFutureAction(callback("root", events));
            return "result";
        }, null));
        assertNull(ActionSessionManager.getCurrentSession());
        assertEquals(Arrays.asList("root-commit"), events);

        ActionSession[] replacement = new ActionSession[1];
        ActionSessionManager.executeSession("replaced", args -> {
            ActionSessionManager.closeSession(true);
            replacement[0] = ActionSessionManager.openSession("replacement");
            return null;
        }, null);
        assertSame(replacement[0], ActionSessionManager.getCurrentSession());
    }

    @Test
    void nestedInvocationRestoresParentAndKeepsItsCallbacksPending() throws Throwable {
        ActionSession parent = ActionSessionManager.openSession("parent");
        List<String> events = new ArrayList<>();
        parent.registerFutureAction(callback("parent", events));
        parent.setActionParam("authorization", "parent-only");
        ActionSessionManager.executeSession("child", args -> {
            ActionSession child = ActionSessionManager.getCurrentSessionMust();
            assertNotSame(parent, child);
            assertNull(child.getActionParam("authorization"));
            child.registerFutureAction(callback("child", events));
            return null;
        }, null);
        assertSame(parent, ActionSessionManager.getCurrentSession());
        assertEquals(Arrays.asList("child-commit"), events);
        ActionSessionManager.closeSession(true);
        assertEquals(Arrays.asList("child-commit", "parent-commit"), events);
    }

    @Test
    void leakedDescendantsRollbackInOrderAndPreserveTheActionFailure() {
        List<String> events = new ArrayList<>();
        Exception original = new Exception("action failed");
        Throwable actual = assertThrows(Throwable.class,
                () -> ActionSessionManager.executeSession("root", args -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(callback("root", events));
                    ActionSessionManager.openNestedSession("child").registerFutureAction(callback("child", events));
                    ActionSessionManager.openNestedSession("grandchild").registerFutureAction(callback("grandchild", events));
                    throw original;
                }, null));
        assertSame(original, actual);
        assertEquals(1, actual.getSuppressed().length);
        assertEquals(Arrays.asList("grandchild-rollback", "child-rollback", "root-rollback"), events);
        assertNull(ActionSessionManager.getCurrentSession());
    }

    @Test
    void successfulActionWithALeakedChildFailsAndRollsBackBothScopes() {
        List<String> events = new ArrayList<>();
        assertThrows(IllegalStateException.class,
                () -> ActionSessionManager.executeSession("root", args -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(callback("root", events));
                    ActionSessionManager.openNestedSession("child").registerFutureAction(callback("child", events));
                    return "cannot-commit";
                }, null));
        assertEquals(Arrays.asList("child-rollback", "root-rollback"), events);
        assertNull(ActionSessionManager.getCurrentSession());
    }

    @Test
    void rollbackFailureDoesNotReplaceTheOriginalOrLeakTheRoot() {
        Exception original = new Exception("action failed");
        AssertionError rollback = new AssertionError("rollback failed");
        Throwable actual = assertThrows(Throwable.class,
                () -> ActionSessionManager.executeSession("root", args -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(new ASFutureActionBase() {
                        @Override
                        public void commit() {
                            throw new AssertionError("The failed action cannot commit");
                        }

                        @Override
                        public void rollback() {
                            throw rollback;
                        }
                    });
                    throw original;
                }, null));
        assertSame(original, actual);
        assertSame(rollback, actual.getSuppressed()[0]);
        assertNull(ActionSessionManager.getCurrentSession());
    }

    private ASFutureActionBase callback(String name, List<String> events) {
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
}
