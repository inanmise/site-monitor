/**
 * Kuantum Geçişi grafik modeli (2026-12-24, paket H). SAF: veri yok / bozuk → "bilinmiyor" (asla 0 ya da yeşil).
 *
 * - Hız ve yetişme (burn-down): kritik sertifika gerçek eğrisi, kural gününe (15 Mart 2027, İstanbul günü) sıfıra
 *   inen GEREKEN çizgi, son 4 haftanın sağlam hızıyla (Theil–Sen eğimi) İZDÜŞÜM; ≥ 14 günlük geçmiş yoksa "toplanıyor".
 * - Seviye kutucuğu 30 günlük kıvılcım çizgisi + bu haftaki değişim (yön ancak iyi / kötü belliyse renkli).
 * - Neden etkisi (sunucunun `reason_impact`'i), öncelik baloncukları (`top_by_priority`), takım × seviye ısı haritası,
 *   takım hazırlık puanı çizgileri (`/api/pqc/team-scores`).
 */

/** Çizgi / dağılım grafiklerinin seviye listesi (kutucuklarla aynı sıra; Uygulanmaz da kutucukta var). */
export const TILE_LEVELS = ['CRITICAL', 'RISK', 'PARTIAL', 'READY', 'UNKNOWN', 'NOT_APPLICABLE']
/** Hız kararının istediği en az geçmiş (gün). */
export const PACE_MIN_DAYS = 14
/** Gerçek hızın ölçüldüğü pencere (son N gün). */
export const PACE_WINDOW_DAYS = 28
/** Haftalık değişim çubuklarının sayısı. */
export const VELOCITY_WEEKS = 8
/** Kıvılcım çizgisinin gün sayısı. */
export const SPARK_DAYS = 30
/** Isı haritasında en çok bu kadar takım (gerisi "+N takım daha"). */
export const HEATMAP_MAX_TEAMS = 15
/** Baloncuk büyüklüğü: katman ağırlığı (1. katman en büyük); katmansız orta. */
export const TIER_SIZE = { 1: 400, 2: 250, 3: 150, 4: 90 }
export const TIER_SIZE_NONE = 120

const n = (v) => (typeof v === 'number' && Number.isFinite(v) ? v : null)

/** 'yyyy-MM-dd' → UTC çağ günü (tam sayı); bozuk → null. */
export function dayIndex(day) {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(day ?? ''))
  if (!m) return null
  const t = Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3]))
  if (!Number.isFinite(t)) return null
  const d = new Date(t)
  if (d.getUTCDate() !== Number(m[3]) || d.getUTCMonth() !== Number(m[2]) - 1) return null
  return Math.round(t / 86400000)
}

/** Çağ günü → 'yyyy-MM-dd'. */
export function dayOfIndex(i) {
  return new Date(i * 86400000).toISOString().slice(0, 10)
}

/**
 * Theil–Sen eğimi (gün başına): ikili eğimlerin medyanı — tek bir aykırı gün eğimi çekmez. {x, y} noktaları; farklı x'li
 * en az iki nokta yoksa null. Çift sayıda eğimde iki ortancanın ortalaması. ≤ 60 nokta beklenir (1 770 ikili).
 */
export function theilSenSlope(points) {
  const pts = (Array.isArray(points) ? points : []).filter((p) => n(p?.x) != null && n(p?.y) != null)
  const slopes = []
  for (let i = 0; i < pts.length; i++) {
    for (let j = i + 1; j < pts.length; j++) {
      const dx = pts[j].x - pts[i].x
      if (dx !== 0) slopes.push((pts[j].y - pts[i].y) / dx)
    }
  }
  if (slopes.length === 0) return null
  slopes.sort((a, b) => a - b)
  const mid = slopes.length >> 1
  return slopes.length % 2 ? slopes[mid] : (slopes[mid - 1] + slopes[mid]) / 2
}

/** Seri noktaları gün sırasıyla, geçerli günler (aynı gün iki kez gelirse sonuncusu). */
function seriesRows(series) {
  const pts = Array.isArray(series?.points) ? series.points : []
  const byDay = new Map()
  for (const p of pts) {
    const x = dayIndex(p?.day)
    if (x == null) continue
    byDay.set(x, p)
  }
  return [...byDay.entries()].sort((a, b) => a[0] - b[0]).map(([x, p]) => ({ x, day: dayOfIndex(x), p }))
}

