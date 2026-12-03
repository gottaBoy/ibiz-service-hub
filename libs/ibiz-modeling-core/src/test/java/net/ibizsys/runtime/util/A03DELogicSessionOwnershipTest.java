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
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import net.ibizsys.central.cloud.core.spring.rt.util.TransactionalUtil;
import net.ibizsys.central.dataentity.logic.DELogicSession;

class A03DELogicSessionOwnershipTest {
    private final ITransactionalUtil previous = ActionSessionManager.getTransactionalUtil();
    private final List<String> events = new ArrayList<>();
    private JdbcDataSource dataSource;
    private JdbcTemplate jdbc;
    private FailureManager manager;
    private DataSourceTransactionManager configuredManager;
    private ObservedUtility transactions;
    private DELogicSession logic;

    @BeforeEach
    void createOwnedDatabase() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:a03_logic_owner_" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=1000");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table owned_records (id varchar(40) primary key)");
        manager = new FailureManager(dataSource);
        configuredManager = manager;
        transactions = new ObservedUtility();
        ActionSessionManager.setTransactionalUtil(transactions);
        logic = new DELogicSession(null);
    }

    @AfterEach
    void restoreOnlyOwnedState() throws Throwable {
        try {
            ActionSessionManager.setTransactionalUtil(transactions);
            configuredManager = manager;
            manager.rollbackFailure = null;
            manager.participationFailure = null;
            ActionSessionManager.clearThreadState();
            for (int remaining = 8; currentStatus() != null && remaining > 0; remaining--) transactions.rollback();
            DELogicSession.setCurrent(null);
            assertClean();
        } finally {
            ActionSessionManager.setTransactionalUtil(previous);
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("shutdown");
            }
        }
    }

    @Test
    void afterCommitFailureThenClosePreservesOuterCommit() throws Throwable {
        assertCompletionFailure("after-commit", true, false);
    }

    @Test
    void afterCommitFailureThenClosePreservesOuterRollback() throws Throwable {
        assertCompletionFailure("after-commit", false, false);
    }

    @Test
    void rollbackCallbackFailureThenClosePreservesOuterCommit() throws Throwable {
        assertCompletionFailure("rollback-callback", true, false);
    }

    @Test
    void rollbackCallbackFailureThenClosePreservesOuterRollback() throws Throwable {
        assertCompletionFailure("rollback-callback", false, false);
    }

    @Test
    void physicalRollbackFailureThenClosePreservesOuterCommit() throws Throwable {
        assertCompletionFailure("physical-rollback", true, false);
    }

    @Test
    void physicalRollbackFailureThenClosePreservesOuterRollback() throws Throwable {
        assertCompletionFailure("physical-rollback", false, false);
    }

    @Test
    void commitCallbackFailureThenClosePreservesOuterAndOriginalFailure() throws Throwable {
        assertCompletionFailure("commit-callback", true, false);
    }

    @Test
    void closeCommitFailureStopsAndRepeatedCloseCannotReachOuter() throws Throwable {
        assertCompletionFailure("after-commit", true, true);
    }

    @Test
    void closeRollbackFailureStopsAndRepeatedCloseCannotReachOuter() throws Throwable {
        assertCompletionFailure("rollback-callback", false, true);
    }

    private void assertCompletionFailure(String kind, boolean outerCommit, boolean completeViaClose) throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        TransactionStatus outer = currentStatus();
        Object outerResource = TransactionSynchronizationManager.getResource(dataSource);
        insert("outer");
        registerFuture("outer", null);
        logic.beginTrans(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        TransactionStatus inner = currentStatus();
        assertNotSame(outer, inner);
        insert("inner");
        RuntimeException original = new IllegalStateException(kind);
        registerFuture("inner", kind.endsWith("callback") ? original : null);
        if (kind.equals("after-commit")) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    throw original;
                }
            });
        }
        if (kind.equals("physical-rollback")) manager.rollbackFailure = original;
        boolean commit = kind.equals("after-commit") || kind.equals("commit-callback");
        if (completeViaClose) logic.close(commit);
        else assertSame(original, assertThrows(Throwable.class, () -> {
            if (commit) logic.commitTrans();
            else logic.rollbackTrans();
        }));
        manager.rollbackFailure = null;
        assertTrue(inner.isCompleted());
        assertOuterPending(outer, outerResource);
        int completions = transactions.completions.get();
        logic.close(false);
        logic.close(true);
        assertEquals(completions, transactions.completions.get(), "Consumed logic frame cannot complete the outer owner");
        assertOuterPending(outer, outerResource);
        assertEquals(commit ? 1 : 0, committed("inner"));
        assertEquals(kind.equals("physical-rollback") ? new ArrayList<String>()
                : Arrays.asList(commit ? "inner-commit" : "inner-rollback"), events);
        if (outerCommit) transactions.commit();
        else transactions.rollback();
        assertEquals(outerCommit ? 1 : 0, committed("outer"));
        assertEquals(commit ? 1 : 0, committed("inner"));
        assertEquals(outerCommit ? "outer-commit" : "outer-rollback", events.get(events.size() - 1));
        assertEquals(kind.equals("physical-rollback") ? 1 : 2, events.size());
        assertClean();
    }

    @Test
    void participatingRequiredCommitFailureConsumesOnlyItsManualContext() throws Throwable {
        assertParticipatingFailure(true);
    }

    @Test
    void participatingRequiredRollbackFailureConsumesOnlyItsManualContext() throws Throwable {
        assertParticipatingFailure(false);
    }

    private void assertParticipatingFailure(boolean commit) throws Throwable {
        TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
        try {
            Object resource = TransactionSynchronizationManager.getResource(dataSource);
            logic.beginTrans(ITransactionalUtil.PROPAGATION_REQUIRED);
            TransactionStatus participating = currentStatus();
            assertFalse(participating.isNewTransaction());
            insert("participant");
            registerFuture("participant", null);
            if (commit) participating.setRollbackOnly();
            RuntimeException original = new IllegalStateException("participating rollback-only marker failed");
            manager.participationFailure = original;
            assertSame(original, assertThrows(Throwable.class, () -> {
                if (commit) logic.commitTrans();
                else logic.rollbackTrans();
            }));
            manager.participationFailure = null;
            assertTrue(participating.isCompleted());
            assertFalse(external.isCompleted());
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertSame(resource, TransactionSynchronizationManager.getResource(dataSource));
            assertNull(currentStatus());
            assertEquals(0, committed("participant"));
            assertTrue(events.isEmpty());
            int completions = transactions.completions.get();
            logic.close(false);
            assertEquals(completions, transactions.completions.get());
            assertSame(resource, TransactionSynchronizationManager.getResource(dataSource));
            manager.rollback(external);
            assertEquals(0, committed("participant"));
            assertEquals(Arrays.asList("participant-rollback"), events);
            assertClean();
        } finally {
            manager.participationFailure = null;
            if (!external.isCompleted()) manager.rollback(external);
        }
    }

    @Test
    void differentUtilityInstanceRefusesAndRetainsTheOwnedFrame() throws Throwable {
        beginOuterAndInner();
        TransactionStatus inner = currentStatus();
        Object resource = TransactionSynchronizationManager.getResource(dataSource);
        ObservedUtility replacement = new ObservedUtility();
        ActionSessionManager.setTransactionalUtil(replacement);
        try {
            assertThrows(IllegalStateException.class, logic::commitTrans);
            logic.close(false);
            assertEquals(0, replacement.completions.get());
            assertSame(inner, currentStatus());
            assertFalse(inner.isCompleted());
            assertSame(resource, TransactionSynchronizationManager.getResource(dataSource));
        } finally {
            ActionSessionManager.setTransactionalUtil(transactions);
        }
        logic.rollbackTrans();
        finishOuterCommit();
    }

    @Test
    void configuredManagerRefusalKeepsTheFrameForAValidRetry() throws Throwable {
        beginOuterAndInner();
        TransactionStatus inner = currentStatus();
        JdbcDataSource other = new JdbcDataSource();
        other.setURL("jdbc:h2:mem:a03_logic_wrong_" + UUID.randomUUID());
        configuredManager = new DataSourceTransactionManager(other);
        try {
            assertThrows(IllegalTransactionStateException.class, logic::commitTrans);
            logic.close(false);
            assertSame(inner, currentStatus());
            assertFalse(inner.isCompleted());
        } finally {
            configuredManager = manager;
        }
        logic.rollbackTrans();
        finishOuterCommit();
    }

    @Test
    void anotherThreadRefusesBeforeCallingTheUtilityAndRetainsTheFrame() throws Exception {
        try {
            beginOuterAndInner();
            TransactionStatus inner = currentStatus();
            int before = transactions.completions.get();
            ExecutorService worker = Executors.newSingleThreadExecutor();
            try {
                worker.submit(() -> {
                    assertThrows(IllegalStateException.class, logic::rollbackTrans);
                    logic.close(false);
                    assertEquals(before, transactions.completions.get());
                }).get(10, TimeUnit.SECONDS);
            } finally {
                worker.shutdownNow();
                assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            }
            assertSame(inner, currentStatus());
            assertFalse(inner.isCompleted());
            logic.rollbackTrans();
            finishOuterCommit();
        } catch (Throwable failure) {
            throw new AssertionError("thread ownership replay failed", failure);
        }
    }

    @Test
    void foreignTopTokenRefusesAndCannotCompleteAnotherOwnersStatus() throws Throwable {
        beginOuterAndInner();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        TransactionStatus foreign = currentStatus();
        Object resource = TransactionSynchronizationManager.getResource(dataSource);
        insert("foreign");
        int before = transactions.completions.get();
        assertThrows(IllegalStateException.class, logic::rollbackTrans);
        logic.close(false);
        assertEquals(before, transactions.completions.get());
        assertSame(foreign, currentStatus());
        assertFalse(foreign.isCompleted());
        assertSame(resource, TransactionSynchronizationManager.getResource(dataSource));
        assertEquals(0, committed("foreign"));
        transactions.commit();
        assertEquals(1, committed("foreign"));
        logic.rollbackTrans();
        finishOuterCommit();
    }

    @Test
    void failedNestedBeginKeepsThePreviouslyOwnedInnerFrame() throws Throwable {
        beginOuterAndInner();
        TransactionStatus inner = currentStatus();
        assertThrows(IllegalTransactionStateException.class,
                () -> logic.beginTrans(ITransactionalUtil.PROPAGATION_REQUIRED));
        assertSame(inner, currentStatus());
        logic.rollbackTrans();
        logic.close(false);
        finishOuterCommit();
    }

    @Test
    void failedFirstBeginNeverOwnsTheExistingManualOuter() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        TransactionStatus outer = currentStatus();
        Object resource = TransactionSynchronizationManager.getResource(dataSource);
        insert("outer");
        assertThrows(IllegalTransactionStateException.class,
                () -> logic.beginTrans(ITransactionalUtil.PROPAGATION_REQUIRED));
        int before = transactions.completions.get();
        logic.close(false);
        assertEquals(before, transactions.completions.get());
        assertOuterPending(outer, resource);
        finishOuterCommit();
    }

    @Test
    void utilityWithoutTokenHookRefusesBeforeBegin() throws Throwable {
        AtomicInteger begins = new AtomicInteger();
        ITransactionalUtil legacy = (ITransactionalUtil) Proxy.newProxyInstance(ITransactionalUtil.class.getClassLoader(),
                new Class<?>[] { ITransactionalUtil.class }, (proxy, method, args) -> {
                    if (method.getName().equals("begin")) begins.incrementAndGet();
                    return null;
                });
        ActionSessionManager.setTransactionalUtil(legacy);
        try {
            assertThrows(IllegalStateException.class, () -> logic.beginTrans(ITransactionalUtil.PROPAGATION_REQUIRED));
            assertEquals(0, begins.get());
            logic.close(false);
        } finally {
            ActionSessionManager.setTransactionalUtil(transactions);
        }
        assertClean();
    }

    @Test
    void automaticInvocationRefusalDoesNotDiscardTheManualFrame() throws Throwable {
        beginOuterAndInner();
        TransactionStatus inner = currentStatus();
        transactions.required(args -> {
            assertThrows(IllegalTransactionStateException.class, logic::rollbackTrans);
            logic.close(false);
            assertSame(inner, currentStatus());
            assertFalse(inner.isCompleted());
            return null;
        }, null);
        logic.rollbackTrans();
        finishOuterCommit();
    }

    @Test
    void successfulCloseCompletesOnlyItsMultipleOwnedRequiresNewFrames() throws Throwable {
        beginOuterAndInner();
        insert("first");
        logic.beginTrans(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        insert("second");
        logic.close(true);
        assertEquals(1, committed("first"));
        assertEquals(1, committed("second"));
        assertEquals(0, committed("outer"));
        finishOuterCommit();
    }

    @Test
    void tokenGetterIsOpaqueStableAndDoesNotMutateTheStatus() throws Throwable {
        java.lang.reflect.Method hook = TransactionalUtil.class.getMethod("getCurrentManualTransactionToken");
        assertNull(hook.invoke(transactions));
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        TransactionStatus status = currentStatus();
        Object resource = TransactionSynchronizationManager.getResource(dataSource);
        Object token = hook.invoke(transactions);
        assertNotNull(token);
        assertEquals(0, token.getClass().getFields().length);
        assertSame(token, hook.invoke(transactions));
        assertSame(status, currentStatus());
        assertFalse(status.isCompleted());
        assertSame(resource, TransactionSynchronizationManager.getResource(dataSource));
        transactions.rollback();
        assertNull(hook.invoke(transactions));
        assertClean();
    }

    @Test
    void sameWorkerCanCompleteFailedInnerCloseAndThenIndependentWork() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            worker.submit(() -> {
                try {
                    assertCompletionFailure("rollback-callback", false, false);
                    transactions.required(args -> {
                        insert("independent");
                        return null;
                    }, null);
                    assertEquals(1, committed("independent"));
                    assertClean();
                } catch (Throwable failure) {
                    throw new AssertionError("same worker ownership replay failed", failure);
                }
            }).get(15, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private void beginOuterAndInner() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        insert("outer");
        logic.beginTrans(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
    }

    private void finishOuterCommit() throws Throwable {
        assertEquals(0, committed("outer"));
        transactions.commit();
        assertEquals(1, committed("outer"));
        assertClean();
    }

    private void assertOuterPending(TransactionStatus outer, Object resource) throws Exception {
        assertSame(outer, currentStatus());
        assertFalse(outer.isCompleted());
        assertFalse(outer.isRollbackOnly());
        assertSame(resource, TransactionSynchronizationManager.getResource(dataSource));
        assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
        assertEquals(0, committed("outer"));
        assertEquals(1, jdbc.queryForObject("select count(*) from owned_records where id = 'outer'", Integer.class));
    }

    private void registerFuture(String name, RuntimeException failure) throws Throwable {
        ActionSessionManager.executeSession("physical-" + name, args -> {
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(new ASFutureActionBase() {
                @Override
                public void commit() {
                    events.add(name + "-commit");
                    if (failure != null) throw failure;
                }

                @Override
                public void rollback() {
                    events.add(name + "-rollback");
                    if (failure != null) throw failure;
                }
            });
            return null;
        }, null);
    }

    private void insert(String id) {
        jdbc.update("insert into owned_records values (?)", id);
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

    private static TransactionStatus currentStatus() throws Exception {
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
        assertNull(currentStatus());
        assertNull(ActionSessionManager.getCurrentSession());
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
        assertTrue(TransactionSynchronizationManager.getResourceMap().isEmpty());
    }

    private final class ObservedUtility extends TransactionalUtil {
        private final AtomicInteger completions = new AtomicInteger();

        @Override
        public DataSourceTransactionManager getRealPlatformTransactionManager() {
            return configuredManager;
        }

        @Override
        public void commit() throws Throwable {
            completions.incrementAndGet();
            super.commit();
        }

        @Override
        public void rollback() throws Throwable {
            completions.incrementAndGet();
            super.rollback();
        }
    }

    private static final class FailureManager extends DataSourceTransactionManager {
        private RuntimeException rollbackFailure;
        private RuntimeException participationFailure;

        FailureManager(JdbcDataSource source) {
            super(source);
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            super.doRollback(status);
            if (rollbackFailure != null) throw rollbackFailure;
        }

        @Override
        protected void doSetRollbackOnly(DefaultTransactionStatus status) {
            super.doSetRollbackOnly(status);
            if (participationFailure != null) throw participationFailure;
        }
    }
}
