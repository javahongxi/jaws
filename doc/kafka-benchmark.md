# Kafka 官方客户端吞吐压测

`kafka-benchmark.md` 是用**官方 kafka-clients 4.4.0**（`jaws-sample-kafka` 模块）打本地 Kafka 的吞吐口径事实源。与 [benchmark.md](benchmark.md)（jaws 自研 RPC 端到端 QPS ~14 万）和 [store-benchmark.md](store-benchmark.md)（jaws-store 内核 ~1.9M msg/s）并列——本文测的是"官方客户端 + 官方 broker"这条参照线，工具 [KafkaBenchmark](../jaws-samples/jaws-sample-kafka/src/main/java/org/hongxi/jaws/sample/kafka/KafkaBenchmark.java)，一键入口 `run-sample.sh bench-kafka`。

**先给结论**（单轮初测，未复测，按 [benchmark.md](benchmark.md) 纪律单点差不归因）：

| 指标 | 读数 | 口径 |
|------|------|------|
| 生产吞吐 | **≈1.40M rec/s** | 4 producer 线程 × 各持独立 `KafkaProducer`，15s 自由跑 |
| 消费吞吐 | **≈1.36M rec/s** | 同组 4 consumer 并发排空 |
| 单条落盘 | **≈150B**（msgSize 128 + key + v2 记录头） | RF=1，无副本放大 |
| 磁盘增量 | **60MB → ≈3.1GB**（/tmp/kraft-logs-{1,2,3}） | 约 2100 万条 / 15s ≈ 207MB/s |

两个必须先声明的口径坑（详见 §5），否则读数会被读错：① `consumed` 比 `produced` 多约 6.8%，是压测进程**从不提交位点 + earliest 再均衡重读**造成的重复计数假象，不是 Kafka 少读/多投，故 `RESULT: OK` 只保证"没少消费"不保证"没重复"；② `send latency avg 442ms` 是自由跑背压下的排队延迟，不是典型/SLA 延迟。

## 1. 集群：kafka.sh 三节点 KRaft

本地集群由根目录的 [kafka.sh](../kafka.sh) 管理（三节点 combined `broker,controller`，controller quorum = node 1/2/3）：

| 节点 | PLAINTEXT（客户端） | CONTROLLER | log.dirs |
|------|--------------------|------------|----------|
| Broker 1 | `localhost:9092` | 9093 | `/tmp/kraft-logs-1` |
| Broker 2 | `localhost:9094` | 9095 | `/tmp/kraft-logs-2` |
| Broker 3 | `localhost:9096` | 9097 | `/tmp/kraft-logs-3` |

```bash
# 起集群（找/解压 Kafka → 生成三份配置 → 格式化 → 启动 → 轮询到 3/3 就绪）
bash kafka.sh start

# 查看状态 / 列出 topic / 清理重来
bash kafka.sh status
bash kafka.sh topics -d            # -d 显示每个 topic 的分区/副本分布
bash kafka.sh clean                # 停止并删 /tmp/kraft-logs-{1,2,3}，下次 start 重格式化

# 停止
bash kafka.sh stop
```

配置要点（`create_configs`）：`process.roles=broker,controller`、`controller.quorum.voters` 指向 9093/9095/9097、`auto.create.topics.enable=true`。Kafka 版本 4.4.0（`kafka_2.13-4.4.0`）。

> 启动方式注意：`kafka.sh start` 内部用 `kafka-server-start.sh -daemon` 起后台进程。若在受进程组回收约束的受限 shell（某些 CI/沙箱终端）里跑，daemon JVM 会随该次调用结束被回收——此时改为在持久会话里逐个前台起 `kafka-server-start.sh config/server-N.properties` 更稳。普通终端里 `bash kafka.sh start` 无此问题。

## 2. 压测命令：run-sample.sh bench-kafka

前置：本地 Kafka 已在 `127.0.0.1:9092` 就绪（否则脚本 `check_kafka` 直接报错退出）。`ensure_built` 会先 `mvn install -DskipTests` 保证 `jaws-sample-kafka` 已编译。

```bash
# 默认：topic=kafka-bench, partitions=8, replication=1, producers=4, consumers=4,
#       duration=15s, msgSize=128, acks=1, compression=none, resetTopic=true（每次删重建）
./run-sample.sh bench-kafka

# 抬并发与分区，开压缩，跑更久
PARTITIONS=12 PRODUCERS=8 CONSUMERS=8 DURATION=30 COMPRESSION=lz4 ./run-sample.sh bench-kafka

# 三副本全同步（利用三节点，测副本放大下的墙）
REPLICATION=3 ACKS=all PARTITIONS=9 ./run-sample.sh bench-kafka

# 指到别的 broker / 换 topic
BOOTSTRAP=localhost:9094 TOPIC=my-bench ./run-sample.sh bench-kafka
```

