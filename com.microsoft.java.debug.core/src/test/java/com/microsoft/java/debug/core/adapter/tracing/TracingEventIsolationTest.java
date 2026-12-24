package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.Before;
import org.junit.Test;

import com.microsoft.java.debug.core.adapter.handler.StepRequestHandler;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.CaughtExceptionExample;
import com.microsoft.java.debug.core.protocol.Requests;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.sun.jdi.Location;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.LocatableEvent;

/**
 * The normal debugger must not notice the exception and breakpoint requests of ExplorViz tracing, and Continue and Step
 * must not end the recording. It creates one exception request, and a breakpoint where the exception of the program is
 * caught.
 */
public class TracingEventIsolationTest extends AdapterTestCase {
    private final List<String> tracingEvents = new CopyOnWriteArrayList<>();
    /** Tracing events that arrived in the same event set as an event of the normal debugger. */
    private final List<String> sharedSets = new CopyOnWriteArrayList<>();

    public TracingEventIsolationTest() {
        super(CaughtExceptionExample.class);
    }

    @Before
    public void collectTracingEvents() {
        session.getEventHub().events().filter(debugEvent -> isTracingStop(debugEvent.event)).subscribe(debugEvent -> {
            String name = debugEvent.event instanceof ExceptionEvent ? "exception" : "breakpoint";
            tracingEvents.add(name);
            if (debugEvent.eventSet.stream().anyMatch(other -> !TracingService.isTracingEvent(other))) {
                sharedSets.add(name);
            }
        }, error -> { });
    }

    @Test(timeout = 30000)
    public void tracingRequestsDoNotStopTheProgram() throws Exception {
        runToTheEnd();
        assertCompleteRecording();
        assertEquals(Arrays.asList("exception", "breakpoint"), tracingEvents);
        assertEquals(Collections.emptyList(), stops);
    }

    @Test(timeout = 30000)
    public void userStopsOnceIfBothHaveABreakpointAtTheSamePlace() throws Exception {
        // VS Code sends the selected exception breakpoints. This must not delete the tracing request.
        stopAtCaughtExceptions();
        whenLoaded(type -> addUserBreakpoint(catchLocation(type)));
        runToTheEnd();
        assertCompleteRecording();
        assertEquals("Both have an event in the same set.", Arrays.asList("exception", "breakpoint"), sharedSets);
        assertEquals(Arrays.asList("exception in validate", "breakpoint in main"), stops);
    }

    @Test(timeout = 30000)
    public void stepOverGoesOnAcrossTracingEvents() throws Exception {
        whenLoaded(type -> addUserBreakpoint(type.methodsByName("main").get(0).location()));
        List<Boolean> stoppedForClient = new CopyOnWriteArrayList<>();
        beforeTracing = event -> {
            if (isTracingStop(event)) {
                long threadId = ((LocatableEvent) event).thread().uniqueID();
                stoppedForClient.add(context.getThreadCache().isStoppedForClient(threadId));
            }
        };
        afterStop = thread -> {
            afterStop = this::continueThread;
            Requests.NextArguments step = new Requests.NextArguments();
            step.threadId = thread.uniqueID();
            handle(new StepRequestHandler(), Command.NEXT, step);
        };
        runToTheEnd();
        assertCompleteRecording();
        assertEquals(Arrays.asList("exception", "breakpoint"), tracingEvents);
        // The step over process() ends where its exception is caught.
        assertEquals(Arrays.asList("breakpoint in main", "step in main"), stops);
        assertEquals("A step also resumes the thread for the client.", Arrays.asList(false, false), stoppedForClient);
    }

    /** The recording is the same, whatever the user does. */
    private void assertCompleteRecording() {
        assertEquals(TracingTestHelper.lines("main", "  process ERROR", "    validate ERROR", "  recover"), tree());
        assertEquals("Only the start is reported.", Collections.singletonList(null), notifications);
    }

    /** The first bytecode of the catch block in main(). The JVM reports it as the catch location. */
    private static Location catchLocation(ReferenceType type) {
        try {
            return type.methodsByName("main").get(0).allLineLocations().stream()
                    .filter(location -> location.lineNumber() == 8).findFirst().get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
