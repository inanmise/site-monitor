package com.sitemonitor.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Kurumsal çıkış vekilinin (outbound proxy) tek yerden okunan ayarları.
 *
 * <p>Neden var: Java tarafındaki outbound (sertifika/zincir/HSTS/RDAP/TR-whois) {@code
 * site.monitor.proxy.*} ayarlarını kullanıyor ve vekil zorunlu ağlarda dışarı ÇIKABİLİYOR; k6 alt
 * süreci ise hiçbir vekil değişkeni almıyordu.
 *
 * <p><b>DÜZELTME (2026-08, ilk teşhis yanlıştı).</b> Bu sınıf "288 koşumun 288'i request timeout"
 * vakasını çözmek için eklendi ve o vakayı ÇÖZMEDİ; gerekçe kayda geçsin:
 * <ul>
 *   <li>Prod {@code NO_PROXY} değeri {@code akbank.com} içeriyor. Go ({@code x/net/http/httpproxy})
 *       bu girdiyi {@code .akbank.com} sonek eşleşmesine çevirir ⇒ {@code www.akbank.com} ve
 *       {@code *.apps.<ic-openshift>.<kurumsal-alan>} dâhil TÜM alt alanlar vekili BAYPAS eder. Yani
 *       {@code HTTPS_PROXY} verilse de Go bu hedefler için onu kullanmaz.</li>
 *   <li>{@code ProcessBuilder.environment()} ebeveyn ortamının kopyasıyla başladığı için k6 zaten
 *       ÖNCEDEN de pod'un {@code NO_PROXY}'sini görüyordu — net davranış değişmedi.
 *       (Ortam artık {@code ProcessProbe} izolasyonuyla temizleniyor; vekil değişkenlerini yalnız
 *       bu sınıf, açıkça verir.)</li>
 *   <li>{@code CertificateCheckerService.shouldBypassProxy} aynı girdide {@code true} döndüğü için
 *       başarıyla sertifika çeken Java kontrolü de DOĞRUDAN çıkıyordu ⇒ "doğrudan çıkış yutuluyor"
 *       açıklaması bu hedefler için geçerli değil. Arıza TCP/TLS kurulumunda değil, isteğin
 *       devamında; hangi fazda olduğu artık koşum faz metrikleriyle ölçülüyor.</li>
 * </ul>
 * Sınıf yine de doğru ve gerekli: vekil gerektiren (NO_PROXY dışı) hedefler için k6'nın tek çıkış yolu.
 *
 * <p>Bu bileşen YALNIZ sentetik (k6) yolundan kullanılır. Aynı {@code @Value} alanlarını tekrarlayan
 * dört sınıf ({@code CertificateCheckerService}, {@code ConnectionDiagnosticsService},
 * {@code RdapDomainClient}, {@code TrWebWhoisClient}) bilinçli olarak DEĞİŞTİRİLMEDİ — onları da
 * buraya taşımak ayrı ve riskli bir iş; burada yalnız eksik olan yol kapatılıyor.
 */
@Slf4j
@Component
public class ProxySettings {

    @Value("${site.monitor.proxy.host:}")     private String host;
    @Value("${site.monitor.proxy.port:0}")    private int    port;
    @Value("${site.monitor.proxy.user:}")     private String user;
    @Value("${site.monitor.proxy.pass:}")     private String pass;
    @Value("${site.monitor.proxy.no-proxy:}") private String noProxy;

    /** Vekil yapılandırılmış mı? ({@code CertificateCheckerService.proxyEnabled} ile aynı kural.) */
    public boolean enabled() {
        return host != null && !host.isBlank() && port > 0;
    }

    public String host() { return host; }

    /** JDK {@code HttpClient} için vekil seçici; vekil tanımsızsa {@code null} (RDAP istemcisiyle aynı desen). */
    public java.net.ProxySelector proxySelector() {
        return enabled() ? java.net.ProxySelector.of(new java.net.InetSocketAddress(host, port)) : null;
    }

    /** Vekil kimliği (yalnız PROXY isteklerine) — kullanıcı tanımlı değilse {@code null}. */
    public java.net.Authenticator authenticator(org.slf4j.Logger log, String clientName) {
        return ProxyAuthSupport.proxyAuthenticatorOrNull(user, pass, log, clientName);
    }

    /**
     * Ham TCP yoklaması için kurumsal vekilde {@code CONNECT host:port} tüneli açar (2026-09-21, Durum/uptime).
     *
     * <p>Sertifika kontrolü aynı tüneli kendi içinde kurar ({@code CertificateCheckerService.openViaProxy}); Durum
     * izlemesi ise aynı envanter kaydı için pod'dan doğrudan çıkıyordu → vekil-zorunlu alan adı sertifikada "geçerli",
     * durumda "down". Bu yardımcı o boşluğu kapatır; vekil {@code 200} dönerse hedef (vekilden) erişilebilirdir.
     * Sertifika kodu bilerek DOKUNULMADAN bırakıldı (kendi ayrıntılı tanı logları var).
     *
     * @return tünel kurulmuş ham soket — çağıran kapatır
     * @throws java.io.IOException vekile bağlanılamadı ya da vekil tüneli reddetti (durum satırı mesajda)
     */
    public java.net.Socket openConnectTunnel(String targetHost, int targetPort, int timeoutMs) throws java.io.IOException {
        return openConnectTunnel(targetHost, targetPort, timeoutMs, null);
    }

