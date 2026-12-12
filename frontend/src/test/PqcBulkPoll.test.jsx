import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, fireEvent } from './test-utils.jsx'
import PqcBulkView from '../components/pqc/bulk/PqcBulkView.jsx'

/**
 * Paket B inceleme (DÜŞÜK 3 / 4): bitiş nedeni DONE durumunda da (süre doldu) gösterilir; yoklamada yalnız sunucunun KENDİ
 * "bulunamadı" kodu (PQC_NOT_FOUND) art arda gelirse tarama "silinmiş" sayılır — eski pod'un genel 404'ü / 405'i geçicidir.
 */
vi.mock('../components/pqc/bulk/pqcBulkModel.js', async (orig) => ({ ...(await orig()), POLL_MS: 15 }))
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({
    pqc: { overview: vi.fn(), bulkList: vi.fn(), bulkStart: vi.fn(), bulkGet: vi.fn(), bulkCancel: vi.fn() },
    admin: { addInventory: vi.fn(), getTeams: vi.fn() },
  }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'

const LIMITS = { max_hosts: 200, per_hour: 10, deadline_seconds: 900, host_cap_seconds: 90, keep_days: 30, watch_max_per_team: 200 }
const scan = (over = {}) => ({ id: 9, status: 'RUNNING', end_reason: null, total: 2, done: 1, invalid_count: 0,
  cancel_requested: false, created_at: '2026-12-11T10:00:00Z', heartbeat_age_ms: 100, ...over })

beforeEach(() => {
  for (const f of Object.values(api.pqc)) f.mockReset?.()
  api.admin.getTeams.mockResolvedValue({ success: true, data: [] })
  api.pqc.bulkList.mockResolvedValue({ success: true, data: { scans: [scan()], limits: LIMITS, can_start: true } })
})

async function open() {
  render(<PqcBulkView />)
  fireEvent.click(await screen.findByRole('button', { name: /1 \/ 2 measured/ }))
}

describe('PqcBulkView yoklama + bitiş nedeni', () => {
  it('DONE + süre doldu: bitiş nedeni rozette ve notta görünür', async () => {
    api.pqc.bulkList.mockResolvedValue({ success: true, data: { scans: [scan({ status: 'DONE', end_reason: 'DEADLINE' })], limits: LIMITS, can_start: true } })
    api.pqc.bulkGet.mockResolvedValue({ success: true, data: { scan: scan({ status: 'DONE', end_reason: 'DEADLINE' }), results: [], last_id: 0,
      complete: true, not_scanned: [{ i: 1, host: 'b.example.com', port: 443, status: 'not_scanned', level: 'UNKNOWN', reason: 'deadline' }] } })
    await open()
    const note = await waitFor(() => { const n = document.querySelector('[data-slot="pqb-ended-note"]'); expect(n).not.toBeNull(); return n })
    expect(note).toHaveAttribute('data-reason', 'DEADLINE')
    expect(note).toHaveTextContent('time ran out')
    expect(document.querySelector('[data-slot="pqb-recent-row"] [data-slot="pqb-status"]')).toHaveTextContent('time ran out')
  })

  it('DONE ve bitiş nedeni yok: not yok', async () => {
    api.pqc.bulkGet.mockResolvedValue({ success: true, data: { scan: scan({ status: 'DONE', done: 2 }), results: [], last_id: 0, complete: true, not_scanned: [] } })
    await open()
    await waitFor(() => expect(document.querySelector('[data-slot="pqb-scan"]')).not.toBeNull())
    expect(document.querySelector('[data-slot="pqb-ended-note"]')).toBeNull()
  })

  it('PQC_NOT_FOUND art arda 3 kez → silinmiş; tek seferlik yanıt sonra gelen veriyle sürer', async () => {
    const nf = { success: false, status: 404, code: 'PQC_NOT_FOUND' }
    api.pqc.bulkGet
      .mockResolvedValueOnce(nf)
      .mockResolvedValueOnce({ success: true, data: { scan: scan(), results: [], last_id: 0, complete: false } })
      .mockResolvedValue(nf)
    await open()
    expect(await screen.findByText('Scan not found')).toBeInTheDocument()
    expect(api.pqc.bulkGet.mock.calls.length).toBeGreaterThanOrEqual(5)   // 1 bulunamadı + 1 veri + 3 bulunamadı
  })

  it('eski pod (genel NOT_FOUND / 405) silinmiş sayılmaz: yoklama sınırda durur, "devam et" sunulur', async () => {
    api.pqc.bulkGet
      .mockResolvedValueOnce({ success: true, data: { scan: scan(), results: [], last_id: 0, complete: false } })
      .mockResolvedValueOnce({ success: false, status: 404, code: 'NOT_FOUND' })
      .mockResolvedValue({ success: false, status: 405 })
    await open()
    await waitFor(() => expect(document.querySelector('[data-slot="pqb-poll-stopped"]')).not.toBeNull())
    expect(screen.queryByText('Scan not found')).toBeNull()
  })
})
