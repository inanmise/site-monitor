import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: {
      template: vi.fn(), saveSettings: vi.fn(), deleteRoutine: vi.fn(), restoreRoutine: vi.fn(), startFresh: vi.fn(),
    },
    admin: { oncallRoutines: { deleted: vi.fn() } },
  }),
}))

import { api } from '../api/client'
import { TR } from '../i18n/tr.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { resetUnsavedWorkForTests } from '../utils/unsavedWork.js'
import RoutineDeletedBanner, { deletedLine } from '../components/oncallroutine/RoutineDeletedBanner.jsx'
import RoutineTeamSettings from '../components/oncallroutine/RoutineTeamSettings.jsx'
import OnCallRoutineDeletedList, { deletedByText } from '../components/admin/OnCallRoutineDeletedList.jsx'
import {
  DAY_STATUSES, DAY_WRITE_LOCKS, ERROR_CODES, EVENT_KINDS, dayStatusTone, deletionState, dayWritable,
} from '../components/oncallroutine/routineModel.js'
import { SAVE_SOURCES } from '../components/oncallroutine/templateEditorModel.js'
import { summarizeDays } from '../components/oncallroutine/HistoryView.jsx'
import { statusSwatch } from '../components/oncallroutine/RoutineHeatmap.jsx'
import { deletedRows, overviewRows, routineState, todayCode } from '../components/admin/onCallRoutineSettingsModel.js'
import { statusCode, teamTone } from '../components/mydash/oncallRoutineModel.js'

/**
 * Nöbet rutini yumuşak silme (2026-12-02) — ön yüz.
 *  - Model: `deleted` alanı nesne = silindi, null = silinmemiş, alan YOK = bilinmiyor (asla "silinmemiş" kesinliği değil);
 *    gün durumu `DELETED` gri (asla yeşil), iş günü sayılmaz; yazma kilidi `DELETED`.
 *  - Sayfa bandı: yönetici (`can_restore`) "Geri getir" (ilk) + "Sıfırdan başla" (onaylı) görür; üye yalnız bilgi.
 *    Sonucu belirsiz istek "oldu" denmez, sayfa yeniden okunur.
 *  - Ayarlar → "Rutini sil": yalnız sunucu `can_delete: true` derse; silinmiş rutinde yok; kaydedilmemiş ayar varken kapalı;
 *    onay penceresi ne durup ne korunduğunu söyler.
 *  - Ayarlar → Platform → "Silinen rutinler": okunamazsa "okunamadı" (asla "yok"), eski sunucu "bu sürümde yok".
 */
const tr = (k, ...a) => TR[k].replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const $ = (slot, root = document) => root.querySelector(`[data-slot="${slot}"]`)
const $$ = (slot, root = document) => [...root.querySelectorAll(`[data-slot="${slot}"]`)]
/** Gerçek uzunlukta AD adı — kırpılmadan sarmalı. */
const MANAGER = 'Mehmet Can Öztürk (Dijital Kanallar / Uygulama Destek Müdür Yardımcısı)'
const TEAM = 'Altyapı ve Ağ Operasyon Ekibi (Merkez — Gece Vardiyası)'
const DELETED = { at: '2026-12-01T07:30:00Z', by_name: MANAGER, can_restore: true }

async function confirmTop() {
  const box = await waitFor(() => { const c = $('alert-dialog-content'); expect(c).not.toBeNull(); return c })
  const btns = within(box).getAllByRole('button')
  fireEvent.click(btns.at(-1))
}
async function cancelTop() {
  const box = await waitFor(() => { const c = $('alert-dialog-content'); expect(c).not.toBeNull(); return c })
  fireEvent.click(within(box).getAllByRole('button')[0])
}

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  resetUnsavedWorkForTests()
})
afterEach(() => resetUnsavedWorkForTests())

