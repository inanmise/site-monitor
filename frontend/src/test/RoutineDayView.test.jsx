import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within, act } from './test-utils.jsx'

/**
 * Nöbet Rutinleri — gün sayfası (DayView, 2026-11-26). Pinlenenler (sözleşme §9.4 / §9.5):
 *  - okuma → bantlar / bölümler / satırlar; uzun başlık sarar; geciken rozet sunucu saatine göre;
 *  - tik İYİMSER: satır hemen "yapıldı", sayfa yeniden okunmaz, iskelet görünmez; istek `expected_state` = sunucunun son
 *    onayladığı durumla gider; hata → eski duruma döner + sunucu metni; 409 ITEM_CHANGED → sunucunun `current`'ı yazılır ve
 *    kimin değiştirdiği söylenir; 409 DAY_COMPLETED → gün yeniden okunur; sonucu belirsiz yanıt → gün yeniden okunur;
 *  - uçuştayken ikinci tık sıraya girer, son niyet kazanır;
 *  - "Yalnız bekleyenler"; "Bölümü tamamla" yalnız bekleyenleri gönderir → "Geri al" yalnız DEĞİŞENLERİ geri alır;
 *  - "Tümünü aç" her bağlantıyı yeni sekmede açar, engellenince satırın altında söylenir;
 *  - canlı sayaç çipleri: okunamayan "—" (nötr), kısmi "≥ n", gizli çizilmez;
 *  - okuma hatası + yeniden dene; önceki günün geç yanıtı düşer; şablon yok / iş günü değil / dün şeridi / alt çubuk /
 *    tamamlanmış günde "Yeniden aç".
 */
const toastMock = vi.hoisted(() => ({
  success: vi.fn(), error: vi.fn(), info: vi.fn(), warning: vi.fn(), action: vi.fn(), dismiss: vi.fn(),
}))
vi.mock('../components/ui/Toast.jsx', () => ({
  useToast: () => toastMock,
  ToastProvider: ({ children }) => children,
}))
vi.mock('../components/oncallroutine/useRoutineBadge.js', () => ({
  refreshRoutineBadge: vi.fn(),
  useRoutineBadge: () => null,
  fetchRoutineMe: vi.fn(),
  badgeOf: () => null,
  resetRoutineBadgeForTests: () => {},
  ROUTINE_BADGE_POLL_MS: 60_000,
  ROUTINE_BADGE_KICK_MS: 800,
}))
// Sorun paneli kendi testinde (RoutineProblems.test.jsx); burada yalnız aldığı sayıyı gösterir.
vi.mock('../components/oncallroutine/ProblemsPanel.jsx', () => ({
  default: (p) => <div data-slot="stub-problems" data-total={String(p.total)} />,
}))
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  getRecentFailures: () => [],
  api: withApiFallback({
    oncallRoutines: {
      day: vi.fn(), signals: vi.fn(), setItemState: vi.fn(), bulkItemState: vi.fn(), saveItemNote: vi.fn(),
      events: vi.fn(), reopenDay: vi.fn(), completeDay: vi.fn(), template: vi.fn(), people: vi.fn(), assign: vi.fn(),
      clearAssignment: vi.fn(), saveDayNote: vi.fn(), saveHandoverNote: vi.fn(), ackHandover: vi.fn(), problems: vi.fn(),
      calendar: vi.fn(), assignTask: vi.fn(), saveShiftNote: vi.fn(),
      problemImageUrl: (id, imageId) => `/api/oncall-routines/problems/${id}/images/${imageId}`,
    },
  }),
}))

import { api } from '../api/client'
import { refreshRoutineBadge } from '../components/oncallroutine/useRoutineBadge.js'
import DayView, { DayEventsSheet, UNDO_MS } from '../components/oncallroutine/DayView.jsx'
import { TR } from '../i18n/tr.js'
import { notesBadgeCount } from '../components/oncallroutine/routineNotesModel.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { expectWraps } from './helpers/cardWrap.js'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'
import {
  KEY, LONG_TITLE, ME, OTHER, TEAM_ID, TEAM_NAME, TODAY, YESTERDAY,
  buildCompletedSheet, buildDaySheet, buildSignals, buildTemplateResponse, deferred, fail, ok, serverItem, sixLinks,
  withItem,
} from './helpers/oncallRoutineFixtures.js'

const or = () => api.oncallRoutines
const OR_FNS = ['day', 'signals', 'setItemState', 'bulkItemState', 'saveItemNote', 'events', 'reopenDay', 'completeDay',
  'template', 'people', 'assign', 'clearAssignment', 'saveDayNote', 'saveHandoverNote', 'ackHandover', 'problems', 'calendar', 'assignTask', 'saveShiftNote']
const tr = (k, ...a) => TR[k].replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const row = (key) => document.querySelector(`[data-slot="or-task"][data-key="${key}"]`)
const rows = () => [...document.querySelectorAll('[data-slot="or-task"]')]
const check = (key) => document.querySelector(`[data-slot="or-task-check"][data-key="${key}"]`)
const chip = (key, sig) => row(key)?.querySelector(`[data-slot="or-task-signal"][data-signal="${sig}"]`) || null
const sectionComplete = (id) => document.querySelector(`[data-slot="or-section"][data-section="${id}"] [data-slot="or-section-complete"]`)
const doneItem = (taskId, at = '2026-11-26T10:42:00Z') => serverItem(taskId, {
  state: 'DONE', state_by_name: ME.name, state_by_me: true, state_at: at, version: 2,
})
const pendingItem = (taskId) => serverItem(taskId, { state: 'PENDING', state_by_name: null, state_by_me: false, state_at: null, version: 3 })

function renderDay(props = {}) {
  const handlers = { onPendingChange: vi.fn(), onDateChange: vi.fn(), onEditTemplate: vi.fn() }
  const all = { ...handlers, ...props }
  const utils = render(
    <DayView teamId={TEAM_ID} teamName={TEAM_NAME} member canManage={false} date={null} pendingOnly={false}
      meName={ME.name} {...all} />,
  )
  return { ...utils, ...all }
}
const loaded = () => waitFor(() => expect(slot('or-day')).not.toBeNull())

beforeEach(() => {
  for (const n of OR_FNS) or()[n].mockReset()
  toastMock.success.mockReset(); toastMock.error.mockReset(); toastMock.info.mockReset()
  toastMock.action.mockReset(); toastMock.warning.mockReset()
  refreshRoutineBadge.mockReset()
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet())))
  or().signals.mockImplementation(() => Promise.resolve(ok(buildSignals())))
  or().template.mockImplementation(() => Promise.resolve(ok(buildTemplateResponse())))
  or().events.mockImplementation(() => Promise.resolve(ok({ items: [], has_more: false })))
})
afterEach(() => {
  vi.restoreAllMocks()
})

