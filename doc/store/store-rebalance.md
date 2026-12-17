# jaws-store 消费者 Rebalance 设计（已实施，本文保留设计推理）

> **状态**：方案 A（客户端自主）已按本文落地，实现形状与实测见 [store.md §7.4](store.md)。本文保留的是**设计推理与被否掉的路线**：第 1、2 节写的"现状"是实施前的代码，作为决策上下文保留；与实现不同的两处偏离标在第 6 节末，实测数字补在第 5 节最后一条。机制原理（三代协议演进、客户端自主 vs 服务端分配、stop-the-world 的拆除路径）不在本文重复，凡涉及一律回链既有章节与 [doc/mq/kafka-消费者rebalance精读.md](../mq/kafka-消费者rebalance精读.md)。**第 12 节是落地之后与 RocketMQ 客户端自主 rebalance 的剩余差别清单**（两侧结论分别以本仓库代码与该 checkout 源码为准），本文其余部分不重复它；**第 13 节正面回答"rebalance 到底为什么重复、重复什么时候停"，第 14 节把"谁在定期 rebalance"与"视图没变能不能跳过一轮"两条核实清楚**（含对第 6 节那条 1s 快档口径的修正）。
>
> **适用范围**：只动消费侧 [StoreConsumer](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java) 的认领/展开/拆停逻辑，外加一处成员发现通道；**不改存储内核、不改写路径、不改 `StoreService` 现有七个方法的语义**（至多加一个只读的队列清单查询）。rebalance 不改变订阅类型：一个队列仍只有一个持有者，位点仍是单一 cumulative 偏移——它是"把队列集合分摊给多个实例"，不是 Pulsar 的 Shared / Key_Shared（那两式需先引入逐条 ack 契约，见 store.md §7.1 位点形状论证）。
>
> **后续修订（租约收窄到仅有序消费）**：本文写作时队列租约对**所有**消费模式无条件启用，把"一队列一持有者"普遍做成服务端不变量。该前提已被后续决策推翻——**默认并发消费不再走租约**（整体跳过 claim/renew/release，`pullAsync`/`commitOffsetAsync` 传 `exclusive=false`），退化为 RocketMQ 集群消费式的 at-least-once（收敛窗口允许重复、崩溃接管不等租约）；**只有 `setOrderly(true)` 有序消费保留这套窄租约**（照 RocketMQ 仅在 `RebalanceLockManager` 为有序锁队列的做法）。因此本文凡把"队列排他/租约围栏/僵尸不能推位点"当作**普遍现状**的段落——尤其第 12.2 节把它列为"jaws 比 RocketMQ 更硬"的第 1、2 条——只在有序模式下仍成立，并发模式下 jaws 与 RocketMQ 同形（无服务端排他）。以 [store.md §7.1](store.md) 为准。本文其余设计推理（成员发现通道、分配纯函数、收敛触发、部分认领）不受此修订影响，两模式共用。

## 1. 动机与卡点

单实例消费跟不上生产速率时，Exclusive 模型下唯一的扩容手段是加 broker 分片（把队列铺到更多 master 上），不能在**不动队列布局**的前提下加消费者。rebalance 要买的就是这个：同一组 `(topic, queueId)` 集合不变，多个实例把它切开分食。

真正的卡点只有一个，而且它不在分配算法上——分配是 [doc/mq 精读](../mq/kafka-消费者rebalance精读.md) 已经讲透的纯函数。卡点是**成员名单从哪来**：

| 事实                                                                                        | 代码位置                                                                                                                                                                                                        | 后果                                                                                                                                                      |
|---------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------|
| 消费者之间互不知晓，broker 也不知道某个 group 里有几个活实例                                | [StoreConsumer.claimLeases](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)、[ConsumerLeaseStore](../../jaws-store/src/main/java/org/hongxi/jaws/store/ConsumerLeaseStore.java) | 没有 `cidAll`，任何分配函数都无从算起                                                                                                                     |
| 队列集合来自静态 `subscribe(topic, queueId)` 模板，`queueId` 由消息自带、首次写时惰性建队列 | [StoreConsumer.subscribe](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)、[StoreMessage](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreMessage.java)               | `StoreConfig` 无 per-topic 队列数概念（全模块 grep `queueNum/queueCount` 零命中），`mqAll` 只能靠"同组实例声明同一份模板"约定，或新增一个只读队列清单查询 |
| 认领是 broker 粒度全量、任一队列被拒就整台回滚并抛 `IllegalStateException`                  | [StoreConsumer.claimLeases L412-L437](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)                                                                                           | 现语义是"抢不到全部就不 attach"，与 rebalance 要的"只领自己那份"正相反，必须改成队列粒度部分认领                                                          |

其余部分反而已经是现成的地基（下一节列），所以这项工作比看上去小：**难的那半（队列粒度排他、位点权威、换手围栏）早已就位，缺的那半（成员发现 + 分配 + 部分认领）是薄的。**

## 2. 已有地基 vs 缺口

| 维度       | 已就位（rebalance 直接复用）                                                                                                                                                                                           | 还缺（本次要补）                                                                       |
|------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------|
| 排他粒度   | [ConsumerLeaseStore](../../jaws-store/src/main/java/org/hongxi/jaws/store/ConsumerLeaseStore.java) 键即 `group@topic@queueId`，本就是队列粒度——分配结果落地无需新协议，`claim`/`release` 就是 apply 动作               | 认领入口从 broker 全量降到队列粒度                                                     |
| 拆停粒度   | 每 `(broker, queue)` 一连接一泵，`subscription.active` 单队列开关，位点键 `brokerName@topic@queueId`                                                                                                                   | 泵/订阅按 owner 集合展开而非"全 broker 展开"                                           |
| 接管路径   | `NOT_LEASED` 分支已实现 reclaim-or-stand-down（[StoreConsumer.onPullResult L703-L727](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)）                                                | 无（到期接管逻辑现成）                                                                 |
| 换手安全   | 位点权威在 broker、`increaseOnly` 提交、租约围栏僵尸、先 commit 后 release 的排水顺序（[drainDeliveredOffsets](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)，机理见 store.md §7.3） | 无（交接正确性保护现成）                                                               |
| 调度串行点 | `refreshBrokers` 已跑在单线程 `pumpExecutor` 上，与泵 re-arm 天然无竞态（[StoreConsumer L611-L638](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)）                                   | rebalance 任务挂同一串行点即可                                                         |
| 成员发现   | 注册中心 5s diff 已能列 broker 地址（`discoveryReference...getCluster().getReferences()`）                                                                                                                             | **消费实例自身的注册与列举**——心跳注册与 broker 端 `cidAll` 仍未实现（见 memory 口径） |

## 3. 成员发现：两条路线与选型

