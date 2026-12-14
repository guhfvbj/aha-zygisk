package com.protohub.zygisk.probe.tls;

import com.protohub.zygisk.capture.CaptureObservationScope;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.function.BiFunction;

import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;

/**
 * Strictly fail-open delegating {@link SSLSocket} wrapper that observes plaintext HTTP/1.x and
 * HTTP/2 traffic passing through {@link #getInputStream()} and {@link #getOutputStream()}.
 *
 * <p>Forwards all standard {@link SSLSocket}/{@link java.net.Socket} calls as well as Android
 * Conscrypt reflection methods ({@code setHostname}, {@code setUseSessionTickets},
 * {@code setAlpnProtocols}, {@code getAlpnSelectedProtocol}) directly to the delegate so SNI,
 * ALPN, session tickets, and host certificate verification remain untouched.
 */
public final class ObservingSSLSocket extends SSLSocket {

    private final SSLSocket delegate;
    private final TlsStreamObserver observer;
    private final Object streamLock = new Object();

    private InputStream wrappedInput;
    private OutputStream wrappedOutput;

    public ObservingSSLSocket(SSLSocket delegate, TlsStreamObserver observer) {
        this.delegate = delegate;
        this.observer = observer;
    }

    public SSLSocket getDelegate() {
        return delegate;
    }

    public TlsStreamObserver getObserver() {
        return observer;
    }

    // ---- Stream Observation (Strictly Fail-Open) ----

    @Override
    public InputStream getInputStream() throws IOException {
        InputStream raw = delegate.getInputStream();
        if (raw == null || observer == null) {
            return raw;
        }
        synchronized (streamLock) {
            if (wrappedInput == null) {
                wrappedInput = new ObservingInputStream(raw, observer);
            }
            return wrappedInput;
        }
    }

    @Override
    public OutputStream getOutputStream() throws IOException {
        OutputStream raw = delegate.getOutputStream();
        if (raw == null || observer == null) {
            return raw;
        }
        synchronized (streamLock) {
            if (wrappedOutput == null) {
                wrappedOutput = new ObservingOutputStream(raw, observer);
            }
            return wrappedOutput;
        }
    }

    private static final class ObservingInputStream extends InputStream {
        private final InputStream in;
        private final TlsStreamObserver observer;

        ObservingInputStream(InputStream in, TlsStreamObserver observer) {
            this.in = in;
            this.observer = observer;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (!observer.isPassthrough()) {
                try {
                    if (b >= 0) {
                        observer.onRead(new byte[]{(byte) b}, 0, 1);
                    } else {
                        observer.onServerEof();
                    }
                } catch (Throwable ignored) {
                }
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (!observer.isPassthrough()) {
                try {
                    if (n > 0) {
                        observer.onRead(b, off, n);
                    } else if (n == -1) {
                        observer.onServerEof();
                    }
                } catch (Throwable ignored) {
                }
            }
            return n;
        }

        @Override
        public int available() throws IOException {
            return in.available();
        }

        @Override
        public long skip(long n) throws IOException {
            return in.skip(n);
        }

        @Override
        public boolean markSupported() {
            return in.markSupported();
        }

        @Override
        public synchronized void mark(int readlimit) {
            in.mark(readlimit);
        }

        @Override
        public synchronized void reset() throws IOException {
            in.reset();
        }

        @Override
        public void close() throws IOException {
            try {
                observer.onClose();
            } catch (Throwable ignored) {
            }
            in.close();
        }
    }

    private static final class ObservingOutputStream extends OutputStream {
        private final OutputStream out;
        private final TlsStreamObserver observer;

        ObservingOutputStream(OutputStream out, TlsStreamObserver observer) {
            this.out = out;
            this.observer = observer;
        }

        @Override
        public void write(int b) throws IOException {
            if (observer.isPassthrough()) {
                out.write(b);
                return;
            }
            boolean suppressed = CaptureObservationScope.isClientProbeActive();
            out.write(b);
            try {
                observer.onWrite(new byte[]{(byte) b}, 0, 1, suppressed);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len <= 0 || observer.isPassthrough()) {
                out.write(b, off, len);
                return;
            }
            boolean suppressed = CaptureObservationScope.isClientProbeActive();
            out.write(b, off, len);
            try {
                observer.onWrite(b, off, len, suppressed);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            try {
                observer.onClose();
            } catch (Throwable ignored) {
            }
            out.close();
        }
    }

    // ---- Android Conscrypt Reflection-Compatible Extension Methods ----

    public void setHostname(String hostname) {
        if (observer != null && hostname != null && !hostname.isEmpty()) {
            observer.updatePeer(hostname, -1);
        }
        invokeDelegateQuietly("setHostname", new Class<?>[]{String.class}, new Object[]{hostname});
    }

    public void setUseSessionTickets(boolean useSessionTickets) {
        invokeDelegateQuietly("setUseSessionTickets", new Class<?>[]{boolean.class}, new Object[]{useSessionTickets});
    }

