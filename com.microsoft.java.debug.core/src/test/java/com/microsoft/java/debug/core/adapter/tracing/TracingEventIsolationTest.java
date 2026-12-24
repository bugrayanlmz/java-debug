package com.microsoft.java.debug.core.adapter.tracing;

import static com.microsoft.java.debug.core.adapter.tracing.FakeDebuggee.fake;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.microsoft.java.debug.core.DebugSettings;
import com.microsoft.java.debug.core.DebugUtility;
import com.microsoft.java.debug.core.IBreakpoint;
import com.microsoft.java.debug.core.IDebugSession;
import com.microsoft.java.debug.core.JavaBreakpointLocation;
import com.microsoft.java.debug.core.adapter.DebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IDebugRequestHandler;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.ISourceLookUpProvider;
import com.microsoft.java.debug.core.adapter.IVirtualMachineManagerProvider;
import com.microsoft.java.debug.core.adapter.ProviderContext;
import com.microsoft.java.debug.core.adapter.handler.ConfigurationDoneRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.SetBreakpointsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.SetExceptionBreakpointsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.StepRequestHandler;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.CaughtExceptionExample;
import com.microsoft.java.debug.core.protocol.Events;
import com.microsoft.java.debug.core.protocol.IProtocolServer;
import com.microsoft.java.debug.core.protocol.Messages.Response;
import com.microsoft.java.debug.core.protocol.Requests;
import com.microsoft.java.debug.core.protocol.Requests.Arguments;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.microsoft.java.debug.core.protocol.Types;
import com.sun.jdi.Location;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.LocatableEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;

import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

/**
 * The normal debugger must not notice the exception and breakpoint requests of ExplorViz tracing. The tests use the
 * real handlers, a real JVM and a real recording. It creates one exception request, and a breakpoint where the exception
 * of the program is caught.
 */
public class TracingEventIsolationTest {
    private static final String PROGRAM = CaughtExceptionExample.class.getName();

    /** What VS Code is told: the reason of every stop, and the line where the thread stopped. */
    private final List<String> stops = new CopyOnWriteArrayList<>();
    private final List<String> tracingEvents = new CopyOnWriteArrayList<>();
    /** Tracing events that arrived in the same event set as an event of the normal debugger. */
    private final List<String> sharedSets = new CopyOnWriteArrayList<>();
    private final CountDownLatch ended = new CountDownLatch(1);
    private final TracingTestHelper.SnapshotExporter exporter = new TracingTestHelper.SnapshotExporter();
    private TracingService recording;
    private IDebugSession session;
    private DebugAdapterContext context;
    private volatile Consumer<ThreadReference> afterStop = DebugUtility::resumeThread;
    private volatile ThreadReference lastThread;
    private volatile Location lastLocation;

    @Before
    public void launch() throws Exception {
        ProviderContext providers = new ProviderContext();
        providers.registerProvider(IVirtualMachineManagerProvider.class, fake(IVirtualMachineManagerProvider.class,
                (proxy, method, args) -> TracingTestHelper.virtualMachineManager));
        providers.registerProvider(IEvaluationProvider.class,
                fake(IEvaluationProvider.class, (proxy, method, args) -> false));
        providers.registerProvider(ISourceLookUpProvider.class,
                fake(ISourceLookUpProvider.class, (proxy, method, args) -> new JavaBreakpointLocation[0]));
        context = new DebugAdapterContext(fake(IProtocolServer.class, (proxy, method, args) -> {
            if (args[0] instanceof Events.StoppedEvent) {
                stops.add(((Events.StoppedEvent) args[0]).reason + " in " + lastLocation.method().name());
                ThreadReference thread = lastThread;
                // Like the user, after the event was handled.
                new Thread(() -> afterStop.accept(thread)).start();
            }
            return null;
        }), providers);
        session = TracingTestHelper.launch(CaughtExceptionExample.class);
        context.setDebugSession(session);
        // Not the tracing service of the context, because that one exports to a collector.
        recording = new TracingService(session, "test-run",
                () -> new TelemetryExporter(TelemetrySettings.defaults(), "test-run", exporter, SimpleSpanProcessor::create),
                (isRecording, reason) -> { });
        assertTrue(recording.start(TracingConfiguration.of(new String[] {PROGRAM}, new String[0])));
        session.getEventHub().events().subscribe(debugEvent -> {
            Event event = debugEvent.event;
            if (event instanceof LocatableEvent) {
                lastThread = ((LocatableEvent) event).thread();
                lastLocation = ((LocatableEvent) event).location();
            }
            boolean isExceptionOrBreakpoint = event instanceof ExceptionEvent || event instanceof BreakpointEvent;
            // Only the exception of the program, not those that the JDK throws and catches at startup.
            if (isExceptionOrBreakpoint && TracingService.isTracingEvent(event)
                    && lastLocation.declaringType().name().equals(PROGRAM)) {
                String name = event instanceof ExceptionEvent ? "exception" : "breakpoint";
                tracingEvents.add(name);
                if (debugEvent.eventSet.stream().anyMatch(other -> !TracingService.isTracingEvent(other))) {
                    sharedSets.add(name);
                }
            }
        }, error -> ended.countDown(), ended::countDown);

        // The SetBreakpoints handler listens to breakpoint events from its first request on.
        Requests.SetBreakpointArguments breakpoints = new Requests.SetBreakpointArguments();
        breakpoints.source = new Types.Source("Demo.java", "/demo/Demo.java", 0);
        breakpoints.breakpoints = new Types.SourceBreakpoint[0];
        handle(new SetBreakpointsRequestHandler(), Command.SETBREAKPOINTS, breakpoints);
    }

