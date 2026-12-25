import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'
import { useState } from 'react'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { withSidebar } from './helpers/sidebar.jsx'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../hooks/use-mobile.js', () => ({ useIsMobile: () => false }))
vi.mock('../api/client', () => ({
  formatDate: (s) => String(s ?? ''),
  formatDateSec: (s) => String(s ?? ''),
  api: withApiFallback({ me: { inbox: vi.fn(), inboxHistory: vi.fn() } }),
}))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({ perms: {}, scope: null, canView: () => false, canEdit: () => false, canExecute: () => false, refresh: () => {}, loaded: true, failed: false }),
  PermissionsProvider: ({ children }) => children,
}))

import { api } from '../api/client'
import { EN } from '../i18n/en.js'
import { TR } from '../i18n/tr.js'
import InboxBell from '../components/InboxBell.jsx'
import { KIND_META, TASK_KINDS, TASK_VIEW_KINDS, isInfoOnly, isTaskItem, routineCountText } from '../components/inbox/inboxModel.js'
import { UserPrefsContext } from '../hooks/useUserPrefs.js'
import MyDashPage from '../components/mydash/MyDashPage.jsx'
import { DEFAULT_TYPES, NOC_PRESET, STAT_PRESET, WIDGET_CATALOG, addableTypes } from '../components/mydash/myDashModel.js'
import { WIDGETS } from '../components/mydash/widgets.jsx'
import { myTasks, inboxForTasks } from '../components/mydash/myTasksWidget.jsx'
import { clearSharedFetches } from '../utils/sharedFetch.js'

/**
 * "Görevlerim" (2026-12-03, D1): bildirim kutusunda kişiye düşen işler (onay / geciken aksiyon / başlayacak nöbet /
 * iletilen alarm + haftalık rapor işleri) ve Panom "Bana düşenler" kutusu. Bağlantısız satır tıklanınca yalnız okundu
 * sayılır (gezinme yok); hiç iş yokken kutu NÖTR (yeşil değil).
 */
const JAVA = path.resolve(__dirname, '../../../backend/src/main/java/com/sitemonitor/service/InboxTaskService.java')
const noon = () => { const d = new Date(); d.setHours(12, 0, 0, 0); return d }
const HOUR = 3_600_000
const iso = (msAgo) => new Date(Date.now() - msAgo).toISOString().slice(0, 19)
const LONG = 'Dijital Kanallar Uygulama Destek ve Nöbet Ekibi (Bireysel İnternet Bankacılığı — Canlı Ortam)'
const tasks = () => [
  { key: 'alert:9', kind: 'alert_open', level: 'CRITICAL', title: 'down.example.com', sub: 'HTTP_DOWN', at: iso(HOUR), started_at: iso(HOUR), tab: 'alerthistory', params: { alert: 9 } },
  { key: 'approval:5:x', kind: 'approval_pending', level: 'WARNING', title: 'Mobil Şube', sub: '2026-11', at: iso(2 * HOUR), tab: 'channelreports',
    params: { te_view: 'report', te_ch: 3, te_rep: 5 }, team_id: 1, team_name: LONG },
  { key: 'action:7:2026-12-01', kind: 'action_overdue', level: 'HIGH', title: 'Yedek hattı test et', sub: 'Ödeme kesintisi', at: '2026-12-01T00:00:00',
    tab: 'incident-history', params: { ih_view: 'actions', ih_amine: '1', ih_aover: '1' } },
  { key: 'oncall:1:x', kind: 'oncall_upcoming', level: 'INFO', title: 'Takım A', sub: 'override', at: iso(-3 * HOUR), started_at: iso(-3 * HOUR),
    ended_at: iso(-27 * HOUR), tab: null, params: {} },
  { key: 'fwd:12:4', kind: 'forward_received', level: 'CRITICAL', title: 'pay.example.com', sub: 'HTTP_DOWN', at: iso(30 * 60_000), tab: null, params: {},
    team_id: 2, team_name: 'Ödeme' },
  { key: 'weekly:due', kind: 'weekly_due', level: 'WARNING', title: 'Haftalık rapor', at: iso(10 * 60_000), tab: 'weekly', params: {} },
]

