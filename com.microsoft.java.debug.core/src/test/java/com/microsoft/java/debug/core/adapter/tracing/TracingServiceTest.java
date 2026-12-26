package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Filter;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.adapter.tracing.TracingService.StopResult;
import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.Method;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.ExceptionRequest;
import com.sun.jdi.request.MethodEntryRequest;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;

public class TracingServiceTest {
    private static final TracingConfiguration CONFIGURATION =
            TracingConfiguration.of(new String[] {"demo.*"}, new String[0]);
    private static final long MAIN = 1;

    private final FakeDebuggee debuggee = new FakeDebuggee();
    private final ControlledSpanExporter exporter = new ControlledSpanExporter();
    private final AtomicInteger createdExporters = new AtomicInteger();
    private final List<String> notifications = new CopyOnWriteArrayList<>();
    private final TracingService service = new TracingService(debuggee.session(), "run-1", () -> {
        createdExporters.incrementAndGet();
        return new TelemetryExporter(TelemetrySettings.defaults(), "run-1", exporter);
    }, (recording, reason) -> notifications.add(recording + ":" + reason));

    private final Method outer = FakeDebuggee.method("outer");
    private final Method inner = FakeDebuggee.method("inner");

    @After
    public void tearDown() {
        debuggee.beforeDelete = () -> { };
        service.terminate(TracingService.REASON_VM_DISCONNECTED);
    }

    @Test
    public void recordsNestedCalls() {
        assertTrue(service.start(CONFIGURATION));
        assertTrue(service.isRecording());
        debuggee.enter(MAIN, outer);
        debuggee.enter(MAIN, inner);
        debuggee.exit(MAIN, inner);
        debuggee.exit(MAIN, outer);
        assertEquals(StopResult.STOPPED, service.stop());
        assertFalse(service.isRecording());

        List<SpanData> spans = allSpansAfterSessionEnd();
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
        assertEquals(StopResult.STOPPED, service.stop());

        // Late events of the stopped recording: while idle, and during the next recording.
        debuggee.send(FakeDebuggee.event(MethodEntryEvent.class, firstRequest, MAIN, outer));
        debuggee.threadDeath(MAIN);
        assertTrue(service.start(CONFIGURATION));
        debuggee.send(FakeDebuggee.event(MethodEntryEvent.class, firstRequest, MAIN, outer));
        // Not from a tracing request, e.g. a function breakpoint of the normal debugger.
        debuggee.send(FakeDebuggee.event(MethodEntryEvent.class, null, MAIN, outer));
        debuggee.enter(MAIN, inner);
        debuggee.exit(MAIN, inner);
        assertEquals(StopResult.STOPPED, service.stop());

        assertEquals("demo.Demo.inner", names(allSpansAfterSessionEnd()));
    }

    @Test
    public void everyRecordingGetsItsOwnGenerationAndKeepsTheSdk() {
        assertTrue(service.start(CONFIGURATION));
        assertEquals(1L, generationOfActiveRequests());
        assertFalse("A second START must be rejected.", service.start(CONFIGURATION));
        assertEquals(StopResult.STOPPED, service.stop());
        assertTrue(debuggee.requestsNow().isEmpty());
        assertEquals("There is nothing left to stop.", StopResult.NOT_RECORDING, service.stop());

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

        CompletableFuture<StopResult> firstStop = CompletableFuture.supplyAsync(service::stop);
        awaitLatch(cleanupRunning);
        // STOPPING: nobody else may touch the recording, and no call waits for the cleanup.
        assertFalse(service.isRecording());
        assertEquals("A second STOP must not start another cleanup.", StopResult.NOT_RECORDING, service.stop());
        assertFalse("START must wait until the cleanup is done.", service.start(CONFIGURATION));
        // This exit comes too late: STOP ends the span as partial.
        debuggee.exit(MAIN, outer);

        finishCleanup.countDown();
        assertEquals(StopResult.STOPPED, firstStop.get(5, TimeUnit.SECONDS));
        assertEquals(1, cleanups.get());
        assertEquals(1, exporter.spans.size());
        assertPartial(exporter.spans.get(0), "recording_stopped");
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
        assertEquals(StopResult.NOT_RECORDING, service.stop());

        finishStart.countDown();
        assertTrue(start.get(5, TimeUnit.SECONDS));
        assertTrue(service.isRecording());
    }

    @Test(timeout = 30000)
    public void concurrentStopsRunOneCleanup() throws Exception {
        for (int round = 0; round < 200; round++) {
            assertTrue(service.start(CONFIGURATION));
            CountDownLatch go = new CountDownLatch(1);
            List<CompletableFuture<StopResult>> stops = new ArrayList<>();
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
            for (CompletableFuture<StopResult> stop : stops) {
                successful += stop.get(5, TimeUnit.SECONDS) == StopResult.STOPPED ? 1 : 0;
            }
            events.get(5, TimeUnit.SECONDS);
            assertEquals("Exactly one STOP does the cleanup.", 1, successful);
            assertFalse(service.isRecording());
            assertTrue(debuggee.requestsNow().isEmpty());
        }
    }

