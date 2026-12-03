package net.ibizsys.runtime.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import net.ibizsys.runtime.security.IUserContext;
import net.ibizsys.runtime.security.UserContext;
import net.ibizsys.runtime.util.ASFutureActionBase;
import net.ibizsys.runtime.util.ActionSession;
import net.ibizsys.runtime.util.ActionSessionManager;
import net.ibizsys.runtime.util.IAction;
import net.ibizsys.runtime.util.ITransactionalUtil;

class SysBackendTaskLifecycleTest {
    private final IUserContext previousUser = UserContext.getCurrent();

    static class Task extends SysBackendTaskRuntimeBase {
        IAction action;
        IUserContext user;

        @Override
        public String getName() {
            return "lifecycle-background-task";
        }

        @Override
        protected IUserContext getUserContext() {
            return user;
        }

        @Override
        protected Object onExecute(String instance, String parameter, ProceedingJoinPoint joinPoint) throws Throwable {
            return action.execute(new Object[] {instance, parameter});
        }

        Object run() throws Throwable {
            return execute("task-instance", "task-parameter", null);
        }
    }

    @AfterEach
    void restoreThread() {
        ActionSessionManager.clearThreadState();
        UserContext.setCurrent(previousUser);
    }

    @Test
    void reusedExecutorRestoresIdentityAfterSuccessFailureAndCompletionFailure() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> {
                IUserContext caller = user();
                UserContext.setCurrent(caller);
                try {
                    for (int outcome = 0; outcome < 3; outcome++) {
                        final int mode = outcome;
                        RuntimeException failure = new IllegalStateException("task failure");
                        Task task = new Task();
                        task.user = user();
                        task.action = args -> {
                            assertSame(task.user, ActionSessionManager.getUserContext());
                            UserContext.setCurrent(user());
                            ActionSessionManager.getCurrentSessionMust().registerFutureAction(new ASFutureActionBase() {
                                @Override
                                public void commit() {
                                    UserContext.setCurrent(user());
                                    if (mode == 2) throw failure;
                                }

                                @Override
                                public void rollback() {
                                    UserContext.setCurrent(user());
                                }
                            });
                            if (mode == 1) throw failure;
                            return "result";
                        };
                        if (mode == 0) assertEquals("result", task.run());
                        else assertSame(failure, assertThrows(Throwable.class, task::run));
                        assertSame(caller, UserContext.getCurrent());
                        assertNull(ActionSessionManager.getCurrentSession());
                        assertEquals("next-request", ActionSessionManager.executeSession("next", args -> {
                            assertSame(caller, ActionSessionManager.getUserContext());
                            assertNull(ActionSessionManager.getCurrentSessionMust().getActionParam("grant"));
                            return "next-request";
                        }, null));
                    }
                    return null;
                } catch (Throwable failure) {
                    throw new AssertionError(failure);
                } finally {
                    ActionSessionManager.clearThreadState();
                    UserContext.setCurrent(null);
                }
            }).get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void nestedTaskRestoresIdentityAndDoesNotCloseTheExistingChild() throws Throwable {
        ActionSession root = ActionSessionManager.openSession("request");
        ActionSession caller = ActionSessionManager.openNestedSession("existing-child");
        IUserContext identity = user();
        UserContext.setCurrent(identity);
        Task task = new Task();
        task.action = args -> {
            assertNotSame(caller, ActionSessionManager.getCurrentSession());
            UserContext.setCurrent(user());
            return "nested";
        };
        assertEquals("nested", task.run());
        assertSame(identity, UserContext.getCurrent());
        assertSame(caller, ActionSessionManager.getCurrentSession());
        ActionSessionManager.closeNestedSession(caller, true);
        assertSame(root, ActionSessionManager.getCurrentSession());
    }

    @Test
    void failingIdentityResolutionRestoresTheWorkerAndClosesTheOwnedRoot() {
        IUserContext caller = user();
        UserContext.setCurrent(caller);
        RuntimeException original = new IllegalStateException("identity lookup failed");
        Task task = new Task() {
            @Override
            protected IUserContext getUserContext() {
                UserContext.setCurrent(user());
                throw original;
            }
        };
        assertSame(original, assertThrows(Throwable.class, task::run));
        assertSame(caller, UserContext.getCurrent());
        assertNull(ActionSessionManager.getCurrentSession());
    }

    @Test
    void aroundHandlerExecutesTheMaintainedJoinPointAndUnwrapsItsFailure() throws Throwable {
        RuntimeException original = new IllegalStateException("join point failed");
        SysBackendTaskRuntimeBase task = new SysBackendTaskRuntimeBase() {
            @Override
            public String getName() {
                return "join-point-task";
            }

            @Override
            protected IUserContext getUserContext() {
                return null;
            }
        };
        ProceedingJoinPoint joinPoint = (ProceedingJoinPoint)Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ProceedingJoinPoint.class}, (proxy, method, args) -> {
                    if ("getArgs".equals(method.getName())) return new Object[] {"joined-instance", "parameter"};
                    assertEquals("proceed", method.getName());
                    assertEquals("joined-instance", ActionSessionManager.getCurrentSessionMust().getDefaultDynaInstId());
                    throw new InvocationTargetException(original);
                });
        assertSame(original, assertThrows(Throwable.class, () -> task.aroundHandler(joinPoint)));
        assertNull(ActionSessionManager.getCurrentSession());
    }

    @Test
    void failedTaskReclaimsLeakedDescendantsAndPreservesCompletionFailure() {
        RuntimeException original = new IllegalStateException("task failed");
        AssertionError cleanup = new AssertionError("rollback failed");
        Task task = new Task();
        task.action = args -> {
            ActionSessionManager.openNestedSession("leaked").registerFutureAction(new ASFutureActionBase() {
                @Override
                public void commit() {
                    throw new AssertionError("Leaked descendants cannot commit");
                }

                @Override
                public void rollback() {
                    throw cleanup;
                }
            });
            throw original;
        };
        assertSame(original, assertThrows(Throwable.class, task::run));
        assertEquals(1, original.getSuppressed().length);
        assertSame(cleanup, original.getSuppressed()[0].getSuppressed()[0]);
        assertNull(ActionSessionManager.getCurrentSession());
    }

    @Test
    void successfulChildDefersItsFutureUntilTheCallerRollsBack() throws Throwable {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            RuntimeException original = new IllegalStateException("caller rolls back");
            assertSame(original, assertThrows(Throwable.class, () -> ActionSessionManager.execute(args -> {
                ActionSession caller = ActionSessionManager.getCurrentSessionMust();
                caller.registerFutureAction(fixture.future("caller"));
                Task task = new Task();
                task.action = ignored -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(fixture.future("task"));
                    return "child";
                };
                assertEquals("child", task.run());
                assertSame(caller, ActionSessionManager.getCurrentSession());
                assertEquals(Arrays.asList("begin-1"), fixture.events);
                throw original;
            }, null, ITransactionalUtil.PROPAGATION_REQUIRED)));
            assertEquals(Arrays.asList("begin-1", "transaction-rollback-1", "caller-rollback", "task-rollback"),
                    fixture.events);
            assertNull(ActionSessionManager.getCurrentSession());
        }
    }

    @Test
    void requiresNewCommitsIndependentlyAndRestoresTheCallersTransaction() throws Throwable {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            RuntimeException original = new IllegalStateException("caller rolls back");
            assertSame(original, assertThrows(Throwable.class, () -> ActionSessionManager.execute(args -> {
                Object callerTransaction = fixture.currentTransaction();
                Task task = new Task();
                task.action = ignored -> ActionSessionManager.execute(inner -> {
                    assertNotSame(callerTransaction, fixture.currentTransaction());
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(fixture.future("new"));
                    return "new-result";
                }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
                assertEquals("new-result", task.run());
                assertSame(callerTransaction, fixture.currentTransaction());
                throw original;
            }, null, ITransactionalUtil.PROPAGATION_REQUIRED)));
            assertEquals(Arrays.asList("begin-1", "suspend-1", "begin-2", "transaction-commit-2", "resume-1",
                    "new-commit", "transaction-rollback-1"), fixture.events);
        }
    }

    @Test
    void throwingRequiresNewRollsBackItsFutureAndLetsCallerCommit() throws Throwable {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            assertEquals("caller-result", ActionSessionManager.execute(args -> {
                ActionSession caller = ActionSessionManager.getCurrentSessionMust();
                Object callerTransaction = fixture.currentTransaction();
                RuntimeException original = new IllegalStateException("inner failed");
                Task task = new Task();
                task.action = ignored -> ActionSessionManager.execute(inner -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(fixture.future("new"));
                    throw original;
                }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
                assertSame(original, assertThrows(Throwable.class, task::run));
                assertSame(caller, ActionSessionManager.getCurrentSession());
                assertSame(callerTransaction, fixture.currentTransaction());
                caller.registerFutureAction(fixture.future("caller"));
                return "caller-result";
            }, null, ITransactionalUtil.PROPAGATION_REQUIRED));
            assertEquals(Arrays.asList("begin-1", "suspend-1", "begin-2", "transaction-rollback-2", "resume-1",
                    "new-rollback", "transaction-commit-1", "caller-commit"), fixture.events);
        }
    }

    @Test
    void afterCommitExceptionDoesNotReclassifyTheNewTransactionsFuture() throws Throwable {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            RuntimeException original = new IllegalStateException("observer failed after commit");
            Task task = new Task();
            task.action = ignored -> ActionSessionManager.execute(args -> {
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(fixture.future("new"));
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        throw original;
                    }
                });
                return "committed";
            }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
            assertSame(original, assertThrows(Throwable.class, task::run));
            assertEquals(Arrays.asList("begin-1", "transaction-commit-1", "new-commit"), fixture.events);
            assertNull(ActionSessionManager.getCurrentSession());
            fixture.assertClean();
            task.action = args -> {
                assertFalse(ActionSessionManager.getCurrentSessionMust().isInTransaction());
                return "subsequent";
            };
            assertEquals("subsequent", task.run());
        }
    }

    private static IUserContext user() {
        return (IUserContext)Proxy.newProxyInstance(IUserContext.class.getClassLoader(),
                new Class<?>[] {IUserContext.class}, (proxy, method, args) -> {
                    if ("toString".equals(method.getName())) return "lifecycle-user";
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    return null;
                });
    }
}
