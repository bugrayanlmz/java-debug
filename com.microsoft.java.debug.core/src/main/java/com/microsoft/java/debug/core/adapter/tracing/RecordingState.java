package com.microsoft.java.debug.core.adapter.tracing;

import java.util.LinkedHashSet;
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

    // Later: span stacks per thread (M2).

    RecordingState(long generation, TracingConfiguration configuration) {
        this.generation = generation;
        this.configuration = configuration;
    }
}
