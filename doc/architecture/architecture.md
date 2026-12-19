# Jaws 架构总览：模块地图与七层骨架

> 这是读 Jaws 源码的**第一站**：先讲清 12 个 Maven 模块各自负责什么、`jaws-core` 内部怎么分层、以及贯穿全框架的几条设计主张。每个专题再深入哪一层，文末有文档地图。**模块边界就是设计取舍留下的物理证据**——看懂了切分，就看懂了它为什么"约 Dubbo 核心骨架 1/7 代码量"。

## 1. 定位与门面口径

Jaws 是一个**核心 3 万余行、可以从头读到尾**的轻量级 RPC 框架，用约 Dubbo 核心骨架 1/7 的代码量，把工业级 RPC 的核心机制走了一遍（多协议传输、序列化、注册发现、六种负载均衡、容错、路由、gRPC 线格式对等、HTTP/2 三种流式、自适应传输、全链路异步、优雅停机、可观测性），实测约 14 万 QPS。目标是做 **RPC 骨架的标杆**：每层薄到能读完，读完再去啃 Dubbo 会快很多。

**门面数字口径**（钝表述、防过时，与"约 Dubbo 核心骨架 1/7 / 约 14 万 QPS"同一套算法）：

- "核心 3 万余行" = `jaws-core` + `jaws-wire` + `jaws-stream-api` + `jaws-registry-nacos`/`jaws-registry-zookeeper` 两个客户端（main Java 物理行，实测 ≈3.5 万）。
- **不计入**：`jaws-wire-proto`（protoc 生成码）、整个 `jaws-harbor`（配套验证件，服务端控制平面，手码与内嵌生成码一并剔除）、`jaws-store`（配套验证件）、`jaws-samples`、`jaws-spring-boot`、`jaws-extensions`。
- "约 Dubbo 核心骨架 1/7" 的分母 = Dubbo 3.3 同范围核心骨架 7 模块 `dubbo-common`/`-rpc`/`-remoting`/`-cluster`/`-config`/`-registry`/`-serialization`（main Java 物理行 ≈22 万，两边都含 registry 方对齐）；**不计** Dubbo 的 `dubbo-plugin`/`-metadata`/`-metrics`/`-compatible` 等非核心扩展（≈8 万，jaws 未实现也无对应）。故 ≈1/7，而非拿全仓凑的 1/10。

## 2. 模块地图

模块定位分两档：`jaws-core` + `jaws-wire` 构成 **RPC 核心**；`jaws-harbor` 与 `jaws-store` 是基于核心链的**配套验证件**（harbor 以真实 nacos-client 负载验证 wire 协议兼容性，store 以 MQ 负载验证 jaws 协议高吞吐）；其余为外围契约、适配与示例。按 `pom.xml` 的 `<modules>` 构建顺序，恰好是一条自底向上的依赖链：

```
jaws-stream-api → jaws-core → jaws-wire → jaws-wire-proto
     → jaws-registry-zookeeper / jaws-registry-nacos / jaws-registry-harbor
     → jaws-spring-boot → jaws-extensions → jaws-harbor → jaws-store → jaws-samples
```

