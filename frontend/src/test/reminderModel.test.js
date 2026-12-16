import { describe, it, expect } from 'vitest'
import {
  CATEGORIES, LIST_COLORS, calendarEvents, categoryCounts, diffBody, dueParts, filterItems, formToBody, inCategory,
  leadList, leadsProblem, listCounts, localMs, parseUrlState, sortItems, stateOf, tagList, tagsProblem, toForm, urlMapping,
  urlProblem, validateForm, isUnsupported, codeOf, subtaskProgress, dueDateOf, fieldIsoFor,
} from '../components/reminders/reminderModel.js'
import { buildRemindersIcs } from '../components/reminders/reminderIcs.js'
import { dueText, repeatText, stateText } from '../components/reminders/reminderFormat.js'
import { TR } from '../i18n/tr.js'

/**
 * Hatırlatmalar modeli (2026-12-11) — saf kurallar: kategoriler (istemcide, İstanbul günü), süzgeç / sıralama, durum,
 * form → gövde (düzenlemede yalnız değişen), doğrulama (sunucunun kuralları), adres anahtarları, takvim olayları,
 * .ics, palet kontrastı (≥ 3:1 her temanın kart rengine karşı).
 */
const NOW = localMs('2026-12-11', '10:30')   // Perşembe 10:30 İstanbul
const t = (k, ...a) => (TR[k] ?? k).replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))

const r = (over) => ({
  id: 1, owner_type: 'TEAM', team_id: 4, team_name: 'Takım A', list_id: null, title: 'X', notes: '', tags: [],
  flagged: false, priority: 'NONE', status: 'ACTIVE', due_date: null, due_time: null, due_at: null,
  repeat_unit: 'NONE', repeat_every: 1, created_at: '2026-11-01T08:00:00Z', ...over,
})

describe('kategoriler (istemcide, İstanbul günü)', () => {
  const overdue = r({ id: 1, due_date: '2026-12-08', due_time: '17:00' })
  const todayTimed = r({ id: 2, due_date: '2026-12-11', due_time: '16:00' })
  const todayPassed = r({ id: 3, due_date: '2026-12-11', due_time: '09:00' })
  const future = r({ id: 4, due_date: '2026-12-20', flagged: true })
  const undated = r({ id: 5 })
  const done = r({ id: 6, status: 'DONE', due_date: '2026-11-30' })
  const all = [overdue, todayTimed, todayPassed, future, undated, done]

  it('Bugün = geciken + bugün; Zamanlanmış = anı gelecekte; Tümü = etkin; Acil = bayraklı; Tamamlanmış = DONE', () => {
    expect(all.filter((x) => inCategory('today', x, NOW)).map((x) => x.id)).toEqual([1, 2, 3])
    expect(all.filter((x) => inCategory('scheduled', x, NOW)).map((x) => x.id)).toEqual([2, 4])
    expect(all.filter((x) => inCategory('all', x, NOW)).map((x) => x.id)).toEqual([1, 2, 3, 4, 5])
    expect(all.filter((x) => inCategory('flagged', x, NOW)).map((x) => x.id)).toEqual([4])
    expect(all.filter((x) => inCategory('done', x, NOW)).map((x) => x.id)).toEqual([6])
    expect(categoryCounts(all, NOW)).toEqual({ today: 3, scheduled: 2, all: 5, flagged: 1, done: 1 })
    expect(Object.keys(categoryCounts([], NOW))).toEqual([...CATEGORIES])
  })

  it('durum: saatli ve saati geçmiş → gecikti; saatsiz bugün gün bitene dek gecikmez; 7 gün içinde yakın', () => {
    expect(stateOf(overdue, NOW)).toBe('overdue')
    expect(stateOf(todayTimed, NOW)).toBe('due_today')
    expect(stateOf(todayPassed, NOW)).toBe('overdue')
    // Saatsiz gün: sunucunun due_at'i gönderim saatine (ya da gece yarısına) kurulu olsa da bugün "bugün"dür
    expect(stateOf(r({ due_date: '2026-12-11', due_at: '2026-12-11T00:00:00' }), NOW)).toBe('due_today')
    expect(stateOf(r({ due_date: '2026-12-15' }), NOW)).toBe('due_soon')
    expect(stateOf(future, NOW)).toBe('upcoming')
    expect(stateOf(undated, NOW)).toBe('undated')
    expect(stateOf(done, NOW)).toBe('done')
  })

  it('saatsiz günde bitiş metni sunucunun due_at saatini (gönderim saati) göstermez', () => {
    expect(dueParts(r({ due_date: '2026-12-15', due_at: '2026-12-15T06:00:00' }), NOW).time).toBeNull()
    expect(dueParts(r({ due_date: '2026-12-15', due_time: '14:30' }), NOW).time).toBe('14:30')
    // Yalnız due_at gelmişse saati ondan
    expect(dueParts(r({ due_at: '2026-12-15T11:30:00' }), NOW)).toMatchObject({ day: '2026-12-15', time: '14:30' })
    expect(dueDateOf(r({ due_at: '2026-12-15T22:30:00' }))).toBe('2026-12-16')
  })

  it('metinler: gecikti / bugün / yarın / N gün sonra / tarihsiz / tamamlandı; yineleme', () => {
    expect(stateText(r({ due_date: '2026-12-08' }), NOW, t)).toBe(t('rm.state.overdueDays', 3))
    expect(stateText(r({ due_date: '2026-12-10' }), NOW, t)).toBe(t('rm.state.overdueOne'))
    expect(stateText(r({ due_date: '2026-12-11', due_time: '09:00' }), NOW, t)).toBe(t('rm.state.overdueToday'))
    expect(stateText(r({ due_date: '2026-12-12' }), NOW, t)).toBe(t('rm.state.tomorrow'))
    expect(stateText(r({ due_date: '2026-12-16' }), NOW, t)).toBe(t('rm.state.inDays', 5))
    expect(stateText(r({}), NOW, t)).toBe(t('rm.state.undated'))
    expect(dueText(r({}), NOW, t)).toBe(t('rm.due.none'))
    expect(dueText(r({ due_date: '2026-12-12', due_time: '09:15' }), NOW, t)).toBe(`${t('rm.due.tomorrow')} 09:15`)
    expect(repeatText(r({ repeat_unit: 'YEAR', repeat_every: 1 }), t)).toBe(t('rm.repeat.everyYear'))
    expect(repeatText(r({ repeat_unit: 'MONTH', repeat_every: 3 }), t)).toBe(t('rm.repeat.everyMonths', 3))
    expect(repeatText(r({}), t)).toBeFalsy()
  })
})

