package com.microsoft.java.debug.core.adapter.tracing;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import com.sun.jdi.ObjectCollectedException;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VMDisconnectedException;

/** Tells virtual threads from platform threads. Only platform threads are recorded. */
final class VirtualThreads {
    /** ThreadReference.isVirtual() exists since JDK 21, but the debug adapter also runs with older versions. */
    private static final Method IS_VIRTUAL = findIsVirtual();

    private VirtualThreads() {
    }

    /**
     * Asks the JVM what kind of thread this is. JDI remembers the answer.
     *
     * @param unknown the result if the JVM cannot answer, because the thread or the JVM does not exist any more. An event
     *        can be handled long after its thread has ended.
     */
    static boolean isVirtual(ThreadReference thread, boolean unknown) {
        if (IS_VIRTUAL == null) {
            return false;
        }
        try {
            return (boolean) IS_VIRTUAL.invoke(thread);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof ObjectCollectedException || e.getCause() instanceof VMDisconnectedException) {
                return unknown;
            }
            throw new IllegalStateException("The kind of a thread could not be read", e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Method findIsVirtual() {
        try {
            return ThreadReference.class.getMethod("isVirtual");
        } catch (NoSuchMethodException e) {
            return null;
        }
    }
}
