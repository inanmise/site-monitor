import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { useState } from 'react'
import { render, screen, waitFor, fireEvent, within, act } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    me: { openAlerts: vi.fn(), alertTrend: vi.fn() },
    monitoring: { getOverview: vi.fn(), getAvailabilityWeek: vi.fn() },
    statusPage: { get: vi.fn() },
    teams: { directory: vi.fn() },
    getMe: vi.fn(),
  }),
}))

const perm = vi.hoisted(() => ({ value: {}, scope: { monitoring_all: true } }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({
    perms: perm.value, scope: perm.scope,
    canView: (r) => !!perm.value[r]?.view,
    canEdit: () => false, canExecute: () => false, refresh: () => {}, loaded: true, failed: false,
  }),
  PermissionsProvider: ({ children }) => children,
}))

// Kutuların yoklama aralığını kaydet (gerçek kanca çalışmaya devam eder)
const pollRec = vi.hoisted(() => [])
vi.mock('../hooks/useVisibleInterval.js', async () => {
  const actual = await vi.importActual('../hooks/useVisibleInterval.js')
  return { ...actual, useVisibleInterval: (fn, ms, ...rest) => { pollRec.push(ms); return actual.useVisibleInterval(fn, ms, ...rest) } }
})

import { api } from '../api/client'
import { EN } from '../i18n/en.js'
import { UserPrefsContext } from '../hooks/useUserPrefs.js'
import MyDashPage from '../components/mydash/MyDashPage.jsx'

/**
 * Panom kişiselleştirmesi (P-C, 2026-12-24): kutuya özel ad + renk eşiği (ayar penceresi, alan hatası alanın altında),
 * pano dönemi (yalnız ucu aralık alan kutu izler), yenileme sıklığı (kutu yoklaması), ayrı telefon düzeni (gizle / göster /
 * sırala / masaüstünü kopyala; masaüstünde kaldırılan telefondan da düşer), eski sürüm alanları düşürünce BİR kez uyarı.
 */
const LONG_TITLE = 'Ödeme Kanalı Kritik Alarmları (Mobil + İnternet Şubesi)'
const PERMS = { 'alerts.read': { view: true }, 'monitoring.read': { view: true } }

const setSpy = vi.fn()
const setterRef = { current: null }
const rejectRef = { current: null }
function Shell({ initial = null, children }) {
  const [dashboard, setDashboard] = useState(initial)
  const [rejected, setRejected] = useState(0)
  setterRef.current = setDashboard
  rejectRef.current = setRejected
  const ctl = { ready: true, status: 'ready', prefs: {}, dashboard, setDashboard: setSpy, dashboardRejected: rejected }
  return <UserPrefsContext.Provider value={ctl}>{children}</UserPrefsContext.Provider>
}
const widgets = () => [...document.querySelectorAll('[data-slot="mydash-widget"]')]
const widget = (type) => document.querySelector(`[data-slot="mydash-widget"][data-type="${type}"]`)
const lastDoc = () => setSpy.mock.calls.at(-1)[0]
const alerts = (critical) => ({ success: true, data: { total: critical, tabs: {
  http: { count: critical, unacked: 0, levels: { critical, high: 0, warning: 0, other: 0 }, items: [] } } } })
const trend = (range) => ({ success: true, data: { visible: true, range, bucket: range === '7d' ? 'day' : 'hour',
  from: '2026-12-23T09:00:00', to: '2026-12-24T09:00:00',
  buckets: [{ t: '2026-12-24T08:00:00', day: '2026-12-24', opened: 1, closed: 0 }],
  totals: { opened: 1, closed: 0, critical: 0, closed_silent: 0 } } })
const origWidth = window.innerWidth

beforeEach(() => {
  vi.clearAllMocks()
  pollRec.length = 0
  localStorage.clear()
  setSpy.mockImplementation((v) => { setterRef.current?.(v); return true })
  window.history.replaceState({}, '', '/?tab=mydash')
  perm.value = PERMS
  perm.scope = { monitoring_all: true }
  api.me.openAlerts.mockResolvedValue(alerts(2))
  api.me.alertTrend.mockImplementation((range) => Promise.resolve(trend(range)))
  api.getMe.mockResolvedValue({ success: true, username: 'u' })
  api.teams.directory.mockResolvedValue({ success: true, data: [] })
  api.monitoring.getOverview.mockResolvedValue({ success: true, data: { totals: { active: 3, down: 0, stale: 0, unknown: 0, success_rate_window: 100 },
    types: [{ type: 'http', active: 3, down: 0, stale: 0 }], monitors: [] } })
})
afterEach(() => {
  window.innerWidth = origWidth
  window.history.replaceState({}, '', '/')
})

