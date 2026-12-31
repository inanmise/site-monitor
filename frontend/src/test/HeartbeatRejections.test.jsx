import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '', formatDateSec: (s) => (s ? `exact:${s}` : ''), formatDateOnly: (s) => s ?? '',
  api: withApiFallback({ monitoring: { getHeartbeatRejections: vi.fn() } }),
}))
import { api } from '../api/client'
import HeartbeatRejections from '../components/heartbeat/HeartbeatRejections.jsx'

/**
 * Bağlantı sekmesinin "Reddedilen istekler" kartı (H1 A3, 2026-12-25). Pinlenenler:
 *  - satırlar gerekçeyi DİLDE + ne yapılmalı metniyle gösterir; bilinmeyen kod ham yazılmaz ("Unknown reason");
 *  - IP / istemci yalnız sunucu verdiyse görünür; maskeli satırlarda açıklama notu;
 *  - boş liste "ret yok" der; OKUNAMAYAN liste asla "ret yok" demez (hata bandı + yeniden dene);
 *  - eski pod (405 / 404 NOT_FOUND) "bu sürümde yok", kodsuz 404 "izleme silinmiş";
 *  - geç gelen yanıt (izleme değişti) uygulanmaz.
 */
const slot = (s) => document.querySelector(`[data-slot="${s}"]`)
const ok = (items, extra = {}) => ({ success: true, data: { items, keep: 20, reasons: [] }, ...extra })

beforeEach(() => { api.monitoring.getHeartbeatRejections.mockReset() })

describe('HeartbeatRejections', () => {
  it('satırlar gerekçe + çözüm + sinyal + kaynak ile; bilinmeyen kod genel metin', async () => {
    api.monitoring.getHeartbeatRejections.mockResolvedValue(ok([
      { id: 3, at: '2026-12-25T08:00:00Z', reason: 'KEY_INVALID', signal: 'SUCCESS', source_ip: '10.1.2.3', user_agent: 'curl/8.5.0' },
      { id: 2, at: '2026-12-25T07:59:00Z', reason: 'MYSTERY', signal: 'FAIL' },
    ]))
    render(<HeartbeatRejections monitorId={7} />)
    await waitFor(() => expect(slot('hbm-conn-rejections')).toHaveAttribute('data-state', 'ok'))
    expect(api.monitoring.getHeartbeatRejections).toHaveBeenCalledWith(7, expect.objectContaining({ signal: expect.anything() }))
    const rows = document.querySelectorAll('[data-slot="hbm-rej-row"]')
    expect(rows).toHaveLength(2)
    expect(rows[0]).toHaveAttribute('data-reason', 'KEY_INVALID')
    expect(rows[0].textContent).toContain('Wrong key')
    expect(rows[0].textContent).toContain('If the key was rotated')
    expect(rows[0].textContent).toContain('Source: 10.1.2.3')
    expect(rows[0].textContent).toContain('Client: curl/8.5.0')
    expect(rows[1].textContent).toContain('Unknown reason')
    expect(rows[1].textContent).not.toContain('MYSTERY')
    expect(slot('hbm-rej-masked')).toBeNull()
  })

  it('maskeli satırlarda IP yok, açıklama notu var', async () => {
    api.monitoring.getHeartbeatRejections.mockResolvedValue(ok([
      { id: 1, at: '2026-12-25T08:00:00Z', reason: 'SOURCE_DENIED', signal: 'START', identity_masked: true },
    ]))
    render(<HeartbeatRejections monitorId={7} />)
    await waitFor(() => expect(slot('hbm-rej-masked')).not.toBeNull())
    expect(slot('hbm-conn-rejections').textContent).not.toContain('Source:')
    expect(slot('hbm-rej-masked').textContent).toContain('global administrators and auditors')
  })

  it('boş liste "ret yok"; okunamayan liste hata bandı + yeniden dene (asla "ret yok")', async () => {
    api.monitoring.getHeartbeatRejections.mockResolvedValueOnce({ success: false, status: 500, error: 'x' })
    render(<HeartbeatRejections monitorId={7} />)
    await waitFor(() => expect(slot('hbm-conn-rejections')).toHaveAttribute('data-state', 'failed'))
    expect(slot('hbm-rej-empty')).toBeNull()
    expect(screen.getByText(/could not be read/)).toBeInTheDocument()

    api.monitoring.getHeartbeatRejections.mockResolvedValueOnce(ok([]))
    fireEvent.click(slot('hbm-rej-retry'))
    await waitFor(() => expect(slot('hbm-rej-empty')).not.toBeNull())
    expect(slot('hbm-conn-rejections')).toHaveAttribute('data-state', 'ok')
    expect(api.monitoring.getHeartbeatRejections).toHaveBeenCalledTimes(2)
  })

  it('eski pod "bu sürümde yok", kodsuz 404 "silinmiş"', async () => {
    api.monitoring.getHeartbeatRejections.mockResolvedValueOnce({ success: false, status: 404, code: 'NOT_FOUND' })
    const { unmount } = render(<HeartbeatRejections monitorId={7} />)
    await waitFor(() => expect(slot('hbm-conn-rejections')).toHaveAttribute('data-state', 'unsupported'))
    expect(slot('hbm-rej-empty')).toBeNull()
    unmount()

    api.monitoring.getHeartbeatRejections.mockResolvedValueOnce({ success: false, status: 404 })
    render(<HeartbeatRejections monitorId={8} />)
    await waitFor(() => expect(slot('hbm-conn-rejections')).toHaveAttribute('data-state', 'gone'))
  })

  it('izleme değişince eski yanıt uygulanmaz', async () => {
    let resolveOld
    api.monitoring.getHeartbeatRejections
      .mockImplementationOnce(() => new Promise((r) => { resolveOld = r }))
      .mockResolvedValueOnce(ok([]))
    const { rerender } = render(<HeartbeatRejections monitorId={1} />)
    rerender(<HeartbeatRejections monitorId={2} />)
    await waitFor(() => expect(slot('hbm-rej-empty')).not.toBeNull())
    resolveOld(ok([{ id: 9, at: '2026-12-25T08:00:00Z', reason: 'KEY_MISSING', signal: 'SUCCESS' }]))
    await new Promise((r) => setTimeout(r, 20))
    expect(document.querySelectorAll('[data-slot="hbm-rej-row"]')).toHaveLength(0)
    expect(slot('hbm-rej-empty')).not.toBeNull()
  })
})
