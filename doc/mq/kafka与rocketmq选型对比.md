# Kafka 与 RocketMQ 选型对比

> 主题边界：本文是**选型决策篇**——回答"什么场景用 Kafka、什么场景用 RocketMQ"，每个结论都回链到已核实的机制依据，不重复论证机制本身。集群组织、复制与故障切换、路由容错、扩容语义见[rocketmq-集群与Kafka集群的区别](rocketmq-集群与Kafka集群的区别.md)（下称集群篇）；RocketMQ 高吞吐成因见[rocketmq-高性能高吞吐成因分析](rocketmq-高性能高吞吐成因分析.md)（下称成因篇）；RocketMQ 刷盘与复制见[rocketmq-刷盘与复制精读](rocketmq-刷盘与复制精读.md)（下称刷盘篇）；Kafka 侧内部机制见四篇解读：[存储与索引](kafka-存储与索引解读.md)（下称存储篇）、[副本与提交语义](kafka-副本与提交语义解读.md)（下称副本篇）、[发送链路](kafka-发送链路解读.md)（下称发送篇）、[消费拉取与位点](kafka-消费拉取与位点解读.md)（下称消费篇）；分配算法见[消费者 Rebalance](kafka-消费者rebalance精读.md)。
> 口径：RocketMQ 侧结论按本地 5.5 源码核实（详见各姊妹篇随文行号）；Kafka 侧为 KRaft 时代的机制级描述。

---

## 0. 一句话结论

**Kafka 是分布式提交日志（log as product，为流处理而生），RocketMQ 是业务消息中间件（消息语义丰富，为电商交易而生）。** 选型先问一句："我的负载是**数据流**还是**业务消息**？"——答案基本就定了：

- 数据流（日志、埋点、CDC、事件源、喂 Flink/数仓）→ Kafka；
- 业务消息（订单、交易解耦、要事务/延时/重试/过滤/轨迹）→ RocketMQ。

机制层的分野在集群篇/成因篇已讲透，本文只做"机制 → 场景"的投影。

## 1. 基因差异：一张表看懂两者为何长成这样

| 维度 | Kafka | RocketMQ | 机制出处 |
|---|---|---|---|
| 物理日志 | 每分区独立 segment 日志 | 全 broker 一条 CommitLog，所有 topic 混写 | 集群篇 §2 |
| topic/分区很多时 | 分区日志多路并发写，退化为随机写 | 仍是一条顺序写（**高 topic 数优势来源**） | 集群篇 §2、成因篇 §1.1 |
| 复制粒度 | 分区级 ISR，自动选主、秒级切换 | broker 组级整条 CommitLog，传统主从**不自动选主** | 集群篇 §3 |
| 持久性口径 | `acks` × `min.insync.replicas` **按 topic 滑动** | SYNC/ASYNC_FLUSH + SYNC/ASYNC_MASTER **按部署定死** | 集群篇 §3.1、副本篇 §2 |
| 分片变更 | 分区只增不减，增分区破坏 key 路由 | 各 broker 独立改队列数，队列是轻量索引 | 集群篇 §2、§4.1 |
| 扩容搬数据 | 要显式 partition reassignment 物理搬迁 | 不搬，新队列接新写入 | 集群篇 §5 |
| 位点模型 | 位点即压缩 topic（`__consumer_offsets`），一切皆日志 | broker 端 `ConsumerOffsetStore`（内存 map + 快照） | 消费篇 §2 |
| 消息级语义 | 分区内有序（天然属性，无显式 API） | 事务/延时/重试队列/死信/tag·SQL92 过滤（服务端契约） | 本文 §3 |
| 元数据节点 | CP：Raft 复制日志 | AP：NameServer 无状态登记处，几千行 | 集群篇 §1 |

一句话：**Kafka 把复杂度押在"日志 + 分区副本自治"上，RocketMQ 把复杂度押在"消息语义 + 极简运维"上。** 两者的强项恰好是对方的弱项。

## 2. 选 Kafka 的场景

### 2.1 大数据 / 流式处理管道

