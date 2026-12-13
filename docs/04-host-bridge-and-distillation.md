# 04. 宿主执行桥、离线蒸馏与 MCP 网关接入详尽规格

本文档以仓库 `bridge/` 源码与进程外工具 [tools/distill_ndjson.py](../tools/distill_ndjson.py) 为依据，详细说明弱引用客户端注册表、声明式协议执行底座、离线 NDJSON 契约蒸馏规则、进程外 MCP 统一网关协作边界以及新增协议栈扩展指南。

---

## 1. 弱引用客户端注册表（`HostClientRegistry`）

源码：[HostClientRegistry.java](../app/src/main/java/com/protohub/zygisk/bridge/HostClientRegistry.java)

`HostClientRegistry` 统一管理端侧探测器发现的宿主存活网络客户端，严格遵守以下约束：
- **枚举类型（`ClientType`）**：`OKHTTP`、`RETROFIT`、`MTOP`、`HTTPGROUP`、`CUSTOM`。
- **弱引用存储与防泄漏**：每个槽位保存 `tag` 与 `WeakReference<Object>`，绝不阻碍宿主 GC 回收短生命周期或重建后的网络客户端；所有读写接口（`register`、`getPrimary`、`getByTag`、`getAll`、`countAlive`、`totalAliveCount`）在加锁进入后均自动执行 `pruneClearedLocked` 清理已被回收的失效槽位。
- **身份去重**：`register(type, tag, client)` 通过 `slot.ref.get() == client` 按对象身份去重，默认空 tag 归一为 `"default"`。
- **按标签查询**：`getByTag(type, tag)` 在 `tag` 为空时自动回退 `getPrimary(type)` 返回首个存活客户端。

---

## 2. 宿主内声明式协议执行桥（`bridge/`）

### 2.1 请求与响应契约
- **`ProtocolRequest`**（[ProtocolRequest.java](../app/src/main/java/com/protohub/zygisk/bridge/ProtocolRequest.java)）：不可变声明式调用描述，同时覆盖 REST/HTTP 风格与 RPC 风格协议栈：
  - 路由字段：`preferredClient`（默认 `ClientType.OKHTTP`）、`clientTag`（可选，为空取主客户端）
  - HTTP 字段：`method`（默认 `"GET"`）、`url`、`headers`、`queryParams`、`contentType`（默认 `"application/json; charset=utf-8"`）、`body`
  - RPC 字段：`apiName`、`apiVersion`（默认 `"1.0"`）、`needEcode`（默认 `false`）、`needSession`（默认 `false`）
  - 控制字段：`timeoutMs`（默认 `15000`）
- **`ProtocolResponse`**（[ProtocolResponse.java](../app/src/main/java/com/protohub/zygisk/bridge/ProtocolResponse.java)）：统一结构化返回对象，包含 `success`、`statusCode`、`retCode`、`retMessage`、`headers`、`body`、`durationMs`、`error`、`executedBy`。
- **`HostProtocolExecutor` & `CompositeProtocolExecutor`**（[HostProtocolExecutor.java](../app/src/main/java/com/protohub/zygisk/bridge/HostProtocolExecutor.java)、[CompositeProtocolExecutor.java](../app/src/main/java/com/protohub/zygisk/bridge/CompositeProtocolExecutor.java)）：`CompositeProtocolExecutor` 默认内置 `OkHttpProtocolExecutor` 与 `MtopProtocolExecutor`，并通过 `registerExecutor(HostProtocolExecutor)` 支持动态扩展。

### 2.2 `OkHttpProtocolExecutor` 反射执行细节
源码：[OkHttpProtocolExecutor.java](../app/src/main/java/com/protohub/zygisk/bridge/OkHttpProtocolExecutor.java)

1. 按 `clientTag` 从 `HostClientRegistry` 获取存活的 `OkHttpClient`；基于客户端自身的 `ClassLoader` 与包前缀解析同包类或标准 `okhttp3.*`（`Request`、`Request$Builder`、`RequestBody`、`MediaType`），天然兼容阴影打包与测试替身。
2. 将 `queryParams` URL 编码后拼入 `url`，写入全部 `headers`（优先 `header(k, v)`，回退 `addHeader(k, v)`）。
3. **OkHttp 3 / 4 双兼容构建 `RequestBody`**：当存在正文或方法为 `POST`/`PUT`/`PATCH` 时，依次探测 `RequestBody.create(MediaType, String)`（OkHttp 3）、`RequestBody.create(String, MediaType)`（OkHttp 4）与 `RequestBody.create(String)`；`MediaType` 解析兼容 `parse(String)` 与 `get(String)`。
4. 通过 `client.newCall(okRequest).execute()` 同步执行并提取 `code`、`headers`、`body().string()`，`finally` 块中无条件静默关闭 `response.close()` 防止连接池泄漏。

