# 03. 零 ART Hook 网络探测与精准冗余采集详尽规格

本文档以 **AHA Runtime** 仓库 `runtime/`、`probe/` 与 `capture/` 真实源码为依据，完整说明零 ART Hook 纯 Java 对象发现、责任链代理、多栈网络探测、热路径噪音过滤、精准冗余采样状态机、轻量页面上下文追踪、异步 NDJSON 轮转落盘以及脱敏扩展接口。

---

## 1. 纯 Java 对象发现与责任链代理基础

### 1.1 有界对象图扫描器与 DEX 静态持有索引（`ObjectGraphScanner` + `DexStaticHolderIndexer`）
源码：[ObjectGraphScanner.java](../app/src/main/java/com/aha/zygisk/runtime/ObjectGraphScanner.java)、[DexStaticHolderIndexer.java](../app/src/main/java/com/aha/zygisk/runtime/DexStaticHolderIndexer.java)

为避免在宿主进程内发生深度反射递归或遍历大对象导致的 CPU 抖动，扫描器采用**广度优先遍历（BFS）**并强制执行硬预算上限（`ObjectGraphScanner.ScanBudget`），并跳过重型 Android 框架子图（`ContextImpl`/`Resources`/`View`/`Graphics`/`Looper` 等）且允许已访问非框架类与 Kotlin `Lazy` 包装器的静态/实例展开。

同时，`DexStaticHolderIndexer` 提供纯 Java、零 `<clinit>` 副作用的三层只读静态持有者索引：
- **Layer A（磁盘 APK/DEX 二进制索引）**：仅解析 DEX 头、`string_ids`、`type_ids`、`field_ids` 与 `class_defs`/`class_data_item`，同时通过公开 `BaseDexClassLoader.toString()` 提取磁盘归档路径，定位直接静态持有者、自单例持有者及一跳静态包装（含 `$SingletonHolder`），并按结构特征自动识别 R8 混淆的 `OkHttpClient`/`Retrofit` 类型（过滤 `*Builder`/`Address`）。
- **Layer B（进程内解包 DEX 索引）**：在 Layer A 候选数 `< 3` 时，有界扫描 `/proc/self/maps`（含命名 `dalvik-DEX`/`memfd` 与 `256 KiB..32 MiB` 未命名匿名可读区）并经 `/proc/self/mem` 先做 112 字节头探测，支持标准 DEX、4 字节前缀剥离与 8 字节魔数抹除三种头布局重构（单次解析后即释放，总读上限 `160 MiB`、上限 24 个 DEX），并辅以 `DexFile.entries()` + `ClassLoader.findLoadedClass` 安全检索已加载类。
- **Layer C（安全活根提取）**：每轮仅通过 `ClassLoader.findLoadedClass` 读取已加载候选类的非空静态字段，置于 BFS 根队列最前端。

### 1.2 纯 Java 动态代理与原子替换（`ChainProxySupport`）
源码：[ChainProxySupport.java](../app/src/main/java/com/aha/zygisk/runtime/ChainProxySupport.java)

- **全接口收集（`collectAllInterfaces`）**：沿类继承链及接口父链向上递归收集全部运行时接口（深度上限 `MAX_INTERFACE_TRAVERSAL_DEPTH = 16`），确保生成的 JDK `Proxy` 满足宿主 `instanceof` 检查与接口方法调用。
- **标准 `Object` 方法语义**：透传 `equals`（支持拆包对比）、`hashCode`、`toString`；通过内部标记接口与 `isManagedProxy(Object)` 实现幂等防重复挂载。
- **透明异常传播**：统一捕获并解包 `InvocationTargetException`，将真实业务异常原样抛回宿主调用方。
- **线程安全列表修改**：
  - `replaceWithCopyOnWriteList(...)`：先同步快照原 `List`，对匹配元素构造代理；若字段类型兼容 `CopyOnWriteArrayList`（如 `List` 接口字段），直接原子替换整个字段引用避免 `ConcurrentModificationException`；若字段声明为具体 `LinkedList`/`ArrayList`，回退至同步原地 `List.set`。
  - `appendWithCopyOnWriteList(...)`：兼容宿主返回不可变列表（如 `Collections.unmodifiableList`）的场景，通过 `CopyOnWriteArrayList` 原子替换并追加观测拦截器。

### 1.3 弱引用身份登记（`WeakIdentitySet`）
源码：[WeakIdentitySet.java](../app/src/main/java/com/aha/zygisk/runtime/WeakIdentitySet.java)

所有探测器登记「已挂载的宿主网络客户端或过滤链管理器」时，统一使用线程安全的 `WeakIdentitySet<T>`（基于 `WeakReference` + `ReferenceQueue` + `System.identityHashCode` 与 `==` 对象身份比较），绝不以强引用滞留宿主重建或销毁的旧客户端实例。

---

## 2. 多栈零 ART Hook 网络探测器（`probe/`）

