/**
 * Nöbet rutini vardiyaları ve görev ataması — şablon düzenleyici modeli + sürüm farkı (N-C, 2026-12-24).
 * Sunucu kuralının aynası: `OnCallRoutineTemplate` (vardiya sayısı / ad sınırı Java'dan okunur).
 */
import { describe, expect, it } from 'vitest'
import {
  DEFAULT_LIMITS, addShift, assigneeOf, canonicalJson, moveShift, normalizeTemplate, removeShift, shiftAllowed,
  shiftCrossesMidnight, shiftLabel, tasksInShift, toWire, updateShift, validateTemplate, withFrequency,
} from '../components/oncallroutine/templateEditorModel.js'
import { diffCounts, diffTemplates } from '../components/oncallroutine/routineTemplateDiff.js'
import { readJavaMain } from './helpers/javaTable.js'

const TPL_SRC = readJavaMain('service/oncallroutine/OnCallRoutineTemplate.java')

const task = (id, extra = {}) => ({ id, title: `Görev ${id}`, frequency: 'DAILY', required: true, active: true, ...extra })
const base = (shifts, tasks = [task('t-1')]) => normalizeTemplate({
  sections: [{ id: 's-1', title: 'Sabah', tasks }],
  ...(shifts ? { shifts } : {}),
})
const shift = (id, name, start, end) => ({ id, name, start, end })

describe('vardiya sınırları', () => {
  it('varsayılan sınırlar Java sabitleriyle aynı', () => {
    expect(DEFAULT_LIMITS.shifts).toBe(Number(TPL_SRC.match(/MAX_SHIFTS\s*=\s*(\d+)/)[1]))
    expect(DEFAULT_LIMITS.shift_name).toBe(Number(TPL_SRC.match(/MAX_SHIFT_NAME\s*=\s*(\d+)/)[1]))
  })
})

describe('biçim', () => {
  it('vardiyasız şablon: shifts anahtarı yok, görev vardiya / sorumlu taşımaz (N-C öncesi birebir)', () => {
    const t = base(null)
    expect(t).not.toHaveProperty('shifts')
    const w = toWire(t)
    expect(w).not.toHaveProperty('shifts')
    expect(w.sections[0].tasks[0]).not.toHaveProperty('shift_id')
    expect(w.sections[0].tasks[0]).not.toHaveProperty('assignee_user_id')
  })

  it('vardiyalı şablon gidiş-dönüşte aynı; haftalık görevin vardiyası telde yazılmaz', () => {
    const t = base([shift('h-1', 'Sabah', '08:00', '16:00')], [
      task('t-1', { shift_id: 'h-1', assignee_user_id: 'a1b2-uuid' }),
      task('t-2', { frequency: 'WEEKLY', weekday: 1, shift_id: 'h-1' }),
    ])
    const w = toWire(t)
    expect(w.shifts).toEqual([{ id: 'h-1', name: 'Sabah', start: '08:00', end: '16:00' }])
    expect(w.sections[0].tasks[0]).toMatchObject({ shift_id: 'h-1', assignee_user_id: 'a1b2-uuid' })
    expect(w.sections[0].tasks[1]).not.toHaveProperty('shift_id')
    expect(canonicalJson(normalizeTemplate(w))).toBe(canonicalJson(normalizeTemplate(toWire(normalizeTemplate(w)))))
  })

  it('opak sorumlu kimliği sayıya çevrilmez; boş / sıfır → null', () => {
    expect(assigneeOf({ assignee_user_id: '0f9c1f6e-uuid' })).toBe('0f9c1f6e-uuid')
    expect(assigneeOf({ assignee_user_id: 42 })).toBe(42)
    expect(assigneeOf({ assignee_user_id: '  ' })).toBeNull()
    expect(assigneeOf({ assignee_user_id: 0 })).toBeNull()
    expect(assigneeOf({})).toBeNull()
  })

  it('sıklık haftalık / aylık olunca vardiya düşer, günlük / tek seferlikte kalır', () => {
    const t = task('t-1', { shift_id: 'h-1' })
    expect(withFrequency(t, 'WEEKLY').shift_id).toBeNull()
    expect(withFrequency(t, 'MONTHLY').shift_id).toBeNull()
    expect(withFrequency(t, 'ONCE').shift_id).toBe('h-1')
    expect(shiftAllowed('DAILY')).toBe(true)
    expect(shiftAllowed('ONCE')).toBe(true)
    expect(shiftAllowed('WEEKLY')).toBe(false)
  })
})

