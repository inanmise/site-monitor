import { describe, it, expect } from 'vitest'
import {
  dayIndex, dayOfIndex, theilSenSlope, paceModel, tileTrends, weekDeltaTone, sparkPaths, reasonImpactRows,
  bubblePoints, heatmapRows, heatIntensity, teamScoreLines, isLonePoint, PACE_MIN_DAYS, TILE_LEVELS, TIER_SIZE, TIER_SIZE_NONE,
  HEATMAP_MAX_TEAMS, TEAM_LINE_COLORS, TEAM_LINE_DASHES,
} from '../components/pqc/charts/pqcChartsModel.js'

/**
 * Kuantum Geçişi grafik modeli (paket H, 2026-12-24): hız / yetişme, kıvılcım + haftalık değişim, neden etkisi,
 * öncelik baloncukları, ısı haritası, takım puanı çizgileri. Bilinmeyen asla 0 ya da "yetişir" olmaz.
 */

/** {start, values[]} → series yanıtı; null değer = o gün görüntü yok (nokta yazılmaz). */
function series(start, values, { deadline = '2027-03-15', today, level = 'CRITICAL', extra = {} } = {}) {
  const base = dayIndex(start)
  const points = []
  values.forEach((v, i) => {
    if (v == null) return
    points.push({ day: dayOfIndex(base + i), [level]: v, ...extra })
  })
  return { points, deadline, today: today || dayOfIndex(base + values.length - 1), collecting_since: start }
}

describe('dayIndex / dayOfIndex', () => {
  it('gidiş dönüş; bozuk ya da var olmayan gün null', () => {
    expect(dayOfIndex(dayIndex('2027-03-15'))).toBe('2027-03-15')
    expect(dayIndex('2027-03-16') - dayIndex('2027-03-15')).toBe(1)
    expect(dayIndex('2026-02-31')).toBeNull()
    expect(dayIndex('2026-13-01')).toBeNull()
    expect(dayIndex('15.03.2027')).toBeNull()
    expect(dayIndex(null)).toBeNull()
  })
})

describe('theilSenSlope', () => {
  it('doğrusal veride eğim tam; tek aykırı gün eğimi çekmez (en küçük kareler çekerdi)', () => {
    const line = [0, 1, 2, 3, 4, 5, 6].map((x) => ({ x, y: 100 - 2 * x }))
    expect(theilSenSlope(line)).toBe(-2)
    const outlier = line.map((p) => (p.x === 3 ? { ...p, y: 500 } : p))
    expect(theilSenSlope(outlier)).toBe(-2)
  })
  it('çift sayıda eğimde iki ortancanın ortalaması; tek nokta / aynı x / boş → null', () => {
    expect(theilSenSlope([{ x: 0, y: 0 }, { x: 1, y: 1 }, { x: 2, y: 4 }])).toBe(2)   // eğimler 1, 2, 3 → 2
    expect(theilSenSlope([{ x: 0, y: 0 }, { x: 1, y: 2 }, { x: 2, y: 2 }, { x: 3, y: 6 }])).toBeCloseTo(2, 6)
    expect(theilSenSlope([{ x: 1, y: 5 }])).toBeNull()
    expect(theilSenSlope([{ x: 1, y: 5 }, { x: 1, y: 7 }])).toBeNull()
    expect(theilSenSlope([])).toBeNull()
    expect(theilSenSlope(null)).toBeNull()
  })
})

