# 01. ProtoHub 独立零 ART Hook Zygisk 运行时容器架构与技术路线

本文档阐述 `protohub-zygisk` 的总体产品目标、端侧与进程外架构分工、零 ART Hook 多栈网络探测与精准冗余采集设计、弱引用协议执行桥底座、原生与 Java 生命周期时序以及资源预算红线。

---

## 1. 总体目标与架构分工原则

### 1.1 总体目标
`protohub-zygisk` 面向个人 Android 设备构建一套**低功耗、零 ART Hook、多应用隔离的端侧协议采集与执行底座**：
- 在用户日常正常使用常用 Android 应用的过程中，以无感、只读、精准冗余的方式静默采集高信噪比原始网络交互流量；
- 通过进程外离线/异步分析与 AI 蒸馏流水线，将高频业务交互自动归约为声明式结构化协议契约与工具定义，并在宿主应用升级导致接口漂移时持续增量更新；
- 最终通过 **MCP（Model Context Protocol）或其他统一工具协议**将常用应用能力暴露为标准工具集，供个人 AI 助手稳定调用。

### 1.2 核心分工：端侧宿主轻薄、控制与分析在进程外

| 运行位置 | 承载组件 | 核心职责 | 明确边界 |
| --- | --- | --- | --- |
| **宿主进程内（Zygisk 容器）** | `libprotohub_zygisk.so`（加载后即卸载）+ `InMemoryDexClassLoader` Java 运行时（`probe/`、`capture/`、`bridge/`） | 1. 零 ART Hook 多栈网络只读探测；<br>2. 热路径噪音过滤、跨层去重、精准冗余采样与异步 NDJSON 轮转落盘；<br>3. 维护弱引用宿主客户端注册表与轻量声明式协议执行桥。 | 不在宿主进程内运行 MCP 服务端、大模型推理、复杂聚类分析或常驻高频轮询定时器。 |
| **宿主进程外（控制面与分析面）** | `tools/distill_ndjson.py`、离线/异步 AI 蒸馏管线、统一工具网关（MCP / HTTP JSON-RPC） | 1. 消费本地轮转 `.jsonl` 原始流量，归约参数角色、响应 Schema 与错误变体；<br>2. 结合 LLM 生成与增量更新声明式契约及工具定义；<br>3. 对个人 AI 助手暴露标准工具，并按需调度端侧执行桥。 | 不修改系统框架，不对非白名单应用产生任何常驻占用。 |

### 1.3 核心工程原则
1. **零外部框架依赖与零 APK 分发**：基于标准 `SingleArtifact.AAR` 提取 `classes.jar` 与双 ABI `.so`，经 `d8.jar` 编译单 `classes.dex` 并打包为标准 Zygisk 模块 ZIP，直接兼容 Magisk / KernelSU / SukiSU Ultra / APatch 与 Zygisk Next / ReZygisk。
2. **零 ART Hook，保留原生 JIT/AOT 性能**：不修改任何 `ArtMethod`，避免触发 ART 反优化开销与跨大版本 ART 内部结构兼容风险。
3. **严格多进程隔离与单真源配置**：Companion 仅以活跃目录 `/data/adb/modules/protohub_zygisk/` 为唯一真源；所有非白名单进程、`system_server`、`child zygote` 立即卸载；白名单进程在完成 `InMemoryDexClassLoader` 移交后同样通过 `DLCLOSE_MODULE_LIBRARY` 卸载 `.so`。
4. **免重启原子热更新**：`customize.sh` 采用同目录 `mktemp + chmod + mv` 原子替换发布 `dex/classes.dex` 且绝不覆盖用户活跃 `scope.conf`；Companion 通过双 `stat` 快照读取与 `F_GET_SEALS` 校验保障热更一致性，并在作用域清空时自动回收 DEX 缓存。

---

## 2. 端到端协议自动转换技术路线

