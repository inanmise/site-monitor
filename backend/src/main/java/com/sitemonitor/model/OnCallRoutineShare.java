package com.sitemonitor.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Nöbet rutini "Kişiye bildir" gönderimi (2026-12-02): bir sorunun, görev notunun ya da gün notunun seçilen kişilere
 * iletilmesi (SHARE), sorun ataması (ASSIGN), çözüldü bildirimi (RESOLVED) ve yeni yanıt bildirimi (REPLY). Başlık / önem /
 * alıntı GÖNDERİM ANINDAKİ hâlidir (sonradan değişen sorun eski bildirimi değiştirmez). Alıcılar
 * {@link OnCallRoutineShareRecipient}. Yalnız düz SQL yazar ({@code OnCallRoutineShareStore}); satır asla geri yazılmaz.
 */
@Entity
@Table(name = "oncall_routine_shares",
        indexes = {
                @Index(name = "idx_ors_problem", columnList = "problem_id, id"),
                @Index(name = "idx_ors_sender_created", columnList = "sender_id, created_at"),
                @Index(name = "idx_ors_team_created", columnList = "team_id, created_at"),
                // görev notu için "10 dk içinde bildirildi mi" (item_id)
                @Index(name = "idx_ors_item", columnList = "item_id, id")
        })
@Data
@NoArgsConstructor
public class OnCallRoutineShare {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "team_id", nullable = false)
    private Long teamId;

    /** SHARE | ASSIGN | RESOLVED | REPLY. */
    @Column(length = 12, nullable = false)
    private String kind;

    /** PROBLEM | ITEM_NOTE | DAY_NOTE. */
    @Column(name = "source_kind", length = 12, nullable = false)
    private String sourceKind;

    @Column(name = "problem_id")
    private Long problemId;

    @Column(name = "item_id")
    private Long itemId;

    @Column(name = "task_id", length = 40)
    private String taskId;

    @Column(name = "routine_day", length = 10, nullable = false)
    private String routineDay;

    /** Görev / sorun başlığı (gönderim anı). */
    @Column(length = 300)
    private String title;

    /** Sorunun önemi (gönderim anı) — not kaynaklarında boş. */
    @Column(length = 8)
    private String severity;

    /** Sorun notu / görev notu / gün notu / yanıt metninden alıntı (≤ 1000 karakter). */
    @Column(length = 1000)
    private String excerpt;

    /** Gönderenin mesajı (isteğe bağlı, ≤ 500 karakter). */
    @Column(length = 500)
    private String message;

    @Column(name = "comment_id")
    private Long commentId;

    /** Bir kez kuralının anahtarı (ör. çözüldü bildiriminde çözülme damgası). */
    @Column(name = "ref_key", length = 80)
    private String refKey;

    @JsonIgnore
    @Column(name = "sender_id")
    private Long senderId;

    @Column(name = "sender_name", length = 200)
    private String senderName;

    @Column(name = "created_at", length = 30, nullable = false)
    private String createdAt;
}