describe('paceModel', () => {
  it(`${PACE_MIN_DAYS} günden kısa geçmiş "toplanıyor" (karar yok); boş seri de`, () => {
    expect(paceModel(series('2026-12-15', [10, 9, 8, 7]))).toMatchObject({ state: 'collecting', have: 3 })
    expect(paceModel({ points: [], deadline: '2027-03-15' })).toMatchObject({ state: 'collecting', have: 0 })
    expect(paceModel(null)).toMatchObject({ state: 'collecting' })
  })

  it('haftada 7 azalan 70 kritik, 10 hafta kala: gereken 7 / hafta, gerçek 7 / hafta → yetişir, sıfır günü kural günü ya da önce', () => {
    // 29 gün boyunca günde 1 azalış (98 → 70); bugün = 2027-01-04, kural gününe 70 gün = 10 hafta
    const vals = Array.from({ length: 29 }, (_, i) => 98 - i)
    const m = paceModel(series('2026-12-07', vals, { today: '2027-01-04' }))
    expect(m.state).toBe('ok')
    expect(m.current).toBe(70)
    expect(m.daysLeft).toBe(70)
    expect(m.weeksLeft).toBe(10)
    expect(m.requiredWeekly).toBe(7)
    expect(m.actualWeekly).toBe(7)
    expect(m.verdict).toBe('on_track')
    expect(m.zeroDay).toBe('2027-03-15')
    expect(m.projectedAtDeadline).toBe(0)
  })

  it('daha yavaş azalış → yetişmez ve kural gününde kalan izdüşümü; artış / düz → yetişmez', () => {
    const slow = Array.from({ length: 29 }, (_, i) => 100 - Math.floor(i / 2))   // ≈ 0,5 / gün
    const m = paceModel(series('2026-12-07', slow, { today: '2027-01-04' }))
    expect(m.verdict).toBe('behind')
    expect(m.zeroDay).toBeNull()
    expect(m.projectedAtDeadline).toBeGreaterThan(0)
    const flat = paceModel(series('2026-12-07', Array(29).fill(40), { today: '2027-01-04' }))
    expect(flat.verdict).toBe('behind')
    expect(Object.is(flat.actualWeekly, 0)).toBe(true)   // -0 değil: ekranda "-0 / week" yazmaz
    expect(flat.projectedAtDeadline).toBe(40)
    const up = paceModel(series('2026-12-07', Array.from({ length: 29 }, (_, i) => 10 + i), { today: '2027-01-04' }))
    expect(up.verdict).toBe('behind')
    expect(up.actualWeekly).toBeLessThan(0)
  })

  it('kritik yok → tamam yalnız ölçülemeyen de yokken; ölçülemeyen var / sayısı bilinmiyor → nötr; kural günü geçti → passed', () => {
    const vals = [...Array(20).fill(5), ...Array(9).fill(0)]
    const done = paceModel(series('2026-12-07', vals, { today: '2027-01-04', extra: { UNKNOWN: 0 } }))
    expect(done.verdict).toBe('done')
    const withUnknown = paceModel(series('2026-12-07', vals, { today: '2027-01-04', extra: { UNKNOWN: 40 } }))
    expect(withUnknown.verdict).toBe('zero_unknown')
    expect(withUnknown.unknownCount).toBe(40)
    const noField = paceModel(series('2026-12-07', vals, { today: '2027-01-04' }))
    expect(noField.verdict).toBe('zero_unknown')
    expect(noField.unknownCount).toBeNull()
    const passed = paceModel(series('2027-03-01', Array(20).fill(3)))
    expect(passed.state).toBe('passed')
  })

  it('canlı sayı: "şimdi" canlıdır; görüntüde 0 olsa da canlı kritik 3 ise tamam değil (gün içi artış)', () => {
    const vals = Array(29).fill(0)
    const s = series('2026-12-07', vals, { today: '2027-01-04', extra: { UNKNOWN: 0 } })
    const m = paceModel(s, { live: { critical: 3, unknown: 0 } })
    expect(m.live).toBe(true)
    expect(m.current).toBe(3)
    expect(m.verdict).toBe('behind')                    // düz geçmiş, 3 kritik → yetişmez; asla "Kritik yok"
    expect(m.rows.find((r) => r.x === m.todayX).actual).toBe(3)   // bugünün noktası canlı sayı
    const done = paceModel(s, { live: { critical: 0, unknown: 0 } })
    expect(done.verdict).toBe('done')
    const unk = paceModel(s, { live: { critical: 0, unknown: 40 } })
    expect(unk.verdict).toBe('zero_unknown')            // 40 ölçülemeyen varken yeşil "Kritik yok" yok
    const unkNa = paceModel(s, { live: { critical: 0 } })
    expect(unkNa.verdict).toBe('zero_unknown')
    expect(unkNa.unknownCount).toBeNull()
  })

  it('gereken çizgi, haftalık gereken ve izdüşüm bugünden ve canlı sayıdan başlar; eski görüntü notu', () => {
    // Görüntüler 2026-12-07 … 2026-12-30 (günde 1 azalış), iş durdu; bugün 2027-01-04, canlı 60
    const vals = Array.from({ length: 24 }, (_, i) => 98 - i)
    const s = series('2026-12-07', vals, { today: '2027-01-04' })
    const m = paceModel(s, { live: { critical: 60, unknown: 0 } })
    expect(m.todayX).toBe(dayIndex('2027-01-04'))
    expect(m.lastX).toBe(dayIndex('2026-12-30'))
    expect(m.stale).toBe(true)
    expect(m.lastDay).toBe('2026-12-30')
    expect(m.daysLeft).toBe(70)
    expect(m.requiredWeekly).toBe(6)                    // 60 / 10 hafta — canlı sayı ve bugün
    const today = m.rows.find((r) => r.x === m.todayX)
    expect(today).toMatchObject({ actual: 60, required: 60, projection: 60 })
    expect(m.rows.find((r) => r.x === m.lastX).required).toBeUndefined()
    // eski görüntü ile bugün arası köprülenmez (boşluk günü null)
    expect(m.rows.find((r) => r.x === m.lastX + 1)).toEqual({ x: m.lastX + 1, actual: null })
    expect(m.zeroDay).toBe('2027-03-05')                // bugün + 60 gün (günde 1)
    // taze: dünün görüntüsü eski sayılmaz
    const fresh = paceModel(series('2026-12-07', Array.from({ length: 28 }, (_, i) => 98 - i), { today: '2027-01-04' }),
      { live: { critical: 70, unknown: 0 } })
    expect(fresh.stale).toBe(false)
  })

  it('pencerede iki nokta yoksa hız ölçülemez → bilinmiyor (asla yetişir değil)', () => {
    // 20 günlük geçmiş, son 28 günde yalnız son nokta: ilk nokta 40 gün önce
    const vals = [50, ...Array(39).fill(null), 45]
    const m = paceModel(series('2026-11-25', vals, { today: '2027-01-03' }), { windowDays: 28 })
    expect(m.state).toBe('ok')
    expect(m.actualWeekly).toBeNull()
    expect(m.verdict).toBe('unknown')
  })

  it('grafik satırları: geçmişteki boş gün null (çizgi köprülemez), gereken çizgi bugünden kural gününe 0', () => {
    const vals = [20, 19, null, null, 16, ...Array.from({ length: 12 }, (_, i) => 15 - i)]
    const m = paceModel(series('2026-12-01', vals))
    const gap = m.rows.find((r) => r.x === dayIndex('2026-12-03'))
    expect(gap).toEqual({ x: dayIndex('2026-12-03'), actual: null })
    const last = m.rows.find((r) => r.x === m.lastX)
    expect(last.required).toBe(m.current)
    expect(m.rows.find((r) => r.x === m.deadlineX).required).toBe(0)
    expect(m.rows.map((r) => r.x)).toEqual([...m.rows.map((r) => r.x)].sort((a, b) => a - b))
  })

  it('haftalık değişim: hafta sonu − hafta başı; yeterli geçmiş olmayan hafta yazılmaz, eksik sınır günü null', () => {
    const vals = Array.from({ length: 29 }, (_, i) => 100 - i)
    const m = paceModel(series('2026-12-07', vals, { today: '2027-01-04' }))
    expect(m.velocity.length).toBe(4)
    expect(m.velocity.every((w) => w.delta === -7)).toBe(true)
    const holes = vals.map((v, i) => (i >= 4 && i <= 12 ? null : v))   // 7. gün sınırı çevresi 9 gün boş
    const h = paceModel(series('2026-12-07', holes, { today: '2027-01-04' }))
    expect(h.velocity.some((w) => w.delta === null)).toBe(true)
  })
})

