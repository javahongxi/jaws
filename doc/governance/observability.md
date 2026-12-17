# 可观测性

引入 `jaws-observability-spring-boot-starter` 即可获得 Micrometer 指标采集、OpenTelemetry 链路追踪与 Sentinel 流量治理（含治理指标）能力，无需额外代码。

## Maven 依赖

```xml
<dependency>
    <groupId>org.hongxi</groupId>
    <artifactId>jaws-observability-spring-boot-starter</artifactId>
    <version>${jaws.version}</version>
</dependency>
```

## 功能说明

### 链路追踪

基于 Micrometer Tracing + OpenTelemetry，通过 `Propagator` 自动在 consumer/provider 间传播 trace context（W3C TraceContext 格式），确保全链路 traceId 一致。

### 指标采集

自动统计 RPC 调用次数、成功率、耗时分布、活跃请求数等指标，通过 `side` tag 区分 consumer/provider 视角。

### 日志关联

traceId/spanId 由 OTel 日志桥接层自动注入 MDC，日志格式 `{traceId}-{spanId}`。

## 流量治理（Sentinel）

`jaws-extensions` 以 sentinel-core 为**轻依赖**实现治理：只要 sentinel-core 与 `jaws-extensions` 同时在
classpath 上，SPI 注册的 `SentinelFilter` 就会自动挂进 consumer 与 provider 两侧调用链，**不需要
Sentinel 控制台、datasource 模块与 transport 模块**——规则从 jaws 自己的动态配置下发。

observability starter 已经带上 sentinel-core；只想治理不想上报指标，见下文开关。

### 资源与入口

资源名固定为 `接口全名:方法名`，与写在规则里的 `resource` 一一对应，例如
`org.hongxi.jaws.sample.sentinel.GovernanceService:greet`（`jaws-sample-sentinel` 的服务接口）。
同一份 `SentinelGuard` 服务两端：provider 侧开 `IN` 入口保护自身，consumer 侧开 `OUT`
入口保护自己对依赖的调用。埋点用 `asyncEntry`，出口在响应完成时按完成线程执行，全链路异步不打断。

### 规则下发：两个配置 key

| key                              | 作用域                                         |
|----------------------------------|------------------------------------------------|
| `jaws.sentinel.rules`            | 全局，对任意资源生效                           |
| `jaws.sentinel.rules.<接口全名>` | 接口级，首次有调用打到该接口时开始监听并读一次 |

所有已监听 scope 的规则在每次变更后**求并集整体重推**（sentinel-core 的 RuleManager 每次 load 都是
整体替换）。语义三条：

- 空白值是**显式清空**，运行中的进程随即回到无保护状态；
- JSON 解析失败时**保留已加载规则**，一次写坏的推送不会把线上防护悄悄摘掉；
- 单条规则校验不通过只丢它自己并告警，同 scope 里其它规则照常生效。

### 规则文档结构

四个数组都可选，枚举字段**名称与 sentinel-core 常量数字皆可**（如 `"QPS"` 与 `1` 等价）：

```json
{
  "flow": [
    { "resource": "org.hongxi.jaws.sample.sentinel.GovernanceService:greet",
      "grade": "QPS", "count": 100, "controlBehavior": "WARM_UP", "warmUpPeriodSec": 10 }
  ],
  "degrade": [
    { "resource": "org.hongxi.jaws.sample.sentinel.GovernanceService:fail",
      "grade": "EXCEPTION_RATIO", "count": 0.5, "timeWindow": 10 }
  ],
  "system": [ { "qps": 2000, "maxThread": 500, "highestCpuUsage": 0.8 } ],
  "authority": [
    { "resource": "org.hongxi.jaws.sample.sentinel.GovernanceService:greet",
      "limitApp": "sample-sentinel-consumer", "strategy": "WHITE" }
  ]
}
```

**flow**（限流）：必填 `resource`、`count`；`grade` 取 `QPS`（默认）/ `THREAD`；`controlBehavior` 取
`DEFAULT` / `WARM_UP` / `RATE_LIMITER` / `WARM_UP_RATE_LIMITER`；`strategy` 取 `DIRECT`（默认）/ `RELATE`
/ `CHAIN`，后两者必须给 `refResource`。省略时保留 sentinel-core 默认（`warmUpPeriodSec` 10 秒、
`maxQueueingTimeMs` 500 毫秒），但显式写成非正数会被丢弃——它本来也削不了任何东西；
`clusterMode` 需要 sentinel-cluster 模块，此处直接丢弃。