rebalance 的第一块基石是让每个实例拿到 `cidAll`（组内活跃成员名单）。两条路与 Kafka/RocketMQ 的分叉同构（对照见 [doc/mq/kafka-消费者rebalance精读.md §6](../mq/kafka-消费者rebalance精读.md)）：

| 方案                      | cidAll 来源                                                                                                       | broker 改动                      | 与现有设计契合度                                                                                                                                                                               | 对标                                           |
|---------------------------|-------------------------------------------------------------------------------------------------------------------|----------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------|
| **A. 客户端自主**（推荐） | 消费者以 ephemeral 实例注册到**注册中心**（独立服务名，如按 `group` 分组），实例间 5s diff 互相发现，分配在本地算 | 零新增 RPC                       | 复用 jaws registry naming 基础设施（[RegistryConfig](../../jaws-core/src/main/java/org/hongxi/jaws/config/RegistryConfig.java)）与现有租约围栏；一致性押在"排序后 cidAll/mqAll 对所有实例一致" | RocketMQ 4.x 客户端自主 rebalance              |
| B. broker 端权威          | `StoreService` 加成员心跳注册 + `queryAssignmentAsync`，broker 侧建一张仿 ConsumerLeaseStore 的内存成员表         | 加接口方法 + 成员表 + 序列化预热 | 与"租约已是服务端权威"叠加后收益有限，且把组协调状态从"无"引入"有一份内存账"                                                                                                                   | RocketMQ 5.x `queryAssignment` / Kafka KIP-848 |

**选 A**：分配是纯函数、位点与排他已在 broker 侧兜底，客户端自主不需要新的服务端协调状态，改动面最小。**代价与边界**必须写清：

- **direct 模式（`directUrls`）没有注册中心**，成员发现无从谈起 → 直连模式保持**整台独占**（一台实例把这台 broker 上自己订阅的全部队列都算下来，第二台在同一条队列上被拒），rebalance 只在注册中心模式生效；或退化为一层静态成员列表配置（`setStaticPeers(...)`），但静态列表不能容忍实例进出，意义有限，第一版不做。
- 订阅一致性成为硬前提：同组所有实例**必须声明完全相同的模板集合**，否则 `mqAll` 在不同实例眼里不一致，分配不收敛。这与 RocketMQ 4.x 要求组内订阅关系一致同规则，需写进类 Javadoc（可选加一层 group 级订阅指纹校验，非必需）。

## 4. 分配算法：纯函数，排序即协议

新增一个无状态分配器 `StoreAssignor.allocate(String group, String consumerId, List<QueueRef> mqAll, List<String> cidAll) → Set<QueueRef>`，纯函数、幂等。要点：

- **入参先排序**：`mqAll` 按 `(brokerName, topic, queueId)`、`cidAll` 按 `consumerId` 字典序各排一次。这两次 `Collections.sort` 是**协议正确性的一部分**，不是代码风格——只有排序对全员一致，"同一个队列只落进一个实例"才成立（论证见 [doc/mq/kafka-消费者rebalance精读.md §6 其一](../mq/kafka-消费者rebalance精读.md)）。
- **算法选型**：第一版给 `range`（按队列数均分，简单、可预测）；若要减少扩缩容时的迁移量再补 `sticky`/`consistentHash`。**注意** producer 侧的 `consistentHash` 钉扎队列→broker（[StoreMessage.toString](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreMessage.java)）是**发送路由**，与消费分配是两码事，别混用；消费侧 hash 聚簇此前压测已记录倾斜风险，做之前先看均衡度实测。
- 队列数少于实例数时必然有空实例——这是 Exclusive 队列模型的固有结果，与 Pulsar/Kafka "分区数即并行度上限" 同构，文档如实写明，不做过订阅补偿。

## 5. 认领落地：从"全有全无"到"部分认领"

改动最集中处，全在 [StoreConsumer](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)：

- **`claimLeases` 拆到队列粒度**：不再"整台 broker 全量认领、任一被拒整台回滚抛异常"，改为按 `allocate` 得到的 owned 子集逐队列认领；被拒（别的实例是 owner）就**跳过该队列、不回滚已认领的、不抛异常**——这台 broker 进入"部分 attach"状态。
- **`addBroker` 的 `startOffsets` 按 owner 裁剪**：只为本轮 owned 的队列问起点、起泵，非 owned 队列不建 `Subscription`。
- **让出（lose ownership）**：`active=false` → 先把 `deliveredOffset` 排水提交（复用 `drainDeliveredOffsets` 的单订阅版本）→ `releaseLeaseAsync`。**顺序不能反**——release 抢在尾部提交前落地会让那段进度被围栏静默吞掉（机理与实测见 store.md §7.3）。
- **接管被拒的等待窗口（仅 orderly）**：新 owner 认领时若旧持有者租约未到期（崩溃/分区场景），`claim` 返回 denied 且带 holder → 本轮拿不到，退避后重试，直到旧租约过期（默认 `consumerLeaseMillis=30s`）被 `claim` 的 CAS 抢下。优雅缩容靠 `release` 即时交接，几乎无空窗；**崩溃扩容的接管空窗 = 剩余租约时长**，这是租约语义自带的代价，与"到期先到先得、无 standby"的既有结论一致（store.md §7.1），rebalance 不改变它。**并发消费无此空窗**：不认领租约也就无需等它到期，崩溃接管只受"成员发现（注册中心认定下线）+ ≤ 1 个对账 tick"封顶——这正是本次租约收窄买到的主要收益（代价是收敛窗口内可能一次重复读）。
- **实测修正（本文写作时只量了中间那一段）**：空窗实际是**三段**——① 注册中心认定该成员已下线（ZK session timeout / Nacos 健康检查窗口，同进程测试里由主动 unpublish 压缩为 0，**未实测**）；② 旧租约的剩余时间；③ 新 owner 问到答案之前的轮询残余（≤ 1 名单 tick + ≤ 1 对账 tick）。②+③ 在 lease=3s / tick=5s 配置下实测 2.7s + 2.1s = 4.8s（三次连跑稳定），按默认 30s / 5s 外推约**半分钟**。③ 的存在是因为 `LeaseResult` 只带 `granted` / `holder`、**拒绝不带到期时间**，获知"已到期"的唯一办法是下一轮再问——所以缩空窗的唯一杠杆是缩租约，问得更勤不更早得知（除非给拒绝带上 `deadlineMillis`、被拒后按那个时刻挂一次性重试，可吃掉③，代价是一个 wire 字段 + 新 POJO 进序列化预热，尚未做）。

## 6. 收敛触发

rebalance 需要一个周期性/事件驱动的对账任务，跑在**单线程 `pumpExecutor`** 上（与 `refreshBrokers`、`renewLeases` 同串行点，天然串行化，无需额外锁）：

