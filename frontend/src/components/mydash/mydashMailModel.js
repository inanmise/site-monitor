/**
 * Kişisel Panom sabah özeti aboneliği (P-D, 2026-12-25) — saf kurallar. Sunucu kuralının istemci ikizi
 * (`MydashMailController` / `MydashMailRules`): saat SS:DD, en çok 5 kayıtlı görünüm, yalnız adres tabanlı listeler.
 * Kayıt yalnız DEĞİŞEN alanları + `version` gönderir; değişiklik yoksa istek gönderilmez.
 */
import { URL_VIEW_TABS } from '../../hooks/userPrefsModel.js'

export const MAX_VIEWS = 5
export const DEFAULT_TIME = '08:00'
export const MAIN_ID = 'main'
const TIME_RE = /^([01]\d|2[0-3]):([0-5]\d)$/

export const viewKey = (v) => `${v?.list ?? ''}\u0000${v?.name ?? ''}`

export function validTime(t) {
  return typeof t === 'string' && TIME_RE.test(t)
}

/** Sunucu yanıtından form durumu (bilinmeyen / bozuk değerler varsayılana döner). */
export function formFromData(data) {
  const d = data || {}
  const views = Array.isArray(d.saved_views)
    ? d.saved_views.filter((v) => v && typeof v.list === 'string' && typeof v.name === 'string' && URL_VIEW_TABS.includes(v.list))
      .slice(0, MAX_VIEWS).map((v) => ({ list: v.list, name: v.name }))
    : []
  return {
    enabled: d.enabled === true,
    time: validTime(d.time) ? d.time : DEFAULT_TIME,
    weekdaysOnly: d.weekdays_only !== false,
    dashboardId: typeof d.dashboard_id === 'string' && d.dashboard_id ? d.dashboard_id : MAIN_ID,
    views,
  }
}

function sameViews(a, b) {
  if (a.length !== b.length) return false
  return a.every((v, i) => viewKey(v) === viewKey(b[i]))
}

/** Değişen alanlar + sürüm; hiçbir şey değişmediyse `null` (istek gönderilmez). */
export function changedBody(form, base, version) {
  const body = {}
  if (form.enabled !== base.enabled) body.enabled = form.enabled
  if (form.time !== base.time) body.time = form.time
  if (form.weekdaysOnly !== base.weekdaysOnly) body.weekdays_only = form.weekdaysOnly
  if (form.dashboardId !== base.dashboardId) body.dashboard_id = form.dashboardId
  if (!sameViews(form.views, base.views)) body.saved_views = form.views.map((v) => ({ list: v.list, name: v.name }))
  if (!Object.keys(body).length) return null
  body.version = Number.isInteger(version) && version >= 0 ? version : 0
  return body
}

/** İstemci doğrulaması — alan → i18n anahtarı (sunucu kuralıyla aynı). */
export function validateForm(form) {
  const errors = {}
  if (!validTime(form.time)) errors.time = 'mydash.mail.err.time'
  if (form.views.length > MAX_VIEWS) errors.saved_views = 'mydash.mail.err.tooManyViews'
  return errors
}

/** Görünüm seçimini aç / kapat — en çok MAX_VIEWS; dolunca yeni seçim eklenmez (aynı dizi döner). */
export function toggleView(views, view) {
  const k = viewKey(view)
  if (views.some((v) => viewKey(v) === k)) return views.filter((v) => viewKey(v) !== k)
  if (views.length >= MAX_VIEWS) return views
  return [...views, { list: view.list, name: view.name }]
}

/**
 * Seçenek listesi: sunucunun önerdiği görünümler + kayıtlı (ama artık tercihlerde olmayan) seçimler. Kayıtlı ama seçenekte
 * olmayan görünüm "artık yok" diye işaretlenir (kaldırılabilir, yeniden seçilemez).
 */
export function viewOptions(options, selected) {
  const out = []
  const seen = new Set()
  for (const o of Array.isArray(options) ? options : []) {
    if (!o || typeof o.list !== 'string' || typeof o.name !== 'string' || !URL_VIEW_TABS.includes(o.list)) continue
    const k = viewKey(o)
    if (seen.has(k)) continue
    seen.add(k)
    out.push({ list: o.list, name: o.name, missing: false })
  }
  for (const s of selected || []) {
    const k = viewKey(s)
    if (seen.has(k)) continue
    seen.add(k)
    out.push({ list: s.list, name: s.name, missing: true })
  }
  return out
}

/**
 * Son gönderimin görünümü: ton + metin anahtarı. Bilinmeyen sonuç asla yeşil değil; ham SMTP metni gösterilmez (yalnız
 * sunucunun neden kodu).
 */
export const LAST_REASONS = Object.freeze(['queued', 'no_email', 'maintenance', 'inactive', 'mail_off', 'failed', 'skipped'])
/** Atlanmış gönderimin kendi metni olan nedenleri (diğerleri "atlandı" genel metni). */
export const SKIP_REASONS = Object.freeze(['no_email', 'maintenance', 'inactive', 'mail_off'])

export function lastView(last) {
  if (!last || typeof last !== 'object') return null
  const reason = LAST_REASONS.includes(last.reason) ? last.reason : null
  switch (last.status) {
    case 'SENT': return { tone: reason === 'queued' ? 'info' : 'success', key: reason === 'queued' ? 'mydash.mail.last.queued' : 'mydash.mail.last.sent' }
    case 'SENDING': return { tone: 'info', key: 'mydash.mail.last.sending' }
    case 'SKIPPED': return { tone: 'warning', key: SKIP_REASONS.includes(reason) ? `mydash.mail.last.skipped.${reason}` : 'mydash.mail.last.skipped.other' }
    case 'FAILED': return { tone: 'danger', key: 'mydash.mail.last.undelivered' }
    case 'UNKNOWN': return { tone: 'neutral', key: 'mydash.mail.last.unknown' }
    default: return { tone: 'neutral', key: 'mydash.mail.last.unknown' }
  }
}

/** Yanıt eski sürüm podundan mı (uç yok): 404 / 405, ya da kodsuz 404. */
export function isUnsupported(res) {
  const s = res?.status
  if (s === 405) return true
  if (s === 404) return true
  return false
}

/** 400 alan hatası → {alan: ileti}. */
export function serverFieldErrors(res) {
  if (!res || res.success !== false || res.status !== 400) return {}
  const field = typeof res.field === 'string' ? res.field : null
  if (!field) return {}
  const msg = typeof res.error === 'string' && res.error ? res.error : (typeof res.message === 'string' ? res.message : '')
  return msg ? { [field]: msg } : {}
}
