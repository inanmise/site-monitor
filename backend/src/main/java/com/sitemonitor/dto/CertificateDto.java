package com.sitemonitor.dto;

import com.sitemonitor.model.LatestCheck;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.List;

@Data
public class CertificateDto {

    private String domain;
    private String subject;
    private String issuer;

    @JsonProperty("issuer_cn")
    private String issuerCn;

    @JsonProperty("not_before")
    private String notBefore;

    @JsonProperty("not_after")
    private String notAfter;

    @JsonProperty("days_remaining")
    private Integer daysRemaining;

    private Boolean warning;
    private String status;
    private String error;

    @JsonProperty("alert_level")
    private String alertLevel;
    private List<String> san;

    @JsonProperty("checked_at")
    private String checkedAt;

    private String fingerprint;

    @JsonProperty("chain_status")
    private String chainStatus;

    @JsonProperty("deployment_status")
    private String deploymentStatus;

    @JsonProperty("intermediate_expiry")
    private String intermediateExpiry;

    @JsonProperty("intermediate_days_remaining")
    private Integer intermediateDaysRemaining;

    @JsonProperty("revocation_status")
    private String revocationStatus;

    @JsonProperty("trust_status")
    private String trustStatus;

    /**
     * Güvenlik kusuru bayrakları — {@code HOSTNAME_MISMATCH} / {@code UNTRUSTED_CA}.
     *
     * <p>Süreden BAĞIMSIZ: bir sertifika 1775 gün geçerli olup yine de bu host için kabul
     * edilemez olabilir (tarayıcının reddettiği durum). Rozet katmanı buna bakar; süre
     * merdiveni ve süre süzgeçleri DEĞİŞMEZ.
     */
    @JsonProperty("security_flags")
    private java.util.List<String> securityFlags;

    /** {@code security_flags} boş mu — arayuz "güvensiz mi" sorusunu tersine çevirmek zorunda kalmasın. */
    private Boolean secure;

    // Extended certificate metadata
    @JsonProperty("serial_number")
    private String serialNumber;

    @JsonProperty("signature_algorithm")
    private String signatureAlgorithm;

    @JsonProperty("public_key_algorithm")
    private String publicKeyAlgorithm;

    @JsonProperty("public_key_size")
    private Integer publicKeySize;

    @JsonProperty("subject_dn")
    private String subjectDn;

    @JsonProperty("issuer_dn")
    private String issuerDn;

    @JsonProperty("key_usage")
    private List<String> keyUsage;

    @JsonProperty("ext_key_usage")
    private List<String> extKeyUsage;

    @JsonProperty("is_ca")
    private Boolean isCa;

    @JsonProperty("ocsp_url")
    private String ocspUrl;

    @JsonProperty("crl_url")
    private String crlUrl;

    /** Check transport path the final attempt used: "proxy" | "direct" (null on pre-v18.53 rows) */
    private String via;

    @JsonProperty("tls_mode_used")
    private String tlsModeUsed;

    /**
     * Kontrolün el sıkışmasındaki TLS sürümü ve şifre takımı (2026-09-28, sertifika penceresi → Sertifika Detayları).
     * Veritabanında vardı ({@code certificate_checks.tls_version/cipher_suite}), yanıta hiç girmiyordu.
     *
     * <p><b>YALNIZ /history yolunda dolar</b> ({@link #applyTls} — {@code CertificateService.toDtoFromCheck}); {@link #from}
     * doldurmaz. Pano / Tüm Sertifikalar / Uyarılar listeleri bu alanları kullanmıyor; {@code NON_NULL} sayesinde o
     * yanıtlara tek bayt eklenmez (1000 satırlık listede aksi hâlde ~60 KB).
     */
    @JsonProperty("tls_version")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String tlsVersion;

    @JsonProperty("cipher_suite")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String cipherSuite;

    /**
     * Protokol / şifre hükmü — {@code check-preview}'ın {@code assessment} alanıyla AYNI anahtarlar ve değerler
     * ({@code protocol}, {@code protocol_latest}, {@code cipher}; {@code OK|WARN|FAIL|UNKNOWN}). Kural TEK yerde:
     * {@link com.sitemonitor.service.CertificateHealthRules} (Sağlık sekmesi ve Zayıf Algoritma Raporu ile aynı). Arayüz
     * zayıf protokol / şifre rozetini buradan okur, ikinci bir kural yazmaz. İki değer de boşsa null → yazılmaz.
     */
    @JsonProperty("tls_assessment")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.Map<String, Object> tlsAssessment;