describe('DayView — okuma', () => {
  it('gün sayfası: bantlar, satırlar, geciken rozet, alt çubuk ilerlemesi; uzun başlık sarar', async () => {
    renderDay()
    expect(slot('or-day-loading')).not.toBeNull()
    await loaded()
    expect(or().day).toHaveBeenCalledWith(TEAM_ID, undefined, expect.objectContaining({ signal: expect.anything() }))
    const day = slot('or-day')
    expect(day.dataset.date).toBe(TODAY)
    expect(day.dataset.status).toBe('OPEN')
    expect(rows()).toHaveLength(7)
    expect([...document.querySelectorAll('[data-slot="or-band"]')].map((b) => b.dataset.kind)).toEqual(['DAY', 'WEEK', 'MONTH'])
    // Sunucu saati 13:41, bölümün hedefi 10:30 → bekleyen zorunlu görevler gecikmiş (canlı sunucu saatiyle)
    await waitFor(() => expect(row(KEY.dash).dataset.overdue).toBe('true'))
    expect(row(KEY.errors).dataset.overdue).toBe('true')
    expect(row(KEY.incidents).dataset.state).toBe('DONE')
    expect(row(KEY.incidents).dataset.overdue).toBeUndefined()
    expect(row(KEY.queue).dataset.state).toBe('SKIPPED')
    expect(row(KEY.optional).dataset.required).toBe('false')
    // Uzun başlık tam görünür (kesilmez)
    const title = within(row(KEY.dash)).getByText(LONG_TITLE)
    expectWraps(title, 'görev başlığı')
    // Atlanan görevin gerekçesi + kim
    expect(within(row(KEY.queue)).getByText('Bakım penceresi nedeniyle kuyruk kapalı')).toBeTruthy()
    const bar = slot('or-bottom-bar')
    expect(bar.textContent).toContain(tr('or.bar.progress', 3, 5))
    expect(bar.textContent).toContain(tr('or.bar.overdue', 2))
    expect(slot('or-complete')).not.toBeDisabled()
    expect(slot('stub-problems').dataset.total).toBe('1')
  })

  it('okuma hatası → "okunamadı" + yeniden dene; ikinci okuma başarılıysa sayfa gelir', async () => {
    or().day.mockReset()
    or().day
      .mockResolvedValueOnce(fail(500, 'INTERNAL_ERROR'))
      .mockImplementation(() => Promise.resolve(ok(buildDaySheet())))
    renderDay()
    await waitFor(() => expect(slot('or-load-failed')).not.toBeNull())
    expect(screen.getByText(TR['or.day.loadFailedTitle'])).toBeTruthy()
    expect(slot('or-day')).toBeNull()
    fireEvent.click(slot('or-load-retry'))
    await loaded()
    expect(or().day).toHaveBeenCalledTimes(2)
    expect(slot('or-load-failed')).toBeNull()
  })

  it('ağ hatasında ağ metni (sunucuya ulaşılamadı)', async () => {
    or().day.mockReset()
    or().day.mockRejectedValueOnce(new Error('Failed to fetch')).mockImplementation(() => Promise.resolve(ok(buildDaySheet())))
    renderDay()
    await waitFor(() => expect(slot('or-load-failed')).not.toBeNull())
    expect(slot('or-load-failed').textContent).toContain(TR['or.day.loadFailedNetwork'])
  })

  it('önceki günün GEÇ yanıtı yeni günün sayfasını ezmez', async () => {
    or().day.mockReset()
    const d24 = deferred()
    const d25 = deferred()
    or().day.mockImplementation((_t, date) => (date === '2026-11-24' ? d24.promise : d25.promise))
    const { rerender, onPendingChange, onDateChange, onEditTemplate } = renderDay({ date: '2026-11-24' })
    rerender(
      <DayView teamId={TEAM_ID} teamName={TEAM_NAME} member canManage={false} date={YESTERDAY} pendingOnly={false}
        meName={ME.name} onPendingChange={onPendingChange} onDateChange={onDateChange} onEditTemplate={onEditTemplate} />,
    )
    await act(async () => { d25.resolve(ok(buildDaySheet({ date: YESTERDAY }))) })
    await waitFor(() => expect(slot('or-day')?.dataset.date).toBe(YESTERDAY))
    await act(async () => { d24.resolve(ok(buildDaySheet({ date: '2026-11-24' }))) })
    expect(slot('or-day').dataset.date).toBe(YESTERDAY)
  })

  it('şablon yok: "Şablonu oluştur" yalnız şablon düzenleyebilene, tıklayınca onEditTemplate(null)', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({
      configured: false, locked_reason: 'NOT_CONFIGURED', groups: [], can_edit_template: true,
    }))))
    const { onEditTemplate, unmount } = renderDay()
    await waitFor(() => expect(slot('or-create-template')).not.toBeNull())
    expect(screen.getByText(TR['or.day.notConfiguredTitle'])).toBeTruthy()
    fireEvent.click(slot('or-create-template'))
    expect(onEditTemplate).toHaveBeenCalledWith(null)
    unmount()

    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({
      configured: false, locked_reason: 'NOT_CONFIGURED', groups: [], can_edit_template: false,
    }))))
    renderDay()
    await screen.findByText(TR['or.day.notConfiguredTitle'])
    expect(screen.getByText(TR['or.day.notConfigured'])).toBeTruthy()
    expect(slot('or-create-template')).toBeNull()
  })

  it('iş günü değil (resmî tatil): durum bloğu; görev listesi, süzgeç ve alt çubuk yok', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({
      workday: false, holiday_name: 'Cumhuriyet Bayramı', non_workday_reason: 'HOLIDAY', locked_reason: 'NOT_WORKDAY',
      groups: [], previous_workday: null, day: { status: 'NOT_WORKDAY' },
    }))))
    renderDay()
    await loaded()
    expect(screen.getByText(tr('or.day.holiday', 'Cumhuriyet Bayramı'))).toBeTruthy()
    expect(slot('or-controls')).toBeNull()
    expect(slot('or-bottom-bar')).toBeNull()
    expect(rows()).toHaveLength(0)
    expect(or().signals).not.toHaveBeenCalled()
  })

  it('dün şeridi: ilk üç başlık + "ve N görev daha"; "O günü aç" önceki iş gününe gider', async () => {
    const { onDateChange } = renderDay()
    await loaded()
    const strip = slot('or-yesterday')
    expect(strip.textContent).toContain('Alarm panosunu kontrol et · Gece hata kayıtlarını incele · Mesaj kuyruklarını kontrol et')
    expect(strip.textContent).toContain(tr('or.day.andMore', 1))
    expect(screen.getByText(tr('or.day.yesterdayTitle', '25.11', 4))).toBeTruthy()
    fireEvent.click(slot('or-yesterday-open'))
    expect(onDateChange).toHaveBeenCalledWith(YESTERDAY)
  })

  it('dün şeridi geçmiş bir günü görüntülerken çizilmez', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({ date: YESTERDAY }))))
    renderDay({ date: YESTERDAY })
    await loaded()
    expect(slot('or-yesterday')).toBeNull()
  })
})

