package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.DebugUtility;
import com.microsoft.java.debug.core.IDebugSession;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.VirtualMachineManager;
import com.sun.jdi.event.Event;

import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;

/**
 * Records small programs in a real JVM with the real tracing service, EventHub and JDI requests.
 * Only the exporter is different: the spans stay in memory instead of going to a collector.
 *
 * <p>The programs run in the same JDK as the tests. To use another one: {@code ./mvnw test -Djvm=/path/to/jdk-17/bin/java}.
 */
final class TracingTestHelper {
    static final String PROGRAMS = TracingTestHelper.class.getPackage().getName() + ".testprograms.";
    private static final long TIMEOUT_SECONDS = 20;

    /** Makes reflection use native methods. JDK 17 does not know this option and does it anyway. */
    static final String NATIVE_REFLECTION = "-Djdk.reflect.useNativeAccessorOnly=true";

    /** The JDI implementation. VS Code uses the one of Eclipse, which behaves differently in some details. */
    static VirtualMachineManager virtualMachineManager = createVirtualMachineManager();

    /** Runs on the EventHub thread before the tracing service gets the event, e.g. to delay it. */
    static volatile Consumer<Event> beforeTracing = event -> { };

    private TracingTestHelper() {
    }

    private static VirtualMachineManager createVirtualMachineManager() {
        if (!Boolean.getBoolean("explorviz.test.eclipseJdi")) {
            return Bootstrap.virtualMachineManager();
        }
        try {
            // Only on the class path if the tests are started as described in README.md.
            return (VirtualMachineManager) Class.forName("org.eclipse.jdi.Bootstrap").getMethod("virtualMachineManager").invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Eclipse's JDI is not on the class path", e);
        }
    }

    /**
     * Runs the program from its start to its end and records all of its classes.
     * Fails if the tracing service logs a warning, unless the warning contains one of the expected texts.
     *
     * @return the spans as they were just before the OpenTelemetry SDK was shut down.
     */
    static List<SpanData> runTracingTest(Class<?> program, String... expectedWarnings) throws Exception {
        return runTracingTestWith("", program, expectedWarnings);
    }

    /** Like {@link #runTracingTest}, but with options for the JVM of the program. */
    static List<SpanData> runTracingTestWith(String vmArguments, Class<?> program, String... expectedWarnings) throws Exception {
        SnapshotExporter exporter = new SnapshotExporter();
        List<String> problems = new CopyOnWriteArrayList<>();
        String output = "";
        Handler logHandler = collectWarnings(problems, expectedWarnings);
        Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);

