// Yıl Özeti (2026-12-31) — saf model. Sınırlar Java sabitlerinden okunur; dinamik anahtarlar iki sözlükte de var mı denetlenir.
import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import * as M from '../components/yearreview/yearReviewModel.js'
import { yrData, yrYears, YR_TEAM_LONG } from '../../e2e/support/yearReviewMocks.js'

const JAVA = resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/yearreview/YearReviewTexts.java')
const javaInt = (src, name) => {
  const m = new RegExp(`public static final int ${name}\\s*=\\s*(\\d+)`).exec(src)
  if (!m) throw new Error(`${name} bulunamadı`)
  return Number(m[1])
}

// Basit çevirici: anahtar yoksa anahtarın kendisi; {0}… yer tutucuları doldurulur.
const makeT = (dict) => (key, ...args) => {
  const v = dict[key]
  if (v == null) return key
  return String(v).replace(/\{(\d+)\}/g, (_, i) => String(args[Number(i)] ?? ''))
}
const tTR = makeT(TR)
const tEN = makeT(EN)

const both = (key) => {
  expect(TR[key], `TR ${key}`).toBeTruthy()
  expect(EN[key], `EN ${key}`).toBeTruthy()
}

describe('yearReviewModel — sabitler sunucuyla aynı', () => {
  it('metin sınırları YearReviewTexts.java ile eşit', () => {
    const src = readFileSync(JAVA, 'utf8')
    expect(M.TEXT_LIMITS).toEqual({
      intro: javaInt(src, 'INTRO_MAX'),
      thanks: javaInt(src, 'THANKS_MAX'),
      invite: javaInt(src, 'INVITE_MAX'),
      highlights: javaInt(src, 'HIGHLIGHTS_MAX'),
      highlightTitle: javaInt(src, 'HIGHLIGHT_TITLE_MAX'),
      highlightBody: javaInt(src, 'HIGHLIGHT_BODY_MAX'),
    })
  })

  it('her bölümün gruplarda tam bir kez yer alması', () => {
    const flat = M.GROUPS.flatMap((g) => g.sections)
    expect([...flat].sort()).toEqual([...M.SECTION_KEYS].sort())
    expect(new Set(flat).size).toBe(flat.length)
  })
})

describe('yearReviewModel — dinamik i18n anahtarları', () => {
  it('bölüm, grup, açıklama, yıl durumu ve ana rakam anahtarları iki dilde var', () => {
    for (const k of M.SECTION_KEYS) { both(`yr.sec.${k}`); both(`yr.desc.${k}`) }
    for (const g of M.GROUPS) both(`yr.group.${g.key}`)
    for (const s of M.YEAR_STATES) both(`yr.yearState.${s}`)
    for (const k of M.KEY_FIGURES) both(`yr.key.${k.id}`)
    for (const f of M.TEXT_FIELDS) both(`yr.texts.field.${f}`)
    for (const l of ['tr', 'en']) both(`yr.texts.lang.${l}`)
  })

  it('her bölümün her rakamının etiketi iki dilde var', () => {
    const data = yrData()
    for (const key of M.SECTION_KEYS) {
      const figs = M.sectionFigures(key, data.sections[key])
      expect(figs.length, key).toBeGreaterThan(0)
      for (const f of figs) both(`yr.f.${key}.${f.id}`)
    }
  })

  it('sonuç, doğrulama, süre, alt satır ve kod anahtarları iki dilde var', () => {
    for (const r of ['sent', 'queued', 'skipped', 'failed', 'weird']) both(M.testMailOutcome(r).key)
    for (const k of ['yr.texts.tooLong', 'yr.texts.tooManyHighlights', 'yr.texts.titleRequired']) both(k)
    for (const k of ['yr.dur.min', 'yr.dur.hour', 'yr.dur.day']) both(k)
    for (const k of ['busiestDay', 'ofTotal', 'ofActions', 'sample', 'since', 'channels', 'teams']) both(`yr.sub.${k}`)
    for (const k of ['yr.method.unknown', 'yr.cat.other', 'yr.type.cert', 'yr.type.uptime', 'yr.period.live', 'yr.period.closed']) both(k)
    for (const v of Object.values(M.MONITOR_TYPE_KEYS)) both(v)
    for (const k of M.METHOD_KEYS) if (k !== 'UNKNOWN') both(`lm.stats.ch.${k}`)
    for (const k of M.LEVEL_KEYS) both(`alh.level.${k.toLowerCase()}`)
    for (const k of M.QUANTUM_KEYS) both(`pqc.short.${k}`)
  })

  it('kod etiketleri ham kod göstermez; bilinmeyen kategori "Diğer" olur', () => {
    expect(M.methodLabel(tTR, 'UNKNOWN')).toBe(TR['yr.method.unknown'])
    expect(M.methodLabel(tEN, 'LDAP')).toBe(EN['lm.stats.ch.LDAP'])
    expect(M.levelLabel(tTR, 'CRITICAL')).toBe(TR['alh.level.critical'])
    expect(M.quantumLabel(tEN, 'READY')).toBe(EN['pqc.short.READY'])
    expect(M.categoryLabel(tTR, 'BLOCKER')).toBe(TR['issue.catBlocker'])
    expect(M.categoryLabel(tTR, 'NEW_CODE')).toBe(TR['yr.cat.other'])
    expect(M.monitorTypeName(tEN, 'cert')).toBe(EN['yr.type.cert'])
    expect(M.monitorTypeName(tEN, 'zzz')).toBe(EN['yr.otherType'])
    expect(M.monitorTypeName(tTR, null)).toBe(M.UNKNOWN)
    expect(M.alertTypeName(tTR, null)).toBe(M.UNKNOWN)
    expect(M.tabName(tTR, 'dashboard')).toBe(TR['meta.tab.dashboard.title'])
    expect(M.tabName(tTR, 'no_such_tab')).toBe(TR['yr.otherPage'])
    both('yr.otherPage')
    both('yr.otherType')
  })
})

