package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

import org.junit.Test;

import com.sun.jdi.Method;

import io.opentelemetry.api.trace.Span;

public class StackReconciliationTest {
    private final Method main = FakeDebuggee.method("main");
    private final Method recursive = FakeDebuggee.method("recursive");
    private final Method nativeMethod = FakeDebuggee.nativeMethod("copy");
    private final Method initializer = FakeDebuggee.method("<clinit>");
    private final Method library = FakeDebuggee.method("java.util.ArrayList", "get");

    @Test
    public void readsTheCallStackFromBottomToTop() throws Exception {
        assertEquals(Arrays.asList(main, library, recursive),
                StackReconciliation.readStackMethods(FakeDebuggee.suspendedThread(1, main, library, recursive)));
    }

    @Test
    public void nativeMethodsAndClassInitializersAreNotSupported() {
        assertEquals(Collections.emptyList(), StackReconciliation.unsupportedMethods(Arrays.asList(main, library, recursive)));
        assertEquals(Arrays.asList(nativeMethod, initializer),
                StackReconciliation.unsupportedMethods(Arrays.asList(nativeMethod, main, initializer, recursive)));
    }

    @Test
    public void recognizesClassLoading() {
        assertFalse(StackReconciliation.isLoadingClass(Arrays.asList(main, library)));
        assertTrue(StackReconciliation.isLoadingClass(
                Arrays.asList(main, FakeDebuggee.method("java.lang.ClassLoader", "loadClass"), library)));
    }

    @Test
    public void onlyRecordedMethodsAreCompared() {
        TracingConfiguration configuration = TracingConfiguration.of(new String[] {"demo.*"}, new String[0]);
        assertEquals(Arrays.asList(main, recursive),
                StackReconciliation.applyTracingFilters(Arrays.asList(main, library, recursive, library), configuration));
    }

    @Test
    public void comparesFromTheBottom() {
        Deque<ActiveInvocation> spans = spanStack(main, recursive, recursive);
        assertTrue(StackReconciliation.isPrefix(Collections.emptyList(), spans));
        assertTrue(StackReconciliation.isPrefix(Arrays.asList(main, recursive), spans));
        assertFalse(StackReconciliation.isPrefix(Arrays.asList(recursive, recursive), spans));
        assertFalse(StackReconciliation.isPrefix(Arrays.asList(main, recursive, recursive, recursive), spans));

        assertTrue(StackReconciliation.matchesSpanStack(Arrays.asList(main, recursive, recursive), spans));
        assertFalse(StackReconciliation.matchesSpanStack(Arrays.asList(main, recursive), spans));
        // Another method with the same name, e.g. an overloaded one.
        List<Method> overloaded = Arrays.asList(main, recursive, FakeDebuggee.method("recursive"));
        assertFalse(StackReconciliation.matchesSpanStack(overloaded, spans));
    }

    @Test
    public void filtersWorkLikeJdiClassFilters() {
        TracingConfiguration configuration = TracingConfiguration.of(
                new String[] {"demo.*", "shop.Order", "*Service"}, new String[] {"demo.internal.*", "*Test"});
        assertTrue(configuration.matches("demo.Demo$Inner"));
        assertTrue(configuration.matches("shop.Order"));
        assertTrue(configuration.matches("bank.PaymentService"));
        assertFalse("An exact name does not include nested classes.", configuration.matches("shop.Order$Item"));
        assertFalse(configuration.matches("demoshop.Demo"));
        assertFalse(configuration.matches("demo.internal.Cache"));
        assertFalse(configuration.matches("demo.DemoTest"));
    }

    private static Deque<ActiveInvocation> spanStack(Method... bottomToTop) {
        Deque<ActiveInvocation> stack = new ArrayDeque<>();
        for (Method method : bottomToTop) {
            stack.push(new ActiveInvocation(method, Span.getInvalid()));
        }
        return stack;
    }
}
