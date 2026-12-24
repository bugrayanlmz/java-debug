package com.microsoft.java.debug.core.adapter.tracing;

import com.sun.jdi.request.BreakpointRequest;

/**
 * An exception was thrown and its thread is on the way to the catch block. The breakpoint there shows when the thread
 * has arrived, so the call stack can be compared with the span stack.
 */
final class PendingCatchObservation {
    final BreakpointRequest request;
    /** When the exception was thrown (epoch nanoseconds). The method calls that it ends get this end time. */
    final long exceptionNanos;

    PendingCatchObservation(BreakpointRequest request, long exceptionNanos) {
        this.request = request;
        this.exceptionNanos = exceptionNanos;
    }
}
