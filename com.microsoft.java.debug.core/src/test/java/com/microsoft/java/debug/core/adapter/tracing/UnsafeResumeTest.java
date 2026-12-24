package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.microsoft.java.debug.core.adapter.handler.StepRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.TerminateRequestHandler;
import com.microsoft.java.debug.core.adapter.handler.ThreadsRequestHandler;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.CaughtExceptionExample;
import com.microsoft.java.debug.core.protocol.Requests;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.LocatableEvent;

/**
 * A thread of the program waits because the tracing service has to read its call stack, but the EventHub has not handled
 * the event yet. If the user resumes the thread at this moment, the recording has to end first.
 */
public class UnsafeResumeTest extends AdapterTestCase {
    private final CountDownLatch waiting = new CountDownLatch(1);
    private final CountDownLatch resumed = new CountDownLatch(1);
    private volatile ThreadReference waitingThread;

    public UnsafeResumeTest() {
        super(CaughtExceptionExample.class);
    }

    @Test(timeout = 30000)
    public void continueBeforeTheCatchBreakpointIsHandled() throws Exception {
        resumeWhileWaitingAt(BreakpointEvent.class, () -> continueThread(waitingThread));
        // The exception was handled, but it is not known where it was caught.
        assertRecordingEndedFirst();
    }

    @Test(timeout = 30000)
    public void continueBeforeTheExceptionIsHandled() throws Exception {
        resumeWhileWaitingAt(ExceptionEvent.class, () -> continueThread(waitingThread));
        assertRecordingEndedFirst();
    }

    @Test(timeout = 30000)
    public void stepBeforeTheCatchBreakpointIsHandled() throws Exception {
        CountDownLatch stepEnded = new CountDownLatch(1);
        afterStop = thread -> stepEnded.countDown();
        resumeWhileWaitingAt(BreakpointEvent.class, () -> {
            Requests.NextArguments arguments = new Requests.NextArguments();
            arguments.threadId = waitingThread.uniqueID();
            handle(new StepRequestHandler(), Command.NEXT, arguments);
        });
        assertRecordingEndedFirst();
        assertTrue("The step itself works.", stepEnded.await(10, TimeUnit.SECONDS));
        assertEquals(Collections.singletonList("step in main"), stops);
    }

    @Test(timeout = 30000)
    public void continueAllBeforeTheCatchBreakpointIsHandled() throws Exception {
        resumeWhileWaitingAt(BreakpointEvent.class, () -> resumeSeveral(Command.CONTINUEALL));
        assertRecordingEndedFirst();
    }

    @Test(timeout = 30000)
    public void continueOthersBeforeTheCatchBreakpointIsHandled() throws Exception {
        resumeWhileWaitingAt(BreakpointEvent.class, () -> resumeSeveral(Command.CONTINUEOTHERS));
        assertRecordingEndedFirst();
    }

    @Test(timeout = 30000)
    public void terminateNeedsNoExplanation() throws Exception {
        resumeWhileWaitingAt(BreakpointEvent.class, () ->
                handle(new TerminateRequestHandler(), Command.TERMINATE, new Requests.TerminateArguments()));
        assertEquals(TracingTestHelper.lines("main partial:vm_disconnected", "  process partial:vm_disconnected",
                "    validate partial:vm_disconnected"), tree());
        assertEquals("Only the start is reported.", Collections.singletonList(null), notifications);
    }

    private void resumeSeveral(Command command) {
        Requests.ThreadOperationArguments arguments = new Requests.ThreadOperationArguments();
        // Some other thread.
        arguments.threadId = -1;
        handle(new ThreadsRequestHandler(), command, arguments);
    }

    private void resumeWhileWaitingAt(Class<? extends LocatableEvent> eventType, Runnable resume) throws Exception {
        beforeTracing = event -> {
            if (waitingThread == null && eventType.isInstance(event) && isTracingStop(event)) {
                waitingThread = ((LocatableEvent) event).thread();
                waiting.countDown();
                awaitQuietly(resumed);
            }
        };
        Thread user = new Thread(() -> {
            awaitQuietly(waiting);
            assertTrue(recording.isRecording());
            try {
                resume.run();
            } finally {
                resumed.countDown();
            }
        });
        user.start();
        startProgram();
        user.join();
        assertFalse(recording.isRecording());
        // End the session here instead of waiting for the end of the program: if the JVM ends while the EventHub asks it
        // something, the JDK's JDI sometimes waits forever for the answer. This also happens without a recording.
        recording.terminate(TracingService.REASON_VM_DISCONNECTED);
        awaitExport();
    }

    private void assertRecordingEndedFirst() {
        // No span has an ERROR status, and recover() is missing: it ran after the cutoff.
        assertEquals(TracingTestHelper.lines("main partial:unsafe_resume", "  process partial:unsafe_resume",
                "    validate partial:unsafe_resume"), tree());
        assertEquals(Arrays.asList(null, "unsafe_resume"), notifications);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
