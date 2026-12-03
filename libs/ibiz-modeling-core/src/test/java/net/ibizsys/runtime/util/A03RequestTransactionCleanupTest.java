package net.ibizsys.runtime.util;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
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
import java.util.concurrent.atomic.AtomicInteger;

import javax.servlet.DispatcherType;
import javax.servlet.FilterChain;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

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
import org.springframework.transaction.support.TransactionSynchronizationManager;

import net.ibizsys.central.cloud.core.servlet.IServiceHubFilter;
import net.ibizsys.central.cloud.core.spring.filter.AuthorizationFilter;
import net.ibizsys.central.cloud.core.spring.rt.util.TransactionalUtil;

class A03RequestTransactionCleanupTest {
    private final ITransactionalUtil previous = ActionSessionManager.getTransactionalUtil();
    private final List<String> events = new ArrayList<>();
    private JdbcDataSource source;
    private JdbcTemplate jdbc;
    private CountingManager manager;
    private DataSourceTransactionManager configuredManager;
    private TransactionalUtil transactions;
    private ProbeFilter filter;

    @BeforeEach
    void createOwnedDatabase() {
        source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:a03_request_cleanup_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=1000");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("create table owned_records (id varchar(80) primary key)");
        manager = new CountingManager(source);
        configuredManager = manager;
        transactions = new TransactionalUtil() {
            @Override public DataSourceTransactionManager getRealPlatformTransactionManager() { return configuredManager; }
        };
        ActionSessionManager.setTransactionalUtil(transactions);
        filter = new ProbeFilter();
    }

    @AfterEach
    void shutdownOwnedDatabase() throws Throwable {
        try {
            ActionSessionManager.clearThreadState();
            assertClean();
        } finally {
            ActionSessionManager.setTransactionalUtil(previous);
            try (Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("shutdown");
            }
        }
    }

    @Test
    void standaloneRequiredAbandonmentRollsBackBeforeThreadReuse() throws Throwable {
        Object scope = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        write("required", null);
        close(scope);
        assertEquals(0, committed("required"));
        assertEquals(Arrays.asList("required-rollback-0"), events);
        assertClean();
        transactions.required(args -> { insert("independent"); return null; }, null);
        assertEquals(1, committed("independent"));
    }

    @Test
    void standaloneRequiresNewAbandonmentRollsBack() throws Throwable {
        Object scope = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        write("new", null);
        close(scope);
        assertEquals(0, committed("new"));
        assertEquals(Arrays.asList("new-rollback-0"), events);
    }

    @Test
    void nestedOwnedContextsRollBackInReversePhysicalOrder() throws Throwable {
        Object scope = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        write("outer", null);
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        write("inner", null);
        close(scope);
        assertEquals(Arrays.asList("inner-rollback-0", "outer-rollback-0"), events);
        assertEquals(0, committed("inner"));
        assertEquals(0, committed("outer"));
    }

    @Test
    void explicitOwnedCommitRetainsItsPhysicalOutcome() throws Throwable {
        Object scope = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        write("commit", null);
        transactions.commit();
        close(scope);
        assertEquals(1, committed("commit"));
        assertEquals(Arrays.asList("commit-commit-1"), events);
        assertEquals(0, manager.rollbacks.get());
    }

    @Test
    void explicitOwnedRollbackIsNotRetriedAtClose() throws Throwable {
        Object scope = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        write("rollback", null);
        transactions.rollback();
        close(scope);
        assertEquals(1, manager.rollbacks.get());
        assertEquals(Arrays.asList("rollback-rollback-0"), events);
    }

    @Test
    void manualRequiredAndMandatoryParticipationStayAcceptedOutsideRequestScopes() throws Throwable {
        for (int mode : new int[] { ITransactionalUtil.PROPAGATION_REQUIRED, ITransactionalUtil.PROPAGATION_MANDATORY }) {
            String id = "outside-" + mode;
            TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
            transactions.begin(mode);
            write(id, null);
            transactions.commit();
            assertFalse(external.isCompleted());
            assertFalse(external.isRollbackOnly());
            assertEquals(0, committed(id));
            assertTrue(events.isEmpty());
            manager.commit(external);
            assertEquals(1, committed(id));
            assertEquals(Arrays.asList(id + "-commit-1"), events);
            events.clear();
        }
    }

