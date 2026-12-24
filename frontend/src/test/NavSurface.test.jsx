import { describe, it, expect, vi, afterEach } from 'vitest'
import { render, screen, fireEvent, within } from './test-utils.jsx'
import { withSidebar } from './helpers/sidebar.jsx'
import { THEMES } from '../theme/themes.js'
import NavSurface, { navSurfaceOf, NAVY_SURFACE_THEMES } from '../components/nav/NavSurface.jsx'
import Nav from '../components/Nav.jsx'
import MobileTopBar from '../components/nav/MobileTopBar.jsx'

/**
 * Belirgin menü (2026-12-24, kullanıcı kararı "Koyu lacivert panel"): taban Açık temada kenar çubuğunun içi koyu lacivert
 * bir yüzeydir (iç içe koyu şema + lacivert jetonlar). Koyu tema ve altı ek tema kendi kenar çubuğu renklerini korur —
 * yüzey hiçbir öznitelik yazmaz. Telefon çekmecesi (Sheet) öznitelikleri SheetContent'e geçirmediği için yüzey Nav'ın
 * İÇİNDE sarar; bu test çekmecede de lacivertin geldiğini kanıtlar.
 */
const THEME_KEY = 'site-monitor-theme'
const PROPS = { activeTab: 'monitoring', onTabChange: vi.fn(), username: 'u1', onLogout: vi.fn() }

afterEach(() => {
  localStorage.removeItem(THEME_KEY)
  window.innerWidth = 1024
})

describe('NavSurface — lacivert kenar çubuğu yüzeyi', () => {
  it('yalnız Açık tema laciverttir; diğer yedi tema yüzey vermez', () => {
    expect(NAVY_SURFACE_THEMES).toEqual(['light'])
    for (const t of THEMES) expect(navSurfaceOf(t.id), t.id).toBe(t.id === 'light' ? 'navy' : null)
    expect(navSurfaceOf(undefined)).toBeNull()
    expect(navSurfaceOf('bilinmeyen')).toBeNull()
  })

  it('Açık temada iç içe koyu şema + lacivert yüzey yazar', () => {
    localStorage.setItem(THEME_KEY, 'light')
    render(<NavSurface><span>içerik</span></NavSurface>)
    const surface = document.querySelector('[data-slot="nav-surface"]')
    expect(surface).toHaveAttribute('data-nav-surface', 'navy')
    expect(surface).toHaveAttribute('data-scheme', 'dark')
    expect(surface.className).toContain('bg-sidebar')
    expect(within(surface).getByText('içerik')).toBeInTheDocument()
  })

  for (const id of ['dark', 'blueprint', 'parchment', 'alloy']) {
    it(`${id} temasında öznitelik yazmaz (tema kendi kenar çubuğunu korur)`, () => {
      localStorage.setItem(THEME_KEY, id)
      render(<NavSurface><span>içerik</span></NavSurface>)
      const surface = document.querySelector('[data-slot="nav-surface"]')
      expect(surface).not.toHaveAttribute('data-nav-surface')
      expect(surface).not.toHaveAttribute('data-scheme')
    })
  }

  it('masaüstü kenar çubuğu: menü öğeleri lacivert yüzeyin İÇİNDE', () => {
    localStorage.setItem(THEME_KEY, 'light')
    const { container } = render(withSidebar(<Nav {...PROPS} />))
    const surface = container.querySelector('[data-slot="nav-surface"]')
    expect(surface).toHaveAttribute('data-nav-surface', 'navy')
    expect(surface.closest('[data-slot="sidebar"]')).not.toBeNull()
    expect(surface.querySelector('[data-tour="nav-tab-dashboard"]')).not.toBeNull()
    expect(surface.querySelector('[data-tour="nav-user"]')).not.toBeNull()
  })

  it('telefon çekmecesi de lacivert yüzeyi taşır', () => {
    localStorage.setItem(THEME_KEY, 'light')
    window.innerWidth = 390
    render(withSidebar(
      <>
        <MobileTopBar onTabChange={vi.fn()} username="u1" />
        <Nav {...PROPS} />
      </>,
    ))
    fireEvent.click(screen.getByRole('button', { name: /^(Open menu|Menüyü aç)$/ }))
    const sheet = screen.getByRole('dialog')
    const surface = sheet.querySelector('[data-slot="nav-surface"]')
    expect(surface).toHaveAttribute('data-nav-surface', 'navy')
    expect(within(surface).getByRole('button', { name: /^Certificate dashboard$/ })).toBeInTheDocument()
  })

  it('etkin sekme dolgulu birincil kutudur (sol şerit yok)', () => {
    localStorage.setItem(THEME_KEY, 'light')
    const { container } = render(withSidebar(<Nav {...PROPS} activeTab="dashboard" />))
    const active = container.querySelector('[data-tour="nav-tab-dashboard"]')
    expect(active).toHaveAttribute('data-active', 'true')
    expect(active.className).toContain('data-[active=true]:bg-sidebar-primary')
    expect(active.className).toContain('data-[active=true]:text-sidebar-primary-foreground')
    expect(active.className).not.toMatch(/border-l-|before:/)
  })
})
