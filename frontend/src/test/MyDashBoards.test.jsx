import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { useState } from 'react'
import { render, screen, waitFor, fireEvent, within, act } from './test-utils.jsx'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    getActivity: vi.fn(),
    monitoring: { storm: { status: vi.fn() } },
    teams: { directory: vi.fn() },
    mydash: { teamDashboards: vi.fn(), publishTeamDashboard: vi.fn(), unpublishTeamDashboard: vi.fn() },
  }),
}))

const perm = vi.hoisted(() => ({ value: {} }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({
    perms: perm.value,
    canView: (r) => !!perm.value[r]?.view,
    canEdit: (r) => !!perm.value[r]?.edit, canExecute: () => false, refresh: () => {}, loaded: true, failed: false,
  }),
  PermissionsProvider: ({ children }) => children,
}))

import { api } from '../api/client'
import { EN } from '../i18n/en.js'
import { UserPrefsContext } from '../hooks/useUserPrefs.js'
import { ACTIVE_KEY, TV_BOARDS_KEY, exportBoard, shareValue } from '../components/mydash/dashboardsModel.js'
import MyDashPage from '../components/mydash/MyDashPage.jsx'

/**
 * Birden çok pano (P-A, 2026-12-25): sekmeler, yeni / yeniden adlandır / kopyala / sil, etkin sekme URL'de, 64 KB sınırı,
 * eski sunucu ek panoları düşürünce bir kez söylenir, TV pano dönüşü seçimi, paylaşım bağlantısıyla içe aktarma (eklemeden
 * önce sorulur), takım panosu salt okunur sekmesi + kopyala, geri al / yinele (düğme + Ctrl+Z). Adlar gerçek uzunlukta.
 */
const LONG_TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Teknoloji / Kanal Yönetimi)'
const LONG_PERSON = 'Ayşegül Nur Karaosmanoğlu-Yıldırımtekin (Teknoloji Servis Yönetimi Bölüm Başkanı)'
const BASE_PERMS = { 'alerts.read': { view: true }, 'monitoring.read': { view: true } }

const setSpy = vi.fn()
const setterRef = { current: null }
const rejectRef = { current: null }
function Shell({ initial = null, children }) {
  const [dashboard, setDashboard] = useState(initial)
  const [reject, setReject] = useState({ n: 0, code: null, status: null })
  setterRef.current = setDashboard
  rejectRef.current = setReject
  const ctl = { ready: true, status: 'ready', prefs: {}, hydratedKeys: null, dashboard, setDashboard: setSpy,
    dashboardRejected: reject.n, dashboardRejectCode: reject.code, dashboardRejectStatus: reject.status }
  return <UserPrefsContext.Provider value={ctl}>{children}</UserPrefsContext.Provider>
}
/** Kaydın sunucuda kalıcı retle düşmesi (useUserPrefs denetleyicisinin sinyali). */
const rejectSave = (code, status = 400) => act(() => rejectRef.current((r) => ({ n: r.n + 1, code, status })))

const ids = () => [...document.querySelectorAll('[data-slot="mydash-widget"]')].map((el) => el.getAttribute('data-type'))
const lastDoc = () => setSpy.mock.calls.at(-1)[0]
const tabs = () => [...document.querySelectorAll('[data-slot="mydash-board-tab"]')]
const menuTrigger = () => document.querySelector('[data-slot="mydash-boards-menu"]')
async function menuAction(action) {
  pressMenuTrigger(menuTrigger())
  const menu = await screen.findByRole('menu')
  const item = menu.querySelector(`[data-action="${action}"]`)
  expect(item).not.toBeNull()
  fireEvent.click(item)
}

const TWO_BOARDS = {
  v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }],
  dashboards: [{ id: 'gece', name: 'Gece vardiyası ekranı', v: 1, widgets: [{ id: 'storms', type: 'storms', size: 'sm' }] }],
}

