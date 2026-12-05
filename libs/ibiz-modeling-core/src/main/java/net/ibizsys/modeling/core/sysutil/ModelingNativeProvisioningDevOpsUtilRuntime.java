package net.ibizsys.modeling.core.sysutil;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.ibizsys.central.cloud.core.IHubSystemRuntime;
import net.ibizsys.central.cloud.core.IServiceSystemRuntimeBase;
import net.ibizsys.central.cloud.core.security.AuthenticationUser;
import net.ibizsys.central.cloud.core.security.EmployeeContext;
import net.ibizsys.central.cloud.core.security.IAuthenticationUser;
import net.ibizsys.central.cloud.core.security.IEmployeeContext;
import net.ibizsys.central.cloud.core.spring.rt.ServiceHub;
import net.ibizsys.central.cloud.core.sysutil.CloudSysUtilRuntimeBase;
import net.ibizsys.central.cloud.core.sysutil.IHubSysDevOpsUtilRuntime;
import net.ibizsys.central.cloud.core.sysutil.ISysDevOpsUtilRuntime;
import net.ibizsys.runtime.util.Errors;

/**
 * Source-only own-input observation on the existing authenticated DevOps entry.
 */
public class ModelingNativeProvisioningDevOpsUtilRuntime extends CloudSysUtilRuntimeBase
        implements ISysDevOpsUtilRuntime {
    public static final String OBSERVE = "MODELINGNATIVEPROVISIONINGOBSERVE";
    private static final Set<String> DELEGATED = Set.of("GETSYSTEMINFO", "LISTPSSYSSFPLUGINS",
            "RUNTESTPROJECT", "RELOADSYSTEM", "APPLYHOTCODE");

    @Override
    public Object executeAction(String action, Object body, String key, Object tag) {
        if (action == null || !action.matches("[A-Za-z]+"))
            throw failure("OBSERVATION_INVALID_ACTION", Errors.INPUTERROR);
        String normalized = action.toUpperCase(Locale.ROOT);
        boolean observe = OBSERVE.equals(normalized);
        if (!observe && !DELEGATED.contains(normalized))
            throw failure("OBSERVATION_UNKNOWN_ACTION", Errors.INPUTERROR);
        if (observe && (key != null || tag != null || body != null
                && (!(body instanceof Map) || !((Map<?, ?>) body).isEmpty())))
            throw failure("OBSERVATION_EMPTY_INPUT_REQUIRED", Errors.INPUTERROR);
        IServiceSystemRuntimeBase target = getSystemRuntime();
        if (target == null || getConfigFolder() == null || getSystemRuntimeSetting() == null)
            throw failure("OBSERVATION_TARGET_MISMATCH", Errors.ACCESSDENY);
        String expected = getSystemRuntimeSetting().getParam(getConfigFolder() + ".target-system-id", (String) null);
        if (target == null || expected == null || !expected.equals(target.getDeploySystemId())
                || getPSSysUtil() == null || target.getSysUtilRuntime(getPSSysUtil().getId(), true) != this)
            throw failure("OBSERVATION_TARGET_MISMATCH", Errors.ACCESSDENY);
        IAuthenticationUser authentication = AuthenticationUser.getCurrent();
        if (authentication == null)
            throw failure("OBSERVATION_NATIVE_CONTEXT_REQUIRED", Errors.ACCESSDENY);
        IEmployeeContext employee;
        try {
            employee = EmployeeContext.getCurrent();
        } catch (RuntimeException failure) {
            throw ModelingNativeProvisioningSysUtilRuntime.observationFailure(target,
                    "OBSERVATION_NATIVE_CONTEXT_REQUIRED", Errors.ACCESSDENY, failure);
        }
        if (employee == null || !expected.equals(employee.getSystemid())
                || authentication.getPersonid() == null || !authentication.getPersonid().equals(employee.getUserid())
                || authentication.getUserid() == null || !authentication.getUserid().equals(employee.getUaauserid()))
            throw failure("OBSERVATION_NATIVE_CONTEXT_REQUIRED", Errors.ACCESSDENY);
        if (observe) {
            String prefix = getConfigFolder() + ".";
            if (!"true".equals(getSystemRuntimeSetting().getParam(prefix + "observation-enabled", (String) null)))
                throw failure("OBSERVATION_DISABLED", Errors.ACCESSDENY);
            String id = getSystemRuntimeSetting().getParam(prefix + "initializer-id", (String) null);
            Object utility = id == null ? null : target.getSysUtilRuntime(id, true);
            if (!(utility instanceof ModelingNativeProvisioningSysUtilRuntime)
                    || ((ModelingNativeProvisioningSysUtilRuntime) utility).getSystemRuntime() != target
                    || ((ModelingNativeProvisioningSysUtilRuntime) utility).getPSSysUtil() == null
                    || !id.equals(((ModelingNativeProvisioningSysUtilRuntime) utility).getPSSysUtil().getId()))
                throw failure("OBSERVATION_INITIALIZER_MISMATCH", Errors.ACCESSDENY);
            return ((ModelingNativeProvisioningSysUtilRuntime) utility).observeCurrentInputs();
        }
        IHubSystemRuntime hub;
        try {
            hub = getHubRuntime();
        } catch (RuntimeException failure) {
            throw ModelingNativeProvisioningSysUtilRuntime.observationFailure(target,
                    "OBSERVATION_HUB_DELEGATE_REQUIRED", Errors.ACCESSDENY, failure);
        }
        IHubSysDevOpsUtilRuntime delegate = hub == null ? null : hub.getSysUtilRuntime(IHubSysDevOpsUtilRuntime.class, true);
        if (hub == null || hub == target || delegate == null || (Object) delegate == this
                || delegate instanceof ModelingNativeProvisioningDevOpsUtilRuntime || delegate.getSystemRuntime() != hub)
            throw failure("OBSERVATION_HUB_DELEGATE_REQUIRED", Errors.ACCESSDENY);
        return delegate.executeAction(target, action, body, key, tag);
    }

    protected IHubSystemRuntime getHubRuntime() {
        return ServiceHub.getInstance().getHubSystemRuntime(true);
    }

    private net.ibizsys.runtime.SystemRuntimeException failure(String code, int error) {
        return ModelingNativeProvisioningSysUtilRuntime.observationFailure(getSystemRuntime(), code, error, null);
    }
}
