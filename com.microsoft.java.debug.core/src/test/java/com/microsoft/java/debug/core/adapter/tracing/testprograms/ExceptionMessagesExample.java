package com.microsoft.java.debug.core.adapter.tracing.testprograms;

/** Throws and catches exceptions with different kinds of messages. */
public class ExceptionMessagesExample {
    public static void main(String[] args) {
        Exception[] exceptions = {
            new IllegalStateException("invalid"), new IllegalStateException(), new OwnFieldException("real message")
        };
        for (Exception exception : exceptions) {
            try {
                fail(exception);
            } catch (Exception e) {
                recover();
            }
        }
    }

    static void fail(Exception exception) throws Exception {
        throw exception;
    }

    static void recover() {
    }

    /** Has a field with the same name as the one that contains the message in Throwable. */
    static class OwnFieldException extends Exception {
        private static final long serialVersionUID = 1L;
        final String detailMessage = "other text";

        OwnFieldException(String message) {
            super(message);
        }
    }
}
