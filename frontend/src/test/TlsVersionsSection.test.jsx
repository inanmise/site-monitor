import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent } from './test-utils.jsx'
import TlsVersionsSection from '../components/tlsversions/TlsVersionsSection.jsx'

vi.mock('../api/client', () => ({ formatDateSec: (s) => (s ? `@${s}` : ''), formatDate: (s) => s || '' }))

/**
 * Sertifika penceresi Sağlık sekmesi — desteklenen TLS sürümleri bölümü (2026-12-24): `/tls-grade` yanıtının
 * `tls_versions` / `tls_negotiated` alanları; sürüm tablosu + notlar, çıkarım notu, son bağlantı, "Yeniden ölç" yalnız
 * `can_rescan` ile; alan yoksa (eski sunucu / elle yüklenen) bölüm çizilmez.
 */
const detail = (over = {}) => ({
  domain: 'shop.example.com',
  state: 'graded',
  can_rescan: true,
  profile: { status: 'PARTIAL', probed_at: '2026-12-23T08:00:00', via: 'proxy', protocols: { tls13: 'NO', tls12: 'UNKNOWN', tls11: 'NO', tls10: 'YES' } },
  tls_versions: { '1.0': 'on', '1.1': 'off', '1.2': 'on', '1.3': 'off', status: 'PARTIAL', probed_at: '2026-12-23T08:00:00', via: 'proxy', ocsp: 'unknown', weak_cipher: 'off' },
  tls_negotiated: '1.2',
  negotiated: { tls_version: 'TLSv1.2', cipher_suite: 'TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384', tls_mode_used: 'default' },
  ...over,
})

