# 01. ProtoHub 独立零 ART Hook Zygisk 运行时容器架构与演进计划

本文档阐述 `protohub-zygisk` 的最终产品愿景、端侧/进程外架构分工、协议自动蒸馏到 MCP 工具暴露的端到端闭环、原生与 Java 生命周期时序、资源预算红线，以及从 **M0 底层底座** 到 **M4 脱敏与稳态加固** 的分阶段演进路线图。

---

## 1. 最终产品愿景与架构分工原则

### 1.1 最终产品目标
`protohub-zygisk` 的核心定位是**个人设备级“日常应用协议自动蒸馏与 AI 工具化”体系的端侧底座**：
- 以独立、零 ART Hook 的 Zygisk 运行时容器承载多应用托管与免重启更新；
- 在用户日常正常使用手机内常用 App 的过程中，以极低开销静默采集网络交互流量；
- 由离线/异步 AI 蒸馏管线自动将高频业务能力归约为**声明式结构化协议接口与工具定义**，并在宿主应用升级发生接口漂移时自动重新分析与更新；
- 最终通过 **MCP（Model Context Protocol）或其他统一工具协议**暴露为可直接调用的标准工具集，供个人 AI 助手稳定调用。

### 1.2 核心架构分工：端侧宿主轻薄、控制与分析在进程外
为保障宿主应用的流畅度、低功耗与架构长期可维护性，系统严格划分**宿主进程内**与**宿主进程外**两条边界：

| 层次 | 运行位置 | 职责范围 | 明确禁止事项 |
| --- | --- | --- | --- |
| **宿主进程内层（Zygisk 容器）** | 白名单目标 App 进程 | 1. 零 ART Hook 网络栈只读探测与非阻塞异步采集；<br>2. 按需响应进程外网关调度，复用宿主原生网络客户端与会话上下文执行轻量协议调用并返回结构化结果。 | **严禁**在宿主进程内运行 MCP 服务端、大模型推理、复杂聚类分析、长驻重型调度器或无限增长内存缓存。 |
| **进程外控制与分析层（ProtoHub 网关与蒸馏管线）** | 独立后台守护 / 个人工作站 | 1. 接收与管理本地受控轮转流量缓冲；<br>2. 执行确定性聚类、LLM 语义分析、契约生成与漂移更新；<br>3. 运行标准 MCP / HTTP JSON-RPC 统一工具协议网关，面向个人 AI 助手暴露工具并按需调度端侧执行桥。 | 不依赖修改系统框架或向非白名单进程常驻代码。 |

### 1.3 底层工程原则
1. **零外部框架依赖与零 APK 分发**：仅依赖官方 Zygisk API v5 头文件与标准 Android SDK/NDK，直接打包为单 `classes.dex` + 精简原生 `.so` 的标准模块 ZIP，消除管理器版本碎片与多组件耦合。
2. **零 ART Hook，保护原生执行性能**：不修改 `ArtMethod` 结构，不引入 inline/trampoline Hook 引擎，避免触发 ART 反优化（deoptimization）与全局解释器回退，使目标应用维持完整的 JIT/AOT 编译优化收益。
3. **严格多进程隔离与零常驻原生占用**：
   - 未命中 `scope.conf` 白名单的进程、`system_server` 与 `child zygote` 在初始化早期即调用 `DLCLOSE_MODULE_LIBRARY` 卸载 `.so`；
   - 命中白名单的进程在完成 `InMemoryDexClassLoader` 移交后同样强制 `dlclose` 卸载原生 `.so`，消除常驻内存页与符号占用。
4. **免重启迭代效率**：Root Companion 基于文件 `stat` 元数据自动感知 `scope.conf` 与 `dex/classes.dex` 变更，结合 `customize.sh` 的 `.so` SHA-256 比对与原子热同步，实现日常 Java/插件迭代零重启生效。
5. **可维护的插件化 SPI 分层**：将“进程加载与热更基础设施”与“探测插件 / 执行桥插件”彻底解耦，通过 `HostPlugin`、`PluginRegistry`、`ChainProxySupport` 与 `ObjectGraphScanner` 提供标准化抽象。

---

## 2. 协议自动转换端到端闭环

整个系统围绕 **「日常静默探测 -> AI 自主分析 -> 工具自动更新 -> MCP 暴露调用」** 四阶段闭环演进：

