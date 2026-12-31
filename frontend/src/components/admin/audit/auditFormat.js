/**
 * Denetim kaydı biçimlendirme kuralları — SAF fonksiyonlar (React yok, DOM yok).
 *
 * <p>Saf olması bilinçli: etiket sözlüğü, sınıf eşlemesi ve ayrıntı ayrıştırması render
 * edilmeden test edilebilsin. Ekran bileşenleri bunları yalnız çağırır.
 */
import { agoText } from '../../../utils/relativeTime.js'

/**
 * Olay türü → renk sınıfı.
 *
 * <p>Eski eşleme yalnız SONEKE bakıyordu (create/update/delete/login/logout) ve kategori
 * boyutu yoktu: {@code ACCESS_DENIED} nötr `ev-other`'a düşüyordu, yani ENGELLENEN bir erişim
 * ekranda sıradan bir olay gibi görünüyordu. Kural listesi SIRALIDIR — özel olan önce.
 */
export function eventClass(et) {
  if (!et) return 'ev-other'
  const t = String(et).toUpperCase()

  if (t === 'ACCESS_DENIED' || t === 'AUTH_REQUIRED' || t.endsWith('_DENIED')) return 'ev-denied'
  if (t === 'LOGIN') return 'ev-login'
  if (t === 'LOGIN_FAILED' || t === 'ACCOUNT_LOCKED') return 'ev-failed'
  // Kodla giriş hataları (2026-10-02): teslim edilemedi / yanlış kod / süre doldu / kilit — başarısız giriş tonu
  if (t.startsWith('LOGIN_OTP_') && t !== 'LOGIN_OTP_REQUESTED') return 'ev-failed'
  if (t === 'LOGOUT') return 'ev-logout'
  if (t === 'MONITOR_TEST' || t.endsWith('_TEST') || t.endsWith('_TEST_EMAIL')) return 'ev-test'
  if (t.endsWith('_EXPORT')) return 'ev-export'
  if (t.startsWith('SYSTEM_') || t.startsWith('SCHEDULER_') || t.startsWith('RETENTION_')
      || t === 'SCHEMA_PATCH' || t === 'AUDIT_REPLAY' || t === 'AUDIT_CHAIN_RESTART') return 'ev-system'
  if (t.endsWith('_DELETE') || t.endsWith('_PURGE')) return 'ev-delete'
  if (t.endsWith('_CREATE') || t.endsWith('_ADD')) return 'ev-create'
  if (t.endsWith('_EDIT') || t.endsWith('_UPDATE') || t.endsWith('_SAVE')) return 'ev-edit'
  return 'ev-other'
}

/**
 * Olay türünün sonundaki EYLEM eki → i18n anahtarı.
 *
 * <p>Sıra önemli: `_TEST_EMAIL` `_EMAIL`'den önce, `_BULK_DELETE` `_DELETE`'ten önce eşleşmeli.
 */
const VERB_SUFFIXES = [
  ['_TEST_EMAIL', 'audit.verbSuffix.testEmail'],
  ['_ACKNOWLEDGE', 'audit.verbSuffix.acknowledge'],
  ['_RENOTIFY', 'audit.verbSuffix.renotify'],
  ['_TRANSFER', 'audit.verbSuffix.transfer'],
  ['_APPROVE', 'audit.verbSuffix.approve'],
  ['_REJECT', 'audit.verbSuffix.reject'],
  ['_SUBMIT', 'audit.verbSuffix.submit'],
  ['_REOPEN', 'audit.verbSuffix.reopen'],
  ['_RESEND', 'audit.verbSuffix.resend'],
  ['_WITHDRAW', 'audit.verbSuffix.withdraw'],
  ['_REQUEUE', 'audit.verbSuffix.requeue'],
  ['_RESTORE', 'audit.verbSuffix.restore'],
  ['_RESOLVE', 'audit.verbSuffix.resolve'],
  ['_UNLOCK', 'audit.verbSuffix.unlock'],
  ['_EXPORT', 'audit.verbSuffix.export'],
  ['_TRIGGER', 'audit.verbSuffix.trigger'],
  ['_RELEASE', 'audit.verbSuffix.release'],
  ['_DECRYPT', 'audit.verbSuffix.decrypt'],
  ['_PURGE', 'audit.verbSuffix.purge'],
  ['_DELETE', 'audit.verbSuffix.delete'],
  ['_CREATE', 'audit.verbSuffix.create'],
  ['_UPDATE', 'audit.verbSuffix.update'],
  ['_CHANGE', 'audit.verbSuffix.update'],
  ['_EDIT', 'audit.verbSuffix.update'],
  ['_SAVE', 'audit.verbSuffix.save'],
  ['_RESET', 'audit.verbSuffix.reset'],
  ['_PAUSE', 'audit.verbSuffix.pause'],
  ['_RESUME', 'audit.verbSuffix.resume'],
  ['_REVOKE', 'audit.verbSuffix.revoke'],
  ['_DENIED', 'audit.verbSuffix.denied'],
  ['_REPORT', 'audit.verbSuffix.report'],
  ['_ADD', 'audit.verbSuffix.add'],
  ['_RUN', 'audit.verbSuffix.run'],
  ['_TEST', 'audit.verbSuffix.test'],
  // Fiil taşımayan ama "kaydedildi" anlamına gelen türler: USER_PUSH_SETTINGS, USER_PUSH_SCOPES,
  // CERT_INVENTORY_REPORT_SETTINGS… Bunlar olmadan kural devre dışı kalıp ham türe düşülüyordu.
  ['_SETTINGS', 'audit.verbSuffix.save'],
  ['_SCOPES', 'audit.verbSuffix.save'],
  ['_TOGGLE', 'audit.verbSuffix.toggle'],
  ['_PROMOTE', 'audit.verbSuffix.promote'],
  ['_DEMOTE', 'audit.verbSuffix.demote'],
  ['_DEFAULT', 'audit.verbSuffix.setDefault'],
  ['_REASSIGN', 'audit.verbSuffix.reassign'],
]

