package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** Several exceptions follow each other, and the last one is not caught. */
public class FinallyAndRethrowExample {
    public static void main(String[] args) {
        try {
            withFinally();
        } catch (IllegalArgumentException e) {
            recover();
        }
        withFinally();
    }

    static void withFinally() {
        try {
            replaceException();
        } finally {
            cleanUp();
        }
    }

    static void replaceException() {
        try {
            fail();
        } catch (IllegalStateException e) {
            throw new IllegalArgumentException(describe(), e);
        }
    }

    static void fail() {
        throw new IllegalStateException("first");
    }

    static String describe() {
        return "second";
    }

    static void cleanUp() {
    }

    static void recover() {
    }
}
