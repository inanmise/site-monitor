/**
 * Gürültü önerisi geri-testi + "uygulandı" bilgisi (R3 Öneri 12 / 8, 2026-12-10) — saf kurallar.
 * Sunucu: AlertNoiseBacktestService / AlertNoiseBacktestController / AlertNoiseAppliedService (test Java sabitlerini okur).
 */

/** Geri-test edilebilen izleme türleri — Java {@code AlertNoiseBacktestService.TYPES} ile aynı sıra. */
export const BACKTEST_TYPES = ['http', 'keyword', 'ping', 'port', 'pagespeed']
/** Geri-test düğmesinin göründüğü öneri kodları. */
export const BACKTEST_CODES = ['FLAPPING', 'SHORT_OUTAGES', 'SLOW_THRESHOLD_TIGHT']
/** Aday değer sınırları — Java ile aynı. */
export const LIMITS = { maxAttempts: 10, minInterval: 5, maxInterval: 3600, minSlow: 1, maxSlow: 600_000 }
/** Sunucunun "izleme bulunamadı" kodu (eski pod'un yol bulunamadı 404'ünden ayrı). */
export const NOT_FOUND_CODE = 'NOISE_BACKTEST_MONITOR_NOT_FOUND'

/** Öneri kartında "Geri-test" düğmesi gösterilir mi? */
export function canBacktest(s) {
  return Boolean(s && BACKTEST_CODES.includes(s.code) && BACKTEST_TYPES.includes(s.monitor_type)
    && typeof s.target === 'string' && s.target.trim() !== '')
}

/**
 * `monitoring.read` görüntüleme izni KESİN olarak yok mu: snapshot yüklü VE kaynağı taşıyor VE `view` kapalı. Yüklenmemiş /
 * kaynaksız snapshot → false (sunucu karar verir).
 */
export function monitoringReadDenied(perm) {
  if (!perm?.loaded) return false
  const p = perm.perms
  if (!p || typeof p !== 'object' || !Object.prototype.hasOwnProperty.call(p, 'monitoring.read')) return false
  return !perm.canView('monitoring.read')
}

function wholeOrError(raw, min, max) {
  const s = raw == null ? '' : String(raw).trim()
  if (s === '') return { value: null }
  if (!/^\d{1,9}$/.test(s)) return { error: true }
  const n = Number(s)
  if (n < min || n > max) return { error: true }
  return { value: n }
}

/**
 * Aday değer doğrulaması — sunucuyla aynı kural. Boş alan = şimdiki ayar (gönderilmez).
 * Dönüş: { errors: {alan: i18nAnahtarı}, body: {...} }.
 */
export function candidateBody(form, { slowSupported = true } = {}) {
  const errors = {}
  const body = {}
  const a = wholeOrError(form?.attempts, 0, LIMITS.maxAttempts)
  if (a.error) errors.confirm_attempts = 'noise.bt.err.attempts'
  else if (a.value != null) body.confirm_attempts = a.value
  const d = wholeOrError(form?.interval, LIMITS.minInterval, LIMITS.maxInterval)
  if (d.error) errors.confirm_interval_seconds = 'noise.bt.err.interval'
  else if (d.value != null) body.confirm_interval_seconds = d.value
  if (slowSupported) {
    const sl = wholeOrError(form?.slow, LIMITS.minSlow, LIMITS.maxSlow)
    if (sl.error) errors.slow_threshold_ms = 'noise.bt.err.slow'
    else if (sl.value != null) body.slow_threshold_ms = sl.value
  }
  return { errors, body }
}

/**
 * Yanıt hatasının türü: `not_found` (sunucu izlemeyi bulamadı), `unsupported` (eski sunucu: 405, ya da kendi kodu
 * olmayan 404), `busy` (429), `invalid` (400 alan hatası), `failed` (diğer / ağ).
 */
export function failureKind(res) {
  if (!res || res.success) return null
  const status = Number(res.status) || 0
  const code = res.code || res.error_code || null
  if (status === 404 && code === NOT_FOUND_CODE) return 'not_found'
  if (status === 404 || status === 405) return 'unsupported'
  if (status === 429) return 'busy'
  if (status === 400) return 'invalid'
  return 'failed'
}

/** İki sayının farkı yönü: aday daha az alarm → 'better', daha çok → 'worse', aynı → 'same'; bilinmeyen null. */
export function deltaTone(current, candidate) {
  if (typeof current !== 'number' || typeof candidate !== 'number') return null
  if (candidate < current) return 'better'
  if (candidate > current) return 'worse'
  return 'same'
}

/** Saniye → kısa metin anahtarı + değer (dakika / saat / saniye). */
export function durationParts(seconds) {
  if (typeof seconds !== 'number' || !Number.isFinite(seconds)) return null
  const abs = Math.abs(seconds)
  if (abs >= 3600 && abs % 3600 === 0) return { key: 'noise.bt.unit.h', n: seconds / 3600 }
  if (abs >= 60 && abs % 60 === 0) return { key: 'noise.bt.unit.min', n: seconds / 60 }
  if (abs >= 3600) return { key: 'noise.bt.unit.hm', n: Math.trunc(seconds / 3600), m: Math.trunc((abs % 3600) / 60) }
  if (abs >= 60) return { key: 'noise.bt.unit.ms', n: Math.trunc(seconds / 60), m: abs % 60 }
  return { key: 'noise.bt.unit.s', n: seconds }
}

/**
 * Önerinin "uygulandı" görünümü. null = bilgi yok (değişiklik yok ya da eski sunucu). `unavailable` = okunamadı.
 * `measured` yalnız sunucu yüzdeyi verdiyse — istemci yüzde UYDURMAZ.
 */
export function appliedView(s) {
  if (!s) return null
  if (s.applied_unavailable === true && !s.applied) return { state: 'unavailable' }
  const a = s.applied
  if (!a || typeof a !== 'object' || typeof a.at !== 'string') return null
  const measured = a.state === 'measured' && typeof a.change_pct === 'number' && Number.isFinite(a.change_pct)
  return {
    state: measured ? 'measured' : 'early',
    at: a.at,
    pct: measured ? a.change_pct : null,
    before: typeof a.before === 'number' ? a.before : null,
    after: typeof a.after === 'number' ? a.after : null,
    windowHours: typeof a.window_hours === 'number' ? a.window_hours : null,
    tone: measured ? (a.change_pct < 0 ? 'better' : a.change_pct > 0 ? 'worse' : 'same') : 'neutral',
  }
}

/** Yüzde metni: −60 → "−%60" (TR) / "−60%" (EN); işaretli. */
export function signedPct(pct, lang) {
  if (typeof pct !== 'number' || !Number.isFinite(pct)) return null
  const sign = pct > 0 ? '+' : pct < 0 ? '−' : '±'
  const n = Math.abs(Math.round(pct))
  return lang === 'en' ? `${sign}${n}%` : `${sign}%${n}`
}