/** Bir günün değeri: o gün ya da en fazla {@code back} gün öncesindeki en yakın nokta; yoksa null. */
function valueOnOrBefore(rows, x, key, back) {
  for (let i = rows.length - 1; i >= 0; i--) {
    if (rows[i].x > x) continue
    if (x - rows[i].x > back) return null
    return n(rows[i].p?.[key])
  }
  return null
}

/** "Bugün": yanıtın `today` günü (son görüntüden önce değilse), yoksa son görüntünün günü. */
function anchorDay(series, lastX) {
  const todayX = dayIndex(series?.today)
  return todayX != null && todayX >= lastX ? todayX : lastX
}

/**
 * Son günlük görüntü eski mi: D gününün görüntüsü D günü 00:40'ta yazılır, yani bugünün ya da dünün görüntüsü tazedir;
 * daha eskisi (iş durmuş) eskidir.
 */
function snapshotStale(anchorX, lastX) {
  return anchorX - lastX > 1
}

/**
 * Hız ve yetişme modeli. {@code series} = `/api/pqc/series` yanıtı (points, today, deadline, collecting_since);
 * {@code live} = özetin canlı sayıları `{critical, unknown}` (kutucuktaki sayılar). Günlük görüntü günde bir yazılır,
 * bu yüzden "şimdi" canlı sayıdır; geçmiş eğri ve hız görüntülerden gelir.
 *
 * Dönüş {@code state}: `collecting` (geçmiş < {@link PACE_MIN_DAYS} gün — `since`, `have`), `passed` (kural günü geçti),
 * `ok`. `ok` iken: `current` (canlı kritik sayısı; canlı yoksa son görüntününki — `live` bayrağı), `unknownCount`
 * (canlı ölçülemeyen sayısı; okunamadıysa null), `todayX` (gereken çizgi, haftalık gereken ve izdüşüm bu günden ve
 * `current`'tan başlar), `stale` + `lastDay` (son görüntü dünden eski — iş durmuş olabilir), `daysLeft`, `weeksLeft`,
 * `requiredWeekly` (haftada gereken azalma), `actualWeekly` (son {@link PACE_WINDOW_DAYS} günün Theil–Sen hızı;
 * pozitif = azalıyor, null = ölçülemedi), `verdict` (`done` kritik yok VE ölçülemeyen yok | `zero_unknown` kritik yok
 * ama ölçülemeyen var ya da sayısı bilinmiyor — asla yeşil değil | `on_track` bu hızla yetişir | `behind` yetişmez |
 * `unknown` hız ölçülemedi), `projectedAtDeadline` (izdüşümle kural gününde kalan, ≥ 0), `zeroDay` (izdüşümün sıfıra
 * indiği gün), `rows` (grafik: {x, actual, required, projection}; geçmişteki boşluk günü `actual: null` — çizgi
 * köprülemez; canlı sayı bugünün noktası) ve `velocity` (haftalık değişim çubukları: {weekEnd, delta|null}).
 */
