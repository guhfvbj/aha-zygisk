# 02. Native Zygisk 加载器与 Companion 协议详尽规格

本文档以 [scope.hpp](../app/src/main/cpp/scope.hpp)、[zygisk_entry.cpp](../app/src/main/cpp/zygisk_entry.cpp)、[CMakeLists.txt](../app/src/main/cpp/CMakeLists.txt)、[ZygiskEntry.java](../app/src/main/java/com/aha/zygisk/ZygiskEntry.java) 以及 [customize.sh](../zygisk-module/customize.sh) / [action.sh](../zygisk-module/action.sh) / [webui.sh](../zygisk-module/webui.sh) 真实实现为唯一依据，完整定义 **AHA Runtime** 的 Native 加载底座、白名单语法、Companion 二进制协议、`sealed memfd` 校验、JNI 移交、原子热发布与 **AHA Console** 后端契约。

---

## 1. 编译与链接约束（`CMakeLists.txt`）

产物：`libaha_zygisk.so`（打包至刷机包 `zygisk/arm64-v8a.so` 与 `zygisk/armeabi-v7a.so`）。

| 维度 | 配置值 | 工程目的 |
| --- | --- | --- |
| 语言标准 | `cxx_std_17`（`-std=c++17`） | 现代 C++ 类型安全与 `static_assert` |
| C++ 运行时 | `-DANDROID_STL=none`、`-fno-exceptions`、`-fno-rtti`、`-fno-threadsafe-statics` | 零 STL 体积开销、避免动态库卸载时的异常表/全局析构残留 |
| 符号可见性 | `-fvisibility=hidden -fvisibility-inlines-hidden` | 仅导出 `zygisk.hpp` 声明的 `zygisk_module_entry` 与 `zygisk_companion_entry` |
| 链接选项 | `-Wl,--no-undefined -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384` | 严格未定义符号检查、裁剪死代码、适配 Android 15–17 16KB 内存页对齐 |
| 外部链接库 | 仅 `${LOG_LIB}`（`liblog.so`）与系统 `libc.so` | 极简依赖面，不引入额外动态库 |
| Zygisk API 版本 | `ZYGISK_API_VERSION = 5`（官方 [zygisk.hpp](../app/src/main/cpp/zygisk.hpp) 原样复用） | 兼容 Zygisk Next、ReZygisk、Magisk Zygisk、APatch |

---

## 2. `scope.conf` 严格语法规则（`scope.hpp`）

白名单解析逻辑抽离于无外部依赖的 `namespace aha`（[scope.hpp](../app/src/main/cpp/scope.hpp)），并配有离线宿主机单测 [scope_test.cpp](../app/src/test/cpp/scope_test.cpp)。

### 2.1 容量常量
- `kMaxProcessNameLen = 255`（单条进程名最大字节数）
- `kMaxScopeBytes = 64 * 1024`（`scope.conf` 最大文件体积 `64 KiB`）
- `kMaxScopeEntries = 256`（最多允许配置的进程条目数）

### 2.2 进程名与作用域条目合法性判定（`aha::validProcessName` / `aha::validScopeEntry` / `aha::matchesScopeEntry`）
1. **运行时真实进程名校验（`aha::validProcessName(const char *name, size_t size)`）**：
   - 用于校验 Zygisk 传入的实际 `args->nice_name`，严格禁止任何通配符 `*`，要求 `1 <= size <= 255` 且满足：
     ```regex
     ^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+(:[a-zA-Z0-9_][a-zA-Z0-9_.]*)?$
     ```
2. **`scope.conf` 作用域条目校验（`aha::validScopeEntry(const char *entry, size_t size)`）**：
   - 在保留全部精确格式（`pkg`、`pkg:suffix`）的基础上，新增 **子进程后缀末尾通配（Trailing Wildcard）**：允许 `pkg:*`（匹配该包全部带冒号的子进程）与 `pkg:prefix*`（如 `com.tencent.mm:appbrand*`、`com.tencent.mm:tools*`）；
   - `*` **仅允许**作为 `:suffix` 段的最后一个字符，严禁出现在包名段（如 `com.example.*`）或后缀中间位置（如 `pkg:app*brand`），避免全包通配风险。
   - 等价正则（与 `action.sh`、`webui.sh` 及 `webui-src/src/model.js` 严格同构）：
     ```regex
     ^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+(:([a-zA-Z0-9_][a-zA-Z0-9_.]*\*?|\*))?$
     ```
