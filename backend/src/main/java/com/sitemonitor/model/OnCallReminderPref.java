package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Kişisel "nöbetim başlamadan haber ver" tercihi (İ3 §12, 2026-12-03). Kişi başına tek satır; satır yoksa ya da
 * {@code enabled} false ise hiçbir hatırlatma gönderilmez (varsayılan KAPALI). Takım bildirimleri bundan etkilenmez.
 */
@Entity
@Table(name = "oncall_reminder_prefs")
@Data
@NoArgsConstructor
public class OnCallReminderPref {

    @Id
    @Column(name = "user_id")
    private Long userId;

    @Column(nullable = false)
    private Boolean enabled = false;

    /** Başlangıçtan kaç dakika önce (izinli değerler: {@code OnCallStartReminderService.MINUTES}). */
    @Column(name = "minutes_before", nullable = false)
    private Integer minutesBefore = 60;

    @Column(name = "push_enabled", nullable = false)
    private Boolean push = true;

    @Column(name = "mail_enabled", nullable = false)
    private Boolean mail = false;

    @Column(name = "updated_at", length = 30)
    private String updatedAt;
}
