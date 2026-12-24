import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { useState } from 'react'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({
    getForecast: vi.fn(),
    monitoring: {
      getHeartbeatMonitors: vi.fn(),
      getRecentChanges: vi.fn(),
      maintenance: { list: vi.fn() },
    },
    weeklyReports: { thisWeek: vi.fn(), list: vi.fn() },
    admin: { getAlertNoise: vi.fn() },
  }),
}))

const perm = vi.hoisted(() => ({ value: {} }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({
    perms: perm.value, scope: { monitoring_all: true },
    canView: (r) => !!perm.value[r]?.view, canEdit: () => false, canExecute: () => false,
    refresh: () => {}, loaded: true, failed: false,
  }),
  PermissionsProvider: ({ children }) => children,
}))

import { api } from '../api/client'
import { EN } from '../i18n/en.js'
import { TR } from '../i18n/tr.js'
import { UserPrefsContext } from '../hooks/useUserPrefs.js'
import MyDashPage from '../components/mydash/MyDashPage.jsx'
import {
  DEFAULT_TYPES, DETAIL_ONLY_TYPES, NOC_PRESET, STAT_PRESET, WIDGET_CATALOG, addableTypes, catalogEntry,
} from '../components/mydash/myDashModel.js'
import { WIDGETS } from '../components/mydash/widgets.jsx'
import { clearSharedFetches } from '../components/mydash/useWidgetData.js'
import { istanbulWeek } from '../components/mydash/newWidgetsModel.js'

/**
 * Kişisel Panom yeni kutuları (P-B, 2026-12-24): not, hızlı bağlantılar ve altı veri kutusu. Her veri kutusu için: veri,
 * boş, yetki yok (403), eski sürüm (404 / 405), ilk yükleme hatası + "Yeniden dene"; satır tıklaması doğru sekmeyi açar,
 * düzenleme kipinde düz metin; bilinmeyen hiçbir zaman yeşil değildir. Ayar penceresi notu ve bağlantıları yazar.
 */
const LONG_NAME = 'Kurumsal İnternet Şubesi — Ödeme Onay Servisi (Dijital Kanallar / Bireysel ve Kurumsal Bankacılık Altyapısı)'
const PERMS = {
  'monitoring.read': { view: true }, 'weekly_reports.read': { view: true }, 'inventory.list': { view: true },
  'alerts.read': { view: true }, 'maintenance.view': { view: true },
}
const NEW_TYPES = ['note', 'quick_links', 'heartbeat_late', 'weekly_report', 'renewal_plans_week', 'recent_changes',
  'noisy_monitors', 'maintenance_upcoming']

const setSpy = vi.fn()
const dashRef = { current: null }
function Shell({ initial = null, children }) {
  const [dashboard, setDashboard] = useState(initial)
  dashRef.current = setDashboard
  return (
    <UserPrefsContext.Provider value={{ ready: true, status: 'ready', prefs: {}, dashboard, setDashboard: setSpy }}>
      {children}
    </UserPrefsContext.Provider>
  )
}
const layout = (type, extra = {}) => ({ v: 1, widgets: [{ id: type.replace(/_/g, '-'), type, size: 'md', ...extra }] })
const widget = (type) => document.querySelector(`[data-slot="mydash-widget"][data-type="${type}"]`)
const q = (type, slot) => widget(type)?.querySelector(`[data-slot="${slot}"]`)
const qa = (type, slot) => [...(widget(type)?.querySelectorAll(`[data-slot="${slot}"]`) || [])]
const lastDoc = () => setSpy.mock.calls.at(-1)[0]
const fail = (status, code) => ({ success: false, status, code, error: 'x' })
const enterEdit = () => fireEvent.click(document.querySelector('[data-slot="mydash-edit"]'))

let navs = []
const onNav = (e) => navs.push(e.detail)

beforeEach(() => {
  vi.clearAllMocks()
  clearSharedFetches()
  localStorage.clear()
  navs = []
  window.addEventListener('sm:navigate', onNav)
  setSpy.mockImplementation((v) => { dashRef.current?.(v); return true })
  window.history.replaceState({}, '', '/?tab=mydash')
  perm.value = PERMS
})
afterEach(() => {
  window.removeEventListener('sm:navigate', onNav)
  window.history.replaceState({}, '', '/')
})

