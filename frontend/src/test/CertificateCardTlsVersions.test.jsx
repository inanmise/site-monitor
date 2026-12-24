import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent, within } from './test-utils.jsx'
import CertificateCard from '../components/CertificateCard.jsx'

/**
 * Sertifika kartı — desteklenen TLS sürümleri ROZETİ (2026-12-24, şeridin yerine): durum satırında, TLS notunun
 * yanında küçük "TLS 1.2–1.3"; eski sürüm açıkken uyarı tonu; ölçülmemiş satırda kesikli "TLS ?"; alanı olmayan
 * satırda (elle yüklenen / eski sunucu) hiçbir şey; rozete dokunmak kartı açmaz, ayrıntı kutusu açılır ve "Sertifika
 * penceresinde aç" Sağlık penceresini açar. Kartta dört bölümlü şerit YOKTUR (tablo sütunu şeridi kullanır).
 */
const cert = (over = {}) => ({
  domain: 'tls.example.com', subject: 'CN=tls.example.com', issuer_cn: 'Test CA', issuer: 'Test CA',
  not_after: '2027-01-01T00:00:00', checked_at: '2026-12-20T00:00:00', status: 'valid', warning: false, days_remaining: 200,
  ...over,
})
const versions = (v10, v11, v12, v13, extra = {}) =>
  ({ status: 'OK', '1.0': v10, '1.1': v11, '1.2': v12, '1.3': v13, probed_at: '2026-12-20T08:00:00Z', ...extra })

describe('CertificateCard — TLS sürümleri rozeti', () => {
  it('ölçülmüş: durum satırında küçük rozet, açık sürüm aralığı, eski sürüm uyarısı; şerit bölümü yok', () => {
    render(<CertificateCard cert={cert({ tls_versions: versions('on', 'off', 'on', 'on'), tls_negotiated: '1.2' })} onClick={() => {}} />)
    const badge = document.querySelector('[data-slot="tls-versions"]')
    expect(badge).toHaveAttribute('data-variant', 'badge')
    expect(badge).toHaveAttribute('data-mode', 'measured')
    expect(badge).toHaveAttribute('data-legacy', 'true')
    expect(badge).toHaveAttribute('data-tone', 'warn')
    expect(badge.querySelector('[data-slot="tls-versions-badge-text"]')).toHaveTextContent('1.0, 1.2–1.3')
    expect(document.querySelector('[data-slot="tls-versions-seg"]')).toBeNull()
    // durum satırında: TLS notu rozetiyle aynı satır (kart başlığının altındaki ayrı bir satır değil)
    const trigger = badge.closest('[data-slot="tls-versions-trigger"]')
    expect(trigger).not.toBeNull()
    expect(trigger.getAttribute('aria-label')).toMatch(/TLS versions, tls\.example\.com/)
  })

  it('yalnız modern sürümler açık ve hepsi biliniyor = iyi ton; bazı sürümler bilinmiyor = "?" işareti, iyi değil', () => {
    const { unmount } = render(<CertificateCard cert={cert({ tls_versions: versions('off', 'off', 'on', 'on') })} onClick={() => {}} />)
    let badge = document.querySelector('[data-slot="tls-versions"]')
    expect(badge).toHaveAttribute('data-tone', 'good')
    expect(badge.querySelector('[data-slot="tls-versions-badge-text"]')).toHaveTextContent('1.2–1.3')
    expect(badge.querySelector('[data-slot="tls-versions-badge-mark"]')).toBeNull()
    unmount()
    render(<CertificateCard cert={cert({ tls_versions: versions('off', 'unknown', 'on', 'on') })} onClick={() => {}} />)
    badge = document.querySelector('[data-slot="tls-versions"]')
    expect(badge).toHaveAttribute('data-tone', 'neutral')
    expect(badge.querySelector('[data-slot="tls-versions-badge-mark"]')).toHaveTextContent('?')
  })

  it('ölçülmemiş: kesikli "TLS ?"; alan yoksa hiçbir şey çizilmez', () => {
    const { unmount } = render(<CertificateCard cert={cert({ tls_versions: { status: 'PENDING', '1.0': 'unknown', '1.1': 'unknown', '1.2': 'unknown', '1.3': 'unknown' } })} onClick={() => {}} />)
    const badge = document.querySelector('[data-slot="tls-versions"]')
    expect(badge).toHaveAttribute('data-mode', 'pending')
    expect(badge).toHaveAttribute('data-tone', 'unknown')
    expect(badge.querySelector('[data-slot="tls-versions-badge-text"]')).toHaveTextContent('?')
    unmount()
    render(<CertificateCard cert={cert({ cert_source: 'MANUAL' })} onClick={() => {}} />)
    expect(document.querySelector('[data-slot="tls-versions"]')).toBeNull()
  })

  it('rozete dokunmak kartı açmaz; ayrıntı kutusu açılır ve Sağlık penceresini açar', async () => {
    const onClick = vi.fn()
    const onOpenHealth = vi.fn()
    render(<CertificateCard cert={cert({ tls_versions: versions('off', 'off', 'on', 'on'), tls_negotiated: '1.3' })}
      onClick={onClick} onOpenHealth={onOpenHealth} />)
    fireEvent.click(screen.getByRole('button', { name: /TLS versions, tls\.example\.com/ }))
    expect(onClick).not.toHaveBeenCalled()
    const detail = await screen.findByRole('dialog', { name: 'Supported TLS versions' })
    expect(within(detail).getAllByRole('listitem')).toHaveLength(4)
    // kartta açıklama (lejant) yok — sürümler sözcükle yazılı
    expect(detail.querySelector('[data-slot="tls-versions-legend"]')).toBeNull()
    fireEvent.click(within(detail).getByRole('button', { name: 'Open in the certificate window' }))
    expect(onOpenHealth).toHaveBeenCalledWith('tls.example.com')
    expect(onClick).not.toHaveBeenCalled()
    expect(screen.queryByRole('dialog', { name: 'Supported TLS versions' })).toBeNull()
  })
})
