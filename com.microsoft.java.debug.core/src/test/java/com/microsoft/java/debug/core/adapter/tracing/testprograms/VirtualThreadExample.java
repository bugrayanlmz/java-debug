package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** An exception in a virtual thread. Needs Java 21. */
public class VirtualThreadExample {
    public static void main(String[] args) throws Exception {
        // By reflection, because the tests are compiled for an older Java version.
        Thread thread = (Thread) Thread.class.getMethod("startVirtualThread", Runnable.class).invoke(null, new Task());
        thread.join();
        done();
    }

    static void done() {
    }

    static class Task implements Runnable {
        @Override
        public void run() {
            try {
                validate();
            } catch (IllegalStateException e) {
                recover();
            }
        }

        void validate() {
            throw new IllegalStateException("invalid");
        }

        void recover() {
        }
    }
}
