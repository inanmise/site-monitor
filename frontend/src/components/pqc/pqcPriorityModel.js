// Kuantum geçişi paket G3 (2026-12-12): veri hassasiyeti, öncelik puanı ve takım sıralaması — SAF modül.
// Öncelik puanı sunucunun `PqcPriority.java` ikizidir; ikisi aynı doğruluk tablosuyla (`PqcPriorityTest.TABLE`) sınanır.

/** Kodlar KALICI, düşükten yükseğe (Java `DataSensitivity.VALUES`). */
export const DATA_SENSITIVITIES = ['PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'SECRET']

/** HNDL nedenleri: kuantum sonrası anahtar değişimi yok / TLS 1.3 yok (Java `PqcPriority.HNDL_REASONS`). */
export const HNDL_REASONS = ['NO_PQ_KEX', 'NO_TLS13']

export const PRIORITY_WEIGHTS = {
  level: { CRITICAL: 50, RISK: 30, PARTIAL: 10 },
  sensitivity: { PUBLIC: 0, INTERNAL: 5, CONFIDENTIAL: 15, SECRET: 25, UNKNOWN: 10 },
  tier: { 1: 15, 2: 10, 3: 5, 4: 0, NONE: 7 },
  hndl: 25,
  max: 100,
  bands: [['P1', 70], ['P2', 50], ['P3', 30]],
}

export const PRIORITY_BANDS = ['P1', 'P2', 'P3', 'P4']

export function isHighSensitivity(code) {
  return code === 'CONFIDENTIAL' || code === 'SECRET'
}

export function priorityBand(score) {
  for (const [band, min] of PRIORITY_WEIGHTS.bands) if (score >= min) return band
  return 'P4'
}

/**
 * Öncelik puanı — Java `PqcPriority.of` ile birebir. Dönüş: `{ priority, band, hndl, exposed }`; `priority` null = eylem
 * listesi dışında bir seviye; `hndl` true risk, false değil, null bilinmiyor (HNDL nedeni var, hassasiyet belirtilmemiş).
 */
export function priorityOf(level, reasons, sensitivity, tier) {
  const exposed = Array.isArray(reasons) && reasons.some((r) => HNDL_REASONS.includes(r))
  const sens = DATA_SENSITIVITIES.includes(sensitivity) ? sensitivity : null
  const hndl = !exposed ? false : sens == null ? null : isHighSensitivity(sens)
  const lp = PRIORITY_WEIGHTS.level[level]
  if (lp == null) return { priority: null, band: null, hndl, exposed }
  const sp = sens == null ? PRIORITY_WEIGHTS.sensitivity.UNKNOWN : PRIORITY_WEIGHTS.sensitivity[sens]
  const t = Number.isInteger(tier) ? PRIORITY_WEIGHTS.tier[tier] : undefined
  const tp = t == null ? PRIORITY_WEIGHTS.tier.NONE : t
  let total = lp + sp + tp + (hndl === true ? PRIORITY_WEIGHTS.hndl : 0)
  total = Math.max(0, Math.min(PRIORITY_WEIGHTS.max, total))
  return { priority: total, band: priorityBand(total), hndl, exposed }
}

/** Satırın önceliği: sunucunun alanı varsa o, yoksa (eski sunucu) istemcide hesap. */
export function rowPriority(row) {
  if (!row) return { priority: null, band: null, hndl: false, exposed: false }
  if (Object.prototype.hasOwnProperty.call(row, 'priority')) {
    return { priority: row.priority ?? null, band: row.priority_band ?? null, hndl: row.hndl ?? null,
      exposed: Array.isArray(row.reasons) && row.reasons.some((r) => HNDL_REASONS.includes(r)) }
  }
  return priorityOf(row.level, row.reasons, row.data_sensitivity, row.tier)
}

/**
 * Eylem listesinin öncelik sırası: puan ↓, seviye (kötüden), katman ↑ (katmansız sonda), alan adı ↑ — sunucunun
 * `top_by_priority` sırası. Eski sunucu (alan yok) → `top` istemcide sıralanır.
 */
const LEVEL_ORDER = ['CRITICAL', 'RISK', 'PARTIAL']
export function sortByPriority(rows) {
  const list = Array.isArray(rows) ? [...rows] : []
  const pr = new Map(list.map((r) => [r, rowPriority(r).priority ?? -1]))
  return list.sort((a, b) => (pr.get(b) - pr.get(a))
    || (idx(LEVEL_ORDER, a.level) - idx(LEVEL_ORDER, b.level))
    || ((a.tier ?? 99) - (b.tier ?? 99))
    || String(a.domain ?? '').localeCompare(String(b.domain ?? '')))
}

function idx(list, v) {
  const i = list.indexOf(v)
  return i < 0 ? 99 : i
}

/** Öncelik bandının görsel tonu (yalnız durum — "iyi" bandı yok; P4 nötr). */
export function bandTone(band) {
  if (band === 'P1') return 'danger'
  if (band === 'P2') return 'warning'
  if (band === 'P3') return 'info'
  return 'muted'
}

/** Hassasiyet satırının tonu: yüksek hassasiyet dikkat; belirtilmemiş nötr (asla "düşük" değil). */
export function sensitivityTone(code) {
  if (code === 'SECRET') return 'danger'
  if (code === 'CONFIDENTIAL') return 'warning'
  if (code === 'INTERNAL' || code === 'PUBLIC') return 'muted'
  return 'unknown'
}

// ── Takım sıralaması (G3 madde 2) ──────────────────────────────────────────────────────────────────

export const TEAM_RANK_FILTERS = ['all', 'improved', 'below']

/**
 * Karşılaştırma gününü (`team_baseline.day`, yyyy-MM-dd) sayfanın diğer tarihleri gibi okunur yazar ("12 Kasım 2026").
 * Takvim günüdür: UTC'de biçimlenir (tarayıcının saat dilimi günü kaydırmaz). Bozuk / boş değer → null (çağıran "—" yazar).
 */
export function formatBaselineDay(day, lang) {
  const m = typeof day === 'string' ? /^(\d{4})-(\d{2})-(\d{2})$/.exec(day) : null
  if (!m) return null
  const y = Number(m[1]); const mo = Number(m[2]); const d = Number(m[3])
  const date = new Date(Date.UTC(y, mo - 1, d))
  if (date.getUTCFullYear() !== y || date.getUTCMonth() !== mo - 1 || date.getUTCDate() !== d) return null
  return date.toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
}

/** 30 gün önceki puan: `team_baseline` durumu + bu takımın değeri. */
export function baselineOf(baseline, teamId) {
  if (!baseline || baseline.status !== 'ok') return { state: baseline?.status === 'none' ? 'none' : 'unknown', score: null }
  const key = teamId == null ? 'none' : String(teamId)
  const scores = baseline.scores && typeof baseline.scores === 'object' ? baseline.scores : {}
  if (!Object.prototype.hasOwnProperty.call(scores, key)) return { state: 'none', score: null }
  const v = scores[key]
  return Number.isFinite(v) ? { state: 'ok', score: v } : { state: 'none', score: null }
}

/**
 * Takım sıralaması: `by_team` satırları + 30 gün önceki puan → `{ rank, row, score, delta, deltaState, below }` listesi.
 * Puanı bilinmeyen takım sıranın SONUNDA ve sırasız (`rank` null). Değişim: ikisi de biliniyorsa sayı; geçmiş görüntü yok →
 * 'none' ("veri yok"); okunamadı → 'unknown' ("bilinmiyor") — asla 0. `below`: puan < hedef (bilinmiyorsa null).
 */
export function rankTeams(byTeam, baseline, target) {
  const rows = Array.isArray(byTeam) ? byTeam : []
  const items = rows.map((row) => {
    const score = Number.isFinite(row?.score) ? row.score : null
    const base = baselineOf(baseline, row?.team_id ?? null)
    let delta = null
    let deltaState = base.state
    if (score != null && base.state === 'ok') { delta = score - base.score; deltaState = 'ok' }
    else if (score == null && base.state === 'ok') deltaState = 'none'
    return {
      row, score, delta, deltaState, baseScore: base.score,
      below: score == null || !Number.isFinite(target) ? null : score < target,
      hndl: Number.isFinite(row?.hndl_at_risk) ? row.hndl_at_risk : null,
    }
  })
  items.sort((a, b) => {
    if (a.score == null && b.score == null) return nameOf(a.row).localeCompare(nameOf(b.row), 'tr')
    if (a.score == null) return 1
    if (b.score == null) return -1
    return (b.score - a.score) || nameOf(a.row).localeCompare(nameOf(b.row), 'tr')
  })
  let rank = 0
  let prev = null
  items.forEach((it, i) => {
    if (it.score == null) { it.rank = null; return }
    if (it.score !== prev) rank = i + 1
    prev = it.score
    it.rank = rank
  })
  return items
}

function nameOf(row) {
  return String(row?.team_name ?? '')
}

/** Süzgeç: 'improved' = değişimi bilinen ve > 0 (en çok iyileşen üstte); 'below' = hedefin altında; 'all' = hepsi. */
export function filterTeams(items, filter) {
  const list = Array.isArray(items) ? items : []
  if (filter === 'improved') {
    return list.filter((it) => it.deltaState === 'ok' && it.delta > 0)
      .sort((a, b) => (b.delta - a.delta) || nameOf(a.row).localeCompare(nameOf(b.row), 'tr'))
  }
  if (filter === 'below') return list.filter((it) => it.below === true)
  return list
}
