package com.sitemonitor.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * WHOIS (TCP/43) istemcisi — RDAP desteklemeyen TLD'ler (özellikle .tr) için fallback.
 * ENV-GATED: {@code site.monitor.domain.whois-enabled} (varsayılan false). TLD→sunucu haritası
 * config'ten ({@code site.monitor.domain.whois-servers} = "tr=whois.nic.tr,uk=whois.nic.uk") + gömülü
 * varsayılanlar. Parser TLD bazlı takılabilir ({@link TrWhoisParser} / {@link DefaultWhoisParser}).
 *
 * NOT: Ham port-43 soketi kurumsal HTTP-CONNECT proxy'sinden (yalnız 443/80) GEÇMEZ; bu yol yalnız
 * port-43 egress'i olan ortamda çalışır. Erişilemez/parse-yok → {@code error} dolu (→ orkestratörde UNKNOWN).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WhoisDomainClient {

    private final AppSettingsService appSettings;
    private final PublicSuffixService psl;
    private final TrWebWhoisClient trWebWhois;

    private final Map<String, WhoisParser> parsers = Map.of("tr", new TrWhoisParser());
    private final WhoisParser defaultParser = new DefaultWhoisParser();

    /** Gömülü TLD→WHOIS sunucu varsayılanları (config ile ezilebilir). */
    private static final Map<String, String> BUILTIN = Map.ofEntries(
            Map.entry("tr", "whois.trabis.gov.tr"),   // TRABIS/BTK — eski whois.nic.tr artık kullanılmıyor
            Map.entry("com", "whois.verisign-grs.com"),
            Map.entry("net", "whois.verisign-grs.com"),
            Map.entry("org", "whois.pir.org"),
            Map.entry("uk", "whois.nic.uk"),
            Map.entry("de", "whois.denic.de"),
            Map.entry("nl", "whois.domain-registry.nl"),
            Map.entry("eu", "whois.eu"),
            Map.entry("info", "whois.afilias.net"),
            Map.entry("io", "whois.nic.io"));

    public boolean enabled() {
        return appSettings.getBoolean("site.monitor.domain.whois-enabled", false);
    }

    /** Orkestratör (zamanlanmış tarama) gate'i İÇİN: HERHANGİ bir WHOIS kaynağı açık mı —
     *  port-43 socket VEYA .tr web-whois. Kaynak seçimini {@link #lookup} kendi bayraklarıyla yapar.
     *  2026-08 prod regresyonu: gate yalnız {@code enabled()}'a bakınca `DOMAIN_WHOIS_ENABLED=false`
     *  (port-43 proxy'den geçemez — bilinçli) .tr web-whois'i de kapatıyor, .tr domainleri
     *  zamanlanmış taramada UNKNOWN kalıyordu (Sorun Tanıla gate'siz çalıştığı için veri buluyordu). */
    public boolean anySourceEnabled() {
        return enabled() || trWebWhois.enabled();
    }

    /** Kayıtlı domain için WHOIS sorgusu (env-gated). RDAP ile aynı Map şeklini döner (+ source=WHOIS). */
    public Map<String, Object> lookup(String registrableDomain) {
        if (registrableDomain == null || registrableDomain.isBlank()) return err("invalid domain");
        String tld = psl.tldOf(registrableDomain);
        // .tr → HTTPS web-whois (port-43 kapalı). Kendi flag'i; socket whois-enabled'dan bağımsız.
        if ("tr".equals(tld) && trWebWhois.enabled()) {
            TrWebWhoisClient.Fetched f = trWebWhois.fetch(registrableDomain);
            if (f == null || f.raw() == null || f.raw().isBlank()) return err("tr whois: boş/erişilemedi");
            String raw = f.raw();
            Map<String, Object> info = parsers.get("tr").parse(raw);
            info.put("source", "WHOIS");
            info.put("whois_provider", f.provider());   // hangi kaynak yanıtladı (isimtescil/trabis/trabis43)
            TrWebWhoisClient.QueryRef ref = trWebWhois.queryRef(f.provider(), registrableDomain);
            if (ref != null && ref.url() != null) info.put("query_url", ref.url());
            if (ref != null && ref.server() != null) info.put("query_server", ref.server());
            if (info.get("expiry_date") == null) info.put("error", "tr whois: no expiry parsed");
            info.put("raw", raw.length() > 1500 ? raw.substring(0, 1500) : raw);
            return info;
        }
        if (!enabled()) return err("whois disabled");
        String server = serverFor(tld);
        if (server == null) return err("no whois server for ." + tld);
        String raw;
        try {
            raw = query(server, registrableDomain);
        } catch (Exception e) {
            log.debug("WHOIS {} @{} başarısız: {}", registrableDomain, server, e.getMessage());
            return err("whois: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }
        if (raw == null || raw.isBlank()) return err("empty whois response");
        Map<String, Object> info = parsers.getOrDefault(tld, defaultParser).parse(raw);
        info.put("source", "WHOIS");
        info.put("query_server", server + ":43");   // port-43 — tarayıcıda açılmaz, metin olarak gösterilir
        if (info.get("expiry_date") == null) info.put("error", "whois: no expiry parsed");
        // Ham özet (kısaltılmış) — denetim/UI için orkestratör kullanabilir.
        info.put("raw", raw.length() > 1500 ? raw.substring(0, 1500) : raw);
        return info;
    }

    String serverFor(String tld) {
        if (tld == null) return null;
        for (String e : appSettings.getCsv("site.monitor.domain.whois-servers", "")) {
            int eq = e.indexOf('=');
            if (eq <= 0) continue;
            if (e.substring(0, eq).trim().equalsIgnoreCase(tld)) {
                String s = e.substring(eq + 1).trim();
                if (!s.isEmpty()) return s;
            }
        }
        return BUILTIN.get(tld.toLowerCase(Locale.ROOT));
    }

    /** Ham port-43 WHOIS sorgusu. */
    String query(String server, String domain) throws Exception {
        return query(server, 43, domain);
    }

    /** {@link #query(String, String)} — bağlanılacak port açık (test). */
    String query(String server, int port, String domain) throws Exception {
        int timeout = whoisTimeoutMs(appSettings.getInt("site.monitor.domain.whois-timeout-ms", 8000));
        try (Socket sock = new Socket()) {
            sock.connect(new InetSocketAddress(server, port), timeout);
            sock.setSoTimeout(timeout);
            OutputStream os = sock.getOutputStream();
            os.write((domain + "\r\n").getBytes(StandardCharsets.US_ASCII));
            os.flush();
            return readPort43(sock, timeout, port43TotalMs(timeout));
        }
    }

    /**
     * Kayıtlı WHOIS zaman aşımı → güvenli değer (2026-12-25 inceleme): 1–30 sn, {@link TrWebWhoisClient}'ın aynı anahtar için
     * kullandığı aralık. Ayar kaydı aralık denetlemez: negatif değer {@code Socket.connect}'te
     * {@link IllegalArgumentException} atıp HER port-43 sorgusunu düşürüyordu; 0 bağlantıyı işletim sistemi sınırına dek
     * bekletiyordu; çok büyük değer sıralı günlük alan adı süpürmesini alan başına dakikalarca tutuyordu.
     */
    static int whoisTimeoutMs(int v) {
        return Math.max(1000, Math.min(v, 30000));
    }

    // ── Port-43 okumasının TOPLAM süresi (2026-10-08, "zaman aşımı olmayan servis çağrısı" denetimi) ─────────────
    //
    // SO_TIMEOUT yalnız TEK bir okumayı (okumalar ARASI süreyi) sınırlar: yanıtı bayt bayt damlatan bir WHOIS sunucusu
    // (tavan 200 KB) okuma döngüsünü saatlerce tutabiliyordu — sıralı günlük alan adı süpürmesi de onunla birlikte.
    // Döngü artık toplam süreyle de sınırlı; süre dolunca okuma bir okuma zaman aşımı gibi biter (SocketTimeoutException
    // → çağıranın mevcut "whois başarısız" yolu). TrWebWhoisClient'ın ham TRABIS port-43 yolu da aynı yardımcıyı kullanır.

    /** Port-43 yanıtı için toplam okuma süresi alt sınırı (ms). Meşru bir WHOIS yanıtı bir iki saniyede gelir. */
    static final long PORT43_READ_TOTAL_MIN_MS = 30_000L;

    /** Port-43 yanıtının ham bayt tavanı (eski davranış). */
    static final int PORT43_MAX_BYTES = 200_000;

    /** Toplam okuma bütçesi: en az 30 sn, okuma zaman aşımı uzun ayarlanmışsa onun 2 katı. */
    static long port43TotalMs(int perReadTimeoutMs) {
        return Math.max(PORT43_READ_TOTAL_MIN_MS, 2L * Math.max(1, perReadTimeoutMs));
    }

    /**
     * Bağlı port-43 soketinden yanıtı okur: okuma başına {@code perReadTimeoutMs}, toplamda {@code totalMs}; ~200 KB tavan.
     * Parçalar eskisi gibi UTF-8 ile çözülüp birleştirilir. Toplam süre dolarsa {@link java.net.SocketTimeoutException}.
     */
    static String readPort43(Socket sock, int perReadTimeoutMs, long totalMs) throws java.io.IOException {
        long deadline = System.nanoTime() + Math.max(1L, totalMs) * 1_000_000L;
        StringBuilder sb = new StringBuilder();
        try (InputStream is = sock.getInputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            while (total < PORT43_MAX_BYTES) {
                long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
                if (remainingMs <= 0) throw port43Deadline(totalMs);
                // Tek okuma da kalan süreyi aşamaz (0 = sonsuz olduğundan en az 1 ms).
                int perRead = Math.max(1, perReadTimeoutMs);
                boolean cappedByDeadline = remainingMs < perRead;
                sock.setSoTimeout((int) Math.max(1L, Math.min(perRead, remainingMs)));
                int n;
                try {
                    n = is.read(buf);
                } catch (java.net.SocketTimeoutException e) {
                    // Okuma kalan süreyle kısaltıldıysa zaman aşımı TOPLAM sürenin dolmasıdır (ms yuvarlaması dahil).
                    if (cappedByDeadline || System.nanoTime() - deadline >= 0) throw port43Deadline(totalMs);
                    throw e;
                }
                if (n == -1) break;
                sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                total += n;
            }
        }
        return sb.toString();
    }

    private static java.net.SocketTimeoutException port43Deadline(long totalMs) {
        return new java.net.SocketTimeoutException("WHOIS yanıtı " + totalMs
                + " ms içinde tamamlanmadı — okuma kesildi (sunucu yanıtı çok yavaş gönderiyor)");
    }

    /** Tanılama adımı (Alan Adı Tanılama aracı): TCP/43 soketini dener, latency + hata sınıfı (CONNECT_TIMEOUT
     *  → port-43 egress kapalı olabilir) + varsa parse edilen expiry/registrar döner. lookup() mantığını yeniden kullanır. */
    public Map<String, Object> diagnose(String registrableDomain) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("step", "WHOIS");
        if (registrableDomain == null || registrableDomain.isBlank()) { step.put("status", "fail"); step.put("error_class", "UNKNOWN"); step.put("error", "invalid domain"); return step; }
        String tld = psl.tldOf(registrableDomain);
        // .tr → HTTPS web-whois adımı (port-43 kapalı). Kendi flag'i; socket whois-enabled'dan bağımsız.
        if ("tr".equals(tld) && trWebWhois.enabled()) return diagnoseTrWeb(registrableDomain, step);
        if (!enabled()) { step.put("status", "skip"); step.put("detail", "WHOIS kapalı (site.monitor.domain.whois-enabled=false)"); return step; }
        String server = serverFor(tld);
        if (server == null) { step.put("status", "fail"); step.put("error_class", "NO_SERVER"); step.put("detail", "." + tld + " için WHOIS sunucusu yok"); return step; }
        step.put("detail", "@" + server + ":43");
        long t0 = System.currentTimeMillis();
        try {
            String raw = query(server, registrableDomain);
            step.put("elapsed_ms", System.currentTimeMillis() - t0);
            if (raw == null || raw.isBlank()) { step.put("status", "fail"); step.put("error_class", "EMPTY"); step.put("error", "boş WHOIS yanıtı"); return step; }
            Map<String, Object> info = parsers.getOrDefault(tld, defaultParser).parse(raw);
            Object expiry = info.get("expiry_date");
            if (expiry == null) { step.put("status", "fail"); step.put("error_class", "NO_EXPIRY"); step.put("detail", "yanıtta süre bitişi ayrıştırılamadı"); return step; }
            step.put("status", "ok");
            step.put("expiry_date", expiry);
            step.put("registrar", info.get("registrar"));
            step.put("detail", "expiry: " + expiry);
            return step;
        } catch (Exception e) {
            step.put("elapsed_ms", System.currentTimeMillis() - t0);
            step.put("status", "fail");
            step.put("error_class", DiagnosticErrorClassifier.classify(e));
            step.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return step;
        }
    }

    /** .tr whois tanılama adımı (kaynak zinciri isimtescil→trabis→trabis43). fetch ağ hatalarını yutar → boş=EMPTY.
     *  Kazanan kaynağı {@code provider} olarak yazar → domain sorgulama kartı gösterir. */
    private Map<String, Object> diagnoseTrWeb(String reg, Map<String, Object> step) {
        step.put("detail", "TRABIS whois (isimtescil → trabis web → :43)");
        long t0 = System.currentTimeMillis();
        try {
            TrWebWhoisClient.Fetched f = trWebWhois.fetch(reg);
            step.put("elapsed_ms", System.currentTimeMillis() - t0);
            if (f == null || f.raw() == null || f.raw().isBlank()) {
                step.put("status", "fail"); step.put("error_class", "EMPTY");
                step.put("detail", "TRABIS whois boş/erişilemedi (isimtescil/trabis/:43)"); return step;
            }
            Map<String, Object> info = parsers.get("tr").parse(f.raw());
            Object expiry = info.get("expiry_date");
            if (expiry == null) {
                step.put("status", "fail"); step.put("error_class", "NO_EXPIRY");
                step.put("detail", "yanıtta süre bitişi ayrıştırılamadı"); return step;
            }
            step.put("status", "ok");
            step.put("expiry_date", expiry);
            step.put("registrar", info.get("registrar"));
            step.put("provider", f.provider());   // isimtescil / trabis / trabis43
            step.put("detail", "expiry: " + expiry);
            return step;
        } catch (Exception e) {
            step.put("elapsed_ms", System.currentTimeMillis() - t0);
            step.put("status", "fail");
            step.put("error_class", DiagnosticErrorClassifier.classify(e));
            step.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return step;
        }
    }

    private static Map<String, Object> err(String msg) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "NONE");
        out.put("error", msg);
        return out;
    }
}
