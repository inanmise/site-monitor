import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'

/**
 * Komut paleti → oturumsuz SSL / TLS denetleyicisi (/check, 2026-12-10). Hızlı eylem yalnız sunucu `public_check === true`
 * derse görünür (kenar menüsündeki öğeyle aynı kural); seçilince /check YENİ SEKMEDE açılır (noopener, noreferrer).
 * "ssl", "tls", "check" gibi sözcüklerle de bulunur.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({
    getBranding: vi.fn(async () => ({ success: true, data: {} })),
    search: vi.fn(async () => ({ success: true, data: [] })),
    getCertificatesPaginated: vi.fn(async () => ({ success: true, data: [] })),
    users: { directory: vi.fn(async () => ({ success: true, data: [] })) },
  }),
  getRecentFailures: () => [],
}))
import { api } from '../api/client'
import { BrandingProvider } from '../contexts/BrandingProvider.jsx'
import CommandPalette from '../components/CommandPalette.jsx'

const TABS = [{ id: 'dashboard', label: 'Genel Bakış' }]
const LABEL = /^(SSL \/ TLS checker|SSL \/ TLS denetleyicisi)/
const openWithKey = () => { fireEvent.keyDown(window, { key: 'k', ctrlKey: true }); return screen.getByRole('combobox') }
const actionsGroup = () => screen.getByText(/Quick actions|Hızlı eylemler/, { selector: '[cmdk-group-heading]' }).closest('[cmdk-group]')
const brandingWith = (data) => api.getBranding.mockResolvedValue({ success: true, data })

let openSpy
beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  openSpy = vi.spyOn(window, 'open').mockImplementation(() => null)
})
afterEach(() => { openSpy.mockRestore() })

describe('CommandPalette — SSL / TLS denetleyicisi', () => {
  it('public_check açıkken hızlı eylemlerde görünür; seçilince /check yeni sekmede (noopener) açılır ve palet kapanır', async () => {
    brandingWith({ public_check: true })
    render(<BrandingProvider><CommandPalette tabs={TABS} onTabChange={() => {}} /></BrandingProvider>)
    await waitFor(() => expect(api.getBranding).toHaveBeenCalled())
    openWithKey()
    const row = await waitFor(() => within(actionsGroup()).getByText(LABEL).closest('[cmdk-item]'))
    // Ekran okuyucuya "yeni sekmede açılır" denir
    expect(row.textContent).toMatch(/new tab|yeni sekmede/)
    fireEvent.click(row)
    expect(openSpy).toHaveBeenCalledTimes(1)
    expect(openSpy).toHaveBeenCalledWith('/check', '_blank', 'noopener,noreferrer')
    expect(screen.queryByRole('dialog')).toBeNull()
  })

  it('"tls" / "check" sorgusuyla da bulunur', async () => {
    brandingWith({ public_check: true })
    render(<BrandingProvider><CommandPalette tabs={TABS} onTabChange={() => {}} /></BrandingProvider>)
    await waitFor(() => expect(api.getBranding).toHaveBeenCalled())
    const box = openWithKey()
    for (const q of ['tls', 'check']) {
      fireEvent.change(box, { target: { value: q } })
      await waitFor(() => expect(within(actionsGroup()).getByText(LABEL)).toBeInTheDocument())
    }
  })

  it.each([
    ['özellik kapalı', { public_check: false }],
    ['eski sunucu (alan yok)', {}],
  ])('%s → hızlı eylem çizilmez', async (_name, data) => {
    brandingWith(data)
    render(<BrandingProvider><CommandPalette tabs={TABS} onTabChange={() => {}} /></BrandingProvider>)
    await waitFor(() => expect(api.getBranding).toHaveBeenCalled())
    openWithKey()
    expect(within(actionsGroup()).queryByText(LABEL)).toBeNull()
    expect(openSpy).not.toHaveBeenCalled()
  })

  it('Branding sağlayıcısı yokken (yalıtılmış kullanım) eylem çizilmez, palet çalışır', () => {
    render(<CommandPalette tabs={TABS} onTabChange={() => {}} />)
    openWithKey()
    expect(within(actionsGroup()).queryByText(LABEL)).toBeNull()
  })
})