```mermaid
flowchart LR
    subgraph Stage1["1. 日常使用静默采集（宿主进程内，零 ART Hook）"]
        APP["日常使用常用 App"] --> PROBE["纯 Java 网络栈只读探测器<br/>(OkHttp / Retrofit / MTOP / HttpGroup)"]
        PROBE -->|"O(1) 非阻塞有界队列"| EXPORT["异步导出器"]
    end

    subgraph Stage2["2. 本地受控轮转缓冲（单机进程外）"]
        RAW["本地轮转原始流量目录<br/>（初期 Demo 保留完整原始报文；M4 引入脱敏治理）"]
    end

    subgraph Stage3["3. AI 自主分析与工具自动更新（离线 / 异步管线）"]
        CLUSTER["确定性请求聚类 & 模板归约"] --> LLM["LLM 语义分析<br/>识别意图 / 参数角色 / 响应 Schema"]
        LLM --> CONTRACT["声明式协议契约 & 工具定义仓库"]
        DRIFT["接口漂移检测（宿主升级触发）"] -.->|"自动重分析与增量更新"| CLUSTER
    end

    subgraph Stage4["4. 统一工具暴露与按需执行（进程外网关 + 端侧轻桥）"]
        MCP["进程外统一工具网关<br/>(优先标准 MCP，预留 HTTP JSON-RPC)"]
        AI["个人 AI 助手"]
        BRIDGE["宿主内轻量协议执行桥<br/>(复用宿主原生客户端与会话上下文)"]
        CONTRACT --> MCP
        AI <-->|"MCP Tool Call / Structured JSON"| MCP
        MCP <-->|"轻量本地 IPC 按需调用"| BRIDGE
        BRIDGE -.->|"执行异常 / 结构漂移反馈"| DRIFT
    end

    EXPORT --> RAW
    RAW --> CLUSTER
```

### 2.1 日常使用静默采集
- 用户按日常习惯操作白名单内的常用 App，不需手动开启抓包代理、不改变交互路径。
- 容器通过纯 Java 机制（`ObjectGraphScanner` 定位网络客户端实例 + `ChainProxySupport` 包装责任链节点）静默适配 **OkHttp / Retrofit / MTOP / HttpGroup** 等常见网络栈。
- 网络回调线程只做 O(1) 引用/快照读取并写入有界内存队列，由低优先级异步写盘通道顺序导出到本地轮转缓冲，队列满时按策略丢弃非关键观测项，**绝不阻塞主线程、不拖慢业务网络请求、不主动唤醒后台应用**。

### 2.2 初期 Demo 原始数据策略与后期脱敏治理分工
- **初期 Demo 与闭环验证阶段（M1–M2 及 M3 初期）：不做脱敏处理**
  - 本地单机受控轮转目录中保留完整的原始请求/响应流量（包含请求头、查询参数、请求正文、完整响应 JSON/结构与轻量页面上下文）。
  - 工程考量：在自动蒸馏引擎尚未成型前，过早引入激进脱敏会导致会话字段、分页游标、动态关联键与业务语义字段被破坏，使 AI 分析链路难以无损还原真实接口契约；先保留完整原始报文可显著缩短端到端原型验证周期。
- **后期稳态加固阶段（M4）：引入可配置脱敏与留存治理**
  - 在端到端闭环稳定跑通后，系统化补齐可配置字段脱敏引擎、敏感业务域排除规则（如认证登录、支付交易、个人私信等）、分析外发前清洗管线以及严格磁盘留存配额，兼顾长期日常运行的隐私与稳定性。

### 2.3 AI 自主分析与工具自动更新
- 离线/异步蒸馏管线消费本地轮转原始流量，先执行**确定性聚类**（按宿主应用、主机、路径/API 名称、请求方法与结构相似度归组），再由 **LLM 语义分析** 自动归纳：
  - **业务意图与工具描述**：将零散接口抽象为面向任务的语义化工具（名称、用途、调用前置条件）；
  - **参数角色分类**：区分用户输入参数、固定常量/默认值、枚举值、分页游标以及需由宿主上下文自动补齐的会话状态；
  - **响应实体 Schema 与裁剪规则**：抽取高价值业务字段，过滤冗余展示元数据，输出结构简洁的响应映射模板。
- 当宿主 App 升级导致端点、参数或响应结构发生漂移时，通过采样比对或执行桥反馈自动触发重新聚类与增量契约更新，无需逐个应用手工重写解析代码。

