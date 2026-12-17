# 一个项目玩转多个内核：Dubbo，gRPC，Nacos，RocketMQ

> **Java 17+** | **核心 3 万余行** | **实测约 14 万 QPS** | **存储内核实测约 2.7M msg/s** | **单仓库 Apache-2.0**

读源码这件事有个很常见的困境：Dubbo 太厚，翻到第三层就迷路；gRPC 太"标准"，看完 API 不知道线路上发生了什么；Nacos 的客户端 SDK 是黑盒，服务端又是一座城；RocketMQ 的 CommitLog 人人都能背，但你很难不动它一根手指就宣称"懂了"。

我的解法反过来：**不逐个读四个项目，而是在同一个项目里，把四个内核各自手写一遍。** [jaws](https://github.com/javahongxi/jaws) 就是这场实验的载体——一个 RPC 框架做底座，往上长出四个"内核验证件"：Dubbo 的形状、gRPC 的线、Nacos 的协议、RocketMQ 的存储。它们不是四个 demo 拼盘，而是**同一套基础设施的四种生长方向**：wire 手写的 gRPC 线格式养活了 harbor 注册中心，jaws 协议扛住了 store 的 MQ 级写入压力。

这篇文章想讲清楚的就是这个"交叉验证"的网络：每个内核你亲手写到什么深度，就换来什么程度的理解。

---

## 🎯 为什么是这四个？

因为它们恰好占满了分布式基础设施的四条主干：

| 内核     | 对标物   | jaws 里的实现 | 亲手写到的深度                                  |
|----------|----------|---------------|-------------------------------------------------|
| RPC 框架 | Dubbo    | `jaws-core`   | 七层骨架 + SPI 扩展 + 集群容错，全链路异步      |
| 线级协议 | gRPC     | `jaws-wire`   | HTTP/2 帧 → gRPC 线格式，**零 grpc-java 依赖**  |
| 注册中心 | Nacos    | `jaws-harbor` | 手写 Nacos gRPC 协议，真 nacos-client 直连跑通  |
| 消息存储 | RocketMQ | `jaws-store`  | mmap CommitLog + ConsumeQueue + 组提交 + 长轮询 |

判断"玩转"的标准我也定得很朴素：**不是会调用，而是能被对端验收。** wire 要能让 `grpcurl` 和 grpc-java 打穿；harbor 要能让官方 `nacos-client`（内部是 grpc-java 内核）注册、订阅、收推送、注销全程无感；store 要能扛住 RocketMQ 同款负载形状压出可归因的极限数字。

---

## 🧩 内核一：Dubbo 的形状——七层骨架，约 1/7 代码量

jaws-core 的定位是 **RPC 骨架的标杆**：用约 Dubbo 核心骨架 1/7 的代码量，把工业级 RPC 的核心机制各实现一遍——

```
org/hongxi/jaws/
├── transport/      # 连接与字节收发（netty / http2 / http / adaptive 四种传输）+ 编解码与序列化 SPI
├── protocol/       # export/refer 端点装配（jaws / Injvm），绑定传输层 Server/Client
├── filter/         # 套在 Caller 上的调用拦截链（refer/export 时逐层包装）
├── cluster/        # directory + router 链 + 六种负载均衡 + 三种容错
├── registry/       # ZooKeeper / Nacos / Harbor 三腿服务发现
├── proxy/          # 把 Cluster 包成用户接口的代理装配（接口调用 → Request）
└── config/         # ServiceConfig / ReferenceConfig 声明式编排
```

每一层都能在 Dubbo 里对号入座：`Protocol` 接口的 `export`/`refer` 对称、Router 链做候选集裁剪、failover/failfast/failsafe 兜底、warm-up 让冷启动机器权重线性渐增。连自定义协议头都是同款形状——16 字节头、flag 里嵌序列化标识，`fastjson2 / hessian2 / protostuff` 三种序列化可插拔。

差别在取舍。Dubbo 的扩展体系是 `@Adaptive` + IoC + AOP，jaws 的 `ExtensionLoader` 直接复用 JDK 的 `META-INF/services/` 约定，`@Spi` / `@Extension` 只是轻量元数据。代价是少了 URL 驱动的自适应包装，收益是**任何懂 JDK 的人都能一眼看懂扩展怎么被加载**。

工业语义也没缺席：四阶段优雅停机（注销 → 停止接收 → 等在途 → 关连接）、全局/服务级/方法级三层动态配置热更新、泛化调用、Micrometer + OpenTelemetry 可观测。一根 `CompletableFuture` 从 proxy 贯穿到 transport，Provider 端原生异步，全链路零阻塞——8 核实测约 14 万 QPS。

**这一内核换到的理解**：下次在 Dubbo 里看到一个 Router 链、一个 failover 集群，你能立刻说出"这是在解决我这第几层的什么问题"。骨架对了，剩下的只是血肉多寡。

---

## 🧩 内核二：gRPC 的线——不引一行 grpc-java，却被 grpcurl 打穿

很多人以为"兼容 gRPC"要基于 grpc-java 魔改。jaws-wire 走的是另一条路：**从 HTTP/2 帧开始手写**——HEADERS/DATA 帧怎么组、HPACK 怎么处理、gRPC 的 Length-Prefixed Message 怎么封、一元和三种流式的帧序怎么排——全部自研，`jaws-wire` 的 `pom.xml` 里没有一个 `grpc` 依赖。

验收证据不是自测，而是异构对端：

```bash
./run-sample.sh wire      # wire 线格式直连，grpcurl 可反查、可调用
./run-sample.sh interop   # grpc-java ↔ jaws-wire 双向互操作
```

`grpcurl` 这个"听话的小客户端"能打通，只能说明线格式对了个大概。真正压出台面的是**有状态的、刁钻的对端**：与 grpc-go 对端互通时撞出来的"四道墙"（HTTP/2 与 h2c 兼容差异、gRPC 帧排序竞态、实例元数据约定、GOAWAY 后的连接状态机），每一道都被写成回归测试钉住。这里有一条贯穿全项目的验证纪律：**jaws-to-jaws 自测全绿不等于协议互通**——同一套实现的两边会互相掩盖问题，兼容性必须用第三方工具反向验证。

这一层后来还被复用了两次：一次是 harbor 把它当服务端底座（下面讲），一次是 Go 侧的 [Sweet](https://github.com/javahongxi/sweet) 框架反过来调 jaws 的 Java 服务——Go 客户端调 Java 服务端，一元和流式同一条连接跑通。

**这一内核换到的理解**：gRPC 不再是一个 API 门面，而是"H2 帧 + 5 字节消息前缀 + 三个 trailer"的确定性描述。你知道了协议栈里每一层默认替你做了什么、以及哪些东西默认**不**给你看。

---

## 🧩 内核三：Nacos 的协议——让真 nacos-client 连上来还浑然不觉

harbor 是整个仓库里最"狠"的一个验证件：**一个 Nacos 兼容的注册中心 + 配置中心，服务端架在自研 wire 之上，标准 `nacos-client`（3.2.3）直连跑通完整闭环。**

```java
NamingService naming = NacosFactory.createNamingService(props);  // 官方 SDK，grpc-java 内核
naming.registerInstance("test-service", "DEFAULT_GROUP", instance);
List<Instance> got = naming.getAllInstances(...);  // 经 BiStream 订阅推送拿回
naming.deregisterInstance(...);                    // 注销后查询为空
```

读和写**都走 SDK**，不查内存——意味着 nacos-client 用 grpc-java 发请求，harbor 的 wire 服务端解析 protobuf 帧、按 `metadata.type` 分派十几种请求、把 `Any` 里的 JSON 编解码、存进连接级会话、再经双向流把变更推回去。每一字节都和官方实现对齐，客户端全程不知道对面不是真 Nacos。

要兼容的是行为不是接口，于是 Nacos 的真实世界把三课逼到了台面上：

- **连接是一等公民**。同一个客户端进程会从同一 IP 开多条连接，注销必须按连接而不是按 IP——解法是把 `CONNECTION_ID` 从 TCP parent channel 一路透传到业务上下文，主存改成 `ClientSession`，服务存储退化成反向索引。
- **HTTP/2 控制帧对业务 handler 默认不可见**。Nacos 3.x 空闲时靠 gRPC keepalive PING 帧保活，而 `Http2FrameCodec` 默认把 PING 吃掉不下传——健康连接被 90 秒 watchdog 误杀。修法是显式 forward 入站 PING 刷新 lastActiveTime。不做长连接服务，这课学不到。
- **AP 一致性里"顺序无关"有多重要**。手写 Distro 的 revision 对账最初用滚动 hash，栽在 `ConcurrentHashMap` 遍历顺序上：owner 节点的 session 是增量演化的、副本节点是批量灌入的，同样的数据永远算不齐。换成 XOR 累加（满足交换律）后补了个回归测试，还做了一次 mutation check——改回旧算法，测试立刻精确地红，证明是真哨兵不是假绿。

在此之上还长出了一个配置域的 **自研 Raft CP**：持久实例与配置走 Raft 强一致，临时实例继续走 Distro AP——一个注册中心里同时体验 AP 与 CP 两套一致性模型的分界线在哪。

**这一内核换到的理解**：Nacos 2.x 之后"客户端到服务端只有一条 gRPC 通道"不再是口头认知，而是你知道信封怎么折、ACK 的 requestId 错了会怎样重推、心跳超时和订阅推送各自走在哪条流上。

---

## 🧩 内核四：RocketMQ 的存储——2.7M msg/s 的 CommitLog，和它抓出的真竞态

jaws-store 复刻 RocketMQ 存储内核的核心机制：mmap CommitLog 顺序写、ConsumeQueue 定长索引、异步/组提交刷盘、长轮询挂起唤醒。写路径的临界区被刻意压到最小——

1. **锁外**：消息体编码进线程本地 direct buffer（`queueOffset` 等三字段留占位 0），CPU 工作全部在锁外；
2. **全局锁内**：分配位点 + patch 三个字段 + 一次 memcpy 进 mmap 切片。**失败或被拒的写入不消耗任何位点。**

这条形状和 RocketMQ 完全同构：`encode` 在 `putMessageLock` 外完成、锁内只 append。刷盘侧两种策略共享一个基类：ASYNC_FLUSH 走 500ms 节拍器；SYNC_FLUSH 走组提交——不是主动攒批，而是**让并发请求分摊一次 fsync**，`flushOffset` 之前的所有请求被同一次 `force(false)` 集体满足。长轮询的超时预算复刻 RocketMQ 常量并对齐成严格递增链：**broker 挂起 15s < provider 看门狗 25s < 客户端超时 30s**。

极限压测（绕过 RPC、单 JVM 直驱引擎，Apple M2 / NVMe / JDK 21）给出可归因的数字：**约 2.6~2.8M msg/s（四轮均值 2.71M），折算 commitlog 约 501MB/s**。三条证据链把瓶颈钉在全局锁的串行段上：32 生产者不比 16 快、8 个消费泵全程 1:1 跟平、磁盘驻留稳定贴着预算乘法线——**极限在锁，不在盘**。这与 RocketMQ 单 broker 百万级 TPS 的口径来自同一条缝。

更重要的是压测对正确性的反哺：首轮冒烟时所有消费者死于 `BufferUnderflowException`，定性出一个真竞态——位点若在 per-queue 锁里预分配、全局锁里才落盘，同队列并发时"先拿位点、后落盘"会让派发水位越过未写槽，数组寻址读到零单元。修复就是把位点分配移进全局锁，回归用例 `concurrentProducersOnOneQueueNeverExposeIndexHoles` 钉住。**这个洞只在高并发同队列写时暴露，功能测试永远碰不到**——不亲手写一遍，你不会知道 RocketMQ 那些"看起来多余"的锁内分配在防什么。

**这一内核换到的理解**：mmap 之后那次 memcpy 写的就是 page cache（没有第二次堆拷贝），断电即丢的只是脏页；组提交的词源是 InnoDB；page cache 失速探针为什么以 1 秒为界——因为 memcpy 临界区本应微秒级，持锁超秒说明内核卡住了。

---

## 🕸️ 四个内核怎么在一个项目里互相咬合

这才是"一个项目"成立的原因——它们不是并排的四个模块，而是一张互相供电的网络：

```
jaws-core（RPC 骨架：Dubbo 的形状）
   ├── jaws-wire（手写 gRPC 线格式：gRPC 的线）
   │      └── jaws-harbor（Nacos 兼容控制面：Nacos 的协议）
   │              └── 反过来给 core / wire / store 当免依赖的注册中心
   └── jaws-store（RocketMQ 风格引擎：存储的压力，跑在 jaws 协议上）
```

- **wire 养 harbor**：harbor 的服务端就是一个 `WireServer`，多节点 Distro 同步用的又是 `WireClient`——同一套自研线格式，服务端与客户端两种身份，"用自己的轮子驱动自己的车"。
- **harbor 逼 wire 上台阶**：GOAWAY 即时清理、keepalive A8 strikes、PING proof-of-life、优雅关停优先级——每一样都是注册中心这种刁钻对手逼出来的，`grpcurl` 永远逼不出这些。
- **store 验证 core**：MQ 负载压的是 benchmark 压不到的路径——大 payload、高并发写、挂起 15s 的长轮询请求，全链走在 jaws 协议的异步管线上，还要经 harbor 注册中心负载均衡到多 master 分片。

项目名取自《大白鲨》(*Jaws*)，也是 **J**ava **A**sync **W**ire **S**ervice 四个词的首字母。而"咬合"还有第二层含义：对外适配永远是**自己单方面长成对方的齿形**——wire 去对齐 gRPC，harbor 去兼容 nacos-client，store 去复刻 RocketMQ 的存储形状。接第三方，是把自己改到能被接，而不是要求别人让路。

---

## 🚦 五分钟跑遍四个内核

```bash
git clone https://github.com/javahongxi/jaws.git && cd jaws
./run-sample.sh build

./run-sample.sh netty      # Dubbo 的形状：七层骨架最小闭环
./run-sample.sh http2      # HTTP/2 传输 + Server Streaming
./run-sample.sh wire       # gRPC 的线：自研线格式直连，兼容 grpcurl
./run-sample.sh interop    # grpc-java ↔ jaws-wire 双向互操作
./run-sample.sh harbor     # Nacos 的协议：免外部依赖的注册发现闭环
./run-sample.sh harborx    # 用原生 nacos-client 连 harbor
./run-sample.sh raft       # 持久实例走自研 Raft CP，kill 后不丢
./run-sample.sh store      # RocketMQ 的形状：broker → 长轮询消费 → 发送唤醒
./run-sample.sh bench-jaws # RPC 端到端压测（约 14 万 QPS）
./run-sample.sh bench-store # 存储内核压测（约 2.7M msg/s）
```

每条命令背后对应一组可单测的机制，想深挖哪层，仓库 `doc/` 里有对应的精读文档：五篇 RocketMQ 链路精读是 jaws-store 的设计文档，Harbor Raft 精读、gRPC 线格式兼容、全链路异步、尾延迟归因各自成篇。

---

## 📝 坦白：它不是什么

- jaws-core 不追求 Dubbo 的生态广度——10+ 种序列化、per-service 注册中心、K8s 原生服务发现这些明确不做；它是骨架标杆，不是替代品。
- harbor 没有全量持久化承诺、config 域只做 Raft 这条最小闭环，它不是生产级 Nacos 替代。
- jaws-store 不做事务消息、延迟消息、Pop 消费、主从复制；订阅模型取 Pulsar 四式中的 Exclusive 且做成服务端不变量。
- 14 万 QPS、2.7M msg/s 都是单机实测口径，机器与参数写在对应文档里，可复跑、可质疑。

**边界清晰，远胜功能齐全。** 每个模块的定位决定它该用什么尺子量——这四个内核的交付物不是可以上线的中间件，而是四个"被真实对端验收过"的理解。

---

## 🎓 这条路换到的东西

回看四个内核，换来的不是四份轮子，而是四种"被逼迫"：

- Dubbo 的形状逼你把 RPC 的七层切面**做薄且做对**，薄到能读完，对到能跑 14 万 QPS；
- gRPC 的线逼你回答"每一字节到底长什么样"，并让第三方工具来验收；
- Nacos 的协议逼你伺候一个**有状态的、会 keepalive、会重连、会重发**的真实客户端——协议栈的所有边角都被压上台面；
- RocketMQ 的存储逼你在高并发下与竞态正面相遇，并且只有压测才能把它逼出来。

只有当你不用现成的 grpc-java、非要自己把这条线跑通，还要让一个真实的复杂客户端连上来；只有当你把 CommitLog 的全局锁一次一次收紧、再亲眼看到数组寻址如何被一个零单元击穿——你才被迫把每一层都亲手跑到见底。

**四个内核，一套骨架，一个仓库。**

Star ⭐ [javahongxi/jaws](https://github.com/javahongxi/jaws)，或者从任意一个内核进去逛——评论区告诉我你想先拆哪一层，我可以接着那个类往下写。

---

**© [hongxi.org](http://hongxi.org)** | 造轮子的意义从来不在轮子本身，而在于你被迫把每一层都跑到见底的那一会儿。
