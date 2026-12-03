package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Bir HTTP uptime kontrolünün sonucu (geçmiş). */
@Entity
@Table(name = "http_checks", indexes = {
    // (monitor_id) tek kolon dizini KALDIRILDI (2026-11-06, indeks bakımı): (monitor_id, checked_at) bileşik dizini
    // (idx_hc_monitor_checked — SchedulerService.applySchemaPatches) aynı öncü kolonu taşır; eski kurulumlarda RedundantIndexCleanup düşürür.
    @Index(name = "idx_hc_checked_at", columnList = "checked_at")
})
@Data
@NoArgsConstructor
public class HttpCheck {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "monitor_id", nullable = false)
    private Long monitorId;

    /** Sağlıklı mı: durum kodu expectedStatus pattern'ine uyuyor + hata yok. */
    @Column(nullable = false)
    private Boolean ok = false;

    @Column(name = "http_status")
    private Integer httpStatus;

    @Column(name = "response_ms")
    private Long responseMs;

    private String error;

    /** Başarısız kontrolün yapısal tanısı (JSON, {@code HttpFailureDiagnostics}; 2026-09-22): evre, tür, kaynak→hedef IP:port,
     *  çözümlenen IP'ler, vekil, zaman aşımı/bekleme, yönlendirmeler, istisna zinciri. Başarılı satırda null. */
    @Column(name = "error_detail", columnDefinition = "TEXT")
    private String errorDetail;

    @Column(name = "checked_at")
    private String checkedAt;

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

    /** {@code error} sütununun boyu (VARCHAR(255), ddl-auto varsayılanı). */
    public static final int ERROR_MAX = 255;

    /**
     * DATA-14 (2026-10-22): hata metni sütuna SIĞDIRILIR. JSON doğrulama iletisi (önek + 300 karakterlik yol + iki
     * kırpılmış değer) 255'i aşabiliyordu; PostgreSQL INSERT'i reddediyor, çağıranın try/catch'i satırı sessizce
     * düşürüyordu — başarısız kontrol geçmişte ve özetlerde YOK, erişilebilirlik olduğundan iyi görünüyordu.
     */
    public void setError(String error) {
        this.error = clip(error, ERROR_MAX);
    }

    /** {@code max} karaktere sığdırır ("…" ile biter; vekil çift ortadan bölünmez). */
    public static String clip(String s, int max) {
        if (s == null || s.length() <= max) return s;
        int end = max - 1;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + "…";
    }
}
