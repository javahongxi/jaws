package org.hongxi.jaws.extensions.qos;

import java.util.List;

/**
 * A pluggable view of the running JVM's logging backend, so the QoS logger
 * commands can read and change levels without the command classes binding to a
 * specific logging implementation. The only current implementation drives
 * logback through reflection; a Log4j2 backend would slot in here unchanged.
 * <p>
 * Level names are the conventional upper-case set (TRACE, DEBUG, INFO, WARN,
 * ERROR, OFF, ALL); a logger is addressed by its dotted name, with {@code root}
 * denoting the tree root.
 * <p>
 * Typical scenario: {@link LoggerSupport} hands the commands whichever backend
 * matches the binding actually on the classpath, or none when it cannot tune
 * the logging implementation in use.
 */
interface LoggerBackend {

    /** Human-readable backend name reported in command output, e.g. {@code logback}. */
    String name();

    /**
     * @param logger dotted logger name, {@code root} for the tree root
     * @return the effective level of the logger, or a placeholder when unknown
     */
    String getLevel(String logger);

    /**
     * Changes the level of one logger.
     *
     * @param logger dotted logger name, {@code root} for the tree root
     * @param level  upper-case level name already validated by the caller
     * @return the effective level in force before the change
     */
    String setLevel(String logger, String level);

    /**
     * @return every logger the backend knows, sorted by name, with its effective level
     */
    List<LoggerLevel> list();

    /** A logger name paired with its effective level, for listing. */
    record LoggerLevel(String name, String level) {
    }
}