```mermaid
flowchart LR
    subgraph OnDevice["宿主进程内（零 ART Hook，低功耗轻薄）"]
        APP["日常使用常用 App"] --> PROBES["多栈网络探测器<br/>(OkHttp / Retrofit / MTOP / 可扩展 HttpGroup)"]
        PROBES --> FILTER["TrafficNoiseFilter<br/>热路径噪音剔除"]
        FILTER --> SAMPLER["PreciseRedundancySampler<br/>跨层去重 + 精准冗余采样"]
        PAGE["PageContextTracker<br/>前台 Activity 轻量标记"] --> SAMPLER
        SAMPLER --> PROC["CaptureRecordProcessor<br/>（初期直通，预留脱敏扩展口）"]
        PROC --> WRITER["RotatingNdjsonWriter<br/>有界队列 + 单线程休眠写盘"]
        REG["HostClientRegistry<br/>WeakReference 存活客户端"]
        EXEC["CompositeProtocolExecutor<br/>OkHttp / MTOP 轻量反射执行桥"]
        PROBES -.-> REG
        REG --> EXEC
    end

    subgraph OutOfProc["宿主进程外（离线/异步蒸馏与统一工具暴露）"]
        NDJSON["本地轮转原始 .jsonl 文件<br/>（初期完整保留原始报文，后期接入脱敏治理）"]
        DISTILL["离线 / 异步蒸馏管线<br/>(tools/distill_ndjson.py + LLM 语义分析)"]
        CONTRACT["声明式协议契约 & 工具定义"]
        GW["统一工具协议网关<br/>(优先标准 MCP，预留 HTTP JSON-RPC)"]
        AI["个人 AI 助手"]
        NDJSON --> DISTILL --> CONTRACT --> GW <--> AI
    end

    WRITER --> NDJSON
    GW <-.->|"按需轻量 IPC 调度"| EXEC
```

---

## 3. 已落地核心模块架构

### 3.1 Native 多进程白名单与安全传输层（`app/src/main/cpp/`）
- **`scope.hpp`**：独立无依赖头文件（配 `app/src/test/cpp/scope_test.cpp` 单测），严格校验 Android 包名与可选 `:suffix` 进程名语法、长度（≤ 255 字节）、文件大小（≤ 64 KiB）与条目上限（≤ 256 条），拒绝含空字节或非法通配符的异常配置。
- **`zygisk_entry.cpp`**：
  - `preServerSpecialize`、`child zygote` 及未命中 `scope.conf` 的进程直接 `DLCLOSE_MODULE_LIBRARY` 卸载；凡用户显式写入活跃 `scope.conf` 的进程均正常接入。
  - Root Companion 仅读取活跃目录 `/data/adb/modules/protohub_zygisk/scope.conf` 与 `dex/classes.dex`，使用 `O_NOFOLLOW | O_NONBLOCK` 打开并在读前后执行双 `stat` 快照一致性比对；当作用域由非空变为空时主动关闭并释放缓存的 `memfd`。
  - 客户端通过 `recvmsg(MSG_CMSG_CLOEXEC)` 接收 `memfd` 后，校验 `F_GET_SEALS` 包含 `F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL` 及有效 `dex\n` 魔数，只读 `mmap` 后立即 `close(fd)`（跨 `preAppSpecialize` 零 FD 残留）。
  - `postAppSpecialize` 将映射零中间数组拷入 JVM `DirectByteBuffer` 并立即 `munmap`，经 `InMemoryDexClassLoader` 调用 `ZygiskEntry.onZygiskLoad(ByteBuffer, String, Method)` 后由 `DlcloseGuard` 强制 `dlclose` 卸载 `.so`。

### 3.2 多栈零 ART Hook 网络探测器（`com.protohub.zygisk.probe`）
- **`NetworkProbe` SPI 与 `TrafficProbePlugin`**：实现 `HostPlugin` 并内置注册于 `RuntimeBootstrap`，启动后执行一次有界对象图扫描加有限次低频延迟重扫（默认 `1.5s / 3s / 6s / 10s` 四轮后线程自动退出），覆盖宿主懒加载的网络客户端。
- **`RetrofitNetworkProbe`**：同时支持标准 `retrofit2.Retrofit` 与 R8 混淆构建（通过 `Map` 缓存 + `baseUrl` + `callFactory` 组合结构特征识别），登记 Retrofit 实例并抽取底层 `OkHttpClient` 联动挂接。
- **`OkHttpNetworkProbe`**：发现存活 `OkHttpClient`（直接扫描或来自 Retrofit/注册表），经 `ChainProxySupport.appendWithCopyOnWriteList` 原子挂入纯 Java `Interceptor` 动态代理（无缝兼容 `Collections.unmodifiableList` 字段），通过 `Response.peekBody(long)` 非破坏读取响应体，绝不消费宿主响应流，并跳过 `isOneShot()` 流式上传体。
- **`MtopNetworkProbe`**：扫描 `Mtop.instanceMap` -> `MtopConfig` -> `AbstractFilterManager`，以全接口 `Proxy` + `CopyOnWriteArrayList` 原子替换 `ExecuteCallBeforeFilter` / `ExecuteCallbackAfterFilter`（完整透传 `getName()` 与返回值），通过 `WeakHashMap` 无泄漏关联请求耗时。
- 后续扩展 `HttpGroup` 或其他私有网络框架时，仅需新增一个 `NetworkProbe` 实现并调用 `TrafficProbePlugin.registerProbe(...)`。

