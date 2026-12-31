package com.sitemonitor.service;

import java.util.List;
import java.util.Set;

/**
 * Denetim olay türlerinin KANONİK kataloğu — "hangi olay türleri var" sorusunun tek cevabı.
 *
 * <p><b>Neden gerekti.</b> Tür adları koda dağılmıştı ve hiçbir yerde toplanmıyordu. Üç somut
 * sonucu vardı:
 * <ul>
 *   <li>Arayüzdeki filtre listesi elle tutuluyordu ve <b>sürüklenmişti</b>: 158 türün yalnız
 *       32'si seçilebiliyordu — bütün {@code MAINTENANCE_*}, {@code SQL_EXECUTE},
 *       {@code MONITOR_TRIGGER} ve 12 {@code WEEKLY_REPORT_*} türü filtrede hiç yoktu.</li>
 *   <li>Yeni bir tür eklendiğinde TR/EN etiketi eklemeyi hatırlatan hiçbir şey yoktu; ekranda
 *       ham {@code SNAKE_CASE} beliriyordu.</li>
 *   <li>Aynı olayın iki farklı adla yazılması (ya da bir yazım hatası) hiçbir yerde
 *       yakalanmıyordu.</li>
 * </ul>
 *
 * <p><b>Kategori kuralla türetilir, elle yazılmaz.</b> 158 satırlık ikinci bir eşleme tablosu
 * tutmak, ilk yazım hatasında sessizce yanlış gruplayan bir tabloya dönüşürdü. Kural sırası
 * ÖNEMLİDİR: daha özel önek daha genel olandan ÖNCE gelir ({@code USER_PUSH_*} entegrasyondur,
 * {@code USER_*} kullanıcı yönetimi).
 *
 * <p><b>Kapı:</b> {@code AuditCoverageTest} kodda geçen her olay türü literalinin burada olmasını
 * şart koşar — liste kendiliğinden eskimez.
 */
public final class AuditEventCatalog {

    private AuditEventCatalog() {}

    /** Bir olay türü ve ait olduğu kategori (arayüzde gruplu filtre için). */
    public record Event(String type, String category) {}

    public static final String AUTH = "AUTH";
    public static final String SECURITY = "SECURITY";
    public static final String USER = "USER";
    public static final String TEAM = "TEAM";
    public static final String PERMISSION = "PERMISSION";
    public static final String MONITOR = "MONITOR";
    public static final String CERTIFICATE = "CERTIFICATE";
    public static final String INCIDENT = "INCIDENT";
    public static final String MAINTENANCE = "MAINTENANCE";
    public static final String REPORT = "REPORT";
    public static final String SETTINGS = "SETTINGS";
    public static final String INTEGRATION = "INTEGRATION";
    public static final String DATA = "DATA";
    public static final String SYSTEM = "SYSTEM";

    /** Arayüzdeki grup sırası — güvenlikle ilgili olanlar üstte. */
    public static final List<String> CATEGORY_ORDER = List.of(
            AUTH, SECURITY, PERMISSION, USER, TEAM, MONITOR, CERTIFICATE, INCIDENT,
            MAINTENANCE, REPORT, SETTINGS, INTEGRATION, DATA, SYSTEM);

