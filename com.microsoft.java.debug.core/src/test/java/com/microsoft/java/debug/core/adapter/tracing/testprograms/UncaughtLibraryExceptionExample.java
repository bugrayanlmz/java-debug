package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** A method of the JDK, which is not recorded, throws the exception that ends the program. */
public class UncaughtLibraryExceptionExample {
    public static void main(String[] args) {
        parse(2);
    }

    static int parse(int depth) {
        return depth == 0 ? Integer.parseInt("not a number") : parse(depth - 1);
    }
}
