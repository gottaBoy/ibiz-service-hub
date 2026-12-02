package net.ibizsys.runtime.dataentity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import net.ibizsys.central.dataentity.security.IDataEntityAccessManager;
import net.ibizsys.model.dataentity.IPSDataEntity;
import net.ibizsys.model.dataentity.der.IPSDER1N;
import net.ibizsys.model.dataentity.der.IPSDER1NBase;
import net.ibizsys.model.dataentity.der.IPSDERCustom;
import net.ibizsys.runtime.security.IUserContext;
import net.ibizsys.runtime.util.ActionSession;
import net.ibizsys.runtime.util.ActionSessionManager;
import net.ibizsys.runtime.util.ErrorException;
import net.ibizsys.runtime.util.Errors;
import net.ibizsys.runtime.util.SimpleEntity;

public class CascadeRemoveContextTest {
    private static final String RELATION_PATH =
            "PSMODULES/ProjMgmt/PSDATAENTITIES/board/PSDERS/DER1N_BOARD_PROJECT_PROJECT_ID.json";
    private static String guardCode;

    @AfterEach
    void cleanSession() {
        ActionSessionManager.clearThreadState();
    }

    @Test
    void exactParentKeyRelationRuntimeAndSessionAreRequired() {
        Fixture f = new Fixture();
        ActionSessionManager.openSession("owner");
        assertFalse(f.active("project-a"));
        try (CascadeRemoveContext.Scope ignored = CascadeRemoveContext.open(
                f.parent, "project-a", f.relation, f.child)) {
            assertTrue(f.active("project-a"));
            assertFalse(f.active("project-b"));
            assertFalse(CascadeRemoveContext.isActive(f.parent, "project-a",
                    f.otherRelation, f.child));
            IPSDER1N sameIdDifferentObject = f.relation(IPSDER1N.class, "RELATION", 1);
            assertTrue(CascadeRemoveContext.isActive(f.parent, "project-a",
                    sameIdDifferentObject, f.child));
            assertFalse(CascadeRemoveContext.isActive(new Fixture().parent, "project-a",
                    f.relation, f.child));
            assertFalse(CascadeRemoveContext.isActive(f.parent, "project-a",
                    f.relation, new Fixture().child));
            ActionSession nested = ActionSessionManager.openNestedSession("unrelated");
            assertFalse(f.active("project-a"));
            ActionSessionManager.closeNestedSession(nested, false);
            assertTrue(f.active("project-a"));
        }
        assertFalse(f.active("project-a"));
    }

    @Test
    void nestedExceptionRestoresOuterAndLaterSameThreadCannotReuseIt() {
        Fixture f = new Fixture();
        ActionSessionManager.openSession("owner");
        RuntimeException original = new RuntimeException("child failed");
        try (CascadeRemoveContext.Scope ignored = CascadeRemoveContext.open(
                f.parent, "outer", f.relation, f.child)) {
            RuntimeException actual = assertThrows(RuntimeException.class, () -> {
                try (CascadeRemoveContext.Scope nested = CascadeRemoveContext.open(
                        f.parent, "inner", f.relation, f.child)) {
                    assertFalse(f.active("outer"));
                    assertTrue(f.active("inner"));
                    throw original;
                }
            });
            assertSame(original, actual);
            assertTrue(f.active("outer"));
            assertFalse(f.active("inner"));
        }
        ActionSessionManager.closeSession(false);
        ActionSessionManager.openSession("later-task");
        assertFalse(f.active("outer"));
        assertFalse(f.active("inner"));
    }

    @Test
    void newThreadDoesNotInheritScope() throws Exception {
        Fixture f = new Fixture();
        ActionSessionManager.openSession("owner");
        try (CascadeRemoveContext.Scope ignored = CascadeRemoveContext.open(
                f.parent, "project-a", f.relation, f.child)) {
            AtomicBoolean leaked = new AtomicBoolean(true);
            Thread childThread = new Thread(() -> leaked.set(f.active("project-a")));
            childThread.start();
            childThread.join();
            assertFalse(leaked.get());
            assertTrue(f.active("project-a"));
        }
    }

