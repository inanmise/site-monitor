package com.sitemonitor.repository;

import com.sitemonitor.model.AlertEvent;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AlertEventRepository extends JpaRepository<AlertEvent, Long> {

    @Query("SELECT e FROM AlertEvent e WHERE e.domain = :domain AND e.alertType = :alertType AND e.resolved = false ORDER BY e.createdAt DESC")
    List<AlertEvent> findOpenAlerts(String domain, String alertType);

    /** En güncel açık alarm. Aynı (domain, alertType) için BİRDEN ÇOK açık alarm bulunursa (legacy veri veya
     *  withLock'ı aşan bir yarış) tekil-Optional sorgusu {@code IncorrectResultSizeDataAccessException} atıp
     *  o domain'in alarmlarını sessizce düşürürdü; bu List tabanlı sürüm en yenisini (createdAt DESC) döner. */
    default Optional<AlertEvent> findOpenAlert(String domain, String alertType) {
        List<AlertEvent> rows = findOpenAlerts(domain, alertType);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * Nöbet rutini otomatik tamamlama (N-B, 2026-12-25): bir izlemenin anahtarında (küçük harf) verilen türlerden AÇIK alarm
     * sayısı. Okuma hatası çağıranda "sağlıklı değil" sayılır (otomatik tik atılmaz).
     */
    @Query("SELECT COUNT(e) FROM AlertEvent e WHERE e.resolved = false AND LOWER(e.domain) = :key AND e.alertType IN :types")
    long countOpenForKey(@Param("key") String key, @Param("types") Collection<String> types);

    /** Batch lookup — sweep'te N domain için N query yerine tek sorgu. */
    @Query("SELECT e FROM AlertEvent e WHERE e.resolved = false AND e.domain IN :domains")
    List<AlertEvent> findOpenByDomainIn(@Param("domains") Collection<String> domains);

    List<AlertEvent> findByResolvedFalseAndAcknowledgedFalseOrderByCreatedAtDesc();

    List<AlertEvent> findAllByOrderByCreatedAtDesc();
    /** Yönetici özeti (2026-09-12, #20): pencere içinde AÇILAN alarmlar (delta hesabı). */
    List<AlertEvent> findByCreatedAtGreaterThanEqualOrderByCreatedAtDesc(String since);

    /**
     * Gelen kutusu "son 24 saatte çözülenler" (2026-10-09, performans): eskiden 30 günlük TÜM alarmlar yüklenip Java'da
     * süzülüyordu (dakikada bir, her kullanıcı). Aynı anlam: çözülmüş + çözülme anı ≥ resolvedSince + oluşma ≥ createdSince
     * (idx_ae_resolved_at). ISO sabit genişlik → sözlüksel karşılaştırma.
     */
    @org.springframework.data.jpa.repository.Query("SELECT e FROM AlertEvent e WHERE e.resolved = true AND e.resolvedAt >= :resolvedSince"
            + " AND e.createdAt >= :createdSince ORDER BY e.createdAt DESC")
    List<AlertEvent> findResolvedSinceCreatedSince(@org.springframework.data.repository.query.Param("resolvedSince") String resolvedSince,
                                                   @org.springframework.data.repository.query.Param("createdSince") String createdSince);

    /** "Sizin için — bugün" son 24 saat şeridi (2026-09-23): pencere içinde ÇÖZÜLEN alarmlar. */
    List<AlertEvent> findByResolvedAtGreaterThanEqual(String since);

    /**
     * Bildirim kutusu GEÇMİŞİ (2026-10-22, DATA-11): {@code since}'ten beri ÇÖZÜLEN alarmlar, kapsam ve sayfa SQL'de —
     * açılış tarihinden bağımsız (eskiden son 60 günde açılanlar belleğe alınıp süzülüyordu; daha önce açılıp bu ay çözülen
     * alarm hiç görünmüyordu). Kapsam: damgalı takım ya da AKTİF envanterin SY / UG takımı (bildirim kutusunun kuralı).
     * Sıra çözülme anı + kimlik (eşitlikte kararlı sayfa). İndeks: {@code idx_ae_resolved_at}.
     */
    @Query(value = "SELECT e FROM AlertEvent e WHERE e.resolved = true AND e.resolvedAt >= :since"
            + " AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (SELECT 1 FROM CertificateInventory i"
            + " WHERE i.domain = e.domain AND i.active = true AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))"
            + " ORDER BY e.resolvedAt DESC, e.id DESC",
           countQuery = "SELECT COUNT(e) FROM AlertEvent e WHERE e.resolved = true AND e.resolvedAt >= :since"
            + " AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (SELECT 1 FROM CertificateInventory i"
            + " WHERE i.domain = e.domain AND i.active = true AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))")
    Page<AlertEvent> findResolvedHistory(@Param("since") String since, @Param("scoped") boolean scoped,
                                         @Param("scope") Collection<Long> scope, Pageable pageable);

    /**
     * Açık alarmlar, en ACİL önce. Önem METİN olarak saklanıyor: {@code ORDER BY alertLevel DESC} alfabetik
     * sıralayıp WARNING &gt; HIGH &gt; CRITICAL verdiği için kritikler listenin SONUNA düşüyordu ve ilk 5'i gösteren
     * "Sizin için — bugün / Açık alarm" kartı onları hiç göstermiyordu (QA 2026-09-24, ISSUE-001). Sıra açıkça
     * yazılır; bilinmeyen seviye en sona.
     */
    @Query("SELECT e FROM AlertEvent e WHERE e.resolved = false ORDER BY "
         + "CASE UPPER(e.alertLevel) WHEN 'CRITICAL' THEN 0 WHEN 'HIGH' THEN 1 WHEN 'WARNING' THEN 2 "
         + "WHEN 'LOW' THEN 3 WHEN 'INFO' THEN 4 ELSE 5 END, e.createdAt DESC")
    List<AlertEvent> findAllOpenOrderBySeverity();

    /**
     * Takım başına AÇIK alarm sayısı (takım damgasına göre; takım sayaçları {@code /api/admin/teams/stats}, 2026-11-17 perf) —
     * {@link #findAllOpenOrderBySeverity()} tam varlıkları ({@code context_json} dahil) yalnız saymak için okuyordu.
     * Satır: {@code [Long teamId, Long count]}; damgasız alarm sayılmaz.
     */
    @Query("SELECT e.teamId, COUNT(e) FROM AlertEvent e WHERE e.resolved = false AND e.teamId IS NOT NULL GROUP BY e.teamId")
    List<Object[]> countOpenByTeam();

    /**
     * Bir takımın SAHİP olabileceği açık alarmlar (İ3 bağımsız inceleme #8, 2026-12-03): damgası bu takım olanlar + alan adı
     * takımın envanterinde (SY ya da UG) olanlar. Sahiplik çağıranda {@code AlertOwnership} kuralıyla süzülür (bağımsız izleme
     * alarmı envanterden sahip almaz) — bağlam JSON bunun için okunur. Satır: {@code [Long id, Long teamId, String alertType,
     * String contextJson]}.
     */
    @Query("SELECT e.id, e.teamId, e.alertType, e.contextJson FROM AlertEvent e WHERE e.resolved = false AND (e.teamId = :team"
            + " OR e.domain IN (SELECT i.domain FROM CertificateInventory i WHERE i.teamId = :team OR i.ugTeamId = :team))")
    List<Object[]> findOpenOwnershipRowsForTeam(@Param("team") Long team);

    /**
     * Alan adı listesi rozeti (2026-11-17 perf): yalnız VERİLEN alan adlarının verilen türlerdeki AÇIK alarmları, dar satır
     * {@code [String domain, String alertLevel, Boolean acknowledged]} — sıra {@link #findAllOpenOrderBySeverity()} ile AYNI
     * (alan adı başına ilk satır = en şiddetli, aynı seviyede en yeni). Liste ucu her yoklamada BÜTÜN açık alarm varlıklarını
     * okuyordu. Çağıran boş koleksiyonla çağırmaz ve alan adlarını parçalar (≤ 500).
     */
    @Query("SELECT e.domain, e.alertLevel, e.acknowledged FROM AlertEvent e"
         + " WHERE e.resolved = false AND e.alertType IN :types AND e.domain IN :domains ORDER BY "
         + "CASE UPPER(e.alertLevel) WHEN 'CRITICAL' THEN 0 WHEN 'HIGH' THEN 1 WHEN 'WARNING' THEN 2 "
         + "WHEN 'LOW' THEN 3 WHEN 'INFO' THEN 4 ELSE 5 END, e.createdAt DESC")
    List<Object[]> findOpenBadgeRowsByDomainIn(@Param("types") Collection<String> types,
                                               @Param("domains") Collection<String> domains);

    /**
     * İstatistik sayfası yönetici özeti (2026-11-13, performans): AÇIK alarmların dar izdüşümü — tam varlık ({@code context_json}
     * dahil) okunmaz. Sütunlar: {@code [teamId, domain, alertLevel]}.
     */
    @Query("SELECT e.teamId, e.domain, e.alertLevel FROM AlertEvent e WHERE e.resolved = false")
    List<Object[]> findOpenStatRows();

    /**
     * İstatistik sayfası yönetici özeti (2026-11-13): {@code since}'ten bu yana AÇILAN alarmların dar izdüşümü (30 gün / önceki
     * 30 gün farkı). Sütunlar: {@code [teamId, domain, createdAt]}.
     */
    @Query("SELECT e.teamId, e.domain, e.createdAt FROM AlertEvent e WHERE e.createdAt >= :since")
    List<Object[]> findCreatedStatRowsSince(@Param("since") String since);

    /**
     * "Son N günde ne değişti" çözülen alarm sayacı (2026-11-17, performans): {@code since}'ten bu yana ÇÖZÜLEN, sessiz
     * kapanmayan alarmların dar izdüşümü — tam entity ({@code context_json} dahil) okunmaz. Koşul eski Java süzgeciyle aynı:
     * {@code resolved = true} ve {@code resolved_silently} NULL ya da false. Sütunlar: {@code [teamId, domain]}.
     */
    @Query("SELECT e.teamId, e.domain FROM AlertEvent e WHERE e.resolvedAt >= :since AND e.resolved = true "
         + "AND (e.resolvedSilently IS NULL OR e.resolvedSilently = false)")
    List<Object[]> findResolvedStatRowsSince(@Param("since") String since);

    /**
     * Kişisel Panom "Alarm eğilimi" (2026-11-14): {@code since}'ten beri AÇILAN alarmlar — sahip (damgalı takım + hedef) ve UTC
     * saat kovası ({@code yyyy-MM-ddTHH}) başına gruplu sayım; aynı hedefin bir saatte yüz kez açılıp kapanması tek satırdır
     * (ham satır taşınmaz). Kapsam çağıranda (Alarm Geçmişi kuralı: damga ya da envanterin SY / UG'si).
     * İndeks: {@code alert_events(created_at)}. Sütunlar: {@code [teamId, domain, hourBucket, count, criticalCount]}.
     */
    @Query("""
            SELECT e.teamId, e.domain, SUBSTRING(e.createdAt, 1, 13), COUNT(e),
                   SUM(CASE WHEN UPPER(e.alertLevel) = 'CRITICAL' THEN 1 ELSE 0 END)
            FROM AlertEvent e
            WHERE e.createdAt >= :since
            GROUP BY e.teamId, e.domain, SUBSTRING(e.createdAt, 1, 13)
            """)
    List<Object[]> countOpenedByOwnerAndHour(@Param("since") String since);

    /**
     * Kişisel Panom "Alarm eğilimi" (2026-11-14): {@code since}'ten beri KAPANAN alarmlar (açılış tarihinden bağımsız) — sahip
     * ve UTC saat kovası başına gruplu sayım; sessiz kapanışlar (silme / duraklatma) ayrıca sayılır. İndeks:
     * {@code idx_ae_resolved_at}. Sütunlar: {@code [teamId, domain, hourBucket, count, silentCount]}.
     */
    @Query("""
            SELECT e.teamId, e.domain, SUBSTRING(e.resolvedAt, 1, 13), COUNT(e),
                   SUM(CASE WHEN e.resolvedSilently = true THEN 1 ELSE 0 END)
            FROM AlertEvent e
            WHERE e.resolved = true AND e.resolvedAt >= :since
            GROUP BY e.teamId, e.domain, SUBSTRING(e.resolvedAt, 1, 13)
            """)
    List<Object[]> countClosedByOwnerAndHour(@Param("since") String since);

    /**
     * Alarm takım kırılımı ({@code AlertTeamStatsService}, 2026-11-13 performans): AÇIK alarmlar — tam entity ({@code context_json}
     * dahil) yerine yalnız okunan sütunlar (Alarm Geçmişi paneli + İstatistikler 5 dk yoklaması).
     * Sütunlar: {@code [id, teamId, domain, resolved, createdAt]}.
     */
    @Query("SELECT e.id, e.teamId, e.domain, e.resolved, e.createdAt FROM AlertEvent e WHERE e.resolved = false")
    List<Object[]> findOpenTeamStatRows();

    /** {@link #findOpenTeamStatRows} kardeşi: pencerede AÇILAN alarmlar, aynı sütunlar. */
    @Query("SELECT e.id, e.teamId, e.domain, e.resolved, e.createdAt FROM AlertEvent e WHERE e.createdAt >= :since")
    List<Object[]> findTeamStatRowsSince(@Param("since") String since);

    /** Öksüz alarm temizliği (2026-11-06, performans PF3 #3): verilen türlerdeki AÇIK alarmların alan anahtarları (tekil). Tüm açık
     *  alarmları ({@code context_json} dahil) okuyup Java'da süzmek yerine; {@code idx_ae_storm_scan (resolved, alert_type, …)} önekiyle. */
    @Query("SELECT DISTINCT e.domain FROM AlertEvent e WHERE e.resolved = false AND e.alertType IN :types AND e.domain IS NOT NULL")
    List<String> findOpenDomainsByAlertTypes(@Param("types") Collection<String> types);

    /** Genel Bakış kartı "şu an" şeridi (2026-09-19): alan başına EN SON alarm olayı (açık ya da çözülmüş) — tek sorgu. */
    @Query("SELECT a FROM AlertEvent a WHERE a.id IN (SELECT MAX(b.id) FROM AlertEvent b WHERE b.domain IS NOT NULL GROUP BY b.domain)")
    List<AlertEvent> findLatestPerDomain();

    /**
     * Genel Bakış kartı "şu an" şeridi — YALNIZ aktif envanter alanları için alan başına en son alarm (2026-10-09, performans).
     * {@link #findLatestPerDomain} kapanmış alarmlar dahil TÜM geçmişi alan adına göre grupluyordu (alarm satırları hiç
     * silinmez → tablo büyüdükçe yavaşlar ve Genel Bakış ek verisini geciktirir). Küçük envanter üzerinden LATERAL ile alan
     * başına tek indeks araması; kart yalnız aktif envanter alanlarını gösterdiği için sonuç aynı. Sorgu düşerse çağıran eski
     * sorguya döner.
     * <p>Performans 2026-11-06 (PF1 madde 6): {@code ORDER BY e.id DESC LIMIT 1} biçiminde planlayıcı birincil anahtarı geriye
     * tarayıp alan adını SÜZGEÇLE eleyebiliyordu (hiç alarmı olmayan alanda tüm alarm tablosu). {@code MAX(x.id)} bileşik
     * {@code idx_ae_domain_id (domain, id)} dizininde yalnız-dizin aramasıyla bulunur, satır birincil anahtarla alınır; LATERAL
     * gerekmez (H2'de de koşar). Alarmı olmayan alan satır üretmez (eskisi gibi).
     */
    @Query(value = "SELECT a.* FROM certificate_inventory i JOIN alert_events a "
         + "ON a.id = (SELECT MAX(x.id) FROM alert_events x WHERE x.domain = i.domain) "
         + "WHERE i.active = true", nativeQuery = true)
    List<AlertEvent> findLatestForActiveInventoryDomains();

    List<AlertEvent> findByDomainOrderByCreatedAtDesc(String domain);

    List<AlertEvent> findByDomainAndResolvedFalse(String domain);

    /** Tip-kapsamlı açık alarm sorgusu — cert sweep'i sadece cert tiplerini,
     *  uptime recovery sadece ACCESSIBILITY'yi kapatabilsin diye. */
    List<AlertEvent> findByDomainAndAlertTypeInAndResolvedFalse(String domain, Collection<String> alertTypes);

    /** Kontrol Geçmişi v2: aralıkla KESİŞEN alarmlar — aralığın sonundan önce (ya da sonunda) açılmış VE aralığın
     *  başında hâlâ açık ya da aralıkta / sonrasında çözülmüş. 2026-10-22 (DATA-4): eskiden yalnız "içinde AÇILAN veya
     *  içinde ÇÖZÜLEN" alınıyordu — aralıktan önce başlayıp hâlâ süren (ya da aralığın tamamını kaplayan) kesinti hiç
     *  görünmüyor, "Kesinti 0" ve %100 erişilebilirlik yazılıyordu. İstemci kesintiyi aralığa kırpar (OutageTimeline).
     *  Satır↔alarm çıkarımsal eşlemesi client'ta yapılır (check kaydında alertEventId yok, bilinçli).
     *  createdAt/resolvedAt sabit-genişlik ISO → sözlüksel aralık. */
    @Query("SELECT e FROM AlertEvent e WHERE e.domain = :domainKey AND e.alertType IN :types "
         + "AND e.createdAt <= :to "
         + "AND (e.resolved = false OR e.resolvedAt IS NULL OR e.resolvedAt >= :from) "
         + "ORDER BY e.createdAt DESC, e.id DESC")
    List<AlertEvent> findOverlappingForHistory(@Param("domainKey") String domainKey,
                                               @Param("types") Collection<String> types,
                                               @Param("from") String from, @Param("to") String to);

    /**
     * {@link #findOverlappingForHistory} ile aynı kural, veritabanında SINIRLI (dbq2 inceleme D12 — sorgu izleme grafiğinin
     * alarm dönemleri): en yeni {@code page.getPageSize()} satır, yeniden eskiye ({@code id DESC} eşitlik kırıcı). Sayım
     * sorgusu yok (dönüş {@code List}).
     */
    @Query("SELECT e FROM AlertEvent e WHERE e.domain = :domainKey AND e.alertType IN :types "
         + "AND e.createdAt <= :to "
         + "AND (e.resolved = false OR e.resolvedAt IS NULL OR e.resolvedAt >= :from) "
         + "ORDER BY e.createdAt DESC, e.id DESC")
    List<AlertEvent> findOverlappingNewest(@Param("domainKey") String domainKey,
                                           @Param("types") Collection<String> types,
                                           @Param("from") String from, @Param("to") String to, Pageable page);

    // ── Alarm fırtınası (storm) sorguları ──────────────────────────────────────
    /** Pencere-içi açık DOWN incident'ler (kuruluş geneli; StormService TAKIMA süzer, 2026-09-29) — terfi eşiği sayımı + üye geri-bağlama.
     *  idx_ae_storm_scan(resolved, alert_type, created_at) tarafından beslenir; created_at sabit-genişlik ISO → sözlüksel aralık. */
    @Query("SELECT e FROM AlertEvent e WHERE e.resolved = false AND e.alertType IN :types AND e.createdAt >= :since")
    List<AlertEvent> findOpenDownSince(@Param("types") Collection<String> types, @Param("since") String since);

    /** Pencere-içi açık DOWN incident'ler — per-group scope (yalnız verilen grup). */
    @Query("SELECT e FROM AlertEvent e WHERE e.resolved = false AND e.alertType IN :types AND e.createdAt >= :since AND e.groupName = :group")
    List<AlertEvent> findOpenDownSinceInGroup(@Param("types") Collection<String> types, @Param("since") String since, @Param("group") String group);

    /** Storm üyeleri (çözülmüş+açık) — toplu recovery e-postasında "hangi monitörler" listesi için. */
    List<AlertEvent> findByStormId(Long stormId);

    /** Hâlâ down (açık) storm üyeleri — çözülme/histerezis değerlendirmesi + toggle-off geri-bağlama için. */
    List<AlertEvent> findByStormIdAndResolvedFalse(Long stormId);

    /** Storm bağı (KOŞULLU, atomik) — yalnız HÂLÂ AÇIK + bağsız satırı bağlar. linkPeers'ın full-entity save'i
     *  eşzamanlı bir recovery ile çözülmüş bir incident'i diriltebiliyordu; bu koşullu UPDATE onu önler (M6). */
    /** D9: otomatik kapanışın manuel resolve'a karşı serileştirilmesi — yalnız hâlâ AÇIKSA
     *  kapatır; 0 dönerse yarışı başkası kazanmış demektir (ikinci "çözüldü" maili gitmez,
     *  resolvedBy ezilmez). */
    /**
     * Sessiz saat özeti gönderildi (2026-10-01): hâlâ AÇIK alarmlar bu andan itibaren "bildirilmiş" sayılır — günlük
     * yeniden uyarı kadansı özet anından başlar. Tek toplu UPDATE (alarm başına sorgu yok).
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE AlertEvent e SET e.lastReAlertAt = :at WHERE e.id IN :ids AND e.resolved = false")
    int stampNotifiedByQuietDigest(@Param("ids") Collection<Long> ids, @Param("at") String at);

    /** Nöbetçi olarak bildirilen adresler (2026-10-12) — çözüm e-postasının nöbetçi alıcıları; hedefli okuma. */
    @Query(value = "SELECT oncall_emails FROM alert_events WHERE id = :id", nativeQuery = true)
    String findOncallEmails(@Param("id") Long id);

    /** Nöbetçi adreslerini yazar — yalnız bu sütun (varlık kaydı onu ezmez: insertable/updatable=false). */
    @Transactional
    @Modifying
    @Query(value = "UPDATE alert_events SET oncall_emails = :emails WHERE id = :id", nativeQuery = true)
    int setOncallEmails(@Param("id") Long id, @Param("emails") String emails);

    /** Alarm iletimiyle bildirilen adresler (2026-11-05, JSON alıcı takım → adresler) — çözüm postasının iletim alıcıları. */
    @Query(value = "SELECT forward_emails FROM alert_events WHERE id = :id", nativeQuery = true)
    String findForwardEmails(@Param("id") Long id);

    /** İletim damgasını yazar — yalnız bu sütun (varlık kaydı onu ezmez: insertable/updatable=false). Koşulsuz (test / araç). */
    @Transactional
    @Modifying
    @Query(value = "UPDATE alert_events SET forward_emails = :json WHERE id = :id", nativeQuery = true)
    int setForwardEmails(@Param("id") Long id, @Param("json") String json);

    /**
     * İletim damgasını KOŞULLU yazar (2026-11-06): yalnız sütun hâlâ okunan değerse ({@code ForwardEmailStamp} birleştirme
     * yarışı — tutmazsa 0 satır, çağıran yeniden okur). Boş (NULL) damga için {@link #setForwardEmailsIfNull}; iki ayrı sorgu
     * çünkü PostgreSQL türsüz {@code :eski IS NULL} parametresini çözemez.
     */
    @Transactional
    @Modifying
    @Query(value = "UPDATE alert_events SET forward_emails = :json WHERE id = :id AND forward_emails = :old", nativeQuery = true)
    int setForwardEmailsIfUnchanged(@Param("id") Long id, @Param("json") String json, @Param("old") String old);

    /** {@link #setForwardEmailsIfUnchanged} — damga henüz yokken (NULL). */
    @Transactional
    @Modifying
    @Query(value = "UPDATE alert_events SET forward_emails = :json WHERE id = :id AND forward_emails IS NULL", nativeQuery = true)
    int setForwardEmailsIfNull(@Param("id") Long id, @Param("json") String json);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE AlertEvent e SET e.resolved = true, e.resolvedAt = :at, e.resolvedBy = :by "
            + "WHERE e.id = :id AND e.resolved = false")
    int markResolvedIfOpen(@Param("id") Long id, @Param("at") String at, @Param("by") String by);

    /**
     * Bildirim SONRASI damga (2026-10-09) — YALNIZ gönderimin değiştirdiği alanlar, yalnız hâlâ AÇIK satırda.
     * Eskiden gönderim (SMTP + aralık beklemesi) bitince yüklü entity {@code save} ediliyordu: {@code AlertEvent}'te
     * {@code @Version}/{@code @DynamicUpdate} yok, yani TÜM kolonlar yeniden yazılıyor ve gönderim sürerken kullanıcının
     * yaptığı çözüm/onay geri alınıyordu (çözülen alarm yeniden açık). Değerler çağıranın taze okumasından gelir.
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE AlertEvent e SET e.lastReAlertAt = :at, e.realertCount = :realertCount, e.daysRemaining = :days, "
            + "e.notAfter = :notAfter, e.notifiedContacts = :notified WHERE e.id = :id AND e.resolved = false")
    int stampNotificationSentIfOpen(@Param("id") Long id, @Param("at") String at,
                                    @Param("realertCount") Integer realertCount, @Param("days") Integer days,
                                    @Param("notAfter") String notAfter, @Param("notified") String notified);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE AlertEvent e SET e.stormId = :stormId WHERE e.id = :id AND e.resolved = false AND e.stormId IS NULL")
    int linkToStormIfOpen(@Param("id") Long id, @Param("stormId") Long stormId);

    /**
     * Sistem bakımı telafisi (2026-10-02, kullanıcı kararı): açılış bildirimi bakımda SUSTURULMUŞ, hâlâ açık ve onaylanmamış
     * alarmların "ilk bildirim gitti" damgasını sıfırlar → bir sonraki tur INITIAL'ı normal kurallarla BİR kez gönderir
     * ("yarıda kalmış ilk bildirim" dalı — fırtına "unlinked → bireysel INITIAL" deseni). {@code until} = bakım bitişi:
     * bakımdan SONRA gerçekten gönderilmiş bir bildirimin (ör. bitişten sonra gelen eskalasyon) damgası EZİLMEZ.
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE AlertEvent e SET e.lastReAlertAt = NULL WHERE e.id IN :ids AND e.resolved = false "
            + "AND (e.acknowledged IS NULL OR e.acknowledged = false) "
            + "AND (e.lastReAlertAt IS NULL OR e.lastReAlertAt <= :until)")
    int clearInitialStampForCatchUp(@Param("ids") Collection<Long> ids, @Param("until") String until);

    /**
     * Storm bağını kaldır — yalnız hâlâ AÇIK satırda (çözülmüş üyeyi full-save ile diriltmeden).
     *
     * <p>{@code lastReAlertAt} de sıfırlanır: üye storm'a eklenirken bireysel bildirim GİTMEDEN
     * damgalanmıştı (SUPPRESSED); bağ kopunca izleme yolu "bugün zaten gönderildi" deyip bir
     * re-alert aralığı (24 sa) susuyordu — "sonraki sweep bireysel alarm" sözü tutulmuyordu.
     * null damga = "ilk bildirim yarıda kaldı" dalı → sonraki sweep INITIAL'ı hemen gönderir.
     *
     * <p>YALNIZ verilen fırtınanın üyesinde (2026-10-09): koşulda fırtına kimliği yoktu — kapanış, üye listesini okuduktan
     * sonra BAŞKA bir fırtınaya geçmiş satırı o fırtınadan koparıp damgasını sıfırlayabiliyordu (yarışta çift İLK bildirim,
     * diğer fırtınanın üye sayısı yanlış). Çağıran kapattığı fırtınayı verir; bağ değişmişse 0 döner, satıra dokunulmaz.
     * Kapanışın BİLİNEN üyeleri için; geç katılan adımı {@link #unlinkFromStormIfLinked}'i kullanır.
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE AlertEvent e SET e.stormId = null, e.lastReAlertAt = null "
            + "WHERE e.id = :id AND e.resolved = false AND e.stormId = :stormId")
    int unlinkFromStorm(@Param("id") Long id, @Param("stormId") Long stormId);

    /**
     * Fırtına kapanış yarışı (2026-10-09): {@link #unlinkFromStorm} ile aynı ayırma (bağ + ilk bildirim damgası sıfırlanır →
     * sonraki tur bireysel İLK), ama YALNIZ satır hâlâ verilen fırtınaya bağlıysa — başka fırtınaya taşınmış ya da zaten
     * ayrılmış üyeye dokunmaz. Kapanışın geç katılan adımı ve çağıranın bağlanma sonrası denetimi kullanır.
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE AlertEvent e SET e.stormId = null, e.lastReAlertAt = null "
            + "WHERE e.id = :id AND e.resolved = false AND e.stormId = :stormId")
    int unlinkFromStormIfLinked(@Param("id") Long id, @Param("stormId") Long stormId);

    /**
     * Eski (kuruluş geneli) fırtına üyesini takımının fırtınasına TAŞI (2026-09-29, O-3) — yalnız hâlâ AÇIK ve hâlâ eski
     * fırtınaya bağlı satırda (koşullu, atomik). {@code lastReAlertAt} korunur: üye fırtına postasıyla zaten bildirildi.
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE AlertEvent e SET e.stormId = :toStormId WHERE e.id = :id AND e.resolved = false AND e.stormId = :fromStormId")
    int moveToStormIfOpen(@Param("id") Long id, @Param("fromStormId") Long fromStormId, @Param("toStormId") Long toStormId);

    /**
     * Eski fırtına üyesini fırtınadan çöz ama "BİLDİRİLDİ" say (2026-09-29, O-3): {@link #unlinkFromStorm}'un tersine
     * {@code lastReAlertAt} sıfırlanmaz, fırtınanın son toplu bildirim anına damgalanır → sonraki tur "yarım kalmış ilk
     * bildirim" diye TEK TEK INITIAL göndermez; bireysel günlük yeniden uyarı kadansı o andan sürer. Yalnız hâlâ ESKİ
     * fırtınaya bağlı satırda (D-b7): üst üste binen ikinci emeklilik koşusu, birincinin takım fırtınasına taşıdığı
     * üyeyi fırtınadan KOPARMAZ.
     */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE AlertEvent e SET e.stormId = null, e.lastReAlertAt = :notifiedAt "
            + "WHERE e.id = :id AND e.resolved = false AND e.stormId = :fromStormId")
    int releaseFromStormAsNotified(@Param("id") Long id, @Param("fromStormId") Long fromStormId,
                                   @Param("notifiedAt") String notifiedAt);

    // 2026-10-07: findOpenAlertsOnSoftDeletedDomains KALDIRILDI — envanter silmesi kalıcı (alarmlar silme anında kapanır),
    // eski çöp kutusu tek seferlik temizlikte (DeletedRecordsPurge) alarmlarıyla birlikte kapandı; açılış telafisi ölüydü.

    @Query("SELECT DISTINCT e.domain FROM AlertEvent e WHERE e.resolved = false AND NOT EXISTS (SELECT n FROM NotificationLog n WHERE n.alertEventId = e.id AND n.emailStatus = 'SENT')")
    List<String> findDomainsWithUnnotifiedOpenAlerts();

    /**
     * O-A3-5 (2026-09-29): ilk bildirimi HİÇ gitmemiş ({@code lastReAlertAt} null) açık olaylar, verilen türlerde — bakım
     * penceresinde açılan değişiklik alarmlarının (DNS_CHANGED / DOMAINMON_CHANGED) pencere bitince bildirilmesi için.
     * Yalnız okuma, dar indeksli (resolved + alert_type).
     *
     * <p>ONAYLANMIŞ olay HARİÇ (2026-10-09, sonsuz döngü düzeltmesi): {@code processConfirmedOutage} onaylı olayda hiçbir
     * şey göndermez ve damga da yazmaz ({@code if (acked) return;}). Bu türler elle kapandığından onaylı, hiç bildirilmemiş
     * olay her pod'da DAKİKADA BİR kilit yazıp boş değerlendirmeye giriyordu — kapatılana dek. Onayı düşen olay (seviye
     * terfisi {@code acknowledged=false} yazar) yeniden listeye girer: ertelenmiş ilk bildirim davranışı aynen korunur.
     * {@code acknowledged} NULLABLE — null onaysız sayılır (O6, {@code Boolean.TRUE.equals} ile aynı).
     */
    @Query("SELECT e FROM AlertEvent e WHERE e.alertType IN :alertTypes AND e.resolved = false "
            + "AND e.lastReAlertAt IS NULL AND (e.acknowledged IS NULL OR e.acknowledged = false)")
    List<AlertEvent> findUnacknowledgedOpenAwaitingInitial(@Param("alertTypes") Collection<String> alertTypes);

    /**
     * D-7 / D-c11 (2026-09-29): pencerede GERÇEKTEN kurtarılarak kapanan alarm sayısı, tür başına — sessiz kapanışlar
     * ({@code resolvedSilently = true}: izleme silindi / duraklatıldı / envanter pasif / tür bildirimi kapalı) KURTARMA
     * değildir, haftalık "çözülen" sayısına ve MTTR'a girmez. Takım kapsamı {@code findFiltered} ile aynı yüklem.
     */
    @Query("""
            SELECT e.alertType, COUNT(e) FROM AlertEvent e
            WHERE e.resolved = true
              AND e.resolvedAt >= :resolvedSince AND e.resolvedAt <= :resolvedUntil
              AND (e.resolvedSilently IS NULL OR e.resolvedSilently = false)
              AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                      SELECT 1 FROM CertificateInventory i
                       WHERE i.domain = e.domain
                         AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
            GROUP BY e.alertType
            """)
    List<Object[]> countRecoveredByType(@Param("resolvedSince") String resolvedSince,
                                        @Param("resolvedUntil") String resolvedUntil,
                                        @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    /**
     * İzleme sayfasının Alarmlar görünümü — "en çok alarm üreten izlemeler" (2026-11-19): {@code since} sonrasında açılan
     * alarmlar alan adı × damgalı takım başına {@code [domain, teamId, adet, en yeni id, açık adet]}, adede göre azalan;
     * tavan {@code pageable}. Takım kapsamı {@link #ALERT_LIST_FIND} ile AYNI yüklem. İndeks: {@code idx_ae_created_at}
     * aralığı + tip süzgeci.
     */
    @Query("""
            SELECT e.domain, e.teamId, COUNT(e), MAX(e.id), SUM(CASE WHEN e.resolved = false THEN 1 ELSE 0 END)
              FROM AlertEvent e
             WHERE e.alertType IN :types AND e.createdAt >= :since AND e.domain IS NOT NULL
               AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                       SELECT 1 FROM CertificateInventory i
                        WHERE i.domain = e.domain
                          AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
             GROUP BY e.domain, e.teamId
             ORDER BY COUNT(e) DESC, MAX(e.id) DESC
            """)
    List<Object[]> topDomainsByAlertCount(@Param("types") Collection<String> types, @Param("since") String since,
                                          @Param("scoped") boolean scoped, @Param("scope") List<Long> scope,
                                          Pageable pageable);

    // ── Alarm Geçmişi listesinin dört sorgusu — gövdeler SABİTTE (2026-10-04) ────────────────────────────────────
    // Metinler önceki @Query dizeleriyle BİREBİR aynı; tek fark: "7/24'e gidenler" süzgecinin (…Noc ikizleri) aynı
    // gövdeyi paylaşabilmesi. İkizler YALNIZ {@link #NOC_SENT_FILTER} ekler — ayrışamazlar
    // (AlertEventNocFilterQueryTest).
    String ALERT_LIST_FIND = """
            SELECT e FROM AlertEvent e
            WHERE (:resolved IS NULL OR e.resolved = :resolved)
              AND (:since IS NULL OR e.createdAt >= :since)
              AND (:until IS NULL OR e.createdAt <= :until)
              AND (:resolvedSince IS NULL OR e.resolvedAt >= :resolvedSince)
              AND (:resolvedUntil IS NULL OR e.resolvedAt <= :resolvedUntil)
              AND (:activeFrom IS NULL OR e.resolved = false OR e.resolvedAt >= :activeFrom)
              AND (:domain IS NULL OR e.domain = :domain)
              AND (:alertType IS NULL OR e.alertType = :alertType)
              AND (:typeScoped = FALSE OR e.alertType IN :types)
              AND (:q IS NULL OR LOWER(e.domain) LIKE :q ESCAPE '!')
              AND (:level IS NULL OR e.alertLevel = :level)
              AND (:acknowledged IS NULL OR e.acknowledged = :acknowledged)
              AND (:teamId IS NULL OR e.teamId = :teamId OR EXISTS (
                      SELECT 1 FROM CertificateInventory ti
                       WHERE ti.domain = e.domain
                         AND (ti.teamId = :teamId OR ti.ugTeamId = :teamId)))
              AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                      SELECT 1 FROM CertificateInventory i
                       WHERE i.domain = e.domain
                         AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
            """;

    String ALERT_LIST_TYPE_COUNT = """
            SELECT e.alertType, COUNT(e) FROM AlertEvent e
            WHERE (:resolved IS NULL OR e.resolved = :resolved)
              AND (:since IS NULL OR e.createdAt >= :since)
              AND (:until IS NULL OR e.createdAt <= :until)
              AND (:resolvedSince IS NULL OR e.resolvedAt >= :resolvedSince)
              AND (:resolvedUntil IS NULL OR e.resolvedAt <= :resolvedUntil)
              AND (:activeFrom IS NULL OR e.resolved = false OR e.resolvedAt >= :activeFrom)
              AND (:domain IS NULL OR e.domain = :domain)
              AND (:typeScoped = FALSE OR e.alertType IN :types)
              AND (:q IS NULL OR LOWER(e.domain) LIKE :q ESCAPE '!')
              AND (:level IS NULL OR e.alertLevel = :level)
              AND (:acknowledged IS NULL OR e.acknowledged = :acknowledged)
              AND (:teamId IS NULL OR e.teamId = :teamId OR EXISTS (
                      SELECT 1 FROM CertificateInventory ti
                       WHERE ti.domain = e.domain
                         AND (ti.teamId = :teamId OR ti.ugTeamId = :teamId)))
              AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                      SELECT 1 FROM CertificateInventory i
                       WHERE i.domain = e.domain
                         AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
            """;

    String ALERT_LIST_FACETS = """
            SELECT e.alertLevel, e.acknowledged, COUNT(e) FROM AlertEvent e
            WHERE (:resolved IS NULL OR e.resolved = :resolved)
              AND (:since IS NULL OR e.createdAt >= :since)
              AND (:until IS NULL OR e.createdAt <= :until)
              AND (:resolvedSince IS NULL OR e.resolvedAt >= :resolvedSince)
              AND (:resolvedUntil IS NULL OR e.resolvedAt <= :resolvedUntil)
              AND (:activeFrom IS NULL OR e.resolved = false OR e.resolvedAt >= :activeFrom)
              AND (:domain IS NULL OR e.domain = :domain)
              AND (:alertType IS NULL OR e.alertType = :alertType)
              AND (:typeScoped = FALSE OR e.alertType IN :types)
              AND (:q IS NULL OR LOWER(e.domain) LIKE :q ESCAPE '!')
              AND (:teamId IS NULL OR e.teamId = :teamId OR EXISTS (
                      SELECT 1 FROM CertificateInventory ti
                       WHERE ti.domain = e.domain
                         AND (ti.teamId = :teamId OR ti.ugTeamId = :teamId)))
              AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                      SELECT 1 FROM CertificateInventory i
                       WHERE i.domain = e.domain
                         AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
            """;

    String ALERT_LIST_STALE = """
            SELECT COUNT(e) FROM AlertEvent e
            WHERE (:resolved IS NULL OR e.resolved = :resolved)
              AND e.createdAt < :staleBefore
              AND (:domain IS NULL OR e.domain = :domain)
              AND (:alertType IS NULL OR e.alertType = :alertType)
              AND (:typeScoped = FALSE OR e.alertType IN :types)
              AND (:q IS NULL OR LOWER(e.domain) LIKE :q ESCAPE '!')
              AND (:teamId IS NULL OR e.teamId = :teamId OR EXISTS (
                      SELECT 1 FROM CertificateInventory ti
                       WHERE ti.domain = e.domain
                         AND (ti.teamId = :teamId OR ti.ugTeamId = :teamId)))
              AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                      SELECT 1 FROM CertificateInventory i
                       WHERE i.domain = e.domain
                         AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
            """;

    /**
     * "7/24'e gidenler" (2026-10-04): alarmın 7/24 AÇILIŞ teslimi gitmiş sayılan durumda — {@code noc_deliveries} satırı
     * ({@code phase = OPEN}, durum SENT / SENT_VIA_STORM / QUEUED_RETRY…; {@code NocAlertFacts.sent} ile aynı kural).
     * İndeks: {@code idx_noc_delivery_alert}.
     */
    String NOC_SENT_FILTER = """
              AND EXISTS (SELECT 1 FROM NocDelivery nd
                           WHERE nd.alertEventId = e.id AND nd.phase = 'OPEN'
                             AND (nd.status LIKE 'SENT%' OR nd.status LIKE 'QUEUED_RETRY%'))
            """;

    /** {@link #findFiltered} + yalnız 7/24'e gidenler. Parametreler aynı. */
    @Query(ALERT_LIST_FIND + NOC_SENT_FILTER)
    Page<AlertEvent> findFilteredNoc(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("resolvedUntil") String resolvedUntil,
            @Param("activeFrom") String activeFrom,
            @Param("domain") String domain,
            @Param("alertType") String alertType,
            @Param("typeScoped") boolean typeScoped,
            @Param("types") java.util.Collection<String> types,
            @Param("q") String q,
            @Param("level") String level,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("scoped") boolean scoped,
            @Param("scope") List<Long> scope,
            Pageable pageable);

    /** {@link #countFilteredByType} + yalnız 7/24'e gidenler. */
    @Query(ALERT_LIST_TYPE_COUNT + NOC_SENT_FILTER + "GROUP BY e.alertType")
    List<Object[]> countFilteredByTypeNoc(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("resolvedUntil") String resolvedUntil,
            @Param("activeFrom") String activeFrom,
            @Param("domain") String domain,
            @Param("typeScoped") boolean typeScoped,
            @Param("types") java.util.Collection<String> types,
            @Param("q") String q,
            @Param("level") String level,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("scoped") boolean scoped,
            @Param("scope") List<Long> scope);

    /** {@link #countFacets} + yalnız 7/24'e gidenler. */
    @Query(ALERT_LIST_FACETS + NOC_SENT_FILTER + "GROUP BY e.alertLevel, e.acknowledged")
    List<Object[]> countFacetsNoc(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("resolvedUntil") String resolvedUntil,
            @Param("activeFrom") String activeFrom,
            @Param("domain") String domain,
            @Param("alertType") String alertType,
            @Param("typeScoped") boolean typeScoped,
            @Param("types") java.util.Collection<String> types,
            @Param("q") String q,
            @Param("teamId") Long teamId,
            @Param("scoped") boolean scoped,
            @Param("scope") List<Long> scope);

    /** {@link #countStale} + yalnız 7/24'e gidenler. */
    @Query(ALERT_LIST_STALE + NOC_SENT_FILTER)
    long countStaleNoc(
            @Param("resolved") Boolean resolved,
            @Param("staleBefore") String staleBefore,
            @Param("domain") String domain,
            @Param("alertType") String alertType,
            @Param("typeScoped") boolean typeScoped,
            @Param("types") java.util.Collection<String> types,
            @Param("q") String q,
            @Param("teamId") Long teamId,
            @Param("scoped") boolean scoped,
            @Param("scope") List<Long> scope);

    /**
     * 7/24 konsolu (2026-10-04): AÇIK alarmlar + pencerede ({@code since} sonrası) açılanlar, en yeni önce; tavan
     * {@code pageable} ile (konsol bir "canlı" görünümdür — tüm geçmiş değil). İndeks: {@code idx_ae_resolved} + created_at.
     */
    @Query("SELECT e FROM AlertEvent e WHERE e.resolved = false OR e.createdAt >= :since ORDER BY e.createdAt DESC, e.id DESC")
    List<AlertEvent> findOpenOrCreatedSince(@Param("since") String since, Pageable pageable);

    /**
     * Merkezi izleme alarm akışı (2026-10-30): AÇIK alarmlar + {@code since} sonrasında ÇÖZÜLENLER (UTC ISO, sözlüksel
     * karşılaştırma), en yeni açılış önce; tavan {@code pageable}. İndeks: {@code idx_ae_resolved} + {@code idx_ae_resolved_at}.
     */
    @Query("SELECT e FROM AlertEvent e WHERE e.resolved = false OR (e.resolvedAt IS NOT NULL AND e.resolvedAt >= :since) "
            + "ORDER BY e.createdAt DESC, e.id DESC")
    List<AlertEvent> findOpenOrResolvedSince(@Param("since") String since, Pageable pageable);

    /**
     * Takım kesinti takvimi (2026-11-19): {@code types} (kesinti ailesi) alarmlarından ayın {@code [start, end)} penceresiyle
     * KESİŞENLER — açılış &lt; bitiş VE (pencerede açıldı YA DA hâlâ açık YA DA başlangıçta/sonrasında çözüldü). Damgalar UTC
     * ISO metni, sözlüksel karşılaştırma. DAR sütunlar: {@code [id, domain, alertType, alertLevel, teamId, createdAt,
     * resolvedAt, resolved, contextJson]} — bağlam YALNIZ {@code contextTypes} türlerinde okunur (sahipliği bağlamdaki
     * bağımsızlık işaretine bağlı türler: envanter türevi olabilen Port / DNS / Erişilebilirlik); diğerlerinde NULL. Kararlı
     * sıra (id), tavan {@code pageable}. İndeks: {@code idx_ae_created_at} + {@code idx_ae_resolved_at} (BitmapOr).
     */
    // Sorgu sınırı 15 sn: aşılırsa takvim 503 "okunamadı" der (havuzun uzun soket sınırına kalmaz).
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "15000"))
    @Query("""
            SELECT e.id, e.domain, e.alertType, e.alertLevel, e.teamId, e.createdAt, e.resolvedAt, e.resolved,
                   CASE WHEN e.alertType IN :contextTypes THEN e.contextJson ELSE NULL END
              FROM AlertEvent e
             WHERE e.alertType IN :types
               AND e.createdAt < :end
               AND (e.createdAt >= :start OR e.resolved = false OR e.resolvedAt >= :start)
             ORDER BY e.id
            """)
    List<Object[]> findOutageCalendarRows(@Param("types") Collection<String> types,
                                          @Param("contextTypes") Collection<String> contextTypes,
                                          @Param("start") String start, @Param("end") String end, Pageable pageable);

    /**
     * Haftalık raporun "Sistemden ekle → kesintiler" listesi (2026-11-26, P15): {@link #findOutageCalendarRows} ile AYNI dar
     * sütunlar ve pencere kuralı (haftayla kesişen: {@code created_at < son ∧ (created_at ≥ baş ∨ açık ∨ resolved_at ≥ baş)}),
     * ama TAKIMA ön süzülmüş — damga takım ya da alan adının envanter SY / UG'si (Alarm Geçmişi listesinin geniş kuralı).
     * Kesin sahiplik çağıranda ({@code AlertOwnership.ownerTeamIds}). En yeni önce ({@code created_at DESC, id DESC}), tavan
     * {@code pageable}.
     *
     * <p>Tek sorgu yerine ÜÇ ayrık parça (2026-11-26, inceleme D9 — gerçek PostgreSQL planı ile ölçüldü): tek sorgunun
     * {@code ORDER BY created_at DESC LIMIT} biçimi takımın haftada tavandan az kesintisi olduğunda (olağan durum)
     * {@code idx_ae_created_at} üzerinde GERİ YÖNLÜ tarama seçiyor ve yılın tüm alarmlarını okuyordu (300 000 satırlık
     * laboratuvarda 296 949 satır). Parçalar, her biri kendi dizininden, aynı kümeyi verir:
     * <ol>
     *   <li>{@link #findWeeklyOutageRowsOpenedIn} — hafta İÇİNDE açılan ({@code baş ≤ created_at < son}; tarama haftayla
     *   sınırlı);</li>
     *   <li>{@link #findWeeklyOutageRowsStillOpen} — haftadan ÖNCE açılıp hâlâ açık ({@code resolved = false});</li>
     *   <li>{@link #findWeeklyOutageRowsResolvedSince} — haftadan önce açılıp hafta başından SONRA çözülen
     *   ({@code resolved = true ∧ resolved_at ≥ baş}).</li>
     * </ol>
     * Birinci parçanın her satırı ({@code created_at ≥ baş}) diğerlerinin her satırından ({@code < baş}) yenidir; sonuç =
     * birinci parça, ardından ikinci ve üçüncünün sıralı birleşimi, tavanda kesilir ({@link #mergeWeeklyOutageParts}) — tek
     * sorgunun ilk N satırıyla BİREBİR aynı. Önceki parça tavanı doldurduysa sonrakiler sorulmaz. Her parçanın sorgu sınırı
     * 5 sn. Bilinen sınır: çok eski bir haftada üçüncü parça o haftadan bu yana çözülen alarmları okur (Kesinti Takvimi ile
     * aynı pencere kuralı; "Sistemden ekle" düzenleme penceresindeki haftalar için kullanılır).
     */
    default List<Object[]> findWeeklyOutageRows(Collection<String> types, Collection<String> contextTypes, Long team,
                                                String start, String end, Pageable pageable) {
        int limit = pageable == null || pageable.isUnpaged() ? Integer.MAX_VALUE : pageable.getPageSize();
        if (limit <= 0) return List.of();
        List<Object[]> openedIn = findWeeklyOutageRowsOpenedIn(types, contextTypes, team, start, end,
                org.springframework.data.domain.PageRequest.of(0, limit));
        int remaining = limit - openedIn.size();
        if (remaining <= 0) return mergeWeeklyOutageParts(openedIn, List.of(), List.of(), limit);
        org.springframework.data.domain.Pageable rest = org.springframework.data.domain.PageRequest.of(0, remaining);
        List<Object[]> stillOpen = findWeeklyOutageRowsStillOpen(types, contextTypes, team, start, rest);
        List<Object[]> resolvedSince = findWeeklyOutageRowsResolvedSince(types, contextTypes, team, start, rest);
        return mergeWeeklyOutageParts(openedIn, stillOpen, resolvedSince, limit);
    }

    /**
     * Üç parçayı tek sorgunun sırasında birleştirir: hafta içinde açılanlar (zaten sıralı), ardından haftadan önce açılan iki
     * kolun {@code created_at DESC, id DESC} birleşimi; en çok {@code limit} satır. Satır biçimi
     * {@link #findWeeklyOutageRows} ile aynı (0 = id, 5 = created_at).
     */
    static List<Object[]> mergeWeeklyOutageParts(List<Object[]> openedIn, List<Object[]> stillOpen,
                                                 List<Object[]> resolvedSince, int limit) {
        List<Object[]> out = new java.util.ArrayList<>(Math.min(limit, openedIn.size() + stillOpen.size() + resolvedSince.size()));
        for (Object[] r : openedIn) {
            if (out.size() >= limit) return out;
            out.add(r);
        }
        List<Object[]> before = new java.util.ArrayList<>(stillOpen.size() + resolvedSince.size());
        before.addAll(stillOpen);
        before.addAll(resolvedSince);
        before.sort(WEEKLY_OUTAGE_ORDER);
        for (Object[] r : before) {
            if (out.size() >= limit) break;
            out.add(r);
        }
        return out;
    }

    /** {@code created_at DESC, id DESC} — tek sorgunun ORDER BY'ı (dizgi karşılaştırması, veritabanıyla aynı ISO biçim). */
    java.util.Comparator<Object[]> WEEKLY_OUTAGE_ORDER = (a, b) -> {
        String ca = a[5] == null ? "" : a[5].toString(), cb = b[5] == null ? "" : b[5].toString();
        int c = cb.compareTo(ca);
        if (c != 0) return c;
        long ia = a[0] instanceof Number n ? n.longValue() : Long.MIN_VALUE;
        long ib = b[0] instanceof Number n ? n.longValue() : Long.MIN_VALUE;
        return Long.compare(ib, ia);
    };

    /**
     * Nöbet rutini "kritik alarm sonrası" koşulu (2026-12-24, N-A): {@code [start, end)} aralığında AÇILMIŞ ve şu anki seviyesi
     * {@code CRITICAL} olan alarmlar, takıma ön süzülmüş (damga takım ya da alan adının envanter SY / UG'si — kesin sahiplik
     * çağıranda {@code AlertOwnership.ownerTeamIds}). Aralık en çok 32 gün; en yeni önce ({@code created_at DESC, id DESC}),
     * tavan {@code page}; 5 sn sorgu sınırı. Bağlam JSON'u bağımsızlık işareti için gerekir (satırlar az: kritik + takım + gün).
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("""
            SELECT e.id, e.domain, e.alertType, e.alertLevel, e.teamId, e.createdAt, e.resolvedAt, e.resolved, e.contextJson
              FROM AlertEvent e
             WHERE e.alertLevel = 'CRITICAL'
               AND e.createdAt >= :start AND e.createdAt < :end
               AND (e.teamId = :team OR EXISTS (
                       SELECT 1 FROM CertificateInventory ti
                        WHERE ti.domain = e.domain AND (ti.teamId = :team OR ti.ugTeamId = :team)))
             ORDER BY e.createdAt DESC, e.id DESC
            """)
    List<Object[]> findCriticalOpenedRowsForTeam(@Param("team") Long team, @Param("start") String start,
                                                 @Param("end") String end, Pageable page);

    /** Kesinti adayları, 1. parça: hafta içinde açılanlar ({@link #findWeeklyOutageRows}). */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("""
            SELECT e.id, e.domain, e.alertType, e.alertLevel, e.teamId, e.createdAt, e.resolvedAt, e.resolved,
                   CASE WHEN e.alertType IN :contextTypes THEN e.contextJson ELSE NULL END
              FROM AlertEvent e
             WHERE e.alertType IN :types
               AND e.createdAt >= :start AND e.createdAt < :end
               AND (e.teamId = :team OR EXISTS (
                       SELECT 1 FROM CertificateInventory ti
                        WHERE ti.domain = e.domain AND (ti.teamId = :team OR ti.ugTeamId = :team)))
             ORDER BY e.createdAt DESC, e.id DESC
            """)
    List<Object[]> findWeeklyOutageRowsOpenedIn(@Param("types") Collection<String> types,
                                                @Param("contextTypes") Collection<String> contextTypes,
                                                @Param("team") Long team,
                                                @Param("start") String start, @Param("end") String end, Pageable pageable);

    /** Kesinti adayları, 2. parça: haftadan önce açılıp hâlâ açık ({@link #findWeeklyOutageRows}). */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("""
            SELECT e.id, e.domain, e.alertType, e.alertLevel, e.teamId, e.createdAt, e.resolvedAt, e.resolved,
                   CASE WHEN e.alertType IN :contextTypes THEN e.contextJson ELSE NULL END
              FROM AlertEvent e
             WHERE e.alertType IN :types
               AND e.resolved = false
               AND e.createdAt < :start
               AND (e.teamId = :team OR EXISTS (
                       SELECT 1 FROM CertificateInventory ti
                        WHERE ti.domain = e.domain AND (ti.teamId = :team OR ti.ugTeamId = :team)))
             ORDER BY e.createdAt DESC, e.id DESC
            """)
    List<Object[]> findWeeklyOutageRowsStillOpen(@Param("types") Collection<String> types,
                                                 @Param("contextTypes") Collection<String> contextTypes,
                                                 @Param("team") Long team,
                                                 @Param("start") String start, Pageable pageable);

    /**
     * Kesinti adayları, 3. parça: haftadan önce açılıp hafta başından sonra çözülen ({@link #findWeeklyOutageRows}).
     * {@code resolved} NOT NULL'dır; {@code resolved = true} ikinci parçayla ayrık tutar (açık satırın {@code resolved_at}'i
     * dolu olsa bile ikinci parçadadır — tek sorgu onu bir kez verirdi).
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("""
            SELECT e.id, e.domain, e.alertType, e.alertLevel, e.teamId, e.createdAt, e.resolvedAt, e.resolved,
                   CASE WHEN e.alertType IN :contextTypes THEN e.contextJson ELSE NULL END
              FROM AlertEvent e
             WHERE e.alertType IN :types
               AND e.resolvedAt >= :start
               AND e.resolved = true
               AND e.createdAt < :start
               AND (e.teamId = :team OR EXISTS (
                       SELECT 1 FROM CertificateInventory ti
                        WHERE ti.domain = e.domain AND (ti.teamId = :team OR ti.ugTeamId = :team)))
             ORDER BY e.createdAt DESC, e.id DESC
            """)
    List<Object[]> findWeeklyOutageRowsResolvedSince(@Param("types") Collection<String> types,
                                                     @Param("contextTypes") Collection<String> contextTypes,
                                                     @Param("team") Long team,
                                                     @Param("start") String start, Pageable pageable);

    /**
     * Alarm Geçmişi listesi. {@code activeFrom} (2026-09-28, "aralıkta aktif olanlar" kipi): verilirse alarm, o andan
     * SONRA hâlâ açıksa ya da o anda/sonrasında çözüldüyse girer — {@code until} ile birlikte "pencereyle KESİŞEN"
     * (açılış ≤ bitiş VE (açık YA DA çözüm ≥ başlangıç)) koşulunu kurar; önceki haftadan devredenler de listelenir.
     * Çağıran bu kipte {@code since}'ı (açılış alt sınırı) null geçer. Yüklem haftalık kesinti raporunun üç sorgulu
     * birleşimiyle ({@code WeeklyOutageReportService.loadWeekAlarms}) aynı kümeyi verir (açık = {@code resolved=false}).
     * İndeks: {@code idx_ae_resolved} + {@code idx_ae_resolved_at} (BitmapOr). Karşılaştırma yalnız — fonksiyon yok,
     * null parametre CAST gerektirmez (RepositoryNullableParamCastTest).
     */
    @Query(ALERT_LIST_FIND)
    Page<AlertEvent> findFiltered(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("resolvedUntil") String resolvedUntil,
            @Param("activeFrom") String activeFrom,
            @Param("domain") String domain,
            @Param("alertType") String alertType,
            @Param("typeScoped") boolean typeScoped,
            @Param("types") java.util.Collection<String> types,
            @Param("q") String q,
            @Param("level") String level,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("scoped") boolean scoped,
            @Param("scope") List<Long> scope,
            Pageable pageable);

    /** Tip filtre pill'lerinin canlı sayıları — findFiltered ile aynı filtreler (aralıkta-aktif kipi dahil),
     *  alertType HARİÇ (sayılar her zaman tüm tipleri gösterir). */
    @Query(ALERT_LIST_TYPE_COUNT + "GROUP BY e.alertType")
    List<Object[]> countFilteredByType(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("resolvedUntil") String resolvedUntil,
            @Param("activeFrom") String activeFrom,
            @Param("domain") String domain,
            @Param("typeScoped") boolean typeScoped,
            @Param("types") java.util.Collection<String> types,
            @Param("q") String q,
            @Param("level") String level,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("scoped") boolean scoped,
            @Param("scope") List<Long> scope);

    // ── Executive haftalık özet (WeeklyReportKpiService) — alertLevel-bazlı sayımlar ──
    //    (findFiltered/countFilteredByType alertType'a göre filtreler, alertLevel'a göre DEĞİL.)
    //    Her sorgu, findFiltered'daki takım-kapsam EXISTS yüklemini taşır (teamId + domain→envanter SY/UG).

    /**
     * {@code since}'ten beri AÇILAN alarm sayısı — tüm türler (sertifika + dokuz izleme türü), kapsamsız (giriş sayfası
     * kullanım istatistikleri, 2026-10-04). Tek COUNT ({@code idx_ae_created_at}); satır taşınmaz.
     */
    @Query("SELECT COUNT(e) FROM AlertEvent e WHERE e.createdAt >= :since")
    long countCreatedSince(@Param("since") String since);

    /** Verilen seviyede {@code asOf} anı itibarıyla AÇIK alarm sayısı (createdAt ≤ asOf, o an çözülmemiş) — takım kapsamlı.
     *  As-of semantiği geçmiş hafta için de yeniden hesaplanabilir → skor hafta-üstü delta'sı gerçek olur. */
    @Query("""
            SELECT COUNT(e) FROM AlertEvent e
            WHERE e.alertLevel = :level
              AND e.createdAt <= :asOf
              AND (e.resolvedAt IS NULL OR e.resolvedAt > :asOf)
              AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                      SELECT 1 FROM CertificateInventory i
                       WHERE i.domain = e.domain
                         AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
            """)
    long countOpenByLevelAsOf(@Param("level") String level, @Param("asOf") String asOf,
                              @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    /** Verilen seviyede, pencerede AÇILAN alarm sayısı (createdAt ∈ [since, until]) — takım kapsamlı. */
    @Query("""
            SELECT COUNT(e) FROM AlertEvent e
            WHERE e.alertLevel = :level
              AND e.createdAt >= :since AND e.createdAt <= :until
              AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                      SELECT 1 FROM CertificateInventory i
                       WHERE i.domain = e.domain
                         AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
            """)
    long countByLevelOpenedBetween(@Param("level") String level, @Param("since") String since,
                                   @Param("until") String until, @Param("scoped") boolean scoped,
                                   @Param("scope") List<Long> scope);

    /** Verilen seviyede, pencerede ÇÖZÜLEN alarm sayısı (resolved, resolvedAt ∈ [since, until]) — takım kapsamlı. */
    @Query("""
            SELECT COUNT(e) FROM AlertEvent e
            WHERE e.alertLevel = :level AND e.resolved = true
              AND e.resolvedAt >= :since AND e.resolvedAt <= :until
              AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                      SELECT 1 FROM CertificateInventory i
                       WHERE i.domain = e.domain
                         AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
            """)
    long countByLevelResolvedBetween(@Param("level") String level, @Param("since") String since,
                                     @Param("until") String until, @Param("scoped") boolean scoped,
                                     @Param("scope") List<Long> scope);

    /** Domain rename: alarm geçmişini yeni domain'e taşı.
     *  Caller'da @Transactional zorunlu. */
    @Modifying
    @Query("UPDATE AlertEvent e SET e.domain = :newDomain WHERE e.domain = :oldDomain")
    int renameDomain(@Param("oldDomain") String oldDomain, @Param("newDomain") String newDomain);

    /** Denormalize grup adı kopyasını bir TAKIM için yeniden adlandır (İzleme Grupları rename ile senkron). @Transactional zorunlu. */
    @Modifying
    @Query("UPDATE AlertEvent e SET e.groupName = :newName WHERE LOWER(e.groupName) = LOWER(:oldName) "
         + "AND ((:teamId IS NULL AND e.teamId IS NULL) OR e.teamId = :teamId) AND e.alertType IN :alertTypes")
    int renameGroupForTeamAndTypes(@Param("teamId") Long teamId, @Param("oldName") String oldName,
                                   @Param("newName") String newName, @Param("alertTypes") java.util.Collection<String> alertTypes);

    // ── Incidents Overview ekranı — findFiltered'dan AYRI: q, domain üzerinde LIKE (monitör adı/host araması) ──
    //
    // Takım kapsamı (2026-09-28, org geneli salt okunur Olaylar): `scoped=false` → tümü; `scoped=true, outside=false`
    // → kapsamdaki takım(lar)ın olayları ("Takımımın olayları": damgalı teamId YA DA domain→envanter SY/UG takımı —
    // IncidentsController.incidentTeamInScope ile aynı kural); `scoped=true, outside=true` → TAMAMLAYICI küme ("Diğer
    // ekiplerin olayları"). İki küme ayrık ve birleşimleri tümüdür. Tamamlayıcıda NULL teamId AÇIKÇA ele alınır:
    // `NOT (e.teamId IN :scope)` NULL için BİLİNMEYEN döner ve takımsız olayı iki kümeden de sessizce düşürürdü.
    // Bütün olay sorguları aynı süzgeç gövdesini paylaşır (sayfa, sayfa-dışı toplam, kök neden sayaçları, özet) — ayrışamasınlar.
    //
    // Sunucu süzgeçleri (2026-11-13, Olaylar zenginleştirmesi): eskiden yalnız YÜKLENEN SAYFAYA uygulanan önem / takım /
    // onaylı / takımsız / takımım + "tekrarlayan" artık burada. Takım süzgeci Alarm Geçmişi listesinin kuralıyla AYNI
    // (`ALERT_LIST_FIND`: damgalı teamId ya da alan adı → envanter SY/UG); "takımsız" = olay listesinin takım sütunuyla aynı
    // (damga yok VE envanterde SY/UG yok); `resolvedSince` "Çözüldü (24 sa)" kartı — ÇÖZÜLME anına bakar (açılışa değil);
    // `q` çağıranda kaçışlanmış LIKE kalıbıdır (`!` kaçış — "%" artık her şeyi döndürmez; {@link #incidentLike}).
    // `recurSince`: aynı (alan adı, tür) imzası o andan beri EN AZ İKİ kez açıldı (satır rozeti "7 günde N kez" ile aynı sayım).
    String INCIDENTS_FILTER = """
             (:resolved IS NULL OR e.resolved = :resolved)
               AND (:since IS NULL OR e.createdAt >= :since)
               AND (:until IS NULL OR e.createdAt <= :until)
               AND (:resolvedSince IS NULL OR e.resolvedAt >= :resolvedSince)
               AND (:q IS NULL OR LOWER(e.domain) LIKE :q ESCAPE '!')
               AND (:levelScoped = FALSE OR e.alertLevel IN :levels)
               AND (:acknowledged IS NULL OR e.acknowledged = :acknowledged)
               AND (:teamId IS NULL OR e.teamId = :teamId OR EXISTS (
                      SELECT 1 FROM CertificateInventory ti
                       WHERE ti.domain = e.domain
                         AND (ti.teamId = :teamId OR ti.ugTeamId = :teamId)))
               AND (:teamless = FALSE OR (e.teamId IS NULL AND NOT EXISTS (
                      SELECT 1 FROM CertificateInventory tl
                       WHERE tl.domain = e.domain
                         AND (tl.teamId IS NOT NULL OR tl.ugTeamId IS NOT NULL))))
               AND (:recurSince IS NULL OR (
                      SELECT COUNT(rc) FROM AlertEvent rc
                       WHERE rc.domain = e.domain AND rc.alertType = e.alertType
                         AND rc.createdAt >= :recurSince) >= 2)
               AND (:scoped = FALSE
                    OR (:outside = FALSE AND (e.teamId IN :scope OR EXISTS (
                           SELECT 1 FROM CertificateInventory i
                            WHERE i.domain = e.domain
                              AND (i.teamId IN :scope OR i.ugTeamId IN :scope))))
                    OR (:outside = TRUE
                        AND (e.teamId IS NULL OR e.teamId NOT IN :scope)
                        AND NOT EXISTS (
                           SELECT 1 FROM CertificateInventory i2
                            WHERE i2.domain = e.domain
                              AND (i2.teamId IN :scope OR i2.ugTeamId IN :scope))))
            """;

    /** Önem süzgeci verilmediğinde IN listesi boş olamaz — {@code levelScoped=false} kısa devre yaptığı için değeri önemsiz. */
    java.util.List<String> NO_LEVELS = java.util.List.of("-");

    /**
     * Olay araması için kaçışlanmış LIKE kalıbı (Alarm Geçmişi listesiyle aynı kural): küçük harf, {@code ! % _} kaçışlı,
     * iki yanda {@code %}. Boş/null → null (süzgeç yok). Kullanıcının yazdığı "%" artık her şeyi döndürmez.
     */
    static String incidentLike(String q) {
        if (q == null || q.isBlank()) return null;
        String esc = q.trim().toLowerCase(java.util.Locale.ROOT)
                .replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return "%" + esc + "%";
    }

    @Query("SELECT e FROM AlertEvent e WHERE (:alertType IS NULL OR e.alertType = :alertType) AND " + INCIDENTS_FILTER)
    Page<AlertEvent> findIncidentsFiltered(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("alertType") String alertType,
            @Param("q") String q,
            @Param("levelScoped") boolean levelScoped,
            @Param("levels") Collection<String> levels,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("teamless") boolean teamless,
            @Param("recurSince") String recurSince,
            @Param("scoped") boolean scoped,
            @Param("outside") boolean outside,
            @Param("scope") List<Long> scope,
            Pageable pageable);

    /** Sayfanın DIŞINDAKİ bir kümenin toplamı (kapsam çipleri, özet kartları) — {@link #findIncidentsFiltered} ile aynı süzgeç. */
    @Query("SELECT COUNT(e) FROM AlertEvent e WHERE (:alertType IS NULL OR e.alertType = :alertType) AND " + INCIDENTS_FILTER)
    long countIncidentsFiltered(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("alertType") String alertType,
            @Param("q") String q,
            @Param("levelScoped") boolean levelScoped,
            @Param("levels") Collection<String> levels,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("teamless") boolean teamless,
            @Param("recurSince") String recurSince,
            @Param("scoped") boolean scoped,
            @Param("outside") boolean outside,
            @Param("scope") List<Long> scope);

    /** Root-cause (alertType) pill sayaçları — alertType HARİÇ aynı incident filtreleri. */
    @Query("SELECT e.alertType, COUNT(e) FROM AlertEvent e WHERE " + INCIDENTS_FILTER + " GROUP BY e.alertType")
    List<Object[]> countIncidentsByTypeFiltered(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("q") String q,
            @Param("levelScoped") boolean levelScoped,
            @Param("levels") Collection<String> levels,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("teamless") boolean teamless,
            @Param("recurSince") String recurSince,
            @Param("scoped") boolean scoped,
            @Param("outside") boolean outside,
            @Param("scope") List<Long> scope);

    /** Olaylar özeti (2026-11-13): önem × onay kırılımı — tek gruplu sorgu (açık / onaylı / kritik kartları). */
    @Query("SELECT e.alertLevel, e.acknowledged, COUNT(e) FROM AlertEvent e WHERE (:alertType IS NULL OR e.alertType = :alertType) AND "
            + INCIDENTS_FILTER + " GROUP BY e.alertLevel, e.acknowledged")
    List<Object[]> countIncidentFacets(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("alertType") String alertType,
            @Param("q") String q,
            @Param("levelScoped") boolean levelScoped,
            @Param("levels") Collection<String> levels,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("teamless") boolean teamless,
            @Param("recurSince") String recurSince,
            @Param("scoped") boolean scoped,
            @Param("outside") boolean outside,
            @Param("scope") List<Long> scope);

    /**
     * Olaylar özeti MTTA / MTTR (2026-11-13): dar izdüşüm {@code [createdAt, acknowledgedAt, resolvedAt, resolved,
     * resolvedSilently]} — tam varlık (5 TEXT sütun) taşınmaz. En yeni önce; tavan {@code pageable} (çağıran).
     */
    @Query("SELECT e.createdAt, e.acknowledgedAt, e.resolvedAt, e.resolved, e.resolvedSilently FROM AlertEvent e "
            + "WHERE (:alertType IS NULL OR e.alertType = :alertType) AND " + INCIDENTS_FILTER + " ORDER BY e.id DESC")
    List<Object[]> findIncidentTimingRows(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("alertType") String alertType,
            @Param("q") String q,
            @Param("levelScoped") boolean levelScoped,
            @Param("levels") Collection<String> levels,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("teamless") boolean teamless,
            @Param("recurSince") String recurSince,
            @Param("scoped") boolean scoped,
            @Param("outside") boolean outside,
            @Param("scope") List<Long> scope,
            Pageable pageable);

    /** Olaylar takım süzgeci seçenekleri (2026-11-13): kapsamdaki DAMGALI olayların takımları — tek gruplu sorgu. */
    @Query("SELECT e.teamId, COUNT(e) FROM AlertEvent e WHERE e.teamId IS NOT NULL AND " + INCIDENTS_FILTER
            + " GROUP BY e.teamId")
    List<Object[]> countIncidentStampedTeams(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("q") String q,
            @Param("levelScoped") boolean levelScoped,
            @Param("levels") Collection<String> levels,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("teamless") boolean teamless,
            @Param("recurSince") String recurSince,
            @Param("scoped") boolean scoped,
            @Param("outside") boolean outside,
            @Param("scope") List<Long> scope);

    /**
     * Olaylar takım süzgeci seçenekleri (2026-11-13): kapsamdaki olayların — DAMGALI olanlar DAHİL — alan adının envanter
     * SY / UG takımları ({@code [e.teamId, inv.teamId, inv.ugTeamId, count]}). Liste süzgeci ({@link #INCIDENTS_FILTER},
     * {@code :teamId}) damgalı olayı da envanter SY / UG takımıyla eşleştirir; sayım o kuralla aynı olsun diye damga da
     * döner — çağıran damganın kendisini (zaten {@link #countIncidentStampedTeams}'te sayılır) envanter kolundan düşer.
     * Envanter alan adı tekil olduğundan her olay en çok bir satırda sayılır (2026-11-13 hata taraması: yalnız damgasız
     * olaylar sayılıyordu — seçenek 12 dediği takımda liste 31 olay gösteriyordu).
     */
    @Query("SELECT e.teamId, inv.teamId, inv.ugTeamId, COUNT(e) FROM AlertEvent e, CertificateInventory inv "
            + "WHERE inv.domain = e.domain AND " + INCIDENTS_FILTER + " GROUP BY e.teamId, inv.teamId, inv.ugTeamId")
    List<Object[]> countIncidentInventoryOwners(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("q") String q,
            @Param("levelScoped") boolean levelScoped,
            @Param("levels") Collection<String> levels,
            @Param("acknowledged") Boolean acknowledged,
            @Param("teamId") Long teamId,
            @Param("teamless") boolean teamless,
            @Param("recurSince") String recurSince,
            @Param("scoped") boolean scoped,
            @Param("outside") boolean outside,
            @Param("scope") List<Long> scope);

    // ── Önceki (sunucu süzgeçleri EKLENMEDEN ÖNCEKİ) imzalar — çağıranlar / testler değişmesin; yeni süzgeçler kapalı ──

    default Page<AlertEvent> findIncidents(Boolean resolved, String since, String until, String alertType, String q,
                                           boolean scoped, boolean outside, List<Long> scope, Pageable pageable) {
        return findIncidentsFiltered(resolved, since, until, null, alertType, incidentLike(q), false, NO_LEVELS, null, null,
                false, null, scoped, outside, scope, pageable);
    }

    default long countIncidents(Boolean resolved, String since, String until, String alertType, String q,
                                boolean scoped, boolean outside, List<Long> scope) {
        return countIncidentsFiltered(resolved, since, until, null, alertType, incidentLike(q), false, NO_LEVELS, null, null,
                false, null, scoped, outside, scope);
    }

    default List<Object[]> countIncidentsByType(Boolean resolved, String since, String until, String q,
                                                boolean scoped, boolean outside, List<Long> scope) {
        return countIncidentsByTypeFiltered(resolved, since, until, null, incidentLike(q), false, NO_LEVELS, null, null,
                false, null, scoped, outside, scope);
    }


    // ── Tip kapsamı EKLENMEDEN ÖNCEKİ imzalar ────────────────────────────────────────────
    // Alarm sekmesinin tip süzgeci (typeScoped/types) YALNIZ AdminController'ın alarm ucundan
    // besleniyor. Diğer tüm çağıranlar ve testler tipe göre süzmüyor; imzayı orada da
    // değiştirmek 22 çağrı yerini gereksiz yere riske sokardı. Dosyadaki mevcut desen
    // (bkz. aşağıdaki "Eski (filtresiz) imza") aynen izleniyor: default aşırı yükleme
    // typeScoped=false geçer ve sorgu eskisiyle BİREBİR aynı davranır.

    default Page<AlertEvent> findFiltered(Boolean resolved, String since, String until,
            String resolvedSince, String resolvedUntil, String domain, String alertType,
            String q, String level, Boolean acknowledged, Long teamId,
            boolean scoped, List<Long> scope, Pageable pageable) {
        return findFiltered(resolved, since, until, resolvedSince, resolvedUntil, null, domain, alertType,
                false, NO_TYPE_SCOPE, q, level, acknowledged, teamId, scoped, scope, pageable);
    }

    default List<Object[]> countFilteredByType(Boolean resolved, String since, String until,
            String resolvedSince, String resolvedUntil, String domain,
            String q, String level, Boolean acknowledged, Long teamId,
            boolean scoped, List<Long> scope) {
        return countFilteredByType(resolved, since, until, resolvedSince, resolvedUntil, null, domain,
                false, NO_TYPE_SCOPE, q, level, acknowledged, teamId, scoped, scope);
    }

    default List<Object[]> countFacets(Boolean resolved, String since, String until,
            String resolvedSince, String resolvedUntil, String domain, String alertType,
            String q, Long teamId, boolean scoped, List<Long> scope) {
        return countFacets(resolved, since, until, resolvedSince, resolvedUntil, null, domain, alertType,
                false, NO_TYPE_SCOPE, q, teamId, scoped, scope);
    }

    default long countStale(Boolean resolved, String staleBefore, String domain, String alertType,
            String q, Long teamId, boolean scoped, List<Long> scope) {
        return countStale(resolved, staleBefore, domain, alertType,
                false, NO_TYPE_SCOPE, q, teamId, scoped, scope);
    }

    /** Tip kapsamı KAPALIYKEN IN listesine geçilen kukla değer: JPQL'de "IN ()" geçersizdir,
     *  bu yüzden takım kapsamındaki {@code scopeList} deseninin aynısı uygulanır. */
    java.util.List<String> NO_TYPE_SCOPE = java.util.List.of("-");

    /**
     * Eski (filtresiz) imza — haftalık KPI ve izleme istatistikleri servisleri bunu kullanıyor.
     *
     * <p>Alarm Geçmişi ekranı için eklenen q / level / acknowledged / teamId parametreleri bu
     * çağrı yerlerini İLGİLENDİRMİYOR; imzayı orada da değiştirmek altı çağrı yerini gereksiz
     * yere riske sokardı. {@code default} aşırı yükleme ile hepsi olduğu gibi kalıyor.
     */
    default Page<AlertEvent> findFiltered(Boolean resolved, String since, String until,
            String resolvedSince, String resolvedUntil, String domain, String alertType,
            boolean scoped, List<Long> scope, Pageable pageable) {
        // typeScoped=false → tip kapsamı UYGULANMAZ (bu çağıranlar tek tip ya da tümünü ister).
        return findFiltered(resolved, since, until, resolvedSince, resolvedUntil, null, domain, alertType,
                false, NO_TYPE_SCOPE, null, null, null, null, scoped, scope, pageable);
    }

    /** {@link #findFiltered} ile aynı gerekçe — eski imza korunur. */
    default List<Object[]> countFilteredByType(Boolean resolved, String since, String until,
            String resolvedSince, String resolvedUntil, String domain,
            boolean scoped, List<Long> scope) {
        return countFilteredByType(resolved, since, until, resolvedSince, resolvedUntil, null, domain,
                false, NO_TYPE_SCOPE, null, null, null, null, scoped, scope);
    }


    /**
     * İstatistik şeridinin sayaçları: (seviye, sahiplenildi) kırılımı — TEK sorguda.
     *
     * <p>Kartlardaki sayılar SAYFA İÇİNDEN hesaplanamaz: 81 alarmın 20'si ekranda dururken
     * "Kritik: 12" yazmak yanıltıcı olur. Bu yüzden sunucuda, listeyle AYNI filtrelerle sayılır.
     *
     * <p>Kendi boyutları HARİÇ: seviye ve sahiplenilme filtreleri buraya UYGULANMAZ — aksi halde
     * "Kritik" kartına basınca diğer kartlar sıfırlanır ve kullanıcı geri dönemez.
     */
    @Query(ALERT_LIST_FACETS + "GROUP BY e.alertLevel, e.acknowledged")
    List<Object[]> countFacets(
            @Param("resolved") Boolean resolved,
            @Param("since") String since,
            @Param("until") String until,
            @Param("resolvedSince") String resolvedSince,
            @Param("resolvedUntil") String resolvedUntil,
            @Param("activeFrom") String activeFrom,
            @Param("domain") String domain,
            @Param("alertType") String alertType,
            @Param("typeScoped") boolean typeScoped,
            @Param("types") java.util.Collection<String> types,
            @Param("q") String q,
            @Param("teamId") Long teamId,
            @Param("scoped") boolean scoped,
            @Param("scope") List<Long> scope);


    /**
     * "Uzun süredir açık" sayacı — {@code staleBefore}'dan ESKİ alarmlar.
     *
     * <p>Neden AYRI sorgu: bu boyutu {@link #countFacets}'in gruplamasına {@code CASE WHEN} ile
     * katmayı denedim ve Hibernate'in ürettiği SQL PostgreSQL'de patladı
     * ({@code column "created_at" must appear in the GROUP BY clause}) — SELECT'teki CASE ile
     * GROUP BY'daki CASE parametreli oldukları için özdeş sayılmıyor. Tek turu kurtarmak uğruna
     * lehçeye bağımlı, kırılgan bir sorgu yazmaktansa ikinci bir COUNT daha ucuz.
     *
     * <p>Diğer filtreler listeyle AYNI uygulanır; yalnız yaş eşiği eklenir.
     */
    @Query(ALERT_LIST_STALE)
    long countStale(
            @Param("resolved") Boolean resolved,
            @Param("staleBefore") String staleBefore,
            @Param("domain") String domain,
            @Param("alertType") String alertType,
            @Param("typeScoped") boolean typeScoped,
            @Param("types") java.util.Collection<String> types,
            @Param("q") String q,
            @Param("teamId") Long teamId,
            @Param("scoped") boolean scoped,
            @Param("scope") List<Long> scope);


    /**
     * (domain, tip) → son {@code since} tarihinden bu yana açılmış alarm sayısı — TEK sorguda.
     *
     * <p>Kart başına ayrı sorgu N+1 olurdu (50 kayıtlık sayfada 50 sorgu); enrichAlerts'teki
     * mevcut toplu-sorgu deseni izlendi. Kapsam kontrolü GEREKMEZ: yalnız zaten görüntülenen
     * alarmların (domain, tip) çiftleri için sayım yapılıyor.
     */
    @Query("""
            SELECT e.domain, e.alertType, COUNT(e) FROM AlertEvent e
            WHERE e.domain IN :domains AND e.createdAt >= :since
            GROUP BY e.domain, e.alertType
            """)
    List<Object[]> countRecentByDomainAndType(@Param("domains") Collection<String> domains,
                                              @Param("since") String since);

    /** İmza (alan adı + tip) geçmiş özeti: toplam, ilk, son oluşum, son kapanış — TÜM zamanlar (2026-09-16). */
    @Query("SELECT e.domain, e.alertType, COUNT(e), MIN(e.createdAt), MAX(e.createdAt), MAX(e.resolvedAt) "
         + "FROM AlertEvent e WHERE e.domain IN :domains GROUP BY e.domain, e.alertType")
    List<Object[]> summarizeHistoryByDomainAndType(@Param("domains") Collection<String> domains);

    // ── Performans projeksiyonları (2026-10-01) — tam entity (5 TEXT sütun) yerine yalnız okunan alanlar ──────────

    /**
     * Menü alarm rozetleri ({@code OpenAlertsSummaryService}): AÇIK alarmların (tip, seviye, sahiplenildi) kırılımı — TEK
     * gruplu sorgu, KESİN sayılar (eskiden seviye/sahiplenilmemiş kırılımı en yeni 200 alarmdan örneklenirdi). Takım
     * kapsamı {@link #findFiltered} ile AYNI yüklem (damgalı takım ya da envanterin SY/UG'si).
     * Sütunlar: {@code [alertType, alertLevel, acknowledged, count, minCreatedAt]} (5. sütun 2026-10-13: Kişisel Panom
     * "durum lambası" en eski açık alarmın süresi — aynı gruplu sorgu, ek sorgu yok).
     */
    @Query("""
            SELECT e.alertType, e.alertLevel, e.acknowledged, COUNT(e), MIN(e.createdAt) FROM AlertEvent e
            WHERE e.resolved = false
              AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                      SELECT 1 FROM CertificateInventory i
                       WHERE i.domain = e.domain
                         AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
            GROUP BY e.alertType, e.alertLevel, e.acknowledged
            """)
    List<Object[]> countOpenByTypeLevelAck(@Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    /**
     * Menü alarm rozetlerinin özet kartı: verilen tiplerdeki en yeni AÇIK alarmlar, dar projeksiyon + damgalı takımın adı
     * (LEFT JOIN — ayrı takım sorgusu yok). Sayfa yalnız LIMIT için ({@code List} dönüşü → COUNT sorgusu YOK).
     * Kapsam {@link #countOpenByTypeLevelAck} ile aynı.
     * Sütunlar: {@code [id, domain, alertType, alertLevel, createdAt, acknowledged, teamId, stormId, teamName]}.
     */
    @Query("""
            SELECT e.id, e.domain, e.alertType, e.alertLevel, e.createdAt, e.acknowledged, e.teamId, e.stormId, t.name
            FROM AlertEvent e LEFT JOIN Team t ON t.id = e.teamId
            WHERE e.resolved = false
              AND e.alertType IN :types
              AND (:scoped = FALSE OR e.teamId IN :scope OR EXISTS (
                      SELECT 1 FROM CertificateInventory i
                       WHERE i.domain = e.domain
                         AND (i.teamId IN :scope OR i.ugTeamId IN :scope)))
            ORDER BY e.createdAt DESC, e.id DESC
            """)
    List<Object[]> findOpenSummaryItems(@Param("types") Collection<String> types,
                                        @Param("scoped") boolean scoped, @Param("scope") List<Long> scope,
                                        Pageable pageable);

    /**
     * Alarm gürültü analizi ({@code AlertNoiseService}): pencere içinde AÇILAN alarmların yalnız okunan alanları — 90 güne
     * kadar tam entity yüklemek yerine. ORDER BY YOK (sıralama gerekirse bellekte); kapsam çağıranda.
     * İndeks: {@code alert_events(created_at)}.
     * Sütunlar: {@code [domain, alertType, alertLevel, createdAt, resolvedAt, resolved, resolvedSilently, acknowledged, teamId]}.
     */
    @Query("""
            SELECT e.domain, e.alertType, e.alertLevel, e.createdAt, e.resolvedAt, e.resolved, e.resolvedSilently,
                   e.acknowledged, e.teamId
            FROM AlertEvent e
            WHERE e.createdAt >= :since
            """)
    List<Object[]> findNoiseRowsSince(@Param("since") String since);

    /**
     * Aylık yönetici özeti (2026-10-10) — {@code [from, to)} aralığında AÇILAN alarmların dar izdüşümü (ay başına TEK
     * sorgu; MTTA için sahiplenme anı da). Sınırlar UTC ISO metin (İstanbul ay başının UTC karşılığı).
     * Sütunlar: {@code [domain, alertType, alertLevel, createdAt, resolvedAt, resolved, resolvedSilently, acknowledged,
     * acknowledgedAt, teamId, contextJson]}. {@code contextJson} takım kapsamlı özette bağımsız izleme işaretini
     * ({@code EscalationService.isStandaloneEvent}) okumak için — kurum özeti kullanmaz.
     */
    @Query("""
            SELECT e.domain, e.alertType, e.alertLevel, e.createdAt, e.resolvedAt, e.resolved, e.resolvedSilently,
                   e.acknowledged, e.acknowledgedAt, e.teamId, e.contextJson
            FROM AlertEvent e
            WHERE e.createdAt >= :from AND e.createdAt < :to
            """)
    List<Object[]> findExecutiveRows(@Param("from") String from, @Param("to") String to);

    /** Aylık yönetici özeti: {@code [from, to)} aralığında açılan alarm SAYISI (önceki ay karşılaştırması). */
    @Query("SELECT COUNT(e) FROM AlertEvent e WHERE e.createdAt >= :from AND e.createdAt < :to")
    long countCreatedBetween(@Param("from") String from, @Param("to") String to);

    /**
     * Gürültü ısı haritası HÜCRE ayrıntısı (2026-10-01): pencerenin alarmları, satıra gidiş için kimlikle. Dar izdüşüm —
     * gün × saat (İstanbul) süzgeci Java'da (created_at metin; dilim birden çok haftaya yayılır). Yalnız tıklanınca çalışır.
     * Sütunlar: {@code [id, domain, alertType, alertLevel, createdAt, resolvedAt, resolved, acknowledged, teamId]}.
     */
    @Query("""
            SELECT e.id, e.domain, e.alertType, e.alertLevel, e.createdAt, e.resolvedAt, e.resolved, e.acknowledged, e.teamId
            FROM AlertEvent e
            WHERE e.createdAt >= :since
            """)
    List<Object[]> findNoiseSlotRowsSince(@Param("since") String since);

    /**
     * İzleme Panosu ({@code MonitoringOverviewService}): {@code from}'dan beri GERÇEKTEN kurtarılarak kapanan alarmlar
     * (sessiz kapanış hariç — {@link #countRecoveredByType} ile aynı kural), (tip, damgalı takım) başına sayı. Kapsam
     * (damgalı takım görüş kapsamında) çağıranda, takım sütunu üzerinden uygulanır.
     * Sütunlar: {@code [alertType, teamId, count]}.
     */
    @Query("""
            SELECT e.alertType, e.teamId, COUNT(e) FROM AlertEvent e
            WHERE e.resolved = true
              AND e.resolvedAt >= :from
              AND (e.resolvedSilently IS NULL OR e.resolvedSilently = false)
            GROUP BY e.alertType, e.teamId
            """)
    List<Object[]> countRecoveredSinceByTypeAndTeam(@Param("from") String from);

    /**
     * Grafana ölçüm aktarıcısı ({@code MonitoringMetricsExporter}, 2026-10-18): AÇIK alarmların dar izdüşümü — dakikada bir,
     * kayıt başına sorgu yok. Sahiplik ({@code AlertOwnership}) bağlam JSON'undaki bağımsızlık işaretine baktığı için
     * {@code contextJson} de okunur. Sayfa yalnız LIMIT (çağıran tavanı aşarsa aileyi dürüstçe düşürür).
     * Sütunlar: {@code [id, domain, alertType, alertLevel, acknowledged, teamId, createdAt, contextJson]}.
     */
    @Query("""
            SELECT e.id, e.domain, e.alertType, e.alertLevel, e.acknowledged, e.teamId, e.createdAt, e.contextJson
            FROM AlertEvent e
            WHERE e.resolved = false
            ORDER BY e.id ASC
            """)
    List<Object[]> findOpenMetricRows(Pageable pageable);

    /** İmza zaman çizelgesi (en yeniden eskiye, SAYFALI): "bu alarmdan ÖNCEKİ oluşum" için. */
    @Query("SELECT e.domain, e.alertType, e.createdAt FROM AlertEvent e "
         + "WHERE e.domain IN :domains ORDER BY e.createdAt DESC")
    List<Object[]> findSignatureTimeline(@Param("domains") Collection<String> domains, Pageable pageable);

    /**
     * Bildirim grubuna DAMGALI açık alarm sayısı (grup id → adet; 2026-11-13). Damgalı grup yalnız alarmın takımında
     * uygulanır ({@code NotificationGroupService.overrideFor}) — başka takıma taşınan grubun damgalı açık alarmlarının
     * yeniden uyarı / çözüm postası sessizce varsayılana ya da takım adresine düşerdi. Toplu taşıma bu sayıyla atlar.
     */
    @Query("SELECT e.notificationGroupId, COUNT(e) FROM AlertEvent e "
         + "WHERE e.resolved = false AND e.notificationGroupId IS NOT NULL GROUP BY e.notificationGroupId")
    List<Object[]> countOpenByNotificationGroup();

    /**
     * Süreli onay (2026-11-19): süresi dolmuş açık onaylar — {@code [id, ack_expires_at]}, en eski önce, en çok {@code limit}.
     * Koşul PostgreSQL kısmi indeksiyle ({@code idx_ae_ack_expires}, {@code DeferredIndexBuilder}) aynı metin: yalnız süreli
     * onaylı açık alarmları taşır, dakikada bir tarama tabloyu okumaz.
     */
    @Query(value = "SELECT e.id, e.ack_expires_at, e.last_re_alert_at FROM alert_events e "
         + "WHERE e.ack_expires_at IS NOT NULL AND e.acknowledged = true AND e.resolved = false "
         + "AND e.ack_expires_at <= :now ORDER BY e.ack_expires_at, e.id LIMIT :limit", nativeQuery = true)
    List<Object[]> findDueAckExpiries(@Param("now") String now, @Param("limit") int limit);

    /**
     * Süresi dolan onayı SAHİPLENİR ve düşürür (2026-11-19): yalnız hâlâ açık, onaylı ve okunan süreyi taşıyan satır — iki pod
     * ya da süre ile elle yeni onay yarışında tek kazanan. Aynı ifadede yeniden uyarı damgası {@code now}'a çekilir: hemen giden
     * hatırlatmanın ardından günlük takvim buradan sayar, araya giren tarama aynı anda ikinci bildirim göndermez. Gerekçe
     * ({@code acknowledged_note}) terfinin onay düşürmesindeki gibi kalır.
     */
    @Modifying
    @Transactional
    @Query(value = "UPDATE alert_events SET acknowledged = false, acknowledged_by = NULL, acknowledged_at = NULL, "
         + "ack_expires_at = NULL, last_re_alert_at = :now "
         + "WHERE id = :id AND resolved = false AND acknowledged = true AND ack_expires_at = :seen", nativeQuery = true)
    int expireAck(@Param("id") Long id, @Param("seen") String seen, @Param("now") String now);


    // ── İ2 (2026-12-03): titreşim freni, otomatik yükseltme, kimseye ulaşmayan alarm ağı ─────────────────────────

    /**
     * Titreşim freni (§14): aynı anahtarın (alan adı + tür) {@code since} sonrası açılışları — [toplam, frenlenmiş] (verilen
     * kimlik hariç). Anahtar başına birkaç satır; {@code idx_ae_domain} ile okunur.
     */
    @Query(value = "SELECT COUNT(*), COALESCE(SUM(CASE WHEN flap_brake IS NOT NULL THEN 1 ELSE 0 END), 0) FROM alert_events "
         + "WHERE domain = :domain AND alert_type = :type AND created_at >= :since AND id <> :id", nativeQuery = true)
    List<Object[]> countFlapOpenings(@Param("domain") String domain, @Param("type") String type,
                                     @Param("since") String since, @Param("id") Long excludeId);

    /** Titreşim freni kararını yazar — yalnız bu sütun (varlık kaydı ezmesin diye salt okunur). */
    @Transactional
    @Modifying
    @Query(value = "UPDATE alert_events SET flap_brake = :v WHERE id = :id", nativeQuery = true)
    int setFlapBrake(@Param("id") Long id, @Param("v") String value);

    /** Kapanış bekletmesinin başlangıcı — koşullu (yalnız boşken, açık alarmda): iki pod aynı anda yazarsa ilk kazanır. */
    @Transactional
    @Modifying
    @Query(value = "UPDATE alert_events SET flap_healthy_since = :at WHERE id = :id AND flap_healthy_since IS NULL "
         + "AND resolved = false", nativeQuery = true)
    int markFlapHealthySince(@Param("id") Long id, @Param("at") String at);

    /** DOWN görüldü: kapanış bekletmesi sıfırlanır (yalnız doluysa yazılır). */
    @Transactional
    @Modifying
    @Query(value = "UPDATE alert_events SET flap_healthy_since = NULL WHERE id = :id AND flap_healthy_since IS NOT NULL",
            nativeQuery = true)
    int clearFlapHealthySince(@Param("id") Long id);

    /** Bakım sonu doğrulaması (§10): bu hedeflerde AÇIK alarm sayısı. */
    long countByResolvedFalseAndDomainIn(Collection<String> domains);

    /** Bakım sonu özeti (İ2 §10): hedef anahtarlardaki açık alarmlar — sahip takım süzgeci çağıranda (en çok 500). */
    List<AlertEvent> findTop500ByResolvedFalseAndDomainIn(Collection<String> domains);

    /**
     * Saatlik titreşim özeti (§14): {@code [from, to)} aralığında açılan ve tek tek bildirilmeyen alarmlar —
     * [id, domain, alert_type, alert_level, created_at, team_id, resolved, resolved_at]. Satır tavanı çağırandan.
     */
    @Query(value = "SELECT id, domain, alert_type, alert_level, created_at, team_id, resolved, resolved_at FROM alert_events "
         + "WHERE flap_brake = 'SUPPRESSED' AND created_at >= :from AND created_at < :to ORDER BY created_at, id LIMIT :limit",
            nativeQuery = true)
    List<Object[]> findFlapSuppressedBetween(@Param("from") String from, @Param("to") String to, @Param("limit") int limit);

    /**
     * Özetlenmesi gereken titreşim saatleri (§14, inceleme 2026-12-03 ORTA-6): {@code [from, to)} aralığında frenlenmiş
     * açılışı olan UTC saatleri ({@code yyyy-MM-ddTHH}), en eskisi önce. İstanbul saati tam saat farkıyla UTC'ye bağlı olduğundan
     * UTC saat başı = İstanbul saat başı.
     */
    @Query(value = "SELECT DISTINCT SUBSTRING(created_at, 1, 13) AS h FROM alert_events "
         + "WHERE flap_brake = 'SUPPRESSED' AND created_at >= :from AND created_at < :to ORDER BY h LIMIT :limit",
            nativeQuery = true)
    List<String> findFlapSuppressedHourBuckets(@Param("from") String from, @Param("to") String to, @Param("limit") int limit);

    /**
     * Otomatik seviye yükseltme adayları (§8): açık, onaysız, verilen türlerden, seviyesi hedefin altında, {@code before}
     * anından önce açılmış VE son bildirimi (yeniden uyarı / terfi / onay süresi dolumu damgası) {@code before} anından eski
     * alarmlar (inceleme 2026-12-03 ORTA-2) — en eskisi önce; {@code (afterTs, afterId)} imleci (pod belleği) kalıcı olarak atlanan
     * alarmların (fırtına üyesi, sahipsiz, bakım) sonraki adayları aç bırakmasını önler.
     */
    @Query("SELECT e FROM AlertEvent e WHERE e.resolved = false AND (e.acknowledged IS NULL OR e.acknowledged = false) "
         + "AND e.alertType IN :types AND e.alertLevel IN :levels AND e.createdAt <= :before "
         + "AND e.lastReAlertAt IS NOT NULL AND e.lastReAlertAt <= :before "
         + "AND (e.createdAt > :afterTs OR (e.createdAt = :afterTs AND e.id > :afterId)) "
         + "ORDER BY e.createdAt ASC, e.id ASC")
    List<AlertEvent> findAutoRaiseCandidates(@Param("types") Collection<String> types,
                                             @Param("levels") Collection<String> levels,
                                             @Param("before") String before, @Param("afterTs") String afterTs,
                                             @Param("afterId") Long afterId, Pageable page);

    /**
     * Kimseye ulaşmayan alarm ağı adayları (§11): açık, onaysız, seviyesi eşik ve üstü, {@code [from, graceCut]} arasında
     * açılmış, titreşim freninin bilerek susturmadığı ve henüz ağa girmemiş alarmlar — en eskisi önce; {@code (afterTs,
     * afterId)} imleci (pod belleği) uzun süre bekleyen adayların (fırtına, bakım, kuyruk) sonrakileri aç bırakmasını önler
     * (inceleme 2026-12-03 ORTA-4).
     */
    @Query("SELECT e FROM AlertEvent e WHERE e.resolved = false AND (e.acknowledged IS NULL OR e.acknowledged = false) "
         + "AND e.alertLevel IN :levels AND e.createdAt >= :from AND e.createdAt <= :graceCut "
         + "AND (e.flapBrake IS NULL OR e.flapBrake <> 'SUPPRESSED') "
         + "AND NOT EXISTS (SELECT 1 FROM AlertUnreachedNotice n WHERE n.alertEventId = e.id) "
         + "AND (e.createdAt > :afterTs OR (e.createdAt = :afterTs AND e.id > :afterId)) "
         + "ORDER BY e.createdAt ASC, e.id ASC")
    List<AlertEvent> findUnreachedNetCandidates(@Param("levels") Collection<String> levels, @Param("from") String from,
                                                @Param("graceCut") String graceCut, @Param("afterTs") String afterTs,
                                                @Param("afterId") Long afterId, Pageable page);
}
