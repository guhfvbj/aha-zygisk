# 01. AHA 系统架构与技术路线

本文档为 **AHA**（`aha-zygisk`，`v0.2.0`）正式开发体系的总览规格，定义项目的总体目标、端侧/进程外职责边界、全仓库模块依赖矩阵、线程与锁模型、强弱引用所有权边界、资源预算红线与故障降级策略。

> **AHA — Agents Harness Apps.**
> *Your apps become your agent's abilities.* / 你的应用，成为智能体的能力。

相关专题文档：
- [02. Native Zygisk 加载器与 Companion 协议详尽规格](02-native-loader-and-protocol.md)
- [03. 零 ART Hook 网络探测与精准冗余采集详尽规格](03-probes-and-capture-spec.md)
- [04. AHA Bridge、AHA Distiller 与 AHA MCP 接入详尽规格](04-host-bridge-and-distillation.md)
- [05. 正式开发、构建、测试与真机联调手册](05-build-test-and-dev-guide.md)

---

## 1. 总体目标与端侧/进程外边界

### 1.1 总体产品目标
`aha-zygisk` 致力于在 Android 9–17（API 28–37）设备上构建一套**独立、零 ART Hook、零 APK 依赖、低功耗且多应用隔离的端侧流量采集与轻量协议执行底座（AHA Runtime / AHA Bridge）**：
1. 在用户日常正常使用手机内常用应用的过程中，在白名单目标进程内以纯 Java 机制静默观测主流网络栈责任链，经过热路径噪音剔除与精准冗余采样后，异步导出高信噪比的原始 NDJSON（`.jsonl`）流量样本；
2. 由宿主进程外的离线/异步蒸馏流水线（以 **AHA Distiller** `tools/distill_ndjson.py` 为确定性预处理入口，结合大模型语义分析）将原始报文归约为声明式协议契约与工具定义，并在宿主应用升级发生接口漂移时自动增量更新；
3. 由进程外统一工具协议网关（**AHA MCP** `tools/aha_mcp.py` 与 **`aha` CLI** `tools/aha_cli.py`）向个人 AI 智能体暴露结构化工具集，优先零进程复用 `auth_snapshot.json`，必要时按需调度端侧 **AHA Bridge** 复用宿主原生网络客户端与会话上下文。

### 1.2 架构分工原则：端侧宿主轻薄、控制与分析在进程外

| 运行域 | 承载位置 | 承担职责 | 明确禁止 |
| --- | --- | --- | --- |
| **Native 加载层（AHA Runtime Native）** | Zygote 分叉后的应用进程 + Root Companion Daemon | 校验 `scope.conf` 白名单、传输 `sealed memfd` DEX、移交 `InMemoryDexClassLoader` 并立即 `dlclose` 卸载 `.so` | 不驻留 `.so`、不留跨 `preAppSpecialize` 打开 FD、不在非目标进程执行任何逻辑 |
| **Java 端侧容器层（AHA Runtime + AHA Bridge）** | 白名单目标应用进程内（JVM） | 多栈零 ART Hook 网络探测、热路径噪音过滤、精准冗余采样、异步 NDJSON 轮转落盘、被动鉴权快照、弱引用客户端登记与声明式协议执行桥 | **严禁**内置 MCP 服务端、大模型推理、复杂全局聚类、常驻高频轮询定时器或持久 WakeLock |
| **进程外控制与分析面（AHA Distiller / `aha` / AHA MCP / AHA Console）** | 独立工具脚本 / 守护服务 / Root WebUI | 原始 `.jsonl` 归约与蒸馏、大模型语义契约生成、响应裁剪与样本诊断、接口漂移追踪、MCP / CLI 网关暴露与按需调度 | 不依赖外部 Hook 框架，不修改系统框架服务 |

### 1.3 整体技术路线闭环