describe('DayView — iyimser işaret', () => {
  it('tik ANINDA yazılır (yeniden okuma yok, iskelet yok); istek sunucunun son onaylı durumuyla gider', async () => {
    renderDay()
    await loaded()
    const d = deferred()
    or().setItemState.mockReturnValueOnce(d.promise)
    fireEvent.click(check(KEY.errors))
    expect(row(KEY.errors).dataset.state).toBe('DONE')
    expect(within(row(KEY.errors)).getByText(ME.name)).toBeTruthy()
    expect(slot('or-day-loading')).toBeNull()
    expect(slot('or-day')).not.toBeNull()
    // İlerleme istemcide yeniden sayılır (bekleme yok)
    expect(slot('or-bottom-bar').textContent).toContain(tr('or.bar.progress', 4, 5))
    expect(slot('or-bottom-bar').textContent).toContain(tr('or.bar.overdue', 1))
    expect(or().setItemState).toHaveBeenCalledTimes(1)
    expect(or().setItemState).toHaveBeenCalledWith(TEAM_ID, {
      date: TODAY, task_id: 't-errors', period_kind: 'DAY', period_key: TODAY, state: 'DONE', expected_state: 'PENDING',
      skip_reason: null,
    })
    await act(async () => {
      d.resolve(ok({
        item: doneItem('t-errors'), changed: true, day: { status: 'OPEN', version: 4 },
        progress: { required: 5, done: 3, skipped: 1, pending: 1, overdue: 1, optional_pending: 1, problems_open: 1 },
      }))
    })
    expect(row(KEY.errors).dataset.state).toBe('DONE')
    expect(within(row(KEY.errors)).getByText('· 13:42')).toBeTruthy()
    expect(refreshRoutineBadge).toHaveBeenCalled()
    expect(or().day).toHaveBeenCalledTimes(1)
    expect(toastMock.error).not.toHaveBeenCalled()
  })

  it('geri alma (yapıldı → bekliyor) expected_state = DONE ile gider', async () => {
    renderDay()
    await loaded()
    or().setItemState.mockResolvedValueOnce(ok({ item: pendingItem('t-incidents'), changed: true }))
    fireEvent.click(check(KEY.incidents))
    expect(row(KEY.incidents).dataset.state).toBe('PENDING')
    expect(or().setItemState.mock.calls[0][1]).toMatchObject({ task_id: 't-incidents', state: 'PENDING', expected_state: 'DONE' })
    await waitFor(() => expect(refreshRoutineBadge).toHaveBeenCalled())
    expect(row(KEY.incidents).dataset.state).toBe('PENDING')
  })

  it('sunucu reddederse satır eski durumuna döner ve sunucunun metni gösterilir', async () => {
    renderDay()
    await loaded()
    const res = fail(500, 'INTERNAL_ERROR', { error: 'Sunucu hatası: işaret kaydedilemedi.' })
    or().setItemState.mockResolvedValueOnce(res)
    fireEvent.click(check(KEY.errors))
    expect(row(KEY.errors).dataset.state).toBe('DONE')
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith('Sunucu hatası: işaret kaydedilemedi.', expect.objectContaining({ details: res })))
    expect(row(KEY.errors).dataset.state).toBe('PENDING')
    expect(or().day).toHaveBeenCalledTimes(1)
    expect(refreshRoutineBadge).not.toHaveBeenCalled()
  })

  it('kalite paneli (inceleme 2026-12-11 #8): sunucu ölçüm alanını reddederse panel AÇIK kalır, hata girdinin altında; başarıda kapanır', async () => {
    const sheet = withItem(buildDaySheet(), 't-errors', { quality: { measure: { type: 'number', required: true } } })
    or().day.mockImplementation(() => Promise.resolve(ok(sheet)))
    renderDay()
    await loaded()
    fireEvent.click(check(KEY.errors))
    const panel = () => row(KEY.errors).querySelector('[data-slot="or-quality-panel"]')
    expect(panel()).not.toBeNull()
    const input = () => panel().querySelector('[data-field="measure_value"] input')
    fireEvent.change(input(), { target: { value: '42' } })
    const d = deferred()
    or().setItemState.mockReturnValueOnce(d.promise)
    fireEvent.click(panel().querySelector('[data-slot="or-q-done"]'))
    expect(or().setItemState.mock.calls[0][1]).toMatchObject({ task_id: 't-errors', state: 'DONE', measure_value: '42' })
    expect(panel()).not.toBeNull()   // yanıt gelene kadar açık
    await act(async () => {
      d.resolve(fail(400, 'VALIDATION_FAILED', { field: 'measure_value', error: 'Ölçüm değeri çok uzun.' }))
    })
    await waitFor(() => expect(panel()?.querySelector('[data-slot="or-q-server-error"]')).not.toBeNull())
    const err = panel().querySelector('[data-slot="or-q-server-error"]')
    expect(err.textContent).toBe('Ölçüm değeri çok uzun.')
    expect(err.dataset.field).toBe('measure_value')
    expect(input().getAttribute('aria-describedby')).toBe(err.id)
    expect(input().value).toBe('42')
    expect(row(KEY.errors).dataset.state).toBe('PENDING')

    // Kural hatası (kanıt / doğrulama) panelin genel hatası; başarı paneli kapatır
    or().setItemState.mockResolvedValueOnce(fail(409, 'VERIFY_NOT_MET', { error: 'Doğrulama koşulu tutmuyor.' }))
    fireEvent.click(panel().querySelector('[data-slot="or-q-done"]'))
    await waitFor(() => expect(panel()?.querySelector('[data-slot="or-q-server-error"]')?.textContent).toBe('Doğrulama koşulu tutmuyor.'))
    expect(panel().querySelector('[data-slot="or-q-server-error"]').dataset.field).toBeUndefined()
    or().setItemState.mockResolvedValueOnce(ok({ item: serverItem('t-errors', { state: 'DONE', measure_value: '42', version: 4 }, sheet) }))
    fireEvent.click(panel().querySelector('[data-slot="or-q-done"]'))
    await waitFor(() => expect(panel()).toBeNull())
    expect(row(KEY.errors).dataset.state).toBe('DONE')
  })

  it('409 ITEM_CHANGED: sunucunun güncel maddesi yazılır, kimin ne zaman değiştirdiği söylenir; sonraki tık onu temel alır', async () => {
    renderDay()
    await loaded()
    const current = serverItem('t-errors', {
      state: 'DONE', state_by_name: OTHER.name, state_by_me: false, state_at: '2026-11-26T07:15:00Z', version: 2,
    })
    or().setItemState.mockResolvedValueOnce(fail(409, 'ITEM_CHANGED', { current }))
    fireEvent.click(check(KEY.errors))
    await waitFor(() => expect(toastMock.info).toHaveBeenCalledWith(tr('or.task.changedBy', OTHER.name, '10:15'), 6000))
    expect(row(KEY.errors).dataset.state).toBe('DONE')
    expect(within(row(KEY.errors)).getByText(OTHER.name)).toBeTruthy()
    expect(within(row(KEY.errors)).queryByText(ME.name)).toBeNull()
    expect(toastMock.error).not.toHaveBeenCalled()

    or().setItemState.mockResolvedValueOnce(ok({ item: pendingItem('t-errors') }))
    fireEvent.click(check(KEY.errors))
    expect(or().setItemState.mock.calls[1][1]).toMatchObject({ state: 'PENDING', expected_state: 'DONE' })
  })

  it('409 DAY_COMPLETED: hata söylenir, gün yeniden okunur; tamamlanmış günde kutular kilitli, alt çubukta "Yeniden aç"', async () => {
    or().day.mockReset()
    or().day
      .mockResolvedValueOnce(ok(buildDaySheet()))
      .mockImplementation(() => Promise.resolve(ok(buildCompletedSheet())))
    renderDay()
    await loaded()
    or().setItemState.mockResolvedValueOnce(fail(409, 'DAY_COMPLETED', { day: { status: 'COMPLETED', completed_by_name: OTHER.name } }))
    fireEvent.click(check(KEY.errors))
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith(TR['or.err.DAY_COMPLETED'], expect.anything()))
    await waitFor(() => expect(or().day).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(slot('or-day').dataset.status).toBe('COMPLETED'))
    expect(row(KEY.errors).dataset.state).toBe('PENDING')
    expect(check(KEY.errors)).toBeDisabled()
    expect(slot('or-bottom-bar').textContent).toContain(tr('or.bar.completed', OTHER.name, '13:40'))
    expect(slot('or-complete')).toBeNull()
    expect(slot('or-reopen')).not.toBeNull()
  })

  it('409 DAY_COMPLETED sonrası "başkası tamamladı" bandı yeniden okunan TAMAMLANMIŞ günde görünür ve kapatılabilir', async () => {
    or().day.mockReset()
    or().day
      .mockResolvedValueOnce(ok(buildDaySheet()))
      .mockImplementation(() => Promise.resolve(ok(buildCompletedSheet())))
    renderDay()
    await loaded()
    expect(screen.queryByText(TR['or.day.completedMeanwhile'])).toBeNull()
    or().setItemState.mockResolvedValueOnce(fail(409, 'DAY_COMPLETED', { day: { status: 'COMPLETED', completed_by_name: OTHER.name } }))
    fireEvent.click(check(KEY.errors))
    await waitFor(() => {
      expect(slot('or-day').dataset.status).toBe('COMPLETED')
      expect(screen.getByText(TR['or.day.completedMeanwhile'])).toBeInTheDocument()
    })
    const banner = screen.getByText(TR['or.day.completedMeanwhile']).closest('[data-slot="alert"]')
    fireEvent.click(within(banner).getByRole('button', { name: TR['or.close'] }))
    await waitFor(() => expect(screen.queryByText(TR['or.day.completedMeanwhile'])).toBeNull())
  })

  it('sonucu belirsiz yanıt (zaman aşımı) → bilgi + gün yeniden okunur; sunucudaki gerçek durum yazılır', async () => {
    or().day.mockReset()
    or().day
      .mockResolvedValueOnce(ok(buildDaySheet()))
      .mockImplementation(() => Promise.resolve(ok(withItem(buildDaySheet(), 't-errors', {
        state: 'DONE', state_by_name: ME.name, state_by_me: true, state_at: '2026-11-26T10:42:00Z', version: 2,
      }))))
    renderDay()
    await loaded()
    or().setItemState.mockResolvedValueOnce({ success: false, status: 0, code: 'REQUEST_TIMEOUT', error: 'İstek zaman aşımına uğradı' })
    fireEvent.click(check(KEY.errors))
    await waitFor(() => expect(toastMock.info).toHaveBeenCalledWith(TR['or.task.unsure'], 6000))
    await waitFor(() => expect(or().day).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(within(row(KEY.errors)).queryByText('· 13:42')).not.toBeNull())
    expect(row(KEY.errors).dataset.state).toBe('DONE')
    expect(toastMock.error).not.toHaveBeenCalled()
    // Yazma körlemesine tekrarlanmaz
    expect(or().setItemState).toHaveBeenCalledTimes(1)
  })

  it('ağ istisnası da belirsiz sayılır (yeniden okuma, hata bildirimi yok)', async () => {
    renderDay()
    await loaded()
    or().setItemState.mockRejectedValueOnce(new Error('Failed to fetch'))
    fireEvent.click(check(KEY.errors))
    await waitFor(() => expect(toastMock.info).toHaveBeenCalledWith(TR['or.task.unsure'], 6000))
    await waitFor(() => expect(or().day).toHaveBeenCalledTimes(2))
    expect(toastMock.error).not.toHaveBeenCalled()
  })

  it('uçuştayken ikinci tık sıraya girer: ilki bitince onaylı durumla (DONE) gönderilir; ilk yanıt son niyeti ezmez', async () => {
    renderDay()
    await loaded()
    const d1 = deferred()
    const d2 = deferred()
    or().setItemState.mockReturnValueOnce(d1.promise).mockReturnValueOnce(d2.promise)
    fireEvent.click(check(KEY.errors))   // → DONE
    fireEvent.click(check(KEY.errors))   // → PENDING (sıraya)
    expect(or().setItemState).toHaveBeenCalledTimes(1)
    expect(row(KEY.errors).dataset.state).toBe('PENDING')
    await act(async () => { d1.resolve(ok({ item: doneItem('t-errors'), day: { status: 'OPEN', version: 4 } })) })
    await waitFor(() => expect(or().setItemState).toHaveBeenCalledTimes(2))
    expect(or().setItemState.mock.calls[1][1]).toMatchObject({ task_id: 't-errors', state: 'PENDING', expected_state: 'DONE' })
    expect(row(KEY.errors).dataset.state).toBe('PENDING')
    await act(async () => { d2.resolve(ok({ item: pendingItem('t-errors') })) })
    expect(row(KEY.errors).dataset.state).toBe('PENDING')
    expect(or().setItemState).toHaveBeenCalledTimes(2)
  })

  it('son niyet kazanır: DONE → PENDING → DONE tıklanınca ilk istek dönünce ikinci istek GİTMEZ', async () => {
    renderDay()
    await loaded()
    const d1 = deferred()
    or().setItemState.mockReturnValueOnce(d1.promise)
    fireEvent.click(check(KEY.errors))
    fireEvent.click(check(KEY.errors))
    fireEvent.click(check(KEY.errors))
    expect(row(KEY.errors).dataset.state).toBe('DONE')
    await act(async () => { d1.resolve(ok({ item: doneItem('t-errors') })) })
    await waitFor(() => expect(within(row(KEY.errors)).queryByText('· 13:42')).not.toBeNull())
    expect(or().setItemState).toHaveBeenCalledTimes(1)
    expect(row(KEY.errors).dataset.state).toBe('DONE')
  })
})

