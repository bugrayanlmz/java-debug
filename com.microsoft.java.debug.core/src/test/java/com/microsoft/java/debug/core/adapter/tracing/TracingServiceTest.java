package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Test;

import com.sun.jdi.Method;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.MethodEntryRequest;

import io.opentelemetry.sdk.trace.data.SpanData;

public class TracingServiceTest {
    private static final TracingConfiguration CONFIGURATION =
            TracingConfiguration.of(new String[] {"demo.*"}, new String[0]);
    private static final long MAIN = 1;

    private final FakeDebuggee debuggee = new FakeDebuggee();
    private final InMemorySpanExporter exporter = new InMemorySpanExporter();
    private final AtomicInteger createdExporters = new AtomicInteger();
    private final TracingService service = new TracingService(debuggee.session(), "run-1", () -> {
        createdExporters.incrementAndGet();
        return new TelemetryExporter(TelemetrySettings.defaults(), "run-1", exporter);
    });

    private final Method outer = FakeDebuggee.method("outer");
    private final Method inner = FakeDebuggee.method("inner");

    @After
    public void tearDown() {
        debuggee.beforeDelete = () -> { };
        service.dispose();
    }

    @Test
    public void recordsNestedCalls() {
        assertTrue(service.start(CONFIGURATION));
        assertTrue(service.isRecording());
        debuggee.enter(MAIN, outer);
        debuggee.enter(MAIN, inner);
        debuggee.exit(MAIN, inner);
        debuggee.exit(MAIN, outer);
        assertTrue(service.stop());
        assertFalse(service.isRecording());

        List<SpanData> spans = allSpansAfterDispose();
        assertEquals(2, spans.size());
        SpanData innerSpan = spans.get(0);
        SpanData outerSpan = spans.get(1);
        assertEquals("demo.Demo.inner", innerSpan.getName());
        assertEquals(outerSpan.getSpanId(), innerSpan.getParentSpanId());
        assertEquals(Boolean.FALSE, innerSpan.getAttributes().get(TracingService.PARTIAL_END));
    }

    @Test
    public void ignoresEventsOutsideOfARecording() {
        assertTrue(service.start(CONFIGURATION));
        MethodEntryRequest firstRequest = debuggee.request(MethodEntryRequest.class);
        assertTrue(service.stop());

        // Late events of the stopped recording: while idle, and during the next recording.
        debuggee.send(FakeDebuggee.event(MethodEntryEvent.class, firstRequest, MAIN, outer));
        debuggee.threadDeath(MAIN);
        assertTrue(service.start(CONFIGURATION));
        debuggee.send(FakeDebuggee.event(MethodEntryEvent.class, firstRequest, MAIN, outer));
        // Not from a tracing request, e.g. a function breakpoint of the normal debugger.
        debuggee.send(FakeDebuggee.event(MethodEntryEvent.class, null, MAIN, outer));
        debuggee.enter(MAIN, inner);
        debuggee.exit(MAIN, inner);
        assertTrue(service.stop());

        assertEquals("demo.Demo.inner", names(allSpansAfterDispose()));
    }

    @Test
    public void everyRecordingGetsItsOwnGenerationAndKeepsTheSdk() {
        assertTrue(service.start(CONFIGURATION));
        assertEquals(1L, generationOfActiveRequests());
        assertFalse("A second START must be rejected.", service.start(CONFIGURATION));
        assertTrue(service.stop());
        assertTrue(debuggee.requestsNow().isEmpty());
        assertFalse("There is nothing left to stop.", service.stop());

        assertTrue(service.start(CONFIGURATION));
        assertEquals(2L, generationOfActiveRequests());
        assertEquals("The OpenTelemetry SDK belongs to the session.", 1, createdExporters.get());
    }

    @Test
    public void failedStartLeavesNothingBehind() {
        AtomicInteger calls = new AtomicInteger();
        debuggee.beforeCreate = () -> {
            // The first request pair is created, the second one fails.
            if (calls.incrementAndGet() == 2) {
                throw new IllegalStateException("no more requests");
            }
        };
        try {
            service.start(TracingConfiguration.of(new String[] {"demo.*", "other.*"}, new String[0]));
            fail("The error must reach the caller.");
        } catch (IllegalStateException e) {
            assertEquals("no more requests", e.getMessage());
        }
        assertFalse(service.isRecording());
        assertTrue(debuggee.requestsNow().isEmpty());
        assertTrue("A later START must work again.", service.start(CONFIGURATION));
    }

