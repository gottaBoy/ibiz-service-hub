package net.ibizsys.runtime.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.Test;

public class ZipUtilsBoundaryTest {

    @Test
    public void nestedUnicodeNamesAndContentsRoundTripWithoutRewriting() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String name = "\u4e2d\u6587/\ud83d\ude80/e\u0301-\"quoted\"\n.txt";
            byte[] content = "\u4e2d\u6587 \ud83d\ude80 e\u0301 \" \\\n".getBytes(StandardCharsets.UTF_8);
            fixture.writeArchive(name, content);
            ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
            assertArrayEquals(content, Files.readAllBytes(fixture.destination.resolve(name)));
        }
    }

    @Test
    public void rootAndNestedDirectoryEntriesAndExistingRegularFilesRemainSupported() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Files.write(fixture.destination.resolve("existing.txt"), new byte[] { 0 });
            Map<String, byte[]> entries = new LinkedHashMap<>();
            entries.put("./", new byte[0]);
            entries.put("./empty/", new byte[0]);
            entries.put("nested/deeper/data.txt", new byte[] { 1, 2 });
            entries.put("existing.txt", new byte[] { 3, 4 });
            fixture.writeArchive(entries);
            ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
            assertTrue(Files.isDirectory(fixture.destination.resolve("empty")));
            assertArrayEquals(new byte[] { 1, 2 },
                    Files.readAllBytes(fixture.destination.resolve("nested/deeper/data.txt")));
            assertArrayEquals(new byte[] { 3, 4 },
                    Files.readAllBytes(fixture.destination.resolve("existing.txt")));
        }
    }

    @Test
    public void parentTraversalCannotOverwriteAnOutsideFile() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.assertRejected("../outside.txt");
        }
    }

    @Test
    public void nestedTraversalCannotOverwriteAnOutsideFile() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.assertRejected("nested/../../outside.txt");
        }
    }

    @Test
    public void siblingWithTheSamePathPrefixIsOutsideTheDestination() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Path sibling = fixture.directory.resolve("destination-sibling");
            fixture.assertRejected("../destination-sibling/created.txt");
            assertFalse(Files.exists(sibling));
        }
    }

    @Test
    public void absoluteEntryCannotOverwriteAnOutsideFile() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.assertRejected(fixture.outside.toAbsolutePath().toString());
        }
    }

    @Test
    public void windowsTraversalDriveAndUncNamesAreRejectedOnEveryHost() throws Exception {
        for (String name : new String[] { "..\\outside.txt", "nested\\..\\..\\outside.txt",
                "C:/outside.txt", "C:outside.txt", "\\\\server\\share\\outside.txt" }) {
            try (Fixture fixture = new Fixture()) {
                fixture.assertRejected(name);
                assertFalse(Files.exists(fixture.destination.resolve(name)));
            }
        }
    }

    @Test
    public void fileEntryCannotReplaceTheDestinationDirectory() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.assertRejected(".");
            assertTrue(Files.isDirectory(fixture.destination));
        }
    }

    @Test
    public void existingFileSymlinkCannotOverwriteItsOutsideTarget() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Path link = fixture.destination.resolve("linked.txt");
            Files.createSymbolicLink(link, fixture.outside);
            fixture.assertRejected("linked.txt");
            assertTrue(Files.isSymbolicLink(link));
        }
    }

    @Test
    public void existingDirectorySymlinkCannotCreateOutsideFilesOrDirectories() throws Exception {
        for (String entry : new String[] { "linked/created.txt", "linked/new-directory/" }) {
            try (Fixture fixture = new Fixture()) {
                Path outsideDirectory = Files.createDirectory(fixture.directory.resolve("external"));
                Files.createDirectories(fixture.destination);
                Files.createSymbolicLink(fixture.destination.resolve("linked"), outsideDirectory);
                fixture.assertRejected(entry);
                try (java.util.stream.Stream<Path> children = Files.list(outsideDirectory)) {
                    assertEquals(0L, children.count());
                }
            }
        }
    }

    @Test
    public void existingInRootFileSymlinkIsNotFollowedOrTruncated() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Path target = fixture.destination.resolve("retained.txt");
            Files.write(target, new byte[] { 7, 8 });
            Files.createSymbolicLink(fixture.destination.resolve("linked.txt"), target);
            fixture.assertRejected("linked.txt");
            assertArrayEquals(new byte[] { 7, 8 }, Files.readAllBytes(target));
        }
    }

    @Test
    public void destinationFileIsRejectedWithoutChangingItsBytes() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.write(fixture.destination, new byte[] { 5, 6 });
            fixture.assertRejected("created.txt");
            assertArrayEquals(new byte[] { 5, 6 }, Files.readAllBytes(fixture.destination));
        }
    }

    @Test
    public void existingHardLinkIsReplacedWithoutChangingItsOutsideTarget() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Path link = fixture.destination.resolve("linked.txt");
            Files.createLink(link, fixture.outside);
            fixture.writeArchive("linked.txt", new byte[] { 1, 2, 3 });
            ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
            assertArrayEquals(fixture.retained, Files.readAllBytes(fixture.outside));
            assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(link));
            assertFalse(Files.isSameFile(link, fixture.outside));
        }
    }

    @Test
    public void badCrcPreservesExistingOutputAndRemovesThePartialTemporaryFile() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Path target = fixture.destination.resolve("retained.txt");
            Files.write(target, fixture.retained);
            byte[] content = new byte[] { 1, 2, 3 };
            CRC32 crc = new CRC32();
            crc.update(content);
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(fixture.archive))) {
                ZipEntry entry = new ZipEntry("retained.txt");
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(content.length);
                entry.setCompressedSize(content.length);
                entry.setCrc(crc.getValue());
                zip.putNextEntry(entry);
                zip.write(content);
                zip.closeEntry();
            }
            byte[] archive = Files.readAllBytes(fixture.archive);
            int nameLength = (archive[26] & 0xff) | ((archive[27] & 0xff) << 8);
            int extraLength = (archive[28] & 0xff) | ((archive[29] & 0xff) << 8);
            archive[30 + nameLength + extraLength] ^= 1;
            Files.write(fixture.archive, archive);
            try {
                ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
                fail("Invalid ZIP CRC must be rejected");
            } catch (java.util.zip.ZipException expected) {
                assertArrayEquals(fixture.retained, Files.readAllBytes(target));
                assertArrayEquals(fixture.retained, Files.readAllBytes(fixture.outside));
                try (java.util.stream.Stream<Path> files = Files.list(fixture.destination)) {
                    assertEquals(1L, files.count());
                }
            }
        }
    }

    @Test
    public void existingExecutableGroupReadableAndWriteOnlyModesSurviveOverwrite() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            assertTrue("This regression requires a POSIX attribute provider",
                    Files.getFileStore(fixture.destination).supportsFileAttributeView(PosixFileAttributeView.class));
            for (String mode : new String[] { "rwxr-xr-x", "rw-r-----", "-w-------" }) {
                Path target = fixture.destination.resolve("mode.txt");
                Files.write(target, fixture.retained);
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(mode));
                PosixFileAttributes before = Files.readAttributes(target, PosixFileAttributes.class);
                fixture.writeArchive("mode.txt", new byte[] { 1, 2, 3 });
                try {
                    ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
                    PosixFileAttributes after = Files.readAttributes(target, PosixFileAttributes.class);
                    assertEquals(before.permissions(), after.permissions());
                    assertEquals(before.owner(), after.owner());
                    assertEquals(before.group(), after.group());
                    Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
                    assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(target));
                } finally {
                    Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
                }
            }
        }
    }

    @Test
    public void newFileUsesTheRealParentsOrdinaryCreationPermissions() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Path reference = Files.createFile(fixture.destination.resolve("ordinary.txt"));
            fixture.writeArchive("extracted.txt", new byte[] { 1, 2, 3 });
            ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
            Path target = fixture.destination.resolve("extracted.txt");
            assertEquals(Files.getOwner(reference), Files.getOwner(target));
            if (Files.getFileStore(reference).supportsFileAttributeView(PosixFileAttributeView.class)) {
                PosixFileAttributes expected = Files.readAttributes(reference, PosixFileAttributes.class);
                PosixFileAttributes actual = Files.readAttributes(target, PosixFileAttributes.class);
                assertEquals(expected.permissions(), actual.permissions());
                assertEquals(expected.group(), actual.group());
                String required = System.getProperty("zip.boundary.expectedNewPermissions");
                if (required != null) {
                    assertEquals("The child umask fixture itself must be meaningful", required,
                            PosixFilePermissions.toString(expected.permissions()));
                }
            } else {
                assertEquals("A non-POSIX profile must not claim a controlled POSIX umask", null,
                        System.getProperty("zip.boundary.expectedNewPermissions"));
            }
            if (Files.getFileStore(reference).supportsFileAttributeView(AclFileAttributeView.class)) {
                assertEquals(Files.getFileAttributeView(reference, AclFileAttributeView.class).getAcl(),
                        Files.getFileAttributeView(target, AclFileAttributeView.class).getAcl());
            }
            assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(target));
        }
    }

    @Test
    public void readOnlyFileCannotBeOverwrittenMerelyBecauseTheParentIsWritable() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Path target = Files.write(fixture.destination.resolve("readonly.txt"), fixture.retained);
            PosixFileAttributeView posix = Files.getFileAttributeView(target, PosixFileAttributeView.class);
            DosFileAttributeView dos = Files.getFileAttributeView(target, DosFileAttributeView.class);
            if (Files.getFileStore(target).supportsFileAttributeView(PosixFileAttributeView.class)) {
                posix.setPermissions(PosixFilePermissions.fromString("r--r-----"));
            } else {
                assertTrue("Read-only regression requires POSIX permissions or a DOS view",
                        Files.getFileStore(target).supportsFileAttributeView(DosFileAttributeView.class));
                dos.setReadOnly(true);
            }
            try {
                boolean writable;
                try (FileChannel probe = FileChannel.open(target, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    writable = true;
                } catch (IOException denied) {
                    writable = false;
                }
                if (Boolean.getBoolean("zip.boundary.requireReadOnlyRejection")) {
                    assertFalse("The allocated non-root profile must actually deny the ordinary write probe", writable);
                }
                fixture.writeArchive("readonly.txt", new byte[] { 1, 2, 3 });
                if (writable) {
                    // A privileged caller's real WRITE permission is also the legacy contract.
                    ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
                    assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(target));
                } else {
                    try {
                        ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
                        fail("Read-only output must retain the original write-access refusal");
                    } catch (IOException expected) {
                        assertArrayEquals(fixture.retained, Files.readAllBytes(target));
                        if (Files.getFileStore(target).supportsFileAttributeView(PosixFileAttributeView.class)) {
                            assertEquals(PosixFilePermissions.fromString("r--r-----"),
                                    Files.getPosixFilePermissions(target));
                        } else {
                            assertTrue(dos.readAttributes().isReadOnly());
                        }
                        try (java.util.stream.Stream<Path> files = Files.list(fixture.destination)) {
                            assertEquals(1L, files.count());
                        }
                    }
                }
            } finally {
                if (Files.getFileStore(target).supportsFileAttributeView(PosixFileAttributeView.class)) {
                    Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
                } else {
                    Files.getFileAttributeView(target, DosFileAttributeView.class).setReadOnly(false);
                }
            }
        }
    }

    @Test
    public void overwritePreservesSupportedAccessAndUserAttributesWithoutRestoringOldModificationTime() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Path target = Files.write(fixture.destination.resolve("attributes.txt"), fixture.retained);
            UserDefinedFileAttributeView user = Files.getFileStore(target)
                    .supportsFileAttributeView(UserDefinedFileAttributeView.class)
                    ? Files.getFileAttributeView(target, UserDefinedFileAttributeView.class) : null;
            byte[] marker = new byte[] { 10, 20, 30, 40 };
            if (user != null) {
                assertEquals(marker.length, user.write("zip-boundary-marker", ByteBuffer.wrap(marker)));
            }
            DosFileAttributeView dos = Files.getFileStore(target)
                    .supportsFileAttributeView(DosFileAttributeView.class)
                    ? Files.getFileAttributeView(target, DosFileAttributeView.class) : null;
            DosFileAttributes expectedDos = null;
            if (dos != null) {
                dos.setHidden(true);
                dos.setSystem(true);
                expectedDos = dos.readAttributes();
            }
            AclFileAttributeView acl = Files.getFileStore(target)
                    .supportsFileAttributeView(AclFileAttributeView.class)
                    ? Files.getFileAttributeView(target, AclFileAttributeView.class) : null;
            java.util.List<java.nio.file.attribute.AclEntry> expectedAcl = acl == null ? null : acl.getAcl();
            Files.getFileAttributeView(target, java.nio.file.attribute.BasicFileAttributeView.class)
                    .setTimes(FileTime.fromMillis(946684800000L), FileTime.fromMillis(946684801000L), null);
            BasicFileAttributes before = Files.readAttributes(target, BasicFileAttributes.class);
            fixture.writeArchive("attributes.txt", new byte[] { 1, 2, 3 });
            ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
            BasicFileAttributes after = Files.readAttributes(target, BasicFileAttributes.class);
            assertEquals(before.lastAccessTime(), after.lastAccessTime());
            assertFalse("A real content overwrite must not restore the old mtime",
                    before.lastModifiedTime().equals(after.lastModifiedTime()));
            if (user != null) {
                UserDefinedFileAttributeView actual = Files.getFileAttributeView(target, UserDefinedFileAttributeView.class);
                ByteBuffer value = ByteBuffer.allocate(actual.size("zip-boundary-marker"));
                assertEquals(marker.length, actual.read("zip-boundary-marker", value));
                assertArrayEquals(marker, value.array());
            }
            if (dos != null) {
                DosFileAttributes actual = Files.readAttributes(target, DosFileAttributes.class);
                assertEquals(expectedDos.isHidden(), actual.isHidden());
                assertEquals(expectedDos.isSystem(), actual.isSystem());
                assertEquals(expectedDos.isReadOnly(), actual.isReadOnly());
            }
            if (acl != null) {
                assertEquals(expectedAcl, Files.getFileAttributeView(target, AclFileAttributeView.class).getAcl());
            }
            System.out.println("ZIP_ATTRIBUTE_VIEWS\tuser=" + (user != null) + "\tdos=" + (dos != null)
                    + "\tacl=" + (acl != null));
            assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(target));
        }
    }

    @Test
    public void hardLinkReplacementPreservesModesWithoutChangingOutsideBytesOrAccessTime() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            assertTrue("This regression requires a POSIX attribute provider",
                    Files.getFileStore(fixture.outside).supportsFileAttributeView(PosixFileAttributeView.class));
            Files.setPosixFilePermissions(fixture.outside, PosixFilePermissions.fromString("rwxr-x---"));
            Files.getFileAttributeView(fixture.outside, java.nio.file.attribute.BasicFileAttributeView.class)
                    .setTimes(null, FileTime.fromMillis(946684801000L), null);
            Path target = Files.createLink(fixture.destination.resolve("linked.txt"), fixture.outside);
            PosixFileAttributes before = Files.readAttributes(fixture.outside, PosixFileAttributes.class);
            fixture.writeArchive("linked.txt", new byte[] { 1, 2, 3 });
            ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
            PosixFileAttributes outside = Files.readAttributes(fixture.outside, PosixFileAttributes.class);
            PosixFileAttributes extracted = Files.readAttributes(target, PosixFileAttributes.class);
            assertEquals(before.permissions(), outside.permissions());
            assertEquals(before.lastAccessTime(), outside.lastAccessTime());
            assertEquals(before.permissions(), extracted.permissions());
            assertEquals(before.owner(), extracted.owner());
            assertEquals(before.group(), extracted.group());
            assertFalse(Files.isSameFile(target, fixture.outside));
            assertArrayEquals(fixture.retained, Files.readAllBytes(fixture.outside));
            assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(target));
        }
    }

    @Test
    public void writeOnlySingleLinkRetainsIdentityAndOtherwiseUnreadableMetadata() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Path target = Files.write(fixture.destination.resolve("writeonly.txt"), fixture.retained);
            UserDefinedFileAttributeView user = Files.getFileAttributeView(target, UserDefinedFileAttributeView.class);
            DosFileAttributeView dos = Files.getFileAttributeView(target, DosFileAttributeView.class);
            assertTrue(Files.getFileStore(target).supportsFileAttributeView(UserDefinedFileAttributeView.class));
            assertTrue(Files.getFileStore(target).supportsFileAttributeView(DosFileAttributeView.class));
            byte[] marker = new byte[] { 11, 22, 33 };
            assertEquals(marker.length, user.write("zip-writeonly-marker", ByteBuffer.wrap(marker)));
            dos.setHidden(true);
            dos.setSystem(true);
            Files.getFileAttributeView(target, java.nio.file.attribute.BasicFileAttributeView.class)
                    .setTimes(null, FileTime.fromMillis(946684801000L), null);
            BasicFileAttributes before = Files.readAttributes(target, BasicFileAttributes.class);
            assertTrue("The native profile must expose a stable file identity", before.fileKey() != null);
            assertEquals(1, Files.getAttribute(target, "unix:nlink", LinkOption.NOFOLLOW_LINKS));
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("-w-------"));
            try {
                assertWriteOnlyMetadataReadsDenied(target);
                fixture.writeArchive("writeonly.txt", new byte[] { 1, 2, 3, 4 });
                ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
                BasicFileAttributes after = Files.readAttributes(target, BasicFileAttributes.class);
                assertEquals(before.fileKey(), after.fileKey());
                assertEquals(before.lastAccessTime(), after.lastAccessTime());
                assertEquals(PosixFilePermissions.fromString("-w-------"), Files.getPosixFilePermissions(target));
                assertEquals(1, Files.getAttribute(target, "unix:nlink", LinkOption.NOFOLLOW_LINKS));
                assertWriteOnlyMetadataReadsDenied(target);
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
                ByteBuffer value = ByteBuffer.allocate(marker.length);
                assertEquals(marker.length, user.read("zip-writeonly-marker", value));
                assertArrayEquals(marker, value.array());
                assertTrue(dos.readAttributes().isHidden());
                assertTrue(dos.readAttributes().isSystem());
                assertArrayEquals(new byte[] { 1, 2, 3, 4 }, Files.readAllBytes(target));
            } finally {
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
            }
        }
    }

    @Test
    public void writeOnlyHardLinkRefusesWithoutChangingOutsideBytesModesOrAccessTime() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Path target = Files.createLink(fixture.destination.resolve("linked.txt"), fixture.outside);
            Files.getFileAttributeView(fixture.outside, java.nio.file.attribute.BasicFileAttributeView.class)
                    .setTimes(null, FileTime.fromMillis(946684801000L), null);
            Files.setPosixFilePermissions(fixture.outside, PosixFilePermissions.fromString("-w-------"));
            BasicFileAttributes before = Files.readAttributes(fixture.outside, BasicFileAttributes.class);
            assertEquals(2, Files.getAttribute(target, "unix:nlink", LinkOption.NOFOLLOW_LINKS));
            try {
                fixture.writeArchive("linked.txt", new byte[] { 1, 2, 3 });
                try {
                    ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
                    fail("Unreadable hard-link metadata must not authorize an in-place write or incomplete copy");
                } catch (IOException expected) {
                    BasicFileAttributes after = Files.readAttributes(fixture.outside, BasicFileAttributes.class);
                    assertEquals(before.fileKey(), after.fileKey());
                    assertEquals(before.lastAccessTime(), after.lastAccessTime());
                    assertEquals(PosixFilePermissions.fromString("-w-------"), Files.getPosixFilePermissions(target));
                    assertTrue(Files.isSameFile(target, fixture.outside));
                    assertEquals(2, Files.getAttribute(target, "unix:nlink", LinkOption.NOFOLLOW_LINKS));
                    try (java.util.stream.Stream<Path> files = Files.list(fixture.destination)) {
                        assertEquals(1L, files.count());
                    }
                }
                Files.setPosixFilePermissions(fixture.outside, PosixFilePermissions.fromString("rw-------"));
                assertArrayEquals(fixture.retained, Files.readAllBytes(fixture.outside));
                assertArrayEquals(fixture.retained, Files.readAllBytes(target));
            } finally {
                Files.setPosixFilePermissions(fixture.outside, PosixFilePermissions.fromString("rw-------"));
            }
        }
    }

    @Test
    public void unknownLinkCountProviderCannotAdmitTheActualInPlaceWriter() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.writeArchive("entry.txt", fixture.retained);
            try (java.nio.file.FileSystem other = java.nio.file.FileSystems.newFileSystem(
                    fixture.archive, (ClassLoader) null)) {
                Path target = other.getPath("/entry.txt");
                assertTrue(Files.isRegularFile(target));
                try {
                    Files.getAttribute(target, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
                    fail("The fixture must actually have no supported unix link-count query");
                } catch (UnsupportedOperationException | IllegalArgumentException expected) {
                    // Exercise the actual admission body, not a test copy of its provider rules.
                }
                Class<?> body = Class.forName("net.ibizsys.runtime.util.ZipUtils$SingleLinkOutput");
                java.lang.reflect.Method read = body.getDeclaredMethod("readIdentity", Path.class);
                read.setAccessible(true);
                assertEquals("Unknown provider/link count must never be guessed as one", null, read.invoke(null, target));
                assertArrayEquals(fixture.retained, Files.readAllBytes(target));
            }
        }
    }

    @Test
    public void badCrcCannotTruncateAWriteOnlySingleLinkOrLeaveStagingResidue() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Files.createDirectories(fixture.destination);
            Path target = Files.write(fixture.destination.resolve("writeonly.txt"), fixture.retained);
            Files.getFileAttributeView(target, java.nio.file.attribute.BasicFileAttributeView.class)
                    .setTimes(null, FileTime.fromMillis(946684801000L), null);
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("-w-------"));
            BasicFileAttributes before = Files.readAttributes(target, BasicFileAttributes.class);
            writeBadCrcArchive(fixture, "writeonly.txt");
            try {
                try {
                    ZipUtils.unzip(fixture.archive.toFile(), fixture.destination.toFile());
                    fail("The full CRC must be checked before truncating the original inode");
                } catch (java.util.zip.ZipException expected) {
                    BasicFileAttributes after = Files.readAttributes(target, BasicFileAttributes.class);
                    assertEquals(before.fileKey(), after.fileKey());
                    assertEquals(before.size(), after.size());
                    assertEquals(before.lastModifiedTime(), after.lastModifiedTime());
                    assertEquals(before.lastAccessTime(), after.lastAccessTime());
                    assertEquals(PosixFilePermissions.fromString("-w-------"), Files.getPosixFilePermissions(target));
                    try (java.util.stream.Stream<Path> files = Files.list(fixture.destination)) {
                        assertEquals(1L, files.count());
                    }
                }
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
                assertArrayEquals(fixture.retained, Files.readAllBytes(target));
            } finally {
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
            }
        }
    }

    @Test
    public void retainedWriterRejectsIdentityPermissionAndLinkDriftBeforeTruncation() throws Exception {
        Class<?> body = Class.forName("net.ibizsys.runtime.util.ZipUtils$SingleLinkOutput");
        java.lang.reflect.Method open = body.getDeclaredMethod("open", Path.class);
        java.lang.reflect.Method overwrite = body.getDeclaredMethod("overwrite", FileChannel.class, byte[].class);
        open.setAccessible(true);
        overwrite.setAccessible(true);
        for (String drift : new String[] { "identity", "permissions", "links" }) {
            try (Fixture fixture = new Fixture()) {
                Files.createDirectories(fixture.destination);
                Path target = Files.write(fixture.destination.resolve("retained.txt"), fixture.retained);
                Path retained = fixture.directory.resolve("retained-inode");
                Object writer = open.invoke(null, target);
                assertTrue("The Linux single-link fixture must actually acquire a retained writer", writer != null);
                try (FileChannel staged = FileChannel.open(fixture.directory.resolve("staged"),
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    staged.write(ByteBuffer.wrap(new byte[] { 1, 2, 3, 4 }));
                    if ("identity".equals(drift)) {
                        Files.move(target, retained);
                        Files.write(target, fixture.retained);
                    } else if ("permissions".equals(drift)) {
                        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--------"));
                    } else {
                        Files.createLink(retained, target);
                    }
                    try {
                        overwrite.invoke(writer, staged, new byte[1024]);
                        fail("Changed identity, permissions or link count must refuse before original truncation");
                    } catch (java.lang.reflect.InvocationTargetException expected) {
                        assertTrue(expected.getCause() instanceof IOException);
                    }
                    assertArrayEquals(fixture.retained, Files.readAllBytes(target));
                    if (Files.exists(retained)) {
                        assertArrayEquals(fixture.retained, Files.readAllBytes(retained));
                    }
                } finally {
                    ((AutoCloseable) writer).close();
                }
            }
        }
    }

    private static void assertWriteOnlyMetadataReadsDenied(Path file) throws IOException {
        try {
            Files.readAttributes(file, DosFileAttributes.class);
            fail("The recorded Linux DOS view must require READ access for this write-only fixture");
        } catch (java.nio.file.AccessDeniedException expected) {
            // The metadata remains on the inode even though this process cannot read it in0200 mode.
        }
        try {
            Files.getFileAttributeView(file, UserDefinedFileAttributeView.class).list();
            fail("The recorded Linux user-attribute view must require READ access for this write-only fixture");
        } catch (java.nio.file.AccessDeniedException expected) {
            // No temporary permission expansion is allowed in the implementation.
        }
    }

    private static void writeBadCrcArchive(Fixture fixture, String name) throws IOException {
        byte[] content = new byte[] { 1, 2, 3 };
        CRC32 crc = new CRC32();
        crc.update(content);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(fixture.archive))) {
            ZipEntry entry = new ZipEntry(name);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(content.length);
            entry.setCompressedSize(content.length);
            entry.setCrc(crc.getValue());
            zip.putNextEntry(entry);
            zip.write(content);
            zip.closeEntry();
        }
        byte[] archive = Files.readAllBytes(fixture.archive);
        int nameLength = (archive[26] & 0xff) | ((archive[27] & 0xff) << 8);
        int extraLength = (archive[28] & 0xff) | ((archive[29] & 0xff) << 8);
        archive[30 + nameLength + extraLength] ^= 1;
        Files.write(fixture.archive, archive);
    }

    private static final class Fixture implements AutoCloseable {
        final Path directory = Files.createTempDirectory("owned-zip-boundary-");
        final Path archive = directory.resolve("input.zip");
        final Path destination = directory.resolve("destination");
        final Path outside = directory.resolve("outside.txt");
        final byte[] retained = new byte[] { 9, 8, 7 };

        Fixture() throws IOException {
            Files.write(outside, retained);
        }

        void writeArchive(String name, byte[] content) throws IOException {
            Map<String, byte[]> entries = new LinkedHashMap<>();
            entries.put(name, content);
            writeArchive(entries);
        }

        void writeArchive(Map<String, byte[]> entries) throws IOException {
            try (OutputStream bytes = Files.newOutputStream(archive);
                    ZipOutputStream zip = new ZipOutputStream(bytes)) {
                for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                    zip.putNextEntry(new ZipEntry(entry.getKey()));
                    zip.write(entry.getValue());
                    zip.closeEntry();
                }
            }
        }

        void assertRejected(String entry) throws IOException {
            writeArchive(entry, entry.endsWith("/") ? new byte[0] : new byte[] { 1, 2, 3 });
            try {
                ZipUtils.unzip(archive.toFile(), destination.toFile());
                fail("Unsafe ZIP entry must be rejected");
            } catch (IOException expected) {
                assertArrayEquals(retained, Files.readAllBytes(outside));
            }
        }

        @Override
        public void close() throws IOException {
            try (java.util.stream.Stream<Path> paths = Files.walk(directory)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
                    Files.delete(path);
                }
            }
        }
    }
}
