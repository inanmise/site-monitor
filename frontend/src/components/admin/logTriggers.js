/**
 * Gönderim günlüğü tetikleyici etiketleri — SMTP logu ve webhook push logu için TEK kaynak (20.165.1 bugfix, UIA-14 /
 * UIA-C4). Eskiden SMTP logu 9 kodu, push logu `userpush.trigger.*` anahtarlarını tanıyordu; geri kalanı (fırtına,
 * 7/24, bekçi, yönetici özeti, kanal raporu, TLS notu düşüşü …) iki dilde de HAM kod basılıyordu.
 *
 * Kural: önce görünümün kendi sözlüğü (aynı kod iki kanalda farklı anlam taşıyabilir: SMTP `ESCALATION` = eskalasyon
 * e-postası, push `ESCALATION` = seviye yükseldi), sonra ortak sözlük, sonra diğer kanalın sözlüğü, sonra `DEPLOYMENT_*`
 * öneki; bilinmeyen kod ham
 * gösterilir (eski satırlar / sunucunun yeni bir tetikleyicisi kırılmasın). Anahtarlar AÇIKÇA yazılı — kullanılmayan
 * anahtar kapısı dinamik anahtarı göremez. Kapı: `logTriggerLabels.test.js` sunucunun tetikleyici sabitlerini okur.
 */

/** SMTP (notification_logs) tetikleyicileri. */
const SMTP_KEYS = {
  INITIAL: 'health.triggerInitial',
  ESCALATION: 'health.triggerEscalation',
  ESCALATION_STEP: 'health.triggerEscalationStep',
  DAILY_REALERT: 'health.triggerDailyRealert',
  MANUAL: 'health.triggerManual',
  RESOLUTION: 'health.triggerResolution',
  QUIET_HOURS: 'health.triggerQuietHours',
  QUIET_DIGEST: 'health.triggerQuietDigest',
  SYSTEM_MAINTENANCE: 'health.triggerSystemMaintenance',
  TEST: 'logtrig.TEST',
  // Nöbet Rutinleri (2026-11-26): tamamlandı ve nöbet devri postaları takım adresine; hatırlatma yalnız push (posta yok)
  ONCALL_ROUTINE_DONE: 'logtrig.ONCALL_ROUTINE_DONE',
  ONCALL_ROUTINE_REMINDER: 'logtrig.ONCALL_ROUTINE_REMINDER',
  ONCALL_ROUTINE_HANDOVER: 'logtrig.ONCALL_ROUTINE_HANDOVER',
  // Paket D (2026-12-11): ayın 1'i aylık uyum raporu (takım yöneticisine, PDF ekli)
  ONCALL_ROUTINE_MONTHLY: 'logtrig.ONCALL_ROUTINE_MONTHLY',
  // Nöbet Rutinleri — Kişiye bildir (2026-12-02): elle bildirim, gördüm hatırlatması, çözüldü, yanıt özeti, sorumlu atama
  ONCALL_ROUTINE_SHARE: 'logtrig.ONCALL_ROUTINE_SHARE',
  ONCALL_ROUTINE_SHARE_REMINDER: 'logtrig.ONCALL_ROUTINE_SHARE_REMINDER',
  ONCALL_ROUTINE_PROBLEM_RESOLVED: 'logtrig.ONCALL_ROUTINE_PROBLEM_RESOLVED',
  ONCALL_ROUTINE_PROBLEM_REPLY: 'logtrig.ONCALL_ROUTINE_PROBLEM_REPLY',
  ONCALL_ROUTINE_PROBLEM_ASSIGNED: 'logtrig.ONCALL_ROUTINE_PROBLEM_ASSIGNED',
  ONCALL_ROUTINE_SLA: 'logtrig.ONCALL_ROUTINE_SLA',   // paket B (2026-12-11): sorun çözüm süresi aşıldı
  // Paket N-C (2026-12-25): gün sonu Teams / Slack özeti (bildirim grubu kanalı) ve eksik / kaçan gün müdür postası
  ONCALL_ROUTINE_SUMMARY: 'logtrig.ONCALL_ROUTINE_SUMMARY',
  ONCALL_ROUTINE_MANAGER: 'logtrig.ONCALL_ROUTINE_MANAGER',
  // Kişi yaşam döngüsü (Y2, 2026-12-03): AD eşitlemesi bildirimi, paylaşım süresi hatırlatması, test postaları
  AD_ACCOUNT_SYNC: 'logtrig.AD_ACCOUNT_SYNC',
  TEAM_ACCESS_EXPIRY: 'logtrig.TEAM_ACCESS_EXPIRY',
  NOTIFICATION_GROUP_TEST: 'logtrig.NOTIFICATION_GROUP_TEST',
  TEAM_EMAIL_TEST: 'logtrig.TEAM_EMAIL_TEST',
  // Hatırlatmalar (2026-12-11): ön uyarı, günü geldi, gecikti, yöneticiye bildirim, geçerlilik sorusu
  REMINDER_PRE: 'logtrig.REMINDER_PRE',
  REMINDER_DUE: 'logtrig.REMINDER_DUE',
  REMINDER_OVERDUE: 'logtrig.REMINDER_OVERDUE',
  REMINDER_ESCALATION: 'logtrig.REMINDER_ESCALATION',
  REMINDER_VALIDITY: 'logtrig.REMINDER_VALIDITY',
  // Yıl Özeti (2026-12-31): yalnız genel yöneticinin kendine gönderdiği deneme postası
  YEAR_REVIEW_TEST: 'logtrig.YEAR_REVIEW_TEST',
}