describe('yearReviewModel — sunucu yanıtı', () => {
  it('failureKind: 403 / 405 / eski pod 404 / geçersiz yıl / meşgul / diğer', () => {
    expect(M.failureKind({ status: 403 })).toBe('forbidden')
    expect(M.failureKind({ status: 405 })).toBe('unsupported')
    expect(M.failureKind({ status: 404, code: 'NOT_FOUND' })).toBe('unsupported')
    expect(M.failureKind({ status: 404 })).toBe('unsupported')
    expect(M.failureKind({ status: 404, code: 'YEAR_REVIEW_NOT_FOUND' })).toBe('notFound')
    expect(M.failureKind({ errorInfo: { status: 503, code: 'YEAR_REVIEW_BUSY' } })).toBe('busy')
    expect(M.failureKind({ status: 503, code: 'DB_UNAVAILABLE' })).toBe('failed')
    expect(M.failureKind({ status: 0 })).toBe('failed')
  })

  it('retryAfterSeconds: gövde, başlık, yok', () => {
    expect(M.retryAfterSeconds({ retry_after_seconds: 12.2 })).toBe(13)
    expect(M.retryAfterSeconds({ errorInfo: { retryAfter: '5' } })).toBe(5)
    expect(M.retryAfterSeconds({})).toBeNull()
    expect(M.retryAfterSeconds({ retry_after_seconds: -1 })).toBeNull()
  })

  it('sectionState: eksik / okunamayan / boş / tamam', () => {
    expect(M.sectionState(null)).toBe('missing')
    expect(M.sectionState({ state: 'unreadable' })).toBe('unreadable')
    expect(M.sectionState({ state: 'empty' })).toBe('empty')
    expect(M.sectionState({ state: 'ok' })).toBe('ok')
    expect(M.partialErrors({ errors: { methods: 'X' } })).toEqual(['methods'])
    expect(M.partialErrors({})).toEqual([])
  })

  it('okunamayan bölümün rakamı yok; ana rakam null (0 değil)', () => {
    const data = yrData({ sections: { usage: { state: 'unreadable' } } })
    expect(M.sectionFigures('usage', data.sections.usage)).toEqual([])
    const keys = M.keyFigures(data)
    expect(keys.find((k) => k.id === 'users').value).toBeNull()
    expect(keys.find((k) => k.id === 'monitors').value).toBe(1525)
    const missing = M.keyFigures(yrData({ sections: { product: null } }))
    expect(missing.find((k) => k.id === 'releases').value).toBeNull()
  })
})

