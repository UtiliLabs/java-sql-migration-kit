package io.utililabs.jsm.source;

import java.io.*;
import java.security.*;

/** Content fingerprints shared by in-memory contracts and source streams. */
public final class ContentHash {
    private ContentHash() {}

    public static String hash(byte[] bytes) {
        if (bytes==null) throw new IllegalArgumentException("FILE_INPUT_REQUIRED");
        return hex(sha256().digest(bytes));
    }

    /** Hash a UTF-8 character stream without retaining its serialized form. */
    public static String hashUtf8(java.util.function.Consumer<Writer> emit) {
        return hashUtf8Checked(emit::accept);
    }

    @FunctionalInterface
    interface CheckedEmitter<E extends Exception> {
        void emit(Writer destination) throws E,IOException;
    }

    static <E extends Exception> String hashUtf8Checked(CheckedEmitter<E> emit) throws E {
        MessageDigest digest=sha256();
        OutputStream sink=new OutputStream() {
            @Override public void write(int b) { digest.update((byte)b); }
            @Override public void write(byte[] data,int start,int length) { digest.update(data,start,length); }
        };
        try (Writer output=new BufferedWriter(new OutputStreamWriter(sink,java.nio.charset.StandardCharsets.UTF_8))) {
            emit.emit(output);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        return hex(digest.digest());
    }

    public static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    public static String hex(byte[] digest) {
        StringBuilder hex=new StringBuilder(64);
        for (byte value:digest) {
            hex.append(Character.forDigit((value >>> 4) & 15,16));
            hex.append(Character.forDigit(value & 15,16));
        }
        return hex.toString();
    }
}