/** Olay türünün başındaki NESNE → i18n anahtarı (en uzun önek önce eşleşir). */
const NOUN_PREFIXES = [
  ['CERT_INVENTORY_REPORT', 'audit.noun.certInventoryReport'],
  // Veritabanı Sorgu İzleme (2026-10-31): bağlantı + şablon + tatil takvimi olayları nesne + eylem kuralıyla etiketlenir
  ['DBQUERY_CONNECTION', 'audit.noun.dbqueryConnection'],
  ['DBQUERY_TEMPLATE', 'audit.noun.dbqueryTemplate'],
  ['HEARTBEAT_KEY', 'audit.noun.heartbeatKey'],
  ['HOLIDAY_CALENDAR', 'audit.noun.holidayCalendar'],
  ['NOTIFICATION_GROUP', 'audit.noun.notificationGroup'],
  ['WEEKLY_AVAILABILITY', 'audit.noun.weeklyAvailability'],
  ['REMEMBER_TOKEN', 'audit.noun.rememberToken'],
  ['LOGIN_ANOMALY', 'audit.noun.loginAnomaly'],
  ['WEEKLY_REPORT', 'audit.noun.weeklyReport'],
  ['SCRIPTED_DRAFT', 'audit.noun.scriptedDraft'],
  ['LOGIN_ISSUE', 'audit.noun.loginIssue'],
  ['MAINTENANCE', 'audit.noun.maintenance'],
  ['DIAGNOSTICS', 'audit.noun.diagnostics'],
  ['PERMISSION', 'audit.noun.permission'],
  ['CLIENT_ERROR', 'audit.noun.clientError'],
  ['ALERT_BULK', 'audit.noun.alertBulk'],
  ['DOMAIN_BULK', 'audit.noun.domainBulk'],
  ['GUIDE_LINK', 'audit.noun.guideLink'],
  ['USER_PUSH', 'audit.noun.userPush'],
  ['THRESHOLD', 'audit.noun.threshold'],
  ['CERT_NOTE', 'audit.noun.certNote'],
  ['CERT_HEALTH', 'audit.noun.certHealth'],
  ['MONITOR_NOTE', 'audit.noun.monitorNote'],
  ['MONITOR_GUIDE', 'audit.noun.monitorGuide'],
  ['MONITOR_GROUP', 'audit.noun.monitorGroup'],
  ['CHANGE_LOG', 'audit.noun.changeLog'],
  ['INCIDENT', 'audit.noun.incident'],
  ['RETENTION', 'audit.noun.retention'],
  ['SCHEDULER', 'audit.noun.scheduler'],
  ['TEMPLATE', 'audit.noun.template'],
  ['BRANDING', 'audit.noun.branding'],
  ['SESSION', 'audit.noun.session'],
  ['CONTACT', 'audit.noun.contact'],
  ['MONITOR', 'audit.noun.monitor'],
  ['GENERAL', 'audit.noun.general'],
  ['DOMAIN', 'audit.noun.domain'],
  ['SYSTEM', 'audit.noun.system'],
  ['SECRET', 'audit.noun.secret'],
  ['STORM', 'audit.noun.storm'],
  ['AUDIT', 'audit.noun.audit'],
  ['ALERT', 'audit.noun.alert'],
  ['ISSUE', 'audit.noun.issue'],
  ['LOGIN', 'audit.noun.login'],
  ['TEAM', 'audit.noun.team'],
  ['USER', 'audit.noun.user'],
  ['LDAP', 'audit.noun.ldap'],
  ['SMTP', 'audit.noun.smtp'],
  ['CERT', 'audit.noun.cert'],
  ['SQL', 'audit.noun.sql'],
  ['CA', 'audit.noun.ca'],
]

