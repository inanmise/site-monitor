import { describe, it, expect } from 'vitest'
import {
  diffBody, dueFields, fieldIsoFor, fieldIsoOf, fieldParts, formToBody, isoMs, localMs, reapplyEdits, staleFilterPatch,
  stateOf, toForm,
} from '../components/reminders/reminderModel.js'
import { buildRemindersIcs, repeatRule } from '../components/reminders/reminderIcs.js'
import { TR } from '../i18n/tr.js'

/**
 * Hatırlatmalar — 2026-12-17 düzeltmeleri (saf kurallar):
 *  - tarih alanı İSTANBUL duvar saati gösterir / alır; gövde tarayıcının saat diliminden bağımsız (NY / Tokyo / UTC);
 *  - mevcut alt görevin `done`'u yalnız kullanıcı değiştirdiyse gider (sözleşme 1);
 *  - 409 sonrası kullanıcının değişiklikleri taze kaydın üstüne yeniden uygulanır;
 *  - adresteki görünmeyen takım / liste süzgeci temizlenir;
 *  - durum kuralı = sunucunun kuralı (sözleşme 2: saatsiz bugün tüm gün "bugün", saatli an geçince "gecikti");
 *  - .ics: ay sonu (29–31) ve 29 Şubat tekrarı sunucunun "ayın son günü" kuralıyla.
 */
const t = (k, ...a) => (TR[k] ?? k).replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const r = (over) => ({
  id: 1, owner_type: 'TEAM', team_id: 4, team_name: 'Takım A', list_id: null, title: 'X', notes: '', tags: [],
  flagged: false, priority: 'NONE', status: 'ACTIVE', due_date: null, due_time: null, due_at: null,
  repeat_unit: 'NONE', repeat_every: 1, created_at: '2026-11-01T08:00:00Z', subtasks: [], ...over,
})
const ZONES = ['America/New_York', 'Asia/Tokyo', 'UTC', 'Europe/Istanbul']

function inZones(fn) {
  const prev = process.env.TZ
  try {
    for (const tz of ZONES) { process.env.TZ = tz; fn(tz) }
  } finally {
    if (prev === undefined) delete process.env.TZ
    else process.env.TZ = prev
  }
}

/** SmartDateTimeField'in kullanıcı yazınca ürettiği değer: YEREL saat → UTC ISO (bölge eki yok). */
const typed = (y, mo, d, h, mi) => new Date(y, mo - 1, d, h, mi).toISOString().slice(0, 19)

describe('tarih alanı İstanbul duvar saati (tarayıcı bölgesinden bağımsız)', () => {
  it('kayıtlı an alanda İstanbul saatiyle görünür (yerel saat = İstanbul saati)', () => {
    inZones((tz) => {
      const f = toForm(r({ due_date: '2026-12-20', due_time: '23:30', due_at: '2026-12-20T20:30:00' }))
      const shown = new Date(isoMs(f.due_at))
      expect([shown.getDate(), shown.getHours(), shown.getMinutes()], tz).toEqual([20, 23, 30])
      expect(fieldParts(f.due_at), tz).toEqual({ date: '2026-12-20', time: '23:30' })
      // Dokunulmadan kaydedilirse aynı an gider
      expect(dueFields(f), tz).toEqual({ due_at: '2026-12-20T20:30:00' })
    })
  })
  it('kullanıcının yazdığı 20.12 23:30 → İstanbul 20.12 23:30 (UTC 20:30); saatsiz → 20.12 günü', () => {
    inZones((tz) => {
      const v = typed(2026, 12, 20, 23, 30)
      expect(dueFields({ due_at: v, all_day: false }), tz).toEqual({ due_at: '2026-12-20T20:30:00' })
      expect(dueFields({ due_at: v, all_day: true }), tz).toEqual({ due_date: '2026-12-20', due_time: null })
      // gece yarısına yakın erken saat de gün kaydırmaz
      expect(dueFields({ due_at: typed(2026, 12, 21, 0, 15), all_day: true }), tz).toEqual({ due_date: '2026-12-21', due_time: null })
    })
  })
  it('fieldIsoFor / fieldIsoOf / fieldParts tutarlı; tarihsiz → boş', () => {
    inZones((tz) => {
      expect(fieldParts(fieldIsoFor('2027-02-28', '07:05')), tz).toEqual({ date: '2027-02-28', time: '07:05' })
      expect(fieldIsoOf(localMs('2027-02-28', '07:05')), tz).toBe(fieldIsoFor('2027-02-28', '07:05'))
    })
    expect(fieldIsoOf(NaN)).toBe('')
    expect(fieldParts('')).toBeNull()
    expect(toForm(r({})).due_at).toBe('')
  })
})

