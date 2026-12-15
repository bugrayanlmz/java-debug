package com.microsoft.java.debug.core.adapter.tracing;

/**
 * Where and how the spans of a debug session are exported (OpenTelemetry Collector, OTLP/gRPC).
 * Kept for the whole debug session.
 */
public final class TelemetrySettings {
    /** OTLP/gRPC address of the ExplorViz collector in the default Docker deployment. */
    public static final String DEFAULT_ENDPOINT = "http://localhost:55678";
    public static final String DEFAULT_SERVICE_NAME = "java-application";

    public final String endpoint;
    /** Becomes the resource attribute service.name, which ExplorViz uses as the application name. */
    public final String serviceName;
    /** 0 means the OpenTelemetry SDK default. */
    public final int maxQueueSize;
    /** 0 means the OpenTelemetry SDK default. */
    public final int maxExportBatchSize;

    public TelemetrySettings(String endpoint, String serviceName, int maxQueueSize, int maxExportBatchSize) {
        this.endpoint = isBlank(endpoint) ? DEFAULT_ENDPOINT : endpoint.trim();
        this.serviceName = isBlank(serviceName) ? DEFAULT_SERVICE_NAME : serviceName.trim();
        this.maxQueueSize = Math.max(0, maxQueueSize);
        this.maxExportBatchSize = Math.max(0, maxExportBatchSize);
    }

    /** Settings for sessions without launch arguments (e.g. attach). */
    public static TelemetrySettings defaults() {
        return new TelemetrySettings(null, null, 0, 0);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