    /**
     * Kuantum sonrası hibrit anahtar değişimi (X25519MLKEM768) sondasının hükmü: SUPPORTED / NOT_SUPPORTED / UNKNOWN.
     * Yalnız /history yolu ({@link #applyPqKeyExchange}); ölçülmediyse null → yazılmaz.
     */
    @JsonProperty("pq_key_exchange")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String pqKeyExchange;

    /** Chrome 15 Mart 2027 P-256 CA hükmü (AFFECTED / OK / PRIVATE / UNKNOWN) ve etkilenen CA adları — yalnız /history yolu. */
    @JsonProperty("chrome_p256_ca")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String chromeP256Ca;

    @JsonProperty("chrome_p256_ca_subjects")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.List<String> chromeP256CaSubjects;

    /** Chrome P-256 hükmünü ve CA adlarını (satır başına bir ad) yazar. Boş değer null kalır. */
    public CertificateDto applyChromeP256(String status, String subjectLines) {
        this.chromeP256Ca = status == null || status.isBlank() ? null : status.trim();
        java.util.List<String> subs = subjectLines == null ? java.util.List.of()
                : java.util.Arrays.stream(subjectLines.split("\n")).map(String::trim).filter(x -> !x.isEmpty()).toList();
        this.chromeP256CaSubjects = subs.isEmpty() ? null : subs;
        return this;
    }

    /** Etkilenen halka (INTERMEDIATE / ROOT / BOTH) — yalnız /history yolu. */
    @JsonProperty("chrome_p256_ca_link")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String chromeP256CaLink;

    /** PQ sondası: TLS 1.3 seçildi mi / seçilen anahtar değişimi grubu — yalnız /history yolu. */
    @JsonProperty("tls13_supported")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean tls13Supported;

    @JsonProperty("pq_kex_group")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String pqKexGroup;

    /**
     * Büyük (hibrit) ClientHello uyumu (2026-12-12, kuantum geçişi paket F4) — YALNIZ bilinen değer ({@code ok} /
     * {@code failed}); {@code unknown} / ölçülmedi yazılmaz.
     */
    @JsonProperty("pq_hello_compat")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String pqHelloCompat;

    /** PQ sondasının STARTTLS lehçesi (SMTP / IMAP / POP3 / LDAP) ya da {@code PROXY} (vekilden ölçülmedi); null = doğrudan TLS. */
    @JsonProperty("pq_starttls")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String pqStarttls;

    /**
     * Derin kuantum ölçümü (2026-12-25, paket K-A) — grup matrisi ({@code PqGroupMatrix}), HelloRetryRequest ve düğüm
     * (yük dengeleyici arkasındaki her adres) sonucu. YALNIZ sertifika penceresinin yolları ({@code /history} ilk satırı,
     * {@code /check-preview}) yazar; liste satırı şişmez (NON_NULL, orada hiç yazılmaz). Ham değerler {@link #pqDeepRaw}.
     */
    @JsonProperty("pq_groups")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.Map<String, Object> pqGroups;

    @JsonProperty("pq_hrr")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean pqHrr;

    @JsonProperty("pq_nodes")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.Map<String, Object> pqNodes;

    @JsonProperty("pq_deep_at")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String pqDeepAt;

    /** Ölçüm {@code PqDeepFacts.DEEP_MAX_AGE_DAYS} günden eski → hükme girmez (yalnız bilgi). */
    @JsonProperty("pq_deep_stale")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean pqDeepStale;

    /** Saklanan derin ölçüm (JSON'a yazılmaz; Kuantum Geçişi sayfasının grup / düğüm dağılımı okur). */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private PqDeepRaw pqDeepRaw;

    /** Hükme giren derin gerçekler (JSON'a yazılmaz; {@link #applyPqcDetail} kullanır). */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private com.sitemonitor.service.crypto.PqcReadiness.Deep pqDeepFacts = com.sitemonitor.service.crypto.PqcReadiness.Deep.NONE;

    /** {@code latest_checks.pq_groups / pq_nodes / pq_deep_at} ham değerleri. */
    public record PqDeepRaw(String groupsJson, String nodesJson, String measuredAt) {}

