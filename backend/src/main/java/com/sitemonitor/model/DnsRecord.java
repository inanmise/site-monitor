package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "dns_records", indexes = {
    // (monitor_id) tek kolon dizini KALDIRILDI (2026-11-06, indeks bakımı): (monitor_id, checked_at) bileşik dizini
    // (idx_dnsr_monitor_checked — SchedulerService.applySchemaPatches) aynı öncü kolonu taşır; eski kurulumlarda RedundantIndexCleanup düşürür.
    @Index(name = "idx_dnsr_checked_at", columnList = "checked_at")
})
@Data
@NoArgsConstructor
public class DnsRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "monitor_id", nullable = false)
    private Long monitorId;

    @Column(name = "record_type")
    private String recordType;

    @Column(columnDefinition = "TEXT")
    private String value;

    @Column(nullable = false)
    private Boolean changed = false;

    /**
     * True when the new value differs from the previous one only because of
     * DNS round-robin / GeoDNS rotation — i.e. the two sets of records still
     * intersect but the order or subset changed. Distinct from {@code changed},
     * which is reserved for actual end-to-end value changes (no intersection).
     *
     * Stored nullable so Hibernate ddl-auto=update can add the column to an
     * existing table without conflict. Pre-existing rows stay null; the
     * controller-side serializer normalizes null → false.
     */
    @Column
    private Boolean rotated;

    @Column(name = "previous_value", columnDefinition = "TEXT")
    private String previousValue;

    @Column(name = "checked_at")
    private String checkedAt;

    /** TTL of the record in seconds (smallest among returned RRs). */
    @Column
    private Long ttl;

    /** Wall-clock time spent on the DNS lookup, in milliseconds. */
    @Column(name = "response_ms")
    private Long responseMs;

    /** JSON array of authoritative NS hostnames; populated on manual /check or /details. */
    @Column(name = "authoritative_servers", columnDefinition = "TEXT")
    private String authoritativeServers;

    /** JSON object with SOA fields (primary_ns, admin_email, serial, refresh, retry, expire, minimum_ttl). */
    @Column(name = "soa_info", columnDefinition = "TEXT")
    private String soaInfo;

    /**
     * ELLE kontrol kaydı mı ("Şimdi kontrol et", 2026-09-29) — NULL/false = zamanlanmış. Geçmişte ikisi de görünür;
     * zamanlanmış değişiklik tespitinin TABANI yalnız zamanlanmış kayıtlardan okunur
     * ({@code DnsRecordRepository.findLatestScheduledSuccessful}) — elle kontrol DNS_CHANGED algısını tüketmez.
     */
    @Column(name = "manual")
    private Boolean manual;

    /** R1 (2026-12-03): kontrol anında hedef planlı bakımdaydı — yalnız TRUE yazılır (null = bakımda değil / eski satır).
     *  Ayar {@code site.monitor.availability.exclude-maintenance} açıkken erişilebilirliğe sayılmaz ({@code AvailabilityRows}). */
    @Column(name = "in_maintenance")
    private Boolean inMaintenance;

    // ── Hata teşhisi (2026-10-05): başarısız sorgu eskiden yalnız {@code value=''} olarak yazılıyor, çözümleyicinin
    // NXDOMAIN / SERVFAIL / yanıt yok / zaman aşımı bilgisi ATILIYORDU. Üçü de NULL'lanabilir ve YALNIZ başarısız
    // sorguda dolu; başarı ölçütü ({@code value <> ''}), değişiklik tespiti tabanı
    // ({@code DnsRecordRepository.findLatestScheduledSuccessful}) ve alarm kararı DEĞİŞMEDİ.

    /** Çözümleyicinin hata metni (ör. {@code NXDOMAIN}, {@code no answer}, istisna iletisi). */
    @Column(name = "error", columnDefinition = "TEXT")
    private String error;

    /** Neden kodu ({@code CheckFailureReason}). */
    @Column(name = "failure_reason", length = 48)
    private String failureReason;

    /** Kompakt JSON ayrıntı (evre, rcode, kayıt türü, sorgu süresi / zaman aşımı …), ≤ 4000 karakter. */
    @Column(name = "failure_detail", columnDefinition = "TEXT")
    private String failureDetail;

    /**
     * DNS_CHANGED kararının KALICI durumu (2026-10-21, çok pod R1-B) — {@code service.monitoring.ChangeStates}: yalnız
     * zamanlanmış turun değişmiş ({@code changed=true}) satırında dolu (PENDING → ALARMED / TRANSIENT / SUPPRESSED /
     * EXPIRED, koşullu UPDATE). NULL = eski satır / değişiklik yok. API'ye çıkmaz.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "change_state", length = 16)
    private String changeState;

    /**
     * Kaydın SORGULADIĞI alan adı (2026-11-19). İzlemenin alan adı düzenlenince (bağımsız DNS güncellemesi / geri yükleme,
     * envanter yeniden adlandırmasında taşınan türev satır) sonraki zamanlanmış tur değişiklik tabanı olarak ESKİ alan adının
     * kaydını okuyor ve yeni adın farklı değerlerini sahte DNS_CHANGED olarak alarmlıyordu. Taban başka bir alan adının
     * (ya da başka bir kayıt tipinin) kaydıysa karşılaştırma yapılmaz ({@code SchedulerService.persistDnsRecord}) — Alan Adı
     * izlemesinin {@code domain_checks.checked_domain} kuralıyla aynı. NULL = eski satır (bugünkü kural). API'ye çıkmaz.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "checked_domain")
    private String checkedDomain;

    /**
     * Satır CDN kuralıyla rotasyon sayıldıysa sağlayıcı adı (ör. "Cloudflare"); değilse null (2026-11-18). CDN kuralı
     * yalnız AYRIK kümelerde karar verir — ortak değer taşıyan rotasyonu eski kural verdi, ona sağlayıcı adı yazılmaz.
     * Okuma anında hesaplanır, SAKLANMAZ (alan erişimli varlık — getter eşlenmez); API'ye {@code rotation_cdn} olarak çıkar.
     */
    public String getRotationCdn() {
        if (!Boolean.TRUE.equals(rotated) || previousValue == null || value == null) return null;
        // Kümeler DnsCheckerService.detectChange ile aynı kurulur (ham satırlar, boş satır yok sayılır)
        java.util.Set<String> prev = new java.util.HashSet<>(java.util.Arrays.asList(previousValue.split("\n")));
        prev.remove("");
        for (String s : value.split("\n")) {
            if (!s.isEmpty() && prev.contains(s)) return null;   // ortak değer → eski "kesişen küme" kuralı
        }
        return com.sitemonitor.service.dns.CdnRanges.sameProviderOfLines(previousValue, value);
    }
}