/** Push (user_push_deliveries) tetikleyicileri. */
const PUSH_KEYS = {
  OPEN: 'userpush.trigger.OPEN',
  ESCALATION: 'userpush.trigger.ESCALATION',
  RE_ALERT: 'userpush.trigger.RE_ALERT',
  RESOLVE: 'userpush.trigger.RESOLVE',
  RESEND: 'userpush.trigger.RESEND',
  TEST: 'userpush.trigger.TEST',
  WEAK_ALGO: 'userpush.trigger.WEAK_ALGO',
  WEEKLY_REPORT: 'userpush.trigger.WEEKLY_REPORT',
  STORM: 'userpush.trigger.STORM',
  STORM_RESOLVED: 'userpush.trigger.STORM_RESOLVED',
  SCRIPTED_DISABLED: 'userpush.trigger.SCRIPTED_DISABLED',
  OVERFLOW_SUMMARY: 'userpush.trigger.OVERFLOW_SUMMARY',
  ESCALATION_STEP: 'userpush.trigger.ESCALATION_STEP',
  ACK_EXPIRED: 'userpush.trigger.ACK_EXPIRED',
  ACK: 'userpush.trigger.ACK',   // İ1 madde 4 (2026-12-03): sahiplenme bildirimi push'u
  // Nöbet Rutinleri (2026-11-26): tamamlandı (takım üyelerine), hatırlatma (YALNIZ nöbetçiye), nöbet devri (takım üyelerine)
  ONCALL_ROUTINE_DONE: 'userpush.trigger.ONCALL_ROUTINE_DONE',
  ONCALL_ROUTINE_REMINDER: 'userpush.trigger.ONCALL_ROUTINE_REMINDER',
  ONCALL_ROUTINE_HANDOVER: 'userpush.trigger.ONCALL_ROUTINE_HANDOVER',
  // Nöbet Rutinleri — Kişiye bildir (2026-12-02)
  ONCALL_ROUTINE_SHARE: 'userpush.trigger.ONCALL_ROUTINE_SHARE',
  ONCALL_ROUTINE_SHARE_REMINDER: 'userpush.trigger.ONCALL_ROUTINE_SHARE_REMINDER',
  ONCALL_ROUTINE_PROBLEM_RESOLVED: 'userpush.trigger.ONCALL_ROUTINE_PROBLEM_RESOLVED',
  ONCALL_ROUTINE_PROBLEM_REPLY: 'userpush.trigger.ONCALL_ROUTINE_PROBLEM_REPLY',
  ONCALL_ROUTINE_PROBLEM_ASSIGNED: 'userpush.trigger.ONCALL_ROUTINE_PROBLEM_ASSIGNED',
  ONCALL_ROUTINE_SLA: 'userpush.trigger.ONCALL_ROUTINE_SLA',
}