describe('alt görevler: mevcut alt görevin done\'u yalnız değiştirildiyse gider (sözleşme 1)', () => {
  const item = r({ due_date: '2026-12-20', subtasks: [{ id: 11, title: 'Teklif al', done: false }, { id: 12, title: 'Onay', done: true }] })
  it('dokunulmayan alt görevde done anahtarı yok; yeni alt görev done taşır', () => {
    const f = toForm(item)
    const b = formToBody({ ...f, subtasks: [...f.subtasks, { key: 'n1', title: ' Fatura ', done: false }] })
    expect(b.subtasks).toEqual([{ id: 11, title: 'Teklif al' }, { id: 12, title: 'Onay' }, { title: 'Fatura', done: false }])
  })
  it('tiki değiştirilen gider; geri alınan gitmez; başlık değişikliği done taşımaz', () => {
    const base = toForm(item)
    const toggled = { ...base, subtasks: base.subtasks.map((s) => (s.id === 11 ? { ...s, done: true } : s)) }
    expect(diffBody(toggled, base)).toEqual({ subtasks: [{ id: 11, title: 'Teklif al', done: true }, { id: 12, title: 'Onay' }] })
    const back = { ...toggled, subtasks: toggled.subtasks.map((s) => (s.id === 11 ? { ...s, done: false } : s)) }
    expect(diffBody(back, base)).toEqual({})
    const renamed = { ...base, subtasks: base.subtasks.map((s) => (s.id === 12 ? { ...s, title: 'Müdür onayı' } : s)) }
    expect(diffBody(renamed, base).subtasks).toEqual([{ id: 11, title: 'Teklif al' }, { id: 12, title: 'Müdür onayı' }])
  })
})

describe('409 sonrası değişiklikler taze kaydın üstüne (reapplyEdits)', () => {
  it('yazılan başlık korunur, başkasının notu gelir; alt görevler birleşir', () => {
    const was = toForm(r({ version: 5, title: 'SSL yenile', notes: 'eski', due_date: '2026-12-20',
      subtasks: [{ id: 11, title: 'a', done: false }, { id: 12, title: 'b', done: false }, { id: 13, title: 'c', done: false }] }))
    const mine = {
      ...was, title: 'SSL sözleşmesi yenile',
      subtasks: [{ ...was.subtasks[0], done: true }, { ...was.subtasks[1], title: 'b2' }, { key: 'n', title: 'yeni', done: false }],
    }
    const fresh = toForm(r({ version: 6, title: 'SSL yenile', notes: 'başkası yazdı', due_date: '2026-12-20', priority: 'HIGH',
      subtasks: [{ id: 11, title: 'a', done: false }, { id: 12, title: 'b', done: true }, { id: 13, title: 'c', done: false }, { id: 14, title: 'd', done: false }] }))
    const { form, changed } = reapplyEdits(mine, was, fresh)
    expect(changed).toEqual(['title', 'subtasks'])
    expect(form.title).toBe('SSL sözleşmesi yenile')
    expect(form.notes).toBe('başkası yazdı')
    expect(form.priority).toBe('HIGH')
    expect(form.subtasks.map((s) => [s.id ?? 'yeni', s.title, s.done])).toEqual([[11, 'a', true], [12, 'b2', true], [14, 'd', false], ['yeni', 'yeni', false]])
    // Taze tabana göre gövde: başlık + alt görevler (11 tiki gider, 12'nin tiki — başkasınınki — gitmez, 13 silinir)
    expect(diffBody(form, fresh)).toEqual({
      title: 'SSL sözleşmesi yenile',
      subtasks: [{ id: 11, title: 'a', done: true }, { id: 12, title: 'b2' }, { id: 14, title: 'd' }, { title: 'yeni', done: false }],
    })
  })
  it('değişiklik yoksa taze kayıt aynen; changed boş', () => {
    const was = toForm(r({ title: 'A' }))
    const fresh = toForm(r({ title: 'B' }))
    const { form, changed } = reapplyEdits(was, was, fresh)
    expect(changed).toEqual([])
    expect(form.title).toBe('B')
  })
})

describe('adresteki görünmeyen süzgeç temizlenir (staleFilterPatch)', () => {
  const data = { teams: [{ id: 4, name: 'A' }], lists: [{ id: 7, name: 'L' }], items: [r({ id: 1, team_id: 9 })] }
  it('olmayan takım / liste temizlenir; görünenler ve "none" kalır', () => {
    expect(staleFilterPatch({ team: '99', list: '88' }, data)).toEqual({ team: '', list: '' })
    expect(staleFilterPatch({ team: '4', list: '7' }, data)).toEqual({})
    expect(staleFilterPatch({ team: '9', list: 'none' }, data)).toEqual({})   // satırlarda görünen takım
    expect(staleFilterPatch({ team: '', list: '' }, data)).toEqual({})
    expect(staleFilterPatch({ team: '4', list: '' }, {})).toEqual({ team: '' })
  })
})

