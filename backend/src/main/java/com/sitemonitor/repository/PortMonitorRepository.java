package com.sitemonitor.repository;

import com.sitemonitor.model.PortMonitor;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface PortMonitorRepository extends JpaRepository<PortMonitor, Long> {

    /**
     * Takım başına AKTİF izleme sayısı (takım sayaçları {@code /api/admin/teams/stats}, 2026-11-17 perf): tam varlık
     * okunmaz. Satır: {@code [Long teamId, Long count]}; takımsız satırlar sayılmaz.
     */
    @Query("SELECT m.teamId, COUNT(m) FROM PortMonitor m WHERE m.active = true AND m.teamId IS NOT NULL GROUP BY m.teamId")
    List<Object[]> countActiveByTeam();

    /**
     * Envanter takım değişiminde türev satırlar (2026-12-25 perf): yalnız o host'un (büyük-küçük harf duyarsız)
     * BAĞIMSIZ OLMAYAN satırları — {@code findAll()} yerine (bkz. {@code DnsMonitorRepository#findDerivedByDomainIgnoreCase}).
     */
    @Query("SELECT m FROM PortMonitor m WHERE LOWER(m.host) = LOWER(:host)"
            + " AND (m.standalone IS NULL OR m.standalone = false) ORDER BY m.id ASC")
    List<PortMonitor> findDerivedByHostIgnoreCase(@Param("host") String host);

    List<PortMonitor> findByActiveTrue();

    /** Öksüz alarm temizliğinin kimlik kümesi (2026-11-06, performans PF3 #3): TÜM izlemelerin host'ları (SİLİNMİŞ standalone satır hariç — silinen izlemenin açık alarmı öksüz sayılır) — tam varlık
     *  ({@code findAll}) yerine tek kolon; temizlik 5 dk'da bir koşar. */
    @Query("SELECT DISTINCT m.host FROM PortMonitor m WHERE m.host IS NOT NULL AND m.deletedAt IS NULL")
    List<String> findOrphanCheckKeys();

    /** Çok pod Sürüm 3-3 (paket B): dağıtık kontrol gönderiminin HAFİF okuması — aktif izlemelerin [id, aralık (sn), bağımsız, host] (betik /
     *  başlık / gizli sütunları okunmaz). Yalnız ana anahtar açıkken, tarama liderinin gönderim tıkında çağrılır. */
    @Query("SELECT m.id, m.intervalSeconds, m.standalone, m.host FROM PortMonitor m WHERE m.active = true")
    List<Object[]> findCheckDispatchRows();
    /**
     * Liste ucu (2026-09-27): SİLİNMEMİŞ standalone satırlar — duraklatılmışlar ({@code active=false}) DÂHİL.
     * Yerini aldığı {@code findByStandaloneTrueAndActiveTrue} duraklatılanı da gizliyordu (silme ile aynı durum).
     */
    List<PortMonitor> findByStandaloneTrueAndDeletedAtIsNull();
    /** Eski sürümden kalmış yumuşak silinmiş satırlar — yalnız tek seferlik kalıcı temizlik okur (DeletedRecordsPurge, 2026-10-07). */
    List<PortMonitor> findByDeletedAtIsNotNullOrderByIdAsc();

    /** Mükerrer guard'ı: aynı host:port için DURAKLATILMIŞ (silinmemiş) standalone satır var mı? Artık listede görünür. */
    boolean existsByHostAndPortAndStandaloneTrueAndActiveFalseAndDeletedAtIsNull(String host, int port);
    boolean existsByHostAndPortAndStandaloneTrueAndActiveFalseAndDeletedAtIsNullAndIdNot(String host, int port, Long id);
    /** Storm denominatörü — cert-türevi (envanter) satırları çift saymamak için yalnız standalone aktifler. */
    long countByStandaloneTrueAndActiveTrue();
    /** Takım kapsamlı fırtına eşiği paydası (StormService, 2026-09-29) — yalnız o takımın aktif kayıtları. */
    long countByStandaloneTrueAndActiveTrueAndTeamId(Long teamId);
    List<PortMonitor> findAllByOrderByNameAsc();
    Optional<PortMonitor> findFirstByHostAndPortOrderByIdAsc(String host, int port);
    /** Mükerrer guard'ı: HERHANGİ bir aktif satır var mı? (findFirst…ByIdAsc en ESKİ satırı döndürüyor;
     *  o satır soft-delete ise daha yeni aktif kopya görünmez kalıyor, üçüncü kopya oluşuyordu.) */
    boolean existsByHostAndPortAndActiveTrue(String host, int port);
    boolean existsByHostAndPortAndActiveTrueAndIdNot(String host, int port, Long id);
    /**
     * Mükerrer İLETİSİ (2026-09-28): host:port kurulum genelinde tekil (takımlar arası) — engelleyen satırın SAHİBİ
     * takımı iletide adıyla söylenir. KARAR yukarıdaki exists* sorgularında kalır; bunlar yalnız sahibi bulur.
     */
    List<PortMonitor> findByHostAndPortAndActiveTrue(String host, int port);
    List<PortMonitor> findByHostAndPortAndStandaloneTrueAndActiveFalseAndDeletedAtIsNull(String host, int port);

    /** [teamId, grup adı, sayı] — TAKIM-bazlı grup listesi (boş/null hariç); satır çekmeden DB-side GROUP BY. */
    // Silinmiş standalone satır grup sayısına girmez (2026-09-27) — yoksa görünmeyen izleme grubu "dolu" gösterirdi.
    @Query("SELECT m.teamId, m.groupName, COUNT(m) FROM PortMonitor m WHERE m.groupName IS NOT NULL AND m.groupName <> '' AND m.deletedAt IS NULL GROUP BY m.teamId, m.groupName")
    List<Object[]> groupCountsByTeam();

    /** Bir TAKIMIN grup adını yeniden adlandır (yalnız o takımın monitörleri). Caller'da @Transactional zorunlu. */
    @Modifying
    @Query("UPDATE PortMonitor m SET m.groupName = :newName WHERE LOWER(m.groupName) = LOWER(:oldName) AND ((:teamId IS NULL AND m.teamId IS NULL) OR m.teamId = :teamId)")
    int renameGroupForTeam(@Param("teamId") Long teamId, @Param("oldName") String oldName, @Param("newName") String newName);

    /** Bildirim grubu KULLANIM sorgusu — grup silinmeden once "nerede kullaniliyor" ve
     *  toplu tasima icin. Talep uzerine calisir (silme/kullanim ekrani), sweep yolunda DEGIL. */
    java.util.List<PortMonitor> findByNotificationGroupId(Long notificationGroupId);

    /** Bildirim grubu → referans sayısı (toplu kullanım — kullanılmayan grup tespiti, 2026-11-12). */
    @Query("SELECT m.notificationGroupId, COUNT(m) FROM PortMonitor m WHERE m.notificationGroupId IS NOT NULL AND m.deletedAt IS NULL GROUP BY m.notificationGroupId")
    java.util.List<Object[]> countByNotificationGroup();

}
