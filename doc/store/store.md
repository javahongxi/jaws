# jaws-store：RocketMQ 风格存储引擎的设计与协议验证

jaws-store 是 jaws 仓库内的存储引擎实践模块（main 6243 行 + 测试 3312 行），复刻 RocketMQ 存储内核的核心机制：mmap CommitLog 顺序写、ConsumeQueue 定长索引（含 tag 哈希粗筛，§4.1）、异步/组提交刷盘、长轮询挂起唤醒。它的定位不是 MQ 产品线，而是 **jaws 协议的高吞吐与全链路异步实战验证件**——类比 harbor 之于 wire 协议的 Nacos 兼容性验证，store 用真实 MQ 负载去压 jaws benchmark 压不到的两条路径：高并发异步发送压单连接多路复用的在途记账与冷启动派发池准入（§8），长轮询则把一个响应悬置最多 15 秒，逼 Provider 调用链每一层"完成前先松手"——这正是全链路异步最硬的正确性检验（框架侧接线见 §4.6，另见 [async-full-chain.md](../thread/async-full-chain.md) §9）。

五篇前置精读（[发送链路](../mq/rocketmq-发送链路精读.md)、[消费链路](../mq/rocketmq-消费链路精读.md)、[刷盘与复制](../mq/rocketmq-刷盘与复制精读.md)、[挂起请求唤醒链路](../mq/rocketmq-挂起请求唤醒链路.md)、[高性能高吞吐成因分析](../mq/rocketmq-高性能高吞吐成因分析.md)）是它的设计文档；本文反过来讲实现落了什么、简化了什么、验证出了什么。

## 1. 定位与边界

| 维度     | 做                                                                                                                                                                                                                                                                                                                                                                            | 不做（声明式简化）                                                                                                                                         |
|----------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 存储内核 | mmap CommitLog + ConsumeQueue + 异步 reput 建索引（失败持位重试、越界熔断写，§4.2）+ 过期文件回收 / 磁盘水位（§6.1）                                                                                                                                                                                                                                                          | IndexFile（按 key/tag 旁路检索）、多路径存储                                                                                                               |
| 持久性   | 异步刷盘节拍器 + SYNC_FLUSH 组提交                                                                                                                                                                                                                                                                                                                                            | HA 主从复制、Dledger                                                                                                                                       |
| 消费模型 | 长轮询拉取、批量拉取、**broker 端位点权威 + 提交链路**（§7.3），客户端不留副本；**两种消费形状**——默认**并发消费**等价 RocketMQ 集群消费（客户端自主 rebalance 切分队列，无服务端排他，收敛期允许重复、崩溃接管不等租约），`setOrderly(true)` 才叠加**服务端队列租约**把"一队列一持有者"做成不变量（§7.1）；两者都靠**客户端自主 rebalance** 把队列切开分食，无协调者（§7.4） | Pop 消费、Shared / Failover / Key_Shared 三式、位点过期清理、按 earliest/时间戳重置位点；也不做 stop-the-world 暂停与粘性迁移                              |
| 消息类型 | 普通消息，另有消费侧顺序/独占开关（§7.5 `orderly`：单线程投递 + §7.1 服务端队列租约）；**消息属性 properties 透传基座**（紧凑二进制 KV 尾，§3.1）                                                                                                                                                                                                                             | 事务消息、延迟消息、delivery-on-success 式顺序消费（消费侧失败挂起重试，见 §7.5）；**不做服务端属性过滤 / 属性索引**（SQL92 那类，属性只原样透传给消费端） |
| 接入     | jaws 协议直连或注册中心发现（多 master 分片，§7.1）                                                                                                                                                                                                                                                                                                                           | NameServer 专用路由、topic 路由下发                                                                                                                        |
| 可观测性 | 日志，加上一个 `MessageStore.getPullCount()` 测试探针（证明请求真的到了 broker）                                                                                                                                                                                                                                                                                              | 运维查询契约、stats 快照、逐条延迟直方图、外部监控系统对接                                                                                                 |
| 客户端   | sync/async/oneway 发送、**显式批量发送**（一次 RPC 多记录、共享一次 fsync 屏障，§7.2）、拉取泵、inflight 流控                                                                                                                                                                                                                                                                 | autoBatch（自动攒批）、压缩、MQFaultStrategy                                                                                                               |

依赖单向 `jaws-store → jaws-core`，core 不反向依赖；包结构沿用 harbor 风格——`org.hongxi.jaws.store` 根包直接放引擎，`org.hongxi.jaws.store.client` 放薄客户端。

## 2. 总体架构

一条消息的完整旅程：

```
producer ──putAsync──▶ CommitLog.putMessage（锁外编码 + 全局锁内 memcpy 进 page cache）
                          │
                          ├─ ASYNC_FLUSH：返回即完成，后台节拍器刷盘
                          └─ SYNC_FLUSH：submitFlush 进组提交批次，一次 fsync 满足整批
                          │
              ReputMessageService（单线程异步追赶 wrotePosition）
                          │  先建索引，后发通知（顺序不可颠倒）
                          ▼
              ConsumeQueue.putMessagePositionInfo（queueOffset × 20 定位写 20B 单元）
                          │
              PullRequestHoldService.notifyMessageArrive（唤醒挂起的 pull）
                          ▼
consumer ◀──pullAsync─── getMessage：CQ 数组式寻址 → CommitLog 切片解码
```

文件地图（`jaws-store/src/main/java/org/hongxi/jaws/store/`）：

| 文件                                                                                                                                                                                                                                                               | 职责                                                                                                           |
|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------|
| [MappedFile](../../jaws-store/src/main/java/org/hongxi/jaws/store/MappedFile.java) / [MappedFileQueue](../../jaws-store/src/main/java/org/hongxi/jaws/store/MappedFileQueue.java)                                                                                  | 单文件 mmap 与文件序列管理，创建即预热                                                                         |
| [CommitLog](../../jaws-store/src/main/java/org/hongxi/jaws/store/CommitLog.java) / [MessageCodec](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageCodec.java)                                                                                          | 全局物理日志、记录编解码、锁外编码 + 全局锁写入                                                                |
| [ConsumeQueue](../../jaws-store/src/main/java/org/hongxi/jaws/store/ConsumeQueue.java) / [ReputMessageService](../../jaws-store/src/main/java/org/hongxi/jaws/store/ReputMessageService.java)                                                                      | 逻辑索引与异步派发                                                                                             |
| [AsyncFlushService](../../jaws-store/src/main/java/org/hongxi/jaws/store/AsyncFlushService.java) / [GroupCommitService](../../jaws-store/src/main/java/org/hongxi/jaws/store/GroupCommitService.java)                                                              | 两种刷盘策略，共享 [FlushService](../../jaws-store/src/main/java/org/hongxi/jaws/store/FlushService.java) 基类 |
| [PullRequestHoldService](../../jaws-store/src/main/java/org/hongxi/jaws/store/PullRequestHoldService.java)                                                                                                                                                         | 长轮询挂起/唤醒/兜底扫描                                                                                       |
| [MessageStore](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java)                                                                                                                                                                             | 门面装配 + 重启恢复重放                                                                                        |
| [StoreBroker](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreBroker.java) / [StoreService](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreService.java) / [BrokerInfo](../../jaws-store/src/main/java/org/hongxi/jaws/store/BrokerInfo.java) | jaws 协议导出与 RPC 契约（全 CompletableFuture），BrokerInfo 上报 brokerName                                   |
| [ConsumerOffsetStore](../../jaws-store/src/main/java/org/hongxi/jaws/store/ConsumerOffsetStore.java) / [OffsetResult](../../jaws-store/src/main/java/org/hongxi/jaws/store/OffsetResult.java)                                                                      | broker 端位点表（RocketMQ `ConsumerOffsetManager` 角色）与位点 RPC 的 found/offset 结果（§7.3）                |
| [client/](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/)                                                                                                                                                                                            | StoreProducer / StoreConsumer / MessageListener                                                                |

数据目录：`{storePath}/commitlog/` 放物理日志（文件名为 20 位零填充起始偏移，默认单文件 1GB），`{storePath}/consumequeue/{topic}/{queueId}/` 放索引（默认 300000 单元 × 20B = 6MB/文件），`{storePath}/config/consumerOffsets.properties` 放 broker 端位点快照（§7.3）。

## 3. 写路径精读

### 3.1 记录格式

[MessageCodec](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageCodec.java) 定义 44 字节定长头 + body + 尾部 topic + tag + 可选 properties 尾（大端）：

| 偏移 | 字段                         | 类型  | 说明                                            |
|------|------------------------------|-------|-------------------------------------------------|
| 0    | totalSize                    | int   | 整条记录长度，恢复扫描的步进依据                |
| 4    | magic                        | int   | `0x4A415753`（"JAWS"），合法性校验              |
| 8    | queueId                      | int   | 逻辑队列号                                      |
| 12   | bodyCrc                      | int   | body CRC32（读路径暂不复核）                    |
| 16   | queueOffset                  | long  | **全局锁内 patch**（编码时只有占位 0，见 §3.2） |
| 24   | physicalOffset               | long  | **全局锁内 patch**（编码时只有占位 0）          |
| 32   | storeTimestamp               | long  | **全局锁内 patch**                              |
| 40   | bodyLen                      | int   | body 长度                                       |
| 44   | body + topicLen(1B) + topic  | bytes | 变长尾部，topic 上限 255 字节                   |
| …    | + tagLen(1B) + tag           | bytes | 单个 tag，上限 255 字节，无 tag 时 tagLen 记 0  |
| …    | + propCount                  | short | 属性条目数，**无属性时整段省略**（零字节）      |
| …    | + 每项 keyLen+key+valLen+val | bytes | key/value 均为 UTF-8，长度字段是无符号 short    |

对比 RocketMQ 的 CommitLog 编码：去掉了 bornHost/storeHost、sysFlag 等字段，保留"定长头 + 变长 body + 尾部 topic/tag"的骨架——恢复扫描和 reput 派发依赖的正是 totalSize/magic/queueOffset 这几个字段。tag 与 topic 同构地住在变长尾部（`HEADER_SIZE` 恒为 44 不变），因为记录须为消费端的原文精筛保留 tag **原文**（兜哈希冲突），而索引层只存它的哈希供 broker 粗筛（§4.1）。

**properties 尾：只做上层特性的地基，不进索引**。RocketMQ 的 `Message.properties` 同时是三样东西——系统键（KEYS/TAGS/DELAY/UNIQ_KEY/TRAN_MSG…）、SQL92 过滤的数据源、业务自定义 KV；这里只取第三样：**紧凑二进制 KV 透传**（`propCount` + 每项 `keyLen/key/valLen/val`）。broker 既不为它建索引、也不做服务端属性过滤，`MessageView.getProperties()` 原样回给消费端——延迟消息、事务标记、SQL92 过滤这些上层特性若要做，都从这块地基长出来，但它们本身不做（§1）。三处刻意的设计：

- **无属性零字节**：null 与空 map 都**整段省略**这段尾，于是无属性记录的 totalSize 与该字段存在之前逐字节相同——老记录照旧可读、decode 得 `null` properties，**无需 bump magic**；读侧靠"tag 之后还剩不剩 ≥2 字节"判存在（`getMessage` 交给 decode 的切片恰好是 `size` 字节，不多不少，所以这个判据可靠）。
- **长度字段是无符号 short**：条目数与每项 key/value 的 UTF-8 长度上限 65535，超限（以及 null key）在 `propertiesSize` 里回 -1、写侧按 `MESSAGE_SIZE_EXCEEDED` 拒收——**被拒的写入不消耗 queueOffset**（§3.2）；null value 落成空串。
- **刷盘屏障要跟着算**：同步刷盘路径的 flush 偏移按记录长度推（§5.1），properties 计入 totalSize 后那两处屏障计算同步补上 `propertiesSize`，否则带属性的记录会落在 flush 前沿之外。

### 3.2 写入锁：全局临界区 = 位点分配 + 一次 memcpy

[CommitLog.putMessage](../../jaws-store/src/main/java/org/hongxi/jaws/store/CommitLog.java) 的临界区只有一把全局锁：

1. **锁外**：查/建 topic-queue 的位点计数器（`ConcurrentHashMap.computeIfAbsent`），把消息体编码进线程本地 direct buffer——queueOffset、physicalOffset、storeTimestamp 三个字段先留占位 0。CPU 工作全部在锁外完成。
2. **全局 putMessageLock**：确认/滚动文件后，在同一把锁内分配 `queueOffset`（该队列计数器 getAndIncrement）、patch 三个字段、memcpy 进 mmap 切片。**失败或被拒的写入根本不进入这段，不消耗任何位点**——回滚机制因此被整体删除。

**为什么 queueOffset 必须在全局锁内分配**：曾经的做法是两层锁——queueOffset 在 per topic-queue 锁里预分配、全局锁里才落盘，于是同一队列上"先拿位点、后落盘"成为可能。reput 按物理序派发，把 CQ 可读水位 `accumulateAndGet(max)` 抬到了未写槽之上；数组寻址（§4.1）把水位当作"之前单元全部完整"的承诺，消费者于是读到 size=0 的零单元，decode 直接 BufferUnderflow（压测中高并发同队列必现）。改为锁内分配后，**同一队列的位点顺序恒等于物理顺序**，派发永远落在已写入数据之后，空洞从源头不存在；代价是所有队列的位点分配串行于全局锁——本来 append 就已串行，不新增瓶颈。恢复重放用同一个计数器把位点接上，与写侧语义一致。

编码复用 `ThreadLocal<ByteBuffer>`（direct，容量 maxMessageSize），数据路径不经过 JVM 堆：direct buffer → page cache。这与 RocketMQ `encode` 在 putMessageLock 外完成、锁内只 `appendMessage` 是同一形状；锁内 patch 三个字段对应 RocketMQ 在锁内回填 storeTimestamp/逻辑偏移的同款处理。

两个配套机制：

- **page cache 失速探针**：`beginTimeInLock` 记录全局锁持有起点，超过 1s 判定 `isOSPageCacheBusy`，新写入直接返回 `OS_PAGE_CACHE_BUSY` 快速失败——memcpy 临界区本应微秒级，持锁超秒说明内核卡在缺页或写回。
- **文件滚动与空洞**：旧文件"未满但剩余不足"时 `rollNextFile()` 切到后继文件，尾部留下未用空洞，因此**物理偏移跨文件不连续**。顺序读者（reput、恢复重放）用 `skipFileTail(offset)` 跳到下一文件边界继续。后继文件通常已由后台预建线程备好（见 §3.3），滚动只是把它摘进序列，不再在锁内新建。

### 3.3 mmap 预热：write-then-force

[MappedFile](../../jaws-store/src/main/java/org/hongxi/jaws/store/MappedFile.java) 新建文件时逐页（4KB 步进）写零触发缺页，随后 `force(false)` 一次把零页写回——对齐 RocketMQ `warmMappedFile` 的 mlock/MAP_POPULATE 意图。两个成本都被挪出写入路径：

- 不预热：首波并发 append 集体触发缺页 + 块分配，写线程全卡在内核里（macOS/APFS 上稀疏映射尤其明显）；
- 预热不 force：零页全是脏页，**第一次真实 fsync 要背整文件的写回**，组提交首批直接超时。

