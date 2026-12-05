package net.ibizsys.central.plugin.extension.sysutil;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.Test;
import org.springframework.util.DigestUtils;

import net.ibizsys.central.cloud.core.IServiceSystemRuntimeBase;
import net.ibizsys.central.cloud.core.cloudutil.client.ICloudExtensionClient;
import net.ibizsys.central.cloud.core.util.domain.V2DeploySystem;
import net.ibizsys.central.cloud.core.util.domain.V2DeploySystemDataSource;
import net.ibizsys.central.cloud.core.util.domain.V2SystemVersion;
import net.ibizsys.runtime.sysutil.ISysFileUtilRuntime;

public class HubSysExtensionVersionDigestTest {

    @Test
    public void applyingCurrentVersionReturnsExistingDeployWithoutMutationOrPublication() throws Throwable {
        try (Fixture fixture = new Fixture()) {
            Files.delete(fixture.archive);
            V2DeploySystem result = fixture.runtime.apply("previous", true);
            assertSame(fixture.runtime.deploy, result);
            assertEquals("previous", result.getSystemVersionId());
            assertTrue(fixture.runtime.events.isEmpty());
            fixture.assertRetainedInputs();
        }
    }

    @Test
    public void absentVersionReturnsExistingDeployWithoutMutationOrPublication() throws Throwable {
        for (String versionId : new String[] { null, "" }) {
            try (Fixture fixture = new Fixture()) {
                Files.delete(fixture.archive);
                V2DeploySystem result = fixture.runtime.apply(versionId, true);
                assertSame(fixture.runtime.deploy, result);
                assertEquals("previous", result.getSystemVersionId());
                assertTrue(fixture.runtime.events.isEmpty());
                fixture.assertRetainedInputs();
            }
        }
    }

    @Test
    public void matchingBuiltDigestAppliesAndPreservesRetainedInputs() throws Throwable {
        try (Fixture fixture = new Fixture()) {
            byte[] before = Files.readAllBytes(fixture.archive);
            V2DeploySystem result = fixture.runtime.apply(true);
            assertEquals("next", result.getSystemVersionId());
            assertEquals(Arrays.asList("update", "source", "publish"), fixture.runtime.events);
            assertTrue(Arrays.equals(before, Files.readAllBytes(fixture.archive)));
            fixture.assertRetainedInputs();
        }
    }

    @Test
    public void uppercaseNativeMd5RemainsCompatibleAndPublishFalseIsRespected() throws Throwable {
        try (Fixture fixture = new Fixture()) {
            fixture.runtime.version.setDigest(fixture.runtime.version.getDigest().toUpperCase(Locale.ROOT));
            fixture.runtime.apply(false);
            assertEquals(Arrays.asList("update", "source"), fixture.runtime.events);
            fixture.assertRetainedInputs();
        }
    }

    @Test
    public void validButDifferentModelZipCannotChangeTheDeployPointer() throws Throwable {
        try (Fixture fixture = new Fixture()) {
            String originalDigest = fixture.runtime.version.getDigest();
            Files.write(fixture.archive, modelZip("different-model"));
            fixture.assertRejected("摘要不匹配");
            assertEquals(originalDigest, fixture.runtime.version.getDigest());
            assertTrue(Arrays.equals(modelZip("different-model"), Files.readAllBytes(fixture.archive)));
        }
    }

    @Test
    public void absentOrMalformedDigestCannotReachMutationOrPublication() throws Throwable {
        for (String digest : new String[] { null, "", " ", "not-a-digest", "0".repeat(32) }) {
            try (Fixture fixture = new Fixture()) {
                fixture.runtime.version.setDigest(digest);
                fixture.assertRejected(digest == null || digest.isEmpty() ? "未指定" : "摘要不匹配");
            }
        }
    }

    @Test
    public void missingLocalOssInputCannotChangeTheDeployPointer() throws Throwable {
        try (Fixture fixture = new Fixture()) {
            Files.delete(fixture.archive);
            fixture.assertRejected(null);
        }
    }

    @Test
    public void matchingDigestDoesNotBypassNativeModelParsing() throws Throwable {
        try (Fixture fixture = new Fixture()) {
            Files.write(fixture.archive, new byte[0]);
            fixture.runtime.version.setDigest(DigestUtils.md5DigestAsHex(new byte[0]));
            fixture.assertRejected(null);
        }
    }

    @Test
    public void sourcePublishFailureStillPropagatesAndDoesNotClaimRollback() throws Throwable {
        try (Fixture fixture = new Fixture()) {
            fixture.runtime.failSourcePublish = true;
            try {
                fixture.runtime.apply(true);
                fail("The source publication failure must propagate");
            } catch (IllegalStateException expected) {
                assertEquals("controlled-source-publish-failure", expected.getMessage());
            }
            assertEquals("next", fixture.runtime.deploy.getSystemVersionId());
            assertEquals(Arrays.asList("update", "source"), fixture.runtime.events);
            fixture.assertRetainedInputs();
        }
    }

