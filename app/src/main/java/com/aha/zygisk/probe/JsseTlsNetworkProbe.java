package com.aha.zygisk.probe;

import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.capture.PreciseRedundancySampler;
import com.aha.zygisk.probe.tls.ObservingSSLSocketFactory;
import com.aha.zygisk.probe.tls.AhaJsseProvider;
import com.aha.zygisk.probe.tls.TlsStreamObserver;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.RuntimeLogger;

import java.security.Provider;
import java.security.Security;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

/**
 * Plane-1 universal zero-ART-hook JSSE TLS observation probe.
 *
 * <p>Installs {@link AhaJsseProvider} at JCA priority 1 and wraps
 * {@link HttpsURLConnection#getDefaultSSLSocketFactory()} during early process boot
 * ({@code ZygiskEntry.onZygiskLoad()}) so every standard Java/Kotlin HTTPS client (OkHttp,
 * Retrofit, HttpURLConnection, HttpsURLConnection, Volley, Ktor, Glide, Coil, or ephemeral
 * per-request clients) is observed transparently regardless of obfuscation or packing.
 *
 * <p>Records emitted before {@link TrafficProbePlugin#onAttach} completes are held in a small
 * bounded ring buffer (max {@value #EARLY_BUFFER_CAPACITY}) and flushed immediately once the live
 * {@link CapturePipeline} binds.
 */
public final class JsseTlsNetworkProbe implements NetworkProbe {

    public static final int EARLY_BUFFER_CAPACITY = 64;

    private static final JsseTlsNetworkProbe INSTANCE = new JsseTlsNetworkProbe();

    private final AtomicBoolean installed = new AtomicBoolean(false);
    private final AtomicBoolean active = new AtomicBoolean(true);
    private final Object bufferLock = new Object();
    private final ArrayDeque<CaptureRecord> earlyBuffer = new ArrayDeque<>(EARLY_BUFFER_CAPACITY);

    private final AtomicLong totalCaptured = new AtomicLong(0L);
    private final AtomicLong totalSuppressed = new AtomicLong(0L);
    private final AtomicLong totalEarlyBodySkips = new AtomicLong(0L);

    private volatile String processName = "";
    private volatile String packageName = "";
    private volatile CapturePipeline livePipeline;
    private volatile BooleanSupplier hasClientProbesSupplier = () -> false;
    private volatile SSLSocketFactory originalDefaultHttpsFactory;

    private final TlsStreamObserver.StreamPolicy streamPolicy = new TlsStreamObserver.StreamPolicy() {
        @Override
        public boolean shouldBypassStream() {
            return shouldBypassNewSocket();
        }

        @Override
        public boolean isHeadersOnlyMode() {
            return JsseTlsNetworkProbe.this.isHeadersOnlyMode();
        }

        @Override
        public boolean shouldSkipEndpoint(String method, String url) {
            CapturePipeline p = livePipeline;
            return p != null && p.shouldSkipRequest(method, url);
        }

        @Override
        public boolean isBinaryAllowed(String method, String url, String contentType) {
            CapturePipeline p = livePipeline;
            return p != null && p.isBinaryPayloadAllowed(method, url, contentType);
        }

        @Override
        public void onAuthHeadersObserved(
                String url,
                Map<String, String> requestHeaders,
                Map<String, String> responseHeaders
        ) {
            CapturePipeline p = livePipeline;
            if (p != null) {
                p.observeAuthHeaders(url, requestHeaders, responseHeaders);
            }
        }

        @Override
        public void onEarlyBodySkipped() {
            totalEarlyBodySkips.incrementAndGet();
        }
    };

    private JsseTlsNetworkProbe() {}

    public static JsseTlsNetworkProbe getInstance() {
        return INSTANCE;
    }

