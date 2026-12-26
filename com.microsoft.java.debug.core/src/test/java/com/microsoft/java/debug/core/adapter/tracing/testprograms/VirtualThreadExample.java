package com.microsoft.java.debug.core.adapter.tracing.testprograms;

import java.util.concurrent.CyclicBarrier;

/**
 * A platform thread and a virtual thread run the same methods at the same time. Afterwards an exception that the
 * program does not catch ends the virtual thread. Needs Java 21.
 */
public class VirtualThreadExample {
    private static final CyclicBarrier BOTH_THREADS = new CyclicBarrier(2);

    public static void main(String[] args) throws Exception {
        // By reflection, because the tests are compiled for an older Java version.
        Thread virtualThread = (Thread) Thread.class.getMethod("startVirtualThread", Runnable.class)
                .invoke(null, new Task(true));
        new Task(false).run();
        virtualThread.join();
        done();
    }

    static void done() {
    }

    static class Task implements Runnable {
        private final boolean crashes;

        Task(boolean crashes) {
            this.crashes = crashes;
        }

        @Override
        public void run() {
            process();
            try {
                validate();
            } catch (IllegalStateException e) {
                recover();
            }
            if (crashes) {
                crash();
            }
        }

        void process() {
            waitForOtherThread();
            calculate();
            waitForOtherThread();
        }

        void calculate() {
        }

        void validate() {
            waitForOtherThread();
            throw new IllegalStateException("invalid");
        }

        void recover() {
            waitForOtherThread();
        }

        void crash() {
            throw new IllegalStateException("crash");
        }

        /** Makes sure that the calls of the two threads overlap. */
        void waitForOtherThread() {
            try {
                BOTH_THREADS.await();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }
}