describe('model', () => {
  it('silinme durumu: nesne = silindi, null = silinmemiş, alan yok = bilinmiyor', () => {
    expect(deletionState({ deleted: DELETED })).toEqual({ known: true, deleted: true, at: DELETED.at, byName: MANAGER, canRestore: true })
    expect(deletionState({ deleted: null })).toMatchObject({ known: true, deleted: false })
    expect(deletionState({})).toMatchObject({ known: false, deleted: false, canRestore: false })
    expect(deletionState(null)).toMatchObject({ known: false })
    // can_restore yalnız açık true
    expect(deletionState({ deleted: { at: 'x', can_restore: 'yes' } }).canRestore).toBe(false)
    expect(deletionState({ deleted: { by_name: '   ' } }).byName).toBeNull()
  })

  it('kodlar listelerde; gün durumu DELETED gri, iş günü sayılmaz, yazma kilidi', () => {
    expect(DAY_STATUSES).toContain('DELETED')
    expect(ERROR_CODES).toEqual(expect.arrayContaining(['ROUTINE_DELETED', 'ROUTINE_NOT_DELETED']))
    expect(EVENT_KINDS).toEqual(expect.arrayContaining(['ROUTINE_DELETE', 'ROUTINE_RESTORE', 'ROUTINE_START_FRESH']))
    expect(SAVE_SOURCES).toContain('FRESH')
    expect(DAY_WRITE_LOCKS).toContain('DELETED')
    expect(dayStatusTone('DELETED')).toBe('muted')
    expect(dayWritable({ can_work: true, editable: true, locked_reason: 'DELETED' })).toBe(false)
    expect(statusSwatch('DELETED').className).toBe('bg-muted')
    const s = summarizeDays([
      { date: '2026-11-23', workday: true, status: 'MISSED' },
      { date: '2026-11-24', workday: true, status: 'DELETED' },
      { date: '2026-11-25', workday: true, status: 'COMPLETED' },
    ], { today: '2026-11-26' })
    expect(s.workdays).toBe(2)
    expect(s.MISSED).toBe(1)
  })

  it('yönetici özeti ve Kişisel Panom: silinmiş rutin "Silindi", bugünü gri', () => {
    expect(routineState({ configured: true, enabled: false, deleted: DELETED })).toBe('deleted')
    expect(routineState({ configured: true, enabled: false, deleted: null })).toBe('paused')
    expect(routineState({ configured: true, enabled: false })).toBe('paused')   // eski sunucu
    expect(todayCode({ today_status: 'DELETED' })).toBe('DELETED')
    const [row] = overviewRows([{ team_id: 1, configured: true, enabled: false, deleted: DELETED, today_status: 'DELETED' }])
    expect(row.state).toBe('deleted')
    expect(row.todayTone).toBe('muted')
    expect(statusCode({ status: 'DELETED', workday: true })).toBe('DELETED')
    expect(teamTone({ status: 'DELETED', workday: true, pending: 4, overdue: 2 })).toBe('muted')
  })

  it('silinen satırlar: geçersiz satır düşer, dizi değilse null (okunamadı)', () => {
    expect(deletedRows(null)).toBeNull()
    expect(deletedRows({ items: [] })).toBeNull()
    const rows = deletedRows([
      { team_id: 7, team_name: TEAM, deleted_at: '2026-12-01T07:30:00Z', deleted_by_name: MANAGER, tasks_active: 9,
        template_version: 4, module_visible: true, can_restore: true },
      { team_name: 'kimliksiz' },
      null,
    ])
    expect(rows).toEqual([{ id: 7, name: TEAM, at: '2026-12-01T07:30:00Z', by: MANAGER, tasks: 9, version: 4, moduleVisible: true, canRestore: true }])
  })

  it('silinme cümlesi: kim + ne zaman İstanbul saatiyle; eksik kısım atlanır, asla "undefined"', () => {
    const t = (k, ...a) => tr(k, ...a)
    expect(deletedLine(t, DELETED)).toBe(tr('or.del.bannerBy', MANAGER, '01.12.2026 10:30'))
    expect(deletedLine(t, { at: '2026-12-01T07:30:00Z' })).toBe(tr('or.del.bannerAt', '01.12.2026 10:30'))
    expect(deletedLine(t, {})).toBe(TR['or.del.bannerPlain'])
    expect(deletedByText(t, { by: MANAGER, at: '2026-12-01T07:30:00Z' })).toBe(tr('or.adm.del.by', MANAGER, '01.12.2026 10:30'))
    expect(deletedByText(t, { by: MANAGER })).toBe(TR['or.adm.del.unknownWhen'])
  })
})

