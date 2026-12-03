package net.ibizsys.runtime.util;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;

import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.ObjectUtils;

import net.ibizsys.runtime.security.IUserContext;
import net.ibizsys.runtime.security.UserContext;
import net.ibizsys.runtime.util.domain.IFile;

/**
 * 服务操作会话管理类
 * 
 * @author lionlau
 *
 */
public class ActionSessionManager {

	private static final org.apache.commons.logging.Log log = org.apache.commons.logging.LogFactory.getLog(ActionSessionManager.class);

	private static ThreadLocal<ActionSession> actionSession = new ThreadLocal<ActionSession>();

	private static final ThreadLocal<Deque<NestedSession>> nestedSessions = new ThreadLocal<Deque<NestedSession>>();

	private static final ThreadLocal<Deque<ActionSession>> closingSessions = new ThreadLocal<Deque<ActionSession>>();

	private static final class NestedSession {
		final ActionSession parent;
		final ActionSession child;
		boolean closing;

		NestedSession(ActionSession parent, ActionSession child) {
			this.parent = parent;
			this.child = child;
		}
	}

	private static ThreadLocal<StringBuilder> actionInfoBuilder = new ThreadLocal<StringBuilder>();

	private static ThreadLocal<MultiValueMap<String, String>> headers = new ThreadLocal<MultiValueMap<String, String>>();

	private static ThreadLocal<java.io.File> downloadFile = new ThreadLocal<java.io.File>();

	private static ITransactionalUtil iTransactionalUtil = null;
	private static IInterProcessMutexUtil iInterProcessMutexUtil = null;
	private static int nLogPOTime = 200;
	private static int nReportLogPOTime = 30000;
	private static int nImportDataLogPOTime = 30000;
	private static int nExportDataLogPOTime = 30000;

	/**
	 * 设置事务辅助对象
	 * 
	 * @param iTransactionalUtil
	 */
	public static void setTransactionalUtil(ITransactionalUtil iTransactionalUtil) {
		ActionSessionManager.iTransactionalUtil = iTransactionalUtil;
	}

	/**
	 * 获取事务功能对象
	 * 
	 * @return
	 */
	public static ITransactionalUtil getTransactionalUtil() {
		return ActionSessionManager.iTransactionalUtil;
	}

	/**
	 * 获取事务功能对象
	 * 
	 * @return
	 */
	public static ITransactionalUtil getTransactionalUtilMust() {
		ITransactionalUtil iTransactionalUtil = getTransactionalUtil();
		if (iTransactionalUtil == null) {
			throw new RuntimeException("事务组件无效");
		}
		return iTransactionalUtil;
	}

	/**
	 * 设置Cloud事务辅助对象
	 * 
	 * @param iInterProcessMutexUtil
	 */
	public static void setInterProcessMutexUtil(IInterProcessMutexUtil iInterProcessMutexUtil) {
		ActionSessionManager.iInterProcessMutexUtil = iInterProcessMutexUtil;
	}

	/**
	 * 获取Cloud事务功能对象
	 * 
	 * @return
	 */
	public static IInterProcessMutexUtil getInterProcessMutexUtil() {
		return ActionSessionManager.iInterProcessMutexUtil;
	}

	/**
	 * 获取默认性能日志时间间隔
	 * 
	 * @return
	 */
	public static int getLogPOTime() {
		return ActionSessionManager.nLogPOTime;
	}

	/**
	 * 设置默认性能日志时间间隔
	 * 
	 * @param nLogPOTime
	 */
	public static void setLogPOTime(int nLogPOTime) {
		ActionSessionManager.nLogPOTime = nLogPOTime;
	}

	/**
	 * 获取报表性能日志时间间隔
	 * 
	 * @return
	 */
	public static int getReportLogPOTime() {
		return ActionSessionManager.nReportLogPOTime;
	}