describe('model', () => {
  it('TASK_KINDS = sunucu InboxTaskService.KINDS (aynı sıra); her türün ikonu ve TR + EN etiketi var', () => {
    const src = fs.readFileSync(JAVA, 'utf8')
    const m = /KINDS = List\.of\(([^)]*)\)/.exec(src)
    expect(m).not.toBeNull()
    expect([...m[1].matchAll(/"([^"]+)"/g)].map((x) => x[1])).toEqual([...TASK_KINDS])
    for (const k of TASK_KINDS) {
      expect(KIND_META[k]).toBeTruthy()
      for (const d of [TR, EN]) expect(d[`inbox.kind.${k}`], k).toBeTruthy()
    }
    for (const k of ['weekly_due', 'weekly_approval', 'weekly_rejected']) expect(TASK_VIEW_KINDS.has(k)).toBe(true)
    expect(isTaskItem({ kind: 'alert_open' })).toBe(false)
    expect(isInfoOnly({ kind: 'oncall_upcoming', tab: null })).toBe(true)
  })
})

describe('bildirim kutusu — Görevlerim', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorage.clear()
    vi.useFakeTimers({ toFake: ['Date'] }); vi.setSystemTime(noon())
    api.me.inbox.mockResolvedValue({ success: true, data: tasks() })
  })
  afterEach(() => { vi.useRealTimers() })

  const openTasks = async () => {
    render(withSidebar(<InboxBell username="u1" />))
    await waitFor(() => expect(api.me.inbox).toHaveBeenCalled())
    fireEvent.click(screen.getByRole('button', { name: /^(Bildirimler|Notifications)$/ }))
    const dlg = screen.getByRole('dialog')
    pressMenuTrigger(within(dlg).getByRole('tab', { name: /My tasks|Görevlerim/ }))
    return dlg
  }

  it('sekme yalnız görev türlerini gösterir (açık alarm yok); sayaç; okunur alt metinler; uzun takım adı tam', async () => {
    const dlg = await openTasks()
    const tab = within(dlg).getByRole('tab', { name: /My tasks|Görevlerim/ })
    expect(tab.textContent.trim()).toMatch(/5$/)
    const rows = [...dlg.querySelectorAll('[role="tabpanel"]:not([hidden]) [data-inbox-row]')]
    expect(rows.map((r) => r.getAttribute('data-inbox-row'))).not.toContain('alert_open')
    expect(rows).toHaveLength(5)
    const fwd = rows.find((r) => r.getAttribute('data-inbox-row') === 'forward_received')
    expect(fwd.textContent).toMatch(/Open alarm forwarded to you · HTTP down|Open alarm forwarded to you · /)
    expect(fwd.textContent).not.toMatch(/HTTP_DOWN/)
    expect(fwd.querySelector('[data-slot="inbox-row-info"]')).toHaveTextContent(/can't open this alarm/)
    expect(fwd.textContent).toMatch(/CRITICAL/)
    const oc = rows.find((r) => r.getAttribute('data-inbox-row') === 'oncall_upcoming')
    expect(oc.textContent).toMatch(/on-call override/)
    expect(oc.textContent).toMatch(/Starts: /)
    expect(oc.textContent).toMatch(/Ends: /)
    const act = rows.find((r) => r.getAttribute('data-inbox-row') === 'action_overdue')
    expect(act.querySelector('[data-slot="inbox-row-time"]')).toHaveTextContent(/Due: 01 Dec 2026/)
    const ap = rows.find((r) => r.getAttribute('data-inbox-row') === 'approval_pending')
    expect(ap.textContent).toMatch(/Period 2026-11/)
    expect(ap.textContent).toContain(LONG)
  })

  it('bağlantısız satır (nöbet) tıklanınca gezinmez, panel açık kalır ve okundu sayılır; bağlantılı satır gezinir', async () => {
    const nav = vi.fn(); window.addEventListener('sm:navigate', nav)
    const dlg = await openTasks()
    const oc = dlg.querySelector('[role="tabpanel"]:not([hidden]) [data-inbox-row="oncall_upcoming"] [data-inbox-open]')
    fireEvent.click(oc)
    expect(nav).not.toHaveBeenCalled()
    expect(screen.getByRole('dialog')).toBeInTheDocument()
    expect(JSON.parse(localStorage.getItem('inbox-seen:u1'))).toContain('oncall:1:x')
    fireEvent.click(dlg.querySelector('[role="tabpanel"]:not([hidden]) [data-inbox-row="approval_pending"] [data-inbox-open]'))
    expect(nav).toHaveBeenCalledTimes(1)
    expect(nav.mock.calls[0][0].detail).toMatchObject({ tab: 'channelreports', params: { te_view: 'report', te_ch: 3, te_rep: 5 } })
    window.removeEventListener('sm:navigate', nav)
  })

  it('bilinmeyen ≠ yok (2026-12-10): okunamayan tür varken "iş yok" denmez; bant türleri adlandırır + yeniden dene', async () => {
    api.me.inbox.mockResolvedValue({ success: true, data: [tasks()[0]], tasks_partial: true, tasks_unreadable: ['approval_pending', 'oncall_upcoming'] })
    const dlg = await openTasks()
    const band = dlg.querySelector('[data-slot="inbox-tasks-partial"]')
    expect(band).not.toBeNull()
    expect(band.textContent).toMatch(/reports awaiting approval, upcoming on-call/)
    expect(within(dlg).queryByText('No pending tasks for you')).toBeNull()
    const before = api.me.inbox.mock.calls.length
    fireEvent.click(within(band).getByRole('button', { name: 'Try again' }))
    await waitFor(() => expect(api.me.inbox.mock.calls.length).toBeGreaterThan(before))
  })

  it('görev yoksa açıklayıcı boş durum', async () => {
    api.me.inbox.mockResolvedValue({ success: true, data: [tasks()[0]] })
    const dlg = await openTasks()
    expect(within(dlg).getByText('No pending tasks for you')).toBeInTheDocument()
  })
})

