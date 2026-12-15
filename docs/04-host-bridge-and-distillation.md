# 04. AHA Bridge、AHA Distiller 与 AHA MCP 接入详尽规格

本文档以 **AHA Bridge**（`bridge/`）源码、**AHA Distiller**（[tools/distill_ndjson.py](../tools/distill_ndjson.py)）、**`aha` CLI**（[tools/aha_cli.py](../tools/aha_cli.py)）、**AHA MCP**（[tools/aha_mcp.py](../tools/aha_mcp.py)）以及响应格式化与样本存储模块为依据，详细说明弱引用客户端注册表、声明式协议执行底座、离线 NDJSON 契约蒸馏规则、进程外 CLI / MCP 协同与新增协议栈扩展指南。

---

## 1. 弱引用客户端注册表（`HostClientRegistry`）

源码：[HostClientRegistry.java](../app/src/main/java/com/aha/zygisk/bridge/HostClientRegistry.java)

`HostClientRegistry` 统一管理端侧探测器发现的宿主存活网络客户端，严格遵守以下约束：
- **枚举类型（`ClientType`）**：`OKHTTP`、`RETROFIT`、`MTOP`、`TTNET`、`HTTPGROUP`、`RPC_QUEUE`、`CUSTOM`。
- **弱引用存储与防泄漏**：每个槽位保存 `tag`、`interceptorCount` 与 `WeakReference<Object>`，绝不阻碍宿主 GC 回收短生命周期或重建后的网络客户端；所有读写接口在加锁进入后均自动执行 `pruneClearedLocked` 清理失效槽位。
- **Host 亲和路由（`recordHostAffinity` / `resolveBestClientForUrl`）**：`OkHttpNetworkProbe` 在观察到请求时按弱引用记录 `host -> OkHttpClient` 亲和映射（LRU 上限 128）；桥接执行未显式指定 `clientTag` 时，优先选择精确主机或同根域名亲和的客户端，其次选择拦截器数最多的 API 客户端，最后回退主客户端。

---

## 2. 宿主内声明式协议执行桥（AHA Bridge / `bridge/`）

### 2.1 请求与响应契约
- **`ProtocolRequest`**（[ProtocolRequest.java](../app/src/main/java/com/aha/zygisk/bridge/ProtocolRequest.java)）：不可变声明式调用描述，同时覆盖 REST/HTTP 风格与 RPC 风格协议栈：
  - 路由字段：`preferredClient`（默认 `ClientType.OKHTTP`）、`clientTag`（可选，为空取主客户端）
  - HTTP 字段：`method`（默认 `"GET"`）、`url`、`headers`、`queryParams`、`contentType`（默认 `"application/json; charset=utf-8"`）、`body`
  - RPC 字段：`apiName`、`apiVersion`（默认 `"1.0"`）、`needEcode`（默认 `false`）、`needSession`（默认 `false`）、`allowUnsafeRpc`（默认 `false`，显式覆写 RPC 写操作安全护栏）
  - 控制字段：`timeoutMs`（默认 `15000`）
- **`ProtocolResponse`**（[ProtocolResponse.java](../app/src/main/java/com/aha/zygisk/bridge/ProtocolResponse.java)）：统一结构化返回对象，包含 `success`、`statusCode`、`retCode`、`retMessage`、`headers`、`body`、`durationMs`、`error`、`executedBy`。
- **`HostProtocolExecutor` & `CompositeProtocolExecutor`**（[HostProtocolExecutor.java](../app/src/main/java/com/aha/zygisk/bridge/HostProtocolExecutor.java)、[CompositeProtocolExecutor.java](../app/src/main/java/com/aha/zygisk/bridge/CompositeProtocolExecutor.java)）：`CompositeProtocolExecutor` 默认内置 `OkHttpProtocolExecutor`、`MtopProtocolExecutor` 与 `RpcProtocolExecutor`，并通过 `registerExecutor(HostProtocolExecutor)` 支持动态扩展。

### 2.2 `OkHttpProtocolExecutor` 反射执行细节
源码：[OkHttpProtocolExecutor.java](../app/src/main/java/com/aha/zygisk/bridge/OkHttpProtocolExecutor.java)

