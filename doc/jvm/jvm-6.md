# JVM 实战笔记：类加载机制 —— 生命周期 · 双亲委派 · Tomcat 案例 · 中间件应用 · 热更新

> 本文为 `doc/jvm` 系列之一，系列总览与阅读地图见 [`jvm-0.md`](jvm-0.md)。
>
> 定性：个人学习笔记，非框架文档。主题是"字节码怎么被读进来变成能用的 `Class` 对象"——
> 与 [`jvm-2.md`](jvm-2.md)（Metaspace 存的是什么）、[`jvm-4.md`](jvm-4.md)（`Metadata GC Threshold`
> 触发的 Full GC）串成一条线：**类加载往方法区放元数据，放多了/卸载不掉就是 Metaspace 泄漏**。
>
> **版本口径**：temurin-21 实测为主；JDK 8 的 Extension ClassLoader、`-Xbootclasspath`、
> 模块系统（9）等差异以对应版本官方文档为准，逐条标注。

## 0. 结论先行

- **类加载**是一条流水线：**加载 → 验证 → 准备 → 解析 → 初始化**（后三步合称"链接 + 初始化"），
  把 `.class` 字节码搬进方法区、在堆里生成唯一的 `Class` 对象。
- **双亲委派（Parent Delegation）**是"由哪个加载器搬"的规矩：收到请求先甩给父加载器，父加载不了
  才自己来。目的是**核心类全局唯一、不可被篡改**（你写个 `java.lang.String` 永远加载不进来）。
- **"破坏"双亲委派**不是 bug 而是刚需：**Tomcat** 要做 Web 应用隔离、**SPI** 要反向加载
  classpath 上的实现、**Flink/Spark** 要"用户代码优先"——它们都改用**孩子优先（child-first）**
  或**线程上下文类加载器**。
- **热更新分两档**：只改**方法体**用 JVM 原生 HotSwap（不换加载器，`Instrumentation`）；要**增删
  字段/方法、换依赖版本**必须**换一个新的 ClassLoader 重新定义**（类的身份 = 加载器实例 + 全限定名）。

## 一、类的生命周期：从字节码到可用的 Class 对象

```
加载 Loading ── 验证 Verification ── 准备 Preparation ── 解析 Resolution ── 初始化 Initialization ── 使用 ── 卸载
   │                    └───────────────── 链接 Linking ──────────────┘         │
   │  把字节码字节流                                                           │ 执行 <clinit>
   │  按类名载入方法区                                                          │ 静态块 / 静态变量赋真实值
   ▼
 生成堆里的 Class 对象（加载器 + 全限定名唯一确定）
```

| 阶段 | 做什么 | 关键点 / 高频考点 |
|------|--------|-------------------|
| **加载** | 通过全限定名拿到字节码（jar/class/网络/生成），存入方法区运行时数据结构，堆里建 `Class` 对象 | 字节码来源不限：`.class`、动态代理、CGLIB、加密类、Java Agent 改写都行 |
| **验证** | 文件格式、元数据、字节码、符号引用四道校验 | 恶意/损坏字节码在这一层被挡；`-Xverify:none`（21 已废弃/忽略）曾用于跳过 |
| **准备** | 给**类变量（static）**分配内存并设**零值** | `static int a = 10` 此阶段 `a=0`；但 `static final int a=10`（ConstantValue 属性）此阶段**直接=10** |
| **解析** | 把常量池里的**符号引用**换成**直接引用**（内存地址） | 可延后到使用前；invokedynamic 的解析在首次调用时 |
| **初始化** | 执行 `<clinit>()`（静态变量真实赋值 + static 块，按书写顺序合并） | **JVM 保证 `<clinit>` 多线程下只执行且加锁**——枚举单例、"双重检查锁可省"的底层依据 |

**主动引用才触发初始化**（new、读/写静态字段、调静态方法、反射、子类先初始化、main 所在类）；
**被动引用不触发**：① 用 `final` 常量（准备阶段已确定，进常量池）；② 子类引用父类静态字段只初始化父类；
③ 创建引用类型数组 `new User[10]` 只初始化数组类本身，不初始化 `User`。

## 二、类加载器与双亲委派

### 2.1 四层加载器（temurin-21 口径）

