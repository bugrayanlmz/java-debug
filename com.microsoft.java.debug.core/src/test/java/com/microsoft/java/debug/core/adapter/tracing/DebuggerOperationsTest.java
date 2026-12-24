package com.microsoft.java.debug.core.adapter.tracing;

import static com.microsoft.java.debug.core.adapter.tracing.FakeDebuggee.fake;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.microsoft.java.debug.core.DebugEvent;
import com.microsoft.java.debug.core.DebugSettings;
import com.microsoft.java.debug.core.IBreakpoint;
import com.microsoft.java.debug.core.IEvaluatableBreakpoint;
import com.microsoft.java.debug.core.IMethodBreakpoint;
import com.microsoft.java.debug.core.IWatchpoint;
import com.microsoft.java.debug.core.JavaBreakpointLocation;
import com.microsoft.java.debug.core.adapter.BaseJdiTestCase;
import com.microsoft.java.debug.core.adapter.DebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IBreakpointManager;
import com.microsoft.java.debug.core.adapter.IDebugRequestHandler;
import com.microsoft.java.debug.core.adapter.IEvaluationProvider;
import com.microsoft.java.debug.core.adapter.ISourceLookUpProvider;
import com.microsoft.java.debug.core.adapter.ProviderContext;
import com.microsoft.java.debug.core.adapter.handler.EvaluateRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.InlineValuesRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.RestartFrameHandler;
import com.microsoft.java.debug.core.adapter.handler.SetBreakpointsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.SetDataBreakpointsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.SetFunctionBreakpointsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.ThreadsRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.VariablesRequestHandler;
import com.microsoft.java.debug.core.adapter.variables.StackFrameReference;
import com.microsoft.java.debug.core.adapter.variables.VariableProxy;
import com.microsoft.java.debug.core.protocol.Events;
import com.microsoft.java.debug.core.protocol.IProtocolServer;
import com.microsoft.java.debug.core.protocol.Messages.Response;
import com.microsoft.java.debug.core.protocol.Requests;
import com.microsoft.java.debug.core.protocol.Requests.Arguments;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.microsoft.java.debug.core.protocol.Responses;
import com.microsoft.java.debug.core.protocol.Types;
import com.sun.jdi.Location;
import com.sun.jdi.Method;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.event.AccessWatchpointEvent;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.request.EventRequest;

/**
 * The recording must have ended before the debugger runs code of the program or changes its stack, and an
 * ordinary breakpoint must not end it. The tests ask at that moment whether the recording is still running.
 * The variables come from a real JVM that is stopped at a breakpoint.
 */
public class DebuggerOperationsTest extends BaseJdiTestCase {
    private static final TracingConfiguration CONFIGURATION =
            TracingConfiguration.of(new String[] {"no.such.package.*"}, new String[0]);

    private final FakeDebuggee debuggee = new FakeDebuggee();
    private final List<Events.TracingStateEvent> tracingEvents = new CopyOnWriteArrayList<>();
    /** One entry per evaluation or removed frame: whether the recording was still running when it began. */
    private final BlockingQueue<Boolean> recordingDuringOperation = new LinkedBlockingQueue<>();
    private final EventRequest breakpointRequest =
            fake(EventRequest.class, (proxy, method, args) -> IBreakpoint.REQUEST_TYPE_LINE);
    private Object breakpoint;
    private DebugAdapterContext context;

