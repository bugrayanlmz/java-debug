package com.microsoft.java.debug.core.adapter.tracing;

import static com.microsoft.java.debug.core.adapter.tracing.TracingTestHelper.lines;
import static com.microsoft.java.debug.core.adapter.tracing.TracingTestHelper.runTracingTest;
import static com.microsoft.java.debug.core.adapter.tracing.TracingTestHelper.tree;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.microsoft.java.debug.core.IDebugSession;
import com.microsoft.java.debug.core.adapter.DebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IVirtualMachineManagerProvider;
import com.microsoft.java.debug.core.adapter.ProviderContext;
import com.microsoft.java.debug.core.adapter.handler.ConfigurationDoneRequestHandler;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.NestedCallsExample;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.RecursiveCallsExample;
import com.microsoft.java.debug.core.protocol.Events;
import com.microsoft.java.debug.core.protocol.IProtocolServer;
import com.microsoft.java.debug.core.protocol.Messages.Response;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.sun.jdi.Bootstrap;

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
    public void clientIsToldTheEndOfTheProgramOnce() throws Exception {
        List<Object> sentEvents = new CopyOnWriteArrayList<>();
        ProviderContext providers = new ProviderContext();
        providers.registerProvider(IVirtualMachineManagerProvider.class, FakeDebuggee.fake(
                IVirtualMachineManagerProvider.class, (proxy, method, args) -> Bootstrap.virtualMachineManager()));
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