    /**
     * Kodda YAZILAN bütün olay türleri (alfabetik).
     *
     * <p>Anahtar sözcükle üretilen aileler de ({@code DOMAIN_BULK_*}, {@code ALERT_BULK_*})
     * burada AÇIKÇA sayılır: onlar {@code switch} kollarında doğuyor, bir literal taraması
     * tarafından bulunamaz ama kullanıcı filtrede görmek zorundadır.
     */
    public static final List<String> TYPES = List.of(
            "ACCESS_DENIED",
            "ACCOUNT_LOCKED",
            "ACTIVITY_EXPORT",          // Kayıtlar → Aktivite tam dışa aktarımı (CSV / JSON — süzgeç + satır sayısı; 2026-11-05)
            // Merkezi izleme alarm akışı (2026-10-30): reddedilen çağrı (kapalı / IP izni yok / oran sınırı — IP + neden başına
            // 10 dk'da bir), ilk kez görülen çağıran IP, çağrı günlüğü dışa aktarımı, ayar kaydı. Ayrıntı çağrı günlüğünde.
            "ALARM_FEED_ACCESS_DENIED",
            "ALARM_FEED_IP_BLOCKED",    // aynı IP dakikalık eşiği aştı → süreli otomatik engel (2026-10-31)
            "ALARM_FEED_IP_UNBLOCKED",  // yönetici engeli elle kaldırdı
            "ALARM_FEED_LOG_EXPORT",
            "ALARM_FEED_NEW_CALLER",
            "ALARM_FEED_SETTINGS_SAVE",
            "ALERT_ACKNOWLEDGE",
            "ALERT_FORWARD_CREATE",     // alarm iletimi eklendi (2026-11-05)
            "ALERT_FORWARD_DELETE",     // alarm iletimi kaldırıldı (2026-11-05)
            "ALERT_FORWARD_UPDATE",     // alarm iletimi değişti (2026-11-05)
            "ALERT_BULK_ACKNOWLEDGE",
            "ALERT_BULK_RENOTIFY",
            "ALERT_BULK_RESOLVE",
            "ALERT_DELETE",
            "ALERT_RENOTIFY",
            "ALERT_RESOLVE",
            "AUDIT_CHAIN_RESTART",   // denetim zincirinin tek seferlik yeniden başlatılması (2026-10-23, AuditChainRestartJob)
            "AUDIT_EXPORT",
            "AUDIT_RETENTION_PURGE",
            "AUTH_REQUIRED",
            "BRANDING_SAVE",
            "CA_PINNED",
            "CA_ROTATED",
            "CERT_HEALTH_DENIED",
            "CERT_HEALTH_REFRESH",
            "CERT_INVENTORY_REPORT_RUN",
            "CERT_INVENTORY_REPORT_SETTINGS",
            "CERT_INVENTORY_REPORT_TEST",
            "CERT_LIST_EXPORT",
            "CERT_MANUAL_RENEW",
            "CERT_MANUAL_UPLOAD",
            "CERT_MANUAL_VERSION_DELETE",   // manuel sertifikanın ESKİ sürümü kalıcı silindi (2026-10-07)
            "CERT_NOTE_ADD",
            "CERT_NOTE_DELETE",
            "CERT_NOTE_EDIT",
            "CERT_NOTE_RESTORE",
            "CERT_PQ_DEEP_MEASURE",         // Derin PQ ölçümü (gruplar / düğümler) elle yapıldı (2026-12-24, paket K-A)
            "CERT_RENEWAL_CONFIRMED",
            "CERT_RENEWAL_PLANNED",
            "CERT_RENEWAL_PLAN_CLEARED",
            "CERT_TLS_PROFILE_RESCAN",      // TLS profili (protokol / stapling) elle yeniden tarandı (2026-10-10)
            "CHANGE_LOG_DENIED",
            "CLIENT_ERROR_REPORT",
            "CONTACT_BULK_CREATE",          // bir kullanıcı seçili takımlara toplu eskalasyon kişisi olarak eklendi (2026-11-13)
            "CONTACT_BULK_UPDATE",          // seçili eskalasyon kişileri toplu etkinleştirildi / pasifleştirildi / seviye / takım (2026-11-13)
            "CONTACT_CREATE",
            "CONTACT_DELETE",
            "CONTACT_UPDATE",
            "CONTACT_WEBHOOK_TEST",
            "CRYPTO_INVENTORY_EXPORT",    // kripto envanteri / PQC hazırlık raporu XLSX/PDF/CSV dışa aktarıldı (2026-10-10)
            "DBQUERY_CONNECTION_BREAKER_CLOSE", // V-A: bağlantı kimlik devresi kapandı (başarılı deneme / parola değişti / yoklama)
            "DBQUERY_CONNECTION_BREAKER_OPEN",  // V-A: parola art arda reddedildi — bağlantı durduruldu (hesap kilitlenmesin)
            "DBQUERY_CONNECTION_CREATE",  // veritabanı sorgu izlemesi: takım bağlantısı eklendi (2026-10-31) — parola YOK
            "DBQUERY_CONNECTION_DELETE",  // takım bağlantısı silindi
            "DBQUERY_CONNECTION_TEST",    // bağlantı denendi (kayıtlı ya da kaydetmeden) — sonuç ve hata kodu
            "DBQUERY_CONNECTION_UPDATE",  // takım bağlantısı düzenlendi (fark; parola yalnız "değişti" bilgisi)
            "DBQUERY_TEMPLATE_CREATE",    // takım sorgu şablonu eklendi
            "DBQUERY_TEMPLATE_DELETE",    // takım sorgu şablonu silindi
            "DBQUERY_TEMPLATE_UPDATE",    // takım sorgu şablonu düzenlendi
            "DB_CAPACITY_SETTINGS_SAVE",  // veritabanı disk kapasitesi (GB) kaydedildi (2026-11-13, Veritabanı büyümesi)
            "DB_HEALTH_ANALYSIS_RUN",     // salt okunur veritabanı sağlık analizi çalıştırıldı (2026-11-13) — durum + bulgu sayısı
            "DIAGNOSTICS_DOMAIN_EXPIRY",
            "DIAGNOSTICS_HSTS",
            "DIAGNOSTICS_NETWORK",
            "DIAGNOSTICS_OPENSSL",
            "DIAGNOSTICS_PROXY_CA_CHAIN",
            "DIAGNOSTICS_RUN",
            "DNS_DIAGNOSTICS_RUN",        // DNS izlemesinde uçtan uca tanılama çalıştırıldı (2026-10-05)
            "DOMAIN_ADD",
            "DOMAIN_AUTO_PURGE",          // eski (gece çöp kutusu boşaltma) — geçmiş satırlar için; 2026-10-07'den beri yazılmaz
            "DOMAIN_BULK_ACTIVATE",
            "DOMAIN_BULK_DEACTIVATE",
            "DOMAIN_BULK_DELETE",         // 2026-10-07'den beri KALICI toplu silme ("permanent":true + alan adları)
            "DOMAIN_BULK_PURGE",          // eski (çöp kutusunu boşalt) — geçmiş satırlar için
            "DOMAIN_BULK_SET_CONTACTS",
            "DOMAIN_BULK_SET_TEAM",
            "DOMAIN_BULK_SET_TIER",
            "DOMAIN_DELETE",              // envanter kaydı KALICI silindi (2026-10-07)
            "DOMAIN_DELETE_CHECK",
            "DOMAIN_EDIT",
            "DOMAIN_IMPORT",
            "DOMAIN_PURGE",               // eski (çöp kutusundan kalıcı sil) — geçmiş satırlar için
            "DOMAIN_RESTORE",             // eski (çöp kutusundan geri yükle) — geçmiş satırlar için
            "DOMAIN_SOFT_DELETE",         // eski (çöp kutusuna taşı) — geçmiş satırlar için
            "DOMAIN_TRANSFER_SY",
            "DOMAIN_TRANSFER_UG",
            "EXECUTIVE_SUMMARY_EXPORT",     // aylık yönetici özeti PDF indirildi (2026-10-10)
            "EXECUTIVE_SUMMARY_NOTE_SAVE",  // ayın yönetici notu yazıldı / değiştirildi / silindi (R2, 2026-12-10)
            "EXECUTIVE_SUMMARY_REVIEW_APPROVE", // gözden geçirme bekleyen özet "Onayla ve gönder" ile gönderildi
            "EXECUTIVE_SUMMARY_REVIEW_AUTO",    // gözden geçirme 3 gün içinde onaylanmadı, özet kendiliğinden gönderildi
            "EXECUTIVE_SUMMARY_RUN",        // aylık yönetici özeti ELLE gönderildi
            "EXECUTIVE_SUMMARY_SETTINGS",   // aylık yönetici özeti ayarları kaydedildi
            "EXECUTIVE_SUMMARY_TEAM_SETTINGS", // takım yönetici özeti ayarları (alıcılar / açık-kapalı) kaydedildi
            "EXECUTIVE_SUMMARY_TEST",       // aylık yönetici özeti test e-postası (yalnız isteyen yöneticiye)
            "GENERAL_SETTINGS_SAVE",
            "GRAFANA_DASHBOARD_EXPORT",   // Ayarlar → Grafana panosu: içe aktarılabilir pano JSON'u indirildi (2026-10-18)
            "GRAFANA_SETTINGS_SAVE",      // Grafana panosu + ölçüm aktarıcısı ayarları kaydedildi (2026-10-18)
            "GUIDE_LINK_CREATE",
            "GUIDE_LINK_DELETE",
            "GUIDE_LINK_UPDATE",
            "HEARTBEAT_KEY_PREVIOUS_REVOKE", // nabız izleme: yenilemeden sonra hâlâ geçerli ESKİ anahtar hemen kapatıldı (2026-11-26)
            "HEARTBEAT_KEY_REVEAL",       // nabız izleme: sinyal anahtarı yeniden gösterildi (2026-12-25) — yalnız ipucu, anahtar ASLA
            "HEARTBEAT_KEY_ROTATE",       // nabız izleme: sinyal anahtarı üretildi / yenilendi — ipucu + örtüşme süresi; anahtar / özet ASLA
            "HOLIDAY_CALENDAR_SAVE",      // kurum tatil / özel gün takvimi kaydedildi (veritabanı sorgu izlemesi, 2026-10-31)
            "HTTP_DIAGNOSTICS_RUN",       // HTTP izlemesinde uçtan uca tanılama çalıştırıldı (2026-10-02)
            "INCIDENT_ACTION_ADD",        // postmortem aksiyonu eklendi (2026-10-11)
            "INCIDENT_ACTION_DELETE",     // postmortem aksiyonu silindi (2026-10-11)
            "INCIDENT_ACTION_UPDATE",     // postmortem aksiyonu güncellendi / sahibi durumunu değiştirdi (2026-10-11)
            "INCIDENT_COMMENT_ADD",
            "INCIDENT_COMMENT_DELETE",
            "INCIDENT_CREATE",
            "INCIDENT_DELETE",
            "INCIDENT_EXPORT",            // Olay ve Hata Geçmişi listesi dışa aktarımı (CSV / JSON — süzgeç + satır sayısı; 2026-11-26)
            "INCIDENT_IMAGE_ADD",
            "INCIDENT_OPTION_ADD",
            "INCIDENT_OPTION_DELETE",
            "INCIDENT_OPTIONS_MERGE",     // olay seçenek değerleri bir değerde birleştirildi (takımın kayıtları yeniden yazıldı; 2026-11-26)
            "INCIDENT_OPTIONS_RENAME",    // olay seçenek değeri yeniden adlandırıldı (takımın kayıtları yeniden yazıldı; 2026-11-26)
            "INCIDENT_POSTMORTEM_SAVE",   // postmortem raporu kaydedildi / durumu değişti (2026-10-11)
            "INCIDENT_TRANSFER",
            "INCIDENT_UPDATE",
            "INCIDENTS_EXPORT",           // Olaylar konsolu dışa aktarımı (CSV / JSON — süzgeç + satır sayısı; 2026-11-13)
            "ISSUE_REPORT",
            "ISSUE_REPORT_COMMENT",
            "ISSUE_REPORT_REOPEN",
            "K6_COMPAT_SCAN_CANCEL",      // k6 uyumluluk taraması (gölge koşu) iptal edildi (2026-10-29)
            "K6_COMPAT_SCAN_START",       // k6 uyumluluk taraması başlatıldı — aday ikili tüm izlemeleri alarmsız koşar
            "K6_ENGINE_ROLLBACK",         // k6 motoru yedek ikiliye döndürüldü
            "K6_ENGINE_SETTINGS_NORMALIZE", // eski k6 ikili yolları (Yayın A) tek seferlik varsayılana döndü (2026-10-30, sistem)
            "K6_ENGINE_SETTINGS_SAVE",    // k6 motoru ayarları (yedek / aday yolu, GODEBUG, User-Agent, tarama dışı) kaydedildi
            "K6_ENGINE_SWITCH",           // aday k6 ikilisi etkin yapıldı (senaryo kontrolleri yeni sürümle koşar)
            "KEYWORD_DIAGNOSTICS_RUN",    // Keyword izlemesinde uçtan uca tanılama çalıştırıldı (2026-10-04)
            "LDAP_QUERY_USER",
            "LDAP_ROLE_MAPPING_PREVIEW",  // Ayarlar → LDAP: grup → rol eşlemesi "kim ne olacak" önizlemesi (2026-10-11)
            "LDAP_SETTINGS_SAVE",
            "LDAP_TEST",
            "LOGIN",
            "LOGIN_ANOMALY_ACK",
            "LOGIN_ANOMALY_ALERT",
            "LOGIN_ANOMALY_RESOLVED",
            "LOGIN_ANOMALY_SETTINGS_SAVE",
            "LOGIN_ANOMALY_TEST_EMAIL",
            "LOGIN_DISPUTED",
            "LOGIN_FAILED",
            "LOGIN_HELP_REPORT",
            "LOGIN_ISSUE_COMMENT",
            "LOGIN_ISSUE_PURGE",
            "LOGIN_ISSUE_STATUS_CHANGE",
            "LOGIN_METHODS_PUSH_TEST",      // Giriş Yöntemleri → push metni "kendime test gönder" (2026-10-03)
            "LOGIN_METHODS_SETTINGS_SAVE",  // Ayarlar → Giriş Yöntemleri (2026-10-02)
            // Kodla giriş (push / e-posta tek kullanımlık kod, 2026-10-02) — ayrıntıda KOD YOK
            "LOGIN_OTP_DELIVERY_FAILED",
            "LOGIN_OTP_EXPIRED",
            "LOGIN_OTP_LOCKED",
            "LOGIN_OTP_REQUESTED",
            "LOGIN_OTP_VERIFY_FAILED",
            "LOGOUT",
            "MAINTENANCE_CREATE",
            "MAINTENANCE_DELETE",
            "MAINTENANCE_PAUSE",
            "MAINTENANCE_QUICK",
            "MAINTENANCE_RESUME",
            "MAINTENANCE_UPDATE",
            "METRICS_EXPORT_ACCESS_DENIED", // /metrics/sitemonitor: eksik / yanlış taşıyıcı belirteç (IP başına 10 dk'da bir; 2026-10-18)
            "MONITOR_BULK_EDIT",   // izleme sayfası genişletilmiş toplu düzenleme — özet (satırlar ayrıca MONITOR_UPDATE; 2026-11-19)
            "MONITOR_CREATE",
            "MONITOR_CSV_EXPORT", // izleme CSV dışa aktarımı (2026-11-19) — yalnız sayılar
            "MONITOR_CSV_IMPORT", // izleme CSV içe aktarımı (2026-11-19, gerçek koşum) — yalnız sayılar, hücre değeri asla
            "MONITOR_DELETE",
            "MONITOR_DIAGNOSE",
            "MONITOR_GROUP_RENAME",
            "MONITOR_GUIDE_SAVE",
            "MONITOR_NOTE_ADD",
            "MONITOR_NOTE_DELETE",
            "MONITOR_NOTE_EDIT",
            "MONITOR_PAUSE_SCHEDULE", // süreli duraklatma planı kuruldu / kaldırıldı — İ2 §7, 2026-12-03 — devam MONITOR_UPDATE
            "MONITOR_RENEWAL_PLANNED",
            "MONITOR_RENEWAL_PLAN_CLEARED",
            "MONITOR_RESTORE",
            "MONITOR_TEST",
            "MONITOR_TRIGGER",
            "MONITOR_UPDATE",
            "MYDASH_TEAM_PUBLISH",     // Kişisel Panom: takım panosu yayınlandı / güncellendi (P-A, 2026-12-25)
            "MYDASH_TEAM_UNPUBLISH",   // Kişisel Panom: takım panosu yayından kaldırıldı (P-A, 2026-12-25)
            "NOC_CALL_LIST_UPDATE",
            "NOC_CALL_LOG_ADD",
            "NOC_CALL_LOG_DELETE",
            "NOC_CONFIG_UPDATE",
            "NOC_GROUP_CREATE",
            "NOC_GROUP_DELETE",
            "NOC_GROUP_TEST",
            "NOC_GROUP_UPDATE",
            "NOC_MONITOR_BULK",
            "NOC_MONITOR_UPDATE",
            "NOC_TEAMS_UPDATE",
            "ONCALL_OVERRIDE_ADD",        // nöbet yer değiştirmesi eklendi (2026-10-11)
            "ONCALL_OVERRIDE_DELETE",     // nöbet yer değiştirmesi silindi (2026-10-11)
            "ONCALL_SCHEDULE_SAVE",       // takım nöbet çizelgesi kaydedildi (2026-10-11)
            // Nöbet rutinleri (2026-11-26) — kategori RAPOR (ONCALL_ → TAKIM kuralından ÖNCE). İşaret / not / sorun gibi
            // gündelik değişiklikler denetime yazılmaz (alanın kendi geçmişi oncall_routine_events'e yazılır).
            "ONCALL_ROUTINE_TEMPLATE_SAVE",       // rutin şablonu kaydedildi (sürüm + sayılar; başlık / adres YOK)
            "ONCALL_ROUTINE_SETTINGS_SAVE",       // takım rutin ayarları (önce → sonra farkı)
            "ONCALL_ROUTINE_DAY_COMPLETE",        // gün tamamlandı (sayılar, geç mi, sıra)
            "ONCALL_ROUTINE_DAY_REOPEN",          // tamamlanmış gün yeniden açıldı
            "ONCALL_ROUTINE_TAKEOVER",            // rutin sorumluluğu devralındı (alarm çizelgesi değişmez)
            "ONCALL_ROUTINE_TAKEOVER_CLEAR",      // devralma kaldırıldı
            "ONCALL_ROUTINE_HANDOVER_ACK",        // nöbet devri okundu olarak işaretlendi
            "ONCALL_ROUTINE_PROBLEM_DELETE",      // sorun kaydı silindi
            "ONCALL_ROUTINE_INCIDENT_LINK",       // sorun bir olay kaydına bağlandı / bağ kaldırıldı
            "ONCALL_ROUTINE_PROBLEM_LINK",        // sorun bir izlemeye / alarma bağlandı / bağ kaldırıldı
            "ONCALL_ROUTINE_EXPORT",              // rutin geçmişi dışa aktarıldı (aralık + satır sayıları)
            "ONCALL_ROUTINE_ADMIN_SETTINGS_SAVE", // modül görünürlüğü / yönetici bildirim anahtarları (anahtar adları)
            "ONCALL_ROUTINE_DELETE",              // rutin silindi (yumuşak; şablon sürümü, etkin görev sayısı)
            "ONCALL_ROUTINE_RESTORE",             // silinmiş rutin geri getirildi
            "ONCALL_ROUTINE_START_FRESH",         // silinmiş rutinde sıfırdan başlandı (boş şablon yeni sürüm)
            "ONCALL_ROUTINE_PURGE",               // silinmiş rutin kalıcı silindi (tablo başına satır sayıları)
            "ONCALL_ROUTINE_AUDIT_REPORT",        // denetim izi PDF'i üretildi (aralık, rapor no, satır sayıları, dosya özeti)
            "ONCALL_ROUTINE_REPORT_VERIFY",       // denetim izi PDF'i doğrulandı (sonuç, girdi türü)
            "ONCALL_ROUTINE_REPORT_SETTINGS_SAVE", // aylık uyum raporu ayarı (önce → sonra)
            "PQC_BULK_SCAN_START", // kuantum geçişi toplu tarama başlatıldı (sayılar; 2026-12-11)
            "PQC_WATCH_ADD",       // tedarikçi listesine ana bilgisayar eklendi
            "PQC_WATCH_UPDATE",    // tedarikçi kaydı değişti (vekil / not)
            "PQC_WATCH_DELETE",    // tedarikçi kaydı silindi
            "PQC_CBOM_EXPORT",     // kuantum geçişi CBOM'u (CycloneDX) dışa aktarıldı (yalnız sayılar; 2026-12-12)
            "PQC_WEEKLY_SETTINGS_SAVE", // kuantum haftalık takım özeti ayarı değişti (paket G1, 2026-12-12)
            "PQC_VENDOR_UPDATE",   // tedarikçi takibi talebi kaydedildi (alan adı, durum, değişen alan adları; 2026-12-12)
            "PQC_EXCEPTION_CREATE", // kuantum risk istisnası açıldı (alan adı, takım, bitiş günü; paket K-D, 2026-12-24)
            "PQC_EXCEPTION_UPDATE", // kuantum risk istisnası değişti (değişen alan adları; gerekçe metni yazılmaz)
            "PQC_EXCEPTION_DELETE", // kuantum risk istisnası kaldırıldı
            "PQC_SSH_CHECK",       // port 22 izlemesinde SSH kuantum denetimi istendi (ana bilgisayar + port; paket K-B, 2026-12-24)
            "REMINDER_CREATE",   // hatırlatmalar (2026-12-11)
            "REMINDER_UPDATE",   // hatırlatmalar (2026-12-11)
            "REMINDER_DELETE",   // hatırlatmalar (2026-12-11)
            "REMINDER_COMPLETE",   // hatırlatmalar (2026-12-11)
            "REMINDER_REOPEN",   // hatırlatmalar (2026-12-11)
            "REMINDER_VALIDITY",   // hatırlatmalar (2026-12-11)
            "REMINDER_LIST_CREATE",   // hatırlatmalar (2026-12-11)
            "REMINDER_LIST_UPDATE",   // hatırlatmalar (2026-12-11)
            "REMINDER_LIST_DELETE",   // hatırlatmalar (2026-12-11)
            "REMINDER_IMAGE_ADD",   // hatırlatmalar (2026-12-11)
            "REMINDER_IMAGE_DELETE",   // hatırlatmalar (2026-12-11)
            "YEAR_REVIEW_TEXT_SAVE",   // yıl özeti metinleri (2026-12-31)
            "YEAR_REVIEW_RECOMPUTE",   // yıl özeti yeniden hesaplandı (2026-12-31)
            "YEAR_REVIEW_EML_EXPORT",   // yıl özeti e-postası .eml indirildi (2026-12-31)
            "YEAR_REVIEW_TEST_MAIL",   // yıl özeti kendine test postası (2026-12-31)
            "TEAM_ACCESS_GRANT_CREATE",   // takım erişim paylaşımı eklendi (2026-10-12)
            "TEAM_ACCESS_GRANT_DELETE",   // takım erişim paylaşımı kaldırıldı (2026-10-12)
            "TEAM_ACCESS_GRANT_UPDATE",   // takım erişim paylaşımı değişti (2026-10-12)
            "NOTIFICATION_GROUP_CREATE",
            "NOTIFICATION_GROUP_DEFAULT",
            "NOTIFICATION_GROUP_DELETE",
            "NOTIFICATION_GROUP_REASSIGN",
            "NOTIFICATION_GROUP_TEST",    // bildirim grubuna test postası (adres sayıları + sonuç sınıfları; Y2, 2026-12-03)
            "NOTIFICATION_GROUP_UPDATE",
            "NOTIFICATION_GROUP_WEBHOOK_SAVE",   // grubun Teams / Slack kanalı eklendi / değişti / kaldırıldı (İ3 §9, 2026-12-03)
            "PAGE_DIAGNOSTICS_RUN",       // Sayfa Bütünlüğü izlemesinde uçtan uca tanılama çalıştırıldı (2026-10-05)
            "PAGE_RESOURCE_BUDGET_SAVE",  // Sayfa Bütünlüğü izlemesinin kaynak analizi bütçesi kaydedildi (2026-11, F1)
            "PAGE_RESOURCE_IMAGE_DOWNLOAD", // kaynak analizinin bulduğu bir görsel sunucu üzerinden indirildi (2026-11-14)
            "PAGE_RESOURCE_SCAN_CANCEL",  // Sayfa Bütünlüğü izlemesinde çalışan kaynak analizi iptal edildi (2026-11)
            "PAGE_RESOURCE_SCAN_RUN",     // Sayfa Bütünlüğü izlemesinde kaynak analizi başlatıldı (2026-10-31)
            "PAGESPEED_DIAGNOSTICS_RUN",  // Sayfa Hızı izlemesinde uçtan uca tanılama çalıştırıldı (2026-10-05)
            "PERMISSION_RESET",
            "PERMISSION_UPDATE",
            "PING_DIAGNOSTICS_RUN",       // Ping izlemesinde uçtan uca tanılama çalıştırıldı (2026-10-05)
            "PLATFORM_CREATE",
            "PLATFORM_DELETE",
            "PLATFORM_UPDATE",
            "PRIVILEGED_ACCESS_EXPORT",   // Ayrıcalıklı erişim panosu CSV / JSON dışa aktarıldı (satır sayısı; Y2, 2026-12-03)
            "PORT_DIAGNOSTICS_RUN",       // Port izlemesinde uçtan uca tanılama çalıştırıldı (2026-10-05)
            "PUSH_PREFS_UPDATE",          // kişi push tercihlerini (seviye / aileler / dil) değiştirdi (2026-10-04)
            "PUSH_SELF_TEST",             // kişi kendine test push'u gönderdi (2026-10-04)
            "PUSH_SNOOZE",                // kişi push'u susturdu / susturmayı kaldırdı (2026-10-04)
            "PUSH_SNOOZE_CLEAR",          // yönetici kişinin push susturmasını kaldırdı (2026-10-04)
            "REMEMBER_TOKEN_REVOKE",
            "RETENTION_APPROVAL_SAVE",
            "RETENTION_DRY_RUN",
            "RETENTION_HOLD_ACTIVE",
            "RETENTION_POLICY_CHANGE",
            "RETENTION_ROLLUP_BACKFILL",
            "RETENTION_RUN_MANUAL",
            "RETENTION_SETTINGS_SAVE",
            "RETENTION_SETTINGS_SHORTENED",
            "SCHEDULER_LOCK_RELEASE",
            "WATCHDOG_EVALUATE",          // kendi kendini izleme elle değerlendirildi (2026-10-11)
            "WATCHDOG_TEST",              // kendi kendini izleme test bildirimi (2026-10-11)
            "SCHEDULER_RUN",
            "SCHEMA_PATCH",
            "SCRIPTED_DRAFT_DELETE",
            "SCRIPTED_DRAFT_SAVE",
            "SCRIPTED_SECRET_REVEAL",     // sentetik izlemenin gizli env değeri yöneticiye gösterildi (2026-10-19) — değer YOK
            "SECRET_DECRYPT",
            "SECRET_REENCRYPT",           // gizli anahtar döndürme: önceki anahtardaki değerler yeniden şifrelendi (2026-10-11)
            "SELF_PASSWORD_CHANGE",
            "SESSION_ENDED_INACTIVE",     // pasife alınan hesabın canlı oturumu kesildi (2026-10-02)
            "SESSION_ENDED_MAINTENANCE",  // sistem bakımı başladı — global yönetici olmayan oturum kesildi (2026-10-02)
            "SESSION_ENDED_USERNAME_PREFIX", // kullanıcı adı ön eki kuralına uymayan hesabın canlı oturumu kesildi (2026-10-21)
            "SESSION_REVOKE_ALL",
            "SESSION_TERMINATE",
            "SMTP_RESEND",
            "SMTP_SETTINGS_SAVE",
            "SMTP_TEST",
            "SMTP_TEST_EMAIL",
            "SQL_CANCEL",                 // SQL Playground: çalışan sorguyu durdurma (2026-11-13)
            "SQL_EXECUTE",
            "SQL_EXPLAIN",                // SQL Playground: sorgu planı (2026-11-13)
            "SQL_EXPORT",                 // SQL Playground: büyük dışa aktarım (2026-11-13)
            "SQL_SAVED_QUERY_CREATE",     // SQL Playground kayıtlı sorgular (2026-11-13)
            "SQL_SAVED_QUERY_DELETE",
            "SQL_SAVED_QUERY_UPDATE",
            "STORM_SETTINGS_SAVE",
            "SYSTEM_DELETED_RECORDS_PURGE",   // eski çöp kutusunun tek seferlik kalıcı temizliği (2026-10-07, DeletedRecordsPurge)
            "SYSTEM_DEPLOYMENT_BACKFILL",
            "SYSTEM_DERIVED_ORPHAN_CLEANUP",  // envanter kaydı olmayan türev Port/DNS kalıntıları (2026-11-19, tek seferlik)
            "SYSTEM_DEPLOYMENT_DELETE",
            "SYSTEM_DEPLOYMENT_EXPORT",
            "SYSTEM_DEPLOYMENT_MANUAL",
            // Sistem Bakım Modu (2026-10-02): planla / hemen bakıma al / düzenle / uzat / hemen bitir / iptal + sistemin
            // başlangıç-bitiş kayıtları ve duyuru/düzeltme e-postası
            "SYSTEM_MAINTENANCE_CANCELLED",
            "SYSTEM_MAINTENANCE_ENDED",
            "SYSTEM_MAINTENANCE_END_NOW",
            "SYSTEM_MAINTENANCE_EXTENDED",
            "SYSTEM_MAINTENANCE_MAIL",
            "SYSTEM_MAINTENANCE_SCHEDULED",
            "SYSTEM_MAINTENANCE_STARTED",
            "SYSTEM_MAINTENANCE_START_NOW",
            "SYSTEM_MAINTENANCE_UPDATED",
            "SYSTEM_SHUTDOWN",
            "SYSTEM_STARTUP",
            "TEAM_CREATE",
            "TEAM_LDAP_RESYNC",           // takım üyelerini AD'den yeniden eşitle (2026-09-26)
            "TEAM_MOVE_ASSETS",
            "TEAM_MEMBER_ADD",
            "TEAM_MEMBER_REMOVE",
            "TEAM_DELETE",
            "TEAM_GUIDE_SAVE",            // takım × izleme ailesi çalışma kılavuzu kaydedildi / silindi (İ3 §13, 2026-12-03) — metin yok
            "TEAM_UPDATE",
            "TEAM_EMAIL_TEST",            // takım e-posta adresine test postası (Y2, 2026-12-03)
            "TEAM_BULK_UPDATE",
            "TEAM_WEEKLY_NOTIFICATIONS",
            "TECH_ERROR_CHANNEL_CREATE",  // kanal teknik hata raporu: kanal açıldı (2026-10-13)
            "TECH_ERROR_CHANNEL_DELETE",  // kanal + raporları kalıcı silindi
            "TECH_ERROR_CHANNEL_NOTE_IMAGE_ADD",    // kanal notuna görsel yüklendi (kimlik + boyut; bayt / ad yok — 2026-11-20)
            "TECH_ERROR_CHANNEL_NOTE_IMAGE_DELETE", // kanal notunun kullanılmayan görseli silindi
            "TECH_ERROR_CHANNEL_NOTE_SAVE",         // kanal notu kaydedildi (sürüm + karakter / görsel sayısı; metin ASLA)
            "TECH_ERROR_CHANNEL_REORDER", // takımın kanal sırası tek istekte (önceki / yeni dizilim; R14, 2026-10-17)
            "TECH_ERROR_CHANNEL_UPDATE",  // kanal adı / açıklaması / aktifliği
            "TECH_ERROR_REPORT_CREATE",   // ay raporu açıldı
            "TECH_ERROR_REPORT_DELETE",
            "TECH_ERROR_REPORT_EXPORT",   // salt okunur değer dışa aktarımı (BI; JSON / CSV — süzgeç + satır sayısı; E23, 2026-10-18)
            "TECH_ERROR_REPORT_SEND",     // PDF takımın e-posta adresine gönderildi (sonuç detayda)
            "TECH_ERROR_REPORT_TEST_MAIL", // önizlenen posta yalnız çağıranın kendisine (test, R13 — 2026-10-17); rapor gönderilmiş olmaz
            "TECH_ERROR_REPORT_UPDATE",   // değer kaydı, görsel ekle/kaldır, şablonun son hâlini uygula
            "TECH_ERROR_TEMPLATE_SAVE",   // kanal şablonu kaydedildi
            "TECH_ERROR_TEAM_TEMPLATE_CREATE", // takım şablon kütüphanesine şablon eklendi (2026-10-18, D17)
            "TECH_ERROR_TEAM_TEMPLATE_UPDATE", // kütüphane şablonu: ad / şablon / takım varsayılanı değişti
            "TECH_ERROR_TEAM_TEMPLATE_DELETE", // kütüphane şablonu silindi (kanallar kendi kopyalarını korur)
            "TECH_ERROR_REPORT_APPROVAL_REQUEST", // PO onayına gönderildi (2026-10-17, S6)
            "TECH_ERROR_REPORT_APPROVE",  // PO onayladı → yöneticilere gönderim (via=app | email_token)
            "TECH_ERROR_REPORT_REJECT",   // PO reddetti (not)
            "TECH_ERROR_REVIEW_NOTE_ADD",     // PO onay beklerken bölüme / alana not düştü (taslak; UX paket B, 2026-12-25)
            "TECH_ERROR_REVIEW_NOTE_DELETE",  // PO kendi taslak notunu sildi
            "TECH_ERROR_REVIEW_NOTE_RESOLVE", // takım gönderilmiş bölüm notunu çözüldü işaretledi
            "TECH_ERROR_APPROVAL_LINK_DENIED", // onay bağlantısı geçersiz / süresi dolmuş / bakım
            "TECH_ERROR_APPROVAL_LINK_NOT_NEEDED", // onay bağlantısı açıldı ama kanalın onay akışı kaldırılmış (nötr bilgi, 2026-10-18)
            "TECH_ERROR_SETTINGS_SAVE",   // modül görünürlüğü (takım listesi) kaydedildi
            "TEMPLATE_CREATE",
            "TEMPLATE_DELETE",
            "TEMPLATE_DEMOTE",
            "TEMPLATE_PROMOTE",
            "TEMPLATE_UPDATE",
            "THEME_SETTINGS_SAVE",        // Ayarlar → Görünüm → Temalar: açık temalar + varsayılan (2026-10-05)
            "THRESHOLD_CREATE",
            "THRESHOLD_UPDATE",
            "THRESHOLD_DELETE",
            "TOUR_COMPLETED",
            "TOUR_DISMISSED",
            "USER_CREATE",
            "USER_DELETE",
            "USER_AD_SYNC_DEACTIVATE",    // gece AD eşitlemesi: AD'de kapalı / bulunamayan / süresi dolmuş hesabı pasife aldı (sistem; Y2)
            "USER_AD_SYNC_ABORT",         // gece AD eşitlemesi eşik aşıldığı için durdu — hiçbir hesap değişmedi (sistem; Y2)
            "USER_AD_SYNC_RUN",           // yönetici gece AD eşitlemesini elle başlattı (Y2)
            "USER_ONCALL_REMINDER_SAVE",  // kişisel nöbet başlangıç hatırlatması tercihi (İ3 §12, 2026-12-03)
            "USER_MYDASH_MAIL_SAVE",      // Kişisel Panom sabah özeti aboneliği (P-D, 2026-12-25)
            "USER_FIELD_UNLOCK",          // global yönetici: LDAP alan kilidini kaldır (2026-09-30)
            "USER_LDAP_RESYNC",           // yönetici: kullanıcıyı AD'den yeniden eşitle (2026-09-26)
            "USER_PROVISION_FROM_AD",     // yönetici: AD'den kullanıcı çek (giriş olmadan ekle, 2026-11-11)
            "USER_LDAP_SYNC",             // giriş/müdür provizyonunda LDAP kaynaklı üyelik/müdür değişikliği (2026-09-26)
            "USER_ORG_ROLE_UNLOCK",
            "USER_ROLE_FROM_AD",          // LDAP grup → rol eşlemesi giriş/eşitlemede sistem rolünü değiştirdi (2026-10-11)
            "USER_PASSWORD_AUTO_RESET",
            "USER_PREFERENCES_UPDATE",    // kişi favorilerini / açılış sekmesini / kayıtlı görünümlerini değiştirdi (2026-10-02)
            "USER_PUSH_EXPORT",
            "USER_PUSH_OPT_OUT",
            "USER_PUSH_QUIET_HOURS",      // kişi kendi push sessiz saatini kaydetti/kaldırdı (2026-10-01)
            "USER_PUSH_REQUEUE",
            "USER_PUSH_SCOPES",
            "USER_PUSH_SETTINGS",
            "USER_PUSH_TEST",
            "USER_ROLE_UNLOCK",
            "USER_TEAM_UNLOCK",
            "USER_TOUR_RESET",
            "USER_UNLOCK",
            "USER_UPDATE",
            "USER_BULK_UPDATE",
            "USER_BULK_DEACTIVATE",       // global yönetici: sistem geneli toplu pasife alma (2026-10-02)
            "USER_BULK_DEACTIVATE_UNDO",  // global yönetici: toplu pasife almayı geri aldı (2026-10-02)
            "WEAK_ALGO_EXCEPTION_CLEAR",
            "WEAK_ALGO_EXCEPTION_SET",
            "WEAK_ALGO_EXPORT",
            "WEAK_ALGO_NOTIFY",
            "WEEKLY_AVAILABILITY_RUN",
            "WEEKLY_AVAILABILITY_TEST",
            "WEEKLY_AVAILABILITY_TOGGLE",
            "WEEKLY_REPORT_APPROVE",
            "WEEKLY_REPORT_ACCESS",
            "WEEKLY_REPORT_COMMENT",
            "WEEKLY_REPORT_CREATE",
            "WEEKLY_REPORT_DELETE",
            "WEEKLY_REPORT_IMAGE_ADD",
            "WEEKLY_REPORT_IMAGE_DELETE",
            "WEEKLY_REPORT_LINK_DENIED",  // onay bağlantısının sahibi pasif hesap → reddedildi (2026-10-02)
            "WEEKLY_REPORT_REJECT",
            "WEEKLY_REPORT_REMINDER_TRIGGER",
            "WEEKLY_REPORT_REOPEN",
            "WEEKLY_REPORT_RESEND",
            "WEEKLY_REPORT_SAVE",
            "WEEKLY_REPORT_SUBMIT",
            "WEEKLY_REPORT_TRANSFER",
            "WEEKLY_REPORT_WITHDRAW"   // onaydan geri çekme (2026-11-26, P3)
    );

