package com.microsoft.java.debug.core.adapter.tracing;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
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
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.Location;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectCollectedException;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.LocatableEvent;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.event.ThreadDeathEvent;
import com.sun.jdi.event.ThreadStartEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.ExceptionRequest;
import com.sun.jdi.request.MethodEntryRequest;
import com.sun.jdi.request.MethodExitRequest;
import com.sun.jdi.request.VMDeathRequest;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.StatusCode;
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
    /** An exception occurred, but it is not certain which method calls it ends. */
    static final String REASON_EXCEPTION_RECONCILIATION_FAILED = "exception_reconciliation_failed";
    /** The JVM did not report the end of the method. The span ends when the method was no longer on the call stack. */
    static final String REASON_METHOD_EXIT_MISSING = "method_exit_missing";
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
    /** The debugger is about to resume a thread that may still have to wait until its call stack has been read. */
    public static final String REASON_UNSAFE_RESUME = "unsafe_resume";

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
            for (ThreadReference thread : debugSession.getVM().allThreads()) {
                addPlatformThread(recording, thread);
            }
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
     * One more request reports the exceptions of all classes, and another one makes the JVM wait at its end.
     */
    private void createRequests(RecordingState recording) {
        EventRequestManager manager = debugSession.getVM().eventRequestManager();
        List<String> includes = recording.configuration.getIncludes();

        for (int i = 0; i < includes.size(); i++) {
            List<String> pairExcludes = pairExcludes(recording.configuration, i);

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

        // Without class filters: an exception of a library can end recorded methods too. The thread has to wait, so its
        // call stack can be read before the exception changes it.
        ExceptionRequest exception = manager.createExceptionRequest(null, true, true);
        recording.ownedRequests.add(exception);
        mark(exception, recording, EventRequest.SUSPEND_EVENT_THREAD);

        // Keeps the JVM alive at its very end until the EventHub has passed on all earlier events. Without this, the last
        // method events (all of them in a short program) are lost: JDI cannot look up their methods in a JVM that is gone.
        VMDeathRequest death = manager.createVMDeathRequest();
        recording.ownedRequests.add(death);
        mark(death, recording, EventRequest.SUSPEND_ALL);
    }

    /** The exclude filters of the request pair for the include filter with this index. */
    private static List<String> pairExcludes(TracingConfiguration configuration, int index) {
        List<String> pairExcludes = new ArrayList<>(configuration.getIncludes().subList(0, index));
        pairExcludes.addAll(configuration.getExcludes());
        return pairExcludes;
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

    /** Deletes the requests that were only needed for this thread, if there are any. */
    private void deleteThreadRequests(RecordingState recording, long threadId) {
        List<EventRequest> requests = new ArrayList<>();
        PendingCatchObservation pending = recording.pendingCatchBreakpoints.remove(threadId);
        if (pending != null) {
            requests.add(pending.request);
        }
        List<EventRequest> handlerRequests = recording.failedThreads.remove(threadId);
        if (handlerRequests != null) {
            requests.addAll(handlerRequests);
        }
        if (requests.isEmpty()) {
            return;
        }
        try {
            debugSession.getVM().eventRequestManager().deleteEventRequests(requests);
            recording.ownedRequests.removeAll(requests);
        } catch (VMDisconnectedException e) {
            // The JVM is gone, so its requests are gone too.
        } catch (RuntimeException e) {
            // They are still in ownedRequests, so the end of the recording tries it again.
            logger.log(Level.WARNING, "ExplorViz tracing could not delete the JDI requests of thread " + threadId, e);
        }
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
                    || event instanceof ThreadStartEvent || event instanceof ThreadDeathEvent) {
                onRecordingEvent(event);
            } else if (event instanceof BreakpointEvent) {
                if (isTracingEvent(event)) {
                    onRecordingEvent(event);
                }
            } else if (event instanceof ExceptionEvent) {
                if (isTracingEvent(event)) {
                    try {
                        onRecordingEvent(event);
                    } finally {
                        releaseException(debugEvent);
                    }
                }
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
            // Thread events do not come from tracing requests, so there is no ownership check.
            if (event instanceof ThreadStartEvent) {
                addPlatformThread(recording, ((ThreadStartEvent) event).thread());
            } else if (event instanceof ThreadDeathEvent) {
                onThreadDeath(recording, (ThreadDeathEvent) event);
            } else if (isOwnedBy(recording, event.request())
                    && isPlatformThread(recording, ((LocatableEvent) event).thread())) {
                onOwnedEvent(recording, (LocatableEvent) event);
            }
        }
    }

    /**
     * Virtual threads are not recorded: their events must not change the recording. They are still debugged as usual.
     * Usually the thread is already known from its start, so the JVM is not asked at every event. It could not even
     * answer if the thread has ended in the meantime. Then an unknown thread is a virtual one, because their starts are not
     * reported.
     */
    private static boolean isPlatformThread(RecordingState recording, ThreadReference thread) {
        if (recording.platformThreadIds.contains(thread.uniqueID())) {
            return true;
        }
        if (VirtualThreads.isVirtual(thread, true)) {
            return false;
        }
        recording.platformThreadIds.add(thread.uniqueID());
        return true;
    }

    /**
     * Remembers a thread that exists at START or starts later. The debugger asks the JVM only for the starts of platform
     * threads, but the JDI of the JDK reports virtual threads too.
     */
    private static void addPlatformThread(RecordingState recording, ThreadReference thread) {
        if (!VirtualThreads.isVirtual(thread, false)) {
            recording.platformThreadIds.add(thread.uniqueID());
        }
    }

    private void onOwnedEvent(RecordingState recording, LocatableEvent event) {
        long threadId = event.thread().uniqueID();
        if (recording.invalidThreadIds.contains(threadId)) {
            return;
        }
        if (event instanceof BreakpointEvent) {
            onCatchBreakpoint(recording, (BreakpointEvent) event);
        } else if (recording.pendingCatchBreakpoints.containsKey(threadId)) {
            // The thread should have reached the catch block first, so the exception took another way.
            abandonThread(recording, threadId, "the thread did not reach the expected catch block");
        } else if (event instanceof MethodEntryEvent) {
            onMethodEntry(recording, (MethodEntryEvent) event);
        } else if (event instanceof ExceptionEvent) {
            onException(recording, (ExceptionEvent) event);
        } else {
            onMethodExit(recording, (MethodExitEvent) event);
        }
    }

    /**
     * A selected method was entered: start a span whose parent is the span on top of the thread's stack
     * (or a root span if the stack is empty), and push it.
     * Runs synchronously on the EventHub thread, so the events of a thread are handled in their order.
     */
    private void onMethodEntry(RecordingState recording, MethodEntryEvent event) {
        long threadId = event.thread().uniqueID();
        Method method = event.method();
        List<EventRequest> handlerRequests = recording.failedThreads.get(threadId);
        if (handlerRequests != null && !(handlerRequests.contains(event.request())
                && endCallsWithoutExit(recording, event))) {
            // This event does not suspend the thread, but the one from handlerRequests in the same event set does.
            // Or the thread is not recorded any more.
            return;
        }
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
     * Then pop it and end its span. Otherwise the stack is inconsistent. It is not repaired by popping until a matching
     * method is found: with recursion, that could be a different call.
     */
    private void onMethodExit(RecordingState recording, MethodExitEvent event) {
        long threadId = event.thread().uniqueID();
        if (recording.failedThreads.containsKey(threadId)) {
            return;
        }
        Method method = event.method();
        Deque<ActiveInvocation> stack = recording.spanStacks.get(threadId);

        if (stack == null || stack.isEmpty() || !stack.peek().method.equals(method)) {
            logger.severe(String.format("ExplorViz tracing: method exit does not match the span stack, "
                    + "the thread is no longer recorded: thread=%d, method=%s, stack=%s",
                    threadId, functionName(method), describe(stack)));
            invalidateThread(recording, threadId, REASON_STACK_MISMATCH);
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
     * An exception was thrown somewhere in the JVM, and its thread waits until this method returns.
     * The methods that it ends send no MethodExitEvent. If the exception will be caught, a breakpoint at the catch block
     * shows which methods these are (see onCatchBreakpoint). If nobody catches it, all open method calls of the thread
     * end now. Their spans must be ended before the thread goes on, because an UncaughtExceptionHandler can call more
     * methods, which are not children of the failed ones.
     */
    private void onException(RecordingState recording, ExceptionEvent event) {
        final long exceptionNanos = nowNanos();
        long threadId = event.thread().uniqueID();
        Deque<ActiveInvocation> stack = recording.spanStacks.get(threadId);
        if (stack == null || stack.isEmpty() || recording.failedThreads.containsKey(threadId)) {
            return;
        }
        String problem;
        try {
            problem = findReconciliationProblem(recording, event, stack);
        } catch (VMDisconnectedException e) {
            // The session ends, and that ends the open spans too.
            return;
        } catch (IncompatibleThreadStateException | RuntimeException e) {
            problem = "the call stack could not be read (" + e + ")";
        }
        if (problem != null) {
            abandonThread(recording, threadId, problem);
            return;
        }
        if (event.catchLocation() != null) {
            createCatchBreakpoint(recording, event.thread(), event.catchLocation(), exceptionNanos);
            return;
        }
        logger.info(String.format("ExplorViz tracing: an uncaught exception ended %d method call(s): thread=%d, stack=%s",
                stack.size(), threadId, describe(stack)));
        endFailedSpans(recording, threadId, 0, exceptionNanos);
        observeUncaughtExceptionHandler(recording, event.thread());
    }

    /**
     * The thread waits until the breakpoint is set, so it cannot pass the catch block before.
     * The compiler also creates catch blocks for finally and synchronized. They are not different from the others.
     */
    private void createCatchBreakpoint(RecordingState recording, ThreadReference thread, Location catchLocation,
            long exceptionNanos) {
        long threadId = thread.uniqueID();
        try {
            BreakpointRequest request = debugSession.getVM().eventRequestManager().createBreakpointRequest(catchLocation);
            recording.ownedRequests.add(request);
            recording.pendingCatchBreakpoints.put(threadId, new PendingCatchObservation(request, exceptionNanos));
            request.addThreadFilter(thread);
            mark(request, recording, EventRequest.SUSPEND_EVENT_THREAD);
            request.enable();
        } catch (VMDisconnectedException e) {
            // The session ends, and that ends the open spans too.
        } catch (RuntimeException e) {
            abandonThread(recording, threadId, "the catch block could not be observed (" + e + ")");
        }
    }

    /**
     * The thread has reached the catch block, but has not run it yet. The method calls that are still on the call stack
     * go on, also the one that caught the exception. The exception has ended all others.
     */
    private void onCatchBreakpoint(RecordingState recording, BreakpointEvent event) {
        long threadId = event.thread().uniqueID();
        PendingCatchObservation pending = recording.pendingCatchBreakpoints.get(threadId);
        if (pending == null || !pending.request.equals(event.request())) {
            return;
        }
        Deque<ActiveInvocation> stack = recording.spanStacks.get(threadId);
        String problem = null;
        try {
            List<Method> remaining = StackReconciliation.applyTracingFilters(
                    StackReconciliation.readStackMethods(event.thread()), recording.configuration);
            if (StackReconciliation.isPrefix(remaining, stack)) {
                logger.fine(String.format("ExplorViz trace CATCH thread=%d ended=%d depth=%d",
                        threadId, stack.size() - remaining.size(), remaining.size()));
                endFailedSpans(recording, threadId, remaining.size(), pending.exceptionNanos);
            } else {
                problem = "different call stack in the JVM " + describe(remaining);
            }
        } catch (VMDisconnectedException e) {
            // The session ends, and that ends the open spans too.
            return;
        } catch (IncompatibleThreadStateException | RuntimeException e) {
            problem = "the call stack could not be read (" + e + ")";
        }
        if (problem != null) {
            abandonThread(recording, threadId, problem);
        } else {
            deleteThreadRequests(recording, threadId);
        }
    }

    /**
     * After an uncaught exception, the thread can still run an UncaughtExceptionHandler. The JVM reports the entries of
     * its methods, but not their exits: it takes each one for a method that the exception has ended. So the
     * thread now stops shortly at each entry, and the call stack shows which of the earlier calls have ended.
     */
    private void observeUncaughtExceptionHandler(RecordingState recording, ThreadReference thread) {
        long threadId = thread.uniqueID();
        List<EventRequest> requests = new ArrayList<>();
        recording.failedThreads.put(threadId, requests);
        try {
            EventRequestManager manager = debugSession.getVM().eventRequestManager();
            List<String> includes = recording.configuration.getIncludes();
            for (int i = 0; i < includes.size(); i++) {
                MethodEntryRequest entry = manager.createMethodEntryRequest();
                requests.add(entry);
                recording.ownedRequests.add(entry);
                entry.addThreadFilter(thread);
                applyFilters(includes.get(i), pairExcludes(recording.configuration, i),
                        entry::addClassFilter, entry::addClassExclusionFilter);
                mark(entry, recording, EventRequest.SUSPEND_EVENT_THREAD);
                entry.enable();
            }
        } catch (VMDisconnectedException e) {
            // The session ends.
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "ExplorViz tracing: the UncaughtExceptionHandler of thread " + threadId
                    + " is not recorded", e);
            invalidateThread(recording, threadId, REASON_EXCEPTION_RECONCILIATION_FAILED);
        }
    }

    /**
     * A thread of {@link #observeUncaughtExceptionHandler} enters a method. Ends the spans of the calls that are not on
     * the call stack any more. Their real end was earlier and is not known, so the spans are partial.
     *
     * @return false if the thread is not recorded any more.
     */
    private boolean endCallsWithoutExit(RecordingState recording, MethodEntryEvent event) {
        long threadId = event.thread().uniqueID();
        Deque<ActiveInvocation> stack = recording.spanStacks.getOrDefault(threadId, new ArrayDeque<>());
        String problem;
        try {
            List<Method> callers = StackReconciliation.applyTracingFilters(
                    StackReconciliation.readStackMethods(event.thread()), recording.configuration);
            // The last one is the method that is being entered. It has no span yet.
            if (!callers.isEmpty() && callers.remove(callers.size() - 1).equals(event.method())
                    && StackReconciliation.isPrefix(callers, stack)) {
                while (stack.size() > callers.size()) {
                    endPartialSpan(recording, stack.pop(), REASON_METHOD_EXIT_MISSING, Span::end);
                }
                return true;
            }
            problem = "different call stack in the JVM, callers=" + describe(callers);
        } catch (VMDisconnectedException e) {
            // The session ends, and that ends the open spans too.
            return false;
        } catch (IncompatibleThreadStateException | RuntimeException e) {
            problem = "the call stack could not be read (" + e + ")";
        }
        abandonThread(recording, threadId, problem);
        return false;
    }

    /** Stops recording a thread, because it is not certain which method calls an exception has ended. */
    private void abandonThread(RecordingState recording, long threadId, String problem) {
        logger.warning(String.format("ExplorViz tracing: the effect of an exception is not certain, "
                + "the thread is no longer recorded: thread=%d, reason=%s, stack=%s",
                threadId, problem, describe(recording.spanStacks.get(threadId))));
        invalidateThread(recording, threadId, REASON_EXCEPTION_RECONCILIATION_FAILED);
    }

    /** Returns why the effect of the exception cannot be predicted, or null if it can. */
    private static String findReconciliationProblem(RecordingState recording, ExceptionEvent event,
            Deque<ActiveInvocation> stack) throws IncompatibleThreadStateException {
        List<Method> methods = StackReconciliation.readStackMethods(event.thread());
        List<Method> unsupported = StackReconciliation.unsupportedMethods(methods);
        if (!unsupported.isEmpty()) {
            return "native method or class initializer on the call stack " + describe(unsupported);
        }
        // If the exception will be caught, the breakpoint at the catch block shows whether the JVM has replaced it.
        if (event.catchLocation() == null && StackReconciliation.isLoadingClass(methods)) {
            return "a class is being loaded, so the JVM can replace the exception";
        }
        List<Method> filtered = StackReconciliation.applyTracingFilters(methods, recording.configuration);
        if (!StackReconciliation.matchesSpanStack(filtered, stack)) {
            return "different call stack in the JVM " + describe(filtered);
        }
        return null;
    }

    /**
     * Eclipse's JDI, which VS Code uses, keeps the exception object of every event in the memory of the program until it
     * is told not to. The normal debugger still needs the object if the user selected this exception too.
     */
    private static void releaseException(DebugEvent debugEvent) {
        if (debugEvent.eventSet != null && debugEvent.eventSet.stream()
                .anyMatch(event -> event instanceof ExceptionEvent && !isTracingEvent(event))) {
            return;
        }
        try {
            ((ExceptionEvent) debugEvent.event).exception().enableCollection();
        } catch (VMDisconnectedException | ObjectCollectedException e) {
            // The object is gone already.
        }
    }

    /**
     * The call hierarchy of the thread is not known any more. All of its spans are ended as partial, and its later
     * events are ignored until it dies or the recording ends. Other threads are still recorded.
     */
    private void invalidateThread(RecordingState recording, long threadId, String reason) {
        endRemainingSpans(recording, threadId, reason, Span::end);
        deleteThreadRequests(recording, threadId);
        recording.invalidThreadIds.add(threadId);
    }

    /**
     * A thread ended. Its span stack is expected to be empty (after M4). Remaining spans are ended
     * as partial, because their end could not be observed. Then the thread's state is removed.
     */
    private void onThreadDeath(RecordingState recording, ThreadDeathEvent event) {
        long threadId = event.thread().uniqueID();
        Deque<ActiveInvocation> stack = recording.spanStacks.get(threadId);
        if (recording.failedThreads.containsKey(threadId)) {
            // Expected, because the JVM reports no exits here. The thread has no calls any more, so they have ended.
            endRemainingSpans(recording, threadId, REASON_METHOD_EXIT_MISSING, Span::end);
        } else if (stack != null && !stack.isEmpty()) {
            logger.warning(String.format("ExplorViz tracing: thread %d ended with %d open method call(s): %s",
                    threadId, stack.size(), describe(stack)));
            endRemainingSpans(recording, threadId, REASON_THREAD_TERMINATED, Span::end);
        }
        deleteThreadRequests(recording, threadId);
        recording.spanStacks.remove(threadId);
        recording.invalidThreadIds.remove(threadId);
        recording.platformThreadIds.remove(threadId);
    }

    /** Ends the open spans of all threads as partial, at the cutoff of the recording. */
    private static void endOpenSpans(RecordingState recording, String reason) {
        long cutoffNanos = TimeUnit.MILLISECONDS.toNanos(recording.cutoffMillis);
        for (Long threadId : new ArrayList<>(recording.spanStacks.keySet())) {
            long endNanos = notBeforeStart(recording.spanStacks.get(threadId), cutoffNanos);
            endRemainingSpans(recording, threadId, reason, span -> span.end(endNanos, TimeUnit.NANOSECONDS));
        }
    }

    /**
     * Ends the innermost spans of a thread as failed: their methods ended with an exception.
     * This is a normal end for the recording, so the spans are not partial.
     *
     * @param remaining the number of spans that stay open.
     */
    private static void endFailedSpans(RecordingState recording, long threadId, int remaining, long exceptionNanos) {
        Deque<ActiveInvocation> stack = recording.spanStacks.get(threadId);
        long endNanos = notBeforeStart(stack, exceptionNanos);
        while (stack.size() > remaining) {
            Span span = stack.pop().span;
            span.setStatus(StatusCode.ERROR);
            span.setAttribute(PARTIAL_END, false);
            span.end(endNanos, TimeUnit.NANOSECONDS);
            recording.endedSpans++;
        }
        if (stack.isEmpty()) {
            recording.spanStacks.remove(threadId);
        }
    }

    /**
     * The clock of the spans is not the one of the given time, so a span that has just started can start after it.
     * The top span started last: no span of the thread may end before that time.
     */
    private static long notBeforeStart(Deque<ActiveInvocation> stack, long nanos) {
        return stack.isEmpty() ? nanos : Math.max(nanos, startNanos(stack.peek().span));
    }

    private static long nowNanos() {
        Instant now = Instant.now();
        return TimeUnit.SECONDS.toNanos(now.getEpochSecond()) + now.getNano();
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
            endPartialSpan(recording, stack.pop(), reason, endSpan);
        }
    }

    private static void endPartialSpan(RecordingState recording, ActiveInvocation invocation, String reason,
            Consumer<Span> endSpan) {
        invocation.span.setAttribute(PARTIAL_END, true);
        invocation.span.setAttribute(PARTIAL_END_REASON, reason);
        endSpan.accept(invocation.span);
        recording.endedSpans++;
        recording.partialSpans++;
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

    /** The methods are in the order bottom to top, the text starts with the top like that of a span stack. */
    private static String describe(List<Method> methods) {
        List<String> names = methods.stream().map(TracingService::functionName).collect(Collectors.toList());
        Collections.reverse(names);
        return names.toString();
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
