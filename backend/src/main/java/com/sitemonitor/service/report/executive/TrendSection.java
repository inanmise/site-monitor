package com.sitemonitor.service.report.executive;

import org.springframework.stereotype.Component;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.sitemonitor.service.report.executive.SectionResult.*;

/**
 * Bölüm: 12 aylık eğilim + çeyrekler (R2, 2026-12-10). Kaynak {@link ExecutiveTrendService}: gönderilmiş ayın kaydı,
 * yoksa erişilebilirlik ve alarm sayıları canlı; veri yoksa "veri yok" (asla 0). İsteğe bağlı bölümdür
 * ({@link ExecutiveSummaryService#OPTIONAL_SECTION_KEYS}): hesaplanamazsa zamanlanmış gönderimi durdurmaz.
 */
@Component
public class TrendSection implements ExecutiveSummarySection {

    public static final String KEY = "trend";
    static final int ORDER = 80;
    static final String TITLE = "12 aylık eğilim";

    private final ExecutiveTrendService trendService;

    public TrendSection(ExecutiveTrendService trendService) {
        this.trendService = trendService;
    }

    @Override public String key() { return KEY; }
    @Override public int order() { return ORDER; }
    @Override public String title() { return TITLE; }

    @Override
    public SectionResult compute(ExecutiveSummaryContext ctx) {
        // Koşunun paylaşılan haritası (2026-12-24): kurum + takımlar aynı koşuda ayların kurum geneli ham verisini bir kez okur
        List<ExecutiveTrendService.Row> rows = trendService.rows(ctx.scopeTeamId(), ctx.month(), ctx.sharedMap());
        return evaluate(ctx.month(), rows, ctx.teamScoped());
    }

    static SectionResult evaluate(YearMonth month, List<ExecutiveTrendService.Row> rows) {
        return evaluate(month, rows, false);
    }

    static SectionResult evaluate(YearMonth month, List<ExecutiveTrendService.Row> rows, boolean team) {
        SectionResult.Builder b = SectionResult.builder(KEY, ORDER, TITLE).headlineKpi("months_with_data");
        int withData = 0;
        Double firstAvail = null, lastAvail = null;
        String firstMonth = null;
        long alarmSum = 0;
        int alarmMonths = 0;
        int purgedMonths = 0;
        List<Map<String, Object>> table = new ArrayList<>();
        for (ExecutiveTrendService.Row r : rows) {
            if (!"none".equals(r.source())) withData++;
            Number a = r.values().get("availability");
            if (a != null) {
                if (firstAvail == null) { firstAvail = a.doubleValue(); firstMonth = r.month(); }
                lastAvail = a.doubleValue();
            }
            if (r.alarmsPurged()) purgedMonths++;
            Number al = r.values().get("alarms");
            if (al != null) { alarmSum += al.longValue(); alarmMonths++; }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("month", r.month());
            for (String k : ExecutiveTrendService.METRICS) row.put(k, r.values().get(k));
            row.put("source", r.source());
            row.put("state", "none".equals(r.source()) ? T_NEUTRAL : T_INFO);
            table.add(row);
        }
        if (withData == 0) {
            b.status(NO_DATA).verdict("NO_DATA", T_NEUTRAL, "Son 12 ay için gösterilecek veri yok.");
        } else if (firstAvail != null && lastAvail != null && !firstMonth.equals(month.toString())) {
            double diff = lastAvail - firstAvail;
            String dir = Math.abs(diff) < 0.005 ? "FLAT" : diff > 0 ? "UP" : "DOWN";
            String text = "Erişilebilirlik " + ExecFormat.monthOf(firstMonth) + " ayında " + ExecFormat.pct(firstAvail, 3)
                    + ", bu ay " + ExecFormat.pct(lastAvail, 3);
            Param from = new Param(firstMonth, "month");
            if ("UP".equals(dir)) {
                b.status(OK).verdict("AVAILABILITY_UP", T_OK, text + " — iyileşme.", from, pct(firstAvail), pct(lastAvail));
            } else if ("DOWN".equals(dir)) {
                b.status(OK).verdict("AVAILABILITY_DOWN", T_WARN, text + " — düşüş.", from, pct(firstAvail), pct(lastAvail));
            } else {
                b.status(OK).verdict("AVAILABILITY_FLAT", T_OK, text + " — yatay.", from, pct(firstAvail), pct(lastAvail));
            }
        } else {
            b.status(OK).verdict("SUMMARY", T_INFO, withData + " ayın verisi var.", withData);
        }
        b.kpi(new Kpi("months_with_data", "Verisi olan ay", withData, "int", T_NEUTRAL, "son 12 ay", List.of(),
                null, null, null));
        b.kpi(new Kpi("alarms_12m", "Açılan alarm (12 ay)", alarmMonths == 0 ? null : alarmSum, "int", T_NEUTRAL,
                "verisi olan ayların toplamı", List.of(), null, null, null));
        b.table(new Table("months", "Aylar", List.of(
                new Column("month", "Ay", "month"),
                new Column("availability", "Erişilebilirlik", "pct"),
                new Column("alarms", "Alarm", "int"),
                new Column("mtta", "MTTA", "minutes"),
                new Column("mttr", "MTTR", "minutes"),
                new Column("on_time_pct", "Zamanında yenileme", "pct"),
                new Column("tls_top_share", "TLS A / A+", "pct"),
                new Column("data_quality", "Veri kalitesi", "int"),
                new Column("source", "Kaynak", "trend_source")), table, table.size(), "Veri yok."));
        List<Map<String, Object>> qs = new ArrayList<>();
        for (Map<String, Object> q : ExecutiveTrendService.quarters(rows)) {
            Map<String, Object> row = new LinkedHashMap<>(q);
            row.put("coverage", q.get("months_with_data") + " / " + q.get("months"));
            qs.add(row);
        }
        b.table(new Table("quarters", "Çeyrekler", List.of(
                new Column("quarter", "Çeyrek", "text"),
                new Column("coverage", "Verili ay", "text"),
                new Column("availability", "Erişilebilirlik (ay ort.)", "pct"),
                new Column("alarms", "Alarm (toplam)", "int"),
                new Column("mttr", "MTTR (ay ort.)", "minutes"),
                new Column("on_time_pct", "Zamanında yenileme (ay ort.)", "pct")), qs, qs.size(), "Veri yok."));
        b.note("SOURCES", "Gönderilmiş ayın değeri o ayın raporundan okunur; raporu olmayan ayda erişilebilirlik ve alarm "
                + "sayıları canlı hesaplanır, yenileme, TLS ve veri kalitesi yalnız rapordan gelir. Boş hücre veri yok demektir.");
        b.note("QUARTER_AVERAGE", "Çeyrek erişilebilirliği ayların ortalamasıdır (ölçüm ağırlıklı değildir); alarm toplamı "
                + "yalnız çeyreğin bütün aylarının verisi varsa verilir.");
        if (purgedMonths > 0) {
            b.note("ALARMS_RETENTION", purgedMonths + " ayın alarm kayıtları saklama süresi dolduğu için silindi; o aylarda "
                    + "alarm, MTTA ve MTTR boş gösterilir (sıfır değil).", purgedMonths);
        }
        if (team) b.note("TEAM_SCOPE", "Takımın 12 aylık eğilimi: her ay takımın kendi raporundan ya da takım "
                + "kapsamıyla canlı hesaplanır.");
        return b.build();
    }
}
