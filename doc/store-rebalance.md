# jaws-store 消费者 Rebalance 设计（方案记录，未实施）

> **状态**：本文是设计方案记录，代码保持现状未改动。现状是 Exclusive 订阅、一个 group 只跑一个消费实例、并行度来自队列数（多 master 分片）、排他由 broker 端租约强制——**明确不做 rebalance**（见 [jaws-store.md §7.1](jaws-store.md)）。本文只描述"若要支持一个 group 多实例并行消费，最小落地形状与取舍"，机制原理不重复，凡涉及一律回链既有章节与 [doc/mq/kafka-消费者rebalance精读.md](mq/kafka-消费者rebalance精读.md)。
>
> **适用范围**：只动消费侧 [StoreConsumer](../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java) 的认领/展开/拆停逻辑，外加一处成员发现通道；**不改存储内核、不改写路径、不改 `StoreService` 现有七个方法的语义**（至多加一个只读的队列清单查询）。rebalance 不改变订阅类型：一个队列仍只有一个持有者，位点仍是单一 cumulative 偏移——它是"把队列集合分摊给多个实例"，不是 Pulsar 的 Shared / Key_Shared（那两式需先引入逐条 ack 契约，见 jaws-store.md §7.1 位点形状论证）。

## 1. 动机与卡点

单实例消费跟不上生产速率时，Exclusive 模型下唯一的扩容手段是加 broker 分片（把队列铺到更多 master 上），不能在**不动队列布局**的前提下加消费者。rebalance 要买的就是这个：同一组 `(topic, queueId)` 集合不变，多个实例把它切开分食。

真正的卡点只有一个，而且它不在分配算法上——分配是 [doc/mq 精读](mq/kafka-消费者rebalance精读.md) 已经讲透的纯函数。卡点是**成员名单从哪来**：

| 事实 | 代码位置 | 后果 |
|---|---|---|
| 消费者之间互不知晓，broker 也不知道某个 group 里有几个活实例 | [StoreConsumer.claimLeases](../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)、[ConsumerLeaseStore](../jaws-store/src/main/java/org/hongxi/jaws/store/ConsumerLeaseStore.java) | 没有 `cidAll`，任何分配函数都无从算起 |
| 队列集合来自静态 `subscribe(topic, queueId)` 模板，`queueId` 由消息自带、首次写时惰性建队列 | [StoreConsumer.subscribe](../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)、[StoreMessage](../jaws-store/src/main/java/org/hongxi/jaws/store/StoreMessage.java) | `StoreConfig` 无 per-topic 队列数概念（全模块 grep `queueNum/queueCount` 零命中），`mqAll` 只能靠"同组实例声明同一份模板"约定，或新增一个只读队列清单查询 |
| 认领是 broker 粒度全量、任一队列被拒就整台回滚并抛 `IllegalStateException` | [StoreConsumer.claimLeases L412-L437](../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java) | 现语义是"抢不到全部就不 attach"，与 rebalance 要的"只领自己那份"正相反，必须改成队列粒度部分认领 |

其余部分反而已经是现成的地基（下一节列），所以这项工作比看上去小：**难的那半（队列粒度排他、位点权威、换手围栏）早已就位，缺的那半（成员发现 + 分配 + 部分认领）是薄的。**

## 2. 已有地基 vs 缺口