### 3.3 精准冗余采集与原始 NDJSON 导出管线（`com.protohub.zygisk.capture`）
- **热路径噪音过滤（`TrafficNoiseFilter`）**：在进入体克隆与入队之前零正则快速剔除静态资源（图片、音视频、字体、JS/CSS/WASM/压缩包）、埋点/心跳/日志上报端点、非业务二进制类型与超限大包。
- **端点归一化与轻量结构指纹（`EndpointNormalizer`）**：将路径中的数字 ID、UUID 与长随机 Token 归一化为 `{id}` / `{uuid}` / `{token}`，并对响应 JSON 执行有界递归下降形态遍历（忽略易变标量值，仅对键集合与值类型计算 FNV-1a 64-bit 结构指纹）。
- **精准冗余采样与跨层去重（`PreciseRedundancySampler`）**：
  - 维护固定容量的跨层去重时间窗，合并同一请求在多层探测器中的重复观测；
  - 按 `(endpointKey, sortedParamKeys)` 维护有界 LRU 分组表，每组保留有限份输入有差异的对照样本（覆盖分页游标与不同查询条件），精确抑制重复请求并累计 `duplicate_suppressed_count`；
  - 在普通 2xx 配额满后，仍为**非 2xx 错误状态**与**新出现的响应结构变体**分别保留独立预留槽位，保障下游蒸馏样本高信噪比且完整覆盖边界行为。
- **轻量页面上下文与原始异步导出（`PageContextTracker` + `CaptureRecordProcessor` + `RotatingNdjsonWriter`）**：
  - `PageContextTracker` 仅监听 `ActivityLifecycleCallbacks`，主线程零视图遍历，为记录附加 `page_activity` 与 `page_offset_ms`；
  - 初期 Demo 使用 `CaptureRecordProcessor.PASSTHROUGH` 完整保留原始头、参数与正文（不做脱敏），以保障离线分析无损还原会话与分页语义；后期可配置脱敏与敏感域排除可直接插入该处理器接口，无需改动探测器或写盘器；
  - `RotatingNdjsonWriter` 采用有界 `ArrayBlockingQueue` + 单线程阻塞休眠（`queue.take()`，零空转轮询、零 WakeLock），按单文件字节上限自动切分 `.jsonl` 并按总字节/文件数硬配额自动淘汰最旧分片。

### 3.4 弱引用客户端注册表与轻量协议执行桥（`com.protohub.zygisk.bridge`）
- **`HostClientRegistry`**：全部以 `WeakReference` 保存探测到的 `OkHttpClient` / `Retrofit` / `Mtop` 实例，按对象同一性去重并自动清理已回收条目，绝不阻碍宿主 GC。
- **`ProtocolRequest` / `ProtocolResponse` / `HostProtocolExecutor`**：定义与传输栈解耦的声明式请求/响应模型，提供 `OkHttpProtocolExecutor`（兼容 OkHttp 3/4 `RequestBody.create` 签名）、`MtopProtocolExecutor` 与 `CompositeProtocolExecutor`，供进程外统一工具网关按需复用宿主原生客户端与会话上下文发起请求。

### 3.5 进程外离线 NDJSON 蒸馏原型（`tools/distill_ndjson.py`）
- 纯 Python 标准库实现，消费端侧导出的 `.jsonl` 原始流量文件或目录，按 `(package_name, endpoint_key)` 聚合请求：
  - 推断查询参数与 JSON 请求体字段的角色（`required`/`optional`、`constant_value`、`enum_candidates`、`pagination_candidate` 与类型集合）；
  - 递归合并 2xx 响应为带字段出现率（`presence_ratio`）与可空性（`nullable`）的 JSON Schema 树；
  - 独立汇总非 2xx 错误变体及其错误响应结构；
  - 生成可直接交给大模型细化或由 MCP 网关消费的声明式工具契约草案 JSON。

---

## 4. Native 与 Java 生命周期时序

