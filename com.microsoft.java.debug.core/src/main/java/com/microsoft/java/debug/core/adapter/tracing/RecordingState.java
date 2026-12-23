package com.microsoft.java.debug.core.adapter.tracing;

import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import com.sun.jdi.request.EventRequest;

/**
 * Data that belongs to one recording (one START ... STOP).
 * A new object is created at every START and thrown away at STOP.
 */
class RecordingState {
    final long generation;
    final TracingConfiguration configuration;

    // JDI requests created for this recording, so STOP can remove them.
    final Set<EventRequest> ownedRequests = new LinkedHashSet<>();

    // One span stack per thread (key: ThreadReference.uniqueID()). The top entry is the innermost
    // method call of the thread that has started but not yet ended.
    final Map<Long, Deque<ActiveInvocation>> spanStacks = new HashMap<>();

    // Threads whose call hierarchy can no longer be reconstructed (after a stack mismatch).
    // Their method events are ignored until the thread dies or the recording ends.
    final Set<Long> invalidThreadIds = new HashSet<>();

    // When the recording ended (epoch milliseconds). Set once, at the change to STOPPING.
    long cutoffMillis;

    // The JDI requests could not be deleted, so no new recording can start (guarded by TracingService.stateLock).
    boolean cleanupFailed;

    // The number of exported spans before this recording, to see at STOP if spans of this recording are missing.
    long exportedSpansAtStart;

    // Numbers for the log at STOP.
    long startedSpans = 0;
    long endedSpans = 0;
    long partialSpans = 0;

    RecordingState(long generation, TracingConfiguration configuration) {
        this.generation = generation;
        this.configuration = configuration;
    }
}