describe('tileTrends / weekDeltaTone', () => {
  it('canlı sayıyla: kıvılcımın son noktası canlı, değişim = canlı − TAM 7 gün önceki görüntü; o gün yoksa fark yok', () => {
    const extra = { RISK: 4, PARTIAL: 2, READY: 30, UNKNOWN: 1, NOT_APPLICABLE: 0 }
    const s = series('2026-12-01', Array.from({ length: 31 }, (_, i) => 40 - i), { extra })   // son gün 2026-12-31 = bugün
    const tt = tileTrends(s, { live: { CRITICAL: 2, RISK: 4, PARTIAL: 2, READY: 33, UNKNOWN: 1, NOT_APPLICABLE: 0 } })
    expect(tt.CRITICAL.spark[29]).toBe(2)
    expect(tt.CRITICAL.weekDelta).toBe(2 - 17)          // 7 gün önce (2026-12-24) görüntüde 17
    expect(tt.READY.weekDelta).toBe(3)
    // 7 gün önceki gün görüntüsüz → yakın günle tahmin edilmez, fark gösterilmez
    const holes = Array.from({ length: 31 }, (_, i) => (i === 23 ? null : 40 - i))
    const th = tileTrends(series('2026-12-01', holes, { extra }), { live: { CRITICAL: 2 } })
    expect(th.CRITICAL.weekDelta).toBeNull()
  })

  it('eski görüntü: canlı sayı yoksa fark gösterilmez; kıvılcım bugüne kadar uzar ve sondaki boşluk görünür', () => {
    const s = series('2026-12-01', Array.from({ length: 20 }, (_, i) => 40 - i), { today: '2026-12-31' })   // son görüntü 12-20
    const tt = tileTrends(s)
    expect(tt.CRITICAL.weekDelta).toBeNull()
    expect(tt.CRITICAL.spark).toHaveLength(30)
    expect(tt.CRITICAL.spark.slice(-11).every((v) => v == null)).toBe(true)
    // canlı sayıyla: 7 gün önce (12-24) görüntü yok → fark yine yok, ama kıvılcımın son noktası canlı
    const tl = tileTrends(s, { live: { CRITICAL: 5 } })
    expect(tl.CRITICAL.weekDelta).toBeNull()
    expect(tl.CRITICAL.spark[29]).toBe(5)
  })

  it('30 günlük kıvılcım (eksik gün null), haftalık değişim 7 gün önceye göre; 7 gün önce yoksa null', () => {
    const extra = { RISK: 4, PARTIAL: 2, READY: 30, UNKNOWN: 1, NOT_APPLICABLE: 0 }
    const s = series('2026-12-01', Array.from({ length: 31 }, (_, i) => 40 - i), { extra })
    const tt = tileTrends(s)
    expect(Object.keys(tt)).toEqual(TILE_LEVELS)
    expect(tt.CRITICAL.spark).toHaveLength(30)
    expect(tt.CRITICAL.spark[29]).toBe(10)
    expect(tt.CRITICAL.weekDelta).toBe(-7)
    expect(tt.READY.weekDelta).toBe(0)
    const short = tileTrends(series('2026-12-28', [5, 4, 3]))
    expect(short.CRITICAL.weekDelta).toBeNull()
    expect(short.CRITICAL.spark.filter((v) => v != null)).toEqual([5, 4, 3])
    expect(tileTrends({ points: [] })).toBeNull()
    expect(tileTrends(null)).toBeNull()
  })
  it('ton yalnız yön belliyse: kritik / riskli / kısmi azalması, hazır artması iyi; bilinmeyen / uygulanmaz nötr', () => {
    expect(weekDeltaTone('CRITICAL', -3)).toBe('good')
    expect(weekDeltaTone('RISK', 2)).toBe('bad')
    expect(weekDeltaTone('PARTIAL', -1)).toBe('neutral')   // kısmi azalması riskliye düşmek de olabilir: yönsüz
    expect(weekDeltaTone('PARTIAL', 4)).toBe('neutral')
    expect(weekDeltaTone('READY', 5)).toBe('good')
    expect(weekDeltaTone('READY', -5)).toBe('bad')
    expect(weekDeltaTone('UNKNOWN', -5)).toBe('neutral')
    expect(weekDeltaTone('NOT_APPLICABLE', 3)).toBe('neutral')
    expect(weekDeltaTone('CRITICAL', 0)).toBe('neutral')
    expect(weekDeltaTone('CRITICAL', null)).toBe('neutral')
  })
})