describe('DayView — süzgeç ve bölüm', () => {
  it('"Yalnız bekleyenler" anahtarı onPendingChange(true) çağırır', async () => {
    const { onPendingChange } = renderDay()
    await loaded()
    const sw = slot('or-pending-toggle')
    expect(sw).toHaveAttribute('aria-checked', 'false')
    fireEvent.click(sw)
    expect(onPendingChange).toHaveBeenCalledWith(true)
  })

  it('pendingOnly açıkken çözülmüş satırlar gizlenir; hepsi çözülen bölümde "tamam" satırı kalır', async () => {
    renderDay({ pendingOnly: true })
    await loaded()
    expect(row(KEY.dash)).not.toBeNull()
    expect(row(KEY.errors)).not.toBeNull()
    expect(row(KEY.optional)).not.toBeNull()
    expect(row(KEY.weekly)).not.toBeNull()
    expect(row(KEY.incidents)).toBeNull()
    expect(row(KEY.queue)).toBeNull()
    expect(row(KEY.monthly)).toBeNull()
    const month = document.querySelector('[data-slot="or-section"][data-section="s-month"]')
    expect(slot('or-section-all-done', month)).not.toBeNull()
  })

  it('"Bölümü tamamla" yalnız BEKLEYENLERİ gönderir; "Geri al" yalnız değişenleri expected_state=DONE ile geri alır', async () => {
    renderDay()
    await loaded()
    or().bulkItemState.mockResolvedValueOnce(ok({
      results: [
        { task_id: 't-dash', period_kind: 'DAY', period_key: TODAY, status: 'done', item: doneItem('t-dash', '2026-11-26T10:43:00Z') },
        { task_id: 't-errors', period_kind: 'DAY', period_key: TODAY, status: 'done', item: doneItem('t-errors', '2026-11-26T10:43:00Z') },
      ],
      progress: { required: 5, done: 4, skipped: 1, pending: 0, overdue: 0, optional_pending: 1, problems_open: 1 },
    }))
    fireEvent.click(sectionComplete('s-start'))
    await waitFor(() => expect(toastMock.action).toHaveBeenCalledTimes(1))
    const [teamArg, body] = or().bulkItemState.mock.calls[0]
    expect(teamArg).toBe(TEAM_ID)
    expect(body).toEqual({
      date: TODAY, state: 'DONE',
      items: [
        { task_id: 't-dash', period_kind: 'DAY', period_key: TODAY, expected_state: 'PENDING' },
        { task_id: 't-errors', period_kind: 'DAY', period_key: TODAY, expected_state: 'PENDING' },
      ],
    })
    expect(row(KEY.dash).dataset.state).toBe('DONE')
    expect(row(KEY.errors).dataset.state).toBe('DONE')
    const [msg, opts] = toastMock.action.mock.calls[0]
    expect(msg).toBe(tr('or.sec.doneToast', 2, 'Gün başlangıcı'))
    expect(opts).toMatchObject({ label: TR['or.undo'], duration: UNDO_MS })
    expect(UNDO_MS).toBe(10_000)
    expect(refreshRoutineBadge).toHaveBeenCalled()

    or().bulkItemState.mockResolvedValueOnce(ok({
      results: [
        { task_id: 't-dash', period_kind: 'DAY', period_key: TODAY, status: 'done', item: pendingItem('t-dash') },
        { task_id: 't-errors', period_kind: 'DAY', period_key: TODAY, status: 'done', item: pendingItem('t-errors') },
      ],
    }))
    await act(async () => { await opts.onAction() })
    expect(or().bulkItemState).toHaveBeenCalledTimes(2)
    const undo = or().bulkItemState.mock.calls[1][1]
    expect(undo.state).toBe('PENDING')
    expect(undo.items).toHaveLength(2)
    expect(undo.items).toEqual(expect.arrayContaining([
      { task_id: 't-dash', period_kind: 'DAY', period_key: TODAY, expected_state: 'DONE' },
      { task_id: 't-errors', period_kind: 'DAY', period_key: TODAY, expected_state: 'DONE' },
    ]))
    // Önceden yapılmış görev geri alınmaz
    expect(undo.items.map((i) => i.task_id)).not.toContain('t-incidents')
    expect(toastMock.info).toHaveBeenCalledWith(tr('or.sec.undone', 2))
    expect(row(KEY.dash).dataset.state).toBe('PENDING')
    expect(row(KEY.errors).dataset.state).toBe('PENDING')
    expect(row(KEY.incidents).dataset.state).toBe('DONE')
  })

  it('"Bölümü tamamla" reddedilirse satırlar eski durumuna döner, geri alma bildirimi çıkmaz', async () => {
    renderDay()
    await loaded()
    or().bulkItemState.mockResolvedValueOnce(fail(409, 'DAY_LOCKED', { error: 'Gün düzenleme süresinin dışında.' }))
    fireEvent.click(sectionComplete('s-start'))
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith('Gün düzenleme süresinin dışında.', expect.anything()))
    expect(row(KEY.dash).dataset.state).toBe('PENDING')
    expect(row(KEY.errors).dataset.state).toBe('PENDING')
    expect(toastMock.action).not.toHaveBeenCalled()
  })
})

