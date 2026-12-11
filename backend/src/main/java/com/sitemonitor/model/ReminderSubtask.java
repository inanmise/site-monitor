package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Hatırlatmanın alt görevi (≤ 50). Hepsi bitse de ana hatırlatma kendiliğinden tamamlanmaz — kullanıcı işaretler. */
@Entity
@Table(name = "reminder_subtasks", indexes = @Index(name = "idx_rems_reminder", columnList = "reminder_id, sort_order"))
@Data
@NoArgsConstructor
public class ReminderSubtask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "reminder_id", nullable = false)
    private Long reminderId;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(nullable = false)
    private boolean done;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    @Column(name = "done_at", length = 30)
    private String doneAt;

    @Column(name = "done_by_name", length = 200)
    private String doneByName;
}