    public void setAlpnProtocols(byte[] alpnProtocols) {
        invokeDelegateQuietly("setAlpnProtocols", new Class<?>[]{byte[].class}, new Object[]{alpnProtocols});
    }

    public byte[] getAlpnSelectedProtocol() {
        Object res = invokeDelegateQuietly("getAlpnSelectedProtocol", new Class<?>[0], new Object[0]);
        return res instanceof byte[] ? (byte[]) res : null;
    }

    public void setNpnProtocols(byte[] npnProtocols) {
        invokeDelegateQuietly("setNpnProtocols", new Class<?>[]{byte[].class}, new Object[]{npnProtocols});
    }

    public byte[] getNpnSelectedProtocol() {
        Object res = invokeDelegateQuietly("getNpnSelectedProtocol", new Class<?>[0], new Object[0]);
        return res instanceof byte[] ? (byte[]) res : null;
    }

    public void setChannelIdEnabled(boolean enabled) {
        invokeDelegateQuietly("setChannelIdEnabled", new Class<?>[]{boolean.class}, new Object[]{enabled});
    }

    public byte[] getChannelId() {
        Object res = invokeDelegateQuietly("getChannelId", new Class<?>[0], new Object[0]);
        return res instanceof byte[] ? (byte[]) res : null;
    }

