# 01. ProtoHub 独立零 ART Hook Zygisk 运行时容器架构与演进计划

本文档阐述 `protohub-zygisk` 容器底座的系统架构、原生与 Java 生命周期时序、零 ART Hook 观测与插件扩展模型、资源预算红线，以及从 M0 底座验证到 M3 契约闭环的分阶段实施路线图。

---

## 1. 设计目标与核心工程原则

`protohub-zygisk` 致力于构建一个**低开销、高可维护、多应用隔离**的 Android 通用运行时托管容器，遵循以下核心工程原则：

1. **零外部框架依赖与零 APK 分发**：仅依赖官方 Zygisk API v5 头文件与标准 Android SDK/NDK，直接打包为单 `classes.dex` + 精简原生 `.so` 的标准模块 ZIP，消除管理器版本碎片与多组件耦合。
2. **零 ART Hook，保护原生执行性能**：不修改 `ArtMethod` 结构，不引入 inline/trampoline Hook 引擎，避免触发 ART 反优化（deoptimization）与全局解释器回退，使目标应用维持完整的 JIT/AOT 编译优化收益。
3. **严格多进程隔离与零常驻原生占用**：
   - 未命中 `scope.conf` 白名单的进程、系统服务进程（`system_server`）与 `child zygote` 在初始化早期即卸载 `.so`；
   - 命中白名单的进程在完成 `InMemoryDexClassLoader` 移交后同样通过 `DLCLOSE_MODULE_LIBRARY` 卸载原生 `.so`，消除常驻内存页与符号占用。
4. **免重启迭代效率**：Root Companion 基于文件 `stat` 元数据自动感知 `scope.conf` 与 `dex/classes.dex` 变更，结合 `customize.sh` 的 `.so` SHA-256 比对与原子热同步，实现日常 Java/插件迭代零重启验证。
5. **可维护的插件化 SPI 分层**：将“进程加载与热更基础设施”与“具体业务/协议插件”彻底解耦，通过 `HostPlugin`、`PluginRegistry`、`ChainProxySupport` 与 `ObjectGraphScanner` 提供标准化抽象。

---

## 2. 总体分层架构

```mermaid
flowchart TD
    subgraph RootSpace["Root 空间（Zygisk Companion Daemon）"]
        SC["scope.conf<br/>多进程白名单（stat 缓存）"]
        DX["dex/classes.dex<br/>（modules_update 优先）"]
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

    subgraph PluginLayer["可插拔业务/协议扩展层（HostPlugin SPI）"]
        P0["M0: SampleNoopPlugin（当前内置）"]
        P1["M1: 通用网络栈探测器插件"]
        P2["M2: 独立业务协议桥插件"]
        P3["M3: 被动契约蒸馏插件"]
    end

    CM <-->|"Unix Socket + SCM_RIGHTS"| PRE
    POST -->|"JNI onZygiskLoad(ByteBuffer, String, Method)"| ZE
    PR --> PluginLayer
    PluginLayer --> PureJavaTools
    PluginLayer --> CTX
```

---

## 3. 从单应用原型到通用容器的抽离与泛化对照

本仓库的基础设施抽离自单应用验证成熟的纯 Zygisk 加载底座（`damai-ticket`），去除了所有具体业务协议、悬浮窗 UI、业务调度器与驱动耦合，并针对多进程托管场景进行了结构泛化：

| 层次 | 单应用原型（`damai-ticket`） | 通用容器（`protohub-zygisk`） | 泛化工程收益 |
| --- | --- | --- | --- |
| **构建与打包** | 固定 `damai_ticket` ID，链接特定静态驱动库 | 独立 `protohub_zygisk` ID（`v0.1.0`），移除第三方静态库依赖，保留 AGP 9.4 + API 37 + NDK 28.2 + 单 `classes.dex` + 16KB 页对齐 + `RelWithDebInfo`/`Debug` 校验 | 构建完全自包含，产物体积更小，跨设备复用零耦合 |
| **进程作用域** | 硬编码单一进程名字符串比对 | Companion 侧读取 `scope.conf` 多行白名单（支持 `#` 注释与 `stat` 热刷新），默认空配置不启用第三方包名 | 无需重新编译 `.so` 即可增删目标进程，无关进程零开销 |
| **Companion 协议** | 固定魔数拉取 DEX + 额外业务共享内存通道 | 单次精简握手协议（`CompanionRequestHeader + procName` -> `NotScoped / Memfd / Inline / Error`），保留 `CompanionMemfdCache` 与 `getModuleDir()` 兜底（兜底路径同样校验 `scope.conf`） | 减少一次进程间往返，未命中进程快速短路退出 |
| **热更新脚本** | `customize.sh` / `action.sh` 面向单包名 | 保留 SukiSU Ultra / KernelSU / APatch / Magisk + Zygisk Next 适配；升级时自动保留设备自定义 `scope.conf`，同 `.so` 哈希下原子热同步 `classes.dex` + `scope.conf` + `action.sh` + `module.prop`；`action.sh` 动态识别 ABI 并遍历白名单进程 | 多进程运维统一化，防止覆盖用户配置 |
| **Java 入口签名** | 多版本兼容重载，携带业务专用参数 | 精简统一 3 参数入口 `onZygiskLoad(ByteBuffer, String, Method)`，传入 DEX 缓冲区、进程名与预解析 `ActivityThread.currentApplication()` | 接口契约稳定简洁，易于长期演进 |
| **宿主生命周期管理** | 直接实例化业务状态机与悬浮窗 | `RuntimeBootstrap` + `PluginRegistry` + `HostPlugin` SPI，支持多阶段包装器 `Application` 替换重绑与单插件异常隔离 | 插件解耦，单插件异常不影响宿主或其他插件 |
| **观测与发现工具** | 与特定 MTOP 过滤链强耦合 | 抽离协议无关的 `ChainProxySupport`（全接口 `Proxy` + `CopyOnWriteArrayList` 原子替换 + 具体列表原地回退）与 `ObjectGraphScanner`（带深度/节点/时间预算的 BFS 扫描） | 可复用于 OkHttp、MTOP、Retrofit 或任意责任链框架 |

