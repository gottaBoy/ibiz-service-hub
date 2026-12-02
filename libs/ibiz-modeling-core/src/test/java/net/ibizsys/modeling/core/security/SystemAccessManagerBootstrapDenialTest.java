package net.ibizsys.modeling.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.util.Locale;
import com.fasterxml.jackson.databind.JsonNode;
import net.ibizsys.central.ISystemRuntime;
import net.ibizsys.central.SystemRuntime;
import net.ibizsys.central.cloud.core.security.AuthenticationUser;
import net.ibizsys.central.cloud.core.security.IEmployeeContext;
import net.ibizsys.central.cloud.core.service.util.ResponseExceptionHandler;
import net.ibizsys.central.cloud.core.util.domain.AppData;
import net.ibizsys.central.dataentity.IDataEntityRuntime;
import net.ibizsys.central.sysutil.ISysCacheUtilRuntime;
import net.ibizsys.central.util.SearchContextDTO;
import net.ibizsys.modeling.core.dataentity.dto.PSDevUserDTO;
import net.ibizsys.runtime.SystemRuntimeException;
import net.ibizsys.runtime.security.IUserContext;
import net.ibizsys.runtime.security.UserContext;
import net.ibizsys.runtime.util.Errors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContext;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

class SystemAccessManagerBootstrapDenialTest {
    private Authentication previousAuthentication;
    private IUserContext previousUserContext;
    private LocaleContext previousLocaleContext;

    private static final class Manager extends SystemAccessManagerBase {
        final IDataEntityRuntime developerRuntime = (IDataEntityRuntime) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {IDataEntityRuntime.class},
                (proxy, method, args) -> {
                    if ("createSearchContext".equals(method.getName())) return new SearchContextDTO();
                    if ("selectOne".equals(method.getName())) {
                        if (this.readFailure != null) throw this.readFailure;
                        return this.developer;
                    }
                    throw new AssertionError("Unexpected developer runtime method: " + method.getName());
                });
        final SystemRuntime runtime = new SystemRuntime() {
            @Override
            public IDataEntityRuntime getDataEntityRuntime(String name, boolean tryMode) {
                assertEquals("PSDEVUSER", name);
                assertEquals(false, tryMode);
                return developerRuntime;
            }
        };
        final AppData base = new AppData();
        PSDevUserDTO developer;
        RuntimeException readFailure;
        RuntimeException cacheFailure;
        int cacheWrites;
        int rootReads;

