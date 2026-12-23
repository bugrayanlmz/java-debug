package com.microsoft.java.debug.core.adapter.tracing;

import java.util.Collection;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.logging.Logger;

import com.microsoft.java.debug.core.Configuration;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessorBuilder;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;

/**
 * The OpenTelemetry SDK of one debug session. It creates spans and exports the finished ones during the recording.
 * How and where they are exported is decided by whoever creates it, so tests can use the same tracing service.
 * Created at the first START and shut down when the debug session ends.
 */
public final class TelemetryExporter {
    static final AttributeKey<String> SERVICE_NAME = AttributeKey.stringKey("service.name");
    /** Temporary attribute name for the debugRunId, still to be agreed with ExplorViz. */
    static final AttributeKey<String> DEBUG_RUN_ID = AttributeKey.stringKey("explorviz.debug_run_id");
    private static final String INSTRUMENTATION_SCOPE = "explorviz-java-debug-tracing";

    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);

    private final String endpoint;
    private final String serviceName;
    private final SdkTracerProvider tracerProvider;
    private final Tracer tracer;
    private final AtomicLong exportedSpans = new AtomicLong();
    private final AtomicLong failedSpans = new AtomicLong();

    /**
     * Exports to the OpenTelemetry Collector (OTLP/gRPC), in batches and in the background.
     *
     * @param settings null for the default settings.
     */
    public static TelemetryExporter toCollector(TelemetrySettings settings, String debugRunId) {
        TelemetrySettings actual = settings != null ? settings : TelemetrySettings.defaults();
        return new TelemetryExporter(actual, debugRunId,
                OtlpGrpcSpanExporter.builder().setEndpoint(actual.endpoint).build());
    }

    TelemetryExporter(TelemetrySettings settings, String debugRunId, SpanExporter spanExporter) {
        this(settings, debugRunId, spanExporter, exporter -> batchProcessor(settings, exporter));
    }

    /**
     * Exports with the given exporter.
     *
     * @param processorFactory creates the processor that passes finished spans to the given exporter.
     */
    TelemetryExporter(TelemetrySettings settings, String debugRunId, SpanExporter spanExporter,
            Function<SpanExporter, SpanProcessor> processorFactory) {
        this.endpoint = settings.endpoint;
        this.serviceName = settings.serviceName;

        AttributesBuilder attributes = Attributes.builder().put(SERVICE_NAME, settings.serviceName);
        if (debugRunId != null) {
            attributes.put(DEBUG_RUN_ID, debugRunId);
        }
        // The default resource already contains telemetry.sdk.language=java, which the collector needs.
        Resource resource = Resource.getDefault().merge(Resource.create(attributes.build()));

        this.tracerProvider = SdkTracerProvider.builder()
                .setResource(resource)
                .setSampler(Sampler.alwaysOn())
                .addSpanProcessor(processorFactory.apply(new ResultCountingExporter(spanExporter)))
                .build();
        this.tracer = tracerProvider.get(INSTRUMENTATION_SCOPE);
    }

    private static SpanProcessor batchProcessor(TelemetrySettings settings, SpanExporter exporter) {
        BatchSpanProcessorBuilder processor = BatchSpanProcessor.builder(exporter);
        if (settings.maxQueueSize > 0) {
            processor.setMaxQueueSize(settings.maxQueueSize);
        }
        if (settings.maxExportBatchSize > 0) {
            processor.setMaxExportBatchSize(settings.maxExportBatchSize);
        }
        return processor.build();
    }

    Tracer getTracer() {
        return tracer;
    }

    String getEndpoint() {
        return endpoint;
    }

    String getServiceName() {
        return serviceName;
    }

    /** The number of spans that were exported successfully since this exporter was created. */
    long getExportedSpans() {
        return exportedSpans.get();
    }

    /**
     * Exports the finished spans now instead of waiting for the next batch, and waits until this is done.
     * The batch processor also reports success if spans were lost, so check {@link #getExportedSpans()} too.
     *
     * @return false if it took longer than the timeout. The export then continues in the background.
     */
    boolean flush(long timeout, TimeUnit unit) {
        return tracerProvider.forceFlush().join(timeout, unit).isSuccess();
    }

    /** Exports the remaining finished spans and stops the export thread. Does not block. */
    void shutdown() {
        CompletableResultCode result = tracerProvider.shutdown();
        result.whenComplete(() -> logger.info(String.format(
                "ExplorViz tracing: exporter shut down, exported spans=%d, failed spans=%d, endpoint=%s",
                exportedSpans.get(), failedSpans.get(), endpoint)));
    }

    /**
     * Counts and logs the result of every export, because the batch processor itself does not report failures.
     */
    private final class ResultCountingExporter implements SpanExporter {
        private final SpanExporter delegate;

        ResultCountingExporter(SpanExporter delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            int count = spans.size();
            CompletableResultCode result = delegate.export(spans);
            result.whenComplete(() -> {
                if (result.isSuccess()) {
                    exportedSpans.addAndGet(count);
                    logger.info(String.format("ExplorViz tracing: exported %d span(s) to %s", count, endpoint));
                } else {
                    failedSpans.addAndGet(count);
                    logger.warning(String.format(
                            "ExplorViz tracing: could not export %d span(s) to %s. Is the OpenTelemetry Collector running?",
                            count, endpoint));
                }
            });
            return result;
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }
    }
}
