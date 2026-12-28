# Kafka 副本与提交语义解读

> 主题边界：本文讲 Kafka 的**分区级复制与提交语义**——leader/follower 拓扑、LEO/HW、ISR 收缩与扩张、leader epoch 截断、`acks`/`min.insync.replicas` 的真实含义，并与 RocketMQ 的 broker 级主从、`SYNC_MASTER` 凑票、`inSyncReplicas` 对照。Kafka 侧按本地 trunk（4.5.0-SNAPSHOT）核实，引用以类名与方法名为主；RocketMQ 侧细节回链[刷盘与复制精读](rocketmq-刷盘与复制精读.md)（下称刷盘篇）、[集群与Kafka集群的区别](rocketmq-集群与Kafka集群的区别.md)（下称集群篇）。存储布局见[存储与索引解读](kafka-存储与索引解读.md)（下称存储篇），发送侧见[发送链路解读](kafka-发送链路解读.md)（下称发送篇），选型口径见[Kafka 与 RocketMQ 选型对比](kafka与rocketmq选型对比.md)（下称选型篇）。

一句话先立：**Kafka 的提交单位是分区，提交判据是 ISR 全员的 LEO 最小值（HW）；RocketMQ 的提交单位是 broker 组，判据是刷盘模式与凑票数量。** 前者的故障切换与限流都按分区自治，后者的复制是一根 broker 级的 HA 管道。

## 1. 复制拓扑：分区 leader，follower 主动拉

Kafka 的复制单元是 **partition**，不是 broker：

- 每个分区有一个 leader 副本和若干 follower 副本，leader 是唯一读写入口（`Partition.appendRecordsToLeader`）。
- follower 不被动等推，而是由 `ReplicaFetcherThread` 周期性向 leader 发**普通的 FETCH 请求**（请求里带 follower 的 `replicaId`），与消费者拉取共用同一套协议与网络路径；leader 在 `ReplicaManager.readFromLog` 里返回数据，并附带自己的 HW。
- follower 收到数据后走 `UnifiedLog.appendAsFollower`（不重新分配 offset，写入 leader 已定的 offset），然后用响应里的 leader HW 更新本地 HW：`UnifiedLog.maybeUpdateHighWatermark(hw)`，取值被 clamp 在 `[logStartOffset, localLEO]` 之间。
- follower 的 fetch offset 就是它的 LEO（下一条要拉的位置）。leader 侧 `Partition.updateFollowerFetchState` 收到这个位点后，才可能推进 HW。

对照 RocketMQ（刷盘篇 §4.1/§4.3）：复制是 **broker 级**的——master 的 `DefaultHAConnection.WriteSocketService` 主动把 CommitLog 字节推给 slave，slave 按 master 给的物理偏移 `appendData`；HA 是独立的 NIO 栈（`Selector + SocketChannel`），不走业务 remoting，也不存在"follower 发 FETCH"这回事。Kafka 的复制流量是**拉模型、与消费同栈**；RocketMQ 是**推模型、独立栈**。

## 2. 提交语义：HW 越过才算提交

Kafka 的三个关键位点：

| 名称                      | 含义                           | 谁维护                           |
|---------------------------|--------------------------------|----------------------------------|
| LEO（log end offset）     | 下一条待写入的位置             | 每个副本各自维护                 |
| HW（high watermark）      | 所有 ISR 副本都已复制到的位置  | leader 推进，follower 从响应同步 |
| LSO（last stable offset） | 事务未决消息之前的最大可读位置 | leader 按未完成事务计算          |

`acks` 的三档：

- `acks=0`：发出即返回，不等 broker。
- `acks=1`：leader 本地 append 成功就返回，不等 follower。
- `acks=all`（默认，ProducerConfig 里 `ACKS_CONFIG` 默认 `"all"`）：等 **HW ≥ 本条消息的 requiredOffset**。等待不是轮询，而是 `DelayedProduce` 挂在 purgatory：follower 的 fetch 推进 LEO → `updateFollowerFetchState` → `maybeIncrementLeaderHW` 前移 HW → 完成条件 `checkEnoughReplicasReachOffset(requiredOffset)` 成立，唤醒请求。