describe('yearReviewModel — biçimlendirme', () => {
  it('yüzde dile göre, bilinmiyor "—"', () => {
    expect(M.fmtPct(99.87, 'tr', 2)).toBe('%99,87')
    expect(M.fmtPct(99.87, 'en', 2)).toBe('99.87%')
    expect(M.fmtPct(null, 'tr')).toBe(M.UNKNOWN)
    expect(M.fmtNumber('abc', 'tr')).toBe(M.UNKNOWN)
  })

  it('parseStamp: bölgesiz damga UTC sayılır', () => {
    expect(M.parseStamp('2026-12-31T09:10:00').toISOString()).toBe('2026-12-31T09:10:00.000Z')
    expect(M.parseStamp('2026-12-31T09:10:00Z').toISOString()).toBe('2026-12-31T09:10:00.000Z')
    expect(M.parseStamp('bozuk')).toBeNull()
    expect(M.fmtStamp('2026-12-31T09:10:00Z', 'tr')).toMatch(/12:10/)
    expect(M.fmtStamp(null, 'tr')).toBe(M.UNKNOWN)
  })

  it('fmtDuration: dakika / saat / gün', () => {
    expect(M.fmtDuration(tEN, 12, 'en')).toBe('12 min')
    expect(M.fmtDuration(tEN, 150, 'en')).toBe('2.5 h')
    expect(M.fmtDuration(tEN, 2880, 'en')).toBe('2.0 d')
    expect(M.fmtDuration(tEN, null, 'en')).toBe(M.UNKNOWN)
  })

  it('weekdayName: 1 = Pazartesi, geçersiz → "—"', () => {
    expect(M.weekdayName(1, 'en')).toBe('Monday')
    expect(M.weekdayName(7, 'tr')).toBe('Pazar')
    expect(M.weekdayName(9, 'tr')).toBe(M.UNKNOWN)
  })

  it('figureSub: bağlam satırları, değer yoksa boş', () => {
    const usage = M.sectionFigures('usage', yrData().sections.usage)
    const busiest = usage.find((f) => f.id === 'busiest_day')
    expect(M.figureSub(busiest, tEN, 'en')).toBe('Wednesday · 211 sessions')
    const alarms = M.sectionFigures('alarms', yrData().sections.alarms)
    expect(M.figureSub(alarms.find((f) => f.id === 'mtta'), tEN, 'en')).toBe('from 2,100 alarms · average 18 min')
    const noSample = M.sectionFigures('alarms', yrData({ sections: { alarms: { mtta_sample: null } } }).sections.alarms)
    expect(M.figureSub(noSample.find((f) => f.id === 'mtta'), tEN, 'en')).toBe('')
    const notif = M.sectionFigures('notifications', yrData().sections.notifications)
    expect(M.figureSub(notif.find((f) => f.id === 'storm_prevented'), tEN, 'en')).toMatch(/^since 30 /)
    expect(M.figureSub({ id: 'x' }, tEN, 'en')).toBe('')
  })

  it('formatFigure: bilinmeyen değer "—", metin ve gün', () => {
    expect(M.formatFigure({ kind: 'number', value: null }, tTR, 'tr')).toBe(M.UNKNOWN)
    expect(M.formatFigure({ kind: 'text', value: '20.282.0' }, tTR, 'tr')).toBe('20.282.0')
    expect(M.formatFigure({ kind: 'text', value: '  ' }, tTR, 'tr')).toBe(M.UNKNOWN)
    expect(M.formatFigure({ kind: 'pct2', value: 99.87 }, tTR, 'tr')).toBe('%99,87')
  })

  it('formatFigure: okuma sınırına takılan sayı "en az N" (B7)', () => {
    expect(M.formatFigure({ kind: 'number', value: 5000, atLeast: true }, tTR, 'tr')).toBe('en az 5.000')
    expect(M.formatFigure({ kind: 'number', value: 5000, atLeast: true }, tEN, 'en')).toBe('at least 5,000')
    expect(M.formatFigure({ kind: 'number', value: null, atLeast: true }, tEN, 'en')).toBe(M.UNKNOWN)
    const usage = M.sectionFigures('usage', { state: 'ok', new_users_total: 5000, new_users_truncated: true })
    expect(M.formatFigure(usage.find((f) => f.id === 'new_users'), tEN, 'en')).toBe('at least 5,000')
    const thanks = M.sectionFigures('thanks', { state: 'ok', feedback: 2000, feedback_people: 40, team_count: 3, feedback_truncated: true })
    expect(M.formatFigure(thanks.find((f) => f.id === 'feedback'), tTR, 'tr')).toBe('en az 2.000')
    expect(M.formatFigure(thanks.find((f) => f.id === 'team_count'), tTR, 'tr')).toBe('3')
  })

  it('yenilemeler saklama süresi dışındaysa "okunamadı — saklama süresi dışında" (B4), 0 değil', () => {
    const sec = { state: 'ok', renewals: { renewals: null, before_expiry: null, lapses: null }, errors: { renewals: 'retention' } }
    const figs = M.sectionFigures('certificates', sec)
    const ren = figs.find((f) => f.id === 'renewals')
    expect(M.formatFigure(ren, tTR, 'tr')).toBe(M.UNKNOWN)
    expect(M.figureSub(ren, tTR, 'tr')).toBe(TR['yr.sub.retention'])
    expect(M.figureSub(figs.find((f) => f.id === 'lapses'), tEN, 'en')).toBe(EN['yr.sub.retention'])
    both('yr.sub.retention')
  })

  it('sourceText: dondurma / yeniden hesap tarihi; ad yalnız withName ile (B3)', () => {
    const snap = { source: 'snapshot', frozen_at: '2027-01-01T06:05:00Z', frozen_by_name: 'Ornek Yonetici' }
    expect(M.sourceText(snap, tEN, 'en')).not.toContain('Ornek')
    expect(M.sourceText(snap, tEN, 'en', { withName: true })).toContain('Ornek Yonetici')
    const rec = { ...snap, recomputed: true }
    expect(M.sourceText(rec, tTR, 'tr')).toMatch(/^Yeniden hesaplandı: /)
    expect(M.sourceText(rec, tTR, 'tr')).not.toContain('Ornek')
    expect(M.sourceText(rec, tTR, 'tr', { withName: true })).toContain('Ornek Yonetici')
    expect(M.sourceText({ ...snap, frozen_by_name: '  ' }, tEN, 'en', { withName: true })).not.toContain('·')
    expect(M.sourceText({ computed_at: '2026-12-31T09:00:00Z' }, tEN, 'en')).toBeTruthy()
    expect(M.sourceText({}, tEN, 'en')).toBe('')
    both('yr.hero.recomputedAt')
    both('yr.hero.recomputedAtPlain')
  })

  it('refreshedSectionsText: bölüm adları, bilinmeyen anahtar atlanır', () => {
    expect(M.refreshedSectionsText(['usage', 'alarms'], tTR)).toBe(`${TR['yr.sec.usage']}, ${TR['yr.sec.alarms']}`)
    expect(M.refreshedSectionsText(['usage', 'nope'], tEN)).toBe(EN['yr.sec.usage'])
    expect(M.refreshedSectionsText([], tEN)).toBe(M.UNKNOWN)
  })

  it('periodText: canlı yıl ve biten yıl', () => {
    expect(M.periodText(yrData(), tEN, 'en')).toMatch(/^Year in progress: data from 1 January 2026 to 31 December 2026/)
    expect(M.periodText(yrData({ live: false }), tEN, 'en')).toBe('Period: 1 January 2026 – 31 December 2026')
    expect(M.periodText({}, tEN, 'en')).toBe(M.UNKNOWN)
  })
})

