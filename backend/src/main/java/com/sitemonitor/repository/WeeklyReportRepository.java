package com.sitemonitor.repository;

import com.sitemonitor.model.WeeklyReport;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface WeeklyReportRepository extends JpaRepository<WeeklyReport, Long> {

    /** Ayar ekranı: takım → rapor sayısı (modül kapatılırken "veri var mı" uyarısı için). */
    @org.springframework.data.jpa.repository.Query("SELECT r.teamId, COUNT(r) FROM WeeklyReport r GROUP BY r.teamId")
    java.util.List<Object[]> countByTeam();

    /** Yıl filtresi dropdown'ı — rapor bulunan yıllar (yeni → eski). */
    @Query("SELECT DISTINCT r.reportYear FROM WeeklyReport r"
            + " WHERE (:teamId IS NULL OR r.teamId = :teamId) ORDER BY r.reportYear DESC")
    List<Integer> findDistinctYears(@Param("teamId") Long teamId);

    List<WeeklyReport> findByTeamIdAndReportYearOrderByWeekNoDesc(Long teamId, Integer reportYear);

    /** ADMIN görünümü — tüm takımlar. */
    List<WeeklyReport> findByReportYearOrderByTeamIdAscWeekNoDesc(Integer reportYear);

    Optional<WeeklyReport> findByTeamIdAndReportYearAndWeekNo(Long teamId, Integer reportYear, Integer weekNo);

    /** E-posta ile hızlı onay — token ile rapor bulma. */
    Optional<WeeklyReport> findByApprovalToken(String approvalToken);

    /**
     * Yeniden onaya gönderimle YERİNİ YENİSİNE bırakmış belirteç (2026-11-26, inceleme D4) — eski postadaki bağlantı "bu arada
     * yeni sürüm onaya gönderildi" desin (nötr sayfa, güvenlik olayı YOK). Yalnız belirteç bulunamadığında okunur (nadir).
     */
    Optional<WeeklyReport> findFirstBySupersededApprovalToken(String supersededApprovalToken);

    /** Yeni hafta şablonunun kaynağı — takımın en güncel raporu. */
    Optional<WeeklyReport> findFirstByTeamIdOrderByReportYearDescWeekNoDesc(Long teamId);

    /**
     * Takım kümesinin her biri için EN GÜNCEL rapor (yıl/hafta) — TEK sorgu (2026-10-01, performans: takım başına
     * {@link #findFirstByTeamIdOrderByReportYearDescWeekNoDesc} yerine). Taşınabilir JPQL (PostgreSQL {@code DISTINCT ON}
     * H2'de yok): {@code (takım, yıl, hafta)} tekil olduğundan ({@code ux_weekly_report_team_week}) takım başına en çok
     * bir satır döner. {@code yıl*100 + hafta} sırası (yıl, hafta) sırasıyla aynıdır (hafta ≤ 53).
     */
    @Query("SELECT r FROM WeeklyReport r WHERE r.teamId IN :teamIds"
            + " AND (r.reportYear * 100 + r.weekNo) = (SELECT MAX(r2.reportYear * 100 + r2.weekNo)"
            + " FROM WeeklyReport r2 WHERE r2.teamId = r.teamId)")
    List<WeeklyReport> findLatestPerTeam(@Param("teamIds") java.util.Collection<Long> teamIds);

    /** Logout/oturum sonu: kullanıcının elindeki tüm düzenleme kilitlerini serbest bırak. */
    @Modifying
    @Query("UPDATE WeeklyReport r SET r.editingBy = null, r.editingUserId = null,"
            + " r.editingHeartbeat = null WHERE r.editingUserId = :userId")
    int clearLocksByUser(@Param("userId") Long userId);

    // ── Durum geçişi SAHİPLENMELERİ (2026-10-21, çok pod MP-39) ─────────────────────────────────────────────────────
    // Gönder / onayla / iade et / yeniden gönder / revize: durum ÖNCE tek koşullu UPDATE ile alınır (kendi işleminde,
    // anında kesinleşir); e-posta + push YALNIZ kazanan (dönen satır sayısı 1) tarafından gönderilir. Çift tık, iki
    // sekme, iki pod ya da uygulama içi onay ∥ e-posta bağlantısı yarışında ikinci istek 0 alır ve güncel durumu görür.
    // Durum + onay alanları TEK ifadede yazılır — tam varlık kaydı (save) yarışan bir geçişi geri alamaz.

    /**
     * DRAFT → PENDING_APPROVAL; düzenleme kilidi biter, yeni onay belirteci yazılır. Geri çekilmiş raporun satırda kalan
     * eski belirteci {@code supersededApprovalToken}'a taşınır (inceleme D4 — eski bağlantı nötr "yeni sürüm gönderildi" der);
     * belirteç yoksa (iade / onay sildi) önceki taşınmış değer korunur. SET ifadeleri ESKİ satır değerlerini okur (SQL
     * standardı — PostgreSQL / H2); yine de taşıma atamadan önce yazılır.
     */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.status = 'PENDING_APPROVAL', r.version = r.version + 1,"
            + " r.editingUserId = null, r.editingBy = null, r.editingHeartbeat = null,"
            + " r.submittedBy = :by, r.submittedAt = :at, r.updatedBy = :by, r.updatedAt = :at,"
            + " r.supersededApprovalToken = COALESCE(r.approvalToken, r.supersededApprovalToken),"
            + " r.approvalToken = :token, r.approvalTokenExpiresAt = :expiresAt, r.score = :score,"
            + " r.kpiSnapshot = null"
            + " WHERE r.id = :id AND r.status = 'DRAFT'")
    int claimSubmit(@Param("id") Long id, @Param("by") String by, @Param("at") String at,
                    @Param("token") String token, @Param("expiresAt") String expiresAt, @Param("score") Integer score);

    /**
     * PENDING_APPROVAL → DRAFT (onaydan geri çekme, 2026-11-26, P3): sürüm +1, belirtecin SÜRESİ biter. Belirteç BİLEREK
     * silinmez — PO'nun elindeki bağlantı "takım raporu geri çekti" diyebilsin ({@code approvalTokenStatus} → withdrawn).
     * Belirteç + DRAFT yalnız bu geçişten sonra oluşur (onay / iade belirteci siler); tüm bağlantı sahiplenmeleri
     * PENDING_APPROVAL istediği için bağlantı karar VEREMEZ; yeniden onaya gönderim belirteci değiştirir.
     */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.status = 'DRAFT', r.version = r.version + 1,"
            + " r.approvalTokenExpiresAt = null, r.updatedBy = :by, r.updatedAt = :at"
            + " WHERE r.id = :id AND r.status = 'PENDING_APPROVAL'")
    int claimWithdraw(@Param("id") Long id, @Param("by") String by, @Param("at") String at);

    /**
     * {@link #claimWithdraw} + istemcinin açtığı SÜRÜM (inceleme D1): eski sekme, kendisinden sonra yapılmış bir yeniden
     * gönderimi geri çekemez. 0 satır + rapor hâlâ onay bekliyor = "rapor değişti, yenileyin".
     */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.status = 'DRAFT', r.version = r.version + 1,"
            + " r.approvalTokenExpiresAt = null, r.updatedBy = :by, r.updatedAt = :at"
            + " WHERE r.id = :id AND r.status = 'PENDING_APPROVAL' AND r.version = :version")
    int claimWithdrawAtVersion(@Param("id") Long id, @Param("version") int version, @Param("by") String by, @Param("at") String at);

    /**
     * Gönderim anı gösterge görüntüsü (2026-11-26, P16) — YALNIZ aynı gönderim döngüsünde: rapor hâlâ onay bekliyor,
     * {@code submittedAt} bu gönderimin anı VE onay belirteci bu gönderimin belirteci (her gönderimde yeni ve tekil —
     * inceleme D11: aynı saniyede geri çek + yeniden gönder de eski görüntüyü yeni döngüye yazamaz). 0 satır = döngü değişti
     * (canlı sayıya düşülür).
     */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.kpiSnapshot = :snapshot"
            + " WHERE r.id = :id AND r.status = 'PENDING_APPROVAL' AND r.submittedAt = :submittedAt"
            + " AND r.approvalToken = :token")
    int writeKpiSnapshot(@Param("id") Long id, @Param("submittedAt") String submittedAt, @Param("token") String token,
                         @Param("snapshot") String snapshot);

    /**
     * Aktarım (inceleme D2): raporun gönderim anı görüntüsü ESKİ takımın göstergeleriydi — temizlenir, yeni takım canlı
     * sayılarla gösterilir. Yalnız bu kolon.
     */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.kpiSnapshot = null WHERE r.id = :id AND r.kpiSnapshot IS NOT NULL")
    int clearKpiSnapshot(@Param("id") Long id);

    /**
     * Bildirim kutusu (2026-11-26, P5): kurum geneli AÇIK haftalık rapor işleri — onay bekleyenler ve {@code since}'tan sonra
     * iade edilenler. DAR sütunlar {@code [id, teamId, reportYear, weekNo, status, submittedAt, submittedBy, rejectedAt,
     * rejectedBy]}; kapsam süzgeci çağrıda bellekte. Tavan {@code page} (çağıran 500), 5 sn sorgu sınırı. İndeks idx_wr_status.
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("SELECT r.id, r.teamId, r.reportYear, r.weekNo, r.status, r.submittedAt, r.submittedBy, r.rejectedAt, r.rejectedBy"
            + " FROM WeeklyReport r WHERE r.status = 'PENDING_APPROVAL'"
            + " OR (r.status = 'REJECTED' AND r.rejectedAt >= :since) ORDER BY r.id DESC")
    List<Object[]> findInboxOpenRows(@Param("since") String since, org.springframework.data.domain.Pageable page);

    /**
     * "Bu hafta" şeridi (2026-12-25, P-B incelemesi): takımların İKİ haftası (bu ISO hafta + bir önceki) TEK dar okumada —
     * içerik JSON'u, posta durumları, yorum sayıları OKUNMAZ (Kişisel Panom'un haftalık rapor kutusu ve TV duvarı bunu
     * yoklar). Sütunlar {@code [teamId, reportYear, weekNo, id, status, updatedAt, sentAt, submittedBy, approvedBy,
     * updatedBy, createdBy]}. Çağıran takım kimliklerini 500'lük dilimlerle verir; 5 sn sorgu sınırı. İndeks
     * ux_weekly_report_team_week.
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("SELECT r.teamId, r.reportYear, r.weekNo, r.id, r.status, r.updatedAt, r.sentAt, r.submittedBy, r.approvedBy,"
            + " r.updatedBy, r.createdBy FROM WeeklyReport r WHERE r.teamId IN :teamIds"
            + " AND ((r.reportYear = :y1 AND r.weekNo = :w1) OR (r.reportYear = :y2 AND r.weekNo = :w2))")
    List<Object[]> findWeekStripRows(@Param("teamIds") java.util.Collection<Long> teamIds,
                                     @Param("y1") Integer y1, @Param("w1") Integer w1,
                                     @Param("y2") Integer y2, @Param("w2") Integer w2);

    /** PENDING_APPROVAL → APPROVED (uygulama içi onay); belirteç ve kilit temizlenir, iade notu silinir. */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.status = 'APPROVED', r.version = r.version + 1,"
            + " r.editingUserId = null, r.editingBy = null, r.editingHeartbeat = null,"
            + " r.approvalToken = null, r.approvalTokenExpiresAt = null,"
            + " r.approvedBy = :by, r.approvedAt = :at, r.rejectNote = null, r.updatedBy = :by, r.updatedAt = :at"
            + " WHERE r.id = :id AND r.status = 'PENDING_APPROVAL'")
    int claimApprove(@Param("id") Long id, @Param("by") String by, @Param("at") String at);

    /**
     * {@link #claimApprove} + PO'nun açtığı SÜRÜM (inceleme O1): geri çek → düzenle → yeniden gönder sonrasında eski sayfa,
     * görmediği içeriği onaylayamaz. 0 satır + rapor hâlâ onay bekliyor = "rapor değişti, yenileyin".
     */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.status = 'APPROVED', r.version = r.version + 1,"
            + " r.editingUserId = null, r.editingBy = null, r.editingHeartbeat = null,"
            + " r.approvalToken = null, r.approvalTokenExpiresAt = null,"
            + " r.approvedBy = :by, r.approvedAt = :at, r.rejectNote = null, r.updatedBy = :by, r.updatedAt = :at"
            + " WHERE r.id = :id AND r.status = 'PENDING_APPROVAL' AND r.version = :version")
    int claimApproveAtVersion(@Param("id") Long id, @Param("version") int version, @Param("by") String by, @Param("at") String at);

    /** E-posta bağlantısıyla onay — {@link #claimApprove} + belirteç HÂLÂ bu belirteç (yeniden gönderimle yenilenmemiş). */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.status = 'APPROVED', r.version = r.version + 1,"
            + " r.editingUserId = null, r.editingBy = null, r.editingHeartbeat = null,"
            + " r.approvalToken = null, r.approvalTokenExpiresAt = null,"
            + " r.approvedBy = :by, r.approvedAt = :at, r.rejectNote = null, r.updatedBy = :by, r.updatedAt = :at"
            + " WHERE r.id = :id AND r.status = 'PENDING_APPROVAL' AND r.approvalToken = :token")
    int claimApproveByToken(@Param("id") Long id, @Param("token") String token,
                            @Param("by") String by, @Param("at") String at);

    /** PENDING_APPROVAL → REJECTED (uygulama içi iade); belirteç temizlenir, not yazılır. */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.status = 'REJECTED', r.version = r.version + 1,"
            + " r.approvalToken = null, r.approvalTokenExpiresAt = null,"
            + " r.rejectNote = :note, r.rejectedBy = :by, r.rejectedAt = :at, r.updatedBy = :by, r.updatedAt = :at"
            + " WHERE r.id = :id AND r.status = 'PENDING_APPROVAL'")
    int claimReject(@Param("id") Long id, @Param("note") String note, @Param("by") String by, @Param("at") String at);

    /** {@link #claimReject} + PO'nun açtığı SÜRÜM (inceleme O1). */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.status = 'REJECTED', r.version = r.version + 1,"
            + " r.approvalToken = null, r.approvalTokenExpiresAt = null,"
            + " r.rejectNote = :note, r.rejectedBy = :by, r.rejectedAt = :at, r.updatedBy = :by, r.updatedAt = :at"
            + " WHERE r.id = :id AND r.status = 'PENDING_APPROVAL' AND r.version = :version")
    int claimRejectAtVersion(@Param("id") Long id, @Param("version") int version, @Param("note") String note,
                             @Param("by") String by, @Param("at") String at);

    /** E-posta bağlantısıyla iade — {@link #claimReject} + belirteç hâlâ bu belirteç. */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.status = 'REJECTED', r.version = r.version + 1,"
            + " r.approvalToken = null, r.approvalTokenExpiresAt = null,"
            + " r.rejectNote = :note, r.rejectedBy = :by, r.rejectedAt = :at, r.updatedBy = :by, r.updatedAt = :at"
            + " WHERE r.id = :id AND r.status = 'PENDING_APPROVAL' AND r.approvalToken = :token")
    int claimRejectByToken(@Param("id") Long id, @Param("token") String token, @Param("note") String note,
                           @Param("by") String by, @Param("at") String at);

    /** Onaylı raporu müdüre YENİDEN gönderme — okunan sürüm hâlâ geçerliyse sürüm +1 (eşzamanlı ikinci tık 0 alır). */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.version = r.version + 1, r.updatedBy = :by, r.updatedAt = :at"
            + " WHERE r.id = :id AND r.status = 'APPROVED' AND r.version = :version")
    int claimResend(@Param("id") Long id, @Param("version") int version, @Param("by") String by, @Param("at") String at);

    /** APPROVED → DRAFT (revize); onay / gönderim alanları sıfırlanır. */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.status = 'DRAFT', r.version = r.version + 1,"
            + " r.sentAt = null, r.approvedBy = null, r.approvedAt = null, r.updatedBy = :by, r.updatedAt = :at"
            + " WHERE r.id = :id AND r.status = 'APPROVED'")
    int claimReopen(@Param("id") Long id, @Param("by") String by, @Param("at") String at);

    /** Müdür postası gitti — gönderim anı, YALNIZ aynı onay döngüsündeyse (arada revize edilmemişse) yazılır.
     *  {@code approvedAt} null olan eski onaylı satırlar için "-" geçilir. */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.sentAt = :at"
            + " WHERE r.id = :id AND r.status = 'APPROVED' AND COALESCE(r.approvedAt, '-') = :approvedAt")
    int markSent(@Param("id") Long id, @Param("approvedAt") String approvedAt, @Param("at") String at);

    /**
     * İçerik kaydı — okunan sürüm hâlâ geçerliyse (her durum geçişi sürümü artırır). Bayat bir kaydın onaya gönderilmiş /
     * onaylanmış raporu taslağa geri çevirmesi (ve belirteci silmesi) böylece imkânsız: 0 satır = VERSION_CONFLICT.
     */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.contentJson = :content, r.status = :status, r.version = r.version + 1,"
            + " r.updatedBy = :by, r.updatedAt = :at WHERE r.id = :id AND r.version = :version")
    int updateContent(@Param("id") Long id, @Param("version") int version, @Param("content") String content,
                      @Param("status") String status, @Param("by") String by, @Param("at") String at);

    /** Düzenleme kilidini al / tazele — YALNIZ kilit kolonları (durum ve belirteç kolonlarına dokunmaz). */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.editingUserId = :userId, r.editingBy = :by, r.editingHeartbeat = :at"
            + " WHERE r.id = :id")
    int setEditingLock(@Param("id") Long id, @Param("userId") Long userId, @Param("by") String by, @Param("at") String at);

    /** Kilit kalp atışı — yalnız kilit HÂLÂ bu kullanıcıdaysa. */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.editingHeartbeat = :at WHERE r.id = :id AND r.editingUserId = :userId")
    int touchEditingLock(@Param("id") Long id, @Param("userId") Long userId, @Param("at") String at);

    /**
     * Hafta etiketi onarımı (açılış, 2026-12-25): yalnız kimlik + yıl + hafta + etiket — {@code content_json} (rapor
     * gövdesi, rapor başına onlarca KB) her pod açılışında okunmaz. Kimlik sırasıyla.
     */
    @Query("SELECT r.id, r.reportYear, r.weekNo, r.weekLabel FROM WeeklyReport r"
            + " WHERE r.reportYear IS NOT NULL AND r.weekNo IS NOT NULL ORDER BY r.id ASC")
    List<Object[]> findWeekLabelRows();

    /** Hafta etiketini YALNIZ farklıysa yazar — başka kolona dokunmaz (eşzamanlı içerik / durum yazımı korunur). */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.weekLabel = :label"
            + " WHERE r.id = :id AND (r.weekLabel IS NULL OR r.weekLabel <> :label)")
    int updateWeekLabelIfDifferent(@Param("id") Long id, @Param("label") String label);

    /** Kendi kilidini bırak — başkasının kilidine dokunmaz. */
    @Modifying
    @Transactional
    @Query("UPDATE WeeklyReport r SET r.editingUserId = null, r.editingBy = null, r.editingHeartbeat = null"
            + " WHERE r.id = :id AND r.editingUserId = :userId")
    int releaseEditingLock(@Param("id") Long id, @Param("userId") Long userId);

    /**
     * Görsel silmeden önce (inceleme M2, 2026-12-02): bu görsele bağlantı içerebilecek BAŞKA raporlar — dar ve sınırlı.
     * Yalnız görselin takımı, görselin yüklenmesinden (eksi pay) SONRA içeriği yazılmış raporlar ({@code updatedAt}
     * yalnız artar; görsele bağlantı ancak yüklemeden sonra yazılabilir), kimlik sırasıyla anahtar kümeli sayfa,
     * 5 sn sorgu zaman aşımı. {@code :pattern} yalnız sabit yol + rakamlardan oluşur (LIKE joker karakteri taşımaz);
     * öneki eşleşen başka kimlikler ({@code 12} ↔ {@code 123}) çağıranda tam sınırla elenir.
     */
    @org.springframework.data.jpa.repository.QueryHints(@jakarta.persistence.QueryHint(
            name = "jakarta.persistence.query.timeout", value = "5000"))
    @Query("SELECT r.id, r.weekLabel, r.contentJson FROM WeeklyReport r WHERE r.teamId = :team AND r.id <> :rid"
            + " AND r.id > :after AND (r.updatedAt >= :since OR r.updatedAt IS NULL) AND r.contentJson LIKE :pattern"
            + " ORDER BY r.id ASC")
    List<Object[]> findImageReferenceCandidates(@Param("team") Long team, @Param("rid") Long rid,
                                                @Param("after") Long after, @Param("since") String since,
                                                @Param("pattern") String pattern,
                                                org.springframework.data.domain.Pageable page);
}
