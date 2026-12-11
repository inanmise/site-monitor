/**
 * Herkese açık SSL / TLS / PQC denetleyicisinin (`/check`) saf yardımcıları. Sunucu uç noktası `/api/public/tls-check`
 * (PublicTlsCheckController) — oturum çerezi GÖNDERİLMEZ (`credentials: 'omit'`): sayfa login'siz çalışır ve oturumlu
 * kullanıcının kimliği bu uca taşınmaz.
 */

import { timedFetch, isAbortish } from '../utils/timedFetch.js'

export const PUBLIC_CHECK_PATH = '/check'
export const PUBLIC_CHECK_API = '/api/public/tls-check'
export const PUBLIC_CHECK_CONFIG_API = '/api/public/tls-check/config'

/** Yol public denetleyici sayfası mı (sondaki eğik çizgi yok sayılır). */
export function isPublicCheckPath(pathname) {
  return (String(pathname ?? '').replace(/\/+$/, '') || '/') === PUBLIC_CHECK_PATH
}

/** `?proxy=1` (ya da `true`) → proxy üzerinden denetim istendi. */
export function publicCheckProxyFromSearch(search) {
  try {
    const v = (new URLSearchParams(search ?? '').get('proxy') || '').trim().toLowerCase()
    return v === '1' || v === 'true'
  } catch {
    return false
  }
}

/**
 * Sayfa ayarı: `{ proxyAvailable, proxyAddress, apmLinks: [{label, url}] }`. Okunamazsa proxy yok, şerit yok — sayfa
 * yine çalışır. Yalnız http(s) bağlantılar geçer (sunucu da süzer).
 */
