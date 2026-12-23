package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** Several active calls of the same method. */
public class RecursiveCallsExample {
    public static void main(String[] args) {
        factorial(4);
        done();
    }

    static int factorial(int n) {
        return n == 0 ? 1 : n * factorial(n - 1);
    }

    static void done() {
    }
}
