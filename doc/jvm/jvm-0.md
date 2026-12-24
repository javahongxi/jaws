# JVM 系列总览（jvm-0）：阅读地图 · 排查手段速记 · 面试要点

> 本文是 `doc/jvm` 系列（jvm-1 ~ jvm-6）的**前置索引 + 面试速记**：先给六篇的分层与
> 阅读顺序，再把"线上 JVM 出问题到底用哪些手段查"压成一张能背的速查表。各篇正文只回指、
> 不重复展开，细节按下面的地图跳过去读。
>
> **编号说明**：jvm-1 ~ jvm-6 的数字即**推荐阅读顺序**（机理 → 结构 → 概念 → 实战），
> jvm-5（CPU 排查）是堆内主线之外的平行动线，jvm-6（类加载）锚在 jvm-2 的方法区、
> 其泄漏账落到 jvm-3/jvm-4；分层依赖见下文「一、阅读地图」。
>
> **版本口径**：延续 [`jvm-1.md`](jvm-1.md)——temurin-21 实测为主，8/11 口径按官方文档；
> 命令在不同大版本可用性有差异（如 JFR 11 才开源，JEP 328）。
>
> 定性：个人学习笔记，非框架文档。

## 0. 一句话定位每篇

- **jvm-1**：演进机理（8/11 → 17/21 的内存布局 / GC / 特性怎么变的）——**理论总纲**。
- **jvm-2**：内存结构全景（线程私有 / 线程共享 / 堆外 Native）——**空间地基**。
- **jvm-3**：内存泄漏 vs 溢出的概念辨析与判定——**最容易混的概念层**。
- **jvm-4**：GC 日志定位 Full GC 的实战动线——**堆内问题第一手证据**。
- **jvm-5**：Linux 判进程 CPU 高低（top / pidstat / /proc / 线程定位）——**CPU 侧前置动线**。
- **jvm-6**：类加载机制（生命周期 / 双亲委派 / Tomcat 案例 / 中间件应用 / 热更新）——**方法区怎么被填满**。

## 一、阅读地图：分层与推荐顺序

六篇不是并列的，存在"机理 → 结构 → 概念 → 实战"的依赖：

```
                 jvm-1（演进机理：布局/GC/flag 怎么变）
                          │  提供"为什么"
        ┌─────────────────┼─────────────────┐
   jvm-2（内存结构全景）  │            jvm-5（CPU 排查动线）
   空间地基：各区职责      │            top -Hp + jstack 找热点线程
        │                 │
        ├─ jvm-6（类加载机制）  ← 方法区怎么被填满：加载/双亲委派/Tomcat/热更新
        │      │  类加载器泄漏 → Metaspace 只增不减
   jvm-3（泄漏 vs 溢出）───┘   ← 概念层：先分清"是泄漏还是不够用"
        │  判定方向
   jvm-4（GC 日志实战）        ← 拿日志/dump 落地定位到对象与代码（含 Metadata GC Threshold）
```

**推荐阅读顺序**：

1. 想建立整体认知：**jvm-1 → jvm-2 → jvm-3 → jvm-4**（堆内主线）之后接 **jvm-5（CPU）/ jvm-6（类加载）** 两条平行动线；jvm-6 也可在 jvm-2 之后紧接着读（它展开的正是 jvm-2 的方法区）；
2. 直奔线上排查：**jvm-3（先分类）→ jvm-4（堆内证据）/ jvm-5（CPU 证据）**；Metaspace 涨不停则加读 **jvm-6** 查类加载器泄漏；
3. 面试临场速记：只读本文二~四节 + 跳到 jvm-3 的因果矩阵、jvm-6 的双亲委派与 Tomcat 案例。

**相互关系速记**：jvm-1 管机理；jvm-2 管"东西放在哪个区、崩了报哪种 OOM"；jvm-6 管"方法区里的类元数据是怎么被加载进来的、加载器怎么分层"；jvm-3 管"泄漏与溢出的边界与趋势判定"；jvm-4 管"用 GC 日志/dump 把 jvm-3 的怀疑坐实到对象和代码"；jvm-5 管"CPU 高时的线程级定位"。

## 二、排查手段速记（面试高频：有哪些手段、各自回答什么）

| 手段 | 主要回答的问题 | 盲区（答不了什么） |
|------|----------------|--------------------|
| GC 日志（`-Xlog:gc*`） | Full GC 触发原因、回收效果、频率 | 只知"哪类触发"，不知哪个对象/代码 |
| `jstat -gcutil <pid> 1000` | 实时 GC 趋势；判"回收后水位是否只升不降"→ 泄漏 vs 容量 | 只有数字，无对象 |
| `top -Hp` + `jstack` | 高 CPU 线程 → 定位到代码栈；死锁 / 阻塞 | 只看线程，不看堆 |
| JFR（`jcmd <pid> JFR.start`） | 生产低开销常开：分配热点、GC、锁、IO 全记录 | 事后分析需专门工具 |
| 堆 dump + MAT | 支配树、GC Roots 引用链，定位泄漏持有者 | **STW，重** |
| **NMT** + `jcmd VM.native_memory` | **堆外**（Metaspace/线程栈/Direct/CodeCache）、容器 RSS 超配 | 堆内对象看不到 |
| `jmap -histo:live` | 不落盘，快速看类实例数量/大小 Top N | 无引用链 |
| Arthas | 上述能力的在线聚合（`dashboard`/`heapdump`/`vmtool`/`thread`） | 需挂 agent |

