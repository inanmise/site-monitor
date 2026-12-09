package com.sitemonitor.repository;

import com.sitemonitor.model.NotificationGroup;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface NotificationGroupRepository extends JpaRepository<NotificationGroup, Long> {

    /**
     * Takım sohbet kanalı (İ3 §9, 2026-12-03) — YALNIZ bu üç sütun yazılır (grubun ad / adres / varsayılan alanları ezilmez;
     * eşzamanlı düzenleme kaybolmaz). {@code enc} null = kanal kaldırıldı.
     */
    @Transactional
    @Modifying
    @Query(value = "UPDATE notification_groups SET webhook_url_enc = :enc, webhook_type = :type, webhook_host = :host WHERE id = :id",
           nativeQuery = true)
    int updateWebhook(@Param("id") Long id, @Param("enc") String enc, @Param("type") String type, @Param("host") String host);

    /**
     * Yalnız kanal TÜRÜ (İ3 bağımsız inceleme #5): okunan şifreli adres hâlâ yerindeyse yazılır (adres / ana makine sütunlarına
     * dokunulmaz). 0 = adres bu arada değişti ya da kaldırıldı.
     */
    @Transactional
    @Modifying
    @Query(value = "UPDATE notification_groups SET webhook_type = :type WHERE id = :id AND webhook_url_enc = :enc", nativeQuery = true)
    int updateWebhookTypeIfUnchanged(@Param("id") Long id, @Param("type") String type, @Param("enc") String enc);

    /** Gönderim yolunun ucuz kapısı: hiçbir etkin grupta kanal yoksa alarm yolunda kanal sorgusu yapılmaz. */
    @Query(value = "SELECT CASE WHEN EXISTS (SELECT 1 FROM notification_groups WHERE webhook_url_enc IS NOT NULL "
            + "AND (active IS NULL OR active = TRUE)) THEN 1 ELSE 0 END", nativeQuery = true)
    int anyActiveWebhook();

    /**
     * Takım başına etkin grup sayısı (takım sayaçları, 2026-11-17 perf): {@code active} NULL da etkin sayılır (eski satır —
     * {@code !Boolean.FALSE.equals(active)} kuralı). Tam varlık okunmaz. Satır: {@code [Long teamId, Long count]}.
     */
    @Query("SELECT g.teamId, COUNT(g) FROM NotificationGroup g"
            + " WHERE (g.active IS NULL OR g.active = true) AND g.teamId IS NOT NULL GROUP BY g.teamId")
    List<Object[]> countActiveByTeam();

    /** Yönetim ekranı: bir takımın grupları (pasifler dahil — "silinmiş" rozetiyle gösterilir). */
    List<NotificationGroup> findByTeamIdOrderByNameAsc(Long teamId);

    /** Seçici ve çözümleme: yalnız AKTİF gruplar. */
    List<NotificationGroup> findByTeamIdAndActiveTrueOrderByNameAsc(Long teamId);

    /**
     * Yönetim ekranı, ÇOK takımlı kapsam — TEK sorgu.
     *
     * <p>Takım başına ayrı sorgu N+1 üretiyordu; global admin/AUDIT'te kapsam TÜM takımlar
     * olduğu için bu, ekranı açan her yöneticide takım sayısı kadar sorgu demekti (tek pod).
     *
     * <p><b>Boş koleksiyonla ÇAĞIRMAYIN:</b> JPQL {@code IN ()} üretir ve sağlayıcıya bağlı
     * sözdizimi hatası verir — çağıran tarafta koru (şablon kütüphanesindeki aynı tuzak).
     */
    List<NotificationGroup> findByTeamIdInOrderByTeamIdAscNameAsc(java.util.Collection<Long> teamIds);

    List<NotificationGroup> findByTeamIdInAndActiveTrueOrderByTeamIdAscNameAsc(java.util.Collection<Long> teamIds);

    /** Zincirin ikinci halkası: takımın aktif varsayılan grubu. */
    Optional<NotificationGroup> findFirstByTeamIdAndIsDefaultTrueAndActiveTrue(Long teamId);

    /**
     * Takım içinde ad benzersizliği (kendisi hariç — güncellemede kullanılır).
     *
     * <p><b>YALNIZ AKTİF gruplara bakar.</b> Yumuşak silme satırı bırakıyor; aktiflik filtresi
     * olmadan silinmiş bir grubun adı SONSUZA DEK rezerve kalıyordu. Kullanıcı açısından o grup
     * yok — listede görünmüyor, seçilemiyor — ama aynı adı yeniden kullanmak istediğinde
     * "bu takımda zaten var" diyen, hiçbir yerde göremediği bir kayda çarpıyordu.
     *
     * <p>Rezerve tutmanın koruduğu bir şey de yok: bir grup ancak KULLANIMDA DEĞİLKEN silinebiliyor
     * ({@code NotificationGroupUsageService}) ve silindikten sonra referans kazanamıyor (seçici
     * pasif grupları sunmuyor). Yani silinmiş satır kalıcı olarak sahipsizdir.
     */
    @Query("SELECT COUNT(g) > 0 FROM NotificationGroup g WHERE g.teamId = :teamId "
         + "AND g.active = true "
         + "AND LOWER(g.name) = LOWER(:name) AND (:excludeId IS NULL OR g.id <> :excludeId)")
    boolean existsByTeamAndName(@Param("teamId") Long teamId, @Param("name") String name,
                                @Param("excludeId") Long excludeId);

    /**
     * Sweep performansı: bir turda geçen TÜM takımların varsayılan gruplarını TEK sorguda getirir.
     * Takım başına ayrı sorgu N+1 üretirdi (teamNameMap deseniyle aynı gerekçe).
     */
    @Query("SELECT g FROM NotificationGroup g WHERE g.teamId IN :teamIds "
         + "AND g.isDefault = true AND g.active = true")
    List<NotificationGroup> findDefaultsForTeams(@Param("teamIds") java.util.Collection<Long> teamIds);

    /**
     * TÜM takımların aktif varsayılan grupları — takım süzgeçsiz tek sorgu (performans 2026-11-17,
     * {@code NotificationGroupService.resolver}: alarm akışı / iletim görüntüsü takım sayısından bağımsız okur). Satır sayısı
     * en çok takım sayısı kadardır (takım başına bir varsayılan); küçük tablo.
     */
    @Query("SELECT g FROM NotificationGroup g WHERE g.isDefault = true AND g.active = true")
    List<NotificationGroup> findAllActiveDefaults();

    /** Bir takımın diğer varsayılanlarını indirir — "en fazla bir varsayılan" kısıtının uygulaması. */
    @org.springframework.transaction.annotation.Transactional
    // clearAutomatically: toplu UPDATE satirlari dogrudan veritabaninda degistirir; kalicilik
    // baglami temizlenmezse ayni islem icinde okunan entity'ler BAYAT is_default tasir.
    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE NotificationGroup g SET g.isDefault = false "
         + "WHERE g.teamId = :teamId AND g.id <> :keepId AND g.isDefault = true")
    int clearOtherDefaults(@Param("teamId") Long teamId, @Param("keepId") Long keepId);

    // ── Toplu işlem hedefli yazımları (2026-11-13) ─────────────────────────────────────────────
    // Bayat okumadan TÜM varlık yazılmaz (adres listesi aynı anda tekil uçtan değişmiş olabilir): yalnız takım /
    // varsayılan bayrağı (+ son düzenleyen) yazılır ve okunan değere koşulludur — 0 satır = grup bu arada değişti.

    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE NotificationGroup g SET g.teamId = :toTeam, g.updatedAt = :at, g.updatedBy = :by, g.updatedByName = :byName "
         + "WHERE g.id = :id AND g.teamId = :fromTeam AND g.active = true AND g.isDefault = false")
    int bulkMoveTeam(@Param("id") Long id, @Param("fromTeam") Long fromTeam, @Param("toTeam") Long toTeam,
                     @Param("at") String at, @Param("by") String by, @Param("byName") String byName);

    /** Varsayılan bayrağını yalnız bu grupta açar (aynı takımın diğerleri ayrı UPDATE ile iner — aynı işlemde). */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE NotificationGroup g SET g.isDefault = true "
         + "WHERE g.id = :id AND g.teamId = :teamId AND g.active = true AND g.isDefault = false")
    int bulkSetDefault(@Param("id") Long id, @Param("teamId") Long teamId);

    /** Grup kalıcı silinirse (admin) onu kullanan monitör alanları temizlensin diye sayım. */
    long countByTeamIdAndActiveTrue(Long teamId);
}
