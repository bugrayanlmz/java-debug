package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** The JVM replaces an exception that leaves a class initializer, so its way cannot be predicted. */
public class UncaughtInitializerExceptionExample {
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
            System.out.println(Settings.value);
        }
    }

    static class Settings {
        static int value = initialize();

        static int initialize() {
            throw new IllegalStateException("invalid");
        }
    }
}
