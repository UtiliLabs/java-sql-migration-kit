package io.utililabs.jsm.db;

import java.io.*;
import java.net.*;
import io.utililabs.jsm.source.FileInput;

final class DriverLoader extends URLClassLoader {
    DriverLoader(URL[] urls) { super(urls,JdbcMetadata.class.getClassLoader()); }

    @Override public void close() throws IOException {
        try (InputStream in=JdbcMetadata.class.getResourceAsStream("DriverCleanup.class")) {
            if (in==null) throw new IOException("DRIVER_CLEANUP_RESOURCE");
            byte[] code=FileInput.read(in);
            Class<?> cleaner=defineClass(DriverCleanup.class.getName(),code,0,code.length);
            cleaner.getMethod("run").invoke(null);
        } catch (ReflectiveOperationException ex) {
            throw new IOException("JDBC_DRIVER_CLEANUP_FAILED");
        } finally { super.close(); }
    }
}
