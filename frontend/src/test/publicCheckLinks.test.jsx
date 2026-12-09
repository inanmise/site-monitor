import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, waitFor } from './test-utils.jsx'
import { withSidebar } from './helpers/sidebar.jsx'

/**
 * Oturumsuz SSL / TLS denetleyicisine (/check) hızlı geçiş (2026-12-10): giriş sayfası (aynı sekme) ve kenar menü
 * (yeni sekme). İkisi de yalnız `/api/branding` `public_check === true` iken çizilir; alan yoksa (eski sunucu) ya da
 * false ise çizilmez.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({
    getBranding: vi.fn(async () => ({ success: true, data: {} })),
    login: vi.fn(),
    getPublicStats: vi.fn(async () => ({ success: true, data: { monitored_targets: 1, availability_pct: 99.9 } })),
  }),
}))
import { api } from '../api/client'
import { BrandingProvider } from '../contexts/BrandingProvider.jsx'
import Login from '../pages/Login.jsx'
import Nav from '../components/Nav.jsx'
import { publicCheckEnabled } from '../components/login/PublicCheckLink.jsx'

const brandingWith = (data) => api.getBranding.mockResolvedValue({ success: true, data })
const loginLink = (c) => c.querySelector('[data-slot="login-public-check"]')
const navLink = (c) => c.querySelector('[data-nav-external="public-check"]')

const NAV_PROPS = { activeTab: 'dashboard', onTabChange: vi.fn(), username: 'testuser', onLogout: vi.fn() }

describe('publicCheckEnabled', () => {
  it('yalnız tam true kabul edilir', () => {
    expect(publicCheckEnabled({ public_check: true })).toBe(true)
    for (const v of [false, undefined, null, 'true', 1]) expect(publicCheckEnabled({ public_check: v })).toBe(false)
    expect(publicCheckEnabled(null)).toBe(false)
    expect(publicCheckEnabled({})).toBe(false)
  })
})

describe('Giriş sayfası — /check bağlantısı', () => {
  beforeEach(() => { vi.clearAllMocks(); localStorage.clear() })

  it('public_check true → aynı sekmede /check bağlantısı, başlık + açıklama', async () => {
    brandingWith({ public_check: true })
    const { container } = render(<BrandingProvider><Login onLogin={() => {}} /></BrandingProvider>)
    await waitFor(() => expect(loginLink(container)).not.toBeNull())
    const a = loginLink(container)
    expect(a.tagName).toBe('A')
    expect(a).toHaveAttribute('href', '/check')
    expect(a).not.toHaveAttribute('target')
    expect(a).toHaveAccessibleName(/SSL \/ TLS/)
    expect(a.textContent).toMatch(/post-quantum|kuantum sonrası/)
    expect(a.querySelector('svg')).not.toBeNull()   // ikon (emoji yok)
  })

  it('public_check false → bağlantı yok', async () => {
    brandingWith({ public_check: false })
    const { container } = render(<BrandingProvider><Login onLogin={() => {}} /></BrandingProvider>)
    await waitFor(() => expect(api.getBranding).toHaveBeenCalled())
    await waitFor(() => expect(container.querySelector('#lp-user')).not.toBeNull())
    await new Promise((r) => setTimeout(r, 30))   // branding yanıtı uygulansın
    expect(loginLink(container)).toBeNull()
  })

  it('alan yok (eski sunucu) → bağlantı yok', async () => {
    brandingWith({ app_name: 'SiteMonitor' })
    const { container } = render(<BrandingProvider><Login onLogin={() => {}} /></BrandingProvider>)
    await waitFor(() => expect(api.getBranding).toHaveBeenCalled())
    await waitFor(() => expect(container.querySelector('#lp-user')).not.toBeNull())
    await new Promise((r) => setTimeout(r, 30))   // branding yanıtı uygulansın
    expect(loginLink(container)).toBeNull()
  })
})

describe('Kenar menü — /check dış bağlantısı', () => {
  beforeEach(() => { vi.clearAllMocks(); localStorage.clear() })

  it('public_check true → yeni sekmede açılan bağlantı (rel noopener noreferrer, sr-only uyarı)', async () => {
    brandingWith({ public_check: true })
    const { container } = render(<BrandingProvider>{withSidebar(<Nav {...NAV_PROPS} />)}</BrandingProvider>)
    await waitFor(() => expect(navLink(container)).not.toBeNull())
    const a = navLink(container)
    expect(a.tagName).toBe('A')
    expect(a).toHaveAttribute('href', '/check')
    expect(a).toHaveAttribute('target', '_blank')
    expect(a).toHaveAttribute('rel', 'noopener noreferrer')
    expect(a).toHaveAccessibleName(/SSL \/ TLS (checker|denetleyicisi).*(new tab|yeni sekmede)/)
    expect(a.querySelector('.lucide-external-link')).not.toBeNull()
    // Sahte sekme değil: tur / sekme kancası taşımaz
    expect(a.getAttribute('data-tour')).toBeNull()
  })

  it('ikon (daraltılmış) kipte de çizilir', async () => {
    brandingWith({ public_check: true })
    const { container } = render(<BrandingProvider>{withSidebar(<Nav {...NAV_PROPS} />, { open: false })}</BrandingProvider>)
    await waitFor(() => expect(navLink(container)).not.toBeNull())
    expect(navLink(container)).toHaveAttribute('href', '/check')
  })

  it('public_check false ya da alan yok → öğe yok; sağlayıcı yoksa da yok', async () => {
    brandingWith({ public_check: false })
    const r1 = render(<BrandingProvider>{withSidebar(<Nav {...NAV_PROPS} />)}</BrandingProvider>)
    await waitFor(() => expect(api.getBranding).toHaveBeenCalled())
    expect(navLink(r1.container)).toBeNull()
    r1.unmount()

    brandingWith({})
    const r2 = render(<BrandingProvider>{withSidebar(<Nav {...NAV_PROPS} />)}</BrandingProvider>)
    await waitFor(() => expect(api.getBranding).toHaveBeenCalledTimes(2))
    expect(navLink(r2.container)).toBeNull()
    r2.unmount()

    const r3 = render(withSidebar(<Nav {...NAV_PROPS} />))
    expect(navLink(r3.container)).toBeNull()
  })
})
