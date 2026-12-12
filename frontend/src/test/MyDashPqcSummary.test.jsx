import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { useState } from 'react'
import { render, waitFor, fireEvent } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: withApiFallback({ pqc: { overview: vi.fn() } }),
}))

const perm = vi.hoisted(() => ({ value: {} }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({
    perms: perm.value, canView: (r) => !!perm.value[r]?.view, canEdit: () => false, canExecute: () => false,
    refresh: () => {}, loaded: true, failed: false,
  }),
  PermissionsProvider: ({ children }) => children,
}))

import { api } from '../api/client'
import { EN } from '../i18n/en.js'
import { TR } from '../i18n/tr.js'
import { UserPrefsContext } from '../hooks/useUserPrefs.js'
import MyDashPage from '../components/mydash/MyDashPage.jsx'
import { DEFAULT_TYPES, NOC_PRESET, STAT_PRESET, WIDGET_CATALOG, addableTypes } from '../components/mydash/myDashModel.js'
import { WIDGETS } from '../components/mydash/widgets.jsx'
import { pqcCriticalReading, pqcSummary } from '../components/mydash/pqcSummaryModel.js'

/**
 * Kişisel Panom kuantum kutuları (2026-12-12, paket G1): `pqc_summary` (seviyeler + kalan gün) ve renkli panel
 * `stat_pqc_critical` (kritik sayısı). Kaynak `/api/pqc/overview?scope=mine`; yalnız "Kutu ekle"den; 0 yalnız okunmuş ve
 * kararlaştırılmış en az bir sertifika varken yeşil; yetki yok / eski sürüm / değerlendirilmemiş gri.
 */
const setSpy = vi.fn()
const setterRef = { current: null }
function Shell({ initial = null, children }) {
  const [dashboard, setDashboard] = useState(initial)
  setterRef.current = setDashboard
  return <UserPrefsContext.Provider value={{ ready: true, status: 'ready', prefs: {}, dashboard, setDashboard: setSpy }}>{children}</UserPrefsContext.Provider>
}
const layout = (type, style) => ({ v: 1, widgets: [{ id: 'w1', type, size: type === 'pqc_summary' ? 'md' : 'sm', ...(style ? { style } : {}) }] })
const widget = (type) => document.querySelector(`[data-slot="mydash-widget"][data-type="${type}"]`)
const ov = (levels, extra = {}) => ({ success: true, data: { days_left: 93, total: 0, network_total: 0, levels, ...extra } })

let navs = []
const onNav = (e) => navs.push(e.detail)
beforeEach(() => {
  vi.clearAllMocks()
  navs = []
  window.addEventListener('sm:navigate', onNav)
  setSpy.mockImplementation((v) => { setterRef.current?.(v); return true })
  window.history.replaceState({}, '', '/?tab=mydash')
  perm.value = { 'inventory.list': { view: true } }
})
afterEach(() => {
  window.removeEventListener('sm:navigate', onNav)
  window.history.replaceState({}, '', '/')
})

describe('pqcSummaryModel', () => {
  it('seviyeleri sayar; kritik kırmızı, riskli turuncu, aksi yeşil; değerlendirilmemiş / gizli / eski sürüm gri', () => {
    expect(pqcSummary(ov({ CRITICAL: 2, RISK: 1, READY: 4, UNKNOWN: 3 }).data)).toMatchObject({ state: 'ok', tone: 'danger', critical: 2, decided: 7, total: 10, daysLeft: 93 })
    expect(pqcSummary(ov({ RISK: 1, READY: 4 }).data).tone).toBe('warning')
    expect(pqcSummary(ov({ PARTIAL: 1, READY: 4 }).data).tone).toBe('success')
    expect(pqcSummary(ov({ UNKNOWN: 5 }).data)).toMatchObject({ state: 'nodata', tone: 'muted' })
    expect(pqcSummary(ov({}).data).state).toBe('nodata')
    expect(pqcSummary(null).tone).toBe('muted')
    expect(pqcSummary({ visible: false }).state).toBe('hidden')
    expect(pqcSummary({ unsupported: true }).state).toBe('unsupported')
    expect(pqcSummary(ov({ CRITICAL: 'x', READY: -2, PARTIAL: 1 }).data)).toMatchObject({ critical: 0, ready: 0, partial: 1 })
  })

  it('renkli panel: 0 yalnız değerlendirilmiş sertifika varken yeşil; nedenler', () => {
    expect(pqcCriticalReading(ov({ READY: 3 }).data)).toMatchObject({ value: 0, tone: 'success', link: ['quantum', null] })
    expect(pqcCriticalReading(ov({ CRITICAL: 1 }).data)).toMatchObject({ value: 1, tone: 'danger' })
    expect(pqcCriticalReading(ov({ UNKNOWN: 4 }).data)).toMatchObject({ value: null, tone: 'muted', reason: 'nodata' })
    expect(pqcCriticalReading({ visible: false })).toMatchObject({ reason: 'noaccess' })
    expect(pqcCriticalReading({ unsupported: true })).toMatchObject({ reason: 'unsupported' })
  })
})

