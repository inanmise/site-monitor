/**
 * Kuantum geçişi paket K-C (2026-12-24) — "yenilendi, hâlâ etkilenen" (yenileme tuzağı) + sertifika ömrü hazırlığı
 * (200 / 100 / 47 gün). Saf model: sayılar sunucudan gelir (`/api/pqc/overview` `renewal_trap`, `lifetime`,
 * `pinned_affected`; `/api/pqc/cert-insight`), burada yalnız sunum. Blok yoksa (eski sunucu) null → kart çizilmez.
 * Bilinmeyen ASLA 0 ya da yeşil değildir: okunamayan geçmiş "bilinmiyor", ölçülmemiş ömür "—".
 *
 * <p>Listeler Java sabitlerinin aynısı (`PqcRenewalTrap.STATES`, `PqcIssuerGuidance.CODES`, `PqcLifetime.REGIMES /
 * BUCKETS / MANUAL_REASONS`) — `pqcRenewalModel.test.js` Java kaynağından okur.
 */
import { istanbulDay, num } from './pqcPageModel.js'

/** Yenileme tuzağı hükümleri — `PqcRenewalTrap.STATES` ile aynı sıra. */
export const TRAP_STATES = ['NOT_CANDIDATE', 'UNKNOWN', 'NOT_RENEWED', 'NOT_LATEST', 'TRAP']
/** Veren CA rehberi kodları — `PqcIssuerGuidance.CODES`. */
export const GUIDANCE_CODES = ['GTS_WE_P256', 'GENERIC']
/** CA/B Forum SC-081 aşamaları — `PqcLifetime.REGIMES` (anahtar, gün, yürürlük). */
export const LIFETIME_REGIMES = [
  { key: 'r200', days: 200, from: '2026-03-15' },
  { key: 'r100', days: 100, from: '2027-03-15' },
  { key: 'r47', days: 47, from: '2029-03-15' },
]
/** Geçerlilik kovaları — `PqcLifetime.BUCKETS`. */
export const LIFETIME_BUCKETS = ['le_47', 'le_100', 'le_200', 'le_398', 'over_398']
/** "Büyük olasılıkla elle yenileniyor" tahmin nedenleri — `PqcLifetime.MANUAL_REASONS`. */
export const MANUAL_REASONS = ['LONG_VALIDITY', 'IRREGULAR', 'NO_HISTORY']
/** Yeni sertifikanın kesim günü uyarısı bu kadar gün kala kırmızıya döner. */
export const CUTOFF_DANGER_DAYS = 7

const arr = (x) => (Array.isArray(x) ? x.filter((r) => r && typeof r === 'object') : [])
const str = (x) => (typeof x === 'string' && x ? x : null)

/** Rehber nesnesi → {code, issuer, cutoff, daysLeft, next}; kod tanınmazsa GENERIC sayılır (metin asla ham kod değil). */
export function guidanceOf(g) {
  if (!g || typeof g !== 'object') return null
  const code = GUIDANCE_CODES.includes(g.code) ? g.code : 'GENERIC'
  return {
    code,
    issuer: str(g.issuer),
    cutoff: typeof g.cutoff === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(g.cutoff) ? g.cutoff : null,
    daysLeft: num(g.cutoff_days_left),
    next: str(g.next),
  }
}

/**
 * Güvenli yenileme günü tonu. `cutoff` İLK GÜVENLİ GÜNdür (GTS: 2027-01-12): gün kala (> 0, kesim günü dahil) henüz güvenli
 * değil — ≤ 7 gün tehlike, kalan uyarı; o gün ve sonrası (≤ 0) yönlendirici `action` ("şimdi yenileyin", tehlike değil);
 * bilinmiyor → nötr.
 */
export function cutoffTone(daysLeft) {
  if (daysLeft == null) return 'neutral'
  if (daysLeft <= 0) return 'action'
  return daysLeft <= CUTOFF_DANGER_DAYS ? 'danger' : 'warning'
}