**分类记忆法**：**堆内**问题走 GC 日志 / jstat / dump；**线程与 CPU** 走 `top` + `jstack`；
**堆外 / 容器** 必须补 NMT——第三类最常被漏（`Direct buffer memory`、exit code 137 光看堆 dump 查不出）。

## 三、手动触发 dump（被动 vs 主动）

被动只有一条：`-XX:+HeapDumpOnOutOfMemoryError`（且只保 JVM 退出前那一次）。主动触发有：

```bash
# 首选 jcmd（JDK 自带，比 jmap 更推荐）
jcmd <pid> GC.heap_dump /tmp/heap.hprof

# jmap
jmap -dump:format=b,file=/tmp/heap.hprof <pid>       # 含未回收的"死亡对象"
jmap -dump:live,format=b,file=/tmp/heap.hprof <pid>  # 先 Full GC，只 dump 存活对象

# 轻量：不落盘，只看类直方图
jmap -histo:live <pid> | head -40

# Arthas / 图形
heapdump /tmp/heap.hprof [--live]        # JVisualVM / JConsole 走 JMX 点 "Perform Heap Dump"
```

**核心考点：`live` 加不加**

- 带 `live`：先触发一次 **Full GC（STW）**，只 dump 存活对象 → 文件小、噪声少，适合"确认泄漏了什么"；代价是额外长停顿。
- 不带 `live`：**不触发 Full GC**，把已成垃圾但未回收的对象一起 dump → 能看"死亡现场"，文件更大。想看"刚分配还没回收"的瞬时态反而更有用。

## 四、手动 dump 的三个坑 + 手动触发的不止 dump

**三个坑：**

1. **STW 与堆大小成正比**：几 GB 堆可停秒级~十几秒，集群里引发超时/雪崩 → **摘流量 / 从节点 / 低峰**操作，别在 leader 或单点直接 `jmap -dump:live`。
2. **attach 失败 / 权限**（跨用户、容器缺 `jmap`）：优先 `jcmd`，兜底 `-F` 强制（更慢、风险更高）。
3. **文件巨大**（≈堆用量）+ MAT 分析要给它配足 `-Xmx`；注意磁盘与传输。

**手动触发的不止 heap dump：**

- 主动 Full GC（验证是否泄漏，比 dump 轻）：`jcmd <pid> GC.run`（≈`System.gc()`，受 `-XX:+ExplicitGCInvokesConcurrent` 影响）；
- 线程 dump：`jstack <pid>` / `jcmd <pid> Thread.print`；
- 堆外审计：`jcmd <pid> VM.native_memory baseline` 打基线，再 `... summary.diff` 看增量。

## 五、高频面试问答速记

- **Q：泄漏和溢出的区别？** A：泄漏=该回收的没回收（缺陷/过程，只增不减）；溢出=要的时候没了（现象/结果，抛 OOM）。泄漏常导致溢出，但非必然（详见 [`jvm-3.md`](jvm-3.md)）。
- **Q：怎么不 dump 就初判泄漏？** A：`jstat -gcutil` 看 Full GC 后老年代锯齿基线是否持续抬高——抬升=泄漏，能回落只是峰值高=容量/突发。
- **Q：`jmap -dump:live` 为什么会卡很久？** A：`live` 先触发一次 Full GC（STW），且序列化整堆到磁盘，耗时随堆大小增长。
- **Q：`Direct buffer memory` OOM，堆 dump 能查出来吗？** A：不能，堆外内存不在 hprof 里；走 NMT + Netty `ByteBuf` leakDetection（详见 [`jvm-2.md`](jvm-2.md)、[`jvm-3.md`](jvm-3.md)）。
- **Q：Full GC 触发原因从哪看？** A：GC 日志括号里的原因字段（`Metadata GC Threshold` / `Allocation Failure` / `G1 Humongous Allocation` 等，详见 [`jvm-4.md`](jvm-4.md)）。
- **Q：线程 CPU 100% 怎么定位到代码？** A：`top -Hp <pid>` 找高 CPU 线程 → TID 转 16 进制 → `jstack` 里搜 `nid`（详见 [`jvm-5.md`](jvm-5.md)）。
- **Q：生产为什么优先 JFR 而不是频繁 dump？** A：JFR 低开销常开、事件结构化，能事后回溯分配/GC/锁；dump 每次都是 STW 重操作。

## 六、验收问题

- [ ] 六篇按"机理→结构→概念→实战"分别落在哪一层？为什么 jvm-3 排在 jvm-4 之前读？
- [ ] 双亲委派三条理由是什么？Tomcat 的 `WebappClassLoader` 默认查找顺序里哪几步排在父之前、这算不算"破坏双亲委派"？热更新的两档（改方法体 vs 改结构）各自要不要换 ClassLoader？
- [ ] 排查三大类（堆内 / 线程与 CPU / 堆外）各对应哪些命令？最容易漏的是哪一类、用什么补？
- [ ] `jmap -dump` 与 `jmap -dump:live` 在"是否触发 Full GC""能否看到死亡对象"上有什么区别？
- [ ] 只给一台容器、进程被 OOMKilled(137) 但 JVM 无 OOM 日志，你走哪条动线？
- [ ] 不 dump 的前提下，如何最快验证"是不是内存泄漏"？