        Manager() {
            base.set("version", "native-base-version");
            base.getContextIf().set("srfsystemid", "ibizmodeling");
            setSysCacheUtilRuntime((ISysCacheUtilRuntime) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ISysCacheUtilRuntime.class},
                    (proxy, method, args) -> {
                        if ("set".equals(method.getName())) {
                            cacheWrites++;
                            if (cacheFailure != null) throw cacheFailure;
                            assertEquals(PSDevUserCacheCodec.Entry.class, args[2].getClass());
                            return null;
                        }
                        throw new AssertionError("Unexpected cache method: " + method.getName());
                    }));
        }

        @Override
        public ISystemRuntime getSystemRuntime() {
            return runtime;
        }

        @Override
        public IPSDevUser getCurrentPSDevUser() {
            return null;
        }

        @Override
        public boolean testSysUserRole(IEmployeeContext employee, String role) {
            assertEquals(USERROLE_WXMP_USERS, role);
            return false;
        }

        @Override
        public IPSDevSysUser getCurrentPSDevSysUser(boolean tryMode) {
            assertEquals(true, tryMode);
            rootReads++;
            return null;
        }

        @Override
        protected AppData onGetAppData(AppData ignored, String system, String org) {
            assertEquals("ibizmodeling", system);
            assertEquals("native-org", org);
            return base;
        }

        IPSDevUser resolve() throws Throwable {
            return getPSDevUser(new AppData());
        }
    }

    @BeforeEach
    void installNormalIdentity() {
        previousAuthentication = SecurityContextHolder.getContext().getAuthentication();
        previousUserContext = UserContext.getCurrent();
        previousLocaleContext = LocaleContextHolder.getLocaleContext();
        LocaleContextHolder.setLocale(Locale.ENGLISH);
        AuthenticationUser user = new AuthenticationUser();
        user.setUsername("native-account");
        user.setLoginname("native-account");
        user.setUserid("native-person");
        user.setToken("private-native-test-token");
        user.setExpirein(60);
        IEmployeeContext employee = (IEmployeeContext) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {IEmployeeContext.class},
                (proxy, method, args) -> {
                    if ("getUserid".equals(method.getName())) return "native-person";
                    if ("getUsername".equals(method.getName())) return "Native person";
                    if ("getTenant".equals(method.getName())) return "native-center";
                    if ("getAppContext".equals(method.getName())) return null;
                    throw new AssertionError("Unexpected employee call: " + method.getName());
                });
        AuthenticationUser.setCurrent(user, employee);
    }

    @AfterEach
    void restoreIdentity() {
        SecurityContextHolder.getContext().setAuthentication(previousAuthentication);
        UserContext.setCurrent(previousUserContext);
        LocaleContextHolder.setLocaleContext(previousLocaleContext);
    }

    private PSDevUserDTO existingDeveloper() {
        PSDevUserDTO value = new PSDevUserDTO();
        value.setPSDevUserId("native-developer");
        value.setPSDevCenterId("native-center");
        value.setPSDevUserName("Existing developer");
        value.set("adminmode", 0);
        return value;
    }

    private int responseStatus(SystemRuntimeException failure) {
        return new ResponseExceptionHandler().getResponseEntity(failure).getStatusCodeValue();
    }

    @Test
    void missingDeveloperIsTypedDenialWithoutCacheOrRootEffects() {
        Manager manager = new Manager();
        SystemRuntimeException failure = assertThrows(SystemRuntimeException.class, manager::resolve);
        assertEquals(Errors.ACCESSDENY, failure.getErrorCode());
        assertEquals("The authenticated account has no current developer identity", failure.getMessage());
        assertEquals(403, responseStatus(failure));
        assertEquals(0, manager.cacheWrites);
        assertEquals(0, manager.rootReads);
    }

    @Test
    void missingDeveloperUsesChineseLocaleWithoutChangingPermissionCode() {
        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
        Manager manager = new Manager();
        SystemRuntimeException failure = assertThrows(SystemRuntimeException.class,
                () -> manager.getAppData("ibizmodeling", "native-org"));
        org.springframework.http.ResponseEntity<?> response = new ResponseExceptionHandler().getResponseEntity(failure);
        assertEquals(403, response.getStatusCodeValue());
        JsonNode body = (JsonNode) response.getBody();
        assertEquals(Errors.ACCESSDENY, body.get("code").asInt());
        assertEquals("\u5f53\u524d\u8d26\u53f7\u672a\u7ed1\u5b9a\u5f00\u53d1\u7528\u6237", body.get("message").asText());
    }

    @Test
    void appDataWrapperPreservesTypedDenialThroughRealResponseHandler() {
        Manager manager = new Manager();
        SystemRuntimeException failure = assertThrows(SystemRuntimeException.class,
                () -> manager.getAppData("ibizmodeling", "native-org"));
        assertEquals(Errors.INTERNALERROR, failure.getErrorCode());
        assertEquals(SystemRuntimeException.class, failure.getCause().getClass());
        assertEquals(Errors.ACCESSDENY, ((SystemRuntimeException) failure.getCause()).getErrorCode());
        assertEquals(403, responseStatus(failure));
        assertEquals(0, manager.cacheWrites);
        assertEquals(0, manager.rootReads);
    }

    @Test
    void existingNativeDeveloperAndCacheWriteRemainUnchanged() throws Throwable {
        Manager manager = new Manager();
        PSDevUserDTO developer = existingDeveloper();
        manager.developer = developer;
        IPSDevUser resolved = manager.resolve();
        assertFalse(resolved.isAdminMode());
        assertEquals("native-center", resolved.getPSDevCenterId());
        assertEquals("native-developer", resolved.getPSDevUserId());
        assertEquals("native-account", resolved.getLoginName());
        assertEquals(1, manager.cacheWrites);
    }

    @Test
    void existingDeveloperKeepsRootlessBaseAppDataAndDoesNotGainModelContext() {
        Manager manager = new Manager();
        manager.developer = existingDeveloper();
        AppData result = manager.getAppData("ibizmodeling", "native-org");
        assertSame(manager.base, result);
        assertEquals("native-base-version", result.get("version"));
        assertEquals("ibizmodeling", result.getContextIf().get("srfsystemid"));
        assertFalse(result.contains(SystemAccessManagerBase.APPDATA_MODEL_CONTEXT));
        assertEquals(1, manager.cacheWrites);
        assertEquals(1, manager.rootReads);
    }

    @Test
    void developerReadFailureRemains500AndCannotBecomeMissingIdentityDenial() {
        Manager manager = new Manager();
        manager.readFailure = new IllegalStateException("database unavailable");
        SystemRuntimeException failure = assertThrows(SystemRuntimeException.class,
                () -> manager.getAppData("ibizmodeling", "native-org"));
        assertSame(manager.readFailure, failure.getCause());
        assertEquals(500, responseStatus(failure));
        assertEquals(0, manager.cacheWrites);
        assertEquals(0, manager.rootReads);
    }

    @Test
    void cacheFailureWithExistingDeveloperRemains500() {
        Manager manager = new Manager();
        manager.developer = existingDeveloper();
        manager.cacheFailure = new IllegalStateException("cache unavailable");
        SystemRuntimeException failure = assertThrows(SystemRuntimeException.class,
                () -> manager.getAppData("ibizmodeling", "native-org"));
        assertSame(manager.cacheFailure, failure.getCause());
        assertEquals(500, responseStatus(failure));
        assertEquals(1, manager.cacheWrites);
        assertEquals(0, manager.rootReads);
    }

    @Test
    void ordinaryFailureWithSameWordsIsNotPermissionDenial() {
        Manager manager = new Manager();
        manager.readFailure = new IllegalStateException("The authenticated account has no current developer identity");
        SystemRuntimeException failure = assertThrows(SystemRuntimeException.class,
                () -> manager.getAppData("ibizmodeling", "native-org"));
        assertEquals(500, responseStatus(failure));
    }
}
