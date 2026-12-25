package com.sitemonitor.service.dbquery;

import org.mariadb.jdbc.Configuration;
import org.mariadb.jdbc.HostAddress;
import org.mariadb.jdbc.export.ExceptionFactory;
import org.mariadb.jdbc.export.SslMode;
import org.mariadb.jdbc.plugin.TlsSocketPlugin;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;

/**
 * MySQL / MariaDB doğrulamalı TLS (V-B, 2026-12-25): MariaDB Connector/J {@code tlsSocketType} ile bu eklentiyi seçer
 * (kayıt: {@code META-INF/services/org.mariadb.jdbc.plugin.TlsSocketPlugin}). Yalnız {@code verify-ca} ve
 * {@code verify-full} kiplerinde seçilir ({@link DbJdbcUrls}); {@code trust} sürücünün kendi eklentisiyle, {@code disable}
 * TLS'siz açılır.
 *
 * <p>Zincir kurum CA paketi + JVM cacerts ile ({@link DbTls#chainTrust}); {@code verify-full}'da sertifika ayrıca kullanıcının
 * yazdığı sunucu ADINA göre denetlenir ({@link DbTrustManager} + {@link #verify}). Sürücünün varsayılan eklentisi sunucu
 * sertifikası verilmeden "ertelenmiş kimlik" yöneticisi kurar ve parmak izini oturum açıldıktan sonra karşılaştırır — biz
 * zinciri el sıkışmada reddederiz. İstemci sertifikası kullanılmaz.
 */
public final class MariaDbTlsPlugin implements TlsSocketPlugin {

    /** {@code tlsSocketType} değeri (kalıcı). */
    public static final String TYPE = "siteMonitorTrust";

    public MariaDbTlsPlugin() {
        // ServiceLoader için
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public TrustManager[] getTrustManager(Configuration conf, ExceptionFactory exceptionFactory, HostAddress hostAddress) {
        return new TrustManager[]{trustManager(conf == null ? null : conf.sslMode(),
                hostAddress == null ? null : hostAddress.host)};
    }

    /** {@code verify-full} → zincir + ad; diğerleri (yalnız {@code verify-ca} buraya gelir) → yalnız zincir. */
    static X509TrustManager trustManager(SslMode mode, String host) {
        if (mode == SslMode.VERIFY_FULL) {
            if (host == null || host.isBlank()) throw new IllegalArgumentException("beklenen sunucu adı yok");
            return new DbTrustManager(host);
        }
        return DbTls.chainTrust();
    }

    @Override
    public KeyManager[] getKeyManager(Configuration conf, ExceptionFactory exceptionFactory) {
        return null;
    }

    /**
     * Sürücü yalnız {@code verify-full}'da çağırır (el sıkışmadan sonra): ad denetimi güven yöneticisinde zaten yapıldı,
     * burada eş sertifikası ikinci kez denetlenir — özel güven yöneticisi atlanmış olsa bile ad eşleşmesi zorunludur.
     */
    @Override
    public void verify(String host, SSLSession session, long serverThreadId) throws SSLException {
        if (host == null || host.isBlank()) throw new SSLException("beklenen sunucu adı yok");
        if (session == null) throw new SSLException("TLS oturumu yok");
        Certificate[] certs;
        try {
            certs = session.getPeerCertificates();
        } catch (SSLPeerUnverifiedException e) {
            throw new SSLException("sunucu sertifikası doğrulanmadı", e);
        }
        if (certs == null || certs.length == 0 || !(certs[0] instanceof X509Certificate leaf)) {
            throw new SSLException("sunucu sertifika göndermedi");
        }
        if (!DbTls.matchesHost(leaf, host)) {
            throw new SSLException("sunucu sertifikası '" + host + "' adına ait değil");
        }
    }
}
