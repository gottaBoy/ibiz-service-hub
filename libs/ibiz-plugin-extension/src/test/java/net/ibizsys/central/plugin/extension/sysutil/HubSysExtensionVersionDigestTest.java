package net.ibizsys.central.plugin.extension.sysutil;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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

    @Test
    public void successfulApplyRemovesItsCreatedModelWorkspaceAndArchiveWithoutChangingRetainedInputs() throws Throwable {
        try (Fixture fixture = new Fixture(); CreatedModelFiles created = new CreatedModelFiles()) {
            byte[] before = Files.readAllBytes(fixture.archive);
            fixture.runtime.apply(true);
            assertEquals(Arrays.asList("update", "source", "publish"), fixture.runtime.events);
            created.assertRemoved(2);
            assertTrue(Arrays.equals(before, Files.readAllBytes(fixture.archive)));
            fixture.assertRetainedInputs();
        }
    }

    @Test
    public void failedApplyRemovesItsCreatedFilesAndPreservesThePrimaryFailureAndKnownDeployState() throws Throwable {
        for (int failure = 0; failure < 6; failure++) {
            try (Fixture fixture = new Fixture(); CreatedModelFiles created = new CreatedModelFiles()) {
                if (failure == 0) fixture.runtime.version.setDigest("0".repeat(32));
                else if (failure == 1) fixture.runtime.version.setDigest(null);
                else if (failure == 2) Files.delete(fixture.archive);
                else if (failure == 3) {
                    Files.write(fixture.archive, new byte[0]);
                    fixture.runtime.version.setDigest(DigestUtils.md5DigestAsHex(new byte[0]));
                } else if (failure == 4) fixture.runtime.failDeployUpdate = true;
                else fixture.runtime.failSourcePublish = true;
                try {
                    fixture.runtime.apply(true);
                    fail("The controlled failure must propagate");
                } catch (Exception expected) {
                    if (failure == 0) assertTrue(expected.getMessage().contains("摘要不匹配"));
                    else if (failure == 1) assertTrue(expected.getMessage().contains("未指定"));
                    else if (failure == 2) assertTrue(expected instanceof java.io.FileNotFoundException);
                    else if (failure == 4) assertEquals("controlled-deploy-update-failure", expected.getMessage());
                    else if (failure == 5) assertEquals("controlled-source-publish-failure", expected.getMessage());
                }
                created.assertRemoved(failure == 1 ? 1 : 2);
                if (failure < 4) assertTrue(fixture.runtime.events.isEmpty());
                else assertEquals(failure == 4 ? Collections.singletonList("update")
                        : Arrays.asList("update", "source"), fixture.runtime.events);
                assertEquals(failure == 5 ? "next" : "previous", fixture.runtime.deploy.getSystemVersionId());
                fixture.assertRetainedInputs();
            }
        }
    }

    @Test
    public void modelCleanupFailureLeavesThePointerAndDatasourceListUnchangedAndRetryCanPublish() throws Throwable {
        try (Fixture fixture = new Fixture("cleanup-" + UUID.randomUUID(), true);
                CreatedModelFiles created = new CreatedModelFiles()) {
            byte[] retainedArchive = Files.readAllBytes(fixture.archive);
            fixture.runtime.deploy.setDataSources(new ArrayList<>(fixture.runtime.deploy.getDataSources()));
            List<V2DeploySystemDataSource> retainedSources = fixture.runtime.deploy.getDataSources();
            try (FaultedModelWorkspace fault = new FaultedModelWorkspace(created, fixture.modelText)) {
                fixture.runtime.beforeDataSourcesRead = fault::blockDeletion;
                try {
                    fixture.runtime.apply(true);
                    fail("The real directory permission failure must propagate");
                } catch (IOException expected) {
                    assertEquals(0, expected.getSuppressed().length);
                }
                fault.assertModelRemains();
                assertEquals("previous", fixture.runtime.deploy.getSystemVersionId());
                assertSame(retainedSources, fixture.runtime.deploy.getDataSources());
                assertEquals(1, retainedSources.size());
                assertTrue(fixture.runtime.events.isEmpty());
                assertTrue(Arrays.equals(retainedArchive, Files.readAllBytes(fixture.archive)));
                fixture.assertRetainedInputs();
            }
            created.assertRemoved(2);
            try (CreatedModelFiles retry = new CreatedModelFiles()) {
                fixture.runtime.apply(true);
                retry.assertRemoved(2);
            }
            assertEquals(Arrays.asList("update", "source", "publish"), fixture.runtime.events);
            assertEquals("next", fixture.runtime.deploy.getSystemVersionId());
            assertEquals(1, retainedSources.size());
            assertEquals(2, fixture.runtime.deploy.getDataSources().size());
            assertEquals("db.db2", fixture.runtime.deploy.getDataSources().get(1).getName());
            assertTrue(Arrays.equals(retainedArchive, Files.readAllBytes(fixture.archive)));
            fixture.assertRetainedInputs();
        }
    }

    @Test
    public void bodyFailureRemainsPrimaryWhenModelCleanupAlsoFailsAndRetryCanPublish() throws Throwable {
        try (Fixture fixture = new Fixture("double-fault-" + UUID.randomUUID(), true);
                CreatedModelFiles created = new CreatedModelFiles()) {
            byte[] retainedArchive = Files.readAllBytes(fixture.archive);
            fixture.runtime.deploy.setDataSources(new ArrayList<>(fixture.runtime.deploy.getDataSources()));
            List<V2DeploySystemDataSource> retainedSources = fixture.runtime.deploy.getDataSources();
            IllegalStateException primary = new IllegalStateException("controlled-local-preparation-failure");
            try (FaultedModelWorkspace fault = new FaultedModelWorkspace(created, fixture.modelText)) {
                fixture.runtime.beforeDataSourcesRead = () -> {
                    fault.blockDeletion();
                    throw primary;
                };
                try {
                    fixture.runtime.apply(true);
                    fail("Both the body and actual cleanup must fail");
                } catch (IllegalStateException expected) {
                    assertSame(primary, expected);
                    assertEquals(1, expected.getSuppressed().length);
                    assertTrue(expected.getSuppressed()[0] instanceof IOException);
                }
                fault.assertModelRemains();
                assertSame(retainedSources, fixture.runtime.deploy.getDataSources());
                assertEquals(1, retainedSources.size());
                assertEquals("previous", fixture.runtime.deploy.getSystemVersionId());
                assertTrue(fixture.runtime.events.isEmpty());
                assertTrue(Arrays.equals(retainedArchive, Files.readAllBytes(fixture.archive)));
                fixture.assertRetainedInputs();
            }
            created.assertRemoved(2);
            try (CreatedModelFiles retry = new CreatedModelFiles()) {
                fixture.runtime.apply(true);
                retry.assertRemoved(2);
            }
            assertEquals(Arrays.asList("update", "source", "publish"), fixture.runtime.events);
            assertEquals("next", fixture.runtime.deploy.getSystemVersionId());
            assertEquals(1, retainedSources.size());
            assertEquals(2, fixture.runtime.deploy.getDataSources().size());
            assertTrue(Arrays.equals(retainedArchive, Files.readAllBytes(fixture.archive)));
            fixture.assertRetainedInputs();
        }
    }

    @Test
    public void newDatasourcePatchCanExtendAnImmutableRetainedListWithoutMutatingIt() throws Throwable {
        try (Fixture fixture = new Fixture("immutable-sources-" + UUID.randomUUID(), true);
                CreatedModelFiles created = new CreatedModelFiles()) {
            List<V2DeploySystemDataSource> retainedSources = fixture.runtime.deploy.getDataSources();
            V2DeploySystemDataSource retainedSource = retainedSources.get(0);
            fixture.runtime.apply(true);
            created.assertRemoved(2);
            assertEquals(Arrays.asList("update", "source", "publish"), fixture.runtime.events);
            assertEquals("next", fixture.runtime.deploy.getSystemVersionId());
            assertEquals(1, retainedSources.size());
            assertSame(retainedSource, fixture.runtime.deploy.getDataSources().get(0));
            assertEquals(2, fixture.runtime.deploy.getDataSources().size());
            assertEquals("db.db2", fixture.runtime.deploy.getDataSources().get(1).getName());
            fixture.assertRetainedInputs();
        }
    }

    private static final class CreatedModelFiles implements AutoCloseable {
        final Path root = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
        final WatchService watcher = FileSystems.getDefault().newWatchService();
        final Set<Path> created = new LinkedHashSet<>();

        CreatedModelFiles() throws Exception {
            root.register(watcher, StandardWatchEventKinds.ENTRY_CREATE);
        }

        void awaitCreated(int minimumCreated) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline) {
                WatchKey key = watcher.poll(50, TimeUnit.MILLISECONDS);
                if (key == null) {
                    if (created.size() >= minimumCreated) break;
                    continue;
                }
                for (WatchEvent<?> event : key.pollEvents()) {
                    assertFalse("The real filesystem witness must not lose events",
                            event.kind() == StandardWatchEventKinds.OVERFLOW);
                    Path relative = (Path) event.context();
                    assertFalse(relative.isAbsolute());
                    assertEquals(1, relative.getNameCount());
                    if (relative.toString().matches("model[0-9]+|model_.*\\.zip"))
                        created.add(root.resolve(relative));
                }
                assertTrue("The owned temporary-directory watch must remain valid", key.reset());
            }
            assertTrue("The test must observe actual workspace creation", created.size() >= minimumCreated);
        }

        void assertRemoved(int minimumCreated) throws Exception {
            awaitCreated(minimumCreated);
            for (Path file : created)
                assertFalse("Only the operation's newly observed temporary paths may disappear: " + file.getFileName(),
                        Files.exists(file, LinkOption.NOFOLLOW_LINKS));
        }

        @Override
        public void close() throws Exception {
            watcher.close();
        }
    }

    private static final class FaultedModelWorkspace implements AutoCloseable {
        final CreatedModelFiles witness;
        final String expectedModel;
        Path directory;
        Object fileKey;
        Set<PosixFilePermission> permissions;

        FaultedModelWorkspace(CreatedModelFiles witness, String expectedModel) {
            this.witness = witness;
            this.expectedModel = expectedModel;
        }

        void blockDeletion() {
            try {
                witness.awaitCreated(2);
                for (Path path : witness.created) {
                    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue;
                    Path model = path.resolve("PSSYSTEM.json");
                    if (!Files.isRegularFile(model, LinkOption.NOFOLLOW_LINKS)
                            || !expectedModel.equals(Files.readString(model, StandardCharsets.UTF_8))) continue;
                    assertEquals("Only this call's unique model may be made unwritable", null, directory);
                    assertEquals(witness.root, path.getParent());
                    try (java.util.stream.Stream<Path> entries = Files.list(path)) {
                        assertEquals(1, entries.count());
                    }
                    directory = path;
                    fileKey = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
                    assertNotNull(fileKey);
                    permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
                    assertEquals(PosixFilePermissions.fromString("rwx------"), permissions);
                    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("r-x------"));
                }
                assertNotNull("The unique extracted model directory must be observed", directory);
            } catch (Exception failure) {
                throw new AssertionError("Unable to inject an owned native filesystem fault", failure);
            }
        }

        void assertModelRemains() throws Exception {
            assertNotNull(directory);
            assertEquals(fileKey, Files.readAttributes(directory, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).fileKey());
            assertEquals(expectedModel, Files.readString(directory.resolve("PSSYSTEM.json"), StandardCharsets.UTF_8));
        }

        @Override
        public void close() throws Exception {
            if (directory == null || permissions == null) return;
            assertModelRemains();
            Files.setPosixFilePermissions(directory, permissions);
            Files.delete(directory.resolve("PSSYSTEM.json"));
            Files.delete(directory);
        }
    }

    private static byte[] modelZip(String id) throws Exception {
        return modelZipText(modelText(id, false));
    }

    private static String modelText(String id, boolean database) {
        return "{\"id\":\"" + id + "\",\"name\":\"Owned fixture\""
                + (database ? ",\"getAllPSSysDBSchemes\":[{\"id\":\"owned-db\",\"name\":\"Owned DB\",\"dSLink\":\"DB2\"}]" : "")
                + "}";
    }

    private static byte[] modelZipText(String model) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            ZipEntry entry = new ZipEntry("PSSYSTEM.json");
            entry.setTime(0);
            zip.putNextEntry(entry);
            zip.write(model.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static final class Fixture implements AutoCloseable {
        final Path directory = Files.createTempDirectory("owned-version-digest-");
        final Path archive = directory.resolve("retained-model.zip");
        final String modelText;
        final MemoryRuntime runtime;

        Fixture() throws Exception {
            this("owned-model", false);
        }

        Fixture(String id, boolean database) throws Exception {
            modelText = modelText(id, database);
            Files.write(archive, modelZipText(modelText));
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
        final V2DeploySystem deploy = new V2DeploySystem() {
            @Override
            public List<V2DeploySystemDataSource> getDataSources() {
                Runnable hook = beforeDataSourcesRead;
                beforeDataSourcesRead = null;
                if (hook != null) hook.run();
                return super.getDataSources();
            }
        };
        final V2SystemVersion version = new V2SystemVersion();
        final V2SystemVersion previous = new V2SystemVersion();
        final List<String> events = new ArrayList<>();
        final ICloudExtensionClient client;
        final IServiceSystemRuntimeBase system;
        boolean failSourcePublish;
        boolean failDeployUpdate;
        boolean removedRetainedInput;
        Runnable beforeDataSourcesRead;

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
                            if (failDeployUpdate) {
                                throw new IllegalStateException("controlled-deploy-update-failure");
                            }
                            deploy.setSystemVersionId(patch.getSystemVersionId());
                            if (patch.containsDataSources()) deploy.setDataSources(patch.getDataSources());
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