describe('yearReviewModel — seriler', () => {
  it('monthSeries: eksik ay boşluk, tek nokta işaretli', () => {
    const s = M.monthSeries([{ month: '2026-03', v: 5 }, { month: '2026-05', v: 7 }, { month: '2026-06', v: 'x' }, { month: '2026-07', v: 9 }, { month: '2026-08', v: 4 }], 2026, 'v')
    expect(s).toHaveLength(12)
    expect(s[0].value).toBeNull()
    expect(s[2]).toMatchObject({ month: '2026-03', value: 5, lone: true })
    expect(s[4]).toMatchObject({ value: 7, lone: true })
    expect(s[5].value).toBeNull()
    expect(s[6]).toMatchObject({ value: 9, lone: false })
    expect(M.seriesMax(s)).toBe(9)
    expect(M.hasSeriesData(s)).toBe(true)
    expect(M.hasSeriesData(M.monthSeries(null, 2026, 'v'))).toBe(false)
  })

  it('heatCells: 7 × 24, seviye 0–4; bozuk girdi null', () => {
    const heat = M.heatCells(yrData().sections.usage.heatmap)
    expect(heat.rows).toHaveLength(7)
    expect(heat.rows[0].cells).toHaveLength(24)
    for (const r of heat.rows) for (const c of r.cells) { expect(c.level).toBeGreaterThanOrEqual(0); expect(c.level).toBeLessThanOrEqual(4) }
    expect(heat.rows[6].cells[3].level).toBe(0)
    expect(M.heatCells([[1, 2]])).toBeNull()
    expect(M.busiestCells(heat, 2)).toHaveLength(2)
    expect(M.busiestCells(null)).toEqual([])
  })

  it('shareRows ve feedbackMap: sıra, sıfır, bilinmeyen kategori Diğer altında', () => {
    const rows = M.shareRows({ B: 1, A: 3, C: 0 }, ['A'])
    expect(rows.map((r) => r.key)).toEqual(['A', 'B'])
    expect(rows[0].pct).toBe(75)
    expect(M.shareRows({ A: 0 }, [], { includeZero: true })[0].pct).toBeNull()
    const fb = M.feedbackMap(yrData().sections.thanks.feedback_categories)
    expect(fb).toEqual({ BLOCKER: 30, ANNOYANCE: 40, SUGGESTION: 50, DOMAIN_TRANSFER: 5, OTHER: 20 })
    expect(M.feedbackMap(null)).toBeNull()
  })

  it('barRows: en büyüğe oran, sayı olmayan satır düşer', () => {
    const r = M.barRows([{ v: 10 }, { v: 5 }, { v: 'x' }], 'v')
    expect(r.map((x) => x.ratio)).toEqual([1, 0.5])
  })

  it('screensPartial / startsLate', () => {
    expect(M.screensPartial(yrData().sections.screens, 2026)).toBe(true)
    expect(M.screensPartial({ state: 'ok', covered_from: '2026-01-01' }, 2026)).toBe(false)
    expect(M.screensPartial({ state: 'unreadable', covered_from: '2026-10-02' }, 2026)).toBe(false)
    expect(M.startsLate('2026-09-30', 2026)).toBe(true)
    expect(M.startsLate('2026-01-01', 2026)).toBe(false)
    expect(M.startsLate('2025-09-30', 2026)).toBe(false)
  })
})