describe('isLonePoint', () => {
  it('yalnız iki yanı boş olan değer tek başınadır; 0 da değerdir', () => {
    const rows = [{ v: 5 }, { v: null }, { v: 0 }, { v: null }, { v: 2 }, { v: 3 }]
    expect(isLonePoint(rows, 0, 'v')).toBe(true)
    expect(isLonePoint(rows, 1, 'v')).toBe(false)
    expect(isLonePoint(rows, 2, 'v')).toBe(true)
    expect(isLonePoint(rows, 4, 'v')).toBe(false)
    expect(isLonePoint(rows, 5, 'v')).toBe(false)
    expect(isLonePoint([{ v: 1 }], 0, 'v')).toBe(true)
    expect(isLonePoint(null, 0, 'v')).toBe(false)
    expect(isLonePoint(rows, 9, 'v')).toBe(false)
  })
})

describe('sparkPaths', () => {
  it('boşlukta kırılır, tek nokta kısa çizgi, hepsi bilinmiyor → yol yok', () => {
    expect(sparkPaths([1, 2, null, 3, 4])).toHaveLength(2)
    expect(sparkPaths([null, 5, null])[0]).toMatch(/h3$/)
    expect(sparkPaths([null, null])).toEqual([])
    expect(sparkPaths([])).toEqual([])
    const flat = sparkPaths([3, 3, 3], { height: 20 })[0]
    expect(flat).toContain(',10.0')
  })
})

