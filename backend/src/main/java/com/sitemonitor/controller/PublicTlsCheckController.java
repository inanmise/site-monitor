package com.sitemonitor.controller;

import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.CertificateCheckerService;
import com.sitemonitor.service.ClientIpResolver;
import com.sitemonitor.service.lockout.RateLimitCounterService;
import com.sitemonitor.util.Msg;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.IDN;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/**
 * Herkese açık SSL / TLS / PQC denetleyicisi (oturum İSTEMEZ): {@code GET /api/public/tls-check?host=example.com}.
 * Arayüz: {@code /check} sayfası.
 *
 * <p>Ne ölçer: sertifika (süre, ad eşleşmesi, zincir, güven, imza / anahtar), anlaşılan TLS sürümü ve şifre takımı,
 * kuantum sonrası hibrit anahtar değişimi (X25519MLKEM768, {@code PqKeyExchangeProbe}) ve Chrome'un 15 Mart 2027 P-256
 * CA kuralı ({@code ChromeP256CaRule}). Hükümler oturumlu SSL denetleyicisiyle AYNI kurallardan
 * ({@link CertificateController#putPreviewAssessment}).
 *
 * <p><b>Güvenlik.</b> İç adresler {@code site.monitor.public-check.allow-internal} ile (varsayılan açık, kullanıcı kararı
 * 2026-12-07); aşağıdaki "public" kuralı o ayar kapalıyken geçerlidir, açıkken RFC 1918 / ULA / CGNAT de kabul edilir. Oturumsuz bir uç sunucuya rastgele adrese bağlantı açtırır;
 * bu yüzden:
 * <ul>
 *   <li>yalnız ALAN ADI kabul edilir (IP literal yok), port SABİT 443, proxy yolu KULLANILMAZ;</li>
 *   <li>adın çözüldüğü adreslerin HEPSİ public olmalı — loopback, RFC 1918, CGNAT, link-local (bulut metadata dâhil),
 *       ULA, multicast, belgeleme / ayrılmış aralıklar reddedilir ({@link #nonPublicReason});</li>
 *   <li>bağlantı DOĞRULANAN IP'lere sabitlenir ({@code CertificateCheckerService.checkPinned}) — DNS yeniden bağlama ile
 *       iç adrese yönlendirilemez;</li>
 *   <li>IP başına dakikada {@code rate-per-minute} istek (kümede ortak sayaç), pod başına {@code max-concurrent} eşzamanlı
 *       kontrol; hiçbir şey veritabanına yazılmaz; yanıt yalnız izin listesindeki alanları taşır ({@link #PUBLIC_FIELDS}).</li>
 *   <li>IP başına yuva ve pod izni ad çözümlemesinden ÖNCE alınır; çözümleme sınırlı bir havuzda en çok
 *       {@link #RESOLVE_TIMEOUT_MS} bekler (2026-12-24 prod kapısı).</li>
 * </ul>
 * Kapalıyken ({@code site.monitor.public-check.enabled=false}) 404.
 */
@RestController
public class PublicTlsCheckController {

    public static final String PATH = "/api/public/tls-check";
    public static final String CONFIG_PATH = PATH + "/config";
    static final String RATE_SCOPE = "public-tls-check";
    static final int PORT = 443;

    private static final Pattern HOSTNAME = Pattern.compile(
            "^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$");
    private static final Pattern IPV4_LITERAL = Pattern.compile("^[0-9.]+$");

    /** Yanıtın taşıdığı checker alanları — iç ayrıntı (kaynak IP / port, proxy, ham hata yığını) dışarı çıkmaz. */
    static final Set<String> PUBLIC_FIELDS = Set.of(
            "domain", "status", "error", "error_class", "subject", "issuer", "issuer_cn", "not_before", "not_after",
            "days_remaining", "warning", "san", "serial_number", "signature_algorithm", "public_key_algorithm",
            "public_key_size", "fingerprint", "chain", "chain_status", "intermediate_expiry", "intermediate_days_remaining",
            "trust_status", "revocation_status", "revocation_reason", "tls_version", "cipher_suite", "alpn", "pq_key_exchange",
            "chrome_p256_ca", "chrome_p256_ca_subjects", "chrome_p256_ca_link", "tls13_supported", "pq_kex_group",
            "pq_hello_compat", "hsts", "elapsed_ms", "via");

