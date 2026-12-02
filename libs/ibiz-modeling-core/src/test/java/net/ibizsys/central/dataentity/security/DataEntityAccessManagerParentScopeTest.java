package net.ibizsys.central.dataentity.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import net.ibizsys.central.ISystemRuntime;
import net.ibizsys.central.cloud.core.service.util.ResponseExceptionHandler;
import net.ibizsys.central.dataentity.IDataEntityRuntime;
import net.ibizsys.central.util.EntityDTO;
import net.ibizsys.central.util.IEntityDTO;
import net.ibizsys.central.util.ISearchContextDTO;
import net.ibizsys.central.util.SearchContextDTO;
import net.ibizsys.model.dataentity.defield.IPSDEField;
import net.ibizsys.model.dataentity.defield.IPSPickupDEField;
import net.ibizsys.model.dataentity.der.IPSDER1N;
import net.ibizsys.model.dataentity.priv.IPSDEOPPriv;
import net.ibizsys.runtime.dataentity.DataEntityRuntimeException;
import net.ibizsys.runtime.dataentity.security.DEDataAccCtrlModes;
import net.ibizsys.runtime.security.DataAccessActions;
import net.ibizsys.runtime.util.Conditions;
import net.ibizsys.runtime.util.DataTypes;
import net.ibizsys.runtime.util.Errors;
import net.ibizsys.runtime.util.ISearchCond;
import net.ibizsys.runtime.util.ISearchFieldCond;
import org.junit.jupiter.api.Test;

