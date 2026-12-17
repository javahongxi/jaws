# Kafka 发送链路解读

> 主题边界：本文讲 Kafka 的**生产侧发送链路**——元数据与分区选择、RecordAccumulator 攒批、Sender 单线程发送、幂等与重试，以及 broker 侧 append 如何回应 ack；每节对照 RocketMQ 的发送链路（NameServer 路由、换队列重试、CommitLog 落盘）。Kafka 侧按本地 trunk（4.5.0-SNAPSHOT）核实，引用以类名与方法名为主；RocketMQ 侧细节回链[发送链路精读](rocketmq-发送链路精读.md)（下称发送篇）。落盘与索引见[存储与索引解读](kafka-存储与索引解读.md)（下称存储篇），ack 的副本语义见[副本与提交语义解读](kafka-副本与提交语义解读.md)（下称副本篇）。

一句话先立：**Kafka 的生产者是"内存里按分区攒批 + 单线程集中发送"，RocketMQ 的生产者是"调用线程直接发 + 失败换队列重试"。** 前者把网络 I/O 与业务线程解耦，后者把容错决策留在调用线程里。

## 1. 客户端三段式：算分区 → 进队列 → 等回执

`KafkaProducer.send` 的主干（`doSend`）：

1. **拦截器与序列化**：`ProducerInterceptor` 链处理后，key/value 序列化成 byte[]。
2. **选分区**（`KafkaProducer.partition`）：
   - 显式指定 `partition` 直接用；
   - 配了 `partitioner.class` 插件走插件；
   - 有 key 且未 `partitioner.ignore.keys`：`BuiltInPartitioner.partitionForKey` = `murmur2(key) % numPartitions`；
   - 无 key：返回 `UNKNOWN_PARTITION`，由 `BuiltInPartitioner` **粘性选一个分区**，攒够 `batch.size` 字节后再换下一个（KIP-480 起粘性分区已取代纯轮询）。
3. **元数据**：`waitOnMetadata` 阻塞到拿到该 topic 的分区与 leader；`metadata.max.age.ms` 默认 5 分钟强制刷新，`max.block.ms` 默认 60 秒是这条路径的总预算。
4. **进攒批队列**：`RecordAccumulator.append` 把记录放进该 `TopicPartition` 对应的 `Deque<ProducerBatch>`；`batch.size` 默认 16 KiB，`buffer.memory` 默认 32 MiB（`BufferPool` 复用，避免频繁分配）。
5. **唤醒 Sender**：`sender.wakeup()`，业务线程立刻返回一个 `Future<RecordMetadata>`。

关键点：**业务线程只把记录放进内存队列，不做网络 I/O**。这与 RocketMQ 的同步发送（调用线程阻塞到 `PUT_OK`）是两种线程模型。

## 2. Sender：单线程集中发送

`Sender.run()` 是 Kafka 生产者的 I/O 引擎，一个客户端一条线程：

- **drain**：从 `RecordAccumulator` 取出"可发"的批——批满、`linger.ms`（默认 5）到期、或内存压力触发；`linger.ms` 就是"为了让批更大，最多再等几毫秒"。
- **按 leader 聚合**：同一个 broker 上的多个 partition 的批拼成一个 `ProduceRequest`，一个 broker 一条连接、多路复用。
- **在途上限**：`max.in.flight.requests.per.connection` 默认 5，一个连接上最多 5 个未回执请求。
- **超时预算**：`request.timeout.ms` 默认 30 秒管单次请求；`delivery.timeout.ms` 默认 120 秒管"从 send 到最终成功/失败"的总时长；`retry.backoff.ms` 默认 100 毫秒。
- **重试**：`retries` 默认 `Integer.MAX_VALUE`，但受 `delivery.timeout.ms` 约束；重试**不换分区**，只是刷新元数据后重新发给该分区的新 leader。

批的压缩在客户端完成（`compression.type` 默认 `none`，可选 gzip/snappy/lz4/zstd），broker 默认原样存压缩批（`compression.type=producer`），消费端解压——压缩比与 CPU 的权衡发生在**批**这一级，不是单条消息。

## 3. 幂等：默认开启的"不重不漏"地基

`enable.idempotence` 默认 `true`（3.0 起）：

- 每个 producer 从 broker 申请一个 PID，每个分区维护 `(PID, epoch, sequence)`；
- broker 侧 `ProducerStateManager` 校验 sequence：重复批返回原 offset（不重复落盘），跳号抛 `OutOfOrderSequenceException`；
- 因此 `max.in.flight` 必须 ≤ 5（`MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION_FOR_IDEMPOTENCE = RecordBatch.NUM_BATCHES_RETAINED_PER_PRODUCER`），否则 broker 只保留最近 5 个批的幂等状态，更早的重试可能被当成新批；
- 幂等是"单分区单会话内不重不漏"，跨分区/跨会话的 exactly-once 要上事务（`transactional.id`）。

对照 RocketMQ：**没有内建幂等**。重试可能造成重复消息，去重责任在业务（唯一 key + 消费侧幂等表）。RocketMQ 的"顺序"靠队列锁与 selector 契约，Kafka 的顺序靠"分区内单 leader 追加 + 幂等序号 + 在途上限"三件套。

## 4. broker 侧：append 与 ack 的汇合点

`KafkaApis.handleProduceRequest` → `ReplicaManager.appendRecords` → `Partition.appendRecordsToLeader`：

