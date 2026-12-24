package com.sitemonitor.service;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.model.AlertThreshold;
import com.sitemonitor.model.CertificateInventory;
import com.sitemonitor.repository.AlertThresholdRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Predicate;

/**
 * Vade Takvimi (Expiry Forecast) tek yanıt servisi (2026-09-12, takvim zenginleştirme #3/#5/#10/#14).
 *
 * <p>Sayfa eskiden üç uçtan (certificates / stats / stats-teams) tam nesneler çekip her şeyi istemcide
 * türetiyordu. Bu servis sayfanın gerçekten kullandığı alanları tek gövdede verir:
 * <ul>
 *   <li>{@code certs} — kırpılmış sertifika satırları (+ takım/tier/parmak izi/planlanan yenileme)</li>
 *   <li>{@code thresholds} — etkin alarm eşiği (uyarı/yüksek/kritik gün) → sayfa alarmla AYNI kovaları kullanır</li>
 *   <li>{@code lead_days} — yenileme öncesi süre: tier başına ayar, boşsa genel varsayılan</li>
 *   <li>{@code renewals} — son N günde tespit edilen yenilemeler (parmak izi değişimi) ve "zamanında mı"
 *       (yenileme, önceki bitiş − lead'den önce olduysa) — aylık kırılım</li>
 * </ul>
 * Takım kapsamı çağıranda: {@code canView} yüklemi satırları süzer (SessionScope.canView).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RenewalForecastService {

    public static final String KEY_LEAD_DEFAULT = "site.monitor.renewal.lead-days";
    public static final String KEY_LEAD_T1 = "site.monitor.renewal.lead-days-t1";
    public static final String KEY_LEAD_T2 = "site.monitor.renewal.lead-days-t2";
    public static final String KEY_LEAD_T3 = "site.monitor.renewal.lead-days-t3";
    public static final String KEY_LEAD_T4 = "site.monitor.renewal.lead-days-t4";
    /** Yenileme geçmişi penceresi (gün) — parmak izi değişimleri bu kadar geriye bakılarak bulunur. */
    public static final int RENEWAL_WINDOW_DAYS = 90;
    /** Ortak parmak izi gruplarının geriye bakış penceresi (gün): yenileme penceresi + 400 (önceki sertifika da görünsün). */
    public static final int GROUP_WINDOW_DAYS = RENEWAL_WINDOW_DAYS + 400;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final CertificateService certificateService;
    private final CertificateInventoryRepository inventoryRepo;
    private final AlertThresholdRepository thresholdRepo;
    private final AppSettingsService appSettings;
    private final JdbcTemplate jdbc;
    /** Alan adı bitişleri (2026-09-22, madde F) — isteğe bağlı: bean yoksa bölüm boş liste (eski test kurulumları kırılmaz). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DomainMonitorRepository domainMonitorRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.DomainCheckRepository domainCheckRepo;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.sitemonitor.repository.TeamRepository teamRepo;

    /**
     * Yenileme geçmişinin ham grupları (alan × parmak izi) için bellek ömrü (ms) — performans 2026-11-06 (PF1 #4). Sorgu
     * {@code certificate_checks}'i 490 günlük pencerede (pratikte tablonun tamamı) topluyor (yerel ≈ 330 ms sıralı tarama),
     * Vade Takvimi her açılışta çağırıyordu. Gruplar KURUM GENELİ saklanır (kullanıcıya göre değil), istenen alanlar her
     * çağrıda bellekte seçilir. Sertifika önbellekleri boşaltılınca (tarama sonu / envanter yazımı — {@code CachesEvictedEvent},
     * öteki pod'un yayını da) bellek düşer; olay gelmezse (ör. bayat tarama boşaltmaz) en çok bu süre bayat kalır. 0 → kapalı
     * (elle kurulan birim testleri).
     */
    @org.springframework.beans.factory.annotation.Value("${site.monitor.forecast.renewals-cache-ms:900000}")
    long renewalsCacheMs;

    /** Bellekteki gruplar: okunduğu an (ms) + alan → [fingerprint, first_seen, not_after] (first_seen'e göre SIRALI, değişmez). */
    private record RenewalGroups(long atMs, Map<String, List<Object[]>> byDomain) {}
    private volatile RenewalGroups renewalGroupsCache;
    /** Boşaltma sayacı — okuma sürerken gelen boşaltmadan SONRA eski sonucun yazılmasını önler. */
    private final java.util.concurrent.atomic.AtomicLong renewalGeneration = new java.util.concurrent.atomic.AtomicLong();

    /** Grup sorgusunun sorgu zaman aşımı (sn) — kilit / yavaş disk okuma isteği sınırsız tutmasın (2026-12-24, K-C). */
    static final int GROUPS_QUERY_TIMEOUT_SECONDS = 15;
    /** Süren okumaya katılan çağrının en çok bekleyeceği süre (ms); dolunca "okunamadı" (sınırsız bekleme yok). */
    static final long GROUPS_JOIN_WAIT_MS = 5_000L;
    /** Başarısız okumanın hatırlandığı süre (ms): bu sürede yeni çağrı sorgu açmadan "okunamadı" alır. */
    static final long GROUPS_FAILURE_MEMO_MS = 10_000L;

    /**
     * Tek uçuş (2026-12-24, K-C): aynı anda gelen çağrılar TEK sorguyu paylaşır; ilk çağıran kendi iş parçacığında okur,
     * ötekiler {@link #GROUPS_JOIN_WAIT_MS} kadar bekler. Boşaltma olayı süren okumayı bu alandan ayırır (yeni çağrılar
     * taze sorgu açar; süren okumanın sonucu bekleyenlerine döner ama saklanmaz).
     */
    private final Object groupsLock = new Object();
    private java.util.concurrent.CompletableFuture<Map<String, List<Object[]>>> groupsInFlight;   // groupsLock altında
    private volatile long groupsFailedAtMs;
    private volatile String groupsFailure;
    private volatile JdbcTemplate timedJdbc;
    /** Test kancası: bellek / hata hatırlama saati. */
    java.util.function.LongSupplier groupsClock = System::currentTimeMillis;

    /** Sertifika önbellekleri boşaltıldı (bu pod ya da öteki pod'un yayını) → yenileme grupları yeniden okunur. */
    @org.springframework.context.event.EventListener
    public void onCertificateCachesEvicted(CertificateService.CachesEvictedEvent event) {
        renewalGeneration.incrementAndGet();
        renewalGroupsCache = null;
        synchronized (groupsLock) {
            groupsInFlight = null;   // süren okuma bekleyenlerine döner, yeni çağrı taze okur
        }
    }

    /** Sorgu zaman aşımlı şablon (paylaşılan şablon değişmez); veri kaynağı yoksa (birim testi) aynı şablon. */
    private JdbcTemplate timedJdbc() {
        JdbcTemplate t = timedJdbc;
        if (t == null) {
            t = com.sitemonitor.service.evalstate.EvalStateSql.withQueryTimeout(jdbc, GROUPS_QUERY_TIMEOUT_SECONDS);
            timedJdbc = t;
        }
        return t;
    }

    /** Tier → lead gün. Ayar boş/0 ise genel varsayılana (o da boşsa 14) düşer. */
    public Map<String, Integer> leadDays() {
        return leadDaysFrom(appSettings);
    }

    /**
     * Tier → lead gün, verilen ayar okuyucusundan (2026-12-03, S1 madde 10: Yenileme Önerileri aynı hazırlık süresini okur).
     * Okuyucu yoksa (elle kurulan testler) varsayılan 14, tier'lar genel varsayılan.
     */
    public static Map<String, Integer> leadDaysFrom(AppSettingsService settings) {
        int def = settings == null ? 14 : Math.max(0, settings.getInt(KEY_LEAD_DEFAULT, 14));
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("default", def);
        m.put("t1", tierLead(settings, KEY_LEAD_T1, def));
        m.put("t2", tierLead(settings, KEY_LEAD_T2, def));
        m.put("t3", tierLead(settings, KEY_LEAD_T3, def));
        m.put("t4", tierLead(settings, KEY_LEAD_T4, def));
        return m;
    }
    private static int tierLead(AppSettingsService settings, String key, int def) {
        if (settings == null) return def;
        int v = settings.getInt(key, 0);
        return v > 0 ? v : def;
    }
    public int leadFor(Integer tier, Map<String, Integer> lead) {
        return leadForTier(tier, lead);
    }
    public static int leadForTier(Integer tier, Map<String, Integer> lead) {
        if (tier == null) return lead.get("default");
        return lead.getOrDefault("t" + tier, lead.get("default"));
    }

    /** Etkin VARSAYILAN alarm eşiği; kayıt yoksa 30/15/7. Tier satırları {@link #thresholdsByTier()}. */
    public Map<String, Integer> thresholds() {
        Map<String, Integer> t = new LinkedHashMap<>();
        // Tier satırları (tier != null) varsayılan sayılmaz (2026-09-20).
        AlertThreshold a = thresholdRepo.findAll().stream()
                .filter(x -> !Boolean.FALSE.equals(x.getActive()) && x.getTier() == null).findFirst().orElse(null);
        t.put("warning", a != null && a.getWarningDays() != null ? a.getWarningDays() : 30);
        t.put("high", a != null && a.getHighDays() != null ? a.getHighDays() : 15);
        t.put("critical", a != null && a.getCriticalDays() != null ? a.getCriticalDays() : 7);
        return t;
    }

    /** Tier → {warning, high, critical}; yalnız KENDİ satırı olan tier'lar (2026-09-20). */
    public Map<String, Map<String, Integer>> thresholdsByTier() {
        Map<String, Map<String, Integer>> out = new LinkedHashMap<>();
        for (AlertThreshold a : thresholdRepo.findAll()) {
            if (a.getTier() == null || Boolean.FALSE.equals(a.getActive())) continue;
            Map<String, Integer> t = new LinkedHashMap<>();
            t.put("warning", a.getWarningDays() != null ? a.getWarningDays() : 30);
            t.put("high", a.getHighDays() != null ? a.getHighDays() : 15);
            t.put("critical", a.getCriticalDays() != null ? a.getCriticalDays() : 7);
            out.putIfAbsent("t" + a.getTier(), t);
        }
        return out;
    }

    /**
     * @param viewTeamIds görünür takımlar (null = hepsi)
     * @param canView     satır bazlı kapsam yüklemi (takımsız kayıtlar: global görüntüleyici görür)
     */
    public Map<String, Object> build(Collection<Long> viewTeamIds, Predicate<Long> canView) {
        Map<String, Integer> lead = leadDays();
        Map<String, Integer> th = thresholds();
        List<CertificateDto> latest = certificateService.getAllLatestForTeams(viewTeamIds);
        Map<String, CertificateInventory> inv = new HashMap<>();
        for (CertificateInventory i : inventoryRepo.findByDeletedAtIsNullOrderByDomainAsc()) inv.put(i.getDomain(), i);

        List<Map<String, Object>> certs = new ArrayList<>();
        String dataAsOf = null;
        for (CertificateDto d : latest) {
            if (d.getDomain() == null) continue;
            CertificateInventory i = inv.get(d.getDomain());
            Long teamId = d.getTeamId() != null ? d.getTeamId() : (i != null ? i.getTeamId() : null);
            if (!canView.test(teamId)) continue;
            Integer tier = d.getTier() != null ? d.getTier() : (i != null ? i.getTier() : null);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("domain", d.getDomain());
            m.put("not_after", d.getNotAfter());
            m.put("days_remaining", d.getDaysRemaining());
            m.put("status", d.getStatus());
            m.put("error", d.getError());
            m.put("checked_at", d.getCheckedAt());
            m.put("team_id", teamId);
            m.put("team_name", d.getTeamName());
            m.put("ug_team_id", i != null ? i.getUgTeamId() : null);
            m.put("tier", tier);
            m.put("group_name", i != null ? i.getGroupName() : null);
            m.put("issuer_cn", d.getIssuerCn());
            m.put("fingerprint", d.getFingerprint());
            m.put("serial_number", d.getSerialNumber());
            m.put("lead_days", leadFor(tier, lead));
            m.put("renew_by", renewBy(d.getNotAfter(), leadFor(tier, lead)));
            m.put("renewal_planned_at", i != null ? i.getRenewalPlannedAt() : null);
            m.put("renewal_planned_by", i != null ? i.getRenewalPlannedByName() : null);
            m.put("renewal_planned_note", i != null ? i.getRenewalPlannedNote() : null);
            // Plan durumu (H paketi 2026-11-26, sertifika B5): TEK kural CertRenewalPlanService.isDone — plan tabanından farklı ve
            // daha uzun geçerli sertifika görüldüyse done (erken yenileme dahil); tabansız eski planda verilme günü ≥ plan günü.
            String planned = i != null ? i.getRenewalPlannedAt() : null;
            boolean done = planned != null && CertRenewalPlanService.isDone(planned, i.getRenewalPlannedRecordedAt(),
                    i.getRenewalPlannedFingerprint(), i.getRenewalPlannedNotAfter(), d.getFingerprint(), d.getNotBefore(),
                    d.getNotAfter());
            m.put("renewal_plan_state", planned == null ? "none" : (done ? "done" : "planned"));
            certs.add(m);
            if (d.getCheckedAt() != null && (dataAsOf == null || d.getCheckedAt().compareTo(dataAsOf) > 0)) dataAsOf = d.getCheckedAt();
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("certs", certs);
        out.put("thresholds", th);
        out.put("lead_days", lead);
        out.put("data_as_of", dataAsOf);
        out.put("generated_at", ISO.format(Instant.now()));
        out.put("renewals", renewals(certs.stream().map(c -> (String) c.get("domain")).toList(), inv, lead));
        // alan adı (registrar) bitişleri — ayrı seri (2026-09-22, F). Okunamazsa (2026-12-25, P-B incelemesi) liste BOŞ kalır
        // (eski istemciler kırılmasın) ve ekleyici domains_error=true yazılır: "plan yok" ile "okunamadı" ayrılır.
        DomainSection ds = domainExpiries(canView);
        out.put("domains", ds.rows());
        if (ds.failed()) out.put("domains_error", true);
        return out;
    }

    /**
     * Takvim günü dilimi: zaman damgaları UTC saklanır, istemci ise yerel günü gösterir (23:59:59Z biten
     * sertifika ekranda ertesi gün). Çıplak 'YYYY-MM-DD' alanlar bu yüzden KURUM dilimine göre üretilir —
     * kullanıcılar Europe/Istanbul'dadır (ISSUE-007, 2026-09-12).
     *
     * <p>Sabit dilim, JVM varsayılanı DEĞİL (prod kapısı 2026-09-25, N4): konteyner JVM'i UTC koşuyor
     * (Dockerfile/helm'de TZ ya da -Duser.timezone yok), {@code systemDefault()} prod'da UTC günü veriyor ve
     * İstanbul'da her gece 00:00–03:00 arası renew_by / gecikme / ay kovası bir gün kayıyordu. Kardeş 15
     * servisle aynı sabit; kapı: {@code OrgCalendarDayGateTest}.
     */
    static final ZoneId ZONE = ZoneId.of("Europe/Istanbul");

    /** Bitiş − lead gün ('YYYY-MM-DD', {@link #ZONE} günü). */
    public static String renewBy(String notAfter, int leadDays) { return renewBy(notAfter, leadDays, ZONE); }

    static String renewBy(String notAfter, int leadDays, ZoneId zone) {
        Instant t = parseUtc(notAfter);
        return t == null ? null : t.minus(leadDays, ChronoUnit.DAYS).atZone(zone).toLocalDate().toString();
    }

    /** UTC zaman damgası → dilimdeki takvim günü ('YYYY-MM-DD'); parse edilemezse ilk 10 karakter. */
    static String localDay(String utcTs, ZoneId zone) {
        Instant t = parseUtc(utcTs);
        if (t != null) return t.atZone(zone).toLocalDate().toString();
        return utcTs == null ? null : utcTs.substring(0, Math.min(10, utcTs.length()));
    }

    /**
     * Alan adı kayıt (registrar) bitişleri — Vade Takvimi'nde sertifikaların YANINDA ayrı seri (2026-09-22, madde F).
     * Kaynak: aktif alan adı izlemeleri + her birinin son kontrolü. Sertifika modeline karıştırılmaz (parmak izi, issuer,
     * tier-lead sözleşmesi yok); arayüz ayrı panelde çizer. Görünürlük: izlemenin takımı canView'dan geçmeli.
     */
    record DomainSection(List<Map<String, Object>> rows, boolean failed) {}

    private DomainSection domainExpiries(Predicate<Long> canView) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (domainMonitorRepo == null || domainCheckRepo == null) return new DomainSection(out, false);
        try {
            Map<Long, com.sitemonitor.model.DomainCheck> latest = new HashMap<>();
            for (com.sitemonitor.model.DomainCheck c : domainCheckRepo.findLatestPerMonitor())
                if (c.getMonitorId() != null) latest.putIfAbsent(c.getMonitorId(), c);
            Map<Long, String> teamNames = new HashMap<>();
            if (teamRepo != null) for (com.sitemonitor.model.Team tm : teamRepo.findAll()) teamNames.put(tm.getId(), tm.getName());
            String today = java.time.LocalDate.now(ZONE).toString();
            for (com.sitemonitor.model.DomainMonitor m : domainMonitorRepo.findByActiveTrue()) {
                if (!canView.test(m.getTeamId())) continue;
                com.sitemonitor.model.DomainCheck c = latest.get(m.getId());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", m.getId());
                row.put("domain", m.getDomain());
                row.put("name", m.getName());
                row.put("team_id", m.getTeamId());
                row.put("team_name", m.getTeamId() != null ? teamNames.get(m.getTeamId()) : null);
                row.put("group_name", m.getGroupName());
                row.put("expiry_date", c != null ? c.getExpiryDate() : null);
                row.put("days_remaining", c != null ? c.getDaysRemaining() : null);
                row.put("status", c != null ? c.getStatus() : "UNKNOWN");
                row.put("registrar", c != null ? c.getRegistrar() : null);
                row.put("source", c != null ? c.getSource() : null);
                row.put("transfer_lock", c != null ? c.getTransferLock() : null);
                row.put("warning_days", m.getWarningDays());
                row.put("critical_days", m.getCriticalDays());
                row.put("renewal_planned_at", m.getRenewalPlannedAt());
                row.put("renewal_planned_by", m.getRenewalPlannedByName());
                row.put("renewal_overdue", m.getRenewalPlannedAt() != null && m.getRenewalPlannedAt().compareTo(today) < 0);
                out.add(row);
            }
            out.sort(java.util.Comparator.comparing((Map<String, Object> r) -> r.get("days_remaining") == null ? Integer.MAX_VALUE : (Integer) r.get("days_remaining")));
        } catch (Exception e) {
            log.warn("Vade takvimi alan adı bölümü üretilemedi: {}", e.getMessage());
            return new DomainSection(new ArrayList<>(), true);
        }
        return new DomainSection(out, false);
    }

    static Instant parseUtc(String ts) {   // paket içi: CertRenewalPlanService.isDone aynı ayrıştırıcıyı kullanır (H paketi)
        if (ts == null || ts.isBlank()) return null;
        try {
            String s = ts.trim();
            return s.matches("^\\d{4}-\\d{2}-\\d{2}$") ? Instant.parse(s + "T00:00:00Z")
                    : (s.endsWith("Z") || s.matches(".*[+-]\\d{2}:?\\d{2}$")) ? OffsetDateTime.parse(s).toInstant() : Instant.parse(s + "Z");
        } catch (Exception e) { return null; }
    }

    /**
     * Son {@value #RENEWAL_WINDOW_DAYS} günün yenilemeleri: certificate_checks'te domain×parmak izi grupları
     * (DB'de toplanır — ham satır taşınmaz), ardışık gruplar arasındaki geçiş = yenileme; "zamanında" =
     * geçiş anı, önceki sertifikanın bitişi − tier lead'inden önce.
     */
    public Map<String, Object> renewals(Collection<String> domains, Map<String, CertificateInventory> inv, Map<String, Integer> lead) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("window_days", RENEWAL_WINDOW_DAYS);
        List<Map<String, Object>> events = new ArrayList<>();
        int onTime = 0, late = 0;
        Map<String, int[]> months = new TreeMap<>();
        if (!domains.isEmpty()) {
            try {
                Set<String> wanted = new HashSet<>(domains);
                Map<String, List<Object[]>> allGroups = renewalGroups();
                String windowStart = ISO.format(Instant.now().minus(RENEWAL_WINDOW_DAYS, ChronoUnit.DAYS));
                for (Map.Entry<String, List<Object[]>> e : allGroups.entrySet()) {
                    if (!wanted.contains(e.getKey())) continue;
                    List<Object[]> groups = e.getValue();   // first_seen'e göre sıralı, PAYLAŞILAN — değiştirilmez
                    CertificateInventory i = inv.get(e.getKey());
                    int leadD = leadFor(i != null ? i.getTier() : null, lead);
                    for (int k = 1; k < groups.size(); k++) {
                        String renewedAt = String.valueOf(groups.get(k)[1]);
                        if (renewedAt.compareTo(windowStart) < 0) continue;
                        String prevNotAfter = groups.get(k - 1)[2] == null ? null : String.valueOf(groups.get(k - 1)[2]);
                        String renewByPrev = renewBy(prevNotAfter, leadD);
                        String renewedDay = localDay(renewedAt, ZONE);
                        boolean ok = renewByPrev == null || renewedDay.compareTo(renewByPrev) <= 0;
                        Map<String, Object> ev = new LinkedHashMap<>();
                        ev.put("domain", e.getKey()); ev.put("renewed_at", renewedAt); ev.put("prev_not_after", prevNotAfter);
                        ev.put("renew_by", renewByPrev); ev.put("on_time", ok); ev.put("tier", i != null ? i.getTier() : null);
                        events.add(ev);
                        if (ok) onTime++; else late++;
                        String month = renewedDay.substring(0, 7);
                        months.computeIfAbsent(month, x -> new int[2])[ok ? 0 : 1]++;
                    }
                }
                events.sort((a, b) -> String.valueOf(b.get("renewed_at")).compareTo(String.valueOf(a.get("renewed_at"))));
            } catch (Exception ex) {
                log.debug("Yenileme geçmişi okunamadı: {}", ex.toString());
            }
        }
        out.put("on_time", onTime); out.put("late", late);
        out.put("events", events.size() > 50 ? events.subList(0, 50) : events);
        List<Map<String, Object>> ms = new ArrayList<>();
        for (Map.Entry<String, int[]> e : months.entrySet()) ms.add(Map.of("month", e.getKey(), "on_time", e.getValue()[0], "late", e.getValue()[1]));
        out.put("months", ms);
        return out;
    }

    /**
     * Kurum geneli (alan × parmak izi) grupları — bellekte {@link #renewalsCacheMs} kadar (ya da boşaltmaya dek). Her alanın
     * listesi {@code first_seen}'e göre sıralı ve DEĞİŞTİRİLEMEZ (çağrılar paylaşır). Okuma hatası belleğe yazılmaz.
     */
    /**
     * Ortak (kurum geneli) grupların salt okunur görünümü (2026-11-13, İstatistikler "zamanında yenileme oranı"): aynı
     * bellek, ek sorgu yok. Her öğe {@code [fingerprint, first_seen, not_after]}, alan başına {@code first_seen} sıralı;
     * pencere {@value #RENEWAL_WINDOW_DAYS} + 400 gün (12 ay + önceki sertifikayı görecek kadar). Okuma hatası fırlar.
     */
    public Map<String, List<Object[]>> sharedRenewalGroups() {
        return renewalGroups();
    }

    private boolean groupsFresh(RenewalGroups cached, long now) {
        return renewalsCacheMs > 0 && cached != null && now >= cached.atMs() && now - cached.atMs() < renewalsCacheMs;
    }

    private Map<String, List<Object[]>> renewalGroups() {
        long now = groupsClock.getAsLong();
        RenewalGroups cached = renewalGroupsCache;
        if (groupsFresh(cached, now)) return cached.byDomain();
        long failedAt = groupsFailedAtMs;
        if (failedAt > 0 && now >= failedAt && now - failedAt < GROUPS_FAILURE_MEMO_MS) {
            throw new org.springframework.dao.DataAccessResourceFailureException(
                    "Yenileme grupları kısa süre önce okunamadı (" + groupsFailure + ")");
        }
        java.util.concurrent.CompletableFuture<Map<String, List<Object[]>>> flight;
        boolean owner = false;
        synchronized (groupsLock) {
            cached = renewalGroupsCache;   // çift kontrol: kilit beklerken başkası yazmış olabilir
            if (groupsFresh(cached, groupsClock.getAsLong())) return cached.byDomain();
            if (groupsInFlight == null) {
                groupsInFlight = new java.util.concurrent.CompletableFuture<>();
                owner = true;
            }
            flight = groupsInFlight;
        }
        if (owner) {
            long generation = renewalGeneration.get();
            try {
                Map<String, List<Object[]>> result = loadRenewalGroups();
                if (renewalsCacheMs > 0 && renewalGeneration.get() == generation) {
                    renewalGroupsCache = new RenewalGroups(now, result);
                }
                groupsFailedAtMs = 0L;
                flight.complete(result);
                return result;
            } catch (RuntimeException | Error e) {
                groupsFailure = e.getClass().getSimpleName();
                groupsFailedAtMs = Math.max(1L, groupsClock.getAsLong());
                flight.completeExceptionally(e);
                throw e;
            } finally {
                synchronized (groupsLock) {
                    if (groupsInFlight == flight) groupsInFlight = null;
                }
            }
        }
        try {
            return flight.get(GROUPS_JOIN_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new org.springframework.dao.DataAccessResourceFailureException(
                    "Yenileme grupları hâlâ okunuyor (" + GROUPS_JOIN_WAIT_MS + " ms beklendi)");
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof RuntimeException re) throw re;
            throw new org.springframework.dao.DataAccessResourceFailureException(
                    "Yenileme grupları okunamadı (" + (c == null ? "?" : c.getClass().getSimpleName()) + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new org.springframework.dao.DataAccessResourceFailureException("Yenileme grupları beklenirken kesildi");
        }
    }

    private Map<String, List<Object[]>> loadRenewalGroups() {
        String since = ISO.format(Instant.now().minus(GROUP_WINDOW_DAYS, ChronoUnit.DAYS));   // önceki sertifika da görünsün
        Map<String, List<Object[]>> byDomain = new HashMap<>();
        timedJdbc().query("SELECT domain, fingerprint, MIN(checked_at) AS first_seen, MAX(not_after) AS not_after "
                + "FROM certificate_checks WHERE checked_at >= ? AND fingerprint IS NOT NULL AND fingerprint <> '' "
                + "GROUP BY domain, fingerprint", rs -> {
            String dom = rs.getString("domain");
            if (dom == null) return;
            byDomain.computeIfAbsent(dom, k -> new ArrayList<>()).add(new Object[]{rs.getString("fingerprint"), rs.getString("first_seen"), rs.getString("not_after")});
        }, since);
        Map<String, List<Object[]>> sorted = new HashMap<>();
        for (Map.Entry<String, List<Object[]>> e : byDomain.entrySet()) {
            List<Object[]> groups = e.getValue();
            groups.sort(Comparator.comparing(g -> String.valueOf(g[1])));
            sorted.put(e.getKey(), java.util.Collections.unmodifiableList(groups));
        }
        return java.util.Collections.unmodifiableMap(sorted);
    }

    /**
     * TEK alanın grupları (2026-12-24, K-C — sertifika penceresi): kurum belleği tazeyse ondan (sorgu yok), değilse yalnız o
     * alanın dar sorgusu ({@code domain = ?}, zaman aşımlı) — pencere her açılışta kurum geneli sorguyu tetiklemez. Liste
     * {@code first_seen} sıralı; alan görülmediyse boş. Okuma hatası fırlar.
     */
    public List<Object[]> renewalGroupsForDomain(String domain) {
        if (domain == null || domain.isBlank()) return List.of();
        RenewalGroups cached = renewalGroupsCache;
        if (groupsFresh(cached, groupsClock.getAsLong())) {
            List<Object[]> g = cached.byDomain().get(domain);
            return g == null ? List.of() : g;
        }
        String since = ISO.format(Instant.now().minus(GROUP_WINDOW_DAYS, ChronoUnit.DAYS));
        List<Object[]> out = new ArrayList<>();
        timedJdbc().query("SELECT fingerprint, MIN(checked_at) AS first_seen, MAX(not_after) AS not_after "
                + "FROM certificate_checks WHERE domain = ? AND checked_at >= ? AND fingerprint IS NOT NULL AND fingerprint <> '' "
                + "GROUP BY fingerprint", rs -> {
            out.add(new Object[]{rs.getString("fingerprint"), rs.getString("first_seen"), rs.getString("not_after")});
        }, domain, since);
        out.sort(Comparator.comparing(g -> String.valueOf(g[1])));
        return java.util.Collections.unmodifiableList(out);
    }
}
