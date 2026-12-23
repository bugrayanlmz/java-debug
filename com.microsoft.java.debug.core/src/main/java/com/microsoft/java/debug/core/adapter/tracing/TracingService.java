package com.microsoft.java.debug.core.adapter.tracing;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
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
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.MethodEntryRequest;
import com.sun.jdi.request.MethodExitRequest;
import com.sun.jdi.request.VMDeathRequest;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadableSpan;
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
    static final String REASON_RECORDING_STOPPED = "recording_stopped";
    static final String REASON_VM_TERMINATED = "vm_terminated";
    /** The connection to the JVM ended without a VMDeathEvent, or the client disconnected. */
    public static final String REASON_VM_DISCONNECTED = "vm_disconnected";
    static final String REASON_EVENT_SUBSCRIPTION_FAILED = "event_subscription_failed";
    /** The debugger is about to run code of the program, e.g. for a Watch expression or a conditional breakpoint. */
    public static final String REASON_DEBUGGER_EVALUATION = "debugger_evaluation";
    /** The debugger is about to remove frames from a thread's stack, so a method can run again. */
    public static final String REASON_RESTART_FRAME = "restart_frame";
    /** The debugger is about to replace classes, which can also remove frames from the stacks. */
    public static final String REASON_HOT_CODE_REPLACE = "hot_code_replace";

    /** The result of {@link #stop()}. Except for NOT_RECORDING, the recording has ended in every case. */
    public enum StopResult {
        /** There was no running recording, or it is already being stopped. */
        NOT_RECORDING,
        /** Everything was cleaned up and all spans were exported. */
        STOPPED,
        /** Everything was cleaned up, but some spans were not exported (yet). */
        EXPORT_INCOMPLETE,
        /** The JDI requests could not be removed. A new recording cannot start in this debug session. */
        CLEANUP_FAILED
    }

    /** Is told when a recording has started or ended, so the client can show it. */
    public interface StateListener {
        /**
         * Not called when the debug session ends, because then the client resets its state anyway.
         *
         * @param reason why the recording ended, or null if it has started.
         */
        void onStateChanged(boolean recording, String reason);
    }

    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);

    /** The phases of a recording. */
    private enum Lifecycle {
        /** No recording. */
        IDLE,
        /** start() prepares a recording and is the only one that may access it. Events are ignored. */
        STARTING,
        /** Events change the recording (always under stateLock). */
        RECORDING,
        /** The cleanup runs and is the only one that may access the recording. Events are ignored. */
        STOPPING
    }

    /** How long STOP waits for the export. The debug adapter handles no other request in this time. */
    long exportTimeoutMillis = 5000;

    // Guards lifecycle and currentRecording, and the content of the recording while RECORDING.
    // Never hold it during slow work, because the EventHub thread needs it for every method event.
    private final Object stateLock = new Object();
    private Lifecycle lifecycle = Lifecycle.IDLE;
    // Set once, when the debug session ends. No recording can start afterwards.
    private boolean sessionTerminated = false;
    // Set if the debugger ran code of the program while start() was still working. start() then gives up.
    private boolean initializationCancelled = false;
    private String cancellationReason;

    // Session-specific: survives STOP.
    private final IDebugSession debugSession;
    private final String debugRunId;
    private final Supplier<TelemetryExporter> telemetryFactory;
    private final StateListener stateListener;
    // Keeps the notifications in order, so the last one always has the current state.
    private final Object notificationLock = new Object();
    private long recordingGenerationCounter = 0;
    private Disposable eventSubscription;
    // Cleans up when the session ends, so the EventHub thread does not have to wait for JDI or the export.
    // The thread is only created when it is needed.
    final ExecutorService cleanupExecutor = Executors.newSingleThreadExecutor(TracingService::newCleanupThread);
    // OpenTelemetry SDK, created at the first START and kept until the session ends.
    private TelemetryExporter telemetry;

    // Recording-specific: null when idle.
    private RecordingState currentRecording;

    /**
     * Creates the tracing service of one debug session. It does not record before {@link #start}.
     *
     * @param telemetryFactory creates the OpenTelemetry SDK of this session. Called once, at the first START.
     */
    public TracingService(IDebugSession debugSession, String debugRunId, Supplier<TelemetryExporter> telemetryFactory,
            StateListener stateListener) {
        this.debugSession = debugSession;
        this.debugRunId = debugRunId;
        this.telemetryFactory = telemetryFactory;
        this.stateListener = stateListener;
        // One subscription for the whole session. Outside of a recording, the events are ignored.
        this.eventSubscription = debugSession.getEventHub().events()
                .subscribe(this::onDebugEvent, this::onEventHubError, this::onEventHubCompleted);
    }

    /**
     * Starts a new recording with the given filters.
     * If anything fails, the partly created JDI requests are removed again and the error is thrown.
     *
     * @return false if a recording is already running, or is still being started or stopped,
     *         or if the debug session has ended (also if it ends while the recording is being started),
     *         or if stopForDebuggerOperation() cancelled the start.
     */
    public boolean start(TracingConfiguration configuration) {
        RecordingState recording;
        synchronized (stateLock) {
            if (sessionTerminated || lifecycle != Lifecycle.IDLE) {
                return false;
            }
            lifecycle = Lifecycle.STARTING;
            initializationCancelled = false;
            cancellationReason = null;
            recording = new RecordingState(++recordingGenerationCounter, configuration);
            currentRecording = recording;
        }

        TelemetryExporter exporter;
        try {
            exporter = getOrCreateTelemetry();
            recording.exportedSpansAtStart = exporter.getExportedSpans();
            createRequests(recording);
            for (EventRequest request : recording.ownedRequests) {
                request.enable();
            }
        } catch (RuntimeException | Error e) {
            finishTransition(recording, deleteRequests(recording));
            throw e;
        }

        int requestCount = recording.ownedRequests.size();
        boolean cancelled;
        String reason;
        synchronized (stateLock) {
            cancelled = sessionTerminated || initializationCancelled;
            reason = cancellationReason;
            if (!cancelled) {
                lifecycle = Lifecycle.RECORDING;
            }
        }
        if (cancelled) {
            // terminate() or stopForDebuggerOperation() was called in the meantime and left the cleanup to this method.
            finishTransition(recording, deleteRequests(recording));
            if (reason != null) {
                logger.info("ExplorViz tracing did not start: " + reason);
                notifyClient(reason);
            }
            return false;
        }
        logger.info(String.format("ExplorViz tracing started: debugRunId=%s, generation=%d, includes=%s, excludes=%s, "
                + "requests=%d, service=%s, export=%s",
                debugRunId, recording.generation, configuration.getIncludes(), configuration.getExcludes(),
                requestCount, exporter.getServiceName(), exporter.getEndpoint()));
        notifyClient(null);
        return true;
    }

    /**
     * Stops the current recording: removes its JDI requests, ends the open spans as partial and waits
     * (for a limited time) until the spans are exported. Must not be called on the EventHub thread.
     */
    public StopResult stop() {
        RecordingState recording;
        synchronized (stateLock) {
            if (lifecycle != Lifecycle.RECORDING) {
                return StopResult.NOT_RECORDING;
            }
            recording = beginStopping();
        }
        return cleanUp(recording, REASON_RECORDING_STOPPED);
    }

    /**
     * Ends the recording before the debugger runs code of the program or changes its stack. When this method returns,
     * the cutoff is set and later events are ignored, so the debugger operation can start immediately.
     * The cleanup runs in the background. Does not block, so it may be called on the EventHub thread.
     */
    public void stopForDebuggerOperation(String reason) {
        RecordingState recording;
        synchronized (stateLock) {
            if (lifecycle == Lifecycle.STARTING) {
                initializationCancelled = true;
                cancellationReason = reason;
                return;
            }
            if (lifecycle != Lifecycle.RECORDING) {
                // There is no recording, or it is already being stopped.
                return;
            }
            recording = beginStopping();
        }
        runInBackground(() -> cleanUp(recording, reason));
    }

    /**
     * Ends tracing because the debug session ends: finishes a running recording and releases the resources of the
     * session. Does not block, so it may be called on the EventHub thread. Only the first call has an effect.
     */
    public void terminate(String reason) {
        RecordingState recording = null;
        synchronized (stateLock) {
            if (sessionTerminated) {
                return;
            }
            sessionTerminated = true;
            if (lifecycle == Lifecycle.RECORDING) {
                recording = beginStopping();
            } else if (lifecycle != Lifecycle.IDLE && !currentRecording.cleanupFailed) {
                // start() or stop() is still working. It releases the resources when it is done.
                return;
            }
        }
        RecordingState openRecording = recording;
        runInBackground(() -> {
            if (openRecording != null) {
                // This also releases the resources at the end, because sessionTerminated is set.
                cleanUp(openRecording, reason);
            } else {
                releaseSessionResources();
            }
        });
    }

    private void runInBackground(Runnable cleanup) {
        try {
            cleanupExecutor.execute(cleanup);
        } catch (RejectedExecutionException e) {
            // Without the cleanup, the recording would stay in STOPPING and its spans would be lost.
            logger.log(Level.WARNING, "ExplorViz tracing: the cleanup executor is not available", e);
            newCleanupThread(cleanup).start();
        }
    }

    private static Thread newCleanupThread(Runnable cleanup) {
        Thread thread = new Thread(cleanup, "ExplorViz Tracing Cleanup");
        thread.setDaemon(true);
        return thread;
    }

    /**
     * Ends the recording phase. From here on, onDebugEvent() ignores the recording's events, and the
     * cutoff is the end time of all spans that are still open. The caller must hold stateLock.
     */
    private RecordingState beginStopping() {
        lifecycle = Lifecycle.STOPPING;
        currentRecording.cutoffMillis = System.currentTimeMillis();
        return currentRecording;
    }

    /**
     * Runs while STOPPING, without stateLock and not on the EventHub thread.
     * If one step fails, the next steps still run.
     */
    private StopResult cleanUp(RecordingState recording, String reason) {
        boolean requestsDeleted = false;
        boolean exported = false;
        try {
            requestsDeleted = deleteRequests(recording);
            endOpenSpans(recording, reason);
            exported = exportSpans(recording);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "ExplorViz tracing could not end or export all spans", e);
        } finally {
            logStopped(recording, reason, exported);
            finishTransition(recording, requestsDeleted);
            notifyClient(reason);
        }
        if (!requestsDeleted) {
            return StopResult.CLEANUP_FAILED;
        }
        return exported ? StopResult.STOPPED : StopResult.EXPORT_INCOMPLETE;
    }

    private void logStopped(RecordingState recording, String reason, boolean exported) {
        long openSpans = recording.spanStacks.values().stream().mapToLong(Deque::size).sum();
        logger.info(String.format("ExplorViz tracing stopped: debugRunId=%s, generation=%d, reason=%s, "
                + "spans started=%d, ended=%d (partial=%d), still open=%d, invalid threads=%d, "
                + "JDI requests left=%d, export=%s",
                debugRunId, recording.generation, reason, recording.startedSpans, recording.endedSpans,
                recording.partialSpans, openSpans, recording.invalidThreadIds.size(), recording.ownedRequests.size(),
                exported ? "complete" : "incomplete (missing spans=" + missingSpans(recording) + ")"));
    }

    /**
     * Returns true if all spans of the recording reached the collector. The batch processor does not report failed
     * exports, nor spans that it dropped because its queue was full, so the exported spans are counted.
     */
    private boolean exportSpans(RecordingState recording) {
        // If two flushes follow each other within microseconds, OpenTelemetry can answer the second one with the
        // result of the first one. So wait a moment and try again before spans are reported as missing.
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            if (!telemetry.flush(exportTimeoutMillis, TimeUnit.MILLISECONDS)) {
                break;
            }
            if (missingSpans(recording) == 0) {
                return true;
            }
        }
        return false;
    }

    /** The number of ended spans that have not been exported (yet). */
    private long missingSpans(RecordingState recording) {
        long exported = telemetry.getExportedSpans() - recording.exportedSpansAtStart;
        // Late spans of an earlier recording can be counted here too, if its STOP did not wait for them.
        return Math.max(0, recording.endedSpans - exported);
    }

    /**
     * Ends STARTING or STOPPING: the recording is gone and a new one may start.
     * If the session has ended in the meantime, this also releases its resources.
     */
    private void finishTransition(RecordingState recording, boolean requestsDeleted) {
        boolean release;
        synchronized (stateLock) {
            if (requestsDeleted) {
                currentRecording = null;
                lifecycle = Lifecycle.IDLE;
            } else {
                // Stay in this state: the events of the remaining requests are ignored and no new recording can start.
                // The JVM drops the requests when the debugger disconnects.
                recording.cleanupFailed = true;
            }
            release = sessionTerminated;
        }
        if (release) {
            releaseSessionResources();
        }
    }

    /**
     * Releases everything that belongs to the session. Runs once, after the cleanup of the last recording:
     * either in terminate(), or in the start() or stop() that was still working at that time.
     */
    private void releaseSessionResources() {
        try {
            if (eventSubscription != null) {
                eventSubscription.dispose();
            }
            if (telemetry != null) {
                telemetry.shutdown();
            }
        } finally {
            cleanupExecutor.shutdown();
        }
    }

    /** Tells the client the current state. Must not be called with stateLock. */
    private void notifyClient(String reason) {
        if (REASON_VM_TERMINATED.equals(reason) || REASON_VM_DISCONNECTED.equals(reason)) {
            return;
        }
        synchronized (notificationLock) {
            try {
                stateListener.onStateChanged(isRecording(), reason);
            } catch (RuntimeException e) {
                logger.log(Level.WARNING, "ExplorViz tracing could not notify the client", e);
            }
        }
    }

    public boolean isRecording() {
        synchronized (stateLock) {
            return lifecycle == Lifecycle.RECORDING;
        }
    }

    /** Returns true if a recording is running or about to start, so code that the debugger runs would end it. */
    public boolean isRecordingOrStarting() {
        synchronized (stateLock) {
            return lifecycle == Lifecycle.RECORDING || lifecycle == Lifecycle.STARTING;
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
     * One more request makes the JVM wait at its end.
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
            // SUSPEND_NONE: the application thread keeps running, method events never stop it.
            mark(entry, recording, EventRequest.SUSPEND_NONE);

            MethodExitRequest exit = manager.createMethodExitRequest();
            recording.ownedRequests.add(exit);
            applyFilters(includes.get(i), pairExcludes, exit::addClassFilter, exit::addClassExclusionFilter);
            mark(exit, recording, EventRequest.SUSPEND_NONE);
        }

        // Keeps the JVM alive at its very end until the EventHub has passed on all earlier events. Without this, the last
        // method events (all of them in a short program) are lost: JDI cannot look up their methods in a JVM that is gone.
        VMDeathRequest death = manager.createVMDeathRequest();
        recording.ownedRequests.add(death);
        mark(death, recording, EventRequest.SUSPEND_ALL);
    }

    private static void applyFilters(String include, List<String> excludes,
            Consumer<String> addClassFilter, Consumer<String> addClassExclusionFilter) {
        // The include filter first, so the JVM can reject a non-matching class early.
        addClassFilter.accept(include);
        for (String exclude : excludes) {
            addClassExclusionFilter.accept(exclude);
        }
    }

    private static void mark(EventRequest request, RecordingState recording, int suspendPolicy) {
        request.setSuspendPolicy(suspendPolicy);
        request.putProperty(TRACING_PROPERTY, Boolean.TRUE);
        request.putProperty(GENERATION_PROPERTY, recording.generation);
    }

    /** Returns false if the requests could not be deleted. */
    private boolean deleteRequests(RecordingState recording) {
        try {
            List<EventRequest> requests = new ArrayList<>(recording.ownedRequests);
            // Eclipse's JDI, which VS Code uses, cannot delete a VMDeathRequest. It throws an InternalError after it
            // has disabled the request. Disabling is enough: the JVM forgets the request then.
            List<EventRequest> onlyDisabled = new ArrayList<>(requests);
            onlyDisabled.removeIf(request -> !(request instanceof VMDeathRequest));
            requests.removeAll(onlyDisabled);
            if (!requests.isEmpty()) {
                debugSession.getVM().eventRequestManager().deleteEventRequests(requests);
            }
            onlyDisabled.forEach(EventRequest::disable);
        } catch (VMDisconnectedException e) {
            // The JVM is gone, so its requests are gone too.
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "ExplorViz tracing could not delete its JDI requests", e);
            return false;
        }
        recording.ownedRequests.clear();
        return true;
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
            } else if (event instanceof VMDeathEvent) {
                terminate(REASON_VM_TERMINATED);
            } else if (event instanceof VMDisconnectEvent) {
                // Without a VMDeathEvent before, e.g. if the process was killed.
                terminate(REASON_VM_DISCONNECTED);
            }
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
        endRemainingSpans(recording, threadId, REASON_STACK_MISMATCH, Span::end);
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
            endRemainingSpans(recording, threadId, REASON_THREAD_TERMINATED, Span::end);
        }
        recording.spanStacks.remove(threadId);
        recording.invalidThreadIds.remove(threadId);
    }

    /** Ends the open spans of all threads as partial, at the cutoff of the recording. */
    private static void endOpenSpans(RecordingState recording, String reason) {
        long cutoffNanos = TimeUnit.MILLISECONDS.toNanos(recording.cutoffMillis);
        for (Long threadId : new ArrayList<>(recording.spanStacks.keySet())) {
            Deque<ActiveInvocation> stack = recording.spanStacks.get(threadId);
            // Start times are more precise than the cutoff, so a span of the last millisecond can start after it.
            // The top span started last: no span of the thread may end before that time.
            long endNanos = stack.isEmpty() ? cutoffNanos : Math.max(cutoffNanos, startNanos(stack.peek().span));
            endRemainingSpans(recording, threadId, reason, span -> span.end(endNanos, TimeUnit.NANOSECONDS));
        }
    }

    private static long startNanos(Span span) {
        return span instanceof ReadableSpan ? ((ReadableSpan) span).toSpanData().getStartEpochNanos() : 0;
    }

    /**
     * Ends all spans of a thread (innermost first) with explorviz.partial_end=true and the reason.
     * The status stays UNSET, because the cause is not known.
     *
     * @param endSpan ends one span, either now (the time of the observation) or at a given time.
     */
    private static void endRemainingSpans(RecordingState recording, long threadId, String reason,
            Consumer<Span> endSpan) {
        Deque<ActiveInvocation> stack = recording.spanStacks.remove(threadId);
        if (stack == null) {
            return;
        }
        while (!stack.isEmpty()) {
            Span span = stack.pop().span;
            span.setAttribute(PARTIAL_END, true);
            span.setAttribute(PARTIAL_END_REASON, reason);
            endSpan.accept(span);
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
     * Returns true if the event comes from a JDI request of ExplorViz tracing.
     * The handlers of the normal debugger must ignore such an event.
     */
    public static boolean isTracingEvent(Event event) {
        return event.request() != null && isTracingRequest(event.request());
    }

    /** Returns true if ExplorViz tracing created the request, so only ExplorViz tracing may delete it. */
    public static boolean isTracingRequest(EventRequest request) {
        return Boolean.TRUE.equals(request.getProperty(TRACING_PROPERTY));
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

    /** After an error, no more events arrive. */
    private void onEventHubError(Throwable error) {
        if (error instanceof VMDisconnectedException) {
            // The EventHub ends this way at every normal end of the JVM.
            terminate(REASON_VM_DISCONNECTED);
        } else {
            logger.log(Level.SEVERE, "ExplorViz tracing receives no more events", error);
            terminate(REASON_EVENT_SUBSCRIPTION_FAILED);
        }
    }

    private void onEventHubCompleted() {
        // The EventHub was closed, because the debugger ends the session.
        terminate(REASON_VM_DISCONNECTED);
    }
}