    @Test
    void outOfOrderCloseFailsClosed() {
        Fixture f = new Fixture();
        ActionSessionManager.openSession("owner");
        CascadeRemoveContext.Scope outer =
                CascadeRemoveContext.open(f.parent, "outer", f.relation, f.child);
        CascadeRemoveContext.Scope inner =
                CascadeRemoveContext.open(f.parent, "inner", f.relation, f.child);
        assertThrows(IllegalStateException.class, outer::close);
        assertFalse(f.active("outer"));
        assertFalse(f.active("inner"));
        assertThrows(IllegalStateException.class, inner::close);
        assertFalse(f.active("outer"));
    }

    @Test
    void invalidRelationAndMissingSessionCannotEstablishScope() {
        Fixture f = new Fixture();
        try (CascadeRemoveContext.Scope ignored =
                CascadeRemoveContext.open(f.parent, "project-a", f.relation, f.child)) {
            assertFalse(f.active("project-a"));
        }
        ActionSessionManager.openSession("owner");
        try (CascadeRemoveContext.Scope ignored =
                CascadeRemoveContext.open(f.parent, "project-a", f.relation, new Fixture().child)) {
            assertFalse(f.active("project-a"));
        }
        try (CascadeRemoveContext.Scope ignored =
                CascadeRemoveContext.open(f.parent, "project-a", f.relation, f.child)) {
            assertTrue(f.active("project-a"));
            try (CascadeRemoveContext.Scope invalid =
                    CascadeRemoveContext.open(f.parent, "project-a", f.nonDeleteRelation, f.child)) {
                assertFalse(f.active("project-a"));
            }
            assertTrue(f.active("project-a"));
        }
        assertFalse(f.active("project-a"));
    }

    @Test
    void actualCascadeWithoutSessionStillExecutesWithoutGrantingScope() throws Throwable {
        Fixture f = new Fixture();
        AtomicBoolean removed = new AtomicBoolean();
        f.onRemove = () -> {
            removed.set(true);
            assertFalse(f.active("project-a"));
        };
        f.parent.cascade("project-a", f.relation);
        assertTrue(removed.get());
        assertFalse(f.active("project-a"));
    }

    @Test
    void actualOneToManyAndCustomCascadeDispatchCloseOnFailure() throws Throwable {
        for (boolean custom : Arrays.asList(false, true)) {
            Fixture f = new Fixture();
            ActionSessionManager.openSession("owner");
            IPSDER1NBase relation = custom ? f.customRelation : f.relation;
            RuntimeException original = new RuntimeException("child remove failed");
            f.onRemove = () -> {
                assertTrue(CascadeRemoveContext.isActive(
                        f.parent, "project-a", relation, f.child));
                assertFalse(CascadeRemoveContext.isActive(
                        f.parent, "another-project", relation, f.child));
                throw original;
            };
            assertSame(original, assertThrows(RuntimeException.class,
                    () -> f.parent.cascade("project-a", relation)));
            assertFalse(CascadeRemoveContext.isActive(
                    f.parent, "project-a", relation, f.child));
            ActionSessionManager.closeSession(false);
        }
    }

    @Test
    void guardOnlyTrustsFrameworkScopeAndRequiresParentDeletePrivilege() throws Exception {
        Fixture f = new Fixture();
        ActionSessionManager.openSession("owner").setUserContext(f.actor);
        f.grants.add("SUBDATA");
        assertEquals(0, f.guard("project-a"));
        try (CascadeRemoveContext.Scope ignored = CascadeRemoveContext.open(
                f.parent, "project-a", f.relation, f.child)) {
            assertAccessDenied(() -> f.guard("project-a"));
            f.grants.add("DELETE");
            assertEquals(1, f.guard("project-a"));
            assertEquals(0, f.guard("another-project"));
        }
        assertEquals(0, f.guard("project-a"));
        assertEquals(new HashSet<>(Arrays.asList("SUBDATA", "DELETE")), f.checkedPrivileges);
    }

