package com.aha.zygisk.probe.jsbridge;

import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;

import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.RuntimeLogger;
import com.aha.zygisk.runtime.WeakIdentitySet;

import org.json.JSONObject;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Pure-Java zero-ART-hook observer for MiniApp V8 JS runtimes (such as WeChat 8.0.79
 * {@code com.tencent.mm.plugin.appbrand.jsruntime.s}/{@code h}/{@code b}).
 *
 * <p>Attaches a strictly read-only {@link JavascriptInterface} bridge ({@value #JS_BRIDGE_NAME})
 * via standard {@code addJavascriptInterface(Object, String)} and installs a fail-open,
 * idempotent JS observer via {@code evaluateJavascript(String, ValueCallback)} so requests that
 * go directly from V8 into native Cronet bindings (e.g. {@code libweapp_core.so}) are captured in
 * plaintext before leaving the JS layer.
 */
public final class AppBrandJsRuntimeObserver {

    public static final String JS_BRIDGE_NAME = "__ahaNetBridge";
    public static final int MAX_REQUEST_BODY_CHARS = 64 * 1024;
    public static final int MAX_RESPONSE_BODY_CHARS = 128 * 1024;
    public static final int MAX_DIAG_LOGS = 10;

    private static final int MAX_ATTACH_LOGS = 8;
    private static final int MAX_EVAL_ATTEMPTS = 4;
    private static final long RE_EVAL_COOLDOWN_MS = 1_500L;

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
            + "    var MAX_HEADERS = 128;\n"
            + "    var B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';\n"
            + "    var RETRY_DELAYS_MS = [200, 600, 1500];\n"
            + "    var DEDUP_WINDOW_MS = 2000;\n"
            + "    var activeLayerACount = {};\n"
            + "    var recentLayerAEmits = [];\n"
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
            + "    function extractErrorText(err) {\n"
            + "      if (err === null || err === undefined) return 'request:fail';\n"
            + "      try {\n"
            + "        if (typeof err === 'string') return err || 'request:fail';\n"
            + "        if (typeof err === 'object') {\n"
            + "          if (typeof err.errMsg === 'string' && err.errMsg) return err.errMsg;\n"
            + "          if (typeof err.message === 'string' && err.message) {\n"
            + "            return (err.name && err.name !== 'Error' ? err.name + ': ' : '') + err.message;\n"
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
            + "    function emitExchange(meta, res, failed, errObj) {\n"
            + "      try {\n"
            + "        if (!meta || !meta.url) return;\n"
            + "        if (meta.isLayerB && isCoveredByLayerA(meta.dedupKey)) return;\n"
            + "        var durationMs = Date.now() - meta.startMs;\n"
            + "        if (durationMs < 0) durationMs = 0;\n"
            + "        var statusCode = 0;\n"
            + "        var respHeaders = {};\n"
            + "        var respBody = { text: '', truncated: false };\n"
            + "        var errMsg = '';\n"
            + "        var errText = '';\n"
            + "        if (res && typeof res === 'object') {\n"
            + "          if (typeof res.statusCode === 'number') statusCode = res.statusCode;\n"
            + "          respHeaders = coerceHeaders(res.header || res.headers);\n"
            + "          respBody = serializeBody(res.data, MAX_RESP_CHARS);\n"
            + "          if (typeof res.errMsg === 'string') errMsg = res.errMsg;\n"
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
            + "      var nativeOk = false;\n"
            + "      if (ngObj && typeof ngObj.request === 'function' && isPlainNonConstructorFunction(ngObj.request)) {\n"
            + "        nativeOk = installPropertyWrapper(ngObj, 'request', 'native', true);\n"
            + "      }\n"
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
        int evalAttempts = 0;
        long lastEvalAtMs = 0L;
        volatile WeakReference<Object> latestComponentRef;
        final AtomicBoolean inFlight = new AtomicBoolean(false);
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
    private final WeakIdentitySet<Object> attachedRuntimes = new WeakIdentitySet<>();
    private final WeakIdentitySet<Object> installedRuntimes = new WeakIdentitySet<>();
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

    public int getAttachedRuntimeCount() {
        return attachedRuntimes.size();
    }

    public long getCapturedExchangeCount() {
        return capturedExchanges.get();
    }

    public int getDiagLogCount() {
        return diagLogCount.get();
    }

    public String formatDiagnosticsSuffix() {
        return "jsRuntimeAttached=" + getAttachedRuntimeCount()
                + "/jsCaptured=" + getCapturedExchangeCount();
    }

    /**
     * Ensures the V8 network observer bridge and JS wrapper are attached to {@code component}'s
     * {@code JsRuntime}. Idempotent, non-blocking, and strictly fail-open.
     *
     * @return {@code true} if a new {@code JsRuntime} instance had the bridge newly registered,
     *         {@code false} if already attached, incompatible, destroyed, or only re-evaluated.
     */
    public boolean ensureAttached(
            Object component,
            IdentityResolver identityResolver,
            JsBridgeAdapter.EventReporter reporter
    ) {
        if (component == null || reporter == null) {
            return false;
        }
        try {
            Object jsRuntime = AppRuntimeContext.invokeNoArg(component, "getJsRuntime");
            if (jsRuntime == null || isRuntimeDestroyed(jsRuntime)) {
                return false;
            }
            if (installedRuntimes.contains(jsRuntime)) {
                return false;
            }

            Class<?> rtClass = jsRuntime.getClass();
            Method addIfaceMethod = findAddJavascriptInterfaceMethod(rtClass);
            Method evalMethod = findEvaluateJavascriptMethod(rtClass);
            if (addIfaceMethod == null || evalMethod == null) {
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
                if (track.installed || track.terminalNoWx) {
                    if (track.installed) {
                        installedRuntimes.add(jsRuntime);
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
                    addIfaceMethod.invoke(jsRuntime, bridge, JS_BRIDGE_NAME);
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
                    evalMethod.invoke(jsRuntime, OBSERVER_SCRIPT, callback);
                    if (newlyRegistered) {
                        boolean keepAttached;
                        synchronized (tracksLock) {
                            keepAttached = track.bridgeRegistered && !track.terminalNoWx;
                        }
                        if (keepAttached) {
                            attachedRuntimes.add(jsRuntime);
                            if (attachLogCount.incrementAndGet() <= MAX_ATTACH_LOGS) {
                                SubAppInfo info = resolveIdentitySafely(identityResolver, component);
                                RuntimeLogger.i("AppBrandJsRuntimeObserver attached bridge=" + JS_BRIDGE_NAME
                                        + " component=" + component.getClass().getSimpleName()
                                        + " runtime=" + rtSimpleName
                                        + (info.appId.isEmpty() ? "" : " appId=" + info.appId));
                            }
                        }
                    }
                }
                synchronized (tracksLock) {
                    return newlyRegistered && track.bridgeRegistered && !track.terminalNoWx;
                }
            } finally {
                track.inFlight.set(false);
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void markRuntimeInstalled(Object jsRuntime) {
        if (jsRuntime != null) {
            attachedRuntimes.add(jsRuntime);
            installedRuntimes.add(jsRuntime);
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
                }
            } else if ("no-bridge".equals(status)) {
                synchronized (tracksLock) {
                    track.bridgeRegistered = false;
                }
                if (rt != null) {
                    attachedRuntimes.remove(rt);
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
            timestampMs = clockMs.getAsLong();
        }
        String source = optNonNullString(payload, "source");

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

        SubAppInfo subApp = resolveIdentitySafely(identityResolver, liveComponent);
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
