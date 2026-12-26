package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.microsoft.java.debug.core.adapter.handler.StepRequestHandler;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.VirtualThreadExample;
import com.microsoft.java.debug.core.protocol.Requests;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.LocatableEvent;

/** Virtual threads are not recorded, but the user can debug them like platform threads. */
public class VirtualThreadTest extends AdapterTestCase {
    private static final String TASK = VirtualThreadExample.class.getName() + "$Task";

    /** The exceptions and temporary breakpoints of the recording that belong to the program, in each kind of thread. */
    private final List<String> virtualTracingEvents = new CopyOnWriteArrayList<>();
    private final List<String> platformTracingEvents = new CopyOnWriteArrayList<>();
    /** Where the user stopped, in each kind of thread. */
    private final List<String> virtualStops = new CopyOnWriteArrayList<>();
    private final List<String> platformStops = new CopyOnWriteArrayList<>();

    public VirtualThreadTest() {
        super(VirtualThreadExample.class);
    }

    @BeforeClass
    public static void needsVirtualThreads() {
        Assume.assumeTrue("Virtual threads need Java 21.", Runtime.version().feature() >= 21);
    }

    @Before
    public void observeEvents() {
        beforeTracing = event -> {
            boolean isException = event instanceof ExceptionEvent;
            if (!(isException || event instanceof BreakpointEvent) || !((LocatableEvent) event).location().declaringType()
                    .name().startsWith(VirtualThreadExample.class.getName())) {
                return;
            }
            LocatableEvent locatable = (LocatableEvent) event;
            boolean virtual = VirtualThreads.isVirtual(locatable.thread(), false);
            String text = (isException ? "exception in " : "breakpoint in ") + locatable.location().method().name();
            if (TracingService.isTracingEvent(event)) {
                (virtual ? virtualTracingEvents : platformTracingEvents).add(text);
            } else {
                (virtual ? virtualStops : platformStops).add(text);
            }
        };
    }

    @Test(timeout = 30000)
    public void onlyThePlatformThreadIsRecorded() throws Exception {
        runToTheEnd();
        assertPlatformThreadIsRecorded();
        assertEquals(Collections.emptyList(), stops);
    }

    @Test(timeout = 30000)
    public void userStopsInBothThreads() throws Exception {
        stopAtCaughtExceptions(TASK);
        whenLoaded(TASK, type -> addUserBreakpoint(type.methodsByName("calculate").get(0).location()));
        runToTheEnd();
        assertPlatformThreadIsRecorded();
        assertEquals(Arrays.asList("breakpoint in calculate", "exception in validate"), platformStops);
        // The JDK itself catches an exception that leaves a virtual thread, so for the debugger it is a caught one.
        assertEquals(Arrays.asList("breakpoint in calculate", "exception in validate", "exception in crash"), virtualStops);
        assertEquals("The client was told about all of them.", 5, stops.size());
    }

    @Test(timeout = 30000)
    public void stepOverInAVirtualThread() throws Exception {
        whenLoaded(TASK, type -> addUserBreakpoint(type.methodsByName("calculate").get(0).location()));
        List<String> steps = new CopyOnWriteArrayList<>();
        afterStop = thread -> {
            if (steps.isEmpty() && VirtualThreads.isVirtual(thread, false)) {
                steps.add("step");
                step(thread);
            } else {
                continueThread(thread);
            }
        };
        runToTheEnd();
        assertPlatformThreadIsRecorded();
        assertTrue("The step leaves calculate(): " + stops, stops.contains("step in process"));
    }

    private void step(ThreadReference thread) {
        Requests.NextArguments arguments = new Requests.NextArguments();
        arguments.threadId = thread.uniqueID();
        handle(new StepRequestHandler(), Command.NEXT, arguments);
    }

    private void assertPlatformThreadIsRecorded() {
        assertEquals(TracingTestHelper.lines(
                "<clinit>",
                "main",
                "  Task.<init>",
                "  Task.<init>",
                "  Task.run",
                "    Task.process",
                "      Task.waitForOtherThread",
                "      Task.calculate",
                "      Task.waitForOtherThread",
                "    Task.validate ERROR",
                "      Task.waitForOtherThread",
                "    Task.recover",
                "      Task.waitForOtherThread",
                "  done"), tree());
        assertEquals("The virtual thread does not end the recording.", Collections.singletonList(null), notifications);
        assertEquals(Arrays.asList("exception in validate", "breakpoint in run"), platformTracingEvents);
        assertEquals("No temporary breakpoint in the virtual thread.",
                Arrays.asList("exception in validate", "exception in crash"), virtualTracingEvents);
    }
}
