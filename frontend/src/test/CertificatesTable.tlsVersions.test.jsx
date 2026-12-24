import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'
import CertificatesTable from '../components/CertificatesTable.jsx'
import { colKeys, defaultCols, VIEW_KEY } from '../components/certtable/certTableModel.js'

/**
 * Tüm Sertifikalar — "TLS sürümleri" sütunu ve "Eski TLS açık" kısayolu (2026-12-24): sütun varsayılan kapalı, açıkken
 * şerit hücrede; alanı olmayan (elle yüklenen / eski sunucu) satırda tire; şeride dokunmak satırı açmaz, "Sertifika
 * penceresinde aç" Sağlık sekmesini açar; kısayol sunucuya `filter_tls=legacy_on` gönderir, çip + adres (`c_tlsv`)
 * taşır, ikinci basış kaldırır; eski sürüm açık sertifika yoksa ve bilinmeyen de yoksa kısayol çizilmez.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ getCertificatesPaginated: vi.fn(), getTlsGradeDrops: vi.fn() }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'

const facets = (tls) => ({ all: 3, levels: {}, windows: {}, teams: [], no_team: 0, insecure: 0, tiers: {}, nonstd_port: 0,
  trust: {}, grades: {}, tls_versions: tls })
const row = (over) => ({
  domain: 'x.example.com', issuer_cn: 'Example CA', subject: 'CN=x', not_after: '2027-01-01T00:00:00', days_remaining: 200,
  warning: false, status: 'valid', alert_level: 'valid', checked_at: '2026-10-09T08:00:00', fingerprint: 'FP', ...over,
})
const versions = (v10, v11, v12, v13) => ({ status: 'OK', '1.0': v10, '1.1': v11, '1.2': v12, '1.3': v13, probed_at: '2026-12-20T08:00:00Z' })
const ROWS = [
  row({ domain: 'modern.example.com', tls_versions: versions('off', 'off', 'on', 'on'), tls_negotiated: '1.3' }),
  row({ domain: 'legacy.example.com', tls_versions: versions('on', 'on', 'on', 'off'), tls_negotiated: '1.2' }),
  row({ domain: 'upload-key', cert_source: 'MANUAL' }),
]
const page = (data, tls = { legacy_on: 1, no_tls13: 1, tls13_only: 0, unknown: 1 }) =>
  ({ success: true, data, facets: facets(tls), pagination: { current_page: 1, total: data.length, total_pages: 1 } })

const withColumn = () => localStorage.setItem(VIEW_KEY, JSON.stringify({ cols: [...defaultCols(), 'tlsv'], colsKnown: colKeys() }))
const cell = (d) => document.querySelector(`tr[data-domain="${d}"] td[data-label="TLS versions"]`)

describe('CertificatesTable — TLS sürümleri sütunu', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorage.clear()
    window.history.replaceState(null, '', '/')
    api.getCertificatesPaginated.mockImplementation((q) => Promise.resolve(page(q.filter_tls === 'legacy_on' ? [ROWS[1]] : ROWS)))
  })
  afterEach(() => { localStorage.clear(); window.history.replaceState(null, '', '/') })

  it('sütun varsayılan kapalı', async () => {
    render(<CertificatesTable onRowClick={() => {}} />)
    await screen.findByText('legacy.example.com')
    expect(document.querySelector('thead th[data-col="tlsv"]')).toBeNull()
    expect(cell('legacy.example.com')).toBeNull()
  })

  it('açıkken şerit hücrede; alansız satırda tire; şerit satırı açmaz, ayrıntı Sağlık sekmesini açar', async () => {
    withColumn()
    const onRowClick = vi.fn()
    render(<CertificatesTable onRowClick={onRowClick} />)
    await screen.findByText('legacy.example.com')
    const strip = cell('legacy.example.com').querySelector('[data-slot="tls-versions"]')
    expect(strip).toHaveAttribute('data-legacy', 'true')
    expect(cell('modern.example.com').querySelector('[data-slot="tls-versions"]')).not.toHaveAttribute('data-legacy')
    expect(cell('upload-key').querySelector('[data-slot="tls-versions"]')).toBeNull()
    expect(cell('upload-key')).toHaveTextContent('—')
    const trigger = within(cell('legacy.example.com')).getByRole('button', { name: /TLS versions, legacy\.example\.com/ })
    fireEvent.click(trigger)
    expect(onRowClick).not.toHaveBeenCalled()
    fireEvent.click(await screen.findByRole('button', { name: 'Open in the certificate window' }))
    expect(onRowClick).toHaveBeenCalledWith('legacy.example.com', 'health')
  })

  it('kısayol süzer: filter_tls=legacy_on, çip + adres c_tlsv; ikinci basış kaldırır', async () => {
    render(<CertificatesTable onRowClick={() => {}} />)
    await screen.findByText('legacy.example.com')
    const chip = screen.getByRole('button', { name: 'Legacy TLS on: 1 certificates — show only these' })
    expect(chip).toHaveAttribute('aria-pressed', 'false')
    fireEvent.click(chip)
    await waitFor(() => expect(api.getCertificatesPaginated.mock.calls.at(-1)[0].filter_tls).toBe('legacy_on'))
    await waitFor(() => expect(document.querySelectorAll('tr[data-domain]')).toHaveLength(1))
    expect(document.querySelector('[data-filter-chip="tlsv"]')).toHaveTextContent('TLS versions: Legacy version on (1.0 / 1.1)')
    await waitFor(() => expect(new URLSearchParams(window.location.search).get('c_tlsv')).toBe('legacy_on'))
    const active = document.querySelector('[data-slot="tls-legacy-chip"]')
    expect(active).toHaveAttribute('aria-pressed', 'true')
    fireEvent.click(active)
    await waitFor(() => expect(api.getCertificatesPaginated.mock.calls.at(-1)[0].filter_tls).toBeUndefined())
  })

  it('adresteki c_tlsv açılışta süzgeç olur; geçersiz değer yok sayılır', async () => {
    window.history.replaceState(null, '', '/?c_tlsv=no_tls13')
    const { unmount } = render(<CertificatesTable onRowClick={() => {}} />)
    await waitFor(() => expect(api.getCertificatesPaginated.mock.calls.at(-1)[0].filter_tls).toBe('no_tls13'))
    unmount()
    window.history.replaceState(null, '', '/?c_tlsv=bogus')
    render(<CertificatesTable onRowClick={() => {}} />)
    await waitFor(() => expect(api.getCertificatesPaginated).toHaveBeenCalled())
    expect(api.getCertificatesPaginated.mock.calls.at(-1)[0].filter_tls).toBeUndefined()
  })

  it('eski sürüm açık yok, bilinmeyen var → nötr not; ikisi de yok → kısayol yok', async () => {
    api.getCertificatesPaginated.mockImplementation(() => Promise.resolve(page([ROWS[0]], { legacy_on: 0, no_tls13: 0, tls13_only: 0, unknown: 2 })))
    const { unmount } = render(<CertificatesTable onRowClick={() => {}} />)
    await screen.findByText('modern.example.com')
    expect(document.querySelector('[data-slot="tls-legacy-chip"]')).toBeNull()
    expect(document.querySelector('[data-slot="tls-legacy-unknown"]')).toHaveTextContent('2')
    unmount()
    api.getCertificatesPaginated.mockImplementation(() => Promise.resolve(page([ROWS[0]], { legacy_on: 0, no_tls13: 0, tls13_only: 1, unknown: 0 })))
    render(<CertificatesTable onRowClick={() => {}} />)
    await screen.findByText('modern.example.com')
    expect(document.querySelector('[data-slot="tls-legacy-chip"]')).toBeNull()
    expect(document.querySelector('[data-slot="tls-legacy-unknown"]')).toBeNull()
  })

  it('profil okunamadı: facet tls_unreadable → "okunamadı" notu ("ölçülmedi" değil); hücrede nötr "okunamadı" segmenti', async () => {
    withColumn()
    const unreadableRow = row({ domain: 'db-down.example.com', tls_versions_unreadable: true })
    api.getCertificatesPaginated.mockImplementation(() => Promise.resolve({
      ...page([unreadableRow], { legacy_on: 0, no_tls13: 0, tls13_only: 0, unknown: 0 }),
      facets: { ...facets({ legacy_on: 0, no_tls13: 0, tls13_only: 0, unknown: 0 }), tls_unreadable: 1 },
    }))
    render(<CertificatesTable onRowClick={() => {}} />)
    await screen.findByText('db-down.example.com')
    expect(document.querySelector('[data-slot="tls-legacy-chip"]')).toBeNull()
    expect(document.querySelector('[data-slot="tls-legacy-unknown"]')).toBeNull()
    expect(document.querySelector('[data-slot="tls-legacy-unreadable"]')).toHaveTextContent('could not be read')
    const strip = cell('db-down.example.com').querySelector('[data-slot="tls-versions"]')
    expect(strip).toHaveAttribute('data-mode', 'unreadable')
    expect(strip).toHaveTextContent('TLS versions could not be read')
  })

  it('başlık tıklaması sunucu sıralamasına sort_by=tls_versions gönderir', async () => {
    withColumn()
    render(<CertificatesTable onRowClick={() => {}} />)
    await screen.findByText('legacy.example.com')
    fireEvent.click(within(document.querySelector('thead th[data-col="tlsv"]')).getByRole('button'))
    await waitFor(() => expect(api.getCertificatesPaginated.mock.calls.at(-1)[0].sort_by).toBe('tls_versions'))
  })
})
