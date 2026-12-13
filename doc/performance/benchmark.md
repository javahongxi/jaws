# 性能测试

`benchmark.md` 是 jaws 各「协议 × 传输 × 序列化」组合的 QPS 口径事实源。所有基准由 `run-sample.sh` 统一驱动，环境为 macOS aarch64、8 核、loopback 真实 TCP。门面 README 的「约 14 万」等钝表述以本文为准。

## 快速运行

```bash
# ── 同口径横向对比 ──
# 同一负载（hello(String) 短字符串往返）、20 线程 / 预热 5s / 测量 40s；
# 相邻两条只差一个变量，QPS 可直接互比。

# 框架纯开销：进程内直调，不走网络
THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-injvm

# 基准腿：jaws 协议 · netty TCP · fastjson2
THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-jaws

# 只切传输层：netty TCP → HTTP/2
TRANSPORT=http2 THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-jaws

# 换协议：wire（gRPC wire format over HTTP/2，protobuf）
THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-wire

# 只切消费端形态：管线代理 → ManagedChannel 直连
DISPATCH=direct THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-wire

# 只切压缩：不压缩 → gzip
COMPRESSION=gzip THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-wire

# 换客户端：grpc-java → jaws wire 服务端（互操作反验，服务端天花板）
SERVER=wire THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-grpc

# 只切服务端栈：wire → 纯 grpc-java（正统 gRPC 参照）
SERVER=grpc THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-grpc

# 只切序列化：fastjson2 → hessian2（protostuff 同理）
SERIALIZATION=hessian2 THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-jaws

# ── 分进程（权威口径）──
# 终端 A：provider 长驻，只认 PORT / SERIALIZATION / SERVER_THREADS / SLEEP，
# 不吃 THREADS / WARMUP / DURATION。
ROLE=provider ./run-sample.sh bench-jaws
ROLE=provider ./run-sample.sh bench-dubbo
ROLE=provider ./run-sample.sh bench-triple

# 终端 B：consumer 带负载参数，可换参数反复压同一 provider
ROLE=consumer THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-jaws
ROLE=consumer THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-dubbo
ROLE=consumer THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-triple

# ── 快速验证（不参与横向对比）──
# 默认 4 线程 / 预热 5s / 测量 10s，只确认功能正常。
./run-sample.sh bench-jaws

# 模拟业务耗时：Provider 端每次调用 sleep 5ms。
# 吞吐必然低于 0 sleep 的口径腿，不可与上面各腿比 QPS。
SLEEP=5 ./run-sample.sh bench-jaws
```

## Benchmark 环境变量

| 变量             | 说明                                                                                                          | 默认值       | 适用范围                                                          |
|------------------|---------------------------------------------------------------------------------------------------------------|--------------|-------------------------------------------------------------------|
| `THREADS`        | 并发线程数                                                                                                    | 4            | 全部                                                              |
| `WARMUP`         | 预热秒数                                                                                                      | 5            | 全部                                                              |
| `DURATION`       | 测量秒数                                                                                                      | 10           | 全部                                                              |
| `PORT`           | 协议端口（bench-jaws 10010；bench-wire / bench-grpc 50051；bench-dubbo 20880；bench-triple 20890）            | 见左         | bench-jaws / bench-wire / bench-grpc / bench-dubbo / bench-triple |
| `TRANSPORT`      | 传输层：`netty`（默认 TCP）或 `http2`                                                                         | netty        | 仅 bench-jaws                                                     |
| `SERIALIZATION`  | 序列化方式（`fastjson2` / `hessian2` / `protostuff`；bench-dubbo 仅 `fastjson2` / `hessian2`） | fastjson2    | bench-jaws / bench-dubbo                                           |
| `COMPRESSION`    | 压缩方式（`gzip` 或空）                                                                                       | 空（不压缩） | 仅 bench-wire                                                     |
| `DISPATCH`       | 消费端形态：`pipeline`（经 ReferenceConfig 代理）或 `direct`（`ManagedChannel` 直调）                         | pipeline     | 仅 bench-wire                                                     |
| `SLEEP`          | Provider 端模拟业务耗时（毫秒）                                                                               | 0            | bench-injvm / bench-jaws / bench-dubbo / bench-triple             |
| `SERVER_THREADS` | Provider 业务线程池大小                                                                                       | 200          | bench-dubbo / bench-triple                                        |
| `ROLE`           | 运行角色：`all` 同进程；`provider` / `consumer` 分进程                                                        | all          | bench-jaws / bench-wire / bench-grpc / bench-dubbo / bench-triple |
| `SERVER`         | bench-grpc 的服务端栈：`wire`（互操作）或 `grpc`（正统 gRPC 参照）                                            | wire         | 仅 bench-grpc                                                     |
| `HOST`           | provider 地址，consumer 直连目标                                                                              | 127.0.0.1    | 分进程模式                                                        |

### 分进程模式说明

`ROLE=all`（默认）时，provider 与 consumer 在同一 JVM 内，使用进程内 `local` 注册中心；`ROLE=provider` / `ROLE=consumer` 时，两端分属独立 JVM，consumer 通过 `direct` 直连对接：直接指向 provider 的 `HOST:PORT`，无需外部注册中心。bench-jaws、bench-wire、bench-grpc、bench-dubbo 与 bench-triple 均支持。

bench-jaws 用法：

1. 终端 A：`ROLE=provider PORT=10010 ./run-sample.sh bench-jaws`，等待输出 `Provider is ready`；
2. 终端 B：`ROLE=consumer PORT=10010 THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-jaws` 执行压测；
3. 压测结束后 Ctrl+C 停止 provider。

bench-wire 用法（provider 长驻后可多轮复用，服务端保持 JIT 全热）：

1. 终端 A：`ROLE=provider ./run-sample.sh bench-wire`；
2. 终端 B：`ROLE=consumer THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-wire` 执行压测。

provider 角色只导出服务后阻塞，不消费 `THREADS` / `WARMUP` / `DURATION`（`run-sample.sh` 在 `ROLE=provider` 时不传这三个 `-D`，provider 也不打印这三行），负载参数只在 consumer 侧生效。

分进程模式下两侧必须保持 `PORT`、group/version 一致（group/version 为固定值）；bench-jaws 另需 `SERIALIZATION` 一致，bench-wire 另需 `COMPRESSION` 一致。

## 参数选择建议

| 场景                 | 线程数 | 测量秒数 | 说明                           |
|----------------------|--------|----------|--------------------------------|
| 快速验证             | 4      | 10       | 默认值，确认功能正常           |
| 常规压测             | 8~16   | 10       | 观察中等并发下的表现           |
| 极限吞吐             | 32~64  | 20       | 探索 QPS 天花板                |
| 模拟业务（有 sleep） | 8~16   | 20~30    | 单次调用慢，需更多时间积累样本 |

> QPS = 总调用次数 / 测量秒数。并发线程数决定"同时有多少请求在飞"，线程越多 QPS 越高，直到达到系统瓶颈。

**口径约定：分进程（`ROLE=provider` 长驻 + `ROLE=consumer` 多轮压测）为权威口径。** 详见「jaws + netty 吞吐演进」中的口径结论一节。跨日窗口的两次测量不可直接归因差值，须同窗口复测；本文各节 QPS 均标注采集日期与配置。

## 当前性能口径（截至 2026-12-13）

同一硬件（macOS aarch64、8 核、loopback TCP）、同一负载（单字符串往返；jaws / dubbo 腿为 `hello(String)`，triple 生成码腿为 `sayHello(HelloRequest)`）、20 线程、DURATION=40s、各轮 0 错误（含返回值校验）。12-12 各腿（dubbo / jaws 同窗口 / hessian2 两组 / triple POJO 口径）均已确认三轮 0 错误，12-13 triple 生成码口径同样三轮 0 错误；dubbo 行与两行 triple 的预热时长未随本轮数据留存，见「dubbo 协议对照（2026-12-12）」与「triple 协议对照」。