beforeEach(() => {
  vi.clearAllMocks()
  setSpy.mockImplementation((v) => { setterRef.current?.(v); return true })
  window.history.replaceState({}, '', '/?tab=mydash')
  try { window.localStorage.removeItem(ACTIVE_KEY); window.localStorage.removeItem(TV_BOARDS_KEY) } catch { /* yoksay */ }
  perm.value = BASE_PERMS
  api.getActivity.mockResolvedValue({ success: true, data: [] })
  api.monitoring.storm.status.mockResolvedValue({ success: true, data: { settings: { enabled: true }, totals: { storming: 0, near: 0 }, teams: [] } })
  api.teams.directory.mockResolvedValue({ success: true, data: [{ id: 5, name: LONG_TEAM, active: true }] })
  api.mydash.teamDashboards.mockResolvedValue({ success: true, data: { items: [], manageable: [], can_publish: false } })
})
afterEach(() => { window.history.replaceState({}, '', '/') })

describe('Panom — birden çok pano', () => {
  it('tek panoda sekme şeridi yok; "Yeni pano" adlı ek panoyu kaydeder, sekmeler belirir, yeni pano etkin + URL md_d', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toEqual(['activity']))
    expect(document.querySelector('[data-slot="mydash-board-tabs"]')).toBeNull()

    await menuAction('board-new')
    const dlg = await screen.findByRole('dialog', { name: EN['mydash.boards.newTitle'] })
    fireEvent.change(within(dlg).getByRole('textbox', { name: new RegExp('^' + EN['mydash.boards.nameLabel']) }), { target: { value: 'Gece vardiyası ekranı' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.boards.create'] }))

    const doc = lastDoc()
    expect(doc.widgets).toEqual([{ id: 'activity', type: 'activity', size: 'md' }])
    expect(doc.dashboards).toHaveLength(1)
    expect(doc.dashboards[0]).toMatchObject({ name: 'Gece vardiyası ekranı', widgets: [] })
    expect(doc.active).toBe(doc.dashboards[0].id)
    await waitFor(() => expect(tabs()).toHaveLength(2))
    expect(tabs().map((el) => el.textContent)).toEqual([EN['mydash.title'], 'Gece vardiyası ekranı'])
    await waitFor(() => expect(window.location.search).toContain('md_d=' + doc.dashboards[0].id))
    expect(document.querySelector('[data-slot="mydash-page"]')).toHaveAttribute('data-board', doc.dashboards[0].id)
  })

  it('sekme seçimi panoyu değiştirir, URL ve tarayıcıda hatırlanır; adresteki md_d ile açılır', async () => {
    const { unmount } = render(<Shell initial={TWO_BOARDS}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toEqual(['activity']))
    expect(tabs().map((el) => el.getAttribute('data-board'))).toEqual(['main', 'gece'])
    fireEvent.mouseDown(tabs()[1], { button: 0 })
    fireEvent.click(tabs()[1])
    await waitFor(() => expect(ids()).toEqual(['storms']))
    await waitFor(() => expect(window.location.search).toContain('md_d=gece'))
    expect(window.localStorage.getItem(ACTIVE_KEY)).toBe('gece')
    expect(setSpy).not.toHaveBeenCalled()
    unmount()

    window.history.replaceState({}, '', '/?tab=mydash&md_d=gece')
    render(<Shell initial={TWO_BOARDS}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toEqual(['storms']))
  })

  it('yeniden adlandır ve kopyala: ilk pano adlanır; kopya "<ad> copy" adıyla sona eklenir', async () => {
    render(<Shell initial={TWO_BOARDS}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toEqual(['activity']))
    await menuAction('board-rename')
    const dlg = await screen.findByRole('dialog', { name: EN['mydash.boards.renameTitle'] })
    const input = within(dlg).getByRole('textbox', { name: new RegExp('^' + EN['mydash.boards.nameLabel']) })
    fireEvent.change(input, { target: { value: '‮kötü' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.boards.rename'] }))
    expect(setSpy).not.toHaveBeenCalled()
    expect(within(dlg).getByText(EN['mydash.boards.err.invalid'].replace('{0}', '40'))).toBeInTheDocument()
    fireEvent.change(input, { target: { value: 'Operasyon ana ekranı' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.boards.rename'] }))
    expect(lastDoc().name).toBe('Operasyon ana ekranı')
    expect(lastDoc().dashboards.map((d) => d.id)).toEqual(['gece'])
    await waitFor(() => expect(tabs()[0]).toHaveTextContent('Operasyon ana ekranı'))

    await menuAction('board-duplicate')
    const doc = lastDoc()
    expect(doc.dashboards.map((d) => d.name)).toEqual(['Gece vardiyası ekranı', 'Operasyon ana ekranı copy'])
    expect(doc.dashboards[1].widgets).toEqual([{ id: 'activity', type: 'activity', size: 'md' }])
    await waitFor(() => expect(tabs()).toHaveLength(3))
  })

  it('sil: onaydan sonra ek pano belgeden düşer ve ilk panoya dönülür; vazgeç hiçbir şey yazmaz', async () => {
    window.history.replaceState({}, '', '/?tab=mydash&md_d=gece')
    render(<Shell initial={TWO_BOARDS}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toEqual(['storms']))
    await menuAction('board-delete')
    let dlg = await screen.findByRole('dialog', { name: EN['mydash.boards.deleteTitle'] })
    expect(dlg).toHaveTextContent('Gece vardiyası ekranı')
    fireEvent.click(within(dlg).getByRole('button', { name: EN['dlg.cancel'] }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(setSpy).not.toHaveBeenCalled()

    await menuAction('board-delete')
    dlg = await screen.findByRole('dialog', { name: EN['mydash.boards.deleteTitle'] })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.boards.delete'] }))
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    expect(lastDoc().dashboards).toEqual([])
    expect(lastDoc().known).toContain('gece')
    await waitFor(() => expect(ids()).toEqual(['activity']))
    await waitFor(() => expect(tabs()).toHaveLength(0))
  })

  it('64 KB sınırı: belgeyi aşacak değişiklik gönderilmez, açık bir uyarı gösterilir', async () => {
    const links = Array.from({ length: 12 }, (_, i) => ({ label: `Bağlantı ${i + 1}`, url: `https://example.com/${i}/${'a'.repeat(470)}` }))
    const heavy = (id) => ({ v: 1, widgets: [
      { id: 'quick-links', type: 'quick_links', size: 'md', links },
      { id: 'note', type: 'note', size: 'md', note: 'ş'.repeat(1000) },
    ] })
    const big = { ...heavy(), dashboards: Array.from({ length: 7 }, (_, i) => ({ id: `p${i + 1}`, name: `Pano ${i + 1}`, ...heavy() })) }
    render(<Shell initial={big}><MyDashPage /></Shell>)
    await waitFor(() => expect(tabs()).toHaveLength(8))
    await menuAction('board-rename')
    const dlg = await screen.findByRole('dialog', { name: EN['mydash.boards.renameTitle'] })
    fireEvent.change(within(dlg).getByRole('textbox', { name: new RegExp('^' + EN['mydash.boards.nameLabel']) }), { target: { value: 'Büyük pano' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.boards.rename'] }))
    expect(setSpy).not.toHaveBeenCalled()
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-size-refused"]')).toHaveTextContent(EN['mydash.boards.sizeRefused']))
  })

  it('8 pano doluyken "Yeni pano" ve "Kopyala" kapalı', async () => {
    const full = { v: 1, widgets: [], dashboards: Array.from({ length: 7 }, (_, i) => ({ id: `p${i + 1}`, name: `Pano ${i + 1}`, v: 1, widgets: [] })) }
    render(<Shell initial={full}><MyDashPage /></Shell>)
    await waitFor(() => expect(tabs()).toHaveLength(8))
    pressMenuTrigger(menuTrigger())
    const menu = await screen.findByRole('menu')
    expect(menu.querySelector('[data-action="board-new"]')).toHaveAttribute('data-disabled')
    expect(menu.querySelector('[data-action="board-duplicate"]')).toHaveAttribute('data-disabled')
  })

  it('eski sunucu ek panoları düşürürse BİR kez söylenir; yeniden gönderilmez', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toEqual(['activity']))
    await menuAction('board-new')
    const dlg = await screen.findByRole('dialog', { name: EN['mydash.boards.newTitle'] })
    fireEvent.change(within(dlg).getByRole('textbox', { name: new RegExp('^' + EN['mydash.boards.nameLabel']) }), { target: { value: 'İkinci' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.boards.create'] }))
    expect(setSpy).toHaveBeenCalledTimes(1)
    // sunucunun yanıtı: ek panolar düşmüş (eski sürüm)
    act(() => setterRef.current({ v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }] }))
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-boards-lost"]')).toHaveTextContent(EN['mydash.boards.lost']))
    expect(setSpy).toHaveBeenCalledTimes(1)
  })

  it('varsayılan ilk pano + yeni pano: gönderilen belgede ilk panonun widgets dizisi var (eski pod 400 vermesin)', async () => {
    render(<Shell initial={null}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids().length).toBeGreaterThan(0))
    const shownDefault = ids()
    await menuAction('board-new')
    const dlg = await screen.findByRole('dialog', { name: EN['mydash.boards.newTitle'] })
    fireEvent.change(within(dlg).getByRole('textbox', { name: new RegExp('^' + EN['mydash.boards.nameLabel']) }), { target: { value: 'Gece' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.boards.create'] }))
    const doc = lastDoc()
    expect(Array.isArray(doc.widgets)).toBe(true)
    expect(doc.widgets.map((w) => w.type)).toEqual(shownDefault)
    expect(doc.dashboards).toHaveLength(1)
  })

  it('kayıt kalıcı retle (400) düşerse görünür bant; 64 KB kodu boyut bandını açar; 401 bant açmaz', async () => {
    render(<Shell initial={null}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids().length).toBeGreaterThan(0))
    await menuAction('board-new')
    const dlg = await screen.findByRole('dialog', { name: EN['mydash.boards.newTitle'] })
    fireEvent.change(within(dlg).getByRole('textbox', { name: new RegExp('^' + EN['mydash.boards.nameLabel']) }), { target: { value: 'Gece' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.boards.create'] }))
    rejectSave('VALIDATION_FAILED')
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-save-rejected"]')).toHaveTextContent(EN['mydash.boards.saveRejected']))
    // Sonraki okuma sunucunun eski belgesini getirir: "eski sürüm düşürdü" bandı ÇIKMAZ (ret ayrı söylendi)
    act(() => setterRef.current(null))
    await new Promise((r) => setTimeout(r, 0))
    expect(document.querySelector('[data-slot="mydash-boards-lost"]')).toBeNull()
    fireEvent.click(within(document.querySelector('[data-slot="mydash-save-rejected"]')).getByRole('button', { name: EN['mydash.close'] }))
    expect(document.querySelector('[data-slot="mydash-save-rejected"]')).toBeNull()

    rejectSave('PREFERENCES_TOO_LARGE')
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-size-refused"]')).toHaveTextContent(EN['mydash.boards.sizeRefused']))
    expect(document.querySelector('[data-slot="mydash-save-rejected"]')).toBeNull()

    rejectSave('UNAUTHORIZED', 401)
    await new Promise((r) => setTimeout(r, 0))
    expect(document.querySelector('[data-slot="mydash-save-rejected"]')).toBeNull()
  })

  it('yayımla: tüm gövdenin kopyalandığı söylenir; not / hızlı bağlantı varsa ayrıca uyarılır', async () => {
    perm.value = { ...BASE_PERMS, 'mydash.team_publish': { view: true } }
    api.mydash.teamDashboards.mockResolvedValue({ success: true, data: { can_publish: true, items: [],
      manageable: [{ team_id: 5, team_name: LONG_TEAM, published: false, version: 0 }] } })
    const withNote = { v: 1, widgets: [
      { id: 'activity', type: 'activity', size: 'md' },
      { id: 'note', type: 'note', size: 'md', note: 'Nöbet telefonu 0555 000 00 00' },
    ] }
    const { unmount } = render(<Shell initial={withNote}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toContain('note'))
    await waitFor(() => expect(api.mydash.teamDashboards).toHaveBeenCalled())
    await menuAction('team-publish')
    let dlg = await screen.findByRole('dialog', { name: EN['mydash.team.publishTitle'] })
    expect(dlg.querySelector('[data-slot="mydash-publish-copies"]')).toHaveTextContent(EN['mydash.team.publishCopies'])
    expect(dlg.querySelector('[data-slot="mydash-publish-personal"]')).toHaveTextContent(EN['mydash.team.publishPersonal'])
    unmount()

    render(<Shell initial={{ v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toEqual(['activity']))
    await waitFor(() => expect(api.mydash.teamDashboards).toHaveBeenCalledTimes(2))
    await menuAction('team-publish')
    dlg = await screen.findByRole('dialog', { name: EN['mydash.team.publishTitle'] })
    expect(dlg.querySelector('[data-slot="mydash-publish-copies"]')).not.toBeNull()
    expect(dlg.querySelector('[data-slot="mydash-publish-personal"]')).toBeNull()
  })

  it('içe aktarma önizlemesi hızlı bağlantıların etiketini + hedef konağını ve "not içeriyor"u gösterir', async () => {
    const exported = exportBoard('Paylaşılan', { v: 1, widgets: [
      { id: 'quick-links', type: 'quick_links', size: 'md', links: [
        { label: 'Şirket içi wiki — uzun etiketli bağlantı', url: 'https://wiki.ornek-kurum.example.com/a?b=1' },
        { label: 'Alarm geçmişi', tab: 'alerthistory' },
      ] },
      { id: 'note', type: 'note', size: 'md', note: 'Gizli not' },
    ] })
    const sv = shareValue(exported)
    expect(sv.ok).toBe(true)
    window.history.replaceState({}, '', '/?tab=mydash&md_import=' + sv.value)
    render(<Shell initial={{ v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }] }}><MyDashPage /></Shell>)
    const dlg = await screen.findByRole('dialog', { name: EN['mydash.import.linkTitle'] })
    const rows = [...dlg.querySelectorAll('[data-slot="mydash-import-link"]')]
    expect(rows).toHaveLength(2)
    expect(rows[0]).toHaveTextContent('Şirket içi wiki — uzun etiketli bağlantı')
    expect(rows[0]).toHaveTextContent('wiki.ornek-kurum.example.com')
    expect(rows[0].textContent).not.toContain('b=1')
    expect(rows[1]).toHaveAttribute('data-kind', 'tab')
    expect(rows[1]).toHaveTextContent(EN['mydash.import.linkTab'].replace('{0}', EN['meta.tab.alerthistory.title']))
    expect(dlg.querySelector('[data-slot="mydash-import-note"]')).toHaveTextContent(EN['mydash.import.hasNote'])
  })

  it('paylaşım bağlantısı (md_import): eklemeden önce sorar; "yeni pano olarak ekle" ek panoyu kaydeder, adres temizlenir', async () => {
    const exported = exportBoard('Paylaşılan nöbet ekranı', { v: 1, widgets: [{ id: 'storms', type: 'storms', size: 'sm' }, { id: 'future', type: 'future_widget', size: 'sm' }] })
    const sv = shareValue(exported)
    expect(sv.ok).toBe(true)
    window.history.replaceState({}, '', '/?tab=mydash&md_import=' + sv.value)
    render(<Shell initial={{ v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }] }}><MyDashPage /></Shell>)
    const dlg = await screen.findByRole('dialog', { name: EN['mydash.import.linkTitle'] })
    expect(dlg.querySelector('[data-slot="mydash-import"]')).toHaveAttribute('data-source', 'link')
    expect(within(dlg).getByDisplayValue('Paylaşılan nöbet ekranı')).toBeInTheDocument()
    expect(dlg.querySelector('[data-slot="mydash-import-unknown"]')).toHaveTextContent(EN['mydash.import.unknown'].replace('{0}', '1'))
    expect(setSpy).not.toHaveBeenCalled()
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.import.add'] }))
    const doc = lastDoc()
    expect(doc.widgets).toEqual([{ id: 'activity', type: 'activity', size: 'md' }])
    expect(doc.dashboards[0].name).toBe('Paylaşılan nöbet ekranı')
    expect(doc.dashboards[0].widgets.map((w) => w.type)).toEqual(['storms', 'future_widget'])
    await waitFor(() => expect(window.location.search).not.toContain('md_import'))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  })

  it('bozuk paylaşım bağlantısı: neden söylenir, eklenmez', async () => {
    window.history.replaceState({}, '', '/?tab=mydash&md_import=%25%25%25')
    render(<Shell initial={null}><MyDashPage /></Shell>)
    const dlg = await screen.findByRole('dialog', { name: EN['mydash.import.linkTitle'] })
    expect(dlg.querySelector('[data-slot="mydash-import-invalid"]')).toHaveAttribute('data-code', 'link')
    expect(within(dlg).getByRole('button', { name: EN['mydash.import.add'] })).toBeDisabled()
  })

  it('TV: varsayılan yalnız bu pano; iki ve daha fazla panoda "panolar sırayla" seçilebilir ve tarayıcıda hatırlanır', async () => {
    render(<Shell initial={TWO_BOARDS}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toEqual(['activity']))
    fireEvent.click(screen.getByRole('button', { name: EN['mydash.tv.open'] }))
    const tv = await waitFor(() => {
      const el = document.querySelector('[data-slot="mydash-tv"]')
      expect(el).not.toBeNull()
      return el
    })
    expect(tv.querySelector('[data-slot="mydash-tv-board"]')).toHaveAttribute('data-board', 'main')
    expect([...tv.querySelectorAll('[data-slot="mydash-widget"]')].map((el) => el.getAttribute('data-type'))).toEqual(['activity'])
    const mode = tv.querySelector('[data-slot="mydash-tv-boards-mode"]')
    expect(mode).toHaveValue('current')
    fireEvent.change(mode, { target: { value: 'rotate' } })
    await waitFor(() => expect(tv.querySelector('[data-slot="mydash-tv-boards-pick"]')).not.toBeNull())
    expect(JSON.parse(window.localStorage.getItem(TV_BOARDS_KEY)).mode).toBe('rotate')
  })

  it('takım panosu: salt okunur "Takım: <takım>" sekmesi; düzenle kapalı, kopyala kendi panolarına ekler', async () => {
    perm.value = { ...BASE_PERMS, 'mydash.team_publish': { view: true } }
    api.mydash.teamDashboards.mockResolvedValue({ success: true, data: { can_publish: false, manageable: [], items: [{
      team_id: 5, team_name: LONG_TEAM, name: 'Ekip ekranı', version: 2, published_by_name: LONG_PERSON, published_at: '2026-12-20T09:00:00Z',
      can_manage: false, layout: { v: 1, widgets: [{ id: 'storms', type: 'storms', size: 'sm' }] },
    }] } })
    render(<Shell initial={{ v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(tabs()).toHaveLength(2))
    const teamTab = tabs()[1]
    expect(teamTab).toHaveAttribute('data-kind', 'team')
    expect(teamTab).toHaveTextContent(EN['mydash.team.tab'].replace('{0}', LONG_TEAM))
    fireEvent.mouseDown(teamTab, { button: 0 })
    fireEvent.click(teamTab)
    await waitFor(() => expect(ids()).toEqual(['storms']))
    const banner = document.querySelector('[data-slot="mydash-team-banner"]')
    expect(banner).toHaveTextContent(LONG_PERSON)
    expect(screen.getByRole('button', { name: EN['mydash.edit'] })).toBeDisabled()
    expect(document.querySelector('[data-slot="mydash-team-unpublish"]')).toBeNull()
    fireEvent.click(banner.querySelector('[data-slot="mydash-team-copy"]'))
    const doc = lastDoc()
    expect(doc.dashboards).toHaveLength(1)
    expect(doc.dashboards[0].name).toBe('Ekip ekranı copy')
    expect(doc.dashboards[0].widgets).toEqual([{ id: 'storms', type: 'storms', size: 'sm' }])
    expect(doc.dashboards.some((d) => String(d.id).startsWith('team-'))).toBe(false)
  })

  it('takım panoları eski sunucuda (404) sekme çizilmez, sayfa bozulmaz', async () => {
    perm.value = { ...BASE_PERMS, 'mydash.team_publish': { view: true } }
    api.mydash.teamDashboards.mockResolvedValue({ success: false, status: 404, code: 'NOT_FOUND' })
    render(<Shell initial={{ v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(api.mydash.teamDashboards).toHaveBeenCalled())
    await waitFor(() => expect(ids()).toEqual(['activity']))
    expect(tabs()).toHaveLength(0)
  })

  it('geri al / yinele: düğme son işlemi adlandırır, Ctrl+Z geri alır, yinele aynı değişikliği geri getirir', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }, { id: 'storms', type: 'storms', size: 'sm' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toEqual(['activity', 'storms']))
    expect(document.querySelector('[data-slot="mydash-undo"]')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: EN['mydash.edit'] }))
    fireEvent.click(screen.getAllByRole('button', { name: /^Remove / })[1])
    await waitFor(() => expect(ids()).toEqual(['activity']))
    const undoBtn = document.querySelector('[data-slot="mydash-undo"]')
    expect(undoBtn).not.toBeNull()
    expect(undoBtn.getAttribute('aria-label')).toMatch(/^Undo: /)
    expect(document.querySelector('[data-slot="mydash-undo-last"]')).toBeInTheDocument()

    fireEvent.keyDown(window, { key: 'z', ctrlKey: true })
    await waitFor(() => expect(ids()).toEqual(['activity', 'storms']))
    expect(lastDoc().widgets.map((w) => w.id)).toEqual(['activity', 'storms'])
    expect(document.querySelector('[data-slot="mydash-undo"]')).toBeNull()

    const redo = document.querySelector('[data-slot="mydash-redo"]')
    expect(redo).not.toBeNull()
    fireEvent.click(redo)
    await waitFor(() => expect(ids()).toEqual(['activity']))
    expect(lastDoc().widgets.map((w) => w.id)).toEqual(['activity'])
    fireEvent.click(document.querySelector('[data-slot="mydash-undo"]'))
    await waitFor(() => expect(ids()).toEqual(['activity', 'storms']))
  })

  it('geri al kısayolu metin alanında ve açık pencerede çalışmaz (tarayıcının kendi geri alması)', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'activity', type: 'activity', size: 'md' }, { id: 'storms', type: 'storms', size: 'sm' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(ids()).toEqual(['activity', 'storms']))
    fireEvent.click(screen.getByRole('button', { name: EN['mydash.edit'] }))
    fireEvent.click(screen.getAllByRole('button', { name: /^Remove / })[1])
    await waitFor(() => expect(ids()).toEqual(['activity']))
    const calls = setSpy.mock.calls.length
    const input = document.createElement('input')
    document.body.appendChild(input)
    fireEvent.keyDown(input, { key: 'z', ctrlKey: true })
    input.remove()
    await menuAction('board-rename')
    await screen.findByRole('dialog', { name: EN['mydash.boards.renameTitle'] })
    fireEvent.keyDown(window, { key: 'z', ctrlKey: true })
    expect(setSpy.mock.calls.length).toBe(calls)
    expect(ids()).toEqual(['activity'])
  })
})
