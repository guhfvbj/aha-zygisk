# 01. ProtoHub 独立零 ART Hook Zygisk 容器架构与技术路线

本文档阐述 `protohub-zygisk` 的总体目标、端侧与进程外的架构分工、从日常静默探测到 AI 自主蒸馏与 MCP 工具暴露的整体技术路线，以及底层的生命周期与资源预算约束。

---

## 1. 总体目标与架构分工

### 1.1 总体目标
`protohub-zygisk` 作为手机端协议自动化体系的底层底座，核心目标非常明确：
- 以独立、零 ART Hook 的 Zygisk 容器承载多应用托管与免重启热更；
- 在用户日常正常使用手机内常用软件的过程中，由容器在后台静默通过探测器读取网络交互流量；
- 将采集到的流量交由 AI 自主分析，把常用软件的核心业务能力逐步蒸馏为结构化协议接口，并在接口变化时自动更新工具定义；
- 通过 **MCP（Model Context Protocol）或其他统一工具协议**将蒸馏出的能力暴露为工具集，供个人 AI 助手直接调用。

### 1.2 核心分工：端侧宿主轻薄，控制与分析在进程外
为保障宿主应用的流畅度、低功耗与架构可维护性，系统严格划分**宿主进程内**与**宿主进程外**两条边界：

| 层次 | 运行位置 | 职责范围 | 明确禁止事项 |
| --- | --- | --- | --- |
| **宿主进程内层（Zygisk 容器）** | 白名单目标 App 进程 | 1. 零 ART Hook 网络栈只读探测与非阻塞异步采集；<br>2. 按需响应进程外网关调度，复用宿主原生网络客户端与会话上下文执行轻量协议调用并返回结构化结果。 | 不在宿主进程内运行 MCP 服务端、大模型推理、复杂聚类分析、常驻重型调度器或无限增长内存缓存。 |
| **进程外控制与分析层（ProtoHub 网关与蒸馏管线）** | 独立后台守护 / 个人工作站 | 1. 接收与管理本地受控轮转流量缓冲；<br>2. 执行确定性聚类、AI 自主分析、声明式契约生成与漂移更新；<br>3. 运行标准 MCP / HTTP JSON-RPC 统一工具网关，面向个人 AI 助手暴露工具并按需调度端侧执行桥。 | 不依赖外部注入框架，不向非白名单进程常驻代码。 |

### 1.3 底层工程原则
1. **零外部框架依赖与零 APK 分发**：仅依赖官方 Zygisk API v5 头文件与标准 Android SDK/NDK，直接打包为单 `classes.dex` + 精简原生 `.so` 的标准模块 ZIP。
2. **零 ART Hook，保留原生执行性能**：不修改 `ArtMethod` 结构，不引入 inline/trampoline Hook 引擎，避免 ART 反优化（deoptimization）导致的性能与电量损耗。
3. **严格多进程隔离与零常驻原生占用**：非白名单进程、`system_server` 与 `child zygote` 立即卸载 `.so`；目标进程完成 `InMemoryDexClassLoader` 移交后同样强制 `dlclose` 卸载原生 `.so`。
4. **免重启迭代效率**：Root Companion 基于文件 `stat` 元数据感知 `scope.conf` 与 `dex/classes.dex` 变更，结合 `customize.sh` 的 `.so` SHA-256 比对与原子热同步，实现 Java 与白名单更新免重启生效。
5. **插件化 SPI 解耦**：将底层进程加载基础设施与上层探测插件、执行桥插件彻底拆开，通过 `HostPlugin`、`PluginRegistry`、`ChainProxySupport` 与 `ObjectGraphScanner` 提供统一抽象。

---

## 2. 整体技术路线

整套系统围绕 **「日常静默探测 -> 本地原始导出 -> AI 自主分析更新 -> MCP 工具暴露与按需执行」** 构成完整闭环：

