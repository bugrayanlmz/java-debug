package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.junit.Test;

import com.microsoft.java.debug.core.adapter.handler.TracingRequestHandler;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.CaughtExceptionExample;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.LocatableEvent;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;

/**
 * The user stops the recording while the program waits for the tracing service because of an exception. The late event
 * must not change the finished recording, and the program must go on.
 */
public class StopDuringExceptionTest extends AdapterTestCase {
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch stopped = new CountDownLatch(1);
    private volatile ThreadReference programThread;

    public StopDuringExceptionTest() {
        super(CaughtExceptionExample.class);
    }

    @Test(timeout = 30000)
    public void stopBeforeTheExceptionIsHandled() throws Exception {
        stopWhileHolding(event -> event instanceof ExceptionEvent && isTracingStop(event));
        assertSpansEndedByStop("    validate partial:recording_stopped");
    }

    @Test(timeout = 30000)
    public void stopBeforeTheCatchBreakpointIsHandled() throws Exception {
        stopWhileHolding(event -> event instanceof BreakpointEvent && isTracingStop(event));
        assertSpansEndedByStop("    validate partial:recording_stopped");
    }

    /** Here the EventHub is still busy with an earlier event, so the requests are deleted while the event is queued. */
    @Test(timeout = 30000)
    public void stopWhileTheExceptionIsInTheQueue() throws Exception {
        stopWhileHolding(event -> event instanceof MethodEntryEvent && TracingService.isTracingEvent(event)
                && "validate".equals(((MethodEntryEvent) event).method().name()));
        // The entry of validate() was not handled either.
        assertSpansEndedByStop();
    }

    private void stopWhileHolding(Predicate<Event> condition) throws Exception {
        beforeTracing = event -> {
            if (programThread == null && condition.test(event)) {
                programThread = ((LocatableEvent) event).thread();
                held.countDown();
                awaitQuietly(stopped);
            }
        };
        startProgram();
        awaitQuietly(held);
        // Method events do not suspend the thread, but the exception does.
        while (!programThread.isSuspended()) {
            Thread.sleep(1);
        }
        assertNull("no error message", handle(new TracingRequestHandler(), Command.STOPTRACING, null).message);
        assertEquals("No request of the recording is left in the JVM.", Collections.emptyList(), tracingRequests());
        stopped.countDown();
        assertTrue("The program goes on.", session.process().waitFor(10, TimeUnit.SECONDS));
        recording.terminate(TracingService.REASON_VM_DISCONNECTED);
        awaitExport();
    }

    /** The requests that can still cause an event. */
    private List<EventRequest> tracingRequests() {
        EventRequestManager manager = session.getVM().eventRequestManager();
        List<EventRequest> requests = new ArrayList<>(manager.exceptionRequests());
        requests.addAll(manager.breakpointRequests());
        requests.addAll(manager.methodEntryRequests());
        requests.addAll(manager.methodExitRequests());
        requests.addAll(manager.vmDeathRequests());
        requests.removeIf(request -> !TracingService.isTracingRequest(request) || !request.isEnabled());
        return requests;
    }

    private void assertSpansEndedByStop(String... innerSpans) {
        String expected = TracingTestHelper.lines("main partial:recording_stopped", "  process partial:recording_stopped");
        assertEquals(expected + (innerSpans.length == 0 ? "" : TracingTestHelper.lines(innerSpans)), tree());
        assertEquals(Arrays.asList(null, TracingService.REASON_RECORDING_STOPPED), notifications);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
