package com.microsoft.java.debug.core.adapter.tracing;

import static com.microsoft.java.debug.core.adapter.tracing.TracingTestHelper.lines;
import static com.microsoft.java.debug.core.adapter.tracing.TracingTestHelper.runTracingTest;
import static com.microsoft.java.debug.core.adapter.tracing.TracingTestHelper.runTracingTestWith;
import static com.microsoft.java.debug.core.adapter.tracing.TracingTestHelper.tree;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Assume;
import org.junit.Test;

import com.microsoft.java.debug.core.IDebugSession;
import com.microsoft.java.debug.core.adapter.DebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IVirtualMachineManagerProvider;
import com.microsoft.java.debug.core.adapter.ProviderContext;
import com.microsoft.java.debug.core.adapter.handler.ConfigurationDoneRequestHandler;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.CaughtExceptionExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.CaughtInSameMethodExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.ClassInitializationExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.FinallyAndRethrowExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.LibraryExceptionExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.MissingClassExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.NativeMethodExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.NestedCallsExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.RecursiveCallsExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.RecursiveExceptionExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.SynchronizedExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.UncaughtExceptionExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.UncaughtInitializerExceptionExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.UncaughtLibraryExceptionExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.VirtualThreadExample;
import com.microsoft.java.debug.core.protocol.Events;
import com.microsoft.java.debug.core.protocol.IProtocolServer;
import com.microsoft.java.debug.core.protocol.Messages.Response;
import com.microsoft.java.debug.core.protocol.Requests.Command;

import io.opentelemetry.sdk.trace.data.SpanData;

/** Records programs in a real JVM and compares the spans with the calls that the program makes. */
public class TracingIntegrationTest {
    @Test(timeout = 60000)
    public void nestedCalls() throws Exception {
        assertEquals(lines(
                "main",
                "  first",
                "    leaf",
                "  second",
                "    leaf",
                "    leaf"),
                tree(NestedCallsExample.class, runTracingTest(NestedCallsExample.class)));
    }

    @Test(timeout = 60000)
    public void recursiveCalls() throws Exception {
        assertEquals(lines(
                "main",
                "  factorial",
                "    factorial",
                "      factorial",
                "        factorial",
                "          factorial",
                "  done"),
                tree(RecursiveCallsExample.class, runTracingTest(RecursiveCallsExample.class)));
    }

    @Test(timeout = 60000)
    public void exceptionCaughtByACaller() throws Exception {
        assertEquals(lines(
                "main",
                "  process ERROR",
                "    validate ERROR",
                "  recover"),
                tree(CaughtExceptionExample.class, runTracingTest(CaughtExceptionExample.class)));
    }

    @Test(timeout = 60000)
    public void exceptionCaughtInTheSameMethod() throws Exception {
        assertEquals(lines(
                "main",
                "  throwAndCatch",
                "    recover",
                "  catchFromLibrary",
                "    recover",
                "  done"),
                tree(CaughtInSameMethodExample.class, runTracingTest(CaughtInSameMethodExample.class)));
    }

    @Test(timeout = 60000)
    public void exceptionInRecursiveCalls() throws Exception {
        assertEquals(lines(
                "main",
                "  descend",
                "    descend",
                "      descend ERROR",
                "        descend ERROR",
                "          descend ERROR",
                "      done",
                "  done"),
                tree(RecursiveExceptionExample.class, runTracingTest(RecursiveExceptionExample.class)));
    }

    @Test(timeout = 60000)
    public void finallyAndRethrownExceptions() throws Exception {
        assertEquals(lines(
                "main ERROR",
                "  withFinally ERROR",
                "    replaceException ERROR",
                "      fail ERROR",
                "      describe",
                "    cleanUp",
                "  recover",
                "  withFinally ERROR",
                "    replaceException ERROR",
                "      fail ERROR",
                "      describe",
                "    cleanUp"),
                tree(FinallyAndRethrowExample.class, runTracingTest(FinallyAndRethrowExample.class)));
    }

    @Test(timeout = 60000)
    public void exceptionInSynchronizedCode() throws Exception {
        assertEquals(lines(
                "<clinit>",
                "main",
                "  synchronizedBlock ERROR",
                "    synchronizedMethod ERROR",
                "  recover",
                "  synchronizedBlock ERROR",
                "    synchronizedMethod ERROR",
                "  recover"),
                tree(SynchronizedExample.class, runTracingTest(SynchronizedExample.class)));
    }

    @Test(timeout = 60000)
    public void exceptionsAcrossLibraryMethods() throws Exception {
        assertEquals(lines(
                "main",
                "  callLibrary ERROR",
                "    Action.<init>",
                "    Action.accept ERROR",
                "  recover",
                "  Task.<init>",
                // The compiler adds a second call(), because Callable.call() returns an Object.
                "  Task.call ERROR",
                "    Task.call ERROR",
                "  recover"),
                tree(LibraryExceptionExample.class, runTracingTest(LibraryExceptionExample.class)));
    }

    @Test(timeout = 60000)
    public void exceptionInAVirtualThread() throws Exception {
        Assume.assumeTrue("Virtual threads need Java 21.", Runtime.version().feature() >= 21);
        assertEquals(lines(
                "main",
                "  Task.<init>",
                "  done",
                "Task.run",
                "  Task.validate ERROR",
                "  Task.recover"),
                tree(VirtualThreadExample.class, runTracingTest(VirtualThreadExample.class)));
    }

