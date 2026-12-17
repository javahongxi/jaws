# Kafka 存储与索引设计解读

> 主题边界：本文只讲 Kafka 的**日志存储与索引**——分区目录与 segment、追加路径、OffsetIndex/TimeIndex、读路径与零拷贝、保留与 compaction，每节对照 RocketMQ 的 CommitLog + ConsumeQueue + IndexFile。Kafka 侧按本地 trunk（4.5.0-SNAPSHOT）源码核实，引用以类名与方法名为主（行号随上游漂移）；RocketMQ 侧细节回链[发送链路精读](rocketmq-发送链路精读.md)（下称发送篇）、[高性能高吞吐成因分析](rocketmq-高性能高吞吐成因分析.md)（下称成因篇）、[刷盘与复制精读](rocketmq-刷盘与复制精读.md)（下称刷盘篇），不重复论证。复制语义见[副本与提交语义解读](kafka-副本与提交语义解读.md)（下称副本篇），消费取数与位点见[消费拉取与位点解读](kafka-消费拉取与位点解读.md)（下称消费篇）。

一句话先立：**Kafka 的日志是原文，索引是稀疏的加速结构；RocketMQ 的 CommitLog 是原文，ConsumeQueue 是消费必经的第二份定长索引。** 索引在这两个系统里的角色不同，后面的写放大、读路径与 topic 规模特性差异都从这一条推出来。

## 1. 目录即分区：一条日志序列，几个伴生文件

Kafka 的存储单元是 partition，不是 broker 上的全局文件。每个 `<topic>-<partition>` 目录下是一串**按 baseOffset 命名的 segment**（`LogFileUtils`）：

| 文件                       | 作用                                               | 由谁维护                      |
|----------------------------|----------------------------------------------------|-------------------------------|
| `00000000000000000000.log` | 日志本体，文件名 = 该段第一条消息的 offset         | `FileRecords` + `FileChannel` |
| 同名 `.index`              | 稀疏 offset 索引（8B/条）                          | `OffsetIndex`（mmap）         |
| 同名 `.timeindex`          | 稀疏时间戳索引（12B/条）                           | `TimeIndex`（mmap）           |
| `<offset>.snapshot`        | 幂等 producer 状态快照（按状态位点命名，不随段名） | `ProducerStateManager`        |
| `leader-epoch-checkpoint`  | 每任 leader 的 epoch 与起始 offset                 | `LeaderEpochFileCache`        |
| `partition.metadata`       | topicId 等身份信息                                 | `UnifiedLog`                  |

关键默认值（`LogConfig` 与 `ServerLogConfigs`）：

| 配置                               | 默认      | 含义                                    |
|------------------------------------|-----------|-----------------------------------------|
| `segment.bytes`                    | 1 GiB     | 单段大小上限                            |
| `segment.ms`                       | 7 天      | 按时间强制滚动                          |
| `index.interval.bytes`             | 4096      | 每写满约 4 KiB 记一条索引               |
| `segment.index.bytes`              | 10 MiB    | 单段索引文件上限（约 131 万条 8B 条目） |
| `retention.ms` / `retention.bytes` | 7 天 / -1 | 按时间删段，不按容量删                  |
| `cleanup.policy`                   | delete    | 默认不压缩                              |
| `delete.retention.ms`              | 24 小时   | compaction 下墓碑的保留窗口             |
| `min.cleanable.dirty.ratio`        | 0.5       | 脏数据占比达到一半才清理                |

滚动的判据在 `LogSegment.shouldRoll(RollParams)`：段大小将超、`segment.ms` 到期、**offset 索引或时间索引写满**、offset 差值溢出，任一成立就滚到新段，新段 baseOffset 取当前 LEO。默认参数下 1 GiB 段只需约 26 万条索引（约 2 MiB），索引先满的情况通常不会发生——`index.interval.bytes` 调小后才需要关注。

对照 RocketMQ：**一个 broker 只有一条 CommitLog 文件序列**（`mappedFileSizeCommitLog=1G`，`MessageStoreConfig`），所有 topic/queue 的消息混写；逻辑队列的索引 ConsumeQueue 单独成目录，每个文件按 30 万个 20B 单元滚动（约 5.72 MB，见成因篇 §2.1）。Kafka 的"物理分区"就是 partition 本身，RocketMQ 的物理分区是全局 CommitLog、逻辑分区才是队列——这是两边文件布局的分水岭。

