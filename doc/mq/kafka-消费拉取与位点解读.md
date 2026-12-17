# Kafka 消费拉取与位点解读

> 主题边界：本文讲 Kafka 消费侧的**取数路径与位点语义**——poll 的拉取链路、broker 端 DelayedFetch 长轮询、客户端 position 与提交到 `__consumer_offsets` 的位点、失败重放与读隔离；每节对照 RocketMQ 的 broker 端挂起、broker 位点表、消息级 ack 与重试队列。Kafka 侧按本地 trunk（4.5.0-SNAPSHOT）核实，引用以类名与方法名为主；RocketMQ 侧细节回链[消费链路精读](rocketmq-消费链路精读.md)（下称消费篇）、[挂起请求唤醒链路](rocketmq-挂起请求唤醒链路.md)（下称挂起篇）。存储可见性见[存储与索引解读](kafka-存储与索引解读.md)（下称存储篇），选型口径见[Kafka 与 RocketMQ 选型对比](kafka与rocketmq选型对比.md)（下称选型篇）；分配算法（谁消费哪个分区）见[消费者 Rebalance](kafka-消费者rebalance精读.md)（下称 rebalance 篇），不在本文重复。

一句话先立：**Kafka 的消费是"客户端自己记读到哪、自己决定何时提交"，broker 只负责按 offset 给数据；RocketMQ 的消费是"broker 记位点、逐条 ack、失败由 broker 重投"。** 取数都靠长轮询，但位点的权威与失败处理的归属完全相反。

## 1. 取数链路：poll 一次，走完四步

`KafkaConsumer.poll` 的取数主干：

1. **元数据与分配**：必要时刷新元数据、跑组协调（心跳在后台线程，KIP-62 之后 `poll` 不再承担心跳）。
2. **发 fetch**：`Fetcher.sendFetches` 按 leader 聚合请求——同一个 broker 上多个分区的拉取拼成一个 `FetchRequest`，并用 **FetchSession**（KIP-227）做增量拉取：只传与上次相比变化的分区。
3. **broker 端等待**：数据不足 `fetch.min.bytes`（默认 1）时，`ReplicaManager` 把请求交给 `DelayedFetch` 挂进 purgatory，最多等 `fetch.max.wait.ms`（默认 500）；新数据 append、HW 推进或超时都会触发完成。
4. **客户端解析**：`CompletedFetch` 解析响应，`Fetcher.fetchRecords` 按 `max.poll.records`（默认 500）限流返回给应用。

拉取相关的限额：

| 配置                        | 默认   | 作用                                                    |
|-----------------------------|--------|---------------------------------------------------------|
| `fetch.min.bytes`           | 1      | broker 攒够多少字节才回包                               |
| `fetch.max.wait.ms`         | 500    | 攒不够时最多等多久                                      |
| `fetch.max.bytes`           | 50 MiB | 单次 fetch 响应总上限                                   |
| `max.partition.fetch.bytes` | 1 MiB  | 单分区响应上限（首条超限的批仍会返回，`minOneMessage`） |
| `max.poll.records`          | 500    | 单次 poll 返回给应用的最大条数                          |
| `max.poll.interval.ms`      | 5 分钟 | 两次 poll 的最大间隔，超时被踢出组（rebalance 篇 §1）   |

这里的长轮询在 **broker 端**：请求挂在 `DelayedFetch`，不占客户端线程；客户端 `poll` 是同步阻塞在 `NetworkClient.poll` 上等响应。

对照 RocketMQ（挂起篇 ①/②）：push 消费同样是"客户端拉 + broker 挂起"，但挂起对象是 `PullRequestHoldService` 里的 `PullRequest`（上限 15 秒），由 **reput 派发事件**（CQ 建好）即时唤醒 + 5 秒扫描兜底；一次 `pullBatchSize` 默认 32 条。Kafka 的唤醒条件是"数据量达到 `fetch.min.bytes` 或超时/HW 推进"，RocketMQ 的唤醒条件是"CQ 索引就绪事件"——后者把"消息可见"与"索引可见"绑定在一起（存储篇 §2）。

