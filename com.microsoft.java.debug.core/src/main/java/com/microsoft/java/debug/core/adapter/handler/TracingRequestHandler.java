package com.microsoft.java.debug.core.adapter.handler;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

import com.microsoft.java.debug.core.Configuration;
import com.microsoft.java.debug.core.adapter.IDebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IDebugRequestHandler;
import com.microsoft.java.debug.core.protocol.Events;
import com.microsoft.java.debug.core.protocol.Messages.Response;
import com.microsoft.java.debug.core.protocol.Requests.Arguments;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.microsoft.java.debug.core.protocol.Requests.StartTracingArguments;

public class TracingRequestHandler implements IDebugRequestHandler {
    private static final Logger logger = Logger.getLogger(Configuration.LOGGER_NAME);

    private boolean recording = false;
    private String debugRunId;

    @Override
    public List<Command> getTargetCommands() {
        return Arrays.asList(Command.STARTTRACING, Command.STOPTRACING);
    }

    @Override
    public CompletableFuture<Response> handle(Command command, Arguments arguments, Response response,
            IDebugAdapterContext context) {
        if (command == Command.STARTTRACING) {
            StartTracingArguments args = (StartTracingArguments) arguments;
            debugRunId = args != null ? args.debugRunId : null;
            recording = true;
            // Step 5: turn on the JDI MethodEntry / MethodExit requests here.
        } else {
            recording = false;
            // Step 5: turn off the JDI requests and send the spans here.
        }
        logger.info("ExplorViz tracing " + (recording ? "started" : "stopped") + ", debugRunId=" + debugRunId);
        context.getProtocolServer().sendEvent(new Events.TracingStateEvent(recording, debugRunId));
        return CompletableFuture.completedFuture(response);
    }
}