## 2. 写路径：offset 在锁内分配，索引在同一次 append 内联

Kafka 的 broker 追加入口是 `KafkaApis.handleProduceRequest` → `ReplicaManager.appendRecords` → `Partition.appendRecordsToLeader` → `UnifiedLog.appendAsLeader`。`UnifiedLog.append(...)` 做四件事：

1. **分配 offset 并校验批**：`analyzeAndValidateRecords` 解析 v2 RecordBatch，给批赋 baseOffset、写入 partition leader epoch；批内记录用 `offsetDelta` 表达相对位置。
2. **幂等与事务去重**：`analyzeAndValidateProducerState` 把 `producerId/epoch/sequence` 交给 `ProducerStateManager`；重复批直接返回原 offset，不重复落盘（副本篇 §4）。
3. **滚动与追加**：`maybeRoll` 后 `localLog.appendAsLeader` → `LogSegment.append`，锁是 `synchronized (lock)` 的**每 partition 一把**，不是 broker 全局锁。
4. **内联写稀疏索引**：`LogSegment.append` 里累计 `bytesSinceLastIndexEntry`，超过 `indexIntervalBytes` 就记一条 `offsetIndex.append(batchLastOffset, physicalPosition)`，同时 `timeIndex.maybeAppend(maxTimestamp, offset)`。索引条目与日志段在同一次 append 里完成，**没有事后派发**。

落盘细节：日志本体走 `FileRecords.append` → `records.writeFullyTo(channel)`，是 `FileChannel.write` 进 page cache（不是 mmap）；索引文件走 `AbstractIndex` 的 `MappedByteBuffer`（mmap），`flush()` 时 `mmap.force()`。默认 `log.flush.interval.messages` 极大，热路径不主动 fsync，持久性由副本机制兜（副本篇 §2）。

逐维对照 RocketMQ 的写路径（发送篇 §4）：

| 维度         | Kafka                                                 | RocketMQ                                                                                    |
|--------------|-------------------------------------------------------|---------------------------------------------------------------------------------------------|
| 锁粒度       | 每 partition 一把                                     | 全局 `putMessageLock` + 每队列 `topicQueueLock`（编码在全局锁外，成因篇 §1.3）              |
| 数据写入方式 | `FileChannel.write` 进 page cache                     | mmap 切片 memcpy 进 page cache（成因篇 §1.2）                                               |
| 索引写入时机 | **同一次 append 内联**，写路径只写一份原文 + 稀疏索引 | 写完 CommitLog 后由 `ReputMessageService` **异步派发**，再写 CQ 与 IndexFile（发送篇 §4.3） |
| 索引角色     | 可选加速结构，丢了可重建                              | ConsumeQueue 是消费必经索引，没有它无法按队列消费                                           |
| 写放大       | 日志 + 8B/4KiB 索引（约 0.2%）                        | 日志 + 20B/条 CQ（消息较小时占比可观）+ 有 key 时的 IndexFile                               |
| 消费可见性   | 追加成功后立即可见（受 HW/隔离级别约束）              | 要等 reput 把 CQ 建出来才可拉取                                                             |

一句话：**Kafka 把"建索引"算进写成本，换读路径只有一次寻址；RocketMQ 把"建索引"挪出写路径，换写吞吐对 topic 数不敏感，代价是读侧两段式寻址与派发延迟。**

## 3. 索引结构：稀疏二分 vs 定长数组

### 3.1 OffsetIndex：8 字节一条的稀疏提示

`OffsetIndex` 每条 8B：`int relativeOffset`（相对 segment baseOffset）+ `int position`（段内物理字节位置）。索引**不是每条消息一条**，而是每写满 `index.interval.bytes=4096` 字节记一条，所以一个 1 GiB 段约 26 万条、约 2 MiB。

查找 `offsetIndex.lookup(targetOffset)` 做二分：取不大于目标 offset 的最近一条索引，得到"大致从哪个字节开始扫"，再交给 `FileRecords.searchForOffsetFromPosition` 顺序扫 batch 头，直到找到包含目标 offset 的批。最坏多扫约 `index.interval.bytes` 的日志量（默认 4 KiB），代价可控——这就是"稀疏"的含义。