- **周期 tick**：慢档 20s 收敛一轮，发现 cidAll/mqAll 变化则进 1s 快档直到分配稳定（沿用 RocketMQ `RebalanceService` 的节拍口径，见 [doc/mq/kafka-消费者rebalance精读.md §6 对照表](../mq/kafka-消费者rebalance精读.md)；**此处措辞不准确，快档判据不是"发现变化"而是"算出的分配 ≠ 正在干活的队列集合"，以第 14.1 节的源码核实为准**）。**实施偏离（已认可）**：最终只落单一 5s 档，且与 broker 发现、成员发现同频、共用一个常量——稳定组的一轮对账**零 RPC**（owned 且已持有的队列什么都不问），分层省不下任何往返，只会多养一个调度任务。
- **事件触发**：`refreshBrokers` 拉到新/失 broker 后、`NOT_LEASED` 命中后、lease renew 被拒后，各触发一次即时重算，缩短收敛延迟。**实施偏离（已认可）**：只做了两处——名单变化与 `NOT_LEASED` 让位各触发一轮（后者顺手摘掉已死的订阅条目，不等下一个 tick）；broker 变化不触发（`addBroker` 本就按分配认领、`removeBroker` 只拆自己的），renew 被拒不触发（下一次 pull 必进 `NOT_LEASED`，那里已经触发）。
- 重算 = 拿当前 cidAll/mqAll → `allocate` → 与现存 `subscriptions` diff → 按第 5 节做认领/让出。**不做 stop-the-world**：只动 ownership 变化的那几路泵，其余继续跑；这正是 Kafka Eager→Cooperative 演进给出的方向（[doc/mq/kafka-消费者rebalance精读.md §3](../mq/kafka-消费者rebalance精读.md)）。

## 7. 一致性红线（照做则不回退任何现有保证）

| 关注点                             | 现状保证                                       | rebalance 后的要求                                                                                                                                                                                                 |
|------------------------------------|------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **Exclusive 不变量（仅 orderly）** | 一组一队列一个活持有者，第二个 attach 被拒     | 只在 `setOrderly(true)` 下保持——一队列仍只有一个 owner，只是 owner 在不同实例间迁移，租约围栏一字不改；**并发模式（默认）不再做此不变量**，收敛期允许同队列被两台各读（at-least-once）                             |
| **位点形状**                       | 单一 `group@topic@queueId -> long`，cumulative | 不变——rebalance 是队列在实例间搬移，不是多读者共享一个队列（两式都仍靠单一偏移）                                                                                                                                   |
| **僵尸推进（仅 orderly）**         | 非持有者 pull 回 `NOT_LEASED`、commit 被回退   | 只在有序模式下不变——换手由租约权威裁决，旧 owner 被围栏；并发模式 `exclusive=false` 无此围栏                                                                                                                       |
| **优雅停止顺序**                   | 先 drain 进度、再交资格                        | 仅在有序模式下适用（有租约需交还）：每条被让出的队列都先排水再 release，不能因 rebalance 批量让出而省排水；并发模式无 release，停机只排尾提交（drain 仍执行）                                                      |
| **成员/订阅一致性**                | 无（单实例不涉及）                             | 组内订阅集合必须一致，否则不收敛——升级为协议前提并写入 Javadoc；**同一红线：一个 consumer group 内 `orderly` 必须全员一致**，混用时并发实例（不认领、`exclusive=false`）会绕过有序实例的租约，独占与全局序同时塌陷 |

## 8. 语义与文档回归清单（已执行）

实现落地后，以下"明确不做 rebalance"的表述已同步改写；行号会随文档增删漂移，故按章节记：

- [StoreConsumer](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java) 类 Javadoc：原 "Deliberately absent vs RocketMQ consumer: rebalance" 段只留下"不做 Eager 那种全停暂停"；排他段改为队列粒度（含 direct 模式为何仍整台拒绝），新增**分配与对账段**（含崩溃空窗的三段量化）与**订阅一致性前提段**。[StoreService](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreService.java) 契约注释从"同组第二个消费者在 attach 被拒"改为**队列粒度排他 + 分配不一致只赔一次拒绝**，`claimLeaseAsync` / `releaseLeaseAsync` 的方法注释同步。
- [store.md](store.md)：§1 消费模型行、§7 的 broker 发现行与契约方法清单（顺带修正为十个方法、`pullAsync` 已带 group/consumerId）、§7.1 首句与"明确不做"清单、Exclusive 那一条（独占的对象从组改为队列）、§7.3 客户端段的认领形状、§7.1 末的"不做单元测试"范围（跨 broker 仍不做，同进程多实例现在做）、§10 用例账（41 → 59，新增四类）、§11 集群组织与订阅类型两行，全部改为指向新增的 **§7.4 客户端自主 rebalance**——实现形状、两处偏离、三段空窗实测均在其中。
- 相关 memory（"jaws-store 范围与消费模型"）里"适用边界仍是一组一实例"的口径已更新为队列粒度独占 + 客户端自主 rebalance；该 memory 现在的边界句写成 direct = 整台独占、注册中心 = 队列分片，两者同属 Exclusive。
- 全仓库 grep 确认 README 与其他文档无"一组一实例 / 不做 rebalance"残留。补三条当时漏记的：
  - 中文口径查干净了，`run-sample.sh` 里那句英文注释 `No rebalance by design: the single consumer instance drains both brokers` 靠 Step 7 改脚本时才暴露出来——只 grep 中文词表会漏掉英文残留；
  - "一组一实例"这个说法本身就带偏：它把 direct 的现象说成了订阅语义，读起来像 group 维度排他。文档与代码注释已统一改写成**整台独占 vs 队列分片**（口径见 [store.md](store.md) §7.1：租约键 `group@topic@queueId` 里从来没有"组内实例数"这一项）。
  - 改完一轮再 grep 仍有漏网：压测那条线把同一归因重复了三遍——[StorePipelineBenchmark](../../jaws-samples/jaws-sample-store/src/main/java/org/hongxi/jaws/sample/store/StorePipelineBenchmark.java) 的类 Javadoc、`Conf` 里那行注释、`startConsumers()` 的 Javadoc，外加 `run-sample.sh` 的 `GROUP` 说明行，现已补上队列限定，并把"靠租约围栏拒掉"据实拧成"在 `claim` 阶段就被拒"（围栏是第二道）。另需知道：本文件上面几条复盘里作为旧措辞引用的"一组一实例"是有意保留的，grep 会命中，不必当成残留。

## 9. 测试与演示

