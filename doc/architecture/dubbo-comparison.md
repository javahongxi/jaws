# Jaws 与 Dubbo 全方位能力对比

本文档从核心 RPC、服务注册与发现、流量治理、可观测性、协议支持、工程化生态、编解码性能、安全等八个维度，对 Jaws 与 Dubbo 进行系统性对比。

## 一、核心 RPC 能力

| 能力维度       | Jaws                                               | Dubbo                                                      | 差距评估   |
|----------------|----------------------------------------------------|------------------------------------------------------------|------------|
| **自定义协议** | 16 字节头，零拷贝编解码，flag 嵌入 serializationId | 16 字节头，零拷贝编解码，flag 嵌入 serializationId         | **持平**   |
| **序列化**     | fastjson2 / hessian2 / protostuff（3 种）          | hessian2 / protobuf / fastjson2 / kryo / fst 等（10+ 种）  | 中等差距   |
| **同步调用**   | 支持                                               | 支持                                                       | **持平**   |
| **异步调用**   | `CompletableFuture` 返回值，Provider 端原生异步    | `CompletableFuture` + `Async` 后缀接口 + `RpcContext` 异步 | **持平**   |
| **泛化调用**   | `GenericService.$invoke()`                         | `GenericService.$invoke()`                                 | **持平**   |
| **Injvm 协议** | 支持 JVM 内直调                                    | 支持                                                       | **持平**   |
| **单向调用**   | 不支持                                             | flag 中有 TWOWAY 位，支持 oneway                           | **有差距** |
| **流式调用**   | HTTP/2 三种流式；wire 三种流式（gRPC 线格式互通）  | 支持 client/server/bidirectional 三种流式模式              | **持平**   |

## 二、服务注册与发现

| 能力维度                     | Jaws                                                                                 | Dubbo                                    | 差距评估   |
|------------------------------|--------------------------------------------------------------------------------------|------------------------------------------|------------|
| **ZooKeeper**                | 支持（Curator）                                                                      | 支持                                     | **持平**   |
| **Nacos**                    | 支持                                                                                 | 支持                                     | **持平**   |
| **Redis**                    | 不支持                                                                               | 支持                                     | 中等差距   |
| **Consul**                   | 不支持                                                                               | 支持                                     | 中等差距   |
| **Kubernetes**               | 不支持                                                                               | 支持（Native K8s Service）               | 中等差距   |
| **多注册中心**               | 支持同时注册/发现到多个中心                                                          | 支持                                     | **持平**   |
| **per-service 指定注册中心** | 不支持（全局统一）                                                                   | 支持（`@DubboService(registryIds=...)`） | **有差距** |
| **服务分组/版本**            | group + version                                                                      | group + version                          | **持平**   |
| **元数据服务**               | instance 模式内置 MetadataService（local 元数据拉取）；无 MetadataReport 抽象        | 独立的 MetadataReport 抽象               | 中等差距   |
| **应用级服务发现**           | 最小切片已支持（registerMode=instance，local 元数据模式；remote/双注册等边界见专文） | 支持应用级 + 接口级双模型                | 中等差距   |

### 多注册中心实现细节

Jaws 已具备多注册中心能力：

- **Provider 端**：`ServiceConfig.register()` 遍历所有 `registryUrls` 逐个注册
- **Consumer 端**：`RegistryDirectory` 用 `registryReferences` 按注册中心分组管理，独立订阅、独立通知，最终合并统一 reference 列表
- **配置方式**：通过 `InterfaceConfig.setRegistries(List<RegistryConfig>)` 配置多个注册中心

核心差距在于：注册中心列表是全局的，所有服务共享同一组注册中心，不支持 per-service 指定注册中心。

### 应用级服务发现与元数据存储

Jaws 是接口级注册：每个接口向注册中心注册一条全量 URL（含全部方法参数），实例信息与元数据混在一起。Dubbo 3 的应用级发现把两者分开存储，以 Nacos 为例走的是两条完全不同的通道（源码核实于 Dubbo 3.3 `dubbo-metadata-report-nacos` / `dubbo-registry-api`）：