describe('yearReviewModel — yıllar ve adres', () => {
  const two = yrYears({ years: [{ year: 2027, state: 'live' }, { year: 2026, state: 'frozen' }], current_year: 2027 })

  it('defaultYear: Ocak ayında biten yıl, sonra en yeni', () => {
    expect(M.defaultYear(two, new Date('2027-01-10T10:00:00Z'))).toBe(2026)
    expect(M.defaultYear(two, new Date('2027-03-10T10:00:00Z'))).toBe(2027)
    // İstanbul'da 1 Şubat 00:30 → artık Ocak değil
    expect(M.defaultYear(two, new Date('2027-01-31T21:30:00Z'))).toBe(2027)
    expect(M.defaultYear({ years: [] })).toBeNull()
  })

  it('pickYear / parseYearParam / urlMapping / yearStateOf', () => {
    expect(M.parseYearParam('?yr_y=2026')).toBe(2026)
    expect(M.parseYearParam('?yr_y=26')).toBeNull()
    expect(M.parseYearParam('')).toBeNull()
    expect(M.pickYear(two, 2026, new Date('2027-06-01T00:00:00Z'))).toBe(2026)
    expect(M.pickYear(two, 1999, new Date('2027-06-01T00:00:00Z'))).toBe(2027)
    expect(M.urlMapping(2027, 2027)).toEqual({ yr_y: null })
    expect(M.urlMapping(2026, 2027)).toEqual({ yr_y: '2026' })
    expect(M.yearStateOf(two, 2026)).toBe('frozen')
    expect(M.yearStateOf(two, 2025)).toBeNull()
    expect(M.fileBase(2026, 'tr')).toBe('site-monitor-yil-ozeti-2026')
    expect(M.fileBase(2026, 'en')).toBe('site-monitor-year-in-review-2026')
  })
})

