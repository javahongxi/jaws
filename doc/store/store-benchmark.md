# jaws-store 内核极限吞吐压测

`store-benchmark.md` 是 jaws-store 吞吐口径的事实源，分两段：§1–§8 绕过 RPC、单 JVM 直驱 `MessageStore` 测引擎本身的天花板（写侧全局锁 + mmap + page cache + 过期回收，链路上没有任何网络与序列化，工具 [StoreBenchmark](../../jaws-samples/jaws-sample-store/src/main/java/org/hongxi/jaws/sample/store/StoreBenchmark.java)，`run-sample.sh bench-store`）；§9–§13 走真实的 `StoreProducer → StoreBroker → StoreConsumer` RPC 链路测端到端吞吐（工具 [StorePipelineBenchmark](../../jaws-samples/jaws-sample-store/src/main/java/org/hongxi/jaws/sample/store/StorePipelineBenchmark.java)，`run-sample.sh bench-store-rpc`）。与 [benchmark.md](../performance/benchmark.md)（通用 RPC 端到端 QPS，约 14 万）和 [store.md §10](store.md)（demo 级 31.9k msg/s，含 RPC 往返）互补；机制细节回链 store.md 对应章节。

**先给结论**：本文先后量出四个速率，分属四种口径，不能混用——

| 口径                             | 数值                                        | 测法                     | 墙在哪                                                      |
|----------------------------------|---------------------------------------------|--------------------------|-------------------------------------------------------------|
| 引擎天花板（绕过 RPC、内核直驱） | **≈2.6–2.8M msg/s**（均值 2.71M，≈555MB/s） | §1–§8 `bench-store`      | 写侧全局 `putMessageLock` 串行 memcpy                       |
| 含消费的 RPC 闭环（三进程同机）  | **≈120–130k/s**                             | §9–§12 `bench-store-rpc` | broker 派发池准入线（40002），非消费连接                    |
| 单 producer 进程极限             | **≈157k/s**                                 | §13（无 consumer）       | 客户端 1 调用线程 + 1 写 EventLoop 吃满 1 核，broker 未饱和 |
| broker 纯写墙                    | **≈170k/s**（2 进程吃满）                   | §13（无 consumer）       | 单服务台串行点，加进程只切队不抬顶                          |

三个要点：① **内核 2.6~2.8M 与 RPC 层的 ~21× 差距即 RPC 税**（序列化 + 派发 + 网络往返），量级对齐 [benchmark.md](../performance/benchmark.md) 的 ~14 万 QPS。② **~120–130k 是含消费闭环读数**——consumer 同机抢 CPU、且它的 pull/commit/query 与写侧抢同一份额度；摘掉 consumer 后同一 broker 的纯写墙到 **~170k**（高约 30%）。③ `producers` 是**生产者线程/引用数而非连接数**——jaws 客户端按 host:port 共享连接（见 [store.md §7](store.md)），同进程内始终一条 TCP 连接 + 一个写 EventLoop，且**速率不得按线程数均摊**（§13 实测单线程即 157k/s）。下面 §1–§8 讲引擎口径，§9–§13 讲 RPC 口径，每节先给结论再摆数据。

## 1. 环境与负载形状

- 机器：macOS arm64（Apple M2）/ 内置 NVMe / Temurin JDK 21；
- 负载：单 topic `bench-topic`（11B）× 8 队列轮转，消息体 128B，编码后 185B（`MessageCodec.calTotalSize(128, 11, 0, 0)`），加 CQ 单元 20B，**每条 205B**；
- 刷盘：ASYNC_FLUSH（`syncFlush=false`），极限口径取最高 TPS；
- 驻留预算：retention=60000ms、cleanupInterval=3000ms、diskRatio=75%、diskStopRatio=85%、keepFiles=2（§2 的乘法线与两层保险）；
- commitlog 后台预建开启（`commitlogPreallocateEnabled` 默认 true）：1G 文件由 `AllocateMappedFileService` 在写锁外建好并 warmUp，滚动时写路径只做摘用（§5、§6）；
- 生产者 16（对照轮 32）个线程开环发送，`putMessageAsync(...).join()` 记单条延迟；消费者每队列 1 个泵线程短轮询批量拉取（`pullBatch=256`），位点只存压测进程内存。

## 2. 方法：开环阶梯 + 驻留预算 + 硬停保险

**开环（open-loop）而不是闭环**。每档给定固定目标速率（`-Dsteps` 阶梯，0 = 自由跑），生产者用 `parkNanos` 发牌照速投递，不管观测到的延迟如何。闭环压测里"存储变慢"会表现为压测端自己变慢，极限点被测量行为吃掉；开环下存储变慢表现为 **backlog 增长与拒写码**，发牌器绝不替引擎减速。判定规则（每档窗口差分，非全局累计）：

| verdict         | 含义                                                               |
|-----------------|--------------------------------------------------------------------|
| KEEP_UP_OK      | 档位内 backlog 持平、零拒写——消费跟得上生产                        |
| BACKLOG_GROWS   | backlog 斜率越限——积压开始复利，逼近极限                           |
| REJECTED        | 出现任何拒写（`OS_PAGE_CACHE_BUSY` / `SERVICE_NOT_AVAILABLE`）即标 |
| PACER_SHORTFALL | 仅限速档：发牌器自身没吐出目标速率（harness 限制，非引擎结论）     |

**磁盘不打满是设计出来的，不是赌的**。驻留量只有一个来源（机制见 store.md §6.1）：

```
驻留字节 ≈ 写速率 × (fileRetentionMillis + cleanupIntervalMillis + 一个文件的滚动粒度)
```

