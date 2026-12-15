package com.microsoft.java.debug.core.adapter.tracing;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.stream.Collectors;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.DebugEvent;
import com.microsoft.java.debug.core.IDebugSession;
import com.sun.jdi.Method;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.MethodEntryRequest;
import com.sun.jdi.request.MethodExitRequest;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.context.Context;
import io.reactivex.disposables.Disposable;

/**
 * Owns the tracing lifecycle of one debug session.
 * This is the single source of truth for whether tracing is active.
 */
public class TracingService {
    /** Marks a JDI request as created by ExplorViz tracing (not by the normal debugger). */
    public static final String TRACING_PROPERTY = "explorviz.tracing";
    /** The recording generation a JDI request belongs to. */
    public static final String GENERATION_PROPERTY = "explorviz.generation";

    /** Java method FQN (package.Class.method); the collector derives the class and file from it. */
    static final AttributeKey<String> CODE_FUNCTION_NAME = AttributeKey.stringKey("code.function.name");
    /** false: the method end was observed. true (M2.4/M3): the span had to be ended without it. */
    static final AttributeKey<Boolean> PARTIAL_END = AttributeKey.booleanKey("explorviz.partial_end");

    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);

    // Session-specific: survives STOP.
    private final IDebugSession debugSession;
    private final String debugRunId;
    private final TelemetrySettings telemetrySettings;
    private long recordingGenerationCounter = 0;
    private Disposable eventSubscription;
    // OpenTelemetry SDK, created at the first START and kept until the session ends.
    private TelemetryExporter telemetry;

    // Recording-specific: null when idle.
    private RecordingState currentRecording;

    public TracingService(IDebugSession debugSession, String debugRunId, TelemetrySettings telemetrySettings) {
        this.debugSession = debugSession;
        this.debugRunId = debugRunId;
        this.telemetrySettings = telemetrySettings != null ? telemetrySettings : TelemetrySettings.defaults();
    }

    /**
     * Starts a new recording with the given filters.
     * If anything fails, the partly created JDI requests are removed again.
     */
    public synchronized void start(TracingConfiguration configuration) {
        if (currentRecording != null) {
            throw new IllegalStateException("Tracing is already active.");
        }
        RecordingState recording = new RecordingState(++recordingGenerationCounter, configuration);
        try {
            createTelemetryIfNeeded();
            subscribeToEventHub();
            createRequests(recording);
            currentRecording = recording;
            for (EventRequest request : recording.ownedRequests) {
                request.enable();
            }
        } catch (RuntimeException e) {
            currentRecording = null;
            deleteRequests(recording);
            throw e;
        }
        logger.info(String.format("ExplorViz tracing started: debugRunId=%s, generation=%d, includes=%s, excludes=%s, "
                + "requests=%d, service=%s, export=%s",
                debugRunId, recording.generation, configuration.getIncludes(), configuration.getExcludes(),
                recording.ownedRequests.size(), telemetrySettings.serviceName, telemetry.getEndpoint()));
    }

    /**
     * Stops the current recording and removes its JDI requests. Does nothing when idle.
     */
    public synchronized void stop() {
        RecordingState recording = currentRecording;
        if (recording == null) {
            return;
        }
        currentRecording = null;
        deleteRequests(recording);
        // Later (M3): end the spans that are still open and flush the OpenTelemetry SDK.
        long openSpans = recording.spanStacks.values().stream().mapToLong(Deque::size).sum();
        logger.info(String.format("ExplorViz tracing stopped: debugRunId=%s, generation=%d, "
                + "spans started=%d, ended=%d, still open=%d",
                debugRunId, recording.generation, recording.startedSpans, recording.endedSpans, openSpans));
    }

    public synchronized boolean isRecording() {
        return currentRecording != null;
    }

    public String getDebugRunId() {
        return debugRunId;
    }

    /**
     * Stops recording and ends the EventHub subscription. Called when the debug session ends or is replaced.
     */
    public synchronized void dispose() {
        stop();
        if (eventSubscription != null) {
            eventSubscription.dispose();
            eventSubscription = null;
        }
        if (telemetry != null) {
            // Exports the spans that are still waiting. Complete flushing at STOP comes with M3.
            telemetry.shutdown();
            telemetry = null;
        }
    }

    // ---- OpenTelemetry ----

    private void createTelemetryIfNeeded() {
        if (telemetry == null) {
            telemetry = new TelemetryExporter(telemetrySettings, debugRunId);
        }
    }

    // ---- JDI requests ----

    /**
     * Creates one MethodEntry/MethodExit request pair per include filter.
     * JDI combines several addClassFilter() calls on one request with AND, so each include needs its own pair.
     * A pair also excludes the includes of all earlier pairs, so a class that matches several includes
     * is reported only once (by the first matching pair).
     */
    private void createRequests(RecordingState recording) {
        EventRequestManager manager = debugSession.getVM().eventRequestManager();
        List<String> includes = recording.configuration.getIncludes();
        List<String> excludes = recording.configuration.getExcludes();

        for (int i = 0; i < includes.size(); i++) {
            List<String> pairExcludes = new ArrayList<>(includes.subList(0, i));
            pairExcludes.addAll(excludes);

            MethodEntryRequest entry = manager.createMethodEntryRequest();
            recording.ownedRequests.add(entry);
            applyFilters(includes.get(i), pairExcludes, entry::addClassFilter, entry::addClassExclusionFilter);
            mark(entry, recording);

            MethodExitRequest exit = manager.createMethodExitRequest();
            recording.ownedRequests.add(exit);
            applyFilters(includes.get(i), pairExcludes, exit::addClassFilter, exit::addClassExclusionFilter);
            mark(exit, recording);
        }
    }

    private static void applyFilters(String include, List<String> excludes,
            Consumer<String> addClassFilter, Consumer<String> addClassExclusionFilter) {
        // The include filter first, so the JVM can reject a non-matching class early.
        addClassFilter.accept(include);
        for (String exclude : excludes) {
            addClassExclusionFilter.accept(exclude);
        }
    }

    private static void mark(EventRequest request, RecordingState recording) {
        // SUSPEND_NONE: the application thread keeps running, tracing never stops it.
        request.setSuspendPolicy(EventRequest.SUSPEND_NONE);
        request.putProperty(TRACING_PROPERTY, Boolean.TRUE);
        request.putProperty(GENERATION_PROPERTY, recording.generation);
    }

    private void deleteRequests(RecordingState recording) {
        if (recording.ownedRequests.isEmpty()) {
            return;
        }
        try {
            debugSession.getVM().eventRequestManager().deleteEventRequests(new ArrayList<>(recording.ownedRequests));
        } catch (VMDisconnectedException e) {
            // The JVM is gone, so its requests are gone too.
        }
        recording.ownedRequests.clear();
    }

    // ---- Events from the EventHub ----

    private void subscribeToEventHub() {
        if (eventSubscription == null) {
            eventSubscription = debugSession.getEventHub().events()
                    .subscribe(this::onDebugEvent, this::onEventHubError, this::onEventHubCompleted);
        }
    }

    /**
     * Runs on the EventHub thread for every JDI event, also the normal debugger's events.
     * It never changes debugEvent.shouldResume: the EventHub decides when to resume.
     */
    private void onDebugEvent(DebugEvent debugEvent) {
        try {
            Event event = debugEvent.event;
            if (event instanceof MethodEntryEvent) {
                onMethodEntry((MethodEntryEvent) event);
            } else if (event instanceof MethodExitEvent) {
                onMethodExit((MethodExitEvent) event);
            }
            // Later: ThreadDeathEvent (M5), VMDeathEvent / VMDisconnectEvent (M3).
        } catch (Exception e) {
            // An exception here would end the subscription, so log it and keep going.
            logger.log(Level.WARNING, "ExplorViz tracing could not handle " + debugEvent.event, e);
        }
    }

    /**
     * A selected method was entered: start a span whose parent is the span on top of the thread's stack
     * (or a root span if the stack is empty), and push it.
     * Runs synchronously on the EventHub thread, so the events of a thread are handled in their order.
     */
    private synchronized void onMethodEntry(MethodEntryEvent event) {
        if (!isOwnedByCurrentRecording(event.request())) {
            return;
        }
        RecordingState recording = currentRecording;
        long threadId = event.thread().uniqueID();
        Method method = event.method();
        Deque<ActiveInvocation> stack = recording.spanStacks.computeIfAbsent(threadId, id -> new ArrayDeque<>());

        String functionName = functionName(method);
        // Set the parent explicitly instead of using the adapter thread's OpenTelemetry context.
        SpanBuilder builder = telemetry.getTracer().spanBuilder(functionName)
                .setAttribute(CODE_FUNCTION_NAME, functionName);
        if (stack.isEmpty()) {
            builder.setNoParent();
        } else {
            builder.setParent(Context.root().with(stack.peek().span));
        }
        stack.push(new ActiveInvocation(method, builder.startSpan()));
        recording.startedSpans++;

        logger.fine(String.format("ExplorViz trace ENTER %s thread=%d depth=%d", functionName, threadId, stack.size()));
    }

    /**
     * A selected method returned: the top of the thread's stack must be the same method.
     * Then pop it and end its span.
     */
    private synchronized void onMethodExit(MethodExitEvent event) {
        if (!isOwnedByCurrentRecording(event.request())) {
            return;
        }
        RecordingState recording = currentRecording;
        long threadId = event.thread().uniqueID();
        Method method = event.method();
        Deque<ActiveInvocation> stack = recording.spanStacks.get(threadId);

        if (stack == null || stack.isEmpty() || !stack.peek().method.equals(method)) {
            // M2.4 handles this case completely (stack_mismatch, invalid thread). For now only log it.
            logger.severe(String.format("ExplorViz tracing: method exit does not match the span stack: "
                    + "thread=%d, method=%s, stack=%s", threadId, functionName(method), describe(stack)));
            return;
        }

        ActiveInvocation invocation = stack.pop();
        invocation.span.setAttribute(PARTIAL_END, false);
        invocation.span.end();
        recording.endedSpans++;
        if (stack.isEmpty()) {
            recording.spanStacks.remove(threadId);
        }

        logger.fine(String.format("ExplorViz trace EXIT %s thread=%d depth=%d",
                functionName(method), threadId, stack.size()));
    }

    /**
     * The method name as the collector expects it: package.Class.method.
     * Nested classes use "." instead of "$" (Outer$Inner becomes Outer.Inner), because the collector
     * cuts the name at "$".
     */
    static String functionName(Method method) {
        return method.declaringType().name().replace('$', '.') + "." + method.name();
    }

    private static String describe(Deque<ActiveInvocation> stack) {
        if (stack == null || stack.isEmpty()) {
            return "[]";
        }
        // Top of the stack first.
        return stack.stream().map(invocation -> functionName(invocation.method))
                .collect(Collectors.joining(", ", "[", "]"));
    }

    /**
     * Accepts an event only if it comes from a request of the current recording.
     * Events of the normal debugger and late events of an earlier recording are ignored.
     */
    private boolean isOwnedByCurrentRecording(EventRequest request) {
        RecordingState recording = currentRecording;
        return recording != null
                && request != null
                && recording.ownedRequests.contains(request)
                && Long.valueOf(recording.generation).equals(request.getProperty(GENERATION_PROPERTY));
    }

    private void onEventHubError(Throwable error) {
        logger.fine("ExplorViz tracing: EventHub ended with " + error);
    }

    private void onEventHubCompleted() {
        logger.fine("ExplorViz tracing: EventHub completed");
    }
}