### 2.3 `MtopProtocolExecutor` 反射执行细节
源码：[MtopProtocolExecutor.java](../app/src/main/java/com/protohub/zygisk/bridge/MtopProtocolExecutor.java)

1. 校验 `request.apiName` 非空并获取存活的 `Mtop` 实例。
2. 反射构造 `mtopsdk.mtop.domain.MtopRequest`（或同包测试类），依次注入 `setApiName`、`setVersion`、`setNeedEcode`、`setNeedSession`、`setData`。
3. 构建调用器优先尝试 `com.taobao.tao.remotebusiness.MtopBusiness.build(Mtop, MtopRequest[, ttid])`，回退 `mtop.build(MtopRequest[, ttid])`；若存在自定义请求头则调用 `builder.headers(Map)`。
4. 调用 `builder.syncRequest()` 同步获取 `MtopResponse`，提取 `responseCode`、`retCode`、`retMsg`、`headerFields`（自动展开单值 `List`）与正文（优先 `getBytedata()` UTF-8 解码，回退 `getDataJsonObject()`）；当 `retCode` 为 `SUCCESS` 或 2xx 且无错误码时判定 `success = true`。

---

## 3. 离线 NDJSON 协议蒸馏工具（`tools/distill_ndjson.py`）

源码：[tools/distill_ndjson.py](../tools/distill_ndjson.py)（仅使用 Python 3 标准库，无第三方依赖）

### 3.1 命令行用法

```bash
# 读取单个文件或目录（自动递归加载所有 *.jsonl，跳过损坏行并计数）
python3 tools/distill_ndjson.py /path/to/protohub_captures/

# 导出格式化 JSON 契约草案文件
python3 tools/distill_ndjson.py /path/to/protohub_captures/ -o /path/to/draft_contracts.json

# 输出紧凑单行 JSON（便于管道对接 AI 或网关）
python3 tools/distill_ndjson.py /path/to/protohub_captures/ --compact -o /path/to/draft.json
```

### 3.2 确定性归约与推断规则
- **分组与流量还原**：按 `(package_name, endpoint_key)` 聚合样本；通过 `sample_count + sum(duplicate_suppressed_count)` 估算端侧原始真实请求总量 `estimated_total_requests`。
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
  "schema_version": "protohub.contract.draft.v1",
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

## 4. 进程外 AI 蒸馏与 MCP 网关对接架构

宿主进程内不运行任何 MCP 服务端或大模型客户端，进程外组件按如下边界与本容器协同：

1. **流量拉取与确定性归约**：进程外守护/脚本定期扫描白名单应用的 `protohub_captures/*.jsonl`（优先读取已关闭的旧分片避免半行冲突），调用 `distill_ndjson.py` 生成紧凑结构化草案 `protohub.contract.draft.v1`。
2. **AI 自主语义精炼与漂移更新**：大模型仅消费紧凑草案和少量代表性对照样本（而非原始海量重复流量），自动补充中文工具说明、语义化工具名、响应裁剪路径与参数默认值；当端侧出现新的 `ACCEPT_VARIANT_RESERVE` 样本或执行返回结构变化时，自动触发对应端点的局部重蒸馏并热刷新契约。
3. **MCP / HTTP JSON-RPC 网关暴露与本地 IPC 调度**：进程外网关加载生效契约对外提供标准 MCP `tools/list` 与 `tools/call`；收到调用请求后，校验参数并组装 `ProtocolRequest`（JSON/Protobuf 经轻量本地 Unix Socket 或控制通道下发），由宿主内 `CompositeProtocolExecutor` 复用原生客户端执行并返回 `ProtocolResponse`，网关再按输出裁剪规则返回结构化结果给 AI。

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
   - 在 `app/src/test/java/com/protohub/zygisk/` 补充纯 Java 模拟栈的离线 JUnit 4 单测。