- **单测**：assignor 确定性（同输入同输出）与均衡度；双实例拆分队列不重不漏；扩容/缩容收敛到新平衡；崩溃→租约到期→接管窗口内 at-least-once（可重复、禁丢失）；让出队列的排水先于 release。**已落地**：4 个类 18 例（`StoreAssignorTest` 6 / `PeerDirectoryTest` 6 / `StoreConsumerMembershipTest` 3 / `StoreConsumerAssignmentTest` 3），全部跑在单 broker + LocalRegistry 上。"排水先于 release"没有直接断言顺序（无法观测），而是断言它的可观测后果——换手瞬间组位点等于已交付进度；若 release 抢跑，那里会留下一个缺口。监听器跑在 consumeExecutor 上，所以用例里的监听器**只记录不 assert**（异常会被 `onPullResult` 的 catch 吞成日志），重复投递靠计数器在主线程末尾断言。**租约收窄后补：**`StoreConsumerAssignmentTest` 新增一例 `aDeadMembersQueueIsTakenOverWithoutWaitingOnALeaseWhenConcurrent`（`setOrderly(false)`，断言全程租约表恒空、崩溃成员离开后幸存实例在一个对账 tick 内 adopt），既证并发接管不等租约，又锁定收敛窗口的 at-least-once 重复；旧有 3 例改为 `setOrderly(true)` 以保留它们本就在测的租约接管语义。当前用例总数以 [store.md §10](store.md) 为准。
- **回归**：单实例路径（现有 41 用例语义不变），尤其同组第二个实例现在"抛异常"要改成"第二个实例只领空的那部分或什么都不领"——`StoreOffsetRpcTest` 里"同组第二个 `start()` 被拒"这条断言需按新语义重写（不再是异常，而是拿不到队列）。**实况与此处预判不同**：那条断言跑的是 direct 模式，无名单可依，"第二台 `start()` 抛异常"在新语义下仍然正确，因此**保留而未改**（它现在守的是 direct 模式的旧口径）；"只领自己那份"的形状改由 `StoreConsumerAssignmentTest` 从注册中心一侧守。其余 41 例语义未动。**口径改写那轮的补充**：这条断言语义确实留到今天，但名字与注释都已按队列维度改写——`concurrentConsumerOfSameGroupIsRejectedAtAttach` → `concurrentConsumerOfTheSameQueueIsRejectedAtAttach`，javadoc 亦写明被守的单位是队列、同组不同队列各自 Granted。**租约收窄再轮**：该例因只守有序排他，已重命名为 `secondOrderlyConsumerOfTheSameQueueIsRejectedAtAttach`，并给消费者 `setOrderly(true)`；另新增 `twoConcurrentConsumersOfTheSameQueueAreBothServed`（`setOrderly(false)`）锁定并发同队列两台都被服务的新语义。
- **演示**：`run-sample.sh store-cluster` 增加多 consumer 变体，验证两实例把双 broker 的队列切开分食、总收不重不漏。**已做**（Step 7）：`CONSUMERS` / `QUEUES` 两个环境变量把同一条命令参数化，`./run-sample.sh store-rebalance` 就是 `CONSUMERS=2` 的别名。实测（双 broker × 每台 4 队列，COUNT=1000 分两批，中间 SIGTERM 掉第二台）：两台各自报"2 of 2 assigned queue(s) claimed"、名单从 `[c1, c2]` 变成 `[c1]` 后幸存台连打四条 `Rebalance adopted`（其中两条从同伴位点 125 续读），两台键集合合并 `total=1000 distinct=1000`，实例终值 750 / 250，脚本以此三条断言打 PASSED / 失败退出。细节见 [store.md §9](store.md)。

## 10. 实施落点清单（已落地，方法名以实现为准）

- 新增 `StoreAssignor`（纯函数分配器，range 优先）——已落地，包私有，入参 `QueueRef(brokerName, topic, queueId)` 直接就是租约表的键，分配结果落地无需再映射
- [StoreConsumer](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)：`claimLeases`/`addBroker`/`startOffsets` 从 broker 全量重组为队列粒度部分认领（实际拆分：`allocateOver` 算分配、`templatesOn`/`ownedTemplates`/`expandOnto` 按 owner 裁剪展开、`claimLeases` 只领候选集并回被拒项）；新增 `rebalance()` 对账任务挂 `pumpExecutor`；让出路径复用 `drainDeliveredOffsets` 单订阅版——已落地，接管叫 `adopt`、让出叫 `handBack`（**不叫 `yield`**：它是 Java 14+ 受限标识符，方法能定义但无法裸调用）
- 成员发现通道：注册中心模式下把消费者注册为 ephemeral 实例（新服务名，按 group 分），`refreshBrokers` 旁挂一个 `refreshPeers` 填 `cidAll`（direct 模式不参与）——已落地为 `PeerDirectory`，且**两处不在清单里**：它得握住一个 loopback 端口当身份（注册中心按 ip:port 区分实例），而 LocalRegistry 不按 group 键、需额外按 URL 参数过滤才隔离得动
- （可选）若选 broker 端路线 B：[StoreService](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreService.java) 加只读 `queuesForTopicAsync` 或成员查询、[StoreBroker](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreBroker.java) 加成员表并把新 wire POJO 纳入序列化预热——**未做**，路线 A 不需要；崩溃接管用例也不依赖它（靠本地注册中心）
- 清单外新增：`StoreConsumer` 一个包私有 `crash()` 钩子（幂等），为的是能把"已投未交"与"租约仍挡人"这两个状态保留给崩溃接管用例观测——`shutdown()` 会把它们抹干净
- 演示侧（Step 7）：`cmd_store_cluster` 按 `CONSUMERS` / `QUEUES` 参数化，多实例时走 soak 变体（`-Dexpected=0 -DprintKeys -DconsumerId`）、发送分两批并在中间 SIGTERM 一台，末尾用键集合做三条断言；`store-rebalance` 只是 `CONSUMERS=2` 的别名入口。sample 侧相应补：消费者 `-Dqueues` / `-DsoakSeconds` / `-DprintKeys` / `-DconsumerId` 与一个 SIGTERM shutdown hook（演示要走的正是 graceful release 那一条路径），生产者 `-Dstart` / `-Dqueues`
- 文档：第 8 节全清单——已执行

## 11. 放开之后仍要守住的边界

本文最初的答案是"默认不做"（原标题：为什么默认仍不做）。实施之后，那条判断里仍然成立的部分留下，被实测替掉的部分改口：

