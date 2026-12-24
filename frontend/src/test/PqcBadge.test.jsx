import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'
import PqcBadge from '../components/pqc/PqcBadge.jsx'
import CertificatesTable from '../components/CertificatesTable.jsx'

/**
 * Kuantum geçişi hazırlık rozeti (2026-12-11, paket C): seviye ve nedenler sunucudan; rozet bir düğme, dokununca
 * açıklama açılır, satır / kart tıklaması tetiklenmez; tabloda sütun (varsayılan kapalı) + süzgeç (`filter_pqc`).
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ getCertificatesPaginated: vi.fn(), getTlsGradeDrops: vi.fn() }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'

describe('PqcBadge', () => {
  it('seviye yoksa hiçbir şey çizilmez', () => {
    const { container } = render(<PqcBadge cert={{ domain: 'a' }} />)
    expect(container.querySelector('[data-slot="pqc-badge"]')).toBeNull()
  })

  it('kritik seviye: nedenler açılır, ayrıntı düğmesi geri çağırır; tıklama dışarı taşmaz', async () => {
    const outer = vi.fn()
    const onOpen = vi.fn()
    render(
      <div onClick={outer}>
        <PqcBadge cert={{ domain: 'bank.example.com', pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA', 'LEAF_P256'] }}
          rowLabel="bank.example.com" onOpenDetail={onOpen} />
      </div>,
    )
    const trigger = screen.getByRole('button', { name: /bank\.example\.com — quantum readiness: Critical/ })
    expect(trigger.querySelector('[data-slot="pqc-badge"]')).toHaveAttribute('data-level', 'CRITICAL')
    fireEvent.click(trigger)
    expect(outer).not.toHaveBeenCalled()
    const detail = await screen.findByRole('dialog', { name: 'Quantum readiness' })
    const codes = [...detail.querySelectorAll('[data-slot="pqc-reason"]')].map((e) => e.getAttribute('data-code'))
    expect(codes).toEqual(['CHROME_P256_CA', 'LEAF_P256'])
    expect(detail).toHaveTextContent('15 March 2027')
    fireEvent.click(within(detail).getByRole('button', { name: /Open certificate details/ }))
    expect(onOpen).toHaveBeenCalledTimes(1)
    expect(outer).not.toHaveBeenCalled()
  })

  // 2026-12-24 mweb: kısa ekranda (telefon, yatay tablet) açıklama ekrandan taşmaz —
  // içerik kullanılabilir yüksekliğe sınırlı, gövde kayar, ayrıntı düğmesi altta sabit kalır.
  it('açıklama kullanılabilir yüksekliğe sınırlı; gövde kayar, ayrıntı düğmesi gövde dışında', async () => {
    render(<PqcBadge cert={{ domain: 'bank.example.com', pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA', 'LEAF_P256', 'NO_PQ_KEX', 'NO_TLS13'] }}
      rowLabel="bank.example.com" onOpenDetail={() => {}} />)
    fireEvent.click(screen.getByRole('button', { name: /quantum readiness: Critical/ }))
    const detail = await screen.findByRole('dialog', { name: 'Quantum readiness' })
    expect(detail.className).toContain('max-h-(--radix-popover-content-available-height)')
    expect(detail.className).toContain('flex-col')
    expect(detail.className).toContain('overflow-hidden')
    const body = detail.querySelector('[data-slot="pqc-detail-body"]')
    expect(body).not.toBeNull()
    expect(body.className).toContain('overflow-y-auto')
    expect(body.className).toContain('min-h-0')
    expect(body.getAttribute('tabindex')).toBe('0')
    expect(body.querySelectorAll('[data-slot="pqc-reason"]').length).toBe(4)
    const open = within(detail).getByRole('button', { name: /Open certificate details/ })
    expect(body.contains(open)).toBe(false)
  })

  it('nedensiz hazır seviyede "ek bulgu yok"', async () => {
    render(<PqcBadge cert={{ domain: 'ok', pqc_level: 'READY' }} />)
    fireEvent.click(screen.getByRole('button', { name: /quantum readiness: Ready/ }))
    expect(await screen.findByText('No further findings.')).toBeInTheDocument()
  })
})

const FACETS = { all: 2, levels: {}, windows: {}, teams: [], no_team: 0, insecure: 0, tiers: {}, nonstd_port: 0, trust: {},
  grades: {}, pqc: { CRITICAL: 1, RISK: 0, PARTIAL: 0, READY: 0, UNKNOWN: 1, NOT_APPLICABLE: 0 } }
const row = (over) => ({
  domain: 'x.example.com', issuer_cn: 'Example CA', subject: 'CN=x', not_after: '2027-01-01T00:00:00', days_remaining: 200,
  warning: false, status: 'valid', alert_level: 'valid', checked_at: '2026-10-09T08:00:00', fingerprint: 'FP', ...over,
})
const ROWS = [
  row({ domain: 'p256.example.com', pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA'] }),
  row({ domain: 'old.example.com' }),
]
const page = (data) => ({ success: true, data, facets: FACETS, pagination: { current_page: 1, total: data.length, total_pages: 1 } })

describe('CertificatesTable — kuantum sütunu ve süzgeci', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorage.clear()
    window.history.replaceState(null, '', '/')
    api.getCertificatesPaginated.mockImplementation((q) => Promise.resolve(page(q.filter_pqc === 'CRITICAL' ? [ROWS[0]] : ROWS)))
  })
  afterEach(() => { localStorage.clear(); window.history.replaceState(null, '', '/') })

  it('sütun açılınca rozet; seviyesiz satırda tire; ayrıntı SSL sekmesini açar', async () => {
    localStorage.setItem('certtable-view', JSON.stringify({ cols: ['domain', 'status', 'pqc'] }))
    const onRowClick = vi.fn()
    render(<CertificatesTable onRowClick={onRowClick} />)
    await screen.findByText('old.example.com')
    const cell = (d) => document.querySelector(`tr[data-domain="${d}"] td[data-label="Quantum readiness"]`)
    expect(cell('p256.example.com').querySelector('[data-slot="pqc-badge"]')).toHaveAttribute('data-level', 'CRITICAL')
    expect(cell('old.example.com')).toHaveTextContent('—')
    fireEvent.click(within(cell('p256.example.com')).getByRole('button', { name: /quantum readiness/ }))
    expect(onRowClick).not.toHaveBeenCalled()
    fireEvent.click(await screen.findByRole('button', { name: /Open certificate details/ }))
    expect(onRowClick).toHaveBeenCalledWith('p256.example.com', 'ssl')
  })

  it('adresteki c_pq süzgeci sunucuya filter_pqc olarak gider ve çip gösterir', async () => {
    window.history.replaceState(null, '', '/?c_pq=CRITICAL')
    render(<CertificatesTable onRowClick={() => {}} />)
    await waitFor(() => expect(api.getCertificatesPaginated.mock.calls.at(-1)[0].filter_pqc).toBe('CRITICAL'))
    expect(await screen.findByText('Quantum: Critical')).toBeInTheDocument()
  })
})