    @Test
    void inheritedExternalRequiredAndMandatoryRefuseBeforeStatusOrActionInsideScope() throws Throwable {
        TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
        Object resource = TransactionSynchronizationManager.getResource(source);
        Object scope = open();
        int acquisitions = manager.acquisitions.get();
        for (int mode : new int[] { ITransactionalUtil.PROPAGATION_REQUIRED, ITransactionalUtil.PROPAGATION_MANDATORY }) {
            assertThrows(IllegalTransactionStateException.class, () -> transactions.begin(mode));
            assertEquals(acquisitions, manager.acquisitions.get());
            assertNull(transactions.getCurrentManualTransactionToken());
            assertFalse(external.isCompleted());
            assertFalse(external.isRollbackOnly());
            assertSame(resource, TransactionSynchronizationManager.getResource(source));
        }
        close(scope);
        manager.commit(external);
        assertTrue(events.isEmpty());
    }

    @Test
    void inheritedExternalOwnerSurvivesAbandonedRequiresNewChild() throws Throwable {
        TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
        insert("external");
        Object resource = TransactionSynchronizationManager.getResource(source);
        Object scope = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        write("child", null);
        close(scope);
        assertSame(resource, TransactionSynchronizationManager.getResource(source));
        assertFalse(external.isCompleted());
        assertFalse(external.isRollbackOnly());
        assertEquals(0, committed("external"));
        manager.commit(external);
        assertEquals(1, committed("external"));
        assertEquals(0, committed("child"));
    }

    @Test
    void automaticPropagationRetainsItsInheritedRollbackOnlySemantics() throws Throwable {
        TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
        Object scope = open();
        IOException original = new IOException("automatic participant failure");
        assertSame(original, assertThrows(Throwable.class, () -> transactions.required(args -> { throw original; }, null)));
        assertFalse(external.isCompleted());
        assertTrue(external.isRollbackOnly());
        close(scope);
        assertFalse(external.isCompleted());
        assertTrue(external.isRollbackOnly());
        manager.rollback(external);
    }

