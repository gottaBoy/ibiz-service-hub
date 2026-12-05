package net.ibizsys.modeling.core.sysutil;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.ibizsys.central.cloud.core.security.AuthenticationUser;
import net.ibizsys.central.cloud.core.security.EmployeeContext;
import net.ibizsys.central.cloud.core.security.IAuthenticationUser;
import net.ibizsys.central.cloud.core.security.IEmployeeContext;
import net.ibizsys.central.dataentity.IDataEntityRuntime;
import net.ibizsys.central.sysutil.SysUtilRuntimeBase;
import net.ibizsys.central.util.IEntityDTO;
import net.ibizsys.central.util.SearchContextDTO;
import net.ibizsys.modeling.core.security.ISystemAccessManager;
import net.ibizsys.runtime.util.ITransactionalUtil;

/**
 * Explicit deployment initialization. A pinned operator manifest is its authority;
 * the current native session proves identity only and confers no grant itself.
 */
public class ModelingNativeProvisioningSysUtilRuntime extends SysUtilRuntimeBase {
    public static final String PROVISION = "MODELING_NATIVE_PROVISION";
    public static final String CLEANUP = "MODELING_NATIVE_PROVISION_CLEANUP";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final Set<String> FIELDS = new HashSet<>(Arrays.asList(
            "contract", "runId", "deploymentSystemId", "authorizationReference",
            "tenantId", "nativeCenterId", "organizationId", "personId", "loginName", "uaaUserId",
            "centerName", "developerName", "allowCreateCenter", "grantCenterAdministrator"));
    private Map<String, Object> lastResult = new LinkedHashMap<>();

    public synchronized Map<String, Object> getLastResult() {
        return new LinkedHashMap<>(lastResult);
    }

