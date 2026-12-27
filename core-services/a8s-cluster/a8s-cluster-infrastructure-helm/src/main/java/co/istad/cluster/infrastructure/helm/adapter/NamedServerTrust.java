package co.istad.cluster.infrastructure.helm.adapter;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayInputStream;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;

/**
 * What "tls-server-name" in a kubeconfig means, which the Kubernetes client library ignores. A cluster's certificate
 * often does not list its public IP, so the name in it is compared with the expected one instead of the address.
 * Only the cluster's own CA is trusted here, never the public ones.
 */
final class NamedServerTrust extends X509ExtendedTrustManager {

    private static final int DNS_NAME = 2;
    private final X509TrustManager cluster;
    private final String serverName;

    NamedServerTrust(byte[] caCertificates, String serverName) throws GeneralSecurityException {
        this.serverName = serverName;
        try {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int number = 0;
            for (Certificate ca : CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(caCertificates))) {
                store.setCertificateEntry("ca-" + number++, ca);
            }
            if (number == 0) throw new CertificateException("The login file has no CA certificate");
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(store);
            TrustManager[] managers = factory.getTrustManagers();
            this.cluster = (X509TrustManager) managers[0];
        } catch (java.io.IOException ex) {
            throw new CertificateException(ex);
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        cluster.checkServerTrusted(chain, authType);
        var names = chain[0].getSubjectAlternativeNames();
        if (names != null) {
            for (List<?> name : names) {
                if (Integer.valueOf(DNS_NAME).equals(name.get(0)) && serverName.equalsIgnoreCase(String.valueOf(name.get(1)))) return;
            }
        }
        throw new CertificateException("The server's certificate is not for '" + serverName + "'");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        checkServerTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        checkServerTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        throw new CertificateException("Only used to check servers");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        checkClientTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        checkClientTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return cluster.getAcceptedIssuers();
    }
}