| 数据                                                  | Nacos 通道                                     | 存储形态                 | 生命周期              |
|-------------------------------------------------------|------------------------------------------------|--------------------------|-----------------------|
| 实例信息（ip/port + revision 等少量 metadata）        | naming 临时实例（Distro AP）                   | 内存                     | 随连接/心跳，掉线即删 |
| 应用元数据 MetadataInfo（接口列表、方法参数等重数据） | config 配置项（dataId=应用名，group=revision） | DB 持久化（config_info） | 显式删除才消失        |
| 接口→应用名映射                                       | config 配置项（group=mapping，CAS 写入）       | DB 持久化                | 同上                  |

源码要点：

- **元数据走配置中心而非注册中心**：`NacosMetadataReport` 全程只持有 `ConfigService`（`NacosFactory.createConfigService`），`publishAppMetadata` → `publishConfig(应用名, revision, MetadataInfo JSON)`。revision 是内容哈希，同服务列表的实例算出同一 revision、共享同一条配置——这是应用级发现瘦身的核心：重数据按 revision 内容寻址去重，naming 里每个实例只剩轻量指针
- **实例侧是临时实例**：`NacosServiceDiscovery.register` → `NamingService.registerInstance`，整个 `dubbo-registry-nacos` 模块无任何 `setEphemeral`，即 nacos-client 默认 `ephemeral=true`
- **实例全部下线不会自动删元数据**：`AbstractServiceDiscovery.unregister()` 中 `unReportMetadata` 调用被注释掉（fixme：同一 revision 可能被其他实例共享，无引用计数无法判断是否最后一个实例）；全仓 grep 确认 `unReportMetadata` / `unPublishAppMetadata` 在 main 代码中无存活调用方，Nacos 配置中心也无 TTL、与 naming 生命周期不联动。连优雅停机都不删，掉线更不删
- **后果与取舍**：残留正确性无害（consumer 只按在线实例携带的 revision 取数），但每次服务变更产生新 revision、旧配置永不清理，长期运行积累孤儿元数据需运维侧清理；ZooKeeper 腿同理，是"共享 revision 无引用计数"模型决定的，非 Nacos 特有
- **口径限定**：以上是 `metadata-type=remote`（元数据中心）路径；Dubbo 默认 `local` 模式的元数据存 provider 进程内 `MetadataService`（内存），consumer 按 revision 通过 RPC 拉取，不落 Nacos

local 模式的拉取链路（源码核实于 `dubbo-registry-api`）：

- **触发时机在地址刷新路径而非调用路径**：注册中心实例变更通知 → `ServiceInstancesChangedListener.doOnEvent` 把应用全部实例按 revision 分组，每个 revision 组走一次三级短路：① 复用组内实例已挂的 MetadataInfo（零 RPC）→ ② 查 `MetaCacheManager` 缓存 → ③ 真 RPC；拉取成功后回填组内所有实例，后续通知直接在①短路
- **RPC 形态**：从 revision 组随机挑一个实例（避免热点），用实例 metadata 的 endpoints 构建一次性 MetadataService 代理（复用 provider 业务端口，优先 V2 protobuf stub），调 `getMetadataInfo(revision)` 后立即 destroy；provider 侧 `MetadataServiceDelegation` 纯内存 revision→MetadataInfo 查找；外层最多重试 3 次、间隔 1s
- **缓存与去重**：`MetaCacheManager` 为 LRU 默认 100 条 + 本地文件 `.metadata.<registry>`（启动加载、每 60 分钟落盘），put 时重算内容 revision 与 key 比对（内容寻址自校验）；去重粒度即 revision，同 revision 的 N 个实例只拉一次，同应用多接口订阅共享同一 listener
- **失败兜底**：全部 revision 拉空则本次通知作废（不刷地址），每 10s 重试；部分失败先通知成功部分再挂重试任务

对 Jaws 的启示：差距的本质不是"多一个元数据中心"，而是"naming 轻量指针 + config 内容寻址"的存储模型分层；Jaws 若引入应用级发现，Harbor 的 config 面（Raft 持久化）可天然承担元数据中心角色，但同样要面对 revision 清理问题。Jaws 已按 local 模式落地最小切片（`registerMode=instance` + provider 内存元数据 + config 映射，consumer 无开关自动路由），存储模型、拉取链路、逐项对照与边界清单详见[应用级服务发现](../registry/app-level-discovery.md)。