describe('Panom — kutu ayarları (ad + eşik)', () => {
  it('özel ad ve eşik kaydedilir; başlık özel adı, erişilebilir ad ikisini söyler; eşik rengi değiştirir ve not gösterilir', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm' }] }}><MyDashPage /></Shell>)
    // Varsayılan eşik (kırmızı ≥ 1): 2 kritik alarm → kırmızı, not yok
    await waitFor(() => expect(widget('stat_alarms_critical')).toHaveAttribute('data-tone', 'danger'))
    expect(widget('stat_alarms_critical').querySelector('[data-slot="mydash-stat-thresholds"]')).toBeNull()

    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(widget('stat_alarms_critical').querySelector('[data-slot="mydash-widget-settings"]'))
    const dlg = await screen.findByRole('dialog')
    const title = dlg.querySelector('[data-slot="mydash-wset-title"]')

    // Ad sınırı aşılınca hata HEMEN, alanın altında
    fireEvent.change(title, { target: { value: 'x'.repeat(61) } })
    expect(dlg.textContent).toContain(EN['mydash.wset.err.tooLong'].replace('{0}', '60'))
    expect(title).toHaveAttribute('aria-invalid', 'true')

    // Eşik sırası yanlış (turuncu > kırmızı) → kayıt denemesinde alan hatası, kayıt yok
    fireEvent.change(title, { target: { value: `  ${LONG_TITLE}  ` } })
    fireEvent.change(dlg.querySelector('[data-slot="mydash-wset-th-warn"]'), { target: { value: '5' } })
    fireEvent.change(dlg.querySelector('[data-slot="mydash-wset-th-crit"]'), { target: { value: '1' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(dlg.textContent).toContain(EN['mydash.wset.err.order']))
    expect(setSpy).not.toHaveBeenCalled()

    fireEvent.change(dlg.querySelector('[data-slot="mydash-wset-th-warn"]'), { target: { value: '1' } })
    fireEvent.change(dlg.querySelector('[data-slot="mydash-wset-th-crit"]'), { target: { value: '5' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    expect(lastDoc().widgets[0]).toEqual({ id: 'c', type: 'stat_alarms_critical', size: 'sm', title: LONG_TITLE, thresholds: { warn: 1, crit: 5 } })
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())

    const card = widget('stat_alarms_critical')
    const head = card.querySelector('[data-slot="mydash-widget-title"]')
    expect(head).toHaveAttribute('data-custom', 'true')
    expect(head.textContent).toContain(LONG_TITLE)
    expect(head.textContent).toContain(EN['mydash.w.stat_alarms_critical'])
    expect(card.querySelector('[data-slot="mydash-widget-kind"]')).toHaveTextContent(EN['mydash.w.stat_alarms_critical'])
    expect(card.querySelector('[data-slot="mydash-widget-settings"]'))
      .toHaveAttribute('aria-label', EN['mydash.wset.editTitle'].replace('{0}', `${LONG_TITLE} (${EN['mydash.w.stat_alarms_critical']})`))
    // Kendi eşiği (turuncu ≥ 1, kırmızı ≥ 5): 2 kritik alarm → turuncu + not
    await waitFor(() => expect(card).toHaveAttribute('data-tone', 'warning'))
    expect(card.querySelector('[data-slot="mydash-stat-thresholds"]')).toHaveTextContent('amber ≥ 1 · red ≥ 5')
  })

  it('bilinmeyen değer özel eşikle de gri; eşik varsayılana dönünce belgeden kalkar', async () => {
    api.me.openAlerts.mockResolvedValue({ success: true, data: { visible: false, total: 0, tabs: {} } })
    render(<Shell initial={{ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm', thresholds: { crit: 3 } }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('stat_alarms_critical')).toHaveAttribute('data-tone', 'muted'))
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(widget('stat_alarms_critical').querySelector('[data-slot="mydash-widget-settings"]'))
    const dlg = await screen.findByRole('dialog')
    expect(dlg.querySelector('[data-slot="mydash-wset-th-crit"]')).toHaveValue('3')
    fireEvent.click(dlg.querySelector('[data-slot="mydash-wset-th-reset"]'))
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    expect(lastDoc().widgets[0]).toEqual({ id: 'c', type: 'stat_alarms_critical', size: 'sm' })
  })

  it('hiçbir şey değişmediyse kayıt isteği gitmez', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm', title: 'Kritik' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets()).toHaveLength(1))
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(widget('stat_alarms_critical').querySelector('[data-slot="mydash-widget-settings"]'))
    const dlg = await screen.findByRole('dialog')
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(setSpy).not.toHaveBeenCalled()
  })
})

describe('Panom — pano dönemi ve yenileme sıklığı', () => {
  it('dönem seçilince yalnız Alarm eğilimi izler (7 gün ister, kendi seçicisi yerine not); sayfa izleyenleri söyler', async () => {
    render(<Shell initial={{ v: 1, widgets: [
      { id: 't', type: 'alert_trend', size: 'md' }, { id: 'c', type: 'stat_alarms_critical', size: 'sm' },
    ] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(api.me.alertTrend).toHaveBeenCalledWith('24h'))
    await waitFor(() => expect(widget('alert_trend').querySelector('[data-slot="mydash-trend-range"]')).toBeTruthy())
    expect(document.querySelector('[data-slot="mydash-range-note"]')).toHaveTextContent(EN['mydash.w.alert_trend'])

    fireEvent.click(document.querySelector('[data-slot="mydash-range"] [data-value="7d"]'))
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    expect(lastDoc().range).toBe('7d')
    await waitFor(() => expect(api.me.alertTrend).toHaveBeenCalledWith('7d'))
    await waitFor(() => expect(widget('alert_trend').querySelector('[data-slot="mydash-trend-follows"]')).toHaveTextContent(EN['mydash.trend.follows']))
    expect(widget('alert_trend').querySelector('[data-slot="mydash-trend-range"]')).toBeNull()

    // Kutunun kendi dönemine dönüş: alan belgeden kalkar
    fireEvent.click(document.querySelector('[data-slot="mydash-range"] [data-value="auto"]'))
    await waitFor(() => expect(lastDoc().range).toBeUndefined())
  })

  it('izleyen kutu yoksa sayfa bunu söyler', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-range-note"]')).toHaveTextContent(EN['mydash.dash.rangeNone']))
  })

  it('yenileme sıklığı kutu yoklamasını değiştirir (varsayılan 60 sn, 5 dk seçilince 300 sn)', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('stat_alarms_critical')).toHaveAttribute('data-tone', 'danger'))
    expect(pollRec).toContain(60_000)
    expect(pollRec).not.toContain(300_000)
    const select = document.querySelector('[data-slot="mydash-refresh-interval"]')
    expect(select).toHaveValue('60')
    fireEvent.change(select, { target: { value: '300' } })
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    expect(lastDoc().refreshSec).toBe(300)
    await waitFor(() => expect(pollRec).toContain(300_000))
    expect(select).toHaveValue('300')
    // Varsayılana dönüş: alan belgeden kalkar
    fireEvent.change(select, { target: { value: '60' } })
    await waitFor(() => expect(lastDoc().refreshSec).toBeUndefined())
  })
})

describe('Panom — telefon düzeni', () => {
  const THREE = { v: 1, widgets: [
    { id: 'a', type: 'alerts_open', size: 'md' },
    { id: 'm', type: 'monitor_health', size: 'md' },
    { id: 'c', type: 'stat_alarms_critical', size: 'sm' },
  ] }

  it('telefonda düzenleme telefon düzenini düzenler: gizle → ayrı liste, gizlenenler bölümünden göster, sırala; masaüstü değişmez', async () => {
    window.innerWidth = 390
    render(<Shell initial={THREE}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets()).toHaveLength(3))
    expect(document.querySelector('[data-slot="mydash-page"]')).toHaveAttribute('data-layout', 'phone')
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    const band = document.querySelector('[data-slot="mydash-layout-mode"]')
    expect(band).toHaveAttribute('data-mode', 'phone')
    expect(band).toHaveAttribute('data-separate', 'false')
    // Telefonda boyut seçici yok; "kaldır" telefonda gizler
    expect(widget('monitor_health').querySelector('[role="group"][aria-label]')).toBeNull()
    const hide = widget('monitor_health').querySelector('[data-slot="mydash-remove"]')
    expect(hide).toHaveAttribute('data-phone', 'true')
    fireEvent.click(hide)
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    expect(lastDoc().widgets.map((w) => w.id)).toEqual(['a', 'm', 'c'])
    expect(lastDoc().phoneWidgets).toEqual(['a', 'c'])
    await waitFor(() => expect(widgets().map((w) => w.getAttribute('data-type'))).toEqual(['alerts_open', 'stat_alarms_critical']))
    expect(document.querySelector('[data-slot="mydash-layout-mode"]')).toHaveAttribute('data-separate', 'true')

    const hidden = document.querySelector('[data-slot="mydash-phone-hidden"]')
    expect(hidden.querySelectorAll('[data-slot="mydash-phone-hidden-item"]')).toHaveLength(1)
    fireEvent.click(hidden.querySelector('[data-slot="mydash-phone-show"]'))
    await waitFor(() => expect(lastDoc().phoneWidgets).toEqual(['a', 'c', 'm']))
    expect(document.querySelector('[data-slot="mydash-phone-hidden"]')).toBeNull()

    // Telefonda sırala: yalnız telefon sırası değişir
    const prev = widget('monitor_health').querySelector(`[aria-label="${EN['mydash.movePrev'].replace('{0}', EN['mydash.w.monitor_health'])}"]`)
    fireEvent.click(prev)
    await waitFor(() => expect(lastDoc().phoneWidgets).toEqual(['a', 'm', 'c']))
    expect(lastDoc().widgets.map((w) => w.id)).toEqual(['a', 'm', 'c'])
  })

  it('masaüstünü kopyala: onaydan sonra ayrı telefon listesi kalkar', async () => {
    window.innerWidth = 390
    render(<Shell initial={{ ...THREE, phoneWidgets: ['c'] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets()).toHaveLength(1))
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(document.querySelector('[data-slot="mydash-layout-mode"] [data-slot="mydash-copy-desktop"]'))
    const dlg = await screen.findByRole('dialog', { name: EN['mydash.layout.copyTitle'] })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.layout.copyDesktop'] }))
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    expect(lastDoc()).not.toHaveProperty('phoneWidgets')
    await waitFor(() => expect(widgets()).toHaveLength(3))
  })

  it('bütün kutular telefonda gizliyse boş pano değil, telefon notu + masaüstünü kopyala', async () => {
    window.innerWidth = 390
    render(<Shell initial={{ ...THREE, phoneWidgets: [] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-phone-empty"]')).toBeTruthy())
    expect(document.querySelector('[data-slot="mydash-phone-empty"]')).toHaveTextContent(EN['mydash.layout.phoneEmptyTitle'])
    expect(widgets()).toHaveLength(0)
  })

  it('masaüstünde kaldırılan kutu telefon listesinden de düşer; masaüstü sırası telefonu etkilemez', async () => {
    render(<Shell initial={{ ...THREE, phoneWidgets: ['c', 'm'] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets()).toHaveLength(3))
    expect(document.querySelector('[data-slot="mydash-page"]')).toHaveAttribute('data-layout', 'desktop')
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    expect(document.querySelector('[data-slot="mydash-layout-mode"]')).toHaveAttribute('data-mode', 'desktop')
    expect(document.querySelector('[data-slot="mydash-layout-mode"]')).toHaveAttribute('data-separate', 'true')
    fireEvent.click(widget('monitor_health').querySelector('[data-slot="mydash-remove"]'))
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    expect(lastDoc().widgets.map((w) => w.id)).toEqual(['a', 'c'])
    expect(lastDoc().phoneWidgets).toEqual(['c'])
  })
})

describe('Panom — eski sürüm alanları düşürürse', () => {
  it('kaydın yanıtı özel adı taşımıyorsa BİR kez uyarı; iyimser güncelleme yanlış alarm vermez', async () => {
    let respond = null
    setSpy.mockImplementation((v) => {
      setterRef.current?.(v)                                     // iyimser: aynı nesne
      respond = () => setterRef.current?.({ ...v, widgets: v.widgets.map(({ title, ...rest }) => rest) })
      return true
    })
    render(<Shell initial={{ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets()).toHaveLength(1))
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(widget('stat_alarms_critical').querySelector('[data-slot="mydash-widget-settings"]'))
    const dlg = await screen.findByRole('dialog')
    fireEvent.change(dlg.querySelector('[data-slot="mydash-wset-title"]'), { target: { value: LONG_TITLE } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(setSpy).toHaveBeenCalledTimes(1))
    await waitFor(() => expect(widget('stat_alarms_critical').querySelector('[data-slot="mydash-widget-title"]')).toHaveAttribute('data-custom', 'true'))
    expect(document.querySelector('[data-slot="mydash-settings-lost"]')).toBeNull()
    act(() => respond())
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-settings-lost"]')).toHaveTextContent(EN['mydash.lost.title']))
    // Yeniden gönderilmez (döngü yok)
    expect(setSpy).toHaveBeenCalledTimes(1)
  })

  it('sunucu her alanı sakladıysa uyarı yok', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets()).toHaveLength(1))
    fireEvent.change(document.querySelector('[data-slot="mydash-refresh-interval"]'), { target: { value: '120' } })
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    act(() => setterRef.current?.({ ...lastDoc() }))             // sunucu yanıtı: farklı nesne, aynı içerik
    await new Promise((r) => setTimeout(r, 0))
    expect(document.querySelector('[data-slot="mydash-settings-lost"]')).toBeNull()
  })
})

describe('Panom — bağımsız inceleme düzeltmeleri (2026-12-24)', () => {
  const THREE = { v: 1, widgets: [
    { id: 'a', type: 'alerts_open', size: 'md' },
    { id: 'm', type: 'monitor_health', size: 'md' },
    { id: 'c', type: 'stat_alarms_critical', size: 'sm' },
  ] }

  it('ayrı telefon düzeni varken masaüstünde eklenen kutu telefon listesinin sonuna da eklenir ve telefonda görünür', async () => {
    const { unmount } = render(<Shell initial={{ ...THREE, phoneWidgets: ['c', 'm'] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets()).toHaveLength(3))
    expect(document.querySelector('[data-slot="mydash-page"]')).toHaveAttribute('data-layout', 'desktop')
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(document.querySelector('[data-slot="mydash-add"]'))
    const cat = await screen.findByRole('dialog')
    fireEvent.click(within(cat).getByRole('button', { name: EN['mydash.addOne'].replace('{0}', EN['mydash.w.stat_alarms_unacked']) }))
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    const saved = lastDoc()
    const added = saved.widgets.find((w) => w.type === 'stat_alarms_unacked')
    expect(added).toBeTruthy()
    expect(saved.phoneWidgets).toEqual(['c', 'm', added.id])
    unmount()

    window.innerWidth = 390
    render(<Shell initial={saved}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets().map((w) => w.getAttribute('data-type'))).toEqual(['stat_alarms_critical', 'monitor_health', 'stat_alarms_unacked']))
    expect(document.querySelector('[data-slot="mydash-phone-hidden"]')).toBeNull()
  })

  it('eşik penceresi: canlı kural önizlemesi, dolu alan varken diğerinin yer tutucusu "Kullanılmıyor", yeşil uyarısı kaydı engellemez', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets()).toHaveLength(1))
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(widget('stat_alarms_critical').querySelector('[data-slot="mydash-widget-settings"]'))
    const dlg = await screen.findByRole('dialog')
    const warn = dlg.querySelector('[data-slot="mydash-wset-th-warn"]')
    const crit = dlg.querySelector('[data-slot="mydash-wset-th-crit"]')
    const rule = () => dlg.querySelector('[data-slot="mydash-wset-rule"]')
    const greenWarn = () => dlg.querySelector('[data-slot="mydash-wset-green-warn"]')
    const g = (v) => EN['mydash.wset.rule.green'].replace('{0}', v)
    const a = (v) => EN['mydash.wset.rule.amber'].replace('{0}', v)
    const r = (v) => EN['mydash.wset.rule.red'].replace('{0}', v)

    // Boş alanlar: varsayılan kural (kırmızı ≥ 1), varsayılan değer yer tutucuda, uyarı yok
    expect(rule()).toHaveAttribute('data-state', 'default')
    expect(rule()).toHaveTextContent(EN['mydash.wset.ruleDefault'].replace('{0}', `${g('0')} · ${r('≥ 1')}`))
    expect(crit).toHaveAttribute('placeholder', '1')
    expect(warn).toHaveAttribute('placeholder', EN['mydash.wset.thNone'])
    expect(greenWarn()).toBeNull()

    // Yalnız turuncu 3: kırmızı alanı "Kullanılmıyor" der (varsayılan 1 değil), kural canlı, 1–2 yeşil uyarısı
    fireEvent.change(warn, { target: { value: '3' } })
    expect(crit).toHaveAttribute('placeholder', EN['mydash.wset.thNone'])
    expect(rule()).toHaveAttribute('data-state', 'custom')
    expect(rule()).toHaveTextContent(EN['mydash.wset.rulePreview'].replace('{0}', `${g('0–2')} · ${a('≥ 3')}`))
    expect(greenWarn()).toHaveTextContent(EN['mydash.wset.greenWarn'].replace('{0}', '1–2'))

    // İkisi dolu: önizleme üç renk
    fireEvent.change(crit, { target: { value: '5' } })
    expect(rule()).toHaveTextContent(EN['mydash.wset.rulePreview'].replace('{0}', `${g('0–2')} · ${a('3–4')} · ${r('≥ 5')}`))

    // Hatalı değer: önizleme yerine "düzeltince görünür", uyarı yok
    fireEvent.change(crit, { target: { value: '1' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(rule()).toHaveAttribute('data-state', 'invalid'))
    expect(rule()).toHaveTextContent(EN['mydash.wset.ruleInvalid'])
    expect(greenWarn()).toBeNull()
    expect(setSpy).not.toHaveBeenCalled()

    // Uyarı kaydı engellemez
    fireEvent.change(crit, { target: { value: '' } })
    expect(greenWarn()).toBeTruthy()
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    expect(lastDoc().widgets[0].thresholds).toEqual({ warn: 3 })
  })

  it('kayıt kalıcı retle düşünce (4xx) sunucunun eski belgesi gelse de "eski sürüm" bandı çıkmaz', async () => {
    render(<Shell initial={{ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets()).toHaveLength(1))
    const before = { v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm' }] }
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(widget('stat_alarms_critical').querySelector('[data-slot="mydash-widget-settings"]'))
    const dlg = await screen.findByRole('dialog')
    fireEvent.change(dlg.querySelector('[data-slot="mydash-wset-title"]'), { target: { value: LONG_TITLE } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(setSpy).toHaveBeenCalledTimes(1))
    // Kalıcı ret: iyimser belge yerinde kalır, ret sinyali gelir; sonra sekmeler arası okuma sunucunun ESKİ belgesini getirir
    act(() => rejectRef.current((n) => n + 1))
    act(() => setterRef.current?.({ ...before }))
    await new Promise((res) => setTimeout(res, 0))
    expect(document.querySelector('[data-slot="mydash-settings-lost"]')).toBeNull()
    // Ret kendi bandıyla söylenir (inceleme 2026-12-25)
    expect(document.querySelector('[data-slot="mydash-save-rejected"]')).toHaveTextContent(EN['mydash.boards.saveRejected'])
  })

  it('sıfırla: görünen "eski sürüm" bandı kalkar ve sunucu yanıtı onu geri getirmez', async () => {
    let respond = null
    setSpy.mockImplementation((v) => {
      setterRef.current?.(v)
      respond = v ? () => setterRef.current?.({ ...v, widgets: v.widgets.map(({ title, ...rest }) => rest) }) : null
      return true
    })
    render(<Shell initial={{ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm' }] }}><MyDashPage /></Shell>)
    await waitFor(() => expect(widgets()).toHaveLength(1))
    fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))
    fireEvent.click(widget('stat_alarms_critical').querySelector('[data-slot="mydash-widget-settings"]'))
    const dlg = await screen.findByRole('dialog')
    fireEvent.change(dlg.querySelector('[data-slot="mydash-wset-title"]'), { target: { value: LONG_TITLE } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(setSpy).toHaveBeenCalledTimes(1))
    act(() => respond())
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-settings-lost"]')).toBeTruthy())

    fireEvent.click(document.querySelector('[data-slot="mydash-reset"]'))
    const confirm = await screen.findByRole('dialog', { name: EN['mydash.resetTitle'] })
    fireEvent.click(within(confirm).getByRole('button', { name: EN['mydash.reset'] }))
    await waitFor(() => expect(document.querySelector('[data-slot="mydash-settings-lost"]')).toBeNull())
    expect(setSpy).toHaveBeenLastCalledWith(null)
    // Sunucunun sıfırlama yanıtı (farklı nesne, kişiselleştirmesiz) bandı geri getirmez
    act(() => setterRef.current?.({ v: 1, widgets: [{ id: 'c', type: 'stat_alarms_critical', size: 'sm' }] }))
    await new Promise((res) => setTimeout(res, 0))
    expect(document.querySelector('[data-slot="mydash-settings-lost"]')).toBeNull()
  })
})
