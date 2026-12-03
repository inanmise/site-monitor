package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Bir ping kontrolünün sonucu (geçmiş). */
@Entity
@Table(name = "ping_checks", indexes = {
    // (monitor_id) tek kolon dizini KALDIRILDI (2026-11-06, indeks bakımı): (monitor_id, checked_at) bileşik dizini
    // (idx_pingc_monitor_checked — SchedulerService.applySchemaPatches) aynı öncü kolonu taşır; eski kurulumlarda RedundantIndexCleanup düşürür.
    @Index(name = "idx_pingc_checked_at", columnList = "checked_at")
})
@Data
@NoArgsConstructor
public class PingCheck {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "monitor_id", nullable = false)
    private Long monitorId;

    /** Host yanıt verdi mi (packet_loss < 100). */
    @Column(nullable = false)
    private Boolean up = false;

    /** Ortalama gidiş-dönüş süresi (ms). */
    @Column(name = "rtt_ms")
    private Long rttMs;

    /** Paket kaybı yüzdesi (0–100). */
    @Column(name = "packet_loss")
    private Integer packetLoss;

    private String error;

    @Column(name = "checked_at")
    private String checkedAt;

    // ── Hata teşhisi (2026-10-05): YALNIZ başarısız kontrolde dolu, NULL'lanabilir; eski satırlar NULL kalır (arayüz
    // "ayrıntı kaydedilmemiş" der). up/rtt/kayıp ve alarm kararı DEĞİŞMEDİ — sınıflandırma salt üst veridir.

    /** Neden kodu ({@code CheckFailureReason}); ICMP'nin bu pod'da kullanılamadığı satır {@code ICMP_UNAVAILABLE}. */
    @Column(name = "failure_reason", length = 48)
    private String failureReason;

    /** Kompakt JSON ayrıntı (evre, paket kaybı, ping çıktısının ilk satırı …), ≤ 4000 karakter. */
    @Column(name = "failure_detail", columnDefinition = "TEXT")
    private String failureDetail;

    // ── Köken (H paketi 2026-11-26, rapor B2): yalnız TRUE yazılır, NULL = planlı tarama / dağıtık iş ya da eski satır.
    // İkisi de erişilebilirliğe (özet kovaları, kart SLA) GİRMEZ — AvailabilityRows.

    /** Elle "Şimdi kontrol et" satırı. */
    @Column(name = "manual")
    private Boolean manual;

    /** Teyit / kurtarma zincirinin yeniden kontrolü. */
    @Column(name = "recheck")
    private Boolean recheck;

    /** R1 (2026-12-03): kontrol anında hedef planlı bakımdaydı — yalnız TRUE yazılır (null = bakımda değil / eski satır).
     *  Ayar {@code site.monitor.availability.exclude-maintenance} açıkken erişilebilirliğe sayılmaz ({@code AvailabilityRows}). */
    @Column(name = "in_maintenance")
    private Boolean inMaintenance;
}
