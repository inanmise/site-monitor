import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within, act } from './test-utils.jsx'
import PqcBulkView from '../components/pqc/bulk/PqcBulkView.jsx'
import PqcWatchView from '../components/pqc/bulk/PqcWatchView.jsx'
import PqcPage from '../components/pqc/PqcPage.jsx'
import { EN } from '../i18n/en.js'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

/**
 * Kuantum geçişi paket B — toplu tarama ve tedarikçi listesi ekranları: canlı önizleme, başlatma sonuçları, sınırlı
 * yoklama ile sonuçların gelmesi, süz / dışa aktar / envantere ekle, eski pod, tedarikçi listesi ekle / kaldır,
 * bilinmeyenin yeşil olmaması.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({
    pqc: {
      overview: vi.fn(), bulkList: vi.fn(), bulkStart: vi.fn(), bulkGet: vi.fn(), bulkCancel: vi.fn(),
      watchList: vi.fn(), watchAdd: vi.fn(), watchUpdate: vi.fn(), watchDelete: vi.fn(),
    },
    admin: { addInventory: vi.fn(), getTeams: vi.fn() },
  }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'

const LIMITS = { max_hosts: 200, per_hour: 10, deadline_seconds: 900, host_cap_seconds: 90, keep_days: 30, watch_max_per_team: 200 }
const scan = (over = {}) => ({ id: 5, status: 'RUNNING', end_reason: null, total: 3, done: 1, invalid_count: 0,
  cancel_requested: false, created_at: '2026-12-11T10:00:00Z', heartbeat_age_ms: 100, ...over })
const res = (i, host, level, over = {}) => ({ i, host, port: 443, status: 'ok', level, reasons: level === 'CRITICAL' ? ['CHROME_P256_CA'] : [],
  tls13: true, pq_kex: 'SUPPORTED', pq_group: 'X25519MLKEM768', chrome_p256: level === 'CRITICAL' ? 'AFFECTED' : 'OK',
  issuer_cn: 'Example CA', days_remaining: 50, key_alg: 'EC', key_size: 256, ...over })

beforeEach(() => {
  for (const f of Object.values(api.pqc)) f.mockReset?.()
  api.admin.addInventory.mockReset()
  api.admin.getTeams.mockReset()
  api.admin.getTeams.mockResolvedValue({ success: true, data: [] })
  api.pqc.bulkList.mockResolvedValue({ success: true, data: { scans: [], limits: LIMITS, can_start: true } })
})
afterEach(() => { vi.useRealTimers() })

describe('PqcBulkView', () => {
  it('canlı önizleme: geçerli / hatalı / yinelenen satırlar, başlat düğmesi sayıyı söyler', async () => {
    render(<PqcBulkView />)
    const box = await screen.findByLabelText('Hosts')
    fireEvent.change(box, { target: { value: 'a.example.com\na.example.com\nbad_host\n*.x.com' } })
    expect(document.querySelector('[data-slot="pqb-count"]')).toHaveTextContent('1 hosts will be measured')
    const errs = document.querySelectorAll('[data-slot="pqb-error"]')
    expect([...errs].map((e) => e.getAttribute('data-code'))).toEqual(['INVALID_HOST', 'WILDCARD'])
    expect(screen.getByText(/1 duplicate lines skipped/)).toBeInTheDocument()
    expect(document.querySelector('[data-slot="pqb-start"]')).toHaveTextContent('Start scan (1)')
    fireEvent.change(box, { target: { value: '' } })
    expect(document.querySelector('[data-slot="pqb-start"]')).toBeDisabled()
  })

  it('başlatır, sonuçları yoklayarak getirir, bitince ölçülmeyenleri adıyla gösterir', async () => {
    api.pqc.bulkStart.mockResolvedValue({ success: true, data: { scan: scan({ id: 5, done: 0 }), parsed: {} } })
    api.pqc.bulkGet
      .mockResolvedValueOnce({ success: true, data: { scan: scan(), results: [res(0, 'a.example.com', 'CRITICAL')], last_id: 11, complete: false } })
      .mockResolvedValueOnce({ success: true, data: { scan: scan({ status: 'CANCELLED', end_reason: 'CANCELLED', done: 2 }),
        results: [res(1, 'b.example.com', 'READY')], last_id: 12, complete: true,
        not_scanned: [{ i: 2, host: 'c.example.com', port: 443, status: 'not_scanned', level: 'UNKNOWN', reason: 'cancelled' }] } })
    render(<PqcBulkView />)
    fireEvent.change(await screen.findByLabelText('Hosts'), { target: { value: 'a.example.com\nb.example.com\nc.example.com' } })
    fireEvent.click(document.querySelector('[data-slot="pqb-start"]'))
    await waitFor(() => expect(api.pqc.bulkStart).toHaveBeenCalledWith({ text: 'a.example.com\nb.example.com\nc.example.com', use_proxy: false }))
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqb-row"]')).toHaveLength(1))
    expect(api.pqc.bulkGet).toHaveBeenNthCalledWith(1, 5, 0, expect.anything())
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqb-row"]')).toHaveLength(3), { timeout: 4000 })
    expect(api.pqc.bulkGet).toHaveBeenNthCalledWith(2, 5, 11, expect.anything())
    const rows = [...document.querySelectorAll('[data-slot="pqb-row"]')]
    // en kötü önce; ölçülmeyen UNKNOWN READY'den önce, asla yeşil değil
    expect(rows.map((r) => r.getAttribute('data-level'))).toEqual(['CRITICAL', 'UNKNOWN', 'READY'])
    expect(rows[1].querySelector('[data-slot="pqb-unmeasured"]')).toHaveTextContent('Not measured — the scan was stopped')
    expect(document.querySelector('[data-slot="pqb-ended-note"]')).toHaveTextContent('you stopped it')
    expect(document.querySelector('[data-slot="pqb-scan"]')).toHaveAttribute('data-complete', 'true')
    // süzgeç çipi
    fireEvent.click(document.querySelector('[data-slot="pqb-chip"][data-level="CRITICAL"]'))
    expect(document.querySelectorAll('[data-slot="pqb-row"]')).toHaveLength(1)
  }, 10000)

  it('başlatma reddi: sınır aşımı ve koşan tarama', async () => {
    api.pqc.bulkStart.mockResolvedValueOnce({ success: false, status: 429, code: 'RATE_LIMITED', error: 'Too many scans.', retry_after_seconds: 30 })
    render(<PqcBulkView />)
    fireEvent.change(await screen.findByLabelText('Hosts'), { target: { value: 'a.example.com' } })
    fireEvent.click(document.querySelector('[data-slot="pqb-start"]'))
    const err = await waitFor(() => { const e = document.querySelector('[data-slot="pqb-start-error"]'); expect(e).not.toBeNull(); return e })
    expect(err).toHaveTextContent('Too many scans.')
    expect(err).toHaveTextContent('try again in 30 seconds')
    api.pqc.bulkStart.mockResolvedValueOnce({ success: false, status: 409, code: 'PQC_SCAN_RUNNING', running_id: 77 })
    api.pqc.bulkGet.mockResolvedValue({ success: true, data: { scan: scan({ id: 77, status: 'DONE', done: 3 }), results: [], last_id: 0, complete: true, not_scanned: [] } })
    fireEvent.click(document.querySelector('[data-slot="pqb-start"]'))
    await waitFor(() => expect(api.pqc.bulkGet).toHaveBeenCalledWith(77, 0, expect.anything()))
  })

  it('eski sunucu "bu sürümde yok" der; yetkisiz kişi başlatamaz; okuma hatası boş liste değil', async () => {
    api.pqc.bulkList.mockResolvedValueOnce({ success: false, status: 405 })
    const { unmount } = render(<PqcBulkView />)
    expect(await screen.findByText('Not in this version')).toBeInTheDocument()
    unmount()
    api.pqc.bulkList.mockResolvedValueOnce({ success: true, data: { scans: [], limits: LIMITS, can_start: false } })
    const r2 = render(<PqcBulkView />)
    expect(await screen.findByText('You cannot start scans')).toBeInTheDocument()
    expect(document.querySelector('[data-slot="pqb-text"]')).toBeNull()
    r2.unmount()
    api.pqc.bulkList.mockResolvedValueOnce({ success: false, status: 500 })
    render(<PqcBulkView />)
    expect(await screen.findByText('Bulk scans could not be read; try again')).toBeInTheDocument()
  })

  it('seçilenleri envantere ekler: takım seçimi, satır başına sonuç, yanıtsız istek bilinmiyor', async () => {
    api.pqc.bulkList.mockResolvedValue({ success: true, data: { scans: [scan({ id: 9, status: 'DONE', done: 2, total: 2 })], limits: LIMITS, can_start: true } })
    api.pqc.bulkGet.mockResolvedValue({ success: true, data: { scan: scan({ id: 9, status: 'DONE', done: 2, total: 2 }),
      results: [res(0, 'a.example.com', 'RISK'), res(1, 'b.example.com', 'READY', { port: 8443 })], last_id: 2, complete: true, not_scanned: [] } })
    api.admin.addInventory
      .mockResolvedValueOnce({ success: true, data: { id: 41 } })
      .mockResolvedValueOnce({ success: false, status: 0 })
    render(<PqcBulkView writeTeams={[{ id: 3, name: 'Takım A' }]} />)
    fireEvent.click(await screen.findByRole('button', { name: /2 \/ 2 measured/ }))
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqb-row"]')).toHaveLength(2))
    fireEvent.click(screen.getByRole('checkbox', { name: 'Select the 2 shown rows' }))
    fireEvent.click(document.querySelector('[data-slot="pqb-add-open"]'))
    const dlg = await screen.findByRole('dialog')
    expect(within(dlg).getByRole('combobox')).toHaveValue('3')
    fireEvent.click(within(dlg).getByRole('button', { name: 'Add (2)' }))
    await waitFor(() => expect(document.querySelector('[data-slot="pqb-add"]')).toHaveAttribute('data-phase', 'done'))
    expect(api.admin.addInventory).toHaveBeenNthCalledWith(1, { domain: 'a.example.com', port: 443, team_id: 3, active: true, use_proxy: false })
    expect(api.admin.addInventory).toHaveBeenNthCalledWith(2, { domain: 'b.example.com', port: 8443, team_id: 3, active: true, use_proxy: false })
    const outs = [...document.querySelectorAll('[data-slot="pqb-add-row"]')].map((r) => r.getAttribute('data-outcome'))
    expect(outs).toEqual(['done', 'unknown'])
    expect(document.querySelector('[data-slot="pqb-add-unsure"]')).not.toBeNull()
  })
})

const WATCH = {
  today: '2026-12-11', history_days: 30, max_per_team: 200, can_edit: true, write_team_ids: [3],
  teams: [{ id: 3, name: 'Takım A' }],
  hosts: [
    { id: 1, team_id: 3, team_name: 'Takım A', host: 'pay.partner.example', port: 443, use_proxy: false, note: 'ödeme', can_edit: true,
      last_status: 'OK', last_level: 'CRITICAL', last_scan_at: '2026-12-11T00:20:00Z',
      history: [{ day: '2026-12-10', status: 'OK', level: 'READY' }, { day: '2026-12-11', status: 'OK', level: 'CRITICAL' }],
      change: { day: '2026-12-11', from: 'READY', to: 'CRITICAL', direction: 'worse' } },
    { id: 2, team_id: 3, team_name: 'Takım A', host: 'new.partner.example', port: 8443, use_proxy: true, note: null, can_edit: false,
      last_status: null, last_level: null, history: [], change: null },
  ],
}

describe('PqcWatchView', () => {
  it('listeyi, değişimi ve 30 günlük şeridi çizer; ölçülmeyen yeşil değil', async () => {
    api.pqc.watchList.mockResolvedValue({ success: true, data: WATCH })
    render(<PqcWatchView writeTeams={[{ id: 3, name: 'Takım A' }]} />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(2))
    expect(document.querySelector('[data-slot="pqw-change"][data-dir="worse"]')).toHaveTextContent('Got worse')
    const strip = document.querySelector('[data-slot="pqw-strip"]')
    expect(strip.querySelectorAll('[data-slot="pqw-cell"]')).toHaveLength(30)
    expect(strip.querySelector('[data-day="2026-12-11"]')).toHaveAttribute('data-level', 'CRITICAL')
    expect(strip.querySelector('[data-day="2026-12-01"]')).toHaveAttribute('data-level', 'none')
    const second = document.querySelectorAll('[data-slot="pqw-row"]')[1]
    expect(second.querySelector('[data-slot="pqw-last"]')).toHaveAttribute('data-state', 'unmeasured')
    expect(document.querySelector('[data-slot="pqw-tile"][data-key="worse"]')).toHaveTextContent('1')
    expect(document.querySelector('[data-slot="pqw-tile"][data-key="unmeasured"]')).toHaveTextContent('1')
  })

  it('sunucu listeyi kestiyse toplam "en az N" ve uyarı bandı; kesilmediyse yok', async () => {
    api.pqc.watchList.mockResolvedValueOnce({ success: true, data: { ...WATCH, truncated: true } })
    const r = render(<PqcWatchView />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqw-truncated"]')).not.toBeNull())
    expect(document.querySelector('[data-slot="pqw-truncated"]')).toHaveTextContent('only the first 2 hosts')
    expect(document.querySelector('[data-slot="pqw-tile"][data-key="total"]')).toHaveTextContent('at least 2')
    r.unmount()
    api.pqc.watchList.mockResolvedValueOnce({ success: true, data: WATCH })
    render(<PqcWatchView />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(2))
    expect(document.querySelector('[data-slot="pqw-truncated"]')).toBeNull()
    expect(document.querySelector('[data-slot="pqw-tile"][data-key="total"]')).toHaveTextContent(/^Hosts2$/)
  })

  it('ekler: sunucu alan hatası alanın altında; başarıda liste yenilenir', async () => {
    api.pqc.watchList.mockResolvedValue({ success: true, data: WATCH })
    api.pqc.watchAdd
      .mockResolvedValueOnce({ success: false, status: 400, code: 'VALIDATION_FAILED', field: 'host', error: 'Not a valid host.' })
      .mockResolvedValueOnce({ success: true, data: { host: 'x.partner.example' } })
    render(<PqcWatchView writeTeams={[{ id: 3, name: 'Takım A' }]} />)
    const input = await screen.findByLabelText('Host')
    fireEvent.change(input, { target: { value: 'bad' } })
    fireEvent.click(document.querySelector('[data-slot="pqw-add-submit"]'))
    expect(await screen.findByText('Not a valid host.')).toBeInTheDocument()
    fireEvent.change(input, { target: { value: 'x.partner.example' } })
    fireEvent.click(document.querySelector('[data-slot="pqw-add-submit"]'))
    await waitFor(() => expect(api.pqc.watchAdd).toHaveBeenLastCalledWith({ team_id: 3, host: 'x.partner.example', note: null, use_proxy: false }))
    await waitFor(() => expect(api.pqc.watchList).toHaveBeenCalledTimes(2))
  })

  it('vekil değişimi ağ hatasıyla fırlarsa "sonuç bilinmiyor" der ve liste yeniden okunur; kesin ret sunucu metniyle', async () => {
    api.pqc.watchList.mockResolvedValue({ success: true, data: WATCH })
    api.pqc.watchUpdate.mockRejectedValueOnce(Object.assign(new Error('Failed to fetch'), { errorInfo: { status: 0, code: 'NETWORK_ERROR' } }))
    render(<PqcWatchView />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(2))
    pressMenuTrigger(document.querySelector('[data-slot="pqw-row-menu"]'))
    fireEvent.click(await screen.findByRole('menuitem', { name: /proxy/i }))
    expect(await screen.findByText(EN['pqw.unsure'])).toBeInTheDocument()
    await waitFor(() => expect(api.pqc.watchList).toHaveBeenCalledTimes(2))

    api.pqc.watchDelete.mockResolvedValueOnce({ success: false, status: 504 })
    pressMenuTrigger(document.querySelector('[data-slot="pqw-row-menu"]'))
    fireEvent.click(await screen.findByRole('menuitem', { name: EN['pqw.remove'] }))
    fireEvent.click(await screen.findByRole('button', { name: EN['pqw.remove'] }))
    await waitFor(() => expect(api.pqc.watchDelete).toHaveBeenCalledWith(1))
    await waitFor(() => expect(api.pqc.watchList).toHaveBeenCalledTimes(3))

    api.pqc.watchUpdate.mockResolvedValueOnce({ success: false, status: 400, error: 'Note is too long.' })
    pressMenuTrigger(document.querySelector('[data-slot="pqw-row-menu"]'))
    fireEvent.click(await screen.findByRole('menuitem', { name: /proxy/i }))
    expect(await screen.findByText('Note is too long.')).toBeInTheDocument()
    await new Promise((r) => setTimeout(r, 20))
    expect(api.pqc.watchList).toHaveBeenCalledTimes(3)
  })

  it('seçili takım yenilenen listede yoksa ya da seçici gizlendiyse süzgeç "tümü"ne döner', async () => {
    const two = { ...WATCH, teams: [{ id: 3, name: 'Takım A' }, { id: 4, name: 'Takım B' }],
      hosts: [...WATCH.hosts, { ...WATCH.hosts[1], id: 9, team_id: 4, team_name: 'Takım B', host: 'b.partner.example' }] }
    api.pqc.watchList.mockResolvedValueOnce({ success: true, data: two })
    render(<PqcWatchView />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(3))
    fireEvent.change(document.querySelector('[data-slot="pqw-team"]'), { target: { value: '4' } })
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(1))
    // Takım B gitti, iki takım kaldı (A + yeni C): süzgeç "tümü" olur, Takım A satırları görünür
    const next = { ...WATCH, teams: [{ id: 3, name: 'Takım A' }, { id: 5, name: 'Takım C' }] }
    api.pqc.watchList.mockResolvedValueOnce({ success: true, data: next })
    fireEvent.click(document.querySelector('[data-slot="pqw-refresh"]'))
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(2))
    expect(document.querySelector('[data-slot="pqw-team"]')).toHaveValue('all')
    expect(document.querySelector('[data-slot="pqw-empty"]')).toBeNull()
  })

  it('seçici gizlenince (tek takım) önceki takım süzgeci listeyi boşaltmaz', async () => {
    const two = { ...WATCH, teams: [{ id: 3, name: 'Takım A' }, { id: 4, name: 'Takım B' }],
      hosts: [...WATCH.hosts, { ...WATCH.hosts[1], id: 9, team_id: 4, team_name: 'Takım B', host: 'b.partner.example' }] }
    api.pqc.watchList.mockResolvedValueOnce({ success: true, data: two })
    render(<PqcWatchView />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(3))
    fireEvent.change(document.querySelector('[data-slot="pqw-team"]'), { target: { value: '4' } })
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(1))
    api.pqc.watchList.mockResolvedValueOnce({ success: true, data: { ...WATCH, teams: [{ id: 3, name: 'Takım A' }] } })
    fireEvent.click(document.querySelector('[data-slot="pqw-refresh"]'))
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(2))
    expect(document.querySelector('[data-slot="pqw-team"]')).toBeNull()
  })

  it('okuma hatası "liste boş" değil; eski sunucu "bu sürümde yok"', async () => {
    api.pqc.watchList.mockResolvedValueOnce({ success: false, status: 500 })
    const r = render(<PqcWatchView />)
    expect(await screen.findByText('The supplier servers could not be read')).toBeInTheDocument()
    r.unmount()
    api.pqc.watchList.mockResolvedValueOnce({ success: false, status: 404, code: 'NOT_FOUND' })
    render(<PqcWatchView />)
    expect(await screen.findByText('Not in this version')).toBeInTheDocument()
  })
})

describe('PqcPage görünüm anahtarı', () => {
  it('pqp_view URL anahtarıyla toplu tarama açılır; anahtar değişince URL güncellenir', async () => {
    window.history.replaceState(null, '', '/?tab=quantum&pqp_view=bulk')
    render(<PqcPage />)
    expect(await screen.findByText('Bulk scan', { selector: 'h1' })).toBeInTheDocument()
    api.pqc.watchList.mockResolvedValue({ success: true, data: { ...WATCH, hosts: [], teams: [] } })
    fireEvent.click(screen.getByRole('button', { name: 'Supplier servers' }))
    expect(await screen.findByText('No hosts in the list')).toBeInTheDocument()
    await act(async () => { await new Promise((r) => setTimeout(r, 20)) })
    expect(new URL(window.location.href).searchParams.get('pqp_view')).toBe('watch')
    window.history.replaceState(null, '', '/')
  })
})