| 加载器 | 加载范围 | 版本注记 |
|--------|----------|----------|
| **Bootstrap**（启动类加载器，C++ 实现） | `<JAVA_HOME>/modules`（JDK 9+）里的核心类，如 `java.lang.*` | 8 及以前是 `rt.jar`/`charsets.jar`；**没有 Java 对象引用**，`getClass().getClassLoader()` 返回 `null` |
| **Platform**（平台类加载器） | JDK 平台扩展模块（`java.net.*`、`java.sql.*` 等） | **JDK 9 用它取代了 Extension ClassLoader（Ext）**，`-Xbootclasspath/a` 从此被忽略 |
| **Application**（系统/应用类加载器） | `classpath` / `-module-path` / 用户 jar | `ClassLoader.getSystemClassLoader()` 返回的就是它 |
| **Custom**（自定义） | 继承 `ClassLoader` 重写 `findClass()` | Tomcat 的 WebappClassLoader、SPI 的 TCCL、Flink 的 child-first loader 都是这层 |

### 2.2 双亲委派的执行流程

```java
// java.lang.ClassLoader#loadClass 的骨架（简化）
protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
    Class<?> c = findLoadedClass(name);            // 1. 先查"已加载缓存"
    if (c == null) {
        try {
            if (parent != null) c = parent.loadClass(name);   // 2. 甩给父加载器（递归到顶）
            else c = findBootstrapClassOrNull(name);          //    到顶即 Bootstrap
        } catch (ClassNotFoundException e) { /* 父加载不了，忽略 */ }
        if (c == null) c = findClass(name);        // 3. 父都加载不了，才轮到自己 findClass
    }
    if (resolve) resolveClass(c);
    return c;
}
```

**三个理由**：
1. **安全**——核心类由 Bootstrap 兜底，classpath 上放一个伪造的 `java.lang.String` 永远轮不到你加载；
2. **唯一**——同一个类只被加载一次（同一加载器缓存命中），避免多份 `Class` 互相不认；
3. **层次**——优先用越靠近 JVM 的类，避免上层依赖下层、下层想覆盖上层。

**类的唯一性 = 加载器实例 + 全限定名**。两个不同 ClassLoader 各加载一份 `com.Foo`，JVM 认为是**两个不同的类**，
`instanceof` / 强转会失败——这是第四节 Tomcat 隔离、第五节容器化插件框架能"同名不同版本共存"的根本原理。

## 三、"破坏"双亲委派的四种场景

双亲委派是**推荐约定**（`loadClass` 里可自决），不是强制。凡是要"隔离""倒序""反向"的地方就会绕开它：

1. **SPI / 线程上下文类加载器（Thread Context ClassLoader, TCCL）**
   `DriverManager`、`JNDI`、`ServiceLoader` 由 Bootstrap/Platform 加载，但它要实例化的是**放在应用
   classpath 上的第三方实现**（数据库驱动 jar）。父加载器"够不着"子加载器的路径，于是 JDK 1.3 引入 TCCL：
   核心类在加载时**反向用当前线程的上下文加载器（默认 = Application）去加载实现**。这是最经典的一次"倒挂"。
   → 本项目 `ExtensionLoader` 走同一思路，见 §七。

2. **Web 容器隔离（Tomcat/Jetty）**——孩子优先，让每个应用带自己的类版本，见 §四。

3. **child-first / parent-last（Flink、Spark、OSGi）**——"用户代码优先"，先查自己再问父，
   解决"框架依赖的版本和用户依赖的版本冲突"（依赖地狱）。

4. **JDK 9 模块系统**——严格说不是破坏，而是**给委派补了一层**（Boot→Platform→Application），
   并按模块可见性而非纯父子来裁决能不能加载；Boot 加载的类现在会委派给 Platform/App。委派主干未动。

## 四、Tomcat 类加载案例（重点）

### 4.1 加载器结构

```
Bootstrap（JVM，JavaSE 核心类）
   ▲
System（URLClassLoader）      ← JAVA_HOME/bin + CLASSPATH，跑 catalina.jar 的启动引导
   ▲
Common（URLClassLoader）      ← $CATALINA_HOME/lib（Tomcat 与 Web 应用共享的类）
   ▲              ▲
Catalina        Shared        ← 现代 Tomcat 中二者已退化/统一进 Common
(server 内部)   (shared/lib)
   ▲
WebappClassLoader × N         ← 每个 Web 应用一个！加载 /WEB-INF/classes + /WEB-INF/lib/*.jar
   ▲
JSP 的 JasperClassLoader       ← 每个 JSP 编译成的 Servlet 再单独一个
```

**关键设计：一个 Web 应用 = 一个独立的 `WebappClassLoader` 实例**。两个 war 都用了 `guava`，各自
加载各的，互不干扰，也不会互相覆盖——靠的正是"类的唯一性 = 加载器 + 名字"。

