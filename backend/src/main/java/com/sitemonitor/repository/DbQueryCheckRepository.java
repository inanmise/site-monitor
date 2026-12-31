package com.sitemonitor.repository;

import com.sitemonitor.model.DbQueryCheck;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface DbQueryCheckRepository extends JpaRepository<DbQueryCheck, Long> {

    @Query("SELECT c FROM DbQueryCheck c WHERE c.monitorId IN (:id, :id) ORDER BY c.monitorId DESC, c.checkedAt DESC LIMIT 1")
    Optional<DbQueryCheck> findTopByMonitorIdOrderByCheckedAtDesc(@Param("id") Long monitorId);

    /**
     * Değişim kuralının tabanları (2026-10-31 inceleme Y1): son İKİ zamanlanmış ve sorgusu çalışmış satır, yeniden yeniye.
     * [0] = zamanlanmış çalıştırmanın tabanı; [1] = son zamanlanmış çalıştırmanın KULLANDIĞI taban — teyit / kurtarma
     * yeniden kontrolü ve elle "Şimdi kontrol et" onu okur (aksi hâlde ihlal eden satırın kendisiyle kıyaslanıp "değişim
     * yok" görünürdü). Elle ve yeniden kontrol satırları bant dışıdır.
     */
    @Query("SELECT c FROM DbQueryCheck c WHERE c.monitorId IN (:id, :id) AND c.ok = true "
         + "AND (c.manual IS NULL OR c.manual = false) AND (c.recheck IS NULL OR c.recheck = false) "
         + "ORDER BY c.monitorId DESC, c.checkedAt DESC, c.id DESC LIMIT 2")
    List<DbQueryCheck> findRecentScheduledOk(@Param("id") Long monitorId);

    /**
     * Son ZAMANLANMIŞ satır (sorgusu çalışmış ya da çalışamamış; elle / yeniden kontrol hariç) — elle kontrolün değişim
     * tabanında "tetikleyen" (2026-10-31 ikinci tur O-2) ve CRON planı sıfırlanınca geri bakışın tabanı (D-1: o tetik
     * zaten koştuysa yeniden koşmasın).
     */
    @Query("SELECT c FROM DbQueryCheck c WHERE c.monitorId IN (:id, :id) "
         + "AND (c.manual IS NULL OR c.manual = false) AND (c.recheck IS NULL OR c.recheck = false) "
         + "ORDER BY c.monitorId DESC, c.checkedAt DESC, c.id DESC LIMIT 1")
    Optional<DbQueryCheck> findLatestScheduled(@Param("id") Long monitorId);

    /**
     * Çapadan (zinciri başlatan satır: {@code at} + {@code beforeId}) ÖNCEKİ en yeni zamanlanmış ok satırı — teyit /
     * kurtarmanın değişim tabanı zincir boyunca sabit kalsın (2026-10-31 ikinci tur O-2). Aynı saniyedeki satırlar
     * kimlikle ayrılır; kimlik bilinmiyorsa {@code beforeId} = -1 (yalnız daha önceki saniyeler).
     */
    @Query("SELECT c FROM DbQueryCheck c WHERE c.monitorId IN (:id, :id) AND c.ok = true "
         + "AND (c.manual IS NULL OR c.manual = false) AND (c.recheck IS NULL OR c.recheck = false) "
         + "AND (c.checkedAt < :at OR (c.checkedAt = :at AND c.id < :beforeId)) "
         + "ORDER BY c.monitorId DESC, c.checkedAt DESC, c.id DESC LIMIT 1")
    Optional<DbQueryCheck> findScheduledOkBefore(@Param("id") Long monitorId, @Param("at") String at,
                                                 @Param("beforeId") Long beforeId);

    /**
     * Çapadan ÖNCEKİ en yeni zamanlanmış satır (sorgusu çalışmış ya da çalışamamış) — V-C {@code :last_run} yer tutucusu
     * teyit / kurtarma yeniden kontrolünde zincir boyunca sabit kalsın. Kural {@link #findScheduledOkBefore} ile aynı.
     */
    @Query("SELECT c FROM DbQueryCheck c WHERE c.monitorId IN (:id, :id) "
         + "AND (c.manual IS NULL OR c.manual = false) AND (c.recheck IS NULL OR c.recheck = false) "
         + "AND (c.checkedAt < :at OR (c.checkedAt = :at AND c.id < :beforeId)) "
         + "ORDER BY c.monitorId DESC, c.checkedAt DESC, c.id DESC LIMIT 1")
    Optional<DbQueryCheck> findScheduledBefore(@Param("id") Long monitorId, @Param("at") String at,
                                               @Param("beforeId") Long beforeId);

    /**
     * Mevsimsel değişim tabanı adayları (r177): {@code [from, to]} aralığındaki zamanlanmış ve sorgusu çalışmış satırlar (en çok
     * 50, zamana göre) — elle ve yeniden kontrol satırları bant dışıdır.
     */
    @Query("SELECT c FROM DbQueryCheck c WHERE c.monitorId IN (:id, :id) AND c.ok = true "
         + "AND (c.manual IS NULL OR c.manual = false) AND (c.recheck IS NULL OR c.recheck = false) "
         + "AND c.checkedAt >= :from AND " + MonitorIndexSort.UNTIL_C + " ORDER BY c.monitorId ASC, c.checkedAt ASC, c.id ASC LIMIT 50")
    List<DbQueryCheck> findScheduledOkBetween(@Param("id") Long monitorId, @Param("from") String from, @Param("to") String to);

    /** Eşik denemesi sayfa sorgusunun deyim zaman aşımı (ms) — tek sayfa uzun sürerse deneme kısmi biter. */
    String BACKTEST_PAGE_TIMEOUT_MS = "5000";
    /** Eşik denemesinde ilk sayfanın üst sınırı ("üst sınır yok"). */
    String BACKTEST_NO_UPPER = "9999-12-31T23:59:59";

    /**
     * Geriye dönük eşik denemesi (r177; kapı incelemesi 2026-11-15): zamanlanmış satırların hafif izdüşümü — {@code [id,
     * checkedAt, ok, status, sqlHash, ruleResultsJson]}, YENİDEN ESKİYE, {@code checkedAt <= :upper} anahtar sayfalı (aynı
     * saniyedeki satırlar: çağıran sayfanın sondaki aynı anlı satırlarını bırakır, sonraki sayfa o andan başlar).
     *
     * <p>Plan: tek izleme kuralı ({@code monitorId IN (:id, :id)} + {@code ORDER BY monitorId DESC, checkedAt DESC}) →
     * {@code (monitor_id, checked_at)} dizininden geri tarama + LIMIT, sıralama yok. Eski {@code id > :afterId ORDER BY id}
     * birincil anahtarı tarayıp başka izlemelerin satırlarını süzüyordu (ilk sayfa 3,7 sn). Üst sınır BİLEREK düz
     * {@code <=} (UNTIL_C değil): anahtar sınırı GENEL planda da dizin koşulu kalmalı — UNTIL biçiminin VEYA'sı orada süzgeç
     * olur ve her sayfa en yeni satırdan başlayıp öncekileri yeniden okurdu (sayfa sayısının karesi). Genel plan
     * {@code DbQueryBacktestPostgresTest} ile denetlenir. Okuma yeniden eskiye: süre / bellek bütçesi bitince EN YENİ
     * çalıştırmalar değerlendirilmiş olur (çağıran satırları {@code (checked_at, id)} sırasına dizip besler — aynı saniyedeki
     * satırların sorgu sırası belirsizdir). Satır verisi yok.</p>
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = BACKTEST_PAGE_TIMEOUT_MS))
    @Query("SELECT c.id, c.checkedAt, c.ok, c.status, c.sqlHash, c.ruleResultsJson FROM DbQueryCheck c "
         + "WHERE c.monitorId IN (:id, :id) AND c.checkedAt >= :from AND c.checkedAt <= :upper "
         + "AND (c.manual IS NULL OR c.manual = false) AND (c.recheck IS NULL OR c.recheck = false) "
         + "ORDER BY c.monitorId DESC, c.checkedAt DESC LIMIT :limit")
    List<Object[]> backtestPageDesc(@Param("id") Long monitorId, @Param("from") String from, @Param("upper") String upper,
                                    @Param("limit") int limit);

    /**
     * Eşik denemesi (dbq2 inceleme D1): pencere başından ({@code before}) ÖNCEKİ zamanlanmış, sorgusu çalışmış satırların
     * anları, yeniden eskiye — sayfa boyutu = akıllı kuralların canlıda okuduğu çalıştırma sayısı (geri bakış ZAMANLA değil
     * çalıştırma SAYISIYLA, canlıyla aynı taban).
     */
    @Query("SELECT c.checkedAt FROM DbQueryCheck c WHERE c.monitorId IN (:id, :id) AND c.ok = true "
         + "AND (c.manual IS NULL OR c.manual = false) AND (c.recheck IS NULL OR c.recheck = false) "
         + "AND c.checkedAt < :before ORDER BY c.monitorId DESC, c.checkedAt DESC, c.id DESC")
    List<String> backtestRunsBefore(@Param("id") Long monitorId, @Param("before") String before, Pageable page);

    // Kontrol geçmişi: sunucu tarafı sayfalı aralık + "sorunlu" süzgeci (status <> 'OK' = ihlal ya da hata)
    default Page<DbQueryCheck> findByMonitorIdAndCheckedAtBetween(Long monitorId, String from, String to, Pageable p) {
        return historyPage(monitorId, from, to, MonitorIndexSort.leading(p, "monitorId"));
    }
    @Query(value = "SELECT c FROM DbQueryCheck c WHERE c.monitorId IN (:id, :id) "
         + "AND c.checkedAt >= :from AND " + MonitorIndexSort.UNTIL_C,
           countQuery = "SELECT COUNT(c.monitorId) FROM DbQueryCheck c WHERE c.monitorId = :id "
         + "AND c.checkedAt >= :from AND c.checkedAt <= :to")
    Page<DbQueryCheck> historyPage(@Param("id") Long id, @Param("from") String from, @Param("to") String to, Pageable p);
    default Page<DbQueryCheck> findByMonitorIdAndStatusNotAndCheckedAtBetween(Long monitorId, String status, String from, String to, Pageable p) {
        return historyStatusNotPage(monitorId, status, from, to, MonitorIndexSort.leading(p, "monitorId"));
    }
    @Query(value = "SELECT c FROM DbQueryCheck c WHERE c.monitorId IN (:id, :id) AND c.status <> :status "
         + "AND c.checkedAt >= :from AND " + MonitorIndexSort.UNTIL_C,
           countQuery = "SELECT COUNT(c.monitorId) FROM DbQueryCheck c WHERE c.monitorId = :id AND c.status <> :status "
         + "AND c.checkedAt >= :from AND c.checkedAt <= :to")
    Page<DbQueryCheck> historyStatusNotPage(@Param("id") Long id, @Param("status") String status, @Param("from") String from, @Param("to") String to, Pageable p);
    default Page<DbQueryCheck> findByMonitorIdAndOkFalseAndCheckedAtBetween(Long monitorId, String from, String to, Pageable p) {
        return historyFailedPage(monitorId, from, to, MonitorIndexSort.leading(p, "monitorId"));
    }
    @Query(value = "SELECT c FROM DbQueryCheck c WHERE c.monitorId IN (:id, :id) AND c.ok = false "
         + "AND c.checkedAt >= :from AND " + MonitorIndexSort.UNTIL_C,
           countQuery = "SELECT COUNT(c.monitorId) FROM DbQueryCheck c WHERE c.monitorId = :id AND c.ok = false "
         + "AND c.checkedAt >= :from AND c.checkedAt <= :to")
    Page<DbQueryCheck> historyFailedPage(@Param("id") Long id, @Param("from") String from, @Param("to") String to, Pageable p);
    @Query("SELECT COUNT(c.monitorId) FROM DbQueryCheck c WHERE c.monitorId = :id AND c.checkedAt >= :from AND c.checkedAt <= :to")
    long countByMonitorIdAndCheckedAtBetween(@Param("id") Long monitorId, @Param("from") String from, @Param("to") String to);
    @Query("SELECT COUNT(c.monitorId) FROM DbQueryCheck c WHERE c.monitorId = :id AND c.status <> :status AND c.checkedAt >= :from AND c.checkedAt <= :to")
    long countByMonitorIdAndStatusNotAndCheckedAtBetween(@Param("id") Long monitorId, @Param("status") String status, @Param("from") String from, @Param("to") String to);
    @Query("SELECT COUNT(c.monitorId) FROM DbQueryCheck c WHERE c.monitorId = :id AND c.ok = false AND c.checkedAt >= :from AND c.checkedAt <= :to")
    long countByMonitorIdAndOkFalseAndCheckedAtBetween(@Param("id") Long monitorId, @Param("from") String from, @Param("to") String to);
    long countByMonitorIdAndCheckedAtGreaterThanEqual(Long monitorId, String since);
    long countByMonitorIdAndOkFalseAndCheckedAtGreaterThanEqual(Long monitorId, String since);

    /** Her izleme için en güncel çalıştırma — tek toplu sorgu (N+1 önleme). */
    @Query(value = "SELECT c.* FROM dbquery_monitors m CROSS JOIN LATERAL "
         + "(SELECT * FROM dbquery_checks r WHERE r.monitor_id = m.id AND r.checked_at = "
         + "(SELECT MAX(x.checked_at) FROM dbquery_checks x WHERE x.monitor_id = m.id) ORDER BY r.id DESC LIMIT 1) c",
           nativeQuery = true)
    List<DbQueryCheck> findLatestPerMonitor();

    /** Grafik serisi: [checkedAt, durationMs, rowCount, metricValue, ok, status]. */
    @Query("SELECT r.checkedAt, r.durationMs, r.rowCount, r.metricValue, r.ok, r.status FROM DbQueryCheck r "
         + "WHERE r.monitorId IN (:id, :id) AND r.checkedAt >= :from AND " + MonitorIndexSort.UNTIL_R + " "
         + "ORDER BY r.monitorId DESC, r.checkedAt DESC LIMIT :limit")
    List<Object[]> seriesRaw(@Param("id") Long id, @Param("from") String from,
                             @Param("to") String to, @Param("limit") int limit);

    /** Yoğunluk şeridi: [bucketKey, toplam, sorunlu] — substr önek kovası (dakika 16 / saat 13 / gün 10). */
    @Query(value = "SELECT t.bucket, COUNT(*), SUM(t.fail) FROM ("
         + "  SELECT substr(c.checked_at,1,:len) AS bucket, "
         + "         CASE WHEN c.status <> 'OK' OR c.ok = false THEN 1 ELSE 0 END AS fail "
         + "    FROM dbquery_checks c WHERE c.monitor_id = :id "
         + "     AND c.checked_at >= :from AND c.checked_at <= :to"
         + ") t GROUP BY t.bucket ORDER BY t.bucket", nativeQuery = true)
    List<Object[]> historyHistogram(@Param("id") Long id, @Param("from") String from,
                                    @Param("to") String to, @Param("len") int len);

    /** Saklama şeffaflığı: elde TUTULAN en eski ve en yeni kayıt ([min, max]). */
    @Query("SELECT MIN(c.checkedAt), MAX(c.checkedAt) FROM DbQueryCheck c WHERE c.monitorId = :id")
    List<Object[]> historyBounds(@Param("id") Long id);

    /** Haftalık izleme özeti: [monitorId, toplam, BAŞARILI (ok), ort_süre_ms, ÖLÇÜMLÜ_satır]. */
    @Query("SELECT r.monitorId, COUNT(r), SUM(CASE WHEN r.ok = true THEN 1L ELSE 0L END), AVG(r.durationMs), "
         + "SUM(CASE WHEN r.durationMs IS NOT NULL THEN 1L ELSE 0L END) "
         + "FROM DbQueryCheck r WHERE r.monitorId IN :ids AND r.checkedAt >= :from AND r.checkedAt <= :to "
         + "GROUP BY r.monitorId")
    List<Object[]> weeklyStatsByMonitor(@Param("ids") java.util.Collection<Long> ids,
                                        @Param("from") String from, @Param("to") String to);

    // ── dbq2 (2026-11-05): bağlantı sağlığı, değer eğilimi, alarm postası geçmişi ─────────────────────────────────────

    /**
     * Bağlantı sağlık kartı: verilen izlemelerin SON çalıştırma durumu — {@code [monitorId, status]} (hiç çalışmamışsa
     * status null). Yalnız ZAMANLANMIŞ çalıştırmalar (elle / teyit satırı "son durum" değildir — dbq2 inceleme D4).
     * SELECT listesinde ilişkili alt sorgu: izleme başına tek dizin araması
     * ({@code idx_dbqc_monitor_checked}), H2 ve PostgreSQL'de aynı (H2 {@code LATERAL} tanımaz).
     */
    @Query(value = "SELECT m.id, (SELECT r.status FROM dbquery_checks r WHERE r.monitor_id = m.id "
         + "AND (r.manual IS NULL OR r.manual = FALSE) AND (r.recheck IS NULL OR r.recheck = FALSE) "
         + "ORDER BY r.checked_at DESC, r.id DESC LIMIT 1) FROM dbquery_monitors m "
         + "WHERE m.id IN (:ids)", nativeQuery = true)
    List<Object[]> latestStatusFor(@Param("ids") java.util.Collection<Long> ids);

    /**
     * Bağlantı sağlık kartı: {@code since}'ten bu yana TÜM çalıştırmalar — {@code [toplam, bağlantı sınıfı başarısız,
     * ort. süre ms, diğer başarısız]}. Bağlantı sınıfı = {@code codes} (ulaşılamadı, DNS, zaman aşımı, kimlik, sürücü,
     * engellendi); SQL hatası / güvenlik reddi / parola çözülemedi bağlantı sağlamken olur → "diğer" (dbq2 inceleme D4).
     */
    @Query("SELECT COUNT(c), SUM(CASE WHEN c.ok = false AND c.failureReason IN :codes THEN 1L ELSE 0L END), AVG(c.durationMs), "
         + "SUM(CASE WHEN c.ok = false AND (c.failureReason IS NULL OR c.failureReason NOT IN :codes) THEN 1L ELSE 0L END) "
         + "FROM DbQueryCheck c WHERE c.monitorId IN :ids AND c.checkedAt >= :since")
    List<Object[]> connectionRunStats(@Param("ids") java.util.Collection<Long> ids, @Param("since") String since,
                                      @Param("codes") java.util.Collection<String> codes);

    /**
     * Bağlantının son kullanım hatasının KODU: sağlık kolonundaki zaman ({@code last_error_at}) çalıştırma satırının
     * {@code checked_at}'iyle aynıdır — dizinli eşitlik ({@code monitor_id, checked_at}), tarama yok.
     */
    @Query("SELECT c.failureReason FROM DbQueryCheck c WHERE c.monitorId IN :ids AND c.checkedAt = :at AND c.ok = false")
    List<String> failureReasonsAt(@Param("ids") java.util.Collection<Long> ids, @Param("at") String at);

    /**
     * Kart değer eğilimi: {@code [monitorId, saat kovası (yyyy-MM-ddTHH, UTC), ortalama metric_value]} — {@code from}'dan bu
     * yana ZAMANLANMIŞ (elle / yeniden kontrol değil) ve sorgusu çalışmış satırlar; görünen izlemeler için TEK gruplama.
     * Kova sütunu türetilmiş tabloda adlandırılır (H2 {@code GROUP BY 1, 2}'yi reddeder).
     */
    @Query(value = "SELECT t.monitor_id, t.bucket, AVG(t.v) FROM ("
         + "  SELECT c.monitor_id AS monitor_id, substr(c.checked_at,1,13) AS bucket, c.metric_value AS v "
         + "    FROM dbquery_checks c WHERE c.monitor_id IN (:ids) AND c.checked_at >= :from "
         + "     AND c.ok = true AND c.metric_value IS NOT NULL "
         + "     AND (c.manual IS NULL OR c.manual = false) AND (c.recheck IS NULL OR c.recheck = false)"
         + ") t GROUP BY t.monitor_id, t.bucket", nativeQuery = true)
    // İstek iş parçacığında okunur — sorgu 3 sn'de kesilir (dbq2 inceleme D7; çağıran bayat değeri gösterir)
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = "3000"))
    List<Object[]> valueTrendBuckets(@Param("ids") java.util.Collection<Long> ids, @Param("from") String from);

    /**
     * Alarm postasının "son değerler" / "kaç çalıştırmadır" bölümü: son ZAMANLANMIŞ çalıştırmalar, yeniden eskiye —
     * {@code [checkedAt, status, metricValue, ok, breachLevel, failureReason, slow, sqlHash]}. Satır VERİSİ yok (kontrol
     * satırında hiç yok); {@code sqlHash} seriyi sorgu değişiminde kesmek için (dbq2 inceleme D9).
     */
    @Query("SELECT c.checkedAt, c.status, c.metricValue, c.ok, c.breachLevel, c.failureReason, c.slow, c.sqlHash FROM DbQueryCheck c "
         + "WHERE c.monitorId IN (:id, :id) AND (c.manual IS NULL OR c.manual = false) AND (c.recheck IS NULL OR c.recheck = false) "
         + "ORDER BY c.monitorId DESC, c.checkedAt DESC, c.id DESC LIMIT :limit")
    List<Object[]> recentScheduledSummary(@Param("id") Long monitorId, @Param("limit") int limit);

    /**
     * İzleme silinince çalıştırma geçmişini de temizle — TOPLU silme (kapı incelemesi 2026-11-15): türetilmiş {@code deleteBy…} her satırı varlık olarak yükleyip tek tek siler
     * (on binlerce satır, TEXT kolonlarıyla, istek işleminde); tek {@code DELETE} deyimi. Kapı
     * {@code CheckRepositoryBulkDeleteGateTest}.
     */
    @Transactional
    @Modifying
    @Query("DELETE FROM DbQueryCheck c WHERE c.monitorId = :id")
    int deleteByMonitorId(@Param("id") Long monitorId);
}