日志采集、埋点、CDC 进 Flink/Spark/数仓的总线。Kafka 的攒批（`linger.ms`/`batch.size`）+ 压缩 + 分区级流水线复制，在"少 topic × 大流量"下吞吐最优（成因篇对照的正是这条：Kafka 分区少时同为顺序写）。**生态是决定性因素**：Connect、Streams、Schema Registry 及几乎所有大数据组件的原生 sink/source 都以 Kafka 为默认总线——这一条往往比性能更能拍板。

### 2.2 按 key 严格有序的事件流

每分区独立日志 + 单 leader 写入，天然保证**分区内有序**（集群篇 §3.2：分区 leader 是唯一读写入口）。适合订单事件流、状态变更流这类"按实体 key 有序"的负载。代价钉死：分区只能增不能减，增分区破坏 key 路由（集群篇 §2 表），所以 **key 空间与分区数必须提前规划**，不能事后拍脑袋扩。

### 2.3 需要细粒度持久性口径

`acks` × `min.insync.replicas` 能按 topic 滑出四种一致性/可用性形状（副本篇 §2）：金融级事件流对关键 topic 单独收紧（`acks=all` + `min.insync.replicas≥2`），日志类 topic 放松换吞吐。RocketMQ 的刷盘/复制口径是**部署时定死**的，做不到"同集群不同 topic 不同持久性"。

### 2.4 事件溯源 / "一切皆日志"

log compaction 提供"每 key 保留最新值"的压缩 topic 语义，`__consumer_offsets` 本身就是这么实现的（集群篇 §4.1、存储篇 §5、消费篇 §2）。适合做状态表、事件源存储、KV 快照。RocketMQ 无对应物——它的位点是 broker 端 map + 快照，不是可被消费者 replay 的日志。

### 2.5 副本自治、故障切换要求高

分区级 ISR + controller 自动选主，broker 挂了秒级恢复、无需人工介入（集群篇 §3）。RocketMQ 传统主从**不自动选主**：master 挂了写入靠 producer 重试切到其他 broker 组，恢复本组写入要么人工切、要么上 DLedger/controller 模式。对"不想半夜爬起来切主"的团队，Kafka 的分区自治省心。

## 3. 选 RocketMQ 的场景

### 3.1 在线业务消息 / 交易链路解耦

RocketMQ 的主场——阿里系电商锤炼出的功能面：**事务消息、定时/延时消息、消息轨迹、死信队列、消费重试队列**，Kafka 原生都没有或很弱，业务系统要自己搭。交易解耦、异步下单、库存扣减这类场景，开箱即用的消息语义省掉大量胶水代码。

### 3.2 topic 数量非常多

全局单 CommitLog 混写所有 topic，仍是**一条顺序写**；Kafka 每分区独立日志，topic/分区数一大就退化为随机写（集群篇 §2 表、成因篇 §1.1）。多租户、每业务线每表一个 topic 时，RocketMQ 的写吞吐对 topic 数不敏感这一优势会拉开明显差距。

### 3.3 精细消费语义

单条消息级 ack、消费失败重试、顺序消费（队列级锁 + Exclusive 语义）、按 tag/SQL92 过滤——业务消费刚需。Kafka 的位点提交是**分区级批量 offset**，做单条重试/精确过滤要自建机制。顺序性上两者哲学不同：Kafka 靠"单分区单 leader"的天然有序，RocketMQ 提供服务端参与的契约式顺序消息（broker 侧队列锁 + 失败挂起重投 + producer selector）。

### 3.4 扩容频繁、运维人力有限

加 broker **不搬数据**：新 broker 注册进 NameServer、建 topic 队列后，producer 下一轮路由刷新即写入，存量消息留在老 broker（集群篇 §5）。Kafka 加节点后要显式 reassignment 物理搬迁日志。加上 NameServer 无状态、几千行、挂了不丢数据、脑裂无所谓（集群篇 §1.1），运维成本远低于 KRaft/ZK。

### 3.5 读扩展 / 削峰

