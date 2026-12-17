# QoS 运维面

QoS（Quality of Service）是进程自带的一个**独立运维 HTTP 端点**：不占用业务端口、默认不启动，
按需打开后可以用 `curl` 观察一个**活着的 JVM**——它导出了哪些服务、引用了哪些 provider、线程池
是否打满、加载了哪些治理规则、当前日志级别是多少，甚至在不重启的前提下把某个 logger 临时调成
DEBUG、把一个 provider 摘出注册（下线）或塞回注册（上线）。它对标 Dubbo 的 dubbo-qos，但没有
telnet 那层历史包袱。

实现落在 `jaws-extensions` 的 `qos` 包，命令通过 SPI（激活键 `qos`）收集，`QosServer` 按
`@Extension` 的 `order` 排成路由表，`GET/POST /<命令名>` 命中对应命令。

## Maven 依赖

非 Spring 进程直接引 `jaws-extensions` 即可用 `QosServer` 手动起端点：

```xml
<dependency>
    <groupId>org.hongxi</groupId>
    <artifactId>jaws-extensions</artifactId>
    <version>${jaws.version}</version>
</dependency>
```

Spring Boot 进程引 `jaws-observability-spring-boot-starter`（它已带 `jaws-extensions`），用一行配置
开关端点，无需任何代码，见下文。

## 启用

端点**默认关闭**——不显式打开就一个额外 socket 都不开，绝不影响未使用它的进程。

**非 Spring 进程**，二选一：

```java
// 直接指定，port=0 走临时端口，用 server.getPort() 读回实际端口
QosServer.start("127.0.0.1", 22222);
```

```
# 或用系统属性自动起：设了 port 就按 port 绑，只设 enable 就按默认 22222，两者都不设则不启动
-Djaws.qos.port=22222
-Djaws.qos.enable=true
-Djaws.qos.host=127.0.0.1
```

**Spring Boot 进程**，在 `application.yml` 里开：

```yaml
jaws:
  qos:
    enabled: true      # 默认 false，关掉时不实例化、不绑端口
    host: 127.0.0.1    # 管理端口建议只绑回环
    port: 22222
```

由 observability starter 的 `QosServerLifecycle` 把端点绑到容器生命周期：容器就绪时 `start`，
关闭时 `stop`。属性键 `jaws.qos.*` 与上面的系统属性同名，Spring Boot 与裸进程共用一套词汇。

## 命令总览

| 命令          | 读写   | 参数                                       | 作用                                              |
|---------------|--------|--------------------------------------------|---------------------------------------------------|
| `/help`       | 只读   | —                                          | 列出当前所有命令，也是根路径 `/` 的兜底响应       |
| `/version`    | 只读   | —                                          | 框架、JVM 与进程身份信息                          |
| `/providers`  | 只读   | `?service=片段`                            | 消费端目录里的引用服务及其 provider 地址          |
| `/threadpool` | 只读   | —                                          | 存活的业务线程池快照                              |
| `/governance` | 只读   | —                                          | 已加载的治理规则与正在熔断的资源                  |
| `/config`     | 只读   | `?key=...`                                 | 读某个动态配置键，或列 filter 开关                |
| `/exported`   | 只读   | `?service=片段`                            | provider 侧已导出服务及其注册态（ONLINE/OFFLINE） |
| `/online`     | **写** | `?service=片段&confirm=true`               | 把服务重新注册回注册中心（上线）                  |
| `/offline`    | **写** | `?service=片段&confirm=true`               | 把服务从注册中心摘除（下线）                      |
| `/loggers`    | 只读   | `?name=片段`                               | 列出各 logger 当前生效级别                        |
| `/logger`     | **写** | `?name=<logger>&level=<级别>&confirm=true` | 运行期改某个 logger 的级别                        |

只读命令是纯视图，随便 `curl`；写命令受**确认门**保护，见下节。

## 写命令的确认门