3. **条目匹配语义（`aha::matchesScopeEntry(const char *entry, const char *procName)`）**：
   - 无末尾 `*` 时严格 `strcmp(entry, procName) == 0`；
   - 含末尾 `*` 时执行前缀匹配（例如 `com.tencent.mm:appbrand*` 匹配 `com.tencent.mm:appbrand0`、`com.tencent.mm:appbrand1`，不匹配 `com.tencent.mm` 或 `com.tencent.mm:push`；`com.tencent.mm:*` 匹配任意 `com.tencent.mm:<suffix>`，不匹配主进程 `com.tencent.mm`）；`zygisk_entry.cpp` 中 `isProcessScopedInCompanion()` 直接调用该函数完成多进程准入。

### 2.3 文件解析与全有或全无语义（`aha::parseScope`）
- 预处理：拒绝 `len > kMaxScopeBytes` 或文件内含空字节 `\0`（`memchr(buf, '\0', len) != nullptr`）。
- 逐行处理：按 `\n` 切分；截断第一个 `#` 及其后注释内容；剔除行首尾空白字符（`' '`, `'\t'`, `'\r'`, `'\v'`, `'\f'`）；忽略空行。
- **全有或全无发布（Fail-Closed）**：只要任意一行超过 `kMaxScopeEntries` 上限或未通过 `validScopeEntry`，`parseScope` 返回 `false` 且将 `count` 置 `0`；在文件元数据变化前，该畸形 `scope.conf` 不会准入任何进程，防止配置写坏时误加载无关应用。

### 2.4 合法与非法边界示例（与 `scope_test.cpp` 对齐）

| 输入 | 结果 | 原因 |
| --- | --- | --- |
| `com.example.demo` | 合法 | 标准主进程名 |
| `com.example.demo:worker_2` | 合法 | 带合法私有后缀的进程名 |
| `com.tencent.mm:*` | 合法 | 匹配该包全部带 `:` 后缀的子进程 |
| `com.tencent.mm:appbrand*` | 合法 | 匹配该包指定前缀子进程（如 `:appbrand0`、`:appbrand1`） |
| `\tcom.example.demo  # app` | 合法 | 自动去除行内注释与首尾空白 |
| `a` | 非法 | 缺少 `.` 分隔符 |
| `a.b:` / `a.b:.` / `a.b::x` / `a.b:/x` | 非法 | 冒号后缀为空、以点开头、含非法字符或双冒号 |
| `a..b` / `.a.b` | 非法 | 空包段或首段为空 |
| `com.example.*` / `a.b:x*y` / `a.b:*x` / `a.b:**` / `a.b c.d` | 非法 | 严禁包名段通配、非末尾通配、双星号或空格 |
| 文件内含 `\0` 字节或 > 256 条 | 整份拒绝（`count = 0`） | 防止截断注入或超限配置 |

---

## 3. Root Companion 单真源与快照读取机制

### 3.1 唯一真源路径（活跃目录）
Companion 仅读取已发布的活跃模块目录，**绝不读取**未生效的 `modules_update` 暂存目录（防止原生 ABI 变更尚未重启时错配新版 DEX 或遮蔽用户手工编辑的活跃 `scope.conf`）：

| 常量名 | 绝对路径 |
| --- | --- |
| `kDisablePath` | `/data/adb/modules/aha_zygisk/disable` |
| `kRemovePath` | `/data/adb/modules/aha_zygisk/remove` |
| `kScopePath` | `/data/adb/modules/aha_zygisk/scope.conf` |
| `kDexPath` | `/data/adb/modules/aha_zygisk/dex/classes.dex` |