```mermaid
flowchart LR
    subgraph Capture["1. 日常使用静默采集（宿主进程内，零 ART Hook）"]
        APP["日常使用常用 App"] --> PROBE["纯 Java 网络栈只读探测器<br/>(OkHttp / Retrofit / MTOP / HttpGroup)"]
        PROBE -->|"O(1) 非阻塞有界队列"| EXPORT["异步导出器"]
    end

    subgraph Storage["2. 本地受控轮转缓冲（单机进程外）"]
        RAW["本地轮转原始流量目录<br/>（初期 Demo 不做脱敏；后期再补脱敏治理）"]
    end

    subgraph Distill["3. AI 自主分析与工具更新（离线 / 异步管线）"]
        CLUSTER["确定性请求聚类 & 模板归约"] --> LLM["AI 自主语义分析<br/>识别业务意图 / 参数角色 / 响应 Schema"]
        LLM --> CONTRACT["声明式协议契约 & 工具定义"]
        DRIFT["接口变化检测"] -.->|"自动重新分析与增量更新"| CLUSTER
    end

    subgraph Expose["4. 统一工具暴露与按需执行（进程外网关 + 端侧轻桥）"]
        MCP["进程外统一工具网关<br/>(优先标准 MCP，预留 HTTP JSON-RPC)"]
        AI["个人 AI 助手"]
        BRIDGE["宿主内轻量协议执行桥<br/>(复用宿主原生客户端与会话上下文)"]
        CONTRACT --> MCP
        AI <-->|"MCP Tool Call / Structured JSON"| MCP
        MCP <-->|"轻量本地 IPC 按需调度"| BRIDGE
        BRIDGE -.->|"结构变化反馈"| DRIFT
    end

    EXPORT --> RAW
    RAW --> CLUSTER
```

### 2.1 日常使用静默探测
- 用户按日常习惯操作白名单内的常用 App，无需开启抓包代理、不改变原有交互方式。
- 容器通过纯 Java 机制（`ObjectGraphScanner` 定位网络客户端实例 + `ChainProxySupport` 包装责任链节点）静默适配 **OkHttp / Retrofit / MTOP / HttpGroup** 等常见网络栈。
- 网络回调线程只做 O(1) 引用读取并写入有界内存队列，由低优先级异步通道顺序导出到本地轮转缓冲，队列满时按策略丢弃非关键观测项，不阻塞主线程、不拖慢业务请求、不主动唤醒后台应用。

### 2.2 数据策略：初期 Demo 不做脱敏，后期再补脱敏治理
- **初期 Demo**：**不做脱敏处理**，在单机本地受控轮转目录中保留完整的原始请求与响应流量（请求头、查询参数、请求正文、响应全文与轻量页面上下文）。这样 AI 分析管线能够无损识别会话字段、分页游标、关联键与嵌套业务语义，尽快跑通端到端闭环。
- **后期加固**：在自动蒸馏与工具调用闭环稳定后，再引入可配置字段脱敏引擎、敏感业务域排除规则（如认证登录、支付交易、个人私信等）、外发前清洗以及分级磁盘留存治理。

### 2.3 AI 自主分析与工具更新
- 离线/异步蒸馏管线消费本地轮转流量，先用确定性算法按应用、端点、请求方法与响应结构做去重和聚类，再由 AI 自主归纳业务意图、工具名称与描述、参数角色（用户输入、常量/默认值、枚举、分页游标、宿主上下文会话字段）以及响应实体 Schema 与裁剪规则。
- 产物沉淀为纯声明式协议契约与工具定义，替代逐个应用手写硬编码；当宿主 App 升级造成字段或端点变化时，通过采样对比或执行桥反馈自动触发重新分析并增量更新工具定义。

### 2.4 MCP 暴露与宿主内轻量执行
- 进程外统一工具网关读取声明式协议契约并自动注册/热刷新工具，优先以标准 **MCP（Model Context Protocol）** 协议向个人 AI 助手提供调用入口，同时预留 **HTTP JSON-RPC** 等扩展协议适配能力。
- 当 AI 发起工具调用时，网关校验参数后经轻量本地 IPC 按需调度宿主进程内的**轻量协议执行桥**，直接复用宿主原生网络客户端与当前会话上下文发起请求，并将按 Schema 清洗后的结构化结果返回给 AI。

---

## 3. 总体分层架构

