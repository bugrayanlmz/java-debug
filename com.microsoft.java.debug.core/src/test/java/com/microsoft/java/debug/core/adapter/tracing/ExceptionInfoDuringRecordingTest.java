package com.microsoft.java.debug.core.adapter.tracing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.microsoft.java.debug.core.adapter.handler.ExceptionInfoRequestHandler;
import com.microsoft.java.debug.core.adapter.tracing.testprograms.ExceptionMessagesExample;
import com.microsoft.java.debug.core.protocol.Requests;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.microsoft.java.debug.core.protocol.Responses;
import com.sun.jdi.ThreadReference;

/** VS Code asks for the text of the exception at every exception breakpoint. This must not end the recording. */
public class ExceptionInfoDuringRecordingTest extends AdapterTestCase {
    private final List<String> texts = new CopyOnWriteArrayList<>();
    private final CountDownLatch allTexts = new CountDownLatch(3);

    public ExceptionInfoDuringRecordingTest() {
        super(ExceptionMessagesExample.class);
    }

    @Test(timeout = 30000)
    public void textIsReadWithoutRunningCodeOfTheProgram() throws Exception {
        stopAtCaughtExceptions();
        afterStop = this::readTextAndContinue;
        runToTheEnd();
        assertEquals(Arrays.asList(
                "java.lang.IllegalStateException: invalid",
                "java.lang.IllegalStateException",
                ExceptionMessagesExample.class.getName() + "$OwnFieldException: real message"), texts);
        assertEquals("Only the start is reported.", Collections.singletonList(null), notifications);
        assertEquals(TracingTestHelper.lines("main", "  OwnFieldException.<init>",
                "  fail ERROR", "  recover", "  fail ERROR", "  recover", "  fail ERROR", "  recover"), tree());
    }

    @Test(timeout = 30000)
    public void textIsTheSameAsWithoutARecording() throws Exception {
        recording.stop();
        stopAtCaughtExceptions();
        afterStop = this::readTextAndContinue;
        startProgram();
        assertTrue(allTexts.await(20, TimeUnit.SECONDS));
        assertTrue(texts.toString(), texts.get(0).contains("java.lang.IllegalStateException: invalid"));
        assertTrue(texts.toString(), texts.get(2).contains("$OwnFieldException: real message"));
    }

    private void readTextAndContinue(ThreadReference thread) {
        Requests.ExceptionInfoArguments arguments = new Requests.ExceptionInfoArguments();
        arguments.threadId = thread.uniqueID();
        texts.add(((Responses.ExceptionInfoResponse)
                handle(new ExceptionInfoRequestHandler(), Command.EXCEPTIONINFO, arguments).body).description);
        allTexts.countDown();
        continueThread(thread);
    }
}
