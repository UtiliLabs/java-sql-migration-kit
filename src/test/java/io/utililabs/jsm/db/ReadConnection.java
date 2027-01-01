package io.utililabs.jsm.db;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.jar.*;

final class ReadConnection implements AutoCloseable {
    final Connection db;
    private final DriverLoader loader;
    private ReadConnection(Connection db,DriverLoader loader) { this.db=db; this.loader=loader; }

    static ReadConnection open(ConnectionSettings settings) throws IOException {
        if (settings.drivers.isEmpty()) throw new IllegalArgumentException("Set verify.driver-jars to a local JDBC driver");
        Set<Path> declared=new LinkedHashSet<>();
        for (Path driver:settings.drivers) {
            if (!Files.isRegularFile(driver,LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Local JDBC driver not found");
            declared.add(driver.toRealPath());
        }
        List<URL> urls=new ArrayList<>();
        for (Path file:declared) {
            try (JarFile jar=new JarFile(file.toFile())) {
                Manifest manifest=jar.getManifest();
                String path=manifest==null?null:manifest.getMainAttributes().getValue("Class-Path");
                if (path!=null) for (String item:path.trim().split("\\s+")) {
                    if (item.isEmpty()) continue;
                    URI ref=file.toUri().resolve(item);
                    if (!"file".equals(ref.getScheme()) || ref.getAuthority()!=null ||
                            !declared.contains(Paths.get(ref).toRealPath()))
                        throw new IllegalArgumentException("Driver manifest references an undeclared JAR");
                }
            }
            urls.add(file.toUri().toURL());
        }
        String url=settings.url();
        Properties props=settings.credentials();
        try (Pending pending=new Pending()) {
            DriverLoader loader=pending.first(new DriverLoader(urls.toArray(new URL[0])));
            try {
                Class<? extends Driver> clazz=Class.forName(settings.driverClass(),false,loader).asSubclass(Driver.class);
                if (clazz.getClassLoader()!=loader) throw new IllegalArgumentException("Use the declared local JDBC driver");
                Driver driver=clazz.getDeclaredConstructor().newInstance();
                Connection db=pending.second(driver.connect(url,props));
                if (db==null) throw new IOException("JDBC_DRIVER_DIALECT_MISMATCH");
                db.setReadOnly(true);
                ReadConnection result=new ReadConnection(db,loader);
                pending.release();
                return result;
            } catch (SQLException ex) {
                throw failure(ex,"JDBC_CONNECTION_FAILED");
            } catch (ReflectiveOperationException | ClassCastException | LinkageError ex) {
                throw new IOException("JDBC_CONNECTION_FAILED");
            }
        } finally { props.clear(); }
    }

    /** Transfer a resource pair only after both resources and their contracts are ready. */
    static final class Pending implements Closeable {
        private AutoCloseable first,second;
        <T extends AutoCloseable> T first(T item) { first=item; return item; }
        <T extends AutoCloseable> T second(T item) { second=item; return item; }
        void release() { first=null; second=null; }

        @Override public void close() throws IOException {
            try (AutoCloseable a=first; AutoCloseable b=second) {
                // Both close attempts run even when the second resource fails.
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new IOException("JDBC_CLOSE_FAILED");
            }
        }
    }

    static IOException failure(SQLException error,String fallback) {
        String state=error.getSQLState();
        if (error instanceof SQLTimeoutException || "HYT00".equals(state) || "HYT01".equals(state))
            return new IOException("JDBC_TIMEOUT");
        if (error instanceof SQLInvalidAuthorizationSpecException || state!=null && state.startsWith("28"))
            return new IOException("JDBC_AUTHORIZATION_FAILED");
        if ("42501".equals(state)) return new IOException("JDBC_PERMISSION_DENIED");
        if (state!=null && state.startsWith("08")) return new IOException("JDBC_CONNECTION_FAILED");
        return new IOException(fallback);
    }

    public void close() throws IOException {
        try (java.io.Closeable resources=loader; Connection connection=db) {
            // Closing the driver must not prevent class loader cleanup.
        } catch (SQLException | IOException failure) { throw new IOException("JDBC_CLOSE_FAILED"); }
    }
}
