package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** Nested calls, and the same method called several times. */
public class NestedCallsExample {
    public static void main(String[] args) {
        first();
        second();
    }

    static void first() {
        leaf();
    }

    static void second() {
        leaf();
        leaf();
    }

    static void leaf() {
    }
}
