// Kuantum haftalık takım özeti (paket G1, 2026-12-12) — saf kurallar. Sunucu: PqcWeeklyController / PqcWeeklySummaryService.
import { NOTICE_DAYS, NOTICE_TIME_RE, istanbulParts } from '../../admin/oncall/oncallModel.js'

/** Sunucunun neden kodları (PqcWeeklySummaryService.REASONS ile aynı sıra — test Java'dan okur). */
export const WEEKLY_REASONS = Object.freeze([
  'NO_TEAM', 'TEAM_INACTIVE', 'CHANNELS_OFF', 'NO_CERTS', 'NO_RECIPIENT', 'MAINTENANCE', 'MISSED', 'INTERRUPTED', 'ERROR',
])
/** Bildirim satırı durumları (PqcWeeklySummaryService ST_*). */
export const WEEKLY_STATUSES = Object.freeze(['SENDING', 'SENT', 'SKIPPED', 'FAILED', 'UNKNOWN'])
export const WEEKLY_DAYS = NOTICE_DAYS
export const DEFAULT_DAY = 1
export const DEFAULT_TIME = '09:00'

/** Sunucu satırı → form. Eksik / bozuk değer varsayılana düşer (sunucu da aynı okur). */
export function formOf(row) {
  const day = Number(row?.day)
  const time = typeof row?.time === 'string' && NOTICE_TIME_RE.test(row.time) ? row.time : DEFAULT_TIME
  return {
    enabled: row?.enabled === true,
    mail: row?.mail !== false,
    push: row?.push !== false,
    day: NOTICE_DAYS.includes(day) ? day : DEFAULT_DAY,
    time,
  }
}

/** Yalnız değişen alanlar (sunucu yalnız gönderilenleri yazar). Değişiklik yoksa boş nesne. */
export function weeklyChanges(form, row) {
  const base = formOf(row)
  const out = {}
  for (const k of ['enabled', 'mail', 'push', 'day', 'time']) {
    if (form?.[k] !== base[k]) out[k] = form[k]
  }
  return out
}

/** İstemci doğrulaması — sunucu kuralının ikizi. Anahtar = alan, değer = i18n anahtarı. */
export function weeklyProblems(form) {
  const p = {}
  if (!NOTICE_TIME_RE.test(String(form?.time ?? ''))) p.time = 'pqc.wk.err.time'
  if (form?.enabled && !form.mail && !form.push) p.channels = 'pqc.wk.err.channels'
  return p
}

/** Son gönderim satırının görünümü: durum etiketi + ton + neden anahtarı (bilinmeyen kod genel metin). */
export function lastView(last) {
  if (!last || typeof last !== 'object') return null
  const status = WEEKLY_STATUSES.includes(last.status) ? last.status : 'UNKNOWN'
  const reason = typeof last.reason === 'string' && last.reason ? last.reason : null
  return {
    status,
    statusKey: `pqc.wk.status.${status}`,
    tone: status === 'SENT' ? 'success' : status === 'FAILED' || status === 'UNKNOWN' ? 'danger' : status === 'SENDING' ? 'info' : 'neutral',
    reasonKey: reason ? (WEEKLY_REASONS.includes(reason) ? `pqc.wk.reason.${reason}` : 'pqc.wk.reason.other') : null,
    week: typeof last.week === 'string' ? last.week : null,
    at: istanbulParts(last.at),
  }
}

/** Sıradaki gönderim: kapalı → off, zamanı geçmiş ama gönderilmemiş → soon, yoksa İstanbul saatiyle zaman. */
export function nextView(row, now = Date.now()) {
  if (!row?.enabled) return { kind: 'off' }
  const at = row?.next_at ? Date.parse(row.next_at) : NaN
  if (!Number.isFinite(at)) return { kind: 'unknown' }
  if (at <= now) return { kind: 'soon' }
  const parts = istanbulParts(row.next_at)
  return parts ? { kind: 'at', ...parts } : { kind: 'unknown' }
}

/** Liste okuma sonucu sınıfı: eski pod (404 / 405 — bizim kodumuz değil) "bu sürümde yok", 403 yetki yok, diğerleri hata. */
export function readFailureKind(res) {
  const status = Number(res?.errorInfo?.status ?? res?.status)
  if (status === 405) return 'unsupported'
  if (status === 404 && (res?.code ?? res?.errorInfo?.code) !== 'TEAM_NOT_FOUND') return 'unsupported'
  if (status === 403) return 'forbidden'
  return 'failed'
}

/** Kaydetme sonucu: alan hatası (`field`), yetki, bulunamadı, eski pod ya da genel hata. */
export function saveOutcome(res) {
  if (res?.success) return { kind: 'ok', changed: res?.data?.changed !== false }
  const status = Number(res?.errorInfo?.status ?? res?.status)
  const code = res?.code ?? res?.errorInfo?.code
  const field = res?.field ?? (res?.fields ? Object.keys(res.fields)[0] : null)
  if (status === 400 && field) return { kind: 'field', field, message: res?.error || res?.message || null }
  if (status === 403) return { kind: 'forbidden', message: res?.error || null }
  if (status === 404 && code === 'TEAM_NOT_FOUND') return { kind: 'gone' }
  if (status === 404 || status === 405) return { kind: 'unsupported' }
  return { kind: 'failed', message: res?.error || res?.message || null }
}

/** Liste özeti: kaç takımda açık, kaç takımı düzenleyebilir. */
export function summary(teams) {
  const list = Array.isArray(teams) ? teams : []
  return {
    total: list.length,
    enabled: list.filter((r) => r?.enabled === true).length,
    editable: list.filter((r) => r?.can_edit === true).length,
  }
}
