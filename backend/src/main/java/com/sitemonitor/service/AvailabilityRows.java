package com.sitemonitor.service;

import java.util.Map;

/**
 * Erişilebilirliğe SAYILAN kontrol satırları — tek kaynak (H paketi 2026-11-26, rapor B1 / B2). Saatlik / günlük özet
 * ({@code SchedulerService.upsertSql} / {@code uptimeUpsertSql}) ve kart SLA / trend sorguları ({@code MonitorSparklineService})
 * aynı süzgeci kullanır; üretilen kovalar ve kartlar böylece aynı satırları sayar.
 *
 * <p><b>Neyi çıkarır:</b>
 * <ul>
 *   <li><b>Elle "Şimdi kontrol et" satırı</b> ({@code manual = TRUE}) ve <b>teyit / kurtarma yeniden kontrolü</b>
 *       ({@code recheck = TRUE}): planlı çizelgenin dışındaki ölçümlerdir. Bir kesintide teyit zinciri ve hata ayıklarken
 *       yapılan elle kontroller aynı tabloya ek BAŞARISIZ satır yazar; dahil edilince düşük frekanslı izlemenin aylık
 *       erişilebilirliği gerçekte olduğundan çok düşük çıkıyordu (günde bir CRON'luk sorgu: 29/30 yerine 29/43).</li>
 *   <li><b>ICMP'nin ölçemediği ping satırı</b> ({@code failure_reason = ICMP_UNAVAILABLE}; işaretten önceki eski satırlar
 *       hata metniyle tanınır): hedef hakkında bir şey söylemez — alarm hattı da bunu kesinti saymaz. Paydaya girince ICMP
 *       yetkisi olmayan pod'da her ping izlemesi %0'a yakın görünüyordu.</li>
 * </ul>
 *
 * <p>İşaret kolonları NULL'lanabilir ve yalnız {@code TRUE} yazılır (eski satırlar ve planlı satırlar NULL); dbquery /
 * sentetik / DNS / alan adı bazı satırlarda {@code FALSE} yazar — süzgeç ikisini de "sayılır" kabul eder. İfadeler yalnız
 * KOD sabitidir (dış veri yok); tarih aralığı süzgecinin ardında kalan satır süzgecidir, plan değiştirmez.
 */
public final class AvailabilityRows {

    private AvailabilityRows() {}

    /** Elle tetiklenmemiş satır. */
    static final String NOT_MANUAL = "(manual IS NULL OR manual = FALSE)";
    /** Teyit / kurtarma yeniden kontrolü olmayan satır. */
    static final String NOT_RECHECK = "(recheck IS NULL OR recheck = FALSE)";
    /**
     * ICMP'nin bu pod'da ölçebildiği ping satırı. Hata metni {@code PingCheckerService}'in "kullanılamıyor" dalının yazdığı
     * metnin ASCII öneki — {@code failure_reason} kolonundan (2026-10-05) önceki satırlar da tanınır.
     */
    static final String PING_MEASURED = "(failure_reason IS NULL OR failure_reason <> 'ICMP_UNAVAILABLE')"
            + " AND (error IS NULL OR error NOT LIKE 'ICMP bu ortamda kullan%')";

    private static final String PLANNED = NOT_MANUAL + " AND " + NOT_RECHECK;

    /**
     * Nabız olayının SONUÇ satırı (12. tür, 2026-11-26): SUCCESS / FAIL / MISSED ve {@code ok} dolu — TEK kaynak
     * {@link com.sitemonitor.model.HeartbeatEvent#COUNTED_SQL} ({@code HeartbeatEventRepository.weeklyStatsByMonitor} aynı
     * kuralın JPQL kopyasını okur). START bir sonuç değildir, OVERRUN bir çalışmanın ARA hâlidir (iki kez sayılmasın); {@code ok}
     * null satır sayılmaz: duraklatılmış izlemeye gelen sinyal ve geç sonuçla cevaplanmış dönemin MISSED satırı (inceleme
     * 2026-12-03). Elle / teyit satırı yoktur (pasif tür).
     */
    static final String HEARTBEAT_RESULT = com.sitemonitor.model.HeartbeatEvent.COUNTED_SQL;

