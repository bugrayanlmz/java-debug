package com.microsoft.java.debug.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.easymock.EasyMock;
import org.junit.Test;

import com.microsoft.java.debug.core.adapter.tracing.TracingService;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventQueue;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.request.ExceptionRequest;

public class EventHubTest {
    private final List<EventSet> resumed = new CopyOnWriteArrayList<>();

    /** Eclipse's JDI delivers an event without a request if the request was deleted while the event was waiting. */
    @Test(timeout = 10000)
    public void eventsOfDeletedRequestsAreDroppedButTheirThreadIsResumed() throws Exception {
        Event deleted = event(ExceptionEvent.class, null);
        Event wanted = event(ExceptionEvent.class, request(false));
        Event vmDeath = event(VMDeathEvent.class, null);
        EventSet onlyDeleted = set(deleted);
        EventSet both = set(deleted, wanted);
        EventSet end = set(vmDeath);

        EventHub hub = new EventHub();
        List<Event> received = new CopyOnWriteArrayList<>();
        CountDownLatch ended = new CountDownLatch(1);
        hub.events().subscribe(debugEvent -> {
            received.add(debugEvent.event);
            // Like a handler that stops the program for an exception.
            debugEvent.shouldResume = debugEvent.event instanceof VMDeathEvent;
        }, error -> ended.countDown());
        hub.start(virtualMachine(onlyDeleted, both, end));

        assertTrue(ended.await(5, TimeUnit.SECONDS));
        assertEquals(Arrays.asList(wanted, vmDeath), received);
        assertEquals("The wanted event keeps its thread stopped.", Arrays.asList(onlyDeleted, end), resumed);
    }

    /** When the client is told about the stop, it may resume the thread. Tracing must be done with it by then. */
    @Test(timeout = 10000)
    public void tracingEventsAreHandledBeforeTheClientIsTold() throws Exception {
        Event user = event(ExceptionEvent.class, request(false));
        Event tracing = event(ExceptionEvent.class, request(true));
        EventHub hub = new EventHub();
        List<Event> received = new CopyOnWriteArrayList<>();
        CountDownLatch ended = new CountDownLatch(1);
        hub.events().subscribe(debugEvent -> received.add(debugEvent.event), error -> ended.countDown());
        hub.start(virtualMachine(set(user, tracing)));

        assertTrue(ended.await(5, TimeUnit.SECONDS));
        assertEquals(Arrays.asList(tracing, user), received);
    }

    private static ExceptionRequest request(boolean tracing) {
        ExceptionRequest request = EasyMock.createNiceMock(ExceptionRequest.class);
        EasyMock.expect(request.getProperty(TracingService.TRACING_PROPERTY)).andReturn(tracing ? true : null).anyTimes();
        EasyMock.replay(request);
        return request;
    }

    private static <T extends Event> T event(Class<T> type, ExceptionRequest request) {
        T event = EasyMock.createNiceMock(type);
        EasyMock.expect(event.request()).andReturn(request).anyTimes();
        EasyMock.replay(event);
        return event;
    }

    private EventSet set(Event... events) {
        EventSet set = EasyMock.createNiceMock(EventSet.class);
        EasyMock.expect(set.iterator()).andAnswer(() -> (Iterator<Event>) Arrays.asList(events).iterator()).anyTimes();
        set.resume();
        EasyMock.expectLastCall().andAnswer(() -> {
            resumed.add(set);
            return null;
        }).anyTimes();
        EasyMock.replay(set);
        return set;
    }

    private static VirtualMachine virtualMachine(EventSet... sets) throws InterruptedException {
        BlockingQueue<EventSet> waiting = new LinkedBlockingQueue<>(Arrays.asList(sets));
        EventQueue queue = EasyMock.createMock(EventQueue.class);
        EasyMock.expect(queue.remove()).andAnswer(() -> {
            EventSet next = waiting.poll();
            if (next == null) {
                throw new VMDisconnectedException();
            }
            return next;
        }).anyTimes();
        VirtualMachine vm = EasyMock.createNiceMock(VirtualMachine.class);
        EasyMock.expect(vm.eventQueue()).andReturn(queue).anyTimes();
        EasyMock.replay(queue, vm);
        return vm;
    }
}
