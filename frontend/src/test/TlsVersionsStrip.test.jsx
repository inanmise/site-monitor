import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent } from './test-utils.jsx'
import TlsVersionsStrip from '../components/tlsversions/TlsVersionsStrip.jsx'

vi.mock('../api/client', () => ({ formatDateSec: (s) => (s ? `@${s}` : ''), formatDate: (s) => s || '' }))

/**
 * Desteklenen TLS sürümleri şeridi (2026-12-24): dört segment (eski açık = turuncu, modern açık = yeşil, kapalı =
 * üstü çizili, bilinmiyor = kesikli "?"), son bağlantı noktası, ölçülmemiş profilde tek nötr segment, açılır ayrıntı,
 * tetik tıklaması karta / satıra taşınmaz; elle yüklenen / alanı olmayan satırda hiçbir şey çizilmez.
 */
const measured = (over = {}) => ({
  domain: 'shop.example.com',
  tls_versions: {
    '1.0': 'on', '1.1': 'off', '1.2': 'on', '1.3': 'on',
    status: 'OK', probed_at: '2026-12-23T08:00:00', via: 'direct',
    ocsp: 'on', weak_cipher: 'off', preferred_cipher: 'TLS_AES_128_GCM_SHA256',
  },
  tls_negotiated: '1.2',
  ...over,
})

const segs = (root = document) => [...root.querySelectorAll('[data-slot="tls-versions-seg"]')]