### 2.1 统一插件调度（`TrafficProbePlugin`）
源码：[TrafficProbePlugin.java](../app/src/main/java/com/aha/zygisk/probe/TrafficProbePlugin.java)

`TrafficProbePlugin` 实现 `HostPlugin`（`PLUGIN_ID = "aha.traffic.probe"`），默认内置注册于 `RuntimeBootstrap`，按统一多平面架构协调零 ART Hook 探测器：

1. **`RetrofitNetworkProbe`**（优先执行，将抽取出的底层 `OkHttpClient` 先登记到 `HostClientRegistry`）；
2. **`OkHttpNetworkProbe`**（消费已登记客户端并补扫共享运行时根节点，支持标准及 R8 混淆客户端）；
3. **`ByteDanceTtnetProbe`**（覆盖 `com.bytedance.retrofit2.Retrofit#mInterceptors` 与已加载的 `com.bytedance.ttnet.utils.RetrofitUtils#sInterceptors` 静态注册表）；
4. **`MtopNetworkProbe`**（扫描 `Mtop.instanceMap` 并挂载过滤链代理）；
5. **`GenericJsBridgeProbe`**（通用小程序/混合容器 JS-Bridge 网络请求观测框架，O(1) 环境预检，内置微信 `:appbrand*` 适配器 `WeChatAppBrandAdapter`）；
6. **`GenericRpcSceneProbe`**（通用应用层 RPC 队列只读观测框架，O(1) 环境预检，内置微信 `NetSceneQueue` 适配器 `WeChatNetSceneAdapter` 并登记 `ClientType.RPC_QUEUE`）；
7. **`JsseTlsNetworkProbe`**（通用 JSSE TLS 兜底平面，在 `ZygiskEntry.onZygiskLoad()` 早期安装并在 `onAttach` 时绑定管线、冲刷冷启环形缓冲）；
8. 通过 `registerProbe(NetworkProbe)` 开放运行时追加新框架探测器（如 `HttpGroup` 或私有客户端栈）。

**有限次低频延迟重扫与增量多 Activity 补扫**：
- 首次 `onAttach` 立即执行一次有界扫描，随后启动后台守护线程 `aha-probe-rescan`，按默认延迟序列 `DEFAULT_RESCAN_DELAYS_MS = {1500, 3000, 6000, 10000}`（单位 `ms`，总跨度 20.5 秒）共补扫 4 轮以捕获延迟初始化的懒加载客户端，结束后线程直接退出，稳态零轮询。
- 在宿主运行过程中，每进入一个新的不同 Activity 类，都会触发一次带 3 秒防抖的增量补扫（后台线程 `aha-act-rescan`，上限 `MAX_ACTIVITY_TRIGGERED_SCANS = 6` 次），仅复用已索引的 Layer C 静态持有表与当前新 Activity / ViewModel / Fragment 根，不重复解析磁盘 APK，用于捕获业务二级页延迟创建的专用网络客户端。
- 若 `RuntimeBootstrap` 观察到宿主多级包装器替换 `Application`，回调 `onApplicationReplaced` 重新绑定 `PageContextTracker` 并补扫一次。
- `onDetach()` 中断重扫线程、卸载页面监听、解绑 `JsseTlsNetworkProbe`、以 `1000 ms` 超时刷盘关闭 `CapturePipeline` 并清空 `HostClientRegistry`。

### 2.2 OkHttp 责任链探测器（`OkHttpNetworkProbe`）
源码：[OkHttpNetworkProbe.java](../app/src/main/java/com/aha/zygisk/probe/OkHttpNetworkProbe.java)

- **客户端识别（`isOkHttpClient`）**：匹配精确类名 `okhttp3.OkHttpClient`，或按结构特征匹配（存在 `List` 类型实例字段 `interceptors` 且含单参 `newCall` 方法），兼容阴影打包与测试替身。
- **拦截器接口解析（`resolveInterceptorInterface`）**：依次探测同包/内部类 `Interceptor` -> 标准 `okhttp3.Interceptor` -> 现有 `interceptors` 列表中含单参 `intercept` 方法的接口。
- **挂载方式**：使用 `ChainProxySupport.appendWithCopyOnWriteList` 追加动态代理拦截器，并用 `WeakIdentitySet` 防止同一客户端重复挂载。
- **热路径预过滤与非破坏读体**：
  1. 在读取任何请求体之前，先调用 `pipeline.shouldSkipRequest(method, url, reqContentType, reqContentLength)`，命中噪音时直接 `chain.proceed(request)` 返回，零正文克隆、零 `CaptureRecord` 分配。
  2. 请求体读取上限 `MAX_REQUEST_BODY_BYTES = 64 KiB`：先检查 `RequestBody.isOneShot()`，若为流式单次上传则跳过读取以免破坏上传流；标准 OkHttp 经 `okio.Buffer` + `writeTo(BufferedSink)` 读取，并兼容 `OutputStream` / `asString` 回退。
  3. 响应体读取上限 `MAX_RESPONSE_BODY_BYTES = 128 KiB`：先调用 `pipeline.shouldSkipResponse(respContentType, respContentLength)`，随后严格使用 **`Response.peekBody(MAX_RESPONSE_BODY_BYTES + 1)`** 克隆前部字节，绝不消费宿主原始 `ResponseBody` 流。
  4. 下游网络请求抛出异常时，记录 `statusCode = 0`、`error` 摘要与耗时后**原样重抛异常**；观测逻辑自身异常全部内部吞掉，绝不影响宿主正常业务。