| 维度 | 已就位（rebalance 直接复用） | 还缺（本次要补） |
|---|---|---|
| 排他粒度 | [ConsumerLeaseStore](../jaws-store/src/main/java/org/hongxi/jaws/store/ConsumerLeaseStore.java) 键即 `group@topic@queueId`，本就是队列粒度——分配结果落地无需新协议，`claim`/`release` 就是 apply 动作 | 认领入口从 broker 全量降到队列粒度 |
| 拆停粒度 | 每 `(broker, queue)` 一连接一泵，`subscription.active` 单队列开关，位点键 `brokerName@topic@queueId` | 泵/订阅按 owner 集合展开而非"全 broker 展开" |
| 接管路径 | `NOT_LEASED` 分支已实现 reclaim-or-stand-down（[StoreConsumer.onPullResult L703-L727](../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)） | 无（到期接管逻辑现成） |
| 换手安全 | 位点权威在 broker、`increaseOnly` 提交、租约围栏僵尸、先 commit 后 release 的排水顺序（[drainDeliveredOffsets](../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)，机理见 jaws-store.md §7.3） | 无（交接正确性保护现成） |
| 调度串行点 | `refreshBrokers` 已跑在单线程 `pumpExecutor` 上，与泵 re-arm 天然无竞态（[StoreConsumer L611-L638](../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)） | rebalance 任务挂同一串行点即可 |
| 成员发现 | 注册中心 5s diff 已能列 broker 地址（`discoveryReference...getCluster().getReferences()`） | **消费实例自身的注册与列举**——心跳注册与 broker 端 `cidAll` 仍未实现（见 memory 口径） |

## 3. 成员发现：两条路线与选型

rebalance 的第一块基石是让每个实例拿到 `cidAll`（组内活跃成员名单）。两条路与 Kafka/RocketMQ 的分叉同构（对照见 [doc/mq/kafka-消费者rebalance精读.md §6](mq/kafka-消费者rebalance精读.md)）：

| 方案 | cidAll 来源 | broker 改动 | 与现有设计契合度 | 对标 |
|---|---|---|---|---|
| **A. 客户端自主**（推荐） | 消费者以 ephemeral 实例注册到**注册中心**（独立服务名，如按 `group` 分组），实例间 5s diff 互相发现，分配在本地算 | 零新增 RPC | 复用 jaws registry naming 基础设施（[RegistryConfig](../jaws-core/src/main/java/org/hongxi/jaws/config/RegistryConfig.java)）与现有租约围栏；一致性押在"排序后 cidAll/mqAll 对所有实例一致" | RocketMQ 4.x 客户端自主 rebalance |
| B. broker 端权威 | `StoreService` 加成员心跳注册 + `queryAssignmentAsync`，broker 侧建一张仿 ConsumerLeaseStore 的内存成员表 | 加接口方法 + 成员表 + 序列化预热 | 与"租约已是服务端权威"叠加后收益有限，且把组协调状态从"无"引入"有一份内存账" | RocketMQ 5.x `queryAssignment` / Kafka KIP-848 |

**选 A**：分配是纯函数、位点与排他已在 broker 侧兜底，客户端自主不需要新的服务端协调状态，改动面最小。**代价与边界**必须写清：

- **direct 模式（`directUrls`）没有注册中心**，成员发现无从谈起 → 直连模式维持"一组一实例"旧口径，rebalance 只在注册中心模式生效；或退化为一层静态成员列表配置（`setStaticPeers(...)`），但静态列表不能容忍实例进出，意义有限，第一版不做。
- 订阅一致性成为硬前提：同组所有实例**必须声明完全相同的模板集合**，否则 `mqAll` 在不同实例眼里不一致，分配不收敛。这与 RocketMQ 4.x 要求组内订阅关系一致同规则，需写进类 Javadoc（可选加一层 group 级订阅指纹校验，非必需）。

## 4. 分配算法：纯函数，排序即协议

新增一个无状态分配器 `StoreAssignor.allocate(String group, String consumerId, List<QueueRef> mqAll, List<String> cidAll) → Set<QueueRef>`，纯函数、幂等。要点：

- **入参先排序**：`mqAll` 按 `(brokerName, topic, queueId)`、`cidAll` 按 `consumerId` 字典序各排一次。这两次 `Collections.sort` 是**协议正确性的一部分**，不是代码风格——只有排序对全员一致，"同一个队列只落进一个实例"才成立（论证见 [doc/mq/kafka-消费者rebalance精读.md §6 其一](mq/kafka-消费者rebalance精读.md)）。
- **算法选型**：第一版给 `range`（按队列数均分，简单、可预测）；若要减少扩缩容时的迁移量再补 `sticky`/`consistentHash`。**注意** producer 侧的 `consistentHash` 钉扎队列→broker（[StoreMessage.toString](../jaws-store/src/main/java/org/hongxi/jaws/store/StoreMessage.java)）是**发送路由**，与消费分配是两码事，别混用；消费侧 hash 聚簇此前压测已记录倾斜风险，做之前先看均衡度实测。
- 队列数少于实例数时必然有空实例——这是 Exclusive 队列模型的固有结果，与 Pulsar/Kafka "分区数即并行度上限" 同构，文档如实写明，不做过订阅补偿。