	/**
	 * 设置报表性能日志时间间隔
	 * 
	 * @param nReportLogPOTime
	 */
	public static void setReportLogPOTime(int nReportLogPOTime) {
		ActionSessionManager.nReportLogPOTime = nReportLogPOTime;
	}

	/**
	 * 获取导入数据性能日志时间间隔
	 * 
	 * @return
	 */
	public static int getImportDataLogPOTime() {
		return ActionSessionManager.nImportDataLogPOTime;
	}

	/**
	 * 设置导入数据日志时间间隔
	 * 
	 * @param nImportDataLogPOTime
	 */
	public static void setImportDataLogPOTime(int nImportDataLogPOTime) {
		ActionSessionManager.nImportDataLogPOTime = nImportDataLogPOTime;
	}

	/**
	 * 获取导出数据性能日志时间间隔
	 * 
	 * @return
	 */
	public static int getExportDataLogPOTime() {
		return ActionSessionManager.nExportDataLogPOTime;
	}

	/**
	 * 设置导出数据日志时间间隔
	 * 
	 * @param nExportDataLogPOTime
	 */
	public static void setExportDataLogPOTime(int nExportDataLogPOTime) {
		ActionSessionManager.nExportDataLogPOTime = nExportDataLogPOTime;
	}

	/**
	 * 打开会话
	 * 
	 * @return
	 */
	static public ActionSession openSession() {
		return openSession("DEFAULT");
	}

	/**
	 * 打开新会话
	 * 
	 * @strName 会话名称
	 * @return
	 */
	static public ActionSession openSession(String strName) {
		ActionSession currentSession = actionSession.get();
		if (currentSession == null) {
			currentSession = new ActionSession();
			currentSession.setName(strName);
			actionSession.set(currentSession);
		}
		return currentSession;
	}

	/**
	 * Open an explicit session scope without changing transaction propagation.
	 * Parameters, permission caches and bypass flags are never inherited.
	 */
	static public ActionSession openNestedSession(String strName) {
		ActionSession parent = getCurrentSessionMust();
		Deque<ActionSession> closing = closingSessions.get();
		if (closing != null) {
			for (ActionSession session : closing) {
				if (session == parent) {
					throw new IllegalStateException("Cannot open a nested session from a closing callback");
				}
			}
		}
		Deque<NestedSession> sessions = nestedSessions.get();
		if (sessions != null && sessions.peek().closing) {
			throw new IllegalStateException("Cannot open a nested session from a closing callback");
		}
		ActionSession child = new ActionSession(parent);
		child.setName(strName);
		if (sessions == null) {
			sessions = new ArrayDeque<NestedSession>();
			nestedSessions.set(sessions);
		}
		sessions.push(new NestedSession(parent, child));
		actionSession.set(child);
		return child;
	}

	/**
	 * Close only the current child owned by this thread. Parent callbacks remain
	 * with their parent; this method does not commit a database transaction.
	 */
	static public void closeNestedSession(ActionSession child, boolean bCommit) {
		Deque<NestedSession> sessions = nestedSessions.get();
		NestedSession scope = sessions == null ? null : sessions.peek();
		if (scope == null || scope.child != child || actionSession.get() != child) {
			throw new IllegalStateException("Nested sessions must close in order on their owning thread");
		}
		if (scope.closing) {
			throw new IllegalStateException("Nested session close callback cannot close its own session");
		}
		scope.closing = true;
		try {
			if (bCommit) {
				for (NestedSession ancestor : sessions) {
					if (ancestor.parent.isInTransaction()) {
						// Keep the immediate parent responsible for rollback or forwarding.
						child.deferFutureActionsTo(scope.parent);
						break;
					}
				}
			}
			child.close(bCommit);
		} finally {
			sessions.pop();
			if (sessions.isEmpty()) {
				nestedSessions.remove();
			}
			actionSession.set(scope.parent);
		}
	}