    @After
    public void endSession() throws Exception {
        recording.terminate(TracingService.REASON_VM_DISCONNECTED);
        TracingTestHelper.end(session);
    }

    @Test(timeout = 30000)
    public void tracingRequestsDoNotStopTheProgram() throws Exception {
        runToTheEnd();
        assertEquals(Arrays.asList("exception", "breakpoint"), tracingEvents);
        assertEquals(Collections.emptyList(), stops);
    }

    @Test(timeout = 30000)
    public void userStopsOnceIfBothHaveABreakpointAtTheSamePlace() throws Exception {
        // VS Code sends the selected exception breakpoints. This must not delete the tracing request.
        Requests.SetExceptionBreakpointsArguments selection = new Requests.SetExceptionBreakpointsArguments();
        selection.filters = new String[] {Types.ExceptionBreakpointFilter.CAUGHT_EXCEPTION_FILTER_NAME};
        userExceptionsOnlyFrom(PROGRAM);
        handle(new SetExceptionBreakpointsRequestHandler(), Command.SETEXCEPTIONBREAKPOINTS, selection);
        whenLoaded(type -> addUserBreakpoint(catchLocation(type)));
        runToTheEnd();
        assertEquals("Both have an event in the same set.", Arrays.asList("exception", "breakpoint"), sharedSets);
        assertEquals(Arrays.asList("exception in validate", "breakpoint in main"), stops);
    }

    @Test(timeout = 30000)
    public void stepOverGoesOnAcrossTracingEvents() throws Exception {
        whenLoaded(type -> addUserBreakpoint(type.methodsByName("main").get(0).location()));
        afterStop = thread -> {
            afterStop = DebugUtility::resumeThread;
            Requests.NextArguments step = new Requests.NextArguments();
            step.threadId = thread.uniqueID();
            handle(new StepRequestHandler(), Command.NEXT, step);
        };
        runToTheEnd();
        assertEquals(Arrays.asList("exception", "breakpoint"), tracingEvents);
        // The step over process() ends where its exception is caught.
        assertEquals(Arrays.asList("breakpoint in main", "step in main"), stops);
    }

    private void runToTheEnd() throws InterruptedException {
        handle(new ConfigurationDoneRequestHandler(), Command.CONFIGURATIONDONE, null);
        assertTrue("The program did not end, stops: " + stops, ended.await(20, TimeUnit.SECONDS));
        assertTrue(exporter.shutdown.await(20, TimeUnit.SECONDS));
        // The recording is the same, whatever the user does.
        assertEquals(TracingTestHelper.lines("main", "  process ERROR", "    validate ERROR", "  recover"),
                TracingTestHelper.tree(CaughtExceptionExample.class, exporter.spans));
    }

    private void handle(IDebugRequestHandler handler, Command command, Arguments arguments) {
        handler.handle(command, arguments, new Response(), context).join();
    }

    /** Keeps the JDK's own exceptions out of the test. */
    private static void userExceptionsOnlyFrom(String className) {
        Requests.ExceptionFilters filters = new Requests.ExceptionFilters();
        filters.allowClasses = new String[] {className};
        DebugSettings.getCurrent().exceptionFilters = filters;
    }

    @After
    public void resetExceptionFilters() {
        DebugSettings.getCurrent().exceptionFilters = null;
    }

    private void whenLoaded(Consumer<ReferenceType> action) {
        ClassPrepareRequest request = session.getVM().eventRequestManager().createClassPrepareRequest();
        request.addClassFilter(PROGRAM);
        request.enable();
        session.getEventHub().events().filter(debugEvent -> debugEvent.event instanceof ClassPrepareEvent)
                .subscribe(debugEvent -> action.accept(((ClassPrepareEvent) debugEvent.event).referenceType()), error -> { });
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

    private void addUserBreakpoint(Location location) {
        BreakpointRequest request = createBreakpoint(location);
        request.putProperty(IBreakpoint.REQUEST_TYPE, IBreakpoint.REQUEST_TYPE_LINE);
        request.enable();
    }

    private BreakpointRequest createBreakpoint(Location location) {
        BreakpointRequest request = session.getVM().eventRequestManager().createBreakpointRequest(location);
        request.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        return request;
    }
}
