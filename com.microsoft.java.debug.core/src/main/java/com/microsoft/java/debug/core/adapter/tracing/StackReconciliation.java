package com.microsoft.java.debug.core.adapter.tracing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Collectors;

import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.Method;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;

/**
 * Compares the call stack of the JVM with the span stack of a thread. This is only needed after an exception,
 * because a method that ends with an exception sends no method exit event.
 * All method lists are in the order bottom to top: the first method of the thread comes first.
 */
final class StackReconciliation {
    private StackReconciliation() {
    }

    /**
     * Reads the methods on the call stack, also those that are not recorded. The thread must be suspended.
     * Methods stay valid after the thread is resumed, the stack frames do not.
     */
    static List<Method> readStackMethods(ThreadReference thread) throws IncompatibleThreadStateException {
        List<Method> methods = new ArrayList<>();
        for (StackFrame frame : thread.frames()) {
            methods.add(frame.location().method());
        }
        Collections.reverse(methods);
        return methods;
    }

    /**
     * Returns the methods that make the predicted way of an exception unreliable, so an empty list means that the
     * scenario is supported. Native code can clear or replace an exception, and the JVM replaces an exception that
     * leaves a class initializer. It does not matter where on the stack such a method is.
     */
    static List<Method> unsupportedMethods(List<Method> methods) {
        return methods.stream().filter(method -> method.isNative() || method.isStaticInitializer())
                .collect(Collectors.toList());
    }

    /**
     * Returns true if a class is being loaded. If the JVM needs the class, it replaces a ClassNotFoundException by a
     * NoClassDefFoundError, which the program can catch although nobody catches the first one.
     */
    static boolean isLoadingClass(List<Method> methods) {
        return methods.stream().anyMatch(method -> "loadClass".equals(method.name())
                && "(Ljava/lang/String;)Ljava/lang/Class;".equals(method.signature()));
    }

    /** Keeps the methods whose entry and exit events are recorded. */
    static List<Method> applyTracingFilters(List<Method> methods, TracingConfiguration configuration) {
        return methods.stream().filter(method -> configuration.matches(method.declaringType().name()))
                .collect(Collectors.toList());
    }

    /**
     * Returns true if the span stack starts with these methods. The methods themselves are compared, not only their
     * names, so overloaded methods and equal classes of different class loaders are not mixed up.
     */
    static boolean isPrefix(List<Method> filteredMethods, Deque<ActiveInvocation> spanStack) {
        if (filteredMethods.size() > spanStack.size()) {
            return false;
        }
        // The top of the span stack is its first element, so the descending iterator starts at the bottom.
        Iterator<ActiveInvocation> invocations = spanStack.descendingIterator();
        for (Method method : filteredMethods) {
            if (!invocations.next().method.equals(method)) {
                return false;
            }
        }
        return true;
    }

    /** Returns true if both stacks have exactly the same methods, as expected at the moment of an exception. */
    static boolean matchesSpanStack(List<Method> filteredMethods, Deque<ActiveInvocation> spanStack) {
        return filteredMethods.size() == spanStack.size() && isPrefix(filteredMethods, spanStack);
    }
}