| 配置（客户端 → 服务端） | 传输 / 序列化                 | 消费端口径                         | QPS                                    | 采集日 | 演进出处          |
|-------------------------|-------------------------------|------------------------------------|----------------------------------------|--------|-------------------|
| jaws → jaws             | netty TCP / fastjson2         | 分进程长驻                         | 峰值 **142,876**，5 轮均值 **140,692** | 09-07  | jaws + netty 演进 |
| wire → wire             | HTTP/2 / protobuf             | 管线（pipeline）                   | **89,945**                             | 09-25  | wire 演进         |
| wire → wire             | HTTP/2 / protobuf             | Direct API（`DISPATCH=direct`）    | **92,423**                             | 09-24  | wire 演进         |
| grpc-java → wire 服务端 | HTTP/2 / protobuf             | 第三方客户端互操作（服务端天花板） | **104,967**                            | 09-24  | 互操作对照        |
| jaws → jaws（http2 腿） | HTTP/2 / fastjson2            | 管线（pipeline）                   | **87,350**                             | 09-24  | wire 演进         |
| grpc-java → grpc-java   | HTTP/2 / protobuf             | 正统 gRPC 参照（eager pool）       | **70,334**                             | 09-26  | 互操作对照        |
| dubbo → dubbo           | netty TCP / fastjson2         | 分进程长驻                         | 峰值 **111,700**，3 轮均值 **111,076** | 12-12  | dubbo 协议对照    |
| tri → tri               | HTTP/2 / protobuf（生成码 stub） | 分进程长驻                      | 峰值 **60,625**，3 轮均值 **59,689**   | 12-13  | triple 协议对照   |
| tri → tri（POJO 口径）  | HTTP/2 / fastjson2（wrapper） | 分进程长驻                         | 峰值 **58,763**，3 轮均值 **57,699**   | 12-12  | triple 协议对照   |

要点：

1. **同硬件下能力分三档**：纯 TCP 的 jaws + netty（约 14 万）> 走 HTTP/2 的 wire 传输（管线 89,945、Direct API 92,423、服务端天花板约 10.5 万，jaws-over-http2 腿同量级）。netty TCP 领先 HTTP/2 的差额是 HTTP/2 帧编解码 + 流多路复用 + 应用层双层流控的固有协议税。
2. **wire 的瓶颈在客户端，不在服务端**：第三方 grpc-java 客户端打同一 wire 服务端能到约 10.5 万，而 wire 自有客户端（Direct API）打同一服务端约 9.2 万、经代理管线约 9.0 万——剩余差距在 wire 客户端核心栈（架构税），见「与 grpc-java 客户端的剩余差距归因」。
3. **同为 TCP 二进制的 dubbo 协议约 11.1 万**：分进程 3 轮均值 111,076、峰值 111,700（12-12），低于 jaws + netty 的 14 万档，高于 wire 的 HTTP/2 各腿（8.7 万–10.5 万）。该差值跨采集窗口（09-07 vs 12-12），按本文纪律不作归因，仅作量级坐标。
4. **dubbo triple（HTTP/2）约 6.0 万**：生成码（原生 protobuf stub）口径分进程 3 轮均值 59,689、峰值 60,625（12-13）；12-12 的 POJO + wrapper + fastjson2 口径为均值 57,699、峰值 58,763。两者均低于 dubbo TCP 腿的 11.1 万，也低于 jaws 自研的 HTTP/2 各腿（8.7 万–10.5 万），同为 HTTP/2，triple 仍落在最低档。两条 triple 口径既跨采集窗口又换了编解码路径，差值按本文纪律不作归因，仅作量级坐标。
5. README 的「约 14 万」为钝表述，对应 jaws + netty 分进程稳态，继续有效。

## 序列化方式对比

**结论**：`hello(String)` 短字符串往返是序列化开销最不敏感的负载，三种序列化在同一 CPU-bound 基准下差异有限。fury 曾于 09-07 合入为第四种序列化（`SERIALIZATION=fury`），实测与 fastjson2 处于同一水平、并未超越，后已移除，下表三选手基线即当前全部内置选项。

同一环境、同一负载（`hello(String)` 单字符串往返），20 线程、WARMUP=5s、DURATION=40s 测量，仅切换 `SERIALIZATION`（三选手基线，08-24）：

| 序列化     | QPS    | 总调用    | 与 fastjson2 差异 |
|------------|--------|-----------|-------------------|
| fastjson2  | 96,308 | 3,852,314 | 基线              |
| protostuff | 97,615 | 3,904,597 | +1.4%             |
| hessian2   | 88,780 | 3,551,219 | -7.8%             |

三者均为 40s 长跑 0 错误（含返回值校验），且同条件可对比。参考：10s 短窗口跑分普遍略高（fastjson2 两次 100,408 / 100,651），测量窗口拉长到 40s 后各序列化收敛到稳定区间（与 fastjson2 60s 长跑的 98,202 一致），因此以 40s 同条件数据为准。

分析：该负载参数与返回值均为短字符串，帧头、网络回环、线程调度等固定开销占主导。同条件下 protostuff 与 fastjson2 基本持平（+1.4% 落在波动区间内），两者都是批量字节操作；hessian2 低约一成，它是三者中唯一原生流式的（无包装层开销），但 hessian-lite 逐字节流式解析的指令开销更高，在小负载下反而最慢。另外极小负载下，protostuff 包装层每对象的类名前缀占比偏高，抵消了部分二进制优势。protostuff 的真正优势场景是字段多、嵌套深的 POJO（体积紧凑、无反射逐字段解析），建议结合大对象负载进一步对比。

## jaws + netty 吞吐演进

**结论**：分进程才是 jaws 的真实性能，8 核下天花板约 14 万 QPS 峰值 / 14 万稳态均值（约 17.6k QPS/核）。承重改动是写路径异步化（09-06）与解码器头部单次解析 + 传输层清理（09-07）。以下按时间列出基线、优化与复验，08-23 / 08-24 为「第二跃（写路径异步化）」之前的历史基线。

### 历史基线（2026-08-23）

环境：macOS aarch64，8 核，单 JVM（provider + consumer 同进程，`ROLE=all`），jaws + netty，fastjson2，WARMUP=5s，DURATION=10s。同进程内仍走真实 TCP 回环（经本机网卡 IP，非进程内直调），且所有请求共享单条连接多路复用（lsof 可见同一 PID 同时持有 LISTEN 与连接两端）。

背景（jaws + netty 的两次大跃迁）：本表 20 线程峰值 100,408 是**第一跃——零拷贝改造**的成果，较改造前的 50,836 提升 **+97.5%**；**第二跃——写路径异步化**在 09-06 一节把吞吐再抬到约 13.7 万。本节数值均为第一跃之后、第二跃之前的记录。

| 线程数 | QPS     | 说明                                      |
|--------|---------|-------------------------------------------|
| 4      | 62,314  | 已达峰值的 62%                            |
| 10     | 93,694  | 已达峰值的 93%                            |
| 16     | 97,363  | 与 20 线程仅差 3%，无锁竞争迹象           |
| 20     | 100,408 | 峰值，约 12.5k QPS/核；同条件复验 100,651 |
| 25     | 98,785  | 超配核数，上下文切换损耗                  |

结论：8 核下吞吐天花板约 10 万 QPS，最佳并发点在 16~20 线程；扩展曲线单调爬升后平稳回落，属于干净的 CPU 饱和形态。（本节为 09-06 优化前的历史值。）

长跑确认（20 线程，DURATION=60s）：QPS 98,202，共 5,892,122 次调用，0 错误（含返回值校验）；Avg 203 us，P99 388 us，P99.9 749 us，Max 6.7 ms。长时间压测无吞吐衰减、无串响应、无框架异常。

### 写路径异步化与复验（2026-09-06）

jaws + netty + fastjson2，20 线程、WARMUP=5s、DURATION=40s：