`maybeIncrementLeaderHW` 的取值逻辑（`Partition.scala`）：从 leader LEO 出发，对每个远端副本取"仍在 ISR 或已追平待入 ISR"的副本 LEO，取最小值。也就是说：

```
HW = min(leader LEO, ISR 内各 follower 的 LEO)
```

**HW 推进不等于 fsync。** Kafka 热路径不主动 `fsync`，`acks=all` 只保证"ISR 全员把字节写进各自 page cache 并让 HW 越过"，持久性押在副本冗余上（选型篇 §5.2）。这是与 RocketMQ 最本质的口径差异。

`min.insync.replicas`（默认 1，`ServerLogConfigs.MIN_IN_SYNC_REPLICAS_DEFAULT`）只在 `acks=all` 时生效：`appendRecordsToLeader` 里若 `ISR size < minIsr` 且 `requiredAcks == -1`，直接抛 `NotEnoughReplicasException`（客户端看到 `NOT_ENOUGH_REPLICAS`）。它是**准入下限**，不是等待条件。

别把它和**副本因子 `replication.factor`** 混为一谈——两者是两道不同的线：`replication.factor` 是建 topic 时定"一共做几份副本"的**静态总量**，`min.insync.replicas` 是运行时"ISR 至少要活几名（计数含 leader 自己）才放行 `acks=all` 写入"的**动态下限**。二者配合才落得成持久性下限：如 `replication.factor=3` + `min.insync.replicas=2`，语义是"做 3 份，但一旦 ISR 缩到不足 2 名就拒写"，从而 leader 挂掉换主时至少还有一个 follower 已持有该消息。完整的"不丢"配置（再叠 `acks=all` + `unclean.leader.election=false` + 副本跨机架）属选型口径，见选型篇 §5.5。

把上面的"确认点"翻译成"丢失窗口"：三档 acks 的差异**只在 broker 确认到哪一步就回包**，没有一档会强制 `fsync`，所以持久性下限全靠"确认点前移了多少 + 有没有副本兜底"决定。

| 档位       | ack 返回点                          | 仍然会丢的场景                                                                                                                                                                                                                                     |
|------------|-------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `acks=0`   | 请求交给网络即返回，**不等 broker** | 发送链路任一环**静默**失败——网络没到、leader 正在切换、broker 拒绝（超 `message.max.bytes`、topic 不存在）都收不到错误码；因判定"已发送成功"，`retries` 形同虚设不会补发；producer 进程在批真正发出前崩溃即丢缓冲（`send` 返回的 Future 只代表"已进 `RecordAccumulator` 队列"，非"已送达"，见发送篇 §1/§2）；即便 leader 收到也未 fsync，掉电丢且无副本兜底 |
| `acks=1`   | leader 本地 append **进 page cache** 即返回 | leader 所在机器**掉电**：page cache 里未刷盘的字节丢失，且此档不等复制、没有 ISR 兜底；仅进程崩溃（机器没挂）时 OS 会继续把脏页刷下去，不丢                                                                                          |
| `acks=all` | HW 越过本条（**ISR 全员**进 page cache） | 热路径同样不 fsync，只有 ISR **全员同时掉电**（correlated failure）才丢已提交数据；靠 `min.insync.replicas` + 副本跨机架/跨机房把冗余锚到不同故障域来收窄（选型篇 §5.3）                                                                       |

一句收束：**`acks=0` 是发后即忘（连 leader 是否收到都不确认，丢失面最宽且不会重试）；`acks=1` 是"leader 进 page cache 就算数"（既不等复制、更不等刷盘）；`acks=all` 是"ISR 全员进 page cache 才算数"（仍不 fsync，把持久性押在副本冗余上）。** 三档之间没有"是否落盘"的区别，只有"确认点前移了多少"的区别。

对照 RocketMQ（刷盘篇 §3/§4）：

