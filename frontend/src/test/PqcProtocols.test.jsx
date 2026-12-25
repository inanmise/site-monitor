import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'
import PqcBulkView from '../components/pqc/bulk/PqcBulkView.jsx'
import PqcWatchView from '../components/pqc/bulk/PqcWatchView.jsx'
import PortSshPqDialog from '../components/port/PortSshPqDialog.jsx'
import { EN } from '../i18n/en.js'

/**
 * Kuantum geçişi paket K-B — SSH ve e-posta sunucuları: toplu taramada tür sayımı + notlar, protokol sonuç bölümü
 * (karar çipleri, MX listesi, bilinmeyen asla yeşil değil), tedarikçi listesinde protokol satırları ve kutucukları,
 * port 22 SSH denetimi penceresi (kendiliğinden koşmaz, kimlik doğrulama yok notu, sonuç / ret / yanıtsız).
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({
    pqc: {
      overview: vi.fn(), bulkList: vi.fn(), bulkStart: vi.fn(), bulkGet: vi.fn(), bulkCancel: vi.fn(),
      watchList: vi.fn(), watchAdd: vi.fn(), watchUpdate: vi.fn(), watchDelete: vi.fn(),
    },
    monitoring: { portSshPq: vi.fn() },
    admin: { addInventory: vi.fn(), getTeams: vi.fn() },
  }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'

const LIMITS = { max_hosts: 200, per_hour: 10, deadline_seconds: 900, host_cap_seconds: 90, keep_days: 30, watch_max_per_team: 200 }
const scan = (over = {}) => ({ id: 7, status: 'DONE', end_reason: null, total: 4, done: 4, invalid_count: 0,
  cancel_requested: false, created_at: '2026-12-24T10:00:00Z', heartbeat_age_ms: 100, ...over })
const tls = (i, host) => ({ i, host, port: 443, status: 'ok', level: 'READY', reasons: [], tls13: true, pq_kex: 'SUPPORTED',
  pq_group: 'X25519MLKEM768', chrome_p256: 'OK', issuer_cn: 'Example CA', days_remaining: 50, key_alg: 'EC', key_size: 256 })
const ssh = (i, host, over = {}) => ({ i, kind: 'ssh', host, port: 22, status: 'ok', ssh_verdict: 'PQ_HYBRID', ssh_failure: null,
  software: 'OpenSSH_9.9', proto_version: '2.0', kex: ['mlkem768x25519-sha256', 'curve25519-sha256'],
  pq_kex: ['mlkem768x25519-sha256'], host_keys: ['ssh-ed25519'], weak: [], via: 'direct', elapsed_ms: 40, ...over })
const mail = (i, host, over = {}) => ({ i, kind: 'mail', host, port: 25, status: 'ok', mail_verdict: 'PARTIAL', mail_failure: null,
  mx_hosts: [
    { host: 'mx1.example.com', verdict: 'PQ_HYBRID', failure: null, tls13: true, group: 'X25519MLKEM768' },
    { host: 'mx2.example.com', verdict: 'CLASSIC_ONLY', failure: null, tls13: true, group: 'x25519' },
    { host: 'mx3.example.com', verdict: 'UNKNOWN', failure: 'STARTTLS', tls13: null, group: null },
  ],
  mx_total: 3, mx_truncated: false, mx_measured: 2, elapsed_ms: 900, ...over })

beforeEach(() => {
  for (const f of Object.values(api.pqc)) f.mockReset?.()
  api.monitoring.portSshPq.mockReset()
  api.admin.getTeams.mockResolvedValue({ success: true, data: [] })
  api.pqc.bulkList.mockResolvedValue({ success: true, data: { scans: [], limits: LIMITS, can_start: true } })
})

describe('PqcBulkView — SSH / e-posta girişleri', () => {
  it('önizleme türleri sayar ve kimlik doğrulama yok / MX notlarını gösterir', async () => {
    render(<PqcBulkView />)
    const box = await screen.findByLabelText('Hosts')
    fireEvent.change(box, { target: { value: 'a.example.com\nssh://jump.example.com\nmx:example.com\nb.example.com:22' } })
    const counts = document.querySelector('[data-slot="pqb-kind-counts"]')
    expect(counts).toHaveAttribute('data-tls', '1')
    expect(counts).toHaveAttribute('data-ssh', '2')
    expect(counts).toHaveAttribute('data-mail', '1')
    expect(document.querySelector('[data-slot="pqb-ssh-note"]')).toHaveTextContent(EN['pqb.sshNote'])
    expect(document.querySelector('[data-slot="pqb-mail-note"]')).toHaveTextContent(EN['pqb.mailNote'])
    // yalnız TLS → protokol notları yok
    fireEvent.change(box, { target: { value: 'a.example.com' } })
    expect(document.querySelector('[data-slot="pqb-ssh-note"]')).toBeNull()
    expect(document.querySelector('[data-slot="pqb-mail-note"]')).toBeNull()
  })

  it('karışık sonuçta TLS ve protokol bölümleri ayrı; karar çipleri, MX listesi; bilinmeyen yeşil değil', async () => {
    api.pqc.bulkList.mockResolvedValue({ success: true, data: { scans: [scan({ protocols: { ssh: { PQ_HYBRID: 1, UNKNOWN: 1 }, mail: { PARTIAL: 1 } } })],
      limits: LIMITS, can_start: true } })
    api.pqc.bulkGet.mockResolvedValue({ success: true, data: { scan: scan(), complete: true, last_id: 4, not_scanned: [],
      results: [
        tls(0, 'web.example.com'),
        ssh(1, 'jump.example.com'),
        ssh(2, 'old.example.com', { status: 'error', ssh_verdict: 'UNKNOWN', ssh_failure: 'CONNECT', software: null, kex: [], pq_kex: [], host_keys: [] }),
        mail(3, 'example.com'),
      ] } })
    render(<PqcBulkView />)
    // son taramalar listesinde protokol rozetleri
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqb-recent-proto"]').length).toBe(3))
    fireEvent.click(document.querySelector('[data-slot="pqb-recent-row"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-proto"]')).not.toBeNull())
    // TLS satırı yalnız TLS bölümünde
    expect(document.querySelectorAll('[data-slot="pqb-row"]')).toHaveLength(1)
    const rows = [...document.querySelectorAll('[data-slot="pqp-proto-row"]')]
    expect(rows).toHaveLength(3)
    // sıralama: kısmi önce, sonra hibrit, en son bilinmeyen
    expect(rows.map((r) => r.getAttribute('data-verdict'))).toEqual(['PARTIAL', 'PQ_HYBRID', 'UNKNOWN'])
    const unknown = rows[2]
    const badge = unknown.querySelector('[data-slot="pqp-proto-verdict"]')
    expect(badge).toHaveAttribute('data-verdict', 'UNKNOWN')
    expect(badge.className).not.toMatch(/success/)
    expect(unknown.querySelector('[data-slot="pqp-proto-problem"]')).toHaveTextContent(EN['pqp.proto.f.CONNECT'])
    // MX listesi: üç satır, ölçülemeyenin nedeni
    const mx = rows[0].querySelectorAll('[data-slot="pqp-proto-mx-row"]')
    expect(mx).toHaveLength(3)
    expect(mx[2]).toHaveTextContent('mx3.example.com')
    // hibrit SSH satırı PQ grubunu ve yazılımı gösterir
    expect(rows[1].querySelector('[data-slot="pqp-proto-pq"]')).toHaveTextContent('mlkem768x25519-sha256')
    expect(rows[1].querySelector('[data-slot="pqp-proto-software"]')).toHaveTextContent('OpenSSH_9.9')
    // karar çipi süzer
    fireEvent.click(document.querySelector('[data-slot="pqp-proto-chip"][data-verdict="PQ_HYBRID"]'))
    expect(document.querySelectorAll('[data-slot="pqp-proto-row"]')).toHaveLength(1)
    // tür çipi: e-posta
    fireEvent.click(document.querySelector('[data-slot="pqp-proto-chip"][data-verdict="all"]'))
    fireEvent.click(document.querySelector('[data-slot="pqp-proto-kind-chip"][data-kind="mail"]'))
    expect([...document.querySelectorAll('[data-slot="pqp-proto-row"]')].map((r) => r.getAttribute('data-kind'))).toEqual(['mail'])
    // arama MX adlarında da (Türkçe büyük harf katlaması)
    fireEvent.click(document.querySelector('[data-slot="pqp-proto-kind-chip"][data-kind="all"]'))
    fireEvent.change(document.querySelector('[data-slot="pqp-proto-search"]'), { target: { value: 'MX2' } })
    expect(document.querySelectorAll('[data-slot="pqp-proto-row"]')).toHaveLength(1)
  })

  it('yalnız protokol sonuçlarında TLS bölümü çizilmez', async () => {
    api.pqc.bulkList.mockResolvedValue({ success: true, data: { scans: [scan()], limits: LIMITS, can_start: true } })
    api.pqc.bulkGet.mockResolvedValue({ success: true, data: { scan: scan(), complete: true, last_id: 1, not_scanned: [],
      results: [ssh(0, 'jump.example.com', { ssh_verdict: 'CLASSIC_ONLY', pq_kex: [], weak: ['diffie-hellman-group1-sha1'] })] } })
    render(<PqcBulkView />)
    fireEvent.click(await screen.findByRole('button', { name: /4 \/ 4 measured/ }))
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqp-proto-row"]')).toHaveLength(1))
    expect(document.querySelector('[data-slot="pqb-results"]')).toBeNull()
    expect(document.querySelector('[data-slot="pqb-no-results"]')).toBeNull()
    const row = document.querySelector('[data-slot="pqp-proto-row"]')
    expect(row.querySelector('[data-slot="pqp-proto-nopq"]')).toHaveTextContent(EN['pqp.proto.noPq'])
    expect(row.querySelector('[data-slot="pqp-proto-weak"]')).toHaveTextContent('diffie-hellman-group1-sha1')
  })
})

const WATCH = {
  today: '2026-12-24', history_days: 30, max_per_team: 200, can_edit: true, write_team_ids: [3],
  teams: [{ id: 3, name: 'Takım A' }],
  hosts: [
    { id: 1, team_id: 3, team_name: 'Takım A', host: 'pay.partner.example', port: 443, kind: 'tls', use_proxy: false, note: null,
      can_edit: true, last_status: 'OK', last_level: 'READY', last_verdict: null, last_scan_at: '2026-12-24T00:20:00Z',
      history: [{ day: '2026-12-24', status: 'OK', level: 'READY' }], change: null },
    { id: 2, team_id: 3, team_name: 'Takım A', host: 'sftp.partner.example', port: 22, kind: 'ssh', use_proxy: false, note: 'sftp',
      can_edit: true, last_status: 'OK', last_level: null, last_verdict: 'CLASSIC_ONLY', last_scan_at: '2026-12-24T00:21:00Z',
      last: { kind: 'ssh', status: 'ok', ssh_verdict: 'CLASSIC_ONLY', ssh_failure: null },
      history: [{ day: '2026-12-23', status: 'OK', verdict: 'PQ_HYBRID', kind: 'ssh' }, { day: '2026-12-24', status: 'OK', verdict: 'CLASSIC_ONLY', kind: 'ssh' }],
      change: { day: '2026-12-24', from: 'PQ_HYBRID', to: 'CLASSIC_ONLY', direction: 'worse', kind: 'ssh' } },
    { id: 3, team_id: 3, team_name: 'Takım A', host: 'partner.example', port: 25, kind: 'mail', use_proxy: false, note: null,
      can_edit: true, last_status: 'OK', last_level: null, last_verdict: 'UNKNOWN', last_scan_at: '2026-12-24T00:22:00Z',
      last: { kind: 'mail', status: 'ok', mail_verdict: 'UNKNOWN', mail_failure: 'NO_MX' },
      history: [{ day: '2026-12-24', status: 'OK', verdict: 'UNKNOWN', kind: 'mail' }], change: null },
  ],
}

describe('PqcWatchView — protokol satırları', () => {
  it('tür çipi, karar, düşüş metni, ölçülemeyen nedeni; protokol kutucukları; bilinmeyen yeşil değil', async () => {
    api.pqc.watchList.mockResolvedValue({ success: true, data: WATCH })
    render(<PqcWatchView writeTeams={[{ id: 3, name: 'Takım A' }]} />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(3))
    const rows = [...document.querySelectorAll('[data-slot="pqw-row"]')]
    const sshRow = rows.find((r) => r.getAttribute('data-kind') === 'ssh')
    const mailRow = rows.find((r) => r.getAttribute('data-kind') === 'mail')
    expect(sshRow).toHaveAttribute('data-verdict', 'CLASSIC_ONLY')
    expect(sshRow.querySelector('[data-slot="pqp-proto-kind"]')).toHaveAttribute('data-kind', 'ssh')
    expect(sshRow.querySelector('[data-slot="pqw-host"]')).toHaveTextContent(/^sftp\.partner\.example$/)
    expect(sshRow.querySelector('[data-slot="pqw-last"]')).toHaveAttribute('data-state', 'ok')
    expect(sshRow.querySelector('[data-slot="pqw-change"]')).toHaveAttribute('data-dir', 'worse')
    expect(sshRow.querySelector('[data-slot="pqw-change"]')).toHaveTextContent(EN['pqp.proto.short.CLASSIC_ONLY'])
    expect(sshRow.querySelector('[data-slot="pqw-cell"][data-day="2026-12-23"]')).toHaveAttribute('data-verdict', 'PQ_HYBRID')
    // e-posta: ölçülemedi (MX yok) — neden yazılır, yeşil değil
    const last = mailRow.querySelector('[data-slot="pqw-last"]')
    expect(last).toHaveAttribute('data-state', 'unmeasured')
    expect(last).toHaveAttribute('data-verdict', 'UNKNOWN')
    expect(last.querySelector('[data-slot="pqw-last-failure"]')).toHaveTextContent(EN['pqp.proto.f.NO_MX'])
    expect(last.querySelector('[data-slot="pqp-proto-verdict"]').className).not.toMatch(/success/)
    // kutucuklar: yalnız klasik 1, hibrit 0 (yeşil değil), bilinmeyen ölçülmeyende
    expect(document.querySelector('[data-slot="pqw-tile"][data-key="proto-CLASSIC_ONLY"]')).toHaveTextContent('1')
    const hyb = document.querySelector('[data-slot="pqw-tile"][data-key="proto-PQ_HYBRID"]')
    expect(hyb).toHaveTextContent('0')
    expect(hyb.className).not.toMatch(/success/)
    expect(document.querySelector('[data-slot="pqw-tile"][data-key="unmeasured"]')).toHaveTextContent('1')
    // ekleme ipucu ssh:// ve mx: biçimlerini anlatır
    expect(document.querySelector('[data-slot="pqw-add-host-hint"]')).toHaveTextContent(EN['pqw.addHint'])
  })

  it('protokol satırı yokken protokol kutucukları çizilmez', async () => {
    api.pqc.watchList.mockResolvedValue({ success: true, data: { ...WATCH, hosts: [WATCH.hosts[0]] } })
    render(<PqcWatchView />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(1))
    expect(document.querySelector('[data-slot="pqw-tile"][data-key^="proto-"]')).toBeNull()
  })
})

const PORT = { id: 11, name: 'Atlama sunucusu', host: 'jump.example.com', port: 22, protocol: 'TCP', can_check: true }

describe('PortSshPqDialog', () => {
  it('açılınca kendiliğinden koşmaz; kimlik doğrulama yok notu görünür; başlatınca sonucu gösterir', async () => {
    api.monitoring.portSshPq.mockResolvedValue({ success: true, data: { ...ssh(0, 'jump.example.com'),
      weak: ['diffie-hellman-group14-sha1'], checked_at: '2026-12-24T10:00:00Z', monitor_id: 11 } })
    render(<PortSshPqDialog monitor={PORT} onClose={() => {}} />)
    const dlg = await screen.findByRole('dialog')
    expect(within(dlg).getByText(EN['sshpq.introNoAuth'])).toBeInTheDocument()
    expect(within(dlg).getByText(EN['sshpq.introLog'])).toBeInTheDocument()
    expect(api.monitoring.portSshPq).not.toHaveBeenCalled()
    expect(document.querySelector('[data-slot="sshpq-target"]')).toHaveTextContent('Atlama sunucusu')
    fireEvent.click(document.querySelector('[data-slot="sshpq-run"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="sshpq-result"]')).not.toBeNull())
    expect(api.monitoring.portSshPq).toHaveBeenCalledWith(11, expect.objectContaining({ signal: expect.anything() }))
    const result = document.querySelector('[data-slot="sshpq-result"]')
    expect(result).toHaveAttribute('data-verdict', 'PQ_HYBRID')
    expect(result.querySelector('[data-slot="sshpq-pq"]')).toHaveTextContent('mlkem768x25519-sha256')
    expect(result.querySelector('[data-slot="sshpq-software"]')).toHaveTextContent('OpenSSH_9.9')
    expect(result.querySelector('[data-slot="sshpq-weak"]')).toHaveTextContent('diffie-hellman-group14-sha1')
    expect(result.querySelector('[data-slot="sshpq-weak-note"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="sshpq-run"]')).toHaveTextContent(EN['sshpq.again'])
  })

  it('ölçülemeyen sonuç nedeni yazar, yeşil değil; PQ satırı çizilmez', async () => {
    api.monitoring.portSshPq.mockResolvedValue({ success: true, data: { ...ssh(0, 'jump.example.com'),
      status: 'error', ssh_verdict: 'UNKNOWN', ssh_failure: 'NOT_SSH', pq_kex: [], kex: [], host_keys: [], software: null } })
    render(<PortSshPqDialog monitor={PORT} onClose={() => {}} />)
    fireEvent.click(await screen.findByRole('button', { name: EN['sshpq.run'] }))
    await waitFor(() => expect(document.querySelector('[data-slot="sshpq-result"]')).not.toBeNull())
    const result = document.querySelector('[data-slot="sshpq-result"]')
    expect(result).toHaveAttribute('data-verdict', 'UNKNOWN')
    expect(result.querySelector('[data-slot="sshpq-failure"]')).toHaveTextContent(EN['pqp.proto.f.NOT_SSH'])
    expect(result.querySelector('[data-slot="sshpq-pq"]')).toBeNull()
    expect(result.querySelector('[data-slot="pqp-proto-verdict"]').className).not.toMatch(/success/)
  })

  it.each([
    [{ success: false, status: 429, code: 'RATE_LIMITED', retry_after_seconds: 42 }, 'limited', 'Try again in 42 seconds'],
    [{ success: false, status: 429, code: 'PQC_SSH_BUSY', retry_after_seconds: 5 }, 'busy', null],
    [{ success: false, status: 405 }, 'unsupported', null],
    [{ success: false, status: 404, code: 'NOT_FOUND' }, 'unsupported', null],
    [{ success: false, status: 404 }, 'gone', null],
    [{ success: false, status: 400, code: 'PQC_SSH_NOT_SSH_PORT' }, 'notSsh', null],
    [{ success: false, status: 403 }, 'denied', null],
    [{ success: false, status: 503, code: 'PQC_SSH_UNAVAILABLE' }, 'unavailable', null],
    [{ success: false, status: 504 }, 'unsure', null],
  ])('ret: %o → %s', async (res, outcome, text) => {
    api.monitoring.portSshPq.mockResolvedValue(res)
    render(<PortSshPqDialog monitor={PORT} onClose={() => {}} />)
    fireEvent.click(await screen.findByRole('button', { name: EN['sshpq.run'] }))
    const p = await waitFor(() => { const e = document.querySelector('[data-slot="sshpq-problem"]'); expect(e).not.toBeNull(); return e })
    expect(p).toHaveAttribute('data-outcome', outcome)
    if (text) expect(p).toHaveTextContent(text)
    else expect(p).toHaveTextContent(EN[`sshpq.${outcome}`])
    expect(document.querySelector('[data-slot="sshpq-result"]')).toBeNull()
  })

  it('istek fırlarsa "sonuç bilinmiyor"; sunucu metni bilinmeyen retlerde gösterilir', async () => {
    api.monitoring.portSshPq.mockRejectedValueOnce(new Error('Failed to fetch'))
    const r = render(<PortSshPqDialog monitor={PORT} onClose={() => {}} />)
    fireEvent.click(await screen.findByRole('button', { name: EN['sshpq.run'] }))
    await waitFor(() => expect(document.querySelector('[data-slot="sshpq-problem"]')).toHaveAttribute('data-outcome', 'unsure'))
    expect(document.querySelector('[data-slot="sshpq-problem"]')).not.toHaveTextContent('Failed to fetch')
    r.unmount()
    api.monitoring.portSshPq.mockResolvedValueOnce({ success: false, status: 500, error: 'Sunucu hatası oluştu, yeniden deneyin.' })
    render(<PortSshPqDialog monitor={PORT} onClose={() => {}} />)
    fireEvent.click(await screen.findByRole('button', { name: EN['sshpq.run'] }))
    await waitFor(() => expect(document.querySelector('[data-slot="sshpq-problem"]')).toHaveAttribute('data-outcome', 'failed'))
    expect(document.querySelector('[data-slot="sshpq-problem"]')).toHaveTextContent('Sunucu hatası oluştu, yeniden deneyin.')
  })
})