### 2.4 经 MCP / 统一工具协议暴露给个人 AI 助手
- 进程外统一工具网关读取声明式协议契约，自动注册并热更新工具列表，优先提供标准 **MCP（Model Context Protocol）** 接口，同时预留 **HTTP JSON-RPC** 等扩展协议接入层。
- 当个人 AI 助手发起工具调用时，网关完成参数校验与契约绑定，经轻量本地 IPC 按需调度目标宿主进程内的**轻量协议执行桥**，直接复用宿主原生网络客户端与当前登录会话上下文发出请求，并将按 Schema 清洗后的结构化结果返回给 AI。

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
        P0["M0: SampleNoopPlugin（当前内置验证）"]
        P1["M1: 通用网络栈只读探测器（OkHttp/Retrofit/MTOP/HttpGroup）"]
        P3["M3: 宿主内轻量协议执行桥"]
    end

    subgraph OutOfProc["宿主进程外控制与分析面"]
        STORE["本地轮转原始流量存储（M1 原始保留 / M4 脱敏治理）"]
        DISTILL["M2: 离线 / 异步 AI 蒸馏引擎 & 声明式契约仓库"]
        GW["M3: 统一工具协议网关（MCP / HTTP JSON-RPC）"]
        AGENT["个人 AI 助手"]
        STORE --> DISTILL --> GW <--> AGENT
    end

    CM <-->|"Unix Socket + SCM_RIGHTS"| PRE
    POST -->|"JNI onZygiskLoad(ByteBuffer, String, Method)"| ZE
    PR --> InProcPlugins
    InProcPlugins --> PureJavaTools
    InProcPlugins --> CTX
    P1 -.->|"非阻塞异步导出"| STORE
    GW <-.->|"按需轻量 IPC"| P3
```

---

## 4. 从单应用原型到通用容器的抽离与泛化对照

本仓库的 M0 基础设施抽离自单应用验证成熟的纯 Zygisk 加载底座（`damai-ticket`），去除了所有具体业务协议、悬浮窗 UI、业务调度器与驱动耦合，并针对多进程托管场景进行了结构泛化：

| 层次 | 单应用原型（`damai-ticket`） | 通用容器（`protohub-zygisk`） | 泛化工程收益 |
| --- | --- | --- | --- |
| **构建与打包** | 固定 `damai_ticket` ID，链接特定静态驱动库 | 独立 `protohub_zygisk` ID（`v0.1.0`），移除第三方静态库依赖，保留 AGP 9.4 + API 37 + NDK 28.2 + 单 `classes.dex` + 16KB 页对齐 + `RelWithDebInfo`/`Debug` 校验 | 构建完全自包含，产物体积更小，跨设备复用零耦合 |
| **进程作用域** | 硬编码单一进程名字符串比对 | Companion 侧读取 `scope.conf` 多行白名单（支持 `#` 注释与 `stat` 热刷新），默认空配置不启用第三方包名 | 无需重新编译 `.so` 即可增删目标进程，无关进程零开销 |
| **Companion 协议** | 固定魔数拉取 DEX + 额外业务共享内存通道 | 单次精简握手协议（`CompanionRequestHeader + procName` -> `NotScoped / Memfd / Inline / Error`），保留 `CompanionMemfdCache` 与 `getModuleDir()` 兜底（兜底路径同样校验 `scope.conf`） | 减少一次进程间往返，未命中进程快速短路退出 |
| **热更新脚本** | `customize.sh` / `action.sh` 面向单包名 | 保留 SukiSU Ultra / KernelSU / APatch / Magisk + Zygisk Next 适配；升级时自动保留设备自定义 `scope.conf`，同 `.so` 哈希下原子热同步 `classes.dex` + `scope.conf` + `action.sh` + `module.prop`；`action.sh` 动态识别 ABI 并遍历白名单进程 | 多进程运维统一化，防止覆盖用户配置 |
| **Java 入口签名** | 多版本兼容重载，携带业务专用参数 | 精简统一 3 参数入口 `onZygiskLoad(ByteBuffer, String, Method)`，传入 DEX 缓冲区、进程名与预解析 `ActivityThread.currentApplication()` | 接口契约稳定简洁，易于长期演进 |
| **宿主生命周期管理** | 直接实例化业务状态机与悬浮窗 | `RuntimeBootstrap` + `PluginRegistry` + `HostPlugin` SPI，支持多阶段包装器 `Application` 替换重绑与单插件异常隔离 | 插件解耦，单插件异常不影响宿主或其他插件 |
| **观测与发现工具** | 与特定 MTOP 过滤链强耦合 | 抽离协议无关的 `ChainProxySupport`（全接口 `Proxy` + `CopyOnWriteArrayList` 原子替换 + 具体列表原地回退）与 `ObjectGraphScanner`（带深度/节点/时间预算的 BFS 扫描） | 可复用于 OkHttp、Retrofit、MTOP、HttpGroup 或任意责任链框架 |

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

