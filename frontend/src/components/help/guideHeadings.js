import { importWithDeadline } from '../../utils/importWithDeadline.js'
import { parseGuideHeadings } from '../palette/paletteLocal.js'

/**
 * Komut paletinin "Kılavuz" grubu için başlık listesi (2026-12-03, D1). Kılavuz metni yalnız paletinde en az iki karakter
 * yazılınca, YALNIZ etkin dil için ve dinamik `?raw` içe aktarımıyla yüklenir (Yardım çekmecesinin gövdesiyle aynı parça —
 * Vite tek parça üretir). Süre sınırlı (`importWithDeadline`); başarısız yükleme `null` döner ("okunamadı"), boş liste
 * DEĞİL — palet "kılavuzda sonuç yok" demez. Başarılı sonuç modül önbelleğinde tutulur.
 */
const LOADERS = {
  tr: () => import('../../assets/whitepaper.md?raw'),
  en: () => import('../../assets/whitepaper.en.md?raw'),
}
const cache = {}
const inflight = {}

/** @returns {Promise<Array<{number: string, title: string}>|null>} */
export function loadGuideHeadings(lang) {
  const key = lang === 'en' ? 'en' : 'tr'
  if (cache[key]) return Promise.resolve(cache[key])
  if (!inflight[key]) {
    inflight[key] = importWithDeadline(LOADERS[key])
      .then((m) => { const list = parseGuideHeadings(m?.default); cache[key] = list; return list })
      .catch(() => null)
      .finally(() => { delete inflight[key] })
  }
  return inflight[key]
}

/** Önbellekteki liste (yoksa null) — paletin ilk çiziminde beklemeden. */
export function cachedGuideHeadings(lang) {
  return cache[lang === 'en' ? 'en' : 'tr'] ?? null
}
