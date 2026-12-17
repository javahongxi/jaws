# jaws HTTP/1.1 序列化链路与 Netty HttpResponseEncoder 源码剖析

本文回答两个递进的问题：

1. jaws 协议在 HTTP/1.1 传输上，**用 JDK 自带的 `java.net.http.HttpClient` 去调 jaws 的 HTTP 端点**，HttpClient 所做的一系列动作，是否与"jaws 二进制（Netty）路径"的分层模型一致？
2. Netty 的 `HttpResponseEncoder`（HTTP/1.1 报文封帧器）源码，是不是也像 `JawsCodec` 那样"往 `ByteBuf` 执行 `writeUTF` 等一系列写动作"？

> 口径：本文只描述结构与机制，不涉及性能数字。代码出处基于本仓库 Netty `4.2.20.Final`、JDK 21。jaws 二进制编解码细节见 [`codec-comparison.md`](codec-comparison.md)，HTTP/2 与裸 TCP 对比见 [`http2-vs-tcp.md`](http2-vs-tcp.md)。

## 一、先把"序列化"拆成两层

讨论任何 RPC/HTTP 传输，都要把两件容易混为一谈的事分开：

- **应用层编码（对象 → 负载 payload）**：把 Java 对象变成一段字节/文本。jaws 用可插拔 `Serialization` SPI（Hessian2 流式，产物是**紧凑二进制**）；HTTP/1.1 路径用 **JSON 文本**。
- **协议层封帧（消息 → 线上字节流）**：把"头 + 体"拼成协议规定的字节布局。jaws 用自定义 16 字节二进制头；HTTP/1.1 用 `状态行 + 文本头 + CRLF + body` 的文本布局。

两条链路都有这两层，区别只在**每层的具体格式**，以及**封帧是否由独立 codec handler 完成**。

## 二、jaws 二进制 vs HTTP/1.1 序列化对照

### jaws 二进制（TCP 裸传输）

见 [`JawsCodec.encodeRequest`](../../jaws-core/src/main/java/org/hongxi/jaws/transport/netty/JawsCodec.java)：

```java
// 预留 16 字节头
int headerStart = out.writerIndex();
out.writerIndex(headerStart + HEADER_LENGTH);
// 对象 → 二进制，流式直写 ByteBuf（零中间 byte[]）
try (ObjectOutput output = serialization.serialize(new ByteBufOutputStream(out))) {
    output.writeUTF(request.getInterfaceName());   // 变长串：长度前缀 + UTF（二进制风格）
    ...
    output.writeObject(obj);                        // 参数对象 → 二进制
}
// 回填 header.bodyLength
writeHeader(out, headerStart, flag, request.getRequestId(), bodyLength);
```

在 [`NettyClient.request`](../../jaws-core/src/main/java/org/hongxi/jaws/transport/netty/NettyClient.java) 里，`JawsCodec.encode` 是在 `writeAndFlush` **之前手动调好的**——交给 `writeAndFlush` 的 `buf` 已是完整帧字节。因此 client pipeline 不装 outbound 编码器。

### HTTP/1.1（jaws 服务端侧）

[`HttpServer`](../../jaws-core/src/main/java/org/hongxi/jaws/transport/http/HttpServer.java) 的 pipeline 为 `[idle_state] → http_codec → aggregator → request_handler`。

**应用层编码 = JSON 文本**，见 [`HttpRequestHandler.responseJson`](../../jaws-core/src/main/java/org/hongxi/jaws/transport/http/HttpRequestHandler.java)：

```java
JSONObject json = new JSONObject();
json.put("value", response.getRawValue());
json.put("processTime", response.getProcessTime());
return json.toJSONString();   // 对象 → 可读 JSON 文本
```

**协议层封帧 = 交给独立 handler**：业务代码写出的是一个**对象**，不是字节：

```java
FullHttpResponse response = new DefaultFullHttpResponse(
        HttpVersion.HTTP_1_1, status, Unpooled.copiedBuffer(body));
HttpResponses.write(ctx, response, keepAlive);   // writeAndFlush(FullHttpResponse 对象)
```