1. 按 `clientTag` 从 `HostClientRegistry` 获取存活的 `OkHttpClient`；基于客户端自身的 `ClassLoader` 与包前缀解析同包类或标准 `okhttp3.*`（`Request`、`Request$Builder`、`RequestBody`、`MediaType`），天然兼容阴影打包与测试替身。
2. 将 `queryParams` URL 编码后拼入 `url`，写入全部 `headers`（优先 `header(k, v)`，回退 `addHeader(k, v)`）。
3. **OkHttp 3 / 4 双兼容构建 `RequestBody`**：当存在正文或方法为 `POST`/`PUT`/`PATCH` 时，依次探测 `RequestBody.create(MediaType, String)`（OkHttp 3）、`RequestBody.create(String, MediaType)`（OkHttp 4）与 `RequestBody.create(String)`；`MediaType` 解析兼容 `parse(String)` 与 `get(String)`。
4. 通过 `client.newCall(okRequest).execute()` 同步执行并提取 `code`、`headers`、`body().string()`，`finally` 块中无条件静默关闭 `response.close()` 防止连接池泄漏。

### 2.3 `MtopProtocolExecutor` 反射执行细节
源码：[MtopProtocolExecutor.java](../app/src/main/java/com/aha/zygisk/bridge/MtopProtocolExecutor.java)

1. 校验 `request.apiName` 非空并获取存活的 `Mtop` 实例。
2. 反射构造 `mtopsdk.mtop.domain.MtopRequest`（或同包测试类），依次注入 `setApiName`、`setVersion`、`setNeedEcode`、`setNeedSession`、`setData`。
3. 构建调用器优先尝试 `com.taobao.tao.remotebusiness.MtopBusiness.build(Mtop, MtopRequest[, ttid])`，回退 `mtop.build(MtopRequest[, ttid])`；若存在自定义请求头则调用 `builder.headers(Map)`。
4. 调用 `builder.syncRequest()` 同步获取 `MtopResponse`，提取 `responseCode`、`retCode`、`retMsg`、`headerFields`（自动展开单值 `List`）与正文（优先 `getBytedata()` UTF-8 解码，回退 `getDataJsonObject()`）；当 `retCode` 为 `SUCCESS` 或 2xx 且无错误码时判定 `success = true`。

### 2.4 `RpcProtocolExecutor` 与安全护栏
源码：[RpcProtocolExecutor.java](../app/src/main/java/com/aha/zygisk/bridge/RpcProtocolExecutor.java)、[WeChatNetSceneAdapter.java](../app/src/main/java/com/aha/zygisk/probe/rpc/WeChatNetSceneAdapter.java)

1. 响应 `ClientType.RPC_QUEUE`（对应契约 `stack: "rpc"` 或 `"wechat-netscene"`），从 `HostClientRegistry` 获取已发现的存活 RPC 队列并匹配对应 `RpcQueueAdapter`。
2. **默认只读安全护栏**：执行前强制调用 `adapter.isUnsafeOperation(uri, sceneType)`，对可能修改客户端同步状态（`newsync`/`synccheck`/`newinit`/`oplog`）、发送消息/媒体（`newsendmsg`/`sendmsg`/`uploadmsgimg` 等）或涉及账号/支付的敏感 CGI 默认拒绝执行并返回 `blocked-unsafe-rpc:`，仅当请求显式设置 `allow_unsafe_rpc=true` 时才允许覆写。
3. 通过已观测的只读场景类（或 `X-Rpc-Scene-Class` 请求头）构造场景对象并在 `CaptureObservationScope` 内经临时一次性 `Proxy` 监听器等待回包，以 `ReflectiveObjectSerializer` 序列化响应 POJO 返回。

---

## 3. AHA Distiller — 离线 NDJSON 协议蒸馏引擎（`tools/distill_ndjson.py`）

源码：[tools/distill_ndjson.py](../tools/distill_ndjson.py)（仅使用 Python 3 标准库，无第三方依赖）

### 3.1 命令行用法