    private final CertificateCheckerService checker;
    private final ClientIpResolver ipResolver;
    private RateLimitCounterService limiter;

    @Value("${site.monitor.public-check.enabled:true}")
    boolean enabled = true;

    @Value("${site.monitor.public-check.rate-per-minute:10}")
    int ratePerMinute = 10;

    @Value("${site.monitor.public-check.timeout-seconds:8}")
    int timeoutSeconds = 8;

    /**
     * İç adresler (RFC 1918, ULA, CGNAT) denetlenebilir mi (kullanıcı kararı 2026-12-07: evet, varsayılan açık — sayfa kurum
     * içinden kullanılıyor). Loopback, link-local (bulut metadata dâhil), multicast ve ayrılmış aralıklar HER ZAMAN
     * reddedilir. Sayfa internetten erişilebilir olacaksa KAPATILMALI: aksi hâlde iç ağın 443 portları dışarıdan yoklanabilir.
     */
    @Value("${site.monitor.public-check.allow-internal:true}")
    boolean allowInternal = true;

    /**
     * "Proxy üzerinden dene" seçeneğinin proxy'si ({@code http://host:port}; statik, {@link PublicCheckDefaults}). Adres ZİYARETÇİDEN
     * ALINMAZ (oturumsuz sayfada serbest proxy adresi sunucuya rastgele iç adrese bağlantı açtırırdı) — yalnız bu ayar.
     * Kimlik bilgisi gönderilmez (sunucunun kendi {@code site.monitor.proxy.*} ayarından bağımsız).
     */
    String proxyUrl = PublicCheckDefaults.PROXY_URL;

    /** Bilgi şeridindeki bağlantılar: {@code Etiket|https://adres} virgülle; ilki öne çıkan (varsayılan) adres. */
    String apmLinks = PublicCheckDefaults.APM_LINKS;

    /** Bilgi şeridi başlığındaki ürün adı (ortamsız; ör. "Coremetry"). */
    String apmName = PublicCheckDefaults.APM_NAME;

    private final Semaphore concurrency;

    /**
     * Tek istemci IP'sinin aynı anda tutabileceği denetim sayısı (2026-12-24 güvenlik incelemesi): dakikalık sınır tek başına
     * bir IP'nin bütün izinleri (varsayılan 8) aynı anda doldurmasını engellemiyordu. Harita yalnız sürmekte olan denetimleri
     * tutar (0'a inen girdi silinir) — üst sınırı izin sayısıdır.
     */
    static final int MAX_IN_FLIGHT_PER_IP = 2;
    private final java.util.concurrent.ConcurrentHashMap<String, Integer> inFlight = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Ad çözümlemesinin üst sınırı (2026-12-24 prod kapısı): {@code InetAddress.getAllByName} kendi başına sınırsız bekleyebilir
     * ve kesilemez. Çözümleme ayrı, sınırlı bir havuzda koşar; istek en çok bu kadar bekler, sonra "çözümlenemedi" yanıtı döner.
     */
    static final long RESOLVE_TIMEOUT_MS = 4_000L;
    /** Test dikişi: çözümleme bekleme sınırı. */
    long resolveTimeoutMs = RESOLVE_TIMEOUT_MS;
    /**
     * Çözümleme havuzu: en çok {@link #RESOLVE_THREADS} daemon iş parçacığı, kuyruksuz. Takılı kalan çözümlemeler bir
     * iş parçacığını tutmaya devam eder; havuz doluysa yeni istek beklemeden "meşgul" yanıtı alır (sınırsız büyüme yok).
     */
    static final int RESOLVE_THREADS = 16;
    private final java.util.concurrent.ThreadPoolExecutor resolvePool;

