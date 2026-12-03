import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, waitFor, within, fireEvent } from './test-utils.jsx'

/**
 * "Alarmı aç ve üstlen" (2026-12-03, D1): e-postadaki ikinci düğme `?tab=alerthistory&alert=<id>&act=ack`. Kural:
 * alarm detayı açılır; kişi o alarmda işlem yapabiliyorsa sahiplenme penceresi HAZIR gelir (not + onay kişide) —
 * kendiliğinden ASLA onaylanmaz; yapamıyorsa yalnız detay + neden. `act` tek kullanımlık (URL'den silinir).
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => String(s ?? ''),
  api: withApiFallback({
    admin: {
      getAlerts: vi.fn(),
      getAlert: vi.fn(),
      getTeams: vi.fn(),
      getAlertNotifications: vi.fn(),
      getAlertPushDeliveries: vi.fn(),
      acknowledgeAlert: vi.fn(),
      getAlertsCsvUrl: vi.fn(() => '/api/admin/alerts/export'),
    },
  }),
}))
import { api } from '../api/client'
import AlertHistory from '../components/admin/AlertHistory.jsx'

const OPEN = {
  id: 70, domain: 'pay.example.com', alert_type: 'HTTP_DOWN', alert_level: 'CRITICAL', resolved: false, acknowledged: false,
  created_at: '2026-12-03T08:00:00', team_id: 1, message: 'HTTP yanıt vermiyor',
}
const setUrl = (qs) => window.history.replaceState({}, '', `/?${qs}`)

function stubList(data, extra = {}) {
  api.admin.getAlerts.mockImplementation(async (p) => {
    if (p?.size === 1) return { success: true, data: [], total: 0, level_counts: {}, ...extra }
    return { success: true, data, total: data.length, page: 0, size: 20, ...extra }
  })
}

beforeEach(() => {
  vi.clearAllMocks()
  api.admin.getTeams.mockResolvedValue({ success: true, data: [] })
  api.admin.getAlertNotifications.mockResolvedValue({ success: true, data: [] })
  api.admin.getAlertPushDeliveries.mockResolvedValue({ success: true, data: [] })
  api.admin.getAlert.mockResolvedValue({ success: false })
})
afterEach(() => setUrl('tab=alerthistory'))

const detailOpen = (id) => document.querySelector(`[data-slot="alert-detail"][data-alert-id="${id}"]`)

describe('act=ack derin bağlantısı', () => {
  it('işlem yapabilen: detay açılır + sahiplenme penceresi hazır; onay KENDİLİĞİNDEN gitmez; act ve alert URL\'den silinir', async () => {
    stubList([OPEN])
    setUrl('tab=alerthistory&alert=70&act=ack')
    render(<AlertHistory urlSync />)
    const dlg = await screen.findByRole('dialog', { name: 'Acknowledge alert' })
    expect(dlg.querySelector('[data-slot="action-note-target"]')).toHaveTextContent('pay.example.com')
    await waitFor(() => expect(window.location.search).not.toMatch(/act=/))
    expect(window.location.search).not.toMatch(/alert=/)
    expect(api.admin.acknowledgeAlert).not.toHaveBeenCalled()
    // Vazgeç → hiçbir istek gitmez, pencere bir daha kendiliğinden açılmaz (tek kullanımlık)
    fireEvent.click(within(dlg).getByRole('button', { name: /Cancel|İptal/ }))
    await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Acknowledge alert' })).toBeNull())
    expect(api.admin.acknowledgeAlert).not.toHaveBeenCalled()
  })

  it('listede olmayan alarm tekil uçtan açılır ve pencere yine hazırlanır', async () => {
    stubList([])
    api.admin.getAlert.mockResolvedValue({ success: true, data: { ...OPEN, id: 71 } })
    setUrl('tab=alerthistory&alert=71&act=ack')
    render(<AlertHistory urlSync />)
    await screen.findByRole('dialog', { name: 'Acknowledge alert' })
    expect(api.admin.getAlert).toHaveBeenCalledWith('71')
    expect(api.admin.acknowledgeAlert).not.toHaveBeenCalled()
  })

  it('eylem izni yok (can_act=false): yalnız detay + "üstlenme yetkiniz yok" bilgisi, pencere AÇILMAZ', async () => {
    stubList([OPEN], { can_act: false })
    setUrl('tab=alerthistory&alert=70&act=ack')
    render(<AlertHistory urlSync />)
    await waitFor(() => expect(detailOpen(70)).not.toBeNull())
    expect(await screen.findByText(/can't take over this alarm/)).toBeInTheDocument()
    expect(screen.queryByRole('dialog', { name: 'Acknowledge alert' })).toBeNull()
  })

  it('başka takımın alarmı (act_scope=false): pencere açılmaz, neden söylenir', async () => {
    stubList([{ ...OPEN, act_scope: false }])
    setUrl('tab=alerthistory&alert=70&act=ack')
    render(<AlertHistory urlSync />)
    await waitFor(() => expect(detailOpen(70)).not.toBeNull())
    expect(await screen.findByText(/can't take over/)).toBeInTheDocument()
    expect(screen.queryByRole('dialog', { name: 'Acknowledge alert' })).toBeNull()
  })

  it('zaten sahiplenilmiş / çözülmüş alarm: pencere yok, durumu söyleyen bilgi', async () => {
    stubList([{ ...OPEN, acknowledged: true, acknowledged_by: 'ops' }])
    setUrl('tab=alerthistory&alert=70&act=ack')
    const { unmount } = render(<AlertHistory urlSync />)
    expect(await screen.findByText(/already acknowledged/)).toBeInTheDocument()
    expect(screen.queryByRole('dialog', { name: 'Acknowledge alert' })).toBeNull()
    unmount()
    stubList([])
    api.admin.getAlert.mockResolvedValue({ success: true, data: { ...OPEN, resolved: true, resolved_at: '2026-12-03T09:00:00' } })
    setUrl('tab=alerthistory&alert=70&act=ack')
    render(<AlertHistory urlSync />)
    expect(await screen.findByText(/already resolved/)).toBeInTheDocument()
    expect(screen.queryByRole('dialog', { name: 'Acknowledge alert' })).toBeNull()
  })

  it('act=ack olmadan ?alert= yalnız detayı açar (bugünkü davranış — pencere yok)', async () => {
    stubList([OPEN])
    setUrl('tab=alerthistory&alert=70')
    render(<AlertHistory urlSync />)
    await waitFor(() => expect(detailOpen(70)).not.toBeNull())
    await new Promise((r) => setTimeout(r, 50))
    expect(screen.queryByRole('dialog', { name: 'Acknowledge alert' })).toBeNull()
    expect(screen.queryByText(/take over this alarm|already acknowledged|already resolved/)).toBeNull()
  })
})
