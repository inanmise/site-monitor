package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Nabız izlemesinin tek olayı (ekle-yalnız seri, 2026-11-26): gelen sinyal (SUCCESS / FAIL / START) ya da süpürmenin
 * kaydettiği sonuç (MISSED = beklenen sinyal gelmedi, OVERRUN = çalışma azami süreyi aştı).
 *
 * <p>{@code ok} = "zamanında başarı": zamanında SUCCESS true; geç SUCCESS / FAIL / MISSED / OVERRUN false; START null (bir
 * sonuç değildir). Ayrıca null (inceleme 2026-12-03): duraklatılmış izlemeye gelen sinyal (yalnız geçmiş) ve sonradan geç
 * bir sonuçla cevaplanan dönemin MISSED satırı (dönem geç sonuçla BİR kez sayılır). Sayılan sonuç kuralı tek yerde:
 * {@link #COUNTED_SQL} / {@link #COUNTED_JPQL} (kart oranı, trend, haftalık özet).
 *
 * <p>{@code dedupe_key} (nullable TEKİL): {@code miss:<izleme>:<vadeMs>}, {@code over:<izleme>:<startMs>},
 * {@code run:<izleme>:<SİNYAL>:<runId>#<dönem>} — {@code <dönem>} = sinyalden önceki canlı durum (sonuç: son sonuç anı,
 * START: son başlangıç anı, yoksa 0; duraklatılmış izlemede {@code p<alınma anı>}): aynı run_id SONRAKİ çalışmada yeni bir
 * satırdır, aynı çalışmanın yarışan iki kopyası aynı anahtarı üretir. Yarım periyot içindeki tekrar gönderim ayrıca satır
 * yazılmadan "tekrar" sayılır ({@code HeartbeatIngestService}). Tekillik ihlali "zaten kayıtlı" demektir (iki pod / yeniden
 * deneme aynı olayı iki kez yazmaz). İleti maskelidir ({@code HeartbeatMessage}); işin ham metni ve anahtar asla saklanmaz.
 */
@Entity
@Table(name = "heartbeat_events",
       uniqueConstraints = @UniqueConstraint(name = "ux_hbe_dedupe", columnNames = "dedupe_key"),
       indexes = @Index(name = "idx_hbe_mon_recv", columnList = "monitor_id,received_at"))
@Data
@NoArgsConstructor
public class HeartbeatEvent {

    public static final String SIGNAL_SUCCESS = "SUCCESS", SIGNAL_FAIL = "FAIL", SIGNAL_START = "START",
            SIGNAL_MISSED = "MISSED", SIGNAL_OVERRUN = "OVERRUN";

    /**
     * SAYILAN sonuç satırı (yerel SQL, takma adsız): SUCCESS / FAIL / MISSED ve {@code ok} dolu. START sonuç değildir, OVERRUN
     * bir çalışmanın ara hâlidir (çalışma ayrıca sonuçlanır), {@code ok} null satır sayılmaz (duraklatılmış izlemenin sinyali,
     * geç sonuçla cevaplanmış MISSED). Kart oranı / trend ({@code AvailabilityRows}) ve haftalık özet
     * ({@code HeartbeatEventRepository.weeklyStatsByMonitor} — {@link #COUNTED_JPQL}) aynı kuralı okur.
     */
    public static final String COUNTED_SQL = "signal IN ('SUCCESS', 'FAIL', 'MISSED') AND ok IS NOT NULL";
    /** {@link #COUNTED_SQL}'in JPQL karşılığı (takma ad {@code e}). */
    public static final String COUNTED_JPQL = "e.signal IN ('SUCCESS', 'FAIL', 'MISSED') AND e.ok IS NOT NULL";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "monitor_id", nullable = false)
    private Long monitorId;

    /** UTC ISO saniye ({@code yyyy-MM-dd'T'HH:mm:ss}) — saklama / geçmiş kuralı bu kolondan okur. */
    @Column(name = "received_at", nullable = false, length = 30)
    private String receivedAt;

    /** Alınma anı (epoch ms, veritabanı saatine çapalı). */
    @Column(name = "received_ms", nullable = false)
    private Long receivedMs;

    /** {@link #SIGNAL_SUCCESS} | {@link #SIGNAL_FAIL} | {@link #SIGNAL_START} | {@link #SIGNAL_MISSED} | {@link #SIGNAL_OVERRUN}. */
    @Column(name = "signal", nullable = false, length = 10)
    private String signal;

    /** Zamanında başarı (true) / değil (false) / sonuç değil — START (null). */
    @Column
    private Boolean ok;

    /** Sinyal tolerans sonundan SONRA geldi (yalnız SUCCESS / FAIL). */
    @Column
    private Boolean late;

    /** Bu olayın yanıtladığı ya da kaçırdığı beklenen an (UTC ISO). */
    @Column(name = "expected_at", length = 30)
    private String expectedAt;

    /** Çalışma süresi (ms): eşleşen START'tan bu sinyale (SUCCESS / FAIL) ya da OVERRUN anına. */
    @Column(name = "duration_ms")
    private Long durationMs;

    @Column(name = "run_id", length = 64)
    private String runId;

    @Column(name = "exit_code")
    private Integer exitCode;

    /** Maskeli ileti (≤ 500). */
    @Column(length = 500)
    private String message;

    @Column(name = "source_ip", length = 50)
    private String sourceIp;

    /** Denetim karakterlerinden arındırılmış User-Agent (≤ 200). */
    @Column(name = "user_agent", length = 200)
    private String userAgent;

    @Column(name = "dedupe_key", length = 120)
    private String dedupeKey;

    /**
     * Sinyalin sistemce yeniden yorumlanma gerekçesi (2026-12-25, nullable): {@link #REASON_SHORT_RUN} = başarı sinyali
     * izlemenin en kısa çalışma süresinden kısa sürdüğü için FAIL kaydedildi. Eski satırlar null.
     */
    @Column(name = "reason", length = 32)
    private String reason;

    /** "Çok kısa bitti" gerekçesi — KALICI (ön yüz {@code hbm.reason.SHORT_RUN}). */
    public static final String REASON_SHORT_RUN = "SHORT_RUN";
}