1. 检查 ISR 是否满足 `min.insync.replicas`（仅 `acks=all`，副本篇 §2）；
2. `UnifiedLog.appendAsLeader` 分配 offset、写 segment 与稀疏索引（存储篇 §2）；
3. `acks` 决定何时回包：
   - `0`：不等，直接回；
   - `1`：leader 本地 append 完成即回；
   - `all`：`DelayedProduce` 等 HW 越过本条消息的 requiredOffset。

一个 `ProduceRequest` 里多个 partition 的批**各自独立成功/失败**，响应按 partition 返回错误码（如 `NOT_LEADER_OR_FOLLOWER`、`NOT_ENOUGH_REPLICAS`、`MESSAGE_TOO_LARGE`），客户端按分区重试或抛错。

对照 RocketMQ 的 broker 侧（发送篇 §3/§4）：`SendMessageProcessor` → `CommitLog.asyncPutMessage`（全局锁内 append）→ 刷盘/复制 fork-join → 回 `PUT_OK`；消费可见性还要等 `ReputMessageService` 把 CQ 建出来。Kafka 的响应点只有"本地 append"或"HW 推进"两个，没有第二段派生索引的等待。

## 5. 与 RocketMQ 发送链路的逐维对照

| 维度        | Kafka                                                           | RocketMQ                                                                          |
|-------------|-----------------------------------------------------------------|-----------------------------------------------------------------------------------|
| 路由来源    | 客户端元数据缓存（`metadata.max.age.ms=5min`），自己算 leader   | NameServer 拉 `topicRouteData`，默认 30 秒刷新                                    |
| 选队列/分区 | 有 key 哈希，无 key 粘性；不感知 broker 延迟                    | `MQFaultStrategy` 结合随机与延迟规避，可自定义 selector                           |
| 重试落点    | **同分区**重试（刷新元数据找新 leader）                         | **换队列/换 broker** 重试（默认 2 次）                                            |
| 攒批        | 客户端按 partition 攒批（`batch.size` + `linger.ms`），批级压缩 | 默认逐条发送；`send(Collection)` 由调用方组批并按 4 MB 切分，5.x 自动攒批默认关闭 |
| 线程模型    | 业务线程入队即返回，Sender 单线程发 I/O                         | 同步发送调用线程阻塞等 ack；异步发送回调用 remoting 线程                          |
| 幂等        | 内建，默认开启（PID + sequence）                                | 无内建，业务去重                                                                  |
| ack 判据    | `acks` × ISR（`all` 等 HW）                                     | 刷盘模式 × brokerRole（等 fsync / 等 slave 票）                                   |
| 连接        | 每 broker 一条连接，多路复用 + 在途上限 5                       | 每 broker 一条连接，remoting 线程池处理回包                                       |
| 失败语义    | 分区级错误码，按分区重试                                        | 整个 send 调用失败后换队列重试，可能重复                                          |

最值得记的三条差异：

**其一，Kafka 的重试是"认分区"的，RocketMQ 的重试是"认 topic"的。** Kafka 的分区 leader 是唯一写入口，重试只能等新 leader 选出来；RocketMQ 的队列只是逻辑分片，换一个队列写不破坏语义（除非顺序消息），所以客户端可以立刻换 broker 重试。代价是 RocketMQ 需要业务容忍重复，Kafka 用幂等 producer 把重复挡在 broker 侧。

**其二，Kafka 把"攒批"内建到协议层，RocketMQ 把"批量"留给调用方。** Kafka 的 `linger.ms=5` 与 `batch.size=16KiB` 是默认行为，配合批级压缩，数据管道的吞吐红利开箱即得；RocketMQ 的 `send(Collection)` 需要调用方自己攒，且 broker 逐条存（无批级压缩），这是"业务消息"定位下的取舍——低延迟优先，不为几毫秒的攒批牺牲单条可见性。

**其三，Kafka 的发送线程是单线程，RocketMQ 的发送是调用线程直接干。** Kafka 用一条 Sender 线程 + 内存队列把业务线程与网络 I/O 解耦，天然支持"业务线程继续生产、网络慢时队列堆积"；RocketMQ 的同步发送在调用线程里完成路由、编码、等回包，简单直接，但业务线程数就是并发发送数（异步模式才解耦）。

## 6. 验收问题（读完必须能答）

1. Kafka 生产者选分区的规则有哪几条？无 key 时的粘性分区什么时候换分区？（显式/插件/key 哈希/粘性；攒够 `batch.size` 字节后换）
2. 业务线程调用 `send` 之后做了什么、没做什么？（入 `RecordAccumulator` 队列后返回 Future；不做网络 I/O）
3. `batch.size`、`linger.ms`、`buffer.memory`、`max.in.flight` 的默认值？（16 KiB、5ms、32 MiB、5）
4. `acks=all` 在 broker 侧等什么？由谁唤醒？（HW 越过 requiredOffset；`DelayedProduce` 由 follower fetch 推进 HW 后完成）
5. 幂等 producer 靠什么去重？为什么 `max.in.flight` 必须 ≤ 5？（PID + epoch + 每分区 sequence；broker 只保留最近 5 个批的幂等状态）
6. Kafka 重试为什么不能换分区？RocketMQ 为什么可以换队列？（分区 leader 是唯一写入口；队列只是逻辑分片）
7. 两边攒批与压缩的落点有何不同？（Kafka 客户端按 partition 攒批 + 批级压缩；RocketMQ 调用方组批、broker 逐条存）
8. Kafka 的发送线程模型与 RocketMQ 同步发送的本质区别？（单 Sender 线程 + 内存队列 vs 调用线程阻塞等 ack）
9. 一个 ProduceRequest 里多个分区失败时，客户端如何处理？（按 partition 错误码独立重试或抛错）