1. **多实例不是免费的，也不再是必需的条件**：当初担心的三件复杂度全部落地——成员通道（一个新类 + 一个握在手里的 loopback 端口 + 一份 last-good-list 兜底）、分配收敛（一个 5s tick，让出那一路付两个阻塞往返）、崩溃接管空窗（三段，默认配置约半分钟）。收益只有一条："不动队列布局也能加消费者"。所以**单实例够用的部署没有理由开多实例**，而且加了实例也不会让任何一条队列变快——并行度上限仍是队列数（第 4 节），这是 Exclusive 队列模型的固有形状，不是本轮省略。位点形状也没变：单一 cumulative 偏移仍只对一个读者有意义，rebalance 只是把这个读者在实例间搬移。
2. **要真正的队列内并行（Shared/Key_Shared），rebalance 不是第一步**：那要先有"一条消息一个 ack"的契约，位点形状本身要重做——属另一档需求，本文不覆盖。
3. **机制原理已沉淀**：三代协议演进、客户端自主 vs 服务端分配、stop-the-world 的拆除路径，都在 [doc/mq/kafka-消费者rebalance精读.md](../mq/kafka-消费者rebalance精读.md)，本文只留"落到 jaws-store 这份代码上具体动哪几处"，不复述通识。

## 12. 落地后与 RocketMQ 客户端自主 rebalance 的剩余差别

第 11 节回答的是"值不值得开多实例"，本节回答的是"开起来之后与 RocketMQ 还差在哪"。对照基准是 RocketMQ push 消费者的**客户端分配路线**（`RebalanceImpl.rebalanceByTopic`，即 `clientRebalance(topic)` 为真的那一条），不是 5.x 的 broker 端分配，也不是 pop。两侧结论分别以本仓库代码与本地 RocketMQ checkout 的源码为准，行号会漂，故只记类名与方法名。

### 12.1 已经等价的部分（先钉住基线，后面只写差别）

- **分配结果逐队列等价**：RocketMQ 侧 `rebalanceByTopic` 对 `mqAll`/`cidAll` 各 `Collections.sort` 一次再调 `AllocateMessageQueueAveragely.allocate`；`MessageQueue.compareTo` 是 `(topic, brokerName, queueId)`，而策略本就是**按 topic 逐个调用**，所以传进策略的列表在 topic 段内就是 `(brokerName, queueId)` 序——与 [StoreAssignor](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreAssignor.java) 的全局 `(brokerName, topic, queueId)` 规范序 + 只按 topic 分组平铺所得的那一条同序。切分公式（`mod = mqAll.size() % cidAll.size()`、前 mod 个成员多拿一条、段连续）与它的 `averageSize/startIndex` 算术同解，连两式边界都一致："实例数 ≥ 队列数时每员一条、尾部空转"（RocketMQ 的 `averageSize = 1` 分支）与"self 不在 cidAll 则领空"（`AbstractAllocateMessageQueueStrategy.check` 返回 false）。这就是 [store.md §7.4](store.md) 那句"平铺 + 只按 topic 分组与它完全同形"的核实依据，也是第 4 节把两次排序定为协议而非风格的理由——两边的排序结果本就一致。
- **换手次序等价**：`updateProcessQueueTableInRebalance` 同样是**先 drop 掉不在本次结果里的队列、再 add 新增的**；drop 走 `RebalancePushImpl.removeUnnecessaryMessageQueue`，先 `offsetStore.persist(mq)` 落位点再摘表（顺序消费还要 `consumeLock.writeLock().tryLock(500ms)` 抢到才敢摘，抢不到就本轮不摘、下一轮再来）。与第 5 节"让出前先排水、排水先于 release"同形，第 6 节的"不做 stop-the-world"也与它一致——RocketMQ 本来就没有 Kafka Eager 那种全组屏障。

### 12.2 jaws 更硬的一边（RocketMQ 没有的保证）

1. **排他强度（仅有序模式）**：租约收窄后这条不再普遍成立——**只有 `setOrderly(true)` 时** jaws 的队列租约把所有消费都框住一组一队列一持有者（`pullAsync`/`commitOffsetAsync` 带 `group + consumerId` 且 `exclusive=true`，非持有者被围栏：`NOT_LEASED` / commit 原样回退），视图分裂时只赔一次拒绝、不会两路同拉（实测 `total=1000 distinct=1000`，[store.md §9](store.md) 末）。**并发消费（默认）与 RocketMQ 同形**：无服务端排他，各实例输入快照不原子，同一队列被两台各拉一份是设计代价，靠位点单调与业务幂等吸收（[kafka 精读 §6 其一](../mq/kafka-消费者rebalance精读.md)）——即 RocketMQ 也只有顺序消费才申请 broker 队列锁（`lockBatchMQ`，broker 侧 `RebalanceLockManager`）。所以这一条从"jaws 普遍更强"降为"orderly 下更强、并发下持平"。
2. **僵尸不能推位点（仅有序模式）**：RocketMQ 并发模式无围栏，被分区的旧消费者仍可继续 pull 与 commit；jaws **有序模式**的换手由租约权威裁决，旧 owner 的在途 pull/commit 一律被拒（第 2 节"换手安全"行）。并发模式 `exclusive=false` 不入此围栏，被分区的旧实例仍能读到并推位点——与 RocketMQ 并发消费同样无围栏。这是 jaws 在有序档位保留的一条，非普遍不变量（第 2 节"换手安全"行仅在 `setOrderly(true)` 下成立）。
3. **名单来源与成本**：RocketMQ 的 `MQClientInstance.findConsumerIdList(topic, group)` 按 topic 从路由里挑**一台 broker** 问 `GET_CONSUMER_LIST_BY_GROUP`，答案是那台 broker 心跳表里的成员——实例间路由视图不一致就会算出两份名单，且每轮每 topic 一次 RPC；jaws 的 [PeerDirectory](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/PeerDirectory.java) 走注册中心，一份组级 roster 覆盖全部 broker，与 broker 完全解耦，稳定组一轮对账**零 RPC**（第 6 节末）。一致性的押注对象不同：心跳表 vs 注册中心。
4. **名单查不到时的形状**：RocketMQ 只 warn（`get consumer id list failed`）并跳过本轮该 topic 的分配，`processQueueTable` 原样留着；jaws 沿用 last-good list 且自身恒在名单内（`members()` 里必加 `consumerId`）——一份略旧的名单仍全员一致，一份突然缩小的名单才会让每台以为独苗。
5. **成员身份可钉住**：RocketMQ clientId = `ip@instanceName@unitName@时间戳`，进程重启即换身份 → 全员切分重排；jaws 的 `setConsumerId` 允许运维给定（相当于 Kafka 静态成员 `group.instance.id` 那一档），滚动重启的迁移量可控。
6. **名单去重**：RocketMQ `Collections.sort(cidAll)` **不折叠**，一台被列两次会同时带偏索引与 `cidAll.size()`；jaws 先 `LinkedHashSet` 折叠再排序（`StoreAssignorTest` 守着）。第 4 节说"两次排序是协议"，jaws 比它多守一步。

