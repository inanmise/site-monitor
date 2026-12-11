package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Hatırlatma (2026-12-11, Hatırlatmalar modülü). Sahip türü {@code TEAM} (takıma ait — oluşturan ayrılsa da takımda kalır;
 * isteğe bağlı sorumlu kişi) ya da {@code USER} (kişisel — yalnız sahibi görür ve yönetir). Bitiş {@code due_date}
 * (Europe/Istanbul günü) + {@code due_time} (HH:mm, isteğe bağlı); ikisi de boşsa tarihsiz hatırlatmadır. Tekrarlıda
 * {@code anchor_date} ilk hedeftir; sonraki hedefler çapadan hesaplanır ({@code ReminderRules.nextTarget}).
 *
 * <p>{@code notified_*} sütunları bildirim işinin son talep ettiği başvurudur — her dakika talep tablosuna gidilmesin diye;
 * yalnız işin hedefli UPDATE'i yazar ({@code updatable = false}). {@code scheduled_at}: bu anın öncesindeki bildirim anları
 * gönderilmez (yeni / değişen hedef geçmiş anları göndermez). Kullanıcı kimliği taşıyan alanlar JSON'a çıkmaz (yanıt elle
 * kurulur, opak kimlikle).
 */
@Entity
@Table(name = "reminders", indexes = {
        @Index(name = "idx_rem_team", columnList = "team_id"),
        @Index(name = "idx_rem_owner_user", columnList = "owner_user_id"),
        @Index(name = "idx_rem_status_due", columnList = "status, due_date"),
        @Index(name = "idx_rem_list", columnList = "list_id")
})
@Data
@NoArgsConstructor
public class Reminder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** TEAM | USER */
    @Column(name = "owner_type", nullable = false, length = 8)
    private String ownerType;

    @Column(name = "team_id")
    private Long teamId;

    @JsonIgnore
    @Column(name = "owner_user_id")
    private Long ownerUserId;

    @Column(name = "list_id")
    private Long listId;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(columnDefinition = "TEXT")
    private String notes;

    @Column(length = 2000)
    private String url;

    @Column(nullable = false)
    private boolean flagged;

    /** NONE | LOW | MEDIUM | HIGH */
    @Column(nullable = false, length = 8)
    private String priority = "NONE";

    /** Virgüllü etiketler (≤ 20 × 50). */
    @Column(length = 1100)
    private String tags;

    @Column(name = "due_date", length = 10)
    private String dueDate;

    @Column(name = "due_time", length = 5)
    private String dueTime;

    @Column(name = "anchor_date", length = 10)
    private String anchorDate;

    /** NONE | MONTH | YEAR */
    @Column(name = "repeat_unit", nullable = false, length = 8)
    private String repeatUnit = "NONE";

    @Column(name = "repeat_every")
    private Integer repeatEvery;

    /** Ön uyarı günleri, virgüllü (ör. "90,30,7"); boş metin = ön uyarı yok. */
    @Column(name = "lead_days", length = 60)
    private String leadDays;

    @JsonIgnore
    @Column(name = "responsible_user_id")
    private Long responsibleUserId;

    @Column(name = "notify_mail", nullable = false)
    private boolean notifyMail = true;

    @Column(name = "notify_push", nullable = false)
    private boolean notifyPush = true;

    /** ACTIVE | DONE */
    @Column(nullable = false, length = 10)
    private String status = "ACTIVE";

    @Column(name = "done_at", length = 30)
    private String doneAt;

    @Column(name = "done_by_name", length = 200)
    private String doneByName;

    @Column(name = "done_note", length = 1000)
    private String doneNote;

    /** Son "hâlâ geçerli" teyidi (İstanbul günü); yoksa oluşturma günü esas. */
    @Column(name = "valid_confirmed_at", length = 10)
    private String validConfirmedAt;

    /** Bu andan (UTC ISO) önceki bildirim anları gönderilmez. */
    @Column(name = "scheduled_at", length = 30)
    private String scheduledAt;

    @JsonIgnore
    @Column(name = "notified_main", length = 80, updatable = false)
    private String notifiedMain;

    @JsonIgnore
    @Column(name = "notified_esc", length = 80, updatable = false)
    private String notifiedEsc;

    @JsonIgnore
    @Column(name = "notified_val", length = 80, updatable = false)
    private String notifiedVal;

    @Column(name = "created_at", length = 30)
    private String createdAt;

    @JsonIgnore
    @Column(name = "created_by_id")
    private Long createdById;

    @Column(name = "created_by_name", length = 200)
    private String createdByName;

    @Column(name = "updated_at", length = 30)
    private String updatedAt;

    @Column(name = "updated_by_name", length = 200)
    private String updatedByName;

    @Version
    private Long version;
}