    @Test(timeout = 60000)
    public void uncaughtException() throws Exception {
        assertEquals(lines(
                "main",
                "  Worker.<init>",
                "  Handler.<init>",
                "  done",
                "Worker.run ERROR",
                "  Worker.prepare",
                "  Worker.process ERROR",
                "    Worker.validate ERROR",
                // The JVM does not report when the methods of the handler end, but their hierarchy is correct.
                "Handler.uncaughtException partial:method_exit_missing",
                "  Handler.report partial:method_exit_missing",
                "    Handler.format partial:method_exit_missing",
                "  Handler.report partial:method_exit_missing",
                "    Handler.format partial:method_exit_missing",
                "  Handler.retry partial:method_exit_missing",
                "    Handler.connect partial:method_exit_missing",
                "    Handler.format partial:method_exit_missing",
                "  Handler.cleanUp partial:method_exit_missing"),
                tree(UncaughtExceptionExample.class, runTracingTest(UncaughtExceptionExample.class)));
    }

    @Test(timeout = 60000)
    public void uncaughtExceptionOfALibrary() throws Exception {
        List<SpanData> spans = runTracingTest(UncaughtLibraryExceptionExample.class);
        assertEquals(lines(
                "main ERROR",
                "  parse ERROR",
                "    parse ERROR",
                "      parse ERROR"),
                tree(UncaughtLibraryExceptionExample.class, spans));
        assertEquals("All calls end at the time of the exception.", 1,
                spans.stream().map(SpanData::getEndEpochNanos).distinct().count());
    }

    @Test(timeout = 60000)
    public void exceptionInAClassInitializerEndsOnlyTheRecordingOfItsThread() throws Exception {
        assertEquals(lines(
                "main",
                "  Worker.<init>",
                "  done",
                "Worker.run partial:exception_reconciliation_failed",
                "  Settings.<clinit> partial:exception_reconciliation_failed",
                "    Settings.initialize partial:exception_reconciliation_failed"),
                tree(UncaughtInitializerExceptionExample.class, runTracingTest(UncaughtInitializerExceptionExample.class,
                        "native method or class initializer on the call stack")));
    }

    /** The JVM names a catch block in process(), but process() does not catch the exception. */
    @Test(timeout = 60000)
    public void replacedExceptionOfAClassInitializerEndsOnlyTheRecordingOfItsThread() throws Exception {
        assertEquals(lines(
                "main",
                "  Worker.<init>",
                "  done",
                "Worker.run partial:exception_reconciliation_failed",
                "  Worker.process partial:exception_reconciliation_failed",
                "    Configuration.<clinit> partial:exception_reconciliation_failed",
                "      Configuration.initialize partial:exception_reconciliation_failed"),
                tree(ClassInitializationExample.class, runTracingTest(ClassInitializationExample.class,
                        "native method or class initializer on the call stack")));
    }

    /** The JVM names the first catch block in run(), but the native method throws a different exception. */
    @Test(timeout = 60000)
    public void exceptionReplacedByANativeMethodEndsOnlyTheRecordingOfItsThread() throws Exception {
        assertEquals(lines(
                "main",
                "  Worker.<init>",
                "  done",
                "Worker.run partial:exception_reconciliation_failed",
                "  Worker.validate partial:exception_reconciliation_failed"),
                tree(NativeMethodExample.class, runTracingTestWith(TracingTestHelper.NATIVE_REFLECTION,
                        NativeMethodExample.class, "native method or class initializer on the call stack")));
    }

    @Test(timeout = 60000)
    public void missingClassIsNotTakenForAnUncaughtException() throws Exception {
        assertEquals(lines(
                "main partial:exception_reconciliation_failed",
                "  deleteOnExit",
                "    deleteOnExit",
                "      deleteOnExit",
                "        deleteOnExit",
                "          deleteOnExit",
                "            deleteOnExit",
                "              deleteOnExit",
                "                deleteOnExit",
                "                  deleteOnExit",
                "                    deleteOnExit",
                "  Task.<init>",
                "  Task.run partial:exception_reconciliation_failed"),
                tree(MissingClassExample.class, runTracingTest(MissingClassExample.class, "a class is being loaded")));
    }

    @Test(timeout = 60000)
    public void clientIsToldTheEndOfTheProgramOnce() throws Exception {
        List<Object> sentEvents = new CopyOnWriteArrayList<>();
        ProviderContext providers = new ProviderContext();
        providers.registerProvider(IVirtualMachineManagerProvider.class, FakeDebuggee.fake(
                IVirtualMachineManagerProvider.class, (proxy, method, args) -> TracingTestHelper.virtualMachineManager));
        DebugAdapterContext context = new DebugAdapterContext(
                FakeDebuggee.fake(IProtocolServer.class, (proxy, method, args) -> sentEvents.add(args[0])), providers);
        IDebugSession session = TracingTestHelper.launch(NestedCallsExample.class);
        CountDownLatch ended = new CountDownLatch(1);
        try {
            context.setDebugSession(session);
            // This context exports to a collector, so the recording must stay empty.
            context.getTracingService().start(TracingConfiguration.of(new String[] {"no.such.package.*"}, new String[0]));
            new ConfigurationDoneRequestHandler().handle(Command.CONFIGURATIONDONE, null, new Response(), context).join();
            session.getEventHub().events().subscribe(event -> { }, error -> ended.countDown(), ended::countDown);
            assertTrue("The program did not end.", ended.await(20, TimeUnit.SECONDS));
        } finally {
            TracingTestHelper.end(session);
        }
        assertEquals(1, sentEvents.stream().filter(Events.ExitedEvent.class::isInstance).count());
    }
}