describe('reasonImpactRows', () => {
  it('eski sunucu (alan yok) null; satırlar iyileşen ↓, sayılar sayısal', () => {
    expect(reasonImpactRows({})).toBeNull()
    expect(reasonImpactRows({ reason_impact: { items: 'x' } })).toBeNull()
    const r = reasonImpactRows({ reason_impact: { considered: 9, unsimulated: 1, items: [
      { reason: 'LEAF_P256', affected: 4, improved: 0, resolved: 0, from_critical: 0 },
      { reason: 'CHROME_P256_CA', affected: 3, improved: 3, resolved: 2, from_critical: 3 },
      { reason: 'NO_PQ_KEX', affected: 5, improved: 3, resolved: 1, from_critical: 0 },
      { bad: true },
    ] } })
    expect(r.considered).toBe(9)
    expect(r.unsimulated).toBe(1)
    expect(r.items.map((i) => i.reason)).toEqual(['NO_PQ_KEX', 'CHROME_P256_CA', 'LEAF_P256'])
    expect(r.items[1]).toEqual({ reason: 'CHROME_P256_CA', affected: 3, improved: 3, resolved: 2, fromCritical: 3 })
  })
})

describe('bubblePoints', () => {
  it('kalan gün / puan / alan adı olmayan satır çizilmez ve sayılır; katman ağırlığı, HNDL', () => {
    expect(bubblePoints({})).toBeNull()
    const b = bubblePoints({ top_by_priority: [
      { domain: 'a.example', days_remaining: 30, priority: 90, tier: 1, hndl: true, level: 'CRITICAL' },
      { domain: 'b.example', days_remaining: -5, priority: 60, tier: null, hndl: false },
      { domain: 'c.example', days_remaining: null, priority: 70, tier: 2 },
      { domain: 'd.example', days_remaining: 12, priority: null },
      { days_remaining: 3, priority: 50 },
    ] })
    expect(b.points).toHaveLength(2)
    expect(b.unplotted).toBe(3)
    expect(b.points[0]).toMatchObject({ domain: 'a.example', x: 30, y: 90, z: TIER_SIZE[1], hndl: true })
    expect(b.points[1]).toMatchObject({ x: -5, z: TIER_SIZE_NONE, hndl: false })
  })
})

