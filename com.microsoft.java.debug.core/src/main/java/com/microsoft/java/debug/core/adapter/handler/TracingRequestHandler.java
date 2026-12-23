package com.microsoft.java.debug.core.adapter.handler;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.microsoft.java.debug.core.adapter.AdapterUtils;
import com.microsoft.java.debug.core.adapter.ErrorCode;
import com.microsoft.java.debug.core.adapter.IDebugAdapterContext;
import com.microsoft.java.debug.core.adapter.IDebugRequestHandler;
import com.microsoft.java.debug.core.adapter.tracing.TracingConfiguration;
import com.microsoft.java.debug.core.adapter.tracing.TracingService;
import com.microsoft.java.debug.core.protocol.Messages.Response;
import com.microsoft.java.debug.core.protocol.Requests.Arguments;
import com.microsoft.java.debug.core.protocol.Requests.Command;
import com.microsoft.java.debug.core.protocol.Requests.StartTracingArguments;

/** START and STOP from the client. The tracing service reports the new state with a TracingStateEvent. */
public class TracingRequestHandler implements IDebugRequestHandler {

    @Override
    public List<Command> getTargetCommands() {
        return Arrays.asList(Command.STARTTRACING, Command.STOPTRACING);
    }

    @Override
    public CompletableFuture<Response> handle(Command command, Arguments arguments, Response response,
            IDebugAdapterContext context) {
        TracingService tracing = context.getTracingService();
        if (tracing == null) {
            return AdapterUtils.createAsyncErrorResponse(response, ErrorCode.EMPTY_DEBUG_SESSION,
                    "No active debug session.");
        }

        try {
            if (command == Command.STARTTRACING) {
                // Manual START during a running session is completed in M6 (span stacks from the JVM call stack).
                StartTracingArguments args = (StartTracingArguments) arguments;
                String[] includes = args != null ? args.classIncludeFilters : null;
                String[] excludes = args != null ? args.classExcludeFilters : null;
                if (!tracing.start(TracingConfiguration.of(includes, excludes))) {
                    return AdapterUtils.createAsyncErrorResponse(response, ErrorCode.UNKNOWN_FAILURE,
                            "Tracing is already active, the previous recording is still being stopped, "
                                    + "the debugger ran code of the program, or the debug session has ended.");
                }
            } else {
                switch (tracing.stop()) {
                    case EXPORT_INCOMPLETE:
                        return AdapterUtils.createAsyncErrorResponse(response, ErrorCode.UNKNOWN_FAILURE,
                                "The recording was stopped, but not all spans could be exported. "
                                        + "Is the OpenTelemetry Collector running? If it is, the program produced "
                                        + "spans faster than they could be sent. Use a narrower filter.");
                    case CLEANUP_FAILED:
                        return AdapterUtils.createAsyncErrorResponse(response, ErrorCode.UNKNOWN_FAILURE,
                                "The recording was stopped, but its JDI requests could not be removed. "
                                        + "Restart the debug session before you record again.");
                    default:
                        // STOPPED, or NOT_RECORDING, e.g. if it was stopped a moment ago.
                        break;
                }
            }
            return CompletableFuture.completedFuture(response);
        } catch (Exception e) {
            return AdapterUtils.createAsyncErrorResponse(response, ErrorCode.UNKNOWN_FAILURE, e);
        }
    }
}