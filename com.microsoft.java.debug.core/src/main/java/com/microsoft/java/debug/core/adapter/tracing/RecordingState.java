package com.microsoft.java.debug.core.adapter.tracing;

import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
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

    // Threads that are known to be platform threads. Only their events are recorded, see TracingService.isPlatformThread.
    final Set<Long> platformThreadIds = new HashSet<>();

    // Threads whose call hierarchy can no longer be reconstructed (see TracingService.invalidateThread).
    // Their method events are ignored until the thread dies or the recording ends.
    final Set<Long> invalidThreadIds = new HashSet<>();

    // Threads on the way to a catch block (key: thread id), at most one observation per thread. No other event of the
    // thread is expected before its breakpoint is reached.
    final Map<Long, PendingCatchObservation> pendingCatchBreakpoints = new HashMap<>();

    // Threads that an uncaught exception is ending, with the additional method entry requests for each of them.
    // The JVM reports no method exits any more, see TracingService.observeUncaughtExceptionHandler.
    final Map<Long, List<EventRequest>> failedThreads = new HashMap<>();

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