环境变量旋钮（与 [README](../README.md) 命令段一致）：`BOOTSTRAP / TOPIC / PARTITIONS / REPLICATION / PRODUCERS / CONSUMERS / DURATION / MSG_SIZE / ACKS / COMPRESSION`。另有 `kafka` / `kafka-producer` / `kafka-consumer` 三个轻量演示命令（非压测）。

**方法**：`KafkaBenchmark` 先用 AdminClient 删重建 topic（`resetTopic=true`），起 `consumers` 个 poll 线程 + `producers` 个 send 线程**并发**跑 `duration` 秒，随后停生产、排空、比对。生产侧**自由跑（开环、不限速）**，读数是这套 broker + 客户端配置能推的上限；`send()` 调用到 ack 回调的耗时记为发送延迟，批处理与 `acks` 都在该数字内。

## 3. 环境与负载形状

- 机器：macOS arm64 / Temurin JDK 21 / 内置 NVMe；
- 拓扑：单节点三 broker 同机（combined 模式），controller quorum 与数据面共享这台机器；
- 负载：topic `kafka-bench` 8 分区、RF=1，消息体 128B、key 取 1024 键空间轮转，`acks=1`、`compression=none`、`lingerMs=0`、`batchSize=16384`；
- 客户端并发：4 producer（每个独占一个 `KafkaProducer` → 各自持有到 broker 的连接）+ 4 consumer（同组，`auto.offset.reset=earliest`）。

> 与 jaws-store 压测的关键差异：这里 `producers` 是**真连接维度**——每个线程独立 `KafkaProducer`，加线程即加 socket 与写线程；不像 [store-benchmark.md §13](store-benchmark.md) 里"客户端按 host:port 共享连接、加线程不加连接"。故两组吞吐读数不可直接横比。

## 4. 结果（默认配置单轮）

```
produced=20,978,806 (offer-failed=0) | produce 1,398,514 rec/s
consumed=22,400,883                   | consume   1,363,133 rec/s
send latency avg 442388us  max 2206.7ms | backlog at drain-end=0
RESULT: OK (no loss, no leftover backlog)
```

磁盘（消息日志，压测前后 `du -sh /tmp/kraft-logs-*`）：

| | Broker 1 | Broker 2 | Broker 3 | 合计 |
|---|---|---|---|---|
| 压测前 | 20M | 20M | 20M | ~60M |
| 压测后 | 798M | 1.1G | 1.2G | ~3.1G |

- 生产 **≈1.40M rec/s**，消费 **≈1.36M rec/s**（同一 15s 窗口），15s 灌约 2100 万条；
- 落盘 ≈3.0GB / 21M 条 ≈ **152B/条**（128B value + key + v2 记录头与批量开销摊薄，`compression=none`），RF=1 故无副本翻倍；写盘速率 ≈**207MB/s**；
- 8 分区 leader 经 `kafka-topics --describe` 确认分布在 node 1/2/3（每分区单副本）。

## 5. 口径与已知偏差（读数前必读）

1. **`consumed > produced`（多约 6.8%）是重复计数，不是丢/多投**。`KafkaBenchmark` 的 consumer `enable.auto.commit=false` 且**全程不 `commitSync`**，配 `auto.offset.reset=earliest`：运行中一旦发组内再均衡，接管分区的消费者无已提交位点可续、从 earliest 重读 → 已计记录被重复累加进 `consumed`。因此末尾 `backlog=produced-consumed` 取 `max(0,·)` 恒为 0，`RESULT: OK` **仅**说明没少消费，不担保没重复。严格对账需给 consumer 周期性提交或改 distinct 计数并让判定卡 `consumed==produced`。

2. **发送延迟 avg 442ms 是自由跑背压值，不是 SLA**。不限速下 4 个 producer 猛灌，`linger=0` 攒批 + `acks=1` 往返，记录在 producer buffer 里排到接近 `max.block.ms` 才发出、回调才计时，故 avg/max 被排空尾窗拉长（max 2.2s 出现在停产后 flush 阶段）。要量典型延迟应改闭环限速（对标 store-benchmark 的开环阶梯）另行设计。

3. **单轮、单窗口**。本文只跑了一次默认配置，未复测，按 [benchmark.md](benchmark.md) 纪律不据此归因跨配置差异，也不称"极限"；给出的是"这台机器 + 这套默认参数下的一次开环读数"。多轮均值/极差、以及 `REPLICATION=3 ACKS=all` 对照待补。

## 6. 待补对照

- 多轮复测取均值与极差；
- `REPLICATION=3 ACKS=all`（三副本全同步）对照 RF=1，量化副本放大对写墙与落盘的影响；
- `COMPRESSION=lz4/zstd` 对照 `none`，看压缩对吞吐/磁盘增量的净收益；
- 闭环限速口径重测发送延迟分布（P50/P99/P99.9）。