describe('sayfa bandı', () => {
  const mount = (props = {}) => render(
    <RoutineDeletedBanner teamId={10} teamName={TEAM} deleted={DELETED} onChanged={vi.fn()} onStartedFresh={vi.fn()} {...props} />)

  it('yönetici: kim / ne zaman + ne korunur; önce "Geri getir", sonra "Sıfırdan başla"', () => {
    mount()
    expect($('or-deleted').dataset.canRestore).toBe('true')
    expect($('or-deleted-by').textContent).toBe(tr('or.del.bannerBy', MANAGER, '01.12.2026 10:30'))
    expect(screen.getByText(TR['or.del.bannerBody'])).toBeInTheDocument()
    const buttons = within($('or-deleted')).getAllByRole('button')
    expect(buttons.map((b) => b.dataset.slot)).toEqual(['or-deleted-restore', 'or-deleted-fresh', 'or-deleted-purge'])
    expect($('or-deleted-ask')).toBeNull()
  })

  it('üye (can_restore yok): düğme yok, "takım yöneticiniz geri getirebilir"', () => {
    mount({ deleted: { ...DELETED, can_restore: false } })
    expect($('or-deleted-restore')).toBeNull()
    expect($('or-deleted-fresh')).toBeNull()
    expect($('or-deleted-purge')).toBeNull()
    expect($('or-deleted-ask').textContent).toBe(TR['or.del.askManager'])
  })

  it('silinmemiş (null) → hiçbir şey çizilmez', () => {
    const { container } = mount({ deleted: null })
    expect(container.querySelector('[data-slot="or-deleted"]')).toBeNull()
  })

  it('geri getir: API çağrılır, başarı bildirimi, sayfa yeniden okunur', async () => {
    api.oncallRoutines.restoreRoutine.mockResolvedValue({ success: true, data: { changed: true, deleted: false } })
    const onChanged = vi.fn()
    mount({ onChanged })
    fireEvent.click($('or-deleted-restore'))
    await waitFor(() => expect(onChanged).toHaveBeenCalledTimes(1))
    expect(api.oncallRoutines.restoreRoutine).toHaveBeenCalledWith(10)
    expect(await screen.findByText(TR['or.del.restored'])).toBeInTheDocument()
  })

  it('iki kez hızlı tıklama tek istek gönderir', async () => {
    let release
    api.oncallRoutines.restoreRoutine.mockImplementation(() => new Promise((r) => { release = r }))
    mount()
    fireEvent.click($('or-deleted-restore'))
    fireEvent.click($('or-deleted-restore'))
    expect(api.oncallRoutines.restoreRoutine).toHaveBeenCalledTimes(1)
    expect($('or-deleted-restore')).toBeDisabled()
    release({ success: true, data: { changed: true } })
    await waitFor(() => expect($('or-deleted-restore')).not.toBeDisabled())
  })

  it('zaten geri getirilmiş (changed:false ya da ROUTINE_NOT_DELETED) → bilgi + yeniden oku', async () => {
    api.oncallRoutines.restoreRoutine.mockResolvedValueOnce({ success: false, status: 409, code: 'ROUTINE_NOT_DELETED' })
    const onChanged = vi.fn()
    mount({ onChanged })
    fireEvent.click($('or-deleted-restore'))
    await waitFor(() => expect(onChanged).toHaveBeenCalled())
    expect(await screen.findByText(TR['or.del.alreadyRestored'])).toBeInTheDocument()
  })

  it('sonucu belirsiz (ağ / zaman aşımı) → "oldu" denmez; sonuç bilinmiyor + yeniden oku', async () => {
    api.oncallRoutines.restoreRoutine.mockResolvedValue({ success: false, status: 0, code: 'NETWORK_ERROR' })
    const onChanged = vi.fn()
    mount({ onChanged })
    fireEvent.click($('or-deleted-restore'))
    await waitFor(() => expect(onChanged).toHaveBeenCalled())
    expect(await screen.findByText(TR['or.del.unsure'])).toBeInTheDocument()
    expect(screen.queryByText(TR['or.del.restored'])).toBeNull()
  })

  it('yetki hatası (403) → sunucunun metni, yeniden okuma yok', async () => {
    api.oncallRoutines.restoreRoutine.mockResolvedValue({ success: false, status: 403, code: 'FORBIDDEN', error: 'Yetkiniz yok.' })
    const onChanged = vi.fn()
    mount({ onChanged })
    fireEvent.click($('or-deleted-restore'))
    expect(await screen.findByText('Yetkiniz yok.')).toBeInTheDocument()
    expect(onChanged).not.toHaveBeenCalled()
  })

  it('sıfırdan başla önce sorar (eski şablon geçmişte kalır, ayarlar korunur); vazgeçince istek yok', async () => {
    mount()
    fireEvent.click($('or-deleted-fresh'))
    expect(await screen.findByText(TR['or.del.freshPoint1'])).toBeInTheDocument()
    expect(screen.getByText(TR['or.del.freshPoint2'])).toBeInTheDocument()
    await cancelTop()
    await waitFor(() => expect($('alert-dialog-content')).toBeNull())
    expect(api.oncallRoutines.startFresh).not.toHaveBeenCalled()
  })

  it('sıfırdan başla onaylanınca API çağrılır, şablon görünümüne geçilir', async () => {
    api.oncallRoutines.startFresh.mockResolvedValue({ success: true, data: { changed: true, template_version: 5 } })
    const onChanged = vi.fn()
    const onStartedFresh = vi.fn()
    mount({ onChanged, onStartedFresh })
    fireEvent.click($('or-deleted-fresh'))
    await confirmTop()
    await waitFor(() => expect(onStartedFresh).toHaveBeenCalledTimes(1))
    expect(api.oncallRoutines.startFresh).toHaveBeenCalledWith(10)
    expect(onChanged).toHaveBeenCalledTimes(1)
  })
})

