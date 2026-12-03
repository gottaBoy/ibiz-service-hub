package net.ibizsys.central.cloud.core.spring.rt.util;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Collections;
import java.util.List;

import javax.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.NestedTransactionNotSupportedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

import net.ibizsys.runtime.util.ActionSessionManager;
import net.ibizsys.runtime.util.ActionSession;
import net.ibizsys.runtime.util.IAction;
import net.ibizsys.runtime.util.ITransactionalUtil;

@Component
public class TransactionalUtil implements ITransactionalUtil, ApplicationContextAware {

	@Autowired
	PlatformTransactionManager platformTransactionManager;

	private final static DefaultTransactionDefinition TRANSACTIONDEFINITION_MANDATORY = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_MANDATORY);
	private final static DefaultTransactionDefinition TRANSACTIONDEFINITION_NESTED = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED);
	private final static DefaultTransactionDefinition TRANSACTIONDEFINITION_NEVER = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NEVER);
	private final static DefaultTransactionDefinition TRANSACTIONDEFINITION_NOT_SUPPORTED = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
	private final static DefaultTransactionDefinition TRANSACTIONDEFINITION_REQUIRED = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRED);
	private final static DefaultTransactionDefinition TRANSACTIONDEFINITION_REQUIRED_NEW = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	private final static DefaultTransactionDefinition TRANSACTIONDEFINITION_SUPPORTS = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_SUPPORTS);

	private static final ThreadLocal<Deque<TransactionContext>> transactionStack = new ThreadLocal<>();
	private static final ThreadLocal<Deque<AutomaticTransaction>> automaticTransactions = new ThreadLocal<>();

	private static final class AutomaticTransaction {
	    final PlatformTransactionManager manager;
	    final TransactionStatus status;
	    final int propagation;
	    final boolean sessionManaged;

	    AutomaticTransaction(PlatformTransactionManager manager, TransactionStatus status, int propagation, IAction action) {
	        this.manager = manager;
	        this.status = status;
	        this.propagation = propagation;
	        this.sessionManaged = ActionSession.isTransactionCompletionManaged(action);
	    }
	}

	private static class TransactionContext {
	    final TransactionStatus status;
	    final PlatformTransactionManager manager;
	    boolean completing;
	    TransactionContext(TransactionStatus status, PlatformTransactionManager manager) {
	        this.status = status;
	        this.manager = manager;
	    }
	}

	@PostConstruct
	public void postConstruct() {
		ActionSessionManager.setTransactionalUtil(this);
	}

	private ApplicationContext applicationContext = null;

	public void setApplicationContext(ApplicationContext applicationContext) {
		this.applicationContext = applicationContext;
	}

	protected ApplicationContext getApplicationContext() {
		return this.applicationContext;
	}

	protected PlatformTransactionManager getRealPlatformTransactionManager() {
		return this.platformTransactionManager;
	}

	
	@Override
	public Object mandatory(IAction iAction, Object[] args) throws Throwable {
		return this.mandatory(iAction, args, ITransactionalUtil.ISOLATION_DEFAULT);
	}

	@Override
	public Object nested(IAction iAction, Object[] args) throws Throwable {
		return this.nested(iAction, args, ITransactionalUtil.ISOLATION_DEFAULT);
	}

	@Override
	public Object never(IAction iAction, Object[] args) throws Throwable {
		return this.execute(iAction, args, ITransactionalUtil.PROPAGATION_NEVER, ITransactionalUtil.ISOLATION_DEFAULT);
	}

	@Override
	public Object not_supported(IAction iAction, Object[] args) throws Throwable {
		return this.not_supported(iAction, args, ITransactionalUtil.ISOLATION_DEFAULT);
	}

	@Override
	public Object required(IAction iAction, Object[] args) throws Throwable {
		return this.required(iAction, args, ITransactionalUtil.ISOLATION_DEFAULT);
	}

	@Override
	public Object required_new(IAction iAction, Object[] args) throws Throwable {
		return this.required_new(iAction, args, ITransactionalUtil.ISOLATION_DEFAULT);
	}

	@Override
	public Object supports(IAction iAction, Object[] args) throws Throwable {
		return this.execute(iAction, args, ITransactionalUtil.PROPAGATION_SUPPORTS, ITransactionalUtil.ISOLATION_DEFAULT);
	}
	
	

	@Override
	public Object mandatory(IAction iAction, Object[] args, int isolation) throws Throwable {
		return execute(iAction, args, ITransactionalUtil.PROPAGATION_MANDATORY, isolation);
	}

	

	@Override
	public Object nested(IAction iAction, Object[] args, int isolation) throws Throwable {
		return execute(iAction, args, ITransactionalUtil.PROPAGATION_NESTED, isolation);
	}

	@Override
	public Object not_supported(IAction iAction, Object[] args, int isolation) throws Throwable {
		return execute(iAction, args, ITransactionalUtil.PROPAGATION_NOT_SUPPORTED, isolation);
	}

	@Override
	public Object required(IAction iAction, Object[] args, int isolation) throws Throwable {
		return execute(iAction, args, ITransactionalUtil.PROPAGATION_REQUIRED, isolation);
	}

	@Override
	public Object required_new(IAction iAction, Object[] args, int isolation) throws Throwable {
		return execute(iAction, args, ITransactionalUtil.PROPAGATION_REQUIRES_NEW, isolation);
	}



	@Override
	public Object execute(IAction iAction, Object[] args, int propagation, int isolation) throws Throwable {
	    TransactionStatus transactionStatus = null;
	    PlatformTransactionManager platformTransactionManager = this.getRealPlatformTransactionManager();
	    validateOwner(platformTransactionManager);
	    if (propagation == PROPAGATION_NOT_SUPPORTED && ActionSessionManager.getCurrentSession() != null) {
	        throw new IllegalTransactionStateException("A03: NOT_SUPPORTED with an ActionSession has no supported future completion owner");
	    }
	    Deque<AutomaticTransaction> calls = automaticTransactions.get();
	    boolean borrowed = currentManual() != null || calls == null || calls.isEmpty();
	    if (borrowed && TransactionSynchronizationManager.isActualTransactionActive()
	            && propagation == PROPAGATION_NESTED) {
	        throw new NestedTransactionNotSupportedException("A03: savepoint future completion is not supported for manual/external transactions");
	    }
	    boolean entered = false;
	    List<?> observers = Collections.emptyList();
	    try {
	        TransactionDefinition transactionDefinition = this.getTransactionDefinition(propagation, isolation);
	        transactionStatus = platformTransactionManager.getTransaction(transactionDefinition);
	        if (calls == null) {
	            calls = new ArrayDeque<>();
	            automaticTransactions.set(calls);
	        }
	        calls.push(new AutomaticTransaction(platformTransactionManager, transactionStatus, propagation, iAction));
	        entered = true;
	        Object obj = iAction.execute(args);
	        observers = completionObservers();
	        platformTransactionManager.commit(transactionStatus);
	        Throwable completion = includeCompletionFailures(null, observers);
	        if (completion != null) throw completion;
	        return obj;
	    } catch (Throwable e) {
	        if (transactionStatus != null && !transactionStatus.isCompleted()) {
	            observers = completionObservers();
	            try {
	                platformTransactionManager.rollback(transactionStatus);
	            } catch (Throwable rollbackFailure) {
	                if (rollbackFailure != e) e.addSuppressed(rollbackFailure);
	            }
	        }
	        includeCompletionFailures(e, observers);
	        throw e;
	    } finally {
	        if (entered) {
	            calls.pop();
	            if (calls.isEmpty()) automaticTransactions.remove();
	        }
	    }
	}

	private static List<?> completionObservers() {
	    return TransactionSynchronizationManager.isSynchronizationActive()
	            ? TransactionSynchronizationManager.getSynchronizations() : Collections.emptyList();
	}

	private static Throwable includeCompletionFailures(Throwable primary, List<?> observers) {
	    for (Throwable failure : ActionSession.getPhysicalCompletionFailures(observers)) {
	        if (primary == null) primary = failure;
	        else if (primary != failure) {
	            boolean included = false;
	            for (Throwable existing : primary.getSuppressed()) {
	                if (existing == failure) included = true;
	            }
	            if (!included) primary.addSuppressed(failure);
	        }
	    }
	    return primary;
	}

	/**
	 * A direct utility call binds futures to its physical owner. The session
	 * wrapper retains its own completion timing only when it owns that status.
	 */
	public boolean isExternallyCompletedTransaction() {
	    Deque<AutomaticTransaction> calls = automaticTransactions.get();
	    boolean active = TransactionSynchronizationManager.isActualTransactionActive();
	    if (calls != null) {
	        for (AutomaticTransaction call : calls) {
	            if (call.propagation == PROPAGATION_NOT_SUPPORTED) {
	                throw new IllegalTransactionStateException("A03: NOT_SUPPORTED cannot register ActionSession futures");
	            }
	            if (call.status.isNewTransaction()) {
	                if (!active) return false;
	                if (call.sessionManaged) return false;
	                validateOwner(getRealPlatformTransactionManager());
	                Object resource = jdbcResource(call.manager);
	                if (resource == null || !TransactionSynchronizationManager.hasResource(resource)
	                        || !TransactionSynchronizationManager.isSynchronizationActive()) {
	                    throw new IllegalTransactionStateException("A03: direct utility futures require a synchronized JDBC transaction");
	                }
	                return true;
	            }
	        }
	    }
	    if (!active) return false;
	    validateOwner(getRealPlatformTransactionManager());
	    return true;
	}

	private static TransactionContext currentManual() {
	    Deque<TransactionContext> stack = transactionStack.get();
	    return stack == null ? null : stack.peek();
	}

	/**
	 * Opaque identity for same-thread manual ownership checks, not a physical outcome.
	 */
	public Object getCurrentManualTransactionToken() {
	    return currentManual();
	}

	private void validateOwner(PlatformTransactionManager manager) {
	    TransactionContext manual = currentManual();
	    if (manual != null && (manual.manager != manager || manual.status.isCompleted() || manual.completing)) {
	        throw new IllegalTransactionStateException("A03: manual transaction manager mismatch or completion in progress");
	    }
	    Deque<AutomaticTransaction> calls = automaticTransactions.get();
	    if (calls != null && !calls.isEmpty() && calls.peek().manager != manager
	            && TransactionSynchronizationManager.isActualTransactionActive()) {
	        throw new IllegalTransactionStateException("A03: automatic transaction manager mismatch");
	    }
	    Object resource = jdbcResource(manager);
	    if ((TransactionSynchronizationManager.isActualTransactionActive()
	            || (resource != null && TransactionSynchronizationManager.hasResource(resource)))
	            && (manual != null || calls == null || calls.isEmpty())) {
	        if (resource == null || !TransactionSynchronizationManager.hasResource(resource)
	                || !TransactionSynchronizationManager.isActualTransactionActive()
	                || !TransactionSynchronizationManager.isSynchronizationActive()) {
	            throw new IllegalTransactionStateException("A03: external/manual transactions require the same JDBC resource and Spring synchronization");
	        }
	    }
	}

	private static Object jdbcResource(PlatformTransactionManager manager) {
	    // spring-jdbc is optional in this module; the supported manual contract is JDBC only.
	    String name = "org.springframework.jdbc.datasource.DataSourceTransactionManager";
	    ClassLoader loader = TransactionalUtil.class.getClassLoader();
	    if (!ClassUtils.isPresent(name, loader)) return null;
	    Class<?> type = ClassUtils.resolveClassName(name, loader);
	    if (!type.isInstance(manager)) return null;
	    return ReflectionUtils.invokeMethod(ReflectionUtils.findMethod(type, "getDataSource"), manager);
	}
	
	

	protected TransactionDefinition getTransactionDefinition(int propagation, int isolation) throws Exception {
		if(isolation == ITransactionalUtil.ISOLATION_DEFAULT) {
			switch(propagation) {
			case ITransactionalUtil.PROPAGATION_MANDATORY:
				return TRANSACTIONDEFINITION_MANDATORY;
			case ITransactionalUtil.PROPAGATION_NESTED:
				return TRANSACTIONDEFINITION_NESTED;
			case ITransactionalUtil.PROPAGATION_NEVER:
				return TRANSACTIONDEFINITION_NEVER;
			case ITransactionalUtil.PROPAGATION_NOT_SUPPORTED:
				return TRANSACTIONDEFINITION_NOT_SUPPORTED;
			case ITransactionalUtil.PROPAGATION_REQUIRED:
				return TRANSACTIONDEFINITION_REQUIRED;
			case ITransactionalUtil.PROPAGATION_REQUIRES_NEW:
				return TRANSACTIONDEFINITION_REQUIRED_NEW;
			case ITransactionalUtil.PROPAGATION_SUPPORTS:
				return TRANSACTIONDEFINITION_SUPPORTS;
			default:
				throw new Exception(String.format("无法识别的事务类型[%1$s]", propagation));
			}
		}
		else {
			DefaultTransactionDefinition transactionDefinition = new DefaultTransactionDefinition(propagation);
			transactionDefinition.setIsolationLevel(isolation);
			return transactionDefinition;
		}
	}
	
	@Override
	public void begin(int propagation) throws Throwable {
		this.begin(propagation, ITransactionalUtil.ISOLATION_DEFAULT);
	}
	
	@Override
	public void begin(int propagation, int isolation) throws Throwable {
	    PlatformTransactionManager tm = getRealPlatformTransactionManager();
	    Deque<AutomaticTransaction> calls = automaticTransactions.get();
	    if (calls != null && !calls.isEmpty()) {
	        throw new IllegalTransactionStateException("A03: manual begin inside an automatic invocation is not supported");
	    }
	    if (jdbcResource(tm) == null) {
	        throw new IllegalTransactionStateException("A03: manual transactions require DataSourceTransactionManager");
	    }
	    validateOwner(tm);
	    if (propagation == PROPAGATION_NESTED) {
	        throw new NestedTransactionNotSupportedException("A03: manual savepoint future completion is not supported");
	    }
	    if (propagation != PROPAGATION_REQUIRED && propagation != PROPAGATION_REQUIRES_NEW
	            && propagation != PROPAGATION_MANDATORY) {
	        throw new IllegalTransactionStateException("A03: manual begin requires REQUIRED, REQUIRES_NEW or MANDATORY");
	    }
	    Deque<TransactionContext> stack = transactionStack.get();
	    if (stack != null && !stack.isEmpty() && propagation != PROPAGATION_REQUIRES_NEW) {
	        throw new IllegalTransactionStateException("A03: nested manual begin requires REQUIRES_NEW");
	    }
	    TransactionDefinition def = getTransactionDefinition(propagation, isolation);
	    TransactionStatus status = tm.getTransaction(def);
	    if (stack == null) {
	        stack = new ArrayDeque<>();
	        transactionStack.set(stack);
	    }
	    stack.push(new TransactionContext(status, tm));
	}

	@Override
	public void commit() throws Throwable {
	    completeManual(true);
	}

	@Override
	public void rollback() throws Throwable {
	    completeManual(false);
	}

	private void completeManual(boolean commit) throws Throwable {
	    Deque<AutomaticTransaction> calls = automaticTransactions.get();
	    if (calls != null && !calls.isEmpty()) {
	        throw new IllegalTransactionStateException("A03: manual completion inside an automatic invocation is not supported");
	    }
	    Deque<TransactionContext> stack = transactionStack.get();
	    if (stack == null || stack.isEmpty()) {
	        throw new IllegalStateException("没有正在进行的事务");
	    }
	    TransactionContext ctx = stack.peek();
	    validateOwner(getRealPlatformTransactionManager());
	    ctx.completing = true;
	    List<?> observers = completionObservers();
	    try {
	        if (commit) ctx.manager.commit(ctx.status);
	        else ctx.manager.rollback(ctx.status);
	        Throwable completion = includeCompletionFailures(null, observers);
	        if (completion != null) throw completion;
	    } catch (Throwable ex) {
	        includeCompletionFailures(ex, observers);
	        throw ex;
	    } finally {
	        stack.pop();
	        if (stack.isEmpty()) {
	            transactionStack.remove();
	        }
	    }
	}
}
