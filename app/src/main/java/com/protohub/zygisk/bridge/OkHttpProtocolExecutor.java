package com.protohub.zygisk.bridge;

import com.protohub.zygisk.runtime.AppRuntimeContext;

import java.lang.reflect.Method;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-Java reflection executor that dispatches {@link ProtocolRequest} through a live
 * {@code OkHttpClient} instance obtained from {@link HostClientRegistry}.
 *
 * <p>Resolves Request/Builder/MediaType/RequestBody relative to the host client's own package and
 * {@link ClassLoader} so it works against both standard {@code okhttp3.*} classes and simulated
 * test doubles.
 */
public final class OkHttpProtocolExecutor implements HostProtocolExecutor {

    private static final String NAME = "okhttp-executor";

    @Override
    public boolean supports(HostClientRegistry.ClientType clientType) {
        return clientType == HostClientRegistry.ClientType.OKHTTP;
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
        if (request.url.isEmpty()) {
            return ProtocolResponse.failure(NAME, "missing-url", 0L);
        }

        Object client = registry.resolveBestClientForUrl(
                HostClientRegistry.ClientType.OKHTTP,
                request.clientTag,
                request.url
        );
        if (client == null) {
            return ProtocolResponse.failure(NAME, "no-live-okhttp-client", elapsedMs(startNs));
        }

        Object response = null;
        try {
            ClassLoader cl = client.getClass().getClassLoader();
            if (cl == null && context != null) {
                cl = context.getClassLoader();
            }
            String pkgPrefix = resolvePackagePrefix(client.getClass());

            Class<?> requestCls = resolveSiblingClass(cl, pkgPrefix, "Request", "okhttp3.Request");
            Class<?> builderCls = resolveSiblingClass(cl, pkgPrefix, "Request$Builder", "okhttp3.Request$Builder");
            if (requestCls == null || builderCls == null) {
                return ProtocolResponse.failure(NAME, "okhttp-request-builder-not-found", elapsedMs(startNs));
            }

            Object builder = builderCls.getDeclaredConstructor().newInstance();
            String finalUrl = appendQueryParams(request.url, request.queryParams);
            Method urlMid = AppRuntimeContext.findMethodOrNull(builderCls, "url", String.class);
            if (urlMid == null) {
                return ProtocolResponse.failure(NAME, "builder-url-method-missing", elapsedMs(startNs));
            }
            urlMid.invoke(builder, finalUrl);

            Method headerMid = AppRuntimeContext.findMethodOrNull(builderCls, "header", String.class, String.class);
            if (headerMid == null) {
                headerMid = AppRuntimeContext.findMethodOrNull(builderCls, "addHeader", String.class, String.class);
            }
            if (headerMid != null) {
                for (Map.Entry<String, String> h : request.headers.entrySet()) {
                    headerMid.invoke(builder, h.getKey(), h.getValue());
                }
            }

            Class<?> requestBodyCls = resolveSiblingClass(cl, pkgPrefix, "RequestBody", "okhttp3.RequestBody");
            Object bodyObj = null;
            if (requiresOrHasBody(request.method, request.body) && requestBodyCls != null) {
                bodyObj = buildRequestBody(cl, pkgPrefix, requestBodyCls, request.contentType, request.body);
            }

            Method methodMid = requestBodyCls != null
                    ? AppRuntimeContext.findMethodOrNull(builderCls, "method", String.class, requestBodyCls)
                    : null;
            if (methodMid != null) {
                methodMid.invoke(builder, request.method, bodyObj);
            } else if ("POST".equalsIgnoreCase(request.method) && bodyObj != null && requestBodyCls != null) {
                Method postMid = AppRuntimeContext.findMethodOrNull(builderCls, "post", requestBodyCls);
                if (postMid != null) {
                    postMid.invoke(builder, bodyObj);
                }
            }

            Method buildMid = AppRuntimeContext.findMethodOrNull(builderCls, "build");
            if (buildMid == null) {
                return ProtocolResponse.failure(NAME, "builder-build-method-missing", elapsedMs(startNs));
            }
            Object okRequest = buildMid.invoke(builder);

            Method newCallMid = AppRuntimeContext.findMethodOrNull(client.getClass(), "newCall", requestCls);
            if (newCallMid == null) {
                return ProtocolResponse.failure(NAME, "client-newCall-method-missing", elapsedMs(startNs));
            }
            Object call = newCallMid.invoke(client, okRequest);
            if (call == null) {
                return ProtocolResponse.failure(NAME, "client-newCall-returned-null", elapsedMs(startNs));
            }

            response = AppRuntimeContext.invokeNoArg(call, "execute");
            if (response == null) {
                return ProtocolResponse.failure(NAME, "call-execute-returned-null", elapsedMs(startNs));
            }

            int code = extractInt(response, "code");
            Map<String, String> respHeaders = extractHeaders(response);
            String respBody = extractResponseBody(response);

            return ProtocolResponse.builder()
                    .success(code >= 200 && code < 300)
                    .statusCode(code)
                    .headers(respHeaders)
                    .body(respBody)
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
        } finally {
            closeQuietly(response);
        }
    }

