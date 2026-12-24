package com.sitemonitor.service;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import javax.net.ssl.*;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CompletableFuture;

@Slf4j
@Service
@RequiredArgsConstructor
public class CertificateCheckerService {

    private final ChainValidationService chainValidator;
    private final DnsCheckerService dnsCheckerService;
    private final ObjectMapper objectMapper;
    private final TrustEvaluator trustEvaluator;
    private final SsrfGuard ssrfGuard;
    private final ProxySettings proxySettings;

    @Value("${site.monitor.check-timeout-seconds:6}")
    private int timeoutSeconds;

    @Value("${site.monitor.warning-days:30}")
    private int warningDays;

    /** Retry transient (NETWORK class) failures once before declaring the cert
     *  unreachable. Eliminates false-positive CRITICAL alarms from WAF resets
     *  and rate-limit hiccups. SSL/DNS/CERT errors are never retried — they
     *  represent real issues that don't self-heal in 1s. */
    @Value("${site.monitor.check.retry-on-transient:true}")
    private boolean retryOnTransient;

    @Value("${site.monitor.check.retry-delay-ms:1000}")
    private long retryDelayMs;

    @Value("${site.monitor.check.max-attempts:2}")
    private int maxAttempts;

    /** Retry with an ALTERNATE combo (flipped TLS mode and/or direct↔proxy
     *  path) instead of repeating identical parameters. Deterministic blocks
     *  (WAF JA3 drop, egress firewall RST) never self-heal on an identical
     *  retry; varying the combo gives the second attempt a real chance. */
    @Value("${site.monitor.check.retry-fallback:true}")
    private boolean retryFallback;

    /** TLS handshake fingerprint mode.
     *  - "browser" (default): force TLS 1.2 + ALPN [h2, http/1.1] so the
     *    ClientHello looks like Chrome/Firefox. Many WAFs (Akamai/F5/Imperva)
     *    fingerprint and RST connections that look like raw Java SSL.
     *    Observed in akbank prod where 2 WAF-fronted domains kept resetting
     *    despite the same servers accepting browsers + dev-PC handshakes.
     *  - "default": no overrides; whatever Java 21 negotiates (TLS 1.3 by
     *    default). Use this if you suspect the browser-style override is
     *    causing handshake incompatibility with very old peers. */
    @Value("${site.monitor.check.tls-mode:browser}")
    private String tlsMode;

    /** Kuantum sonrası hibrit anahtar değişimi sondası ({@link com.sitemonitor.service.crypto.PqKeyExchangeProbe}).
     *  Tam (hafif olmayan) kontrolde koşar — vekil yolunda CONNECT tüneliyle; false = hiç koşmaz, alan boş kalır. */
    @Value("${site.monitor.check.pq-probe.enabled:true}")
    private boolean pqProbeEnabled = true;

    /** Sondanın bağlantı + okuma tavanı (ms); kontrol zaman aşımından uzun olmaz. */
    private static final int PQ_PROBE_MAX_TIMEOUT_MS = 5_000;

    private static final String[] BROWSER_TLS_PROTOCOLS = { "TLSv1.2" };
    private static final String[] BROWSER_ALPN          = { "h2", "http/1.1" };

    /**
     * Sertifika ÇEKİMİ için trust-all soket factory'si. Bir izleme aracının, zincir public CA ile
     * doğrulanmasa bile (kurumsal/iç CA, self-signed) sertifikayı OKUYUP süre/zincir/ayrıntıyı
     * raporlayabilmesi gerekir. Güven, okunan zincir üzerinde AYRI bir adımda {@link TrustEvaluator}
     * ile değerlendirilir ({@code trust_status}); handshake artık güveni zorlamaz. (Aynı desen:
     * HstsDiagnosticsService.buildTrustAll, LdapDirectoryService.TRUST_ALL.)
     */
    private static final SSLSocketFactory TRUST_ALL_FACTORY = buildTrustAllFactory();

