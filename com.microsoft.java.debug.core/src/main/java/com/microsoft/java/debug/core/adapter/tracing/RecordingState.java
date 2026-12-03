package com.microsoft.java.debug.core.adapter.tracing;

import java.util.HashSet;
import java.util.Set;

import com.sun.jdi.request.EventRequest;

/**
 * Data that belongs to one recording (one START ... STOP).
 * A new object is created at every START and thrown away at STOP.
 */
class RecordingState {
    // JDI requests created for this recording, so STOP can remove them.
    final Set<EventRequest> ownedRequests = new HashSet<>();

    // Later: tracing filters (M1) and span stacks per thread (M2).
}