/** "henüz güvenli değil — N gün" / "bugünden itibaren güvenli" / "kesim geçti — şimdi yenileyin"; bilinmiyor → null. */
export function cutoffDaysText(t, daysLeft, fmt = String) {
  if (daysLeft == null) return null
  if (daysLeft > 0) return t(daysLeft === 1 ? 'pqp.kc.cutoffDays.one' : 'pqp.kc.cutoffDays', fmt(daysLeft))
  if (daysLeft === 0) return t('pqp.kc.cutoffToday')
  return t('pqp.kc.cutoffPassed')
}

/** Rehber cümlesi (ekran + Excel + PDF): GTS WE1–WE5 → sonraki ara sertifikalar + ilk güvenli gün; diğerleri genel metin. */
export function guidanceText(t, g, dateText = (d) => d) {
  const v = guidanceOf(g)
  if (!v) return ''
  if (v.code === 'GTS_WE_P256') {
    return t('pqp.kc.guide.GTS_WE_P256', v.next || 'WE6–WE10', v.cutoff ? dateText(v.cutoff) : '—')
  }
  return t('pqp.kc.guide.GENERIC')
}

/**
 * `renewal_trap` bloğu → ekran modeli; blok yoksa null. `unavailable` = geçmiş okunamadı: sayılar null (asla 0),
 * liste yok. Tuzak sayısı > 0 → uyarı tonu (yeşil yalnız geçmiş okunduysa VE aday yoksa).
 */
export function trapView(data) {
  const b = data?.renewal_trap
  if (!b || typeof b !== 'object') return null
  const unavailable = b.status !== 'ok'
  const count = unavailable ? null : num(b.count)
  const candidates = num(b.candidates)
  const byIssuer = arr(b.by_issuer).map((r, i) => ({
    key: `${i}:${r.issuer ?? ''}`,
    issuer: str(r.issuer),
    candidates: num(r.candidates),
    traps: unavailable ? null : num(r.traps),
    guidance: guidanceOf(r.guidance),
  }))
  const top = unavailable ? [] : arr(b.top).map((r) => ({
    domain: str(r.domain) || '', port: num(r.port), teamId: r.team_id ?? null, teamName: str(r.team_name),
    tier: num(r.tier), issuer: str(r.issuer_cn), renewedAt: str(r.renewed_at), previousNotAfter: str(r.previous_not_after),
    notAfter: str(r.not_after), guidance: guidanceOf(r.guidance), pinned: r.ssl_pinned === true,
  }))
  // Asla yeşil değil: aday 0 olması ölçülmemiş (UNKNOWN düzeyli) satırlar hakkında bir şey söylemez.
  const tone = !unavailable && count != null && count > 0 ? 'warning' : 'neutral'
  return {
    unavailable, historyDays: num(b.history_days), candidates, count,
    unknown: unavailable ? null : num(b.unknown), notRenewed: unavailable ? null : num(b.not_renewed),
    notLatest: unavailable ? null : num(b.not_latest),
    byIssuer, byIssuerMore: Math.max(0, (num(b.by_issuer_total) || 0) - byIssuer.length),
    top, topTotal: num(b.top_total), truncated: b.top_truncated === true, tone,
  }
}

/** `pinned_affected` bloğu → {count, top[], truncated}; blok yoksa null. */
export function pinnedView(data) {
  const b = data?.pinned_affected
  if (!b || typeof b !== 'object') return null
  return {
    count: num(b.count),
    top: arr(b.top).map((r) => ({
      domain: str(r.domain) || '', port: num(r.port), teamId: r.team_id ?? null, teamName: str(r.team_name),
      issuer: str(r.issuer_cn), link: str(r.chrome_p256_ca_link),
    })),
    truncated: b.truncated === true,
  }
}

const regimeMap = (m) => {
  const out = {}
  for (const { key } of LIFETIME_REGIMES) out[key] = num(m?.[key])
  return out
}

/** Yıllık yenileme haritası `{current, r200, r100, r47}` → sayılar; harita değilse (eski / bozuk yanıt) null. */
export function renewalsOf(m) {
  if (!m || typeof m !== 'object' || Array.isArray(m)) return null
  const out = { current: num(m.current), ...regimeMap(m) }
  return Object.values(out).every((x) => x == null) ? null : out
}