export async function fetchPublicCheckConfig(signal, fetchImpl = globalThis.fetch) {
  const empty = { proxyAvailable: false, proxyAddress: null, apmLinks: [], apmName: null }
  try {
    const res = await fetchImpl(PUBLIC_CHECK_CONFIG_API, { credentials: 'omit', headers: { Accept: 'application/json' }, signal })
    if (!res.ok) return empty
    const d = (await res.json())?.data || {}
    const links = Array.isArray(d.apm_links) ? d.apm_links.filter((l) => l && typeof l.label === 'string'
      && /^https?:\/\//i.test(String(l.url || ''))) : []
    const apmName = typeof d.apm_name === 'string' && d.apm_name.trim() ? d.apm_name.trim() : null
    return { proxyAvailable: !!d.proxy_available, proxyAddress: d.proxy_address || null, apmLinks: links, apmName }
  } catch {
    return empty
  }
}

/** `?host=` değeri (kırpılmış; yoksa boş dize). */
export function publicCheckHostFromSearch(search) {
  try {
    return (new URLSearchParams(search ?? '').get('host') || '').trim().slice(0, 2048)
  } catch {
    return ''
  }
}

/**
 * Denetimi çağırır. Dönüş: `{ data }` ya da `{ error }` (sunucunun dile göre yazdığı ileti; yoksa genel ileti).
 * Ağ hatası / iptal fırlatmaz. `fetchImpl` testler içindir.
 */
export async function fetchPublicTlsCheck(host, lang, signal, { proxy = false, fetchImpl = globalThis.fetch } = {}) {
  const fallback = lang === 'en' ? 'The check could not be completed. Please try again.'
    : 'Denetim tamamlanamadı. Lütfen yeniden deneyin.'
  try {
    const res = await fetchImpl(`${PUBLIC_CHECK_API}?host=${encodeURIComponent(host)}${proxy ? '&proxy=1' : ''}`, {
      credentials: 'omit',
      headers: { 'X-Lang': lang === 'en' ? 'en' : 'tr', Accept: 'application/json' },
      signal,
    })
    let body = null
    try {
      body = await res.json()
    } catch {
      body = null
    }
    if (res.ok && body?.success && body.data) return { data: body.data }
    return { error: (body && typeof body.error === 'string' && body.error) || fallback }
  } catch (e) {
    if (e?.name === 'AbortError') return {}
    return { error: fallback }
  }
}

// ── Kurum kuantum geçişi özeti (2026-12-12) ─────────────────────────────────────────────────────────────────────────
// Kullanıcı isteği: "/check sayfası üzerinden de quantum sayfasındaki verilere ulaşılabilsin". Sunucu
// `GET /api/public/pqc-summary` (PublicPqcSummaryController) YALNIZ sayılar döner; ayrıntı oturumlu Kuantum Geçişi
// sayfasındadır (`/?tab=quantum` — girişten sonra aynı sekme açılır).

export const PUBLIC_PQC_SUMMARY_API = '/api/public/pqc-summary'
export const PUBLIC_PQC_SUMMARY_TIMEOUT_MS = 15000
/** Oturumlu Kuantum Geçişi sekmesi (giriş yoksa önce giriş formu, sonra bu sekme). */
export const QUANTUM_TAB_HREF = '/?tab=quantum'
/** Özetin seviyeleri — Java `PublicPqcSummaryController.LEVELS` ile AYNI sıra (yüklenen sertifika yok). */
export const PQC_SUMMARY_LEVELS = ['CRITICAL', 'RISK', 'PARTIAL', 'READY', 'UNKNOWN']

const finite = (v) => (typeof v === 'number' && Number.isFinite(v) ? v : null)

/** Sunucu verisi → `{ deadline, daysLeft, total, levels }`; beklenen biçimde değilse null (eski / yabancı yanıt). */
export function normalizePqcSummary(d) {
  if (!d || typeof d !== 'object' || !d.levels || typeof d.levels !== 'object') return null
  const levels = {}
  for (const l of PQC_SUMMARY_LEVELS) {
    const n = finite(d.levels[l])
    if (n == null || n < 0) return null
    levels[l] = n
  }
  const total = finite(d.total)
  if (total == null) return null
  const deadline = typeof d.deadline === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(d.deadline) ? d.deadline : null
  return { deadline, daysLeft: finite(d.days_left), total, levels }
}

/**
 * Özeti okur. Dönüş durumu:
 *  - `ok` (+ `data`): çizilir;
 *  - `hidden`: özellik kapalı (404), eski sunucu (uç yok → 401 / 403 / 404 / 405) ya da tanınmayan yanıt — kart sayı
 *    göstermez, yalnız sayfa bağlantısı kalır;
 *  - `failed`: okuma hatası (503, ağ, süre sınırı) — "okunamadı", asla sıfır;
 *  - `aborted`: çağıran iptal etti (sonuç yazılmaz).
 * Oturum çerezi gönderilmez; süre sınırı {@link PUBLIC_PQC_SUMMARY_TIMEOUT_MS} (`timedFetch`, gövde okuması dahil).
 */
export async function fetchPublicPqcSummary(signal, { fetchImpl = null, timeoutMs = PUBLIC_PQC_SUMMARY_TIMEOUT_MS } = {}) {
  try {
    const res = await timedFetch(PUBLIC_PQC_SUMMARY_API, {
      credentials: 'omit', headers: { Accept: 'application/json' }, signal,
    }, timeoutMs, { transport: fetchImpl })
    if ([401, 403, 404, 405].includes(res.status)) { res.done?.(); return { state: 'hidden' } }
    if (!res.ok) { res.done?.(); return { state: 'failed' } }
    let body = null
    try {
      body = await res.json()
    } catch (e) {
      if (signal?.aborted) return { state: 'aborted' }
      if (isAbortish(e)) return { state: 'failed' }
      return { state: 'hidden' }
    }
    const data = body?.success ? normalizePqcSummary(body.data) : null
    return data ? { state: 'ok', data } : { state: 'hidden' }
  } catch (e) {
    if (signal?.aborted) return { state: 'aborted' }
    return { state: 'failed' }
  }
}
