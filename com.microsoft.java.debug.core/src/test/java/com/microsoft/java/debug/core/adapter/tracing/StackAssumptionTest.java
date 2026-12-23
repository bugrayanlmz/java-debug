package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.microsoft.java.debug.core.IDebugSession;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.FrameKindsExample;
import com.sun.jdi.Method;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.LocatableEvent;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.MethodEntryRequest;
import com.sun.jdi.request.MethodExitRequest;

/**
 * Checks an assumption about the JVM, without the tracing service: the methods with an entry but no exit event are
 * exactly the frames on the JVM call stack, for every kind of method. After an exception, the tracing service compares
 * both to find the calls that ended.
 */
public class StackAssumptionTest {
    private final Map<Long, Deque<Method>> openCalls = new HashMap<>();
    private final Set<String> observedMethods = new TreeSet<>();
    private final List<String> differences = new CopyOnWriteArrayList<>();

    @Test(timeout = 60000)
    public void methodEventsMatchTheCallStack() throws Exception {
        IDebugSession session = TracingTestHelper.launch(FrameKindsExample.class);
        CountDownLatch ended = new CountDownLatch(1);
        try {
            EventRequestManager manager = session.getVM().eventRequestManager();
            MethodEntryRequest entry = manager.createMethodEntryRequest();
            entry.addClassFilter(TracingTestHelper.PROGRAMS + "*");
            MethodExitRequest exit = manager.createMethodExitRequest();
            exit.addClassFilter(TracingTestHelper.PROGRAMS + "*");
            for (EventRequest request : new EventRequest[] {entry, exit}) {
                // The thread has to stop, so its stack can be read at the time of the event.
                request.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                request.enable();
            }
            session.getEventHub().events().subscribe(debugEvent -> compare(debugEvent.event),
                    error -> ended.countDown(), ended::countDown);
            session.start();
            assertTrue("The program did not end.", ended.await(20, TimeUnit.SECONDS));
        } finally {
            TracingTestHelper.end(session);
        }
        assertEquals(Collections.emptyList(), differences);
        assertTrue("Constructors", observedMethods.contains("FrameKindsExample$Child.<init>"));
        assertTrue("Static initializers", observedMethods.contains("FrameKindsExample$StaticState.<clinit>"));
        assertTrue("Lambdas", observedMethods.stream().anyMatch(name -> name.contains(".lambda$main$")));
    }

    private void compare(Event event) {
        if (!(event instanceof MethodEntryEvent || event instanceof MethodExitEvent)) {
            return;
        }
        ThreadReference thread = ((LocatableEvent) event).thread();
        Deque<Method> calls = openCalls.computeIfAbsent(thread.uniqueID(), id -> new ArrayDeque<>());
        if (event instanceof MethodEntryEvent) {
            calls.push(((MethodEntryEvent) event).method());
        }
        List<Method> frames = new ArrayList<>();
        try {
            for (StackFrame frame : thread.frames()) {
                Method method = frame.location().method();
                if (method.declaringType().name().startsWith(TracingTestHelper.PROGRAMS)) {
                    frames.add(method);
                }
            }
        } catch (Exception e) {
            differences.add(event + ": " + e);
            return;
        }
        if (!frames.equals(new ArrayList<>(calls))) {
            differences.add(event + ": frames=" + frames + ", open calls=" + calls);
        }
        for (Method method : frames) {
            observedMethods.add(method.declaringType().name().substring(TracingTestHelper.PROGRAMS.length()) + "." + method.name());
        }
        if (event instanceof MethodExitEvent) {
            calls.poll();
        }
    }
}
