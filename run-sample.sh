#!/bin/bash
#
# Jaws RPC Samples launcher script
#
# Usage: ./run-sample.sh <command> [options]
#

set -e

# The port probing below uses bash's /dev/tcp pseudo-device, and the progress
# output relies on bash's echo/printf behaviour. `sh run-sample.sh` gets a POSIX
# shell in which both quietly misbehave (echo -n prints a literal "-n", and a
# failed probe looks like a provider problem), so re-exec instead.
if [ -z "${BASH_VERSION:-}" ]; then
    exec bash "$0" "$@"
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

MVN="./mvnw"
BENCHMARK_MODULE="jaws-samples/jaws-sample-benchmark"
INJVM_MODULE="jaws-samples/jaws-sample-injvm"
QOS_MODULE="jaws-samples/jaws-sample-qos"
PROVIDER_MODULE="jaws-samples/jaws-sample-zk-provider"
CONSUMER_MODULE="jaws-samples/jaws-sample-zk-consumer"
NACOS_PROVIDER_MODULE="jaws-samples/jaws-sample-nacos-provider"
NACOS_CONSUMER_MODULE="jaws-samples/jaws-sample-nacos-consumer"
NETTY_PROVIDER_MODULE="jaws-samples/jaws-sample-netty-provider"
NETTY_CONSUMER_MODULE="jaws-samples/jaws-sample-netty-consumer"
HTTP2_PROVIDER_MODULE="jaws-samples/jaws-sample-http2-provider"
HTTP2_CONSUMER_MODULE="jaws-samples/jaws-sample-http2-consumer"
WIRE_PROVIDER_MODULE="jaws-samples/jaws-sample-wire-provider"
WIRE_CONSUMER_MODULE="jaws-samples/jaws-sample-wire-consumer"
WIRE_INTEROP_MODULE="jaws-samples/jaws-sample-wire-interop"
ADAPTIVE_PROVIDER_MODULE="jaws-samples/jaws-sample-adaptive-provider"
ADAPTIVE_CONSUMER_MODULE="jaws-samples/jaws-sample-adaptive-consumer"
HARBOR_BOOTSTRAP_MODULE="jaws-harbor"
HARBOR_PROVIDER_MODULE="jaws-samples/jaws-sample-harbor-provider"
HARBOR_CONSUMER_MODULE="jaws-samples/jaws-sample-harbor-consumer"
# Application-level service discovery (local metadata mode) against Nacos.
APP_PROVIDER_MODULE="jaws-samples/jaws-sample-app-provider"
APP_CONSUMER_MODULE="jaws-samples/jaws-sample-app-consumer"
# The same app-level discovery demo against the harbor registry leg.
APP2_PROVIDER_MODULE="jaws-samples/jaws-sample-app2-provider"
APP2_CONSUMER_MODULE="jaws-samples/jaws-sample-app2-consumer"
# The same app-level discovery demo against the zookeeper registry leg.
APP3_PROVIDER_MODULE="jaws-samples/jaws-sample-app3-provider"
APP3_CONSUMER_MODULE="jaws-samples/jaws-sample-app3-consumer"
# The same HarborServer, reached through the nacos leg (real nacos-client).
HARBORX_PROVIDER_MODULE="jaws-samples/jaws-sample-harborx-provider"
HARBORX_CONSUMER_MODULE="jaws-samples/jaws-sample-harborx-consumer"
# Persistent-instance (Raft CP) demo against the same HarborServer.
RAFT_PROVIDER_MODULE="jaws-samples/jaws-sample-raft-provider"
RAFT_CONSUMER_MODULE="jaws-samples/jaws-sample-raft-consumer"
# The same Raft CP path, reached through the nacos leg (real nacos-client).
RAFTX_PROVIDER_MODULE="jaws-samples/jaws-sample-raftx-provider"
RAFTX_CONSUMER_MODULE="jaws-samples/jaws-sample-raftx-consumer"
# RocketMQ-style storage engine practice (jaws-store) over the jaws protocol.
STORE_MODULE="jaws-samples/jaws-sample-store"
# Official kafka-clients demos + benchmark against a locally started Kafka.
KAFKA_MODULE="jaws-samples/jaws-sample-kafka"
# Traffic governance demo: flow rule, circuit breaker, hot rule clear.
SENTINEL_MODULE="jaws-samples/jaws-sample-sentinel"

INJVM_MAIN="org.hongxi.jaws.sample.injvm.InjvmRpcDemo"
QOS_MAIN="org.hongxi.jaws.sample.qos.QosDemo"
PROVIDER_MAIN="org.hongxi.jaws.sample.zk.provider.ZkProvider"
CONSUMER_MAIN="org.hongxi.jaws.sample.zk.consumer.ZkConsumer"
BENCHMARK_MAIN="org.hongxi.jaws.sample.benchmark.JawsBenchmark"
NACOS_PROVIDER_MAIN="org.hongxi.jaws.sample.nacos.provider.NacosProvider"
NACOS_CONSUMER_MAIN="org.hongxi.jaws.sample.nacos.consumer.NacosConsumer"
NETTY_PROVIDER_MAIN="org.hongxi.jaws.sample.netty.provider.NettyProvider"
NETTY_CONSUMER_MAIN="org.hongxi.jaws.sample.netty.consumer.NettyConsumer"
HTTP2_PROVIDER_MAIN="org.hongxi.jaws.sample.http2.provider.Http2Provider"
HTTP2_CONSUMER_MAIN="org.hongxi.jaws.sample.http2.consumer.Http2Consumer"
WIRE_PROVIDER_MAIN="org.hongxi.jaws.sample.wire.provider.WireProvider"
WIRE_CONSUMER_MAIN="org.hongxi.jaws.sample.wire.consumer.WireConsumer"
WIRE_BENCHMARK_MAIN="org.hongxi.jaws.sample.benchmark.WireBenchmark"
GRPC_BENCHMARK_MAIN="org.hongxi.jaws.sample.benchmark.GrpcBenchmark"
DUBBO_BENCHMARK_MAIN="org.hongxi.jaws.sample.benchmark.DubboBenchmark"
TRIPLE_BENCHMARK_MAIN="org.hongxi.jaws.sample.benchmark.TripleBenchmark"
WIRE_INTEROP_GRPC_CALL_WIRE="org.hongxi.jaws.sample.wire.interop.GrpcCallWireDemo"
WIRE_INTEROP_WIRE_CALL_GRPC="org.hongxi.jaws.sample.wire.interop.WireCallGrpcDemo"
WIRE_INTEROP_GRPC_SERVER="org.hongxi.jaws.sample.wire.interop.GrpcServerMain"
WIRE_INTEROP_HEALTH="org.hongxi.jaws.sample.wire.interop.WireHealthDemo"
WIRE_INTEROP_MANAGED="org.hongxi.jaws.sample.wire.interop.ManagedChannelDemo"
WIRE_INTEROP_KEEPALIVE="org.hongxi.jaws.sample.wire.interop.WireKeepaliveDemo"
WIRE_INTEROP_SERVER_INTERCEPTOR="org.hongxi.jaws.sample.wire.interop.WireInterceptorDemo"
WIRE_INTEROP_CLIENT_INTERCEPTOR="org.hongxi.jaws.sample.wire.interop.WireClientInterceptorDemo"
WIRE_INTEROP_GOAWAY="org.hongxi.jaws.sample.wire.interop.WireGoAwayDemo"
ADAPTIVE_PROVIDER_MAIN="org.hongxi.jaws.sample.adaptive.provider.AdaptiveProvider"
ADAPTIVE_CONSUMER_MAIN="org.hongxi.jaws.sample.adaptive.consumer.AdaptiveConsumer"
HARBOR_BOOTSTRAP_MAIN="org.hongxi.jaws.harbor.HarborBootstrap"
HARBOR_PROVIDER_MAIN="org.hongxi.jaws.sample.harbor.provider.HarborProvider"
HARBOR_CONSUMER_MAIN="org.hongxi.jaws.sample.harbor.consumer.HarborConsumer"
APP_PROVIDER_MAIN="org.hongxi.jaws.sample.app.provider.AppProvider"
APP_CONSUMER_MAIN="org.hongxi.jaws.sample.app.consumer.AppConsumer"
APP2_PROVIDER_MAIN="org.hongxi.jaws.sample.app2.provider.App2Provider"
APP2_CONSUMER_MAIN="org.hongxi.jaws.sample.app2.consumer.App2Consumer"
APP3_PROVIDER_MAIN="org.hongxi.jaws.sample.app3.provider.App3Provider"
APP3_CONSUMER_MAIN="org.hongxi.jaws.sample.app3.consumer.App3Consumer"
HARBORX_PROVIDER_MAIN="org.hongxi.jaws.sample.harborx.provider.HarborxProvider"
HARBORX_CONSUMER_MAIN="org.hongxi.jaws.sample.harborx.consumer.HarborxConsumer"
RAFT_PROVIDER_MAIN="org.hongxi.jaws.sample.raft.provider.RaftProvider"
RAFT_CONSUMER_MAIN="org.hongxi.jaws.sample.raft.consumer.RaftConsumer"
RAFTX_PROVIDER_MAIN="org.hongxi.jaws.sample.raftx.provider.RaftxProvider"
RAFTX_CONSUMER_MAIN="org.hongxi.jaws.sample.raftx.consumer.RaftxConsumer"
STORE_BROKER_MAIN="org.hongxi.jaws.sample.store.StoreBrokerMain"
STORE_PRODUCER_MAIN="org.hongxi.jaws.sample.store.StoreProducerMain"
STORE_CONSUMER_MAIN="org.hongxi.jaws.sample.store.StoreConsumerMain"
STORE_BENCH_MAIN="org.hongxi.jaws.sample.store.StoreBenchmark"
STORE_PIPELINE_BENCH_MAIN="org.hongxi.jaws.sample.store.StorePipelineBenchmark"
KAFKA_PRODUCER_MAIN="org.hongxi.jaws.sample.kafka.KafkaProducerMain"
KAFKA_CONSUMER_MAIN="org.hongxi.jaws.sample.kafka.KafkaConsumerMain"
KAFKA_SHARE_CONSUMER_MAIN="org.hongxi.jaws.sample.kafka.KafkaShareConsumerMain"
KAFKA_TX_PRODUCER_MAIN="org.hongxi.jaws.sample.kafka.KafkaTxProducerMain"
KAFKA_TX_CONSUMER_MAIN="org.hongxi.jaws.sample.kafka.KafkaTxConsumerMain"
KAFKA_BENCH_MAIN="org.hongxi.jaws.sample.kafka.KafkaBenchmark"
SENTINEL_MAIN="org.hongxi.jaws.sample.sentinel.SentinelDemo"

