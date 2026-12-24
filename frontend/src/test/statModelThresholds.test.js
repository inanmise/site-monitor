import { describe, it, expect } from 'vitest'
import { STAT_DEFS, countToneBy, statReading, thresholdNote } from '../components/mydash/statModel.js'

/**
 * Kutu başına renk eşikleri (P-C, 2026-12-24): özel eşik yoksa ya da varsayılanla aynıysa okuma BİREBİR bugünkü; özel eşik
 * rengi değiştirir ve panelde "Özel eşik" notu taşır; bilinmeyen / boyanamayan değer yine gri.
 */
const tabs = (lv, extra = {}) => ({ http: { count: 1, unacked: 0, levels: { critical: 0, high: 0, warning: 0, other: 0, ...lv }, items: [], ...extra } })
const ov = (t) => ({ totals: { active: 50, ...t }, types: [], monitors: [] })
const now = Date.parse('2026-10-13T10:00:00Z')

describe('varsayılan eşikler bugünkü renk kuralıyla aynı', () => {
  it('countToneBy', () => {
    expect(countToneBy(0, { crit: 1 })).toBe('success')
    expect(countToneBy(1, { crit: 1 })).toBe('danger')
    expect(countToneBy(4, { warn: 1 })).toBe('warning')
    expect(countToneBy(4, { warn: 2, crit: 5 })).toBe('warning')
    expect(countToneBy(5, { warn: 2, crit: 5 })).toBe('danger')
    expect(countToneBy(1, { warn: 2, crit: 5 })).toBe('success')
  })

  it('özel eşik yok / varsayılanla aynı / kural dışı → okuma birebir aynı', () => {
    const cases = [
      ['stat_alarms_critical', { total: 3, tabs: tabs({ critical: 2, high: 1 }) }],
      ['stat_alarms_unacked', { total: 5, tabs: tabs({ warning: 5 }, { unacked: 3 }) }],
      ['stat_alarm_oldest', { total: 1, oldest_severe_at: '2026-10-13T09:50:00Z', tabs: tabs({ critical: 1 }) }],
      ['stat_monitors_down', ov({ down: 2 })],
      ['stat_monitors_stale', ov({ stale: 0, unknown: 3 })],
      ['stat_success_rate', ov({ success_rate_window: 97 })],
      ['stat_noc_overdue', null],
    ]
    for (const [type, data] of cases) {
      const base = statReading(type, data, now)
      const def = STAT_DEFS.find((d) => d.type === type).thDefault
      expect(statReading(type, data, now, null), type).toEqual(base)
      expect(statReading(type, data, now, def), type).toEqual(base)
      expect(statReading(type, data, now, { warn: 'x', crit: -1 }), type).toEqual(base)
      expect(base.thNote, type).toBeUndefined()
    }
  })
})

describe('özel eşik', () => {
  it('sayaç: kırmızı eşiği yükseltilince 2 kritik alarm turuncu, 5 kırmızı; not panelde', () => {
    const th = { warn: 1, crit: 5 }
    expect(statReading('stat_alarms_critical', { total: 3, tabs: tabs({ critical: 2 }) }, now, th))
      .toMatchObject({ value: 2, tone: 'warning', thNote: ['mydash.th.noteCount', 1, 5] })
    expect(statReading('stat_alarms_critical', { total: 5, tabs: tabs({ critical: 5 }) }, now, th))
      .toMatchObject({ value: 5, tone: 'danger' })
    expect(statReading('stat_alarms_critical', { total: 0, tabs: {} }, now, { crit: 3 }))
      .toMatchObject({ value: 0, tone: 'success', thNote: ['mydash.th.noteCrit', 3] })
    expect(statReading('stat_alarms_unacked', { total: 5, tabs: tabs({ warning: 5 }, { unacked: 3 }) }, now, { warn: 4 }))
      .toMatchObject({ value: 3, tone: 'success', thNote: ['mydash.th.noteWarn', 4] })
  })

  it('bilinmeyen / yetkisiz / ölçülmemiş değer özel eşikle de gri kalır, not eklenmez', () => {
    const th = { crit: 5 }
    expect(statReading('stat_alarms_critical', null, now, th)).toMatchObject({ value: null, tone: 'muted' })
    expect(statReading('stat_alarms_critical', null, now, th).thNote).toBeUndefined()
    expect(statReading('stat_alarms_critical', { visible: false, total: 0, tabs: {} }, now, th)).toMatchObject({ tone: 'muted', reason: 'noaccess' })
    // Ölçülmemiş izleme varken sayı eşiğin altında kalsa da yeşil verilmez
    expect(statReading('stat_monitors_down', ov({ down: 1, unknown: 3 }), now, th)).toMatchObject({ value: 1, tone: 'muted' })
    expect(statReading('stat_alarm_oldest', { total: 1, tabs: tabs({ critical: 1 }) }, now, { crit: 60 })).toMatchObject({ tone: 'muted' })
  })

  it('oran ve yaş', () => {
    expect(statReading('stat_success_rate', ov({ success_rate_window: 97 }), now, { warn: 96, crit: 90 }))
      .toMatchObject({ tone: 'success', sub: ['mydash.st.successThresholds', 96, 90] })
    expect(statReading('stat_success_rate', ov({ success_rate_window: 85 }), now, { warn: 96, crit: 90 })).toMatchObject({ tone: 'danger' })
    // Yüzde için alt satır eşikleri söyler — ayrı not yok
    expect(statReading('stat_success_rate', ov({ success_rate_window: 97 }), now, { warn: 96, crit: 90 }).thNote).toBeUndefined()
    const old = { total: 1, oldest_severe_at: '2026-10-13T09:00:00Z', tabs: tabs({ critical: 1 }) }
    expect(statReading('stat_alarm_oldest', old, now)).toMatchObject({ value: 60, tone: 'danger' })
    expect(statReading('stat_alarm_oldest', old, now, { crit: 120 })).toMatchObject({ value: 60, tone: 'warning', thNote: ['mydash.th.noteAge', 120] })
  })

  it('thresholdNote: eşik almayan türde not yok', () => {
    expect(thresholdNote('alerts_open', { crit: 1 })).toBeNull()
    expect(thresholdNote('stat_alarms_critical', null)).toBeNull()
    expect(thresholdNote('stat_success_rate', { warn: 99, crit: 95 })).toBeNull()
  })
})
