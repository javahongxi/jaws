# Jaws 全链路异步解剖：一个 CompletableFuture 如何贯穿 RPC 的七层

> 本文基于 jaws 源码撰写。jaws 是一个核心 3 万余行的轻量级 RPC 框架，目标是用可读完的代码量完整呈现工业级 RPC 的核心机制。

## 0. 从一个问题开始

一个 RPC 框架为什么要关心异步？

答案藏在性能档案里。jaws 有一条可 checkout 复现的 20 线程演进线——起点 50,836 QPS（commit `e66c19e`，完整数据在 `doc/performance/benchmark.md`），其中一笔跃迁正是异步化挣来的：`NettyClient.request()` 原本对 `writeAndFlush` 的 future 调 `awaitUninterruptibly`，一个请求先等字节落到 socket、再等响应，业务线程**阻塞两次**、飞行中的请求数永远上不去；改成「发完即走 + `addListener` 异步处理写结果」后，20 线程基准从 97,792 跳到 131,239（约 +34%）。同一时期还揪出 Provider 端的镜像病灶：event loop 线程在 `DefaultProvider.invoke()` 里被 `.get()` 阻塞——业务方法返回 `CompletableFuture`，框架却同步等它完成，IO 线程变成了业务线程的附庸。

（别把「翻倍」记到异步头上——那条演进线里近乎翻倍的那一跃是**零拷贝改造**，异步化对应的是上面这 +34%。）但更重要的收获不是具体涨幅，而是：**异步不是加一个异步接口的事，它是一根从消费端代理穿到传输层再穿回 Provider 业务实现的线，任何一层断了都是同步阻塞。**

这篇文章自顶向下拆解 jaws 的异步全链路，七层，每层都有真实代码。

## 1. 消费端代理：方法签名即异步