### 2.3 Retrofit 探测器（`RetrofitNetworkProbe`）
源码：[RetrofitNetworkProbe.java](../app/src/main/java/com/aha/zygisk/probe/RetrofitNetworkProbe.java)

- **标准与 R8 混淆双识别（`isRetrofitLike`）**：匹配 `retrofit2.Retrofit`，或排除 `java.*`/`javax.*`/`android.*` 与 `OkHttpClient` 后，检查实例是否同时具备三类字段特征：
  1. 任意 `Map` 类型字段（`serviceMethodCache`）；
  2. URL 类字段（`java.net.URL`、`http(s)://` 字符串、类名以 `HttpUrl` 结尾，或 `toString()` 为 `http(s)://` 且含 `host()`/`url()` 方法的混淆 `HttpUrl`）；
  3. `Call.Factory` 类字段（`OkHttpClient`、继承 `okhttp3.Call$Factory`，或含单参 `newCall` 方法的对象）。
- **联动 OkHttp**：将发现的 Retrofit 实例按 `baseUrl` 作为 `tag` 弱引用登记至 `HostClientRegistry.ClientType.RETROFIT`，同时向下最多解包 2 层 `callFactory` 包装器提取底层 `OkHttpClient` 并直接交由 `OkHttpNetworkProbe.attachClient(...)` 挂载。

### 2.4 MTOP 责任链探测器（`MtopNetworkProbe`）
源码：[MtopNetworkProbe.java](../app/src/main/java/com/aha/zygisk/probe/MtopNetworkProbe.java)

- **实例发现（`discoverLiveMtopInstances`）**：反射读取 `mtopsdk.mtop.intf.Mtop` 静态字段 `instanceMap`（无该字段名时兜底遍历全部静态 `Map` 字段），结合 `HostClientRegistry` 已有 `MTOP` 条目汇总存活实例。
- **责任链挂载**：沿 `Mtop -> MtopConfig (getMtopConfig / mtopConfig) -> FilterManager (filterManager / *FilterManager)` 定位 `beforeFilters` 与 `afterFilters`（字段名与 `doBefore`/`doAfter` 方法特征双路匹配），选中 `ExecuteCallBeforeFilter` 与 `ExecuteCallbackAfterFilter`，通过 `ChainProxySupport.replaceWithCopyOnWriteList` 包装为全接口只读代理（完整透传 `getName()` 与原返回值）。
- **耗时关联与无泄漏**：以 `Collections.synchronizedMap(new WeakHashMap<>())` 记录 `MtopContext -> startNs`，`doAfter` 完成时取出计算耗时并移除；将 `apiName`/`version` 合成 `mtop://mtop.<instanceKey>/<apiName>/<version>`，读取 `requestBody`、`bytedata`/`getDataJsonObject`（上限 `MAX_BODY_CHARS = 128 KiB`）、状态码与头部后提交 `CapturePipeline`。

### 2.5 ByteDance TTNet / Retrofit2 探测器（`ByteDanceTtnetProbe`）
源码：[ByteDanceTtnetProbe.java](../app/src/main/java/com/aha/zygisk/probe/ByteDanceTtnetProbe.java)

- **双路径发现**：从共享运行时根 + `ObjectGraphScanner` 识别 `com.bytedance.retrofit2.Retrofit` 实例（并登记到 `HostClientRegistry.ClientType.TTNET`），同时仅在已加载时检查静态注册表 `com.bytedance.ttnet.utils.RetrofitUtils#sInterceptors`（零 `<clinit>`）。
- **只读拦截器挂载**：通过 `ChainProxySupport.wrapWithInterfaces` 构造 `com.bytedance.retrofit2.intercept.Interceptor` 动态代理，经 `ChainProxySupport.appendWithCopyOnWriteList` 追加到 `mInterceptors` / `sInterceptors`，非破坏读取 `TypedByteArray.getBytes()` 或 `SsResponse.body()` 字符串，以 `stack = "ttnet"` 输出。