## 三、流量治理

| 能力维度              | Jaws                                                                              | Dubbo                                                        | 差距评估   |
|-----------------------|-----------------------------------------------------------------------------------|--------------------------------------------------------------|------------|
| **负载均衡**          | random / roundRobin / leastActive / leastLoad / adaptive / consistentHash（6 种） | 同左（p2c 等）                                               | **持平**   |
| **高可用容错**        | failover / failfast / failsafe（3 种）                                            | failover / failfast / failback / forking / available（5 种） | 小幅差距   |
| **路由链**            | Router SPI + TagRouter + DynamicConfigRouter（IP/Group/Tag 规则）                 | Router SPI + 条件路由 / 标签路由 / 脚本路由                  | 小幅差距   |
| **动态配置**          | 全局/服务级/方法级三层热更新                                                      | 同左 + 更丰富的配置中心集成                                  | **持平**   |
| **标签路由/灰度发布** | TagRouter + provider tag + consumer attachment                                    | TagRouter + 条件路由                                         | **持平**   |
| **权重调节**          | 动态路由权重                                                                      | 动态权重 + 标签路由                                          | **持平**   |
| **限流/熔断/降级**    | 已支持：`jaws-extensions` 内置 Sentinel 四规则（详见下）                          | 内置 TPS 限流 + Sentinel 适配层（同一套规则引擎）            | **持平**   |
| **规则下发**          | 走框架自己的 `DynamicConfiguration`，零 datasource                                | 适配层不含规则加载，需自备 Sentinel datasource               | **持平**   |
| **治理可观测**        | 规则数 / 拒绝数 / 熔断状态三个 meter                                              | 靠 Sentinel 控制台与 transport 上报                          | **持平**   |
| **按调用方治理**      | 已支持：origin 取调用方自报的 application，黑白名单与来源限流可用                 | origin = 调用方应用名，黑白名单与来源限流可用                | **持平**   |
| **治理运维面**        | 不支持：只引 sentinel-core 单 jar                                                 | 复用 Sentinel 完整生态（控制台、集群流控、热点参数）         | 中等差距   |

### Sentinel 流量治理实现

Jaws 把 Sentinel 当**规则引擎**而不是**生态**来集成：只引 `sentinel-core`（1.8.10，实测无 compile/runtime 传递依赖，单 jar 约 330KB），拦截与规则加载自建。

- **两层 Filter**：SPI 文件里列的是 `SentinelFilter`，类中不出现任何 Sentinel 类型——jaws 的 `ExtensionLoader` 会强制初始化列表中每个类，一个带 Sentinel 类型的类会让没引 sentinel-core 的使用者直接启动失败；探测到 `SphU` 在 classpath 才委托 `SentinelGuard`，探测失败只 WARN 一次并永久直通（Dubbo 的 adapter 本身就是独立 jar，没引就不存在这一层）
- **异步 entry**：`SphU.asyncEntry` 而非同步 entry，exit 落在完成调用的那个线程上，业务异常先 `Tracer.traceEntry` 再 exit——这是异常比例/异常数熔断能统计到东西的前提，也是治理与全链路异步共存的必要条件（Dubbo 同步 Filter 链不存在这个约束）
- **资源名** `接口全限定名:方法名`；adapter 用的是 `接口:方法(参数类型,...)`，所以 Dubbo 侧能对重载方法分别限流，Jaws 侧重载共用一个资源；规则里的 `regex` 字段可用资源名正则匹配
- **按调用方治理**：provider 侧建 entry 之前 `ContextUtil.enter("jaws", origin)`，origin 读请求 attachment 里的 `application`——消费端 `ReferenceInvoker` 本来就把自家应用名写在每个请求上（与标签路由同一条通道），协议零改动；context 名固定为一个而非按资源命名，因为 `contextNameNodeMap` 有 `MAX_CONTEXT_NAME_SIZE` 上限，超出后新 context 里**完全不做规则检查**；entry 建好立刻 `ContextUtil.exit()`（asyncEntry 已把自己从线程 context 上摘下来，统计挂在 entry 上）。consumer 侧不开 context，与 adapter 一致：origin 只在链路入口生效，`limitApp` 类规则在出向不命中
- **规则下发**：一份 JSON 同时描述 flow / degrade / system / authority 四类，key 为 `jaws.sentinel.rules`（全局）与 `jaws.sentinel.rules.<接口名>`（服务级），每次变更把作用域并集整体重推，空串即清空；`clusterMode: true` 的规则会被忽略并 WARN（未引 sentinel-cluster）
- **拒绝语义**：抛 `SERVICE_GOVERNANCE_REJECT`（40005），`FailoverCluster` 与 wire 传输层都识别它、不花重试；wire 侧映射为 `RESOURCE_EXHAUSTED`
- **零规则零开销**：没有规则加载时直接旁路，Sentinel 引擎不被初始化
- **指标**：`jaws.rpc.governance.rules`（各类型规则数 gauge）、`.refused`（按规则类型打 tag 的拒绝 counter）、`.circuit-open`（熔断状态 gauge，由引擎的状态变更回调驱动），见 [observability](../governance/observability.md)