	/**
	 * Execute an isolated session scope. The caller continues to own any
	 * surrounding database transaction and the request's other thread holders.
	 */
	static public Object executeNestedSession(String strName, IAction iAction, Object[] args) throws Throwable {
		ActionSession child = openNestedSession(strName);
		Throwable failure = null;
		try {
			return iAction.execute(args);
		} catch (Throwable ex) {
			failure = ex;
			throw ex;
		} finally {
			Deque<NestedSession> sessions = nestedSessions.get();
			boolean owned = false;
			if (sessions != null) {
				for (NestedSession scope : sessions) {
					if (scope.child == child) {
						owned = true;
						break;
					}
				}
			}
			if (owned) {
				Throwable closeFailure = null;
				if (sessions.peek().child != child) {
					closeFailure = new IllegalStateException("Nested action left a child session open");
				}
				while (nestedSessions.get() != null) {
					ActionSession current = nestedSessions.get().peek().child;
					try {
						closeNestedSession(current, current == child && failure == null && closeFailure == null);
					} catch (Throwable ex) {
						if (closeFailure == null) closeFailure = ex;
						else if (closeFailure != ex) closeFailure.addSuppressed(ex);
					}
					if (current == child) break;
				}
				if (closeFailure != null) {
					if (failure == null) throw closeFailure;
					if (failure != closeFailure) failure.addSuppressed(closeFailure);
				}
			}
		}
	}

	/**
	 * Own a root scope, or an explicit child when invoked from another action.
	 */
	static public Object executeSession(String strName, IAction iAction, Object[] args) throws Throwable {
		if (getCurrentSession() != null) {
			return executeNestedSession(strName, iAction, args);
		}
		ActionSession root = openSession(strName);
		Throwable failure = null;
		try {
			return iAction.execute(args);
		} catch (Throwable ex) {
			failure = ex;
			throw ex;
		} finally {
			Deque<NestedSession> sessions = nestedSessions.get();
			boolean owned = getCurrentSession() == root;
			if (sessions != null) {
				for (NestedSession scope : sessions) {
					if (scope.parent == root) owned = true;
				}
			}
			if (owned) {
				Throwable closeFailure = null;
				if (getCurrentSession() != root) {
					closeFailure = new IllegalStateException("Action left a child session open");
				}
				while (getCurrentSession() != root && nestedSessions.get() != null) {
					try {
						closeNestedSession(getCurrentSession(), false);
					} catch (Throwable ex) {
						if (closeFailure == null) closeFailure = ex;
						else if (closeFailure != ex) closeFailure.addSuppressed(ex);
					}
				}
				if (getCurrentSession() == root) {
					try {
						closeSession(failure == null && closeFailure == null);
					} catch (Throwable ex) {
						if (closeFailure == null) closeFailure = ex;
						else if (closeFailure != ex) closeFailure.addSuppressed(ex);
					}
				}
				if (closeFailure != null) {
					if (failure == null) throw closeFailure;
					if (failure != closeFailure) failure.addSuppressed(closeFailure);
				}
			}
		}
	}

	/**
	 * Roll back leaked request scopes and discard response state before this
	 * worker can serve another request. Cleanup must not mask a request failure.
	 */
	static public void clearThreadState() {
		try {
			while (getCurrentSession() != null) {
				ActionSession current = getCurrentSession();
				Deque<NestedSession> scopes = nestedSessions.get();
				ActionSession parent = scopes != null && scopes.peek().child == current
						? scopes.peek().parent : null;
				try {
					closeSession(false);
				} catch (Throwable ex) {
					log.warn("Unable to roll back a leaked action session", ex);
				}
				if (getCurrentSession() != parent) break;
			}
		} finally {
			actionSession.remove();
			nestedSessions.remove();
			closingSessions.remove();
			actionInfoBuilder.remove();
			headers.remove();
			downloadFile.remove();
		}
	}