| 场景                 | QPS                                   | 说明                                                                                                     |
|----------------------|---------------------------------------|----------------------------------------------------------------------------------------------------------|
| 优化前（08-27 基线） | 97,792                                | 业务线程 `writeAndFlush` 后 `awaitUninterruptibly` 等 flush，一个请求阻塞两次（等写 + 等响应）           |
| 优化后 · 同进程 ×4   | 138,209 / 138,322 / 134,864 / 135,943 | `ROLE=all`，provider + consumer 同 JVM                                                                   |
| 优化后 · 分进程 ×4   | 129,287 / 136,217 / 139,210 / 136,975 | provider/consumer 独立 JVM 直连；首跑 129,287 偏低为冷启动差异，仅重启 consumer 的后三轮 13.6 万–13.9 万 |

峰值 **139,210**；剔除冷启动首跑后 8 轮稳定区间 13.5 万–13.9 万，同进程与分进程口径一致（均为真实 TCP 回环）。新天花板：8 核约 **13.9 万 QPS 峰值 / 13.7 万 稳态**（约 17k QPS/核）。

改动内容：**写路径异步化**——`NettyClient` 移除 `writeAndFlush().awaitUninterruptibly()`，改为 `addListener` 异步处理；写失败经 `responseFuture.completeExceptionally` 送达调用方，不再同步抛出。

### 峰值复验与口径结论（2026-09-07）

jaws + netty + fastjson2，20 线程、WARMUP=5s、DURATION=40s，各 5 轮：

| 口径                    | 5 轮 QPS                                        | 均值        | 峰值        |
|-------------------------|-------------------------------------------------|-------------|-------------|
| 同进程（`ROLE=all`）    | 141,167 / 137,758 / 139,148 / 138,770 / 138,541 | 139,077     | 141,167     |
| 分进程（provider 长驻） | 141,659 / 142,876 / 141,394 / 137,579 / 139,950 | **140,692** | **142,876** |

**口径结论：分进程略高于同进程（均值 +1.2%），分进程才是 jaws 的真实性能**。机制上有三层原因：

1. **GC 隔离**——同进程 provider + consumer 共享一个堆，双侧分配率叠加使 Young GC 更频繁，且每次停顿同时冻结两个角色，损失双倍；分进程两个独立小堆，停顿错峰且各伤一边。
2. **JIT 竞争**——同进程 JVM 的 C2 编译线程要与 40+ 活跃线程（20 consumer + provider worker 池）争抢 8 核。
3. **provider 长驻即生产形态**——分进程模式下服务端跨轮次保持 JIT 全热，真实部署的服务端本就是长驻进程；同进程模式每轮都是新 JVM，服务端仅靠 WARMUP 预热，系统性低估。

本轮峰值 142,876 较 09-06（139,210）再涨 +2.6%，归因当日改动：`NettyDecoder` 头部单次解析（解析完 16 字节头只向下游传 body，`JawsCodec.decode` 不再重复解析头）+ 传输层清理（无用字段/局部变量化）。CPU-bound 基准下，每请求省一次解析直接折进吞吐。

新天花板口径：**8 核约 14 万 QPS 峰值 / 14 万 稳态均值**（约 17.6k QPS/核，分进程）。README 的「约 14 万」为钝表述，继续有效。

## 传输层与 wire 演进

**结论**：HTTP/2 传输（http2 / wire）约在 7.4 万起步，经服务端合批、客户端帧折叠、Direct API 三级抬升，wire 管线消费端达 89,945（09-25 复测，约 9.0 万）、Direct API 约 9.2 万；同窗口内 netty TCP 明显领先 HTTP/2。以下先给传输层横向对比（历史基线），再列 wire 侧逐日演进。

### 传输层对比：netty vs http2 vs wire（2026-08-27）

同一环境，20 线程、WARMUP=5s、DURATION=40s，jaws 协议 + fastjson2 序列化，仅切换传输层；wire 协议使用 protobuf 序列化：

| 传输层                  | 协议 | QPS    | Avg    | P50    | P99    | P99.9    |
|-------------------------|------|--------|--------|--------|--------|----------|
| netty (TCP)             | jaws | 97,792 | 204 us | 197 us | 381 us | 662 us   |
| http2                   | jaws | 73,579 | 272 us | 272 us | 445 us | 2,076 us |
| wire (gRPC wire format) | wire | 73,842 | 271 us | 264 us | 484 us | 1,988 us |

三种传输均为 40s 长跑 0 错误。

分析：

- **http2 与 wire 性能几乎一致**（~73.5k QPS），因为两者底层都是 HTTP/2 多路复用，差异仅在 gRPC 5 字节长度前缀帧（可忽略）。
- **netty TCP 比 HTTP/2 高约 33%**（97.8k vs 73.6k），平均延迟低 ~68us。开销来自 HTTP/2 帧编解码（HEADERS/DATA 帧组装拆解）和 stream 多路复用的管理成本。
- **尾延迟差距更大**：netty P99.9 为 662us，http2/wire 约 2ms（3 倍），说明 HTTP/2 帧处理在偶发毛刺时开销更明显。
- 对于追求 gRPC 互操作的场景，wire/http2 的 ~73k QPS 已是合理水平；对于纯内网高性能场景，netty TCP 仍是首选。

> 尾延迟的分层归因动线与案例复盘见 [tail-latency.md](tail-latency.md)；本节只记录口径数据，归因方法论以彼处为准。

### wire 写路径合批与分进程基线（2026-09-24）

改动：连接 pipeline 在 `ssl` 与 `http2_codec` 之间加装 `FlushConsolidationHandler(64, true)`（commit `1bac5643`）。wire 的响应写全部来自业务线程的逐消息 `writeAndFlush`，不在 `channelRead` 期间，`consolidateWhenNoReadInProgress=true` 使 event loop 一轮内的多次 flush 收敛为一次；`handlerRemoved` / `channelInactive` 均会补刷 pending 写，连接关闭不丢帧。两个 HTTP/2 传输基类（`AbstractHttp2Server` / `AbstractHttp2Client`）同时生效。

jaws + wire + protobuf，20 线程、WARMUP=5s、DURATION=40s，各轮 0 错误（含返回值校验）：

| 口径                         | QPS                                        | 说明                       |
|------------------------------|--------------------------------------------|----------------------------|
| 同进程，改动前（08-27 基线） | 73,842                                     | 上方 08-27 传输层对比表    |
| 同进程，改动后 ×2            | 77,898 / 76,696                            | 合批收益约 +4~5.5%         |
| 分进程 ×5                    | 82,293 / 82,128 / 79,604 / 82,471 / 81,521 | 均值 **81,603**，极差 3.5% |

**wire 新基线口径：分进程均值约 8.2 万 QPS**（较 08-27 基线累计 +10.5%）。分进程 5 轮紧贴均值、无同进程 08-27 测量中出现的偶发毛刺形态；本轮同窗口未复测同进程，分进程与同进程的差值不单独归因。25 线程复测 ×2（82,371 / 81,116）与 20 线程持平，**20 线程即达饱和**，8.2 万为当前配置的分进程吞吐天花板。参考：09-07 在 jaws + netty 上分进程对同进程的增益为 +1.2%，wire 的分配面更宽（每流 child channel、帧对象、ByteBuf），分进程收益是否更大待同窗口复验后再下结论。

**客户端写路径优化（END_STREAM 折叠与消费端直连，2026-09-24）**：wire 客户端每次 unary/server-streaming 调用发出 HEADERS + DATA + 空 DATA(END_STREAM) 三帧，比 grpc-java 客户端多一帧。两步优化：① unary/server-streaming 的调用点 `sendMessage + halfClose` 背靠背同线程执行，消息帧暂存到 half-close 时折叠 END_STREAM 一次写出（3 帧 → 2 帧，与 grpc-java 同形）；client-streaming/bidi 为交互形态保持逐消息立即写出（暂存会死锁交互式流，已有拦截器测试钉住）；② 消费端新增 `DISPATCH=direct`——benchmark 客户端绕过 ReferenceConfig 代理层直接 `ManagedChannel.unaryCall`（服务端保持管线模式不动，对比口径公平）。

