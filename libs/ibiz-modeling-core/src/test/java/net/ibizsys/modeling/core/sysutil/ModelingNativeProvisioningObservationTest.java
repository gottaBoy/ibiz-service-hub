package net.ibizsys.modeling.core.sysutil;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import net.ibizsys.central.ISystemRuntime;
import net.ibizsys.central.ISystemRuntimeSetting;
import net.ibizsys.central.cloud.core.IServiceSystemRuntimeBase;
import net.ibizsys.central.cloud.core.security.AuthenticationUser;
import net.ibizsys.central.cloud.core.security.IEmployeeContext;
import net.ibizsys.central.dataentity.IDataEntityRuntime;
import net.ibizsys.central.util.EntityDTO;
import net.ibizsys.central.util.IEntityDTO;
import net.ibizsys.central.util.ISearchContextDTO;
import net.ibizsys.model.res.IPSSysUtil;
import net.ibizsys.modeling.core.security.ISystemAccessManager;
import net.ibizsys.runtime.SystemRuntimeException;
import net.ibizsys.runtime.security.IUserContext;
import net.ibizsys.runtime.security.UserContext;
import net.ibizsys.runtime.util.Errors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

class ModelingNativeProvisioningObservationTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String PREFIX = "sysutil.core.modelingnativeprovisioning.";
    private Authentication previousAuthentication;
    private IUserContext previousContext;
    private Locale previousLocale;

    @BeforeEach
    void saveContext() {
        previousAuthentication = SecurityContextHolder.getContext().getAuthentication();
        previousContext = UserContext.getCurrent();
        previousLocale = LocaleContextHolder.getLocale();
    }

    @AfterEach
    void restoreContext() {
        SecurityContextHolder.getContext().setAuthentication(previousAuthentication);
        UserContext.setCurrent(previousContext);
        LocaleContextHolder.setLocale(previousLocale);
    }

    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (instance, method, args) -> {
            if ("toString".equals(method.getName())) return "OwnedTest" + type.getSimpleName();
            if ("hashCode".equals(method.getName())) return System.identityHashCode(instance);
            if ("equals".equals(method.getName())) return instance == args[0];
            return handler.invoke(instance, method, args);
        });
    }

    static IPSSysUtil declaration(String id) {
        return proxy(IPSSysUtil.class, (instance, method, args) -> {
            if ("getId".equals(method.getName())) return id;
            throw new AssertionError("Unexpected declaration operation: " + method.getName());
        });
    }

    static final class Utility extends ModelingNativeProvisioningSysUtilRuntime {
        final ISystemRuntime runtime;
        IPSSysUtil declaration = declaration("owned-initializer");

        Utility(ISystemRuntime runtime) {
            this.runtime = runtime;
            setConfigFolder(PREFIX.substring(0, PREFIX.length() - 1));
        }

        @Override public ISystemRuntime getSystemRuntime() { return runtime; }
        @Override public IPSSysUtil getPSSysUtil() { return declaration; }
    }

    static final class Fixture {
        final Map<String, String> settings = new HashMap<>();
        final Map<String, Object> expected = new LinkedHashMap<>(Map.of(
                "tenantId", "owned-tenant", "nativeCenterId", "owned-center", "organizationId", "owned-org",
                "personId", "owned-person", "loginName", "中文-login-e\u0301", "uaaUserId", "owned-uaa",
                "deploymentSystemId", "ibizmodeling"));
        final Map<String, Object> current = new HashMap<>(expected);
        final Map<String, Object> utilities = new HashMap<>();
        final Map<String, List<EntityDTO>> rows = new HashMap<>();
        final Map<String, IDataEntityRuntime> entities = new HashMap<>();
        final List<Map<String, Object>> queries = new ArrayList<>();
        final ISystemRuntimeSetting configuration;
        final IServiceSystemRuntimeBase runtime;
        final Utility utility;
        AuthenticationUser authentication;
        IEmployeeContext employee;
        String runtimeId = "ibizmodeling";
        String defaultCenter = "owned-center";
        int lookups;
        int reads;
        int mutations;
        int employeeReads;
        String failEntity;
        boolean foreignRole;
        Runnable beforeSecondEmployee = () -> {};

        Fixture() {
            configuration = proxy(ISystemRuntimeSetting.class, (instance, method, args) -> {
                if ("getParam".equals(method.getName()))
                    return settings.containsKey(args[0]) ? settings.get(args[0]) : args[1];
                throw new AssertionError("Unexpected setting access: " + method.getName());
            });
            runtime = proxy(IServiceSystemRuntimeBase.class, (instance, method, args) -> {
                switch (method.getName()) {
                    case "getDeploySystemId": return runtimeId;
                    case "getSystemRuntimeSetting": return configuration;
                    case "getSysUtilRuntime": return utilities.get(args[0]);
                    case "getSystemAccessManager": return proxy(ISystemAccessManager.class, (object, access, values) -> {
                        if ("getDefaultDCId".equals(access.getName())) return defaultCenter;
                        throw new AssertionError("Unexpected manager access: " + access.getName());
                    });
                    case "getDataEntityRuntime":
                        lookups++;
                        return entity((String) args[0]);
                    default:
                        mutations++;
                        throw new AssertionError("Unexpected target operation: " + method.getName());
                }
            });
            utility = new Utility(runtime);
            utilities.put("owned-initializer", utility);
            add("SYS_EMP", Map.of("userid", "owned-person", "loginname", expected.get("loginName"),
                    "orgid", "owned-org", "opaque", "original-employee-secret", "memo", "中文 \ud83d\ude00"));
            add("SYS_USER_ROLE", Map.of("userid", "owned-person", "sys_user_roleid", "role-b", "opaque", "original-role-secret"));
            add("SYS_USER_ROLE", Map.of("sys_user_roleid", "role-a", "userid", "owned-person"));
            bindIdentity();
        }

        void bindIdentity() {
            authentication = new AuthenticationUser();
            authentication.setUserid((String) current.get("uaaUserId"));
            authentication.setPersonid((String) current.get("personId"));
            authentication.setUsername((String) current.get("loginName"));
            authentication.setLoginname((String) current.get("loginName"));
            authentication.setSuperuser(0);
            employee = proxy(IEmployeeContext.class, (instance, method, args) -> {
                switch (method.getName()) {
                    case "getTenant": return current.get("tenantId");
                    case "getOrgid": return current.get("organizationId");
                    case "getUserid": return current.get("personId");
                    case "getUaauserid": return current.get("uaaUserId");
                    case "getSystemid": return current.get("deploymentSystemId");
                    default: throw new AssertionError("Unexpected employee access: " + method.getName());
                }
            });
            AuthenticationUser.setCurrent(authentication, employee);
        }

        void enable() throws Exception {
            settings.put(PREFIX + "observation-enabled", "true");
            settings.put(PREFIX + "observation-system-id", "ibizmodeling");
            settings.put(PREFIX + "observation-utility-id", "owned-initializer");
            settings.put(PREFIX + "observation-identity", JSON.writeValueAsString(expected));
        }

        EntityDTO add(String entity, Map<String, ?> values) {
            EntityDTO row = new EntityDTO();
            values.forEach(row::set);
            table(entity).add(row);
            return row;
        }

        List<EntityDTO> table(String entity) {
            return rows.computeIfAbsent(entity, ignored -> new ArrayList<>());
        }

        IDataEntityRuntime entity(String name) {
            return entities.computeIfAbsent(name, ignored -> proxy(IDataEntityRuntime.class, (instance, method, args) -> {
                String operation = method.getName();
                if ("getName".equals(operation)) return name;
                if (!"get".equals(operation) && !"select".equals(operation)) {
                    mutations++;
                    throw new AssertionError("Unexpected storage operation: " + name + "." + operation);
                }
                reads++;
                if (name.equals(failEntity)) throw new IllegalStateException("Controlled storage unavailable");
                if ("SYS_EMP".equals(name) && "get".equals(operation) && ++employeeReads == 2)
                    beforeSecondEmployee.run();
                if ("get".equals(operation)) {
                    String key = "SYS_EMP".equals(name) ? "userid"
                            : "PSDEVCENTER".equals(name) ? "psdevcenterid"
                            : "PSDEVUSER".equals(name) ? "psdevuserid" : "psdevuserobjid";
                    return table(name).stream().filter(row -> args[0].equals(row.get(key))).findFirst().orElse(null);
                }
                ISearchContextDTO query = (ISearchContextDTO) args[0];
                Map<String, Object> filters = new LinkedHashMap<>();
                for (String field : List.of("psdevcenterid", "loginname", "reserver", "userid")) {
                    Object value = query.get("n_" + field + "_eq");
                    if (value != null) filters.put(field, value);
                }
                assertFalse(filters.isEmpty(), "Observation must never select an unscoped table");
                queries.add(Map.of("entity", name, "filters", filters));
                List<IEntityDTO> selected = new ArrayList<>();
                for (EntityDTO row : table(name)) {
                    if (foreignRole && "SYS_USER_ROLE".equals(name)
                            || filters.entrySet().stream().allMatch(entry -> entry.getValue().equals(row.get(entry.getKey()))))
                        selected.add(row);
                }
                return selected;
            }));
        }

        Map<String, List<Map<String, Object>>> stored() {
            Map<String, List<Map<String, Object>>> copy = new TreeMap<>();
            rows.forEach((name, values) -> {
                if (!values.isEmpty()) copy.put(name,
                        values.stream().map(row -> (Map<String, Object>) new TreeMap<>(row.any())).toList());
            });
            return copy;
        }
    }

    static SystemRuntimeException refuses(Runnable operation, String code) {
        SystemRuntimeException failure = assertThrows(SystemRuntimeException.class, operation::run);
        assertTrue(failure.getMessage().contains(code), failure.getMessage());
        return failure;
    }

    @Test
    void disabledAndUnregisteredInitializerRefuseBeforeNativeReadsEvenForSuperuser() throws Exception {
        Fixture f = new Fixture();
        f.authentication.setSuperuser(1);
        refuses(f.utility::observeCurrentInputs, "OBSERVATION_DISABLED");
        f.enable();
        f.utilities.remove("owned-initializer");
        refuses(f.utility::observeCurrentInputs, "OBSERVATION_TARGET_OR_INITIALIZER_MISMATCH");
        assertEquals(0, f.lookups);
        assertEquals(0, f.mutations);
    }

    @Test
    void missingAuthenticationAndEmployeeAreTypedDenialsWithoutNativeReads() throws Exception {
        Fixture f = new Fixture(); f.enable();
        AuthenticationUser.setCurrent(null, null);
        assertEquals(Errors.ACCESSDENY, refuses(f.utility::observeCurrentInputs, "MISSING_NATIVE_SESSION").getErrorCode());
        AuthenticationUser.setCurrent(f.authentication, null);
        assertThrows(SystemRuntimeException.class, f.utility::observeCurrentInputs);
        assertEquals(0, f.lookups);
    }

    @Test
    void everyTrustedIdentityBoundaryAndRuntimeDefaultCenterIsChecked() throws Exception {
        for (String field : List.of("tenantId", "organizationId", "personId", "loginName", "uaaUserId", "deploymentSystemId")) {
            Fixture f = new Fixture(); f.enable();
            f.current.put(field, "different-native-value");
            f.bindIdentity();
            assertThrows(SystemRuntimeException.class, f.utility::observeCurrentInputs, field);
            assertEquals(0, f.lookups);
        }
        Fixture f = new Fixture(); f.enable(); f.defaultCenter = "foreign-center";
        refuses(f.utility::observeCurrentInputs, "NATIVE_DEFAULT_CENTER_MAPPING_MISMATCH");
        assertEquals(0, f.lookups);
    }

    @Test
    void trustedIdentityShapeDuplicateFieldsAndWrongTargetRefuseBeforeDataAccess() throws Exception {
        for (String value : List.of("{}", "{\"tenantId\":\"one\",\"tenantId\":\"two\"}", "[]", "null")) {
            Fixture f = new Fixture(); f.enable();
            f.settings.put(PREFIX + "observation-identity", value);
            assertThrows(SystemRuntimeException.class, f.utility::observeCurrentInputs);
            assertEquals(0, f.lookups);
        }
        Fixture f = new Fixture(); f.enable();
        f.settings.put(PREFIX + "observation-system-id", "foreign-system");
        refuses(f.utility::observeCurrentInputs, "OBSERVATION_TARGET_OR_INITIALIZER_MISMATCH");
        assertEquals(0, f.lookups);
    }

    @Test
    void persistentEmployeeMustMatchAndLinkedEmployeesAreNeverInferredAbsent() throws Exception {
        for (String key : List.of("userid", "loginname", "orgid")) {
            Fixture f = new Fixture(); f.enable(); f.table("SYS_EMP").get(0).set(key, "other");
            refuses(f.utility::observeCurrentInputs, "UPSTREAM_NATIVE_EMPLOYEE_MISMATCH");
            assertEquals(0, f.mutations);
        }
        Fixture f = new Fixture(); f.enable();
        f.add("SYS_EMP", Map.of("userid", "linked-person", "reserver", "owned-person"));
        refuses(f.utility::observeCurrentInputs, "EXISTING_EMP_LINK_REQUIRES_SEPARATE_CLEANUP");
    }

    @Test
    void canonicalSeparateSnapshotsMatchOriginalCombinedSerializationWithoutExposingRows() throws Exception {
        Fixture f = new Fixture(); f.enable();
        Map<String, List<Map<String, Object>>> before = f.stored();
        Map<String, Object> result = f.utility.observeCurrentInputs();
        Map<?, ?> upstream = (Map<?, ?>) result.get("upstreamEmployee");
        byte[] employee = JSON.writeValueAsBytes(new TreeMap<>(f.table("SYS_EMP").get(0).any()));
        List<String> roles = new ArrayList<>();
        for (EntityDTO row : f.table("SYS_USER_ROLE")) roles.add(JSON.writeValueAsString(new TreeMap<>(row.any())));
        Collections.sort(roles);
        assertEquals(hex(employee), upstream.get("employeeSha256"));
        assertEquals(hex(JSON.writeValueAsBytes(roles)), upstream.get("roleLinksSha256"));
        Method original = ModelingNativeProvisioningSysUtilRuntime.class.getDeclaredMethod(
                "employeeState", IDataEntityRuntime.class, IDataEntityRuntime.class, JsonNode.class);
        original.setAccessible(true);
        assertEquals(original.invoke(null, f.entity("SYS_EMP"), f.entity("SYS_USER_ROLE"), JSON.valueToTree(f.expected)),
                result.get("combinedPreservationSha256"));
        String output = JSON.writeValueAsString(result);
        assertFalse(output.contains("original-employee-secret"));
        assertFalse(output.contains("original-role-secret"));
        assertEquals(before, f.stored());
        assertSame(f.authentication, AuthenticationUser.getCurrent());
        assertSame(f.employee, UserContext.getCurrent());
        assertEquals(Map.of(), f.utility.getLastResult());
        assertEquals(0, f.mutations);
        Collections.reverse(f.table("SYS_USER_ROLE"));
        assertEquals(upstream, f.utility.observeCurrentInputs().get("upstreamEmployee"));
    }

    @Test
    void absentOwnNamespaceCountsAreNativeAndForeignCenterRowsStayOutsideScope() throws Exception {
        Fixture f = new Fixture(); f.enable();
        f.add("PSDEVSLN", Map.of("psdevcenterid", "foreign-center"));
        f.add("PSDEVSLNSYS", Map.of("psdevcenterid", "foreign-center"));
        Map<?, ?> namespace = (Map<?, ?>) f.utility.observeCurrentInputs().get("namespace");
        for (String key : List.of("centerRows", "developerRows", "inheritedObjectRows",
                "loginRows", "solutionRows", "rootRows")) assertEquals(0, namespace.get(key));
        assertEquals("owned-center", namespace.get("centerId"));
        assertTrue(f.queries.stream().filter(row -> List.of("PSDEVSLN", "PSDEVSLNSYS").contains(row.get("entity")))
                .allMatch(row -> ((Map<?, ?>) row.get("filters")).get("psdevcenterid").equals("owned-center")));
    }

    @Test
    void everyExistingOwnNamespaceBindingRefusesInsteadOfAdoption() throws Exception {
        for (String entity : List.of("PSDEVCENTER", "PSDEVUSER", "PSDEVUSEROBJ", "LOGIN", "PSDEVSLN", "PSDEVSLNSYS")) {
            Fixture f = new Fixture(); f.enable();
            Map<String, Object> row = new HashMap<>(Map.of("psdevcenterid", "owned-center"));
            if ("PSDEVUSER".equals(entity)) row.put("psdevuserid", "owned-person");
            if ("PSDEVUSEROBJ".equals(entity)) row.put("psdevuserobjid", "owned-person");
            if ("LOGIN".equals(entity)) row.put("loginname", f.expected.get("loginName"));
            f.add("LOGIN".equals(entity) ? "PSDEVUSER" : entity, row);
            refuses(f.utility::observeCurrentInputs, "PREEXISTING_BINDING_REQUIRES_NATIVE_ADMIN");
            assertEquals(0, f.mutations);
        }
    }

    @Test
    void opaqueEmployeeOrRoleDriftAndContextReplacementRefuseWithoutChangingLastResult() throws Exception {
        for (String change : List.of("employee", "role", "context")) {
            Fixture f = new Fixture(); f.enable();
            f.beforeSecondEmployee = () -> {
                if ("employee".equals(change)) f.table("SYS_EMP").get(0).set("opaque", "changed");
                if ("role".equals(change)) f.table("SYS_USER_ROLE").get(0).set("opaque", "changed");
                if ("context".equals(change)) f.bindIdentity();
            };
            refuses(f.utility::observeCurrentInputs, "context".equals(change)
                    ? "OBSERVATION_CONTEXT_CHANGED" : "OBSERVATION_EMPLOYEE_OR_ROLE_DRIFT");
            assertEquals(Map.of(), f.utility.getLastResult());
            assertEquals(0, f.mutations);
        }
    }

    @Test
    void storageFailuresForeignRoleRowsAndRoleBoundsNeverProduceZeroSuccess() throws Exception {
        Fixture f = new Fixture(); f.enable(); f.failEntity = "PSDEVSLN";
        assertEquals(Errors.INTERNALERROR, refuses(f.utility::observeCurrentInputs, "OBSERVATION_READ_FAILED").getErrorCode());
        Fixture g = new Fixture(); g.enable(); g.foreignRole = true;
        g.add("SYS_USER_ROLE", Map.of("userid", "other-person"));
        refuses(g.utility::observeCurrentInputs, "OBSERVATION_FOREIGN_ROLE_ROW");
        Fixture h = new Fixture(); h.enable();
        for (int i = 0; i < 1024; i++) h.add("SYS_USER_ROLE", Map.of("userid", "owned-person", "sequence", i));
        refuses(h.utility::observeCurrentInputs, "OBSERVATION_ROW_BOUND");
        assertEquals(0, h.mutations);
    }

    @Test
    void denialsKeepTypedCodeAndLocalizedMessages() {
        for (Locale locale : List.of(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE)) {
            LocaleContextHolder.setLocale(locale);
            Fixture f = new Fixture();
            SystemRuntimeException failure = refuses(f.utility::observeCurrentInputs, "OBSERVATION_DISABLED");
            assertEquals(Errors.ACCESSDENY, failure.getErrorCode());
            assertTrue(failure.getMessage().contains(locale.getLanguage().equals("zh")
                    ? "\u539f\u751f\u5efa\u6a21" : "Native Modeling"));
        }
    }

    private static String hex(byte[] value) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }
}
