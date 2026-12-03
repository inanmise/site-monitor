import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within, act } from './test-utils.jsx'

/**
 * Nöbet rutini GÖRSEL PANELİ (2026-12-03) — ayrı pencerede takımın AÇIK sorunları ve görsel alanları. Pinlenenler:
 *  - başlık (takım, gün, açık sorun sayısı), her sorun için önem + görev + not + görsel alanı (üç düğme), Sıralı doldur;
 *  - salt okunur: yetki yok ya da rutin silinmiş → bant, düğme yok; 404 → "açılamadı" (yeniden dene yok), 500 → yeniden dene;
 *  - eşitleme İKİ YÖNLÜ: paneldeki yükleme öteki pencereye duyurulur; öteki pencerenin iletisi paneli sessizce yeniden okur
 *    (ana pencerede çözülen sorun panelden düşer); okuma sürerken panelde görsel yüklendiyse okuma yeniden yapılır;
 *  - pencereye dönünce (≥ 5 sn) yeniden okunur; "Ana pencerede aç" engellenirse ne yapılacağını söyler;
 *  - gün sayfası (DayView) tarafı: sorun değişikliği duyurulur, öteki pencerenin iletisi günü sessizce yeniden okutur.
 */
const toastMock = vi.hoisted(() => ({
  success: vi.fn(), error: vi.fn(), info: vi.fn(), warning: vi.fn(), action: vi.fn(() => 1), dismiss: vi.fn(),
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
const panelProps = vi.hoisted(() => ({ current: null }))
vi.mock('../components/oncallroutine/ProblemsPanel.jsx', () => ({
  default: (p) => { panelProps.current = p; return <div data-slot="stub-problems" data-images-panel={String(!!p.imagesPanel)} /> },
}))
vi.mock('../components/oncallroutine/routinePanelWindow.js', async (importOriginal) => {
  const mod = await importOriginal()
  return { ...mod, openRoutineInMainWindow: vi.fn(async () => 'opener') }
})
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  getRecentFailures: () => [],
  api: withApiFallback({
    oncallRoutines: {
      day: vi.fn(), signals: vi.fn(), events: vi.fn(), template: vi.fn(), problems: vi.fn(), calendar: vi.fn(),
      uploadProblemImage: vi.fn(), deleteProblemImage: vi.fn(), comments: vi.fn(),
      problemImageUrl: (id, imageId) => `/api/oncall-routines/problems/${id}/images/${imageId}`,
    },
  }),
}))
vi.mock('../components/techerror/imagePrep.js', async (importOriginal) => {
  const mod = await importOriginal()
  return { ...mod, prepareImage: vi.fn() }
})
import { api } from '../api/client'
import { prepareImage } from '../components/techerror/imagePrep.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { TR } from '../i18n/tr.js'
import { KIND_PROBLEMS, ROUTINE_IMAGES_CHANNEL } from '../components/oncallroutine/routineImageSync.js'
import { openRoutineInMainWindow } from '../components/oncallroutine/routinePanelWindow.js'
import RoutineImagesPanelPage, { ROUTINE_PANEL_FOCUS_RELOAD_MS } from '../components/oncallroutine/RoutineImagesPanelPage.jsx'
import DayView from '../components/oncallroutine/DayView.jsx'
import ProblemComments from '../components/oncallroutine/share/ProblemComments.jsx'
import { hasUnsavedWork, resetUnsavedWorkForTests } from '../utils/unsavedWork.js'
import { ME, TEAM_ID, TEAM_NAME, buildDaySheet, buildProblem, buildSignals, buildTemplateResponse, ok } from './helpers/oncallRoutineFixtures.js'

const or = () => api.oncallRoutines
const tx = (key, ...args) => args.reduce((s, a, i) => s.split(`{${i}}`).join(String(a)), TR[key])
const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const slots = (name, root = document) => [...root.querySelectorAll(`[data-slot="${name}"]`)]
const png = (n = 'ekran.png') => new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], n, { type: 'image/png' })
const META = (id) => ({ id, width: 1200, height: 800, size_bytes: 182311, content_type: 'image/png' })
const P1 = buildProblem({ id: 55, severity: 'HIGH', task_title: 'Qlik panosu', section_title: 'Gün başlangıcı', note: 'Kuyruk birikti', images: [META(1)] })
const P2 = buildProblem({ id: 56, severity: 'LOW', task_id: null, task_title: null, section_title: null, note: 'Genel not', images: [] })
const sheet = (over = {}) => buildDaySheet({ open_problems: [P1, P2], open_problems_total: 2, ...over })
const pick = (root, file) => fireEvent.change(root.querySelector('input[type="file"]'), { target: { files: [file] } })