slave 可直接供消费端读——master 压力大时消费端自动降级拉 slave（集群篇 §3 表）。Kafka follower 默认不供读（KIP-392 才允许就近读）。削峰填谷、广播分发这类"一份写、多份读"的负载，RocketMQ 的读扩展更直接。

## 4. 反模式：别把两者用反

- **用 Kafka 做交易消息**：会发现事务/延时/重试/DLQ 全得自建，位点是分区级 offset 做不了单条精确重试——把中间件写成了半个业务系统。
- **用 RocketMQ 喂 Flink/数仓**：生态缺位（无 Connect/Streams/Schema Registry 的对等件），且大数据侧默认按 Kafka 打通，逆生态接管道事倍功半。
- **海量 topic 上 Kafka**：分区数暴涨后并发写退化为随机写，Kafka 的吞吐优势被自己吃掉（成因篇 §1.1）——这是 RocketMQ 单 CommitLog 的主场。
- **要求分区级自动切主却选了 RocketMQ 传统主从**：master 挂了本组写入要人工介入或额外上 DLedger/controller，与"自动恢复"的预期不符（集群篇 §3）。
- **拿 Kafka 的分区当"顺序消息 API"用却随意加分区**：增分区破坏 key 路由，原有 key 的有序性被打乱（集群篇 §2 表）。

## 5. 谁更容易丢消息

先立结论：**没有绝对的"谁更容易丢"——两者都能做到不丢，也都可能丢，差别在"默认配置偏向哪边"和"持久性锚在哪个维度"。** 丢消息只可能发生在三个阶段，逐段对照：

### 5.1 三个丢失窗口

| 阶段 | Kafka | RocketMQ | 机制出处 |
|---|---|---|---|
| ① 发送（producer→broker ack） | `acks` 决定 broker 何时回 ack；幂等 producer（3.0 默认开）防重防乱 | ack 契约由刷盘+复制模式共同决定；失败重试换队列 + MQFaultStrategy | 集群篇 §3.1、成因篇 §1.3 |
| ② 存储（内存→盘 + 副本） | 押副本冗余，**热路径不 fsync**；`acks=all` 等 ISR 全员追平 offset（进 page cache） | 两个正交旋钮：刷盘（本机 fsync）+ 主从复制（跨节点冗余） | 集群篇 §3.1、刷盘篇 §8.1 |
| ③ 消费（位点 vs 处理） | 位点是分区级批量 offset，`enable.auto.commit` 先提交后处理即丢 | 位点 broker 端；消息级 ack + 失败进重试队列 | 集群篇 §4.1、本文 §3.3 |

### 5.2 存储阶段的哲学分野：副本冗余 vs 本机落盘

这是两者最本质的差异，直接决定"极端故障下谁更抗丢"。

**Kafka：持久性押在副本冗余，不在每节点落盘**（集群篇 §3.1）。`acks=all` 等的是 ISR 全员把这条消息追进各自 log（进 page cache）+ HW 推进过它，**不要求任何节点 fsync**。所以：

- 单节点故障：ISR 里还有别的副本，controller 自动选主，不丢——Kafka 的强项；
- correlated failure（ISR 全在一个机房、同时断电）：因为没有节点真正落了盘，"已提交"的消息仍可能全丢；
- `min.insync.replicas` 是**准入下限**（ISR 缩到阈值以下 leader 拒写），`unclean.leader.election=true` 则是显式的"选落后副本当 leader、丢已提交数据换可用"开关。

**RocketMQ：提供 Kafka 没有的"本机 fsync"维度**（刷盘篇 §8.1）。刷盘（SYNC_FLUSH）与复制（SYNC_MASTER）是两个正交旋钮：

- `SYNC_FLUSH` 让消息 fsync 到本机盘后才回 PUT_OK——**单机就能扛断电**，哪怕一个副本都没有；
- `SYNC_MASTER`（且 `inSyncReplicas≥2`，注意默认是 1、光配 SYNC_MASTER 并不等从库）让 master 等从库 ack 票才回——跨节点冗余；
- 真正零丢失 = **同步刷盘 + 同步复制一起上**，代价是每次 ack 付一次 fsync + 一个复制往返 RTT。

