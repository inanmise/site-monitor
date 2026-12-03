package com.sitemonitor.model;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Serbest-form HTTP / Website izleme monitörü: bir URL'ye periyodik HTTP isteği atılır;
 * yanıt durum kodu {@code expectedStatus} pattern'ine uyuyorsa (ör. "200", "2xx", "200-399")
 * SAĞLIKLI (up), aksi halde down. Erişilebilirlik (uptime) ölçer; keyword içerik kontrolünden
 * ayrıdır. Envantere bağlı değildir; takım {@code teamId} ile açıkça atanır (alarm yönlendirmesi).
 *
 * SSL/Domain kontrolleri (opsiyonel) sıcak uptime döngüsünden AYRI, yavaş bir döngüde işlenir:
 * {@code checkSslErrors}/{@code sslExpiryReminders} → TLS sertifikası (CertificateCheckerService),
 * {@code domainExpiryReminders} → registrar WHOIS/RDAP (RdapDomainExpiryService).
 */
@Entity
@Table(name = "http_monitors")
@Data
@NoArgsConstructor
public class HttpMonitor implements MonitorAlertPrefs, MonitorSchedule, NocTarget {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String url;

    /** HTTP metodu: GET | HEAD | POST (varsayılan GET). */
    @Column(name = "method")
    private String method = "GET";

    /** Sağlıklı sayılan durum kodu pattern'i: "200", "2xx", "200-399", CSV karışık (varsayılan 200-399). */
    @Column(name = "expected_status")
    private String expectedStatus = "200-399";

    /** 3xx yönlendirmeleri takip et (varsayılan true). */
    @Column(name = "follow_redirects")
    private Boolean followRedirects = true;

    /** Sıcak döngüde TLS sertifikasını doğrula: true → sertifika hatası down sayılır;
     *  false → yalnız erişilebilirlik ölçülür (sertifika geçerliliği ayrı SSL döngüsünde izlenir). */
    @Column(name = "verify_ssl")
    private Boolean verifySsl = false;

    /**
     * Kurumsal vekil (proxy) tercihi: {@code AUTO} | {@code ON} | {@code OFF} (2026-09-21). AUTO (varsayılan, null da
     * AUTO): <b>envanterle aynı</b> — alan adı sertifika envanterinde "Proxy üzerinden kontrol et = Evet" ise vekil,
     * değilse doğrudan. Karar {@code ProxyPolicyService}'te; sertifika kontrolüyle aynı vekil ve NO_PROXY kuralı.
     */
    @Column(name = "use_proxy", length = 10)
    private String useProxy;

    /** Mantıksal grup (ör. "X Sistemleri") — filtreleme/gruplama; serbest-form. */
    @Column(name = "group_name")
    private String groupName;

    /** Sorumlu takım — alarm yönlendirmesi (envanterden bağımsız). */
    @Column(name = "team_id")
    private Long teamId;

    @Column(nullable = false)
    private Boolean active = true;

    @Column(name = "interval_seconds")
    private Integer intervalSeconds = 300;

    @Column(name = "timeout_ms")
    private Integer timeoutMs = 10000;

    /** Per-monitor teyit: alarm öncesi doğrulama denemesi sayısı (varsayılan 3; 0 = anında). */
    @Column(name = "confirm_attempts")
    private Integer confirmAttempts = 3;

    /** Per-monitor teyit: denemeler arası saniye (varsayılan 30). */
    @Column(name = "confirm_interval_seconds")
    private Integer confirmIntervalSeconds = 30;

    /** Recovery period: alarmın otomatik kapanması için gereken ardışık başarılı kontrol sayısı (varsayılan 3). */
    @Column(name = "recovery_checks")
    private Integer recoveryChecks = 3;

    /** Recovery aktif re-check aralığı (sn): recoveryChecks denemesi bu süre arayla yapılır (keyword/ping ile aynı). */
    @Column(name = "recovery_interval_seconds")
    private Integer recoveryIntervalSeconds = 30;

    /** Serbest etiketler — virgülle ayrılmış (organizasyon/filtreleme). */
    @Column(columnDefinition = "TEXT")
    private String tags;

    /** E-posta bildirimi açık mı (varsayılan true). Şimdilik tek gerçek kanal; SMS/Voice/Push UI'da devre dışı. */
    @Column(name = "notify_email")
    private Boolean notifyEmail = true;

    /** Kişi-webhook (push) bildirimi açık mı (vars. true — üst katmanlar zaten vars. KAPALI, çifte emniyet). */
    @Column(name = "notify_webhook")
    private Boolean notifyWebhook = true;

    /** Alarm seviyesi (2026-09-19): WARNING (varsayılan, null) | HIGH | CRITICAL — süre-bitişi dışındaki tüm
     *  alarmlar bu seviyede açılır; HIGH/CRITICAL eskalasyon kontaklarını alıcıya ekler. Bkz. MonitorAlertPrefs. */
    @Column(name = "alert_level", length = 16)
    private String alertLevel;

    /** SSL hata kontrolü: TLS zinciri/geçerliliği bozuksa alarm (yavaş döngü). */
    @Column(name = "check_ssl_errors")
    private Boolean checkSslErrors = false;

    /** SSL son-kullanım hatırlatması: sertifika bitişine {@code sslReminderDays} kala alarm. */
    @Column(name = "ssl_expiry_reminders")
    private Boolean sslExpiryReminders = false;

    /** Domain (registrar/WHOIS) son-kullanım hatırlatması: kayıt bitişine {@code domainReminderDays} kala alarm. */
    @Column(name = "domain_expiry_reminders")
    private Boolean domainExpiryReminders = false;

