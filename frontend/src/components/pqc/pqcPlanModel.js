/**
 * Kuantum geçişi paket F2 (2026-12-12) — saf model: yenileme planı bağı, takım hazırlık puanı tonu ve "ne olursa"
 * simülasyonunun istek parametreleri. KARARLAR SUNUCUDA (`PqcOverviewService.planAfterDeadline`, `PqcTeamScore`,
 * `PqcSimulation`); burada yalnız sunum. Bilinmeyen ASLA yeşil değil.
 */

/** Chrome kuralının yürürlüğe girdiği gün (Java `PqcOverviewService.DEADLINE`; test Java kaynağını okur). */
export const PQC_DEADLINE_DAY = '2027-03-15'

/** Simülasyon hedefleri — Java `PqcSimulation.TARGETS` ile AYNI sıra. */
export const SIM_TARGETS = ['chain', 'chain_pq']
/** Seçili kayıt tavanı — Java `PqcSimulation.MAX_DOMAINS`. */
export const SIM_MAX_DOMAINS = 50
/** Takım hedefi varsayılanı / aralığı — Java `PqcTeamScore`. */
export const TEAM_TARGET_DEFAULT = 90
export const TEAM_TARGET_MIN = 0
export const TEAM_TARGET_MAX = 100

const DAY_RE = /^(\d{4})-(\d{2})-(\d{2})/

/** 'yyyy-MM-dd…' → 'yyyy-MM-dd' ya da null (gerçek bir gün değilse null). */
export function dayOf(raw) {
  const m = DAY_RE.exec(String(raw ?? ''))
  if (!m) return null
  const y = Number(m[1]); const mo = Number(m[2]); const d = Number(m[3])
  if (mo < 1 || mo > 12 || d < 1 || d > 31) return null
  const dt = new Date(Date.UTC(y, mo - 1, d))
  if (dt.getUTCFullYear() !== y || dt.getUTCMonth() !== mo - 1 || dt.getUTCDate() !== d) return null
  return `${m[1]}-${m[2]}-${m[3]}`
}

/**
 * Kritik kaydın planı kural günü ya da sonrasında mı (Java `planAfterDeadline` ile aynı kural): yalnız CRITICAL,
 * kural 15 Mart 00:00'dan itibaren işlediği için o gün de "geç"; okunamayan tarih uyarı vermez.
 */
export function planAfterDeadline(level, plannedAt) {
  if (level !== 'CRITICAL') return false
  const d = dayOf(plannedAt)
  return d != null && d >= PQC_DEADLINE_DAY
}

/**
 * Satırın plan durumu. `plansKnown` false → 'unknown' (planlar okunamadı / eski sunucu — ASLA "plan yok" değil).
 * Dönüş: { state: 'unknown'|'none'|'set', at, note }.
 */
export function planOf(row, plansKnown) {
  if (!plansKnown) return { state: 'unknown', at: null, note: null }
  const at = dayOf(row?.renewal_planned_at)
  if (!at) return { state: 'none', at: null, note: null }
  const note = typeof row?.renewal_planned_note === 'string' && row.renewal_planned_note.trim() ? row.renewal_planned_note : null
  return { state: 'set', at, note }
}

/** Özet plan okunabildi mi: yalnız sunucu açıkça 'ok' dediyse. Alan yoksa (eski sunucu) bilinmiyor. */
export function plansKnown(data) {
  return data?.renewal_plans === 'ok'
}

/** Kartın (Sertifika Panosu) ek verisinden plan: ek veri yoksa bilinmiyor, `renewal` null ise plan yok. */
export function planFromExtra(extra) {
  if (extra === undefined || extra === null || typeof extra !== 'object') return { state: 'unknown', at: null, note: null }
  const r = extra.renewal
  if (!r || typeof r !== 'object') return { state: 'none', at: null, note: null }
  const at = dayOf(r.planned_at)
  if (!at) return { state: 'none', at: null, note: null }
  return { state: 'set', at, note: typeof r.note === 'string' && r.note.trim() ? r.note : null }
}

