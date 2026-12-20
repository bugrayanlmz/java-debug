package com.microsoft.java.debug.core.adapter.tracing;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

/** Keeps the exported spans in a list instead of sending them to a collector. */
class InMemorySpanExporter implements SpanExporter {
    final List<SpanData> spans = new CopyOnWriteArrayList<>();
    /** Reached when the SDK has exported everything and was shut down. */
    final CountDownLatch shutdown = new CountDownLatch(1);

    @Override
    public CompletableResultCode export(Collection<SpanData> batch) {
        spans.addAll(batch);
        return CompletableResultCode.ofSuccess();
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