```bash
# 读取单个文件或目录（自动递归加载所有 *.jsonl，跳过损坏行并计数）
python3 tools/distill_ndjson.py /path/to/aha_captures/

# 导出格式化 JSON 契约草案文件（支持按 --sub-app 过滤单个子应用）
python3 tools/distill_ndjson.py /path/to/aha_captures/ --sub-app wx1234567890abcdef -o /path/to/draft_contracts.json

# 输出紧凑单行 JSON（便于管道对接 AI 或网关）
python3 tools/distill_ndjson.py /path/to/aha_captures/ --compact -o /path/to/draft.json
```

### 3.2 确定性归约、子应用分组与无 Schema Protobuf 解包
- **分组与流量还原**：按 `(package_name, sub_app_id, endpoint_key)` 聚合样本（无 `sub_app_id` 时与旧版完全一致），保留 `sub_app_id`、`sub_app_name` 与子进程 `target_process` 提示；通过 `sample_count + sum(duplicate_suppressed_count)` 估算端侧原始真实请求总量 `estimated_total_requests`。
- **无 Schema Protobuf / gRPC 自动解码（[tools/protobuf_wire.py](../tools/protobuf_wire.py)）**：当请求体或响应体为 `"base64:<...>"` 或 Protobuf/gRPC 载荷时，纯标准库解码器自动剥离 gRPC/gRPC-Web 5 字节帧头（支持 gzip 压缩帧解压），解析 wire types `0`/`1`/`2`/`5`（智能区分可打印 UTF-8、嵌套消息与原始字节 `hex:`/`base64:`，重复字段自动归并为数组），输出 `"f1"`/`"f2"` 结构并附带 `_wire_meta`；同时集成至 `tools/distill_ndjson.py`（标记 `payload_encoding: "protobuf"`）与 `tools/response_sample_store.py`（`aha samples show --section schema` 自动展开字段树）。
- **请求参数角色推断（`ParamAccumulator`）**：
  - 同时扫描 `query_params`（缺失时自动回退解析 `url`）与 JSON 请求体顶层字段（标注 `in: "query"` 或 `"body"`）；
  - 类型自动推断覆盖 `integer`、`number`、`boolean`、`string`、`array`、`object`、`null`；
  - **必填/选填**：`present_count == total_samples` 判为 `required`，否则 `optional` 并附 `presence_ratio`；
  - **常量值**：样本数 ≥ 2 且所有样本取值恒定时，标记 `constant_value`（在生成的 MCP `input_schema` 中自动隐藏为固定常量，不暴露给 AI 乱填）；
  - **枚举候选**：不同取值数位于 `2 .. 8`（`MAX_ENUM_CARDINALITY = 8`）且样本数足够时，输出排序后的 `enum_candidates`；
  - **分页参数候选**：参数名命中 `PAGINATION_HINTS`（`page`、`pageno`、`page_no`、`pagenum`、`page_num`、`pagesize`、`page_size`、`cursor`、`next_cursor`、`nextcursor`、`offset`、`limit`、`since_id`、`max_id`、`last_id`、`scroll_id`、`token`、`next_token`）或以 `_cursor`/`_page` 结尾时，标记 `pagination_candidate: true`。
- **响应 Schema 树归并（`SchemaNode`）**：仅用 2xx 且无异常的样本递归合并 JSON 结构（最大深度 `MAX_SCHEMA_DEPTH = 8`，单数组最多抽样前 16 项），为每个字段输出 `type`、`nullable`、`seen_count`、`presence_ratio`、嵌套 `properties` 与数组 `items`。
- **错误变体隔离**：非 2xx 或含 `error` 字段的样本绝不污染成功响应 Schema，而是按 `(status_code, error)` 独立汇总到 `error_variants`（含出现次数与独立错误响应 Schema）。

### 3.3 输出契约草案结构样例