export function paceModel(series, { minDays = PACE_MIN_DAYS, windowDays = PACE_WINDOW_DAYS, live = null } = {}) {
  const rows = seriesRows(series).filter((r) => n(r.p?.CRITICAL) != null)
  // Paket K-D: iç hedef tarih tanımlıysa gereken çizgi / haftalık gereken / izdüşüm o güne göre (yoksa kural günü)
  const deadlineX = dayIndex(series?.target_date || series?.deadline)
  if (rows.length === 0 || deadlineX == null) {
    return { state: 'collecting', since: series?.collecting_since || null, have: 0 }
  }
  const first = rows[0]
  const last = rows[rows.length - 1]
  const span = last.x - first.x
  if (span < minDays) return { state: 'collecting', since: series?.collecting_since || first.day, have: span }
  const anchorX = anchorDay(series, last.x)
  const liveCritical = n(live?.critical)
  const isLive = liveCritical != null
  const current = isLive ? liveCritical : n(last.p.CRITICAL)
  const unknownCount = isLive ? n(live?.unknown) : n(last.p.UNKNOWN)
  const stale = snapshotStale(anchorX, last.x)
  const daysLeft = deadlineX - anchorX
  if (daysLeft <= 0) return { state: 'passed', current, daysLeft, live: isLive, stale, lastDay: last.day }
  const weeksLeft = daysLeft / 7
  const requiredWeekly = current / weeksLeft
  const windowPts = rows.filter((r) => r.x >= last.x - windowDays).map((r) => ({ x: r.x, y: n(r.p.CRITICAL) }))
  const slope = windowPts.length >= 2 ? theilSenSlope(windowPts) : null
  const actualWeekly = slope == null ? null : (-slope * 7 || 0)   // düz seri -0 değil 0 (ekranda "-0 / hafta" yazmaz)
  let verdict
  let projectedAtDeadline = null
  let zeroDay = null
  if (current === 0) {
    // "Kritik yok" yalnız ölçülemeyen de yokken yeşil; ölçülemeyen kayıtların arasında kritik olabilir
    verdict = unknownCount === 0 ? 'done' : 'zero_unknown'
    projectedAtDeadline = 0
  } else if (slope == null) {
    verdict = 'unknown'
  } else if (slope >= 0) {
    verdict = 'behind'
    projectedAtDeadline = Math.max(0, Math.round(current + slope * (deadlineX - anchorX)))
  } else {
    const zx = anchorX + Math.ceil(current / -slope)
    projectedAtDeadline = Math.max(0, Math.round(current + slope * (deadlineX - anchorX)))
    if (zx <= deadlineX) { verdict = 'on_track'; zeroDay = dayOfIndex(zx); projectedAtDeadline = 0 }
    else verdict = 'behind'
  }

  // Grafik satırları: geçmiş (boşluk = null), bugün (canlı sayı; gereken + izdüşüm başlangıcı), sıfır günü, kural günü
  const chart = new Map()
  const put = (x, k, v) => { const r = chart.get(x) || { x }; r[k] = v; chart.set(x, r) }
  rows.forEach((r, i) => {
    if (i > 0 && r.x - rows[i - 1].x > 1) put(rows[i - 1].x + 1, 'actual', null)
    put(r.x, 'actual', n(r.p.CRITICAL))
  })
  if (isLive) {
    if (anchorX - last.x > 1) put(last.x + 1, 'actual', null)   // eski görüntü ile bugün arası köprülenmez
    put(anchorX, 'actual', current)
  }
  put(anchorX, 'required', current)
  put(deadlineX, 'required', 0)
  if (slope != null && current > 0) {
    put(anchorX, 'projection', current)
    if (zeroDay != null) {
      put(dayIndex(zeroDay), 'projection', 0)
      put(deadlineX, 'projection', 0)
    } else {
      put(deadlineX, 'projection', projectedAtDeadline)
    }
  }
  const chartRows = [...chart.values()].sort((a, b) => a.x - b.x)

  // Haftalık değişim: hafta sonu değeri − hafta başı değeri (sınır günü yoksa ≤ 3 gün öncesi; o da yoksa boş)
  const velocity = []
  for (let k = VELOCITY_WEEKS - 1; k >= 0; k--) {
    const end = last.x - 7 * k
    const start = end - 7
    if (start < first.x - 3) continue
    const a = valueOnOrBefore(rows, start, 'CRITICAL', 3)
    const b = valueOnOrBefore(rows, end, 'CRITICAL', 3)
    velocity.push({ weekEnd: dayOfIndex(end), delta: a == null || b == null ? null : b - a })
  }

  return {
    state: 'ok', current, unknownCount, live: isLive, stale, lastDay: last.day, daysLeft, weeksLeft, requiredWeekly,
    actualWeekly, verdict, projectedAtDeadline, zeroDay, deadlineX, todayX: anchorX, lastX: last.x, firstX: first.x,
    rows: chartRows, velocity,
  }
}

/**
 * Seviye kutucuğu eğilimi. {@code live} = özetin canlı seviye sayıları (`data.levels`, kutucuktaki sayılar).
 *
 * Kıvılcım: bugünle biten {@code days} gün (eksik gün null — çizgi orada kırılır; görüntü eskiyse sondaki boşluk
 * görünür); bugünün noktası canlı sayıdır. Bu haftaki değişim: canlı sayı − TAM 7 gün önceki görüntü; canlı sayı
 * yoksa son görüntü − ondan tam 7 gün önceki görüntü (yalnız son görüntü tazeyken). O gün görüntüsü yoksa ya da
 * görüntü eskiyse değişim gösterilmez (null) — aralığı 7 günden farklı bir fark "bu hafta" diye yazılmaz.
 * Seri yoksa / boşsa null.
 */