/** Yerel geçersiz kılma ömrü: kayıttan sonra sunucu belleği (≤ 30 sn) eski planı dönebilir. */
export const PLAN_OVERRIDE_TTL_MS = 120_000

/**
 * Kayıttan / kaldırmadan sonra yerel geçersiz kılmalar: `{ [domain]: { at|null, note|null, ts } }`. Sunucu aynı değeri
 * dönünce ya da ömür dolunca düşer (yeni nesne yalnız bir şey düştüyse).
 */
export function reconcilePlanOverrides(overrides, rows, now = Date.now()) {
  const keys = Object.keys(overrides || {})
  if (keys.length === 0) return overrides || {}
  const byDomain = new Map((Array.isArray(rows) ? rows : []).map((r) => [r.domain, r]))
  let changed = false
  const out = {}
  for (const k of keys) {
    const o = overrides[k]
    const row = byDomain.get(k)
    const server = row ? (dayOf(row.renewal_planned_at) || null) : undefined
    if (now - (o.ts || 0) > PLAN_OVERRIDE_TTL_MS || (row && server === (o.at || null))) { changed = true; continue }
    out[k] = o
  }
  return changed ? out : overrides
}

/** Satıra geçersiz kılmayı uygular (yeni nesne). Kural günü bayrağı yeniden hesaplanır. */
export function withPlanOverride(row, o) {
  if (!o) return row
  const next = { ...row, renewal_planned_at: o.at || null, renewal_planned_note: o.at ? (o.note || null) : null }
  next.plan_after_deadline = planAfterDeadline(row.level, next.renewal_planned_at)
  return next
}

/**
 * Takım puanının tonu: 'unknown' (puan yok) | 'below' (hedefin altında — uyarı) | 'partial' (hedefte ama bilinmeyen
 * kayıt var — nötr) | 'met' (hedefte ve bilinmeyen yok). Yalnız 'met' yeşil.
 */
export function scoreTone(score, target, unknown) {
  if (score == null || !Number.isFinite(Number(score))) return 'unknown'
  const t = Number.isFinite(Number(target)) ? Number(target) : TEAM_TARGET_DEFAULT
  if (Number(score) < t) return 'below'
  return Number(unknown) > 0 ? 'partial' : 'met'
}

/** Sunucunun hedefi (0–100 tam sayı) ya da varsayılan. */
export function teamTargetOf(data) {
  const v = Number(data?.team_target)
  return Number.isInteger(v) && v >= TEAM_TARGET_MIN && v <= TEAM_TARGET_MAX ? v : TEAM_TARGET_DEFAULT
}

/**
 * Simülasyon formu → istek parametreleri ya da `{ error }`. kind: 'ca' | 'team' | 'domains'.
 * Takımsız takım değeri 'none'.
 */
export function simulateParams({ kind, ca, team, domains, target }) {
  const tgt = SIM_TARGETS.includes(target) ? target : 'chain'
  if (kind === 'ca') {
    if (!ca) return { error: 'pickCa' }
    return { target: tgt, ca }
  }
  if (kind === 'team') {
    if (team == null || team === '') return { error: 'pickTeam' }
    return { target: tgt, team: String(team) }
  }
  const list = [...new Set((Array.isArray(domains) ? domains : []).filter(Boolean))]
  if (list.length === 0) return { error: 'pickDomains' }
  if (list.length > SIM_MAX_DOMAINS) return { error: 'tooMany' }
  return { target: tgt, domains: list.join(',') }
}

/** Simülasyon yanıtının hazırlık seviyesi farkı (önce → sonra) satırları; tanınmayan / eksik → 0. */
export function simulateRows(result, levels) {
  return levels.map((l) => ({
    level: l,
    before: Number(result?.before?.[l]) || 0,
    after: Number(result?.after?.[l]) || 0,
  }))
}

/** Takım eğilimi noktaları: gün + puan (puansız gün null — grafikte boşluk, asla 0). */
export function scorePoints(series) {
  const pts = Array.isArray(series?.points) ? series.points : []
  return pts.filter((p) => p && typeof p.day === 'string').map((p) => {
    const s = Number(p.score)
    return { day: p.day, score: p.score == null || !Number.isFinite(s) ? null : s }
  })
}