describe('Panom — yeni kutular katalogda', () => {
  it('tür adları kurala uyar, izin / sekme doğru, kayıtlı ve çevirili; varsayılan düzende ve hazır düzenlerde yok', () => {
    const expected = {
      note: [null, null], quick_links: [null, null], heartbeat_late: ['monitoring.read', 'heartbeat'],
      weekly_report: ['weekly_reports.read', 'weeklyreports'], renewal_plans_week: ['inventory.list', 'forecast'],
      recent_changes: ['monitoring.read', 'monitorchanges'], noisy_monitors: ['alerts.read', 'alerthistory'],
      maintenance_upcoming: ['maintenance.view', 'maintenance'],
    }
    const presetTypes = new Set([...DEFAULT_TYPES, ...NOC_PRESET.map((p) => p.type), ...STAT_PRESET.map((p) => p.type)])
    for (const type of NEW_TYPES) {
      expect(type).toMatch(/^[a-z_]{1,40}$/)
      const e = catalogEntry(type)
      expect(e, type).toBeTruthy()
      expect([e.perm, e.tab]).toEqual(expected[type])
      expect(WIDGETS[type]?.Component, type).toBeTruthy()
      expect(presetTypes.has(type), type).toBe(false)
      for (const dict of [TR, EN]) {
        expect(dict['mydash.w.' + type], type).toBeTruthy()
        expect(dict['mydash.wd.' + type], type).toBeTruthy()
      }
    }
    expect(WIDGET_CATALOG.filter((w) => NEW_TYPES.includes(w.type))).toHaveLength(8)
    // Liste kutuları TV'de ayrıntılı; nabız gecikenler tek sayıya iner (renkli panel olabilir)
    for (const type of NEW_TYPES.filter((x) => x !== 'heartbeat_late')) expect(DETAIL_ONLY_TYPES.has(type), type).toBe(true)
    expect(DETAIL_ONLY_TYPES.has('heartbeat_late')).toBe(false)
  })

  it('izne göre sunulur: izinsiz kullanıcı yalnız kişisel kutuları ekleyebilir', () => {
    expect(addableTypes([], (p) => !!PERMS[p])).toEqual(expect.arrayContaining(NEW_TYPES))
    const none = addableTypes([], () => false)
    expect(none).toEqual(expect.arrayContaining(['note', 'quick_links']))
    for (const t of NEW_TYPES.slice(2)) expect(none).not.toContain(t)
  })
})

// ── Not ──────────────────────────────────────────────────────────────────────────────────────────────────

