package io.utililabs.jsm.source;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import java.io.*;
import java.security.*;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;

public final class FileInput {
    public static final int MAX_BYTES = 16 * 1024 * 1024;
    private FileInput() {}

    /** Reject explicit network roots before even a file attribute probe. */
    public static boolean local(Path path) {
        if (path==null || path.getFileSystem()!=FileSystems.getDefault()) return false;
        Path root=path.toAbsolutePath().getRoot();
        return root!=null && (File.separatorChar!='\\' || !root.toString().startsWith("\\\\"));
    }

    public static Path requireLocal(Path path) {
        if (!local(path)) throw new InvalidInput("LOCAL_PATH_REQUIRED");
        return path;
    }

    /** Validate the part discarded by normalization before resolving an
     * auxiliary input or write destination. The surviving path still needs
     * its normal identity checks immediately before access. */
    public static Path checkedAbsolute(Path supplied) throws IOException {
        Path original=requireLocal(supplied).toAbsolutePath();
        Path normalized=original.normalize();
        if (!original.equals(normalized)) {
            for (int i=original.getNameCount()-1;i>=0;i--) {
                if (!"..".equals(original.getName(i).toString())) continue;
                Path prefix=original.getRoot().resolve(original.subpath(0,i+1));
                if (linkedParent(prefix)) throw new IOException("SOURCE_LINK");
                break;
            }
        }
        return normalized;
    }

    /** Check components before resolving a user-supplied path through the filesystem. */
    public static boolean linkedParent(Path absolute) throws IOException {
        if (!local(absolute) || !absolute.isAbsolute()) throw new IOException("LOCAL_PATH_REQUIRED");
        Path parent=absolute.getRoot();
        for (int i=0;i<absolute.getNameCount()-1;i++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
            parent=parent.resolve(absolute.getName(i));
            BasicFileAttributes attrs=Files.readAttributes(parent,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() || attrs.isSymbolicLink() || attrs.isOther()) return true;
        }
        return false;
    }

    // Providers exposing unix:nlink can detect aliases outside the discovery
    // scope without enumerating neighbours. Absence of this view is never
    // positive evidence for a write.
    public static boolean hasOtherLinks(Path file,boolean requireProof) throws IOException {
        if (!file.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            if (requireProof) throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
            return false;
        }
        try {
            Object count=Files.getAttribute(file,"unix:nlink",LinkOption.NOFOLLOW_LINKS);
            if (!(count instanceof Number) || ((Number)count).longValue()<1)
                throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
            return ((Number)count).longValue()>1;
        } catch (UnsupportedOperationException | IllegalArgumentException unavailable) {
            throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED",unavailable);
        }
    }

    /** Auxiliary inputs are subject to the same size, identity and link checks as source files. */
    public static byte[] readLocal(Path supplied,int limit) throws IOException {
        Path path=checkedAbsolute(supplied);
        if (linkedParent(path)) throw new IOException("SOURCE_LINK");
        BasicFileAttributes before=identity(path);
        if (hasOtherLinks(path,false)) throw new IOException("SOURCE_LINK");
        byte[] bytes;
        try (InputStream input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            bytes=readExact(input,limit,before.size(),()->false);
        }
        if (linkedParent(path) || hasOtherLinks(path,false)) throw new IOException("SOURCE_LINK");
        checkIdentity(before,identity(path));
        return bytes;
    }