    @Test
    void guardRejectsReadonlyNoaccessAnonymousAndOrglessActors() throws Exception {
        Fixture f = new Fixture();
        ActionSession session = ActionSessionManager.openSession("owner");
        session.setUserContext(f.actor);
        assertAccessDenied(() -> f.guard("project-a"));
        try (CascadeRemoveContext.Scope ignored = CascadeRemoveContext.open(
                f.parent, "project-a", f.relation, f.child)) {
            assertAccessDenied(() -> f.guard("project-a"));
            f.grants.add("DELETE");
            session.setUserContext(actor(true, "user-a", "org-a"));
            assertAccessDenied(() -> f.guard("project-a"));
            session.setUserContext(actor(false, "user-a", ""));
            assertAccessDenied(() -> f.guard("project-a"));
            session.setUserContext(null);
            assertAccessDenied(() -> f.guard("project-a"));
        }
        assertFalse(f.active("project-a"));
    }

    public static void main(String[] args) throws Throwable {
        loadGuard(Paths.get(args[0]));
        int count = 0;
        for (java.lang.reflect.Method method : CascadeRemoveContextTest.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Test.class)) {
                CascadeRemoveContextTest test = new CascadeRemoveContextTest();
                try {
                    method.invoke(test);
                    count++;
                } catch (java.lang.reflect.InvocationTargetException ex) {
                    throw ex.getCause();
                } finally {
                    test.cleanSession();
                }
            }
        }
        System.out.println("CASCADE_REMOVE_TESTS_PASSED=" + count
                + " databaseExecuted=false httpExecuted=false deployed=false");
    }

    private static void loadGuard(java.nio.file.Path file) throws Exception {
        JsonNode logic = new ObjectMapper().readTree(Files.readAllBytes(file));
        for (JsonNode node : logic.get("getPSDELogicNodes")) {
            if ("CheckParentCascade".equals(node.path("codeName").asText())) {
                guardCode = node.path("code").asText();
            }
        }
        assertTrue(guardCode != null && !guardCode.isEmpty());
    }

    private static void requireGuard() throws Exception {
        if (guardCode != null) return;
        java.nio.file.Path base = Paths.get("").toAbsolutePath();
        while (base != null) {
            java.nio.file.Path candidate = base.resolve(
                    "plm/model/PSMODULES/ProjMgmt/PSDATAENTITIES/board/PSDELOGICS/before_remove.json");
            if (Files.isRegularFile(candidate)) {
                loadGuard(candidate);
                return;
            }
            base = base.getParent();
        }
        throw new IllegalStateException("The current Board model is required for the guard regression");
    }

    private static void assertAccessDenied(ThrowingSupplier action) {
        Throwable failure = assertThrows(Throwable.class, action::get);
        while (failure.getCause() != null && !(failure instanceof ErrorException)) {
            failure = failure.getCause();
        }
        assertTrue(failure instanceof ErrorException, failure.toString());
        assertEquals(Errors.ACCESSDENY, ((ErrorException) failure).getErrorCode());
    }

    private interface ThrowingSupplier {
        Object get() throws Exception;
    }

    public static final class Logic {
        private final SimpleEntity stored;
        private final SimpleEntity result;

        Logic(SimpleEntity stored, SimpleEntity result) {
            this.stored = stored;
            this.result = result;
        }

        public Param param(String name) {
            return new Param("Default".equals(name) ? stored : result);
        }
    }

    public static final class Param {
        private final SimpleEntity value;

        Param(SimpleEntity value) {
            this.value = value;
        }

        public SimpleEntity getReal() {
            return value;
        }
    }

    private static final class Fixture {
        final Set<String> grants = new HashSet<>();
        final Set<String> checkedPrivileges = new HashSet<>();
        final IUserContext actor = actor(false, "user-a", "org-a");
        final IPSDataEntity parentModel = model("PROJECT");
        IPSDataEntity childModel;
        IPSDER1N relation;
        IPSDER1N otherRelation;
        IPSDER1N nonDeleteRelation;
        IPSDERCustom customRelation;
        net.ibizsys.central.ISystemRuntime system;
        final ParentRuntime parent = new ParentRuntime();
        net.ibizsys.central.dataentity.IDataEntityRuntime child;
        Runnable onRemove = () -> { };

        Fixture() {
            childModel = proxy(IPSDataEntity.class, (p, m, a) -> {
                if ("getId".equals(m.getName())) return "BOARD";
                if ("getDynaModelFilePath".equals(m.getName())) return "BOARD";
                if ("getMinorPSDERs".equals(m.getName())) return Arrays.asList(this.relation);
                throw new AssertionError(m.getName());
            });
            relation = relation(IPSDER1N.class, "RELATION", 1);
            otherRelation = relation(IPSDER1N.class, "OTHER", 1);
            nonDeleteRelation = relation(IPSDER1N.class, "NO_DELETE", -1);
            customRelation = relation(IPSDERCustom.class, "CUSTOM", 1);
            IDataEntityAccessManager access = proxy(IDataEntityAccessManager.class, (p, m, a) -> {
                if ("testDataAccessActionIf".equals(m.getName())) {
                    assertSame(actor, a[0]);
                    checkedPrivileges.add((String) a[2]);
                    return grants.contains(a[2]);
                }
                throw new AssertionError(m.getName());
            });
            system = proxy(net.ibizsys.central.ISystemRuntime.class, (p, m, a) -> {
                if ("getDataEntityRuntime".equals(m.getName())) {
                    return "project".equals(a[0]) ? parent : this.child;
                }
                throw new AssertionError(m.getName());
            });
            parent.fixture = this;
            parent.access = access;
            child = proxy(net.ibizsys.central.dataentity.IDataEntityRuntime.class, (p, m, a) -> {
                switch (m.getName()) {
                    case "getId": return "BOARD";
                    case "getSystemRuntime": return system;
                    case "getPSDataEntity": return childModel;
                    case "removeByForeignKey": onRemove.run(); return null;
                    default: throw new AssertionError(m.getName());
                }
            });
        }

        private <T extends IPSDER1NBase> T relation(Class<T> type, String id, int remove) {
            return proxy(type, (p, m, a) -> {
                switch (m.getName()) {
                    case "getId": return id;
                    case "getRemoveActionType": return remove;
                    case "getMajorPSDataEntityMust": return parentModel;
                    case "getMinorPSDataEntityMust":
                    case "getMinorPSDataEntity": return childModel;
                    case "getDynaModelFilePath": return RELATION_PATH;
                    case "getPSPickupDEField":
                    case "getPickupPSDEField": return null;
                    default: throw new AssertionError(m.getName());
                }
            });
        }

        boolean active(Object key) {
            return CascadeRemoveContext.isActive(parent, key, relation, child);
        }

        int guard(String persistedProjectId) throws Exception {
            requireGuard();
            SimpleEntity stored = new SimpleEntity();
            stored.set("project_id", persistedProjectId);
            stored.set("cascade_remove", 1);
            stored.set("is_deleted", 1);
            SimpleEntity result = new SimpleEntity();
            result.set("cascade_remove", 1);
            ScriptEngine engine = new ScriptEngineManager().getEngineByName("Groovy");
            engine.put("logic", new Logic(stored, result));
            engine.put("sys", system);
            engine.eval(guardCode);
            return ((Number) result.get("cascade_remove")).intValue();
        }
    }

    public static final class ParentRuntime extends net.ibizsys.central.dataentity.DataEntityRuntime {
        private Fixture fixture;
        private IDataEntityAccessManager access;

        @Override
        public String getId() {
            return "PROJECT";
        }

        @Override
        public net.ibizsys.central.ISystemRuntime getSystemRuntime() {
            return fixture.system;
        }

        @Override
        public IDataEntityAccessManager getDataEntityAccessManager() {
            return access;
        }

        void cascade(Object key, IPSDER1NBase relation) throws Throwable {
            if (relation instanceof IPSDER1N) {
                super.removeReferenceBeforeRemove(key, "Remove", null,
                        (IPSDER1N) relation, fixture.parentModel, null, null);
            } else {
                super.removeReferenceBeforeRemove(key, "Remove", null,
                        (IPSDERCustom) relation, fixture.parentModel, null, null);
            }
        }
    }

    private static IPSDataEntity model(String id) {
        return proxy(IPSDataEntity.class, (p, m, a) -> {
            if ("getId".equals(m.getName())) return id;
            throw new AssertionError(m.getName());
        });
    }

    private static IUserContext actor(boolean anonymous, String id, String org) {
        return proxy(IUserContext.class, (p, m, a) -> {
            switch (m.getName()) {
                case "isAnonymoususer": return anonymous;
                case "getUserid": return id;
                case "getOrgid": return org;
                case "getLocale": return "en";
                default: throw new AssertionError(m.getName());
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, handler);
    }
}
