package net.ibizsys.runtime.util;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import net.ibizsys.central.cloud.core.spring.rt.util.TransactionalUtil;
import net.ibizsys.central.dataentity.DataEntityRuntime;
import net.ibizsys.runtime.IDynaInstRuntime;
import net.ibizsys.runtime.security.IUserContext;

class A03TestExecuteOwnershipTest {
    private final ITransactionalUtil previous = ActionSessionManager.getTransactionalUtil();
    private final List<String> events = new ArrayList<>();
    private JdbcDataSource dataSource;
    private JdbcTemplate jdbc;
    private TrackingManager manager;
    private ObservedTransactions transactions;
    private Fixture runtime;

    @BeforeEach
    void createIsolatedDatabase() throws Exception {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:a03_test_execute_" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=1000");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table owned_records (id varchar(40) primary key)");
        manager = new TrackingManager(dataSource);
        transactions = new ObservedTransactions();
        ActionSessionManager.setTransactionalUtil(transactions);
        runtime = new Fixture();
        assertSame(DataEntityRuntime.class,
                Fixture.class.getMethod("testExecute", IAction.class, Object[].class).getDeclaringClass());
    }

    @AfterEach
    void cleanOnlyOwnedState() throws Throwable {
        try {
            ActionSessionManager.clearThreadState();
            manager.rollbackFailure = null;
            if (currentManualStatus() != null) transactions.rollback();
            DataEntityRuntimeHolder.clear();
            assertClean();
        } finally {
            ActionSessionManager.setTransactionalUtil(previous);
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("shutdown");
            }
        }
    }

    @Test
    void rejectedBeginLeavesOuterManualOwnerIntactUntilCommit() throws Throwable {
        assertRejectedBeginPreservesOuter(true);
    }

    @Test
    void rejectedBeginLeavesOuterManualOwnerIntactUntilRollback() throws Throwable {
        assertRejectedBeginPreservesOuter(false);
    }

    private void assertRejectedBeginPreservesOuter(boolean commit) throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        TransactionStatus owner = currentManualStatus();
        Object resource = TransactionSynchronizationManager.getResource(dataSource);
        jdbc.update("insert into owned_records values (?)", "outer");
        AtomicBoolean invoked = new AtomicBoolean();
        IllegalTransactionStateException rejected = assertThrows(IllegalTransactionStateException.class,
                () -> runtime.testExecute(args -> {
                    invoked.set(true);
                    return null;
                }, null));
        assertSame(transactions.beginFailure, rejected);
        assertEquals(0, rejected.getSuppressed().length);
        assertFalse(invoked.get());
        assertEquals(0, transactions.rollbacks);
        assertSame(owner, currentManualStatus());
        assertFalse(owner.isCompleted());
        assertFalse(owner.isRollbackOnly());
        assertSame(resource, TransactionSynchronizationManager.getResource(dataSource));
        assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
        assertEquals(0, committed("outer"));
        assertEquals(1, jdbc.queryForObject("select count(*) from owned_records", Integer.class));
        assertNull(ActionSessionManager.getCurrentSession());
        assertNull(DataEntityRuntimeHolder.peek());
        if (commit) transactions.commit();
        else transactions.rollback();
        assertTrue(owner.isCompleted());
        assertEquals(commit ? 1 : 0, committed("outer"));
        assertClean();
    }

    @Test
    void rejectedBeginPreservesBorrowedSessionContextAndParentLog() throws Throwable {
        ActionSession parent = borrowedSession();
        IActionSessionLog parentLog = parent.beginLog("parent", "existing");
        ActionSessionBackup context = parent.backup();
        Fixture previousRuntime = new Fixture();
        DataEntityRuntimeHolder.push(previousRuntime);
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        TransactionStatus owner = currentManualStatus();
        try {
            assertThrows(IllegalTransactionStateException.class, () -> runtime.testExecute(args -> {
                fail("Rejected begin cannot enter action");
                return null;
            }, null));
            assertSame(parent, ActionSessionManager.getCurrentSession());
            assertContext(context, parent);
            assertSame(parentLog, parent.endLog("parent complete"));
            assertSame(previousRuntime, DataEntityRuntimeHolder.peek());
            assertSame(owner, currentManualStatus());
            assertFalse(owner.isCompleted());
            transactions.commit();
        } finally {
            DataEntityRuntimeHolder.poll();
            ActionSessionManager.closeSession(false);
        }
        assertClean();
    }

    @Test
    void successfulOwnedTestAlwaysRollsBackDataAndFutureExactlyOnce() throws Throwable {
        Object token = new Object();
        Object[] supplied = { token };
        assertSame(token, runtime.testExecute(args -> {
            assertSame(supplied, args);
            assertSame(runtime, DataEntityRuntimeHolder.peek());
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            jdbc.update("insert into owned_records values (?)", "test");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future(null));
            assertEquals(0, committed("test"));
            return args[0];
        }, supplied));
        assertEquals(0, committed("test"));
        assertEquals(Arrays.asList("rollback"), events);
        assertEquals(1, transactions.rollbacks);
        assertEquals(1, runtime.polls);
        assertClean();
    }

    @Test
    void actionFailureRemainsExactAndOwnedDataRollsBack() throws Throwable {
        Exception original = new Exception("test action failed");
        assertSame(original, assertThrows(Throwable.class, () -> runtime.testExecute(args -> {
            jdbc.update("insert into owned_records values (?)", "test");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future(null));
            throw original;
        }, null)));
        assertEquals(0, original.getSuppressed().length);
        assertEquals(0, committed("test"));
        assertEquals(Arrays.asList("rollback"), events);
        assertClean();
    }

    @Test
    void callbackFailureRemainsExactWhileOwnedRollbackStillCompletes() throws Throwable {
        RuntimeException callback = new IllegalStateException("rollback callback failed");
        assertSame(callback, assertThrows(Throwable.class, () -> runtime.testExecute(args -> {
            jdbc.update("insert into owned_records values (?)", "test");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future(callback));
            return "unused";
        }, null)));
        assertEquals(0, committed("test"));
        assertEquals(Arrays.asList("rollback"), events);
        assertEquals(1, transactions.rollbacks);
        assertClean();
    }

    @Test
    void successfulActionSurfacesPhysicalRollbackFailure() throws Throwable {
        RuntimeException rollback = new IllegalStateException("failure after actual JDBC rollback");
        manager.rollbackFailure = rollback;
        assertSame(rollback, assertThrows(Throwable.class, () -> runtime.testExecute(args -> {
            jdbc.update("insert into owned_records values (?)", "test");
            return null;
        }, null)));
        assertEquals(0, committed("test"));
        assertClean();
    }

    @Test
    void originalActionRetainsEveryCallbackRollbackAndDataSourceCleanupFailure() throws Throwable {
        Exception original = new Exception("original action failure");
        RuntimeException callback = new IllegalArgumentException("callback failure");
        RuntimeException rollback = new IllegalStateException("failure after actual JDBC rollback");
        RuntimeException poll = new IllegalStateException("failure after data source restoration");
        manager.rollbackFailure = rollback;
        runtime.pollFailure = poll;
        assertSame(original, assertThrows(Throwable.class, () -> runtime.testExecute(args -> {
            jdbc.update("insert into owned_records values (?)", "test");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future(callback));
            throw original;
        }, null)));
        assertArrayEquals(new Throwable[] { callback, rollback, poll }, original.getSuppressed());
        assertEquals(0, committed("test"));
        assertEquals(Arrays.asList("rollback"), events);
        assertEquals(1, runtime.polls);
        assertClean();
    }

    @Test
    void successfulBorrowedTestRestoresContextAndWaitsForPhysicalRollback() throws Throwable {
        assertBorrowedContextRestored(false);
    }

    @Test
    void failingBorrowedTestRestoresContextAndWaitsForPhysicalRollback() throws Throwable {
        assertBorrowedContextRestored(true);
    }

    private void assertBorrowedContextRestored(boolean failAction) throws Throwable {
        ActionSession parent = borrowedSession();
        ActionSessionBackup backup = parent.backup();
        IUserContext user = parent.getUserContext(true);
        IActionSessionLog parentLog = parent.beginLog("parent", "existing");
        Exception original = new Exception("borrowed failure");
        IAction action = args -> {
            assertSame(parent, ActionSessionManager.getCurrentSession());
            parent.setDynaInstRuntime(null);
            parent.setChildDynaInstRuntime(null);
            parent.setIgnoreCheck(false);
            parent.setIgnoreTranslateEntityNestedDERsAfterProceed(false);
            parent.setEnableNestedDataLightMode(false);
            jdbc.update("insert into owned_records values (?)", "test");
            parent.registerFutureAction(future(null));
            if (failAction) throw original;
            return "result";
        };
        try {
            if (failAction) assertSame(original, assertThrows(Throwable.class, () -> runtime.testExecute(action, null)));
            else assertEquals("result", runtime.testExecute(action, null));
            assertSame(parent, ActionSessionManager.getCurrentSession());
            assertContext(backup, parent);
            assertSame(user, parent.getUserContext(true));
            assertSame(parentLog, parent.endLog("parent complete"));
            assertEquals(0, committed("test"));
            assertEquals(Arrays.asList("rollback"), events);
        } finally {
            ActionSessionManager.closeSession(true);
        }
        assertEquals(Arrays.asList("rollback"), events);
        assertClean();
    }

    @Test
    void automaticRequiredRefusalLeavesAutomaticOwnerToCommit() throws Throwable {
        assertAutomaticRefusal(false);
    }

    @Test
    void automaticRequiresNewRefusalLeavesAutomaticOwnerToCommit() throws Throwable {
        assertAutomaticRefusal(true);
    }

    private void assertAutomaticRefusal(boolean requiresNew) throws Throwable {
        IAction automatic = args -> {
            Object resource = TransactionSynchronizationManager.getResource(dataSource);
            jdbc.update("insert into owned_records values (?)", "automatic");
            IllegalTransactionStateException rejected = assertThrows(IllegalTransactionStateException.class,
                    () -> runtime.testExecute(inner -> {
                        fail("Automatic invocation cannot begin a manual test transaction");
                        return null;
                    }, null));
            assertSame(transactions.beginFailure, rejected);
            assertEquals(0, rejected.getSuppressed().length);
            assertEquals(0, transactions.rollbacks);
            assertNull(currentManualStatus());
            assertSame(resource, TransactionSynchronizationManager.getResource(dataSource));
            assertEquals(0, committed("automatic"));
            assertNull(ActionSessionManager.getCurrentSession());
            return "owner";
        };
        assertEquals("owner", requiresNew ? transactions.required_new(automatic, null)
                : transactions.required(automatic, null));
        assertEquals(1, committed("automatic"));
        assertClean();
    }

    @Test
    void failedDataSourcePushDoesNotPopTheCallersHolderOrBegin() throws Throwable {
        Fixture previousRuntime = new Fixture();
        DataEntityRuntimeHolder.push(previousRuntime);
        RuntimeException failure = new IllegalStateException("push failed before mutation");
        runtime.pushFailure = failure;
        try {
            assertSame(failure, assertThrows(Throwable.class, () -> runtime.testExecute(args -> null, null)));
            assertSame(previousRuntime, DataEntityRuntimeHolder.peek());
            assertEquals(0, runtime.polls);
            assertEquals(0, transactions.rollbacks);
            assertNull(currentManualStatus());
            assertNull(ActionSessionManager.getCurrentSession());
        } finally {
            DataEntityRuntimeHolder.poll();
        }
        assertClean();
    }

    @Test
    void sameWorkerHandlesFailedBeginCallbackFailureAndIndependentRequest() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            worker.submit(() -> {
                try {
                    assertRejectedBeginPreservesOuter(false);
                    RuntimeException callback = new IllegalStateException("worker callback");
                    assertSame(callback, assertThrows(Throwable.class, () -> runtime.testExecute(args -> {
                        jdbc.update("insert into owned_records values (?)", "test");
                        ActionSessionManager.getCurrentSessionMust().registerFutureAction(future(callback));
                        return null;
                    }, null)));
                    assertClean();
                    transactions.required(args -> {
                        jdbc.update("insert into owned_records values (?)", "independent");
                        return null;
                    }, null);
                    assertEquals(1, committed("independent"));
                    assertEquals(0, committed("test"));
                    assertClean();
                } catch (Throwable failure) {
                    throw new AssertionError("same worker replay failed", failure);
                }
            }).get(15, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private ActionSession borrowedSession() {
        ActionSession session = ActionSessionManager.openSession("parent");
        session.setSessionId("parent-session");
        session.setDynaInstRuntime(proxy(IDynaInstRuntime.class));
        session.setChildDynaInstRuntime(proxy(IDynaInstRuntime.class));
        session.setUserContext(proxy(IUserContext.class));
        session.setIgnoreCheck(true);
        session.setIgnoreTranslateEntityNestedDERsAfterProceed(true);
        session.setEnableNestedDataLightMode(true);
        return session;
    }

    private static <T> T proxy(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
                (object, method, args) -> {
                    switch (method.getName()) {
                    case "toString": return type.getSimpleName() + "@" + System.identityHashCode(object);
                    case "hashCode": return System.identityHashCode(object);
                    case "equals": return object == args[0];
                    default: return null;
                    }
                }));
    }

    private static void assertContext(ActionSessionBackup expected, ActionSession actual) {
        assertEquals(expected.getSessionId(), actual.getSessionId());
        assertSame(expected.getDynaInstRuntime(), actual.getDynaInstRuntime());
        assertSame(expected.getChildDynaInstRuntime(), actual.getChildDynaInstRuntime());
        assertEquals(expected.isIgnoreCheck(), actual.isIgnoreCheck());
        assertEquals(expected.isIgnoreTranslateEntityNestedDERsAfterProceed(),
                actual.isIgnoreTranslateEntityNestedDERsAfterProceed());
        assertEquals(expected.isEnableNestedDataLightMode(), actual.isEnableNestedDataLightMode());
    }

    private ASFutureActionBase future(RuntimeException failure) {
        return new ASFutureActionBase() {
            @Override
            public void commit() {
                fail("Test execution cannot commit its future");
            }

            @Override
            public void rollback() {
                events.add("rollback");
                if (failure != null) throw failure;
            }
        };
    }

    private int committed(String id) throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("select count(*) from owned_records where id = ?")) {
            statement.setString(1, id);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getInt(1);
            }
        }
    }

    private static TransactionStatus currentManualStatus() throws Exception {
        Field field = TransactionalUtil.class.getDeclaredField("transactionStack");
        field.setAccessible(true);
        Deque<?> stack = (Deque<?>) ((ThreadLocal<?>) field.get(null)).get();
        if (stack == null || stack.isEmpty()) return null;
        Object context = stack.peek();
        Field status = context.getClass().getDeclaredField("status");
        status.setAccessible(true);
        return (TransactionStatus) status.get(context);
    }

    private void assertClean() throws Exception {
        assertNull(ActionSessionManager.getCurrentSession());
        assertNull(DataEntityRuntimeHolder.peek());
        assertNull(currentManualStatus());
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
        assertTrue(TransactionSynchronizationManager.getResourceMap().isEmpty());
    }

    private final class ObservedTransactions extends TransactionalUtil {
        private int rollbacks;
        private Throwable beginFailure;

        @Override
        public DataSourceTransactionManager getRealPlatformTransactionManager() {
            return manager;
        }

        @Override
        public void begin(int propagation, int isolation) throws Throwable {
            try {
                super.begin(propagation, isolation);
            } catch (Throwable failure) {
                beginFailure = failure;
                throw failure;
            }
        }

        @Override
        public void rollback() throws Throwable {
            rollbacks++;
            super.rollback();
        }
    }

    private static final class TrackingManager extends DataSourceTransactionManager {
        private RuntimeException rollbackFailure;

        TrackingManager(JdbcDataSource source) {
            super(source);
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            super.doRollback(status);
            if (rollbackFailure != null) throw rollbackFailure;
        }
    }

    private static final class Fixture extends DataEntityRuntime {
        private int polls;
        private RuntimeException pushFailure;
        private RuntimeException pollFailure;

        @Override
        protected void prepare() { }

        @Override
        public String getName() {
            return "owned-test";
        }

        @Override
        protected void onPushDataSource() {
            if (pushFailure != null) throw pushFailure;
            super.onPushDataSource();
        }

        @Override
        protected void onPollDataSource() {
            super.onPollDataSource();
            polls++;
            if (pollFailure != null) throw pollFailure;
        }
    }
}