    /**
     * Own native inputs only. This does not install data or authorize preparation.
     */
    public final synchronized Map<String, Object> observeCurrentInputs() {
        try {
            observationNeed(getConfigFolder() != null && getSystemRuntimeSetting() != null,
                    "OBSERVATION_NOT_CONFIGURED");
            String prefix = getConfigFolder() + ".";
            observationNeed("true".equals(getSystemRuntimeSetting().getParam(
                    prefix + "observation-enabled", (String) null)), "OBSERVATION_DISABLED");
            String target = getSystemRuntimeSetting().getParam(prefix + "observation-system-id", (String) null);
            String utility = getSystemRuntimeSetting().getParam(prefix + "observation-utility-id", (String) null);
            observationNeed(target != null && target.equals(getSystemRuntime().getDeploySystemId())
                    && getPSSysUtil() != null && utility != null && utility.equals(getPSSysUtil().getId())
                    && getSystemRuntime().getSysUtilRuntime(utility, true) == this,
                    "OBSERVATION_TARGET_OR_INITIALIZER_MISMATCH");
            String configured = getSystemRuntimeSetting().getParam(prefix + "observation-identity", (String) null);
            observationNeed(configured != null && configured.length() <= 4096, "OBSERVATION_IDENTITY_REQUIRED");
            JsonNode identity;
            try {
                identity = JSON.readTree(configured);
            } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
                throw observationFailure(getSystemRuntime(), "OBSERVATION_IDENTITY_FIELDS",
                        net.ibizsys.runtime.util.Errors.ACCESSDENY, failure);
            }
            Set<String> keys = Set.of("tenantId", "nativeCenterId", "organizationId", "personId",
                    "loginName", "uaaUserId", "deploymentSystemId");
            observationNeed(identity != null && identity.isObject() && identity.size() == keys.size(),
                    "OBSERVATION_IDENTITY_FIELDS");
            java.util.Iterator<String> names = identity.fieldNames();
            while (names.hasNext()) observationNeed(keys.contains(names.next()), "OBSERVATION_IDENTITY_FIELDS");
            for (String key : keys) {
                try {
                    text(identity, key);
                } catch (Exception failure) {
                    throw observationFailure(getSystemRuntime(), "OBSERVATION_IDENTITY_FIELDS",
                            net.ibizsys.runtime.util.Errors.ACCESSDENY, failure);
                }
            }
            observationNeed(target.equals(text(identity, "deploymentSystemId")), "OBSERVATION_TARGET_MISMATCH");
            verifyObservationSession(identity);
            IAuthenticationUser authentication = AuthenticationUser.getCurrent();
            IEmployeeContext employeeContext = EmployeeContext.getCurrent();
            Map<String, Object> before = observationEmployee(identity);
            Map<String, Object> namespace = observationNamespace(identity);
            observationNeed(namespace.equals(observationNamespace(identity)), "OBSERVATION_NAMESPACE_DRIFT");
            observationNeed(before.equals(observationEmployee(identity)), "OBSERVATION_EMPLOYEE_OR_ROLE_DRIFT");
            verifyObservationSession(identity);
            observationNeed(authentication == AuthenticationUser.getCurrent()
                    && employeeContext == EmployeeContext.getCurrent(), "OBSERVATION_CONTEXT_CHANGED");
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("schema", "modeling-native-own-input-snapshot-v1");
            output.put("status", "OBSERVED_OWN_ABSENT_NAMESPACE");
            output.put("observedAt", java.time.Instant.now().toString());
            output.put("authentication", Map.of("personId", authentication.getPersonid(),
                    "loginName", authentication.getLoginname(), "uaaUserId", authentication.getUserid()));
            output.put("employee", Map.of("tenantId", employeeContext.getTenant(),
                    "organizationId", employeeContext.getOrgid(), "personId", employeeContext.getUserid(),
                    "uaaUserId", employeeContext.getUaauserid(), "deploymentSystemId", employeeContext.getSystemid()));
            output.put("runtime", Map.of("deploymentSystemId", target, "nativeCenterId", text(identity, "nativeCenterId")));
            output.put("upstreamEmployee", before.get("upstreamEmployee"));
            output.put("namespace", namespace);
            output.put("combinedPreservationSha256", before.get("combinedPreservationSha256"));
            output.put("initializerId", utility);
            output.put("completePreparationObservation", false);
            output.put("nativeAcceptance", false);
            observationNeed(JSON.writeValueAsBytes(output).length <= 16384, "OBSERVATION_OUTPUT_BOUND");
            return output;
        } catch (net.ibizsys.runtime.SystemRuntimeException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw observationFailure(getSystemRuntime(), "OBSERVATION_READ_FAILED",
                    net.ibizsys.runtime.util.Errors.INTERNALERROR, failure);
        }
    }

    private void verifyObservationSession(JsonNode identity) {
        try {
            verifySession(identity);
        } catch (Exception failure) {
            String code = failure.getMessage();
            if (code == null || !code.matches("[A-Z_]+")) code = "OBSERVATION_INVALID_SESSION";
            throw observationFailure(getSystemRuntime(), code, net.ibizsys.runtime.util.Errors.ACCESSDENY, failure);
        }
    }

    private Map<String, Object> observationEmployee(JsonNode identity) throws Throwable {
        String person = text(identity, "personId");
        IDataEntityRuntime employees = getSystemRuntime().getDataEntityRuntime("SYS_EMP", false);
        IDataEntityRuntime roles = getSystemRuntime().getDataEntityRuntime("SYS_USER_ROLE", false);
        IEntityDTO employee = employees.get(person, true);
        observationNeed(employee != null && person.equals(employee.getString("userid", null))
                && text(identity, "loginName").equals(employee.getString("loginname", null))
                && text(identity, "organizationId").equals(employee.getString("orgid", null)),
                "UPSTREAM_NATIVE_EMPLOYEE_MISMATCH");
        int linked = observationRows(employees, new SearchContextDTO().eq("reserver", person), 2).size();
        observationNeed(linked == 0, "EXISTING_EMP_LINK_REQUIRES_SEPARATE_CLEANUP");
        List<IEntityDTO> roleEntities = observationRows(roles, new SearchContextDTO().eq("userid", person), 1025);
        observationNeed(roleEntities.size() <= 1024, "OBSERVATION_ROLE_BOUND");
        java.util.TreeMap<String, Object> employeeRow = new java.util.TreeMap<>(employee.any());
        byte[] employeeBytes = JSON.writeValueAsBytes(employeeRow);
        observationNeed(employeeBytes.length <= 524288, "OBSERVATION_EMPLOYEE_BOUND");
        List<String> roleRows = new java.util.ArrayList<>();
        int roleBytes = 0;
        for (IEntityDTO role : roleEntities) {
            observationNeed(person.equals(role.getString("userid", null)), "OBSERVATION_FOREIGN_ROLE_ROW");
            String row = JSON.writeValueAsString(new java.util.TreeMap<>(role.any()));
            roleBytes += row.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            observationNeed(roleBytes <= 1048576, "OBSERVATION_ROLE_BOUND");
            roleRows.add(row);
        }
        java.util.Collections.sort(roleRows);
        Map<String, Object> upstream = new LinkedHashMap<>();
        upstream.put("personId", person);
        upstream.put("loginName", text(identity, "loginName"));
        upstream.put("organizationId", text(identity, "organizationId"));
        upstream.put("linkedEmployeeCount", linked);
        upstream.put("employeeSha256", sha256(employeeBytes));
        upstream.put("roleLinksSha256", sha256(JSON.writeValueAsBytes(roleRows)));
        return Map.of("upstreamEmployee", upstream, "combinedPreservationSha256",
                sha256(JSON.writeValueAsBytes(List.of(employeeRow, roleRows))));
    }

    private List<IEntityDTO> observationRows(IDataEntityRuntime runtime, SearchContextDTO query, int limit)
            throws Throwable {
        List<IEntityDTO> rows = runtime.select(query.limit(limit).count(false));
        observationNeed(rows != null && rows.size() <= limit
                && rows.stream().allMatch(java.util.Objects::nonNull), "OBSERVATION_ROW_BOUND");
        return rows;
    }

    private Map<String, Object> observationNamespace(JsonNode identity) throws Throwable {
        String center = text(identity, "nativeCenterId"), person = text(identity, "personId");
        String login = mappedLogin(text(identity, "tenantId"), text(identity, "loginName"));
        IDataEntityRuntime centers = getSystemRuntime().getDataEntityRuntime("PSDEVCENTER", false);
        IDataEntityRuntime developers = getSystemRuntime().getDataEntityRuntime("PSDEVUSER", false);
        IDataEntityRuntime objects = getSystemRuntime().getDataEntityRuntime("PSDEVUSEROBJ", false);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("centerId", center);
        result.put("developerId", person);
        result.put("mappedLogin", login);
        result.put("centerRows", centers.get(center, true) == null ? 0 : 1);
        result.put("developerRows", developers.get(person, true) == null ? 0 : 1);
        result.put("inheritedObjectRows", objects.get(person, true) == null ? 0 : 1);
        result.put("loginRows", observationRows(developers, new SearchContextDTO()
                .eq("psdevcenterid", center).eq("loginname", login), 2).size());
        for (String[] entry : new String[][] {{"solutionRows", "PSDEVSLN"}, {"rootRows", "PSDEVSLNSYS"}}) {
            IDataEntityRuntime runtime = getSystemRuntime().getDataEntityRuntime(entry[1], false);
            result.put(entry[0], observationRows(runtime, new SearchContextDTO().eq("psdevcenterid", center), 2).size());
        }
        for (String key : List.of("centerRows", "developerRows", "inheritedObjectRows",
                "loginRows", "solutionRows", "rootRows"))
            observationNeed(Integer.valueOf(0).equals(result.get(key)), "PREEXISTING_BINDING_REQUIRES_NATIVE_ADMIN");
        return result;
    }

    private void observationNeed(boolean condition, String code) {
        if (!condition) throw observationFailure(getSystemRuntime(), code,
                net.ibizsys.runtime.util.Errors.ACCESSDENY, null);
    }

    static net.ibizsys.runtime.SystemRuntimeException observationFailure(net.ibizsys.central.ISystemRuntime runtime,
            String code, int error, Throwable cause) {
        String message = "zh".equals(org.springframework.context.i18n.LocaleContextHolder.getLocale().getLanguage())
                ? "\u539f\u751f\u5efa\u6a21\u8eab\u4efd\u89c2\u5bdf\u672a\u5b8c\u6210"
                : "Native Modeling identity observation did not complete";
        return new net.ibizsys.runtime.SystemRuntimeException(runtime, code + ": " + message, error, cause);
    }

    private static void require(boolean value, String code) throws Exception {
        if (!value) throw new Exception(code);
    }

    private static String text(JsonNode plan, String key) throws Exception {
        JsonNode value = plan.get(key);
        require(value != null && value.isTextual() && !value.asText().isBlank()
                && value.asText().length() <= 200 && value.asText().indexOf('\0') < 0,
                "INVALID_MANIFEST_FIELD:" + key);
        return value.asText();
    }

    private static boolean flag(JsonNode plan, String key) throws Exception {
        require(plan.has(key) && plan.get(key).isBoolean(), "INVALID_MANIFEST_FIELD:" + key);
        return plan.get(key).asBoolean();
    }

    private static String sha256(byte[] bytes) throws Exception {
        StringBuilder value = new StringBuilder();
        for (byte item : MessageDigest.getInstance("SHA-256").digest(bytes)) {
            value.append(String.format("%02x", item & 255));
        }
        return value.toString();
    }

    private static byte[] privateRead(Path file) throws Exception {
        require(file.isAbsolute() && file.equals(file.toRealPath(LinkOption.NOFOLLOW_LINKS))
                && !Files.isSymbolicLink(file) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS),
                "PRIVATE_INPUT_NOT_REGULAR");
        require(Files.getOwner(file).equals(Files.getOwner(Path.of("/proc/self")))
                && Files.getPosixFilePermissions(file).equals(
                        PosixFilePermissions.fromString("rw-------")), "PRIVATE_INPUT_PERMISSIONS");
        require(Files.size(file) <= 16384, "PRIVATE_INPUT_TOO_LARGE");
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.allocate(16385);
            while (channel.read(buffer) > 0) require(buffer.hasRemaining(), "PRIVATE_INPUT_TOO_LARGE");
            return Arrays.copyOf(buffer.array(), buffer.position());
        }
    }

    private static void journal(Path file, Map<String, Object> value, boolean create) throws Exception {
        byte[] bytes = JSON.writeValueAsBytes(value);
        if (create) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rw-------")));
        } else {
            privateRead(file);
        }
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    private static String mappedLogin(String tenant, String login) {
        return "aibizhi".equals(tenant) && "aibizhi".equals(login) ? "demo_admin" : login;
    }

    private void verifySession(JsonNode plan) throws Exception {
        IAuthenticationUser authentication = AuthenticationUser.getCurrent();
        require(authentication != null, "MISSING_NATIVE_SESSION");
        IEmployeeContext employee = EmployeeContext.getCurrent();
        require(employee != null, "MISSING_NATIVE_SESSION");
        require(text(plan, "tenantId").equals(employee.getTenant()), "NATIVE_TENANT_MISMATCH");
        require(text(plan, "organizationId").equals(employee.getOrgid()), "NATIVE_ORGANIZATION_MISMATCH");
        require(text(plan, "personId").equals(employee.getUserid())
                && text(plan, "personId").equals(authentication.getPersonid()), "NATIVE_PERSON_MISMATCH");
        require(text(plan, "loginName").equals(authentication.getLoginname()), "NATIVE_LOGIN_MISMATCH");
        require(text(plan, "uaaUserId").equals(authentication.getUserid())
                && text(plan, "uaaUserId").equals(employee.getUaauserid()), "NATIVE_UAA_USER_MISMATCH");
        require(text(plan, "deploymentSystemId").equals(employee.getSystemid())
                && text(plan, "deploymentSystemId").equals(getSystemRuntime().getDeploySystemId()),
                "NATIVE_SYSTEM_MISMATCH");
        require(getSystemRuntime().getSystemAccessManager() instanceof ISystemAccessManager
                && text(plan, "nativeCenterId").equals(((ISystemAccessManager)
                        getSystemRuntime().getSystemAccessManager()).getDefaultDCId()),
                "NATIVE_DEFAULT_CENTER_MAPPING_MISMATCH");
    }

    private static String employeeState(IDataEntityRuntime employees, IDataEntityRuntime roles,
            JsonNode plan) throws Exception {
        try {
            String personId = text(plan, "personId");
            IEntityDTO employee = employees.get(personId, true);
            require(employee != null && personId.equals(employee.getString("userid", null))
                    && text(plan, "loginName").equals(employee.getString("loginname", null))
                    && text(plan, "organizationId").equals(employee.getString("orgid", null)),
                    "UPSTREAM_NATIVE_EMPLOYEE_MISMATCH");
            require(employees.select(new SearchContextDTO().eq("reserver", personId)).isEmpty(),
                    "EXISTING_EMP_LINK_REQUIRES_SEPARATE_CLEANUP");
            List<String> roleRows = new java.util.ArrayList<>();
            for (IEntityDTO role : roles.select(new SearchContextDTO().eq("userid", personId))) {
                roleRows.add(JSON.writeValueAsString(new java.util.TreeMap<>(role.any())));
            }
            java.util.Collections.sort(roleRows);
            return sha256(JSON.writeValueAsBytes(List.of(
                    new java.util.TreeMap<>(employee.any()), roleRows)));
        } catch (Exception failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new Exception("UPSTREAM_NATIVE_EMPLOYEE_READ_FAILED", failure);
        }
    }

    private static Map<String, Object> expected(JsonNode plan, boolean center, String marker)
            throws Exception {
        Map<String, Object> value = new LinkedHashMap<>();
        String tenant = text(plan, "tenantId");
        value.put("psdevcenterid", text(plan, "nativeCenterId"));
        if (center) {
            value.put("psdevcentername", text(plan, "centerName"));
            value.put("validflag", 1);
        } else {
            value.put("psdevuserid", text(plan, "personId"));
            value.put("psdevusername", text(plan, "developerName"));
            value.put("loginname", mappedLogin(tenant, text(plan, "loginName")));
            value.put("adminmode", flag(plan, "grantCenterAdministrator") ? 1 : 0);
            value.put("enable", 1);
        }
        value.put("memo", marker);
        return value;
    }

    private static void matches(IEntityDTO actual, Map<String, Object> expected) throws Exception {
        require(actual != null, "NATIVE_READBACK_MISSING");
        for (Map.Entry<String, Object> field : expected.entrySet()) {
            Object value = actual.get(field.getKey());
            require(value != null && field.getValue().toString().equals(value.toString()),
                    "EXISTING_BINDING_CONFLICT:" + field.getKey());
        }
    }

    private static IEntityDTO create(IDataEntityRuntime runtime, String action,
            Map<String, Object> values) throws Throwable {
        IEntityDTO entity = runtime.createEntity();
        values.forEach(entity::set);
        runtime.executeAction(action, null, new Object[] {entity});
        return entity;
    }

    private static void objectMatches(IDataEntityRuntime objects, JsonNode plan) throws Throwable {
        IEntityDTO object = objects.get(text(plan, "personId"), true);
        require(object != null, "NATIVE_INHERITED_OBJECT_MISSING");
        require(text(plan, "personId").equals(object.getString("psdevuserobjid", null))
                && text(plan, "nativeCenterId").equals(object.getString("psdevcenterid", null))
                && "USER".equals(object.getString("psdevuserobjtype", null)),
                "NATIVE_INHERITED_OBJECT_MISMATCH");
    }

    @Override
    protected synchronized void onInstallData(String mode) throws Exception {
        if (!PROVISION.equals(mode) && !CLEANUP.equals(mode)) return;
        lastResult = new LinkedHashMap<>();
        lastResult.put("status", "FAILED_BEFORE_WRITE");
        String prefix = getConfigFolder() + ".";
        String filename = getSystemRuntimeSetting().getParam(prefix + "manifest-path", null);
        String digest = getSystemRuntimeSetting().getParam(prefix + "manifest-sha256", null);
        String journalName = getSystemRuntimeSetting().getParam(prefix + "journal-path", null);
        require(filename != null && digest != null && journalName != null,
                "MISSING_TRUSTED_DEPLOYMENT_MANIFEST");
        require(digest.matches("[a-f0-9]{64}"), "INVALID_MANIFEST_PIN");
        Path manifestPath = Path.of(filename);
        byte[] bytes = privateRead(manifestPath);
        require(digest.equals(sha256(bytes)), "TRUSTED_MANIFEST_HASH_MISMATCH");
        JsonNode plan = JSON.readTree(bytes);
        require(plan.isObject() && plan.size() == FIELDS.size(), "INVALID_MANIFEST_FIELDS");
        plan.fieldNames().forEachRemaining(key -> {
            if (!FIELDS.contains(key)) throw new IllegalArgumentException("UNKNOWN_MANIFEST_FIELD");
        });
        for (String key : FIELDS) {
            if (!key.equals("allowCreateCenter") && !key.equals("grantCenterAdministrator")) text(plan, key);
        }
        require("modeling-native-deployment-provisioning-v1".equals(text(plan, "contract")),
                "INVALID_MANIFEST_CONTRACT");
        require(text(plan, "runId").matches("owned-[a-z0-9-]{8,80}"), "INVALID_OWNED_RUN_ID");
        require(text(plan, "authorizationReference").matches("sha256:[a-f0-9]{64}"),
                "MISSING_AUTHORIZATION_PROVENANCE_REFERENCE");
        require(!flag(plan, "allowCreateCenter") || flag(plan, "grantCenterAdministrator"),
                "FIRST_CENTER_REQUIRES_EXPLICIT_ADMIN_GRANT");
        verifySession(plan);

        Path journalPath = Path.of(journalName);
        require(journalPath.isAbsolute() && !journalPath.equals(manifestPath)
                && journalPath.getParent().equals(journalPath.getParent().toRealPath())
                && Files.getOwner(journalPath.getParent()).equals(Files.getOwner(Path.of("/proc/self")))
                && Files.getPosixFilePermissions(journalPath.getParent()).equals(
                        PosixFilePermissions.fromString("rwx------")), "PRIVATE_JOURNAL_DIRECTORY");
        String marker = "modeling-native-provisioning:" + digest;
        String centerId = text(plan, "nativeCenterId");
        String personId = text(plan, "personId");
        IDataEntityRuntime centers = getSystemRuntime().getDataEntityRuntime("PSDEVCENTER", false);
        IDataEntityRuntime developers = getSystemRuntime().getDataEntityRuntime("PSDEVUSER", false);
        IDataEntityRuntime objects = getSystemRuntime().getDataEntityRuntime("PSDEVUSEROBJ", false);
        IDataEntityRuntime employees = getSystemRuntime().getDataEntityRuntime("SYS_EMP", false);
        IDataEntityRuntime employeeRoles = getSystemRuntime().getDataEntityRuntime("SYS_USER_ROLE", false);
        // Remove's existing Cloud hook follows EMP.reserver. An initializer that
        // did not create EMP must never remove or change an existing EMP role.
        String upstreamState = employeeState(employees, employeeRoles, plan);
        for (IDataEntityRuntime runtime : List.of(centers, developers, objects)) {
            require("DEFAULT".equals(runtime.getPSDataEntity().getDSLink()),
                    "PROVISIONING_REQUIRES_SAME_DEFAULT_DATASOURCE");
        }
        Map<String, Object> centerValues = expected(plan, true, marker);
        Map<String, Object> developerValues = expected(plan, false, marker);
        Map<String, Object> receipt;
        if (Files.exists(journalPath, LinkOption.NOFOLLOW_LINKS)) {
            receipt = JSON.readValue(privateRead(journalPath), LinkedHashMap.class);
            require(digest.equals(receipt.get("manifestSha256"))
                    && text(plan, "runId").equals(receipt.get("runId")), "JOURNAL_BINDING_MISMATCH");
            require("PROVISIONED".equals(receipt.get("status"))
                    || "CLEANED".equals(receipt.get("status")), "JOURNAL_REQUIRES_FAILURE_REVIEW");
        } else {
            require(PROVISION.equals(mode), "CLEANUP_REQUIRES_OWNED_JOURNAL");
            receipt = new LinkedHashMap<>();
            receipt.put("manifestSha256", digest);
            receipt.put("runId", text(plan, "runId"));
            receipt.put("status", "INTENT");
        }
        final Map<String, Object> ownedReceipt = receipt;
        try {
            centers.execute(args -> {
                verifySession(plan);
                require(upstreamState.equals(employeeState(employees, employeeRoles, plan)),
                        "UPSTREAM_EMPLOYEE_OR_ROLE_DRIFT");
                IEntityDTO center = centers.get(centerId, true);
                IEntityDTO developer = developers.get(personId, true);
                List<IEntityDTO> logins = developers.select(new SearchContextDTO()
                        .eq("psdevcenterid", centerId).eq("loginname", developerValues.get("loginname")));
                require(logins.size() <= 1 && (logins.isEmpty()
                        || personId.equals(logins.get(0).getString("psdevuserid", null))),
                        "NATIVE_LOGIN_BINDING_CONFLICT");
                if (PROVISION.equals(mode)) {
                    if ("PROVISIONED".equals(ownedReceipt.get("status"))) {
                        matches(center, centerValues);
                        matches(developer, developerValues);
                        objectMatches(objects, plan);
                        lastResult.put("status", "IDEMPOTENT_EXACT_READBACK");
                        return null;
                    }
                    require(!"CLEANED".equals(ownedReceipt.get("status")), "CLEANED_RUN_CANNOT_BE_REUSED");
                    // First initialization never adopts or changes pre-existing business records.
                    require(center == null && developer == null && logins.isEmpty()
                            && objects.get(personId, true) == null, "PREEXISTING_BINDING_REQUIRES_NATIVE_ADMIN");
                    require(flag(plan, "allowCreateCenter"), "CENTER_CREATION_NOT_AUTHORIZED");
                    journal(journalPath, ownedReceipt, true);
                    create(centers, "Create", centerValues);
                    create(developers, "CreateEx", developerValues);
                    matches(centers.get(centerId, true), centerValues);
                    matches(developers.get(personId, true), developerValues);
                    objectMatches(objects, plan);
                    require(upstreamState.equals(employeeState(employees, employeeRoles, plan)),
                            "UPSTREAM_EMPLOYEE_OR_ROLE_DRIFT");
                    return null;
                }
                if ("CLEANED".equals(ownedReceipt.get("status"))) {
                    require(center == null && developer == null && objects.get(personId, true) == null,
                            "CLEANUP_ABSENCE_CONFLICT");
                    lastResult.put("status", "IDEMPOTENT_CLEANUP_ABSENCE");
                    return null;
                }
                matches(center, centerValues);
                matches(developer, developerValues);
                objectMatches(objects, plan);
                require(centers.getPSDataEntity().getMajorPSDERs() != null,
                        "CLEANUP_REQUIRES_INBOUND_RELATION_MODEL");
                for (net.ibizsys.model.dataentity.der.IPSDERBase relation
                        : centers.getPSDataEntity().getMajorPSDERs()) {
                    require(relation instanceof net.ibizsys.model.dataentity.der.IPSDER1N,
                            "CLEANUP_UNSUPPORTED_INBOUND_RELATION");
                    net.ibizsys.model.dataentity.der.IPSDER1N childRelation =
                            (net.ibizsys.model.dataentity.der.IPSDER1N) relation;
                    IDataEntityRuntime child = getSystemRuntime().getDataEntityRuntime(
                            relation.getMinorPSDataEntityMust().getName(), false);
                    List<IEntityDTO> children = child.select(new SearchContextDTO().eq(
                            childRelation.getPSPickupDEFieldMust().getLowerCaseName(), centerId));
                    if ("PSDEVUSEROBJ".equals(child.getName())) {
                        require(children.size() == 1
                                && personId.equals(children.get(0).getString("psdevuserobjid", null)),
                                "CLEANUP_BLOCKED_BY_OTHER_DEVELOPER_OBJECTS");
                    } else {
                        require(children.isEmpty(), "CLEANUP_BLOCKED_BY_CENTER_DEPENDENCIES");
                    }
                }
                require(developers.select(new SearchContextDTO().eq("psdevcenterid", centerId)).size() == 1,
                        "CLEANUP_BLOCKED_BY_OTHER_DEVELOPERS");
                require(upstreamState.equals(employeeState(employees, employeeRoles, plan)),
                        "UPSTREAM_EMPLOYEE_OR_ROLE_DRIFT");
                developers.executeAction("Remove", null, new Object[] {personId});
                centers.executeAction("Remove", null, new Object[] {centerId});
                require(centers.get(centerId, true) == null && developers.get(personId, true) == null
                        && objects.get(personId, true) == null, "NATIVE_CLEANUP_READBACK_FAILED");
                require(upstreamState.equals(employeeState(employees, employeeRoles, plan)),
                        "UPSTREAM_EMPLOYEE_OR_ROLE_DRIFT");
                return null;
            }, null, ITransactionalUtil.PROPAGATION_REQUIRES_NEW);
            if (!lastResult.get("status").toString().startsWith("IDEMPOTENT")) {
                receipt.put("status", PROVISION.equals(mode) ? "PROVISIONED" : "CLEANED");
                journal(journalPath, receipt, false);
                lastResult.put("status", receipt.get("status"));
            }
            // Re-read outside the transaction; an issued ID alone is not persistence proof.
            if (PROVISION.equals(mode)) {
                matches(centers.get(centerId, true), centerValues);
                matches(developers.get(personId, true), developerValues);
                objectMatches(objects, plan);
            } else {
                require(centers.get(centerId, true) == null && developers.get(personId, true) == null
                        && objects.get(personId, true) == null, "NATIVE_CLEANUP_ABSENCE_FAILED");
            }
            require(upstreamState.equals(employeeState(employees, employeeRoles, plan)),
                    "UPSTREAM_EMPLOYEE_OR_ROLE_DRIFT");
            lastResult.put("independentReadback", true);
        } catch (Throwable failure) {
            lastResult.put("status", "FAILED_REQUIRES_READBACK");
            // Preserve the original failure; never claim rollback solely from an exception.
            try {
                lastResult.put("centerAbsent", centers.get(centerId, true) == null);
                lastResult.put("developerAbsent", developers.get(personId, true) == null);
                lastResult.put("inheritedObjectAbsent", objects.get(personId, true) == null);
            } catch (Throwable readFailure) {
                failure.addSuppressed(readFailure);
            }
            if (failure instanceof Exception) throw (Exception) failure;
            throw new Exception("NATIVE_PROVISIONING_FAILED", failure);
        }
    }
}