一句话对照：**Kafka 用"多副本"锚定持久性下限，RocketMQ 用"本机落盘"锚定持久性下限。** 机房级断电这种 correlated failure 下，配了 SYNC_FLUSH 的 RocketMQ 单机比"从不 fsync"的 Kafka ISR 更抗丢；而单节点随机故障下，Kafka 的分区自动选主可用性更好。

### 5.3 默认配置：这才是"谁更容易丢"的实用答案

抛开配置谈丢失没有意义，但**发行版默认值**决定了多数人的真实处境：

| | Kafka（3.0+） | RocketMQ（发行版默认） |
|---|---|---|
| 发送/存储口径 | `acks=all`（默认） | `ASYNC_FLUSH` + `ASYNC_MASTER` |
| 默认含义 | 已有多副本冗余，抗单节点丢 | 进 page cache 即返回，500ms 节拍后台刷；复制异步 |
| 断电丢失窗口 | ISR 未 fsync，同机房全断电可能丢已提交 | 丢 ≤ 1 个刷盘节拍（500ms），且**仅断电/宕机兑现**；JVM 进程崩溃 OS 兜底不丢（刷盘篇 §8.1） |

> Kafka 那一格的前提是副本同机房；配 `min.insync.replicas≥2` 且副本**跨机架/跨机房**放置时，单机架断电由其他机架的存活副本兜住，已提交消息不丢——**跨机架副本是缓解 correlated failure（机架/机房级断电）的标准手段**。RocketMQ 侧同理：跨机架部署从库 + `SYNC_MASTER`（`inSyncReplicas≥2`）可把冗余锚到不同故障域，对齐 Kafka 的抗断电能力。

**结论：开箱默认下 RocketMQ 更容易丢**——它的默认组合偏吞吐（异步刷盘 + 异步复制），要手动调 SYNC 才不丢；Kafka 默认 `acks=all` 已自带多副本保护。这是给"没细调过配置"的团队最实用的一条判据。

### 5.4 消费阶段：最常见的真实丢失

生产侧配好后，真实世界的丢消息更多发生在消费侧，且两者栽在同一处——**位点提交与实际处理的时序**：

- Kafka：`enable.auto.commit=true`（默认）周期提交 offset，若"先提交、后处理"之间消费者崩溃 → 已提交位点之后的消息不再投递 → 丢；位点是分区级批量，单条失败要么阻塞整个分区，要么自己搭 DLQ。
- RocketMQ：位点在 broker 端，消息级 ack；**消费失败的消息进重试队列、多次失败进死信队列**（本文 §3.1），单条失败不阻塞队列——业务处理失败导致的丢更难发生。

**消费侧 RocketMQ 的消息级重试/死信语义让"业务失败即丢"更难发生，Kafka 需自建重试与 DLQ。**

### 5.5 收束：怎么配才不丢

| 目标 | Kafka | RocketMQ |
|---|---|---|
| 存储不丢 | `acks=all` + `min.insync.replicas≥2` + `unclean.leader.election=false`（+ 副本跨机架） | `flushDiskType=SYNC_FLUSH` + `brokerRole=SYNC_MASTER` + `inSyncReplicas≥2` |
| 消费不丢 | 关自动提交，处理成功后再手动提交位点 | 消费成功后再返回 CONSUME_SUCCESS（失败自动进重试队列） |
| 代价 | 每写等 ISR 全员追平（管道化摊薄，同机房通常多零点几~几 ms） | 每 ack 一次 fsync + 一个复制 RTT |

一句话：**两者的"不丢"都是明码标价的——用吞吐/延迟换持久性。** 差别只在 RocketMQ 默认把旋钮拨向吞吐（需手动收紧）、Kafka 默认已拨向持久（acks=all）；以及 RocketMQ 多一个 Kafka 热路径不做的"本机 fsync"维度。

## 6. 决策收束

### 6.1 速查表

