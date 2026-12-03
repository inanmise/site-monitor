// "Bu oran nasıl hesaplandı?" — erişilebilirlik sayısının yanındaki açıklamanın TEK kural kaynağı (R1, 2026-12-03).
// Her yüzey (izleme kartı, İstatistikler, Panom, durum sayfası, yönetici özeti, Durum İzleme) aynı katalogdan
// (`avail.how.*`) okur; yüzeye özgü olan yalnız DÖNEM satırıdır — kasıtlı fark (dönem uzunluğu / gün sınırı) açıklamada
// söylenir. Saf modül: React yok, i18n anahtarı + parametre döndürür.

/** Yüzey → dönem satırı anahtarı. */
export const SURFACE_WINDOW = Object.freeze({
  card: 'avail.how.win.card',
  stats: 'avail.how.win.stats',
  panom: 'avail.how.win.panom',
  status7: 'avail.how.win.status7',
  status90: 'avail.how.win.status90',
  executive: 'avail.how.win.executive',
  uptime: 'avail.how.win.uptime',
})

/** Yüzey → kaynak satırı (ham kontrol satırı ya da özet tablo). */
const SURFACE_SOURCE = Object.freeze({
  card: 'avail.how.src.raw',
  stats: 'avail.how.src.raw',
  panom: 'avail.how.src.raw',
  status7: 'avail.how.src.rollup',
  status90: 'avail.how.src.rollup',
  executive: 'avail.how.src.rollup',
  uptime: 'avail.how.src.cert',
})

/** Türe özgü "hata ne sayılır" satırı; listede olmayan tür için genel satır. */
const TYPE_FAIL = Object.freeze({
  dns: 'avail.how.fail.dns',
  dbquery: 'avail.how.fail.dbquery',
  pagespeed: 'avail.how.fail.pagespeed',
  heartbeat: 'avail.how.fail.heartbeat',
  ping: 'avail.how.fail.ping',
  uptime: 'avail.how.fail.uptime',
})

/**
 * Bakım satırı. `maintenanceExcluded`: sunucu yanıtındaki işaret (true = bakım düşüldü; alan yoksa düşülmüyor — ayar
 * kapalı ya da eski sunucu, ikisinde de doğru cümle "düşülmüyor"). Durum İzleme bakımı her zaman dışlar.
 * `maintHours`: düşülen bakımın saat dilimi sayısı (null / yok = sayı bilinmiyor → saatsiz cümle).
 */
export function maintenanceLine({ type, surface, maintenanceExcluded, maintHours }) {
  // Durum İzleme sayfasının oranı sertifika taramasından gelir: tarama bakımı ayırmaz (kasıtlı fark, açıklamada söylenir)
  if (surface === 'uptime') return { key: 'avail.how.maint.cert', params: [] }
  if (type === 'uptime') return { key: 'avail.how.maint.uptime', params: [] }
  if (maintenanceExcluded === true) {
    const h = Number(maintHours)
    if (maintHours != null && Number.isFinite(h) && h > 0) return { key: 'avail.how.maint.onHours', params: [h] }
    return { key: 'avail.how.maint.on', params: [] }
  }
  return { key: 'avail.how.maint.off', params: [] }
}

/**
 * Açıklama satırları (sırası sabit): formül, dönem, kaynak, hata tanımı, sayılmayanlar, bakım, hedef (verildiyse), fark notu.
 * @returns {Array<{key: string, params: any[]}>}
 */
export function explainLines({ surface = 'card', type = null, days = null, maintenanceExcluded, maintHours = null, target = null } = {}) {
  const lines = [{ key: 'avail.how.formula', params: [] }]
  const win = SURFACE_WINDOW[surface] || SURFACE_WINDOW.card
  lines.push({ key: win, params: days != null ? [days] : [30] })
  lines.push({ key: SURFACE_SOURCE[surface] || SURFACE_SOURCE.card, params: [] })
  const effType = surface === 'uptime' ? 'uptime' : type
  lines.push({ key: TYPE_FAIL[effType] || 'avail.how.fail.default', params: [] })
  if (surface !== 'uptime') lines.push({ key: 'avail.how.excluded', params: [] })
  lines.push(maintenanceLine({ type, surface, maintenanceExcluded, maintHours }))
  if (target != null && Number.isFinite(Number(target))) lines.push({ key: 'avail.how.target', params: [target] })
  lines.push({ key: 'avail.how.diff', params: [] })
  return lines
}

/** Kataloğun TÜM anahtarları — i18n kapısı (TR + EN) bunları sınar. */
export const AVAILABILITY_EXPLAIN_KEYS = Object.freeze([
  'avail.how.title', 'avail.how.trigger', 'avail.how.formula',
  ...Object.values(SURFACE_WINDOW), ...new Set(Object.values(SURFACE_SOURCE)),
  ...Object.values(TYPE_FAIL), 'avail.how.fail.default', 'avail.how.excluded',
  'avail.how.maint.on', 'avail.how.maint.onHours', 'avail.how.maint.off', 'avail.how.maint.uptime', 'avail.how.maint.cert',
  'avail.how.target', 'avail.how.diff',
])