### 2.6 通用 JSSE TLS 流观测平面（`JsseTlsNetworkProbe` + `probe/tls/`）
源码：[JsseTlsNetworkProbe.java](../app/src/main/java/com/aha/zygisk/probe/JsseTlsNetworkProbe.java)、[AhaJsseProvider.java](../app/src/main/java/com/aha/zygisk/probe/tls/AhaJsseProvider.java)、[ObservingSSLSocket.java](../app/src/main/java/com/aha/zygisk/probe/tls/ObservingSSLSocket.java)、[Http1StreamParser.java](../app/src/main/java/com/aha/zygisk/probe/tls/Http1StreamParser.java)、[Http2StreamParser.java](../app/src/main/java/com/aha/zygisk/probe/tls/Http2StreamParser.java)、[HpackDecoder.java](../app/src/main/java/com/aha/zygisk/probe/tls/HpackDecoder.java)

- **最早时机安装与严格 Fail-Open**：在 `ZygiskEntry.onZygiskLoad()`（早于 `Application.onCreate()`）以 JCA 优先级 1 注册 `AhaJSSE`（`AhaJsseProvider`，覆盖 `SSLContext.TLS` / `TLSv1.2` / `TLSv1.3` / `SSL` / `Default`）并包装 `HttpsURLConnection.getDefaultSSLSocketFactory()`；严格递归防护并透明委托至底层 `AndroidOpenSSL` / `SunJSSE`，完整转发标准 `SSLSocket`/`Socket` 方法及 Conscrypt 反射扩展（`setHostname`、`setUseSessionTickets`、`setAlpnProtocols`、`getAlpnSelectedProtocol`），绝不干预 SNI、ALPN、Session Ticket 或证书校验；任何内部异常即刻切入零拷贝直通模式。
- **双协议明文流重组**：`TlsStreamObserver` 从客户端首包自动区分 HTTP/2 连接序言（`PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n`）与 HTTP/1.x 请求行；非 HTTP 二进制协议或 `101 Switching Protocols` 立即转入直通：
  - `Http1StreamParser`：支持 Keep-Alive 复用、`Content-Length`、`Transfer-Encoding: chunked`、`100 Continue` 跳过与 `gzip`/`deflate` 有界解压（请求体上限 `16 KiB`，响应体上限 `64 KiB`）；
  - `Http2StreamParser` + `HpackDecoder`：独立解析客户端/服务端 9 字节帧头、`HEADERS`/`CONTINUATION`/`PADDED`/`PRIORITY`/`DATA`/`RST_STREAM`/`GOAWAY`，内置完整 RFC 7541 静态表、有界动态表与 Appendix B Huffman 解码，单连接最多追踪 `32` 条并发流，流式丢弃超额 `DATA` 负载避免大包内存膨胀。
- **冷启零丢包与跨层零重复**：在 `TrafficProbePlugin.onAttach()` 绑定管线前，暂存最多 `64` 条早期 `CaptureRecord` 并在绑定时立刻冲刷；通过 `CaptureObservationScope` 线程本地深度计数在高层探针（`okhttp`/`ttnet`/`mtop`）执行 `proceed` 期间实时抑制同线程 `jsse-tls` 记录，并由 `CapturePipeline` 2 秒短窗口去重环拦截异步写线程残留的跨层重复记录。

### 2.7 通用容器 JS-Bridge 观测框架与微信 AppBrand 适配器（`GenericJsBridgeProbe` + `probe/jsbridge/`）
源码：[GenericJsBridgeProbe.java](../app/src/main/java/com/aha/zygisk/probe/GenericJsBridgeProbe.java)、[JsBridgeAdapter.java](../app/src/main/java/com/aha/zygisk/probe/jsbridge/JsBridgeAdapter.java)、[WeChatAppBrandAdapter.java](../app/src/main/java/com/aha/zygisk/probe/jsbridge/WeChatAppBrandAdapter.java)

- **通用抽象层（`JsBridgeAdapter` + `GenericJsBridgeProbe`）**：面向一切在进入 Native Cronet/BoringSSL 前通过 Java JS-Bridge 分发网络请求的小程序/微应用容器。扫描前先对每个适配器执行 O(1) 的 `isEnvironmentPresent(context)` 检查，普通 App 直接短路返回零额外扫描开销；命中后通过 `ObjectGraphScanner` + `WeakIdentitySet` 去重挂载，将明文请求/响应连同 `sub_app_id` 与 `sub_app_name` 提交至 `CapturePipeline`、刷新隔离的 `AuthSnapshotVault` 并回调 `HostBridgeServer.registerSubAppId(...)` 实时上报当前子进程托管的子应用列表。
- **内置适配器 `WeChatAppBrandAdapter`**：针对微信 `:appbrand*` 进程，通过结构特征发现 `AppBrandComponent` / `AppBrandRuntime` / `AppBrandNetworkRequestManager` 与 `Map<String, AppBrandJsApi>`，提取小程序 `wx[a-f0-9]{16}` 标识与名称，以纯 Java 动态 `Proxy` 与透明 `ObservingJsApiMap` 包装 `createRequestTask` / `operateRequestTask` / `request` 处理器及请求回调接口（零 ART Hook、全程 Fail-Open），以 `stack = "appbrand-jsapi"` 捕获明文交互。

