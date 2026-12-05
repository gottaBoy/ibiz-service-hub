package net.ibizsys.modeling.core.sysutil;

import static org.junit.jupiter.api.Assertions.*;
import static net.ibizsys.modeling.core.sysutil.ModelingNativeProvisioningObservationTest.declaration;
import static net.ibizsys.modeling.core.sysutil.ModelingNativeProvisioningObservationTest.proxy;
import static net.ibizsys.modeling.core.sysutil.ModelingNativeProvisioningObservationTest.refuses;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import net.ibizsys.central.ISystemRuntime;
import net.ibizsys.central.cloud.core.IHubSystemRuntime;
import net.ibizsys.central.cloud.core.IServiceSystemRuntimeBase;
import net.ibizsys.central.cloud.core.security.AuthenticationUser;
import net.ibizsys.central.cloud.core.sysutil.IHubSysDevOpsUtilRuntime;
import net.ibizsys.model.res.IPSSysUtil;
import net.ibizsys.runtime.SystemRuntimeException;
import net.ibizsys.runtime.security.IUserContext;
import net.ibizsys.runtime.security.UserContext;
import net.ibizsys.runtime.util.Errors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

class ModelingNativeProvisioningDevOpsUtilRuntimeTest {
    private static final String PREFIX = "sysutil.core.modelingnativeprovisioningdevops.";
    private Authentication previousAuthentication;
    private IUserContext previousContext;

    @BeforeEach
    void saveContext() {
        previousAuthentication = SecurityContextHolder.getContext().getAuthentication();
        previousContext = UserContext.getCurrent();
    }

    @AfterEach
    void restoreContext() {
        SecurityContextHolder.getContext().setAuthentication(previousAuthentication);
        UserContext.setCurrent(previousContext);
    }

    private static class Adapter extends ModelingNativeProvisioningDevOpsUtilRuntime {
        final IServiceSystemRuntimeBase runtime;
        IHubSystemRuntime hub;
        int hubReads;

        Adapter(IServiceSystemRuntimeBase runtime) {
            this.runtime = runtime;
            setConfigFolder(PREFIX.substring(0, PREFIX.length() - 1));
        }

        @Override public IServiceSystemRuntimeBase getSystemRuntime() { return runtime; }
        @Override public IPSSysUtil getPSSysUtil() { return declaration("owned-devops"); }
        @Override protected IHubSystemRuntime getHubRuntime() { hubReads++; return hub; }
    }

    private static final class RecursiveAdapter extends Adapter implements IHubSysDevOpsUtilRuntime {
        RecursiveAdapter(IServiceSystemRuntimeBase runtime) { super(runtime); }
        @Override public Object executeAction(ISystemRuntime runtime, String action, Object body, String key, Object tag) {
            throw new AssertionError("Recursive adapter must never be invoked as the hub delegate");
        }
    }

    private static Adapter adapter(ModelingNativeProvisioningObservationTest.Fixture f) {
        Adapter adapter = new Adapter(f.runtime);
        f.utilities.put("owned-devops", adapter);
        f.settings.put(PREFIX + "target-system-id", "ibizmodeling");
        f.settings.put(PREFIX + "initializer-id", "owned-initializer");
        return adapter;
    }

    @Test
    void defaultDisabledObservationCannotBeEnabledBySessionSuperuser() throws Exception {
        ModelingNativeProvisioningObservationTest.Fixture f = new ModelingNativeProvisioningObservationTest.Fixture();
        f.enable();
        Adapter adapter = adapter(f);
        f.authentication.setSuperuser(1);
        refuses(() -> adapter.executeAction(Adapter.OBSERVE, Map.of(), null, null), "OBSERVATION_DISABLED");
        assertEquals(0, f.lookups);
        assertEquals(0, adapter.hubReads);
        assertEquals(0, f.mutations);
    }

    @Test
    void callerFieldsTypesKeysTagsAndNonAsciiOrUnknownActionsRefuseBeforeAnyNativeLookup() {
        ModelingNativeProvisioningObservationTest.Fixture f = new ModelingNativeProvisioningObservationTest.Fixture();
        Adapter adapter = adapter(f);
        for (Object body : List.of(Map.of("personId", "other"), Map.of("mode", "MODELING_NATIVE_PROVISION"),
                "{}", List.of(), new Object(), 1)) {
            assertEquals(Errors.INPUTERROR, refuses(() -> adapter.executeAction(Adapter.OBSERVE, body, null, null),
                    "OBSERVATION_EMPTY_INPUT_REQUIRED").getErrorCode());
        }
        refuses(() -> adapter.executeAction(Adapter.OBSERVE, Map.of(), "", null), "OBSERVATION_EMPTY_INPUT_REQUIRED");
        refuses(() -> adapter.executeAction(Adapter.OBSERVE, null, null, new Object()), "OBSERVATION_EMPTY_INPUT_REQUIRED");
        for (String action : Arrays.asList(null, "", " " + Adapter.OBSERVE, Adapter.OBSERVE + " ",
                "MODELINGNAT\u0131VEPROVISIONINGOBSERVE", "INSTALLDATA", "UNKNOWN")) {
            assertThrows(SystemRuntimeException.class, () -> adapter.executeAction(action, null, null, null));
        }
        assertEquals(0, f.lookups);
        assertEquals(0, adapter.hubReads);
    }