describe('Panom — kuantum kutuları', () => {
  it('katalogda (rakamsız tür, inventory.list), çizim kaydında; varsayılanda / hazır düzenlerde YOK; TR + EN metin', () => {
    for (const type of ['pqc_summary', 'stat_pqc_critical']) {
      expect(type).toMatch(/^[a-z_]{1,40}$/)
      expect(WIDGET_CATALOG.find((x) => x.type === type)).toMatchObject({ perm: 'inventory.list', tab: 'quantum' })
      expect(WIDGETS[type]).toBeTruthy()
      expect(addableTypes([], (p) => p === 'inventory.list')).toContain(type)
      expect(addableTypes([], () => false)).not.toContain(type)
      expect(DEFAULT_TYPES).not.toContain(type)
      expect(NOC_PRESET.map((w) => w.type)).not.toContain(type)
      expect(STAT_PRESET.map((w) => w.type)).not.toContain(type)
      for (const d of [EN, TR]) {
        expect(d['mydash.w.' + type]).toBeTruthy()
        expect(d['mydash.wd.' + type]).toBeTruthy()
      }
    }
    expect(TR['mydash.st.stat_pqc_critical']).toBeTruthy()
  })

  it('özet kutusu: kendi kapsamı okunur, kritik kırmızı, kutucuk Tüm Sertifikalar\'ı o seviyeyle açar', async () => {
    api.pqc.overview.mockResolvedValue(ov({ CRITICAL: 2, RISK: 1, PARTIAL: 0, READY: 5, UNKNOWN: 1 }))
    render(<Shell initial={layout('pqc_summary')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('pqc_summary')?.querySelector('[data-slot="mydash-pqc-tiles"]')).not.toBeNull())
    expect(api.pqc.overview).toHaveBeenCalledWith({ scope: 'mine' })
    const w = widget('pqc_summary')
    expect(w).toHaveAttribute('data-tone', 'danger')
    expect(w.querySelector('[data-slot="mydash-pqc-critical"]')).toHaveTextContent('2')
    expect(w.querySelector('[data-slot="mydash-pqc-days"]')).toHaveTextContent('93')
    fireEvent.click(w.querySelector('[data-slot="mydash-pqc-critical"]'))
    expect(navs.at(-1)).toEqual({ tab: 'all', params: { c_pq: 'CRITICAL', c_scope: 'mine', c_sort: 'pqc|asc' } })
  })

  it('değerlendirilmemiş → gri ve "—" (asla yeşil 0); 403 → yetki yok; eski sürüm 404 → gri', async () => {
    api.pqc.overview.mockResolvedValue(ov({ UNKNOWN: 4 }))
    const r1 = render(<Shell initial={layout('pqc_summary')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('pqc_summary')?.querySelector('[data-slot="mydash-pqc-tiles"]')).not.toBeNull())
    expect(widget('pqc_summary')).toHaveAttribute('data-tone', 'muted')
    expect(widget('pqc_summary').querySelector('[data-slot="mydash-pqc-critical"]')).toHaveTextContent('—')
    r1.unmount()

    api.pqc.overview.mockResolvedValue({ success: false, status: 403, error: 'forbidden' })
    const r2 = render(<Shell initial={layout('pqc_summary', 'stat')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('pqc_summary')).toHaveAttribute('data-tone', 'muted'))
    await waitFor(() => expect(widget('pqc_summary').textContent).toMatch(/no access|yetki/i))
    r2.unmount()

    api.pqc.overview.mockResolvedValue({ success: false, status: 404, code: 'NOT_FOUND' })
    render(<Shell initial={layout('pqc_summary')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('pqc_summary').textContent).toMatch(/version|sürüm/i))
    expect(widget('pqc_summary')).toHaveAttribute('data-tone', 'muted')
  })

  it('renkli panel: 0 kritik + değerlendirilmiş sertifika → yeşil; tıklama Kuantum Geçişi\'ni açar; değerlendirilmemiş gri', async () => {
    api.pqc.overview.mockResolvedValue(ov({ READY: 3 }))
    const r1 = render(<Shell initial={layout('stat_pqc_critical')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('stat_pqc_critical')).toHaveAttribute('data-tone', 'success'))
    const btn = widget('stat_pqc_critical').querySelector('[data-slot="mydash-stat"][data-link="true"]')
    expect(btn).toBeTruthy()
    expect(widget('stat_pqc_critical').querySelector('[data-slot="mydash-stat-value"]')).toHaveTextContent('0')
    fireEvent.click(btn)
    expect(navs.at(-1)?.tab).toBe('quantum')
    r1.unmount()

    api.pqc.overview.mockResolvedValue(ov({ UNKNOWN: 3 }))
    render(<Shell initial={layout('stat_pqc_critical')}><MyDashPage /></Shell>)
    await waitFor(() => expect(widget('stat_pqc_critical')).toHaveAttribute('data-tone', 'muted'))
    expect(widget('stat_pqc_critical')).toHaveTextContent('—')
  })
})