**两处要留意**（上表的"持平"说的是机制对齐，不是覆盖面一致）：

1. **origin 是调用方自报的**——`application` 由消费端写下、经 codec 原样传递，provider 只是读回来；没配 `application` 的消费端（取默认值 `jaws`）、手造请求与 gRPC 直连客户端都不带身份，而 `AuthorityRuleChecker` 对空 origin 直接放行，`limitApp` 非 `default` 的 flow/degrade 也选不到节点。它回答的是"谁在调"，不是"能不能调"——鉴权仍归 `TokenAuthFilter`，别把安全边界压在这一个 attachment 上
2. **无运维面**——没有控制台、没有集群流控（token server）、没有热点参数限流；规则只能从配置中心下发，实时数据只能靠上面三个 meter

### 标签路由实现

Jaws 已实现标签路由能力：

- **Provider 端**：`@JawsService(tag = "gray")` 或配置 `jaws.service.tag=gray`，tag 写入 URL 参数注册到注册中心
- **Consumer 端**：`RpcContext.getContext().setRpcAttachment("tag", "gray")` 指定目标标签
- **TagRouter**：从 `request.getAttachment("tag")` 取标签，过滤出匹配的 providers；无匹配时 fallback 到全部候选
- **DynamicConfigRouter**：支持 `tag=gray` 规则维度，可从配置中心动态下发路由规则

## 四、可观测性

| 能力维度       | Jaws                             | Dubbo                                        | 差距评估 |
|----------------|----------------------------------|----------------------------------------------|----------|
| **Metrics**    | Micrometer 指标采集              | Micrometer + Prometheus / 自定义             | **持平** |
| **Tracing**    | OpenTelemetry + W3C TraceContext | OpenTelemetry + Zipkin / Jaeger / SkyWalking | **持平** |
| **Access Log** | AccessLogFilter                  | 同                                           | **持平** |
| **日志关联**   | traceId/spanId 注入 MDC          | 同                                           | **持平** |

## 五、协议与多协议支持

| 能力维度           | Jaws                                                                                                        | Dubbo                                                        | 差距评估        |
|--------------------|-------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------|-----------------|
| **自有协议**       | jaws（二进制）                                                                                              | dubbo（二进制）                                              | **持平**        |
| **传输层**         | Netty（默认）/ HTTP/2（可选，基于 Netty 自研，支持三种流式）                                                | Netty                                                        | **Jaws 更灵活** |
| **应用层协议**     | jaws（二进制）/ wire（gRPC 线格式，protobuf 序列化，三种流式互通）                                          | dubbo（二进制）/ Triple（兼容 gRPC，IDL + 流式）             | **持平**        |
| **REST/HTTP**      | 注解驱动 REST 路由（Spring Web + JAX-RS 双注解兼容）                                                        | 原生 rest 协议（JAX-RS）/ Triple REST（Spring MVC + JAX-RS） | **基本持平**    |
| **Injvm**          | 支持                                                                                                        | 支持                                                         | **持平**        |
| **多协议同时暴露** | 支持同一端口自适应 jaws / HTTP/2 / HTTP/1.1 / TLS（ALPN）四种协议（AdaptiveServer）                         | 支持同一端口多协议自动路由（Port Unification Server）        | **持平**        |
| **MCP 桥接**       | 支持（内置 core，接口方法自动注册为工具，Stateless Streamable HTTP，详见 [MCP 支持](../governance/mcp.md)） | 支持（Dubbo MCP Server）                                     | **基本持平**    |