	// /**
	// * 打开新会话
	// * @strName 会话名称
	// * @bTopSession true 只打开顶级，如果顶级操作会话已经存在，则直接返回顶级会话，false，如顶级操作会话已经存在，则创建子会话
	// * @return
	// */
	// static public ActionSession openSession(String strName,boolean
	// bTopSession) {
	// ActionSession currentSession = actionSession.get();
	// if(currentSession!=null ){
	// if(bTopSession)
	// return currentSession;
	// return currentSession.openChildSession(strName);
	// }
	//
	// currentSession = new ActionSession();
	// currentSession.setName(strName);
	// actionSession.set(currentSession);
	// return currentSession;
	// }

	// /**
	// * 关闭当前会话
	// * @return
	// */
	// static public void closeSession() {
	// closeSession(true);
	// }

	/**
	 * 关闭当前会话
	 * 
	 * @param bCommit
	 *            是否提交
	 * @return
	 */
	static public void closeSession(boolean bCommit) {
		ActionSession currentSession = actionSession.get();
		if (currentSession != null) {
			Deque<NestedSession> sessions = nestedSessions.get();
			if (sessions != null && sessions.peek().child == currentSession) {
				closeNestedSession(currentSession, bCommit);
				return;
			}
			Deque<ActionSession> closing = closingSessions.get();
			if (closing == null) {
				closing = new ArrayDeque<ActionSession>();
				closingSessions.set(closing);
			}
			closing.push(currentSession);
			try {
				currentSession.close(bCommit);
			} finally {
				closing.pop();
				if (closing.isEmpty()) closingSessions.remove();
				// Keep a replacement session opened by a close callback.
				if (actionSession.get() == currentSession) {
					actionSession.remove();
				}
			}
		}

	}

	/**
	 * 获取当前会话
	 * 
	 * @return
	 */
	static public ActionSession getCurrentSession() {
		ActionSession actionSession2 = actionSession.get();
		if (actionSession2 != null)
			// return actionSession2.getCurrentSession();
			return actionSession2;
		return null;
	}

	/**
	 * 获取当前会话，必须存在
	 * 
	 * @return
	 */
	static public ActionSession getCurrentSessionMust() {
		ActionSession actionSession2 = getCurrentSession();
		if (actionSession2 == null) {
			throw new RuntimeException("当前操作会话无效");
		}
		return actionSession2;
	}

	/**
	 * 获取当前会话
	 * 
	 * @param bCreateIfNotExists
	 *            不存在时建立
	 * @return
	 */
	static public ActionSession getCurrentSession(boolean bCreateIfNotExists) {
		ActionSession actionSession2 = actionSession.get();
		if (actionSession2 == null && bCreateIfNotExists) {
			return openSession();
		}
		return actionSession2;
		// if(actionSession2==null)
		// return null;
		// return actionSession2.getCurrentSession();
	}

	/**
	 * 附加当前操作信息
	 * 
	 * @param strInfo
	 */
	public static void appendActionInfo(String strInfo) {
		StringBuilder stringBuilder = getActionInfoBuilder();
		if (stringBuilder != null) {
			stringBuilder.append(strInfo);
		}
		// if (getCurrentSession() == null) {
		// return;
		// }
		// getCurrentSession().appendActionInfo(strInfo);
	}

	/**
	 * 获取当前操作信息
	 * 
	 * @param strInfo
	 */
	public static String getActionInfo() {
		StringBuilder stringBuilder = getActionInfoBuilder();
		if (stringBuilder != null) {
			return stringBuilder.toString();
		}

		return null;
	}

	/**
	 * 获取当前的用户上下文
	 * 
	 * @return
	 */
	public static IUserContext getUserContext() {
		if (getCurrentSession() != null) {
			return getCurrentSession().getUserContext();
		}
		return UserContext.getCurrent();
	}