| 维度       | Kafka                                    | RocketMQ                                               |
|------------|------------------------------------------|--------------------------------------------------------|
| 等待什么   | HW 越过本条消息（ISR 全员 LEO 的最小值） | 刷盘位点（SYNC_FLUSH）或 slave ack 票数（SYNC_MASTER） |
| 是否 fsync | 热路径不 fsync，押副本冗余               | `SYNC_FLUSH` 显式等 `GroupCommitService` fsync         |
| 副本维度   | 分区级 ISR，动态集合                     | broker 级主从，`inSyncReplicas` 是固定票数             |
| 默认值     | `acks=all` + `min.insync.replicas=1`     | `ASYNC_FLUSH` + `ASYNC_MASTER` + `inSyncReplicas=1`    |

RocketMQ 的 ack 是"两个正交旋钮"：刷盘模式决定本机是否 fsync，brokerRole 决定是否等从库；Kafka 的 `acks` 是一个旋钮，但 `min.insync.replicas` + ISR 动态收缩让它能按 topic 滑动持久性口径（选型篇 §1）。

## 3. ISR：把慢副本踢出提交集合

ISR（in-sync replicas）是 Kafka 独有的动态集合，机制分两半：

**收缩**：`ReplicaManager` 用 `scheduler.schedule("isr-expiration", maybeShrinkIsr, 0, replicaLagTimeMaxMs / 2)` 周期检查，`replica.lag.time.max.ms` 默认 30000（`ReplicationConfigs.REPLICA_LAG_TIME_MAX_MS_DEFAULT`），即每 15 秒扫一次。判据是副本在 lag 窗口内没有追平 leader LEO（`getOutOfSyncReplicas`）；判定后走 `AlterPartition` 把新 ISR 提交给 controller，提交成功才生效。

**扩张**：follower 的 fetch offset 追到 leader LEO 后，`maybeExpandIsr` 把它加回 ISR，同样经 `AlterPartition` 落元数据。

效果：

- `acks=all` 只等 ISR 内副本，**慢副本被踢出后不再拖慢提交**；这是 Kafka 在副本抖动时仍能维持尾延迟的关键。
- `min.insync.replicas` 是可用性闸门：ISR 缩到阈值以下，`acks=all` 的写入直接被拒（宁可不可用，不降持久性）。
- `unclean.leader.election.enable` 默认 `false`（`LogConfig.DEFAULT_UNCLEAN_LEADER_ELECTION_ENABLE`）：ISR 全灭时，controller 不会选落后副本当 leader——分区不可用，但不丢已提交数据。打开它就是用"丢数据"换"可用"。

对照 RocketMQ：**没有 ISR 这个动态集合**。`inSyncReplicas`（默认 1，`MessageStoreConfig`）是"要凑几张票"的静态配置；落后从库不会被踢出，只是 ack 等不到，超时返回 `FLUSH_SLAVE_TIMEOUT`（刷盘篇 §4.4）。`minInSyncReplicas` 在 controller 模式下是准入下限，语义接近 Kafka 的 `min.insync.replicas`，但传统主从路线没有对应的自动收缩机制。RocketMQ 的故障切换默认也**不自动**：master 挂了要么人工切，要么上 DLedger/controller（集群篇 §3）；Kafka 的 controller 会自动从 ISR 里选新 leader。

## 4. leader epoch：换主后的截断依据

Kafka 每个分区维护 `leader-epoch-checkpoint`（`LeaderEpochFileCache`）：每次换主，新 leader 的 epoch 加一，并记录该 epoch 的起始 offset。batch 头里也带 `partitionLeaderEpoch`。

follower 重启或重新加入时：

1. 先向 leader 发 `OffsetForLeaderEpoch`，问"我最后见过的 epoch 在 leader 上的结束位置"；
2. 若本地 LEO 超过该位置，截断到该位置再继续拉取；
3. 这样避免旧 leader 的脏尾被新 leader 接受（KIP-101 引入 epoch，KIP-320 完善 follower 截断）。

对照 RocketMQ：默认主从路线**没有 epoch**——slave 只按 master 推送的物理偏移 append，尾部的对齐靠"从库从不自己写"这一前提；一旦换主，脏尾截断是 controller 模式 `AutoSwitchHAService` 才有的能力（刷盘篇 §4.2）。DLedger 路线则用 raft 日志的 term/index 解决同一问题。Kafka 把 epoch 放进每条 batch 与元数据文件，等于把"这一批是哪个任期写的"变成数据自描述。

## 5. 从副本读与副本索引