```json
{
  "schema_version": "aha.contract.draft.v1",
  "total_records_processed": 12,
  "malformed_lines_skipped": 0,
  "app_count": 1,
  "apps": [
    {
      "package_name": "com.example.shop",
      "endpoint_count": 1,
      "endpoints": [
        {
          "endpoint_key": "GET api.example.com/v1/items/{id}",
          "methods": ["GET"],
          "stacks": ["okhttp"],
          "hosts": ["api.example.com"],
          "normalized_path": "/v1/items/{id}",
          "sample_count": 4,
          "estimated_total_requests": 19,
          "success_sample_count": 3,
          "observed_pages": ["com.example.shop.ui.ItemListActivity"],
          "parameters": [
            {"name": "page", "in": "query", "role": "required", "required": true, "types": ["integer"], "pagination_candidate": true},
            {"name": "sort", "in": "query", "role": "optional", "required": false, "types": ["string"], "enum_candidates": ["hot", "new"]}
          ],
          "response_schema": {"type": "object", "nullable": false, "seen_count": 3, "properties": {}},
          "error_variants": [{"status_code": 429, "count": 1, "response_schema": {"type": "object", "nullable": false, "seen_count": 1}}]
        }
      ],
      "draft_tools": [
        {
          "name": "shop_get_v1_items_by_id",
          "endpoint_key": "GET api.example.com/v1/items/{id}",
          "method": "GET",
          "stack": "okhttp",
          "input_schema": {
            "type": "object",
            "properties": {
              "page": {"type": "integer", "in": "query", "pagination": true},
              "sort": {"type": "string", "in": "query", "enum": ["hot", "new"]}
            },
            "required": ["page"]
          },
          "output_schema": {},
          "observed_pages": ["com.example.shop.ui.ItemListActivity"]
        }
      ]
    }
  ]
}
```

---

## 4. 宿主本地 RPC 桥、已沉淀去重与 `aha` CLI / AHA MCP 接入

宿主进程内不运行任何大模型客户端或对外暴露端口，全部协议控制与 AI 消费均由进程外纯标准库工具协同完成：

### 4.1 多进程宿主本地回环执行桥（`HostBridgeServer`）
源码：[HostBridgeServer.java](../app/src/main/java/com/aha/zygisk/bridge/HostBridgeServer.java)

- 随 `TrafficProbePlugin.onAttach()` 在 `127.0.0.1:0`（仅回环、临时端口、严格 Fail-Open）拉起，全部进程统一将 `{"port","token","pid","package","process","sub_app_ids","started_at_ms"}` 原子写入 `<captureDir>/.bridge_endpoints/<safe_process_name>.json`（冒号等特殊字符转为 `__`，例如 `com.tencent.mm__appbrand1.json`）；仅主进程额外维护向后兼容的 `<captureDir>/.bridge_endpoint`，进程退出或 `stop()` 时严格只清理自身端点文件，绝不误删兄弟进程文件。
- 支持行分隔 JSON-RPC 动作：`ping`（含 `process`、`sub_app_ids`、`clients.rpc_queue`、`allow_protobuf`、`policy_allow_binary_count`、`capture_mode`、`dedup_mode`、`upgrade_on_new_params`、`policy_include_count`/`policy_exclude_count`/`policy_skipped`、`captured_index_complete`/`captured_index_partial`/`captured_index_skipped`、`jsse_passthrough`、`jsse_early_body_skips`）、`reload_settled`、`reload_policy`、`reset_captured_index`、`lock_captured_endpoint`、`auth_snapshot`、`execute`（支持 `allow_unsafe_rpc` 参数，并在 `CaptureObservationScope` 内执行与刷新快照）。
- **多进程桥接路由与广播**：`aha_cli.py` 扫描 `.bridge_endpoints/*.json`（兼容 `.bridge_endpoint`），支持在契约顶层/工具级声明 `target_process`（如 `com.tencent.mm:appbrand*` 或 `:appbrand`）、`sub_app_id`（支持契约命名 `<pkg>__<sub_app_id>.json`）或 CLI `--process` / MCP `_process` 参数自动路由到匹配的存活子进程桥接；策略重载、已沉淀同步与索引清理会自动广播通知全部存活进程桥接。

### 4.2 跨重启单调完整度去重、采集策略过滤、省电 `auth_only` 与被动鉴权快照
源码：[CapturedEndpointIndex.java](../app/src/main/java/com/aha/zygisk/capture/CapturedEndpointIndex.java)、[CapturePolicyRegistry.java](../app/src/main/java/com/aha/zygisk/capture/CapturePolicyRegistry.java)、[SettledEndpointRegistry.java](../app/src/main/java/com/aha/zygisk/capture/SettledEndpointRegistry.java)、[AuthSnapshotVault.java](../app/src/main/java/com/aha/zygisk/capture/AuthSnapshotVault.java)