/** Kurala uymayan / özel anlamlı türler — doğrudan sözlükten. */
const SPECIAL = {
  LOGIN: 'audit.ev.LOGIN',
  // Kişi yaşam döngüsü (Y2, 2026-12-03)
  USER_AD_SYNC_DEACTIVATE: 'audit.ev.USER_AD_SYNC_DEACTIVATE',
  USER_AD_SYNC_ABORT: 'audit.ev.USER_AD_SYNC_ABORT',
  USER_AD_SYNC_RUN: 'audit.ev.USER_AD_SYNC_RUN',
  PRIVILEGED_ACCESS_EXPORT: 'audit.ev.PRIVILEGED_ACCESS_EXPORT',
  TEAM_EMAIL_TEST: 'audit.ev.TEAM_EMAIL_TEST',
  NOTIFICATION_GROUP_TEST: 'audit.ev.NOTIFICATION_GROUP_TEST',
  LOGIN_FAILED: 'audit.ev.LOGIN_FAILED',
  LOGOUT: 'audit.ev.LOGOUT',
  ACCOUNT_LOCKED: 'audit.ev.ACCOUNT_LOCKED',
  ACCESS_DENIED: 'audit.ev.ACCESS_DENIED',
  AUTH_REQUIRED: 'audit.ev.AUTH_REQUIRED',
  SELF_PASSWORD_CHANGE: 'audit.ev.SELF_PASSWORD_CHANGE',
  SQL_EXECUTE: 'audit.ev.SQL_EXECUTE',
  SQL_CANCEL: 'audit.ev.SQL_CANCEL',   // SQL Playground zenginleştirmesi (2026-11-13)
  SQL_EXPLAIN: 'audit.ev.SQL_EXPLAIN',
  SQL_EXPORT: 'audit.ev.SQL_EXPORT',
  SQL_SAVED_QUERY_CREATE: 'audit.ev.SQL_SAVED_QUERY_CREATE',
  SQL_SAVED_QUERY_UPDATE: 'audit.ev.SQL_SAVED_QUERY_UPDATE',
  SQL_SAVED_QUERY_DELETE: 'audit.ev.SQL_SAVED_QUERY_DELETE',
  SCHEMA_PATCH: 'audit.ev.SCHEMA_PATCH',
  SECRET_REENCRYPT: 'audit.ev.SECRET_REENCRYPT',   // gizli anahtar döndürme (2026-10-11)
  SCRIPTED_SECRET_REVEAL: 'audit.ev.SCRIPTED_SECRET_REVEAL',   // sentetik izlemenin gizli env değeri gösterildi (2026-10-19)
  // Nabız izleme (2026-11-26): anahtar üretme / yenileme ve önceki anahtarı erken kapatma — '_ROTATE' eylem eki yok
  // Veritabanı bağlantı kimlik devresi (V-A, 2026-12-24) — '_OPEN' / '_CLOSE' eylem eki yok
  DBQUERY_CONNECTION_BREAKER_OPEN: 'audit.ev.DBQUERY_CONNECTION_BREAKER_OPEN',
  DBQUERY_CONNECTION_BREAKER_CLOSE: 'audit.ev.DBQUERY_CONNECTION_BREAKER_CLOSE',
  HEARTBEAT_KEY_ROTATE: 'audit.ev.HEARTBEAT_KEY_ROTATE',
  HEARTBEAT_KEY_PREVIOUS_REVOKE: 'audit.ev.HEARTBEAT_KEY_PREVIOUS_REVOKE',
  HEARTBEAT_KEY_REVEAL: 'audit.ev.HEARTBEAT_KEY_REVEAL',
  USER_PROVISION_FROM_AD: 'audit.ev.USER_PROVISION_FROM_AD',   // AD'den kullanıcı çekme (2026-11-11)
  WATCHDOG_EVALUATE: 'audit.ev.WATCHDOG_EVALUATE',   // kendi kendini izleme (2026-10-11)
  WATCHDOG_TEST: 'audit.ev.WATCHDOG_TEST',
  DB_HEALTH_ANALYSIS_RUN: 'audit.ev.DB_HEALTH_ANALYSIS_RUN',   // veritabanı büyümesi (2026-11-13)
  DB_CAPACITY_SETTINGS_SAVE: 'audit.ev.DB_CAPACITY_SETTINGS_SAVE',
  ONCALL_SCHEDULE_SAVE: 'audit.ev.ONCALL_SCHEDULE_SAVE',   // nöbet çizelgesi (2026-10-11)
  ONCALL_OVERRIDE_ADD: 'audit.ev.ONCALL_OVERRIDE_ADD',
  ONCALL_OVERRIDE_DELETE: 'audit.ev.ONCALL_OVERRIDE_DELETE',
  USER_ONCALL_REMINDER_SAVE: 'audit.ev.USER_ONCALL_REMINDER_SAVE',   // kişisel nöbet başlangıç hatırlatması (İ3 §12, 2026-12-03)
  USER_MYDASH_MAIL_SAVE: 'audit.ev.USER_MYDASH_MAIL_SAVE',   // Kişisel Panom sabah özeti aboneliği (P-D, 2026-12-25)
  TEAM_GUIDE_SAVE: 'audit.ev.TEAM_GUIDE_SAVE',   // takım × aile çalışma kılavuzu (İ3 §13, 2026-12-03)
  NOTIFICATION_GROUP_WEBHOOK_SAVE: 'audit.ev.NOTIFICATION_GROUP_WEBHOOK_SAVE',   // bildirim grubu Teams / Slack kanalı (İ3 §9, 2026-12-03)
  // Nöbet Rutinleri (2026-11-26) — "ONCALL_ROUTINE" nesne sözlüğünde yok; görev işaretleri / notlar denetime YAZILMAZ (alanın
  // kendi geçmişi), yalnız şablon, ayarlar, tamamlama / yeniden açma, devralma, devir onayı, sorun silme, olay bağlama, dışa aktarım
  ONCALL_ROUTINE_TEMPLATE_SAVE: 'audit.ev.ONCALL_ROUTINE_TEMPLATE_SAVE',
  ONCALL_ROUTINE_SETTINGS_SAVE: 'audit.ev.ONCALL_ROUTINE_SETTINGS_SAVE',
  ONCALL_ROUTINE_DAY_COMPLETE: 'audit.ev.ONCALL_ROUTINE_DAY_COMPLETE',
  ONCALL_ROUTINE_DAY_REOPEN: 'audit.ev.ONCALL_ROUTINE_DAY_REOPEN',
  ONCALL_ROUTINE_TAKEOVER: 'audit.ev.ONCALL_ROUTINE_TAKEOVER',
  ONCALL_ROUTINE_TAKEOVER_CLEAR: 'audit.ev.ONCALL_ROUTINE_TAKEOVER_CLEAR',
  ONCALL_ROUTINE_HANDOVER_ACK: 'audit.ev.ONCALL_ROUTINE_HANDOVER_ACK',
  ONCALL_ROUTINE_PROBLEM_DELETE: 'audit.ev.ONCALL_ROUTINE_PROBLEM_DELETE',
  ONCALL_ROUTINE_INCIDENT_LINK: 'audit.ev.ONCALL_ROUTINE_INCIDENT_LINK',
  ONCALL_ROUTINE_PROBLEM_LINK: 'audit.ev.ONCALL_ROUTINE_PROBLEM_LINK',
  ONCALL_ROUTINE_EXPORT: 'audit.ev.ONCALL_ROUTINE_EXPORT',
  ONCALL_ROUTINE_ADMIN_SETTINGS_SAVE: 'audit.ev.ONCALL_ROUTINE_ADMIN_SETTINGS_SAVE',
  ONCALL_ROUTINE_DELETE: 'audit.ev.ONCALL_ROUTINE_DELETE',
  ONCALL_ROUTINE_RESTORE: 'audit.ev.ONCALL_ROUTINE_RESTORE',
  ONCALL_ROUTINE_START_FRESH: 'audit.ev.ONCALL_ROUTINE_START_FRESH',
  ONCALL_ROUTINE_PURGE: 'audit.ev.ONCALL_ROUTINE_PURGE',
  ONCALL_ROUTINE_AUDIT_REPORT: 'audit.ev.ONCALL_ROUTINE_AUDIT_REPORT',   // Paket D (2026-12-11)
  ONCALL_ROUTINE_REPORT_VERIFY: 'audit.ev.ONCALL_ROUTINE_REPORT_VERIFY',
  ONCALL_ROUTINE_REPORT_SETTINGS_SAVE: 'audit.ev.ONCALL_ROUTINE_REPORT_SETTINGS_SAVE',
  // Kuantum geçişi paket B (2026-12-11)
  PQC_BULK_SCAN_START: 'audit.ev.PQC_BULK_SCAN_START',
  PQC_WATCH_ADD: 'audit.ev.PQC_WATCH_ADD',
  PQC_SSH_CHECK: 'audit.ev.PQC_SSH_CHECK',
  PQC_WATCH_UPDATE: 'audit.ev.PQC_WATCH_UPDATE',
  PQC_WATCH_DELETE: 'audit.ev.PQC_WATCH_DELETE',
  PQC_CBOM_EXPORT: 'audit.ev.PQC_CBOM_EXPORT',
  PQC_WEEKLY_SETTINGS_SAVE: 'audit.ev.PQC_WEEKLY_SETTINGS_SAVE',
  PQC_VENDOR_UPDATE: 'audit.ev.PQC_VENDOR_UPDATE',
  PQC_EXCEPTION_CREATE: 'audit.ev.PQC_EXCEPTION_CREATE',
  PQC_EXCEPTION_UPDATE: 'audit.ev.PQC_EXCEPTION_UPDATE',
  PQC_EXCEPTION_DELETE: 'audit.ev.PQC_EXCEPTION_DELETE',
  // Hatırlatmalar (2026-12-11) — "REMINDER" nesne sözlüğünde yok; her tür kendi etiketiyle
  REMINDER_CREATE: 'audit.ev.REMINDER_CREATE',
  REMINDER_UPDATE: 'audit.ev.REMINDER_UPDATE',
  REMINDER_DELETE: 'audit.ev.REMINDER_DELETE',
  REMINDER_COMPLETE: 'audit.ev.REMINDER_COMPLETE',
  REMINDER_REOPEN: 'audit.ev.REMINDER_REOPEN',
  REMINDER_VALIDITY: 'audit.ev.REMINDER_VALIDITY',
  REMINDER_LIST_CREATE: 'audit.ev.REMINDER_LIST_CREATE',
  REMINDER_LIST_UPDATE: 'audit.ev.REMINDER_LIST_UPDATE',
  REMINDER_LIST_DELETE: 'audit.ev.REMINDER_LIST_DELETE',
  REMINDER_IMAGE_ADD: 'audit.ev.REMINDER_IMAGE_ADD',
  REMINDER_IMAGE_DELETE: 'audit.ev.REMINDER_IMAGE_DELETE',
  // Yıl Özeti (2026-12-31)
  YEAR_REVIEW_TEXT_SAVE: 'audit.ev.YEAR_REVIEW_TEXT_SAVE',
  YEAR_REVIEW_RECOMPUTE: 'audit.ev.YEAR_REVIEW_RECOMPUTE',
  YEAR_REVIEW_EML_EXPORT: 'audit.ev.YEAR_REVIEW_EML_EXPORT',
  YEAR_REVIEW_TEST_MAIL: 'audit.ev.YEAR_REVIEW_TEST_MAIL',
  TEAM_ACCESS_GRANT_CREATE: 'audit.ev.TEAM_ACCESS_GRANT_CREATE',   // takım erişim paylaşımı (2026-10-12)
  TEAM_ACCESS_GRANT_UPDATE: 'audit.ev.TEAM_ACCESS_GRANT_UPDATE',
  TEAM_ACCESS_GRANT_DELETE: 'audit.ev.TEAM_ACCESS_GRANT_DELETE',
  // Alarm iletimi (2026-11-05): ALERT_ + _CREATE kuralı "Alarm oluşturuldu" derdi — iletim kaydının kendi etiketi
  ALERT_FORWARD_CREATE: 'audit.ev.ALERT_FORWARD_CREATE',
  ALERT_FORWARD_UPDATE: 'audit.ev.ALERT_FORWARD_UPDATE',
  ALERT_FORWARD_DELETE: 'audit.ev.ALERT_FORWARD_DELETE',
  // Takım panosu (Kişisel Panom P-A, 2026-12-25): MYDASH_ önekinin kuralı yok — kendi etiketi
  MYDASH_TEAM_PUBLISH: 'audit.ev.MYDASH_TEAM_PUBLISH',
  MYDASH_TEAM_UNPUBLISH: 'audit.ev.MYDASH_TEAM_UNPUBLISH',
  INCIDENT_POSTMORTEM_SAVE: 'audit.ev.INCIDENT_POSTMORTEM_SAVE',   // postmortem + aksiyonlar (2026-10-11)
  INCIDENT_ACTION_ADD: 'audit.ev.INCIDENT_ACTION_ADD',
  INCIDENT_ACTION_UPDATE: 'audit.ev.INCIDENT_ACTION_UPDATE',
  INCIDENT_ACTION_DELETE: 'audit.ev.INCIDENT_ACTION_DELETE',
  MONITOR_TEST: 'audit.ev.MONITOR_TEST',
  MONITOR_CSV_EXPORT: 'audit.ev.MONITOR_CSV_EXPORT',
  MONITOR_CSV_IMPORT: 'audit.ev.MONITOR_CSV_IMPORT',
  MONITOR_DIAGNOSE: 'audit.ev.MONITOR_DIAGNOSE',
  MONITOR_BULK_EDIT: 'audit.ev.MONITOR_BULK_EDIT',
  MONITOR_PAUSE_SCHEDULE: 'audit.ev.MONITOR_PAUSE_SCHEDULE',   // İ2 §7: süreli duraklatma planı kuruldu / kaldırıldı
  MAINTENANCE_QUICK: 'audit.ev.MAINTENANCE_QUICK',
  LDAP_QUERY_USER: 'audit.ev.LDAP_QUERY_USER',
  DOMAIN_SOFT_DELETE: 'audit.ev.DOMAIN_SOFT_DELETE',   // eski (çöp kutusu) — 2026-10-07'den beri yazılmaz
  DOMAIN_DELETE_CHECK: 'audit.ev.DOMAIN_DELETE_CHECK',
  SYSTEM_DELETED_RECORDS_PURGE: 'audit.ev.SYSTEM_DELETED_RECORDS_PURGE',   // eski çöp kutusunun tek seferlik kalıcı temizliği
  SYSTEM_DERIVED_ORPHAN_CLEANUP: 'audit.ev.SYSTEM_DERIVED_ORPHAN_CLEANUP',   // envanter kaydı olmayan türev Port/DNS kalıntıları
  USER_PASSWORD_AUTO_RESET: 'audit.ev.USER_PASSWORD_AUTO_RESET',
  USER_PUSH_OPT_OUT: 'audit.ev.USER_PUSH_OPT_OUT',
  USER_PUSH_QUIET_HOURS: 'audit.ev.USER_PUSH_QUIET_HOURS',
  // Kişisel push tercihleri / susturma / kendine test; yöneticinin susturmayı kaldırması (2026-10-04)
  PUSH_PREFS_UPDATE: 'audit.ev.PUSH_PREFS_UPDATE',
  PUSH_SNOOZE: 'audit.ev.PUSH_SNOOZE',
  PUSH_SELF_TEST: 'audit.ev.PUSH_SELF_TEST',
  PUSH_SNOOZE_CLEAR: 'audit.ev.PUSH_SNOOZE_CLEAR',
  USER_PREFERENCES_UPDATE: 'audit.ev.USER_PREFERENCES_UPDATE',   // favoriler / açılış sekmesi / kayıtlı görünümler (2026-10-02)
  LOGIN_DISPUTED: 'audit.ev.LOGIN_DISPUTED',
  ISSUE_REPORT: 'audit.ev.ISSUE_REPORT',
  CA_PINNED: 'audit.ev.CA_PINNED',
  CA_ROTATED: 'audit.ev.CA_ROTATED',
  AUDIT_REPLAY: 'audit.ev.AUDIT_REPLAY',
  AUDIT_CHAIN_RESTART: 'audit.ev.AUDIT_CHAIN_RESTART',   // denetim zinciri yeni dönemle yeniden başlatıldı (2026-10-23)
  // Sistem geneli toplu pasife alma + geri alma; pasif hesabın haftalık rapor onay bağlantısı reddi (2026-10-02)
  USER_BULK_DEACTIVATE: 'audit.ev.USER_BULK_DEACTIVATE',
  USER_BULK_DEACTIVATE_UNDO: 'audit.ev.USER_BULK_DEACTIVATE_UNDO',
  WEEKLY_REPORT_LINK_DENIED: 'audit.ev.WEEKLY_REPORT_LINK_DENIED',
  // Pasif hesabın açık oturumunun kesilmesi; HTTP uçtan uca tanılama (2026-10-02) — kural adı/eylem eşlemesine uymaz
  SESSION_ENDED_INACTIVE: 'audit.ev.SESSION_ENDED_INACTIVE',
  HTTP_DIAGNOSTICS_RUN: 'audit.ev.HTTP_DIAGNOSTICS_RUN',
  CERT_TLS_PROFILE_RESCAN: 'audit.ev.CERT_TLS_PROFILE_RESCAN',   // TLS profili elle yeniden tarandı (2026-10-10)
  CERT_PQ_DEEP_MEASURE: 'audit.ev.CERT_PQ_DEEP_MEASURE',         // derin PQ ölçümü elle yapıldı (2026-12-24)
  KEYWORD_DIAGNOSTICS_RUN: 'audit.ev.KEYWORD_DIAGNOSTICS_RUN',   // keyword uçtan uca tanılama (2026-10-04)
  // Ping / Port / DNS uçtan uca tanılama (2026-10-05)
  PING_DIAGNOSTICS_RUN: 'audit.ev.PING_DIAGNOSTICS_RUN',
  PORT_DIAGNOSTICS_RUN: 'audit.ev.PORT_DIAGNOSTICS_RUN',
  DNS_DIAGNOSTICS_RUN: 'audit.ev.DNS_DIAGNOSTICS_RUN',
  // Sayfa Bütünlüğü / Sayfa Hızı uçtan uca tanılama (2026-10-05)
  PAGE_DIAGNOSTICS_RUN: 'audit.ev.PAGE_DIAGNOSTICS_RUN',
  PAGE_RESOURCE_SCAN_RUN: 'audit.ev.PAGE_RESOURCE_SCAN_RUN',
  PAGE_RESOURCE_SCAN_CANCEL: 'audit.ev.PAGE_RESOURCE_SCAN_CANCEL',
  PAGE_RESOURCE_BUDGET_SAVE: 'audit.ev.PAGE_RESOURCE_BUDGET_SAVE',   // kaynak analizi bütçesi (2026-11)
  PAGE_RESOURCE_IMAGE_DOWNLOAD: 'audit.ev.PAGE_RESOURCE_IMAGE_DOWNLOAD',   // kaynak analizi görseli indirildi (2026-11-14)
  PAGESPEED_DIAGNOSTICS_RUN: 'audit.ev.PAGESPEED_DIAGNOSTICS_RUN',
  // Sistem Bakım Modu (2026-10-02): planla / hemen bakıma al / düzenle / başladı / uzat / hemen bitir / bitti / iptal /
  // duyuru e-postası + bakım başlayınca kesilen oturum — kural adı/eylem eşlemesine uymaz
  SYSTEM_MAINTENANCE_SCHEDULED: 'audit.ev.SYSTEM_MAINTENANCE_SCHEDULED',
  SYSTEM_MAINTENANCE_START_NOW: 'audit.ev.SYSTEM_MAINTENANCE_START_NOW',
  SYSTEM_MAINTENANCE_UPDATED: 'audit.ev.SYSTEM_MAINTENANCE_UPDATED',
  SYSTEM_MAINTENANCE_STARTED: 'audit.ev.SYSTEM_MAINTENANCE_STARTED',
  SYSTEM_MAINTENANCE_EXTENDED: 'audit.ev.SYSTEM_MAINTENANCE_EXTENDED',
  SYSTEM_MAINTENANCE_END_NOW: 'audit.ev.SYSTEM_MAINTENANCE_END_NOW',
  SYSTEM_MAINTENANCE_ENDED: 'audit.ev.SYSTEM_MAINTENANCE_ENDED',
  SYSTEM_MAINTENANCE_CANCELLED: 'audit.ev.SYSTEM_MAINTENANCE_CANCELLED',
  SYSTEM_MAINTENANCE_MAIL: 'audit.ev.SYSTEM_MAINTENANCE_MAIL',
  SESSION_ENDED_MAINTENANCE: 'audit.ev.SESSION_ENDED_MAINTENANCE',
  // Kullanıcı adı ön eki kuralına uymayan hesabın oturumu kesildi (2026-10-21) — kural adı/eylem eşlemesine uymaz
  SESSION_ENDED_USERNAME_PREFIX: 'audit.ev.SESSION_ENDED_USERNAME_PREFIX',
  // Kodla giriş (push / e-posta tek kullanımlık kod) + Giriş Yöntemleri ayarı (2026-10-02) — kural adı/eylem eşlemesine uymaz
  LOGIN_OTP_REQUESTED: 'audit.ev.LOGIN_OTP_REQUESTED',
  LOGIN_OTP_DELIVERY_FAILED: 'audit.ev.LOGIN_OTP_DELIVERY_FAILED',
  LOGIN_OTP_VERIFY_FAILED: 'audit.ev.LOGIN_OTP_VERIFY_FAILED',
  LOGIN_OTP_EXPIRED: 'audit.ev.LOGIN_OTP_EXPIRED',
  LOGIN_OTP_LOCKED: 'audit.ev.LOGIN_OTP_LOCKED',
  LOGIN_METHODS_SETTINGS_SAVE: 'audit.ev.LOGIN_METHODS_SETTINGS_SAVE',
  // Giriş Yöntemleri → push metni "kendime test gönder" (2026-10-03)
  LOGIN_METHODS_PUSH_TEST: 'audit.ev.LOGIN_METHODS_PUSH_TEST',
  // 7/24 izleme ekibi takımları değişti (2026-10-04) — kimin TÜM izlemeleri göreceği; kural adı/eylem eşlemesine uymaz
  NOC_TEAMS_UPDATE: 'audit.ev.NOC_TEAMS_UPDATE',
  // Ayarlar → Görünüm → Temalar: açık temalar + varsayılan (2026-10-05) — "THEME" kural sözlüğünde yok
  THEME_SETTINGS_SAVE: 'audit.ev.THEME_SETTINGS_SAVE',
  // Ayarlar → Grafana panosu (2026-10-18): ayar kaydı + pano JSON'u indirme — "GRAFANA" nesne sözlüğünde yok
  GRAFANA_SETTINGS_SAVE: 'audit.ev.GRAFANA_SETTINGS_SAVE',
  // Ayarlar → k6 motoru (2026-10-29): motor geçişi / geri dönüş / ayar kaydı / uyumluluk taraması — "K6" sözlükte yok
  K6_ENGINE_SETTINGS_SAVE: 'audit.ev.K6_ENGINE_SETTINGS_SAVE',
  K6_ENGINE_SWITCH: 'audit.ev.K6_ENGINE_SWITCH',
  K6_ENGINE_ROLLBACK: 'audit.ev.K6_ENGINE_ROLLBACK',
  K6_ENGINE_SETTINGS_NORMALIZE: 'audit.ev.K6_ENGINE_SETTINGS_NORMALIZE',
  K6_COMPAT_SCAN_START: 'audit.ev.K6_COMPAT_SCAN_START',
  K6_COMPAT_SCAN_CANCEL: 'audit.ev.K6_COMPAT_SCAN_CANCEL',
  // Ayarlar → Alarm akışı (2026-10-30): ayar kaydı, reddedilen çağrı, yeni çağıran IP, çağrı günlüğü dışa aktarımı
  ALARM_FEED_SETTINGS_SAVE: 'audit.ev.ALARM_FEED_SETTINGS_SAVE',
  ALARM_FEED_ACCESS_DENIED: 'audit.ev.ALARM_FEED_ACCESS_DENIED',
  ALARM_FEED_NEW_CALLER: 'audit.ev.ALARM_FEED_NEW_CALLER',
  ALARM_FEED_LOG_EXPORT: 'audit.ev.ALARM_FEED_LOG_EXPORT',
  ALARM_FEED_IP_BLOCKED: 'audit.ev.ALARM_FEED_IP_BLOCKED',
  ALARM_FEED_IP_UNBLOCKED: 'audit.ev.ALARM_FEED_IP_UNBLOCKED',
  GRAFANA_DASHBOARD_EXPORT: 'audit.ev.GRAFANA_DASHBOARD_EXPORT',
  // İş ölçümleri ucu (/metrics/sitemonitor) belirteç reddi — güvenlik olayı, IP başına 10 dk'da bir
  METRICS_EXPORT_ACCESS_DENIED: 'audit.ev.METRICS_EXPORT_ACCESS_DENIED',
  // Manuel (dosyadan yüklenen) sertifika: ilk yükleme / yeni sürüm (2026-10-06) — "_UPLOAD"/"_RENEW" eylem sözlüğünde yok
  CERT_MANUAL_UPLOAD: 'audit.ev.CERT_MANUAL_UPLOAD',
  CERT_MANUAL_RENEW: 'audit.ev.CERT_MANUAL_RENEW',
  // Eski sürümün kalıcı silinmesi (2026-10-07) — "_VERSION_DELETE" nesne sözlüğünde yok
  CERT_MANUAL_VERSION_DELETE: 'audit.ev.CERT_MANUAL_VERSION_DELETE',
  // Kanal teknik hata raporu (2026-10-13 …) — "TECH_ERROR" nesne sözlüğünde yok; etiketler sözlükte vardı ama hiçbir yol
  // okumuyordu (ekranda "Tech Error Channel Update" görünüyordu). Kanal sırası toplu ucu (R14 inceleme 2026-10-17) dahil.
  TECH_ERROR_CHANNEL_CREATE: 'audit.ev.TECH_ERROR_CHANNEL_CREATE',
  TECH_ERROR_CHANNEL_DELETE: 'audit.ev.TECH_ERROR_CHANNEL_DELETE',
  TECH_ERROR_CHANNEL_UPDATE: 'audit.ev.TECH_ERROR_CHANNEL_UPDATE',
  TECH_ERROR_CHANNEL_REORDER: 'audit.ev.TECH_ERROR_CHANNEL_REORDER',
  TECH_ERROR_REPORT_CREATE: 'audit.ev.TECH_ERROR_REPORT_CREATE',
  TECH_ERROR_REPORT_DELETE: 'audit.ev.TECH_ERROR_REPORT_DELETE',
  TECH_ERROR_REPORT_SEND: 'audit.ev.TECH_ERROR_REPORT_SEND',
  // Değer dışa aktarımı (E23, 2026-10-18): JSON / CSV; ayrıntıda süzgeç + rapor / satır sayısı
  TECH_ERROR_REPORT_EXPORT: 'audit.ev.TECH_ERROR_REPORT_EXPORT',
  ACTIVITY_EXPORT: 'audit.ev.ACTIVITY_EXPORT',   // Kayıtlar → Aktivite tam dışa aktarımı (2026-11-05)
  INCIDENTS_EXPORT: 'audit.ev.INCIDENTS_EXPORT',   // Olaylar CSV / Excel dışa aktarımı (2026-11-13)
  // Olay ve Hata Geçmişi (2026-11-26, "Bul ve Raporla"): liste dışa aktarımı + seçenek yeniden adlandırma / birleştirme
  INCIDENT_EXPORT: 'audit.ev.INCIDENT_EXPORT',
  INCIDENT_OPTIONS_RENAME: 'audit.ev.INCIDENT_OPTIONS_RENAME',
  INCIDENT_OPTIONS_MERGE: 'audit.ev.INCIDENT_OPTIONS_MERGE',
  TECH_ERROR_REPORT_UPDATE: 'audit.ev.TECH_ERROR_REPORT_UPDATE',
  TECH_ERROR_REPORT_APPROVAL_REQUEST: 'audit.ev.TECH_ERROR_REPORT_APPROVAL_REQUEST',
  TECH_ERROR_REPORT_APPROVE: 'audit.ev.TECH_ERROR_REPORT_APPROVE',
  TECH_ERROR_REPORT_REJECT: 'audit.ev.TECH_ERROR_REPORT_REJECT',
  TECH_ERROR_REVIEW_NOTE_ADD: 'audit.ev.TECH_ERROR_REVIEW_NOTE_ADD',
  TECH_ERROR_REVIEW_NOTE_DELETE: 'audit.ev.TECH_ERROR_REVIEW_NOTE_DELETE',
  TECH_ERROR_REVIEW_NOTE_RESOLVE: 'audit.ev.TECH_ERROR_REVIEW_NOTE_RESOLVE',
  TECH_ERROR_APPROVAL_LINK_DENIED: 'audit.ev.TECH_ERROR_APPROVAL_LINK_DENIED',
  // Onay akışı kaldırılmış kanalın bağlantısı açıldı (2026-10-18): güvenlik olayı değil, nötr bilgi
  TECH_ERROR_APPROVAL_LINK_NOT_NEEDED: 'audit.ev.TECH_ERROR_APPROVAL_LINK_NOT_NEEDED',
  TECH_ERROR_SETTINGS_SAVE: 'audit.ev.TECH_ERROR_SETTINGS_SAVE',
  TECH_ERROR_TEMPLATE_SAVE: 'audit.ev.TECH_ERROR_TEMPLATE_SAVE',
  // Takım şablon kütüphanesi (2026-10-18, D17)
  TECH_ERROR_TEAM_TEMPLATE_CREATE: 'audit.ev.TECH_ERROR_TEAM_TEMPLATE_CREATE',
  TECH_ERROR_TEAM_TEMPLATE_UPDATE: 'audit.ev.TECH_ERROR_TEAM_TEMPLATE_UPDATE',
  TECH_ERROR_TEAM_TEMPLATE_DELETE: 'audit.ev.TECH_ERROR_TEAM_TEMPLATE_DELETE',
  // Kanal notları (2026-11-20): not kaydı ve not görselleri (ayrıntıda yalnız sayılar — metin denetime yazılmaz)
  TECH_ERROR_CHANNEL_NOTE_SAVE: 'audit.ev.TECH_ERROR_CHANNEL_NOTE_SAVE',
  TECH_ERROR_CHANNEL_NOTE_IMAGE_ADD: 'audit.ev.TECH_ERROR_CHANNEL_NOTE_IMAGE_ADD',
  TECH_ERROR_CHANNEL_NOTE_IMAGE_DELETE: 'audit.ev.TECH_ERROR_CHANNEL_NOTE_IMAGE_DELETE',
  // 20.165.1 bugfix (UIA-5): katalogdaki 60 tür kurala uymuyor, iki dilde de İngilizce Title-Case yedeğine düşüyordu
  // ("Session Terminate", "Platform Create" …); 5'inin anahtarı vardı ama okunmuyordu. Kapı: auditEventLabels.test.js
  // AuditEventCatalog.TYPES'ı okur — hiçbir tür yedeğe düşmez.
  CERT_HEALTH_REFRESH: 'audit.ev.CERT_HEALTH_REFRESH',
  CERT_RENEWAL_CONFIRMED: 'audit.ev.CERT_RENEWAL_CONFIRMED',
  CERT_RENEWAL_PLANNED: 'audit.ev.CERT_RENEWAL_PLANNED',
  CERT_RENEWAL_PLAN_CLEARED: 'audit.ev.CERT_RENEWAL_PLAN_CLEARED',
  CRYPTO_INVENTORY_EXPORT: 'audit.ev.CRYPTO_INVENTORY_EXPORT',
  DIAGNOSTICS_DOMAIN_EXPIRY: 'audit.ev.DIAGNOSTICS_DOMAIN_EXPIRY',
  DIAGNOSTICS_HSTS: 'audit.ev.DIAGNOSTICS_HSTS',
  DIAGNOSTICS_NETWORK: 'audit.ev.DIAGNOSTICS_NETWORK',
  DIAGNOSTICS_OPENSSL: 'audit.ev.DIAGNOSTICS_OPENSSL',
  DIAGNOSTICS_PROXY_CA_CHAIN: 'audit.ev.DIAGNOSTICS_PROXY_CA_CHAIN',
  // Eskalasyon kişileri toplu işlemleri (2026-11-13) — nesne + eylem kuralı "kişi oluşturuldu" derdi, toplu olduğunu söylemezdi
  CONTACT_BULK_CREATE: 'audit.ev.CONTACT_BULK_CREATE',
  CONTACT_BULK_UPDATE: 'audit.ev.CONTACT_BULK_UPDATE',
  DOMAIN_BULK_ACTIVATE: 'audit.ev.DOMAIN_BULK_ACTIVATE',
  DOMAIN_BULK_DEACTIVATE: 'audit.ev.DOMAIN_BULK_DEACTIVATE',
  DOMAIN_BULK_SET_CONTACTS: 'audit.ev.DOMAIN_BULK_SET_CONTACTS',
  DOMAIN_BULK_SET_TEAM: 'audit.ev.DOMAIN_BULK_SET_TEAM',
  DOMAIN_BULK_SET_TIER: 'audit.ev.DOMAIN_BULK_SET_TIER',
  DOMAIN_IMPORT: 'audit.ev.DOMAIN_IMPORT',
  DOMAIN_TRANSFER_SY: 'audit.ev.DOMAIN_TRANSFER_SY',
  DOMAIN_TRANSFER_UG: 'audit.ev.DOMAIN_TRANSFER_UG',
  EXECUTIVE_SUMMARY_EXPORT: 'audit.ev.EXECUTIVE_SUMMARY_EXPORT',
  EXECUTIVE_SUMMARY_RUN: 'audit.ev.EXECUTIVE_SUMMARY_RUN',
  EXECUTIVE_SUMMARY_SETTINGS: 'audit.ev.EXECUTIVE_SUMMARY_SETTINGS',
  EXECUTIVE_SUMMARY_TEAM_SETTINGS: 'audit.ev.EXECUTIVE_SUMMARY_TEAM_SETTINGS',
  EXECUTIVE_SUMMARY_TEST: 'audit.ev.EXECUTIVE_SUMMARY_TEST',
  EXECUTIVE_SUMMARY_NOTE_SAVE: 'audit.ev.EXECUTIVE_SUMMARY_NOTE_SAVE',
  EXECUTIVE_SUMMARY_REVIEW_APPROVE: 'audit.ev.EXECUTIVE_SUMMARY_REVIEW_APPROVE',
  EXECUTIVE_SUMMARY_REVIEW_AUTO: 'audit.ev.EXECUTIVE_SUMMARY_REVIEW_AUTO',
  ISSUE_REPORT_COMMENT: 'audit.ev.ISSUE_REPORT_COMMENT',
  LDAP_ROLE_MAPPING_PREVIEW: 'audit.ev.LDAP_ROLE_MAPPING_PREVIEW',
  LOGIN_ANOMALY_ACK: 'audit.ev.LOGIN_ANOMALY_ACK',
  LOGIN_ANOMALY_ALERT: 'audit.ev.LOGIN_ANOMALY_ALERT',
  LOGIN_ANOMALY_RESOLVED: 'audit.ev.LOGIN_ANOMALY_RESOLVED',
  LOGIN_ISSUE_COMMENT: 'audit.ev.LOGIN_ISSUE_COMMENT',
  MONITOR_GROUP_RENAME: 'audit.ev.MONITOR_GROUP_RENAME',
  MONITOR_RENEWAL_PLANNED: 'audit.ev.MONITOR_RENEWAL_PLANNED',
  MONITOR_RENEWAL_PLAN_CLEARED: 'audit.ev.MONITOR_RENEWAL_PLAN_CLEARED',
  NOC_CALL_LIST_UPDATE: 'audit.ev.NOC_CALL_LIST_UPDATE',
  NOC_CALL_LOG_ADD: 'audit.ev.NOC_CALL_LOG_ADD',
  NOC_CALL_LOG_DELETE: 'audit.ev.NOC_CALL_LOG_DELETE',
  NOC_CONFIG_UPDATE: 'audit.ev.NOC_CONFIG_UPDATE',
  NOC_GROUP_CREATE: 'audit.ev.NOC_GROUP_CREATE',
  NOC_GROUP_DELETE: 'audit.ev.NOC_GROUP_DELETE',
  NOC_GROUP_TEST: 'audit.ev.NOC_GROUP_TEST',
  NOC_GROUP_UPDATE: 'audit.ev.NOC_GROUP_UPDATE',
  NOC_MONITOR_BULK: 'audit.ev.NOC_MONITOR_BULK',
  NOC_MONITOR_UPDATE: 'audit.ev.NOC_MONITOR_UPDATE',
  PLATFORM_CREATE: 'audit.ev.PLATFORM_CREATE',
  PLATFORM_DELETE: 'audit.ev.PLATFORM_DELETE',
  PLATFORM_UPDATE: 'audit.ev.PLATFORM_UPDATE',
  RETENTION_HOLD_ACTIVE: 'audit.ev.RETENTION_HOLD_ACTIVE',
  RETENTION_ROLLUP_BACKFILL: 'audit.ev.RETENTION_ROLLUP_BACKFILL',
  RETENTION_RUN_MANUAL: 'audit.ev.RETENTION_RUN_MANUAL',
  RETENTION_SETTINGS_SHORTENED: 'audit.ev.RETENTION_SETTINGS_SHORTENED',
  SESSION_REVOKE_ALL: 'audit.ev.SESSION_REVOKE_ALL',
  SESSION_TERMINATE: 'audit.ev.SESSION_TERMINATE',
  SYSTEM_DEPLOYMENT_BACKFILL: 'audit.ev.SYSTEM_DEPLOYMENT_BACKFILL',
  SYSTEM_DEPLOYMENT_MANUAL: 'audit.ev.SYSTEM_DEPLOYMENT_MANUAL',
  SYSTEM_SHUTDOWN: 'audit.ev.SYSTEM_SHUTDOWN',
  SYSTEM_STARTUP: 'audit.ev.SYSTEM_STARTUP',
  TEAM_LDAP_RESYNC: 'audit.ev.TEAM_LDAP_RESYNC',
  TEAM_MOVE_ASSETS: 'audit.ev.TEAM_MOVE_ASSETS',
  TEAM_MEMBER_REMOVE: 'audit.ev.TEAM_MEMBER_REMOVE',
  TEAM_WEEKLY_NOTIFICATIONS: 'audit.ev.TEAM_WEEKLY_NOTIFICATIONS',
  TECH_ERROR_REPORT_TEST_MAIL: 'audit.ev.TECH_ERROR_REPORT_TEST_MAIL',
}

