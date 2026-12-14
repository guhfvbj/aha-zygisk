package com.protohub.zygisk.probe.tls;

import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.Security;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

/**
 * Delegating {@link SSLContextSpi} that resolves the next real JSSE provider (for example Android
 * Conscrypt {@code AndroidOpenSSL} or JVM {@code SunJSSE}) with explicit recursion protection and
 * wraps only {@link #engineGetSocketFactory()} in {@link ObservingSSLSocketFactory}.
 */
public final class ObservingSSLContextSpi extends SSLContextSpi {

    private static final ThreadLocal<Boolean> RESOLVING_DELEGATE = new ThreadLocal<>();

    private final SSLContext delegateContext;
    private final ObservingSSLSocketFactory.ObserverFactory observerFactory;

    public ObservingSSLContextSpi(
            String algorithm,
            ObservingSSLSocketFactory.ObserverFactory observerFactory
    ) throws NoSuchAlgorithmException {
        this.delegateContext = resolveDelegateContext(algorithm);
        this.observerFactory = observerFactory;
    }

    private static SSLContext resolveDelegateContext(String algorithm) throws NoSuchAlgorithmException {
        if (Boolean.TRUE.equals(RESOLVING_DELEGATE.get())) {
            throw new NoSuchAlgorithmException("Recursive SSLContext resolution for " + algorithm);
        }
        RESOLVING_DELEGATE.set(Boolean.TRUE);
        try {
            Provider[] providers = Security.getProviders();
            if (providers != null) {
                // First pass: exact algorithm match on any non-ProtoHub provider
                for (Provider p : providers) {
                    if (isSelfProvider(p)) continue;
                    if (p.getService("SSLContext", algorithm) != null) {
                        try {
                            return SSLContext.getInstance(algorithm, p);
                        } catch (Throwable ignored) {
                        }
                    }
                }
                // Second pass: fallback to "TLS" on any non-ProtoHub provider
                if (!"TLS".equals(algorithm)) {
                    for (Provider p : providers) {
                        if (isSelfProvider(p)) continue;
                        if (p.getService("SSLContext", "TLS") != null) {
                            try {
                                return SSLContext.getInstance("TLS", p);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            }
            throw new NoSuchAlgorithmException("No delegate SSLContext provider available for " + algorithm);
        } finally {
            RESOLVING_DELEGATE.remove();
        }
    }

    private static boolean isSelfProvider(Provider p) {
        return p == null
                || p instanceof ProtoHubJsseProvider
                || ProtoHubJsseProvider.PROVIDER_NAME.equals(p.getName());
    }

    public SSLContext getDelegateContext() {
        return delegateContext;
    }

    @Override
    protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom sr) throws KeyManagementException {
        delegateContext.init(km, tm, sr);
    }

    @Override
    protected SSLSocketFactory engineGetSocketFactory() {
        return ObservingSSLSocketFactory.wrap(delegateContext.getSocketFactory(), observerFactory);
    }

    @Override
    protected SSLServerSocketFactory engineGetServerSocketFactory() {
        return delegateContext.getServerSocketFactory();
    }

    @Override
    protected SSLEngine engineCreateSSLEngine() {
        return delegateContext.createSSLEngine();
    }

    @Override
    protected SSLEngine engineCreateSSLEngine(String host, int port) {
        return delegateContext.createSSLEngine(host, port);
    }

    @Override
    protected SSLSessionContext engineGetServerSessionContext() {
        return delegateContext.getServerSessionContext();
    }

    @Override
    protected SSLSessionContext engineGetClientSessionContext() {
        return delegateContext.getClientSessionContext();
    }

    @Override
    protected SSLParameters engineGetDefaultSSLParameters() {
        return delegateContext.getDefaultSSLParameters();
    }

    @Override
    protected SSLParameters engineGetSupportedSSLParameters() {
        return delegateContext.getSupportedSSLParameters();
    }
}