describe('heatmapRows / heatIntensity', () => {
  it(`en çok ${HEATMAP_MAX_TEAMS} takım (+N), sütun en büyüğü, toplam; eksik seviye 0`, () => {
    const by = Array.from({ length: 18 }, (_, i) => ({ team_id: i + 1, team_name: `T${i + 1}`, levels: { CRITICAL: i, READY: 2 } }))
    const h = heatmapRows({ by_team: by })
    expect(h.rows).toHaveLength(HEATMAP_MAX_TEAMS)
    expect(h.more).toBe(3)
    expect(h.colMax.CRITICAL).toBe(14)
    expect(h.colMax.RISK).toBe(0)
    expect(h.rows[3]).toMatchObject({ teamId: 4, name: 'T4', total: 5 })
    expect(heatmapRows({}).rows).toEqual([])
  })
  it('sıfır hücre 0, sıfır olmayan en az 0,15, en büyük 1', () => {
    expect(heatIntensity(0, 10)).toBe(0)
    expect(heatIntensity(1, 1000)).toBe(0.15)
    expect(heatIntensity(10, 10)).toBe(1)
    expect(heatIntensity(5, 0)).toBe(0)
  })
})

describe('teamScoreLines', () => {
  it('birleşik gün satırları; puanı olmayan gün null; renk durum dışı, her takım ayrı {renk, desen} çifti', () => {
    expect(teamScoreLines({})).toBeNull()
    const teams = Array.from({ length: 6 }, (_, i) => ({ team_id: i + 1, team_name: `Takım ${i + 1}`, points: [
      { day: '2026-12-01', score: i === 0 ? 50 : null }, { day: '2026-12-02', score: 60 + i },
    ] }))
    const l = teamScoreLines({ teams, teams_total: 9 })
    expect(l.rows.map((r) => r.day)).toEqual(['2026-12-01', '2026-12-02'])
    expect(l.rows[0].t0).toBe(50)
    expect(l.rows[0].t1).toBeNull()
    expect(l.rows[1].t5).toBe(65)
    expect(l.lines[0].color).toBe(TEAM_LINE_COLORS[0])
    expect(l.lines.every((x) => !/chart-[234]/.test(x.color))).toBe(true)
    expect(l.lines[0].dash).toBeNull()
    expect(l.lines[2].dash).toBe('6 3')                 // 1. ile 3. takım aynı tonu paylaşır → desenle de ayrılır
    expect(l.lines[4].dash).toBe('2 3')
    expect(l.anyScore).toBe(true)
    expect(l.more).toBe(3)
    const none = teamScoreLines({ teams: [{ team_id: 1, team_name: 'X', points: [{ day: '2026-12-01', score: null }] }] })
    expect(none.anyScore).toBe(false)
  })

  it('ilk 8 takımın {renk, desen} çiftleri birbirinden farklı; aynı tonlu takımlar desenle ayrılır', () => {
    const teams = Array.from({ length: 8 }, (_, i) => ({ team_id: i + 1, team_name: `T${i}`, points: [{ day: '2026-12-01', score: 50 }] }))
    const l = teamScoreLines({ teams })
    const pairs = l.lines.map((x) => `${x.color}|${x.dash}`)
    expect(new Set(pairs).size).toBe(8)
    expect(TEAM_LINE_DASHES).toHaveLength(8)
    for (let i = 0; i < 8; i++) {
      for (let j = i + 1; j < 8; j++) {
        if (l.lines[i].color === l.lines[j].color) expect(l.lines[i].dash).not.toBe(l.lines[j].dash)
      }
    }
    // aynı ton ailesi (karışım dahil): 1. (chart-1) ile 3. (chart-1 karışımı) takımın deseni farklı
    expect(l.lines[0].color).toContain('chart-1')
    expect(l.lines[2].color).toContain('chart-1')
    expect(l.lines[0].dash).not.toBe(l.lines[2].dash)
    expect(l.lines.every((x) => !/chart-[234]/.test(x.color))).toBe(true)
  })
})