const SETTINGS = {
  enabled: true, workdays: [1, 2, 3, 4, 5], skip_holidays: true, day_start: '09:00',
  reminders: { enabled: true, times: ['16:30', '17:30'], section_deadlines: true, due_morning: true },
  completion_notice: { enabled: true, mail: true, push: true },
  handover_notice: { enabled: true, mail: true, push: true },
}
const templateRes = (extra = {}) => ({
  success: true,
  data: {
    configured: true, template: null, template_version: 4, settings: JSON.parse(JSON.stringify(SETTINGS)), settings_version: 3,
    can_edit_template: true, deleted: null, can_delete: true, ...extra,
  },
})

describe('ayarlar → rutini sil', () => {
  async function mountSettings(res = templateRes(), props = {}) {
    api.oncallRoutines.template.mockResolvedValue(res)
    const onDeleted = vi.fn()
    render(<RoutineTeamSettings teamId={10} teamName={TEAM} canEdit onDeleted={onDeleted} {...props} />)
    await waitFor(() => expect($('or-settings')).not.toBeNull())
    return onDeleted
  }

  it('yalnız sunucu can_delete:true dediğinde görünür', async () => {
    await mountSettings()
    expect($('or-set-danger')).not.toBeNull()
    expect($('or-set-delete')).not.toBeDisabled()
  })

  it.each([
    ['can_delete false', { can_delete: false }],
    ['can_delete yok (eski sunucu)', { can_delete: undefined }],
    ['rutin silinmiş', { deleted: DELETED }],
    ['hiç şablon kaydedilmemiş', { template_version: 0 }],
  ])('%s → düğme yok', async (_n, extra) => {
    await mountSettings(templateRes(extra))
    expect($('or-set-danger')).toBeNull()
  })

  it('onay penceresi ne durduğunu, neyin korunduğunu ve geri getirmeyi söyler; vazgeçince istek yok', async () => {
    await mountSettings()
    fireEvent.click($('or-set-delete'))
    expect(await screen.findByText(tr('or.del.confirmBody', TEAM))).toBeInTheDocument()
    expect(screen.getByText(TR['or.del.confirmStops'])).toBeInTheDocument()
    expect(screen.getByText(TR['or.del.confirmKeeps'])).toBeInTheDocument()
    expect(screen.getByText(TR['or.del.confirmRestore'])).toBeInTheDocument()
    await cancelTop()
    await waitFor(() => expect($('alert-dialog-content')).toBeNull())
    expect(api.oncallRoutines.deleteRoutine).not.toHaveBeenCalled()
  })

  it('onaylanınca silinir, sayfa bilgilendirilir', async () => {
    api.oncallRoutines.deleteRoutine.mockResolvedValue({ success: true, data: { changed: true, deleted: true } })
    const onDeleted = await mountSettings()
    fireEvent.click($('or-set-delete'))
    await confirmTop()
    await waitFor(() => expect(onDeleted).toHaveBeenCalledTimes(1))
    expect(api.oncallRoutines.deleteRoutine).toHaveBeenCalledWith(10)
    expect(await screen.findByText(TR['or.del.deleted'])).toBeInTheDocument()
  })

  it('kaydedilmemiş ayar varken düğme kapalı ve neden yazılı', async () => {
    await mountSettings()
    fireEvent.click($$('or-set-workday')[5].querySelector('button'))
    await waitFor(() => expect($('or-set-delete')).toBeDisabled())
    expect($('or-set-danger-hint').textContent).toBe(TR['or.del.saveFirst'])
  })

  it('sunucu reddi (ROUTINE_NOT_CONFIGURED) → hata metni, sayfa bilgilendirilmez', async () => {
    api.oncallRoutines.deleteRoutine.mockResolvedValue({ success: false, status: 409, code: 'ROUTINE_NOT_CONFIGURED' })
    const onDeleted = await mountSettings()
    fireEvent.click($('or-set-delete'))
    await confirmTop()
    expect(await screen.findByText(TR['or.err.ROUTINE_NOT_CONFIGURED'])).toBeInTheDocument()
    expect(onDeleted).not.toHaveBeenCalled()
  })

  it('sonucu belirsiz → "sonuç bilinmiyor" + yeniden oku (asla "silindi" denmez)', async () => {
    api.oncallRoutines.deleteRoutine.mockResolvedValue({ success: false, status: 504 })
    const onDeleted = await mountSettings()
    fireEvent.click($('or-set-delete'))
    await confirmTop()
    await waitFor(() => expect(onDeleted).toHaveBeenCalled())
    expect(await screen.findByText(TR['or.del.unsure'])).toBeInTheDocument()
    expect(screen.queryByText(TR['or.del.deleted'])).toBeNull()
  })
})