describe('Panom — Bana düşenler', () => {
  const setSpy = vi.fn()
  function Shell({ children }) {
    const [dashboard] = useState({ v: 1, widgets: [{ id: 'mt', type: 'my_tasks', size: 'md' }] })
    return <UserPrefsContext.Provider value={{ ready: true, status: 'ready', prefs: {}, dashboard, setDashboard: setSpy }}>{children}</UserPrefsContext.Provider>
  }
  const widget = () => document.querySelector('[data-slot="mydash-widget"][data-type="my_tasks"]')
  beforeEach(() => {
    vi.clearAllMocks()
    clearSharedFetches()
    window.history.replaceState({}, '', '/?tab=mydash')
  })
  afterEach(() => { window.history.replaceState({}, '', '/') })

  it('katalogda (herkese), çizim kaydında; varsayılanda / hazır düzenlerde YOK; TR + EN metin', () => {
    expect(WIDGET_CATALOG.find((x) => x.type === 'my_tasks')).toMatchObject({ size: 'md', tab: null, perm: null })
    expect(WIDGETS.my_tasks).toBeTruthy()
    expect(addableTypes([], () => false)).toContain('my_tasks')
    expect(DEFAULT_TYPES).not.toContain('my_tasks')
    expect(NOC_PRESET.map((w) => w.type)).not.toContain('my_tasks')
    expect(STAT_PRESET.map((w) => w.type)).not.toContain('my_tasks')
    for (const d of [EN, TR]) { expect(d['mydash.w.my_tasks']).toBeTruthy(); expect(d['mydash.wd.my_tasks']).toBeTruthy() }
  })

  it('myTasks: liste okunamadıysa bilinmiyor; yalnız görev satırları; sınır + "N daha"', () => {
    expect(myTasks(null, 5).known).toBe(false)
    const s = myTasks(tasks(), 3)
    expect(s).toMatchObject({ known: true, total: 5, more: 2 })
    expect(s.rows.map((r) => r.kind)).toEqual(['approval_pending', 'action_overdue', 'oncall_upcoming'])
  })

  it('görev satırları; bağlantılı satır tıklanınca gider, bağlantısız satır düğme değil; ton uyarı', async () => {
    api.me.inbox.mockResolvedValue({ success: true, data: tasks() })
    const nav = vi.fn(); window.addEventListener('sm:navigate', nav)
    render(<Shell><MyDashPage /></Shell>)
    await waitFor(() => expect(widget()?.querySelector('[data-slot="mydash-tasks-list"]')).not.toBeNull())
    expect(widget()).toHaveAttribute('data-tone', 'warning')
    const rows = [...widget().querySelectorAll('[data-slot="mydash-task"]')]
    expect(rows.length).toBeGreaterThanOrEqual(5)
    const oncall = rows.find((r) => r.textContent.includes('Takım A'))
    expect(oncall.querySelector('button')).toBeNull()
    fireEvent.click(rows.find((r) => r.textContent.includes('Mobil Şube')).querySelector('button'))
    expect(nav.mock.calls.at(-1)[0].detail).toMatchObject({ tab: 'channelreports' })
    window.removeEventListener('sm:navigate', nav)
  })

  it('inboxForTasks / myTasks: alan yoksa bugünkü davranış; tasks_partial varsa partial + türler', () => {
    expect(inboxForTasks({ success: true, data: [] })).toMatchObject({ data: { items: [], unreadable: [] } })
    expect(inboxForTasks({ success: false, error: 'x' })).toEqual({ success: false, error: 'x' })
    expect(inboxForTasks({ success: true, data: [], tasks_unreadable: ['x'] }).data.unreadable).toEqual([])   // bayraksız yok sayılır
    const d = inboxForTasks({ success: true, data: tasks(), tasks_partial: true, tasks_unreadable: ['action_overdue', 7] }).data
    expect(myTasks(d, 3)).toMatchObject({ known: true, partial: true, unreadable: ['action_overdue'], total: 5 })
    expect(myTasks([], 3)).toMatchObject({ known: true, partial: false, total: 0 })
  })

  it('okunamayan tür varken kutu "iş yok" DEMEZ: nötr, "bazı görevler okunamadı" + yeniden dene', async () => {
    api.me.inbox.mockResolvedValue({ success: true, data: [], tasks_partial: true, tasks_unreadable: ['action_overdue'] })
    render(<Shell><MyDashPage /></Shell>)
    await waitFor(() => expect(widget()?.querySelector('[data-slot="mydash-tasks-partial"]')).not.toBeNull())
    expect(widget().textContent).toMatch(/overdue actions/)
    expect(widget().textContent).not.toMatch(/No report awaiting approval/)
    expect(widget().getAttribute('data-tone')).not.toBe('success')
    const before = api.me.inbox.mock.calls.length
    fireEvent.click(widget().querySelector('[data-action="tasks-retry"]'))
    await waitFor(() => expect(api.me.inbox.mock.calls.length).toBeGreaterThan(before))
  })

  it('hiç görev yoksa NÖTR (yeşil değil); okuma hatası yeşil göstermez', async () => {
    api.me.inbox.mockResolvedValue({ success: true, data: [] })
    render(<Shell><MyDashPage /></Shell>)
    await waitFor(() => expect(widget()?.textContent).toMatch(/No report awaiting approval/))
    expect(widget().getAttribute('data-tone')).not.toBe('success')
  })

  it('hatırlatma satırı bitiş gününü okunur yazar (sub = İstanbul günü), ham ISO göstermez (2026-12-24)', async () => {
    api.me.inbox.mockResolvedValue({ success: true, data: [
      { key: 'reminder_due:7', kind: 'reminder_due', level: 'WARNING', title: 'SSL sözleşmesi yenile', sub: '2026-12-24',
        at: '2026-12-23T22:30:00Z', tab: 'reminders', params: { rm_id: '7' } },
    ] })
    render(<Shell><MyDashPage /></Shell>)
    await waitFor(() => expect(widget()?.querySelector('[data-slot="mydash-task"]')?.textContent).toMatch(/SSL sözleşmesi yenile/))
    const row = widget().querySelector('[data-slot="mydash-task"]')
    expect(row.textContent).toMatch(/Due: 24 Dec 2026/)
    expect(row.textContent).not.toContain('2026-12-24')
  })

  it('rutin ataması satırı: görev sayısı + gün okunur, ham ISO yok; tek görev tekil (N-C)', async () => {
    api.me.inbox.mockResolvedValue({ success: true, data: [
      { key: 'routine-assigned:7:2026-12-24:3', kind: 'routine_assigned', level: 'INFO', title: 'Ödeme Kanalları Ekibi',
        sub: '3', at: '2026-12-24T00:00:00', tab: 'oncallroutines', params: { or_team: '7', or_view: 'today' } },
    ] })
    render(<Shell><MyDashPage /></Shell>)
    await waitFor(() => expect(widget()?.querySelector('[data-slot="mydash-task"]')?.textContent).toMatch(/Ödeme Kanalları Ekibi/))
    const row = widget().querySelector('[data-slot="mydash-task"]')
    expect(row.textContent).toMatch(/3 pending tasks/)
    const tt = (k, n) => `${k}:${n}`
    expect(routineCountText('1', tt)).toBe('inbox.routineTasks.one:1')
    expect(routineCountText('0', tt)).toBeNull()
    expect(routineCountText('x', tt)).toBeNull()
    expect(row.textContent).toMatch(/24 Dec 2026/)
    expect(row.textContent).not.toContain('2026-12-24')
  })
})
