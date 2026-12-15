package com.aha.zygisk.page;

import android.webkit.ValueCallback;

import com.aha.zygisk.GenericJsBridgeAndWeChatAppBrandTest;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline test doubles located in a {@code .page.} package to mirror WeChat 8.0.79 rendering-layer
 * page components ({@code com.tencent.mm.plugin.appbrand.page.n7}) and WebView JS wrappers
 * ({@code com.tencent.mm.plugin.appbrand.page.ed}).
 */
public final class FakeAppBrandPageDoubles {

    private FakeAppBrandPageDoubles() {}

    public static final class FakePageWebViewRuntimeEd {
        private final AtomicInteger addInterfaceCalls = new AtomicInteger(0);
        private final AtomicInteger evaluateCalls = new AtomicInteger(0);

        public boolean isDestroyed() {
            return false;
        }

        public void addJavascriptInterface(Object obj, String name) {
            addInterfaceCalls.incrementAndGet();
        }

        public void evaluateJavascript(String script, ValueCallback<String> callback) {
            evaluateCalls.incrementAndGet();
            if (callback != null) {
                callback.onReceiveValue("\"no-bridge\"");
            }
        }

        public int getAddInterfaceCalls() {
            return addInterfaceCalls.get();
        }

        public int getEvaluateCalls() {
            return evaluateCalls.get();
        }
    }

    public static final class FakePageComponentN7 {
        private final String appId;
        private final GenericJsBridgeAndWeChatAppBrandTest.ObfRuntimeContainerHost runtime;
        private GenericJsBridgeAndWeChatAppBrandTest.ObfInterceptorK interceptor;
        private final Object jsRuntime;

        public FakePageComponentN7(
                String appId,
                GenericJsBridgeAndWeChatAppBrandTest.ObfRuntimeContainerHost runtime,
                Object jsRuntime
        ) {
            this.appId = appId;
            this.runtime = runtime;
            this.jsRuntime = jsRuntime;
        }

        public String getAppId() {
            return appId;
        }

        public GenericJsBridgeAndWeChatAppBrandTest.ObfRuntimeContainerHost getRuntime() {
            return runtime;
        }

        public GenericJsBridgeAndWeChatAppBrandTest.ObfInterceptorK getInterceptor() {
            return interceptor;
        }

        public void setInterceptor(GenericJsBridgeAndWeChatAppBrandTest.ObfInterceptorK interceptor) {
            this.interceptor = interceptor;
        }

        public Object getJsRuntime() {
            return jsRuntime;
        }

        public boolean invokeJsApi(
                GenericJsBridgeAndWeChatAppBrandTest.ObfJsApiL0 api,
                String dataJson,
                int cbId,
                String syncRetJson,
                GenericJsBridgeAndWeChatAppBrandTest.ObfProceedCbJ proceedCb
        ) {
            GenericJsBridgeAndWeChatAppBrandTest.ObfInterceptorK cur = this.interceptor;
            if (cur != null && cur.c(api, dataJson, "", cbId, proceedCb)) {
                return true;
            }
            if (cur != null) {
                cur.a(api, dataJson, "", cbId, syncRetJson);
            }
            return false;
        }
    }
}
