package net.ibizsys.runtime.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ActionSessionManagerNestedTest {
    @BeforeEach
    void requireCleanThread() {
        assertNull(ActionSessionManager.getCurrentSession());
    }

    @AfterEach
    void closeOwnedSessions() {
        while (ActionSessionManager.getCurrentSession() != null) {
            ActionSessionManager.closeSession(false);
        }
    }

    @Test
    void explicitNestedScopeRequiresAnExistingParent() {
        assertThrows(RuntimeException.class, () -> ActionSessionManager.openNestedSession("child"));
        assertNull(ActionSessionManager.getCurrentSession());
    }

    @Test
    void rootCommitCallbacksCannotOpenAChildOrChangeLaterCallbackContext() {
        assertRootClosingRejectsNested(true);
    }

    @Test
    void rootRollbackCallbacksCannotOpenAChildOrChangeLaterCallbackContext() {
        assertRootClosingRejectsNested(false);
    }

    private void assertRootClosingRejectsNested(boolean commit) {
        ActionSession parent = ActionSessionManager.openSession("closing-root");
        List<String> events = new ArrayList<>();
        parent.registerFutureAction(new ASFutureActionBase() {
            private void rejectChild() {
                assertThrows(IllegalStateException.class,
                        () -> ActionSessionManager.openNestedSession("must-not-survive-root"));
                assertSame(parent, ActionSessionManager.getCurrentSession());
                events.add("guarded");
            }

            @Override
            public void commit() {
                if (commit) rejectChild();
            }

            @Override
            public void rollback() {
                if (!commit) rejectChild();
            }
        });
        parent.registerFutureAction(new ASFutureActionBase() {
            private void checkParent() {
                assertSame(parent, ActionSessionManager.getCurrentSession());
                events.add("parent-context");
            }

            @Override
            public void commit() {
                if (commit) checkParent();
            }

            @Override
            public void rollback() {
                if (!commit) checkParent();
            }
        });
        ActionSessionManager.closeSession(commit);
        assertEquals(Arrays.asList("guarded", "parent-context"), events);
        assertNull(ActionSessionManager.getCurrentSession());
    }

    @Test
    void uncaughtNestedOpenFailureCannotReviveAClosedRootOrPoisonTheNextScope() {
        for (boolean commit : new boolean[] {true, false}) {
            ActionSession parent = ActionSessionManager.openSession("closing-root");
            parent.registerFutureAction(new ASFutureActionBase() {
                @Override
                public void commit() {
                    if (commit) ActionSessionManager.openNestedSession("forbidden-child");
                }

                @Override
                public void rollback() {
                    if (!commit) ActionSessionManager.openNestedSession("forbidden-child");
                }
            });
            assertThrows(IllegalStateException.class, () -> ActionSessionManager.closeSession(commit));
            assertNull(ActionSessionManager.getCurrentSession());
            ActionSession next = ActionSessionManager.openSession("next-root");
            ActionSession child = ActionSessionManager.openNestedSession("next-child");
            ActionSessionManager.closeNestedSession(child, true);
            assertSame(next, ActionSessionManager.getCurrentSession());
            ActionSessionManager.closeSession(false);
        }
    }

    @Test
    void closingGuardPreservesLegacyReplacementAndDoesNotMarkItsNewScopeAsClosing() {
        ActionSession original = ActionSessionManager.openSession("original");
        AtomicBoolean recursive = new AtomicBoolean();
        AtomicReference<ActionSession> replacement = new AtomicReference<>();
        original.registerFutureAction(new ASFutureActionBase() {
            @Override
            public void commit() {
                if (recursive.compareAndSet(false, true)) {
                    ActionSessionManager.closeSession(true);
                    replacement.set(ActionSessionManager.openSession("replacement"));
                    ActionSession child = ActionSessionManager.openNestedSession("replacement-child");
                    ActionSessionManager.closeNestedSession(child, true);
                    assertSame(replacement.get(), ActionSessionManager.getCurrentSession());
                }
            }
        });
        ActionSessionManager.closeSession(true);
        assertSame(replacement.get(), ActionSessionManager.getCurrentSession());
    }

    @Test
    void nestedContextIsCopiedWithoutPermissionParametersOrBypassFlags() {
        ActionSession parent = ActionSessionManager.openSession("parent");
        parent.setAppContext(new AppContext());
        parent.getAppContext().set("PSDEVSLNSYS", "root-parent");
        parent.setActionParam("CACHE_grant", "parent grant");
        parent.setIgnoreCheck(true);
        parent.setIgnoreRecursionCheck(true);
        parent.setIgnoreDuplicateCheck(true);
        parent.setInTransaction(true);

        ActionSession child = ActionSessionManager.openNestedSession("child");
        assertNotSame(parent, child);
        assertEquals(1, child.getLevel());
        assertEquals("root-parent", child.getAppContext().get("PSDEVSLNSYS"));
        assertNotSame(parent.getAppContext(), child.getAppContext());
        assertNull(child.getActionParam("CACHE_grant"));
        assertFalse(child.isIgnoreCheck());
        assertFalse(child.isIgnoreRecursionCheck());
        assertFalse(child.isIgnoreDuplicateCheck());
        assertFalse(child.isInTransaction(), "Session nesting cannot assert a new database transaction");
        child.getAppContext().set("PSDEVSLNSYS", "root-child");
        child.setActionParam("CACHE_grant", "child grant");
        assertSame(child, ActionSessionManager.openSession("legacy-reuse"));
        assertEquals("child", child.getName());

        ActionSessionManager.closeNestedSession(child, true);
        assertSame(parent, ActionSessionManager.getCurrentSession());
        assertEquals("root-parent", parent.getAppContext().get("PSDEVSLNSYS"));
        assertEquals("parent grant", parent.getActionParam("CACHE_grant"));
        assertTrue(parent.isIgnoreCheck());
        assertTrue(parent.isInTransaction());
    }

    @Test
    void grandchildrenRestoreEachParentInOrderAndCannotCloseAnAncestor() {
        ActionSession parent = ActionSessionManager.openSession("parent");
        ActionSession child = ActionSessionManager.openNestedSession("child");
        ActionSession grandchild = ActionSessionManager.openNestedSession("grandchild");
        assertEquals(2, grandchild.getLevel());
        assertThrows(IllegalStateException.class,
                () -> ActionSessionManager.closeNestedSession(child, false));
        assertSame(grandchild, ActionSessionManager.getCurrentSession());
        ActionSessionManager.closeNestedSession(grandchild, true);
        assertSame(child, ActionSessionManager.getCurrentSession());
        ActionSessionManager.closeSession(false);
        assertSame(parent, ActionSessionManager.getCurrentSession());
        assertThrows(IllegalStateException.class,
                () -> ActionSessionManager.closeNestedSession(child, true));
        assertSame(parent, ActionSessionManager.getCurrentSession());
    }

    @Test
    void childCallbacksRunOnceWithChildContextAndDoNotConsumeParentCallbacks() {
        ActionSession parent = ActionSessionManager.openSession("parent");
        List<String> events = new ArrayList<>();
        parent.registerFutureAction(callbacks("parent", events));
        ActionSession child = ActionSessionManager.openNestedSession("child");
        child.registerFutureAction(new ASFutureActionBase() {
            @Override
            public void commit() {
                assertSame(child, ActionSessionManager.getCurrentSession());
                events.add("child-commit");
            }
        });
        ActionSessionManager.closeNestedSession(child, true);
        assertEquals(Arrays.asList("child-commit"), events);
        ActionSessionManager.closeSession(true);
        assertEquals(Arrays.asList("child-commit", "parent-commit"), events);
    }

    @Test
    void childRollbackFailureRestoresParentAndPreservesTheSameError() {
        ActionSession parent = ActionSessionManager.openSession("parent");
        AssertionError expected = new AssertionError("child rollback failed");
        ActionSession child = ActionSessionManager.openNestedSession("child");
        child.registerFutureAction(new ASFutureActionBase() {
            @Override
            public void commit() {
                throw new AssertionError("A rollback scope cannot commit");
            }

            @Override
            public void rollback() {
                throw expected;
            }
        });
        assertSame(expected, assertThrows(AssertionError.class,
                () -> ActionSessionManager.closeNestedSession(child, false)));
        assertSame(parent, ActionSessionManager.getCurrentSession());
        assertThrows(IllegalStateException.class,
                () -> ActionSessionManager.closeNestedSession(child, false));
    }

    @Test
    void childCommitFailureRestoresParentWithoutRunningRollback() {
        ActionSession parent = ActionSessionManager.openSession("parent");
        IllegalStateException expected = new IllegalStateException("child commit failed");
        List<String> events = new ArrayList<>();
        ActionSession child = ActionSessionManager.openNestedSession("child");
        child.registerFutureAction(new ASFutureActionBase() {
            @Override
            public void commit() {
                events.add("commit");
                throw expected;
            }

            @Override
            public void rollback() {
                events.add("unexpected-rollback");
            }
        });
        assertSame(expected, assertThrows(IllegalStateException.class,
                () -> ActionSessionManager.closeNestedSession(child, true)));
        assertEquals(Arrays.asList("commit"), events);
        assertSame(parent, ActionSessionManager.getCurrentSession());
    }

    @Test
    void closingCallbackCannotRecursivelyCloseOrOpenAnotherChild() {
        ActionSession parent = ActionSessionManager.openSession("parent");
        ActionSession child = ActionSessionManager.openNestedSession("child");
        child.registerFutureAction(new ASFutureActionBase() {
            @Override
            public void commit() {
                assertThrows(IllegalStateException.class, () -> ActionSessionManager.closeSession(true));
                assertThrows(IllegalStateException.class,
                        () -> ActionSessionManager.openNestedSession("callback-child"));
            }
        });
        ActionSessionManager.closeNestedSession(child, true);
        assertSame(parent, ActionSessionManager.getCurrentSession());
    }

    @Test
    void nestedExecutorPreservesResultAndChildCommitOwnership() throws Throwable {
        ActionSession parent = ActionSessionManager.openSession("parent");
        Object expected = new Object();
        List<String> events = new ArrayList<>();
        Object actual = ActionSessionManager.executeNestedSession("child", args -> {
            ActionSession child = ActionSessionManager.getCurrentSessionMust();
            child.registerFutureAction(callbacks("child", events));
            assertNotSame(parent, child);
            return expected;
        }, null);
        assertSame(expected, actual);
        assertSame(parent, ActionSessionManager.getCurrentSession());
        assertEquals(Arrays.asList("child-commit"), events);
    }

    @Test
    void nestedExecutorPreservesActionFailureAndSuppressesRollbackFailure() {
        ActionSession parent = ActionSessionManager.openSession("parent");
        Throwable expected = new Exception("action failed");
        RuntimeException secondary = new IllegalStateException("rollback failed");
        Throwable actual = assertThrows(Throwable.class,
                () -> ActionSessionManager.executeNestedSession("child", args -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(new ASFutureActionBase() {
                        @Override
                        public void commit() {
                            throw new AssertionError("A failed action cannot commit");
                        }

                        @Override
                        public void rollback() {
                            throw secondary;
                        }
                    });
                    throw expected;
                }, null));
        assertSame(expected, actual);
        assertEquals(1, actual.getSuppressed().length);
        assertSame(secondary, actual.getSuppressed()[0]);
        assertSame(parent, ActionSessionManager.getCurrentSession());
    }

    @Test
    void unclosedGrandchildIsRolledBackAndCannotLeakAcrossExecutorBoundary() {
        ActionSession parent = ActionSessionManager.openSession("parent");
        List<String> events = new ArrayList<>();
        assertThrows(IllegalStateException.class,
                () -> ActionSessionManager.executeNestedSession("child", args -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(callbacks("child", events));
                    ActionSessionManager.openNestedSession("leaked-grandchild")
                            .registerFutureAction(callbacks("grandchild", events));
                    return "cannot be a successful scope";
                }, null));
        assertEquals(Arrays.asList("grandchild-rollback", "child-rollback"), events);
        assertSame(parent, ActionSessionManager.getCurrentSession());
    }

    @Test
    void actionFailureUnwindsEveryOwnedDescendantBeforeRestoringParent() {
        ActionSession parent = ActionSessionManager.openSession("parent");
        Throwable expected = new Exception("failed with an open grandchild");
        List<String> events = new ArrayList<>();
        assertSame(expected, assertThrows(Throwable.class,
                () -> ActionSessionManager.executeNestedSession("child", args -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(callbacks("child", events));
                    ActionSessionManager.openNestedSession("grandchild")
                            .registerFutureAction(callbacks("grandchild", events));
                    throw expected;
                }, null)));
        assertEquals(Arrays.asList("grandchild-rollback", "child-rollback"), events);
        assertEquals(1, expected.getSuppressed().length);
        assertSame(parent, ActionSessionManager.getCurrentSession());
    }

    @Test
    void executorCannotCloseAReplacementScopeOpenedByItsAction() throws Throwable {
        ActionSession parent = ActionSessionManager.openSession("parent");
        AtomicReference<ActionSession> replacement = new AtomicReference<>();
        ActionSessionManager.executeNestedSession("owned-child", args -> {
            ActionSessionManager.closeSession(true);
            replacement.set(ActionSessionManager.openNestedSession("replacement"));
            return "completed";
        }, null);
        assertSame(replacement.get(), ActionSessionManager.getCurrentSession());
        ActionSessionManager.closeNestedSession(replacement.get(), false);
        assertSame(parent, ActionSessionManager.getCurrentSession());
    }

    @Test
    void anotherThreadCannotCloseAnOwnedChildAndItsOwnScopesAreIsolated() throws Exception {
        ActionSession parent = ActionSessionManager.openSession("parent");
        ActionSession child = ActionSessionManager.openNestedSession("child");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> future = executor.submit(() -> {
                assertThrows(IllegalStateException.class,
                        () -> ActionSessionManager.closeNestedSession(child, true));
                ActionSession threadParent = ActionSessionManager.openSession("thread-parent");
                ActionSession threadChild = ActionSessionManager.openNestedSession("thread-child");
                ActionSessionManager.closeNestedSession(threadChild, false);
                assertSame(threadParent, ActionSessionManager.getCurrentSession());
                ActionSessionManager.closeSession(false);
                assertNull(ActionSessionManager.getCurrentSession());
            });
            future.get(5, TimeUnit.SECONDS);
            assertSame(child, ActionSessionManager.getCurrentSession());
            ActionSessionManager.closeNestedSession(child, true);
            assertSame(parent, ActionSessionManager.getCurrentSession());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void fourLevelsKeepFuturesPendingUntilTheTransactionalRootRollsBack() {
        List<String> events = new ArrayList<>();
        ActionSession root = ActionSessionManager.openSession("root-transaction");
        root.setInTransaction(true);
        root.registerFutureAction(callbacks("root", events));
        ActionSession middle = ActionSessionManager.openNestedSession("middle");
        middle.registerFutureAction(callbacks("middle", events));
        ActionSession child = ActionSessionManager.openNestedSession("child");
        child.registerFutureAction(callbacks("child", events));
        ActionSession leaf = ActionSessionManager.openNestedSession("leaf");
        leaf.registerFutureAction(callbacks("leaf", events));
        assertFalse(middle.isInTransaction());
        assertFalse(child.isInTransaction());
        assertFalse(leaf.isInTransaction());
        ActionSessionManager.closeNestedSession(leaf, true);
        assertTrue(events.isEmpty());
        ActionSessionManager.closeNestedSession(child, true);
        assertTrue(events.isEmpty());
        ActionSessionManager.closeNestedSession(middle, true);
        assertTrue(events.isEmpty());
        ActionSessionManager.closeSession(false);
        assertEquals(Arrays.asList("root-rollback", "middle-rollback", "child-rollback", "leaf-rollback"), events);
        assertNull(ActionSessionManager.getCurrentSession());
    }

    @Test
    void threeLevelsCommitOnceOnlyWhenTheTransactionalRootCommits() {
        List<String> events = new ArrayList<>();
        ActionSession root = ActionSessionManager.openSession("root-transaction");
        root.setInTransaction(true);
        root.registerFutureAction(callbacks("root", events));
        ActionSession middle = ActionSessionManager.openNestedSession("middle");
        middle.registerFutureAction(callbacks("middle", events));
        ActionSession leaf = ActionSessionManager.openNestedSession("leaf");
        leaf.registerFutureAction(callbacks("leaf", events));
        ActionSessionManager.closeNestedSession(leaf, true);
        assertTrue(events.isEmpty());
        ActionSessionManager.closeNestedSession(middle, true);
        assertTrue(events.isEmpty());
        ActionSessionManager.closeSession(true);
        ActionSessionManager.closeSession(false);
        assertEquals(Arrays.asList("root-commit", "middle-commit", "leaf-commit"), events);
    }

    @Test
    void middleRollbackOwnsItsDescendantsEvenWhenTheRootLaterCommits() {
        List<String> events = new ArrayList<>();
        ActionSession root = ActionSessionManager.openSession("root-transaction");
        root.setInTransaction(true);
        root.registerFutureAction(callbacks("root", events));
        ActionSession middle = ActionSessionManager.openNestedSession("middle");
        middle.registerFutureAction(callbacks("middle", events));
        ActionSession leaf = ActionSessionManager.openNestedSession("leaf");
        leaf.registerFutureAction(callbacks("leaf", events));
        ActionSessionManager.closeNestedSession(leaf, true);
        assertTrue(events.isEmpty());
        ActionSessionManager.closeNestedSession(middle, false);
        assertSame(root, ActionSessionManager.getCurrentSession());
        assertEquals(Arrays.asList("middle-rollback", "leaf-rollback"), events);
        ActionSessionManager.closeSession(true);
        assertEquals(Arrays.asList("middle-rollback", "leaf-rollback", "root-commit"), events);
    }

    @Test
    void grandchildRequiresNewCompletesIndependentlyWhilePendingFuturesFollowTheRoot() throws Throwable {
        ITransactionalUtil previous = ActionSessionManager.getTransactionalUtil();
        try {
            ActionSessionManager.setTransactionalUtil((ITransactionalUtil)Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ITransactionalUtil.class}, (proxy, method, args) -> {
                        assertEquals("required_new", method.getName());
                        return ((IAction)args[0]).execute((Object[])args[1]);
                    }));
            List<String> events = new ArrayList<>();
            ActionSession root = ActionSessionManager.openSession("root-transaction");
            root.setInTransaction(true);
            ActionSession middle = ActionSessionManager.openNestedSession("middle");
            ActionSession leaf = ActionSessionManager.openNestedSession("leaf");
            leaf.registerFutureAction(callbacks("pending", events));
            assertEquals("new-result", leaf.execute(args -> {
                leaf.registerFutureAction(callbacks("new", events));
                return "new-result";
            }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW));
            assertEquals(Arrays.asList("new-commit"), events);
            ActionSessionManager.closeNestedSession(leaf, true);
            assertEquals(Arrays.asList("new-commit"), events);
            ActionSessionManager.closeNestedSession(middle, true);
            ActionSessionManager.closeSession(false);
            assertEquals(Arrays.asList("new-commit", "pending-rollback"), events);
        } finally {
            ActionSessionManager.setTransactionalUtil(previous);
        }
    }

    @Test
    void grandchildWithoutATransactionStillCommitsAtItsOwnClose() {
        List<String> events = new ArrayList<>();
        ActionSession root = ActionSessionManager.openSession("root");
        root.registerFutureAction(callbacks("root", events));
        ActionSession middle = ActionSessionManager.openNestedSession("middle");
        middle.registerFutureAction(callbacks("middle", events));
        ActionSession leaf = ActionSessionManager.openNestedSession("leaf");
        leaf.registerFutureAction(callbacks("leaf", events));
        ActionSessionManager.closeNestedSession(leaf, true);
        assertEquals(Arrays.asList("leaf-commit"), events);
        ActionSessionManager.closeNestedSession(middle, false);
        ActionSessionManager.closeSession(true);
        assertEquals(Arrays.asList("leaf-commit", "middle-rollback", "root-commit"), events);
    }

    private static ASFutureActionBase callbacks(String name, List<String> events) {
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