于是开局把 TTL 压到 60s、清理节拍压到 3s（默认 72h/60s 在 555MB/s 写入下要驻留 100TB 量级，任何盘都装不下），并按上式对峰值档预测驻留、对比卷剩余空间打印 SAFE/EXCEED 预算行。保险有两层：`diskMaxUsedSpaceRatio=75` 让引擎自己走水位强制删（store.md §6.1），采样线程另按 `diskStopRatio=85` 直接停掉生产者——对应 RocketMQ 磁盘满拒写的同款兜底。实测全程没有触到任何一层（§7）。

## 3. 结果

四轮实测（`STORE_PATH` 每轮开局清空，跑完即删）：

| 轮次  | 配置                            | 自由跑 accepted | consumed    | 拒写 | max put  | stalls | commitlog 驻留    |
|-------|---------------------------------|-----------------|-------------|------|----------|--------|-------------------|
| run A | 16 生产者 / 8 泵，阶梯 + 自由跑 | **2,618,886/s** | 2,565,515/s | 0    | 2405.8ms | 285    | 32 文件 / 34.36GB |
| run B | 16 生产者 / 8 泵，`STEPS=0`     | **2,796,733/s** | 2,750,871/s | 0    | 1353.5ms | 267    | 30 文件 / 32.21GB |
| run C | 16 生产者 / 8 泵，`STEPS=0`     | **2,772,411/s** | 2,767,348/s | 0    | 1054.0ms | 360    | 30 文件 / 32.21GB |
| run D | 32 生产者 / 8 泵，阶梯 + 自由跑 | **2,644,882/s** | 2,641,799/s | 0    | 1072.9ms | 480    | 32 文件 / 34.36GB |

**极限 ≈ 2.6~2.8M msg/s，四轮均值 2.71M（极差 6.6%）；按每条 205B 折算 commitlog ≈ 501MB/s、含 CQ 索引 ≈ 555MB/s**。run A 的自由跑档比 B/C 低约 6%，落在跨窗口波动内，按 [benchmark.md](../performance/benchmark.md) 纪律（多轮报均值极差，单点差值不作结论）不归因。

逐档读数（限档每档 30s、自由跑 60s；四轮 `lost` 全档为 0）：

| 档位   | run A（P=16）max / stalls | run D（P=32）max / stalls | backlog 起→止（A / D） | verdict    |
|--------|---------------------------|---------------------------|------------------------|------------|
| 50k    | 18.5ms / 16               | 19.0ms / 32               | 47→20 / 31→55          | KEEP_UP_OK |
| 100k   | 1.1ms / 0                 | 2.4ms / 0                 | 47→78 / 47→110         | KEEP_UP_OK |
| 200k   | 2.9ms / 0                 | 1.0ms / 0                 | 95→128 / 259→96        | KEEP_UP_OK |
| 400k   | 1.7ms / 0                 | 9.4ms / 0                 | 181→0 / 434→0          | KEEP_UP_OK |
| 自由跑 | 2405.8ms / 285            | 1072.9ms / 480            | 1369→0 / 0→0           | KEEP_UP_OK |

"消费速度刚好能应付生产"的拐点判定：限档 50k~400k/s 每一档 backlog 都持平（斜率 ±20/s 量级）、四轮 `lost=0`（清理从未跑在消费者前面），直到自由跑 2.6~2.8M/s 消费仍然 1:1 跟平——**这台机器上拐点不在消费侧，写侧天花板先到**。

## 4. 瓶颈归因：全局锁内的串行段，不是线程不够、不是磁盘、不是回收

证据链三条，全部来自 §3 同一批数据：

1. **32 生产者不比 16 生产者快**（run D 2.64M vs run A/B/C 2.62~2.80M，均值持平），且单条平均延迟翻倍（限档 1~2µs → 2~4µs，自由跑 6µs → 12µs）——加并发只加锁排队，典型的全局串行点饱和特征（store.md §3.2 的 `putMessageLock`：临界区 = 位点分配 + patch + 一次 memcpy）。
2. **瓶颈不在读**：8 个泵线程全程跟平 2.6~2.8M/s，pull 走 CQ 数组寻址 + CommitLog slice（§4.1），零竞争零拒读——读侧还有富余，写侧先到顶。
3. **瓶颈不在盘与回收**：retention=60s + cleanup=3s 下驻留稳定贴在 §2 的乘法线上（§7），卷水位最高 49.4%，离 75% 强制删线很远；四轮 `lost=0`，回收从未落后于消费。

也就是说，极限由"单线程 memcpy 进 mmap + 锁交接开销"决定。这与 RocketMQ 同构——它的 CommitLog 写路径同样以 putMessageLock（或自旋锁）串行 append，单 broker 百万级 TPS 的口径来自同一条缝。想再往上只剩两路：多 master 分片横向扩（store.md §7.1，压测对象是单实例）或把锁段改无锁 ring buffer 预分配（复杂度陡增，超出实践模块定位）。

## 5. 尾延迟：限档毫秒级，天花板仍留秒级毛刺

commitlog 的 1G 文件由 [AllocateMappedFileService](../../jaws-store/src/main/java/org/hongxi/jaws/store/AllocateMappedFileService.java) 在写锁外提前建好并 warmUp（逐页触写 + `force(false)`），滚动时 `getLastMappedFile`/`rollNextFile` 走 `createOrAdopt` 直接摘用后继（机制见 [store.md §3.3](store.md)）。四轮的延迟形状：

| 档位   | max put（P=16 / P=32） | stalls（>10ms） | 拒写 |
|--------|------------------------|-----------------|------|
| 50k    | 18.5ms / 19.0ms        | 16 / 32         | 0    |
| 100k   | 1.1ms / 2.4ms          | 0 / 0           | 0    |
| 200k   | 2.9ms / 1.0ms          | 0 / 0           | 0    |
| 400k   | 1.7ms / 9.4ms          | 0 / 0           | 0    |
| 自由跑 | 2405.8ms / 1072.9ms    | 285 / 480       | 0    |