```mermaid
flowchart LR
    subgraph Root["Root Companion（单真源活跃目录）"]
        SC["/data/adb/modules/aha_zygisk/scope.conf"]
        DX["/data/adb/modules/aha_zygisk/dex/classes.dex"]
        CM["CompanionScopeCache + CompanionDexCache"]
        SC --> CM
        DX --> CM
    end

    subgraph AppProc["目标应用进程（AHA Runtime，零 ART Hook，.so 加载即卸载）"]
        NATIVE["libaha_zygisk.so<br/>preAppSpecialize -> postAppSpecialize -> dlclose"]
        BOOT["ZygiskEntry -> RuntimeBootstrap -> PluginRegistry"]
        PROBE["TrafficProbePlugin<br/>(Retrofit / OkHttp / TTNet / MTOP / JsseTls)"]
        CAP["CapturePipeline<br/>NoiseFilter -> PageTracker -> Sampler -> Processor -> RotatingNdjsonWriter"]
        REG["HostClientRegistry (WeakReference)"]
        BRIDGE["AHA Bridge: HostBridgeServer + CompositeProtocolExecutor<br/>(OkHttpProtocolExecutor / MtopProtocolExecutor)"]
        NATIVE --> BOOT --> PROBE
        PROBE --> CAP
        PROBE -.-> REG --> BRIDGE
    end

    subgraph OutOfProc["进程外控制与分析面"]
        JSONL["私有目录轮转原始 .jsonl 分片<br/>（aha_captures/capture-*.jsonl）"]
        DISTILL["AHA Distiller (tools/distill_ndjson.py) + LLM 语义蒸馏"]
        CONTRACT["声明式协议契约 & 工具定义"]
        GW["AHA MCP (tools/aha_mcp.py) / aha CLI (tools/aha_cli.py)"]
        AI["个人 AI 智能体"]
        JSONL --> DISTILL --> CONTRACT --> GW <--> AI
    end

    CM <-->|"Unix Socket + SCM_RIGHTS"| NATIVE
    CAP --> JSONL
    GW <-.->|"快照优先 / 按需本地回环 IPC 调度"| BRIDGE
```

---

## 2. 模块与包依赖矩阵

全仓库代码划分为 Native、Java（5 个子包 + 2 个根入口类）、刷机模板与 WebUI、进程外工具四个部分，依赖方向严格单向无环：

| 模块 / 包 | 核心源码文件 | 直接依赖 | 职责摘要 |
| --- | --- | --- | --- |
| **Native (`app/src/main/cpp/`)** | `zygisk.hpp`、`scope.hpp`、`zygisk_entry.cpp`、`CMakeLists.txt` | POSIX/Linux libc、`liblog`、JNI（零 C++ STL） | 多进程白名单校验、双 `stat` 快照读取、`sealed memfd` 缓存与传输、`InMemoryDexClassLoader` 移交与自动 `dlclose` |
| **根入口 (`com.aha.zygisk`)** | `ZygiskEntry`、`RuntimeBootstrap` | `runtime`、`probe`、`bridge`、`sample`、`BuildConfig` | JNI 静态入口、保活 DEX `ByteBuffer`、等待真实 `Application`、注册内置插件、监听延迟 `Application` 替换 |
| **核心运行时 (`com.aha.zygisk.runtime`)** | `AppRuntimeContext`、`HostPlugin`、`PluginRegistry`、`ChainProxySupport`、`ObjectGraphScanner`、`DexStaticHolderIndexer`、`RuntimeLogger`、`WeakIdentitySet` | 仅 JDK & Android SDK API 28+ | 进程上下文与反射缓存、插件 SPI 与路由、纯 Java 全接口动态代理与 COW 原子替换、有界 BFS 对象扫描与静态持有索引、环形日志、弱引用身份集合 |
| **流量采集 (`com.aha.zygisk.capture`)** | `CaptureRecord`、`CaptureObservationScope`、`SettledEndpointRegistry`、`CapturePolicyRegistry`、`CapturedEndpointIndex`、`AuthSnapshotVault`、`TrafficNoiseFilter`、`EndpointNormalizer`、`PreciseRedundancySampler`、`PageContextTracker`、`CaptureRecordProcessor`、`CaptureSink`、`RotatingNdjsonWriter`、`CapturePipeline` | `runtime.RuntimeLogger`、Android `ActivityLifecycleCallbacks` | 跨层抑制作用域、已沉淀与策略过滤、单调完整度索引、被动鉴权快照、热路径噪音过滤、路径归一化与 JSON 结构指纹、精准冗余采样、前台页面上下文、非阻塞异步 NDJSON 轮转落盘 |
| **宿主桥接 (`com.aha.zygisk.bridge`)** | `HostClientRegistry`、`HostBridgeServer`、`ProtocolRequest`、`ProtocolResponse`、`HostProtocolExecutor`、`OkHttpProtocolExecutor`、`MtopProtocolExecutor`、`CompositeProtocolExecutor` | `runtime.AppRuntimeContext`、`capture` | 弱引用宿主网络客户端注册表、本地 `127.0.0.1` 鉴权回环 JSON-RPC 桥、声明式请求/响应模型、纯 Java 反射执行 OkHttp（v3/v4）与 MTOP |
| **网络探测 (`com.aha.zygisk.probe`)** | `NetworkProbe`、`OkHttpNetworkProbe`、`RetrofitNetworkProbe`、`ByteDanceTtnetProbe`、`MtopNetworkProbe`、`JsseTlsNetworkProbe`、`TrafficProbePlugin`、`tls/AhaJsseProvider` 等 | `runtime`、`capture`、`bridge` | 多栈零 ART Hook 客户端发现、JSSE TLS 流解析、非破坏只读观测挂接、有限次延迟重扫、插件生命周期编排 |
| **示例插件 (`com.aha.zygisk.sample`)** | `SampleNoopPlugin` | `runtime` | 零第三方依赖最小参考插件 |
| **刷机模板与 AHA Console (`zygisk-module/`、`webui-src/`)** | `module.prop`、`scope.conf`、`customize.sh`、`action.sh`、`webui.sh`、`webroot/`、`webui-src/`、`META-INF/...` | `/system/bin/sh`、`awk`、`sha256sum`、`mktemp`、Vue 3 + Vite（离线构建） | 安装校验、活跃 `scope.conf` 保护、原子热同步发布、只读运行态诊断与内置离线管理面板 |
| **进程外工具 (`tools/`)** | `aha`、`aha_cli.py`、`aha_mcp.py`、`distill_ndjson.py`、`response_formatter.py`、`response_sample_store.py`、`tests/` | Python 3 标准库 | 原始 `.jsonl` 聚合蒸馏、响应裁剪与样本留存、统一 CLI 管理与调用、标准 MCP stdio 服务端 |

