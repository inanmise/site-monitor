import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, fireEvent, waitFor } from './test-utils.jsx'

/**
 * Nöbet Rutinleri — "Yalnız bugün için görev ekle" (N-A, 2026-12-24). Yan kanal yok: şablon okunur, sonuna `ONCE` görevi
 * eklenir ve NORMAL şablon kaydı gönderilir (sürüm denetimi). 409 → şablon yeniden okunup BİR kez daha denenir; sonucu belirsiz
 * yanıt → şablon yeniden okunur, görev kaydedilmişse "eklendi" — körlemesine ikinci kez gönderilmez.
 */
const toastMock = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warning: vi.fn(), action: vi.fn(), dismiss: vi.fn() }))
vi.mock('../components/ui/Toast.jsx', () => ({ useToast: () => toastMock, ToastProvider: ({ children }) => children }))
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({ oncallRoutines: { template: vi.fn(), saveTemplate: vi.fn() } }),
}))

import { api } from '../api/client'
import { TR } from '../i18n/tr.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import TodayTaskDialog, { findTodayTask } from '../components/oncallroutine/TodayTaskDialog.jsx'

const r = () => api.oncallRoutines
const TODAY = '2026-11-26'
const task = (id, title, extra = {}) => ({ id, title, description: '', links: [], signals: [], required: true, active: true,
  frequency: 'DAILY', weekday: null, monthly_rule: null, month_day: null, nth: null, window_from: null, window_to: null, ...extra })
const TPL = { v: 1, sections: [
  { id: 's-1', title: 'Gün başlangıcı', window_from: null, window_to: null, tasks: [task('t-1', 'Küme izleme')] },
  { id: 's-2', title: 'Gün sonu', window_from: null, window_to: null, tasks: [] },
] }
const loaded = (tpl = TPL, version = 7, extra = {}) => ({ success: true, data: { configured: true, template: JSON.parse(JSON.stringify(tpl)),
  template_version: version, template_unreadable: false, limits: { title: 200 }, ...extra } })
const slot = (n) => document.querySelector(`[data-slot="${n}"]`)
const LONG = 'Yeni sürüm dağıtımından sonra giriş sayfasını, ödeme adımını ve mobil uygulama bildirimlerini tek tek kontrol et'

function mount(props = {}) {
  const onClose = vi.fn()
  const onAdded = vi.fn()
  render(<TodayTaskDialog open teamId={10} today={TODAY} onClose={onClose} onAdded={onAdded} {...props} />)
  return { onClose, onAdded }
}
const ready = () => waitFor(() => expect(slot('or-today-task')?.dataset.phase).toBe('ready'))
const typeTitle = (v) => fireEvent.change(slot('or-today-task-title'), { target: { value: v } })
const lastBody = () => r().saveTemplate.mock.calls.at(-1)?.[1]
const lastTask = (body = lastBody()) => body.template.sections.at(-1).tasks.at(-1)

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  r().template.mockResolvedValue(loaded())
  r().saveTemplate.mockResolvedValue({ success: true, data: { changed: true, template_version: 8 } })
})

