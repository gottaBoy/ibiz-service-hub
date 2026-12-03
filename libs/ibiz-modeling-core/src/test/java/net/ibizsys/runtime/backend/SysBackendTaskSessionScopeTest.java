package net.ibizsys.runtime.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.ibizsys.runtime.security.IUserContext;
import net.ibizsys.runtime.util.ActionSession;
import net.ibizsys.runtime.util.ActionSessionManager;
import net.ibizsys.runtime.util.AppContext;
import net.ibizsys.runtime.util.IAction;

class SysBackendTaskSessionScopeTest {
    static class Task extends SysBackendTaskRuntimeBase {
        IAction action;

        @Override
        public String getName() {
            return "owned-background-task";
        }

        @Override
        protected IUserContext getUserContext() {
            return null;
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
    void clearThread() {
        ActionSessionManager.clearThreadState();
    }

    @Test
    void realBackgroundEntryUsesAnIsolatedChildAndRestoresParentAfterFailure() {
        ActionSession parent = ActionSessionManager.openSession("request");
        parent.setAppContext(new AppContext());
        parent.getAppContext().set("PSDEVSLNSYS", "parent-library");
        parent.setDefaultDynaInstId("parent-instance");
        parent.setIgnoreCheck(true);
        parent.setActionParam("grant", "parent-grant");
        IUserContext caller = (IUserContext)Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {IUserContext.class}, (object, method, args) -> null);
        parent.setUserContext(caller);
        Exception failure = new Exception("task failed");
        Task task = new Task() {
            @Override
            protected IUserContext getUserContext() {
                throw new AssertionError("A nested task retains its caller identity");
            }
        };
        task.action = args -> {
            ActionSession child = ActionSessionManager.getCurrentSessionMust();
            assertNotSame(parent, child);
            assertFalse(child.isIgnoreCheck());
            assertNull(child.getActionParam("grant"));
            assertSame(caller, child.getUserContext());
            assertEquals("task-instance", child.getDefaultDynaInstId());
            child.getAppContext().set("PSDEVSLNSYS", "task-library");
            throw failure;
        };
        assertSame(failure, assertThrows(Throwable.class, task::run));
        assertSame(parent, ActionSessionManager.getCurrentSession());
        assertEquals("parent-instance", parent.getDefaultDynaInstId());
        assertEquals("parent-library", parent.getAppContext().get("PSDEVSLNSYS"));
        assertEquals("parent-grant", parent.getActionParam("grant"));
    }

    @Test
    void realBackgroundEntryClosesTheRootItCreated() throws Throwable {
        Task task = new Task();
        task.action = args -> {
            assertEquals("owned-background-task", ActionSessionManager.getCurrentSessionMust().getName());
            return args[1];
        };
        assertEquals("task-parameter", task.run());
        assertNull(ActionSessionManager.getCurrentSession());
    }
}