describe('süzgeç, sıralama, liste sayaçları', () => {
  const items = [
    r({ id: 1, title: 'İzmir şubesi lisans', tags: ['Lisans'], list_id: 7, priority: 'HIGH', due_date: '2026-12-20' }),
    r({ id: 2, title: 'Sözleşme', owner_type: 'USER', team_id: null, list_id: null, due_date: '2026-12-12', flagged: true }),
    r({ id: 3, title: 'Denetim', list_id: 7, priority: 'LOW' }),
    r({ id: 4, title: 'Bitti', list_id: 7, status: 'DONE', due_date: '2026-11-01' }),
  ]
  it('Türkçe katlamalı arama, liste / sahip / öncelik / etiket süzgeçleri', () => {
    expect(filterItems(items, { q: 'izmir' }, NOW).map((x) => x.id)).toEqual([1])
    expect(filterItems(items, { q: 'IZMIR LISANS' }, NOW).map((x) => x.id)).toEqual([1])
    expect(filterItems(items, { list: 'none' }, NOW).map((x) => x.id)).toEqual([2])
    expect(filterItems(items, { list: '7', cat: 'all' }, NOW).map((x) => x.id)).toEqual([1, 3])
    expect(filterItems(items, { owner: 'personal' }, NOW).map((x) => x.id)).toEqual([2])
    expect(filterItems(items, { prio: 'LOW' }, NOW).map((x) => x.id)).toEqual([3])
    expect(filterItems(items, { tag: 'lisans' }, NOW).map((x) => x.id)).toEqual([1])
    expect(listCounts(items)).toEqual({ none: 1, 7: 2 })
  })
  it('tarihe göre: en yakın önce, tarihsizler sonra, tamamlananlar en sonda; önceliğe göre yüksek önce', () => {
    expect(sortItems(items, 'due').map((x) => x.id)).toEqual([2, 1, 3, 4])
    expect(sortItems(items, 'priority').map((x) => x.id)).toEqual([1, 3, 2, 4])
    expect(sortItems(items, 'bilinmeyen').map((x) => x.id)).toEqual([2, 1, 3, 4])
  })
  it('alt görev ilerlemesi: sayaçlar, yoksa liste; toplam 0 → yok', () => {
    expect(subtaskProgress({ subtasks_total: 5, subtasks_done: 3 })).toEqual({ done: 3, total: 5 })
    expect(subtaskProgress({ subtasks: [{ done: true }, { done: false }] })).toEqual({ done: 1, total: 2 })
    expect(subtaskProgress({ subtasks_total: 0 })).toBeNull()
  })
})