    /**
     * {@link #openConnectTunnel(String, int, int)} + {@code onSocket}: ham soket bağlanmadan ÖNCE çağırana verilir
     * (2026-11-15, zaman aşımı kuralı). Çağıran bir bekçiyle onu süre dolunca kapatabilir — bağlantı ya da tünel yanıtı
     * okunurken bile (yavaş damlatan bir vekilde her okuma yalnız {@code timeoutMs} ile sınırlıdır, toplamı değil).
     */
    public java.net.Socket openConnectTunnel(String targetHost, int targetPort, int timeoutMs,
                                             java.util.function.Consumer<java.net.Socket> onSocket) throws java.io.IOException {
        if (!enabled()) throw new java.io.IOException("vekil tanımlı değil");
        return openTunnel(host, port, user, pass, targetHost, targetPort, timeoutMs, onSocket);
    }

    /**
     * VERİLEN vekil ucunda {@code CONNECT} tüneli (2026-12-24 güvenlik incelemesi): herkese açık TLS denetleyicisinin
     * kendi statik proxy'si — sunucunun {@code site.monitor.proxy.*} kimlik bilgisi oraya ASLA gitmez ({@code user} null).
     * Davranış örnek metotla aynı (bayt bayt yanıt okuma, tavanlı başlıklar).
     */
    public static java.net.Socket openTunnel(String proxyHost, int proxyPort, String user, String pass,
                                             String targetHost, int targetPort, int timeoutMs,
                                             java.util.function.Consumer<java.net.Socket> onSocket) throws java.io.IOException {
        if (proxyHost == null || proxyHost.isBlank() || proxyPort <= 0) throw new java.io.IOException("vekil tanımlı değil");
        java.net.Socket raw = new java.net.Socket();
        if (onSocket != null) onSocket.accept(raw);
        try {
            raw.connect(new java.net.InetSocketAddress(proxyHost, proxyPort), timeoutMs);
            raw.setSoTimeout(timeoutMs);
            String crlf = "\r\n";
            StringBuilder req = new StringBuilder()
                    .append("CONNECT ").append(targetHost).append(':').append(targetPort).append(" HTTP/1.1").append(crlf)
                    .append("Host: ").append(targetHost).append(':').append(targetPort).append(crlf);
            if (user != null && !user.isBlank()) {
                String creds = java.util.Base64.getEncoder().encodeToString(
                        (user + ":" + (pass == null ? "" : pass)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                req.append("Proxy-Authorization: Basic ").append(creds).append(crlf);
            }
            req.append(crlf);
            raw.getOutputStream().write(req.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            raw.getOutputStream().flush();
            // Yanıt BAYT BAYT okunur (2026-09-24): BufferedReader önden 8 KB tamponlar; önce SUNUCUNUN konuştuğu
            // servislerde (SMTP "220", SSH bandı) hedefin ilk baytları vekilin "200" yanıtıyla aynı pakette gelirse
            // tampona yutulur ve döndürülen sokette KAYBOLUR → Banner kontrolü "yanıt yok" der. CI (Linux) tam bunu
            // yakaladı; Windows'ta paketler ayrı geldiği için görünmüyordu.
            java.io.InputStream in = raw.getInputStream();
            String status = readTunnelLine(in);
            if (status == null || !status.startsWith("HTTP/1.") || !status.regionMatches(9, "200", 0, 3)) {
                throw new java.io.IOException("vekil tüneli reddetti: " + (status == null ? "(boş yanıt)" : status.trim()));
            }
            String line;
            int headerLines = 0;
            while ((line = readTunnelLine(in)) != null && !line.isEmpty()) {   // tünel başlıklarını tüket
                if (++headerLines > 100) throw new java.io.IOException("vekil tünel yanıtı: aşırı başlık (100+)");   // S3: tavanlı okuma
            }
            return raw;
        } catch (java.io.IOException e) {
            try { raw.close(); } catch (Exception ignored) { /* kapatma hatası önemsiz */ }
            throw e;
        }
    }

    /** Tek satır (CRLF/LF) — önden okumadan; satır başına 8 KB tavan. Akış bitmiş ve satır boşsa null. */
    static String readTunnelLine(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (buf.size() >= 8192) throw new java.io.IOException("vekil tünel yanıtı: aşırı uzun satır");
            buf.write(b);
        }
        if (b == -1 && buf.size() == 0) return null;
        String line = buf.toString(java.nio.charset.StandardCharsets.US_ASCII);
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }

    public int port() { return port; }

    /** Vekil kimliği tanımlı mı (kullanıcı adı dolu) — tanılama ekranı yalnız bu BAYRAĞI gösterir, değeri asla. */
    public boolean hasAuth() {
        return user != null && !user.isBlank();
    }

    /**
     * Ham soket istekleri için {@code Proxy-Authorization} değeri ({@link #openConnectTunnel} ile aynı Basic biçim);
     * kimlik yoksa {@code null}. HTTP uçtan uca tanılaması (2026-10-02) kullanır — değer çıktıya YAZILMAZ, maskelenir.
     */
    public String proxyAuthorizationHeader() {
        if (!hasAuth()) return null;
        return "Basic " + java.util.Base64.getEncoder().encodeToString(
                (user + ":" + (pass == null ? "" : pass)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** {@code NO_PROXY} ham listesi (virgülle ayrık); tanımsızsa boş string. */
    public String noProxyList() {
        return noProxy == null ? "" : noProxy.trim();
    }

    /**
     * Bu hedef için vekil KULLANILMALI mı — kararın TEK noktası.
     *
     * <p>Üç girdi birlikte karar verir: izlemenin kendi {@code use_proxy} tercihi, vekilin
     * yapılandırılmış olması ve {@code NO_PROXY} listesi. Kuralın ikinci bir kopyası olmamalı:
     * HSTS tanılaması yalnız global yapılandırmaya bakıp izlemenin "vekilsiz" tercihini yok
     * sayıyordu; sertifika kontrolü doğrudan bağlanıp başlığı bulurken sağlık satırı vekilden
     * geçmeye çalışıp bağlanamıyor ve "Doğrulanamadı" kalıyordu — aynı domain için iki farklı
     * cevap.
     *
     * @param forceProxy izlemenin/envanter kaydının {@code use_proxy} tercihi
     */
    public boolean useFor(String domain, boolean forceProxy) {
        return forceProxy && enabled() && !bypass(domain);
    }

    /**
     * {@code NO_PROXY} listesi bu domaini kapsıyor mu (vekil ATLANMALI mı)?
     *
     * <p>Girdi nokta ile başlıyorsa sonek eşleşmesi ({@code .example.com} → {@code a.example.com}
     * ve {@code example.com}); başlamıyorsa hem tam eşleşme hem alt alan sayılır.
     */
    public boolean bypass(String domain) {
        String list = noProxyList();
        if (list.isBlank() || domain == null) return false;
        String d = domain.toLowerCase(java.util.Locale.ROOT);
        for (String entry : list.split(",")) {
            String e = entry.trim().toLowerCase(java.util.Locale.ROOT);
            if (e.isEmpty()) continue;
            if (e.startsWith(".")) {
                if (d.endsWith(e) || d.equals(e.substring(1))) return true;
            } else {
                if (d.equals(e) || d.endsWith("." + e)) return true;
            }
        }
        return false;
    }

    /**
     * Go/k6'nın {@code HTTPS_PROXY} olarak anlayacağı URL.
     *
     * <p>Kimlik varsa {@code http://user:pass@host:port}. Kullanıcı adı/parola URL-encode edilir:
     * kurumsal parolalarda {@code @} ve {@code :} sık geçer ve encode edilmezse URL ayrıştırması
     * sessizce yanlış host'a işaret eder.
     *
     * @return vekil URL'i; vekil yapılandırılmamışsa {@code null}
     */
    public String proxyUrl() {
        if (!enabled()) return null;
        StringBuilder sb = new StringBuilder("http://");
        if (user != null && !user.isBlank()) {
            sb.append(enc(user));
            if (pass != null && !pass.isEmpty()) sb.append(':').append(enc(pass));
            sb.append('@');
        }
        return sb.append(host).append(':').append(port).toString();
    }

    /** Maskelenmesi gereken değer: vekil parolası (varsa). Çıktıya sızmamalı. */
    public String secretValue() {
        return (pass == null || pass.isEmpty()) ? null : pass;
    }

    /** Log/gösterim için kimliksiz kısa gösterim — parola ASLA yazılmaz. */
    public String displayTarget() {
        return enabled() ? host + ":" + port : "";
    }

    /**
     * Vekil host'unun IP adresleri — SSRF kara listesinden muaf tutmak için.
     *
     * <p>k6'nın {@code --blacklist-ip} kuralı dialer düzeyinde çalışır: vekil kullanılırken k6
     * VEKİLİN adresine bağlanır. Vekil iç ağdaysa ve {@code allow-internal-targets} kapalıysa,
     * kara liste vekile giden bağlantıyı da keser — yani vekili açmak tek başına yetmez.
     *
     * @return çözülen adresler; çözülemezse boş dizi (çağıran muafiyet uygulamaz)
     */
    public InetAddress[] resolveProxyAddresses() {
        if (!enabled()) return new InetAddress[0];
        try {
            return InetAddress.getAllByName(host);
        } catch (Exception e) {
            log.warn("Vekil host'u çözülemedi ({}): {} — SSRF kara listesi muafiyeti uygulanmayacak",
                    host, e.toString());
            return new InetAddress[0];
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