1. **非饱和段尾刺在毫秒级**：限档 50k~400k 的 max put 落在 1.0~19.0ms、stalls 0~32（最大的一笔落在 50k 档，两轮同位置，未做受控实验不归因），滚动间隔（限档下 12.5~100s）远大于单次暖机耗时（~2s），写者到达时后台早已暖好、摘用即走。
2. **饱和写天花板仍留同量级毛刺**：自由跑 max 1.05~2.41s、stalls 267~480。
3. **零拒写**：四轮每一档 `rejected=0`，`OS_PAGE_CACHE_BUSY` 与 `SERVICE_NOT_AVAILABLE` 均为 0。

## 6. 后台预建的证据链：写路径不建文件，天花板下仍要等暖机

1. **写路径不建文件**：四轮里 1G commitlog 文件全部由 `StoreAllocateMappedFile` 线程创建（`Pre-allocated` 30 / 28 / 29 / 31 次），滚动全部由生产者线程摘用（`Adopted` 30 / 28 / 28 / 31 次），日志里没有任何一条由生产者线程同步建 1G 文件的记录。
2. **天花板下的等待被时间戳钉住**：`tryPreallocateNext` 在**整个 warmUp 期间持有 `createLock`**（`new MappedFile` 含逐页触写 + force 圈在锁内），而滚动走 `getLastMappedFile`/`rollNextFile` 又要抢同一把 `createLock`，且这段发生在 `putMessageLock` 之内。天花板下 1G 填充间隔（~1.9~2.3s）≈ 单次暖机耗时（~2~2.5s），**只预建一个不足以留出提前量**：写者到点时后台常还没暖完，只能阻塞到暖完那一刻才摘用——四轮里 `Adopted` 与对应 `Pre-allocated` 完成时间戳落在同一毫秒的次数为 14/30、11/28、12/28、12/31（约 39~43%），即此阻塞的直接证据。
3. **后续**：要抹平天花板下的残留，需让 successor 在滚动到来前就已暖好，三条路留作后续：① 预建深度 >1（让 ≥1 个暖好的文件排队备用）；② 降低单次 warmUp 成本（更大触页粒度 / 调整 `force` 策略）；③ 不把 warmUp 圈进 `createLock`（需给滚动一个「暖机中」的等待语义，避免重复建文件）。

复跑（§5、§6 数据取自这两条命令，`STORE_PATH` 开局自动清空）：

```bash
./run-sample.sh bench-store                 # 默认阶梯 50k~400k + 自由跑
STEPS=0 ./run-sample.sh bench-store         # 仅自由跑，专看天花板 max/stalls
```

## 7. 磁盘水位实测：乘法线成立

| 观察项   | 预算（§2 公式）                           | 实测                                             |
|----------|-------------------------------------------|--------------------------------------------------|
| 驻留量   | 555MB/s × (60s + 3s + 滚动粒度) ≈ 32~45GB | 四轮 32.21~34.36GB（30~32 个文件），贴在乘法线上 |
| 卷水位   | 起点 ~42%，预算内应远离 75% 线            | 峰值 49.4%，未触发水位强制删                     |
| 清理节拍 | 3s 一遍，需跟得上 2.7M/s 滚动             | 四轮全程 `lost=0`，回收从未落后于消费            |
| 硬停保险 | 85% 停生产者                              | 从未触发                                         |

结论：短 TTL + 短清理节拍下，极限吞吐压测的磁盘占用完全可预算、可复现，**不需要打满磁盘就能压到引擎极限**——极限点在锁，不在盘。反过来说，若保持默认 72h TTL 压 2.7M/s，十分钟内就能撑爆一块盘，水位拒写（store.md §6.1）是唯一防线。

## 8. 诚实标注与复跑

harness 自身的限制，读数时须知的三件事：

- **parkNanos 发牌天花板 ≈ 540~600k/s**：限档阶梯到这一带出现 `PACER_SHORTFALL` 是压测端定时器精度问题，高档容量数据一律取自自由跑段，不代表引擎在 540k 退化；
- **泵线程延迟拉取**：消费读的是本地内存位点 + 短轮询，无网络，消费能力读数偏乐观——这是引擎口径压测的题中之义，端到端消费口径见 [benchmark.md](../performance/benchmark.md)；
- **跨轮 ±10% 波动不归因**：四轮自由跑极差 6.6%（2.62M~2.80M）；run A 的自由跑档跟在四档限档之后、比 B/C 两轮低约 6%，未做受控实验，不归因。

复跑：默认阶梯 50k~400k + 自由跑（同口径可调 `STEPS`）：

```bash
./run-sample.sh bench-store
# 自定义：阶梯/消息体/生产者数/保留窗口
STEPS=200000,400000,0 MSG_SIZE=256 PRODUCERS=16 ./run-sample.sh bench-store
```

参数全集见 [StoreBenchmark](../../jaws-samples/jaws-sample-store/src/main/java/org/hongxi/jaws/sample/store/StoreBenchmark.java) 类头与 `run-sample.sh` usage。数据目录 `STORE_PATH`（默认 `/tmp/jaws-store-bench`）开局自动清空，跑完手工删除。

## 9. RPC 闭环压测（StorePipelineBenchmark）：极限生产下消费跟不跟得上

本节口径与前 8 节**不同**：前文绕过 RPC 直驱内核测引擎天花板，这里走真实的 `StoreProducer → StoreBroker → StoreConsumer` RPC 链路（工具 [StorePipelineBenchmark](../../jaws-samples/jaws-sample-store/src/main/java/org/hongxi/jaws/sample/store/StorePipelineBenchmark.java)，`run-sample.sh bench-store-rpc`），回答的是另一个问题——**极限生产下，单个 StoreConsumer 消费端能否跟平**。它与 [benchmark.md](../performance/benchmark.md)（RPC 端到端 QPS ~14 万）互补：benchmark.md 测小消息 RPC 往返，本节测存储链路在写读并发下的端到端吞吐与积压行为。