### 12.3 jaws 更弱的一边

1. **mqAll 是声明出来的，不是发现来的**：RocketMQ 从 NameServer 路由拿 `readQueueNums`（队列数是 broker 侧 `TopicConfig` 的元数据），路由刷新后由 `MQClientInstance` 回填 `DefaultMQPushConsumerImpl.updateTopicSubscribeInfo` 进 `topicSubscribeInfoTable`——加队列、加 broker 都会自动进名单；jaws 的 `expandOnto` 拿 `subscribe(topic, queueId)` 模板 × 可见 broker 做笛卡尔积，broker 侧既无 per-topic 队列数元数据、也无队列清单查询（第 10 节路线 B 整条未做）。代价：**加队列要改组内每一台的配置**，而且一台 broker 上"比声明更多的队列"永远看不见——这正是第 3 节把订阅一致性升级为硬前提的根因。
2. **没有推送，只有轮询**：RocketMQ 除 20s 慢档 / 未收敛退 1s 快档（`RebalanceService`，两个值都可 sys prop 覆盖）之外，还有 **broker 主动推送**——成员注册/摘除触发 `ConsumerGroupEvent.CHANGE` → `Broker2Client.notifyConsumerIdsChanged` → 客户端 `ClientRemotingProcessor.notifyConsumerIdsChanged` 收到即 `rebalanceImmediately()`，另有心跳通道激活成功后的一次触发；jaws 单一 5s 常量管三件事，事件触发只有两处（名单变化、`NOT_LEASED` 让位），**没有任何服务端→客户端通道**。第 6 节"只落单一 5s 档"那条偏离在此显形：零 RPC 换来的是成员变化最坏晚一个 tick 才被看见。
3. **崩溃接管赔的是空窗而不是重叠**：RocketMQ 靠连接生命周期摘成员（`ConsumerManager.onChannelDestroy` / `scanNotActiveChannel`）并推送同伴，队列下一轮就被接手；jaws 必须等租约到期，空窗 = 剩余租约 + ≤1 名单 tick + ≤1 对账 tick，默认 30s/5s 外推约半分钟（第 5 节末三段实测）。两种账各付各的：它买的是第 12.2 节第 1、2 条。
4. **拒绝不带到期时间**：RocketMQ 新增队列抢不到锁会直接 `rebalanceLater(500)` 挂一次延迟重排（`RebalanceImpl` 的 `!allMQLocked` 分支），且客户端能自行判锁是否已失效（`ProcessQueue.isLocked` + `REBALANCE_LOCK_MAX_LIVE_TIME` 30s）；jaws 的 `LeaseResult` 只带 `granted`/`holder`，获知"已到期"的唯一办法是下一轮再问，所以问得更勤也不会更早得知——缩空窗只能缩 `consumerLeaseMillis`（第 5 节末记的 `deadlineMillis` 方案仍未做）。
5. **无人校验订阅一致性**：RocketMQ 的订阅关系本身注册在 broker 的 group 信息里，pull 携带 `subVersion` 与表达式，落后就回错（`PullMessageProcessor` 的 `SUBSCRIPTION_NOT_EXIST` / `SUBSCRIPTION_NOT_LATEST` 分支）；jaws 没有协调者故无人能发现不一致（第 3 节末），只表现为 WARN 与"某些队列永远没人领"，视图长期分裂时在"被拒—重试"里空转且不熔断。
6. **只有一刀切的分配策略**：RocketMQ 有 6 个内置实现可构造注入（`AllocateMessageQueueAveragely` / `AveragelyByCircle` / `ConsistentHash` / `ByMachineRoom` / `MachineRoomNearby` / `ByConfig`）；jaws 只有一个包私有 range-AVG，不可插拔、不可配，于是没有粘性档（成员数一变就重排整个 topic 的段边界）也没有就近档（同机房优先连概念都没有）。
7. **失败批次没有承接面**：RocketMQ 的 `RECONSUME_LATER` 走 `%RETRY%group` topic 重投（次数上限默认由服务端定，客户端 `maxReconsumeTimes = -1` 即不覆盖），超限进 DLQ，顺序消费还能 `SUSPEND_CURRENT_QUEUE_A_MOMENT` 原地挂起，且 `doRebalance` 把这些重试 topic 一起纳入分摊；jaws 的 `MessageListener` 无返回枚举，抛异常只 WARN、`deliveredOffset` 不动，但下一批成功提交会把它盖过去（无 retry/DLQ，队列换手以外的"没做成"无人接）。
8. **对账与泵共用一个串行点**：RocketMQ 的 rebalance 在独立线程，drop 只置 `pq.setDropped()` 标记，不等在途批次；jaws 的 `rebalance()` 挂在唯一的 `pumpExecutor` 上（这正是"无需额外加锁"的前提），让出那一路要付两次阻塞往返（各 2s 上限）——最坏卡住本实例全部泵两个往返，[store.md §7.4](store.md) 已记这笔账。
9. **没有持有关系查询面**：RocketMQ 的 admin 能看组内连接与逐队列进度（`fetchConsumeStats`、consumer connection list）；jaws 无 metrics（store.md §11「可观测」行），谁持有一条队列只能从日志与 `NOT_LEASED` 反推，被拒原因也只落在日志分级上（holder 在不在名单 → WARN/DEBUG）。视图分裂这类异常只能捞日志。
10. **direct 模式不参与**：无 roster → `rebalance()` 直接短路，退回整台独占 + attach 抛 `IllegalStateException`。RocketMQ 没有这个降级形状（push 消费者必须有路由），所以这一条是第 3 节首条边界的延续，不是回归。

### 12.4 整档未做（另一档需求，不是本轮省略）

1. **广播消费**——`messageModel` 轴的另一半（RocketMQ 广播模式下 `rebalanceByTopic` 只把全部队列直接铺进 `processQueueTable`，不进分配函数，位点落在客户端 `LocalFileOffsetStore`）。jaws 只取 Exclusive 一值，见 store.md §7.1 的位点形状论证与 §1「明确不做」。
2. **服务端分配**——RocketMQ 5.x 的 `clientRebalance(topic)` 返回 false 即走 `getRebalanceResultFromBroker` → `queryAssignment` RPC，由 broker 统一算并把每队列 mode（PUSH/POP）带回来；本文第 3 节选了路线 A，路线 B 连只读的队列清单查询都没加。
3. **Pop / 共享消费**——RocketMQ 的 pop 模式不追求独占，队列不再"归属"某台，rebalance 这个概念被消解掉一半（[kafka 精读 §6 其二](../mq/kafka-消费者rebalance精读.md)）；jaws 要到那一步先得有"一条消息一个 ack"的契约，位点形状本身要重做（第 11 节第 2 条）。
4. **队列内并行度**——一队列一持有者 + 一持有者一在途 pull，并行度上限恒等于队列数，加实例不会让任何一条队列变快（第 11 节首条；形状出自位点而非漏配参数，见 store.md §7.5）。
5. **粘性 / 迁移量 / 就近**——第 4 节点名的 sticky、consistentHash 两档均未做，机房就近同理；换这些只动 `StoreAssignor` 的切那一步，成员通道与租约都不用改。
6. **重试与死信 topic 参与分配、位点过期清理、消费暂停恢复**——属 store.md §1 与 §11 已记的整档缺口，rebalance 不改变它们的缺失状态。