| 模块                      | 手码规模     | 职责                                                                                                                                            | 层            |
|---------------------------|--------------|-------------------------------------------------------------------------------------------------------------------------------------------------|---------------|
| `jaws-stream-api`         | ~110 行      | 流式收发的中立契约（push-only）                                                                                                                 | 契约          |
| `jaws-core`               | ~22.4k       | RPC 骨架七层 + 扩展机制                                                                                                                         | 骨架          |
| `jaws-wire`               | ~10.9k       | 零 grpc-java 的 gRPC 线格式实现                                                                                                                 | 对外协议      |
| `jaws-wire-proto`         | 生成码       | protoc 生成物（health/reflection/rpc.Status）隔离                                                                                               | 对外协议      |
| `jaws-registry-zookeeper` | ~830         | Registry SPI 的 ZooKeeper 实现（Curator）+ `ZookeeperDynamicConfiguration` 配置 SPI                                                             | 注册发现/配置 |
| `jaws-registry-nacos`     | ~560         | Registry SPI 的 Nacos 薄封装 + `NacosDynamicConfiguration` 配置 SPI                                                                             | 注册发现/配置 |
| `jaws-registry-harbor`    | ~510         | Registry SPI 的 Harbor 客户端（对接 `jaws-harbor`）+ `HarborDynamicConfiguration` 配置 SPI，与 nacos/zk 腿同形（config 与 naming 各用各的连接） | 注册发现/配置 |
| `jaws-harbor`             | ~11.7k 手码  | 兼容 nacos-client 的轻量级注册中心与配置中心（服务端）：临时实例走 Distro AP，持久实例与配置走自研 Raft CP                                      | 注册发现/配置 |
| `jaws-store`              | ~6.2k        | RocketMQ 风格存储引擎实践模块，以长轮询、高并发异步发送等 MQ 负载对 jaws 协议做高吞吐实战验证                                                   | 配套验证      |
| `jaws-spring-boot`        | 聚合 + ~1.9k | 两个 starter：声明式接入 + 可观测装配                                                                                                           | 集成          |
| `jaws-extensions`         | ~3.2k        | 指标 / 链路追踪 / Sentinel 流量治理 Filter                                                                                                      | 集成          |
| `jaws-samples`            | 示例         | 一键实跑矩阵，含双向互操作与压测                                                                                                                | 验证          |

## 3. jaws-core 的七层骨架

`jaws-core` 的包目录本身就是分层图，从最底"收发字节"往上：

| 层       | 包                                                       | 干什么                                           | 关键类 / 深入文档                                                                                                                                                                                                                |
|----------|----------------------------------------------------------|--------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 传输     | `transport/{netty,http,http2,adaptive}`、`serialization` | 连接与字节收发、编解码；四种协议单端口自适应分诊 | `TransportResolver`、`ProtocolDetectionHandler`、`JawsCodec`；[wire-grpc-compat](../transport/wire-grpc-compat.md)、[netty-performance](../transport/netty-performance.md)、[codec-comparison](../transport/codec-comparison.md) |
| 协议     | `protocol`（`jaws` / Injvm）                             | export/refer 端点装配，绑定传输层 Server/Client  | `JawsProtocol`、`JawsExporter`、`JawsReference`                                                                                                                                                                                  |
| 过滤链   | `filter`                                                 | 调用拦截链，refer/export 时逐层包装              | `ProtocolFilterWrapper`、`FilterChainBuilder`；[observability](../governance/observability.md)、[token-auth](../governance/token-auth.md)                                                                                        |
| 集群     | `cluster/{directory,router,loadbalance,support}`         | 选址、路由链、6 种 LB、3 种容错、预热            | `AdaptiveLoadBalance`(P2C)、`RouterChain`；[warm-up](../governance/warm-up.md)                                                                                                                                                   |
| 服务发现 | `registry`                                               | Registry SPI                                     | `FailbackRegistry`；[registry-comparison](../registry/registry-comparison.md)、[harbor-vs-nacos](../registry/harbor-vs-nacos.md)                                                                                                 |
| 代理     | `proxy`                                                  | 把 `Cluster` 包成用户接口；泛化                  | `JdkProxyFactory`、`GenericInvocationHandler`；[generic-invocation](../governance/generic-invocation.md)                                                                                                                         |
| 配置     | `config`                                                 | 声明式编排、优雅停机                             | `ServiceConfig`、`ReferenceConfig`；[graceful-shutdown](../governance/graceful-shutdown.md)                                                                                                                                      |

贯穿各层的抽象在 `rpc` 包：`Protocol` / `Caller` / `Request` / `Response`——`Caller` 统一消费端与 provider 端的调用抽象（`Reference` / `Provider` 各为其一端实现，对标 Dubbo 的 `Invoker`）；上表的过滤链正是套在 `Caller` 上的装饰器（消费端在集群选址之后、真实发包之前，provider 端在 dispatch 之后、反射调业务之前）。全框架的异步是一根贯穿调用时序七段的 `CompletableFuture` 线（这七段是按一次调用的时序切片，与上表的七层静态分层非一一对应：传输层按请求/响应方向算两段，provider 侧业务执行独立成层），见 [async-full-chain](../thread/async-full-chain.md)。应用级服务发现由集群层提供兼容支持，集群层会自动识别是否开启了应用级服务发现。

