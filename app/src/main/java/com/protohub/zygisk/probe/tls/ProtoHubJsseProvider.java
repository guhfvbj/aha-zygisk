package com.protohub.zygisk.probe.tls;

import java.security.NoSuchAlgorithmException;
import java.security.Provider;

/**
 * Priority-1 JCA/JSSE {@link Provider} registering delegating {@code SSLContext} services for
 * {@code TLS}, {@code TLSv1.2}, {@code TLSv1.3}, {@code SSL}, and {@code Default}.
 *
 * <p>Uses {@link Provider.Service#newInstance(Object)} directly so instantiation works cleanly on
 * both Android ART (API 28–37) and standard JVMs without reflection-based inner-class lookups.
 */
public final class ProtoHubJsseProvider extends Provider {

    public static final String PROVIDER_NAME = "ProtoHubJSSE";

    private static final String[] ALGORITHMS = {
            "TLS",
            "TLSv1.2",
            "TLSv1.3",
            "SSL",
            "Default"
    };

    private static final class ObservingSslContextService extends Provider.Service {
        private final String algorithm;
        private final ObservingSSLSocketFactory.ObserverFactory observerFactory;

        ObservingSslContextService(
                Provider provider,
                String algorithm,
                ObservingSSLSocketFactory.ObserverFactory observerFactory
        ) {
            super(provider, "SSLContext", algorithm, ObservingSSLContextSpi.class.getName(), null, null);
            this.algorithm = algorithm;
            this.observerFactory = observerFactory;
        }

        @Override
        public Object newInstance(Object constructorParameter) throws NoSuchAlgorithmException {
            return new ObservingSSLContextSpi(algorithm, observerFactory);
        }
    }

    @SuppressWarnings("deprecation")
    public ProtoHubJsseProvider(ObservingSSLSocketFactory.ObserverFactory observerFactory) {
        super(PROVIDER_NAME, 1.0, "ProtoHub JSSE TLS Observation Provider");
        for (String alg : ALGORITHMS) {
            putService(new ObservingSslContextService(this, alg, observerFactory));
        }
    }
}