- Kafka follower 默认**不服务消费者**；KIP-392 之后允许 consumer 就近从 follower fetch（rack-aware），但需要显式配置，且一致性语义仍是"读到 HW 之前的已提交数据"。
- follower 的索引（`.index`/`.timeindex`）**不在复制管道里**：follower 在 `appendAsFollower` 时按同样的 `LogSegment.append` 逻辑本地构建，重建成本与 leader 相同（存储篇 §2/§3）。
- RocketMQ 的 slave 默认可供消费端降级读取（集群篇 §3 表）；CQ 也不复制，由 slave 自己的 `ReputMessageService` 从收到的 CommitLog 重新派发（刷盘篇 §5）。

## 6. 对照总表

| 维度       | Kafka                             | RocketMQ                                              |
|------------|-----------------------------------|-------------------------------------------------------|
| 复制单元   | partition                         | broker（整条 CommitLog）                              |
| 复制发起   | follower 主动 FETCH（与消费同栈） | master 主动推（独立 HA 栈）                           |
| 提交判据   | HW = ISR 全员 LEO 最小值          | 刷盘位点 / slave ack 票数                             |
| 落后副本   | 自动踢出 ISR，不拖慢 `acks=all`   | 不踢出，ack 等不到即超时                              |
| 持久性下限 | 副本冗余，热路径不 fsync          | 本机 fsync（SYNC_FLUSH）与复制（SYNC_MASTER）两维正交 |
| 自动选主   | controller 从 ISR 选              | 默认不自动，需 DLedger/controller                     |
| 换主截断   | leader epoch（每批自带）          | 默认无 epoch，controller 模式才有                     |
| 从副本读   | 默认不可，KIP-392 可选            | 默认可读，消费端降级                                  |
| 索引复制   | 不复制，各副本本地建              | 不复制，从库从 CommitLog 重派发                       |

## 7. 验收问题（读完必须能答）

1. Kafka 的 follower 是拉还是被推？走哪套连接？（`ReplicaFetcherThread` 主动 FETCH，与消费同栈）
2. `acks=all` 到底等什么？等待如何被唤醒？（HW ≥ requiredOffset；follower fetch 推进 LEO → `updateFollowerFetchState` → `maybeIncrementLeaderHW` → `DelayedProduce` 完成）
3. HW 的计算公式是什么？为什么 `acks=all` 不等于 fsync？（ISR 全员 LEO 的最小值；热路径不 fsync，持久性押副本冗余）
4. `min.insync.replicas` 默认多少？它在哪个条件下生效、不满足时发生什么？（1；仅 `acks=all`；抛 `NotEnoughReplicasException`）
5. ISR 收缩的周期与判据是什么？（`replicaLagTimeMaxMs/2` 即 15s 扫一次；30s 未追平 leader LEO）
6. `unclean.leader.election.enable=false` 的语义是什么？（ISR 全灭时不选落后副本，宁可不可用也不丢已提交数据）
7. leader epoch 解决什么问题？follower 重启如何截断？（换主后的脏尾识别；`OffsetForLeaderEpoch` 问结束位点后截断）
8. RocketMQ 的 `inSyncReplicas` 与 Kafka 的 ISR 有何本质区别？（静态票数配置 vs 动态副本集合）
9. 两边从副本读与索引复制的差异是什么？（Kafka 默认不可读、索引各副本自建；RocketMQ slave 默认可读、CQ 各自重派发）
10. 三档 acks 各自的 ack 返回点与丢失窗口是什么？为什么说没有一档会强制 fsync？（0：交给网络即回，发送链路静默失败 + `retries` 失效 + 缓冲区崩溃 + leader 掉电无副本；1：leader 进 page cache 即回，仅 leader 掉电且无副本兜底才丢；all：ISR 全员进 page cache，只有全员同时掉电才丢；三档差异来自确认点前移而非落盘）
11. `min.insync.replicas` 与 `replication.factor` 有什么区别？为什么单配前者不保证冗余？（前者是运行时 ISR 至少几名的动态下限、后者是建 topic 定死做几份副本的静态总量；只调 min.insync 而不做多副本，ISR 一开始就凑不齐、形同拒写或单副本）