**分进程 + 单消费者有序排他模型**。三进程同机（broker → consumer 先 attach → producer），各自独立 JVM，规避同进程 CPU/GC 争抢压低读数。消费侧是**单个 StoreConsumer**，跑在**有序模式（`setOrderly(true)`，StorePipelineBenchmark 默认 `-Dorderly=true`）**——只有该模式下队列租约才生效：一队列只允许一个持有者，排他键是 `group@topic@queueId`（尺度在队列而不在组）；同组第二实例之所以被拒，是因为这台消费者已持有了全部 8 条队列——`claim` 就被 broker 回绝，即便挤进去也会被 pull/commit 围栏（`exclusive=true`）。故并行度只来自队列数，一个消费者订阅全部 8 队列，跑 8 个泵（pumps=queues），全部复用**一条 broker 连接**。（若改用 `-Dorderly=false` 并发模式，则不认领租约、无此围栏，同组第二实例会与服务中的那台重叠读同队列，收敛期 at-least-once；本压测取有序默认是为了读数确定。）这里的"8 个泵"是单个 `StoreConsumer` 的 **1 条 `pumpExecutor` 线程上的 8 条逻辑拉取循环**（即 8 个并发在途 `pullAsync`），并非 8 个线程——`pump()` 每步都非阻塞地发出 `pullAsync` 即返回，靠回调重Arm，故单线程足以驱动 8 队列（区别于 §1–§8 引擎口径里每队列一条真线程的阻塞式 `pumpLoop`）。分进程下 backlog 由 broker 位点测：`sum(maxOffset) − sum(committed offset)`。阶梯 50k→800k→自由跑，每档 30s，判定沿用 §2 的开环口径（`OFFER_OK`/`SEND_FAILED`）叠加消费 verdict。

首轮数据（producers=16 async / msgSize=128 / queues=8）：

| step | target | accepted/s  | failed    | send avg | verdict     |
|------|--------|-------------|-----------|----------|-------------|
| 0    | 50k    | 49,469      | 0         | 2.99ms   | OFFER_OK    |
| 1    | 100k   | 99,726      | 0         | 1.73ms   | OFFER_OK    |
| 2    | 200k   | **118,914** | 197,503   | 64.6ms   | SEND_FAILED |
| 3    | 400k   | 123,642     | 318,286   | 65.1ms   | SEND_FAILED |
| 4    | 600k   | 118,525     | 2,143     | 68.8ms   | SEND_FAILED |
| 5    | 800k   | 114,381     | 1,106,168 | 69.5ms   | SEND_FAILED |
| 6    | free   | **125,622** | 2,199,990 | 64.8ms   | SEND_FAILED |

| 消费阶段           | 实际 prod/s | 实际 cons/s | maxBacklog     | 判定                          |
|--------------------|-------------|-------------|----------------|-------------------------------|
| 50k                | ~49k        | ~49k        | ≈0             | KEEP_UP，backlog 持平         |
| 100k               | 97,090      | 97,090      | 3,056          | KEEP_UP，cons=prod            |
| 200k（实到 ~116k） | 116,632     | 115,185     | 55,833（瞬时） | cons≈prod，尖峰可排空         |
| 400k~free          | —           | —           | —              | 位点查询持续 40002 → 监控断样 |

**结论**：

1. **本轮未夹到单连接消费的真·天花板**——瓶颈先到在 broker。约 **125k/s 聚合 RPC** 处 broker worker 线程池（200 线程 + 1000 准入余量，即 1200 个在途额度；该余量现已调到 1800，见 §12）被「16 生产者写入 + 消费者 pull + 位点 commit/query」共用打满，返回 `error_code 40002: request rejected by server due to full thread pool`，写侧 accepted 封顶 ~114–126k/s，故阶梯 200k 起 producer 全部 `SEND_FAILED`。
2. **可达区间内单消费者完全跟得上**：50k、100k 处 consRate=prodRate、backlog≈0；逼近 ~120k/s 时仍贴着生产速率走，backlog 仅因个别 pull/commit 被拒瞬时抬到 ~55k 随即排空——**消费连接不是约束，broker 共享线程池才是**。
3. **t≈90s 后监控断样**：400k+ 档 broker 持续饱和，consumer 侧查询连接连续 40002/被标记 unavailable，压测端跳过所有样（进程未崩，正常跑完并 `Consumer monitor complete`）。

**方法学注记**：写侧与读侧在同一批 broker 线程上争抢，16 生产者的写压先顶到 40002，掩盖了纯读上限。要隔离单连接消费极限，须把 `producers` 压到 2–4 让写侧不饱和、把唯一瓶颈留给消费连接——复测见 §10。

## 10. `PRODUCERS=2` 隔离复测：单连接消费上限远高于写侧

同机三进程、单 StoreConsumer（1 连接、pumps=queues=8），仅把 producers 降到 2（async / inflight 512）。目的：让 broker worker 池不被写压打满，把瓶颈留给消费连接。

Producer 报告：

| step | target | offered/s   | accepted/s | failed | verdict         |
|------|--------|-------------|------------|--------|-----------------|
| 0    | 50k    | 47,860      | 47,860     | 0      | OFFER_OK        |
| 1    | 100k   | 94,338      | 94,338     | 0      | OFFER_OK        |
| 2    | 200k   | 114,346     | 114,345    | 0      | PACER_SHORTFALL |
| 3    | 400k   | 124,655     | 124,623    | 0      | PACER_SHORTFALL |
| 4    | 600k   | 126,143     | 126,142    | 0      | PACER_SHORTFALL |
| 5    | 800k   | 128,731     | 128,731    | 0      | PACER_SHORTFALL |
| 6    | free   | **127,968** | 127,970    | 0      | OFFER_OK        |