	/**
	 * 获取当前用户上下文（必须存在）
	 * 
	 * @return
	 */
	public static IUserContext getUserContextMust() {
		IUserContext iUserContext = getUserContext();
		if (iUserContext == null) {
			throw new RuntimeException("用户上下文对象无效");
		}
		return iUserContext;
	}

	/**
	 * 获取当前的应用上下文
	 * 
	 * @return
	 */
	public static IAppContext getAppContext() {
		if (getCurrentSession() != null) {
			return getCurrentSession().getAppContext();
		}
		if (UserContext.getCurrent() != null) {
			return UserContext.getCurrent().getAppContext();
		}
		return null;
	}

	/**
	 * 获取当前的应用上下文（没有则建立）
	 * 
	 * @return
	 */
	public static IAppContext getAppContextIf() {
		IAppContext iAppContext = getAppContext();
		if (iAppContext == null) {
			iAppContext = AppContext.newInstance(null);
			getCurrentSessionMust().setAppContext(iAppContext);
		}
		return iAppContext;
	}

	/**
	 * 获取当前应用上下文（必须存在）
	 * 
	 * @return
	 */
	public static IAppContext getAppContextMust() {
		IAppContext iAppContext = getAppContext();
		if (iAppContext == null) {
			throw new RuntimeException("应用上下文对象无效");
		}
		return iAppContext;
	}

	/**
	 * 获取当前的Web上下文
	 * 
	 * @return
	 */
	public static IWebContext getWebContext() {
		if (UserContext.getCurrent() != null) {
			return UserContext.getCurrent().getWebContext();
		}
		return null;
	}

	/**
	 * 获取当前Web上下文（必须存在）
	 * 
	 * @return
	 */
	public static IWebContext getWebContextMust() {
		IWebContext iWebContext = getWebContext();
		if (iWebContext == null) {
			throw new RuntimeException("Web上下文对象无效");
		}
		return iWebContext;
	}

	/**
	 * 执行事务控制行为
	 * 
	 * @param iAction
	 * @param args
	 * @param nPropagation
	 *            事务控制模式
	 * @return
	 * @throws Throwable
	 */
	public static Object execute(IAction iAction, Object[] args, int nPropagation) throws Throwable {
		boolean bOpenActionSession = (ActionSessionManager.getCurrentSession() == null);
		ActionSession currentSession = ActionSessionManager.openSession();
		Throwable failure = null;
		try {
			return currentSession.execute(null, iAction, args, nPropagation);
		} catch (Throwable ex) {
			failure = ex;
			throw ex;
		} finally {
			if (bOpenActionSession && ActionSessionManager.getCurrentSession() == currentSession) {
				if (failure == null) {
					ActionSessionManager.closeSession(true);
				} else {
					try {
						ActionSessionManager.closeSession(false);
					} catch (Throwable closeFailure) {
						if (closeFailure != failure) {
							failure.addSuppressed(closeFailure);
						}
					}
				}
			}
		}
	}

	/**
	 * 执行Cloud事务处理
	 * 
	 * @param iAction
	 * @param args
	 * @param strInterProcessLock
	 * @return
	 * @throws Throwable
	 */
	public static Object execute(IAction iAction, Object[] args, String strInterProcessLock) throws Throwable {
		return execute(iAction, args, strInterProcessLock, ITransactionalUtil.PROPAGATION_UNKNOWN);
	}

	/**
	 * 执行Cloud事务处理（ 指定超时）
	 * 
	 * @param iAction
	 * @param args
	 * @param strInterProcessLock
	 * @param time
	 * @param unit
	 * @return
	 * @throws Throwable
	 */
	public static Object execute(IAction iAction, Object[] args, String strInterProcessLock, long time, TimeUnit unit) throws Throwable {
		return execute(iAction, args, strInterProcessLock, time, unit, ITransactionalUtil.PROPAGATION_UNKNOWN);
	}

