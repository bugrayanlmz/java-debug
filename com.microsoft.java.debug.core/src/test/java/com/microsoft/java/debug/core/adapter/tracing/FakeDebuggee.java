package com.microsoft.java.debug.core.adapter.tracing;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import com.microsoft.java.debug.core.DebugEvent;
import com.microsoft.java.debug.core.IDebugSession;
import com.microsoft.java.debug.core.IEventHub;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.Location;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectCollectedException;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.request.ExceptionRequest;
import com.sun.jdi.StackFrame;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.event.ThreadDeathEvent;
import com.sun.jdi.event.ThreadStartEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.MethodEntryRequest;
import com.sun.jdi.request.MethodExitRequest;
import com.sun.jdi.request.VMDeathRequest;

import io.reactivex.subjects.PublishSubject;

/**
 * A debuggee without a real JVM: the test decides which JDI events arrive, on which thread and when.
 * Only the JDI calls that the tracing service uses are supported.
 */
class FakeDebuggee {
    /** From this id on, a thread is a virtual thread. */
    static final long VIRTUAL = 1000;
    /** From this id on, the JVM does not know the thread any more, because it has ended and was garbage collected. */
    static final long COLLECTED = 2000;

    /** JDI requests that exist in the fake JVM. */
    final List<EventRequest> activeRequests = new CopyOnWriteArrayList<>();
    final PublishSubject<DebugEvent> events = PublishSubject.create();

    /** How many exception objects the program may forget again. */
    final AtomicInteger releasedExceptions = new AtomicInteger();

    /** Runs before requests are deleted, e.g. to keep STOP in its cleanup phase or to let the deletion fail. */
    volatile Runnable beforeDelete = () -> { };
    /** Runs before a breakpoint is created, e.g. to let that fail. */
    volatile Runnable beforeBreakpoint = () -> { };
    /** Runs before a method entry request is created, e.g. to let START fail or to keep it in STARTING. */
    volatile Runnable beforeCreate = () -> { };

