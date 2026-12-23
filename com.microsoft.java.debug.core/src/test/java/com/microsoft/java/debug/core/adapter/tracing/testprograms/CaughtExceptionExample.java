package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** Two methods end with an exception, and the method that called the first one catches it. */
public class CaughtExceptionExample {
    public static void main(String[] args) {
        try {
            process();
        } catch (IllegalStateException e) {
            recover();
        }
    }

    static void process() {
        validate();
    }

    static void validate() {
        throw new IllegalStateException("invalid");
    }

    static void recover() {
    }
}