describe('Panom — Not', () => {
  it('not metin olarak çizilir: satır sonları korunur, bağlantı tıklanmaz, HTML yorumlanmaz', async () => {
    const note = 'Cuma 17:00 bakımı öncesi DNS kayıtlarını kontrol et\nhttps://ornek.example/wiki <b>kalın değil</b>'
    render(<Shell initial={layout('note', { note })}><MyDashPage /></Shell>)
    const p = await waitFor(() => { const el = q('note', 'mydash-note-text'); expect(el).not.toBeNull(); return el })
    expect(p.textContent).toBe(note)
    expect(p.className).toContain('whitespace-pre-wrap')
    expect(p.querySelector('a, b')).toBeNull()
    expect(widget('note')).toHaveAttribute('data-tone', 'muted')
  })

  it('boş not "boş" der; düzenleme kipinde ayar düğmesini anlatır', async () => {
    render(<Shell initial={layout('note')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('note')).toHaveTextContent(EN['mydash.note.empty']))
    enterEdit()
    await waitFor(() => expect(widget('note')).toHaveTextContent(EN['mydash.note.emptyEdit']))
  })

  it('ayar penceresinden not yazılır, belgeye kaydedilir; çok uzun not alanın altında hata verir', async () => {
    render(<Shell initial={layout('note')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('note')).not.toBeNull())
    enterEdit()
    fireEvent.click(q('note', 'mydash-widget-settings'))
    const dlg = await screen.findByRole('dialog')
    const input = dlg.querySelector('[data-slot="mydash-note-input"]')
    fireEvent.change(input, { target: { value: 'x'.repeat(1001) } })
    await waitFor(() => expect(input).toHaveAttribute('aria-invalid', 'true'))
    expect(dlg).toHaveTextContent(EN['mydash.note.err.tooLong'].replace('{0}', '1000'))
    setSpy.mockClear()
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await new Promise((r) => setTimeout(r, 20))
    expect(setSpy).not.toHaveBeenCalled()
    fireEvent.change(input, { target: { value: '  Satır 1\nSatır 2  ' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    const w = lastDoc().widgets.find((x) => x.type === 'note')
    expect(w.note).toBe('Satır 1\nSatır 2')
    await waitFor(() => expect(q('note', 'mydash-note-text')?.textContent).toBe('Satır 1\nSatır 2'))
  })
})

// ── Hızlı bağlantılar ────────────────────────────────────────────────────────────────────────────────────

describe('Panom — Hızlı bağlantılar', () => {
  const links = [
    { label: 'Kurumsal wiki — Nöbet el kitabı (Bölüm 4)', url: 'https://wiki.example.com/nobet' },
    { label: 'Alarm geçmişi (açıklar)', tab: 'alerthistory', params: { view: 'open' } },
    { label: 'Gelecek sürüm sayfası', tab: 'gelecek-sekme' },
  ]

  it('dış adres yeni sekmede güvenli açılır, sekme bağlantısı uygulamada gezer, tanınmayan sekme düz metin', async () => {
    render(<Shell initial={layout('quick_links', { links })}><MyDashPage /></Shell>)
    await waitFor(() => expect(qa('quick_links', 'mydash-ql-item')).toHaveLength(3))
    const [ext, tab, unknown] = qa('quick_links', 'mydash-ql-item')
    expect(ext).toHaveAttribute('data-kind', 'url')
    const a = ext.querySelector('a')
    expect(a).toHaveAttribute('href', 'https://wiki.example.com/nobet')
    expect(a).toHaveAttribute('target', '_blank')
    expect(a).toHaveAttribute('rel', 'noopener noreferrer')
    expect(a).toHaveAccessibleName(EN['mydash.ql.openNewTab'].replace('{0}', links[0].label))
    expect(ext).toHaveTextContent('wiki.example.com')
    fireEvent.click(tab.querySelector('button'))
    expect(navs.at(-1)).toEqual({ tab: 'alerthistory', params: { view: 'open' } })
    expect(unknown).toHaveAttribute('data-kind', 'none')
    expect(unknown.querySelector('a, button')).toBeNull()
    expect(unknown).toHaveTextContent(EN['mydash.ql.unavailable'])
  })

  it('düzenleme kipinde bağlantılar tıklanmaz (çapa / düğme yok)', async () => {
    render(<Shell initial={layout('quick_links', { links })}><MyDashPage /></Shell>)
    await waitFor(() => expect(qa('quick_links', 'mydash-ql-item')).toHaveLength(3))
    enterEdit()
    await waitFor(() => expect(widget('quick_links').querySelector('[data-slot="mydash-ql-list"] a')).toBeNull())
    expect(widget('quick_links').querySelector('[data-slot="mydash-ql-list"] button')).toBeNull()
  })

  it('ayar penceresi: hatalı adres alanın altında, kayıt yok; düzeltilince bağlantı belgeye yazılır; tanınmayan saklı sekme korunur', async () => {
    render(<Shell initial={layout('quick_links', { links: [links[2]] })}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('quick_links')).not.toBeNull())
    enterEdit()
    fireEvent.click(q('quick_links', 'mydash-widget-settings'))
    const dlg = await screen.findByRole('dialog')
    expect(dlg.querySelectorAll('[data-slot="mydash-ql-row"]')).toHaveLength(1)
    fireEvent.click(dlg.querySelector('[data-slot="mydash-ql-add"]'))
    const rows = () => [...dlg.querySelectorAll('[data-slot="mydash-ql-row"]')]
    await waitFor(() => expect(rows()).toHaveLength(2))
    const row = rows()[1]
    fireEvent.change(row.querySelector('input[data-slot="mydash-ql-label"]'), { target: { value: 'Durum sayfası' } })
    fireEvent.click(row.querySelector('[data-slot="mydash-ql-kind-url"]'))
    const url = await waitFor(() => { const el = rows()[1].querySelector('[data-slot="mydash-ql-url"]'); expect(el).not.toBeNull(); return el })
    fireEvent.change(url, { target: { value: 'ftp://ornek.example' } })
    setSpy.mockClear()
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(dlg).toHaveTextContent(EN['mydash.ql.err.url_scheme']))
    expect(setSpy).not.toHaveBeenCalled()
    fireEvent.change(rows()[1].querySelector('[data-slot="mydash-ql-url"]'), { target: { value: 'https://status.example.com/' } })
    fireEvent.click(within(dlg).getByRole('button', { name: EN['mydash.wset.save'] }))
    await waitFor(() => expect(setSpy).toHaveBeenCalled())
    const w = lastDoc().widgets.find((x) => x.type === 'quick_links')
    expect(w.links).toEqual([
      { label: 'Gelecek sürüm sayfası', tab: 'gelecek-sekme' },
      { label: 'Durum sayfası', url: 'https://status.example.com/' },
    ])
  })
})

// ── Veri kutuları: ortak durumlar ────────────────────────────────────────────────────────────────────────

const DATA_WIDGETS = [
  ['heartbeat_late', () => api.monitoring.getHeartbeatMonitors],
  ['weekly_report', () => api.weeklyReports.thisWeek],
  ['renewal_plans_week', () => api.getForecast],
  ['recent_changes', () => api.monitoring.getRecentChanges],
  ['noisy_monitors', () => api.admin.getAlertNoise],
  ['maintenance_upcoming', () => api.monitoring.maintenance.list],
]

describe.each(DATA_WIDGETS)('Panom — %s ortak durumlar', (type, fnOf) => {
  it('403 → yetki yok (gri, düğme yok)', async () => {
    fnOf().mockResolvedValue(fail(403))
    render(<Shell initial={layout(type)}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget(type)).toHaveTextContent(EN['mydash.noAccessBody']))
    expect(widget(type)).toHaveAttribute('data-tone', 'muted')
    expect(q(type, 'mydash-widget-tone')).toHaveTextContent(EN['mydash.noAccess'])
    expect(q(type, 'mydash-widget-retry')).toBeNull()
  })

  it.each([404, 405])('%s → bu sürümde yok (gri)', async (status) => {
    fnOf().mockResolvedValue(fail(status, status === 404 ? 'NOT_FOUND' : undefined))
    render(<Shell initial={layout(type)}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget(type)).toHaveTextContent(EN['mydash.nw.unsupported']))
    expect(widget(type)).toHaveAttribute('data-tone', 'muted')
    expect(q(type, 'mydash-widget-tone')).toHaveTextContent(EN['mydash.nw.unsupportedShort'])
  })

  it('ilk yükleme hatası → "okunamadı" + Yeniden dene taze okur', async () => {
    fnOf().mockResolvedValue(fail(500))
    render(<Shell initial={layout(type)}><MyDashPage /></Shell>)
    const retry = await waitFor(() => { const b = q(type, 'mydash-widget-retry'); expect(b).not.toBeNull(); return b })
    expect(widget(type)).toHaveAttribute('data-failed', 'true')
    expect(widget(type)).toHaveAttribute('data-tone', 'muted')
    expect(widget(type)).toHaveTextContent(EN['mydash.loadFailed'])
    const calls = fnOf().mock.calls.length
    fireEvent.click(retry)
    await waitFor(() => expect(fnOf().mock.calls.length).toBeGreaterThan(calls))
  })

  it('okunamayan gövde (dizi değil) → bilinmiyor, asla yeşil', async () => {
    fnOf().mockResolvedValue({ success: true, data: 'bozuk' })
    render(<Shell initial={layout(type)}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget(type)).toHaveTextContent(EN['mydash.nw.unknown']))
    expect(widget(type)).not.toHaveAttribute('data-tone', 'success')
  })
})