    /**
     * Derin ölçümü yanıt alanlarına yazar ve hükme girecek gerçekleri hesaplar ({@link #applyPqcDetail} öncesinde
     * çağrılır). Ölçüm yok → hiçbir alan yazılmaz. Bu nesneyi döner.
     */
    public CertificateDto applyPqDeep(String groupsJson, String nodesJson, String measuredAt) {
        java.time.Instant now = java.time.Instant.now();
        com.sitemonitor.service.crypto.PqGroupMatrix.Result g = com.sitemonitor.service.crypto.PqGroupMatrix.Result.parse(groupsJson);
        com.sitemonitor.service.crypto.PqDeepFacts.Nodes n = com.sitemonitor.service.crypto.PqDeepFacts.Nodes.parse(nodesJson);
        this.pqDeepRaw = groupsJson == null && nodesJson == null ? null : new PqDeepRaw(groupsJson, nodesJson, measuredAt);
        this.pqGroups = g == null ? null : g.asMap();
        this.pqHrr = g == null ? null : g.hrr();
        this.pqNodes = n == null ? null : n.asMap();
        this.pqDeepAt = (g == null && n == null) || measuredAt == null || measuredAt.isBlank() ? null : measuredAt.trim();
        this.pqDeepStale = this.pqDeepAt == null ? null
                : (com.sitemonitor.service.crypto.PqDeepFacts.fresh(measuredAt, now) ? null : Boolean.TRUE);
        this.pqDeepFacts = com.sitemonitor.service.crypto.PqDeepFacts.deep(groupsJson, nodesJson, measuredAt, now);
        return this;
    }

    /** Saklanan uyum değeri → yanıt değeri (yalnız ok / failed; diğerleri null). */
    public static String knownHelloCompat(String raw) {
        if (raw == null) return null;
        String v = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return com.sitemonitor.service.crypto.PqKeyExchangeProbe.COMPAT_OK.equals(v)
                || com.sitemonitor.service.crypto.PqKeyExchangeProbe.COMPAT_FAILED.equals(v) ? v : null;
    }

    /** Kuantum geçişi hazırlık seviyesi + nedenleri ({@code service.crypto.PqcReadiness}, okuma anında hesaplanır). */
    @JsonProperty("pqc_level")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String pqcLevel;

    @JsonProperty("pqc_reasons")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.List<String> pqcReasons;

    /**
     * Ham kuantum girdileri (2026-12-12, paket F2) — LİSTE DTO'sunda ({@code from(LatestCheck…)}) da
     * doldurulur ama JSON'a YAZILMAZ: Pano / Tüm Sertifikalar listesi şişmez, sunucu tarafı özetler (Kuantum Geçişi
     * sayfası, bildirimler, yönetici özeti, simülasyon) yine zincir / CA / TLS 1.3 / grup bilgisini okur. Paket D'de bu
     * alanlar yalnız /history yolunda doluydu; liste özetleri bu yüzden zinciri hep "bilinmiyor", CA listesini boş
     * görüyordu. Okuma için {@link #pqcChainValue()} vb. kullanılır (ayrıntı alanı doluysa o, yoksa bu kayıt).
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private PqcInputs pqcInputs;

    /** Liste satırının ham kuantum girdileri (JSON'a yazılmaz). */
    public record PqcInputs(String chain, java.util.List<String> caSubjects, String caLink, Boolean tls13, String kexGroup,
                            String tlsVersion, String cipherSuite) {
        /** TLS sürümü / şifre takımı olmadan (eski çağıranlar, testler). */
        public PqcInputs(String chain, java.util.List<String> caSubjects, String caLink, Boolean tls13, String kexGroup) {
            this(chain, caSubjects, caLink, tls13, kexGroup, null, null);
        }
    }

    /** Chrome P-256 zincir hükmü: ayrıntı alanı, yoksa liste girdisi (null = ölçülmedi). */
    public String pqcChainValue() {
        return chromeP256Ca != null ? chromeP256Ca : (pqcInputs == null ? null : pqcInputs.chain());
    }

    /** Etkilenen CA adları: ayrıntı alanı, yoksa liste girdisi (null = yok / ölçülmedi). */
    public java.util.List<String> pqcCaSubjectsValue() {
        return chromeP256CaSubjects != null ? chromeP256CaSubjects : (pqcInputs == null ? null : pqcInputs.caSubjects());
    }

    public String pqcCaLinkValue() {
        return chromeP256CaLink != null ? chromeP256CaLink : (pqcInputs == null ? null : pqcInputs.caLink());
    }

    public Boolean pqcTls13Value() {
        return tls13Supported != null ? tls13Supported : (pqcInputs == null ? null : pqcInputs.tls13());
    }

    public String pqcKexGroupValue() {
        return pqKexGroup != null ? pqKexGroup : (pqcInputs == null ? null : pqcInputs.kexGroup());
    }

