package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

@Entity
@Table(
    name = "latest_checks",
    indexes = {
        @Index(name = "idx_lc_warning",    columnList = "warning"),
        @Index(name = "idx_lc_status",     columnList = "status"),
        @Index(name = "idx_lc_checked_at", columnList = "checkedAt")
    }
)
@Data
@NoArgsConstructor
public class LatestCheck {

    @Id
    private String domain;

    private String subject;
    private String issuer;
    private String issuerCn;
    private String notBefore;
    private String notAfter;
    private Integer daysRemaining;
    private Boolean warning;
    private String status;
    private String error;

    @Column(columnDefinition = "TEXT")
    private String san;

    private String fingerprint;
    private String chainStatus;
    private String deploymentStatus;
    private String intermediateExpiry;
    private Integer intermediateDaysRemaining;
    private String revocationStatus;
    /** İptal durumunun NEDENİ ({@code RevocationReason}: OCSP, CRL, NO_ENDPOINTS, UNREACHABLE…) — null = eski kayıt. */
    @Column(length = 40)
    private String revocationReason;
    /** Ulaşılamayan / desteklenmeyen OCSP-CRL denemeleri (kısa JSON) — yalnız UNREACHABLE / UNSUPPORTED_SCHEME'de dolu. */
    @Column(columnDefinition = "TEXT")
    private String revocationDetail;
    /** TRUSTED / UNTRUSTED / UNKNOWN — zincir cacerts veya admin CA paketiyle güven köküne bağlanıyor mu. */
    private String trustStatus;

    @Column(columnDefinition = "TEXT")
    private String chainDetails;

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

    /** Check transport metadata — path ("proxy"/"direct") and TLS mode the
     *  final attempt used. Null on rows written before v18.53. */
    private String via;
    private String tlsModeUsed;

    /** Anlaşılan TLS sürümü ve cipher suite — checker bunları zaten üretiyordu ama HİÇBİR yerde
     *  saklanmıyordu, dolayısıyla süpürme verisinden protokol/şifreleme sağlığı okunamıyordu.
     *  Eski satırlarda null kalır; bir sonraki saatlik süpürme doldurur (backfill gerekmez). */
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

    /**
     * Derin PQ ölçümü (2026-12-24, kuantum geçişi paket K-A): grup matrisi JSON'u ({@code service.crypto.PqGroupMatrix}:
     * hangi hibrit / saf ML-KEM grupları, eski Kyber taslağı, HelloRetryRequest). Null = ölçülmedi. Hafif kontrolün
     * tüm-varlık kaydı bu sütunları YAZMAZ (insertable / updatable false): yalnız {@code LatestCheckRepository#writePqDeep}.
     */
    @Column(length = 500, insertable = false, updatable = false)
    private String pqGroups;

    /** Derin ölçüm: IP başına düğüm sonuçları JSON'u ({@code service.crypto.PqDeepFacts.Nodes}); null = ölçülmedi. */
    @Column(columnDefinition = "TEXT", insertable = false, updatable = false)
    private String pqNodes;

    /** Derin ölçümün GERÇEK UTC zamanı (yalnız ölçüm sonucuyla yazılır); null = hiç ölçülmedi. */
    @Column(length = 30, insertable = false, updatable = false)
    private String pqDeepAt;

    /**
     * Günlük derin ölçüm işinin sahiplenme damgası (UTC). {@link #pqDeepAt}'ten AYRI tutulur: sahiplenme eski ölçümü taze
     * göstermez, başarısız bir ölçüm tazeliği yenilemez. Yalnız {@code LatestCheckRepository#claimPqDeep} yazar.
     */
    @Column(length = 30, insertable = false, updatable = false)
    private String pqDeepClaimAt;

    /** Uygulama katmanı sağlık kontrolleri — modal açılışında DEĞİL, kullanıcı isteğiyle koşar
     *  (K3/K4). Durum kısa bir etiket ("CLEAN"/"MIXED"/"ENABLED"/"MISSING"/"UNKNOWN"), yanında
     *  ne zaman bakıldığı; kanıt detayı gerekmiyor — satır tıklanınca canlı bakılabilir. */
    @Column(length = 20)
    private String mixedContentStatus;
    private String mixedContentAt;