| 消费端 → 服务端（分进程长驻，服务端始终管线模式） | QPS                      | 说明                                               |
|---------------------------------------------------|--------------------------|----------------------------------------------------|
| wire 代理消费端（改动前）                         | 81,603                   | 上表 5 轮均值                                      |
| wire 代理消费端（折叠后 ×3）                      | 87,333 / 87,466 / 87,434 | 均值 **87,411**，极差 0.2%，帧折叠 +7.1%           |
| wire Direct API 消费端（ManagedChannel，×3）      | 92,322 / 91,548 / 93,400 | 均值 **92,423**（最新窗口复测），代理层开销约 3.6k |

距 grpc-java 客户端打同一服务端的约 105k 还差 ~12k，剩余差距在 wire 客户端核心栈（WireClient 每请求的定时器调度、响应处理与任务数）与 grpc-java 客户端栈之间，待热点采样归因（见「与 grpc-java 客户端的剩余差距归因」）。

### 同日附加改动与采样结论（2026-09-24）

- **RST 透传**：wire 客户端两个响应 handler 收 `Http2ResetFrame` 立即以映射状态失败调用（CANCEL→CANCELED、REFUSED_STREAM→UNAVAILABLE、ENHANCE_YOUR_CALM→RESOURCE_EXHAUSTED、余 INTERNAL），不再等满请求超时。e2e：对端回 RST(CANCEL) 后 0.19s 失败（原行为等满超时）。
- **8MiB 流窗口**：wire 两端广告 `SETTINGS_INITIAL_WINDOW_SIZE=8MiB`（对齐 Triple），e2e 断言 SETTINGS 交换后双向生效。小消息基准无感，解锁大负载/高 RTT。
- **每请求超时调度器**：`HashedWheelTimer` → `ScheduledThreadPoolExecutor`（removeOnCancelPolicy）。JFR 采样显示 `HashedWheelTimeout.remove()` 占 ~10%（wheel 桶为链表，取消是 O(桶长) 遍历且随待决量恶化）；**但替换后吞吐无提升**（jaws/netty 139.5k vs 存档 140.7k 持平，wire 管线 89.0k vs 87.4k 为噪声级）——该热点跑在业务线程上，而瓶颈不在业务线程 CPU。**热点 ≠ 关键路径**。保留此改动的理由是规模保险：O(桶长) 取消随待决量恶化，removeOnCancelPolicy 与待决量无关。剩余热点（HPACK 字符串比较、netty Promise 分配、pipeline 遍历）均为 netty 内部成本，grpc-java 客户端同样在付，进一步追猎边际收益低，到此收手。

**http2 腿（jaws 协议）同步受益**：FCH 合批、header 路径 AsciiString 化与 8MiB 窗口对两条 HTTP/2 腿同时生效。管线消费端三轮 85,341 / 87,843 / 88,867（均值 **87,350**，较 08-27 基线 73,579 **+18.7%**，极差 4%）——与 wire 腿管线消费端的 87.4k 持平（wire Direct API 消费端 91k 的差值即代理层，见上表）。

### 与 grpc-java 客户端的剩余差距归因（2026-09-24，JFR 双向对比）

同一 wire 服务端、同为 grpc 形态负载、各对 consumer JVM 采样（jcmd JFR.start + `jfr view hot-methods`）。wire 客户端 91k 档 vs grpc-java 客户端 105k 档，每单位工作的 CPU 结构差异：

| 成本项             | wire 客户端                                    | grpc-java 客户端                | 来源                                                                          |
|--------------------|------------------------------------------------|---------------------------------|-------------------------------------------------------------------------------|
| HPACK/头字符串比较 | ~23%（`AsciiString.hashCode`+`contentEquals`） | ~4%                             | wire 的 `WireMetadata` 逐 header 过滤与 String 传参                           |
| pipeline 遍历      | 8.3%（`findContextIn/Outbound`）               | 0%                              | wire 每 RPC 一个 netty child channel；grpc-java 是连接级 handler + stream map |
| netty Promise 机器 | ~11%                                           | 4.7%                            | child channel 的 promise 链更长                                               |
| 写缓冲合批         | —（折叠后 2 次 ELG 任务）                      | 6.2%（`CoalescingBufferQueue`） | grpc-java 写路径自带合批缓冲                                                  |

两项处置：

1. **头字符串操作已优化**——`WireConstants` 头名/值常量 AsciiString 化（HPACK 编解码走字节快路径、预计算哈希）、`WireMetadata.isReserved(CharSequence)` 无分配判断、`estimateHeaderSize` 免 `toString()+getBytes()` 分配；复采确认 AsciiString 热点从前 23% 退出 top 榜。
2. **child-channel 架构税（pipeline 遍历 + Promise 链）记档接受**——这是选择 netty `Http2MultiplexHandler` 底座的固有代价，grpc-java 的连接级 handler + WriteQueue 是另一条架构路线，追平它等于重做客户端底座，超出收益区间。

## 第三方对照与互操作

**结论**：以 grpc-java 客户端打 jaws wire 服务端做互操作反验，实测服务端天花板约 10.5 万；与正统 gRPC 的同口径对照给出横向坐标（dubbo 协议对照见「dubbo 协议对照」一节）。以下含互操作命令、结果表与服务端线程模型诊断。

### grpc-java 客户端互操作与正统 gRPC 参照（2026-09-24）

新增 `./run-sample.sh bench-grpc`（grpc-java 1.83.1 客户端，`SERVER=wire` 打 jaws wire 服务端做互操作反验，`SERVER=grpc` 打纯 grpc-java netty 服务端做参照，参照服务端业务池对齐 wire：有界 EagerThreadPool 20/200/queue0；手搓 `MethodDescriptor` 对齐 wire 注册路径，proto 零改动）。20 线程、WARMUP=5s、DURATION=40s，各轮 0 错误：

| 客户端 → 服务端                                            | QPS                         | 说明                                                                   |
|------------------------------------------------------------|-----------------------------|------------------------------------------------------------------------|
| grpc-java → grpc-java（正统 gRPC，分进程长驻，eager pool） | 69,711 / 71,343 / 69,949    | 均值 **70,334**，极差 2.3%（09-26 安静环境复测，与下文穿越税分解同源） |
| wire 客户端 → wire 服务端（管线）                          | **87,411**                  | 09-24 帧折叠后管线消费端均值（极差 0.2%）                              |
| grpc-java → wire 服务端（互操作，分进程长驻）              | 103,851 / 105,544 / 105,506 | 早期窗口均值 102,031，最新窗口三轮均值 **104,967**                     |

两点结论：

1. **wire 服务端吞吐上限实测约 10.5 万**——第三方 grpc-java 客户端多轮稳定复验（0 错误），远高于 wire 管线客户端打出的约 8.7 万（87,411），剩余瓶颈在 wire 客户端核心栈（见「与 grpc-java 客户端的剩余差距归因」）。
2. **grpc-java 全套语义（HPACK、trailers、deadline、流控）在 wire 服务端上全绿**，互操作性经第三方客户端反向验证成立。互操作与正统 gRPC 的差值（约 10.5 万 vs 约 7.0 万）两侧 provider 均为长驻预热后测得，但预热时长仍不对称（数小时 vs 分钟级），作为方向性结论参考，精确差值待同预热条件复验。

**服务端框架派发税 ≈ 0（A/B 实测，2026-09-26 安静环境）**：为验证 wire 服务端的框架栈是否拖慢吞吐，把同一 grpc-java 客户端分别打两种服务端起法——Path A 用裸 `WireServer` + `WireHandlerRegistry` 注册直返的 `WireMethodHandler`（绕开框架），Path B 用 `ServiceConfig.export()` 全栈（WireExporter → WireMessageHandler → resolveService/getMethodInfo + invoker/代理/反射派发）。各 3 轮、20 线程、DURATION=40s、0 错误：