describe('DayView — bağlantılar ve canlı sayaçlar', () => {
  it('altı bağlantı çip olarak çizilir (yeni sekme, noopener); etiketsiz bağlantı sunucu + yolla gösterilir', async () => {
    renderDay()
    await loaded()
    const links = [...row(KEY.dash).querySelectorAll('[data-slot="or-task-link"]')]
    expect(links).toHaveLength(6)
    expect(links.map((a) => a.getAttribute('href'))).toEqual(sixLinks().map((l) => l.url))
    for (const a of links) {
      expect(a).toHaveAttribute('target', '_blank')
      expect(a.getAttribute('rel')).toContain('noopener')
    }
    expect(within(row(KEY.dash)).getByText('status.example.com/incidents')).toBeTruthy()
  })

  it('"Tümünü aç" her bağlantıyı yeni sekmede açar; açılır pencere engellenince satırın altında söylenir', async () => {
    renderDay()
    await loaded()
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => ({}))
    const btn = within(row(KEY.dash)).getByRole('button', { name: tr('or.task.openAll', 6) })
    fireEvent.click(btn)
    expect(openSpy).toHaveBeenCalledTimes(6)
    expect(openSpy.mock.calls.map((c) => c[0])).toEqual(sixLinks().map((l) => l.url))
    expect(openSpy.mock.calls.every((c) => c[1] === '_blank')).toBe(true)
    expect(slot('or-links-blocked', row(KEY.dash))).toBeNull()

    // Hiçbiri açılamazsa (site için yeni sekme tümüyle engelli) bütün bağlantılar sırada kalır
    openSpy.mockImplementation(() => null)
    fireEvent.click(btn)
    const blocked = slot('or-links-blocked', row(KEY.dash))
    expect(blocked).not.toBeNull()
    expect(blocked.textContent).toContain(TR['or.task.popupBlockedAll'])
    expect(blocked.getAttribute('data-left')).toBe('6')
    expect(slot('or-links-next', blocked).getAttribute('href')).toBe(sixLinks()[0].url)
  })

  it('tarayıcı bir tıklamada yalnız ilkini açarsa kalanlar "Sıradakini aç" ile birer birer açılır; liste bitince odak "Tümünü aç"a döner', async () => {
    renderDay()
    await loaded()
    // Gerçek tarayıcı davranışı: tıklamanın ilk window.open'ı açılır, aynı tıklamadaki ötekiler null döner
    let first = true
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => { if (first) { first = false; return {} } return null })
    const btn = within(row(KEY.dash)).getByRole('button', { name: tr('or.task.openAll', 6) })
    fireEvent.click(btn)
    expect(openSpy).toHaveBeenCalledTimes(6)
    const box = slot('or-links-blocked', row(KEY.dash))
    expect(box.getAttribute('data-left')).toBe('5')
    expect(box.textContent).toContain(tr('or.task.popupBlocked', 5))
    expect(box.textContent).toContain(TR['or.task.popupAllow'])
    const links = sixLinks()
    // Sıradaki GERÇEK bir bağlantıdır (tarayıcı engellemez): yeni sekme, noopener
    let next = slot('or-links-next', row(KEY.dash))
    expect(next.tagName).toBe('A')
    expect(next.getAttribute('href')).toBe(links[1].url)
    expect(next).toHaveAttribute('target', '_blank')
    expect(next.getAttribute('rel')).toContain('noopener')
    expect(next.textContent).toContain(tr('or.task.openNext', 2, 6, links[1].label))
    await waitFor(() => expect(document.activeElement).toBe(next))
    // Tıklamayı jsdom gezinmesi sanmasın: varsayılan davranış yalnız bu testte durdurulur
    const stopNav = (e) => e.preventDefault()
    document.addEventListener('click', stopNav)
    try {
      for (let i = 2; i < 6; i += 1) {
        const clicked = slot('or-links-next', row(KEY.dash))
        fireEvent.click(clicked)
        // Tarayıcı bağlantıyı olay BİTTİKTEN sonra izler: href tıklama olayı içinde DEĞİŞMEZ (yoksa sonraki adres açılırdı)
        expect(clicked.getAttribute('href')).toBe(links[i - 1].url)
        await waitFor(() => expect(slot('or-links-next', row(KEY.dash)).getAttribute('href')).toBe(links[i].url))
        expect(slot('or-links-next', row(KEY.dash)).textContent).toContain(tr('or.task.openNext', i + 1, 6, links[i].label))
      }
      expect(slot('or-links-blocked', row(KEY.dash)).getAttribute('data-left')).toBe('1')
      expect(slot('or-links-blocked', row(KEY.dash)).textContent).toContain(tr('or.task.popupBlocked.one', 1))
      // Çift tıklama aynı adresi iki kez düşürmez (ikinci tıklama hâlâ aynı adresi gösterir)
      const last = slot('or-links-next', row(KEY.dash))
      fireEvent.click(last)
      fireEvent.click(last)
    } finally {
      document.removeEventListener('click', stopNav)
    }
    await waitFor(() => expect(slot('or-links-blocked', row(KEY.dash))).toBeNull())
    await waitFor(() => expect(document.activeElement).toBe(btn))
    // "Sıradakini aç" window.open çağırmaz (gerçek bağlantı): toplam yine 6
    expect(openSpy).toHaveBeenCalledTimes(6)
  })

  it('"Kapat" sıradaki listesini kapatır; hepsi açılırsa liste hiç çıkmaz', async () => {
    renderDay()
    await loaded()
    let first = true
    vi.spyOn(window, 'open').mockImplementation(() => { if (first) { first = false; return {} } return null })
    fireEvent.click(within(row(KEY.dash)).getByRole('button', { name: tr('or.task.openAll', 6) }))
    expect(slot('or-links-blocked', row(KEY.dash))).not.toBeNull()
    fireEvent.click(slot('or-links-blocked-close', row(KEY.dash)))
    expect(slot('or-links-blocked', row(KEY.dash))).toBeNull()
  })

  it('klavye kısayolu (o) açamadığı bağlantıları o satırın "Sıradakini aç"ına iletir; başka satır etkilenmez', async () => {
    renderDay()
    await loaded()
    let first = true
    vi.spyOn(window, 'open').mockImplementation(() => { if (first) { first = false; return {} } return null })
    const { openAllLinks } = await import('../components/oncallroutine/TaskRow.jsx')
    act(() => { openAllLinks(sixLinks(), window, KEY.dash) })
    const box = slot('or-links-blocked', row(KEY.dash))
    expect(box).not.toBeNull()
    expect(box.getAttribute('data-left')).toBe('5')
    expect(slot('or-links-next', box).getAttribute('href')).toBe(sixLinks()[1].url)
    expect(document.querySelectorAll('[data-slot="or-links-blocked"]')).toHaveLength(1)
  })

  it('sayfada "o" tuşu odaktaki görevin bağlantılarını açar, açılamayanları o satırda "Sıradakini aç"a koyar', async () => {
    renderDay()
    await loaded()
    let first = true
    const openSpy = vi.spyOn(window, 'open').mockImplementation(() => { if (first) { first = false; return {} } return null })
    act(() => { document.querySelector(`[data-slot="or-task-check"][data-key="${KEY.dash}"]`).focus() })
    fireEvent.keyDown(window, { key: 'o' })
    expect(openSpy).toHaveBeenCalledTimes(6)
    const box = slot('or-links-blocked', row(KEY.dash))
    expect(box).not.toBeNull()
    expect(box.getAttribute('data-left')).toBe('5')
  })

  it('sayaç çipleri: değer + ton; okunamayan "—" nötr; kısmi "≥ n"; gizli çizilmez', async () => {
    renderDay()
    await loaded()
    await waitFor(() => expect(chip(KEY.dash, 'open_alerts')?.textContent).toContain('3'))
    expect(or().signals).toHaveBeenCalledWith(TEAM_ID, { fresh: false })
    const alerts = chip(KEY.dash, 'open_alerts')
    expect(alerts.textContent).toBe(`${TR['or.sig.open_alerts.label']}3`)
    expect(alerts.dataset.tone).toBe('warn')
    expect(alerts).not.toBeDisabled()
    const down = chip(KEY.dash, 'down_monitors')
    expect(down.textContent.endsWith('—')).toBe(true)
    expect(down.dataset.tone).toBe('neutral')
    expect(down).toBeDisabled()
    expect(chip(KEY.dash, 'stale_monitors')).toBeNull()
    const incidents = chip(KEY.incidents, 'open_incidents')
    expect(incidents.textContent.endsWith('≥ 12')).toBe(true)
  })

  it('sayaçlar okunamazsa her çip "—" (gri) — hiçbir zaman 0 ya da yeşil değil', async () => {
    or().signals.mockImplementation(() => Promise.resolve(fail(503, 'SERVICE_UNAVAILABLE')))
    renderDay()
    await loaded()
    await waitFor(() => expect(chip(KEY.dash, 'open_alerts')?.textContent.endsWith('—')).toBe(true))
    for (const sig of ['open_alerts', 'down_monitors', 'stale_monitors']) {
      expect(chip(KEY.dash, sig).dataset.tone).toBe('neutral')
      expect(chip(KEY.dash, sig).textContent.endsWith('—')).toBe(true)
    }
    expect(chip(KEY.monthly, 'expiring_certs').dataset.tone).toBe('neutral')
  })
})