    @Test
    public void stopEndsOpenSpansAtTheCutoffAndExportsThem() throws Exception {
        long worker = 2;
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.enter(MAIN, inner);
        debuggee.exit(MAIN, inner);
        debuggee.enter(MAIN, inner);
        debuggee.enter(worker, outer);
        Thread.sleep(20);
        AtomicLong cleanupStart = new AtomicLong();
        debuggee.beforeDelete = () -> {
            // The cleanup takes time, but the cutoff was already taken.
            cleanupStart.set(System.currentTimeMillis());
            sleep(50);
        };
        long beforeStop = System.currentTimeMillis();
        assertEquals(StopResult.STOPPED, service.stop());

        // Already exported when stop() returns, not only when the session ends.
        List<SpanData> spans = exporter.spans;
        assertEquals(4, spans.size());
        assertEquals(Boolean.FALSE, spans.get(0).getAttributes().get(TracingService.PARTIAL_END));
        long end = spans.get(1).getEndEpochNanos();
        assertTrue(end >= TimeUnit.MILLISECONDS.toNanos(beforeStop));
        assertTrue(end <= TimeUnit.MILLISECONDS.toNanos(cleanupStart.get()));
        for (SpanData span : spans.subList(1, 4)) {
            assertPartial(span, "recording_stopped");
            assertEquals("All open spans end at the same time.", end, span.getEndEpochNanos());
        }
        assertEquals(spans.get(2).getSpanId(), spans.get(1).getParentSpanId());
    }

    @Test
    public void partialSpansNeverEndBeforeTheyStart() {
        // The spans often start in the same millisecond as the cutoff.
        int rounds = 200;
        for (int round = 0; round < rounds; round++) {
            assertTrue(service.start(CONFIGURATION));
            debuggee.enter(MAIN, outer);
            debuggee.enter(MAIN, inner);
            assertEquals(StopResult.STOPPED, service.stop());
        }
        // Check at the end: if two flushes follow each other within microseconds, OpenTelemetry can answer the
        // second one with the result of the first one, and the spans arrive a little later.
        List<SpanData> spans = allSpansAfterSessionEnd();
        assertEquals(2 * rounds, spans.size());
        for (int i = 0; i < spans.size(); i += 2) {
            SpanData innerSpan = spans.get(i);
            SpanData outerSpan = spans.get(i + 1);
            assertTrue(innerSpan.getEndEpochNanos() >= innerSpan.getStartEpochNanos());
            assertEquals(outerSpan.getEndEpochNanos(), innerSpan.getEndEpochNanos());
        }
    }

    @Test
    public void stopReportsAFailedExport() {
        exporter.result = CompletableResultCode::ofFailure;
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        assertEquals(StopResult.EXPORT_INCOMPLETE, service.stop());
        assertFalse(service.isRecording());

        // The failure belongs to the first recording only.
        exporter.result = CompletableResultCode::ofSuccess;
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        assertEquals(StopResult.STOPPED, service.stop());
    }

    /** The queue is full while the first export is still waiting for the collector, so OpenTelemetry drops spans. */
    @Test(timeout = 10000)
    public void stopReportsDroppedSpans() {
        CompletableResultCode slowExport = new CompletableResultCode();
        exporter.result = () -> slowExport;
        FakeDebuggee program = new FakeDebuggee();
        TracingService smallQueue = new TracingService(program.session(), "run-2", () -> new TelemetryExporter(
                new TelemetrySettings(null, null, 10, 5), "run-2", exporter), (recording, reason) -> { });
        try {
            assertTrue(smallQueue.start(CONFIGURATION));
            for (int i = 0; i < 100; i++) {
                program.enter(MAIN, outer);
                program.exit(MAIN, outer);
            }
            exporter.result = CompletableResultCode::ofSuccess;
            slowExport.succeed();
            assertEquals(StopResult.EXPORT_INCOMPLETE, smallQueue.stop());
            assertTrue(exporter.spans.size() < 100);

            // The loss belongs to the first recording only.
            assertTrue(smallQueue.start(CONFIGURATION));
            program.enter(MAIN, outer);
            assertEquals(StopResult.STOPPED, smallQueue.stop());
        } finally {
            smallQueue.terminate(TracingService.REASON_VM_DISCONNECTED);
        }
    }

    @Test(timeout = 10000)
    public void stopDoesNotWaitForeverForTheExport() {
        CompletableResultCode hangingExport = new CompletableResultCode();
        exporter.result = () -> hangingExport;
        service.exportTimeoutMillis = 100;
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        assertEquals(StopResult.EXPORT_INCOMPLETE, service.stop());
        assertFalse(service.isRecording());
        hangingExport.succeed();
    }

    @Test
    public void spansAreExportedEvenIfTheRequestsCannotBeDeleted() {
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.beforeDelete = () -> {
            throw new IllegalStateException("cannot delete");
        };
        assertEquals(StopResult.CLEANUP_FAILED, service.stop());
        assertFalse(service.isRecording());
        assertEquals(1, exporter.spans.size());
        assertPartial(exporter.spans.get(0), "recording_stopped");

        // The old requests still send events. They are ignored, and no second recording can mix with them.
        debuggee.enter(MAIN, inner);
        assertFalse(service.start(CONFIGURATION));
    }