**degrade**（熔断降级）：必填 `resource`、`grade`、`count`、`timeWindow`（秒）；`grade` 取
`SLOW_REQUEST_RATIO`（别名 `RT`）/ `EXCEPTION_RATIO` / `EXCEPTION_COUNT`，慢调用比例模式必须显式给
`slowRatioThreshold`（默认值 1.0 永远触不发，留着等于没配）；可选 `minRequestAmount`（默认 5）、
`statIntervalMs`（默认 1000）。规则还要过 `DegradeRuleManager.isValidRule`。

**system**（自适应保护）：`qps` / `avgRt` / `maxThread` / `highestSystemLoad` / `highestCpuUsage`
至少给一个，全不写的条目被丢弃。

**authority**（黑白名单）：必填 `resource` 与 `limitApp`（逗号分隔的多个来源应用），`strategy` 取
`WHITE`（默认，只放行列出的来源）/ `BLACK`。来源应用就是调用方自报的 `application`（消费端
`ReferenceConfig.setApplication`，不配则取默认值 `jaws`），它本来就在每个请求的 attachment
里，所以这条能力不需要改协议；flow / degrade 的 `limitApp` 也按同一个值匹配。只在 provider
侧生效（origin 只在链路入口读），不带身份的调用——非 Jaws 客户端、手造请求——落进"无 origin"
这一档：黑白名单直接放行，`limitApp` 非 `default` 的规则也不命中，只有资源级规则管得着它。

### 拒绝语义：专用错误码 40005

被规则挡下的调用不会伪装成业务失败：它抛 `JawsServiceException`，`error_code = 40005`
（`SERVICE_GOVERNANCE_REJECT`），并且**根本不下发到传输层**。这个专用码在链路上有三处一致行为：

- `FailoverCluster` 先剥掉 `CompletionException`/`ExecutionException` 外壳再判定，沿 cause 链查到 40005
  就**放弃重试**——限流是有意拒绝，重放只会加剧它正在削的压力；
- wire 层把它映射成 `RESOURCE_EXHAUSTED` 上线，对端解码回 40005，于是跨进程同样不重试；
- 业务异常（如 60001）与治理拒绝严格区分，前者按原有语义原样抛出，不会被治理判定误吞。

### 一键实跑

```bash
./run-sample.sh sentinel
```

四段演示依次展示 QPS 限流削峰、异常比例触发熔断、清空配置后立刻恢复放行，以及按调用方身份
（origin）走黑白名单——后者把规则里的 `limitApp` 改成消费端应用名再跑一遍；每段结尾打一遍
治理仪表（`jaws.rpc.governance.*`），把"规则干了什么"与"规则上报了什么"对在一起看。

## 治理指标

被挡了多少、哪个资源正在断、规则到底下发没有——三个 meter 回答这三个问题，标签风格与
`jaws.rpc.*` 一致（`service` 取接口简单名，`method` 取方法名）：

| meter                              | 类型    | 标签                        | 含义                                                                        |
|------------------------------------|---------|-----------------------------|-----------------------------------------------------------------------------|
| `jaws.rpc.governance.refused`      | Counter | `service`、`method`、`rule` | 被规则拒绝的调用数，`rule` 取 `flow`/`degrade`/`system`/`authority`/`other` |
| `jaws.rpc.governance.circuit-open` | Gauge   | `service`、`method`         | 该资源熔断中为 1，**半开探测期间同样算 1**                                  |
| `jaws.rpc.governance.rules`        | Gauge   | `rule`                      | 各类型当前加载的规则条数                                                    |

`rules` 全为 0 与 `refused` 为 0 是两回事：前者说明规则从未下发，后者说明下发了但没命中，这是两类
不同的事故。熔断状态取自 sentinel-core 自己的 `EventObserverRegistry` 回调而非轮询，规则被撤回时
该资源的记录会被惰性剔除（撤回规则不会触发"熔断关闭"回调）；每次状态跳变打一行 info 日志。

按资源打的标签数量有上限（64 个资源），超出后拒绝数汇入同一个 `service="*", method="*"` 的溢出
计数器——一个配置写错的服务不能靠拒绝数量把注册表撑爆。

指标与治理引擎之间隔着一个中性接缝 `GovernanceMonitor`：治理侧不引用任何 Micrometer 类型，指标侧
不引用任何 Sentinel 类型，因此两侧各自缺席都能跑。**没有治理引擎时不会出现一堆永远读 0 的仪表。**

- Spring Boot：starter 自动 `GovernanceMetrics.bind(注册表)`，可用 `jaws.observability.governance.enabled=false`
  只治理不上报；
- 非 Spring 进程：拿到 `MeterRegistry` 后调一次 `GovernanceMetrics.bind(registry)` 即可，`unbind()` 停止上报
  （`jaws-sample-sentinel` 就绑了一个 `SimpleMeterRegistry` 把仪表打出来）。
