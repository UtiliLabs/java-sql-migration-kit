package io.utililabs.jsm.source;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;

/** Creates a fresh run directory, with owner permissions on file systems that support POSIX or ACLs. */
public final class LocalOutput {
    private LocalOutput() {}
    /** Return the existing parent of a new output tree, without probing
     * through a link or creating anything during a preflight check. */
    public static Path freshAncestor(Path requested) throws IOException {
        Path path=FileInput.checkedAbsolute(requested);
        Path current=path.getRoot();
        for (Path part:path) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
            current=current.resolve(part);
            BasicFileAttributes attributes;
            try { attributes=Files.readAttributes(current,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS); }
            catch (NoSuchFileException missing) { return current.getParent(); }
            if (!attributes.isDirectory() || attributes.isSymbolicLink() || attributes.isOther())
                throw new IOException("OUTPUT_LINK_OR_DIRECTORY_CONFLICT");
        }
        throw new FileAlreadyExistsException(path.toString());
    }

    /** Check the lower bound on a validated local store. A concurrent writer
     * or quota may still cause a subsequent write or sync to fail. */
    public static void requireSpace(Path directory,long bytes) throws IOException {
        if (bytes<0) throw new IOException("WRITE_SIZE_INVALID");
        if (bytes==0) return;
        FileStore store=Files.getFileStore(directory);
        if (store.isReadOnly()) throw new IOException("WRITE_STORE_READ_ONLY");
        if (store.getUsableSpace()<bytes) throw new IOException("WRITE_SPACE_INSUFFICIENT");
    }

    public static Path createDirectory(Path requested) throws IOException {
        Path path=FileInput.checkedAbsolute(requested);
        if (path.getParent()==null) throw new IllegalArgumentException("Choose a new output directory");
        Path current=path.getRoot();
        for (Path part:path) {
            current=current.resolve(part);
            if (Files.exists(current,LinkOption.NOFOLLOW_LINKS)) {
                if (current.equals(path)) throw new FileAlreadyExistsException(current.toString());
                if (!Files.isDirectory(current,LinkOption.NOFOLLOW_LINKS) || !current.toRealPath().equals(current))
                    throw new IOException("OUTPUT_LINK_OR_DIRECTORY_CONFLICT");
                continue;
            }
            try {
                Files.createDirectory(current,privateAttributes(current.getParent(),true));
            } catch (FileAlreadyExistsException concurrent) {
                if (current.equals(path) || !Files.isDirectory(current,LinkOption.NOFOLLOW_LINKS)) throw concurrent;
            }
            if (!current.toRealPath().equals(current)) throw new IOException("OUTPUT_LINK_OR_DIRECTORY_CONFLICT");
        }
        requirePrivateDirectory(path);
        return path;
    }

    /** Verify the effective output directory before placing sensitive data in it. */
    public static void requirePrivateDirectory(Path directory) throws IOException {
        requirePrivate(directory,true);
    }

    public static void requirePrivateFile(Path file) throws IOException {
        requirePrivate(file,false);
    }

    private static void requirePrivate(Path entryPath,boolean directory) throws IOException {
        Path path=FileInput.checkedAbsolute(entryPath);
        if (!path.equals(path.toRealPath())) throw new IOException("OUTPUT_LINK_OR_DIRECTORY_CONFLICT");
        BasicFileAttributes before=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if ((directory?!before.isDirectory():!before.isRegularFile()) || before.isOther() || before.isSymbolicLink())
            throw new IOException("OUTPUT_LINK_OR_DIRECTORY_CONFLICT");
        String invalid="PRIVATE_OUTPUT_PERMISSIONS_UNAVAILABLE";
        PosixFileAttributeView posix=Files.getFileAttributeView(path,PosixFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
        if (posix!=null) {
            PosixFileAttributes attributes=posix.readAttributes();
            if (!directory && !attributes.owner().equals(Files.getOwner(path.getParent(),LinkOption.NOFOLLOW_LINKS)))
                throw new IOException(invalid);
            for (PosixFilePermission permission:attributes.permissions())
                if (!permission.name().startsWith("OWNER_")) throw new IOException(invalid);
        } else {
            AclFileAttributeView acl=Files.getFileAttributeView(path,AclFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
            if (acl==null) throw new IOException(invalid);
            // Windows may assign a group as owner even when the DACL grants
            // access only to the account that requested the directory.
            UserPrincipal account=outputAccount(path);
            boolean privateInheritance=false,privateAccess=false;
            for (AclEntry entry:acl.getAcl()) {
                if (entry.type()!=AclEntryType.ALLOW) continue;
                if (!account.equals(entry.principal())) throw new IOException(invalid);
                Set<AclEntryFlag> flags=entry.flags();
                if (!flags.contains(AclEntryFlag.INHERIT_ONLY) && entry.permissions().contains(AclEntryPermission.READ_DATA))
                    privateAccess=true;
                if (flags.contains(AclEntryFlag.FILE_INHERIT) && flags.contains(AclEntryFlag.DIRECTORY_INHERIT) &&
                        !flags.contains(AclEntryFlag.NO_PROPAGATE_INHERIT) && !flags.contains(AclEntryFlag.INHERIT_ONLY))
                    privateInheritance=true;
            }
            if (!privateAccess || directory && !privateInheritance) throw new IOException(invalid);
        }
        BasicFileAttributes after=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if ((directory?!after.isDirectory():!after.isRegularFile()) || after.isOther() || after.isSymbolicLink() ||
                !Objects.equals(before.fileKey(),after.fileKey()) || !before.creationTime().equals(after.creationTime()))
            throw new IOException("OUTPUT_LINK_OR_DIRECTORY_CONFLICT");
    }

    private static UserPrincipal outputAccount(Path path) throws IOException {
        String name=System.getProperty("user.name");
        if (name==null || name.trim().isEmpty()) throw new IOException("PRIVATE_OUTPUT_PERMISSIONS_UNAVAILABLE");
        return path.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(name);
    }

    /** Create an owner-only file without a wider permission window before the first write. */
    public static java.nio.channels.FileChannel createFile(Path requested) throws IOException {
        Path path=FileInput.checkedAbsolute(requested);
        Path parent=path.getParent();
        if (parent==null || !parent.equals(parent.toRealPath())) throw new IOException("PRIVATE_OUTPUT_PERMISSIONS_UNAVAILABLE");
        Set<OpenOption> options=new HashSet<>(Arrays.asList(StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS));
        return java.nio.channels.FileChannel.open(path,options,privateAttributes(parent,false));
    }

    private static FileAttribute<?>[] privateAttributes(Path parent,boolean directory) throws IOException {
        FileStore store=Files.getFileStore(parent);
        if (store.supportsFileAttributeView(PosixFileAttributeView.class)) {
            return new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(directory?"rwx------":"rw-------"))};
        }
        if (store.supportsFileAttributeView(AclFileAttributeView.class)) {
            UserPrincipal account=outputAccount(parent);
            AclEntry.Builder entry=AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(account)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class));
            if (directory) entry.setFlags(AclEntryFlag.FILE_INHERIT,AclEntryFlag.DIRECTORY_INHERIT);
            AclEntry allow=entry.build();
            FileAttribute<List<AclEntry>> acl=new FileAttribute<List<AclEntry>>() {
                public String name() { return "acl:acl"; }
                public List<AclEntry> value() { return Collections.singletonList(allow); }
            };
            return new FileAttribute<?>[]{acl};
        }
        throw new IOException("PRIVATE_OUTPUT_PERMISSIONS_UNAVAILABLE");
    }
}
