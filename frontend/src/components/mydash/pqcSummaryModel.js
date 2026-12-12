/**
 * Kuantum geçişi Panom kutusu (paket G1, 2026-12-12) — saf model. Kaynak `GET /api/pqc/overview?scope=mine` (Kuantum
 * Geçişi sayfasıyla aynı yanıt ve kapsam). Bilinmeyen / okunamayan / yetkisiz veri ASLA yeşil değil: yeşil yalnız yanıt
 * okunduğunda VE en az bir sertifikanın seviyesi kararlaştırılmışken (CRITICAL / RISK / PARTIAL / READY).
 */

export const PQC_DECIDED = Object.freeze(['CRITICAL', 'RISK', 'PARTIAL', 'READY'])

const cnt = (v) => (typeof v === 'number' && Number.isFinite(v) && v >= 0 ? v : 0)

/**
 * Özet: `{ state: 'ok' | 'hidden' | 'unsupported' | 'nodata', critical, risk, partial, ready, unknown, decided, total,
 * daysLeft, tone }`. `nodata` = yanıt okundu ama kararlaştırılmış seviye yok (yalnız bilinmeyen / ağ sertifikası yok).
 */
export function pqcSummary(data) {
  const empty = { critical: 0, risk: 0, partial: 0, ready: 0, unknown: 0, decided: 0, total: 0, daysLeft: null }
  if (!data || typeof data !== 'object') return { state: 'nodata', tone: 'muted', ...empty }
  if (data.visible === false) return { state: 'hidden', tone: 'muted', ...empty }
  if (data.unsupported) return { state: 'unsupported', tone: 'muted', ...empty }
  const lv = data.levels && typeof data.levels === 'object' ? data.levels : {}
  const s = {
    critical: cnt(lv.CRITICAL), risk: cnt(lv.RISK), partial: cnt(lv.PARTIAL), ready: cnt(lv.READY), unknown: cnt(lv.UNKNOWN),
  }
  s.decided = s.critical + s.risk + s.partial + s.ready
  s.total = s.decided + s.unknown
  s.daysLeft = typeof data.days_left === 'number' && Number.isFinite(data.days_left) ? data.days_left : null
  if (s.decided === 0) return { state: 'nodata', tone: 'muted', ...s }
  const tone = s.critical > 0 ? 'danger' : s.risk > 0 ? 'warning' : 'success'
  return { state: 'ok', tone, ...s }
}

/** Renkli panel `stat_pqc_critical` okuması (statModel biçimi). */
export function pqcCriticalReading(data) {
  const s = pqcSummary(data)
  if (s.state === 'hidden') return { value: null, tone: 'muted', reason: 'noaccess' }
  if (s.state === 'unsupported') return { value: null, tone: 'muted', reason: 'unsupported' }
  if (s.state !== 'ok') return { value: null, tone: 'muted', reason: 'nodata' }
  return {
    value: s.critical,
    tone: s.critical > 0 ? 'danger' : 'success',
    sub: s.daysLeft != null && s.daysLeft > 0 ? ['mydash.st.pqcDaysLeft', s.daysLeft, s.decided] : ['mydash.st.ofDecided', s.decided],
    link: ['quantum', null],
  }
}
