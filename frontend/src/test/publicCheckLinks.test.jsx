import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, waitFor } from './test-utils.jsx'
import { withSidebar } from './helpers/sidebar.jsx'

/**
 * Oturumsuz SSL / TLS denetleyicisine (/check) hızlı geçiş (2026-12-10): giriş sayfası (aynı sekme), yalnız
 * `/api/branding` `public_check === true` iken; alan yoksa (eski sunucu) ya da false ise çizilmez. Kenar menüde öğe YOK
 * (kullanıcı kararı: yalnız giriş sayfasından erişilsin).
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
    // Giriş formunun bulunduğu panelin EN ÜSTÜNDE (2026-12-11): tanıtım alanında değil, form alanlarından ÖNCE
    expect(a.closest('.lp-left')).toBeNull()
    expect(a.closest('.lp-form-wrap')).not.toBeNull()
    const user = container.querySelector('#lp-user')
    expect(a.compareDocumentPosition(user) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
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

describe('Kenar menü — /check öğesi yok (2026-12-10 kullanıcı kararı: yalnız giriş sayfasından)', () => {
  beforeEach(() => { vi.clearAllMocks(); localStorage.clear() })

  it('public_check true iken bile kenar menüde (geniş ve ikon kipinde) /check bağlantısı yok', async () => {
    brandingWith({ public_check: true })
    const r1 = render(<BrandingProvider>{withSidebar(<Nav {...NAV_PROPS} />)}</BrandingProvider>)
    await waitFor(() => expect(api.getBranding).toHaveBeenCalled())
    await new Promise((r) => setTimeout(r, 30))   // branding yanıtı uygulansın
    expect(navLink(r1.container)).toBeNull()
    expect(r1.container.querySelector('a[href="/check"]')).toBeNull()
    r1.unmount()

    const r2 = render(<BrandingProvider>{withSidebar(<Nav {...NAV_PROPS} />, { open: false })}</BrandingProvider>)
    await waitFor(() => expect(api.getBranding).toHaveBeenCalledTimes(2))
    await new Promise((r) => setTimeout(r, 30))
    expect(r2.container.querySelector('a[href="/check"]')).toBeNull()
  })
})
