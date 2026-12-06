package org.hongxi.jaws.extensions.qos;

import org.slf4j.LoggerFactory;

/**
 * Resolves which {@link LoggerBackend} can drive the logging implementation
 * actually on the classpath, once per JVM. Only the slf4j facade is touched
 * here — the backend is selected by the binding's class name and wired through
 * reflection — so probing never links against an optional logging library and
 * never fails a process that ships a binding this feature cannot tune.
 * <p>
 * Typical scenario: the logger commands call {@link #detect()} on each request;
 * a null result means runtime level tuning is unavailable and they say so
 * instead of pretending the change took effect.
 */
final class LoggerSupport {

    private static volatile LoggerBackend backend;
    private static volatile boolean probed;

    private LoggerSupport() {
    }

    /**
     * @return the backend for the active slf4j binding, or null when none is supported
     */
    static LoggerBackend detect() {
        if (probed) {
            return backend;
        }
        synchronized (LoggerSupport.class) {
            if (!probed) {
                backend = probe();
                probed = true;
            }
            return backend;
        }
    }

    private static LoggerBackend probe() {
        try {
            Object factory = LoggerFactory.getILoggerFactory();
            if (factory != null && factory.getClass().getName().startsWith("ch.qos.logback.classic.")) {
                return new LogbackBackend(factory);
            }
            return null;
        } catch (Throwable t) {
            // An unusable or unexpected binding simply means no runtime tuning here.
            return null;
        }
    }
}
