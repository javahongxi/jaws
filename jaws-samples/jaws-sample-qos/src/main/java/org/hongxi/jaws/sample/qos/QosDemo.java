package org.hongxi.jaws.sample.qos;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.config.ProtocolConfig;
import org.hongxi.jaws.config.ReferenceConfig;
import org.hongxi.jaws.config.RegistryConfig;
import org.hongxi.jaws.config.ServiceConfig;
import org.hongxi.jaws.extensions.qos.QosServer;
import org.hongxi.jaws.sample.api.DemoService;

import java.util.concurrent.CountDownLatch;

/**
 * Runnable QoS endpoint demo, no external registry needed.
 *
 * <pre>
 * What it shows:
 * 1. A real service exported in-JVM (injvm protocol + local registry) so the
 *    provider-side commands have live state to report.
 * 2. The QoS HTTP endpoint on a dedicated management port, decoupled from the
 *    business port.
 * 3. Every command against a running process, via curl:
 *       curl http://127.0.0.1:22222/help
 *       curl http://127.0.0.1:22222/exported
 *       curl http://127.0.0.1:22222/loggers
 *       curl 'http://127.0.0.1:22222/logger?name=org.hongxi.jaws&level=DEBUG&confirm=true'
 *       curl -XPOST 'http://127.0.0.1:22222/offline?service=DemoService&confirm=true'
 *       curl -XPOST 'http://127.0.0.1:22222/online?service=DemoService&confirm=true'
 *
 * Run:  ./run-sample.sh qos            (or -Djaws.qos.port=NNNN to pick a port)
 * The process blocks until interrupted (Ctrl-C) so the endpoint stays reachable.
 * </pre>
 *
 * @author shenhongxi
 */
public class QosDemo {

    public static void main(String[] args) throws InterruptedException {
        System.out.println("========== Jaws QoS Demo ==========\n");

        /* 1. Export a service so the provider-side commands have real state to read. */
        ServiceConfig<DemoService> service = exportDemoService();

        /* 2. A live reference keeps the process a genuine provider + consumer of the same service. */
        referenceDemoService();

        /* 3. Start the management endpoint on its own port. */
        int port = Integer.getInteger(QosServer.QOS_PORT_PROPERTY, QosServer.DEFAULT_PORT);
        QosServer server = QosServer.start(QosServer.DEFAULT_HOST, port);

        printHints(server.getPort());

        /* 4. Keep the JVM alive by blocking here: every QoS and registry thread is
         *    a daemon, so the endpoint would otherwise vanish with a returning main.
         *    Ctrl-C (or a kill) runs the shutdown hook below and exits cleanly. */
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            QosServer.stop();
            service.unexport();
            System.out.println("\n[QoS demo] stopped.");
        }, "QosDemoShutdownHook"));
        new CountDownLatch(1).await();
    }

    private static ServiceConfig<DemoService> exportDemoService() {
        ServiceConfig<DemoService> config = new ServiceConfig<>();
        config.setInterface(DemoService.class);
        config.setRef(new DemoServiceImpl());
        config.setApplication("qos-demo-provider");
        config.setGroup("demo");
        config.setVersion("1.0");
        config.setProtocol(injvm());
        config.setRegistry(local());
        config.export();
        System.out.println("[QoS demo] DemoService exported (injvm + local registry).");
        return config;
    }

    private static void referenceDemoService() {
        ReferenceConfig<DemoService> reference = new ReferenceConfig<>();
        reference.setInterface(DemoService.class);
        reference.setApplication("qos-demo-consumer");
        reference.setGroup("demo");
        reference.setVersion("1.0");
        reference.setProtocol(injvm());
        reference.setRegistry(local());
        DemoService demo = reference.getRef();
        System.out.println("[QoS demo] self-invocation check: " + demo.hello("jaws"));
    }

    private static void printHints(int port) {
        String base = "http://" + QosServer.DEFAULT_HOST + ":" + port;
        System.out.println("\nQoS endpoint listening on " + base);
        System.out.println("Try:\n"
                + "  curl " + base + "/help\n"
                + "  curl " + base + "/exported\n"
                + "  curl " + base + "/loggers\n"
                + "  curl '" + base + "/logger?name=org.hongxi.jaws&level=DEBUG&confirm=true'\n"
                + "  curl -XPOST '" + base + "/offline?service=DemoService&confirm=true'\n"
                + "  curl -XPOST '" + base + "/online?service=DemoService&confirm=true'\n");
        System.out.println("Press Ctrl-C to stop.");
    }

    private static ProtocolConfig injvm() {
        ProtocolConfig protocol = new ProtocolConfig();
        protocol.setName(JawsConstants.PROTOCOL_INJVM);
        protocol.setId(JawsConstants.PROTOCOL_INJVM);
        return protocol;
    }

    private static RegistryConfig local() {
        RegistryConfig registry = new RegistryConfig();
        registry.setProtocol(JawsConstants.REGISTRY_PROTOCOL_LOCAL);
        registry.setAddress("127.0.0.1");
        registry.setPort(0);
        return registry;
    }
}