export function tileTrends(series, { days = SPARK_DAYS, live = null } = {}) {
  const rows = seriesRows(series)
  if (rows.length === 0) return null
  const last = rows[rows.length - 1]
  const anchorX = anchorDay(series, last.x)
  const stale = snapshotStale(anchorX, last.x)
  const from = anchorX - (days - 1)
  const byX = new Map(rows.map((r) => [r.x, r.p]))
  const liveLevels = live && typeof live === 'object' ? live : null
  const out = {}
  for (const level of TILE_LEVELS) {
    const liveNow = liveLevels ? n(liveLevels[level]) : null
    const spark = []
    for (let x = from; x <= anchorX; x++) {
      if (x === anchorX && liveNow != null) { spark.push(liveNow); continue }
      const p = byX.get(x)
      spark.push(p ? n(p[level]) : null)
    }
    let weekDelta = null
    if (liveNow != null) {
      const before = byX.has(anchorX - 7) ? n(byX.get(anchorX - 7)[level]) : null
      weekDelta = before == null ? null : liveNow - before
    } else if (!stale) {
      const now = n(last.p[level])
      const before = byX.has(last.x - 7) ? n(byX.get(last.x - 7)[level]) : null
      weekDelta = now == null || before == null ? null : now - before
    }
    out[level] = { spark, weekDelta }
  }
  return out
}

/**
 * Haftalık değişimin tonu: kritik / riskli azalması iyi, hazır artması iyi. Kısmi, bilinmeyen ve uygulanmaz yönsüz
 * (kısmi azalması riskliye düşmek de olabilir, artması riskliden çıkmak da). Değişim yok / bilinmiyor → nötr.
 */
export function weekDeltaTone(level, delta) {
  if (n(delta) == null || delta === 0) return 'neutral'
  if (level === 'CRITICAL' || level === 'RISK') return delta < 0 ? 'good' : 'bad'
  if (level === 'READY') return delta > 0 ? 'good' : 'bad'
  return 'neutral'
}

/**
 * Satırdaki değer iki yanı boş (null / satır yok) tek nokta mı — çizgi grafiği onu çizemez (sıfır uzunluklu yol), bu
 * yüzden nokta olarak çizilir. Değer yoksa false.
 */
export function isLonePoint(rows, i, key) {
  const v = rows?.[i]?.[key]
  if (n(v) == null) return false
  return n(rows[i - 1]?.[key]) == null && n(rows[i + 1]?.[key]) == null
}

/** Kıvılcım çizgisi SVG yolları (boşlukta kırılır): genişlik × yükseklik kutusunda; tek nokta kısa yatay çizgi. */
export function sparkPaths(values, { width = 64, height = 20, pad = 2 } = {}) {
  const vs = Array.isArray(values) ? values : []
  const known = vs.filter((v) => n(v) != null)
  if (known.length === 0) return []
  const max = Math.max(...known)
  const min = Math.min(...known)
  const span = max - min || 1
  const step = vs.length > 1 ? (width - pad * 2) / (vs.length - 1) : 0
  const y = (v) => (max === min ? height / 2 : pad + (height - pad * 2) * (1 - (v - min) / span))
  const paths = []
  let cur = []
  vs.forEach((v, i) => {
    if (n(v) == null) { if (cur.length) paths.push(cur); cur = []; return }
    cur.push([pad + step * i, y(v)])
  })
  if (cur.length) paths.push(cur)
  return paths.map((seg) => (seg.length === 1
    ? `M${(seg[0][0] - 1.5).toFixed(1)},${seg[0][1].toFixed(1)}h3`
    : 'M' + seg.map(([x, yy]) => `${x.toFixed(1)},${yy.toFixed(1)}`).join('L')))
}

/**
 * Neden etkisi satırları (`reason_impact`): alan yoksa (eski sunucu) null. Sıra iyileşen ↓ (sunucuyla aynı).
 * Her satır {reason, affected, improved, resolved, fromCritical}.
 */
export function reasonImpactRows(data) {
  const ri = data?.reason_impact
  if (!ri || typeof ri !== 'object' || !Array.isArray(ri.items)) return null
  const items = ri.items.filter((m) => m && typeof m.reason === 'string').map((m) => ({
    reason: m.reason,
    affected: n(m.affected) ?? 0,
    improved: n(m.improved) ?? 0,
    resolved: n(m.resolved) ?? 0,
    fromCritical: n(m.from_critical) ?? 0,
  }))
  items.sort((a, b) => b.improved - a.improved || b.affected - a.affected)
  return { considered: n(ri.considered) ?? 0, unsimulated: n(ri.unsimulated) ?? 0, items }
}

/**
 * Öncelik baloncukları (`top_by_priority`): x = bitişe kalan gün, y = öncelik puanı, z = katman ağırlığı, `hndl`
 * renk. Bitiş günü ya da puanı olmayan satır çizilmez (sayısı `unplotted`). Alan yoksa null.
 */
