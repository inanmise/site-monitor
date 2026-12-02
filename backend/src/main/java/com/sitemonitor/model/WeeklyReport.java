package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Takım bazlı haftalık durum raporu. Takım + yıl + ISO hafta no başına TEK
 * kayıt. İçerik content_json'da yapılandırılmış JSON olarak tutulur
 * (4 sabit madde — bkz. WeeklyReportService.DEFAULT_TEMPLATE_JSON).
 *
 * Durum makinesi: DRAFT → PENDING_APPROVAL → APPROVED (müdüre otomatik mail)
 *                                          → REJECTED (düzeltme notuyla; kaydetme DRAFT'a döndürür)
 *
 * <p>Durum geçişleri (2026-10-21, çok pod MP-39) {@code WeeklyReportRepository.claim*} koşullu UPDATE'leriyle yazılır;
 * {@code @DynamicUpdate}: kalan varlık kayıtları (takım aktarımı, hafta etiketi onarımı) yalnız DEĞİŞTİRDİĞİ kolonları
 * yazar — eş zamanlı bir geçişin durum / belirteç kolonlarını bayat kopyayla geri almaz.
 */
@Entity
@org.hibernate.annotations.DynamicUpdate
@Table(name = "weekly_reports",
    uniqueConstraints = @UniqueConstraint(name = "ux_weekly_report_team_week",
        columnNames = {"team_id", "report_year", "week_no"}),
    indexes = {
        @Index(name = "idx_wr_team",   columnList = "team_id"),
        @Index(name = "idx_wr_status", columnList = "status")
    })
@Data
@NoArgsConstructor
public class WeeklyReport {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    /** "year" H2'de anahtar kelime — kolon adı bilinçli olarak report_year. */
    @Column(name = "report_year", nullable = false)
    private Integer reportYear;

    @Column(name = "week_no", nullable = false)
    private Integer weekNo;

    /** Örn. "2026-W24 (8–12 Haziran 2026)" — mail konusunda ve UI'da kullanılır. */
    @Column(name = "week_label", length = 120)
    private String weekLabel;

    /** DRAFT | PENDING_APPROVAL | APPROVED | REJECTED */
    @Column(nullable = false, length = 24)
    private String status = "DRAFT";

    @Column(name = "content_json", columnDefinition = "TEXT", nullable = false)
    private String contentJson;

    /** PO iade notu — APPROVED olana kadar görünür kalır. */
    @Column(name = "reject_note", columnDefinition = "TEXT")
    private String rejectNote;

    private String submittedBy;
    private String submittedAt;
    private String approvedBy;
    private String approvedAt;
    private String rejectedBy;
    private String rejectedAt;

    /** Müdür mailinin gönderildiği an (SENT/QUEUED_RETRY). */
    private String sentAt;

    private String createdBy;
    private String createdAt;
    private String updatedBy;
    private String updatedAt;

    /** E-posta ile hızlı onay için tek-kullanımlık token (onaya gönderildiğinde üretilir,
     *  onaylanınca temizlenir). PO maildeki linke tıklayıp login'siz onaylar. */
    // GÜVENLİK (2026-10-08): token LOGIN'SİZ onay yetkisi taşır — API yanıtlarında ASLA yer almaz. Rapor GET / submit
    // yanıtları ham entity döndürüyordu; raporu gönderen takım üyesi token'ı okuyup kendi raporunu PO yerine
    // onaylayabiliyordu (approve-link/confirm herkese açık). Token yalnız PO'ya giden e-postadaki bağlantıda bulunur.
    @JsonIgnore
    @Column(name = "approval_token", length = 64)
    private String approvalToken;

    /** Onay token'ının son geçerlilik anı (ISO-8601, UTC). */
    @JsonIgnore
    @Column(name = "approval_token_expires_at")
    private String approvalTokenExpiresAt;

    /**
     * Yeniden onaya gönderimle yerini yenisine bırakmış SON belirteç (2026-11-26, inceleme D4): eski postadaki bağlantı nötr
     * "bu arada yeni sürüm onaya gönderildi" sayfası gösterir (güvenlik olayı değil). YALNIZ {@code claimSubmit} yazar
     * (hedefli UPDATE) — varlık kaydı ezmez. Karar veremez (yalnız sayfa metni).
     */
    @JsonIgnore
    @Column(name = "superseded_approval_token", length = 64, insertable = false, updatable = false)
    private String supersededApprovalToken;

    /** İyimser kilitleme sayacı — her içerik/durum değişiminde artar; istemci
     *  yüklediği sürümü kayıtta geri gönderir, uyuşmazlık 409 VERSION_CONFLICT. */
    @Column(nullable = false)
    private int version = 0;

    /** Yumuşak düzenleme kilidi — editör açıkken 45 sn'de bir heartbeat
     *  tazelenir; 180 sn aktivite yoksa kilit bayat sayılır. */
    @Column(name = "editing_by")
    private String editingBy;

    @Column(name = "editing_user_id")
    private Long editingUserId;

    @Column(name = "editing_heartbeat")
    private String editingHeartbeat;

    /** Onaya gönderim anındaki sağlık skoru (0-100, WeeklyScoreCalculator) — liste sütunu; null = eski kayıt. */
    @Column(name = "score")
    private Integer score;

    /**
     * Onaya gönderim anının gösterge görüntüsü (2026-11-26, P16): müdür postası / önizleme / tekrar gönderim, PO'nun gördüğü
     * sayıları kullanır. JSON {@code {"v":1,"submitted_at":…,"kpi":{…}}}. YALNIZ hedefli koşullu UPDATE yazar
     * ({@code WeeklyReportRepository.writeKpiSnapshot}, {@code claimSubmit} temizler) — varlık kaydı (aktarım, etiket onarımı)
     * asla ezmez ve yazmaz. API yanıtında yer almaz (boyut). NULL = eski rapor / yazılamadı → canlı sayılar (bugünkü çıktı).
     */
    @JsonIgnore
    @Column(name = "kpi_snapshot", columnDefinition = "TEXT", insertable = false, updatable = false)
    private String kpiSnapshot;
}
