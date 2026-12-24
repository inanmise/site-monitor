import { describe, it, expect } from 'vitest'
import {
  DASH_RANGES, DEFAULT_REFRESH_SEC, PHONE_IDS_MAX, RANGE_TYPES, REFRESH_SECS, TH_AGE_MAX, TH_COUNT_MAX, TITLE_MAX,
  customThresholds, dashSettings, docPersonalized, normalizePhoneIds, normalizeThresholds, normalizeTitle, parseThresholdInput,
  phoneHidden, phoneOrder, pollMsOf, rangeFollowers, sameThresholds, settingsFields, settingsLost, thresholdDefaults,
  thresholdKind, titleLength, titleProblem, validateThresholdInputs, widgetA11yName, widgetLabel,
} from '../components/mydash/dashSettingsModel.js'
import { STAT_DEFS } from '../components/mydash/statDefs.js'
import { MAX_WIDGETS, setWidgetSettings, toDoc, normalizeLayout, sameLayout } from '../components/mydash/myDashModel.js'
import { readJavaMain } from './helpers/javaTable.js'

const JAVA = readJavaMain('service/UserPreferencesService.java')
const t = (k, ...a) => (a.length ? `${k}(${a.join('|')})` : k)

describe('sunucuyla aynı sabitler (UserPreferencesService)', () => {
  it('başlık, aralık, yenileme ve eşik sınırları Java ile aynı', () => {
    expect(JAVA).toMatch(new RegExp(`MAX_WIDGET_TITLE = ${TITLE_MAX};`))
    const ranges = JAVA.match(/DASHBOARD_RANGES = Set\.of\(([^)]*)\)/)[1].match(/"([^"]+)"/g).map((s) => s.slice(1, -1))
    expect([...ranges].sort()).toEqual([...DASH_RANGES].sort())
    const refresh = JAVA.match(/REFRESH_SECONDS = List\.of\(([^)]*)\)/)[1].split(',').map((s) => Number(s.trim()))
    expect(refresh).toEqual([...REFRESH_SECS])
    expect(REFRESH_SECS).toContain(DEFAULT_REFRESH_SEC)
    expect(JAVA).toMatch(/MAX_COUNT_THRESHOLD = 100_000;/)
    expect(TH_COUNT_MAX).toBe(100_000)
    expect(JAVA).toMatch(/MAX_AGE_THRESHOLD_MIN = 10_080;/)
    expect(TH_AGE_MAX).toBe(10_080)
    expect(PHONE_IDS_MAX).toBe(MAX_WIDGETS * 2)
    expect(JAVA).toMatch(/list\.size\(\) > MAX_WIDGETS \* 2/)
  })

  it('eşik alan renkli paneller ve çeşitleri Java THRESHOLD_KINDS ile birebir aynı', () => {
    const block = JAVA.slice(JAVA.indexOf('THRESHOLD_KINDS = Map.ofEntries('))
    const body = block.slice(0, block.indexOf(');'))
    const java = Object.fromEntries([...body.matchAll(/Map\.entry\("([a-z_]+)", "([a-z]+)"\)/g)].map((m) => [m[1], m[2]]))
    const js = Object.fromEntries(STAT_DEFS.filter((d) => d.th).map((d) => [d.type, d.th]))
    expect(js).toEqual(java)
    // Her eşikli tanımın varsayılanı kendi kuralına uyar (varsayılan = bugünkü renk kuralı)
    for (const d of STAT_DEFS.filter((x) => x.th)) expect(normalizeThresholds(d.type, d.thDefault), d.type).toEqual(d.thDefault)
  })
})

