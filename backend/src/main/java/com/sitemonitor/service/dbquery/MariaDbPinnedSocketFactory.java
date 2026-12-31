package com.sitemonitor.service.dbquery;

import org.mariadb.jdbc.Configuration;
import org.mariadb.jdbc.util.ConfigurableSocketFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.Properties;

/**
 * MySQL / MariaDB bağlantısını SSRF denetiminden geçmiş TEK bir IP'ye kilitleyen soket fabrikası (V-B, 2026-12-25) —
 * PostgreSQL'deki {@link PinnedAddressSocketFactory} ile aynı güvence.
 *
 * <p>MariaDB Connector/J bu sınıfı {@code socketFactory} özelliğiyle ada göre yükler (genel argümansız yapıcı), ardından
 * {@link #setConfiguration} ile bağlantı yapılandırmasını verir ve {@code createSocket()} + {@code connect(adres, süre)}
 * çağırır. Kilitli IP, sürücünün tanımadığı özel {@value #ARG} özelliğindedir ({@code Configuration.nonMappedOptions()}).
 * Sürücünün verdiği adresin ana makinesi YOK SAYILIR, yalnız portu kullanılır — URL'deki ad (TLS ad doğrulaması ve SNI
 * için) asla yeniden çözülmez. Sürücünün MySQL sunucularında sorgu iptali için açtığı ikinci bağlantı ({@code KILL QUERY})
 * da aynı yapılandırmayla bu fabrikadan geçer.
 *
 * <p>Özellik yalnız {@link DbJdbcUrls} tarafından kurulur; kullanıcı alanları özellik ekleyemez. IP yoksa / yalın IP değilse
 * soket açılmaz (bağlantı kurulmaz) — asla DNS'e düşülmez.
 */
public final class MariaDbPinnedSocketFactory extends ConfigurableSocketFactory {

    /** Kilitli IP'nin taşındığı özel özellik (yalın IP yazımı). */
    public static final String ARG = "siteMonitorPinnedIp";

    private volatile InetAddress pinned;
    private volatile String problem = "kilitli IP verilmedi";

    /** Sürücü yansıma ile çağırır. */
    public MariaDbPinnedSocketFactory() {
        // yapılandırma setConfiguration ile gelir
    }

    @Override
    public void setConfiguration(Configuration conf, String host) {
        Properties extra = conf == null ? null : conf.nonMappedOptions();
        setPinned(extra == null ? null : extra.getProperty(ARG));
    }

    /** Kilitli IP'yi okur (testler de çağırır). Yalın IP değilse fabrika soket açmaz. */
    void setPinned(String raw) {
        if (raw == null || raw.isBlank()) {
            pinned = null;
            problem = "kilitli IP verilmedi";
            return;
        }
        try {
            pinned = InetAddress.ofLiteral(raw.trim());
            problem = null;
        } catch (IllegalArgumentException e) {
            pinned = null;
            problem = "kilitli IP geçersiz";
        }
    }

    InetAddress pinned() {
        return pinned;
    }

    private InetAddress requirePinned() throws IOException {
        InetAddress ip = pinned;
        if (ip == null) throw new IOException(problem == null ? "kilitli IP verilmedi" : problem);
        return ip;
    }

    @Override
    public Socket createSocket() throws IOException {
        return new PinnedSocket(requirePinned());
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        Socket s = createSocket();
        s.connect(InetSocketAddress.createUnresolved(host == null ? "" : host, port));
        return s;
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        Socket s = createSocket();
        s.bind(new InetSocketAddress(localHost, localPort));
        s.connect(InetSocketAddress.createUnresolved(host == null ? "" : host, port));
        return s;
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        Socket s = createSocket();
        s.connect(new InetSocketAddress(requirePinned(), port));
        return s;
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        Socket s = createSocket();
        s.bind(new InetSocketAddress(localAddress, localPort));
        s.connect(new InetSocketAddress(requirePinned(), port));
        return s;
    }

    /** Hedefin ana makinesini yok sayıp kilitli IP'ye bağlanan soket (port korunur). */
    static final class PinnedSocket extends Socket {
        private final InetAddress ip;

        PinnedSocket(InetAddress ip) {
            this.ip = ip;
        }

        InetAddress pinned() {
            return ip;
        }

        @Override
        public void connect(SocketAddress endpoint) throws IOException {
            connect(endpoint, 0);
        }

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            if (!(endpoint instanceof InetSocketAddress isa)) throw new IOException("desteklenmeyen adres türü");
            int port = isa.getPort();
            if (port < 1 || port > 65_535) throw new IOException("geçersiz port");
            super.connect(new InetSocketAddress(ip, port), Math.max(0, timeout));
        }
    }
}