usage() {
    cat <<'EOF'

  Jaws RPC Samples

  Usage: ./run-sample.sh <command> [options]

  Commands:
    build              Build the project
    injvm              Run InjvmRpcDemo (injvm protocol, no ZK required)
    qos [port]         Run QosDemo: a live QoS management endpoint (no ZK required)
                       port defaults to 22222; Ctrl-C to stop
    provider [port]    Start ZkProvider (requires ZK at 127.0.0.1:2181)
                       port defaults to 10000, set to -1 for auto-allocation starting from 10000
    provider-bg [port] Start Provider in background, PID/log distinguished by port (e.g. .provider-10000.pid)
                       port -1 triggers auto-allocation, file suffix becomes auto-{seq}
    consumer           Run ZkConsumer (provider must be started first)
    stop               Stop all background processes and clean up pid/log files
    run [port]         One-shot ZK sample: start provider -> run consumer -> stop provider
    nacos [port]       One-shot Nacos sample (requires Nacos at 127.0.0.1:8848)
    netty [port]       One-shot Netty direct-connect sample (no registry required)
    sentinel [port]    One-shot traffic governance demo: flow rule, circuit breaker, hot rule clear
                       (no registry required, default port 10010)
    http2 [port]       One-shot HTTP/2 direct-connect sample (incl. Server Streaming, no registry required)
    wire [port]        One-shot Wire (gRPC wire format) direct-connect sample (no registry required, default port 50051)
    interop [--keepalive]  Run all wire-interop demos (GrpcCallWireDemo, WireHealthDemo, ManagedChannelDemo, WireGoAwayDemo, WireCallGrpcDemo)
                       Add --keepalive to also run WireKeepaliveDemo (~55s)
    adaptive [port]    One-shot Adaptive direct-connect sample (single port, multi-protocol, no registry required)
    harbor-standalone [port]  Start HarborServer in standalone mode (default port 19848)
    harbor-cluster       Start 3-node HarborServer cluster (ports 19848/19849/19850)
    harbor-provider [port]  Start HarborProvider in foreground (requires HarborServer, default port 20000)
    harbor [port]      One-shot Harbor sample: Provider -> Consumer (requires HarborServer running)
    app [port]         One-shot application-level discovery sample: AppProvider -> AppConsumer
                       (registerMode=instance, local metadata; requires Nacos at 127.0.0.1:8848, provider default port 20020)
    app2 [harbor_port] [port]  Same, but the registry leg is harbor (requires HarborServer, provider default port 20021)
    app3 [port]        Same, but the registry leg is zookeeper (requires ZK at 127.0.0.1:2181, provider default port 20022)
    raft               One-shot Raft persistent-instance sample: RaftProvider -> RaftConsumer (requires HarborServer running)
    raftx              Same, but the registry leg is a real nacos-client (persistent registration + subscription)
    store [port]       One-shot jaws-store demo: broker + consumer + producer (direct-connect, default port 10911)
    store-cluster [port]  One-shot multi-master jaws-store demo: harbor + 2 brokers (port/port+1) + registry-mode clients
    store-rebalance [port]  Same demo with two consumer instances of one group: fleet split,
                       scale-down handover, then a key-level check that nothing was
                       delivered twice or lost (CONSUMERS/QUEUES env, see cmd_store_cluster)
    bench-injvm        Benchmark - injvm protocol
    bench-jaws         Benchmark - jaws protocol (default netty transport)
    bench-wire         Benchmark - wire protocol (gRPC wire format over HTTP/2)
    bench-grpc         Benchmark - grpc-java client, server=wire (interop) or server=grpc (pure gRPC reference)
    bench-dubbo        Benchmark - dubbo protocol (direct connect, no registry)
    bench-triple       Benchmark - dubbo triple protocol (HTTP/2, direct connect, no registry)
    bench-store        Benchmark - jaws-store storage kernel (open-loop staged ramp, drives MessageStore directly, no RPC)
    bench-store-rpc    Benchmark - jaws-store RPC closed loop (StoreProducer -> StoreBroker -> StoreConsumer; ROLE=all|broker|producer|consumer)
    kafka              One-shot kafka-clients demo: produce a batch, then consume it back (requires Kafka at 127.0.0.1:9092)
    kafka-producer     Run kafka-clients KafkaProducerMain demo (COUNT/MODE/ACKS/COMPRESSION env, requires Kafka)
    kafka-consumer     Run kafka-clients KafkaConsumerMain demo (GROUP/EXPECTED/MAX_WAIT env, requires Kafka)
    kafka-share        One-shot share group (KIP-932) demo: SHARE_THREADS share consumers start first, then COUNT
                       tasks are produced into the running group (ACK=implicit|accept|mixed, requires Kafka 4.2+)
    kafka-share-consumer  Run kafka-clients KafkaShareConsumerMain demo (GROUP/ACK/SHARE_THREADS/IDLE_MS/MAX_WAIT env)
    kafka-tx           One-shot transactions demo: read_committed consumer + committed batch + aborted batch +
                       read_uncommitted replay on a fresh group
    kafka-tx-producer  Run transactional producer KafkaTxProducerMain demo (COUNT/COMMIT=true|false env)
    kafka-tx-consumer  Run KafkaTxConsumerMain demo (ISOLATION=read_committed|read_uncommitted, IDLE_MS/MAX_WAIT env)
    bench-kafka        Benchmark - kafka-clients closed loop (producer+consumer threads vs local Kafka; PARTITIONS/PRODUCERS/CONSUMERS/DURATION env)

  Benchmark Options (passed via environment variables):
    THREADS            Concurrency thread count (default 4)
    WARMUP             Warm-up seconds (default 5)
    DURATION           Measurement seconds (default 10)
    PORT               Protocol port (bench-jaws default 10010, bench-wire default 50051, bench-dubbo default 20880, bench-triple default 20890)
    SERIALIZATION      Serialization method (default fastjson2, bench-jaws / bench-dubbo / bench-triple)
    TRANSPORT          Transport layer: netty (default) or http2 (bench-jaws only)
    COMPRESSION        Compression method (default empty, bench-wire only)
    SERVER_THREADS     Provider business thread pool size (bench-dubbo / bench-triple only, default 200)
    SLEEP              Simulated business processing time on provider side in ms (default 0, no simulation, bench-jaws / bench-dubbo / bench-triple)
    ROLE               Run role (default all, same process; provider/consumer for separate processes)
    SERVER             Server stack for bench-grpc: wire (default, interop) or grpc (pure gRPC reference)
    HOST               Provider address (default 127.0.0.1, separate-process mode only)
    STORE_PATH         bench-store data dir (default /tmp/jaws-store-bench, wiped at start)
    MSG_SIZE           bench-store message body bytes (default 128)
    QUEUES             bench-store queue count (default 8)
    PRODUCERS          bench-store producer thread count per JVM (default 16)
    STEPS              bench-store staged target rates msg/s, comma separated, 0 = free-run (default 50000,100000,200000,400000,0)
    STEP_SECONDS       bench-store seconds per paced stage (default 30)
    RETENTION_MILLIS   bench-store commitlog file retention, keep short to bound disk (default 60000)
    CLEANUP_MILLIS     bench-store cleanup sweep interval (default 3000)
    GROUP              bench-store-rpc single consumer group (orderly by default, so it holds each queue's lease; pumps = queues; direct mode, so no instance sharding)
    ROLE               bench-store-rpc run role (default all in one JVM; broker/producer/consumer for split processes)
    HOST               bench-store-rpc broker host for producer/consumer roles (default 127.0.0.1)
    SEND_MODE          bench-store-rpc send semantics: async (default) or oneway
    PULL_BATCH         bench-store-rpc StoreConsumer pullBatchSize (default 32)
    SUSPEND_TIMEOUT    bench-store-rpc long-polling hold ms, <=0 switches to short polling (default 15000)
    MAX_INFLIGHT       bench-store-rpc StoreProducer inflight window per reference (default 512)
    PRODUCER_PROCS     bench-store-rpc producer PROCESS count (default 1, ROLE=producer only). The
                       client is shared per remote host:port, so -DPRODUCERS only adds caller
                       threads on one connection; a second process is what adds a second broker
                       connection and its own write EventLoop. Each process's stdout goes to
                       LOG_DIR/jaws-bench-rpc-<port>-producer-<n>.log and the stage lines are
                       summed at the end. Size the total in-flight before reading the numbers:
                       the broker gate is maxWorkerThreads + workerQueueSize (2000 now) against
                       PRODUCER_PROCS * PRODUCERS * MAX_INFLIGHT, so use PRODUCERS=1 to keep the
                       connection dimension un-saturated by that gate.
    LOG_DIR            bench-store-rpc per-producer log directory under PRODUCER_PROCS (default /tmp)
    BOOTSTRAP          kafka-clients demo/bench broker list (default 127.0.0.1:9092, requires a locally started Kafka)
    TOPIC              kafka demo/bench topic (kafka-* default kafka-demo; bench-kafka default kafka-bench)
    COUNT              kafka-producer records to send (default 10000)
    MODE               kafka-producer send semantics sync|async|oneway (default async)
    ACKS               kafka producer acks 0|1|all (default 1)
    GROUP              kafka-consumer group id (default kafka-demo-group; bench-kafka uses a fresh timestamped group)
    EXPECTED           kafka-consumer stop-after count, 0 = rely on MAX_WAIT (default 0)
    MAX_WAIT           kafka-consumer polling window seconds (default 30)
    PARTITIONS         bench-kafka topic partitions (default 8)
    REPLICATION        bench-kafka topic replication factor (default 1, single-node)
    PRODUCERS          bench-kafka producer threads, each with its own KafkaProducer/connection set (default 4)
    CONSUMERS          bench-kafka consumer threads in one group, capped by partitions (default 4)
    DURATION           bench-kafka produce-window seconds (default 15)
    COMPRESSION        kafka producer compression none|gzip|snappy|lz4|zstd (default none)
    SHARE_THREADS      kafka-share consumers in one share group (default 3; all may consume the same partition)
    ACK                kafka-share acknowledgement pattern implicit|accept|mixed (default mixed: RELEASE every 5th
                       first delivery, REJECT every 7th; implicit never calls acknowledge())
    SHARE_WARMUP       kafka-share seconds to wait for the share group state before producing (default 10)
    COMMIT             kafka-tx-producer true|false - commit or abort the batch (default true)
    ISOLATION          kafka-tx-consumer isolation.level read_committed|read_uncommitted (default read_committed)
    IDLE_MS            kafka-tx-consumer / kafka-share silence before exit once records flowed (default 5000 / 4000,
                       0 disables the idle exit for kafka-share-consumer)

  Examples:
    ./run-sample.sh build
    ./run-sample.sh injvm
    ./run-sample.sh provider
    ./run-sample.sh provider 10001
    ./run-sample.sh provider-bg        # Start in background, port 10000
    ./run-sample.sh provider-bg 10001  # Start in background, port 10001
    ./run-sample.sh provider-bg -1     # Start in background, auto-allocate port
    ./run-sample.sh consumer
    ./run-sample.sh stop               # Stop all background processes
    ./run-sample.sh run                # One-shot ZK provider + consumer
    ./run-sample.sh nacos              # One-shot Nacos provider + consumer
    ./run-sample.sh netty              # One-shot Netty direct-connect provider + consumer
    ./run-sample.sh http2              # One-shot HTTP/2 direct-connect (with streaming) provider + consumer
    ./run-sample.sh wire               # One-shot Wire direct-connect provider + consumer
    ./run-sample.sh interop            # All wire-interop demos (quick, ~10s)
    ./run-sample.sh interop --keepalive  # All demos including keepalive (~65s)
    ./run-sample.sh adaptive           # One-shot Adaptive direct-connect (multi-protocol) provider + consumer
    ./run-sample.sh harbor-standalone      # Start HarborServer on port 19848
    ./run-sample.sh harbor-cluster          # Start 3-node cluster (19848/19849/19850)
    ./run-sample.sh harbor-provider    # Start HarborProvider port 20000 (foreground, Ctrl+C to stop)
    ./run-sample.sh harbor-provider 10001  # Start HarborProvider port 10001
    ./run-sample.sh harbor             # One-shot Provider + Consumer (requires HarborServer)
    ./run-sample.sh app                # One-shot application-level discovery demo (requires Nacos)
    ./run-sample.sh app2               # Same, but the registry leg is harbor (requires HarborServer)
    ./run-sample.sh app3               # Same, but the registry leg is zookeeper (requires ZK)
    ./run-sample.sh harborx            # Same, but the registry leg is jaws-registry-nacos
    ./run-sample.sh raft               # One-shot persistent-instance (Raft CP) demo
    ./run-sample.sh raftx              # Same, but the registry leg is a real nacos-client
    ./run-sample.sh store              # One-shot jaws-store broker + consumer + producer
    COUNT=5000 MODE=async ./run-sample.sh store   # Store demo with 5000 async sends
    ./run-sample.sh store-cluster      # Multi-master: harbor + 2 brokers + registry-mode clients
    ./run-sample.sh store-rebalance    # Two consumer instances of one group over the same fleet
    CONSUMERS=3 QUEUES=6 COUNT=1500 ./run-sample.sh store-cluster  # raise the instance and queue counts
    ./run-sample.sh bench-store        # Storage kernel limit-throughput bench (direct engine drive, no RPC)
    ./run-sample.sh bench-store-rpc    # RPC closed-loop bench, single JVM (does StoreConsumer keep up?)
    QUEUES=16 ./run-sample.sh bench-store-rpc  # raise read-side pumps (one per queue) in the single consumer
    # Split-process (3 terminals, same host): broker -> consumer (attach first) -> producer
    ROLE=broker   ./run-sample.sh bench-store-rpc
    ROLE=consumer ./run-sample.sh bench-store-rpc
    ROLE=producer ./run-sample.sh bench-store-rpc
    # Connection dimension: 4 producer JVMs = 4 broker connections (start them together, one
    # free-run stage, and read the aggregate rate from the consumer process's prodRate column).
    # Keep PRODUCER_PROCS * PRODUCERS * MAX_INFLIGHT under the broker gate: 4*1*256 = 1024 fits,
    # 4*1*512 = 2048 would cross the 2000 admission line and answer a different question.
    # Measured: one producer JVM tops out near 157k/s alone, the broker plateau is ~170k/s at
    # 2 processes - see doc/store/store-benchmark.md section 13.
    ROLE=producer PRODUCER_PROCS=4 PRODUCERS=1 MAX_INFLIGHT=256 STEPS=0 ./run-sample.sh bench-store-rpc
    # kafka-clients demos (a Kafka broker must already be running at 127.0.0.1:9092):
    ./run-sample.sh kafka                  # one-shot: produce 5000, then consume them back
    COUNT=20000 MODE=async ./run-sample.sh kafka-producer
    GROUP=g1 EXPECTED=20000 ./run-sample.sh kafka-consumer
    COUNT=20 SHARE_THREADS=3 ACK=mixed ./run-sample.sh kafka-share
    ./run-sample.sh kafka-tx               # committed batch visible, aborted batch only at read_uncommitted
    PARTITIONS=12 PRODUCERS=8 CONSUMERS=8 DURATION=30 ACKS=1 COMPRESSION=lz4 ./run-sample.sh bench-kafka
    THREADS=8 DURATION=20 ./run-sample.sh bench-jaws
    SERIALIZATION=hessian2 ./run-sample.sh bench-jaws
    TRANSPORT=http2 THREADS=20 DURATION=40 ./run-sample.sh bench-jaws
    SLEEP=5 ./run-sample.sh bench-jaws       # Simulate 5ms business latency
    THREADS=20 DURATION=40 ./run-sample.sh bench-wire
    COMPRESSION=gzip ./run-sample.sh bench-wire
    # grpc-java client benchmark: against jaws wire server (interop, needs a
    # provider from bench-wire ROLE=provider) or pure grpc-java reference server
    SERVER=wire THREADS=20 DURATION=40 ./run-sample.sh bench-grpc
    SERVER=grpc THREADS=20 DURATION=40 ./run-sample.sh bench-grpc
    # Separate-process benchmark: run in two terminals
    # (bench-jaws / bench-dubbo / bench-triple).
    # The provider stays up, so the consumer can be re-run with other parameters.
    ROLE=provider ./run-sample.sh bench-jaws
    ROLE=consumer THREADS=20 ./run-sample.sh bench-jaws
    ROLE=provider ./run-sample.sh bench-dubbo
    ROLE=consumer THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-dubbo
    ROLE=provider ./run-sample.sh bench-triple
    ROLE=consumer THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-triple

EOF
}

ensure_built() {
    # mvn exec:java / java -cp rely on compiled target/classes,
    # so re-install whenever any module's sources changed since last build.
    local marker=".build-timestamp"
    local need_build=0
    if [ ! -f "$marker" ]; then
        need_build=1
    else
        for src in jaws-stream-api/src/main/java jaws-core/src/main/java jaws-wire/src/main/java jaws-harbor/src/main/java jaws-store/src/main/java jaws-registry-zookeeper/src/main/java jaws-registry-nacos/src/main/java jaws-samples/*/src/main/java jaws-samples/jaws-sample-gray/*/src/main/java; do
            if [ -d "$src" ] && [ "$(find "$src" -name '*.java' -newer "$marker" -print -quit 2>/dev/null)" ]; then
                need_build=1
                break
            fi
        done
    fi
    if [ $need_build -eq 1 ]; then
        echo "Project not built or sources updated, building and installing..."
        $MVN install -DskipTests -q
        touch "$marker"
    fi
}

#
# Build full classpath for java -cp (project modules + external dependencies)
# Uses target/classes for project modules to avoid duplicate SPI files from ~/.m2 JARs.
#
build_classpath() {
    local module="$1"
    local deps
    deps=$($MVN -pl "$module" dependency:build-classpath -DincludeScope=runtime -Dmdep.outputFile=/dev/stdout -DexcludeGroupIds=org.hongxi -q 2>/dev/null)
    # Only include registry modules whose client jars are present in deps,
    # otherwise their SPI classes fail to load with NoClassDefFoundError.
    local project_cp="jaws-stream-api/target/classes:jaws-core/target/classes:jaws-samples/jaws-sample-api/target/classes"
    case "$deps" in *curator*) project_cp="$project_cp:jaws-registry-zookeeper/target/classes" ;; esac
    case "$deps" in *nacos-client*) project_cp="$project_cp:jaws-registry-nacos/target/classes" ;; esac
    case "$deps" in *protobuf-java*) project_cp="$project_cp:jaws-wire-proto/target/classes:jaws-wire/target/classes:jaws-samples/jaws-sample-wire-api/target/classes" ;; esac
    # Include jaws-harbor classes if the module depends on it
    if grep -q 'jaws-harbor' "$module/pom.xml" 2>/dev/null; then
        project_cp="$project_cp:jaws-harbor/target/classes"
    fi
    # Include jaws-store classes if the module depends on it
    if grep -q '<artifactId>jaws-store</artifactId>' "$module/pom.xml" 2>/dev/null; then
        project_cp="$project_cp:jaws-store/target/classes"
    fi
    # Include jaws-extensions classes if the module depends on it; its optional
    # third-party dependencies come in through the resolved dependency list.
    if grep -q '<artifactId>jaws-extensions</artifactId>' "$module/pom.xml" 2>/dev/null; then
        project_cp="$project_cp:jaws-extensions/target/classes"
    fi
    # The native harbor registry leg needs its SPI classes and the harbor client
    # (jaws-harbor) on the path; it does not touch nacos-client at all.
    if grep -q 'jaws-registry-harbor' "$module/pom.xml" 2>/dev/null; then
        project_cp="$project_cp:jaws-registry-harbor/target/classes:jaws-harbor/target/classes"
    fi
    echo "$project_cp:$deps"
}