### 3.2 TimeIndex：12 字节一条的时间戳索引

`TimeIndex` 每条 12B：`long timestamp` + `int relativeOffset`，同样稀疏。它服务 `ListOffsets`（按时间戳找 offset，如 `KafkaConsumer.offsetsForTimes` 与按时间点重置位点），不参与正常消费路径。

### 3.3 查找链

`LocalLog.read(startOffset, ...)` 的寻址是两跳：

```
LogSegments.floorSegment(startOffset)        // 按 baseOffset 二分找段
  → LogSegment.translateOffset(startOffset) // offsetIndex.lookup + 扫批头
    → FileRecords.slice(position, size)     // 段内字节区间视图（不拷贝）
```

### 3.4 与 RocketMQ 索引设计的根本差异

RocketMQ 有三层"文件"：

1. **CommitLog**：原文，按物理偏移存所有 topic 的消息。
2. **ConsumeQueue**：20B 定长单元 = `8B physicalOffset + 4B size + 8B tagsCode`，`queueOffset × 20` 就是数组下标，**O(1) 无二分、无扫描**。它是消费的唯一入口，由 reput 异步构建、不复制、不 fsync、丢了从 CommitLog 重放（刷盘篇 §5）。
3. **IndexFile**：40B 头 + 哈希槽（默认 500 万 × 4B）+ 索引项（默认 2000 万 × 20B），key 哈希链，服务"按 key/messageId 查消息"，不在消费路径（发送篇 §5.4）。

角色对照：

| 维度         | Kafka OffsetIndex                | RocketMQ ConsumeQueue          | RocketMQ IndexFile          |
|--------------|----------------------------------|--------------------------------|-----------------------------|
| 数据结构     | 稀疏 (offset, position) 对       | 每条消息一个 20B 定长单元      | 哈希表 + 链式索引项         |
| 查找复杂度   | 二分 + 最多扫 4 KiB              | 数组下标 O(1)                  | 哈希 O(1) 后链式遍历        |
| 是否消费必经 | 是（但可重建，缺失时退化扫日志） | **是**，没有 CQ 无法按队列消费 | 否，按 key 查询的旁路       |
| 构建时机     | 写路径内联                       | 写后异步派发                   | 写后异步派发（有 key 才建） |
| 是否复制     | 否，各副本各自建                 | 否，从库自己从 CommitLog 重建  | 否，各 broker 自己建        |

根因是 offset 的语义不同：**Kafka 的 offset 是日志内逻辑序号，batch 头自带 baseOffset，物理位置可由稀疏索引加扫描推出；RocketMQ 的 queueOffset 与物理位置彻底解耦（混写），必须有一份完整的 queueOffset → physicalOffset 映射，于是 CQ 只能是定长的、每消息一条的强制索引。** Kafka 省下这份映射，换来多 topic 时每个 partition 独立文件；RocketMQ 付出这份映射，换来一条全局顺序写。

## 4. 读路径与零拷贝：连续区间才能 sendfile

### 4.1 Kafka：一次寻址，一段连续字节，直接送网卡

消费 fetch 的读路径（`ReplicaManager.readFromLog` → `LocalLog.read`）：

1. `floorSegment` 定位段，`translateOffset` 定位批（§3.3）；
2. `FileRecords.slice(position, size)` 返回的是**文件区间视图**，不是拷贝；
3. 响应发送时 `FileRecords.writeTo(destChannel, offset, length)` 调 `destChannel.transferFrom(channel, position, count)`——**sendfile 路径**，数据从 page cache 直接进 socket，全程不经过 JVM 堆。

一个 fetch 请求针对一个 partition 只从**一个 segment** 返回连续的一段（`LocalLog.read` 里若当前段没有可读数据才 `higherSegment` 前进），这正是 sendfile 成立的前提：连续文件区间可以整段交给内核。

### 4.2 RocketMQ：两段式寻址，mmap 切片直写（不是 sendfile）

RocketMQ 的消费读路径是两跳：`queueOffset × 20` 读 CQ 拿到 `physicalOffset`，再回 CommitLog `selectMappedBufferResult` 取 mmap 切片（成因篇 §2.1）。传输侧：

