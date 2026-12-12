package com.sitemonitor.service.report.executive;

import com.sitemonitor.dto.CertificateDto;
import com.sitemonitor.service.crypto.PqcNoticeRules;
import com.sitemonitor.service.crypto.PqcReadiness;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.sitemonitor.service.report.executive.SectionResult.*;

/**
 * (f2) KUANTUM GEÇİŞİ HAZIRLIĞI (2026-12-12, paket E) — Chrome'un 15 Mart 2027 P-256 CA kuralına kalan gün, sertifikaların
 * {@link PqcReadiness} seviye dağılımı, kritik zincirlerin en sık CA'ları ve ay başından bu yana kritik sayısındaki değişim.
 *
 * <h2>Kaynak (seviye YENİDEN HESAPLANMAZ)</h2>
 * <ul>
 *   <li><b>Dağılım</b> — RAPOR ANI fotoğrafı: paylaşılan {@code getAllLatest} satırlarının {@code pqc_level} alanı (Tüm
 *       Sertifikalar / Kuantum Geçişi sayfasıyla aynı kural); seviyesiz satır "bilinmiyor" sayılır — bilinmeyen hiçbir
 *       zaman "sorun yok" değildir. Ek sorgu yok.</li>
 *   <li><b>Aylık değişim</b> — yalnız KURUM kapsamında: {@code pqc_daily} kurum kovasının (team_key 0) ayın ilk haftasındaki
 *       ilk görüntüsü ile rapor anının kritik sayısı (TEK sorgu). Görüntü yoksa değişim gösterilmez (not). Takım kapsamında
 *       günlük seri yalnız SY takımına göre tutulduğu için (SY ∪ UG ile karşılaştırılamaz) değişim verilmez.</li>
 * </ul>
 *
 * <h2>Durum</h2>
 * <ul>
 *   <li>{@code NO_DATA} — sertifika yok;</li>
 *   <li>{@code CRITICAL} — kritik sertifika var ve kurala ≤ {@value #CRITICAL_DAYS} gün kaldı;</li>
 *   <li>{@code ATTENTION} — kritik sertifika var;</li>
 *   <li>{@code OK} — kritik yok.</li>
 * </ul>
 * İsteğe bağlı bölüm ({@code ExecutiveSummaryService.OPTIONAL_SECTION_KEYS}): okunamazsa zamanlanmış gönderim bekletilmez.
 */
@Slf4j
@Component
public class PqcSection implements ExecutiveSummarySection {

    public static final String KEY = "pqc";
    static final int ORDER = 65;
    static final String TITLE = "Kuantum geçişi hazırlığı";
    /** Kritik sertifika varken bu kadar gün ya da azı kaldıysa bölüm kritik. */
    static final int CRITICAL_DAYS = 90;
    /** Posta / PDF okunurluğu: CA tablosunda en çok satır. */
    static final int CA_LIMIT = 5;
    static final String SQL_MONTH_START = "SELECT snap_day, critical_count FROM pqc_daily WHERE team_key = 0 AND snap_day >= ? "
            + "AND snap_day < ? ORDER BY snap_day FETCH FIRST 1 ROWS ONLY";

    @Autowired(required = false) private JdbcTemplate jdbc;

    PqcSection() { }

