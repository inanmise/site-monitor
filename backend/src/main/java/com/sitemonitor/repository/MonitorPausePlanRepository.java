package com.sitemonitor.repository;

import com.sitemonitor.model.MonitorPausePlan;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * Süreli duraklatma planları (İ2 §7). Okuma + kullanıcı yazımı (plan kur / iptal); otomatik devamın sahiplenmesi JDBC ile
 * {@code MonitorPausePlanService}'te (koşullu UPDATE).
 */
public interface MonitorPausePlanRepository extends JpaRepository<MonitorPausePlan, Long> {

    Optional<MonitorPausePlan> findByMonitorTypeAndMonitorId(String monitorType, Long monitorId);

    /** Bir türün planları (liste rozeti) — en çok 2000, zamanı yakın olan önce. */
    @Query(value = "SELECT * FROM monitor_pause_plans WHERE monitor_type = :type ORDER BY resume_at, id LIMIT 2000",
            nativeQuery = true)
    List<MonitorPausePlan> findForType(@Param("type") String type);

    /** Plan iptali (izleme silindi / elle devam / kullanıcı iptali) — koşulsuz. */
    @Transactional
    @Modifying
    @Query("DELETE FROM MonitorPausePlan p WHERE p.monitorType = :type AND p.monitorId = :id")
    int deletePlan(@Param("type") String type, @Param("id") Long id);
}
