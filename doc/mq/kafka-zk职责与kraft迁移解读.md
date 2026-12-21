# Kafka ZooKeeper 时代的 ZK 职责与 KRaft 迁移解读

> 主题边界：本文讲**元数据与协调平面**——ZooKeeper 在旧 Kafka（0.x ~ 3.x 的 ZK 部署模式）里到底承担了哪些职责，KRaft（Kafka 3.3 起去 ZK、4.x 唯一模式）如何把这些职责收回集群内部，以及迁移期的双写模型。集群组织与 NameServer 对照见[集群与 Kafka 集群的区别](rocketmq-集群与Kafka集群的区别.md)（下称集群篇）；副本/ISR 的写路径语义见[副本与提交语义解读](kafka-副本与提交语义解读.md)（下称副本篇）；选型口径见[Kafka 与 RocketMQ 选型对比](kafka与rocketmq选型对比.md)（下称选型篇）。
>
> 版本口径：ZK 时代的 znode 路径、临时/持久属性、controller 抢占选举均为**已冻结的历史机制**，随文以 ZK 路径为准；KRaft 侧记录类型/进程角色按 3.3+ 机制描述。注意 ZK 相关代码已从 4.x trunk 移除，本文 ZK 部分是**行为层**核实而非当前源码引用。消费组 offset 早在 0.9 起就已移到 broker 内部 topic，本文只在 §1.5 澄清这段常被混淆的边界，不展开——位点机制细节见集群篇 §4、消费篇。

一句话先立：**旧 Kafka 把"谁活着、谁是老大、分区怎么分、ISR 是谁、配置是什么"这五件事全外包给 ZK；KRaft 把同一件事改写成一条由 controller quorum 用 Raft 复制的元数据日志。** 去 ZK 不是删一个依赖，而是把协调平面从"外部 CP + 树状 znode"换成"内部 CP + 追加式 event log"。

## 1. ZK 时代：五类职责全挂在 znode 树上

旧 Kafka 没有独立的元数据服务，broker、controller、topic 的状态一律以 znode 形式落在 ZK，靠 ZK 的**临时节点、watcher、抢占创建**三种能力串起整个协调平面。

### 1.1 集群成员管理：broker 靠临时节点自证存活

- 每个 broker 启动时在 `/brokers/ids/<brokerId>` 创建一个**临时节点（ephemeral）**，内容是 JSON：host、port、JMX port、各安全协议端口（PLAINTEXT/SSL/SASL_*）、`rack`、`version`、`timestamp`。
- 因为是临时节点，broker 进程崩溃或 ZK session 超时后，ZK **自动删除**该节点——这就是集群感知 broker 上下线的唯一途径。
- 订阅方（controller、`zkCli` 运维）对 `/brokers/ids` 挂 **ChildWatch**，节点增删触发回调，据此更新"当前活着的 broker 集合"。

对照集群篇 §1：RocketMQ 的 broker 也向 NameServer 注册，但 NameServer 是**无状态 AP 登记处**、靠心跳 TTL 过期清理；Kafka 这里则是把存活状态**持久化在外部 CP 存储**里，语义上更"强一致"，代价是多养一套 ZK。

### 1.2 Controller 选举：抢占创建 `/controller` 这个临时节点

- 全集群只需要一个 **controller broker**，负责分区 leader 选举、副本状态机推进、元数据下发、preferred leader 选举等重活。
- 选举靠 ZK 的**分布式锁语义**：所有 broker 同时尝试 `create` 一次性临时节点 `/controller`，内容写自己的 brokerId，**谁先创建成功谁当选**。
- 其余 broker 对该节点挂 **ExistWatch**；现任 controller 宕机 → 临时节点消失 → watcher 触发 → 存活 broker 重新抢占。
- 当选后 controller 会写一个 **`/controller/epoch`（单调递增 epoch）**，其他 broker 用它拒绝旧 controller（僵尸）发出的元数据请求——这是 fencing token 的雏形。

### 1.3 Topic 与分区元数据：分配方案 + 每分区 leader/ISR

| znode 路径 | 类型 | 内容 |
|---|---|---|
| `/brokers/topics/<topic>` | 持久 | 分区到副本的**分配方案**：`{"version":2,"partitions":{"0":[0,1,2],"1":[1,2,0],...}}`，每个分区的副本列表里第一个是当前 leader |
| `/brokers/topics/<topic>/partitions/<p>/state` | 持久 | 该分区当前 `leader`、`leaderEpoch`、`isr`、`offlineReplicas` |
| `/admin/delete_topics/<topic>` | 持久（标记） | 删除标记；controller 看到后驱动异步删除，成功后清理正向节点 |

