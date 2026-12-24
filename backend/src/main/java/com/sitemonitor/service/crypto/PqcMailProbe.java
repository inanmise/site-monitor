package com.sitemonitor.service.crypto;

import com.sitemonitor.service.AppSettingsService;
import com.sitemonitor.service.ProxySettings;
import com.sitemonitor.service.SecretMask;
import com.sitemonitor.service.SsrfGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.xbill.DNS.DClass;
import org.xbill.DNS.ExtendedResolver;
import org.xbill.DNS.MXRecord;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.Resolver;
import org.xbill.DNS.Section;
import org.xbill.DNS.Type;

import java.net.IDN;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * E-posta (MX) kuantum denetimi (2026-12-24, kuantum geçişi paket K-B): alan adının MX kayıtları aranır (dnsjava, sınırlı,
 * en çok {@value #MAX_MX} sunucu), her MX sunucusunda port 25 SMTP STARTTLS ile hibrit anahtar değişimi sondası
 * ({@link PqKeyExchangeProbe}, tek deneme). Sonuç MX sunucusu başınadır; toplu karar: hepsi hibrit → {@code PQ_HYBRID},
 * en az biri hibrit ama hepsi değil (ya da bazıları ölçülemedi) → {@code PARTIAL}, hibrit yok ama ölçülen var →
 * {@code CLASSIC_ONLY}, hiçbiri ölçülemedi → {@code UNKNOWN} (asla yeşil değil).
 *
 * <p>Her MX sunucusu {@link SsrfGuard} ile ayrı doğrulanır, doğrulanan adrese bağlanılır. SMTP asla HTTP vekiliyle
 * gönderilmez (vekil isteyen kayıt → {@link PqcProtocols#F_PROXY}). MX'ler sırayla ölçülür; her biri ancak kalan süre
 * {@code 2 × zaman aşımı + 0,5 sn}'yi karşılıyorsa başlar (yoksa {@link PqcProtocols#F_TIME}). Ek MX sunucusu çağıranın ana
 * bilgisayar sınırından düşülür ({@code grant}; gerçekten ölçülen ilk MX girdinin kendi yuvasıdır) — dolarsa
 * {@link PqcProtocols#F_HOST_LIMIT}. {@value #MAX_MX}'dan çok MX varsa ölçülmeyenler bilinmeyen sayılır (asla
 * {@code PQ_HYBRID}).
 *
 * <p>MX araması her çağrıda KENDİ çözümleyicisini kurar (paylaşılan nesnede zaman aşımı yarışı yok): DNS izlemesinin ana
 * sorgusuyla aynı sunucular (sistem DNS yapılandırması) ve uygulamanın {@code site.monitor.dns.query-timeout-ms} ayarı
 * (çağrının sınırının yarısını aşmaz); bütün bekleme yine çağrının sınırıyla kesilir. {@code site.monitor.dns.resolvers}
 * kullanılmaz — o liste yayılım karşılaştırması içindir (varsayılanı genel DNS sunucuları; iç alan adının MX'ini bilmez).
 */
@Slf4j
@Service
public class PqcMailProbe {

    public static final int MAX_MX = 10;
    static final String LOOKUP_OK = "OK";

    /** MX araması (testlerde sahte). */
    @FunctionalInterface
    public interface MxResolver {
        /** Sınırlı arama; hiçbir zaman {@code timeoutMs}'den çok beklemez. */
        MxLookup lookup(String domain, int timeoutMs);
    }

    /**
     * @param status {@code OK} ya da {@link PqcProtocols#F_NO_MX} / {@link PqcProtocols#F_NULL_MX} /
     *               {@link PqcProtocols#F_NO_DOMAIN} / {@link PqcProtocols#F_MX_LOOKUP_FAILED}
     * @param hosts  tercih sırasıyla MX adları (≤ {@value #MAX_MX})
     * @param total  kayıttaki MX sayısı (kesilmeden önce)
     */
    public record MxLookup(String status, List<String> hosts, int total) {}

    /** Bir MX sunucusunun ölçümü (sınamada sahte). */
    @FunctionalInterface
    public interface SmtpProbe {
        PqKeyExchangeProbe.Detail probe(InetAddress address, String sni, int timeoutMs);
    }

    @Value("${site.monitor.pqc.scan.timeout-seconds:8}")
    int timeoutSeconds = 8;

    private final SsrfGuard ssrf;
    private final ProxySettings proxy;
    MxResolver resolver = this::dnsLookup;
    SmtpProbe smtp = PqcMailProbe::smtpProbe;
    LongSupplier clock = System::currentTimeMillis;
    /** Çağrı başına çözümleyici (testler sahte verir); verilen sunucu başı zaman aşımıyla kurulur. */
    ResolverFactory resolverFactory = PqcMailProbe::systemResolver;
    private AppSettingsService appSettings;

    /** MX araması için çağrı başına yeni çözümleyici. */
    @FunctionalInterface
    interface ResolverFactory {
        Resolver create(Duration perServerTimeout) throws Exception;
    }

    public PqcMailProbe(SsrfGuard ssrf, ProxySettings proxy) {
        this.ssrf = ssrf;
        this.proxy = proxy;
    }

    @Autowired(required = false)
    void setAppSettings(AppSettingsService appSettings) {
        this.appSettings = appSettings;
    }

    int timeoutMs() {
        return Math.max(1, Math.min(timeoutSeconds, 60)) * 1000;
    }

    /**
     * @param domain   alan adı (ASCII, küçük harf)
     * @param budgetMs bu girdiye ayrılan süre (göreli; çağıranın saati bu sınıfın saatiyle karışmasın)
     * @param grant    ek MX sunucusu için ana bilgisayar sınırından bir yuva iste (true = verildi); null = sınırsız
     * @param stop     iptal / kapanış (null olabilir; iş parçacığı kesilmesi de durdurur)
     */
    public Map<String, Object> probe(String domain, boolean useProxy, long budgetMs, BooleanSupplier grant,
                                     BooleanSupplier stop) {
        long started = clock.getAsLong();
        long deadlineMs = started + Math.max(0L, budgetMs);
        int to = timeoutMs();
        MxLookup mx;
        try {
            mx = resolver.lookup(domain, Math.max(500, Math.min(to, (int) Math.max(500, deadlineMs - started))));
        } catch (RuntimeException e) {
            mx = new MxLookup(PqcProtocols.F_MX_LOOKUP_FAILED, List.of(), 0);
        }
        if (mx == null) mx = new MxLookup(PqcProtocols.F_MX_LOOKUP_FAILED, List.of(), 0);
        if (!LOOKUP_OK.equals(mx.status()) || mx.hosts().isEmpty()) {
            String f = LOOKUP_OK.equals(mx.status()) ? PqcProtocols.F_NO_MX : mx.status();
            Map<String, Object> m = PqcProtocols.failed(PqcHostList.KIND_MAIL, domain, PqcHostList.SMTP_PORT, f);
            m.put("mx_total", LOOKUP_OK.equals(mx.status()) ? 0 : null);
            m.put("elapsed_ms", Math.max(0, clock.getAsLong() - started));
            return m;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        int pq = 0, classic = 0, unknown = 0;
        boolean first = true;
        for (String host : mx.hosts()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("host", host);
            String reason = null;
            if ((stop != null && stop.getAsBoolean()) || Thread.currentThread().isInterrupted()) reason = PqcProtocols.F_TIME;
            else if (deadlineMs - clock.getAsLong() < 2L * to + 500) reason = PqcProtocols.F_TIME;
            else if (!first && grant != null && !grant.getAsBoolean()) reason = PqcProtocols.F_HOST_LIMIT;
            if (reason != null) {
                row.put("verdict", PqcProtocols.UNKNOWN);
                row.put("failure", null);
                row.put("not_scanned", reason);
                rows.add(row);
                unknown++;
                continue;
            }
            // girdinin kendi yuvası yalnız GERÇEKTEN ölçülen ilk MX'e; atlanan MX yuva harcamaz
            first = false;
            Map<String, Object> one = probeHost(host, useProxy, to);
            row.putAll(one);
            rows.add(row);
            String v = (String) one.get("verdict");
            if (PqcProtocols.PQ_HYBRID.equals(v)) pq++;
            else if (PqcProtocols.CLASSIC_ONLY.equals(v)) classic++;
            else unknown++;
        }
        // MAX_MX'ten çok MX: listelenmeyen (hiç ölçülmeyen) MX'ler de bilinmeyen — on hibrit asla yeşil sayılmaz
        unknown += Math.max(0, mx.total() - mx.hosts().size());
        String verdict = aggregate(pq, classic, unknown);
        Map<String, Object> m = PqcProtocols.unmeasured(PqcHostList.KIND_MAIL, domain, PqcHostList.SMTP_PORT,
                pq + classic > 0 ? "ok" : "error", null);
        m.remove("reason");
        m.put("mail_verdict", verdict);
        m.put("mail_failure", pq + classic > 0 ? null : PqcProtocols.F_MX_UNMEASURED);
        m.put("mx_hosts", rows);
        m.put("mx_total", mx.total());
        m.put("mx_truncated", mx.total() > mx.hosts().size());
        m.put("mx_measured", pq + classic);
        m.put("elapsed_ms", Math.max(0, clock.getAsLong() - started));
        return m;
    }

    /** SAF: MX kararlarından toplu karar (bilinmeyen asla hibrit sayılmaz). */
    static String aggregate(int pq, int classic, int unknown) {
        if (pq > 0 && classic == 0 && unknown == 0) return PqcProtocols.PQ_HYBRID;
        if (pq > 0) return PqcProtocols.PARTIAL;
        if (classic > 0) return PqcProtocols.CLASSIC_ONLY;
        return PqcProtocols.UNKNOWN;
    }

    private Map<String, Object> probeHost(String host, boolean useProxy, int to) {
        Map<String, Object> row = new LinkedHashMap<>();
        long t0 = clock.getAsLong();
        if (proxy != null && proxy.useFor(host, useProxy)) return verdictRow(PqcProtocols.UNKNOWN, PqcProtocols.F_PROXY, null, null);
        InetAddress addr;
        try {
            List<InetAddress> addrs = ssrf.validate(host);
            if (addrs == null || addrs.isEmpty()) return verdictRow(PqcProtocols.UNKNOWN, PqcProtocols.F_DNS, null, null);
            addr = addrs.get(0);
        } catch (SsrfGuard.UnresolvableHostException e) {
            return verdictRow(PqcProtocols.UNKNOWN, PqcProtocols.F_DNS, null, null);
        } catch (SsrfGuard.BlockedException e) {
            return verdictRow(PqcProtocols.UNKNOWN, PqcProtocols.F_BLOCKED, null, null);
        }
        PqKeyExchangeProbe.Detail d;
        try {
            d = smtp.probe(addr, host, to);
        } catch (RuntimeException e) {
            log.debug("MX kuantum denetimi beklenmeyen hata ({}): {}", SecretMask.logUrl(host), e.getClass().getSimpleName());
            d = null;
        }
        if (d == null) {
            row.putAll(verdictRow(PqcProtocols.UNKNOWN, PqcProtocols.F_ERROR, null, null));
        } else {
            String v = d.result() == PqKeyExchangeProbe.Result.SUPPORTED ? PqcProtocols.PQ_HYBRID
                    : d.result() == PqKeyExchangeProbe.Result.NOT_SUPPORTED ? PqcProtocols.CLASSIC_ONLY : PqcProtocols.UNKNOWN;
            String f = PqcProtocols.UNKNOWN.equals(v)
                    ? (d.failure() != null && PqcProtocols.FAILURES.contains(d.failure()) ? d.failure() : PqcProtocols.F_ERROR)
                    : null;
            String group = d.group() == null ? null : (d.group().length() <= 60 ? d.group() : d.group().substring(0, 60));
            row.putAll(verdictRow(v, f, d.tls13(), group));
        }
        row.put("elapsed_ms", Math.max(0, clock.getAsLong() - t0));
        return row;
    }

    private static Map<String, Object> verdictRow(String verdict, String failure, Boolean tls13, String group) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("verdict", verdict);
        r.put("failure", failure);
        r.put("tls13", tls13);
        r.put("group", group);
        return r;
    }

    /** Gerçek sonda: doğrulanan adrese bağlan, SMTP STARTTLS, hibrit ClientHello (tek deneme, bekçi 2 × zaman aşımı). */
    static PqKeyExchangeProbe.Detail smtpProbe(InetAddress address, String sni, int timeoutMs) {
        return PqKeyExchangeProbe.probeDetailed((to, onSocket) -> {
            Socket s = new Socket();
            onSocket.accept(s);
            s.connect(new InetSocketAddress(address, PqcHostList.SMTP_PORT), to);
            return s;
        }, sni, timeoutMs, StartTlsPreamble.Protocol.SMTP, true);
    }

    // ── MX araması ───────────────────────────────────────────────────────────────────────────────────────────────

    /** Sistem DNS sunucuları (DNS izlemesinin ana sorgusuyla aynı); her çağrıda yeni nesne, kendi zaman aşımıyla. */
    private static Resolver systemResolver(Duration perServerTimeout) throws Exception {
        ExtendedResolver r = new ExtendedResolver();
        r.setTimeout(perServerTimeout);
        return r;
    }

    /** SAF: sunucu başı zaman aşımı — uygulama ayarı, en az 500 ms, çağrı sınırının yarısını aşmaz. */
    static long perServerTimeoutMs(int appQueryTimeoutMs, int callTimeoutMs) {
        long half = Math.max(500L, callTimeoutMs / 2L);
        return Math.max(500L, Math.min(Math.max(500L, appQueryTimeoutMs), half));
    }

    private int appQueryTimeoutMs() {
        if (appSettings == null) return 2000;
        try {
            return appSettings.getInt("site.monitor.dns.query-timeout-ms", 2000);
        } catch (RuntimeException e) {
            return 2000;
        }
    }

    /** dnsjava ile MX araması; bütün bekleme {@code timeoutMs} ile sınırlı ({@code sendAsync … get}). */
    MxLookup dnsLookup(String domain, int timeoutMs) {
        try {
            Name name = Name.fromString(domain.endsWith(".") ? domain : domain + ".");
            Message query = Message.newQuery(Record.newRecord(name, Type.MX, DClass.IN));
            Resolver r = resolverFactory.create(Duration.ofMillis(perServerTimeoutMs(appQueryTimeoutMs(), timeoutMs)));
            Message resp = r.sendAsync(query).toCompletableFuture().get(Math.max(500, timeoutMs), TimeUnit.MILLISECONDS);
            if (resp.getRcode() == Rcode.NXDOMAIN) return new MxLookup(PqcProtocols.F_NO_DOMAIN, List.of(), 0);
            if (resp.getRcode() != Rcode.NOERROR) return new MxLookup(PqcProtocols.F_MX_LOOKUP_FAILED, List.of(), 0);
            List<int[]> order = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (Record rec : resp.getSection(Section.ANSWER)) {
                if (!(rec instanceof MXRecord mx)) continue;
                if (names.size() >= 50) break;
                names.add(mx.getTarget().toString(true));
                order.add(new int[] {mx.getPriority(), names.size() - 1});
            }
            List<String> sorted = new ArrayList<>();
            order.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
            for (int[] o : order) sorted.add(names.get(o[1]));
            return fromNames(sorted);
        } catch (java.util.concurrent.TimeoutException e) {
            return new MxLookup(PqcProtocols.F_MX_LOOKUP_FAILED, List.of(), 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new MxLookup(PqcProtocols.F_MX_LOOKUP_FAILED, List.of(), 0);
        } catch (Exception e) {
            return new MxLookup(PqcProtocols.F_MX_LOOKUP_FAILED, List.of(), 0);
        }
    }

    /**
     * SAF: tercih sırasındaki MX adları → arama sonucu. Boş liste {@code NO_MX}; tek "." (RFC 7505 null MX) {@code NULL_MX};
     * geçersiz adlar atlanır, tekrarlar bir kez, en çok {@value #MAX_MX}.
     */
    static MxLookup fromNames(List<String> names) {
        if (names == null || names.isEmpty()) return new MxLookup(PqcProtocols.F_NO_MX, List.of(), 0);
        Set<String> out = new LinkedHashSet<>();
        Set<String> seen = new java.util.HashSet<>();
        int total = 0;
        boolean nullMx = false;
        for (String raw : names) {
            if (raw == null) continue;
            String n = raw.trim();
            if (n.isEmpty() || ".".equals(n)) { nullMx = true; continue; }
            if (n.endsWith(".")) n = n.substring(0, n.length() - 1);
            String ascii;
            try {
                ascii = IDN.toASCII(n, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            } catch (RuntimeException e) {
                continue;
            }
            if (!PqcHostList.validHostname(ascii)) continue;
            if (!seen.add(ascii)) continue;
            total++;
            if (out.size() < MAX_MX) out.add(ascii);
        }
        if (out.isEmpty()) return new MxLookup(nullMx ? PqcProtocols.F_NULL_MX : PqcProtocols.F_NO_MX, List.of(), 0);
        return new MxLookup(LOOKUP_OK, List.copyOf(out), total);
    }
}