class DataEntityAccessManagerParentScopeTest {
    @FunctionalInterface
    interface Call {
        Object invoke(String method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Call call) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
            (object, method, args) -> {
                if (method.getName().equals("toString")) return type.getSimpleName();
                return call.invoke(method.getName(), args);
            });
    }

    static class Fixture extends DataEntityAccessManager implements AutoCloseable {
        final Connection db;
        final int mode;
        final List<String> trace = new ArrayList<>();
        final List<Map<String, Object>> filters = new ArrayList<>();
        boolean allowParent = true;
        boolean allowState = true;
        boolean mapping = true;
        final IPSDEField parentField = field("PROJECT_ID");
        final IPSDEField keyField = field("ID");
        final IPSDER1N relation = proxy(IPSDER1N.class,
            (method, args) -> method.equals("getPSPickupDEFieldMust") ? parentField : null);
        final IPSDEOPPriv privilege = proxy(IPSDEOPPriv.class, (method, args) -> {
            if (method.equals("getMapPSDEOPPrivName")) return "READ";
            if (method.equals("getMapPSDERMust")) return relation;
            return null;
        });
        final IDataEntityAccessManager parentAccess = proxy(IDataEntityAccessManager.class,
            (method, args) -> {
                if (method.equals("testDataAccessActionIf")) {
                    trace.add("parent-authorize:" + args[1]);
                    return allowParent && "project-a".equals(args[1]);
                }
                return null;
            });
        final IDataEntityRuntime parent = proxy(IDataEntityRuntime.class, (method, args) -> {
            if (method.equals("getDataEntityAccessManager")) return parentAccess;
            if (method.equals("getId")) return "project";
            return null;
        });
        final ISystemRuntime system = proxy(ISystemRuntime.class, (method, args) -> {
            if (method.equals("convertValue")) return args[1];
            return null;
        });
        final IDataEntityRuntime child = proxy(IDataEntityRuntime.class, (method, args) -> {
            if (method.equals("createSearchContext")) return new SearchContextDTO();
            if (method.equals("getSystemRuntime")) return system;
            if (method.equals("getKeyPSDEField")) return keyField;
            if (method.equals("getMasterPSDER")) return relation;
            if (method.equals("getFieldValue")) return ((IEntityDTO) args[0]).get(((IPSDEField) args[1]).getLowerCaseName());
            if (method.equals("selectSimple")) return select((ISearchContextDTO) args[0]);
            if (method.equals("testDataAccessAction")) {
                trace.add("child-state");
                return allowState;
            }
            if (method.equals("getLogicName")) return "work item";
            if (method.equals("getName")) return "WORK_ITEM";
            if (method.equals("getId")) return "work_item";
            return null;
        });

        Fixture(int mode) throws Exception {
            this.mode = mode;
            db = DriverManager.getConnection("jdbc:h2:mem:parent_scope_" + UUID.randomUUID());
            db.createStatement().execute("CREATE TABLE WORK_ITEM (ID VARCHAR(100) PRIMARY KEY, PROJECT_ID VARCHAR(100))");
            db.createStatement().execute("INSERT INTO WORK_ITEM VALUES ('own', 'project-a'), ('foreign', 'project-b')");
        }

        private static IPSDEField field(String name) {
            return proxy(IPSPickupDEField.class, (method, args) -> {
                if (method.equals("getName")) return name;
                if (method.equals("getLowerCaseName")) return name.toLowerCase();
                if (method.equals("getStdDataType")) return DataTypes.VARCHAR;
                return null;
            });
        }

        List<IEntityDTO> select(ISearchContextDTO context) throws Exception {
            trace.add("child-select");
            Map<String, Object> values = new HashMap<>();
            for (ISearchCond condition : context.getSearchConds()) {
                ISearchFieldCond field = (ISearchFieldCond) condition;
                assertEquals(Conditions.EQ, field.getCondOp());
                Object value = field.isParamMode() ? context.get(String.valueOf(field.getValue())) : field.getValue();
                values.put(field.getFieldName().toUpperCase(), value);
            }
            filters.add(values);
            List<IEntityDTO> result = new ArrayList<>();
            String sql = values.containsKey("PROJECT_ID")
                ? "SELECT ID, PROJECT_ID FROM WORK_ITEM WHERE ID=? AND PROJECT_ID=?"
                : "SELECT ID, PROJECT_ID FROM WORK_ITEM WHERE ID=?";
            try (PreparedStatement statement = db.prepareStatement(sql)) {
                statement.setObject(1, values.get("ID"));
                if (values.containsKey("PROJECT_ID")) statement.setObject(2, values.get("PROJECT_ID"));
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        EntityDTO dto = new EntityDTO();
                        dto.set("id", rows.getString(1));
                        dto.set("project_id", rows.getString(2));
                        result.add(dto);
                    }
                }
            }
            return result;
        }

        @Override
        public int getDataAccCtrlMode() {
            return mode;
        }

        @Override
        public IDataEntityRuntime getDataEntityRuntime() {
            return child;
        }

        @Override
        public IPSDEOPPriv getPSDEOPPriv(IDataEntityRuntime parentRuntime, String action, boolean mustMap) {
            return mapping ? privilege : null;
        }

        boolean read(String parentId, String childId) throws Exception {
            return testDataAccessAction(null, parent, parentId, childId, null, DataAccessActions.READ);
        }

        IEntityDTO unscoped(String key) throws Exception {
            return getSimpleEntity(key);
        }

        int count() throws Exception {
            try (ResultSet rows = db.createStatement().executeQuery("SELECT COUNT(*) FROM WORK_ITEM")) {
                rows.next();
                return rows.getInt(1);
            }
        }

        @Override
        public void close() throws Exception {
            db.close();
        }
    }

    @Test
    void authorizedParentReturns404ForADeletedNestedChild() throws Exception {
        for (int mode : new int[] { DEDataAccCtrlModes.MASTER_SELF, DEDataAccCtrlModes.MASTER }) {
            try (Fixture fixture = new Fixture(mode)) {
                assertTrue(fixture.read("project-a", "own"));
                fixture.db.createStatement().execute("DELETE FROM WORK_ITEM WHERE ID='own'");
                fixture.trace.clear();
                DataEntityRuntimeException error = assertThrows(DataEntityRuntimeException.class,
                    () -> fixture.read("project-a", "own"));
                assertEquals(Errors.INVALIDDATA, error.getErrorCode());
                assertEquals(404, new ResponseExceptionHandler().getResponseEntity(error).getStatusCodeValue());
                assertEquals(Arrays.asList("parent-authorize:project-a", "child-select"), fixture.trace);
                assertEquals(1, fixture.count(), "Authorization checks cannot mutate surviving data");
            }
        }
    }

    @Test
    void unauthorizedParentDoesNotRevealWhetherTheChildExists() throws Exception {
        for (int mode : new int[] { DEDataAccCtrlModes.MASTER_SELF, DEDataAccCtrlModes.MASTER }) {
            for (String key : new String[] { "own", "missing", "foreign" }) {
                try (Fixture fixture = new Fixture(mode)) {
                    fixture.allowParent = false;
                    assertFalse(fixture.read("project-a", key));
                    assertEquals(Arrays.asList("parent-authorize:project-a"), fixture.trace);
                    assertTrue(fixture.filters.isEmpty(), "No child existence query before parent authorization");
                    assertEquals(2, fixture.count());
                }
            }
        }
    }

    @Test
    void unauthorizedForeignParentCannotProbeARealChild() throws Exception {
        try (Fixture fixture = new Fixture(DEDataAccCtrlModes.MASTER_SELF)) {
            assertFalse(fixture.read("project-b", "foreign"));
            assertTrue(fixture.filters.isEmpty());
            assertEquals(Arrays.asList("parent-authorize:project-b"), fixture.trace);
        }
    }

    @Test
    void wrongParentAndMissingChildShareTheSame404InsideAuthorizedScope() throws Exception {
        try (Fixture fixture = new Fixture(DEDataAccCtrlModes.MASTER_SELF)) {
            for (String key : new String[] { "foreign", "missing", "own' OR 1=1 --" }) {
                DataEntityRuntimeException error = assertThrows(DataEntityRuntimeException.class,
                    () -> fixture.read("project-a", key));
                assertEquals(Errors.INVALIDDATA, error.getErrorCode());
                assertEquals(404, new ResponseExceptionHandler().getResponseEntity(error).getStatusCodeValue());
                assertEquals("project-a", fixture.filters.get(fixture.filters.size() - 1).get("PROJECT_ID"));
                assertEquals(key, fixture.filters.get(fixture.filters.size() - 1).get("ID"));
            }
            assertEquals(2, fixture.count());
        }
    }

    @Test
    void existingChildStateDenialStillReturnsFalseAfterParentAndRelationshipChecks() throws Exception {
        try (Fixture fixture = new Fixture(DEDataAccCtrlModes.MASTER_SELF)) {
            fixture.allowState = false;
            assertFalse(fixture.read("project-a", "own"));
            assertEquals(Arrays.asList("parent-authorize:project-a", "child-select", "child-state"), fixture.trace);
            assertEquals(2, fixture.count());
        }
    }

    @Test
    void masterModeWithoutAnExplicitPrivilegeStillScopesItsRead() throws Exception {
        try (Fixture fixture = new Fixture(DEDataAccCtrlModes.MASTER)) {
            fixture.mapping = false;
            assertTrue(fixture.read("project-a", "own"));
            DataEntityRuntimeException error = assertThrows(DataEntityRuntimeException.class,
                () -> fixture.read("project-a", "foreign"));
            assertEquals(Errors.INVALIDDATA, error.getErrorCode());
            assertEquals(2, fixture.count());
        }
    }

    @Test
    void parentScopedCreateRetainsInputAssociationValidation() throws Exception {
        for (int mode : new int[] { DEDataAccCtrlModes.MASTER_SELF, DEDataAccCtrlModes.MASTER }) {
            try (Fixture fixture = new Fixture(mode)) {
                EntityDTO input = new EntityDTO();
                input.set("project_id", "project-a");
                assertTrue(fixture.testDataAccessAction(null, fixture.parent, "project-a",
                    null, input, DataAccessActions.CREATE));
                input.set("project_id", "project-b");
                DataEntityRuntimeException error = assertThrows(DataEntityRuntimeException.class,
                    () -> fixture.testDataAccessAction(null, fixture.parent, "project-a",
                        null, input, DataAccessActions.CREATE));
                assertEquals(Errors.ACCESSDENY, error.getErrorCode());
                assertEquals("project-b", input.get("project_id"), "No association rewrite");
                assertTrue(fixture.filters.isEmpty(), "Create validation cannot query arbitrary child keys");
                assertEquals(2, fixture.count());
            }
        }
    }

    @Test
    void unscopedMissingKeysRetainTheirNonDisclosureContract() throws Exception {
        try (Fixture fixture = new Fixture(DEDataAccCtrlModes.MASTER_SELF)) {
            DataEntityRuntimeException error = assertThrows(DataEntityRuntimeException.class,
                () -> fixture.unscoped("missing"));
            assertEquals(Errors.ACCESSDENY, error.getErrorCode());
            assertEquals(403, new ResponseExceptionHandler().getResponseEntity(error).getStatusCodeValue());
        }
    }
}
