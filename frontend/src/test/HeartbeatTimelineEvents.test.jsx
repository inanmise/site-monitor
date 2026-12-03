import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '', formatDateSec: (s) => (s ? `exact:${s}` : ''), formatDateOnly: (s) => s ?? '',
  api: withApiFallback({ monitoring: { getHeartbeatTimeline: vi.fn(), getHeartbeatHistory: vi.fn() } }),
}))
import { api } from '../api/client'
import HeartbeatTimeline from '../components/heartbeat/HeartbeatTimeline.jsx'
import HeartbeatAlertEvents, { isHeartbeatAlertType } from '../components/heartbeat/HeartbeatAlertEvents.jsx'

/**
 * Nabız İzleme — "Zaman çizelgesi" sekmesi ve alarm ayrıntısındaki "işin son sinyalleri" (12. tür, 2026-11-26).
 * Okunamadı → hata + tekrar dene (asla "kayıt yok" / "sinyal yok"); eski sunucu "bu sürümde yok"; kodsuz 404 izleme silinmiş;
 * aralık değişince eski aralığın satırları yeni seçimin altında gösterilmez; alarm ayrıntısında yalnız HEARTBEAT_* alarmı.
 */
const ITEMS = [
  { expected_at: '2026-11-25T06:00:00', deadline_at: '2026-11-25T06:05:00', outcome: 'on_time', signal_at: '2026-11-25T06:01:10', duration_ms: 184_000, run_id: 'r-1' },
  { expected_at: '2026-11-25T07:00:00', deadline_at: '2026-11-25T07:05:00', outcome: 'late', signal_at: '2026-11-25T07:09:00' },
  { expected_at: '2026-11-25T08:00:00', deadline_at: '2026-11-25T08:05:00', outcome: 'missed' },
  { expected_at: '2026-11-25T09:00:00', deadline_at: '2026-11-25T09:05:00', outcome: 'failed', signal_at: '2026-11-25T09:02:00' },
  { expected_at: '2026-11-25T10:00:00', deadline_at: '2026-11-25T10:05:00', outcome: 'running' },
]
const tl = () => document.querySelector('[data-slot="hbm-timeline"]')

describe('HeartbeatTimeline', () => {
  beforeEach(() => { vi.clearAllMocks() })

  it('şerit eskiden yeniye, liste en yeni önce; sonuç etiketleri metinle (ham kod yok)', async () => {
    api.monitoring.getHeartbeatTimeline.mockResolvedValue({ success: true, data: { items: ITEMS } })
    render(<HeartbeatTimeline monitorId={7} />)
    await waitFor(() => expect(tl()).toHaveAttribute('data-state', 'ok'))
    expect(api.monitoring.getHeartbeatTimeline).toHaveBeenCalledWith(7, 7)
    const cells = [...document.querySelectorAll('[data-slot="hbm-tl-cell"]')].map((e) => e.getAttribute('data-outcome'))
    expect(cells).toEqual(['on_time', 'late', 'missed', 'failed', 'running'])
    const rows = [...document.querySelectorAll('[data-slot="hbm-tl-row"]')]
    expect(rows.map((e) => e.getAttribute('data-outcome'))).toEqual(['running', 'failed', 'missed', 'late', 'on_time'])
    expect(rows[1].textContent).toContain('Failed')
    expect(rows[4].textContent).toContain('run r-1')
    expect(tl().textContent).not.toMatch(/on_time|hbm\.outcome/)
    expect(document.querySelector('[data-slot="hbm-tl-truncated"]')).toBeNull()
  })

  it('aralık değişince eski satırlar silinir ve yeni aralık istenir; kısaltılmış liste notu', async () => {
    api.monitoring.getHeartbeatTimeline.mockResolvedValueOnce({ success: true, data: { items: ITEMS } })
    let resolve30
    api.monitoring.getHeartbeatTimeline.mockImplementationOnce(() => new Promise((r) => { resolve30 = r }))
    render(<HeartbeatTimeline monitorId={7} />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="hbm-tl-row"]')).toHaveLength(5))
    fireEvent.click(screen.getByRole('button', { name: '30 days' }))
    await waitFor(() => expect(api.monitoring.getHeartbeatTimeline).toHaveBeenLastCalledWith(7, 30))
    expect(document.querySelectorAll('[data-slot="hbm-tl-row"]')).toHaveLength(0)
    resolve30({ success: true, data: { items: ITEMS.slice(0, 2), truncated: true } })
    await waitFor(() => expect(document.querySelectorAll('[data-slot="hbm-tl-row"]')).toHaveLength(2))
    expect(document.querySelector('[data-slot="hbm-tl-truncated"]')).not.toBeNull()
  })

  it('okunamadı → hata + tekrar dene ("kayıt yok" değil); eski sunucu ve silinmiş izleme kendi metniyle', async () => {
    api.monitoring.getHeartbeatTimeline.mockResolvedValueOnce({ success: false, status: 503, code: 'DB_UNAVAILABLE', error: 'Veritabanına şu an ulaşılamıyor.' })
    const a = render(<HeartbeatTimeline monitorId={7} />)
    const alert = await screen.findByRole('alert')
    expect(alert.textContent).toContain('The timeline could not be read')
    expect(tl().textContent).not.toContain('No signal was expected')
    api.monitoring.getHeartbeatTimeline.mockResolvedValueOnce({ success: true, data: { items: [] } })
    fireEvent.click(within(alert).getByRole('button'))
    await waitFor(() => expect(tl().textContent).toContain('No signal was expected in this range'))
    a.unmount()
    api.monitoring.getHeartbeatTimeline.mockResolvedValueOnce({ success: false, status: 405 })
    const b = render(<HeartbeatTimeline monitorId={7} />)
    await waitFor(() => expect(tl()).toHaveAttribute('data-state', 'unsupported'))
    expect(tl().textContent).toContain('not available in this server version')
    b.unmount()
    api.monitoring.getHeartbeatTimeline.mockResolvedValueOnce({ success: false, status: 404 })
    render(<HeartbeatTimeline monitorId={7} />)
    await waitFor(() => expect(tl()).toHaveAttribute('data-state', 'gone'))
    expect(tl().textContent).toContain('This monitor has been deleted.')
  })
})