    PqcSection(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override public String key() { return KEY; }
    @Override public int order() { return ORDER; }
    @Override public String title() { return TITLE; }

    /** Ay başı görüntüsü (gün + kritik sayısı); yoksa null. */
    record MonthStart(String day, int critical) { }

    @Override
    public SectionResult compute(ExecutiveSummaryContext ctx) {
        List<CertificateDto> latest = ctx.latestCerts();     // okuma hatası → bölüm ERROR (isteğe bağlı bölüm)
        MonthStart start = null;
        if (!ctx.teamScoped() && jdbc != null) {
            try {
                LocalDate first = ctx.month().atDay(1);
                start = ctx.shared("pqc.month-start|" + ctx.month(), () -> {
                    List<Map<String, Object>> r = jdbc.queryForList(SQL_MONTH_START, first.toString(), first.plusDays(7).toString());
                    if (r.isEmpty()) return null;
                    Object c = r.get(0).get("critical_count");
                    return new MonthStart(String.valueOf(r.get(0).get("snap_day")), c instanceof Number n ? n.intValue() : 0);
                });
            } catch (RuntimeException e) {
                log.debug("Yönetici özeti: kuantum günlük görüntüsü okunamadı: {}", e.toString());
            }
        }
        return evaluate(ctx, latest == null ? List.of() : latest, start);
    }

    SectionResult evaluate(ExecutiveSummaryContext ctx, List<CertificateDto> latest, MonthStart start) {
        SectionResult.Builder b = SectionResult.builder(KEY, ORDER, TITLE).snapshot(ctx.nowIso()).headlineKpi("critical");
        long daysLeft = PqcNoticeRules.daysLeft(ctx.measuredUntil());
        Map<String, Integer> byLevel = new LinkedHashMap<>();
        for (String l : PqcReadiness.LEVELS) byLevel.put(l, 0);
        Map<String, Integer> caCounts = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        int total = 0;
        for (CertificateDto d : latest) {
            if (d == null || d.getDomain() == null || Boolean.TRUE.equals(d.getPaused()) || !seen.add(d.getDomain())) continue;
            total++;
            String level = d.getPqcLevel() != null && byLevel.containsKey(d.getPqcLevel()) ? d.getPqcLevel() : PqcReadiness.UNKNOWN;
            byLevel.merge(level, 1, Integer::sum);
            if (PqcReadiness.CRITICAL.equals(level) && d.getChromeP256CaSubjects() != null) {
                for (String s : new LinkedHashSet<>(d.getChromeP256CaSubjects())) {
                    if (s != null && !s.isBlank()) caCounts.merge(s, 1, Integer::sum);
                }
            }
        }
        int critical = byLevel.get(PqcReadiness.CRITICAL);
        int risk = byLevel.get(PqcReadiness.RISK);
        int unknown = byLevel.get(PqcReadiness.UNKNOWN);
        int ready = byLevel.get(PqcReadiness.READY);
        int measured = total - unknown - byLevel.get(PqcReadiness.NOT_APPLICABLE);
        Integer delta = start == null ? null : critical - start.critical();

        if (total == 0) {
            b.status(NO_DATA).verdict("NO_DATA", T_NEUTRAL, "Kuantum hazırlığı değerlendirilecek sertifika yok.");
        } else {
            b.status(critical > 0 ? (daysLeft <= CRITICAL_DAYS ? CRITICAL : ATTENTION) : OK);
            if (daysLeft > 0) {
                b.verdict("COUNTDOWN", critical == 0 ? T_NEUTRAL : daysLeft <= CRITICAL_DAYS ? T_BAD : T_WARN,
                        "Chrome'un P-256 CA kuralına (15 Mart 2027) " + daysLeft + " gün kaldı; " + critical
                                + " sertifika bu tarihte uyarı gösterecek.", daysLeft, critical);
            } else {
                b.verdict("RULE_ACTIVE", critical == 0 ? T_OK : T_BAD, "Chrome'un P-256 CA kuralı yürürlükte; " + critical
                        + " sertifika uyarı gösteriyor.", critical);
            }
            if (critical == 0) {
                b.verdict("NO_CRITICAL", T_OK, "Kritik (Chrome uyarısı gelecek) sertifika yok.");
            }
            if (unknown > 0) {
                b.verdict("UNKNOWN", T_NEUTRAL, unknown + " sertifikanın kuantum hazırlığı ölçülemedi (bilinmiyor) — "
                        + "\"sorun yok\" sayılmaz.", unknown);
            }
        }

        // ── Göstergeler ──
        b.kpi(new Kpi("days_left", "Chrome kuralına kalan gün", daysLeft > 0 ? Long.valueOf(daysLeft) : Long.valueOf(0), "int",
                daysLeft <= 30 ? T_BAD : daysLeft <= CRITICAL_DAYS ? T_WARN : T_NEUTRAL,
                "15 Mart 2027", List.of(), null, null, null));
        b.kpi(new Kpi("critical", "Kritik sertifika", total == 0 ? null : critical, "int",
                total == 0 ? T_NEUTRAL : critical > 0 ? T_BAD : T_OK,
                start == null ? null : "ay başında " + start.critical(),
                start == null ? List.of() : List.of(start.critical()), null, null, null));
        b.kpi(new Kpi("risk", "Risk (kuantum sonrası anahtar değişimi yok)", total == 0 ? null : risk, "int",
                total == 0 ? T_NEUTRAL : risk > 0 ? T_WARN : T_OK, null, List.of(), null, null, null));
        b.kpi(new Kpi("ready", "Hazır", total == 0 ? null : ready, "int", T_NEUTRAL,
                measured + " ölçülen sertifikanın", List.of(measured), null, null, null));
        b.kpi(new Kpi("unknown", "Bilinmiyor", total == 0 ? null : unknown, "int", T_NEUTRAL,
                null, List.of(), null, null, null));

        // ── Tablolar ──
        List<Map<String, Object>> levelRows = new ArrayList<>();
        for (String l : PqcReadiness.LEVELS) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("level", l);
            r.put("certificates", byLevel.get(l));
            r.put("share", total == 0 ? 0.0 : TlsGradeSection.round1(100.0 * byLevel.get(l) / total));
            r.put("state", levelTone(l, byLevel.get(l)));
            levelRows.add(r);
        }
        b.table(new Table("levels", "Seviye dağılımı", List.of(
                new Column("level", "Seviye", "pqc_level"),
                new Column("certificates", "Sertifika", "int"),
                new Column("share", "Pay", "pct"),
                new Column("state", "Durum", "status")),
                total == 0 ? List.of() : levelRows, total == 0 ? 0 : levelRows.size(), "Sertifika yok."));

        List<Map.Entry<String, Integer>> cas = new ArrayList<>(caCounts.entrySet());
        cas.sort(Comparator.comparingInt((Map.Entry<String, Integer> e) -> -e.getValue()).thenComparing(Map.Entry::getKey));
        List<Map<String, Object>> caRows = new ArrayList<>();
        for (Map.Entry<String, Integer> e : cas.subList(0, Math.min(CA_LIMIT, cas.size()))) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ca", e.getKey());
            r.put("certificates", e.getValue());
            caRows.add(r);
        }
        b.table(new Table("top_cas", "Kritik zincirlerin en sık CA'ları", List.of(
                new Column("ca", "CA", "text"),
                new Column("certificates", "Sertifika", "int")),
                caRows, cas.size(), "Kritik zincir yok."));