/**
 * Olay türü → okunur etiket.
 *
 * <p><b>Üç katman.</b> (1) özel sözlük, (2) NESNE + EYLEM kuralı, (3) Title-Case yedeği.
 * Yalnız sözlük yeterli olsaydı 162 tür × 2 dil = 324 girdi tutmak ve her yeni türde
 * güncellemeyi hatırlamak gerekirdi; yalnız kural yeterli olsaydı `SQL_EXECUTE`,
 * `MAINTENANCE_QUICK`, `LDAP_QUERY_USER` gibi ~20 türde saçmalardı.
 *
 * <p><b>Ham tür KAYBOLMAZ.</b> Denetçiler ham kodla filtreler ve kopyalar; çağıran onu
 * rozetin `title`'ında ve detay panelinde mono olarak göstermeye devam eder.
 */
export function eventLabel(et, t) {
  if (!et) return '—'
  const type = String(et).toUpperCase()

  const special = SPECIAL[type]
  if (special) {
    const s = t(special)
    if (s !== special) return s
  }

  const suffix = VERB_SUFFIXES.find(([sfx]) => type.endsWith(sfx))
  const noun = NOUN_PREFIXES.find(([pfx]) => type.startsWith(pfx))
  if (suffix && noun) {
    const nounText = t(noun[1])
    const verbText = t(suffix[1])
    // Çeviri eksikse (anahtar geri dönerse) kurala güvenmek yerine ham türe düşülür:
    // yarım çevrilmiş "audit.noun.user silindi" ham koddan daha kötü okunur.
    if (nounText !== noun[1] && verbText !== suffix[1]) return `${nounText} ${verbText}`
  }
  return titleCase(type)
}