    @Test
    void configuredRegisteredInitializerUsesActualReadOnlySnapshotForNullOrEmptyInput() throws Exception {
        ModelingNativeProvisioningObservationTest.Fixture f = new ModelingNativeProvisioningObservationTest.Fixture();
        f.enable();
        Adapter adapter = adapter(f);
        f.settings.put(PREFIX + "observation-enabled", "true");
        Map<String, List<Map<String, Object>>> before = f.stored();
        for (Object body : Arrays.asList(null, Map.of())) {
            Object output = adapter.executeAction(Adapter.OBSERVE.toLowerCase(java.util.Locale.ROOT), body, null, null);
            assertEquals("OBSERVED_OWN_ABSENT_NAMESPACE", ((Map<?, ?>) output).get("status"));
            assertEquals(false, ((Map<?, ?>) output).get("completePreparationObservation"));
            assertEquals(false, ((Map<?, ?>) output).get("nativeAcceptance"));
        }
        assertEquals(before, f.stored());
        assertSame(f.authentication, AuthenticationUser.getCurrent());
        assertSame(f.employee, UserContext.getCurrent());
        assertEquals(Map.of(), f.utility.getLastResult());
        assertEquals(0, adapter.hubReads);
        assertEquals(0, f.mutations);
    }

    @Test
    void wrongTargetRegistrationOrInitializerNeverReachesObservationData() throws Exception {
        for (String mutation : List.of("target", "registration", "missing", "wrong-type", "foreign-runtime")) {
            ModelingNativeProvisioningObservationTest.Fixture f = new ModelingNativeProvisioningObservationTest.Fixture();
            f.enable();
            Adapter adapter = adapter(f);
            f.settings.put(PREFIX + "observation-enabled", "true");
            if ("target".equals(mutation)) f.settings.put(PREFIX + "target-system-id", "other-system");
            if ("registration".equals(mutation)) f.utilities.remove("owned-devops");
            if ("missing".equals(mutation)) f.utilities.remove("owned-initializer");
            if ("wrong-type".equals(mutation)) f.utilities.put("owned-initializer", adapter);
            if ("foreign-runtime".equals(mutation)) {
                ModelingNativeProvisioningObservationTest.Fixture other = new ModelingNativeProvisioningObservationTest.Fixture();
                f.bindIdentity();
                f.utilities.put("owned-initializer", other.utility);
            }
            assertThrows(SystemRuntimeException.class, () -> adapter.executeAction(Adapter.OBSERVE, null, null, null), mutation);
            assertEquals(0, f.lookups);
            assertEquals(0, f.mutations);
        }
    }

    @Test
    void missingSessionAndSystemOrPersonMismatchRejectBeforeNativeReadsOrDelegation() throws Exception {
        for (String mutation : List.of("authentication", "employee", "system", "person")) {
            ModelingNativeProvisioningObservationTest.Fixture f = new ModelingNativeProvisioningObservationTest.Fixture();
            f.enable();
            Adapter adapter = adapter(f);
            f.settings.put(PREFIX + "observation-enabled", "true");
            if ("authentication".equals(mutation)) AuthenticationUser.setCurrent(null, null);
            if ("employee".equals(mutation)) AuthenticationUser.setCurrent(f.authentication, null);
            if ("system".equals(mutation)) f.current.put("deploymentSystemId", "foreign-system");
            if ("person".equals(mutation)) f.authentication.setPersonid("foreign-person");
            refuses(() -> adapter.executeAction(Adapter.OBSERVE, null, null, null), "OBSERVATION_NATIVE_CONTEXT_REQUIRED");
            assertEquals(0, f.lookups);
            assertEquals(0, adapter.hubReads);
        }
    }

