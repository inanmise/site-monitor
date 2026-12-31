package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Var olan bir nabız izlemesine gelip REDDEDİLEN istek (2026-12-25): anahtar yok / yanlış / adreste, kaynak izinli değil,
 * izleme başına oran sınırı. Bilinmeyen genel kimlik asla kaydedilmez. İzleme başına en yeni 20 satır tutulur, saklama
 * 30 gün; kaynak IP ve kullanıcı aracısı KİMLİK İZİdir ({@code IdentityMask}: yalnız genel yönetici + AUDIT görür).
 * Anahtar, gövde ve ileti asla saklanmaz.
 */
@Entity
@Table(name = "heartbeat_rejections",
       indexes = {@Index(name = "idx_hbr_mon_id", columnList = "monitor_id,id"),
                  @Index(name = "idx_hbr_ms", columnList = "rejected_ms")})
@Data
@NoArgsConstructor
public class HeartbeatRejection {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "monitor_id", nullable = false)
    private Long monitorId;

    /** UTC ISO saniye — saklama kuralı bu kolondan okur. */
    @Column(name = "rejected_at", nullable = false, length = 30)
    private String rejectedAt;

    /** Ret anı (epoch ms, veritabanı saatine çapalı). */
    @Column(name = "rejected_ms", nullable = false)
    private Long rejectedMs;

    /** Ret gerekçesi kodu — KALICI ({@code HeartbeatRejectionRecorder.REASONS}). */
    @Column(name = "reason", nullable = false, length = 20)
    private String reason;

    /** İstenen sinyal (yol soneki): SUCCESS | FAIL | START. */
    @Column(name = "signal", length = 10)
    private String signal;

    @Column(name = "source_ip", length = 50)
    private String sourceIp;

    /** Denetim karakterlerinden arındırılmış, maskeli kullanıcı aracısı (≤ 200). */
    @Column(name = "user_agent", length = 200)
    private String userAgent;
}