describe('DayView — günü tamamla / yeniden aç', () => {
  it('alt çubuktaki "Günü tamamla" pencereyi açar (bildirim ayarı okunur)', async () => {
    renderDay()
    await loaded()
    expect(slot('or-complete-dialog')).toBeNull()
    fireEvent.click(slot('or-complete'))
    await waitFor(() => expect(slot('or-complete-dialog')).not.toBeNull())
    expect(or().template).toHaveBeenCalledWith(TEAM_ID, expect.objectContaining({ signal: expect.anything() }))
    expect(slot('or-complete-pending').textContent).toContain(LONG_TITLE)
  })

  it('tamamlanmış gün: alt çubukta kim · saat + "Yeniden aç" → onay → reopenDay(version) → yeniden okunur', async () => {
    or().day.mockReset()
    or().day
      .mockResolvedValueOnce(ok(buildCompletedSheet()))
      .mockImplementation(() => Promise.resolve(ok(buildDaySheet({ day: { version: 5 } }))))
    renderDay()
    await loaded()
    expect(slot('or-day').dataset.status).toBe('COMPLETED')
    expect(slot('or-complete')).toBeNull()
    expect(slot('or-bottom-bar').textContent).toContain(tr('or.bar.completed', OTHER.name, '13:40'))
    expect(slot('or-section-complete')).toBeNull()
    or().reopenDay.mockResolvedValueOnce(ok({ day: { status: 'OPEN', version: 5 } }))
    fireEvent.click(slot('or-reopen'))
    const dlg = await screen.findByRole('dialog')
    expect(within(dlg).getByText(TR['or.complete.reopenTitle'])).toBeTruthy()
    fireEvent.click(within(dlg).getByRole('button', { name: TR['or.complete.reopen'] }))
    await waitFor(() => expect(or().reopenDay).toHaveBeenCalledWith(TEAM_ID, TODAY, { version: 4 }))
    await waitFor(() => expect(toastMock.success).toHaveBeenCalledWith(TR['or.complete.reopened']))
    await waitFor(() => expect(slot('or-day').dataset.status).toBe('OPEN'))
    expect(or().day).toHaveBeenCalledTimes(2)
  })

  it('yeniden açma onayından vazgeçilirse istek gitmez', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(buildCompletedSheet())))
    renderDay()
    await loaded()
    fireEvent.click(slot('or-reopen'))
    const dlg = await screen.findByRole('dialog')
    fireEvent.click(within(dlg).getByRole('button', { name: TR['dlg.cancel'] }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(or().reopenDay).not.toHaveBeenCalled()
  })
})

describe('DayView — tarih başlığı, tatil açıklaması, aylık takvim (2026-12-03)', () => {
  const holidaySheet = (over = {}) => buildDaySheet({
    date: '2026-10-29', workday: false, holiday_name: 'Cumhuriyet Bayramı', non_workday_reason: 'HOLIDAY',
    locked_reason: 'NOT_WORKDAY', groups: [], day: { status: 'NOT_WORKDAY' },
    previous_workday: { date: '2026-10-28', status: 'COMPLETED', pending_total: 0, pending: [] },
    ...over,
  })

  it('bugün: büyük tarih (26 Kasım 2026, Perşembe), "Bugün" çipi, ay yaprağı KAS; sonraki gün kapalı', async () => {
    const { onDateChange } = renderDay()
    await loaded()
    const head = slot('or-date-header')
    expect(head.dataset.date).toBe(TODAY)
    expect(head.dataset.kind).toBe('WORKDAY')
    expect(head.dataset.relative).toBe('today')
    expect(slot('or-date-title').textContent).toContain('26 Kasım 2026')
    expect(slot('or-date-title').textContent).toContain(TR['or.weekday.4'])
    expect(slot('or-date-tile').textContent).toContain('KAS')
    expect(slot('or-date-tile').textContent).toContain('26')
    expect(slot('or-date-relative').textContent).toBe(TR['or.date.today'])
    expect(slot('or-date-kind')).toBeNull()
    expect(slot('or-day-next')).toBeDisabled()
    fireEvent.click(slot('or-day-prev'))
    expect(onDateChange).toHaveBeenCalledWith('2026-11-25')
    // hafta şeridi okunur aralık
    expect(slot('or-week-strip-range').textContent).toBe(tr('or.week.rangeLabel', '23–29 Kasım 2026'))
  })

  it('resmî tatil: başlık çipi, neden bloğu (tatil adı + açıklama), önceki iş gününe git, ilerleme "—"', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(holidaySheet())))
    const { onDateChange } = renderDay({ date: '2026-10-29' })
    await loaded()
    const head = slot('or-date-header')
    expect(head.dataset.kind).toBe('HOLIDAY')
    expect(head.dataset.relative).toBe('ago')
    expect(slot('or-date-relative').textContent).toBe(tr('or.date.daysAgo', 28))
    expect(slot('or-date-kind').textContent).toBe(tr('or.date.holiday', 'Cumhuriyet Bayramı'))
    expect(slot('or-date-tile').textContent).toContain('EKİ')
    const block = slot('or-not-workday')
    expect(block.dataset.kind).toBe('HOLIDAY')
    expect(block.textContent).toContain(tr('or.day.holiday', 'Cumhuriyet Bayramı'))
    expect(block.textContent).toContain(tr('or.day.holidayBody', '29 Ekim 2026'))
    expect(block.textContent).toContain(TR['or.day.notWorkdayHint'])
    expect(slot('or-day-next')).not.toBeDisabled()
    fireEvent.click(slot('or-not-workday-prev'))
    expect(onDateChange).toHaveBeenCalledWith('2026-10-28')
    // İlerleme kartı 0/0 değil "—" ve tatil metni
    const prog = slot('or-progress')
    expect(prog.textContent).toContain('—')
    expect(prog.textContent).not.toContain('0/0')
    expect(slot('or-progress-text').textContent).toBe(TR['or.prog.holiday'])
    expect(slot('or-controls')).toBeNull()
    expect(slot('or-bottom-bar')).toBeNull()
  })

  it('hafta sonu: "Pazar: takımın çalışma günü değil", çip "Hafta sonu"; hafta sonu tatili ayrı çip', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({
      date: '2026-11-22', workday: false, holiday_name: 'Pazar Bayramı', non_workday_reason: 'WEEKEND',
      locked_reason: 'NOT_WORKDAY', groups: [], day: { status: 'NOT_WORKDAY' }, previous_workday: null,
    }))))
    renderDay({ date: '2026-11-22' })
    await loaded()
    expect(slot('or-date-header').dataset.kind).toBe('WEEKEND')
    expect(slot('or-date-kind').textContent).toBe(TR['or.date.weekend'])
    expect(slot('or-date-kind-holiday').textContent).toBe(tr('or.date.holiday', 'Pazar Bayramı'))
    const block = slot('or-not-workday')
    expect(block.dataset.kind).toBe('WEEKEND')
    expect(block.textContent).toContain(tr('or.day.weekendTitle', TR['or.weekday.7']))
    expect(block.textContent).toContain(tr('or.day.weekendHolidayBody', 'Pazar Bayramı'))
    expect(slot('or-not-workday-prev')).toBeNull()
    expect(slot('or-progress-text').textContent).toBe(TR['or.prog.weekend'])
  })

  it('eski sunucu (gerekçe yok, tatil adı yok), hafta içi gün: "Takımın çalışma günü değil"', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({
      date: '2026-11-24', workday: false, holiday_name: null, non_workday_reason: undefined,
      locked_reason: 'NOT_WORKDAY', groups: [], day: { status: 'NOT_WORKDAY' }, previous_workday: null,
    }))))
    renderDay({ date: '2026-11-24' })
    await loaded()
    expect(slot('or-date-kind').textContent).toBe(TR['or.date.offDay'])
    expect(slot('or-not-workday').textContent).toContain(tr('or.day.weekendTitle', TR['or.weekday.2']))
  })

  it('tatil ama rutin sürüyor (takım tatilleri atlamıyor): bilgi bandı + çip; görevler çizilir', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({ holiday_name: 'Deneme Bayramı' }))))
    renderDay()
    await loaded()
    expect(slot('or-date-header').dataset.kind).toBe('HOLIDAY_WORKING')
    expect(slot('or-date-kind').textContent).toBe(tr('or.date.holidayWorking', 'Deneme Bayramı'))
    expect(slot('or-holiday-working').textContent).toBe(tr('or.day.holidayWorking', 'Deneme Bayramı'))
    expect(rows().length).toBeGreaterThan(0)
    expect(slot('or-not-workday')).toBeNull()
  })

  it('"m" kısayolu aylık takvimi açar; takvimden gün seçmek o güne gider', async () => {
    or().calendar.mockImplementation((team, { from, to }) => Promise.resolve(ok({
      from, to, today: TODAY, routine_since: '2026-09-01',
      days: [{ date: '2026-11-18', workday: true, status: 'COMPLETED', required: 5, done: 5, skipped: 0 }],
    })))
    const { onDateChange } = renderDay()
    await loaded()
    expect(slot('or-cal')).toBeNull()
    act(() => { window.dispatchEvent(new KeyboardEvent('keydown', { key: 'm', bubbles: true, cancelable: true })) })
    await waitFor(() => expect(slot('or-cal')).not.toBeNull())
    await waitFor(() => expect(slot('or-cal').dataset.state).toBe('ok'))
    expect(or().calendar).toHaveBeenCalledWith(TEAM_ID, expect.objectContaining({ from: '2026-11-01', to: '2026-11-30' }))
    fireEvent.click(document.querySelector('[data-slot="or-cal-day"][data-date="2026-11-18"]'))
    expect(onDateChange).toHaveBeenCalledWith('2026-11-18')
    await waitFor(() => expect(slot('or-cal')).toBeNull())
  })
})

