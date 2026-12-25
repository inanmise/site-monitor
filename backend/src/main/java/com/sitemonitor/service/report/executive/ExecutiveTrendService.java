package com.sitemonitor.service.report.executive;

import com.sitemonitor.util.TtlMemo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Yönetici özetinin 12 aylık eğilimi + çeyrek toplamları (R2, 2026-12-10).
 *
 * <p>Kaynak önceliği (ay başına): gönderilmiş ayın kaydı ({@code summary_json}, SENT / PARTIAL) — o ay neyse odur; kayıt
 * yoksa erişilebilirlik ve alarm sayıları (MTTA / MTTR dahil) canlı hesaplanır (aynı bölüm kodu: R1 bakım kuralı ve
 * {@code AvailabilityRows} sayım kuralı); yenileme, TLS ve veri kalitesi o ayın anlık görüntüsü olduğundan YALNIZ kayıttan
 * okunur. Değer yoksa {@code null} — "veri yok", asla 0. Bellek: kapsam × bitiş ayı başına {@value #MEMO_TTL_MS} ms; bir
 * ayın canlı hesabı atıldıysa ya da bir bölümü hesaplanamadıysa (ERROR) sonuç yalnız {@value #PARTIAL_TTL_MS} ms tutulur —
 * geçici bir veritabanı hatası ayları yarım saat "veri yok" göstermez, aynı aya o sürede gönderilen aylık özetin eğilim
 * bölümüne de taşınmaz (inceleme 2026-12-25).
 *
 * <p>Maliyet sabittir: ay başına bir kayıt okuması (12) + kaydı olmayan her ay için iki bölümün hesabı (paylaşılan
 * envanter / takım adları tek okuma).
 */
@Slf4j
@Service
public class ExecutiveTrendService {

    public static final int MONTHS = 12;
    static final long MEMO_TTL_MS = 30 * 60_000L;
    /** Bir ayı okunamamış (kısmi) eğilimin bellek ömrü. */
    static final long PARTIAL_TTL_MS = 60_000L;
    /** İç anahtar: bu hesapta en az bir ay okunamadı (yanıttan çıkarılır). */
    private static final String PARTIAL_KEY = "partial_internal";

    /** Eğilim metrikleri (ad kalıcı — ekran, PDF ve yanıt aynı adlarla okur). */
    public static final List<String> METRICS = List.of("availability", "alarms", "mtta", "mttr", "on_time_pct",
            "tls_top_share", "data_quality");

    /** Canlı hesaplanabilen metrikler (geri kalanı yalnız gönderilmiş kayıttan). */
    static final Set<String> LIVE_METRICS = Set.of("availability", "alarms", "mtta", "mttr");

    private final ObjectProvider<ExecutiveSummaryService> summaryService;
    private TtlMemo<Map<String, Object>> memo = new TtlMemo<>(256);

    public ExecutiveTrendService(ObjectProvider<ExecutiveSummaryService> summaryService) {
        this.summaryService = summaryService;
    }

    /** Test kancası: bellek saati. */
    void useClock(java.util.function.LongSupplier clock) {
        this.memo = new TtlMemo<>(256, clock);
    }

    /**
     * Ay satırı: değerler (metrik → sayı ya da null) + kaynak ({@code snapshot} | {@code live} | {@code none}).
     * {@code alarmsPurged}: canlı hesaplanan ayın alarm kayıtları saklama süresiyle silinmiş — alarm / MTTA / MTTR null
     * (asla "0 alarm"), eğilim bunu notla söyler (2026-12-24).
     */
    public record Row(String month, String source, Map<String, Number> values, boolean alarmsPurged) {
        public Row(String month, String source, Map<String, Number> values) { this(month, source, values, false); }
    }

    /**
     * Eğilim: {@code end} dahil geriye {@value #MONTHS} TAMAMLANMIŞ ay (bu ay ya da gelecek → son tamamlanan ay), eskiden
     * yeniye; çeyrekler (Türkiye takvimi) ve kullanılan erişilebilirlik hedefi.
     */
    public Map<String, Object> trend(Long teamId, YearMonth end) {
        ExecutiveSummaryService svc = summaryService.getObject();
        YearMonth last = svc.defaultMonth();
        YearMonth e = end == null || end.isAfter(last) ? last : end;
        Map<String, Object> out = new LinkedHashMap<>(cached(svc, teamId, e));
        out.remove("rows_internal");
        out.remove(PARTIAL_KEY);
        return out;
    }

    private Map<String, Object> cached(ExecutiveSummaryService svc, Long teamId, YearMonth e) {
        return cached(svc, teamId, e, null);
    }

    private Map<String, Object> cached(ExecutiveSummaryService svc, Long teamId, YearMonth e, Map<String, Object> shared) {
        String key = (teamId == null ? "org" : "team:" + teamId) + "|" + e;
        return memo.get(key, MEMO_TTL_MS, false, () -> build(svc, teamId, e, shared),
                v -> Boolean.TRUE.equals(v.get(PARTIAL_KEY)) ? PARTIAL_TTL_MS : Long.MAX_VALUE);
    }

    /** Yalnız ay satırları (eğilim bölümü): {@code end} dahil geriye {@value #MONTHS} ay, verilen ay olduğu gibi. */
    public List<Row> rows(Long teamId, YearMonth end) {
        return rows(teamId, end, null);
    }

    /**
     * {@link #rows(Long, YearMonth)} — koşunun paylaşılan belleğiyle (2026-12-24): yönetici özeti koşusu (kurum + N takım)
     * eğilimi bölüm bağlamının haritasıyla kurar; kurum geneli ham veri (envanter, ayların alarm / saatlik satırları)
     * koşu başına BİR kez okunur, takım başına yeniden değil. null → bu kuruluşa özel harita.
     */
    public List<Row> rows(Long teamId, YearMonth end, Map<String, Object> shared) {
        ExecutiveSummaryService svc = summaryService.getObject();
        Object r = cached(svc, teamId, end, shared).get("rows_internal");
        @SuppressWarnings("unchecked") List<Row> rows = r instanceof List<?> l ? (List<Row>) l : List.of();
        return rows;
    }

    Map<String, Object> build(ExecutiveSummaryService svc, Long teamId, YearMonth end) {
        return build(svc, teamId, end, null);
    }

    Map<String, Object> build(ExecutiveSummaryService svc, Long teamId, YearMonth end, Map<String, Object> runShared) {
        List<Row> rows = new ArrayList<>();
        Map<String, Object> shared = runShared == null ? svc.newRunShared() : runShared;
        boolean[] partial = {false};
        for (int i = MONTHS - 1; i >= 0; i--) {
            YearMonth m = end.minusMonths(i);
            rows.add(row(svc, teamId, m, shared, partial));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", teamId == null ? "org" : "team");
        out.put("team_id", teamId);
        out.put("from", rows.isEmpty() ? null : rows.get(0).month());
        out.put("to", end.toString());
        out.put("metrics", METRICS);
        out.put("availability_target", svc.availabilityTarget());
        List<Map<String, Object>> wire = new ArrayList<>();
        for (Row r : rows) {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("month", r.month());
            w.put("source", r.source());
            for (String k : METRICS) w.put(k, r.values().get(k));
            if (r.alarmsPurged()) w.put("alarms_purged", true);
            wire.add(w);
        }
        out.put("months", wire);
        out.put("quarters", quarters(rows));
        out.put("rows_internal", List.copyOf(rows));
        if (partial[0]) out.put(PARTIAL_KEY, true);
        return out;
    }

    private Row row(ExecutiveSummaryService svc, Long teamId, YearMonth m, Map<String, Object> shared, boolean[] partial) {
        Map<String, Number> v = new LinkedHashMap<>();
        for (String k : METRICS) v.put(k, null);
        ExecutiveSummary snap = null;
        try {
            snap = svc.snapshot(m, teamId);
        } catch (RuntimeException e) {
            partial[0] = true;
            log.warn("Yönetici özeti eğilimi: {} kaydı okunamadı: {}", m, e.toString());
        }
        if (snap != null) {
            fill(v, snap.section(AvailabilitySection.KEY), snap.section(AlarmNoiseSection.KEY),
                    snap.section(RenewalTimelinessSection.KEY), snap.section(TlsGradeSection.KEY),
                    snap.section(DataQualitySection.KEY));
            return new Row(m.toString(), "snapshot", v);
        }
        boolean purged = false;
        try {
            Map<String, SectionResult> live = svc.computeOnly(m, teamId,
                    Set.of(AvailabilitySection.KEY, AlarmNoiseSection.KEY), shared);
            fill(v, live.get(AvailabilitySection.KEY), live.get(AlarmNoiseSection.KEY), null, null, null);
            purged = AlarmNoiseSection.isPurged(live.get(AlarmNoiseSection.KEY));
            for (SectionResult r : live.values()) {
                if (r != null && SectionResult.ERROR.equals(r.status())) partial[0] = true;
            }
        } catch (RuntimeException e) {
            partial[0] = true;
            log.warn("Yönetici özeti eğilimi: {} canlı hesaplanamadı: {}", m, e.toString());
        }
        boolean any = false;
        for (Number n : v.values()) if (n != null) { any = true; break; }
        return new Row(m.toString(), any ? "live" : "none", v, purged);
    }

    static void fill(Map<String, Number> v, SectionResult avail, SectionResult noise, SectionResult renew,
                     SectionResult tls, SectionResult dq) {
        v.put("availability", firstKpi(avail, "org_availability", "team_availability"));
        v.put("alarms", firstKpi(noise, "total_alarms"));
        v.put("mtta", firstKpi(noise, "mtta"));
        v.put("mttr", firstKpi(noise, "mttr"));
        v.put("on_time_pct", firstKpi(renew, "on_time_pct"));
        v.put("tls_top_share", firstKpi(tls, "top_share"));
        v.put("data_quality", firstKpi(dq, "org_score", "team_score"));
    }

    /** Hesaplanamayan (ERROR) ya da verisiz bölümün göstergesi null'dır. */
    static Number firstKpi(SectionResult sec, String... codes) {
        if (sec == null || SectionResult.ERROR.equals(sec.status())) return null;
        for (String c : codes) {
            for (SectionResult.Kpi k : sec.kpis()) {
                if (c.equals(k.code()) && k.value() instanceof Number n) return n;
            }
        }
        return null;
    }

    /**
     * Çeyrekler (takvim çeyreği): alarm toplamı, diğerleri verili ayların ortalaması; her çeyrek kaç ayının verisi
     * olduğunu ({@code months_with_data} / {@code months}) söyler — eksik ay "toplam" diye sunulmaz.
     */
    static List<Map<String, Object>> quarters(List<Row> rows) {
        Map<String, List<Row>> byQ = new LinkedHashMap<>();
        for (Row r : rows) {
            YearMonth m = YearMonth.parse(r.month());
            String q = m.getYear() + "-Q" + ((m.getMonthValue() - 1) / 3 + 1);
            byQ.computeIfAbsent(q, x -> new ArrayList<>()).add(r);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, List<Row>> e : byQ.entrySet()) {
            Map<String, Object> q = new LinkedHashMap<>();
            q.put("quarter", e.getKey());
            q.put("months", e.getValue().size());
            int withData = 0;
            for (Row r : e.getValue()) if (!"none".equals(r.source())) withData++;
            q.put("months_with_data", withData);
            for (String k : METRICS) {
                double sum = 0;
                int n = 0;
                for (Row r : e.getValue()) {
                    Number x = r.values().get(k);
                    if (x != null) { sum += x.doubleValue(); n++; }
                }
                Object val;
                if (n == 0) val = null;
                else if ("alarms".equals(k)) val = n == e.getValue().size() ? (Object) Math.round(sum) : null;
                else val = Math.round(sum / n * 1000d) / 1000d;
                q.put(k, val);
            }
            out.add(q);
        }
        return out;
    }

    /** Bellek temizliği (ay gönderildiğinde ya da testte). */
    public void invalidate() { memo.clear(); }
}