/** `USER_ROLE_UNLOCK` → `User Role Unlock` (son çare; ham SNAKE_CASE'den okunur). */
function titleCase(type) {
  return type.toLowerCase().split('_')
    .map(w => w.charAt(0).toUpperCase() + w.slice(1))
    .join(' ')
}

/** Sonuç kodu → i18n anahtarı (düz string; `i18n-used-keys` kapısı görebilsin diye çağıran t()'ler). */
export const OUTCOME_KEYS = {
  SUCCESS: 'audit.outcome.success',
  FAILURE: 'audit.outcome.failure',
  BLOCKED: 'audit.outcome.blocked',
}

function tryJson(s) {
  if (!s) return null
  try {
    const v = JSON.parse(s)
    return v && typeof v === 'object' ? v : null
  } catch { return null }
}

/**
 * Bir denetim satırının anlatılabilir parçalarını ayırır.
 *
 * <p><b>`detail` ASLA diff ayrıştırıcısına verilmez.</b> Eski kod `parseDiff(changes || detail)`
 * diyordu: `changes` yoksa `detail` yapısal diff sanılıyor, düz metin bir ayrıntıda `JSON.parse`
 * patlıyor ve `null` dönüyordu — yazılan ayrıntı ekranda HİÇ görünmüyordu.
 */