    private static SSLSocketFactory buildTrustAllFactory() {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{ new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, new java.security.SecureRandom());
            return ctx.getSocketFactory();
        } catch (Exception e) {
            return (SSLSocketFactory) SSLSocketFactory.getDefault();
        }
    }

    @Value("${site.monitor.proxy.host:}")     private String proxyHost;
    @Value("${site.monitor.proxy.port:0}")    private int    proxyPort;
    @Value("${site.monitor.proxy.user:}")     private String proxyUser;
    @Value("${site.monitor.proxy.pass:}")     private String proxyPass;
    @Value("${site.monitor.proxy.no-proxy:}") private String noProxyList;
    /** Direct kontrol TCP düzeyinde başarısız olunca OTOMATİK proxy'ye düşülsün mü? VARSAYILAN KAPALI:
     *  domain'in "Proxy Üzerinden Kontrol Et = Hayır" tercihi kesin onurlanır (aksi halde internal domain'ler
     *  DMZ proxy'sine yönlenip yanlış "Proxy" etiketi + timeout veriyordu). Eski davranış global açılarak geri alınır. */
    @Value("${site.monitor.proxy.auto-fallback:false}") private boolean autoProxyFallback;

    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    // Anahtar kullanımı / EKU adları ve sertifika politikası OID'leri CertificateFacts'e taşındı (2026-10-06).

    @Async("certCheckExecutor")
    public CompletableFuture<Map<String, Object>> checkAsync(String domain, int port) {
        return checkAsync(domain, port, false);
    }

    @Async("certCheckExecutor")
    public CompletableFuture<Map<String, Object>> checkAsync(String domain, int port, boolean forceProxy) {
        return CompletableFuture.completedFuture(check(domain, port, forceProxy));
    }

    @Async("certCheckExecutor")
    public CompletableFuture<Map<String, Object>> checkAsync(String domain, int port, boolean forceProxy, String tlsModeOverride) {
        return CompletableFuture.completedFuture(check(domain, port, forceProxy, tlsModeOverride));
    }

    /** Zamanlanmış süpürme yolu — kayda özgü zaman aşımı burada da geçerli olmalı; yalnız
     *  elle tetiklemede uygulamak, kullanıcının ayarını süpürmede sessizce yok saymak olurdu. */
    @Async("certCheckExecutor")
    public CompletableFuture<Map<String, Object>> checkAsync(String domain, int port, boolean forceProxy,
                                                             String tlsModeOverride, Integer timeoutOverride) {
        return CompletableFuture.completedFuture(check(domain, port, forceProxy, tlsModeOverride, timeoutOverride));
    }

    public Map<String, Object> check(String domain, int port) {
        return check(domain, port, false);
    }

    public Map<String, Object> check(String domain, int port, boolean forceProxy) {
        return check(domain, port, forceProxy, null);
    }

    public Map<String, Object> check(String domain, int port, boolean forceProxy, String tlsModeOverride) {
        return check(domain, port, forceProxy, tlsModeOverride, null);
    }

    /**
     * @param timeoutOverride kayda özgü zaman aşımı (sn); {@code null} → global ayar.
     *
     * <p>Neden kayıt bazlı: global {@code check-timeout-seconds} 6 sn. Yavaş ama ÇALIŞAN bir
     * iç hedef için bu yetmiyor ve kullanıcı o tek kayıt için süreyi uzatamıyordu — tek çare
     * tüm envanteri yavaşlatan global ayarı büyütmekti.
     */
    public Map<String, Object> check(String domain, int port, boolean forceProxy,
                                     String tlsModeOverride, Integer timeoutOverride) {
        // SSRF: hedef host'u bağlanmadan önce doğrula (cloud-metadata/loopback/link-local blok; iç ağ ayara bağlı).
        try {
            ssrfGuard.validate(domain);
        } catch (SsrfGuard.UnresolvableHostException ue) {
            // DNS'te çözülmeyen host bir POLİTİKA reddi değil, ulaşılamazlıktır (CHECKS-2, 2026-10-22): sınıf DNS olmalı.
            // BLOCKED yazıldığında alarm seviyesi KRİTİK'e düşüyordu (yalnız NETWORK/DNS "erişilemedi" = UYARI). Biçim aşağıdaki
            // UnknownHostException dalıyla aynı.
            Map<String, Object> r = errorWithClass(domain, "Domain resolution failed", "DNS", "dns", List.of());
            // Son inceleme 2026-10-22: çözülmeyen ad (NXDOMAIN — kaldırılmış / yanlış yazılmış host) GERÇEK bir bulgudur, çıkış
            // (egress) kesintisi değil. Toplu ağ kesintisi oranına SAYILMAZ (20.165.0'da BLOCKED'dı, sayılmıyordu): küçük bir
            // turda ≥ 3 ve ≥ %50 böyle host sahte "ağ kesintisi" açıp yönetici postası atıyor, turun alarmlarını bastırıyordu.
            r.put(UNRESOLVABLE_HOST, true);
            return r;
        } catch (SsrfGuard.BlockedException be) {
            return errorWithClass(domain, be.getMessage(), "BLOCKED");
        }
        CheckOptions opts = resolveOptions(forceProxy, tlsModeOverride, domain, timeoutOverride);
        return withStartTlsPq(domain, port, checkAttempts(domain, port, opts), opts.timeoutSeconds());
    }

    /** Deneme döngüsü (SSRF doğrulamasından sonra) — {@link #check(String, int, boolean, String, Integer)}. */
    private Map<String, Object> checkAttempts(String domain, int port, CheckOptions opts) {
        long attemptsStartMs = System.currentTimeMillis();
        // Deneme sayısı SAYILIR, sabit yazılmaz: rakam mesajda kullanıcıya gösteriliyor ve
        // sabit bir literal, kod bir gün gerçekten döngüye dönerse sessizce yalan söylerdi.
        int attemptsMade = 1;
        Map<String, Object> result = tryCheckOnce(domain, port, opts);

        if (!retryOnTransient) return result;
        // Ayar KAC diyorsa o kadar denenir. Eskiden burada dongu YOKTU: maxAttempts yalnizca
        // "yeniden deneme acik mi" kapisiydi ve 2'den buyuk her deger SESSIZCE yok sayiliyordu
        // (3 yazan da 10 yazan da 2 deneme aliyordu). Ayarin adi ile davranisi ayrisiyordu.
        int maxTries = Math.min(Math.max(maxAttempts, 1), MAX_ATTEMPTS_CAP);
        if (maxTries < 2) return result;

        CheckOptions currentOpts = opts;
        Map<String, Object> latest = result;

        while (attemptsMade < maxTries && isTransientError(latest)) {
            CheckOptions nextOpts = retryFallback ? chooseFallback(currentOpts, latest, domain) : currentOpts;
            if (!nextOpts.equals(currentOpts)) {
                log.info("Certificate check fallback retry: domain={} from={} to={} attempt={} prev_stage={} prev_error={}",
                        domain, currentOpts.describe(), nextOpts.describe(), attemptsMade + 1,
                        latest.get("error_stage"), truncate((String) latest.get("error"), 100));
            } else {
                log.info("Certificate check retry: domain={} attempt={} prev_class={} prev_error={}",
                        domain, attemptsMade + 1, latest.get("error_class"),
                        truncate((String) latest.get("error"), 100));
            }

            try { Thread.sleep(retryDelayMs); }
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return latest;          // kesildi: elimizdeki EN SON sonucu dondur
            }

            attemptsMade++;
            Map<String, Object> attempt = tryCheckOnce(domain, port, nextOpts);
            // Yedek yol raporu ILK secenege gore yazilir: kullanici "neyle basladi, neye dondu"
            // gormeli; ara adimi gostermek zinciri okunmaz yapardi.
            if (!nextOpts.equals(opts)) {
                attempt.put("retry_fallback", opts.describe() + "→" + nextOpts.describe());
            }
            currentOpts = nextOpts;
            latest = attempt;
        }

        if (attemptsMade == 1) return latest;   // hic yeniden denenmedi (kalici hata)

        if ("error".equals(latest.get("status"))) {
            latest.put("retry_attempted", true);
            // Kullanici ekranda sayacin 11-12 sn'ye ciktigini gorup hatada "6s" yazinca hakli
            // olarak "hangisi dogru" diye soruyor. Ikisi de dogru: 6 sn DENEME BASINA zaman
            // asimi, 11-12 sn ise denemelerin toplami + aradaki beklemeler. Iliski mesajda
            // yazili olmazsa celiski gibi okunuyor.
            latest.put("attempts_total", attemptsMade);
            latest.put("attempts_elapsed_ms", System.currentTimeMillis() - attemptsStartMs);
            Object err = latest.get("error");
            if (err instanceof String e && !e.contains("attempt")) {
                latest.put("error", e + " · " + attemptsMade + " attempts, "
                        + Math.round((System.currentTimeMillis() - attemptsStartMs) / 1000.0) + "s total");
            }
            log.warn("Certificate check failed after {} attempts: domain={} via={} tlsMode={} final_error={}",
                    attemptsMade, domain, currentOpts.viaProxy() ? "proxy" : "direct", currentOpts.tlsMode(),
                    truncate((String) latest.get("error"), 200));
        } else {
            latest.put("retry_recovered", true);
            latest.put("attempts_total", attemptsMade);
            log.info("Certificate check recovered on attempt {}: domain={} via={} tlsMode={}",
                    attemptsMade, domain, currentOpts.viaProxy() ? "proxy" : "direct", currentOpts.tlsMode());
        }
        return latest;
    }

    /**
     * Deneme sayisi tavani. Her deneme zaman asimi kadar surebilir; kayit bazli zaman asimi
     * 60 sn'ye kadar cikabildigi icin sinirsiz deneme tek bir hedefte supurmeyi dakikalarca
     * kilitlerdi.
     */
    static final int MAX_ATTEMPTS_CAP = 5;

    /** Decision table for the alternate-combo retry, evaluated top-down:
     *  1. TLS handshake stalls (no ServerHello: timeout/reset) → flip TLS mode,
     *     same path — JA3 fingerprint suspicion; a different ClientHello shape
     *     may pass the WAF.
     *  2. direct TCP-level block + proxy available → go via proxy.
     *  3. proxy itself unreachable / tunnel failed → go direct.
     *  4. otherwise → identical parameters (legacy behavior). */
    CheckOptions chooseFallback(CheckOptions prev, Map<String, Object> result, String domain) {
        String stage = String.valueOf(result.getOrDefault("error_stage", ""));
        String msg = ((String) result.getOrDefault("error", "")).toLowerCase();

        if ("tls-handshake".equals(stage)) {
            return prev.withTlsMode(
                "browser".equalsIgnoreCase(prev.tlsMode()) ? "default" : "browser");
        }
        // Direct TCP bloğu + proxy yapılandırılmış → proxy'ye düş. YALNIZ auto-fallback global açıksa:
        // varsayılan kapalı, böylece per-domain "Proxy Üzerinden Kontrol Et = Hayır" tercihi EZİLMEZ.
        if (autoProxyFallback && !prev.viaProxy() && "tcp-connect".equals(stage)
                && (msg.contains("reset") || msg.contains("refused")
                    || msg.contains("no route") || msg.contains("timeout"))
                && proxyEnabled() && !shouldBypassProxy(domain)) {
            return prev.withViaProxy(true);
        }
        if (prev.viaProxy() && ("proxy-connect".equals(stage) || "tcp-connect".equals(stage))) {
            return prev.withViaProxy(false);
        }
        return prev;
    }

    /** Returns true iff this failure is a transient NETWORK-class symptom worth
     *  retrying. SSL handshake, DNS, and cert errors are NOT retried. */
    boolean isTransientError(Map<String, Object> result) {
        if (!"error".equals(result.get("status"))) return false;
        if (!"NETWORK".equals(result.get("error_class"))) return false;
        String msg = ((String) result.getOrDefault("error", "")).toLowerCase();
        return msg.contains("connection reset")
            || msg.contains("connection refused")
            || msg.contains("timeout")
            || msg.contains("no route to host")
            || msg.contains("socket closed")
            || msg.contains("broken pipe");
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    /** Fully-resolved parameters for one connection attempt. {@code viaProxy}
     *  is the FINAL decision (global proxy config + no-proxy bypass already
     *  applied). {@code lightweight} skips chain/revocation/HSTS/DNS
     *  enrichment — used by connection diagnostics so probe combos don't pay
     *  OCSP/CRL/HEAD round-trips. */
    /** Proxy ucu; {@code user} boşsa kimlik doğrulaması yok. */
    public record ProxyEndpoint(String host, int port, String user, String pass) {
        public ProxyEndpoint {
            if (host == null || host.isBlank() || port <= 0 || port > 65535) throw new IllegalArgumentException("proxy");
        }
        @Override public String toString() { return "ProxyEndpoint[" + host + ":" + port + "]"; }   // parola log'a düşmez
    }

    /** {@code proxy} null = sunucunun kendi proxy ayarı ({@code site.monitor.proxy.*}). */
    record CheckOptions(boolean viaProxy, String tlsMode, int timeoutSeconds, boolean lightweight, ProxyEndpoint proxy,
                        PublicMode pub) {
        CheckOptions(boolean viaProxy, String tlsMode, int timeoutSeconds, boolean lightweight) {
            this(viaProxy, tlsMode, timeoutSeconds, lightweight, null, null);
        }

        CheckOptions(boolean viaProxy, String tlsMode, int timeoutSeconds, boolean lightweight, ProxyEndpoint proxy) {
            this(viaProxy, tlsMode, timeoutSeconds, lightweight, proxy, null);
        }

        CheckOptions withViaProxy(boolean v) { return new CheckOptions(v, tlsMode, timeoutSeconds, lightweight, proxy, pub); }
        CheckOptions withTlsMode(String m)   { return new CheckOptions(viaProxy, m, timeoutSeconds, lightweight, proxy, pub); }

        String describe() { return (viaProxy ? "proxy" : "direct") + "/" + tlsMode; }
    }

    CheckOptions resolveOptions(boolean forceProxy, String tlsModeOverride, String domain) {
        return resolveOptions(forceProxy, tlsModeOverride, domain, null);
    }

    CheckOptions resolveOptions(boolean forceProxy, String tlsModeOverride, String domain,
                                Integer timeoutOverride) {
        boolean viaProxy = forceProxy && proxyEnabled() && !shouldBypassProxy(domain);
        String mode = (tlsModeOverride != null && !tlsModeOverride.isBlank()) ? tlsModeOverride : tlsMode;
        // 0/negatif "sınırsız" değil GEÇERSİZ sayılır: sıfır zaman aşımı her kontrolü anında
        // düşürürdü. Tavan da var — tek kayıt yüzünden süpürme kilitlenmesin.
        int timeout = (timeoutOverride != null && timeoutOverride > 0)
                ? Math.min(timeoutOverride, MAX_TIMEOUT_SECONDS) : timeoutSeconds;
        return new CheckOptions(viaProxy, mode, timeout, false);
    }

    /**
     * Herkese açık (oturumsuz) denetleyici kipi — 2026-12-24 güvenlik incelemesi. Ana TLS soketi zaten doğrulanmış IP'lere
     * (ya da statik proxy'ye) sabitliydi; yan istekler ise uygulama geneli kuralla gidiyordu: HSTS HEAD'i yönlendirmeleri
     * iç adreslere izliyor, OCSP/CRL sertifikanın yazdığı adreslere çıkıyor (5 MB'lık listeleri paylaşılan önbelleğe
     * dolduruyor), proxy yolunda sunucunun proxy kimlik bilgisi gidiyordu. Bu kipte:
     * <ul>
     *   <li>OCSP/CRL ağ çağrısı YAPILMAZ — iptal durumu {@link RevocationReason#NOT_CHECKED} (yalnız ağsız ön karar);</li>
     *   <li>HSTS yalnız AYNI ada, AYNI porta ve doğrulanmış IP'lere (ya da statik proxy'ye, kimlik bilgisiz) sorulur;
     *       başka hosta yönlendirme izlenmez, karar verilemezse {@code hsts} null (bilinmiyor);</li>
     *   <li>DNS zenginleştirmesi yapılmaz, PQ sondası doğrulanmış IP'ye / statik proxy'ye gider;</li>
     *   <li>bütün kontrol {@link #PUBLIC_TOTAL_MS} ile sınırlıdır (ana soket süre sonunda kapatılır).</li>
     * </ul>
     */
    record PublicMode(long deadlineMs, List<String> pinnedIps) {
        long remainingMs() { return deadlineMs - System.currentTimeMillis(); }
    }

    /** Herkese açık denetimin TOPLAM süre tavanı (ms): bağlantı + el sıkışma + PQ sondası + HSTS. */
    static final long PUBLIC_TOTAL_MS = 30_000L;
    /** Test dikişi — üretimde sabitin değeri. */
    long publicTotalMs = PUBLIC_TOTAL_MS;

    /** Kayıt bazlı zaman aşımı tavanı — iki deneme yapıldığı için gerçek bekleme bunun 2 katına yaklaşır. */
    static final int MAX_TIMEOUT_SECONDS = 60;

    Map<String, Object> tryCheckOnce(String domain, int port, boolean forceProxy) {
        return tryCheckOnce(domain, port, resolveOptions(forceProxy, null, domain));
    }

    Map<String, Object> tryCheckOnce(String domain, int port, CheckOptions opts) {
        long startMs = System.currentTimeMillis();
        Map<String, Object> result = doTryCheckOnce(domain, port, opts, startMs);
        result.put("via", opts.viaProxy() ? "proxy" : "direct");
        result.put("tls_mode_used", opts.tlsMode());
        result.put("elapsed_ms", System.currentTimeMillis() - startMs);
        return result;
    }

    /**
     * Herkese açık TLS denetleyicisi ({@code PublicTlsCheckController}): ÖNCEDEN DOĞRULANMIŞ IP'lere sabitlenmiş, doğrudan
     * (proxy'siz), tek denemeli tam kontrol. Ad burada YENİDEN çözülmez — doğrulama ile bağlantı arasında DNS yeniden
     * bağlama (rebinding) ile iç adrese yönlendirme yapılamaz. SNI = {@code domain}. Hiçbir şey yazılmaz.
     */
    public Map<String, Object> checkPinned(String domain, int port, List<String> pinnedIps, String tlsModeOverride,
                                           int timeoutSec) {
        if (pinnedIps == null || pinnedIps.isEmpty()) throw new IllegalArgumentException("pinnedIps");
        String mode = tlsModeOverride == null || tlsModeOverride.isBlank() ? tlsMode : tlsModeOverride;
        long startMs = System.currentTimeMillis();
        List<String> ips = List.copyOf(pinnedIps);
        PublicMode pub = new PublicMode(startMs + publicTotalMs, ips);
        CheckOptions opts = new CheckOptions(false, mode, Math.max(1, Math.min(timeoutSec, MAX_TIMEOUT_SECONDS)), false,
                null, pub);
        Map<String, Object> result = publicTimeLimit(doTryCheckOnce(domain, port, opts, startMs, ips), pub);
        result.put("via", "direct");
        result.put("tls_mode_used", opts.tlsMode());
        result.put("elapsed_ms", System.currentTimeMillis() - startMs);
        return result;
    }

    /**
     * Herkese açık denetleyicinin PROXY yolu: verilen proxy ucu üzerinden ({@code CONNECT domain:port}, kimlik bilgisi
     * YOK), tek deneme. Ad doğrulaması çağıranda yapılır; proxy kendi çözer ve kendi politikasını uygular.
     */
    public Map<String, Object> checkViaProxy(String domain, int port, ProxyEndpoint proxy, String tlsModeOverride,
                                             int timeoutSec) {
        if (proxy == null) throw new IllegalArgumentException("proxy");
        String mode = tlsModeOverride == null || tlsModeOverride.isBlank() ? tlsMode : tlsModeOverride;
        long startMs = System.currentTimeMillis();
        PublicMode pub = new PublicMode(startMs + publicTotalMs, List.of());
        CheckOptions opts = new CheckOptions(true, mode, Math.max(1, Math.min(timeoutSec, MAX_TIMEOUT_SECONDS)), false,
                proxy, pub);
        Map<String, Object> result = publicTimeLimit(doTryCheckOnce(domain, port, opts, startMs, List.of()), pub);
        result.put("via", "proxy");
        result.put("tls_mode_used", opts.tlsMode());
        result.put("elapsed_ms", System.currentTimeMillis() - startMs);
        return result;
    }

    /** Toplam süre dolduğu için kesilen herkese açık kontrol hatası, soket hatası değil SÜRE hatası olarak yazılır. */
    private Map<String, Object> publicTimeLimit(Map<String, Object> result, PublicMode pub) {
        if ("error".equals(result.get("status")) && pub.remainingMs() <= 0) {
            result.put("error", "Check exceeded the total time limit (" + (publicTotalMs / 1000) + "s)");
            result.put("error_class", "NETWORK");
        }
        return result;
    }

    private Map<String, Object> doTryCheckOnce(String domain, int port, CheckOptions opts, long startMs) {
        return doTryCheckOnce(domain, port, opts, startMs, null);
    }

    private Map<String, Object> doTryCheckOnce(String domain, int port, CheckOptions opts, long startMs,
                                               List<String> pinnedIps) {
        final boolean useProxy = opts.viaProxy();
        final int timeoutSec = opts.timeoutSeconds();
        List<String> resolvedIps = pinnedIps != null ? pinnedIps : resolveAllIps(domain);
        String stage = "tcp-connect";
        // Actual network route of this attempt (filled once TCP is established,
        // so handshake-stage failures still carry source/peer endpoints).
        Map<String, Object> route = new LinkedHashMap<>();
        route.put("source_ip", null);
        route.put("source_port", null);
        route.put("peer_ip", null);
        route.put("peer_port", null);
        try {
            // Trust-all: sertifikayı her durumda OKU (güven AYRI değerlendirilir → trust_status).
            // İç/kurumsal CA ile imzalı host'lar artık "PKIX path building failed" ile düşmez.
            SSLSocketFactory factory = TRUST_ALL_FACTORY;
            log.debug("Certificate check start: domain={}:{} via={} tlsMode={} resolvedIps={}",
                    domain, port,
                    useProxy ? "proxy(" + proxyHost + ":" + proxyPort + ")" : "direct",
                    opts.tlsMode(), resolvedIps);
            if (useProxy) stage = "proxy-connect";
            // Çok-A: hostname yerine çözümlenen IP'leri sırayla dene (split-VIP host'larda
            // yarısı yanlış IP'ye düşüp Connection refused almasın). SNI aşağıda domain'e set edilir.
            SSLSocket socket = useProxy
                    ? (opts.proxy() != null ? openViaProxy(factory, domain, port, timeoutSec, opts.proxy())
                                            : openViaProxy(factory, domain, port, timeoutSec))
                    : connectFirstReachable(factory, domain, port, timeoutSec, resolvedIps);
            // Herkese açık kip: toplam süre sonunda ana soket kapatılır — el sıkışmayı damla damla yollayan sunucu, okuma
            // başına zaman aşımını yenileyerek denetleyici iznini süresiz tutamaz.
            java.util.concurrent.ScheduledFuture<?> publicWatch = opts.pub() == null ? null
                    : CAPTURE_DEADLINE.schedule(() -> {
                        try { socket.close(); } catch (IOException ignore) { /* zaten kapandı */ }
                    }, Math.max(1L, opts.pub().remainingMs()), java.util.concurrent.TimeUnit.MILLISECONDS);
            try (socket) {
                captureRoute(route, socket);
                socket.setSoTimeout(timeoutSec * 1000);

                SSLParameters params = socket.getSSLParameters();
                params.setServerNames(Collections.singletonList(new SNIHostName(domain)));
                if ("browser".equalsIgnoreCase(opts.tlsMode())) {
                    params.setApplicationProtocols(BROWSER_ALPN);
                    // Protokol kısıtı params üzerinden verilir; aksi halde
                    // socket.setSSLParameters çağrısı default {TLSv1.3, TLSv1.2}
                    // ile geri eziyor (önceki bug). Bkz. fix(cert): TLS protokol kısıtı.
                    params.setProtocols(BROWSER_TLS_PROTOCOLS);
                }
                socket.setSSLParameters(params);

                if (useProxy) {
                    log.info("[cert-proxy] step=tls-handshake-start domain={} sni={} tlsMode={} alpn={} paramsProtocols={} enabledProtocols={} resolvedIps={} timeoutSec={}",
                            domain, domain, opts.tlsMode(),
                            Arrays.toString(params.getApplicationProtocols()),
                            Arrays.toString(params.getProtocols()),
                            Arrays.toString(socket.getEnabledProtocols()),
                            resolvedIps, timeoutSec);
                }
                stage = "tls-handshake";
                long handshakeStart = System.currentTimeMillis();
                socket.startHandshake();
                stage = "cert-ok";
                String tlsVersion = socket.getSession().getProtocol();
                if (useProxy) {
                    log.info("[cert-proxy] step=tls-handshake-done domain={} tlsVersion={} cipher={} peerHost={} peerCerts={} elapsed={}ms",
                            domain, tlsVersion, socket.getSession().getCipherSuite(),
                            socket.getSession().getPeerHost(),
                            socket.getSession().getPeerCertificates().length,
                            System.currentTimeMillis() - handshakeStart);
                }

                Certificate[] peerCerts = socket.getSession().getPeerCertificates();
                if (peerCerts.length == 0) return withRoute(error(domain, "No certificates in chain"), route);

                X509Certificate leaf = (X509Certificate) peerCerts[0];
                Map<String, Object> result = parseLeafCert(leaf, domain);
                result.putAll(route);
                result.put("tls_version", tlsVersion);
                // Tanılama/kök-neden için: anlaşılan cipher + ALPN (JDK TLS yığını farkı görünür olsun)
                result.put("cipher_suite", socket.getSession().getCipherSuite());
                result.put("alpn", socket.getApplicationProtocol());
                // Kuantum sonrası hibrit anahtar değişimi: ana el sıkışması "browser" kipinde TLS 1.2'ye zorlandığı ve
                // JSSE X25519MLKEM768 sunamadığı için AYRI ham bir TLS 1.3 sondası. Ana kontrolün ulaştığı IP'ye gider.
                // Chrome 15 Mart 2027: zinciri ECDSA P-256 anahtarlı bir CA'ya çıkan sertifikaya güvenilmeyecek
                // (tam sayfa uyarı) — YALNIZ Chrome Root Store köküne zincirlenenler; kurum içi PKI PRIVATE olur.
                com.sitemonitor.service.crypto.ChromeP256CaRule.Result p256 =
                        com.sitemonitor.service.crypto.ChromeP256CaRule.evaluate(peerCerts, corporateAnchors());
                result.put("chrome_p256_ca", p256.status());
                if (!p256.subjects().isEmpty()) result.put("chrome_p256_ca_subjects", p256.subjects());
                if (p256.link() != null) result.put("chrome_p256_ca_link", p256.link());
                com.sitemonitor.service.crypto.PqKeyExchangeProbe.Detail pq = opts.pub() != null
                        ? publicPqDetail(opts, route.get("peer_ip"), domain, port, timeoutSec)
                        : pqKeyExchangeDetail(opts.lightweight(), useProxy, route.get("peer_ip"), domain, port, timeoutSec);
                putPqDetail(result, pq);

                String revocation = "UNKNOWN";
                if (opts.lightweight()) {
                    result.put("chain_status", "UNKNOWN");
                    result.put("intermediate_expiry", null);
                    result.put("intermediate_days_remaining", null);
                    result.put("chain", Collections.emptyList());
                    result.put("fingerprint", null);
                    result.put("revocation_status", "UNKNOWN");
                    result.put("revocation_reason", RevocationReason.NOT_CHECKED);   // hafif kontrol iptal SORGULAMAZ
                    result.put("trust_status", "UNKNOWN");
                } else {
                    // Full chain analysis
                    Map<String, Object> chainInfo = chainValidator.analyzeChain(peerCerts);
                    result.put("chain_status", chainInfo.get("chain_status"));
                    result.put("intermediate_expiry", chainInfo.get("intermediate_expiry"));
                    result.put("intermediate_days_remaining", chainInfo.get("intermediate_days_remaining"));
                    result.put("chain", chainInfo.get("chain"));

                    // Fingerprint
                    String fingerprint = chainValidator.calculateFingerprint(leaf);
                    result.put("fingerprint", fingerprint);

                    // Revocation (OCSP then CRL)
                    // + NEDEN (2026-10-08): "UNKNOWN" tek başına sebebi söylemiyordu (adres yok / LDAP / ulaşılamadı).
                    // Herkese açık kip: OCSP/CRL'e ÇIKILMAZ (adresi denetlenen sunucunun sertifikası yazıyor) — yalnız ağsız
                    // ön karar, yoksa NOT_CHECKED ("sorgulanmadı"; hiçbir zaman sahte VALID değil).
                    ChainValidationService.RevocationCheck rc = opts.pub() != null
                            ? publicRevocation(peerCerts)
                            : chainValidator.checkRevocationDetailed(peerCerts);
                    revocation = rc != null && rc.status() != null ? rc.status() : "UNKNOWN";
                    result.put("revocation_status", revocation);
                    if (rc != null && rc.reason() != null) result.put("revocation_reason", rc.reason());
                    if (rc != null && rc.detail() != null) result.put("revocation_detail", rc.detail());

                    // If chain is broken due to intermediate expiry, override chain_status
                    if ("BROKEN".equals(chainInfo.get("chain_status")) && !"REVOKED".equals(revocation)) {
                        result.put("chain_status", "BROKEN");
                    } else if ("REVOKED".equals(revocation)) {
                        result.put("chain_status", "REVOKED");
                    }

                    // Güven değerlendirmesi: zincir varsayılan cacerts VEYA admin CA paketiyle
                    // bir güven köküne bağlanıyor mu? (Çekimi engellemez — yalnız raporlar.)
                    try {
                        X509Certificate[] x509Chain = new X509Certificate[peerCerts.length];
                        for (int ci = 0; ci < peerCerts.length; ci++) {
                            x509Chain[ci] = (X509Certificate) peerCerts[ci];
                        }
                        TrustEvaluator.TrustResult tr = trustEvaluator.evaluate(x509Chain);
                        result.put("trust_status", tr.trusted() ? "TRUSTED" : "UNTRUSTED");
                        if (!tr.trusted()) result.put("trust_error", tr.reason());
                    } catch (Exception te) {
                        result.put("trust_status", "UNKNOWN");
                        log.debug("trust evaluate skipped for {}: {}", domain, te.getMessage());
                    }
                }

                // deployment_status is determined by CertificateService (needs inventory lookup)
                result.put("deployment_status", "UNKNOWN");

                if (opts.lightweight()) {
                    result.put("resolved_ip", resolvedIps.isEmpty() ? null : resolvedIps.get(0));
                    result.put("hsts", null);
                    return result;
                }

                if (opts.pub() != null) {
                    // Herkese açık kip: DNS zenginleştirmesi YOK (ad yeniden çözülmez), HSTS yalnız aynı ada / doğrulanmış
                    // IP'lere ya da statik proxy'ye, kimlik bilgisiz (bkz. PublicMode).
                    result.put("resolved_ip", resolvedIps.isEmpty() ? null : resolvedIps.get(0));
                    PublicHead head = publicHsts(domain, port, opts);
                    result.put("hsts", head.hsts());
                    result.put("http_status", head.finalStatus());
                    return result;
                }

                // DNS resolution IP — use JNDI-based resolver (same as DNS Record Monitoring)
                try {
                    Map<String, Object> dnsResult = dnsCheckerService.check(domain, "A");
                    List<?> addrs = (List<?>) dnsResult.get("values");
                    result.put("resolved_ip",
                        (addrs != null && !addrs.isEmpty()) ? String.valueOf(addrs.get(0)) : null);
                } catch (Exception ignored) {
                    result.put("resolved_ip", null);
                }

                // HSTS check via HTTP HEAD — reuse the SSLSocketFactory that already succeeded
                boolean defaultPort = isDefaultHttpsPort(port);
                HttpURLConnection hc = null;
                try {
                    hc = openHstsFollowingSafely("https://" + domain + "/", useProxy, factory);
                    result.put("hsts", hc.getHeaderField("Strict-Transport-Security") != null);
                    // Aynı HEAD'den HTTP durum kodu — ek istek YOK. "Şimdi Kontrol Et" tablosunda
                    // erişilebilirlik kolonunu besler (sertifika geçerli ama uygulama 503 olabilir).
                    if (defaultPort) result.put("http_status", hc.getResponseCode());
                } catch (Exception e) {
                    log.debug("HSTS check failed for {}: {}", domain, e.getMessage());
                    result.put("hsts", null);
                    if (defaultPort) result.put("http_status", null);
                } finally {
                    if (hc != null) {
                        try { hc.disconnect(); } catch (Exception ignored) { }
                    }
                }
                // CHECKS-10 (2026-10-22): sertifika 443 DIŞINDA bir portta kontrol ediliyorsa (8443 …) erişilebilirlik
                // durumu O PORTUN yanıtıdır — 443'teki başka servisin (ya da dinlemeyen portun) kodu değil. HSTS ise
                // host geneli bir politikadır; yukarıdaki 443 HEAD'inden okunmaya devam eder.
                // Son inceleme 2026-10-22: HEAD yalnız port HTTP konuşuyorsa — el sıkışma ALPN ile h2 / http/1.1 anlaştıysa
                // ya da bilinen bir HTTPS portuysa. LDAPS / SMTPS / IMAPS / AMQPS satırları her saat geçersiz istek alıyor,
                // sessiz sunucu kontrolü 4–15 sn bekletip certCheckExecutor iş parçacığını tutuyordu; orada durum bilinmiyor (null).
                if (!defaultPort) {
                    Object alpn = result.get("alpn");   // el sıkışmada anlaşılan protokol (yukarıda okundu)
                    result.put("http_status", httpLikely(port, alpn == null ? null : alpn.toString())
                            ? httpStatusOnPort(domain, port, useProxy, factory) : null);
                }

                long elapsed = System.currentTimeMillis() - startMs;
                // Map.getOrDefault, anahtar VAR ama değeri null ise varsayılanı DEĞİL null döner →
                // (Integer) null unboxing NPE'si. NPE aşağıdaki genel catch'e düşüp sağlıklı bir
                // sertifikayı "UNKNOWN hata" yapardı; o da determineAlertLevel'da CRITICAL alarm +
                // müdüre e-posta demekti (sahte kritik). Tip-güvenli okuma:
                Object daysRaw = result.get("days_remaining");
                int days = daysRaw instanceof Number n ? n.intValue() : -1;
                boolean warning = Boolean.TRUE.equals(result.get("warning"));
                String issuerCn = (String) result.getOrDefault("issuer_cn", "?");
                String chainStatus = (String) result.getOrDefault("chain_status", "?");

                if (warning) {
                    log.warn("Certificate expiring soon: domain={} days={} issuer={} chain={} elapsed={}ms",
                            domain, days, issuerCn, chainStatus, elapsed);
                } else {
                    log.debug("Certificate OK: domain={} days={} issuer={} chain={} elapsed={}ms",
                            domain, days, issuerCn, chainStatus, elapsed);
                }

                if ("REVOKED".equals(revocation)) {
                    log.warn("Certificate REVOKED: domain={}", domain);
                }
                if ("BROKEN".equals(chainStatus)) {
                    log.warn("Certificate chain BROKEN: domain={}", domain);
                }

                return result;
            } finally {
                if (publicWatch != null) publicWatch.cancel(false);
            }
        } catch (java.net.SocketTimeoutException e) {
            logCheckFailure(useProxy, "timeout", domain, port, startMs, resolvedIps, e);
            return withRoute(errorWithClass(domain,"Connection timeout after " + timeoutSec + "s", "NETWORK", stage, resolvedIps), route);
        } catch (java.net.UnknownHostException e) {
            logCheckFailure(useProxy, "dns-failure", domain, port, startMs, resolvedIps, e);
            return withRoute(errorWithClass(domain,"Domain resolution failed", "DNS", "dns", resolvedIps), route);
        } catch (java.net.ConnectException e) {
            logCheckFailure(useProxy, "connect-refused", domain, port, startMs, resolvedIps, e);
            return withRoute(errorWithClass(domain,"Connection refused/unreachable: " + e.getMessage(), "NETWORK", stage, resolvedIps), route);
        } catch (java.net.NoRouteToHostException e) {
            logCheckFailure(useProxy, "no-route", domain, port, startMs, resolvedIps, e);
            return withRoute(errorWithClass(domain,"No route to host", "NETWORK", stage, resolvedIps), route);
        } catch (java.net.SocketException e) {
            logCheckFailure(useProxy, "socket-error", domain, port, startMs, resolvedIps, e);
            return withRoute(errorWithClass(domain,"Socket error: " + e.getMessage(), "NETWORK", stage, resolvedIps), route);
        } catch (javax.net.ssl.SSLHandshakeException e) {
            logCheckFailure(useProxy, "ssl-handshake", domain, port, startMs, resolvedIps, e);
            return withRoute(errorWithClass(domain,"SSL handshake: " + e.getMessage(), "SSL", stage, resolvedIps), route);
        } catch (javax.net.ssl.SSLException e) {
            logCheckFailure(useProxy, "ssl-error", domain, port, startMs, resolvedIps, e);
            return withRoute(errorWithClass(domain,"SSL Error: " + e.getMessage(), "SSL", stage, resolvedIps), route);
        } catch (IOException e) {
            // openViaProxy wraps tunnel failures (proxy TCP connect / CONNECT
            // response) in plain IOException — NETWORK class so the
            // transient-retry gate and the proxy→direct fallback can apply.
            logCheckFailure(useProxy, "io-error", domain, port, startMs, resolvedIps, e);
            return withRoute(errorWithClass(domain,"I/O error: " + e.getMessage(), "NETWORK", stage, resolvedIps), route);
        } catch (Exception e) {
            // Always log unexpected errors with stack trace, regardless of mode.
            log.error("Certificate check unexpected error: domain={}:{} via={} resolvedIps={} elapsed={}ms",
                    domain, port,
                    useProxy ? "proxy(" + proxyHost + ":" + proxyPort + ")" : "direct",
                    resolvedIps, System.currentTimeMillis() - startMs, e);
            return withRoute(errorWithClass(domain,"Error: " + e.getMessage(), "UNKNOWN", stage, resolvedIps), route);
        }
    }

    /** Records the actual local/peer endpoints of an established socket.
     *  Direct: peer = chosen target IP; proxy: peer = proxy IP (layered
     *  SSLSocket delegates to the underlying raw socket). Network admins use
     *  this to trace "from source_ip:port to peer_ip:port" through firewalls. */
    /**
     * Ayrıntılı PQ sondası (2026-12-11): doğrudan yolda ana kontrolün ulaştığı IP'ye, vekil yolunda aynı vekil
     * üzerinden {@code CONNECT} tüneliyle (SSL denetimi yapan bir vekil tüneli sonlandırırsa sonuç vekilin el sıkışması
     * olur — bu durumda da "sunucunun" değil yolun gördüğü yazılır). Koşmuyorsa null. Hata fırlatmaz.
     */
    com.sitemonitor.service.crypto.PqKeyExchangeProbe.Detail pqKeyExchangeDetail(boolean skip, boolean viaProxy,
            Object peerIp, String domain, int port, int timeoutSec) {
        if (!pqProbeEnabled || skip) return null;
        int timeoutMs = pqTimeoutMs(timeoutSec);
        try {
            // Paket F4 (2026-12-12): büyük (hibrit) ClientHello uyumu dâhil — hibrit cevapsızsa küçük klasik ClientHello
            // denenir (sağlıklı uçta tek bağlantı). Vekil yolunda da aynı CONNECT tüneli.
            if (viaProxy) {
                if (proxySettings == null || !proxySettings.enabled()) return null;
                return com.sitemonitor.service.crypto.PqKeyExchangeProbe.probeWithCompat(
                        (to, onSocket) -> proxySettings.openConnectTunnel(domain, port, to, onSocket), domain, timeoutMs, null);
            }
            String host = peerIp instanceof String s && !s.isBlank() ? s : domain;
            return com.sitemonitor.service.crypto.PqKeyExchangeProbe.probeWithCompat(host, domain, port, timeoutMs, null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static int pqTimeoutMs(int timeoutSec) {
        return Math.max(1_000, Math.min(PQ_PROBE_MAX_TIMEOUT_MS, timeoutSec * 1000));
    }

    /**
     * Herkese açık kipin PQ sondası: doğrudan yolda YALNIZ doğrulanmış IP'ye (ad yeniden çözülmez), proxy yolunda statik
     * proxy ucuna kimlik bilgisiz {@code CONNECT}. Sonda en kötü 3 deneme × 2 × zaman aşımı sürdüğü için zaman aşımı kalan
     * toplam sürenin altıda birini geçmez; 1 sn'den az kaldıysa koşmaz (alanlar boş = bilinmiyor). Hata fırlatmaz.
     */
    com.sitemonitor.service.crypto.PqKeyExchangeProbe.Detail publicPqDetail(CheckOptions opts, Object peerIp,
            String domain, int port, int timeoutSec) {
        if (!pqProbeEnabled || opts.pub() == null) return null;
        long budget = Math.min(pqTimeoutMs(timeoutSec), opts.pub().remainingMs() / 6);
        if (budget < 1_000) return null;
        int timeoutMs = (int) budget;
        try {
            if (opts.viaProxy()) {
                ProxyEndpoint p = opts.proxy();
                if (p == null) return null;
                return com.sitemonitor.service.crypto.PqKeyExchangeProbe.probeWithCompat(
                        (to, onSocket) -> ProxySettings.openTunnel(p.host(), p.port(), null, null, domain, port, to, onSocket),
                        domain, timeoutMs, null);
            }
            String host = peerIp instanceof String s && !s.isBlank() ? s
                    : (opts.pub().pinnedIps().isEmpty() ? null : opts.pub().pinnedIps().get(0));
            if (host == null) return null;
            return com.sitemonitor.service.crypto.PqKeyExchangeProbe.probeWithCompat(host, domain, port, timeoutMs, null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Herkese açık kipin iptal sonucu: ağsız ön karar ya da {@link RevocationReason#NOT_CHECKED} — OCSP/CRL'e çıkılmaz. */
    private ChainValidationService.RevocationCheck publicRevocation(Certificate[] peerCerts) {
        ChainValidationService.RevocationCheck pre = chainValidator.revocationPrecheck(peerCerts);
        return pre != null ? pre : ChainValidationService.RevocationCheck.unknown(RevocationReason.NOT_CHECKED, null);
    }

    /** Herkese açık HSTS yoklamasının sonucu: {@code hsts} true / false / null (bilinmiyor) + son (yönlendirme dışı) durum kodu. */
    record PublicHead(Boolean hsts, Integer finalStatus) {
        static final PublicHead UNKNOWN = new PublicHead(null, null);
    }

    /** Tek HEAD yanıtının okunan kısmı. */
    record RawHead(int status, boolean sts, String location) {}

    /** Herkese açık HEAD yanıt başlıklarının toplam bayt tavanı. */
    static final int PUBLIC_HEAD_MAX_HEADER_BYTES = 16 * 1024;
    /** İzlenen yönlendirmenin yol + sorgu uzunluk tavanı (istek satırı). */
    static final int PUBLIC_HEAD_MAX_PATH = 2048;

    /**
     * Herkese açık kipin HSTS yoklaması: {@code https://domain/} adresine HEAD — doğrudan yolda yalnız DOĞRULANMIŞ IP'lere,
     * proxy yolunda statik proxy'ye kimlik bilgisiz. Yönlendirme yalnız AYNI ad + AYNI port + https ise izlenir (yeni çözümleme
     * yok); başka hosta / porta / şemaya giden yönlendirmede ya da herhangi bir hatada sonuç null (bilinmiyor) — o host'un
     * politikası bu adı bağlamaz ve doğrulanmamış bir adrese bağlantı açılmaz. Başlık bulunduğu her yanıtta true; yönlendirme
     * olmayan bir yanıtta yoksa false. Hop başına süre min({@link #hstsHopTotalMs}, kalan toplam süre).
     */
    PublicHead publicHsts(String domain, int port, CheckOptions opts) {
        String path = "/";
        try {
            for (int hop = 0; hop < SafeRedirect.MAX_HOPS; hop++) {
                long remaining = opts.pub().remainingMs();
                if (remaining < 500) return PublicHead.UNKNOWN;
                RawHead r = publicHead(domain, port, path, opts, Math.min(hstsHopTotalMs, remaining));
                boolean redirect = SafeRedirect.isRedirect(r.status());
                if (r.sts()) return new PublicHead(true, redirect ? null : r.status());
                if (!redirect) return new PublicHead(false, r.status());
                URI cur = URI.create("https://" + domain + (isDefaultHttpsPort(port) ? "" : ":" + port) + path);
                URI next = SafeRedirect.nextHop(cur, r.location());
                if (next == null || !"https".equalsIgnoreCase(next.getScheme()) || next.getHost() == null
                        || !domain.equalsIgnoreCase(next.getHost())
                        || (next.getPort() == -1 ? 443 : next.getPort()) != port) {
                    return PublicHead.UNKNOWN;
                }
                String rawPath = next.getRawPath();
                String nextPath = (rawPath == null || rawPath.isEmpty() ? "/" : rawPath)
                        + (next.getRawQuery() == null ? "" : "?" + next.getRawQuery());
                if (nextPath.length() > PUBLIC_HEAD_MAX_PATH) return PublicHead.UNKNOWN;
                path = nextPath;
            }
        } catch (Exception e) {
            log.debug("Public HSTS check failed for {}: {}", domain, e.getMessage());
        }
        return PublicHead.UNKNOWN;
    }

    /** Tek hop: doğrulanmış IP'lere / statik proxy'ye TLS + ham HEAD; toplam süre bekçisi soketi kapatır. */
    RawHead publicHead(String domain, int port, String path, CheckOptions opts, long budgetMs) throws IOException {
        long started = System.currentTimeMillis();
        int perOpMs = (int) Math.max(1_000L, Math.min(4_000L, budgetMs));
        int perOpSec = Math.max(1, perOpMs / 1000);
        SSLSocket socket;
        if (opts.viaProxy()) {
            if (opts.proxy() == null) throw new IOException("public proxy missing");
            socket = openViaProxy(TRUST_ALL_FACTORY, domain, port, perOpSec, opts.proxy());
        } else {
            // Boş liste adla bağlanmak (yeniden çözümleme) demek olurdu — herkese açık doğrudan yolda yasak.
            if (opts.pub().pinnedIps().isEmpty()) throw new IOException("no validated address");
            socket = connectFirstReachable(TRUST_ALL_FACTORY, domain, port, perOpSec, opts.pub().pinnedIps());
        }
        long left = Math.max(1L, budgetMs - (System.currentTimeMillis() - started));
        java.util.concurrent.ScheduledFuture<?> watch = CAPTURE_DEADLINE.schedule(() -> {
            try { socket.close(); } catch (IOException ignore) { /* zaten kapandı */ }
        }, left, java.util.concurrent.TimeUnit.MILLISECONDS);
        try (socket) {
            socket.setSoTimeout(perOpMs);
            SSLParameters params = socket.getSSLParameters();
            params.setServerNames(Collections.singletonList(new SNIHostName(domain)));
            socket.setSSLParameters(params);
            socket.startHandshake();
            String hostHeader = isDefaultHttpsPort(port) ? domain : domain + ":" + port;
            String req = "HEAD " + path + " HTTP/1.1\r\n"
                    + "Host: " + hostHeader + "\r\n"
                    + "User-Agent: Java/" + System.getProperty("java.version", "") + "\r\n"
                    + "Accept: */*\r\n"
                    + "Connection: close\r\n\r\n";
            socket.getOutputStream().write(req.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            RawHead head = readRawHead(socket.getInputStream());
            // Süre dolduktan sonra okunan (yarıda kesilmiş olabilecek) başlıklar kullanılmaz — "HSTS yok" diye raporlanmasın.
            if (System.currentTimeMillis() - started >= budgetMs) throw new IOException("HSTS time limit");
            return head;
        } finally {
            watch.cancel(false);
        }
    }

    /** HEAD yanıt başlıkları — tavanlı (toplam 16 KB, satır 8 KB, 100 başlık, en çok 4 ara 1xx yanıt). */
    static RawHead readRawHead(java.io.InputStream in) throws IOException {
        int[] budget = { PUBLIC_HEAD_MAX_HEADER_BYTES };
        for (int interim = 0; interim < 5; interim++) {
            String statusLine = rawHeadLine(in, budget);
            if (statusLine == null) throw new IOException("empty response");
            if (!statusLine.startsWith("HTTP/1.") || statusLine.length() < 12) throw new IOException("bad status line");
            int code;
            try {
                code = Integer.parseInt(statusLine.substring(9, 12));
            } catch (NumberFormatException e) {
                throw new IOException("bad status code");
            }
            boolean sts = false;
            String location = null;
            int lines = 0;
            String line;
            while ((line = rawHeadLine(in, budget)) != null && !line.isEmpty()) {
                if (++lines > 100) throw new IOException("too many headers");
                int c = line.indexOf(':');
                if (c <= 0) continue;
                String name = line.substring(0, c).trim();
                if (name.equalsIgnoreCase("Strict-Transport-Security")) sts = true;
                else if (name.equalsIgnoreCase("Location") && location == null) location = line.substring(c + 1).trim();
            }
            if (line == null) throw new IOException("headers cut short");
            if (code >= 100 && code < 200) continue;
            return new RawHead(code, sts, location);
        }
        throw new IOException("too many interim responses");
    }

    private static String rawHeadLine(java.io.InputStream in, int[] budget) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (--budget[0] < 0) throw new IOException("headers too large");
            if (b == '\n') break;
            if (buf.size() >= 8192) throw new IOException("header line too long");
            buf.write(b);
        }
        if (b == -1 && buf.size() == 0) return null;
        String line = buf.toString(java.nio.charset.StandardCharsets.ISO_8859_1);
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }

    /** Sonda ayrıntısını sonuç haritasına yazar (null = sonda koşmadı → hiçbir alan yazılmaz). */
    public static void putPqDetail(Map<String, Object> result, com.sitemonitor.service.crypto.PqKeyExchangeProbe.Detail pq) {
        if (pq == null) return;
        result.put("pq_key_exchange", pq.result().name());
        if (pq.tls13() != null) result.put("tls13_supported", pq.tls13());
        if (pq.group() != null) result.put("pq_kex_group", pq.group());
        if (pq.helloCompat() != null) result.put("pq_hello_compat", pq.helloCompat());
    }

    /**
     * STARTTLS uçlarının PQ sondası (2026-12-12, kuantum geçişi paket F4). Sertifika kontrolü düz TLS el sıkışması yapar;
     * düz metinle açılan SMTP 25 / 587, IMAP 143, POP3 110 ve LDAP 389 uçlarında el sıkışması düşer ve satır HATALI kalır
     * (bu sürüm sertifika okuma hattını değiştirmez — sertifika, zincir ve süre bu uçlarda okunmaz). Burada yalnız kuantum
     * sondası, {@link com.sitemonitor.service.crypto.StartTlsPreamble} ön konuşmasıyla, ANA KONTROLÜN BAĞLANDIĞI IP'ye
     * koşar ve anahtar değişimi / TLS 1.3 / büyük ClientHello uyumunu hatalı satıra ekler (hazırlık seviyesi bunu okur).
     *
     * <p>Koşmaz: sonda kapalı, port STARTTLS portu değil, satır hatasız (uç zaten doğrudan TLS konuşuyor — sonda normal
     * yoldan koştu), TCP hiç kurulamadı ({@code peer_ip} yok — ulaşılamayan uca ikinci bağlantı yok). Vekil yolunda
     * ön konuşma vekilden GÖNDERİLMEZ: {@code pq_starttls = PROXY} yazılır, anahtar değişimi ölçülmemiş kalır (bilinmeyen,
     * asla hazır değil). Hiçbir kimlik bilgisi gönderilmez. Hata fırlatmaz.
     */
    Map<String, Object> withStartTlsPq(String domain, int port, Map<String, Object> result, int timeoutSec) {
        return withStartTlsPq(domain, port, result, timeoutSec, startTlsFor(port));
    }

    /** Port → STARTTLS lehçesi (test alt sınıfı rastgele portu bir lehçeye bağlayabilsin diye ayrı). */
    com.sitemonitor.service.crypto.StartTlsPreamble.Protocol startTlsFor(int port) {
        return com.sitemonitor.service.crypto.StartTlsPreamble.forPort(port);
    }

    /** Lehçe açıkça verilir (testte rastgele port). */
    Map<String, Object> withStartTlsPq(String domain, int port, Map<String, Object> result, int timeoutSec,
                                       com.sitemonitor.service.crypto.StartTlsPreamble.Protocol st) {
        try {
            if (!pqProbeEnabled || result == null) return result;
            if (st == null || !"error".equals(result.get("status")) || result.containsKey("pq_key_exchange")) return result;
            if ("proxy".equals(result.get("via"))) {
                result.put("pq_starttls", "PROXY");
                return result;
            }
            Object peer = result.get("peer_ip");
            if (!(peer instanceof String host) || host.isBlank()) return result;
            com.sitemonitor.service.crypto.PqKeyExchangeProbe.Detail pq =
                    com.sitemonitor.service.crypto.PqKeyExchangeProbe.probeWithCompat(host, domain, port,
                            pqTimeoutMs(timeoutSec), st);
            result.put("pq_starttls", st.name());
            putPqDetail(result, pq);
        } catch (RuntimeException e) {
            log.debug("STARTTLS PQ sondası atlandı ({}:{}): {}", SecretMask.logUrl(domain), port, e.getClass().getSimpleName());
        }
        return result;
    }

    private java.util.List<java.security.cert.X509Certificate> corporateAnchors() {
        try {
            return trustEvaluator == null ? java.util.List.of() : trustEvaluator.corporateAnchors();
        } catch (RuntimeException e) {
            return java.util.List.of();
        }
    }

    private void captureRoute(Map<String, Object> route, Socket socket) {
        try {
            if (socket.getLocalAddress() != null && !socket.getLocalAddress().isAnyLocalAddress()) {
                route.put("source_ip", socket.getLocalAddress().getHostAddress());
                route.put("source_port", socket.getLocalPort());
            }
            if (socket.getInetAddress() != null) {
                route.put("peer_ip", socket.getInetAddress().getHostAddress());
                route.put("peer_port", socket.getPort());
            }
        } catch (Exception ignored) { }
    }

    private static Map<String, Object> withRoute(Map<String, Object> r, Map<String, Object> route) {
        r.putAll(route);
        return r;
    }

    /**
     * Çok-A "happy-eyeballs": çözümlenen IP'leri sırayla dener, ilk TCP kabul eden IP'ye bağlı
     * SSLSocket döndürür (handshake henüz yapılmaz — SNI/parametreler çağıran tarafından set edilir).
     * Bağlantı hataları (refused/timeout) bir sonraki IP'ye geçer; handshake hataları buraya girmez
     * (her VIP aynı sertifikayı sunar → IP değiştirmek anlamsız). Tek-A/IP-literal/çözümleme-hatası
     * eski davranışı korur (hostname ile bağlan → doğal ConnectException/UnknownHostException).
     */
    private SSLSocket connectFirstReachable(SSLSocketFactory factory, String domain, int port,
                                            int timeoutSec, List<String> resolvedIps) throws IOException {
        int timeoutMs = timeoutSec * 1000;
        if (resolvedIps == null || resolvedIps.isEmpty()) {
            SSLSocket s = (SSLSocket) factory.createSocket();
            try {
                s.connect(new InetSocketAddress(domain, port), timeoutMs);
            } catch (IOException e) {
                // Çok-A dalı (aşağıda) hatada soketi kapatıyor, bu dal kapatmıyordu. Asimetri gerçek
                // bir sızıntıydı: ulaşılamayan her hedef bir soket + FD bırakıyordu ve bu yol
                // ÇÖZÜMLENEMEYEN/tek-A host'ların yolu — yani tam da sürekli hata veren hedeflerin.
                try { s.close(); } catch (IOException ignore) { /* zaten kapandı */ }
                throw e;
            }
            return s;
        }
        // Tek-A: tam timeout, tek deneme. Çok-A: ilk NetworkResolver.MAX_A_ATTEMPTS IP + IP başına connect'i
        // CONNECT_CAP_MS'e clamp (K ölü IP × tam timeout thread-parkını önle; tek-A yolu değişmez).
        boolean multi = resolvedIps.size() > 1;
        int limit = multi ? Math.min(resolvedIps.size(), NetworkResolver.MAX_A_ATTEMPTS) : 1;
        int perAttemptMs = multi ? Math.min(timeoutMs, NetworkResolver.CONNECT_CAP_MS) : timeoutMs;
        IOException last = null;
        for (int i = 0; i < limit; i++) {
            String ip = resolvedIps.get(i);
            SSLSocket s = (SSLSocket) factory.createSocket();
            try {
                s.connect(new InetSocketAddress(java.net.InetAddress.getByName(ip), port), perAttemptMs);
                return s;
            } catch (IOException e) {
                last = e;
                try { s.close(); } catch (IOException ignore) { /* zaten kapandı */ }
            }
        }
        throw last != null ? last
                : new java.net.ConnectException("Çözümlenen hiçbir adrese bağlanılamadı: " + domain + ":" + port);
    }

    /** Resolve all A/AAAA records via the system resolver — the same path the
     *  socket uses. Non-fatal: empty list on failure. For proxy-tunneled
     *  domains this is still the POD's view of the name, which is exactly the
     *  split-DNS signal we want visible in logs and diagnostics. */
    private List<String> resolveAllIps(String domain) {
        List<String> ips = new ArrayList<>();
        try {
            for (java.net.InetAddress a : java.net.InetAddress.getAllByName(domain)) {
                ips.add(a.getHostAddress());
            }
        } catch (Exception ignored) { }
        return ips;
    }

    /** Failure logger that opts into full stack trace + proxy diagnostics when
     *  the check went through a proxy tunnel (per-domain use_proxy flag).
     *  Direct checks keep the original terse one-liner. */
    private void logCheckFailure(boolean useProxy, String stage, String domain, int port, long startMs,
                                 List<String> resolvedIps, Exception e) {
        long elapsed = System.currentTimeMillis() - startMs;
        if (useProxy) {
            log.warn("[cert-proxy] step={} FAILED domain={}:{} proxy={}:{} resolvedIps={} elapsed={}ms errType={} errMsg={}",
                    stage, domain, port, proxyHost, proxyPort, resolvedIps, elapsed,
                    e.getClass().getSimpleName(), e.getMessage());
        } else {
            log.warn("Certificate check {}: domain={}:{} resolvedIps={} elapsed={}ms err={}",
                    stage, domain, port, resolvedIps, elapsed, e.getMessage());
        }
    }

    private boolean proxyEnabled() {
        return proxyHost != null && !proxyHost.isBlank() && proxyPort > 0;
    }

    /** NO_PROXY kararı {@link ProxySettings#bypass} ile TEK yerde tutulur — ikinci bir kopya,
     *  HSTS tanılamasında olduğu gibi sessizce ayrışır ve aynı domain için iki farklı cevap üretir. */
    private boolean shouldBypassProxy(String domain) {
        return proxySettings.bypass(domain);
    }

    /**
     * Tanılama / CA dışa-aktarma: {@code host:port}'a PROXY üzerinden (kurumsal SSL-inspection yolu) TLS
     * el sıkışması yapıp SUNUCUNUN SUNDUĞU zinciri döner. Güven ZORLANMAZ — {@code TRUST_ALL_FACTORY} ile
     * yalnız OKUMA (openssl {@code s_client -showcerts} eşdeğeri, aynı desen sertifika çekiminde kullanılır);
     * dönen zincir yalnız incelenip PEM olarak dışa aktarılır, hiçbir veri akışı için kullanılmaz.
     * Proxy yapılandırılmamışsa IOException. Bu, "kurumsal CA paketini nereden alacağım" sorusunu UI'dan çözer.
     */
    /**
     * {@code host:port}'a DOĞRUDAN TLS el sıkışması yapıp sunucunun sunduğu zinciri döner (leaf-first).
     * Güven ZORLANMAZ — {@code TRUST_ALL_FACTORY} ile yalnız okuma; CA auto-pin ({@code CaAutoPinService})
     * bu zincirden CA'ları alır. {@link #captureProxyChain}'in direct eşleniği.
     */
    public X509Certificate[] captureDirectChain(String host, int port, int timeoutSec) throws IOException {
        SSLSocket socket = (SSLSocket) TRUST_ALL_FACTORY.createSocket();
        try (socket) {
            socket.connect(new InetSocketAddress(host, port), timeoutSec * 1000);
            socket.setSoTimeout(timeoutSec * 1000);
            SSLParameters params = socket.getSSLParameters();
            params.setServerNames(Collections.singletonList(new SNIHostName(host)));
            socket.setSSLParameters(params);
            socket.startHandshake();
            Certificate[] peer = socket.getSession().getPeerCertificates();
            X509Certificate[] out = new X509Certificate[peer.length];
            for (int i = 0; i < peer.length; i++) out[i] = (X509Certificate) peer[i];
            return out;
        }
    }

    /** Otomatik proxy geri düşüşü açık mı ({@code site.monitor.proxy.auto-fallback}) — hiyerarşi ucunun yol ipucu kuralı. */
    public boolean autoProxyFallbackEnabled() {
        return autoProxyFallback;
    }

    /**
     * Kontrol başarısızlıkta yol / TLS kipi değiştirip yeniden dener mi ({@code site.monitor.check.retry-fallback}) —
     * kapalıyken kontrol proxy'li kaydı ASLA doğrudan denemez; hiyerarşi ucunun {@code via=direct} ipucu da denemez.
     */
    public boolean retryFallbackEnabled() {
        // Kontrolün yol değiştirmesi GERÇEKTEN mümkün mü (inceleme 5): geri düşüş yalnız geçici hata yeniden denemesi açık
        // ve en az iki deneme varken koşar (checkWithRetry) — yalnız retry-fallback bayrağına bakmak, CHECK_RETRY=false iken
        // proxy'li kaydın hiyerarşide doğrudan okunmasına izin veriyordu.
        return retryFallback && retryOnTransient && Math.min(Math.max(maxAttempts, 1), MAX_ATTEMPTS_CAP) >= 2;
    }

    /** Sunucunun el sıkışmada sunduğu zincir (yaprak ilk) + gidilen yol. */
    public record PresentedChain(X509Certificate[] certificates, boolean viaProxy) { }

    /**
     * Sertifika HİYERARŞİSİ görünümü için (2026-10-12, kullanıcı isteği: "otomatik çekilen sertifikalarda da tarayıcı gibi
     * hiyerarşi"): sunucunun sunduğu zinciri HAM X.509 olarak döner. Kontrolle AYNI hedef ve yol — SSRF koruması, yol
     * kararı ({@code use_proxy ∧ proxy ∧ ¬NO_PROXY}), çok-A, SNI, TLS kipi (browser: TLS 1.2 + ALPN), kayıt bazlı zaman
     * aşımı. Güven ZORLANMAZ (trust-all, yalnız okuma). OCSP / CRL / DNS / HSTS YOK; tek deneme; kayıt yazmaz, alarm
     * değerlendirmez.
     *
     * @throws SsrfGuard.BlockedException hedef engelliyse
     * @throws IOException bağlantı / el sıkışma başarısızsa
     */
    public PresentedChain capturePresentedChain(String domain, int port, boolean forceProxy,
                                                String tlsModeOverride, Integer timeoutOverride) throws IOException {
        // SSRF korumasının DOĞRULADIĞI adreslere bağlanılır — ikinci bir çözümleme (DNS yeniden bağlama) aralık açmaz
        List<java.net.InetAddress> allowed = ssrfGuard.validate(domain);
        CheckOptions opts = resolveOptions(forceProxy, tlsModeOverride, domain, timeoutOverride);
        int timeoutSec = opts.timeoutSeconds();
        SNIHostName sni;
        try {
            sni = new SNIHostName(domain);
        } catch (IllegalArgumentException e) {
            // Alt çizgili ad, IPv6 sabiti, sondaki nokta … SNI olamaz → bağlantı hatası (500 + yığın izi değil)
            throw new IOException("SNI adı olarak kullanılamayan host: " + domain);
        }
        List<String> ips = new ArrayList<>();
        if (allowed != null) for (java.net.InetAddress a : allowed) if (a != null) ips.add(a.getHostAddress());
        long startedNs = System.nanoTime();
        SSLSocket socket = opts.viaProxy()
                ? openViaProxy(TRUST_ALL_FACTORY, domain, port, timeoutSec)
                : connectFirstReachable(TRUST_ALL_FACTORY, domain, port, timeoutSec, ips.isEmpty() ? resolveAllIps(domain) : ips);
        // Okuma zaman aşımı OKUMA BAŞINA; el sıkışmayı damla damla yollayan sunucu isteği çok daha uzun tutabilirdi. Toplam
        // tavan: 2 × zaman aşımında soket kapatılır (el sıkışma IOException ile biter; izin / iş parçacığı bırakılır). Bağlantı
        // dahil TOPLAM süre {@link #CAPTURE_TOTAL_SEC} saniyeyi geçmez (inceleme 5): istemcinin 90 sn GET zaman aşımı dolup
        // vazgeçtiği hâlde sunucu izinleri tutmasın (kullanıcı başına 2'lik tavan yeniden denemeyi engellerdi).
        long elapsedSec = (System.nanoTime() - startedNs) / 1_000_000_000L;
        long budgetSec = Math.max(1, Math.min(2L * Math.max(1, timeoutSec), CAPTURE_TOTAL_SEC - elapsedSec));
        java.util.concurrent.ScheduledFuture<?> deadline = CAPTURE_DEADLINE.schedule(() -> {
            try { socket.close(); } catch (IOException ignore) { /* zaten kapandı */ }
        }, budgetSec, java.util.concurrent.TimeUnit.SECONDS);
        try (socket) {
            socket.setSoTimeout(timeoutSec * 1000);
            SSLParameters params = socket.getSSLParameters();
            params.setServerNames(Collections.singletonList(sni));
            if ("browser".equalsIgnoreCase(opts.tlsMode())) {
                params.setApplicationProtocols(BROWSER_ALPN);
                params.setProtocols(BROWSER_TLS_PROTOCOLS);
            }
            socket.setSSLParameters(params);
            socket.startHandshake();
            Certificate[] peer = socket.getSession().getPeerCertificates();
            List<X509Certificate> out = new ArrayList<>(peer.length);
            for (Certificate c : peer) if (c instanceof X509Certificate x) out.add(x);
            return new PresentedChain(out.toArray(new X509Certificate[0]), opts.viaProxy());
        } finally {
            deadline.cancel(false);
        }
    }

    /** Hiyerarşi yakalamasında bağlantı + el sıkışmanın toplam üst sınırı (sn) — istemcinin 90 sn GET zaman aşımının altında. */
    static final long CAPTURE_TOTAL_SEC = 75;

    /**
     * Hiyerarşi yakalamasının toplam süre tavanı için tek, cin (daemon) zamanlayıcı — yalnız soket kapatır. İptal edilen görev
     * kuyruktan HEMEN düşer (inceleme 5: varsayılan zamanlayıcı iptal edilen görevi — ve kapalı soketi — süresi dolana dek
     * tutuyordu).
     */
    private static final java.util.concurrent.ScheduledExecutorService CAPTURE_DEADLINE = captureDeadlineExecutor();

    private static java.util.concurrent.ScheduledExecutorService captureDeadlineExecutor() {
        java.util.concurrent.ScheduledThreadPoolExecutor ex = new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "cert-capture-deadline");
            t.setDaemon(true);
            return t;
        });
        ex.setRemoveOnCancelPolicy(true);
        return ex;
    }

    public X509Certificate[] captureProxyChain(String host, int port) throws IOException {
        if (proxyHost == null || proxyHost.isBlank() || proxyPort <= 0) {
            throw new IOException("Proxy yapılandırılmamış (site.monitor.proxy.host/port boş) — CA zinciri yalnız proxy üzerinden yakalanır");
        }
        int timeoutSec = 8;
        SSLSocket socket = openViaProxy(TRUST_ALL_FACTORY, host, port, timeoutSec);
        try (socket) {
            socket.setSoTimeout(timeoutSec * 1000);
            SSLParameters params = socket.getSSLParameters();
            params.setServerNames(Collections.singletonList(new SNIHostName(host)));
            socket.setSSLParameters(params);
            socket.startHandshake();
            Certificate[] peer = socket.getSession().getPeerCertificates();
            X509Certificate[] out = new X509Certificate[peer.length];
            for (int i = 0; i < peer.length; i++) out[i] = (X509Certificate) peer[i];
            return out;
        }
    }

    /** Open raw TCP to proxy, send HTTP CONNECT, then wrap with SSL.
     *
     *  Emits step-by-step INFO logs under the "[cert-proxy]" prefix so a
     *  failed proxy-tunneled cert check (e.g. www.akbankpos.com) can be
     *  diagnosed end-to-end without re-running with a packet capture.
     *  Errors are wrapped with the failing step name and the raw proxy
     *  response (status line + headers) so the caller's WARN/error log
     *  carries enough context. */
    private SSLSocket openViaProxy(SSLSocketFactory factory, String domain, int port, int timeoutSec) throws IOException {
        return openViaProxy(factory, domain, port, timeoutSec, new ProxyEndpoint(proxyHost, proxyPort, proxyUser, proxyPass));
    }

    /** Proxy tüneli belirli bir uca: sunucunun kendi proxy ayarı ya da public denetleyicinin ayrı proxy'si (kimlik bilgisi YOK). */
    private SSLSocket openViaProxy(SSLSocketFactory factory, String domain, int port, int timeoutSec, ProxyEndpoint p) throws IOException {
        final String proxyHost = p.host();
        final int proxyPort = p.port();
        final String proxyUser = p.user();
        final String proxyPass = p.pass();
        boolean authOn = proxyUser != null && !proxyUser.isBlank();
        log.info("[cert-proxy] step=open-tunnel domain={} port={} proxy={}:{} auth={} noProxy='{}' timeoutSec={}",
                domain, port, proxyHost, proxyPort,
                authOn ? "basic(user=" + proxyUser + ")" : "off",
                noProxyList == null ? "" : noProxyList,
                timeoutSec);

        Socket raw = new Socket();
        long tcpStart = System.currentTimeMillis();
        try {
            raw.connect(new InetSocketAddress(proxyHost, proxyPort), timeoutSec * 1000);
        } catch (IOException e) {
            log.warn("[cert-proxy] step=tcp-connect FAILED domain={} proxy={}:{} elapsed={}ms err={}",
                    domain, proxyHost, proxyPort,
                    System.currentTimeMillis() - tcpStart, e.toString());
            try { raw.close(); } catch (Exception ignored) {}
            throw new IOException("Proxy TCP connect failed: " + proxyHost + ":" + proxyPort
                    + " — " + e.getMessage(), e);
        }
        raw.setSoTimeout(timeoutSec * 1000);
        log.info("[cert-proxy] step=tcp-connected domain={} proxy={}:{} localIp={} localPort={} elapsed={}ms",
                domain, proxyHost, proxyPort,
                raw.getLocalAddress() != null ? raw.getLocalAddress().getHostAddress() : "?",
                raw.getLocalPort(),
                System.currentTimeMillis() - tcpStart);

        StringBuilder req = new StringBuilder()
            .append("CONNECT ").append(domain).append(":").append(port).append(" HTTP/1.1\r\n")
            .append("Host: ").append(domain).append(":").append(port).append("\r\n");
        if (authOn) {
            String creds = java.util.Base64.getEncoder().encodeToString(
                (proxyUser + ":" + proxyPass).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            req.append("Proxy-Authorization: Basic ").append(creds).append("\r\n");
        }
        req.append("\r\n");
        log.info("[cert-proxy] step=connect-request domain={} requestLine='CONNECT {}:{} HTTP/1.1' hostHdr='{}:{}' authHdr={}",
                domain, domain, port, domain, port,
                authOn ? "'Proxy-Authorization: Basic *******'" : "absent");

        long connectStart = System.currentTimeMillis();
        try {
            raw.getOutputStream().write(req.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            raw.getOutputStream().flush();
        } catch (IOException e) {
            log.warn("[cert-proxy] step=connect-write FAILED domain={} proxy={}:{} err={}",
                    domain, proxyHost, proxyPort, e.toString());
            try { raw.close(); } catch (Exception ignored) {}
            throw new IOException("Proxy CONNECT write failed: " + e.getMessage(), e);
        }

        java.io.BufferedReader in = new java.io.BufferedReader(
            new java.io.InputStreamReader(raw.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII));
        String status;
        try {
            status = in.readLine();
        } catch (IOException e) {
            log.warn("[cert-proxy] step=connect-read FAILED domain={} proxy={}:{} elapsed={}ms err={}",
                    domain, proxyHost, proxyPort,
                    System.currentTimeMillis() - connectStart, e.toString());
            try { raw.close(); } catch (Exception ignored) {}
            throw new IOException("Proxy CONNECT read failed: " + e.getMessage(), e);
        }
        long connectElapsed = System.currentTimeMillis() - connectStart;

        // Drain + collect response headers for diagnostics.
        // try/catch ŞART: metodun diğer TÜM hata yolları raw.close() çağırıyor, burası açıkta kalmıştı.
        // Proxy CONNECT'e 200 dönüp header'ları yazarken bağlantıyı koparırsa (arıza modu) IOException
        // fırlar, soket HİÇ kapanmazdı; çağıran da kapatamıyor. 200-1000 domain × saatlik sweep →
        // saatte yüzlerce sızan FD → "Too many open files" (tüm ağ kontrolleri + DB bağlantıları düşer).
        List<String> respHeaders = new ArrayList<>();
        try {
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                if (respHeaders.size() < 32) respHeaders.add(line);
            }
        } catch (IOException e) {
            log.warn("[cert-proxy] step=connect-headers FAILED domain={} proxy={}:{} err={}",
                    domain, proxyHost, proxyPort, e.toString());
            try { raw.close(); } catch (Exception ignored) {}
            throw new IOException("Proxy CONNECT header read failed: " + e.getMessage(), e);
        }

        if (status == null || !(status.startsWith("HTTP/1.1 200") || status.startsWith("HTTP/1.0 200"))) {
            log.warn("[cert-proxy] step=connect-response FAILED domain={} proxy={}:{} status='{}' headers={} elapsed={}ms",
                    domain, proxyHost, proxyPort,
                    status == null ? "<null>" : status,
                    respHeaders, connectElapsed);
            try { raw.close(); } catch (Exception ignored) {}
            throw new IOException("Proxy CONNECT failed: " + status
                    + (respHeaders.isEmpty() ? "" : " headers=" + respHeaders));
        }
        log.info("[cert-proxy] step=connect-response domain={} status='{}' headers={} elapsed={}ms",
                domain, status, respHeaders, connectElapsed);

        log.info("[cert-proxy] step=tunnel-established domain={} proxy={}:{} totalElapsed={}ms",
                domain, proxyHost, proxyPort,
                System.currentTimeMillis() - tcpStart);

        try {
            SSLSocket sslSocket = (SSLSocket) factory.createSocket(raw, domain, port, true);
            log.info("[cert-proxy] step=ssl-wrap domain={} cipherSuitesEnabled={} protocolsEnabled={}",
                    domain, sslSocket.getEnabledCipherSuites().length,
                    Arrays.toString(sslSocket.getEnabledProtocols()));
            return sslSocket;
        } catch (IOException e) {
            log.warn("[cert-proxy] step=ssl-wrap FAILED domain={} err={}", domain, e.toString());
            try { raw.close(); } catch (Exception ignored) {}
            throw e;
        }
    }

    /**
     * Sonuç işareti: alan adı bağlanmadan önce DNS'te çözülemedi ({@link SsrfGuard.UnresolvableHostException}). Sınıf yine
     * {@code DNS} (alarm seviyesi UYARI), ama toplu ağ kesintisi oranına girmez ({@code SchedulerService.networkErrorCount}).
     */
    public static final String UNRESOLVABLE_HOST = "unresolvable_host";

    /** Varsayılan HTTPS portu mu (443 ya da tanımsız ≤ 0) — durum kodu 443 HSTS HEAD'inden okunur (CHECKS-10). */
    static boolean isDefaultHttpsPort(int port) {
        return port <= 0 || port == 443;
    }

    /** ALPN'siz el sıkışmada da HTTP konuştuğu varsayılan HTTPS portları (CHECKS-10, son inceleme 2026-10-22). */
    static final Set<Integer> KNOWN_HTTPS_PORTS = Set.of(4443, 5443, 7443, 8000, 8008, 8080, 8081, 8443, 8843, 8888, 9443, 10443);

    /**
     * 443 dışı portta HTTP durum kodu yoklanmalı mı: el sıkışma ALPN ile {@code h2} / {@code http/1.1} anlaştıysa ya da port
     * {@link #KNOWN_HTTPS_PORTS} içindeyse. LDAPS (636), SMTPS (465), IMAPS (993), AMQPS (5671) … ALPN anlaşmaz — oraya HTTP
     * HEAD gönderilmez, durum bilinmiyor kalır.
     */
    static boolean httpLikely(int port, String alpn) {
        if ("h2".equals(alpn) || "http/1.1".equals(alpn)) return true;
        return KNOWN_HTTPS_PORTS.contains(port);
    }

    /**
     * Kontrol edilen portun HTTP durum kodu (HEAD, yönlendirmeler HSTS yoklamasıyla AYNI güvenli takip kurallarıyla) —
     * 443 dışı portlar için; okunamazsa {@code null} (bilinmiyor, "erişilemez" değil).
     */
    Integer httpStatusOnPort(String domain, int port, boolean useProxy, SSLSocketFactory factory) {
        HttpURLConnection hc = null;
        try {
            hc = openHstsFollowingSafely("https://" + domain + ":" + port + "/", useProxy, factory);
            return hc.getResponseCode();
        } catch (Exception e) {
            log.debug("HTTP status probe failed for {}:{}: {}", domain, port, e.getMessage());
            return null;
        } finally {
            if (hc != null) {
                try { hc.disconnect(); } catch (Exception ignored) { }
            }
        }
    }

    /**
     * HSTS HEAD probe'u — yönlendirmeleri <b>her hop {@link SsrfGuard}'dan geçirerek</b> takip eder.
     *
     * <p><b>Neden gerekti.</b> Önceki hal {@code setInstanceFollowRedirects(true)} ile JDK'nın kör
     * zincir takibini kullanıyordu. {@code ssrfGuard.validate} yalnız İLK host için çalışıyor;
     * izlenen sunucu {@code 302 Location: http://169.254.169.254/...} derse ara hop hiçbir kapıdan
     * geçmiyordu ve sonuç {@code http_status} olarak kullanıcıya dönüyordu — iç servisler için
     * durum-kodu oraklı. Hedefi envantere ekleyebilen herkes tetikleyebiliyordu.
     *
     * <p>Desen {@code HstsDiagnosticsService.openFollowingSafely} ile aynı: takip KAPALI kurulur,
     * zincir burada {@link SafeRedirect} kurallarıyla ilerler (şema allow-list, host zorunluluğu,
     * https→http düşürümü engeli, hop tavanı).
     *
     * <p>Paket-görünür: kapı testi (HstsProbeRedirectGuardTest) yerel sunucuya karşı doğrudan sürer.
     */
    HttpURLConnection openHstsFollowingSafely(String startUrl, boolean useProxy,
                                              SSLSocketFactory factory) throws Exception {
        String current = startUrl;
        String method = "HEAD";
        for (int hop = 0; hop < SafeRedirect.MAX_HOPS; hop++) {
            URI uri = URI.create(current);
            guardHstsHost(uri.getHost());
            HttpURLConnection hc = openHstsConnection(uri, useProxy, factory, method);
            int code = hstsResponseCode(hc);
            if (!SafeRedirect.isRedirect(code)) return hc;
            URI next = SafeRedirect.nextHop(uri, hc.getHeaderField("Location"));
            // Takip edilemeyen hedef (şema dışı/host'suz) ya da https→http düşürümü → son yanıtı
            // olduğu gibi raporla; yönlendirmenin kendisi bilgidir, hata değil.
            if (next == null || SafeRedirect.isDowngrade(uri, next)) return hc;
            hc.disconnect();
            method = SafeRedirect.nextMethod(code, method);
            current = next.toString();
        }
        throw new java.io.IOException("çok fazla yönlendirme (" + SafeRedirect.MAX_HOPS + " hop aşıldı)");
    }

    /**
     * HSTS HEAD'inin hop başına TOPLAM süresi (ms) — 2026-10-08, "zaman aşımı olmayan servis çağrısı" denetimi.
     * connect/read zaman aşımları (4'er sn) yalnız TEK bir okumayı sınırlar: yanıt başlıklarını bayt bayt damlatan
     * bir sunucu {@code getResponseCode()}'u süresiz uzatıp certCheckExecutor iş parçacığını rehin tutuyordu (OCSP/CRL'de
     * kapatılan BO8 sınıfının aynısı). Meşru bir HEAD en kötü bağlantı 4 sn + okuma 4 sn sürer; 15 sn cömert pay.
     */
    static final long HSTS_HOP_TOTAL_MS = 15_000L;
    long hstsHopTotalMs = HSTS_HOP_TOTAL_MS;

    /**
     * {@code connect()} + {@code getResponseCode()} toplam süre bekçisi altında. Süre dolunca bekçi bağlantıyı keser ve
     * açık bir {@link com.sitemonitor.util.HttpBodies.BodyDeadlineException} (IOException) fırlatılır — çağıranın mevcut
     * hata yolu (hsts=null, http_status=null) aynen işler. Yarıda kesilen başlıklardan JDK'nın yine de bir durum kodu
     * döndürebildiği durumda da süre dolduysa sonuç KULLANILMAZ (eksik başlık "HSTS yok" diye raporlanmasın).
     */
    int hstsResponseCode(HttpURLConnection hc) throws java.io.IOException {
        try (com.sitemonitor.util.HttpBodies.ConnectionDeadline dl =
                     com.sitemonitor.util.HttpBodies.deadline(hc, hstsHopTotalMs, "HSTS")) {
            int code;
            try {
                hc.connect();
                code = hc.getResponseCode();
            } catch (java.io.IOException | RuntimeException e) {
                if (dl.expired()) throw dl.timeout();
                throw e;
            }
            if (dl.expired()) throw dl.timeout();
            return code;
        }
    }

    /** Tek hop için bağlantı — vekil/doğrudan seçimi ve TLS factory'si korunur; takip KAPALI. */
    HttpURLConnection openHstsConnection(URI uri, boolean useProxy,
                                         SSLSocketFactory factory, String method) throws Exception {
        URL url = uri.toURL();
        HttpURLConnection hc;
        if (useProxy) {
            java.net.Proxy p = new java.net.Proxy(java.net.Proxy.Type.HTTP,
                    new InetSocketAddress(proxyHost, proxyPort));
            hc = (HttpURLConnection) url.openConnection(p);
            if (proxyUser != null && !proxyUser.isBlank()) {
                String creds = java.util.Base64.getEncoder().encodeToString(
                    (proxyUser + ":" + proxyPass).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                hc.setRequestProperty("Proxy-Authorization", "Basic " + creds);
            }
        } else {
            // Direct = KESİN direct: JVM ProxySelector / sistem proxy env'ini baypas et (Proxy.NO_PROXY),
            // böylece use_proxy=false iken HSTS HEAD'i de proxy'ye sızmaz.
            hc = (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        }
        if (hc instanceof HttpsURLConnection https) https.setSSLSocketFactory(factory);
        hc.setRequestMethod(method);
        hc.setConnectTimeout(4000);
        hc.setReadTimeout(4000);
        hc.setInstanceFollowRedirects(false);
        return hc;
    }

    /** Çözülemeyen host DURDURMAZ (vekil arkasında split-DNS) — politika reddi durdurur. */
    void guardHstsHost(String host) {
        if (host == null || host.isBlank()) throw new SsrfGuard.BlockedException("geçersiz HSTS hedefi");
        try {
            ssrfGuard.validate(host);
        } catch (SsrfGuard.UnresolvableHostException ue) {
            log.debug("HSTS: {} yerelde çözülemedi, bağlantı yine denenecek", host);
        }
    }

    /**
     * Yaprak sertifikanın sonuç alanları. Gövde 2026-10-06'da {@link CertificateFacts#leafResult}'a TAŞINDI (saf taşıma —
     * elle yüklenen sertifikaların çevrim-dışı değerlendirmesi aynı anahtarları üretmek zorunda); davranış aynı.
     */
    private Map<String, Object> parseLeafCert(X509Certificate cert, String domain) {
        try {
            return CertificateFacts.leafResult(cert, domain, warningDays, chainValidator, Instant.now());
        } catch (Exception e) {
            return error(domain, "Parse error: " + e.getMessage());
        }
    }

    public String serializeSan(List<String> san) {
        try {
            return objectMapper.writeValueAsString(san);
        } catch (Exception e) {
            return "[]";
        }
    }

    public List<String> deserializeSan(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private Map<String, Object> errorWithClass(String domain, String msg, String errorClass) {
        Map<String, Object> r = error(domain, msg);
        r.put("error_class", errorClass);
        return r;
    }

    private Map<String, Object> errorWithClass(String domain, String msg, String errorClass,
                                               String stage, List<String> resolvedIps) {
        Map<String, Object> r = errorWithClass(domain, msg, errorClass);
        r.put("error_stage", stage);
        r.put("resolved_ips", resolvedIps);
        return r;
    }

    /**
     * Sweep'in beklemeyi bıraktığı (askıda kalan) kontrolün sonucu (2026-10-08, {@code SchedulerService.awaitCertCheck}).
     * Checker'ın ağ zaman aşımıyla AYNI biçim: {@code status=error}, {@code error_class=NETWORK}, "Connection timeout…"
     * iletisi — kayıt, toplu ağ kesintisi hesabı ve alarm hattı onu gerçek bir bağlantı zaman aşımı gibi işler. Takıldığı
     * aşama bilinmediği için {@code error_stage} yazılmaz (uydurma aşama yok).
     */
    public static Map<String, Object> sweepWaitTimeoutResult(String domain, long waitedMs) {
        Map<String, Object> r = error(domain, "Connection timeout: check did not complete within "
                + Math.round(waitedMs / 1000.0) + "s (sweep wait limit)");
        r.put("error_class", "NETWORK");
        return r;
    }

    private static Map<String, Object> error(String domain, String msg) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("domain", domain);
        result.put("status", "error");
        result.put("error", msg);
        result.put("warning", true);
        result.put("checked_at", ISO.format(Instant.now()));
        result.put("san", Collections.emptyList());
        result.put("chain_status", "UNKNOWN");
        result.put("revocation_status", "UNKNOWN");
        result.put("deployment_status", "UNKNOWN");
        result.put("fingerprint", null);
        result.put("intermediate_expiry", null);
        result.put("intermediate_days_remaining", null);
        result.put("chain", Collections.emptyList());
        result.put("serial_number", null);
        result.put("signature_algorithm", null);
        result.put("public_key_algorithm", null);
        result.put("public_key_size", null);
        result.put("subject_dn", null);
        result.put("issuer_dn", null);
        result.put("key_usage", Collections.emptyList());
        result.put("ext_key_usage", Collections.emptyList());
        result.put("is_ca", null);
        result.put("ocsp_url", null);
        result.put("crl_url", null);
        result.put("cert_type", null);
        result.put("tls_version", null);
        result.put("hsts", null);
        return result;
    }
}