        IDebugSession session = launch(program, vmArguments);
        session.getEventHub().events().subscribe(debugEvent -> beforeTracing.accept(debugEvent.event), error -> { });
        TracingService service = null;
        logger.addHandler(logHandler);
        try {
            service = new TracingService(session, "test-run",
                    () -> new TelemetryExporter(TelemetrySettings.defaults(), "test-run", exporter, SimpleSpanProcessor::create),
                    (recording, reason) -> { });
            // The same order as ConfigurationDoneRequestHandler: the program has not started to run yet.
            assertTrue(service.start(TracingConfiguration.of(new String[] {PROGRAMS + "*"}, new String[0])));
            session.start();
            if (!exporter.shutdown.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("The program or the recording did not end. Warnings: " + problems);
            }
            if (session.process().waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                output = output(session);
            }
        } finally {
            if (service != null) {
                service.terminate(TracingService.REASON_VM_DISCONNECTED);
            }
            end(session);
            logger.removeHandler(logHandler);
        }
        if (!problems.isEmpty()) {
            throw new AssertionError("Unexpected warnings of the tracing service: " + problems + "\n" + output);
        }
        return exporter.spans;
    }

    /** Starts the program in its own JVM, which waits until the session is started. */
    static IDebugSession launch(Class<?> program) throws Exception {
        return launch(program, "");
    }

    static IDebugSession launch(Class<?> program, String vmArguments) throws Exception {
        String classPath = new File(program.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath();
        String java = new File(System.getProperty("java.home"), "bin/java").getPath();
        return DebugUtility.launch(virtualMachineManager, program.getName(), "", vmArguments, "", classPath, null, null, java);
    }

    /** Makes sure that no JVM is left, also if a thread of the program is still suspended. The EventHub ends with it. */
    static void end(IDebugSession session) throws InterruptedException {
        session.process().destroyForcibly().waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Describes the spans as a tree, one line per method call, in the order of their start:
     * <pre>
     * main
     *   process ERROR
     *   recover
     * </pre>
     * Names are relative to the program. Spans that were ended as partial show the reason, e.g. "main partial:vm_terminated".
     * Fails if a parent is missing or belongs to a different trace.
     */
    static String tree(Class<?> program, List<SpanData> spans) {
        List<SpanData> roots = spans.stream().filter(span -> !SpanId.isValid(span.getParentSpanId())).collect(Collectors.toList());
        assertEquals("Every root span has its own trace.", roots.size(),
                roots.stream().map(SpanData::getTraceId).distinct().count());
        StringBuilder result = new StringBuilder();
        int printed = appendChildren(result, program, spans, roots, "");
        assertEquals("Spans without an existing parent in:\n" + result, spans.size(), printed);
        return result.toString();
    }

    private static int appendChildren(StringBuilder result, Class<?> program, List<SpanData> all, List<SpanData> children,
            String indentation) {
        int printed = 0;
        children.sort(Comparator.comparingLong(SpanData::getStartEpochNanos));
        for (SpanData span : children) {
            assertTrue("A span must not end before it starts: " + span, span.getEndEpochNanos() >= span.getStartEpochNanos());
            result.append(indentation).append(describe(program, span)).append('\n');
            List<SpanData> next = all.stream()
                    .filter(other -> other.getParentSpanId().equals(span.getSpanId()) && other.getTraceId().equals(span.getTraceId()))
                    .collect(Collectors.toList());
            printed += 1 + appendChildren(result, program, all, next, indentation + "  ");
        }
        return printed;
    }

    private static String describe(Class<?> program, SpanData span) {
        String text = span.getName().replace(program.getName() + ".", "").replace(PROGRAMS, "");
        if (span.getStatus().getStatusCode() == StatusCode.ERROR) {
            text += " ERROR";
        }
        Boolean partial = span.getAttributes().get(TracingService.PARTIAL_END);
        String reason = span.getAttributes().get(TracingService.PARTIAL_END_REASON);
        assertEquals("Exactly the partial spans have a reason: " + span, Boolean.TRUE.equals(partial), reason != null);
        return partial == null ? text + " without partial_end" : partial ? text + " partial:" + reason : text;
    }

    /** The expected tree of {@link #tree}, one argument per line. */
    static String lines(String... lines) {
        return String.join("\n", lines) + "\n";
    }

    private static Handler collectWarnings(List<String> problems, String... expected) {
        return new Handler() {
            @Override
            public void publish(LogRecord record) {
                String message = String.valueOf(record.getMessage());
                if (record.getLevel().intValue() < Level.WARNING.intValue() || !message.startsWith("ExplorViz tracing")) {
                    return;
                }
                for (String text : expected) {
                    if (message.contains(text)) {
                        return;
                    }
                }
                problems.add(message + (record.getThrown() == null ? "" : " " + record.getThrown()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
    }

    /** What the program printed. Call this after the JVM has ended by itself, because destroying it closes the streams. */
    private static String output(IDebugSession session) throws IOException {
        try (InputStream out = session.process().getInputStream(); InputStream err = session.process().getErrorStream()) {
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            out.transferTo(text);
            err.transferTo(text);
            return "Output of the program: " + new String(text.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** InMemorySpanExporter forgets its spans at shutdown, and the tracing service shuts it down when the program ends. */
    static final class SnapshotExporter implements SpanExporter {
        final CountDownLatch shutdown = new CountDownLatch(1);
        volatile List<SpanData> spans;
        private final InMemorySpanExporter delegate = InMemorySpanExporter.create();

        @Override
        public CompletableResultCode export(Collection<SpanData> batch) {
            return delegate.export(batch);
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            spans = new ArrayList<>(delegate.getFinishedSpanItems());
            shutdown.countDown();
            return delegate.shutdown();
        }
    }
}