export function parseDetail(row) {
  const changesObj = tryJson(row?.changes)
  const changes = changesObj ? Object.entries(changesObj) : null
  const detailObj = tryJson(row?.detail)
  const raw = row?.detail
  // UIA-A4 (20.165.1): `changes` sütununa bazı olaylar FARK değil ANLIK GÖRÜNTÜ yazar (bildirim grubu / 7/24 grubu oluştur /
  // sil, yeniden ata `{"to":..,"moved":..}`). Fark tablosu yalnız HER değer `{from|to}` biçimindeyse; aksi hâlde değerler
  // anahtar → değer olarak gösterilir (eskiden her alan "— → —" çiziliyordu, değerler yalnız ham kayıtta kalıyordu).
  const isDiff = !!changes && changes.length > 0 && !Array.isArray(changesObj) && changes.every(([, v]) => isDiffValue(v))
  return {
    changes: isDiff ? changes : null,
    snapshotObj: changes && changes.length && !isDiff ? changesObj : null,
    detailObj: detailObj && Object.keys(detailObj).length ? detailObj : null,
    detailText: detailObj ? null : (raw && String(raw).trim() ? String(raw) : null),
  }
}

/** Fark değeri mi: `{ from, to }` (ikisinden biri yeter), dizi değil. */
function isDiffValue(v) {
  return !!v && typeof v === 'object' && !Array.isArray(v) && ('from' in v || 'to' in v)
}