```mermaid
flowchart TD
    subgraph RootSpace["Root 空间（Zygisk Companion Daemon）"]
        SC["scope.conf<br/>多进程白名单（stat 缓存）"]
        DX["dex/classes.dex<br/>（热更新缓存）"]
        CM["CompanionMemfdCache<br/>sealed memfd + SCM_RIGHTS"]
        SC --> CM
        DX --> CM
    end

    subgraph NativeLayer["Native 加载层（libprotohub_zygisk.so，无 STL，16KB 页对齐）"]
        PRE["preAppSpecialize<br/>单次 Companion 握手判定 + mmap + close(fd)"]
        POST["postAppSpecialize<br/>DirectByteBuffer 零中间数组拷贝 + munmap"]
        DL["DlcloseGuard<br/>强制 DLCLOSE_MODULE_LIBRARY 卸载 .so"]
        PRE --> POST --> DL
    end

    subgraph JavaContainer["Java 零 ART Hook 运行时容器（InMemoryDexClassLoader）"]
        ZE["ZygiskEntry<br/>保活 DEX Buffer + Application 就绪等待"]
        RB["RuntimeBootstrap<br/>进程路由 + 生命周期管理 + Application 替换重绑"]
        PR["PluginRegistry<br/>exact / pkg:* / * 路由表"]
        CTX["AppRuntimeContext<br/>进程上下文 + 反射缓存"]
        LOG["RuntimeLogger<br/>有界环形日志 + Logcat"]
        ZE --> RB
        RB --> PR
        RB --> CTX
        RB --> LOG
    end

    subgraph PureJavaTools["纯 Java 通用观测与发现工具层"]
        CP["ChainProxySupport<br/>JDK Proxy + CopyOnWriteArrayList 原子替换"]
        OG["ObjectGraphScanner<br/>BFS 深度/节点/时间预算扫描器"]
    end

    subgraph InProcPlugins["宿主内轻量插件层（HostPlugin SPI）"]
        P0["SampleNoopPlugin（当前内置参考插件）"]
        P1["通用网络栈只读探测器（OkHttp/Retrofit/MTOP/HttpGroup）"]
        P2["宿主内轻量协议执行桥"]
    end

    subgraph OutOfProc["宿主进程外控制与分析面"]
        STORE["本地轮转流量存储（初期原始保留 / 后期脱敏治理）"]
        DISTILL["离线 / 异步 AI 蒸馏引擎 & 声明式契约仓库"]
        GW["统一工具协议网关（MCP / HTTP JSON-RPC）"]
        AGENT["个人 AI 助手"]
        STORE --> DISTILL --> GW <--> AGENT
    end

    CM <-->|"Unix Socket + SCM_RIGHTS"| PRE
    POST -->|"JNI onZygiskLoad(ByteBuffer, String, Method)"| ZE
    PR --> InProcPlugins
    InProcPlugins --> PureJavaTools
    InProcPlugins --> CTX
    P1 -.->|"非阻塞异步导出"| STORE
    GW <-.->|"按需轻量 IPC"| P2
```

---

## 4. 从单应用原型到通用容器的抽离对照

当前底座抽离自单应用验证成熟的纯 Zygisk 加载框架（`damai-ticket`），去除了所有具体业务协议、悬浮窗 UI、业务调度器与驱动耦合，并泛化为多进程通用容器：

