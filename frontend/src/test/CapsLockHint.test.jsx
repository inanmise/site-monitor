import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent } from './test-utils.jsx'
import CapsLockHint, { readCapsLock, useCapsLock } from '../components/ui/CapsLockHint.jsx'
import Login from '../pages/Login.jsx'
import PasswordChangeModal from '../components/admin/PasswordChangeModal.jsx'

/**
 * Caps Lock uyarısı (D3 paketi, 2026-12-03, öneri 13): parola alanında `getModifierState('CapsLock')` açıksa alanın altında
 * "Caps Lock açık" görünür; canlı bölge her zaman DOM'da (yalnız metni değişir), alanın aria-describedby'ı onu gösterir;
 * odaktan çıkınca gizlenir; tarayıcı durumu bildirmezse hiç çıkmaz. Giriş isteği değişmez.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    login: vi.fn(async () => ({ success: false, status: 401, error: 'Kullanıcı adı veya şifre hatalı' })),
    getPublicStats: vi.fn(async () => ({ success: true, data: { monitored_targets: 1, availability_pct: 99.9 } })),
    me: { changePassword: vi.fn(async () => ({ success: true })) },
  }),
}))
import { api } from '../api/client'

/** getModifierState'i verilen değerle döndüren klavye olayı (jsdom KeyboardEvent init'i CapsLock'u desteklemez). */
function capsKey(el, type, on) {
  const ev = new KeyboardEvent(type, { key: 'a', bubbles: true })
  Object.defineProperty(ev, 'getModifierState', { value: (k) => (k === 'CapsLock' ? on : false) })
  fireEvent(el, ev)
}

function Harness() {
  const caps = useCapsLock()
  return (
    <div>
      <input aria-label="parola" type="password" aria-describedby={caps.hintId} {...caps.inputProps} />
      <CapsLockHint state={caps} />
    </div>
  )
}

beforeEach(() => { vi.clearAllMocks() })

describe('readCapsLock', () => {
  it('getModifierState yoksa null (bilinmiyor = gösterme); varsa boolean', () => {
    expect(readCapsLock({})).toBeNull()
    expect(readCapsLock(null)).toBeNull()
    expect(readCapsLock({ getModifierState: (k) => k === 'CapsLock' })).toBe(true)
    expect(readCapsLock({ getModifierState: () => false })).toBe(false)
    expect(readCapsLock({ getModifierState: () => { throw new Error('x') } })).toBeNull()
  })
})

describe('useCapsLock + CapsLockHint', () => {
  it('açık olunca görünür + canlı bölge metni; kapanınca ve odaktan çıkınca gizlenir', () => {
    render(<Harness />)
    const input = screen.getByLabelText('parola')
    const live = document.querySelector('[data-slot="caps-lock-live"]')
    expect(live).toBeInTheDocument()            // her zaman DOM'da
    expect(live).toHaveAttribute('aria-live', 'polite')
    expect(live).toHaveTextContent('')
    expect(input.getAttribute('aria-describedby')).toBe(live.id)
    expect(document.querySelector('[data-slot="caps-lock-hint"]')).toBeNull()

    capsKey(input, 'keydown', true)
    expect(document.querySelector('[data-slot="caps-lock-hint"]')).toHaveTextContent(/Caps Lock/)
    expect(live).toHaveTextContent(/Caps Lock/)

    capsKey(input, 'keyup', false)
    expect(document.querySelector('[data-slot="caps-lock-hint"]')).toBeNull()

    capsKey(input, 'keydown', true)
    fireEvent.blur(input)
    expect(document.querySelector('[data-slot="caps-lock-hint"]')).toBeNull()
    expect(live).toHaveTextContent('')
  })

  it('tarayıcı durumu bildirmezse uyarı hiç çıkmaz', () => {
    render(<Harness />)
    const input = screen.getByLabelText('parola')
    const ev = new KeyboardEvent('keydown', { key: 'A', bubbles: true })
    Object.defineProperty(ev, 'getModifierState', { value: undefined })
    fireEvent(input, ev)
    expect(document.querySelector('[data-slot="caps-lock-hint"]')).toBeNull()
  })
})

describe('Giriş ekranı', () => {
  it('parola alanında Caps Lock açıkken uyarı görünür; giriş isteği ve gövdesi değişmez', async () => {
    render(<Login onLogin={() => {}} />)
    const pass = document.getElementById('lp-pass')
    const live = document.querySelector('[data-slot="caps-lock-live"]')
    expect(pass.getAttribute('aria-describedby')).toContain(live.id)
    capsKey(pass, 'keydown', true)
    expect(screen.getByText(/Caps Lock (açık|is on)/, { selector: '[data-slot="caps-lock-hint"] span' })).toBeInTheDocument()

    fireEvent.change(document.getElementById('lp-user'), { target: { value: 'demo' } })
    fireEvent.change(pass, { target: { value: 'PAROLA' } })
    fireEvent.submit(pass.closest('form'))
    await vi.waitFor(() => expect(api.login).toHaveBeenCalledTimes(1))
    // Yalnız ipucu: istek parolayı OLDUĞU gibi gönderir (büyük harf düzeltmesi vb. yok)
    expect(JSON.stringify(api.login.mock.calls[0])).toContain('PAROLA')
  })
})

describe('Parola değiştirme penceresi', () => {
  it('üç parola alanının her biri kendi uyarısını gösterir', () => {
    render(<PasswordChangeModal mode="self" targetUser={{ username: 'admin', id: 1 }} onClose={() => {}} />)
    const inputs = document.querySelectorAll('input[type="password"]')
    expect(inputs.length).toBe(3)
    capsKey(inputs[1], 'keydown', true)
    const hints = document.querySelectorAll('[data-slot="caps-lock-hint"]')
    expect(hints.length).toBe(1)
    const live = document.getElementById(hints[0].previousElementSibling.id)
    expect(inputs[1].getAttribute('aria-describedby')).toContain(live.id)
    expect(inputs[0].getAttribute('aria-describedby')).not.toContain(live.id)
  })
})
