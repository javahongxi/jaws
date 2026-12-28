# Spring @Transactional 失效场景解读

> 主题边界：只讲 **声明式事务为什么会失效**——AOP 代理未介入、异常未触发回滚、以及容易被误判为失效的传播语义问题。InnoDB 引擎层的事务与回滚机制（undo log、MVCC）见 [mysql-logs.md](../mysql/mysql-logs.md)，索引与事务无关，不在本篇展开。以 Spring 的 `@Transactional`（`org.springframework.transaction.annotation`）为准。

---

先立结论：**`@Transactional` 的实现原理是 Spring AOP 代理**（JDK 动态代理或 CGLIB 子类代理），所以失效情况基本可以归为两大类——**代理没生效**，或者**异常没触发回滚条件**。

## 1. 代理根本没介入（方法压根没被切到）

### 1.1 自调用（最高频）

同类内部方法互调走的是 `this`，绕过了代理对象：

```java
public class OrderService {
    public void create() {
        this.save();  // 绕代理，@Transactional 完全失效
    }

    @Transactional
    public void save() { ... }
}
```

改法：注入自身代理（`@Lazy @Autowired OrderService self`）、拆到另一个 Bean、或 `AopContext.currentProxy()`（需 `exposeProxy=true`）。

### 1.2 方法不是 public

Spring 事务代理默认只拦截 `public` 方法，`private` / `protected` / 包级方法的注解会被直接忽略（不报错，静默失效）。

### 1.3 类没被 Spring 管理

Bean 是 `new` 出来的、或没在组件扫描路径下，容器不知道它的存在，自然没有代理。

### 1.4 final / static 方法

CGLIB 靠继承重写方法，`final`、`static` 方法无法被覆写，事务不生效。

### 1.5 注解位置或属性写错

- 导错包：`javax.transaction.Transactional` 与 Spring 的同名注解混用一般没问题，但导成别的框架的同名注解就失效；
- `@Transactional(propagation = Propagation.NOT_SUPPORTED)` 等传播行为本身就是"以非事务方式运行"，不是失效而是语义如此。

### 1.6 多数据源 / 事务管理器没对上

`@Transactional("orderTxManager")` 指定的事务管理器与实际 SQL 走的 DataSource 不一致——事务开了，但管的是另一个连接，等于白开。**多数据源项目高频踩坑**。

## 2. 事务在跑，但回滚没发生

### 2.1 异常被 catch 吃掉（第二高频）

```java
@Transactional
public void pay() {
    try {
        dao.update(...);
        dao.deduct(...);  // 抛异常
    } catch (Exception e) {
        log.error("失败", e);  // 吞掉，事务感知不到，正常提交
    }
}
```

### 2.2 默认只回滚 RuntimeException 和 Error

受检异常（checked exception，如 `IOException`、`SQLException`）抛出时**默认不回滚**：

```java
@Transactional(rollbackFor = Exception.class)  // 显式声明才回滚受检异常
```

### 2.3 抛的异常类型不在 rollbackFor 范围内

自定义了 `rollbackFor = NullPointerException.class`，结果抛的是别的异常，照样提交。

## 3. "看起来失效"的语义误解

### 3.1 REQUIRES_NEW 下外部回滚不影响内部

内部新事务已提交，外层回滚不会撤销它——常被误报为"事务失效"，其实是传播语义。

### 3.2 事务内开的异步线程

`@Async` 或手动 `new Thread`、线程池提交的任务，不在原事务的连接/线程上下文里，里面的写操作不受外层事务管辖，异常也无法触发外层回滚。

### 3.3 存储引擎不支持事务

MySQL MyISAM、MEMORY 引擎根本无事务能力，`@Transactional` 写得再正确也没用。

### 3.4 异常在代理链之外被吞

方法体内没问题，但调用方 catch 了异常，且期望"上层不回滚 = 下层也不提交"——实际下层若用了 `REQUIRED` 且没被标记 rollback-only，行为取决于异常有没有穿过事务边界。

## 4. 速查表

| 类别       | 场景                             | 一句话根因                       |
|------------|----------------------------------|----------------------------------|
| 代理未生效 | 同类自调用                       | 走 `this` 不走代理               |
| 代理未生效 | 非 public / final / static       | 代理无法拦截或覆写               |
| 代理未生效 | 类未被容器管理                   | 没代理对象                       |
| 代理未生效 | 事务管理器与数据源不匹配         | 事务管的是另一个连接             |
| 回滚未触发 | 异常被 catch 吞掉                | 事务感知不到异常                 |
| 回滚未触发 | 受检异常未配 rollbackFor         | 默认只回滚 RuntimeException/Error |
| 语义误解   | REQUIRES_NEW、异步线程、MyISAM   | 本来就不在同一事务边界内         |

## 5. 排查思路

固定三步：

1. **确认调用路径经过代理对象**——是不是同类 `this` 调用、Bean 是否被容器管理；
2. **确认方法 public 且传播行为符合预期**——final/static、`NOT_SUPPORTED` 这类静默失效点；
3. **确认异常真的抛穿了事务边界且命中回滚规则**——有没有被中途 catch，是否受检异常未配 `rollbackFor`。

### 验收问题（读完必须能答）

- [ ] 为什么同类自调用会导致 `@Transactional` 失效？三种改法各有什么适用场景？
- [ ] `@Transactional` 对方法修饰符有什么要求？非 public 方法是报错还是静默失效？
- [ ] 默认的回滚规则是什么？受检异常要怎样才会触发回滚？
- [ ] 多数据源下事务"开了但没生效"的根因是什么？
- [ ] REQUIRES_NEW、事务内异步线程为什么常被误判为失效？与真正的失效如何区分？
