package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Hatırlatmanın tamamlama geçmişi (2026-12-11): her "Tamamlandı" bir satır — hangi hedef tarihi, ne zaman, kim (ad anlık
 * görüntüsü), isteğe bağlı not. Hatırlatma başına en çok {@code ReminderRules.MAX_COMPLETIONS_KEPT} satır kalır.
 */
@Entity
@Table(name = "reminder_completions", indexes = @Index(name = "idx_remc_reminder", columnList = "reminder_id, id"))
@Data
@NoArgsConstructor
public class ReminderCompletion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "reminder_id", nullable = false)
    private Long reminderId;

    @Column(name = "target_date", length = 10)
    private String targetDate;

    @Column(name = "done_at", length = 30)
    private String doneAt;

    @Column(name = "done_by_name", length = 200)
    private String doneByName;

    @Column(length = 1000)
    private String note;
}