| 服务端起法                    | QPS ×3                      | 均值    | 极差 |
|-------------------------------|-----------------------------|---------|------|
| Path A · 裸 handler（绕框架） | 106,626 / 106,769 / 105,773 | 106,389 | 0.9% |
| Path B · ServiceConfig 全栈   | 105,946 / 107,354 / 106,273 | 106,524 | 1.3% |

两者差 0.13%、被各自极差吞没——**在 `hello(String)` CPU-bound 天花板这一档，服务端框架派发税实测为 0**。机制与「热点 ≠ 关键路径」同源：真正吃 CPU 的是 event loop + HTTP/2 帧编解码 + protobuf + 单次派发，而 invoker 派发不过是一次 map 查找 + 反射调用，摊进 ~20us 的单请求不足 0.5us，测不出。（注：此处 Path B 是 09-26 安静环境复测，106,524 略高于上表 09-24 的 104,967，属环境红利，与 A/B 结论无关。）复现：临时把 `GrpcBenchmark.exportWireService()` 改成 `WireHandlerRegistry` + `new WireServer(url, registry).open()`（同 `sample-wire-interop` 的 `GrpcCallWireDemo` 起法），A 用 `SERVER=wire ROLE=provider bench-grpc`、B 用 `ROLE=provider bench-wire`，客户端恒为 `SERVER=wire ROLE=consumer bench-grpc`；该实验代码不随仓保留。

**服务端线程模型诊断（jstack + 对照实验）**：grpc-java netty 服务端为 boss ELG 1 线程 + worker ELG（netty 默认 2×核数，单连接实际只有 1 条活跃）+ 无界 cached executor（`grpc-default-executor`，压测中 7 秒生灭 23 条线程），每个 RPC 在 event loop 与 executor 间跳两次，连接的全部编解码串在单条 ELG 线程上（实测单核占用 ~73%）。围绕线程池形态做了三组测量：默认无界 cached executor（基线 64,838）、`directExecutor()`、与 wire 同款的有界 EagerThreadPool（20/200/queue0）。**正统 gRPC 参照口径现统一取 eager pool**（对齐 wire 服务端形态，09-26 安静环境复测 70,334，见上表），另两组对照均未合入：

- `directExecutor()`（回调直接跑在 ELG，零跳变）：cached 基线 64,838 → 92,906 / 85,738，**4 成开销在线程往返本身**；
- 有界 EagerThreadPool 作为参照标准口径：09-26 安静环境 3 轮 69,711 / 71,343 / 69,949（均值 **70,334**，取代此前噪声窗口的 67,883）。固定线程消掉生灭、吞吐较 cached 基线略增，但消不掉 event loop↔executor 往返——那要 `directExecutor()` 才拿得回。

**互操作与正统 gRPC 的约 32k 差距分解**（两边客户端相同——均为 grpc-java，变量只剩服务端：wire 服务端 102,031 vs grpc-java 服务端 eager pool 70,334）：

- **约 23k：回调穿越层**。directExecutor 对照把这块钉死（92,906 − eager 基线 70,334 ≈ 22.6k；directExecutor 那格取自其对照实验原窗口，与 09-26 eager 属跨窗口，此差值为估算）。grpc-java 服务端每 RPC 的回调链是三层包装——`JumpToApplicationThreadServerStreamListener`（跳线程 + Context 传播，ServerImpl.java:791）、`SerializingExecutor`（回调可重入串行化，:479）、再过一层 switchingExecutor（:591）——多次 executor 提交才落到用户线程池；wire 服务端是单次 `serverExecutor.execute(dispatch)`，业务线程解码+调用+编码+写回一条龙。这层是通用框架为"任意 executor 下线程语义正确"付出的结构性成本。
- **约 9k：通用机器差异**（此时两边线程形态已对齐）。grpc-java 每 RPC 的 Metadata 双向解析转换、Context 生命周期、ServerCall/trailers 状态机、PerfMark 埋点等通用开销，对比 wire 的精简派发路径；外加 SETTINGS 差异（grpc-java 窗口 1MB vs wire 64KB，对本负载影响小）与预热不对称残余。此块的精确归因需对服务端采样热点对比，列为方向性结论。

反过来说，这约 23k 正是 wire 单次派发设计的价值证明：它省掉的不是线程池本身，而是每 RPC 必付的"回调穿越税"。

生产建议：默认无界 cached pool 在突发下会无限扩线程，应换成有界池（吞吐不损失）；但要拿回线程往返那 4 成，只能 `directExecutor()` 且业务 handler 必须非阻塞——这正是 wire 服务端的形态（event loop 做轻活、重活一次性派发），其 10.5 万与该诊断自洽。

附带教训：bench-grpc 首跑曾钉死在约 1.5 万 QPS——benchmark 模块原本没有 `logback.xml`，logback 缺省 root=DEBUG，grpc-java 的 `NettyClientHandler` 对每个 HTTP/2 帧在 event loop 上同步打 DEBUG 日志，日志开销成了瓶颈。已加配置将 `io.grpc` 门禁到 INFO。

## 服务端记账改动复测（2026-09-25）

`ded374ec` 与 `0d8a63a6` 把服务端几处"只被声明不被执行"补实：accept 路径加了限连计数（`maxServerConnections` 落地）、每流路径加了 inflight 计数（`drainInflightRequests` 从此对 wire 真正生效）、反射 bidi 流补了终止帧。三者都贴着吞吐关键路径，故在停掉 IDEA 与办公类应用后的安静窗口重测 wire 管线腿——分进程长驻（`ROLE=provider` 常驻 + `ROLE=consumer DISPATCH=pipeline`），20 线程、WARMUP=5s、DURATION=40s：

| 轮次                     | QPS    | 总调用    |
|--------------------------|--------|-----------|
| 第一轮（作预热，不计入） | 89,054 | 3,562,179 |
| 第二轮                   | 90,541 | 3,621,657 |
| 第三轮                   | 89,524 | 3,580,953 |
| 第四轮                   | 89,770 | 3,590,809 |

有效三轮均值 **89,945**，极差 1.0k（1.1%）。对照 09-24 帧折叠后的 87,411（极差 0.2%）是 **+2.9%**；与同日附加改动一节里 STPE 替换后测得的 89.0k 同档，因此读作**吞吐无损**，那 +2.9% 不解读为提升——跨窗口比较，量级仍落在环境噪声内。

未覆盖：Direct API 消费端（92,423）与 grpc-java 互操作（104,967）本轮未重测。服务端改动对三条腿同等生效，但按"改哪测哪"的纪律，那两格的口径值仍沿用 09-24 记录。

## dubbo 协议对照（2026-12-12）

**结论**：dubbo 协议（`dubbo-all-shaded` 3.3.7）分进程 3 轮均值 **111,076**、峰值 **111,700**、极差 1.1%，约为同窗口 jaws + netty 分进程均值 139,385 的 79.7%，高于 wire 的 HTTP/2 各腿（8.7 万–10.5 万）。jaws 侧对照值已同窗口重测（见下文「jaws 同窗口对照」子节），该差值不再跨采集窗口。

复现（两终端；provider 长驻，consumer 可多轮复用同一服务端）：

```bash
ROLE=provider ./run-sample.sh bench-dubbo                          # 终端 A，Ctrl+C 停止
ROLE=consumer THREADS=20 DURATION=40 ./run-sample.sh bench-dubbo   # 终端 B
```

| 轮次   | 总调用    | QPS     |
|--------|-----------|---------|
| 第一轮 | 4,419,683 | 110,492 |
| 第二轮 | 4,441,463 | 111,037 |
| 第三轮 | 4,468,009 | 111,700 |

均值 **111,076**，峰值 **111,700**，极差 1,208（1.1%）。配置：dubbo 协议直连（`RegistryConfig("N/A")`，consumer 直拨 `dubbo://host:port`，无注册中心）、fastjson2 序列化、20 线程、DURATION=40s、`hello(String)` 单字符串往返，负载与上文各腿一致。