### 2.8 通用 RPC 队列观测框架与微信 NetScene 适配器（`GenericRpcSceneProbe` + `probe/rpc/`）
源码：[GenericRpcSceneProbe.java](../app/src/main/java/com/aha/zygisk/probe/GenericRpcSceneProbe.java)、[RpcQueueAdapter.java](../app/src/main/java/com/aha/zygisk/probe/rpc/RpcQueueAdapter.java)、[ReflectiveObjectSerializer.java](../app/src/main/java/com/aha/zygisk/probe/rpc/ReflectiveObjectSerializer.java)、[WeChatNetSceneAdapter.java](../app/src/main/java/com/aha/zygisk/probe/rpc/WeChatNetSceneAdapter.java)

- **通用抽象层（`RpcQueueAdapter` + `GenericRpcSceneProbe` + `ReflectiveObjectSerializer`）**：面向「请求对象入队 → Native 私有协议传输 → Listener 回调返回响应对象」的应用层 RPC 栈。`ReflectiveObjectSerializer` 提供有界深度（默认 6）、最大节点数（512）与祖先 `IdentityHashMap` 循环引用保护的纯 Java 反射序列化器，自动展开 POJO / Protobuf 字段（`byte[]` 与 `ByteString`/`com.tencent.mm.protobuf.b` 在可打印 UTF-8 时输出文本，二进制时输出 `"base64:<...>"`）。发现的队列弱引用登记为 `HostClientRegistry.ClientType.RPC_QUEUE`。
- **内置适配器 `WeChatNetSceneAdapter`**：在命中 `com.tencent.mm.modelbase.NetSceneQueue` / `NetSceneBase` 环境时，通过纯 Java 动态 `Proxy` 实现只读 `IOnSceneEnd` 监听器并注册至全局类型 `-1` 与透明 `ObservingListenerMap`，对已完成场景按对象身份去重，提取 `type`、`uri`（如 `/cgi-bin/micromsg-bin/...`）及 `CommReqResp` 中的请求/响应 Protobuf 对象，以 `method = "RPC"`、`stack = "wechat-netscene"` 写入 `CapturePipeline`；并内置写操作安全护栏（默认阻断 `newsync`、`newsendmsg`、`sendmsg`、`uploadmsgimg`、`oplog`、认证及支付类敏感 CGI 的桥接重放，详见 [04 文档](04-host-bridge-and-distillation.md)）。

---

## 3. 精准冗余与低功耗采集管线（`capture/`）

完整流转链路：

```text
网络回调线程 ──► TrafficNoiseFilter (热路径 O(1) 预过滤)
                      │ 未过滤
                      ▼
                 CapturePipeline.submit()
                      ├── 补齐 URL 解析与 PageContextTracker 前台页面上下文
                      ├── PreciseRedundancySampler (跨层去重 + 精准冗余采样 + 计数抑制)
                      ├── CaptureRecordProcessor (默认 PASSTHROUGH；支持脱敏扩展口)
                      └── RotatingNdjsonWriter.offer() (非阻塞有界入队)
                                │
                                ▼ (后台单线程 aha-ndjson-writer 休眠唤醒批量落盘)
                      宿主私有目录/aha_captures/capture-<ts>-<seq>.jsonl
```

### 3.1 热路径噪音过滤器（`TrafficNoiseFilter`）
源码：[TrafficNoiseFilter.java](../app/src/main/java/com/aha/zygisk/capture/TrafficNoiseFilter.java)

全程零正则匹配，按极低开销顺序判断并分类计数：
- **默认体积上限**：`DEFAULT_MAX_REQUEST_BYTES = 256 KiB`，`DEFAULT_MAX_RESPONSE_BYTES = 512 KiB`。
- **请求预过滤（`shouldSkipRequest`）**：
  1. 跳过空 URL、`HEAD`/`OPTIONS` 预检请求；
  2. 跳过 `contentLength > maxRequestBytes` 的超限请求与二进制/前端静态 `Content-Type`（`image/*`、`video/*`、`audio/*`、`font/*`、`application/octet-stream`、`application/wasm`、`application/pdf`、`application/zip`、`application/gzip`、`application/vnd.android.package-archive`、`text/css`、`application/javascript`、`text/javascript`）；当 `CapturePolicyRegistry` 启用 `allow_protobuf=true` 或命中 `allow_binary_pattern=` 时，对 `application/grpc*`、`application/x-protobuf`、`application/protobuf`、`application/octet-stream` 放行并受 `CapturePipeline.MAX_BINARY_CAPTURE_BYTES`（`128 KiB`）上限约束，正文编码为 `"base64:<...>"` 写入 `CaptureRecord`（同步兼容 OkHttp 与 JSSE TLS HTTP/1.1 & HTTP/2 探针）；
  3. 跳过静态后缀路径（图片 `.png/.jpg/.webp/.avif/.heic` 等、音视频 `.mp4/.m4s/.m3u8/.mp3` 等、字体 `.woff/.woff2/.ttf` 等、前端脚本样式 `.css/.js/.mjs/.wasm`、压缩包/安装包 `.apk/.so/.dex/.zip/.pdf` 等）；
  4. 跳过常见埋点域名子串（`umeng.com`、`bugly.qq.com`、`sentry.io`、`crashlytics.com`、`doubleclick.net`、`googlesyndication.com`、`app-measurement.com`、`adash`、`amdc.`、`log-api.`、`metrics.`、`telemetry.`）与埋点/心跳路径段（`/log`、`/logs`、`/report`、`/beacon`、`/heartbeat`、`/ping`、`/metrics`、`/stat`、`/stats`、`/track`、`/tracking`、`/telemetry`、`/analytics`、`/crash`、`/apm`、`/monitor`、`/collect`、`/eventlog`、`/buried`、`/trace/report`）。