cmd_build() {
    echo "Building project..."
    $MVN clean install -DskipTests -q
    touch .build-timestamp
    echo "Build complete."
}

cmd_injvm() {
    ensure_built
    echo "Running InjvmRpcDemo..."
    echo "--------------------------------------------"
    $MVN exec:java -pl "$INJVM_MODULE" -Dexec.mainClass="$INJVM_MAIN" -q
}

cmd_qos() {
    ensure_built
    local port="${1:-22222}"
    echo "Running QosDemo (QoS endpoint on http://127.0.0.1:$port, Ctrl-C to stop)..."
    echo "--------------------------------------------"
    $MVN exec:java -pl "$QOS_MODULE" \
        -Dexec.mainClass="$QOS_MAIN" \
        -Djaws.qos.port="$port" \
        -q
}

cmd_provider() {
    ensure_built
    local port="${1:-10000}"
    echo "Starting ZkProvider (jaws + ZooKeeper) port=$port"
    echo "Make sure ZooKeeper is running at 127.0.0.1:2181"
    echo "--------------------------------------------"
    $MVN exec:java -pl "$PROVIDER_MODULE" \
        -Dexec.mainClass="$PROVIDER_MAIN" \
        -Dport="$port" \
        -q
}

cmd_provider_bg() {
    ensure_built
    local port="${1:-10000}"
    local cp
    cp=$(build_classpath "$PROVIDER_MODULE")

    # Determine file suffix: fixed port uses port number, -1 uses auto-{seq}
    local suffix
    if [ "$port" = "-1" ]; then
        local seq=1
        while [ -f ".provider-auto-${seq}.pid" ]; do
            seq=$((seq + 1))
        done
        suffix="auto-${seq}"
    else
        suffix="$port"
    fi
    local pid_file=".provider-${suffix}.pid"
    local log_file="provider-${suffix}.log"

    echo "Starting ZkProvider in background port=$port ..."
    java -cp "$cp:$PROVIDER_MODULE/target/classes" \
        -Dport="$port" \
        "$PROVIDER_MAIN" > "$log_file" 2>&1 &
    local pid=$!
    echo "$pid" > "$pid_file"
    echo "Provider started (PID=$pid), log: $log_file"
    echo "Stop: kill \$(cat $pid_file)"
}

cmd_stop() {
    local count=0

    # 1. Kill processes by pid files
    for pid_file in *.pid .*.pid; do
        [ -f "$pid_file" ] || continue
        local pid
        pid=$(cat "$pid_file")
        if kill -0 "$pid" 2>/dev/null; then
            kill "$pid" 2>/dev/null
            echo "Stopped process $pid (from $pid_file)"
            count=$((count + 1))
        else
            echo "Process $pid already dead (from $pid_file)"
        fi
        rm -f "$pid_file"
    done

    # 2. Kill any remaining Jaws sample Java processes
    for main_class in "$PROVIDER_MAIN" "$BENCHMARK_MAIN" "$HARBOR_BOOTSTRAP_MAIN" "$STORE_BROKER_MAIN"; do
        local pids
        pids=$(jps -l 2>/dev/null | grep "$main_class" | awk '{print $1}')
        for pid in $pids; do
            kill "$pid" 2>/dev/null
            echo "Stopped process $pid ($main_class)"
            count=$((count + 1))
        done
    done

    # 3. Clean up log files
    for log_file in provider-*.log harbor-node-*.log; do
        if [ -f "$log_file" ]; then
            rm -f "$log_file"
            echo "Removed $log_file"
        fi
    done

    if [ $count -eq 0 ]; then
        echo "No running processes found."
    else
        echo "Stopped $count process(es)."
    fi
}

#
# PID currently holding a TCP listen port; empty when nothing listens.
#
port_holder_pid() {
    lsof -nP -iTCP:"$1" -sTCP:LISTEN -t 2>/dev/null | head -1
}

