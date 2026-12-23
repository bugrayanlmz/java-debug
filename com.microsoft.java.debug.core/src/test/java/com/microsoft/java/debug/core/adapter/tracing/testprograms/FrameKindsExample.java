package com.microsoft.java.debug.core.adapter.tracing.testprograms;

import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/** The different kinds of methods that the Java compiler and the JVM create, each calling {@link #leaf()}. */
public class FrameKindsExample {
    public static void main(String[] args) throws Exception {
        // Constructor with a field initializer and a super constructor.
        new Child().overridden();
        // Static initializers of a class and of an enum.
        StaticState.touch();
        Color.GREEN.describe();
        // Lambdas: called directly, by the JDK, with captured values, and as method references.
        Runnable direct = () -> leaf();
        direct.run();
        Supplier<Child> constructorReference = Child::new;
        constructorReference.get();
        Arrays.asList(1, 2).forEach(number -> leaf());
        Arrays.asList(1, 2).stream().map(number -> twice(number)).forEach(FrameKindsExample::consume);
        // Anonymous class with a bridge method, called by the JDK.
        Arrays.asList(2, 1).sort(new Comparator<Integer>() {
            @Override
            public int compare(Integer left, Integer right) {
                leaf();
                return left.compareTo(right);
            }
        });
        // Default method of an interface, and reflection.
        new Greeter() { }.greet();
        FrameKindsExample.class.getDeclaredMethod("leaf").invoke(null);
        // Other threads.
        Thread thread = new Thread(FrameKindsExample::leaf);
        thread.start();
        thread.join();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Callable<Integer> task = () -> twice(21);
        pool.submit(task).get();
        pool.shutdown();
    }

    static void leaf() {
    }

    static int twice(int number) {
        leaf();
        return 2 * number;
    }

    static void consume(int number) {
        leaf();
    }

    static class Parent {
        Parent() {
            leaf();
        }

        void overridden() {
            leaf();
        }
    }

    static class Child extends Parent {
        private final int value = twice(1);

        @Override
        void overridden() {
            super.overridden();
        }
    }

    static class StaticState {
        static final int VALUE = twice(2);

        static synchronized void touch() {
            leaf();
        }
    }

    enum Color {
        RED, GREEN {
            @Override
            void describe() {
                super.describe();
            }
        };

        static {
            leaf();
        }

        void describe() {
            leaf();
        }
    }

    interface Greeter {
        default void greet() {
            leaf();
        }
    }
}
