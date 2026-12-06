package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.common.extension.Extension;

import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.util.Map;

/**
 * Reports the runtime identity of the process: framework build, JVM, OS,
 * pid and uptime — the first thing an operator checks before reading any
 * other command output.
 */
@Extension(value = VersionCommand.NAME, order = 1, keys = {QosServer.QOS_KEY})
public class VersionCommand implements QosCommand {

    static final String NAME = "version";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "show framework, JVM and process identity";
    }

    @Override
    public String execute(Map<String, String> params) {
        RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        // The implementation version only exists when the jar manifest carries
        // it; a classes-directory run (tests, IDE) reports the workspace build.
        String build = VersionCommand.class.getPackage().getImplementationVersion();

        return "framework: " + JawsConstants.FRAMEWORK_NAME
                + " (build: " + (build != null ? build : "(development)") + ")\n"
                + "pid: " + ProcessHandle.current().pid() + "\n"
                + "uptime: " + runtime.getUptime() + " ms\n"
                + "java: " + System.getProperty("java.version")
                + " (" + System.getProperty("java.vendor") + ")\n"
                + "vm: " + runtime.getVmName() + " " + runtime.getVmVersion() + "\n"
                + "os: " + System.getProperty("os.name")
                + " " + System.getProperty("os.version")
                + " " + System.getProperty("os.arch") + "\n";
    }
}
