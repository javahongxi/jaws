# Jaws Framework 🦈

![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)
[![Java](https://img.shields.io/badge/Java-17+-orange.svg)](https://adoptium.net/zh-CN/temurin/releases)
![CI](https://github.com/javahongxi/jaws/actions/workflows/ci.yml/badge.svg)
[![Maven Central](https://img.shields.io/maven-central/v/org.hongxi/jaws-core.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/org.hongxi/jaws-core)

> 取名自《大白鲨》(*Jaws*)——**J**ava **A**sync **W**ire **S**ervice：Java 生态、异步调用、线级协议、服务治理，四个词正是一个 RPC 框架的四层解剖。

Jaws 是一个**核心 3 万余行、可以从头读到尾**的轻量级 RPC 框架。它用约 Dubbo 核心骨架 1/7 的代码量，完整实现了一个工业级 RPC 的核心机制，支持 Netty TCP 与 HTTP/2 多传输、gRPC 线格式对等互通、三种流式调用、应用级服务发现、自适应负载均衡与高可用容错，实测约 14 万 QPS；另自带兼容 nacos-client 的轻量级注册与配置中心 Harbor，无需外部依赖即可跑通全链路。目标是成为 **RPC 骨架的标杆**——读完 Jaws 源码，再去读 Dubbo 会快很多。

## 模块

RPC 核心由 **jaws-core → jaws-wire** 两个模块构成；**jaws-harbor** 与 **jaws-store** 是基于核心链的配套验证件：

| 定位       | 模块          | 职责                                                                                                                                                                    |
|------------|---------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| RPC 核心   | `jaws-core`   | RPC 骨架七层（传输 → 协议 → 过滤链 → 集群 → 服务发现 → 代理 → 配置）与 SPI 扩展机制；jaws 协议支持 Netty TCP 与 HTTP/2 传输，亦支持 HTTP/1.1 REST 与单端口自适应        |
| RPC 核心   | `jaws-wire`   | 基于 core 的基础设施，零 grpc-java 依赖手写 gRPC 线格式，与原生 gRPC 双向互通，支持一元及三种流式调用                                                                   |
| 配套验证件 | `jaws-harbor` | 基于 wire 实现兼容 nacos-client 的轻量级注册中心与配置中心：临时实例走 Distro AP，持久实例与配置走自研 Raft CP；以真实 nacos-client 负载验证 wire 协议兼容性            |
| 配套验证件 | `jaws-store`  | RocketMQ 风格存储引擎实践模块，以长轮询、高并发异步发送等 MQ 负载对 jaws 协议做高吞吐和全链路异步实战验证                                                               |

关于四模块“一核三翼”的解读见项目根目录下的 jaws.jpg。

## 特性

- **双协议支持** — 提供两种协议：以 Java 接口即契约的 jaws 协议，和以 IDL 为契约、对等 gRPC 的 wire 协议
- **多传输支持** — jaws 协议支持 Netty TCP 与 HTTP/2 两种传输，HTTP/2 另支持三种流式调用
- **兼容 gRPC** — wire 协议支持与 gRPC 双向互通、零 grpc-java 依赖，支持一元及三种流式调用
- **自适应传输** — TCP、HTTP/2、HTTP/1.1 可单端口共存，按首字节自动识别并装配对应协议栈，探测后零常驻开销
- **REST 支持** — 服务以 HTTP/1.1 对外暴露 REST 接口，注解驱动路由兼容 Spring Web 与 JAX-RS，泛化调用兜底
- **MCP 支持** — 服务方法自动注册为 MCP 工具，经 Stateless Streamable HTTP（POST /mcp）供 AI Agent 调用
- **异步调用** — 返回 CompletableFuture 即异步，Provider 端原生异步，全链路零阻塞
- **SPI 扩展机制** — 微内核架构，协议/传输/序列化/集群/负载均衡/过滤器/注册中心等 9 大扩展点皆可插拔
- **多种序列化** — 内置 fastjson2、hessian2、protostuff，消费端指定序列化方式，协议头携带序列化标识
- **连接心跳** — 定期互发心跳保持连接存活，防止长时间空闲的连接被中间设备断开
- **服务注册与发现** — ZooKeeper / Nacos 注册中心，支持长连接会话保活与掉线重连后自动重建登记
- **应用级服务发现** — registerMode=instance 按应用注册实例，元数据留内存按需拉取，引用经映射自动路由
- **多种负载均衡** — random、roundRobin、leastActive、leastLoad、adaptive、consistentHash
- **高可用容错** — failover（失败重试）、failfast（快速失败）、failsafe（故障安全）
- **路由链 / Router** — 可扩展的调用时路由过滤链，内置标签路由（灰度发布）与动态配置路由
- **连接预热 / Warm-up** — 新启动的 Provider 权重随时间线性增长，避免冷启动被打爆
- **优雅停机** — 四阶段停机（注销注册中心 → 停止接收 → 等待在途请求 → 关闭连接），零损伤发布
- **动态配置** — 支持全局/服务级/方法级三层热更新（超时、重试、路由规则、Filter 开关等）
- **泛化调用** — 无需依赖接口 JAR 包即可发起 RPC 调用，适用于网关、测试平台等场景
- **服务鉴权** — Provider 配置 token 后 Consumer 自动从注册中心获取并携带，防止未授权调用
- **可观测性** — Micrometer 指标 + OpenTelemetry 链路追踪 + Sentinel 治理，traceId 自动注入日志

## 快速开始

### 环境要求

- Java 17+
- Maven 3.8+（或使用内置 `./mvnw`）
- ZooKeeper 3.9+（ZooKeeper 注册中心模式需要）
- Nacos 3.x（Nacos 注册中心模式需要）

> 运行示例可使用内置轻量级注册中心 Harbor（无需外部依赖，兼容 nacos-client），示例见下文

### 编译

```bash
./mvnw install -DskipTests
# 或
./run-sample.sh build
```

### 运行示例

项目提供 `run-sample.sh` 脚本统一管理示例：

```bash
# 一键运行（启动 provider → 运行 consumer → 停止 provider）
./run-sample.sh netty              # Netty 直连（无需注册中心）
./run-sample.sh http2              # HTTP/2 直连（含 Server Streaming，无需注册中心）
./run-sample.sh wire               # Wire gRPC 线格式直连（无需注册中心，兼容 grpcurl）
./run-sample.sh interop            # Wire gRPC 互操作验证（grpc-java ↔ jaws-wire 双向兼容）
./run-sample.sh run                # ZooKeeper 注册中心（需要 ZK 在 127.0.0.1:2181）
./run-sample.sh nacos              # Nacos 注册中心（需要 Nacos 在 127.0.0.1:8848）
./run-sample.sh adaptive           # Adaptive 自适应协议直连（单端口多协议，无需注册中心）

# 分步运行
./run-sample.sh provider           # 前台启动 provider（需要 ZK 在 127.0.0.1:2181 运行）
./run-sample.sh provider 10001     # 指定端口
./run-sample.sh provider-bg        # 后台启动
./run-sample.sh provider-bg -1     # 后台启动，自动分配端口
./run-sample.sh consumer           # 运行 consumer（需要先启动 provider）
./run-sample.sh stop               # 停止所有后台 provider 并清理

# 使用内置轻量级注册中心（jaws-harbor）
./run-sample.sh harbor-standalone  # 启动内置轻量级注册中心（单机模式）
./run-sample.sh harbor-cluster     # 启动内置轻量级注册中心（集群模式）
./run-sample.sh harbor             # 运行示例（sample-harbor-provider/consumer，使用原生 client）
./run-sample.sh harborx            # 运行示例（sample-harborx-provider/consumer，使用 nacos-client）
./run-sample.sh raft               # 运行持久实例示例（sample-raft-provider/consumer，注册走 Raft CP，kill 后不丢）
./run-sample.sh raftx              # 运行持久实例示例（sample-raftx-provider/consumer，使用 nacos-client 注册与订阅）
./run-sample.sh stop               # 停止注册中心

# 应用级服务发现（local 元数据模式）
./run-sample.sh app                # 运行示例（sample-app-provider/consumer，registerMode=instance，需要 Nacos 在 127.0.0.1:8848）
./run-sample.sh app2               # 运行示例（sample-app2-provider/consumer，registry 用 harbor，需要先启动 harbor-standalone）
./run-sample.sh app3               # 运行示例（sample-app3-provider/consumer，registry 用 zookeeper，需要 ZK 在 127.0.0.1:2181）

# 存储引擎示例（jaws-store，RocketMQ 风格，内置无需外部依赖）
./run-sample.sh store              # 一键演示：broker → consumer（长轮询挂起）→ producer（发送唤醒），直连，默认端口 10911
./run-sample.sh store-cluster      # 多 master 分片：harbor 注册中心 + 双 broker + 同样的 consumer 先于 producer 时序
./run-sample.sh store-rebalance    # 同一集群、同一 group 跑两个消费者：队列切开分食 → SIGTERM 缩容交接 → 不重不漏
COUNT=5000 MODE=async ./run-sample.sh store          # 两种模式都支持 COUNT / MODE（sync|async|oneway，详见 doc/store/store.md）
COUNT=5000 MODE=async ./run-sample.sh store-cluster  # 5000 条异步发送，经注册中心负载均衡到两个 broker
CONSUMERS=3 QUEUES=6 ./run-sample.sh store-cluster   # 消费者实例数与队列数可自己指定（store-rebalance 即 CONSUMERS=2）

# Kafka 示例（官方 kafka-clients 4.4.0，需本地已启动 Kafka，默认 127.0.0.1:9092）
./run-sample.sh kafka              # 一键演示：发 5000 条 → 新消费组 earliest 全量消费回来
./run-sample.sh kafka-producer     # 仅生产者（COUNT / MODE=sync|async|oneway / ACKS / COMPRESSION 可调）
./run-sample.sh kafka-consumer     # 仅消费者（GROUP / EXPECTED / MAX_WAIT 可调）
./run-sample.sh kafka-share        # Share Group (KIP-932)：3 个共享消费者并行消费同一分区，逐条 ACCEPT/RELEASE/REJECT
./run-sample.sh kafka-tx           # 事务消息：read_committed 只见提交批，read_uncommitted 重放能看到回滚批
PARTITIONS=12 PRODUCERS=8 CONSUMERS=8 DURATION=30 COMPRESSION=lz4 ./run-sample.sh bench-kafka  # 生产+消费闭环压测

# 性能测试（8 核实测约 14 万 QPS，详见 doc/performance/benchmark.md）
ROLE=provider THREADS=20 WARMUP=10 DURATION=40 ./run-sample.sh bench-jaws  # 启动服务端
ROLE=consumer THREADS=20 WARMUP=10 DURATION=40 ./run-sample.sh bench-jaws  # 启动消费端
```

## 代码示例

### 定义服务接口

```java
public interface DemoService {
    String hello(String name);
    User rename(User user, String newName);
    List<User> getUsers();
}
```

### Spring Boot 用法

引入 `jaws-spring-boot-starter` 和注册中心依赖后，通过注解即可完成服务发布与引用。更多用法请参考 `jaws-samples` 各示例模块。

**Maven 依赖：**

Jaws 已发布到 Maven 中央仓库，groupId 为 `org.hongxi`，当前正式版 `1.0.0`，下文的 `${jaws.version}` 即指该版本。

```xml
<properties>
    <jaws.version>1.0.0</jaws.version>
</properties>

<dependency>
    <groupId>org.hongxi</groupId>
    <artifactId>jaws-spring-boot-starter</artifactId>
    <version>${jaws.version}</version>
</dependency>
<!-- 注册中心：二选一 -->
<dependency>
    <groupId>org.hongxi</groupId>
    <artifactId>jaws-registry-nacos</artifactId>
    <version>${jaws.version}</version>
</dependency>
<!-- 或使用 ZooKeeper -->
<!--
<dependency>
    <groupId>org.hongxi</groupId>
    <artifactId>jaws-registry-zookeeper</artifactId>
    <version>${jaws.version}</version>
</dependency>
-->
```

**application.yml：**

```yaml
spring:
  application:
    name: sample-boot-provider

jaws:
  application:
    name: ${spring.application.name}
  protocol:
    name: jaws
    port: 10000
    serialization: fastjson2
  registry:
    address: nacos://127.0.0.1:8848
```

**发布服务（Provider）：**

```java
@EnableJaws
@SpringBootApplication
public class ProviderApplication {
    public static void main(String[] args) {
        SpringApplication.run(ProviderApplication.class, args);
    }
}

@JawsService
public class DemoServiceImpl implements DemoService {
    @Override
    public String hello(String name) {
        return "hello " + name;
    }
}
```

**引用服务（Consumer）：**

```java
@Component
public class MyRunner implements CommandLineRunner {

    @JawsReference
    private DemoService demoService;

    @Override
    public void run(String... args) {
        String result = demoService.hello("jaws");
        System.out.println("result: " + result);
    }
}
```

## 深入了解更多

| 主题                                                        | 说明                                                       |
|-------------------------------------------------------------|------------------------------------------------------------|
| [架构总览](doc/architecture/architecture.md)                | Maven 模块地图 + core 七层骨架 + 门面口径                  |
| [与 Dubbo 对比](doc/architecture/dubbo-comparison.md)       | 八个维度的系统性能力对比                                   |
| [全链路异步](doc/thread/async-full-chain.md)                | 一根 CompletableFuture 贯穿调用时序七段                    |
| [编解码设计](doc/transport/codec-comparison.md)             | Jaws 与 Dubbo 编解码架构对比分析                           |
| [Netty 解码器解读](doc/transport/jaws-decoder.md)           | 半包/粘包定帧机制与手写解码器的取舍                        |
| [HTTP/2 与裸 TCP 对比](doc/transport/http2-vs-tcp.md)       | 帧结构 / 关联机制 / HPACK / HTTP/1.1 明文                  |
| [HTTP/1.1 序列化解读](doc/transport/http1-serialization.md) | 应用层编码，协议层封帧                                     |
| [gRPC 线格式兼容](doc/transport/wire-grpc-compat.md)        | 零 grpc-java 实现，与 Go 对端双向实测                      |
| [Netty 性能解读](doc/transport/netty-performance.md)        | 传输层性能实践与踩坑                                       |
| [tomcat 线程模型](doc/thread/tomcat-thread-model.md)        | Poller/worker 线程归属 / 过载链条 / 虚拟线程               |
| [grpc-java 线程模型](doc/thread/grpc-java-thread-model.md)  | event loop + 池化任务，与 jaws 三种传输对照                |
| [线程池隔离设计](doc/thread/thread-pool-isolation.md)       | 接口级分池：身份窥探 + 派发选池（方案记录，未实施）        |
| [性能测试](doc/performance/benchmark.md)                    | Benchmark 环境变量与参数选择建议                           |
| [尾延迟归因](doc/performance/tail-latency.md)               | P99.9 毛刺的分层归因方法与 jaws 实测案例                   |
| [应用级服务发现](doc/registry/app-level-discovery.md)       | local 元数据模式最小切片：存储模型与 Dubbo 对照            |
| [注册中心对比](doc/registry/registry-comparison.md)         | Nacos 与 ZooKeeper 实现对比                                |
| [自研注册中心解读](doc/registry/harbor-vs-nacos.md)         | 内置注册中心与 Nacos 的详细设计对比                        |
| [Harbor Raft 解读](doc/registry/harbor-raft.md)             | 持久实例与配置中心的自研 Raft CP 设计解读                  |
| [Nacos Config 原理解读](doc/registry/nacos-config.md)       | 配置域从写 DB 到客户端收变更的设计剖析                     |
| [动态配置](doc/registry/dynamic-config.md)                  | 全局/服务级/方法级三层热更新                               |
| [泛化调用](doc/governance/generic-invocation.md)            | 无需接口 JAR 包即可发起 RPC 调用                           |
| [MCP 支持](doc/governance/mcp.md)                           | 服务方法自动注册为 AI 工具，Stateless Streamable HTTP      |
| [优雅停机](doc/governance/graceful-shutdown.md)             | 四阶段零损伤发布                                           |
| [服务鉴权](doc/governance/token-auth.md)                    | 基于 Token 的服务认证                                      |
| [连接预热](doc/governance/warm-up.md)                       | Provider 冷启动权重渐增                                    |
| [可观测性](doc/governance/observability.md)                 | Micrometer 指标 + OpenTelemetry 链路追踪 + Sentinel 治理   |
| [QoS 运维面](doc/governance/qos.md)                         | 独立运维 HTTP 端点：服务/线程池/日志级别运行期观测与上下线 |
| [jaws-store 存储引擎](doc/store/store.md)                   | RocketMQ 风格存储内核设计与 jaws 协议高吞吐验证            |
| [存储内核压测](doc/store/store-benchmark.md)                | 内核极限吞吐约 2.6–2.8M msg/s：方法与瓶颈归因              |
| [消费者 Rebalance](doc/store/store-rebalance.md)            | 客户端自主 rebalance 设计取舍与 RocketMQ 对照              |
| [Kafka 压测](doc/performance/kafka-benchmark.md)            | 官方 kafka-clients 4.4.0 打本地 Kafka 的吞吐读数           |


&copy; [hongxi.org](http://hongxi.org)