/** Diff/ayrıntı hücresi: nesne ve diziler `[object Object]` yerine okunur JSON olur. */
export function fmtValue(v) {
  if (v === null || v === undefined || v === '') return '—'
  if (typeof v === 'object') return JSON.stringify(v)
  return String(v)
}

/** Olay türü → aktör perspektifli FİİL (cümle içinde: "alice · sildi"). */
export function verbFor(et, t) {
  if (!et) return t('audit.verb.did')
  const type = String(et).toUpperCase()
  if (type === 'LOGIN') return t('audit.verb.login')
  if (type === 'LOGIN_FAILED') return t('audit.verb.loginFailed')
  if (type === 'LOGOUT') return t('audit.verb.logout')
  if (type === 'ACCESS_DENIED' || type === 'AUTH_REQUIRED') return t('audit.verb.denied')
  if (type === 'MONITOR_TRIGGER' || type === 'SCHEDULER_RUN') return t('audit.verb.triggered')
  if (type === 'MONITOR_TEST') return t('audit.verb.tested')
  if (type.endsWith('_EXPORT')) return t('audit.verb.exported')
  if (type === 'ACCOUNT_LOCKED') return t('audit.verb.locked')
  if (type === 'SESSION_TERMINATE') return t('audit.verb.terminated')
  if (type.endsWith('_DELETE') || type.endsWith('_PURGE')) return t('audit.verb.deleted')
  if (type.endsWith('_CREATE') || type.endsWith('_ADD')) return t('audit.verb.created')
  if (type.endsWith('_EDIT') || type.endsWith('_UPDATE') || type.endsWith('_SAVE')) return t('audit.verb.updated')
  return t('audit.verb.did')
}