要再缩差距，最便宜的是两条：① broker 加一个只读队列清单查询，把 `mqAll` 从"声明"改成"发现"，顺带拆掉订阅一致性前提的根因（即本文适用范围里那句"至多加一个只读的队列清单查询"、第 10 节路线 B 里的 `queuesForTopicAsync`）；② `LeaseResult` 的拒绝带上 `deadlineMillis`，被拒后按那个时刻挂一次性重试，吃掉崩溃空窗的第三段。两条都在前文记过，都未做。

## 13. 重复消费的两条根因，以及它们各自怎么结束

第 7 节的红线表回答的是"照做则不回退任何现有保证"，但没有正面对答使用方一定会问的那句：**rebalance 之后到底会不会重复消费、重复从哪来、什么时候停**。会，而且来源有两条，互不相干，各自结束方式不同，两条都受"后续修订"那次租约收窄的影响。

### 13.1 根因一：尾批还没提交到 broker（换手那一刻）

| 环节            | 形状                                                                                                                                                                         | 后果                                                                                                                                                                                                      |
|-----------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 提交节拍        | 每批一次 fire-and-forget，且注册在 listener 返回之后（`onPullResult` 的 FOUND 分支：先 `deliveredOffset = nextOffset`，再 `commitOffset(..., increaseOnly=true)`，不等回执） | broker 上的权威位点常态落后一个往返——[store.md §7.3](store.md) 的探针实测 12 轮端到端里 **12 轮**收尾时 `committedOffset < deliveredOffset`，差 1~7 条                                                    |
| 新 owner 定起点 | `adopt` 先 claim 再 `queryOffsetAsync`，问到的是**已提交**那个值                                                                                                             | "已投递给 listener 但回执未被观测到"那段被重放一次；崩溃接管用例把它钉成断言，实测重复恰为 1 条（[store.md §10](store.md) 的 `StoreConsumerAssignmentTest`）                                              |
| 崩溃 vs 停机    | `crash()` 有意既不 drain 也不 release                                                                                                                                        | 重放的是"已拉未投 + 已投未交"整段，差值是一个批次而不是一条                                                                                                                                               |
| 顺序反了        | release 抢在尾批提交前落地                                                                                                                                                   | 结果是**丢**不是重：那段进度被围栏静默吞掉，一条日志都不留（[store.md §7.3](store.md) 人为颠倒实测 20 轮里 11 轮永久停在小值）。先 drain 后 release 正是把"丢"换成"重"，是 at-least-once 的取向，不是疏漏 |

想再压这一条，杠杆只有两个：收紧提交节拍（现在是每批一次往返、不等回执），或者引入"一条消息一个 ack"的契约——后者要重做位点形状，属第 11 节第 2 条那一档，不在本文范围。

### 13.2 根因二：收敛窗口内两台同读一条队列（并发模式专属）

与位点提交无关，出在**读**那一侧：无协调者 → 各实例手里的 `cidAll`/`mqAll` 是各自某一瞬间的快照，两份快照不原子，同一条队列能在一个 tick 内被两台同时展开订阅，各自从同一起点 pull、各自提交。`increaseOnly` 取 max 只保证位点不回退、不消除重复本身——所以这一条不能靠"提交得更勤"来治。

| 模式                                 | 重复来源    | 同队列两台同读                                                                                                                   |
|--------------------------------------|-------------|----------------------------------------------------------------------------------------------------------------------------------|
| 并发（默认，等价 RocketMQ 集群消费） | 13.1 + 13.2 | 会发生，是设计代价，靠位点单调与业务幂等吸收（第 12.2 节第 1、2 条）                                                             |
| 有序 `setOrderly(true)`              | 只有 13.1   | 被租约围栏挡成"最多赔一次在途批次的投递"，且那批的 commit 原样回退，组位点不会被推到新 owner 没读过的地方（第 7 节"僵尸推进"行） |

优雅 SIGTERM 那轮实测不重不漏（`total=1000 distinct=1000`，[store.md §9](store.md) 末）。租约收窄之后这条结果仍成立，但**成立的原因换了**：并发路径上它靠的是"先 drain 尾批、再退出名单"的交接次序，而不是服务端围栏——第 12.2 节第 1 条把它当作围栏证据引用时，读的是租约无条件启用的那一个形状。

### 13.3 第二条是怎么自己结束的

结束点是"两台的输入趋于同一份"，链路上四步：

1. **输入同源**：`cidAll` 来自注册中心那一份组级 roster（`PeerDirectory.members()`），broker 集合来自同一个注册中心的 diff，各台问的是同一份数据——视图不一致只是两份快照之差，不是持久分歧。这是第 4 节把"两次排序"定为协议而非代码风格的理由：输入一致，纯函数 `allocate` 的输出必同，重叠自然消失。
2. **触发不等 tick**：`refreshPeers` 发现名单变了就立刻派发一轮 `rebalance`（第 6 节"事件触发"里保留的两条之一）；tick 只兜没有事件会宣告的变化（第 14 节）。
3. **输家硬停手**：`rebalance` 的让出分支发现某条 active 订阅不在本轮 `owned` 里 → `handBack` → `active=false` → 条目从 `subscriptions` 摘除。`active=false` 是收口点：`onPullResult` 首行即 return，在途那次 pull 回来后**既不投递、也不提交、泵不再 re-arm**。重复停在这一轮对账里，不是靠超时慢慢淡出。
4. **不振荡**：owned 里已持有的队列 `subscriptions.containsKey` 就跳过（一个 RPC 都不发）；同一 pass 内先让出后接管，本机挪走的队列赢家下一轮就能拿到。

所以重复的量有上界：**≤ 1 个名单 tick + ≤ 1 个对账 tick**（默认同一个 5s 常量、同频），再加上 13.1 那个尾批差值。"不需要任何修复机制"是这套收敛的结构性好处：每轮从当前可见视图重算而不是与上次意图 diff，于是慢一拍、半路崩、事件与 tick 撞车三种意外都由"再算一遍"吸收。