---

## 4. Native 与 Java 生命周期时序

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
            C->>C: stat 校验刷新 CompanionMemfdCache（优先 modules_update）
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

## 5. 零 ART Hook 观测与插件扩展模型

### 5.1 为何坚持零 ART Hook
在 Android ART 运行时中，对 Java 方法执行传统 inline/trampoline Hook 会破坏方法的编译态元数据、阻止调用点内联并触发批量反优化，导致冷启动延迟增加、主线程抖动及额外常驻内存消耗，同时也会带来跨 Android 大版本（API 28–37）的 ART 内部结构兼容维护负担。

本容器采用**纯 Java 标准机制**完成扩展与观测：
- **对象发现（`ObjectGraphScanner`）**：从受控根节点（如 `Application`、注册表单例或插件自定义的 `RootProvider`）出发，执行带 `IdentityHashMap` 环路保护与严格预算上限的广度优先遍历，定位目标服务或责任链持有对象。
- **责任链观测（`ChainProxySupport`）**：对目标责任链节点构造实现其**全部运行时接口（含父接口）**的 JDK 动态代理（`java.lang.reflect.Proxy`），完整保留 `equals`/`hashCode`/`toString` 语义与原始异常传播（自动解包 `InvocationTargetException`）；并通过 `CopyOnWriteArrayList` 原子替换列表字段（当宿主字段为 `LinkedList` 等具体类型时自动回退同步原地 `List.set`），避免并发遍历时触发 `ConcurrentModificationException`。
- **插件隔离（`HostPlugin` + `PluginRegistry`）**：插件通过 `targetProcesses()` 声明路由规则（精确进程名、`<package>:*` 包级通配或全局 `*`），所有生命周期回调均由容器做独立异常隔离，防止单点故障扩散。

### 5.2 未来插件开发契约
新增插件只需实现 `HostPlugin` 并在 `RuntimeBootstrap` 注册（后续 M1/M2 将引入声明式插件清单自动发现）：
1. 在 `onAttach(AppRuntimeContext)` 中按需探测宿主组件，严禁阻塞主线程；
2. 若宿主使用多阶段启动器在运行期替换 `Application`，在 `onApplicationReplaced(AppRuntimeContext)` 中刷新持有的 `Context`/`ClassLoader` 引用；
3. 在 `onDetach()` 中释放监听与缓存引用，确保幂等与无内存泄漏。

---

## 6. 内存、线程与功耗预算红线

为确保托管多个日常应用时对系统续航、流畅度与内存占用几乎无感，所有容器代码与未来插件必须严格遵守以下预算红线：

| 指标维度 | 预算红线 | 工程保障机制 |
| --- | --- | --- |
| **非目标进程开销** | 0 线程、0 Java 加载、0 `.so` 常驻 | `preAppSpecialize` 单次 Companion 查询未命中即 `DLCLOSE_MODULE_LIBRARY` |
| **目标进程原生常驻** | 0 个常驻模块 `.so` 映射、0 个跨阶段泄漏 FD | `memfd` 收到后立即 `mmap + close`；`postAppSpecialize` 拷入 `DirectByteBuffer` 后立即 `munmap` 并由 `DlcloseGuard` 卸载 `.so` |
| **稳态后台线程数** | 容器自身稳态常驻线程 = **0** | `protohub-app-wait` 在就绪或超时后退出；`protohub-app-watch` 仅执行 6 轮（约 12 秒）低频检查后自动终止 |
| **内存日志上限** | 默认 512 条 × 单行上限 1024 字符（理论峰值 < 1 MB） | `RuntimeLogger` 强约束环形队列容量与单行截断，禁止无限累积 |
| **对象图扫描预算** | 默认 `maxDepth = 4`、`maxNodes = 256`、`maxMatches = 16`、`maxTimeMs = 50ms` | `ObjectGraphScanner` 硬性截断深度、节点数、结果数与耗时，并跳过基础值类型/线程/类加载器内部字段 |
| **热路径观测耗时** | 同步回调路径仅做 O(1) 引用读取或有界入队（< 0.1 ms） | 严禁在被代理的宿主网络/业务回调线程中执行同步磁盘 I/O 或大对象序列化 |
| **功耗与唤醒控制** | 禁止常驻高频轮询定时器与持久 WakeLock | 全部观测采用事件驱动（随宿主自身调用触发），空闲期零 CPU 唤醒 |

