import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'
import PortMonitorPage from '../components/PortMonitorPage.jsx'
import { EN } from '../i18n/en.js'

/**
 * Kuantum geçişi paket K-B: port izlemesinin detay penceresinde SSH PQ denetimi düğmesi YALNIZ port 22'deki
 * TCP / BANNER izlemesinde ve tetik ucunun kapısı (`can_check`) açıkken çizilir; tıklayınca pencere açılır ama
 * denetim kendiliğinden koşmaz.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  formatDateOnly: (s) => s ?? '',
  api: withApiFallback({
    monitoring: {
      listGroups: vi.fn(() => Promise.resolve({ success: true, data: [] })),
      getPortMonitors: vi.fn(),
      getCheckHistory: vi.fn(),
      getCheckHistoryCsvUrl: vi.fn(() => '#'),
      getPortResponseSeries: vi.fn(),
      getMonitorNotes: vi.fn(),
      portSshPq: vi.fn(),
    },
    admin: { getTeams: vi.fn(), getAlerts: vi.fn() },
  }),
}))
import { api } from '../api/client'

const base = {
  id: 1, name: 'jump', host: '10.0.0.22', team_name: 'SY-A', group_name: 'Ops', tags: 'prod',
  port: 22, protocol: 'TCP', status: 'open', response_ms: 3, active: true, can_check: true,
  interval_seconds: 60, timeout_ms: 5000, checked_at: '2026-12-24T00:00:00',
}

async function openDetail(monitor) {
  api.monitoring.getPortMonitors.mockResolvedValue({ success: true, data: [monitor] })
  render(<PortMonitorPage systemRole="ADMIN" teamId={5} teamName="SY-A" />)
  fireEvent.click(await screen.findByText(monitor.host))
  return screen.findByRole('dialog')
}

describe('Port izlemesi — SSH kuantum denetimi düğmesi', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    api.monitoring.getCheckHistory.mockResolvedValue({ success: true, data: {
      items: [], counts: { total: 0, fail: 0 }, buckets: [], alerts: [],
      range: { from: '2026-01-01T00:00:00', to: '2026-01-02T00:00:00' }, total: 0, page: 0, size: 50 } })
    api.admin.getTeams.mockResolvedValue({ success: true, data: [{ id: 3, name: 'SY-A' }] })
  })

  it('port 22 TCP + can_check → düğme var; tıklayınca pencere açılır, istek gitmez', async () => {
    await openDetail(base)
    const btn = await waitFor(() => { const b = document.querySelector('[data-slot="sshpq-open"]'); expect(b).not.toBeNull(); return b })
    expect(btn).toHaveAccessibleName(EN['sshpq.open'])
    fireEvent.click(btn)
    await waitFor(() => expect(document.querySelector('[data-slot="sshpq-dialog"]')).not.toBeNull())
    expect(document.querySelector('[data-slot="sshpq-dialog"]')).toHaveAttribute('data-phase', 'idle')
    expect(api.monitoring.portSshPq).not.toHaveBeenCalled()
  })

  it('port 22 BANNER da uygundur', async () => {
    await openDetail({ ...base, protocol: 'BANNER' })
    await waitFor(() => expect(document.querySelector('[data-slot="sshpq-open"]')).not.toBeNull())
  })

  it.each([
    ['port 25', { port: 25 }],
    ['UDP', { protocol: 'UDP' }],
    ['HTTP', { protocol: 'HTTP' }],
    ['can_check yok', { can_check: false }],
  ])('%s → düğme yok', async (_label, over) => {
    await openDetail({ ...base, ...over })
    await waitFor(() => expect(document.querySelector('[data-slot="port-endpoint"], .port-ep')).not.toBeNull())
    expect(document.querySelector('[data-slot="sshpq-open"]')).toBeNull()
  })
})
