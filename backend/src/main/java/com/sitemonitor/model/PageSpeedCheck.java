package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Tek bir Sayfa Hızı ölçümünün ÖZETİ — her kontrolde bir satır. Grafik, uptime rollup'ı ve haftalık rapor
 * bu tablodan okur.
 *
 * <p>Ağır kaynak kırılımı burada DEĞİL, {@link PageSpeedResource} tablosundadır ve bilinçli olarak yalnız
 * son ölçüm + eşik ihlali anları için tutulur (100 sayfa x 500 kaynak x yarım saatte bir = günde milyonlarca
 * satır; tek pod'da o tablo her şeyi yavaşlatırdı).
 */
@Entity
@Table(name = "pagespeed_checks",
       indexes = @Index(name = "idx_ps_monitor_checked", columnList = "monitor_id,checked_at"))
@Data
@NoArgsConstructor
public class PageSpeedCheck {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "monitor_id", nullable = false)
    private Long monitorId;

    /** ISO-UTC (diğer kontrol tablolarıyla aynı sözleşme; UI yerel saate çevirir). */
    @Column(name = "checked_at", nullable = false, length = 30)
    private String checkedAt;

    /** Ana sayfa alınabildi mi. false = kesinti (DOWN); eşik aşımı bunu FALSE YAPMAZ. */
    @Column(nullable = false)
    private Boolean ok = true;

    @Column(name = "status_code")
    private Integer statusCode;

    /** İlk bayta kadar (ms) — sunucunun düşünme süresi. */
    @Column(name = "ttfb_ms")
    private Integer ttfbMs;

    /** Yalnız HTML gövdesinin tamamlanması (ms). */
    @Column(name = "html_ms")
    private Integer htmlMs;

    /** Toplam yükleme süresi (ms) — HTML + tüm alt kaynaklar. Uptime rollup'ı BU kolonu okur
     *  ({@code response_ms} adı diğer kontrol tablolarıyla ortak sözleşmedir, değiştirmeyin). */
    @Column(name = "response_ms")
    private Integer responseMs;

    /** Transfer edilen toplam bayt (HTML + alt kaynaklar). */
    @Column(name = "total_bytes")
    private Long totalBytes;

    /** Toplam istek sayısı (ana sayfa dahil). */
    @Column(name = "request_count")
    private Integer requestCount;

    /** Alınamayan alt kaynak sayısı — ölçümün ne kadar eksik olduğunu gösterir. */
    @Column(name = "failed_count")
    private Integer failedCount;

    /** Kaynak SAYISI tavanına takıldı mı (ölçüm kısmi: "en az bu kadar"). */
    @Column(nullable = false)
    private Boolean capped = false;

    /**
     * En az bir kaynağın okuması BAYT tavanında kesildi mi — {@code capped}'ten farklıdır:
     * o "kaç kaynak", bu "kaç bayt". True ise {@code totalBytes} gerçek toplam değil ALT SINIRDIR
     * ve arayüz rakamı "≥" ile gösterir; aksi halde kullanıcı eşiğini eksik bir toplama göre kurar.
     */
    // nullable BİLİNÇLİ: bu kolon tablo oluşturulduktan SONRA eklendi. Dolu bir tabloya
    // "NOT NULL" kolon eklemek Postgres'te reddedilir; Hibernate hatayı yutar ve kolon HİÇ
    // oluşmaz (2026-08-23: tüm sayfa hızı sorguları düştü). Yazarken hep değer veriliyor,
    // okurken null "false" sayılıyor.
    @Column(name = "bytes_truncated")
    private Boolean bytesTruncated = false;

    /**
     * Ölçüm DUVAR SAATİ tavanında ({@code site.monitor.pagespeed.max-check-seconds}) kesildi mi (2026-11-14, madde 4): süre
     * dolunca indirilmemiş alt kaynaklar atlanır, toplam bayt / tür kırılımı ALT SINIRDIR ve arayüz "≥" ile kısmi rozeti
     * gösterir. Null = bu sütundan önce yazılmış satır (bilinmiyor; eski satırlarda yalnız {@code capped} / {@code bytesTruncated}
     * vardı). Yalnız sayfa alınabilen ölçümde yazılır.
     */
    @Column(name = "time_truncated")
    private Boolean timeTruncated;

    // ── Tür kırılımı (2026-11-14, madde 9): bu ölçümün kaynaklarından hesaplanır, ÖLÇÜMLE BİRLİKTE saklanır (kırılım tablosu
    // yalnız son ölçüm + ihlal anını tuttuğu için zaman içindeki dağılım ancak burada görülebilir). Bayt = ölçülen (telden,
    // sıkıştırılmış); adet = sayfanın istediği kaynak sayısı (istek sayısıyla aynı kural — ölçülemeyen de sayılır). Null =
    // bilinmiyor (eski satır ya da sayfa alınamadı), ASLA 0 sayılmaz. html = ana belge; img favicon'u, other iframe ve
    // diğerlerini içerir; birinci + üçüncü taraf baytı toplamı = totalBytes.
    @Column(name = "html_bytes")  private Long htmlBytes;
    @Column(name = "js_bytes")    private Long jsBytes;
    @Column(name = "js_count")    private Integer jsCount;
    @Column(name = "css_bytes")   private Long cssBytes;
    @Column(name = "css_count")   private Integer cssCount;
    @Column(name = "img_bytes")   private Long imgBytes;
    @Column(name = "img_count")   private Integer imgCount;
    @Column(name = "font_bytes")  private Long fontBytes;
    @Column(name = "font_count")  private Integer fontCount;
    @Column(name = "other_bytes") private Long otherBytes;
    @Column(name = "other_count") private Integer otherCount;
    @Column(name = "first_party_bytes") private Long firstPartyBytes;
    @Column(name = "third_party_bytes") private Long thirdPartyBytes;

    /** Aşılan eşikler, virgülle: {@code LOAD,TTFB,SIZE,REQUESTS,MINSIZE,JS,IMG,FONT,THIRD,GROWSIZE,GROWREQ,SIZEBAND} (en uzun
     *  hâli 75 karakter; kolon 2026-11-15'te 120'ye genişletildi). Boş/null = ihlal yok.
     *  Serbest metin değil sabit anahtar listesidir — UI ve e-posta bunu çevirir. */
    @Column(name = "breached_metrics", length = 120)
    private String breachedMetrics;

    /**
     * Kararı VERİLEMEYEN tanımlı eşikler, virgülle (2026-11-14, inceleme B1): kısmi ölçümde (süre / bayt / kaynak tavanı)
     * eşiğin altında kalan bayt değeri ya da ölçülemeyen TTFB. Bu ölçüm o eşikler için "uygun" SAYILMAZ: bütçe uyumuna
     * girmez, Grafana bütçe değeri yazmaz, arayüz "bilinmiyor" der. Null / boş = hepsi karara bağlandı (eski satır da).
     */
    @Column(name = "undecided_metrics", length = 120)
    private String undecidedMetrics;

    /**
     * Ölçüm GENİŞLETİLMİŞ kipte mi yapıldı (2026-11-15, Sayfa Hızı 2c madde 10): stil dosyalarının başvurduğu kaynaklar da
     * sayıldı, sayılan nesneler Brotli ile istendi. Yalnız true yazılır; null = klasik kip (eski satır da). Kipler ARASINDA
     * toplam karşılaştırılmaz: büyüme referansı yalnız aynı kipteki ölçümlerden, geçmiş / grafik kip değişimini işaretler.
     */
    @Column(name = "extended")
    private Boolean extended;

    /** Elle "Şimdi kontrol et" ölçümü (2026-11-15) — yalnız true yazılır; null = zamanlanmış ya da teyit. Büyüme referansına girmez. */
    @Column(name = "manual")
    private Boolean manual;

    /** Teyit / kurtarma yeniden ölçümü (2026-11-15) — yalnız true yazılır. Büyüme referansına girmez (zamanlanmış değil). */
    @Column(name = "recheck")
    private Boolean recheck;

    /** R1 (2026-12-03): kontrol anında hedef planlı bakımdaydı — yalnız TRUE yazılır (null = bakımda değil / eski satır).
     *  Ayar {@code site.monitor.availability.exclude-maintenance} açıkken erişilebilirliğe sayılmaz ({@code AvailabilityRows}). */
    @Column(name = "in_maintenance")
    private Boolean inMaintenance;

    /**
     * HTML gövdesinin GERÇEK istekte inme süresi (ms; başlıklar → gövde sonu — SSRF kapısı / DNS dahil değil, inceleme B6d).
     * Faz kırılımının "indirme" fazı bunu okur. Null = bilinmiyor (eski satır ya da sayfa alınamadı).
     */
    @Column(name = "download_ms")
    private Integer downloadMs;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    /** TTFB faz kırılımı (ms). Ölçülemeyen faz {@code null} kalır — sıfır yazmak, olmayan bir
     *  hızı iddia etmek olurdu. {@code serverMs} EŞİĞİN baktığı değerdir. */
    @Column(name = "dns_ms")     private Integer dnsMs;
    @Column(name = "connect_ms") private Integer connectMs;
    @Column(name = "tls_ms")     private Integer tlsMs;
    @Column(name = "server_ms")  private Integer serverMs;

    /** Ölçüm dışı bırakılan {@code loading="lazy"} kaynak sayısı — tarayıcı da onları istemez. */
    @Column(name = "skipped_lazy")
    private Integer skippedLazy;

    /**
     * İhlal DELİLİ: hangi eşik neydi, ölçülen neydi (ör. {@code "TTFB:1000>2955"}).
     *
     * <p>Neden kaydediliyor: eşik izlemenin ANLIK ayarıdır; kullanıcı sonradan eşiği değiştirince
     * geçmiş satırın yanına bugünkü eşiği yazmak DELİLİ BOZAR — "neden alarm verdi" sorusu yanlış
     * sayıyla cevaplanır. Ölçüm anındaki değer burada donar.
     */
    @Column(name = "breach_detail", columnDefinition = "TEXT")
    private String breachDetail;

    // ── Hata teşhisi (2026-10-05): YALNIZ sayfanın alınamadığı (DOWN) ya da yapılandırma hatalı (CONFIG_ERROR) satırda
    // dolu, NULL'lanabilir. İkisi eskiden aynı görünüyordu ({@code ok=false}); kod artık ayırır. ok ve alarm DEĞİŞMEDİ;
    // eşik aşımı (SLOW) bir kesinti olmadığı için neden yazılmaz.

    /** Neden kodu ({@code CheckFailureReason}). */
    @Column(name = "failure_reason", length = 48)
    private String failureReason;

    /** Kompakt JSON ayrıntı (evre, hedef, HTTP durumu, yol, zaman aşımı …), ≤ 4000 karakter. */
    @Column(name = "failure_detail", columnDefinition = "TEXT")
    private String failureDetail;
}
