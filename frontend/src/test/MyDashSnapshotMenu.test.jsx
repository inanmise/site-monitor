import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { useState } from 'react'
import { render, screen, waitFor, fireEvent } from './test-utils.jsx'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    getActivity: vi.fn(),
    teams: { directory: vi.fn() },
    mydash: { teamDashboards: vi.fn() },
  }),
}))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({
    perms: { 'monitoring.read': { view: true } }, canView: () => true, canEdit: () => false, canExecute: () => false,
    refresh: () => {}, loaded: true, failed: false, scope: { monitoring_all: false },
  }),
  PermissionsProvider: ({ children }) => children,
}))
const exp = vi.hoisted(() => ({ pdf: vi.fn(), png: vi.fn() }))
vi.mock('../components/mydash/mydashSnapshotExport.js', () => ({ exportSnapshotPdf: exp.pdf, exportSnapshotPng: exp.png }))

import { api } from '../api/client'
import { EN } from '../i18n/en.js'
import { UserPrefsContext } from '../hooks/useUserPrefs.js'
import MyDashPage from '../components/mydash/MyDashPage.jsx'

/**
 * Panom menüsü → "PDF olarak indir" / "PNG olarak indir" (P-D, 2026-12-25): yazıcı tembel yüklenir; anlık görüntü
 * ekrandaki kutuların verisinden kurulur; indirme başlamazsa ya da hazırlanamazsa başarı denmez; boş panoda kapalı.
 */
function Shell({ initial, children }) {
  const [dashboard, setDashboard] = useState(initial)
  const ctl = { ready: true, status: 'ready', prefs: {}, hydratedKeys: null, dashboard, setDashboard: (v) => { setDashboard(v); return true },
    dashboardRejected: 0, dashboardRejectCode: null, dashboardRejectStatus: null }
  return <UserPrefsContext.Provider value={ctl}>{children}</UserPrefsContext.Provider>
}
const ONE = { v: 1, name: 'Sabah vardiyası operasyon ekranı', widgets: [{ id: 'activity', type: 'activity', size: 'md' }] }
const menuTrigger = () => document.querySelector('[data-slot="mydash-boards-menu"]')
async function openMenu() {
  pressMenuTrigger(menuTrigger())
  return screen.findByRole('menu')
}

beforeEach(() => {
  vi.clearAllMocks()
  window.history.replaceState({}, '', '/?tab=mydash')
  api.getActivity.mockResolvedValue({ success: true, data: [{ id: 1, monitor_name: 'api.example.com', monitor_type: 'HTTP', action: 'CHECK',
    result_status: 'SUCCESS', activity_time: '2026-12-25T07:00:00Z' }] })
  api.teams.directory.mockResolvedValue({ success: true, data: [] })
  api.mydash.teamDashboards.mockResolvedValue({ success: true, data: { items: [], manageable: [], can_publish: false } })
  exp.pdf.mockResolvedValue(true)
  exp.png.mockResolvedValue(true)
})
afterEach(() => { window.history.replaceState({}, '', '/') })

describe('Panom anlık görüntüsü — menü', () => {
  it('PDF: ekrandaki kutuların verisiyle yazıcı çağrılır; başarı duyurulur', async () => {
    render(<Shell initial={ONE}><MyDashPage /></Shell>)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="mydash-widget"]')).toHaveLength(1))
    const menu = await openMenu()
    const pdf = menu.querySelector('[data-action="board-snapshot-pdf"]')
    const png = menu.querySelector('[data-action="board-snapshot-png"]')
    expect(pdf).toHaveTextContent(EN['mydash.snap.pdf'])
    expect(png).toHaveTextContent(EN['mydash.snap.png'])
    expect(pdf).not.toHaveAttribute('data-disabled')
    fireEvent.click(pdf)
    await waitFor(() => expect(exp.pdf).toHaveBeenCalledTimes(1))
    const [snap, t] = exp.pdf.mock.calls[0]
    expect(snap.name).toBe('Sabah vardiyası operasyon ekranı')
    expect(snap.widgets).toHaveLength(1)
    expect(snap.widgets[0].type).toBe('activity')
    expect(snap.scopeLabel).toBe(EN['mydash.scope.teams'])
    expect(t('mydash.snap.pdf')).toBe(EN['mydash.snap.pdf'])
    expect(exp.png).not.toHaveBeenCalled()
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-announce"]'))
      .toHaveTextContent(EN['mydash.snap.done'].replace('{0}', 'Sabah vardiyası operasyon ekranı')))
    expect(document.querySelector('[data-slot="mydash-board-notice"]')).toBeNull()
  })

  it('PNG: indirme başlamazsa "indirilemedi" uyarısı, başarı yok', async () => {
    exp.png.mockResolvedValue(false)
    render(<Shell initial={ONE}><MyDashPage /></Shell>)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="mydash-widget"]')).toHaveLength(1))
    fireEvent.click((await openMenu()).querySelector('[data-action="board-snapshot-png"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-board-notice"]')).toHaveAttribute('data-tone', 'danger'))
    expect(document.querySelector('[data-slot="mydash-board-notice"]')).toHaveTextContent(EN['mydash.snap.downloadFailed'])
    expect(document.querySelector('[data-slot="mydash-announce"]')).not.toHaveTextContent(EN['mydash.snap.done'].replace(' {0}', ''))
  })

  it('yazıcı hata atarsa çevrilmiş metin (tarayıcı metni değil)', async () => {
    exp.pdf.mockRejectedValue(new TypeError('Failed to fetch dynamically imported module'))
    render(<Shell initial={ONE}><MyDashPage /></Shell>)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="mydash-widget"]')).toHaveLength(1))
    fireEvent.click((await openMenu()).querySelector('[data-action="board-snapshot-pdf"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-board-notice"]')).toHaveAttribute('data-tone', 'danger'))
    expect(document.querySelector('[data-slot="mydash-board-notice"]').textContent).not.toMatch(/Failed to fetch/)
  })

  it('boş panoda iki öğe kapalı', async () => {
    render(<Shell initial={{ v: 1, widgets: [] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(menuTrigger()).not.toBeNull())
    const menu = await openMenu()
    expect(menu.querySelector('[data-action="board-snapshot-pdf"]')).toHaveAttribute('data-disabled')
    expect(menu.querySelector('[data-action="board-snapshot-png"]')).toHaveAttribute('data-disabled')
  })
})
