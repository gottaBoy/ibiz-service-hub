package net.ibizsys.central.cloud.core.codelist;

import java.util.List;

import org.springframework.util.StringUtils;

import net.ibizsys.central.cloud.core.security.EmployeeContext;
import net.ibizsys.central.cloud.core.security.IEmployeeContext;
import net.ibizsys.model.codelist.IPSCodeItem;
import net.ibizsys.runtime.SystemRuntimeException;
import net.ibizsys.runtime.util.Errors;

/**
 * 操作者代码表运行时对象
 * @author lionlau
 *
 */
public class OperatorCodeListRuntime extends CloudCodeListRuntime{

	private String cachedTenant;
	private String cachedOrganization;

	@Override
	protected synchronized List<IPSCodeItem> onGetPSCodeItems() {
		ensureCurrentScope();
		return super.onGetPSCodeItems();
	}

	@Override
	public synchronized IPSCodeItem getPSCodeItem(String value, boolean tryMode) {
		ensureCurrentScope();
		return super.getPSCodeItem(value, tryMode);
	}

	private void ensureCurrentScope() {
		IEmployeeContext context = EmployeeContext.getCurrentMust();
		String tenant = context.getTenant();
		String organization = context.getOrgid();
		if (!StringUtils.hasText(tenant) || !StringUtils.hasText(organization)) {
			throw new SystemRuntimeException(getSystemRuntimeBase(), this,
					"Operator code list requires the current tenant and organization", Errors.ACCESSDENY);
		}
		if (!tenant.equals(cachedTenant) || !organization.equals(cachedOrganization)) {
			// Both the inherited item map and Cloud item list belong to this scope.
			super.reset();
			cachedTenant = tenant;
			cachedOrganization = organization;
		}
	}
}