错误：三轮 Errors 均为 0（含返回值校验）。预热时长未随本轮数据留存。

harness 为随仓的 `DubboBenchmark`（`bench-dubbo`），与 jaws / wire / grpc 三条腿共用同一套 `runPhase` / `printResult` 骨架与同一个 `DemoService.hello`。依赖为 `dubbo-all-shaded` 3.3.7 并排除 `io.netty:netty-all`：该 jar 把 netty relocate 到 `org.apache.dubbo.netty.shaded.io.netty`，与根 pom 管理的 netty 4.2.20 完全隔离，dubbo 侧跑的是它自带的那份 netty。

### jaws 同窗口对照（2026-12-12，fastjson2）

**结论**：同窗口重测 jaws + netty（fastjson2）分进程 3 轮均值 **139,385**、峰值 **139,445**、极差 0.10%。dubbo 协议 111,076 是它的 **79.7%**，jaws 是 dubbo 的 **1.255 倍**，折合每请求双端合计差 **1.828us**（jaws 7.174us vs dubbo 9.003us）。本组把上一节的 dubbo 数据从「跨窗口对照」变成同窗口对照，jaws 侧对照值以本组为准。

复现（两终端；jaws 腿默认 PORT=10010 / fastjson2 / netty）：

```bash
ROLE=provider ./run-sample.sh bench-jaws                                 # 终端 A
ROLE=consumer THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-jaws  # 终端 B
```

| 轮次   | 总调用    | QPS     |
|--------|-----------|---------|
| 第一轮 | 5,575,900 | 139,398 |
| 第二轮 | 5,572,442 | 139,311 |
| 第三轮 | 5,577,780 | 139,445 |

均值 **139,385**，峰值 **139,445**，极差 134（0.10%）。配置：jaws 协议 + netty TCP、fastjson2 序列化、20 线程、DURATION=40s、`hello(String)` 单字符串往返，负载与 dubbo 腿一致。

要点：

1. **比值与序列化无关**：fastjson2 同窗口 1.255、hessian2 同窗口 1.257，两个比值几乎重合。
2. **跨窗口漂移约 1%**：本组 139,385 对 09-07 的 140,692 为 −0.93%（峰值 139,445 对 142,876 为 −2.4%）。窗口差不足以解释 dubbo 与 jaws 之间约 2.8 万 QPS 的差距。

错误：三轮 Errors 均为 0（含返回值校验）。预热时长未随本轮数据留存。

### hessian2 序列化对照（2026-12-12）

**结论**：同窗口下 dubbo 协议换 hessian2 为 **103,782**、jaws + netty 换 hessian2 为 **130,494**，jaws 是 dubbo 的 **1.257 倍**——与 fastjson2 下的 1.255 倍几乎一致。**序列化方式不解释两者的吞吐差距**；下文「编解码与序列化交界的机制差异」一节据此修正了归因。

复现（两终端；jaws 腿同参数，PORT=10010）：

```bash
ROLE=provider SERIALIZATION=hessian2 ./run-sample.sh bench-dubbo                    # 终端 A
ROLE=consumer SERIALIZATION=hessian2 THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-dubbo  # 终端 B
```

| 腿（20 线程 / WARMUP=5s / DURATION=40s） | 三轮 QPS                    | 均值        | 峰值        | 极差  |
|------------------------------------------|-----------------------------|-------------|-------------|-------|
| dubbo → dubbo（netty TCP / hessian2）    | 103,674 / 103,403 / 104,269 | **103,782** | **104,269** | 0.83% |
| jaws → jaws（netty TCP / hessian2）      | 129,943 / 130,921 / 130,617 | **130,494** | **130,921** | 0.75% |

每请求耗时对照（`1e6 / QPS`，双端合计口径）：

| 序列化    | dubbo    | jaws     | 差值         |
|-----------|----------|----------|--------------|
| fastjson2 | 9.003 us | 7.174 us | **1.828 us** |
| hessian2  | 9.636 us | 7.663 us | **1.972 us** |

要点：

1. **换 hessian2 后每请求差距没有收窄，反而 +0.144us（+7.9%）**。绝对 QPS 差从 28,309 降到 26,712 只是因为两边同时变慢，比值（1.255 → 1.257）基本不动。
2. **这次切换已把「元数据降级」从 dubbo 侧拿掉**——dubbo 的 hessian2 适配层（`Hessian2ObjectOutput/Input`）的 `writeUTF/writeInt/writeLong/writeByte` 都是原生 hessian2 流式写（`mH2o.writeString/writeInt/writeLong`），不像 fastjson2 那样转调 `writeObject` 走 JSONB。差距仍在，说明该机制不是 3 万的来源。
3. 各自相对 fastjson2 的降幅：jaws −6.4%（130,494 vs 139,385，同为 12-12）、dubbo −6.6%（103,782 vs 111,076，同为 12-12）。两者降幅几乎一致（dubbo 略大 0.2 个百分点），进一步说明它在 fastjson2 下并未额外吃亏。

错误：两组各三轮 Errors 均为 0（含返回值校验）。预热时长未随本轮数据留存。

### 编解码与序列化交界的机制差异（源码分析，差异二已被实测证伪）

**结论**：把「jaws 14 万 vs dubbo 11.1 万」放到编解码与序列化的交界处看，代码层面的差异确实存在，但**都不是该差距的来源**：一是「dubbo 的 Codec2 模块中立、必须自己转一道 byte[]」这个前提本身不成立（netty4 的桥接层零拷贝）；二是 fastjson2 适配层的元数据降级虽属实，但换用无降级的 hessian2 后差距并未收窄（见上一节）。本节保留为机制记录，**归因结论以实测为准**。

源码基线：本地 dubbo master（`3.3.8-SNAPSHOT`，commit `51e3a3e88f`），与压测所用的 `dubbo-all-shaded` 3.3.7 非同一快照，结论以 3.3.7 复核为准。

**前提修正——桥接层零拷贝**：`NettyCodecAdapter.InternalEncoder/InternalDecoder` 用 `NettyBackedChannelBuffer` 直接包装 netty `ByteBuf`（仅一个 `final ByteBuf buffer` 字段，读写全部直通），不经过 `HeapChannelBuffer` 那条 byte[] 路径。所以「Codec2 不依赖 netty → 必然多一次拷贝」这条链在 netty4 上不成立。

**差异一：协议头与 body 的物化（解码侧）**

| 步骤         | dubbo                                                                                                                                 | jaws                                                              |
|--------------|---------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------|
| 帧头         | 每次帧解析 `new byte[Math.min(readable, 16)]` + `readBytes`（`ExchangeCodec.decode`）                                                 | `NettyDecoder` 直接 `readShort/readByte/readLong/readInt`，零分配 |
| body 交付    | `DubboCodec.readMessageData` 把整段 body `new byte[len]` + `read`，再包 `UnsafeByteArrayInputStream`                                  | `readRetainedSlice` + `ByteBufInputStream`，零拷贝                |
| 尾帧空探     | `DubboCountCodec` 的 do-while 读完最后一帧后必然再探一次 `decode`（再分配一个头数组后回滚 readerIndex），外加 `MultiMessage.create()` | `ByteToMessageDecoder` 循环，`readableBytes` 不足直接返回         |
| 解码所在线程 | IO 线程只做 byte[] 物化，JSONB 解析在业务线程（`decode.in.io.thread` 默认 false）                                                     | IO 线程只解析帧头并 retain，业务线程做解码                        |

body 物化是为延迟解码服务的（`DecodeableRpcInvocation/Result` 持 byte[] 跨线程），属于设计取舍而非疏漏。

**差异二：fastjson2 适配层的元数据降级（机制属实，但非差距来源）**

dubbo 的 fastjson2 实现把**所有**基础类型写都转给了 `writeObject`：

```java
// FastJson2ObjectOutput
public void writeUTF(String v) { writeObject(v); }
public void writeByte(byte v)  { writeObject(v); }
```