### 13.4 唯一不收敛的例外

输入永远不会趋同的情形只有一类：**组内订阅模板不一致** → 各台的 `mqAll` 本身就不同，纯函数再确定也算不出同一份答案。没有协调者，故无人能发现不一致（第 3 节末），表现是某些队列永远没人领 + 被拒与重试空转且不熔断；并发模式在服务端不留任何痕迹（不认领、`exclusive=false` 不入围栏），连"被拒"这个信号都没有。次要的一类是某台长时间连不上注册中心、只能沿用 last-good list（`currentMembers()` 在名单为空时答"只有自己"）——一份略旧的名单仍全员一致，一份突然缩小的名单才会让那台以为独苗。两者分别记在第 12.3 节第 5 条与第 12.2 节第 4 条。

## 14. 谁在定期 rebalance，以及"视图没变能不能跳过一轮"

### 14.1 RocketMQ 侧的核实

对照基准仍是本地 RocketMQ checkout（口径见第 12 节引言），只记类名与方法名。`RebalanceService` 是一条独立 `ServiceThread`（挂在 `MQClientInstance` 上，同进程多个 group 共用这一条，因为 `doRebalance` 遍历的是 `consumerTable`），主体三行：`waitForRunning(realWaitInterval)` → `doRebalance()` → 按返回值换档。两个参数都是 sys prop：`rocketmq.client.rebalance.waitInterval` 默认 20000，`rocketmq.client.rebalance.minInterval` 默认 1000。

**这里要修正本文第 6 节那条节拍描述**：进 1s 快档的判据不是"发现 cidAll/mqAll 有变化"，而是 `RebalanceImpl.doRebalance` 返回 `balanced == false`，其定义是 `allocateResultSet.equals(getWorkingMessageQueue(topic))` 不成立——"算出来的那套"与"正在干活的那套"（`processQueueTable` 与 `popProcessQueueTable` 里未 dropped 的）不相等。

| 情形                                                                                            | `balanced`                   | 下一轮                                            |
|-------------------------------------------------------------------------------------------------|------------------------------|---------------------------------------------------|
| 刚搬完队列（`changed == true`），工作集已等于分配集                                             | true                         | 仍 20s                                            |
| 有序锁没抢到导致 drop 拆不掉、add 失败、`pause` 中、5.x `queryAssignment` 返回 null 或 RPC 抛错 | false                        | 1s；有序另有 `!allMQLocked → rebalanceLater(500)` |
| 路由里没有该 topic（`mqSet` 空）、名单查不到（`cidAll` null）                                   | **true**（只 warn 后 break） | 20s——查不到名单不追平，纯等下一轮                 |

`minInterval` 还兼作**节流下限**：距上次 rebalance 不足 1s 时按 `realWaitInterval = minInterval - interval` 补齐，防止事件风暴打满 CPU。5.x 的服务端分配路线（`clientRebalance(topic)` 为假 → `getRebalanceResultFromBroker`）复用**同一条线程、同一个节拍**，只是把本地算换成一次 RPC——所以"定期"这一条与路线选择无关。

### 14.2 事件触发（不等 tick 的 wakeup）

定时只是兜底，成员变化主要靠这几条 `MQClientInstance.rebalanceImmediately()` / `rebalanceLater(...)` 唤醒：broker 主动推送 `notifyConsumerIdsChanged`（`ClientRemotingProcessor`）、`start()` 首次心跳成功、与某台 broker 的 channel 重新激活后（`onChannelActive` → 发心跳成功即唤醒）、有序队列没全锁住时的 `rebalanceLater(500)`、以及拉取时发现队列已被 drop、补交位点后那一轮。第 12.3 节第 2 条"没有任何服务端 → 客户端通道"说的就是这一组里 jaws 只剩两条，且都由客户端自己观测。

### 14.3 jaws 侧实况：上游有 diff，`rebalance()` 本身没有

| 位置               | 有无变化检查                           | 判据                                                                                                |
|--------------------|----------------------------------------|-----------------------------------------------------------------------------------------------------|
| `refreshPeers()`   | 有                                     | `!fresh.equals(cidAll)` → 才替换 `cidAll`，并额外派发一轮对账                                       |
| `refreshBrokers()` | 有                                     | `!brokers.containsKey(address)` / `!discovered.contains(address)` 的集合 diff，只对新增与失联付动作 |
| `rebalance()`      | **无**，每轮无条件 `allocateOver` 重算 | 故意的，见 14.4                                                                                     |

### 14.4 为什么不能加"视图未变即跳过"

有一类工作恰好是**视图一字未变但仍须再问**：有序模式下某条队列算给自己、`adopt` 的 claim 被拒（旧持有者租约未到期）。租约到期没有任何事件会宣告（`LeaseResult` 只带 `granted`/`holder`，第 12.3 节第 4 条），唯一的得知办法是下一轮再问一次——`start()` 里注册这个 tick 的注释写的就是这件事："to cover what no event announces: a crashed peer's lease lapsing quietly"。加了这道守卫，崩溃成员离开后名单不再变化，接管窗口就**无上界**。第二个理由是幂等自愈的前提：正因每轮重算而非 diff 上次意图，才不需要 pending 表与退避序列；缓存一份"上次算出的分配"等于引入第二个真相源，它一旦漏更新就永久漏领。

### 14.5 稳态开销已经被隐式 diff 消掉了

循环体里的判据本身就是 diff：接管侧 owned 中每条队列先查 `subscriptions.containsKey(key)`，已持有就 continue；让出侧 active 且仍在 owned 的订阅什么都不做。于是稳定组一轮**零 RPC**（第 6 节末那条偏离判断的实测依据），剩下的只是纯 CPU——两次排序加按 topic 分组（对队列数线性）、一个 `byName` map、每条订阅拼一次 key 字符串，几十个队列摊在 5s 节拍上可忽略。也就是说"跳过真正的 rebalance 逻辑"想买的东西，现在基本已经免费拿到了。

### 14.6 真要加守卫，正确判据是 outstanding 而不是视图指纹

不是"名单/broker 集合变没变"，而是"`owned` 里有没有不在 `subscriptions` 里的队列"：outstanding 为空、且没有越界的 active 订阅 → 本轮无事。这个判据语义上站得住（14.4 那条被拒待重试的队列正是 outstanding，所以崩溃接管不会被误跳），但要它精确就得区分"claim 被拒"与"claim 超时未答"两种失败形状——后者在 `adopt` 里只留一条 warn、不留状态，于是又要新增一份 per-queue 的 outstanding 记录，仍是第二个真相源。**结论：不值得做**，省下的是稳态几微秒 CPU，赔上的是"一轮崩在半路只损失一轮"这条简单性。