    @Test(timeout = 10000)
    public void vmDeathEndsTheRecordingOnce() {
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.enter(MAIN, inner);
        // The usual order at the end of a program.
        debuggee.vmDeath();
        assertFalse(service.isRecording());
        debuggee.vmDisconnect();
        debuggee.events.onError(new VMDisconnectedException());

        List<SpanData> spans = allSpansAfterSessionEnd();
        assertEquals(2, spans.size());
        assertPartial(spans.get(0), "vm_terminated");
        assertPartial(spans.get(1), "vm_terminated");
        assertEquals(spans.get(0).getEndEpochNanos(), spans.get(1).getEndEpochNanos());
        assertFalse("The session has ended.", service.start(CONFIGURATION));
    }

    @Test(timeout = 10000)
    public void lostConnectionEndsTheRecording() {
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.vmDisconnect();
        assertPartial(onlySpanAfterSessionEnd(), "vm_disconnected");
    }

    @Test(timeout = 10000)
    public void endOfTheEventHubEndsTheRecording() {
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.events.onError(new VMDisconnectedException());
        assertPartial(onlySpanAfterSessionEnd(), "vm_disconnected");
    }

    @Test(timeout = 10000)
    public void failedEventSubscriptionEndsTheRecording() {
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.events.onError(new IllegalStateException("subscriber failed"));
        assertPartial(onlySpanAfterSessionEnd(), "event_subscription_failed");
        assertFalse("Without events, a new recording would stay empty.", service.start(CONFIGURATION));
    }

    @Test(timeout = 10000)
    public void sessionEndDoesNotBlockTheEventHub() {
        CountDownLatch cleanupRunning = new CountDownLatch(1);
        CountDownLatch finishCleanup = new CountDownLatch(1);
        AtomicReference<Thread> cleanupThread = new AtomicReference<>();
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.beforeDelete = () -> {
            cleanupThread.set(Thread.currentThread());
            cleanupRunning.countDown();
            awaitLatch(finishCleanup);
        };

        // This thread plays the EventHub. It returns although the cleanup cannot finish yet.
        debuggee.vmDeath();
        awaitLatch(cleanupRunning);
        assertNotSame(Thread.currentThread(), cleanupThread.get());
        assertTrue(cleanupThread.get().isDaemon());
        assertEquals("The SDK must stay open until the cleanup is done.", 1, exporter.shutdown.getCount());

        finishCleanup.countDown();
        assertPartial(onlySpanAfterSessionEnd(), "vm_terminated");
    }

    @Test(timeout = 10000)
    public void sessionEndDuringStopLetsStopFinish() throws Exception {
        CountDownLatch cleanupRunning = new CountDownLatch(1);
        CountDownLatch finishCleanup = new CountDownLatch(1);
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.beforeDelete = () -> {
            cleanupRunning.countDown();
            awaitLatch(finishCleanup);
        };
        CompletableFuture<StopResult> stop = CompletableFuture.supplyAsync(service::stop);
        awaitLatch(cleanupRunning);
        debuggee.vmDeath();
        assertFalse(exporter.shutdown.await(50, TimeUnit.MILLISECONDS));

        finishCleanup.countDown();
        assertEquals(StopResult.STOPPED, stop.get(5, TimeUnit.SECONDS));
        assertPartial(onlySpanAfterSessionEnd(), "recording_stopped");
    }

    @Test(timeout = 10000)
    public void sessionEndDuringStartCancelsTheStart() throws Exception {
        CountDownLatch startRunning = new CountDownLatch(1);
        CountDownLatch finishStart = new CountDownLatch(1);
        debuggee.beforeCreate = () -> {
            startRunning.countDown();
            awaitLatch(finishStart);
        };
        CompletableFuture<Boolean> start = CompletableFuture.supplyAsync(() -> service.start(CONFIGURATION));
        awaitLatch(startRunning);
        debuggee.vmDeath();

        finishStart.countDown();
        assertFalse(start.get(5, TimeUnit.SECONDS));
        assertFalse(service.isRecording());
        assertTrue(debuggee.requestsNow().isEmpty());
        awaitLatch(exporter.shutdown);
        assertReleased();
    }

    @Test(timeout = 10000)
    public void sessionEndWithoutARecordingReleasesTheResources() throws Exception {
        service.terminate(TracingService.REASON_VM_DISCONNECTED);
        assertReleased();
        assertEquals("The SDK is only created at START.", 0, createdExporters.get());
    }

    @Test(timeout = 10000)
    public void sessionEndAfterAFailedCleanupReleasesTheResources() throws Exception {
        assertTrue(service.start(CONFIGURATION));
        debuggee.beforeDelete = () -> {
            throw new IllegalStateException("cannot delete");
        };
        assertEquals(StopResult.CLEANUP_FAILED, service.stop());
        debuggee.vmDeath();
        awaitLatch(exporter.shutdown);
        assertReleased();
    }