    /**
     * Installs the priority-1 JSSE provider and wraps {@code HttpsURLConnection}'s default
     * {@link SSLSocketFactory}. Idempotent and strictly fail-open.
     */
    public static boolean installEarly(String processName) {
        return INSTANCE.installInternal(processName);
    }

    public boolean installInternal(String procName) {
        if (procName != null && !procName.isEmpty()) {
            this.processName = procName;
        }
        active.set(true);
        if (!installed.compareAndSet(false, true)) {
            return true;
        }
        try {
            Provider existing = Security.getProvider(AhaJsseProvider.PROVIDER_NAME);
            if (existing != null) {
                Security.removeProvider(AhaJsseProvider.PROVIDER_NAME);
            }
            AhaJsseProvider provider = new AhaJsseProvider(this::createStreamObserver);
            int pos = Security.insertProviderAt(provider, 1);

            try {
                SSLSocketFactory curDefault = HttpsURLConnection.getDefaultSSLSocketFactory();
                if (curDefault != null && !(curDefault instanceof ObservingSSLSocketFactory)) {
                    originalDefaultHttpsFactory = curDefault;
                    HttpsURLConnection.setDefaultSSLSocketFactory(
                            ObservingSSLSocketFactory.wrap(curDefault, this::createStreamObserver));
                }
            } catch (Throwable ignored) {
            }

            RuntimeLogger.i("JsseTlsNetworkProbe installed (providerPos=" + pos
                    + ", process=" + this.processName + ")");
            return true;
        } catch (Throwable t) {
            installed.set(false);
            RuntimeLogger.w("JsseTlsNetworkProbe early install skipped: " + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Removes the JSSE provider and resets state (for JUnit test isolation).
     */
    public void uninstallForTest() {
        try {
            Security.removeProvider(AhaJsseProvider.PROVIDER_NAME);
        } catch (Throwable ignored) {
        }
        try {
            if (originalDefaultHttpsFactory != null) {
                HttpsURLConnection.setDefaultSSLSocketFactory(originalDefaultHttpsFactory);
                originalDefaultHttpsFactory = null;
            }
        } catch (Throwable ignored) {
        }
        installed.set(false);
        active.set(true);
        livePipeline = null;
        hasClientProbesSupplier = () -> false;
        processName = "";
        packageName = "";
        totalCaptured.set(0L);
        totalSuppressed.set(0L);
        totalEarlyBodySkips.set(0L);
        synchronized (bufferLock) {
            earlyBuffer.clear();
        }
    }

    public void setClientRegistry(HostClientRegistry registry) {
        if (registry == null) {
            this.hasClientProbesSupplier = () -> false;
        } else {
            this.hasClientProbesSupplier = () -> registry.totalAliveCount() > 0;
        }
    }

    public void setHasClientProbesSupplier(BooleanSupplier supplier) {
        this.hasClientProbesSupplier = supplier != null ? supplier : () -> false;
    }

    public boolean shouldBypassNewSocket() {
        CapturePipeline p = this.livePipeline;
        if (p == null || !p.isAuthOnlyMode()) {
            return false;
        }
        try {
            return hasClientProbesSupplier.getAsBoolean();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean isHeadersOnlyMode() {
        CapturePipeline p = this.livePipeline;
        if (p == null || !p.isAuthOnlyMode()) {
            return false;
        }
        try {
            return !hasClientProbesSupplier.getAsBoolean();
        } catch (Throwable ignored) {
            return true;
        }
    }

    public TlsStreamObserver createStreamObserver(String peerHost, int peerPort) {
        if (!active.get() || shouldBypassNewSocket()) {
            return null;
        }
        return new TlsStreamObserver(
                peerHost,
                peerPort,
                true,
                this::onStreamRecord,
                totalSuppressed::incrementAndGet,
                streamPolicy
        );
    }

    /**
     * Binds the live {@link CapturePipeline} and flushes any startup records captured before
     * {@link TrafficProbePlugin#onAttach} ran.
     */
    public int bindPipeline(AppRuntimeContext context, CapturePipeline pipeline) {
        if (context != null) {
            if (!context.getProcessName().isEmpty()) {
                this.processName = context.getProcessName();
            }
            if (!context.getPackageName().isEmpty()) {
                this.packageName = context.getPackageName();
            }
        }
        active.set(true);
        this.livePipeline = pipeline;
        if (pipeline == null) {
            return 0;
        }
        List<CaptureRecord> drained;
        synchronized (bufferLock) {
            if (earlyBuffer.isEmpty()) {
                return 0;
            }
            drained = new ArrayList<>(earlyBuffer);
            earlyBuffer.clear();
        }
        int flushed = 0;
        for (CaptureRecord rec : drained) {
            if (submitToPipeline(pipeline, rec)) {
                flushed++;
            }
        }
        return flushed;
    }

    public void unbindPipeline() {
        this.livePipeline = null;
        this.hasClientProbesSupplier = () -> false;
        this.active.set(false);
        synchronized (bufferLock) {
            earlyBuffer.clear();
        }
    }

    private void onStreamRecord(CaptureRecord raw) {
        if (raw == null || !active.get()) {
            return;
        }
        CapturePipeline p = this.livePipeline;
        if (p == null) {
            synchronized (bufferLock) {
                if (earlyBuffer.size() >= EARLY_BUFFER_CAPACITY) {
                    earlyBuffer.removeFirst();
                }
                earlyBuffer.addLast(raw);
            }
            return;
        }
        submitToPipeline(p, raw);
    }

    private boolean submitToPipeline(CapturePipeline p, CaptureRecord raw) {
        try {
            // Keep passive auth header snapshot fresh even if the endpoint is settled or skipped.
            p.observeAuthHeaders(raw.url, raw.requestHeaders, raw.responseHeaders);
            long reqLen = raw.requestBody != null ? raw.requestBody.length() : -1L;
            if (p.shouldSkipRequest(raw.method, raw.url, raw.requestContentType, reqLen)) {
                return false;
            }
            long respLen = raw.responseBody != null ? raw.responseBody.length() : -1L;
            if (p.shouldSkipResponse(raw.method, raw.url, raw.responseContentType, respLen)) {
                return false;
            }
            CaptureRecord enriched = raw.toBuilder()
                    .processName(raw.processName.isEmpty() ? this.processName : raw.processName)
                    .packageName(raw.packageName.isEmpty() ? this.packageName : raw.packageName)
                    .build();
            PreciseRedundancySampler.Decision decision = p.submit(enriched);
            if (decision != null && !decision.accepted
                    && decision.reason == PreciseRedundancySampler.Reason.DROP_CROSS_LAYER_DUP) {
                totalSuppressed.incrementAndGet();
                return false;
            }
            totalCaptured.incrementAndGet();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean isInstalled() {
        return installed.get();
    }

    public long getTotalCaptured() {
        return totalCaptured.get();
    }

    public long getTotalSuppressed() {
        return totalSuppressed.get();
    }

    public long getTotalEarlyBodySkips() {
        return totalEarlyBodySkips.get();
    }

    public String formatStatusSummary() {
        String state = !installed.get() ? "off"
                : (shouldBypassNewSocket() ? "passthrough"
                : (isHeadersOnlyMode() ? "headers-only" : "installed"));
        return state
                + "(captured=" + totalCaptured.get()
                + ",suppressed=" + totalSuppressed.get()
                + ",earlySkips=" + totalEarlyBodySkips.get() + ")";
    }

    @Override
    public String name() {
        return "jsse-tls";
    }

    @Override
    public AttachResult scanAndAttach(
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    ) {
        if (context != null) {
            installInternal(context.getProcessName());
        }
        setClientRegistry(registry);
        int flushed = bindPipeline(context, pipeline);
        return new AttachResult(installed.get() ? 1 : 0, flushed, formatStatusSummary());
    }
}
