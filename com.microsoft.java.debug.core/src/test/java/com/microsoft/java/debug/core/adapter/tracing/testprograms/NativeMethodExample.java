package com.microsoft.java.debug.core.adapter.tracing.testprograms;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * A native method catches the exception of a Java method that it has called, and throws a different one. No own native
 * code is needed for this: reflection does it if it uses its native implementation. JDK 17 uses it for the first calls
 * of a method, and newer versions with -Djdk.reflect.useNativeAccessorOnly=true.
 */
public class NativeMethodExample {
    public static void main(String[] args) throws Exception {
        Thread worker = new Thread(new Worker());
        worker.start();
        worker.join();
        done();
    }

    static void done() {
    }

    static class Worker implements Runnable {
        @Override
        public void run() {
            try {
                Method validate = Worker.class.getDeclaredMethod("validate");
                validate.invoke(null);
            } catch (IllegalStateException e) {
                neverCalled();
            } catch (InvocationTargetException e) {
                recover();
            } catch (ReflectiveOperationException e) {
                neverCalled();
            }
        }

        static void validate() {
            throw new IllegalStateException("invalid");
        }

        static void recover() {
        }

        static void neverCalled() {
        }
    }
}
