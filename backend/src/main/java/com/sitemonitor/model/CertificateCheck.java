package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

@Entity
@Table(
    name = "certificate_checks",
    indexes = {
        // (domain) tek kolon dizini KALDIRILDI (2026-11-06, indeks bakımı): idx_cc_domain_ts (domain, checked_at) aynı öncü
        // kolonu taşır; eski kurulumlarda RedundantIndexCleanup düşürür.
        @Index(name = "idx_cc_checked_at",  columnList = "checkedAt"),
        @Index(name = "idx_cc_run_id",      columnList = "runId"),
        @Index(name = "idx_cc_domain_ts",   columnList = "domain,checkedAt")
    }
)
@Data
@NoArgsConstructor
public class CertificateCheck {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String domain;

    private String subject;
    private String issuer;
    private String issuerCn;
    private String notBefore;
    private String notAfter;
    private Integer daysRemaining;

    /** Kontrolün toplam süresi (TLS el sıkışma dahil), ms. Checker bunu her zaman ölçüyordu
     *  (elapsed_ms) ama saklanmıyordu → sertifika için yanıt süresi grafiği kurulamıyordu.
     *  Geriye dönük veri YOK: kolon eklendiği andan itibaren dolar. */
    private Integer responseMs;
    private Boolean warning;
    private String status;
    private String error;

    @Column(columnDefinition = "TEXT")
    private String san;

    // Security chain fields (previously missing from history)
    private String fingerprint;
    private String chainStatus;
    private String revocationStatus;
    /** İptal durumunun NEDENİ ({@code RevocationReason}) — null = eski kayıt (bkz. LatestCheck). */
    @Column(length = 40)
    private String revocationReason;
    /** Ulaşılamayan / desteklenmeyen OCSP-CRL denemeleri (kısa JSON). */
    @Column(columnDefinition = "TEXT")
    private String revocationDetail;
    /** TRUSTED / UNTRUSTED / UNKNOWN — zincir cacerts veya admin CA paketiyle güven köküne bağlanıyor mu. */
    private String trustStatus;
    private String deploymentStatus;
    private String intermediateExpiry;
    private Integer intermediateDaysRemaining;

    // Extended certificate metadata
    private String serialNumber;
    private String signatureAlgorithm;
    private String publicKeyAlgorithm;
    private Integer publicKeySize;

    @Column(columnDefinition = "TEXT")
    private String subjectDn;

    @Column(columnDefinition = "TEXT")
    private String issuerDn;

    @Column(columnDefinition = "TEXT")
    private String keyUsage;

    @Column(columnDefinition = "TEXT")
    private String extKeyUsage;

    private Boolean isCa;
    private String ocspUrl;
    private String crlUrl;

    /** Anlaşılan TLS sürümü / cipher suite — sağlık değerlendirmesinin kaynağı (bkz. LatestCheck). */
    @Column(length = 20)
    private String tlsVersion;

    @Column(length = 100)
    private String cipherSuite;

    /**
     * Kuantum sonrası hibrit anahtar değişimi (X25519MLKEM768) sondasının hükmü: SUPPORTED / NOT_SUPPORTED / UNKNOWN
     * ({@code service.crypto.PqKeyExchangeProbe}). Null = ölçülmedi (eski kayıt ya da hafif kontrol).
     */
    @Column(length = 16)
    private String pqKeyExchange;

    /**
     * Chrome 15 Mart 2027 kuralı ({@code service.crypto.ChromeP256CaRule}): zincirde ECDSA P-256 anahtarlı CA var mı —
     * AFFECTED / OK / PRIVATE (özel PKI, kural uygulanmaz) / UNKNOWN; null = ölçülmedi (eski kayıt). Etkilenen CA adları {@link #chromeP256CaSubjects}'te
     * (satır başına bir RFC 2253 adı).
     */
    @Column(length = 16)
    private String chromeP256Ca;

    @Column(columnDefinition = "TEXT")
    private String chromeP256CaSubjects;

    /** Etkilenen halka (2026-12-11): INTERMEDIATE / ROOT / BOTH; null = P-256 CA yok ya da ölçülmedi. */
    @Column(length = 16)
    private String chromeP256CaLink;

    /** PQ sondası: sunucu TLS 1.3 seçti mi (2026-12-11). Null = ölçülmedi / cevap okunamadı. */
    private Boolean tls13Supported;

    /** PQ sondası: sunucunun seçtiği (ya da HRR'de istediği) anahtar değişimi grubu — "X25519MLKEM768", "X25519",
     *  "P-256"…; TLS 1.2'de ServerHello grubu söylemez → null. */
    @Column(length = 32)
    private String pqKexGroup;

    /**
     * Büyük (hibrit) ClientHello uyumu (2026-12-12, kuantum geçişi paket F4): {@code ok} / {@code failed} / {@code unknown}
     * ({@code service.crypto.PqKeyExchangeProbe#probeWithCompat}). {@code failed} = hibrit ClientHello yolda düşürülüyor,
     * küçük klasik ClientHello cevap alıyor. Null = ölçülmedi (eski kayıt, bağlantı kurulamadı).
     */
    @Column(length = 16)
    private String pqHelloCompat;

    /**
     * PQ sondası STARTTLS ön konuşmasıyla mı koştu (paket F4): {@code SMTP} / {@code IMAP} / {@code POP3} / {@code LDAP};
     * {@code PROXY} = STARTTLS portu, vekil üzerinden ÖLÇÜLMEDİ (ön konuşma vekilden gönderilmez). Null = doğrudan TLS.
     */
    @Column(length = 8)
    private String pqStarttls;

    private String runId;
    private String checkedAt;
    private String createdAt;

    /** Error classification tag: DNS, NETWORK, SSL, CERT, UNKNOWN — null for non-error checks. */
    @Column(length = 32)
    private String errorClass;

    /** Kontrol anında domain bakım penceresindeyse true — dashboard uptime % hesabından hariç tutulur. */
    @Column
    private Boolean maintenance = false;

    // ── Hata teşhisi (2026-10-05): checker bu ikisini her bağlantı hatasında hesaplıyor ama geçmişe YAZILMIYORDU —
    // geçmiş satırı yalnız ham hata + sınıf kodunu gösteriyordu. YALNIZ hatalı kontrolde dolu, NULL'lanabilir.

    /** Kontrolün düştüğü aşama: {@code dns} | {@code tcp-connect} | {@code proxy-connect} | {@code tls-handshake} | {@code cert-ok}. */
    @Column(length = 32)
    private String errorStage;

    /** Kontrol anında çözümlenen IP'ler (virgülle). */
    @Column(columnDefinition = "TEXT")
    private String resolvedIps;
}
