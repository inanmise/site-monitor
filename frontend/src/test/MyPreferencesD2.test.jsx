import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, act } from './test-utils.jsx'

/**
 * "Tercihlerim" (D2, 2026-12-03 — öneri 4 + 5): Etkinliklerim'deki tercih bölümü (`ma_sec=prefs` ile odak), telefonda
 * farklı açılış seçicisi, sekme başlığı / masaüstü bildirimi kartı (izin yalnız anahtar açılırken istenir; reddedildi /
 * desteklenmiyor açıkça söylenir; varsayılan KAPALI).
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
const server = { doc: {} }
vi.mock('../api/client', () => ({
  api: withApiFallback({ me: { getPreferences: vi.fn(), savePreferences: vi.fn() } }),
  formatDate: (s) => s ?? '',
}))

import { api } from '../api/client'
import { useUserPrefsController, UserPrefsContext } from '../hooks/useUserPrefs.js'
import MyPreferencesSection from '../components/myactivity/MyPreferencesSection.jsx'
import LandingTabCard from '../components/myactivity/LandingTabCard.jsx'
import NotifyDisplayCard from '../components/myactivity/NotifyDisplayCard.jsx'
import AppearanceCard from '../components/myactivity/AppearanceCard.jsx'
import { getNotifyPrefs } from '../utils/notifyPrefs.js'

function PrefsShell({ children }) {
  const ctl = useUserPrefsController('ali', { debounceMs: 20 })
  return <UserPrefsContext.Provider value={ctl}>{children}</UserPrefsContext.Provider>
}
const OPTIONS = [{ id: 'http', labelKey: 'nav.http' }, { id: 'monitoring', labelKey: 'nav.monitoring' }]

function installNotification(permission, requestResult) {
  const N = function Notification() {}
  N.permission = permission
  N.requestPermission = vi.fn(async () => { N.permission = requestResult ?? permission; return N.permission })
  Object.defineProperty(window, 'Notification', { configurable: true, writable: true, value: N })
  return N
}

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  server.doc = {}
  window.history.replaceState({}, '', '/?tab=myactivity')
  api.me.getPreferences.mockImplementation(() => Promise.resolve({ success: true, prefs: server.doc }))
  api.me.savePreferences.mockImplementation((patch) => {
    server.doc = { ...server.doc, ...patch }
    return Promise.resolve({ success: true, prefs: server.doc })
  })
})
afterEach(() => {
  delete window.Notification
  window.history.replaceState({}, '', '/')
})

describe('MyPreferencesSection', () => {
  it('ma_sec=prefs ile gelinince bölüm kaydırılır + odaklanır, param adresten düşer', async () => {
    window.history.replaceState({}, '', '/?tab=myactivity&ma_sec=prefs')
    const scroll = vi.fn()
    const orig = HTMLElement.prototype.scrollIntoView
    HTMLElement.prototype.scrollIntoView = scroll
    try {
      render(<MyPreferencesSection left={[<div key="a">sol</div>]} right={[<div key="b">sağ</div>]} />)
      const sec = document.querySelector('[data-slot="my-prefs"]')
      expect(sec).toHaveAccessibleName(/Tercihlerim|My preferences/)
      await waitFor(() => expect(document.activeElement).toBe(sec))
      expect(scroll).toHaveBeenCalled()
      expect(window.location.search).toBe('?tab=myactivity')
      expect(document.querySelectorAll('[data-slot="my-prefs-col"]')).toHaveLength(2)
    } finally { HTMLElement.prototype.scrollIntoView = orig }
  })

  it('sekme zaten açıkken gelen sm:tab-params {ma_sec: prefs} da odaklar; başka değer odaklamaz', async () => {
    render(<MyPreferencesSection left={[<div key="a">sol</div>]} right={[null, false]} />)
    const sec = document.querySelector('[data-slot="my-prefs"]')
    expect(document.activeElement).not.toBe(sec)
    // sağ sütun boşsa tek sütun
    expect(document.querySelectorAll('[data-slot="my-prefs-col"]')).toHaveLength(1)
    act(() => { window.dispatchEvent(new CustomEvent('sm:tab-params', { detail: { ma_sec: 'push' } })) })
    expect(document.activeElement).not.toBe(sec)
    act(() => { window.dispatchEvent(new CustomEvent('sm:tab-params', { detail: { ma_sec: 'prefs' } })) })
    expect(document.activeElement).toBe(sec)
  })
})

describe('LandingTabCard — telefonda farklı açılış', () => {
  it('telefon seçicisi landingTabPhone yazar; "Yukarıdakiyle aynı" kaldırır', async () => {
    render(<PrefsShell><LandingTabCard options={OPTIONS} /></PrefsShell>)
    const phone = await waitFor(() => {
      const el = document.querySelector('[data-slot="landing-tab-phone"] select')
      expect(el).not.toBeDisabled()
      return el
    })
    expect(phone).toHaveAccessibleName(/Telefonda|phone/i)
    fireEvent.change(phone, { target: { value: 'monitoring' } })
    await waitFor(() => expect(api.me.savePreferences).toHaveBeenCalled())
    expect(api.me.savePreferences.mock.calls.at(-1)[0]).toEqual({ landingTabPhone: 'monitoring' })
    fireEvent.change(phone, { target: { value: '' } })
    await waitFor(() => expect(api.me.savePreferences.mock.calls.at(-1)[0]).toEqual({ landingTabPhone: null }))
  })

  it('tercihler yüklenmeden seçiciler kapalı (sunucudaki değer bilinmeden yazılmaz)', () => {
    render(<LandingTabCard options={OPTIONS} />)
    expect(document.querySelector('[data-slot="landing-tab-phone"] select')).toBeDisabled()
  })
})

describe('NotifyDisplayCard', () => {
  it('ikisi de varsayılan KAPALI; başlık anahtarı yalnız sm.notify.title yazar (izin istenmez)', () => {
    const N = installNotification('default', 'granted')
    render(<NotifyDisplayCard />)
    const [title, desk] = screen.getAllByRole('switch')
    expect(title).not.toBeChecked()
    expect(desk).not.toBeChecked()
    fireEvent.click(title)
    expect(getNotifyPrefs().title).toBe(true)
    expect(N.requestPermission).not.toHaveBeenCalled()
  })

  it('masaüstü anahtarı açılınca izin İSTENİR (kullanıcı hareketi); verilirse tercih açılır ve seviye seçicisi gelir', async () => {
    const N = installNotification('default', 'granted')
    render(<NotifyDisplayCard />)
    fireEvent.click(screen.getAllByRole('switch')[1])
    await waitFor(() => expect(getNotifyPrefs().desktop.on).toBe(true))
    expect(N.requestPermission).toHaveBeenCalledTimes(1)
    const level = await waitFor(() => {
      const el = document.querySelector('[data-slot="prefs-notify-level"] select')
      expect(el).not.toBeNull()
      return el
    })
    expect(level.value).toBe('CRITICAL')
    fireEvent.change(level, { target: { value: 'HIGH' } })
    expect(getNotifyPrefs().desktop).toEqual({ on: true, minLevel: 'HIGH' })
    expect(document.querySelector('[data-slot="prefs-notify-permission"]')).toHaveAttribute('data-state', 'granted')
  })

  it('izin reddedilirse tercih AÇILMAZ ve neden söylenir', async () => {
    installNotification('default', 'denied')
    render(<NotifyDisplayCard />)
    fireEvent.click(screen.getAllByRole('switch')[1])
    await waitFor(() => expect(document.querySelector('[data-slot="prefs-notify-permission"]')).toHaveAttribute('data-state', 'denied'))
    expect(getNotifyPrefs().desktop.on).toBe(false)
  })

  it('tarayıcı desteklemiyorsa anahtar kapalı ve bu söylenir', () => {
    delete window.Notification
    render(<NotifyDisplayCard />)
    expect(screen.getAllByRole('switch')[1]).toBeDisabled()
    expect(document.querySelector('[data-slot="prefs-notify-permission"]')).toHaveAttribute('data-state', 'unsupported')
  })

  it('tercih başka cihazdan açık ama bu tarayıcı izin vermemişse: uyarı + "izin ver" düğmesi; kapatılabilir', async () => {
    localStorage.setItem('sm.notify.desktop', JSON.stringify({ on: true, minLevel: 'CRITICAL' }))
    const N = installNotification('default', 'granted')
    render(<NotifyDisplayCard />)
    expect(document.querySelector('[data-slot="prefs-notify-permission"]')).toHaveAttribute('data-state', 'default')
    fireEvent.click(document.querySelector('[data-slot="prefs-notify-grant"]'))
    await waitFor(() => expect(N.requestPermission).toHaveBeenCalled())
    await waitFor(() => expect(document.querySelector('[data-slot="prefs-notify-permission"]')).toHaveAttribute('data-state', 'granted'))
    fireEvent.click(screen.getAllByRole('switch')[1])
    expect(getNotifyPrefs().desktop.on).toBe(false)
  })
})

describe('AppearanceCard', () => {
  it('tema seçenekleri adlarıyla (kesilmeden) listelenir; dil denetimi var', () => {
    render(<AppearanceCard />)
    const opts = document.querySelectorAll('[data-slot="prefs-theme-option"]')
    expect(opts.length).toBeGreaterThan(0)
    for (const o of opts) expect(o.className).not.toMatch(/\btruncate\b/)
    expect(document.querySelector('[data-slot="prefs-language"]')).not.toBeNull()
  })
})
