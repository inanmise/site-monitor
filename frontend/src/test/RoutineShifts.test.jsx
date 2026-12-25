import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'

/**
 * Nöbet Rutinleri — vardiyalar ve görev ataması (N-C, 2026-12-24). Pinlenenler:
 *  - vardiyasız gün sayfasında vardiya kartı yok (bugünkü görünüm);
 *  - her vardiya: ad (sarar), saat, "Şu an" rozeti, sorumlu + kaynak, ilerleme, önceki vardiyanın devir notu;
 *  - "Vardiyayı ben devralıyorum" → `assign` gövdesi SHIFT kapsamı + `gün~vardiya` anahtarı + kendi kimliğim (`/people`);
 *  - vardiya devralması varsa "Devralmayı kaldır" → `clearAssignment(takım, 'SHIFT', anahtar)`;
 *  - devir notu yalnız `can_write_note` ile yazılır; yazılınca `saveShiftNote(takım, gün, vardiya, {note, note_version})`;
 *  - görev atama paneli: kişi seçilmeden "Ata" alan hatası; seçilen kişi; "Bugün kimseye atama" → `user_id: null`;
 *    "Şablondaki kişiye dön" yalnız gün atamasında → `reset: true`; kişi listesi okunamazsa söylenir.
 */
const toastMock = vi.hoisted(() => ({
  success: vi.fn(), error: vi.fn(), info: vi.fn(), warning: vi.fn(), action: vi.fn(), dismiss: vi.fn(),
}))
vi.mock('../components/ui/Toast.jsx', () => ({
  useToast: () => toastMock,
  ToastProvider: ({ children }) => children,
}))
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: { people: vi.fn(), assign: vi.fn(), clearAssignment: vi.fn(), saveShiftNote: vi.fn() },
  }),
}))

import { api } from '../api/client'
import ShiftsPanel from '../components/oncallroutine/ShiftsPanel.jsx'
import TaskAssignPanel from '../components/oncallroutine/TaskAssignPanel.jsx'
import { TR } from '../i18n/tr.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'
import { expectWraps } from './helpers/cardWrap.js'
import {
  ME, OTHER, TEAM_ID, THIRD, TODAY, YESTERDAY, buildDaySheet, buildPeople, buildResponsible, fail, ok,
} from './helpers/oncallRoutineFixtures.js'

const or = () => api.oncallRoutines
const tr = (k, ...a) => TR[k].replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const shiftEl = (id) => document.querySelector(`[data-slot="or-shift"][data-shift="${id}"]`)
const pick = (opt) => { fireEvent.mouseDown(opt); fireEvent.click(opt) }
const LONG_SHIFT = 'Akşam vardiyası — ödeme kanalları ve kart işlemleri izleme'

const note = (over = {}) => ({ note: '', note_version: 0, note_by_name: null, note_at: null, ...over })
function buildShifts() {
  return [
    {
      id: 'sabah', name: 'Sabah', start: '08:00', end: '16:00', crosses_midnight: false,
      responsible: buildResponsible({ source: 'SCHEDULE' }), current: true, total: 3, pending: 1,
      note: note(), can_write_note: true,
      previous_note: { note: 'Gece kuyrukta birikme oldu, sabah ilk iş kontrol edin.', note_version: 2,
        note_by_name: OTHER.name, note_at: '2026-11-25T20:10:00Z', shift_id: 'aksam', shift_name: LONG_SHIFT, day: YESTERDAY },
    },
    {
      id: 'aksam', name: LONG_SHIFT, start: '16:00', end: '00:30', crosses_midnight: true,
      responsible: buildResponsible({ user_id: OTHER.user_id, name: OTHER.name, is_me: false, source: 'TAKEOVER_SHIFT',
        assignment: { scope: 'SHIFT', key: `${TODAY}~aksam`, note: 'İzin nedeniyle', created_by_name: OTHER.name } }),
      current: false, total: 0, pending: 0, note: note({ note: 'Kartlı ödeme sorununu izleyin.', note_version: 1 }),
      can_write_note: false, previous_note: null,
    },
  ]
}