- 这些节点由 **controller 单点写入**（其他 broker 只读），是集群对"每个分区谁是 leader、ISR 是谁"的权威视图。
- ISR 的**变更**由 controller 落到这里：follower 追平/掉线 → controller 改 `state` 里的 isr 列表（机制见副本篇 §3，本文只讲"落到哪"）。
- 每次 topic 元数据变更 bump 一个全局 **metadata.version**，broker 靠它判断收到的元数据是否更新。

### 1.4 配置中心：topic/broker 级动态配置覆盖

- `/config/topics/<topic>`、`/config/brokers/<brokerId>`：静态时代的 topic/broker 配置覆盖（retention、`min.insync.replicas` 等）。
- `/config/changes`：一个**递增通知节点**，动态配置 API（`kafka-configs.sh --alter`）往里写 `properties.json`（`entity_type`/`entity_name`/`entity_data`/`version`），broker watch 到就应用并更新本地缓存——这是**动态 broker 配置**的推送通道。
- `/kafka-acl/...`：早期 ACL 规则也存 ZK，供 broker 鉴权（后迁移进元数据日志）。

### 1.5 消费组与位点：只有"更老的高层消费者"才在 ZK

这是最容易被讲错的一段，必须划清边界：

- **0.8 及更早的高层 Consumer（simple/high-level consumer API）**：消费组成员、位点、分区归属确实全在 ZK——
  - `/consumers/<group>/ids/<consumerId>`（临时，成员注册）
  - `/consumers/<group>/offsets/<topic>/<partition>`（持久，**存 offset**）
  - `/consumers/<group>/owners/<topic>/<partition>`（分区→消费者分配结果，触发 rebalance）
- **0.9 起官方推荐 broker 端 group 协调协议**：offset 改存内部压缩 topic **`__consumer_offsets`**，rebalance 由 broker 侧 **GroupCoordinator** 负责，**与 ZK 脱钩**。新 `Consumer`/`ConsumerGroup` API 不再碰 ZK 消费节点。

所以准确说法是：**ZK 存 offset 是"上古高层消费者"的特征，不是 KRaft 之前的常态**；即便在 ZK 时代的中后期 Kafka，消费面也早已搬到 broker。集群篇 §4 讲的"Kafka 位点是压缩 topic"正是这个 broker 端模型。

## 2. ZK 依赖为什么成为瓶颈

理解职责也就理解去掉它的动机（对照集群篇 §1.1 对"元数据节点该多重"的讨论）：

1. **运维双栈**：要同时维护 Kafka 集群和一套 ZK ensemble，两套配置、两套监控排障、两套版本升级，小团队成本高。
2. **元数据规模墙**：controller 的选举、topic/分区变更都要读写 ZK，受 **ZK 单点写入吞吐**限制。分区数上万时，元数据变更排队、`state` 节点高频写会顶到 ZK 上限。
3. **controller failover 慢**：新 controller 上线要**全量读 ZK**（遍历所有 `/brokers/topics/*`）重建内存元数据视图，分区越多，切换期间集群"无主"的窗口越长。
4. **视图割裂、难增量**：znode 是一棵无版本连续性的状态树，"当前状态"散落各处，难以做**增量、有序**的元数据同步——每次变更更像"改一个节点"而非"追加一条命令"。
5. **一致性能力冗余**：Kafka 其实只需要一个**强一致的元数据日志**，ZK 提供的通用 CAS/临时节点/watcher 能力是"超配"，反而增加了状态机复杂度。

一句话：ZK 把 Kafka 的协调面变成了一个**外部通用 CP 系统**，而 Kafka 真正需要的是一条**内部专用的复制状态机日志**。

## 3. KRaft：把协调平面收回集群内部

KRaft（Kafka Raft，KIP-500/631/853 等）的核心动作是——**用一组 controller 通过 Raft 复制的元数据日志（`__cluster_metadata`）替代整棵 ZK 树**。

### 3.1 进程角色拆分