// ── Nabız gecikenler ──────────────────────────────────────────────────────────────────────────────────────

describe('Panom — Geciken nabızlar', () => {
  const rows = [
    { id: 11, name: 'Gece yedekleme', state: 'LATE', active: true, team_name: 'Altyapı', deadline_at: '2026-12-24T02:10:00Z' },
    { id: 12, name: LONG_NAME, state: 'FAILED', active: true, team_name: 'Ödeme', deadline_at: '2026-12-24T03:00:00Z' },
    { id: 13, name: 'Rapor işi', state: 'UP', active: true },
    { id: 14, name: 'Duraklatılmış', state: 'FAILED', active: false },
  ]

  it('başarısız önce, ad sarar, satır izlemeyi açar; ton kırmızı; düzenleme kipinde düz metin', async () => {
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: rows })
    render(<Shell initial={layout('heartbeat_late')}><MyDashPage /></Shell>)
    await waitFor(() => expect(qa('heartbeat_late', 'mydash-hb-row')).toHaveLength(2))
    const [first, second] = qa('heartbeat_late', 'mydash-hb-row')
    expect(first).toHaveAttribute('data-state', 'FAILED')
    expect(second).toHaveAttribute('data-state', 'LATE')
    const name = first.querySelector('[data-slot="mydash-hb-name"]')
    expect(name).toHaveTextContent(LONG_NAME)
    expect(name.className).toContain('[overflow-wrap:anywhere]')
    expect(widget('heartbeat_late')).toHaveAttribute('data-tone', 'danger')
    fireEvent.click(first.querySelector('button'))
    expect(navs.at(-1)).toEqual({ tab: 'heartbeat', params: { monitor: '12' } })
    enterEdit()
    await waitFor(() => expect(qa('heartbeat_late', 'mydash-hb-row')[0].querySelector('button')).toBeNull())
  })

  it('sorun yok + her durum biliniyor → yeşil; alım sessizse ya da durum bilinmiyorsa yeşil değil', async () => {
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, ingest_silent: false, data: [{ id: 1, name: 'A', state: 'UP', active: true }] })
    const { unmount } = render(<Shell initial={layout('heartbeat_late')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('heartbeat_late')).toHaveAttribute('data-tone', 'success'))
    expect(widget('heartbeat_late')).toHaveTextContent(EN['mydash.hb.empty'])
    unmount(); clearSharedFetches()
    // ingest_silent alanı yok (eski sürüm) → sessizlik bilinmiyor → gri, "hepsi zamanında" değil
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [{ id: 1, name: 'A', state: 'UP', active: true }] })
    const r1 = render(<Shell initial={layout('heartbeat_late')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('heartbeat_late')).toHaveTextContent(EN['mydash.hb.emptyUncertain']))
    expect(widget('heartbeat_late')).toHaveAttribute('data-tone', 'muted')
    expect(q('heartbeat_late', 'mydash-hb-silent')).toBeNull()
    r1.unmount(); clearSharedFetches()
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, ingest_silent: true, data: [{ id: 1, name: 'A', state: 'UP', active: true }] })
    const r2 = render(<Shell initial={layout('heartbeat_late')}><MyDashPage /></Shell>)
    await waitFor(() => expect(q('heartbeat_late', 'mydash-hb-silent')).not.toBeNull())
    expect(widget('heartbeat_late')).toHaveAttribute('data-tone', 'muted')
    r2.unmount(); clearSharedFetches()
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [{ id: 1, name: 'A', state: 'YENI_DURUM', active: true }] })
    render(<Shell initial={layout('heartbeat_late')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('heartbeat_late')).toHaveTextContent(EN['mydash.hb.emptyUncertain']))
    expect(widget('heartbeat_late')).toHaveAttribute('data-tone', 'muted')
  })

  it('etkin anahtarsız izleme → turuncu "Anahtarsız", not satırı; yeşil değil', async () => {
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, ingest_silent: false, data: [
      { id: 1, name: 'A', state: 'UP', active: true }, { id: 2, name: 'B', state: 'NO_KEY', active: true },
    ] })
    render(<Shell initial={layout('heartbeat_late')}><MyDashPage /></Shell>)
    await waitFor(() => expect(q('heartbeat_late', 'mydash-hb-nokey')).not.toBeNull())
    expect(widget('heartbeat_late')).toHaveAttribute('data-tone', 'warning')
    expect(widget('heartbeat_late')).toHaveTextContent(EN['mydash.hb.noKeyCount'].replace('{0}', '1'))
    expect(q('heartbeat_late', 'mydash-hb-nokey')).toHaveTextContent(EN['mydash.hb.noKey'].replace('{0}', '1'))
    expect(widget('heartbeat_late')).toHaveTextContent(EN['mydash.hb.emptyUncertain'])
  })

  it('etkin izleme yok → gri "etkin izleme yok"', async () => {
    api.monitoring.getHeartbeatMonitors.mockResolvedValue({ success: true, data: [] })
    render(<Shell initial={layout('heartbeat_late')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('heartbeat_late')).toHaveTextContent(EN['mydash.hb.emptyNone']))
    expect(widget('heartbeat_late')).toHaveAttribute('data-tone', 'muted')
  })
})