- `moduleEnabled()` 通过 `lstat(kDisablePath)` 与 `lstat(kRemovePath)` 验证两者均返回 `-1` 且 `errno == ENOENT`；若存在禁用/卸载标记或发生权限异常，直接视为禁用。

### 3.2 `readSnapshot(path, expected)` 双 `stat` 一致性读取
为避免在文件正被替换或写入中途读到半截内容并缓存到旧 `stat` 键下，`readSnapshot` 遵循以下严格步骤：
1. 调用 `open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK)` 拒绝符号链接与阻塞 FIFO；
2. 读前 `fstat(fd, &observed)`，验证 `S_ISREG(observed.st_mode)` 且 `sameFile(expected, observed)`；
3. 按 `expected.st_size + 1` 分配缓冲区并调用 `readFileExact` 读满全量字节；
4. 读后再次校验 `fstat(fd, &observed)` 与 `lstat(path, &observed)` 均与 `expected` 满足 `sameFile`（同时比对 `st_dev`、`st_ino`、`st_size`、`st_mtim.{tv_sec, tv_nsec}` 与 `st_ctim.{tv_sec, tv_nsec}`）；任一不匹配则丢弃缓冲返回 `nullptr`。

### 3.3 空作用域自动回收 DEX 缓存
在 `isProcessScopedInCompanion(procName)` 中：
- 记录刷新前 `previouslyActive = (cache.count > 0)`；
- 若刷新后 `cache.count == 0`（用户清空了 `scope.conf` 或禁用了模块），在释放 `g_scope_cache.mu` 后再加锁 `g_dex_cache.mu`，调用 `clearDexCacheLocked(g_dex_cache)` 同时释放封存 `mfd` 与已校验的原始字节缓存 `raw`。

---

## 4. Companion 二进制通信协议

通信通道为 Zygisk 提供的 ABI 感知 Unix Domain Socket（`api_->connectCompanion()`），客户端与服务端均通过 `setSocketTimeoutMsBestEffort(fd, 1500)` 设置尽力而为的 `SO_RCVTIMEO` / `SO_SNDTIMEO`，所有写操作均带 `MSG_NOSIGNAL` 防止 `SIGPIPE`。

### 4.1 请求帧（Client -> Companion）

```text
Offset  Size (bytes)  Field                 Value / Constraint
------  ------------  --------------------  ------------------------------------------
0       4             magic (uint32_t)      0x41485A53u ("AHZS") 主请求（优先 sealed memfd）
                                            0x41485A49u ("AHZI") 内联流请求（无 SCM_RIGHTS FD 传递）
4       4             nameLen (uint32_t)    1 .. 255 (字节长度，不含 NUL 终止符)
8       nameLen       procName (UTF-8)      严格通过 aha::validProcessName 校验
```

`static_assert(sizeof(CompanionRequestHeader) == 8 && sizeof(CompanionReply) == 8);`

### 4.2 响应帧（Companion -> Client，`sendmsg` / `recvmsg`）

```text
Offset  Size (bytes)  Field                 Value
------  ------------  --------------------  ------------------------------------------
0       4             size (uint32_t)       DEX 字节数（仅 mode == 2 或 mode == 3 时 > 0）
4       4             mode (uint32_t)       0 = kReplyModeError
                                            1 = kReplyModeNotScoped
                                            2 = kReplyModeMemfd（主路径，附带 1 个 SCM_RIGHTS fd）
                                            3 = kReplyModeInline（内联路径，紧随 size 字节原始 DEX）
```

### 4.3 `SCM_RIGHTS` 描述符校验、多层回退与泄漏防护
- 接收侧 `recvReplyWithFd` 使用 `recvmsg(sock, &msg, MSG_CMSG_CLOEXEC)` 并预留充足的辅助消息缓冲区（`CMSG_SPACE(sizeof(int)) + 256`），避免内核附带 `SCM_CREDENTIALS` / `SCM_SECURITY` 造成控制消息截断：
  - 验证 `recvd == sizeof(CompanionReply)` 且 `(msg.msg_flags & MSG_TRUNC) == 0`；
  - 遍历 `CMSG_NXTHDR` 时安全忽略非 `SCM_RIGHTS` 辅助头；若出现多余 `SCM_RIGHTS` FD 立即 `close(fd)` 防止描述符泄漏。
