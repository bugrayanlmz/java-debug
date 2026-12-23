package com.microsoft.java.debug.core.adapter.tracing;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import com.microsoft.java.debug.core.DebugEvent;
import com.microsoft.java.debug.core.IDebugSession;
import com.microsoft.java.debug.core.IEventHub;
import com.sun.jdi.Method;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.MethodEntryEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.event.ThreadDeathEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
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
    /** JDI requests that exist in the fake JVM. */
    final List<EventRequest> activeRequests = new CopyOnWriteArrayList<>();
    final PublishSubject<DebugEvent> events = PublishSubject.create();

    /** Runs before requests are deleted, e.g. to keep STOP in its cleanup phase or to let the deletion fail. */
    volatile Runnable beforeDelete = () -> { };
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
        VirtualMachine vm = fake(VirtualMachine.class, (proxy, method, args) ->
                "canPopFrames".equals(method.getName()) ? true : manager);
        IEventHub eventHub = fake(IEventHub.class, (proxy, method, args) -> events);
        return fake(IDebugSession.class, (proxy, method, args) -> "getVM".equals(method.getName()) ? vm : eventHub);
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
        ReferenceType type = fake(ReferenceType.class, (proxy, method, args) -> "demo.Demo");
        return fake(Method.class, (proxy, method, args) -> "name".equals(method.getName()) ? name : type);
    }

    void enter(long threadId, Method method) {
        send(event(MethodEntryEvent.class, request(MethodEntryRequest.class), threadId, method));
    }

    void exit(long threadId, Method method) {
        send(event(MethodExitEvent.class, request(MethodExitRequest.class), threadId, method));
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
        DebugEvent debugEvent = new DebugEvent();
        debugEvent.event = event;
        events.onNext(debugEvent);
    }

    /** The first request of this type that exists, like the JVM would use for the event. */
    <T extends EventRequest> T request(Class<T> type) {
        return activeRequests.stream().filter(type::isInstance).map(type::cast).findFirst().orElse(null);
    }

    static <T extends Event> T event(Class<T> type, EventRequest request, long threadId, Method jdiMethod) {
        ThreadReference thread = fake(ThreadReference.class, (proxy, method, args) -> threadId);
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