    private Object invokeDelegateQuietly(String methodName, Class<?>[] paramTypes, Object[] args) {
        try {
            Method m = delegate.getClass().getMethod(methodName, paramTypes);
            m.setAccessible(true);
            return m.invoke(delegate, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---- Standard SSLSocket Delegation ----

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public String[] getEnabledCipherSuites() {
        return delegate.getEnabledCipherSuites();
    }

    @Override
    public void setEnabledCipherSuites(String[] suites) {
        delegate.setEnabledCipherSuites(suites);
    }

    @Override
    public String[] getSupportedProtocols() {
        return delegate.getSupportedProtocols();
    }

    @Override
    public String[] getEnabledProtocols() {
        return delegate.getEnabledProtocols();
    }

    @Override
    public void setEnabledProtocols(String[] protocols) {
        delegate.setEnabledProtocols(protocols);
    }

    @Override
    public SSLSession getSession() {
        return delegate.getSession();
    }

    @Override
    public SSLSession getHandshakeSession() {
        return delegate.getHandshakeSession();
    }

    @Override
    public void addHandshakeCompletedListener(HandshakeCompletedListener listener) {
        delegate.addHandshakeCompletedListener(listener);
    }

    @Override
    public void removeHandshakeCompletedListener(HandshakeCompletedListener listener) {
        delegate.removeHandshakeCompletedListener(listener);
    }

    @Override
    public void startHandshake() throws IOException {
        delegate.startHandshake();
    }

    @Override
    public void setUseClientMode(boolean mode) {
        delegate.setUseClientMode(mode);
    }

    @Override
    public boolean getUseClientMode() {
        return delegate.getUseClientMode();
    }

    @Override
    public void setNeedClientAuth(boolean need) {
        delegate.setNeedClientAuth(need);
    }

    @Override
    public boolean getNeedClientAuth() {
        return delegate.getNeedClientAuth();
    }

    @Override
    public void setWantClientAuth(boolean want) {
        delegate.setWantClientAuth(want);
    }

    @Override
    public boolean getWantClientAuth() {
        return delegate.getWantClientAuth();
    }

    @Override
    public void setEnableSessionCreation(boolean flag) {
        delegate.setEnableSessionCreation(flag);
    }

    @Override
    public boolean getEnableSessionCreation() {
        return delegate.getEnableSessionCreation();
    }

    @Override
    public SSLParameters getSSLParameters() {
        return delegate.getSSLParameters();
    }

    @Override
    public void setSSLParameters(SSLParameters params) {
        delegate.setSSLParameters(params);
    }

    @Override
    public String getApplicationProtocol() {
        try {
            return delegate.getApplicationProtocol();
        } catch (NoSuchMethodError | UnsupportedOperationException ignored) {
            byte[] alpn = getAlpnSelectedProtocol();
            return alpn != null ? new String(alpn, java.nio.charset.StandardCharsets.US_ASCII) : "";
        }
    }

    @Override
    public String getHandshakeApplicationProtocol() {
        try {
            return delegate.getHandshakeApplicationProtocol();
        } catch (NoSuchMethodError | UnsupportedOperationException ignored) {
            return null;
        }
    }

    @Override
    public void setHandshakeApplicationProtocolSelector(BiFunction<SSLSocket, List<String>, String> selector) {
        try {
            delegate.setHandshakeApplicationProtocolSelector(selector);
        } catch (NoSuchMethodError | UnsupportedOperationException ignored) {
        }
    }

    @Override
    public BiFunction<SSLSocket, List<String>, String> getHandshakeApplicationProtocolSelector() {
        try {
            return delegate.getHandshakeApplicationProtocolSelector();
        } catch (NoSuchMethodError | UnsupportedOperationException ignored) {
            return null;
        }
    }

    // ---- Standard Socket Delegation ----

    @Override
    public void connect(SocketAddress endpoint) throws IOException {
        updatePeerFromAddress(endpoint);
        delegate.connect(endpoint);
    }

    @Override
    public void connect(SocketAddress endpoint, int timeout) throws IOException {
        updatePeerFromAddress(endpoint);
        delegate.connect(endpoint, timeout);
    }

    private void updatePeerFromAddress(SocketAddress endpoint) {
        if (observer != null && endpoint instanceof InetSocketAddress) {
            InetSocketAddress isa = (InetSocketAddress) endpoint;
            observer.updatePeer(isa.getHostString(), isa.getPort());
        }
    }

    @Override
    public void bind(SocketAddress bindpoint) throws IOException {
        delegate.bind(bindpoint);
    }

    @Override
    public InetAddress getInetAddress() {
        return delegate.getInetAddress();
    }

    @Override
    public InetAddress getLocalAddress() {
        return delegate.getLocalAddress();
    }

    @Override
    public int getPort() {
        return delegate.getPort();
    }

    @Override
    public int getLocalPort() {
        return delegate.getLocalPort();
    }

    @Override
    public SocketAddress getRemoteSocketAddress() {
        return delegate.getRemoteSocketAddress();
    }

    @Override
    public SocketAddress getLocalSocketAddress() {
        return delegate.getLocalSocketAddress();
    }

    @Override
    public SocketChannel getChannel() {
        return delegate.getChannel();
    }

    @Override
    public void setTcpNoDelay(boolean on) throws SocketException {
        delegate.setTcpNoDelay(on);
    }

    @Override
    public boolean getTcpNoDelay() throws SocketException {
        return delegate.getTcpNoDelay();
    }

    @Override
    public void setSoLinger(boolean on, int linger) throws SocketException {
        delegate.setSoLinger(on, linger);
    }

    @Override
    public int getSoLinger() throws SocketException {
        return delegate.getSoLinger();
    }

    @Override
    public void sendUrgentData(int data) throws IOException {
        delegate.sendUrgentData(data);
    }

    @Override
    public void setOOBInline(boolean on) throws SocketException {
        delegate.setOOBInline(on);
    }

    @Override
    public boolean getOOBInline() throws SocketException {
        return delegate.getOOBInline();
    }

    @Override
    public synchronized void setSoTimeout(int timeout) throws SocketException {
        delegate.setSoTimeout(timeout);
    }

    @Override
    public synchronized int getSoTimeout() throws SocketException {
        return delegate.getSoTimeout();
    }

    @Override
    public synchronized void setSendBufferSize(int size) throws SocketException {
        delegate.setSendBufferSize(size);
    }

    @Override
    public synchronized int getSendBufferSize() throws SocketException {
        return delegate.getSendBufferSize();
    }

    @Override
    public synchronized void setReceiveBufferSize(int size) throws SocketException {
        delegate.setReceiveBufferSize(size);
    }

    @Override
    public synchronized int getReceiveBufferSize() throws SocketException {
        return delegate.getReceiveBufferSize();
    }

    @Override
    public void setKeepAlive(boolean on) throws SocketException {
        delegate.setKeepAlive(on);
    }

    @Override
    public boolean getKeepAlive() throws SocketException {
        return delegate.getKeepAlive();
    }

    @Override
    public void setTrafficClass(int tc) throws SocketException {
        delegate.setTrafficClass(tc);
    }

    @Override
    public int getTrafficClass() throws SocketException {
        return delegate.getTrafficClass();
    }

    @Override
    public void setReuseAddress(boolean on) throws SocketException {
        delegate.setReuseAddress(on);
    }

    @Override
    public boolean getReuseAddress() throws SocketException {
        return delegate.getReuseAddress();
    }

    @Override
    public synchronized void close() throws IOException {
        if (observer != null) {
            try {
                observer.onClose();
            } catch (Throwable ignored) {
            }
        }
        delegate.close();
    }

    @Override
    public void shutdownInput() throws IOException {
        if (observer != null) {
            try {
                observer.onServerEof();
            } catch (Throwable ignored) {
            }
        }
        delegate.shutdownInput();
    }

    @Override
    public void shutdownOutput() throws IOException {
        delegate.shutdownOutput();
    }

    @Override
    public boolean isConnected() {
        return delegate.isConnected();
    }

    @Override
    public boolean isBound() {
        return delegate.isBound();
    }

    @Override
    public boolean isClosed() {
        return delegate.isClosed();
    }

    @Override
    public boolean isInputShutdown() {
        return delegate.isInputShutdown();
    }

    @Override
    public boolean isOutputShutdown() {
        return delegate.isOutputShutdown();
    }

    @Override
    public void setPerformancePreferences(int connectionTime, int latency, int bandwidth) {
        delegate.setPerformancePreferences(connectionTime, latency, bandwidth);
    }

    @Override
    public String toString() {
        return delegate.toString();
    }
}
