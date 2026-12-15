package com.microsoft.java.debug.core.adapter.tracing;

/**
 * Tracing settings from the launch configuration, kept for the whole debug session.
 */
public class TracingLaunchSettings {
    public final String debugRunId;
    public final boolean recordTraceOnLaunch;
    public final String[] classIncludeFilters;
    public final String[] classExcludeFilters;
    public final TelemetrySettings telemetry;

    public TracingLaunchSettings(String debugRunId, boolean recordTraceOnLaunch,
            String[] classIncludeFilters, String[] classExcludeFilters, TelemetrySettings telemetry) {
        this.debugRunId = debugRunId;
        this.recordTraceOnLaunch = recordTraceOnLaunch;
        this.classIncludeFilters = classIncludeFilters;
        this.classExcludeFilters = classExcludeFilters;
        this.telemetry = telemetry;
    }
}