	/**
	 * 执行Cloud事务处理，并联合本地事务模式
	 * 
	 * @param iAction
	 * @param args
	 * @param strInterProcessLock
	 * @param nPropagation
	 * @return
	 * @throws Throwable
	 */
	public static Object execute(IAction iAction, Object[] args, String strInterProcessLock, int nPropagation) throws Throwable {
		IInterProcessMutexUtil iInterProcessMutexUtil = getInterProcessMutexUtil();
		if (iInterProcessMutexUtil != null) {
			return iInterProcessMutexUtil.execute(new IAction() {
				@Override
				public Object execute(Object[] args) throws Throwable {
					return ActionSessionManager.execute(iAction, args, nPropagation);
				}
			}, args, strInterProcessLock);
		} else {
			log.warn(String.format("未定义Cloud事务辅助对象，忽略Cloud事务模式"));
			return execute(iAction, args, nPropagation);
		}
	}

	/**
	 * 执行Cloud事务处理，并联合本地事务模式
	 * 
	 * @param iAction
	 * @param args
	 * @param strInterProcessLock
	 * @param strSessionId
	 *            会话标识
	 * @param nPropagation
	 * @return
	 * @throws Throwable
	 */
	public static Object execute(IAction iAction, Object[] args, String strInterProcessLock, String strSessionId, int nPropagation) throws Throwable {
		IInterProcessMutexUtil iInterProcessMutexUtil = getInterProcessMutexUtil();
		if (iInterProcessMutexUtil != null) {
			return iInterProcessMutexUtil.execute(new IAction() {
				@Override
				public Object execute(Object[] args) throws Throwable {
					return ActionSessionManager.execute(iAction, args, nPropagation);
				}
			}, args, strInterProcessLock, strSessionId);
		} else {
			log.warn(String.format("未定义Cloud事务辅助对象，忽略Cloud事务模式"));
			return execute(iAction, args, nPropagation);
		}
	}

	/**
	 * 执行Cloud事务处理（ 指定超时），并联合本地事务模式
	 * 
	 * @param iAction
	 * @param args
	 * @param strInterProcessLock
	 * @param time
	 * @param unit
	 * @param nPropagation
	 * @return
	 * @throws Throwable
	 */
	public static Object execute(IAction iAction, Object[] args, String strInterProcessLock, long time, TimeUnit unit, int nPropagation) throws Throwable {
		IInterProcessMutexUtil iInterProcessMutexUtil = getInterProcessMutexUtil();
		if (iInterProcessMutexUtil != null) {
			return iInterProcessMutexUtil.execute(new IAction() {
				@Override
				public Object execute(Object[] args) throws Throwable {
					return ActionSessionManager.execute(iAction, args, nPropagation);
				}
			}, args, strInterProcessLock, time, unit);
		} else {
			log.warn(String.format("未定义Cloud事务辅助对象，忽略Cloud事务模式"));
			return execute(iAction, args, strInterProcessLock, nPropagation);
		}
	}

	/**
	 * 执行Cloud事务处理（ 指定超时），并联合本地事务模式
	 * 
	 * @param iAction
	 * @param args
	 * @param strInterProcessLock
	 * @param strSessionId
	 *            会话标识
	 * @param time
	 * @param unit
	 * @param nPropagation
	 * @return
	 * @throws Throwable
	 */
	public static Object execute(IAction iAction, Object[] args, String strInterProcessLock, String strSessionId, long time, TimeUnit unit, int nPropagation) throws Throwable {
		IInterProcessMutexUtil iInterProcessMutexUtil = getInterProcessMutexUtil();
		if (iInterProcessMutexUtil != null) {
			return iInterProcessMutexUtil.execute(new IAction() {
				@Override
				public Object execute(Object[] args) throws Throwable {
					return ActionSessionManager.execute(iAction, args, nPropagation);
				}
			}, args, strInterProcessLock, strSessionId, time, unit);
		} else {
			log.warn(String.format("未定义Cloud事务辅助对象，忽略Cloud事务模式"));
			return execute(iAction, args, strInterProcessLock, nPropagation);
		}
	}