| 层次 | 单应用原型（`damai-ticket`） | 通用容器（`protohub-zygisk`） | 泛化工程收益 |
| --- | --- | --- | --- |
| **构建与打包** | 固定 `damai_ticket` ID，链接特定静态驱动库 | 独立 `protohub_zygisk` ID（`v0.1.0`），移除第三方静态库依赖，保留 AGP 9.4 + API 37 + NDK 28.2 + 单 `classes.dex` + 16KB 页对齐 + `RelWithDebInfo`/`Debug` 校验 | 构建完全自包含，产物体积更小，跨设备复用零耦合 |
| **进程作用域** | 硬编码单一进程名字符串比对 | Companion 侧读取 `scope.conf` 多行白名单（支持 `#` 注释与 `stat` 热刷新），默认空配置不启用第三方包名 | 无需重新编译 `.so` 即可增删目标进程，无关进程零开销 |
| **Companion 协议** | 固定魔数拉取 DEX + 额外业务共享内存通道 | 单次精简握手协议（`CompanionRequestHeader + procName` -> `NotScoped / Memfd / Inline / Error`），保留 `CompanionMemfdCache` 与 `getModuleDir()` 兜底（兜底路径同样校验 `scope.conf`） | 减少一次进程间往返，未命中进程快速短路退出 |
| **热更新脚本** | `customize.sh` / `action.sh` 面向单包名 | 保留 SukiSU Ultra / KernelSU / APatch / Magisk + Zygisk Next 适配；升级时自动保留设备自定义 `scope.conf`，同 `.so` 哈希下原子热同步 `classes.dex` + `scope.conf` + `action.sh` + `module.prop`；`action.sh` 动态识别 ABI 并遍历白名单进程 | 多进程运维统一化，防止覆盖用户配置 |
| **Java 入口签名** | 多版本兼容重载，携带业务专用参数 | 精简统一 3 参数入口 `onZygiskLoad(ByteBuffer, String, Method)`，传入 DEX 缓冲区、进程名与预解析 `ActivityThread.currentApplication()` | 接口契约稳定简洁，易于长期演进 |
| **宿主生命周期管理** | 直接实例化业务状态机与悬浮窗 | `RuntimeBootstrap` + `PluginRegistry` + `HostPlugin` SPI，支持多阶段包装器 `Application` 替换重绑与单插件异常隔离 | 插件解耦，单插件异常不影响宿主或其他插件 |
| **观测与发现工具** | 与特定 MTOP 过滤链强耦合 | 抽离协议无关的 `ChainProxySupport`（全接口 `Proxy` + `CopyOnWriteArrayList` 原子替换 + 具体列表原地回退）与 `ObjectGraphScanner`（带深度/节点/时间预算的 BFS 扫描） | 可复用于 OkHttp、Retrofit、MTOP、HttpGroup 或任意责任链框架 |

> 底座已知待优化细节：当前 Companion 路径解析固定优先读取 `/data/adb/modules_update/protohub_zygisk/scope.conf`；若热更未重启前用户直接修改活跃目录 `/data/adb/modules/protohub_zygisk/scope.conf`，新修改会被旧副本遮蔽，后续底座完善时会调整为按 `mtime` 择新读取。

---

## 5. Native 与 Java 生命周期时序

```mermaid
sequenceDiagram
    participant Z as Zygote / App Process
    participant N as libprotohub_zygisk.so
    participant C as Root Companion Daemon
    participant J as ZygiskEntry / RuntimeBootstrap
    participant P as HostPlugin(s)

    Z->>N: preAppSpecialize(args)
    alt args 无效或 is_child_zygote == true
        N->>Z: setOption(DLCLOSE_MODULE_LIBRARY) & return
    else 常规应用进程
        N->>C: connectCompanion() + [Magic, nameLen, nice_name]
        C->>C: stat 校验刷新 scope.conf 缓存
        alt 未命中 scope.conf 或模块已禁用
            C-->>N: CompanionReply(size=0, mode=NotScoped)
            N->>Z: setOption(DLCLOSE_MODULE_LIBRARY) & return
        else 命中 scope.conf
            C->>C: stat 校验刷新 CompanionMemfdCache
            C-->>N: CompanionReply(size, mode=Memfd) + SCM_RIGHTS(sealed_mfd)
            N->>N: mmap(PROT_READ, MAP_PRIVATE) & 立即 close(sealed_mfd)
            Note over N: 跨 preAppSpecialize 零打开 FD 残留
        end
    end

    Z->>N: postAppSpecialize(args)
    N->>N: DirectByteBuffer.allocateDirect + put(mmapView)（零 byte[] 中间拷贝）
    N->>N: 立即 munmap(dex_ptr_)
    N->>J: InMemoryDexClassLoader -> loadClass(ZygiskEntry)
    N->>J: ToReflectedMethod(ActivityThread.currentApplication)
    N->>J: ZygiskEntry.onZygiskLoad(dexBuf, processName, currentAppMethod)
    N->>Z: DlcloseGuard 析构 -> setOption(DLCLOSE_MODULE_LIBRARY)
    Note over N: 原生 .so 卸载，进程内零常驻 Native 代码

    J->>J: 守护线程 protohub-app-wait 等待真实 Application（含 Stub 宽限）
    J->>J: RuntimeBootstrap.start(app, processName, classLoader)
    J->>P: 按 PluginRegistry 路由依次调用 onAttach(AppRuntimeContext)
    J->>J: 有限次低频巡检 protohub-app-watch（6 轮后退出）
    opt 宿主发生延迟 Application 替换
        J->>P: 调用 onApplicationReplaced(updatedContext)
    end
```