    @Test(timeout = 10000)
    public void cleanupIsExclusiveAndDoesNotBlockTheEventHub() throws Exception {
        CountDownLatch cleanupRunning = new CountDownLatch(1);
        CountDownLatch finishCleanup = new CountDownLatch(1);
        AtomicInteger cleanups = new AtomicInteger();
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.beforeDelete = () -> {
            cleanups.incrementAndGet();
            cleanupRunning.countDown();
            awaitLatch(finishCleanup);
        };

        CompletableFuture<Boolean> firstStop = CompletableFuture.supplyAsync(service::stop);
        awaitLatch(cleanupRunning);
        // STOPPING: nobody else may touch the recording, and no call waits for the cleanup.
        assertFalse(service.isRecording());
        assertFalse("A second STOP must not start another cleanup.", service.stop());
        assertFalse("START must wait until the cleanup is done.", service.start(CONFIGURATION));
        // This exit comes too late, so it must not end the span of the stopped recording.
        debuggee.exit(MAIN, outer);

        finishCleanup.countDown();
        assertTrue(firstStop.get(5, TimeUnit.SECONDS));
        assertEquals(1, cleanups.get());
        assertEquals("", names(allSpansAfterDispose()));
    }

    @Test(timeout = 10000)
    public void startingIsExclusive() throws Exception {
        CountDownLatch startRunning = new CountDownLatch(1);
        CountDownLatch finishStart = new CountDownLatch(1);
        debuggee.beforeCreate = () -> {
            startRunning.countDown();
            awaitLatch(finishStart);
        };

        CompletableFuture<Boolean> start = CompletableFuture.supplyAsync(() -> service.start(CONFIGURATION));
        awaitLatch(startRunning);
        assertFalse(service.isRecording());
        assertFalse(service.start(CONFIGURATION));
        assertFalse(service.stop());

        finishStart.countDown();
        assertTrue(start.get(5, TimeUnit.SECONDS));
        assertTrue(service.isRecording());
    }

    @Test(timeout = 30000)
    public void concurrentStopsRunOneCleanup() throws Exception {
        for (int round = 0; round < 200; round++) {
            assertTrue(service.start(CONFIGURATION));
            CountDownLatch go = new CountDownLatch(1);
            List<CompletableFuture<Boolean>> stops = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                stops.add(CompletableFuture.supplyAsync(() -> {
                    awaitLatch(go);
                    return service.stop();
                }));
            }
            CompletableFuture<Void> events = CompletableFuture.runAsync(() -> {
                awaitLatch(go);
                for (int i = 0; i < 20; i++) {
                    debuggee.enter(MAIN, outer);
                    debuggee.exit(MAIN, outer);
                }
            });
            go.countDown();
            int successful = 0;
            for (CompletableFuture<Boolean> stop : stops) {
                successful += stop.get(5, TimeUnit.SECONDS) ? 1 : 0;
            }
            events.get(5, TimeUnit.SECONDS);
            assertEquals("Exactly one STOP does the cleanup.", 1, successful);
            assertFalse(service.isRecording());
            assertTrue(debuggee.requestsNow().isEmpty());
        }
    }

    private long generationOfActiveRequests() {
        List<EventRequest> requests = debuggee.requestsNow();
        assertEquals("One entry and one exit request.", 2, requests.size());
        Object generation = requests.get(0).getProperty(TracingService.GENERATION_PROPERTY);
        assertNotNull(generation);
        assertEquals(generation, requests.get(1).getProperty(TracingService.GENERATION_PROPERTY));
        return (Long) generation;
    }

    /** Ends the session and waits until the SDK has exported everything in the background. */
    private List<SpanData> allSpansAfterDispose() {
        service.dispose();
        awaitLatch(exporter.shutdown);
        return exporter.spans;
    }

    private static String names(List<SpanData> spans) {
        return spans.stream().map(SpanData::getName).collect(Collectors.joining(","));
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue("Timed out.", latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
