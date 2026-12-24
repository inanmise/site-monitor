import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

/**
 * Sertifika Panosu — "Eski TLS açık (N)" kısayolu, App boru hattıyla (2026-12-24): sayı yalnız ölçülmüş ve eski sürümü
 * (1.0 / 1.1) açık aktif kartlardan; basınca kartlar yalnız onlara iner ve üst şerit süzgeci söyler; ikinci basış
 * kaldırır. Alanı olmayan satır (eski sunucu / elle yüklenen) sayılmaz ve "ölçülmedi" sayısına da girmez. Sayı, kartların
 * süzüldüğü listeden (arama / takım / … süzgeçleri uygulanmış) sayılır — düğmedeki N basınca görünen kart sayısıdır.
 */
const fx = vi.hoisted(() => {
  const v = (a, b, c, d) => ({ status: 'OK', '1.0': a, '1.1': b, '1.2': c, '1.3': d, probed_at: '2026-12-20T08:00:00Z' })
  const base = { status: 'valid', warning: false, days_remaining: 200, alert_level: 'valid', not_after: '2027-04-01T00:00:00', checked_at: '2026-12-20T08:00:00' }
  return {
    certs: [
      { ...base, domain: 'eski.example.com', tls_versions: v('on', 'on', 'on', 'off'), tls_negotiated: '1.2' },
      { ...base, domain: 'modern.example.com', tls_versions: v('off', 'off', 'on', 'on'), tls_negotiated: '1.3' },
      { ...base, domain: 'alansiz.example.com' },
      { ...base, domain: 'ikinci-eski.example.org', tls_versions: v('on', 'off', 'on', 'on'), tls_negotiated: '1.3' },
    ],
  }
})

vi.mock('../api/client', () => {
  const overrides = {
    getMe: () => Promise.resolve({ success: true, username: 'tester', system_role: 'ADMIN', global_admin: true, tour: { status: 'dismissed' } }),
    getCertificates: () => Promise.resolve({ success: true, data: fx.certs, timestamp: '2026-12-20T08:00:00' }),
  }
  function deepMock(ov = {}) {
    const cache = new Map()
    return new Proxy(function () {}, {
      get(_t, key) {
        if (key === 'then') return undefined
        if (typeof key !== 'string') return undefined
        if (key in ov && typeof ov[key] === 'function') return ov[key]
        if (!cache.has(key)) cache.set(key, deepMock(key in ov ? ov[key] : {}))
        return cache.get(key)
      },
      apply() { return Promise.resolve({ success: true, data: [] }) },
    })
  }
  return { api: deepMock(overrides), formatDate: (v) => String(v ?? ''), formatDateSec: (v) => String(v ?? '') }
})

import App from '../App.jsx'
import './appLazyWarmup.js'

const cardOrder = () => [...document.querySelectorAll('[data-slot="cert-grid"] [data-slot="card"]')].map((c) => c.getAttribute('data-domain')).sort()

describe('Sertifika Panosu — Eski TLS açık kısayolu (App boru hattı)', () => {
  beforeEach(() => {
    localStorage.clear()
    try { sessionStorage.clear() } catch { /* jsdom */ }
    window.history.replaceState({}, '', '/')
  })
  afterEach(() => { window.history.replaceState({}, '', '/') })

  const ALL = ['alansiz.example.com', 'eski.example.com', 'ikinci-eski.example.org', 'modern.example.com']

  it('sayı yalnız ölçülmüş eski sürüm açık kartlardan; basınca süzer, ikinci basış kaldırır', async () => {
    render(<App />)
    const chip = await screen.findByRole('button', { name: 'Legacy TLS on: 2 certificates — show only these' }, { timeout: 5000 })
    expect(chip).toHaveTextContent('Legacy TLS on (2)')
    expect(document.querySelector('[data-slot="tls-legacy-unknown"]')).toBeNull()
    await waitFor(() => expect(cardOrder()).toEqual(ALL))
    fireEvent.click(chip)
    await waitFor(() => expect(cardOrder()).toEqual(['eski.example.com', 'ikinci-eski.example.org']))
    const active = document.querySelector('[data-slot="tls-legacy-chip"]')
    expect(active).toHaveAttribute('aria-pressed', 'true')
    // etkin düğmenin adındaki sayı = görünen kart sayısı
    expect(active).toHaveAccessibleName('Remove the legacy TLS filter (2 certificates shown)')
    fireEvent.click(active)
    await waitFor(() => expect(cardOrder()).toEqual(ALL))
    expect(document.querySelector('[data-slot="tls-legacy-chip"]')).toHaveAttribute('aria-pressed', 'false')
  })

  it('arama süzgeci açıkken sayı yalnız aramaya uyan kartlardan; basınca görünen kart sayısı düğmedekiyle aynı', async () => {
    window.history.replaceState({}, '', '/?q=example.org')
    render(<App />)
    const chip = await screen.findByRole('button', { name: 'Legacy TLS on: 1 certificates — show only these' }, { timeout: 5000 })
    expect(chip).toHaveTextContent('Legacy TLS on (1)')
    await waitFor(() => expect(cardOrder()).toEqual(['ikinci-eski.example.org']))
    fireEvent.click(chip)
    await waitFor(() => expect(cardOrder()).toEqual(['ikinci-eski.example.org']))
    expect(document.querySelector('[data-slot="tls-legacy-chip"]')).toHaveAttribute('aria-pressed', 'true')
  })
})
