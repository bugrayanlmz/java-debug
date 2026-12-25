package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.After;
import org.junit.Before;

import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.event.MethodExitEvent;

/**
 * Repeats all integration tests while the tracing service is much slower than the program: the program runs on, and its
 * method events pile up in the queue. The spans must have the same hierarchy as without the delay.
 */
public class DelayedMethodEventsTest extends TracingIntegrationTest {
    private final AtomicInteger delayedEvents = new AtomicInteger();

    @Before
    public void delayMethodEvents() {
        TracingTestHelper.beforeTracing = event -> {
            if ((event instanceof MethodEntryEvent || event instanceof MethodExitEvent)
                    && TracingService.isTracingEvent(event)) {
                // Long enough for a test program to run through all of its methods in the meantime.
                LockSupport.parkNanos(delayedEvents.getAndIncrement() == 0 ? 50_000_000 : 2_000_000);
            }
        };
    }

    @After
    public void removeDelay() {
        TracingTestHelper.beforeTracing = event -> { };
    }

    @Override
    public void nestedCalls() throws Exception {
        super.nestedCalls();
        assertTrue("The delay is used.", delayedEvents.get() > 10);
    }
}