    IDebugSession session() {
        EventRequestManager manager = fake(EventRequestManager.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "createMethodEntryRequest":
                    beforeCreate.run();
                    return addRequest(MethodEntryRequest.class);
                case "createMethodExitRequest":
                    return addRequest(MethodExitRequest.class);
                case "createBreakpointRequest":
                    beforeBreakpoint.run();
                    return addRequest(BreakpointRequest.class);
                case "createExceptionRequest":
                    return addRequest(ExceptionRequest.class);
                case "createVMDeathRequest":
                    return addRequest(VMDeathRequest.class);
                case "deleteEventRequests":
                    beforeDelete.run();
                    if (((Collection<?>) args[0]).stream().anyMatch(VMDeathRequest.class::isInstance)) {
                        throw new InternalError("Eclipse's JDI cannot delete a VMDeathRequest");
                    }
                    activeRequests.removeAll((Collection<?>) args[0]);
                    return null;
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        });
        VirtualMachine vm = fake(VirtualMachine.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "canPopFrames":
                    return true;
                case "allThreads":
                    return new ArrayList<ThreadReference>();
                default:
                    return manager;
            }
        });
        IEventHub eventHub = fake(IEventHub.class, (proxy, method, args) -> events);
        return fake(IDebugSession.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getVM":
                    return vm;
                case "shouldSuspendAllThreads":
                    return false;
                default:
                    return eventHub;
            }
        });
    }

    private <T extends EventRequest> T addRequest(Class<T> type) {
        Map<Object, Object> properties = new HashMap<>();
        T request = fake(type, (proxy, method, args) -> {
            if ("putProperty".equals(method.getName())) {
                properties.put(args[0], args[1]);
            } else if ("disable".equals(method.getName())) {
                activeRequests.remove(proxy);
            }
            return "getProperty".equals(method.getName()) ? properties.get(args[0]) : null;
        });
        activeRequests.add(request);
        return request;
    }

    static Method method(String name) {
        return method("demo.Demo", name);
    }

    static Method method(String className, String name) {
        return method(className, name, false);
    }

    static Method nativeMethod(String name) {
        return method("demo.Demo", name, true);
    }

    private static Method method(String className, String name, boolean isNative) {
        ReferenceType type = fake(ReferenceType.class, (proxy, method, args) -> className);
        return fake(Method.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "name":
                    return name;
                case "declaringType":
                    return type;
                case "signature":
                    return "loadClass".equals(name) ? "(Ljava/lang/String;)Ljava/lang/Class;" : "()V";
                case "isNative":
                    return isNative;
                case "isStaticInitializer":
                    return "<clinit>".equals(name);
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        });
    }

    /** A thread whose call stack can be read. */
    static ThreadReference suspendedThread(long threadId, Method... bottomToTop) {
        List<StackFrame> frames = new ArrayList<>();
        for (Method frameMethod : bottomToTop) {
            Location location = fake(Location.class, (proxy, method, args) -> frameMethod);
            // JDI returns the top frame first.
            frames.add(0, fake(StackFrame.class, (proxy, method, args) -> location));
        }
        return thread(threadId, frames);
    }

    private static ThreadReference thread(long threadId, List<StackFrame> frames) {
        return fake(ThreadReference.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "frames":
                    return frames;
                case "isVirtual":
                    if (threadId >= COLLECTED) {
                        throw new ObjectCollectedException();
                    }
                    return threadId >= VIRTUAL;
                default:
                    return threadId;
            }
        });
    }

    /** An exception that nobody catches, thrown by the last of these methods. */
    void uncaughtException(long threadId, Method... bottomToTop) {
        uncaughtException(suspendedThread(threadId, bottomToTop));
    }

    void uncaughtException(ThreadReference thread) {
        send(exceptionEvent(request(ExceptionRequest.class), thread, null));
    }

    /** An exception that will be caught, as far as the JVM knows. */
    void caughtException(long threadId, Method... bottomToTop) {
        send(exceptionEvent(request(ExceptionRequest.class), suspendedThread(threadId, bottomToTop),
                fake(Location.class, (proxy, method, args) -> null)));
    }

    /** The thread reaches a breakpoint. The last of these methods is the one with the breakpoint. */
    void breakpoint(EventRequest request, long threadId, Method... bottomToTop) {
        ThreadReference thread = suspendedThread(threadId, bottomToTop);
        send(fake(BreakpointEvent.class,
                (proxy, method, args) -> "request".equals(method.getName()) ? request : thread));
    }

    ExceptionEvent exceptionEvent(EventRequest request, ThreadReference thread, Location catchLocation) {
        ObjectReference exception = fake(ObjectReference.class, (proxy, method, args) -> {
            if (!"enableCollection".equals(method.getName())) {
                throw new UnsupportedOperationException(method.getName());
            }
            releasedExceptions.incrementAndGet();
            return null;
        });
        return fake(ExceptionEvent.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "request":
                    return request;
                case "thread":
                    return thread;
                case "catchLocation":
                    return catchLocation;
                case "exception":
                    return exception;
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        });
    }

    void enter(long threadId, Method method) {
        send(event(MethodEntryEvent.class, request(MethodEntryRequest.class), threadId, method));
    }

    /** An entry event of a request that suspends the thread, so its call stack can be read. */
    void enterSuspended(EventRequest request, long threadId, Method... bottomToTop) {
        ThreadReference thread = suspendedThread(threadId, bottomToTop);
        Method entered = bottomToTop[bottomToTop.length - 1];
        send(fake(MethodEntryEvent.class, (proxy, method, args) -> "request".equals(method.getName()) ? request
                : "thread".equals(method.getName()) ? thread : entered));
    }

    void exit(long threadId, Method method) {
        send(event(MethodExitEvent.class, request(MethodExitRequest.class), threadId, method));
    }

    void threadStart(long threadId) {
        send(event(ThreadStartEvent.class, null, threadId, null));
    }

    void threadDeath(long threadId) {
        send(event(ThreadDeathEvent.class, null, threadId, null));
    }

    void vmDeath() {
        send(event(VMDeathEvent.class, null, 0, null));
    }

    void vmDisconnect() {
        send(event(VMDisconnectEvent.class, null, 0, null));
    }

    void send(Event event) {
        send(new Event[] {event});
    }

    /** Sends events that happened at the same place, so they are in the same event set. */
    void send(Event... eventsOfSet) {
        EventSet set = fake(EventSet.class, (proxy, method, args) -> Arrays.stream(eventsOfSet));
        for (Event event : eventsOfSet) {
            DebugEvent debugEvent = new DebugEvent();
            debugEvent.event = event;
            debugEvent.eventSet = set;
            events.onNext(debugEvent);
        }
    }

    /** The first request of this type that exists, like the JVM would use for the event. */
    <T extends EventRequest> T request(Class<T> type) {
        return activeRequests.stream().filter(type::isInstance).map(type::cast).findFirst().orElse(null);
    }

    static <T extends Event> T event(Class<T> type, EventRequest request, long threadId, Method jdiMethod) {
        ThreadReference thread = thread(threadId, null);
        return fake(type, (proxy, method, args) -> {
            switch (method.getName()) {
                case "request":
                    return request;
                case "thread":
                    return thread;
                case "method":
                    return jdiMethod;
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        });
    }

    List<EventRequest> requestsNow() {
        return new ArrayList<>(activeRequests);
    }

    static <T> T fake(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "equals":
                    return proxy == args[0];
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "fake " + type.getSimpleName();
                default:
                    return handler.invoke(proxy, method, args);
            }
        }));
    }
}