    public PublicTlsCheckController(CertificateCheckerService checker, ClientIpResolver ipResolver,
                                    @Value("${site.monitor.public-check.max-concurrent:8}") int maxConcurrent) {
        this.checker = checker;
        this.ipResolver = ipResolver;
        this.concurrency = new Semaphore(Math.max(1, Math.min(maxConcurrent, 64)));
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        this.resolvePool = new java.util.concurrent.ThreadPoolExecutor(0, RESOLVE_THREADS, 30L,
                java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>(), r -> {
                    Thread t = new Thread(r, "public-check-dns-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    }

    @Autowired(required = false)
    void setLimiter(RateLimitCounterService limiter) {
        this.limiter = limiter;
    }

    /** Yönetici ayarları (şerit / proxy seçeneği görünürlüğü); yoksa ikisi de açık sayılır. */
    private AppSettingsService appSettings;

    static final String KEY_APM_BANNER = "site.monitor.public-check.apm-banner.enabled";
    static final String KEY_PROXY_OPTION = "site.monitor.public-check.proxy-option.enabled";

    @Autowired(required = false)
    void setAppSettings(AppSettingsService appSettings) {
        this.appSettings = appSettings;
    }

    /** Yönetici ayarı (canlı, Ayarlar → Genel); okunamazsa varsayılan açık. */
    private boolean setting(String key) {
        try {
            return appSettings == null || appSettings.getBoolean(key, true);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** Proxy seçeneği bu an kullanılabilir mi: statik adres geçerli VE yönetici kapatmamış. */
    private CertificateCheckerService.ProxyEndpoint activeProxy() {
        return setting(KEY_PROXY_OPTION) ? proxyEndpoint(proxyUrl) : null;
    }

    /** Sayfanın açılış ayarı: proxy seçeneği var mı (adresiyle) ve bilgi şeridi bağlantıları. Ağ çağrısı yapmaz. */
    @GetMapping(CONFIG_PATH)
    public ResponseEntity<Map<String, Object>> config() {
        if (!enabled) return ResponseEntity.notFound().build();
        Map<String, Object> data = new LinkedHashMap<>();
        CertificateCheckerService.ProxyEndpoint p = activeProxy();
        data.put("proxy_available", p != null);
        data.put("proxy_address", p == null ? null : "http://" + p.host() + ":" + p.port());
        data.put("apm_links", setting(KEY_APM_BANNER) ? parseLinks(apmLinks) : List.of());
        data.put("apm_name", apmName == null || apmName.isBlank() ? null : apmName.trim());
        data.put("port", PORT);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    /** Geçerli {@code http://host:port} → uç; boş / bozuk → null (seçenek kapalı). */
    static CertificateCheckerService.ProxyEndpoint proxyEndpoint(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            URI u = URI.create(url.trim());
            if (u.getHost() == null || !"http".equalsIgnoreCase(u.getScheme())) return null;
            int port = u.getPort() > 0 ? u.getPort() : 8080;
            return new CertificateCheckerService.ProxyEndpoint(u.getHost(), port, null, null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** {@code Etiket|https://adres,…} → [{label, url}]; yalnız http(s) adresler, en çok 6. */
    static List<Map<String, String>> parseLinks(String raw) {
        List<Map<String, String>> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        for (String part : raw.split(",")) {
            String[] kv = part.split("\\|", 2);
            if (kv.length != 2) continue;
            String label = kv[0].trim(), url = kv[1].trim();
            if (label.isEmpty() || label.length() > 60) continue;
            try {
                URI u = URI.create(url);
                if (u.getHost() == null || !("https".equalsIgnoreCase(u.getScheme()) || "http".equalsIgnoreCase(u.getScheme()))) continue;
            } catch (RuntimeException e) {
                continue;
            }
            Map<String, String> m = new LinkedHashMap<>();
            m.put("label", label);
            m.put("url", url);
            out.add(m);
            if (out.size() == 6) break;
        }
        return out;
    }

    @GetMapping(PATH)
    public ResponseEntity<Map<String, Object>> check(@RequestParam(value = "host", required = false) String rawHost,
                                                     @RequestParam(value = "proxy", required = false) String proxyParam,
                                                     HttpServletRequest request) {
        if (!enabled) return ResponseEntity.notFound().build();
        boolean viaProxy = "1".equals(proxyParam) || "true".equalsIgnoreCase(proxyParam);
        CertificateCheckerService.ProxyEndpoint proxy = viaProxy ? activeProxy() : null;
        if (viaProxy && proxy == null) {
            return fail(HttpStatus.BAD_REQUEST, "PROXY_UNAVAILABLE", Msg.t(
                    "Proxy seçeneği bu kurulumda kapalı.", "The proxy option is not available on this installation."));
        }

        String host = normalizeHost(rawHost);
        if (host == null) {
            return fail(HttpStatus.BAD_REQUEST, "INVALID_HOST", Msg.t(
                    "Geçerli bir alan adı girin (ör. example.com). IP adresi ve port kabul edilmez; port 443 denetlenir.",
                    "Enter a valid domain name (e.g. example.com). IP addresses and ports are not accepted; port 443 is checked."));
        }

        String ip = clientIp(request);
        if (limiter != null) {
            RateLimitCounterService.State st = limiter.hit(RateLimitCounterService.key(RATE_SCOPE, ip),
                    new RateLimitCounterService.Limit(60_000L, ratePerMinute, 60_000L));
            if (st.attempts() > ratePerMinute) {
                long wait = Math.max(1L, (st.blockedUntil() - System.currentTimeMillis() + 999) / 1000);
                return fail(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", Msg.t(
                        "Çok fazla istek — " + wait + " sn sonra yeniden deneyin.",
                        "Too many requests — retry in " + wait + " s."));
            }
        }

        // Kapılar ad çözümlemesinden ÖNCE (2026-12-24 prod kapısı): IP başına süren denetim yuvası ve pod geneli izin
        // alınmadan sunucuya DNS sorgusu yaptırılamaz; ikisi de aynı finally'de bırakılır.
        if (!enterIp(ip)) {
            return fail(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", Msg.t(
                    "Aynı anda en çok " + MAX_IN_FLIGHT_PER_IP + " denetim çalıştırılabilir — süren denetim bitince yeniden deneyin.",
                    "At most " + MAX_IN_FLIGHT_PER_IP + " checks can run at once — retry when the running check finishes."));
        }
        if (!concurrency.tryAcquire()) {
            leaveIp(ip);
            return busy();
        }
        List<String> ips;
        Map<String, Object> raw;
        try {
            try {
                ips = publicAddressesBounded(host);
            } catch (UnknownHostException e) {
                // Proxy yolunda ad yerelde çözülemeyebilir (kurum DNS'i dış adları çözmüyor): CONNECT adla gider, proxy kendi
                // çözer ve kendi politikasını uygular. Doğrudan yolda çözülemeyen (ya da süresinde çözülemeyen) ad denetlenemez.
                if (proxy == null) {
                    return fail(HttpStatus.UNPROCESSABLE_ENTITY, "UNRESOLVABLE", Msg.t(
                            "Alan adı çözümlenemedi.", "The domain name could not be resolved."));
                }
                ips = List.of();
            } catch (IllegalArgumentException e) {
                return fail(HttpStatus.FORBIDDEN, "NOT_PUBLIC", allowInternal
                        ? Msg.t("Bu adres denetlenemez (loopback, link-local ya da ayrılmış aralık).",
                                "This address can't be checked (loopback, link-local or a reserved range).")
                        : Msg.t("Bu denetleyici yalnız internete açık (public) adresleri kontrol eder.",
                                "This checker only tests publicly routable addresses."));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                return busy();
            }
            // "default" TLS kipi: tarayıcı gibi TLS 1.3 dâhil en iyisini anlaşır (izleme taramasının "browser" kipi TLS 1.2'ye zorlar).
            raw = proxy != null
                    ? checker.checkViaProxy(host, PORT, proxy, "default", timeoutSeconds)
                    : checker.checkPinned(host, PORT, ips, "default", timeoutSeconds);
        } finally {
            concurrency.release();
            leaveIp(ip);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if (PUBLIC_FIELDS.contains(e.getKey())) data.put(e.getKey(), e.getValue());
        }
        data.put("domain", host);
        data.put("port", PORT);
        if (!ips.isEmpty()) data.put("resolved_ip", ips.get(0));
        data.put("via", proxy != null ? "proxy" : "direct");
        if (!"error".equals(raw.get("status"))) CertificateController.putPreviewAssessment(host, data);
        data.put("chrome_p256_enforcement", com.sitemonitor.service.crypto.ChromeP256CaRule.ENFORCEMENT.toString());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", data);
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    /** IP başına sürmekte olan denetim sayacı: sınır doluysa false (sayaç artmaz). */
    boolean enterIp(String ip) {
        boolean[] ok = { false };
        inFlight.compute(ip == null ? "" : ip, (k, n) -> {
            int cur = n == null ? 0 : n;
            if (cur >= MAX_IN_FLIGHT_PER_IP) return n;
            ok[0] = true;
            return cur + 1;
        });
        return ok[0];
    }

    void leaveIp(String ip) {
        inFlight.computeIfPresent(ip == null ? "" : ip, (k, n) -> n <= 1 ? null : n - 1);
    }

    /** Test dikişi: sürmekte olan denetimi olan IP sayısı. */
    int inFlightIps() {
        return inFlight.size();
    }

    /** Kullanıcı girdisi → küçük harfli ASCII alan adı ya da null. URL yapıştırılırsa ana bilgisayar kısmı alınır. */
    static String normalizeHost(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 2048) return null;
        try {
            if (s.contains("://")) {
                String h = URI.create(s).getHost();
                if (h == null) return null;
                s = h;
            } else {
                int cut = s.length();
                for (char c : new char[] {'/', '?', '#'}) {
                    int i = s.indexOf(c);
                    if (i >= 0) cut = Math.min(cut, i);
                }
                s = s.substring(0, cut);
                if (s.indexOf(':') >= 0) return null;               // port ya da IPv6 literal
            }
            if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
            s = IDN.toASCII(s, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
        if (IPV4_LITERAL.matcher(s).matches()) return null;
        return HOSTNAME.matcher(s).matches() ? s : null;
    }

    /** Adın bütün adresleri; biri bile public değilse {@link IllegalArgumentException}. En çok 4 adres döner. */
    List<String> publicAddresses(String host) throws UnknownHostException {
        InetAddress[] all = resolve(host);
        if (all == null || all.length == 0) throw new UnknownHostException(host);
        List<String> out = new ArrayList<>();
        for (InetAddress a : all) {
            String reason = nonPublicReason(a);
            if (reason != null && !(allowInternal && INTERNAL_REASONS.contains(reason))) {
                throw new IllegalArgumentException("non-public");
            }
            if (out.size() < 4) out.add(a.getHostAddress());
        }
        return out;
    }

    /**
     * {@link #publicAddresses} — ama çözümleme {@link #resolvePool} üzerinde ve en çok {@link #resolveTimeoutMs} bekleyerek.
     * Süre dolarsa iş iptal edilir (kesilemeyen çözümleme iş parçacığını tutmaya devam eder; havuz sınırlı) ve
     * {@link UnknownHostException} atılır. Havuz doluysa {@link java.util.concurrent.RejectedExecutionException}.
     */
    List<String> publicAddressesBounded(String host) throws UnknownHostException {
        java.util.concurrent.Future<List<String>> f = resolvePool.submit(() -> publicAddresses(host));
        try {
            return f.get(Math.max(1L, resolveTimeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            f.cancel(true);
            throw new UnknownHostException(host);
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw new UnknownHostException(host);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof UnknownHostException u) throw u;
            if (c instanceof IllegalArgumentException iae) throw iae;
            if (c instanceof SecurityException) throw new UnknownHostException(host);
            if (c instanceof RuntimeException re) throw re;
            throw new UnknownHostException(host);
        }
    }

    /** Test dikişi: çözümleme havuzunda şu an çalışan iş sayısı. */
    int activeResolves() {
        return resolvePool.getActiveCount();
    }

    /** Test dikişi: pod genelindeki boş izin sayısı. */
    int availablePermits() {
        return concurrency.availablePermits();
    }

    InetAddress[] resolve(String host) throws UnknownHostException {
        return InetAddress.getAllByName(host);
    }

    /** {@link #allowInternal} açıkken izin verilen iç aralık nedenleri. */
    static final Set<String> INTERNAL_REASONS = Set.of("private", "ula", "cgnat");

    /** SAF: adres public değilse nedeni, public ise null. */
    static String nonPublicReason(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress()) return "loopback";
        if (a.isLinkLocalAddress()) return "link-local";
        if (a.isSiteLocalAddress()) return "private";
        if (a.isMulticastAddress()) return "multicast";
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            int o0 = b[0] & 0xFF, o1 = b[1] & 0xFF, o2 = b[2] & 0xFF;
            if (o0 == 0) return "this-network";
            if (o0 == 100 && o1 >= 64 && o1 <= 127) return "cgnat";
            if (o0 == 192 && o1 == 0 && o2 == 0) return "ietf";
            if (o0 == 192 && o1 == 0 && o2 == 2) return "documentation";
            if (o0 == 198 && (o1 == 18 || o1 == 19)) return "benchmark";
            if (o0 == 198 && o1 == 51 && o2 == 100) return "documentation";
            if (o0 == 203 && o1 == 0 && o2 == 113) return "documentation";
            if (o0 >= 240) return "reserved";
            return null;
        }
        if (a instanceof Inet6Address) {
            int h0 = b[0] & 0xFF, h1 = b[1] & 0xFF;
            if ((h0 & 0xFE) == 0xFC) return "ula";
            if (h0 == 0x20 && h1 == 0x01 && (b[2] & 0xFF) == 0x0D && (b[3] & 0xFF) == 0xB8) return "documentation";
            boolean v4Embedded = true;                                 // ::ffff:a.b.c.d ve ::a.b.c.d
            for (int i = 0; i < 10; i++) if (b[i] != 0) { v4Embedded = false; break; }
            if (v4Embedded) return "ipv4-embedded";
            if (h0 == 0x00 || h0 == 0x01) return "reserved";            // ::/8 (NAT64 64:ff9b::/96 dâhil) ve 100::/8
            if (h0 == 0x20 && h1 == 0x02) return "6to4";                // iç IPv4'e tünel olabilir
            if (h0 == 0x20 && h1 == 0x01) {
                int h2 = b[2] & 0xFF, h3 = b[3] & 0xFF;
                if (h2 == 0x00 && h3 == 0x00) return "teredo";          // 2001:0000::/32 — iç IPv4'e tünel olabilir
                if (h2 == 0x00 && ((h3 & 0xF0) == 0x10 || (h3 & 0xF0) == 0x20)) return "orchid"; // 2001:10::/28, 2001:20::/28
            }
            return null;
        }
        return "unknown";
    }

    private String clientIp(HttpServletRequest request) {
        try {
            String ip = ipResolver == null ? null : ipResolver.resolve(request);
            return ip == null || ip.isBlank() ? request.getRemoteAddr() : ip.trim();
        } catch (Exception e) {
            return request.getRemoteAddr();
        }
    }

    private static ResponseEntity<Map<String, Object>> busy() {
        return fail(HttpStatus.SERVICE_UNAVAILABLE, "BUSY", Msg.t(
                "Denetleyici şu an meşgul — birkaç saniye sonra yeniden deneyin.",
                "The checker is busy — retry in a few seconds."));
    }

    private static ResponseEntity<Map<String, Object>> fail(HttpStatus status, String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", false);
        m.put("code", code);
        m.put("error", message);
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(m);
    }
}