`online` / `offline` / `logger` 会改动框架状态，`QosServer` 要求请求必须带 `confirm=true`，否则直接
回 **HTTP 400** 且不执行——这样监控探针的一次 GET、浏览器的一次预取都不可能把一台 provider 悄悄
摘出轮询或把某个包的日志刷成 DEBUG 淹没进程。写命令也从不碰数据面正确性，只动运维旋钮。

```bash
# 缺 confirm：400，服务纹丝不动
curl -XPOST 'http://127.0.0.1:22222/offline?service=DemoService'

# 带 confirm：执行
curl -XPOST 'http://127.0.0.1:22222/offline?service=DemoService&confirm=true'
```

## 运行期日志调级

这是 QoS 端点最有价值的运维能力之一：抓一个偶发故障时把 `org.hongxi.jaws.rpc` 临时抬到 DEBUG，
定位完再降回去，**不重启、不改日志配置文件**。

- `/loggers` 读当前级别，`/logger` 改级别，级别取 `TRACE`/`DEBUG`/`INFO`/`WARN`/`ERROR`/`OFF`/`ALL`
  （大小写不敏感），`name` 省略即 `root`：

  ```bash
  curl 'http://127.0.0.1:22222/loggers?name=jaws'
  curl 'http://127.0.0.1:22222/logger?name=org.hongxi.jaws.transport&level=DEBUG&confirm=true'
  ```

- 实现走**探测 + 反射**：`LoggerSupport` 只在确认 slf4j 绑定是 logback 时才反射构造 `LogbackBackend`，
  `LogbackBackend` 全程用 `Method` 句柄操作，类里不出现任何 logback 类型。因此这三条命令类可以放心
  登记进 SPI 文件（`ExtensionLoader` 会强制初始化列表中的每个类），而**没有 logback、或换用别的日志
  实现的部署，加载它们不会 `NoClassDefFoundError`**——这与 `SentinelFilter`/`SentinelGuard` 的可选依赖
  拆类是同一套路。当前只对 logback 生效；遇到无法调级的后端，命令会如实说明而不是假装改好了。

- 改动只在内存生效，进程重启回到配置文件里的级别；对 logback 而言是 `Logger.setLevel`，遵循既有
  logger 层次（子 logger 无自身级别时随父级生效）。

## online/offline 的语义边界

`offline` 只做一件事：把该服务实例 URL 从注册中心摘掉，consumer 侧随之把它从可选列表剔除；`online`
原样注册回去。它**不销毁 exporter、不关业务端口、不删应用级元数据**，因此：

- 是**可逆**的秒级操作，一条 `online` 即可回滚，无需重启或重导出；
- 走点对点的调用不受影响（它本就不查注册中心）；
- 只撤本 `ServiceConfig` 注册的那条 URL，同应用下的其它服务不被牵连；interface 级与 instance 级
  （`registerMode` 为 `instance`）两条注册路径都被对称处理。

## 一键实跑

```bash
./run-sample.sh qos        # 默认 22222，端口占用时可 ./run-sample.sh qos 22233
```

`QosDemo` 用 **injvm 协议 + local 注册中心**在进程内真实导出 `org.hongxi.jaws.sample.api.DemoService`，
不需要任何外部注册中心，随后打开 QoS 端点并阻塞等待 `Ctrl-C`。另开一个终端就能对着这个活进程把上面
每条命令走一遍：`/exported` 会列出这条 `DemoService`，`/offline?confirm=true` 后它变 OFFLINE、
`/online?confirm=true` 复原，`/loggers` 与 `/logger?confirm=true` 现场改级别。

## 线程模型

`QosServer` 用一组 daemon 的 Netty boss/worker 事件循环只负责解析 HTTP 与写回响应，命令体一律 hop 到
一个专用 worker 线程执行——慢视图（比如遍历注册表）绝不会卡住事件循环，运维请求也绝不会排在一堆业务
调用后面被削。因为全是 daemon 线程，端点自身不会把 JVM 撑活（`QosDemo` 靠主线程阻塞才留得住进程）。
