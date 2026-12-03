/**
 * Takım × izleme ailesi çalışma kılavuzu (İ3 §13, 2026-12-03) — SAF yardımcılar. Aile listesi sunucudaki
 * `TeamGuides.FAMILIES`'in aynasıdır (kapı testi Java kaynağını okur); sunucu yanıtındaki `families` önceliklidir.
 */
export const FAMILIES = ['http', 'keyword', 'page', 'pagespeed', 'ping', 'port', 'dns', 'domain',
  'scripted', 'dbquery', 'heartbeat', 'cert']
export const MAX_CHARS = 20000

/** Sunucu yanıtı → aile başına satır (kılavuzu olmayan aile de listelenir, sürüm 0). */
export function guideRows(data) {
  const families = Array.isArray(data?.families) && data.families.length ? data.families : FAMILIES
  const byFamily = new Map((Array.isArray(data?.guides) ? data.guides : []).map((g) => [g.family, g]))
  return families.map((family) => {
    const g = byFamily.get(family)
    const text = typeof g?.guide === 'string' ? g.guide : ''
    return {
      family,
      guide: text,
      has: text.trim() !== '',
      version: Number.isFinite(Number(g?.version)) ? Number(g.version) : 0,
      updatedAt: g?.updated_at || null,
      updatedBy: g?.updated_by || null,
    }
  })
}

/** İstemci doğrulaması (sunucuyla aynı sınır) — hata anahtarı `guide`. */
export function draftError(text, { t } = {}) {
  const tr = (key, ...args) => (t ? t(key, ...args) : key)
  if (typeof text !== 'string') return tr('tguide.errText')
  if (text.length > MAX_CHARS) return tr('tguide.errTooLong', MAX_CHARS)
  return null
}

/** Eski sunucu: uç yok (404 / 405) — "bu sürümde yok". */
export function isUnsupported(res) {
  const status = Number(res?.status)
  return status === 405 || (status === 404 && (!res?.code || res.code === 'NOT_FOUND') && !/takım bulunamadı|team not found/i.test(String(res?.error || '')))
}