### REST 协议架构差异

Jaws 在 HTTP/1.1 传输层之上构建了注解驱动的 REST 路由映射层，同时兼容 Spring Web（`@RequestMapping`/`@GetMapping`/`@PathVariable` 等）和 JAX-RS（`@Path`/`@GET`/`@PathParam` 等）两套注解体系，通过反射探测注解类实现零编译期依赖。`POST /invoke` 泛化调用作为兜底保留。

Dubbo 3.3 将 REST 重新定位为 Triple 协议之上的访问层（Triple REST），不再是独立协议，同时兼容 Spring MVC 和 JAX-RS 注解。Dubbo 早期的 REST 是独立 `rest://` 协议，底层嵌入 Servlet 容器。

| 维度     | Dubbo Triple REST                              | Jaws REST 路由映射                                                          |
|----------|------------------------------------------------|-----------------------------------------------------------------------------|
| 定位     | Triple 协议上的 REST 访问层                    | HTTP/1.1 传输层上的注解驱动路由映射层                                       |
| 注解     | Spring MVC + JAX-RS                            | Spring Web + JAX-RS（双体系，零编译期依赖）                                 |
| 参数绑定 | `@PathVariable`/`@RequestParam`/`@RequestBody` | `@PathVariable`/`@RequestParam`/`@RequestBody` + `@PathParam`/`@QueryParam` |
| 泛化调用 | 支持                                           | `POST /invoke` 泛化调用兜底                                                 |
| 部署模型 | 复用 Triple 端口                               | 复用 Netty HTTP/1.1 端口（AdaptiveServer 多协议自适应）                     |
| 灵活性   | 完全自定义 URL/Method/参数位置                 | 完全自定义 URL/Method/参数位置                                              |

## 六、工程化与生态

| 能力维度                | Jaws                                                             | Dubbo                                          | 差距评估     |
|-------------------------|------------------------------------------------------------------|------------------------------------------------|--------------|
| **Spring Boot Starter** | `@EnableJaws` + `@JawsService` / `@JawsReference`                | `@DubboService` / `@DubboReference` + 自动配置 | **持平**     |
| **SPI 扩展**            | 9 个 SPI 扩展点                                                  | 100+ 个 SPI 扩展点                             | **差距大**   |
| **Filter 链**           | 2 个内置（AccessLog + TokenAuth）+ 2 个扩展（Metrics + Tracing） | 20+ 个内置 Filter                              | **差距较大** |
| **代码生成**            | 支持 protobuf IDL（wire 模块，.proto 定义服务接口）              | 支持 IDL 代码生成（protobuf/thrift）           | 小幅差距     |
| **Admin 控制台**        | 不支持                                                           | Dubbo Admin（服务治理、测试、监控）            | **差距大**   |
| **文档与社区**          | 个人项目                                                         | 庞大社区 + Apache 顶级项目                     | **差距极大** |

## 七、编解码与性能

| 能力维度       | Jaws                                                        | Dubbo | 差距评估 |
|----------------|-------------------------------------------------------------|-------|----------|
| **编码效率**   | 预留 header + body 直写 ByteBuf + 回填，0 次额外分配        | 同    | **持平** |
| **解码效率**   | retainedSlice + ByteBufInputStream 零拷贝                   | 同    | **持平** |
| **流式序列化** | ObjectOutput/ObjectInput 流式 API                           | 同    | **持平** |
| **心跳**       | 双向心跳，flag event 位标记                                 | 同    | **持平** |
| **OOM 保护**   | NettyDecoder maxContentLength + 线程池拒绝                  | 同    | **持平** |
| **连接预热**   | warmup 线性加权                                             | 同    | **持平** |
| **优雅停机**   | 四阶段（unregister → stopAccept → drainInflight → destroy） | 同    | **持平** |

## 八、安全