而 `writeObject` 是 `JSONB.toBytes` + 4 字节长度 `byte[]` + `os.write`；读侧 `readUTF` 同样转 `readObject(String.class)`，再叠一次 `readLength()` 的 `new byte[4]`。结果是**协议元数据字段也要走 JSONB 往返**。jaws 的 `FastJson2Serialization` 只让业务对象走 JSONB，元数据走 `DataOutputStream` / `DataInputStream` 原生，attachments 的每个 KV 也是原生 `writeUTF`。

以 `hello(String)` 单次调用计（n 为参数个数）：

|        | dubbo 字段                                                                                    | JSONB 次数 | jaws 字段                                                                 | JSONB 次数 |
|--------|-----------------------------------------------------------------------------------------------|------------|---------------------------------------------------------------------------|------------|
| 请求体 | `writeUTF`×5（dubboVersion / path / version / methodName / paramDesc）+ arg + attachments map | **6 + n**  | `writeUTF`×3（interface / method / paramDesc）+ arg + attachments size/KV | **n**      |
| 响应体 | `writeByte`（转 JSONB）+ `writeObject` + attachments map                                      | **3**      | `writeLong`（原生）+ `writeUTF`（原生）+ `writeObject`                    | **1**      |

双端合计，dubbo 每请求多做约 8 次 JSONB 编码 + 8 次 JSONB 解码（含相应临时 byte[]），而 `hello(String)` 的 body 只有一百多字节。

**附带：诊断层每请求分配**

- 编码侧每次都构造 `Collections.singletonMap("requestId", id)`（Long 装箱）再传给 `DiagnosticSpan.observe`，span 为 null 时是纯白分配；
- 解码成功路径也调 `RpcDiagnostics.codec`，内部 `fields(...)` 先建 6 项 Map（多次装箱）再判断是否记录。

两者与编解码同线程同生命周期，计入交界成本；jaws 侧无对应开销。

**量级对照（已被实测否证）**：139,385 vs 111,076 折合每请求双端合计差约 **1.83us**（1/111076 − 1/139385）。机制上差异二的估算量级（2~4us，fastjson2 短字符串 100~300ns/次）确实能覆盖这个差，但 hessian2 实测推翻了它：换成无元数据降级的 hessian2 后，差值从 1.828us 变为 1.972us，**没有收窄**。按本文纪律，估算量级不可用于归因。

**验证方案**：

1. **JFR 采样两侧 provider/consumer**，看 `JSONB.toBytes/parseObject`、`DubboCodec.readMessageData`、`Bytes.copyOf` 的占比——若 JSONB 元数据占比是个位数百分比，差异二不成立，差距在别处；
2. **最小 patch 对照**：把 dubbo 的 `FastJson2ObjectOutput.writeUTF/writeByte` 改成原生写、`readUTF` 改成原生读（不改协议布局），同窗口重测。这是把差异二从相关变成因果的唯一判定性实验；
3. ~~**换序列化交叉验证**~~ —— **已执行（见「hessian2 序列化对照」一节）**：hessian2 的 `writeUTF/writeInt/writeLong/writeByte` 确认是原生流式写、不转调 `writeObject`，而换过去后 dubbo 的每请求差距未收窄（1.828us → 1.972us）。**差异二被证伪**，3 万差距不在序列化与编解码的交界处。

剩余待查方向（未执行）：线程模型（dubbo 默认 `decode.in.io.thread=false` 带来的 IO↔业务线程往返、`SERVER_THREADS=200` 的池形态）、pipeline 层级与 handler 数量、每请求的 `DefaultFuture` / `RpcContext` 生命周期成本。建议先做第 1 项的 JFR 双向采样再定方向。

### provider 换用 jaws 线程池（2026-12-13）

**结论**：provider 侧业务线程池从 dubbo 默认 `fixed` 换成 jaws 的 `EagerThreadPoolExecutor`（core=20 / max=200）后，分进程 3 轮均值 **122,686**、峰值 **122,982**、极差 0.58%，三轮 0 错误。该值较 12-12 的 dubbo 腿 111,076 高 10.5%，但**两者跨采集窗口，按本文纪律不作归因**；且收益来自池实现还是线程数 200→20 尚未区分（见要点 2）。

复现（两终端；provider 侧以 `-Dthreadpool=jaws` 选中随仓的 `JawsThreadPool` SPI 扩展，不传则仍为 dubbo 默认 `fixed`）：

```bash
JAVA_TOOL_OPTIONS="-Dthreadpool=jaws -DcoreThreads=20" ROLE=provider ./run-sample.sh bench-dubbo   # 终端 A
ROLE=consumer THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-dubbo                            # 终端 B
```

| 轮次   | 总调用    | QPS     |
|--------|-----------|---------|
| 第一轮 | 4,912,023 | 122,801 |
| 第二轮 | 4,891,032 | 122,276 |
| 第三轮 | 4,919,275 | 122,982 |

均值 **122,686**，峰值 **122,982**，极差 706（0.58%）。配置：dubbo 协议直连、fastjson2、20 线程、DURATION=40s、`hello(String)` 单字符串往返，负载与上文各腿一致；唯一变量是 provider 侧业务线程池。

错误：三轮 Errors 均为 0（含返回值校验）。预热时长未随本轮数据留存。

线程池形态：`JawsThreadPool` 注册为 dubbo `threadpool` SPI 的 `jaws` 扩展，内部返回 jaws 的 `EagerThreadPoolExecutor`（`corethreads=20` / `threads=200` / `queues=0`）+ `DefaultThreadFactory` + `AbortPolicyWithStats`，并调 `prestartAllCoreThreads()`。与 dubbo 默认 `fixed`（core=max=200、`SynchronousQueue`、懒创建）的差异：jaws 池先扩线程再入无界队列、以提交数门控（`maxSubmittedTasks = max + queueCapacity`），20 并发下业务线程稳在 20 个；`fixed` 则涨到 200 个。

要点：

1. **与 12-12 的 111,076 跨窗口，不作归因**。差值 +10.5%（每请求双端合计 9.003us → 8.151us）需同窗口 A/B 复测才能作为口径。
2. **收益来源未区分**：jaws 池与 `fixed` 同时变了「池实现」与「线程数（200 → 20）」两个变量。要拆开需补跑 `fixed` + `threads=20`（纯线程数效应），或 dubbo 自带 `eager` + 放大 `queues`（纯池实现效应）。
3. **dubbo 自带 `eager` 不能直接当对照**：其 `TaskQueue` 容量为 `queues <= 0 ? 1 : queues`，`queues=0` 时容量 1；`offer` 先判「有空闲线程就入队」，队列一旦占满且池已达 max 就直接 reject。实测 `corethreads=20` + 默认 `queues=0` 触发拒绝风暴——provider 侧 544 万次 `Thread pool is EXHAUSTED`，consumer 三轮各 8.6k~9.7k 个 `RpcException`，QPS 掉到约 5.3 万。jaws 池用无界队列 + 提交数门控，无此问题。

### 元数据字段原生序列化对照（2026-12-13）

**结论**：把 dubbo fastjson2 适配层的元数据字段从 `writeObject`（JSONB 往返）改为原生直写后，同窗口配对 6 轮（两组各 3 轮）给出 `jaws` 序列化均值 **123,292** vs 内置 `fastjson2` **121,966**，差 **+1,326（+1.09%）**；三轮配对差 +2,680 / +1,098 / +201 **同向为正**，方向可信，但幅度被 `jaws` 组自身轮间极差（2.01%）覆盖，配对 t ≈ 1.83（df=2，双尾临界值 4.30）**不显著**——本组只支持「方向为正、幅度待定」，不构成定论。对「差异二」的判定与 hessian2 交叉验证一致：**元数据降级不是 dubbo 与 jaws 之间约 2.8 万 QPS 差距的来源**。

复现（两终端；`SERIALIZATION` 两端必须一致，否则一端内置 fastjson2、一端新实现，解码失败）：