---

## 3. 线程模型、锁粒度与对象所有权边界

### 3.1 线程模型

| 线程名称 | 所属类 | 类型 / 优先级 | 生命周期与退出条件 | 稳态驻留 |
| --- | --- | --- | --- | --- |
| `aha-app-wait` | `ZygiskEntry` | Daemon / 默认 | 每 `150ms` 轮询 `resolveCurrentApplication()`，最多 `200` 轮（`30s`）；命中真实 `Application`（跳过前 `30` 轮 Stub 宽限）后移交 `RuntimeBootstrap.start` 并立即退出 | **否（退出）** |
| `aha-app-watch` | `RuntimeBootstrap` | Daemon / 默认 | 每 `2000ms` 巡检 1 次 `Application` 替换，固定 `6` 轮（约 `12s`）或无挂载插件时退出 | **否（退出）** |
| `aha-probe-rescan` | `TrafficProbePlugin` | Daemon / 默认 | 按 `[1500ms, 3000ms, 6000ms, 10000ms]` 执行 4 轮延迟重扫捕获懒加载客户端，跑完或 `onDetach()` 中断即退出 | **否（退出）** |
| `aha-act-rescan` | `TrafficProbePlugin` | Daemon / 默认 | 首次进入新 Activity 类时按 3s 防抖触发增量补扫（上限 6 次），扫完立即退出 | **否（退出）** |
| `aha-ndjson-writer` | `RotatingNdjsonWriter` | Daemon / `Thread.MIN_PRIORITY` | 首次有采样记录 `offer()` 时懒启动；无事件时阻塞在 `ArrayBlockingQueue.take()` 完全休眠；`close()` 时收到 `STOP_SENTINEL` 刷盘退出 | **仅在产生捕获后按需休眠（0 空转）** |
| `aha-bridge-accept` / `aha-bridge-worker` | `HostBridgeServer` | Daemon / 默认 | 监听 `127.0.0.1:0` 回环连接（阻塞 `accept()`，0 空转），最多 4 个按需工作线程 | **仅阻塞等待本地 IPC（0 空转）** |

> 关键约束：对于未命中 `scope.conf` 的进程，上述线程数恒为 **0**；对于命中的进程，在启动窗口（约 20.5 秒）结束后，除阻塞休眠等待事件的 `aha-ndjson-writer` 与 `aha-bridge-accept` 外，其余守护线程全部自然终止。

### 3.2 锁粒度与死锁防护
所有锁均保持单一职责、极短临界区且**绝不在持锁期间执行外部回调或 I/O**：

