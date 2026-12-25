package com.microsoft.java.debug.core.adapter.tracing;

import static com.microsoft.java.debug.core.adapter.tracing.TracingTestHelper.PROGRAMS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.Test;

import com.microsoft.java.debug.core.IDebugSession;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.CaughtExceptionExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.ClassInitializationExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.NativeMethodExample;
import com.sun.jdi.Location;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.ExceptionRequest;

/**
 * Checks what the JVM says about the catch block of an exception, without the tracing service. The answer is right for
 * ordinary exceptions. It is wrong if a native method or a class initializer replaces the exception, and this is why the
 * tracing service does not record these cases.
 */
public class CatchLocationAssumptionTest {
    /** "exception -> method that catches it according to the JVM", in the order of the exceptions. */
    private final List<String> predictions = new CopyOnWriteArrayList<>();
    private final List<String> reached = new CopyOnWriteArrayList<>();
    private final Map<EventRequest, String> breakpoints = new ConcurrentHashMap<>();

    @Test(timeout = 60000)
    public void ordinaryExceptionReachesTheCatchBlock() throws Exception {
        run(CaughtExceptionExample.class);
        assertEquals(Arrays.asList("IllegalStateException -> main reached"), results());
    }

    @Test(timeout = 60000)
    public void nativeMethodReplacesTheException() throws Exception {
        run(NativeMethodExample.class);
        assertEquals(Arrays.asList("IllegalStateException -> run not reached",
                "InvocationTargetException -> run reached"), results());
    }

    @Test(timeout = 60000)
    public void classInitializerReplacesTheException() throws Exception {
        run(ClassInitializationExample.class);
        assertEquals(Arrays.asList("IllegalStateException -> process not reached",
                "ExceptionInInitializerError -> run reached"), results());
    }

    private List<String> results() {
        return predictions.stream().map(text -> text + (reached.contains(text) ? " reached" : " not reached"))
                .collect(Collectors.toList());
    }

    private void run(Class<?> program) throws Exception {
        IDebugSession session = TracingTestHelper.launch(program, TracingTestHelper.NATIVE_REFLECTION);
        CountDownLatch ended = new CountDownLatch(1);
        try {
            ExceptionRequest exceptions = session.getVM().eventRequestManager().createExceptionRequest(null, true, true);
            exceptions.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            exceptions.enable();
            session.getEventHub().events().subscribe(debugEvent -> onEvent(session, debugEvent.event),
                    error -> ended.countDown(), ended::countDown);
            session.start();
            assertTrue("The program did not end.", ended.await(20, TimeUnit.SECONDS));
        } finally {
            TracingTestHelper.end(session);
        }
    }

    private void onEvent(IDebugSession session, Event event) {
        if (event instanceof BreakpointEvent) {
            reached.add(breakpoints.get(event.request()));
        } else if (event instanceof ExceptionEvent) {
            Location location = ((ExceptionEvent) event).catchLocation();
            // Not the exceptions that the JDK throws and catches itself.
            if (location == null || !location.declaringType().name().startsWith(PROGRAMS)) {
                return;
            }
            String exception = ((ExceptionEvent) event).exception().referenceType().name();
            String text = exception.substring(exception.lastIndexOf('.') + 1) + " -> " + location.method().name();
            predictions.add(text);
            BreakpointRequest breakpoint = session.getVM().eventRequestManager().createBreakpointRequest(location);
            breakpoint.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            breakpoints.put(breakpoint, text);
            breakpoint.enable();
        }
    }
}