Consumer 监控（全程）：**cons≈prod，backlog 峰值仅 917 条且立即排空**，停产后归 0；无任何 40002 / unavailable。

**结论**：

1. **写侧零失败**：2 生产者不再打满 broker 线程池，§9 的 40002/SEND_FAILED 确系「16 生产者 + 消费者」共用线程池饱和所致，非链路本身。
2. **瓶颈换人**：2 个生产者线程（2 个 `StoreProducer` 引用）的发牌上限 ~128k/s（step2–5 `PACER_SHORTFALL`），阶梯 200k+ 根本喂不满——**这次是生产侧触顶，不是消费侧**。单位口径见开头速览表与 §11：`producers` 是线程/引用数而非连接数（这 2 个生产者按 host:port 复用**同一条** broker 连接，`JawsCodec.encode` 在调用线程执行，见 [NettyClient](../../jaws-core/src/main/java/org/hongxi/jaws/transport/netty/NettyClient.java)），且速率不能按线程均摊（§13 单线程即 156,825/s，加线程反降），所以这个 ~128k/s 是共用一条连接、阻塞在 inflight 窗口下的**聚合**读数，既非每连接上限、也非每线程份额。
3. **单连接消费上限 > 系统写侧吞吐**：消费端把整段 ~128k/s 全跟平、backlog≈0，说明单消费者（单连接、8 泵）的处理能力至少 ≥ ~130k/s，高于本轮可达产量（§13 的同机对照轮里，它还把 ~155k/s 的位点速率跟平了）。两轮合观：`producers=16` 自由跑 accepted ~125,622/s、`producers=2` 自由跑 offered/accepted ~127,968/s——**2 个生产者线程 ≈ 16 个线程的聚合产出**。由于两轮 producer 进程各自都只有**一条** broker 连接（连接按 host:port 共享，加 `producers` 不加连接），这个持平**不是**「多连接聚合也上不去」的证据，而是「**单条 jaws 连接 + 单 broker RPC 写路径** ≈125–130k/s 即天花板」的证据（序列化 + 分发 + ASYNC_FLUSH 流水），与 §1–§8 内核直驱 ~2.7M/s 的 ~21× 差距即这笔 RPC 税（量级对齐 [benchmark.md](../performance/benchmark.md) 的 ~14 万 QPS）；该 125–130k 为含消费闭环口径，写墙见开头速览表与 §13。
4. **诚实标注**：本轮仍未从上方夹到消费拐点——因为写侧/生产侧先在 ~128k/s 触顶，单消费者始终有余量。结论是「**单连接消费能力高于整个 RPC 写链路能交付的速率，消费不是短板**」；要真正测出消费上限，需比单 broker 写入更快的生产源（多 master 分片，见 [store.md §7.1](store.md)），超出本验证件单实例口径。同一原因也挡住了连接维度的读数：想压出多连接 / 多写 EventLoop 的横向差异，只能多起几个 `ROLE=producer` 进程（每进程一条连接），调 `PRODUCERS` 无效——这个开关后来做成了 `PRODUCER_PROCS`（见 `run-sample.sh` usage），按连接维度的实测见 §13。

复跑：

```bash
# 三终端（同一 storePath/port）
ROLE=broker   STORE_PATH=/tmp/jaws-bench-rpc PORT=10911 ./run-sample.sh bench-store-rpc
ROLE=consumer STORE_PATH=/tmp/jaws-bench-rpc PORT=10911 ./run-sample.sh bench-store-rpc
ROLE=producer PRODUCERS=2 STORE_PATH=/tmp/jaws-bench-rpc PORT=10911 ./run-sample.sh bench-store-rpc
```

## 11. `PRODUCERS=3`：在途准入线 1200 才是 40002 的真拐点

本轮是为修 §10 的速率口径而补测的，顺带把 `40002` 的出现条件钉到一个可算的阈值上。同机三进程、单 StoreConsumer（1 连接、pumps=queues=8）先 attach，producer 跑 `PRODUCERS=3 STEPS=0`（自由跑 60s，async / inflight 512 每引用 / msgSize=128 / queues=8）：

| 侧       | 读数                                                                                                                                         |
|----------|----------------------------------------------------------------------------------------------------------------------------------------------|
| Producer | offered **144,385/s**、accepted **121,461/s**、failed **1,374,023**、send avg 11,960µs、max 860.9ms、stalls(>10ms) 5,750,561 → `SEND_FAILED` |
| Consumer | 138 样，`maxProd 134,507/s = maxCons 134,572/s`，maxBacklog **4,988**（t=36s 尖峰即排空），全程零 40002 / 零 unavailable，停产后归 0         |
| Broker   | `Thread pool is EXHAUSTED! poolSize=200 (active: 200 ...)` **408 次**                                                                        |

计数自洽：60s 窗口内 offered ≈ 8.66M ≈ accepted 7.29M + failed 1.37M。在途数与 broker 准入线的对应关系，正好跨过三档读数：

| producers | 最大在途（每引用 512） | 对比 1200 准入线 | 实测                                 |
|-----------|------------------------|------------------|--------------------------------------|
| 2（§10）  | 1,024                  | 低               | `failed=0`                           |
| 3（本轮） | 1,536                  | 高于             | `failed=1,374,023`、408 次 EXHAUSTED |
| 16（§9）  | 8,192                  | 远高于           | `failed=2,199,990`、监控断样         |

**结论**：

