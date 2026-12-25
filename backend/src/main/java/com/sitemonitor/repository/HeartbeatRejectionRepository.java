package com.sitemonitor.repository;

import com.sitemonitor.model.HeartbeatRejection;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Reddedilen nabız istekleri (2026-12-25). Tablo küçüktür: izleme başına en çok {@code KEEP} satır (her yazımdan sonra
 * budanır) — okumalar {@code idx_hbr_mon_id (monitor_id, id)} dizininden, sabit sayıda deyim.
 */
public interface HeartbeatRejectionRepository extends JpaRepository<HeartbeatRejection, Long> {

    String TIMEOUT_MS = "5000";

    /** İzlemenin en yeni 20 reddi (yeniden eskiye). */
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = TIMEOUT_MS))
    List<HeartbeatRejection> findTop20ByMonitorIdOrderByIdDesc(Long monitorId);

    /** Budama sınırı: en yenilerden {@code keep}. satırdan sonraki ilk satırın kimliği (yoksa boş). */
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = TIMEOUT_MS))
    @Query(value = "SELECT id FROM heartbeat_rejections WHERE monitor_id = :id ORDER BY id DESC LIMIT 1 OFFSET :keep",
            nativeQuery = true)
    List<Long> cutoffId(@Param("id") Long monitorId, @Param("keep") int keep);

    @Modifying
    @Transactional
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = TIMEOUT_MS))
    @Query("DELETE FROM HeartbeatRejection r WHERE r.monitorId = :id AND r.id <= :cut")
    int deleteUpTo(@Param("id") Long monitorId, @Param("cut") Long cutId);

    /** İzleme silinirken (aynı işlemde) — toplu. */
    @Modifying
    @Transactional
    @Query("DELETE FROM HeartbeatRejection r WHERE r.monitorId = :id")
    int deleteByMonitorId(@Param("id") Long monitorId);

    /** İzleme başına {@code since}'ten sonraki ret sayısı (liste alanı {@code rejections_1h}) — tek gruplu sorgu. */
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = TIMEOUT_MS))
    @Query("SELECT r.monitorId, COUNT(r) FROM HeartbeatRejection r WHERE r.rejectedMs >= :since GROUP BY r.monitorId")
    List<Object[]> countSince(@Param("since") long sinceMs);
}
