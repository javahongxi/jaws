# Spring FactoryBean 使用场景解读

> 主题边界：只讲 **`FactoryBean` 用来解决什么问题**——它与 `@Bean` 的分工、三个方法契约，以及六类典型落地场景。不讲 IoC 容器整体启动流程，也不重复 AOP 代理本身（`@Transactional` 的代理失效见 [spring-transactional-failure.md](spring-transactional-failure.md)）。末尾以本仓 `jaws-spring-boot` 为何**没用** `FactoryBean` 作对照。以 Spring 的 `org.springframework.beans.factory.FactoryBean` 为准。

---

先立结论：**`FactoryBean` 的本质是把"对象的创建过程"从容器手里接管过来**——容器最终暴露给使用者的，是 `getObject()` 的产物，而不是这个 Bean 本身。凡"产物不适合直接 `new` 出来当 bean、或想推迟/定制构造、或产物类型运行时才确定"的场景都适用。**能一个 `@Bean` 方法 `new` 出来的，就不该用 `FactoryBean`。**

## 1. 三个方法的契约

```java
public interface FactoryBean<T> {
    T getObject() throws Exception;      // 真正的产物
    Class<?> getObjectType();            // 产物类型（容器据此按类型装配）
    default boolean isSingleton() { return true; }  // 产物是否单例缓存
}
```

| 方法              | 作用                                                                       | 关键点                                                                   |
|-------------------|----------------------------------------------------------------------------|--------------------------------------------------------------------------|
| `getObject()`     | 返回容器要交给使用者的对象                                                 | 默认被容器缓存（`isSingleton=true`），全上下文只造一次                    |
| `getObjectType()` | 提前告诉容器"产物是什么类型"                                               | 决定 `getBean(类型.class)`、`@Autowired` 按类型能否命中；返回 `null` 表示运行时才可知 |
| `isSingleton()`   | 产物是否单例                                                               | `true`：容器缓存复用；`false`：每次 `getBean` 都调一次 `getObject()`      |

两个易踩的容器行为：
- 用 `getBean("myFactory")` 拿到的是**产物**；要拿 `FactoryBean` 本身需加前缀 `getBean("&myFactory")`。
- 容器判断"按类型注入谁"时会**提前调 `getObjectType()`**，此时 `getObject()` 可能还没执行——所以类型探测要尽量无副作用。

## 2. 六类典型场景

判据都落在一句话上：**产物"不好直接当 bean 造出来"。** 逐类与生态里的现成例子：

### 2.1 生成代理 / 远程引用
产物是动态代理，根本无法直接实例化。
- Dubbo `ReferenceBean`（→ RPC 代理）、Spring Cloud OpenFeign `FeignClientFactoryBean`、`RmiProxyFactoryBean`、`HttpInvokerProxyFactoryBean`；
- 特点：`getObjectType()` 返回**服务接口类型**，别处按类型 `@Autowired` 才能命中代理。

### 2.2 集成第三方框架的核心对象
构造繁琐、依赖大量配置的框架入口对象，正好封装进工厂：
- MyBatis `SqlSessionFactoryBean`（造 `SqlSessionFactory`）、`MapperFactoryBean`（为每个 Mapper 接口造代理，兼属 2.1）；
- JPA/Hibernate `LocalContainerEntityManagerFactoryBean`（造 `EntityManagerFactory`）；
- 模板引擎 `FreeMarkerConfigurer`、`VelocityEngineFactoryBean` 等。

### 2.3 接入外部系统 / 资源型对象
产物代表一个需要特殊方式获取或有特殊生命周期的外部资源：
- JNDI：`JndiObjectFactoryBean`（从 JNDI 查出的容器数据源等）；
- JMX：`MBeanServerFactoryBean`；
- 数据源/连接池：各类 `DataSource` 工厂、`SingleConnectionDataSource`。

### 2.4 昂贵构造 / 懒加载 / 缓存复用
"造它很贵、且不一定会用到"时最合身：
- `isSingleton=true` 让容器缓存产物，全上下文只造一次；
- 构造逻辑延迟到真正 `getBean` 时才跑，而 `getObjectType()` 又能让容器**提前**按类型装配。

### 2.5 产物类型运行时才确定
`getObjectType()` 是方法、可动态算：
- Mapper 接口、RPC 引用接口，具体 Class 取决于配置字符串或泛型参数；
- 泛型工厂 `FactoryBean<T>` 按注入的 `Class<T>` 返回不同产物。

