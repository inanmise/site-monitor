import { describe, it, expect, vi } from 'vitest'
import { render, screen, fireEvent } from './test-utils.jsx'
import TlsLegacyChip from '../components/tlsversions/TlsLegacyChip.jsx'

/**
 * "Eski TLS açık (N)" kısayolu (2026-12-24): sayı > 0 ya da etkin → basılı / basılmamış düğme; sayı 0 ve bilinmeyen
 * varsa etkileşimsiz nötr not ("sorun yok" denmez); hiçbiri yoksa çizilmez.
 */
describe('TlsLegacyChip', () => {
  it('sayı > 0: basılmamış düğme, sayı metinde; basınca onToggle', () => {
    const onToggle = vi.fn()
    render(<TlsLegacyChip count={3} unknown={2} onToggle={onToggle} />)
    const btn = screen.getByRole('button', { name: 'Legacy TLS on: 3 certificates — show only these' })
    expect(btn).toHaveAttribute('aria-pressed', 'false')
    expect(btn).toHaveTextContent('Legacy TLS on (3)')
    expect(btn.className).toMatch(/pointer-coarse:min-h-10/)
    fireEvent.click(btn)
    expect(onToggle).toHaveBeenCalledTimes(1)
    expect(document.querySelector('[data-slot="tls-legacy-unknown"]')).toBeNull()
  })

  it('etkin: basılı ve "süzgeci kaldır" adı; sayı 0 olsa da görünür (kaldırılabilsin)', () => {
    render(<TlsLegacyChip count={0} active onToggle={() => {}} />)
    const btn = screen.getByRole('button', { name: /Remove the legacy TLS filter/ })
    expect(btn).toHaveAttribute('aria-pressed', 'true')
    expect(btn).toHaveAttribute('data-active', 'true')
  })

  it('sayı 0 ve bilinmeyen var: nötr not, düğme yok, yeşil yok', () => {
    render(<TlsLegacyChip count={0} unknown={5} onToggle={() => {}} />)
    expect(screen.queryByRole('button')).toBeNull()
    const note = document.querySelector('[data-slot="tls-legacy-unknown"]')
    expect(note).toHaveTextContent('Legacy TLS: not known yet — TLS versions not measured on 5 of the certificates')
    expect(note.className).not.toMatch(/success/)
  })

  it('sayı 0 ve sürümler OKUNAMADI: ayrı nötr not ("ölçülmedi" denmez), düğme yok, yeşil yok', () => {
    render(<TlsLegacyChip count={0} unknown={0} unreadable={4} onToggle={() => {}} />)
    expect(screen.queryByRole('button')).toBeNull()
    expect(document.querySelector('[data-slot="tls-legacy-unknown"]')).toBeNull()
    const note = document.querySelector('[data-slot="tls-legacy-unreadable"]')
    expect(note).toHaveTextContent('Legacy TLS: cannot be counted right now — the TLS versions of 4 certificates could not be read')
    expect(note).not.toHaveTextContent('not measured on')
    expect(note.className).not.toMatch(/success/)
  })

  it('sayı 0 ve bilinmeyen yok ya da sayı bilinmiyor: hiçbir şey çizilmez', () => {
    const { container, rerender } = render(<TlsLegacyChip count={0} unknown={0} />)
    expect(container.querySelector('[data-slot^="tls-legacy"]')).toBeNull()
    expect(screen.queryByRole('button')).toBeNull()
    rerender(<TlsLegacyChip count={null} />)
    expect(container.querySelector('[data-slot^="tls-legacy"]')).toBeNull()
  })
})