describe('form → gövde ve doğrulama', () => {
  it('yeni kayıt: tam gövde; tarihsiz kayıtta yineleme NONE; yeni liste satır içi', () => {
    const f = { ...toForm(null, { owner_type: 'TEAM', team_id: 4 }), title: '  Sözleşme  ', tags: 'a, A, b', list_id: 'new', new_list_name: ' Yeni ', new_list_color: 'teal' }
    const b = formToBody(f)
    expect(b).toMatchObject({ owner_type: 'TEAM', team_id: 4, title: 'Sözleşme', tags: ['a', 'b'], due_at: null, repeat_unit: 'NONE',
      new_list: { name: 'Yeni', color: 'teal' }, lead_days: [90, 30, 7] })
    expect(b).not.toHaveProperty('list_id')
  })
  it('düzenleme: yalnız değişen alanlar; değişiklik yoksa boş', () => {
    const base = toForm(r({ title: 'A', tags: ['x'], due_date: '2026-12-20', due_at: '2026-12-20T06:00:00', lead_days: [7] }))
    expect(diffBody(base, base)).toEqual({})
    expect(diffBody({ ...base, title: 'B' }, base)).toEqual({ title: 'B' })
    expect(diffBody({ ...base, list_id: '9' }, base)).toEqual({ list_id: 9 })
    expect(diffBody({ ...base, lead_days: '30, 7' }, base)).toEqual({ lead_days: [30, 7] })
  })
  it('saatsiz (yalnız gün) kayıt: due_date + due_time:null gider; saatli ↔ saatsiz geçişi gönderilir', () => {
    const timeless = toForm(r({ due_date: '2026-12-20', due_time: null, due_at: '2026-12-20T06:00:00' }))
    expect(timeless.all_day).toBe(true)
    const b = formToBody({ ...timeless, title: 'Ödeme' })
    expect(b).toMatchObject({ due_date: '2026-12-20', due_time: null })
    expect(b).not.toHaveProperty('due_at')
    // başka bir gün seçilince saatsiz kalır
    expect(diffBody({ ...timeless, due_at: '2026-12-22T06:00:00' }, timeless)).toEqual({ due_date: '2026-12-22', due_time: null })
    // saat eklenince saatli gövde
    // Alan değeri İstanbul duvar saatidir (fieldIsoFor) — tarayıcının bölgesinden bağımsız
    expect(diffBody({ ...timeless, all_day: false, due_at: fieldIsoFor('2026-12-20', '14:30') }, timeless)).toEqual({ due_at: '2026-12-20T11:30:00' })
    const timed = toForm(r({ due_date: '2026-12-20', due_time: '14:30', due_at: '2026-12-20T11:30:00' }))
    expect(timed.all_day).toBe(false)
    expect(diffBody({ ...timed, all_day: true }, timed)).toEqual({ due_date: '2026-12-20', due_time: null })
    expect(toForm(null).all_day).toBe(false)
  })
  it('istemci kuralları sunucunun anahtar adlarıyla döner', () => {
    const f = toForm(null)
    expect(validateForm({ ...f, title: '' }).title.key).toBe('rm.err.titleRequired')
    expect(validateForm({ ...f, title: 'x'.repeat(201) }).title.key).toBe('rm.err.titleTooLong')
    expect(validateForm({ ...f, title: 'a', repeat_unit: 'YEAR' }).due_at.key).toBe('rm.err.repeatNeedsDate')
    expect(validateForm({ ...f, title: 'a', due_at: '2026-12-20T06:00:00', repeat_unit: 'YEAR', repeat_every: '51' }).repeat_every.key).toBe('rm.err.repeatEvery')
    expect(validateForm({ ...f, title: 'a', owner_type: 'TEAM', team_id: '' }).team_id.key).toBe('rm.err.teamRequired')
    expect(validateForm({ ...f, title: 'a', owner_type: 'TEAM', team_id: '4' }, undefined, { teams: [{ id: 4, can_write: false }] }).team_id.key)
      .toBe('rm.err.teamNotWritable')
    expect(validateForm({ ...f, title: 'a', list_id: 'new', new_list_name: ' ' })['new_list.name'].key).toBe('rm.err.listNameRequired')
    expect(Object.keys(validateForm({ ...f, title: 'Geçerli' }))).toEqual([])
  })
  it('URL, etiket ve ön uyarı günleri', () => {
    expect(urlProblem('')).toBeNull()
    expect(urlProblem('https://intranet.example.com/a?b=1')).toBeNull()
    expect(urlProblem('ftp://x').key).toBe('rm.err.urlScheme')
    expect(urlProblem('https://a b').key).toBe('rm.err.urlSpaces')
    expect(urlProblem('https://u:p@x.com').key).toBe('rm.err.urlUserinfo')
    expect(urlProblem('nope').key).toBe('rm.err.urlInvalid')
    expect(tagList(['a', ' A ', '', 'İzmir', 'izmir'])).toEqual(['a', 'İzmir'])
    expect(tagsProblem(Array.from({ length: 21 }, (_, i) => `t${i}`)).key).toBe('rm.err.tagsTooMany')
    expect(tagsProblem(['x'.repeat(51)]).key).toBe('rm.err.tagTooLong')
    expect(leadList('30, 7 1, 7')).toEqual([30, 7, 1])
    expect(leadList('3x')).toBeNull()
    expect(leadsProblem('9999').key).toBe('rm.err.leadsInvalid')
    expect(leadsProblem('1,2,3,4,5,6,7').key).toBe('rm.err.leadsTooMany')
  })
})

