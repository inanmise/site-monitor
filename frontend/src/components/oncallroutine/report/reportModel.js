/**
 * Nöbet rutinleri PAKET D (2026-12-11) — yönetici panosu, aylık uyum raporu, denetim izi ve görev etkinliği için saf
 * kurallar. Sunucu sözleşmesi `OnCallRoutineReportCodes.java` (listeler `routineReportContract.test.js` ile eşitlenir).
 *
 * Kural: bilinmeyen (null, okunamayan, eski sunucu) asla yeşil değildir — ton `unknown` / `neutral` döner.
 */

/** Bugünkü durum kodları, kötüden iyiye (sunucu sıralaması da bu). */
export const TODAY_STATES = Object.freeze([
  'OVERDUE', 'MISSED', 'INCOMPLETE', 'OPEN', 'COMPLETED_PARTIAL', 'COMPLETED', 'NOTHING_DUE', 'NOT_WORKDAY', 'PAUSED', 'UNKNOWN',
])
export const REVIEW_REASONS = Object.freeze(['NO_PROBLEMS_FOUND', 'MOSTLY_SKIPPED'])
export const MONTHLY_STATUSES = Object.freeze(['SENDING', 'SENT', 'SKIPPED', 'FAILED', 'UNKNOWN'])
export const MONTHLY_REASONS = Object.freeze([
  'NO_RECIPIENT', 'MAIL_OFF', 'MAINTENANCE', 'TEAM_INACTIVE', 'MODULE_HIDDEN', 'ROUTINE_DELETED', 'NOT_CONFIGURED',
  'INTERRUPTED', 'ERROR', 'RECIPIENT_INACTIVE', 'RECIPIENTS_UNREADABLE',
])
export const RECIPIENT_SOURCES = Object.freeze(['MANAGER', 'SCOPED_ADMINS', 'NONE'])
export const VERIFY_RESULTS = Object.freeze(['MATCH', 'DATA_MATCH', 'CHANGED', 'NOT_FOUND'])
/** Dosya başlığı okunamadıysa sunucunun nedeni — `unreadable` (bozuk / başka PDF) ya da `busy` (sunucu meşgul). */
export const PDF_READ_NOTES = Object.freeze(['unreadable', 'busy'])
export const AUDIT_MAX_RANGE_DAYS = 366
export const VERIFY_MAX_BYTES = 10 * 1024 * 1024
/** Uyum eşikleri (yönetici özeti bölümüyle aynı): ≥ 90 iyi, ≥ 75 dikkat, altı kötü. */
export const ON_TIME_GOOD = 90
export const ON_TIME_WARN = 75

/** Zamanında tamamlanma yüzdesinin tonu. null → `unknown` (gri, asla yeşil). */
export function onTimeTone(pct) {
  if (typeof pct !== 'number' || !Number.isFinite(pct)) return 'unknown'
  if (pct >= ON_TIME_GOOD) return 'ok'
  if (pct >= ON_TIME_WARN) return 'warn'
  return 'bad'
}

/** Bugünkü durumun tonu. Bilinmeyen kod `unknown`. */
export function todayTone(state) {
  switch (state) {
    case 'OVERDUE':
    case 'MISSED':
      return 'bad'
    case 'INCOMPLETE':
    case 'OPEN':
    case 'COMPLETED_PARTIAL':
      return 'warn'
    case 'COMPLETED':
      return 'ok'
    case 'NOTHING_DUE':
    case 'NOT_WORKDAY':
    case 'PAUSED':
      return 'neutral'
    default:
      return 'unknown'
  }
}

/** Bugünkü durumun sıra puanı (küçük = önce). Bilinmeyen kod sona. */
export function todayRank(state) {
  const i = TODAY_STATES.indexOf(state)
  return i < 0 ? TODAY_STATES.length : i
}

/**
 * Pano satırlarını sırala: `worst` (bugün kötüden iyiye, sonra uyum düşükten yükseğe, bilinmeyen sona, sonra ad),
 * `name` (Türkçe), `on_time` (düşükten yükseğe, bilinmeyen sona), `problems` (çoktan aza, bilinmeyen sona).
 */
export function sortTeams(rows, sort = 'worst') {
  const list = Array.isArray(rows) ? rows.slice() : []
  const coll = new Intl.Collator('tr', { sensitivity: 'base', numeric: true })
  const name = (r) => String(r?.team_name ?? '')
  const pct = (r) => (typeof r?.compliance?.on_time_pct === 'number' ? r.compliance.on_time_pct : null)
  const probs = (r) => (typeof r?.problems_open?.total === 'number' ? r.problems_open.total : null)
  const nullsLast = (a, b, asc) => {
    if (a == null && b == null) return 0
    if (a == null) return 1
    if (b == null) return -1
    return asc ? a - b : b - a
  }
  list.sort((a, b) => {
    let c = 0
    if (sort === 'name') c = 0
    else if (sort === 'on_time') c = nullsLast(pct(a), pct(b), true)
    else if (sort === 'problems') c = nullsLast(probs(a), probs(b), false)
    else {
      c = todayRank(a?.today?.state) - todayRank(b?.today?.state)
      if (c === 0) c = nullsLast(pct(a), pct(b), true)
    }
    return c !== 0 ? c : coll.compare(name(a), name(b))
  })
  return list
}

