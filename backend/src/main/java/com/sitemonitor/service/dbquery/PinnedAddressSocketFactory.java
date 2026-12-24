package com.sitemonitor.service.dbquery;

import javax.net.SocketFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.Properties;

/**
 * Bağlantıyı SSRF denetiminden geçmiş TEK bir IP'ye kilitleyen soket fabrikası (bağımsız inceleme O2, 2026-10-31).
 *
 * <p>PostgreSQL {@code sslmode=verify-full} kipinde sertifika ANA MAKİNE ADINA göre doğrulanır (SNI + ad denetimi), bu yüzden
 * URL'de ad kalmalıdır; ama sürücü adı bağlanırken YENİDEN çözer — doğrulama ile bağlantı arasında DNS kaydı değişirse
 * (yeniden bağlama) bağlantı iç adrese / bulut üst verisine gidebilirdi. pgjdbc bu sınıfı {@code socketFactory} özelliğiyle
 * kurar ({@code Properties} yapıcısı); {@value #ARG} özelliği doğrulanmış IP'dir (yalın IP yazımı — {@link
 * InetAddress#ofLiteral} DNS'e GİTMEZ). Sürücünün verdiği adresin ana makinesi yok sayılır, YALNIZ portu kullanılır; TLS
 * katmanı sürücünün kendi fabrikasıyla bu soketin üstüne ad doğrulamasıyla kurulur.
 *
 * <p>Özellikler yalnız {@link DbJdbcUrls} tarafından kurulur; kullanıcı alanları özellik ekleyemez.
 */
public final class PinnedAddressSocketFactory extends SocketFactory {

    /** pgjdbc'nin soket fabrikası argüman özelliği — doğrulanmış IP (yalın yazım). */
    public static final String ARG = "socketFactoryArg";

    /** En çok bu kadar ad → IP eşlemesi (ana sunucu + 4 ek sunucu; fazlası reddedilir). */
    static final int MAX_ENTRIES = 5;

    /** Tek sunucu (eski biçim): yalnız bu IP. Eşlemeli biçimde ilk girdinin IP'si. */
    private final InetAddress pinned;
    /** Eşlemeli biçim (V-A ek sunucular): küçük harf ad → doğrulanmış IP; tek sunucuda boş. */
    private final java.util.Map<String, InetAddress> byHost;

    /**
     * pgjdbc yansıma ile bu yapıcıyı çağırır. Argüman ya yalın IP (tek sunucu) ya da {@code ad=ip,ad2=ip2} eşlemesidir
     * (ek sunucular, V-A). IP yoksa / yalın IP değilse fırlatır (bağlantı kurulmaz).
     */
    public PinnedAddressSocketFactory(Properties info) {
        String raw = info == null ? null : info.getProperty(ARG);
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("kilitli IP verilmedi");
        String v = raw.trim();
        if (v.indexOf('=') < 0) {
            this.pinned = InetAddress.ofLiteral(v);
            this.byHost = java.util.Map.of();
            return;
        }
        java.util.Map<String, InetAddress> m = new java.util.LinkedHashMap<>();
        InetAddress first = null;
        for (String part : v.split(",", MAX_ENTRIES + 2)) {
            int eq = part.indexOf('=');
            if (eq <= 0 || eq == part.length() - 1) throw new IllegalArgumentException("geçersiz kilitli adres eşlemesi");
            String host = part.substring(0, eq).trim().toLowerCase(java.util.Locale.ROOT);
            InetAddress ip = InetAddress.ofLiteral(part.substring(eq + 1).trim());
            if (host.isEmpty()) throw new IllegalArgumentException("geçersiz kilitli adres eşlemesi");
            if (first == null) first = ip;
            m.putIfAbsent(host, ip);
        }
        if (m.size() > MAX_ENTRIES) throw new IllegalArgumentException("kilitli adres sayısı sınırı aşıldı");
        this.pinned = first;
        this.byHost = java.util.Map.copyOf(m);
    }

    InetAddress pinned() {
        return pinned;
    }

    /**
     * Sürücünün bağlanmak istediği ad için doğrulanmış IP. Tek sunucuda her zaman {@link #pinned}; eşlemede ad bulunamazsa
     * FIRLATIR — asla DNS'e düşülmez (eşlemede olmayan bir ada bağlanılmaz).
     */
    InetAddress pinnedFor(String host) throws IOException {
        if (byHost.isEmpty()) return pinned;
        String key = host == null ? "" : DbJdbcUrls.bareHost(host.trim()).toLowerCase(java.util.Locale.ROOT);
        InetAddress ip = byHost.get(key);
        if (ip == null) throw new IOException("kilitli adres eşlemesinde olmayan sunucu: bağlantı kurulmadı");
        return ip;
    }

    @Override
    public Socket createSocket() {
        return new PinnedSocket(this);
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
        Socket s = new Socket();
        s.connect(new InetSocketAddress(pinnedForAddress(host), port));
        return s;
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        Socket s = new Socket();
        s.bind(new InetSocketAddress(localAddress, localPort));
        s.connect(new InetSocketAddress(pinnedForAddress(address), port));
        return s;
    }

    /**
     * Adres verilen çağrı: tek sunucuda {@link #pinned}; eşlemede yalnız doğrulanmış IP'lerden biri kabul edilir (ad tersine
     * çözülmez — {@code getHostName()} DNS'e giderdi).
     */
    InetAddress pinnedForAddress(InetAddress address) throws IOException {
        if (byHost.isEmpty()) return pinned;
        if (address != null && byHost.containsValue(address)) return address;
        throw new IOException("kilitli adres eşlemesinde olmayan sunucu: bağlantı kurulmadı");
    }

    /** Hedefin ana makinesini yok sayıp kilitli IP'ye bağlanan soket (port korunur). */
    static final class PinnedSocket extends Socket {
        private final PinnedAddressSocketFactory factory;

        PinnedSocket(PinnedAddressSocketFactory factory) {
            this.factory = factory;
        }

        @Override
        public void connect(SocketAddress endpoint) throws IOException {
            connect(endpoint, 0);
        }

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            if (!(endpoint instanceof InetSocketAddress isa)) throw new IOException("desteklenmeyen adres türü");
            super.connect(new InetSocketAddress(factory.pinnedFor(isa.getHostString()), isa.getPort()), timeout);
        }
    }
}