    /** UNKNOWN'un gerekçesi — hstsNote ile aynı sözleşme. Bu alan EKSİKTİ: karışık içerik
     *  kontrolü koşup sonuç belirlenemediğinde ("ana sayfa HTTP 404" gibi) arayüz hem sebebi
     *  gösteremiyor hem de satırı "Kontrol edilmedi" diye etiketliyordu — kullanıcı "Şimdi
     *  kontrol et"e basıyor, kontrol GERÇEKTEN koşuyor, ekran değişmiyordu.
     *  Nullable: dolu tabloya NOT NULL kolon eklemek sessizce düşer. */
    private String mixedContentNote;

    @Column(length = 20)
    private String hstsStatus;
    private String hstsAt;

    /** UNKNOWN'un gerekçesi (bağlantı hatası + vekil kararı); ENABLED/MISSING'de null.
     *  Nullable: dolu tabloya NOT NULL kolon eklemek sessizce düşer ve her sorgu 500 verirdi. */
    private String hstsNote;

    /** HSTS politikasının AYRINTISI (2026-10-08, kullanıcı: "HSTS çok bilinen bir konu değil; ne işe yarıyor, neden yok,
     *  preload / includeSubDomains eklenmeli mi?"): ham başlık + max-age + includeSubDomains + preload + HTTP→HTTPS
     *  yönlendirmesi, kısa JSON. Yalnız "Şimdi kontrol et" (CertificateAppLayerProbe) yazar; null = hiç bakılmadı / eski kayıt. */
    @Column(columnDefinition = "TEXT")
    private String hstsPolicy;

    /**
     * OTOMATİK parmak izi pini (TOFU — ilk görüşte güven). Kullanıcıdan hiçbir aksiyon istenmez:
     * sertifika ilk görüldüğünde sabitlenir, her kontrolde sunulanla karşılaştırılır ve DEĞİŞTİĞİ
     * anda yenisi sabitlenip değişim tarihiyle birlikte kaydedilir.
     *
     * <p>Envanterdeki {@code expectedFingerprint} ile KARIŞTIRILMAMALI: orası kullanıcının elle
     * girdiği alandır ve ona sessizce yazmak, kullanıcının yazmadığı bir değeri kendi girmiş gibi
     * görmesine yol açardı.
     */
    @Column(length = 200)
    private String pinnedFingerprint;
    private String pinnedAt;

    /** Değişimden ÖNCEKİ parmak izi ve değişimin görüldüğü an — "ne zaman, neyden neye" sorusu. */
    @Column(length = 200)
    private String previousFingerprint;
    private String fingerprintChangedAt;

    /**
     * Kullanıcının "planlı yenilemeydi" onayı (2026-09-11, kullanıcı bildirimi: uyarı 7 gün sarı
     * kalıyor ve onaylayacak yer yoktu). Onay SABİTLENEN parmak izine bağlıdır: pin yeniden
     * değişirse eski onay o değişimi kapsamaz, satır yeniden uyarır. Nullable kolonlar
     * (dolu tabloya NOT NULL eklenmez — ddl-auto sessizce düşer).
     */
    private String fingerprintAckAt;
    @Column(length = 100)
    private String fingerprintAckBy;
    @Column(length = 200)
    private String fingerprintAckFingerprint;

    /**
     * SON BAŞARILI okumanın bitişi, parmak izi ve anı (2026-12-03, S1 madde 1 "son bilinen bitiş"). Hatalı kontrol
     * ({@code status=error}) {@code not_after}'ı null yazar — uç günlerce ulaşılamıyorken sertifikanın ne zaman bittiği
     * kayboluyordu. Bu üç kolon YALNIZ başarılı okumada yazılır; hatada dokunulmaz ({@code CertificateService.saveResult}).
     * Elle yüklenen sertifika yazmaz. Nullable: eski satırlar bir kerelik arka plan işiyle ({@code CertLastKnownBackfill})
     * ya da ilk başarılı kontrolle dolar. Yalnız gösterim (ve isteğe bağlı ayarla alarm seviyesi) — karar vermez.
     */
    private String lastOkNotAfter;
    @Column(length = 200)
    private String lastOkFingerprint;
    private String lastOkCheckedAt;

    private String checkedAt;
    private String updatedAt;
}