    /** Anlaşılan TLS sürümü: ayrıntı alanı, yoksa liste girdisi (CBOM; 2026-12-23). */
    public String pqcTlsVersionValue() {
        return tlsVersion != null ? tlsVersion : (pqcInputs == null ? null : pqcInputs.tlsVersion());
    }

    /** Anlaşılan şifre takımı: ayrıntı alanı, yoksa liste girdisi (CBOM; 2026-12-23). */
    public String pqcCipherSuiteValue() {
        return cipherSuite != null ? cipherSuite : (pqcInputs == null ? null : pqcInputs.cipherSuite());
    }

    private static String blankToNullTrim(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** Kuantum ayrıntıları + hazırlık seviyesini yazar (yalnız /history yolu). */
    public CertificateDto applyPqcDetail(String link, Boolean tls13, String group, boolean manual) {
        this.chromeP256CaLink = link == null || link.isBlank() ? null : link.trim();
        this.tls13Supported = tls13;
        this.pqKexGroup = group == null || group.isBlank() ? null : group.trim();
        com.sitemonitor.service.crypto.PqcReadiness.Result r = com.sitemonitor.service.crypto.PqcReadiness.evaluate(
                chromeP256Ca, pqKeyExchange, tls13, getPublicKeyAlgorithm(), getPublicKeySize(), manual, pqHelloCompat,
                manual || pqDeepFacts == null ? com.sitemonitor.service.crypto.PqcReadiness.Deep.NONE : pqDeepFacts);
        this.pqcLevel = r.level();
        this.pqcReasons = r.reasons();
        return this;
    }

    /** PQ anahtar değişimi hükmünü yazar (yalnız /history yolu). Boş değer null kalır. */
    public CertificateDto applyPqKeyExchange(String value) {
        this.pqKeyExchange = value == null || value.isBlank() ? null : value.trim();
        return this;
    }

    /** TLS sürümü + şifre takımı + hükmü yazar (yalnız /history yolu). Boş değer null kalır. */
    public CertificateDto applyTls(String version, String cipher) {
        this.tlsVersion = version == null || version.isBlank() ? null : version.trim();
        this.cipherSuite = cipher == null || cipher.isBlank() ? null : cipher.trim();
        if (this.tlsVersion == null && this.cipherSuite == null) {
            this.tlsAssessment = null;
            return this;
        }
        java.util.Map<String, Object> a = new java.util.LinkedHashMap<>();
        a.put("protocol", com.sitemonitor.service.CertificateHealthRules.protocolStatus(this.tlsVersion).name());
        a.put("protocol_latest", com.sitemonitor.service.CertificateHealthRules.isLatestProtocol(this.tlsVersion));
        a.put("cipher", com.sitemonitor.service.CertificateHealthRules.cipherStatus(this.cipherSuite).name());
        this.tlsAssessment = a;
        return this;
    }

    /**
     * İptal durumunun NEDENİ ({@code RevocationReason}: OCSP, CRL, NO_ENDPOINTS, UNSUPPORTED_SCHEME, UNREACHABLE…) ve
     * ulaşılamayan denemeler (2026-10-08). Yalnız /history yolu ({@link #applyRevocation}) yazar — listeler şişmez.
     */
    @JsonProperty("revocation_reason")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String revocationReason;

    @JsonProperty("revocation_attempts")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private java.util.List<java.util.Map<String, Object>> revocationAttempts;

    /**
     * İptal nedeni + denemeler (yalnız /history yolu). Eski satırda neden yoksa sertifika okunmuş ve iki adres boşsa
     * NO_ENDPOINTS türetilir ({@link com.sitemonitor.service.RevocationReason#effective}).
     */
    public CertificateDto applyRevocation(String storedReason, String detailJson) {
        this.revocationReason = com.sitemonitor.service.RevocationReason.effective(storedReason, this.revocationStatus,
                this.ocspUrl, this.crlUrl, this.fingerprint != null);
        java.util.List<java.util.Map<String, Object>> attempts = com.sitemonitor.service.RevocationReason.parse(detailJson);
        this.revocationAttempts = attempts.isEmpty() ? null : attempts;
        return this;
    }

    /** Criticality tier from inventory (1–4, null = unclassified) */
    private Integer tier;

    /**
     * Envanterin veri hassasiyeti (2026-12-12, kuantum paket G3; {@code DataSensitivity} kodu, null = belirtilmemiş).
     * Liste JSON'una YAZILMAZ (Pano / Tüm Sertifikalar şişmez); kuantum özeti, öncelik ve Grafana aktarıcısı okur.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String dataSensitivity;

    /**
     * Envanterin "SSL pinning" bayrağı (2026-12-24, kuantum paket K-C): yalnız {@code true} anlamlıdır (bayrak yöneticinin
     * elle işaretidir; null = işaretlenmemiş). Liste JSON'una YAZILMAZ; kuantum özeti "sabitlenmiş ara sertifika
     * yenilemede değişecek" uyarısı için okur.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Boolean sslPinning;

    /** Envanterdeki TLS portu (443 dışı hedefler için; null = envantersiz). */
    private Integer port;

    /** Sorumlu (SY) takım — envanterden (null = takımsız/envantersiz). Dashboard kart etiketi + filtre. */
    @JsonProperty("team_id")
    private Long teamId;

    @JsonProperty("team_name")
    private String teamName;

    /** Envanter grubu + etiketler (2026-09-18): Genel Bakış grup/etiket filtresi. null = envantersiz/atanmamış. */
    @JsonProperty("group_name")
    private String groupName;

    private String tags;
    /** Sitenin koştuğu platform + ayrıntı (envanterden; 2026-09-22) — kart/tablo "nereye kurulacak" bilgisi */
    private String platform;
    private String platformDetail;
    private String platformName;   // katalog adı (kod pasife alınmış/katalog yoksa null → arayüz kodu gösterir)

    /**
     * Envanterdeki alan-başına kontrol sıklığı (saat; null = genel süpürme). Tablo "bayat" rozeti
     * için: son kontrol bu sıklığın iki katından eskiyse kullanıcı sayıya güvenmemeli.
     */
    @JsonProperty("check_interval_hours")
    private Integer checkIntervalHours;

    /**
     * Envanter kaydının "7/24 izleme ekibine bildir" anahtarı (2026-09-28) — Genel Bakış / Uyarılar sertifika satırındaki
     * 7/24 göstergesi (açık / açık · iletilmiyor / kapalı). Envanter satırını zaten okuyan listeler doldurur
     * ({@code getAllLatest}: Pano + Tüm Sertifikalar; {@code getWarnings}: Uyarılar — aynı tek envanter okumasından).
     * Envanter birleşimi OLMAYAN satırda (kontrol geçmişi {@code getHistory}, önizleme) null → YAZILMAZ: arayüz
     * "bilinmiyor"u "kapalı" sanmasın (alan yoksa gösterge çizilmez).
     */
    @JsonProperty("noc_notify")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean nocNotify;

    /**
     * Kaydın seçtiği 7/24 grup kimlikleri (2026-09-28, gösterge açıklamasındaki "Alıcı gruplar") — izleme listelerinin
     * {@code noc_group_ids} biçimiyle AYNI: boş liste = varsayılan gruplar ({@code NocGroupIds.parse}). {@link #nocNotify}
     * ile aynı yerde ve aynı envanter okumasından dolar; null → yazılmaz (satır taşımıyor → arayüz alıcı grup yazmaz).
     */
    @JsonProperty("noc_group_ids")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private List<Long> nocGroupIds;

    /**
     * Org geneli görünürlük (2026-09-26): çağıran bu satırın kaydını DEĞİŞTİREBİLİR mi
     * ({@code SessionScope.canWriteInventory}). Yalnız Tüm Sertifikalar listesi doldurur — ve yalnız
     * {@link #withCanManage} KOPYASINA: {@code getAllLatest} sonucu önbellekte PAYLAŞILIYOR, aynı nesneye
     * yazmak bir kullanıcının bayrağını ötekine sızdırırdı. Pano ({@code /certificates}) doldurmaz → null → yazılmaz.
     */
    @JsonProperty("can_manage")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean canManage;

    /**
     * YALNIZ erişim paylaşımıyla görülen satır (2026-10-12): {@code shared_access=true} + çalıştırma kapısı
     * {@code can_check}. Yalnız {@link #withAccess} KOPYASINA yazılır (önbellekteki nesne paylaşılıyor); diğer satırlarda null.
     */
    @JsonProperty("shared_access")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean sharedAccess;

    @JsonProperty("can_check")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean canCheck;

    /**
     * Kaydın SAHİP takımları (2026-10-22, hata avı FE-1): envanterin SY + UG takımı (null olmayan, tekil, SY önce). Kaydın
     * KENDİ verisidir — görüntüleyiciye göre değişmez, bu yüzden önbellekteki ({@code getAllLatest}) nesneye yazılması
     * güvenlidir. İstemci "Şimdi kontrol et" kapısını {@code /check/{domain}} kuralıyla birebir kurar (SY ya da UG görüş
     * kapsamında ya da EXECUTE+ paylaşımında). Yalnız envanterden kurulan pano listeleri doldurur; diğer uçlarda null →
     * YAZILMAZ ve istemci bugünkü kuralı uygular. Takım kimliği — kullanıcı kimliği değil.
     */
    @JsonProperty("owner_team_ids")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private List<Long> ownerTeamIds;

    /** {@link #ownerTeamIds} değeri: SY + UG (null olmayan, tekil, sıra korunur). */
    public static List<Long> ownerTeamIdsOf(Long syTeamId, Long ugTeamId) {
        java.util.LinkedHashSet<Long> ids = new java.util.LinkedHashSet<>();
        if (syTeamId != null) ids.add(syTeamId);
        if (ugTeamId != null) ids.add(ugTeamId);
        return List.copyOf(ids);
    }

    /**
     * Elle yüklenen sertifika (2026-10-06): {@code "MANUAL"}; ağdan kontrol edilen satırda null → YAZILMAZ (yanıt
     * bugünküyle bayt bayt aynı kalır). Envanter satırını okuyan listeler ({@code getAllLatest}) doldurur.
     */
    @JsonProperty("cert_source")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String certSource;

    /** İzlenen (geçerli) sürüm numarası — yalnız manuel satırda. */
    @JsonProperty("manual_version")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Integer manualVersion;

    /** Geçerli sürümün yüklenme anı — yalnız manuel satırda. */
    @JsonProperty("manual_uploaded_at")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String manualUploadedAt;

    /**
     * İzlemesi durdurulmuş kayıt (2026-10-08, kullanıcı: "pasif sertifikalar da kartlarda görünsün, süzülebilsin"):
     * yalnız {@code GET /api/certificates/paused} satırlarında {@code true}. Aktif listede null → YAZILMAZ (Pano, İstatistik,
     * Uyarılar yanıtları bugünküyle bayt bayt aynı). Bilgiler son kontrolden — durum/kalan gün bayat olabilir.
     */
    @JsonProperty("paused")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean paused;

    /**
     * TLS yapılandırma notu (2026-10-10): "A+" … "F" ({@code tlsgrade.TlsGradeRules}). Yalnız {@code getAllLatest}
     * (Pano + Tüm Sertifikalar) doldurur — tek toplu profil okumasıyla, satır başına sorgu yok. Elle yüklenen / hiç
     * kontrol edilmemiş / son kontrolü başarısız satırda null → YAZILMAZ (arayüz rozet çizmez).
     */
    @JsonProperty("tls_grade")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String tlsGrade;

    /** Notu sınırlayan neden KODLARI, en kötü tavan önce (en çok 8; parametreler ayrıntı ucunda). Boşsa yazılmaz. */
    @JsonProperty("tls_grade_reasons")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private List<String> tlsGradeReasons;

    /** Son günlerde not DÜŞTÜYSE {@code {from, to, at}} (kart göstergesi); düşüş yoksa / toparlandıysa null. */
    @JsonProperty("tls_grade_drop")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.Map<String, Object> tlsGradeDrop;

    /**
     * Desteklenen TLS sürümleri (2026-12-24, kart protokol şeridi): {@code {"1.0".."1.3": on|off|unknown, status,
     * probed_at, via, ocsp, weak_cipher, …}} ya da profil hiç yoksa {@code {"status":"PENDING"}}
     * ({@link com.sitemonitor.service.tlsgrade.TlsVersionsView}). Yalnız {@code getAllLatest} doldurur (TLS notuyla aynı
     * toplu profil okuması); elle yüklenen satırda / profil okunamadığında null → YAZILMAZ (arayüz şerit çizmez).
     */
    @JsonProperty("tls_versions")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private java.util.Map<String, Object> tlsVersions;

    /** Son kontrolün anlaştığı sürüm ({@code "1.0".."1.3"}); bilinmiyorsa / elle yüklenen satırda null → YAZILMAZ. */
    @JsonProperty("tls_negotiated")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String tlsNegotiated;

    /**
     * TLS profili toplu okuması HATA verdi (tablo yok, DB hatası) — satırda {@code tls_versions} yok ama bu "henüz
     * ölçülmedi" DEĞİL: arayüz "TLS sürümleri okunamadı" der. Yalnız {@code true} yazılır (aksi halde alan yok). Şifre
     * takımı liste satırında taşınmaz (pencere ayrıntısı {@code /tls-grade} → {@code negotiated.cipher_suite} okur).
     */
    @JsonProperty("tls_versions_unreadable")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Boolean tlsVersionsUnreadable;

    /**
     * Son bilinen bitiş (2026-12-03, S1 madde 1): son kontrol HATALIYSA ({@code status=error} — sertifika okunamadı) son
     * BAŞARILI okumanın bitişi, ona kalan gün (okuma anında hesaplanır) ve görüldüğü an. Hatasız satırda / hiç başarılı
     * okuması olmayan satırda / elle yüklenen sertifikada null → YAZILMAZ (yanıtlar bugünküyle bayt bayt aynı). Son
     * görülenden sonra sertifika yenilenmiş olabilir — arayüz hep "son görülen" der ve anı gösterir.
     */
    @JsonProperty("last_known_not_after")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String lastKnownNotAfter;

    @JsonProperty("last_known_days")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Integer lastKnownDays;

    @JsonProperty("last_known_seen_at")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String lastKnownSeenAt;

    /**
     * Seyrek kontrol edilen kaydın sıklaştırılma nedeni (2026-12-03, S1 madde 2): {@code error} | {@code expiry} |
     * {@code alert} | {@code plan} — kayıt kendi aralığı ({@code check_interval_hours} &gt; 1) yerine her saatlik turda
     * kontrol ediliyor. Ayar kapalıyken / aralık saatlikken / neden yokken null → YAZILMAZ.
     */
    @JsonProperty("interval_tightened")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String intervalTightened;

    /** Sığ kopya + {@code can_manage}; önbellekteki paylaşılan nesneye DOKUNMAZ. */
    public CertificateDto withCanManage(boolean value) {
        return withAccess(value, null, null);
    }

    /** {@link #withCanManage} + paylaşım bayrakları ({@code null} = yazılmaz) — yeni KOPYA döner. */
    public CertificateDto withAccess(boolean canManage, Boolean sharedAccess, Boolean canCheck) {
        CertificateDto copy = new CertificateDto();
        org.springframework.beans.BeanUtils.copyProperties(this, copy);
        copy.canManage = canManage;
        copy.sharedAccess = sharedAccess;
        copy.canCheck = canCheck;
        return copy;
    }

    public static CertificateDto from(LatestCheck c, List<String> sanList,
                                      List<String> keyUsageList, List<String> extKeyUsageList) {
        CertificateDto dto = new CertificateDto();
        dto.domain = c.getDomain();
        dto.subject = c.getSubject();
        dto.issuer = c.getIssuer();
        dto.issuerCn = c.getIssuerCn();
        dto.notBefore = c.getNotBefore();
        dto.notAfter = c.getNotAfter();
        dto.daysRemaining = c.getDaysRemaining();
        dto.warning = c.getWarning();
        dto.status = c.getStatus();
        dto.error = c.getError();
        dto.san = sanList;
        dto.checkedAt = c.getCheckedAt();
        dto.fingerprint = c.getFingerprint();
        dto.chainStatus = c.getChainStatus();
        dto.deploymentStatus = c.getDeploymentStatus();
        dto.intermediateExpiry = c.getIntermediateExpiry();
        dto.intermediateDaysRemaining = c.getIntermediateDaysRemaining();
        dto.revocationStatus = c.getRevocationStatus();
        dto.trustStatus = c.getTrustStatus();
        dto.serialNumber = c.getSerialNumber();
        dto.signatureAlgorithm = c.getSignatureAlgorithm();
        dto.publicKeyAlgorithm = c.getPublicKeyAlgorithm();
        dto.publicKeySize = c.getPublicKeySize();
        dto.subjectDn = c.getSubjectDn();
        dto.issuerDn = c.getIssuerDn();
        dto.keyUsage = keyUsageList;
        dto.extKeyUsage = extKeyUsageList;
        dto.isCa = c.getIsCa();
        dto.ocspUrl = c.getOcspUrl();
        dto.crlUrl = c.getCrlUrl();
        dto.via = c.getVia();
        dto.tlsModeUsed = c.getTlsModeUsed();
        // TEK hüküm çekirdeği: aynı kural sağlık satırlarını, rozeti ve alarmı besler.
        // Elle yüklenen sertifikada (via=upload, 2026-10-06) takip adı bir host adı değildir → ad kapsaması sorulmaz.
        dto.securityFlags = com.sitemonitor.service.CertificateHealthRules.securityFlags(
                c.getDomain(), sanList, c.getTrustStatus(),
                com.sitemonitor.service.CertificateHealthRules.VIA_UPLOAD.equals(c.getVia()));
        dto.secure = dto.securityFlags.isEmpty();
        // Son bilinen bitiş (S1 madde 1) — yalnız hatalı satırda; kalan gün OKUMA anında hesaplanır.
        dto.applyLastKnown(c);
        // Kuantum geçişi hazırlığı (2026-12-11, paket C): kart etiketi ve süzgeç için yalnız seviye + nedenler
        // (ham PQ alanları listeyi şişirmesin diye yalnız /history yolunda). Yüklenen sertifikada KEX ölçülemez.
        boolean uploaded = com.sitemonitor.service.CertificateHealthRules.VIA_UPLOAD.equals(c.getVia());
        // Paket F4 (2026-12-12): büyük ClientHello uyumu + STARTTLS lehçesi — yalnız bilinen değer (NON_NULL, liste şişmez).
        dto.pqHelloCompat = uploaded ? null : knownHelloCompat(c.getPqHelloCompat());
        dto.pqStarttls = uploaded || c.getPqStarttls() == null || c.getPqStarttls().isBlank() ? null : c.getPqStarttls().trim();
        // Paket K-A (2026-12-25): saklanan derin ölçüm (taslak grup, düğümler) — 8 günden eskiyse hükme girmez.
        com.sitemonitor.service.crypto.PqcReadiness.Deep deep = uploaded
                ? com.sitemonitor.service.crypto.PqcReadiness.Deep.NONE
                : com.sitemonitor.service.crypto.PqDeepFacts.deep(c.getPqGroups(), c.getPqNodes(), c.getPqDeepAt(),
                        java.time.Instant.now());
        dto.pqDeepFacts = deep;
        dto.pqDeepRaw = uploaded || (c.getPqGroups() == null && c.getPqNodes() == null) ? null
                : new PqDeepRaw(c.getPqGroups(), c.getPqNodes(), c.getPqDeepAt());
        com.sitemonitor.service.crypto.PqcReadiness.Result pqc = com.sitemonitor.service.crypto.PqcReadiness.evaluate(
                c.getChromeP256Ca(), c.getPqKeyExchange(), c.getTls13Supported(), c.getPublicKeyAlgorithm(),
                c.getPublicKeySize(), uploaded, dto.pqHelloCompat, deep);
        dto.pqcLevel = pqc.level();
        dto.pqcReasons = pqc.reasons().isEmpty() ? null : pqc.reasons();
        // Ham girdiler (paket F2): JSON'a yazılmaz, sunucu tarafı kuantum özetleri okur (bkz. pqcInputs).
        String subjectLines = c.getChromeP256CaSubjects();
        java.util.List<String> subs = subjectLines == null ? java.util.List.of()
                : java.util.Arrays.stream(subjectLines.split("\n")).map(String::trim).filter(x -> !x.isEmpty()).toList();
        dto.pqcInputs = new PqcInputs(blankToNullTrim(c.getChromeP256Ca()), subs.isEmpty() ? null : subs,
                blankToNullTrim(c.getChromeP256CaLink()), c.getTls13Supported(), blankToNullTrim(c.getPqKexGroup()),
                blankToNullTrim(c.getTlsVersion()), blankToNullTrim(c.getCipherSuite()));
        return dto;
    }

    /**
     * Son bilinen bitişi verilen {@code latest_checks} satırından yazar — yalnız o satır HATALIYSA ve son başarılı okuması
     * varsa (S1 madde 1). Sertifika penceresinin {@code /history} yanıtı geçmiş satırından kurulur ({@code last_ok_*} taşımaz);
     * en yeni satır hatalıysa servis bu yöntemi {@code latest_checks}'in kendisiyle çağırır (S1 inceleme M1). Bu nesneyi döner.
     */
    public CertificateDto applyLastKnown(LatestCheck c) {
        if (c == null || !"error".equals(c.getStatus()) || c.getLastOkNotAfter() == null || c.getLastOkNotAfter().isBlank()) {
            return this;
        }
        Integer days = com.sitemonitor.service.certexpiry.CertLastKnown.daysUntil(c.getLastOkNotAfter(), java.time.Instant.now());
        if (days != null) {
            this.lastKnownNotAfter = c.getLastOkNotAfter();
            this.lastKnownDays = days;
            this.lastKnownSeenAt = c.getLastOkCheckedAt();
        }
        return this;
    }
}