describe('adres anahtarları, sunucu yanıtı', () => {
  it('geçersiz değer varsayılana düşer; varsayılanlar adrese yazılmaz', () => {
    const s = parseUrlState('?rm_cat=xx&rm_list=none&rm_view=calendar&rm_sort=title&rm_id=12&rm_act=complete&rm_team=abc')
    expect(s).toMatchObject({ cat: 'all', list: 'none', view: 'calendar', sort: 'title', openId: '12', act: 'complete', team: '' })
    expect(urlMapping(parseUrlState(''))).toEqual({ rm_cat: null, rm_list: null, rm_q: null, rm_view: null, rm_owner: null, rm_prio: null, rm_tag: null, rm_sort: null, rm_team: null })
    expect(urlMapping({ ...parseUrlState(''), cat: 'today', q: ' x ' })).toMatchObject({ rm_cat: 'today', rm_q: 'x' })
  })
  it('404 / 405 = bu sürümde yok; kod `code` ya da errorInfo.code', () => {
    expect(isUnsupported({ success: false, status: 404 })).toBe(true)
    expect(isUnsupported({ success: false, errorInfo: { status: 405 } })).toBe(true)
    expect(isUnsupported({ success: false, status: 500 })).toBe(false)
    expect(codeOf({ errorInfo: { code: 'REMINDER_LIMIT' } })).toBe('REMINDER_LIMIT')
  })
})

describe('takvim ve .ics', () => {
  it('yalnız tarihliler; tonlar MonthCalendar sözlüğünde (ok | warn | bad | info)', () => {
    const ev = calendarEvents([r({ id: 1, due_date: '2026-12-08' }), r({ id: 2 }), r({ id: 3, due_date: '2026-12-20', flagged: true }),
      r({ id: 4, due_date: '2026-12-11' }), r({ id: 5, status: 'DONE', due_date: '2026-11-30' }), r({ id: 6, due_date: '2027-01-20' })], NOW)
    expect(ev.map((e) => [e.date, e.tone])).toEqual([['2026-12-08', 'bad'], ['2026-12-20', 'warn'], ['2026-12-11', 'warn'], ['2026-11-30', 'ok'], ['2027-01-20', 'info']])
  })
  it('.ics: tarihsizler atlanır, UID reminder-<id>@site-monitor, metinler kaçışlı', () => {
    const ics = buildRemindersIcs([r({ id: 7, title: 'A; B, C', due_date: '2026-12-20', due_time: '14:00', flagged: true }), r({ id: 8 })], t,
      new Date('2026-12-11T07:30:00Z'))
    const text = ics.ics
    expect(ics).toMatchObject({ count: 1, skipped: 1 })
    expect(text).toContain('UID:reminder-7@site-monitor')
    expect(text).not.toContain('reminder-8@')
    expect(text).toContain('A\\; B\\, C')
    expect(text.split('\r\n')[0]).toBe('BEGIN:VCALENDAR')
  })
})

describe('liste paleti', () => {
  const lum = (h) => {
    const c = [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16) / 255).map((v) => (v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4))
    return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]
  }
  const ratio = (a, b) => { const x = lum(a); const y = lum(b); return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05) }
  // Kart renkleri: styles/globals.css + styles/themes.css (açık: varsayılan, parchment, alloy; koyu: varsayılan, blueprint, obsidian, slag, crucible)
  const LIGHT_CARDS = ['#ffffff', '#fbf6ea', '#f6f8fa']
  const DARK_CARDS = ['#18181b', '#102c4f', '#15131d', '#26231f', '#1f120d']
  it('her renk her temanın kartına karşı ≥ 3:1 (nokta / üst kenar / rozet)', () => {
    expect(LIST_COLORS.map((c) => c.key)).toEqual(['blue', 'green', 'amber', 'red', 'violet', 'teal', 'pink', 'slate'])
    for (const c of LIST_COLORS) {
      for (const bg of LIGHT_CARDS) expect(ratio(c.light, bg), `${c.key} / ${bg}`).toBeGreaterThanOrEqual(3)
      for (const bg of DARK_CARDS) expect(ratio(c.dark, bg), `${c.key} / ${bg}`).toBeGreaterThanOrEqual(3)
    }
  })
})
