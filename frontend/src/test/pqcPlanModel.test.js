import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  PQC_DEADLINE_DAY, SIM_MAX_DOMAINS, SIM_TARGETS, TEAM_TARGET_DEFAULT, TEAM_TARGET_MAX, TEAM_TARGET_MIN,
  PLAN_OVERRIDE_TTL_MS, dayOf, planAfterDeadline, planFromExtra, planOf, plansKnown, reconcilePlanOverrides,
  scorePoints, scoreTone, simulateParams, simulateRows, teamTargetOf, withPlanOverride,
} from '../components/pqc/pqcPlanModel.js'

/**
 * Kuantum geçişi paket F2 — saf model. Sabitler Java kaynağıyla AYNI (test kaynağı okur): kural günü, simülasyon
 * hedefleri, seçili kayıt tavanı, takım hedefi aralığı.
 */
const JAVA = resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/crypto')
const java = (f) => readFileSync(resolve(JAVA, f), 'utf8')

describe('pqcPlanModel — Java ile aynı sabitler', () => {
  it('kural günü = PqcOverviewService.DEADLINE', () => {
    const m = /DEADLINE = LocalDate\.of\((\d{4}), (\d+), (\d+)\)/.exec(java('PqcOverviewService.java'))
    expect(m).not.toBeNull()
    const day = `${m[1]}-${String(m[2]).padStart(2, '0')}-${String(m[3]).padStart(2, '0')}`
    expect(PQC_DEADLINE_DAY).toBe(day)
  })
  it('simülasyon hedefleri ve tavanı = PqcSimulation', () => {
    const src = java('PqcSimulation.java')
    const chain = /TARGET_CHAIN = "([a-z_]+)"/.exec(src)[1]
    const chainPq = /TARGET_CHAIN_PQ = "([a-z_]+)"/.exec(src)[1]
    expect(SIM_TARGETS).toEqual([chain, chainPq])
    expect(SIM_MAX_DOMAINS).toBe(Number(/MAX_DOMAINS = (\d+)/.exec(src)[1]))
  })
  it('takım hedefi varsayılanı / aralığı = PqcTeamScore', () => {
    const src = java('PqcTeamScore.java')
    expect(TEAM_TARGET_DEFAULT).toBe(Number(/DEFAULT_TARGET = (\d+)/.exec(src)[1]))
    expect(TEAM_TARGET_MIN).toBe(Number(/MIN_TARGET = (\d+)/.exec(src)[1]))
    expect(TEAM_TARGET_MAX).toBe(Number(/MAX_TARGET = (\d+)/.exec(src)[1]))
  })
})

describe('plan', () => {
  it('dayOf: gerçek gün ya da null', () => {
    expect(dayOf('2027-01-20')).toBe('2027-01-20')
    expect(dayOf('2027-04-01T00:00:00')).toBe('2027-04-01')
    expect(dayOf('2027-02-30')).toBeNull()
    expect(dayOf('bozuk')).toBeNull()
    expect(dayOf(null)).toBeNull()
  })
  it('planAfterDeadline: Java kuralının doğruluk tablosu', () => {
    const rows = [
      ['CRITICAL', '2027-03-14', false], ['CRITICAL', '2027-03-15', true], ['CRITICAL', '2027-04-01T00:00:00', true],
      ['RISK', '2027-05-01', false], ['CRITICAL', 'bozuk-tarih', false], ['CRITICAL', null, false], ['PARTIAL', '2028-01-01', false],
    ]
    for (const [level, at, want] of rows) expect(planAfterDeadline(level, at), `${level} ${at}`).toBe(want)
  })
  it('planOf: plan okunamadıysa ASLA "plan yok" değil', () => {
    expect(planOf({ renewal_planned_at: '2027-01-02' }, false)).toEqual({ state: 'unknown', at: null, note: null })
    expect(planOf({}, true)).toEqual({ state: 'none', at: null, note: null })
    expect(planOf({ renewal_planned_at: '2027-01-02', renewal_planned_note: ' ' }, true)).toEqual({ state: 'set', at: '2027-01-02', note: null })
    expect(planOf({ renewal_planned_at: '2027-01-02', renewal_planned_note: 'not' }, true).note).toBe('not')
  })
  it('plansKnown: yalnız sunucu "ok" derse', () => {
    expect(plansKnown({ renewal_plans: 'ok' })).toBe(true)
    expect(plansKnown({ renewal_plans: 'unavailable' })).toBe(false)
    expect(plansKnown({})).toBe(false)
  })
  it('planFromExtra: ek veri yok → bilinmiyor; renewal null → plan yok', () => {
    expect(planFromExtra(undefined).state).toBe('unknown')
    expect(planFromExtra({ renewal: null }).state).toBe('none')
    expect(planFromExtra({ renewal: { planned_at: '2027-02-01', note: 'n' } })).toEqual({ state: 'set', at: '2027-02-01', note: 'n' })
  })
  it('geçersiz kılma: sunucu aynı değeri dönünce ya da ömür dolunca düşer; satıra uygulanınca bayrak yeniden hesaplanır', () => {
    const now = 1_000_000
    const o = { 'a.com': { at: '2027-01-10', note: 'x', ts: now }, 'b.com': { at: null, note: null, ts: now } }
    const same = reconcilePlanOverrides(o, [{ domain: 'a.com', renewal_planned_at: null }, { domain: 'b.com', renewal_planned_at: '2027-01-01' }], now + 1)
    expect(same).toBe(o)   // hiçbiri düşmedi → aynı nesne
    const agreed = reconcilePlanOverrides(o, [{ domain: 'a.com', renewal_planned_at: '2027-01-10' }], now + 1)
    expect(Object.keys(agreed)).toEqual(['b.com'])
    expect(reconcilePlanOverrides(o, [], now + PLAN_OVERRIDE_TTL_MS + 1)).toEqual({})
    const row = withPlanOverride({ domain: 'a.com', level: 'CRITICAL', renewal_planned_at: '2027-01-01' }, { at: '2027-03-20', note: 'y' })
    expect(row).toMatchObject({ renewal_planned_at: '2027-03-20', renewal_planned_note: 'y', plan_after_deadline: true })
    expect(withPlanOverride({ level: 'CRITICAL' }, { at: null, note: 'z' })).toMatchObject({ renewal_planned_at: null, renewal_planned_note: null })
  })
})

