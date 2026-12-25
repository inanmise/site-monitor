/**
 * Kapalı istatistik / "Sizin için — bugün" başlığının özet çipleri (2026-12-25, kullanıcı: "istatistikler alanını daha
 * görünür hâle getirelim; sizin için bugün alanını da"). Saf yardımcılar — çizim `SectionSummaryChips.jsx`.
 *
 * <p>Çip = `{ key, label, value, tone }`. Kurallar:
 *  - Değeri bilinmeyen (null / undefined / sayı değil) çip YAZILMAZ — bilinmeyen asla "0" ya da yeşil görünmez.
 *  - 0 değer nötr tondadır (renk yalnız gerçek bir sayıya).
 *  - Ton tek kaynaktan: MonitorStatsBar kart sınıfı (cls) → çip tonu ({@link toneOfCls}).
 */

/** Çip tonları (sırası = ciddiyet, büyük = daha ciddi). */
export const CHIP_TONES = ['neutral', 'success', 'info', 'warning', 'high', 'danger']

const CLS_TONE = {
  total: 'neutral',
  paused: 'neutral',
  valid: 'success',
  warning: 'warning',
  high: 'high',
  alert: 'high',
  weak: 'high',
  critical: 'danger',
  error: 'danger',
  expired: 'danger',
  certissue: 'danger',
}

/** MonitorStatsBar kart sınıfının çip tonu; bilinmeyen sınıf nötr. */
export function toneOfCls(cls) {
  return CLS_TONE[cls] || 'neutral'
}

/** Sorun / uyarı sayan kart sınıfları — izleme sayfalarında kapalı başlığa yalnız bunlar (+ toplam) çip olur. */
const PROBLEM_TONES = new Set(['warning', 'high', 'danger'])

const known = (v) => typeof v === 'number' && Number.isFinite(v)

/** Bir çipin tonu: 0 değer daima nötr. */
const toneFor = (tone, value) => (value === 0 ? 'neutral' : tone)

/**
 * İzleme sayfası (MonitorStatsSection) çipleri: önce toplam, sonra değeri 0'dan büyük sorun / uyarı kartları — en ciddi
 * olandan başlayarak (aynı ciddiyette kart sırası korunur). Hiç sorun yoksa sağlıklı (valid) kartı da eklenir. Değeri
 * bilinmeyen kart atlanır.
 *
 * @param {Array<{key:string,label:string,value:any,cls?:string}>} items MonitorStatsBar öğeleri
 * @returns {Array<{key,label,value,tone}>}
 */
export function monitorStatsChips(items) {
  if (!Array.isArray(items) || items.length === 0) return []
  const out = []
  const total = items.find((it) => it?.key === 'total')
  if (total && known(total.value)) out.push({ key: 'total', label: total.label, value: total.value, tone: 'neutral' })
  const problems = items
    .map((it, idx) => ({ it, idx, tone: toneOfCls(it?.cls) }))
    .filter(({ it, tone }) => it && it.key !== 'total' && PROBLEM_TONES.has(tone) && known(it.value) && it.value > 0)
    .sort((a, b) => (CHIP_TONES.indexOf(b.tone) - CHIP_TONES.indexOf(a.tone)) || (a.idx - b.idx))
  for (const { it, tone } of problems) out.push({ key: it.key, label: it.label, value: it.value, tone })
  if (problems.length === 0) {
    const ok = items.find((it) => it && it.cls === 'valid' && known(it.value) && it.value > 0)
    if (ok) out.push({ key: ok.key, label: ok.label, value: ok.value, tone: 'success' })
  }
  return out
}

/**
 * Sertifika Panosu çipleri: toplam · kritik · uyarılı · süresi geçmiş (kullanıcının ilk baktığı dört sayı). `stats` yoksa
 * (henüz yüklenmedi / okunamadı) boş liste — "0" yazılmaz.
 *
 * @param {object|null} stats `/api/stats` yanıtı
 * @param {Function} t çeviri
 */
export function dashboardStatsChips(stats, t) {
  if (!stats || typeof stats !== 'object') return []
  const rows = [
    ['total', 'stat.total', stats.total_certificates, 'neutral'],
    ['critical', 'stat.critical', stats.critical_count, 'danger'],
    ['warning', 'stat.warning', stats.warning_count, 'warning'],
    ['expired', 'stat.expired', stats.expired, 'danger'],
  ]
  return rows
    .filter(([, , value]) => known(value))
    .map(([key, labelKey, value, tone]) => ({ key, label: t(labelKey), value, tone: toneFor(tone, value) }))
}

/**
 * Çipleri `max` adetle sınırlar; kalanlar tek bir "+N" çipinde toplanır (sayı = kalan ÇİP adedi). `max` ≤ 0 → sınır yok.
 *
 * @returns {{ shown: Array, rest: number }}
 */
export function capChips(chips, max) {
  const list = Array.isArray(chips) ? chips : []
  if (!(max > 0) || list.length <= max) return { shown: list, rest: 0 }
  return { shown: list.slice(0, max), rest: list.length - max }
}
