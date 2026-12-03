package net.ibizsys.modeling.core.sysutil;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.ibizsys.central.cloud.core.IServiceSystemRuntimeBase;
import net.ibizsys.central.cloud.core.sysutil.ISysCloudLogUtilRuntime;
import net.ibizsys.central.service.client.IWebClient;
import net.ibizsys.modeling.core.dataentity.dto.PSDCMSPlatformDTO;
import net.ibizsys.modeling.core.dataentity.dto.PSDCMSPlatformNodeDTO;
import net.ibizsys.modeling.core.dataentity.service.IPSDCMSPlatformNodeService;
import net.ibizsys.modeling.core.dataentity.service.IPSDCMSPlatformService;
import net.ibizsys.modeling.core.dataentity.service.IPSDevSlnMSDeployService;
import net.ibizsys.modeling.core.security.SystemAccessManager;
import net.ibizsys.runtime.backend.SysBackendTaskTransactionFixture;
import net.ibizsys.runtime.security.IUserContext;
import net.ibizsys.runtime.security.UserContext;
import net.ibizsys.runtime.util.ASFutureActionBase;
import net.ibizsys.runtime.util.ActionSession;
import net.ibizsys.runtime.util.ActionSessionManager;
import net.ibizsys.runtime.util.AppContext;
import net.ibizsys.runtime.util.IAction;
import net.ibizsys.runtime.util.ITransactionalUtil;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ModelServerCallbackSessionScopeTest {
    private final IUserContext previousUser = UserContext.getCurrent();
    private final String previousCenter = SystemAccessManager.getDefaultDCIdOverride();

    static class Server extends ModelServerSysUtilRuntimeBase {
        IAction action;
        final IServiceSystemRuntimeBase runtime = proxy(IServiceSystemRuntimeBase.class,
                (object, method, args) -> {
                    assertEquals("log", method.getName());
                    return null;
                });

        @Override
        public IServiceSystemRuntimeBase getSystemRuntime() {
            return runtime;
        }

        @Override
        protected Object onExecuteDevCallback(String scheme, String library, String system,
                String mode, Map<String, Object> params) throws Throwable {
            return action.execute(null);
        }
    }

    @AfterEach
    void restoreThread() {
        ActionSessionManager.clearThreadState();
        UserContext.setCurrent(previousUser);
        SystemAccessManager.setDefaultDCId(previousCenter);
    }

    @Test
    void realCallbackEntryRestoresCallerSessionAndIdentityOnSuccessAndFailure() throws Exception {
        ActionSession parent = ActionSessionManager.openSession("request");
        parent.setIgnoreCheck(true);
        parent.setAppContext(new AppContext());
        parent.getAppContext().set("PSDEVSLNSYS", "caller-library");
        IUserContext caller = proxy(IUserContext.class, (object, method, args) -> null);
        UserContext.setCurrent(caller);
        SystemAccessManager.setDefaultDCId("caller-center");
        Server server = server();
        for (boolean fail : new boolean[] {false, true}) {
            server.action = args -> {
                ActionSession child = ActionSessionManager.getCurrentSessionMust();
                assertNotSame(parent, child);
                assertFalse(child.isIgnoreCheck());
                assertNull(SystemAccessManager.getDefaultDCIdOverride());
                child.getAppContext().set("PSDEVSLNSYS", "callback-library");
                SystemAccessManager.setDefaultDCId("callback-center");
                UserContext.setCurrent(null);
                if (fail) throw new Exception("callback failed");
                return "callback-result";
            };
            assertEquals(fail ? null : "callback-result",
                    server.executeDevCallback("scheme", "library", "system", "mode", null));
            assertSame(parent, ActionSessionManager.getCurrentSession());
            assertSame(caller, UserContext.getCurrent());
            assertEquals("caller-center", SystemAccessManager.getDefaultDCIdOverride());
            assertEquals("caller-library", parent.getAppContext().get("PSDEVSLNSYS"));
        }
    }

    @Test
    void realCallbackEntryClosesItsRootAndRemovesTemporaryCenterOverride() throws Exception {
        UserContext.setCurrent(null);
        SystemAccessManager.setDefaultDCId(null);
        Server server = server();
        server.action = args -> {
            SystemAccessManager.setDefaultDCId("callback-center");
            return "result";
        };
        assertEquals("result", server.executeDevCallback("scheme", "library", "system", "mode", null));
        assertNull(ActionSessionManager.getCurrentSession());
        assertNull(SystemAccessManager.getDefaultDCIdOverride());
    }

    @Test
    void nestedCallbackDefersSuccessfulFuturesUntilTheCallerRollsBack() throws Throwable {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            Server server = server();
            RuntimeException original = new IllegalStateException("caller failed");
            assertSame(original, assertThrows(Throwable.class, () -> ActionSessionManager.execute(args -> {
                ActionSession caller = ActionSessionManager.getCurrentSessionMust();
                server.action = ignored -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(fixture.future("callback"));
                    return "callback";
                };
                assertEquals("callback", server.executeDevCallback("scheme", "library", "system", "mode", null));
                assertSame(caller, ActionSessionManager.getCurrentSession());
                assertEquals(Arrays.asList("begin-1"), fixture.events);
                throw original;
            }, null, ITransactionalUtil.PROPAGATION_REQUIRED)));
            assertEquals(Arrays.asList("begin-1", "transaction-rollback-1", "callback-rollback"), fixture.events);
        }
    }

    @Test
    void failedRequiresNewCallbackLeavesTheCallersTransactionAndFuturesIntact() throws Throwable {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            Server server = server();
            assertEquals("caller", ActionSessionManager.execute(args -> {
                ActionSession caller = ActionSessionManager.getCurrentSessionMust();
                Object transaction = fixture.currentTransaction();
                caller.registerFutureAction(fixture.future("caller"));
                server.action = ignored -> ActionSessionManager.execute(inner -> {
                    assertNotSame(transaction, fixture.currentTransaction());
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(fixture.future("callback"));
                    throw new IllegalStateException("callback failed");
                }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
                assertNull(server.executeDevCallback("scheme", "library", "system", "mode", null));
                assertSame(caller, ActionSessionManager.getCurrentSession());
                assertSame(transaction, fixture.currentTransaction());
                return "caller";
            }, null, ITransactionalUtil.PROPAGATION_REQUIRED));
            assertEquals(Arrays.asList("begin-1", "suspend-1", "begin-2", "transaction-rollback-2", "resume-1",
                    "callback-rollback", "transaction-commit-1", "caller-commit"), fixture.events);
        }
    }

    @Test
    void callbackAfterCommitFailureKeepsCommittedFuturesAndRestoresIdentity() throws Throwable {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            Server server = server();
            IUserContext caller = proxy(IUserContext.class, (object, method, args) -> null);
            UserContext.setCurrent(caller);
            SystemAccessManager.setDefaultDCId("caller-center");
            server.action = ignored -> ActionSessionManager.execute(args -> {
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(fixture.future("callback"));
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        UserContext.setCurrent(null);
                        SystemAccessManager.setDefaultDCId("completion-center");
                        throw new IllegalStateException("after commit failed");
                    }
                });
                return "committed";
            }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
            assertNull(server.executeDevCallback("scheme", "library", "system", "mode", null));
            assertEquals(Arrays.asList("begin-1", "transaction-commit-1", "callback-commit"), fixture.events);
            assertSame(caller, UserContext.getCurrent());
            assertEquals("caller-center", SystemAccessManager.getDefaultDCIdOverride());
            assertNull(ActionSessionManager.getCurrentSession());
        }
    }

    @Test
    void realScheduledCallbackOwnsItsWorkerScopeOnSuccessAndTargetFailures() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            for (int mode = 0; mode < 3; mode++) {
                final int outcome = mode;
                AtomicReference<Runnable> scheduled = new AtomicReference<>();
                AtomicReference<SysBackendTaskTransactionFixture> transactions = new AtomicReference<>();
                ModelServerSysUtilRuntimeBase server = scheduledServer(scheduled, transactions, outcome);
                assertNull(server.executeDevCallback("scheme", "library", "system", "mode", callbackParams()));
                assertTrue(scheduled.get() != null);
                assertNull(ActionSessionManager.getCurrentSession());
                executor.submit(() -> {
                    IUserContext caller = proxy(IUserContext.class, (object, method, args) -> null);
                    UserContext.setCurrent(caller);
                    SystemAccessManager.setDefaultDCId("worker-center");
                    try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
                        transactions.set(fixture);
                        scheduled.get().run();
                        assertEquals(Arrays.asList(outcome == 0 ? "url-commit" : "url-rollback",
                                outcome == 0 ? "node-commit" : "node-rollback"), fixture.events);
                        assertSame(caller, UserContext.getCurrent());
                        assertEquals("worker-center", SystemAccessManager.getDefaultDCIdOverride());
                        assertNull(ActionSessionManager.getCurrentSession());
                        assertEquals("next", ActionSessionManager.executeSession("independent-request", args -> {
                            assertSame(caller, ActionSessionManager.getUserContext());
                            assertFalse(ActionSessionManager.getCurrentSessionMust().isIgnoreCheck());
                            return "next";
                        }, null));
                        return null;
                    } catch (Throwable failure) {
                        throw new AssertionError(failure);
                    } finally {
                        ActionSessionManager.clearThreadState();
                        UserContext.setCurrent(null);
                        SystemAccessManager.setDefaultDCId(null);
                    }
                }).get(10, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void asyncCallbackRestoresAnExistingNestedScopeAndDefersItsSuccessfulFutures() throws Throwable {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            AtomicReference<Runnable> scheduled = new AtomicReference<>();
            AtomicReference<SysBackendTaskTransactionFixture> transactions = new AtomicReference<>(fixture);
            ModelServerSysUtilRuntimeBase server = scheduledServer(scheduled, transactions, 0);
            ActionSession root = ActionSessionManager.openSession("request");
            ActionSession parent = ActionSessionManager.openNestedSession("existing-child");
            parent.setInTransaction(true);
            parent.setIgnoreCheck(true);
            UserContext.setCurrent(proxy(IUserContext.class, (object, method, args) -> null));
            IUserContext caller = UserContext.getCurrent();
            SystemAccessManager.setDefaultDCId("caller-center");
            server.doDevCallbackReal("callback-center", "scheme", "library", "node",
                    Collections.singleton("http://invalid.test/callback"));
            assertSame(parent, ActionSessionManager.getCurrentSession());
            assertSame(caller, UserContext.getCurrent());
            assertEquals("caller-center", SystemAccessManager.getDefaultDCIdOverride());
            assertEquals(Collections.emptyList(), fixture.events);
            ActionSessionManager.closeNestedSession(parent, false);
            assertEquals(Arrays.asList("url-rollback", "node-rollback"), fixture.events);
            assertSame(root, ActionSessionManager.getCurrentSession());
        }
    }

    @Test
    void nativeDispatchWaitsForTheCallersCommitAndIsDiscardedOnRollback() throws Throwable {
        for (boolean fail : new boolean[] {false, true}) {
            try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
                AtomicReference<Runnable> scheduled = new AtomicReference<>();
                ModelServerSysUtilRuntimeBase server = scheduledServer(scheduled, new AtomicReference<>(fixture), 0);
                RuntimeException original = new IllegalStateException("caller rolled back");
                IAction action = args -> {
                    server.executeDevCallback("scheme", "library", "system", "mode", callbackParams());
                    assertNull(scheduled.get());
                    if (fail) throw original;
                    return "caller";
                };
                if (fail) {
                    assertSame(original, assertThrows(Throwable.class,
                            () -> ActionSessionManager.execute(action, null, ITransactionalUtil.PROPAGATION_REQUIRED)));
                    assertNull(scheduled.get());
                } else {
                    assertEquals("caller", ActionSessionManager.execute(action, null, ITransactionalUtil.PROPAGATION_REQUIRED));
                    assertTrue(scheduled.get() != null);
                }
                assertNull(ActionSessionManager.getCurrentSession());
            }
        }
    }

    @Test
    void requiresNewDispatchSurvivesTheOuterRollback() throws Throwable {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            AtomicReference<Runnable> scheduled = new AtomicReference<>();
            ModelServerSysUtilRuntimeBase server = scheduledServer(scheduled, new AtomicReference<>(fixture), 0);
            RuntimeException original = new IllegalStateException("outer rolled back");
            assertSame(original, assertThrows(Throwable.class, () -> ActionSessionManager.execute(args -> {
                ActionSessionManager.execute(inner -> {
                    server.executeDevCallback("scheme", "library", "system", "mode", callbackParams());
                    assertNull(scheduled.get());
                    return null;
                }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
                assertTrue(scheduled.get() != null);
                throw original;
            }, null, ITransactionalUtil.PROPAGATION_REQUIRED)));
            assertTrue(scheduled.get() != null);
            assertEquals(Arrays.asList("begin-1", "suspend-1", "begin-2", "transaction-commit-2", "resume-1",
                    "transaction-rollback-1"), fixture.events);
        }
    }

    @Test
    void asyncRequiresNewFutureStaysCommittedWhenTheLaterNodeTargetFails() throws Exception {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            ModelServerSysUtilRuntimeBase server = scheduledServer(new AtomicReference<>(), new AtomicReference<>(fixture), 3);
            server.doDevCallbackReal("callback-center", "scheme", "library", "node",
                    Collections.singleton("http://invalid.test/callback"));
            assertEquals(Arrays.asList("begin-1", "transaction-commit-1", "url-commit", "node-rollback"), fixture.events);
            assertNull(ActionSessionManager.getCurrentSession());
        }
    }

    @Test
    void asyncCompletionFailureRestoresWorkerIdentityAndLeavesNoOwnedSession() throws Exception {
        try (SysBackendTaskTransactionFixture fixture = new SysBackendTaskTransactionFixture()) {
            ModelServerSysUtilRuntimeBase server = scheduledServer(new AtomicReference<>(), new AtomicReference<>(fixture), 4);
            IUserContext caller = proxy(IUserContext.class, (object, method, args) -> null);
            UserContext.setCurrent(caller);
            SystemAccessManager.setDefaultDCId("caller-center");
            server.doDevCallbackReal("callback-center", "scheme", "library", null,
                    Collections.singleton("http://invalid.test/callback"));
            assertEquals(Arrays.asList("url-commit"), fixture.events);
            assertSame(caller, UserContext.getCurrent());
            assertEquals("caller-center", SystemAccessManager.getDefaultDCIdOverride());
            assertNull(ActionSessionManager.getCurrentSession());
        }
    }

    private Map<String, Object> callbackParams() {
        Map<String, Object> params = new HashMap<>();
        params.put("PSDEVCENTERID", "callback-center");
        params.put("PSDCMSPLATFORMID", "platform");
        params.put("PSDCMSPLATFORMNODEID", "node");
        return params;
    }

    private ModelServerSysUtilRuntimeBase scheduledServer(AtomicReference<Runnable> scheduled,
            AtomicReference<SysBackendTaskTransactionFixture> transactions, int outcome) throws Exception {
        IWebClient client = proxy(IWebClient.class, (object, method, args) -> {
            assertEquals("get", method.getName());
            ActionSession session = ActionSessionManager.getCurrentSessionMust();
            assertFalse(session.isIgnoreCheck());
            assertEquals("callback-center", SystemAccessManager.getDefaultDCIdOverride());
            if (outcome == 3) {
                return ActionSessionManager.execute(inner -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(transactions.get().future("url"));
                    return null;
                }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
            }
            if (outcome == 4) {
                ASFutureActionBase future = transactions.get().future("url");
                session.registerFutureAction(new ASFutureActionBase() {
                    @Override
                    public void commit() {
                        future.commit();
                        UserContext.setCurrent(null);
                        SystemAccessManager.setDefaultDCId("completion-center");
                        throw new IllegalStateException("completion failed");
                    }

                    @Override
                    public void rollback() {
                        future.rollback();
                    }
                });
                return null;
            }
            session.registerFutureAction(transactions.get().future("url"));
            UserContext.setCurrent(null);
            if (outcome == 1) throw new IllegalStateException("URL callback failed");
            return null;
        });
        IServiceSystemRuntimeBase runtime = proxy(IServiceSystemRuntimeBase.class, (object, method, args) -> {
            if ("log".equals(method.getName())) return null;
            if ("getDefaultWebClient".equals(method.getName())) return client;
            assertEquals("threadRun", method.getName());
            scheduled.set((Runnable)args[0]);
            return null;
        });
        ModelServerSysUtilRuntimeBase server = new ModelServerSysUtilRuntimeBase() {
            @Override
            public IServiceSystemRuntimeBase getSystemRuntime() {
                return runtime;
            }
        };
        field(server, "iSysCloudLogUtilRuntime",
                proxy(ISysCloudLogUtilRuntime.class, (object, method, args) -> null));
        field(server, "iPSDCMSPlatformService", proxy(IPSDCMSPlatformService.class, (object, method, args) -> {
            assertEquals("get", method.getName());
            PSDCMSPlatformDTO platform = new PSDCMSPlatformDTO();
            platform.setPSDCMSPlatformId("platform");
            platform.set("IPADDR", "invalid.test");
            return platform;
        }));
        field(server, "iPSDevSlnMSDeployService", proxy(IPSDevSlnMSDeployService.class, (object, method, args) -> {
            assertEquals("select", method.getName());
            return Collections.emptyList();
        }));
        field(server, "iPSDCMSPlatformNodeService", proxy(IPSDCMSPlatformNodeService.class, (object, method, args) -> {
            if ("get".equals(method.getName())) {
                PSDCMSPlatformNodeDTO node = new PSDCMSPlatformNodeDTO();
                node.setPSDCMSPlatformNodeId("node");
                node.setPSDCMSPlatformId("platform");
                return node;
            }
            assertEquals("restart", method.getName());
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(transactions.get().future("node"));
            assertEquals("callback-center", SystemAccessManager.getDefaultDCIdOverride());
            UserContext.setCurrent(null);
            if (outcome == 2 || outcome == 3) throw new IllegalStateException("Node callback failed");
            return null;
        }));
        return server;
    }

    private Server server() throws Exception {
        Server server = new Server();
        field(server, "iSysCloudLogUtilRuntime", proxy(ISysCloudLogUtilRuntime.class, (object, method, args) -> {
            assertEquals("sendConsoleMessage", method.getName());
            return null;
        }));
        return server;
    }

    private static void field(Object target, String name, Object value) throws Exception {
        Field field = ModelServerSysUtilRuntimeBase.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T)Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (object, method, args) -> {
            if ("toString".equals(method.getName())) return type.getSimpleName() + "-fixture";
            if ("hashCode".equals(method.getName())) return System.identityHashCode(object);
            if ("equals".equals(method.getName())) return object == args[0];
            return handler.invoke(object, method, args);
        });
    }
}