```mermaid
sequenceDiagram
    participant Z as Zygote / App Process
    participant N as libprotohub_zygisk.so
    participant C as Root Companion Daemon
    participant J as ZygiskEntry / RuntimeBootstrap
    participant P as TrafficProbePlugin

    Z->>N: preAppSpecialize(args)
    N->>C: connectCompanion() + [Magic, nameLen, nice_name]
    C->>C: 单真源双 stat 快照读取活跃 scope.conf
    alt 未命中白名单或模块禁用
        C-->>N: NotScoped
        N->>Z: DLCLOSE_MODULE_LIBRARY & return
    else 命中白名单
        C->>C: 双 stat 校验刷新 sealed memfd
        C-->>N: Memfd + SCM_RIGHTS(fd)
        N->>N: 校验 F_GET_SEALS + mmap + 立即 close(fd)
    end

    Z->>N: postAppSpecialize(args)
    N->>N: DirectByteBuffer 拷贝 + 立即 munmap
    N->>J: InMemoryDexClassLoader -> ZygiskEntry.onZygiskLoad(buf, proc, curAppMethod)
    N->>Z: DlcloseGuard -> DLCLOSE_MODULE_LIBRARY（.so 彻底卸载）

    J->>J: protohub-app-wait 等待真实 Application 就绪
    J->>P: RuntimeBootstrap 路由并调用 onAttach(AppRuntimeContext)
    P->>P: 挂载 PageContextTracker + 启动单轮探测 + 有限次延迟重扫后退出
    opt 宿主替换 Application
        J->>P: 调用 onApplicationReplaced(updatedContext)
    end
```

---

## 5. 内存、线程与功耗预算红线

| 指标维度 | 预算红线 | 工程保障机制 |
| --- | --- | --- |
| **非目标进程开销** | 0 线程、0 Java 加载、0 `.so` 常驻 | `preAppSpecialize` 单次 Companion 判定未命中即 `DLCLOSE_MODULE_LIBRARY` |
| **目标进程原生常驻** | 0 个常驻模块 `.so` 映射、0 个跨阶段泄漏 FD | `memfd` 校验封存后即 `mmap + close`；`postAppSpecialize` 拷入 `DirectByteBuffer` 后即 `munmap` 并强制 `dlclose` |
| **后台线程约束** | 探测重扫线程有限次执行后退出；写盘器最多 1 个阻塞休眠守护线程 | 禁止常驻高频轮询定时器与 WakeLock；无采集事件时写盘线程在 `queue.take()` 完全休眠 |
| **内存与队列封顶** | `RuntimeLogger` 默认 512 行 × 1024 字符；采样分组表默认 128 组 LRU；写盘队列默认 256 条 | 全部缓存与队列采用硬容量上限，背压时非阻塞丢弃并计数 |
| **对象图扫描预算** | 默认 `maxDepth = 4`、`maxNodes = 256`、`maxMatches = 16`、`maxTimeMs = 50ms` | `ObjectGraphScanner` 硬性截断深度、节点数、结果数与耗时 |
| **热路径耗时** | 同步网络回调路径仅做噪音过滤与非阻塞入队（< 0.1 ms） | 噪音直接短路返回不克隆正文；严禁在网络/主线程执行同步磁盘 I/O |
| **本地磁盘配额** | 单分片默认 512 KiB，总配额默认 8 MiB / 32 分片 | `RotatingNdjsonWriter` 超限自动淘汰最旧分片 |

---

## 6. 长期演进技术方向

在当前已落地的零 ART Hook 探测底座、精准冗余采集管线、弱引用执行桥与离线 NDJSON 蒸馏原型基础上，整体技术路线将围绕以下方向持续演进：
1. **扩展网络栈覆盖**：依托 `NetworkProbe` SPI 逐步补齐 `HttpGroup` 等常见移动端网络框架适配器。
2. **完善离线与异步 AI 蒸馏闭环**：将 `tools/distill_ndjson.py` 输出的结构化草案接入大模型语义分析，自动归纳业务意图、工具说明与响应裁剪模板，并基于结构指纹自动感知宿主升级后的接口漂移并增量更新契约。
3. **进程外统一工具协议网关**：构建独立于宿主进程的 MCP（预留 HTTP JSON-RPC）工具网关，按需调度端侧 `HostProtocolExecutor` 执行声明式请求，向个人 AI 助手稳定暴露结构化工具集。
4. **可配置脱敏与长期稳态治理**：在端到端闭环充分跑通后，通过 `CaptureRecordProcessor` 插件化接入可配置字段脱敏、敏感业务域排除（认证、支付、私信等）、契约变更审批与一键回滚，保障长期日常运行的隐私与稳态可靠性。