- 默认 `transferMsgByHeap=true`，先把切片读进堆 byte[]，再交给 Netty——一次堆拷贝；
- 关掉后走 `ManyMessageTransfer`（FileRegion），实现是 `target.write(mmap 切片)`，**不是 sendfile 系统调用**，但全程不进 JVM 堆。

为什么不用 sendfile：一次 pull 要聚合多个不连续的物理段，`GetMessageResult` 是切片集合，只能逐段写；Kafka 的 partition 日志天然连续，才吃得到 sendfile 的红利（成因篇 §2.2 已把这个口径核实清楚）。

两跳的粒度并不对称——**索引是批量取的，消息是逐条取的**。`DefaultMessageStore.getMessage` 先用 `consumeQueue.getIndexBuffer(offset)` 一次拿回一整段 20B 单元（mmap 切片，零拷贝），随后在循环里逐单元读出 `(phyOffset, size, tagsCode)`，对每一条各调一次 `commitLog.getMessage(phyOffset, size)` → `findMappedFileByOffset` + `selectMappedBuffer` + `MessageDecoder.decode`。为什么 CommitLog 侧做不到"一次批量取一段"：

- **混写使"逻辑相邻 ⇒ 物理相邻"不成立**。同一条队列相邻的两条消息在 CommitLog 里物理上并不相邻，中间隔着其他 topic/queue 的消息，还可能跨 1G 文件边界。批量连续读需要一个连续的目标区间，而混写日志给不出这样一个区间，只能由索引逐条给出 `(phyOffset, size)` 分别寻址。Kafka 的 partition 日志物理有序，才有一整段可读。
- **逐条语义省不掉**。CommitLog 记录自带 `TOTALSIZE / MAGICCODE / BODYCRC / QUEUEOFFSET / PHYSICALOFFSET / STORETIMESTAMP / PROPERTIES / BODY` 等字段，`MessageDecoder.decode` 天然以条为单位；即便把相邻记录合并成一次切片，解码仍要逐条切分。
- **成本主要不在寻址**。`selectMappedBuffer` 只是 mmap 视图，不拷贝；热路径上 `findMappedFileByOffset` 只是取文件列表加取模。真正的开销在 decode：body 要拷成堆 `byte[]`，topic/tag 要建 `String`，properties 要建 map。所以"合并寻址"的收益上限只是省掉每条的定位与切片创建，省不掉解码。

逐条读也有补偿：**过滤下推到索引层**。CQ 单元里带 `tagsCode`，`messageFilter.isMatchedByConsumeQueue(tagsCode, cqExtUnit)` 在索引层就能判定，被过滤掉的消息根本不会碰 CommitLog——代价是 CQ 必须每条都存这 8B，与 §3.4 的定长索引结论一致。

最后一个维度是**broker 是否解码**：Kafka 的 broker 完全不解码，`FileRecords` 的区间从头到尾是原始 RecordBatch 字节，batch 边界与记录边界交给客户端解析；RocketMQ 必须逐条解码成 `MessageExt` 才能组装 `GetMessageResult`。这也是两边读路径形态不同的原因之一。

### 4.3 读放大对照

| 维度             | Kafka                                    | RocketMQ                                     |
|------------------|------------------------------------------|----------------------------------------------|
| 每条消息寻址次数 | 1 次（索引提示 + 段内扫描）              | 2 次（CQ 单元 + CommitLog 记录）             |
| 额外读放大       | 最坏多扫 `index.interval.bytes`（4 KiB） | 每条多读 20B CQ；CQ 页缓存命中时成本极低     |
| 网络传输         | sendfile（page cache → socket）          | mmap 切片直写（默认先 heap 拷贝）            |
| 读并行单位       | partition（一个 consumer 一个分区）      | queue（一个队列一个拉取泵）                  |
| broker 是否解码  | 不解码，直送原始 RecordBatch 字节        | 逐条解码成 `MessageExt`                      |
| 能否一次取多条   | 能，物理连续，一次 `slice`               | 不能，同队列相邻消息物理不相邻，只能逐条寻址 |

## 5. 保留与 compaction：删段 vs 键级压缩

Kafka 的清理策略由 `cleanup.policy` 决定：

