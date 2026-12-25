package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/**
 * The JVM replaces the exception of a class initializer by an ExceptionInInitializerError. So process() does not catch
 * it, although it has a matching catch block for the first exception.
 */
public class ClassInitializationExample {
    public static void main(String[] args) throws InterruptedException {
        Thread worker = new Thread(new Worker());
        worker.start();
        worker.join();
        done();
    }

    static void done() {
    }

    static class Worker implements Runnable {
        @Override
        public void run() {
            try {
                process();
            } catch (ExceptionInInitializerError e) {
                recover();
            }
        }

        static void process() {
            try {
                System.out.println(Configuration.value);
            } catch (IllegalStateException e) {
                neverCalled();
            }
        }

        static void recover() {
        }

        static void neverCalled() {
        }
    }

    static class Configuration {
        static int value = initialize();

        static int initialize() {
            throw new IllegalStateException("invalid");
        }
    }
}
