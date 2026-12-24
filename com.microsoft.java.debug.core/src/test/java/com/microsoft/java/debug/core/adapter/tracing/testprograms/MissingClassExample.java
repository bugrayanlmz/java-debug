package com.microsoft.java.debug.core.adapter.tracing.testprograms;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;

/**
 * Nobody catches the ClassNotFoundException of a missing class. But the JVM replaces it by a NoClassDefFoundError,
 * which is caught, so the program goes on.
 */
public class MissingClassExample {
    public static void main(String[] args) throws Exception {
        // A class path that contains Task but not Missing. The newer java.nio.file.Files is not used here, because it
        // throws and catches exceptions in native methods and class initializers, which would end the recording earlier.
        File directory = new File(System.getProperty("java.io.tmpdir"), "missing-class-" + System.nanoTime());
        String task = Task.class.getName();
        File file = new File(directory, task.replace('.', '/') + ".class");
        file.getParentFile().mkdirs();
        try (InputStream content = MissingClassExample.class.getResourceAsStream("MissingClassExample$Task.class");
                OutputStream copy = new FileOutputStream(file)) {
            content.transferTo(copy);
        }
        deleteOnExit(file, directory);
        ClassLoader loader = new URLClassLoader(new URL[] {directory.toURI().toURL()}, ClassLoader.getPlatformClassLoader());
        ((Runnable) loader.loadClass(task).getDeclaredConstructor().newInstance()).run();
        done();
    }

    static void done() {
    }

    /** The JVM deletes the files in the reverse order, so the directories have to come first here. */
    static void deleteOnExit(File file, File directory) {
        if (!file.equals(directory)) {
            deleteOnExit(file.getParentFile(), directory);
        }
        file.deleteOnExit();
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