    private static final Set<String> TYPE_SET = Set.copyOf(TYPES);

    /** Katalogda mı (kapı testi ve arayüz yedeği için). */
    public static boolean contains(String type) {
        return type != null && TYPE_SET.contains(type);
    }

    /**
     * Tür → kategori. Bilinmeyen tür {@link #SYSTEM}'e değil {@code "OTHER"}'a düşer: bilinmeyeni
     * bilinen bir kovaya koymak, katalogdan düşmüş bir türü fark etmeyi imkânsızlaştırırdı.
     */
    public static String categoryOf(String type) {
        if (type == null || type.isBlank()) return "OTHER";
        String t = type.toUpperCase(java.util.Locale.ROOT);

        // Güvenlik reddi her şeyden önce gelir: "*_DENIED" bir izleme olayı değil, bir yetki olayıdır.
        if (t.equals("ACCESS_DENIED") || t.equals("AUTH_REQUIRED") || t.endsWith("_DENIED")) return SECURITY;
        if (t.equals("SECRET_DECRYPT") || t.equals("SECRET_REENCRYPT")) return SECURITY;
        // Gizli env değerinin gösterilmesi (2026-10-19) bir izleme düzenlemesi değil, sır erişimidir — SCRIPTED_DRAFT
        // kuralından ÖNCE (denetçi onu "Güvenlik" grubunda arar)
        if (t.equals("SCRIPTED_SECRET_REVEAL")) return SECURITY;
        if (t.equals("HEARTBEAT_KEY_REVEAL")) return SECURITY;   // bir sırrın açılması — güvenlik izi (2026-12-25)

        if (t.startsWith("LOGIN") || t.equals("LOGOUT") || t.equals("ACCOUNT_LOCKED")
                || t.startsWith("SESSION_") || t.startsWith("REMEMBER_TOKEN")
                || t.equals("SELF_PASSWORD_CHANGE")) return AUTH;

        // Alarm akışı IP engeli (2026-10-31) bir kendini koruma / güvenlik olayıdır — denetçi Güvenlik grubunda arar.
        if (t.equals("ALARM_FEED_IP_BLOCKED") || t.equals("ALARM_FEED_IP_UNBLOCKED")) return SECURITY;
        // Alarm akışı (2026-10-30) bir dış ENTEGRASYONDUR — _DENIED (Güvenlik) kuralından SONRA, _EXPORT / SETTINGS'ten ÖNCE.
        if (t.startsWith("ALARM_FEED_")) return INTEGRATION;

        if (t.startsWith("PERMISSION_")) return PERMISSION;
        if (t.startsWith("TOUR_")) return USER;                     // ürün turu: kişinin kendi tercihi
        if (t.startsWith("USER_PUSH_")) return INTEGRATION;          // USER_* ten ÖNCE
        if (t.startsWith("PUSH_")) return INTEGRATION;               // kişisel push tercihleri / susturma / test (2026-10-04)
        if (t.startsWith("USER_")) return USER;
        if (t.startsWith("TEAM_")) return TEAM;
        // 7/24 İzleme Ekibi (2026-09-27): izleme başına aç/kapa bir İZLEME düzenlemesidir, arama listesi TAKIM
        // yönetimidir; gruplar/yapılandırma bildirim ENTEGRASYONUdur (NOTIFICATION_GROUP_* ile aynı yer).
        if (t.startsWith("NOC_MONITOR_")) return MONITOR;
        if (t.startsWith("NOC_CALL_LIST")) return TEAM;
        if (t.startsWith("PQC_")) return CERTIFICATE;               // kuantum geçişi toplu tarama / tedarikçi listesi (2026-12-11)
        if (t.startsWith("REMINDER_")) return REPORT;               // hatırlatmalar (2026-12-11)
        if (t.startsWith("YEAR_REVIEW_")) return REPORT;            // yıl özeti (2026-12-31) — _EXPORT kuralından ÖNCE
        if (t.startsWith("ONCALL_ROUTINE_")) return REPORT;         // nöbet rutinleri (2026-11-26) — ONCALL_'dan ÖNCE
        if (t.startsWith("ONCALL_")) return TEAM;                   // nöbet çizelgesi (2026-10-11) — takım düzeni
        // Alarm iletimi (2026-11-05) — erişim paylaşımı (TEAM_ACCESS_GRANT_*) ile aynı kova; ALERT_ (olay) kuralından ÖNCE
        if (t.startsWith("ALERT_FORWARD_")) return TEAM;
        if (t.startsWith("MYDASH_TEAM_")) return TEAM;               // takım panosu yayını (P-A, 2026-12-25)
        if (t.startsWith("NOC_CALL_LOG")) return INCIDENT;          // uyarı üzerinden arama kaydı (ALERT_* ile aynı yer)
        // 7/24 izleme ekibi takımları (2026-10-04): kimin TÜM izlemeleri göreceğini belirler — erişim/yetki değişikliği
        if (t.equals("NOC_TEAMS_UPDATE")) return PERMISSION;
        if (t.startsWith("NOC_")) return INTEGRATION;

        if (t.startsWith("CERT_INVENTORY_REPORT")) return REPORT;    // CERT_* ten ÖNCE
        if (t.startsWith("EXECUTIVE_SUMMARY")) return REPORT;        // _EXPORT / SETTINGS kurallarından ÖNCE
        if (t.startsWith("WEEKLY_")) return REPORT;
        if (t.startsWith("TECH_ERROR_")) return REPORT;             // kanal teknik hata raporu (2026-10-13) — TEMPLATE_ / SETTINGS'ten ÖNCE
        if (t.startsWith("WEAK_ALGO_")) return CERTIFICATE;         // _EXPORT sonekinden ÖNCE: sertifika raporu
        if (t.startsWith("CRYPTO_INVENTORY")) return CERTIFICATE;   // kripto envanteri (2026-10-10) — Zayıf Algoritma ile aynı kova

        if (t.startsWith("MAINTENANCE_")) return MAINTENANCE;
        // Sistem Bakım Modu (2026-10-02) — SYSTEM_* kuralından ÖNCE: denetçi "Bakım" grubunda arar (hedef bakım
        // pencereleriyle aynı kova; tür adı ikisini ayırır).
        if (t.startsWith("SYSTEM_MAINTENANCE")) return MAINTENANCE;
        // HTTP uçtan uca tanılaması (2026-10-02) bir İZLEME eylemidir — DIAGNOSTICS_* (sertifika/alan adı tanılaması) değil.
        if (t.startsWith("HTTP_DIAGNOSTICS")) return MONITOR;
        if (t.startsWith("KEYWORD_DIAGNOSTICS")) return MONITOR;   // keyword uçtan uca tanılaması (2026-10-04) — aynı kural
        // ping / port / DNS uçtan uca tanılaması (2026-10-05) — aynı kural (DNS_ önekinin genel kuralı yok, yine de açıkça)
        if (t.startsWith("PING_DIAGNOSTICS") || t.startsWith("PORT_DIAGNOSTICS") || t.startsWith("DNS_DIAGNOSTICS")) return MONITOR;
        // Sayfa Bütünlüğü / Sayfa Hızı uçtan uca tanılaması (2026-10-05) — aynı kural
        if (t.startsWith("PAGE_DIAGNOSTICS") || t.startsWith("PAGESPEED_DIAGNOSTICS")) return MONITOR;
        // Veritabanı sorgu izlemesi (2026-10-31): takım bağlantıları ve sorgu şablonları izleme yapılandırmasıdır — aynı kova
        if (t.startsWith("DBQUERY_")) return MONITOR;
        // Nabız izleme (2026-11-26): sinyal anahtarı üretme / yenileme / eskiyi kapatma bir izleme yapılandırmasıdır — aynı kova
        if (t.startsWith("HEARTBEAT_")) return MONITOR;
        // Sayfa Bütünlüğü kaynak analizi (2026-10-31) — izleme üzerinde kullanıcının istediği ölçüm, aynı kova; bütçesi
        // (2026-11, F1) izleme yapılandırmasıdır — aynı kova
        if (t.startsWith("PAGE_RESOURCE_")) return MONITOR;
        if (t.startsWith("MONITOR_") || t.startsWith("THRESHOLD_")
                || t.startsWith("SCRIPTED_DRAFT")) return MONITOR;
        if (t.startsWith("CERT_") || t.startsWith("DOMAIN_") || t.startsWith("DIAGNOSTICS_")) return CERTIFICATE;
        if (t.startsWith("INCIDENT_") || t.startsWith("ALERT_")) return INCIDENT;

        if (t.startsWith("CA_")) return INTEGRATION;
        if (t.startsWith("GRAFANA_")) return INTEGRATION;            // Grafana panosu (2026-10-18) — _EXPORT / SETTINGS kurallarından ÖNCE
        if (t.startsWith("SMTP_") || t.startsWith("LDAP_") || t.startsWith("NOTIFICATION_GROUP_")
                || t.startsWith("CONTACT_")) return INTEGRATION;

        // Zincirin yeniden başlatılması bir SİSTEM olayıdır (arayüz auditFormat.eventClass da ev-system der) — AUDIT_ → DATA'dan ÖNCE
        if (t.equals("AUDIT_CHAIN_RESTART")) return SYSTEM;
        if (t.startsWith("AUDIT_") || t.startsWith("SQL_") || t.endsWith("_EXPORT")
                || t.startsWith("RETENTION_")) return DATA;

        // k6 motoru (2026-10-29): bütün senaryo izlemelerinin motorunu değiştiren platform işlemi — SETTINGS sonekinden ÖNCE
        if (t.startsWith("K6_")) return SYSTEM;
        // Veritabanı sağlık analizi (2026-11-13) — platform işlemi; kapasite kaydı (DB_CAPACITY_SETTINGS_SAVE) SETTINGS kuralına düşer
        if (t.startsWith("DB_HEALTH_")) return SYSTEM;
        if (t.startsWith("SYSTEM_") || t.startsWith("SCHEDULER_") || t.startsWith("WATCHDOG_") || t.equals("SCHEMA_PATCH")
                || t.equals("CLIENT_ERROR_REPORT") || t.startsWith("ISSUE_REPORT")) return SYSTEM;

        // Kurum tatil takvimi (2026-10-31) — platform ayarı (izlemelerin "tatillerde çalışma" seçeneği okur)
        if (t.startsWith("HOLIDAY_")) return SETTINGS;
        // Kalan her şey bir AYAR yüzeyidir (settings/branding/storm/guide-link/template…).
        if (t.startsWith("GENERAL_") || t.startsWith("BRANDING_") || t.startsWith("STORM_")
                || t.startsWith("GUIDE_LINK_") || t.startsWith("TEMPLATE_") || t.startsWith("PLATFORM_")
                || t.contains("SETTINGS")) return SETTINGS;

        return "OTHER";
    }

    /** Katalogun tamamı, kategori bilgisiyle (arayüz filtresi bunu okur). */
    public static List<Event> all() {
        return TYPES.stream().map(t -> new Event(t, categoryOf(t))).toList();
    }
}
