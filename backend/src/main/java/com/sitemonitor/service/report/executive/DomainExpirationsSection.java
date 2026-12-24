package com.sitemonitor.service.report.executive;

import com.sitemonitor.model.DomainMonitor;
import com.sitemonitor.repository.DomainCheckRepository;
import com.sitemonitor.repository.DomainMonitorRepository;
import com.sitemonitor.service.DomainCheckerService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.sitemonitor.service.report.executive.SectionResult.*;

/**
 * (i) ALAN ADI KAYIT BİTİŞLERİ (2026-12-10, R2 — uçtan uca öneri 3). RAPOR ANI fotoğrafı (geçmiş bir ayda bile üretim
 * anına göredir): aktif Alan Adı izlemelerinin kayıt bitişleri. Kaynak: her izlemenin EN YENİ kontrolünün bitiş tarihi
 * ({@code DomainCheckRepository.findLatestExpiryPerMonitor}, dar projeksiyon) + izleme satırları — iki sabit sorgu, bir
 * çalıştırmada paylaşılır ({@link ExecutiveSummaryContext#shared}). Kalan gün bitiş tarihinden ŞİMDİYE göre yeniden
 * hesaplanır ({@link DomainCheckerService#daysUntil(String, Instant)} — kartla aynı kural); tarih yoksa kaydedilmiş gün.
 *
 * <h2>Kovalar</h2>
 * süresi dolmuş (&lt; 0) · 0–30 · 31–60 · 61–90 · tarih yok; "30/60/90 gün içinde" kümülatiftir (dolmuşlar hariç).
 * Yenileme planı ({@code renewal_planned_at}) olan kayıt "Planlı" işaretlenir.
 *
 * <h2>Kapsam</h2>
 * Kurum: bütün aktif izlemeler. Takım: izlemenin takımı kapsam takımı (Alan Adı izlemesi bağımsızdır — envanter takımı
 * kullanılmaz). Duraklatılmış izlemeler dahil değildir.
 *
 * <h2>İsteğe bağlı bölüm</h2>
 * Okuma hatası bölümü "hesaplanamadı" yapar ama zamanlanmış gönderimi DURDURMAZ
 * ({@link ExecutiveSummaryService#OPTIONAL_SECTION_KEYS}).
 */
@Slf4j
@Component
public class DomainExpirationsSection implements ExecutiveSummarySection {

    public static final String KEY = "domain-expirations";
    static final int ORDER = 35;
    static final String TITLE = "Alan adı kayıt bitişleri";
    static final int LIST_LIMIT = 15;

    private final DomainMonitorRepository monitorRepo;
    private final DomainCheckRepository checkRepo;

    public DomainExpirationsSection(DomainMonitorRepository monitorRepo, DomainCheckRepository checkRepo) {
        this.monitorRepo = monitorRepo;
        this.checkRepo = checkRepo;
    }

    @Override public String key() { return KEY; }
    @Override public int order() { return ORDER; }
    @Override public String title() { return TITLE; }

    /** Hesap görünümü. */
    record Dom(String domain, String name, Long teamId, Integer days, String expiryDay, String plannedAt) { }

    private record Raw(List<DomainMonitor> monitors, Map<Long, Object[]> latest) { }

    @Override
    public SectionResult compute(ExecutiveSummaryContext ctx) {
        Raw raw = ctx.shared("domain-expirations:raw", () -> {
            Map<Long, Object[]> latest = new HashMap<>();
            for (Object[] r : checkRepo.findLatestExpiryPerMonitor()) {
                if (r != null && r.length >= 3 && r[0] instanceof Number n) latest.put(n.longValue(), r);
            }
            return new Raw(monitorRepo.findByActiveTrue(), latest);
        });
        List<Dom> doms = new ArrayList<>();
        for (DomainMonitor m : raw.monitors()) {
            if (m == null || !Boolean.TRUE.equals(m.getActive())) continue;
            if (ctx.teamScoped() && !ctx.scopeTeamId().equals(m.getTeamId())) continue;
            Object[] r = raw.latest().get(m.getId());
            String expiry = r == null || r[1] == null ? null : String.valueOf(r[1]);
            Integer days = DomainCheckerService.daysUntil(expiry, ctx.now());
            if (days == null && r != null && r[2] instanceof Number n) days = n.intValue();
            String day = expiry == null || expiry.length() < 10 ? null : expiry.substring(0, 10);
            doms.add(new Dom(m.getDomain(), m.getName(), m.getTeamId(), days, day, m.getRenewalPlannedAt()));
        }
        return evaluate(ctx, doms);
    }