describe('DayView — tarih kartındaki ilerleme özeti (2026-12-10)', () => {
  it('tarih kartının üstünde sağ raydaki kartla AYNI sayı ve metin; tik anında güncellenir', async () => {
    renderDay()
    await loaded()
    const card = slot('or-date-card')
    const top = slot('or-date-progress', card)
    expect(top).not.toBeNull()
    // Başlık ile hafta şeridi arasında: tarih kartının üst kısmı
    expect(slot('or-date-header', card).compareDocumentPosition(top) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
    expect(slot('or-date-progress-text').textContent).toBe(slot('or-progress-text').textContent)
    expect(slot('or-date-progress-text').textContent).toBe(tr('or.prog.text', 3, 5))
    expect(slot('or-date-progress-pct').textContent).toBe(tr('or.prog.pct', 60))
    expect(top.dataset.state).toBe('open')
    expect(top.querySelector('[data-slot="progress"]').getAttribute('aria-valuenow')).toBe('60')
    or().setItemState.mockReturnValueOnce(deferred().promise)
    fireEvent.click(check(KEY.errors))
    expect(slot('or-date-progress-text').textContent).toBe(tr('or.prog.text', 4, 5))
    expect(slot('or-date-progress-pct').textContent).toBe(tr('or.prog.pct', 80))
    expect(slot('or-date-progress-text').textContent).toBe(slot('or-progress-text').textContent)
  })

  it('iş günü olmayan gün: özet çizilmez (başlık nedeni söyler)', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({
      date: '2026-10-29', workday: false, holiday_name: 'Cumhuriyet Bayramı', non_workday_reason: 'HOLIDAY',
      locked_reason: 'NOT_WORKDAY', groups: [], day: { status: 'NOT_WORKDAY' }, previous_workday: null,
    }))))
    renderDay({ date: '2026-10-29' })
    await loaded()
    expect(slot('or-date-header')).not.toBeNull()
    expect(slot('or-date-progress')).toBeNull()
  })

  it('zorunlu görevi olmayan gün: "zorunlu görev yok", çubuk ve yüzde yok, yeşil değil', async () => {
    const sheet = buildDaySheet()
    for (const g of sheet.groups || []) for (const sec of g.sections || []) for (const it of sec.items || []) it.required = false
    or().day.mockImplementation(() => Promise.resolve(ok(sheet)))
    renderDay()
    await loaded()
    const top = slot('or-date-progress')
    expect(top).not.toBeNull()
    expect(slot('or-date-progress-text').textContent).toBe(TR['or.prog.noRequired'])
    expect(slot('or-date-progress-pct')).toBeNull()
    expect(top.querySelector('[data-slot="progress"]')).toBeNull()
    expect(top.dataset.state).not.toBe('done')
  })
})

describe('DayView — görev geçmişi süzgeci (2026-12-10)', () => {
  it('süzülen görevin kaydı ilk sayfada yoksa "kayıt yok" denmez, daha eskileri yüklemesi söylenir; sonraki sayfa hatası görünür', async () => {
    or().events.mockResolvedValueOnce(ok({
      items: [{ id: 90, kind: 'ITEM_DONE', at: '2026-11-26T07:00:00Z', actor_name: OTHER.name, task_id: 't-other', task_title: 'Başka' }],
      has_more: true,
    }))
    render(<DayEventsSheet teamId={TEAM_ID} date={TODAY} filter={{ taskId: 't-dash', title: 'Alarm panosu' }} onClose={() => {}} />)
    await waitFor(() => expect(slot('or-events-empty')).not.toBeNull())
    expect(slot('or-events-empty').dataset.more).toBe('true')
    expect(slot('or-events-empty').textContent).toBe(TR['or.ev.notInLoaded'])
    expect(slot('or-events-empty').textContent).not.toBe(TR['or.ev.empty'])
    or().events.mockResolvedValueOnce(fail(500, 'INTERNAL_ERROR'))
    await act(async () => { fireEvent.click(slot('or-events-more')) })
    await waitFor(() => expect(slot('or-events-more-failed')).not.toBeNull())
    expect(or().events).toHaveBeenLastCalledWith(TEAM_ID, { date: TODAY, before: 90, limit: 100 })
  })

  it('son sayfada da yoksa "kayıt yok"', async () => {
    or().events.mockResolvedValueOnce(ok({ items: [], has_more: false }))
    render(<DayEventsSheet teamId={TEAM_ID} date={TODAY} filter={{ taskId: 't-dash', title: 'Alarm panosu' }} onClose={() => {}} />)
    await waitFor(() => expect(slot('or-events-empty')).not.toBeNull())
    expect(slot('or-events-empty').textContent).toBe(TR['or.ev.empty'])
  })
})

