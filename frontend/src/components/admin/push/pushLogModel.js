// Webhook Push Gönderim Logu — sabitler ve saf yardımcılar (2026-10-01 yeniden tasarımında PushLogView'dan ayrıldı).
import { CheckCircle, XCircle, MinusCircle, Clock, Ban, HelpCircle } from 'lucide-react'
import { readUrlParam } from '../../../hooks/useUrlQuerySync.js'
import { triggerText } from '../logTriggers.js'

export const RANGES = ['24h', '7d', '30d']
export const STATUSES = ['SENT', 'FAILED', 'PENDING', 'BLOCKED', 'SKIPPED']
/** Push tetikleyici sözlüğü (UserPushService): mevcut `userpush.trigger.*` etiketleri; bilinmeyen ham gösterilir. */
export const TRIGGERS = ['OPEN', 'ESCALATION', 'RE_ALERT', 'RESOLVE', 'RESEND', 'TEST', 'WEAK_ALGO', 'WEEKLY_REPORT',
  // 2026-10-04: fırtına / takım bildirimleri + saat tavanı özeti + eskalasyon adımı push'u
  'STORM', 'STORM_RESOLVED', 'SCRIPTED_DISABLED', 'DOMAIN_EXPIRY_REMINDER', 'OVERFLOW_SUMMARY', 'ESCALATION_STEP',
  // 2026-10-17 (12. sürüm): kanal teknik hata raporu dönem hatırlatması (takım push'u)
  'TECH_ERROR_REMINDER',
  // 2026-10-18: teknik hata raporu onay isteği / onay hatırlatması / karar / gönderildi / gönderilemedi
  'TECH_ERROR_APPROVAL', 'TECH_ERROR_APPROVAL_REMINDER', 'TECH_ERROR_DECISION', 'TECH_ERROR_SENT', 'TECH_ERROR_SEND_FAILED',
  // 20.165.1 (UIA-C4): TLS notu düşüş bildirimi (TlsGradeDropNotifier takım push'u) süzülebilir
  'TLS_GRADE_DROP',
  // 2026-12-03: ara sertifika bitiş bildirimi (IntermediateExpiryNotifier takım push'u)
  'CERT_INTERMEDIATE_EXPIRY',
  // V-A: veritabanı hesabının parola bitişi (DbPasswordExpiryNotifier takım push'u)
  'DBQUERY_PASSWORD_EXPIRY',
  // 2026-12-12 (kuantum geçişi paket E): geri sayım ve gerileme bildirimleri (PqcNoticeService takım push'u)
  'PQC_COUNTDOWN', 'PQC_REGRESSION', 'PQC_RECOVERY', 'PQC_WEEKLY',
  // 2026-11-05: alarm iletimi bilgi bildirimi (iletime eklenen alıcı takıma / üyelere tek seferlik push)
  'ALERT_FORWARD_ADDED',
  // 2026-11-15: haftalık nöbet bildirimi (takım üyelerine push)
  'ONCALL_WEEKLY',
  // 2026-12-03 (İ3 §12): kişisel nöbet başlangıç hatırlatması (kişinin kendisine push)
  'ONCALL_START',
  // 2026-11-19: süreli onayın süresi doldu — alarm hâlâ açık, hatırlatma
  'ACK_EXPIRED',
  // 2026-12-03 (İ1 madde 4): sahiplenme bildirimi — alarmın push'unu almış kişilere "X sahiplendi"
  'ACK',
  // 2026-11-26: Nöbet Rutinleri — tamamlandı, hatırlatma (nöbetçiye), nöbet devri
  'ONCALL_ROUTINE_DONE', 'ONCALL_ROUTINE_REMINDER', 'ONCALL_ROUTINE_HANDOVER',
  // 2026-12-02: Nöbet Rutinleri — Kişiye bildir (elle bildirim, gördüm hatırlatması, çözüldü, yanıt, sorumlu atama)
  'ONCALL_ROUTINE_SHARE', 'ONCALL_ROUTINE_SHARE_REMINDER', 'ONCALL_ROUTINE_PROBLEM_RESOLVED', 'ONCALL_ROUTINE_PROBLEM_REPLY',
  'ONCALL_ROUTINE_PROBLEM_ASSIGNED',
  // 2026-12-11: Hatırlatmalar — ön uyarı, günü geldi, gecikti, yöneticiye bildirim, geçerlilik sorusu
  'REMINDER_PRE', 'REMINDER_DUE', 'REMINDER_OVERDUE', 'REMINDER_ESCALATION', 'REMINDER_VALIDITY']