function renderPanel({ shifts = buildShifts(), member = true, canManage = false, sheetOver = {} } = {}) {
  const onChanged = vi.fn()
  const onNoteSaved = vi.fn()
  const sheet = buildDaySheet({ shifts, ...sheetOver })
  const utils = render(
    <ShiftsPanel teamId={TEAM_ID} sheet={sheet} member={member} canManage={canManage} onChanged={onChanged} onNoteSaved={onNoteSaved} />,
  )
  return { ...utils, onChanged, onNoteSaved }
}
const menuOf = (name) => pressMenuTrigger(screen.getByRole('button', { name: `${name} — ${TR['or.shift.menu']}` }))
const menuLabels = async () => (await screen.findAllByRole('menuitem')).map((m) => m.textContent)

beforeEach(() => {
  for (const fn of Object.values(or())) if (typeof fn?.mockReset === 'function') fn.mockReset()
  for (const fn of Object.values(toastMock)) fn.mockReset()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  or().people.mockImplementation(() => Promise.resolve(ok(buildPeople())))
})

describe('ShiftsPanel — görünüm', () => {
  it('vardiyasız gün: kart çizilmez', () => {
    renderPanel({ shifts: null })
    expect(slot('or-shifts')).toBeNull()
  })

  it('vardiyalar sırayla; ad sarar, saat, "Şu an", sorumlu + kaynak, ilerleme ve önceki vardiyanın notu', () => {
    renderPanel()
    const list = [...document.querySelectorAll('[data-slot="or-shift"]')].map((e) => e.dataset.shift)
    expect(list).toEqual(['sabah', 'aksam'])
    const sabah = shiftEl('sabah')
    expect(sabah.dataset.current).toBe('true')
    expect(slot('or-shift-now', sabah)).not.toBeNull()
    expect(slot('or-shift-time', sabah).textContent).toContain('08:00')
    expect(slot('or-shift-source', sabah).textContent).toBe(TR['or.resp.source.SCHEDULE'])
    expect(slot('or-shift-progress', sabah).textContent).toBe(tr('or.shift.progress', 2, 3))
    const prev = slot('or-shift-prev-note', sabah)
    expect(prev.textContent).toContain('Gece kuyrukta birikme oldu')
    expect(prev.textContent).toContain(OTHER.name)

    const aksam = shiftEl('aksam')
    expect(aksam.dataset.current).toBeUndefined()
    expect(aksam.dataset.source).toBe('TAKEOVER_SHIFT')
    expect(slot('or-shift-source', aksam).textContent).toBe(TR['or.resp.source.TAKEOVER_SHIFT'])
    expect(slot('or-shift-progress', aksam).textContent).toBe(TR['or.shift.noTasks'])
    expectWraps(slot('or-shift-name', aksam), 'uzun vardiya adı')
    expect(within(aksam).getByText('“İzin nedeniyle”')).toBeTruthy()
  })

  it('sorumlu yoksa "Sorumlu yok" + "Atanmamış"; asla boş ad', () => {
    const shifts = buildShifts()
    shifts[0].responsible = buildResponsible({ user_id: null, name: null, is_me: false, source: 'NONE' })
    renderPanel({ shifts })
    expect(slot('or-shift-responsible-none', shiftEl('sabah')).textContent).toBe(TR['or.shift.noResponsible'])
    expect(slot('or-shift-source', shiftEl('sabah')).textContent).toBe(TR['or.resp.source.NONE'])
  })
})

