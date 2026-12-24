import { describe, it, expect } from 'vitest'
import {
  dashSettings, greenCountRange, refreshSecOf, settingsLost, thresholdDefaults, thresholdRuleParts,
} from '../components/mydash/dashSettingsModel.js'
import { countToneBy } from '../components/mydash/statModel.js'
import { STALE_MAX_EXTRA_MS, staleAfterMs } from '../components/mydash/WidgetCard.jsx'

/**
 * Kişisel Panom kişiselleştirme — bağımsız inceleme düzeltmeleri (P-C, 2026-12-24): yenileme yalnız JSON sayısı (sunucuyla
 * birebir), canlı kural önizlemesi, "sıfırdan büyük değer yeşil" uyarısı ve bayatlık eşiğinin üst sınırı.
 */
describe('refreshSec yalnız sayı (sunucuyla birebir)', () => {
  it('izinli sayı kabul, metin / bilinmeyen değer düşer', () => {
    expect(refreshSecOf(120)).toBe(120)
    expect(refreshSecOf('120')).toBeNull()
    expect(refreshSecOf(45)).toBeNull()
    expect(refreshSecOf(null)).toBeNull()
    expect(dashSettings({ widgets: [], refreshSec: '120' }).refreshSec).toBe(60)
    expect(dashSettings({ widgets: [], refreshSec: 300 }).refreshSec).toBe(300)
  })
  it('metin yenileme gönderilmiş sayılmaz → "kayboldu" denmez; sayı gönderilip düşerse denir', () => {
    expect(settingsLost({ widgets: [], refreshSec: '120' }, { widgets: [] })).toEqual([])
    expect(settingsLost({ widgets: [], refreshSec: 120 }, { widgets: [], refreshSec: '120' })).toEqual(['refresh'])
    expect(settingsLost({ widgets: [], refreshSec: 120 }, { widgets: [], refreshSec: 120 })).toEqual([])
  })
})

describe('canlı kural önizlemesi (thresholdRuleParts)', () => {
  it('adet: turuncu + kırmızı', () => {
    expect(thresholdRuleParts('stat_alarms_critical', { warn: 3, crit: 5 })).toEqual([
      ['mydash.wset.rule.green', '0–2'], ['mydash.wset.rule.amber', '3–4'], ['mydash.wset.rule.red', '≥ 5'],
    ])
  })
  it('adet: yalnız turuncu, yalnız kırmızı, eşit sınırlar ve varsayılan', () => {
    expect(thresholdRuleParts('stat_alarms_critical', { warn: 3 })).toEqual([
      ['mydash.wset.rule.green', '0–2'], ['mydash.wset.rule.amber', '≥ 3'],
    ])
    expect(thresholdRuleParts('stat_alarms_critical', { crit: 2 })).toEqual([
      ['mydash.wset.rule.green', '0–1'], ['mydash.wset.rule.red', '≥ 2'],
    ])
    expect(thresholdRuleParts('stat_alarms_critical', { warn: 4, crit: 4 })).toEqual([
      ['mydash.wset.rule.green', '0–3'], ['mydash.wset.rule.red', '≥ 4'],
    ])
    // Varsayılan {crit: 1}: 0 yeşil, ≥ 1 kırmızı (bugünkü kural)
    expect(thresholdRuleParts('stat_alarms_critical', null)).toEqual([
      ['mydash.wset.rule.green', '0'], ['mydash.wset.rule.red', '≥ 1'],
    ])
    expect(thresholdRuleParts('stat_alarms_unacked', null)).toEqual([
      ['mydash.wset.rule.green', '0'], ['mydash.wset.rule.amber', '≥ 1'],
    ])
  })
  it('yüzde ve yaş', () => {
    expect(thresholdRuleParts('stat_success_rate', { warn: 99.5, crit: 97 })).toEqual([
      ['mydash.wset.rule.rateGreen', 99.5], ['mydash.wset.rule.rateAmber', 97], ['mydash.wset.rule.rateRed', 97],
    ])
    expect(thresholdRuleParts('stat_success_rate', { warn: 98, crit: 98 })).toEqual([
      ['mydash.wset.rule.rateGreen', 98], ['mydash.wset.rule.rateRed', 98],
    ])
    expect(thresholdRuleParts('stat_alarm_oldest', { crit: 45 })).toEqual([
      ['mydash.wset.rule.ageNone'], ['mydash.wset.rule.ageAmber', 45], ['mydash.wset.rule.ageRed', 45],
    ])
  })
  it('eşiksiz tür → boş', () => {
    expect(thresholdRuleParts('activity', { warn: 3 })).toEqual([])
  })
})

describe('"sıfırdan büyük değer yeşil" uyarısı (greenCountRange)', () => {
  it('varsayılanda uyarı yok, 1 sınırında yok, üstünde aralık', () => {
    expect(greenCountRange('stat_alarms_critical', null)).toBeNull()
    expect(greenCountRange('stat_alarms_critical', { warn: 1, crit: 5 })).toBeNull()
    expect(greenCountRange('stat_alarms_critical', { crit: 2 })).toBe('1')
    expect(greenCountRange('stat_alarms_critical', { warn: 3, crit: 5 })).toBe('1–2')
    expect(greenCountRange('stat_success_rate', { warn: 99, crit: 95 })).toBeNull()
    expect(greenCountRange('stat_alarm_oldest', { crit: 60 })).toBeNull()
  })
  it('uyarı ve önizleme sayaç tonuyla tutarlı (0..10)', () => {
    const cases = [null, { warn: 3 }, { crit: 4 }, { warn: 2, crit: 6 }, { warn: 5, crit: 5 }, { warn: 1 }]
    for (const th of cases) {
      const eff = th || thresholdDefaults('stat_alarms_critical')
      const greens = []
      for (let n = 1; n <= 10; n += 1) if (countToneBy(n, eff) === 'success') greens.push(n)
      const range = greenCountRange('stat_alarms_critical', th)
      if (!greens.length) expect(range).toBeNull()
      else expect(range).toBe(greens.length === 1 ? String(greens[0]) : `${greens[0]}–${greens[greens.length - 1]}`)
    }
  })
})

describe('bayatlık eşiği üst sınırlı (WidgetCard.staleAfterMs)', () => {
  it('min(2·poll − 15 sn, poll + 120 sn)', () => {
    expect(STALE_MAX_EXTRA_MS).toBe(120_000)
    expect(staleAfterMs(60_000)).toBe(105_000)
    expect(staleAfterMs(30_000)).toBe(45_000)
    expect(staleAfterMs(120_000)).toBe(225_000)
    expect(staleAfterMs(300_000)).toBe(420_000)
    expect(staleAfterMs(undefined)).toBe(105_000)
  })
})