describe('HeartbeatAlertEvents', () => {
  beforeEach(() => { vi.clearAllMocks() })
  const box = () => document.querySelector('[data-slot="hbm-alert-events"]')

  it('yalnız HEARTBEAT_* alarmında ve izleme kimliği varken istek atar', () => {
    expect(isHeartbeatAlertType('HEARTBEAT_LATE')).toBe(true)
    expect(isHeartbeatAlertType('HTTP_DOWN')).toBe(false)
    const a = render(<HeartbeatAlertEvents alertType="HTTP_DOWN" monitorId={7} openedAt="2026-11-26T08:00:00" />)
    expect(box()).toBeNull()
    a.unmount()
    render(<HeartbeatAlertEvents alertType="HEARTBEAT_LATE" monitorId={null} openedAt="2026-11-26T08:00:00" />)
    expect(box()).toBeNull()
    expect(api.monitoring.getHeartbeatHistory).not.toHaveBeenCalled()
  })

  it('açılıştan 24 saat önce → çözüm + 1 dk aralığını ister; satırlar sinyal adı, geç notu, çıkış kodu, ileti', async () => {
    api.monitoring.getHeartbeatHistory.mockResolvedValue({ success: true, data: { items: [
      { id: 2, signal: 'FAIL', received_at: '2026-11-26T08:02:00', exit_code: 3, message: 'ORA-01555: snapshot too old' },
      { id: 1, signal: 'SUCCESS', late: true, received_at: '2026-11-25T08:09:00', duration_ms: 60_000 },
    ] } })
    render(<HeartbeatAlertEvents alertType="HEARTBEAT_FAILED" monitorId={7} openedAt="2026-11-26T08:02:00" resolvedAt="2026-11-26T09:00:00" />)
    await waitFor(() => expect(box()).toHaveAttribute('data-state', 'ok'))
    expect(api.monitoring.getHeartbeatHistory).toHaveBeenCalledWith(7, { from: '2026-11-25T08:02:00', to: '2026-11-26T09:01:00', page: 0, size: 10 })
    const rows = [...document.querySelectorAll('[data-slot="hbm-alert-event"]')]
    expect(rows.map((r) => r.getAttribute('data-signal'))).toEqual(['FAIL', 'SUCCESS'])
    expect(rows[0].textContent).toContain('Failure')
    expect(rows[0].textContent).toContain('ORA-01555')
    expect(rows[0].textContent).toMatch(/3/)
    expect(rows[1].textContent).toContain('exact:2026-11-25T08:09:00')
  })

  it('okunamadı → hata + tekrar dene; 403 ve eski sunucu sessizce çizilmez', async () => {
    api.monitoring.getHeartbeatHistory.mockResolvedValueOnce({ success: false, status: 500, code: 'INTERNAL_ERROR', error: 'Beklenmeyen hata.' })
    const a = render(<HeartbeatAlertEvents alertType="HEARTBEAT_LATE" monitorId={7} openedAt="2026-11-26T08:00:00" />)
    const alert = await screen.findByRole('alert')
    expect(alert.textContent).toContain("The job's latest signals could not be read")
    expect(box().textContent).not.toContain('No signal was recorded')
    api.monitoring.getHeartbeatHistory.mockResolvedValueOnce({ success: true, data: { items: [] } })
    fireEvent.click(within(alert).getByRole('button'))
    await waitFor(() => expect(box().textContent).toContain('No signal was recorded during this alert.'))
    a.unmount()
    api.monitoring.getHeartbeatHistory.mockResolvedValueOnce({ success: false, status: 403, code: 'FORBIDDEN' })
    const b = render(<HeartbeatAlertEvents alertType="HEARTBEAT_LATE" monitorId={7} openedAt="2026-11-26T08:00:00" />)
    await waitFor(() => expect(api.monitoring.getHeartbeatHistory).toHaveBeenCalledTimes(3))
    await waitFor(() => expect(box()).toBeNull())
    b.unmount()
    api.monitoring.getHeartbeatHistory.mockResolvedValueOnce({ success: false, status: 405 })
    render(<HeartbeatAlertEvents alertType="HEARTBEAT_LATE" monitorId={7} openedAt="2026-11-26T08:00:00" />)
    await waitFor(() => expect(api.monitoring.getHeartbeatHistory).toHaveBeenCalledTimes(4))
    await waitFor(() => expect(box()).toBeNull())
  })
})
