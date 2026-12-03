package com.sitemonitor.repository;

import com.sitemonitor.model.DomainMonitor;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface DomainMonitorRepository extends JpaRepository<DomainMonitor, Long> {

    /**
     * Takım başına AKTİF izleme sayısı (takım sayaçları {@code /api/admin/teams/stats}, 2026-11-17 perf): tam varlık
     * okunmaz. Satır: {@code [Long teamId, Long count]}; takımsız satırlar sayılmaz.
     */
    @Query("SELECT m.teamId, COUNT(m) FROM DomainMonitor m WHERE m.active = true AND m.teamId IS NOT NULL GROUP BY m.teamId")
    List<Object[]> countActiveByTeam();

    List<DomainMonitor> findByActiveTrue();

    /** Kayıt alanı kapsaması (2026-12-03, S1 madde 3): her alan adı izlemesinin [id, name, domain, active, teamId] — dar izdüşüm. */
    @Query("SELECT m.id, m.name, m.domain, m.active, m.teamId FROM DomainMonitor m")
    List<Object[]> findCoverageRows();

    /** Öksüz alarm temizliğinin kimlik kümesi (2026-11-06, performans PF3 #3): TÜM izlemelerin alan adları (aktif + pasif) — tam varlık
     *  ({@code findAll}) yerine tek kolon; temizlik 5 dk'da bir koşar. */
    @Query("SELECT DISTINCT m.domain FROM DomainMonitor m WHERE m.domain IS NOT NULL")
    List<String> findOrphanCheckKeys();
    long countByActiveTrue();
    /** Takım kapsamlı fırtına eşiği paydası (StormService, 2026-09-29) — yalnız o takımın aktif kayıtları. */
    long countByTeamIdAndActiveTrue(Long teamId);
    List<DomainMonitor> findAllByOrderByNameAsc();
    /** Rehber & Notlar hedef yetkisi (MonitorTargetTeams). */
    List<DomainMonitor> findByDomain(String domain);
    Optional<DomainMonitor> findFirstByDomainOrderByIdAsc(String domain);

    /** Aynı domain (case-insensitive) + takım için (kendisi hariç) başka bir domain monitörü var mı. */
    @Query("SELECT COUNT(m) > 0 FROM DomainMonitor m WHERE LOWER(m.domain) = LOWER(:domain) AND "
         + "((:teamId IS NULL AND m.teamId IS NULL) OR m.teamId = :teamId) AND "
         + "(:excludeId IS NULL OR m.id <> :excludeId)")
    boolean existsDuplicate(@Param("domain") String domain, @Param("teamId") Long teamId, @Param("excludeId") Long excludeId);

    /** [teamId, grup adı, sayı] — TAKIM-bazlı grup listesi (boş/null hariç); satır çekmeden DB-side GROUP BY. */
    @Query("SELECT m.teamId, m.groupName, COUNT(m) FROM DomainMonitor m WHERE m.groupName IS NOT NULL AND m.groupName <> '' GROUP BY m.teamId, m.groupName")
    List<Object[]> groupCountsByTeam();

    /** Bir TAKIMIN grup adını yeniden adlandır (yalnız o takımın monitörleri). Caller'da @Transactional zorunlu. */
    @Modifying
    @Query("UPDATE DomainMonitor m SET m.groupName = :newName WHERE LOWER(m.groupName) = LOWER(:oldName) AND ((:teamId IS NULL AND m.teamId IS NULL) OR m.teamId = :teamId)")
    int renameGroupForTeam(@Param("teamId") Long teamId, @Param("oldName") String oldName, @Param("newName") String newName);

    /** Bildirim grubu KULLANIM sorgusu — grup silinmeden once "nerede kullaniliyor" ve
     *  toplu tasima icin. Talep uzerine calisir (silme/kullanim ekrani), sweep yolunda DEGIL. */
    java.util.List<DomainMonitor> findByNotificationGroupId(Long notificationGroupId);

    /**
     * Yenileme planını yaz (2026-11-15, M2) — YALNIZ plan kolonları + {@code updated_at}; varlığın tamamı kaydedilmez (okumadan sonra
     * yapılan eşik / alan adı düzenlemesi ezilmesin). 0 satır = izleme silinmiş.
     */
    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("UPDATE DomainMonitor m SET m.renewalPlannedAt = :at, m.renewalPlannedBy = :by, m.renewalPlannedByName = :byName, "
         + "m.renewalPlannedNote = :note, m.renewalPlannedExpiry = :expiry, m.updatedAt = :updatedAt WHERE m.id = :id")
    int writeRenewalPlan(@Param("id") Long id, @Param("at") String at, @Param("by") String by, @Param("byName") String byName,
                         @Param("note") String note, @Param("expiry") String expiry, @Param("updatedAt") String updatedAt);

    /**
     * Planı KOŞULLU kaldır (2026-11-15, M2): yalnız okunan plan hâlâ yerindeyse (tarih + kıyas tabanı + not; boş = {@code ""}).
     * 0 satır = arada değişti (elle kaldırıldı / yeniden kondu / izleme silindi) — çağıran iz yazmaz.
     */
    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("UPDATE DomainMonitor m SET m.renewalPlannedAt = NULL, m.renewalPlannedBy = NULL, m.renewalPlannedByName = NULL, "
         + "m.renewalPlannedNote = NULL, m.renewalPlannedExpiry = NULL, m.updatedAt = :updatedAt "
         + "WHERE m.id = :id AND m.renewalPlannedAt = :seenAt AND COALESCE(m.renewalPlannedExpiry, '') = :seenExpiry "
         + "AND COALESCE(m.renewalPlannedNote, '') = :seenNote")
    int clearRenewalPlanIfUnchanged(@Param("id") Long id, @Param("seenAt") String seenAt, @Param("seenExpiry") String seenExpiry,
                                    @Param("seenNote") String seenNote, @Param("updatedAt") String updatedAt);

    /** Bildirim grubu → referans sayısı (toplu kullanım — kullanılmayan grup tespiti, 2026-11-12). */
    @Query("SELECT m.notificationGroupId, COUNT(m) FROM DomainMonitor m WHERE m.notificationGroupId IS NOT NULL GROUP BY m.notificationGroupId")
    java.util.List<Object[]> countByNotificationGroup();

}
