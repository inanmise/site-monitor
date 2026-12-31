package com.sitemonitor.service.crypto;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.CertificateService;
import com.sitemonitor.service.cache.CacheBus;
import com.sitemonitor.service.cache.CacheBusNames;
import com.sitemonitor.util.TtlMemo;
import com.sitemonitor.service.RenewalForecastService;
import com.sitemonitor.service.retention.RetentionCatalog;
import com.sitemonitor.service.retention.RetentionPolicy;
import com.sitemonitor.service.retention.RetentionService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Kuantum geçişi analiz sayfası (paket D, 2026-12-11): {@code GET /api/pqc/overview}.
 *
 * <p>Kaynak, Tüm Sertifikalar tablosunun KENDİ listesidir ({@link CertificateService#getAllLatestForTeams}, önbellekli
 * DTO'lar — ek sorgu yok); kapsam da aynı ({@code scope=mine|all}), böylece sayfadaki her sayı tablonun
 * {@code c_pq=<SEVİYE>} süzgecinin satır sayısına eşittir. Seviye / neden satırın kendi {@code pqc_level} /
 * {@code pqc_reasons} alanıdır ({@link PqcReadiness}, okuma anında) — sayfa yeniden hesaplamaz.
 *
 * <p>Bilinmeyen asla "hazır" sayılmaz: ölçülmemiş uç {@code UNKNOWN}, yüklenen sertifika {@code NOT_APPLICABLE};
 * {@code tls13.unknown} / {@code kex_unknown} ayrı sayılır. Sonuç kapsam anahtarı başına
 * {@code site.monitor.pqc.overview-cache-ms} (30 sn) saklanır; {@code fresh} belleği en fazla 5 sn'de bir atlar.
 */
@Service
@RequiredArgsConstructor
public class PqcOverviewService {

    static final long FRESH_MIN_MS = 5_000L;
    /** Eylem listesi tavanı (en kötüden). */
    public static final int TOP_LIMIT = 50;
    /** CA ve anahtar değişimi grubu listelerinin tavanı. */
    public static final int LIST_LIMIT = 20;
    /** Özel PKI envanterinde en çok kaç CA grubu (paket F4; fazlası {@code truncated}). */
    public static final int PRIVATE_GROUP_LIMIT = 50;
    /** Bir özel PKI grubunda gösterilen en çok alan adı / takım adı. */
    public static final int PRIVATE_SAMPLE_LIMIT = 5;
    /** Yenileme takviminde en çok kaç ay (ileriye dönük ~3 yıl; fazlası {@code months_truncated}). */
    public static final int MONTHS_LIMIT = 36;
    /** Chrome kuralının yürürlüğe girdiği gün (İstanbul takvimi). */
    public static final LocalDate DEADLINE = LocalDate.of(2027, 3, 15);
    private static final ZoneId ORG_ZONE = ZoneId.of("Europe/Istanbul");
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private static final Logger log = LoggerFactory.getLogger(PqcOverviewService.class);

    private final CertificateService certService;

    /**
     * Paket K-C: parmak izi grupları (Vade Takvimi'nin kurum geneli belleği, ek sorgu yok). Yoksa (elle kurulan testler,
     * dilim testleri) yenileme tuzağı / ömür blokları HİÇ yazılmaz — eski yanıt birebir.
     */
    @Autowired(required = false)
    RenewalForecastService renewalForecast;
    /** {@code certificate_checks} saklama günü — geçmişin kaç günü kapsadığı (yoksa politika varsayılanı). */
    @Autowired(required = false)
    RetentionService retentionService;
    /**
     * Paket K-D: kabul edilmiş risk kaydı ({@code pqc_exceptions}). Yoksa (elle kurulan testler) kabul edilmiş risk
     * blokları HİÇ yazılmaz ve yol haritasının {@code accepted} sayıları bilinmiyor ({@code null}).
     */
    @Autowired(required = false)
    PqcExceptionService exceptionService;

    @Value("${site.monitor.pqc.overview-cache-ms:30000}")
    long cacheMs = 30_000L;
    private final TtlMemo<Map<String, Object>> memo = new TtlMemo<>(500);
    /**
     * Bellek kuşağı (K-D inceleme, 2026-12-31): anahtarın parçası. Boşaltma kuşağı artırır, böylece boşaltmayla yarışan bir
     * hesap eski kuşağın anahtarına yazar ve bir daha okunmaz (eski istisna listesi yeniden sunulmaz).
     */
    private final AtomicLong generation = new AtomicLong();
    private volatile CacheBus cacheBus;

    /**
     * Önbellek veri yolu (çok pod): bu pod'da istisna kaydı değişince diğer pod'ların özet belleği de bir yoklamada
     * (~2 sn) boşalır. Bean yoksa (elle kurulan testler) yalnız yerel bellek boşalır.
     */
    @Autowired(required = false)
    void setCacheBus(CacheBus bus) {
        this.cacheBus = bus;
        if (bus != null) bus.register(CacheBusNames.PQC_OVERVIEW, this::invalidateLocal);
    }

    /**
     * @param teamIds {@code null} → tüm aktif envanter; liste → yalnız o takımların (SY) kayıtları; boş → hiçbiri
     * @param fresh   belleği atla (en fazla {@link #FRESH_MIN_MS}'de bir yeniden hesaplanır)
     */
    public Map<String, Object> overview(List<Long> teamIds, boolean fresh) {
        long ttl = fresh && cacheMs > 0 ? Math.min(cacheMs, FRESH_MIN_MS) : cacheMs;
        Map<String, Object> m = memo.get(generation.get() + "|" + TtlMemo.scopeKey(teamIds == null, teamIds), ttl, false,
                () -> build(certService.getAllLatestForTeams(teamIds), Instant.now(), certService.renewalPlansOrNull(), true,
                        history(), exceptionService == null ? null : exceptionService.snapshot()),
                // Okunamayan bölümlü (plan / yenileme geçmişi / istisna kaydı okunamadı) yanıt belleğe alınmaz — bir okuma
                // hatası 30 sn herkese yansımasın.
                v -> "unavailable".equals(v.get("renewal_plans")) || historyUnavailable(v)
                        || Boolean.TRUE.equals(v.get("exceptions_unavailable")) ? 0L : Long.MAX_VALUE);
        return m == null ? null : new LinkedHashMap<>(m);
    }

    /**
     * Paket K-D: istisna kaydı değişti — bu pod'un özet belleği atılır ve önbellek veri yolunda yayınlanır; diğer pod'lar
     * bir yoklamada (~2 sn) boşaltır (veri yolu yoksa / tablo eksikse en çok {@code cacheMs} sonra).
     */
    public void invalidate() {
        invalidateLocal();
        CacheBus bus = cacheBus;
        if (bus != null) bus.bump(CacheBusNames.PQC_OVERVIEW);
    }

    /** Yalnız yerel boşaltma (veri yolunun uzak boşaltıcısı da budur — asla yayınlamaz, veritabanı okumaz). */
    void invalidateLocal() {
        generation.incrementAndGet();
        memo.clear();
    }

    /**
     * Yenileme geçmişi (paket K-C): kurum geneli parmak izi grupları + kapsadığı gün. Bean yoksa {@code null} (bloklar
     * yazılmaz); okuma hatası → {@link PqcRenewalInsights.History#unavailable} (bloklar "okunamadı" der, belleğe alınmaz).
     */
    PqcRenewalInsights.History history() {
        if (renewalForecast == null) return null;
        int days = historyDays();
        try {
            return new PqcRenewalInsights.History(renewalForecast.sharedRenewalGroups(), true, days);
        } catch (RuntimeException e) {
            log.warn("Kuantum özeti: yenileme geçmişi okunamadı — tuzak / ömür blokları 'okunamadı' der: {}",
                    e.getClass().getSimpleName());
            return PqcRenewalInsights.History.unavailable(days);
        }
    }

    /** Geçmişin kapsadığı gün: grup penceresi ile sertifika kontrolleri saklama süresinin küçüğü. */
    int historyDays() {
        int retention = 180;
        RetentionPolicy p = RetentionCatalog.byId("series-certificate").orElse(null);
        if (p != null) {
            retention = p.defaultDays();
            try {
                if (retentionService != null) {
                    int d = retentionService.effectiveDays(p);
                    if (d > 0) retention = d;
                }
            } catch (RuntimeException e) {
                // okunamadı → politika varsayılanı
            }
        }
        return Math.min(RenewalForecastService.GROUP_WINDOW_DAYS, retention);
    }

    @SuppressWarnings("unchecked")
    static boolean historyUnavailable(Map<String, Object> v) {
        Object t = v.get("renewal_trap");
        return t instanceof Map<?, ?> m && "unavailable".equals(((Map<String, Object>) m).get("status"));
    }

    /**
     * Sertifika penceresinin kuantum bölümü (paket K-C): tek kaydın yenileme tuzağı / sabitleme / ömür özeti. Kayıt kurum
     * geneli önbellekli listeden bulunur; kapsam SY ∪ UG ({@code owner_team_ids} — sertifika penceresiyle aynı kural): kapsam
     * dışı ya da yok → {@code null} (denetleyici 404 der, sızıntı yok). Özet sayfası ({@link #overview}) SY kapsamını
     * kullanır; bu fark belgelidir. Geçmiş yalnız bu alanın gruplarıdır (kurum belleği tazeyse ondan, değilse dar sorgu) —
     * pencere her açılışta kurum geneli sorguyu tetiklemez.
     */
    public Map<String, Object> certInsight(List<Long> teamIds, String domain, Integer port) {
        if (domain == null || domain.isBlank()) return null;
        if (teamIds != null && teamIds.isEmpty()) return null;
        String d = domain.trim();
        CertificateDto hit = null;
        for (CertificateDto c : certService.getAllLatest()) {
            if (c == null || c.getDomain() == null || !c.getDomain().equalsIgnoreCase(d)) continue;
            if (port != null && c.getPort() != null && !port.equals(c.getPort())) continue;
            if (!inScope(c, teamIds)) continue;
            hit = c;
            break;
        }
        if (hit == null) return null;
        Instant now = Instant.now();
        Map<String, Object> out = PqcRenewalInsights.certInsight(hit, domainHistory(hit.getDomain()), now);
        out.put("history_available", renewalForecast != null);
        return out;
    }

    /** Kayıt kapsamda mı: {@code null} = herkes; aksi halde sahip takımlardan (SY ∪ UG) biri listede. */
    static boolean inScope(CertificateDto c, List<Long> teamIds) {
        if (teamIds == null) return true;
        List<Long> owners = c.getOwnerTeamIds();
        if (owners == null || owners.isEmpty()) return c.getTeamId() != null && teamIds.contains(c.getTeamId());
        for (Long id : owners) if (id != null && teamIds.contains(id)) return true;
        return false;
    }

    /** Tek alanın geçmişi (sertifika penceresi); bean yoksa {@code null}, okuma hatası → "okunamadı". */
    PqcRenewalInsights.History domainHistory(String domain) {
        if (renewalForecast == null) return null;
        int days = historyDays();
        try {
            List<Object[]> g = renewalForecast.renewalGroupsForDomain(domain);
            Map<String, List<Object[]>> m = new java.util.HashMap<>();
            if (domain != null && g != null) m.put(domain, g);
            return new PqcRenewalInsights.History(m, true, days);
        } catch (RuntimeException e) {
            log.warn("Kuantum sertifika özeti: alanın yenileme geçmişi okunamadı — durum bilinmiyor: {}",
                    e.getClass().getSimpleName());
            return PqcRenewalInsights.History.unavailable(days);
        }
    }

    /**
     * Sayfanın satırları (paket F3, CBOM): {@link #overview} ile AYNI liste ve kapsam (önbellekli DTO'lar, ek sorgu yok).
     */
    public List<CertificateDto> rows(List<Long> teamIds) {
        return certService.getAllLatestForTeams(teamIds);
    }

    /** Saf hesap (testler doğrudan çağırır) — yenileme planı bilgisi olmadan (plan alanları hiç yazılmaz). */
    public static Map<String, Object> build(List<CertificateDto> rows, Instant now) {
        return build(rows, now, null, false);
    }

    /**
     * Saf hesap, yenileme planlarıyla (paket F2): {@code plans} = alan adı → {gün, not} ({@code null} = okunamadı →
     * {@code renewal_plans: "unavailable"}; eylem listesi "plan bilinmiyor" der, asla "plan yok").
     */
    public static Map<String, Object> build(List<CertificateDto> rows, Instant now, Map<String, String[]> plans,
                                            boolean includePlans) {
        return build(rows, now, plans, includePlans, null);
    }

    /**
     * Saf hesap, yenileme geçmişiyle (paket K-C): {@code history} null = bean yok → {@code renewal_trap} / {@code lifetime}
     * HİÇ yazılmaz; okunamadı → bloklar {@code status} "unavailable" / "partial" ile yazılır. {@code pinned_affected}
     * geçmiş istemez, her zaman yazılır.
     */
    public static Map<String, Object> build(List<CertificateDto> rows, Instant now, Map<String, String[]> plans,
                                            boolean includePlans, PqcRenewalInsights.History history) {
        return build(rows, now, plans, includePlans, history, null);
    }

    /**
     * Saf hesap, kabul edilmiş risk kaydıyla (paket K-D): {@code exceptions} null = kayıt servisi yok → kabul edilmiş risk
     * blokları HİÇ yazılmaz; okunamadı ({@code ok == false}) → {@code exceptions_unavailable: true}, sayılar bilinmiyor.
     *
     * <p>Kural: {@code levels} ve dağılımlar ÖLÇÜLDÜĞÜ GİBİ kalır (Tüm Sertifikalar tablosunun {@code c_pq} sayısına eşit);
     * bitmemiş istisnası olan ve seviyesi READY olmayan satır ({@link #acceptedLevel}) {@code accepted_risk}'te AYRI sayılır,
     * {@code levels_open}'dan ve eylem listelerinden ({@code top}, {@code top_by_priority}, {@code top_total}) düşer; süresi
     * dolmuş istisna normal sayıma döner ve satır {@code exception.expired} taşır.
     */
    public static Map<String, Object> build(List<CertificateDto> rows, Instant now, Map<String, String[]> plans,
                                            boolean includePlans, PqcRenewalInsights.History history,
                                            PqcExceptionService.Snapshot exceptions) {
        List<CertificateDto> list = rows == null ? List.of() : rows;
        LocalDate today = now.atZone(ORG_ZONE).toLocalDate();

        Map<String, Integer> levels = zeroMap(PqcReadiness.LEVELS);
        Map<String, Integer> reasons = zeroMap(PqcReadiness.REASONS);
        Map<String, Integer> tls13 = new LinkedHashMap<>();
        tls13.put("yes", 0); tls13.put("no", 0); tls13.put("unknown", 0);
        Map<String, Integer> kex = new HashMap<>();
        int kexUnknown = 0;
        Map<String, Integer> chain = new LinkedHashMap<>();
        for (String k : List.of("affected", "private", "ok", "unknown")) chain.put(k, 0);
        Map<String, Integer> caCounts = new HashMap<>();
        Map<String, Map<String, Object>> teams = new LinkedHashMap<>();
        Map<String, Map<String, Object>> tiers = new LinkedHashMap<>();
        List<CertificateDto> actionable = new ArrayList<>();
        int network = 0;
        // Yenileme takvimi (paket D2): kritik sertifikalar NE ZAMAN bitiyor — kural tarihinden önce bitenler doğal yenilemede
        // P-256 olmayan CA'ya geçebilir; sonra bitenler erken yenileme ister. Ay = İstanbul takvim ayı.
        Instant deadlineAt = DEADLINE.atStartOfDay(ORG_ZONE).toInstant();
        Map<String, Integer> critMonths = new java.util.TreeMap<>();
        // ay başına kural tarihinden ÖNCE bitenler (kural ayının çubuğu ikiye bölünür — ayın 15'inden önce / sonra)
        Map<String, Integer> critMonthsBefore = new java.util.HashMap<>();
        int critBefore = 0, critAfter = 0, critUnknown = 0, critExpired = 0;
        // Süresi zaten dolmuş kritikler ayrı sayılır ve BU AYIN çubuğuna katılır: eski aylar 36 aylık pencereyi doldurup
        // gerçek yaklaşan ayları dışarı itmesin.
        java.time.YearMonth thisMonth = java.time.YearMonth.from(now.atZone(ORG_ZONE));
        // Özel PKI envanteri (2026-12-12, paket F4): kökü Chrome Root Store'da olmayan zincirler — Chrome'un kuralı bunlara
        // UYGULANMAZ; kurum kendi PQC geçişini planlar. Bilgi amaçlı, ağ isteği yok, AYNI geçişte sayılır.
        Map<String, Map<String, Object>> privGroups = new LinkedHashMap<>();
        int privTotal = 0;
        // Veri hassasiyeti ve "şimdi topla, sonra çöz" (paket G3): hassasiyet dağılımı EYLEM LİSTESİNDEKİ (kritik / risk /
        // kısmi) sertifikalar üzerinden; belirtilmemiş ayrı sayılır (asla "düşük" değil). HNDL: anahtar değişimi / TLS 1.3
        // nedeni olan ve hassasiyeti yüksek olanlar; nedeni olup hassasiyeti belirtilmemiş olanlar "bilinmiyor".
        Map<String, Integer> sensCounts = new LinkedHashMap<>();
        for (String k : com.sitemonitor.model.DataSensitivity.VALUES) sensCounts.put(k, 0);
        sensCounts.put("UNKNOWN", 0);
        int hndlAtRisk = 0, hndlUnknown = 0, hndlExposed = 0;
        Map<CertificateDto, PqcPriority.Result> prio = new java.util.IdentityHashMap<>();
        Map<String, Integer> helloCounts = new LinkedHashMap<>();
        for (String k : List.of("ok", "failed", "unknown", "not_asked")) helloCounts.put(k, 0);
        List<CertificateDto> helloFailed = new ArrayList<>();
        // Derin ölçüm dağılımı (paket K-A): grup matrisi, taslak grup, HelloRetryRequest ve düğümler — yalnız ağ satırları.
        DeepTally deepTally = new DeepTally();
        // Yol haritası (paket K-D): kilometre taşı başına etkilenen sayısı — AYNI geçişte, ek sorgu yok
        PqcTimeline.Tally tally = new PqcTimeline.Tally();
        boolean excKnown = exceptions != null && exceptions.ok();
        Map<String, Integer> openLevels = zeroMap(PqcReadiness.LEVELS);
        Map<String, Integer> acceptedLevels = zeroMap(PqcReadiness.LEVELS);
        List<Object[]> acceptedRows = new ArrayList<>();   // [dto, info]
        int excExpired = 0, excNoLongerNeeded = 0;
        Map<CertificateDto, PqcExceptionService.Info> expiredExc = new java.util.IdentityHashMap<>();

        for (CertificateDto c : list) {
            if (c == null) continue;
            String raw = c.getPqcLevel();   // List.of#contains(null) NPE atar
            String level = raw != null && PqcReadiness.LEVELS.contains(raw) ? raw : PqcReadiness.UNKNOWN;
            levels.merge(level, 1, Integer::sum);
            PqcExceptionService.Info exc = excKnown ? exceptions.of(c.getDomain()) : null;
            boolean accepted = exc != null && !exc.expired() && acceptedLevel(level);
            if (exc != null && !exc.expired() && !acceptedLevel(level)) excNoLongerNeeded++;
            if (exc != null && exc.expired()) {
                excExpired++;
                expiredExc.put(c, exc);
            }
            if (accepted) {
                acceptedLevels.merge(level, 1, Integer::sum);
                acceptedRows.add(new Object[] {c, exc});
            } else {
                openLevels.merge(level, 1, Integer::sum);
            }
            tally.add(c, accepted);
            if (c.getPqcReasons() != null) {
                for (String r : c.getPqcReasons()) if (r != null && reasons.containsKey(r)) reasons.merge(r, 1, Integer::sum);
            }
            boolean manual = PqcReadiness.NOT_APPLICABLE.equals(level);
            if (!manual) {
                network++;
                // Büyük ClientHello uyumu (paket F4) — eski istemci kataloğu (paket G2) bu sayıyı bağ olarak gösterir
                String hc = c.getPqHelloCompat();
                String hk = hc == null ? "not_asked" : switch (hc) {
                    case "ok", "failed", "unknown" -> hc;
                    default -> "not_asked";
                };
                helloCounts.merge(hk, 1, Integer::sum);
                if ("failed".equals(hk)) helloFailed.add(c);
                Boolean t13 = c.pqcTls13Value();
                tls13.merge(t13 == null ? "unknown" : (t13 ? "yes" : "no"), 1, Integer::sum);
                String g = c.pqcKexGroupValue();
                if (g == null || g.isBlank()) kexUnknown++;
                else kex.merge(g.trim(), 1, Integer::sum);
                deepTally.add(c.getPqDeepRaw(), now);
            }
            String cp = c.pqcChainValue();
            String chainKey = ChromeP256CaRule.AFFECTED.equals(cp) ? "affected"
                    : ChromeP256CaRule.PRIVATE.equals(cp) ? "private"
                    : ChromeP256CaRule.OK.equals(cp) ? "ok" : "unknown";
            chain.merge(chainKey, 1, Integer::sum);
            if ("affected".equals(chainKey) && c.pqcCaSubjectsValue() != null) {
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (String s : c.pqcCaSubjectsValue()) {
                    if (s == null || s.isBlank()) continue;
                    String name = s.trim();
                    if (seen.add(name)) caCounts.merge(name, 1, Integer::sum);
                }
            }
            if (isPrivatePki(c)) {
                privTotal++;
                notePrivate(privGroups, c);
            }
            String teamKey = c.getTeamId() == null ? "-" : String.valueOf(c.getTeamId());
            Map<String, Object> tr = teams.computeIfAbsent(teamKey, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("team_id", c.getTeamId());
                m.put("team_name", c.getTeamName());
                m.put("total", 0);
                m.put("levels", zeroMap(PqcReadiness.LEVELS));
                return m;
            });
            if (tr.get("team_name") == null && c.getTeamName() != null) tr.put("team_name", c.getTeamName());
            bump(tr, level);
            if (excKnown) tr.merge("accepted", accepted ? 1 : 0, (a, b) -> (Integer) a + (Integer) b);
            PqcPriority.Result pr = PqcPriority.of(level, c.getPqcReasons(), c.getDataSensitivity(), c.getTier());
            tr.putIfAbsent("hndl_at_risk", 0);
            if (pr.exposed()) hndlExposed++;
            if (Boolean.TRUE.equals(pr.hndl())) {
                hndlAtRisk++;
                tr.put("hndl_at_risk", (Integer) tr.get("hndl_at_risk") + 1);
            } else if (pr.hndl() == null && pr.exposed()) hndlUnknown++;
            String tierKey = c.getTier() == null ? "-" : String.valueOf(c.getTier());
            Map<String, Object> tierRow = tiers.computeIfAbsent(tierKey, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("tier", c.getTier());
                m.put("total", 0);
                m.put("levels", zeroMap(PqcReadiness.LEVELS));
                return m;
            });
            bump(tierRow, level);
            if (PqcReadiness.CRITICAL.equals(level) || PqcReadiness.RISK.equals(level)
                    || PqcReadiness.PARTIAL.equals(level)) {
                // Kabul edilmiş risk eylem listesine girmez (paket K-D); hassasiyet dağılımı ölçüldüğü gibi kalır
                if (!accepted) actionable.add(c);
                prio.put(c, pr);
                String sk = c.getDataSensitivity() != null && sensCounts.containsKey(c.getDataSensitivity())
                        ? c.getDataSensitivity() : "UNKNOWN";
                sensCounts.merge(sk, 1, Integer::sum);
            }
            if (PqcReadiness.CRITICAL.equals(level)) {
                Instant na = parseInstant(c.getNotAfter());
                if (na == null) critUnknown++;
                else {
                    if (na.isBefore(deadlineAt)) critBefore++; else critAfter++;
                    if (na.isBefore(now)) critExpired++;
                    java.time.YearMonth ym = java.time.YearMonth.from(na.atZone(ORG_ZONE));
                    String monthKey = (ym.isBefore(thisMonth) ? thisMonth : ym).toString();
                    critMonths.merge(monthKey, 1, Integer::sum);
                    if (na.isBefore(deadlineAt)) critMonthsBefore.merge(monthKey, 1, Integer::sum);
                }
            }
        }

        actionable.sort(Comparator
                .comparingInt((CertificateDto c) -> PqcReadiness.LEVELS.indexOf(c.getPqcLevel()))
                .thenComparingInt(c -> c.getTier() == null ? 99 : c.getTier())
                .thenComparing(c -> c.getDomain() == null ? "" : c.getDomain()));
        Map<CertificateDto, PqcRenewalTrap.Verdict> traps = PqcRenewalInsights.verdicts(list, history);
        Map<CertificateDto, Map<String, Object>> rowMaps = new java.util.IdentityHashMap<>();
        java.util.function.Function<CertificateDto, Map<String, Object>> rowOf = c -> rowMaps.computeIfAbsent(c,
                k -> withException(topRow(k, prio.get(k), includePlans ? plans : null, traps.get(k), today),
                        expiredExc.get(k)));
        List<Map<String, Object>> top = new ArrayList<>();
        for (CertificateDto c : actionable) {
            if (top.size() >= TOP_LIMIT) break;
            top.add(rowOf.apply(c));
        }
        // Öncelik sırası (paket G3): puan ↓, seviye (kötüden), katman ↑ (katmansız sonda), alan adı ↑ — AYRI liste; kesim
        // öncelik üzerinden yapılır (50 kritikten sonra gelen yüksek hassasiyetli bir RİSK satırı da listeye girer).
        List<CertificateDto> byPriority = new ArrayList<>(actionable);
        byPriority.sort(Comparator
                .comparingInt((CertificateDto c) -> -priorityOf(prio.get(c)))
                .thenComparingInt(c -> PqcReadiness.LEVELS.indexOf(c.getPqcLevel()))
                .thenComparingInt(c -> c.getTier() == null ? 99 : c.getTier())
                .thenComparing(c -> c.getDomain() == null ? "" : c.getDomain()));
        List<Map<String, Object>> topByPriority = new ArrayList<>();
        for (CertificateDto c : byPriority) {
            if (topByPriority.size() >= TOP_LIMIT) break;
            topByPriority.add(rowOf.apply(c));
        }

        List<Map<String, Object>> byTeam = new ArrayList<>(teams.values());
        for (Map<String, Object> tr : byTeam) putScore(tr);
        byTeam.sort(Comparator
                .comparingInt((Map<String, Object> m) -> -lv(m, PqcReadiness.CRITICAL))
                .thenComparingInt(m -> -lv(m, PqcReadiness.RISK))
                .thenComparingInt(m -> -lv(m, PqcReadiness.PARTIAL))
                .thenComparing(m -> m.get("team_id") == null ? 1 : 0)
                .thenComparing(m -> m.get("team_name") == null ? "" : String.valueOf(m.get("team_name"))));
        List<Map<String, Object>> byTier = new ArrayList<>(tiers.values());
        byTier.sort(Comparator.comparingInt(m -> m.get("tier") == null ? 99 : (Integer) m.get("tier")));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deadline", DEADLINE.toString());
        out.put("days_left", ChronoUnit.DAYS.between(today, DEADLINE));
        out.put("generated_at", ISO.format(now));
        out.put("total", levels.values().stream().mapToInt(Integer::intValue).sum());
        out.put("network_total", network);
        out.put("levels", levels);
        out.put("reasons", reasons);
        // Paket H (etki grafiği): tek neden giderilseydi kaç kritik / riskli sertifika iyileşirdi — aynı satırlar, saf hesap
        out.put("reason_impact", PqcSimulation.reasonImpact(list));
        out.put("tls13", tls13);
        out.put("kex_groups", ranked(kex, "group"));
        out.put("kex_unknown", kexUnknown);
        out.put("chain", chain);
        out.put("by_ca", ranked(caCounts, "name"));
        out.put("by_ca_total", caCounts.size());
        out.put("by_team", byTeam);
        out.put("by_tier", byTier);
        out.put("top", top);
        out.put("top_total", actionable.size());
        out.put("top_truncated", actionable.size() > top.size());
        // Öncelik (paket G3): aynı satır biçimi, öncelik sırasıyla; hassasiyet dağılımı ve HNDL sayaçları
        out.put("top_by_priority", topByPriority);
        out.put("sensitivity", sensCounts);
        Map<String, Object> hndl = new LinkedHashMap<>();
        hndl.put("at_risk", hndlAtRisk);
        hndl.put("unknown_sensitivity", hndlUnknown);
        hndl.put("exposed", hndlExposed);
        out.put("hndl", hndl);
        Map<String, Object> expiry = new LinkedHashMap<>();
        expiry.put("before_deadline", critBefore);
        expiry.put("after_deadline", critAfter);
        expiry.put("unknown", critUnknown);
        expiry.put("expired", critExpired);
        List<Map<String, Object>> months = new ArrayList<>();
        for (Map.Entry<String, Integer> e : critMonths.entrySet()) {
            if (months.size() >= MONTHS_LIMIT) break;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("month", e.getKey());
            m.put("count", e.getValue());
            m.put("before", critMonthsBefore.getOrDefault(e.getKey(), 0));
            months.add(m);
        }
        expiry.put("months", months);
        expiry.put("months_truncated", critMonths.size() > months.size());
        out.put("critical_expiry", expiry);
        out.put("private_pki", privateSummary(privGroups, privTotal));
        out.put("hello_compat", helloSummary(helloCounts, helloFailed));
        out.put("pq_groups", deepTally.summary());
        // Paket K-C: sabitlenmiş (pinning) ve P-256 kuralından etkilenen kayıtlar — geçmiş istemez
        out.put("pinned_affected", PqcRenewalInsights.pinnedSummary(list));
        // Ömür özeti yol haritasının ömür satırlarını da besler (geçerlilik tabanlı; geçmiş yoksa yalnız blok yazılmaz)
        Map<String, Object> lifetimeBlock = PqcRenewalInsights.lifetimeSummary(list, history, now);
        if (history != null) {
            out.put("renewal_trap", PqcRenewalInsights.trapSummary(list, traps, history, today));
            out.put("lifetime", lifetimeBlock);
        }
        out.put("timeline", tally.toMap(today, lifetimeBlock, excKnown));
        if (exceptions != null) {
            if (!excKnown) {
                out.put("exceptions_unavailable", true);
            } else {
                out.put("levels_open", openLevels);
                out.put("accepted_risk", acceptedSummary(acceptedLevels, acceptedRows, excExpired, excNoLongerNeeded, today));
            }
        }
        // Takım hazırlık puanı (paket F2): kurum / kapsam puanı — aynı tanım (PqcTeamScore)
        PqcTeamScore.Score org = PqcTeamScore.of(levels);
        Map<String, Object> score = new LinkedHashMap<>();
        score.put("score", org.score());
        score.put("decided", org.decided());
        score.put("unknown", org.unknown());
        out.put("score", score);
        if (includePlans) {
            out.put("renewal_plans", plans == null ? "unavailable" : "ok");
            if (plans != null) {
                // Kritik sertifikaların planı: kaç tanesi planlı, kaçı kural tarihinden sonraya, kaçı plansız
                int planned = 0, late = 0, unplanned = 0;
                for (CertificateDto c : list) {
                    if (c == null || !PqcReadiness.CRITICAL.equals(c.getPqcLevel())) continue;
                    String[] p = c.getDomain() == null ? null : plans.get(c.getDomain());
                    if (p == null || p[0] == null) { unplanned++; continue; }
                    planned++;
                    if (planAfterDeadline(PqcReadiness.CRITICAL, p[0])) late++;
                }
                Map<String, Object> cp = new LinkedHashMap<>();
                cp.put("planned", planned);
                cp.put("after_deadline", late);
                cp.put("unplanned", unplanned);
                out.put("critical_plans", cp);
            }
        }
        return out;
    }

    /** Eylem listesi satırı ({@code top} ve {@code top_by_priority} aynı biçim). {@code plans} null = plan alanları yok. */
    static Map<String, Object> topRow(CertificateDto c, PqcPriority.Result pr, Map<String, String[]> plans) {
        return topRow(c, pr, plans, null, null);
    }

    /** Paket K-C: tuzak hükmü (null = geçmiş yok) ve bugünün İstanbul günü ile. */
    static Map<String, Object> topRow(CertificateDto c, PqcPriority.Result pr, Map<String, String[]> plans,
                                      PqcRenewalTrap.Verdict trap, LocalDate today) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("domain", c.getDomain());
        m.put("port", c.getPort());
        m.put("level", c.getPqcLevel());
        m.put("reasons", c.getPqcReasons() == null ? List.of() : c.getPqcReasons());
        m.put("team_id", c.getTeamId());
        m.put("team_name", c.getTeamName());
        m.put("tier", c.getTier());
        m.put("issuer_cn", c.getIssuerCn());
        m.put("chrome_p256_ca_link", c.pqcCaLinkValue());
        m.put("tls13_supported", c.pqcTls13Value());
        m.put("pq_kex_group", c.pqcKexGroupValue());
        m.put("days_remaining", c.getDaysRemaining());
        m.put("not_after", c.getNotAfter());
        // Paket H (2026-12-24): yüklenen (elle) sertifika — "nasıl düzeltilir" yapılandırma sekmesi göstermez
        m.put("uploaded", uploaded(c));
        // Paket G3: veri hassasiyeti (null = belirtilmemiş), öncelik puanı / bandı ve HNDL durumu (null = bilinmiyor)
        m.put("data_sensitivity", c.getDataSensitivity());
        m.put("priority", pr == null ? null : pr.priority());
        m.put("priority_band", pr == null ? null : pr.band());
        m.put("hndl", pr == null ? Boolean.FALSE : pr.hndl());
        if (plans != null) {
            String[] p = c.getDomain() == null ? null : plans.get(c.getDomain());
            if (p != null && p[0] != null) {
                m.put("renewal_planned_at", p[0]);
                if (p[1] != null) m.put("renewal_planned_note", p[1]);
                m.put("plan_after_deadline", planAfterDeadline(c.getPqcLevel(), p[0]));
            }
        }
        // Paket K-C (yalnız kanıt varken yazılır — eski satır biçimi aynen kalır)
        if (trap != null && trap.trap()) {
            m.put("renewal_trap", true);
            if (trap.renewedAt() != null) m.put("renewed_at", ISO.format(trap.renewedAt()));
        }
        if (today != null && PqcRenewalTrap.candidate(c)) {
            m.put("issuer_guidance", PqcIssuerGuidance.api(PqcIssuerGuidance.of(issuingCaName(c)), today));
        }
        if (PqcRenewalInsights.pinnedAffected(c)) m.put("ssl_pinned_affected", true);
        return m;
    }

    /** Kabul edilmiş riskin uygulandığı seviye: READY dışı her seviye (hazır olan kaydın istisnası artık gerekmez). */
    static boolean acceptedLevel(String level) {
        return !PqcReadiness.READY.equals(level);
    }

    /** Süresi dolmuş istisnası olan satıra {@code exception} bilgisi (kişi adı, bitiş günü) eklenir. */
    static Map<String, Object> withException(Map<String, Object> row, PqcExceptionService.Info exc) {
        if (exc == null || !exc.expired()) return row;
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("expired", true);
        e.put("end_date", exc.endDate());
        e.put("owner_name", exc.ownerName());
        row.put("exception", e);
        return row;
    }

    /** Kabul edilmiş risk bloğu: seviye dağılımı (ölçülen seviyeyle), bitişi en yakından ilk {@link #LIST_LIMIT} kayıt. */
    static Map<String, Object> acceptedSummary(Map<String, Integer> byLevel, List<Object[]> rows, int expired,
                                               int noLongerNeeded, LocalDate today) {
        rows.sort(Comparator
                .comparing((Object[] r) -> ((PqcExceptionService.Info) r[1]).endDate() == null ? ""
                        : ((PqcExceptionService.Info) r[1]).endDate())
                .thenComparing(r -> ((CertificateDto) r[0]).getDomain() == null ? "" : ((CertificateDto) r[0]).getDomain()));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object[] r : rows) {
            if (items.size() >= LIST_LIMIT) break;
            CertificateDto c = (CertificateDto) r[0];
            PqcExceptionService.Info e = (PqcExceptionService.Info) r[1];
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("inventory_id", e.inventoryId());
            m.put("domain", c.getDomain());
            m.put("port", c.getPort());
            m.put("level", c.getPqcLevel());
            m.put("team_id", c.getTeamId());
            m.put("team_name", c.getTeamName());
            m.put("end_date", e.endDate());
            Long days = null;
            try {
                if (e.endDate() != null) days = ChronoUnit.DAYS.between(today, LocalDate.parse(e.endDate()));
            } catch (java.time.format.DateTimeParseException ignored) {
                // okunamayan gün → bilinmiyor
            }
            m.put("days_left", days);
            m.put("owner_name", e.ownerName());
            m.put("owner_active", e.ownerActive());
            // K-D inceleme: sorumlu atanmamış (takım taşımasında temizlendi) — arayüz "okunamayan kişi" demesin
            m.put("owner_assigned", e.ownerActive() != null);
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("by_level", byLevel);
        out.put("expired", expired);
        out.put("no_longer_needed", noLongerNeeded);
        out.put("items", items);
        out.put("items_total", rows.size());
        return out;
    }

    /** Yüklenen (elle) sertifika mı: ölçüm yolu {@code upload} ya da envanter kaynağı {@code MANUAL}. */
    static boolean uploaded(CertificateDto c) {
        return c != null && (com.sitemonitor.service.CertificateHealthRules.VIA_UPLOAD.equals(c.getVia())
                || "MANUAL".equals(c.getCertSource()));
    }

    private static int priorityOf(PqcPriority.Result r) {
        return r == null || r.priority() == null ? -1 : r.priority();
    }

    /**
     * Kritik sertifikanın yenileme planı kural gününe (15 Mart 2027, İstanbul) YA DA SONRASINA mı düşüyor. Kural o günün
     * başında (00:00) yürürlüğe girdiği için o güne planlanan yenileme de geç kalır. Yalnız CRITICAL için true olabilir;
     * okunamayan tarih false (uyarı yalnız kanıtla verilir).
     */
    public static boolean planAfterDeadline(String level, String plannedAt) {
        if (!PqcReadiness.CRITICAL.equals(level) || plannedAt == null || plannedAt.length() < 10) return false;
        try {
            return !LocalDate.parse(plannedAt.substring(0, 10)).isBefore(DEADLINE);
        } catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static void putScore(Map<String, Object> row) {
        PqcTeamScore.Score s = PqcTeamScore.of((Map<String, Integer>) row.get("levels"));
        row.put("score", s.score());
        row.put("score_decided", s.decided());
        row.put("score_unknown", s.unknown());
    }

    /** Özel PKI satırı mı: zincir hükmü PRIVATE ya da (liste satırında hüküm yoksa) neden listesinde {@code PRIVATE_PKI}. */
    static boolean isPrivatePki(CertificateDto c) {
        if (ChromeP256CaRule.PRIVATE.equals(c.pqcChainValue())) return true;
        List<String> rs = c.getPqcReasons();
        return rs != null && rs.contains(PqcReadiness.R_PRIVATE_PKI);
    }

    /** Veren CA adı: CN, yoksa DN içindeki CN, yoksa ham veren; hiçbiri yoksa null (bilinmeyen CA grubu). */
    static String issuingCaName(CertificateDto c) {
        if (c.getIssuerCn() != null && !c.getIssuerCn().isBlank()) return c.getIssuerCn().trim();
        String dn = c.getIssuerDn();
        if (dn != null && !dn.isBlank()) {
            // Doğrusal tarama: "CN=" ile başlayan ilk RDN (RFC 2253 kaçışlı ayırıcı atlanır)
            int n = Math.min(dn.length(), 2048);
            int start = 0;
            boolean esc = false;
            for (int i = 0; i <= n; i++) {
                char ch = i < n ? dn.charAt(i) : ',';
                if (esc) { esc = false; continue; }
                if (ch == '\\') { esc = true; continue; }
                if (ch == ',' || ch == '+') {
                    String rdn = dn.substring(start, i).trim();
                    if (rdn.regionMatches(true, 0, "CN=", 0, 3) && rdn.length() > 3) return rdn.substring(3).trim();
                    start = i + 1;
                }
            }
            return dn.trim();
        }
        return c.getIssuer() != null && !c.getIssuer().isBlank() ? c.getIssuer().trim() : null;
    }

    @SuppressWarnings("unchecked")
    private static void notePrivate(Map<String, Map<String, Object>> groups, CertificateDto c) {
        String name = issuingCaName(c);
        String key = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        Map<String, Object> g = groups.computeIfAbsent(key, k -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("issuer", name);
            m.put("issuer_dn", c.getIssuerDn() == null || c.getIssuerDn().isBlank() ? null : c.getIssuerDn().trim());
            m.put("count", 0);
            m.put("domains", new ArrayList<String>());
            m.put("teams", new java.util.LinkedHashSet<String>());
            m.put("teamless", 0);
            m.put("pq_signed", 0);
            return m;
        });
        g.put("count", (Integer) g.get("count") + 1);
        if (PqSignatureAlgs.family(c.getSignatureAlgorithm()) != null) g.put("pq_signed", (Integer) g.get("pq_signed") + 1);
        List<String> ds = (List<String>) g.get("domains");
        if (ds.size() < PRIVATE_SAMPLE_LIMIT && c.getDomain() != null) ds.add(c.getDomain());
        java.util.Set<String> ts = (java.util.Set<String>) g.get("teams");
        if (c.getTeamId() == null) g.put("teamless", (Integer) g.get("teamless") + 1);
        else ts.add(c.getTeamName() != null && !c.getTeamName().isBlank() ? c.getTeamName() : ("#" + c.getTeamId()));
    }

    /**
     * Derin ölçüm dağılımı (2026-12-25, paket K-A). Sayılanlar ağ satırlarıdır: {@code measured} = taze (≤
     * {@value PqDeepFacts#DEEP_MAX_AGE_DAYS} gün) ve okunabilir grup matrisi olanlar, {@code stale} = eski ölçüm (hükme
     * girmez), {@code not_measured} = hiç ölçülmemiş ya da okunamayan. {@code groups} her grup için evet / hayır /
     * bilinmiyor sayısı (yalnız taze ölçümler), {@code draft} taslak grubu kabul edenler, {@code draft_only} yalnız taslak
     * konuşanlar, {@code hrr} HelloRetryRequest isteyenler. {@code nodes}: en az iki düğümü ölçülmüş satırlar; hepsi hazır /
     * en az biri riskli / en az biri ölçülemedi (bilinmiyor asla "hazır" sayılmaz).
     */
    static final class DeepTally {
        int measured, stale, notMeasured, draft, draftOnly, hrr, noTls13;
        int nodesMeasured, nodesAllReady, nodesSomeRisk, nodesSomeUnknown, nodesProxy;
        final Map<String, Map<String, Integer>> groups = new LinkedHashMap<>();

        DeepTally() {
            for (String g : PqGroupMatrix.GROUPS) {
                Map<String, Integer> m = new LinkedHashMap<>();
                m.put(PqGroupMatrix.YES, 0); m.put(PqGroupMatrix.NO, 0); m.put(PqGroupMatrix.UNKNOWN, 0);
                groups.put(g, m);
            }
        }

        void add(CertificateDto.PqDeepRaw raw, Instant now) {
            PqGroupMatrix.Result g = raw == null ? null : PqGroupMatrix.Result.parse(raw.groupsJson());
            PqDeepFacts.Nodes n = raw == null ? null : PqDeepFacts.Nodes.parse(raw.nodesJson());
            if (g == null && n == null) { notMeasured++; return; }
            if (!PqDeepFacts.fresh(raw.measuredAt(), now)) { stale++; return; }
            if (g == null) notMeasured++;
            else {
                measured++;
                if (PqGroupMatrix.ST_NO_TLS13.equals(g.status())) noTls13++;
                for (Map.Entry<String, String> e : g.groups().entrySet()) {
                    Map<String, Integer> m = groups.get(e.getKey());
                    if (m != null) m.merge(e.getValue(), 1, Integer::sum);
                }
                if (PqGroupMatrix.YES.equals(g.draft())) draft++;
                if (g.draftOnly()) draftOnly++;
                if (Boolean.TRUE.equals(g.hrr())) hrr++;
            }
            if (n == null) return;
            if (PqDeepFacts.N_PROXY.equals(n.status())) { nodesProxy++; return; }
            if (!n.counts()) return;
            nodesMeasured++;
            int measuredNodes = n.nodes().size();
            long unknown = n.count(PqcReadiness.UNKNOWN) + Math.max(0, n.total() - measuredNodes);
            long bad = n.count(PqcReadiness.RISK);
            if (bad > 0) nodesSomeRisk++;
            else if (unknown > 0) nodesSomeUnknown++;
            else nodesAllReady++;
        }

        Map<String, Object> summary() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("measured", measured);
            out.put("stale", stale);
            out.put("not_measured", notMeasured);
            out.put("no_tls13", noTls13);
            out.put("groups", groups);
            out.put("draft", draft);
            out.put("draft_only", draftOnly);
            out.put("hrr", hrr);
            Map<String, Object> nodes = new LinkedHashMap<>();
            nodes.put("measured", nodesMeasured);
            nodes.put("all_ready", nodesAllReady);
            nodes.put("some_risk", nodesSomeRisk);
            nodes.put("some_unknown", nodesSomeUnknown);
            nodes.put("proxy", nodesProxy);
            out.put("nodes", nodes);
            return out;
        }
    }

    /** Büyük ClientHello sondasında yolun hibrit selamı düşürdüğü kayıtlar: en çok bu kadarı listelenir (paket G2). */
    public static final int HELLO_FAILED_LIMIT = 20;

    /**
     * Büyük ClientHello uyumu özeti (paket G2, eski istemci kataloğu): ağdan ölçülen satırlar {@code ok | failed | unknown
     * | not_asked} (sonda henüz sorulmamış / eski satır), düşüren yolların ilk {@value #HELLO_FAILED_LIMIT} kaydı alan adı
     * sırasıyla + kalan sayı.
     */
    static Map<String, Object> helloSummary(Map<String, Integer> counts, List<CertificateDto> failed) {
        List<CertificateDto> sorted = new ArrayList<>(failed);
        sorted.sort(Comparator.comparing(c -> c.getDomain() == null ? "" : c.getDomain()));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (CertificateDto c : sorted) {
            if (rows.size() >= HELLO_FAILED_LIMIT) break;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("domain", c.getDomain());
            m.put("port", c.getPort());
            m.put("team_name", c.getTeamName());
            m.put("level", c.getPqcLevel());
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>(counts);
        out.put("failed_domains", rows);
        out.put("failed_more", Math.max(0, sorted.size() - rows.size()));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> privateSummary(Map<String, Map<String, Object>> groups, int total) {
        List<Map<String, Object>> all = new ArrayList<>(groups.values());
        all.sort(Comparator.comparingInt((Map<String, Object> m) -> -((Integer) m.get("count")))
                .thenComparing(m -> m.get("issuer") == null ? 1 : 0)
                .thenComparing(m -> m.get("issuer") == null ? "" : String.valueOf(m.get("issuer"))));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> g : all) {
            if (out.size() >= PRIVATE_GROUP_LIMIT) break;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("issuer", g.get("issuer"));
            m.put("issuer_dn", g.get("issuer_dn"));
            int count = (Integer) g.get("count");
            m.put("count", count);
            List<String> ds = (List<String>) g.get("domains");
            m.put("domains", List.copyOf(ds));
            m.put("domains_more", Math.max(0, count - ds.size()));
            List<String> teams = new ArrayList<>((java.util.Set<String>) g.get("teams"));
            teams.sort(String.CASE_INSENSITIVE_ORDER);
            m.put("teams", teams.size() > PRIVATE_SAMPLE_LIMIT ? List.copyOf(teams.subList(0, PRIVATE_SAMPLE_LIMIT)) : teams);
            m.put("teams_total", teams.size());
            m.put("teamless", g.get("teamless"));
            m.put("pq_signed", g.get("pq_signed"));
            out.add(m);
        }
        int pqSigned = 0;
        for (Map<String, Object> g : all) pqSigned += (Integer) g.get("pq_signed");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("total", total);
        r.put("pq_signed", pqSigned);
        r.put("groups", out);
        r.put("groups_total", all.size());
        r.put("truncated", all.size() > out.size());
        return r;
    }

    /** Bitiş anı: bölgeli ISO ({@code …Z}) ya da bölgesiz (UTC sayılır); okunamazsa null (bilinmiyor). */
    static Instant parseInstant(String v) {
        if (v == null || v.isBlank() || v.length() > 40) return null;
        String t = v.trim();
        try { return Instant.parse(t); } catch (java.time.format.DateTimeParseException ignored) { /* bölgesiz dene */ }
        try { return java.time.OffsetDateTime.parse(t).toInstant(); } catch (java.time.format.DateTimeParseException ignored) { /* bölgesiz dene */ }
        try { return java.time.LocalDateTime.parse(t).toInstant(ZoneOffset.UTC); } catch (java.time.format.DateTimeParseException ignored) { /* gün dene */ }
        try { return LocalDate.parse(t).atStartOfDay(ZoneOffset.UTC).toInstant(); } catch (java.time.format.DateTimeParseException e) { return null; }
    }

    private static Map<String, Integer> zeroMap(List<String> keys) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (String k : keys) m.put(k, 0);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static void bump(Map<String, Object> row, String level) {
        row.put("total", (Integer) row.get("total") + 1);
        ((Map<String, Integer>) row.get("levels")).merge(level, 1, Integer::sum);
    }

    @SuppressWarnings("unchecked")
    private static int lv(Map<String, Object> row, String level) {
        Integer n = ((Map<String, Integer>) row.get("levels")).get(level);
        return n == null ? 0 : n;
    }

    private static List<Map<String, Object>> ranked(Map<String, Integer> counts, String nameKey) {
        List<Map.Entry<String, Integer>> es = new ArrayList<>(counts.entrySet());
        es.sort(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : es) {
            if (out.size() >= LIST_LIMIT) break;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put(nameKey, e.getKey());
            m.put("count", e.getValue());
            out.add(m);
        }
        return out;
    }
}