/** Her iki günlükte de aynı anlamdaki tetikleyiciler. */
const COMMON_KEYS = {
  STORM: 'logtrig.STORM',
  STORM_INITIAL: 'logtrig.STORM_INITIAL',
  STORM_REALERT: 'logtrig.STORM_REALERT',
  STORM_RESOLVE: 'logtrig.STORM_RESOLVE',
  RESOLVE: 'userpush.trigger.RESOLVE',
  NOC_OPEN: 'logtrig.NOC_OPEN',
  NOC_RESOLVE: 'logtrig.NOC_RESOLVE',
  NOC_STORM: 'logtrig.NOC_STORM',
  NOC_STORM_UPDATE: 'logtrig.NOC_STORM_UPDATE',
  NOC_STORM_RESOLVE: 'logtrig.NOC_STORM_RESOLVE',
  NOC_TEST: 'logtrig.NOC_TEST',
  WATCHDOG: 'logtrig.WATCHDOG',
  WATCHDOG_TEST: 'logtrig.WATCHDOG_TEST',
  EXECUTIVE_SUMMARY: 'logtrig.EXECUTIVE_SUMMARY',
  EXECUTIVE_SUMMARY_TEST: 'logtrig.EXECUTIVE_SUMMARY_TEST',
  EXECUTIVE_SUMMARY_REVIEW: 'logtrig.EXECUTIVE_SUMMARY_REVIEW',
  INCIDENT_ACTION: 'logtrig.INCIDENT_ACTION',
  INCIDENT_NOTIFY: 'logtrig.INCIDENT_NOTIFY',
  NEW_DEVICE: 'logtrig.NEW_DEVICE',
  NETWORK_OUTAGE: 'logtrig.NETWORK_OUTAGE',
  ACK_EXPIRED: 'logtrig.ACK_EXPIRED',   // süreli onayın süresi doldu — hatırlatma (2026-11-19): e-posta + push
  ACK_NOTICE: 'logtrig.ACK_NOTICE',     // İ1 madde 4: sahiplenme bildirimi KARAR satırı (e-posta yok — push sayısı / atlama nedeni)
  FLAP_DIGEST: 'logtrig.FLAP_DIGEST',   // İ2 §14: titreşim freninin saatlik özeti
  AUTO_RAISE: 'logtrig.AUTO_RAISE',     // İ2 §8: uzayan kesinti alarmının otomatik seviye yükseltmesi
  UNREACHED_NET: 'logtrig.UNREACHED_NET', // İ2 §11: kimseye ulaşmayan alarm güvenlik ağı
  MAINTENANCE_VERIFY: 'logtrig.MAINTENANCE_VERIFY', // İ2 §10: bakım sonu doğrulama özeti
  TLS_GRADE_DROP: 'userpush.trigger.TLS_GRADE_DROP',
  CERT_INTERMEDIATE_EXPIRY: 'userpush.trigger.CERT_INTERMEDIATE_EXPIRY',   // ara sertifika bitiş bildirimi (2026-12-03): e-posta + push
  DBQUERY_PASSWORD_EXPIRY: 'userpush.trigger.DBQUERY_PASSWORD_EXPIRY',   // V-A: veritabanı hesabı parola bitişi (e-posta + push)
  PQC_COUNTDOWN: 'userpush.trigger.PQC_COUNTDOWN',     // kuantum geçişi geri sayımı (paket E, 2026-12-12): e-posta + push
  PQC_REGRESSION: 'userpush.trigger.PQC_REGRESSION',   // kuantum hazırlığı gerilemesi (paket E): e-posta + push
  PQC_RECOVERY: 'userpush.trigger.PQC_RECOVERY',       // kuantum hazırlığı düzeldi (paket G1, 2026-12-12): e-posta + push
  PQC_WEEKLY: 'userpush.trigger.PQC_WEEKLY',           // kuantum haftalık takım özeti (paket G1): e-posta + push
  ONCALL_WEEKLY: 'userpush.trigger.ONCALL_WEEKLY',   // haftalık nöbet bildirimi (2026-11-15): e-posta + push
  ONCALL_START: 'userpush.trigger.ONCALL_START',   // kişisel nöbet başlangıç hatırlatması (İ3 §12, 2026-12-03): e-posta + push
  MYDASH_SUMMARY: 'logtrig.MYDASH_SUMMARY',   // Kişisel Panom sabah özeti (P-D, 2026-12-25): yalnız e-posta
  DOMAIN_EXPIRY_REMINDER: 'userpush.trigger.DOMAIN_EXPIRY_REMINDER',
  TECH_ERROR_REPORT: 'logtrig.TECH_ERROR_REPORT',
  TECH_ERROR_REPORT_TEST: 'logtrig.TECH_ERROR_REPORT_TEST',
  TECH_ERROR_REMINDER: 'userpush.trigger.TECH_ERROR_REMINDER',
  TECH_ERROR_APPROVAL: 'userpush.trigger.TECH_ERROR_APPROVAL',
  TECH_ERROR_APPROVAL_REMINDER: 'userpush.trigger.TECH_ERROR_APPROVAL_REMINDER',
  TECH_ERROR_DECISION: 'userpush.trigger.TECH_ERROR_DECISION',
  TECH_ERROR_SENT: 'userpush.trigger.TECH_ERROR_SENT',
  TECH_ERROR_SEND_FAILED: 'userpush.trigger.TECH_ERROR_SEND_FAILED',
  CERT_INVENTORY_REPORT: 'logtrig.CERT_INVENTORY_REPORT',
  WEEKLY_REPORT_REMINDER: 'logtrig.WEEKLY_REPORT_REMINDER',   // çok pod R2a (MP-42): takım başına karar izi
  CERT_INVENTORY_REPORT_TEST: 'logtrig.CERT_INVENTORY_REPORT_TEST',
  LOGIN_ANOMALY_TEST: 'logtrig.LOGIN_ANOMALY_TEST',
  WEBHOOK_TEST: 'logtrig.WEBHOOK_TEST',
  OVERFLOW_SUMMARY: 'userpush.trigger.OVERFLOW_SUMMARY',
  ESCALATION_STEP: 'health.triggerEscalationStep',
  TEST: 'logtrig.TEST',
  DEPLOYMENT_UPGRADE: 'logtrig.DEPLOYMENT_UPGRADE',
  DEPLOYMENT_ROLLBACK: 'logtrig.DEPLOYMENT_ROLLBACK',
  // Alarm iletimi (2026-11-05): iletim eklenince alıcılara giden tek seferlik bilgi postası + push
  ALERT_FORWARD_ADDED: 'userpush.trigger.ALERT_FORWARD_ADDED',
}