### 4.2 Web 应用加载某个类时的查找顺序（`delegate=false` 默认值）

```
1) JVM / Bootstrap         —— JavaSE 核心类永远父优先，不能被子应用替换
2) /WEB-INF/classes        —— 本应用自己的 class
3) /WEB-INF/lib/*.jar      —— 本应用自带的 jar
4) shared / common loader  —— 容器与所有应用共享的类
5) system loader           —— Tomcat 自身
```

第 2~3 步排在父加载器之前，**这一步就是"破坏双亲委派"**：如果老老实实父优先，WEB-INF 里的类会被
shared/common 或 system 里的同名类抢先加载，两个应用根本无法隔离版本。可用 `Context` 的
`delegate="true"` 把它掰回真正的父优先。

### 4.3 顺带的两个能力

- **`reloadable="true"`**：WebappClassLoader 监听 `WEB-INF/classes` 变化，**丢掉旧的 WebappClassLoader、
  new 一个新的重新加载** → 这就是"热部署"，代价是整个应用对象全丢（详见 §六）。
- **安全边界**：`SecurityManager`（17 起废弃、24 永久禁用 JEP 486）历史上就是靠这套加载器树做权限划分。

## 五、还有哪些中间件 / 框架用到类加载

| 框架 / 中间件 | 怎么用类加载 | 想解决的问题 |
|---------------|--------------|--------------|
| **JDBC `DriverManager`** | Bootstrap 加载它，用 **TCCL** 反向加载 classpath 上的驱动实现 | 核心 API 够不到第三方实现（SPI 鼻祖） |
| **Java SPI `ServiceLoader`** | `META-INF/services/接口全名` + TCCL 读取并实例化 | 可插拔解耦，Dubbo/Spring Boot starter 都吃这套 |
| **Dubbo / Jaws `ExtensionLoader`** | 自写扩展加载器，读 SPI 风格文件，按名加载并缓存 | 扩展点热插拔（见 §七） |
| **Spring Boot DevTools** | `RestartClassLoader` 双加载器分组，只重载"会改的类" | 开发期秒级重启（换加载器实现热部署） |
| **OSGi / Eclipse RCP** | Bundle 级加载器 + 网状依赖（按 package 导出/导入委派） | 模块化、按需装卸、多版本共存 |
| **Flink** | `child-first`（可配 `parent-first`）用户代码加载器 | 连接器/用户 jar 与 Flink 自身依赖版本隔离 |
| **Spark** | `spark.executor.userClassPathFirst`（child-first） | 用户代码优先，避开与 Spark 内置依赖冲突 |
| **Kafka Plugins / JBoss·WildFly Module** | 独立 ModuleClassLoader / 插件隔离加载 | 多插件互不污染，依赖各自封闭 |
| **Android `DexClassLoader`/`PathClassLoader`** | 从 dex/apk 动态加载 | 插件化、热修复（腾讯 Tinker、阿里 Atlas） |
| **Java Agent / Instrumentation** | `premain`（启动前）/`agentmain`（运行时 attach）+ `ClassFileTransformer` 改写字节码 | Arthas、SkyWalking、Pinpoint、JMockit 无侵入埋点 |
| **JRebel / HotswapAgent / DCEVM** | 改类 + 换加载器 + 定制 JVM | 突破原生 HotSwap"只能改方法体"的限制 |
| **MyBatis / Groovy / AspectJ LTW** | 自定义 loader / 运行时织入改写 `.class` | 动态代理生成类、加载期织入切面 |

## 六、热更新到底用没用类加载？——分两档

**答：改方法体可以不碰加载器；只要动到"结构"，就必须换一个新的 ClassLoader。**

### 6.1 第一档：JVM 原生 HotSwap（不换加载器）

Java Agent 的 `Instrumentation.redefineClasses()` / `retransformClasses()` 可以在**运行期替换一个已加载
类的字节码**，JVM 重新链接、把新实现换到既有 `Class` 对象上。限制写死在规范里：

- **只能改方法体**；
- **不能增删字段、不能增删/改方法签名、不能改继承关系与注解**。

Arthas 的 `redefine`/`retransform` 命令正是包这个能力（生产临时打补丁常用，但**新对象/静态状态回不来**）。
`DCEVM` / `HotSwapAgent`（基于 JPDA，非 Oracle 标准 JVM）突破了"只能改方法体"，可加删字段方法。