// ── Haftalık rapor ────────────────────────────────────────────────────────────────────────────────────────

describe('Panom — Haftalık rapor', () => {
  const thisWeek = (teams, over = {}) => ({ success: true, data: { year: 2026, week: 52, prev_year: 2026, prev_week: 51,
    due_at: '2026-12-25T17:00:00', is_past: false, teams, ...over } })

  it('yalnız /this-week okunur (rapor listesi okunmaz); bu hafta + geçen hafta (kim); iade kırmızı; satır raporu açar', async () => {
    api.weeklyReports.thisWeek.mockResolvedValue(thisWeek([
      { team_id: 3, team_name: LONG_NAME, status: 'REJECTED', report_id: 90, who: 'Mehmet Demir',
        prev: { status: 'APPROVED', report_id: 80, sent_at: null, who: 'Ayşe Yılmaz' } },
      { team_id: 4, team_name: 'Altyapı', status: 'APPROVED', report_id: 91, sent_at: '2026-12-23T10:00:00', who: 'PO Kişi',
        prev: { status: 'MISSING', report_id: null, sent_at: null, who: null } },
    ]))
    render(<Shell initial={layout('weekly_report')}><MyDashPage /></Shell>)
    await waitFor(() => expect(qa('weekly_report', 'mydash-wk-row')).toHaveLength(2))
    expect(api.weeklyReports.thisWeek).toHaveBeenCalled()
    expect(api.weeklyReports.list).not.toHaveBeenCalled()
    const [first, second] = qa('weekly_report', 'mydash-wk-row')
    expect(first).toHaveAttribute('data-state', 'REJECTED')
    expect(first.querySelector('[data-slot="mydash-wk-team"]')).toHaveTextContent(LONG_NAME)
    expect(first.querySelector('[data-slot="mydash-wk-now"]')).toHaveTextContent('Mehmet Demir')
    expect(first.querySelector('[data-slot="mydash-wk-last"]')).toHaveTextContent('Ayşe Yılmaz')
    expect(second.querySelector('[data-slot="mydash-wk-last"]')).toHaveAttribute('data-state', 'MISSING')
    expect(widget('weekly_report')).toHaveAttribute('data-tone', 'danger')
    expect(q('weekly_report', 'mydash-wk-due')).toHaveTextContent('2026-12-25T17:00:00')
    fireEvent.click(first.querySelector('button'))
    expect(navs.at(-1)).toEqual({ tab: 'weeklyreports', params: { w_id: '90' } })
  })

  it('takımın geçen hafta bilgisi yoksa "okunamadı" (yanlış "eksik" değil); tüm takımlar onaylıysa yeşil', async () => {
    api.weeklyReports.thisWeek.mockResolvedValue(thisWeek([{ team_id: 5, team_name: 'Ağ', status: 'APPROVED', report_id: 7 }]))
    render(<Shell initial={layout('weekly_report')}><MyDashPage /></Shell>)
    await waitFor(() => expect(qa('weekly_report', 'mydash-wk-row')).toHaveLength(1))
    expect(q('weekly_report', 'mydash-wk-last')).toHaveAttribute('data-state', 'unknown')
    expect(q('weekly_report', 'mydash-wk-last')).toHaveTextContent(EN['mydash.wk.lastUnknown'])
    expect(widget('weekly_report')).toHaveAttribute('data-tone', 'success')
  })

  it('eski sürüm (prev_year / prev_week yok) → geçen hafta "bu sürümde gösterilmiyor"; ton yalnız bu haftadan', async () => {
    api.weeklyReports.thisWeek.mockResolvedValue({ success: true, data: { year: 2026, week: 52, due_at: '2026-12-25T17:00:00',
      is_past: false, teams: [{ team_id: 5, team_name: 'Ağ', status: 'DRAFT', report_id: 7 }] } })
    render(<Shell initial={layout('weekly_report')}><MyDashPage /></Shell>)
    await waitFor(() => expect(qa('weekly_report', 'mydash-wk-row')).toHaveLength(1))
    expect(q('weekly_report', 'mydash-wk-last')).toHaveAttribute('data-state', 'unsupported')
    expect(q('weekly_report', 'mydash-wk-last')).toHaveTextContent(EN['mydash.wk.lastOldServer'])
    expect(api.weeklyReports.list).not.toHaveBeenCalled()
    expect(widget('weekly_report')).toHaveAttribute('data-tone', 'warning')
  })

  it('beklenen rapor yok → gri boş durum', async () => {
    api.weeklyReports.thisWeek.mockResolvedValue(thisWeek([]))
    render(<Shell initial={layout('weekly_report')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('weekly_report')).toHaveTextContent(EN['mydash.wk.noTeams']))
    expect(widget('weekly_report')).toHaveAttribute('data-tone', 'muted')
  })
})