    /** Tablo → satır süzgeci (öncü {@code AND} yok). Listede olmayan tablo: her satır sayılır. */
    static final Map<String, String> COUNTED = Map.ofEntries(
            Map.entry("http_checks", PLANNED),
            Map.entry("keyword_results", PLANNED),
            Map.entry("port_checks", PLANNED),
            Map.entry("page_checks", PLANNED),
            Map.entry("uptime_checks", PLANNED),
            Map.entry("ping_checks", PLANNED + " AND " + PING_MEASURED),
            Map.entry("scripted_checks", PLANNED),
            Map.entry("pagespeed_checks", PLANNED),
            Map.entry("dbquery_checks", PLANNED),
            // Nabız: kart "zamanında %"ı ve trendi (MonitorSparklineService) — saatlik / günlük erişilebilirlik özeti YOK
            // (plan Q9: zamanında oranı bir erişilebilirlik ölçüsü değil).
            Map.entry("heartbeat_events", HEARTBEAT_RESULT),
            // DNS teyit / kurtarma yeniden kontrolleri satır yazmaz (yalnız elle kontrol yazar).
            Map.entry("dns_records", NOT_MANUAL),
            // Alan adı kaydının erişilebilirlik özeti / kart SLA'sı yok — tutarlılık için (gelecekte bir okuyucu çıkarsa).
            Map.entry("domain_checks", NOT_MANUAL));

    /** Tablonun satır süzgeci, öncü {@code " AND "} ile; süzgeç yoksa boş dizi. */
    public static String andCounted(String table) {
        String expr = COUNTED.get(table);
        return expr == null ? "" : " AND (" + expr + ")";
    }

    /** Tablonun satır süzgeci (öncü AND yok) ya da null. */
    public static String counted(String table) {
        return COUNTED.get(table);
    }

    // ── R1 (2026-12-03): planlı bakım erişilebilirlikten düşülür (ayar site.monitor.availability.exclude-maintenance) ──

    /**
     * Bakım işareti kolonu — tablo → kolon. Sekiz izleme-kimlikli tür + DNS kontrol anında {@code in_maintenance} yazar
     * (yalnız TRUE; {@code SchedulerService.maintenanceMark}). Durum İzleme ({@code uptime_checks.maintenance}) bakımı
     * AYARDAN BAĞIMSIZ her zaman dışlar (önceden beri böyle; özet SQL'i satırı hiç saymaz) — burada yalnız kart / rapor
     * okuyucularının ortak kuralı için listelenir. Listede olmayan tablonun bakım işareti yoktur.
     */
    static final Map<String, String> MAINT_COL = Map.ofEntries(
            Map.entry("http_checks", "in_maintenance"),
            Map.entry("keyword_results", "in_maintenance"),
            Map.entry("port_checks", "in_maintenance"),
            Map.entry("ping_checks", "in_maintenance"),
            Map.entry("page_checks", "in_maintenance"),
            Map.entry("scripted_checks", "in_maintenance"),
            Map.entry("pagespeed_checks", "in_maintenance"),
            Map.entry("dbquery_checks", "in_maintenance"),
            Map.entry("dns_records", "in_maintenance"),
            Map.entry("uptime_checks", "maintenance"));

    /** Tablonun bakım işareti kolonu ya da null. */
    public static String maintenanceColumn(String table) {
        return MAINT_COL.get(table);
    }

    /** "Bu satır bakımda değil" ifadesi (öncü AND yok) ya da işaretsiz tabloda null. */
    public static String notInMaintenance(String table) {
        String c = MAINT_COL.get(table);
        return c == null ? null : "(" + c + " IS NULL OR " + c + " = FALSE)";
    }

    /** "Bu satır bakımdaydı" ifadesi ya da işaretsiz tabloda null (CASE içinde kullanılır). */
    public static String inMaintenance(String table) {
        String c = MAINT_COL.get(table);
        return c == null ? null : c + " = TRUE";
    }

    /**
     * Sayılan satır süzgeci + (ayar açıkken) bakım dışı süzgeci, öncü {@code " AND "} ile. {@code excludeMaintenance=false}
     * → {@link #andCounted(String)} ile BİREBİR aynı dizi (ayar kapalı = bugünkü sorgu).
     */
    public static String andCounted(String table, boolean excludeMaintenance) {
        String base = andCounted(table);
        if (!excludeMaintenance) return base;
        String nm = notInMaintenance(table);
        return nm == null ? base : base + " AND " + nm;
    }
}