- **主路径（`mode == kReplyModeMemfd` 且 `recvFd >= 0`）**：
  1. `0 < reply.size <= 16 MiB`；
  2. `fcntl(recvFd, F_GET_SEALS)` 成功时验证包含全部 `kRequiredSeals`（`F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL`）；若在受限内核/策略下返回 `EINVAL`/`ENOSYS`/`EPERM`，输出 `LOGW` 并继续通过 `fstat` + DEX 魔数校验；
  3. `fstat(recvFd, &st)` 为常规文件且 `st.st_size == reply.size`；
  4. `mmap(nullptr, reply.size, PROT_READ, MAP_PRIVATE, recvFd, 0)` 后**立即无条件 `close(recvFd)`**，保证跨越 `preAppSpecialize` 返回时进程 FD 表零新增；
  5. 校验 DEX 头部 8 字节 `isValidDexMagic`：`dex\n` + 3 位 ASCII 数字（如 `035`/`039`/`041`）+ `\0`。
- **SELinux/内核剥离 `SCM_RIGHTS` 时的自动内联回退（`kCompanionMagicInline` / `"AHZI"`）**：
  - 在严格 SELinux Enforcing 策略（例如 Android 17 `zygote` 与 `ksu` 域间拒绝 `selinux_file_receive`）下，内核会剥离 `SCM_RIGHTS` 描述符并置 `MSG_CTRUNC`（客户端收到 `mode == kReplyModeMemfd` 但 `recvFd == -1`）；
  - 此时 Companion 已确认该进程属于活跃 `scope.conf`，客户端立即通过 `kCompanionMagicInline`（`"AHZI"`）发起二次轻量连接，直接从 Companion 内存缓存 `CompanionDexCache.raw` 经纯 Unix Socket 数据流（零 `SCM_RIGHTS` 传递）读取 `kReplyModeInline` 字节并校验 `isValidDexMagic`，无需修改任何 SELinux 策略且完整保留免重启 DEX 热更新能力。
- **二级兜底（`loadDexViaModuleDir`）**：
  - 仅在 Companion 已确认进程命中作用域且内联流读取也异常失败时，调用 `api_->getModuleDir()` + `openat(dirFd, "dex/classes.dex", O_RDONLY | O_CLOEXEC | O_NOFOLLOW)` 读取并校验常规 DEX 文件，读完立即关闭全部 FD；未命中作用域的进程绝不会触发此路径，保持 Fail-Closed 语义。
- 客户端在 `postAppSpecialize` 完成 `ByteBuffer` 拷贝后，根据 `dex_is_mmap_` 分别执行 `munmap` 或 `free` 立即释放映射/缓冲；非作用域进程（`kReplyModeNotScoped`）保持完全静默。

---

## 5. Native 生命周期与 JNI 移交契约

### 5.1 进程过滤与卸载策略
- `preServerSpecialize`：无条件调用 `api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY)`，绝不驻留 `system_server`。
- `preAppSpecialize(args)`：
  1. 若 `args == nullptr`、`args->nice_name == nullptr` 或 `*(args->is_child_zygote) == JNI_TRUE`，立即 `DLCLOSE_MODULE_LIBRARY` 返回；
  2. 凡用户显式写入活跃 `scope.conf` 的目标进程均正常进入 Companion 握手；
  3. 若进程名未通过 `validProcessName` 或 Companion 未返回有效 DEX，立即 `DLCLOSE_MODULE_LIBRARY` 返回。
