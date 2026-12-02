package com.sitemonitor.service;

import com.sitemonitor.model.AlertEvent;
import com.sitemonitor.model.MaintenanceWindow;
import com.sitemonitor.model.WeeklyReport;
import com.sitemonitor.repository.AlertEventRepository;
import com.sitemonitor.repository.CertificateInventoryRepository;
import com.sitemonitor.repository.IncidentPostmortemRepository;
import com.sitemonitor.repository.IncidentRecordRepository;
import com.sitemonitor.repository.MaintenanceWindowRepository;
import com.sitemonitor.service.retention.RetentionCatalog;
import com.sitemonitor.service.retention.RetentionPolicy;
import com.sitemonitor.service.retention.RetentionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Haftalık raporun "Sistemden ekle" verisi (2026-11-26, P15): raporun TAKIMI ve ISO haftası için (İstanbul Pazartesi 00:00 →
 * sonraki Pazartesi 00:00) olay kayıtları, kesintiler, bakım pencereleri ve sertifika yenilemeleri. YALNIZ OKUR, hiçbir şey
 * yazmaz; başka takımın verisi ASLA (yalnız {@code report.getTeamId()}). Her tür en çok {@link #MAX_ROWS} satır +
 * {@code truncated}; her sorgu sınırlı ve zaman aşımlı. Okuma hatası {@link DataAccessResourceFailureException} olarak yükselir
 * (genel işleyici 503 {@code DB_UNAVAILABLE} — arayüz "okunamadı" der, asla "kayıt yok").
 *
 * <p>Yetki çağıranda: rapor okuma kapısı ({@code WeeklyReportService.get}) geçilmeden çağrılmaz.
 */
@Slf4j
@Service
public class WeeklyReportFactsService {

    static final ZoneId IST = ZoneId.of("Europe/Istanbul");
    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Tür başına satır tavanı. */
    public static final int MAX_ROWS = 50;
    /** Kesinti aday tavanı (takıma ön süzülmüş; kesin sahiplik bellekte). */
    static final int OUTAGE_CANDIDATES_MAX = 200;
    /** Envanter sahipliği okuma parçası. */
    static final int INVENTORY_CHUNK = 500;
    /** Bakım penceresi başına oluşum tavanı (bir haftada günlük pencere 7–8 oluşum verir). */
    static final int OCCURRENCES_PER_WINDOW = 20;

    /** Bakım penceresi okuma tavanı (takımın + takımsız "tüm izlemeler" etkin pencereleri). */
    static final int MAINTENANCE_WINDOWS_MAX = 500;
    /** Yenileme taraması için takımın aktif envanter alan adı tavanı. */
    static final int RENEWAL_DOMAINS_MAX = 5000;

    public static final List<String> KINDS = List.of("incidents", "outages", "maintenance", "renewals");

    /**
     * Türün kendi okuma izni (2026-11-26, inceleme O3) — {@code {kaynak, eylem}}; rapor okuma kapısına EK. Bir tür, ait olduğu
     * ekranın izni olmadan haftalık rapor yoluyla okunamaz (matristen kapatılan ekran burada da kapalı).
     */
    public static final Map<String, String[]> KIND_PERMISSIONS = Map.of(
            "incidents", new String[] {"incidents.view", "view"},
            "outages", new String[] {"alerts.read", "view"},
            "maintenance", new String[] {"maintenance.view", "view"},
            "renewals", new String[] {"inventory.list", "view"});

    /** Tür adını normalleştirir (boşluk / büyük harf serbest); bilinmeyen tür 400 alan {@code kind}. */
    public static String normalizeKind(String kind) {
        String k = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        if (!KINDS.contains(k)) {
            throw new com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException("kind",
                    com.sitemonitor.util.Msg.t(
                            "Tür şunlardan biri olmalı: olay kayıtları (incidents), kesintiler (outages), bakım (maintenance), sertifika yenilemeleri (renewals).",
                            "The kind must be one of: incidents, outages, maintenance, renewals."));
        }
        return k;
    }

    /** İzinsiz türün yanıtı (O3): sorgu KOŞMAZ; arayüz "yetkiniz yok" der (asla "kayıt yok"). */
    public static Map<String, Object> hiddenForPermission(String kind) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", kind);
        out.put("hidden", true);
        out.put("reason", "permission");
        return out;
    }

    private final IncidentRecordRepository incidentRepo;
    private final IncidentPostmortemRepository postmortemRepo;
    private final AlertEventRepository alertEventRepo;
    private final CertificateInventoryRepository inventoryRepo;
    private final MaintenanceWindowRepository maintenanceRepo;
    private final MaintenanceService maintenanceService;
    private final RenewalForecastService renewalService;

    /** Sertifika kontrol satırlarının ETKİN saklama günü — yoksa (elle kurulan testler) politika varsayılanı. */
    @Autowired(required = false)
    RetentionService retentionService;

    /** Test kancası (üretimde sistem saati). */
    java.util.function.Supplier<Instant> clock = Instant::now;

    public WeeklyReportFactsService(IncidentRecordRepository incidentRepo, IncidentPostmortemRepository postmortemRepo,
                                    AlertEventRepository alertEventRepo, CertificateInventoryRepository inventoryRepo,
                                    MaintenanceWindowRepository maintenanceRepo, MaintenanceService maintenanceService,
                                    RenewalForecastService renewalService) {
        this.incidentRepo = incidentRepo;
        this.postmortemRepo = postmortemRepo;
        this.alertEventRepo = alertEventRepo;
        this.inventoryRepo = inventoryRepo;
        this.maintenanceRepo = maintenanceRepo;
        this.maintenanceService = maintenanceService;
        this.renewalService = renewalService;
    }

    /** ISO haftanın İstanbul sınırları (UTC ISO metin + an). İstanbul'da yaz saati yok — hafta her zaman 7 × 24 saat. */
    public record WeekBounds(Instant from, Instant to, String fromIso, String toIso) {}

    public static WeekBounds weekBounds(int isoYear, int isoWeek) {
        LocalDate monday = LocalDate.of(isoYear, 1, 4)
                .with(WeekFields.ISO.weekOfWeekBasedYear(), isoWeek)
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        Instant from = monday.atStartOfDay(IST).toInstant();
        Instant to = monday.plusWeeks(1).atStartOfDay(IST).toInstant();
        return new WeekBounds(from, to, ISO.format(from), ISO.format(to));
    }

    /** {@link #weekBounds} — yıl / hafta yoksa ya da geçersizse (ör. 52 haftalık yılda 53) null. */
    public static WeekBounds weekBoundsOrNull(Integer isoYear, Integer isoWeek) {
        if (isoYear == null || isoWeek == null || isoWeek < 1 || isoWeek > 53) return null;
        try {
            WeekBounds w = weekBounds(isoYear, isoWeek);
            // Geçersiz 53. hafta bazı JDK'larda sonraki yılın 1. haftasına kayar — o zaman da bilinmiyor say
            LocalDate monday = w.from().atZone(IST).toLocalDate();
            if (monday.get(WeekFields.ISO.weekBasedYear()) != isoYear
                    || monday.get(WeekFields.ISO.weekOfWeekBasedYear()) != isoWeek) return null;
            return w;
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }

    /**
     * İstenen türün satırları. Bilinmeyen tür → {@link com.sitemonitor.config.GlobalExceptionHandler.FieldValidationException}
     * (400, alan {@code kind}). Rapor yılı / haftası yoksa boş liste.
     */
    public Map<String, Object> facts(WeeklyReport report, String kind) {
        String k = normalizeKind(kind);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", k);
        WeekBounds w = report == null || report.getTeamId() == null ? null
                : weekBoundsOrNull(report.getReportYear(), report.getWeekNo());
        if (w == null) {   // haftası okunamayan (eski / elle yazılmış) rapor: hiçbir şey okunmaz
            out.put("week_from", null);
            out.put("week_to", null);
            out.put("rows", List.of());
            out.put("truncated", false);
            return out;
        }
        out.put("week_from", w.fromIso());
        out.put("week_to", w.toIso());
        Long team = report.getTeamId();
        Rows rows;
        try {
            rows = switch (k) {
                case "incidents" -> incidents(team, w);
                case "outages" -> outages(team, w);
                case "maintenance" -> maintenance(team, w);
                default -> renewals(team, w, out);
            };
        } catch (RuntimeException e) {
            log.warn("Haftalık rapor sistem verisi okunamadı (rapor={}, tür={}): {}", report.getId(), k, e.toString());
            throw new DataAccessResourceFailureException("haftalık rapor sistem verisi okunamadı", e);
        }
        out.put("rows", rows.rows());
        out.put("truncated", rows.truncated());
        return out;
    }

    record Rows(List<Map<String, Object>> rows, boolean truncated) {}

    // ── Olay kayıtları ────────────────────────────────────────────────────────────────────────────────────────────────

    private Rows incidents(Long team, WeekBounds w) {
        List<Object[]> raw = incidentRepo.findWeeklyFacts(team, w.fromIso(), w.toIso(), PageRequest.of(0, MAX_ROWS + 1));
        boolean truncated = raw.size() > MAX_ROWS;
        if (truncated) raw = raw.subList(0, MAX_ROWS);
        List<Long> ids = new ArrayList<>();
        for (Object[] r : raw) if (r != null && r.length > 0 && r[0] instanceof Number n) ids.add(n.longValue());
        Map<Long, String> pm = new HashMap<>();
        if (!ids.isEmpty()) {
            for (Object[] p : postmortemRepo.statusForBounded(ids)) {
                if (p != null && p.length >= 2 && p[0] instanceof Number n) pm.put(n.longValue(), p[1] == null ? null : p[1].toString());
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>(raw.size());
        for (Object[] r : raw) {
            if (r == null || r.length < 9) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            Long id = r[0] instanceof Number n ? n.longValue() : null;
            m.put("id", id);
            m.put("title", str(r[1]));
            m.put("occurred_at", str(r[2]));
            m.put("resolved_at", str(r[3]));
            m.put("severity", str(r[4]));
            m.put("status", str(r[5]));
            m.put("sla_breached", Boolean.TRUE.equals(r[6]));
            m.put("duration_minutes", r[7] instanceof Number n ? n.intValue() : null);
            m.put("category", str(r[8]));
            m.put("postmortem_status", id == null ? null : pm.get(id));
            rows.add(m);
        }
        return new Rows(rows, truncated);
    }

    // ── Kesintiler ────────────────────────────────────────────────────────────────────────────────────────────────────

    private Rows outages(Long team, WeekBounds w) {
        List<Object[]> raw = alertEventRepo.findWeeklyOutageRows(OutageCalendarService.DOWN_TYPES,
                OutageCalendarService.CONTEXT_TYPES.isEmpty() ? List.of("-") : OutageCalendarService.CONTEXT_TYPES,
                team, w.fromIso(), w.toIso(), PageRequest.of(0, OUTAGE_CANDIDATES_MAX + 1));
        boolean truncated = raw.size() > OUTAGE_CANDIDATES_MAX;
        if (truncated) raw = raw.subList(0, OUTAGE_CANDIDATES_MAX);
        List<AlertEvent> events = new ArrayList<>(raw.size());
        Set<String> invDomains = new LinkedHashSet<>();
        for (Object[] r : raw) {
            AlertEvent ev = toEvent(r);
            if (ev == null) continue;
            events.add(ev);
            if (ev.getDomain() != null && AlertOwnership.routesLikeInventory(ev)) invDomains.add(ev.getDomain());
        }
        Map<String, Long[]> inv = inventoryOwners(invDomains);
        Instant now = clock.get();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AlertEvent ev : events) {
            Long[] o = ev.getDomain() == null ? null : inv.get(ev.getDomain());
            Set<Long> owners = AlertOwnership.ownerTeamIds(ev, o == null ? null : o[0], o == null ? null : o[1]);
            if (!owners.contains(team)) continue;   // kesin sahiplik: ön süzgeç geniş (envanter SY / UG), bu dar
            Instant start = parseUtc(ev.getCreatedAt());
            if (start == null) continue;
            boolean open = !Boolean.TRUE.equals(ev.getResolved());
            Instant end = open ? now : parseUtc(ev.getResolvedAt());
            if (end == null) end = start;   // kapanış anı bilinmiyor → sıfır uzunluk
            Instant a = start.isBefore(w.from()) ? w.from() : start;
            Instant b = end.isAfter(w.to()) ? w.to() : end;
            long minutes = b.isAfter(a) ? ChronoUnit.MINUTES.between(a, b) : 0L;
            if (b.isAfter(a) && minutes == 0) minutes = 1;   // kesinti oldu: en az 1 dk göster (takvim kuralı)
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("alert_id", ev.getId());
            m.put("target", ev.getDomain() == null ? null : SecretMask.maskUrlQuery(ev.getDomain()));
            m.put("alert_type", ev.getAlertType());
            m.put("level", ev.getAlertLevel());
            m.put("started_at", ev.getCreatedAt());
            m.put("resolved_at", open ? null : ev.getResolvedAt());
            m.put("open", open);
            m.put("minutes_in_week", minutes);
            rows.add(m);
        }
        if (rows.size() > MAX_ROWS) {   // en yeni MAX_ROWS (sorgu en yeniden eskiye)
            rows = new ArrayList<>(rows.subList(0, MAX_ROWS));
            truncated = true;
        }
        rows.sort(Comparator.comparing((Map<String, Object> m) -> String.valueOf(m.get("started_at")))
                .thenComparing(m -> m.get("alert_id") instanceof Long l ? l : 0L));
        return new Rows(rows, truncated);
    }

    private Map<String, Long[]> inventoryOwners(Set<String> domains) {
        Map<String, Long[]> m = new HashMap<>();
        if (domains.isEmpty()) return m;
        List<String> all = new ArrayList<>(domains);
        for (int i = 0; i < all.size(); i += INVENTORY_CHUNK) {
            List<String> slice = all.subList(i, Math.min(i + INVENTORY_CHUNK, all.size()));
            for (Object[] r : inventoryRepo.findDomainOwnersInBounded(slice)) {
                if (r == null || r.length < 3 || r[0] == null) continue;
                m.putIfAbsent(String.valueOf(r[0]), new Long[] { asLong(r[1]), asLong(r[2]) });
            }
        }
        return m;
    }

    private static AlertEvent toEvent(Object[] r) {
        if (r == null || r.length < 9) return null;
        AlertEvent ev = new AlertEvent();
        ev.setId(asLong(r[0]));
        ev.setDomain(str(r[1]));
        ev.setAlertType(str(r[2]));
        ev.setAlertLevel(str(r[3]));
        ev.setTeamId(asLong(r[4]));
        ev.setCreatedAt(str(r[5]));
        ev.setResolvedAt(str(r[6]));
        ev.setResolved(r[7] instanceof Boolean b ? b : Boolean.FALSE);
        ev.setContextJson(str(r[8]));
        return ev;
    }

    // ── Bakım pencereleri ─────────────────────────────────────────────────────────────────────────────────────────────

    private Rows maintenance(Long team, WeekBounds w) {
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean cut = false;
        // Takımın + takımsız "tüm izlemeler" etkin pencereleri — sorguda süzülür, tavanlı, 5 sn sınırlı (inceleme D9)
        List<MaintenanceWindow> windows = maintenanceRepo.findActiveForTeamOrOrg(team, PageRequest.of(0, MAINTENANCE_WINDOWS_MAX + 1));
        if (windows.size() > MAINTENANCE_WINDOWS_MAX) {
            windows = windows.subList(0, MAINTENANCE_WINDOWS_MAX);
            cut = true;
        }
        for (MaintenanceWindow mw : windows) {
            boolean mine = team.equals(mw.getTeamId());
            boolean orgAll = mw.getTeamId() == null && Boolean.TRUE.equals(mw.getAllMonitors());
            if (!mine && !orgAll) continue;
            boolean recurring = mw.getRecurrence() != null && !"NONE".equals(mw.getRecurrence());
            // Pencere başına tavan (çok günlük günlük pencere haftayla onlarca kez kesişir) — kesilirse liste "kırpıldı" der
            List<Instant[]> occs = maintenanceService.occurrencesBetween(mw, w.from(), w.to(), OCCURRENCES_PER_WINDOW + 1);
            if (occs.size() > OCCURRENCES_PER_WINDOW) {
                occs = occs.subList(0, OCCURRENCES_PER_WINDOW);
                cut = true;
            }
            for (Instant[] occ : occs) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("window_id", mw.getId());
                m.put("name", mw.getName());
                m.put("start", ISO.format(occ[0]));
                m.put("end", ISO.format(occ[1]));
                m.put("all_monitors", Boolean.TRUE.equals(mw.getAllMonitors()));
                m.put("recurring", recurring);
                rows.add(m);
            }
        }
        rows.sort(Comparator.comparing((Map<String, Object> m) -> String.valueOf(m.get("start")))
                .thenComparing(m -> m.get("window_id") instanceof Long l ? l : 0L));
        boolean over = rows.size() > MAX_ROWS;
        return new Rows(over ? new ArrayList<>(rows.subList(0, MAX_ROWS)) : rows, cut || over);
    }

    // ── Sertifika yenilemeleri ────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Takımın (SY ya da UG) AKTİF envanterinde parmak izi değişip bitişi UZATAN geçişler (mevcut yenileme hesabı —
     * {@code RenewalTimelinessSection.detect} kuralı), geçiş anı haftanın içinde. Yenileme belleği ({@link
     * RenewalForecastService#sharedRenewalGroups}) {@code certificate_checks} saklama süresiyle sınırlıdır: hafta o süreden
     * eskiyse {@code coverage_note: "partial"}.
     */
    private Rows renewals(Long team, WeekBounds w, Map<String, Object> out) {
        // Yalnız takımın (SY / UG) aktif alan adları — sorguda süzülür, tavanlı, 5 sn sınırlı (inceleme D9)
        Set<String> domains = new HashSet<>();
        List<String> own = inventoryRepo.findActiveDomainsOfTeam(team, PageRequest.of(0, RENEWAL_DOMAINS_MAX + 1));
        boolean domainsCut = own.size() > RENEWAL_DOMAINS_MAX;
        for (String d : domainsCut ? own.subList(0, RENEWAL_DOMAINS_MAX) : own) if (d != null) domains.add(d);
        Instant now = clock.get();
        Instant oldest = now.minus(Math.min(retentionDays(), RenewalForecastService.RENEWAL_WINDOW_DAYS + 400L), ChronoUnit.DAYS);
        if (w.from().isBefore(oldest)) out.put("coverage_note", "partial");
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!domains.isEmpty()) {
            Map<String, List<Object[]>> groups = renewalService.sharedRenewalGroups();
            for (String d : domains) {
                List<Object[]> gs = groups == null ? null : groups.get(d);
                if (gs == null || gs.size() < 2) continue;
                for (int k = 1; k < gs.size(); k++) {
                    Instant seen = parseUtc(str(gs.get(k)[1]));
                    if (seen == null || seen.isBefore(w.from()) || !seen.isBefore(w.to())) continue;
                    Instant prevNa = parseUtc(str(gs.get(k - 1)[2]));
                    Instant newNa = parseUtc(str(gs.get(k)[2]));
                    if (prevNa == null || newNa == null || !newNa.isAfter(prevNa)) continue;   // bitişi uzatmayan değişim
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("domain", d);
                    m.put("renewed_at", str(gs.get(k)[1]));
                    m.put("prev_not_after", str(gs.get(k - 1)[2]));
                    m.put("new_not_after", str(gs.get(k)[2]));
                    rows.add(m);
                }
            }
        }
        rows.sort(Comparator.comparing((Map<String, Object> m) -> String.valueOf(m.get("renewed_at")))
                .thenComparing(m -> String.valueOf(m.get("domain"))));
        boolean truncated = rows.size() > MAX_ROWS;
        return new Rows(truncated ? new ArrayList<>(rows.subList(0, MAX_ROWS)) : rows, truncated || domainsCut);
    }

    /** {@code certificate_checks} ETKİN saklama günü; okunamazsa politika varsayılanı (180). */
    int retentionDays() {
        RetentionPolicy p = RetentionCatalog.byId("series-certificate").orElse(null);
        if (p == null) return 180;
        try {
            if (retentionService != null) {
                int d = retentionService.effectiveDays(p);
                if (d > 0) return d;
            }
        } catch (RuntimeException e) {
            log.debug("Sertifika kontrol saklama günü okunamadı — varsayılan: {}", e.toString());
        }
        return p.defaultDays();
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────────────────────────────────────────────

    private static String str(Object o) { return o == null ? null : o.toString(); }

    private static Long asLong(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return null;
        try { return Long.valueOf(String.valueOf(o).trim()); } catch (NumberFormatException e) { return null; }
    }

    /** UTC damga ({@code Z} / kayma / bölgesiz = UTC / yalnız gün) → an; okunamazsa null. Uzunluk sınırlı (≤ 40). */
    static Instant parseUtc(String ts) {
        if (ts == null || ts.isBlank() || ts.length() > 40) return null;
        String s = ts.trim();
        try {
            if (s.length() == 10) return LocalDate.parse(s).atStartOfDay().toInstant(ZoneOffset.UTC);
            if (s.endsWith("Z") || s.endsWith("z")) return Instant.parse(s.toUpperCase(Locale.ROOT));
            int t = s.indexOf('T');
            if (t > 0 && (s.indexOf('+', t) > 0 || s.indexOf('-', t) > 0)) return OffsetDateTime.parse(s).toInstant();
            return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC);
        } catch (Exception e) {
            return null;
        }
    }
}
