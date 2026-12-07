/**
 * Herkese açık SSL / TLS / PQC denetleyicisinin (`/check`) saf yardımcıları. Sunucu uç noktası `/api/public/tls-check`
 * (PublicTlsCheckController) — oturum çerezi GÖNDERİLMEZ (`credentials: 'omit'`): sayfa login'siz çalışır ve oturumlu
 * kullanıcının kimliği bu uca taşınmaz.
 */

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
