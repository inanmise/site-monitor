/**
 * Yardım çekmecesi Sık Sorulan Sorular (D3 paketi, 2026-12-03, öneri 15): her sayfanın kılavuz bölümünün (§14.N) altında
 * 3–5 kısa soru-yanıt. Metinler kılavuz bölümünden derlenmiştir ve sözlüktedir (TR + EN):
 * `helpfaq.s<bölüm, nokta yerine alt çizgi>.<sıra>.q|a` — ör. `helpfaq.s14_4.1.q`.
 *
 * <p>Kapı (helpFaq.test.js): sekme → bölüm eşlemesindeki HER bölümün burada 3–5 sorusu vardır, her anahtar iki dilde
 * dolu, sayıdan fazla anahtar yok. Yeni bir sekme bölümü eklendiğinde soruları da eklenir.
 */
export const FAQ_COUNTS = Object.freeze({
  '14.4': 3, '14.6': 3, '14.7': 3, '14.8': 3, '14.9': 3, '14.10': 3, '14.11': 3, '14.12': 3, '14.13': 3,
  '14.14': 3, '14.15': 3, '14.16': 3, '14.17': 3, '14.18': 3, '14.19': 3, '14.20': 3, '14.21': 3, '14.22': 3,
  '14.23': 3, '14.24': 3, '14.25': 3, '14.26': 3, '14.27': 3, '14.28': 3, '14.29': 3, '14.31': 3, '14.32': 3,
  '14.33': 3, '14.34': 3, '14.35': 3, '14.36': 3, '14.37': 3, '14.38': 3, '14.39': 3, '14.40': 3,
  '14.42': 3,   // Hatırlatmalar (2026-12-11)
  '14.43': 3,   // Kuantum Geçişi (2026-12-11)
  '14.44': 3,   // Yıl Özeti (2026-12-31)
})

export const FAQ_MIN = 3
export const FAQ_MAX = 5

/** Bölümün sözlük önekleri (`helpfaq.s14_4`). */
export function faqPrefix(number) {
  return `helpfaq.s${String(number).replace('.', '_')}`
}

/** Bölümün soru-yanıt anahtarları, sırayla; sorusu olmayan bölüm → []. */
export function faqKeys(number) {
  const n = FAQ_COUNTS[number] || 0
  const p = faqPrefix(number)
  const out = []
  for (let i = 1; i <= Math.min(n, FAQ_MAX); i++) out.push({ id: `${p}.${i}`, q: `${p}.${i}.q`, a: `${p}.${i}.a` })
  return out
}