- `postAppSpecialize`：
  1. 栈上构造 RAII `DlcloseGuard dlcloseGuard(api_)`，确保无论成功或任意异常退出路径均会调用 `api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY)` 卸载 `.so`；
  2. 在 `LocalFrameGuard frame(env_, 64)` 保护下执行 `createJvmOwnedDirectBufferFromRaw`：
     - 用 `env->NewDirectByteBuffer(srcPtr, len)` 包装只读 `mmap` 视图；
     - 调用 `ByteBuffer.allocateDirect(len)` -> `dstBuf.put(srcView)` -> `dstBuf.rewind()` 完成零 Java `byte[]` 中间拷贝；
     - 立即调用 `releaseDexMapping()` 执行 `munmap(dex_ptr_, dex_size_)` 或 `free`，在执行任何 Java 字节码前解除原映射/缓冲；
  3. 实例化 `dalvik/system/InMemoryDexClassLoader(byteBuf, ClassLoader.getSystemClassLoader())`，加载 `com.aha.zygisk.ZygiskEntry`；
  4. 在 Native 可信帧中通过 `env_->ToReflectedMethod(atCls, curAppMid, JNI_TRUE)` 预解析 `android/app/ActivityThread#currentApplication()Landroid/app/Application;`；若预解析返回 `nullptr`，输出 `LOGW` 并继续向 Java 传递 `nullptr`（由 `ZygiskEntry.resolveCurrentApplication()` 内的三层 Java 反射回退接管）；
  5. 调用 Java 静态入口：
     - 类名：`com.aha.zygisk.ZygiskEntry`
     - 方法名：`onZygiskLoad`
     - JNI 签名：`(Ljava/nio/ByteBuffer;Ljava/lang/String;Ljava/lang/reflect/Method;)V`

### 5.2 `ZygiskEntry` 入口行为（[ZygiskEntry.java](../app/src/main/java/com/aha/zygisk/ZygiskEntry.java)）
- 幂等保护：`LOADED.compareAndSet(false, true)` 确保每进程至多初始化一次。
- 强引用保活：将 `dexBuffer` 存入 `static volatile ByteBuffer keepAliveDexBuffer`。
- `Application` 就绪等待（线程 `aha-app-wait`）：
  - 轮询 `resolveCurrentApplication()`（优先 `jniCurrentAppMethod.invoke(null)`，依次回退 `ActivityThread.currentApplication()`、`AppGlobals.getInitialApplication()`、`ActivityThread.mInitialApplication`），间隔 `150 ms`，上限 `200` 轮（`30 s`）；
  - 通过 `isStubApplication(Application)` 识别常见多级壳/包装 `Application`（类名含 `stubapplication`、`proxyapplication`、`wrapperapplication`、`stubshell` 或前缀 `com.ali.mobisecenhance.`），给予 `30` 轮（约 `4.5 s`）替换宽限后再移交 `RuntimeBootstrap.start(app, loadedProcessName, app.getClassLoader())`。

---

## 6. 刷机安装、原子热更与只读诊断脚本

### 6.1 `customize.sh` 原子发布逻辑
1. **前置校验**：要求 `API >= 28`、`ARCH` 属于 `arm64`/`arm64-v8a`/`arm`/`armeabi-v7a`；验证 `dex/classes.dex`、`action.sh`、`webui.sh`、`webroot/index.html`、`module.prop`、`zygisk/arm64-v8a.so`、`zygisk/armeabi-v7a.so` 均为非空常规文件且非符号链接，且 `classes.dex <= 16777216` 字节（16 MiB）。
2. **活跃 `scope.conf` 保护**：若活跃目录 `/data/adb/modules/aha_zygisk/scope.conf` 已存在（即使是用户显式清空的空文件），拷贝覆盖到 `$MODPATH/scope.conf`，确保重启升级绝不抹除用户配置；`action.sh` 与 `webui.sh` 权限固定设为 `0755`，`scope.conf` 权限固定设为 `0600`（root 独占）。
3. **免重启热发布判定（`aha_same_native`）**：
   - 当且仅当活跃目录未禁用/未标记移除，且 `arm64-v8a.so` 与 `armeabi-v7a.so` 两个原生库的 64 位 SHA-256 哈希与新包**完全一致**时触发；
   - `aha_publish` 通过同目录 `mktemp "$_dst.tmp.XXXXXX"` -> `cp -f` -> `chmod` -> `mv -f` 原子替换 `dex/classes.dex`（`0644`）、`action.sh`（`0755`）、`module.prop`（`0644`）、`webui.sh`（`0755`），并通过 `aha_publish_webroot` 逐文件原子热同步 `webroot/**`（`0644`）并清理已移除的旧静态资源，**绝不覆盖活跃 `scope.conf`**；
   - 目标应用下次冷启动时 Companion 通过 `sameFile` 检测到新 `classes.dex` 的 `ino`/`mtime`/`ctime` 变更，自动重建 `sealed memfd`；AHA Console 重新打开即刻加载新版静态资源与 `webui.sh`，均无需重启设备。