- **响应预过滤（`shouldSkipResponse`）**：跳过超限响应体或非放行的二进制/静态前端 `Content-Type`；对放行的二进制/Protobuf 载荷在 `EndpointNormalizer.computeStructureFingerprint(...)` 中计算 `binary:<fnv1a64>` 指纹。

### 3.2 端点归一化与 JSON 结构指纹（`EndpointNormalizer`）
源码：[EndpointNormalizer.java](../app/src/main/java/com/aha/zygisk/capture/EndpointNormalizer.java)

- **路径模板归一化（`normalizePath`）**：按 `/` 切分段并替换为稳定占位符：
  - 全数字段 -> `{id}`；
  - 标准 36 位 UUID -> `{uuid}`；
  - 长度 ≥ 16、仅含字母/数字/`-`/`_` 且至少含 4 个数字、字母与数字合计 ≥ 12 的不透明令牌 -> `{token}`（要求含数字避免误伤长英文业务词如 `recommendations_list`）。
- **端点键（`buildEndpointKey`）**：`<METHOD> <lower_host><normalized_path>`（例如 `GET api.example.com/v1/notes/{id}`）。
- **有界 JSON 结构指纹（`computeStructureFingerprint`）**：
  - 采用手写无递归失控风险的 `JsonShapeWalker`（深度上限 `MAX_JSON_FINGERPRINT_DEPTH = 6`、Token 上限 `MAX_JSON_FINGERPRINT_TOKENS = 256`、数组最多采样前 4 个元素去重合并）；
  - 忽略标量具体值，仅按字典序记录对象键集合与值类型标记（`S`/`#`/`B`/`N`/`{...}`/`[...]`），再用 **FNV-1a 64-bit** 哈希输出 `json:<16位小写十六进制>`；非 JSON 按内容类型返回 `empty` / `xml` / `text` / `raw`。

### 3.3 精准冗余采样器（`PreciseRedundancySampler`）
源码：[PreciseRedundancySampler.java](../app/src/main/java/com/aha/zygisk/capture/PreciseRedundancySampler.java)

默认配置（`PreciseRedundancySampler.Config.defaults()`）：

| 参数 | 默认值 | 说明 |
| --- | ---: | --- |
| `maxGroups` | `128` | 访问序 LRU 分组上限，防止长尾 URL 无限膨胀内存 |
| `maxNormalSamplesPerGroup` | `3` | 每个端点参数组合保留的正常 2xx 对照样本上限 |
| `maxErrorSamplesPerGroup` | `2` | 独立错误预留槽位上限（不与正常槽位竞争） |
| `maxVariantSamplesPerGroup` | `2` | 独立响应结构变体预留槽位上限（不与正常槽位竞争） |
| `crossLayerDedupCapacity` | `128` | 跨层去重缓存容量 |
| `crossLayerDedupWindowMs` | `1500 ms` | 跨层重复观测判定时间窗 |

**判定状态机（`evaluate(CaptureRecord)`）**：
1. **构造键**：
   - `groupKey = endpointKey + "|" + sortedParamKeysSignature(queryParams)`
   - `inputSig = fnv1a64Hex(queryParams + "|" + requestBody)`
   - `crossLayerKey = method + "|" + host + "|" + path + "|" + inputSig + "|" + statusCode`
2. **跨层去重**：若 `crossLayerKey` 在 `1500 ms` 内已记录，直接拒绝并返回 `DROP_CROSS_LAYER_DUP`（顺带清理队首过期条目）。
3. **非 2xx / 异常预留通道**：若 `statusCode < 200 || statusCode >= 300 || !error.isEmpty()`：
   - 以 `errorKey = statusCode + "|" + schemaFp + "|" + error` 去重，重复则抑制计数并返回 `DROP_DUPLICATE_INPUT`；
   - 未超 `maxErrorSamplesPerGroup` 则放行返回 **`ACCEPT_ERROR_RESERVE`**，否则 `DROP_BUDGET_FULL`。
