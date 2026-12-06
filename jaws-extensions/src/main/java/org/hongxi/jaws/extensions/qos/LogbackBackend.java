package org.hongxi.jaws.extensions.qos;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Logback-backed {@link LoggerBackend}, reached entirely through reflection so
 * that this class carries no compile-time reference to any logback type. It is
 * constructed only after {@link LoggerSupport} confirms logback-classic is the
 * active slf4j binding, so loading it can never fail on a deployment that ships
 * a different logging implementation — the same probe-and-delegate split the
 * optional-dependency extensions already use.
 * <p>
 * Typical scenario: an operator raises {@code org.hongxi.jaws} to DEBUG on a
 * live provider with {@code /logger?name=org.hongxi.jaws&level=DEBUG&confirm=true}
 * and lowers it again once the incident is understood.
 */
final class LogbackBackend implements LoggerBackend {

    /** logback's root logger is named ROOT; a request for "root" maps here. */
    private static final String ROOT = "ROOT";

    private final Object context;              // ch.qos.logback.classic.LoggerContext
    private final Method getLogger;            // context.getLogger(String)
    private final Method getLoggerList;        // context.getLoggerList()
    private final Method toLevel;              // Level.toLevel(String)
    private final Method getLevel;             // logger.getLevel()
    private final Method getEffectiveLevel;    // logger.getEffectiveLevel()
    private final Method setLevel;             // logger.setLevel(Level)
    private final Method getName;              // logger.getName()

    LogbackBackend(Object context) throws ReflectiveOperationException {
        this.context = context;
        Class<?> contextClass = context.getClass();
        Class<?> levelClass = Class.forName("ch.qos.logback.classic.Level", false, contextClass.getClassLoader());
        this.getLogger = contextClass.getMethod("getLogger", String.class);
        this.getLoggerList = contextClass.getMethod("getLoggerList");
        this.toLevel = levelClass.getMethod("toLevel", String.class);
        Class<?> loggerClass = getLogger.getReturnType();
        this.getLevel = loggerClass.getMethod("getLevel");
        this.getEffectiveLevel = loggerClass.getMethod("getEffectiveLevel");
        this.setLevel = loggerClass.getMethod("setLevel", levelClass);
        this.getName = loggerClass.getMethod("getName");
    }

    @Override
    public String name() {
        return "logback";
    }

    @Override
    public String getLevel(String logger) {
        try {
            return display(getEffectiveLevel.invoke(logger(logger)));
        } catch (ReflectiveOperationException e) {
            return "(unknown)";
        }
    }

    @Override
    public String setLevel(String logger, String level) {
        try {
            Object target = logger(logger);
            Object before = getEffectiveLevel.invoke(target);
            setLevel.invoke(target, toLevel.invoke(null, level));
            return display(before);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("failed to change logback level: " + e, e);
        }
    }

    @Override
    public List<LoggerLevel> list() {
        List<LoggerLevel> result = new ArrayList<>();
        try {
            for (Object logger : (List<?>) getLoggerList.invoke(context)) {
                result.add(new LoggerLevel((String) getName.invoke(logger),
                        display(getEffectiveLevel.invoke(logger))));
            }
        } catch (ReflectiveOperationException e) {
            // Report whatever was readable before the failure rather than nothing.
        }
        result.sort((a, b) -> a.name().compareTo(b.name()));
        return result;
    }

    private Object logger(String name) throws ReflectiveOperationException {
        String resolved = (name == null || name.isEmpty() || "root".equalsIgnoreCase(name)) ? ROOT : name;
        return getLogger.invoke(context, resolved);
    }

    private static String display(Object level) {
        return level != null ? level.toString() : "(inherited)";
    }
}