把它变成 `HTTP/1.1 200 OK\r\n...\r\n\r\n{json}` 文本字节流的，是 pipeline 里的 `http_codec`（即 `HttpResponseEncoder`）。**这与 jaws"封帧在 write 之前手动做完"不同**——HTTP 把封帧延迟到了 writeAndFlush 的管线内部。

| 维度        | jaws 二进制                                           | HTTP/1.1                                                              |
|-------------|-------------------------------------------------------|-----------------------------------------------------------------------|
| 对象 → 负载 | Hessian2 流式二进制，零拷贝进 ByteBuf                 | Fastjson2 → JSON 文本                                                 |
| 可读性      | 不可读                                                | 文本可读（curl / 浏览器直连）                                         |
| 封帧方式    | JawsCodec 手动写 16B 头 + 回填；交给 write 的已是字节 | 交 `FullHttpResponse` 对象，由 `HttpResponseEncoder` 在管线内编成字节 |
| 头/体边界   | 定长二进制头里的 `bodyLength` 字段                    | 文本 `Content-Length` / chunked + CRLF                                |

## 三、用 JDK HttpClient 调 jaws `/invoke`：分层吻合，实现另有一套

`java.net.http.HttpClient`（JDK 11+）**不是 Netty**，走的是 JDK 自己的 `sun.net.http` + `SocketChannel` 实现。但它对接的仍是 jaws 服务端 [`HttpRequestHandler`](../../jaws-core/src/main/java/org/hongxi/jaws/transport/http/HttpRequestHandler.java) 约定的 `POST /invoke` JSON 契约。实际例子见 [`AdaptiveConsumer`](../../jaws-samples/jaws-sample-adaptive-consumer/src/main/java/org/hongxi/jaws/sample/adaptive/consumer/AdaptiveConsumer.java)：

```java
HttpClient httpClient = HttpClient.newHttpClient();
String invokeJson = """
    {"interface":"org.hongxi.jaws.sample.api.DemoService","method":"hello","group":"test","version":"2.0","args":["lily"]}
    """;
HttpResponse<String> invokeResp = httpClient.send(
        HttpRequest.newBuilder(URI.create(baseUrl + "/invoke"))
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(invokeJson))
                .build(),
        HttpResponse.BodyHandlers.ofString());
```

逐段对照前面的三段式模型：

| 阶段                 | jaws Netty 侧                        | JDK HttpClient 侧                            | 是否一致           |
|----------------------|--------------------------------------|----------------------------------------------|--------------------|
| 对象 → JSON 文本     | 业务代码 `toJSONString`              | **调用方自己**拼 body（示例里手写成文本块）  | 概念一致           |
| JSON → HTTP 报文封帧 | Netty `HttpResponseEncoder` handler  | JDK `sun.net.http` 内部拼请求行/头/CRLF/body | 概念一致，实现不同 |
| 字节 → socket 缓冲   | Netty `unsafe → SocketChannel.write` | JDK `SocketChannel.write`                    | 落到内核本质相同   |
| socket 缓冲 → 对端   | 内核 TCP 分段、拥塞控制              | 同左                                         | 完全相同           |

**要点与纠正**：

- **HttpClient 不做对象序列化**。它只有 `BodyPublishers.ofString/ofByteArray`——把**已序列化好的字节**发出去；"POJO → JSON"永远是调用方（或 Jackson/Gson/Fastjson2）的活。示例里 JSON 是手写的，正好印证这一点。
- **GET /health 跳过第一段**（无 body、无对象序列化），说明"HTTP 传输"与"序列化"是两回事。
- **协议版本要对上**：`newHttpClient()` 对 `http://` 明文实际按 HTTP/1.1 发送，与 jaws 的 [`HttpServer`](../../jaws-core/src/main/java/org/hongxi/jaws/transport/http/HttpServer.java)（HTTP/1.1）匹配；HTTP/2 是另一个 [`Http2Server`](../../jaws-core/src/main/java/org/hongxi/jaws/transport/http2/Http2Server.java)。
- 唯一需要替换的认知：把"Netty pipeline / ByteBuf / HttpResponseEncoder"换成"HttpClient 内部 NIO 实现"，分层模型完全成立。