// ── Bu haftanın yenileme planları ─────────────────────────────────────────────────────────────────────────

describe('Panom — Bu haftanın yenileme planları', () => {
  it('bugünün planı ve alan adı planı; satırlar sertifika penceresini / izlemeyi açar', async () => {
    const wk = istanbulWeek(Date.now())
    api.getForecast.mockResolvedValue({ success: true, data: {
      certs: [{ domain: 'odeme.example.com.tr', renewal_planned_at: wk.today, team_name: 'Ödeme', renewal_planned_by: 'Ayşe' },
        { domain: 'gecen.example.com', renewal_planned_at: '2001-01-01' }],
      domains: [{ id: 42, name: LONG_NAME, domain: 'kurumsal.example.com', renewal_planned_at: wk.sunday }],
    } })
    render(<Shell initial={layout('renewal_plans_week')}><MyDashPage /></Shell>)
    await waitFor(() => expect(qa('renewal_plans_week', 'mydash-rp-row').length).toBeGreaterThanOrEqual(1))
    const rows = qa('renewal_plans_week', 'mydash-rp-row')
    const cert = rows.find((r) => r.textContent.includes('odeme.example.com.tr'))
    expect(cert).toHaveAttribute('data-state', 'today')
    expect(cert).toHaveTextContent(EN['mydash.rp.today'])
    expect(rows.some((r) => r.textContent.includes('gecen.example.com'))).toBe(false)
    fireEvent.click(cert.querySelector('button'))
    expect(navs.at(-1)).toEqual({ tab: 'dashboard', params: { domain: 'odeme.example.com.tr', open: 'cert' } })
    if (wk.sunday !== wk.today) {
      const dom = rows.find((r) => r.textContent.includes(LONG_NAME))
      fireEvent.click(dom.querySelector('button'))
      expect(navs.at(-1)).toEqual({ tab: 'domain', params: { monitor: '42' } })
    }
    expect(widget('renewal_plans_week')).not.toHaveAttribute('data-tone', 'success')
  })

  it('bu hafta plan yok → gri boş durum', async () => {
    api.getForecast.mockResolvedValue({ success: true, data: { certs: [], domains: [] } })
    render(<Shell initial={layout('renewal_plans_week')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('renewal_plans_week')).toHaveTextContent(EN['mydash.rp.empty']))
    expect(widget('renewal_plans_week')).toHaveAttribute('data-tone', 'muted')
  })

  it('alan adı planları okunamadı (domains_error) → "okunamadı" notu, asla "plan yok" değil; gri', async () => {
    api.getForecast.mockResolvedValue({ success: true, data: { certs: [], domains: [], domains_error: true } })
    render(<Shell initial={layout('renewal_plans_week')}><MyDashPage /></Shell>)
    await waitFor(() => expect(q('renewal_plans_week', 'mydash-rp-domains-unreadable')).not.toBeNull())
    expect(q('renewal_plans_week', 'mydash-rp-domains-unreadable')).toHaveTextContent(EN['mydash.rp.domainsUnreadable'])
    expect(widget('renewal_plans_week')).toHaveTextContent(EN['mydash.rp.emptyCerts'])
    expect(widget('renewal_plans_week')).not.toHaveTextContent(EN['mydash.rp.empty'])
    expect(widget('renewal_plans_week')).toHaveTextContent(EN['mydash.rp.partShort'])
    expect(widget('renewal_plans_week')).toHaveAttribute('data-tone', 'muted')
  })
})