## 2. 位点：客户端 position，提交到压缩 topic

Kafka 的位点分两层：

- **position**：客户端内存里"下一条要读的 offset"，随 fetch 前进；消费失败只能 `seek` 回去重读——**broker 不记"谁读到哪"，也不负责重投**。
- **committed offset**：应用（或自动提交）周期性把 position 提交给 **group coordinator**；coordinator 把 `(group, topic, partition) → offset` 写到内部 compacted topic `__consumer_offsets`（`Topic.GROUP_METADATA_TOPIC_NAME`）。每个 key 只保留最新一条，所以位点存储本身也是一条日志。

默认行为：

| 配置                      | 默认             | 含义                     |
|---------------------------|------------------|--------------------------|
| `enable.auto.commit`      | true             | 后台按周期自动提交       |
| `auto.commit.interval.ms` | 5000             | 自动提交周期             |
| `auto.offset.reset`       | latest           | 无位点或位点越界时的起点 |
| `isolation.level`         | read_uncommitted | 是否只读已提交事务       |

提交是**分区级批量 offset**，不是消息级 ack：一批处理到一半失败，要么整批重放（不提交），要么自己 seek 到失败位置。启动或 rebalance 后，客户端用 `OffsetFetch` 从 coordinator 取回 committed offset，没有才按 `auto.offset.reset` 决定起点。

对照 RocketMQ（消费篇 §5）：

- 位点账本在 **broker 端**（`ConsumerOffsetManager` 的 offsetTable），客户端每 5 秒 `persistAll` 把在手的队列位点**oneway** 提交给 master，broker 再按自己的节拍落盘——双 5 秒串联意味着崩溃后最多回退约 10 秒的已消费量。
- 消费结果是**消息级 ack**：listener 返回 `CONSUME_SUCCESS` 才推进位点；失败返回 `RECONSUME_LATER`，broker 把消息投进 `%RETRY%group` 重试队列（延迟递增），超过次数进 `%DLQ%group` 死信队列。
- 因此 RocketMQ 的"至少一次"是 broker 契约的一部分；Kafka 的"至少一次"取决于应用**先处理、后提交**的时序，broker 不兜底。

## 3. 失败处理：seek 重放 vs 服务端重投

Kafka 侧没有"消费失败"这个协议概念，只有位点：

- 处理失败：不提交位点，`seek` 回失败位置（或重启/重平衡后从 committed offset 重放）；也可以 `pause` 分区、把消息转投自建的重试 topic/DLQ——**重试与死信全是应用层的责任**。
- 位点提交早于处理完成：进程崩溃后已提交位点之后的消息不再投递，直接丢——这就是 `enable.auto.commit=true` 的经典丢消息窗口（选型篇 §5.4）。
- 单条失败阻塞整个分区：Kafka 的并行单位是分区，一条卡住会拖住该分区后续所有消息；要绕过只能跳过或转投。

RocketMQ 侧失败是协议内的一等公民：消息级 ack + `sendMessageBack` + 重试队列 + 死信队列，单条失败不阻塞同队列其他消息（并发消费模式下前缀 ack 之前的消息算成功，之后的重投，消费篇 §4.4）。这是"业务消息中间件"与"提交日志"在消费侧的投影：**Kafka 把重试留给应用，RocketMQ 把重试做进 broker。**

## 4. 读隔离：`read_committed` 与 LSO

- `read_uncommitted`（默认）：能读到事务未提交的消息。
- `read_committed`：只读到 **LSO（last stable offset）** 之前的消息，且过滤掉已 abort 的事务批；LSO 之前的未决事务会卡住读进度（消费延迟与事务时长直接相关）。

RocketMQ 的事务消息走另一条路：半消息 + 回查，只有 commit 的消息才会进 ConsumeQueue 被消费，没有"读到未提交消息"的隔离级别概念。两者事务实现的差异（Kafka 事务批 + LSO vs RocketMQ 半消息 + 回查）属于发送侧，本文不展开。

## 5. 与 RocketMQ 消费链路的逐维对照