describe('kutu adı', () => {
  it('boş varsayılana döner; 60 kod noktası sınırı; yasak karakter', () => {
    expect(titleProblem('')).toBeNull()
    expect(titleProblem('   ')).toBeNull()
    expect(normalizeTitle('   ')).toBeNull()
    expect(normalizeTitle('  Kritik alarmlar  ')).toBe('Kritik alarmlar')
    expect(titleProblem('a'.repeat(60))).toBeNull()
    expect(titleProblem('a'.repeat(61))).toBe('tooLong')
    // Emoji tek kod noktası sayılır (UTF-16 iki birim)
    expect(titleLength('😀'.repeat(60))).toBe(60)
    expect(titleProblem('😀'.repeat(60))).toBeNull()
    expect(titleProblem('a'.repeat(241))).toBe('tooLong')
    for (const bad of ['a\nb', 'a\tb', 'a b', 'a‮b', 'a﻿b', 'a\u0085b', 'a⁦b']) {
      expect(titleProblem(bad), JSON.stringify(bad)).toBe('invalid')
      expect(normalizeTitle(bad)).toBeNull()
    }
    expect(normalizeTitle(42)).toBeNull()
  })

  it('gösterilen ad ve erişilebilir ad', () => {
    expect(widgetLabel({ type: 'storms' }, t)).toBe('mydash.w.storms')
    expect(widgetLabel({ type: 'storms', title: ' Fırtına ' }, t)).toBe('Fırtına')
    expect(widgetLabel({ type: 'storms', title: 'a\nb' }, t)).toBe('mydash.w.storms')
    expect(widgetA11yName({ type: 'storms' }, t)).toBe('mydash.w.storms')
    expect(widgetA11yName({ type: 'storms', title: 'Fırtına' }, t)).toBe('mydash.titleWithKind(Fırtına|mydash.w.storms)')
  })
})

describe('renkli panel eşikleri', () => {
  it('çeşit ve varsayılan', () => {
    expect(thresholdKind('stat_alarms_critical')).toBe('count')
    expect(thresholdKind('stat_success_rate')).toBe('rate')
    expect(thresholdKind('stat_alarm_oldest')).toBe('age')
    expect(thresholdKind('alerts_open')).toBeNull()
    expect(thresholdKind('stat_pqc_critical')).toBeNull()
    expect(thresholdDefaults('stat_success_rate')).toEqual({ warn: 99, crit: 95 })
    expect(thresholdDefaults('alerts_open')).toBeNull()
  })

  it('sayaç: tam sayı 1..100000, en az biri, warn ≤ crit; bilinmeyen anahtar düşer', () => {
    expect(normalizeThresholds('stat_alarms_critical', { warn: 2, crit: 5, extra: 9 })).toEqual({ warn: 2, crit: 5 })
    expect(normalizeThresholds('stat_alarms_critical', { warn: 2 })).toEqual({ warn: 2 })
    expect(normalizeThresholds('stat_alarms_critical', { crit: 3 })).toEqual({ crit: 3 })
    expect(normalizeThresholds('stat_alarms_critical', {})).toBeNull()
    expect(normalizeThresholds('stat_alarms_critical', { warn: 6, crit: 5 })).toBeNull()
    expect(normalizeThresholds('stat_alarms_critical', { warn: 0 })).toBeNull()
    expect(normalizeThresholds('stat_alarms_critical', { warn: 1.5 })).toBeNull()
    expect(normalizeThresholds('stat_alarms_critical', { warn: '3' })).toBeNull()
    expect(normalizeThresholds('stat_alarms_critical', { crit: 100_001 })).toBeNull()
    expect(normalizeThresholds('stat_alarms_critical', [1, 2])).toBeNull()
    expect(normalizeThresholds('alerts_open', { crit: 1 })).toBeNull()
  })

  it('oran: ikisi birlikte, 0..100, ≤ 2 ondalık, crit ≤ warn; yaş: yalnız crit 1..10080', () => {
    expect(normalizeThresholds('stat_success_rate', { warn: 99.5, crit: 97.25 })).toEqual({ warn: 99.5, crit: 97.25 })
    expect(normalizeThresholds('stat_success_rate', { warn: 99 })).toBeNull()
    expect(normalizeThresholds('stat_success_rate', { warn: 90, crit: 95 })).toBeNull()
    expect(normalizeThresholds('stat_success_rate', { warn: 99.123, crit: 95 })).toBeNull()
    expect(normalizeThresholds('stat_success_rate', { warn: 101, crit: 95 })).toBeNull()
    expect(normalizeThresholds('stat_alarm_oldest', { crit: 60, warn: 10 })).toEqual({ crit: 60 })
    expect(normalizeThresholds('stat_alarm_oldest', { crit: 10_081 })).toBeNull()
  })

  it('varsayılanla aynı eşik "özel" sayılmaz', () => {
    expect(customThresholds('stat_alarms_critical', { crit: 1 })).toBeNull()
    expect(customThresholds('stat_alarms_critical', { crit: 2 })).toEqual({ crit: 2 })
    expect(customThresholds('stat_success_rate', { warn: 99, crit: 95 })).toBeNull()
    expect(sameThresholds({ warn: 1 }, { warn: 1, crit: undefined })).toBe(true)
    expect(sameThresholds(null, null)).toBe(true)
  })

  it('pencere girdisi: metin → sayı, alan hatası anahtarı', () => {
    expect(parseThresholdInput('')).toBeNull()
    expect(parseThresholdInput(' 12 ')).toBe(12)
    expect(parseThresholdInput('97,5')).toBe(97.5)
    expect(Number.isNaN(parseThresholdInput('1e3'))).toBe(true)
    expect(Number.isNaN(parseThresholdInput('-1'))).toBe(true)

    let r = validateThresholdInputs('stat_alarms_critical', { warn: '3', crit: '10' })
    expect(r.errors).toEqual({})
    expect(r.thresholds).toEqual({ warn: 3, crit: 10 })
    r = validateThresholdInputs('stat_alarms_critical', { warn: '', crit: '' })
    expect(r).toEqual({ thresholds: null, errors: {} })
    r = validateThresholdInputs('stat_alarms_critical', { warn: '', crit: '1' })
    expect(r.thresholds).toBeNull() // varsayılanla aynı
    r = validateThresholdInputs('stat_alarms_critical', { warn: 'x', crit: '0' })
    expect(r.errors.warn[0]).toBe('mydash.wset.err.whole')
    expect(r.errors.crit).toEqual(['mydash.wset.err.whole', 1, TH_COUNT_MAX])
    r = validateThresholdInputs('stat_alarms_critical', { warn: '9', crit: '5' })
    expect(r.errors).toEqual({ warn: ['mydash.wset.err.order'] })

    r = validateThresholdInputs('stat_success_rate', { warn: '99', crit: '' })
    expect(r.errors).toEqual({ crit: ['mydash.wset.err.rateBoth'] })
    r = validateThresholdInputs('stat_success_rate', { warn: '90', crit: '95' })
    expect(r.errors).toEqual({ crit: ['mydash.wset.err.rateOrder'] })
    r = validateThresholdInputs('stat_success_rate', { warn: '100.5', crit: '95' })
    expect(r.errors).toEqual({ warn: ['mydash.wset.err.rate'] })
    r = validateThresholdInputs('stat_success_rate', { warn: '99,9', crit: '98' })
    expect(r.thresholds).toEqual({ warn: 99.9, crit: 98 })

    r = validateThresholdInputs('stat_alarm_oldest', { crit: '20000' })
    expect(r.errors).toEqual({ crit: ['mydash.wset.err.whole', 1, TH_AGE_MAX] })
    expect(validateThresholdInputs('stat_alarm_oldest', { crit: '45' }).thresholds).toEqual({ crit: 45 })
    expect(validateThresholdInputs('alerts_open', { crit: '3' })).toEqual({ thresholds: null, errors: {} })
  })
})

