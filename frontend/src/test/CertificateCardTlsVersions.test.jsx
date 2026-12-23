import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent, within } from './test-utils.jsx'
import CertificateCard from '../components/CertificateCard.jsx'

/**
 * Sertifika kartı — desteklenen TLS sürümleri şeridi (2026-12-24): ölçülmüş satırda dört bölüm, eski sürüm açıkken
 * uyarı; ölçülmemiş satırda tek nötr bölüm; alanı olmayan satırda (elle yüklenen / eski sunucu) hiçbir şey; şeride
 * dokunmak kartı açmaz, "Sertifika penceresinde aç" Sağlık penceresini açar.
 */
const cert = (over = {}) => ({
  domain: 'tls.example.com', subject: 'CN=tls.example.com', issuer_cn: 'Test CA', issuer: 'Test CA',
  not_after: '2027-01-01T00:00:00', checked_at: '2026-12-20T00:00:00', status: 'valid', warning: false, days_remaining: 200,
  ...over,
})
const versions = (v10, v11, v12, v13, extra = {}) =>
  ({ status: 'OK', '1.0': v10, '1.1': v11, '1.2': v12, '1.3': v13, probed_at: '2026-12-20T08:00:00Z', ...extra })

describe('CertificateCard — TLS sürümleri şeridi', () => {
  it('ölçülmüş: dört bölüm, eski sürüm açık uyarısı, son bağlantı işareti', () => {
    render(<CertificateCard cert={cert({ tls_versions: versions('on', 'off', 'on', 'on'), tls_negotiated: '1.2' })} onClick={() => {}} />)
    const strip = document.querySelector('[data-slot="tls-versions"]')
    expect(strip).toHaveAttribute('data-mode', 'measured')
    expect(strip).toHaveAttribute('data-legacy', 'true')
    const segs = strip.querySelectorAll('[data-slot="tls-versions-seg"]')
    expect([...segs].map((s) => s.getAttribute('data-version'))).toEqual(['1.0', '1.1', '1.2', '1.3'])
    expect([...segs].map((s) => s.getAttribute('data-state'))).toEqual(['on', 'off', 'on', 'on'])
    expect(strip.querySelector('[data-slot="tls-versions-seg"][data-version="1.2"]')).toHaveAttribute('data-negotiated', 'true')
  })

  it('ölçülmemiş: tek nötr bölüm; alan yoksa hiçbir şey çizilmez', () => {
    const { unmount } = render(<CertificateCard cert={cert({ tls_versions: { status: 'PENDING', '1.0': 'unknown', '1.1': 'unknown', '1.2': 'unknown', '1.3': 'unknown' } })} onClick={() => {}} />)
    const strip = document.querySelector('[data-slot="tls-versions"]')
    expect(strip).toHaveAttribute('data-mode', 'pending')
    expect(strip.querySelectorAll('[data-slot="tls-versions-seg"]')).toHaveLength(1)
    unmount()
    render(<CertificateCard cert={cert({ cert_source: 'MANUAL' })} onClick={() => {}} />)
    expect(document.querySelector('[data-slot="tls-versions"]')).toBeNull()
  })

  it('şeride dokunmak kartı açmaz; ayrıntı Sağlık penceresini açar', async () => {
    const onClick = vi.fn()
    const onOpenHealth = vi.fn()
    render(<CertificateCard cert={cert({ tls_versions: versions('off', 'off', 'on', 'on'), tls_negotiated: '1.3' })}
      onClick={onClick} onOpenHealth={onOpenHealth} />)
    const strip = document.querySelector('[data-slot="tls-versions"]')
    fireEvent.click(within(strip).getByRole('button', { name: /TLS versions, tls\.example\.com/ }))
    expect(onClick).not.toHaveBeenCalled()
    const detail = await screen.findByRole('dialog', { name: 'Supported TLS versions' })
    expect(within(detail).getAllByRole('listitem')).toHaveLength(4)
    fireEvent.click(within(detail).getByRole('button', { name: 'Open in the certificate window' }))
    expect(onOpenHealth).toHaveBeenCalledWith('tls.example.com')
    expect(onClick).not.toHaveBeenCalled()
  })
})