1. **连接共享被日志钉住**：producer 进程里 `create shared client` 只出现 1 次、`reuse shared client` 出现 2 次（引用计数递增到 3）——3 个 `StoreProducer` 引用、**1 条** TCP 连接、一个写 EventLoop（`jaws-netty-client-1-1`）。§10 的单位修正是实证而非推断。
2. **40002 的开关是在途数而不是线程数**：[EagerThreadPoolExecutor](../../jaws-core/src/main/java/org/hongxi/jaws/common/threadpool/EagerThreadPoolExecutor.java) 的准入公式 `maxSubmittedTasks = maximumPoolSize + queueCapacity`（这里的 `queueCapacity` 不是队长，jaws 的工作队列本身无界，它只作为准入余量参与加法，口径见 §12），本验证件的 broker 配 `maxWorkerThreads=200`（默认）+ `workerQueueSize=1000` → 准入线 **1200**，拐点 = 准入线 ÷ 每引用 inflight = 1200 / 512 = **2.34 个引用**，即 **3 就开始拒**（消费者那 8 个挂起的 long-poll 泵也占同一准入额度，但相对 512×producers 可忽略）。该拐点跟配置走、不是常量：`workerQueueSize` 已按 §12 的 A/B 调到 1800（线 2000、拐点 3.9 个引用），本节的 2.34 只对 1000 那一版成立。§9 方法学注记里「把 `producers` 压到 2–4」的口径按本轮实测应收紧为 **≤2**（那节原文未改，以此处为准）。
3. **聚合写天花板仍是平的**：自由跑 accepted `producers=2 → 127,970/s`、`3 → 121,461/s`、`16 → 125,622/s`，~120–130k/s 与生产者线程数无关（同一条连接、同一个 broker 派发池；含消费闭环口径，见开头速览表）。本轮反而比 2 线程低约 6k/s：被拒请求白跑一次往返，并两次触发框架熔断（`AbstractClient` 报 `NettyClient marked unavailable due to consecutive errors`），拒答开销吃掉了好请求的份额。
4. **发牌能力确实随线程数上升**：offered 2 线程 ~128k/s、3 线程 ~144k/s。真正的常量在 broker 侧（准入线 + 单连接 RPC 流水），生产者线程只决定你把多少请求堆到那道线前面——因此速率既不能按线程均摊、也不代表每连接上限（§13 实测单线程即 157k/s）。
5. **消费侧仍没夹到拐点**：cons 全程贴平 prod、backlog 峰值 4,988 且立即排空、零拒答，与 §10 同结论——瓶颈在生产侧与 broker，不在消费连接。

复跑（三终端，同一 storePath/port）：

```bash
ROLE=broker   STORE_PATH=/tmp/jaws-bench-rpc-p3 PORT=10911 ./run-sample.sh bench-store-rpc
ROLE=consumer STORE_PATH=/tmp/jaws-bench-rpc-p3 PORT=10911 ./run-sample.sh bench-store-rpc
ROLE=producer PRODUCERS=3 STEPS=0 STORE_PATH=/tmp/jaws-bench-rpc-p3 PORT=10911 ./run-sample.sh bench-store-rpc
```

## 12. 放宽准入线的 A/B：只换失败形状，不抬天花板

§11 把 `40002` 归到准入线之后，剩下的问题就是这条线该多高。**`workerQueueSize` 是准入额度而非队长**、与 RocketMQ 的 `sendThreadPoolQueueCapacity=10000` 不是同一个量、以及 jaws-store 缺哪几件同伴机制（分池、队头清理）——这套口径已归到 [store.md §8.1](store.md)，本节只留放宽前后的实测对照。

实验：把 `workerQueueSize` 临时改到 10000（准入线 1200→10200），三进程形状与 §9–§11 完全一致（单 StoreConsumer、pumps=queues=8、msgSize=128、inflight 512/引用），每档 60s 自由跑；取定 1800（现默认，准入线 2000）后按同一形状复跑一轮 `PRODUCERS=3` 作自检：

| 准入线             | producers（×512 在途） | offered/s | accepted/s | failed    | send avg | verdict      | broker EXHAUSTED |
|--------------------|------------------------|-----------|------------|-----------|----------|--------------|------------------|
| 1200               | 2（1,024）             | 127,968   | 127,970    | 0         | —        | OFFER_OK     | 0                |
| 1200               | 3（1,536）             | 144,385   | 121,461    | 1,374,023 | 11.96ms  | SEND_FAILED  | 408              |
| 1200               | 16（8,192）            | —         | 125,622    | 2,199,990 | 64.8ms   | SEND_FAILED  | 大量             |
| **2000（现默认）** | 3（1,536）             | 120,744   | 120,719    | **0**     | 11.96ms  | **OFFER_OK** | **0**            |
| **10200**          | 3（1,536）             | 122,316   | 122,291    | **0**     | 11.99ms  | **OFFER_OK** | **0**            |
| **10200**          | 16（8,192）            | 120,688   | 120,551    | **0**     | 67.8ms   | **OFFER_OK** | **0**            |
| **10200**          | 24（12,288）①          | 156,795   | 137,002    | 1,175,301 | 89.4ms   | SEND_FAILED  | 683              |
| **10200**          | 24（12,288）②          | 186,462   | 124,326    | 3,715,899 | 98.3ms   | SEND_FAILED  | 3,634            |

除标「现默认」那一行外，1200 的三行引自 §10/§11/§9 的原轮次数据（非本轮重跑）。消费侧：10200 线下 P=3 那轮 116 样，`maxProd 136,691 = maxCons 136,590`，**maxBacklog 1,020**（1200 线基线是 4,988），零 40002 / 零 unavailable；broker 日志整轮**没有任何一条 WARN/ERROR**。

**结论**：