| 维度         | Kafka                                                                          | RocketMQ                                                                  |
|--------------|--------------------------------------------------------------------------------|---------------------------------------------------------------------------|
| 取数模型     | 客户端拉 + broker DelayedFetch 长轮询（`fetch.min.bytes`/`fetch.max.wait.ms`） | 客户端拉 + broker 挂起（`PullRequestHoldService`，上限 15s，5s 扫描兜底） |
| 唤醒条件     | 数据量达标、HW 推进或超时                                                      | reput 把 CQ 建好后的到达事件                                              |
| 单批条数     | `max.poll.records=500`（响应上限另受字节数约束）                               | `pullBatchSize=32`，消费批默认 1 条                                       |
| 位点权威     | 客户端 position，提交到 `__consumer_offsets`                                   | broker 端 offsetTable，客户端 5s oneway 上报 + broker 落盘                |
| 失败语义     | 无协议级 ack，seek 重放或应用自建重试/DLQ                                      | 消息级 ack，失败进 `%RETRY%`，超限进 `%DLQ%`                              |
| 单条失败影响 | 阻塞该分区后续消息                                                             | 并发消费不阻塞其他消息                                                    |
| 位点丢失窗口 | 自动提交先于处理完成即丢                                                       | 双 5s 节拍，崩溃最多回退约 10 秒已消费量                                  |
| 读隔离       | `read_uncommitted` 默认，`read_committed` 读到 LSO                             | 无隔离级别概念，commit 后才可见                                           |
| 并行单位     | 分区（组内一个分区一个消费者）                                                 | 队列（顺序消费加队列锁）                                                  |

三条最值得记的差异：

**其一，位点的"家"不同。** Kafka 的位点先是客户端内存状态，再异步落到压缩 topic；RocketMQ 的位点从诞生起就在 broker，客户端只是上报。前者让 broker 完全无状态地服务消费（任意 broker 都能按 offset 给数据），后者让 broker 能精确重投失败消息。

**其二，失败处理的归属不同。** Kafka 的重试是应用的事——不提交、seek、自建 DLQ；RocketMQ 的重试是 broker 的事——ack 语义、重试队列、死信队列全在服务端。这直接决定了两边的"至少一次"谁兜底：Kafka 靠应用时序，RocketMQ 靠服务端契约。

**其三，长轮询的触发源不同。** Kafka 的 `DelayedFetch` 等的是"数据量/超时"，RocketMQ 的挂起等的是"索引就绪事件"；前者与存储解耦，后者与 reput 派发强绑定。这也解释了为什么 RocketMQ 的消费可见性要等 CQ 建出来，而 Kafka 的消费可见性在 append + HW 之后即成立。

## 6. 验收问题（读完必须能答）

1. Kafka 的 fetch 长轮询发生在哪一端？由什么触发完成？（broker 端 `DelayedFetch`；数据量达标、HW 推进或 `fetch.max.wait.ms` 超时）
2. `fetch.min.bytes`、`fetch.max.wait.ms`、`max.poll.records` 的默认值？（1、500ms、500）
3. Kafka 的 position 与 committed offset 分别存在哪？谁维护？（客户端内存；group coordinator 写入 `__consumer_offsets`）
4. `enable.auto.commit` 默认是什么？为什么它可能丢消息？（true；先提交后处理完成之间崩溃）
5. Kafka 消费失败后有哪些处理手段？broker 会重投吗？（seek 重放、不提交、pause、自建重试/DLQ；不会）
6. `read_committed` 读到哪里为止？未决事务如何影响消费？（LSO；卡住 LSO 之后的读进度）
7. RocketMQ 的位点为什么崩溃后最多回退约 10 秒？（客户端 5s 上报 + broker 5s 落盘两段节拍）
8. RocketMQ 的失败重投链路是什么？（`CONSUME_SUCCESS` 推进位点；失败 `sendMessageBack` 进 `%RETRY%`，超限进 `%DLQ%`）
9. 两边长轮询的触发源有何本质不同？（数据量/超时 vs CQ 索引就绪事件）