## 四、Netty HttpResponseEncoder 源码：确实往 ByteBuf 写，但写 ASCII 而非 writeUTF

结论：**是"往 `ByteBuf` 一连串 `write*` 动作"，机制与 `JawsCodec` 同类；但用的不是 `writeUTF`，而是写 ASCII 文本的 `writeCharSequence(..., US_ASCII)` / `writeBytes` / `setShortBE`。** 因为 HTTP/1.1 是文本协议，jaws 是二进制协议——"写 ByteBuf"这个动作相同，"写进去的字节格式"不同。以下按调用链给出源码证据。

### 4.1 入口：HttpResponseEncoder 只写状态行

`HttpResponseEncoder extends HttpObjectEncoder<HttpResponse>`，自身只重写状态行编码：

```java
// HttpResponseEncoder.encodeInitialLine
protected void encodeInitialLine(ByteBuf buf, HttpResponse response) {
    response.protocolVersion().encode(buf);    // "HTTP/1.1"
    buf.writeByte(SP);                         // 空格
    response.status().encode(buf);             // "200 OK"
    ByteBufUtil.writeShortBE(buf, CRLF_SHORT); // \r\n
}
```

与 `JawsCodec` 里 `out.writeShort(MAGIC) / writeByte(VERSION)` 是同一类"对 ByteBuf 写基本类型"。

### 4.2 版本/状态：writeCharSequence(US_ASCII) 或 writeBytes

```java
// HttpVersion.encode
void encode(ByteBuf buf) {
    if (bytes == null) buf.writeCharSequence(text, CharsetUtil.US_ASCII);
    else buf.writeBytes(bytes);   // 预编码好的 ASCII 字节，直接拷
}

// HttpResponseStatus.encode
void encode(ByteBuf buf) {
    ... buf.writeCharSequence(reasonPhrase, CharsetUtil.US_ASCII); ...  // 或 writeBytes(bytes)
}
```

### 4.3 头部：encodeHeaders → 逐个 header 写 ASCII + 分隔符

`HttpObjectEncoder.encodeHeaders` 遍历 headers，交给 `HttpHeadersEncoder.encoderHeader`：

```java
static void encoderHeader(CharSequence name, CharSequence value, ByteBuf buf) {
    buf.ensureWritable(entryLen);           // 预留容量
    int offset = buf.writerIndex();
    writeAscii(buf, offset, name);          // 头名，ASCII
    offset += nameLen;
    ByteBufUtil.setShortBE(buf, offset, COLON_AND_SPACE_SHORT);  // ": "
    offset += 2;
    writeAscii(buf, offset, value);         // 头值，ASCII
    offset += valueLen;
    ByteBufUtil.setShortBE(buf, offset, CRLF_SHORT);             // "\r\n"
    buf.writerIndex(offset);
}
```

这里的 `ensureWritable` + 移动 `writerIndex(offset)`，与 jaws 的"预留 + 回填指针操控"是同一路手法。

### 4.4 整体编排与 body 合入

`HttpObjectEncoder.encodeFullHttpMessage` 把状态行、头部、空行、body 串起来：

```java
ByteBuf buf = ctx.alloc().buffer(headersAndContentSize);   // 与 NettyClient 的 ch.alloc().buffer() 同款分配
encodeInitialLine(buf, m);
sanitizeHeadersBeforeEncode(m, state == ST_CONTENT_ALWAYS_EMPTY);
encodeHeaders(m.headers(), buf);
ByteBufUtil.writeShortBE(buf, CRLF_SHORT);                 // 头/体之间的空行
encodeByteBufHttpContent(state, ctx, buf, content, msg.trailingHeaders(), out);
```