| 锁对象 | 所属组件 | 保护状态 | 持锁特性 |
| --- | --- | --- | --- |
| `g_scope_cache.mu` | `zygisk_entry.cpp` (Companion) | `CompanionScopeCache` | 仅在锁内更新白名单快照与匹配；当需要清理 DEX 缓存时**先释放 `g_scope_cache.mu` 再获取 `g_dex_cache.mu`**，杜绝嵌套锁 |
| `g_dex_cache.mu` | `zygisk_entry.cpp` (Companion) | `CompanionDexCache` | 仅保护 `memfd` / 原始字节缓存刷新与 `F_DUPFD_CLOEXEC` 复制 |
| `PluginRegistry.lock` | `PluginRegistry` | `pluginsById` | 路由匹配时先拷贝快照再在锁外遍历 |
| `WeakIdentitySet.lock` | `WeakIdentitySet` | `ReferenceQueue` + `HashSet<IdentityKey>` | O(1) 队列回收与身份查找，不调用目标对象的 `equals`/`hashCode` |
| `HostClientRegistry.lock` | `HostClientRegistry` | `EnumMap<ClientType, List<WeakSlot>>` | 仅做弱引用清理与列表拷贝，绝不调用宿主客户端方法 |
| `PreciseRedundancySampler.lock` | `PreciseRedundancySampler` | `groups` LRU + `recentCrossLayer` | 仅做内存哈希判定与计数更新，不执行网络/磁盘操作 |
| `RuntimeLogger.ring` | `RuntimeLogger` | `ArrayDeque<String>` | 仅保护环形入队与快照拷贝；`Listener` 通知在锁外经 `CopyOnWriteArrayList` 遍历 |
| `MtopNetworkProbe.startTimestampsByCtx` | `MtopNetworkProbe` | `Collections.synchronizedMap(new WeakHashMap<>())` | 单次 O(1) `put`/`remove` 记录时间戳 |

### 3.3 对象所有权（强引用 vs 弱引用边界）

| 引用关系 | 持有方 | 引用强度 | 设计理由 |
| --- | --- | --- | --- |
| `keepAliveDexBuffer` | `ZygiskEntry` | **强引用** | 防止 `InMemoryDexClassLoader` 底层 `DirectByteBuffer` 在运行期被 GC 回收导致类定义失效 |
| `activeContext` / `Application` | `RuntimeBootstrap` / `AppRuntimeContext` | **强引用** | 仅持有当前活跃的进程级 `Application`（宿主自身进程全局单实例），发生替换时覆盖旧引用 |
| 已发现/已挂载宿主客户端（`OkHttpClient`、`Retrofit`、`FilterManager`） | `OkHttpNetworkProbe` / `RetrofitNetworkProbe` / `ByteDanceTtnetProbe` / `MtopNetworkProbe` | **弱引用（`WeakIdentitySet`）** | 宿主重建或销毁网络客户端时旧对象可被 GC 立即回收，零内存滞留 |
| 供协议桥复用的宿主客户端 | `HostClientRegistry` | **弱引用（`WeakReference`）** | 防止短生命周期客户端被桥接层滞留，每次查询/注册自动清理已回收条目 |
| MTOP 在途请求上下文耗时映射 | `MtopNetworkProbe` | **弱引用键（`WeakHashMap`）** | 即使请求异常中断未走到 `doAfter`，`MtopContext` 仍可随请求结束被正常 GC |
| `FIELD_CACHE` / `METHOD_CACHE` | `AppRuntimeContext` | 强引用 `Class<?>` 键（受宿主类加载器生命周期约束） | 仅缓存少量已解析的 `Field`/`Method` 反射句柄，消除热路径重复父类遍历 |

---

## 4. 内存、CPU、磁盘与唤醒预算表