    @Test
    void allFiveExistingActionsDelegateSameTargetAndOriginalArgumentsWithUnchangedContexts() {
        ModelingNativeProvisioningObservationTest.Fixture f = new ModelingNativeProvisioningObservationTest.Fixture();
        Adapter adapter = adapter(f);
        Object body = Map.of("existing", "argument"), tag = new Object(), returned = new Object();
        int[] calls = {0};
        java.util.List<String> actions = new java.util.ArrayList<>();
        IHubSysDevOpsUtilRuntime[] delegate = new IHubSysDevOpsUtilRuntime[1];
        adapter.hub = proxy(IHubSystemRuntime.class, (instance, method, args) -> {
            if ("getSysUtilRuntime".equals(method.getName())) return delegate[0];
            throw new AssertionError("Unexpected hub call: " + method.getName());
        });
        delegate[0] = proxy(IHubSysDevOpsUtilRuntime.class, (instance, method, args) -> {
            if ("getSystemRuntime".equals(method.getName())) return adapter.hub;
            if ("executeAction".equals(method.getName())) {
                assertSame(f.runtime, args[0]);
                assertSame(body, args[2]);
                assertEquals("existing-key", args[3]);
                assertSame(tag, args[4]);
                assertSame(f.authentication, AuthenticationUser.getCurrent());
                assertSame(f.employee, UserContext.getCurrent());
                actions.add((String) args[1]);
                calls[0]++;
                return returned;
            }
            throw new AssertionError("Unexpected delegate call: " + method.getName());
        });
        for (String action : List.of("getsysteminfo", "LISTPSSYSSFPLUGINS", "RUNTESTPROJECT", "RELOADSYSTEM", "APPLYHOTCODE"))
            assertSame(returned, adapter.executeAction(action, body, "existing-key", tag));
        assertEquals(5, calls[0]);
        assertEquals(List.of("getsysteminfo", "LISTPSSYSSFPLUGINS", "RUNTESTPROJECT", "RELOADSYSTEM", "APPLYHOTCODE"), actions);
        assertEquals(0, f.lookups);
        assertEquals(0, f.mutations);
    }

    @Test
    void missingSelfRecursiveOrForeignHubDelegatesFailClosed() {
        for (String mutation : List.of("missing-hub", "missing-delegate", "self", "foreign-runtime")) {
            ModelingNativeProvisioningObservationTest.Fixture f = new ModelingNativeProvisioningObservationTest.Fixture();
            RecursiveAdapter adapter = new RecursiveAdapter(f.runtime);
            f.utilities.put("owned-devops", adapter);
            f.settings.put(PREFIX + "target-system-id", "ibizmodeling");
            IHubSysDevOpsUtilRuntime[] delegate = new IHubSysDevOpsUtilRuntime[1];
            adapter.hub = proxy(IHubSystemRuntime.class, (instance, method, args) -> {
                if ("getSysUtilRuntime".equals(method.getName())) return delegate[0];
                throw new AssertionError("Unexpected hub call");
            });
            if ("missing-hub".equals(mutation)) adapter.hub = null;
            if ("self".equals(mutation)) delegate[0] = adapter;
            if ("foreign-runtime".equals(mutation)) delegate[0] = proxy(IHubSysDevOpsUtilRuntime.class,
                    (instance, method, args) -> {
                        if ("getSystemRuntime".equals(method.getName())) return f.runtime;
                        throw new AssertionError("Foreign delegate must not execute");
                    });
            RecursiveAdapter selected = adapter;
            refuses(() -> selected.executeAction("GETSYSTEMINFO", null, null, null), "OBSERVATION_HUB_DELEGATE_REQUIRED");
            assertEquals(0, f.lookups);
        }
    }

    @Test
    void targetCannotAlsoBeItsOwnHubDelegateContainer() {
        ModelingNativeProvisioningObservationTest.Fixture f = new ModelingNativeProvisioningObservationTest.Fixture();
        Adapter[] selected = new Adapter[1];
        IHubSystemRuntime target = proxy(IHubSystemRuntime.class, (instance, method, args) -> {
            if ("getDeploySystemId".equals(method.getName())) return "ibizmodeling";
            if ("getSystemRuntimeSetting".equals(method.getName())) return f.configuration;
            if ("getSysUtilRuntime".equals(method.getName()))
                return args[0] instanceof String ? selected[0] : null;
            throw new AssertionError("Unexpected target/hub operation: " + method.getName());
        });
        selected[0] = new Adapter(target);
        selected[0].hub = target;
        f.settings.put(PREFIX + "target-system-id", "ibizmodeling");
        refuses(() -> selected[0].executeAction("GETSYSTEMINFO", null, null, null), "OBSERVATION_HUB_DELEGATE_REQUIRED");
        assertEquals(0, f.lookups);
    }

    @Test
    void establishedDelegateFailureIsPropagatedWithoutConvertingItToSuccess() {
        ModelingNativeProvisioningObservationTest.Fixture f = new ModelingNativeProvisioningObservationTest.Fixture();
        Adapter adapter = adapter(f);
        IllegalStateException original = new IllegalStateException("Actual delegate failure");
        IHubSysDevOpsUtilRuntime[] delegate = new IHubSysDevOpsUtilRuntime[1];
        adapter.hub = proxy(IHubSystemRuntime.class, (instance, method, args) -> delegate[0]);
        delegate[0] = proxy(IHubSysDevOpsUtilRuntime.class, (instance, method, args) -> {
            if ("getSystemRuntime".equals(method.getName())) return adapter.hub;
            if ("executeAction".equals(method.getName())) throw original;
            throw new AssertionError("Unexpected delegate call");
        });
        assertSame(original, assertThrows(IllegalStateException.class,
                () -> adapter.executeAction("GETSYSTEMINFO", null, null, null)));
    }
}
