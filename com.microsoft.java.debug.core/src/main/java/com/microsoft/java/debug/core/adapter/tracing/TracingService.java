package com.microsoft.java.debug.core.adapter.tracing;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.DebugEvent;
import com.microsoft.java.debug.core.IDebugSession;
import com.sun.jdi.Method;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.event.ThreadDeathEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.MethodEntryRequest;
import com.sun.jdi.request.MethodExitRequest;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.context.Context;
import io.reactivex.disposables.Disposable;

/**
 * Owns the tracing lifecycle of one debug session.
 * This is the single source of truth for whether tracing is active.
 *
 * <p>START/STOP run on the DAP request thread, JDI events on the EventHub thread. {@link #stateLock} and
 * {@link Lifecycle} coordinate them: while STARTING or STOPPING, only that operation may touch the recording, so it
 * can do slow work (JDI requests, export) without holding the lock. While RECORDING, every access needs the lock.
 */
public class TracingService {
    /** Marks a JDI request as created by ExplorViz tracing (not by the normal debugger). */
    public static final String TRACING_PROPERTY = "explorviz.tracing";
    /** The recording generation a JDI request belongs to. */
    public static final String GENERATION_PROPERTY = "explorviz.generation";

    /** Java method FQN (package.Class.method); the collector derives the class and file from it. */
    static final AttributeKey<String> CODE_FUNCTION_NAME = AttributeKey.stringKey("code.function.name");
    /** false: the method end was observed. true: the span had to be ended without it. */
    static final AttributeKey<Boolean> PARTIAL_END = AttributeKey.booleanKey("explorviz.partial_end");
    /** Why a span was ended without an observed method end (only set when partial_end is true). */
    static final AttributeKey<String> PARTIAL_END_REASON = AttributeKey.stringKey("explorviz.partial_end_reason");
    static final String REASON_STACK_MISMATCH = "stack_mismatch";
    static final String REASON_THREAD_TERMINATED = "thread_terminated";

    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);

    /** The phases of a recording. */
    private enum Lifecycle {
        /** No recording. */
        IDLE,
        /** start() prepares a recording and is the only one that may access it. Events are ignored. */
        STARTING,
        /** Events change the recording (always under stateLock). */
        RECORDING,
        /** stop() cleans up and is the only one that may access the recording. Events are ignored. */
        STOPPING
    }

    // Guards lifecycle and currentRecording, and the content of the recording while RECORDING.
    // Never hold it during slow work, because the EventHub thread needs it for every method event.
    private final Object stateLock = new Object();
    private Lifecycle lifecycle = Lifecycle.IDLE;

    // Session-specific: survives STOP.
    private final IDebugSession debugSession;
    private final String debugRunId;
    private final Supplier<TelemetryExporter> telemetryFactory;
    private long recordingGenerationCounter = 0;
    private Disposable eventSubscription;
    // OpenTelemetry SDK, created at the first START and kept until the session ends.
    private TelemetryExporter telemetry;

    // Recording-specific: null when idle.
    private RecordingState currentRecording;

    public TracingService(IDebugSession debugSession, String debugRunId, TelemetrySettings telemetrySettings) {
        this(debugSession, debugRunId, () -> new TelemetryExporter(
                telemetrySettings != null ? telemetrySettings : TelemetrySettings.defaults(), debugRunId));
    }

    /** Lets tests replace the exporter. */
    TracingService(IDebugSession debugSession, String debugRunId, Supplier<TelemetryExporter> telemetryFactory) {
        this.debugSession = debugSession;
        this.debugRunId = debugRunId;
        this.telemetryFactory = telemetryFactory;
        // One subscription for the whole session. Outside of a recording, the events are ignored.
        this.eventSubscription = debugSession.getEventHub().events()
                .subscribe(this::onDebugEvent, this::onEventHubError, this::onEventHubCompleted);
    }

    /**
     * Starts a new recording with the given filters.
     * If anything fails, the partly created JDI requests are removed again and the error is thrown.
     *
     * @return false if a recording is already running, or is still being started or stopped.
     */
    public boolean start(TracingConfiguration configuration) {
        RecordingState recording;
        synchronized (stateLock) {
            if (lifecycle != Lifecycle.IDLE) {
                return false;
            }
            lifecycle = Lifecycle.STARTING;
            recording = new RecordingState(++recordingGenerationCounter, configuration);
            currentRecording = recording;
        }

        TelemetryExporter exporter;
        try {
            exporter = getOrCreateTelemetry();
            createRequests(recording);
            for (EventRequest request : recording.ownedRequests) {
                request.enable();
            }
        } catch (RuntimeException | Error e) {
            try {
                deleteRequests(recording);
            } finally {
                becomeIdle();
            }
            throw e;
        }

        int requestCount = recording.ownedRequests.size();
        synchronized (stateLock) {
            lifecycle = Lifecycle.RECORDING;
        }
        logger.info(String.format("ExplorViz tracing started: debugRunId=%s, generation=%d, includes=%s, excludes=%s, "
                + "requests=%d, service=%s, export=%s",
                debugRunId, recording.generation, configuration.getIncludes(), configuration.getExcludes(),
                requestCount, exporter.getServiceName(), exporter.getEndpoint()));
        return true;
    }

    /**
     * Stops the current recording and removes its JDI requests.
     *
     * @return false if there is no running recording, or if it is already being stopped.
     */
    public boolean stop() {
        RecordingState recording;
        synchronized (stateLock) {
            if (lifecycle != Lifecycle.RECORDING) {
                return false;
            }
            // From here on, onDebugEvent() ignores the recording's events.
            lifecycle = Lifecycle.STOPPING;
            recording = currentRecording;
        }

        try {
            deleteRequests(recording);
            // Later (M3.2): end the spans that are still open and flush the OpenTelemetry SDK.
            long openSpans = recording.spanStacks.values().stream().mapToLong(Deque::size).sum();
            logger.info(String.format("ExplorViz tracing stopped: debugRunId=%s, generation=%d, "
                    + "spans started=%d, ended=%d (partial=%d), still open=%d, invalid threads=%d",
                    debugRunId, recording.generation, recording.startedSpans, recording.endedSpans,
                    recording.partialSpans, openSpans, recording.invalidThreadIds.size()));
        } finally {
            becomeIdle();
        }
        return true;
    }

    /** Ends STARTING or STOPPING: the recording is gone and a new one may start. */
    private void becomeIdle() {
        synchronized (stateLock) {
            currentRecording = null;
            lifecycle = Lifecycle.IDLE;
        }
    }

    public boolean isRecording() {
        synchronized (stateLock) {
            return lifecycle == Lifecycle.RECORDING;
        }
    }

    public String getDebugRunId() {
        return debugRunId;
    }

    /**
     * Stops recording and ends the EventHub subscription. Called when the debug session ends or is replaced.
     * Later (M3.3): also handle a session that ends while a recording is being started or stopped.
     */
    public void dispose() {
        stop();
        if (eventSubscription != null) {
            eventSubscription.dispose();
            eventSubscription = null;
        }
        if (telemetry != null) {
            // Exports the spans that are still waiting. Flushing at STOP comes with M3.2.
            telemetry.shutdown();
            telemetry = null;
        }
    }

    // ---- OpenTelemetry ----

    private TelemetryExporter getOrCreateTelemetry() {
        if (telemetry == null) {
            telemetry = telemetryFactory.get();
        }
        return telemetry;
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

    /**
     * Runs on the EventHub thread for every JDI event, also the normal debugger's events.
     * It never changes debugEvent.shouldResume: the EventHub decides when to resume.
     */
    private void onDebugEvent(DebugEvent debugEvent) {
        try {
            Event event = debugEvent.event;
            if (event instanceof MethodEntryEvent || event instanceof MethodExitEvent
                    || event instanceof ThreadDeathEvent) {
                onRecordingEvent(event);
            }
            // Later (M3.3): VMDeathEvent / VMDisconnectEvent.
        } catch (Exception e) {
            // An exception here would end the subscription, so log it and keep going.
            logger.log(Level.WARNING, "ExplorViz tracing could not handle " + debugEvent.event, e);
        }
    }

    /**
     * Handles an event that can change the recording. The checks and the change are in the same synchronized block,
     * so STOP cannot come between them.
     */
    private void onRecordingEvent(Event event) {
        synchronized (stateLock) {
            if (lifecycle != Lifecycle.RECORDING) {
                return;
            }
            RecordingState recording = currentRecording;
            if (event instanceof ThreadDeathEvent) {
                // Thread events do not come from tracing requests, so there is no ownership check.
                onThreadDeath(recording, (ThreadDeathEvent) event);
            } else if (isOwnedBy(recording, event.request())) {
                if (event instanceof MethodEntryEvent) {
                    onMethodEntry(recording, (MethodEntryEvent) event);
                } else {
                    onMethodExit(recording, (MethodExitEvent) event);
                }
            }
        }
    }

    /**
     * A selected method was entered: start a span whose parent is the span on top of the thread's stack
     * (or a root span if the stack is empty), and push it.
     * Runs synchronously on the EventHub thread, so the events of a thread are handled in their order.
     */
    private void onMethodEntry(RecordingState recording, MethodEntryEvent event) {
        long threadId = event.thread().uniqueID();
        if (recording.invalidThreadIds.contains(threadId)) {
            return;
        }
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
     * Then pop it and end its span. Otherwise the stack is inconsistent (see handleStackMismatch).
     */
    private void onMethodExit(RecordingState recording, MethodExitEvent event) {
        long threadId = event.thread().uniqueID();
        if (recording.invalidThreadIds.contains(threadId)) {
            return;
        }
        Method method = event.method();
        Deque<ActiveInvocation> stack = recording.spanStacks.get(threadId);

        if (stack == null || stack.isEmpty() || !stack.peek().method.equals(method)) {
            handleStackMismatch(recording, threadId, method, stack);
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
     * The exit does not match the top of the span stack, or the stack is empty. Before M4 this happens
     * after an exception, because a method that ends with an exception sends no MethodExitEvent.
     * The stack is not repaired by popping until a matching method is found (with recursion, that could be
     * a different call). Instead, all spans of the thread are ended as partial, and the thread's later
     * method events are ignored until it dies or the recording ends.
     */
    private void handleStackMismatch(RecordingState recording, long threadId, Method method,
            Deque<ActiveInvocation> stack) {
        logger.severe(String.format("ExplorViz tracing: method exit does not match the span stack, "
                + "the thread is no longer recorded: thread=%d, method=%s, stack=%s",
                threadId, functionName(method), describe(stack)));
        endRemainingSpans(recording, threadId, REASON_STACK_MISMATCH);
        recording.invalidThreadIds.add(threadId);
    }

    /**
     * A thread ended. Its span stack is expected to be empty (after M4). Remaining spans are ended
     * as partial, because their end could not be observed. Then the thread's state is removed.
     */
    private void onThreadDeath(RecordingState recording, ThreadDeathEvent event) {
        long threadId = event.thread().uniqueID();
        Deque<ActiveInvocation> stack = recording.spanStacks.get(threadId);
        if (stack != null && !stack.isEmpty()) {
            logger.warning(String.format("ExplorViz tracing: thread %d ended with %d open method call(s): %s",
                    threadId, stack.size(), describe(stack)));
            endRemainingSpans(recording, threadId, REASON_THREAD_TERMINATED);
        }
        recording.spanStacks.remove(threadId);
        recording.invalidThreadIds.remove(threadId);
    }

    /**
     * Ends all spans of a thread (innermost first) with explorviz.partial_end=true and the reason,
     * at the time of the observation. The status stays UNSET, because the cause is not known.
     */
    private static void endRemainingSpans(RecordingState recording, long threadId, String reason) {
        Deque<ActiveInvocation> stack = recording.spanStacks.remove(threadId);
        if (stack == null) {
            return;
        }
        while (!stack.isEmpty()) {
            Span span = stack.pop().span;
            span.setAttribute(PARTIAL_END, true);
            span.setAttribute(PARTIAL_END_REASON, reason);
            span.end();
            recording.endedSpans++;
            recording.partialSpans++;
        }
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
     * Accepts an event only if it comes from a request of this recording.
     * Events of the normal debugger and late events of an earlier recording are ignored.
     */
    private static boolean isOwnedBy(RecordingState recording, EventRequest request) {
        return request != null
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
