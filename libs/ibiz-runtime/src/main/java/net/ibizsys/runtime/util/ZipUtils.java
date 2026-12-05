package net.ibizsys.runtime.util;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileOwnerAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public class ZipUtils {

	private static final org.apache.commons.logging.Log log = org.apache.commons.logging.LogFactory.getLog(ZipUtils.class);

	public static void zip(File file, File zipFile) throws IOException {
		long nBeginTime = System.currentTimeMillis();
		try (ZipOutputStream zipOutputStream = new ZipOutputStream(new FileOutputStream(zipFile))) {
			long nTime = System.currentTimeMillis();
			zip(file, zipOutputStream);
			log.debug(String.format("压缩文件[%1$s]耗时[%2$s]ms", file.getAbsolutePath(), System.currentTimeMillis() - nTime));
			zipOutputStream.flush();
			zipOutputStream.close();
		}
		log.debug(String.format("生成压缩文件[%1$s]耗时[%2$s]ms", zipFile.getAbsolutePath(), System.currentTimeMillis() - nBeginTime));
	}

	public static void zip(List<File> fileList, File zipFile) throws IOException {
		long nBeginTime = System.currentTimeMillis();
		try (ZipOutputStream zipOutputStream = new ZipOutputStream(new FileOutputStream(zipFile))) {
			for(File file : fileList) {
				long nTime = System.currentTimeMillis();
				zip(file, zipOutputStream);
				log.debug(String.format("压缩文件[%1$s]耗时[%2$s]ms", file.getAbsolutePath(), System.currentTimeMillis() - nTime));
			}
			zipOutputStream.flush();
			zipOutputStream.close();
		}
		log.debug(String.format("生成压缩文件[%1$s]耗时[%2$s]ms", zipFile.getAbsolutePath(), System.currentTimeMillis() - nBeginTime));
	}
	
	public static void zip(File file, ZipOutputStream zipOutputStream) throws IOException {
		int nFolderLength = 0;
		if (file.isFile()) {
			nFolderLength = file.getParentFile().getAbsolutePath().length();
		} else {
			nFolderLength = file.getAbsolutePath().length();
		}
		zip(file, zipOutputStream, nFolderLength + 1);
	}

	public static void zip(File file, ZipOutputStream zipOutputStream, int nFolderLength) throws IOException {

		if (file.isFile()) {
			ByteBuffer byteBuffer = ByteBuffer.allocate(1024);
			ZipEntry zipEntry = new ZipEntry(file.getAbsolutePath().substring(nFolderLength).replace("\\", "/"));
			zipEntry.setTime(file.lastModified());
			zipOutputStream.putNextEntry(zipEntry);

			try (FileInputStream fis = new FileInputStream(file); FileChannel channel = fis.getChannel();) {
				while (true) {
					byteBuffer.clear();
					int read = channel.read(byteBuffer);
					if (read == -1)
						break;
					zipOutputStream.write(byteBuffer.array(), 0, read);
				}
			}
			zipOutputStream.closeEntry();
		} else {
			File[] files = file.listFiles();
			if (files == null || files.length == 0) {
				ZipEntry zipEntry = new ZipEntry(file.getAbsolutePath().substring(nFolderLength).replace("\\", "/") + "/");
				zipEntry.setTime(file.lastModified());
				zipOutputStream.putNextEntry(zipEntry);
				zipOutputStream.closeEntry();
			} else {
				for (File item : files) {
					zip(item, zipOutputStream, nFolderLength);
				}
			}
		}
	}
	
	public static void zipFile(File file, ZipOutputStream zipOutputStream, String strEntry) throws IOException {

		if (file.isFile()) {
			ByteBuffer byteBuffer = ByteBuffer.allocate(1024);
			ZipEntry zipEntry = new ZipEntry(strEntry);
			zipEntry.setTime(file.lastModified());
			zipOutputStream.putNextEntry(zipEntry);

			try (FileInputStream fis = new FileInputStream(file); FileChannel channel = fis.getChannel();) {
				while (true) {
					byteBuffer.clear();
					int read = channel.read(byteBuffer);
					if (read == -1)
						break;
					zipOutputStream.write(byteBuffer.array(), 0, read);
				}
			}
			zipOutputStream.closeEntry();
		} else {
			throw new IOException("文件对象不支持目录");
		}
	}
	

	/**
	 * Extracts individual entries into a caller-owned, quiescent destination.
	 * A proven Linux single-link output retains its inode after staged CRC validation.
	 * Other outputs require replacement with their exposed NIO attributes preserved.
	 * In-place I/O failure can leave a partial file; this is not an archive transaction.
	 */
	public static void unzip(File zipFile, File dstFolder) throws IOException {

		Files.createDirectories(dstFolder.toPath());
		Path destDir = dstFolder.toPath().toRealPath();

		// buffer to read and write data in the file
		byte[] buffer = new byte[1024];
		try(FileInputStream fis = new FileInputStream(zipFile); ZipInputStream zis = new ZipInputStream(fis); ) {
			ZipEntry ZE = zis.getNextEntry();
			while (ZE != null) {
				String fileName = ZE.getName();
				// ZIP names use '/' even on Windows; reject alternate absolute/path syntax.
				if (fileName.isEmpty() || fileName.startsWith("/") || fileName.indexOf('\\') >= 0
						|| fileName.indexOf('\0') >= 0
						|| (fileName.length() >= 2 && fileName.charAt(1) == ':')) {
					throw new IOException("Invalid ZIP entry path");
				}
				Path newFile = destDir.resolve(fileName).normalize();
				if (!newFile.startsWith(destDir) || (!ZE.isDirectory() && newFile.equals(destDir))
						|| !newFile.toFile().getCanonicalFile().toPath().startsWith(destDir)) {
					throw new IOException("ZIP entry escapes destination");
				}
				if(ZE.isDirectory()) {
					Files.createDirectories(newFile);
				}
				else {
					Files.createDirectories(newFile.getParent());
					if (!newFile.getParent().toRealPath().startsWith(destDir)) {
						throw new IOException("ZIP entry escapes destination");
					}
					if (Files.isSymbolicLink(newFile) || Files.isDirectory(newFile, LinkOption.NOFOLLOW_LINKS)) {
						throw new IOException("Invalid ZIP output file");
					}
					try (SingleLinkOutput existing = SingleLinkOutput.open(newFile)) {
						OutputAttributes attributes = existing == null ? OutputAttributes.read(newFile) : null;
						// No payload reaches either final path until ZipInputStream validates its CRC.
						try (StagedEntry temporary = StagedEntry.create(newFile.getParent())) {
							if (attributes != null) {
								attributes.apply(temporary.file);
							}
							int len;
							while ((len = zis.read(buffer)) != -1) {
								ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, len);
								while (bytes.hasRemaining()) temporary.channel.write(bytes);
							}
							if (existing != null) {
								existing.overwrite(temporary.channel, buffer);
							} else {
								temporary.channel.close();
								// Never write through a hard-linked or unproven original inode.
								Files.move(temporary.file, newFile, StandardCopyOption.REPLACE_EXISTING);
							}
						}
					}
				}
				
				// close this ZipEntry
				zis.closeEntry();
				ZE = zis.getNextEntry();
			}

		}
	}

	private static <V extends FileAttributeView> V attributeView(Path file, Class<V> type) throws IOException {
		if (!Files.getFileStore(file).supportsFileAttributeView(type)) {
			return null;
		}
		V view = Files.getFileAttributeView(file, type, LinkOption.NOFOLLOW_LINKS);
		if (view == null) {
			throw new IOException("ZIP output attribute view unavailable: " + type.getSimpleName());
		}
		return view;
	}

	private static final class SingleLinkOutput implements AutoCloseable {
		final Path file;
		final Map<String, Object> identity;
		final FileChannel channel;

		private SingleLinkOutput(Path file, Map<String, Object> identity, FileChannel channel) {
			this.file = file;
			this.identity = identity;
			this.channel = channel;
		}

		private static Map<String, Object> readIdentity(Path file) throws IOException {
			// Only the supported Linux unix view binds nlink/dev/ino to one NOFOLLOW stat.
			if (file.getFileSystem().provider() != FileSystems.getDefault().provider()
					|| !"sun.nio.fs.LinuxFileSystemProvider".equals(file.getFileSystem().provider().getClass().getName())
					|| !Files.getFileStore(file).supportsFileAttributeView("unix")) {
				return null;
			}
			Map<String, Object> values;
			try {
				values = Files.readAttributes(file,
						"unix:dev,ino,nlink,mode,uid,gid,size,lastModifiedTime,ctime,fileKey,isRegularFile",
						LinkOption.NOFOLLOW_LINKS);
			} catch (UnsupportedOperationException | IllegalArgumentException unsupported) {
				return null;
			}
			if (!Boolean.TRUE.equals(values.get("isRegularFile")) || values.get("fileKey") == null
					|| !(values.get("nlink") instanceof Integer) || ((Integer) values.get("nlink")) != 1
					|| !(values.get("dev") instanceof Long) || !(values.get("ino") instanceof Long)
					|| !(values.get("mode") instanceof Integer) || !(values.get("uid") instanceof Integer)
					|| !(values.get("gid") instanceof Integer) || !(values.get("size") instanceof Long)
					|| !(values.get("lastModifiedTime") instanceof FileTime) || !(values.get("ctime") instanceof FileTime)) {
				return null;
			}
			return Collections.unmodifiableMap(new LinkedHashMap<>(values));
		}

		static SingleLinkOutput open(Path file) throws IOException {
			Map<String, Object> identity;
			try {
				identity = readIdentity(file);
			} catch (NoSuchFileException absent) {
				return null;
			}
			if (identity == null) {
				return null;
			}
			FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
			SingleLinkOutput output = new SingleLinkOutput(file, identity, channel);
			try {
				output.verify();
				return output;
			} catch (IOException | RuntimeException | Error failure) {
				try {
					output.close();
				} catch (IOException | RuntimeException | Error cleanup) {
					failure.addSuppressed(cleanup);
				}
				throw failure;
			}
		}

		private void verify() throws IOException {
			if (!identity.equals(readIdentity(file))) {
				throw new IOException("ZIP output identity or single-link proof changed");
			}
		}

		void overwrite(FileChannel staged, byte[] buffer) throws IOException {
			verify();
			// Recheck current WRITE authority without modifying permissions or truncating.
			try (FileChannel probe = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
				verify();
			}
			staged.position(0);
			// The caller reaches this only after full entry EOF/CRC validation and repeated pins.
			channel.truncate(0);
			channel.position(0);
			ByteBuffer bytes = ByteBuffer.wrap(buffer);
			while (staged.read(bytes) != -1) {
				bytes.flip();
				while (bytes.hasRemaining()) channel.write(bytes);
				bytes.clear();
			}
			Map<String, Object> after = readIdentity(file);
			if (after == null || !identity.get("fileKey").equals(after.get("fileKey"))
					|| !identity.get("dev").equals(after.get("dev")) || !identity.get("ino").equals(after.get("ino"))) {
				throw new IOException("ZIP output identity changed during the in-place write");
			}
		}

		@Override
		public void close() throws IOException {
			channel.close();
		}
	}

	private static final class StagedEntry implements AutoCloseable {
		final Path directory;
		final Path file;
		FileChannel channel;

		private StagedEntry(Path directory) {
			this.directory = directory;
			this.file = directory.resolve("entry");
		}

		static StagedEntry create(Path parent) throws IOException {
			StagedEntry entry = new StagedEntry(Files.createTempDirectory(parent, ".ibiz-unzip-"));
			Path empty = parent.resolve(".ibiz-unzip-" + UUID.randomUUID() + ".tmp");
			boolean emptyCreated = false;
			try {
				PosixFileAttributeView posix = attributeView(entry.directory, PosixFileAttributeView.class);
				if (posix != null) {
					Set<PosixFilePermission> ownerOnly = EnumSet.of(PosixFilePermission.OWNER_READ,
							PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
					posix.setPermissions(ownerOnly);
					if (!posix.readAttributes().permissions().equals(ownerOnly)) {
						throw new IOException("ZIP staging directory is not private");
					}
				} else {
					AclFileAttributeView acl = attributeView(entry.directory, AclFileAttributeView.class);
					if (acl == null) {
						throw new IOException("ZIP staging requires POSIX permissions or an ACL view");
					}
					List<AclEntry> ownerOnly = Collections.singletonList(AclEntry.newBuilder()
							.setType(AclEntryType.ALLOW).setPrincipal(acl.getOwner())
							.setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
					acl.setAcl(ownerOnly);
					if (!acl.getAcl().equals(ownerOnly)) {
						throw new IOException("ZIP staging directory is not private");
					}
				}
				// Normal creation in the real parent retains its umask/default ACL/group inheritance.
				// This inode is empty until it is inside the private directory.
				entry.channel = FileChannel.open(empty, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
						StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
				emptyCreated = true;
				Files.move(empty, entry.file);
				emptyCreated = false;
				return entry;
			} catch (IOException | RuntimeException | Error failure) {
				try {
					entry.close();
				} catch (IOException | RuntimeException | Error cleanup) {
					failure.addSuppressed(cleanup);
				}
				if (emptyCreated) {
					try {
						Files.deleteIfExists(empty);
					} catch (IOException | RuntimeException | Error cleanup) {
						failure.addSuppressed(cleanup);
					}
				}
				throw failure;
			}
		}

		@Override
		public void close() throws IOException {
			try {
				if (channel != null) channel.close();
			} catch (IOException | RuntimeException | Error failure) {
				try {
					remove();
				} catch (IOException | RuntimeException | Error cleanup) {
					failure.addSuppressed(cleanup);
				}
				throw failure;
			}
			remove();
		}

		private void remove() throws IOException {
			try {
				Files.deleteIfExists(file);
			} catch (IOException | RuntimeException | Error failure) {
				try {
					Files.deleteIfExists(directory);
				} catch (IOException | RuntimeException | Error cleanup) {
					failure.addSuppressed(cleanup);
				}
				throw failure;
			}
			Files.deleteIfExists(directory);
		}
	}

	private static final class OutputAttributes {
		// Refuse oversized metadata rather than dropping it or allocating without a bound.
		private static final int MAX_ATTRIBUTE_BYTES = 1024 * 1024;
		private static final int MAX_TOTAL_ATTRIBUTE_BYTES = 4 * MAX_ATTRIBUTE_BYTES;
		UserPrincipal owner;
		GroupPrincipal group;
		Set<PosixFilePermission> permissions;
		List<AclEntry> acl;
		DosFileAttributes dos;
		Map<String, byte[]> user;
		FileTime accessTime;

		static OutputAttributes read(Path file) throws IOException {
			BasicFileAttributes basic;
			try {
				basic = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
			} catch (NoSuchFileException absent) {
				return null;
			}
			if (!basic.isRegularFile()) {
				throw new IOException("Invalid ZIP output file");
			}
			// A writable parent must not turn a read-only file into a successful overwrite.
			try (FileChannel probe = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
				// Do not truncate or alter the original inode, including an outside hard-linked target.
			}
			OutputAttributes attributes = new OutputAttributes();
			attributes.accessTime = basic.lastAccessTime();
			FileOwnerAttributeView owner = attributeView(file, FileOwnerAttributeView.class);
			if (owner != null) {
				attributes.owner = owner.getOwner();
			}
			PosixFileAttributeView posix = attributeView(file, PosixFileAttributeView.class);
			if (posix != null) {
				PosixFileAttributes values = posix.readAttributes();
				attributes.owner = values.owner();
				attributes.group = values.group();
				attributes.permissions = EnumSet.noneOf(PosixFilePermission.class);
				attributes.permissions.addAll(values.permissions());
			}
			AclFileAttributeView acl = attributeView(file, AclFileAttributeView.class);
			if (acl != null) {
				attributes.owner = acl.getOwner();
				attributes.acl = new ArrayList<>(acl.getAcl());
			}
			DosFileAttributeView dos = attributeView(file, DosFileAttributeView.class);
			if (dos != null) {
				attributes.dos = dos.readAttributes();
			}
			UserDefinedFileAttributeView user = attributeView(file, UserDefinedFileAttributeView.class);
			if (user != null) {
				attributes.user = readUserAttributes(user);
			}
			return attributes;
		}

		private static Map<String, byte[]> readUserAttributes(UserDefinedFileAttributeView view) throws IOException {
			Map<String, byte[]> values = new LinkedHashMap<>();
			int total = 0;
			for (String name : view.list()) {
				int size = view.size(name);
				if (size < 0 || size > MAX_ATTRIBUTE_BYTES || size > MAX_TOTAL_ATTRIBUTE_BYTES - total) {
					throw new IOException("ZIP output user attributes exceed preservation bound");
				}
				total += size;
				ByteBuffer value = ByteBuffer.allocate(size);
				if (view.read(name, value) != size || value.position() != size) {
					throw new IOException("ZIP output user attribute changed");
				}
				values.put(name, value.array());
			}
			return values;
		}

		void apply(Path file) throws IOException {
			FileOwnerAttributeView ownerView = attributeView(file, FileOwnerAttributeView.class);
			if (owner != null) {
				if (ownerView == null) {
					throw new IOException("Cannot preserve ZIP output owner");
				}
				if (!owner.equals(ownerView.getOwner())) {
					ownerView.setOwner(owner);
				}
			}
			PosixFileAttributeView posix = attributeView(file, PosixFileAttributeView.class);
			if (permissions != null) {
				if (posix == null) {
					throw new IOException("Cannot preserve ZIP output POSIX attributes");
				}
				PosixFileAttributes values = posix.readAttributes();
				if (!group.equals(values.group())) {
					posix.setGroup(group);
				}
				if (!permissions.equals(values.permissions())) {
					posix.setPermissions(permissions);
				}
			}
			AclFileAttributeView aclView = attributeView(file, AclFileAttributeView.class);
			if (acl != null) {
				if (aclView == null) {
					throw new IOException("Cannot preserve ZIP output ACL");
				}
				if (!acl.equals(aclView.getAcl())) {
					aclView.setAcl(acl);
				}
			}
			DosFileAttributeView dosView = attributeView(file, DosFileAttributeView.class);
			if (dos != null) {
				if (dosView == null) {
					throw new IOException("Cannot preserve ZIP output DOS attributes");
				}
				DosFileAttributes values = dosView.readAttributes();
				if (dos.isArchive() != values.isArchive()) dosView.setArchive(dos.isArchive());
				if (dos.isHidden() != values.isHidden()) dosView.setHidden(dos.isHidden());
				if (dos.isSystem() != values.isSystem()) dosView.setSystem(dos.isSystem());
				if (dos.isReadOnly() != values.isReadOnly()) dosView.setReadOnly(dos.isReadOnly());
			}
			UserDefinedFileAttributeView userView = attributeView(file, UserDefinedFileAttributeView.class);
			if (user != null) {
				if (userView == null) {
					throw new IOException("Cannot preserve ZIP output user attributes");
				}
				for (String name : userView.list()) {
					if (!user.containsKey(name)) userView.delete(name);
				}
				for (Map.Entry<String, byte[]> value : user.entrySet()) {
					if (userView.write(value.getKey(), ByteBuffer.wrap(value.getValue())) != value.getValue().length) {
						throw new IOException("Cannot preserve ZIP output user attribute");
					}
				}
			}
			Files.getFileAttributeView(file, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
					.setTimes(null, accessTime, null);
			if ((owner != null && !owner.equals(ownerView.getOwner()))
					|| (permissions != null && (!group.equals(posix.readAttributes().group())
							|| !permissions.equals(posix.readAttributes().permissions())))
					|| (acl != null && !acl.equals(aclView.getAcl()))) {
				throw new IOException("ZIP output access attributes were not preserved");
			}
			if (dos != null) {
				DosFileAttributes values = dosView.readAttributes();
				if (dos.isArchive() != values.isArchive() || dos.isHidden() != values.isHidden()
						|| dos.isSystem() != values.isSystem() || dos.isReadOnly() != values.isReadOnly()) {
					throw new IOException("ZIP output DOS attributes were not preserved");
				}
			}
			if (user != null) {
				Map<String, byte[]> values = readUserAttributes(userView);
				if (!values.keySet().equals(user.keySet())) {
					throw new IOException("ZIP output user attributes were not preserved");
				}
				for (String name : user.keySet()) {
					if (!Arrays.equals(user.get(name), values.get(name))) {
						throw new IOException("ZIP output user attribute was not preserved");
					}
				}
			}
			if (!accessTime.equals(Files.readAttributes(file, BasicFileAttributes.class,
					LinkOption.NOFOLLOW_LINKS).lastAccessTime())) {
				throw new IOException("ZIP output access time was not preserved");
			}
		}
	}
	
	public static byte[] compressString(String text) throws IOException {
		ByteArrayOutputStream baos = new ByteArrayOutputStream();
        GZIPOutputStream gzipOS = new GZIPOutputStream(baos);
        gzipOS.write(text.getBytes("UTF-8"));
        gzipOS.close();
        return baos.toByteArray();
    }
    
    public static String decompressString(byte[] compressedData) throws IOException {
    	ByteArrayInputStream bais = new ByteArrayInputStream(compressedData);
        GZIPInputStream gzipIS = new GZIPInputStream(bais);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        
        byte[] buffer = new byte[1024];
        int bytesRead;
        while ((bytesRead = gzipIS.read(buffer)) != -1) {
            baos.write(buffer, 0, bytesRead);
        }
        gzipIS.close();
        return baos.toString("UTF-8");
    }
//
//	public static void main(String[] args) {
//
//		try {
//			long nTime = System.currentTimeMillis();
//			ZipOutputStream zipOutputStream;
//			zipOutputStream = new ZipOutputStream(new FileOutputStream(new File("d:/aa.zip")));
//
//			zip(new File("I:\\code\\DEMO\\CBD466CC-A18A-47EC-A018-A6E7E5AB191F\\trunk\\TEST11\\model"), zipOutputStream);
//			zipOutputStream.flush();
//			zipOutputStream.close();
//
//			nTime = System.currentTimeMillis() - nTime;
//			System.out.print(String.format("压缩文件耗时[%1$s]ms", nTime));
//
//			nTime = System.currentTimeMillis();
//			unzip(new File("d:/aa.zip"), new File("d:/aaaa"));
//			nTime = System.currentTimeMillis() - nTime;
//			System.out.print(String.format("解压文件耗时[%1$s]ms", nTime));
//		} catch (Exception e) {
//			// TODO Auto-generated catch block
//			e.printStackTrace();
//		}
//
//	}
}
