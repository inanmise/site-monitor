/**
 * Değişiklik etkisi (R3 öneri 8, 2026-12-10) — saf kurallar. Sunucu yanıtı (`GET /monitoring/changes/{kind}/{id}/{seq}/impact`):
 * `{state: measured|early|unsupported, window_hours, before/after {from,to}, alarms {before, after, change_pct, capped?},
 *   availability {before_pct, after_pct, delta_points, checks_before, checks_after, maintenance_excluded?} | {unavailable},
 *   response {before_ms, after_ms, change_pct}, alarms_hidden?, measurable_at?, reason?}`.
 *
 * Bilinmeyen ASLA iyi (yeşil) gösterilmez: null değer = `unknown` tonu; okunamayan bölüm (`null`) = `failed`.
 */

/** Yanıt sınıfı: ölçüm / erken / desteklenmiyor / eski sunucu / okunamadı. */
export function impactView(res) {
  if (!res) return { kind: 'failed' }
  if (res.success === false || res.data == null) {
    const st = res.status
    // 405 ya da kodsuz / genel NOT_FOUND 404 = bu sürümde uç yok (eski pod)
    if (st === 405 || (st === 404 && (!res.code || res.code === 'NOT_FOUND'))) return { kind: 'old' }
    return { kind: 'failed' }
  }
  const d = res.data
  if (d.state === 'early') return { kind: 'early', data: d }
  if (d.state === 'unsupported') return { kind: 'unsupported', data: d }
  if (d.state === 'measured') return { kind: 'measured', data: d }
  return { kind: 'failed' }
}

/** Pencere uzunluğu metni için: tam gün sayısı ya da saat. */
export function windowParts(hours) {
  const h = Number(hours)
  if (!Number.isFinite(h) || h <= 0) return null
  return h % 24 === 0 ? { unit: 'days', n: h / 24 } : { unit: 'hours', n: h }
}

/** Alarm sayısı: azalma iyi. Eşit → nötr; bilinmiyor → unknown. */
export function alarmTone(a) {
  if (!a || a.before == null || a.after == null) return 'unknown'
  if (a.after < a.before) return 'better'
  if (a.after > a.before) return 'worse'
  return 'same'
}

/** Erişilebilirlik: 0,01 puandan küçük fark nötr. */
export function availabilityTone(av) {
  if (!av || av.before_pct == null || av.after_pct == null) return 'unknown'
  const d = av.after_pct - av.before_pct
  if (Math.abs(d) < 0.01) return 'same'
  return d > 0 ? 'better' : 'worse'
}

/** Ortalama yanıt: düşüş iyi; ±%5 içi nötr (ölçüm gürültüsü). */
export function responseTone(r) {
  if (!r || r.before_ms == null || r.after_ms == null) return 'unknown'
  const pct = r.before_ms === 0 ? null : (100 * (r.after_ms - r.before_ms)) / r.before_ms
  if (pct == null || Math.abs(pct) < 5) return 'same'
  return pct < 0 ? 'better' : 'worse'
}

/** İşaretli yüzde metni ("−%67" / "+%12"); null → null. */
export function signedPct(pct, lang) {
  if (pct == null || !Number.isFinite(Number(pct))) return null
  const n = Number(pct)
  const abs = Math.abs(n).toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR', { maximumFractionDigits: 0 })
  const sign = n > 0 ? '+' : n < 0 ? '−' : '±'
  return lang === 'en' ? `${sign}${abs}%` : `${sign}%${abs}`
}

/** Yüzde metni (2 ondalık); null → "—". */
export function pctText(v, lang) {
  if (v == null || !Number.isFinite(Number(v))) return '—'
  const s = Number(v).toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
  return lang === 'en' ? `${s}%` : `%${s}`
}

/** Puan farkı metni ("−0,52 puan"); null → null. */
export function pointsText(v, lang) {
  if (v == null || !Number.isFinite(Number(v))) return null
  const n = Number(v)
  const s = Math.abs(n).toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
  return `${n > 0 ? '+' : n < 0 ? '−' : '±'}${s}`
}

/** ms metni; null → "—". */
export function msText(v, lang) {
  if (v == null || !Number.isFinite(Number(v))) return '—'
  return `${Number(v).toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR')} ms`
}

/** Satırdaki kısa özet ("alarm −%67"); ölçülemiyorsa null. */
export function impactSummary(d, lang) {
  const a = d?.alarms
  if (!a || a.before == null || a.after == null) return null
  if (a.change_pct != null) return { kind: 'alarmPct', value: signedPct(a.change_pct, lang), tone: alarmTone(a) }
  return { kind: 'alarmCount', before: a.before, after: a.after, tone: alarmTone(a) }
}
