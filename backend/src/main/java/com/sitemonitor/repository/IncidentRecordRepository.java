package com.sitemonitor.repository;

import com.sitemonitor.model.IncidentRecord;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface IncidentRecordRepository extends JpaRepository<IncidentRecord, Long>, IncidentRecordQueries {

    /**
     * Olay satırını çağıranın işlemi boyunca KİLİTLER (2026-11-20): aynı kayda görsel yüklemeleri sıraya girer — toplam
     * denetimi ile ekleme arasına başka yükleme giremez. Kayıt yoksa boş liste. H2 de destekler.
     */
    @Query(value = "SELECT id FROM incident_records WHERE id = :id FOR UPDATE", nativeQuery = true)
    List<Long> lockRow(@Param("id") Long id);

    // Birden çok satırın kilidi (seçenek yeniden adlandırma, sınırlı bekleme): IncidentRecordQueries#lockRows.

    // Süzgeçli liste / sayım / izdüşüm (2026-11-26, "Bul ve Raporla"): IncidentRecordQueries (IncidentRecordQueriesImpl) —
    // sorgu yalnız VERİLEN koşullarla kurulur. Eski sabit @Query findFiltered(...13 parametre...) bununla değişti; arama artık
    // başlık / alan / kök neden / açıklama dışında çözüm, iş etkisi, etiket, üç kod, etkilenen uygulama / sistem / servis,
    // sorun türü ve kimlikte ("#123") de bakar.

    /** Aralıktaki olayların occurredAt (UTC ISO) değerleri — günlük trend YEREL gün (Europe/Istanbul)
     *  gruplaması serviste yapılır; UTC SUBSTRING gece-yarısı kayıtlarını bir önceki güne kaydırırdı. */
    @Query("""
            SELECT i.occurredAt FROM IncidentRecord i
             WHERE (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
            """)
    List<String> occurredAtInRange(@Param("since") String since, @Param("until") String until,
                                   @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    /** Aralıktaki olayların (occurredAt, severity) çiftleri — günlük trendde ÖNEM kırılımı için; yerel-gün
     *  gruplaması serviste yapılır (occurredAtInRange ile aynı; yalnız severity de seçilir). */
    @Query("""
            SELECT i.occurredAt, i.severity FROM IncidentRecord i
             WHERE (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
            """)
    List<Object[]> occurredAtSeverityInRange(@Param("since") String since, @Param("until") String until,
                                             @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    @Query("""
            SELECT i.severity, COUNT(i) FROM IncidentRecord i
             WHERE (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
             GROUP BY i.severity
            """)
    List<Object[]> countBySeverity(@Param("since") String since, @Param("until") String until,
                                   @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    @Query("""
            SELECT i.status, COUNT(i) FROM IncidentRecord i
             WHERE (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
             GROUP BY i.status
            """)
    List<Object[]> countByStatus(@Param("since") String since, @Param("until") String until,
                                 @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    @Query("""
            SELECT i.category, COUNT(i) FROM IncidentRecord i
             WHERE (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
             GROUP BY i.category
            """)
    List<Object[]> countByCategory(@Param("since") String since, @Param("until") String until,
                                   @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    /** Kanal kırılımı (NULL kanallar hariç) — kanal bazlı segmentasyon trendi. */
    @Query("""
            SELECT i.channel, COUNT(i) FROM IncidentRecord i
             WHERE i.channel IS NOT NULL
               AND (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
             GROUP BY i.channel
            """)
    List<Object[]> countByChannel(@Param("since") String since, @Param("until") String until,
                                  @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    @Query("""
            SELECT COUNT(i) FROM IncidentRecord i
             WHERE (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
            """)
    long countRange(@Param("since") String since, @Param("until") String until,
                    @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    /** Olaylarda fiilen kullanılan farklı kanal/domain değerleri — dropdown union'ı için. Kapsam
     *  olayı OLUŞTURAN takım (createdByTeamId): teamId null → tüm olaylar (admin); dolu → yalnız o
     *  takımın oluşturduğu olaylar → bir takımın eklediği değer başka takıma sızmaz. */
    @Query("SELECT DISTINCT i.channel FROM IncidentRecord i WHERE i.channel IS NOT NULL AND i.channel <> '' AND (:teamId IS NULL OR i.createdByTeamId = :teamId)")
    List<String> distinctChannels(@Param("teamId") Long teamId);

    @Query("SELECT DISTINCT i.service FROM IncidentRecord i WHERE i.service IS NOT NULL AND i.service <> '' AND (:teamId IS NULL OR i.createdByTeamId = :teamId)")
    List<String> distinctServices(@Param("teamId") Long teamId);

    @Query("SELECT DISTINCT i.errorCode FROM IncidentRecord i WHERE i.errorCode IS NOT NULL AND i.errorCode <> '' AND (:teamId IS NULL OR i.createdByTeamId = :teamId)")
    List<String> distinctErrorCodes(@Param("teamId") Long teamId);

    @Query("SELECT DISTINCT i.functionCode FROM IncidentRecord i WHERE i.functionCode IS NOT NULL AND i.functionCode <> '' AND (:teamId IS NULL OR i.createdByTeamId = :teamId)")
    List<String> distinctFunctionCodes(@Param("teamId") Long teamId);

    @Query("SELECT DISTINCT i.channelCode FROM IncidentRecord i WHERE i.channelCode IS NOT NULL AND i.channelCode <> '' AND (:teamId IS NULL OR i.createdByTeamId = :teamId)")
    List<String> distinctChannelCodes(@Param("teamId") Long teamId);

    @Query("""
            SELECT COUNT(i) FROM IncidentRecord i
             WHERE i.slaBreached = true
               AND (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
            """)
    long countSlaBreached(@Param("since") String since, @Param("until") String until,
                          @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    /** SLA içinde çözülen: status=RESOLVED ve SLA ihlali yok. */
    @Query("""
            SELECT COUNT(i) FROM IncidentRecord i
             WHERE i.status = 'RESOLVED' AND i.slaBreached = false
               AND (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
            """)
    long countResolvedWithinSla(@Param("since") String since, @Param("until") String until,
                                @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    /**
     * MTTR girdisi: çözülmüş (status=RESOLVED) ve süresi girilmiş olayların ORTALAMA süresi (dk) + kaç olaydan
     * hesaplandığı. Tek satır döner: [AVG(durationMinutes) (Double, olay yoksa null), COUNT (Long)]. Süre, formda
     * oluş ↔ çözülme farkından otomatik yazılır (tespit gecikmesi düşülmez). Negatif (bozuk) süre hesaba girmez.
     */
    @Query("""
            SELECT AVG(i.durationMinutes), COUNT(i) FROM IncidentRecord i
             WHERE i.status = 'RESOLVED' AND i.durationMinutes IS NOT NULL AND i.durationMinutes >= 0
               AND (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
            """)
    List<Object[]> resolvedDurationStats(@Param("since") String since, @Param("until") String until,
                                         @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    @Query("""
            SELECT COUNT(i) FROM IncidentRecord i
             WHERE i.status <> 'RESOLVED'
               AND (:since IS NULL OR i.occurredAt >= :since)
               AND (:until IS NULL OR i.occurredAt <= :until)
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
            """)
    long countOpen(@Param("since") String since, @Param("until") String until,
                   @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    /**
     * Bir alarmdan açılmış olay kayıtları (2026-10-01) — alarm detayının "Olay kaydı #N" bağlantısı. TEK sorgu
     * ({@code idx_inc_alert_event}); takım kapsamı listeyle aynı kural (kayıt takımı ya da girenin takımı). Yalnız
     * alarm DETAYI çağırır — liste satırları için çağrılmaz (N+1 yok).
     */
    @Query("""
            SELECT i FROM IncidentRecord i
             WHERE i.alertEventId = :alertEventId
               AND (:scoped = FALSE OR i.teamId IN :scope OR i.createdByTeamId IN :scope)
             ORDER BY i.id DESC
            """)
    List<IncidentRecord> findLinkedToAlert(@Param("alertEventId") Long alertEventId,
                                           @Param("scoped") boolean scoped, @Param("scope") List<Long> scope);

    /**
     * Yönetici özetinin "Ayın kesintileri" bölümü (2026-12-10, R2): verilen alarmlardan açılmış olay kayıtları —
     * [alert_event_id, incident_id] (yalnız iki sütun; metin alanı okunmaz). TEK sorgu ({@code idx_inc_alert_event}),
     * çağıran ≤ 50 kimlik verir; 5 sn sorgu sınırı.
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("""
            SELECT i.alertEventId, i.id FROM IncidentRecord i
             WHERE i.alertEventId IN :alertIds
             ORDER BY i.id ASC
            """)
    List<Object[]> findIdsLinkedToAlerts(@Param("alertIds") Collection<Long> alertIds);

    // ── Kurum içi Durum Sayfası (2026-10-01) ─────────────────────────────────────────────────────────────────────
    // YALNIZ özet sütunlar (projeksiyon): açıklama / kök neden / çözüm / iş etkisi / kod alanları YÜKLENMEZ — sayfa
    // kurumdaki herkese açık olduğu için bu metinler yanıta sızamaz. Kapsamsız (kurum geneli) ve sayfalı (tavanlı).

    // Satırlar görüntüleyicinin olay kapsamına göre (IncidentController.canReadIncident: kayıt takımı YA DA giren takım)
    // SUNUCUDA süzülür; kapsam dışı olay yalnız sayıya katılır — bu yüzden iki takım sütunu da seçilir ve sayılar
    // (kayıt takımı, giren takım) başına gruplu döner (tam kapsam-içi/dışı sayısı, satır tavanından bağımsız).

    /** Çözülmemiş olaylar: [id, title, severity, status, occurredAt, service, teamId, teamName, createdByTeamId] — önem
     *  sonra en yeni. */
    @Query("""
            SELECT i.id, i.title, i.severity, i.status, i.occurredAt, i.service, i.teamId, i.teamName, i.createdByTeamId
              FROM IncidentRecord i
             WHERE i.status <> 'RESOLVED'
             ORDER BY CASE UPPER(i.severity) WHEN 'CRITICAL' THEN 0 WHEN 'HIGH' THEN 1 WHEN 'MEDIUM' THEN 2
                      WHEN 'LOW' THEN 3 ELSE 4 END, i.occurredAt DESC
            """)
    List<Object[]> statusPageActive(Pageable pageable);

    /** Çözülmemiş olay sayısı (kayıt takımı, giren takım) başına: [teamId, createdByTeamId, count]. */
    @Query("""
            SELECT i.teamId, i.createdByTeamId, COUNT(i) FROM IncidentRecord i
             WHERE i.status <> 'RESOLVED'
             GROUP BY i.teamId, i.createdByTeamId
            """)
    List<Object[]> statusPageActiveCounts();

    /** {@code since} (UTC ISO) sonrasında çözülen olaylar: [id, title, severity, occurredAt, resolvedAt, durationMinutes,
     *  service, teamId, teamName, createdByTeamId] — en son çözülen önce. */
    @Query("""
            SELECT i.id, i.title, i.severity, i.occurredAt, i.resolvedAt, i.durationMinutes, i.service, i.teamId, i.teamName,
                   i.createdByTeamId
              FROM IncidentRecord i
             WHERE i.status = 'RESOLVED' AND i.resolvedAt IS NOT NULL AND i.resolvedAt >= :since
             ORDER BY i.resolvedAt DESC
            """)
    List<Object[]> statusPageResolvedSince(@Param("since") String since, Pageable pageable);

    /** {@code since} sonrasında çözülen olay sayısı (kayıt takımı, giren takım) başına: [teamId, createdByTeamId, count]. */
    @Query("""
            SELECT i.teamId, i.createdByTeamId, COUNT(i) FROM IncidentRecord i
             WHERE i.status = 'RESOLVED' AND i.resolvedAt IS NOT NULL AND i.resolvedAt >= :since
             GROUP BY i.teamId, i.createdByTeamId
            """)
    List<Object[]> statusPageResolvedSinceCounts(@Param("since") String since);

    // ── Teknik hata raporu anomali konusuna içe alma (2026-11-20) — METİN sütunu okumayan izdüşümler ─────────────────────

    /** İçe alma adayı satırı (TEXT sütunu yok). */
    interface ImportCandidate {
        Long getId();
        String getTitle();
        String getOccurredAt();
        String getResolvedAt();
        String getStatus();
        String getSeverity();
        String getChannel();
        Long getTechErrorCount();
        Boolean getOutageRelated();
        Integer getAffectedCustomers();
        Long getTeamId();
        Long getCreatedByTeamId();
        // Kanal süzgeci / arama / özet satırı (2026-12-25) — kısa sütunlar, TEXT yok
        String getService();
        String getAffectedServices();
        String getErrorCode();
        String getFunctionCode();
        String getChannelCode();
        String getOutageId();
        String getDetectedAt();
        Integer getDurationMinutes();
    }

    /**
     * Kanalın takımının olayları, raporun ayında (UTC ISO metin aralığı, Istanbul ay sınırları) başlamış olanlar; {@code overlap}
     * açıkken ayrıca DAHA ÖNCE başlamış ve ay içinde / sonra çözülmüş ya da hâlâ açık olanlar. En yeni önce, kimlik bağı bozar;
     * çağıran sayfa boyutuyla sınırlar.
     */
    @Query("""
            SELECT i.id AS id, i.title AS title, i.occurredAt AS occurredAt, i.resolvedAt AS resolvedAt, i.status AS status,
                   i.severity AS severity, i.channel AS channel, i.techErrorCount AS techErrorCount,
                   i.outageRelated AS outageRelated, i.affectedCustomers AS affectedCustomers, i.teamId AS teamId,
                   i.createdByTeamId AS createdByTeamId, i.service AS service, i.affectedServices AS affectedServices,
                   i.errorCode AS errorCode, i.functionCode AS functionCode, i.channelCode AS channelCode,
                   i.outageId AS outageId, i.detectedAt AS detectedAt, i.durationMinutes AS durationMinutes
              FROM IncidentRecord i
             WHERE i.teamId = :teamId
               AND ((i.occurredAt >= :from AND i.occurredAt < :to)
                    OR (:overlap = TRUE AND i.occurredAt < :from AND (i.resolvedAt IS NULL OR i.resolvedAt >= :from)))
             ORDER BY i.occurredAt DESC, i.id DESC
            """)
    @org.springframework.data.jpa.repository.QueryHints(
            @jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = "10000"))
    List<ImportCandidate> findImportCandidates(@Param("teamId") Long teamId, @Param("from") String from, @Param("to") String to,
                                               @Param("overlap") boolean overlap, Pageable page);

    /** İçe alma adayının ayrıntısı (yalnız gösterilen sayfanın satırları; açıklama ve kök neden ön ekle sınırlı). */
    interface ImportCandidateDetail {
        Long getId();
        String getCategory();
        String getAffectedApp();
        String getAffectedSystems();
        String getProblemTypes();
        String getDescriptionHead();
        String getRcaHead();
    }

    /**
     * Aday listesinin GÖSTERİLEN sayfası için ayrıntı (≤ sayfa boyutu kimlik; 2026-12-25): kısa sütunlar + açıklama ve kök
     * nedenin yalnız ilk 4000 karakteri (özet buradan üretilir — tam metin okunmaz).
     */
    @Query("""
            SELECT i.id AS id, i.category AS category, i.affectedApp AS affectedApp, i.affectedSystems AS affectedSystems,
                   i.problemTypes AS problemTypes, SUBSTRING(i.description, 1, 4000) AS descriptionHead,
                   SUBSTRING(i.rcaSummary, 1, 4000) AS rcaHead
              FROM IncidentRecord i
             WHERE i.id IN :ids
            """)
    @org.springframework.data.jpa.repository.QueryHints(
            @jakarta.persistence.QueryHint(name = "jakarta.persistence.query.timeout", value = "10000"))
    List<ImportCandidateDetail> findImportCandidateDetails(@Param("ids") Collection<Long> ids);

    /** Bağlı olayın durumu (rapor ekranının bağ rozeti) — TEXT sütunu yok. */
    interface LinkState {
        Long getId();
        String getTitle();
        String getStatus();
        String getOccurredAt();
        String getUpdatedAt();
        Long getTeamId();
        Long getCreatedByTeamId();
    }

    @Query("""
            SELECT i.id AS id, i.title AS title, i.status AS status, i.occurredAt AS occurredAt, i.updatedAt AS updatedAt,
                   i.teamId AS teamId, i.createdByTeamId AS createdByTeamId
              FROM IncidentRecord i
             WHERE i.id IN :ids
            """)
    List<LinkState> findLinkStates(@Param("ids") Collection<Long> ids);

    // ── Haftalık rapor önerileri / "Sistemden ekle" (2026-11-26, P14 / P15) ────────────────────────────────────────
    // Takım kuralı (bilinçli DAR): olay o takıma atanmış YA DA atanmamış ve o takımca oluşturulmuş — başka takıma atanmış
    // olay raporun takımına sayılmaz. Hafta [from, to) UTC ISO metni (İstanbul Pzt 00:00 → sonraki Pzt 00:00), sözlüksel
    // karşılaştırma (idx_inc_occurred_at). Her sorgu 5 sn sınırlı.

    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("""
            SELECT COUNT(i) FROM IncidentRecord i
             WHERE i.occurredAt >= :from AND i.occurredAt < :to AND i.slaBreached = TRUE
               AND (i.teamId = :team OR (i.teamId IS NULL AND i.createdByTeamId = :team))
            """)
    long countWeeklySlaBreached(@Param("team") Long team, @Param("from") String from, @Param("to") String to);

    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("""
            SELECT COUNT(p) FROM IncidentPostmortem p, IncidentRecord i
             WHERE p.incidentId = i.id AND p.status <> 'PUBLISHED'
               AND i.occurredAt >= :from AND i.occurredAt < :to
               AND (i.teamId = :team OR (i.teamId IS NULL AND i.createdByTeamId = :team))
            """)
    long countWeeklyOpenPostmortems(@Param("team") Long team, @Param("from") String from, @Param("to") String to);

    /** Haftanın olayları — DAR sütunlar {@code [id, title, occurredAt, resolvedAt, severity, status, slaBreached,
     *  durationMinutes, category]}, eski → yeni, tavan {@code page}. */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("""
            SELECT i.id, i.title, i.occurredAt, i.resolvedAt, i.severity, i.status, i.slaBreached, i.durationMinutes, i.category
              FROM IncidentRecord i
             WHERE i.occurredAt >= :from AND i.occurredAt < :to
               AND (i.teamId = :team OR (i.teamId IS NULL AND i.createdByTeamId = :team))
             ORDER BY i.occurredAt ASC, i.id ASC
            """)
    List<Object[]> findWeeklyFacts(@Param("team") Long team, @Param("from") String from, @Param("to") String to, Pageable page);
}