describe('DayView — "Sorunlar ve notlar" düğmesi (2026-12-10)', () => {
  it('tarih kartında sayılı düğme; tıklayınca panel seçili günle açılır', async () => {
    renderDay()
    await loaded()
    const btn = slot('or-notes-open', slot('or-date-card'))
    expect(btn).not.toBeNull()
    const n = notesBadgeCount(buildDaySheet())
    expect(n).toBeGreaterThan(0)
    expect(slot('or-notes-count', btn).textContent).toBe(String(n))
    fireEvent.click(btn)
    await waitFor(() => expect(slot('or-notes-sheet')).not.toBeNull())
    await waitFor(() => expect(api.oncallRoutines.notes).toHaveBeenCalledWith(TEAM_ID, expect.objectContaining({ from: TODAY, to: TODAY })))
  })

  it('iş günü olmayan günde de düğme var (ilerleme özeti yok)', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({
      date: '2026-11-22', workday: false, non_workday_reason: 'WEEKEND', locked_reason: 'NOT_WORKDAY', groups: [],
      day: { status: 'NOT_WORKDAY' }, previous_workday: null,
    }))))
    renderDay({ date: '2026-11-22' })
    await loaded()
    expect(slot('or-notes-open')).not.toBeNull()
    expect(slot('or-date-progress')).toBeNull()
  })
})

describe('DayView — esnek görevler (N-A, 2026-12-24)', () => {
  it('tek seferlik ve koşullu görev rozetleri; denetlenemeyen koşul notu', async () => {
    let sheet = withItem(buildDaySheet(), 't-dash', { once_date: TODAY })
    sheet = withItem(sheet, 't-errors', { condition: 'AFTER_CRITICAL_ALERT', condition_state: 'U', required: false })
    or().day.mockImplementation(() => Promise.resolve(ok(sheet)))
    renderDay()
    await loaded()
    expect(row(KEY.dash).querySelector('[data-slot="or-task-once"]').textContent).toBe(TR['or.task.once'])
    const cond = row(KEY.errors).querySelector('[data-slot="or-task-cond"]')
    expect(cond.dataset.cond).toBe('AFTER_CRITICAL_ALERT')
    expect(cond.dataset.condState).toBe('U')
    expect(cond.textContent).toBe(TR['or.task.cond.AFTER_CRITICAL_ALERT'])
    expect(row(KEY.errors).querySelector('[data-slot="or-task-cond-unknown"]').textContent).toContain(TR['or.task.condUnknown'])
    // koşulu tutan görevde not yok
    expect(row(KEY.dash).querySelector('[data-slot="or-task-cond-unknown"]')).toBeNull()
  })

  it('koşulu tutmuş görev: rozet var, "denetlenemedi" notu yok', async () => {
    const sheet = withItem(buildDaySheet(), 't-dash', { condition: 'MAINTENANCE_DAY', condition_state: 'Y' })
    or().day.mockImplementation(() => Promise.resolve(ok(sheet)))
    renderDay()
    await loaded()
    expect(row(KEY.dash).querySelector('[data-slot="or-task-cond"]').dataset.condState).toBe('Y')
    expect(row(KEY.dash).querySelector('[data-slot="or-task-cond-unknown"]')).toBeNull()
  })

  it('"Yalnız bugün için görev ekle" yalnız bugün ve şablonu düzenleyebilene', async () => {
    renderDay()
    await loaded()
    expect(slot('or-today-task-open')).not.toBeNull()
  })

  it('şablonu düzenleyemeyen kişi ve geçmiş gün için düğme yok', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({ can_edit_template: false }))))
    const { unmount } = renderDay()
    await loaded()
    expect(slot('or-today-task-open')).toBeNull()
    unmount()
    or().day.mockImplementation(() => Promise.resolve(ok(buildDaySheet({ date: YESTERDAY }))))
    renderDay({ date: YESTERDAY })
    await loaded()
    expect(slot('or-today-task-open')).toBeNull()
  })
})

describe('DayView — vardiyalar ve görev ataması (N-C)', () => {
  const SHIFTS = [{
    id: 'sabah', name: 'Sabah', start: '08:00', end: '16:00', crosses_midnight: false,
    responsible: { user_id: ME.user_id, name: ME.name, is_me: true, active: true, source: 'SCHEDULE' },
    current: true, total: 1, pending: 1, note: { note: '', note_version: 0 }, can_write_note: true, previous_note: null,
  }]
  const sheetWith = (assignee) => withItem(buildDaySheet({ shifts: SHIFTS }), 't-dash', { shift_id: 'sabah', assignee })

  it('vardiyasız gün: vardiya kartı ve vardiya çipi yok', async () => {
    renderDay()
    await loaded()
    expect(slot('or-shifts')).toBeNull()
    expect(row(KEY.dash).querySelector('[data-slot="or-task-shift"]')).toBeNull()
    expect(row(KEY.dash).querySelector('[data-slot="or-task-assignee"]')).toBeNull()
  })

  it('vardiya kartı + görevde vardiya çipi ve "Sana atandı"; menüden başka kişiye atanır, satır sunucu yanıtıyla güncellenir', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(sheetWith({ user_id: ME.user_id, name: ME.name, active: true, member: true, is_me: true, source: 'template' }))))
    or().people.mockImplementation(() => Promise.resolve(ok([
      { user_id: ME.user_id, name: ME.name, is_me: true }, { user_id: OTHER.user_id, name: OTHER.name, is_me: false },
    ])))
    renderDay()
    await loaded()
    expect(slot('or-shifts')).not.toBeNull()
    const r = row(KEY.dash)
    expect(r.querySelector('[data-slot="or-task-shift"]').dataset.shift).toBe('sabah')
    const chipEl = r.querySelector('[data-slot="or-task-assignee"]')
    expect(chipEl.dataset.me).toBe('true')
    expect(chipEl.textContent).toContain(TR['or.assignTask.toYou'])

    pressMenuTrigger(within(r).getByRole('button', { name: `${LONG_TITLE} — ${TR['or.task.more']}` }))
    fireEvent.click(await screen.findByRole('menuitem', { name: TR['or.assignTask.menu'] }))
    const panel = await waitFor(() => { const p = row(KEY.dash).querySelector('[data-slot="or-task-assign"]'); expect(p).not.toBeNull(); return p })
    await waitFor(() => expect(within(panel).getByRole('combobox')).toBeTruthy())
    fireEvent.mouseDown(within(panel).getByRole('combobox'))
    // Gün sayfasında aynı ad başka yerlerde de geçer (işaretleyen, devir notu): yalnız seçenek listesindekini al
    const opt = screen.getAllByText(OTHER.name).map(el => el.closest('[role="option"]')).find(Boolean)
    fireEvent.mouseDown(opt); fireEvent.click(opt)
    or().assignTask.mockResolvedValueOnce(ok({ changed: true, item: serverItem('t-dash', {
      shift_id: 'sabah', assignee: { user_id: OTHER.user_id, name: OTHER.name, active: true, member: true, is_me: false, source: 'day' },
    }, sheetWith(null)) }))
    fireEvent.click(within(panel).getByRole('button', { name: TR['or.assignTask.save'] }))
    await waitFor(() => expect(or().assignTask).toHaveBeenCalledWith(TEAM_ID, expect.objectContaining({
      date: TODAY, task_id: 't-dash', period_kind: 'DAY', user_id: OTHER.user_id,
    })))
    await waitFor(() => expect(row(KEY.dash).querySelector('[data-slot="or-task-assignee"]').dataset.me).toBe('false'))
    expect(row(KEY.dash).querySelector('[data-slot="or-task-assignee"]').textContent).toContain(OTHER.name)
    expect(toastMock.success).toHaveBeenCalledWith(TR['or.assignTask.saved'])
    expect(refreshRoutineBadge).toHaveBeenCalled()
  })

  it('pasif / takımdan ayrılmış atanan: çipte uyarı (asla sessiz)', async () => {
    or().day.mockImplementation(() => Promise.resolve(ok(sheetWith({ user_id: OTHER.user_id, name: OTHER.name, active: false, member: false, is_me: false, source: 'template' }))))
    renderDay()
    await loaded()
    const chipEl = row(KEY.dash).querySelector('[data-slot="or-task-assignee"]')
    expect(chipEl.dataset.warn).toBe('true')
    expect(chipEl.textContent).toContain(TR['or.assignTask.passive'])
  })
})