describe('pano ayarları', () => {
  const doc = { v: 1, widgets: [{ id: 'a', type: 'storms', size: 'md' }, { id: 'b', type: 'oncall', size: 'md' }] }

  it('belge yoksa bugünkü davranış: kutuya göre dönem, 60 sn, telefon = masaüstü', () => {
    expect(dashSettings(null)).toEqual({ range: null, refreshSec: 60, phoneWidgets: null })
    expect(dashSettings(doc)).toEqual({ range: null, refreshSec: 60, phoneWidgets: null })
    expect(dashSettings({ ...doc, range: '30d', refreshSec: 45, phoneWidgets: 'x' })).toEqual({ range: null, refreshSec: 60, phoneWidgets: null })
  })

  it('geçerli alanlar okunur; telefon listesi pano kimliklerine süzülür', () => {
    expect(dashSettings({ ...doc, range: '7d', refreshSec: 300, phoneWidgets: ['b', 'zz', 'b'] }))
      .toEqual({ range: '7d', refreshSec: 300, phoneWidgets: ['b'] })
    expect(dashSettings({ ...doc, phoneWidgets: [] }).phoneWidgets).toEqual([])
    expect(normalizePhoneIds(['A b'])).toBeNull()
    expect(normalizePhoneIds(Array.from({ length: PHONE_IDS_MAX + 1 }, (_, i) => 'w' + i))).toBeNull()
  })

  it('varsayılanlar belgeye yazılmaz; kaldırılan kutu telefondan da düşer', () => {
    expect(settingsFields({ range: null, refreshSec: 60, phoneWidgets: null }, ['a'])).toEqual({})
    expect(settingsFields({ range: '24h', refreshSec: 30, phoneWidgets: ['b', 'a', 'gone', 'a'] }, ['a', 'b']))
      .toEqual({ range: '24h', refreshSec: 30, phoneWidgets: ['b', 'a'] })
    expect(pollMsOf(120)).toBe(120_000)
    expect(pollMsOf(7)).toBe(60_000)
  })

  it('toDoc: ayarsız çağrı BİREBİR aynı; ayarlarla yalnız dolu alanlar', () => {
    const list = normalizeLayout(doc)
    expect(toDoc(list)).toEqual({ v: 1, widgets: doc.widgets })
    expect(toDoc(list, dashSettings(null))).toEqual({ v: 1, widgets: doc.widgets })
    const out = toDoc(list.filter((w) => w.id !== 'b'), { range: '7d', refreshSec: 120, phoneWidgets: ['b', 'a'] })
    expect(out).toEqual({ v: 1, widgets: [doc.widgets[0]], range: '7d', refreshSec: 120, phoneWidgets: ['a'] })
  })

  it('kutu ayarları: yalnız verilen alan değişir; ad + eşik belgeye ve geri', () => {
    const base = normalizeLayout({ v: 1, widgets: [{ id: 'k', type: 'stat_alarms_critical', size: 'sm', style: 'stat' }] })
    let next = setWidgetSettings(base, 'k', { title: '  Kritik  ' })
    expect(next[0]).toEqual({ id: 'k', type: 'stat_alarms_critical', size: 'sm', style: 'stat', title: 'Kritik' })
    next = setWidgetSettings(next, 'k', { thresholds: { warn: 2, crit: 5 } })
    expect(next[0].title).toBe('Kritik')
    expect(next[0].thresholds).toEqual({ warn: 2, crit: 5 })
    expect(sameLayout(base, next)).toBe(false)
    const round = normalizeLayout(toDoc(next))
    expect(round).toEqual(next)
    next = setWidgetSettings(next, 'k', { title: '', thresholds: null })
    expect(next[0]).toEqual(base[0])
    expect(sameLayout(base, next)).toBe(true)
    // Kural dışı değer saklanmaz
    expect(setWidgetSettings(base, 'k', { title: 'a\nb', thresholds: { warn: 9, crit: 1 } })[0]).toEqual(base[0])
  })

  it('telefon sırası ve gizlenenler', () => {
    const list = normalizeLayout(doc)
    expect(phoneOrder(list, null)).toBe(list)
    expect(phoneOrder(list, ['b', 'a']).map((w) => w.id)).toEqual(['b', 'a'])
    expect(phoneOrder(list, ['b', 'gone']).map((w) => w.id)).toEqual(['b'])
    expect(phoneHidden(list, ['b']).map((w) => w.id)).toEqual(['a'])
    expect(phoneHidden(list, null)).toEqual([])
  })

  it('dönemi izleyen kutular yalnız aralık alan mevcut uçlar', () => {
    expect(RANGE_TYPES).toEqual(['alert_trend'])
    expect(rangeFollowers([{ type: 'storms' }, { type: 'alert_trend' }, { type: 'alert_trend' }])).toEqual(['alert_trend'])
    expect(rangeFollowers([{ type: 'storms' }])).toEqual([])
  })
})