#
# Whether something accepts connections on 127.0.0.1:<port>.
#
port_open() {
    (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null
}

#
# Stop a provider started by this script and drop its pid file. Idempotent, so
# it is safe for both the normal path and a signal trap firing twice.
#
cleanup_provider() {
    local pid="${1:-}" pid_file="${2:-}"
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
        kill "$pid" 2>/dev/null || true
        wait "$pid" 2>/dev/null || true
    fi
    [ -n "$pid_file" ] && rm -f "$pid_file"
    return 0
}

#
# Generic one-shot run: start provider -> run consumer -> stop provider.
# $1 name  $2 provider module  $3 provider main  $4 consumer module  $5 consumer main
# $6 default port  $7 prerequisite hint  $8 port
#
run_pair() {
    local name="$1" provider_module="$2" provider_main="$3" consumer_module="$4" consumer_main="$5"
    local default_port="$6" hint="$7" port="${8:-}"
    [ -z "$port" ] && port="$default_port"

    ensure_built
    local cp
    cp=$(build_classpath "$provider_module")
    local pid_file=".provider-${name}.pid"
    local log_file="provider-${name}.log"

    echo "=== One-shot run ($name) ==="
    [ -n "$hint" ] && echo "$hint"
    echo ""

    # 0. Refuse to start on a port someone else already holds. The readiness
    #    probe cannot tell this run's provider from a leftover one, so without
    #    this check a stale process makes the probe print "ready (0s)", our own
    #    provider dies on bind, and the consumer reports "no available
    #    references" with nothing pointing at the real cause.
    local holder holder_main
    holder=$(port_holder_pid "$port")
    if [ -n "$holder" ]; then
        holder_main=$(jps -l 2>/dev/null | awk -v p="$holder" '$1 == p {print $2}')
        echo "Port $port is already held by PID $holder${holder_main:+ ($holder_main)}." >&2
        echo "That is a provider left behind by an earlier run, not the one this run starts." >&2
        # The exact kill is listed first: when the provider was started through
        # the Maven wrapper, "jps | grep <main class>" inside cmd_stop does not
        # see it, so the sweep is not always enough.
        echo "Stop it first:  kill $holder     (or: ./run-sample.sh stop)" >&2
        exit 1
    fi
    # A pid file with no live process behind it is residue from a killed run.
    rm -f "$pid_file"

    # 1. Start provider in background
    echo "[1/4] Starting Provider port=$port ..."
    java -cp "$cp:$provider_module/target/classes" \
        -Dport="$port" \
        "$provider_main" > "$log_file" 2>&1 &
    local pid=$!
    echo "$pid" > "$pid_file"

    # Reap the provider on every exit path. A failing consumer or a Ctrl-C used
    # to leave it running forever, which then poisoned the next run through the
    # check above.
    trap "cleanup_provider $pid '$pid_file'" EXIT
    trap "cleanup_provider $pid '$pid_file'; exit 130" INT TERM

    # 2. Wait for the provider we started to accept connections on the port
    printf '[2/4] Waiting for Provider ready '
    local max_wait=15
    local waited=0
    local ready=0
    while [ $waited -lt $max_wait ]; do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo ""
            echo "Provider died before it was ready. Tail of $log_file:" >&2
            tail -5 "$log_file" >&2 || true
            exit 1
        fi
        if port_open "$port"; then
            ready=1
            echo " ready (${waited}s)"
            break
        fi
        sleep 1
        waited=$((waited + 1))
        printf '.'
    done
    if [ $ready -eq 0 ]; then
        echo ""
        echo "Provider not ready after ${max_wait}s; continuing anyway, the consumer may fail." >&2
    fi

    # 3. Run consumer
    echo "[3/4] Running Consumer ..."
    echo "--------------------------------------------"
    local consumer_cp
    local consumer_exit=0
    consumer_cp=$(build_classpath "$consumer_module")
    # Not "java ...; rc=$?": under set -e a failing consumer would end the script
    # on that line, before the provider below it could ever be stopped.
    if java -cp "$consumer_cp:$consumer_module/target/classes" \
        -DdirectUrl="127.0.0.1:$port" \
        "$consumer_main"; then
        consumer_exit=0
    else
        consumer_exit=$?
    fi
    echo "--------------------------------------------"

    # 4. Stop provider and clean up
    echo "[4/4] Stopping Provider ..."
    cleanup_provider "$pid" "$pid_file"
    trap - EXIT INT TERM

    if [ $consumer_exit -ne 0 ]; then
        # Keep the log when the run failed: that is exactly when it is needed,
        # and deleting it left nothing to diagnose afterwards.
        echo "Consumer exit code: $consumer_exit"
        echo "Provider log kept for inspection: $log_file"
        exit $consumer_exit
    fi
    rm -f "$log_file"
    echo "=== Done ==="
}

cmd_run() {
    run_pair "zk" "$PROVIDER_MODULE" "$PROVIDER_MAIN" "$CONSUMER_MODULE" "$CONSUMER_MAIN" \
        10000 "Make sure ZooKeeper is running at 127.0.0.1:2181" "${1:-}"
}

cmd_run_nacos() {
    run_pair "nacos" "$NACOS_PROVIDER_MODULE" "$NACOS_PROVIDER_MAIN" "$NACOS_CONSUMER_MODULE" "$NACOS_CONSUMER_MAIN" \
        10000 "Make sure Nacos is running at 127.0.0.1:8848" "${1:-}"
}

cmd_run_netty() {
    run_pair "netty" "$NETTY_PROVIDER_MODULE" "$NETTY_PROVIDER_MAIN" "$NETTY_CONSUMER_MODULE" "$NETTY_CONSUMER_MAIN" \
        10000 "" "${1:-}"
}

cmd_run_http2() {
    run_pair "http2" "$HTTP2_PROVIDER_MODULE" "$HTTP2_PROVIDER_MAIN" "$HTTP2_CONSUMER_MODULE" "$HTTP2_CONSUMER_MAIN" \
        10000 "" "${1:-}"
}

cmd_run_wire() {
    run_pair "wire" "$WIRE_PROVIDER_MODULE" "$WIRE_PROVIDER_MAIN" "$WIRE_CONSUMER_MODULE" "$WIRE_CONSUMER_MAIN" \
        50051 "" "${1:-}"
}

cmd_sentinel() {
    local port="${1:-10010}"

    ensure_built
    local cp
    cp=$(build_classpath "$SENTINEL_MODULE")

    # Same guard as run_pair: a provider left behind by an earlier run would make
    # this demo fail on bind with nothing pointing at the real cause.
    local holder
    holder=$(port_holder_pid "$port")
    if [ -n "$holder" ]; then
        echo "Port $port is already held by PID $holder." >&2
        echo "Stop it first:  kill $holder     (or: ./run-sample.sh stop)" >&2
        exit 1
    fi

    echo "=== Traffic governance demo (sentinel) ==="
    echo "port=$port"
    echo ""
    # Provider and consumer run in one JVM: the demo ends the process itself.
    java -cp "$cp:$SENTINEL_MODULE/target/classes" -Dport="$port" "$SENTINEL_MAIN"
}

cmd_run_adaptive() {
    run_pair "adaptive" "$ADAPTIVE_PROVIDER_MODULE" "$ADAPTIVE_PROVIDER_MAIN" "$ADAPTIVE_CONSUMER_MODULE" "$ADAPTIVE_CONSUMER_MAIN" \
        10000 "" "${1:-}"
}

#
# One-shot store demo: broker in background -> consumer (background) ->
# producer. The consumer starts first so its pulls suspend and long-poll on
# the empty queue; the producer then wakes them, exercising the hold/wakeup
# path (and the provider-side requestTimeout that must outlive the hold).
# Two client legs against one storage broker, so the run_pair flow is
# spelled out here instead of reused.
# Env: COUNT (messages, default 1000), MODE (sync|async|oneway), SYNC_FLUSH.
#
cmd_store() {
    local port="${1:-10911}"
    local count="${COUNT:-1000}"
    local mode="${MODE:-sync}"

    ensure_built
    local cp
    cp=$(build_classpath "$STORE_MODULE")
    local pid_file=".provider-store.pid"
    local log_file="provider-store.log"

    echo "=== One-shot run (store) ==="
    echo "count=$count mode=$mode port=$port"
    echo ""

    # Fresh data dirs per run: the demo must be reproducible no matter what
    # an earlier run left behind (stale client offsets against a wiped store
    # would otherwise hang the consumer until its timeout).
    local run_dir
    run_dir=$(mktemp -d "${TMPDIR:-/tmp}/jaws-store-demo.XXXXXX")

    # 0. Refuse to start on a port someone else already holds (see run_pair).
    local holder holder_main
    holder=$(port_holder_pid "$port")
    if [ -n "$holder" ]; then
        holder_main=$(jps -l 2>/dev/null | awk -v p="$holder" '$1 == p {print $2}')
        echo "Port $port is already held by PID $holder${holder_main:+ ($holder_main)}." >&2
        echo "Stop it first:  kill $holder     (or: ./run-sample.sh stop)" >&2
        rm -rf "$run_dir"
        exit 1
    fi
    rm -f "$pid_file"

    # 1. Start the store broker in background
    echo "[1/5] Starting StoreBroker port=$port ..."
    java -cp "$cp:$STORE_MODULE/target/classes" \
        -Dport="$port" \
        -DstorePath="$run_dir/data" \
        -DsyncFlush="${SYNC_FLUSH:-false}" \
        "$STORE_BROKER_MAIN" > "$log_file" 2>&1 &
    local pid=$!
    echo "$pid" > "$pid_file"
    trap "cleanup_provider $pid '$pid_file'; rm -rf '$run_dir'" EXIT
    trap "cleanup_provider $pid '$pid_file'; rm -rf '$run_dir'; exit 130" INT TERM

    # 2. Wait for the broker to accept connections
    printf '[2/5] Waiting for StoreBroker ready '
    local max_wait=15
    local waited=0
    local ready=0
    while [ $waited -lt $max_wait ]; do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo ""
            echo "StoreBroker died before it was ready. Tail of $log_file:" >&2
            tail -5 "$log_file" >&2 || true
            exit 1
        fi
        if port_open "$port"; then
            ready=1
            echo " ready (${waited}s)"
            break
        fi
        sleep 1
        waited=$((waited + 1))
        printf '.'
    done
    if [ $ready -eq 0 ]; then
        echo ""
        echo "StoreBroker not ready after ${max_wait}s; continuing anyway, the clients may fail." >&2
    fi

    # 3. Consume first (in the background) so its pulls suspend and long-poll
    #    on the empty queue; the producer below then wakes them. This ordering
    #    is what actually exercises the hold/wakeup path. A brief settle keeps
    #    the consumer's first pull suspended when the sends arrive.
    echo "[3/5] Consuming in background, expecting $count messages (long-poll hold) ..."
    echo "--------------------------------------------"
    local consumer_log="consumer-store.log"
    local consumer_pid_file=".consumer-store.pid"
    java -cp "$cp:$STORE_MODULE/target/classes" \
        -DdirectUrl="127.0.0.1:$port" -Dexpected="$count" \
        "$STORE_CONSUMER_MAIN" > "$consumer_log" 2>&1 &
    local consumer_pid=$!
    echo "$consumer_pid" > "$consumer_pid_file"
    # Grow the cleanup chain so a Ctrl-C in the window below also reaps the
    # background consumer, not just the broker.
    trap "cleanup_provider $consumer_pid '$consumer_pid_file'; cleanup_provider $pid '$pid_file'; rm -rf '$run_dir'" EXIT
    trap "cleanup_provider $consumer_pid '$consumer_pid_file'; cleanup_provider $pid '$pid_file'; rm -rf '$run_dir'; exit 130" INT TERM
    sleep 2

    # 4. Produce (guarded like run_pair: under set -e a failing leg must not
    #    end the script before the broker and consumer can be stopped). The
    #    sends wake the consumer's suspended pulls.
    echo "[4/5] Sending $count messages ($mode) to wake suspended pulls ..."
    local producer_exit=0
    if java -cp "$cp:$STORE_MODULE/target/classes" \
        -DdirectUrl="127.0.0.1:$port" -Dcount="$count" -Dmode="$mode" \
        "$STORE_PRODUCER_MAIN"; then
        producer_exit=0
    else
        producer_exit=$?
    fi

    # Drain the consumer: if the producer failed, the consumer would otherwise
    # block until its own timeout, so reap it early instead of waiting.
    local consumer_exit=0
    if [ $producer_exit -ne 0 ]; then
        consumer_exit=$producer_exit
        kill "$consumer_pid" 2>/dev/null || true
        wait "$consumer_pid" 2>/dev/null || true
        echo "Skipped: producer failed with exit code $producer_exit" >&2
    elif wait "$consumer_pid"; then
        consumer_exit=0
    else
        consumer_exit=$?
    fi
    cat "$consumer_log"
    echo "--------------------------------------------"

    # 5. Stop broker and clean up
    echo "[5/5] Stopping StoreBroker ..."
    cleanup_provider "$pid" "$pid_file"
    trap - EXIT INT TERM

    local exit_code=$consumer_exit
    [ $producer_exit -ne 0 ] && exit_code=$producer_exit
    if [ $exit_code -ne 0 ]; then
        echo "Exit code: $exit_code"
        echo "Broker log kept for inspection: $log_file"
        echo "Consumer log kept for inspection: $consumer_log"
        rm -rf "$run_dir"
        exit $exit_code
    fi
    rm -rf "$run_dir"
    rm -f "$log_file" "$consumer_log" "$consumer_pid_file"
    echo "=== Done ==="
}

# One store-producer run: $1 classpath, $2 registry, $3 count, $4 first index,
# $5 send mode, $6 queue ids round-robined. Kept separate because the
# multi-instance run sends twice, once on either side of the scale-down.
store_produce() {
    java -cp "$1" -Dregistry="$2" -Dcount="$3" -Dstart="$4" -Dmode="$5" -Dqueues="$6" \
        "$STORE_PRODUCER_MAIN"
}

#
# One-shot multi-master store demo: harbor registry + two brokers (distinct
# brokerName and data dirs) -> registry-mode consumer (background, one pump
# per broker, offsets keyed by brokerName) -> registry-mode producer
# (load-balanced puts waking the suspended pulls, see cmd_store).
#
# With CONSUMERS > 1 the same fleet is consumed by several instances of one
# group, which is the client-side rebalance path (doc/store/store.md section
# 7.4): the queues split across instances, the last instance is then stopped
# with SIGTERM so its queues are handed back, and the survivor picks them up.
# Every instance logs the bodies it received, so the run ends with a key-level
# check that the union covers what was sent exactly once.
#
# Env: COUNT (messages, default 1000), MODE (sync|async|oneway), SYNC_FLUSH,
#      HARBOR_PORT (registry port, default 19848),
#      CONSUMERS (consumer instances of one group, default 1),
#      QUEUES (topic queue ids, default 1; with several instances, twice CONSUMERS),
#      SOAK_SECONDS / ADOPT_WAIT (multi-instance only: instance runtime, and the
#      window given to the survivor to adopt after the scale-down).
#
cmd_store_cluster() {
    local port="${1:-10911}"
    local port_b=$((port + 1))
    local harbor_port="${HARBOR_PORT:-19848}"
    local count="${COUNT:-1000}"
    local mode="${MODE:-sync}"
    local consumers="${CONSUMERS:-1}"
    local default_queues=1
    [ "$consumers" -gt 1 ] && default_queues=$((consumers * 2))
    local queues="${QUEUES:-$default_queues}"
    local soak="${SOAK_SECONDS:-60}"
    local adopt_wait="${ADOPT_WAIT:-8}"

    ensure_built
    local cp bootstrap_cp
    cp=$(build_classpath "$STORE_MODULE")
    bootstrap_cp=$(build_classpath "$HARBOR_BOOTSTRAP_MODULE")

    echo "=== One-shot run (store-cluster) ==="
    echo "count=$count mode=$mode brokers=$port/$port_b registry=127.0.0.1:$harbor_port consumers=$consumers queues=$queues"
    echo ""

    # Fresh data dirs per run (see cmd_store): stale offsets against a wiped
    # store would hang the consumer until its timeout.
    local run_dir
    run_dir=$(mktemp -d "${TMPDIR:-/tmp}/jaws-store-cluster.XXXXXX")

    # Refuse to start on ports someone else already holds (see run_pair).
    local p holder holder_main
    for p in "$harbor_port" "$port" "$port_b"; do
        holder=$(port_holder_pid "$p")
        if [ -n "$holder" ]; then
            holder_main=$(jps -l 2>/dev/null | awk -v pid="$holder" '$1 == pid {print $2}')
            echo "Port $p is already held by PID $holder${holder_main:+ ($holder_main)}." >&2
            echo "Stop it first:  kill $holder     (or: ./run-sample.sh stop)" >&2
            rm -rf "$run_dir"
            exit 1
        fi
    done

    # Cleanup chain grows as each process starts; pids are expanded into the
    # trap string right away so it stays valid after this function unwinds.
    local cleanup="rm -rf '$run_dir'"
    trap "$cleanup" EXIT
    trap "$cleanup; exit 130" INT TERM

    # 1. Start the harbor registry in background
    echo "[1/6] Starting HarborServer (standalone) port=$harbor_port ..."
    java -cp "$bootstrap_cp:$HARBOR_BOOTSTRAP_MODULE/target/classes" \
        "$HARBOR_BOOTSTRAP_MAIN" "$harbor_port" > "provider-store-cluster-harbor.log" 2>&1 &
    local harbor_pid=$!
    echo "$harbor_pid" > ".provider-store-cluster-harbor.pid"
    cleanup="cleanup_provider $harbor_pid '.provider-store-cluster-harbor.pid'; $cleanup"
    trap "$cleanup" EXIT
    trap "$cleanup; exit 130" INT TERM

    local max_wait=20
    local waited=0
    while [ $waited -lt $max_wait ] && ! port_open "$harbor_port"; do
        if ! kill -0 "$harbor_pid" 2>/dev/null; then
            echo "HarborServer died before it was ready. Tail of provider-store-cluster-harbor.log:" >&2
            tail -5 "provider-store-cluster-harbor.log" >&2 || true
            exit 1
        fi
        sleep 1
        waited=$((waited + 1))
    done
    if ! port_open "$harbor_port"; then
        echo "HarborServer not ready after ${max_wait}s; continuing anyway, the clients may fail." >&2
    fi

    # 2. Start two brokers with distinct identities and data dirs
    local name broker_port broker_pid
    for name in a b; do
        broker_port=$port
        [ "$name" = "b" ] && broker_port=$port_b
        echo "[2/6] Starting StoreBroker broker-$name port=$broker_port ..."
        java -cp "$cp:$STORE_MODULE/target/classes" \
            -Dport="$broker_port" \
            -DbrokerName="broker-$name" \
            -DstorePath="$run_dir/data-$name" \
            -DsyncFlush="${SYNC_FLUSH:-false}" \
            -Dregistry="harbor://127.0.0.1:$harbor_port" \
            "$STORE_BROKER_MAIN" > "provider-store-cluster-$name.log" 2>&1 &
        broker_pid=$!
        echo "$broker_pid" > ".provider-store-cluster-$name.pid"
        cleanup="cleanup_provider $broker_pid '.provider-store-cluster-$name.pid'; $cleanup"
        trap "$cleanup" EXIT
        trap "$cleanup; exit 130" INT TERM
    done

    # 3. Wait for both brokers to accept connections
    printf '[3/6] Waiting for StoreBrokers ready '
    waited=0
    local ready=0
    while [ $waited -lt 15 ]; do
        if port_open "$port" && port_open "$port_b"; then
            ready=1
            echo " ready (${waited}s)"
            break
        fi
        for name in a b; do
            broker_pid=$(cat ".provider-store-cluster-$name.pid")
            if ! kill -0 "$broker_pid" 2>/dev/null; then
                echo ""
                echo "StoreBroker broker-$name died before it was ready. Tail of provider-store-cluster-$name.log:" >&2
                tail -5 "provider-store-cluster-$name.log" >&2 || true
                exit 1
            fi
        done
        sleep 1
        waited=$((waited + 1))
        printf '.'
    done
    if [ $ready -eq 0 ]; then
        echo ""
        echo "StoreBrokers not ready after 15s; continuing anyway, the clients may fail." >&2
    fi

    # 4. Consume first (in the background) so the per-broker pumps suspend and
    #    long-poll on the empty queues; the producer below then wakes them
    #    (same ordering rationale as cmd_store). A brief settle keeps the
    #    first pulls suspended when the sends arrive.
    #    One instance waits for the whole count and exits on its own; several
    #    instances of one group each soak for a bounded time and log the bodies they
    #    receive, since no single one of them is supposed to see all of them.
    echo "[4/6] Starting $consumers consumer instance(s), expecting $count messages from both brokers (long-poll hold) ..."
    echo "--------------------------------------------"
    local store_cp="$cp:$STORE_MODULE/target/classes"
    local registry_url="harbor://127.0.0.1:$harbor_port"
    local consumer_logs=() consumer_pids=()
    local idx
    for ((idx = 1; idx <= consumers; idx++)); do
        local consumer_log="consumer-store-cluster-$idx.log"
        local consumer_pid_file=".consumer-store-cluster-$idx.pid"
        local -a consumer_args=(-Dregistry="$registry_url" -Dqueues="$queues" -DconsumerId="c$idx")
        if [ "$consumers" -eq 1 ]; then
            consumer_args+=(-Dexpected="$count")
        else
            consumer_args+=(-Dexpected=0 -DsoakSeconds="$soak" -DprintKeys=true)
        fi
        java -cp "$store_cp" "${consumer_args[@]}" \
            "$STORE_CONSUMER_MAIN" > "$consumer_log" 2>&1 &
        local consumer_pid=$!
        echo "$consumer_pid" > "$consumer_pid_file"
        consumer_logs+=("$consumer_log")
        consumer_pids+=("$consumer_pid")
        cleanup="cleanup_provider $consumer_pid '$consumer_pid_file'; $cleanup"
        trap "$cleanup" EXIT
        trap "$cleanup; exit 130" INT TERM
    done
    sleep 2

    # 5. Produce through the registry (puts spread across both brokers and both
    #    queues); the sends wake the consumer's suspended pulls. With several
    #    instances the send splits in two halves around a scale-down, so the
    #    handed-back queues are read by the survivor instead of waiting for it.
    local producer_exit=0
    local first_half=$count
    [ "$consumers" -gt 1 ] && first_half=$((count / 2))
    echo "[5/6] Sending $first_half messages ($mode, registry mode, $queues queue(s)) to wake suspended pulls ..."
    if ! store_produce "$store_cp" "$registry_url" "$first_half" 0 "$mode" "$queues"; then
        producer_exit=$?
    fi

    if [ $producer_exit -eq 0 ] && [ "$consumers" -gt 1 ]; then
        # 5b. Scale down: SIGTERM the last instance. Its shutdown hook drains the
        #       delivered offsets and then releases its leases, so the survivor should
        #       adopt on the next reconcile tick rather than wait out the lease.
        echo "[5/6] Scaling down: stopping consumer c$consumers (orderly: clean lease release) ..."
        local victim="${consumer_pids[$((consumers - 1))]}"
        kill "$victim" 2>/dev/null || true
        wait "$victim" 2>/dev/null || true
        echo "        letting the survivor adopt for ${adopt_wait}s ..."
        sleep "$adopt_wait"
        echo "[5/6] Sending the remaining $((count - first_half)) messages ..."
        if ! store_produce "$store_cp" "$registry_url" "$((count - first_half))" "$first_half" "$mode" "$queues"; then
            producer_exit=$?
        fi
        # Give the pumps a moment to deliver the tail before the logs are read.
        sleep 3
    fi

    # 6. Drain the clients and read their logs, then stop everything. A count-mode
    #    instance exits by itself once the number arrives; a soak instance is
    #    stopped here with SIGTERM so every release goes through the graceful path.
    local consumer_exit=0
    if [ "$consumers" -eq 1 ]; then
        local cpid="${consumer_pids[0]}"
        if [ $producer_exit -ne 0 ]; then
            consumer_exit=$producer_exit
            kill "$cpid" 2>/dev/null || true
            wait "$cpid" 2>/dev/null || true
            echo "Skipped: producer failed with exit code $producer_exit" >&2
        elif wait "$cpid"; then
            consumer_exit=0
        else
            consumer_exit=$?
        fi
        cat "${consumer_logs[0]}"
        echo "--------------------------------------------"
    else
        for ((idx = 1; idx <= consumers; idx++)); do
            local cpid="${consumer_pids[$((idx - 1))]}"
            kill "$cpid" 2>/dev/null || true
            wait "$cpid" 2>/dev/null || true
            cat "${consumer_logs[$((idx - 1))]}"
            echo "--------------------------------------------"
        done
    fi

    # The claim of the multi-instance run: the fleet's queues were split rather than
    # duplicated, so the union of the bodies every instance logged has to be exactly
    # the indices that were sent — total == distinct == count rules out both a
    # double delivery and a stranded queue, across the split and the scale-down.
    local check_fail=0
    if [ "$consumers" -gt 1 ]; then
        local keyfile="$run_dir/received-keys.txt"
        : > "$keyfile"
        local ckeys
        for ((idx = 1; idx <= consumers; idx++)); do
            ckeys=$(grep -c '^KEY ' "${consumer_logs[$((idx - 1))]}" || true)
            grep '^KEY ' "${consumer_logs[$((idx - 1))]}" | sed 's/^KEY //' >> "$keyfile" || true
            echo "[check] consumer c$idx received $ckeys message(s)"
        done
        local total distinct adopted
        total=$(wc -l < "$keyfile" | tr -d '[:space:]')
        distinct=$(sort -u "$keyfile" | wc -l | tr -d '[:space:]')
        adopted=$(grep -c 'Rebalance adopted' "${consumer_logs[0]}" || true)
        echo "[check] keys total=$total distinct=$distinct expected=$count, survivor adopted=$adopted queue(s)"
        [ "$total" -eq "$count" ] || check_fail=1
        [ "$distinct" -eq "$count" ] || check_fail=1
        [ "$adopted" -ge 1 ] || check_fail=1
        if [ $check_fail -ne 0 ]; then
            echo "[check] FAILED: the split or the handover lost, duplicated or never made a queue."
        else
            echo "[check] PASSED: queues split across instances, handed back on scale-down, no loss and no duplicate."
        fi
    fi

    echo "[6/6] Stopping StoreBrokers and HarborServer ..."
    eval "$cleanup"
    trap - EXIT INT TERM

    local exit_code=$consumer_exit
    [ $producer_exit -ne 0 ] && exit_code=$producer_exit
    [ $check_fail -ne 0 ] && exit_code=1
    if [ $exit_code -ne 0 ]; then
        echo "Exit code: $exit_code"
        echo "Logs kept for inspection: provider-store-cluster-*.log, consumer-store-cluster-*.log"
        exit $exit_code
    fi
    rm -f provider-store-cluster-*.log consumer-store-cluster-*.log
    echo "=== Done ==="
}

cmd_harbor_standalone() {
    ensure_built
    local harbor_port="${1:-19848}"

    local bootstrap_cp
    bootstrap_cp=$(build_classpath "$HARBOR_BOOTSTRAP_MODULE")

    echo "Starting HarborServer (standalone) on port $harbor_port ..."
    echo "Single-node mode (no cluster peers)"
    echo "HTTP Management API: http://localhost:$((harbor_port + 10))/api/*"
    echo "Press Ctrl+C to stop."
    echo "--------------------------------------------"
    java -cp "$bootstrap_cp:$HARBOR_BOOTSTRAP_MODULE/target/classes" \
        "$HARBOR_BOOTSTRAP_MAIN" "$harbor_port"
}

cmd_harbor_cluster() {
    ensure_built
    local cluster="127.0.0.1:19848,127.0.0.1:19849,127.0.0.1:19850"
    local ports=(19848 19849 19850)

    local bootstrap_cp
    bootstrap_cp=$(build_classpath "$HARBOR_BOOTSTRAP_MODULE")

    echo "Starting 3-node HarborServer cluster ..."
    echo "Cluster members: $cluster"
    echo "--------------------------------------------"

    local pids=()
    for port in "${ports[@]}"; do
        java -cp "$bootstrap_cp:$HARBOR_BOOTSTRAP_MODULE/target/classes" \
            "$HARBOR_BOOTSTRAP_MAIN" "$port" --cluster "$cluster" \
            > "harbor-node-${port}.log" 2>&1 &
        pids+=($!)
        echo "$!" > ".harbor-${port}.pid"
        echo "  Node started: port=$port  PID=$!  log=harbor-node-${port}.log"
    done

    echo ""
    echo -n "Waiting for all nodes ready "
    local max_wait=20
    local waited=0
    while [ $waited -lt $max_wait ]; do
        local all_ready=1
        for port in "${ports[@]}"; do
            if ! (echo >/dev/tcp/127.0.0.1/$port) 2>/dev/null; then
                all_ready=0
                break
            fi
        done
        if [ $all_ready -eq 1 ]; then
            echo " ready (${waited}s)"
            break
        fi
        sleep 1
        waited=$((waited + 1))
        echo -n "."
    done
    if [ $waited -ge $max_wait ]; then
        echo " timeout (${max_wait}s)"
    fi

    echo ""
    echo "Management APIs:"
    for port in "${ports[@]}"; do
        echo "  http://localhost:$((port + 10))/api/*"
    done
    echo ""
    echo "Run ./run-sample.sh stop to shut down all nodes."
    echo "============================================"

    # Wait for any child to exit
    wait "${pids[0]}" 2>/dev/null || true
}

# Point the shared harbor one-shot at the nacos-leg sample modules, so the two
# legs are exercised by the same script rather than by a copy of it.
_use_harborx_leg() {
    HARBOR_PROVIDER_MODULE="$HARBORX_PROVIDER_MODULE"
    HARBOR_CONSUMER_MODULE="$HARBORX_CONSUMER_MODULE"
    HARBOR_PROVIDER_MAIN="$HARBORX_PROVIDER_MAIN"
    HARBOR_CONSUMER_MAIN="$HARBORX_CONSUMER_MAIN"
}

cmd_harborx() {
    _use_harborx_leg
    cmd_harbor "$@"
}

cmd_harborx_provider() {
    _use_harborx_leg
    cmd_harbor_provider "$@"
}

cmd_harbor_provider() {
    ensure_built
    local provider_port="${1:-20000}"
    local harbor_port=19848

    # Check if HarborServer is already running
    local harbor_running=0
    if command -v lsof >/dev/null 2>&1; then
        if lsof -Pi :$harbor_port -sTCP:LISTEN -t >/dev/null 2>&1; then
            harbor_running=1
        fi
    else
        if (echo > /dev/tcp/127.0.0.1/$harbor_port) 2>/dev/null; then
            harbor_running=1
        fi
    fi

    if [ $harbor_running -eq 0 ]; then
        echo "HarborServer is not running on port $harbor_port."
        echo ""
        echo "Please start it first:"
        echo "  ./run-sample.sh harbor-standalone"
        exit 1
    fi
    echo "HarborServer detected on port $harbor_port."
    echo "Starting HarborProvider port=$provider_port (Ctrl+C to stop) ..."
    echo "--------------------------------------------"
    local provider_cp
    provider_cp=$(build_classpath "$HARBOR_PROVIDER_MODULE")
    java -cp "$provider_cp:$HARBOR_PROVIDER_MODULE/target/classes" \
        -Dport="$provider_port" \
        -Dharbor.port="$harbor_port" \
        "$HARBOR_PROVIDER_MAIN"
}

cmd_harbor() {
    ensure_built
    local harbor_port="${1:-19848}"
    local provider_port="${2:-20000}"

    # Check if HarborServer is already running (use lsof to avoid triggering HTTP/2 handler errors)
    local harbor_running=0
    if command -v lsof >/dev/null 2>&1; then
        if lsof -Pi :$harbor_port -sTCP:LISTEN -t >/dev/null 2>&1; then
            harbor_running=1
        fi
    else
        # Fallback: try /dev/tcp but suppress errors
        if (echo > /dev/tcp/127.0.0.1/$harbor_port) 2>/dev/null; then
            harbor_running=1
        fi
    fi

    if [ $harbor_running -eq 0 ]; then
        echo "HarborServer is not running on port $harbor_port."
        echo ""
        echo "Please start it first:"
        echo "  ./run-sample.sh harbor-standalone          # port 19848"
        echo "  ./run-sample.sh harbor-standalone $harbor_port  # custom port"
        exit 1
    fi
    echo "HarborServer detected on port $harbor_port."

    local provider_pid_file=".provider-harbor-svc.pid"
    local provider_log_file="provider-harbor-svc.log"

    # 1. Start HarborProvider in background
    echo "[1/4] Starting HarborProvider port=$provider_port ..."
    local provider_cp
    provider_cp=$(build_classpath "$HARBOR_PROVIDER_MODULE")
    java -cp "$provider_cp:$HARBOR_PROVIDER_MODULE/target/classes" \
        -Dport="$provider_port" \
        -Dharbor.port="$harbor_port" \
        "$HARBOR_PROVIDER_MAIN" > "$provider_log_file" 2>&1 &
    local provider_pid=$!
    echo "$provider_pid" > "$provider_pid_file"

    # 2. Wait for provider to register services
    echo -n "[2/4] Waiting for Provider registered "
    local max_wait=15
    local waited=0
    while [ $waited -lt $max_wait ]; do
        if grep -q "exported" "$provider_log_file" 2>/dev/null; then
            echo " ready (${waited}s)"
            break
        fi
        sleep 1
        waited=$((waited + 1))
        echo -n "."
    done
    if [ $waited -ge $max_wait ]; then
        echo " timeout (${max_wait}s), continuing..."
    fi

    # 3. Run consumer
    echo "[3/4] Running Consumer ..."
    echo "--------------------------------------------"
    local consumer_cp
    consumer_cp=$(build_classpath "$HARBOR_CONSUMER_MODULE")
    java -cp "$consumer_cp:$HARBOR_CONSUMER_MODULE/target/classes" \
        -Dharbor.port="$harbor_port" \
        "$HARBOR_CONSUMER_MAIN"
    local consumer_exit=$?
    echo "--------------------------------------------"

    # 4. Stop provider and clean up
    echo "[4/4] Stopping Provider ..."
    if kill -0 "$provider_pid" 2>/dev/null; then
        kill "$provider_pid" 2>/dev/null
        wait "$provider_pid" 2>/dev/null || true
    fi
    rm -f "$provider_pid_file" "$provider_log_file"

    if [ $consumer_exit -ne 0 ]; then
        echo "Consumer exit code: $consumer_exit"
        exit $consumer_exit
    fi
    echo "=== Done ==="
}

# One-shot application-level discovery demo: AppProvider exports DemoService +
# OrderService with registerMode=instance (one application instance + in-memory
# metadata + config mappings), AppConsumer references them plainly and is routed
# to app-level discovery automatically. See doc/registry/app-level-discovery.md.
cmd_app() {
    ensure_built
    local provider_port="${1:-20020}"

    echo "Make sure Nacos is running at 127.0.0.1:8848."

    local provider_pid_file=".provider-app-svc.pid"
    local provider_log_file="provider-app-svc.log"

    # 1. Start AppProvider in background
    echo "[1/4] Starting AppProvider port=$provider_port (registerMode=instance) ..."
    local provider_cp
    provider_cp=$(build_classpath "$APP_PROVIDER_MODULE")
    java -cp "$provider_cp:$APP_PROVIDER_MODULE/target/classes" \
        -Dport="$provider_port" \
        "$APP_PROVIDER_MAIN" > "$provider_log_file" 2>&1 &
    local provider_pid=$!
    echo "$provider_pid" > "$provider_pid_file"

    # 2. Wait until BOTH services are exported: the second export also writes
    #    the OrderService mapping the consumer needs for app-level routing.
    echo -n "[2/4] Waiting for application instance registered "
    local max_wait=15
    local waited=0
    while [ $waited -lt $max_wait ]; do
        if grep -q "OrderService exported" "$provider_log_file" 2>/dev/null; then
            echo " ready (${waited}s)"
            break
        fi
        sleep 1
        waited=$((waited + 1))
        echo -n "."
    done
    if [ $waited -ge $max_wait ]; then
        echo " timeout (${max_wait}s), continuing..."
    fi

    # 3. Run consumer
    echo "[3/4] Running AppConsumer ..."
    echo "--------------------------------------------"
    local consumer_cp
    consumer_cp=$(build_classpath "$APP_CONSUMER_MODULE")
    java -cp "$consumer_cp:$APP_CONSUMER_MODULE/target/classes" \
        "$APP_CONSUMER_MAIN"
    local consumer_exit=$?
    echo "--------------------------------------------"

    # 4. Stop provider and clean up
    echo "[4/4] Stopping AppProvider ..."
    if kill -0 "$provider_pid" 2>/dev/null; then
        kill "$provider_pid" 2>/dev/null
        wait "$provider_pid" 2>/dev/null || true
    fi
    rm -f "$provider_pid_file" "$provider_log_file"

    if [ $consumer_exit -ne 0 ]; then
        echo "Consumer exit code: $consumer_exit"
        exit $consumer_exit
    fi
    echo "=== Done ==="
}

# One-shot app-level discovery demo on the harbor leg: same local-metadata flow
# as cmd_app, but the instance pointer and mappings live in HarborServer.
# See doc/registry/app-level-discovery.md.
cmd_app2() {
    ensure_built
    local harbor_port="${1:-19848}"
    local provider_port="${2:-20021}"

    # Check if HarborServer is already running (use lsof to avoid triggering HTTP/2 handler errors)
    local harbor_running=0
    if command -v lsof >/dev/null 2>&1; then
        if lsof -Pi :$harbor_port -sTCP:LISTEN -t >/dev/null 2>&1; then
            harbor_running=1
        fi
    else
        # Fallback: try /dev/tcp but suppress errors
        if (echo > /dev/tcp/127.0.0.1/$harbor_port) 2>/dev/null; then
            harbor_running=1
        fi
    fi

    if [ $harbor_running -eq 0 ]; then
        echo "HarborServer is not running on port $harbor_port."
        echo ""
        echo "Please start it first:"
        echo "  ./run-sample.sh harbor-standalone          # port 19848"
        echo "  ./run-sample.sh harbor-standalone $harbor_port  # custom port"
        exit 1
    fi
    echo "HarborServer detected on port $harbor_port."

    local provider_pid_file=".provider-app2-svc.pid"
    local provider_log_file="provider-app2-svc.log"

    # 1. Start App2Provider in background
    echo "[1/4] Starting App2Provider port=$provider_port (registerMode=instance) ..."
    local provider_cp
    provider_cp=$(build_classpath "$APP2_PROVIDER_MODULE")
    java -cp "$provider_cp:$APP2_PROVIDER_MODULE/target/classes" \
        -Dport="$provider_port" \
        -Dharbor.port="$harbor_port" \
        "$APP2_PROVIDER_MAIN" > "$provider_log_file" 2>&1 &
    local provider_pid=$!
    echo "$provider_pid" > "$provider_pid_file"

    # 2. Wait until BOTH services are exported: the second export also writes
    #    the OrderService mapping the consumer needs for app-level routing.
    echo -n "[2/4] Waiting for application instance registered "
    local max_wait=15
    local waited=0
    while [ $waited -lt $max_wait ]; do
        if grep -q "OrderService exported" "$provider_log_file" 2>/dev/null; then
            echo " ready (${waited}s)"
            break
        fi
        sleep 1
        waited=$((waited + 1))
        echo -n "."
    done
    if [ $waited -ge $max_wait ]; then
        echo " timeout (${max_wait}s), continuing..."
    fi

    # 3. Run consumer
    echo "[3/4] Running App2Consumer ..."
    echo "--------------------------------------------"
    local consumer_cp
    consumer_cp=$(build_classpath "$APP2_CONSUMER_MODULE")
    java -cp "$consumer_cp:$APP2_CONSUMER_MODULE/target/classes" \
        -Dharbor.port="$harbor_port" \
        "$APP2_CONSUMER_MAIN"
    local consumer_exit=$?
    echo "--------------------------------------------"

    # 4. Stop provider and clean up
    echo "[4/4] Stopping App2Provider ..."
    if kill -0 "$provider_pid" 2>/dev/null; then
        kill "$provider_pid" 2>/dev/null
        wait "$provider_pid" 2>/dev/null || true
    fi
    rm -f "$provider_pid_file" "$provider_log_file"

    if [ $consumer_exit -ne 0 ]; then
        echo "Consumer exit code: $consumer_exit"
        exit $consumer_exit
    fi
    echo "=== Done ==="
}

# One-shot app-level discovery demo on the zookeeper leg: same local-metadata
# flow as cmd_app, but the instance is an ephemeral znode and the mappings are
# persistent znodes under /jaws/dynamic-config/. See doc/registry/app-level-discovery.md.
cmd_app3() {
    ensure_built
    local provider_port="${1:-20022}"

    echo "Make sure ZooKeeper is running at 127.0.0.1:2181."

    local provider_pid_file=".provider-app3-svc.pid"
    local provider_log_file="provider-app3-svc.log"

    # 1. Start App3Provider in background
    echo "[1/4] Starting App3Provider port=$provider_port (registerMode=instance) ..."
    local provider_cp
    provider_cp=$(build_classpath "$APP3_PROVIDER_MODULE")
    java -cp "$provider_cp:$APP3_PROVIDER_MODULE/target/classes" \
        -Dport="$provider_port" \
        "$APP3_PROVIDER_MAIN" > "$provider_log_file" 2>&1 &
    local provider_pid=$!
    echo "$provider_pid" > "$provider_pid_file"

    # 2. Wait until BOTH services are exported: the second export also writes
    #    the OrderService mapping the consumer needs for app-level routing.
    echo -n "[2/4] Waiting for application instance registered "
    local max_wait=15
    local waited=0
    while [ $waited -lt $max_wait ]; do
        if grep -q "OrderService exported" "$provider_log_file" 2>/dev/null; then
            echo " ready (${waited}s)"
            break
        fi
        sleep 1
        waited=$((waited + 1))
        echo -n "."
    done
    if [ $waited -ge $max_wait ]; then
        echo " timeout (${max_wait}s), continuing..."
    fi

    # 3. Run consumer
    echo "[3/4] Running App3Consumer ..."
    echo "--------------------------------------------"
    local consumer_cp
    consumer_cp=$(build_classpath "$APP3_CONSUMER_MODULE")
    java -cp "$consumer_cp:$APP3_CONSUMER_MODULE/target/classes" \
        "$APP3_CONSUMER_MAIN"
    local consumer_exit=$?
    echo "--------------------------------------------"

    # 4. Stop provider and clean up
    echo "[4/4] Stopping App3Provider ..."
    if kill -0 "$provider_pid" 2>/dev/null; then
        kill "$provider_pid" 2>/dev/null
        wait "$provider_pid" 2>/dev/null || true
    fi
    rm -f "$provider_pid_file" "$provider_log_file"

    if [ $consumer_exit -ne 0 ]; then
        echo "Consumer exit code: $consumer_exit"
        exit $consumer_exit
    fi
    echo "=== Done ==="
}

# Point the shared raft one-shot at the nacos-leg sample modules, so the two
# legs are exercised by the same script rather than by a copy of it.
_use_raftx_leg() {
    RAFT_PROVIDER_MODULE="$RAFTX_PROVIDER_MODULE"
    RAFT_CONSUMER_MODULE="$RAFTX_CONSUMER_MODULE"
    RAFT_PROVIDER_MAIN="$RAFTX_PROVIDER_MAIN"
    RAFT_CONSUMER_MAIN="$RAFTX_CONSUMER_MAIN"
    RAFT_PROVIDER_PORT=20011
    RAFT_SVC_TAG="raftx-svc"
}

cmd_raftx() {
    _use_raftx_leg
    cmd_raft "$@"
}

# One-shot persistent-instance demo: RaftProvider registers DemoService with
# ephemeral=false (committed through harbor's Raft CP path), RaftConsumer
# discovers and calls it. Unlike the ephemeral harbor demo, the registration
# SURVIVES the provider shutdown at the end — that durability is the point.
cmd_raft() {
    ensure_built
    local harbor_port=19848
    local provider_port="${RAFT_PROVIDER_PORT:-20010}"
    local svc_tag="${RAFT_SVC_TAG:-raft-svc}"

    # Check if HarborServer is already running (lsof avoids triggering HTTP/2 handler errors)
    local harbor_running=0
    if command -v lsof >/dev/null 2>&1; then
        if lsof -Pi :$harbor_port -sTCP:LISTEN -t >/dev/null 2>&1; then
            harbor_running=1
        fi
    else
        if (echo > /dev/tcp/127.0.0.1/$harbor_port) 2>/dev/null; then
            harbor_running=1
        fi
    fi

    if [ $harbor_running -eq 0 ]; then
        echo "HarborServer is not running on port $harbor_port."
        echo ""
        echo "Please start it first:"
        echo "  ./run-sample.sh harbor-standalone          # single node"
        echo "  ./run-sample.sh harbor-cluster             # 3-node raft cluster"
        exit 1
    fi
    echo "HarborServer detected on port $harbor_port."

    local provider_pid_file=".provider-${svc_tag}.pid"
    local provider_log_file="provider-${svc_tag}.log"

    # 1. Start RaftProvider in background
    echo "[1/4] Starting RaftProvider port=$provider_port (persistent instance) ..."
    local provider_cp
    provider_cp=$(build_classpath "$RAFT_PROVIDER_MODULE")
    java -cp "$provider_cp:$RAFT_PROVIDER_MODULE/target/classes" \
        -Dport="$provider_port" \
        -Dharbor.port="$harbor_port" \
        "$RAFT_PROVIDER_MAIN" > "$provider_log_file" 2>&1 &
    local provider_pid=$!
    echo "$provider_pid" > "$provider_pid_file"

    # 2. Wait for the persistent registration to commit through raft
    echo -n "[2/4] Waiting for persistent registration "
    local max_wait=15
    local waited=0
    while [ $waited -lt $max_wait ]; do
        if grep -q "Persistent instance registered" "$provider_log_file" 2>/dev/null; then
            echo " ready (${waited}s)"
            break
        fi
        sleep 1
        waited=$((waited + 1))
        echo -n "."
    done
    if [ $waited -ge $max_wait ]; then
        echo " timeout (${max_wait}s), continuing..."
    fi

    # 3. Run consumer
    echo "[3/4] Running RaftConsumer ..."
    echo "--------------------------------------------"
    local consumer_cp
    consumer_cp=$(build_classpath "$RAFT_CONSUMER_MODULE")
    java -cp "$consumer_cp:$RAFT_CONSUMER_MODULE/target/classes" \
        -Dharbor.port="$harbor_port" \
        "$RAFT_CONSUMER_MAIN"
    local consumer_exit=$?
    echo "--------------------------------------------"

    # 4. Stop provider and clean up. The registration itself stays in harbor's
    # raft log — kill -9 semantics: the leader's TCP probe flips it unhealthy.
    echo "[4/4] Stopping RaftProvider ..."
    if kill -0 "$provider_pid" 2>/dev/null; then
        kill "$provider_pid" 2>/dev/null
        wait "$provider_pid" 2>/dev/null || true
    fi
    rm -f "$provider_pid_file" "$provider_log_file"

    if [ $consumer_exit -ne 0 ]; then
        echo "Consumer exit code: $consumer_exit"
        exit $consumer_exit
    fi
    echo "=== Done ==="
    echo "Note: the persistent registration survives this shutdown (that is the demo)."
    echo "Inspect it:  curl http://localhost:$((harbor_port + 10))/api/raft"
    echo "Re-running this command replaces the instance idempotently."
}

cmd_wire_interop() {
    ensure_built
    local run_keepalive=0
    for arg in "$@"; do
        case "$arg" in
            --keepalive) run_keepalive=1 ;;
        esac
    done

    local interop_cp
    interop_cp=$(build_classpath "$WIRE_INTEROP_MODULE")
    interop_cp="$interop_cp:$WIRE_INTEROP_MODULE/target/classes"

    local passed=0
    local failed=0
    local total=0

    run_interop_demo() {
        local name="$1" main_class="$2"
        total=$((total + 1))
        echo ""
        echo "================================================================"
        echo "  [$total] $name"
        echo "================================================================"
        if java -cp "$interop_cp" "$main_class"; then
            echo ">>> $name PASSED"
            passed=$((passed + 1))
        else
            echo ">>> $name FAILED"
            failed=$((failed + 1))
        fi
    }

    echo "============================================"
    echo "  Wire Interop — Full Verification Suite"
    echo "============================================"

    # 1. GrpcCallWireDemo: grpc-java client -> jaws-wire server (self-contained)
    run_interop_demo "GrpcCallWireDemo (grpc-java -> jaws-wire)" "$WIRE_INTEROP_GRPC_CALL_WIRE"

    # 2. WireHealthDemo: gRPC health check (self-contained)
    run_interop_demo "WireHealthDemo (gRPC health check)" "$WIRE_INTEROP_HEALTH"

    # 3. ManagedChannelDemo: load balancing (self-contained)
    run_interop_demo "ManagedChannelDemo (load balancing)" "$WIRE_INTEROP_MANAGED"

    # 4. WireInterceptorDemo: server interceptor chain (grpc-java client ->
    #    jaws-wire server), self-contained
    run_interop_demo "WireInterceptorDemo (server interceptors)" "$WIRE_INTEROP_SERVER_INTERCEPTOR"

    # 5. WireClientInterceptorDemo: client interceptor chain across all four
    #    call shapes against a self-contained grpc-java server (self-contained)
    run_interop_demo "WireClientInterceptorDemo (client interceptors, 4 shapes)" "$WIRE_INTEROP_CLIENT_INTERCEPTOR"

    # 6. WireGoAwayDemo: grpc-java server with maxConnectionAge forces GOAWAY;
    #    WireClient must go READY -> IDLE and async-reconnect back to READY
    #    (self-contained)
    run_interop_demo "WireGoAwayDemo (server GOAWAY, async reconnect)" "$WIRE_INTEROP_GOAWAY"

    # 7. WireCallGrpcDemo: WireClient -> grpc-java server (needs GrpcServerMain)
    total=$((total + 1))
    echo ""
    echo "================================================================"
    echo "  [$total] WireCallGrpcDemo (WireClient -> grpc-java)"
    echo "================================================================"
    echo "[setup] Starting GrpcServerMain on port 50060 ..."
    java -cp "$interop_cp" "$WIRE_INTEROP_GRPC_SERVER" > /tmp/grpc-server-main.log 2>&1 &
    local grpc_pid=$!

    # Wait for grpc-java server ready
    local max_wait=10
    local waited=0
    while [ $waited -lt $max_wait ]; do
        if (echo >/dev/tcp/127.0.0.1/50060) 2>/dev/null; then
            break
        fi
        sleep 1
        waited=$((waited + 1))
    done
    if [ $waited -ge $max_wait ]; then
        echo ">>> WireCallGrpcDemo SKIPPED (GrpcServerMain failed to start)"
        failed=$((failed + 1))
    else
        echo "[setup] GrpcServerMain ready (PID=$grpc_pid, waited ${waited}s)"
        if java -cp "$interop_cp" "$WIRE_INTEROP_WIRE_CALL_GRPC"; then
            echo ">>> WireCallGrpcDemo PASSED"
            passed=$((passed + 1))
        else
            echo ">>> WireCallGrpcDemo FAILED"
            failed=$((failed + 1))
        fi
    fi
    kill "$grpc_pid" 2>/dev/null
    wait "$grpc_pid" 2>/dev/null || true
    rm -f /tmp/grpc-server-main.log

    # 7. (Optional) WireKeepaliveDemo: keepalive policy verification (~55s)
    if [ $run_keepalive -eq 1 ]; then
        run_interop_demo "WireKeepaliveDemo (keepalive policy, ~55s)" "$WIRE_INTEROP_KEEPALIVE"
    fi

    # Summary
    echo ""
    echo "============================================"
    echo "  Summary"
    echo "============================================"
    echo "  Passed : $passed"
    echo "  Failed : $failed"
    echo "  Total  : $total"
    if [ $run_keepalive -eq 0 ]; then
        echo "  (add --keepalive to also run WireKeepaliveDemo)"
    fi
    echo "============================================"

    if [ $failed -gt 0 ]; then
        exit 1
    fi
    echo "All wire-interop demos passed."
}