## 4. 两种协议、三处"对外咬合"

Jaws 名字里的 "Jaws（咬合）" 有纵横两义：纵向是 core 仿 Dubbo 的分层管线（层间咬合），横向是**对外适配时自己单方面长成对方的齿形**——不是要求别人来接它。三处对外咬合：

- **wire ↔ gRPC**：`jaws-wire` 零 grpc-java 依赖实现 gRPC 线格式，与原生 gRPC、`grpcurl` 双向互通。→ [wire-grpc-compat](../transport/wire-grpc-compat.md)
- **harbor ↔ nacos-client**：`jaws-harbor` 服务端说 Nacos 2.x 的 naming gRPC 协议，真实 nacos-client 可直接把它当 Nacos 用。→ [harbor-vs-nacos](../registry/harbor-vs-nacos.md)
- **jaws 协议 ↔ Dubbo**：core 的分层、二进制头、优雅停机等对标 Dubbo，但用约 1/7 代码量复刻骨架。→ [dubbo-comparison](dubbo-comparison.md)

一条配套纪律：**`jaws-to-jaws` 自测全绿 ≠ 协议互通**（同源两端会互相掩盖命名体系问题），所以兼容性必须用第三方工具反向验证——`run-sample.sh interop`（grpc-java ↔ jaws-wire 双向）就是这条铁律的落地。

## 5. 四条贯穿全框架的设计主张

1. **抽象层包住多实现（ports/adapters）**：transport / serialization / registry / loadbalance 全做成可换实现的 SPI，稳定的是抽象与调用协议，可换的是底层框架。换 Netty↔HTTP/2、换 fastjson2↔hessian2，上层不动。
2. **用标准，而非重造**：扩展机制 `ExtensionLoader` 复用 JDK 的 `META-INF/services/` 目录约定（但加载器自己写），**没有 Dubbo 那套 `@Adaptive` + IoC/AOP**；异步直接用 JDK `CompletableFuture`；注册中心用 Curator；可观测用 Micrometer。自研的力气留给 gRPC 线格式这种真正需要自己啃的地方。
3. **异步是一等公民，不是 API**：`MessageHandler.handleAsync`、`Filter.filter` 返回 `CompletableFuture`、Provider `invoke` 统一 Future、IO 线程 `whenComplete` 零阻塞——任何一层退回同步，全链路就在那儿断。→ [async-full-chain](../thread/async-full-chain.md)
4. **可读性优先、边界诚实**：每层薄到能读完；连"push-only 流式是取舍、protoc 生成码 checked-in 是特色、harbor 成员纯静态是边界、jaws 二进制协议无原生 TLS 是有意的协议分工（加密场景走 wire/HTTP/2）"这些容易被当成缺陷的点，都写明理由或如实标注差距。

## 6. 文档地图

| 想深入                                            | 去这篇                                                                                                 |
|---------------------------------------------------|--------------------------------------------------------------------------------------------------------|
| 全链路异步（调用时序七段）                        | [async-full-chain.md](../thread/async-full-chain.md)                                                   |
| gRPC 线格式与互通                                 | [wire-grpc-compat.md](../transport/wire-grpc-compat.md)                                                |
| 编解码 / 协议头                                   | [codec-comparison.md](../transport/codec-comparison.md)                                                |
| 内置注册中心 ↔ Nacos                              | [harbor-vs-nacos.md](../registry/harbor-vs-nacos.md)                                                   |
| 与 Dubbo 全维度对比                               | [dubbo-comparison.md](dubbo-comparison.md)                                                             |
| 注册中心实现（ZK / Nacos）                        | [registry-comparison.md](../registry/registry-comparison.md)                                           |
| 动态配置 / 优雅停机 / 预热 / 鉴权 / 可观测 / 泛化 | 对应同名文档                                                                                           |
| 传输层性能 / 压测                                 | [netty-performance.md](../transport/netty-performance.md)、[benchmark.md](../performance/benchmark.md) |

> 源码：[github.com/javahongxi/jaws](https://github.com/javahongxi/jaws)（Apache-2.0，Java 17+）。