jaws 的消费端用 JDK 动态代理把接口方法调用翻译成远程 RPC。[ReferenceInvocationHandler](https://github.com/javahongxi/jaws/blob/main/jaws-core/src/main/java/org/hongxi/jaws/proxy/ReferenceInvocationHandler.java) 的 `invoke` 方法按返回类型自动分流：

```java
public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
    // ... Object 方法本地处理 ...

    DefaultRequest request = new DefaultRequest();
    request.setInterfaceName(interfaceName);
    request.setMethodName(method.getName());
    request.setParamDesc(ReflectUtils.getMethodParamDesc(method));
    request.setArguments(args);

    if (CompletableFuture.class.isAssignableFrom(method.getReturnType())) {
        return invokeAsync(request);
    }
    if (StreamSource.class.isAssignableFrom(method.getReturnType())) {
        return invokeStream(request);
    }
    return invoke(request, method.getReturnType());
}
```

三条路径：返回 `CompletableFuture` 走异步，返回 `StreamSource` 走流式，其余走同步。消费端不需要任何注解或配置，**接口方法的返回类型就是调用模式的声明**。

这意味着同一个服务接口可以混合使用三种模式：

```java
public interface DemoService {
    String hello(String name);                              // 同步
    CompletableFuture<String> helloAsync(String name);      // 异步
    StreamSource<String> helloStream(String name);              // 流式
}
```

`invokeAsync` 的实现值得细看——它不是简单地"发请求然后返回 Future"，而是走异步入口 `cluster.callAsync(request)` 拿到 `CompletableFuture<Response>`（传输层的 `DefaultResponseFuture` 本身就继承 `CompletableFuture`），再用 `whenComplete` 把结果桥接成业务侧的 `CompletableFuture<Object>`。实现在 `ReferenceInvocationHandler` 的基类 `ReferenceInvoker` 里：

```java
// proxy/ReferenceInvoker.java
CompletableFuture<Object> invokeAsync(Request request) {
    // ... 传播 RpcContext attachments ...

    CompletableFuture<Object> resultFuture = new CompletableFuture<>();

    for (Cluster<T> cluster : clusters) {
        // ... 设置 version/application/module 等身份 attachments ...

        CompletableFuture<Response> responseFuture = cluster.callAsync(request);
        responseFuture.whenComplete((response, t) -> {
            if (t == null) {
                Throwable throwable = response.getThrowable();
                if (throwable == null) {
                    resultFuture.complete(response.getValue());
                } else if (ExceptionUtils.isBizException(throwable)) {
                    // 业务异常始终透传，不受 throwException 开关影响
                    resultFuture.completeExceptionally(throwable);
                } else if (!cluster.getUrl().getBoolParameter(UrlParam.Client.THROW_EXCEPTION)) {
                    resultFuture.complete(response.getRawValue());
                } else {
                    resultFuture.completeExceptionally(throwable);
                }
            } else {
                Throwable ex = (t instanceof CompletionException ce) ? ce.getCause() : t;
                // ... 同样区分业务异常 / throwException 开关 ...
            }
        });
        return resultFuture;
    }

    resultFuture.completeExceptionally(new JawsServiceException("no cluster found ..."));
    return resultFuture;
}
```

关键细节：`cluster.callAsync(request)` 返回的是尚未完成的 future（传输层创建它时已注册超时调度），调用线程注册完 `whenComplete` 立即返回，全程没有 `.join()`/`.get()`——这与同步路径 `invoke()` 里 `cluster.call(request).getValue()` 在 Cluster 层阻塞等待形成对照（见 §6.1）。响应到达或超时时 `whenComplete` 被回调，除了传递结果，还在这里区分**业务异常与框架异常**：业务异常始终透传；框架异常在 `throwException=false` 时吞掉并返回默认值。消费端业务代码拿到 `CompletableFuture` 后可以自由地 `.thenApply`、`.whenComplete`，完全不阻塞。

## 2. Filter 链：异步是接口的硬契约

消费端代理发出调用、Provider 端执行业务，中间横着一条 Filter 链（鉴权、访问日志、指标、链路追踪……）。如果 Filter 是同步的，它就成了全链路异步的一个断点——所以 jaws 把**异步直接写进 `Filter` 的返回类型**：

```java
// filter/Filter.java
@Spi
public interface Filter {
    CompletableFuture<Response> filter(Caller<?> caller, Request request);
}
```

接口 javadoc 把契约写死：实现方应当调 `caller.callAsync(request)` 拿下游 Future，再用 `thenApply` / `whenComplete` 挂前后逻辑，而不是 `.get()` 等结果。两个内置 filter 就是范例：

```java
// filter/AccessLogFilter.java —— 后置逻辑挂在 whenComplete，不阻塞
return caller.callAsync(request).whenComplete((response, throwable) -> { /* 记访问日志 */ });

// filter/TokenAuthFilter.java —— 鉴权失败用 failedFuture 短路，同样不抛同步异常
return CompletableFuture.failedFuture(...);
```

`FilterChainBuilder` 把一串 filter 织成 `FilterProviderWrapper` / `FilterReferenceWrapper`，逐层 `callAsync` 组合出完整的 Invoker。**只要有一个 filter 在链里对下游结果 `.get()`，整条异步链就在这一层断掉**——所以异步是 `Filter` 的接口契约，不是可选实现细节。它和 §3 的 `MessageHandler` 是同一条原则的两个落点：当异步是一等公民，同步签名反而是多余的负担。

## 3. 传输层契约：MessageHandler 是一等公民的异步

很多 RPC 框架的传输层接口是同步的——收到消息、处理、返回结果，异步是在上层包装出来的。jaws 走了一条不同的路：**传输层的 `MessageHandler` 接口本身就是异步的**。

```java
@FunctionalInterface
public interface MessageHandler {

    /** Natively async: the transport never needs to know if the upper layer is sync or async. */
    CompletableFuture<Object> handleAsync(Object message);

    default StreamSource<Object> handleStream(Request request, StreamSource<Object> requestStream) {
        throw new UnsupportedOperationException("Streaming not supported by this handler");
    }
}
```

`handleAsync` 返回 `CompletableFuture<Object>`，不是 `void`，不是同步的 `Object`。这个设计决策的意义是：**传输层不需要知道上层是同步还是异步，它只需要把 CompletableFuture 链传递下去**。

这个接口经历过一次重构。最初 `MessageHandler` 有一个同步的 `handle` 方法和一个 `handleAsync` 方法，`NettyChannelHandler` 需要强转 `MessageHandler` 为特定实现才能调异步方法。重构后直接砍掉同步方法，接口只剩 `handleAsync` 一个核心方法——**当异步是一等公民时，同步接口反而是多余的**。

实现端，`ProviderMessageHandler` 按请求类型分发：

```java
public CompletableFuture<Object> handleAsync(Object message) {
    if (message instanceof Request request) {
        boolean isGeneric = "true".equals(request.getAttachments().get("$generic"));
        if (isGeneric) {
            return genericHandler.handleAsync(message);
        }
    }
    return normalHandler.handleAsync(message);
}
```

`AbstractRequestHandler` 的 `handleAsync` 做 Provider 查找和方法解析，然后调 `doHandleAsync`。以 `NormalRequestHandler` 为例：

```java
protected CompletableFuture<Object> doHandleAsync(Request request, Provider<?> provider, Method method) {
    return callAsync(request, provider).thenApply(response -> {
        response.setSerializationNumber(request.getSerializationNumber());
        return response;
    });
}
```

`callAsync` 调 `provider.callAsync(request)`，拿到 `CompletableFuture<Response>`，用 `thenApply` 链式地补上序列化号。全程没有 `.get()`，没有阻塞。

## 4. Provider 端：业务方法可以是异步的

[DefaultProvider.invoke()](https://github.com/javahongxi/jaws/blob/main/jaws-core/src/main/java/org/hongxi/jaws/rpc/DefaultProvider.java) 返回 `CompletableFuture<Response>`，是 Provider 端异步的核心。它处理两种情况：业务方法返回普通值，或业务方法返回 `CompletableFuture`。

```java
public CompletableFuture<Response> invoke(Request request) {
    DefaultResponse response = new DefaultResponse();
    Method method = lookupMethod(request.getMethodName(), request.getParamDesc());

    if (method == null) {
        response.setException(new JawsServiceException("Service method not found: ..."));
        return CompletableFuture.completedFuture(response);
    }

    try {
        Object value = method.invoke(ref, request.getArguments());

        if (value instanceof CompletableFuture<?> future) {
            // 业务方法是异步的：链式组合，支持超时
            long timeout = this.url.getMethodParameter(
                    request.getMethodName(), request.getParamDesc(),
                    UrlParam.Transport.REQUEST_TIMEOUT.getName(),
                    UrlParam.Transport.REQUEST_TIMEOUT.intValue());
            if (timeout > 0) {
                future = future.orTimeout(timeout, TimeUnit.MILLISECONDS);
            }
            return future.handle((result, throwable) -> {
                DefaultResponse asyncResponse = new DefaultResponse();
                asyncResponse.setAttachments(request.getAttachments());
                if (throwable != null) {
                    Throwable cause = throwable instanceof CompletionException
                            ? throwable.getCause() : throwable;
                    if (cause instanceof TimeoutException) {
                        asyncResponse.setException(new JawsServiceException(
                                "provider async call timeout: ..."));
                    } else if (cause instanceof Exception ex) {
                        asyncResponse.setException(new JawsBizException(
                                "provider async call failed", ...));
                    }
                } else {
                    asyncResponse.setValue(result);
                }
                return asyncResponse;
            });
        }

        // 业务方法是同步的：直接包装
        response.setValue(value);
    } catch (Exception e) {
        response.setException(new JawsBizException("provider call failed", ...));
    }

    response.setAttachments(request.getAttachments());
    return CompletableFuture.completedFuture(response);
}
```

三个设计点值得注意：

**自动适配**。业务实现返回 `CompletableFuture` 就走 `.handle()` 链式组合，返回普通值就 `completedFuture` 包装。Provider 不需要知道业务是同步还是异步——`invoke()` 的返回类型始终是 `CompletableFuture<Response>`，上层统一处理。

**超时用 `orTimeout`**。Provider 端的异步超时不是另起一个定时器，而是用 `CompletableFuture.orTimeout()` 链在业务 Future 上——超时发生时自动以 `TimeoutException` 完成，后续的 `.handle()` 统一处理异常。一行代码搞定超时 + 异常 + 结果三种情况。

**同步方法零开销**。如果业务方法返回普通值（绝大多数场景），走的是 `CompletableFuture.completedFuture(response)` 路径——这是一个已经完成的 Future，上层的 `.whenComplete` 会同步执行，没有任何异步开销。

`AbstractProvider` 的桥接也很干净：

```java
public abstract class AbstractProvider<T> implements Provider<T> {
    protected abstract CompletableFuture<Response> invoke(Request request);

    @Override
    public Response call(Request request) {
        return invoke(request).join();  // 同步桥接：仅在需要时阻塞
    }

    @Override
    public CompletableFuture<Response> callAsync(Request request) {
        return invoke(request);         // 异步直通：零开销
    }
}
```

`call()` 用 `.join()` 阻塞等待——这是给 Filter 链和 Cluster 层用的，它们在消费端需要拿到结果值；`callAsync()` 直接透传 Future——这是给 Provider 端的 `NettyChannelHandler` 用的，它不需要阻塞。

## 5. Netty IO 线程零阻塞：thenAccept 写回响应

前面三层的异步最终要在 Netty 的 IO 线程上落地。[NettyChannelHandler.processRequest()](https://github.com/javahongxi/jaws/blob/main/jaws-core/src/main/java/org/hongxi/jaws/transport/netty/NettyChannelHandler.java) 是异步链的"最后一公里"：

```java
private void processRequest(ChannelHandlerContext ctx, Request request) {
    request.setAttachment(UrlParam.Server.HOST.getName(),
            NetUtils.getHostName(ctx.channel().remoteAddress()));
    final long processStartTime = System.currentTimeMillis();

    if (inflightRequests != null) {   // 服务端排水计数；客户端侧该字段为 null
        inflightRequests.incrementAndGet();
    }
    RpcContext.init(request);

    messageHandler.handleAsync(request)          // 单参契约，不传 Channel
            .handle((result, throwable) -> {      // 打包成 DefaultResponse
                DefaultResponse response;
                if (throwable != null) {
                    log.error("Failed to process request: {}", RpcUtils.toString(request), throwable);
                    response = new DefaultResponse();
                    response.setThrowable(new RuntimeException(
                            "process request failed: " + throwable.getMessage(), throwable));
                } else if (result instanceof DefaultResponse dr) {
                    response = dr;
                } else if (result instanceof Response r) {
                    response = new DefaultResponse(r);
                } else {
                    response = new DefaultResponse(result);
                }
                response.setRequestId(request.getRequestId());
                response.setProcessTime(System.currentTimeMillis() - processStartTime);
                return response;
            })
            .thenAccept(response -> sendResponse(ctx, response))  // 写帧挂在 thenAccept
            .exceptionally(e -> {
                log.error("Failed to send response: requestId={}", request.getRequestId(), e);
                return null;
            })
            .whenComplete((v, e) -> {              // 收尾：释放在途计数、销毁上下文
                if (inflightRequests != null) {
                    inflightRequests.decrementAndGet();
                }
                RpcContext.destroy();
            });
}
```

`handleAsync` 返回 `CompletableFuture`，处理链是 `.handle(...)`（打包 `DefaultResponse`）→ `.thenAccept(response -> sendResponse(ctx, response))`：响应编码和发送挂在 `thenAccept` 上，只有 future 完成时才执行，可能在业务线程池、也可能在 event loop，取决于业务方法是同步还是异步。（末尾的 `.whenComplete` 只做收尾——递减 `inflightRequests`、销毁 `RpcContext`，不参与写帧。）

**IO 线程不等待**。`processRequest` 方法本身在调用 `handleAsync`、注册完整条链后立即返回，Netty event loop 线程立刻去处理下一个事件。响应写回发生在 `thenAccept` 的回调里——这个回调可能在另一个线程上执行，但这没关系，`sendResponse` 里的 `ctx.channel().writeAndFlush(buf)` 是线程安全的（Netty 会自动调度到 event loop 执行实际写操作）。

服务端线程池的集成也值得看。`channelRead` 里，请求先提交到 `serverExecutor` 业务线程池，再调 `processRequest`：

```java
public void channelRead(ChannelHandlerContext ctx, Object msg) {
    if (msg instanceof DecodedFrame frame) {
        try {
            // 排水闸门：stopAccept() 清掉 accepting 后，旧连接上的新请求就地拒（无 GOAWAY 可迁移）
            if (frame.isRequest() && accepting != null && !accepting.get()) {
                sendResponse(ctx, RpcUtils.buildErrorResponse(frame.requestId(),
                        new JawsServiceException("request rejected by server shutdown: ...",
                                JawsErrorCode.SERVICE_SHUTDOWN)));
                return;
            }
            if (serverExecutor != null) {
                try {
                    frame.body().retain();   // 为异步派发 retain；pipeline 在本方法返回后可能释放
                    serverExecutor.execute(() -> {
                        try {
                            processFrame(ctx, frame);
                        } finally {
                            frame.body().release();
                        }
                    });
                } catch (RejectedExecutionException rejectException) {
                    frame.body().release();
                    // 池满：回 SERVICE_REJECT 让客户端 failover，而不是干等超时
                    sendResponse(ctx, RpcUtils.buildErrorResponse(frame.requestId(),
                            new JawsServiceException("request rejected by server due to full thread pool: ...",
                                    JawsErrorCode.SERVICE_REJECT)));
                }
            } else {
                processFrame(ctx, frame);
            }
        } finally {
            frame.body().release();   // 释放 decoder readRetainedSlice 那一手
        }
    }
}
```

线程池满时直接回 `SERVICE_REJECT` 错误响应、不排队不等待（优雅停机排水期则由 `accepting` 闸门先挡下、回 `SERVICE_SHUTDOWN`）——这和 Dubbo 的 `RejectedExecutionException` 处理策略一致。`inflightRequests`（排水期的在途计数）与 `accepting`（排水闸门）都是构造注入、客户端侧为 null。但 jaws 更简洁的地方在于：即使请求进了线程池，`processRequest` 里的 `handleAsync` + `thenAccept` 链也保证了**线程池线程不会被阻塞等待业务完成**——如果业务方法返回 `CompletableFuture`（比如 store 的挂起 pull），线程池线程在 `handleAsync` 返回后就释放了，`thenAccept` 回调在 CompletableFuture 完成的那条线程上执行写回。

## 6. 消费端响应回调：DefaultResponseFuture 与超时调度

请求从消费端发出后，响应在 Netty event loop 上异步到达。[NettyClient](https://github.com/javahongxi/jaws/blob/main/jaws-core/src/main/java/org/hongxi/jaws/transport/netty/NettyClient.java) 在初始化 pipeline 时注册了一个 lambda 作为消息处理器：

```java
pipeline.addLast("handler", new NettyChannelHandler((Object message) -> {
    Response response = (Response) message;
    ResponseFuture responseFuture = NettyClient.this.removeCallback(response.getRequestId());

    if (responseFuture == null) {
        log.warn("received response, but no responseFuture found, requestId={}",
                response.getRequestId());
        return CompletableFuture.completedFuture(null);
    }
    if (response.getThrowable() != null) {
        // Drop the connection before releasing the waiter, so a caller
        // that observes the refusal also observes a transport that has
        // already moved on rather than racing the close.
        Throwable refusal = response.getThrowable();
        dropConnectionIfPeerShuttingDown(refusal, ch);
        responseFuture.onFailure(response);
    } else {
        responseFuture.onSuccess(response);
    }
    return CompletableFuture.completedFuture(null);
}));
```

失败分支里多了一步 `dropConnectionIfPeerShuttingDown`：如果对端因为正在优雅停机而拒绝了请求（错误码 `SERVICE_SHUTDOWN`），就主动关掉这条连接。jaws 二进制协议没有 GOAWAY，拒绝响应是这条连接已经终结的唯一信号——不关的话，后续每次调用都要白付一次到注定拒绝的节点的往返。先断连再释放等待者，保证观察到拒绝的调用方看到的传输层已经向前走了；关掉连接后，下一次 `request()` 自然走上已有的传输层重连路径，也给了刷新后的地址列表被应用的机会。

`removeCallback` 按 `requestId` 从 `callbackMap` 中找到对应的 `DefaultResponseFuture`，调 `onSuccess` 或 `onFailure` 完成它。`DefaultResponseFuture` 继承 `CompletableFuture<Response>`，`onSuccess`/`onFailure` 就是 `complete()`/`completeExceptionally()`——要么唤醒阻塞在 `getValue()`（内部是 `get()`）里的线程，要么就地执行挂在 future 上的 `whenComplete` 回调。

超时调度在 [AbstractClient](https://github.com/javahongxi/jaws/blob/main/jaws-core/src/main/java/org/hongxi/jaws/transport/AbstractClient.java) 里统一管理：

```java
private static final ScheduledExecutorService timeoutTimer =
        new ScheduledThreadPoolExecutor(1,
                new DefaultThreadFactory("jaws-client-timeout", true));
// removeOnCancelPolicy: cancellation is an O(log n) heap delete with no
// cancelled-entry garbage — HashedWheelTimer's bucket-list Timeout.remove()
// was measured at ~10% CPU under load
static {
    ((ScheduledThreadPoolExecutor) timeoutTimer).setRemoveOnCancelPolicy(true);
}

public void registerCallback(long requestId, ResponseFuture responseFuture) {
    if (callbackMap.size() >= MAX_INFLIGHT_REQUESTS) {
        throw new JawsServiceException("exceeded max concurrent requests, rejected");
    }
    callbackMap.put(requestId, responseFuture);

    int timeout = responseFuture.getTimeout();
    if (timeout > 0) {
        ScheduledFuture<?> timerTimeout = timeoutTimer.schedule(() -> {
            ResponseFuture future = callbackMap.remove(requestId);
            if (future != null) {
                timeoutMap.remove(requestId);
                future.cancel("request timed out after " + timeout + "ms",
                        JawsErrorCode.SERVICE_TIMEOUT);
            }
        }, timeout, TimeUnit.MILLISECONDS);
        timeoutMap.put(requestId, timerTimeout);
    }
}

public ResponseFuture removeCallback(long requestId) {
    ScheduledFuture<?> timeout = timeoutMap.remove(requestId);
    if (timeout != null) {
        timeout.cancel(false);  // removeOnCancelPolicy: O(log n) 堆删除，不留垃圾
    }
    return callbackMap.remove(requestId);
}
```

三个设计点：

**ScheduledThreadPoolExecutor + removeOnCancelPolicy，而不是 HashedWheelTimer**。这是一次被实测推翻的选型：早期用的是时间轮（插入 O(1)，看似更适合成千上万的在途请求），但负载下实测时间轮桶链表上的 `Timeout.remove()` 消耗约 10% CPU——RPC 超时任务的主流命运不是到期触发，而是响应正常到达后被 `removeCallback` 取消，**取消才是热路径**。换成单线程 `ScheduledThreadPoolExecutor` 并开 `setRemoveOnCancelPolicy(true)`，取消是 O(log n) 堆删除且当场移除条目，不留 cancelled 垃圾（默认策略下被取消的任务会留在队列里直到到期才清）。教训是：**选调度器要看真实操作混合比，而不是单看插入复杂度**。

**回调移除的三种触发**。注释写得很清楚：`response received / timeout task cancels / close()`。三者共享同一个不变量——`removeCallback` 是幂等的，`ConcurrentMap.remove` 保证只有一个触发者能拿到 Future 并完成它。

**过载保护**。`MAX_INFLIGHT_REQUESTS = 20000`，超过直接拒绝，防 OOM。这个保护必须在基类做——TCP 和 HTTP/2 两个客户端共享同一套记账逻辑，放在基类是最不容易漏的位置。

### 6.1 结果如何往上传：数据交接与执行权交接

`onSuccess` 只是把结果写进 future，真正值得拆的是：**结果如何从 IO 线程传到用户代码**。这里要区分两个经常被混在一起的概念：

- **数据交接**：结果值跨线程可见。future 是堆上的共享对象，`complete(response)` 对内部 result 字段的 volatile 写与后续读构成 happens-before，任何线程之后读到的都是完整结果。
- **执行权交接**：后续代码换一个线程继续执行——唤醒一个阻塞的线程，或把回调提交到另一个线程池。

先澄清 `callbackMap` 的角色：**它本身不传结果，它解决的是认领问题（correlation）**。一条共享连接多路复用了大量并发请求，响应乱序到达，只能靠帧里的 `requestId` 反查「这个响应属于哪次调用」。所以必须**先注册后发送**——响应可能在写完成之前就回来。真正的结果传递靠 `DefaultResponseFuture` 的 `complete()`。请求线程「持有 future」只是持有一个引用，不代表独占所有权：请求线程、IO 线程、超时线程摸的是同一个对象。

结果从传输层往上传的完整链路，以 Cluster 层的同步等待为分水岭：

```
Netty IO 线程                               │  业务线程
────────────────────────────────────────────┼─────────────────────────
NettyChannelHandler → removeCallback        │
  → onSuccess → complete(response)          │
  → AbstractReference 统计 whenComplete      │
  → Filter 链 whenComplete                   │
  → Cluster.callAsync exceptionally         │
        │                                   │
        └── join()/get() 唤醒 ──────────────→ Cluster.call 返回 Response
                                            → ReferenceInvoker.getValue()
                                            → 用户代码拿到返回值
```

**同步路径：执行权交接必然发生，交接点由框架写死。** Cluster 层是同步分水岭——`FilterReferenceWrapper.call()` 对 filter 返回的 future 调 `.join()`，请求线程 park 在这里；IO 线程 `complete()` 时 unpark 它，后续代码（Cluster 容错判断、代理返回、用户代码）换回请求线程执行。

这里用 `join()` 而不是 `get()` 是有意为之：`get()` 是 `Future` 接口的老方法，抛受检的 `InterruptedException`/`ExecutionException`，会污染方法签名、在 lambda 里尤其碍事；`join()` 抛非受检的 `CompletionException`（`getCause()` 同样是原始业务异常），一行搞定。代价是 `join()` 不响应中断、也没有超时重载——需要可中断等待或超时控制时才用 `get()`。

**异步路径：框架内只传数据，不交接执行权。** 请求线程注册完回调就走了（甚至可能已经结束），IO 线程 `complete()` 之后**自己把回调链顺序跑完**——Reference 统计、Filter 组合、Cluster 的 `exceptionally`，直到 `ReferenceInvoker.invokeAsync` 里 `resultFuture.complete(value)` 完成用户的 future。整条链是 IO 线程上顺序执行的方法调用，没有任何线程被唤醒，没有任何代码换线程执行。

那执行权交接在哪？推迟到了用户侧，取决于用户怎么消费这个 future：

| 消费方式                               | 后续代码跑在哪                  | 有无执行权交接 |
|----------------------------------------|---------------------------------|----------------|
| 完成前注册 `whenComplete`/`thenAccept` | IO 线程（完成线程就地执行回调） | 无             |
| 完成后才注册回调                       | 注册线程                        | 隐式交接       |
| 在自己线程上 `join()`/`get()`          | 阻塞的用户线程被唤醒            | 显式交接       |
| `thenApplyAsync(fn, executor)`         | 指定线程池                      | 显式交接       |

注意第二行：`CompletableFuture` 的回调由「完成线程」或「注册线程」执行，取决于完成和注册谁先谁后——这是一个容易被忽略的不确定性。

两个推论：

1. **异步省掉的不是数据交接，而是「一个线程阻塞等待 + 一次线程唤醒/切换」的开销**。两条路的数据交接机制完全相同，都是 `complete()` 写 result 字段；区别只在完成之后——是唤醒一个等着的线程（同步），还是就地执行挂着的回调（异步）。
2. **异步路径反而更要小心 IO 线程阻塞**：完成前注册的用户回调直接跑在 event loop 上，里面一个 `join()` 或慢逻辑就卡住这条连接上所有多路复用的请求。这是 §5 服务端零阻塞原则在消费端的镜像。

最后别忘了第三个竞争者：超时线程（上面的 `jaws-client-timeout` 调度线程）也会尝试完成同一个 future。`ConcurrentMap.remove()` 的原子性保证响应、超时、`close()` 三方只有一方能认领成功——认领失败方连碰都不该碰，这就是 `removeCallback` 注释里 "atomically claim" 的含义。

### 6.2 请求方向的交接：编码在业务线程，写投递任务队列

§6.1 拆的是回程（IO → 业务），去程（业务 → IO）的交接机制完全不同：**不是 future，而是 Netty 的任务队列**。

先看线程前提：所有 `NettyClient` 共享一个静态 `NioEventLoopGroup`（daemon 线程），每条连接注册时绑定到组里**一个固定的 EventLoop 线程**，终其一生这条连接的 IO 事件与 pipeline 执行都只在这一个线程上。这是 Netty 的串行化设计，也是"跨线程写必须投递任务"的根源。

`NettyClient.request()` 里，`writeAndFlush` 之前的所有工作都在业务线程上：

```java
// NettyClient.request() —— 以下全部在业务线程执行
DefaultResponseFuture responseFuture = new DefaultResponseFuture(request, timeout);
registerCallback(request.getRequestId(), responseFuture);  // 先注册后发送（§6.1）

ByteBuf buf = ch.alloc().buffer();
JawsCodec.encode(request, buf);                            // 编码也在业务线程

ch.writeAndFlush(buf).addListener(...);                    // 投递写任务，立即返回
return responseFuture;
```

两个值得注意的点：

**编码不占 IO 线程**。jaws 没有把编码器放进 outbound pipeline，而是业务线程自己编好、把成品 `ByteBuf` 交出去——序列化开销可能不小，留在业务线程就不占 EventLoop。

**writeAndFlush 是交接点**。Netty 内部（`AbstractChannelHandlerContext.write`）判断调用者是否就是这条连接的 EventLoop 线程：是则直接走 pipeline（请求场景几乎不会命中）；否则把写操作包装成 WriteTask 投递到该 EventLoop 的 MPSC 任务队列，必要时 wakeup 正阻塞在 select 上的 IO 线程，然后立即返回 `ChannelFuture`。EventLoop 线程随后取出任务，走 outbound pipeline → `ChannelOutboundBuffer` → flush 到 socket（一次写不完就注册 `OP_WRITE` 等可写事件继续）。`ByteBuf` 随任务过队，队列的 offer/poll 建立 happens-before，业务线程写好的字节对 IO 线程完整可见；引用计数的释放责任也一并移交——IO 线程写完负责 release。

写结果的通知是反方向的交接，机制回到 future：`writeAndFlush` 返回的 `ChannelFuture` 上挂的 listener 在 IO 线程回调——**写成功**才给 `responseFuture` 挂 `whenComplete` 做熔断计数（与写失败分支的 `incrErrorCount` 互斥，避免重复计数）；**写失败**则 `removeCallback` 原子认领 + `onFailure` 完成 future，阻塞在 `join()` 的业务线程立刻拿到错误，不用干等超时。

两个方向对照：

|              | 请求方向（业务 → IO）                 | 响应方向（IO → 业务）                          |
|--------------|---------------------------------------|------------------------------------------------|
| 交接载体     | EventLoop 的 MPSC 任务队列            | `CompletableFuture.complete()`                 |
| 交出去的东西 | WriteTask + ByteBuf                   | Response 结果值                                |
| 执行权       | 业务线程投完任务即走，IO 线程执行写   | 同步：unpark 业务线程；异步：IO 线程就地跑回调 |
| 完成通知     | ChannelFuture listener（IO 线程回调） | whenComplete 回调链 / 唤醒 join                |

一句话：**去程是"投递任务"，回程是"完成 future"**。去程业务线程不等待——这正是 §0 里那次 +34% 异步化改造的点：原来对 `writeAndFlush` 的 future 调 `awaitUninterruptibly`，业务线程先等字节落 socket 再等响应，阻塞两次；改成投完即走后才挣来那笔跃迁。

### 6.3 收敛层的分野：`call()` 里 join 塌缩、`callStream()` 透传不收敛

§6.1 把 Cluster 称作"同步分水岭"，那这条分水岭到底落在哪一行？§1 已讲过 jaws 协议的消费端代理按方法返回类型把调用分成三条道——同步、`CompletableFuture` 异步、`StreamSource` 流式，三条道走的是同一套 Cluster / Filter / Reference 收敛层。把它们各自在收敛层的结局并排，分野就显形了。

**先划清一个易误读点**：分野不是"同步 IO vs 异步 IO"。三种模式的 IO 全都异步——`callAsync` 发出即返回尚未完成的 future，`callStream` 发出即返回一个 `StreamSource`，没有哪一种在 IO 线程上同步等字节。真正的分野是**收敛层要不要把这个"未完成载体"等成一个确定的返回值**：

- **同步 unary（`invoke()` → `cluster.call()`）**：Cluster 经 LoadBalance 选出的 reference 其实是 filter 链包装出来的 `FilterReferenceWrapper`，它的 `call()` 末尾对 filter 返回的 `CompletableFuture<Response>` 调 `.join()`——这一刀就是塌缩点，异步 future 被拉平成确定 `Response`，往上 Cluster 的同步 for 循环、代理返回业务值都站在"已经同步"的世界里。（若 filter 被动态关闭、`call()` 直连裸 reference，塌缩点退到 `AbstractReference.call()` 里那句 `response instanceof DefaultResponseFuture → new DefaultResponse(response)`——语义不变，都是"等 pending future 完成"。）
- **异步 unary（`invokeAsync()` → `cluster.callAsync()`）**：`FilterReferenceWrapper.callAsync()` 直接返回 `filter.filter(...)`、**不 join**；下游 `AbstractReference.callAsync()` 也只挂 `whenComplete` 做统计、链式回传。这条路上没有任何塌缩点，future 一路裸奔到业务代码手里——这才是端到端异步。
- **流式（`invokeStream()` → `cluster.callStream()`）**：`FilterReferenceWrapper.callStream()` 只是 `return original.callStream(...)`，把 `StreamSource` 原样透传，同样不 join、不物化。响应项何时到、逐条跑在哪条线程（IO 线程就地投递），交给用户 `subscribe` 的回调，框架不代为"等齐"。

三者并排：

| 返回类型              | Cluster 入口   | 收敛层动作                           | 有无塌缩点                |
|-----------------------|----------------|--------------------------------------|---------------------------|
| 同步值（如 `String`） | `call()`       | 末尾 `.join()`（或 `call()` 内物化） | **有**：future → Response |
| `CompletableFuture`   | `callAsync()`  | 直接返回 future                      | 无：透传到用户            |
| `StreamSource`        | `callStream()` | 直接返回 Source                      | 无：透传到用户            |

于是"同步 vs 异步"的消费端分野，精确到代码就是**那一次 `.join()` / 物化**：走 `call()` 的 unary 在收敛层把异步拉平成同步值，走 `callAsync()` / `callStream()` 的把"未完成"原样交给上层。`call()` 与 `callStream()` 的差别从来不是"底层 IO 同步还是异步"，而是"要不要替调用方在 Reference / Filter 层等出一个确定的返回值"。也正因如此，这三条道是否都可达，取决于接口被允许声明哪些返回类型——jaws 协议三种返回类型都能写，三条路全通。

### 6.4 回程解码全在 IO 线程：机制、取舍与影响边界

§6.1 讲的是"结果如何从 IO 线程传到用户代码"，但漏了它的前置一环：**响应帧的 body 是谁解的**。答案与 §5 的服务端恰好相反——服务端 body 解码在业务线程，客户端 body 解码**全在 event loop 上**。

根源是构造注入的差别。[NettyServer](https://github.com/javahongxi/jaws/blob/main/jaws-core/src/main/java/org/hongxi/jaws/transport/netty/NettyServer.java) 用四参构造把 `serverExecutor` 注入 `NettyChannelHandler`，`channelRead` 走 §5 贴过的 `serverExecutor.execute(...)` 分支；而 [NettyClient](https://github.com/javahongxi/jaws/blob/main/jaws-core/src/main/java/org/hongxi/jaws/transport/netty/NettyClient.java) 用的是单参构造 `new NettyChannelHandler(messageHandler)`，`serverExecutor` 保持 `null`，于是走 `else` 分支直接 `processFrame(ctx, frame)`。同一条 `NettyChannelHandler` 代码，两个角色、两种线程归属。

于是消费端 event loop 上完整跑完这条回程：

```
NettyDecoder.decode()        切帧 + 解析 16 字节头（magic/version/flag/requestId/bodyLength）
                             心跳帧就地丢弃；超长帧就地拒（仅请求帧回错误响应，响应帧只 drain 跳过）
  → in.readRetainedSlice()   body 零拷贝切片，不拷贝、不解析
  → processFrame()
      → JawsCodec.decodeBody()   ★ 反序列化响应体（processTime / 结果类名 / 结果对象或异常）
      → messageHandler（NettyClient 的 lambda）
          → removeCallback(requestId)
          → responseFuture.onSuccess(response) → complete()
```

对照两个方向（§6.2 的去程并排看）：**去程编码在业务线程，回程解码在 IO 线程**，这条链路天生不对称。去程把序列化留在业务线程是明确的收益——请求参数序列化开销不小，且业务线程本来就在场；回程则相反，见下。

**为什么客户端不卸载：这不是缺失，是没有可卸载的地方。** `serverExecutor` 是服务端概念（业务线程池承接 provider 的业务方法），客户端 handler 根本不注入它——消费端没有"业务线程池"这一层，回程的终点要么是唤醒一个已 park 的请求线程，要么是就地跑用户回调（§6.1 表格）。同步调用占绝大多数时，业务线程此刻正 park 在 `FilterReferenceWrapper.call()` 的 `.join()`（或 `AbstractReference.call()` 里 `new DefaultResponse(response)` → `getValue()` → `get()`）上，IO 线程上的后续工作只剩"反序列化 + unpark 一次"——此时若为解码再 hop 一次，等于给**每一次**调用的回程白加一次线程切换与排队延迟。§9 的 store 实测是现成的反证：那边为了不让取数 + 编码 + 写帧压在 reput 命脉线程上，**主动加回**了一次 hop 到 `StoreWakeup` 池，代价被明确记为"多一次线程 hop"——hop 从来不是免费的，在短调用的回程上尤其不划算。

**影响边界。** 判断"IO 线程解码有没有害"，看的不是它占不占 IO 线程，而是占多久、影响面多大：

| 场景                                                        | 影响                                                | 判定                   |
|-------------------------------------------------------------|-----------------------------------------------------|------------------------|
| 响应体几 KB、序列化轻（fastjson2 / hessian2）、同步调用为主 | IO 线程只多一次反序列化 + 一次 unpark，无排队无切换 | **可忽略**，且是最优解 |
| 大响应体（列表 / 文件 / 大对象图）                          | 反序列化期间该 event loop 被独占                    | **不可忽略**，见下     |
| 异步接口后接重回调                                          | 解码与回调同线程，链路叠加                          | **不可忽略**，见下     |
| 连接数远大于 loop 线程数                                    | 上述两条被放大                                      | 叠加放大               |

两个真正需要警惕的放大点：

1. **大 body 反序列化独占 event loop。** 所有 `NettyClient` 共享一个静态 `NioEventLoopGroup`（默认线程数 = CPU 核数 × 2），每条连接注册时固定绑定到其中一个 EventLoop 线程（§6.2），而一个 loop 通常承载多条连接。某条连接返回几十 MB 的响应，解析期间**同 loop 上其他连接的读写全部停摆**。伤害形态是尾延迟毛刺而非整体吞吐下降——因为被卡住的是同组连接的偶发请求，分位值上表现为 P99.9 抬升而 Avg 几乎不动（归因方法见 [tail-latency.md](../performance/tail-latency.md)）。
2. **解码与回调同线程，链路更长。** §6.1 推论 2 已经警告"完成前注册的用户回调直接跑在 event loop 上"，现在解码也在同一条线程上，等于**从反序列化到用户回调全在一条线程上顺序跑完**，可被用户代码卡住的面比只跑回调更大。异步接口后面接一个慢逻辑或一次 `join()`，卡住的就是这条 loop 上所有多路复用的请求——这是 §5 服务端零阻塞原则在消费端的镜像，只是消费端多背了一层解码开销。

**处置口径（记档，当前不动代码）。** 现状保持：客户端回程不卸载，编码留在业务线程、解码留在 IO 线程。只有命中"大响应体 + 高并发 + 小核数"组合，或在 `jaws-netty-client` 线程的 JFR / jstack 采样里看到反序列化帧、用户回调帧占比明显时，才考虑给客户端加一个**默认关闭**的解码 / 回调 executor——默认关闭是硬要求，否则等于给绝大多数常规场景白加一次 hop。真要加，还要注意 §6.1 表格第二行那条不确定性依然存在：回调由"完成线程"还是"注册线程"执行取决于完成与注册的先后，卸载后照样成立。

## 7. 容错层：FailbackRegistry 异步重试

异步不仅体现在单次调用上，也体现在容错上——但 jaws 把"异步重试"收敛到了**注册中心层**这一处。`FailbackRegistry` 是所有具体注册中心（ZooKeeper / Nacos）的基类，给 register/unregister/subscribe/unsubscribe 加了失败补偿语义：失败的操作入队，由一个后台守护线程按固定周期重试；发现（lookup）在注册中心不可达时降级到上一次成功的结果。

```java
// registry/FailbackRegistry.java —— 单线程守护重试 + 失败集合 + 发现降级缓存
private static final ScheduledExecutorService retryExecutor =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "jaws-registry-failback-retry");
            t.setDaemon(true);
            return t;
        });
private final Set<URL> failedRegistered = ConcurrentHashMap.newKeySet();
private final ConcurrentMap<URL, Set<NotifyListener>> failedSubscribed = new ConcurrentHashMap<>();
/** Last successful discovery result per service URL, used as fallback when the registry is unreachable. */
private final ConcurrentMap<URL, List<URL>> discoveryCache = new ConcurrentHashMap<>();
```

构造时按 `RETRY_PERIOD` 起一个 `scheduleAtFixedRate(this::retry, ...)`；`register()` 失败就把 URL 塞进 `failedRegistered` 交给后台重试，调用方不阻塞——适合"注册最终会成功、但不该拖慢这一次业务调用"的场景。

> 注：集群层曾有一个 Dubbo 式的 `FailbackCluster`（调用失败入队、后台定时重投），已随 commit `913f799a` 移除——failover/failfast 改持 `callAsync` 后，异步重试统一收敛到 registry 层这一处，避免在调用热路径上再养一个后台队列。所以 jaws 的"容错异步"是**注册补偿**级别的，不是**调用重投**级别的。

## 8. 全链路数据流：一次异步调用的一生

把七层串起来，一次异步 RPC 调用的完整数据流：

```
Consumer 业务线程
  │
  ├─ 1. ReferenceInvocationHandler.invoke()
  │     检测返回类型为 CompletableFuture → invokeAsync()
  │     创建 CompletableFuture<Object> resultFuture
  │     调 cluster.callAsync(request) → 返回 CompletableFuture（未完成）
  │     注册 whenComplete → 桥接到 resultFuture
  │     立即返回 resultFuture 给业务代码
  │
  ├─ 2. NettyClient.channel.request()
  │     编码请求 → ByteBuf → Netty writeAndFlush
  │     registerCallback(requestId, responseFuture) + 超时调度
  │
  ╰──── 网络传输 ────→

Server Netty Event Loop
  │
  ├─ 3. NettyChannelHandler.channelRead()
  │     提交到 serverExecutor 业务线程池
  │
  ├─ 4. processRequest()
  │     messageHandler.handleAsync(request)
  │       → ProviderMessageHandler → NormalRequestHandler
  │         → provider.callAsync(request)
  │           → DefaultProvider.invoke(request)
  │             → method.invoke(ref, args)
  │             → 如果返回 CompletableFuture → .orTimeout().handle()
  │             → 如果返回普通值 → completedFuture(response)
  │     .handle(...) → .thenAccept(response -> sendResponse(ctx, response))  // 编码响应 → writeAndFlush
  │       .whenComplete((v, e) -> { inflightRequests.decrementAndGet(); RpcContext.destroy(); })
  │
  ╰──── 网络传输 ────→

Consumer Netty Event Loop
  │
  ├─ 5. NettyChannelHandler.processFrame()
  │     解码响应 → messageHandler.handleAsync(response)
  │       → lambda: removeCallback(requestId)
  │         → responseFuture.onSuccess(response)
  │           → complete(response) 唤醒阻塞线程 / 就地执行回调
  │
  ├─ 6. whenComplete 回调链（Reference 统计 → Filter → Cluster）
  │     resultFuture.complete(response.getValue())
  │
  ╰─ Consumer 业务线程
       CompletableFuture 完成
       .thenApply / .whenComplete 回调执行
```

七层之间，**没有任何一层在 IO 线程上执行 `.get()` 或 `.join()`**。同步等待只发生在消费端业务线程主动调 `future.get()` 的场景——但异步模式下，业务代码拿到的是 `CompletableFuture`，根本不需要 `get()`。（消费端 `cluster.call` 与 Provider 端 handler 外层都已织入 Filter 链，见 §2。）

## 9. 真实验证件：jaws-store 的挂起场景把异步逼到极限

前八层讲的是机制，但机制在短调用里其实**验不出真伪**——业务方法几毫秒就返回，future 在 `handleAsync` 往回传的路上早就完成了，§5 的 `whenComplete` 立即触发，你分不清框架是真异步、还是每层同步返回只是签名长得像异步。jaws-store 的长轮询挂起（[store.md](../store/store.md) §4.6）是这条异步链最硬的实战检验：它让一个请求**实实在在悬最多 15 秒**，逼着 §1–§5 的每一层都必须"完成前先松手"，任何一层偷偷 `.get()`/`.join()` 都会当场露馅。

**它逼出的第一件事：worker 必须被释放，否则挂起就是自我 denial-of-service**。[MessageStore.getMessageAsync](https://github.com/javahongxi/jaws/blob/main/jaws-store/src/main/java/org/hongxi/jaws/store/MessageStore.java) 空读时把请求挂进 hold 表、`return` 一个尚未完成的 future，这个 future 原样穿过 §3 的 `handleAsync` → §4 的 `DefaultProvider.invoke`（命中 `value instanceof CompletableFuture` 分支，`.orTimeout(25s).handle(...)`）→ §5 的 `NettyChannelHandler.processRequest`，最后 `sendResponse` 挂在它的下游回调上。因为写响应是回调、不是顺序执行的下一行，§5 那个 `serverExecutor` worker 在注册完回调、`processRequest` 返回后就回池了。**反过来想**：只要 Provider 链上任一层改成同步等结果，一个挂起 pull 就会钉住一个 worker 整整 15 秒；broker 的派发池是 `min=max=200`（[store.md](../store/store.md) §8 的定容），200 个并发空轮询就能把池 100% 占满、后续请求全被 `EagerThreadPoolExecutor` 的准入门槛拒掉——这正是 [store.md](../store/store.md) §8 冷启动吃满池（`40002 full thread pool`）的同款形状，只不过那里的持锁者是写线程卡在 `putMessageLock` 上，这里的持锁者会是等 future 的读线程。挂起场景能同时挂很多 pull 而不炸池，本身就是"六层无一处阻塞"的实证。

**它逼出的第二件事：跨线程完成要正确，而"谁来完成"决定了谁为写回买单**。请求登记在 `serverExecutor` worker 上，可 future 最终是被另一条线程 `complete` 的——唤醒由 reput 线程（[ReputMessageService](https://github.com/javahongxi/jaws/blob/main/jaws-store/src/main/java/org/hongxi/jaws/store/ReputMessageService.java) 建完 CQ 索引后调 `notifyMessageArrive`）或 `StoreHoldScan` 超时兜底线程（[PullRequestHoldService](https://github.com/javahongxi/jaws/blob/main/jaws-store/src/main/java/org/hongxi/jaws/store/PullRequestHoldService.java)）触发。§6.1 表格第一行的机制在这里正好成了一枚可用的旋钮：**谁调 `complete`，下游那条 `handle/thenAccept` 编码写回链就在谁身上就地跑**。把 `complete` 从派发线程摘出去、交给一条专用 `StoreWakeup` 池去调（见下文"取舍"其一），响应编码与 `writeAndFlush` 就随之一并搬离 reput。链路能这么缝的前提，仍是 store 端契约七个方法全返回 `CompletableFuture`（§8 数据流的最右列），把"发现新消息的人"和"持有响应的人"用同一个 future 连起来。

**它逼出的第三件事：消费端也不占线程，闭环才成立**。回程到消费端，[StoreConsumer](https://github.com/javahongxi/jaws/blob/main/jaws-store/src/main/java/org/hongxi/jaws/store/client/StoreConsumer.java) 的泵是 `pullAsync(...).whenComplete(onPullResult)`——发出即返回、回调里再装填下一轮，泵线程（`pumpExecutor`）在这 15 秒里同样没有 park。于是端到端**两侧都没有任何线程为一次挂起而被按住**：这才是 [store.md](../store/store.md) §4.3 那句"延迟趋近 push、成本趋近 pull"能同时成立的根因——不是靠多开线程扛住挂起，而是挂起本身不耗电。

**连优雅停机都被它验到**。一个"按设计比客户端活得久、且对端断连永远不会触发服务端完成"的挂起 future，是全链路异步最容易被排水拖死的边角。[StoreBroker](https://github.com/javahongxi/jaws/blob/main/jaws-store/src/main/java/org/hongxi/jaws/store/StoreBroker.java) 的关机会在 `unexport()` 优雅排水之前先调 `releaseHeldPulls()`，把 hold 表里的挂起 pull 以当前空读就地 `complete` 掉——走的就是上面同一条完成链，让排水不必为一个对端早已消失的请求干等满挂起窗口。

两处诚实的取舍（其一已从"代价转移"改成"实测后卸掉"，其二是不可消除的边角）：其一，`complete` 沿 §6.1 那条链会就地跑一次取数 + 编码 + `writeAndFlush`——谁触发唤醒，谁就得为它买单，而 reput 恰恰是最不该被拖累的派发线程。我们**给 `wakeup` 加了按触发来源计数、并标记是否跑在 `StoreReput` 上的探针**去实测：闭环下每次到达的唤醒 100% 落在派发线程，且耗时随消费者组数×消息体线性增长；开环（写者不等唤醒、让到达压过派发）下，"多组同订 + 大消息体"把 reput 峰值滞后抬到同等"短轮询对照组"（同样的泵数、同样的写入量，只把读放回调用线程之外）的数倍。结论是这次"省一跳"在挂起路径上并不划算，于是**反转决策、向 RocketMQ 的 `executeRequestWhenWakeup` 看齐**：`wakeup` 只做 CAS + 出表 + 把 `() -> future.complete(getMessage(...))` 投给一条专用 `StoreWakeup` 池，取数、编码、`writeAndFlush` 全在池线程跑，reput 只管"叫醒"。复跑探针后 `StoreReput` 上的唤醒数塌到 0，开环峰值滞后回落到短轮询对照组水平——代价从"压在命脉线程上"变成"多一次线程 hop"，这正是 §6.1 一度宣称省掉、此刻在挂起路径上主动换回来的那一跳。仍有两个性质值得钉死，它们解释了为什么这笔开销非治不可。**热尾上界**：挂起只在 `getMessageAsync` 读到 `NO_NEW_MSG` 时发生，而 `NO_NEW_MSG` 要求 `offset == maxOffset`——落后即 `FOUND`、越界即 `OFFSET_ILLEGAL`，都不进 hold 表，故被唤醒那次读必落在刚 append 的尾部 ≤`maxCount` 条、页铁定热，冷盘 page fault 是被结构性排除而非概率规避；压在 reput 上的从来是 CPU 与堆分配（body 解码进堆、响应序列化进 ByteBuf），不含 IO 或网络等待。**按消费者组扇出的放大系数**：hold 表按 `topic@queueId` 建键而**不含 group**，一条到达会把该队列上所有位点被越过的挂起 pull 逐个唤醒——G 个消费者组同订一个队列，就是一次到达扇出 G 轮「读批 + 解码 + 序列化」，且各组读各自位点、无法共享。最费的形状是「多组同订 + 大消息体 + 低流量」：批量摊薄失效，每条到达刚好叫醒全部等待者；不 offload 时这些会串行压在唯一的 reput 上，全局索引就绪水位随之滞后（所有 topic 的长轮询都晚醒），二阶效应是回收保护位点 `protectFromOffset`（＝reput 位点）原地不动、过期文件回收停住（[store.md](../store/store.md) §6.1）——这也是它值得一次 hop 来卸掉的原因。其二，这条链上唯一的同步兜底是 §4 的 `orTimeout(25s)` 看门狗，它不阻塞线程（定时器触发 `exceptionally`），但提醒你：全链路异步把"线程等待"换成了"注册回调 + 一个超时哨兵"，哨兵仍是活性保障所必需。换句话说，异步省掉的从来不是超时逻辑，而是那根 park 住的线程。

## 10. 与 RocketMQ 挂起-唤醒的对比：完成式回包 vs 重放式回包

§9 说挂起是全链路异步最硬的验证件——那不妨拿它的原型 RocketMQ 放到同一杆秤上称一次。两家的**出发点相同**：挂起期间不许 park 任何线程。RocketMQ 的 [挂起请求唤醒链路精读](../mq/rocketmq-挂起请求唤醒链路.md) §⑤ 收口第 1 条写得很清楚——"等待的实体是数据结构不是线程"，挂起 = `pullRequestTable` 里一个对象 + 一个晾着的 channel；jaws 的 [store.md](../store/store.md) §4.6 讲的是同一件事。**分歧在唤醒之后那一下：响应究竟怎么被写出去。**

**RocketMQ 在这一层没有"接口返回 future"的原语。** 它的 RPC 契约 `NettyRequestProcessor.processRequest(ctx, request)` 是**同步返回 `RemotingCommand`** 的签名——"这次调用是异步的"从没写进接口，框架也就没有 §4 那种 `value instanceof CompletableFuture` 的探测。它的异步散在两处：客户端发送是 `SendCallback` / `InvokeCallback` 回调对象（配 `responseTable` 按 opaque 对号、定时器扫超时），不是可 `thenCompose` 编排的 future；broker 侧"这发先不回"则靠 **`processRequest` 返回 null + 手动 hold 住 channel/request**。

于是同一个挂起场景，两家的唤醒路径长成两种形状（存储侧的这组对照 [store.md](../store/store.md) §4.6 已记，这里升到框架层）：

|                    | jaws（§9 的挂起 pull）                                                                                                                                  | RocketMQ 经典 pull 挂起                                                                                                                   |
|--------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------|
| 异步契约所在层     | 服务方法签名返回 `CompletableFuture`，框架探测并把响应串在其下游                                                                                        | 无签名级契约；散在客户端回调对象与 broker"返回 null"                                                                                      |
| "暂不回复"如何表达 | 交出 **incomplete future**，写响应已挂在它的下游 `thenAccept`                                                                                           | `processRequest` **返回 null**，手动把 request+channel 存进 hold 表                                                                       |
| 唤醒后如何回包     | `complete(...)` → 触发 future 下游那条已挂好的 `handle/thenAccept` 链跑一遍取数 + 编码 + `writeAndFlush`（§9 已把它从 reput 摘到专用 `StoreWakeup` 池） | `executeRequestWhenWakeup` → **重投 `pullMessageExecutor` 重跑一遍 `processRequest`**（`brokerAllowSuspend=false`）→ 手动 `writeResponse` |
| 唤醒时刻的线程成本 | 一次 hop 到 `StoreWakeup` 池，跑的是**已注册好的回调链**，不重跑业务逻辑                                                                                | 一次 hop 到 `pullMessageExecutor`，**重跑整条 `processRequest`** 再同步取数组包                                                           |

**分野一句话：RocketMQ 的"稍后写响应"是重放式的**——事件只负责"催"，消息本体和那次回包永远靠把原始请求重新投回线程池、再同步跑一遍 `processRequest` 拿返回值来兑现；**jaws 是完成式的**——回包早就作为 future 的下游回调挂好了，唤醒只是 `complete`，触发那条已挂好的链，既不重放业务逻辑，也不依赖 `processRequest` 的同步返回值。两者都省掉了"睡着的线程"，如今也都在唤醒点付一次**线程池 hop**——区别只在 hop 过去之后是"重跑整条 `processRequest`"（RocketMQ）还是"顺已挂好的回调链走一趟"（jaws）。这层 hop，jaws 一度想省掉：最早它让 reput 线程 `complete` 时就地把写帧跑完、零交接。但 §9 末"取舍"第一条实测发现，挂起路径上"就地"会把取数 + 编码 + 写帧的 CPU/堆开销按消费者组扇出串行压在唯一的派发线程上、拖慢全局可见性水位，于是**反转、向 RocketMQ 看齐**，把 `complete` 摘给专用 `StoreWakeup` 池。殊途同归后两家守的其实是同一条底线——派发线程 `ReputMessageService` 是全 broker 可见性的命脉，不该被一次拉取的取数与写帧卡住；只是 RocketMQ 用"重放请求"承接唤醒，jaws 用"重放一条已挂好的 future 回调链"承接，后者更轻，也不用再维护第二套同步 `processRequest` 形状。仍是两种各自自洽的权衡，不是谁对谁错。

需要如实补一句演进：**4.9 之后 RocketMQ 引入了可返回 `CompletableFuture<RemotingCommand>` 的异步 processor 变体，5.0 的 gRPC proxy 更是直接以 future / `Mono` 为一等契约**——在"返回 future、框架 `whenComplete` 写响应"这点上已和 jaws 同构。但**存储内核 + 长轮询挂起这条主干至今仍是"返回 null + 重放重跑"**，没改成"交出一个 held future、由 `complete` 驱动回包"。所以准确说法是：RocketMQ 的**传输边缘在向 future 契约收敛，挂起语义仍是重放式**；jaws 从接口签名一路组合到回包，挂起与短调用走的是同一套完成链，不必再维护第二套重放机制。

## 11. 与 Dubbo 异步模型的对比

Dubbo 的异步演进经历了三个阶段：

| 阶段           | 机制                                      | 问题                                                                  |
|----------------|-------------------------------------------|-----------------------------------------------------------------------|
| Dubbo 2.x      | `async=true` 配置 + `RpcResult` 包装      | 异步是配置项而不是类型系统的一部分，消费端需要额外配置                |
| Dubbo 3.x 早期 | `AsyncRpcResult` 返回 `CompletableFuture` | Provider 端全链路异步，但消费端仍需通过 `RpcContext.getFuture()` 获取 |
| Dubbo 3.x 成熟 | 接口方法返回 `CompletableFuture` 即异步   | 与 jaws 同构：方法签名即调用模式                                      |

jaws 直接跳到了最终形态：**消费端不需要任何配置或注解，接口方法的返回类型就是调用模式的声明**。这和 Dubbo 3.x 的最终方向一致，但 jaws 的实现路径更短——因为没有历史包袱。

Provider 端的差异更明显。Dubbo 的 `AsyncRpcResult` 是一个专门的类，内部持有 `CompletableFuture<Object>` 并处理同步/异步两种完成路径；jaws 的 `DefaultProvider.invoke()` 直接返回 `CompletableFuture<Response>`，不引入额外的包装类。**当 JDK 已经提供了足够好的异步原语时，框架应该直接使用它，而不是发明自己的**。

传输层方面，Dubbo 的 `ExchangeHandler.reply()` 返回 `CompletableFuture<Object>`，与 jaws 的 `MessageHandler.handleAsync()` 设计同构。两者都认识到：**传输层接口必须是异步的，否则上层异步会被 IO 线程的同步调用链打断**。

## 12. 写在最后：异步是一种架构决策，不是一个 API

回顾 jaws 的异步全链路，最深刻的体会是：**异步不是加一个 `async` 关键字或返回一个 `Future` 的事，它是一个贯穿消费端代理、Cluster 层、传输层、Provider 端、业务实现的架构决策**。任何一层用了同步模型，整条链路的异步就被打断。

jaws 的选择是：

- **消费端**：返回类型即调用模式，`CompletableFuture` = 异步，`StreamSource` = 流式，其余 = 同步
- **Filter 链**：`Filter.filter()` 返回 `CompletableFuture`，约定 `callAsync` + `thenApply`/`whenComplete` 组合，异步是接口硬契约
- **传输层**：`MessageHandler.handleAsync()` 是一等公民的异步契约
- **Provider 端**：`invoke()` 返回 `CompletableFuture<Response>`，自动适配同步/异步业务方法
- **IO 层**：`thenAccept` 写回响应，event loop 零阻塞
- **响应回调**：`DefaultResponseFuture` + `ScheduledThreadPoolExecutor` 超时调度（removeOnCancel），传输无关
- **容错层**：`FailbackRegistry` 注册补偿异步重试（集群层 `FailbackCluster` 已移除，异步重试收敛到 registry 层）

七层，每层都是异步的，所以全链路才是异步的。

> jaws 源码：[github.com/javahongxi/jaws](https://github.com/javahongxi/jaws)（核心 3 万余行，欢迎 star 交流）
