package com.sitemonitor.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Gece AD hesap eşitlemesinin bir turu (Y2, 2026-12-03). Tur başında RUNNING yazılır (sahiplenme kanıtı), pasife alınan her
 * kişi {@code deactivated_json}'a turun içinde eklenir (koşucu pod ölürse sonraki tur bildirimi bu listeden tamamlar), tur
 * sonunda son durum yazılır. Ayrıntıda kişi listesi (kullanıcı adı, görünen ad, neden) ve fark raporunun ALAN ANAHTARLARI
 * vardır — AD / yerel DEĞERLERİ (e-posta, telefon) saklanmaz. Kendi kendini budar (son {@code AdAccountSyncService.KEEP_RUNS}).
 *
 * <p>Tablo ve sütun adları KALICIDIR.
 */
@Entity
@Table(name = "ad_account_sync_runs", indexes = @Index(name = "idx_adsync_started", columnList = "started_at"))
@Data
@NoArgsConstructor
public class AdAccountSyncRun {

    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String DRY_RUN = "DRY_RUN";
    public static final String ABORTED = "ABORTED";
    public static final String SKIPPED = "SKIPPED";
    public static final String FAILED = "FAILED";
    public static final String INTERRUPTED = "INTERRUPTED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "started_at", length = 30, nullable = false)
    private String startedAt;

    @Column(name = "finished_at", length = 30)
    private String finishedAt;

    @Column(name = "status", length = 24, nullable = false)
    private String status;

    /** Durumun nedeni (kalıcı kod; arayüz {@code adsync.outcome.<kod>}). */
    @Column(name = "outcome", length = 40)
    private String outcome;

    /** SCHEDULED | MANUAL. */
    @Column(name = "trigger_kind", length = 16)
    private String triggerKind;

    @Column(name = "triggered_by", length = 120)
    private String triggeredBy;

    @Column(name = "pod", length = 120)
    private String pod;

    @Column(name = "ldap_users")
    private Integer ldapUsers;

    @Column(name = "checked")
    private Integer checked;

    @Column(name = "disabled_count")
    private Integer disabledCount;

    @Column(name = "not_found_count")
    private Integer notFoundCount;

    @Column(name = "expired_count")
    private Integer expiredCount;

    @Column(name = "deactivated_count")
    private Integer deactivatedCount;

    @Column(name = "drift_count")
    private Integer driftCount;

    @Column(name = "threshold_pct")
    private Integer thresholdPct;

    @Column(name = "threshold_min")
    private Integer thresholdMin;

    /** [{id, username, name, reason, team_id}] — turun içinde hedefli UPDATE ile büyür. */
    @Column(name = "deactivated_json", columnDefinition = "TEXT", insertable = false, updatable = false)
    private String deactivatedJson;

    /** Eşik / kuru koşu: pasife ALINACAK olanlar (yazılmadı) — aynı biçim. */
    @Column(name = "candidates_json", columnDefinition = "TEXT")
    private String candidatesJson;

    /** [{id, username, name, fields:[anahtar…]}] (≤ {@code AdAccountSyncService.MAX_DRIFT_ROWS}). */
    @Column(name = "drift_json", columnDefinition = "TEXT")
    private String driftJson;

    /** Bildirim sahiplenmesi: NULL → SENDING → SENT / SKIPPED / NONE (yalnız hedefli koşullu UPDATE yazar). */
    @Column(name = "notify_state", length = 24, insertable = false, updatable = false)
    private String notifyState;

    @Column(name = "bind_password_expires_at", length = 30)
    private String bindPasswordExpiresAt;

    @Column(name = "error", length = 300)
    private String error;
}
