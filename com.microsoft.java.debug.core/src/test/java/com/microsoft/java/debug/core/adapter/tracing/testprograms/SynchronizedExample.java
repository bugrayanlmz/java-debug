package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** The compiler adds a catch block to a synchronized block, which releases the lock and throws the exception again. */
public class SynchronizedExample {
    private static final Object LOCK = new Object();

    public static void main(String[] args) {
        for (int i = 0; i < 2; i++) {
            try {
                synchronizedBlock();
            } catch (IllegalStateException e) {
                recover();
            }
        }
    }

    static void synchronizedBlock() {
        synchronized (LOCK) {
            synchronizedMethod();
        }
    }

    static synchronized void synchronizedMethod() {
        throw new IllegalStateException("invalid");
    }

    static void recover() {
    }
}