- **严格过滤优先级**：`settled_endpoints.txt`（已沉淀工具或 `auth_only` 最高优先级，永不复抓） > `capture_policy.conf`（`exclude` 黑名单 / `include` 白名单） > `captured_endpoints.idx`（跨重启完整度去重） > `TrafficNoiseFilter`（静态资源/埋点噪声）。前三层命中跳过时仍执行 `observeAuthHeaders(...)` 保鲜 `auth_snapshot.json`。
- **`CapturedEndpointIndex`（`captured_endpoints.idx` v2 单调完整度去重）**：按归一化端点键（`METHOD host/normalized_path`，上限 512 条，2s 防抖原子落盘，兼容读取 v1）记录完整度分级（`INCOMPLETE=0 < PARTIAL=1 < COMPLETE=2`）、丰富度评分（`0..1000`）、已观测参数键集合与手动锁标记：
  - 空数组 `{"data":[]}`、`data:null`、业务错误信封（非 0/200 `status`/`code` 且含 `message`）或极空对象判为 `PARTIAL`（不锁死，不阻塞下次重采）；非空 JSON 列表/实质对象、`204` 或 64 KiB 截断大响应判为 `COMPLETE`；
  - **单调升级、绝不降级**：`PARTIAL -> COMPLETE`（或 `COMPLETE` 且出现新查询/JSON 参数键）触发 `ACCEPT_COMPLETENESS_UPGRADE` 突破采样配额强制落盘并合并参数键；一旦 `COMPLETE`，后续空列表或 500/错误直接丢弃且绝不覆盖/降级；已 `COMPLETE` 且无新参数键的请求在读正文/解压前即 O(1) 短路跳过；
  - 冷启动时若分片已清空则自动清理过期索引；若索引缺失但已有分片则 2 MiB 有界单调补种；可通过 `aha capture-index <pkg> list|reset [endpoint_key]|lock <endpoint_key>` 或 MCP `aha_capture_policy` 在线精细控制。
- **`CapturePolicyRegistry`（`capture_policy.conf` 每应用采集策略）**：支持 `dedup_mode=once_complete|off`、`upgrade_on_new_params=true|false`、`allow_protobuf=true|false` 以及 `include=`/`exclude=`/`allow_binary_pattern=`（支持 `host`、`*.domain.com`、`host/prefix*`、`METHOD host/path`），通过 `aha capture-policy <pkg> show|set|include|exclude|allow-binary|remove-rule|clear-rules` 免重启热生效。
- **`SettledEndpointRegistry`**：从宿主可读的 `<captureDir>/settled_endpoints.txt` 加载已蒸馏端点（支持精确 `METHOD host/normalized_path`、`ANY host/path` 与前缀 `*`），支持三种模式：
  - `# mode=drop`（对外显示 `full`）：跳过已沉淀端点，继续采集未沉淀接口；
  - `# mode=auth_only`（省电·仅保鲜认证）：跳过全部正文克隆、解压与 `.jsonl` 落盘，仅保持 `AuthSnapshotVault` 头级保鲜；若宿主已有高层客户端探测器（OkHttp/Retrofit/TTNet/MTOP），`JsseTlsNetworkProbe` 自动降为零开销原始套接字透传（新建连接直接返回未包装 delegate，存量连接单次 volatile 检查短路），并跳过冗余 Activity 恢复补扫；若宿主为纯 JSSE 栈，则切至仅解析请求/响应头的 `headers-only` 模式；
  - `# mode=errors_only`：仅记录非 2xx 错误以便漂移观测。
  - 每次 `webui.sh sync-settled` 或 CLI `sync-settled` 均自动保留现有 `# mode=...` 指令并对齐 `/data/media/0/Android/data/<pkg>` 的 `UID:GID` 与 SELinux MCS 标签；可通过 AHA Console「捕获」页、`aha capture-mode <pkg> auth_only` 或 MCP `aha_capture_mode` 随时免重启热切换。