describe('TlsVersionsSection', () => {
  it('alan yoksa hiçbir şey çizilmez (eski sunucu / elle yüklenen)', () => {
    const { container } = render(<TlsVersionsSection data={{ domain: 'x', state: 'not_applicable', profile: null }} />)
    expect(container.querySelector('[data-slot="tls-versions-section"]')).toBeNull()
  })

  it('sürüm tablosu: durumlar, notlar, son bağlantı ve çıkarım notu', () => {
    render(<TlsVersionsSection data={detail()} onRescan={() => {}} />)
    const sec = document.querySelector('[data-slot="tls-versions-section"]')
    expect(sec).toHaveAttribute('data-mode', 'measured')
    expect(sec).toHaveAttribute('data-legacy', 'true')
    expect(screen.getByRole('region', { name: 'Supported TLS versions' })).toBe(sec)
    const rows = [...sec.querySelectorAll('[data-slot="tls-versions-table-row"]')]
    expect(rows.map((r) => `${r.dataset.version}:${r.dataset.state}`)).toEqual(['1.0:on', '1.1:off', '1.2:on', '1.3:off'])
    expect(rows[0]).toHaveTextContent('legacy — turn it off on the server')
    expect(rows[2]).toHaveTextContent('last connection')
    // profil 1.2'yi bilmiyor, son bağlantı 1.2 → "son bağlantıdan biliniyor"
    expect(rows[2]).toHaveAttribute('data-inferred', 'true')
    expect(rows[2]).toHaveTextContent('known from the last connection')
    expect(rows[0]).not.toHaveAttribute('data-inferred')
    expect(rows[3]).toHaveTextContent('turning it on is recommended')
    expect(sec).toHaveTextContent('A legacy version (TLS 1.0 / 1.1) is on')
    // şifre takımı pencere ayrıntısından (negotiated.cipher_suite) — liste satırı taşımaz
    expect(sec.querySelector('[data-slot="tls-versions-section-negotiated"]')).toHaveTextContent('TLS 1.2 · TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384')
    expect(sec).toHaveTextContent('through the proxy')
    const probed = sec.querySelector('[data-slot="tls-versions-section-probed"]')
    expect(probed).toHaveTextContent('@2026-12-23T08:00:00')
    // profil durumu çevrilmiş (ham PARTIAL kodu yazılmaz); elle tarama değil
    expect(probed).toHaveTextContent('incomplete')
    expect(probed).not.toHaveTextContent('PARTIAL')
    expect(probed).not.toHaveTextContent('scanned manually')
  })

  it('son ölçüm satırı: elle taramayı ve tanınmayan durumu çevirerek yazar; takımı olmayan son bağlantı yalnız sürüm', () => {
    render(<TlsVersionsSection data={detail({
      profile: { status: 'WEIRD', trigger: 'MANUAL', probed_at: '2026-12-23T08:00:00', protocols: {} },
      negotiated: { tls_version: 'TLSv1.2', cipher_suite: '  ', tls_mode_used: 'default' },
    })} />)
    const probed = document.querySelector('[data-slot="tls-versions-section-probed"]')
    expect(probed).toHaveTextContent('scanned manually')
    expect(probed).toHaveTextContent('failed')
    expect(probed).not.toHaveTextContent('WEIRD')
    expect(document.querySelector('[data-slot="tls-versions-section-negotiated"]').textContent).toBe('TLS 1.2')
  })

  it('profil ile son bağlantı çelişiyor: bilinmiyor + uyarı cümlesi "Yeniden ölç" önerir; yeşil değil', () => {
    render(<TlsVersionsSection data={detail({
      profile: { status: 'OK', probed_at: '2026-12-23T08:00:00', protocols: { tls13: 'NO', tls12: 'YES', tls11: 'NO', tls10: 'NO' } },
      tls_versions: { '1.0': 'off', '1.1': 'off', '1.2': 'on', '1.3': 'unknown', status: 'OK', conflict: ['1.3'], probed_at: '2026-12-23T08:00:00' },
      tls_negotiated: '1.3',
      negotiated: { tls_version: 'TLSv1.3', cipher_suite: 'TLS_AES_128_GCM_SHA256', tls_mode_used: 'default' },
    })} onRescan={() => {}} />)
    const sec = document.querySelector('[data-slot="tls-versions-section"]')
    expect(sec).toHaveAttribute('data-conflict', 'true')
    const summary = sec.querySelector('[data-slot="tls-versions-section-summary"]')
    expect(summary).toHaveTextContent('The profile and the last connection disagree: the profile says TLS 1.3 is off')
    expect(summary).toHaveTextContent('Measure again')
    expect(summary.className).toMatch(/amber/)
    const row = [...sec.querySelectorAll('[data-slot="tls-versions-table-row"]')].find((r) => r.dataset.version === '1.3')
    expect(row).toHaveAttribute('data-state', 'unknown')
    expect(row).toHaveAttribute('data-conflict', 'true')
    expect(row).toHaveTextContent('measure again')
    expect(row.innerHTML).not.toMatch(/text-success/)
    // çelişen sürüm "son bağlantıdan biliniyor" DEĞİL
    expect(row).not.toHaveAttribute('data-inferred')
    expect(screen.getAllByRole('button', { name: 'Measure again' })).toHaveLength(1)
  })

  it('"Yeniden ölç" yalnız can_rescan ile; meşgulken kilitli; tıklama onRescan çağırır', () => {
    const onRescan = vi.fn()
    const { rerender } = render(<TlsVersionsSection data={detail()} onRescan={onRescan} />)
    fireEvent.click(screen.getByRole('button', { name: 'Measure again' }))
    expect(onRescan).toHaveBeenCalledTimes(1)
    rerender(<TlsVersionsSection data={detail()} onRescan={onRescan} busy />)
    expect(document.querySelector('[data-slot="tls-versions-rescan"]')).toBeDisabled()
    rerender(<TlsVersionsSection data={detail({ can_rescan: false })} onRescan={onRescan} />)
    expect(document.querySelector('[data-slot="tls-versions-rescan"]')).toBeNull()
  })

  it('profil hiç ölçülmediyse tablo yok, durum cümlesi + "Henüz ölçülmedi"', () => {
    render(<TlsVersionsSection data={detail({ profile: null, tls_versions: { status: 'PENDING' }, tls_negotiated: null, negotiated: null })} onRescan={() => {}} />)
    const sec = document.querySelector('[data-slot="tls-versions-section"]')
    expect(sec).toHaveAttribute('data-mode', 'pending')
    expect(sec.querySelector('[data-slot="tls-versions-table-row"]')).toBeNull()
    expect(sec).toHaveTextContent('TLS profile not measured yet')
    expect(sec).toHaveTextContent('Not measured yet')
    expect(sec).toHaveTextContent('Not known yet')
  })

  it('tarayıcı kipi notu', () => {
    render(<TlsVersionsSection data={detail({ negotiated: { tls_version: 'TLSv1.2', cipher_suite: null, tls_mode_used: 'browser' } })} />)
    expect(document.querySelector('[data-slot="tls-versions-section"]')).toHaveTextContent('this is not the highest version the server supports')
  })
})
