package net.ibizsys.runtime.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import net.ibizsys.central.cloud.core.spring.rt.util.TransactionalUtil;

class ActionSessionAfterCommitOutcomeTest {
    private final ITransactionalUtil previous = ActionSessionManager.getTransactionalUtil();
    private final List<String> events = new ArrayList<>();
    private JdbcDataSource dataSource;
    private JdbcTemplate jdbc;
    private TransactionalUtil transactions;

    @BeforeEach
    void createPrivateDatabase() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:a03_aftercommit_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table owned_records (id int primary key)");
        installTransactions(new DataSourceTransactionManager(dataSource));
    }

    @AfterEach
    void restoreTransactionsAndDropPrivateDatabase() throws Exception {
        ActionSessionManager.setTransactionalUtil(previous);
        try {
            assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertTrue(TransactionSynchronizationManager.getResourceMap().isEmpty());
        } finally {
            try (Connection connection = dataSource.getConnection();
                    Statement statement = connection.createStatement()) {
                statement.execute("shutdown");
            }
        }
    }

    @Test
    void afterCommitFailureCommitsFuturesAndRestoresTheParentsPendingList() {
        ActionSession session = new ActionSession();
        session.setInTransaction(true);
        session.registerFutureAction(future("parent", null, null));
        IllegalStateException original = new IllegalStateException("afterCommit observer failed");

        assertSame(original, assertThrows(IllegalStateException.class, () -> session.execute(args -> {
            insertAndRegisterFuture(session, null, null);
            failAfterCommit(original);
            return "committed";
        }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW)));

        assertEquals(1, committedRows());
        assertEquals(Arrays.asList("after-commit", "future-commit"), events);
        assertEquals(0, original.getSuppressed().length);
        assertTrue(session.isInTransaction());
        session.close(false);
        assertEquals(Arrays.asList("after-commit", "future-commit", "parent-rollback"), events);
    }

    @Test
    void afterCommitErrorStillPreservesTheCommittedOutcomeAndOriginalError() {
        ActionSession session = new ActionSession();
        AssertionError original = new AssertionError("afterCommit observer error");

        assertSame(original, assertThrows(AssertionError.class, () -> session.execute(args -> {
            insertAndRegisterFuture(session, null, null);
            failAfterCommit(original);
            return null;
        }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW)));

        assertEquals(1, committedRows());
        assertEquals(Arrays.asList("after-commit", "future-commit"), events);
        assertFalse(session.isInTransaction());
        session.close(false);
        assertEquals(Arrays.asList("after-commit", "future-commit"), events);
    }

    @Test
    void futureCommitFailureIsSuppressedOnTheOriginalAfterCommitFailure() {
        ActionSession session = new ActionSession();
        IllegalStateException original = new IllegalStateException("afterCommit observer failed");
        AssertionError secondary = new AssertionError("future commit failed");

        Throwable actual = assertThrows(Throwable.class, () -> session.execute(args -> {
            insertAndRegisterFuture(session, secondary, null);
            failAfterCommit(original);
            return null;
        }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW));

        assertSame(original, actual);
        assertEquals(1, actual.getSuppressed().length);
        assertSame(secondary, actual.getSuppressed()[0]);
        assertEquals(1, committedRows());
        assertEquals(Arrays.asList("after-commit", "future-commit"), events);
        session.close(false);
        assertEquals(Arrays.asList("after-commit", "future-commit"), events);
    }

    @Test
    void beforeCommitFailureRollsBackTheRowAndFutures() {
        ActionSession session = new ActionSession();
        IllegalStateException original = new IllegalStateException("beforeCommit observer failed");

        assertSame(original, assertThrows(IllegalStateException.class, () -> session.execute(args -> {
            insertAndRegisterFuture(session, null, null);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    throw original;
                }
            });
            return null;
        }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW)));

        assertEquals(0, committedRows());
        assertEquals(Arrays.asList("future-rollback"), events);
        assertEquals(0, original.getSuppressed().length);
    }

    @Test
    void actionFailureKeepsBothRealTransactionRollbackAndFutureRollbackErrors() {
        IllegalStateException transactionRollback = new IllegalStateException("transaction rollback failed");
        installTransactions(new DataSourceTransactionManager(dataSource) {
            @Override
            protected void doRollback(DefaultTransactionStatus status) {
                super.doRollback(status);
                throw transactionRollback;
            }
        });
        ActionSession session = new ActionSession();
        Exception original = new Exception("action failed");
        AssertionError futureRollback = new AssertionError("future rollback failed");

        Throwable actual = assertThrows(Throwable.class, () -> session.execute(args -> {
            insertAndRegisterFuture(session, null, futureRollback);
            throw original;
        }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW));

        assertSame(original, actual);
        assertEquals(2, actual.getSuppressed().length);
        assertSame(transactionRollback, actual.getSuppressed()[0]);
        assertSame(futureRollback, actual.getSuppressed()[1]);
        assertEquals(0, committedRows());
        assertEquals(Arrays.asList("future-rollback"), events);
        assertFalse(session.isInTransaction());
    }

    @Test
    void rollbackOnlyOutcomeStillRunsRollbackFuturesAndPreservesTheirFailure() {
        ActionSession session = new ActionSession();
        IllegalStateException secondary = new IllegalStateException("future rollback failed");

        Throwable actual = assertThrows(UnexpectedRollbackException.class, () -> session.execute(args -> {
            insertAndRegisterFuture(session, null, secondary);
            assertThrows(IllegalStateException.class, () -> transactions.required(inner -> {
                throw new IllegalStateException("participating action failed");
            }, null));
            return null;
        }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW));

        assertEquals(1, actual.getSuppressed().length);
        assertSame(secondary, actual.getSuppressed()[0]);
        assertEquals(0, committedRows());
        assertEquals(Arrays.asList("future-rollback"), events);
    }

    @Test
    void normalCommitRetainsItsResultAndCommitsFuturesOnce() throws Throwable {
        ActionSession session = new ActionSession();

        assertEquals("committed", session.execute(args -> {
            insertAndRegisterFuture(session, null, null);
            return "committed";
        }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW));

        assertEquals(1, committedRows());
        assertEquals(Arrays.asList("future-commit"), events);
        session.close(false);
        assertEquals(Arrays.asList("future-commit"), events);
    }

    private void installTransactions(DataSourceTransactionManager manager) {
        transactions = new TransactionalUtil() {
            @Override
            protected DataSourceTransactionManager getRealPlatformTransactionManager() {
                return manager;
            }
        };
        ActionSessionManager.setTransactionalUtil(transactions);
    }

    private void insertAndRegisterFuture(ActionSession session, Throwable commitFailure, Throwable rollbackFailure) {
        assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
        jdbc.update("insert into owned_records values (?)", 1);
        session.registerFutureAction(future("future", commitFailure, rollbackFailure));
    }

    private ASFutureActionBase future(String name, Throwable commitFailure, Throwable rollbackFailure) {
        return new ASFutureActionBase() {
            @Override
            public void commit() {
                events.add(name + "-commit");
                rethrow(commitFailure);
            }

            @Override
            public void rollback() {
                events.add(name + "-rollback");
                rethrow(rollbackFailure);
            }
        };
    }

    private void failAfterCommit(Throwable failure) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                events.add("after-commit");
                rethrow(failure);
            }
        });
    }

    private static void rethrow(Throwable failure) {
        if (failure instanceof Error) throw (Error) failure;
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
    }

    private int committedRows() {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("select count(*) from owned_records");
                ResultSet result = statement.executeQuery()) {
            result.next();
            return result.getInt(1);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }
}