/** Kaynak etiketi: `USER:5`, yalnız tür ya da yalnız kimlik; hiçbiri yoksa boş dize. */
export function resourceLabel(row) {
  if (!row) return ''
  if (row.resource_type) return `${row.resource_type}${row.resource_id ? ':' + row.resource_id : ''}`
  return row.resource_id ? String(row.resource_id) : ''
}

/**
 * Liste satırının KISA özeti (aktörsüz, fiilsiz — o bilgiler satırın kendi sütunlarında):
 * "USER:5 — systemRole: USER → ADMIN (+1)". Öncelik: diff → hata nedeni → JSON ayrıntının ilk
 * iki alanı → düz metin ayrıntı. Hiçbiri yoksa yalnız kaynak (o da yoksa boş dize).
 */
export function summaryLine(row) {
  if (!row) return ''
  const { changes, snapshotObj, detailObj, detailText } = parseDetail(row)
  let tail = ''
  if (changes) {
    tail = changes.slice(0, 2).map(([f, c]) => `${f}: ${fmtValue(c?.from)} → ${fmtValue(c?.to)}`).join(', ')
      + (changes.length > 2 ? ` (+${changes.length - 2})` : '')
  } else if (snapshotObj) {
    const entries = Object.entries(snapshotObj)
    tail = entries.slice(0, 2).map(([k, v]) => `${k}: ${fmtValue(v)}`).join(', ') + (entries.length > 2 ? ` (+${entries.length - 2})` : '')
  } else if (row.failure_reason) {
    tail = row.failure_reason
  } else if (detailObj) {
    tail = Object.entries(detailObj).slice(0, 2).map(([k, v]) => `${k}: ${fmtValue(v)}`).join(', ')
  } else if (detailText) {
    tail = detailText
  }
  return [resourceLabel(row), tail].filter(Boolean).join(' — ')
}

/** Sunucu damgası (UTC, eksiz) → Date; bozuksa null. `utils/localDay.toUtc` ile aynı kabul. */
export function eventDate(iso) {
  if (!iso) return null
  const s = String(iso).trim()
  const d = new Date(/[zZ]$|[+-]\d{2}:?\d{2}$/.test(s) ? s : s + 'Z')
  return Number.isNaN(d.getTime()) ? null : d
}

/**
 * "3 dk önce" — `act.rel.*` anahtarları (Aktivite Logu ve Son Giriş ile aynı dil). Gelecekteki
 * damga (saat kayması) "az önce" okunur; bozuk damga null. Eşik/sözcük çekirdeği ortak: utils/relativeTime.agoText.
 */
export function relativeTime(iso, t, now = Date.now()) {
  const d = eventDate(iso)
  if (!d) return null
  return agoText(d.getTime(), t, now)
}

/** "alice · güncelledi · PORT_MONITOR:7 — warningDays: 30 → 15" tarzı tek satırlık özet. */
export function actionSentence(row, t, diff) {
  const actor = row?.actor || t('audit.systemActor')
  const verb = verbFor(row?.event_type, t)
  const res = row?.resource_type
    ? `${row.resource_type}${row.resource_id ? ':' + row.resource_id : ''}`
    : (row?.resource_id || '')
  let tail = ''
  if (diff && diff.length) {
    tail = ' — ' + diff.slice(0, 2)
      .map(([f, c]) => `${f}: ${fmtValue(c?.from)} → ${fmtValue(c?.to)}`)
      .join(', ') + (diff.length > 2 ? ` (+${diff.length - 2})` : '')
  } else if (row?.failure_reason) {
    tail = ' — ' + row.failure_reason
  }
  return `${actor} · ${verb}${res ? ' · ' + res : ''}${tail}`
}