    @Test(timeout = 10000)
    public void cleanupRunsEvenIfTheExecutorRejectsIt() {
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        service.cleanupExecutor.shutdown();
        debuggee.vmDeath();
        assertPartial(onlySpanAfterSessionEnd(), "vm_terminated");
    }

    @Test(timeout = 30000)
    public void stopAndSessionEndAtTheSameTimeReleaseTheResourcesOnce() throws Exception {
        AtomicInteger shutdowns = new AtomicInteger();
        Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);
        Filter countShutdowns = record -> {
            if (record.getMessage().contains("exporter shut down")) {
                shutdowns.incrementAndGet();
            }
            return false;
        };
        Filter previousFilter = logger.getFilter();
        logger.setFilter(countShutdowns);
        try {
            int rounds = 200;
            for (int round = 0; round < rounds; round++) {
                FakeDebuggee jvm = new FakeDebuggee();
                ControlledSpanExporter spans = new ControlledSpanExporter();
                TracingService session = new TracingService(jvm.session(), "run", () ->
                        new TelemetryExporter(TelemetrySettings.defaults(), "run", spans), (recording, reason) -> { });
                assertTrue(session.start(CONFIGURATION));
                jvm.enter(MAIN, outer);
                CountDownLatch go = new CountDownLatch(1);
                CompletableFuture<StopResult> stop = CompletableFuture.supplyAsync(() -> {
                    awaitLatch(go);
                    return session.stop();
                });
                CompletableFuture<Void> death = CompletableFuture.runAsync(() -> {
                    awaitLatch(go);
                    jvm.vmDeath();
                });
                CompletableFuture<Void> disconnect = CompletableFuture.runAsync(() -> {
                    awaitLatch(go);
                    session.terminate(TracingService.REASON_VM_DISCONNECTED);
                });
                go.countDown();
                CompletableFuture.allOf(stop, death, disconnect).get(5, TimeUnit.SECONDS);
                assertTrue(session.cleanupExecutor.awaitTermination(5, TimeUnit.SECONDS));
                awaitLatch(spans.shutdown);
                assertEquals("The span is exported exactly once.", 1, spans.spans.size());
                assertFalse(jvm.events.hasObservers());
            }
            // The SDK logs this line at the end of its shutdown, which can be a little later.
            long deadline = System.currentTimeMillis() + 5000;
            while (shutdowns.get() < rounds && System.currentTimeMillis() < deadline) {
                sleep(1);
            }
            assertEquals(rounds, shutdowns.get());
        } finally {
            logger.setFilter(previousFilter);
        }
    }

    @Test(timeout = 10000)
    public void debuggerOperationSetsTheCutoffWithoutWaitingForTheCleanup() {
        CountDownLatch cleanupRunning = new CountDownLatch(1);
        CountDownLatch finishCleanup = new CountDownLatch(1);
        AtomicReference<Thread> cleanupThread = new AtomicReference<>();
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.beforeDelete = () -> {
            cleanupThread.set(Thread.currentThread());
            cleanupRunning.countDown();
            awaitLatch(finishCleanup);
        };

        service.stopForDebuggerOperation(TracingService.REASON_DEBUGGER_EVALUATION);
        long afterCutoff = System.currentTimeMillis();
        assertFalse("Stopped before the call returns.", service.isRecording());
        // The debugger now calls inner(). It must not become a span.
        debuggee.enter(MAIN, inner);
        debuggee.exit(MAIN, inner);
        awaitLatch(cleanupRunning);
        assertNotSame(Thread.currentThread(), cleanupThread.get());
        // More evaluations and a STOP at the same time do not start another cleanup.
        service.stopForDebuggerOperation(TracingService.REASON_DEBUGGER_EVALUATION);
        assertEquals(StopResult.NOT_RECORDING, service.stop());
        assertEquals("The client is told when the cleanup is done.", 1, notifications.size());

        sleep(20);
        finishCleanup.countDown();
        awaitNotifications(2);
        assertEquals("[true:null, false:debugger_evaluation]", notifications.toString());
        assertEquals(1, exporter.spans.size());
        assertPartial(exporter.spans.get(0), "debugger_evaluation");
        // The cleanup took at least 20 ms longer. (+1: a span may start later within the millisecond of the cutoff.)
        assertTrue(exporter.spans.get(0).getEndEpochNanos() <= TimeUnit.MILLISECONDS.toNanos(afterCutoff + 1));
        assertTrue(debuggee.requestsNow().isEmpty());
        // The session goes on, so the next recording can start.
        assertTrue(service.start(CONFIGURATION));
        assertEquals(2L, generationOfActiveRequests());
        assertEquals(1, createdExporters.get());
    }

    @Test(timeout = 10000)
    public void debuggerOperationDuringStartCancelsOnlyThisStart() throws Exception {
        CountDownLatch startRunning = new CountDownLatch(1);
        CountDownLatch finishStart = new CountDownLatch(1);
        debuggee.beforeCreate = () -> {
            startRunning.countDown();
            awaitLatch(finishStart);
        };
        CompletableFuture<Boolean> start = CompletableFuture.supplyAsync(() -> service.start(CONFIGURATION));
        awaitLatch(startRunning);
        assertTrue(service.isRecordingOrStarting());
        service.stopForDebuggerOperation(TracingService.REASON_DEBUGGER_EVALUATION);

        finishStart.countDown();
        assertFalse(start.get(5, TimeUnit.SECONDS));
        assertFalse(service.isRecordingOrStarting());
        assertTrue(debuggee.requestsNow().isEmpty());
        assertEquals("[false:debugger_evaluation]", notifications.toString());
        assertTrue("The flag must not affect the next START.", service.start(CONFIGURATION));
    }

    @Test
    public void debuggerOperationWithoutARecordingDoesNothing() {
        service.stopForDebuggerOperation(TracingService.REASON_DEBUGGER_EVALUATION);
        assertTrue(notifications.isEmpty());
        assertTrue(service.start(CONFIGURATION));
    }

    @Test(timeout = 10000)
    public void sessionEndDuringTheCleanupOfADebuggerOperationReleasesTheResources() throws Exception {
        CountDownLatch cleanupRunning = new CountDownLatch(1);
        CountDownLatch finishCleanup = new CountDownLatch(1);
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.beforeDelete = () -> {
            cleanupRunning.countDown();
            awaitLatch(finishCleanup);
        };
        service.stopForDebuggerOperation(TracingService.REASON_DEBUGGER_EVALUATION);
        awaitLatch(cleanupRunning);
        debuggee.vmDeath();
        finishCleanup.countDown();
        assertPartial(onlySpanAfterSessionEnd(), "debugger_evaluation");
        assertReleased();
    }

    @Test(timeout = 30000)
    public void stopAndDebuggerOperationsAtTheSameTimeNotifyOnce() throws Exception {
        for (int round = 1; round <= 200; round++) {
            assertTrue(service.start(CONFIGURATION));
            CountDownLatch go = new CountDownLatch(1);
            CompletableFuture<Void> evaluation = CompletableFuture.runAsync(() -> {
                awaitLatch(go);
                service.stopForDebuggerOperation(TracingService.REASON_DEBUGGER_EVALUATION);
            });
            CompletableFuture<Void> stop = CompletableFuture.runAsync(() -> {
                awaitLatch(go);
                service.stop();
            });
            go.countDown();
            CompletableFuture.allOf(evaluation, stop).get(5, TimeUnit.SECONDS);
            awaitNotifications(2 * round);
            assertEquals("true:null", notifications.get(2 * round - 2));
            assertTrue(notifications.get(2 * round - 1).startsWith("false:"));
        }
        assertEquals(400, notifications.size());
    }

    @Test
    public void clientIsToldTheReasonOfAStopButNotOfTheSessionEnd() {
        assertTrue(service.start(CONFIGURATION));
        assertEquals(StopResult.STOPPED, service.stop());
        assertTrue(service.start(CONFIGURATION));
        debuggee.vmDeath();
        allSpansAfterSessionEnd();
        assertEquals("[true:null, false:recording_stopped, true:null]", notifications.toString());
    }

    @Test
    public void uncaughtExceptionEndsTheCallsOfItsThread() throws Exception {
        long worker = 2;
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(worker, outer);
        debuggee.enter(MAIN, outer);
        debuggee.enter(MAIN, inner);
        Thread.sleep(5);
        // A method of a library can be the one that throws.
        debuggee.uncaughtException(MAIN, outer, inner, FakeDebuggee.method("java.lang.Integer", "parseInt"));
        assertEquals("inner and outer have ended, the other thread goes on.", 2, exportedSpans(2).size());

        // The UncaughtExceptionHandler runs on the same thread and is not called by the failed methods.
        EventRequest handlerRequest = lastRequest(MethodEntryRequest.class);
        Method handler = FakeDebuggee.method("handler");
        for (Method[] calls : new Method[][] {{handler}, {handler, inner}, {handler, inner}}) {
            debuggee.enter(MAIN, calls[calls.length - 1]);
            debuggee.enterSuspended(handlerRequest, MAIN, calls);
        }
        assertTrue(debuggee.requestsNow().contains(handlerRequest));
        debuggee.threadDeath(MAIN);
        assertFalse("Only needed while the thread runs.", debuggee.requestsNow().contains(handlerRequest));
        debuggee.exit(worker, outer);
        assertEquals(StopResult.STOPPED, service.stop());

        List<SpanData> spans = allSpansAfterSessionEnd();
        assertEquals(6, spans.size());
        assertEquals(spans.get(1).getSpanId(), spans.get(0).getParentSpanId());
        for (SpanData failed : spans.subList(0, 2)) {
            assertEquals(StatusData.error(), failed.getStatus());
            assertEquals(Boolean.FALSE, failed.getAttributes().get(TracingService.PARTIAL_END));
            assertNull(failed.getAttributes().get(TracingService.PARTIAL_END_REASON));
            assertEquals("All failed calls end at the same time.",
                    spans.get(0).getEndEpochNanos(), failed.getEndEpochNanos());
            assertTrue(failed.getEndEpochNanos() >= failed.getStartEpochNanos());
        }
        SpanData handlerSpan = spans.get(4);
        for (SpanData span : spans.subList(2, 5)) {
            assertPartial(span, "method_exit_missing");
        }
        assertFalse(handlerSpan.getParentSpanContext().isValid());
        assertEquals(handlerSpan.getSpanId(), spans.get(2).getParentSpanId());
        assertEquals(handlerSpan.getSpanId(), spans.get(3).getParentSpanId());
        assertEquals(Boolean.FALSE, spans.get(5).getAttributes().get(TracingService.PARTIAL_END));
    }

    @Test
    public void unexpectedCallStackAfterAnUncaughtExceptionEndsTheRecordingOfItsThread() {
        assertTrue(service.start(CONFIGURATION));
        int requests = debuggee.requestsNow().size();
        debuggee.enter(MAIN, outer);
        debuggee.uncaughtException(MAIN, outer);
        EventRequest handlerRequest = lastRequest(MethodEntryRequest.class);
        // outer is still running, so the exception was caught after all.
        debuggee.enterSuspended(handlerRequest, MAIN, outer, inner);
        assertEquals(requests, debuggee.requestsNow().size());
        debuggee.enter(MAIN, inner);
        assertEquals(StopResult.STOPPED, service.stop());
        assertEquals("demo.Demo.outer", names(allSpansAfterSessionEnd()));
    }

    @Test
    public void stopDeletesTheRequestsOfAFailedThread() {
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.uncaughtException(MAIN, outer);
        debuggee.enterSuspended(lastRequest(MethodEntryRequest.class), MAIN, inner);
        assertEquals(StopResult.STOPPED, service.stop());
        assertTrue(debuggee.requestsNow().isEmpty());
        assertPartial(allSpansAfterSessionEnd().get(1), "recording_stopped");
    }

    private EventRequest lastRequest(Class<? extends EventRequest> type) {
        List<EventRequest> requests = debuggee.requestsNow();
        requests.removeIf(request -> !type.isInstance(request));
        return requests.get(requests.size() - 1);
    }

    @Test
    public void caughtExceptionEndsOnlyTheCallsThatAreGone() throws Exception {
        long worker = 2;
        assertTrue(service.start(CONFIGURATION));
        int requests = debuggee.requestsNow().size();
        debuggee.enter(MAIN, outer);
        debuggee.enter(MAIN, inner);
        debuggee.enter(MAIN, inner);
        long beforeException = System.currentTimeMillis();
        debuggee.caughtException(MAIN, outer, inner, inner);
        EventRequest breakpoint = lastRequest(BreakpointRequest.class);
        // Other threads go on in the meantime, and can have an exception too.
        debuggee.enter(worker, outer);
        debuggee.caughtException(worker, outer);
        EventRequest workerBreakpoint = lastRequest(BreakpointRequest.class);
        debuggee.breakpoint(workerBreakpoint, worker, outer);
        debuggee.exit(worker, outer);
        long afterException = System.currentTimeMillis();
        Thread.sleep(20);
        debuggee.breakpoint(breakpoint, MAIN, outer, inner);
        assertEquals("The breakpoints are only temporary.", requests, debuggee.requestsNow().size());
        debuggee.exit(MAIN, inner);
        debuggee.exit(MAIN, outer);
        assertEquals(StopResult.STOPPED, service.stop());

        List<SpanData> spans = allSpansAfterSessionEnd();
        assertEquals("demo.Demo.outer,demo.Demo.inner,demo.Demo.inner,demo.Demo.outer", names(spans));
        SpanData failed = spans.get(1);
        assertEquals(StatusData.error(), failed.getStatus());
        long end = TimeUnit.NANOSECONDS.toMillis(failed.getEndEpochNanos());
        assertTrue("The call ended with the exception, not at the breakpoint.",
                end >= beforeException && end <= afterException);
        for (SpanData span : spans) {
            assertEquals(Boolean.FALSE, span.getAttributes().get(TracingService.PARTIAL_END));
            assertEquals(span == failed ? StatusData.error() : StatusData.unset(), span.getStatus());
        }
    }

    @Test
    public void unexpectedEventsBeforeTheCatchBlockEndTheRecordingOfTheThread() {
        List<Runnable> unexpected = List.of(
            () -> debuggee.enter(MAIN, inner),
            () -> debuggee.exit(MAIN, inner),
            () -> debuggee.caughtException(MAIN, outer, inner),
            () -> debuggee.uncaughtException(MAIN, outer, inner),
            // The breakpoint is reached, but with another call stack.
            () -> debuggee.breakpoint(lastRequest(BreakpointRequest.class), MAIN, inner),
            () -> debuggee.breakpoint(lastRequest(BreakpointRequest.class), MAIN, outer, inner, inner));
        for (Runnable event : unexpected) {
            assertTrue(service.start(CONFIGURATION));
            int requests = debuggee.requestsNow().size();
            debuggee.enter(MAIN, outer);
            debuggee.enter(MAIN, inner);
            debuggee.caughtException(MAIN, outer, inner);
            EventRequest breakpoint = lastRequest(BreakpointRequest.class);
            event.run();
            assertEquals(requests, debuggee.requestsNow().size());
            // Too late, and the thread is not recorded any more.
            debuggee.breakpoint(breakpoint, MAIN, outer);
            debuggee.exit(MAIN, outer);
            assertEquals(StopResult.STOPPED, service.stop());
        }
        List<SpanData> spans = allSpansAfterSessionEnd();
        assertEquals(2 * unexpected.size(), spans.size());
        spans.forEach(span -> assertPartial(span, "exception_reconciliation_failed"));
    }

    @Test
    public void unreachedCatchBreakpointIsDeleted() {
        assertTrue(service.start(CONFIGURATION));
        int requests = debuggee.requestsNow().size();
        debuggee.enter(MAIN, outer);
        debuggee.caughtException(MAIN, outer);
        debuggee.threadDeath(MAIN);
        assertEquals("The thread has ended.", requests, debuggee.requestsNow().size());

        debuggee.enter(MAIN, outer);
        debuggee.caughtException(MAIN, outer);
        EventRequest breakpoint = lastRequest(BreakpointRequest.class);
        assertEquals(StopResult.STOPPED, service.stop());
        assertTrue("The recording has ended.", debuggee.requestsNow().isEmpty());
        // An event that was still in the queue must not change the next recording.
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.breakpoint(breakpoint, MAIN);
        debuggee.exit(MAIN, outer);
        assertEquals(StopResult.STOPPED, service.stop());

        List<SpanData> spans = allSpansAfterSessionEnd();
        assertPartial(spans.get(0), "thread_terminated");
        assertPartial(spans.get(1), "recording_stopped");
        assertEquals(StatusData.unset(), spans.get(2).getStatus());
        assertEquals(Boolean.FALSE, spans.get(2).getAttributes().get(TracingService.PARTIAL_END));
    }

    @Test
    public void failedCatchBreakpointEndsTheRecordingOfTheThread() {
        assertTrue(service.start(CONFIGURATION));
        debuggee.beforeBreakpoint = () -> {
            throw new IllegalStateException("no breakpoint");
        };
        debuggee.enter(MAIN, outer);
        debuggee.caughtException(MAIN, outer);
        assertEquals(StopResult.STOPPED, service.stop());
        assertPartial(allSpansAfterSessionEnd().get(0), "exception_reconciliation_failed");
    }

    @Test
    public void exceptionCaughtByAClassLoaderDoesNotEndTheRecording() {
        Method loadClass = FakeDebuggee.method("java.lang.ClassLoader", "loadClass");
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        debuggee.caughtException(MAIN, outer, loadClass, loadClass);
        debuggee.breakpoint(lastRequest(BreakpointRequest.class), MAIN, outer, loadClass);
        debuggee.exit(MAIN, outer);
        assertEquals(StopResult.STOPPED, service.stop());
        assertEquals(StatusData.unset(), allSpansAfterSessionEnd().get(0).getStatus());
    }

    @Test
    public void unclearExceptionEndsTheRecordingOfItsThread() {
        ThreadReference unreadable = FakeDebuggee.fake(ThreadReference.class, (proxy, method, args) -> {
            if ("frames".equals(method.getName())) {
                throw new IncompatibleThreadStateException("not suspended");
            }
            return MAIN;
        });
        ThreadReference[] threads = {
            FakeDebuggee.suspendedThread(MAIN, FakeDebuggee.nativeMethod("invoke"), outer, inner),
            FakeDebuggee.suspendedThread(MAIN, FakeDebuggee.method("java.lang.Other", "<clinit>"), outer, inner),
            FakeDebuggee.suspendedThread(MAIN, outer, inner, FakeDebuggee.method("java.lang.ClassLoader", "loadClass")),
            FakeDebuggee.suspendedThread(MAIN, outer),
            FakeDebuggee.suspendedThread(MAIN, outer, inner, inner),
            FakeDebuggee.suspendedThread(MAIN, inner, outer),
            unreadable,
        };
        long worker = 2;
        for (ThreadReference thread : threads) {
            assertTrue(service.start(CONFIGURATION));
            debuggee.enter(worker, outer);
            debuggee.enter(MAIN, outer);
            debuggee.enter(MAIN, inner);
            debuggee.uncaughtException(thread);
            // Ignored, because the thread is not recorded any more.
            debuggee.enter(MAIN, inner);
            debuggee.uncaughtException(MAIN, outer, inner);
            debuggee.exit(worker, outer);
            assertEquals(StopResult.STOPPED, service.stop());
        }
        List<SpanData> spans = allSpansAfterSessionEnd();
        assertEquals(3 * threads.length, spans.size());
        for (int i = 0; i < spans.size(); i += 3) {
            assertPartial(spans.get(i), "exception_reconciliation_failed");
            assertPartial(spans.get(i + 1), "exception_reconciliation_failed");
            assertEquals(Boolean.FALSE, spans.get(i + 2).getAttributes().get(TracingService.PARTIAL_END));
        }
    }

    @Test
    public void virtualThreadsDoNotChangeTheRecording() {
        Assume.assumeTrue("Virtual threads need Java 21.", Runtime.version().feature() >= 21);
        long virtual = FakeDebuggee.VIRTUAL;
        assertTrue(service.start(CONFIGURATION));
        debuggee.enter(MAIN, outer);
        List<EventRequest> requests = debuggee.requestsNow();
        debuggee.threadStart(virtual);
        debuggee.enter(virtual, outer);
        debuggee.enter(virtual, inner);
        // An exit without an entry would be a stack mismatch, and both exceptions would need a reaction.
        debuggee.exit(virtual, outer);
        debuggee.caughtException(virtual, outer, inner);
        debuggee.uncaughtException(virtual, outer, inner);
        assertEquals("No breakpoint and no handler requests.", requests, debuggee.requestsNow());
        assertEquals("The program can forget the exceptions.", 2, debuggee.releasedExceptions.get());
        debuggee.threadDeath(virtual);
        debuggee.exit(MAIN, outer);

        SpanData span = onlySpanAfterSessionEnd();
        assertEquals("demo.Demo.outer", span.getName());
        assertEquals(Boolean.FALSE, span.getAttributes().get(TracingService.PARTIAL_END));
    }

    /** The adapter can be so late that the JVM has already forgotten the thread of an event. */
    @Test
    public void platformThreadIsRecordedAfterItsEnd() {
        Assume.assumeTrue("Virtual threads need Java 21.", Runtime.version().feature() >= 21);
        long platform = FakeDebuggee.COLLECTED;
        long virtual = FakeDebuggee.COLLECTED + 1;
        assertTrue(service.start(CONFIGURATION));
        // The JVM reports the starts of platform threads only.
        debuggee.threadStart(platform);
        debuggee.enter(platform, outer);
        debuggee.enter(virtual, inner);
        debuggee.exit(platform, outer);
        debuggee.exit(virtual, inner);
        debuggee.threadDeath(platform);

        assertEquals("demo.Demo.outer", onlySpanAfterSessionEnd().getName());
    }

    @Test
    public void exceptionsDoNotStayInTheMemoryOfTheProgram() {
        assertTrue(service.start(CONFIGURATION));
        ThreadReference thread = FakeDebuggee.suspendedThread(MAIN);
        ExceptionRequest request = debuggee.request(ExceptionRequest.class);
        // Also if no recorded method is running.
        debuggee.send(debuggee.exceptionEvent(request, thread, null));
        assertEquals(1, debuggee.releasedExceptions.get());

        // The user selected this exception too, and VS Code still shows it.
        EventRequest userRequest = FakeDebuggee.fake(EventRequest.class, (proxy, method, args) -> null);
        debuggee.send(debuggee.exceptionEvent(request, thread, null), debuggee.exceptionEvent(userRequest, thread, null));
        assertEquals(1, debuggee.releasedExceptions.get());
    }

    /** The spans that have ended so far. The batch processor exports them later without a flush. */
    private List<SpanData> exportedSpans(int count) throws InterruptedException {
        for (int i = 0; i < 700 && exporter.spans.size() < count; i++) {
            Thread.sleep(10);
        }
        return exporter.spans;
    }

    private void awaitNotifications(int count) {
        while (notifications.size() < count) {
            sleep(1);
        }
    }

    private void assertReleased() throws InterruptedException {
        assertTrue(service.cleanupExecutor.awaitTermination(5, TimeUnit.SECONDS));
        assertFalse("The EventHub subscription must be gone.", debuggee.events.hasObservers());
    }

    private SpanData onlySpanAfterSessionEnd() {
        List<SpanData> spans = allSpansAfterSessionEnd();
        assertEquals(1, spans.size());
        return spans.get(0);
    }

    private static void assertPartial(SpanData span, String reason) {
        assertEquals(Boolean.TRUE, span.getAttributes().get(TracingService.PARTIAL_END));
        assertEquals(reason, span.getAttributes().get(TracingService.PARTIAL_END_REASON));
        assertEquals(StatusData.unset(), span.getStatus());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private long generationOfActiveRequests() {
        List<EventRequest> requests = debuggee.requestsNow();
        assertEquals("One entry, one exit, one exception and one VM death request.", 4, requests.size());
        Object generation = requests.get(0).getProperty(TracingService.GENERATION_PROPERTY);
        assertNotNull(generation);
        for (EventRequest request : requests) {
            assertEquals(generation, request.getProperty(TracingService.GENERATION_PROPERTY));
        }
        return (Long) generation;
    }

    /** Ends the session (if it has not ended yet) and waits until everything is exported in the background. */
    private List<SpanData> allSpansAfterSessionEnd() {
        service.terminate(TracingService.REASON_VM_DISCONNECTED);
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
