package com.microsoft.java.debug.core.adapter.tracing.testprograms;

import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

/** Exceptions pass methods of the JDK, which are not recorded, or are caught there. */
public class LibraryExceptionExample {
    public static void main(String[] args) {
        try {
            callLibrary();
        } catch (IllegalStateException e) {
            recover();
        }
        // FutureTask catches the exception and keeps it.
        new FutureTask<>(new Task()).run();
        recover();
    }

    static void callLibrary() {
        Arrays.asList(1, 2).forEach(new Action());
    }

    static void recover() {
    }

    static class Action implements Consumer<Object> {
        @Override
        public void accept(Object element) {
            throw new IllegalStateException("invalid");
        }
    }

    static class Task implements Callable<String> {
        @Override
        public String call() {
            throw new IllegalStateException("invalid");
        }
    }
}
