package com.protohub.zygisk.bridge;

import com.protohub.zygisk.runtime.AppRuntimeContext;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java reflection executor that dispatches {@link ProtocolRequest} through a live
 * host MTOP client registered in {@link HostClientRegistry}.
 */
public final class MtopProtocolExecutor implements HostProtocolExecutor {

    private static final String NAME = "mtop-executor";

    @Override
    public boolean supports(HostClientRegistry.ClientType clientType) {
        return clientType == HostClientRegistry.ClientType.MTOP;
    }

    @Override
    public ProtocolResponse execute(
            ProtocolRequest request,
            HostClientRegistry registry,
            AppRuntimeContext context
    ) {
        long startNs = System.nanoTime();
        if (request == null || registry == null) {
            return ProtocolResponse.failure(NAME, "invalid-request-or-registry", 0L);
        }
        if (request.apiName.isEmpty()) {
            return ProtocolResponse.failure(NAME, "missing-api-name", 0L);
        }

        Object mtop = registry.getByTag(HostClientRegistry.ClientType.MTOP, request.clientTag);
        if (mtop == null) {
            return ProtocolResponse.failure(NAME, "no-live-mtop-client", elapsedMs(startNs));
        }

        try {
            ClassLoader cl = mtop.getClass().getClassLoader();
            if (cl == null && context != null) {
                cl = context.getClassLoader();
            }
            String pkgPrefix = resolveEnclosingPrefix(mtop.getClass());

            Class<?> mtopReqCls = resolveClass(cl, pkgPrefix + "MtopRequest", "mtopsdk.mtop.domain.MtopRequest");
            if (mtopReqCls == null) {
                return ProtocolResponse.failure(NAME, "mtop-request-class-not-found", elapsedMs(startNs));
            }
            Object mtopReq = mtopReqCls.getDeclaredConstructor().newInstance();
            AppRuntimeContext.invokeOneArg(mtopReq, "setApiName", String.class, request.apiName);
            AppRuntimeContext.invokeOneArg(mtopReq, "setVersion", String.class, request.apiVersion);
            AppRuntimeContext.invokeOneArg(mtopReq, "setNeedEcode", boolean.class, request.needEcode);
            AppRuntimeContext.invokeOneArg(mtopReq, "setNeedSession", boolean.class, request.needSession);
            if (!request.body.isEmpty()) {
                AppRuntimeContext.invokeOneArg(mtopReq, "setData", String.class, request.body);
            }

            Object builder = buildMtopBuilder(cl, pkgPrefix, mtop, mtopReq);
            if (builder == null) {
                return ProtocolResponse.failure(NAME, "mtop-builder-creation-failed", elapsedMs(startNs));
            }
            if (!request.headers.isEmpty()) {
                Method hdrMid = AppRuntimeContext.findMethodOrNull(builder.getClass(), "headers", Map.class);
                if (hdrMid != null) {
                    hdrMid.invoke(builder, request.headers);
                }
            }

            Object response = AppRuntimeContext.invokeNoArg(builder, "syncRequest");
            if (response == null) {
                return ProtocolResponse.failure(NAME, "mtop-syncRequest-returned-null", elapsedMs(startNs));
            }

            int statusCode = extractInt(response, "getResponseCode", "responseCode");
            String retCode = extractString(response, "getRetCode", "retCode");
            String retMsg = extractString(response, "getRetMsg", "retMsg");
            Map<String, String> respHeaders = extractHeaderFields(response);
            String body = extractBody(response);

            boolean ok = "SUCCESS".equalsIgnoreCase(retCode) || (statusCode >= 200 && statusCode < 300 && retCode.isEmpty());
            return ProtocolResponse.builder()
                    .success(ok)
                    .statusCode(statusCode > 0 ? statusCode : (ok ? 200 : 0))
                    .retCode(retCode)
                    .retMessage(retMsg)
                    .headers(respHeaders)
                    .body(body)
                    .durationMs(elapsedMs(startNs))
                    .executedBy(NAME)
                    .build();
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            return ProtocolResponse.failure(
                    NAME,
                    cause.getClass().getSimpleName() + ": " + cause.getMessage(),
                    elapsedMs(startNs)
            );
        }
    }