describe('yearReviewModel — metin düzenleme', () => {
  const base = { intro: 'a', thanks: 'b', invite: 'c', highlights: [{ title: 'T', body: 'B' }] }

  it('textsDiff: yalnız değişen alanlar + sürüm; boş vurgu satırı gönderilmez', () => {
    expect(M.textsDiff(M.textsForm(base), base, 3)).toBeNull()
    const form = { ...M.textsForm(base), intro: 'yeni', highlights: [{ title: 'T', body: 'B' }, { title: ' ', body: '' }] }
    expect(M.textsDiff(form, base, 3)).toEqual({ version: 3, intro: 'yeni' })
    const form2 = { ...M.textsForm(base), highlights: [] }
    expect(M.textsDiff(form2, base, 3)).toEqual({ version: 3, highlights: [] })
  })

  it('textLength: CRLF tek karakter, kırpılır, kod noktası', () => {
    expect(M.textLength('a\r\nb')).toBe(3)
    expect(M.textLength('  😀  ')).toBe(1)
    expect(M.textLength(null)).toBe(0)
  })

  it('validateTexts: sınırlar ve başlık zorunluluğu', () => {
    const errs = M.validateTexts({
      intro: 'x'.repeat(M.TEXT_LIMITS.intro + 1), thanks: '', invite: '',
      highlights: [{ title: '', body: 'gövde' }, { title: 'y'.repeat(M.TEXT_LIMITS.highlightTitle + 1), body: '' }, { title: '', body: '' }],
    })
    expect(errs).toEqual({
      intro: 'yr.texts.tooLong',
      'highlights[0].title': 'yr.texts.titleRequired',
      'highlights[1].title': 'yr.texts.tooLong',
    })
    const many = Array.from({ length: M.TEXT_LIMITS.highlights + 1 }, (_, i) => ({ title: `t${i}`, body: '' }))
    expect(M.validateTexts({ intro: '', thanks: '', invite: '', highlights: many }).highlights).toBe('yr.texts.tooManyHighlights')
    expect(M.validateTexts(M.textsForm(base))).toEqual({})
  })

  it('mapHighlightErrors: sunucu sırası gönderilen listeye göre — formdaki satıra çevrilir', () => {
    const form = { highlights: [{ title: '', body: '' }, { title: 'A', body: '' }, { title: 'B', body: '' }] }
    expect(M.mapHighlightErrors({ 'highlights[1].title': 'uzun', intro: 'x', 'highlights[9].body': 'y' }, form))
      .toEqual({ 'highlights[2].title': 'uzun', intro: 'x', highlights: 'y' })
  })

  it('serverFieldErrors: fields haritası, yoksa tek alan', () => {
    expect(M.serverFieldErrors({ fields: { intro: 'uzun', bad: 3 } })).toEqual({ intro: 'uzun' })
    expect(M.serverFieldErrors({ field: 'invite', error: 'uzun' })).toEqual({ invite: 'uzun' })
    expect(M.serverFieldErrors({})).toEqual({})
  })

  it('testMailOutcome tonları', () => {
    expect(M.testMailOutcome('sent').tone).toBe('success')
    expect(M.testMailOutcome('failed').tone).toBe('danger')
    expect(M.testMailOutcome('queued').tone).toBe('info')
    expect(M.testMailOutcome(undefined).key).toBe('yr.mail.unknownResult')
  })
})

describe('yearReviewModel — dışa aktarım satırları', () => {
  it('exportGroups: dört grup, okunamayan bölüm durumu taşır, ham anahtar yok', () => {
    const data = yrData({ sections: { alarms: { state: 'unreadable' } } })
    const groups = M.exportGroups(data, tTR, 'tr')
    expect(groups.map((g) => g.key)).toEqual(['usage', 'monitoring', 'processes', 'product'])
    const alarms = groups[1].sections.find((s) => s.key === 'alarms')
    expect(alarms.state).toBe('unreadable')
    expect(alarms.rows).toEqual([])
    const text = JSON.stringify(groups)
    expect(text).not.toMatch(/yr\.(f|sec|group)\./)
    expect(text).not.toContain('undefined')
    expect(text).not.toContain('NaN')
    expect(YR_TEAM_LONG.length).toBeGreaterThan(50)
  })
})