1. **天花板没动**：accepted 八档全落在 120–137k/s。同为 24 线程的 ①② 两轮相差 1.3 万（failed 也从 118 万跳到 372 万），属拒答比例在窗口间的方差，取不到「放宽后更快」的证据；① 那轮的 137k 复跑没再现，仍按 §10/§11 的 ~120–130k/s 读（同样是含消费的闭环口径，broker 纯写墙见 §13）。
2. **拐点按公式搬家，不是这个数字有魔法**：10200 / 512 = 19.9 个引用，实测 16 引用（8,192 在途）干净、24 引用（12,288）复发拒答——与 §11 的判定式对上了。放宽只是把线右移，线的性质（`Σ 在途` 而非容量）一点没变。
3. **深度按 Little 定律 1:1 换成延迟**：10200 线下 P=16 的 8,192 在途 ÷ 120.5k/s = 68ms，实测 send avg **67.8ms**——原先吃 40002 的位置被一次隐性排队顶替。客户端看不见失败，只看见延迟；这正是排队式限流与拒答式限流的唯一实质差别。
4. **但 1200 确实偏紧（该记一笔）**：P=3 那 137 万次拒答是纯浪费——白跑一次往返、还两次触发框架熔断，而系统本身服务得了（放宽后 accepted 与 avg 都不变、failed 归零、消费 backlog 降 5 倍、broker 日志干净）。§11 结论 3 里「3 线程反而比 2 线程慢 6k/s」的差额，就是这笔拒答开销在吃掉好请求的份额。
5. **落地取值：`workerQueueSize=1800`（准入线 2000 ≈ 4 个引用的 inflight 之和）——已复跑自检**：同形状跑 P=3，offered 120,744/s、accepted 120,719/s、**failed=0**、send avg 11.96ms，verdict 从 §11 的 `SEND_FAILED` 转 **`OFFER_OK`**，broker 侧零 EXHAUSTED；消费侧 161 样 `maxProd 132,482 ≈ maxCons 132,524`、maxBacklog 1,771，正夹在 1200 线的 4,988 与 10200 线的 1,020 之间。证实 §11 判定式预测的触线点 2000 / 512 = **3.9 个引用**：3 个引用（1,536 在途）不再触线，而 accepted 依旧没变（120.7k vs 121.5k/122.3k）——**变的只是失败形状**。噪声仅退出那一秒的 1 条 `marked unavailable` 与 1,128 条 `no responseFuture found`，均在 `JawsReference destroy` 之后、60s 窗口之外，是关连接时序而非过载（对比 1200 线那轮跑到 48s 就真触发过框架熔断）。不照抄 10000 的理由（缺分池与快速失败时，把额度放到万级只会让写突发饿死同池的 pull/query）与队头清理的最小落地形状均见 [store.md §8.1](store.md)；选型理由亦写进 [StoreBroker](../../jaws-store/src/main/java/org/hongxi/jaws/store/StoreBroker.java) 构造注释。

若要复现上表的后四行，改 `StoreBroker` 的 `setWorkerQueueSize` 后只需重编 jaws-store（classpath 直接用 `target/classes`）；现默认值下的自检轮就是最后一条命令取 `PRODUCERS=3`：

```bash
./mvnw -q -o -pl jaws-store compile && touch .build-timestamp
ROLE=broker   STORE_PATH=/tmp/jaws-bench-rpc-gate PORT=10911 ./run-sample.sh bench-store-rpc
ROLE=consumer STORE_PATH=/tmp/jaws-bench-rpc-gate PORT=10911 HOST=127.0.0.1 GROUP=bench-group ./run-sample.sh bench-store-rpc
ROLE=producer PRODUCERS=3 STEPS=0 STORE_PATH=/tmp/jaws-bench-rpc-gate PORT=10911 HOST=127.0.0.1 GROUP=bench-group ./run-sample.sh bench-store-rpc
```

## 13. 容量重测：单进程极限 ~157k 与 broker 写墙 ~170k（2 进程吃满）

§10 结论 4 留着一个没堵上的口子：连接维度只能靠多起 `ROLE=producer` 进程。这个开关后来做成了 `PRODUCER_PROCS`（并行 fork N 个 JVM、各自重定向日志、按 step 折叠聚合 accepted/failed），本节用它把两个数分开钉住：**一个 producer 进程能推多少**，以及**broker 吃得住几个进程**。

**形状：这轮刻意不起 consumer**。§9–§12 的每一行都是三进程同机，consumer 除了自己吃掉约 0.4 核，它的 pull / commit / query 还与写侧抢同一份准入额度——于是那批读数里混着一份「谁在同机抢 CPU」的成分，没法回答纯写极限。摘掉 consumer 后，`broker 写极限` 这个问题不需要读侧，速率口径取 producer 侧 **accepted**（收到成功应答即已持久化）。其余同前：同机 macOS arm64（Apple M2，8 核）/ 内置 NVMe / JDK 21，msgSize=128（每条 205B）、queues=8、`SEND_MODE=async`、broker 现默认 `workerQueueSize=1800`（准入线 2000）、`STEPS=0` 自由跑 60s，每档并行采 `top` / `ps` 的 CPU。扫描时把 **Σ 在途 = 进程数 × 线程数 × MAX_INFLIGHT 始终压在准入线 2000 以下**（本轮实际最高一档 1,024，只到线的一半），这样平台期一定不是限流压出来的。

**单进程（扫线程数与窗口）**：

| 配置（1 进程） | Σ 在途 | accepted/s  | send avg | max   | stalls  | failed | producer CPU           | broker CPU | 机器 idle |
|----------------|--------|-------------|----------|-------|---------|--------|------------------------|------------|-----------|
| 1 线程 × 256   | 256    | **156,825** | 1.46ms   | 789ms | 2,053   | 0      | **94–98%（1 核打满）** | ~3.6 核    | 23–26%    |
| 1 线程 × 512   | 512    | 146,970     | 3.28ms   | 596ms | 1,302   | 0      | ~97%                   | ~3.5 核    | 28%       |
| 2 线程 × 256   | 512    | 143,286     | 3.38ms   | 855ms | 5,490   | 0      | 104–114%               | ~3.4 核    | 25%       |
| 4 线程 × 256   | 1,024  | 136,845     | 7.34ms   | 926ms | 354,160 | 0      | —                      | —          | —         |