body 合入见 `encodeContentNonChunk`：能塞进同一块就 `buf.writeBytes(content)`，塞不下就 `out.add(buf); out.add(content.retain())` 组成 composite。服务端 `Unpooled.copiedBuffer(body)` 装 JSON 的那个 content ByteBuf，就在这里被拼到头块之后。

### 4.5 与 JawsCodec 的写原语对照

|            | JawsCodec（二进制）                       | HttpResponseEncoder（文本）                                                 |
|------------|-------------------------------------------|-----------------------------------------------------------------------------|
| 载体       | 往 `ByteBuf` 写                           | 同左                                                                        |
| 变长字符串 | `ObjectOutput.writeUTF`（长度前缀 + UTF） | `writeCharSequence(..., US_ASCII)` / `writeAscii`（定界符分隔，无长度前缀） |
| 头/体定界  | header 里的 `bodyLength`（int）           | `\r\n`、`: `、`Content-Length` 头（文本）                                   |
| 指针操控   | `writerIndex` 预留 + 回填                 | `ensureWritable` + `setShortBE` + `writerIndex(offset)`                     |
| body 合入  | 序列化直接写进同一 `out`                  | `writeBytes(content)` 或 composite 挂块                                     |

> **为什么 HTTP 不用 writeUTF**：`writeUTF` 是 `DataOutput` / Hessian 那种"2 字节长度前缀 + 修正 UTF-8"的二进制串编码，靠长度前缀定位串边界。HTTP/1.1 是文本协议，字符串边界靠 `\r\n`、`: ` 等**定界符**划分，直接把 ASCII 字符铺进 ByteBuf 即可，长度前缀既无必要也不符合报文格式。

## 五、从 ByteBuf 到 socket 的最后一公里（三者殊途同归）

无论 jaws 二进制、jaws HTTP/1.1 服务端，还是 JDK HttpClient 客户端，字节一旦进了缓冲区，后续都走同一套内核机制：

1. 消息进入管线向 tail 传播（Netty）或在库内部封帧（HttpClient），得到待发字节。
2. 到达 `unsafe → AbstractNioByteChannel.doWrite()`（Netty）或等价 `SocketChannel.write()`（JDK），触发 **`write()` 系统调用**。
3. 用户态字节拷进内核 **socket 发送缓冲区 `SO_SNDBUF`**（direct buffer 省堆→堆外一跳，但用户态→内核态这次拷贝不可避免）。
4. 内核 TCP 栈按 MSS 切段、加 TCP/IP 头、依拥塞/流控窗口发送；`TCP_NODELAY`、keep-alive 只影响"何时/是否尽早发"。

## 结论

- **分层模型普适**：jaws 二进制、jaws HTTP/1.1、JDK HttpClient 三条链路都可套"对象→负载编码 + 消息→字节封帧 + write 进内核缓冲"这三段；差异只在负载格式（二进制 vs JSON 文本）、封帧位置（write 前手动 vs 管线内 handler vs 库内部）、以及是否 Netty 实现。
- **HttpResponseEncoder 与 JawsCodec 同源同理**：都是"分配 ByteBuf，依次执行 `write*` 铺成连续字节"，且共用预留/回填的指针操控手法；但 HTTP 写的是 **ASCII 文本 + 定界符**，jaws 写的是**长度前缀的二进制（writeUTF）**。"往 ByteBuf 执行 write 动作"的判断成立，"用 writeUTF"这一具体形式仅适用于 jaws 二进制侧。

---

**源码/版本出处**：本仓库 Netty `4.2.20.Final`（`~/.m2/.../netty-codec-http-4.2.20.Final-sources.jar`）中的 `HttpResponseEncoder` / `HttpObjectEncoder` / `HttpHeadersEncoder` / `HttpResponseStatus` / `HttpVersion`；JDK 21 `java.net.http.HttpClient`；jaws 侧 `JawsCodec` / `NettyClient` / `HttpServer` / `HttpRequestHandler` / `HttpResponses` 及示例 `AdaptiveConsumer`。