- **TLS 媒体/二进制/已沉淀流早丢弃**：`Http1StreamParser` 与 `Http2StreamParser` 在解析完请求/响应头后，对静态资源后缀、非策略放行的二进制/媒体 `Content-Type`（`image/*`、`video/*`、`audio/*`、`font/*`、`application/octet-stream`、`text/event-stream` 等）、已沉淀端点及 `headers-only` 流量立即置 `skipResponseBody=true`，零分配跳过正文缓冲与 gzip/deflate 解压；对命中 `allow_protobuf` / `allow_binary_pattern` 的流量放行并按上限 128 KiB 编码为 `"base64:<...>"`。
- **`AuthSnapshotVault`（`auth_snapshot.json`，schema `aha.auth_snapshot.v1`）**：在常规使用与宿主桥执行期间被动按域名记录鉴权/会话/设备/版本请求头与 `query_params`（如 `access_key`、`token`、`sid`、`pass_ticket`、`uin`、`key` 等），自动剥离逐跳传输头、合并响应 `Set-Cookie` 到 `cookies` 与 `Cookie`，并在存在 `sub_app_id` 时同步隔离存储至 `hosts.<host>.sub_apps.<subAppId>`（`aha call` 优先匹配子应用隔离快照，缺失时回退宿主级快照）；多进程写盘通过 `CaptureFileLock` 执行 Reload-Merge-AtomicRename 合并更新，并记录 `app_version_name`/`app_version_code`/`apk_mtime_ms`。

### 4.3 通用外部抓包导入引擎（`tools/capture_importer.py` / `aha import-capture`）
针对纯 Native TLS 流量（如 XWeb Chromium 网页、Flutter BoringSSL 等），AHA 提供零 Hook 外部抓包导入通道：
```bash
tools/aha import-capture /path/to/traffic.har --package com.tencent.mm --format auto --update-auth-snapshot --distill-out /tmp/draft.json --json
tools/aha import-capture /path/to/mitm.jsonl --package com.tencent.mm --sub-app wx1234567890abcdef --sub-app-name DemoMini --update-auth-snapshot --json
```
- 支持 `auto` / `har`（HAR 1.2，含 base64 正文解码）/ `mitm-jsonl` / `ndjson` 格式自动识别并输出标准 AHA 分片 `<captureDir>/capture-imported-<ts>.jsonl`；
- 传入 `--update-auth-snapshot` 时自动提取安全认证头、Cookie/`Set-Cookie` 及白名单查询鉴权参数（含 `pass_ticket`/`uin`/`key`/`access_key` 等）并尊重 `sub_app_id` 隔离合并至 `auth_snapshot.json`，立即可用 `aha call` 实现零进程离线调用；
- 传入 `--distill-out` 时串行调用 `distill_ndjson.py` 生成契约草案；MCP 侧通过 `aha_import_capture` 暴露同等能力。

### 4.4 零 UI 无头唤醒、快照优先执行链、样本诊断与 `aha` CLI / AHA MCP
源码：[tools/response_formatter.py](../tools/response_formatter.py)、[tools/response_sample_store.py](../tools/response_sample_store.py)、[tools/aha_cli.py](../tools/aha_cli.py)、[tools/aha_mcp.py](../tools/aha_mcp.py)、[tools/aha](../tools/aha)

- **零 UI 无头进程唤醒（`webui.sh wake-headless` / `stop-headless`）**：不拉起任何 Activity 或虚拟屏幕，通过 `cmd deviceidle tempwhitelist` + 自动解析 `dumpsys package` 主进程 `ContentProvider` 权威名执行 `content query`（无 Provider 时回退显式广播 `com.aha.zygisk.HEADLESS_WAKE`）仅唤醒宿主主进程并等待 `HostBridgeServer` 就绪；调用结束后可由 `stop-headless` 立即 `am force-stop` 并清理 `.bridge_endpoint`。在 Linux chroot 环境下 `aha_cli.py` 自动通过 `nsenter -t 1 -m -- /system/bin/sh` 桥接 Android 宿主命令。
- **快照优先 → 无头按需升级执行链（`--mode auto`）**：
  - 契约支持可选 `auth_spec`（`tier`: `auto`/`snapshot_only`/`bridge_required`、`auth_query_params`、`refresh_tool`、`auth_error_statuses`、`auth_error_codes`、`auth_error_body_keywords`、`stop_after_headless`）；
  - 默认 `--mode auto` 优先零进程直接读取 `auth_snapshot.json` 进程外请求（按需注入快照头、Cookie 与 `auth_query_params`）；若返回鉴权失败则先尝试 `refresh_tool` 进程外刷新；仍失效或声明 `bridge_required` 时，再自动复用活跃 `HostBridgeServer` 或执行 `wake-headless` 实时签名调用并刷新 `auth_snapshot.json`，随后按配置自动 `stop-headless`（可加 `--keep-alive` 保持存活）。
