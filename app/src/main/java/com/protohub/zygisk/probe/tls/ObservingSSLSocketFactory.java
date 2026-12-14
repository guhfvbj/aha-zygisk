package com.protohub.zygisk.probe.tls;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Delegating {@link SSLSocketFactory} wrapper that returns {@link ObservingSSLSocket} instances
 * for every created {@link SSLSocket} without modifying TLS handshakes, cipher suites, or
 * certificate verification.
 */
public final class ObservingSSLSocketFactory extends SSLSocketFactory {

    @FunctionalInterface
    public interface ObserverFactory {
        TlsStreamObserver create(String peerHost, int peerPort);
    }

    private final SSLSocketFactory delegate;
    private final ObserverFactory observerFactory;

    public ObservingSSLSocketFactory(SSLSocketFactory delegate, ObserverFactory observerFactory) {
        this.delegate = delegate;
        this.observerFactory = observerFactory;
    }

    public static SSLSocketFactory wrap(SSLSocketFactory delegate, ObserverFactory observerFactory) {
        if (delegate == null || delegate instanceof ObservingSSLSocketFactory) {
            return delegate;
        }
        return new ObservingSSLSocketFactory(delegate, observerFactory);
    }

    public SSLSocketFactory getDelegate() {
        return delegate;
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket() throws IOException {
        return wrapSocket(delegate.createSocket(), "", -1);
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
        return wrapSocket(delegate.createSocket(s, host, port, autoClose), host, port);
    }

    public Socket createSocket(Socket s, InputStream consumed, boolean autoClose) throws IOException {
        String host = (s != null && s.getInetAddress() != null) ? s.getInetAddress().getHostName() : "";
        int port = s != null ? s.getPort() : -1;
        try {
            java.lang.reflect.Method m = delegate.getClass().getMethod(
                    "createSocket", Socket.class, InputStream.class, boolean.class);
            Object created = m.invoke(delegate, s, consumed, autoClose);
            if (created instanceof Socket) {
                return wrapSocket((Socket) created, host, port);
            }
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException("createSocket(Socket, InputStream, boolean) failed", cause);
        } catch (ReflectiveOperationException e) {
            throw new UnsupportedOperationException("Delegate SSLSocketFactory does not support consumed InputStream", e);
        }
        return wrapSocket(delegate.createSocket(s, host, port, autoClose), host, port);
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException, UnknownHostException {
        return wrapSocket(delegate.createSocket(host, port), host, port);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
            throws IOException, UnknownHostException {
        return wrapSocket(delegate.createSocket(host, port, localHost, localPort), host, port);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        String hostName = host != null ? host.getHostName() : "";
        return wrapSocket(delegate.createSocket(host, port), hostName, port);
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
            throws IOException {
        String hostName = address != null ? address.getHostName() : "";
        return wrapSocket(delegate.createSocket(address, port, localAddress, localPort), hostName, port);
    }

    private Socket wrapSocket(Socket raw, String host, int port) {
        if (!(raw instanceof SSLSocket) || raw instanceof ObservingSSLSocket) {
            return raw;
        }
        try {
            String effectiveHost = host;
            int effectivePort = port;
            if ((effectiveHost == null || effectiveHost.isEmpty()) && raw.getInetAddress() != null) {
                effectiveHost = raw.getInetAddress().getHostName();
            }
            if (effectivePort <= 0 && raw.getPort() > 0) {
                effectivePort = raw.getPort();
            }
            TlsStreamObserver observer = observerFactory != null
                    ? observerFactory.create(effectiveHost, effectivePort)
                    : null;
            if (observer == null) {
                return raw;
            }
            return new ObservingSSLSocket((SSLSocket) raw, observer);
        } catch (Throwable ignored) {
            // Fail open: always return the real SSLSocket untouched
            return raw;
        }
    }
}
