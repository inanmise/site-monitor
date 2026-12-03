import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within, act } from './test-utils.jsx'

/**
 * Komut paleti "tek giriş noktası" (2026-12-03, D1): sunucunun yeni türleri (alarm numarası, bakım penceresi, kanal) ve
 * istemci grupları (Ayarlar, Yönetim, Görünümlerim, Kılavuz). Görünürlük ekranların kendi kurallarıdır; izin bilinmiyorsa
 * gösterilmez; seçim sayfayı yeniden bağlayarak (applyTabView) açar; kılavuz başlığı Yardım çekmecesini o bölümle açar.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ search: vi.fn(), getCertificatesPaginated: vi.fn(), users: { directory: vi.fn() } }),
  getRecentFailures: () => [],
}))
const perms = vi.hoisted(() => ({ loaded: true, allow: new Set() }))
vi.mock('../contexts/PermissionsProvider.jsx', async (orig) => {
  const m = await orig()
  return {
    ...m,
    usePermissions: () => ({
      perms: {}, scope: null, loaded: perms.loaded, failed: false, refresh: () => {},
      canView: (r) => perms.allow.has(r), canEdit: () => false, canExecute: () => false,
    }),
  }
})
vi.mock('../components/help/guideHeadings.js', () => ({
  cachedGuideHeadings: () => null,
  loadGuideHeadings: vi.fn(() => Promise.resolve([
    { number: '14.16', title: 'Bakım Pencereleri' }, { number: '10.12', title: 'Nabız İzleme' },
  ])),
}))
import { api } from '../api/client'
import { loadGuideHeadings } from '../components/help/guideHeadings.js'
import { UserPrefsContext } from '../hooks/useUserPrefs.js'
import CommandPalette from '../components/CommandPalette.jsx'
import { APPLY_VIEW_EVENT } from '../utils/navigate.js'

const ADMIN_TABS = [
  { id: 'dashboard', label: 'Genel Bakış' }, { id: 'alerthistory', label: 'Alarm Geçmişi' }, { id: 'admin', label: 'Yönetim Paneli' },
  { id: 'help', label: 'Yardım' },   // Ayarlar sekmesi gerçek Nav'da da listede YOK (kullanıcı menüsünde) — e2e bunu yakaladı
]
const ALARM_HIT = { kind: 'alarm', id: '4812', label: 'pay.example.com', sub: '#4812', team_id: 1, tab: 'alerthistory', params: { alert: '4812' },
  team_name: null, group_name: null, tags: null, tier: null,
  meta: { alert_type: 'HTTP_DOWN', level: 'CRITICAL', resolved: false, acknowledged: true, created_at: '2026-12-03T08:00:00' } }
const MAINT_HIT = { kind: 'maintenance', id: '7', label: 'Ödeme gece bakımı', sub: null, team_id: 2, tab: 'maintenance', params: { window: '7' },
  team_name: 'Takım B', group_name: null, tags: null, tier: null, meta: { all_monitors: false, active: false, recurrence: 'WEEKLY' } }
const CHANNEL_HIT = { kind: 'channel', id: '12', label: 'Mobil Şube', sub: null, team_id: 1, tab: 'channelreports',
  params: { te_view: 'channel', te_ch: '12' }, team_name: 'Takım A', group_name: null, tags: null, tier: null, meta: { active: true } }

const openPalette = () => { act(() => { window.dispatchEvent(new CustomEvent('sm:palette')) }); return screen.getByRole('combobox') }
const heading = (rx) => screen.queryByText(rx, { selector: '[cmdk-group-heading]' })
const group = (name) => document.querySelector(`[data-group="${name}"]`)

let applied
const onApply = (e) => applied.push(e.detail)
beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  perms.loaded = true
  perms.allow = new Set()
  applied = []
  window.addEventListener(APPLY_VIEW_EVENT, onApply)
  api.search.mockResolvedValue({ success: true, data: [] })
  api.getCertificatesPaginated.mockResolvedValue({ success: true, data: [] })
  api.users.directory.mockResolvedValue({ success: true, data: [] })
})
afterEach(() => { window.removeEventListener(APPLY_VIEW_EVENT, onApply) })

describe('sunucu türleri: alarm / bakım / kanal', () => {
  it('alarm satırı: alan adı, tür · seviye, "Sahiplenildi" rozeti, #numara; seçilince Alarm Geçmişi o alarmla (yeniden bağlanarak)', async () => {
    api.search.mockResolvedValue({ success: true, data: [ALARM_HIT] })
    render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin systemRole="ADMIN" />)
    fireEvent.change(openPalette(), { target: { value: '#4812' } })
    await waitFor(() => expect(heading(/^(Alarms|Alarmlar)$/)).toBeInTheDocument())
    const row = screen.getByText('pay.example.com').closest('[cmdk-item]')
    expect(row.textContent).toMatch(/#4812/)
    expect(row.querySelector('[data-alarm-state="acked"]')).toHaveTextContent(/Acknowledged|Sahiplenildi/)
    expect(row.textContent).toMatch(/CRITICAL/)
    expect(row.textContent).not.toMatch(/HTTP_DOWN/)          // ham kod değil, etiket
    fireEvent.click(row)
    expect(applied).toEqual([{ tab: 'alerthistory', params: { alert: '4812' } }])
  })

  it('eski sunucu (meta yok): durum rozeti çizilmez — "açık" sanılmaz', async () => {
    api.search.mockResolvedValue({ success: true, data: [{ ...ALARM_HIT, meta: undefined }] })
    render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin systemRole="ADMIN" />)
    fireEvent.change(openPalette(), { target: { value: '4812' } })
    const row = await screen.findByText('pay.example.com')
    expect(row.closest('[cmdk-item]').querySelector('[data-alarm-state]')).toBeNull()
  })

  it('bakım + kanal: takım rozeti, pasif rozeti, tekrar etiketi; kanal seçilince Kanal raporlarına', async () => {
    api.search.mockResolvedValue({ success: true, data: [MAINT_HIT, CHANNEL_HIT] })
    render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin systemRole="ADMIN" />)
    fireEvent.change(openPalette(), { target: { value: 'mob' } })
    await waitFor(() => expect(heading(/^(Channels|Kanallar)$/)).toBeInTheDocument())
    const maint = screen.getByText('Ödeme gece bakımı').closest('[cmdk-item]')
    expect(maint.textContent).toMatch(/Weekly|Haftalık/)
    expect(maint.textContent).toMatch(/Inactive|Pasif/)
    expect(maint.textContent).toMatch(/Takım B/)
    fireEvent.click(screen.getByText('Mobil Şube').closest('[cmdk-item]'))
    expect(applied).toEqual([{ tab: 'channelreports', params: { te_view: 'channel', te_ch: '12' } }])
  })
})

describe('istemci grupları', () => {
  it('Ayarlar: kapsamlı müdür GLOBAL_ONLY bölümleri (SMTP) görmez; global yönetici görür; seçim ?sec= ile yeniden bağlar', async () => {
    const { unmount } = render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin={false} systemRole="ADMIN" />)
    fireEvent.change(openPalette(), { target: { value: 'smtp' } })
    await waitFor(() => expect(api.search).toHaveBeenCalled())
    expect(group('settings')).toBeNull()
    unmount()
    render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin systemRole="ADMIN" />)
    fireEvent.change(openPalette(), { target: { value: 'smtp' } })
    const g = await waitFor(() => { const el = group('settings'); expect(el).not.toBeNull(); return el })
    fireEvent.click(within(g).getAllByRole('option')[0])
    expect(applied).toEqual([{ tab: 'settings', params: { sec: 'smtp' } }])
  })

  it('Ayarlar sekmesini görmeyen (USER) hiç Ayarlar satırı almaz; boş sorguda grup yok', async () => {
    render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin={false} systemRole="USER" />)
    const input = openPalette()
    expect(group('settings')).toBeNull()
    fireEvent.change(input, { target: { value: 'theme' } })
    await waitFor(() => expect(api.search).toHaveBeenCalled())
    expect(group('settings')).toBeNull()
  })

  it('Yönetim: adminOnly sekme (Eşikler) yalnız ADMIN; izinli sekme (Alarm iletimi) izin ve anlık görüntü varken', async () => {
    const { unmount } = render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin={false} systemRole="TEAM_ADMIN" />)
    fireEvent.change(openPalette(), { target: { value: 'threshold' } })
    await waitFor(() => expect(api.search).toHaveBeenCalled())
    expect(group('admin')).toBeNull()
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'forward' } })
    expect(group('admin')).toBeNull()                 // izin yok
    unmount()
    perms.allow = new Set(['alerts.forwards'])
    perms.loaded = false
    const r2 = render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin={false} systemRole="TEAM_ADMIN" />)
    fireEvent.change(openPalette(), { target: { value: 'forward' } })
    expect(group('admin')).toBeNull()                 // izin anlık görüntüsü yok → temkinli
    r2.unmount()
    perms.loaded = true
    render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin={false} systemRole="TEAM_ADMIN" />)
    fireEvent.change(openPalette(), { target: { value: 'forward' } })
    const g = group('admin')
    expect(g).not.toBeNull()
    fireEvent.click(within(g).getAllByRole('option')[0])
    expect(applied).toEqual([{ tab: 'admin', params: { g_tab: 'forwards' } }])
  })

  it('Görünümlerim: görünür sekmenin kayıtlı görünümleri (boş sorguda da); seçim görünümü uygular', () => {
    const viewsFor = (k) => (k === 'alerthistory' ? [{ name: 'Kritik açıklar', params: { view: 'open', level: 'CRITICAL' } }]
      : k === 'storms' ? [{ name: 'Görünmeyen sekmenin görünümü', params: {} }] : [])
    const prefs = { ready: true, favorites: [], viewsFor, isFavorite: () => false }
    render(<UserPrefsContext.Provider value={prefs}><CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin systemRole="ADMIN" /></UserPrefsContext.Provider>)
    openPalette()
    const g = group('views')
    expect(g).not.toBeNull()
    expect(g.textContent).toMatch(/Kritik açıklar/)
    expect(g.textContent).toMatch(/Alarm Geçmişi/)
    expect(g.textContent).not.toMatch(/Görünmeyen/)
    fireEvent.click(within(g).getAllByRole('option')[0])
    expect(applied).toEqual([{ tab: 'alerthistory', params: { view: 'open', level: 'CRITICAL' } }])
  })

  it('Kılavuz: 2+ karakterde başlıklar (tembel yükleme); seçilince Yardım çekmecesi o bölümle açılır', async () => {
    const helps = []
    const h = (e) => helps.push(e.detail)
    window.addEventListener('sm:help', h)
    render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin systemRole="ADMIN" />)
    const input = openPalette()
    fireEvent.change(input, { target: { value: 'n' } })
    expect(loadGuideHeadings).not.toHaveBeenCalled()
    fireEvent.change(input, { target: { value: 'nabız' } })
    const g = await waitFor(() => { const el = group('guide'); expect(el).not.toBeNull(); return el })
    expect(g.textContent).toMatch(/Nabız İzleme/)
    expect(g.textContent).toMatch(/§10\.12/)
    fireEvent.click(within(g).getAllByRole('option')[0])
    expect(helps).toEqual([{ section: '10.12' }])
    window.removeEventListener('sm:help', h)
  })

  it('kılavuz okunamazsa "sonuç yok" yerine okunamadı notu', async () => {
    vi.mocked(loadGuideHeadings).mockResolvedValueOnce(null)
    render(<CommandPalette tabs={ADMIN_TABS} onTabChange={() => {}} globalAdmin systemRole="ADMIN" />)
    fireEvent.change(openPalette(), { target: { value: 'bakım' } })
    expect(await screen.findByText(/guide headings couldn't be read|Kılavuz başlıkları şu an okunamadı/)).toBeInTheDocument()
  })
})
