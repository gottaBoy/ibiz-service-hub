package net.ibizsys.runtime.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.NestedTransactionNotSupportedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import net.ibizsys.central.cloud.core.spring.rt.util.TransactionalUtil;

class A03ManualTransactionCompletionTest {
    private final ITransactionalUtil previous = ActionSessionManager.getTransactionalUtil();
    private final List<String> events = new ArrayList<>();
    private JdbcDataSource dataSource;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private TransactionalUtil transactions;

    @BeforeEach
    void createOwnedDatabase() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:a03_manual_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=1000");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table owned_records (id varchar(40) primary key)");
        install(new DataSourceTransactionManager(dataSource));
    }

    @AfterEach
    void restoreAndDropOwnedDatabase() throws Throwable {
        try {
            ActionSessionManager.clearThreadState();
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                try {
                    transactions.rollback();
                } catch (IllegalStateException ignored) {
                    // Tests that own an external status explicitly complete it in their own finally.
                }
            }
            assertClean();
        } finally {
            ActionSessionManager.setTransactionalUtil(previous);
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("shutdown");
            }
        }
    }

    @Test
    void manualRequiresNewSuspendsAndCommitsBeforeOuterRollback() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        jdbc.update("insert into owned_records values (?)", "outer");
        Object outer = TransactionSynchronizationManager.getResource(dataSource);
        assertEquals("inner", transactions.required_new(args -> {
            assertNotSame(outer, TransactionSynchronizationManager.getResource(dataSource));
            jdbc.update("insert into owned_records values (?)", "inner");
            return "inner";
        }, null));
        assertSame(outer, TransactionSynchronizationManager.getResource(dataSource));
        assertEquals(1, committed("inner"));
        assertEquals(0, committed("outer"));
        transactions.rollback();
        assertEquals(0, committed("outer"));
        assertEquals(1, committed("inner"));
    }

    @Test
    void manualRequiredAndMandatoryParticipateAndNeverRefusesBeforeAction() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        Object outer = TransactionSynchronizationManager.getResource(dataSource);
        for (boolean mandatory : new boolean[] {false, true}) {
            IAction action = args -> {
                assertSame(outer, TransactionSynchronizationManager.getResource(dataSource));
                jdbc.update("insert into owned_records values (?)", mandatory ? "mandatory" : "required");
                return "joined";
            };
            assertEquals("joined", mandatory ? transactions.mandatory(action, null) : transactions.required(action, null));
        }
        AtomicBoolean ran = new AtomicBoolean();
        assertThrows(IllegalTransactionStateException.class, () -> transactions.never(args -> {
            ran.set(true);
            return null;
        }, null));
        assertFalse(ran.get());
        transactions.commit();
        assertEquals(1, committed("required"));
        assertEquals(1, committed("mandatory"));
    }

    @Test
    void requiredFailureMarksTheManualTransactionRollbackOnly() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        Exception original = new Exception("participating action failed");
        assertSame(original, assertThrows(Throwable.class, () -> transactions.required(args -> {
            jdbc.update("insert into owned_records values (?)", "required");
            throw original;
        }, null)));
        assertThrows(UnexpectedRollbackException.class, transactions::commit);
        assertEquals(0, committed("required"));
        assertClean();
        assertThrows(IllegalStateException.class, transactions::commit);
    }

    @Test
    void mandatoryWithoutTransactionRefusesAndNeverWithoutTransactionRuns() throws Throwable {
        AtomicBoolean ran = new AtomicBoolean();
        assertThrows(IllegalTransactionStateException.class, () -> transactions.mandatory(args -> {
            ran.set(true);
            return null;
        }, null));
        assertFalse(ran.get());
        assertEquals("none", transactions.never(args -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return "none";
        }, null));
    }

    @Test
    void manuallyBegunTransactionOutlivesOwnedScopeWithoutPrematureFutureCommit() throws Throwable {
        for (boolean commit : new boolean[] {false, true}) {
            String id = commit ? "commit" : "rollback";
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            assertEquals(id, ActionSessionManager.executeSession("owned", args -> {
                jdbc.update("insert into owned_records values (?)", id);
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(future(id));
                return id;
            }, null));
            assertNull(ActionSessionManager.getCurrentSession());
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(0, committed(id));
            assertEquals(commit ? Arrays.asList("rollback-rollback") : Arrays.asList(), events);
            if (commit) transactions.commit();
            else transactions.rollback();
            assertEquals(commit ? 1 : 0, committed(id));
        }
        assertEquals(Arrays.asList("rollback-rollback", "commit-commit"), events);
    }

    @Test
    void manualBeginInsideOwnedScopeKeepsPhysicalCompletionWithManualOwner() throws Throwable {
        ActionSessionManager.executeSession("owned", args -> {
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            jdbc.update("insert into owned_records values (?)", "inside");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("inside"));
            return null;
        }, null);
        assertTrue(events.isEmpty());
        assertEquals(0, committed("inside"));
        transactions.commit();
        assertEquals(1, committed("inside"));
        assertEquals(Arrays.asList("inside-commit"), events);
    }

    @Test
    void manualRollbackInsideOwnedScopeCannotLaterCommitItsFutures() throws Throwable {
        ActionSessionManager.executeSession("manual", args -> {
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            jdbc.update("insert into owned_records values (?)", "manual");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("manual"));
            transactions.rollback();
            return null;
        }, null);
        assertEquals(0, committed("manual"));
        assertEquals(Arrays.asList("manual-rollback"), events);
    }

    @Test
    void externalRollbackInsideOwnedScopeCannotLaterCommitItsFutures() throws Throwable {
        TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
        try {
            ActionSessionManager.executeSession("external", args -> {
                jdbc.update("insert into owned_records values (?)", "external");
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("external"));
                manager.rollback(external);
                return null;
            }, null);
            assertEquals(0, committed("external"));
            assertEquals(Arrays.asList("external-rollback"), events);
        } finally {
            if (!external.isCompleted()) manager.rollback(external);
        }
    }

    @Test
    void unregisterAndReplaceKeepTheirMeaningForPhysicallyDeferredFutures() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSessionManager.executeSession("changes", args -> {
            ActionSession session = ActionSessionManager.getCurrentSessionMust();
            for (String name : new String[] {"old", "replacement"}) {
                session.registerFutureAction(new ASFutureActionBase() {
                    @Override
                    public String getId() {
                        return "same";
                    }

                    @Override
                    public void commit() {
                        events.add(name);
                    }
                }, true);
            }
            session.registerFutureAction(new ASFutureActionBase() {
                @Override
                public String getId() {
                    return "removed";
                }

                @Override
                public void commit() {
                    events.add("must-not-run");
                }
            });
            session.unregisterFutureAction("removed");
            return null;
        }, null);
        assertTrue(events.isEmpty());
        transactions.commit();
        assertEquals(Arrays.asList("replacement"), events);
    }

    @Test
    void rejectedReplacementPreservesManualCommitCallbackExactlyOnce() throws Throwable {
        assertRejectedReplacementPreservesOriginal(false, true);
    }

    @Test
    void rejectedReplacementPreservesManualRollbackCallbackExactlyOnce() throws Throwable {
        assertRejectedReplacementPreservesOriginal(false, false);
    }

    @Test
    void rejectedReplacementPreservesExternalCommitCallbackExactlyOnce() throws Throwable {
        assertRejectedReplacementPreservesOriginal(true, true);
    }

    @Test
    void rejectedReplacementPreservesExternalRollbackCallbackExactlyOnce() throws Throwable {
        assertRejectedReplacementPreservesOriginal(true, false);
    }

    private void assertRejectedReplacementPreservesOriginal(boolean external, boolean commit) throws Throwable {
        TransactionStatus externalStatus = external ? manager.getTransaction(new DefaultTransactionDefinition()) : null;
        if (!external) transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        try {
            Object ownerResource = TransactionSynchronizationManager.getResource(dataSource);
            jdbc.update("insert into owned_records values (?)", "replacement");
            ActionSessionManager.executeSession("replacement", args -> {
                ActionSession session = ActionSessionManager.getCurrentSessionMust();
                session.registerFutureAction(identifiedFuture("old", null));
                ActionSessionManager.setTransactionalUtil(invalidReplacementOwner());
                try {
                    assertThrows(IllegalTransactionStateException.class,
                            () -> session.registerFutureAction(identifiedFuture("rejected", null), true));
                    assertSame(ownerResource, TransactionSynchronizationManager.getResource(dataSource));
                    assertTrue(events.isEmpty());
                } finally {
                    ActionSessionManager.setTransactionalUtil(transactions);
                }
                return null;
            }, null);
            assertNull(ActionSessionManager.getCurrentSession());
            assertEquals(0, committed("replacement"));
            if (external) {
                if (commit) manager.commit(externalStatus);
                else manager.rollback(externalStatus);
            } else {
                if (commit) transactions.commit();
                else transactions.rollback();
            }
            assertEquals(commit ? 1 : 0, committed("replacement"));
            assertEquals(Arrays.asList(commit ? "old-commit" : "old-rollback"), events);
            ActionSessionManager.clearThreadState();
            assertEquals(Arrays.asList(commit ? "old-commit" : "old-rollback"), events);
            assertClean();
        } finally {
            ActionSessionManager.setTransactionalUtil(transactions);
            if (externalStatus != null && !externalStatus.isCompleted()) manager.rollback(externalStatus);
            if (!external && TransactionSynchronizationManager.isActualTransactionActive()) transactions.rollback();
        }
    }

    @Test
    void rejectedFirstRegistrationLeavesThePendingListAbsent() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        try {
            ActionSessionManager.executeSession("first-registration", args -> {
                ActionSession session = ActionSessionManager.getCurrentSessionMust();
                java.lang.reflect.Field pending = ActionSession.class.getDeclaredField("asFutureActionList");
                pending.setAccessible(true);
                assertNull(pending.get(session));
                ActionSessionManager.setTransactionalUtil(invalidReplacementOwner());
                try {
                    assertThrows(IllegalTransactionStateException.class,
                            () -> session.registerFutureAction(identifiedFuture("rejected", null), true));
                    assertNull(pending.get(session));
                } finally {
                    ActionSessionManager.setTransactionalUtil(transactions);
                }
                session.registerFutureAction(identifiedFuture("valid", null));
                return null;
            }, null);
            transactions.commit();
            assertEquals(Arrays.asList("valid-commit"), events);
            assertClean();
        } finally {
            ActionSessionManager.setTransactionalUtil(transactions);
            if (TransactionSynchronizationManager.isActualTransactionActive()) transactions.rollback();
        }
    }

    @Test
    void rejectedReplacementPreservesTheOldPhysicalCallbackFailure() throws Throwable {
        RuntimeException original = new IllegalStateException("old callback failed after physical commit");
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        try {
            ActionSessionManager.executeSession("old-failure", args -> {
                jdbc.update("insert into owned_records values (?)", "replacement");
                ActionSession session = ActionSessionManager.getCurrentSessionMust();
                session.registerFutureAction(identifiedFuture("old", original));
                ActionSessionManager.setTransactionalUtil(invalidReplacementOwner());
                try {
                    assertThrows(IllegalTransactionStateException.class,
                            () -> session.registerFutureAction(identifiedFuture("rejected", null), true));
                } finally {
                    ActionSessionManager.setTransactionalUtil(transactions);
                }
                return null;
            }, null);
            assertSame(original, assertThrows(Throwable.class, transactions::commit));
            assertEquals(1, committed("replacement"));
            assertEquals(Arrays.asList("old-commit"), events);
            assertThrows(IllegalStateException.class, transactions::rollback);
            assertClean();
        } finally {
            ActionSessionManager.setTransactionalUtil(transactions);
            if (TransactionSynchronizationManager.isActualTransactionActive()) transactions.rollback();
        }
    }

    @Test
    void successfulReplacementAndUnregisterRetainRollbackSemantics() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSessionManager.executeSession("replacement", args -> {
            jdbc.update("insert into owned_records values (?)", "replacement");
            ActionSession session = ActionSessionManager.getCurrentSessionMust();
            session.registerFutureAction(identifiedFuture("old", null));
            session.registerFutureAction(identifiedFuture("new", null), true);
            session.registerFutureAction(new ASFutureActionBase() {
                @Override
                public String getId() {
                    return "removed";
                }

                @Override
                public void commit() {
                    throw new AssertionError("Removed callback cannot commit");
                }

                @Override
                public void rollback() {
                    throw new AssertionError("Removed callback cannot roll back");
                }
            });
            session.unregisterFutureAction("removed");
            return null;
        }, null);
        assertTrue(events.isEmpty());
        transactions.rollback();
        assertEquals(0, committed("replacement"));
        assertEquals(Arrays.asList("new-rollback"), events);
        assertClean();
    }

    private TransactionalUtil invalidReplacementOwner() {
        JdbcDataSource otherResource = new JdbcDataSource();
        otherResource.setURL("jdbc:h2:mem:a03_rejected_owner_" + UUID.randomUUID());
        return utility(new DataSourceTransactionManager(otherResource));
    }

    private ASFutureActionBase identifiedFuture(String name, RuntimeException commitFailure) {
        return new ASFutureActionBase() {
            @Override
            public String getId() {
                return "same";
            }

            @Override
            public void commit() {
                events.add(name + "-commit");
                if (commitFailure != null) throw commitFailure;
            }

            @Override
            public void rollback() {
                events.add(name + "-rollback");
            }
        };
    }

    @Test
    void externalSpringTransactionCompletesFuturesOnlyOnPhysicalOutcome() throws Throwable {
        for (boolean commit : new boolean[] {false, true}) {
            String id = commit ? "external-commit" : "external-rollback";
            TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
            try {
                ActionSessionManager.executeSession("external", args -> {
                    return ActionSessionManager.execute(inner -> {
                        jdbc.update("insert into owned_records values (?)", id);
                        ActionSessionManager.getCurrentSessionMust().registerFutureAction(future(id));
                        return null;
                    }, null, ITransactionalUtil.PROPAGATION_REQUIRED);
                }, null);
                assertEquals(0, committed(id));
                assertFalse(events.contains(id + "-commit"));
                if (commit) manager.commit(external);
                else manager.rollback(external);
            } finally {
                if (!external.isCompleted()) manager.rollback(external);
            }
            assertEquals(commit ? 1 : 0, committed(id));
            assertTrue(events.contains(id + (commit ? "-commit" : "-rollback")));
        }
    }

    @Test
    void manualRequiresNewFuturesMatchIndependentCommitAndOuterRollback() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSessionManager.executeSession("outer", args -> {
            jdbc.update("insert into owned_records values (?)", "outer");
            ActionSession session = ActionSessionManager.getCurrentSessionMust();
            session.registerFutureAction(future("outer"));
            session.execute(inner -> {
                jdbc.update("insert into owned_records values (?)", "new");
                session.registerFutureAction(future("new"));
                return null;
            }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
            assertEquals(Arrays.asList("new-commit"), events);
            assertEquals(1, committed("new"));
            return null;
        }, null);
        assertEquals(Arrays.asList("new-commit"), events);
        transactions.rollback();
        assertEquals(Arrays.asList("new-commit", "outer-rollback"), events);
        assertEquals(0, committed("outer"));
        assertEquals(1, committed("new"));
    }

    @Test
    void manualNestedRequiresNewBeginRestoresOuterAndCompletesEachScope() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        Object outer = TransactionSynchronizationManager.getResource(dataSource);
        jdbc.update("insert into owned_records values (?)", "outer");
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        assertNotSame(outer, TransactionSynchronizationManager.getResource(dataSource));
        ActionSessionManager.executeSession("new", args -> {
            jdbc.update("insert into owned_records values (?)", "new");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("new"));
            return null;
        }, null);
        transactions.commit();
        assertSame(outer, TransactionSynchronizationManager.getResource(dataSource));
        assertEquals(Arrays.asList("new-commit"), events);
        transactions.rollback();
        assertEquals(1, committed("new"));
        assertEquals(0, committed("outer"));
    }

    @Test
    void manualActionFailureKeepsOriginalWhenIndependentRollbackFails() throws Throwable {
        IllegalStateException rollback = new IllegalStateException("rollback failed after database rollback");
        install(new DataSourceTransactionManager(dataSource) {
            @Override
            protected void doRollback(DefaultTransactionStatus status) {
                super.doRollback(status);
                throw rollback;
            }
        });
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        Exception original = new Exception("new action failed");
        Throwable actual = assertThrows(Throwable.class, () -> transactions.required_new(args -> {
            jdbc.update("insert into owned_records values (?)", "new");
            throw original;
        }, null));
        assertSame(original, actual);
        assertSame(rollback, actual.getSuppressed()[0]);
        assertEquals(0, committed("new"));
        assertSame(rollback, assertThrows(Throwable.class, transactions::rollback));
        assertClean();
    }

    @Test
    void beforeCommitFailureRollsBackManualDataAndDeferredFutures() throws Throwable {
        RuntimeException original = new IllegalStateException("before commit failed");
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSessionManager.executeSession("manual", args -> {
            jdbc.update("insert into owned_records values (?)", "manual");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("manual"));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    throw original;
                }
            });
            return null;
        }, null);
        assertSame(original, assertThrows(Throwable.class, transactions::commit));
        assertEquals(0, committed("manual"));
        assertEquals(Arrays.asList("manual-rollback"), events);
        assertClean();
    }

    @Test
    void afterCommitFailureKeepsPhysicalCommitAndRunsDeferredFuturesOnce() throws Throwable {
        RuntimeException original = new IllegalStateException("after commit failed");
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                throw original;
            }
        });
        ActionSessionManager.executeSession("manual", args -> {
            jdbc.update("insert into owned_records values (?)", "manual");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("manual"));
            return null;
        }, null);
        assertTrue(events.isEmpty());
        assertSame(original, assertThrows(Throwable.class, transactions::commit));
        assertEquals(1, committed("manual"));
        assertEquals(Arrays.asList("manual-commit"), events);
        assertClean();
        assertThrows(IllegalStateException.class, transactions::rollback);
    }

    @Test
    void automaticRequiredAfterCommitFailureDoesNotRollbackCommittedFutures() {
        RuntimeException original = new IllegalStateException("automatic after commit failed");
        assertSame(original, assertThrows(Throwable.class, () -> ActionSessionManager.execute(args -> {
            jdbc.update("insert into owned_records values (?)", "automatic");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("automatic"));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    throw original;
                }
            });
            return null;
        }, null, ITransactionalUtil.PROPAGATION_REQUIRED)));
        assertEquals(1, committed("automatic"));
        assertEquals(Arrays.asList("automatic-commit"), events);
    }

    @Test
    void requiredCommittedFutureFailureIsSuppressedWithoutReplayingRollback() {
        RuntimeException original = new IllegalStateException("after commit failed");
        RuntimeException secondary = new IllegalStateException("committed future failed");
        Throwable actual = assertThrows(Throwable.class, () -> ActionSessionManager.execute(args -> {
            jdbc.update("insert into owned_records values (?)", "automatic");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(new ASFutureActionBase() {
                @Override
                public void commit() {
                    events.add("commit");
                    throw secondary;
                }

                @Override
                public void rollback() {
                    events.add("unexpected rollback");
                }
            });
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    throw original;
                }
            });
            return null;
        }, null, ITransactionalUtil.PROPAGATION_REQUIRED));
        assertSame(original, actual);
        assertSame(secondary, actual.getSuppressed()[0]);
        assertEquals(1, committed("automatic"));
        assertEquals(Arrays.asList("commit"), events);
    }

    @Test
    void manualBeginInsideAutomaticInvocationRefusesBeforeOpeningAnotherStatus() throws Throwable {
        assertEquals("outer", transactions.required(args -> {
            AtomicBoolean legacyOpened = new AtomicBoolean();
            try {
                assertThrows(IllegalTransactionStateException.class, () -> {
                    transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
                    legacyOpened.set(true);
                });
            } finally {
                if (legacyOpened.get()) transactions.rollback();
            }
            return "outer";
        }, null));
        assertClean();
    }

    @Test
    void externalRequiresNewSuspendsAndReturnsToExternalRollbackOwner() throws Throwable {
        TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
        try {
            Object resource = TransactionSynchronizationManager.getResource(dataSource);
            jdbc.update("insert into owned_records values (?)", "external");
            ActionSessionManager.execute(args -> {
                assertNotSame(resource, TransactionSynchronizationManager.getResource(dataSource));
                jdbc.update("insert into owned_records values (?)", "new");
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("new"));
                return null;
            }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
            assertSame(resource, TransactionSynchronizationManager.getResource(dataSource));
            assertEquals(Arrays.asList("new-commit"), events);
            manager.rollback(external);
            assertEquals(0, committed("external"));
            assertEquals(1, committed("new"));
        } finally {
            if (!external.isCompleted()) manager.rollback(external);
        }
    }

    @Test
    void manualScopeFailureCancelsFuturesAndRequiredParticipationMarksRollbackOnly() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        Exception original = new Exception("manual participant failed");
        assertSame(original, assertThrows(Throwable.class, () -> ActionSessionManager.execute(args -> {
            jdbc.update("insert into owned_records values (?)", "manual");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("manual"));
            throw original;
        }, null, ITransactionalUtil.PROPAGATION_REQUIRED)));
        assertEquals(Arrays.asList("manual-rollback"), events);
        assertThrows(UnexpectedRollbackException.class, transactions::commit);
        assertEquals(0, committed("manual"));
        assertClean();
    }

    @Test
    void unknownDriverCommitOutcomeDoesNotFalselyRollbackItsDeferredFutures() throws Throwable {
        RuntimeException original = new TransactionSystemException("commit result unknown to Spring");
        install(new DataSourceTransactionManager(dataSource) {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                super.doCommit(status);
                throw original;
            }
        });
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSessionManager.executeSession("uncertain", args -> {
            jdbc.update("insert into owned_records values (?)", "committed");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("uncertain"));
            return null;
        }, null);
        assertSame(original, assertThrows(Throwable.class, transactions::commit));
        assertEquals(1, committed("committed"));
        assertTrue(events.isEmpty(), "Unknown outcome must require reconciliation, not fabricate rollback");
        assertClean();
    }

    @Test
    void automaticUnknownCommitOutcomeNeverFabricatesFutureRollback() {
        for (int propagation : new int[] {ITransactionalUtil.PROPAGATION_REQUIRED, ITransactionalUtil.PROPAGATION_REQUIRES_NEW}) {
            RuntimeException original = new TransactionSystemException("automatic commit outcome unknown");
            install(new DataSourceTransactionManager(dataSource) {
                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                    super.doCommit(status);
                    throw original;
                }
            });
            String id = "unknown-" + propagation;
            assertSame(original, assertThrows(Throwable.class, () -> ActionSessionManager.execute(args -> {
                jdbc.update("insert into owned_records values (?)", id);
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(future(id));
                return null;
            }, null, propagation)));
            assertEquals(1, committed(id));
            assertTrue(events.isEmpty());
            assertClean();
        }
    }

    @Test
    void deferredFutureCommitFailurePropagatesOnceAfterPhysicalCommit() throws Throwable {
        RuntimeException original = new IllegalStateException("future commit failed");
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSessionManager.executeSession("future", args -> {
            jdbc.update("insert into owned_records values (?)", "committed");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(new ASFutureActionBase() {
                @Override
                public void commit() {
                    events.add("commit");
                    throw original;
                }

                @Override
                public void rollback() {
                    events.add("unexpected rollback");
                }
            });
            return null;
        }, null);
        assertSame(original, assertThrows(Throwable.class, transactions::commit));
        assertEquals(1, committed("committed"));
        assertEquals(Arrays.asList("commit"), events);
        assertClean();
    }

    @Test
    void manualRollbackSurfacesDeferredFutureFailureAfterPhysicalRollback() throws Throwable {
        RuntimeException original = new IllegalStateException("future rollback failed");
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSessionManager.executeSession("future", args -> {
            jdbc.update("insert into owned_records values (?)", "rolledback");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(new ASFutureActionBase() {
                @Override
                public void commit() {
                    throw new AssertionError("Rolled back data cannot commit its future");
                }

                @Override
                public void rollback() {
                    events.add("rollback");
                    throw original;
                }
            });
            return null;
        }, null);
        assertSame(original, assertThrows(Throwable.class, transactions::rollback));
        assertEquals(0, committed("rolledback"));
        assertEquals(Arrays.asList("rollback"), events);
        assertClean();
    }

    @Test
    void manualAfterCommitErrorRetainsDeferredFutureErrorAsSuppressed() throws Throwable {
        RuntimeException original = new IllegalStateException("observer failed");
        AssertionError secondary = new AssertionError("future failed after commit");
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                throw original;
            }
        });
        ActionSessionManager.executeSession("future", args -> {
            jdbc.update("insert into owned_records values (?)", "committed");
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(new ASFutureActionBase() {
                @Override
                public void commit() {
                    events.add("commit");
                    throw secondary;
                }
            });
            return null;
        }, null);
        assertSame(original, assertThrows(Throwable.class, transactions::commit));
        assertSame(secondary, original.getSuppressed()[0]);
        assertEquals(1, committed("committed"));
        assertEquals(Arrays.asList("commit"), events);
        assertClean();
    }

    @Test
    void externalTransactionWithoutSynchronizationRefusesBeforeAction() throws Throwable {
        manager.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
        TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
        AtomicBoolean ran = new AtomicBoolean();
        try {
            assertThrows(IllegalTransactionStateException.class, () -> transactions.required(args -> {
                ran.set(true);
                return null;
            }, null));
            assertFalse(ran.get());
        } finally {
            manager.rollback(external);
        }
    }

    @Test
    void runtimeFlagCannotBypassValidationOfAMismatchedManualManager() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSession session = ActionSessionManager.openSession("runtime");
        session.setInTransaction(true);
        AtomicBoolean ran = new AtomicBoolean();
        ActionSessionManager.setTransactionalUtil(utility(new DataSourceTransactionManager(dataSource)));
        try {
            assertThrows(IllegalTransactionStateException.class, () -> session.execute(args -> {
                ran.set(true);
                return null;
            }, null, ITransactionalUtil.PROPAGATION_REQUIRED));
            assertFalse(ran.get());
        } finally {
            ActionSessionManager.setTransactionalUtil(transactions);
            ActionSessionManager.closeSession(false);
            transactions.rollback();
        }
    }

    @Test
    void commitFailureAfterDatabaseCommitIsNeverReclassifiedAsRollback() throws Throwable {
        RuntimeException original = new IllegalStateException("driver completed commit then failed");
        install(new DataSourceTransactionManager(dataSource) {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                super.doCommit(status);
                throw original;
            }
        });
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        jdbc.update("insert into owned_records values (?)", "committed");
        assertSame(original, assertThrows(Throwable.class, transactions::commit));
        assertEquals(1, committed("committed"));
        assertClean();
    }

    @Test
    void mismatchedManagerCannotExecuteOrFinishAnotherManualTransaction() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        TransactionalUtil foreign = utility(new DataSourceTransactionManager(dataSource));
        AtomicBoolean ran = new AtomicBoolean();
        assertThrows(IllegalTransactionStateException.class, () -> foreign.required(args -> {
            ran.set(true);
            return null;
        }, null));
        assertFalse(ran.get());
        assertThrows(IllegalTransactionStateException.class, foreign::commit);
        assertThrows(IllegalTransactionStateException.class, foreign::rollback);
        assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
        transactions.rollback();
        assertClean();
    }

    @Test
    void externalManagerForAnotherResourceRefusesBeforeAction() throws Throwable {
        TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
        JdbcDataSource other = new JdbcDataSource();
        other.setURL("jdbc:h2:mem:a03_other_" + UUID.randomUUID());
        TransactionalUtil foreign = utility(new DataSourceTransactionManager(other));
        AtomicBoolean ran = new AtomicBoolean();
        try {
            assertThrows(IllegalTransactionStateException.class, () -> foreign.required(args -> {
                ran.set(true);
                return null;
            }, null));
            assertFalse(ran.get());
        } finally {
            manager.rollback(external);
        }
    }

    @Test
    void activeManualSavepointNestingRefusesBeforeSideEffects() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        AtomicBoolean ran = new AtomicBoolean();
        assertThrows(NestedTransactionNotSupportedException.class, () -> transactions.nested(args -> {
            ran.set(true);
            return null;
        }, null));
        assertFalse(ran.get());
        assertThrows(NestedTransactionNotSupportedException.class,
                () -> transactions.begin(ITransactionalUtil.PROPAGATION_NESTED));
        transactions.rollback();
    }

    @Test
    void customManualManagerRefusesBeforeGetTransaction() {
        AtomicBoolean accessed = new AtomicBoolean();
        PlatformTransactionManager custom = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                accessed.set(true);
                throw new AssertionError("Unsupported manager must be rejected first");
            }

            @Override
            public void commit(TransactionStatus status) {
                throw new AssertionError();
            }

            @Override
            public void rollback(TransactionStatus status) {
                throw new AssertionError();
            }
        };
        assertThrows(IllegalTransactionStateException.class,
                () -> utility(custom).begin(ITransactionalUtil.PROPAGATION_REQUIRED));
        assertFalse(accessed.get());
    }

    @Test
    void failedBeginDoesNotLeaveAnEmptyManualOwnerOnTheThread() throws Throwable {
        assertThrows(IllegalTransactionStateException.class,
                () -> transactions.begin(ITransactionalUtil.PROPAGATION_MANDATORY));
        assertThrows(IllegalStateException.class, transactions::rollback);
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        transactions.rollback();
        assertClean();
    }

    @Test
    void reusedWorkerCanRunAnIndependentRequestAfterManualCommitFailure() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> {
                try {
                    transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            throw new IllegalStateException("worker completion failed");
                        }
                    });
                    assertThrows(IllegalStateException.class, transactions::commit);
                    assertClean();
                    return null;
                } catch (Throwable failure) {
                    throw new AssertionError(failure);
                }
            }).get(5, TimeUnit.SECONDS);
            executor.submit(() -> {
                try {
                    assertClean();
                    assertThrows(IllegalStateException.class, transactions::commit);
                    ActionSessionManager.executeSession("next", args -> {
                        return transactions.required(inner -> {
                            jdbc.update("insert into owned_records values (?)", "next");
                            return null;
                        }, null);
                    }, null);
                    assertClean();
                    return null;
                } catch (Throwable failure) {
                    throw new AssertionError(failure);
                }
            }).get(5, TimeUnit.SECONDS);
            assertEquals(1, committed("next"));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void automaticRequiredCannotCommitTheManualOwner() throws Exception {
        assertAutomaticCannotCompleteManual(ITransactionalUtil.PROPAGATION_REQUIRED, true);
    }

    @Test
    void automaticRequiredCannotRollbackTheManualOwner() throws Exception {
        assertAutomaticCannotCompleteManual(ITransactionalUtil.PROPAGATION_REQUIRED, false);
    }

    @Test
    void automaticMandatoryCannotCommitTheManualOwner() throws Exception {
        assertAutomaticCannotCompleteManual(ITransactionalUtil.PROPAGATION_MANDATORY, true);
    }

    @Test
    void automaticMandatoryCannotRollbackTheManualOwner() throws Exception {
        assertAutomaticCannotCompleteManual(ITransactionalUtil.PROPAGATION_MANDATORY, false);
    }

    @Test
    void automaticRequiresNewCannotCommitTheSuspendedManualOwner() throws Exception {
        assertAutomaticCannotCompleteManual(ITransactionalUtil.PROPAGATION_REQUIRES_NEW, true);
    }

    @Test
    void automaticRequiresNewCannotRollbackTheSuspendedManualOwner() throws Exception {
        assertAutomaticCannotCompleteManual(ITransactionalUtil.PROPAGATION_REQUIRES_NEW, false);
    }

    @Test
    void automaticNotSupportedCannotCommitTheSuspendedManualOwner() throws Exception {
        assertAutomaticCannotCompleteManual(ITransactionalUtil.PROPAGATION_NOT_SUPPORTED, true);
    }

    @Test
    void automaticNotSupportedCannotRollbackTheSuspendedManualOwner() throws Exception {
        assertAutomaticCannotCompleteManual(ITransactionalUtil.PROPAGATION_NOT_SUPPORTED, false);
    }

    private void assertAutomaticCannotCompleteManual(int propagation, boolean commit) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> {
                List<Connection> ownedConnections = new ArrayList<>();
                try {
                    transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
                    Object outerResource = TransactionSynchronizationManager.getResource(dataSource);
                    ownedConnections.add(DataSourceUtils.getConnection(dataSource));
                    jdbc.update("insert into owned_records values (?)", "outer");
                    assertEquals("inner", transactions.execute(args -> {
                        Object innerResource = TransactionSynchronizationManager.getResource(dataSource);
                        if (innerResource != null) ownedConnections.add(DataSourceUtils.getConnection(dataSource));
                        if (commit) assertThrows(IllegalTransactionStateException.class, transactions::commit);
                        else assertThrows(IllegalTransactionStateException.class, transactions::rollback);
                        assertSame(innerResource, TransactionSynchronizationManager.getResource(dataSource));
                        assertEquals(0, committed("outer"));
                        if (propagation == ITransactionalUtil.PROPAGATION_NOT_SUPPORTED) {
                            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                        } else {
                            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                        }
                        jdbc.update("insert into owned_records values (?)", "inner");
                        if (innerResource == null && TransactionSynchronizationManager.hasResource(dataSource)) {
                            ownedConnections.add(DataSourceUtils.getConnection(dataSource));
                        }
                        return "inner";
                    }, null, propagation, ITransactionalUtil.ISOLATION_DEFAULT));
                    assertSame(outerResource, TransactionSynchronizationManager.getResource(dataSource));
                    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
                    assertEquals(0, committed("outer"));
                    boolean independent = propagation == ITransactionalUtil.PROPAGATION_REQUIRES_NEW
                            || propagation == ITransactionalUtil.PROPAGATION_NOT_SUPPORTED;
                    assertEquals(independent ? 1 : 0, committed("inner"));
                    transactions.rollback();
                    assertEquals(0, committed("outer"));
                    assertEquals(independent ? 1 : 0, committed("inner"));
                    assertClean();
                    assertThrows(IllegalStateException.class, transactions::commit);
                    return null;
                } catch (Throwable failure) {
                    throw new AssertionError(failure);
                } finally {
                    // Old-candidate controls can corrupt ownership; these are only this test's JDBC connections.
                    try {
                        if (TransactionSynchronizationManager.isActualTransactionActive()) transactions.rollback();
                    } catch (Throwable ignored) {
                    }
                    for (Connection connection : ownedConnections) {
                        try {
                            if (!connection.isClosed()) {
                                connection.rollback();
                                connection.close();
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    TransactionSynchronizationManager.unbindResourceIfPossible(dataSource);
                    TransactionSynchronizationManager.clear();
                }
            }).get(8, TimeUnit.SECONDS);
            executor.submit(() -> {
                try {
                    assertClean();
                    assertThrows(IllegalStateException.class, transactions::rollback);
                    transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
                    jdbc.update("insert into owned_records values (?)", "subsequent");
                    transactions.commit();
                    assertClean();
                    return null;
                } catch (Throwable failure) {
                    throw new AssertionError(failure);
                }
            }).get(8, TimeUnit.SECONDS);
            assertEquals(1, committed("subsequent"));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void refusedManualCompletionKeepsTheExactAutomaticActionFailure() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> {
                List<Connection> owned = new ArrayList<>();
                try {
                    transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
                    owned.add(DataSourceUtils.getConnection(dataSource));
                    jdbc.update("insert into owned_records values (?)", "outer");
                    Object outer = TransactionSynchronizationManager.getResource(dataSource);
                    Exception original = new Exception("automatic action failed after refused completion");
                    assertSame(original, assertThrows(Throwable.class, () -> transactions.required_new(args -> {
                        owned.add(DataSourceUtils.getConnection(dataSource));
                        jdbc.update("insert into owned_records values (?)", "inner");
                        assertThrows(IllegalTransactionStateException.class, transactions::commit);
                        throw original;
                    }, null)));
                    assertSame(outer, TransactionSynchronizationManager.getResource(dataSource));
                    assertEquals(0, committed("outer"));
                    assertEquals(0, committed("inner"));
                    transactions.rollback();
                    assertClean();
                    return null;
                } catch (Throwable failure) {
                    throw new AssertionError(failure);
                } finally {
                    for (Connection connection : owned) {
                        try {
                            if (!connection.isClosed()) {
                                connection.rollback();
                                connection.close();
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    TransactionSynchronizationManager.unbindResourceIfPossible(dataSource);
                    TransactionSynchronizationManager.clear();
                }
            }).get(8, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void directRequiresNewFuturesCommitWithTheirPhysicalOwnerBeforeOuterRollback() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSessionManager.executeSession("outer", args -> {
            jdbc.update("insert into owned_records values (?)", "outer");
            ActionSession session = ActionSessionManager.getCurrentSessionMust();
            session.registerFutureAction(future("outer"));
            transactions.required_new(inner -> {
                jdbc.update("insert into owned_records values (?)", "inner");
                session.registerFutureAction(future("inner"));
                return null;
            }, null);
            assertEquals(Arrays.asList("inner-commit"), events);
            return null;
        }, null);
        transactions.rollback();
        assertEquals(0, committed("outer"));
        assertEquals(1, committed("inner"));
        assertEquals(Arrays.asList("inner-commit", "outer-rollback"), events);
    }

    @Test
    void directRequiresNewFailureRollsBackItsFutureWhileOuterCommits() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSessionManager.executeSession("outer", args -> {
            jdbc.update("insert into owned_records values (?)", "outer");
            Exception original = new Exception("inner failed");
            assertSame(original, assertThrows(Throwable.class, () -> transactions.required_new(inner -> {
                jdbc.update("insert into owned_records values (?)", "inner");
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("inner"));
                throw original;
            }, null)));
            assertEquals(Arrays.asList("inner-rollback"), events);
            return null;
        }, null);
        transactions.commit();
        assertEquals(1, committed("outer"));
        assertEquals(0, committed("inner"));
        assertEquals(Arrays.asList("inner-rollback"), events);
    }

    @Test
    void directRequiresNewAfterCommitFailureRetainsCommitAndFutureOutcome() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        RuntimeException original = new IllegalStateException("direct afterCommit failed");
        ActionSessionManager.executeSession("outer", args -> {
            assertSame(original, assertThrows(Throwable.class, () -> transactions.required_new(inner -> {
                jdbc.update("insert into owned_records values (?)", "inner");
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("inner"));
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        throw original;
                    }
                });
                return null;
            }, null)));
            return null;
        }, null);
        transactions.rollback();
        assertEquals(1, committed("inner"));
        assertEquals(Arrays.asList("inner-commit"), events);
    }

    @Test
    void directRequiredPhysicalCommitSurvivesALaterLogicalScopeFailure() {
        Exception original = new Exception("later scope failed");
        assertSame(original, assertThrows(Throwable.class, () -> ActionSessionManager.executeSession("scope", args -> {
            transactions.required(inner -> {
                jdbc.update("insert into owned_records values (?)", "inner");
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("inner"));
                return null;
            }, null);
            throw original;
        }, null)));
        assertEquals(1, committed("inner"));
        assertEquals(Arrays.asList("inner-commit"), events);
    }

    @Test
    void directRequiresNewOwnsFuturesRegisteredThroughNestedServiceSessionCalls() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        ActionSessionManager.executeSession("outer", args -> {
            transactions.required_new(inner -> ActionSessionManager.execute(service -> {
                jdbc.update("insert into owned_records values (?)", "service");
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("service"));
                return null;
            }, null, ITransactionalUtil.PROPAGATION_REQUIRED), null);
            assertEquals(Arrays.asList("service-commit"), events);
            return null;
        }, null);
        transactions.rollback();
        assertEquals(1, committed("service"));
        assertEquals(Arrays.asList("service-commit"), events);
    }

    @Test
    void notSupportedWithASurroundingSessionRefusesBeforeAutocommitSideEffects() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        AtomicBoolean ran = new AtomicBoolean();
        ActionSessionManager.executeSession("outer", args -> {
            assertThrows(IllegalTransactionStateException.class, () -> transactions.not_supported(inner -> {
                ran.set(true);
                jdbc.update("insert into owned_records values (?)", "must-not-run");
                ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("unsupported"));
                return null;
            }, null));
            return null;
        }, null);
        assertFalse(ran.get());
        transactions.rollback();
        assertEquals(0, committed("must-not-run"));
        assertTrue(events.isEmpty());
    }

    @Test
    void notSupportedCannotAttachLateSessionFuturesToTheSuspendedOwner() throws Throwable {
        for (boolean throughSupports : new boolean[] {false, true}) {
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            IAction lateSession = args -> ActionSessionManager.executeSession("late", inner -> {
                    ActionSessionManager.getCurrentSessionMust().registerFutureAction(future("unsupported"));
                    jdbc.update("insert into owned_records values (?)", "must-not-run");
                    return null;
                }, null);
            try {
                assertThrows(IllegalTransactionStateException.class, () -> transactions.not_supported(args ->
                        throughSupports ? transactions.supports(lateSession, null) : lateSession.execute(null), null));
                assertEquals(0, committed("must-not-run"));
                assertTrue(events.isEmpty());
            } finally {
                transactions.rollback();
            }
        }
    }

    private void install(DataSourceTransactionManager value) {
        manager = value;
        transactions = utility(value);
        ActionSessionManager.setTransactionalUtil(transactions);
    }

    private TransactionalUtil utility(PlatformTransactionManager value) {
        return new TransactionalUtil() {
            @Override
            protected PlatformTransactionManager getRealPlatformTransactionManager() {
                return value;
            }
        };
    }

    private ASFutureActionBase future(String name) {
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

    private int committed(String id) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("select count(*) from owned_records where id = ?")) {
            statement.setString(1, id);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private void assertClean() {
        assertNull(ActionSessionManager.getCurrentSession());
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertTrue(TransactionSynchronizationManager.getResourceMap().isEmpty());
    }
}