- `process.roles` 取值 `broker` / `controller` / `broker,controller`（combined）。
- **controller quorum**：一组 controller（通常 3 或 5）组成 Raft 组，`controller.quorum.voters`（或 3.9+ 的 `controller.quorum.bootstrap.servers`）声明投票成员，`node.id` 唯一标识。
- **broker** 不再抢临时节点，而是向 controller quorum 发 **RegisterBroker / BrokerHeartbeat RPC** 来注册与保活；存活判定从"临时节点超时删除"改为"心跳租约过期"。

### 3.2 元数据即日志：一切皆 record

ZK 的每类 znode，在 KRaft 里变成一条**追加进 `__cluster_metadata` 单分区 Raft 日志的记录**（`RecordType`）：

| ZK 时代（znode） | KRaft（元数据日志记录） |
|---|---|
| `/brokers/ids/<id>`（临时节点存活） | `RegisterBrokerRecord` + broker 心跳租约 |
| `/controller` 抢占选举 | controller quorum 内部 **Raft 选举**出 leader |
| `/controller/epoch` | Raft 的 **leader epoch / term** 天然承担 fencing |
| `/brokers/topics/<t>`（分配方案） | `TopicRecord` + 每分区 `PartitionRecord`（含副本列表） |
| `.../partitions/<p>/state`（leader/ISR） | `PartitionChangeRecord`（追加一条"leader 变 X、ISR 变 Y"） |
| `/admin/delete_topics/<t>` | `RemoveTopicRecord` |
| `/config/topics`、`/config/brokers`、`/config/changes` | `ConfigRecord`（统一进日志，无独立通知节点） |
| `/kafka-acl/*` | `AccessControlRecord` |
| （旧）offset 在 `__consumer_offsets` | 不变，仍是普通压缩 topic |

关键转变：**状态树 → 命令日志**。改一个分区 leader 不再是"重写某个 znode 字段"，而是"往日志尾部追加一条 `PartitionChangeRecord`"。所有 broker/controller 按 offset 顺序消费同一条日志，得到**完全一致的元数据视图**。

### 3.3 为什么这比 ZK 强

- **增量同步**：broker 缓存元数据，落后时只需从上次 offset **追读增量记录**，不必全量重扫；对照 §2 第 3 点，新 controller 上线靠"读日志 + 定期快照（`__cluster_metadata-0` 的 snapshot）"重建，比全量读 ZK 快得多、可预测。
- **可扩展**：支撑到**百万级分区**（集群篇 §1.1 提到的量级差异根源就在这——元数据是有序日志而非零散节点）。
- **单一权威源**：一条 Raft 日志既是 controller 的选举结果，也是全部 topic/分区/配置的复制状态机，不再有多棵 znode 树之间的一致性缝隙。
- **少一套系统**：去掉 ZK 运维栈。

### 3.4 快照与日志压缩

- `__cluster_metadata` 本身是一个**内部 topic**，定期生成 **image/snapshot**（元数据全量快照），新加入者从最近快照 + 快照之后的日志尾部快速重建，避免从头 replay。这与 §3.3 的"增量"配合：ZK 全量读的问题被"快照 + 增量 log"消解。
- 注意别与 log compaction（`__consumer_offsets` 那种按 key 保最新值）混淆——元数据快照是 controller 主动产出的 image，机制不同。

## 4. 迁移期：双写模式（KIP-866）

3.5/3.6 提供从 ZK 集群**在线迁移**到 KRaft 的"双写（dual-write）"路径：

- 控制器启用 `zookeeper.metadata.migration.enable=true` 后进入迁移态：KRaft controller quorum **既从 ZK 读旧元数据，又把变更同时写回 ZK 和元数据日志**，保证两套视图一致，允许回滚。
- 迁移分阶段推进（`MigrationComplete` / `ZkMigrationState` 记录标记），完成后关闭 `...migration.enable`，ZK 正式退役。
- 4.0 起**不再支持 ZK 模式**，新集群只能 KRaft；届时 §1 那套 znode 行为只存在于历史部署。

一句话：**迁移不是一次性割接，而是让元数据日志在一段时间内与 ZK 双写对齐，验证无误后单向收敛到 KRaft。**

## 5. 全景对照表