- **delete（默认）**：按 `retention.ms`（7 天）或 `retention.bytes`（-1 不限）以 **segment 为单位**删除，删除粒度粗，不会重写段内数据。
- **compact**：`LogCleaner` 后台按 key 保留每个 key 的最后一条，`min.cleanable.dirty.ratio=0.5` 触发，`min.compaction.lag.ms=0` 允许刚写入就参与压缩，墓碑保留 `delete.retention.ms=24h`。`__consumer_offsets` 就是 compacted topic（消费篇 §3）。

RocketMQ 只有按时间与磁盘水位的删除阶梯（`fileReservedTime=72h`、`diskMaxUsedSpaceRatio=75%`、强制删除线 85%，刷盘篇 §6），**没有 key 级 compaction**。它的位点存储是 broker 内存 map + `consumerOffset.json` 快照，不是可被消费者 replay 的压缩日志——这也是选型篇把"事件溯源/一切皆日志"划给 Kafka 的机制依据。

## 6. 对照总表

| 维度            | Kafka                                | RocketMQ                                 | 机制出处             |
|-----------------|--------------------------------------|------------------------------------------|----------------------|
| 物理日志        | 每 partition 独立 segment 序列       | 全 broker 一条 CommitLog，混写所有 topic | 本文 §1、成因篇 §1.1 |
| 索引角色        | 稀疏加速结构（可重建）               | ConsumeQueue 为消费必经的定长索引        | 本文 §3.4            |
| 索引构建        | 写路径内联                           | 写后 reput 异步派发                      | 本文 §2、发送篇 §4.3 |
| 消费寻址        | 索引二分 + 段内扫描，一次寻址        | CQ 数组寻址 + 回 CommitLog，两次寻址     | 本文 §3/§4           |
| 传输零拷贝      | sendfile（transferFrom）             | mmap 切片直写，默认堆拷贝                | 成因篇 §2.2          |
| 多 topic 写行为 | 多分区多文件并发写，可能退化为随机写 | 始终一条顺序写                           | 成因篇 §1.1          |
| 清理            | 按时间/容量删段 + key compaction     | 按时间/磁盘水位删文件，无 compaction     | 刷盘篇 §6            |
| 位点存储        | compacted topic `__consumer_offsets` | broker 内存 map + JSON 快照              | 消费篇 §3            |
| broker 读侧解码 | 不解码，sendfile 直送原始 batch 字节 | 逐条解码成 `MessageExt` 后组装响应       | 本文 §4.2            |

## 7. 验收问题（读完必须能答）

1. Kafka 一个 segment 目录里有哪些文件，各自由谁维护？（§1 表）
2. `segment.bytes`、`segment.ms`、`index.interval.bytes` 的默认值是多少？滚动有哪几个判据？（1 GiB / 7 天 / 4096B；大小、时间、索引满、offset 溢出）
3. Kafka 的 offset 索引是稀疏的还是每消息一条？查找时最坏多扫多少日志？（稀疏，8B/条；最坏约 4 KiB）
4. Kafka 的索引在写路径的哪个环节写入？RocketMQ 的 CQ 呢？（`LogSegment.append` 内联；reput 异步派发）
5. 为什么 Kafka 能 sendfile 而 RocketMQ 不能？（partition 日志连续区间 vs CommitLog 物理混写后的切片集合）
6. ConsumeQueue 的单元结构是什么？为什么它不能像 Kafka 索引一样稀疏？（20B 定长；queueOffset 与物理位置解耦，必须逐条映射）
7. RocketMQ 的 IndexFile 服务什么查询？它和消费路径什么关系？（按 key/messageId 查消息；旁路，不在消费路径）
8. 两种系统各自的写放大构成是什么？（Kafka 日志 + 0.2% 稀疏索引；RocketMQ 日志 + 20B/条 CQ + 可选 IndexFile）
9. Kafka 的 compaction 与 RocketMQ 的删除策略本质区别是什么？（按 key 重写保留最后一条 vs 只按时间/水位删整文件）
10. 为什么 RocketMQ 不能像 Kafka 那样一次从 CommitLog 批量取多条消息？（CommitLog 全局混写，同队列相邻消息物理不相邻；且 decode 是逐条语义）