## 5. 认领落地：从"全有全无"到"部分认领"

改动最集中处，全在 [StoreConsumer](../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)：

- **`claimLeases` 拆到队列粒度**：不再"整台 broker 全量认领、任一被拒整台回滚抛异常"，改为按 `allocate` 得到的 owned 子集逐队列认领；被拒（别的实例是 owner）就**跳过该队列、不回滚已认领的、不抛异常**——这台 broker 进入"部分 attach"状态。
- **`addBroker` 的 `startOffsets` 按 owner 裁剪**：只为本轮 owned 的队列问起点、起泵，非 owned 队列不建 `Subscription`。
- **让出（lose ownership）**：`active=false` → 先把 `deliveredOffset` 排水提交（复用 `drainDeliveredOffsets` 的单订阅版本）→ `releaseLeaseAsync`。**顺序不能反**——release 抢在尾部提交前落地会让那段进度被围栏静默吞掉（机理与实测见 jaws-store.md §7.3）。
- **接管被拒的等待窗口**：新 owner 认领时若旧持有者租约未到期（崩溃/分区场景），`claim` 返回 denied 且带 holder → 本轮拿不到，退避后重试，直到旧租约过期（默认 `consumerLeaseMillis=30s`）被 `claim` 的 CAS 抢下。优雅缩容靠 `release` 即时交接，几乎无空窗；**崩溃扩容的接管空窗 = 剩余租约时长**，这是租约语义自带的代价，与"到期先到先得、无 standby"的既有结论一致（jaws-store.md §7.1），rebalance 不改变它。

## 6. 收敛触发

rebalance 需要一个周期性/事件驱动的对账任务，跑在**单线程 `pumpExecutor`** 上（与 `refreshBrokers`、`renewLeases` 同串行点，天然串行化，无需额外锁）：

- **周期 tick**：慢档 20s 收敛一轮，发现 cidAll/mqAll 变化则进 1s 快档直到分配稳定（沿用 RocketMQ `RebalanceService` 的节拍口径，见 [doc/mq/kafka-消费者rebalance精读.md §6 对照表](mq/kafka-消费者rebalance精读.md)）。
- **事件触发**：`refreshBrokers` 拉到新/失 broker 后、`NOT_LEASED` 命中后、lease renew 被拒后，各触发一次即时重算，缩短收敛延迟。
- 重算 = 拿当前 cidAll/mqAll → `allocate` → 与现存 `subscriptions` diff → 按第 5 节做认领/让出。**不做 stop-the-world**：只动 ownership 变化的那几路泵，其余继续跑；这正是 Kafka Eager→Cooperative 演进给出的方向（[doc/mq/kafka-消费者rebalance精读.md §3](mq/kafka-消费者rebalance精读.md)）。

## 7. 一致性红线（照做则不回退任何现有保证）

| 关注点 | 现状保证 | rebalance 后的要求 |
|---|---|---|
| **Exclusive 不变量** | 一组一队列一个活持有者，第二个 attach 被拒 | 保持——一队列仍只有一个 owner，只是 owner 在不同实例间迁移；租约围栏一字不改 |
| **位点形状** | 单一 `group@topic@queueId -> long`，cumulative | 不变——rebalance 是队列在实例间搬移，不是多读者共享一个队列 |
| **僵尸推进** | 非持有者 pull 回 `NOT_LEASED`、commit 被回退 | 不变——换手由租约权威裁决，旧 owner 被围栏 |
| **优雅停止顺序** | 先 drain 进度、再交资格 | 每条被让出的队列都走同一顺序，不能因 rebalance 批量让出而省排水 |
| **成员/订阅一致性** | 无（单实例不涉及） | 组内订阅集合必须一致，否则不收敛——升级为协议前提并写入 Javadoc |