### 6.1 为何坚持零 ART Hook
在 Android ART 运行时中，对 Java 方法执行传统 inline/trampoline Hook 会破坏方法的编译态元数据、阻止调用点内联并触发批量反优化，导致冷启动延迟增加、主线程抖动及额外常驻内存消耗，同时也会带来跨 Android 大版本（API 28–37）的 ART 内部结构兼容维护负担。

本容器采用**纯 Java 标准机制**完成扩展与观测：
- **对象发现（`ObjectGraphScanner`）**：从受控根节点（如 `Application`、注册表单例或插件自定义的 `RootProvider`）出发，执行带 `IdentityHashMap` 环路保护与严格预算上限的广度优先遍历，定位 OkHttp `OkHttpClient`、Retrofit `ServiceMethod`、MTOP `FilterManager`、`HttpGroup` 等网络栈对象。
- **责任链观测（`ChainProxySupport`）**：对目标责任链节点构造实现其**全部运行时接口（含父接口）**的 JDK 动态代理（`java.lang.reflect.Proxy`），完整保留 `equals`/`hashCode`/`toString` 语义与原始异常传播（自动解包 `InvocationTargetException`）；并通过 `CopyOnWriteArrayList` 原子替换列表字段（当宿主字段为 `LinkedList` 等具体类型时自动回退同步原地 `List.set`），避免并发遍历时触发 `ConcurrentModificationException`。
- **插件隔离（`HostPlugin` + `PluginRegistry`）**：插件通过 `targetProcesses()` 声明路由规则（精确进程名、`<package>:*` 包级通配或全局 `*`），所有生命周期回调均由容器做独立异常隔离，防止单点故障扩散。

### 6.2 插件开发契约
所有运行在容器内的探测插件与执行桥插件均实现 `HostPlugin` SPI：
1. 在 `onAttach(AppRuntimeContext)` 中按预算完成宿主组件发现与只读挂载，严禁阻塞主线程；
2. 若宿主使用多阶段启动器在运行期替换 `Application`，在 `onApplicationReplaced(AppRuntimeContext)` 中刷新持有的 `Context`/`ClassLoader` 引用；
3. 在 `onDetach()` 中释放队列、监听与缓存引用，确保幂等与无内存泄漏。

---

## 7. 内存、线程与功耗预算红线

为确保托管多款日常常用应用时对整机续航、前台流畅度与内存占用几乎无感，容器与所有未来阶段插件均须严格遵守以下预算红线：

| 指标维度 | 预算红线 | 工程保障机制 |
| --- | --- | --- |
| **非目标进程开销** | 0 线程、0 Java 加载、0 `.so` 常驻 | `preAppSpecialize` 单次 Companion 查询未命中即 `DLCLOSE_MODULE_LIBRARY` |
| **目标进程原生常驻** | 0 个常驻模块 `.so` 映射、0 个跨阶段泄漏 FD | `memfd` 收到后立即 `mmap + close`；`postAppSpecialize` 拷入 `DirectByteBuffer` 后立即 `munmap` 并由 `DlcloseGuard` 卸载 `.so` |
| **稳态后台线程数** | M0 容器稳态常驻线程 = **0**；M1 异步导出器最多 1 个按需休眠守护线程 | `protohub-app-wait` 就绪后退出；`protohub-app-watch` 仅巡检 6 轮后退出；M1 写盘线程在无事件时阻塞等待，零空转轮询 |
| **内存日志与采集队列上限** | `RuntimeLogger` 默认 512 条 × 1024 字符（< 1 MB）；M1 采集队列有界（容量与单条报文上限封顶） | 队列满时非阻塞丢弃并计数，禁止内存无限膨胀 |
| **本地轮转存储配额** | 单应用原始流量轮转目录设置总容量与文件数硬上限 | 超限自动淘汰最旧分片，防止日常长期运行占满存储空间 |
| **对象图扫描预算** | 默认 `maxDepth = 4`、`maxNodes = 256`、`maxMatches = 16`、`maxTimeMs = 50ms` | `ObjectGraphScanner` 硬性截断深度、节点数、结果数与耗时，跳过值类型/线程/类加载器内部字段 |
| **热路径观测耗时** | 同步回调路径仅做 O(1) 引用读取或有界入队（< 0.1 ms） | 严禁在宿主主线程或网络回调线程中执行同步磁盘 I/O、大对象序列化或进程外网络请求 |
| **功耗与唤醒控制** | 禁止常驻高频定时器、持久 WakeLock 及后台主动拉活 | 采集完全随用户日常前台操作事件驱动；MCP 推理与 AI 蒸馏完全位于进程外 |