/** Ad süzgeci (Türkçe katlamalı, büyük-küçük harf duyarsız). */
export function filterTeams(rows, q) {
  const needle = fold(q)
  if (!needle) return Array.isArray(rows) ? rows : []
  return (Array.isArray(rows) ? rows : []).filter((r) => fold(r?.team_name).includes(needle)
    || fold(r?.responsible_name).includes(needle))
}

function fold(s) {
  return String(s ?? '').trim().replace(/İ/g, 'i').replace(/I/g, 'ı').toLocaleLowerCase('tr')
    .normalize('NFD').replace(/[̀-ͯ]/g, '')
}

/** Yüzdeyi bir ondalıkla, null → "—". */
export function pctText(v, lang = 'tr') {
  if (typeof v !== 'number' || !Number.isFinite(v)) return '—'
  const n = v.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR', { maximumFractionDigits: 1 })
  return lang === 'en' ? `${n}%` : `%${n}`
}

/** Önceki pencereye göre fark (yüzde puanı). İkisi de sayı değilse null. */
export function deltaPoints(cur, prev) {
  if (typeof cur !== 'number' || typeof prev !== 'number') return null
  return Math.round((cur - prev) * 10) / 10
}

/**
 * Haftalık eğilim (12 hafta) çubukları: her nokta 0–1 yükseklik ya da null (veri yok → boş yer, asla 0).
 * `weeks` sunucunun hafta anahtarları; `trend` satırın `{week, on_time_pct, settled}` listesi.
 */
export function trendBars(weeks, trend) {
  const byWeek = new Map((Array.isArray(trend) ? trend : []).map((p) => [p?.week, p]))
  return (Array.isArray(weeks) ? weeks : []).map((w) => {
    const p = byWeek.get(w)
    const v = p && typeof p.on_time_pct === 'number' && (p.settled ?? 0) > 0 ? p.on_time_pct : null
    return { week: w, pct: v, height: v == null ? null : Math.max(0.04, Math.min(1, v / 100)) }
  })
}

/**
 * Denetim izi aralığı: `to` bugünden sonra olamaz, `from` ≤ `to`, en çok 366 gün (sunucu kuralı).
 * Dönüş `{ from?: key, to?: key }` (i18n anahtarı) — boş nesne = geçerli.
 */
export function rangeProblems(from, to, today) {
  const out = {}
  const ok = (s) => typeof s === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(s)
  if (!ok(from)) out.from = 'or.audit.err.fromMissing'
  if (!ok(to)) out.to = 'or.audit.err.toMissing'
  if (out.from || out.to) return out
  if (ok(today) && to > today) out.to = 'or.audit.err.toFuture'
  if (from > to) out.from = 'or.audit.err.order'
  else {
    const days = Math.round((Date.parse(`${to}T00:00:00Z`) - Date.parse(`${from}T00:00:00Z`)) / 86_400_000) + 1
    if (days > AUDIT_MAX_RANGE_DAYS) out.from = 'or.audit.err.tooLong'
  }
  return out
}

/** Tarih anahtarına gün ekle (UTC; İstanbul günü anahtarları için güvenli). */
export function addDaysKey(key, n) {
  const d = new Date(`${key}T00:00:00Z`)
  if (Number.isNaN(d.getTime())) return key
  d.setUTCDate(d.getUTCDate() + n)
  return d.toISOString().slice(0, 10)
}

/** "PDF doğrula" özet girdisi: boşluk ve ':' atılır, 64 onaltılık hane olmalı. Geçersiz → null. */
export function normalizeDigest(s) {
  const v = String(s ?? '').replace(/[\s:]/g, '').toLowerCase()
  return /^[0-9a-f]{64}$/.test(v) ? v : null
}

/** Doğrulama sonucunun tonu: yalnız MATCH / DATA_MATCH yeşil; CHANGED kırmızı; NOT_FOUND / bilinmeyen uyarı. */
export function verifyTone(result) {
  // DATA_MATCH yalnız "bu özetle bir rapor üretildi" der; elinizdeki dosyanın değişmediğini KANITLAMAZ — yeşil değil
  // (2026-12-11 inceleme #5: sunucu PDF'i saklamaz, özeti yeniden hesaplayamaz).
  if (result === 'MATCH') return 'success'
  if (result === 'DATA_MATCH') return 'info'
  if (result === 'CHANGED') return 'danger'
  return 'warning'
}

/** Görev etkinlik satırındaki öneri nedenleri — yalnız bilinen kodlar. */
export function knownReasons(reasons) {
  return (Array.isArray(reasons) ? reasons : []).filter((r) => REVIEW_REASONS.includes(r))
}

/** Bir uç bu sürümde yok mu (eski pod): 404 / 405, ya da kodsuz 404. */
export function isUnsupported(res) {
  const status = res?.status ?? res?.errorInfo?.status
  return status === 405 || (status === 404 && !['TEAM_NOT_FOUND', 'ROUTINE_MODULE_HIDDEN'].includes(res?.code))
}