describe('durum kuralı = sunucunun kuralı (sözleşme 2)', () => {
  const now = (time) => localMs('2026-12-11', time)
  it.each([
    ['saatsiz bugün, gün sonuna dek bugün', r({ due_date: '2026-12-11', due_at: '2026-12-11T06:00:00' }), now('23:59'), 'due_today'],
    ['saatsiz bugün, sabah', r({ due_date: '2026-12-11' }), now('00:01'), 'due_today'],
    ['saatsiz dün', r({ due_date: '2026-12-10' }), now('00:01'), 'overdue'],
    ['saatli bugün, an geçti', r({ due_date: '2026-12-11', due_time: '14:00' }), now('14:01'), 'overdue'],
    ['saatli bugün, tam an (sunucu: an geldi = gecikti)', r({ due_date: '2026-12-11', due_time: '14:00' }), now('14:00'), 'overdue'],
    ['saatli bugün, henüz değil', r({ due_date: '2026-12-11', due_time: '14:00' }), now('13:59'), 'due_today'],
    ['yalnız due_at, geçti', r({ due_at: '2026-12-11T07:00:00' }), now('10:30'), 'overdue'],
    ['7 gün sonra', r({ due_date: '2026-12-18' }), now('10:30'), 'due_soon'],
    ['8 gün sonra', r({ due_date: '2026-12-19' }), now('10:30'), 'upcoming'],
    ['tarihsiz', r({}), now('10:30'), 'undated'],
    ['tamamlanmış', r({ status: 'DONE', due_date: '2026-12-01' }), now('10:30'), 'done'],
  ])('%s', (_, item, at, want) => {
    expect(stateOf(item, at)).toBe(want)
  })
})

describe('.ics tekrar kuralı: ay sonu ve 29 Şubat (sunucu son güne çeker)', () => {
  it.each([
    ['MONTH', 1, '2027-01-31', 'RRULE:FREQ=MONTHLY;INTERVAL=1;BYMONTHDAY=28,29,30,31;BYSETPOS=-1'],
    ['MONTH', 2, '2027-01-30', 'RRULE:FREQ=MONTHLY;INTERVAL=2;BYMONTHDAY=28,29,30;BYSETPOS=-1'],
    ['MONTH', 1, '2027-03-29', 'RRULE:FREQ=MONTHLY;INTERVAL=1;BYMONTHDAY=28,29;BYSETPOS=-1'],
    ['MONTH', 3, '2027-01-28', 'RRULE:FREQ=MONTHLY;INTERVAL=3'],
    ['YEAR', 1, '2028-02-29', 'RRULE:FREQ=YEARLY;INTERVAL=1;BYMONTH=2;BYMONTHDAY=28,29;BYSETPOS=-1'],
    ['YEAR', 2, '2027-01-31', 'RRULE:FREQ=YEARLY;INTERVAL=2'],
    ['NONE', 1, '2027-01-31', null],
  ])('%s/%i %s', (unit, every, ymd, want) => {
    expect(repeatRule(unit, every, ymd)).toBe(want)
  })

  it('tekrarlayan saatli olay İstanbul saatiyle (TZID + VTIMEZONE); çapa günü anchor_date\'ten', () => {
    const { ics } = buildRemindersIcs([
      r({ id: 1, title: 'Aylık', due_date: '2027-02-28', due_time: '14:30', anchor_date: '2027-01-31', repeat_unit: 'MONTH', repeat_every: 1 }),
      r({ id: 2, title: 'Artık yıl', due_date: '2028-02-29', repeat_unit: 'YEAR', repeat_every: 1 }),
    ], t, new Date('2026-12-11T07:30:00Z'))
    const lines = ics.split('\r\n')
    expect(lines).toContain('DTSTART;TZID=Europe/Istanbul:20270228T143000')
    expect(lines).toContain('DTEND;TZID=Europe/Istanbul:20270228T150000')
    expect(lines).toContain('RRULE:FREQ=MONTHLY;INTERVAL=1;BYMONTHDAY=28,29,30,31;BYSETPOS=-1')
    expect(lines).toContain('DTSTART;VALUE=DATE:20280229')
    expect(lines).toContain('RRULE:FREQ=YEARLY;INTERVAL=1;BYMONTH=2;BYMONTHDAY=28,29;BYSETPOS=-1')
    expect(lines.indexOf('BEGIN:VTIMEZONE')).toBeGreaterThan(0)
    expect(lines.indexOf('BEGIN:VTIMEZONE')).toBeLessThan(lines.indexOf('BEGIN:VEVENT'))
    expect(lines.filter((l) => l === 'BEGIN:VTIMEZONE')).toHaveLength(1)
  })

  it('tekrarsız saatli olay UTC anı olarak kalır, VTIMEZONE eklenmez', () => {
    const { ics } = buildRemindersIcs([r({ id: 3, due_date: '2026-12-20', due_time: '14:00' })], t, new Date('2026-12-11T07:30:00Z'))
    expect(ics).toContain('DTSTART:20261220T110000Z')
    expect(ics).not.toContain('VTIMEZONE')
  })
})