| 资源维度 | 默认预算上限 | 源码配置常量 / 实现位置 |
| --- | --- | --- |
| 非目标进程常驻开销 | 0 线程 / 0 Java 类 / 0 `.so` 映射 | `zygisk_entry.cpp` (`DLCLOSE_MODULE_LIBRARY`) |
| 目标进程原生 `.so` 常驻 | 0 映射 / 0 遗留 FD | `zygisk_entry.cpp` (`DlcloseGuard` + `close(recvFd)` + `munmap`) |
| `scope.conf` 单文件上限 | `64 KiB` / 最多 `256` 条 / 单名 ≤ `255` 字节 | `scope.hpp`: `kMaxScopeBytes`, `kMaxScopeEntries`, `kMaxProcessNameLen` |
| DEX 载荷上限 | `16 MiB`（单 `classes.dex`） | `zygisk_entry.cpp`: `kMaxDexBytes`; `app/build.gradle.kts`: `maxDexBytes` |
| Companion IPC 超时 | `1500 ms`（收发双超时） | `zygisk_entry.cpp`: `kCompanionSocketTimeoutMs` |
| 内存环形日志上限 | `512` 条 × 单行 `1024` 字符（< 1 MB） | `RuntimeLogger`: `DEFAULT_CAPACITY`, `DEFAULT_MAX_LINE_LENGTH` |
| 对象图单次扫描预算 | 深度 `4` / 节点 `256` / 匹配 `16` / 耗时 `50 ms` | `ObjectGraphScanner.ScanBudget`: `DEFAULT_MAX_*` |
| 噪音过滤体大小上限 | 请求 `256 KiB` / 响应 `512 KiB` | `TrafficNoiseFilter`: `DEFAULT_MAX_REQUEST_BYTES`, `DEFAULT_MAX_RESPONSE_BYTES` |
| 单条报文抓取截断上限 | OkHttp 请求 `64 KiB` / 响应 `128 KiB`；MTOP 响应 `128 KiB` | `OkHttpNetworkProbe`: `MAX_REQUEST_BODY_BYTES` / `MAX_RESPONSE_BODY_BYTES`; `MtopNetworkProbe`: `MAX_BODY_CHARS` |
| 精准冗余分组与去重容量 | `128` 分组 LRU / `128` 跨层去重项（`1500 ms` 窗） | `PreciseRedundancySampler.Config.defaults()` |
| 异步写盘队列与磁盘配额 | 队列 `256` 条 / 单片 `512 KiB` / 总配额 `8 MiB` / 最多 `32` 片 | `RotatingNdjsonWriter`: `DEFAULT_*` |

---

## 5. 故障隔离与降级策略

1. **宿主网络调用绝对优先（异常隔离与透明传播）**：
   - `OkHttpNetworkProbe`、`ByteDanceTtnetProbe`、`MtopNetworkProbe` 与 `JsseTlsNetworkProbe` 在读取请求体、响应体或提交采样记录时全部以 `try/catch (Throwable)` 隔离观测逻辑；宿主自身抛出的 `IOException` 等业务异常经 `ChainProxySupport.invokeTarget` 自动解包 `InvocationTargetException` 后原样上抛，不改变宿主重试与错误处理逻辑。
   - `RuntimeBootstrap` 对每个 `HostPlugin` 的 `onAttach` / `onApplicationReplaced` / `onDetach` 均做独立异常隔离，单插件故障不影响其余插件与宿主运行。
2. **背压与写盘降级**：
   - 写盘队列（`ArrayBlockingQueue(256)`）满时 `RotatingNdjsonWriter.offer()` 立即非阻塞返回 `false` 并累加 `droppedQueueFull`，绝不阻塞宿主网络回调线程；
   - 若外部存储不可用，`RotatingNdjsonWriter.resolveDefaultCaptureDir` 自动降级到应用私有内部存储 `getFilesDir()/aha_captures`；单次写盘 I/O 异常会关闭损坏流并在下次写入时重新建片。
3. **R8 混淆与宿主版本演化兼容**：
   - `RetrofitNetworkProbe` 不强依赖类名 `retrofit2.Retrofit`，在混淆场景下通过 `Map` 缓存 + `baseUrl` + `callFactory` 组合结构特征识别并自动展开 2 层委托包装定位底层 `OkHttpClient`；
   - `OkHttpNetworkProbe` 通过鸭子类型（`interceptors` `List` 字段 + 单参 `newCall` 方法）与同包/元素接口遍历解析 `Interceptor` 接口，并兼容 `Collections.unmodifiableList` 字段的 `CopyOnWriteArrayList` 原子替换；
   - `OkHttpProtocolExecutor` 同时兼容 OkHttp 3（`RequestBody.create(MediaType, String)`）与 OkHttp 4（`RequestBody.create(String, MediaType)`）签名；
   - 当宿主版本升级导致响应结构变化时，`PreciseRedundancySampler` 凭借结构指纹预留槽位自动捕获新变体，供下游 `tools/distill_ndjson.py`（AHA Distiller）重新归约 Schema。