### 2.6 作用域代理（scoped proxy）
`@Scope(proxyMode = TARGET_CLASS)` 时，Spring 内部通过工厂产出"每次调用委派到当前 scope 目标"的代理，解决 singleton 注入 prototype/request 作用域 bean 的时序问题。

## 3. 何时用 FactoryBean，何时用 @Bean

| 诉求                                     | 选择                                     | 理由                                                   |
|------------------------------------------|------------------------------------------|--------------------------------------------------------|
| 产物能直接 `new`/组装出来                | `@Bean` 方法                             | 更简洁，Boot 时代多数场景到此为止                      |
| 产物是代理 / 类型运行时才知道            | `FactoryBean`                            | 需 `getObjectType()` 让容器感知类型                    |
| 桥接一个"本身就是工厂"的第三方对象       | `FactoryBean`                            | 把复杂构造封进 `getObject()`                           |
| 要接管创建时机、缓存策略、单例/多例      | `FactoryBean`                            | `isSingleton()` + 懒构造                               |
| 只想在初始化前后做点事                   | `InitializingBean` / `@PostConstruct`    | 不改变"产物即自身"，无需工厂                           |

> 一句话：**`@Bean` 是"我告诉你怎么造这个对象"，`FactoryBean` 是"我成为这个对象的制造者，容器用我的产物"。** 现代 Spring Boot 里 `@Bean` 已覆盖绝大多数需求，`FactoryBean` 主要在**框架集成层**（MyBatis、JPA、Dubbo、Feign…）活跃。

## 4. 对照：jaws-spring-boot 为什么没用 FactoryBean

本仓 `jaws-spring-boot-starter` 全程未实现 `FactoryBean`，而是另走两条路：

- **服务导出侧**：`ServiceAnnotationPostProcessor` 是 `BeanDefinitionRegistryPostProcessor`，用 `BeanDefinitionBuilder.genericBeanDefinition(ServiceBean.class)` 直接注册 `ServiceBean` 定义；`ServiceBean` 继承的是 `ServiceConfig`，实现 `InitializingBean`/`DisposableBean` 等生命周期接口——**它本身就是被容器管理的配置 bean，不产出"另一个对象"**，自然不需要工厂契约。
- **引用注入侧**：`ReferenceAnnotationBeanPostProcessor` 是 `BeanPostProcessor`，在 `postProcessAfterInitialization` 里对 `@JawsReference` 字段**直接 `field.set(bean, proxy)`** 反射注入代理，代理由 `ReferenceConfig.getRef()` 现场创建。

这与 Dubbo 的经典做法相反：Dubbo 的 `ReferenceBean implements FactoryBean`，把引用注册成容器 bean、用到时才 `getObject()` 产代理。jaws 的取舍是**绕开工厂、直接字段注入**，代价是注入的代理**不是容器里的独立 bean**（按类型 `getBean(接口.class)` 拿不到、也无法被别的 bean 通过 `@Autowired` 复用同一个 reference）。

**何时该改回 `FactoryBean`：** 若需要让 RPC 引用"可按类型注入、可被复用、有独立生命周期"，`FactoryBean`（或退一步 `beanFactory.registerSingleton`）正是标准解法——这也是场景 2.1 与 2.5 的典型用途。

## 验收问题（读完必须能答）

- [ ] `FactoryBean` 的三个方法各自作用？容器"按类型注入"时先调哪个、此时 `getObject()` 是否已执行？（`getObject`/`getObjectType`/`isSingleton`；先调 `getObjectType`，产物可能尚未构造）
- [ ] 怎么拿到 `FactoryBean` 本身而不是它的产物？（`getBean("&beanName")`）
- [ ] `isSingleton()` 返回 `true`/`false` 分别意味着什么？（产物缓存复用 / 每次 `getBean` 重新 `getObject`）
- [ ] 列举至少四类 `FactoryBean` 场景并各举一个 Spring 生态实例。（代理引用 Dubbo/Feign、框架集成 MyBatis/JPA、外部资源 JNDI/JMX/DataSource、运行时定类型、scoped proxy）
- [ ] 一个 `@Bean` 就能满足的需求为什么不该用 `FactoryBean`？判据是什么？（产物可直接组装出来时，`@Bean` 更简洁）
- [ ] jaws-spring-boot 用哪两个 Spring 扩展点替代了 `FactoryBean`？由此带来的限制是什么？（`BeanDefinitionRegistryPostProcessor` + `BeanPostProcessor` 字段注入；引用代理非独立 bean、无法按类型复用）
