package com.microsoft.java.debug.core.adapter.tracing;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

/** Keeps the exported spans in a list, and lets a test decide whether an export succeeds. */
class ControlledSpanExporter implements SpanExporter {
    final List<SpanData> spans = new CopyOnWriteArrayList<>();
    /** Reached when the SDK has exported everything and was shut down. */
    final CountDownLatch shutdown = new CountDownLatch(1);

    /** The result of the next exports, e.g. a failure if the collector is not running. */
    volatile Supplier<CompletableResultCode> result = CompletableResultCode::ofSuccess;

    @Override
    public CompletableResultCode export(Collection<SpanData> batch) {
        spans.addAll(batch);
        return result.get();
    }

    @Override
    public CompletableResultCode flush() {
        return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
        shutdown.countDown();
        return CompletableResultCode.ofSuccess();
    }
}