// ── Son değişiklikler ─────────────────────────────────────────────────────────────────────────────────────

describe('Panom — Son değişiklikler', () => {
  it('canlı izleme Değişiklikler sekmesini, silinmiş izleme konsoldaki satırı açar', async () => {
    api.monitoring.getRecentChanges.mockResolvedValue({ success: true, data: { changes: [
      { kind: 'PING', resource_id: 5, seq: 3, resource_name: LONG_NAME, event_type: 'UPDATE', actor_name: 'Ayşe', at: '2026-12-24T08:00:00Z' },
      { kind: 'HTTP', resource_id: 9, seq: 1, resource_name: 'Eski izleme', event_type: 'DELETE', resource_deleted: true },
    ] } })
    render(<Shell initial={layout('recent_changes')}><MyDashPage /></Shell>)
    await waitFor(() => expect(qa('recent_changes', 'mydash-rc-row')).toHaveLength(2))
    expect(api.monitoring.getRecentChanges).toHaveBeenCalledWith({ counts: false, size: 10 })
    const [live, deleted] = qa('recent_changes', 'mydash-rc-row')
    expect(live.querySelector('[data-slot="mydash-rc-name"]')).toHaveTextContent(LONG_NAME)
    fireEvent.click(live.querySelector('button'))
    expect(navs.at(-1)).toEqual({ tab: 'ping', params: { monitor: 5, mtab: 'changes' } })
    expect(deleted).toHaveAttribute('data-state', 'deleted')
    expect(deleted.querySelector('[data-slot="mydash-rc-deleted"]')).toHaveTextContent(EN['mydash.rc.deleted'])
    fireEvent.click(deleted.querySelector('button'))
    expect(navs.at(-1)).toEqual({ tab: 'monitorchanges', params: { ch_id: 'http:9:1' } })
    expect(widget('recent_changes')).toHaveAttribute('data-tone', 'muted')
  })

  it('kayıt yok → boş durum', async () => {
    api.monitoring.getRecentChanges.mockResolvedValue({ success: true, data: { changes: [] } })
    render(<Shell initial={layout('recent_changes')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('recent_changes')).toHaveTextContent(EN['mydash.rc.empty']))
  })
})