- **高吞吐连接池、可选 `transport` 策略与实测分页探测（`_HttpConnectionPool` + `probe-pagination`）**：
  - 进程外 HTTP 执行采用纯标准库线程安全 Keep-Alive 连接池（按 `(scheme, host, port)` 复用 TLS/TCP 连接，自动对断连旧套接字重试一次，支持 `gzip`/`deflate` 解压）。
  - 契约支持可选 `transport`（`keep_alive`、`max_concurrency`、`request_delay_ms`、`timeout_s`、`retry_on_429`）与 `pagination` 块（默认单页调用零侵入，多页为按需显式开启）：
    - `page_parallel`：适用于页码或偏移分页（`page_param` / `offset_param` + `limit_param`），按波次并行拉取（`max_concurrency` 默认 6、上限 12），遇 HTTP `429` 时自动退避并将并发减半重试（`rate_limited_retries` 计入遥测），按页序归并、按 `dedup_key` 跨页去重，空页或 0 新增页立即早停；
    - `cursor_sequential`：适用于游标链式信息流（如 `first_cursor_param`/`next_cursor_param` 配合 `first_item.id`/`last_item.id` 或响应体 `data.next_cursor`），在单条 Keep-Alive 连接上顺序推进并在游标缺失、重复或 0 新增时立即停止；
    - `none`：显式标记非分页接口（即使传入 `--pages > 1` 也仅执行 1 页并返回 `stopped_reason: "pagination_disabled_for_tool"`）；`distill_ndjson.py` 对观测到分页参数的端点默认生成 `strategy: "auto", verified: false` 的保守提示。
  - **自动实测探测（`aha probe-pagination` / MCP `aha_probe_pagination`）**：针对任意新 App 工具运行 2–5 页实测基准，自动对比 `page_parallel`、`cursor_sequential` 与 429 降速顺序模式，按「零重复页与零 429 优先、吞吐与耗时其次」给出 `recommended_pagination` 与 `recommended_transport`，加 `--apply`（或 `apply=true`）一键落盘 `verified: true`；支持 `--disable` 直接锁定为 `strategy: "none"`。
  - 多页合并结果统一经 `response_formatter.format_response()` 渲染（未显式传 `--max-items` 时自动按总页数放大裁剪预算，不截断已拉取页），并在返回体中输出 `pagination` 耗时与分统计。