cmd_consumer() {
    ensure_built
    echo "Running ZkConsumer..."
    echo "--------------------------------------------"
    $MVN exec:java -pl "$CONSUMER_MODULE" -Dexec.mainClass="$CONSUMER_MAIN" -q
}

cmd_bench_store() {
    ensure_built
    local cp
    cp=$(build_classpath "$STORE_MODULE")
    echo "Running Benchmark [jaws-store kernel] path=${STORE_PATH:-/tmp/jaws-store-bench} msgSize=${MSG_SIZE:-128} queues=${QUEUES:-8} producers=${PRODUCERS:-16} steps=${STEPS:-50000,100000,200000,400000,0}"
    echo "--------------------------------------------"
    java -cp "$cp:$STORE_MODULE/target/classes" \
        -DstorePath="${STORE_PATH:-/tmp/jaws-store-bench}" \
        -DmsgSize="${MSG_SIZE:-128}" \
        -Dqueues="${QUEUES:-8}" \
        -Dproducers="${PRODUCERS:-16}" \
        -Dsteps="${STEPS:-50000,100000,200000,400000,0}" \
        -DstepSeconds="${STEP_SECONDS:-30}" \
        -DretentionMillis="${RETENTION_MILLIS:-60000}" \
        -DcleanupIntervalMillis="${CLEANUP_MILLIS:-3000}" \
        "$STORE_BENCH_MAIN"
}