    public static BasicFileAttributes identity(Path path) throws IOException {
        if (!local(path)) throw new IOException("LOCAL_PATH_REQUIRED");
        BasicFileAttributes attributes=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink() || attributes.isOther() || !path.equals(path.toRealPath()))
            throw new IOException("SOURCE_LINK");
        if (!attributes.isRegularFile()) throw new IOException("SOURCE_IDENTITY_UNAVAILABLE");
        return attributes;
    }

    /** Only for an exclusively created output across our own write.
     * Older Unix providers use mtime for both timestamps when birth time
     * is unavailable. Require the same file key even on that fallback.
     * Read-only snapshots still use the full checkIdentity comparison.
     */
    public static boolean sameWrittenFile(BasicFileAttributes created,BasicFileAttributes current) {
        if (created==null || current==null || !created.isRegularFile() || !current.isRegularFile() ||
                !Objects.equals(created.fileKey(),current.fileKey())) return false;
        return created.creationTime().equals(current.creationTime()) ||
                created.fileKey()!=null && java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("unix") &&
                created.creationTime().equals(created.lastModifiedTime()) &&
                current.creationTime().equals(current.lastModifiedTime());
    }

    public static void checkIdentity(BasicFileAttributes expected,BasicFileAttributes observed) throws IOException {
        if (expected==null || observed==null || !expected.isRegularFile() || !observed.isRegularFile() ||
                !Objects.equals(expected.fileKey(),observed.fileKey()) ||
                !expected.creationTime().equals(observed.creationTime()) ||
                !expected.lastModifiedTime().equals(observed.lastModifiedTime()) || expected.size()!=observed.size())
            throw new IOException("SOURCE_CHANGED");
    }

    /** Match a known I/O diagnostic without interpreting a provider's path or reason as a code. */
    public static boolean hasCode(Exception cause,String expected) {
        return cause!=null && cause.getClass()==IOException.class && expected!=null && expected.equals(cause.getMessage());
    }

    public static String readFailure(Exception cause) {
        // SourceScope reports a missing user-supplied root separately. After
        // discovery, a vanished entry or parent is a stale inventory.
        if (cause instanceof java.nio.file.NoSuchFileException || cause instanceof java.nio.file.NotDirectoryException)
            return "SOURCE_CHANGED";
        if (cause instanceof java.nio.file.FileSystemLoopException) return "SOURCE_LINK";
        if (cause instanceof java.nio.file.AccessDeniedException || cause instanceof SecurityException)
            return "SOURCE_READ_DENIED";
        // Only propagate internal codes. Provider messages can contain paths
        // or user data and must not be used as diagnostic codes.
        if (cause!=null && cause.getClass()==IOException.class) {
            String code=cause.getMessage();
            if ("SOURCE_CHANGED".equals(code) || "SOURCE_LINK".equals(code) ||
                    "FILE_SIZE_LIMIT".equals(code) || "INPUT_MEMORY_LIMIT".equals(code) ||
                    "SOURCE_ATTRIBUTES_UNCONFIRMED".equals(code) ||
                    "SOURCE_IDENTITY_UNAVAILABLE".equals(code) || "FILE_READ_INVALID_COUNT".equals(code)) return code;
        }
        return "READ_FAILED";
    }

    public static byte[] read(InputStream input) throws IOException {
        return read(input,MAX_BYTES);
    }

    public static byte[] read(InputStream input,int limit) throws IOException {
        return read(input,limit,()->false);
    }

    // A materialized input also needs room for decoding, the parser view,
    // coordinates and the candidate. Streaming hash checks need no such copy.
    private static final long BUFFER_BUDGET=Runtime.getRuntime().maxMemory()/8L;
    static int bufferCapacity() { return (int)Math.min(BUFFER_BUDGET,Integer.MAX_VALUE-8L); }

    public static boolean fitsBuffer(long bytes) {
        return bytes>=0 && bytes<=bufferCapacity();
    }

    public static byte[] read(InputStream input,int limit,java.util.function.BooleanSupplier cancelled) throws IOException {
        ByteArrayOutputStream result=new ByteArrayOutputStream();
        transfer(input,limit,cancelled,(chunk,offset,length)->{
            if (!fitsBuffer((long)result.size()+length)) throw new IOException("INPUT_MEMORY_LIMIT");
            result.write(chunk,offset,length);
        });
        return result.toByteArray();
    }

    /** Read an inventoried file into one allocation. Never grow the snapshot on a concurrent append. */
    public static byte[] readExact(InputStream input,int limit,long expected,java.util.function.BooleanSupplier cancelled)
            throws IOException {
        if (input==null || limit<0 || cancelled==null || expected<0)
            throw new InvalidInput("FILE_INPUT_REQUIRED");
        if (expected>limit || expected>Integer.MAX_VALUE-8L) throw new IOException("FILE_SIZE_LIMIT");
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new InterruptedIOException("CANCELLED");
        if (!fitsBuffer(expected)) throw new IOException("INPUT_MEMORY_LIMIT");
        java.nio.ByteBuffer result=java.nio.ByteBuffer.allocate((int)expected);
        transfer(input,limit,cancelled,(bytes,offset,length)->{
            if (length>result.remaining()) throw new IOException("SOURCE_CHANGED");
            result.put(bytes,offset,length);
        });
        if (result.hasRemaining()) throw new IOException("SOURCE_CHANGED");
        return result.array();
    }

    private interface Chunk { void accept(byte[] bytes,int offset,int length) throws IOException; }

    private static int transfer(InputStream input,int limit,java.util.function.BooleanSupplier cancelled,Chunk sink)
            throws IOException {
        if (input==null || limit<0 || cancelled==null) throw new InvalidInput("FILE_INPUT_REQUIRED");
        int size=0;
        byte[] buffer = new byte[8192];
        while (true) {
            if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
                throw new java.io.InterruptedIOException("CANCELLED");
            int n=input.read(buffer);
            if (n==-1) break;
            if (n<1 || n>buffer.length) throw new IOException("FILE_READ_INVALID_COUNT");
            if (n > limit-size) throw new IOException("FILE_SIZE_LIMIT");
            sink.accept(buffer,0,n);
            size+=n;
        }
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new java.io.InterruptedIOException("CANCELLED");
        return size;
    }

    public static String hash(InputStream input,int limit,long expected,java.util.function.BooleanSupplier cancelled)
            throws IOException {
        MessageDigest digest=ContentHash.sha256();
        if (transfer(input,limit,cancelled,digest::update)!=expected) throw new IOException("SOURCE_CHANGED");
        return ContentHash.hex(digest.digest());
    }

    public static String hash(byte[] bytes) { return ContentHash.hash(bytes); }

    public static String hashUtf8(java.util.function.Consumer<Writer> emit) {
        return ContentHash.hashUtf8(emit);
    }

    @FunctionalInterface
    public interface CheckedEmitter<E extends Exception> {
        void emit(Writer destination) throws E,IOException;
    }

    public static <E extends Exception> String hashUtf8Checked(CheckedEmitter<E> emit) throws E {
        return ContentHash.hashUtf8Checked(emit::emit);
    }
}
