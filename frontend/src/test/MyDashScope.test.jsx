import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { useState } from 'react'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    me: { openAlerts: vi.fn(), alertTrend: vi.fn() },
    monitoring: { getOverview: vi.fn(), getAvailabilityWeek: vi.fn() },
    statusPage: { get: vi.fn() },
    teams: { directory: vi.fn() },
    getMe: vi.fn(),
  }),
}))

const perm = vi.hoisted(() => ({ value: {}, scope: { monitoring_all: false } }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({
    perms: perm.value, scope: perm.scope,
    canView: (r) => !!perm.value[r]?.view,
    canEdit: () => false, canExecute: () => false, refresh: () => {}, loaded: true, failed: false,
  }),
  PermissionsProvider: ({ children }) => children,
}))

import { api } from '../api/client'
import { EN } from '../i18n/en.js'
import { UserPrefsContext } from '../hooks/useUserPrefs.js'
import MyDashPage from '../components/mydash/MyDashPage.jsx'

/**
 * Panom kutu kapsamı (R3 öneri 9, 2026-12-10): kapsamlı kutu sunucuya `?team=` gönderir, başlıkta takım ADIYLA çip (sarar),
 * istemci tür süzgeci, erişimsiz takım / eski sürüm yok saydı → gri, düzenleme penceresi kapsamı kaydeder, aynı tür kapsamla
 * ikinci kez eklenir, eski sürüm kapsamı düşürünce uyarı.
 */
const LONG_TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Teknoloji / Kanal Yönetimi)'
const PERMS = { 'alerts.read': { view: true }, 'monitoring.read': { view: true } }

const setSpy = vi.fn()
const setterRef = { current: null }
function Shell({ initial = null, children }) {
  const [dashboard, setDashboard] = useState(initial)
  setterRef.current = setDashboard
  const ctl = { ready: true, status: 'ready', prefs: {}, dashboard, setDashboard: setSpy }
  return <UserPrefsContext.Provider value={ctl}>{children}</UserPrefsContext.Provider>
}
const widgetById = (n) => document.querySelectorAll('[data-slot="mydash-widget"]')[n]
const lastDoc = () => setSpy.mock.calls.at(-1)[0]

beforeEach(() => {
  vi.clearAllMocks()
  setSpy.mockImplementation((v) => { setterRef.current?.(v); return true })
  window.history.replaceState({}, '', '/?tab=mydash')
  perm.value = PERMS
  perm.scope = { monitoring_all: false }
  api.teams.directory.mockResolvedValue({ success: true, data: [{ id: 5, name: LONG_TEAM, active: true }, { id: 6, name: 'Ödeme', active: true }] })
  api.getMe.mockResolvedValue({ success: true, username: 'u', view_team_ids: [5, 6] })
  api.monitoring.getOverview.mockResolvedValue({ success: true, data: { totals: { active: 3 }, types: [{ type: 'http' }, { type: 'ping' }], monitors: [
    { type: 'http', id: 1, team_id: 5, active: true, deleted: false, status: 'down', checks_window: 10, failed_window: 2 },
    { type: 'ping', id: 2, team_id: 6, active: true, deleted: false, status: 'up', checks_window: 10, failed_window: 0 },
    { type: 'http', id: 3, team_id: 6, active: true, deleted: false, status: 'up', checks_window: 10, failed_window: 0 },
  ] } })
})
afterEach(() => { window.history.replaceState({}, '', '/') })