## 8. 语义与文档回归清单

一旦实现，以下"明确不做 rebalance"的表述要同步改写（当前**保持原样**，本节仅备查）：

- [StoreConsumer](../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java) 类 Javadoc "Deliberately absent vs RocketMQ consumer: rebalance" 段、[StoreService](../jaws-store/src/main/java/org/hongxi/jaws/store/StoreService.java) 契约注释的排他口径。
- [jaws-store.md](jaws-store.md)：§1 消费模型对照行（L13）、§7 broker 发现行"不做队列分配"（L260）、§7.1 "明确不做"清单中的 rebalance 项与"一组一实例"使用口径（L271/L276/L277）、§11 集群组织对照行（L418）。
- 相关 memory（"jaws-store 范围与消费模型""位点类 Javadoc 需按当前实现给出 RocketMQ 对照"）里"适用边界仍是一组一实例"的口径。

## 9. 测试与演示

- **单测**：assignor 确定性（同输入同输出）与均衡度；双实例拆分队列不重不漏；扩容/缩容收敛到新平衡；崩溃→租约到期→接管窗口内 at-least-once（可重复、禁丢失）；让出队列的排水先于 release。
- **回归**：单实例路径（现有 41 用例语义不变），尤其同组第二个实例现在"抛异常"要改成"第二个实例只领空的那部分或什么都不领"——`StoreOffsetRpcTest` 里"同组第二个 `start()` 被拒"这条断言需按新语义重写（不再是异常，而是拿不到队列）。
- **演示**：`run-sample.sh store-cluster` 增加多 consumer 变体，验证两实例把双 broker 的队列切开分食、总收不重不漏。

## 10. 实施落点清单（备查，本次不动代码）

- 新增 `StoreAssignor`（纯函数分配器，range 优先）
- [StoreConsumer](../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)：`claimLeases`/`addBroker`/`startOffsets` 从 broker 全量重组为队列粒度部分认领；新增 `rebalance()` 对账任务挂 `pumpExecutor`；让出路径复用 `drainDeliveredOffsets` 单订阅版
- 成员发现通道：注册中心模式下把消费者注册为 ephemeral 实例（新服务名，按 group 分），`refreshBrokers` 旁挂一个 `refreshPeers` 填 `cidAll`（direct 模式不参与）
- （可选）若选 broker 端路线 B：[StoreService](../jaws-store/src/main/java/org/hongxi/jaws/store/StoreService.java) 加只读 `queuesForTopicAsync` 或成员查询、[StoreBroker](../jaws-store/src/main/java/org/hongxi/jaws/store/StoreBroker.java) 加成员表并把新 wire POJO 纳入序列化预热
- 文档：第 8 节全清单

## 11. 为什么默认仍不做

1. **位点形状定的口径没变**：单一 cumulative 偏移只对一个读者有意义，rebalance 只是把这个读者在实例间搬移，收益是"不动队列布局也能加消费者"，代价是引入成员协调、分配收敛、接管空窗三件新复杂度——与模块"存储内核 + 薄客户端验证件、非 MQ 产品线"的定位（见 memory 范围钉死）相悖，除非有明确的多消费者吞吐需求，否则维持一组一实例更契合教学价值。
2. **要真正的队列内并行（Shared/Key_Shared），rebalance 不是第一步**：那要先有"一条消息一个 ack"的契约，位点形状本身要重做——属另一档需求，本文不覆盖。
3. **机制原理已沉淀**：三代协议演进、客户端自主 vs 服务端分配、stop-the-world 的拆除路径，都在 [doc/mq/kafka-消费者rebalance精读.md](mq/kafka-消费者rebalance精读.md)，本文只留"落到 jaws-store 这份代码上具体动哪几处"，不复述通识。
