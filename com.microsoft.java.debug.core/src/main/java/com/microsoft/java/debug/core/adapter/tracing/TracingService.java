package com.microsoft.java.debug.core.adapter.tracing;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.DebugEvent;
import com.microsoft.java.debug.core.IDebugSession;
import com.sun.jdi.Method;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.LocatableEvent;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.MethodEntryRequest;
import com.sun.jdi.request.MethodExitRequest;

import io.opentelemetry.api.trace.Span;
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
        exportTestSpan(recording);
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
        // Later (M2/M3): finish open spans and flush the OpenTelemetry SDK.
        logger.info(String.format("ExplorViz tracing stopped: debugRunId=%s, generation=%d",
                debugRunId, recording.generation));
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

    /**
     * M2.2: sends one test span to check the export path to the collector.
     * Removed again when method events create real spans (M2.3).
     */
    private void exportTestSpan(RecordingState recording) {
        Span span = telemetry.getTracer().spanBuilder("explorviz.tracing.test").setNoParent().startSpan();
        span.setAttribute("explorviz.generation", recording.generation);
        span.end();
        telemetry.forceFlush();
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
                MethodEntryEvent entry = (MethodEntryEvent) event;
                onMethodEvent(entry, entry.method(), "ENTER");
            } else if (event instanceof MethodExitEvent) {
                MethodExitEvent exit = (MethodExitEvent) event;
                onMethodEvent(exit, exit.method(), "EXIT");
            }
            // Later: ThreadDeathEvent (M5), VMDeathEvent / VMDisconnectEvent (M3).
        } catch (Exception e) {
            // An exception here would end the subscription, so log it and keep going.
            logger.log(Level.WARNING, "ExplorViz tracing could not handle " + debugEvent.event, e);
        }
    }

    private synchronized void onMethodEvent(LocatableEvent event, Method method, String kind) {
        if (!isOwnedByCurrentRecording(event.request())) {
            return;
        }
        // M1: only log the event. M2 will create and finish spans here.
        logger.info(String.format("ExplorViz trace %s %s.%s thread=%d generation=%d",
                kind, method.declaringType().name(), method.name(), event.thread().uniqueID(),
                currentRecording.generation));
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