```bash
# 终端 A（provider，jaws 线程池 + jaws 序列化）
SERIALIZATION=jaws JAVA_TOOL_OPTIONS="-Dthreadpool=jaws -DcoreThreads=20" ROLE=provider ./run-sample.sh bench-dubbo
# 终端 B（consumer，跑 3 轮）
SERIALIZATION=jaws ROLE=consumer THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-dubbo

# 对照组：不带 SERIALIZATION 即内置 fastjson2，其余完全相同
ROLE=provider JAVA_TOOL_OPTIONS="-Dthreadpool=jaws -DcoreThreads=20" ./run-sample.sh bench-dubbo
ROLE=consumer THREADS=20 WARMUP=5 DURATION=40 ./run-sample.sh bench-dubbo
```

| 组（20 线程 / WARMUP=5s / DURATION=40s） | 轮次   | 总调用    | QPS     |
|------------------------------------------|--------|-----------|---------|
| `jaws`（元数据原生直写）                 | 第一轮 | 4,976,954 | 124,424 |
| `jaws`                                   | 第二轮 | 4,940,148 | 123,504 |
| `jaws`                                   | 第三轮 | 4,877,953 | 121,949 |
| `fastjson2`（内置）                      | 第一轮 | 4,869,740 | 121,744 |
| `fastjson2`                              | 第二轮 | 4,896,247 | 122,406 |
| `fastjson2`                              | 第三轮 | 4,869,914 | 121,748 |

| 组          | 均值        | 峰值        | 极差           | 每请求双端合计耗时（`1e6 / QPS`） |
|-------------|-------------|-------------|----------------|-----------------------------------|
| `jaws`      | **123,292** | **124,424** | 2,475（2.01%） | 8.110 us                          |
| `fastjson2` | **121,966** | **122,406** | 662（0.54%）   | 8.199 us                          |

配置：dubbo 协议直连、20 线程、WARMUP=5s、DURATION=40s、`hello(String)` 单字符串往返，负载与上文各腿一致。两组 provider 均带 `JAVA_TOOL_OPTIONS="-Dthreadpool=jaws -DcoreThreads=20"`，**唯一变量是序列化实现**。六轮 Errors 均为 0（含返回值校验）。

实现：`JawsSerialization` 注册为 dubbo `serialization` SPI 的 `jaws` 扩展，`writeBool/Byte/Short/Int/Long/Float/Double/UTF/Bytes` 全部直写 `DataOutputStream`（`writeUTF` 用 `int 长度 + UTF-8`，`-1` 表示 null，两端对称），**只有 `writeObject` 保留 JSONB**，feature 组合、`Fastjson2CreatorManager` / `Fastjson2SecurityManager`、类匹配校验均与 dubbo 原实现逐项对齐。content type id 取 30：dubbo 协议头只给序列化留 5 位（`SERIALIZATION_MASK = 0x1f`），内置已占 2/3/4/6/7/8/9/10/11/12/16/18/21/22/23/25/27/28/31，复用 23 会与内置 fastjson2 撞 id，而 `CodecSupport` 对撞 id 的后加载者只打 error 后静默丢弃。

要点：

1. **方向可信、幅度未定论**：三轮配对差全为正说明元数据 JSONB 往返确有可测成本；但配对差单调衰减（2,680 → 1,098 → 201），而采集顺序是先连跑 3 轮 `jaws` 再连跑 3 轮 `fastjson2`，顺序/漂移混淆的嫌疑很大。要坐实这 1.09% 需改成 ABAB 交错（两组交替各 3 轮）把漂移摊平。
2. **与「差异二」的关系**：本组是「最小 patch 对照」的直接执行（把 `writeUTF` / `writeByte` 改原生写，不改协议布局），回收量级仅每请求 0.089us（8.199us → 8.110us），远小于解释 12-12 那 1.828us 差距所需的量级。与 hessian2 交叉验证（无元数据降级、差距未收窄）相互印证，**差异二维持证伪**。
3. **跨窗口不归因**：本节 `fastjson2` 组 121,966 与上一节 12-13 的 122,686 同为 jaws 线程池 + 内置 fastjson2，差 −0.6%，属跨窗口漂移，仅作一致性旁证。
4. **剩余待查方向不变**：线程模型（`decode.in.io.thread=false` 的 IO↔业务线程往返、池形态已由上一节部分覆盖）、pipeline 层级与 handler 数量、每请求 `DefaultFuture` / `RpcContext` 生命周期成本，以及「差异一」中的帧头 `new byte[16]` 与 body 物化。

## triple 协议对照

**结论**：dubbo triple 协议（`tri://`，HTTP/2）生成码口径（2026-12-13）分进程 3 轮均值 **59,689**、峰值 **60,625**、极差 2.7%，约为 12-12 同窗口 jaws + netty 分进程均值 139,385 的 42.8%、dubbo 协议 111,076 的 53.7%，仍低于 wire 的 HTTP/2 各腿（8.7 万–10.5 万）。jaws 腿对照值取 12-12 同窗口重测的 139,385（见「jaws 同窗口对照」子节）。12-12 的 POJO + wrapper 口径为均值 57,699、峰值 58,763；两条 triple 口径既跨采集窗口又换了编解码路径，按本文纪律不作归因。

复现（两终端；provider 长驻，consumer 可多轮复用同一服务端）：

```bash
ROLE=provider ./run-sample.sh bench-triple                          # 终端 A，Ctrl+C 停止
ROLE=consumer THREADS=20 DURATION=40 ./run-sample.sh bench-triple   # 终端 B
```

### 生成码口径（2026-12-13）

| 轮次   | 总调用    | QPS    |
|--------|-----------|--------|
| 第一轮 | 2,361,604 | 59,040 |
| 第二轮 | 2,424,982 | 60,625 |
| 第三轮 | 2,376,025 | 59,401 |

均值 **59,689**，峰值 **60,625**，极差 1,585（2.7%）。配置：triple 协议直连（`RegistryConfig("N/A")`，consumer 直拨 `tri://host:port`，无注册中心）、生成码 stub（原生 protobuf 编解码，无 wrapper codec、无可插拔序列化）、20 线程、DURATION=40s、`sayHello(HelloRequest)` 单字符串往返，负载形状与上文各腿一致。默认端口 20890，避开 dubbo 腿的 20880 及其元数据端口（20881 / 20882）。

错误：三轮 Errors 均为 0（含返回值校验）。预热时长未随本轮数据留存。

### POJO + wrapper 口径（2026-12-12）

| 轮次   | 总调用    | QPS    |
|--------|-----------|--------|
| 第一轮 | 2,350,533 | 58,763 |
| 第二轮 | 2,260,456 | 56,511 |
| 第三轮 | 2,312,903 | 57,823 |

均值 **57,699**，峰值 **58,763**，极差 2,252（3.9%）。配置同生成码口径，区别在服务接口：`DemoService` 是 POJO，triple 走 dubbo 的 wrapper codec，负载由 `serialization` 决定（consumer 侧直连 URL 参数，本轮为 fastjson2）。三轮 Errors 均为 0（含返回值校验）；预热时长未随本轮数据留存。

harness 为随仓的 `TripleBenchmark`（`bench-triple`），与 dubbo / jaws / wire / grpc 各腿共用同一套 `runPhase` / `printResult` 骨架，依赖同为 `dubbo-all-shaded` 3.3.7（排除 `io.netty:netty-all`）。生成码口径下，服务接口来自 `src/main/proto/triple_benchmark.proto`，由 `protobuf-maven-plugin` + `org.apache.dubbo:dubbo-compiler` 在构建期生成 `TripleBenchmarkService`（继承 `DubboStub`）与 `DubboTripleBenchmarkServiceTriple`：provider 继承其 `ImplBase`，由生成码的 `getInvoker` 装配 `StubInvoker` 处理器（无反射）；consumer 侧 `ReferenceConfig` 直接拿到生成 stub。负载由生成码的 `StubMethodDescriptor` 以 `Message.toByteArray()` 编解码，因此 `bench-triple` 不再接受 `SERIALIZATION` 参数。
