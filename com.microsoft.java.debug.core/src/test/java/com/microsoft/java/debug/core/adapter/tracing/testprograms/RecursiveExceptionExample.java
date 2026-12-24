package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** Only the inner calls of a recursive method end with the exception, although all calls are the same method. */
public class RecursiveExceptionExample {
    public static void main(String[] args) {
        descend(4);
        done();
    }

    static void descend(int depth) {
        if (depth == 0) {
            throw new IllegalStateException("bottom");
        }
        if (depth == 3) {
            try {
                descend(depth - 1);
            } catch (IllegalStateException e) {
                done();
            }
        } else {
            descend(depth - 1);
        }
    }

    static void done() {
    }
}
