import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, fireEvent, waitFor, act } from './test-utils.jsx'

/**
 * Nöbet Rutinleri — gün sayfası: yerel sorun değişikliği ile süren sessiz yoklama (inceleme 2026-12-24). Sorun eklenmeden ÖNCE
 * başlamış bir yoklamanın geç yanıtı (yeni sorunu bilmez) yeni sorunu silmez: sorun eklenince yeniden okuma sırayı ilerletir,
 * süren yoklama düşer, sunucunun güncel hâli yazılır.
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
vi.mock('../components/oncallroutine/ProblemsPanel.jsx', () => ({
  default: (p) => (
    <div data-slot="stub-problems" data-total={String(p.total)}
      data-ids={(p.problems || []).map((x) => x.id).join(',')} />
  ),
}))
const sync = vi.hoisted(() => ({ cbs: [] }))
vi.mock('../components/oncallroutine/routineImageSync.js', () => ({
  onProblemsChanged: (teamId, cb) => {
    sync.cbs.push(cb)
    return () => { sync.cbs = sync.cbs.filter((c) => c !== cb) }
  },
  postProblemsChanged: vi.fn(),
}))
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  getRecentFailures: () => [],
  api: withApiFallback({
    oncallRoutines: {
      day: vi.fn(), signals: vi.fn(), createProblem: vi.fn(), uploadProblemImage: vi.fn(), template: vi.fn(),
      events: vi.fn(), calendar: vi.fn(),
      problemImageUrl: (id, imageId) => `/api/oncall-routines/problems/${id}/images/${imageId}`,
    },
  }),
}))

import { api } from '../api/client'
import DayView from '../components/oncallroutine/DayView.jsx'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import {
  KEY, ME, TEAM_ID, TEAM_NAME, buildDaySheet, buildProblem, buildSignals, buildTemplateResponse, deferred, ok,
} from './helpers/oncallRoutineFixtures.js'

const or = () => api.oncallRoutines
const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const row = (key) => document.querySelector(`[data-slot="or-task"][data-key="${key}"]`)
const problems = () => slot('stub-problems')

beforeEach(() => {
  for (const n of ['day', 'signals', 'createProblem', 'uploadProblemImage', 'template', 'events', 'calendar']) or()[n].mockReset()
  sync.cbs = []
  localStorage.clear()
  localStorage.setItem(LANG_STORAGE_KEY, 'tr')
  or().signals.mockImplementation(() => Promise.resolve(ok(buildSignals())))
  or().template.mockImplementation(() => Promise.resolve(ok(buildTemplateResponse())))
  or().events.mockImplementation(() => Promise.resolve(ok({ items: [], has_more: false })))
})
afterEach(() => { vi.restoreAllMocks() })

describe('DayView — sorun eklenmeden önce başlamış yoklama yeni sorunu silmez', () => {
  it('geç gelen eski yanıt düşer; sorun eklenince yeniden okuma güncel hâli getirir', async () => {
    const created = buildProblem({ id: 77, note: 'Yeni sorun: disk doluyor', task_id: 't-errors', day: '2026-11-26' })
    const stale = deferred()
    or().day
      .mockResolvedValueOnce(ok(buildDaySheet()))
      // sessiz yoklama (sorundan ÖNCE başladı) — yanıtı yeni sorunu bilmez
      .mockReturnValueOnce(stale.promise)
      // sorun eklendikten sonraki yeniden okuma — sunucu yeni sorunu bilir
      .mockImplementation(() => Promise.resolve(ok(buildDaySheet({
        open_problems: [created, buildProblem()], open_problems_total: 2,
      }))))
    or().createProblem.mockResolvedValue(ok({ problem: created }))
    render(<DayView teamId={TEAM_ID} teamName={TEAM_NAME} member canManage={false} date={null} pendingOnly={false}
      meName={ME.name} onPendingChange={vi.fn()} onDateChange={vi.fn()} onEditTemplate={vi.fn()} />)
    await waitFor(() => expect(slot('or-day')).not.toBeNull())
    expect(problems().dataset.total).toBe('1')
    // Başka pencere değişiklik duyurdu → sessiz yoklama başlar (yanıt bekliyor)
    expect(sync.cbs.length).toBeGreaterThan(0)
    act(() => { for (const cb of sync.cbs) cb() })
    expect(or().day).toHaveBeenCalledTimes(2)
    // Görev satırından sorun eklenir
    fireEvent.click(row(KEY.errors).querySelector('[data-slot="or-task-problem"]'))
    await waitFor(() => expect(slot('or-problem-note')).not.toBeNull())
    fireEvent.change(slot('or-problem-note'), { target: { value: 'Yeni sorun: disk doluyor' } })
    await act(async () => { fireEvent.click(slot('or-problem-save')) })
    await waitFor(() => expect(problems().dataset.total).toBe('2'))
    expect(problems().dataset.ids.split(',')).toContain('77')
    // Sorun eklenince yeniden okuma gitti (sırayı ilerletti)
    await waitFor(() => expect(or().day).toHaveBeenCalledTimes(3))
    // Eski yoklama ŞİMDİ döner: yeni sorunu bilmeyen yanıt yazılmaz
    await act(async () => { stale.resolve(ok(buildDaySheet())) })
    await act(async () => { await Promise.resolve() })
    expect(problems().dataset.total).toBe('2')
    expect(problems().dataset.ids.split(',')).toContain('77')
  })
})