**扫进程数（每进程 1 线程 × 256，即每进程一条连接、一个写 EventLoop）**：

| producer 进程 | 连接 | 聚合 accepted/s | 每进程份额                        | send avg | failed | 机器 idle |
|---------------|------|-----------------|-----------------------------------|----------|--------|-----------|
| 1             | 1    | 156,825         | 156,825                           | 1.46ms   | 0      | 23–26%    |
| 2             | 2    | **171,595**     | 85,709 / 85,886                   | 2.33ms   | 0      | ~5%       |
| 4             | 4    | **170,353**     | 41,436 / 41,969 / 43,697 / 43,251 | 4.28ms   | 0      | **0%**    |

同机带 consumer 的对照轮（同一 broker 配置、同一形状，仅多一个 consumer 进程）：1 进程 130,829/s（broker 位点 ~140k）、4 进程 141,102/s（位点 ~155k）。

**结论**：

1. **单进程极限 ≈157k/s，1 个线程 × 256 窗口就已经到顶**，此后加窗口（147k@3.28ms）或加线程（143k、137k）只换来延迟。这一档的墙在客户端自己身上：producer 进程稳定吃满 1 核（94–98%），而 broker 只用了 3.6 核、机器还有 23–26% idle——**broker 根本没打满**。所以「单进程极限」的真实含义是每进程 1 个调用线程 + 1 个写 EventLoop 的 CPU 供给上限，要再高只能加进程。
2. **broker 写墙 ≈170k/s，2 个进程就吃满，第 3、4 个是零和**：聚合 171,595 → 170,353 纹丝不动，每进程份额从 85.8k 精确掉到 42.6k（对半），send avg 按 Σ 在途线性上涨（1.46 → 2.33 → 4.28ms）。这是教科书形的单服务台排队：多连接不是加产能，是把同一条队切成几份。**有效 producer 进程数 ≈ 2**，此后加进程只加尾延迟。
3. **平台期与准入线无关，反而反向确认 §11/§12 的判定式**：本轮最高一档 Σ 在途只有 1,024，是准入线 2000 的一半，全档 `failed=0`、零 EXHAUSTED——即在不触线的整个区间里系统稳定停在 ~170k，线只决定「越过之后是拒还是排」。§9–§12 那些 40002 行读的是同一道墙被线切开的两种形状。
4. **Little 定律核对得出「谁在等」**：1 进程时 256 ÷ 156.8k = 1.63ms，实测 1.46ms——窗口基本填满，说明客户端在主动把自己的额度用尽（与结论 1 的「1 核打满」一致）；4 进程时每进程实测在途只有 42.6k × 4.28ms ≈ 182，占 256 窗口的 71%——客户端不再填满窗口，它在等 broker。这两者合起来才是「墙已从客户端搬到 broker」的证据，而不是聚合数字本身。
5. **每消息 broker CPU ≈23µs 且跨配置一致**（3.6 核 ÷ 156.8k/s ≈ 23µs、3.7 核 ÷ 170.4k/s ≈ 22µs），指向同一个串行点而非「喂得不够」。现象之一：整段 `sys 54–64%` 稳定高于 `user 36–46%`，方向像锁与线程交接而不是 memcpy（内核直驱 ~2.7M/s 摆在那儿，§4）。本轮没做 JFR，只记现象不下结论。
6. **两个口径重申**（§10/§11/§12 已按此写定）：其一，速率不能按生产者线程数均摊——单线程就有 157k/s，一个线程已贴住整条链路的墙；其二，§9–§12 的 ~120–130k/s 是**含消费的 RPC 闭环**读数，不是 broker 写墙——同一 broker 摘掉 consumer 到 ~170k/s（高约 30%）。引用这个数字时必须带口径。

**诚实标注**：本轮没有 consumer，因此**缺 broker 位点的交叉验证**，170k 只取 producer 侧 accepted；已知带 consumer 的轮次里 client accepted 比 broker 位点速率低 7–10%，若按位点口径 broker 侧读数可能还要高些，本轮未测、不外推。每档只跑一轮 60s（按 [benchmark.md](../performance/benchmark.md) 纪律，跨窗口差值一律不归因）。4 进程档整机已到 0% idle（IDE 同机在跑），所以「更多核能否越过 170k」这台机器答不了——但 2 进程档尚有约 5% idle 时已摸到同一数值，故平台期不是客户端缺 CPU 造成的。CPU 读数取窗口中段、来自 `ps` 的衰减均值，仅作量级。

复跑（两终端即可，**不要起 consumer**；注意先算 Σ 在途）：

```bash
ROLE=broker STORE_PATH=/tmp/jaws-bench-cap PORT=10911 ./run-sample.sh bench-store-rpc
# 单进程极限
ROLE=producer PRODUCER_PROCS=1 PRODUCERS=1 MAX_INFLIGHT=256 STEPS=0 STORE_PATH=/tmp/jaws-bench-cap PORT=10911 ./run-sample.sh bench-store-rpc
# 连接维度：4 个 JVM = 4 条连接，日志在 LOG_DIR（默认 /tmp），末尾自动折叠聚合
ROLE=producer PRODUCER_PROCS=4 PRODUCERS=1 MAX_INFLIGHT=256 STEPS=0 STORE_PATH=/tmp/jaws-bench-cap PORT=10911 ./run-sample.sh bench-store-rpc
```
