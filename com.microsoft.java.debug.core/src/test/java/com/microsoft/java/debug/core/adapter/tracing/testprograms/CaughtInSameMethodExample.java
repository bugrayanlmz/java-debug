package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** Methods that catch an exception themselves go on and end normally. */
public class CaughtInSameMethodExample {
    public static void main(String[] args) {
        throwAndCatch();
        catchFromLibrary();
        done();
    }

    static void throwAndCatch() {
        try {
            throw new IllegalStateException("invalid");
        } catch (IllegalStateException e) {
            recover();
        }
    }

    static void catchFromLibrary() {
        try {
            Integer.parseInt("not a number");
        } catch (NumberFormatException e) {
            recover();
        }
    }

    static void recover() {
    }

    static void done() {
    }
}