    /** SSL bitişi öncesi hatırlatma gün eşikleri (CSV, ör. "30,14,7"). */
    @Column(name = "ssl_reminder_days")
    private String sslReminderDays = "30,14,7";

    /** Domain bitişi öncesi hatırlatma gün eşikleri (CSV, ör. "30,14,7"). */
    @Column(name = "domain_reminder_days")
    private String domainReminderDays = "30,14,7";

    // ── Gelişmiş istek (2026-10-01, onaylı öneri 9) ─────────────────────────────────────────
    // HEPSİ OPSİYONEL ve varsayılanı KAPALI: alanlar boşken istek ve karar bugünküyle birebir aynıdır
    // (ek başlık yok, POST gövdesiz, gövde okunmaz, yeni alarm yok). Bkz. service.http.HttpRequestOptions.

    /** POST gövdesi — YALNIZ method=POST ve dolu iken gönderilir (en çok 64 KB). ŞİFRELENMEZ: sır koyulmamalı
     *  (sırlar için özel başlıklar / Basic auth); listede düz döner, değişiklik geçmişinde görünür. */
    @Column(name = "request_body", columnDefinition = "TEXT")
    private String requestBody;

    /** Gövdenin içerik türü; boşsa application/json. */
    @Column(name = "request_content_type", length = 100)
    private String requestContentType;

    /**
     * Satır başına "Ad: değer" özel HTTP başlıkları — {@code SecretCipher} ile ŞİFRELİ (Anahtar Kelime / Sayfa Hızı ile
     * aynı desen). YALNIZ global admin yazabilir; API değeri asla döndürmez (yalnız {@code has_custom_headers} ve
     * admin'e başlık ADLARI). Başlıklar ve Basic auth yalnız İLK host'a gider — başka host'a yönlendirmede düşer.
     */
    @Column(name = "custom_headers_enc", columnDefinition = "TEXT")
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String customHeadersEnc;

    /** HTTP Basic auth kullanıcı adı (boş = kimliksiz). */
    @Column(name = "basic_auth_user")
    private String basicAuthUser;

    /** Basic auth parolası — ŞİFRELİ; API'den asla düz dönmez (yalnız {@code has_basic_auth_pass}). */
    @Column(name = "basic_auth_pass_enc", columnDefinition = "TEXT")
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String basicAuthPassEnc;

    /** Yavaş yanıt alarmı açık mı: açıksa response_ms eşiği aşılınca HTTP_SLOW (Anahtar Kelime KEYWORD_SLOW ikizi). */
    @Column(name = "slow_response_enabled")
    private Boolean slowResponseEnabled = false;

    /** Yavaş yanıt eşiği (ms). */
    @Column(name = "slow_threshold_ms")
    private Integer slowThresholdMs = 3000;

    /** JSON doğrulama yolu ($.a.b[0].c) — boşsa doğrulama YOK. Başarısızlık HTTP_DOWN yolundan DOWN sayılır. */
    @Column(name = "json_path", length = 300)
    private String jsonPath;

    /** Beklenen metin değeri; boşsa "yol var ve null değil". */
    @Column(name = "json_expected", length = 500)
    private String jsonExpected;

    /**
     * API doğrulama kuralları (İ3 §15, 2026-12-03) — {@code HttpApiRules} JSON'u; {@code null} = kural listesi yok (eski tek JSON
     * alanı geçerli). Tek JSON EQ / EXISTS kuralı buraya YAZILMAZ, eski iki alana normalleşir (eski pod da aynı kararı verir).
     */
    @Column(name = "rules_json", columnDefinition = "TEXT")
    private String rulesJson;

    /** Kural birleşimi AND | OR; {@code null} = AND. */
    @Column(name = "rule_logic", length = 3)
    private String ruleLogic;

    @Column(name = "created_at")
    private String createdAt;

    @Column(name = "updated_at")
    private String updatedAt;

    // ── Kimlik künyesi ────────────────────────────────────────────────────────────────────
    // "Bu izlemeyi kim kurdu?" sorusu geçmiş tablosuna gitmeden de cevaplanabilsin (kart künyesi
    // bunu okur). monitor_change_log'dan BAĞIMSIZ: biri retention ile temizlense de diğeri kalır.
    // Eski kayıtlarda null'dır — arayüz o zaman künyeyi hiç göstermez.
    @Column(name = "created_by", length = 100)
    private String createdBy;

    @Column(name = "created_by_name")
    private String createdByName;

    @Column(name = "created_ip", length = 50)
    private String createdIp;

    @Column(name = "updated_by", length = 100)
    private String updatedBy;

    @Column(name = "updated_by_name")
    private String updatedByName;


    /**
     * Bu izlemenin alarmlarinin gidecegi Bildirim Grubu — NULL ise zincirin kalani islet:
     * takimin varsayilan grubu, o da yoksa {@code Team.email} (bugunku davranis).
     */
    @jakarta.persistence.Column(name = "notification_group_id")
    private Long notificationGroupId;

    /** 7/24 İzleme Ekibi (NOC) bildirimi (2026-09-27) — null = KAPALI (varsayılan). Bkz. {@link NocTarget}. */
    @jakarta.persistence.Column(name = "noc_notify")
    private Boolean nocNotify;

    /** Hedef NOC grupları (virgüllü kimlik); null = varsayılan gruplar. API'ye LİSTE olarak yazılır
     *  ({@code noc_group_ids}) — ham virgüllü değer JSON'a çıkmaz. */
    @jakarta.persistence.Column(name = "noc_group_ids", length = 500)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String nocGroupIds;

    // MonitorSchedule (2026-09-19): "Sizin için — bugün" bayat-izleme kartı
    @Override public String scheduleType() { return "HTTP"; }
    @Override public String scheduleTarget() { return url; }
}