/** "Yılda yenileme: bugün ~N · 200 günle … " satırı; harita yoksa null, okunamayan değer "—". */
export function renewalsText(t, rn, fmt = String) {
  if (!rn) return null
  const f = (x) => (x == null ? '—' : fmt(x))
  return t('pqp.kc.cert.renewals', f(rn.current), f(rn.r200), f(rn.r100), f(rn.r47))
}

/**
 * `lifetime` bloğu → ekran modeli; blok yoksa null. `known` = ölçülen kayıt; hiç ölçülen yoksa iş yükü null ("—").
 * `partial` = geçmiş okunamadı (tempo geçerlilikten tahmin, düzensizlik / geçmiş yok nedenleri bilinmiyor).
 * İş yükü bilinmeyen kayıt varken ALT SINIRDIR (`lowerBound`, ekranda "en az").
 */
export function lifetimeView(data) {
  const b = data?.lifetime
  if (!b || typeof b !== 'object') return null
  const considered = num(b.considered)
  const unknown = num(b.unknown)
  const known = considered != null && unknown != null ? Math.max(0, considered - unknown) : null
  const buckets = LIFETIME_BUCKETS.map((key) => ({ key, count: num(b.buckets?.[key]) }))
  const regimes = LIFETIME_REGIMES.map((def) => {
    const r = arr(b.regimes).find((x) => x.key === def.key) || {}
    return {
      ...def,
      inForce: r.in_force === true ? true : r.in_force === false ? false : null,
      fits: known ? num(r.fits) : null,
      over: known ? num(r.over) : null,
    }
  })
  const w = b.workload || {}
  const workload = known ? { current: num(w.current), ...regimeMap(w) } : null
  const ml = b.manual_likely || {}
  const byTeam = arr(b.by_team).map((r, i) => {
    const total = num(r.total)
    const unk = num(r.unknown)
    const k = total != null && unk != null ? Math.max(0, total - unk) : null
    return {
      key: `${i}:${r.team_id ?? 'none'}`,
      teamId: r.team_id ?? null, teamName: str(r.team_name), total, unknown: unk, known: k,
      fits: k ? regimeMap(r.fits) : null,
      manual: num(r.manual_likely),
      workload: k ? { current: num(r.workload?.current), ...regimeMap(r.workload) } : null,
      lowerBound: (unk || 0) > 0,
    }
  })
  const top = arr(b.top).map((r) => ({
    domain: str(r.domain) || '', port: num(r.port), teamId: r.team_id ?? null, teamName: str(r.team_name),
    tier: num(r.tier), validityDays: num(r.validity_days), bucket: LIFETIME_BUCKETS.includes(r.bucket) ? r.bucket : null,
    cadenceDays: num(r.cadence_days), cadenceSource: r.cadence_source === 'history' || r.cadence_source === 'validity' ? r.cadence_source : null,
    reasons: Array.isArray(r.manual_reasons) ? r.manual_reasons.filter((x) => MANUAL_REASONS.includes(x)) : [],
    renewals: renewalsOf(r.renewals),
  }))
  return {
    partial: b.status !== 'ok', historyDays: num(b.history_days), historyReadable: b.history_readable === true,
    considered, unknown, known,
    excludedPrivate: num(b.excluded_private), excludedUploaded: num(b.excluded_uploaded),
    buckets, regimes,
    cadenceHistory: num(b.cadence?.history), cadenceValidity: num(b.cadence?.validity),
    manual: {
      count: known ? num(ml.count) : null,
      longValidity: known ? num(ml.long_validity) : null,
      irregular: known ? num(ml.irregular) : null,
      noHistory: known ? num(ml.no_history) : null,
    },
    workload, lowerBound: w.lower_bound === true,
    byTeam, top, topTotal: num(b.top_total), truncated: b.top_truncated === true,
  }
}

/** Kartın tonu: hiç ölçülmemiş / kısmi → nötr; 100 gün sınırını aşan varsa uyarı; aksi bilgi (ASLA yeşil). */
export function lifetimeTone(v) {
  if (!v || !v.known) return 'neutral'
  const r100 = v.regimes.find((r) => r.key === 'r100')
  return (r100?.over || 0) > 0 ? 'warning' : 'info'
}