---

## 7. 分阶段实施路线图（M0 -> M3）

### M0：通用底座与骨架验证（当前阶段）
- **核心交付**：
  - 完成 `protohub-zygisk` 独立仓库、AGP 9.4 + API 37 + NDK 28.2 零 APK 构建链与 16KB 页对齐配置；
  - 实现多进程 `scope.conf` 白名单驱动的 Native 加载器、Root Companion 缓存协议与 `sealed memfd` 传输；
  - 完成 `customize.sh` / `action.sh` 免重启热更新脚本与用户 `scope.conf` 保留机制；
  - 完成 Java 零 ART Hook 运行时骨架（`ZygiskEntry`、`RuntimeBootstrap`、`AppRuntimeContext`、`HostPlugin`、`PluginRegistry`、`ChainProxySupport`、`ObjectGraphScanner`、`RuntimeLogger`、`SampleNoopPlugin`）及离线 JUnit 4 单元测试集。
- **验收标准**：
  - 外部构建机 `./gradlew :app:testDebugUnitTest` 全部通过；
  - `./gradlew :app:assembleZygiskDebug` 与 `:app:assembleZygiskRelease` 产出单 `classes.dex` + 双 ABI `.so` 刷机包；
  - 真机刷入并在 `scope.conf` 配置单个测试应用后，验证目标进程成功加载 `SampleNoopPlugin`、`/proc/<pid>/maps` 中 `protohub_zygisk` 映射数为 0，且非白名单进程无任何加载日志；二次仅修改 Java 刷入验证免重启热更生效。

### M1：通用网络栈探测器与结构化事件总线
- **核心目标**：在不引入任何特定业务代码的前提下，基于 `ObjectGraphScanner` 与 `ChainProxySupport` 构建通用网络栈只读观测插件。
- **核心工作**：
  - 实现面向标准网络库责任链的发现与适配器（如 OkHttp `Interceptor` 链、Retrofit 服务工厂、通用过滤链容器的只读观测包装）；
  - 引入有界异步观测事件队列（生产者 O(1) 非阻塞入队，按需单消费线程批量处理），严格遵守热路径耗时与内存红线；
  - 提供标准化请求/响应元数据模型（URL/路径、方法、状态码、耗时、头部键集合与受控截断的负载摘要）及可插拔输出 Sink（环形缓冲 / 本地受控文件轮转）。
- **验收标准**：在测试应用上无侵入捕获标准 HTTP 责任链事件，主线程与网络线程额外延迟低于可测量阈值，离线单测覆盖并发迭代与异常透传场景。

### M2：业务桥插件化迁移与多应用隔离
- **核心目标**：按“一应用一插件、严格进程路由隔离”的方式，将已有业务能力分批迁移为独立 `HostPlugin` 模块。
- **核心工作**：
  - 建立清晰的插件分包与依赖隔离规范，禁止跨插件共享可变全局状态；
  - 为每个业务插件配套独立的离线模型解析与契约回归单元测试；
  - 支持通过插件级开关或配置文件按进程细粒度启停特定插件，而无需修改容器内核代码。
- **验收标准**：多个业务插件共存于同一份单 `classes.dex` 容器时，各目标进程仅激活自身匹配的插件，互不干扰，且保持免重启热更能力。

### M3：被动学习与协议契约闭环
- **核心目标**：在 M1 结构化观测与 M2 插件化抽象基础上，建设自动化协议契约沉淀与版本漂移治理闭环。
- **核心工作**：
  - 实现被动观测样本的字段模式（Schema）自动归约与脱敏快照导出，沉淀结构化接口契约；
  - 建立版本升级对比基线，在宿主应用升级导致字段名、端点或责任链结构变化时自动触发契约漂移告警；
  - 基于导出的脱敏契约样本自动生成/更新离线 JUnit 回归用例，缩短跨版本维护周期。
- **验收标准**：端到端打通“运行期只读观测 -> 脱敏契约快照 -> 漂移检测 -> 离线回归验证”闭环，实现多应用长期低成本维护。
