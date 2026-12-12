import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, within } from './test-utils.jsx'
import SslCheckerPanel from '../components/SslCheckerPanel.jsx'
import PqcCertSection from '../components/pqc/PqcCertSection.jsx'
import { healthyPreview } from './helpers/sslPreviewFixture.js'
import { pqcOverview } from '../../e2e/support/pqcMocks.js'

/**
 * Kuantum geçişi paket F1 (2026-12-12): sertifika penceresindeki "Kuantum geçişi" bölümü ve "Nasıl düzeltilir"
 * penceresi (adımlar, sunucu yapılandırma örnekleri, CA rehberi); Kuantum sayfasının eylem listesinden de açılır.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ pqc: { overview: vi.fn() } }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
  formatDateOnly: (s) => s || '',
}))
import { api } from '../api/client'
import PqcPage from '../components/pqc/PqcPage.jsx'

const NOW = Date.parse('2026-12-11T09:00:00Z')
const section = () => document.querySelector('[data-slot="pqc-cert-section"]')
const critical = (over = {}) => healthyPreview({
  domain: 'banka.example.com', pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA', 'LEAF_P256'],
  chrome_p256_ca: 'AFFECTED', chrome_p256_ca_link: 'INTERMEDIATE',
  chrome_p256_ca_subjects: ['CN=DigiCert Global G2 TLS ECC CA,O=DigiCert Inc,C=US'], ...over,
})

describe('sertifika penceresi — Kuantum geçişi bölümü', () => {
  it('SslCheckerPanel pqcGuide ile özet kart yerine bölümü çizer; prop yoksa eski kart', () => {
    const { unmount } = render(<SslCheckerPanel data={critical()} pqcGuide />)
    expect(section()).toHaveAttribute('data-level', 'CRITICAL')
    expect(document.querySelector('[data-slot="pqc-ssl-card"]')).toBeNull()
    unmount()
    render(<SslCheckerPanel data={critical()} />)
    expect(section()).toBeNull()
    expect(document.querySelector('[data-slot="pqc-ssl-card"]')).not.toBeNull()
  })

  it('kritik: son tarih + kalan gün, P-256 halkası, nedenler (neden önemli / ne yapmalı), kısayollar', () => {
    render(<PqcCertSection data={critical()} now={NOW} />)
    const dl = document.querySelector('[data-slot="pqc-cert-deadline"]')
    expect(dl).toHaveAttribute('data-tone', 'warning')
    expect(dl).toHaveTextContent('94 days left')
    expect(document.querySelector('[data-slot="pqc-cert-ring"]')).toHaveAttribute('data-ring', 'INTERMEDIATE')
    expect(document.querySelector('[data-slot="pqc-cert-ring"]')).toHaveTextContent('DigiCert Global G2 TLS ECC CA')
    const reasons = [...document.querySelectorAll('[data-slot="pqc-cert-reason"]')]
    expect(reasons.map((r) => r.dataset.code)).toEqual(['CHROME_P256_CA', 'LEAF_P256'])
    expect(reasons[0]).toHaveTextContent('Why it matters')
    expect(reasons[0]).toHaveTextContent('What to do')
    const tabs = [...document.querySelectorAll('[data-slot="pqc-cert-open"]')].map((b) => b.dataset.tab)
    expect(tabs).toEqual(['steps', 'ca'])   // yapılandırma nedeni yok → kısayol yok
  })

  it('eski sunucu (seviye yok) → hiçbir şey çizilmez', () => {
    render(<PqcCertSection data={healthyPreview({ pqc_level: undefined })} />)
    expect(section()).toBeNull()
  })

  it('hazır: yeşil yalnız READY, neden yok → düğme yok; bilinmeyen nötr', () => {
    const { unmount } = render(<PqcCertSection data={healthyPreview({ pqc_level: 'READY' })} now={NOW} />)
    expect(document.querySelector('[data-slot="pqc-cert-none"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="pqc-cert-open"]')).toBeNull()
    expect(document.querySelector('[data-slot="pqc-cert-deadline"]')).toHaveAttribute('data-tone', 'neutral')
    unmount()
    render(<PqcCertSection data={healthyPreview({ pqc_level: 'UNKNOWN', pqc_reasons: ['KEX_UNMEASURED'] })} now={NOW} />)
    expect(section().querySelector('.text-success')).toBeNull()
    expect([...document.querySelectorAll('[data-slot="pqc-cert-open"]')].map((b) => b.dataset.tab)).toEqual(['steps', 'config'])
  })

  it('yüklenen sertifika: dürüst not, yapılandırma kısayolu yok', () => {
    render(<PqcCertSection data={healthyPreview({ via: 'upload', pqc_level: 'NOT_APPLICABLE', pqc_reasons: [] })} now={NOW} />)
    expect(document.querySelector('[data-slot="pqc-cert-upload"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="pqc-cert-open"]')).toBeNull()
  })

  it('"Sunucu yapılandırma örnekleri" pencereyi yapılandırma sekmesinde açar: nginx kodu, IIS komutsuz + üretici notu', async () => {
    render(<PqcCertSection data={healthyPreview({ domain: 'banka.example.com', port: 8443, pqc_level: 'RISK',
      pqc_reasons: ['NO_PQ_KEX'], tls13_supported: true })} now={NOW} />)
    fireEvent.click(document.querySelector('[data-slot="pqc-cert-open"][data-tab="config"]'))
    const guide = await screen.findByText('Server software')
    expect(guide).toBeInTheDocument()
    expect(document.querySelector('[data-slot="pqc-fix-guide"]')).toHaveAttribute('data-tab', 'config')
    expect(screen.getByRole('dialog')).toHaveTextContent('How to fix — banka.example.com')
    const codes = () => [...document.querySelectorAll('[data-slot="pqc-fix-code"]')].map((c) => c.textContent)
    expect(codes()[0]).toContain('ssl_ecdh_curve X25519MLKEM768:X25519:prime256v1;')
    expect(codes().some((c) => c.includes('-connect banka.example.com:8443') && c.includes('-groups X25519MLKEM768'))).toBe(true)
    expect(screen.getAllByRole('button', { name: /^Copy:/ }).length).toBeGreaterThanOrEqual(3)
    fireEvent.click(screen.getByRole('button', { name: 'Microsoft IIS' }))
    const pq = document.querySelector('[data-slot="pqc-fix-part"][data-part="pq"]')
    expect(pq).toHaveAttribute('data-vendor', 'true')
    expect(within(pq).queryByText(/No command is given here/)).not.toBeNull()
    expect(pq.querySelector('[data-slot="pqc-fix-code"]')).toBeNull()
  })

  it('CA rehberi: zincirdeki CA tanınır (DigiCert → ticari), halka ve adımlar; özel PKI notu', async () => {
    const { unmount } = render(<PqcCertSection data={critical()} now={NOW} />)
    fireEvent.click(document.querySelector('[data-slot="pqc-cert-open"][data-tab="ca"]'))
    await screen.findByText('What to ask the CA')
    const ca = document.querySelector('[data-slot="pqc-fix-ca"]')
    expect(ca).toHaveAttribute('data-kind', 'commercial')
    expect(ca).toHaveAttribute('data-matched', 'true')
    expect(ca).toHaveTextContent('CA in the chain: DigiCert')
    expect(ca.querySelector('[data-slot="pqc-fix-leaf"]')).not.toBeNull()
    expect(ca.querySelector('[data-slot="pqc-fix-private"]')).toBeNull()
    unmount()
    render(<PqcCertSection data={healthyPreview({ pqc_level: 'READY', pqc_reasons: ['PRIVATE_PKI'] })} now={NOW} />)
    fireEvent.click(document.querySelector('[data-slot="pqc-cert-open"][data-tab="ca"]'))
    await screen.findByText('What to ask the CA')
    expect(document.querySelector('[data-slot="pqc-fix-private"]')).not.toBeNull()
  })

  it('adımlar sekmesinden yapılandırmaya geçilir; yüklenen sertifikada yapılandırma sekmesi yok', async () => {
    const { unmount } = render(<PqcCertSection data={healthyPreview({ pqc_level: 'RISK', pqc_reasons: ['NO_TLS13'] })} now={NOW} />)
    fireEvent.click(document.querySelector('[data-slot="pqc-cert-open"][data-tab="steps"]'))
    await screen.findByText('Steps')
    expect(document.querySelectorAll('[data-slot="pqc-fix-step"]')).toHaveLength(1)
    fireEvent.click(document.querySelector('[data-slot="pqc-fix-goto"][data-target="config"]'))
    expect(document.querySelector('[data-slot="pqc-fix-guide"]')).toHaveAttribute('data-tab', 'config')
    unmount()
    render(<PqcCertSection data={healthyPreview({ via: 'upload', pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA'] })} now={NOW} />)
    fireEvent.click(document.querySelector('[data-slot="pqc-cert-open"][data-tab="steps"]'))
    await screen.findByText('Steps')
    expect([...document.querySelectorAll('[data-slot="pqc-fix-tab"]')].map((x) => x.dataset.tab)).toEqual(['steps', 'ca'])
  })
})

describe('Kuantum sayfası eylem listesi — Nasıl düzeltilir', () => {
  beforeEach(() => api.pqc.overview.mockReset())

  it('satırın düğmesi o satırın girdisiyle rehberi açar', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview() })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    const btns = document.querySelectorAll('[data-slot="pqp-action-fix"]')
    expect(btns).toHaveLength(2)
    expect(btns[1]).toHaveAccessibleName('odeme.example.com — how to fix')
    fireEvent.click(btns[1])
    await screen.findByText('Steps')
    expect(screen.getByRole('dialog')).toHaveTextContent('How to fix — odeme.example.com')
    expect([...document.querySelectorAll('[data-slot="pqc-fix-step"]')].map((s) => s.dataset.code)).toEqual(['NO_TLS13', 'NO_PQ_KEX'])
    fireEvent.mouseDown(screen.getByRole('tab', { name: /Configuration/ }))
    expect([...document.querySelectorAll('[data-slot="pqc-fix-code"]')].some((c) => c.textContent.includes('odeme.example.com:8443'))).toBe(true)
  })
})