describe('ShiftsPanel — devralma', () => {
  it('üye, başkasının vardiyasını kendi devralır: SHIFT kapsamı + gün~vardiya anahtarı + kendi kimliğim', async () => {
    const { onChanged } = renderPanel()
    menuOf(LONG_SHIFT)
    // Yönetici değil, çizelge açık → "başkasına ver" yok; vardiya devralmasını yalnız yapan kaldırabilir (benim değil)
    expect(await menuLabels()).toEqual([TR['or.shift.takeSelf']])
    or().assign.mockResolvedValueOnce(ok({}))
    fireEvent.click(await screen.findByRole('menuitem', { name: TR['or.shift.takeSelf'] }))
    await waitFor(() => expect(or().assign).toHaveBeenCalledWith(TEAM_ID, {
      scope: 'SHIFT', key: `${TODAY}~aksam`, user_id: ME.user_id,
    }))
    expect(toastMock.success).toHaveBeenCalledWith(TR['or.shift.took'])
    expect(onChanged).toHaveBeenCalled()
  })

  it('kendi vardiyamda "devral" yok; yönetici başkasına verir ve vardiya devralmasını kaldırır', async () => {
    renderPanel({ canManage: true })
    menuOf('Sabah')
    expect(await menuLabels()).toEqual([TR['or.shift.assignOther']])
    fireEvent.keyDown(document.activeElement || document.body, { key: 'Escape' })
    await waitFor(() => expect(screen.queryAllByRole('menuitem')).toHaveLength(0))

    menuOf(LONG_SHIFT)
    expect(await menuLabels()).toEqual([TR['or.shift.takeSelf'], TR['or.shift.assignOther'], TR['or.shift.clear']])
    or().clearAssignment.mockResolvedValueOnce(ok({}))
    fireEvent.click(await screen.findByRole('menuitem', { name: TR['or.shift.clear'] }))
    await waitFor(() => expect(or().clearAssignment).toHaveBeenCalledWith(TEAM_ID, 'SHIFT', `${TODAY}~aksam`))
    expect(toastMock.success).toHaveBeenCalledWith(TR['or.shift.cleared'])
  })

  it('başkasına ver penceresi: seçilen kişi SHIFT kapsamında atanır', async () => {
    renderPanel({ canManage: true })
    menuOf('Sabah')
    fireEvent.click(await screen.findByRole('menuitem', { name: TR['or.shift.assignOther'] }))
    const dialog = () => slot('or-assign-dialog')
    await waitFor(() => expect(within(dialog()).getByRole('combobox')).toBeTruthy())
    fireEvent.mouseDown(within(dialog()).getByRole('combobox'))
    pick(screen.getByText(THIRD.name).closest('[role="option"]'))
    or().assign.mockResolvedValueOnce(ok({}))
    fireEvent.click(slot('or-assign-confirm'))
    await waitFor(() => expect(or().assign).toHaveBeenCalledWith(TEAM_ID, {
      scope: 'SHIFT', key: `${TODAY}~sabah`, user_id: THIRD.user_id,
    }))
    await waitFor(() => expect(dialog()).toBeNull())
  })

  it('düzenleyemeyen okuyucu (can_work yok): menü yok', () => {
    renderPanel({ sheetOver: { can_work: false } })
    expect(slot('or-shift-menu')).toBeNull()
  })

  it('sunucu reddi metni gösterilir', async () => {
    renderPanel()
    menuOf(LONG_SHIFT)
    or().assign.mockResolvedValueOnce(fail(403, 'ASSIGN_NOT_ALLOWED', { error: 'Bu vardiyayı devralamazsınız.' }))
    fireEvent.click(await screen.findByRole('menuitem', { name: TR['or.shift.takeSelf'] }))
    await waitFor(() => expect(toastMock.error).toHaveBeenCalled())
    expect(toastMock.error.mock.calls[0][0]).toContain('Bu vardiyayı devralamazsınız.')
  })
})

describe('ShiftsPanel — devir notu', () => {
  it('yazabilen sorumlu yazar; kaydet → saveShiftNote(takım, gün, vardiya, {note, note_version})', async () => {
    const { onNoteSaved } = renderPanel()
    const box = within(slot('or-shift-note', shiftEl('sabah'))).getByRole('textbox')
    or().saveShiftNote.mockResolvedValueOnce(ok({ note: 'Kuyruk normal.', note_version: 1, note_by_name: ME.name, note_at: '2026-11-26T12:00:00Z' }))
    fireEvent.change(box, { target: { value: 'Kuyruk normal.' } })
    fireEvent.blur(box)
    await waitFor(() => expect(or().saveShiftNote).toHaveBeenCalledWith(TEAM_ID, TODAY, 'sabah', { note: 'Kuyruk normal.', note_version: 0 }))
    await waitFor(() => expect(onNoteSaved).toHaveBeenCalledWith('sabah', expect.objectContaining({ note_version: 1 })))
  })

  it('yazamayan: not salt okunur; boş ve yazılamayan notta alan hiç çizilmez', () => {
    const shifts = buildShifts()
    const first = renderPanel({ shifts })
    const ro = within(slot('or-shift-note', shiftEl('aksam'))).getByRole('textbox')
    expect(ro.readOnly || ro.disabled).toBe(true)
    first.unmount()

    shifts[1].note = note()
    renderPanel({ shifts })
    expect(slot('or-shift-note', shiftEl('aksam'))).toBeNull()
  })
})