describe('puan ve hedef', () => {
  it('scoreTone: bilinmeyen asla yeşil değil', () => {
    expect(scoreTone(null, 90, 0)).toBe('unknown')
    expect(scoreTone(89, 90, 0)).toBe('below')
    expect(scoreTone(90, 90, 0)).toBe('met')
    expect(scoreTone(95, 90, 2)).toBe('partial')
    expect(scoreTone(50, undefined, 0)).toBe('below')
  })
  it('teamTargetOf: 0–100 tam sayı ya da varsayılan', () => {
    expect(teamTargetOf({ team_target: 75 })).toBe(75)
    expect(teamTargetOf({ team_target: 0 })).toBe(0)
    expect(teamTargetOf({ team_target: 150 })).toBe(TEAM_TARGET_DEFAULT)
    expect(teamTargetOf({})).toBe(TEAM_TARGET_DEFAULT)
  })
  it('scorePoints: puansız gün null (asla 0)', () => {
    expect(scorePoints({ points: [{ day: '2026-12-01', score: null }, { day: '2026-12-02', score: 40 }, { x: 1 }] }))
      .toEqual([{ day: '2026-12-01', score: null }, { day: '2026-12-02', score: 40 }])
    expect(scorePoints(null)).toEqual([])
  })
})

describe('simülasyon parametreleri', () => {
  it('tam bir seçici; eksik seçim hata kodu', () => {
    expect(simulateParams({ kind: 'ca', ca: 'CN=X', target: 'chain_pq' })).toEqual({ target: 'chain_pq', ca: 'CN=X' })
    expect(simulateParams({ kind: 'ca', ca: '' })).toEqual({ error: 'pickCa' })
    expect(simulateParams({ kind: 'team', team: 'none', target: 'bad' })).toEqual({ target: 'chain', team: 'none' })
    expect(simulateParams({ kind: 'team', team: '' })).toEqual({ error: 'pickTeam' })
    expect(simulateParams({ kind: 'domains', domains: ['a.com', 'a.com', 'b.com'] })).toEqual({ target: 'chain', domains: 'a.com,b.com' })
    expect(simulateParams({ kind: 'domains', domains: [] })).toEqual({ error: 'pickDomains' })
    expect(simulateParams({ kind: 'domains', domains: Array.from({ length: 51 }, (_, i) => `d${i}.com`) })).toEqual({ error: 'tooMany' })
  })
  it('simulateRows: eksik seviye 0', () => {
    expect(simulateRows({ before: { CRITICAL: 2 }, after: { RISK: 1 } }, ['CRITICAL', 'RISK']))
      .toEqual([{ level: 'CRITICAL', before: 2, after: 0 }, { level: 'RISK', before: 0, after: 1 }])
  })
})
