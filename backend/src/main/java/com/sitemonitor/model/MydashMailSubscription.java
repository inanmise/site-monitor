package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Kişisel Panom "sabah özeti" e-posta aboneliği (P-D, 2026-12-25). Kişi başına tek satır; satır yoksa ya da
 * {@code enabled} false ise hiçbir özet gönderilmez (varsayılan KAPALI). Özet yalnız kişinin KENDİ izin ve kapsamıyla
 * hazırlanır; başkasının verisi hiçbir yoldan girmez.
 */
@Entity
@Table(name = "mydash_mail_subscriptions")
@Data
@NoArgsConstructor
public class MydashMailSubscription {

    @Id
    @Column(name = "user_id")
    private Long userId;

    @Column(nullable = false)
    private Boolean enabled = false;

    /** Gönderim saati {@code HH:mm}, Europe/Istanbul. */
    @Column(name = "send_time", length = 5, nullable = false)
    private String sendTime = "08:00";

    /** true = yalnız hafta içi (Cumartesi / Pazar gönderilmez). */
    @Column(name = "weekdays_only", nullable = false)
    private Boolean weekdaysOnly = true;

    /** Özeti alınacak pano kimliği ({@code main} ya da kişinin ek panosu; takım panosu değil). */
    @Column(name = "dashboard_id", length = 40, nullable = false)
    private String dashboardId = "main";

    /** Seçili kayıtlı görünümler: JSON {@code [{"list":"http","name":"..."}]}, en çok 5. */
    @Column(name = "saved_views", columnDefinition = "TEXT")
    private String savedViews;

    @Version
    private Long version;

    @Column(name = "updated_at", length = 30)
    private String updatedAt;
}