/** Kapının ve süzgeç listelerinin okuduğu bilinen kodlar (her iki görünüm). */
export const KNOWN_TRIGGER_CODES = Object.freeze([...new Set([
  ...Object.keys(SMTP_KEYS), ...Object.keys(PUSH_KEYS), ...Object.keys(COMMON_KEYS),
])])

/** Kodun i18n anahtarı (kind: 'smtp' | 'push'); bilinmiyorsa null. */
export function triggerKey(code, kind = 'smtp') {
  if (!code) return null
  const own = kind === 'push' ? PUSH_KEYS : SMTP_KEYS
  const other = kind === 'push' ? SMTP_KEYS : PUSH_KEYS
  if (own[code]) return own[code]
  if (COMMON_KEYS[code]) return COMMON_KEYS[code]
  if (other[code]) return other[code]   // diğer kanalın kodu bu günlükte görünürse de ham basılmaz
  if (/^DEPLOYMENT_[A-Z_]+$/.test(code)) return 'logtrig.DEPLOYMENT'
  return null
}

/** Ekrandaki etiket: bilinen kod çevrilir, bilinmeyen ham gösterilir, boş "—". */
export function triggerText(code, t, kind = 'smtp') {
  if (!code) return '—'
  const k = triggerKey(code, kind)
  if (!k) return code
  const v = t(k)
  return v === k ? code : v
}