#
# Fold the per-process producer stage reports into one line per stage. Rates are
# already per-second diffs over the same nominal stage window, so they sum; failures
# and stalls sum; the average send latency is weighted by each process's accepted
# share (an unweighted mean would let a starved process speak as loudly as a busy
# one); the max latency is the worst single send across all processes. A stage is
# reported SEND_FAILED if any process was rejected, PACER_SHORTFALL if only pacing
# fell short. Field positions come from StorePipelineBenchmark.summarizeProducerStep:
#   step <i> target=<t> | offered <o> accepted <a>/s | failed=<f> | send avg <u>us max <m>ms stalls=<s> | <verdict>
#
aggregate_producer_reports() {
    local files=("$@")
    local lines
    lines=$(grep -h '^step ' "${files[@]}" 2>/dev/null || true)
    echo "============================================"
    echo "Aggregate producer report over ${#files[@]} producer process(es), one broker connection each:"
    if [ -z "$lines" ]; then
        echo "  no 'step ...' lines found in ${files[*]} - check those logs for startup errors."
        echo "============================================"
        return 0
    fi
    printf "%-6s %-10s %12s %12s %12s %12s %11s %10s  %s\n" \
        step target offered/s accepted/s failed "send avg" "send max" stalls verdict
    echo "$lines" | awk '
    BEGIN { last = -1 }
    {
        i = $2 + 0
        tgt = $3; sub(/^target=/, "", tgt)
        off = $6
        acc = $8; sub(/\/s$/, "", acc)
        fail = $10; sub(/^failed=/, "", fail)
        avg = $14; sub(/us$/, "", avg)
        max = $16; sub(/ms$/, "", max)
        st = $17; sub(/^stalls=/, "", st)
        verdict = $19
        procs[i]++; target[i] = tgt
        offered[i] += off; accepted[i] += acc
        failed[i] += fail; stalls[i] += st
        wsum[i] += avg * acc
        if (max + 0 > wmax[i] + 0) wmax[i] = max
        if (verdict == "SEND_FAILED") verdicts[i] = "SEND_FAILED"
        else if (verdict == "PACER_SHORTFALL" && verdicts[i] != "SEND_FAILED") verdicts[i] = "PACER_SHORTFALL"
        else if (verdicts[i] == "") verdicts[i] = "OFFER_OK"
        if (i > last) last = i
    }
    END {
        for (i = 0; i <= last; i++) {
            if (!(i in procs)) continue
            avg = accepted[i] > 0 ? wsum[i] / accepted[i] : 0
            printf "%-6d %-10s %12.0f %12.0f %12d %9.0fus %9.1fms %10d  %s (%d procs)\n", \
                i, target[i], offered[i], accepted[i], failed[i], avg, wmax[i], stalls[i], \
                verdicts[i], procs[i]
        }
    }'
    echo "============================================"
    echo "Per-process details: ${files[*]}"
    echo "Aggregate production rate is also measurable broker-side: the consumer process"
    echo "prints prodRate/s from sum(maxOffset), independent of these logs."
}

