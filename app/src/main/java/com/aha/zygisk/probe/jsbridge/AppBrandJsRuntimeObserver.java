package com.aha.zygisk.probe.jsbridge;

import android.util.SparseArray;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;

import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.RuntimeLogger;
import com.aha.zygisk.runtime.WeakIdentitySet;

import org.json.JSONObject;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Pure-Java zero-ART-hook observer for MiniApp V8 JS runtimes (such as WeChat 8.0.79
 * {@code com.tencent.mm.plugin.appbrand.jsruntime.n0}/{@code b}/{@code h} and its V8 sub-contexts
 * {@code jsruntime.p} held inside the sub-context manager {@code SparseArray}).
 *
 * <p>Attaches a strictly read-only {@link JavascriptInterface} bridge ({@value #JS_BRIDGE_NAME})
 * via standard {@code addJavascriptInterface(Object, String)} and installs a fail-open,
 * idempotent JS observer via {@code evaluateJavascript(String, ValueCallback)} across both the
 * main V8 runtime (for {@code NativeGlobal.RequestTask}) and all live V8 sub-contexts (for
 * {@code wx.request}) so plaintext requests going directly into native Cronet bindings
 * (e.g. {@code libweapp_core.so}) are captured before leaving the JS layer.
 */
public final class AppBrandJsRuntimeObserver {

    public static final String JS_BRIDGE_NAME = "__ahaNetBridge";
    public static final int MAX_REQUEST_BODY_CHARS = 64 * 1024;
    public static final int MAX_RESPONSE_BODY_CHARS = 128 * 1024;
    public static final int MAX_DIAG_LOGS = 16;

    private static final int MAX_ATTACH_LOGS = 16;
    private static final int MAX_EVAL_ATTEMPTS = 4;
    private static final long RE_EVAL_COOLDOWN_MS = 1_500L;
    private static final long FALLBACK_METHOD_COOLDOWN_MS = 1_500L;
    private static final long FULL_SUBCONTEXT_RESCAN_INTERVAL_MS = 5_000L;
    private static final long CROSS_LAYER_DEDUP_WINDOW_MS = 3_000L;
    private static final int MAX_RECENT_CROSS_LAYER_EXCHANGES = 64;
    private static final int MAX_CONTAINER_ELEMENTS = 64;
    private static final int MAX_DISCOVERED_CONTEXTS = 32;

    /**
     * Immutable live sub-app identity resolved from an AppBrand component.
     */
    public static final class SubAppInfo {
        public final String appId;
        public final String appName;

        public SubAppInfo(String appId, String appName) {
            this.appId = appId != null ? appId : "";
            this.appName = appName != null ? appName : "";
        }
    }

    /**
     * Resolves live sub-app identity for a component without forcing strong references to the
     * component instance inside closures.
     */
    @FunctionalInterface
    public interface IdentityResolver {
        SubAppInfo resolve(Object liveComponent);
    }

    // BEGIN_AHA_V8_OBSERVER_JS
    private static final String OBSERVER_SCRIPT =
            "(function(root) {\n"
            + "  'use strict';\n"
            + "  try {\n"
            + "    var g = (typeof globalThis !== 'undefined' && globalThis) || root;\n"
            + "    if (!g) return 'no-global';\n"
            + "    var bridge = null;\n"
            + "    try {\n"
            + "      bridge = g.__ahaNetBridge || (typeof __ahaNetBridge !== 'undefined' ? __ahaNetBridge : null);\n"
            + "    } catch (_) {}\n"
            + "    if (!bridge || typeof bridge.onExchange !== 'function') {\n"
            + "      return 'no-bridge';\n"
            + "    }\n"
            + "    if (g.__ahaNetHooked) {\n"
            + "      return 'already';\n"
            + "    }\n"
            + "\n"
            + "    var MAX_REQ_CHARS = 65536;\n"
            + "    var MAX_RESP_CHARS = 131072;\n"
            + "    var MAX_CHUNK_RAW_BYTES = Math.floor((MAX_RESP_CHARS - 7) / 4) * 3;\n"
            + "    var MAX_HEADERS = 128;\n"
            + "    var B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';\n"
            + "    var RETRY_DELAYS_MS = [200, 600, 1500];\n"
            + "    var DEDUP_WINDOW_MS = 3000;\n"
            + "    var activeLayerACount = {};\n"
            + "    var recentLayerAEmits = [];\n"
            + "    var nativeTaskStates = (typeof WeakMap === 'function') ? new WeakMap() : null;\n"
            + "    var NATIVE_ARG_CB_NAMES = [\n"
            + "      'onResponseStarted', 'onChunkedDataReceived', 'onSucceeded', 'onFailed',\n"
            + "      'onRedirectReceived', 'onHeadersReceived', 'onCompleted', 'success', 'fail'\n"
            + "    ];\n"
            + "    var NATIVE_INST_CB_NAMES = [\n"
            + "      'onResponseStarted', 'onChunkedDataReceived', 'onDataReceived', 'onSucceeded', 'onFailed', 'onRedirectReceived'\n"
            + "    ];\n"
            + "\n"
            + "    function safeDiag(msg) {\n"
            + "      try {\n"
            + "        if (bridge && typeof bridge.onDiag === 'function') {\n"
            + "          bridge.onDiag(String(msg));\n"
            + "        }\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "\n"
            + "    function getWx() {\n"
            + "      try {\n"
            + "        if (g.wx) return g.wx;\n"
            + "        if (typeof wx !== 'undefined') return wx;\n"
            + "      } catch (_) {}\n"
            + "      return null;\n"
            + "    }\n"
            + "\n"
            + "    function getNativeGlobal() {\n"
            + "      try {\n"
            + "        if (g.NativeGlobal) return g.NativeGlobal;\n"
            + "        if (typeof NativeGlobal !== 'undefined') return NativeGlobal;\n"
            + "      } catch (_) {}\n"
            + "      return null;\n"
            + "    }\n"
            + "\n"
            + "    function hasDomDocument() {\n"
            + "      try {\n"
            + "        return typeof document !== 'undefined' && document !== null;\n"
            + "      } catch (_) {\n"
            + "        return false;\n"
            + "      }\n"
            + "    }\n"
            + "\n"
            + "    function isHttpUrl(val) {\n"
            + "      return typeof val === 'string' && /^https?:\\/\\//i.test(val.trim());\n"
            + "    }\n"
            + "\n"
            + "    function bytesToBase64(bytes, byteLimit) {\n"
            + "      var len = bytes.length < byteLimit ? bytes.length : byteLimit;\n"
            + "      var parts = [];\n"
            + "      var i = 0;\n"
            + "      while (i < len) {\n"
            + "        var b0 = bytes[i++];\n"
            + "        var has1 = i < len;\n"
            + "        var b1 = has1 ? bytes[i++] : 0;\n"
            + "        var has2 = i < len;\n"
            + "        var b2 = has2 ? bytes[i++] : 0;\n"
            + "        var t = (b0 << 16) | (b1 << 8) | b2;\n"
            + "        parts.push(\n"
            + "          B64[(t >> 18) & 63]\n"
            + "          + B64[(t >> 12) & 63]\n"
            + "          + (has1 ? B64[(t >> 6) & 63] : '=')\n"
            + "          + (has2 ? B64[t & 63] : '=')\n"
            + "        );\n"
            + "      }\n"
            + "      return parts.join('');\n"
            + "    }\n"
            + "\n"
            + "    function extractBinaryView(data) {\n"
            + "      if (!data || typeof data !== 'object') return null;\n"
            + "      try {\n"
            + "        if (typeof ArrayBuffer !== 'undefined') {\n"
            + "          if (data instanceof ArrayBuffer) {\n"
            + "            return new Uint8Array(data);\n"
            + "          }\n"
            + "          if (typeof ArrayBuffer.isView === 'function' && ArrayBuffer.isView(data)) {\n"
            + "            return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);\n"
            + "          }\n"
            + "        }\n"
            + "        var tag = Object.prototype.toString.call(data);\n"
            + "        if (tag === '[object ArrayBuffer]') {\n"
            + "          return new Uint8Array(data);\n"
            + "        }\n"
            + "        if (data.buffer && typeof data.byteLength === 'number' && typeof data.byteOffset === 'number'\n"
            + "            && Object.prototype.toString.call(data.buffer) === '[object ArrayBuffer]') {\n"
            + "          return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);\n"
            + "        }\n"
            + "      } catch (_) {}\n"
            + "      return null;\n"
            + "    }\n"
            + "\n"
            + "    function serializeBody(data, maxChars) {\n"
            + "      if (data === null || data === undefined) {\n"
            + "        return { text: '', truncated: false };\n"
            + "      }\n"
            + "      try {\n"
            + "        var bin = extractBinaryView(data);\n"
            + "        if (bin !== null) {\n"
            + "          var maxRaw = Math.floor((maxChars - 7) / 4) * 3;\n"
            + "          if (maxRaw < 0) maxRaw = 0;\n"
            + "          var bTrunc = bin.length > maxRaw;\n"
            + "          return { text: 'base64:' + bytesToBase64(bin, maxRaw), truncated: bTrunc };\n"
            + "        }\n"
            + "        var str;\n"
            + "        if (typeof data === 'string') {\n"
            + "          str = data;\n"
            + "        } else if (typeof data === 'object') {\n"
            + "          try {\n"
            + "            str = JSON.stringify(data);\n"
            + "            if (str === undefined) str = '';\n"
            + "          } catch (_) {\n"
            + "            str = String(data);\n"
            + "          }\n"
            + "        } else {\n"
            + "          str = String(data);\n"
            + "        }\n"
            + "        if (str.length > maxChars) {\n"
            + "          return { text: str.slice(0, maxChars), truncated: true };\n"
            + "        }\n"
            + "        return { text: str, truncated: false };\n"
            + "      } catch (_) {\n"
            + "        return { text: '', truncated: false };\n"
            + "      }\n"
            + "    }\n"
            + "\n"
            + "    function coerceHeaders(raw) {\n"
            + "      var out = {};\n"
            + "      if (!raw || typeof raw !== 'object') return out;\n"
            + "      try {\n"
            + "        var keys = Object.keys(raw);\n"
            + "        var limit = keys.length < MAX_HEADERS ? keys.length : MAX_HEADERS;\n"
            + "        for (var i = 0; i < limit; i++) {\n"
            + "          var k = keys[i];\n"
            + "          if (!k) continue;\n"
            + "          var v = raw[k];\n"
            + "          if (v === null || v === undefined) continue;\n"
            + "          if (Array.isArray(v)) {\n"
            + "            out[String(k)] = v.join(', ');\n"
            + "          } else if (typeof v === 'object') {\n"
            + "            try { out[String(k)] = JSON.stringify(v); } catch (_) { out[String(k)] = String(v); }\n"
            + "          } else {\n"
            + "            out[String(k)] = String(v);\n"
            + "          }\n"
            + "        }\n"
            + "      } catch (_) {}\n"
            + "      return out;\n"
            + "    }\n"
            + "\n"
            + "    function mergeHeaders(dest, src) {\n"
            + "      if (!dest || !src || typeof src !== 'object') return;\n"
            + "      try {\n"
            + "        var keys = Object.keys(src);\n"
            + "        var curCount = Object.keys(dest).length;\n"
            + "        for (var i = 0; i < keys.length; i++) {\n"
            + "          var k = keys[i];\n"
            + "          if (!(k in dest) && curCount >= MAX_HEADERS) break;\n"
            + "          if (!(k in dest)) curCount++;\n"
            + "          dest[k] = src[k];\n"
            + "        }\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "\n"
            + "    function extractErrorText(err) {\n"
            + "      if (err === null || err === undefined) return 'request:fail';\n"
            + "      try {\n"
            + "        if (typeof err === 'string') return err || 'request:fail';\n"
            + "        if (typeof err === 'object') {\n"
            + "          if (typeof err.errMsg === 'string' && err.errMsg) return err.errMsg;\n"
            + "          if (typeof err.message === 'string' && err.message) {\n"
            + "            return (err.name && err.name !== 'Error' ? err.name + ': ' : '') + err.message;\n"
            + "          }\n"
            + "          if (typeof err.errno === 'number') {\n"
            + "            return 'request:fail errno=' + err.errno;\n"
            + "          }\n"
            + "          try {\n"
            + "            var s = JSON.stringify(err);\n"
            + "            if (s && s !== '{}') return s.slice(0, 512);\n"
            + "          } catch (_) {}\n"
            + "        }\n"
            + "        return String(err).slice(0, 512) || 'request:fail';\n"
            + "      } catch (_) {\n"
            + "        return 'request:fail';\n"
            + "      }\n"
            + "    }\n"
            + "\n"
            + "    function isFailureErrMsg(msg) {\n"
            + "      if (typeof msg !== 'string' || !msg) return false;\n"
            + "      var lower = msg.trim().toLowerCase();\n"
            + "      if (!lower || lower === 'ok' || lower.slice(-3) === ':ok') return false;\n"
            + "      return lower.indexOf('fail') >= 0\n"
            + "        || lower.indexOf('error') >= 0\n"
            + "        || lower.indexOf('cancel') >= 0\n"
            + "        || lower.indexOf('abort') >= 0;\n"
            + "    }\n"
            + "\n"
            + "    function dedupKey(method, url) {\n"
            + "      return method + ' ' + url;\n"
            + "    }\n"
            + "\n"
            + "    function markLayerAStart(key) {\n"
            + "      if (!key) return;\n"
            + "      activeLayerACount[key] = (activeLayerACount[key] || 0) + 1;\n"
            + "    }\n"
            + "\n"
            + "    function markLayerAEnd(key, recordRecent) {\n"
            + "      if (!key) return;\n"
            + "      var cur = activeLayerACount[key] || 0;\n"
            + "      if (cur <= 1) {\n"
            + "        delete activeLayerACount[key];\n"
            + "      } else {\n"
            + "        activeLayerACount[key] = cur - 1;\n"
            + "      }\n"
            + "      if (recordRecent) {\n"
            + "        var now = Date.now();\n"
            + "        recentLayerAEmits.push({ key: key, ts: now });\n"
            + "        if (recentLayerAEmits.length > 32) {\n"
            + "          recentLayerAEmits.splice(0, recentLayerAEmits.length - 32);\n"
            + "        }\n"
            + "      }\n"
            + "    }\n"
            + "\n"
            + "    function isCoveredByLayerA(key) {\n"
            + "      if (!key) return false;\n"
            + "      if ((activeLayerACount[key] || 0) > 0) return true;\n"
            + "      var now = Date.now();\n"
            + "      for (var i = recentLayerAEmits.length - 1; i >= 0; i--) {\n"
            + "        var item = recentLayerAEmits[i];\n"
            + "        if ((now - item.ts) > DEDUP_WINDOW_MS) {\n"
            + "          recentLayerAEmits.splice(0, i + 1);\n"
            + "          break;\n"
            + "        }\n"
            + "        if (item.key === key) return true;\n"
            + "      }\n"
            + "      return false;\n"
            + "    }\n"
            + "\n"
            + "    function emitExchange(meta, res, failed, errObj, preSerializedResp) {\n"
            + "      try {\n"
            + "        if (!meta || !meta.url) return;\n"
            + "        if (meta.isLayerB && isCoveredByLayerA(meta.dedupKey)) return;\n"
            + "        var durationMs = Date.now() - meta.startMs;\n"
            + "        if (durationMs < 0) durationMs = 0;\n"
            + "        var statusCode = 0;\n"
            + "        var respHeaders = {};\n"
            + "        var respBody = preSerializedResp || { text: '', truncated: false };\n"
            + "        var errMsg = '';\n"
            + "        var errText = '';\n"
            + "        if (res && typeof res === 'object') {\n"
            + "          if (typeof res.statusCode === 'number') statusCode = res.statusCode;\n"
            + "          respHeaders = coerceHeaders(res.header || res.headers);\n"
            + "          if (!preSerializedResp) {\n"
            + "            respBody = serializeBody(res.data, MAX_RESP_CHARS);\n"
            + "          }\n"
            + "          if (typeof res.errMsg === 'string') errMsg = res.errMsg;\n"
            + "        }\n"
            + "        if (statusCode === 0 && errObj && typeof errObj === 'object' && typeof errObj.statusCode === 'number') {\n"
            + "          statusCode = errObj.statusCode;\n"
            + "        }\n"
            + "        if (failed) {\n"
            + "          errText = extractErrorText(errObj !== undefined ? errObj : res);\n"
            + "        } else if (isFailureErrMsg(errMsg)) {\n"
            + "          failed = true;\n"
            + "          errText = errMsg;\n"
            + "        }\n"
            + "        if (!failed && statusCode === 0) {\n"
            + "          statusCode = 200;\n"
            + "        }\n"
            + "        var payload = {\n"
            + "          source: meta.source,\n"
            + "          url: meta.url,\n"
            + "          method: meta.method,\n"
            + "          requestHeaders: meta.requestHeaders,\n"
            + "          requestBody: meta.requestBody,\n"
            + "          requestTruncated: meta.requestTruncated,\n"
            + "          dataType: meta.dataType,\n"
            + "          responseType: meta.responseType,\n"
            + "          statusCode: statusCode,\n"
            + "          responseHeaders: respHeaders,\n"
            + "          responseBody: respBody.text,\n"
            + "          responseTruncated: respBody.truncated,\n"
            + "          durationMs: durationMs,\n"
            + "          failed: !!failed,\n"
            + "          error: errText,\n"
            + "          errMsg: errMsg,\n"
            + "          timestampMs: meta.startMs\n"
            + "        };\n"
            + "        bridge.onExchange(JSON.stringify(payload));\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "\n"
            + "    function buildRequestMeta(options, source, isLayerB) {\n"
            + "      var url = typeof options.url === 'string' ? options.url : '';\n"
            + "      var method = (typeof options.method === 'string' && options.method)\n"
            + "        ? options.method.toUpperCase() : 'GET';\n"
            + "      var reqBody = serializeBody(options.data, MAX_REQ_CHARS);\n"
            + "      return {\n"
            + "        source: source,\n"
            + "        isLayerB: !!isLayerB,\n"
            + "        startMs: Date.now(),\n"
            + "        url: url,\n"
            + "        method: method,\n"
            + "        dedupKey: dedupKey(method, url),\n"
            + "        requestHeaders: coerceHeaders(options.header || options.headers),\n"
            + "        requestBody: reqBody.text,\n"
            + "        requestTruncated: reqBody.truncated,\n"
            + "        dataType: typeof options.dataType === 'string' ? options.dataType : '',\n"
            + "        responseType: typeof options.responseType === 'string' ? options.responseType : ''\n"
            + "      };\n"
            + "    }\n"
            + "\n"
            + "    function createWrappedRequest(origFn, source, isLayerB) {\n"
            + "      var wrapped = function() {\n"
            + "        var options = arguments.length > 0 ? arguments[0] : null;\n"
            + "        if (!options || typeof options !== 'object' || typeof options.url !== 'string') {\n"
            + "          return origFn.apply(this, arguments);\n"
            + "        }\n"
            + "        var meta = null;\n"
            + "        var hasCallbacks = false;\n"
            + "        try {\n"
            + "          meta = buildRequestMeta(options, source, isLayerB);\n"
            + "          hasCallbacks = typeof options.success === 'function'\n"
            + "            || typeof options.fail === 'function'\n"
            + "            || typeof options.complete === 'function';\n"
            + "        } catch (_) {\n"
            + "          return origFn.apply(this, arguments);\n"
            + "        }\n"
            + "        if (!isLayerB) {\n"
            + "          markLayerAStart(meta.dedupKey);\n"
            + "        }\n"
            + "        var reported = false;\n"
            + "        var finalize = function(res, failed, errObj) {\n"
            + "          if (reported) return;\n"
            + "          reported = true;\n"
            + "          try {\n"
            + "            emitExchange(meta, res, failed, errObj);\n"
            + "          } catch (_) {}\n"
            + "          if (!isLayerB) {\n"
            + "            try { markLayerAEnd(meta.dedupKey, true); } catch (_) {}\n"
            + "          }\n"
            + "        };\n"
            + "\n"
            + "        if (hasCallbacks) {\n"
            + "          var wrappedOpts = {};\n"
            + "          try {\n"
            + "            var optKeys = Object.keys(options);\n"
            + "            for (var i = 0; i < optKeys.length; i++) {\n"
            + "              var k = optKeys[i];\n"
            + "              wrappedOpts[k] = options[k];\n"
            + "            }\n"
            + "          } catch (_) {\n"
            + "            if (!isLayerB) markLayerAEnd(meta.dedupKey, false);\n"
            + "            return origFn.apply(this, arguments);\n"
            + "          }\n"
            + "          var origSuccess = typeof options.success === 'function' ? options.success : null;\n"
            + "          var origFail = typeof options.fail === 'function' ? options.fail : null;\n"
            + "          var origComplete = typeof options.complete === 'function' ? options.complete : null;\n"
            + "          wrappedOpts.success = function(res) {\n"
            + "            finalize(res, false, undefined);\n"
            + "            if (origSuccess) return origSuccess.apply(this, arguments);\n"
            + "          };\n"
            + "          wrappedOpts.fail = function(err) {\n"
            + "            finalize(err, true, err);\n"
            + "            if (origFail) return origFail.apply(this, arguments);\n"
            + "          };\n"
            + "          if (origComplete) {\n"
            + "            wrappedOpts.complete = function(res) {\n"
            + "              if (!reported) {\n"
            + "                var failed = !!(res && typeof res === 'object' && isFailureErrMsg(res.errMsg));\n"
            + "                finalize(res, failed, failed ? res : undefined);\n"
            + "              }\n"
            + "              return origComplete.apply(this, arguments);\n"
            + "            };\n"
            + "          }\n"
            + "          var callArgs = Array.prototype.slice.call(arguments);\n"
            + "          callArgs[0] = wrappedOpts;\n"
            + "          try {\n"
            + "            return origFn.apply(this, callArgs);\n"
            + "          } catch (syncErr) {\n"
            + "            if (!isLayerB && !reported) markLayerAEnd(meta.dedupKey, false);\n"
            + "            throw syncErr;\n"
            + "          }\n"
            + "        }\n"
            + "\n"
            + "        var ret;\n"
            + "        try {\n"
            + "          ret = origFn.apply(this, arguments);\n"
            + "        } catch (syncErr2) {\n"
            + "          if (!isLayerB && !reported) markLayerAEnd(meta.dedupKey, false);\n"
            + "          throw syncErr2;\n"
            + "        }\n"
            + "        if (ret && typeof ret.then === 'function') {\n"
            + "          try {\n"
            + "            ret.then(\n"
            + "              function(res) { finalize(res, false, undefined); },\n"
            + "              function(err) { finalize(err, true, err); }\n"
            + "            );\n"
            + "          } catch (_) {\n"
            + "            if (!isLayerB && !reported) markLayerAEnd(meta.dedupKey, false);\n"
            + "          }\n"
            + "        } else {\n"
            + "          if (!isLayerB && !reported) markLayerAEnd(meta.dedupKey, false);\n"
            + "        }\n"
            + "        return ret;\n"
            + "      };\n"
            + "      try { wrapped.__ahaWrapped = true; } catch (_) {}\n"
            + "      return wrapped;\n"
            + "    }\n"
            + "\n"
            + "    function installPropertyWrapper(targetObj, propName, source, isLayerB) {\n"
            + "      if (!targetObj || (typeof targetObj !== 'object' && typeof targetObj !== 'function')) {\n"
            + "        return false;\n"
            + "      }\n"
            + "      var orig;\n"
            + "      try { orig = targetObj[propName]; } catch (_) { return false; }\n"
            + "      if (typeof orig !== 'function') return false;\n"
            + "      if (orig.__ahaWrapped) return true;\n"
            + "      var desc = null;\n"
            + "      try { desc = Object.getOwnPropertyDescriptor(targetObj, propName); } catch (_) {}\n"
            + "      var wrapped = createWrappedRequest(orig, source, isLayerB);\n"
            + "      try {\n"
            + "        if (!desc) {\n"
            + "          targetObj[propName] = wrapped;\n"
            + "          return targetObj[propName] === wrapped;\n"
            + "        }\n"
            + "        if (desc.writable) {\n"
            + "          targetObj[propName] = wrapped;\n"
            + "          if (targetObj[propName] === wrapped) return true;\n"
            + "        }\n"
            + "        if (desc.configurable) {\n"
            + "          var nextWritable = ('writable' in desc) ? !!desc.writable : true;\n"
            + "          Object.defineProperty(targetObj, propName, {\n"
            + "            value: wrapped,\n"
            + "            writable: nextWritable,\n"
            + "            enumerable: desc.enumerable !== undefined ? !!desc.enumerable : true,\n"
            + "            configurable: true\n"
            + "          });\n"
            + "          return targetObj[propName] === wrapped;\n"
            + "        }\n"
            + "      } catch (_) {}\n"
            + "      return false;\n"
            + "    }\n"
            + "\n"
            + "    function isPlainNonConstructorFunction(fn) {\n"
            + "      if (typeof fn !== 'function') return false;\n"
            + "      try {\n"
            + "        var proto = fn.prototype;\n"
            + "        if (proto && typeof proto === 'object') {\n"
            + "          var names = Object.getOwnPropertyNames(proto);\n"
            + "          for (var i = 0; i < names.length; i++) {\n"
            + "            if (names[i] !== 'constructor') return false;\n"
            + "          }\n"
            + "        }\n"
            + "        return true;\n"
            + "      } catch (_) {\n"
            + "        return false;\n"
            + "      }\n"
            + "    }\n"
            + "\n"
            + "    function createNativeTaskState() {\n"
            + "      return {\n"
            + "        startMs: Date.now(),\n"
            + "        source: 'native.RequestTask',\n"
            + "        url: '',\n"
            + "        method: 'GET',\n"
            + "        methodExplicit: false,\n"
            + "        requestHeaders: {},\n"
            + "        requestBody: '',\n"
            + "        requestTruncated: false,\n"
            + "        dataType: '',\n"
            + "        responseType: '',\n"
            + "        statusCode: 0,\n"
            + "        responseHeaders: {},\n"
            + "        chunkParts: [],\n"
            + "        chunkBinary: false,\n"
            + "        chunkUnits: 0,\n"
            + "        chunkTruncated: false,\n"
            + "        reported: false\n"
            + "      };\n"
            + "    }\n"
            + "\n"
            + "    function absorbRequestOptions(state, obj) {\n"
            + "      if (!state || !obj || typeof obj !== 'object') return;\n"
            + "      try {\n"
            + "        if (typeof obj.url === 'string' && obj.url) {\n"
            + "          state.url = obj.url;\n"
            + "        }\n"
            + "        if (typeof obj.method === 'string' && obj.method) {\n"
            + "          state.method = obj.method.toUpperCase();\n"
            + "          state.methodExplicit = true;\n"
            + "        }\n"
            + "        var hdrSource = obj.header !== undefined ? obj.header : obj.headers;\n"
            + "        if (hdrSource && typeof hdrSource === 'object') {\n"
            + "          mergeHeaders(state.requestHeaders, coerceHeaders(hdrSource));\n"
            + "        }\n"
            + "        var rawData = obj.data !== undefined ? obj.data : obj.body;\n"
            + "        if (rawData !== undefined && rawData !== null) {\n"
            + "          var ser = serializeBody(rawData, MAX_REQ_CHARS);\n"
            + "          state.requestBody = ser.text;\n"
            + "          state.requestTruncated = ser.truncated;\n"
            + "        }\n"
            + "        if (typeof obj.dataType === 'string' && obj.dataType) {\n"
            + "          state.dataType = obj.dataType;\n"
            + "        }\n"
            + "        if (typeof obj.responseType === 'string' && obj.responseType) {\n"
            + "          state.responseType = obj.responseType;\n"
            + "        }\n"
            + "        if (!state.url && obj.options && typeof obj.options === 'object' && obj.options !== obj) {\n"
            + "          absorbRequestOptions(state, obj.options);\n"
            + "        }\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "\n"
            + "    function appendNativeChunk(state, chunk) {\n"
            + "      if (!state || chunk === null || chunk === undefined) return;\n"
            + "      try {\n"
            + "        var raw = chunk;\n"
            + "        if (raw && typeof raw === 'object' && extractBinaryView(raw) === null) {\n"
            + "          if (raw.data !== undefined) raw = raw.data;\n"
            + "          else if (raw.chunk !== undefined) raw = raw.chunk;\n"
            + "        }\n"
            + "        var bin = extractBinaryView(raw);\n"
            + "        if (bin !== null) {\n"
            + "          if (!state.chunkBinary && state.chunkParts.length === 0) {\n"
            + "            state.chunkBinary = true;\n"
            + "          }\n"
            + "          if (!state.chunkBinary) return;\n"
            + "          var remBytes = MAX_CHUNK_RAW_BYTES - state.chunkUnits;\n"
            + "          if (remBytes <= 0) {\n"
            + "            if (bin.length > 0) state.chunkTruncated = true;\n"
            + "            return;\n"
            + "          }\n"
            + "          var take = bin.length <= remBytes ? bin.length : remBytes;\n"
            + "          if (bin.length > remBytes) state.chunkTruncated = true;\n"
            + "          if (take > 0) {\n"
            + "            var copy = new Uint8Array(take);\n"
            + "            copy.set(bin.subarray(0, take));\n"
            + "            state.chunkParts.push(copy);\n"
            + "            state.chunkUnits += take;\n"
            + "          }\n"
            + "          return;\n"
            + "        }\n"
            + "        if (typeof raw === 'string' && raw.length > 0 && !state.chunkBinary) {\n"
            + "          var remChars = MAX_RESP_CHARS - state.chunkUnits;\n"
            + "          if (remChars <= 0) {\n"
            + "            state.chunkTruncated = true;\n"
            + "            return;\n"
            + "          }\n"
            + "          if (raw.length > remChars) {\n"
            + "            state.chunkParts.push(raw.slice(0, remChars));\n"
            + "            state.chunkUnits += remChars;\n"
            + "            state.chunkTruncated = true;\n"
            + "          } else {\n"
            + "            state.chunkParts.push(raw);\n"
            + "            state.chunkUnits += raw.length;\n"
            + "          }\n"
            + "        }\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "\n"
            + "    function assembleNativeChunks(state) {\n"
            + "      if (!state || !state.chunkParts || state.chunkParts.length === 0) return null;\n"
            + "      try {\n"
            + "        if (state.chunkBinary) {\n"
            + "          var total = state.chunkUnits < MAX_CHUNK_RAW_BYTES ? state.chunkUnits : MAX_CHUNK_RAW_BYTES;\n"
            + "          var merged = new Uint8Array(total);\n"
            + "          var off = 0;\n"
            + "          for (var i = 0; i < state.chunkParts.length && off < total; i++) {\n"
            + "            var part = state.chunkParts[i];\n"
            + "            var n = (off + part.length) <= total ? part.length : (total - off);\n"
            + "            merged.set(part.subarray(0, n), off);\n"
            + "            off += n;\n"
            + "          }\n"
            + "          return { text: 'base64:' + bytesToBase64(merged, total), truncated: state.chunkTruncated };\n"
            + "        }\n"
            + "        var joined = state.chunkParts.join('');\n"
            + "        var trunc = state.chunkTruncated;\n"
            + "        if (joined.length > MAX_RESP_CHARS) {\n"
            + "          joined = joined.slice(0, MAX_RESP_CHARS);\n"
            + "          trunc = true;\n"
            + "        }\n"
            + "        return { text: joined, truncated: trunc };\n"
            + "      } catch (_) {\n"
            + "        return null;\n"
            + "      }\n"
            + "    }\n"
            + "\n"
            + "    function finalizeNativeTask(state, instHolder, cbArgs, failed) {\n"
            + "      if (!state || state.reported) return;\n"
            + "      state.reported = true;\n"
            + "      try {\n"
            + "        if (!state.url && instHolder && instHolder.inst) {\n"
            + "          absorbRequestOptions(state, instHolder.inst);\n"
            + "        }\n"
            + "        if (!state.url) return;\n"
            + "        var statusCode = state.statusCode || 0;\n"
            + "        var respHeaders = {};\n"
            + "        mergeHeaders(respHeaders, state.responseHeaders);\n"
            + "        var respData = undefined;\n"
            + "        var errMsg = '';\n"
            + "        var errObj = undefined;\n"
            + "        var arg0 = (cbArgs && cbArgs.length > 0) ? cbArgs[0] : undefined;\n"
            + "        if (arg0 && typeof arg0 === 'object' && extractBinaryView(arg0) === null) {\n"
            + "          if (typeof arg0.statusCode === 'number' && arg0.statusCode > 0) {\n"
            + "            statusCode = arg0.statusCode;\n"
            + "          }\n"
            + "          mergeHeaders(respHeaders, coerceHeaders(arg0.header || arg0.headers));\n"
            + "          if (arg0.data !== undefined) respData = arg0.data;\n"
            + "          else if (arg0.body !== undefined) respData = arg0.body;\n"
            + "          if (typeof arg0.errMsg === 'string') errMsg = arg0.errMsg;\n"
            + "          if (failed) errObj = arg0;\n"
            + "        } else if (typeof arg0 === 'number') {\n"
            + "          if (!failed && arg0 >= 100 && arg0 <= 599) {\n"
            + "            statusCode = arg0;\n"
            + "            if (cbArgs.length > 1 && cbArgs[1] && typeof cbArgs[1] === 'object' && extractBinaryView(cbArgs[1]) === null) {\n"
            + "              mergeHeaders(respHeaders, coerceHeaders(cbArgs[1]));\n"
            + "              if (cbArgs.length > 2) respData = cbArgs[2];\n"
            + "            } else if (cbArgs.length > 1) {\n"
            + "              respData = cbArgs[1];\n"
            + "            }\n"
            + "          } else if (failed) {\n"
            + "            var msgArg = (cbArgs.length > 1 && typeof cbArgs[1] === 'string') ? cbArgs[1] : '';\n"
            + "            errObj = { errno: arg0, errMsg: msgArg || ('request:fail errno=' + arg0) };\n"
            + "          }\n"
            + "        } else if (arg0 !== undefined && arg0 !== null) {\n"
            + "          if (failed) errObj = arg0;\n"
            + "          else respData = arg0;\n"
            + "        }\n"
            + "        var preSerialized = null;\n"
            + "        var hasDirectData = respData !== undefined && respData !== null && respData !== '';\n"
            + "        if (hasDirectData) {\n"
            + "          var directBin = extractBinaryView(respData);\n"
            + "          if (directBin !== null && directBin.length === 0) hasDirectData = false;\n"
            + "        }\n"
            + "        if (!failed && !hasDirectData && state.chunkParts.length > 0) {\n"
            + "          preSerialized = assembleNativeChunks(state);\n"
            + "        }\n"
            + "        var method = state.method || 'GET';\n"
            + "        var meta = {\n"
            + "          source: state.source,\n"
            + "          isLayerB: true,\n"
            + "          startMs: state.startMs,\n"
            + "          url: state.url,\n"
            + "          method: method,\n"
            + "          dedupKey: dedupKey(method, state.url),\n"
            + "          requestHeaders: state.requestHeaders,\n"
            + "          requestBody: state.requestBody,\n"
            + "          requestTruncated: state.requestTruncated,\n"
            + "          dataType: state.dataType,\n"
            + "          responseType: state.responseType\n"
            + "        };\n"
            + "        var synthRes = {\n"
            + "          statusCode: statusCode,\n"
            + "          header: respHeaders,\n"
            + "          data: preSerialized ? '' : respData,\n"
            + "          errMsg: errMsg\n"
            + "        };\n"
            + "        emitExchange(meta, synthRes, failed, errObj, preSerialized);\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "\n"
            + "    function wrapNativeCallback(cbName, origFn, state, instHolder) {\n"
            + "      if (typeof origFn !== 'function') return origFn;\n"
            + "      if (origFn.__ahaNativeCbWrapped) return origFn;\n"
            + "      var wrapped;\n"
            + "      if (cbName === 'onResponseStarted' || cbName === 'onHeadersReceived') {\n"
            + "        wrapped = function() {\n"
            + "          try {\n"
            + "            var info = arguments.length > 0 ? arguments[0] : null;\n"
            + "            if (info && typeof info === 'object') {\n"
            + "              if (typeof info.statusCode === 'number' && info.statusCode > 0) {\n"
            + "                state.statusCode = info.statusCode;\n"
            + "              }\n"
            + "              mergeHeaders(state.responseHeaders, coerceHeaders(info.header || info.headers));\n"
            + "            } else if (typeof info === 'number' && info >= 100 && info <= 599) {\n"
            + "              state.statusCode = info;\n"
            + "              if (arguments.length > 1 && arguments[1] && typeof arguments[1] === 'object') {\n"
            + "                mergeHeaders(state.responseHeaders, coerceHeaders(arguments[1]));\n"
            + "              }\n"
            + "            }\n"
            + "          } catch (_) {}\n"
            + "          return origFn.apply(this, arguments);\n"
            + "        };\n"
            + "      } else if (cbName === 'onChunkedDataReceived' || cbName === 'onDataReceived') {\n"
            + "        wrapped = function() {\n"
            + "          try {\n"
            + "            if (arguments.length > 0) appendNativeChunk(state, arguments[0]);\n"
            + "          } catch (_) {}\n"
            + "          return origFn.apply(this, arguments);\n"
            + "        };\n"
            + "      } else if (cbName === 'onSucceeded' || cbName === 'success' || cbName === 'onCompleted') {\n"
            + "        wrapped = function() {\n"
            + "          try {\n"
            + "            finalizeNativeTask(state, instHolder, arguments, false);\n"
            + "          } catch (_) {}\n"
            + "          return origFn.apply(this, arguments);\n"
            + "        };\n"
            + "      } else if (cbName === 'onFailed' || cbName === 'fail') {\n"
            + "        wrapped = function() {\n"
            + "          try {\n"
            + "            finalizeNativeTask(state, instHolder, arguments, true);\n"
            + "          } catch (_) {}\n"
            + "          return origFn.apply(this, arguments);\n"
            + "        };\n"
            + "      } else {\n"
            + "        wrapped = function() {\n"
            + "          return origFn.apply(this, arguments);\n"
            + "        };\n"
            + "      }\n"
            + "      try { wrapped.__ahaNativeCbWrapped = true; } catch (_) {}\n"
            + "      return wrapped;\n"
            + "    }\n"
            + "\n"
            + "    function wrapPositionalNativeCallback(origFn, state, instHolder) {\n"
            + "      if (typeof origFn !== 'function' || origFn.__ahaNativeCbWrapped) return origFn;\n"
            + "      var wrapped = function() {\n"
            + "        try {\n"
            + "          var a0 = arguments.length > 0 ? arguments[0] : null;\n"
            + "          if (a0 && typeof a0 === 'object' && extractBinaryView(a0) === null) {\n"
            + "            var st = typeof a0.state === 'string' ? a0.state.toLowerCase() : '';\n"
            + "            if (st === 'headersreceived' || st === 'responsestarted') {\n"
            + "              if (typeof a0.statusCode === 'number' && a0.statusCode > 0) state.statusCode = a0.statusCode;\n"
            + "              mergeHeaders(state.responseHeaders, coerceHeaders(a0.header || a0.headers));\n"
            + "            } else if (st === 'fail' || st === 'failed' || isFailureErrMsg(a0.errMsg)) {\n"
            + "              finalizeNativeTask(state, instHolder, arguments, true);\n"
            + "            } else if (st === 'success' || st === 'succeeded' || a0.statusCode !== undefined || a0.data !== undefined) {\n"
            + "              finalizeNativeTask(state, instHolder, arguments, false);\n"
            + "            }\n"
            + "          }\n"
            + "        } catch (_) {}\n"
            + "        return origFn.apply(this, arguments);\n"
            + "      };\n"
            + "      try { wrapped.__ahaNativeCbWrapped = true; } catch (_) {}\n"
            + "      return wrapped;\n"
            + "    }\n"
            + "\n"
            + "    function findPropertyDescriptorInChain(obj, propName) {\n"
            + "      var cur = obj;\n"
            + "      var depth = 0;\n"
            + "      while (cur && cur !== Object.prototype && depth < 12) {\n"
            + "        var d = null;\n"
            + "        try { d = Object.getOwnPropertyDescriptor(cur, propName); } catch (_) {}\n"
            + "        if (d) return { desc: d, isOwn: cur === obj };\n"
            + "        try { cur = Object.getPrototypeOf(cur); } catch (_) { break; }\n"
            + "        depth++;\n"
            + "      }\n"
            + "      return null;\n"
            + "    }\n"
            + "\n"
            + "    function defineForwardingCallbackProp(inst, propName, origGet, origSet, enumerable, state, instHolder) {\n"
            + "      Object.defineProperty(inst, propName, {\n"
            + "        configurable: true,\n"
            + "        enumerable: !!enumerable,\n"
            + "        get: origGet,\n"
            + "        set: function(fn) {\n"
            + "          return origSet.call(this, wrapNativeCallback(propName, fn, state, instHolder));\n"
            + "        }\n"
            + "      });\n"
            + "    }\n"
            + "\n"
            + "    function defineBackedCallbackProp(inst, propName, initialVal, enumerable, state, instHolder) {\n"
            + "      var stored = typeof initialVal === 'function'\n"
            + "        ? wrapNativeCallback(propName, initialVal, state, instHolder)\n"
            + "        : initialVal;\n"
            + "      Object.defineProperty(inst, propName, {\n"
            + "        configurable: true,\n"
            + "        enumerable: !!enumerable,\n"
            + "        get: function() {\n"
            + "          return stored;\n"
            + "        },\n"
            + "        set: function(fn) {\n"
            + "          stored = wrapNativeCallback(propName, fn, state, instHolder);\n"
            + "        }\n"
            + "      });\n"
            + "    }\n"
            + "\n"
            + "    function attachNativeInstanceCallbackSetters(inst, state, instHolder) {\n"
            + "      if (!inst || (typeof inst !== 'object' && typeof inst !== 'function')) return;\n"
            + "      var extensible = false;\n"
            + "      try { extensible = Object.isExtensible(inst); } catch (_) {}\n"
            + "      var propDiag = [];\n"
            + "      for (var i = 0; i < NATIVE_INST_CB_NAMES.length; i++) {\n"
            + "        var propName = NATIVE_INST_CB_NAMES[i];\n"
            + "        try {\n"
            + "          var found = findPropertyDescriptorInChain(inst, propName);\n"
            + "          if (found) {\n"
            + "            var d = found.desc;\n"
            + "            if (!g.__ahaNativeInstPropDiagSent) {\n"
            + "              propDiag.push(propName + ':' + (found.isOwn ? 'own' : 'proto')\n"
            + "                + '(v=' + ('value' in d ? typeof d.value : '-')\n"
            + "                + ',g=' + (typeof d.get === 'function')\n"
            + "                + ',s=' + (typeof d.set === 'function')\n"
            + "                + ',w=' + !!d.writable + ',c=' + !!d.configurable + ')');\n"
            + "            }\n"
            + "            if (d.configurable === false) continue;\n"
            + "            if (!found.isOwn && !extensible) continue;\n"
            + "            var nativeBacked = (typeof d.value === 'undefined' || d.value === null);\n"
            + "            if (typeof d.set === 'function') {\n"
            + "              defineForwardingCallbackProp(inst, propName, d.get, d.set, d.enumerable, state, instHolder);\n"
            + "            } else if ('value' in d && d.writable !== false && typeof d.value === 'function') {\n"
            + "              // Native binding exposes own registration method (e.g. inst.onSucceeded(cb)):\n"
            + "              // NEVER replace a native method with a getter/setter accessor! Wrap the method itself.\n"
            + "              (function(pName, origMethod) {\n"
            + "                var wrappedReg = function() {\n"
            + "                  try {\n"
            + "                    if (arguments.length > 0 && typeof arguments[0] === 'function') {\n"
            + "                      var a = Array.prototype.slice.call(arguments);\n"
            + "                      a[0] = wrapNativeCallback(pName, arguments[0], state, instHolder);\n"
            + "                      return origMethod.apply(this, a);\n"
            + "                    }\n"
            + "                  } catch (_) {}\n"
            + "                  return origMethod.apply(this, arguments);\n"
            + "                };\n"
            + "                try {\n"
            + "                  inst[pName] = wrappedReg;\n"
            + "                } catch (_) {\n"
            + "                  try {\n"
            + "                    Object.defineProperty(inst, pName, {\n"
            + "                      value: wrappedReg,\n"
            + "                      writable: !!d.writable,\n"
            + "                      enumerable: !!d.enumerable,\n"
            + "                      configurable: true\n"
            + "                    });\n"
            + "                  } catch (_2) {}\n"
            + "                }\n"
            + "              })(propName, d.value);\n"
            + "            } else if ('value' in d && d.writable !== false && !found.isOwn) {\n"
            + "              // Only install backed property when NOT clobbering an existing C++ own property slot.\n"
            + "              defineBackedCallbackProp(inst, propName, undefined, d.enumerable, state, instHolder);\n"
            + "            } else if (found.isOwn && nativeBacked && d.writable !== false) {\n"
            + "              // Own C++ data property slot (value=undefined/null, writable=true, no JS setter):\n"
            + "              // Do NOT replace own property with an accessor via Object.defineProperty, because C++\n"
            + "              // BindingEventedBase may read the slot via raw internal/accessor storage or skip JS getters!\n"
            + "              // Leave the native own property untouched so C++ receives callbacks cleanly.\n"
            + "            }\n"
            + "          } else if (extensible) {\n"
            + "            defineBackedCallbackProp(inst, propName, undefined, false, state, instHolder);\n"
            + "          }\n"
            + "        } catch (_) {}\n"
            + "      }\n"
            + "      if (!g.__ahaNativeInstPropDiagSent && propDiag.length > 0) {\n"
            + "        g.__ahaNativeInstPropDiagSent = true;\n"
            + "        safeDiag('native-inst-props:' + propDiag.join(';'));\n"
            + "      }\n"
            + "    }\n"
            + "\n"
            + "    function describeSanitizedArg(arg) {\n"
            + "      var t = typeof arg;\n"
            + "      if (arg === null) return 'null';\n"
            + "      if (t !== 'object') return t;\n"
            + "      if (extractBinaryView(arg) !== null) return 'binary';\n"
            + "      if (Array.isArray(arg)) return 'array(len=' + arg.length + ')';\n"
            + "      try {\n"
            + "        var keys = Object.keys(arg);\n"
            + "        var shown = keys.slice(0, 12);\n"
            + "        return 'object{' + shown.join(',') + (keys.length > 12 ? ',...' : '') + '}';\n"
            + "      } catch (_) {\n"
            + "        return 'object';\n"
            + "      }\n"
            + "    }\n"
            + "\n"
            + "    function inspectRequestTaskCallOnce(argArray, inst) {\n"
            + "      if (g.__ahaNativeRtDiagSent) return;\n"
            + "      g.__ahaNativeRtDiagSent = true;\n"
            + "      try {\n"
            + "        var argShapes = [];\n"
            + "        var argc = argArray ? argArray.length : 0;\n"
            + "        var maxArgs = argc < 6 ? argc : 6;\n"
            + "        for (var i = 0; i < maxArgs; i++) {\n"
            + "          argShapes.push(describeSanitizedArg(argArray[i]));\n"
            + "        }\n"
            + "        var instKeys = [];\n"
            + "        var protoKeys = [];\n"
            + "        if (inst && (typeof inst === 'object' || typeof inst === 'function')) {\n"
            + "          try { instKeys = Object.getOwnPropertyNames(inst).slice(0, 16); } catch (_) {}\n"
            + "          try {\n"
            + "            var p = Object.getPrototypeOf(inst);\n"
            + "            if (p && p !== Object.prototype) {\n"
            + "              var rawP = Object.getOwnPropertyNames(p);\n"
            + "              for (var j = 0; j < rawP.length && protoKeys.length < 16; j++) {\n"
            + "                if (rawP[j] !== 'constructor') protoKeys.push(rawP[j]);\n"
            + "              }\n"
            + "            }\n"
            + "          } catch (_) {}\n"
            + "        }\n"
            + "        safeDiag('native-rt-shape:argc=' + argc\n"
            + "          + ',args=[' + argShapes.join(';') + ']'\n"
            + "          + ',inst=[' + instKeys.join(',') + ']'\n"
            + "          + ',proto=[' + protoKeys.join(',') + ']');\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "\n"
            + "    function inspectNativeOperateOnce(argArray) {\n"
            + "      if (g.__ahaNativeOperateDiagSent) return;\n"
            + "      g.__ahaNativeOperateDiagSent = true;\n"
            + "      try {\n"
            + "        var shapes = [];\n"
            + "        var argc = argArray ? argArray.length : 0;\n"
            + "        var maxArgs = argc < 6 ? argc : 6;\n"
            + "        for (var i = 0; i < maxArgs; i++) {\n"
            + "          shapes.push(describeSanitizedArg(argArray[i]));\n"
            + "        }\n"
            + "        safeDiag('native-operate-shape:argc=' + argc + ',args=[' + shapes.join(';') + ']');\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "\n"
            + "    function wrapNativeRequestTaskOperate(origCtor) {\n"
            + "      try {\n"
            + "        var proto = origCtor && origCtor.prototype;\n"
            + "        if (!proto || typeof proto.operate !== 'function') return;\n"
            + "        var origOperate = proto.operate;\n"
            + "        if (origOperate.__ahaWrapped) return;\n"
            + "        var desc = null;\n"
            + "        try { desc = Object.getOwnPropertyDescriptor(proto, 'operate'); } catch (_) {}\n"
            + "        if (desc && !desc.writable && !desc.configurable) return;\n"
            + "        var wrappedOperate = function() {\n"
            + "          try {\n"
            + "            inspectNativeOperateOnce(arguments);\n"
            + "            var st = nativeTaskStates ? nativeTaskStates.get(this) : null;\n"
            + "            if (st) {\n"
            + "              if (!st.url) absorbRequestOptions(st, this);\n"
            + "              for (var i = 0; i < arguments.length; i++) {\n"
            + "                var a = arguments[i];\n"
            + "                if (isHttpUrl(a) && !st.url) {\n"
            + "                  st.url = a.trim();\n"
            + "                } else if (a && typeof a === 'object' && extractBinaryView(a) === null) {\n"
            + "                  absorbRequestOptions(st, a);\n"
            + "                }\n"
            + "              }\n"
            + "              // If the caller assigned plain own data properties (inst.onSucceeded = fn) before operate(),\n"
            + "              // wrap those assigned JS functions right here via plain property write (NEVER Object.defineProperty)!\n"
            + "              for (var cIdx = 0; cIdx < NATIVE_INST_CB_NAMES.length; cIdx++) {\n"
            + "                var cName = NATIVE_INST_CB_NAMES[cIdx];\n"
            + "                try {\n"
            + "                  var curFn = this[cName];\n"
            + "                  if (typeof curFn === 'function' && !curFn.__ahaNativeCbWrapped) {\n"
            + "                    var dOwn = Object.getOwnPropertyDescriptor(this, cName);\n"
            + "                    if (dOwn && 'value' in dOwn && dOwn.writable) {\n"
            + "                      this[cName] = wrapNativeCallback(cName, curFn, st, { inst: this });\n"
            + "                    }\n"
            + "                  }\n"
            + "                } catch (_cb) {}\n"
            + "              }\n"
            + "            }\n"
            + "          } catch (_) {}\n"
            + "          return origOperate.apply(this, arguments);\n"
            + "        };\n"
            + "        try { wrappedOperate.__ahaWrapped = true; } catch (_) {}\n"
            + "        if (!desc || desc.writable) {\n"
            + "          proto.operate = wrappedOperate;\n"
            + "        } else if (desc.configurable) {\n"
            + "          Object.defineProperty(proto, 'operate', {\n"
            + "            value: wrappedOperate,\n"
            + "            writable: ('writable' in desc) ? !!desc.writable : true,\n"
            + "            enumerable: desc.enumerable !== undefined ? !!desc.enumerable : false,\n"
            + "            configurable: true\n"
            + "          });\n"
            + "        }\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "\n"
            + "    function installNativeRequestTaskProxy(ngObj) {\n"
            + "      if (!ngObj || (typeof ngObj !== 'object' && typeof ngObj !== 'function')) return false;\n"
            + "      if (typeof Proxy !== 'function' || typeof Reflect !== 'object' || !Reflect\n"
            + "          || typeof Reflect.construct !== 'function') {\n"
            + "        return false;\n"
            + "      }\n"
            + "      var origCtor;\n"
            + "      try { origCtor = ngObj.RequestTask; } catch (_) { return false; }\n"
            + "      if (typeof origCtor !== 'function') return false;\n"
            + "      if (origCtor.__ahaWrapped) return true;\n"
            + "      var desc = null;\n"
            + "      try { desc = Object.getOwnPropertyDescriptor(ngObj, 'RequestTask'); } catch (_) {}\n"
            + "      if (desc && !desc.writable && !desc.configurable) return false;\n"
            + "\n"
            + "      wrapNativeRequestTaskOperate(origCtor);\n"
            + "\n"
            + "      var proxyCtor = new Proxy(origCtor, {\n"
            + "        get: function(target, prop, receiver) {\n"
            + "          if (prop === '__ahaWrapped') return true;\n"
            + "          return Reflect.get(target, prop, receiver === proxyCtor ? target : receiver);\n"
            + "        },\n"
            + "        construct: function(target, argArray, newTarget) {\n"
            + "          var state = createNativeTaskState();\n"
            + "          var instHolder = { inst: null };\n"
            + "          var effectiveArgs = argArray;\n"
            + "          try {\n"
            + "            var clonedArgs = null;\n"
            + "            var anyNamedCb = false;\n"
            + "            var argc = argArray ? argArray.length : 0;\n"
            + "            for (var i = 0; i < argc; i++) {\n"
            + "              var arg = argArray[i];\n"
            + "              if (isHttpUrl(arg) && !state.url) {\n"
            + "                state.url = arg.trim();\n"
            + "              } else if (arg && typeof arg === 'object' && extractBinaryView(arg) === null) {\n"
            + "                absorbRequestOptions(state, arg);\n"
            + "                var hasCb = false;\n"
            + "                for (var c = 0; c < NATIVE_ARG_CB_NAMES.length; c++) {\n"
            + "                  if (typeof arg[NATIVE_ARG_CB_NAMES[c]] === 'function') {\n"
            + "                    hasCb = true;\n"
            + "                    break;\n"
            + "                  }\n"
            + "                }\n"
            + "                if (hasCb) {\n"
            + "                  anyNamedCb = true;\n"
            + "                  var copy = {};\n"
            + "                  var ks = Object.keys(arg);\n"
            + "                  for (var kIdx = 0; kIdx < ks.length; kIdx++) {\n"
            + "                    var key = ks[kIdx];\n"
            + "                    copy[key] = arg[key];\n"
            + "                  }\n"
            + "                  for (var c2 = 0; c2 < NATIVE_ARG_CB_NAMES.length; c2++) {\n"
            + "                    var cbName = NATIVE_ARG_CB_NAMES[c2];\n"
            + "                    if (typeof arg[cbName] === 'function') {\n"
            + "                      copy[cbName] = wrapNativeCallback(cbName, arg[cbName], state, instHolder);\n"
            + "                    }\n"
            + "                  }\n"
            + "                  if (!clonedArgs) clonedArgs = Array.prototype.slice.call(argArray);\n"
            + "                  clonedArgs[i] = copy;\n"
            + "                }\n"
            + "              }\n"
            + "            }\n"
            + "            if (!anyNamedCb) {\n"
            + "              for (var j = 0; j < argc; j++) {\n"
            + "                if (typeof argArray[j] === 'function') {\n"
            + "                  if (!clonedArgs) clonedArgs = Array.prototype.slice.call(argArray);\n"
            + "                  clonedArgs[j] = wrapPositionalNativeCallback(argArray[j], state, instHolder);\n"
            + "                }\n"
            + "              }\n"
            + "            }\n"
            + "            if (clonedArgs) effectiveArgs = clonedArgs;\n"
            + "          } catch (_) {\n"
            + "            effectiveArgs = argArray;\n"
            + "          }\n"
            + "\n"
            + "          var effectiveNewTarget = (newTarget === proxyCtor) ? target : newTarget;\n"
            + "          var inst = Reflect.construct(target, effectiveArgs, effectiveNewTarget);\n"
            + "          try {\n"
            + "            instHolder.inst = inst;\n"
            + "            if (inst && (typeof inst === 'object' || typeof inst === 'function')) {\n"
            + "              if (nativeTaskStates) nativeTaskStates.set(inst, state);\n"
            + "              inspectRequestTaskCallOnce(argArray, inst);\n"
            + "              attachNativeInstanceCallbackSetters(inst, state, instHolder);\n"
            + "            }\n"
            + "          } catch (_) {}\n"
            + "          return inst;\n"
            + "        }\n"
            + "      });\n"
            + "\n"
            + "      try {\n"
            + "        if (!desc) {\n"
            + "          ngObj.RequestTask = proxyCtor;\n"
            + "          return ngObj.RequestTask === proxyCtor;\n"
            + "        }\n"
            + "        if (desc.writable) {\n"
            + "          ngObj.RequestTask = proxyCtor;\n"
            + "          if (ngObj.RequestTask === proxyCtor) return true;\n"
            + "        }\n"
            + "        if (desc.configurable) {\n"
            + "          var nextWritable = ('writable' in desc) ? !!desc.writable : true;\n"
            + "          Object.defineProperty(ngObj, 'RequestTask', {\n"
            + "            value: proxyCtor,\n"
            + "            writable: nextWritable,\n"
            + "            enumerable: desc.enumerable !== undefined ? !!desc.enumerable : true,\n"
            + "            configurable: true\n"
            + "          });\n"
            + "          return ngObj.RequestTask === proxyCtor;\n"
            + "        }\n"
            + "      } catch (_) {}\n"
            + "      return false;\n"
            + "    }\n"
            + "\n"
            + "    function inspectNativeGlobalOnce(wxObj, ngObj) {\n"
            + "      if (g.__ahaNetDiagSent) return;\n"
            + "      if (!wxObj && !ngObj) return;\n"
            + "      g.__ahaNetDiagSent = true;\n"
            + "      try {\n"
            + "        var wxState = wxObj ? typeof wxObj : 'absent';\n"
            + "        var wxReqState = 'absent';\n"
            + "        if (wxObj) {\n"
            + "          var rType = typeof wxObj.request;\n"
            + "          wxReqState = rType;\n"
            + "          try {\n"
            + "            var d = Object.getOwnPropertyDescriptor(wxObj, 'request');\n"
            + "            if (d) wxReqState += '(w=' + !!d.writable + ',c=' + !!d.configurable + ')';\n"
            + "          } catch (_) {}\n"
            + "        }\n"
            + "        var wbState = 'absent';\n"
            + "        try {\n"
            + "          var wb = g.WeixinJSBridge || (typeof WeixinJSBridge !== 'undefined' ? WeixinJSBridge : null);\n"
            + "          if (wb) wbState = typeof wb;\n"
            + "        } catch (_) {}\n"
            + "        var ngSummary = 'absent';\n"
            + "        if (ngObj && (typeof ngObj === 'object' || typeof ngObj === 'function')) {\n"
            + "          var keyMap = {};\n"
            + "          var allKeys = [];\n"
            + "          try {\n"
            + "            var own = Object.getOwnPropertyNames(ngObj);\n"
            + "            for (var i = 0; i < own.length; i++) {\n"
            + "              if (!keyMap[own[i]]) { keyMap[own[i]] = true; allKeys.push(own[i]); }\n"
            + "            }\n"
            + "          } catch (_) {}\n"
            + "          try {\n"
            + "            var ek = Object.keys(ngObj);\n"
            + "            for (var j = 0; j < ek.length; j++) {\n"
            + "              if (!keyMap[ek[j]]) { keyMap[ek[j]] = true; allKeys.push(ek[j]); }\n"
            + "            }\n"
            + "          } catch (_) {}\n"
            + "          var matched = [];\n"
            + "          var netRe = /request|http|cronet|socket/i;\n"
            + "          for (var k = 0; k < allKeys.length && matched.length < 16; k++) {\n"
            + "            var key = allKeys[k];\n"
            + "            if (!netRe.test(key)) continue;\n"
            + "            var descTxt = key;\n"
            + "            try {\n"
            + "              var val = ngObj[key];\n"
            + "              var vt = typeof val;\n"
            + "              descTxt += ':' + vt;\n"
            + "              if (val && (vt === 'function' || vt === 'object') && val.prototype) {\n"
            + "                var pNames = Object.getOwnPropertyNames(val.prototype);\n"
            + "                var methods = [];\n"
            + "                for (var p = 0; p < pNames.length && methods.length < 8; p++) {\n"
            + "                  if (pNames[p] !== 'constructor') methods.push(pNames[p]);\n"
            + "                }\n"
            + "                if (methods.length > 0) descTxt += '[' + methods.join(',') + ']';\n"
            + "              }\n"
            + "            } catch (_) {}\n"
            + "            matched.push(descTxt);\n"
            + "          }\n"
            + "          ngSummary = matched.length > 0 ? matched.join(';') : ('none(keys=' + allKeys.length + ')');\n"
            + "        }\n"
            + "        safeDiag('env:wx=' + wxState + ',wxReq=' + wxReqState + ',wxBridge=' + wbState + ',native=' + ngSummary);\n"
            + "      } catch (_) {}\n"
            + "    }\n"
            + "\n"
            + "    function tryInstallNow() {\n"
            + "      var wxObj = getWx();\n"
            + "      var ngObj = getNativeGlobal();\n"
            + "      inspectNativeGlobalOnce(wxObj, ngObj);\n"
            + "      var wxOk = installPropertyWrapper(wxObj, 'request', 'wx.request', false);\n"
            + "      var nativeReqOk = false;\n"
            + "      if (ngObj && typeof ngObj.request === 'function' && isPlainNonConstructorFunction(ngObj.request)) {\n"
            + "        nativeReqOk = installPropertyWrapper(ngObj, 'request', 'native', true);\n"
            + "      }\n"
            + "      var nativeTaskOk = installNativeRequestTaskProxy(ngObj);\n"
            + "      var nativeOk = nativeReqOk || nativeTaskOk;\n"
            + "      if (wxOk && nativeOk) {\n"
            + "        g.__ahaNetHooked = true;\n"
            + "        return 'installed:wx+native';\n"
            + "      }\n"
            + "      if (wxOk) {\n"
            + "        g.__ahaNetHooked = true;\n"
            + "        return 'installed:wx';\n"
            + "      }\n"
            + "      if (nativeOk) {\n"
            + "        g.__ahaNetHooked = true;\n"
            + "        return 'installed:native';\n"
            + "      }\n"
            + "      return '';\n"
            + "    }\n"
            + "\n"
            + "    var initWx = getWx();\n"
            + "    var initNg = getNativeGlobal();\n"
            + "    if ((!initWx || typeof initWx.request !== 'function') && !initNg && hasDomDocument()) {\n"
            + "      return 'no-wx';\n"
            + "    }\n"
            + "\n"
            + "    var immediateStatus = tryInstallNow();\n"
            + "    if (immediateStatus) {\n"
            + "      safeDiag(immediateStatus);\n"
            + "      return immediateStatus;\n"
            + "    }\n"
            + "\n"
            + "    if (typeof setTimeout === 'function') {\n"
            + "      if (!g.__ahaNetRetryScheduled) {\n"
            + "        g.__ahaNetRetryScheduled = true;\n"
            + "        var scheduleRetry = function(idx) {\n"
            + "          if (g.__ahaNetHooked || idx >= RETRY_DELAYS_MS.length) {\n"
            + "            g.__ahaNetRetryScheduled = false;\n"
            + "            if (!g.__ahaNetHooked) safeDiag('retry-exhausted:no-wx');\n"
            + "            return;\n"
            + "          }\n"
            + "          setTimeout(function() {\n"
            + "            try {\n"
            + "              if (g.__ahaNetHooked) {\n"
            + "                g.__ahaNetRetryScheduled = false;\n"
            + "                return;\n"
            + "              }\n"
            + "              var st = tryInstallNow();\n"
            + "              if (st) {\n"
            + "                g.__ahaNetRetryScheduled = false;\n"
            + "                safeDiag(st + ':retry-' + (idx + 1));\n"
            + "                return;\n"
            + "              }\n"
            + "              scheduleRetry(idx + 1);\n"
            + "            } catch (_) {\n"
            + "              g.__ahaNetRetryScheduled = false;\n"
            + "            }\n"
            + "          }, RETRY_DELAYS_MS[idx]);\n"
            + "        };\n"
            + "        scheduleRetry(0);\n"
            + "      }\n"
            + "      return 'deferred';\n"
            + "    }\n"
            + "    return 'no-wx';\n"
            + "  } catch (_) {\n"
            + "    return 'error';\n"
            + "  }\n"
            + "})(typeof globalThis !== 'undefined' ? globalThis : this);\n";
    // END_AHA_V8_OBSERVER_JS

    private static final Field[] EMPTY_FIELDS = new Field[0];
    private static final Method[] EMPTY_METHODS = new Method[0];
    private static final ConcurrentHashMap<Class<?>, Field[]> INSTANCE_FIELDS_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, JsContextMethods> JS_METHODS_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, SparseArrayAccessor> SPARSE_ARRAY_ACCESSOR_CACHE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, Method[]> LIST_GETTER_METHODS_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, FieldChain> PRIMARY_CONTAINER_CHAIN_CACHE =
            new ConcurrentHashMap<>();

    private static final class JsContextMethods {
        static final JsContextMethods NONE = new JsContextMethods(null, null);

        final Method addJavascriptInterface;
        final Method evaluateJavascript;

        JsContextMethods(Method addJavascriptInterface, Method evaluateJavascript) {
            this.addJavascriptInterface = addJavascriptInterface;
            this.evaluateJavascript = evaluateJavascript;
        }
    }

    private static final class SparseArrayAccessor {
        static final SparseArrayAccessor NONE = new SparseArrayAccessor(null, null);

        final Method sizeMethod;
        final Method valueAtMethod;

        SparseArrayAccessor(Method sizeMethod, Method valueAtMethod) {
            this.sizeMethod = sizeMethod;
            this.valueAtMethod = valueAtMethod;
        }
    }

    private static final class FieldChain {
        final Field first;
        final Field second;

        FieldChain(Field first, Field second) {
            this.first = first;
            this.second = second;
        }

        Object readContainer(Object rootRuntime) {
            if (rootRuntime == null || first == null) {
                return null;
            }
            try {
                Object v1 = first.get(rootRuntime);
                if (v1 == null) {
                    return null;
                }
                if (second == null) {
                    return v1;
                }
                return second.get(v1);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static final class RecentLayerEmit {
        final String dedupKey;
        final String layer;
        final long timestampMs;

        RecentLayerEmit(String dedupKey, String layer, long timestampMs) {
            this.dedupKey = dedupKey;
            this.layer = layer;
            this.timestampMs = timestampMs;
        }
    }

    private static final class IdentityWeakKey extends WeakReference<Object> {
        private final int identityHash;

        IdentityWeakKey(Object referent, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.identityHash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return identityHash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof IdentityWeakKey)) {
                return false;
            }
            Object mine = this.get();
            Object theirs = ((IdentityWeakKey) obj).get();
            return mine != null && mine == theirs;
        }
    }

    private static final class RuntimeTrack {
        boolean bridgeRegistered = false;
        volatile boolean installed = false;
        volatile boolean terminalNoWx = false;
        volatile boolean terminalNoBridge = false;
        int evalAttempts = 0;
        long lastEvalAtMs = 0L;
        long lastFullSubContextScanMs = 0L;
        long lastFallbackMethodScanMs = 0L;
        volatile WeakReference<Object> latestComponentRef;
        final AtomicBoolean inFlight = new AtomicBoolean(false);

        boolean isTerminal() {
            return terminalNoWx || terminalNoBridge;
        }
    }

    /**
     * Public V8 JavaScript bridge registered via {@code addJavascriptInterface(bridge, "__ahaNetBridge")}.
     *
     * <p>Strictly read-only passive sink. Both class and annotated methods are {@code public} so
     * V8 {@code registerJavaMethod} reflection works cleanly under ART and R8.
     */
    public static final class JsNetBridge {
        private final AppBrandJsRuntimeObserver owner;
        private final WeakReference<Object> initialComponentRef;
        private final WeakReference<Object> jsRuntimeRef;
        private final RuntimeTrack track;
        private final IdentityResolver identityResolver;
        private final JsBridgeAdapter.EventReporter reporter;

        JsNetBridge(
                AppBrandJsRuntimeObserver owner,
                WeakReference<Object> initialComponentRef,
                WeakReference<Object> jsRuntimeRef,
                RuntimeTrack track,
                IdentityResolver identityResolver,
                JsBridgeAdapter.EventReporter reporter
        ) {
            this.owner = owner;
            this.initialComponentRef = initialComponentRef;
            this.jsRuntimeRef = jsRuntimeRef;
            this.track = track;
            this.identityResolver = identityResolver;
            this.reporter = reporter;
        }

        @JavascriptInterface
        public void onExchange(String payloadJson) {
            try {
                track.installed = true;
                Object rt = jsRuntimeRef.get();
                if (rt != null) {
                    owner.markRuntimeInstalled(rt);
                }
                WeakReference<Object> latestRef = track.latestComponentRef;
                Object liveComp = latestRef != null ? latestRef.get() : null;
                if (liveComp == null) {
                    liveComp = initialComponentRef.get();
                }
                owner.handleExchange(payloadJson, liveComp, identityResolver, reporter);
            } catch (Throwable ignored) {
                // Strictly fail-open: never throw back across the V8 JNI boundary.
            }
        }

        @JavascriptInterface
        public void onDiag(String msg) {
            try {
                owner.handleDiag(msg, jsRuntimeRef.get(), track);
            } catch (Throwable ignored) {
                // Strictly fail-open.
            }
        }
    }

    private final LongSupplier clockMs;
    private final Object tracksLock = new Object();
    private final ReferenceQueue<Object> trackQueue = new ReferenceQueue<>();
    private final Map<IdentityWeakKey, RuntimeTrack> runtimeTracks = new HashMap<>();
    private final WeakIdentitySet<Object> discoveredContexts = new WeakIdentitySet<>();
    private final WeakIdentitySet<Object> attachedRuntimes = new WeakIdentitySet<>();
    private final WeakIdentitySet<Object> installedRuntimes = new WeakIdentitySet<>();
    private final WeakIdentitySet<Object> terminalRuntimes = new WeakIdentitySet<>();
    private final Object crossLayerLock = new Object();
    private final List<RecentLayerEmit> recentCrossLayerEmits = new ArrayList<>();
    private final AtomicLong capturedExchanges = new AtomicLong(0L);
    private final AtomicInteger diagLogCount = new AtomicInteger(0);
    private final AtomicInteger attachLogCount = new AtomicInteger(0);

    public AppBrandJsRuntimeObserver() {
        this(System::currentTimeMillis);
    }

    AppBrandJsRuntimeObserver(LongSupplier clockMs) {
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    public static String getObserverScript() {
        return OBSERVER_SCRIPT;
    }

    public static boolean hasJsRuntimeGetter(Class<?> cls) {
        return cls != null && AppRuntimeContext.findMethodOrNull(cls, "getJsRuntime") != null;
    }

    /**
     * Identifies rendering-layer page components or WebView JS wrappers (e.g. WeChat 8.0.79
     * {@code com.tencent.mm.plugin.appbrand.page.n7} / {@code page.ed}) that must not receive V8
     * logic-layer script injection.
     */
    public static boolean isRenderingLayerClassName(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        String lower = className.toLowerCase(Locale.US);
        return lower.contains(".page.")
                || lower.contains("appbrandpageview")
                || lower.contains("appbrandwebview");
    }

    public static boolean isRenderingLayerObject(Object obj) {
        return obj != null && isRenderingLayerClassName(obj.getClass().getName());
    }

    /**
     * Discovers all attachable V8 JS contexts rooted at {@code rootRuntime}, always including
     * {@code rootRuntime} itself plus every live, non-destroyed sub-context held inside
     * {@link SparseArray}, {@link Collection}, or {@link Map} instance fields up to 2 levels down
     * (e.g. {@code jsruntime.b.h -> jsruntime.o.c}), with a read-only {@code List}/{@code Collection}
     * getter fallback when field inspection yields no sub-contexts.
     */
    public static List<Object> discoverAllJsContexts(Object rootRuntime) {
        return discoverAllJsContextsInternal(rootRuntime, true);
    }

    public int getAttachedRuntimeCount() {
        return attachedRuntimes.size();
    }

    public int getDiscoveredContextCount() {
        return discoveredContexts.size();
    }

    public long getCapturedExchangeCount() {
        return capturedExchanges.get();
    }

    public int getDiagLogCount() {
        return diagLogCount.get();
    }

    public String formatDiagnosticsSuffix() {
        return "jsRuntimeAttached=" + getAttachedRuntimeCount()
                + "/jsCaptured=" + getCapturedExchangeCount()
                + "/jsContexts=" + getDiscoveredContextCount();
    }

    /**
     * Ensures the V8 network observer bridge and JS wrapper are attached to {@code component}'s
     * main {@code JsRuntime} AND every live V8 sub-context discovered beneath it. Idempotent,
     * non-blocking, and strictly fail-open.
     *
     * <p>Even after the main runtime is already installed, subsequent calls perform a lightweight
     * check over the cached sub-context container so lazily created sub-package V8 contexts are
     * attached immediately without waiting.
     *
     * @return {@code true} if at least one new V8 context had the bridge newly registered,
     *         {@code false} if all discovered contexts were already attached, incompatible,
     *         destroyed, rendering-layer skipped, or only re-evaluated.
     */
    public boolean ensureAttached(
            Object component,
            IdentityResolver identityResolver,
            JsBridgeAdapter.EventReporter reporter
    ) {
        if (component == null || reporter == null) {
            return false;
        }
        if (isRenderingLayerObject(component)) {
            return false;
        }
        try {
            Object rootRuntime = AppRuntimeContext.invokeNoArg(component, "getJsRuntime");
            if (rootRuntime == null || isRenderingLayerObject(rootRuntime) || isRuntimeDestroyed(rootRuntime)) {
                return false;
            }
            discoveredContexts.add(rootRuntime);

            long now = clockMs.getAsLong();
            boolean rootSettled = isContextSettled(rootRuntime);
            FieldChain cachedChain = PRIMARY_CONTAINER_CHAIN_CACHE.get(rootRuntime.getClass());

            if (rootSettled && cachedChain != null) {
                Object container = cachedChain.readContainer(rootRuntime);
                if (container != null) {
                    List<Object> unsettled = collectUnsettledSubContexts(container);
                    boolean needPeriodicFullScan = shouldRunPeriodicFullScan(rootRuntime, now);
                    if (unsettled.isEmpty() && !needPeriodicFullScan) {
                        return false;
                    }
                    if (!unsettled.isEmpty() && !needPeriodicFullScan) {
                        boolean anyNewlyAttached = false;
                        for (Object subCtx : unsettled) {
                            discoveredContexts.add(subCtx);
                            if (ensureSingleContextAttached(component, subCtx, false, identityResolver, reporter)) {
                                anyNewlyAttached = true;
                            }
                        }
                        return anyNewlyAttached;
                    }
                }
            }

            boolean allowMethodFallback = shouldRunFallbackMethodScan(rootRuntime, now);
            List<Object> contexts = discoverAllJsContextsInternal(rootRuntime, allowMethodFallback);
            markFullScanCompleted(rootRuntime, now, allowMethodFallback);

            boolean anyNewlyAttached = false;
            for (Object ctx : contexts) {
                if (ctx == null || isRenderingLayerObject(ctx)) {
                    continue;
                }
                if (ctx != rootRuntime && isRuntimeDestroyed(ctx)) {
                    continue;
                }
                discoveredContexts.add(ctx);
                if (isContextSettled(ctx)) {
                    continue;
                }
                if (ensureSingleContextAttached(component, ctx, ctx == rootRuntime, identityResolver, reporter)) {
                    anyNewlyAttached = true;
                }
            }
            return anyNewlyAttached;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isContextSettled(Object ctx) {
        return installedRuntimes.contains(ctx) || terminalRuntimes.contains(ctx);
    }

    private boolean shouldRunPeriodicFullScan(Object rootRuntime, long nowMs) {
        synchronized (tracksLock) {
            RuntimeTrack track = runtimeTracks.get(new IdentityWeakKey(rootRuntime, null));
            if (track == null) {
                return true;
            }
            return (nowMs - track.lastFullSubContextScanMs) >= FULL_SUBCONTEXT_RESCAN_INTERVAL_MS;
        }
    }

    private boolean shouldRunFallbackMethodScan(Object rootRuntime, long nowMs) {
        synchronized (tracksLock) {
            RuntimeTrack track = runtimeTracks.get(new IdentityWeakKey(rootRuntime, null));
            if (track == null || track.lastFallbackMethodScanMs == 0L) {
                return true;
            }
            return (nowMs - track.lastFallbackMethodScanMs) >= FALLBACK_METHOD_COOLDOWN_MS;
        }
    }

    private void markFullScanCompleted(Object rootRuntime, long nowMs, boolean ranFallback) {
        synchronized (tracksLock) {
            expungeStaleTracksLocked();
            RuntimeTrack track = getOrCreateTrackLocked(rootRuntime);
            track.lastFullSubContextScanMs = nowMs;
            if (ranFallback) {
                track.lastFallbackMethodScanMs = nowMs;
            }
        }
    }

    private List<Object> collectUnsettledSubContexts(Object container) {
        List<Object> elements = snapshotContainerElements(container);
        if (elements.isEmpty()) {
            return Collections.emptyList();
        }
        List<Object> unsettled = null;
        for (Object elem : elements) {
            if (elem == null || isContextSettled(elem)) {
                continue;
            }
            if (!isAttachableSubContext(elem)) {
                continue;
            }
            if (unsettled == null) {
                unsettled = new ArrayList<>(4);
            }
            unsettled.add(elem);
        }
        return unsettled != null ? unsettled : Collections.emptyList();
    }

    private boolean ensureSingleContextAttached(
            Object component,
            Object jsRuntime,
            boolean isRootContext,
            IdentityResolver identityResolver,
            JsBridgeAdapter.EventReporter reporter
    ) {
        if (jsRuntime == null || isRenderingLayerObject(jsRuntime) || isRuntimeDestroyed(jsRuntime)) {
            return false;
        }
        if (isContextSettled(jsRuntime)) {
            return false;
        }

        Class<?> rtClass = jsRuntime.getClass();
        JsContextMethods methods = findJsContextMethods(rtClass);
        if (methods == null) {
            return false;
        }

        long now = clockMs.getAsLong();
        RuntimeTrack track;
        boolean needRegisterBridge;
        boolean needEval;
        synchronized (tracksLock) {
            expungeStaleTracksLocked();
            track = getOrCreateTrackLocked(jsRuntime);
            track.latestComponentRef = new WeakReference<>(component);
            if (track.installed || track.isTerminal()) {
                if (track.installed) {
                    installedRuntimes.add(jsRuntime);
                } else {
                    terminalRuntimes.add(jsRuntime);
                }
                return false;
            }
            if (!track.inFlight.compareAndSet(false, true)) {
                return false;
            }
            needRegisterBridge = !track.bridgeRegistered;
            if (needRegisterBridge) {
                needEval = true;
            } else {
                boolean cooledDown = (now - track.lastEvalAtMs) >= RE_EVAL_COOLDOWN_MS;
                needEval = cooledDown && track.evalAttempts < MAX_EVAL_ATTEMPTS;
            }
            if (!needRegisterBridge && !needEval) {
                track.inFlight.set(false);
                return false;
            }
        }

        boolean newlyRegistered = false;
        try {
            if (needRegisterBridge) {
                JsNetBridge bridge = new JsNetBridge(
                        this,
                        new WeakReference<>(component),
                        new WeakReference<>(jsRuntime),
                        track,
                        identityResolver,
                        reporter
                );
                methods.addJavascriptInterface.invoke(jsRuntime, bridge, JS_BRIDGE_NAME);
                synchronized (tracksLock) {
                    track.bridgeRegistered = true;
                }
                newlyRegistered = true;
            }

            if (needEval) {
                synchronized (tracksLock) {
                    track.evalAttempts++;
                    track.lastEvalAtMs = now;
                }
                final WeakReference<Object> rtWeak = new WeakReference<>(jsRuntime);
                final String rtSimpleName = rtClass.getSimpleName();
                ValueCallback<String> callback = rawValue -> handleEvalResult(rtWeak, rtSimpleName, track, rawValue);
                methods.evaluateJavascript.invoke(jsRuntime, OBSERVER_SCRIPT, callback);
                if (newlyRegistered) {
                    boolean keepAttached;
                    synchronized (tracksLock) {
                        keepAttached = track.bridgeRegistered && !track.isTerminal();
                    }
                    if (keepAttached) {
                        attachedRuntimes.add(jsRuntime);
                        if (attachLogCount.incrementAndGet() <= MAX_ATTACH_LOGS) {
                            SubAppInfo info = resolveIdentitySafely(identityResolver, component);
                            RuntimeLogger.i("AppBrandJsRuntimeObserver attached bridge=" + JS_BRIDGE_NAME
                                    + " component=" + component.getClass().getSimpleName()
                                    + " runtime=" + rtSimpleName
                                    + " role=" + (isRootContext ? "main" : "sub")
                                    + (info.appId.isEmpty() ? "" : " appId=" + info.appId));
                        }
                    }
                }
            }
            synchronized (tracksLock) {
                return newlyRegistered && track.bridgeRegistered && !track.isTerminal();
            }
        } catch (Throwable ignored) {
            return false;
        } finally {
            track.inFlight.set(false);
        }
    }

    private void markRuntimeInstalled(Object jsRuntime) {
        if (jsRuntime != null) {
            attachedRuntimes.add(jsRuntime);
            installedRuntimes.add(jsRuntime);
            discoveredContexts.add(jsRuntime);
        }
    }

    private void handleEvalResult(
            WeakReference<Object> runtimeRef,
            String runtimeName,
            RuntimeTrack track,
            String rawValue
    ) {
        try {
            String status = normalizeEvalResult(rawValue);
            Object rt = runtimeRef != null ? runtimeRef.get() : null;
            if (status.startsWith("installed:") || "already".equals(status)) {
                track.installed = true;
                if (rt != null) {
                    markRuntimeInstalled(rt);
                }
            } else if ("no-wx".equals(status)) {
                track.terminalNoWx = true;
                if (rt != null) {
                    attachedRuntimes.remove(rt);
                    terminalRuntimes.add(rt);
                }
            } else if ("no-bridge".equals(status)) {
                synchronized (tracksLock) {
                    track.terminalNoBridge = true;
                    track.bridgeRegistered = false;
                }
                if (rt != null) {
                    attachedRuntimes.remove(rt);
                    terminalRuntimes.add(rt);
                }
            }
            if (!status.isEmpty() && !"already".equals(status)) {
                logDiagBounded("eval=" + status + " runtime=" + runtimeName);
            }
        } catch (Throwable ignored) {
        }
    }

    private void handleDiag(String msg, Object jsRuntime, RuntimeTrack track) {
        if (msg == null || msg.isEmpty()) {
            return;
        }
        String trimmed = msg.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        if (trimmed.startsWith("installed:")) {
            track.installed = true;
            if (jsRuntime != null) {
                markRuntimeInstalled(jsRuntime);
            }
        }
        logDiagBounded(trimmed);
    }

    private void logDiagBounded(String msg) {
        if (diagLogCount.incrementAndGet() <= MAX_DIAG_LOGS) {
            RuntimeLogger.i("AppBrandJsRuntimeObserver diag: " + truncateLog(msg, 320));
        }
    }

    private void handleExchange(
            String payloadJson,
            Object liveComponent,
            IdentityResolver identityResolver,
            JsBridgeAdapter.EventReporter reporter
    ) {
        if (payloadJson == null || payloadJson.isEmpty() || reporter == null) {
            return;
        }
        JSONObject payload = parseJsonQuietly(payloadJson);
        if (payload == null) {
            return;
        }
        String url = optNonNullString(payload, "url");
        if (url.isEmpty()) {
            return;
        }

        String method = optNonNullString(payload, "method").toUpperCase(Locale.US);
        if (method.isEmpty()) {
            method = "GET";
        }
        String source = optNonNullString(payload, "source");

        SubAppInfo subApp = resolveIdentitySafely(identityResolver, liveComponent);
        long nowMs = clockMs.getAsLong();
        if (isCrossLayerDuplicate(subApp.appId, method, url, source, nowMs)) {
            return;
        }

        Map<String, String> reqHeaders = extractHeadersFromJson(payload.opt("requestHeaders"));
        if (reqHeaders.isEmpty()) {
            reqHeaders = extractHeadersFromJson(payload.opt("header"));
        }
        if (reqHeaders.isEmpty()) {
            reqHeaders = extractHeadersFromJson(payload.opt("headers"));
        }
        String reqCt = optNonNullString(payload, "requestContentType");
        if (reqCt.isEmpty()) {
            reqCt = findHeaderIgnoreCase(reqHeaders, "content-type");
        }
        String reqBody = extractBodyString(payload.opt("requestBody"));
        boolean reqTruncated = payload.optBoolean("requestTruncated", false);
        if (reqBody.length() > MAX_REQUEST_BODY_CHARS) {
            reqBody = reqBody.substring(0, MAX_REQUEST_BODY_CHARS);
            reqTruncated = true;
        }

        Map<String, String> respHeaders = extractHeadersFromJson(payload.opt("responseHeaders"));
        String respCt = optNonNullString(payload, "responseContentType");
        if (respCt.isEmpty()) {
            respCt = findHeaderIgnoreCase(respHeaders, "content-type");
        }
        String respBody = extractBodyString(payload.opt("responseBody"));
        boolean respTruncated = payload.optBoolean("responseTruncated", false);
        if (respBody.length() > MAX_RESPONSE_BODY_CHARS) {
            respBody = respBody.substring(0, MAX_RESPONSE_BODY_CHARS);
            respTruncated = true;
        }

        int statusCode = payload.optInt("statusCode", 0);
        long durationMs = Math.max(0L, payload.optLong("durationMs", 0L));
        long timestampMs = payload.optLong("timestampMs", 0L);
        if (timestampMs <= 0L) {
            timestampMs = nowMs;
        }

        boolean explicitFailed = payload.optBoolean("failed", false);
        String rawError = optNonNullString(payload, "error");
        String errMsg = optNonNullString(payload, "errMsg");
        boolean isFailure = explicitFailed
                || WeChatAppBrandAdapter.isFailureErrMsg(rawError)
                || WeChatAppBrandAdapter.isFailureErrMsg(errMsg);
        String finalError = "";
        if (isFailure) {
            if (!rawError.isEmpty() && !isExplicitOkErrMsg(rawError)) {
                finalError = rawError;
            } else if (!errMsg.isEmpty() && WeChatAppBrandAdapter.isFailureErrMsg(errMsg)) {
                finalError = errMsg;
            } else {
                finalError = "request:fail";
            }
        }
        if (statusCode == 0 && !isFailure) {
            statusCode = 200;
        }

        if (!subApp.appId.isEmpty()) {
            reporter.onSubAppObserved(subApp.appId, subApp.appName);
        }

        JsBridgeAdapter.ExchangeEvent event = JsBridgeAdapter.ExchangeEvent.builder()
                .timestampMs(timestampMs)
                .stack(WeChatAppBrandAdapter.STACK_NAME)
                .subAppId(subApp.appId)
                .subAppName(subApp.appName)
                .method(method)
                .url(url)
                .requestHeaders(reqHeaders)
                .requestContentType(reqCt)
                .requestBody(reqBody)
                .requestBodyTruncated(reqTruncated)
                .statusCode(statusCode)
                .responseHeaders(respHeaders)
                .responseContentType(respCt)
                .responseBody(respBody)
                .responseBodyTruncated(respTruncated)
                .durationMs(durationMs)
                .error(finalError)
                .build();

        long count = capturedExchanges.incrementAndGet();
        if (count == 1L) {
            RuntimeLogger.i("AppBrandJsRuntimeObserver first capture: "
                    + method + " " + truncateLog(url, 160)
                    + " status=" + statusCode
                    + " subAppId=" + subApp.appId
                    + (source.isEmpty() ? "" : " source=" + source));
        }
        reporter.onExchange(event);
    }

    private boolean isCrossLayerDuplicate(String subAppId, String method, String url, String source, long nowMs) {
        String layer = classifySourceLayer(source);
        if (layer.isEmpty()) {
            return false;
        }
        String key = (subAppId != null ? subAppId : "") + "|" + method + "|" + url;
        synchronized (crossLayerLock) {
            Iterator<RecentLayerEmit> it = recentCrossLayerEmits.iterator();
            while (it.hasNext()) {
                RecentLayerEmit item = it.next();
                long delta = Math.abs(nowMs - item.timestampMs);
                if (delta > CROSS_LAYER_DEDUP_WINDOW_MS) {
                    it.remove();
                }
            }
            for (int i = recentCrossLayerEmits.size() - 1; i >= 0; i--) {
                RecentLayerEmit item = recentCrossLayerEmits.get(i);
                if (item.dedupKey.equals(key) && !item.layer.equals(layer)) {
                    recentCrossLayerEmits.remove(i);
                    return true;
                }
            }
            recentCrossLayerEmits.add(new RecentLayerEmit(key, layer, nowMs));
            if (recentCrossLayerEmits.size() > MAX_RECENT_CROSS_LAYER_EXCHANGES) {
                recentCrossLayerEmits.remove(0);
            }
            return false;
        }
    }

    private static String classifySourceLayer(String source) {
        if (source == null || source.isEmpty()) {
            return "";
        }
        String lower = source.toLowerCase(Locale.US);
        if (lower.startsWith("wx")) {
            return "wx";
        }
        if (lower.startsWith("native")) {
            return "native";
        }
        return "";
    }

    private RuntimeTrack getOrCreateTrackLocked(Object jsRuntime) {
        IdentityWeakKey lookup = new IdentityWeakKey(jsRuntime, null);
        RuntimeTrack existing = runtimeTracks.get(lookup);
        if (existing != null) {
            return existing;
        }
        RuntimeTrack created = new RuntimeTrack();
        runtimeTracks.put(new IdentityWeakKey(jsRuntime, trackQueue), created);
        return created;
    }

    private void expungeStaleTracksLocked() {
        Reference<?> ref;
        while ((ref = trackQueue.poll()) != null) {
            runtimeTracks.remove(ref);
        }
    }

    // ---------------- Multi-V8 Sub-Context Structural Discovery ----------------

    private static List<Object> discoverAllJsContextsInternal(Object rootRuntime, boolean allowMethodFallback) {
        if (rootRuntime == null) {
            return Collections.emptyList();
        }
        List<Object> contexts = new ArrayList<>(4);
        Set<Object> seenContexts = Collections.newSetFromMap(new IdentityHashMap<>());
        if (seenContexts.add(rootRuntime)) {
            contexts.add(rootRuntime);
        }

        Set<Object> visitedHolders = Collections.newSetFromMap(new IdentityHashMap<>());
        visitedHolders.add(rootRuntime);

        Field[] level1Fields = getCachedInstanceFields(rootRuntime.getClass());
        for (Field f1 : level1Fields) {
            if (contexts.size() >= MAX_DISCOVERED_CONTEXTS) {
                break;
            }
            Object v1 = readFieldQuietly(f1, rootRuntime);
            if (v1 == null || v1 == rootRuntime) {
                continue;
            }
            if (isContainerObject(v1)) {
                int before = contexts.size();
                collectValidSubContextsFromContainer(v1, contexts, seenContexts);
                if (contexts.size() > before) {
                    PRIMARY_CONTAINER_CHAIN_CACHE.putIfAbsent(rootRuntime.getClass(), new FieldChain(f1, null));
                }
            } else if (!isNonTraversableHolder(v1) && visitedHolders.add(v1)) {
                Field[] level2Fields = getCachedInstanceFields(v1.getClass());
                for (Field f2 : level2Fields) {
                    if (contexts.size() >= MAX_DISCOVERED_CONTEXTS) {
                        break;
                    }
                    Object v2 = readFieldQuietly(f2, v1);
                    if (v2 == null || v2 == rootRuntime || v2 == v1) {
                        continue;
                    }
                    if (isContainerObject(v2)) {
                        int before = contexts.size();
                        collectValidSubContextsFromContainer(v2, contexts, seenContexts);
                        if (contexts.size() > before) {
                            PRIMARY_CONTAINER_CHAIN_CACHE.putIfAbsent(rootRuntime.getClass(), new FieldChain(f1, f2));
                        }
                    }
                }
            }
        }

        if (allowMethodFallback && contexts.size() <= 1) {
            collectValidSubContextsFromFallbackMethods(rootRuntime, contexts, seenContexts);
        }
        return contexts;
    }

    private static void collectValidSubContextsFromContainer(
            Object container,
            List<Object> out,
            Set<Object> seenContexts
    ) {
        if (container == null || out.size() >= MAX_DISCOVERED_CONTEXTS) {
            return;
        }
        List<Object> items = snapshotContainerElements(container);
        for (Object elem : items) {
            if (out.size() >= MAX_DISCOVERED_CONTEXTS) {
                break;
            }
            if (elem == null || seenContexts.contains(elem)) {
                continue;
            }
            if (isAttachableSubContext(elem) && seenContexts.add(elem)) {
                out.add(elem);
            }
        }
    }

    private static void collectValidSubContextsFromFallbackMethods(
            Object rootRuntime,
            List<Object> out,
            Set<Object> seenContexts
    ) {
        Method[] methods = getCachedListGetterMethods(rootRuntime.getClass());
        for (Method m : methods) {
            if (out.size() >= MAX_DISCOVERED_CONTEXTS) {
                break;
            }
            try {
                Class<?>[] pt = m.getParameterTypes();
                int before = out.size();
                if (pt.length == 0) {
                    Object res = m.invoke(rootRuntime);
                    if (res instanceof Collection<?>) {
                        collectValidSubContextsFromContainer(res, out, seenContexts);
                    }
                } else if (pt.length == 1 && (pt[0] == boolean.class || pt[0] == Boolean.class)) {
                    Object resTrue = m.invoke(rootRuntime, Boolean.TRUE);
                    if (resTrue instanceof Collection<?>) {
                        collectValidSubContextsFromContainer(resTrue, out, seenContexts);
                    }
                    if (out.size() == before) {
                        Object resFalse = m.invoke(rootRuntime, Boolean.FALSE);
                        if (resFalse instanceof Collection<?>) {
                            collectValidSubContextsFromContainer(resFalse, out, seenContexts);
                        }
                    }
                }
                if (out.size() > before) {
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static List<Object> snapshotContainerElements(Object container) {
        if (container == null) {
            return Collections.emptyList();
        }
        try {
            if (container instanceof SparseArray<?>) {
                SparseArray<?> sa = (SparseArray<?>) container;
                List<Object> items = new ArrayList<>();
                synchronized (sa) {
                    int n = Math.min(sa.size(), MAX_CONTAINER_ELEMENTS);
                    for (int i = 0; i < n; i++) {
                        Object v = sa.valueAt(i);
                        if (v != null) {
                            items.add(v);
                        }
                    }
                }
                return items;
            }
            if (container instanceof Collection<?>) {
                Collection<?> col = (Collection<?>) container;
                List<Object> items = new ArrayList<>();
                synchronized (col) {
                    int taken = 0;
                    for (Object v : col) {
                        if (++taken > MAX_CONTAINER_ELEMENTS) {
                            break;
                        }
                        if (v != null) {
                            items.add(v);
                        }
                    }
                }
                return items;
            }
            if (container instanceof Map<?, ?>) {
                Map<?, ?> map = (Map<?, ?>) container;
                List<Object> items = new ArrayList<>();
                synchronized (map) {
                    int taken = 0;
                    for (Object v : map.values()) {
                        if (++taken > MAX_CONTAINER_ELEMENTS) {
                            break;
                        }
                        if (v != null) {
                            items.add(v);
                        }
                    }
                }
                return items;
            }
            SparseArrayAccessor acc = findSparseArrayAccessor(container.getClass());
            if (acc != null) {
                List<Object> items = new ArrayList<>();
                synchronized (container) {
                    Object sizeObj = acc.sizeMethod.invoke(container);
                    int n = sizeObj instanceof Number
                            ? Math.min(((Number) sizeObj).intValue(), MAX_CONTAINER_ELEMENTS)
                            : 0;
                    for (int i = 0; i < n; i++) {
                        Object v = acc.valueAtMethod.invoke(container, i);
                        if (v != null) {
                            items.add(v);
                        }
                    }
                }
                return items;
            }
        } catch (Throwable ignored) {
        }
        return Collections.emptyList();
    }

    private static boolean isContainerObject(Object val) {
        if (val == null) {
            return false;
        }
        if (val instanceof SparseArray<?> || val instanceof Collection<?> || val instanceof Map<?, ?>) {
            return true;
        }
        return findSparseArrayAccessor(val.getClass()) != null;
    }

    private static boolean isPotentialContainerClass(Class<?> cls) {
        if (cls == null) {
            return false;
        }
        return cls == Object.class
                || SparseArray.class.isAssignableFrom(cls)
                || Collection.class.isAssignableFrom(cls)
                || Map.class.isAssignableFrom(cls)
                || cls.getSimpleName().contains("SparseArray");
    }

    private static boolean isNonTraversableHolder(Object val) {
        if (val == null) {
            return true;
        }
        Class<?> cls = val.getClass();
        if (cls.isPrimitive() || cls.isArray() || cls.isEnum()
                || cls == String.class || cls == Class.class || val instanceof ClassLoader) {
            return true;
        }
        String cn = cls.getName();
        return isFrameworkClass(cn) || isRenderingLayerClassName(cn);
    }

    private static boolean isAttachableSubContext(Object obj) {
        if (obj == null) {
            return false;
        }
        Class<?> cls = obj.getClass();
        if (cls == String.class || cls.isPrimitive() || cls.isArray() || cls.isEnum()) {
            return false;
        }
        String cn = cls.getName();
        if (isFrameworkClass(cn) || isRenderingLayerClassName(cn)) {
            return false;
        }
        if (findJsContextMethods(cls) == null) {
            return false;
        }
        return !isRuntimeDestroyed(obj);
    }

    private static Field[] getCachedInstanceFields(Class<?> cls) {
        if (cls == null) {
            return EMPTY_FIELDS;
        }
        Field[] cached = INSTANCE_FIELDS_CACHE.get(cls);
        if (cached != null) {
            return cached;
        }
        List<Field> fields = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            if (isFrameworkClass(c.getName())) {
                continue;
            }
            try {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) {
                        continue;
                    }
                    Class<?> ft = f.getType();
                    if (ft.isPrimitive() || ft.isArray() || ft.isEnum()
                            || ft == String.class || ft == Class.class) {
                        continue;
                    }
                    if (isFrameworkClass(ft.getName()) && !isPotentialContainerClass(ft)) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        fields.add(f);
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        Field[] arr = fields.isEmpty() ? EMPTY_FIELDS : fields.toArray(new Field[0]);
        INSTANCE_FIELDS_CACHE.putIfAbsent(cls, arr);
        return arr;
    }

    private static Method[] getCachedListGetterMethods(Class<?> cls) {
        if (cls == null) {
            return EMPTY_METHODS;
        }
        Method[] cached = LIST_GETTER_METHODS_CACHE.get(cls);
        if (cached != null) {
            return cached;
        }
        List<Method> methods = new ArrayList<>();
        Set<String> seenSigs = new HashSet<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            if (isFrameworkClass(c.getName())) {
                continue;
            }
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) {
                        continue;
                    }
                    Class<?> rt = m.getReturnType();
                    if (!List.class.isAssignableFrom(rt) && !Collection.class.isAssignableFrom(rt)) {
                        continue;
                    }
                    Class<?>[] pt = m.getParameterTypes();
                    if (!(pt.length == 0
                            || (pt.length == 1 && (pt[0] == boolean.class || pt[0] == Boolean.class)))) {
                        continue;
                    }
                    if (isUnsafeFallbackMethodName(m.getName())) {
                        continue;
                    }
                    String sig = m.getName() + "#" + pt.length;
                    if (!seenSigs.add(sig)) {
                        continue;
                    }
                    try {
                        m.setAccessible(true);
                        methods.add(m);
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        Method[] arr = methods.isEmpty() ? EMPTY_METHODS : methods.toArray(new Method[0]);
        LIST_GETTER_METHODS_CACHE.putIfAbsent(cls, arr);
        return arr;
    }

    private static boolean isUnsafeFallbackMethodName(String name) {
        if (name == null || name.isEmpty()) {
            return true;
        }
        String lower = name.toLowerCase(Locale.US);
        return lower.startsWith("create")
                || lower.startsWith("new")
                || lower.startsWith("add")
                || lower.startsWith("put")
                || lower.startsWith("remove")
                || lower.startsWith("delete")
                || lower.startsWith("clear")
                || lower.startsWith("destroy")
                || lower.startsWith("release")
                || lower.startsWith("reset")
                || lower.startsWith("init")
                || lower.startsWith("start")
                || lower.startsWith("stop")
                || lower.startsWith("pause")
                || lower.startsWith("resume")
                || lower.startsWith("eval")
                || lower.startsWith("exec")
                || lower.startsWith("run")
                || lower.startsWith("post")
                || lower.startsWith("dispatch")
                || lower.startsWith("notify")
                || lower.startsWith("flush")
                || lower.startsWith("close")
                || lower.startsWith("set")
                || lower.startsWith("register")
                || lower.startsWith("unregister")
                || lower.startsWith("load")
                || lower.startsWith("unload")
                || lower.startsWith("alloc")
                || lower.startsWith("free")
                || lower.startsWith("clone")
                || lower.startsWith("copy");
    }

    private static SparseArrayAccessor findSparseArrayAccessor(Class<?> cls) {
        if (cls == null) {
            return null;
        }
        SparseArrayAccessor cached = SPARSE_ARRAY_ACCESSOR_CACHE.get(cls);
        if (cached != null) {
            return cached == SparseArrayAccessor.NONE ? null : cached;
        }
        if (!cls.getSimpleName().contains("SparseArray")) {
            SPARSE_ARRAY_ACCESSOR_CACHE.putIfAbsent(cls, SparseArrayAccessor.NONE);
            return null;
        }
        Method sizeMethod = AppRuntimeContext.findMethodOrNull(cls, "size");
        Method valueAtMethod = AppRuntimeContext.findMethodOrNull(cls, "valueAt", int.class);
        if (sizeMethod != null && valueAtMethod != null
                && (sizeMethod.getReturnType() == int.class || sizeMethod.getReturnType() == Integer.class)
                && valueAtMethod.getReturnType() != void.class) {
            SparseArrayAccessor acc = new SparseArrayAccessor(sizeMethod, valueAtMethod);
            SPARSE_ARRAY_ACCESSOR_CACHE.putIfAbsent(cls, acc);
            return acc;
        }
        SPARSE_ARRAY_ACCESSOR_CACHE.putIfAbsent(cls, SparseArrayAccessor.NONE);
        return null;
    }

    private static JsContextMethods findJsContextMethods(Class<?> cls) {
        if (cls == null) {
            return null;
        }
        JsContextMethods cached = JS_METHODS_CACHE.get(cls);
        if (cached != null) {
            return cached == JsContextMethods.NONE ? null : cached;
        }
        Method addMethod = findAddJavascriptInterfaceMethod(cls);
        Method evalMethod = findEvaluateJavascriptMethod(cls);
        if (addMethod != null && evalMethod != null) {
            JsContextMethods resolved = new JsContextMethods(addMethod, evalMethod);
            JS_METHODS_CACHE.putIfAbsent(cls, resolved);
            return resolved;
        }
        JS_METHODS_CACHE.putIfAbsent(cls, JsContextMethods.NONE);
        return null;
    }

    private static Object readFieldQuietly(Field f, Object owner) {
        try {
            return f.get(owner);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isFrameworkClass(String name) {
        return name == null
                || name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("android.")
                || name.startsWith("androidx.")
                || name.startsWith("kotlin.")
                || name.startsWith("kotlinx.")
                || name.startsWith("dalvik.")
                || name.startsWith("sun.")
                || name.startsWith("com.sun.")
                || name.startsWith("com.android.")
                || name.startsWith("org.json.");
    }

    private static SubAppInfo resolveIdentitySafely(IdentityResolver resolver, Object liveComponent) {
        if (resolver != null) {
            try {
                SubAppInfo resolved = resolver.resolve(liveComponent);
                if (resolved != null) {
                    return resolved;
                }
            } catch (Throwable ignored) {
            }
        }
        return new SubAppInfo("", "");
    }

    private static boolean isRuntimeDestroyed(Object jsRuntime) {
        Object destroyed = AppRuntimeContext.invokeNoArg(jsRuntime, "isDestroyed");
        if (Boolean.TRUE.equals(destroyed)) {
            return true;
        }
        Object released = AppRuntimeContext.invokeNoArg(jsRuntime, "isReleased");
        return Boolean.TRUE.equals(released);
    }

    private static Method findAddJavascriptInterfaceMethod(Class<?> cls) {
        Method exact = AppRuntimeContext.findMethodOrNull(cls, "addJavascriptInterface", Object.class, String.class);
        if (exact != null) {
            return exact;
        }
        try {
            for (Method m : cls.getMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) {
                    continue;
                }
                if ("addJavascriptInterface".equals(m.getName())) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 2 && pt[0] == Object.class && pt[1] == String.class) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Method findEvaluateJavascriptMethod(Class<?> cls) {
        Method exact = AppRuntimeContext.findMethodOrNull(cls, "evaluateJavascript", String.class, ValueCallback.class);
        if (exact != null) {
            return exact;
        }
        try {
            for (Method m : cls.getMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) {
                    continue;
                }
                if ("evaluateJavascript".equals(m.getName())) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 2 && pt[0] == String.class
                            && (pt[1] == ValueCallback.class || pt[1].isAssignableFrom(ValueCallback.class))) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String normalizeEvalResult(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    private static boolean isExplicitOkErrMsg(String errMsg) {
        if (errMsg == null || errMsg.isEmpty()) {
            return false;
        }
        String lower = errMsg.trim().toLowerCase(Locale.US);
        return "ok".equals(lower) || lower.endsWith(":ok");
    }

    private static JSONObject parseJsonQuietly(String s) {
        if (s == null) {
            return null;
        }
        String trimmed = s.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return null;
        }
        try {
            return new JSONObject(trimmed);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String optNonNullString(JSONObject obj, String key) {
        if (obj == null || key == null || obj.isNull(key)) {
            return "";
        }
        Object val = obj.opt(key);
        if (val == null || val == JSONObject.NULL) {
            return "";
        }
        String s = String.valueOf(val).trim();
        return "null".equalsIgnoreCase(s) ? "" : s;
    }

    private static String extractBodyString(Object raw) {
        if (raw == null || raw == JSONObject.NULL) {
            return "";
        }
        return String.valueOf(raw);
    }

    private static Map<String, String> extractHeadersFromJson(Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw instanceof JSONObject) {
            JSONObject obj = (JSONObject) raw;
            Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = obj.opt(k);
                if (k != null && !k.isEmpty() && v != null && v != JSONObject.NULL) {
                    out.put(k, String.valueOf(v));
                }
            }
        } else if (raw instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
        }
        return out;
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String key) {
        if (headers == null || headers.isEmpty()) {
            return "";
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key) && e.getValue() != null) {
                return e.getValue();
            }
        }
        return "";
    }

    private static String truncateLog(String msg, int maxLen) {
        if (msg == null) {
            return "";
        }
        if (msg.length() <= maxLen) {
            return msg;
        }
        return msg.substring(0, maxLen) + "...";
    }
}