export const LEVELS = ['CRITICAL', 'HIGH', 'WARNING', 'INFO']
export const ERROR_CLASSES = ['AUTH', 'NOT_FOUND', 'RATE', 'SERVER', 'CLIENT', 'CONFIG', 'TIMEOUT', 'CONNECT', 'OTHER']
/** Sunucunun kabul ettiği sıralama alanları (PushLogController). */
export const SORT_FIELDS = ['at', 'team', 'user', 'monitor', 'level', 'trigger', 'status']
export const REFRESH_MS = 60_000
export const DEFAULT_SORT = 'at,desc'

export const STATUS_META = {
  SENT:    { Icon: CheckCircle, tone: 'success', key: 'health.statusSent' },
  FAILED:  { Icon: XCircle,     tone: 'danger',  key: 'health.statusFailed' },
  PENDING: { Icon: Clock,       tone: 'muted',   key: 'pl.statusPending' },
  BLOCKED: { Icon: Ban,         tone: 'danger',  key: 'pl.statusBlocked' },
  SKIPPED: { Icon: MinusCircle, tone: 'muted',   key: 'health.statusSkipped' },
  UNKNOWN: { Icon: HelpCircle,  tone: 'muted',   key: 'health.statusUnknown' },
}
/** Grafik renkleri (gönderildi / başarısız / kuyrukta / atlandı). */
export const SERIES_COLORS = { sent: '#059669', failed: '#dc2626', pending: '#d97706', skipped: '#a1a1aa' }

/** Tetikleyici etiketi — sözlük `../logTriggers.js` (SMTP + push tek kaynak, 20.165.1); bilinmeyen ham gösterilir. */
export function triggerLabel(trigger, t) {
  return triggerText(trigger, t, 'push')
}

/** Durum etiketi — anahtarlar AÇIKÇA yazılı (kullanılmayan anahtar kapısı dinamik anahtarı göremez). */
export function statusLabel(kind, t) {
  return {
    SENT: t('health.statusSent'), FAILED: t('health.statusFailed'), PENDING: t('pl.statusPending'),
    BLOCKED: t('pl.statusBlocked'), SKIPPED: t('health.statusSkipped'),
  }[kind] ?? t('health.statusUnknown')
}

export function toIso(d) { return d instanceof Date && !isNaN(d) ? d.toISOString().slice(0, 19) : null }
export function fromIso(s) {
  if (!s) return null
  const str = String(s)
  const d = new Date(/[zZ]|[+-]\d\d:?\d\d$/.test(str) ? str : str + 'Z')   // sunucu UTC'yi "Z"siz yazar
  return isNaN(d) ? null : d
}
export function rangeFrom(range, now = new Date()) {
  const ms = range === '24h' ? 24 * 3600e3 : range === '30d' ? 30 * 86400e3 : 7 * 86400e3
  return new Date(now.getTime() - ms)
}

export const EMPTY_FILTERS = {
  range: '7d', from: null, to: null, status: '', trigger: '', teamId: '', errorClass: '', level: '',
  username: '', monitorType: '', q: '', sort: DEFAULT_SORT,
}

/** Başlangıç süzgeçleri: `initial` (kart / derin bağlantı) ya da URL (`p_*`). */
export function readInitial(initial) {
  const p = (k, fb = '') => initial?.[k] ?? readUrlParam('p_' + k, fb)
  const range = p('range', '') || (p('from') ? 'custom' : '7d')
  return {
    range,
    from: fromIso(p('from')) ?? (range === 'custom' ? rangeFrom('7d') : null),
    to: fromIso(p('to')),
    status: p('status'), trigger: p('trigger'), teamId: p('team'), errorClass: p('cls'), level: p('level'),
    username: p('user'), monitorType: p('mtype'), q: p('q'),
    sort: p('sort', DEFAULT_SORT),
  }
}

/** Yeniden kuyruğa alınabilir mi (yalnız başarısız / engellenmiş). */
export const retryable = (x) => x?.kind === 'FAILED' || x?.kind === 'BLOCKED'

/** Teslimat sağlığı tonu (başarı oranı): ≥ 99 iyi, ≥ 90 uyarı, altı kötü; veri yoksa nötr. */
export function rateTone(rate) {
  if (rate == null || rate === '') return 'neutral'
  const r = Number(rate)
  return r >= 99 ? 'ok' : r >= 90 ? 'warn' : 'bad'
}

/** İki UTC zaman arası süre (ms); biri yoksa null. */
export function gapMs(fromS, toS) {
  const a = fromIso(fromS), b = fromIso(toS)
  return a && b ? Math.max(0, b.getTime() - a.getTime()) : null
}