export function bubblePoints(data) {
  const rows = Array.isArray(data?.top_by_priority) ? data.top_by_priority : null
  if (!rows) return null
  const points = []
  let unplotted = 0
  for (const r of rows) {
    const x = n(r?.days_remaining)
    const y = n(r?.priority)
    if (x == null || y == null || !r?.domain) { unplotted++; continue }
    points.push({
      domain: r.domain, port: r.port ?? null, x, y, z: TIER_SIZE[r.tier] ?? TIER_SIZE_NONE,
      hndl: r.hndl === true, level: r.level || null, tier: r.tier ?? null, team: r.team_name || null,
      band: r.priority_band || null,
    })
  }
  return { points, unplotted }
}

/**
 * Takım × seviye ısı haritası (`by_team`): en çok {@code max} takım (özetin sırası — en kötü önce), sütun en büyüğü
 * (hücre yoğunluğu o seviyenin en büyük değerine göre — kritiklerin nerede toplandığı görünür) ve takım başına
 * oranlar (yığılmış çubuk). Takım yoksa boş satırlar.
 */
export function heatmapRows(data, max = HEATMAP_MAX_TEAMS) {
  const all = Array.isArray(data?.by_team) ? data.by_team : []
  const rows = all.slice(0, max).map((r) => {
    const counts = {}
    let total = 0
    for (const l of TILE_LEVELS) { const c = n(r?.levels?.[l]) ?? 0; counts[l] = c; total += c }
    return { teamId: r?.team_id ?? null, name: r?.team_name || null, counts, total }
  })
  const colMax = {}
  for (const l of TILE_LEVELS) colMax[l] = rows.reduce((m, r) => Math.max(m, r.counts[l]), 0)
  return { rows, colMax, more: Math.max(0, all.length - rows.length) }
}

/** Isı hücresi yoğunluğu (0–1): 0 sayı → 0; aksi hâlde en az 0,15 (sıfır olmayan hücre hep görünür). */
export function heatIntensity(count, colMax) {
  if (!n(count) || !n(colMax)) return 0
  return Math.max(0.15, Math.min(1, count / colMax))
}

/**
 * Takım puanı çizgileri (`/api/pqc/team-scores`): gün sıralı birleşik satırlar ({day, t0, t1, …}; puanı olmayan gün
 * null — çizgi kırılır) ve takımlar ({key, teamId, name, color, dash}). Renk yalnız durum dışı belirteçler (mavi / mor +
 * koyu karışımları); sekiz takımın her biri ayrı bir {renk, çizgi deseni} çifti alır — aynı tonu paylaşan iki takım
 * desenle de ayrılır (1. ile 3. takım: düz ile kesikli), açıklamada da çizgi örneği desenle çizilir.
 */
export const TEAM_LINE_COLORS = [
  'var(--chart-1)', 'var(--chart-5)',
  'color-mix(in oklab, var(--chart-1) 50%, var(--foreground))', 'color-mix(in oklab, var(--chart-5) 50%, var(--foreground))',
]
/** Takım sırasına göre çizgi deseni (null = düz); renkle birlikte ilk 8 takımda her çift ayrı. */
export const TEAM_LINE_DASHES = [null, null, '6 3', '6 3', '2 3', '2 3', '10 3 2 3', '10 3 2 3']
export function teamScoreLines(resp) {
  const teams = Array.isArray(resp?.teams) ? resp.teams : null
  if (!teams) return null
  const byDay = new Map()
  const lines = teams.map((tm, i) => {
    const key = `t${i}`
    for (const p of Array.isArray(tm?.points) ? tm.points : []) {
      const x = dayIndex(p?.day)
      if (x == null) continue
      const row = byDay.get(x) || { x, day: dayOfIndex(x) }
      row[key] = n(p.score)
      byDay.set(x, row)
    }
    return {
      key, teamId: tm?.team_id ?? null, name: tm?.team_name || null,
      color: TEAM_LINE_COLORS[i % TEAM_LINE_COLORS.length], dash: TEAM_LINE_DASHES[i % TEAM_LINE_DASHES.length],
    }
  })
  const rows = [...byDay.values()].sort((a, b) => a.x - b.x)
  for (const r of rows) for (const l of lines) if (!(l.key in r)) r[l.key] = null
  const anyScore = rows.some((r) => lines.some((l) => r[l.key] != null))
  return {
    rows, lines, anyScore,
    total: n(resp?.teams_total) ?? lines.length, more: Math.max(0, (n(resp?.teams_total) ?? lines.length) - lines.length),
  }
}