| 能力维度       | Jaws                                                                                                                                                                      | Dubbo                                | 差距评估 |
|----------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------|----------|
| **Token 鉴权** | TokenAuthFilter                                                                                                                                                           | 同                                   | **持平** |
| **TLS / mTLS** | 服务端 TLS + mTLS：cert+key→TLS、trustCert→ClientAuth.REQUIRE，覆盖 HTTP/2 / wire / adaptive（ALPN→h2 或 http/1.1）；**jaws 二进制协议（`dubbo://` 的对应物）刻意不做原生 TLS——加密场景由 wire/HTTP/2 传输承载，二进制协议专注可信内网的高频明文链路** | 原生 SSL/TLS，覆盖主 `dubbo://` 协议 | **有意取舍** |
| **RBAC/权限**  | 不支持                                                                                                                                                                    | 支持                                 | 中等差距 |

## 九、差距最大的 Top 5 领域

1. **序列化协议丰富度** — Jaws 3 种（fastjson2/hessian2/protostuff），Dubbo 10+ 种（含 protobuf、kryo 等更多高性能选项）
2. **流量治理运维面** — 限流/熔断/降级机制与按调用方维度均已对齐（`jaws-extensions` 内置 Sentinel 四规则 + 治理指标 + origin 走请求自带的 application 身份），但缺可视化规则编辑与实时监控的控制台、缺集群流控（token server）与热点参数限流（见第三节）
3. **应用级服务发现** — 已落地 local 元数据模式最小切片，但缺 remote 元数据中心、双注册迁移、mapping CAS/热更新与文件缓存，大规模场景下与 Dubbo 完整双模型仍有差距（详见[应用级服务发现](../registry/app-level-discovery.md)）
4. **生态与运维工具** — 缺少 Admin 控制台、缺少 IDL 代码生成、SPI 扩展点数量有限
5. **单向调用** — 协议 header 中无 ONEWAY 标志位，不支持纯单向调用（Dubbo 支持）

## 十、Jaws 的差异化点

- **gRPC 线格式兼容** — `jaws-wire` 模块实现标准 gRPC 线格式（5 字节长度前缀帧 + trailers 状态码），通过 WireProtocol 完整支持注册中心/负载均衡/Filter 链，兼容 grpcurl 等标准 gRPC 工具，无 grpc-java 依赖
- **HTTP/2 传输轻量可插拔（设计取舍）** — 通过 `TransportFactory` SPI 零侵入接入基于 Netty `Http2FrameCodec` + `Http2MultiplexHandler` 自研的 HTTP/2 传输，无 grpc-java/protobuf 依赖，复用 Jaws 序列化体系，支持 Server/Client/Bidirectional 三种流式，可获得多路复用、流控、网关穿透与 Service Mesh 友好能力
- **Adaptive 单端口多协议（设计亮点）** — AdaptiveServer 通过首字节检测自动路由到 Jaws 二进制 / HTTP/2 / HTTP/1.1 / TLS 四种 pipeline（TLS 经 ALPN 落到 h2 或 http/1.1，配 trustCert 即 mTLS），HTTP/1.1 上叠加注解驱动 REST 路由（Spring Web + JAX-RS），单端口即可服务所有客户端，与 Dubbo Port Unification Server 能力对等
- **编解码设计简洁性** — JawsCodec 分层清晰，Dubbo 的继承体系更复杂
- **独立 version 字段** — header 层即可做版本校验，Dubbo 需解析 body

## 总结

Jaws 在**核心 RPC 链路**（协议、编解码、零拷贝、心跳、优雅停机、异步调用）上已与 Dubbo **基本持平**，在**标签路由/灰度发布**、**多注册中心**、**HTTP/2 传输（含三种流式）**、**Adaptive 单端口多协议**、**gRPC 线格式兼容（含三种流式互通）**、**注解驱动 REST 路由（Spring Web + JAX-RS 双体系）**能力上已补齐。通过 `jaws-wire` 模块支持标准 gRPC 线格式与 protobuf 序列化，兼容 grpcurl 等标准工具，且无 grpc-java 依赖。**流量治理不再是缺口**：`jaws-extensions` 把 Sentinel 四规则内置到 Filter 链，规则走自家配置中心热更新，拒绝不花重试，并配了治理指标，比 Dubbo 的适配层少一层依赖；剩余差距在**运维面**（控制台、集群流控、热点参数）。但在**生态广度**（序列化种类、注册中心种类、运维工具）上差距仍大。这些差距本质上是 Dubbo 多年社区积累的结果。