describe('TlsVersionsStrip', () => {
  it('elle yüklenen, alanı olmayan ya da eski sunucu satırında hiçbir şey çizilmez ("kapalı" değil)', () => {
    const { container, rerender } = render(<TlsVersionsStrip cert={{ domain: 'x' }} />)
    expect(container.querySelector('[data-slot="tls-versions"]')).toBeNull()
    rerender(<TlsVersionsStrip cert={measured({ cert_source: 'MANUAL' })} />)
    expect(container.querySelector('[data-slot="tls-versions"]')).toBeNull()
    rerender(<TlsVersionsStrip cert={{ domain: 'x', tls_versions: [] }} />)
    expect(container.querySelector('[data-slot="tls-versions"]')).toBeNull()
  })

  it('dört segment: tonlar durumla, son bağlantı noktası, erişilebilir ad durumu SÖZCÜKLE söyler', () => {
    render(<TlsVersionsStrip cert={measured()} />)
    const root = document.querySelector('[data-slot="tls-versions"]')
    expect(root).toHaveAttribute('data-mode', 'measured')
    expect(root).toHaveAttribute('data-legacy', 'true')
    const s = segs()
    expect(s.map((x) => `${x.dataset.version}:${x.dataset.state}`)).toEqual(['1.0:on', '1.1:off', '1.2:on', '1.3:on'])
    expect(s[0].className).toMatch(/amber/)          // eski açık = turuncu
    expect(s[1].className).toMatch(/line-through/)   // kapalı = üstü çizili
    expect(s[2].className).toMatch(/text-success/)   // modern açık = yeşil
    expect(s[2]).toHaveAttribute('data-negotiated', 'true')
    expect(s[2].querySelector('[data-slot="tls-versions-negotiated-dot"]')).not.toBeNull()
    expect(s[3]).not.toHaveAttribute('data-negotiated')
    // segmentler aria-hidden: durum düğmenin adında
    const trigger = screen.getByRole('button', {
      name: 'TLS versions, shop.example.com: TLS 1.0 on, TLS 1.1 off, TLS 1.2 on (last connection), TLS 1.3 on',
    })
    expect(trigger).toHaveAttribute('data-slot', 'tls-versions-trigger')
    // Zengin görünüm: "Eski sürüm açık" yazar; Kompakt'ta yazmaz
    expect(root).toHaveTextContent('Legacy version on')
  })

  it('Kompakt: eski sürüm metni yazılmaz (segmentler aynı)', () => {
    render(<TlsVersionsStrip cert={measured()} compact />)
    expect(document.querySelector('[data-slot="tls-versions"]')).not.toHaveTextContent('Legacy version on')
    expect(segs()).toHaveLength(4)
  })

  it('bilinmeyen sürüm ASLA yeşil değil: kesikli + "?"', () => {
    render(<TlsVersionsStrip cert={measured({ tls_versions: { '1.0': 'off', '1.1': 'off', '1.2': 'unknown', '1.3': 'on', status: 'PARTIAL' }, tls_negotiated: null })} />)
    const unknown = segs().find((x) => x.dataset.version === '1.2')
    expect(unknown).toHaveAttribute('data-state', 'unknown')
    expect(unknown.className).toMatch(/border-dashed/)
    expect(unknown.className).not.toMatch(/success/)
    expect(unknown).toHaveTextContent('1.2?')
  })

  it('profil hiç ölçülmediyse tek nötr segment "TLS profile not measured yet"', () => {
    render(<TlsVersionsStrip cert={{ domain: 'new.example.com', tls_versions: { status: 'PENDING' } }} />)
    const root = document.querySelector('[data-slot="tls-versions"]')
    expect(root).toHaveAttribute('data-mode', 'pending')
    const s = segs()
    expect(s).toHaveLength(1)
    expect(s[0]).toHaveAttribute('data-state', 'unknown')
    expect(s[0].className).not.toMatch(/success/)
    expect(root).toHaveTextContent('TLS profile not measured yet')
    fireEvent.click(screen.getByRole('button', { name: 'TLS versions, new.example.com: TLS profile not measured yet' }))
    expect(document.querySelector('[data-slot="tls-versions-detail"]')).toHaveTextContent('measured in the background')
  })

  it('ölçüm başarısız / engelli: tek nötr segment, kendi metni', () => {
    const { rerender } = render(<TlsVersionsStrip cert={{ domain: 'a', tls_versions: { '1.0': 'unknown', '1.1': 'unknown', '1.2': 'unknown', '1.3': 'unknown', status: 'FAILED' } }} />)
    expect(document.querySelector('[data-slot="tls-versions"]')).toHaveAttribute('data-mode', 'failed')
    expect(document.querySelector('[data-slot="tls-versions"]')).toHaveTextContent('TLS versions could not be measured')
    rerender(<TlsVersionsStrip cert={{ domain: 'a', tls_versions: { status: 'BLOCKED' } }} />)
    expect(document.querySelector('[data-slot="tls-versions"]')).toHaveAttribute('data-mode', 'blocked')
  })

  it('dokununca açılır ayrıntı: sürümler sözcükle, notlar, son bağlantı + takım, OCSP, zayıf takım, tercih, son ölçüm; tıklama taşınmaz', () => {
    const onOpenDetail = vi.fn()
    const onParent = vi.fn()
    render(<div onClick={onParent}><TlsVersionsStrip cert={measured()} onOpenDetail={onOpenDetail} /></div>)
    fireEvent.click(screen.getByRole('button', { name: /TLS versions, shop\.example\.com/ }))
    expect(onParent).not.toHaveBeenCalled()
    const d = document.querySelector('[data-slot="tls-versions-detail"]')
    expect(d).toHaveTextContent('Supported TLS versions')
    expect(d).toHaveTextContent('A legacy version (TLS 1.0 / 1.1) is on')
    const rows = [...d.querySelectorAll('[data-slot="tls-versions-row"]')]
    expect(rows.map((r) => r.dataset.state)).toEqual(['on', 'off', 'on', 'on'])
    expect(rows[0]).toHaveTextContent('legacy — turn it off on the server')
    expect(rows[2]).toHaveTextContent('last connection')
    expect(rows[3]).toHaveTextContent('recommended')
    // anlaşılan şifre takımı liste satırında yok — açılır kutu yalnız sürümü yazar (takım Sağlık sekmesinde)
    expect(d).toHaveTextContent('TLS 1.2')
    expect(d).not.toHaveTextContent('TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256')
    expect(d).toHaveTextContent('OCSP stapling')
    expect(d).toHaveTextContent('Weak cipher suite')
    expect(d).toHaveTextContent('Rejected')
    expect(d).toHaveTextContent('TLS_AES_128_GCM_SHA256')
    expect(d.querySelector('[data-slot="tls-versions-probed"]')).toHaveTextContent('@2026-12-23T08:00:00')
    expect(d).toHaveTextContent('direct')
    // tablo şeridinde renk açıklaması (lejant) var — kart rozetinde yok
    expect(d.querySelector('[data-slot="tls-versions-legend"]')).not.toBeNull()
    fireEvent.click(d)
    expect(onParent).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: /Open in the certificate window/ }))
    expect(onOpenDetail).toHaveBeenCalledTimes(1)
    expect(onParent).not.toHaveBeenCalled()
  })

  it('tarayıcı kipinde son bağlantının 1.2 olduğu en yüksek sürüm sayılmaz notu; zayıf takım adı yalnız kabul edilince', () => {
    render(<TlsVersionsStrip cert={measured({ tls_mode_used: 'browser', tls_versions: { ...measured().tls_versions, weak_cipher: 'on', weak_cipher_suite: 'TLS_RSA_WITH_RC4_128_SHA' } })} />)
    fireEvent.click(screen.getByRole('button', { name: /TLS versions/ }))
    const d = document.querySelector('[data-slot="tls-versions-detail"]')
    expect(d).toHaveTextContent('this is not the highest version the server supports')
    expect(d).toHaveTextContent('TLS_RSA_WITH_RC4_128_SHA')
    expect(d).toHaveTextContent('Accepted')
  })

  it('profil ile son bağlantı çelişiyor: segment bilinmiyor + "!" (yeşil değil), özet ve satır notu "yeniden ölçün" der', () => {
    render(<TlsVersionsStrip cert={measured({
      tls_versions: { '1.0': 'off', '1.1': 'off', '1.2': 'unknown', '1.3': 'on', status: 'OK', conflict: ['1.2'] },
      tls_negotiated: '1.2',
    })} />)
    const seg = segs().find((x) => x.dataset.version === '1.2')
    expect(seg).toHaveAttribute('data-state', 'unknown')
    expect(seg).toHaveAttribute('data-conflict', 'true')
    expect(seg.className).not.toMatch(/success/)
    expect(seg).toHaveTextContent('1.2!')
    const trigger = screen.getByRole('button', { name: /TLS 1\.2 unknown \(profile and last connection disagree, last connection\)/ })
    fireEvent.click(trigger)
    const d = document.querySelector('[data-slot="tls-versions-detail"]')
    const summary = d.querySelector('[data-slot="tls-versions-summary"]')
    expect(summary).toHaveAttribute('data-conflict', 'true')
    expect(summary).toHaveTextContent('The profile and the last connection disagree: the profile says TLS 1.2 is off')
    expect(summary).toHaveTextContent('Measure again')
    const row = [...d.querySelectorAll('[data-slot="tls-versions-row"]')].find((r) => r.dataset.version === '1.2')
    expect(row).toHaveAttribute('data-conflict', 'true')
    expect(row).toHaveTextContent('the profile says off but the last connection used this version — measure again')
  })

  it('profil okunamadı: tek nötr "TLS versions could not be read" segmenti; "ölçülmedi" demez', () => {
    render(<TlsVersionsStrip cert={{ domain: 'db.example.com', tls_versions_unreadable: true }} />)
    const root = document.querySelector('[data-slot="tls-versions"]')
    expect(root).toHaveAttribute('data-mode', 'unreadable')
    const s = segs()
    expect(s).toHaveLength(1)
    expect(s[0].className).not.toMatch(/success/)
    expect(root).toHaveTextContent('TLS versions could not be read')
    expect(root).not.toHaveTextContent('not measured yet')
    fireEvent.click(screen.getByRole('button', { name: 'TLS versions, db.example.com: TLS versions could not be read' }))
    expect(document.querySelector('[data-slot="tls-versions-detail"]')).toHaveTextContent('this does not mean “not measured”')
  })

  it('ayrıntı düğmesi yoksa (onOpenDetail verilmedi) "Open in the certificate window" çizilmez', () => {
    render(<TlsVersionsStrip cert={measured()} />)
    fireEvent.click(screen.getByRole('button', { name: /TLS versions/ }))
    expect(document.querySelector('[data-slot="tls-versions-open"]')).toBeNull()
  })

  it('dokunmatik hedef: tetik telefon / pointer-coarse için min 40 px sınıfı ve katman sınıfını taşır', () => {
    render(<TlsVersionsStrip cert={measured()} triggerClassName="layer-x" />)
    const trigger = screen.getByRole('button', { name: /TLS versions/ })
    expect(trigger.className).toMatch(/pointer-coarse:min-h-10/)
    expect(trigger.className).toMatch(/max-md:min-h-10/)
    expect(trigger.className).toMatch(/layer-x/)
  })
})