4. **必须重启一次的场景**：首次安装、更新了 C++ 原生 `.so`、或模块处于禁用/重装状态时，须重启一次让 Zygisk 重新注册 `.so`。

### 6.2 `action.sh` 只读诊断输出说明
`action.sh` 设计为**严格只读诊断脚本**（不修改模块文件、不强杀应用），输出项包括：
- 模块启用状态、活跃版本号（`module.prop`）与活跃 `classes.dex` 字节数；
- 若存在 `modules_update/aha_zygisk/scope.conf` 且与活跃副本内容不一致，提示用户在重启前核对；
- 使用与 `scope.hpp` 同构的 `LC_ALL=C awk` 正则对活跃 `scope.conf` 做全量静态语法与容量（≤ 64 KiB / ≤ 256 条）校验；
- 打印已配置条目数，并对每条配置进程执行 `pidof`，若运行中则输出 `pid` 及 `/proc/$PID/maps` 中 `aha_zygisk` 映射计数（正常应恒为 `resident_so_maps=0`）。

### 6.3 `webui.sh` Root 后端契约与 AHA Console 协议
内置 **AHA Console** 源码位于 `webui-src/`（Vue 3 + Vite 离线打包至 [zygisk-module/webroot/index.html](../zygisk-module/webroot/index.html)、`style.css` 与 `app.js`，零外部 CDN 依赖），通过单一白名单后端脚本 [zygisk-module/webui.sh](../zygisk-module/webui.sh) 执行全部 Root 操作，避免在前端 JS 中拼接复杂命令。

**传输与桥接约束**：
- **单行 Base64 响应帧**：`webui.sh` 全部输出均编码为单行 UTF-8 Base64 JSON（`base64 | tr -d '\r\n'`），支持 `AHA_RAW_JSON=1` 原始 JSON 输出，彻底消除单行 `ksu.exec` 桥实现的多行截断风险；失败时返回 `{"ok":false,"error":"..."}` 并以非零退出码结束。
- **双模式桥接（`webui-src/src/bridge.js`）**：`runBridge(bridge, args)` 优先调用现代 3 参数异步回调桥 `window.ksu.exec(cmd, '{}', '__aha_ksu_cb_<n>')`，在严格 1 参数桥抛出异常或同步返回 Promise / String 时自动无缝回退至 1 参数 `window.ksu.exec(cmd)` / `window.kernelsu.exec(cmd)`，并剥离可选 `AHA_B64:` 前缀。
- **参数安全边界**：所有包名参数强制通过纯包名白名单校验（`^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$`，≤ 255 字节，禁止 `:suffix` 与路径分隔符）；所有目标文件操作拒绝符号链接（`[ ! -L ... ]`）。

**子命令清单**：

