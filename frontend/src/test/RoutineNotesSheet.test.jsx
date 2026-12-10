import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useState } from 'react'
import { render, screen, fireEvent, waitFor, act } from './test-utils.jsx'

/**
 * Nöbet Rutinleri — "Sorunlar ve notlar" paneli (2026-12-10). Pinlenenler:
 *  - açılınca seçili gün okunur; "Son 7 gün" from = gün − 6; gün grupları yeniden eskiye, iş günü olmayan gün nedenini
 *    söyler; açılan / çözülen / daha önce açılıp hâlâ açık sorunlar ayrı; gün notu, görev notu, atlama gerekçesi, devir notu;
 *  - arama Türkçe katlamayla (İ / ı) süzer; eşleşme yoksa "eşleşen yok";
 *  - okunamazsa hata + yeniden dene (asla "kayıt yok"); eski sunucu "bu sürümde yok"; geç yanıt düşer;
 *  - "Sorun kartına git" paneli kapatır ve kimliği bildirir; küçük görsel büyütme penceresini açar.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: {
      notes: vi.fn(),
      problemImageUrl: (id, imageId) => `/api/oncall-routines/problems/${id}/images/${imageId}`,
    },
  }),
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { TR } from '../i18n/tr.js'
import RoutineNotesSheet from '../components/oncallroutine/RoutineNotesSheet.jsx'
import { buildNotesView, notesBadgeCount, notesRange, notesUnsupported } from '../components/oncallroutine/routineNotesModel.js'

const tr = (k, ...a) => TR[k].replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const $ = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const $$ = (name, root = document) => [...root.querySelectorAll(`[data-slot="${name}"]`)]
const ok = (data) => ({ success: true, status: 200, data })
const notes = () => api.oncallRoutines.notes

function day(date, extra = {}) {
  return { date, workday: true, non_workday_reason: null, holiday_name: null, deleted_span: false, day_note: null, status: 'OPEN', items: [], ...extra }
}
function prob(extra = {}) {
  return {
    id: 7, day: '2026-11-26', task_title: 'Altyapı panolarını kontrol et', section_title: 'Gün başlangıcı', severity: 'HIGH',
    status: 'OPEN', note: 'Kuyruk birikiyor', resolution_note: null, created_by_name: 'Ayşe Yılmaz', created_at: '2026-11-26T07:00:00Z',
    assignee_name: 'Mehmet Demir', resolved_by_name: null, resolved_at: null, resolved_day: null, image_count: 1, image_ids: [91], ...extra,
  }
}
const DAY_RESP = {
  team_id: 12, from: '2026-11-26', to: '2026-11-26', today: '2026-11-26',
  days: [day('2026-11-26', {
    day_note: { text: 'İnceleme yapıldı', by_name: 'Ayşe Yılmaz', at: '2026-11-26T08:00:00Z' },
    items: [
      { task_id: 't-a', title: 'Hata panosu', section_title: 'Sabah', period_kind: 'DAY', state: 'SKIPPED', note: null,
        skip_reason: 'Bakım penceresi nedeniyle kapalı', state_by_name: 'Mehmet Demir', state_at: '2026-11-26T09:00:00Z' },
      { task_id: 't-b', title: 'Kuyruklar', section_title: 'Sabah', period_kind: 'DAY', state: 'DONE', note: 'ISTANBUL kuyruğu temiz',
        note_by_name: 'Ayşe Yılmaz', note_at: '2026-11-26T09:30:00Z', skip_reason: null },
    ],
  })],
  problems: [
    prob(),
    prob({ id: 8, day: '2026-11-20', status: 'RESOLVED', resolved_day: '2026-11-26', resolved_by_name: 'Ayşe Yılmaz', note: 'Disk doldu', image_count: 0, image_ids: [] }),
    prob({ id: 9, day: '2026-11-10', note: 'Eski açık sorun', image_count: 0, image_ids: [] }),
  ],
  handovers: [{ period_key: '2026-11-23', period_start: '2026-11-23T06:00:00Z', period_end: '2026-11-30T06:00:00Z',
    note: 'Sertifika yenilemesi sürüyor', note_by_name: 'Ayşe Yılmaz', note_at: '2026-11-25T15:00:00Z' }],
  items_truncated: false, problems_truncated: false,
}

beforeEach(() => {
  notes().mockReset()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
})

describe('routineNotesModel', () => {
  it('aralık: gün ya da son 7 gün', () => {
    expect(notesRange('2026-11-26', 'day')).toEqual({ from: '2026-11-26', to: '2026-11-26' })
    expect(notesRange('2026-11-26', 'week')).toEqual({ from: '2026-11-20', to: '2026-11-26' })
    expect(notesRange(null, 'day')).toBeNull()
  })
  it('düğme sayısı: gün notu + not ya da atlama gerekçesi olan görevler + açık sorunlar', () => {
    const sheet = {
      day: { note: 'x' }, open_problems_total: 2,
      groups: [{ sections: [{ items: [{ note: 'a' }, { state: 'SKIPPED', skip_reason: 'b' }, { note: '  ' }, { removed: true, note: 'c' }] }] }],
    }
    expect(notesBadgeCount(sheet)).toBe(5)
    expect(notesBadgeCount(null)).toBeNull()
  })
  it('görünüm: açılan / çözülen / önceden açık ayrımı; arama Türkçe katlar', () => {
    const v = buildNotesView(DAY_RESP)
    expect(v.days[0].opened.map((p) => p.id)).toEqual([7])
    expect(v.days[0].resolved.map((p) => p.id)).toEqual([8])
    expect(v.openBefore.map((p) => p.id)).toEqual([9])
    expect(v.total).toBe(1 + 2 + 2 + 1 + 1)
    const q = buildNotesView(DAY_RESP, 'istanbul')
    expect(q.days[0].items.map((i) => i.task_id)).toEqual(['t-b'])
    expect(q.total).toBe(1)
    expect(buildNotesView({ nope: 1 })).toBeNull()
  })
  it('eski sunucu: 405 ya da takım dışı 404', () => {
    expect(notesUnsupported({ success: false, status: 405 })).toBe(true)
    expect(notesUnsupported({ success: false, status: 404, code: 'NOT_FOUND' })).toBe(true)
    expect(notesUnsupported({ success: false, status: 404, code: 'TEAM_NOT_FOUND' })).toBe(false)
    expect(notesUnsupported({ success: false, status: 500 })).toBe(false)
  })
})

function renderSheet(props = {}) {
  const h = { onOpenChange: vi.fn(), onGoToProblem: vi.fn() }
  const utils = render(<RoutineNotesSheet open teamId={12} date="2026-11-26" {...h} {...props} />)
  return { ...utils, ...h }
}

describe('RoutineNotesSheet', () => {
  it('seçili gün okunur; bölümler doğru yerde; "Son 7 gün" aralığı genişletir', async () => {
    notes().mockResolvedValueOnce(ok(DAY_RESP))
    renderSheet()
    await waitFor(() => expect($('or-notes-list')).not.toBeNull())
    expect(notes()).toHaveBeenCalledWith(12, expect.objectContaining({ from: '2026-11-26', to: '2026-11-26' }))
    expect($('or-notes-day-note').textContent).toContain('İnceleme yapıldı')
    expect($('or-notes-skip').textContent).toContain('Bakım penceresi nedeniyle kapalı')
    expect($('or-notes-task-note').textContent).toContain('ISTANBUL kuyruğu temiz')
    expect($('or-notes-handover').textContent).toContain('Sertifika yenilemesi sürüyor')
    const dayEl = $('or-notes-day')
    expect($$('or-notes-problem', dayEl).map((el) => el.dataset.kind)).toEqual(['opened', 'resolved'])
    expect($('or-notes-open-before').textContent).toContain('Eski açık sorun')
    expect($('or-notes-open-before').textContent).toContain(tr('or.notes.stillOpen', 1))

    notes().mockResolvedValueOnce(ok({ ...DAY_RESP, from: '2026-11-20', days: [
      ...DAY_RESP.days,
      day('2026-11-22', { workday: false, non_workday_reason: 'WEEKEND' }),
      day('2026-11-21', { workday: false, non_workday_reason: 'HOLIDAY', holiday_name: 'Deneme Bayramı' }),
      day('2026-11-23'),
    ] }))
    fireEvent.click(screen.getByRole('button', { name: tr('or.notes.rangeWeek', 7) }))
    await waitFor(() => expect($$('or-notes-day')).toHaveLength(4))
    expect(notes()).toHaveBeenLastCalledWith(12, expect.objectContaining({ from: '2026-11-20', to: '2026-11-26' }))
    const offs = $$('or-notes-offday').map((el) => el.textContent)
    expect(offs).toContain(TR['or.notes.notWorkday'])
    expect(offs).toContain(tr('or.notes.holiday', 'Deneme Bayramı'))
    expect($('or-notes-day-empty')).not.toBeNull()
  })

  it('arama Türkçe katlar; eşleşme yoksa "eşleşen yok"', async () => {
    notes().mockResolvedValueOnce(ok(DAY_RESP))
    renderSheet()
    await waitFor(() => expect($('or-notes-list')).not.toBeNull())
    fireEvent.change($('or-notes-search'), { target: { value: 'istanbul' } })
    expect($$('or-notes-task-note')).toHaveLength(1)
    expect($('or-notes-skip')).toBeNull()
    expect($('or-notes-day-note')).toBeNull()
    fireEvent.change($('or-notes-search'), { target: { value: 'hiçbiryerdeyok' } })
    expect($('or-notes-empty').textContent).toBe(TR['or.notes.noMatch'])
  })

  it('boş gün: anlamlı boş durum (kayıt yok), okunamadı DEĞİL', async () => {
    notes().mockResolvedValueOnce(ok({ ...DAY_RESP, days: [day('2026-11-26')], problems: [], handovers: [] }))
    renderSheet()
    await waitFor(() => expect($('or-notes-empty')).not.toBeNull())
    expect($('or-notes-empty').textContent).toBe(TR['or.notes.emptyDay'])
    expect($('or-notes-failed')).toBeNull()
  })

  it('okunamazsa hata + yeniden dene (asla "kayıt yok"); eski sunucu "bu sürümde yok"', async () => {
    notes().mockResolvedValueOnce({ success: false, status: 500, code: 'INTERNAL_ERROR' })
    const first = renderSheet()
    await waitFor(() => expect($('or-notes-failed')).not.toBeNull())
    expect($('or-notes-empty')).toBeNull()
    notes().mockResolvedValueOnce(ok(DAY_RESP))
    await act(async () => { fireEvent.click($('or-notes-retry')) })
    await waitFor(() => expect($('or-notes-list')).not.toBeNull())
    expect($('or-notes-failed')).toBeNull()
    first.unmount()
    notes().mockResolvedValueOnce({ success: false, status: 404, code: 'NOT_FOUND' })
    renderSheet()
    await waitFor(() => expect($('or-notes-old')).not.toBeNull())
  })

  it('geç yanıt düşer: aralık değişince eski okumanın sonucu yazılmaz', async () => {
    let resolveFirst
    notes().mockReturnValueOnce(new Promise((r) => { resolveFirst = r }))
    notes().mockResolvedValueOnce(ok({ ...DAY_RESP, from: '2026-11-20', days: [day('2026-11-26'), day('2026-11-25')], problems: [], handovers: [] }))
    renderSheet()
    fireEvent.click(screen.getByRole('button', { name: tr('or.notes.rangeWeek', 7) }))
    await waitFor(() => expect($$('or-notes-day')).toHaveLength(2))
    await act(async () => { resolveFirst(ok(DAY_RESP)) })
    expect($$('or-notes-day')).toHaveLength(2)
    expect($('or-notes-day-note')).toBeNull()
  })

  it('"Sorun kartına git" paneli kapatır ve kimliği bildirir; küçük görsel büyütme penceresini açar', async () => {
    notes().mockResolvedValue(ok(DAY_RESP))
    function Host({ onGo }) {
      const [open, setOpen] = useState(true)
      return <RoutineNotesSheet open={open} onOpenChange={setOpen} teamId={12} date="2026-11-26" onGoToProblem={onGo} />
    }
    const onGo = vi.fn()
    render(<Host onGo={onGo} />)
    await waitFor(() => expect($('or-notes-list')).not.toBeNull())
    fireEvent.click($('or-notes-thumb'))
    expect(await screen.findByRole('dialog', { name: new RegExp(tr('or.notes.imageLabel', 1)) })).toBeTruthy()
    fireEvent.keyDown(document.activeElement || document.body, { key: 'Escape' })
    await waitFor(() => expect(screen.queryByRole('dialog', { name: new RegExp(tr('or.notes.imageLabel', 1)) })).toBeNull())
    fireEvent.click($('or-notes-go', document.querySelector('[data-slot="or-notes-problem"][data-id="7"]')))
    await waitFor(() => expect(onGo).toHaveBeenCalledWith(7))
    expect($('or-notes-sheet')).toBeNull()
  })
})