describe('Ayarlar → Platform → Silinen rutinler', () => {
  const ROWS = [
    { team_id: 7, team_name: TEAM, deleted_at: '2026-12-01T07:30:00Z', deleted_by_name: MANAGER, tasks_active: 9,
      template_version: 4, module_visible: true, can_restore: true },
    { team_id: 8, team_name: 'Dijital Kanallar', deleted_at: '2026-11-28T06:00:00Z', deleted_by_name: null, tasks_active: 1,
      template_version: 2, module_visible: false, can_restore: false },
  ]

  it('satırlar: ad sarar, kim / ne zaman, görev sayısı (tekil), modül kapalı rozeti, geri getir yalnız can_restore', async () => {
    api.admin.oncallRoutines.deleted.mockResolvedValue({ success: true, data: ROWS })
    render(<OnCallRoutineDeletedList />)
    await waitFor(() => expect($$('ors-deleted-row')).toHaveLength(2))
    const [a, b] = $$('ors-deleted-row')
    expect($('ors-deleted-name', a).textContent).toBe(TEAM)
    expect($('ors-deleted-name', a).className).toContain('[overflow-wrap:anywhere]')
    expect($('ors-deleted-by', a).textContent).toBe(tr('or.adm.del.by', MANAGER, '01.12.2026 10:30'))
    expect(a.textContent).toContain(tr('or.adm.del.tasks', 9))
    expect(b.textContent).toContain(tr('or.adm.del.tasks.one', 1))
    expect($('ors-deleted-restore', a)).not.toBeNull()
    expect($('ors-deleted-restore', b)).toBeNull()
    expect($('ors-deleted-hidden', b)).not.toBeNull()
  })

  it('geri getir: API + liste yeniden okunur + üst bileşen haberdar', async () => {
    api.admin.oncallRoutines.deleted.mockResolvedValueOnce({ success: true, data: ROWS })
      .mockResolvedValueOnce({ success: true, data: [ROWS[1]] })
    api.oncallRoutines.restoreRoutine.mockResolvedValue({ success: true, data: { changed: true } })
    const onRestored = vi.fn()
    render(<OnCallRoutineDeletedList onRestored={onRestored} />)
    await waitFor(() => expect($('ors-deleted-restore')).not.toBeNull())
    fireEvent.click($('ors-deleted-restore'))
    await waitFor(() => expect($$('ors-deleted-row')).toHaveLength(1))
    expect(api.oncallRoutines.restoreRoutine).toHaveBeenCalledWith(7)
    expect(onRestored).toHaveBeenCalledTimes(1)
    expect(await screen.findByText(tr('or.adm.del.restored', TEAM))).toBeInTheDocument()
  })

  it('boş liste → "silinmiş rutin yok"', async () => {
    api.admin.oncallRoutines.deleted.mockResolvedValue({ success: true, data: [] })
    render(<OnCallRoutineDeletedList />)
    expect(await screen.findByText(TR['or.adm.del.empty'])).toBeInTheDocument()
  })

  it('okunamadı → tehlike bloğu + yeniden dene; asla "yok" denmez', async () => {
    api.admin.oncallRoutines.deleted.mockResolvedValueOnce({ success: false, status: 500, error: 'Sunucu hatası.' })
      .mockResolvedValueOnce({ success: true, data: [ROWS[0]] })
    render(<OnCallRoutineDeletedList />)
    await waitFor(() => expect($('ors-deleted-retry')).not.toBeNull())
    expect(screen.queryByText(TR['or.adm.del.empty'])).toBeNull()
    fireEvent.click($('ors-deleted-retry'))
    await waitFor(() => expect($$('ors-deleted-row')).toHaveLength(1))
  })

  it('bozuk veri (dizi değil) → okunamadı', async () => {
    api.admin.oncallRoutines.deleted.mockResolvedValue({ success: true, data: { rows: [] } })
    render(<OnCallRoutineDeletedList />)
    await waitFor(() => expect($('ors-deleted-retry')).not.toBeNull())
    expect(screen.queryByText(TR['or.adm.del.empty'])).toBeNull()
  })

  it.each([404, 405])('eski sunucu (%s) → "bu sürümde yok"', async (status) => {
    api.admin.oncallRoutines.deleted.mockResolvedValue({ success: false, status, code: 'NOT_FOUND' })
    render(<OnCallRoutineDeletedList />)
    expect(await screen.findByText(TR['or.adm.del.unsupported'])).toBeInTheDocument()
    expect(screen.queryByText(TR['or.adm.del.empty'])).toBeNull()
  })
})