describe('TaskAssignPanel', () => {
  const baseItem = (over = {}) => ({ task_id: 't-dash', title: 'Alarm panosunu kontrol et', period_kind: 'DAY', period_key: TODAY, ...over })
  function renderAssign({ item = baseItem(), people = () => Promise.resolve(buildPeople()), result = { ok: true } } = {}) {
    const onAssign = vi.fn(() => Promise.resolve(result))
    const onClose = vi.fn()
    const loadPeople = vi.fn(people)
    render(<TaskAssignPanel item={item} loadPeople={loadPeople} onAssign={onAssign} onClose={onClose} />)
    return { onAssign, onClose, loadPeople }
  }

  it('kişi seçilmeden "Ata" alan hatası; seçilen kişi gider, panel kapanır', async () => {
    const { onAssign, onClose, loadPeople } = renderAssign()
    await waitFor(() => expect(within(slot('or-task-assign')).getByRole('combobox')).toBeTruthy())
    expect(loadPeople).toHaveBeenCalledTimes(1)
    fireEvent.click(slot('or-task-assign-save'))
    expect(slot('or-task-assign-error').textContent).toBe(TR['or.resp.pickPerson'])
    expect(onAssign).not.toHaveBeenCalled()
    // atanmamış görevde "kimseye atama" / "şablona dön" yok
    expect(slot('or-task-assign-nobody')).toBeNull()
    expect(slot('or-task-assign-reset')).toBeNull()

    fireEvent.mouseDown(within(slot('or-task-assign')).getByRole('combobox'))
    pick(screen.getByText(OTHER.name).closest('[role="option"]'))
    fireEvent.click(slot('or-task-assign-save'))
    await waitFor(() => expect(onAssign).toHaveBeenCalledWith(expect.objectContaining({ task_id: 't-dash' }), { user_id: OTHER.user_id }))
    await waitFor(() => expect(onClose).toHaveBeenCalled())
  })

  it('şablondan atanmış görev: "Bugün kimseye atama" → user_id null; "şablona dön" yalnız gün atamasında', async () => {
    const { onAssign } = renderAssign({ item: baseItem({ assignee: { user_id: OTHER.user_id, name: OTHER.name, source: 'template' } }) })
    await waitFor(() => expect(slot('or-task-assign-nobody')).not.toBeNull())
    expect(slot('or-task-assign-reset')).toBeNull()
    fireEvent.click(slot('or-task-assign-nobody'))
    await waitFor(() => expect(onAssign).toHaveBeenCalledWith(expect.anything(), { user_id: null }))
  })

  it('gün içinde değiştirilmiş (ya da bastırılmış) atama: "Şablondaki kişiye dön" → reset', async () => {
    const { onAssign } = renderAssign({ item: baseItem({ assignee: null, assignee_cleared: true }) })
    await waitFor(() => expect(slot('or-task-assign-reset')).not.toBeNull())
    fireEvent.click(slot('or-task-assign-reset'))
    await waitFor(() => expect(onAssign).toHaveBeenCalledWith(expect.anything(), { reset: true }))
  })

  it('sunucunun küçük harfli gün kaynağı (`source: "day"`) "Şablondaki kişiye dön"ü açar', async () => {
    renderAssign({ item: baseItem({ assignee: { user_id: OTHER.user_id, name: OTHER.name, source: 'day' } }) })
    await waitFor(() => expect(slot('or-task-assign-reset')).not.toBeNull())
  })

  it('sunucu alan hatası panelde kalır; kişi listesi okunamazsa söylenir (asla "kimse yok")', async () => {
    const { onAssign, onClose } = renderAssign({ result: { fieldError: 'Bu kişi takımın etkin üyesi değil.' } })
    await waitFor(() => expect(within(slot('or-task-assign')).getByRole('combobox')).toBeTruthy())
    fireEvent.mouseDown(within(slot('or-task-assign')).getByRole('combobox'))
    pick(screen.getByText(THIRD.name).closest('[role="option"]'))
    fireEvent.click(slot('or-task-assign-save'))
    await waitFor(() => expect(slot('or-task-assign-error')?.textContent).toBe('Bu kişi takımın etkin üyesi değil.'))
    expect(onAssign).toHaveBeenCalled()
    expect(onClose).not.toHaveBeenCalled()
  })

  it('kişi listesi okunamadı', async () => {
    renderAssign({ people: () => Promise.reject(Object.assign(new Error('x'), { res: null })) })
    await waitFor(() => expect(slot('or-task-assign-failed')).not.toBeNull())
    expect(slot('or-task-assign-empty')).toBeNull()
    expect(slot('or-task-assign-save').disabled).toBe(true)
  })
})
