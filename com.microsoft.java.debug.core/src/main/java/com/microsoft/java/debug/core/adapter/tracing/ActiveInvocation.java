package com.microsoft.java.debug.core.adapter.tracing;

import com.sun.jdi.Method;

import io.opentelemetry.api.trace.Span;

/**
 * One method call that has started but not yet ended, as an entry of a thread's span stack.
 * The JDI method is needed to match the method exit event (and later to compare with the JVM call stack, M4).
 */
final class ActiveInvocation {
    final Method method;
    final Span span;

    ActiveInvocation(Method method, Span span) {
        this.method = method;
        this.span = span;
    }
}
