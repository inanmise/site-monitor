package com.sitemonitor.repository;

import com.sitemonitor.model.HeartbeatEvent;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

/**
 * Nabız olayları (ekle-yalnız seri). Tek izleme sorguları proje kuralıyla ({@code monitorId IN (:id, :id) … ORDER BY
 * monitorId DESC, receivedAt DESC}) {@code idx_hbe_mon_recv (monitor_id, received_at)} dizininden okunur; üst sınır
 * {@link #UNTIL_E} biçimindedir ({@code MonitorIndexSort.UNTIL_*} emsali: genel planda aralık çifti sayılmaz).
 */
public interface HeartbeatEventRepository extends JpaRepository<HeartbeatEvent, Long> {

    /** Üst sınır, takma ad {@code e} — {@code MonitorIndexSort.UNTIL_C}'nin {@code receivedAt} karşılığı. */
    String UNTIL_E = "(e.receivedAt <= :to OR (CAST(:to AS String) IS NULL AND e.receivedAt <> e.receivedAt))";

    /** Sinyal (sonuç) türleri: geçmişin "sorunlu" süzgeci ve sayaçları. */
    String PROBLEM = "(e.signal IN ('FAIL', 'MISSED', 'OVERRUN') OR e.late = true)";

    boolean existsByDedupeKey(String dedupeKey);

    /**
     * İzleme başına SON SONUÇ olayı (START hariç) — tek toplu sorgu, MAX biçimi ({@code LatestPerMonitorQueryGateTest}
     * kuralı: MAX bileşik dizinde yalnız-dizin okuması, aynı saniyede büyük kimlik).
     */
    @Query(value = "SELECT c.* FROM heartbeat_monitors m CROSS JOIN LATERAL "
         + "(SELECT * FROM heartbeat_events r WHERE r.monitor_id = m.id AND r.ok IS NOT NULL AND r.received_at = "
         + "(SELECT MAX(x.received_at) FROM heartbeat_events x WHERE x.monitor_id = m.id AND x.ok IS NOT NULL) "
         + "ORDER BY r.id DESC LIMIT 1) c", nativeQuery = true)
    List<HeartbeatEvent> findLatestTerminalPerMonitor();