describe('TodayTaskDialog', () => {
  it('başlık zorunlu; görev son bölüme ONCE olarak eklenir ve normal şablon kaydıyla gider', async () => {
    const { onAdded, onClose } = mount()
    await ready()
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(document.body.textContent).toContain(TR['or.todayTask.titleRequired']))
    expect(r().saveTemplate).not.toHaveBeenCalled()
    typeTitle(`  ${LONG}\n`)
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(r().saveTemplate).toHaveBeenCalledTimes(1))
    const body = lastBody()
    expect(body).toMatchObject({ version: 7, source: 'EDITOR' })
    expect(body.template.sections[0].tasks.map((t) => t.id)).toEqual(['t-1'])
    expect(lastTask(body)).toMatchObject({ title: LONG, frequency: 'ONCE', once_date: TODAY, required: true, active: true })
    await waitFor(() => expect(onAdded).toHaveBeenCalled())
    expect(onClose).toHaveBeenCalled()
    expect(toastMock.success).toHaveBeenCalled()
  })

  it('bölüm ve zorunluluk seçilebilir', async () => {
    mount()
    await ready()
    fireEvent.change(slot('or-today-task-section'), { target: { value: 's-1' } })
    fireEvent.click(slot('or-today-task-required'))
    typeTitle('Yedek denetimi')
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(r().saveTemplate).toHaveBeenCalled())
    const t = lastBody().template.sections[0].tasks.at(-1)
    expect(t).toMatchObject({ title: 'Yedek denetimi', required: false, once_date: TODAY })
  })

  it('409: şablon yeniden okunur ve başkasının değişikliği korunarak bir kez daha denenir', async () => {
    const theirs = JSON.parse(JSON.stringify(TPL))
    theirs.sections[0].tasks.push(task('t-2', 'Başkasının eklediği'))
    r().template.mockResolvedValueOnce(loaded()).mockResolvedValueOnce(loaded(theirs, 9))
    r().saveTemplate.mockResolvedValueOnce({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', error: 'x' })
    const { onAdded } = mount()
    await ready()
    typeTitle('Kontrol')
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(r().saveTemplate).toHaveBeenCalledTimes(2))
    expect(lastBody().version).toBe(9)
    expect(lastBody().template.sections[0].tasks.map((t) => t.id)).toEqual(['t-1', 't-2'])
    await waitFor(() => expect(onAdded).toHaveBeenCalled())
  })

  it('iki kez 409 → çakışma metni, üçüncü deneme yok', async () => {
    r().saveTemplate.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', error: 'x' })
    const { onAdded } = mount()
    await ready()
    typeTitle('Kontrol')
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(document.body.textContent).toContain(TR['or.todayTask.conflict']))
    expect(r().saveTemplate).toHaveBeenCalledTimes(2)
    expect(onAdded).not.toHaveBeenCalled()
  })

  it('sonucu belirsiz yanıt: görev kaydedilmişse eklendi sayılır, ikinci kez gönderilmez', async () => {
    const saved = JSON.parse(JSON.stringify(TPL))
    saved.sections[1].tasks.push(task('t-x', 'Kontrol', { frequency: 'ONCE', once_date: TODAY }))
    r().template.mockResolvedValueOnce(loaded()).mockResolvedValueOnce(loaded(saved, 8))
    r().saveTemplate.mockResolvedValueOnce({ success: false, status: 0, code: 'NETWORK_ERROR', error: 'ağ' })
    const { onAdded } = mount()
    await ready()
    typeTitle('Kontrol')
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(onAdded).toHaveBeenCalled())
    expect(r().saveTemplate).toHaveBeenCalledTimes(1)
  })

  it('sonucu belirsiz ve görev şablonda yok: "doğrulanamadı" metni, körlemesine yeniden gönderim yok', async () => {
    r().saveTemplate.mockResolvedValueOnce({ success: false, status: 504, code: 'REQUEST_TIMEOUT', error: 'zaman' })
    const { onAdded } = mount()
    await ready()
    typeTitle('Kontrol')
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(document.body.textContent).toContain(TR['or.todayTask.unsure']))
    expect(r().saveTemplate).toHaveBeenCalledTimes(1)
    expect(onAdded).not.toHaveBeenCalled()
  })

  it('zaman aşımı → yeniden okuma hatası → yeniden Kaydet → 409: görev şablondaysa eklendi sayılır, ikinci kopya gönderilmez (inceleme 2026-12-24 #4)', async () => {
    const saved = JSON.parse(JSON.stringify(TPL))
    saved.sections[1].tasks.push(task('t-x', 'Kontrol', { frequency: 'ONCE', once_date: TODAY }))
    r().template
      .mockResolvedValueOnce(loaded())                                                       // açılış
      .mockResolvedValueOnce({ success: false, status: 503, code: 'DB_UNAVAILABLE', error: 'db' })  // belirsizlik sonrası okuma
      .mockResolvedValueOnce(loaded(saved, 8))                                                // 409 sonrası okuma: ilk kayıt yazılmış
    r().saveTemplate
      .mockResolvedValueOnce({ success: false, status: 504, code: 'REQUEST_TIMEOUT', error: 'zaman' })
      .mockResolvedValueOnce({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', error: 'x' })
    const { onAdded, onClose } = mount()
    await ready()
    typeTitle('Kontrol')
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(document.body.textContent).toContain(TR['or.todayTask.unsure']))
    expect(onAdded).not.toHaveBeenCalled()
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(onAdded).toHaveBeenCalledTimes(1))
    expect(onClose).toHaveBeenCalled()
    expect(r().saveTemplate).toHaveBeenCalledTimes(2)
    expect(r().saveTemplate.mock.calls[1][1].version).toBe(7)
    expect(toastMock.success).toHaveBeenCalledWith(TR['or.todayTask.added'].replace('{0}', 'Kontrol'))
  })

  it('409 ve görev şablonda yok: yeniden okunan şablonla bir kez daha denenir (davranış korunur)', async () => {
    const theirs = JSON.parse(JSON.stringify(TPL))
    theirs.sections[0].tasks.push(task('t-y', 'Kontrol'))   // aynı başlıklı ama GÜNLÜK — bugünün tek seferlik görevi değil
    r().template.mockResolvedValueOnce(loaded()).mockResolvedValueOnce(loaded(theirs, 9))
    r().saveTemplate.mockResolvedValueOnce({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION', error: 'x' })
    const { onAdded } = mount()
    await ready()
    typeTitle('Kontrol')
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(r().saveTemplate).toHaveBeenCalledTimes(2))
    expect(lastBody().version).toBe(9)
    await waitFor(() => expect(onAdded).toHaveBeenCalledTimes(1))
  })

  it('kayıt yanıtındaki uyarı (tatil takvimi okunamadı) bilgi bildirimiyle söylenir', async () => {
    r().saveTemplate.mockResolvedValueOnce({ success: true, data: { changed: true, template_version: 8,
      warnings: [{ code: 'ONCE_HOLIDAY_UNCHECKED', field: 'template.s-2.t-a.once_date' }, { code: 'BILINMEYEN', field: 'x' }] } })
    const { onAdded } = mount()
    await ready()
    typeTitle('Kontrol')
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(onAdded).toHaveBeenCalled())
    expect(toastMock.info).toHaveBeenCalledTimes(1)
    expect(toastMock.info).toHaveBeenCalledWith(TR['or.tpl.onceHolidayUnchecked'], 10000)
  })

  it('sunucunun alan hatası (ör. iş günü değil) gösterilir', async () => {
    const msg = 'Tek seferlik görevin günü iş günü değil. Bir iş günü seçin.'
    r().saveTemplate.mockResolvedValueOnce({ success: false, status: 400, code: 'VALIDATION_FAILED', error: msg, field: 'template.s-2.t-a.once_date' })
    mount()
    await ready()
    typeTitle('Kontrol')
    fireEvent.click(slot('or-today-task-save'))
    await waitFor(() => expect(document.body.textContent).toContain(msg))
    expect(r().saveTemplate).toHaveBeenCalledTimes(1)
  })

  it('okunamayan şablon ve bölümsüz şablon: kaydet kapalı', async () => {
    r().template.mockResolvedValueOnce(loaded(null, 7, { template_unreadable: true }))
    const { onAdded } = mount()
    await waitFor(() => expect(slot('or-today-task').dataset.phase).toBe('unreadable'))
    expect(slot('or-today-task-save')).toBeDisabled()
    expect(onAdded).not.toHaveBeenCalled()
  })

  it('bölümsüz şablon: açıklayıcı metin', async () => {
    r().template.mockResolvedValueOnce(loaded({ v: 1, sections: [] }))
    mount()
    await waitFor(() => expect(document.body.textContent).toContain(TR['or.todayTask.noSections']))
    expect(slot('or-today-task-save')).toBeDisabled()
  })

  it('findTodayTask yalnız bugüne ait aynı başlıklı ONCE görevi bulur', () => {
    const tpl = { sections: [{ tasks: [
      task('a', 'Kontrol', { frequency: 'ONCE', once_date: '2026-11-25' }),
      task('b', 'Kontrol'),
      task('c', ' Kontrol ', { frequency: 'ONCE', once_date: TODAY }),
    ] }] }
    expect(findTodayTask(tpl, 'Kontrol', TODAY)?.id).toBe('c')
    expect(findTodayTask(tpl, 'Başka', TODAY)).toBeNull()
    expect(findTodayTask(null, 'Kontrol', TODAY)).toBeNull()
  })
})
