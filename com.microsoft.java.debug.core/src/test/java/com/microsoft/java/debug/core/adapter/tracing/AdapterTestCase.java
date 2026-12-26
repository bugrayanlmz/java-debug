package com.microsoft.java.debug.core.adapter.tracing;

import static com.microsoft.java.debug.core.adapter.tracing.FakeDebuggee.fake;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.After;
import org.junit.Before;

import com.microsoft.java.debug.core.DebugSettings;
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
import com.microsoft.java.debug.core.adapter.handler.ThreadsRequestHandler;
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
 * A debug session as VS Code has it: the real request handlers, a real JVM and a real recording of the program.
 * Whenever the program stops, {@link #afterStop} does what the user would do. Without a change, this is Continue.
 */
public abstract class AdapterTestCase {
    private final Class<?> program;
    /** What VS Code is told: the reason of every stop, and the method where the thread stopped. */
    protected final List<String> stops = new CopyOnWriteArrayList<>();
    /** What VS Code is told about the recording: null when it started, then the reason why it ended. */
    protected final List<String> notifications = new CopyOnWriteArrayList<>();
    protected final TracingTestHelper.SnapshotExporter exporter = new TracingTestHelper.SnapshotExporter();
    private final CountDownLatch ended = new CountDownLatch(1);
    protected TracingService recording;
    protected IDebugSession session;
    protected DebugAdapterContext context;
    protected volatile Consumer<ThreadReference> afterStop = this::continueThread;
    /** Runs on the EventHub thread before the tracing service gets the event. */
    protected volatile Consumer<Event> beforeTracing = event -> { };
    /** The thread and the location of the last event. */
    protected volatile ThreadReference lastThread;
    protected volatile Location lastLocation;

    protected AdapterTestCase(Class<?> program) {
        this.program = program;
    }

    @Before
    public void launch() throws Exception {
        ProviderContext providers = new ProviderContext();
        providers.registerProvider(IVirtualMachineManagerProvider.class, fake(IVirtualMachineManagerProvider.class,
                (proxy, method, args) -> TracingTestHelper.virtualMachineManager));
        providers.registerProvider(IEvaluationProvider.class,
                fake(IEvaluationProvider.class, (proxy, method, args) -> method.getReturnType() == boolean.class ? false : null));
        providers.registerProvider(ISourceLookUpProvider.class,
                fake(ISourceLookUpProvider.class, (proxy, method, args) -> new JavaBreakpointLocation[0]));
        IProtocolServer server = fake(IProtocolServer.class, (proxy, method, args) -> {
            if (args[0] instanceof Events.StoppedEvent) {
                stops.add(((Events.StoppedEvent) args[0]).reason + " in " + lastLocation.method().name());
                ThreadReference thread = lastThread;
                // Like the user, after the event was handled.
                new Thread(() -> afterStop.accept(thread)).start();
            }
            return null;
        });
        context = new DebugAdapterContext(server, providers) {
            @Override
            public synchronized TracingService getTracingService() {
                // Not the one of the context, because that one exports to a collector.
                return recording;
            }
        };
        session = TracingTestHelper.launch(program);
        context.setDebugSession(session);
        session.getEventHub().events().subscribe(debugEvent -> beforeTracing.accept(debugEvent.event), error -> { });
        recording = new TracingService(session, "test-run",
                () -> new TelemetryExporter(TelemetrySettings.defaults(), "test-run", exporter, SimpleSpanProcessor::create),
                (isRecording, reason) -> notifications.add(reason));
        assertTrue(recording.start(TracingConfiguration.of(new String[] {program.getName() + "*"}, new String[0])));
        session.getEventHub().events().subscribe(debugEvent -> {
            if (debugEvent.event instanceof LocatableEvent) {
                lastThread = ((LocatableEvent) debugEvent.event).thread();
                lastLocation = ((LocatableEvent) debugEvent.event).location();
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
        DebugSettings.getCurrent().exceptionFilters = null;
        if (recording != null) {
            recording.terminate(TracingService.REASON_VM_DISCONNECTED);
        }
        if (session != null) {
            TracingTestHelper.end(session);
        }
    }

    protected void startProgram() {
        handle(new ConfigurationDoneRequestHandler(), Command.CONFIGURATIONDONE, null);
    }

    /** Runs the program until it ends and its spans are exported. */
    protected void runToTheEnd() throws InterruptedException {
        startProgram();
        if (!ended.await(20, TimeUnit.SECONDS)) {
            throw new AssertionError("The program did not end, stops: " + stops);
        }
        awaitExport();
    }

    /** Waits until the recording has exported its spans and told the client that it ended. */
    protected void awaitExport() throws InterruptedException {
        assertTrue(exporter.shutdown.await(20, TimeUnit.SECONDS));
        assertTrue(recording.cleanupExecutor.awaitTermination(20, TimeUnit.SECONDS));
    }

    /** The recorded spans, see {@link TracingTestHelper#tree}. */
    protected String tree() {
        return TracingTestHelper.tree(program, exporter.spans);
    }

    protected Response handle(IDebugRequestHandler handler, Command command, Arguments arguments) {
        return handler.handle(command, arguments, new Response(), context).join();
    }

    /** The Continue button of VS Code. */
    protected void continueThread(ThreadReference thread) {
        Requests.ContinueArguments arguments = new Requests.ContinueArguments();
        arguments.threadId = thread.uniqueID();
        handle(new ThreadsRequestHandler(), Command.CONTINUE, arguments);
    }

    /** Stops at every caught exception of the program, but not at those that the JDK throws and catches at startup. */
    protected void stopAtCaughtExceptions() {
        stopAtCaughtExceptions(program.getName());
    }

    protected void stopAtCaughtExceptions(String className) {
        Requests.ExceptionFilters filters = new Requests.ExceptionFilters();
        filters.allowClasses = new String[] {className};
        DebugSettings.getCurrent().exceptionFilters = filters;
        Requests.SetExceptionBreakpointsArguments selection = new Requests.SetExceptionBreakpointsArguments();
        selection.filters = new String[] {Types.ExceptionBreakpointFilter.CAUGHT_EXCEPTION_FILTER_NAME};
        handle(new SetExceptionBreakpointsRequestHandler(), Command.SETEXCEPTIONBREAKPOINTS, selection);
    }

    /** Whether this is an exception or breakpoint event of the recording that belongs to the program, not to the JDK. */
    protected boolean isTracingStop(Event event) {
        return (event instanceof ExceptionEvent || event instanceof BreakpointEvent) && TracingService.isTracingEvent(event)
                && ((LocatableEvent) event).location().declaringType().name().equals(program.getName());
    }

    protected void whenLoaded(Consumer<ReferenceType> action) {
        whenLoaded(program.getName(), action);
    }

    protected void whenLoaded(String className, Consumer<ReferenceType> action) {
        ClassPrepareRequest request = session.getVM().eventRequestManager().createClassPrepareRequest();
        request.addClassFilter(className);
        request.enable();
        session.getEventHub().events().filter(debugEvent -> debugEvent.event instanceof ClassPrepareEvent)
                .subscribe(debugEvent -> action.accept(((ClassPrepareEvent) debugEvent.event).referenceType()), error -> { });
    }

    protected void addUserBreakpoint(Location location) {
        BreakpointRequest request = session.getVM().eventRequestManager().createBreakpointRequest(location);
        request.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        request.putProperty(IBreakpoint.REQUEST_TYPE, IBreakpoint.REQUEST_TYPE_LINE);
        request.enable();
    }
}