    /** Genel ping yolunun izleme başına sınırı: son {@code since}'ten bu yana bu izlemenin olay sayısı (ek yazım yok). */
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout",
            value = HeartbeatMonitorRepository.PING_QUERY_TIMEOUT_MS))
    @Query("SELECT COUNT(e.monitorId) FROM HeartbeatEvent e WHERE e.monitorId = :id AND e.receivedAt >= :since "
         + "AND e.signal IN ('SUCCESS', 'FAIL', 'START')")
    long countPingsSince(@Param("id") Long monitorId, @Param("since") String sinceIso);

    /**
     * Aynı (izleme, sinyal, run_id) olan EN SON olay, {@code from}'dan bu yana — tekrar gönderim tespiti ve START eşlemesi
     * (inceleme 2026-12-03: tekillik anahtarı artık çalışmanın dönemini taşır, anahtarla bulunamaz). Pencere çağıranın
     * (yarım periyot / eşleme penceresi); {@code idx_hbe_mon_recv} aralığından okunur, en çok bir satır.
     */
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout",
            value = HeartbeatMonitorRepository.PING_QUERY_TIMEOUT_MS))
    @Query("SELECT e FROM HeartbeatEvent e WHERE e.monitorId IN (:id, :id) AND e.receivedAt >= :from "
         + "AND e.signal = :signal AND e.runId = :runId ORDER BY e.monitorId DESC, e.receivedAt DESC, e.id DESC LIMIT 1")
    List<HeartbeatEvent> latestRunSignal(@Param("id") Long monitorId, @Param("signal") String signal,
                                         @Param("runId") String runId, @Param("from") String fromIso);

    /** Verilen tekillik anahtarlarından KAYITLI olanlar (kaçırılan dönem satırları — tek sorgu, tekil dizin). */
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout",
            value = HeartbeatMonitorRepository.SWEEP_QUERY_TIMEOUT_MS))
    @Query("SELECT e.dedupeKey FROM HeartbeatEvent e WHERE e.dedupeKey IN :keys")
    List<String> existingDedupeKeys(@Param("keys") Collection<String> keys);

    /**
     * Geç bir sonuç (SUCCESS / FAIL) bir dönemi cevapladı: o vadenin MISSED satırı artık sonuç SAYILMAZ ({@code ok = NULL})
     * — dönem geç sonuçla bir kez sayılır (inceleme 2026-12-03). Satır geçmişte kalır (zaman çizelgesi zaten cevaplanmış
     * vadenin MISSED yuvasını atlar).
     */
    @Transactional
    @Modifying
    @Query(value = "UPDATE heartbeat_events SET ok = NULL WHERE dedupe_key = :key AND ok = FALSE", nativeQuery = true)
    int clearMissedResult(@Param("key") String missKey);

    /**
     * Küme genelinde son GELEN sinyal (SUCCESS / FAIL / START; süpürmenin MISSED / OVERRUN satırları sayılmaz) — alım
     * sessizliği koruması. {@code idx_hbe_received_at} geri taraması.
     */
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout",
            value = HeartbeatMonitorRepository.SWEEP_QUERY_TIMEOUT_MS))
    @Query("SELECT MAX(e.receivedAt) FROM HeartbeatEvent e WHERE e.signal IN ('SUCCESS', 'FAIL', 'START')")
    String lastPingAt();

    // ── Kontrol geçmişi (sayfalı aralık + "sorunlu" süzgeci) ─────────────────

    /** Sayfalama sırası: çağıranın sırası yok sayılır (CheckHistoryService "checkedAt" sıralar) — anahtar + receivedAt. */
    static Pageable historyPageable(Pageable p) {
        Sort.Direction dir = Sort.Direction.DESC;
        if (p != null && p.getSort().isSorted()) dir = p.getSort().iterator().next().getDirection();
        int page = p == null || p.isUnpaged() ? 0 : p.getPageNumber();
        int size = p == null || p.isUnpaged() ? 50 : p.getPageSize();
        return PageRequest.of(page, size, Sort.by(new Sort.Order(dir, "monitorId"), new Sort.Order(dir, "receivedAt"),
                new Sort.Order(dir, "id")));
    }

    default Page<HeartbeatEvent> findHistory(Long monitorId, String from, String to, Pageable p) {
        return historyPage(monitorId, from, to, historyPageable(p));
    }
    @Query(value = "SELECT e FROM HeartbeatEvent e WHERE e.monitorId IN (:id, :id) AND e.receivedAt >= :from AND " + UNTIL_E,
           countQuery = "SELECT COUNT(e.monitorId) FROM HeartbeatEvent e WHERE e.monitorId = :id "
         + "AND e.receivedAt >= :from AND e.receivedAt <= :to")
    Page<HeartbeatEvent> historyPage(@Param("id") Long id, @Param("from") String from, @Param("to") String to, Pageable p);

    default Page<HeartbeatEvent> findProblemHistory(Long monitorId, String from, String to, Pageable p) {
        return historyProblemPage(monitorId, from, to, historyPageable(p));
    }
    @Query(value = "SELECT e FROM HeartbeatEvent e WHERE e.monitorId IN (:id, :id) AND " + PROBLEM
         + " AND e.receivedAt >= :from AND " + UNTIL_E,
           countQuery = "SELECT COUNT(e.monitorId) FROM HeartbeatEvent e WHERE e.monitorId = :id AND " + PROBLEM
         + " AND e.receivedAt >= :from AND e.receivedAt <= :to")
    Page<HeartbeatEvent> historyProblemPage(@Param("id") Long id, @Param("from") String from, @Param("to") String to, Pageable p);

    /** Sonuç satırları (START hariç). */
    @Query("SELECT COUNT(e.monitorId) FROM HeartbeatEvent e WHERE e.monitorId = :id AND e.ok IS NOT NULL "
         + "AND e.receivedAt >= :from AND e.receivedAt <= :to")
    long countResults(@Param("id") Long monitorId, @Param("from") String from, @Param("to") String to);

    @Query("SELECT COUNT(e.monitorId) FROM HeartbeatEvent e WHERE e.monitorId = :id AND " + PROBLEM
         + " AND e.receivedAt >= :from AND e.receivedAt <= :to")
    long countProblems(@Param("id") Long monitorId, @Param("from") String from, @Param("to") String to);

    /** Yoğunluk şeridi: [kova, toplam sonuç, sorunlu] — substr önek kovası (dakika 16 / saat 13 / gün 10). */
    @Query(value = "SELECT t.bucket, COUNT(*), SUM(t.fail) FROM ("
         + "  SELECT substr(e.received_at,1,:len) AS bucket, "
         + "         CASE WHEN e.signal IN ('FAIL','MISSED','OVERRUN') OR e.late = TRUE THEN 1 ELSE 0 END AS fail "
         + "    FROM heartbeat_events e WHERE e.monitor_id = :id AND e.ok IS NOT NULL "
         + "     AND e.received_at >= :from AND e.received_at <= :to"
         + ") t GROUP BY t.bucket ORDER BY t.bucket", nativeQuery = true)
    List<Object[]> historyHistogram(@Param("id") Long id, @Param("from") String from, @Param("to") String to,
                                    @Param("len") int len);

    /** Saklama şeffaflığı: elde TUTULAN en eski ve en yeni olay ([min, max]). */
    @Query("SELECT MIN(e.receivedAt), MAX(e.receivedAt) FROM HeartbeatEvent e WHERE e.monitorId = :id")
    List<Object[]> historyBounds(@Param("id") Long id);

    /** Grafik serisi (çalışma süresi): [receivedAt, durationMs, ok, signal] — yalnız SUCCESS / FAIL (süreli sonuç). */
    @Query("SELECT e.receivedAt, e.durationMs, e.ok, e.signal FROM HeartbeatEvent e "
         + "WHERE e.monitorId IN (:id, :id) AND e.signal IN ('SUCCESS', 'FAIL') AND e.receivedAt >= :from AND " + UNTIL_E + " "
         + "ORDER BY e.monitorId DESC, e.receivedAt DESC LIMIT :limit")
    List<Object[]> seriesRaw(@Param("id") Long id, @Param("from") String from, @Param("to") String to,
                             @Param("limit") int limit);

    /**
     * Zaman çizelgesi: aralıktaki olaylar (START dahil), YENİDEN eskiye — {@code [receivedMs, signal, ok, late, expectedAt,
     * durationMs, runId]}; satır verisi yok. {@code limit} çağıranın tavanı: tavan dolarsa EN YENİ satırlar kalır (çizelge
     * de en yeni yuvaları gösterir; çağıran listeyi eskiden yeniye çevirir). İnceleme 2026-12-25: sorgu artan sıra + LIMIT
     * idi — 60 sn aralıklı bir izlemenin 7 günlük çizelgesinde yalnız ilk ~3,5 gün okunuyor, son günler hiç görünmüyordu.
     */
    @Query("SELECT e.receivedMs, e.signal, e.ok, e.late, e.expectedAt, e.durationMs, e.runId FROM HeartbeatEvent e "
         + "WHERE e.monitorId IN (:id, :id) AND e.receivedAt >= :from AND " + UNTIL_E + " "
         + "ORDER BY e.monitorId DESC, e.receivedAt DESC, e.id DESC LIMIT :limit")
    List<Object[]> timelineRaw(@Param("id") Long id, @Param("from") String from, @Param("to") String to,
                               @Param("limit") int limit);

    /** Alarm ayrıntısı / maili: alarmdan önceki son olaylar, yeniden eskiye (≤ limit). */
    @Query("SELECT e FROM HeartbeatEvent e WHERE e.monitorId IN (:id, :id) AND e.receivedAt <= :until "
         + "ORDER BY e.monitorId DESC, e.receivedAt DESC, e.id DESC LIMIT :limit")
    List<HeartbeatEvent> recentUntil(@Param("id") Long monitorId, @Param("until") String untilIso, @Param("limit") int limit);

    /**
     * Haftalık izleme özeti: [monitorId, toplam sonuç, ZAMANINDA BAŞARI (ok), ort. süre ms, süreli satır] — sayılan sonuç
     * kuralı {@link HeartbeatEvent#COUNTED_JPQL} (kart oranıyla aynı: SUCCESS + FAIL + MISSED, ok dolu).
     */
    @Query("SELECT e.monitorId, COUNT(e), SUM(CASE WHEN e.ok = true THEN 1L ELSE 0L END), AVG(e.durationMs), "
         + "SUM(CASE WHEN e.durationMs IS NOT NULL THEN 1L ELSE 0L END) "
         + "FROM HeartbeatEvent e WHERE e.monitorId IN :ids AND " + HeartbeatEvent.COUNTED_JPQL + " "
         + "AND e.receivedAt >= :from AND e.receivedAt <= :to GROUP BY e.monitorId")
    List<Object[]> weeklyStatsByMonitor(@Param("ids") Collection<Long> ids, @Param("from") String from,
                                        @Param("to") String to);

    /** Grafana: son 24 saatin sinyalleri — [signal, ok, sayı] (küme geneli). */
    @Query("SELECT e.signal, e.ok, COUNT(e) FROM HeartbeatEvent e WHERE e.receivedAt >= :since GROUP BY e.signal, e.ok")
    List<Object[]> signalCountsSince(@Param("since") String sinceIso);

    /** İzleme silinince geçmiş — TOPLU silme (türetilmiş deleteBy her satırı yükler; kapı CheckRepositoryBulkDeleteGateTest). */
    @Transactional
    @Modifying
    @Query("DELETE FROM HeartbeatEvent e WHERE e.monitorId = :id")
    int deleteByMonitorId(@Param("id") Long monitorId);
}