describe('Panom kutu kapsamı', () => {
  it('kapsamlı alarm kutusu ?team= gönderir, çip takım adıyla; aynı tür kapsamsız da durur', async () => {
    api.me.openAlerts.mockImplementation((fresh, opts) => Promise.resolve({ success: true, data: opts?.team
      ? { total: 1, scope_teams: [5], scope_dropped: 0, tabs: { http: { count: 1, levels: { critical: 1 } } } }
      : { total: 4, tabs: { http: { count: 4, levels: { warning: 4 } } } } }))
    render(<Shell initial={{ v: 1, widgets: [
      { id: 'alerts-open', type: 'alerts_open', size: 'md' },
      { id: 'alerts-open-2', type: 'alerts_open', size: 'md', scope: { team_ids: [5] } },
    ] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(api.me.openAlerts).toHaveBeenCalledWith(false, { team: '5' }))
    expect(api.me.openAlerts).toHaveBeenCalledWith(false)
    await waitFor(() => expect(widgetById(1).querySelector('[data-slot="mydash-scope-chip"]')).toHaveTextContent(LONG_TEAM))
    await waitFor(() => expect(widgetById(1).querySelector('[data-slot="mydash-alerts-total"]')).toHaveTextContent('1'))
    expect(widgetById(0).querySelector('[data-slot="mydash-scope-chips"]')).toBeNull()
    expect(widgetById(0).querySelector('[data-slot="mydash-alerts-total"]')).toHaveTextContent('4')
  })

  it('istenen takımların hiçbiri görülmüyor → gri "erişim yok"; eski sürüm kapsamı yok saydı → gri, sayı yok', async () => {
    api.me.openAlerts.mockResolvedValue({ success: true, data: { total: 0, scope_teams: [], scope_dropped: 1, tabs: {} } })
    const { unmount } = render(<Shell initial={{ v: 1, widgets: [{ id: 'a', type: 'alerts_open', size: 'md', scope: { team_ids: [99] } }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-scope-gate"]')).toHaveAttribute('data-state', 'noAccess'))
    expect(widgetById(0)).toHaveAttribute('data-tone', 'muted')
    expect(widgetById(0).textContent).toContain(EN['mydash.wscope.gate.noAccess'])
    unmount()
    api.me.openAlerts.mockResolvedValue({ success: true, data: { total: 7, tabs: { http: { count: 7, levels: { critical: 7 } } } } })
    render(<Shell initial={{ v: 1, widgets: [{ id: 'a', type: 'alerts_open', size: 'md', scope: { team_ids: [6] } }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-scope-gate"]')).toHaveAttribute('data-state', 'ignored'))
    expect(widgetById(0)).toHaveAttribute('data-tone', 'muted')
    expect(widgetById(0).querySelector('[data-slot="mydash-alerts-total"]')).toBeNull()
  })

  it('izleme sağlığı istemcide süzülür: takım 6 + tür http → 1 izleme, sağlıklı', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'm', type: 'monitor_health', size: 'md', scope: { team_ids: [6], types: ['http'] } }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgetById(0).querySelector('[data-slot="mydash-monitor-healthy"]')).toHaveTextContent('100'))
    expect(widgetById(0)).toHaveAttribute('data-tone', 'success')
    await waitFor(() => expect([...widgetById(0).querySelectorAll('[data-slot="mydash-scope-chip"]')].map((c) => c.textContent))
      .toEqual(['Ödeme', EN['nav.http']]))
  })

  it('düzenleme: Kapsam penceresi tür seçer ve kaydeder; aynı türün kapsamlı kopyası katalogdan eklenir', async () => {
    api.me.openAlerts.mockResolvedValue({ success: true, data: { total: 0, tabs: {} } })
    render(<Shell initial={{ v: 1, widgets: [{ id: 'm', type: 'monitor_health', size: 'md' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgetById(0)).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(widgetById(0).querySelector('[data-slot="mydash-scope-edit"]'))
    const dlg = await screen.findByRole('dialog')
    fireEvent.click(within(dlg).getByRole('button', { name: EN['nav.ping'] }))
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wscope.save'] }))
    await waitFor(() => expect(lastDoc().widgets[0]).toEqual({ id: 'm', type: 'monitor_health', size: 'md', scope: { types: ['ping'] } }))

    // Katalogdan aynı tür → kapsam penceresi (ekle kipi); kapsamsız eklemek reddedilir, takımla eklenir
    fireEvent.click(document.querySelector('[data-slot="mydash-add"]'))
    const cat = await screen.findByRole('dialog')
    fireEvent.click(within(cat).getByRole('button', { name: EN['mydash.wscope.addCopyAria'].replace('{0}', EN['mydash.w.monitor_health']) }))
    const add = await screen.findByRole('dialog')
    expect(within(add).getByText(EN['mydash.wscope.addIntro'])).toBeInTheDocument()
    fireEvent.click(within(add).getByRole('button', { name: EN['nav.ping'] }))
    fireEvent.click(within(add).getByRole('button', { name: EN['mydash.wscope.addSave'] }))
    expect(within(add).getByRole('alert')).toHaveTextContent(EN['mydash.wscope.duplicate'])
    fireEvent.click(within(add).getByRole('button', { name: EN['nav.http'] }))
    fireEvent.click(within(add).getByRole('button', { name: EN['mydash.wscope.addSave'] }))
    await waitFor(() => expect(lastDoc().widgets).toHaveLength(2))
    expect(lastDoc().widgets[1].scope).toEqual({ types: ['http', 'ping'] })
  })

  it('eski sürüm kapsamı düşürdü → uyarı bandı', async () => {
    // Sunucunun döndürdüğü belge kapsamsız (eski sürüm normalizeDashboard alanı bilmez)
    setSpy.mockImplementation((v) => { setterRef.current?.({ ...v, widgets: v.widgets.map(({ scope, ...rest }) => rest) }); return true })
    render(<Shell initial={{ v: 1, widgets: [{ id: 'm', type: 'monitor_health', size: 'md' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgetById(0)).toBeTruthy())
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(widgetById(0).querySelector('[data-slot="mydash-scope-edit"]'))
    const dlg = await screen.findByRole('dialog')
    fireEvent.click(within(dlg).getByRole('button', { name: EN['nav.http'] }))
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wscope.save'] }))
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-scope-lost"]')).toBeTruthy())
  })
})