let other
let heard
beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  prepareImage.mockImplementation(async (file) => ({ file, info: {} }))
  or().day.mockImplementation(async () => ok(sheet()))
  or().signals.mockImplementation(async () => ok(buildSignals()))
  or().template.mockImplementation(async () => ok(buildTemplateResponse()))
  or().events.mockImplementation(async () => ok({ items: [], has_more: false }))
  or().uploadProblemImage.mockImplementation(async () => ({ success: true, data: { image: META(900) } }))
  heard = []
  other = new BroadcastChannel(ROUTINE_IMAGES_CHANNEL)
  other.onmessage = (e) => heard.push(e.data)
})
afterEach(() => { other.close() })

const ready = () => waitFor(() => expect(slot('or-panel')).toHaveAttribute('data-state', 'ready'))
const problem = (id) => document.querySelector(`[data-slot="or-panel-problem"][data-id="${id}"]`)

describe('Görsel paneli', () => {
  it('başlık: takım, gün, açık sorun sayısı; her sorun önem + görev + not + görsel alanı; Sıralı doldur var', async () => {
    render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await ready()
    expect(or().day).toHaveBeenCalledWith('12', '2026-11-26')
    expect(slot('or-panel-title')).toHaveTextContent(TEAM_NAME)
    expect(slot('or-panel-day').textContent).toContain(tx('or.cap.panelOpenCount', 2))
    expect(slots('or-panel-problem')).toHaveLength(2)
    expect(within(problem(55)).getByText('Qlik panosu')).toBeInTheDocument()
    expect(within(problem(55)).getByText('Kuyruk birikti')).toBeInTheDocument()
    expect(slot('or-panel-problem-count', problem(55))).toHaveTextContent(tx('or.cap.panelImageCount', 1, 4))
    expect(within(problem(56)).getByText(TR['or.prob.generalLabel'])).toBeInTheDocument()
    expect(slot('or-problem-image-main-actions', problem(56))).not.toBeNull()
    expect(slot('or-seqfill')).not.toBeNull()
    expect(slot('or-panel-readonly')).toBeNull()
  })

  it('panelde yüklenen görsel öteki pencereye duyurulur (yalnız takım kimliği) ve panelde görünür', async () => {
    render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await ready()
    await act(async () => { pick(slot('or-problem-images', problem(56)), png()) })
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledWith(56, expect.any(File), expect.anything()))
    await waitFor(() => expect(slots('or-problem-image', problem(56))).toHaveLength(1))
    await waitFor(() => expect(heard).toEqual([{ teamId: '12', kind: KIND_PROBLEMS, from: expect.any(String), at: expect.any(Number) }]))
    expect(slot('or-panel-problem-count', problem(56))).toHaveTextContent(tx('or.cap.panelImageCount', 1, 4))
  })

  it('öteki pencerenin iletisi paneli sessizce yeniden okur: ana pencerede çözülen sorun panelden düşer', async () => {
    render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await ready()
    or().day.mockImplementation(async () => ok(sheet({ open_problems: [P2], open_problems_total: 1 })))
    other.postMessage({ teamId: '12', kind: KIND_PROBLEMS, from: 'ana-pencere', at: 1 })
    await waitFor(() => expect(slots('or-panel-problem')).toHaveLength(1))
    expect(problem(55)).toBeNull()
    expect(slot('or-panel-loading')).toBeNull()                   // sessiz: iskelet yok
    // Başka takımın iletisi okutmaz
    const calls = or().day.mock.calls.length
    other.postMessage({ teamId: '34', kind: KIND_PROBLEMS, from: 'ana-pencere', at: 2 })
    await new Promise((r) => setTimeout(r, 30))
    expect(or().day.mock.calls.length).toBe(calls)
  })

  it('okuma sürerken panelde görsel yüklendiyse eski okuma uygulanmaz, okuma yeniden yapılır', async () => {
    render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await ready()
    let release
    or().day.mockImplementationOnce(() => new Promise((r) => { release = () => r(ok(sheet())) }))
    other.postMessage({ teamId: '12', kind: KIND_PROBLEMS, from: 'ana-pencere', at: 1 })
    await waitFor(() => expect(release).toBeTypeOf('function'))
    await act(async () => { pick(slot('or-problem-images', problem(56)), png()) })
    await waitFor(() => expect(slots('or-problem-image', problem(56))).toHaveLength(1))
    // Bayat okuma (görselsiz P2) gelir: uygulanmaz, yeni okuma istenir
    or().day.mockImplementation(async () => ok(sheet({ open_problems: [P1, { ...P2, images: [META(900)] }] })))
    const before = or().day.mock.calls.length
    await act(async () => { release() })
    await waitFor(() => expect(or().day.mock.calls.length).toBe(before + 1))
    expect(slots('or-problem-image', problem(56))).toHaveLength(1)
  })

  it('pencereye dönünce en çok 5 sn\'de bir yeniden okunur', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    try {
      render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
      await ready()
      const n = or().day.mock.calls.length
      act(() => { window.dispatchEvent(new Event('focus')) })
      expect(or().day.mock.calls.length).toBe(n)
      await act(async () => { vi.advanceTimersByTime(ROUTINE_PANEL_FOCUS_RELOAD_MS + 10) })
      act(() => { window.dispatchEvent(new Event('focus')) })
      await waitFor(() => expect(or().day.mock.calls.length).toBe(n + 1))
    } finally {
      vi.useRealTimers()
    }
  })

  it('yetki yoksa salt okunur bant; görseli olmayan sorunda alan yok, olanında düğme / silme yok; Sıralı doldur yok', async () => {
    or().day.mockImplementation(async () => ok(sheet({ can_work: false })))
    render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await ready()
    expect(slot('or-panel-readonly')).toHaveAttribute('data-reason', 'permission')
    expect(slot('or-panel-readonly')).toHaveTextContent(TR['or.cap.panelReadOnly'])
    expect(slot('or-problem-images', problem(56))).toBeNull()
    expect(slot('or-problem-image-main-actions', problem(55))).toBeNull()
    expect(slot('or-problem-image-delete', problem(55))).toBeNull()
    expect(slot('or-seqfill')).toBeNull()
  })

  it('rutin silinmişse bant bunu söyler; panel salt okunur', async () => {
    or().day.mockImplementation(async () => ok(sheet({ deleted: true })))
    render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await ready()
    expect(slot('or-panel-readonly')).toHaveAttribute('data-reason', 'deleted')
    expect(slot('or-panel-readonly')).toHaveTextContent(TR['or.cap.panelDeleted'])
    expect(slot('or-problem-image-main-actions')).toBeNull()
  })

  it('açık sorun yoksa boş durum; 404 → "açılamadı" (yeniden dene yok); 500 → hata + yeniden dene', async () => {
    or().day.mockImplementation(async () => ok(sheet({ open_problems: [], open_problems_total: 0 })))
    const view = render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await ready()
    expect(screen.getByText(TR['or.cap.panelNoProblemsBody'])).toBeInTheDocument()
    view.unmount()
    or().day.mockImplementation(async () => ({ success: false, status: 404, code: 'TEAM_NOT_FOUND' }))
    const v2 = render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await waitFor(() => expect(slot('or-panel')).toHaveAttribute('data-state', 'gone'))
    expect(screen.getByText(TR['or.cap.panelGoneTitle'])).toBeInTheDocument()
    expect(slot('or-panel-retry')).toBeNull()
    v2.unmount()
    or().day.mockImplementation(async () => ({ success: false, status: 500 }))
    render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await waitFor(() => expect(slot('or-panel')).toHaveAttribute('data-state', 'error'))
    or().day.mockImplementation(async () => ok(sheet()))
    fireEvent.click(slot('or-panel-retry'))
    await ready()
  })

  it('"Ana pencerede aç" engellenirse (açık pencere / kaydedilmemiş iş) ne yapılacağını söyler', async () => {
    render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await ready()
    openRoutineInMainWindow.mockResolvedValueOnce('blocked')
    await act(async () => { fireEvent.click(slot('or-panel-main')) })
    expect(openRoutineInMainWindow).toHaveBeenCalledWith('12', null)
    expect(toastMock.info).toHaveBeenCalledWith(TR['or.cap.panelMainBusy'], 10000)
    openRoutineInMainWindow.mockResolvedValueOnce('opener')
    toastMock.info.mockClear()
    await act(async () => { fireEvent.click(slot('or-panel-main')) })
    expect(toastMock.info).not.toHaveBeenCalled()
  })

  it('"Ana pencerede aç": panelin günü BUGÜNSE gün gönderilmez (ana pencere bugünü adrese yazmaz); geçmiş gün gönderilir', async () => {
    // inceleme 2026-12-03: bugünün tarihi gönderilseydi ana pencere kendi bugün sayfasında "zaten orada" diyemez, sayfayı
    // yeniden bağlar ve gece yarısından sonra eski güne çakılı kalırdı
    const v = render(<RoutineImagesPanelPage teamId="12" day="2026-11-26" />)
    await ready()
    await act(async () => { fireEvent.click(slot('or-panel-main')) })
    expect(openRoutineInMainWindow).toHaveBeenLastCalledWith('12', null)
    v.unmount()
    or().day.mockImplementation(async () => ok(sheet({ date: '2026-11-25' })))
    render(<RoutineImagesPanelPage teamId="12" day="2026-11-25" />)
    await ready()
    await act(async () => { fireEvent.click(slot('or-panel-main')) })
    expect(openRoutineInMainWindow).toHaveBeenLastCalledWith('12', '2026-11-25')
  })
})