	/**
	 * 设置操作信息构建器
	 * 
	 * @param stringBuilder
	 */
	public static void setActionInfoBuilder(StringBuilder stringBuilder) {
		ActionSessionManager.actionInfoBuilder.set(stringBuilder);
	}

	/**
	 * 获取操作信息构建器
	 * 
	 * @return
	 */
	public static StringBuilder getActionInfoBuilder() {
		return ActionSessionManager.actionInfoBuilder.get();
	}

	/**
	 * 获取操作信息构建器（不存在时建立）
	 * 
	 * @return
	 */
	public static StringBuilder getActionInfoBuilderIf() {
		StringBuilder stringBuilder = ActionSessionManager.actionInfoBuilder.get();
		if (stringBuilder == null) {
			stringBuilder = new StringBuilder();
			ActionSessionManager.actionInfoBuilder.set(stringBuilder);
		}
		return stringBuilder;
	}

	/**
	 * 设置反馈头部集合
	 * 
	 * @param stringBuilder
	 */
	public static void setResponseHeaders(MultiValueMap<String, String> headers) {
		ActionSessionManager.headers.set(headers);
	}

	/**
	 * 获取反馈头部集合
	 * 
	 * @return
	 */
	public static MultiValueMap<String, String> getResponseHeaders() {
		return ActionSessionManager.headers.get();
	}

	/**
	 * 获取反馈头部集合（不存在时建立）
	 * 
	 * @return
	 */
	public static MultiValueMap<String, String> getResponseHeadersIf() {
		MultiValueMap<String, String> headers = ActionSessionManager.headers.get();
		if (headers == null) {
			headers = new LinkedMultiValueMap<String, String>();
			ActionSessionManager.headers.set(headers);
		}
		return headers;
	}

	/**
	 * 设置下载文件
	 * 
	 * @param downloadFile
	 */
	public static void setDownloadFile(java.io.File downloadFile) {
		ActionSessionManager.downloadFile.set(downloadFile);
	}

	/**
	 * 获取下载文件
	 * 
	 * @return
	 */
	public static java.io.File getDownloadFile() {
		return ActionSessionManager.downloadFile.get();
	}

	/**
	 * 设置下载文件
	 * 
	 * @param stringBuilder
	 */
	public static void setDownloadFile(Object data) {
		if (data == null) {
			ActionSessionManager.downloadFile.set(null);
			return;
		}
		if (data instanceof java.io.File) {
			setDownloadFile((java.io.File) data);
			return;
		}

		if (data instanceof IFile) {
			String strLocalPath = ((IFile) data).getLocalPath();
			if (ObjectUtils.isEmpty(strLocalPath)) {
				throw new IllegalArgumentException(String.format("传入文件对象未携带本地路径"));
			}
			setDownloadFile(new java.io.File(strLocalPath));
			return;
		}

		if (data instanceof String) {
			setDownloadFile(new java.io.File((String) data));
			return;
		}

		throw new IllegalArgumentException(String.format("无法识别的传入数据"));
	}

	public static void beginTrans() throws Throwable {
		beginTrans(ITransactionalUtil.PROPAGATION_REQUIRED);
	}

	public static void beginTrans(int propagation) throws Throwable {
		ITransactionalUtil iTransactionalUtil = getTransactionalUtilMust();
		iTransactionalUtil.begin(propagation);
	}

	public static void commitTrans() throws Throwable {
		ITransactionalUtil iTransactionalUtil = getTransactionalUtilMust();
		iTransactionalUtil.commit();
	}

	public static void rollbackTrans() throws Throwable {
		ITransactionalUtil iTransactionalUtil = getTransactionalUtilMust();
		iTransactionalUtil.rollback();

	}
}