    private static Object buildMtopBuilder(
            ClassLoader cl,
            String pkgPrefix,
            Object mtop,
            Object mtopReq
    ) throws Exception {
        // 1. Prefer MtopBusiness.build(Mtop, MtopRequest)
        Class<?> bizCls = resolveClass(cl, pkgPrefix + "MtopBusiness", "com.taobao.tao.remotebusiness.MtopBusiness");
        if (bizCls != null) {
            Method build2 = AppRuntimeContext.findMethodOrNull(bizCls, "build", mtop.getClass(), mtopReq.getClass());
            if (build2 != null) {
                return build2.invoke(null, mtop, mtopReq);
            }
            Method build3 = AppRuntimeContext.findMethodOrNull(bizCls, "build", mtop.getClass(), mtopReq.getClass(), String.class);
            if (build3 != null) {
                return build3.invoke(null, mtop, mtopReq, "");
            }
        }
        // 2. Fallback: mtop.build(MtopRequest, String ttid)
        Method mtopBuild = AppRuntimeContext.findMethodOrNull(mtop.getClass(), "build", mtopReq.getClass(), String.class);
        if (mtopBuild != null) {
            return mtopBuild.invoke(mtop, mtopReq, "");
        }
        Method mtopBuild1 = AppRuntimeContext.findMethodOrNull(mtop.getClass(), "build", mtopReq.getClass());
        if (mtopBuild1 != null) {
            return mtopBuild1.invoke(mtop, mtopReq);
        }
        return null;
    }

    private static String extractBody(Object response) {
        Object rawBytes = AppRuntimeContext.invokeNoArg(response, "getBytedata");
        if (rawBytes == null) {
            rawBytes = AppRuntimeContext.getFieldValue(response, "bytedata");
        }
        if (rawBytes instanceof byte[]) {
            return new String((byte[]) rawBytes, StandardCharsets.UTF_8);
        }
        Object jsonObj = AppRuntimeContext.invokeNoArg(response, "getDataJsonObject");
        if (jsonObj != null) {
            return jsonObj.toString();
        }
        return "";
    }

    private static Map<String, String> extractHeaderFields(Object response) {
        Map<String, String> out = new LinkedHashMap<>();
        Object raw = AppRuntimeContext.invokeNoArg(response, "getHeaderFields");
        if (raw == null) {
            raw = AppRuntimeContext.getFieldValue(response, "headerFields");
        }
        if (raw instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String key = String.valueOf(e.getKey());
                Object val = e.getValue();
                if (val instanceof List) {
                    List<?> list = (List<?>) val;
                    if (!list.isEmpty() && list.get(0) != null) {
                        out.put(key, String.valueOf(list.get(0)));
                    }
                } else {
                    out.put(key, String.valueOf(val));
                }
            }
        }
        return out;
    }

    private static int extractInt(Object target, String getter, String field) {
        Object val = AppRuntimeContext.invokeNoArg(target, getter);
        if (val == null) val = AppRuntimeContext.getFieldValue(target, field);
        return val instanceof Number ? ((Number) val).intValue() : 0;
    }

    private static String extractString(Object target, String getter, String field) {
        Object val = AppRuntimeContext.invokeNoArg(target, getter);
        if (val == null) val = AppRuntimeContext.getFieldValue(target, field);
        return val instanceof String ? (String) val : "";
    }

    private static String resolveEnclosingPrefix(Class<?> cls) {
        String name = cls.getName();
        int dollar = name.lastIndexOf('$');
        if (dollar > 0) {
            return name.substring(0, dollar + 1);
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot + 1) : "";
    }

    private static Class<?> resolveClass(ClassLoader cl, String localName, String standardName) {
        Class<?> cls = AppRuntimeContext.findClassOrNull(localName, cl);
        if (cls != null) return cls;
        return AppRuntimeContext.findClassOrNull(standardName, cl);
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }
}