4. **正常 2xx 新结构变体预留通道**：若该组已有成功样本且当前 `schemaFp` 为新结构：
   - 未超 `maxVariantSamplesPerGroup` 则即使正常槽位已满也放行返回 **`ACCEPT_VARIANT_RESERVE`**，捕捉动态字段扩展或业务切换分支。
5. **正常 2xx 对照与重复抑制**：
   - 以 `inputSig + "|" + schemaFp` 判重，相同输入与结构直接抑制并累计 `pendingSuppressed`，返回 `DROP_DUPLICATE_INPUT`；
   - 有输入差异且未超 `maxNormalSamplesPerGroup` 时，首条返回 **`ACCEPT_INITIAL`**，后续返回 **`ACCEPT_CONTRAST`**，并将累计抑制数附着在 `duplicate_suppressed_count` 字段写出后清零；超限则返回 `DROP_BUDGET_FULL`。

### 3.4 轻量页面上下文追踪（`PageContextTracker`）
源码：[PageContextTracker.java](../app/src/main/java/com/aha/zygisk/capture/PageContextTracker.java)

通过 `Application.registerActivityLifecycleCallbacks` 仅监听 `onActivityResumed`（及冷启未就绪时的首个 `onActivityCreated`），写入两个 `volatile` 字段（`currentActivityName`、`lastTransitionMs`），主线程零 View 树遍历、零额外分配。采集记录通过 `snapshot(record.timestampMs)` 附上 `page_activity` 与相对切页偏移 `page_offset_ms`。

---

## 4. 原始 NDJSON 轮转落盘与字段 Schema

### 4.1 异步轮转写盘器（`RotatingNdjsonWriter`）
源码：[RotatingNdjsonWriter.java](../app/src/main/java/com/aha/zygisk/capture/RotatingNdjsonWriter.java)

- **默认目录解析（`resolveDefaultCaptureDir`）**：优先 `<externalFilesDir>/aha_captures`（通常为 `/sdcard/Android/data/<pkg>/files/aha_captures`），不可用时回退 `<filesDir>/aha_captures`（`/data/data/<pkg>/files/aha_captures`），无需申请额外存储权限。
- **默认配额常量**：
  - `DEFAULT_QUEUE_CAPACITY = 256`（`ArrayBlockingQueue`，队列满时非阻塞丢弃并累加 `droppedQueueFull`）
  - `DEFAULT_MAX_FILE_BYTES = 512 KiB`（单分片软硬上限，写入前/后超限自动切分）
  - `DEFAULT_MAX_TOTAL_BYTES = 8 MiB`（目录总字节上限）
  - `DEFAULT_MAX_FILES = 32`（目录最大分片数）
- **线程与休眠策略**：首次 `offer` 惰性拉起单个 `Thread.MIN_PRIORITY` 守护线程 `aha-ndjson-writer`，空闲时阻塞在 `queue.take()` 零 CPU 唤醒；有数据时每批最多 `drainTo(batch, 31)` 合并写入并 `flush`。
- **多进程安全分片命名与跨进程锁**：
  - 主进程保持 `capture-%013d-%04d.jsonl` 兼容命名，子进程自动附加清洗后的进程后缀标签 `capture-<processTag>-%013d-%04d.jsonl`（例如 `capture-appbrand1-...jsonl`、`capture-tools-...jsonl`），彻底避免多进程并发写同一分片造成行交错；超过 `maxTotalBytes` 或 `maxFiles` 时按修改时间淘汰最旧非活跃分片；
  - 共享状态文件 `auth_snapshot.json` 与 `captured_endpoints.idx` 写入前均通过 [CaptureFileLock.java](../app/src/main/java/com/aha/zygisk/capture/CaptureFileLock.java)（同目录 `.auth_snapshot.lock` / `.captured_endpoints.lock` + `FileChannel.tryLock()` + JVM 内同路径互斥锁 + Fail-Open 短重试）执行 **Reload-Merge-AtomicRename**，确保多进程并发刷盘按时间戳与完整度单调合并零数据丢失。

### 4.2 NDJSON 逐字段 Schema 表（`CaptureRecord.toJsonLine()`）
源码：[CaptureRecord.java](../app/src/main/java/com/aha/zygisk/capture/CaptureRecord.java)

每一行为严格符合 RFC 8259 的单行 JSON 对象，包含 27 个固定字段以及 2 个子应用可选字段（非空时输出，完全兼容旧分片）：

