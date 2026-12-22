# JVM 基础笔记：JDK 17 内存结构全景 —— 线程私有 · 线程共享 · 堆外 Native Memory

> 本文为 `doc/jvm` 系列之一，系列总览与阅读地图见 [`jvm-0.md`](jvm-0.md)。
>
> 本文是 JDK 17 内存结构的独立概览，侧重**运维排查视角**：除了常规 Java 堆，
> 还需要特别关注本地内存（Native Memory）的占用——这在 Mac 等开发环境或容器化部署中
> 往往是排查 OOM 的关键。演进对比（8→17→21 的布局差异、Metaspace 弹性分配等）
> 见 [`jvm-1.md`](jvm-1.md)；GC 日志排查动线见 [`jvm-2.md`](jvm-2.md)。
>
> 定性：个人学习笔记，非框架文档。

## 0. 结论先行

JDK 17 的内存模型核心在于**元空间对本地内存的彻底接管**以及 **G1 对堆内存的 Region 化管理**。
在进行 JVM 调优或排查 OOM 时，不能仅仅盯着 `-Xmx`，必须将元空间、Code Cache 和直接内存等
Native Memory 一并纳入监控范围。

## 一、线程私有区域（随线程生灭，无 GC 压力）

| 区域                              | 职责                                                         | 异常                                                           |
|-----------------------------------|--------------------------------------------------------------|----------------------------------------------------------------|
| 程序计数器（PC Register）         | 当前线程执行字节码的行号指示器                               | **唯一不会抛出 `OutOfMemoryError` 的区域**                     |
| 虚拟机栈（JVM Stack）             | 每个方法执行时创建栈帧，存储局部变量表、操作数栈、动态链接等 | 递归过深 → `StackOverflowError`；线程过多 → `OutOfMemoryError` |
| 本地方法栈（Native Method Stack） | 为 Native 方法服务                                           | HotSpot 通常将其与虚拟机栈合二为一                             |

## 二、线程共享区域（GC 主战场与元数据区）

### 2.1 Java 堆（Heap）

存放对象实例，是垃圾回收的核心区域。JDK 17 默认使用 G1 垃圾收集器，其内存划分与传统分代有所不同：

- **逻辑分代**：依然保留年轻代（Eden、Survivor 0/1）和老年代的逻辑概念。
- **物理划分（Region 化）**：G1 将堆内存划分为多个大小相等的独立 Region（1~32MB，默认约
  2048 个目标粒度）。除了普通的 Eden/Survivor/Old Region，还有一种特殊的 **Humongous Region**，
  专门用于存放超过 Region 大小 50% 的大对象——大数组不进 TLAB、把 Region 切碎，
  是 G1 特有的碎片来源（详见 [`jvm-1.md`](jvm-1.md) §1.3）。

### 2.2 方法区（元空间 Metaspace）

- **底层位置**：JDK 8 彻底移除了永久代（PermGen），JDK 17 完全沿用元空间。它不再位于
  JVM 堆内存中，而是直接使用操作系统的**本地内存（Native Memory）**。
- **存储内容**：类元数据（Klass 结构）、运行时常量池、方法字节码、静态变量等。
- **运维关注点**：默认情况下只受限于系统物理内存大小。在运维排查时，如果发生
  `java.lang.OutOfMemoryError: Metaspace`，通常是因为动态加载类过多（如 CGLib 代理），
  需要通过 `-XX:MaxMetaspaceSize` 限制其上限，防止耗尽宿主机内存。

> JDK 16 的弹性 Metaspace（JEP 387）使得类卸载后可以真正 uncommit 归还内存，
> "Metaspace 只涨不落"的老印象到此作废——详见 [`jvm-1.md`](jvm-1.md) §1.1。

## 三、堆外内存（系统级运维重点）

在底层开发和运维中，JVM 占用的总内存远大于 `-Xmx` 设定的堆大小。除了上述的元空间，还包括：

| 区域                      | 说明                                                                  | 典型限制参数                                   |
|---------------------------|-----------------------------------------------------------------------|------------------------------------------------|
| 代码缓存（Code Cache）    | 存放 JIT 编译器（C1/C2）编译后的本地机器码                            | `-XX:ReservedCodeCacheSize`（默认 240MB）      |
| 直接内存（Direct Memory） | NIO 中的 `ByteBuffer.allocateDirect()` 分配的堆外内存，不受堆大小限制 | `-XX:MaxDirectMemorySize`（默认约等于 `-Xmx`） |
| 线程栈                    | 每个平台线程默认预留 ~1MB 虚拟地址空间                                | `-Xss`（默认 1MB）                             |

容器化部署时，进程 RSS = Heap + Metaspace + Code Cache + Direct Memory + 线程栈×线程数
+ JNI/Native 库 + GC 自身开销（RSet、CardTable 等），仅靠 `-Xmx` 设限远不够——
这也是 Kubernetes 里 Pod 频繁被 OOMKilled 的常见根因。

## 四、总览图

```
┌─────────────────────────────────────────────────────────────────┐
│                        JVM 进程内存                               │
├──────────────────────────┬──────────────────────────────────────┤
│     Java Heap (-Xmx)     │         Native Memory                │
│  ┌────────────────────┐  │  ┌────────────────────────────────┐  │
│  │ G1 Regions         │  │  │ Metaspace (类元数据)            │  │
│  │  Eden│Surv│Old│Hum │  │  │ Code Cache (JIT 机器码)        │  │
│  └────────────────────┘  │  │ Direct Memory (NIO 堆外)       │  │
│                          │  │ Thread Stacks (-Xss × N)       │  │
│                          │  │ GC 内部结构 (RSet/CardTable)    │  │
│                          │  └────────────────────────────────┘  │
└──────────────────────────┴──────────────────────────────────────┘
```

## 五、排查 OOM 时的检查清单

1. `OutOfMemoryError: Java heap space` → 堆不足，查大对象/泄漏，`jmap -dump` + MAT 分析。
2. `OutOfMemoryError: Metaspace` → 类加载过多，查动态代理/热部署/类加载器泄漏，
   加 `-XX:MaxMetaspaceSize` 兜底。
3. `OutOfMemoryError: Direct buffer memory` → NIO 直接内存耗尽，查 Netty ByteBuf 泄漏
   或未释放的 `DirectByteBuffer`，加 `-XX:MaxDirectMemorySize` 限制。
4. `OutOfMemoryError: unable to create new native thread` → 线程数超 OS 限制，
   查线程池配置/线程泄漏，降低 `-Xss` 或调整 `ulimit -u`。
5. 容器被 OOMKilled（exit code 137）但 JVM 无 OOM 日志 → RSS 超出 cgroup limit，
   需将 Native Memory 各区域纳入总量预算，或使用 `-XX:NativeMemoryTracking=summary`
   + `jcmd <pid> VM.native_memory summary` 做全景审计。

## 六、验收问题

- [ ] JDK 17 中唯一不会抛出 `OutOfMemoryError` 的运行时区域是哪个？为什么？
- [ ] Metaspace 位于 JVM 堆内还是本地内存？它的 GC 触发条件与 PermGen 时代有何不同？
- [ ] G1 的 Humongous Region 存放什么对象？为什么它是 G1 特有的碎片来源？
- [ ] 容器化部署中，进程 RSS 由哪些部分组成？为什么仅靠 `-Xmx` 不够？
- [ ] 如何用 JDK 自带工具审计 Native Memory 各区域的实际占用？