describe('gün sayfası tarafı (DayView)', () => {
  function renderDay() {
    return render(
      <DayView teamId={TEAM_ID} teamName={TEAM_NAME} member canManage={false} date={null} pendingOnly={false} meName={ME.name}
        onPendingChange={vi.fn()} onDateChange={vi.fn()} onEditTemplate={vi.fn()} />,
    )
  }

  it('Görsel paneli düğmesi yalnız çalışabilen ve rutini silinmemiş günde istenir', async () => {
    const view = renderDay()
    await waitFor(() => expect(slot('stub-problems')).not.toBeNull())
    expect(slot('stub-problems')).toHaveAttribute('data-images-panel', 'true')
    view.unmount()
    or().day.mockImplementation(async () => ok(sheet({ can_work: false })))
    const v2 = renderDay()
    await waitFor(() => expect(slot('stub-problems')).toHaveAttribute('data-images-panel', 'false'))
    v2.unmount()
    or().day.mockImplementation(async () => ok(sheet({ deleted: true })))
    renderDay()
    await waitFor(() => expect(slot('stub-problems')).toHaveAttribute('data-images-panel', 'false'))
  })

  it('sorun değişikliği öteki pencerelere duyurulur; öteki pencerenin iletisi günü sessizce yeniden okutur', async () => {
    renderDay()
    await waitFor(() => expect(slot('stub-problems')).not.toBeNull())
    act(() => { panelProps.current.onProblemChange({ ...P1, images: [META(1), META(2)] }) })
    await waitFor(() => expect(heard).toEqual([{ teamId: String(TEAM_ID), kind: KIND_PROBLEMS, from: expect.any(String), at: expect.any(Number) }]))
    const n = or().day.mock.calls.length
    other.postMessage({ teamId: String(TEAM_ID), kind: KIND_PROBLEMS, from: 'panel', at: 1 })
    await waitFor(() => expect(or().day.mock.calls.length).toBeGreaterThan(n))
    expect(slot('or-day-loading')).toBeNull()
    heard.length = 0
    act(() => { panelProps.current.onProblemDelete(P2.id) })
    await waitFor(() => expect(heard).toHaveLength(1))
  })
})

describe('"Ana pencerede aç" — kaydedilmemiş yanıt (inceleme 2026-12-03)', () => {
  it('sorun kartında yazılmış ama gönderilmemiş yanıt kaydedilmemiş iş sayılır (sayfa yeniden bağlanıp metin kaybolmaz)', async () => {
    resetUnsavedWorkForTests()
    or().comments.mockResolvedValue(ok({ items: [], total: 0, max: 200, body_max: 2000, can_write: true }))
    const { unmount } = render(<ProblemComments problemId={55} count={0} />)
    fireEvent.click(slot('or-problem-comments-toggle'))
    const input = await waitFor(() => {
      const el = slot('or-problem-comment-input')
      expect(el).not.toBeNull()
      return el
    })
    expect(hasUnsavedWork()).toBe(false)
    fireEvent.change(input, { target: { value: 'Bakıyorum' } })
    expect(hasUnsavedWork()).toBe(true)
    fireEvent.change(input, { target: { value: '   ' } })
    expect(hasUnsavedWork()).toBe(false)
    fireEvent.change(input, { target: { value: 'Yine' } })
    expect(hasUnsavedWork()).toBe(true)
    unmount()
    expect(hasUnsavedWork()).toBe(false)
  })
})
