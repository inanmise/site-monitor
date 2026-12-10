import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

/**
 * Kayıtlı görünümler D2 (2026-12-03, öneri 7): "Varsayılan yap" (liste başına bir, `default: true`), "Bağlantıyı kopyala"
 * (yalnız sayfanın adresten okuduğu parametreler), eski kayıtların (certtable-presets / inventory-saved-views /
 * sm.audit.savedViews) ortak menüde okunup İLK yazımda yeni yapıya kopyalanması (eski anahtar silinmez), durum-tabanlı
 * listede varsayılanın yalnız TEMİZ adreste bir kez uygulanması, tercihler yokken salt okunur menü.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
const server = { doc: {} }
vi.mock('../api/client', () => ({
  api: withApiFallback({ me: { getPreferences: vi.fn(), savePreferences: vi.fn() } }),
}))

import { api } from '../api/client'
import { useUserPrefsController, UserPrefsContext } from '../hooks/useUserPrefs.js'
import SavedViewsMenu from '../components/ui/SavedViewsMenu.jsx'
import { VIEW_SPECS, isViewsMigrated, markViewsMigrated, VIEWS_MIGRATED_KEY } from '../hooks/userPrefsModel.js'

function PrefsShell({ children, canMigrate = null }) {
  const ctl = useUserPrefsController('ali', { debounceMs: 20, canMigrate })
  return <UserPrefsContext.Provider value={ctl}>{children}</UserPrefsContext.Provider>
}
const trigger = () => screen.findByRole('button', { name: /^(Views|Görünümler)/ })
const menuItem = (rx) => screen.getByRole('menuitem', { name: rx })
const lastPut = () => api.me.savePreferences.mock.calls.at(-1)?.[0]

async function openSub(rx) {
  fireEvent.keyDown(menuItem(rx), { key: 'ArrowRight' })
  await waitFor(() => expect(document.querySelectorAll('[data-slot="dropdown-menu-sub-content"]').length).toBeGreaterThan(0))
}

let clip
beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  localStorage.setItem('sm.storage.owner', 'ali')
  server.doc = {}
  clip = vi.fn(() => Promise.resolve())
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText: clip } })
  window.history.replaceState({}, '', '/?tab=http&team=3&q=api')
  api.me.getPreferences.mockImplementation(() => Promise.resolve({ success: true, prefs: server.doc }))
  api.me.savePreferences.mockImplementation((patch) => {
    server.doc = { ...server.doc, ...patch }
    return Promise.resolve({ success: true, prefs: server.doc })
  })
})
afterEach(() => { window.history.replaceState({}, '', '/') })

describe('SavedViewsMenu — D2 varsayılan görünüm + bağlantı', () => {
  it('"Varsayılan yap" alt menüsü: seçilen görünüm default:true olarak kaydedilir, menüde yıldızla işaretlenir; "Varsayılan yok" kaldırır', async () => {
    server.doc = { savedViews: { http: [{ name: 'Ekibim', params: { team: '3' } }, { name: 'Arızalar', params: { stat: 'down' } }] } }
    render(<PrefsShell><SavedViewsMenu listKey="http" tab="http" {...VIEW_SPECS.monitor} /></PrefsShell>)
    pressMenuTrigger(await trigger())
    await openSub(/^(Make default|Varsayılan yap)$/)
    fireEvent.click(screen.getByRole('menuitemradio', { name: /Arızalar/ }))
    await waitFor(() => expect(api.me.savePreferences).toHaveBeenCalledTimes(1))
    expect(lastPut().savedViews.http).toEqual([
      { name: 'Ekibim', params: { team: '3' } },
      { name: 'Arızalar', params: { stat: 'down' }, default: true },
    ])
    pressMenuTrigger(await trigger())
    const fav = menuItem(/Arızalar/)
    expect(fav).toHaveAttribute('data-default', 'true')
    expect(fav.querySelector('[data-slot="saved-view-default-mark"]')).not.toBeNull()
    // Varsayılanı kaldır
    await openSub(/^(Make default|Varsayılan yap)$/)
    fireEvent.click(screen.getByRole('menuitemradio', { name: /No default|Varsayılan yok/ }))
    await waitFor(() => expect(api.me.savePreferences).toHaveBeenCalledTimes(2))
    expect(lastPut().savedViews.http.some((v) => v.default)).toBe(false)
  })

  it('"Bağlantıyı kopyala": kayıtlı görünümün adresi panoya gider (sekme + görünüm parametreleri)', async () => {
    server.doc = { savedViews: { http: [{ name: 'Arızalar', params: { stat: 'down', team: '7' } }] } }
    render(<PrefsShell><SavedViewsMenu listKey="http" tab="http" {...VIEW_SPECS.monitor} /></PrefsShell>)
    pressMenuTrigger(await trigger())
    await openSub(/^(Copy link|Bağlantıyı kopyala)$/)
    const items = [...document.querySelectorAll('[data-slot="saved-view-link"]')]
    fireEvent.click(items.find((el) => /Arızalar/.test(el.textContent)))
    await waitFor(() => expect(clip).toHaveBeenCalledTimes(1))
    const url = new URL(clip.mock.calls[0][0])
    expect(url.searchParams.get('tab')).toBe('http')
    expect(url.searchParams.get('stat')).toBe('down')
    expect(url.searchParams.get('team')).toBe('7')
  })

  it('durum-tabanlı bağlantı yalnız linkKeys/öneki taşır (kişisel sütun seçimi paylaşılmaz) + sabit ek parametre', async () => {
    render(<PrefsShell>
      <SavedViewsMenu listKey="admin-users" tab="admin" keys={['g_q']} snapshot={() => ({ g_q: 'ali', cols: 'a,b' })}
        onApply={() => {}} linkExtra={{ g_tab: 'users' }} />
    </PrefsShell>)
    pressMenuTrigger(await trigger())
    await openSub(/^(Copy link|Bağlantıyı kopyala)$/)
    fireEvent.click(document.querySelector('[data-slot="saved-view-link"][data-link="current"]'))
    await waitFor(() => expect(clip).toHaveBeenCalledTimes(1))
    const url = new URL(clip.mock.calls[0][0])
    expect(Object.fromEntries(url.searchParams)).toEqual({ tab: 'admin', g_tab: 'users', g_q: 'ali' })
  })
})

describe('SavedViewsMenu — D2 durum-tabanlı varsayılan', () => {
  const DEF = { savedViews: { 'admin-users': [{ name: 'Kilitli', params: { status: 'locked' }, default: true }] } }

  it('adres listenin parametrelerinden TEMİZKEN varsayılan bir kez uygulanır', async () => {
    server.doc = DEF
    window.history.replaceState({}, '', '/?tab=admin&g_tab=users')
    const onApply = vi.fn()
    render(<PrefsShell><SavedViewsMenu listKey="admin-users" tab="admin" keys={['g_q', 'g_status']} snapshot={() => ({})}
      onApply={onApply} applyDefault /></PrefsShell>)
    await trigger()
    await waitFor(() => expect(onApply).toHaveBeenCalledWith({ status: 'locked' }))
    expect(onApply).toHaveBeenCalledTimes(1)
  })

  it('derin bağlantı (adreste listenin parametresi var) KAZANIR: varsayılan uygulanmaz', async () => {
    server.doc = DEF
    window.history.replaceState({}, '', '/?tab=admin&g_tab=users&g_q=veli')
    const onApply = vi.fn()
    render(<PrefsShell><SavedViewsMenu listKey="admin-users" tab="admin" keys={['g_q', 'g_status']} snapshot={() => ({})}
      onApply={onApply} applyDefault /></PrefsShell>)
    await trigger()
    await new Promise((r) => setTimeout(r, 30))
    expect(onApply).not.toHaveBeenCalled()
  })

  it('tercihler gelmeden kullanıcı sayfada işlem yaptıysa (süzgeç kurmuş olabilir) varsayılan uygulanmaz', async () => {
    server.doc = DEF
    window.history.replaceState({}, '', '/?tab=admin&g_tab=users')
    let release
    api.me.getPreferences.mockImplementation(() => new Promise((r) => { release = () => r({ success: true, prefs: server.doc }) }))
    const onApply = vi.fn()
    render(<PrefsShell><SavedViewsMenu listKey="admin-users" tab="admin" keys={['g_q', 'g_status']} snapshot={() => ({})}
      onApply={onApply} applyDefault /></PrefsShell>)
    await waitFor(() => expect(release).toBeTypeOf('function'))
    fireEvent.keyDown(document.body, { key: 'a' })
    release()
    await trigger()
    await new Promise((r) => setTimeout(r, 30))
    expect(onApply).not.toHaveBeenCalled()
  })

  it('applyDefault verilmezse (adres-tabanlı listeler App\'te uygulanır) bileşen hiçbir şey uygulamaz', async () => {
    server.doc = DEF
    window.history.replaceState({}, '', '/?tab=admin')
    const onApply = vi.fn()
    render(<PrefsShell><SavedViewsMenu listKey="admin-users" tab="admin" keys={['g_q']} snapshot={() => ({})} onApply={onApply} /></PrefsShell>)
    await trigger()
    await new Promise((r) => setTimeout(r, 30))
    expect(onApply).not.toHaveBeenCalled()
  })
})

describe('SavedViewsMenu — D2 eski kayıtlar', () => {
  const legacy = () => [{ name: 'Eski 90 gün', params: { c_win: '90' } }]

  it('tercihler yokken eski kayıtlar SALT OKUNUR görünür (kaydet yok, açıklama var) ve uygulanır', async () => {
    const onApply = vi.fn()
    render(<SavedViewsMenu listKey="all" tab="all" prefix="c_" snapshot={() => ({})} onApply={onApply} legacy={legacy} />)
    pressMenuTrigger(await trigger())
    expect(document.querySelector('[data-slot="saved-views-save"]')).toBeNull()
    expect(document.querySelector('[data-slot="saved-views-readonly"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="saved-views-default"]')).toBeNull()
    fireEvent.click(menuItem(/Eski 90 gün/))
    expect(onApply).toHaveBeenCalledWith({ c_win: '90' })
  })

  it('İLK yazımda eski kayıt yeni yapıya kopyalanır (birleşik liste gider), işaret yazılır ve aynalanır', async () => {
    render(<PrefsShell>
      <SavedViewsMenu listKey="all" tab="all" prefix="c_" snapshot={() => ({ c_st: 'error' })} onApply={() => {}} legacy={legacy} />
    </PrefsShell>)
    pressMenuTrigger(await trigger())
    expect(menuItem(/Eski 90 gün/)).toBeInTheDocument()
    fireEvent.click(menuItem(/Save this view|Bu görünümü kaydet/))
    const dlg = await screen.findByRole('dialog')
    fireEvent.change(dlg.querySelector('input'), { target: { value: 'Hatalılar' } })
    fireEvent.click(screen.getByRole('button', { name: /^(Save|Kaydet)$/ }))
    await waitFor(() => expect(api.me.savePreferences).toHaveBeenCalled())
    expect(lastPut().savedViews.all).toEqual([
      { name: 'Eski 90 gün', params: { c_win: '90' } },
      { name: 'Hatalılar', params: { c_st: 'error' } },
    ])
    expect(isViewsMigrated('all')).toBe(true)
    // İşaret tercih aynasıyla sunucuya da gider (başka cihazda eski görünüm geri gelmez)
    await waitFor(() => expect(api.me.savePreferences.mock.calls.some(([p]) => p?.local?.[VIEWS_MIGRATED_KEY]?.includes('all'))).toBe(true))
  })

  it('eski kayıtlar ÖNCEKİ kullanıcınınsa (kişisel kayıt sahibi başka biri) okunmaz ve hesaba taşınmaz', async () => {
    render(<PrefsShell canMigrate={() => false}>
      <SavedViewsMenu listKey="all" tab="all" prefix="c_" snapshot={() => ({ c_st: 'error' })} onApply={() => {}} legacy={legacy} />
    </PrefsShell>)
    pressMenuTrigger(await trigger())
    expect(screen.queryByRole('menuitem', { name: /Eski 90 gün/ })).toBeNull()
    fireEvent.click(menuItem(/Save this view|Bu görünümü kaydet/))
    const dlg = await screen.findByRole('dialog')
    fireEvent.change(dlg.querySelector('input'), { target: { value: 'Hatalılar' } })
    fireEvent.click(screen.getByRole('button', { name: /^(Save|Kaydet)$/ }))
    await waitFor(() => expect(api.me.savePreferences.mock.calls.some(([p]) => p?.savedViews)).toBe(true))
    const put = api.me.savePreferences.mock.calls.map(([p]) => p).filter((p) => p?.savedViews).at(-1)
    expect(put.savedViews.all).toEqual([{ name: 'Hatalılar', params: { c_st: 'error' } }])
    expect(isViewsMigrated('all')).toBe(false)
  })

  it('taşındıktan sonra eski kayıt menüde tekrar görünmez (silinen eski görünüm geri gelmez)', async () => {
    markViewsMigrated('all')
    server.doc = { savedViews: { all: [{ name: 'Hatalılar', params: { c_st: 'error' } }] } }
    render(<PrefsShell>
      <SavedViewsMenu listKey="all" tab="all" prefix="c_" snapshot={() => ({})} onApply={() => {}} legacy={legacy} />
    </PrefsShell>)
    pressMenuTrigger(await trigger())
    expect(menuItem(/Hatalılar/)).toBeInTheDocument()
    expect(screen.queryByRole('menuitem', { name: /Eski 90 gün/ })).toBeNull()
  })

  it('hazır görünümler ayrı grupta; etkin olana basmak temizler', async () => {
    const onApply = vi.fn()
    const quick = [{ key: 'sec', label: 'Güvenlik', params: { a_outcome: 'BLOCKED' } }]
    render(<SavedViewsMenu listKey="system" tab="system" prefix="a_" snapshot={() => ({ a_outcome: 'BLOCKED' })}
      onApply={onApply} quickViews={quick} />)
    pressMenuTrigger(await trigger())
    const q = document.querySelector('[data-slot="saved-view-quick"]')
    expect(q).toHaveAttribute('data-active', 'true')
    fireEvent.click(q)
    expect(onApply).toHaveBeenCalledWith({})
  })
})

// 2026-12-10: tercihler sunucudan YÜKLENİRKEN eski liste gösterilmez (tercihler gelince liste değişiyor, kullanıcı kısa
// süre eski görünümleri görüyordu); "yükleniyor" satırı çizilir. Tercihler OKUNAMAZSA eski kayıtlar "okunamadı" notuyla
// salt okunur görünür; bilinmeyen durum hiçbir zaman "görünüm yok" demez.
describe('SavedViewsMenu — tercih yükleme durumu', () => {
  const legacy = () => [{ name: 'Eski 90 gün', params: { c_win: '90' } }]
  const pending = () => {
    let resolve
    api.me.getPreferences.mockImplementation(() => new Promise((r) => { resolve = r }))
    return (v) => resolve(v)
  }

  it('yüklenirken eski liste gösterilmez, "yükleniyor" satırı çizilir; tercihler gelince sunucunun listesi görünür', async () => {
    markViewsMigrated('all')
    const done = pending()
    render(<PrefsShell>
      <SavedViewsMenu listKey="all" tab="all" prefix="c_" snapshot={() => ({})} onApply={() => {}} legacy={legacy} />
    </PrefsShell>)
    const btn = await trigger()
    // Sayaç rozeti yok (eski kayıt sayılmaz)
    expect(btn).toHaveAccessibleName(/^(Views|Görünümler)$/)
    pressMenuTrigger(btn)
    const row = document.querySelector('[data-slot="saved-views-loading"]')
    expect(row).not.toBeNull()
    expect(row).toHaveAttribute('aria-disabled', 'true')
    expect(row.textContent).toMatch(/Loading views|Görünümler yükleniyor/)
    expect(screen.queryByRole('menuitem', { name: /Eski 90 gün/ })).toBeNull()
    expect(screen.queryByRole('menuitem', { name: /No saved views yet|Henüz kayıtlı görünüm yok/ })).toBeNull()
    expect(document.querySelector('[data-slot="saved-views-readonly"]')).toBeNull()
    expect(document.querySelector('[data-slot="saved-views-save"]')).toBeNull()
    // Sahte sunucu belgesi de aynı (taşıma işaretinin aynası PUT edilirse yanıt bu belgeyi döndürür)
    server.doc = { savedViews: { all: [{ name: 'Hatalılar', params: { c_st: 'error' } }] } }
    done({ success: true, prefs: server.doc })
    await waitFor(() => expect(document.querySelector('[data-slot="saved-views-loading"]')).toBeNull())
    expect(menuItem(/Hatalılar/)).toBeInTheDocument()
    expect(screen.queryByRole('menuitem', { name: /Eski 90 gün/ })).toBeNull()
    expect(document.querySelector('[data-slot="saved-views-save"]')).not.toBeNull()
  })

  it('tercihler okunamazsa eski kayıtlar "okunamadı" notuyla salt okunur görünür ve uygulanır', async () => {
    api.me.getPreferences.mockResolvedValue({ success: false })
    const onApply = vi.fn()
    render(<PrefsShell>
      <SavedViewsMenu listKey="all" tab="all" prefix="c_" snapshot={() => ({})} onApply={onApply} legacy={legacy} />
    </PrefsShell>)
    pressMenuTrigger(await trigger())
    await waitFor(() => expect(document.querySelector('[data-slot="saved-views-loading"]')).toBeNull())
    const note = document.querySelector('[data-slot="saved-views-readonly"]')
    expect(note).toHaveAttribute('data-unreadable', 'true')
    expect(note.textContent).toMatch(/could not be read|okunamadı/)
    expect(document.querySelector('[data-slot="saved-views-save"]')).toBeNull()
    fireEvent.click(menuItem(/Eski 90 gün/))
    expect(onApply).toHaveBeenCalledWith({ c_win: '90' })
  })

  it('tercihler okunamaz ve eski kayıt yoksa "görünüm yok" değil "okunamadı" denir', async () => {
    api.me.getPreferences.mockResolvedValue({ success: false })
    const quick = [{ key: 'sec', label: 'Güvenlik', params: { a_outcome: 'BLOCKED' } }]
    render(<PrefsShell>
      <SavedViewsMenu listKey="system" tab="system" prefix="a_" snapshot={() => ({})} onApply={() => {}} quickViews={quick} />
    </PrefsShell>)
    pressMenuTrigger(await trigger())
    await waitFor(() => expect(document.querySelector('[data-slot="saved-views-unreadable"]')).not.toBeNull())
    expect(screen.queryByRole('menuitem', { name: /No saved views yet|Henüz kayıtlı görünüm yok/ })).toBeNull()
    expect(document.querySelector('[data-slot="saved-view-quick"]')).not.toBeNull()
  })

  it('tercihler okunamazken ÖNCEKİ kullanıcının eski kayıtları gösterilmez', async () => {
    api.me.getPreferences.mockResolvedValue({ success: false })
    render(<PrefsShell canMigrate={() => false}>
      <SavedViewsMenu listKey="all" tab="all" prefix="c_" snapshot={() => ({})} onApply={() => {}} legacy={legacy} />
    </PrefsShell>)
    pressMenuTrigger(await trigger())
    await waitFor(() => expect(document.querySelector('[data-slot="saved-views-unreadable"]')).not.toBeNull())
    expect(screen.queryByRole('menuitem', { name: /Eski 90 gün/ })).toBeNull()
  })
})