        // ── Notlar ──
        b.note("METHOD", "Seviye, Kuantum Geçişi sayfasıyla aynı kuraldır: zinciri Chrome Root Store'a bağlı ve CA anahtarı "
                + "ECDSA P-256 olan sertifika Kritik; TLS 1.3 ya da kuantum sonrası anahtar değişimi yoksa Risk. Ölçülemeyen "
                + "sertifika Bilinmiyor sayılır, \"sorun yok\" değildir.");
        if (ctx.teamScoped()) {
            b.note("TEAM_SCOPE", "Takımın sorumlu (SY) ya da uygulama geliştirici (UG) olduğu aktif envanter kayıtları; aylık "
                    + "değişim takım kapsamında gösterilmez.");
        } else if (start == null && total > 0) {
            b.note("NO_MONTH_START", "Ay başı günlük görüntüsü yok; kritik sayısındaki aylık değişim gösterilemiyor.");
        }
        b.data("levels", byLevel).data("days_left", daysLeft).data("critical", critical)
                .data("critical_delta", delta).data("month_start_day", start == null ? null : start.day());
        return b.build();
    }

    static String levelTone(String level, int count) {
        if (count == 0) return T_NEUTRAL;
        return switch (level) {
            case PqcReadiness.CRITICAL -> T_BAD;
            case PqcReadiness.RISK -> T_WARN;
            case PqcReadiness.READY -> T_OK;
            default -> T_NEUTRAL;
        };
    }
}