describe('doğrulama (sunucu kuralı)', () => {
  const errorsOf = (shifts, tasks) => validateTemplate(base(shifts, tasks))
  it.each([
    ['geçerli iki vardiya + aralık', [shift('h-1', 'Sabah', '08:00', '12:00'), shift('h-2', 'Akşam', '13:00', '23:00')], {}],
    ['bitişik vardiyalar çakışma sayılmaz', [shift('h-1', 'Sabah', '08:00', '16:00'), shift('h-2', 'Akşam', '16:00', '23:00')], {}],
    ['son vardiya gece yarısını geçer', [shift('h-1', 'Gündüz', '08:00', '20:00'), shift('h-2', 'Gece', '20:00', '07:00')], {}],
    ['çakışan vardiya', [shift('h-1', 'Sabah', '08:00', '16:00'), shift('h-2', 'Akşam', '15:00', '23:00')],
      { 'template.shifts.h-2.start': 'or.tpl.v.shiftOverlap' }],
    ['son olmayan vardiya gece yarısını geçemez', [shift('h-1', 'Gece', '20:00', '07:00'), shift('h-2', 'Geç', '21:00', '23:00')],
      { 'template.shifts.h-1.end': 'or.tpl.v.shiftMidnight' }],
    ['gece vardiyası ilk vardiyaya taşamaz', [shift('h-1', 'Sabah', '06:00', '14:00'), shift('h-2', 'Gece', '22:00', '07:00')],
      { 'template.shifts.h-2.end': 'or.tpl.v.shiftWrapOverlap' }],
    ['başlangıç = bitiş', [shift('h-1', 'Sabah', '08:00', '08:00')], { 'template.shifts.h-1.end': 'or.tpl.v.shiftSameTime' }],
    ['bozuk saat', [shift('h-1', 'Sabah', '8', '16:00')], { 'template.shifts.h-1.start': 'or.tpl.v.time' }],
    ['uzun ad', [shift('h-1', 'x'.repeat(41), '08:00', '16:00')], { 'template.shifts.h-1.name': 'or.tpl.v.tooLong' }],
  ])('%s', (_name, shifts, want) => {
    const errs = errorsOf(shifts)
    const got = Object.fromEntries(Object.entries(errs).filter(([k]) => k.startsWith('template.shifts')).map(([k, v]) => [k, v.k]))
    expect(got).toEqual(want)
  })

  it('beşinci vardiya reddedilir', () => {
    const five = ['06', '09', '12', '15', '18'].map((h, i) => shift(`h-${i}`, `V${i}`, `${h}:00`, `${h}:30`))
    expect(errorsOf(five)['template.shifts'].k).toBe('or.tpl.v.shiftsMax')
  })

  it('görevin vardiyası şablonda yoksa alan adlı hata', () => {
    const errs = errorsOf([shift('h-1', 'Sabah', '08:00', '16:00')], [task('t-1', { shift_id: 'h-9' })])
    expect(errs['template.s-1.t-1.shift_id'].k).toBe('or.tpl.v.shiftMissing')
  })
})

describe('vardiya işlemleri', () => {
  it('ekle: ilk vardiya 08:00, sonraki öncekinin bitişinden başlar; sınır doluysa değişmez', () => {
    const taken = new Set()
    let t = base(null)
    let r = addShift(t, taken)
    expect(r.template.shifts[0]).toMatchObject({ start: '08:00', end: '', name: '' })
    t = updateShift(r.template, r.id, { name: 'Sabah', end: '16:00' })
    r = addShift(t, taken)
    expect(r.template.shifts[1].start).toBe('16:00')
    expect(r.id).toMatch(/^h-/)
    const full = { ...t, shifts: Array.from({ length: 4 }, (_, i) => shift(`h-${i}`, 'x', '01:00', '02:00')) }
    expect(addShift(full, taken).template).toBe(full)
  })

  it('sil: bağlı görevler bütün güne döner; son vardiya gidince anahtar düşer', () => {
    const t = base([shift('h-1', 'Sabah', '08:00', '16:00')], [task('t-1', { shift_id: 'h-1' }), task('t-2')])
    expect(tasksInShift(t, 'h-1')).toBe(1)
    const out = removeShift(t, 'h-1')
    expect(out).not.toHaveProperty('shifts')
    expect(out.sections[0].tasks[0]).not.toHaveProperty('shift_id')
  })

  it('taşı, etiket, gece yarısı', () => {
    const t = base([shift('h-1', 'Sabah', '08:00', '16:00'), shift('h-2', 'Gece', '22:00', '06:00')])
    expect(moveShift(t, 'h-2', -1).shifts.map((h) => h.id)).toEqual(['h-2', 'h-1'])
    expect(shiftLabel(t.shifts[0])).toBe('Sabah (08:00–16:00)')
    expect(shiftLabel({ name: '', start: '08:00', end: '' })).toBe('08:00–—')
    expect(shiftCrossesMidnight(t.shifts[1])).toBe(true)
    expect(shiftCrossesMidnight(t.shifts[0])).toBe(false)
  })
})

describe('sürüm farkı', () => {
  it('vardiya eklendi / adı / saati değişti / silindi; görevin vardiyası ve sorumlusu', () => {
    const prev = base([shift('h-1', 'Sabah', '08:00', '16:00'), shift('h-2', 'Akşam', '16:00', '23:00')],
      [task('t-1'), task('t-2', { assignee_user_id: 'u-1' })])
    const next = base([shift('h-1', 'Sabah vardiyası', '07:00', '16:00'), shift('h-3', 'Gece', '23:00', '07:00')],
      [task('t-1', { shift_id: 'h-1' }), task('t-2', { assignee_user_id: 'u-2' })])
    const names = new Map([['u-1', 'Ayşe Yılmaz'], ['u-2', 'Mehmet Demir']])
    const d = diffTemplates(prev, next, { names })
    expect(d.shifts.added.map((h) => h.id)).toEqual(['h-3'])
    expect(d.shifts.removed.map((h) => h.id)).toEqual(['h-2'])
    expect(d.shifts.renamed).toEqual([{ id: 'h-1', from: 'Sabah', to: 'Sabah vardiyası' }])
    expect(d.shifts.time[0]).toMatchObject({ id: 'h-1', from: { start: '08:00' }, to: { start: '07:00' } })
    expect(d.tasks.shift[0]).toMatchObject({ id: 't-1', from: null, to: { id: 'h-1', name: 'Sabah vardiyası' } })
    expect(d.tasks.assignee[0]).toMatchObject({ id: 't-2', from_name: 'Ayşe Yılmaz', to_name: 'Mehmet Demir' })
    expect(diffCounts(d)).toMatchObject({ 'shifts.added': 1, 'tasks.assignee': 1 })
  })

  it('vardiyasız iki şablonun farkı boş', () => {
    const t = base(null)
    const d = diffTemplates(t, t)
    expect(d.count).toBe(0)
  })
})