---

## 8. 分阶段演进路线图（M0 -> M4）

### M0：底层底座（骨架已完成）
- **核心交付**：
  - 完成 `protohub-zygisk` 独立仓库、AGP 9.4 + API 37 + NDK 28.2 零 APK 构建链与 16KB 页对齐配置；
  - 实现多进程 `scope.conf` 白名单驱动的 Native 加载器、Root Companion 单次握手协议与 `sealed memfd` 免重启热更传输；
  - 完成 `customize.sh` / `action.sh` 免重启热更新脚本与用户 `scope.conf` 保留机制；
  - 完成 Java 零 ART Hook 运行时骨架（`ZygiskEntry`、`RuntimeBootstrap`、`AppRuntimeContext`、`HostPlugin`、`PluginRegistry`、`ChainProxySupport`、`ObjectGraphScanner`、`RuntimeLogger`、`SampleNoopPlugin`）及离线 JUnit 4 单元测试集。
- **验收标准**：
  - 外部构建机 `./gradlew :app:testDebugUnitTest` 全部通过；
  - `./gradlew :app:assembleZygiskDebug` 与 `:app:assembleZygiskRelease` 产出单 `classes.dex` + 双 ABI `.so` 刷机包；
  - 真机刷入并在 `scope.conf` 配置测试应用后，验证目标进程成功加载 `SampleNoopPlugin`、`/proc/<pid>/maps` 中 `protohub_zygisk` 映射数为 0，非白名单进程零加载；二次仅改 Java 刷入验证免重启热更生效。
- **M0 后续待打磨清单**：
  - **优化 `scope.conf` 在 `modules_update` 与活跃目录并存时的读取优先级**：当前 Companion 路径解析固定优先读取 `/data/adb/modules_update/protohub_zygisk/scope.conf`；若用户在一次免重启热更新后尚未重启设备，又手工修改了活跃目录 `/data/adb/modules/protohub_zygisk/scope.conf`，活跃目录中的新修改可能被 `modules_update` 中较旧副本遮蔽。后续优化为按 `mtime` 择新读取（或在热同步完成后保持双副本一致/清理过期副本），消除该边界场景。

---

### M1：静默流量探测器与本地原始导出 Demo（不做脱敏）
- **核心目标**：基于 `ObjectGraphScanner` 与 `ChainProxySupport` 实现主流 Java 网络栈的通用静默只读探测器，在日常使用手机过程中稳定采集原始流量并异步落盘，验证端到端采集链路与低功耗红线。
- **核心工作**：
  - 实现面向 **OkHttp / Retrofit / MTOP / HttpGroup** 等主流网络责任链的通用对象发现与只读代理适配器（严格全接口代理 + `CopyOnWriteArrayList` / 原地安全替换，保持原始异常与调用栈透明）；
  - 构建非阻塞有界异步导出通道与本地单机受控轮转存储（按应用与时间分片、设置容量硬上限自动淘汰旧分片）；
  - **初期 Demo 明确不做脱敏**：保留完整原始请求/响应报文（请求头、参数、请求体、完整响应正文及轻量页面上下文），为 M2 的 AI 自主分析提供无损输入；
  - 完善离线模拟网络栈单元测试与实机延迟/内存/功耗基准观测。
