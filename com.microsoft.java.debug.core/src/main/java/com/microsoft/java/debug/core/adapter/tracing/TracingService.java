package com.microsoft.java.debug.core.adapter.tracing;

import java.util.logging.Logger;

import com.microsoft.java.debug.core.Configuration;

/**
 * Owns the tracing lifecycle of one debug session.
 * This is the single source of truth for whether tracing is active.
 */
public class TracingService {
    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);

    // Session-specific: survives STOP.
    private String debugRunId;

    // Recording-specific: null when idle.
    private RecordingState currentRecording;

    public synchronized void start(String debugRunId) {
        if (currentRecording != null) {
            throw new IllegalStateException("Tracing is already active.");
        }
        this.debugRunId = debugRunId;
        currentRecording = new RecordingState();
        // Later: register JDI requests, subscribe to the EventHub.
        logger.info("ExplorViz tracing started, debugRunId=" + debugRunId);
    }

    public synchronized void stop() {
        // Later: remove JDI requests, finish open spans, flush the SDK.
        currentRecording = null;
        logger.info("ExplorViz tracing stopped, debugRunId=" + debugRunId);
    }

    public synchronized boolean isRecording() {
        return currentRecording != null;
    }

    public synchronized String getDebugRunId() {
        return debugRunId;
    }

    /** Called when the debug session ends or is replaced. */
    public synchronized void dispose() {
        currentRecording = null;
    }
}