---

## 6. 零 ART Hook 观测与插件扩展模型

在 Android ART 运行时中，传统 inline/trampoline Hook 会破坏方法编译态元数据、阻止内联并触发反优化，拉高启动延迟、内存与跨 Android 版本的维护成本。本容器统一基于纯 Java 标准机制扩展：

- **对象发现（`ObjectGraphScanner`）**：从受控根节点（`Application`、注册表单例或插件 `RootProvider`）出发，执行带 `IdentityHashMap` 环路保护与硬预算上限的广度优先遍历，定位 OkHttp `OkHttpClient`、Retrofit `ServiceMethod`、MTOP `FilterManager`、`HttpGroup` 等网络栈对象。
- **责任链观测（`ChainProxySupport`）**：对目标节点构造实现其**全部运行时接口（含父接口）**的 JDK 动态代理（`java.lang.reflect.Proxy`），保留 `equals`/`hashCode`/`toString` 语义与原始异常传播（自动解包 `InvocationTargetException`）；通过 `CopyOnWriteArrayList` 原子替换列表字段（字段类型为 `LinkedList` 等具体列表时回退同步原地 `List.set`），避免并发遍历异常。
- **插件隔离（`HostPlugin` + `PluginRegistry`）**：插件通过 `targetProcesses()` 声明路由规则（精确进程名、`<package>:*` 或 `*`），容器对每个插件的 `onAttach`、`onApplicationReplaced` 与 `onDetach` 做独立异常隔离。

---

## 7. 内存、线程与功耗预算约束

为保证长期托管多款常用软件时对整机续航与前台流畅度几乎无感，容器与全部插件共同遵守以下资源红线：

| 指标维度 | 预算约束 | 工程保障机制 |
| --- | --- | --- |
| **非目标进程开销** | 0 线程、0 Java 加载、0 `.so` 常驻 | `preAppSpecialize` 单次 Companion 查询未命中即 `DLCLOSE_MODULE_LIBRARY` |
| **目标进程原生常驻** | 0 个常驻模块 `.so` 映射、0 个跨阶段泄漏 FD | `memfd` 收到后立即 `mmap + close`；`postAppSpecialize` 拷入 `DirectByteBuffer` 后立即 `munmap` 并由 `DlcloseGuard` 卸载 `.so` |
| **稳态后台线程数** | 基础容器稳态线程 = **0**；异步导出器最多 1 个按需休眠守护线程 | `protohub-app-wait` 与 `protohub-app-watch` 有限次后退出；写盘线程无事件时阻塞休眠，零空转轮询 |
| **内存日志与采集队列上限** | `RuntimeLogger` 默认 512 条 × 1024 字符（< 1 MB）；采集队列有界封顶 | 队列满时非阻塞丢弃并计数，禁止内存无限增长 |
| **本地轮转存储配额** | 单应用原始流量轮转目录设置总容量与文件数硬上限 | 超限自动淘汰最旧分片，防止占满手机存储 |
| **对象图扫描预算** | 默认 `maxDepth = 4`、`maxNodes = 256`、`maxMatches = 16`、`maxTimeMs = 50ms` | 硬性截断深度、节点数、结果数与耗时，跳过值类型/线程/类加载器内部字段 |
| **热路径观测耗时** | 同步回调路径仅做 O(1) 引用读取或有界入队（< 0.1 ms） | 不在宿主主线程或网络回调线程执行同步磁盘 I/O、大对象序列化或进程外请求 |
| **功耗与唤醒控制** | 禁止常驻高频定时器、持久 WakeLock 与后台主动拉活 | 采集完全随用户日常操作事件驱动；AI 分析与 MCP 服务完全位于进程外 |