- **响应样本环形存储与离线格式化回归（`tools/response_sample_store.py`）**：默认存储于 `/data/adb/aha/call_samples`（可通过 `AHA_SAMPLES_DIR`、`AHA_SAVE_SAMPLES`、`AHA_MAX_SAMPLES_PER_TOOL` 等环境变量配置，默认每工具保留 10 条脱敏调用样本），支持 `aha samples list|inspect|test-format|clear` 与 MCP `aha_response_samples` 诊断全空字段、截断 URL 与未映射候选字段并离线验证新 `response_format` 后一键写回契约。
- **声明式响应格式化（`response_formatter.py`）**：同时支持契约中的 `response_projection`（自动将平行 `data[].*` 路径归并为对象列表）与 Agent 可热迭代的 `response_format`（`mode`、`items_path`、`filter`、`fields`、`strip_html_fields`、`max_items`、`max_field_chars`、`markdown_template`），单次调用支持 `auto`/`projected`/`markdown`/`raw` 及 `max_items` 覆盖（`0` 表示不截断）。
- **统一 `aha` CLI（`tools/aha` / `tools/aha_cli.py`）**：
  ```bash
  tools/aha status --json
  tools/aha auth-status --json
  tools/aha scope add com.coolapk.market --json
  tools/aha distill com.coolapk.market --install --sync-settled --json
  tools/aha probe-pagination coolapk_get_page_data_list --params '{"url":"/feed/hotList"}' --sample-pages 3 --apply --json
  tools/aha wake-headless com.coolapk.market --wait 6 --json
  tools/aha call coolapk_get_page_data_list --params '{"url":"/feed/hotList"}' --pages 5 --concurrency 5 --format markdown
  tools/aha samples inspect coolapk_get_page_data_list --json
  tools/aha fetch-media https://cdn.example.com/pic.jpg --out /tmp/pic.jpg --app com.coolapk.market
  tools/aha tools refine-format coolapk_get_home_feed --pagination-json '{"strategy":"cursor_sequential","page_param":"page","first_cursor_param":"firstItem","next_cursor_param":"lastItem","first_cursor_from":"first_item.id","next_cursor_from":"last_item.id"}' --transport-json '{"keep_alive":true,"max_concurrency":1,"request_delay_ms":0,"retry_on_429":true}'
  tools/aha stop-headless com.coolapk.market --json
  ```
- **AHA MCP — 标准 MCP Stdio 服务端（`tools/aha_mcp.py`）**：零第三方依赖，`SERVER_NAME = "aha-mcp"`，支持换行与 `Content-Length` 双帧，动态暴露 `aha_*` 控制元工具（`aha_status`、`aha_scope_manage`、`aha_captures_inspect`、`aha_distill_app`、`aha_import_capture`、`aha_contract_upsert`、`aha_sync_settled`、`aha_capture_mode`、`aha_capture_policy`、`aha_auth_status`、`aha_headless_control`、`aha_probe_pagination`、`aha_response_samples`、`aha_call_tool`）以及契约目录中所有已沉淀 App / 子应用工具（支持 `_process`、`_pages`、`_concurrency`、`_pagination_strategy`、`_mode`、`_keep_alive`、`_format`、`_max_items` 参数覆盖），可直接注册至 Eta / Claude / Codex：
  ```json
  {
    "mcpServers": {
      "aha": {
        "command": "python3",
        "args": ["/workspace/projects/aha-zygisk/tools/aha_mcp.py"]
      }
    }
  }
  ```

---

## 5. 开发者扩展指南：接入新网络栈（以 `HttpGroup` 为例）

如需新增一个非 OkHttp/MTOP 的网络框架（例如 `HttpGroup`），仅需实现两个独立类并注册，无需修改 Zygisk Native 层与采集核心：

1. **实现只读探测器 `HttpGroupNetworkProbe implements NetworkProbe`**：
   - 使用 `ObjectGraphScanner` 或宿主静态单例定位存活 `HttpGroup` 客户端；
   - 通过 `registry.register(HostClientRegistry.ClientType.HTTPGROUP, tag, client)` 弱引用登记；
   - 使用 `WeakIdentitySet<Object>` 记录已挂载实例，并通过 `ChainProxySupport` 包装回调/拦截点；
   - 热路径先调用 `pipeline.shouldSkipRequest(...)` / `shouldSkipResponse(...)`，非破坏读取正文后构造 `CaptureRecord` 提交 `pipeline.submit(record)`。
2. **实现反射执行器 `HttpGroupProtocolExecutor implements HostProtocolExecutor`**：
   - `supports(ClientType type)` 返回 `type == ClientType.HTTPGROUP`；
   - `execute(...)` 从 `HostClientRegistry` 按 `clientTag` 获取存活客户端，通过 `AppRuntimeContext` 反射构造请求并同步/异步等待回包，封装为 `ProtocolResponse` 返回。
3. **注册至容器**：
   - 探测器调用 `trafficProbePlugin.registerProbe(new HttpGroupNetworkProbe())`；
   - 执行器调用 `trafficProbePlugin.getProtocolExecutor().registerExecutor(new HttpGroupProtocolExecutor())`；
   - 在 `app/src/test/java/com/aha/zygisk/` 补充纯 Java 模拟栈的离线 JUnit 4 单测。