首个 commitlog 文件的预热进一步提前到 [MessageStore.start()](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 的 `preallocateFirstFile()`，在监听端口之前完成，不占首个请求的全局锁。

**滚动时的预热移出写路径（后台预建）**：对齐 RocketMQ 的 `AllocateMappedFileService`，[AllocateMappedFileService](../../jaws-store/src/main/java/org/hongxi/jaws/store/AllocateMappedFileService.java) 用一条守护线程驱动 [MappedFileQueue.tryPreallocateNext()](../../jaws-store/src/main/java/org/hongxi/jaws/store/MappedFileQueue.java)——当前写前沿文件一旦开始接收数据，就在 `createLock`（**非** `putMessageLock`）下提前建好并 warmUp 后继文件，暂存为 `preAllocated`（不进 `mappedFiles`，故对读者不可见、也不移动 maxOffset）。真正 `rollNextFile()` 时若暂存位偏移吻合就直接摘用，摘用本身只剩一次链表 append，生产者线程不再执行逐页触写 + `force`——[store-benchmark.md §5](store-benchmark.md) 实测显示限档 50k~400k 的 max put 落在 1.0~19.0ms、stalls 0~32，四轮零拒写（`OS_PAGE_CACHE_BUSY` 与 `SERVICE_NOT_AVAILABLE` 均为 0）。但暖机本身仍在 `createLock` 内进行，滚动又须抢同一把 `createLock`，故在绝对写天花板（填充间隔 ≈ 单次暖机耗时）下写者会阻塞到后台暖完，残留一段同量级毛刺（同文 §5 第 2 点、§6 第 2 点），根除需预建深度 >1 或把 warmUp 移出 `createLock`。只预建**一个**文件（与 RocketMQ 同形），关掉（`commitlogPreallocateEnabled=false`）即回退为滚动时同步建文件（旧行为）；ConsumeQueue 始终不预建，保持懒建。测试见 §10 的 AllocateMappedFileTest。

## 4. 读路径与长轮询

### 4.1 ConsumeQueue：数组式寻址

[ConsumeQueue](../../jaws-store/src/main/java/org/hongxi/jaws/store/ConsumeQueue.java) 每单元定长 20B：`commitLogOffset(8) + size(4) + tagsCode(8)`。定位 queueOffset N 就是 `N × 20` 的数组寻址，无解析无查找。写入复用单 reput 线程持有的 `unitBuffer`，无 per-message 分配。

**tagsCode 槽：broker 侧 tag 粗筛**。该槽装 tag 的哈希（[TagCode](../../jaws-store/src/main/java/org/hongxi/jaws/store/TagCode.java)，算法复刻 RocketMQ `MessageDecoder.hashCode`，输入 `topic + " " + tags`，无 tag 记 0）：reput 建索引时随单元一并写入，pull 时按订阅下推的 tagsCode 集合在**索引层**比对——被排除的单元根本不回 CommitLog 取数，这正是把哈希放进定长、可数组寻址索引的全部意义。broker **只比哈希、绝不比原文**；哈希冲突由消费端拿到 tag 原文后精筛兜住（两阶段过滤，对齐 RocketMQ）。`NO_MATCHED_MSG`（区别于 `NO_NEW_MSG`）报告"扫了新单元但全被订阅滤掉"，此时 `nextBeginOffset` 仍按**扫描过的单元数**（而非返回的匹配数）推进，消费者据此前进而不重扫被滤区域；单次 pull 的扫描单元数受 `filterScanMaxUnits`（默认 4096）封顶，高选择性过滤下扫满即返回、靠下一轮续扫。订阅带 tagsCode 时，§4.3 的到达通知只在哈希匹配时精准唤醒，非匹配到达落到周期 scan 兜底。

CQ 是**派生物**：独立 1s 刷盘节拍、不参与组提交、无任何持久性承诺——所有持久性成本由 CommitLog 独家支付，重启时 CQ 删掉重建（见 §6）。关机时 `shutdown()` 会中断刷盘节拍线程；中断落在 `force()` 里属于预期退出，[MappedFile.flush](../../jaws-store/src/main/java/org/hongxi/jaws/store/MappedFile.java) 把这种 JDK 强制关通道的情形记为 debug 并镜像 `closed` 状态，后续终刷静默跳过，不报成磁盘故障（与 §4.2 末段的 reput 关机噪声同款口径；测试见 §10 的 MappedFileTest）。

### 4.2 先建索引，后发通知，落空则持位重试、越界则熔断写入

[MessageStore.onDispatch](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 严格两步：先 `putMessagePositionInfo` 落 CQ 单元，再 `notifyMessageArrive`。顺序颠倒会让被唤醒的 pull 查不到索引而空转——这是 RocketMQ doDispatch → notifyMessageArriveIfNecessary 顺序约束的直接复刻。

两步之外还有第三步：**落空就不推进**。`onDispatch` 上报该单元是否写成功，[ReputMessageService.runLoop](../../jaws-store/src/main/java/org/hongxi/jaws/store/ReputMessageService.java) 收到 false 时停在原地、按 50ms 起指数退避（上限 1s）重试同一条记录。原因在 §4.1 的数组寻址：跳过一条等于在定长数组里留一个 20B 零单元，而队列尾部由写入位置推出、会**越过**这个空洞继续前进——pull 于是读到 `commitLogOffset=0 / size=0` 的槽位，`getMessage(0, 0)` 拿空 slice 去 decode 直接抛 BufferUnderflowException，该队列从空洞起再也读不下去，只能等重启全量重放修复。跳过还会骗过 §6.1 的保护位点：它的本意是"未派发的字节不删"，推进即宣称已派发。

代价是把活性让给完整性。dispatcher 单线程，一条持位期间其后所有 topic 的新消息都不建索引（写路径暂时不受牵连：仍 `PUT_OK`，queueOffset 在全局锁内照常分配，见 §3.2）；保护位点同时钉在原地，过期文件回收一并停住。故障若是暂时的，清除后自动续上，队列内顺序不变。

**对照 RocketMQ**（develop 分支本地源码核实）：它既不是纯跳过也不是无限持位，而是**有界重试 + 熔断**。文件版 CQ 在派发调用内部对同一条记录原地重试 30 次、每次 `Thread.sleep(1000)`（`ConsumeQueue.putMessagePositionInfoWrapper` L725）；`reputFromOffset += size` 排在 `doDispatch` 之后，所以重试期间位置天然是持住的（`DefaultMessageStore.ReputMessageService.doReput`）。30 次仍写不下就打 `[BUG]consume queue can not write` 并 `runningFlags.makeLogicsQueueError()`；该位一旦置起 `isWriteable()` 即为 false（`RunningFlags` L80），broker 侧 `HookUtils.beforePutMessage`（L76）从此对每次写入直接回 `SERVICE_NOT_AVAILABLE`，而 `isCQWriteable()` 又使后续记录的重试循环整体短路、位置被推过去——**新写停接、存量索引跳过**。RocksDB 版走另一条路：`putMessagePositionInfoWrapper` 抛 `RocksDBException`，`doReput` catch 后直接 return（位置不推进），外层 `run()` 的 `catch (Throwable)` + 1ms 节拍把它变成近似无限持位。

无限持位唯一的失控在写侧：索引不再前进，CommitLog 却还能无限长，保护位点钉住后回收也停住，最后撑满的是磁盘。所以把 RocketMQ 的另一半也取了——**越界熔断**。同一条记录重试到 `indexDispatchMaxRetries`（默认 30，取自 `ConsumeQueue.putMessagePositionInfoWrapper` 的重试次数）仍落不下，[ReputMessageService](../../jaws-store/src/main/java/org/hongxi/jaws/store/ReputMessageService.java) 打一条 ERROR 并通过 `onIndexHealthChanged(false)` 通知 [MessageStore](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 置起不可写位（`isWriteable()` 变 false）；此后 `putMessageAsync` / `putMessagesAsync` 在任何 append 之前直接回 `PutStatus.SERVICE_NOT_AVAILABLE`，与 broker 在 `HookUtils.beforePutMessage` 里判 `RunningFlags.isWriteable()` 同一形状。

只取它的"停接新写"，仍不取它的"跳过"：位点继续持住、重试继续做，第一条落下的记录触发 `onIndexHealthChanged(true)` 自动清位，写入重新放行。熔断后每 1s 一次的空转重试是全部额外开销，换来的是队列连续——被拒的写入不占 queueOffset（偏移在写侧的全局锁内才分配，见 §3.2），自愈后不留零单元；这一点跳过做不到。与 RocketMQ 的差别只剩两处：它的 30 次重试是内联 `sleep(1000)`，这里由 reput 自己的退避驱动（50ms 起、上限 1s）；它置位后还会让后续记录短路跳过，这里的熔断只管拒写。

`stopped` 判在两处——内层循环每条记录前判一次，派发失败时也先判再决定要不要重试。关机中断落在建文件上属于预期退出（CQ 是派生物，重启重建），不该触发重试，更不该报成故障。测试见 §10 的 `heldIndexDispatchIsRetriedAndLeavesNoHole` 与 `exhaustedIndexRetriesFuseWritesUntilTheyHeal`。

### 4.3 挂起/唤醒的竞态防护

[PullRequestHoldService](../../jaws-store/src/main/java/org/hongxi/jaws/store/PullRequestHoldService.java) 四道防线：

1. **HoldRequest.completed（AtomicBoolean CAS）**：唤醒与超时扫描两条路径只允许一条 complete future；
2. **挂起后 re-check**：[MessageStore.getMessageAsync](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 注册挂起后立即重查 maxOffset——空读与挂起之间到达的消息，其通知已被错过，re-check 关闭这个窗口；
3. **周期扫描兜底**：deadline 到期或 maxOffset 前进都会触发 wakeup，通知丢失不致命；
4. **关机 quiesce**：`StoreBroker.shutdown()` 在 `unexport()` 优雅排水**之前**先调 `releaseHeldPulls()`——把表内所有挂起 pull 以当前（空或部分）读立即唤醒，并置 stopped 让后续 suspend 直接短路返回（挂起前检查 + re-check 双卡口，杜绝"刚入表就没人再唤醒"的孤儿）。理由：挂起的长轮询按设计比它的客户端活得久（最长整个 15s 挂起窗口），而对端通道关闭永远不会触发它的服务端完成——不先释放，排水就要为一个对端早已消失的请求干等满 10s 超时。这也是 RPC 端到端测试关机快的原因（此前每个带挂起消费的测试类要被排水拖住数十秒）。

延迟趋近 push，成本趋近 pull：broker 不维护任何 per-consumer 推送状态——§7.3 的位点表记的是组级进度，不是推送游标，唤醒路径与它互不相干。

### 4.4 挂起时长与三级超时预算

数值与 RocketMQ 客户端常量对齐（`DefaultMQPushConsumerImpl` L114-115）：

| 环节                | jaws-store | RocketMQ                                     | 说明                                                     |
|---------------------|------------|----------------------------------------------|----------------------------------------------------------|
| broker 挂起上限     | **15s**    | `BROKER_SUSPEND_MAX_TIME_MILLIS` = 15s       | 消费端在 `pullAsync` 里带上的期望挂起时长                |
| 消费端 RPC 超时     | **30s**    | `CONSUMER_TIMEOUT_MILLIS_WHEN_SUSPEND` = 30s | 恰为挂起的 2 倍，覆盖挂起 + 扫描 + 网络                  |
| provider 异步看门狗 | **25s**    | 无对应物（broker 不做请求级看门狗）          | jaws 侧 `DefaultProvider.orTimeout`，不配则落默认 1000ms |

**计时起点是挂起入表那一刻，不含请求处理耗时**：`HoldRequest` 构造里取 `System.currentTimeMillis() + suspendTimeoutMillis`，而它是在 `getMessageAsync` 查完消息确认 `NO_NEW_MSG` 之后才 new 的——与 RocketMQ 在 `PULL_NOT_FOUND` 分支才 `new PullRequest(..., messageStore.now(), ...)` 同形。broker 侧不 clamp 客户端传来的挂起时长，也和 RocketMQ 一致（15s 是客户端自选值，不是服务端硬限）。

三级预算严格递增：`挂起 15s（最坏 +5s 扫描兜底 = 20s）< provider 看门狗 25s < 客户端超时 30s`。两处错开都有实账：看门狗低于挂起上限时，每次空转长轮询都被误判为 40003（这条踩过——默认 1000ms 短于当时的 5s 挂起）；看门狗与客户端超时同值时，两边在同一时刻抢答，报错归因不确定。该参数是服务级的，`putAsync` 同受 25s 约束，但写路径另有 `syncFlushTimeout=5s` 内部了断，不会真等到 25s。

### 4.5 长/短轮询：一个参数两种形态，短轮询靠调度退避

没有 RocketMQ 5.0 Pop 那种具名 `longPollingEnable` 布尔开关——本模块复刻的是经典 pull hold，长/短轮询由 [getMessageAsync](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 的 `suspendTimeoutMillis` 单参数驱动：`> 0` 时空读挂进 hold（默认 15s，见 §4.4），`<= 0` 时命中短路当场返回、不登记 hold，即短轮询。[StoreConsumer](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java) 每轮把该值带上 RPC，`setSuspendTimeoutMillis(0)` 即整体退化短轮询。

要害在**泵尾重投节奏**：长轮询这轮已在 broker 阻塞到 ~15s，回来立即重投本身就是节流；短轮询空读是即时返回，若也立即重投就成了打爆 broker 的忙等。RocketMQ 的 Push 消费者恰恰不给空轮询退避（`NO_NEW_MSG → executePullRequestImmediately`），靠长轮询恒开规避高频空转，真要短轮询则交给 LitePullConsumer 由应用 `poll(timeout)` 定频驱动——且**全程无 `Thread.sleep`，所有"稍后再拉"都是 `PullMessageService` 的 `ScheduledExecutorService.schedule(delay)` 把 PullRequest 重新入队**（档位：暂停 1s / 缓存流控 50ms / broker 流控 20ms / 异常 3s）。

jaws-store 按同款语义补齐：`StoreConsumer` 的 `pumpExecutor` 本就是 `ScheduledExecutorService`（缓存阈值 50ms、错误重投 1s 已在用），仅在**短轮询且空结果**时把下一轮改为 `schedule(shortPollingIntervalMillis)`（默认 1s，对齐 RocketMQ 暂停档），其余一律立即重投——长轮询默认路径行为不变。测试见 §10 的 `shortPollingSpacesOutEmptyPulls`（靠 `getPullCount()` 数出退避后的请求密度）。

### 4.6 挂起的实体：incomplete future 如何一路压住响应帧不写

§4.3 讲了三道竞态防线、§7 断言"挂起对 jaws 协议就是一次响应来得晚的普通异步调用"，这里把那句断言落到框架接线上——**"挂起"从头到尾没有阻塞任何线程，它压住的不是线程而是响应帧的写出**。整条链要跨到 jaws-core 才闭合，store 侧只负责"交出一个尚未完成的 future"。

**store 侧交出的就是那个 future**：空读时 [MessageStore.getMessageAsync](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 把 `HoldRequest` 挂进 holdTable，`return request.future`——此刻它 incomplete。[StoreBroker](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreBroker.java) 的 `pullAsync` 原样把它作为业务方法返回值交给 RPC 层。

**DefaultProvider 认出返回值是 CompletableFuture，把响应 future 串到它下游**：jaws-core [DefaultProvider.invoke](../../jaws-core/src/main/java/org/hongxi/jaws/rpc/DefaultProvider.java) 反射调用后判 `value instanceof CompletableFuture`，命中就 `future.orTimeout(...)`（§4.4 的 25s provider 看门狗落在这）再接 `.handle((result, throwable) -> 打包 DefaultResponse)`。于是**框架返回的这个 `CompletableFuture<Response>` 是否完成，完全取决于 `request.future`**——它挂着，`handle` 就不触发。同步业务方法则走另一分支当场 `completedFuture`，挂起路径专属于"返回 future 的异步方法"。

**RequestHandler 只再 `thenApply` 一层，链仍是一根**：[AbstractRequestHandler.callAsync](../../jaws-core/src/main/java/org/hongxi/jaws/transport/AbstractRequestHandler.java) → [NormalRequestHandler.doHandleAsync](../../jaws-core/src/main/java/org/hongxi/jaws/transport/NormalRequestHandler.java) 对响应 future 只做 `thenApply(设 serializationNumber)`，全程不 join、不 park。

**真正把"写响应"挂到 future 完成后的是传输层终点**：jaws 二进制协议服务端 [NettyChannelHandler.processRequest](../../jaws-core/src/main/java/org/hongxi/jaws/transport/netty/NettyChannelHandler.java) 拿到 `handleAsync(request)` 的 future 后，链是 `.handle(打包).thenAccept(response -> sendResponse(ctx, response))`，而 `sendResponse` 才做 `JawsCodec.encode` + `channel().writeAndFlush(buf)`。**`writeAndFlush` 位于 `thenAccept` 回调里，future 不完成它就不执行**——这就是"悬着不发"的全部机制。承载它的 `processRequest` 由 `serverExecutor` 的某个 worker 执行，注册完回调即返回，worker 随即被释放去处理别的请求；这也解释了为什么挂起不占业务线程。（HTTP/1.1 的 [HttpRequestHandler.dispatch](../../jaws-core/src/main/java/org/hongxi/jaws/transport/http/HttpRequestHandler.java) 与 HTTP/2 wire 侧是同款 `handleAsync(...).thenAccept(写响应)` 形状，只是编码与帧不同。）

**唤醒即点亮整条链，但这条链已从 reput 摘到专用池**：[PullRequestHoldService.wakeup](../../jaws-store/src/main/java/org/hongxi/jaws/store/PullRequestHoldService.java) 现在只做三件事——`HoldRequest.completed` 的 CAS、把该请求从 hold 表摘出、把 `() -> request.future.complete(getMessage(...))` 投给一条专用的 `StoreWakeup` 线程池（`StoreConfig.holdWakeupThreads`，默认 `max(2, cores/2)`，无界队列，池满不 reject 也不回退派发线程）。真正被点亮的那条链仍在 `complete` 里**同步、就地**跑完所有下游回调——`DefaultProvider.handle` 包 Response → `NormalRequestHandler.thenApply` → `NettyChannelHandler.thenAccept` → `sendResponse` 写帧——这是 `CompletableFuture` 的固有语义；变的只是执行它的线程：不再是触发 wakeup 的那条（reput 的 `notifyMessageArrive` 路径或 `StoreHoldScan` 超时兜底路径），而是 `StoreWakeup` 池线程。这仍回扣 §4.2 的顺序契约：投给池的 lambda 先跑 `getMessage` 取索引，而 CQ 单元早在 `notifyMessageArrive` 之前就已建好，池线程稍后再读必定读得到。**为什么把这跳加回来**：`wakeup` 曾一度就地 `complete`（零交接），但按触发来源计数、并标记回调是否跑在 `StoreReput` 上的探针实测显示——闭环下每次到达的唤醒 100% 落在派发线程、耗时随消费者组数×消息体线性增长；开环（写者不等唤醒、让到达压过派发）下"多组同订 + 大消息体"把 reput 峰值滞后抬到同等短轮询对照组的数倍。offload 后复跑探针，`StoreReput` 上的唤醒数塌到 0、开环峰值滞后回落到短轮询水平。完整取舍与两条实测数据见 [async-full-chain.md](../thread/async-full-chain.md) §9。

**与 RocketMQ 唤醒形态的差别**：RocketMQ 的 `PullRequestHoldService` 唤醒走 `executeRequestWhenWakeup`——把整条 `PullRequest` 重新投进 `pullMessageExecutor` 重跑一遍 `processRequest`（`brokerAllowSuspend=false`）再手动回写（见 [挂起请求唤醒链路精读](../mq/rocketmq-挂起请求唤醒链路.md)）。jaws 现在也 hop 到一个专用池（`StoreWakeup`，作用对应它的 `pullMessageExecutor`），但 hop 过去做的不是"重放请求"而是"完成一个早就挂好的 future"：响应 future 早在上面那条链上被串好，池线程只需 `complete` 触发它，不必重跑业务逻辑，也不依赖 `processRequest` 那种同步返回 `RemotingCommand` 的签名。两家都靠一次线程池交接把取数与写帧从派发线程 `ReputMessageService` 上卸下来——这条底线一致；差别只在承接唤醒的那次交接是"重跑一遍拉取"（RocketMQ）还是"点亮已挂好的回调链"（jaws），后者更轻。链路能这么接的前提是 store 全程返回 `CompletableFuture`（§7 契约七个方法全异步），这是 jaws 全链路异步在存储上的真实用场；框架层的同款对照——"完成式回包 vs 重放式回包"——见 [async-full-chain.md](../thread/async-full-chain.md) §10。

## 5. 刷盘：两种策略一个基类

先钉死数据路径的两个阶段。mmap 映射后，全局锁内那次 memcpy（`mappedByteBuffer.slice().put(...)`）**写的就是 page cache 本身**——堆外切片经页表直接映射到内核页，没有 write 系统调用，也不存在"堆 → page cache"的第二次拷贝（普通 write 路径才有这次内核拷贝）；但此时数据只是脏页，断电即丢。真正的落盘步骤是 [MappedFile.flush()](../../jaws-store/src/main/java/org/hongxi/jaws/store/MappedFile.java) 里的 `fileChannel.force(false)`——mmap 场景下 fsync 的对应物（msync），把该文件脏页写回磁盘并等待设备确认，毫秒级重操作；`false` 表示不额外强刷元数据：文件长度在 map 时已定死，追加写不改文件尺寸。下表中"已进 page cache"指只完成第一阶段，两种策略里的"fsync"一律指第二阶段的 `force(false)`。

| 维度        | ASYNC_FLUSH（默认）                                                                                            | SYNC_FLUSH                                                                                                           |
|-------------|----------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------|
| 实现        | [AsyncFlushService](../../jaws-store/src/main/java/org/hongxi/jaws/store/AsyncFlushService.java)：500ms 节拍器 | [GroupCommitService](../../jaws-store/src/main/java/org/hongxi/jaws/store/GroupCommitService.java)：swap-list 组提交 |
| PUT_OK 语义 | 已进 page cache，持久性后台收敛                                                                                | fsync 到盘才返回                                                                                                     |
| 等待方式    | 无等待                                                                                                         | `request.future.orTimeout(5s)`，超时映射 FLUSH_TIMEOUT                                                               |
| fsync 摊薄  | 天然批量（一个节拍刷全部脏页）                                                                                 | 一次 `commitLog.flush()` 满足 flushOffset 之前的**所有**请求                                                         |

### 5.1 组提交不是批量攒消息，而是并发请求分摊一次 fsync

先澄清一个易混概念：**批量（batching）是主动攒**——发送方凑够 N 条或等够 T 毫秒才发一次（如 Kafka producer 的 linger.ms），代价是人为引入等待；**组提交（group commit）是被动分摊**——写入仍是一条一条独立进行的，被"组"起来的是刷盘动作：SYNC_FLUSH 下每条消息都要求"我的数据落盘了才返回 PUT_OK"，若每条各刷一次盘，N 条 = N 次 fsync（毫秒级重操作），吞吐直接崩。

组提交的观察：fsync 按偏移刷，刷到偏移 X 就把 X 之前的所有数据都持久化了。正确性依据是**物理偏移全局单调**（CommitLog 只追加），"刷过我的末尾"对任何更早请求都是充分的持久性证明，无需 per-request fsync。[GroupCommitService](../../jaws-store/src/main/java/org/hongxi/jaws/store/GroupCommitService.java) 的实际运转：

```
t0  消息 A 写完，submitFlush(nextOffset=100)，future 挂起
t1  刷盘线程取走请求，开始 commitLog.flush()
    （force(false) 把 page cache 脏页写回磁盘，毫秒级）
t2  fsync 期间 B/C/D 陆续写完，各自 submitFlush(200/300/400)
    ——进 requestsWrite 排队，没有各刷各的
t3  fsync 完成，flushedOffset=400
    → A/B/C/D 四个 future 全部 complete，一次 fsync 满足四个请求
```

swap-list（requestsWrite/requestsRead 双列表 + ReentrantLock/Condition）让提交与刷盘互不阻塞：刷盘线程持锁只做一次指针交换就取走整批，真正的 fsync 在锁外执行，期间新请求照常进 requestsWrite 自动成为下一批；完成判定即 `request.nextOffset <= flushedOffset`。

吞吐与延迟的账：并发越高，一次 fsync 摊的请求越多，单条分摊成本趋近于零（§10 实测 SYNC_FLUSH 不慢于 ASYNC_FLUSH 的成因）；低并发时一批只有一个请求，退化为逐条 fsync，延迟也不比"每条各刷"更差——每个请求最多等一次 fsync。词源是 MySQL/InnoDB 的 redo/binlog group commit（多事务共享一次日志刷盘），RocketMQ 的 GroupCommitService 是同款思路在 MQ 存储上的应用。

`MappedFileQueue.flush()` 先刷旧文件再返回最后文件的 flushed 前沿，保证返回值是真实的持久性边界。

### 5.2 断电边界：哪些消息丢、哪些不丢

断电会不会丢消息，判定只依赖一处顺序：[GroupCommitService](../../jaws-store/src/main/java/org/hongxi/jaws/store/GroupCommitService.java) 里 `request.future.complete(null)` 排在 `commitLog.flush()` 返回之后——**`force(false)` 已获内核"数据到盘"的承诺，才回 PUT_OK**。于是时间线按断电时刻分四段：

| 断电时刻                    | 磁盘上             | 生产者拿到的 ACK            | 后果                                           |
|-----------------------------|--------------------|-----------------------------|------------------------------------------------|
| append 进 mmap 后、fsync 前 | ❌ 无              | ❌ 无                       | 脏页蒸发；但该批从未被确认，生产者按写失败重试 |
| **`flush()` 执行中途**      | 部分页已落（见下） | ❌ 无（future 未 complete） | 同上：组提交整批未 ACK，重试兜住               |
| fsync 返回后、ACK 送达前    | ✅ 有              | ❌ 未达                     | 生产者重发 → **重复**而非丢失                  |
| ACK 送达后                  | ✅ 有              | ✅ 有                       | 安全                                           |

即同步刷盘的承诺是 **at-least-once**：没回 ACK 的一律算没写进去（客户端重试），回了 ACK 的必在盘上；代价是第三段的窗口产生重复，需下游幂等——与 RocketMQ 同步刷盘的保证边界同口径。丢"未提交"不算违约：`future.orTimeout` 到点回 `FLUSH_TIMEOUT` 本就是给这个窗口设计的显式失败出口。

fsync 中途断电留下的**撕裂尾巴**由恢复吸收：`force(false)` 的持久化单位是 4KB 页而非一条记录，中断时跨页边界的记录可能前半在盘、后半为零；§6 的 [CommitLog.recover()](../../jaws-store/src/main/java/org/hongxi/jaws/store/CommitLog.java) 对末文件逐记录验 `size`/`magic`/长度，第一条非法即 break、把 wrotePosition 钉在最后一个有效记录之后——撕裂尾被截断，有效前缀完整保留，不会读到半条消息。

`MappedFileQueue.flush()` 的**先旧后新**循环次序在这里第二次起作用：任意中断点上，已 force 的永远是序列前缀，返回的 frontier 只承认真已持久化的位置，**绝不高估**——等待中的请求因此不会因前沿虚进而被提前 ACK。若反过来先刷新文件，才可能出现"中间有洞、前沿却声称刷到"的恢复噩梦。

还剩一个理论窄缝：`force(false)` 不刷 inode 元数据（§5 首段），**新建文件**极端情况下可能连"存在/尺寸"都随元数据回退。缓解有两层——§3.3 的 warmUp 在新文件创建即逐页触碰并 force，块与数据页早已就位；ext4 类文件系统的 journal 本身秒级提交元数据。要彻底封死需 `force(true)` + 父目录 fsync，延迟代价明显，RocketMQ 与本模块都选择不付。

## 6. 重启恢复：原物权威，派生物可重算

[MessageStore.start()](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 的恢复策略刻意不做 checkpoint：

1. `commitLog.load()` 加载文件序列；
2. `recover()` 只扫描**最后一个文件**重建 wrotePosition 与每队列 nextQueueOffset（更早文件视为完整）；
3. 删除整个 consumequeue 目录，同步全量重放 CommitLog 重建索引（遇文件尾部空洞用 skipFileTail 跳过）；
4. reput 从 maxOffset 接续，各服务启动。

规模假设换来的简化：重放是 O(全量数据) 的启动成本，但省掉了 checkpoint 簿记与"索引落后多少"的一致性问题。RocketMQ 的 recover topicQueueTable + 正常/异常退出分支在此收敛为一条路径。

### 6.1 过期文件回收与磁盘水位

没有回收机制的 CommitLog 是一个会撞爆磁盘的哑雷——本模块此前 `MappedFileQueue` 从不删除文件、`ConsumeQueue.getMinOffsetInQueue()` 恒为 0，`OFFSET_ILLEGAL` 永远走不到。此次补齐为一条闭环的定期回收。

**驱动**：[MessageStore](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 启动一个 `cleanupThread`（`startCleanupTicker()`，`cleanupIntervalMillis<=0` 则不启动），周期调 `cleanupFiles()`。两个删除严格有序：**先删 CommitLog 旧文件**（推高其 `getMinOffset()`），**再按 commitLog min offset 删 ConsumeQueue**——因为 CQ 单元只是指向 CommitLog 的偏移，只有当一条消息在 CommitLog 里已不存在，它的索引才能删；颠倒顺序会留下悬空索引。

**判据**（[MappedFileQueue.deleteExpiredFiles](../../jaws-store/src/main/java/org/hongxi/jaws/store/MappedFileQueue.java)）：一个文件可删当且仅当——非队尾（`mappedFiles.size() > keepMinFiles` 保证当前活跃文件永不入删列）、已过保护位点（`fileFromOffset + fileSize <= protectFromOffset`）、且超龄或磁盘高压。关键：**文件是否滚动封住看有无后继，不看 isFull**——滞动文件因尾部留白（§3.2）`wrotePosition != fileSize`，用 `isFull()` 判合格会误将头文件排除。保护位点 `protectFromOffset = reput.getReputFromOffset()`：reput 尚未派发的字节不能删，否则新写数据丢了索引。也因此，派发失败持位期间（§4.2）该位点原地不动，回收随之停住——这是"持位换索引完整"的第二重代价；而持位越过重试上界后写侧熔断（§4.2）会阻止数据继续增长，所以停住回收不会再以撑爆磁盘收场。

**两个触发条件**（[StoreConfig](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreConfig.java)）：常规按年龄（`fileRetentionMillis`，默认 72h）；磁盘吃紧时 `isDiskPressure()`（`(total - usable) * 100 / total >= diskMaxUsedSpaceRatio`，默认 90%）返回 true，本轮无视年龄强制删至 `cleanupKeepFiles`（默认 2）个地板。与 RocketMQ `DeleteMapFileService` 的 disk full 优先删除同构。

**副作用**：CommitLog 删头后 `getMinOffset()` 前推，CQ 的 `getMinOffsetInQueue()` 不再返回 0而是 `mappedFileQueue.getMinOffset() / CQ_UNIT_SIZE`，消费端拉到已回收位点时真正触发 `OFFSET_ILLEGAL`——位点重置路径从纸面变真实。测试见 §10 的 `cleanupReclaimsFilesAndAdvancesMinOffsets`。

**声明式简化**：回收以整个 mappedFile 为粒度（非 RocketMQ 的 per-queue 精细过期），且未处理"一个文件内部分记录已被 reput 消费、部分未消费"的切片竞态——protect 位点以 reput 前沿为准已是保守上界。

## 7. 薄客户端

| 组件                                                                                            | 机制                                                                                                                                                                                                                                                                                                 | 对照 RocketMQ                                                                                                                           |
|-------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------|
| [StoreProducer](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreProducer.java) | 线上调用恒为 async；sync = future.get(timeout)，oneway = 只记失败日志；另提供 `sendBatchSync/sendBatchAsync` 显式批量（§7.2）                                                                                                                                                                        | 三种发送语义同款 + 批量发送，仍不做 autoBatch/压缩/MQFaultStrategy                                                                      |
| inflight 窗口                                                                                   | Semaphore（默认 512），窗口满则发送方阻塞——背压的最简形态；**按引用算窗口，不按连接算**（见本节 "连接模型" 行）                                                                                                                                                                                      | 对应异步发送的信号量 + 重试机制                                                                                                         |
| [StoreConsumer](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java) | 拉取泵：每 (broker, queue) 一个泵，每次回调后继续装填下一轮 pull；batch=32，本地缓存超 1000 暂停（自身流控）；短轮询（suspend<=0）时空结果按 `shortPollingIntervalMillis` 调度退避、不忙等（§4.5）                                                                                                   | PullMessageService + ProcessQueue 流控的最小切片；线程模型与顺序语义见 §7.5                                                             |
| 连接模型                                                                                        | 客户端按远程 host:port 共享：`TransportFactory` 是 singleton SPI，`AbstractTransportFactory.createClient` 用 `clientMap` + 引用计数复用同一个 `Client`，最后一个引用 `destroy` 才真正关连接——同进程内 N 个 `StoreProducer` / `StoreConsumer` 指向同一 broker 只有**一条** TCP 连接、一个写 EventLoop | 与 Dubbo 默认 `shareConnections`、RocketMQ 对单 broker 一条长连接多路复用同款；并发度靠 in-flight 而非连接数                            |
| broker 发现                                                                                     | directUrl 逗号分隔多 broker，或注册中心 5s diff 刷新；上线按本轮分配建连展开订阅、下线停泵保留位点（队列在实例间的分摊见 §7.4）                                                                                                                                                                      | NameServer 路由 + rebalance 触发的最小替代：注册中心模式下另有一条同组实例名单通道与一次本地分配，direct 模式不参与                     |
| 位点进度                                                                                        | 客户端只有 `subscription.pullOffset` 一份内存值：attach 时向 broker 问一次，每批消费完提交回去（§7.3），本地不落盘                                                                                                                                                                                   | RocketMQ 的 `RemoteBrokerOffsetStore` 额外维护内存表，因为它的提交是 5s 攒批、需要聚合点；这里 per-batch 提交，聚合点是 pullOffset 本身 |

RPC 契约 [StoreService](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreService.java) 有十个方法，均返回 CompletableFuture：`putAsync(StoreMessage)`、`putBatchAsync(List<StoreMessage>)`（显式批量，§7.2）、`pullAsync(group, consumerId, topic, queueId, offset, maxCount, suspendTimeoutMillis, exclusive)`、`brokerInfoAsync()`（上报 brokerName，消费端位点的身份锚点），`queryOffsetAsync` / `commitOffsetAsync(group, consumerId, topic, queueId, offset, increaseOnly, exclusive)` / `maxOffsetAsync`（§7.3：组进度读写 + 队列尾部），以及 `claimLeaseAsync` / `renewLeaseAsync` / `releaseLeaseAsync`（§7.1：队列独占租约的认领、续约、归还）。**租约三件套与 `exclusive` 标志只服务有序消费**：并发消费（默认）不认领租约、pull/commit 传 `exclusive=false` 直接绕过围栏，等价 RocketMQ 集群消费（§7.4）；有序消费（`setOrderly(true)`）认领队列租约并传 `exclusive=true`，于是这三把队列粒度的锁把 §7.4 的分配结果安全兜住——谁算错了都只会被拒，不会变成两路重复投递。长轮询的挂起对 jaws 协议就是一次"响应来得晚的普通异步调用"——provider 端全链路异步（返回 future 即挂起，不占业务线程等待）在这里拿到了真实场景（框架侧接线见 §4.6），15s/30s/25s 的三级预算见 §4.4。本模块只导出这一个契约：没有额外的运维查询面，诊断靠日志（§1）。

同一 host:port 上的服务键 `group/interfaceName/version` 仅靠 interfaceName 区分——曾经把一份 `StoreAdminService` 与 `StoreService` 导出到同一端口，用以验证多 provider 同通道共存（`AbstractTransportFactory` 按 host:port 复用同一个 server）；该能力属 jaws-core，与存储引擎无关，契约已移除。

**因此一个进程对一台 broker 只有一条连接：读数里的"连接数"等于进程数，不等于客户端实例数**。调 `-Dproducers`（[store-benchmark.md §9/§10](store-benchmark.md)）只增加调用线程与在途请求——编码在调用线程完成（`NettyClient.request` 里 `JawsCodec.encode`），而 socket 写出收敛到这条连接的那个 EventLoop 线程——并不增加 socket；要压多连接形态只能分进程跑 producer。

### 7.1 多 master 分片：多实例扩展，不是 HA

每个实例都是独立 master（独立 CommitLog + 稳定 brokerName），靠注册中心分片；**无复制、无 Raft**（宕机即该分片不可用），但**有 rebalance**：一个 group 可以跑多个消费实例，把队列集合切开分食，机制与实测见 §7.4。

- **身份**：`StoreConfig.brokerName`（默认 `broker`），首次启动写 `{storePath}/broker.identity`，重启校验，对既有数据改名直接拒启（位点绑名字）。消费端经 `brokerInfoAsync` RPC 获取身份，而非从 host:port 推导——端口漂移不丢位点。
- **发送端**：`StoreProducer(registryConfig)` 复用 jaws cluster 负载均衡，容错策略显式选 `failfast` 而非默认 `failover`——put 不幂等，failover 对超时重试会把同一条消息再写进另一台 broker（早期实测 1000 条全进 broker-a 另有一层原因：failover 当时直接用预选候选表的表头，不走负载均衡逐次决策，该双轨已在 jaws-core 重构为"每次尝试 `select(request, excluded)` + 排除已试"）。`check=false` 允许先于 broker 启动。普通发送不承诺跨 broker 顺序；顺序发送用 `loadBalance=consistentHash`——`StoreMessage.toString()` 返回 `topic@queueId` 即哈希钩子，同一队列钉扎同一 broker。
- **消费端**：每 (broker, queue) 一个泵，同一 broker 的全部队列共用该消费进程的那条连接（连接按 host:port 共享，见 §7 连接模型）；broker 上线建连并按本轮分配展开订阅（注册中心模式只铺自己领到的队列，§7.4），下线停泵但位点保留（回来续读）；位点权威在持有队列的那个 broker 上（§7.3），键 `group@topic@queueId` 天然按 broker 分治，跨 broker 同名队列互不覆盖；发现重复 brokerName 直接拒绝接入。
- **明确不做**：复制/DLedger（实例宕机 = 该分片暂不可读写，已落盘消息不丢，重启续读）、retry/DLQ、广播消费。rebalance 已从"明确不做"移出——按 [store-rebalance.md](store-rebalance.md) 记录的方案 A（客户端自主）落地，实现形状见 §7.4。
- **订阅类型 = Exclusive**（按 Pulsar 的订阅类型口径，官方文档 concepts-messaging 的 Subscription types 一节）：四式只取独占，但独占的对象是**队列**而不是组——一个 group 在一条队列上同时只有一个活跃持有者，**并行度上限恒等于队列数**（加实例只在队列数以内有效，超出就尾部空转，§7.4），与 Pulsar 在 partitioned topic 下"每个分区只有一个读者"同构（这里的"分区"就是多 master 分片展开出的队列）。这不是随手省的，而是**位点形状定的**：消费进度是单一偏移 `group@topic@queueId -> long`，每次提交说的都是"到这条为止全做完了"，正是 Pulsar 的 cumulative acknowledgment；而 Pulsar 明确禁止 Shared / Key_Shared 用 cumulative ack（那两式必须逐条确认，因为同一订阅内有多个读者）。要支持那三式，先得有"一条消息一个 ack"的契约。至于 Failover，租约到期后的自动接管（下一条）能让下一个 attach 上的消费者在旧持有者消失后续读零重放，但仍无故障检测、也无 standby 待命消费者，所以算不上 Pulsar 那种 Failover。
- **排他是有序消费的可选不变量：消费者身份 + 租约（仅 `setOrderly(true)`）**：**默认并发消费不做服务端排他**——整体跳过认领、pull/commit 传 `exclusive=false`，等价 RocketMQ 集群消费：视图不一致的收敛期最坏是一次重复读而不是一次拒绝，崩溃接管不必等租约到期（空窗对比见 §7.4）。**下面这套租约只在有序消费下启用**，用来把"一队列一持有者 + 全局投递序"钉成服务端不变量（Pulsar 的 Exclusive 由 broker 强制——订阅本身是"一组消费者对一个 topic 的租约"，第二个消费者并发 attach 直接报错——有序消费照此实现）。每个 [StoreConsumer](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java) 带一个 `consumerId`，有序模式下 `addBroker` 在起泵前对**本轮分配给自己的**每个订阅队列向 broker 认领租约（[ConsumerLeaseStore](../../jaws-store/src/main/java/org/hongxi/jaws/store/ConsumerLeaseStore.java)，键 `group@topic@queueId`，与位点表同键但是另一张表）：队列已被别的活跃消费者持有就被拒——由此分出两种分配形状：**队列分片**（注册中心模式，一台实例只领名单算给它的那段队列，被拒就跳过、其余照领，§7.4 的部分认领）与**整台独占**（direct 模式，没有名单可对账，这台的全部队列都算在自己头上，任一被拒就说明场上有个没被托管的第二个实例，整个 broker 保持未 attach 并抛 `IllegalStateException`，宁可启动失败也不两台各收全量——此拒绝只在有序模式下发生，并发 direct 模式两台各自起泵、容忍重复）。**排他的尺度始终是队列而不是组**：租约键 `group@topic@queueId` 里不存在"组内有几个实例"这一项，同组两个实例只要订阅的是不同队列，即便在 direct 模式下也各自成立；整台独占只是没有成员名单时的保守形状，不是订阅语义。认领由续约节拍（每 lease/3）保活、`shutdown` 主动归还；持租者宕机就停止续约，租约到期即可被下一个接管（`claim` 幂等，同 `consumerId` 重连不会自己打自己）。**围栏不止 attach**：有序模式下 `pullAsync` 与 `commitOffsetAsync` 带上 `exclusive=true`，broker 在非持有者时把 pull 打成 `NOT_LEASED`、把 commit 原样回退不写位点——于是一个网络分区的僵尸消费者，即便手里还压着未提交的批次，也无法在新 holder 接管后把组位点推到自己读到、对方没读过的地方；并发模式 `exclusive=false` 不入这条围栏。**红线：同一 consumer group 内 `orderly` 必须一致**——混用时并发实例（不认领、`exclusive=false`）会绕过有序实例持有的租约去读同一队列，独占与全局序同时塌陷；这与"同组实例订阅完全相同的 (topic, queueId) 集合"那条前提（§7.4）并列，同样无协调者可校验。测试见 §10 的 ConsumerLeaseStoreTest 与 StoreOffsetRpcTest（整台独占下第二台有序 `start()` 抛错、两个并发消费者同队列则都被服务；租约丢失后持有者被围栏）。
- **升级注意**：本地位点文件（`{group}/offsets.properties`）与 `-Djaws.store.client.path` 一并删除，`setRemoteOffsets(false)` 退路随之消失。老部署升级后若 broker 端表里还没有这个组，就按新组从队列尾部起（§7.3），本地那份尚未消费完的旧位点不再被采纳——要保留进度只能先把旧文件的值用一次 `commitOffsetAsync` 写上去（契约公开，几行代码），否则就接受跳过。

**跨 broker 这一层不做单元测试**（同进程多实例那层现在有，见 §7.4 末）：一条断言要横跨两个 broker 的建连、发现节拍与租约交接，代价与它能守住的东西不成比例（位点提交本身是 fire-and-forget，同进程内的时序断言只能在调度抖动下偶发误报）。端到端验证由 §9 的两条一键演示负责：`./run-sample.sh store-cluster` 跑单实例跨 broker 收发（含位点不串与重连续读的实际观察），`./run-sample.sh store-rebalance` 跑同一集群上两个实例的分食与缩容交接（§9 末，含键级不重不漏断言）；单 broker 才是 jaws-store 的主使用形状（[store-benchmark.md](store-benchmark.md) 的压测全部跑在单 broker 上）。

### 7.2 显式批量发送：一次 RPC、一次 fsync 屏障

承接 §5.1 的概念区分——**组提交是服务端被动分摊 fsync，批量是客户端主动攒**。此次只补客户端侧的**显式批量**（应用自己决定哪些消息共担一次往返/一次刷盘屏障），仍不做服务端自动拒批的 `autoBatch`。

**一次 RPC 携带多条记录**：[StoreService.putBatchAsync(List\<StoreMessage\>)](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreService.java) 一个请求带一批，回 `List<PutResult>`（与输入同序）。序列化靠 fastjson2 的 `WriteClassName` + autoType：[StoreBroker](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreBroker.java) 写侧内嵌类名，读侧 `List<StoreMessage>` / `List<PutResult>` 靠白名单（`org.hongxi.jaws.` / `java.util.`）直接还原具体元素类型，无需 wrapper POJO。

**共享一次 fsync 屏障**（引擎侧 [MessageStore.putMessagesAsync](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java)）：page cache 失速时整批一次回 `OS_PAGE_CACHE_BUSY`，索引熔断期间（§4.2）整批一次回 `SERVICE_NOT_AVAILABLE`，两者都发生在任何 append 之前；否则逐条 `commitLog.putMessage`（各自拿自己的 commitLogOffset），同时跟踪批内最大末尾偏移 `maxEndOffset`，SYNC_FLUSH 下只对 `maxEndOffset` 发**一次** `submitFlush`——一次 fsync 就满足整批（物理偏移全局单调，刷过末尾即刷过了前面每一条），这正是把 §5.1 组提交收益从"碰巧并发"提升为"客户端主动保证"。

**客户端语义**（[StoreProducer.sendBatchSync/sendBatchAsync](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreProducer.java)）：inflight 窗口**一批只取一个许可**（一次 RPC 就是一个在途请求，不按条数扣），finally 释放。测试见 §10 的 `batchPutRoundTripKeepsOrder`（引擎侧保序）与 `batchSendDeliveredOverJawsProtocol`（真实协议端到端）。

### 7.3 位点上 broker：从客户端自管到服务端权威

之前的形态是**组级语义挂在广播介质上**：位点键 `brokerName@topic@queueId` 不含任何实例身份，一个 group 只有一个共享位置，可这份唯一答案只存在于某个客户端实例的本地文件里。容器重建、换机部署、起第二个实例，权威副本就跟着那个文件系统一起没了——`LocalOffsetStore.load()` 见文件不存在直接静默返回，`getOrDefault(..., 0L)` 于是把整个队列重放一遍。这一步把权威搬到 broker。

**服务端表**（[ConsumerOffsetStore](../../jaws-store/src/main/java/org/hongxi/jaws/store/ConsumerOffsetStore.java)）：`ConcurrentMap<String, Long>`，键 `group@topic@queueId`，复刻 RocketMQ `ConsumerOffsetManager` 的角色。刻意留在 [MessageStore](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 之外——位点是消费者元数据而非日志状态，不参与 put/pull 路径，也不参与持久性屏障，丢一个快照只赔重放、不赔数据；这个规模下上 KV 引擎（RocketMQ 的 `ConsumerOffsetManagerV2`）买不到东西。写入走 `merge`：`increaseOnly=true` 时取 `Math.max`，落后的写入者（乱序 RPC、或一个跑慢了的实例）不可能把已前进的组拽回去；`false` 才覆盖，留给 `OFFSET_ILLEGAL` 那种目标位点已被回收、必须后退的重置（§6.1）。持久化沿用早前客户端自管版本的形状而非 RocketMQ 的 JSON：properties + tmp + `ATOMIC_MOVE`，崩溃不会留下半张表；`offsetFlushIntervalMillis`（默认 5s，对齐 `flushConsumerOffsetInterval`）节拍刷 + shutdown 终刷，畸形行只 warn 跳过而不丢整表。

**契约**（[StoreService](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreService.java)）：`queryOffsetAsync(group, topic, queueId)` 与 `commitOffsetAsync(group, consumerId, topic, queueId, offset, increaseOnly, exclusive)`。二者不像 `pullAsync` 那样挂起——内存表读写即刻完成，实现里直接 `completedFuture` 内联回答，不占业务线程。返回的 [OffsetResult](../../jaws-store/src/main/java/org/hongxi/jaws/store/OffsetResult.java) 带 `found` 标记：**"从未提交过"与"已提交 0"必须可区分**——前者是引导新组的信号，而 0 是一个真实位置；commit 回的也是 update 后的权威值，而不是调用方自己报的数。`queryOffsetAsync` 只读不设卡（观测与 attach 都要能读），但有序消费（`exclusive=true`）下 `commitOffsetAsync` 被租约围栏（§7.1）：`consumerId` 不在当前持有者之列就不写位点、原样回当前权威值，所以一个被接管后迟到的僵尸提交推不前组；并发消费传 `exclusive=false`，任何组成员的提交都照常采纳（无服务端持有者可保护）。第三个 `maxOffsetAsync(topic, queueId)` 读的是队列而不是组：永远有答案（空队列是 0），专门给"从未提交过"的组定起点，对应 RocketMQ `computePullFromWhere` 走 `CONSUME_FROM_LAST_OFFSET` 时发的 `GET_MAX_OFFSET`。它只读 CQ 前沿、不碰 CommitLog，也不占用拉取计数。

**客户端**（[StoreConsumer](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java)）：**下述认领、续约、归还、`NOT_LEASED` 围栏都是有序模式（`setOrderly(true)`）的动作，并发模式整体跳过（起点定完直接起泵、shutdown 不 release）**。`addBroker` 在挂订阅前先用 `startOffsets()` 定完每个队列的起点、再对每个队列 `claimLeaseAsync` 认领独占租约（§7.1），两步都只针对**本轮 owned 的那个队列子集**（§7.4），且两类失败的形状不同：租约被拒就**跳过该队列、已领的照领、不抛异常**（注册中心模式下的部分 attach），而位点问不到（超时）则整台 broker 保持未 attach、等下一轮发现重认。起点：先把所有 `queryOffsetAsync` future 发出去再逐个 `get(3s)`（`OFFSET_QUERY_TIMEOUT_MILLIS`），所以一个不可达 broker 只付一次超时而不是每队列一次；有记录就用，无记录再发一轮 `maxOffsetAsync` 取队列尾部。认领成功后，续约节拍每 lease/3 走一次 `renewLeaseAsync`（fire-and-forget，只在 pump 线程派发不阻塞），`shutdown` 则对每个活跃订阅 `releaseLeaseAsync` 主动归还（broker 已宕机、归还投递不出去时按"不可达"静默跳过、只留 debug 不刷 WARN——因为能连上的 broker 对这一个返回值调用根本不会抛异常，抛了就等价于投递失败，其内存租约随进程一起消散）。消费侧 FOUND 落位后 fire-and-forget 提交 `increaseOnly=true`，`OFFSET_ILLEGAL` 重置提交 `increaseOnly=false`；拿到 `NOT_LEASED` 时先试重新认领——本地停顿导致租约刚好过期且无人接管就续上，否则（被别的消费者拿走）置 `active=false` 永久停掉这一路泵。提交失败只 warn：内存里的 `pullOffset` 已前进，下一轮成功提交自然补齐；若进程恰好死在这个窗口里，赔的是一段差值重放。

**优雅停止把顺序钉死：先落进度，再交资格**。每个订阅记两个值——已交付给 listener 的最高偏移 `deliveredOffset`，与 broker 上次确认的权威位点 `committedOffset`（取它**回给你的值**，不是你要的数）。`shutdown()` 在交还租约之前逐个比较两者，落后就同步补一次 `increaseOnly` 提交并等回答。这不是洁癖：提交是 fire-and-forget，而 `commitOffsetAsync` 的围栏分支遇到非持有者时**正常返回当前权威位点、不抛异常**——所以只要交还抢在尾部提交之前落地，那段进度就静默消失，一条日志都不留（把顺序人为颠倒来量，20 轮里 11 轮永久停在小于 5 的位置，全程零条 WARN；这也是当初那条跨 broker 位点断言偶发误报的来源）。补交本身幂等（`increaseOnly` 取 max），而且确实有活要干：加临时探针量过，12 轮端到端里 **12 轮**在 `shutdown()` 走到收尾时 `committedOffset` 都还落后于 `deliveredOffset`（差 1~7 条）——`commitOffsetAsync` 在 broker 侧是同步写、立刻 `completedFuture`，落后的只是**客户端还没观测到回执**，所以补交通常只多一次往返、把"已经写了但没看到"变成"确认过"；真被拒则打一条 WARN 说清"组停在几、listener 到过几"，把原来看不见的缺口变成可见。另外 `OFFSET_ILLEGAL` 的向后重置会顺手把 `deliveredOffset` 挪到新位点——否则收尾会拿一个更大的陈旧值把重置又抬回去。守卫见 §10 的 `gracefulShutdownFlushesTheDeliveredProgress`（它钉的是这条顺序契约；单 broker 自然路径上那次竞速本来就罕见，别把它读成复现）。

**为什么客户端不再留副本**：RocketMQ 的 `RemoteBrokerOffsetStore` 确实有一张内存表（`ConcurrentMap<MessageQueue, ControllableOffset>`，`updateOffset` 只写内存不发 RPC，`persistAll` 每 5s 批量落 broker），但它存在的理由是**攒批提交需要一个聚合点**——而且这个类的 `load()` 是空实现、全文没有任何文件 IO，落盘那半专属 BROADCASTING 的 `LocalFileOffsetStore`。本模块每批立即提交，聚合点就是 `pullOffset` 自身，`subscription.pullOffset` 已经是运行期驱动拉取的那份内存状态；再养一张表只会多出第二个答案，而"一个组只有一个位置"的卖点恰恰是唯一答案。

**起点引导策略**：无记录 = 新组 = 从队列尾部起，与 `CONSUME_FROM_LAST_OFFSET` 同结论——**代价是一个新组不会重放已存在的积压**（RocketMQ 用户熟悉的坑，这里按它的默认值复刻）。刻意不开放 `CONSUME_FROM_FIRST_OFFSET` / `CONSUME_FROM_TIMESTAMP`，也没有 resetOffsetByTime：要历史数据只能让应用自己拿 `pullAsync` 从 0 拉（契约本来就接受任意 offset）。仍然不做的还有：topic 删除时级联清位点（`cleanOffsetByTopic`）、广播模式 per-clientId 位点及其过期扫描（`BroadcastOffsetManager`）、位点过期清理。测试见 §10 的 ConsumerOffsetStoreTest（引擎侧 6 例）与 StoreOffsetRpcTest（协议侧 9 例，含两个租约用例）——后者 `secondInstanceResumesFromTheBroker` 断言零重放，`newGroupStartsAtTheQueueTail` 断言积压被跳过。

### 7.4 客户端自主 rebalance：把队列切开分食

rebalance 回答的是"该由哪台持有"——两种消费模式都靠它把队列切开分食。§7.1 的租约（仅在有序消费下）回答的是"谁能操作一条队列"，它管不了分配；而在实现 rebalance 之前，每个实例全量展开订阅、同组第二台只能在认领时被拒。本节是放开"整台独占"的实现形状：机制原理（三代协议演进、客户端自主 vs 服务端分配、stop-the-world 的拆除路径）在 [mq/kafka-消费者rebalance精读.md](../mq/kafka-消费者rebalance精读.md)，设计推理与被否掉的路线在 [store-rebalance.md](store-rebalance.md)，这里只留"落到这份代码上是什么"。

**行为对照**：客户端自主 rebalance 把队列在实例间摊开，**并发消费**的可观察形状就是 RocketMQ 的**集群消费**：收敛期允许重复、无服务端排他；**有序消费**在此之上叠加租约，才是"一队列一组内一个读者"的 Exclusive 形状。组内单实例时 `allocate` 的 `cidAll` 只有自己，range 切分把全部队列落在这台——即"单实例消费全部队列"；实例变多则队列摊到各台。差别在分类轴不在行为：集群/广播是 RocketMQ `messageModel` 那根轴，Exclusive/Shared 是 Pulsar 订阅类型那根轴，两者正交；本文默认贴前者（并发消费），`setOrderly(true)` 才取后者的强一致半边（§7.1），而轴的另一半广播消费明确不做（§1）。

**成员通道**（[PeerDirectory](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/PeerDirectory.java)，包私有）：消费者把自己注册成一个独立服务名的 ephemeral 实例——服务名取 `StoreConsumer` 全类名，**注册中心 group 取 consumerGroup**，`consumerId` 挂在 URL 参数上随往返保留，于是别的组、任何 broker 都不会出现在同一份名单里。三条实现上的账：

- **身份端口是一个握在手里的 loopback socket**，不是编出来的数：注册中心按 ip:port 区分实例，同机两个消费者若凑成同端口就塌成一个成员、幸存那台永远领不到队列。绑不上就降级为"独自一组"而非让整个 consumer 启动失败——这台的行为等同 rebalance 之前。
- **LocalRegistry 是唯一不按 group 索引的腿**（服务键 `(path, endpointType)`），所以 `members()` 额外按 URL 上的 `group` 参数过滤一次，把这条腿的隔离补回同一口径；远端腿（Nacos/ZK/harbor）本就按 (group, path) 键。
- **发布与刷新尽力而为，注册中心无应答时沿用上一次的好名单**（而不是缩成只剩自己）：一份略旧的名单在实例间仍是一致的，一份突然缩小的名单会让每台都以为自己是独苗、集体去抢别人的队列。自己的 id 恒在名单内——注册中心抖一下抹掉本条目，不能因此把已在手的队列让出去。集群中心也是一条腿：逗号分隔的节点被 `UrlUtils.parseURL` 折进第一个 URL 的 `backup` 参数，由注册中心工厂连齐全部节点，store 侧不做多中心列表。

**名单变化推送**（`PeerDirectory.start(callback)`）：成员通道不止轮询。ephemeral 注册之后 `PeerDirectory` 向注册中心 `subscribe` 一个 `NotifyListener`，中心侧任一事件通道（Harbor 双向流 / Nacos 监听 / ZK watcher / 进程内 LocalRegistry）在成员进出时即时回调；回调跑在中心的推送线程，只做一次 `pumpExecutor.execute(refreshPeers)` 把它 marshal 回那个单一串行点（§7.5），复用与 5s tick 完全同一条 `refreshPeers→diff→rebalance` 管线——于是名单变化从「最坏晚一个 tick 才被轮询发现」变成「事件到达即刷」，吃的是 §7.4 崩溃空窗表第三段里的**名单感知那一跳**（该段剩下的部分不吃，拆解见下）。这是叠加在轮询之上的一层而非取代：`subscribe` 失败静默降级为纯轮询，5s tick 始终兜底补事件通道漏掉的变更；且 LocalRegistry 这条腿按 `(path, endpointType)` 键、不按 group，别组的成员变更也会惊动一次 `refreshPeers`，但 `members()` 重算后组内名单没变就不触发对账，只是一次廉价空转。

**推送段的量化（真 Harbor，`store-rebalance` 同形拓扑，刻意把第二台的 SIGTERM 卡在两个 5s tick 正中）**：中心注销落地后 **506ms** 幸存台就被推醒并完成名单重算（Harbor 通知流传播 + 一次 `discover()` 回查），而它的下一个轮询点在 **2.0s** 之后——名单感知从「最坏晚一个 tick」实收到亚秒级；再经 29~82ms 打完四条 `Rebalance adopted`，**从中心注销到接管完成共 588ms**。同一轮里成员加入也是推送先命中（中心推 → 察觉 10ms，早于下一个 tick 448ms）。反过来，另一次运行里 SIGTERM 恰好撞在 tick 边界上，轮询先命中、推送半秒后到达，`members()` 算出名单没变就不触发对账——既不重复分配也不重复排空，这正是「叠加而非取代」该有的形状。

但这段收益**只落在感知那一跳上，不要把上表第三段一并抹掉**：崩溃接管（有序）那 2068ms 在接上推送后重测仍为 **2709 + 2068 = 4777ms**，与接推送前（4776~4797ms）同一量级——因为它卡的不是「何时知道同伴走了」（那一跳本来就被 `crash()` 主动 unpublish 压到 0），而是**租约到期之后还要等下一轮对账才把队列抢到手**，所以真正的上限仍是下面那段说的 `LeaseResult` 不带到期时间。推送买到的是两类场景：优雅缩容（同伴已 release，没有租约要等，感知即接管，即上面的 588ms）与并发模式（无租约，同理，实测 113ms）；有序崩溃那一段不受它影响。

**分配**（[StoreAssignor](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreAssignor.java)，包私有纯函数）：`allocate(self, mqAll, cidAll) → Set<QueueRef>`，对标 RocketMQ `AllocateMessageQueueAveragely` 的 range 式平铺切分——队列先按 `(brokerName, topic, queueId)` 规范序排序，再**按 topic 把全部 broker 的队列平铺成一条列表**切连续段，topic 内前 `count % peers` 个成员多拿一条，topic 内数量差 ≤1。早先按 `(brokerName, topic)` 分组各切各的，偏袒会跨组累加：每台 broker 队列数都不足实例数时，排序靠后的成员会在所有组里同时落空，尽管全局总量够分；平铺后这不可能发生（每组的头名都是同一个排序首位）。（RocketMQ 本就按 topic 逐个调策略，平铺 + 只按 topic 分组与它完全同形；代价是新增 broker 会移动 topic 内的段边界，下一个对账 tick 全员按同一集合重算自动收敛。）**两次排序是协议的一部分而不是代码风格**：切分不重不漏只因全员对同一输入序排序，`cidAll` 的重复 id 会被折叠（注册中心抖一下把一台列出两次，不能因此多切一份）。topic 内队列数少于实例数时尾部实例空转——这是队列模型的并行度上限，与 Kafka 分区、Pulsar bundle 同构，不做过订阅补偿。

**对账**（`rebalance()`，跑在单线程 `pumpExecutor` 上，与 `refreshBrokers` / `refreshPeers` / `renewLeases` 同一串行点，因此无需额外加锁）：**每轮从当前可见视图重算分配，而不是与上次的意图做 diff**——被拒的队列因此天然自愈，不需要 pending 表、也不需要退避序列；一轮崩在半路只损失一轮，且重跑幂等。顺序固定为**先让出、后接管**：`handBack` 走 `active=false` → 单订阅版 `drainDeliveredOffsets` → `releaseLeaseAsync`，这一步不能反也不省（release 抢在尾部提交前落地会被围栏静默吞掉那段进度，机理见 §7.3），代价是让出那一路要多付两次阻塞往返、最坏卡住本实例所有泵两个往返。`adopt` 反过来是**先 claim 再问位点**：对账通常问的是一个还没人放手的队列，先问位点等于每个 tick 白付两次往返去等一个三十秒的租约。被拒时按 holder 是否在名单上分级记日志——不在名单上的持有者是异常信号（视图分裂），WARN 说清（等它到期而不是等同伴放手）；在名单上的只是正常竞争，DEBUG 即可。反过来，**抢到却读不到起点的队列立即交还**：拿一个猜出来的位点起泵比晚一轮起泵更坏。

三处节拍（broker 发现、成员发现、对账）**同频 5s，一个常量管**，与设计文档里"20s 慢档 / 1s 快档"的分层不同：稳定组的一轮对账**零 RPC**（owned 且已持有的队列什么都不问），分层省不下任何往返，只会多养一个调度任务。事件触发只有两处：`refreshPeers` 发现名单变化（现由 5s 轮询与注册中心 `subscribe` 推送两条来源共同驱动，见上）、`NOT_LEASED` 判定让位（后者顺手把已死的订阅条目立刻摘掉，不等下一个 tick）；broker 变化不做触发（`addBroker` 本来就按分配认领、`removeBroker` 只拆自己的），renew 被拒不做触发（下一次 pull 必进 `NOT_LEASED`，那里已经触发）。

**收敛前提**：同组所有实例必须声明完全相同的 `(topic, queueId)` 模板集合——每台拿自己看到的队列集算切分，两份不同的队列集算不出同一份切分。这和 RocketMQ 4.x 的组内订阅一致性同规则，而且**没有任何一方能校验**（没有协调者去发现不一致）：订了同伴不知道的队列那台照样消费它，少订几台的那台则留下永远没人领的队列。视图长期不一致时，队列会在"被拒—重试"里空转，只有 WARN 而无熔断。

**崩溃接管的空窗量化**（实测，`StoreConsumerAssignmentTest` 第三个用例，lease=3s / tick=5s / renew=1s 配置）：一段空窗分三段，只有后两段归客户端管——

| 段                       | 归谁     | 长度                                                                                                                                |
|--------------------------|----------|-------------------------------------------------------------------------------------------------------------------------------------|
| 注册中心认定该成员已下线 | registry | ZK session timeout / Nacos 健康检查窗口，**本用例把它压缩为 0**（测试里 `crash()` 主动 unpublish，因为 LocalRegistry 永不过期条目） |
| 旧租约仍在计时           | broker   | 剩余租约：实测 **2731 / 2718 / 2714ms**（配置 3s，起停抖动 ±2×renew）                                                               |
| 问到答案之前的轮询残余   | 新 owner | ≤ 1 名单 tick + 1 对账 tick：实测 **2066 / 2066 / 2062ms**                                                                          |

总空窗 **4776~4797ms**（三次连跑），即"剩余租约 + ≤1 tick + ≤1 tick"。按默认值外推 = 20~30s + ≤10s ≈ **半分钟量级**。这个窗口压不下去，因为 `LeaseResult` 只带 `granted` / `holder`、**拒绝不带回到期时间**，获知"已到期"的唯一办法是下一轮再问——所以要缩空窗只能缩 `consumerLeaseMillis`，问得更勤没用（若要让 `LeaseResult` 带上 deadlineMillis、被拒后按那个时刻挂一次性重试，可吃掉最后那 2s 轮询残余，代价是一个 wire 字段 + 新 POJO 进序列化预热，尚未做）。**优雅停机一分不收**：`shutdown()` 先落尾批再归还租约，交接是即时的。交接后的语义仍是 at-least-once：被 kill 那台"已投给 listener 但未提交"的尾批会由新 owner 从已提交位点重放一次（实测重复恰为 1 条），已提交的不重放，空窗期写入的消息一条不丢。**并发消费的空窗短得多**（本表量的是有序消费）：没有租约要等，崩溃成员的队列只卡在"名单 tick + 一轮对账"上（§10 `StoreConsumerAssignmentTest` 的 `aDeadMembersQueueIsTakenOverWithoutWaitingOnALeaseWhenConcurrent` 实测一个 tick 内即 adopt），代价是收敛期同队列可能被两台各读一遍——这正是把默认改为并发所换来的取舍。

**direct 模式不参与 rebalance**：`directUrls` 没有注册中心，成员名单无从发现，于是 `currentMembers()` 只答自己、`rebalance()` 直接短路返回。**有序模式**下旧口径原样保留——第二台在 attach 处抛 `IllegalStateException` 而不是静默饿死（该断言在 `StoreOffsetRpcTest` 里仍在）；**并发模式**下 direct 不做认领，两台各自起泵、同队列可能重复（§7.1 红线要求同组 `orderly` 一致）。

**测试**（§10 四个类，单 broker + LocalRegistry 即可成立）：`StoreAssignorTest` 7 例守纯函数（确定性、不重不漏、尾部空转、重复 id 折叠、空入参、小组不饿死尾部成员）；`PeerDirectoryTest` 7 例守名单通道（发布形状、group 隔离、last-good-list 兜底、成员变化推送触发）；`StoreConsumerMembershipTest` 3 例守接线；`StoreConsumerAssignmentTest` 3 例守端到端（被拒队列在持有者放手后被重试、加入/离开收敛到新平衡、崩溃后到期接管并量化空窗）。双 broker + 真注册中心 + 两个进程的那一层由 §9 的 `store-rebalance` 演示覆盖（实测见同节末）。

### 7.5 消费侧线程模型与顺序语义：并行度来自队列数而不是线程数

**两个池、一个串行点**。[StoreConsumer](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java) 的线程分两类：`pumpExecutor` 是**单线程** `ScheduledExecutorService`，泵 re-arm、流控暂停与空结果退避（§4.5）、错误重投、broker/成员发现、租约续约、§7.4 对账，全部挂在这一个串行点上（§7.4 那句"无需额外加锁"的前提就是它），但它不执行用户逻辑；`consumeExecutor` 是固定池（默认 2 线程，`setConsumeThreadCount` 可配），只替泵线程执行 listener 回调。拉取调度与业务消费就此解耦：慢 listener 不卡泵，泵也不替 listener 扛业务。压测里的"8 个泵"（[store-benchmark.md](store-benchmark.md) §9–§12）因此是这一条调度线程上的 8 个逻辑拉取循环（8 个并发在途 `pullAsync`），不是 8 个线程。

**拉取层与 RocketMQ 同构，并行度来源不同**。RocketMQ 的 `PullMessageService` 同样是单线程循环发 pull；分野在消费层：它的 `ProcessQueue` 把消费投给 `consumeThreadMin/Max`（默认 20）池，**同一队列的消息由多线程并发处理**，位点取未完成前缀的最小值推进，队列内顺序靠 `MessageListenerOrderly` 的队列锁串行兜底。jaws-store 的形状是：一队列一租约持有者（§7.1）、一持有者一在途 pull、批次按 offset 序进入 `consumeExecutor`——**并行度来自队列数（§7.4 的分配再把它摊到多实例），不来自消费池大小**。这不是漏配一个参数，而是位点形状定的：一条 cumulative 偏移回答的是"到这儿为止全做完了"，表达不了并发工人各自做到第几条；要队列内并发，先得有逐条 ack 契约（即 §7.1 说 Pulsar 禁止 Shared / Key_Shared 用 cumulative ack 的那个前提）。

**orderly 保投递顺序并拉起租约，但不保顺序消费**。`setOrderly(true)` 一次开两样：把 `consumeExecutor` 钉成单线程（此时 `setConsumeThreadCount` 被忽略），并启用 §7.1 的服务端队列租约（认领/续约/归还/`exclusive=true` 围栏）。配合"每队列一个在途 pull、提交序即 offset 序"，同队列批次严格按 offset 序交付 listener；代价是跨队列并行度归 1。但 `MessageListener` 无返回枚举——listener 抛异常只记日志，不挂起该队列原地重试——所以这不是 RocketMQ `MessageListenerOrderly` 那种 delivery-on-success（"没成就不许往下走"）。拆开看 RocketMQ 顺序消息的三块料：写侧按哈希选队列（这里是 `loadBalance=consistentHash` + `StoreMessage.toString()` 返回 `topic@queueId` 作哈希钩子，§7.1）——有；broker 端队列独占（租约，§7.1）——有；消费侧串行投递 + 失败挂起——只做了前一半。§1 消息类型行"不做"一列里的顺序，指的就是后一半。

**明确不做**：ProcessQueue 滑动窗口的乱序重排、retry topic / DLQ、eager rebalance 的 stop-the-world 暂停——§7.4 的对账只动所有权移走的那些队列的泵，其余照跑。

## 8. 协议验证发现：冷启动突发框架熔断案例

这是 store 作为验证件的核心产出：`COUNT=5000 MODE=async` 首跑即因客户端连续错误触发框架熔断（`No available references`，见 jaws-core `AbstractClient` 的 error fusing），benchmark 的稳态压测从未暴露过这条路径。

**定位方法**：突发窗口短于 30ms，单次 jstack 必然错过；在 producer 启动后连续密集采样 30~40 张线程 dump，才抓到 200 个业务线程的集体阻塞现场。

**三重叠加根因**（每一重都由 dump 或对照实验钉死）：

| # | 根因                                                                                                                                 | 证据                                                                                            | 修复                                                                                                                                                                                                                                    |
|---|--------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 1 | fastjson2 类初始化风暴：首个 JSONB 请求触发 `JSONFactory.<clinit>`，200 线程同堵 class-init monitor                                  | dump 中全员 `waiting on the Class initialization monitor for com.alibaba.fastjson2.JSONFactory` | [StoreBroker](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreBroker.java) 导出前对 6 个 wire POJO 做序列化 round-trip 预热                                                                                                   |
| 2 | 零容量队列准入上限：jaws 默认 `workerQueueSize=0`，`maxSubmittedTasks = maxWorkerThreads + queueSize = 200`，在途超 200 即 fail-fast | EXHAUSTED 日志 `task: 542 (completed: 342)`；EagerThreadPoolExecutor 容量公式                   | broker 配 `minWorkerThreads=200`（prestart 全池，首波不付建线程成本）+ `workerQueueSize>0`（当时取 1000，现取 1800）——该参数是**准入额度而不是队长**，取值按 Σ 客户端 inflight 定；语义、公式与为什么不照抄 RocketMQ 的 `10000` 见 §8.1 |
| 3 | 客户端无流控：tight async loop 无限放大突发                                                                                          | 窗口 512 仍打满 200 线程的对照实验                                                              | StoreProducer 加 Semaphore inflight 窗口                                                                                                                                                                                                |

**结论**："线程池耗尽"未必是业务慢——可能是类初始化锁，也可能是准入上限；存储型 broker 的冷启动毛刺必须用突发窗口内的密集采样定位，稳态 CPU 热点与单次 dump 都会误判。修复后同一负载从"首跑触发框架熔断"到 20000 条 async 全收（§10）。

### 8.1 派发池准入线：额度而非队长，以及为什么不补队头清理

**`workerQueueSize` 不是队列长度**：[EagerThreadPoolExecutor](../../jaws-core/src/main/java/org/hongxi/jaws/common/threadpool/EagerThreadPoolExecutor.java) 的工作队列 [WorkQueue](../../jaws-core/src/main/java/org/hongxi/jaws/common/threadpool/WorkQueue.java) 继承 `LinkedTransferQueue`（本身无界，`offer` 永不因满而失败），容量只以 `+queueCapacity` 的形式进入 `maxSubmittedTasks = maximumPoolSize + queueCapacity` 那一次加法——队列本身不设长度限制，超限判定改由外部计数在 `execute` 入口完成：`submittedTasksCount` 在任务提交时递增、`afterExecute` 里递减，闸门卡的是「运行中 + 已排队」的在途总数，而非队列里堆了多少条。所以它是**准入额度**，不是排队缓冲。这与 RocketMQ 的 `sendThreadPoolQueueCapacity=10000` 不是同一个量：后者挂在 core==max 的真有界 `ThreadPoolQueue` 上，队长本身就是闸门。jaws-store 现默认 `workerQueueSize=1800`（配 `maxWorkerThreads=200` → 准入线 2000 ≈ 4 个引用的 inflight 之和），取值按 Σ 客户端 inflight（默认 512/引用）定，不抄 RocketMQ 的队列数字；取值来由与放宽前后的 A/B 实测（只换失败形状、不抬吞吐天花板）见 [store-benchmark.md §12](store-benchmark.md)。

**RocketMQ 敢把 send 队列放到 10000，靠三件同伴机制**，而 jaws-store 对它们的态度各不相同，不能一句"都没有"抹平：

- **入口 page-cache 探针——已有**：[CommitLog.isOSPageCacheBusy()](../../jaws-store/src/main/java/org/hongxi/jaws/store/CommitLog.java) 同样读 `beginTimeInLock`（持锁时写、`finally` 里清零）、阈值 1000ms，判定点在 [MessageStore.putMessageAsync](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 开头（仅次于索引熔断的 `SERVICE_NOT_AVAILABLE`），在任何 append 之前回 `OS_PAGE_CACHE_BUSY`——见 §3.2。
- **send/pull 分池——明确不做**：put/pull/query/commit 共享一个派发池，墙在全局锁上，分池零提速只有隔离收益，决定记在 §11。
- **按等待时长的队头清理（`BrokerFastFailure`）——确实没有**：缺它的代价实测在 [store-benchmark.md §12](store-benchmark.md)——8,192 个在途按 Little 定律兑成 ~68ms 排队，broker 只能干等 25s provider 看门狗，没有任何一只把手伸进队列把注定超时的请求摘出来回错。

所以在"共享池 + 无清理"这个组合下，放宽 `workerQueueSize` 的含义与 RocketMQ 完全不同：它允许一次写突发占满额度、让 pull/query 排在写后面（没有分池兜底），而且排到 200ms、2s 都没人管（没有清理兜底）。RocketMQ 那条队列是"排不进就拒、排太久也拒"，jaws 这条只会剩"排不进才拒"。**抄队列数字而不抄分池与快速失败，恰是唯一那组更差的组合**——这正是 jaws-store 把额度压在 2000（而非 10200）的理由。

**队头清理的最小落地形状（未实现，只记设计）**：一个 10ms 周期的调度任务，对 [EagerThreadPoolExecutor](../../jaws-core/src/main/java/org/hongxi/jaws/common/threadpool/EagerThreadPoolExecutor.java) 的队列做"`peek()` 队头 → 比它的入队时刻 → 超阈值则摘出并回错，否则 break"。只看队头就够：队列 FIFO，队头的等待时间必然最长，队头未超则后面全未超，所以判定是 O(1)、与队长无关——这才敢每 10ms 跑。落点应在 jaws-core（`AbstractNettyServer` 建池时注册阈值）而不是 jaws-store 私有，因为它对任何走派发池的服务端都成立。照搬 RocketMQ 的 `RequestTask` 需要三处适配，后两处是 jaws 这边特有的坑：

- 现在提交进池的是 [NettyChannelHandler](../../jaws-core/src/main/java/org/hongxi/jaws/transport/netty/NettyChannelHandler.java) 里的一个裸 lambda（体为 `processFrame(ctx, frame)`，外加一个释放 ByteBuf 的 `finally`），没有入队时刻，得换成一个记 `createTimestamp` 并带 abort 回调的包装类；回调可直接复用同类拒绝路径已有的回错逻辑（`ctx` 与 `frame` 都在闭包里，等价于 RocketMQ 的 `returnResponse`）。
- **必须回退准入计数**：`submittedTasksCount` 只在 `afterExecute` 递减，而被摘掉的任务永远跑不到那里——不补一次 `decrementAndGet` 就等于每清一个任务就把闸门永久关窄一格。
- **必须释放 retain**：提交前为异步处理做过 `frame.body().retain()`，正常路径在 lambda 的 `finally` 里 release；任务从队列里被摘走时那段 `finally` 不会执行，漏掉就是堆外泄漏。

当下不做有量化理由：线只有 2000，驻留上限约 2000 ÷ 120k/s = 16ms，远小于 RocketMQ 的 200ms 阈值——**在现默认额度下这条清理永远不会触发**，它是额度放到万级、或池被慢请求普遍拖住时才需要的东西。

## 9. 演示说明

一键演示（broker 后台 → consumer 后台挂起等待 → producer 发送唤醒，与长轮询挂起路径对齐；每次运行独立临时数据目录，跑完即清理）：

```bash
./run-sample.sh store                                    # 1000 条 sync
COUNT=5000 MODE=async ./run-sample.sh store              # 异步发送
COUNT=5000 MODE=async SYNC_FLUSH=true ./run-sample.sh store  # 组提交刷盘
COUNT=20000 MODE=async ./run-sample.sh store             # 大流量
COUNT=2000 MODE=oneway ./run-sample.sh store             # fire-and-forget
./run-sample.sh store-cluster                            # 多 master：harbor + 双 broker + 注册中心客户端
COUNT=5000 MODE=async ./run-sample.sh store-cluster      # 多 master 异步发送
./run-sample.sh store-rebalance                          # 同一集群 + 同一 group 两个消费者：分食 → 缩容交接 → 键级不重不漏
CONSUMERS=3 QUEUES=6 COUNT=1500 ./run-sample.sh store-cluster  # 自己指定实例数与队列数（store-rebalance 就是 CONSUMERS=2 的别名）
```

分步运行（`jaws-samples/jaws-sample-store`）：

```bash
# 终端 1：broker（-Dport / -DstorePath / -DsyncFlush / -DbrokerName / -Dregistry 可覆盖）
java ... org.hongxi.jaws.sample.store.StoreBrokerMain
# 终端 2：consumer（-DdirectUrl 或 -Dregistry / -Dexpected / -Dgroup / -Dtopic / -Dqueues；
#                  -Dexpected<=0 转为 soak 模式：-DsoakSeconds / -DreportSeconds / -DprintKeys / -DconsumerId）
#          ——先于 producer 启动才能走挂起路径
java ... org.hongxi.jaws.sample.store.StoreConsumerMain
# 终端 3：producer（-DdirectUrl 或 -Dregistry / -Dcount / -Dstart / -Dmode / -Dtopic / -Dqueues / -DloadBalance）
#          ——发送后唤醒挂起的 pull
java ... org.hongxi.jaws.sample.store.StoreProducerMain
```

多实例手动部署：每个 broker 用不同 `-DbrokerName` + `-DstorePath` + `-Dport`，共同 `-Dregistry=harbor://127.0.0.1:19848`；producer/consumer 也用 `-Dregistry` 替代 `-DdirectUrl`。

数据目录默认值：StoreConfig `~/jaws-store`；StoreBrokerMain `~/jaws-store-sample`；一键脚本用 mktemp 临时目录。位点快照在 `{storePath}/config/consumerOffsets.properties`（§7.3）——这是全链路上唯一的一份组进度，客户端不再有任何本地位点文件，重跑或重建 consumer 实例都从 broker 续读。

**rebalance 演示实测**（`store-rebalance` 就是 `CONSUMERS=2` 的 store-cluster：harbor + 双 broker + 同一 group 两个消费者，该 topic 每台铺 4 条队列；发送分两批，中间 SIGTERM 停掉第二台）。消费者在 soak 模式下把收到的每一条消息体打成 `KEY msg-<n>`，脚本末尾拿两台日志的键集合做三条判定（COUNT=1000，默认节拍 5s / 租约 30s）：

- **分食**：两台都打印 `Broker attached: broker-a (...), 2 of 2 assigned queue(s) claimed by this instance`（broker-b 同形）——每台 4 条队列按名单切成两半，各分配 2 条、各全部领到手，没有一个队列被两台同时持有。
- **缩容交接**：第二台在 19:45:27.286 走完 graceful stop（先 drain 位点、再 release），幸存那台在 27.411 的下一次名单 tick 上看到 `[c1]`、27.43~27.46 连打四条 `Rebalance adopted broker-x@store-demo@<2|3> at offset <0|125>`——接手的正是同伴刚让出的那 4 条，距交还只有 ~150ms，而默认租约 30s，所以这次接管走的是 release 路径而不是等它到期——它只付了 §7.4 空窗表的第三段（一个名单 tick + 一轮对账），前两段被 graceful stop 免掉了。两条从同伴提交的位点 125 续读、另两条同伴没留下进度故从 0 起，既不重放已消费的也不跳过未读的。
- **不重不漏**：两台打印的键合并后 `total=1000 distinct=1000 expected=1000`，实例终值 750 / 250（第二批 500 条全归幸存台，因为它已接手全部队列）。任一断言不过脚本即失败并保留全部日志。

队列数默认取实例数的两倍（`QUEUES` 可覆盖）：每台分到两条才看得出"把队列切开"而不是一人一条；反过来队列数少于实例数时尾部实例天然空转（§7.4），演示不取那个形状。

## 10. 验证数据

环境：macOS arm64（Apple Silicon）/ Temurin JDK 21 / loopback 直连 / fastjson2 JSONB / 单 topic 单队列 / 消息体约 10 字节。数据为 `run-sample.sh store` 实测（producer 端计时，含 RPC 往返）。

**单元测试**：87 个用例全部通过（jaws-core 272 个同时全绿）——

| 测试类                           | 覆盖                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
|----------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| MessageCodecTest（6）            | properties 尾的编解码（§3.1）：与 topic/tag/body 一起回环、**无属性时零字节且 decode 得 null（老记录照旧可读、无需 bump magic）**、空 map 等同缺席、`propertiesSize` 计数、不可编码（null key / 超 unsigned short 的 value）回 -1、null value 落空串                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| MappedFileTest（1）              | 刷盘被关机中断时记 debug 不记 ERROR，并镜像通道关闭状态使后续终刷静默（§4.1）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| AllocateMappedFileTest（6）     | `MappedFileQueue` 后台预分配流水线（§11「文件预分配」）：活动文件首条数据落下后才在写路径外预建一个后继、被 roll 采纳前对读者不可见也不移动前沿、始终只保一个后继（不叠两级）、开关关闭时从不预建（roll 回落同步创建）、shutdown 丢弃未采纳的空后继不留游离文件、采纳后清空槽位待下一轮且 CommitLog 开启预分配下跨滚动读写全对 |
| CommitLogTest（7）               | 写读回环、文件滚动保内容与位点、恢复接续 queueOffset、超大消息拒绝、多队列位点独立、**properties 尾随记录穿过 append/read 回环且不扰动按绝对偏移读的头部字段（§3.1）**、**不可编码的 properties 被拒且不消耗 queueOffset**                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| MessageStoreTest（12）           | 跨文件边界拉取、组提交满足整批、重启重放重建索引、长轮询到达唤醒、长轮询超时返回、非法位点上报、**批量回环保序（§7.2）**、清理回收文件并推进 min offset（§6.1）、**索引落空持位重试不留空洞（§4.2）**、**重试越界熔断写入并自愈（§4.2）**、**同队列并发写不暴露索引空洞（§3.2）**、**properties 随记录穿过 reput 派发与索引回环到达消费端，无属性记录仍读回 null（§3.1）**                                                                                                                                                                                                                                                                                                                                                                 |
| TagFilterTest（5）               | broker 侧 tag 粗筛的**引擎级**验证（直驱 MessageStore、不走 RPC）：**tag 原文回环**（三参 `of` 重载委托无 tag、定长头仍 44）、**过滤 pull 只回匹配 tag 且 nextBeginOffset 按扫描单元数推进**（越过被滤单元而非返回匹配数，否则重扫死循环）、**无命中报 NO_MATCHED_MSG**（区别于 NO_NEW_MSG）且仍推进、扫到尾转 NO_NEW_MSG、**无 tag 消息（tagsCode 0）不被特定 tag 命中**、**重启重放保留 tagsCode**（§4.1）                                                                                                                                                                                                                                                                                                                               |
| StoreRpcTest（7）                | 走真实 jaws 协议的 broker + producer + consumer 端到端（consumer 先启动触发长轮询挂起）；短轮询空结果按间隔退避、不忙等；**批量发送经协议端到端投递（§7.2）**；**broker 已宕机时有序消费者 shutdown 归还租约按不可达静默跳过、不再产生该 WARN（§7.3，`setOrderly(true)`，捕获 StoreConsumer 日志断言无 WARN 且走了 debug 跳过分支）**；**并发消费者全程不认领、不停机时不归还租约——消费前后及 shutdown 后租约表恒空（§7.1，`setOrderly(false)`）**；**优雅停止返回时位点已等于已交付进度——有序模式下先 drain 在途提交再交还租约（§7.3，`setOrderly(true)`）**；**properties 经 fastjson2 wire POJO 往返完好（§3.1）**                                                                                                                      |
| TagFilterRpcTest（2）            | 真实协议端到端**两阶段过滤**（客户端下推 tagsCode 集合 → broker 索引层哈希粗筛 → 消费端原文精筛）：**交错收发时订阅 tagA 的泵越过 tagB 噪声收全自己那批（全是 a- 前缀），订 `*` 的组收全**；**订阅无人匹配的 tag 时不投递但泵存活**（NO_MATCHED 按扫描单元数推进、不断流，靠 `getPullCount()` 佐证，§4.1）                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| ConsumerOffsetStoreTest（6）     | 缺失与 0 可区分、increaseOnly 单调不后退、重置可覆盖、组/队列键隔离、快照重启回环与文件内容、脏行不丢整表（§7.3）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| ConsumerLeaseStoreTest（4）      | 首个认领胜出、第二个被拒到释放为止、同 `consumerId` 重认领幂等、过期租约可被下一个接管、续约只对当前持有者开放且不能续回已过期的、仅持有者可释放（§7.1）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| StoreOffsetRpcTest（10）         | 位点 RPC 真实协议回环（含幂等/重置/组隔离，纯位点用例 `exclusive=false` 直接过、不认领租约）、尾部查询回环且与组提交互不干扰（`maxOffsetAsync` 不随 commit 移动）、泵把进度提交到 broker（消费先于发送以避开新组引导）、**第二个实例从 broker 续读零重放**、**新组从队列尾部起并跳过积压**、broker 重启后快照生效、双 broker 记录互不串、**同队列第二个有序 `StoreConsumer.start()` 被拒**（direct 模式整台独占、无名单可依，故仍整台拒绝；`setOrderly(true)`，冲突判定在队列键上，§7.1/§7.4）、**同队列两个并发消费者均被放行**（`setOrderly(false)`，两者都 Granted 且都能读到消息，锁定集群消费式 at-least-once 新语义，§7.1）、**租约丢失后非持有者的 pull 回 `NOT_LEASED`、commit 被回退**（`exclusive=true` 才入此围栏，§7.1、§7.3） |
| StoreAssignorTest（7）           | 分配纯函数：对标 RocketMQ AVG 的 topic 内跨 broker 平铺 range 切分——切分不重不漏且跨多种形状（多 broker / 多 topic / 小组）、余数分给前位成员、小组不饿死尾部成员（每台 1 队列 × 2 实例各得 1）、结果与入参到达序无关、重复 cid 折叠且未知 self 得空集、实例多于队列时尾部空转、幂等且不可变（§7.4）                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| PeerDirectoryTest（7）           | 成员通道：同组互相可见、发布 URL 携带 group 与 peer 服务名、他组成员不入名单（LocalRegistry 那条不按 group 键的腿靠参数过滤补齐）、close 撤发布、未发布成功时只报自己、注册中心无应答时自身仍在名单上、成员变化经 `subscribe` 推送即时触发回调且 close 后不再送达（进程内 LocalRegistry 同步通知，故为直接断言而非等待）（§7.4）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| StoreConsumerMembershipTest（3） | 消费者接线：第二个实例从自己的 start 就能看到第一个、两个 group 名单互不混、direct 模式永远只报自己（所以不参与 rebalance）（§7.4）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| StoreConsumerAssignmentTest（4） | 端到端收敛（前三例 `setOrderly(true)`，租约是有序路径的服务端不变量）：**被拒队列在持有者放手后被下一轮对账重试拿下**（含 60s 外部持有者排除"靠到期通过"，并断言对账不逐走活持有者）、**成员加入与离开收敛到新平衡**（先让出后接管；换手即停在已提交位点即排水先于 release 的可观测后果；新 owner 从组位点续读不重放旧尾）、**崩溃有序实例的队列在租约到期时被接管**（空窗拆为剩余租约 + 轮询残余两段分别断言并记日志，已提交不重放、空窗期不丢、重复恰 1 条）、**崩溃并发实例的队列在一个对账 tick 内即被接管，不等租约到期**（`setOrderly(false)`，全程租约表恒空，接管空窗仅一个 reconcile tick，实测远短于有序路径，§7.4）（§7.4）                                                                                                     |

**吞吐实测**：

| 场景               | 条数  | 耗时   | 吞吐            | 消费完整性 |
|--------------------|-------|--------|-----------------|------------|
| sync               | 1000  | ~420ms | ~2.4k msg/s     | 全收       |
| async              | 5000  | 366ms  | 13.7k msg/s     | 全收       |
| async + SYNC_FLUSH | 5000  | 346ms  | 14.5k msg/s     | 全收       |
| async（大流量）    | 20000 | 627ms  | **31.9k msg/s** | 全收       |

两个值得注意的现象：

- **SYNC_FLUSH 不慢于 ASYNC_FLUSH**（14.5k vs 13.7k）：组提交把 fsync 摊薄到整批，突发下反而占优——正是精读文章里"组提交是同步刷盘高吞吐的成因"的实证；
- **吞吐随批量上升**（5000 条 13.7k → 20000 条 31.9k）：固定成本（建连、预热、JIT）被更大批量摊薄，且 inflight 窗口让管道持续满载。

本节是含 RPC 往返的 demo 口径（单连接天花板量级）。绕过网络、单 JVM 直驱 `MessageStore` 内核的极限吞吐（≈2.6~2.8M msg/s，瓶颈在写侧全局锁）另见 [store-benchmark.md](store-benchmark.md)，压测工具为 `run-sample.sh bench-store`。

## 11. 与 RocketMQ 的简化对照

| 机制               | RocketMQ                                                                                                                                                                                                                                                                                                                                                                                          | jaws-store                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             | 简化的代价                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
|--------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 文件预分配         | AllocateMappedFileService 异步预创建 + mlock                                                                                                                                                                                                                                                                                                                                                      | 创建时同步预热 + 启动期预分配首文件                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    | 滚动瞬间付预热成本（低频）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| 恢复               | checkpoint + 正常/异常退出分支                                                                                                                                                                                                                                                                                                                                                                    | 只扫描末文件 + CQ 全量重放                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             | 启动 O(全量)，无 checkpoint 簿记                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| 位点               | broker 端集中存储（`consumerOffset.json` / RocksDB V2）+ 客户端内存表（5s 攒批提交）+ 过期清理 + 多种起始策略                                                                                                                                                                                                                                                                                     | 内存表 + properties 快照 + commit/query/maxOffset RPC（§7.3），客户端不留副本、per-batch 提交                                                                                                                                                                                                                                                                                                                                                                                                                          | 无位点过期清理、无广播模式分叉、新组只能从尾部起（不可选 earliest/时间戳）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| 消费流控           | ProcessQueue 多维阈值                                                                                                                                                                                                                                                                                                                                                                             | 本地缓存计数单阈值                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     | 够演示，不够生产                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| 长/短轮询切换      | 经典 suspend 值驱动 + LitePullConsumer 应用 poll 定频；Pop 模式另有具名 longPollingEnable 开关                                                                                                                                                                                                                                                                                                    | suspend 值单参数驱动；短轮询空结果靠 ScheduledExecutor 定频退避（非 sleep）                                                                                                                                                                                                                                                                                                                                                                                                                                            | 无 Pop 模式与具名开关                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| 刷盘               | 异步/同步/组提交 + 刷盘链                                                                                                                                                                                                                                                                                                                                                                         | 节拍器 + swap-list 组提交                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              | 无 transientStorePool（读写分离堆外池）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| 请求线程池         | 按请求类型拆 ~14 个专用池，`sendMessageThreadPool` 与 `pullMessageThreadPool` 相互独立——写突发再猛也占不满服务读的线程，是饥饿隔离                                                                                                                                                                                                                                                                | put/pull 都跑在同一个 RPC 派发池上（`min=max=200` prestart，§8），不做读写分池；队列是准入额度而非队长，且无队头清理，三件同伴机制逐件状态见 §8.1                                                                                                                                                                                                                                                                                                                                                                      | 写突发把派发 worker 全堵在全局 `putMessageLock` 上排队时，同池的 pull/query 可能拿不到线程（RPC 闭环压测里的 `40002 full thread pool`，它的开关是准入线 `maxWorkerThreads + workerQueueSize` 而非线程数，见同文 §11/§12）；但两道墙都不在线程数：含消费的 RPC 闭环写天花板 ~120–130k/s 来自单条共享连接上的序列化 + 派发 + ASYNC_FLUSH 流水（连接按 host:port 共享，加生产者线程不加连接，见 §7 连接模型与 [store-benchmark.md §10](store-benchmark.md)；该数是闭环读数——这一天花板既不按生产者线程数均摊、也不是 broker 纯写墙，摘掉 consumer 后同一 broker 到 ~170k/s，见同文 §13），全局 `putMessageLock` 则是内核直驱 ~2.7M/s 的那道墙（同文 §4），拆池两道都挪不动，单 master 演示规模下分池零提速，故只在类注释与本表记录 RocketMQ 的做法、不实现 |
| 高可用             | 主从复制 / Dledger Raft                                                                                                                                                                                                                                                                                                                                                                           | 无（多 master 分片不是 HA）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            | 单实例数据无冗余，宕机期间该分片不可用                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| 集群组织           | broker 组主从 + NameServer 路由 + rebalance                                                                                                                                                                                                                                                                                                                                                       | 多 master 分片 + 注册中心发现 + **客户端自主 rebalance**（成员通道 + 纯函数分配 + 定时对账，无协调者，§7.4）                                                                                                                                                                                                                                                                                                                                                                                                           | 无 broker 端再均衡协议：分配全靠各实例本地算；并发模式（默认）不排他、崩溃接管只受"成员发现 + ≤1 个对账 tick"封顶（不等租约，§7.4），有序模式（`setOrderly(true)`）下排他才由租约兜底、崩溃接管需等剩余租约；不做粘性分配，成员数一变就重排整组切分（sticky / 一致性哈希那档只减迁移量，尚未做）                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| 成员变化推送         | broker 主动推送：成员注册/摘除触发 `ConsumerGroupEvent.CHANGE` → `Broker2Client.notifyConsumerIdsChanged` 借对称 remoting 反向写 request 帧（oneway 到消费者已建连接）→ 客户端 `ClientRemotingProcessor` 收到即 `rebalanceImmediately()`；20s 定时 / 1s 快档只是兜底，心跳通道激活等客户端自身观测的唤醒另算 | 推送源是注册中心而非 broker（成员权威在注册中心，broker 只有租约/位点表，§7.4）：[PeerDirectory](../../jaws-store/src/main/java/org/hongxi/jaws/store/client/PeerDirectory.java) `start(callback)` 在 ephemeral 注册后向中心 `subscribe`，任一中心的事件通道（Harbor 双向流 / Nacos 监听 / ZK watcher / 进程内 LocalRegistry）触发即回调；回调跑在中心推送线程，只做一次 `pumpExecutor.execute(refreshPeers)` marshal 回单一串行点（§7.4），复用同一条 `refreshPeers→diff→rebalance` 管线；`subscribe` 失败静默降级、不改裸 TCP 协议与帧格式 | 与轮询共存而非取代：5s tick 仍是兜底（补事件通道漏掉的变更），`NOT_LEASED` 让位仍是第二条事件触发；崩溃接管的名单 tick 段从「最坏晚一个 5s tick」压到「事件到达即刷」，但并发/有序两式剩余的空窗仍受 §7.4 空窗表其余段（剩余租约等）封顶，推送只吃掉其中一段 |
| 订阅类型           | 无此概念，改用两种 messageModel：集群消费（rebalance 把队列在实例间分摊）、广播消费（每实例全量）                                                                                                                                                                                                                                                                                                 | 两种消费模式共用一条订阅轴，由 `setOrderly` 切换：**并发（默认）= RocketMQ 集群消费语义**——rebalance 把队列在实例间分摊，不做服务端排他（`exclusive=false`，claim/renew/release 均不触发），收敛窗口内允许重复（at-least-once）；**有序（`setOrderly(true)`）= 按 Pulsar Exclusive 做成服务端不变量**——内存租约表（ConsumerLeaseStore）+ 单线程投递，一组一队列一个活跃持有者，同组第二个抢同一队列的 claim 被拒、非持有者的 pull/commit 被围栏（§7.1、§7.4）；两式并行度都 = 队列数，位点是单一偏移即 cumulative 形状 | 租约只在内存、不落盘，且**仅有序模式启用**：broker 重启即清空，靠客户端续约/重新认领恢复；有序到期接管有 lease 空窗（旧持有者停续到下一个 claim 成功之间，三段拆解与实测见 §7.4），并发则无租约、无此空窗；仍是"下一台先到先得"、无 standby 与优先级；不对外暴露当前持有者（无 metrics，见"可观测"行），只能从日志与 `NOT_LEASED` 反推；**红线：同组内 `orderly` 必须一致，混用会让并发实例绕过有序实例的租约、独占与全局序同时塌陷**；消费侧线程形状与顺序语义见 §7.5                                                                                                                                                                                                                                                                                  |
| 索引落空处理       | 派发内原地重试 30 次 × 1s，仍失败则跳过该单元并 `makeLogicsQueueError` 熔断写入（RocksDB 版则抛异常、位置持住由外层 1ms 重试）                                                                                                                                                                                                                                                                    | 50ms 起指数退避（上限 1s）重试同一条记录，越界（默认 30 次）则置不可写位、写入回 `SERVICE_NOT_AVAILABLE`；位点始终持住，自愈自动清位（§4.2）                                                                                                                                                                                                                                                                                                                                                                           | 熔断只关写入口，不对外暴露健康状态（无 metrics，见"可观测"行），运维侧只能从那条 ERROR 日志发现                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| 空间回收           | DeleteMapFileService 定期删过期文件 + disk full 优先                                                                                                                                                                                                                                                                                                                                              | mappedFile 粒度过期删除 + 磁盘水位强制删（§6.1），联动 CQ 与 min offset                                                                                                                                                                                                                                                                                                                                                                                                                                                | 无 per-queue 精细过期 / 切片竞态，整文件为粒度                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| 可观测             | 多维度 metrics + 外部监控对接                                                                                                                                                                                                                                                                                                                                                                     | 无：只有日志，加上 `getPullCount()` 一个测试探针                                                                                                                                                                                                                                                                                                                                                                                                                                                                       | 哑雷式故障（磁盘撑爆、reput 滞后、page cache 失速）只能从日志与拒收状态码反推                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| 批量发送           | 客户端 autoBatch 自动攒批 + 批量接口                                                                                                                                                                                                                                                                                                                                                              | 仅显式批量（一次 RPC 共享一次 fsync 屏障，§7.2）                                                                                                                                                                                                                                                                                                                                                                                                                                                                       | 无服务端自动攒批                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| 消息属性           | `Message.properties`（Map）+ `MessageConst` 系统键（KEYS/TAGS/DELAY/UNIQ_KEY/TRAN_MSG…）+ SQL92 按属性过滤（ConsumerFilterManager）+ propertiesString 编解码                                                                                                                                                                                                                                      | 紧凑二进制 KV 尾（`propCount` + 每项 `keyLen/key/valLen/val`）原样透传给消费端；无属性零字节、老记录 decode 得 null，故不 bump magic（§3.1）                                                                                                                                                                                                                                                                                                                                                                           | 无系统键语义、无服务端属性过滤与属性索引：延迟/事务标记、SQL92 过滤这些靠属性的上层特性，都得自己在这块地基上再造                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| 线上格式与解码位置 | 写：`SendMessageRequestHeader`（JSON）装 `topic / queueId / properties` 串，`tags` 无独立字段（是 properties 里的 `TAGS` 键），body 走 `RemotingCommand.body` 独立裸字节段、不碰序列化器；读：`GetMessageResult` 是 mmap 切片、**一条不解码**，`transferMsgByHeap`（develop 分支默认 true）拼成连续 `byte[]` 或 `ManyMessageTransfer` 零拷贝写出，`List<MessageExt>` 由客户端 `decodesBatch` 产生 | 写：`StoreMessage` 整个 POJO 经 JSONB（body 是其中一个字段，原生二进制、不膨胀），broker 还原 POJO 后由 `MessageCodec` 编进 CommitLog（§3.1）；读：broker 逐条 `MessageCodec.decode` 成 `List<MessageView>`，整个 `PullResult` 经 JSONB 回包（§4.1）                                                                                                                                                                                                                                                                   | 写侧只多一次 body 的打包/解包；**读侧差距大得多**——把客户端该干的解码与对象化搬到了 broker，还多付一次序列化，是「请求线程池」行那个"序列化 + 派发 + ASYNC_FLUSH 流水"天花板的组成部分（见 §11.1）                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                      |

每一处简化都是声明式的：范围钉死在存储内核 + 薄客户端，把"为什么这样设计"留给五篇精读文章，把"最小可运行实现"留在代码里。

### 11.1 线上格式与解码位置：与 RocketMQ 的三处差异

本模块复用 jaws 协议承载 MQ 语义（§7 契约十个方法全 `CompletableFuture`），没有自建传输层，于是线上格式与解码位置都跟着 RPC 走。这一处比表里其余各行都更本质——它不是"少做了一个功能"，而是同一件事换了个位置做。

**写路径：字段两边都要编两次，body 是唯一实质差异。** RocketMQ 的 `SendMessageRequestHeader`（继承 `TopicQueueRequestHeader`）承载 `producerGroup / topic / defaultTopic / defaultTopicQueueNums / queueId / sysFlag / bornTimestamp / flag / properties / reconsumeTimes / unitMode / batch / maxReconsumeTimes`，由 `RemotingCommand` 的 customHeader 以 JSON 序列化；**body 不在 header**，走 `RemotingCommand.body` 这一段独立裸字节，完全不碰序列化器。`tags` 也没有独立 header 字段——`Message.setTags` 的实现就是 `putProperty(MessageConst.PROPERTY_TAGS, tags)`，它只是 properties 串里的一个系统键，与 KEYS / UNIQ_KEY / DELAY 同住；而 properties 在 header 里是**一个字符串**（`MessageDecoder.messageProperties2String` 拼分隔符串），broker 侧 `SendMessageProcessor` 再 `string2messageProperties` 还原成 Map。取完才交给 CommitLog 编码——所以**字段层面两边一样都要"线上编一次、存储再编一次"**。

本模块这边，`StoreMessage` 整个 POJO 经 JSONB 序列化（§7.2 的 `WriteClassName` + autoType 白名单），body 是其中一个字段；JSONB 对 `byte[]` 是原生二进制类型，写原始字节加长度前缀，**不 base64、不膨胀**，所以差别不在体积。准确说法不是"body 被编两次"，而是**存储层编码的输入是 RPC 反序列化产出的 POJO、不是线上字节**——§3.1 的 44B 定长头与变长尾由 `MessageCodec.encode` 从 POJO 字段重新拼装。一次 put 的 body 拷贝链因此是：应用 `byte[]` → JSONB 缓冲 → 新 `byte[]` → 输出流 / ByteBuf → 网络 → `readFully` 的 `byte[]` → JSONB 解析出的 POJO body → ThreadLocal direct buffer → mmap；RocketMQ 基本只有"ByteBuf → mapped buffer"这一跳。

**读路径：解码位置整个挪到了 broker。** RocketMQ 的 `GetMessageResult` 里是 `List<SelectMappedBufferResult>`（mmap 切片）与对应的 `List<ByteBuffer>`，**一条消息都没解码**。写出有两条路（`DefaultPullMessageResultHandler`）：`transferMsgByHeap=true`（develop 分支默认）时 `readGetMessageResult` 分配一个 `bufferTotalSize` 的 ByteBuffer 把切片原样 `put` 进去（只顺手读 `sysFlag` / `storeTimestamp` 做统计），`response.setBody(r)`；`false` 时用 `ManyMessageTransfer`（`FileRegion`）把 header 与切片零拷贝直接写进 socket。响应 header 只带 `nextBeginOffset / minOffset / maxOffset` 这类元信息，**`List<MessageExt>` 是客户端 `PullAPIWrapper.processPullResult` 调 `MessageDecoder.decodesBatch` 才产生的**。

本模块是 broker 端逐条解码：[MessageStore](../../jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 按 §4.1 的数组寻址拿到 CQ 单元，再 `commitLog.getMessage(commitLogOffset, size)` → `MessageCodec.decode` 成 `MessageView`（分配 body `byte[]`、topic 与 tag 的 `String`、properties 的 `LinkedHashMap`），装进 `List<MessageView>` 随 `PullResult` 整体 JSONB 回包；记录边界在 broker 就切好了，客户端拿到即是对象。tag 的两阶段过滤不构成差别：broker 侧只比 CQ 单元里的 `tagsCode` 哈希（§4.1），记录里照样带 tag 原文供客户端精筛，RocketMQ 同形。

| 环节             | RocketMQ                                          | jaws-store                                             |
|------------------|---------------------------------------------------|--------------------------------------------------------|
| 写侧线上格式     | header（JSON）装字段 + body 独立裸字节段          | 整个 `StoreMessage` POJO 经 JSONB，body 是其中一个字段 |
| 读侧 broker 手里 | mmap 切片，一条不解码                             | 逐条 `MessageCodec.decode` 成的 `List<MessageView>`    |
| `List` 在哪产生  | 客户端 `decodesBatch`                             | broker，随 `PullResult` 整体回包                       |
| 读侧 broker 开销 | 一次切片拼接（heap 模式）或零拷贝（`FileRegion`） | 逐条解码 + 对象化 + 一次 JSONB 序列化                  |

**代价：读侧差距远大于写侧。** 写侧只多一次 body 的打包与解包；读侧则是把 RocketMQ 客户端该干的解码与对象化整个搬到了 broker，还额外付一次序列化——RocketMQ 的 heap 模式只分配一个 `bufferTotalSize` 的大数组装下全部切片，本模块则要为每条消息分配 body / topic / tag / properties 再整体打包一份，开销落在派发 worker 上。这正是表里「请求线程池」行那个"含消费的 RPC 闭环写天花板 ~120–130k/s 来自单条共享连接上的序列化 + 派发 + ASYNC_FLUSH 流水"的组成部分：连接按 host:port 共享、加生产者线程不加连接（§7 连接模型），编码在调用线程完成（`NettyClient.request` 里 `JawsCodec.encode`），socket 写出收敛到那条连接的一个 EventLoop；实测见 [store-benchmark.md §10](store-benchmark.md)。

要说清的是，这条差异**不是简化，而是用 RPC 承载 MQ 语义的必然代价**：RocketMQ 自建 `RemotingCommand` 传输层，换来 body 免序列化与读路径零解码；本模块复用 jaws 协议，换来零协议成本与全链路异步的真实用场——长轮询挂起正是靠"接口返回 `CompletableFuture` + 框架完成式回包"这套契约才成立（§4.6）。要消掉这两处只能让 RPC 层绕过 POJO 直传存储格式字节，那要动协议与编解码，属架构分叉，本模块不做。

## 12. 补充知识：缺页（Page Fault）

§3.3 的 mmap 预热与 §5 的刷盘都反复提到"缺页"，这里补一段底层机理，便于理解那两个成本为什么存在、为什么要挪出写入路径。

### 12.1 虚拟内存与按需分页

进程看到的是连续的虚拟地址空间，而非物理内存。内核把它切成固定大小的**页**（Linux 通常 4KB），用页表维护"虚拟页 → 物理页框"的映射。关键在于映射是**按需建立**的：`mmap` 一个文件（或 `malloc` 一块内存）只是登记"这段地址将来对应什么"，并不立刻分配物理页、也不填页表项。

CPU 访问某地址时由 MMU 查页表翻译。若目标页当前没有有效映射，硬件触发异常陷入内核——这就是**缺页中断**：内核分配物理页框、建立映射（文件映射则关联到 page cache 里的页），必要时发起磁盘读，然后回用户态重执行那条指令。全程对应用透明，但代价高——用户态到内核态的切换走系统调用路径，微秒级，比一次普通内存访问（纳秒级）慢几个数量级，且缺页期间**线程被挂起**。

### 12.2 三类缺页

| 类型         | 触发场景                                      | 代价                               |
|--------------|-----------------------------------------------|------------------------------------|
| 无效访问     | 地址根本没映射（越界、NULL）                  | 直接 SIGSEGV，不恢复               |
| 主缺页 major | 页需从磁盘读入（mmap 冷数据、被回收后又访问） | 最贵，含磁盘 IO                    |
| 次缺页 minor | 数据已在 page cache，只需分配页框 + 建映射    | 无 IO 但仍陷内核；写新页还要先清零 |

本模块关心的是第三类：`mmap` 一个新 commitlog 文件后，**第一次**触碰每一页都是一次 minor fault——内核要分配页框、把稀疏文件的实际尺寸撑到该页、建页表项。

### 12.3 回扣 §3.3：为什么预热要 write-then-force

§3.3 新建文件时逐页（4KB 步进）写零，正是主动把上述 minor fault 一次性提前触发掉：

- **不预热**：虚拟映射建好但物理页全缺，第一条真实 append 落到哪页就在哪页现场缺页——写线程卡在内核分配页框/扩展文件，而这发生在持有全局 `putMessageLock` 的临界区里，直接制造延迟毛刺；§3.2 的 page cache 失速探针（持锁超 1s 判忙）抓的就是这类卡顿。
- **预热不 force**：写零让每一页都变成脏页留在 page cache，第一次真实 fsync 要背整个文件的写回（§5 的第二阶段），组提交首批直接超时。

所以"逐页写零 + `force(false)`"两步 = 把**缺页成本**和**脏页写回成本**都从写入/fsync 关键路径挪到文件创建阶段。Linux 上的等价手段是 `madvise(MADV_POPULATE_WRITE)` 或 `MAP_POPULATE` 一次性预触发，RocketMQ `warmMappedFile` 的 mlock 意图相同。

## 13. 补充知识：Pulsar Exclusive vs Shared

§7.1 拿 Pulsar 四式给订阅类型定位，§7.4 又让同组实例把队列摊开分食——容易生出疑问："Exclusive 多实例也分摊，Shared 也分摊，消费效果不是差不多吗？"确实有一个交叠区间，但摊的单位不同，差异会连锁到顺序与位点形状上。这根轴在这里一次讲清。

### 13.1 分摊的粒度：bundle 级 vs 消息级

- **Exclusive**：分摊的单位是**分区/bundle**——一个分区同一时刻只有一个 reader，多实例把分区集合切开各管各的；实例数超过分区数，尾部纯 standby。非分区 topic 上高下立判：多实例只有 1 个活跃，其余等待接管（Failover 形状），根本不摊。
- **Shared**：分摊的单位是**单条消息**——同一订阅（同一 cursor）内多个消费者 round-robin 分派同一条逻辑流的消息，所有实例同时在消费，没有"谁拥有哪段"的概念。

所以"多实例都分摊"只在 **partitioned topic + 均衡负载 + 不需要顺序**的交叠区间里表面成立：一个分地盘，一个分活。

### 13.2 Exclusive 顺带买到的两样东西：顺序与 cumulative ack

- **顺序**：Exclusive 在分区级天然分区内有序（一条流一个读者）；Shared 把同一分区的消息散给不同消费者，到达序与完成序都不保证。
- **ack 形状**：Exclusive 对应单一 cumulative 偏移——一个 offset 说"到这为止全做完"。Shared 的订阅内有多个工人并发干活，一条 cursor 位置表达不了"各自做到第几条"，所以 Pulsar 明确禁止 Shared / Key_Shared 用 cumulative ack，必须**逐条 ack** + `ackTimeout` 按条兜底重派（掉线消费者未确认的消息超时重投）。这正是 §7.1 那句"要做 Shared 先得有逐条 ack 契约"的另一面：不是派发逻辑没写，是位点账本的形状先撑不住。

### 13.3 运维面与 jaws-store 的定位

| 维度       | Exclusive（队列/分区级，jaws 同形）                        | Shared（消息级）                    |
|------------|------------------------------------------------------------|-------------------------------------|
| 热点扩容   | 热点队列加实例救不了，并行度上限 = 队列数（§7.5）          | 单队列热点也能被实例摊平            |
| 消费者掉线 | 该队列停摆待接管（jaws：租约到期 + 对账，空窗量化见 §7.4） | 其余消费者继续，未 ack 的按超时重派 |
| 重复/乱序  | 接管窗口内可重复、不乱序（单一偏移推进保证）               | 天生乱序，掉线还叠按条重投          |

Key_Shared 是两式之间的折中：同 key 有序 + 多实例分摊，同样要逐条 ack。jaws-store 的取舍已写在 §1 边界表里，且刻意对齐 RocketMQ 自己的分裂：**并发消费（默认）就是集群消费那一式**——靠 §7.4 的客户端自主 rebalance 把队列在实例间分摊，不做服务端排他（不认领租约），收敛窗口内允许重复；**只有有序消费（`setOrderly(true)`）才把排他做成服务端不变量**（租约，§7.1）——正如 RocketMQ 只在 `RebalanceLockManager` 里为有序锁队列。两式都仍是"一队列一读者 + cumulative 偏移"的账本形状（并发下同一队列同一时刻通常只有一个实例 pump，只是服务端不强制）；要跨到 Shared 那半边，先付的不是派发逻辑，是位点账本形状这笔账。

最后给 RocketMQ Pop 模式一个坐标，它约等于 **RocketMQ 版的 Shared**：5.0 起支持消息级分摊——无 rebalance、无 assignment，一次 pop 带 `invisibleTime` 从队列**借出** N 条，同一队列可被多个消费者并发消费，未 ack 的到期自动重派（broker 端 checkpoint 滑动窗口 + revive topic 裁决，全部 ack 才推进累积位点），并行度就此与队列数解耦——恰是上表第一行 Exclusive 那一列救不了的热点场景。顺序的补救也同构：Pop 的 ORDERLY 模式在 broker 端给队列加锁、一次只放一批可见，等于退回队列级排他；Pulsar 则用 Key_Shared 按 key 哈希保住部分顺序。两条路线证明的是同一件事：分摊粒度与顺序/ack 账本是绑定的，动一边就得动另一边。这也是 §1 边界表里"不做 Pop"与"不做 Shared / Key_Shared"其实是同一笔账的缘由——`group@topic@queueId -> long` 这一条偏移，既撑不住并发工人（Shared），也撑不住按条借出（Pop）；RocketMQ 想要消息级分摊时，同样得先把逐条 ack 这套账本补出来。