    SectionResult evaluate(ExecutiveSummaryContext ctx, List<Dom> doms) {
        SectionResult.Builder b = SectionResult.builder(KEY, ORDER, TITLE).snapshot(ctx.nowIso()).headlineKpi("within30");
        int expired = 0, d30 = 0, d60 = 0, d90 = 0, unknown = 0, urgent = 0, urgentPlanned = 0;
        for (Dom d : doms) {
            int bk = CertificateExpirySection.bucket(d.days());
            boolean plan = d.plannedAt() != null && !d.plannedAt().isBlank();
            switch (bk) {
                case -1 -> expired++;
                case 0 -> d30++;
                case 1 -> d60++;
                case 2 -> d90++;
                case 4 -> unknown++;
                default -> { }
            }
            if (bk == -1 || bk == 0) { urgent++; if (plan) urgentPlanned++; }
        }
        int w30 = d30, w60 = d30 + d60, w90 = d30 + d60 + d90;
        if (doms.isEmpty()) {
            b.status(NO_DATA).verdict("NO_DOMAINS", T_NEUTRAL, "İzlenen aktif alan adı yok.");
        } else if (unknown == doms.size()) {
            // Hiçbir bitiş tarihi bilinmiyor (2026-12-24): "30 gün içinde bitecek yok" diye SORUNSUZ görünmez
            b.status(NO_DATA).verdict("ALL_UNKNOWN", T_NEUTRAL, "İzlenen " + doms.size()
                    + " alan adının hiçbirinin bitiş tarihi bilinmiyor.", doms.size());
        } else {
            b.status(expired > 0 ? CRITICAL : w30 > 0 || unknown > 0 ? ATTENTION : OK);
            if (expired > 0) {
                b.verdict("EXPIRED", T_BAD, expired + " alan adının kaydı dolmuş ve hâlâ izlemede.", expired);
            }
            if (w30 > 0) {
                b.verdict("WITHIN30", T_WARN, w30 + " alan adının kaydı 30 gün içinde bitiyor; acil " + urgent
                        + " kaydın " + urgentPlanned + " tanesinin yenileme planı var.", w30, urgent, urgentPlanned);
            } else if (expired == 0 && unknown > 0) {
                b.verdict("UNKNOWN", T_WARN, unknown + " alan adının bitiş tarihi bilinmiyor; tarihi bilinenlerde "
                        + "önümüzdeki 30 gün içinde kayıt bitişi yok (90 gün içinde " + w90 + ").", unknown, w90);
            } else if (expired == 0) {
                b.verdict("CLEAR30", T_OK, "Önümüzdeki 30 gün içinde kaydı bitecek alan adı yok; 90 gün içinde "
                        + w90 + ".", w90);
            }
        }
        b.kpi(new Kpi("expired", "Kaydı dolmuş", expired, "int", expired > 0 ? T_BAD : T_OK, "hâlâ izlemede",
                List.of(), null, null, null));
        b.kpi(new Kpi("within30", "30 gün içinde", w30, "int", w30 > 0 ? T_WARN : T_OK, "kaydı bitecek alan adı",
                List.of(), null, null, null));
        b.kpi(new Kpi("within60", "60 gün içinde", w60, "int", T_NEUTRAL, "kaydı bitecek alan adı (kümülatif)",
                List.of(), null, null, null));
        b.kpi(new Kpi("within90", "90 gün içinde", w90, "int", T_NEUTRAL, "kaydı bitecek alan adı (kümülatif)",
                List.of(), null, null, null));
        b.kpi(new Kpi("unknown", "Tarih yok", unknown, "int", unknown > 0 ? T_WARN : T_NEUTRAL,
                "bitiş tarihi okunamadı", List.of(), null, null, null));

        Map<Long, String> names = ctx.teamNames();
        if (names == null) names = Map.of();
        List<Dom> soon = new ArrayList<>();
        for (Dom d : doms) if (d.days() != null && d.days() <= 90) soon.add(d);
        soon.sort(Comparator.comparingInt((Dom d) -> d.days()).thenComparing(d -> d.domain() == null ? "" : d.domain()));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Dom d : soon.subList(0, Math.min(LIST_LIMIT, soon.size()))) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("domain", d.domain());
            r.put("team", d.teamId() == null ? null : names.get(d.teamId()));
            r.put("team_id", d.teamId());
            r.put("days", d.days());
            r.put("expiry", d.expiryDay());
            boolean plan = d.plannedAt() != null && !d.plannedAt().isBlank();
            r.put("renewal_plan", plan ? "PLANNED" : "NONE");
            r.put("planned_at", plan ? d.plannedAt() : null);
            r.put("state", d.days() < 0 ? T_BAD : d.days() <= 30 ? T_WARN : T_NEUTRAL);
            rows.add(r);
        }
        b.table(new Table("soonest", "En yakın kayıt bitişleri", List.of(
                new Column("domain", "Alan adı", "text"),
                new Column("team", "Takım", "team"),
                new Column("days", "Kalan", "days"),
                new Column("expiry", "Bitiş", "date"),
                new Column("renewal_plan", "Yenileme planı", "renewal_plan"),
                new Column("planned_at", "Plan", "date"),
                new Column("state", "Durum", "status")),
                rows, soon.size(), "90 gün içinde kaydı biten alan adı yok."));
        b.note("ASOF", "Rapor anı fotoğrafı: " + ExecFormat.stamp(ctx.now()) + " itibarıyla aktif Alan Adı izlemelerinin "
                + "son kontrol sonuçları. Duraklatılmış izlemeler dahil değildir.", datetime(ctx.nowIso()));
        if (ctx.teamScoped()) b.note("TEAM_SCOPE", "Takımın Alan Adı izlemeleri (izlemenin takımı); başka takımların "
                + "izlemeleri dahil değildir.");
        b.data("expired", expired).data("within30", w30).data("within60", w60).data("within90", w90)
                .data("unknown", unknown).data("total", doms.size());
        return b.build();
    }
}
