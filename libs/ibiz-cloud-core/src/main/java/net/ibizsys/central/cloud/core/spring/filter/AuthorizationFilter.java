package net.ibizsys.central.cloud.core.spring.filter;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import javax.annotation.PostConstruct;
import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.util.ReflectionUtils;

import net.ibizsys.central.cloud.core.IServiceHub;
import net.ibizsys.central.cloud.core.servlet.IServiceHubFilter;
import net.ibizsys.runtime.util.ActionSessionManager;
import net.ibizsys.runtime.util.ITransactionalUtil;
import net.ibizsys.runtime.util.ActionSession;

@Component
public class AuthorizationFilter extends OncePerRequestFilter {

	private static final ThreadLocal<Integer> dispatchDepth = new ThreadLocal<>();

	@Autowired
	IServiceHub iServiceHub;

	IServiceHubFilter iServiceHubFilter = null;

	public AuthorizationFilter() {

	}

	@PostConstruct
	protected void postConstruct() {
		if (iServiceHub instanceof IServiceHubFilter) {
			this.iServiceHubFilter = (IServiceHubFilter) iServiceHub;
		}
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
		Integer previous = dispatchDepth.get();
		dispatchDepth.set(previous == null ? 1 : previous + 1);
		try {
			filterDispatch(request, response, chain, previous != null);
		} finally {
			if (previous == null) dispatchDepth.remove();
			else dispatchDepth.set(previous);
		}
	}

	private void filterDispatch(HttpServletRequest request, HttpServletResponse response, FilterChain chain, boolean nested)
			throws ServletException, IOException {
		ActionSession parent = nested ? ActionSessionManager.getCurrentSession() : null;
		org.springframework.util.MultiValueMap<String, String> parentHeaders = nested ? ActionSessionManager.getResponseHeaders() : null;
		StringBuilder parentActionInfo = nested ? ActionSessionManager.getActionInfoBuilder() : null;
		java.io.File parentDownload = nested ? ActionSessionManager.getDownloadFile() : null;
		if (!nested) ActionSessionManager.clearThreadState();
		ITransactionalUtil utility = ActionSessionManager.getTransactionalUtil();
		Method close = null;
		Object marker = null;
		Throwable failure = null;
		try {
			if (nested) {
				ActionSessionManager.setResponseHeaders(null);
				ActionSessionManager.setActionInfoBuilder(null);
				ActionSessionManager.setDownloadFile((java.io.File)null);
				if (parent != null) ActionSessionManager.openNestedSession("REQUEST_DISPATCH");
			}
			if (utility != null) {
				Method open = ReflectionUtils.findMethod(utility.getClass(), "openRequestTransactionScope");
				close = ReflectionUtils.findMethod(utility.getClass(), "closeRequestTransactionScope", Object.class);
				if (open == null || close == null || !Modifier.isPublic(open.getModifiers())
						|| !Modifier.isPublic(close.getModifiers()) || Modifier.isStatic(open.getModifiers())
						|| Modifier.isStatic(close.getModifiers()) || open.getReturnType() != Object.class
						|| close.getReturnType() != void.class) {
					throw new IllegalStateException("A03: configured transaction utility lacks paired request ownership hooks");
				}
				marker = invoke(open, utility);
				if (marker == null) throw new IllegalStateException("A03: request ownership hook returned no marker");
			}
			boolean redispatch = request != null
					&& request.getDispatcherType() != javax.servlet.DispatcherType.REQUEST;
			if (redispatch || this.iServiceHubFilter == null || this.iServiceHubFilter.doFilter(request, response)) {
				chain.doFilter(request, response);
			}
		} catch (Throwable ex) {
			failure = ex;
		} finally {
			try {
				if (marker != null) invoke(close, utility, marker);
			} catch (Throwable ex) {
				if (failure == null) failure = ex;
				else if (failure != ex) {
					boolean included = false;
					for (Throwable existing : failure.getSuppressed()) if (existing == ex) included = true;
					if (!included) failure.addSuppressed(ex);
				}
			} finally {
				try {
					if (!nested || parent == null) ActionSessionManager.clearThreadState();
					else {
						while (ActionSessionManager.getCurrentSession() != parent
								&& ActionSessionManager.getCurrentSession() != null) {
							ActionSession current = ActionSessionManager.getCurrentSession();
							try {
								ActionSessionManager.closeNestedSession(current, false);
							} catch (Throwable ex) {
								if (failure == null) failure = ex;
								else if (failure != ex) failure.addSuppressed(ex);
								if (ActionSessionManager.getCurrentSession() == current) break;
							}
						}
					}
				} finally {
					if (nested) {
						ActionSessionManager.setResponseHeaders(parentHeaders);
						ActionSessionManager.setActionInfoBuilder(parentActionInfo);
						ActionSessionManager.setDownloadFile(parentDownload);
					}
				}
			}
		}
		if (failure instanceof IOException) throw (IOException)failure;
		if (failure instanceof ServletException) throw (ServletException)failure;
		if (failure instanceof RuntimeException) throw (RuntimeException)failure;
		if (failure instanceof Error) throw (Error)failure;
		if (failure != null) throw new ServletException("Request transaction cleanup failed", failure);
	}

	private static Object invoke(Method method, Object target, Object... arguments) throws Throwable {
		try {
			return method.invoke(target, arguments);
		} catch (InvocationTargetException ex) {
			throw ex.getTargetException();
		}
	}

	@Override
	protected void doFilterNestedErrorDispatch(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		this.doFilterInternal(request, response, chain);
	}

	@Override
	protected boolean shouldNotFilterAsyncDispatch() {
		return false;
	}

	@Override
	protected boolean shouldNotFilterErrorDispatch() {
		return false;
	}

}