| 职责 | ZK 时代 | KRaft 时代 |
|---|---|---|
| broker 存活 | `/brokers/ids` 临时节点 + ChildWatch | RegisterBroker RPC + 心跳租约 |
| 选主 | 抢占创建 `/controller` 临时节点 | controller quorum Raft 选举 |
| 防僵尸 controller | `/controller/epoch` | Raft leader epoch / term |
| topic/分区分配 | `/brokers/topics` 持久节点 JSON | `TopicRecord` / `PartitionRecord` 日志记录 |
| 每分区 leader/ISR | `.../state` 节点（controller 改写） | `PartitionChangeRecord`（追加） |
| 删除 topic | `/admin/delete_topics` 标记 | `RemoveTopicRecord` |
| 动态配置 | `/config/*` + `/config/changes` 通知 | `ConfigRecord`（入日志） |
| ACL | `/kafka-acl/*` | `AccessControlRecord` |
| 消费 offset | 上古高层消费者在 ZK；0.9 起在 `__consumer_offsets` | `__consumer_offsets`（不变） |
| 元数据同步 | 全量读 ZK 重建 | 快照 + 按 offset 追增量日志 |
| 存储形态 | 外部 ZK 的树状 znode | 内部 `__cluster_metadata` Raft 日志 |
| 运维栈 | Kafka + ZK 两套 | 仅 Kafka |

## 6. 与 RocketMQ 元数据面的三方对照

把集群篇 §1 的"Kafka vs RocketMQ"再补上 ZK/KRaft 这一刀，三方就齐了：

| 维度 | RocketMQ NameServer | Kafka（ZK 时代） | Kafka（KRaft） |
|---|---|---|---|
| 一致性取向 | AP，无状态登记处 | 外部 CP（ZK） | 内部 CP（Raft 元数据日志） |
| 状态存放 | 内存 + broker 心跳重建 | 分散 znode 树 | 单条复制日志 + 快照 |
| 有无选主 | 无，节点对等 | ZK 抢 `/controller` | Raft 选 controller leader |
| 挂了的影响 | 短时全不可用但重启即恢复、不丢数据（集群篇 §1.1） | ZK 不可用则无法改元数据/选主 | controller quorum 多数存活即可用 |
| 运维复杂度 | 极低（几千行、无状态） | 高（多养 ZK ensemble） | 中（元数据面并入 Kafka 本身） |

结论呼应集群篇：**RocketMQ 用"极简 AP 登记处 + 把状态交给 broker 心跳重建"回避了选主难题；Kafka 走的是"强一致元数据日志"路线——区别只在旧时代这条日志由外部 ZK 扛，新时代自己用 Raft 扛。**

## 7. 验收问题（读完必须能答）

1. 旧 Kafka 里 broker 的存活是靠什么被集群感知的？（`/brokers/ids/<id>` 临时节点，session 超时自动删除 + ChildWatch）
2. controller 是怎么选出来的？宕机后如何 failover？（所有 broker 抢占创建 `/controller` 临时节点，谁成功谁当选；节点消失触发 ExistWatch 重新抢占）
3. `/controller/epoch` 起什么作用？（fencing token，让 broker 拒绝旧/僵尸 controller 的元数据请求）
4. 每个分区的当前 leader 与 ISR 在 ZK 里存哪个节点？谁有权写？（`/brokers/topics/<t>/partitions/<p>/state`，仅 controller 写）
5. 说"Kafka 的 offset 存在 ZK"为什么是错的？正确边界是什么？（那是 0.8 及更早高层消费者；0.9 起 offset 已在 `__consumer_offsets`，与 ZK 无关）
6. KRaft 用哪三个进程角色概念替代 ZK？（`process.roles` = broker/controller/combined，controller quorum 用 Raft 组）
7. ZK 时代的"分区 ISR 变更"在 KRaft 里变成什么？（不再是改写 state 节点，而是追加一条 `PartitionChangeRecord`）
8. 为什么 KRaft 的 controller failover 比 ZK 时代快？（快照 + 按 offset 追增量日志重建，不必全量读 ZK）
9. KRaft 元数据的存储形态是什么？（内部单分区 Raft 日志 `__cluster_metadata`，非 znode 树）
10. ZK→KRaft 迁移的双写模式做了什么、能否回滚？（controller 同时读写 ZK 与元数据日志保持对齐，`zookeeper.metadata.migration.enable`，完成后可关；4.0 起不再支持 ZK 模式）
11. 与 RocketMQ NameServer 对比，KRaft 路线在"元数据节点挂了会怎样"上有何不同？（NameServer 无状态、重启即恢复不丢数据；KRaft 需 controller quorum 多数存活才能改元数据/选主，是 CP 取向）
