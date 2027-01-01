package io.utililabs.jsm;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** Resolve the shipped descriptors on the selected runtime without initializing application classes. */
public final class DistributionLinkage {
    private DistributionLinkage() {}

    public static void main(String[] args) throws IOException, ClassNotFoundException {
        if (args.length!=1) throw new IllegalArgumentException("Expected one distribution JAR");
        Path path=Paths.get(args[0]).toRealPath();
        URL location=path.toUri().toURL();
        // The parent supplies only platform classes. No build, test, driver or
        // application dependency can satisfy a missing reference in the JAR.
        int product=0,libraries=0;
        try (JarFile archive=new JarFile(path.toFile());
             URLClassLoader isolated=new URLClassLoader(new URL[]{location},ClassLoader.getSystemClassLoader().getParent())) {
            Enumeration<JarEntry> entries=archive.entries();
            while (entries.hasMoreElements()) {
                String name=entries.nextElement().getName();
                if (!name.endsWith(".class")) continue;
                String binary=name.substring(0,name.length()-6).replace('/','.');
                try {
                    Class<?> type=Class.forName(binary,false,isolated);
                    if (type.getClassLoader()!=isolated) throw new IllegalStateException("Class shadowed by runtime: "+binary);
                    type.getDeclaredFields();
                    type.getDeclaredConstructors();
                    type.getDeclaredMethods();
                    if (binary.startsWith("io.utililabs.jsm.")) product++;
                    else libraries++;
                } catch (LinkageError broken) {
                    throw new IllegalStateException("Unresolved distribution class: "+binary,broken);
                }
            }
        }
        if (product==0 || libraries==0) throw new IllegalStateException("Incomplete standalone JAR");
        System.out.println("Linked product classes="+product+", dependency classes="+libraries);
    }
}