/** Eylem satırı rozetleri: tuzak, sabitleme uyarısı, rehber. Alanlar yoksa (eski sunucu) boş. */
export function rowBadges(row) {
  if (!row || typeof row !== 'object') return { trap: false, pinned: false, guidance: null, renewedAt: null }
  return {
    trap: row.renewal_trap === true,
    pinned: row.ssl_pinned_affected === true,
    guidance: guidanceOf(row.issuer_guidance),
    renewedAt: str(row.renewed_at),
  }
}

/**
 * Sertifika penceresi yanıtı (`/api/pqc/cert-insight`): `{ok, data}` ya da `{ok: false, kind}` — `notfound` (kayıt bu
 * listede yok, sessiz), `unsupported` (eski pod 404 NOT_FOUND / 405, sessiz), `forbidden`, `failed` ("okunamadı").
 */
export function parseInsight(res) {
  if (res?.success && res.data && typeof res.data === 'object') return { ok: true, data: res.data }
  const status = Number(res?.errorInfo?.status ?? res?.status)
  const code = res?.code ?? res?.errorInfo?.code
  if (status === 404 && code === 'PQC_CERT_NOT_FOUND') return { ok: false, kind: 'notfound' }
  if (status === 404 || status === 405) return { ok: false, kind: 'unsupported' }
  if (status === 403) return { ok: false, kind: 'forbidden' }
  return { ok: false, kind: 'failed' }
}

/**
 * Sertifika penceresi modeli. Gösterilecek bir şey yoksa (aday değil, sabitleme etkilenmemiş, ömür bilinmiyor) null.
 * Geçmiş okunamadıysa tuzak hükmü `unknown` (asla "yenilenmedi").
 */
export function insightView(d) {
  if (!d || typeof d !== 'object' || d.uploaded === true) return null
  const tr = d.trap && typeof d.trap === 'object' ? d.trap : null
  const state = tr && TRAP_STATES.includes(tr.state) ? tr.state : null
  const trap = state && state !== 'NOT_CANDIDATE' ? {
    state, renewedAt: str(tr.renewed_at), previousNotAfter: str(tr.previous_not_after), issuer: str(tr.issuer_cn),
    guidance: guidanceOf(tr.guidance), historyDays: num(tr.history_days), historyReadable: tr.history_readable === true,
  } : null
  const pinning = d.pinning?.affected === true ? { pinned: true } : null
  const lt = d.lifetime && typeof d.lifetime === 'object' && d.lifetime.known === true ? {
    validityDays: num(d.lifetime.validity_days),
    bucket: LIFETIME_BUCKETS.includes(d.lifetime.bucket) ? d.lifetime.bucket : null,
    fits: regimeMapBool(d.lifetime.fits),
    cadenceDays: num(d.lifetime.cadence_days),
    cadenceSource: d.lifetime.cadence_source === 'history' || d.lifetime.cadence_source === 'validity' ? d.lifetime.cadence_source : null,
    reasons: Array.isArray(d.lifetime.manual_reasons) ? d.lifetime.manual_reasons.filter((x) => MANUAL_REASONS.includes(x)) : [],
    renewals: renewalsOf(d.lifetime.renewals),
    historyDays: num(d.lifetime.history_days), historyReadable: d.lifetime.history_readable === true,
  } : null
  if (!trap && !pinning && !lt) return null
  return { trap, pinning, lifetime: lt }
}

function regimeMapBool(m) {
  const out = {}
  for (const { key } of LIFETIME_REGIMES) out[key] = m?.[key] === true ? true : m?.[key] === false ? false : null
  return out
}

/** Bugün yürürlükteki aşama (Istanbul günü YYYY-MM-DD); hiçbiri değilse null. */
export function regimeInForce(todayIso) {
  let cur = null
  for (const r of LIFETIME_REGIMES) if (typeof todayIso === 'string' && todayIso >= r.from) cur = r
  return cur
}