| 子命令 | 入参约束 | 核心行为与返回字段 |
| --- | --- | --- |
| `status` | 无参 | 返回模块版本/启用态、Zygisk 实现与版本（Zygisk Next / ReZygisk / NeoZygisk / Magisk）、活跃 `classes.dex` 字节数与 SHA-256 前 12 位、作用域条数及各目标进程 `pid` 与 `/proc/<pid>/maps` 的 `resident_so_maps` 计数 |
| `packages [user\|all]` | 白名单 `user`（默认）或 `all` | 调用 `pm list packages [-3]` 列出包名，标注 `in_scope`、`has_subprocesses`、`running` 与 `pid` |
| `scope-get` | 无参 | 读取活跃 `scope.conf` 原文 `raw`、同构校验态 `valid`/`error` 及解析条目 `entries` |
| `scope-set <base64>` | 仅 `[A-Za-z0-9+/=]`，解码后 ≤ 64 KiB | 解码到同目录临时文件后执行与 `scope.hpp` 完全同构的校验（≤ 64 KiB、无 `\0`、单行 ≤ 255 B、≤ 256 条、支持精确进程名与 `:prefix*` / `:*` 末尾通配），全部通过后 `chmod 0600 + mv -f` 原子替换；校验失败直接删除临时文件不改写现网配置 |
| `restart <pkg>` | 严格纯包名 | 执行 `am force-stop <pkg>` 使新作用域或热更 DEX 在下次冷启动生效 |
| `bridge-info [pkg]` | 可选纯包名 | 扫描 `<captureDir>/.bridge_endpoints/*.json`（兼容旧 `.bridge_endpoint`），返回各进程桥接端口、`pid`、`process`、`sub_app_ids` 与存活态（不暴露 `token`） |
| `captures` | 无参 | 扫描作用域内全部包名在外部与内部私有目录（`aha_captures/`）的 `capture-*.jsonl` 分片统计、当前 `capture_mode`（`full`/`auth_only`/`errors_only`）、`dedup_mode` 及跨重启完整/不完整接口数 `captured_unique_endpoints`/`captured_partial_endpoints` |
| `capture-mode <pkg> [get\|full\|auth_only\|errors_only]` | 纯包名与模式白名单 | 查询或原子切换单应用采集模式（写入 `settled_endpoints.txt` 的 `# mode=...` 保留现有已沉淀规则并自动对齐 FUSE/SELinux 权限） |
| `capture-policy <pkg> <show\|set\|include\|exclude\|allow-binary\|remove-rule\|clear-rules> [...]` | 纯包名与规则白名单 | 查询或原子管理 `<captureDir>/capture_policy.conf`（`dedup_mode`、`upgrade_on_new_params`、`allow_protobuf`、主机/路径 `include`/`exclude`/`allow_binary_pattern` 规则）并对齐权限 |
| `capture-index <pkg> <list\|reset\|lock> [endpoint_key]` | 纯包名与端点键白名单 | 查看 `captured_endpoints.idx`（v1/v2 完整度状态、得分、已见参数键与手动锁）、重置全部或单条端点、或手动锁定单条端点 |
| `sync-settled [pkg]` | 可选纯包名 | 从契约目录同步全部或单应用的 `settled_endpoints.txt`（保留已有的 `# mode=auth_only`/`errors_only` 指令） |
| `capture-tail <pkg> [limit]` | 纯包名；`limit` 默认 `20`、上限 `50` | 读取最新分片的最近 `limit` 条原始 NDJSON 行字符串返回给前端逐条解析展示 |
| `capture-export <pkg>` | 严格纯包名 | 复制 `capture-*.jsonl` 分片至 `/sdcard/Download/AhaCaptures/<pkg>/`（内外同名分片自动加 `internal-` 前缀防覆盖） |
| `capture-clear <pkg>` | 严格纯包名 | 清理该包内外捕获目录下的 `capture-*.jsonl` 常规分片文件，同时移除 `captured_endpoints.idx` 跨重启去重索引（下次访问将重新抓满完整样本） |
| `tools` | 无参 | 扫描 `/data/adb/modules/aha_zygisk/tools/` 与 `/data/adb/aha/tools/` 下常规非软链 `*.json`（单文件 ≤ 512 KiB、上限 64 个），返回存储目录、外部 Agent 读取命令与文件 Base64 内容供前端按应用分组解析展示 |
| `tool-delete <source> <filename>` | `source` 仅限 `adb`/`module`（兼容别名 `download`）；文件名白名单 `^[A-Za-z0-9][A-Za-z0-9._-]*\.json$` | 安全移除指定契约 JSON 文件（拒绝软链与路径穿越） |
| `logs [lines]` | 正整数，默认 `120`、上限 `1000` | 返回 `logcat -d -t <lines> -s AhaRuntime` 及 `action.sh` 只读诊断摘要 |