    @Test
    void inheritedManualOwnerCannotBeCompletedFromTheRequest() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        Object token = transactions.getCurrentManualTransactionToken();
        Object resource = TransactionSynchronizationManager.getResource(source);
        write("inherited", null);
        Object scope = open();
        assertThrows(IllegalTransactionStateException.class, transactions::commit);
        assertThrows(IllegalTransactionStateException.class, transactions::rollback);
        assertEquals(0, manager.rollbacks.get());
        close(scope);
        assertSame(token, transactions.getCurrentManualTransactionToken());
        assertSame(resource, TransactionSynchronizationManager.getResource(source));
        transactions.commit();
        assertEquals(1, committed("inherited"));
        assertEquals(Arrays.asList("inherited-commit-1"), events);
    }

    @Test
    void inheritedManualOwnerSurvivesAbandonedRequiresNewChild() throws Throwable {
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        Object token = transactions.getCurrentManualTransactionToken();
        Object resource = TransactionSynchronizationManager.getResource(source);
        write("entry", null);
        Object scope = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        write("child", null);
        close(scope);
        assertSame(token, transactions.getCurrentManualTransactionToken());
        assertSame(resource, TransactionSynchronizationManager.getResource(source));
        assertEquals(0, committed("entry"));
        transactions.commit();
        assertEquals(Arrays.asList("child-rollback-0", "entry-commit-1"), events);
    }

    @Test
    void nestedMarkersLeaveTheParentContextForItsOwnScope() throws Throwable {
        Object parent = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        Object token = transactions.getCurrentManualTransactionToken();
        write("parent", null);
        Object child = open();
        assertThrows(IllegalTransactionStateException.class, () -> close(parent));
        assertThrows(IllegalTransactionStateException.class, transactions::rollback);
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        write("child", null);
        close(child);
        assertSame(token, transactions.getCurrentManualTransactionToken());
        assertEquals(Arrays.asList("child-rollback-0"), events);
        close(parent);
        assertEquals(Arrays.asList("child-rollback-0", "parent-rollback-0"), events);
    }

    @Test
    void knownRollbackCallbackFailureCanContinueAfterResumedBoundaryProof() throws Throwable {
        Object scope = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        write("outer", null);
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        RuntimeException original = new IllegalStateException("inner callback failed after rollback");
        write("inner", original);
        assertSame(original, assertThrows(Throwable.class, () -> close(scope)));
        assertEquals(Arrays.asList("inner-rollback-0", "outer-rollback-0"), events);
        assertEquals(2, manager.rollbacks.get());
        assertClean();
        Object next = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        insert("later");
        transactions.commit();
        close(next);
        assertEquals(1, committed("later"));
    }

    @Test
    void filterPreservesOriginalRequestErrorAndSuppressesCleanupFailureOnce() throws Throwable {
        IOException original = new IOException("original request error");
        RuntimeException cleanup = new IllegalStateException("cleanup callback error");
        assertSame(original, assertThrows(Throwable.class, () -> filter.run(DispatcherType.REQUEST, (request, response) -> {
            try {
                transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
                write("failure", cleanup);
                ActionSessionManager.openSession("logical-leak");
                ActionSessionManager.setActionInfoBuilder(new StringBuilder("leak"));
            } catch (Throwable failure) { throw new AssertionError(failure); }
            throw original;
        })));
        assertArrayEquals(new Throwable[] { cleanup }, original.getSuppressed());
        assertEquals(Arrays.asList("failure-rollback-0"), events);
        assertEquals(0, committed("failure"));
        assertClean();
    }

    @Test
    void normalReturnSurfacesCleanupFailureAndStillClearsLogicalState() throws Throwable {
        RuntimeException original = new IllegalStateException("normal-return cleanup error");
        assertSame(original, assertThrows(Throwable.class, () -> filter.run(DispatcherType.REQUEST, (request, response) -> {
            try {
                transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
                write("normal", original);
                ActionSessionManager.openSession("leak");
            } catch (Throwable failure) { throw new AssertionError(failure); }
        })));
        assertEquals(0, committed("normal"));
        assertClean();
    }

    @Test
    void configuredUtilityWithoutHooksRefusesBeforeAuthenticationOrBody() throws Throwable {
        AtomicInteger calls = new AtomicInteger();
        ITransactionalUtil legacy = (ITransactionalUtil) Proxy.newProxyInstance(ITransactionalUtil.class.getClassLoader(),
            new Class<?>[] { ITransactionalUtil.class }, (proxy, method, args) -> { calls.incrementAndGet(); return null; });
        ActionSessionManager.setTransactionalUtil(legacy);
        filter.authentication((request, response) -> { calls.incrementAndGet(); return true; });
        try {
            assertThrows(IllegalStateException.class, () -> filter.run(DispatcherType.REQUEST,
                (request, response) -> calls.incrementAndGet()));
            assertEquals(0, calls.get());
        } finally { ActionSessionManager.setTransactionalUtil(transactions); }
    }

    @Test
    void utilityWithOnlyOneHookRefusesBeforeInvokingIt() throws Throwable {
        AtomicInteger invoked = new AtomicInteger();
        ITransactionalUtil incomplete = (ITransactionalUtil) Proxy.newProxyInstance(ITransactionalUtil.class.getClassLoader(),
            new Class<?>[] { ITransactionalUtil.class, OpenOnly.class }, (proxy, method, args) -> {
                invoked.incrementAndGet(); return null;
            });
        ActionSessionManager.setTransactionalUtil(incomplete);
        try {
            assertThrows(IllegalStateException.class, () -> filter.run(DispatcherType.REQUEST,
                (request, response) -> invoked.incrementAndGet()));
            assertEquals(0, invoked.get());
        } finally { ActionSessionManager.setTransactionalUtil(transactions); }
    }

    public interface OpenOnly { Object openRequestTransactionScope(); }

    @Test
    void noUtilityKeepsTheLogicalOnlyPath() throws Throwable {
        ActionSessionManager.setTransactionalUtil(null);
        AtomicInteger body = new AtomicInteger();
        try {
            filter.run(DispatcherType.REQUEST, (request, response) -> {
                body.incrementAndGet();
                ActionSessionManager.openSession("logical");
                ActionSessionManager.getResponseHeadersIf().add("X-Test", "owned");
            });
            assertEquals(1, body.get());
            assertNull(ActionSessionManager.getCurrentSession());
            assertNull(ActionSessionManager.getResponseHeaders());
        } finally { ActionSessionManager.setTransactionalUtil(transactions); }
    }

    @Test
    void denialStillRollsBackAnAuthenticationOwnedManualContext() throws Throwable {
        filter.authentication((request, response) -> {
            try {
                transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
                write("denied", null);
            } catch (Throwable failure) { throw new AssertionError(failure); }
            return false;
        });
        filter.run(DispatcherType.REQUEST, (request, response) -> fail("Denied body executed"));
        assertEquals(0, committed("denied"));
        assertEquals(Arrays.asList("denied-rollback-0"), events);
    }

    @Test
    void nestedErrorFilterInvocationHasAChildMarkerAndCannotCompleteTheParent() throws Throwable {
        filter.run(DispatcherType.REQUEST, (request, response) -> {
            try {
                transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
                write("parent", null);
                Object token = transactions.getCurrentManualTransactionToken();
                ActionSession parentSession = ActionSessionManager.openSession("parent-logical");
                org.springframework.util.MultiValueMap<String, String> parentHeaders = ActionSessionManager.getResponseHeadersIf();
                parentHeaders.add("X-Parent", "preserved");
                StringBuilder parentInfo = new StringBuilder("parent");
                ActionSessionManager.setActionInfoBuilder(parentInfo);
                filter.nestedError((nestedRequest, nestedResponse) -> {
                    try {
                        assertNotSame(parentSession, ActionSessionManager.getCurrentSession());
                        assertNull(ActionSessionManager.getActionInfoBuilder());
                        ActionSessionManager.getResponseHeadersIf().add("X-Child", "isolated");
                        assertThrows(IllegalTransactionStateException.class, transactions::rollback);
                        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
                        write("error-child", null);
                    } catch (Throwable failure) { throw new AssertionError(failure); }
                });
                assertSame(token, transactions.getCurrentManualTransactionToken());
                assertSame(parentSession, ActionSessionManager.getCurrentSession());
                assertSame(parentHeaders, ActionSessionManager.getResponseHeaders());
                assertFalse(parentHeaders.containsKey("X-Child"));
                assertSame(parentInfo, ActionSessionManager.getActionInfoBuilder());
                assertEquals(Arrays.asList("error-child-rollback-0"), events);
            } catch (Throwable failure) { throw new AssertionError(failure); }
        });
        assertEquals(Arrays.asList("error-child-rollback-0", "parent-rollback-0"), events);
    }

    @Test
    void closingFromAnotherThreadRefusesWithoutMutatingTheCreatingScope() throws Throwable {
        Object scope = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
        Object token = transactions.getCurrentManualTransactionToken();
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            other.submit(() -> assertThrows(IllegalTransactionStateException.class, () -> close(scope))).get(10, TimeUnit.SECONDS);
        } finally {
            other.shutdownNow();
            assertTrue(other.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertSame(token, transactions.getCurrentManualTransactionToken());
        close(scope);
    }

    @Test
    void repeatedCloseCannotReachAResumedExternalOwner() throws Throwable {
        TransactionStatus external = manager.getTransaction(new DefaultTransactionDefinition());
        Object scope = open();
        transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
        write("once", null);
        close(scope);
        int rollbacks = manager.rollbacks.get();
        assertThrows(IllegalTransactionStateException.class, () -> close(scope));
        assertEquals(rollbacks, manager.rollbacks.get());
        assertFalse(external.isCompleted());
        manager.commit(external);
    }

    @Test
    void unknownRollbackStopsWithoutRetryAndQuarantinesTheWorker() throws Exception {
        isolated(() -> {
            Object scope = open();
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            write("unknown", null);
            RuntimeException original = new IllegalStateException("after real rollback, outcome unknown");
            manager.afterRollbackFailure = original;
            assertSame(original, assertThrows(Throwable.class, () -> close(scope)));
            manager.afterRollbackFailure = null;
            assertEquals(1, manager.rollbacks.get());
            assertEquals(0, committed("unknown"));
            assertTrue(events.isEmpty());
            assertThrows(IllegalTransactionStateException.class, this::open);
            assertThrows(IllegalTransactionStateException.class, () -> transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED));
            AtomicInteger body = new AtomicInteger();
            filter.authentication((request, response) -> { body.incrementAndGet(); return true; });
            assertThrows(IllegalTransactionStateException.class, () -> filter.run(DispatcherType.REQUEST,
                (request, response) -> body.incrementAndGet()));
            assertEquals(0, body.get());
            assertEquals(1, manager.rollbacks.get());
        });
    }

    @Test
    void rollbackFailureBeforeJdbcCompletionAlsoQuarantinesWithoutRetry() throws Exception {
        isolated(() -> {
            Object scope = open();
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            write("before-rollback", null);
            RuntimeException original = new IllegalStateException("before actual JDBC rollback");
            manager.beforeRollbackFailure = original;
            assertSame(original, assertThrows(Throwable.class, () -> close(scope)));
            manager.beforeRollbackFailure = null;
            assertEquals(1, manager.rollbacks.get());
            assertTrue(events.isEmpty());
            assertThrows(IllegalTransactionStateException.class, this::open);
            assertThrows(IllegalTransactionStateException.class, () -> transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED));
        });
    }

    @Test
    void automaticExecutionRefusesPrematureScopeCompletionAndLeavesOwnedStatusIntact() throws Exception {
        isolated(() -> {
            Object scope = open();
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            Object token = transactions.getCurrentManualTransactionToken();
            write("automatic-refusal", null);
            transactions.required(args -> {
                assertThrows(IllegalTransactionStateException.class, () -> close(scope));
                assertSame(token, transactions.getCurrentManualTransactionToken());
                assertEquals(0, manager.rollbacks.get());
                return null;
            }, null);
            assertThrows(IllegalTransactionStateException.class, this::open);
            transactions.rollback();
            assertEquals(0, committed("automatic-refusal"));
        });
    }

    @Test
    void managerMismatchStopsBeforeCompletionAndRefusesNewScopeOrBegin() throws Exception {
        isolated(() -> {
            Object scope = open();
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            Object token = transactions.getCurrentManualTransactionToken();
            write("mismatch", null);
            configuredManager = new DataSourceTransactionManager(source);
            assertThrows(IllegalTransactionStateException.class, () -> close(scope));
            assertSame(token, transactions.getCurrentManualTransactionToken());
            assertEquals(0, manager.rollbacks.get());
            assertThrows(IllegalTransactionStateException.class, this::open);
            assertThrows(IllegalTransactionStateException.class, () -> transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRES_NEW));
            configuredManager = manager;
            transactions.rollback();
        });
    }

    @Test
    void utilityMismatchStopsBeforeTouchingTheOwnedStatus() throws Exception {
        isolated(() -> {
            Object scope = open();
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            write("utility", null);
            ITransactionalUtil other = (ITransactionalUtil) Proxy.newProxyInstance(ITransactionalUtil.class.getClassLoader(),
                new Class<?>[] { ITransactionalUtil.class }, (proxy, method, args) -> null);
            ActionSessionManager.setTransactionalUtil(other);
            try {
                assertThrows(IllegalTransactionStateException.class, () -> close(scope));
                assertEquals(0, manager.rollbacks.get());
            } finally { ActionSessionManager.setTransactionalUtil(transactions); }
            assertThrows(IllegalTransactionStateException.class, this::open);
            transactions.rollback();
        });
    }

    @Test
    void missingBoundResourceRefusesBeforeRollbackAndDoesNotPopTheManualContext() throws Exception {
        isolated(() -> {
            Object scope = open();
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            write("resource", null);
            Object token = transactions.getCurrentManualTransactionToken();
            Object resource = TransactionSynchronizationManager.unbindResource(source);
            try {
                assertThrows(IllegalTransactionStateException.class, () -> close(scope));
                assertSame(token, transactions.getCurrentManualTransactionToken());
                assertEquals(0, manager.rollbacks.get());
            } finally { TransactionSynchronizationManager.bindResource(source, resource); }
            assertThrows(IllegalTransactionStateException.class, this::open);
            transactions.rollback();
        });
    }

    @Test
    void inheritedManualAncestryCannotBeReplacedByDirectCompletion() throws Exception {
        isolated(() -> {
            transactions.begin(ITransactionalUtil.PROPAGATION_REQUIRED);
            Object scope = open();
            Object resource = TransactionSynchronizationManager.getResource(source);
            TransactionSynchronizationManager.unbindResource(source);
            try {
                assertThrows(IllegalTransactionStateException.class, () -> close(scope));
                assertThrows(IllegalTransactionStateException.class, this::open);
            } finally { TransactionSynchronizationManager.bindResource(source, resource); }
            transactions.rollback();
        });
    }

    private Object open() throws Throwable { return hook("openRequestTransactionScope"); }
    private void close(Object scope) throws Throwable { hook("closeRequestTransactionScope", scope); }

    private Object hook(String name, Object... args) throws Throwable {
        try {
            return TransactionalUtil.class.getMethod(name, args.length == 0 ? new Class<?>[0] : new Class<?>[] { Object.class })
                .invoke(transactions, args);
        } catch (InvocationTargetException failure) { throw failure.getTargetException(); }
    }

    private void write(String id, RuntimeException failure) throws Throwable {
        ActionSessionManager.executeSession(id, args -> {
            insert(id);
            ActionSessionManager.getCurrentSessionMust().registerFutureAction(new ASFutureActionBase() {
                private void record(String outcome) {
                    try { events.add(id + "-" + outcome + "-" + committed(id)); }
                    catch (Exception error) { throw new IllegalStateException(error); }
                    if (failure != null) throw failure;
                }
                @Override public void commit() { record("commit"); }
                @Override public void rollback() { record("rollback"); }
            });
            return null;
        }, null);
    }

    private void insert(String id) { jdbc.update("insert into owned_records values (?)", id); }

    private int committed(String id) throws Exception {
        try (Connection connection = source.getConnection();
                PreparedStatement query = connection.prepareStatement("select count(*) from owned_records where id = ?")) {
            query.setString(1, id);
            try (ResultSet rows = query.executeQuery()) { assertTrue(rows.next()); return rows.getInt(1); }
        }
    }

    private void assertClean() {
        assertNull(transactions.getCurrentManualTransactionToken());
        assertNull(ActionSessionManager.getCurrentSession());
        assertNull(ActionSessionManager.getActionInfoBuilder());
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
        assertTrue(TransactionSynchronizationManager.getResourceMap().isEmpty());
    }

    private void isolated(Throwing action) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> {
                try { action.run(); assertClean(); }
                catch (Throwable failure) { throw new AssertionError("isolated scope case failed", failure); }
            }).get(15, TimeUnit.SECONDS);
        } finally {
            configuredManager = manager;
            manager.afterRollbackFailure = null;
            manager.beforeRollbackFailure = null;
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private interface Throwing { void run() throws Throwable; }

    private static final class CountingManager extends DataSourceTransactionManager {
        final AtomicInteger rollbacks = new AtomicInteger();
        final AtomicInteger acquisitions = new AtomicInteger();
        RuntimeException afterRollbackFailure;
        RuntimeException beforeRollbackFailure;
        CountingManager(JdbcDataSource source) { super(source); }
        @Override protected Object doGetTransaction() { acquisitions.incrementAndGet(); return super.doGetTransaction(); }
        @Override protected void doRollback(DefaultTransactionStatus status) {
            rollbacks.incrementAndGet();
            if (beforeRollbackFailure != null) throw beforeRollbackFailure;
            super.doRollback(status);
            if (afterRollbackFailure != null) throw afterRollbackFailure;
        }
    }

    private static final class ProbeFilter extends AuthorizationFilter {
        void run(DispatcherType type, FilterChain chain) throws Exception {
            doFilterInternal(request(type), response(), chain);
        }
        void nestedError(FilterChain chain) throws Exception {
            doFilterNestedErrorDispatch(request(DispatcherType.ERROR), response(), chain);
        }
        void authentication(Authentication auth) throws Exception {
            java.lang.reflect.Field field = AuthorizationFilter.class.getDeclaredField("iServiceHubFilter");
            field.setAccessible(true);
            field.set(this, new IServiceHubFilter() {
                @Override public boolean doFilter(javax.servlet.ServletRequest request, javax.servlet.ServletResponse response)
                        throws IOException, javax.servlet.ServletException { return auth.allowed(request, response); }
                @Override public boolean redoFilter() { return true; }
            });
        }
        private static HttpServletRequest request(DispatcherType type) {
            return (HttpServletRequest) Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(),
                new Class<?>[] { HttpServletRequest.class }, (proxy, method, args) ->
                    method.getName().equals("getDispatcherType") ? type : null);
        }
        private static HttpServletResponse response() {
            return (HttpServletResponse) Proxy.newProxyInstance(HttpServletResponse.class.getClassLoader(),
                new Class<?>[] { HttpServletResponse.class }, (proxy, method, args) -> null);
        }
    }

    private interface Authentication {
        boolean allowed(javax.servlet.ServletRequest request, javax.servlet.ServletResponse response)
            throws IOException, javax.servlet.ServletException;
    }
}