describe('eski sunucu kişiselleştirme alanlarını düşürürse (scopeLost kalıbı)', () => {
  const sent = {
    v: 1,
    widgets: [{ id: 'k', type: 'stat_alarms_critical', size: 'sm', title: 'Kritik', thresholds: { crit: 3 } }],
    range: '7d', refreshSec: 30, phoneWidgets: ['k'],
  }

  it('düşen her alan bir kez adlandırılır', () => {
    const saved = { v: 1, widgets: [{ id: 'k', type: 'stat_alarms_critical', size: 'sm' }] }
    expect(settingsLost(sent, saved)).toEqual(['title', 'thresholds', 'range', 'refresh', 'phone'])
    expect(settingsLost(sent, sent)).toEqual([])
    expect(settingsLost(sent, null)).toEqual([])
    expect(settingsLost(null, saved)).toEqual([])
  })

  it('kişiselleştirme taşımayan belge denetlenmez', () => {
    expect(docPersonalized({ v: 1, widgets: [{ id: 'a', type: 'storms', size: 'md' }] })).toBe(false)
    expect(docPersonalized(sent)).toBe(true)
    expect(docPersonalized({ v: 1, widgets: [], phoneWidgets: [] })).toBe(true)
    expect(docPersonalized({ v: 1, widgets: [], refreshSec: 30 })).toBe(true)
    expect(docPersonalized(null)).toBe(false)
  })
})