- **验收标准**：
  - 在 1–2 款日常常用测试应用上静默采集到完整结构化原始报文；
  - 主线程无感知卡顿，网络回调路径额外开销 < 0.1 ms，无新增常驻轮询唤醒，进程退出或空闲期零额外耗电。

---

### M2：AI 自主蒸馏引擎与声明式协议契约
- **核心目标**：在宿主进程外构建离线/异步 AI 蒸馏流水线，从 M1 采集到的日常原始流量中自动识别高频业务功能并沉淀为声明式协议契约与工具定义。
- **核心工作**：
  - **确定性预处理与聚类**：按应用、端点、请求方法、参数形态与响应结构对本地原始报文进行去重、归组与样本精选，显著降低大模型输入上下文成本；
  - **LLM 自主语义分析**：自动归纳高频用户意图、语义化工具名称与描述、参数角色分类（用户输入、默认值、枚举选项、分页游标、上下文会话状态）及响应实体 Schema / 裁剪规则；
  - **声明式协议契约格式**：定义版本化的纯声明式契约描述（端点、请求模板、参数映射、响应提取规则与工具 Schema），实现“数据驱动”而非为每个接口手写硬编码；
  - **接口漂移检测与增量工具更新**：对比新采集样本与现有契约基线，在宿主 App 升级导致字段或路径变化时自动标记漂移并触发增量重分析与工具定义更新。
- **验收标准**：
  - 给定单个常用应用的一段日常原始流量样本，离线蒸馏流水线能够自动输出可解析、可校验的声明式协议契约与工具定义清单；
  - 模拟接口字段或路径变更后，漂移检测可自动识别并产出增量更新后的契约版本。

---

### M3：进程内执行桥与 MCP / 统一工具暴露
- **核心目标**：打通 **「声明式协议契约 -> 宿主内轻量协议执行桥 -> 进程外 MCP / 统一工具网关 -> 个人 AI 助手调用」** 的完整闭环，并逐步扩展至多款日常常用软件。
- **核心工作**：
  - **宿主内轻量协议执行桥（`HostPlugin`）**：依据声明式契约模板与网关下发的调用参数，在目标宿主进程内按需复用原生网络客户端与当前会话上下文发起请求，并返回结构化结果（进程内保持极简无状态执行，不承载 AI 逻辑或 MCP 服务端）；
  - **进程外统一工具协议网关**：加载 M2 产出的声明式契约与工具定义，优先提供标准 **MCP（Model Context Protocol）** 协议暴露给个人 AI 助手，同时预留 HTTP JSON-RPC 等通用工具协议适配器，支持契约更新后工具列表热刷新；
  - **多应用逐步扩展**：依托 `scope.conf` 与 `PluginRegistry` 进程隔离机制，按需将端到端闭环扩展至多款日常高频软件，验证多应用并行托管时的资源隔离与稳定性。
- **验收标准**：
  - 个人 AI 助手通过标准 MCP 客户端即可发现并实际调用已蒸馏出的常用 App 工具，端到端拿到准确结构化业务结果；
  - 宿主进程内无 MCP 服务常驻、无额外前台干扰，单应用执行异常不影响其他应用与网关整体可用性。

---

### M4：脱敏治理与长期稳态加固
- **核心目标**：在 M1–M3 端到端闭环充分验证跑通后，系统性补齐面向长期日常使用的隐私脱敏治理、发布可靠性与自动化回归质量保障。
- **核心工作**：
  - **可配置脱敏引擎与敏感域排除策略**：引入基于规则与字段语义的可配置脱敏模块，支持在落盘前或外发分析前自动屏蔽/替换高敏凭据与个人隐私字段，并对认证登录、支付交易、个人私信等敏感域提供白名单/黑名单级采集排除；
  - **本地存储留存治理**：完善按应用与敏感等级分级的保留周期、磁盘配额与一键清理机制；
  - **契约发布审批与回滚机制**：为 AI 自动生成的契约变更引入差异预览、用户确认门禁、只读/写操作权限分级以及一键回滚到历史稳定版本的能力；
  - **全量离线回归测试体系**：基于脱敏后的契约样本自动沉淀离线 JUnit 回归用例，覆盖容器底座、主流网络栈适配、契约执行与漂移恢复全链路。
- **验收标准**：
  - 长期日常开启后无敏感数据泄露风险、无存储膨胀、无显著电量与内存回归；
  - 任意契约自动更新均具备可审计、可回滚与离线回归验证保障。
