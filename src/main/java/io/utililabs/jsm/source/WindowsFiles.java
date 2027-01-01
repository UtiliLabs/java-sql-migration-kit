package io.utililabs.jsm.source;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;

/** Windows NIO has no SecureDirectoryStream. Pin each ancestor against rename/delete. */
public final class WindowsFiles implements Closeable {
    private interface Kernel extends StdCallLibrary {
        int GetDriveTypeW(WString root);
        Pointer CreateFileW(WString name,int access,int share,Pointer security,int disposition,int flags,Pointer template);
        boolean GetFileInformationByHandle(Pointer handle,Pointer info);
        boolean MoveFileExW(WString from,WString to,int flags);
        boolean CloseHandle(Pointer handle);
    }

    private static final class Binding {
        static final Kernel API=Native.load("kernel32",Kernel.class);
    }

    private static Kernel kernel() throws IOException {
        try { return Binding.API; }
        catch (LinkageError | SecurityException unavailable) {
            throw new IOException("ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE",unavailable);
        }
    }

    public static boolean supports(Path directory) throws IOException {
        return File.separatorChar=='\\' && directory.getFileSystem()==FileSystems.getDefault()
                && directory.isAbsolute() && !directory.toString().startsWith("\\\\")
                && kernel().GetDriveTypeW(new WString(directory.getRoot().toString()))==3
                && "NTFS".equalsIgnoreCase(Files.getFileStore(directory).type());
    }

    private final Map<Path,Pointer> held=new LinkedHashMap<>();
    public void pin(Path directory) throws IOException {
        Path path=directory.getRoot();
        for (Path child:directory) {
            path=path.resolve(child);
            if (held.containsKey(path)) continue;
            Pointer handle=open(path,3); // FILE_SHARE_READ | FILE_SHARE_WRITE, deny delete
            held.put(path,handle);
            inspect(handle,true);
        }
    }

    public void close() throws IOException {
        boolean ok=true;
        for (Pointer handle:held.values()) ok &= kernel().CloseHandle(handle);
        held.clear();
        if (!ok) throw new IOException("SOURCE_LOCKED");
    }

    private static WString name(Path path) throws IOException {
        if (!path.isAbsolute() || !path.equals(path.normalize()) || path.toString().startsWith("\\\\"))
            throw new IOException("SOURCE_SCOPE_CHANGED");
        return new WString("\\\\?\\"+path);
    }

    private static Pointer open(Path path,int share) throws IOException {
        // OPEN_EXISTING, FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS
        Pointer handle=kernel().CreateFileW(name(path),0,share,null,3,0x02200000,null);
        if (handle==null || Pointer.nativeValue(handle)==Pointer.nativeValue(Pointer.createConstant(-1)))
            throw new IOException("SOURCE_IDENTITY_UNAVAILABLE");
        return handle;
    }

    private static String inspect(Pointer handle,boolean directory) throws IOException {
        // BY_HANDLE_FILE_INFORMATION contains only DWORDs and FILETIMEs on both ABIs.
        try (Memory info=new Memory(52)) {
            if (!kernel().GetFileInformationByHandle(handle,info))
                throw new IOException("SOURCE_IDENTITY_UNAVAILABLE");
            int flags=info.getInt(0);
            if ((flags&0x400)!=0 || directory!=((flags&16)!=0)) throw new IOException("SOURCE_SCOPE_CHANGED");
            if (!directory && info.getInt(40)!=1) throw new IOException("SOURCE_LINK_COUNT_CONFLICT");
            if (!directory && (flags&~0xa0)!=0) throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
            return info.getInt(28)+":"+info.getInt(44)+":"+info.getInt(48);
        }
    }

    public static String key(Path path) throws IOException {
        Pointer handle=open(path,7);
        try { return inspect(handle,false); }
        finally { kernel().CloseHandle(handle); }
    }

    public static String permissions(Path path) throws IOException {
        AclFileAttributeView acl=Files.getFileAttributeView(path,AclFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
        UserDefinedFileAttributeView streams=Files.getFileAttributeView(path,UserDefinedFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
        if (acl==null || streams==null || !streams.list().isEmpty()) throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
        StringBuilder text=new StringBuilder(acl.getOwner().getName());
        for (AclEntry entry:acl.getAcl()) text.append('\n').append(entry);
        return FileInput.hash(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    public static void publish(Path from,Path to) throws IOException {
        // Same directory, REPLACE_EXISTING | WRITE_THROUGH. Never allow a copy fallback.
        if (!from.getParent().equals(to.getParent()) || !kernel().MoveFileExW(name(from),name(to),9))
            throw new IOException("ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE");
    }
}
