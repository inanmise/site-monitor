package com.sitemonitor.repository;

import com.sitemonitor.model.CertificateInventory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface CertificateInventoryRepository extends JpaRepository<CertificateInventory, Long> {
    List<CertificateInventory> findByDomainIn(Collection<String> domains);

    List<CertificateInventory> findByActiveTrueOrderByDomainAsc();

    /** Alan adı süre bitişi tazelemesi (2026-11-06, performans PF3 #4): aktif, silinmemiş AĞ kayıtlarının (elle yüklenen
     *  sertifika hariç) [id, domain, domainExpiry, domainExpiryCheckedAt] — tam varlık yerine; alan adı sırası korunur. */
    @Query("SELECT c.id, c.domain, c.domainExpiry, c.domainExpiryCheckedAt FROM CertificateInventory c WHERE c.active = true"
            + " AND c.deletedAt IS NULL AND (c.certSource IS NULL OR c.certSource <> 'MANUAL') ORDER BY c.domain ASC")
    List<Object[]> findDomainExpiryRows();

    /** Kayıt alanı kapsaması (2026-12-03, S1 madde 3): aktif, silinmemiş AĞ kayıtlarının [id, domain, teamId, ugTeamId,
     *  domainExpiry, domainExpiryCheckedAt, domainRegistrar, groupName] — dar izdüşüm, tek sorgu (org geneli, 60 sn bellek). */
    @Query("SELECT c.id, c.domain, c.teamId, c.ugTeamId, c.domainExpiry, c.domainExpiryCheckedAt, c.domainRegistrar, c.groupName"
            + " FROM CertificateInventory c WHERE c.active = true AND c.deletedAt IS NULL"
            + " AND (c.certSource IS NULL OR c.certSource <> 'MANUAL') ORDER BY c.domain ASC")
    List<Object[]> findRegistrableCoverageRows();

    /** Süre bitişini YALNIZ kendi üç kolonuna yazar (PF3 #4) — tam varlık kaydı (merge) aradaki eşzamanlı envanter düzenlemesini
     *  bayat değerle geri yazıyordu. Satırın O ANKİ durumu yeniden denetlenir (son inceleme 2026-11-06): uzun bir RDAP turunda
     *  duraklatılan satıra yazılmaz (eskiden her yazımdan önce etkin envanter yeniden okunuyordu). Dönüş: güncellenen satır sayısı. */
    @Modifying
    @Transactional
    @Query("UPDATE CertificateInventory c SET c.domainExpiry = :expiry, c.domainRegistrar = :registrar,"
            + " c.domainExpiryCheckedAt = :checkedAt WHERE c.id IN :ids AND c.active = true AND c.deletedAt IS NULL")
    int updateDomainExpiry(@Param("ids") Collection<Long> ids, @Param("expiry") String expiry,
                           @Param("registrar") String registrar, @Param("checkedAt") String checkedAt);

    /** İzlemesi durdurulmuş (pasif) kayıtlar — Pano'nun "Pasif" kartları (2026-10-08). */
    List<CertificateInventory> findByActiveFalseOrderByDomainAsc();

    /** Aktif envanterin TÜM alan adları (manuel kayıtlar dahil) — pasif kart listesinden aktif ikizi düşürmek için. */
    @Query("SELECT c.domain FROM CertificateInventory c WHERE c.active = true AND c.domain IS NOT NULL")
    List<String> findAllActiveDomainNames();
    /** Aktif envanterin alan adları (ham; normalizasyon çağıranda) — İzleme Panosu envanter-pasif kuralı (2026-10-01,
     *  performans: tam entity yerine tek sütun). */
    // 2026-10-06: elle yüklenen sertifika kayıtları (cert_source = MANUAL) HARİÇ — envanter türevi Port/DNS süpürmesi
    // ağ hedefi olmayan bu kayıtları atlıyor (SchedulerService), pano kuralı süpürmeyi BİREBİR yansıtmalı.
    @Query("SELECT c.domain FROM CertificateInventory c WHERE c.active = true AND c.domain IS NOT NULL"
            + " AND (c.certSource IS NULL OR c.certSource <> 'MANUAL')")
    List<String> findActiveDomains();
    /**
     * Envanterdeki TÜM ağ kayıtlarının alan adları — etkin YA DA duraklatılmış, silinmemiş, elle yüklenen (MANUAL) hariç
     * (2026-11-19, İzleme Panosu kalıntı ayrımı): türev Port / DNS satırının host'u burada yoksa satır SAHİPSİZ kalıntıdır
     * (envanter kaydı duraklatılmış satır ise "duraklatılmış" kalır). Ham; taramayla aynı birebir karşılaştırma.
     */
    @Query("SELECT c.domain FROM CertificateInventory c WHERE c.domain IS NOT NULL AND c.deletedAt IS NULL"
            + " AND (c.certSource IS NULL OR c.certSource <> 'MANUAL')")
    List<String> findNetworkDomains();

    // ── Elle yüklenen sertifikalar (2026-10-06) ─────────────────────────────────────────────────
    /** Kaynağa göre silinmemiş kayıtlar (manuel sertifika listesi). */
    List<CertificateInventory> findByCertSourceAndDeletedAtIsNullOrderByDomainAsc(String certSource);
    /** Kaynağa göre AKTİF kayıtlar (manuel sertifika çevrim-dışı süpürmesi). */
    List<CertificateInventory> findByCertSourceAndActiveTrueOrderByDomainAsc(String certSource);
    /**
     * Verilen adlardan envanterde zaten bulunanlar — küçük harfle; takip adı önerisinin çakışma denetimi tek sorguda
     * yapılır (satır başına sorgu yok). Çağıran boş koleksiyonla çağırmamalı. Silme KALICI (2026-10-07): eski sürümden
     * kalmış yumuşak silinmiş satır bir adı tutmaz (kayıt anında {@code PermanentDeletionService.purgeLegacyBinRows} siler).
     */
    @Query("SELECT LOWER(c.domain) FROM CertificateInventory c WHERE LOWER(c.domain) IN :keys AND c.deletedAt IS NULL")
    List<String> findExistingDomainsLower(@Param("keys") Collection<String> keys);
    /** Aktif envanter (alan adı, SY takımı, UG takımı) — alarm gürültü analizinin kapsam/takım eşlemesi (2026-10-01,
     *  performans: tam entity yerine dar sütunlar). Sütunlar: {@code [domain, teamId, ugTeamId]} — UG 2026-10-22'de eklendi
     *  (ALERTS-3: UG takımı da alarmı görür, Alarm Geçmişi listesiyle aynı kural). Okuyan iki-sütunlu eski satıra da dayanıklı. */
    @Query("SELECT c.domain, c.teamId, c.ugTeamId FROM CertificateInventory c WHERE c.active = true")
    List<Object[]> findActiveDomainTeams();

    /**
     * Grafana ölçüm aktarıcısı (2026-10-18): alan adı → SY / UG takımı (alarm sahipliği ve sertifika UG etiketi) — TÜM
     * satırlar (pasif envanterin alarmı da sahibine bağlanır, {@code AlertOwnership} gibi). Sütunlar {@code [domain, teamId, ugTeamId]}.
     */
    @Query("SELECT c.domain, c.teamId, c.ugTeamId FROM CertificateInventory c WHERE c.domain IS NOT NULL")
    List<Object[]> findDomainOwners();

    /**
     * Takım kesinti takvimi (2026-11-19): YALNIZ verilen alan adlarının SY / UG takımı — envanter gibi yönlenen kesinti
     * alarmlarının sahipliği ({@code AlertOwnership}, pasif envanter dahil — {@code findByDomain} gibi). Sütunlar
     * {@code [domain, teamId, ugTeamId]}; çağıran ≤ 500'lük parçalarla ve boş olmayan koleksiyonla çağırır.
     */
    @Query("SELECT c.domain, c.teamId, c.ugTeamId FROM CertificateInventory c WHERE c.domain IN :domains")
    List<Object[]> findDomainOwnersIn(@Param("domains") Collection<String> domains);

    /**
     * {@link #findDomainOwnersIn} + 5 sn sorgu sınırı — haftalık raporun "Sistemden ekle" kesinti sahipliği (2026-11-26,
     * inceleme D9; istek yolu). Çağıran ≤ 500'lük parçalarla çağırır.
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("SELECT c.domain, c.teamId, c.ugTeamId FROM CertificateInventory c WHERE c.domain IN :domains")
    List<Object[]> findDomainOwnersInBounded(@Param("domains") Collection<String> domains);

    /**
     * Haftalık raporun sertifika yenilemeleri (2026-11-26, inceleme D9): YALNIZ takımın (SY ya da UG) AKTİF envanter alan
     * adları — kurum geneli liste değil; tavan {@code page}, 5 sn sorgu sınırı.
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("SELECT c.domain FROM CertificateInventory c WHERE c.active = true AND (c.teamId = :team OR c.ugTeamId = :team) "
            + "ORDER BY c.domain")
    List<String> findActiveDomainsOfTeam(@Param("team") Long team, org.springframework.data.domain.Pageable page);
    List<CertificateInventory> findByTeamIdAndActiveTrueOrderByDomainAsc(Long teamId);
    List<CertificateInventory> findByTeamIdOrderByDomainAsc(Long teamId);
    /** Takımın UG olarak bağlı olduğu TÜM kayıtlar (pasif/silinmiş dahil) — takım taşıma/silme etkisi (2026-09-28). */
    List<CertificateInventory> findByUgTeamIdOrderByDomainAsc(Long ugTeamId);
    Optional<CertificateInventory> findByDomain(String domain);
    boolean existsByDomain(String domain);
    /** Rename çakışması: DB UNIQUE büyük/küçük harfe duyarlı, envanter ise küçük harf saklar. */
    boolean existsByDomainIgnoreCase(String domain);
    /**
     * Mükerrer alan adı (2026-09-28): çakışan kaydın KENDİSİ — 409 yanıtı sahibi takımı adıyla söyler
     * ({@code DOMAIN_EXISTS}). Harf duyarsız: eski satırlar karışık harfle kalmış olabilir; birden çoksa en eskisi.
     * Silme KALICI (2026-10-07): çağıranlar eski sürümden kalmış yumuşak silinmiş satırı ({@code deletedAt != null})
     * çakışma SAYMAZ — önce {@link #findByDomainIgnoreCaseAndDeletedAtIsNotNull} ile kalıcı silinir, sonra bu sorgu koşar.
     */
    Optional<CertificateInventory> findFirstByDomainIgnoreCaseOrderByIdAsc(String domain);
    /**
     * ESKİ sürümden kalmış yumuşak silinmiş satırlar (harf duyarsız) — aynı ad yeniden kullanılırken kalıcı silinir
     * ({@code PermanentDeletionService.purgeLegacyBinRows}). Tek seferlik temizlikten sonra hep boş döner.
     */
    List<CertificateInventory> findByDomainIgnoreCaseAndDeletedAtIsNotNull(String domain);
    boolean existsByTeamIdAndActiveTrue(Long teamId);
    boolean existsByUgTeamIdAndActiveTrue(Long ugTeamId);
    long countByActiveTrue();
    /** Takım kapsamlı fırtına eşiği paydası (StormService, 2026-09-29) — yalnız o takımın aktif kayıtları. */
    long countByTeamIdAndActiveTrue(Long teamId);

    /**
     * Fırtına paydası (2026-10-06): AĞDAN denetlenen aktif kayıtlar — dosyadan yüklenen (cert_source = MANUAL) sertifikalar
     * erişilebilirlik / port / DNS alarmı üretmez, fırtına üyesi olamaz; paydaya girerlerse yüzde eşiği sessizce büyürdü.
     * Manuel satır yokken {@link #countByActiveTrue()} ile aynı sayı.
     */
    @Query("SELECT COUNT(i) FROM CertificateInventory i WHERE i.active = true"
            + " AND (i.certSource IS NULL OR i.certSource <> 'MANUAL')")
    long countNetworkActive();

    /** {@link #countNetworkActive()}'in takım kapsamlı hâli — manuel satır yokken {@link #countByTeamIdAndActiveTrue} ile aynı. */
    @Query("SELECT COUNT(i) FROM CertificateInventory i WHERE i.teamId = :teamId AND i.active = true"
            + " AND (i.certSource IS NULL OR i.certSource <> 'MANUAL')")
    long countNetworkActiveByTeam(@Param("teamId") Long teamId);
    /** Sahipsiz (takımsız) aktif alanlar — yapılandırma sağlığı kartı (2026-09-12). */
    long countByActiveTrueAndTeamIdIsNull();

    /** Aylık envanter raporunun "Silinmiş" KPI'ı — soft-delete edilmiş kayıt sayısı. */
    long countByDeletedAtIsNotNull();
    List<CertificateInventory> findByUgTeamIdAndActiveTrueOrderByDomainAsc(Long ugTeamId);

    /** Görüş kapsamındaki domain ADLARI — `CertificateController.requireViewableDomain` ile AYNI
     *  kural (birincil VEYA UG takımı), ama tekil değil LİSTE için ve yalnız `domain` kolonunu
     *  çeken hafif projeksiyon: rozet uçları her pano yüklemesinde çağrılıyor, tüm envanter
     *  satırlarını nesneye çevirmek gereksiz. Soft-delete SÜZÜLMEZ — tekil kapı da süzmüyor.
     *  Çağıran boş `teamIds` ile ÇAĞIRMAMALI (`IN ()` üretir): kapsamsız oturum zaten hiçbir
     *  şey göremez, orada erkenden boş liste dönülür. */
    @Query("SELECT c.domain FROM CertificateInventory c WHERE c.teamId IN :teamIds OR c.ugTeamId IN :teamIds")
    List<String> findDomainsForTeams(@Param("teamIds") Collection<Long> teamIds);

    // Faz 3b — çok-takım kapsamı (müdür/PO): teamId VEYA ugTeamId ∈ ids
    List<CertificateInventory> findByTeamIdInAndActiveTrueOrderByDomainAsc(Collection<Long> teamIds);

    /** Planlanmış yenilemeler (2026-10-09): Yenileme Önerileri satırları plan rozetini ve plan penceresinin mevcut
     *  değerini buradan alır. Sıra: domain, renewalPlannedAt, renewalPlannedNote — yalnız planı olan satırlar (küçük). */
    @Query("SELECT c.domain, c.renewalPlannedAt, c.renewalPlannedNote FROM CertificateInventory c"
            + " WHERE c.renewalPlannedAt IS NOT NULL AND c.domain IS NOT NULL")
    List<Object[]> findRenewalPlans();

    /** Aynı süzgecin yalnız alan adı sütunu (2026-10-09, performans): kapsamlı kullanıcının Pano/liste yoklamasında tam
     *  envanter varlığı (TEXT sütunlarıyla) hidrate edilmesin. */
    @Query("SELECT c.domain FROM CertificateInventory c WHERE c.teamId IN :teamIds AND c.active = true AND c.domain IS NOT NULL")
    List<String> findActiveDomainNamesByTeamIds(@Param("teamIds") Collection<Long> teamIds);
    List<CertificateInventory> findByUgTeamIdInAndActiveTrueOrderByDomainAsc(Collection<Long> ugTeamIds);
    List<CertificateInventory> findByTeamIdInAndDeletedAtIsNullOrderByDomainAsc(Collection<Long> teamIds);
    List<CertificateInventory> findByUgTeamIdInAndDeletedAtIsNullOrderByDomainAsc(Collection<Long> ugTeamIds);

    // Soft-delete aware
    List<CertificateInventory> findAllByOrderByDomainAsc();
    List<CertificateInventory> findByDeletedAtIsNullOrderByDomainAsc();
    List<CertificateInventory> findByDeletedAtIsNotNullOrderByDomainAsc();
    List<CertificateInventory> findByTeamIdAndDeletedAtIsNullOrderByDomainAsc(Long teamId);
    List<CertificateInventory> findByUgTeamIdAndDeletedAtIsNullOrderByDomainAsc(Long ugTeamId);
    /** Haftalık erişilebilirlik raporu — takımın aktif + silinmemiş domainleri. */
    List<CertificateInventory> findByTeamIdAndActiveTrueAndDeletedAtIsNullOrderByDomainAsc(Long teamId);
    boolean existsByTeamIdAndActiveTrueAndDeletedAtIsNull(Long teamId);
    boolean existsByUgTeamIdAndActiveTrueAndDeletedAtIsNull(Long ugTeamId);

    // ── İzleme grupları (cert = 7. tür) ────────────────────────────────────────
    /** [teamId, grup adı, sayı] — takım-bazlı; silinmemiş kayıtlar; DB-side GROUP BY. */
    @Query("SELECT c.teamId, c.groupName, COUNT(c) FROM CertificateInventory c WHERE c.groupName IS NOT NULL AND c.groupName <> '' AND c.deletedAt IS NULL GROUP BY c.teamId, c.groupName")
    List<Object[]> groupCountsByTeam();

    /** [platform kodu, sayı] — silinmemiş kayıtlar; Ayarlar → Platformlar kullanım sayacı + silme koruması (2026-09-22). */
    @Query("SELECT c.platform, COUNT(c) FROM CertificateInventory c WHERE c.platform IS NOT NULL AND c.deletedAt IS NULL GROUP BY c.platform")
    List<Object[]> platformCounts();

    /** Bir TAKIMIN grup adını yeniden adlandır. Caller'da @Transactional zorunlu. */
    @Modifying
    @Query("UPDATE CertificateInventory c SET c.groupName = :newName WHERE LOWER(c.groupName) = LOWER(:oldName) AND ((:teamId IS NULL AND c.teamId IS NULL) OR c.teamId = :teamId)")
    int renameGroupForTeam(@Param("teamId") Long teamId, @Param("oldName") String oldName, @Param("newName") String newName);

    /** Bildirim grubu KULLANIM sorgusu — grup silinmeden once "nerede kullaniliyor" ve
     *  toplu tasima icin. Talep uzerine calisir (silme/kullanim ekrani), sweep yolunda DEGIL. */
    java.util.List<CertificateInventory> findByNotificationGroupId(Long notificationGroupId);

    /** Bildirim grubu → referans sayısı (toplu kullanım, 2026-11-12). */
    @Query("SELECT i.notificationGroupId, COUNT(i) FROM CertificateInventory i WHERE i.notificationGroupId IS NOT NULL GROUP BY i.notificationGroupId")
    java.util.List<Object[]> countByNotificationGroup();

    // ── H paketi (2026-11-26): HEDEFLİ yazımlar — okunan varlığın bütünü kaydedilmez ──────────────────────────────────

    /**
     * Sertifika yenileme planı koy / güncelle (sertifika B5 / B7): YALNIZ plan kolonları + plan TABANI (plan anında sunulan
     * sertifikanın parmak izi + bitişi) + "son güncelleyen" künyesi. Silinmiş (eski çöp) satıra yazılmaz. Dönüş: satır sayısı.
     */
    @Modifying
    @Transactional
    @Query("UPDATE CertificateInventory c SET c.renewalPlannedAt = :at, c.renewalPlannedBy = :by, c.renewalPlannedByName = :byName, "
         + "c.renewalPlannedNote = :note, c.renewalPlannedFingerprint = :baseFp, c.renewalPlannedNotAfter = :baseNotAfter, "
         + "c.renewalPlannedRecordedAt = :updatedAt, "
         + "c.updatedAt = :updatedAt, c.updatedBy = :by, c.updatedByName = :byName "
         + "WHERE c.id = :id AND c.deletedAt IS NULL")
    int writeRenewalPlan(@Param("id") Long id, @Param("at") String at, @Param("by") String by, @Param("byName") String byName,
                         @Param("note") String note, @Param("baseFp") String baseFp, @Param("baseNotAfter") String baseNotAfter,
                         @Param("updatedAt") String updatedAt);

    /**
     * Planı KOŞULLU kaldır (kullanıcı): okunan plan hâlâ yerindeyse (tarih + not + taban parmak izi; boş = {@code ""}).
     * 0 satır = arada değişti — çağıran iz yazmaz. "Son güncelleyen" künyesi yazılır.
     */
    @Modifying
    @Transactional
    @Query("UPDATE CertificateInventory c SET c.renewalPlannedAt = NULL, c.renewalPlannedBy = NULL, c.renewalPlannedByName = NULL, "
         + "c.renewalPlannedNote = NULL, c.renewalPlannedFingerprint = NULL, c.renewalPlannedNotAfter = NULL, "
         + "c.renewalPlannedRecordedAt = NULL, "
         + "c.updatedAt = :updatedAt, c.updatedBy = :by, c.updatedByName = :byName "
         + "WHERE c.id = :id AND c.renewalPlannedAt = :seenAt AND COALESCE(c.renewalPlannedNote, '') = :seenNote "
         + "AND COALESCE(c.renewalPlannedFingerprint, '') = :seenFp")
    int clearRenewalPlanIfUnchanged(@Param("id") Long id, @Param("seenAt") String seenAt, @Param("seenNote") String seenNote,
                                    @Param("seenFp") String seenFp, @Param("updatedAt") String updatedAt,
                                    @Param("by") String by, @Param("byName") String byName);

    /**
     * Planı KOŞULLU kapat (sistem — yenileme kontrolde görüldü): yalnız plan kolonları; künye ve {@code updated_at}'e
     * DOKUNULMAZ (kullanıcı düzenlemesi değildir; kim / ne zaman değişiklik geçmişinde "Sistem" olarak durur).
     */
    @Modifying
    @Transactional
    @Query("UPDATE CertificateInventory c SET c.renewalPlannedAt = NULL, c.renewalPlannedBy = NULL, c.renewalPlannedByName = NULL, "
         + "c.renewalPlannedNote = NULL, c.renewalPlannedFingerprint = NULL, c.renewalPlannedNotAfter = NULL, "
         + "c.renewalPlannedRecordedAt = NULL "
         + "WHERE c.id = :id AND c.renewalPlannedAt = :seenAt AND COALESCE(c.renewalPlannedNote, '') = :seenNote "
         + "AND COALESCE(c.renewalPlannedFingerprint, '') = :seenFp")
    int closeRenewalPlanIfUnchanged(@Param("id") Long id, @Param("seenAt") String seenAt, @Param("seenNote") String seenNote,
                                    @Param("seenFp") String seenFp);

    /**
     * Tabansız YENİ plana (bağımsız inceleme, H paketi) ilk görülen sertifikayı taban olarak KOŞULLU yaz: plan hâlâ aynı
     * (tarih + not), tabanı hâlâ boş ve plan bu sürümle yazılmış ({@code renewal_planned_recorded_at} dolu). Künyeye /
     * {@code updated_at}'e dokunulmaz. 0 satır = arada değişti ya da başka yol tabanı yazdı.
     */
    @Modifying
    @Transactional
    @Query("UPDATE CertificateInventory c SET c.renewalPlannedFingerprint = :baseFp, c.renewalPlannedNotAfter = :baseNotAfter "
         + "WHERE c.id = :id AND c.renewalPlannedAt = :seenAt AND COALESCE(c.renewalPlannedNote, '') = :seenNote "
         + "AND c.renewalPlannedFingerprint IS NULL AND c.renewalPlannedRecordedAt IS NOT NULL")
    int adoptRenewalPlanBase(@Param("id") Long id, @Param("seenAt") String seenAt, @Param("seenNote") String seenNote,
                             @Param("baseFp") String baseFp, @Param("baseNotAfter") String baseNotAfter);

    /**
     * Beklenen parmak izini KOŞULLU temizle (sertifika B2): dağıtım tamamlandı (sunulan = beklenen) ya da beklenen sertifika
     * daha yenisiyle değiştirildi. Yalnız okunan değer hâlâ yerindeyse (arada formdan yeni bir beklenen girildiyse dokunulmaz).
     */
    @Modifying
    @Transactional
    @Query("UPDATE CertificateInventory c SET c.expectedFingerprint = NULL WHERE c.id = :id AND c.expectedFingerprint = :seen")
    int clearExpectedFingerprintIfUnchanged(@Param("id") Long id, @Param("seen") String seen);

}