    private static byte[] modelZip(String id) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            ZipEntry entry = new ZipEntry("PSSYSTEM.json");
            entry.setTime(0);
            zip.putNextEntry(entry);
            zip.write(("{\"id\":\"" + id + "\",\"name\":\"Owned fixture\"}")
                    .getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static final class Fixture implements AutoCloseable {
        final Path directory = Files.createTempDirectory("owned-version-digest-");
        final Path archive = directory.resolve("retained-model.zip");
        final MemoryRuntime runtime;

        Fixture() throws Exception {
            Files.write(archive, modelZip("owned-model"));
            runtime = new MemoryRuntime(archive);
        }

        void assertRejected(String message) throws Throwable {
            try {
                runtime.apply(true);
                fail("Invalid input must fail before mutation");
            } catch (Exception expected) {
                if (message != null) {
                    assertNotNull(expected.getMessage());
                    assertTrue(expected.getMessage(), expected.getMessage().contains(message));
                }
            }
            assertEquals("previous", runtime.deploy.getSystemVersionId());
            assertTrue(runtime.events.isEmpty());
            assertRetainedInputs();
        }

        void assertRetainedInputs() {
            assertEquals("owned-system", runtime.deploy.getSystemId());
            assertEquals("retained-deploy-oss", runtime.deploy.getOssFile());
            assertEquals("retained-deploy-digest", runtime.deploy.getOssFileDigest());
            assertEquals("retained-branch", runtime.deploy.get("owned_branch_witness"));
            assertEquals("retained-settings", runtime.deploy.get("settings"));
            assertEquals("retained-permissions", runtime.deploy.get("owned_permission_witness"));
            assertEquals("db.retained", runtime.deploy.getDataSources().get(0).getName());
            assertEquals("previous", runtime.previous.getId());
            assertEquals("previous-oss", runtime.previous.getOssFile());
            assertEquals("previous-digest", runtime.previous.getDigest());
            assertEquals("next-oss", runtime.version.getOssFile());
            assertFalse(runtime.removedRetainedInput);
        }

        @Override
        public void close() throws Exception {
            try (java.util.stream.Stream<Path> entries = Files.walk(directory)) {
                for (Path entry : (Iterable<Path>) entries.sorted(Collections.reverseOrder())::iterator) {
                    Files.delete(entry);
                }
            }
        }
    }

    private static final class MemoryRuntime extends HubSysExtensionUtilRuntimeBase {
        final V2DeploySystem deploy = new V2DeploySystem();
        final V2SystemVersion version = new V2SystemVersion();
        final V2SystemVersion previous = new V2SystemVersion();
        final List<String> events = new ArrayList<>();
        final ICloudExtensionClient client;
        final IServiceSystemRuntimeBase system;
        boolean failSourcePublish;
        boolean removedRetainedInput;

        MemoryRuntime(Path archive) throws Exception {
            deploy.setId("owned-deploy");
            deploy.setSystemId("owned-system");
            deploy.setSystemVersionId("previous");
            deploy.setOssFile("retained-deploy-oss");
            deploy.setOssFileDigest("retained-deploy-digest");
            deploy.set("owned_branch_witness", "retained-branch");
            deploy.set("settings", "retained-settings");
            deploy.set("owned_permission_witness", "retained-permissions");
            V2DeploySystemDataSource source = new V2DeploySystemDataSource();
            source.setName("db.retained");
            deploy.setDataSources(Collections.singletonList(source));
            previous.setId("previous");
            previous.setOssFile("previous-oss");
            previous.setDigest("previous-digest");
            version.setId("next");
            version.setSystemId("owned-system");
            version.setName("Owned next version");
            version.setOssFile("next-oss");
            version.setDigest(DigestUtils.md5DigestAsHex(Files.readAllBytes(archive)));

            client = (ICloudExtensionClient) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { ICloudExtensionClient.class }, (proxy, method, args) -> {
                        switch (method.getName()) {
                        case "getDeploySystem":
                            assertEquals("owned-deploy", args[0]);
                            return deploy;
                        case "getSystemVersion":
                            assertEquals("owned-system", args[0]);
                            assertEquals("next", args[1]);
                            return version;
                        case "updateDeploySystem":
                            assertEquals("owned-deploy", args[0]);
                            V2DeploySystem patch = (V2DeploySystem) args[1];
                            assertEquals("next", patch.getSystemVersionId());
                            events.add("update");
                            deploy.setSystemVersionId(patch.getSystemVersionId());
                            return deploy;
                        default:
                            removedRetainedInput = method.getName().startsWith("remove");
                            throw new AssertionError("Unexpected native client call: " + method.getName());
                        }
                    });
            ISysFileUtilRuntime files = (ISysFileUtilRuntime) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { ISysFileUtilRuntime.class }, (proxy, method, args) -> {
                        if ("getOSSFile".equals(method.getName())) {
                            assertEquals("next-oss", args[0]);
                            net.ibizsys.runtime.util.domain.File file = new net.ibizsys.runtime.util.domain.File();
                            file.setLocalPath(archive.toString());
                            return file;
                        }
                        throw new AssertionError("Unexpected OSS client call: " + method.getName());
                    });
            system = (IServiceSystemRuntimeBase) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { IServiceSystemRuntimeBase.class }, (proxy, method, args) -> {
                        if ("getSysFileUtilRuntime".equals(method.getName())) {
                            return files;
                        }
                        throw new AssertionError("Unexpected system runtime call: " + method.getName());
                    });
        }

        V2DeploySystem apply(boolean publish) throws Throwable {
            return apply("next", publish);
        }

        V2DeploySystem apply(String versionId, boolean publish) throws Throwable {
            return onApplySystemVersion("owned-deploy", versionId, publish);
        }

        @Override
        public ICloudExtensionClient getCloudExtensionClient() {
            return client;
        }

        @Override
        public IServiceSystemRuntimeBase getSystemRuntime() {
            return system;
        }

        @Override
        protected void doPublishSystemSource(V2DeploySystem deploy, V2SystemVersion version) {
            events.add("source");
            if (failSourcePublish) {
                throw new IllegalStateException("controlled-source-publish-failure");
            }
        }

        @Override
        protected boolean doPublishDeploySystemVer(V2DeploySystem deploy) {
            events.add("publish");
            return true;
        }

        @Override
        protected void logEvent(int level, String category, String info, Object data) {
        }
    }
}