    private static boolean requiresOrHasBody(String method, String body) {
        if (body != null && !body.isEmpty()) {
            return true;
        }
        return "POST".equalsIgnoreCase(method)
                || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method);
    }

    private static Object buildRequestBody(
            ClassLoader cl,
            String pkgPrefix,
            Class<?> requestBodyCls,
            String contentType,
            String body
    ) throws Exception {
        Class<?> mediaTypeCls = resolveSiblingClass(cl, pkgPrefix, "MediaType", "okhttp3.MediaType");
        Object mediaType = null;
        if (mediaTypeCls != null && contentType != null && !contentType.isEmpty()) {
            Method parseMid = AppRuntimeContext.findMethodOrNull(mediaTypeCls, "parse", String.class);
            if (parseMid == null) {
                parseMid = AppRuntimeContext.findMethodOrNull(mediaTypeCls, "get", String.class);
            }
            if (parseMid != null) {
                mediaType = parseMid.invoke(null, contentType);
            }
        }
        String safeBody = body != null ? body : "";
        if (mediaTypeCls != null) {
            // OkHttp 3 style: RequestBody.create(MediaType, String)
            Method createV3 = AppRuntimeContext.findMethodOrNull(requestBodyCls, "create", mediaTypeCls, String.class);
            if (createV3 != null) {
                return createV3.invoke(null, mediaType, safeBody);
            }
            // OkHttp 4 style: RequestBody.create(String, MediaType)
            Method createV4 = AppRuntimeContext.findMethodOrNull(requestBodyCls, "create", String.class, mediaTypeCls);
            if (createV4 != null) {
                return createV4.invoke(null, safeBody, mediaType);
            }
        }
        Method createString = AppRuntimeContext.findMethodOrNull(requestBodyCls, "create", String.class);
        if (createString != null) {
            return createString.invoke(null, safeBody);
        }
        return null;
    }

    private static String extractResponseBody(Object response) {
        Object bodyObj = AppRuntimeContext.invokeNoArg(response, "body");
        if (bodyObj == null) {
            return "";
        }
        Object str = AppRuntimeContext.invokeNoArg(bodyObj, "string");
        return str instanceof String ? (String) str : "";
    }

    private static Map<String, String> extractHeaders(Object response) {
        Map<String, String> out = new LinkedHashMap<>();
        Object headersObj = AppRuntimeContext.invokeNoArg(response, "headers");
        if (headersObj == null) {
            return out;
        }
        if (headersObj instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) headersObj).entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
            return out;
        }
        Object sizeObj = AppRuntimeContext.invokeNoArg(headersObj, "size");
        if (sizeObj instanceof Integer) {
            int size = (Integer) sizeObj;
            Method nameMid = AppRuntimeContext.findMethodOrNull(headersObj.getClass(), "name", int.class);
            Method valMid = AppRuntimeContext.findMethodOrNull(headersObj.getClass(), "value", int.class);
            if (nameMid != null && valMid != null) {
                for (int i = 0; i < size; i++) {
                    try {
                        Object k = nameMid.invoke(headersObj, i);
                        Object v = valMid.invoke(headersObj, i);
                        if (k != null && v != null) {
                            String ks = String.valueOf(k);
                            String vs = String.valueOf(v);
                            if ("set-cookie".equalsIgnoreCase(ks)) {
                                String prev = out.get(ks);
                                if (prev == null) {
                                    for (Map.Entry<String, String> existing : out.entrySet()) {
                                        if ("set-cookie".equalsIgnoreCase(existing.getKey())) {
                                            prev = existing.getValue();
                                            ks = existing.getKey();
                                            break;
                                        }
                                    }
                                }
                                out.put(ks, prev == null ? vs : (prev + "\n" + vs));
                            } else {
                                out.put(ks, vs);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return out;
    }

    private static int extractInt(Object target, String methodName) {
        Object val = AppRuntimeContext.invokeNoArg(target, methodName);
        return val instanceof Number ? ((Number) val).intValue() : 0;
    }

    private static void closeQuietly(Object response) {
        if (response == null) return;
        try {
            AppRuntimeContext.invokeNoArg(response, "close");
        } catch (Throwable ignored) {
        }
    }

    private static String resolvePackagePrefix(Class<?> clientCls) {
        String name = clientCls.getName();
        int dollar = name.lastIndexOf('$');
        if (dollar > 0) {
            return name.substring(0, dollar + 1);
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot + 1) : "";
    }

    private static Class<?> resolveSiblingClass(
            ClassLoader cl,
            String pkgPrefix,
            String simpleName,
            String standardName
    ) {
        Class<?> cls = AppRuntimeContext.findClassOrNull(pkgPrefix + simpleName, cl);
        if (cls != null) return cls;
        return AppRuntimeContext.findClassOrNull(standardName, cl);
    }

    private static String appendQueryParams(String url, Map<String, String> params) {
        if (params == null || params.isEmpty()) {
            return url;
        }
        StringBuilder sb = new StringBuilder(url);
        char sep = url.indexOf('?') >= 0 ? '&' : '?';
        for (Map.Entry<String, String> e : params.entrySet()) {
            sb.append(sep);
            sep = '&';
            sb.append(encodeUrl(e.getKey())).append('=').append(encodeUrl(e.getValue()));
        }
        return sb.toString();
    }

    private static String encodeUrl(String v) {
        if (v == null) return "";
        try {
            return URLEncoder.encode(v, StandardCharsets.UTF_8.name());
        } catch (Throwable ignored) {
            return v;
        }
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }
}
