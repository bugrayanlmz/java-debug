package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** An exception ends a thread that has an UncaughtExceptionHandler. The other thread goes on. */
public class UncaughtExceptionExample {
    public static void main(String[] args) throws InterruptedException {
        Thread worker = new Thread(new Worker());
        worker.setUncaughtExceptionHandler(new Handler());
        worker.start();
        worker.join();
        done();
    }

    static void done() {
    }

    static class Worker implements Runnable {
        @Override
        public void run() {
            prepare();
            process();
        }

        void prepare() {
        }

        void process() {
            validate();
        }

        void validate() {
            throw new IllegalStateException("invalid");
        }
    }

    static class Handler implements Thread.UncaughtExceptionHandler {
        @Override
        public void uncaughtException(Thread thread, Throwable exception) {
            report();
            report();
            retry();
            cleanUp();
        }

        void report() {
            format();
        }

        void format() {
        }

        void retry() {
            try {
                connect();
            } catch (IllegalStateException e) {
                format();
            }
        }

        void connect() {
            throw new IllegalStateException("no connection");
        }

        void cleanUp() {
        }
    }
}
