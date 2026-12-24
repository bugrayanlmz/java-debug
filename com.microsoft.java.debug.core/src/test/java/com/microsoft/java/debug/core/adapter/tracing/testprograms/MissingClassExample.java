package com.microsoft.java.debug.core.adapter.tracing.testprograms;

import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Nobody catches the ClassNotFoundException of a missing class. But the JVM replaces it by a NoClassDefFoundError,
 * which is caught, so the program goes on.
 */
public class MissingClassExample {
    public static void main(String[] args) throws Exception {
        // A class path that contains Task but not Missing.
        Path directory = Files.createTempDirectory("missing-class");
        String task = Task.class.getName();
        Path file = directory.resolve(task.replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        try (InputStream content = MissingClassExample.class.getResourceAsStream("MissingClassExample$Task.class")) {
            Files.copy(content, file);
        }
        file.toFile().deleteOnExit();
        ClassLoader loader = new URLClassLoader(new URL[] {directory.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
        ((Runnable) loader.loadClass(task).getDeclaredConstructor().newInstance()).run();
        done();
    }

    static void done() {
    }

    public static class Task implements Runnable {
        @Override
        public void run() {
            try {
                Missing.call();
            } catch (NoClassDefFoundError e) {
                recover();
            }
        }

        void recover() {
        }
    }

    static class Missing {
        static void call() {
        }
    }
}
