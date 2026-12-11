import { describe, it, expect } from 'vitest'
import { render } from './test-utils.jsx'
import SslCheckerPanel from '../components/SslCheckerPanel.jsx'
import { healthyPreview } from './helpers/sslPreviewFixture.js'

/** Kuantum geçişi paket D2 (2026-12-11): SSL sekmesinde hazırlık özeti — sunucunun `pqc_level` / `pqc_reasons` alanından. */
const card = () => document.querySelector('[data-slot="pqc-ssl-card"]')

describe('SSL sekmesi kuantum geçişi özeti', () => {
  it('kritik seviye: başlık, anlam ve nedenler çizilir', () => {
    render(<SslCheckerPanel data={healthyPreview({ pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA', 'BOGUS'] })} />)
    expect(card()).toHaveAttribute('data-level', 'CRITICAL')
    expect(card()).toHaveTextContent('Quantum readiness')
    const reasons = [...document.querySelectorAll('[data-slot="pqc-ssl-reason"]')].map((r) => r.dataset.code)
    expect(reasons).toEqual(['CHROME_P256_CA'])   // tanınmayan kod çizilmez
  })

  it('bilinmeyen seviye nötr kalır, neden yoksa liste çizilmez', () => {
    render(<SslCheckerPanel data={healthyPreview({ pqc_level: 'UNKNOWN' })} />)
    expect(card()).toHaveAttribute('data-level', 'UNKNOWN')
    expect(card().querySelector('.text-success')).toBeNull()
    expect(document.querySelector('[data-slot="pqc-ssl-reason"]')).toBeNull()
  })

  it('eski sunucu (alan yok) ya da hatalı kontrol → kart yok', () => {
    const { unmount } = render(<SslCheckerPanel data={healthyPreview({ pqc_level: undefined })} />)
    expect(card()).toBeNull()
    unmount()
    render(<SslCheckerPanel data={healthyPreview({ status: 'error', pqc_level: 'CRITICAL', error: 'x' })} />)
    expect(card()).toBeNull()
  })
})