| 判断维度 | 倾向 Kafka | 倾向 RocketMQ |
|---|---|---|
| 负载性质 | 流式数据管道、日志、事件源 | 在线业务消息、交易解耦 |
| topic 规模 | 少 topic 大流量 | 海量 topic |
| 功能需求 | 吞吐 + 生态 + compaction | 事务/延时/重试/过滤/轨迹 |
| 持久性口径 | 按 topic 滑动（acks × ISR） | 按部署定死（刷盘 + 主备） |
| 故障切换 | 分区级自动选主 | 传统主从人工/DLedger 才自动 |
| 扩容 | 接受 reassignment 搬数据 | 加节点不搬数据 |
| 运维取向 | 接受 KRaft/ZK 复杂度换分区自治 | 接受无自动选主换极简运维 |
| 顺序性 | 分区内天然有序 | 服务端契约式顺序消息 |
| 丢消息（默认配置） | 默认 acks=all，抗单节点丢 | 默认异步刷盘+异步复制，需手动调 SYNC |
| 持久性锚点 | 副本冗余，热路径不 fsync | 本机落盘 + 主从复制，两维正交 |

### 6.2 决策树

```
负载是数据流还是业务消息？
├─ 数据流（日志/埋点/CDC/事件源/喂大数据栈）
│   ├─ 需要生态（Connect/Streams/Flink/数仓）？ → Kafka（几乎无悬念）
│   ├─ 需要按 topic 滑动持久性 / 事件溯源 compaction？ → Kafka
│   └─ topic 数极多（每租户/每表一个）？ → 反而看 RocketMQ（单 CommitLog 不退化）
└─ 业务消息（订单/交易解耦/异步通知）
    ├─ 需要事务/延时/重试队列/DLQ/tag 过滤？ → RocketMQ
    ├─ 消费要单条 ack + 顺序消费契约？ → RocketMQ
    └─ 扩容频繁 + 运维人力薄？ → RocketMQ（不搬数据 + NameServer 极简）
```

## 验收问题（读完必须能答）

- [ ] "数据流用 Kafka、业务消息用 RocketMQ"这句判据背后，各自的**基因**是什么？（提交日志 vs 业务消息中间件）
- [ ] 为什么海量 topic 场景反而是 RocketMQ 占优？机制根因在哪？（单 CommitLog 顺序写 vs 每分区独立日志退化为随机写）
- [ ] Kafka 的持久性口径为什么能"按 topic 滑动"，RocketMQ 为什么不能？（`acks`×`min.insync.replicas` vs 部署时定死的刷盘/主备）
- [ ] 哪些消息级语义是 RocketMQ 原生、Kafka 需自建的？（事务/延时/重试队列/DLQ/tag·SQL92 过滤/消息轨迹）
- [ ] broker/master 挂掉后，两者写入恢复路径有何不同？（分区级 ISR 自动选主 vs producer 重试其他 broker 组 + 人工/DLedger 切主）
- [ ] 扩容时两者搬不搬数据？根源是什么？（Kafka 分区是带副本的物理日志需 reassignment；RocketMQ 队列是轻量索引，新队列接新写入）
- [ ] 为什么"用 Kafka 做交易消息""用 RocketMQ 喂数仓"都是反模式？各自踩了对方哪块短板？
- [ ] "谁更容易丢消息"的实用答案为什么落在默认配置上？两者默认各是什么？（RocketMQ 默认异步刷盘+异步复制易丢；Kafka 默认 acks=all 抗单节点丢）
- [ ] 存储阶段两者的持久性哲学分野是什么？机房级断电下谁更抗丢？（Kafka 押副本冗余、热路径不 fsync；RocketMQ 有本机 SYNC_FLUSH 维度，机房断电下配 SYNC_FLUSH 的 RocketMQ 单机更抗）
- [ ] RocketMQ "真正不丢"要同时配哪两个旋钮？为什么光配 SYNC_MASTER 不够？（SYNC_FLUSH + SYNC_MASTER 且 inSyncReplicas≥2；默认 inSyncReplicas=1，一个从库都不等）
- [ ] 消费侧最常见的丢消息根因是什么？两者谁更难丢？（位点提交先于处理；RocketMQ 消息级重试/死信队列让业务失败更难丢，Kafka 需自建 DLQ）