/** Yuvarlanmış tam sayı metni; null → "—". */
export function workloadText(v, fmt = String) {
  return v == null ? '—' : fmt(v)
}

/**
 * Excel sayfaları (ilk satır başlık). Bilinmeyen değer BOŞ hücre, asla 0. Blok yoksa ilgili sayfa null.
 * `renewal` = tuzaklı kayıtlar (yenileme tarihi, veren CA, rehber); `lifetime` = takım başına ömür + yıllık iş yükü.
 */
export function renewalSheets(data, t, dateText = (d) => d) {
  const v = (x) => (num(x) == null ? '' : x)
  const team = (r) => (r.teamId == null ? t('pqp.teamNone') : (r.teamName || t('pqp.teamUnnamed')))
  const tv = trapView(data)
  let renewal = null
  if (tv) {
    renewal = [[t('pqp.x.domain'), t('pqp.x.port'), t('pqp.colTeam'), t('pqp.x.tier'), t('pqp.x.issuer'),
      t('pqp.kc.x.renewedAt'), t('pqp.kc.x.previousNotAfter'), t('pqp.x.notAfter'), t('pqp.kc.x.guidance'), t('pqp.kc.x.pinned')]]
    if (tv.unavailable) renewal.push([t('pqp.kc.trapUnavailable', v(tv.historyDays))])
    for (const r of tv.top) {
      renewal.push([r.domain, v(r.port), team(r), v(r.tier), r.issuer || '', istanbulDay(r.renewedAt || ''),
        istanbulDay(r.previousNotAfter || ''), istanbulDay(r.notAfter || ''), guidanceText(t, r.guidance, dateText),
        r.pinned ? t('pqp.x.yes') : ''])
    }
  }
  const lv = lifetimeView(data)
  let lifetime = null
  if (lv) {
    lifetime = [[t('pqp.colTeam'), t('pqp.kc.x.total'), t('pqp.kc.x.unknown'),
      ...LIFETIME_REGIMES.map((r) => t('pqp.kc.x.fits', r.days)), t('pqp.kc.x.manual'),
      t('pqp.kc.x.workCurrent'), ...LIFETIME_REGIMES.map((r) => t('pqp.kc.x.work', r.days))]]
    for (const r of lv.byTeam) {
      lifetime.push([team(r), v(r.total), v(r.unknown),
        ...LIFETIME_REGIMES.map((g) => v(r.fits?.[g.key])), v(r.manual),
        v(r.workload?.current), ...LIFETIME_REGIMES.map((g) => v(r.workload?.[g.key]))])
    }
    if (lv.workload) {
      lifetime.push([t('pqp.kc.x.allTeams'), v(lv.considered), v(lv.unknown),
        ...lv.regimes.map((g) => v(g.fits)), v(lv.manual.count),
        v(lv.workload.current), ...LIFETIME_REGIMES.map((g) => v(lv.workload[g.key]))])
    }
    // Tahmin notları (sayfanın sonunda; bilinmeyen kayıt varken iş yükü alt sınır, geçmiş okunamadıysa tempo geçerlilikten)
    if (lv.lowerBound) lifetime.push([t('pqp.kc.x.lowerBoundNote')])
    if (lv.partial) lifetime.push([t('pqp.kc.lifePartial')])
    lifetime.push([t('pqp.kc.x.estimateNote')])
  }
  return { renewal, lifetime, lifetimeLowerBound: lv?.lowerBound === true, lifetimePartial: lv?.partial === true }
}

/** Sunum satırı modeli: tuzak sayısı + 47 gün iş yükü (alan yoksa null; bilinmeyen sayı null). */
export function presentationRenewal(data) {
  const tv = trapView(data)
  const lv = lifetimeView(data)
  if (!tv && !lv) return null
  return {
    traps: tv && !tv.unavailable ? tv.count : null,
    current: lv?.workload ? lv.workload.current : null,
    r100: lv?.workload ? lv.workload.r100 : null,
    r47: lv?.workload ? lv.workload.r47 : null,
    lowerBound: lv?.lowerBound === true,
  }
}