// ── En gürültülü izlemeler ────────────────────────────────────────────────────────────────────────────────

describe('Panom — En gürültülü izlemeler', () => {
  it('en çok 5 hedef, alarm sayısıyla; satır Alarm Geçmişi\'ni hedefle süzer', async () => {
    const top = Array.from({ length: 7 }, (_, i) => ({ domain: i === 0 ? LONG_NAME : `h${i}.example.com`, type: 'HTTP_DOWN', count: 20 - i, team_name: 'Ödeme' }))
    api.admin.getAlertNoise.mockResolvedValue({ success: true, data: { top } })
    render(<Shell initial={layout('noisy_monitors')}><MyDashPage /></Shell>)
    await waitFor(() => expect(qa('noisy_monitors', 'mydash-nz-row')).toHaveLength(5))
    expect(api.admin.getAlertNoise).toHaveBeenCalledWith(7)
    const first = qa('noisy_monitors', 'mydash-nz-row')[0]
    expect(first.querySelector('[data-slot="mydash-nz-name"]')).toHaveTextContent(LONG_NAME)
    expect(first.querySelector('[data-slot="mydash-nz-count"]')).toHaveTextContent(EN['mydash.nz.alarms'].replace('{0}', '20'))
    fireEvent.click(first.querySelector('button'))
    expect(navs.at(-1)).toEqual({ tab: 'alerthistory', params: { q: LONG_NAME } })
    expect(widget('noisy_monitors')).not.toHaveAttribute('data-tone', 'success')
  })

  it('gürültü yok → gri boş durum', async () => {
    api.admin.getAlertNoise.mockResolvedValue({ success: true, data: { top: [] } })
    render(<Shell initial={layout('noisy_monitors')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('noisy_monitors')).toHaveTextContent(EN['mydash.nz.empty']))
    expect(widget('noisy_monitors')).toHaveAttribute('data-tone', 'muted')
  })
})

// ── Yaklaşan bakım pencereleri ────────────────────────────────────────────────────────────────────────────

describe('Panom — Yaklaşan bakım', () => {
  it('7 gün içinde başlayanlar sıralı; 24 saatten yakın olan rozetli; duraklatılmış ve uzak olanlar yok; satır pencereyi açar', async () => {
    const iso = (ms) => new Date(ms).toISOString()
    const now = Date.now()
    api.monitoring.maintenance.list.mockResolvedValue({ success: true, data: [
      { id: 1, name: 'Uzak bakım', next_occurrence: iso(now + 10 * 86_400_000), duration_minutes: 60 },
      { id: 2, name: LONG_NAME, next_occurrence: iso(now + 2 * 3_600_000), duration_minutes: 90, all_monitors: true },
      { id: 3, name: 'Duraklatılmış', next_occurrence: iso(now + 3_600_000), status: 'paused' },
      { id: 4, name: 'Hafta sonu', next_occurrence: iso(now + 3 * 86_400_000), duration_minutes: 1500, target_count: 4 },
    ] })
    render(<Shell initial={layout('maintenance_upcoming')}><MyDashPage /></Shell>)
    await waitFor(() => expect(qa('maintenance_upcoming', 'mydash-mu-row')).toHaveLength(2))
    const [soon, later] = qa('maintenance_upcoming', 'mydash-mu-row')
    expect(soon).toHaveAttribute('data-state', 'soon')
    expect(soon.querySelector('[data-slot="mydash-mu-name"]')).toHaveTextContent(LONG_NAME)
    expect(soon).toHaveTextContent(EN['mydash.mu.allMonitors'])
    expect(soon.querySelector('[data-slot="mydash-mu-soon"]')).not.toBeNull()
    expect(later).toHaveAttribute('data-state', 'later')
    expect(later).toHaveTextContent('1 d 1 h')
    fireEvent.click(soon.querySelector('button'))
    expect(navs.at(-1)).toEqual({ tab: 'maintenance', params: { window: '2' } })
    expect(widget('maintenance_upcoming')).toHaveAttribute('data-tone', 'info')
  })

  it('yaklaşan yok → gri boş durum', async () => {
    api.monitoring.maintenance.list.mockResolvedValue({ success: true, data: [] })
    render(<Shell initial={layout('maintenance_upcoming')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('maintenance_upcoming')).toHaveTextContent(EN['mydash.mu.empty']))
    expect(widget('maintenance_upcoming')).toHaveAttribute('data-tone', 'muted')
  })
})