    @Before
    public void createContext() {
        IEvaluationProvider engine = fake(IEvaluationProvider.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "isInEvaluation":
                    return false;
                case "evaluateForBreakpoint":
                    recordingDuringOperation.add(context.getTracingService().isRecording());
                    return new CompletableFuture<>();
                default:
                    recordingDuringOperation.add(context.getTracingService().isRecording());
                    CompletableFuture<Object> failed = new CompletableFuture<>();
                    failed.completeExceptionally(new IllegalStateException("no evaluation in this test"));
                    return failed;
            }
        });
        ProviderContext providers = new ProviderContext();
        providers.registerProvider(IEvaluationProvider.class, engine);
        providers.registerProvider(ISourceLookUpProvider.class, fake(ISourceLookUpProvider.class,
                (proxy, method, args) -> new JavaBreakpointLocation[0]));
        IProtocolServer server = fake(IProtocolServer.class, (proxy, method, args) -> {
            if (args[0] instanceof Events.TracingStateEvent) {
                tracingEvents.add((Events.TracingStateEvent) args[0]);
            }
            return null;
        });
        IBreakpointManager breakpoints = fake(IBreakpointManager.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getBreakpoints":
                    return new IBreakpoint[] {(IBreakpoint) breakpoint};
                case "getMethodBreakpoints":
                    return new IMethodBreakpoint[] {(IMethodBreakpoint) breakpoint};
                case "getWatchpoints":
                    return new IWatchpoint[] {(IWatchpoint) breakpoint};
                default:
                    // setBreakpoints etc.: return the new breakpoints, here none.
                    return args[method.getName().equals("setBreakpoints") ? 1 : 0];
            }
        });
        context = new DebugAdapterContext(server, providers) {
            @Override
            public IBreakpointManager getBreakpointManager() {
                return breakpoints;
            }
        };
        context.setDebugSession(debuggee.session());
        assertTrue(context.getTracingService().start(CONFIGURATION));
    }

    @After
    public void endSession() {
        context.setDebugSession(null);
    }

    @Test(timeout = 20000)
    public void conditionalBreakpointEndsTheRecordingFirst() throws Exception {
        breakpoint = breakpointWith(IBreakpoint.class, true);
        Requests.SetBreakpointArguments arguments = new Requests.SetBreakpointArguments();
        arguments.source = new Types.Source("Demo.java", "/demo/Demo.java", 0);
        handle(new SetBreakpointsRequestHandler(), Command.SETBREAKPOINTS, arguments);
        hit(BreakpointEvent.class);
        assertStoppedBeforeTheEvaluation();
    }

    @Test(timeout = 20000)
    public void conditionalFunctionBreakpointEndsTheRecordingFirst() throws Exception {
        breakpoint = breakpointWith(IMethodBreakpoint.class, true);
        handle(new SetFunctionBreakpointsRequestHandler(), Command.SETFUNCTIONBREAKPOINTS,
                new Requests.SetFunctionBreakpointsArguments());
        hit(MethodEntryEvent.class);
        assertStoppedBeforeTheEvaluation();
    }

    @Test(timeout = 20000)
    public void conditionalDataBreakpointEndsTheRecordingFirst() throws Exception {
        breakpoint = breakpointWith(IWatchpoint.class, true);
        handle(new SetDataBreakpointsRequestHandler(), Command.SETDATABREAKPOINTS,
                new Requests.SetDataBreakpointsArguments());
        hit(AccessWatchpointEvent.class);
        assertStoppedBeforeTheEvaluation();
    }

    @Test(timeout = 20000)
    public void ordinaryBreakpointKeepsTheRecording() {
        breakpoint = breakpointWith(IBreakpoint.class, false);
        Requests.SetBreakpointArguments arguments = new Requests.SetBreakpointArguments();
        arguments.source = new Types.Source("Demo.java", "/demo/Demo.java", 0);
        handle(new SetBreakpointsRequestHandler(), Command.SETBREAKPOINTS, arguments);
        hit(BreakpointEvent.class);
        assertTrue(context.getTracingService().isRecording());
        assertTrue(recordingDuringOperation.isEmpty());
    }

    @Test(timeout = 20000)
    public void expressionEndsTheRecordingFirst() throws Exception {
        Requests.EvaluateArguments arguments = new Requests.EvaluateArguments();
        arguments.expression = "strList.size()";
        arguments.context = "repl";
        arguments.frameId = context.getRecyclableIdPool().addObject(1L, new StackFrameReference(thread(), 0));
        try {
            new EvaluateRequestHandler().handle(Command.EVALUATE, arguments, new Response(), context).join();
        } catch (RuntimeException e) {
            // The fake engine does not evaluate anything.
        }
        assertStoppedBeforeTheEvaluation();
    }

    @Test(timeout = 20000)
    public void restartFrameEndsTheRecordingFirst() throws Exception {
        restartFrame(2);
        assertStoppedBefore("restart_frame");
    }

    @Test(timeout = 20000)
    public void frameThatCannotBeRestartedKeepsTheRecording() {
        // The bottom frame of a thread cannot be restarted.
        restartFrame(1);
        assertTrue(recordingDuringOperation.isEmpty());
        assertTrue(context.getTracingService().isRecording());
    }

    /** Restarts the top frame of a thread. The thread refuses to remove it, so the handler reports an error. */
    private void restartFrame(int frameCount) {
        List<StackFrame> frames = new ArrayList<>();
        ThreadReference thread = fake(ThreadReference.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "uniqueID":
                    return 1L;
                case "frameCount":
                    return frameCount;
                case "frames":
                    return frames;
                case "popFrames":
                    recordingDuringOperation.add(context.getTracingService().isRecording());
                    throw new IllegalStateException("no real stack in this test");
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        });
        Method javaMethod = fake(Method.class, (proxy, method, args) -> false);
        Location location = fake(Location.class, (proxy, method, args) -> javaMethod);
        for (int i = 0; i < frameCount; i++) {
            frames.add(fake(StackFrame.class, (proxy, method, args) ->
                    "thread".equals(method.getName()) ? thread : location));
        }
        Requests.RestartFrameArguments arguments = new Requests.RestartFrameArguments();
        arguments.frameId = context.getRecyclableIdPool().addObject(1L, new StackFrameReference(thread, 0));
        try {
            handle(new RestartFrameHandler(), Command.RESTARTFRAME, arguments);
            fail("The frame cannot be restarted.");
        } catch (CompletionException e) {
            // Expected.
        }
    }

    @Test(timeout = 20000)
    public void continueKeepsTheRecordingIfTheThreadStoppedForTheUser() throws Exception {
        assertEquals("nothing to resume", 0, continueThread(0, false));
        // The state is a leftover, e.g. of a second click on Continue.
        assertEquals("nothing to resume", 0, continueThread(0, true));
        assertTrue(context.getTracingService().isRecording());
        assertEquals(1, continueThread(1, true));
        assertEquals(Boolean.TRUE, recordingDuringOperation.poll());
        assertFalse("Continue clears the state.", context.getThreadCache().isStoppedForClient(1));
        assertTrue(context.getTracingService().isRecording());
    }

    @Test(timeout = 20000)
    public void continueEndsTheRecordingIfTheThreadDidNotStopForTheUser() throws Exception {
        assertEquals(1, continueThread(1, false));
        assertStoppedBefore("unsafe_resume");
    }

    @Test(timeout = 20000)
    public void continueEndsTheRecordingIfTheThreadIsSuspendedTwice() throws Exception {
        assertEquals(2, continueThread(2, true));
        assertStoppedBefore("unsafe_resume");
    }

    /** Returns how often the thread was resumed. */
    private int continueThread(int suspendCount, boolean stoppedForUser) {
        int[] remaining = {suspendCount};
        ThreadReference thread = fake(ThreadReference.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "uniqueID":
                    return 1L;
                case "suspendCount":
                    return remaining[0];
                case "resume":
                    recordingDuringOperation.add(context.getTracingService().isRecording());
                    remaining[0]--;
                    return null;
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        });
        context.getThreadCache().resetThreads(Collections.singletonList(thread));
        context.getThreadCache().setThreadStoppedReason(1, stoppedForUser ? "pause" : null);
        Requests.ContinueArguments arguments = new Requests.ContinueArguments();
        arguments.threadId = 1;
        handle(new ThreadsRequestHandler(), Command.CONTINUE, arguments);
        return suspendCount - remaining[0];
    }

    @Test(timeout = 20000)
    public void variablesViewRunsNoCodeDuringARecording() {
        assertTrue(DebugSettings.getCurrent().showLogicalStructure);
        assertTrue(DebugSettings.getCurrent().showToString);

        List<Types.Variable> variables = localVariables();
        Types.Variable list = find(variables, "strList");
        assertTrue("No method of the program may run.", recordingDuringOperation.isEmpty());
        assertTrue(context.getTracingService().isRecording());
        assertTrue(list.value, list.value.startsWith("ArrayList@"));
        assertFalse(list.value, list.value.contains("size="));
        assertTrue("No toString() button.", variables.stream()
                .noneMatch(variable -> variable.presentationHint != null && variable.presentationHint.lazy));
        // The list can still be expanded. It shows its fields.
        List<Types.Variable> content = variables(list.variablesReference);
        assertTrue(find(content, "elementData").variablesReference > 0);
        assertEquals("2", find(content, "size").value);
        assertTrue(recordingDuringOperation.isEmpty());

        // Without a recording, the view works as before.
        context.getTracingService().stop();
        localVariables();
        assertFalse(recordingDuringOperation.isEmpty());
    }

    @Test(timeout = 20000)
    public void inlineValuesDoNotMakeVsCodeEvaluateDuringARecording() {
        Requests.InlineVariable ownField = new Requests.InlineVariable();
        ownField.expression = "i";
        ownField.declaringClass = "VariableTest";
        Requests.InlineVariable otherField = new Requests.InlineVariable();
        otherField.expression = "size";
        otherField.declaringClass = "java.util.ArrayList";

        Types.Variable[] duringRecording = inlineValues(ownField, otherField);
        assertEquals("19099", duringRecording[0].value);
        // VS Code sends an evaluate request for every variable without a value.
        assertEquals("<not evaluated while recording>", duringRecording[1].value);
        assertTrue(recordingDuringOperation.isEmpty());
        assertTrue(context.getTracingService().isRecording());

        context.getTracingService().stop();
        assertEquals(null, inlineValues(ownField, otherField)[1]);
    }

    private Types.Variable[] inlineValues(Requests.InlineVariable... variables) {
        context.getStackFrameManager().reloadStackFrames(thread());
        Requests.InlineValuesArguments arguments = new Requests.InlineValuesArguments();
        arguments.frameId = context.getRecyclableIdPool().addObject(1L, new StackFrameReference(thread(), 0));
        arguments.variables = variables;
        Response response = new InlineValuesRequestHandler()
                .handle(Command.INLINEVALUES, arguments, new Response(), context).join();
        return ((Responses.InlineValuesResponse) response.body).variables;
    }

    private void assertStoppedBeforeTheEvaluation() throws InterruptedException {
        assertStoppedBefore("debugger_evaluation");
    }

    private void assertStoppedBefore(String reason) throws InterruptedException {
        assertEquals(Boolean.FALSE, recordingDuringOperation.poll(5, TimeUnit.SECONDS));
        while (tracingEvents.size() < 2) {
            Thread.sleep(1);
        }
        assertEquals(2, tracingEvents.size());
        assertTrue(tracingEvents.get(0).recording);
        assertFalse(tracingEvents.get(1).recording);
        assertEquals(reason, tracingEvents.get(1).reason);
    }

    private void handle(IDebugRequestHandler handler, Command command, Arguments arguments) {
        handler.handle(command, arguments, new Response(), context).join();
    }

    private Object breakpointWith(Class<?> type, boolean condition) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type, IEvaluatableBreakpoint.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "requests":
                            return Collections.singletonList(breakpointRequest);
                        case "containsEvaluatableExpression":
                        case "containsConditionalExpression":
                            return condition;
                        case "className":
                            return "demo.Demo";
                        case "methodName":
                            return "run";
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    private <T extends Event> void hit(Class<T> eventType) {
        ThreadReference thread = fake(ThreadReference.class, (proxy, method, args) -> 1L);
        DebugEvent debugEvent = new DebugEvent();
        debugEvent.eventSet = fake(EventSet.class, (proxy, method, args) -> 1);
        debugEvent.event = fake(eventType, (proxy, method, args) -> {
            switch (method.getName()) {
                case "request":
                    return breakpointRequest;
                case "thread":
                    return thread;
                case "method":
                    return FakeDebuggee.method("run");
                case "location":
                    return fake(Location.class, (p, m, a) ->
                            fake(ReferenceType.class, (p2, m2, a2) -> "demo.Demo"));
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        });
        debuggee.events.onNext(debugEvent);
    }

    private static ThreadReference thread() {
        return staticBreakpointEvent.thread();
    }

    private List<Types.Variable> localVariables() {
        StackFrameReference frame = new StackFrameReference(thread(), 0);
        context.getStackFrameManager().reloadStackFrames(thread());
        return variables(context.getRecyclableIdPool().addObject(thread().uniqueID(),
                new VariableProxy(thread(), "Local", frame, null, null)));
    }

    private List<Types.Variable> variables(int reference) {
        Requests.VariablesArguments arguments = new Requests.VariablesArguments();
        arguments.variablesReference = reference;
        Response response = new VariablesRequestHandler()
                .handle(Command.VARIABLES, arguments, new Response(), context).join();
        return Arrays.asList(((Responses.VariablesResponseBody) response.body).variables);
    }

    private static Types.Variable find(List<Types.Variable> variables, String name) {
        return variables.stream().filter(variable -> name.equals(variable.name)).findFirst()
                .orElseThrow(() -> new AssertionError(name + " not found"));
    }
}