cmd_bench_store_rpc() {
    ensure_built
    local cp
    cp=$(build_classpath "$STORE_MODULE")
    local role="${ROLE:-all}"
    local procs="${PRODUCER_PROCS:-1}"
    local max_inflight="${MAX_INFLIGHT:-512}"
    echo "Running Benchmark [jaws-store RPC closed loop] role=$role host=${HOST:-127.0.0.1} port=${PORT:-10911} path=${STORE_PATH:-/tmp/jaws-store-bench-rpc} queues=${QUEUES:-8} producers=${PRODUCERS:-16} producerProcs=$procs logDir=${LOG_DIR:-/tmp} maxInflight=$max_inflight group=${GROUP:-bench-group} sendMode=${SEND_MODE:-async} steps=${STEPS:-50000,100000,200000,400000,600000,800000,0}"
    echo "--------------------------------------------"
    local -a bench_args=(
        -Drole="$role"
        -Dhost="${HOST:-127.0.0.1}"
        -DstorePath="${STORE_PATH:-/tmp/jaws-store-bench-rpc}"
        -Dport="${PORT:-10911}"
        -DmsgSize="${MSG_SIZE:-128}"
        -Dqueues="${QUEUES:-8}"
        -Dproducers="${PRODUCERS:-16}"
        -Dgroup="${GROUP:-bench-group}"
        -DsendMode="${SEND_MODE:-async}"
        -DmaxInflight="$max_inflight"
        -DpullBatch="${PULL_BATCH:-32}"
        -DsuspendTimeout="${SUSPEND_TIMEOUT:-15000}"
        -Dsteps="${STEPS:-50000,100000,200000,400000,600000,800000,0}"
        -DstepSeconds="${STEP_SECONDS:-30}"
        -DretentionMillis="${RETENTION_MILLIS:-60000}"
        -DcleanupIntervalMillis="${CLEANUP_MILLIS:-3000}"
    )
    if [ "$role" != "producer" ] || [ "$procs" -le 1 ]; then
        [ "$procs" -gt 1 ] && echo "PRODUCER_PROCS=$procs ignored: only ROLE=producer fans out into separate processes."
        java -cp "$cp:$STORE_MODULE/target/classes" "${bench_args[@]}" "$STORE_PIPELINE_BENCH_MAIN"
        return
    fi
    # One JVM per broker connection: the transport shares a single client per remote
    # host:port, so fanning out threads cannot add sockets - only fanning out processes can.
    # The classpath is resolved once above so the launches land within the same few hundred
    # milliseconds; every process runs its own stage clock and the aggregate assumes they align.
    # Logs go under LOG_DIR (default /tmp) instead of the worktree, so a run leaves no repo residue.
    local log_dir="${LOG_DIR:-/tmp}"
    local log_prefix="${log_dir%/}/jaws-bench-rpc-${PORT:-10911}-producer"
    local -a logs=() pids=()
    local n
    for ((n = 1; n <= procs; n++)); do
        local log="${log_prefix}-${n}.log"
        logs+=("$log")
        java -cp "$cp:$STORE_MODULE/target/classes" "${bench_args[@]}" "$STORE_PIPELINE_BENCH_MAIN" \
            > "$log" 2>&1 &
        local pid=$!
        pids+=("$pid")
        echo "Producer #$n started (PID=$pid, log: $log)"
    done
    local died=0
    for ((n = 0; n < ${#pids[@]}; n++)); do
        if ! wait "${pids[$n]}"; then
            died=$((died + 1))
            echo "!! producer #$((n + 1)) exited non-zero, see ${logs[$n]}"
        fi
    done
    aggregate_producer_reports "${logs[@]}"
    if [ $died -gt 0 ]; then
        exit 1
    fi
}

cmd_bench_injvm() {
    ensure_built
    local threads="${THREADS:-4}"
    local warmup="${WARMUP:-5}"
    local duration="${DURATION:-10}"
    local sleep_ms="${SLEEP:-0}"
    echo "Running Benchmark [injvm] threads=$threads warmup=${warmup}s duration=${duration}s sleep=${sleep_ms}ms"
    echo "--------------------------------------------"
    $MVN exec:java -pl "$BENCHMARK_MODULE" \
        -Dexec.mainClass="$BENCHMARK_MAIN" \
        -Dprotocol=injvm \
        -Dthreads="$threads" \
        -Dwarmup="$warmup" \
        -Dduration="$duration" \
        -Dsleep="$sleep_ms" \
        -q
}

cmd_bench_jaws() {
    ensure_built
    local threads="${THREADS:-4}"
    local warmup="${WARMUP:-5}"
    local duration="${DURATION:-10}"
    local port="${PORT:-10010}"
    local serialization="${SERIALIZATION:-fastjson2}"
    local transport="${TRANSPORT:-netty}"
    local sleep_ms="${SLEEP:-0}"
    local role="${ROLE:-all}"
    local host="${HOST:-127.0.0.1}"
    local cp
    cp=$(build_classpath "$BENCHMARK_MODULE")
    cp="$cp:$BENCHMARK_MODULE/target/classes:jaws-samples/jaws-sample-injvm/target/classes"
    # THREADS / WARMUP / DURATION drive runPhase, which only all / consumer reach.
    local load=""
    if [ "$role" != "provider" ]; then
        load=" threads=$threads warmup=${warmup}s duration=${duration}s"
    fi
    echo "Running Benchmark [jaws+$transport] role=$role$load port=$port serialization=$serialization transport=$transport sleep=${sleep_ms}ms host=$host"
    echo "--------------------------------------------"
    local -a bench_args=(
        -Dprotocol=jaws
        -Dtransport="$transport"
        -Drole="$role"
        -Dport="$port"
        -Dserialization="$serialization"
        -Dsleep="$sleep_ms"
        -Dhost="$host"
    )
    if [ "$role" != "provider" ]; then
        bench_args+=(-Dthreads="$threads" -Dwarmup="$warmup" -Dduration="$duration")
    fi
    java -cp "$cp" "${bench_args[@]}" "$BENCHMARK_MAIN"
}

cmd_bench_wire() {
    ensure_built
    local threads="${THREADS:-4}"
    local warmup="${WARMUP:-5}"
    local duration="${DURATION:-10}"
    local port="${PORT:-50051}"
    local compression="${COMPRESSION:-}"
    local dispatch="${DISPATCH:-pipeline}"
    local role="${ROLE:-all}"
    local host="${HOST:-127.0.0.1}"
    local cp
    cp=$(build_classpath "$BENCHMARK_MODULE")
    cp="$cp:$BENCHMARK_MODULE/target/classes:jaws-samples/jaws-sample-injvm/target/classes"
    # THREADS / WARMUP / DURATION drive runPhase, which only all / consumer reach.
    local load=""
    if [ "$role" != "provider" ]; then
        load=" threads=$threads warmup=${warmup}s duration=${duration}s"
    fi
    echo "Running Benchmark [wire] role=$role$load port=$port compression=${compression:-none} dispatch=$dispatch host=$host"
    echo "--------------------------------------------"
    local -a bench_args=(
        -Drole="$role"
        -Dport="$port"
        -Dcompression="$compression"
        -Ddispatch="$dispatch"
        -Dhost="$host"
    )
    if [ "$role" != "provider" ]; then
        bench_args+=(-Dthreads="$threads" -Dwarmup="$warmup" -Dduration="$duration")
    fi
    java -cp "$cp" "${bench_args[@]}" "$WIRE_BENCHMARK_MAIN"
}

cmd_bench_grpc() {
    ensure_built
    local server="${SERVER:-wire}"
    local threads="${THREADS:-4}"
    local warmup="${WARMUP:-5}"
    local duration="${DURATION:-10}"
    local port="${PORT:-50051}"
    local role="${ROLE:-all}"
    local host="${HOST:-127.0.0.1}"
    local cp
    cp=$(build_classpath "$BENCHMARK_MODULE")
    cp="$cp:$BENCHMARK_MODULE/target/classes:jaws-samples/jaws-sample-injvm/target/classes"
    # THREADS / WARMUP / DURATION drive runPhase, which only all / consumer reach.
    local load=""
    if [ "$role" != "provider" ]; then
        load=" threads=$threads warmup=${warmup}s duration=${duration}s"
    fi
    echo "Running Benchmark [grpc-java client -> $server] role=$role$load port=$port host=$host"
    echo "--------------------------------------------"
    local -a bench_args=(
        -Dserver="$server"
        -Drole="$role"
        -Dport="$port"
        -Dhost="$host"
    )
    if [ "$role" != "provider" ]; then
        bench_args+=(-Dthreads="$threads" -Dwarmup="$warmup" -Dduration="$duration")
    fi
    java -cp "$cp" "${bench_args[@]}" "$GRPC_BENCHMARK_MAIN"
}

#
# Dubbo protocol benchmark, same shape as cmd_bench_jaws: one foreground JVM per
# role. Split processes are the point - provider and consumer in one JVM would
# share CPU and GC, so the numbers would describe the machine, not the protocol.
# ROLE=provider blocks until Ctrl-C, so the consumer can be re-run against it with
# other THREADS / DURATION / SERIALIZATION without restarting the provider.
# Env: ROLE, THREADS, WARMUP, DURATION, PORT, HOST, SERIALIZATION, SERVER_THREADS, SLEEP.
#
cmd_bench_dubbo() {
    ensure_built
    local role="${ROLE:-all}"
    local threads="${THREADS:-4}"
    local warmup="${WARMUP:-5}"
    local duration="${DURATION:-10}"
    local port="${PORT:-20880}"
    local host="${HOST:-127.0.0.1}"
    local serialization="${SERIALIZATION:-fastjson2}"
    local server_threads="${SERVER_THREADS:-200}"
    local sleep_ms="${SLEEP:-0}"
    local cp
    cp=$(build_classpath "$BENCHMARK_MODULE")
    cp="$cp:$BENCHMARK_MODULE/target/classes:jaws-samples/jaws-sample-injvm/target/classes"
    # THREADS / WARMUP / DURATION drive runPhase, which only all / consumer reach.
    local load=""
    if [ "$role" != "provider" ]; then
        load=" threads=$threads warmup=${warmup}s duration=${duration}s"
    fi
    echo "Running Benchmark [dubbo] role=$role$load port=$port host=$host serialization=$serialization serverThreads=$server_threads sleep=${sleep_ms}ms"
    echo "--------------------------------------------"
    local -a bench_args=(
        -Drole="$role"
        -Dport="$port"
        -Dhost="$host"
        -Dserialization="$serialization"
        -DserverThreads="$server_threads"
        -Dsleep="$sleep_ms"
    )
    if [ "$role" != "provider" ]; then
        bench_args+=(-Dthreads="$threads" -Dwarmup="$warmup" -Dduration="$duration")
    fi
    java -cp "$cp" "${bench_args[@]}" "$DUBBO_BENCHMARK_MAIN"
}

#
# Dubbo triple protocol benchmark (HTTP/2), same shape as cmd_bench_dubbo: one
# foreground JVM per role, default port 20890 so it never collides with the
# dubbo leg's 20880 (and its 20881 / 20882 metadata ports).
# Env: ROLE, THREADS, WARMUP, DURATION, PORT, HOST, SERIALIZATION, SERVER_THREADS, SLEEP.
#
cmd_bench_triple() {
    ensure_built
    local role="${ROLE:-all}"
    local threads="${THREADS:-4}"
    local warmup="${WARMUP:-5}"
    local duration="${DURATION:-10}"
    local port="${PORT:-20890}"
    local host="${HOST:-127.0.0.1}"
    local serialization="${SERIALIZATION:-fastjson2}"
    local server_threads="${SERVER_THREADS:-200}"
    local sleep_ms="${SLEEP:-0}"
    local cp
    cp=$(build_classpath "$BENCHMARK_MODULE")
    cp="$cp:$BENCHMARK_MODULE/target/classes:jaws-samples/jaws-sample-injvm/target/classes"
    # THREADS / WARMUP / DURATION drive runPhase, which only all / consumer reach.
    local load=""
    if [ "$role" != "provider" ]; then
        load=" threads=$threads warmup=${warmup}s duration=${duration}s"
    fi
    echo "Running Benchmark [triple] role=$role$load port=$port host=$host serialization=$serialization serverThreads=$server_threads sleep=${sleep_ms}ms"
    echo "--------------------------------------------"
    local -a bench_args=(
        -Drole="$role"
        -Dport="$port"
        -Dhost="$host"
        -Dserialization="$serialization"
        -DserverThreads="$server_threads"
        -Dsleep="$sleep_ms"
    )
    if [ "$role" != "provider" ]; then
        bench_args+=(-Dthreads="$threads" -Dwarmup="$warmup" -Dduration="$duration")
    fi
    java -cp "$cp" "${bench_args[@]}" "$TRIPLE_BENCHMARK_MAIN"
}

#
# kafka-clients demos and benchmark against a locally started Kafka. Nothing is
# in-process: a broker must already be reachable (default 127.0.0.1:9092). All
# knobs are environment variables so the demos share the run-sample.sh idiom.
#
# Env (producer/consumer/bench): BOOTSTRAP, TOPIC, MSG_SIZE.
# Env (kafka-producer):          COUNT, MODE (sync|async|oneway), ACKS, COMPRESSION.
# Env (kafka-consumer):          GROUP, EXPECTED, MAX_WAIT.
# Env (kafka-share):             COUNT, SHARE_THREADS, ACK (implicit|accept|mixed), SHARE_WARMUP,
#                                IDLE_MS, MAX_WAIT.
# Env (kafka-share-consumer):    GROUP, SHARE_THREADS, ACK, IDLE_MS, MAX_WAIT.
# Env (kafka-tx):                COUNT, ISOLATION, IDLE_MS, MAX_WAIT.
# Env (kafka-tx-producer):       COUNT, COMMIT (true|false).
# Env (kafka-tx-consumer):       GROUP, ISOLATION, IDLE_MS, MAX_WAIT.
# Env (bench-kafka):             PARTITIONS, REPLICATION, PRODUCERS, CONSUMERS,
#                                DURATION, ACKS, COMPRESSION, LINGER_MS, BATCH_SIZE.
#

kafka_bootstrap() { echo "${BOOTSTRAP:-127.0.0.1:9092}"; }

check_kafka() {
    local hostport
    hostport=$(kafka_bootstrap)
    local host="${hostport%%:*}" port="${hostport##*:}"
    if ! port_open_host "$host" "$port"; then
        echo "No Kafka reachable at $hostport." >&2
        echo "Start a local broker first (single-node KRaft), e.g.:" >&2
        echo "  $KAFKA_HOME/bin/kafka-server-start.sh \$KAFKA_HOME/config/kraft/server.properties" >&2
        exit 1
    fi
    echo "Kafka detected at $hostport."
}

# /dev/tcp probe that accepts a host (the store/port helpers are 127.0.0.1-only).
port_open_host() {
    (exec 3<>"/dev/tcp/$1/$2") 2>/dev/null
}

cmd_kafka_producer() {
    ensure_built
    check_kafka
    local cp
    cp=$(build_classpath "$KAFKA_MODULE")
    echo "Running kafka-clients producer bootstrap=$(kafka_bootstrap) topic=${TOPIC:-kafka-demo} count=${COUNT:-10000} mode=${MODE:-async}"
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" \
        -Dtopic="${TOPIC:-kafka-demo}" \
        -Dcount="${COUNT:-10000}" \
        -DmsgSize="${MSG_SIZE:-128}" \
        -Dmode="${MODE:-async}" \
        -Dacks="${ACKS:-1}" \
        -Dcompression="${COMPRESSION:-none}" \
        "$KAFKA_PRODUCER_MAIN"
}

cmd_kafka_consumer() {
    ensure_built
    check_kafka
    local cp
    cp=$(build_classpath "$KAFKA_MODULE")
    echo "Running kafka-clients consumer bootstrap=$(kafka_bootstrap) topic=${TOPIC:-kafka-demo} group=${GROUP:-kafka-demo-group}"
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" \
        -Dtopic="${TOPIC:-kafka-demo}" \
        -Dgroup="${GROUP:-kafka-demo-group}" \
        -Dexpected="${EXPECTED:-0}" \
        -DmaxWaitSeconds="${MAX_WAIT:-30}" \
        "$KAFKA_CONSUMER_MAIN"
}

# One-shot kafka demo: produce a batch, then consume it back on a fresh group
# (auto.offset.reset=earliest replays the just-sent records), reading them all.
cmd_kafka() {
    ensure_built
    check_kafka
    local cp
    cp=$(build_classpath "$KAFKA_MODULE")
    local topic="${TOPIC:-kafka-demo}"
    local count="${COUNT:-5000}"
    local group="kafka-demo-$(date +%s)"
    echo "=== One-shot run (kafka) === topic=$topic count=$count group=$group"
    echo "[1/2] Producing $count records ..."
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" -Dtopic="$topic" -Dcount="$count" \
        -DmsgSize="${MSG_SIZE:-128}" -Dmode="${MODE:-async}" \
        "$KAFKA_PRODUCER_MAIN"
    echo "[2/2] Consuming $count records (fresh group, earliest) ..."
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" -Dtopic="$topic" -Dgroup="$group" \
        -Dexpected="$count" -DmaxWaitSeconds="${MAX_WAIT:-30}" \
        "$KAFKA_CONSUMER_MAIN"
    echo "=== Done ==="
}

# One-shot share group demo (KIP-932). The consumers start first on purpose: a
# brand-new share group initializes its share-partition state at the log end, so
# records produced before the group existed are never handed out. One partition
# is enough - unlike a classic group, every member still gets work - and with
# ACK=mixed the summary shows a released task delivered twice while a rejected
# one is skipped for good.
cmd_kafka_share() {
    ensure_built
    check_kafka
    local cp
    cp=$(build_classpath "$KAFKA_MODULE")
    local topic="${TOPIC:-kafka-share-demo}"
    local count="${COUNT:-20}"
    local group="kafka-share-$(date +%s)"
    local warmup="${SHARE_WARMUP:-10}"
    local idle_ms="${IDLE_MS:-4000}"
    echo "=== One-shot run (kafka-share) === topic=$topic count=$count group=$group"
    echo "[1/2] Starting ${SHARE_THREADS:-3} share consumers (ack=${ACK:-mixed}), waiting ${warmup}s for the group state ..."
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" -Dtopic="$topic" -Dgroup="$group" \
        -Dthreads="${SHARE_THREADS:-3}" -Dack="${ACK:-mixed}" -DidleMs="$idle_ms" \
        -DmaxWaitSeconds="${MAX_WAIT:-60}" \
        "$KAFKA_SHARE_CONSUMER_MAIN" &
    local consumer_pid=$!
    sleep "$warmup"
    echo "[2/2] Producing $count tasks into the running group ..."
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" -Dtopic="$topic" -Dcount="$count" \
        -DmsgSize="${MSG_SIZE:-32}" -Dmode="${MODE:-async}" \
        "$KAFKA_PRODUCER_MAIN"
    wait "$consumer_pid" || true
    echo "=== Done ==="
}

cmd_kafka_share_consumer() {
    ensure_built
    check_kafka
    local cp
    cp=$(build_classpath "$KAFKA_MODULE")
    echo "Running kafka-clients share consumer bootstrap=$(kafka_bootstrap) topic=${TOPIC:-kafka-share-demo} group=${GROUP:-kafka-share-group} threads=${SHARE_THREADS:-3} ack=${ACK:-mixed}"
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" \
        -Dtopic="${TOPIC:-kafka-share-demo}" \
        -Dgroup="${GROUP:-kafka-share-group}" \
        -Dthreads="${SHARE_THREADS:-3}" \
        -Dack="${ACK:-mixed}" \
        -DidleMs="${IDLE_MS:-0}" \
        -DmaxWaitSeconds="${MAX_WAIT:-15}" \
        "$KAFKA_SHARE_CONSUMER_MAIN"
}

# One-shot transaction demo: a read_committed consumer starts first, the
# producer commits one batch and aborts another, then a fresh group replays
# the topic at read_uncommitted so the aborted batch becomes visible.
cmd_kafka_tx() {
    ensure_built
    check_kafka
    local cp
    cp=$(build_classpath "$KAFKA_MODULE")
    local topic="${TOPIC:-kafka-tx-demo}"
    local count="${COUNT:-5}"
    local committed_group="kafka-tx-committed-$(date +%s)"
    local uncommitted_group="kafka-tx-uncommitted-$(date +%s)"
    local idle_ms="${IDLE_MS:-5000}"
    echo "=== One-shot run (kafka-tx) === topic=$topic count=$count"
    echo "[1/3] read_committed consumer waits for the committed batch ..."
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" -Dtopic="$topic" -Dgroup="$committed_group" \
        -Disolation=read_committed -DidleMs="$idle_ms" \
        -DmaxWaitSeconds="${MAX_WAIT:-30}" \
        "$KAFKA_TX_CONSUMER_MAIN" &
    local consumer_pid=$!
    sleep 2
    echo "[2/3] Sending one committed batch and one aborted batch ..."
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" -Dtopic="$topic" -Dcount="$count" \
        -Dcommit=true \
        "$KAFKA_TX_PRODUCER_MAIN"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" -Dtopic="$topic" -Dcount="$count" \
        -Dcommit=false \
        "$KAFKA_TX_PRODUCER_MAIN"
    wait "$consumer_pid" || true
    echo "[3/3] Replaying with read_uncommitted on a fresh group ..."
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" -Dtopic="$topic" -Dgroup="$uncommitted_group" \
        -Disolation=read_uncommitted -DidleMs="$idle_ms" \
        -DmaxWaitSeconds="${MAX_WAIT:-30}" \
        "$KAFKA_TX_CONSUMER_MAIN"
    echo "Expect $count records at read_committed and $((count * 2)) at read_uncommitted."
    echo "=== Done ==="
}

cmd_kafka_tx_producer() {
    ensure_built
    check_kafka
    local cp
    cp=$(build_classpath "$KAFKA_MODULE")
    local commit="${COMMIT:-true}"
    echo "Running kafka-clients transactional producer bootstrap=$(kafka_bootstrap) topic=${TOPIC:-kafka-tx-demo} count=${COUNT:-5} commit=$commit"
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" \
        -Dtopic="${TOPIC:-kafka-tx-demo}" \
        -Dcount="${COUNT:-5}" \
        -Dcommit="$commit" \
        "$KAFKA_TX_PRODUCER_MAIN"
}

cmd_kafka_tx_consumer() {
    ensure_built
    check_kafka
    local cp
    cp=$(build_classpath "$KAFKA_MODULE")
    local isolation="${ISOLATION:-read_committed}"
    echo "Running kafka-clients tx consumer bootstrap=$(kafka_bootstrap) topic=${TOPIC:-kafka-tx-demo} group=${GROUP:-kafka-tx-demo-group} isolation=$isolation"
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" \
        -Dtopic="${TOPIC:-kafka-tx-demo}" \
        -Dgroup="${GROUP:-kafka-tx-demo-group}" \
        -Disolation="$isolation" \
        -DidleMs="${IDLE_MS:-5000}" \
        -DmaxWaitSeconds="${MAX_WAIT:-30}" \
        "$KAFKA_TX_CONSUMER_MAIN"
}

cmd_bench_kafka() {
    ensure_built
    check_kafka
    local cp
    cp=$(build_classpath "$KAFKA_MODULE")
    echo "Running Benchmark [kafka-clients closed loop] bootstrap=$(kafka_bootstrap) topic=${TOPIC:-kafka-bench} partitions=${PARTITIONS:-8} producers=${PRODUCERS:-4} consumers=${CONSUMERS:-4} duration=${DURATION:-15}s msgSize=${MSG_SIZE:-128} acks=${ACKS:-1} compression=${COMPRESSION:-none}"
    echo "--------------------------------------------"
    java -cp "$cp:$KAFKA_MODULE/target/classes" \
        -Dbootstrap="$(kafka_bootstrap)" \
        -Dtopic="${TOPIC:-kafka-bench}" \
        -Dpartitions="${PARTITIONS:-8}" \
        -Dreplication="${REPLICATION:-1}" \
        -Dproducers="${PRODUCERS:-4}" \
        -Dconsumers="${CONSUMERS:-4}" \
        -Dduration="${DURATION:-15}" \
        -DmsgSize="${MSG_SIZE:-128}" \
        -Dacks="${ACKS:-1}" \
        -Dcompression="${COMPRESSION:-none}" \
        -DlingerMs="${LINGER_MS:-0}" \
        -DbatchSize="${BATCH_SIZE:-16384}" \
        "$KAFKA_BENCH_MAIN"
}

# Main entry point
case "${1:-}" in
    build)       cmd_build ;;
    injvm)       cmd_injvm ;;
    qos)         cmd_qos "${2:-}" ;;
    provider)    cmd_provider "${2:-}" ;;
    provider-bg) cmd_provider_bg "${2:-}" ;;
    consumer)    cmd_consumer ;;
    stop)          cmd_stop ;;
    run)           cmd_run "${2:-}" ;;
    nacos)         cmd_run_nacos "${2:-}" ;;
    netty)         cmd_run_netty "${2:-}" ;;
    sentinel)      cmd_sentinel "${2:-}" ;;
    http2)         cmd_run_http2 "${2:-}" ;;
    wire)          cmd_run_wire "${2:-}" ;;
    interop)       shift; cmd_wire_interop "$@" ;;
    adaptive)      cmd_run_adaptive "${2:-}" ;;
    harbor)        cmd_harbor "${2:-}" "${3:-}" ;;
    app)           cmd_app "${2:-}" ;;
    app2)          cmd_app2 "${2:-}" "${3:-}" ;;
    app3)          cmd_app3 "${2:-}" ;;
    harbor-standalone) shift; cmd_harbor_standalone "$@" ;;
    harbor-cluster)  cmd_harbor_cluster ;;
    harbor-provider) shift; cmd_harbor_provider "$@" ;;
    harborx)         shift; cmd_harborx "$@" ;;
    harborx-provider) shift; cmd_harborx_provider "$@" ;;
    raft)            cmd_raft ;;
    raftx)           shift; cmd_raftx "$@" ;;
    store)           cmd_store "${2:-}" ;;
    store-cluster)   cmd_store_cluster "${2:-}" ;;
    store-rebalance) CONSUMERS="${CONSUMERS:-2}" cmd_store_cluster "${2:-}" ;;
    bench-store) cmd_bench_store ;;
    bench-store-rpc) cmd_bench_store_rpc ;;
    kafka)         cmd_kafka ;;
    kafka-producer) cmd_kafka_producer ;;
    kafka-consumer) cmd_kafka_consumer ;;
    kafka-share)   cmd_kafka_share ;;
    kafka-share-consumer) cmd_kafka_share_consumer ;;
    kafka-tx)      cmd_kafka_tx ;;
    kafka-tx-producer) cmd_kafka_tx_producer ;;
    kafka-tx-consumer) cmd_kafka_tx_consumer ;;
    bench-kafka)   cmd_bench_kafka ;;
    bench-injvm) cmd_bench_injvm ;;
    bench-jaws)  cmd_bench_jaws ;;
    bench-wire)  cmd_bench_wire ;;
    bench-grpc)  cmd_bench_grpc ;;
    bench-dubbo) cmd_bench_dubbo ;;
    bench-triple) cmd_bench_triple ;;
    -h|--help|help|"") usage ;;
    *)
        echo "Unknown command: $1"
        usage
        exit 1
        ;;
esac