| 字段名 | JSON 类型 | 说明 |
| --- | --- | --- |
| `timestamp_ms` | integer | 请求发起时的 Unix 毫秒时间戳 |
| `process_name` | string | 目标进程名（如 `com.example.app`、`com.tencent.mm:appbrand1`） |
| `package_name` | string | 目标应用包名 |
| `sub_app_id` | string（可选） | 容器内子应用/小程序唯一标识（如 `wx...`），主进程为空时省略 |
| `sub_app_name` | string（可选） | 容器内子应用/小程序可读名称，为空时省略 |
| `stack` | string | 捕获来源网络栈（`okhttp` / `ttnet` / `mtop` / `jsse-tls` / `appbrand-jsapi` / `wechat-netscene` / `imported-*` 等） |
| `method` | string | 请求方法（`GET` / `POST` / `MTOP` 等） |
| `url` | string | 完整原始请求 URL（或 MTOP 合成地址 `mtop://...`） |
| `host` | string | 小写主机名 |
| `path` | string | 原始请求路径（不含 query） |
| `normalized_path` | string | 归一化路径模板（含 `{id}`/`{uuid}`/`{token}`） |
| `endpoint_key` | string | 端点聚合键 `<METHOD> <host><normalized_path>` |
| `query_params` | object (`string -> string[]`) | 解码后的多值查询参数映射 |
| `request_headers` | object (`string -> string`) | 原始请求头键值对 |
| `request_content_type` | string | 请求正文 `Content-Type` |
| `request_body` | string | 原始请求正文文本（OkHttp 默认上限 64 KiB） |
| `request_body_truncated` | boolean | 请求体是否因超长被截断 |
| `status_code` | integer | HTTP/MTOP 状态码；网络异常时为 `0` |
| `response_headers` | object (`string -> string`) | 原始响应头键值对 |
| `response_content_type` | string | 响应正文 `Content-Type` |
| `response_body` | string | 原始响应正文文本（默认上限 128 KiB） |
| `response_body_truncated` | boolean | 响应体是否因超长被截断 |
| `duration_ms` | integer | 请求端到端耗时（毫秒） |
| `error` | string | 异常类型与消息摘要；正常响应为空串 |
| `page_activity` | string | 请求发起时最近前台 Activity 全限定类名 |
| `page_offset_ms` | integer | 请求相对最近切页的毫秒偏移；未知为 `-1` |
| `schema_fingerprint` | string | 响应结构指纹（如 `json:a1b2c3d4e5f60708`） |
| `sample_reason` | string | 采样放行原因（`ACCEPT_INITIAL` / `ACCEPT_CONTRAST` / `ACCEPT_ERROR_RESERVE` / `ACCEPT_VARIANT_RESERVE` / `ACCEPT_COMPLETENESS_UPGRADE`） |
| `duplicate_suppressed_count` | integer | 本条写出前同分组累计抑制的重复请求次数 |

**真实样例行（格式化展示，实际落盘为单行）**：

```json
{
  "timestamp_ms": 1735689601200,
  "process_name": "com.example.shop",
  "package_name": "com.example.shop",
  "stack": "okhttp",
  "method": "GET",
  "url": "https://api.example.com/v1/items/10086?page=1&sort=hot",
  "host": "api.example.com",
  "path": "/v1/items/10086",
  "normalized_path": "/v1/items/{id}",
  "endpoint_key": "GET api.example.com/v1/items/{id}",
  "query_params": {"page": ["1"], "sort": ["hot"]},
  "request_headers": {"User-Agent": "ShopApp/9.0", "X-Session": "raw-demo-token"},
  "request_content_type": "",
  "request_body": "",
  "request_body_truncated": false,
  "status_code": 200,
  "response_headers": {"Content-Type": "application/json; charset=utf-8"},
  "response_content_type": "application/json; charset=utf-8",
  "response_body": "{\"code\":0,\"data\":{\"id\":10086,\"title\":\"Keyboard\",\"has_more\":true}}",
  "response_body_truncated": false,
  "duration_ms": 42,
  "error": "",
  "page_activity": "com.example.shop.ui.ItemListActivity",
  "page_offset_ms": 380,
  "schema_fingerprint": "json:4f91a0e32d18c7b1",
  "sample_reason": "ACCEPT_INITIAL",
  "duplicate_suppressed_count": 0
}
```

### 4.3 原始保留与脱敏扩展口（`CaptureRecordProcessor`）
源码：[CaptureRecordProcessor.java](../app/src/main/java/com/aha/zygisk/capture/CaptureRecordProcessor.java)

- 默认配置下，`TrafficProbePlugin` 传入 **`CaptureRecordProcessor.PASSTHROUGH`**，原样保留完整原始报文便于下游无损蒸馏协议。
- 需要引入脱敏与敏感域过滤时，只需实现函数式接口 `CaptureRecord process(CaptureRecord record)`（返回改写后的脱敏记录，或返回 `null` 直接丢弃敏感域记录，计数计入 `CapturePipeline.getDroppedByProcessor()`）并在构造 `TrafficProbePlugin` 时注入，无需改动采集器与写盘器代码。