### 6.2 第二档：换一个 ClassLoader（真正的热部署 / 热替换）

要绕开"结构不能变"，唯一办法是**造一个新的 ClassLoader 去加载新版字节码**——因为**类身份由加载器决定**，
新加载器眼里这是一个全新的类，不受旧版结构约束：

```
旧 WebappClassLoader / RestartClassLoader
        │  持有旧版 com.Foo（引用还活着 → 不能卸载）
        ▼
丢弃旧加载器（切断所有引用）→ GC → 旧类从方法区卸载（Metaspace 回收）
        │
新 ClassLoader 加载新版 com.Foo（新结构、新依赖版本）
```

- **Tomcat `reloadable`**、**Spring DevTools `RestartClassLoader`**、**OSGi bundle 装卸**、
  **Android 热修复（换 dex 加载器）** 全是这一档。
- DevTools 的取巧处：把类分成"不会改的第三方 jar（用 baseLoader，重启不重载）"和"会改的项目类
  （用 restartLoader，重启只重加载这部分）"，所以秒级。

### 6.3 与 Metaspace 的那条线（回指本系列）

- 一个类能被卸载的前提是：**它的定义类加载器 + 它加载的所有类 + 那些类的实例，全部不可达**。
  只要旧 ClassLoader 还被哪里引用着，它加载的类就赖在方法区不走 → **类加载器泄漏 → Metaspace 持续增长**。
- 这正是 [`jvm-2.md`](jvm-2.md) §五 与 [`jvm-4.md`](jvm-4.md) 里 `OutOfMemoryError: Metaspace`、
  Full GC 报 `Metadata GC Threshold` 的高频根因（动态代理/CGLIB 狂生成类、热部署反复换加载器却没释放旧的）。
- JDK 16 弹性 Metaspace（JEP 387，见 [`jvm-1.md`](jvm-1.md) §1.1）让类卸载后能真正 uncommit 归还——
  但前提是类**真被卸载了**，加载器没泄漏。

## 七、Jaws 对应

- **`ExtensionLoader` 的 SPI 加载**：`doc/architecture/architecture.md` §2 明确"复用 JDK 的
  `META-INF/services/` 目录约定，但加载器自己写"。它靠 `ClassLoader.getResourceAsStream()` 读扩展描述文件——
  和 `ServiceLoader`/TCCL 一样，是"框架定义接口、从应用 classpath 反向拉实现"的模式（§三·1）。
  自写而非直接用 `ServiceLoader`，是为了按需加载 + 缓存 + 支持 Dubbo 风格 key=value 的扩展映射。
- **可观测性埋点走 Agent**：`doc/governance/observability.md` 的指标接入路线若采用字节码增强，
  底层就是 §五 表里的 `premain`/`agentmain` + `ClassFileTransformer`，不改一行业务代码。
- **Netty 直接内存 vs 类加载无涉，但 Metaspace 账要一起算**：Jaws 大量 CGLIB/动态代理（RPC stub、
  AOP 类扩展），生成类都进 Metaspace——容器里 RSS 预算别只算 `-Xmx` 和 Direct（呼应 [`jvm-2.md`](jvm-2.md) §三）。

## 八、验收问题

- [ ] 类加载五个阶段里，`static int a = 10` 和 `static final int a = 10` 分别在哪个阶段被赋成 10？为什么？
- [ ] 说出三种"被动引用不触发初始化"的情形；`<clinit>` 为什么天然线程安全，这对单例写法意味着什么？
- [ ] JDK 9 之后 Ext（Extension）加载器被谁取代？`-Xbootclasspath/a` 还能用吗？
- [ ] 用"类的唯一性 = 加载器 + 全限定名"解释：为什么 Tomcat 两个 war 能各带一份不同版本的同名库？
- [ ] 双亲委派三条理由分别是什么？`DriverManager` 为什么要用线程上下文类加载器"倒挂"一次？
- [ ] Tomcat `WebappClassLoader` 默认查找顺序里，哪几步排在父加载器之前？把 `delegate` 设成 `true` 会怎样？
- [ ] 热更新的两档界限在哪？改一个方法体、加一个字段，各自需要动 ClassLoader 吗？Arthas `redefine` 属于哪档、有何限制？
- [ ] 把"热部署反复换加载器"和 `OutOfMemoryError: Metaspace` / `Metadata GC Threshold` 串成一条因果链。
- [ ] Jaws `ExtensionLoader` 与 `ServiceLoader` 都属于 §三 的哪一类？它为什么要"加载器自己写"？
