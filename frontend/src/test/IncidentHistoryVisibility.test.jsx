import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within, cleanup } from './test-utils.jsx'
import { EN } from '../i18n/en.js'
import { monthKeys, istanbulMonthOf, istanbulDayToUtcIso, istanbulDayOf } from '../components/incidenthistory/incidentHistoryModel.js'

/**
 * Olay geçmişi görünürlük (2026-12-24): "Ayrıntılı döküm ve trend" varsayılan AÇIK ve seçim tarayıcıda hatırlanır
 * (`sm.ih.analysisOpen`); döküm kendi başlıklı kartında; trend kartında "Günlük | Aylık" kipi (`sm.ih.trendMode`) —
 * aylık kip son 12 İstanbul ayını tek istekte okur, ay seçici / çubuk listeyi o aya süzer (`ih_from` / `ih_to`),
 * aynı aya ikinci kez basmak ya da "temizle" süzgeci kaldırır; ana sayfada açık aksiyon kutucuğu.
 */
const { apiMock } = vi.hoisted(() => {
  const deep = (obj) => new Proxy(obj, {
    get(t, prop) {
      if (prop === 'then' || typeof prop === 'symbol') return undefined
      if (prop in t) return typeof t[prop] === 'object' && t[prop] !== null ? deep(t[prop]) : t[prop]
      t[prop] = vi.fn(() => Promise.resolve({ success: true, data: [] }))
      return t[prop]
    },
  })
  return { apiMock: deep({ incidents: {}, admin: {} }) }
})
vi.mock('../api/client', () => ({ api: apiMock, formatDate: (s) => s ?? '', formatDateSec: (s) => s ?? '', formatDateOnly: (s) => s ?? '' }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({ perms: {}, canView: () => true, canEdit: () => true, canExecute: () => true, refresh: () => {} }),
  PermissionsProvider: ({ children }) => children,
}))
vi.mock('@/components/shadcn/chart', async (importOriginal) => {
  const real = await importOriginal()
  return {
    ...real,
    ChartContainer: ({ children, ...rest }) => <div data-slot={rest['data-slot'] || 'chart'}>{children}</div>,
    BarChart: ({ data }) => (
      <div data-slot="bar-probe" data-rows={data.length} data-keys={data.map((d) => d.month || d.day).join(',')}
        data-total={data.reduce((s, d) => s + (d.count || 0), 0)} />
    ),
  }
})

import { api } from '../api/client'
import IncidentHistoryPage from '../components/IncidentHistoryPage.jsx'

const months = () => monthKeys(12)
const thisMonth = () => istanbulMonthOf(Date.now())
const toggle = () => document.querySelector('[data-slot="stats-toggle"]')
const trendCard = () => document.querySelector('[data-slot="incident-trend"]')
// Aylık pencere İstanbul günüyle istenir (inceleme 2026-12-24): en eski ayın 1'i = önceki gün 21:00Z
const monthlySince = () => istanbulDayToUtcIso(months()[0] + '-01', false)
const monthlyCalls = () => api.incidents.trends.mock.calls.filter((c) => typeof c[0] === 'string' && c[0] === monthlySince())

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.setItem('site-monitor-lang', 'en')
  window.history.replaceState({}, '', '/?tab=incident-history')
  api.incidents.list.mockResolvedValue({ success: true, data: [], total: 0, page: 0, size: 50 })
  api.incidents.options.mockResolvedValue({ success: true, data: [] })
  api.admin.getTeams.mockResolvedValue({ success: true, data: [] })
  api.incidents.actionsOpenSeries.mockResolvedValue({ success: false, status: 404 })
  api.incidents.trends.mockImplementation((since, until, opts) => {
    if (opts?.view === 'daily' && typeof since === 'string' && since === monthlySince()) {
      return Promise.resolve({ success: true, data: { daily: [{ day: `${thisMonth()}-05`, count: 3, critical: 1, high: 1, medium: 1, low: 0 }] } })
    }
    if (opts?.view === 'daily') return Promise.resolve({ success: true, data: { daily: [] } })
    return Promise.resolve({ success: true, data: { summary: { total: 0 }, by_severity: {}, by_status: {} } })
  })
})
afterEach(() => {
  window.history.replaceState({}, '', '/')
  localStorage.removeItem('site-monitor-lang')
})

describe('Ayrıntılı döküm ve trend — görünürlük', () => {
  it('varsayılan açık; döküm başlıklı kartta; kapatma tarayıcıda hatırlanır', async () => {
    render(<IncidentHistoryPage />)
    await waitFor(() => expect(toggle()).not.toBeNull())
    expect(toggle()).toHaveAttribute('aria-expanded', 'true')
    await waitFor(() => expect(document.querySelector('[data-slot="ih-breakdown-card"]')).not.toBeNull())
    const card = document.querySelector('[data-slot="ih-breakdown-card"]')
    expect(within(card).getByRole('heading', { name: EN['inc.bd.title'] })).toBeTruthy()
    expect(trendCard()).not.toBeNull()

    fireEvent.click(toggle())
    await waitFor(() => expect(toggle()).toHaveAttribute('aria-expanded', 'false'))
    expect(localStorage.getItem('sm.ih.analysisOpen')).toBe('0')
    cleanup()
    render(<IncidentHistoryPage />)
    await waitFor(() => expect(toggle()).not.toBeNull())
    expect(toggle()).toHaveAttribute('aria-expanded', 'false')
    expect(document.querySelector('[data-slot="ih-breakdown-card"]')).toBeNull()
  })

  it('depolama okunamazsa açık başlar (çökmez)', async () => {
    const orig = Storage.prototype.getItem
    const spy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(function (k) {
      if (k === 'sm.ih.analysisOpen') throw new Error('blocked')
      return orig.call(this, k)
    })
    try {
      render(<IncidentHistoryPage />)
      await waitFor(() => expect(toggle()).not.toBeNull())
      expect(toggle()).toHaveAttribute('aria-expanded', 'true')
    } finally {
      spy.mockRestore()
    }
  })
})

describe('Trend — Günlük | Aylık', () => {
  it('aylık kip son 12 ayı tek istekte okur, kip hatırlanır; ay seçici listeyi süzer, temizle kaldırır', async () => {
    render(<IncidentHistoryPage />)
    await waitFor(() => expect(trendCard()).not.toBeNull())
    expect(trendCard()).toHaveAttribute('data-mode', 'daily')
    fireEvent.click(within(trendCard()).getByRole('button', { name: EN['inc.trendModeMonthly'] }))
    await waitFor(() => expect(trendCard()).toHaveAttribute('data-mode', 'monthly'))
    expect(localStorage.getItem('sm.ih.trendMode')).toBe('monthly')
    await waitFor(() => expect(monthlyCalls()).toHaveLength(1))
    expect(monthlyCalls()[0][0]).toMatch(/T21:00:00$/)
    expect(monthlyCalls()[0][1]).toBe(istanbulDayToUtcIso(istanbulDayOf(Date.now()), true))
    // 12 aylık çubuk verisi; yalnız bu ayda 3 olay
    const probe = await waitFor(() => {
      const el = trendCard().querySelector('[data-slot="bar-probe"]')
      expect(el?.getAttribute('data-rows')).toBe('12')
      return el
    })
    expect(probe.getAttribute('data-keys').split(',')).toEqual(months())
    expect(probe.getAttribute('data-total')).toBe('3')
    expect(document.querySelector('[data-slot="ih-monthly-summary"]').textContent).not.toBe('—')
    // ekran okuyucu tablosu 12 satır
    expect(document.querySelectorAll('[data-slot="ih-monthly-table"] tbody tr')).toHaveLength(12)

    // Ay seçici → liste o İstanbul ayına süzülür (adres ih_from / ih_to)
    const pick = document.querySelector('[data-slot="ih-month-pick"]')
    const target = months()[10]
    fireEvent.change(pick, { target: { value: target } })
    await waitFor(() => {
      const q = new URLSearchParams(window.location.search)
      expect(q.get('ih_from')).toBe(`${target}-01`)
      expect(q.get('ih_to')?.startsWith(target + '-')).toBe(true)
    })
    expect(document.querySelector('[data-slot="ih-month-selected"]')).not.toBeNull()
    fireEvent.click(screen.getByRole('button', { name: EN['inc.monthClear'] }))
    await waitFor(() => {
      const q = new URLSearchParams(window.location.search)
      expect(q.get('ih_from')).toBeNull()
      expect(q.get('ih_to')).toBeNull()
    })
    expect(document.querySelector('[data-slot="ih-month-selected"]')).toBeNull()
  })

  it('aylık veri okunamazsa "okunamadı" + yeniden dene (asla boş grafik / 0)', async () => {
    localStorage.setItem('sm.ih.trendMode', 'monthly')
    let fail = true
    const base = api.incidents.trends.getMockImplementation()
    api.incidents.trends.mockImplementation((since, until, opts) => {
      if (fail && opts?.view === 'daily' && typeof since === 'string' && since === monthlySince()) {
        return Promise.resolve({ success: false, status: 500, error: 'Sunucu hatası oluştu, birazdan yeniden deneyin.' })
      }
      return base(since, until, opts)
    })
    render(<IncidentHistoryPage />)
    await waitFor(() => expect(document.querySelector('[data-slot="ih-monthly-failed"]')).not.toBeNull())
    expect(trendCard().querySelector('[data-slot="bar-probe"]')).toBeNull()
    expect(document.querySelector('[data-slot="ih-monthly-summary"]').textContent).toBe('—')
    fail = false
    fireEvent.click(within(document.querySelector('[data-slot="ih-monthly-failed"]')).getByRole('button'))
    await waitFor(() => expect(trendCard().querySelector('[data-slot="bar-probe"]')?.getAttribute('data-rows')).toBe('12'))
  })

  it('adresteki ay süzgeci aylık kipte seçili görünür', async () => {
    localStorage.setItem('sm.ih.trendMode', 'monthly')
    const target = months()[11]
    const [y, m] = target.split('-').map(Number)
    const last = new Date(Date.UTC(y, m, 0)).getUTCDate()
    window.history.replaceState({}, '', `/?tab=incident-history&ih_from=${target}-01&ih_to=${target}-${String(last).padStart(2, '0')}`)
    render(<IncidentHistoryPage />)
    await waitFor(() => expect(document.querySelector('[data-slot="ih-month-selected"]')).not.toBeNull())
    expect(document.querySelector('[data-slot="ih-month-pick"]').value).toBe(target)
  })
})

describe('Ana sayfa — açık aksiyon kutucuğu', () => {
  it('eski sunucu (404) → kutucuk çizilmez', async () => {
    render(<IncidentHistoryPage />)
    await waitFor(() => expect(api.incidents.actionsOpenSeries).toHaveBeenCalled())
    await waitFor(() => expect(document.querySelector('[data-slot="oa-tile"]')).toBeNull())
  })

  it('özet + "Analize git" aksiyon görünümüne geçer', async () => {
    api.incidents.actionsOpenSeries.mockResolvedValue({ success: true, data: {
      months: 3, days: ['2026-10-01'], open: [5], open_now: 5, teams: [], close_time: { months: [], overall: {} },
      over: { threshold: 50, count_total: 2, by_directorate: [], items: [], items_total: 0 },
    } })
    api.incidents.actions.mockResolvedValue({ success: true, data: { items: [], total: 0, page: 0, size: 50, totals: { open: 0, overdue: 0, mine: 0 } } })
    render(<IncidentHistoryPage />)
    const tile = await waitFor(() => {
      const el = document.querySelector('[data-slot="oa-tile-line"]')
      expect(el).not.toBeNull()
      return el
    })
    expect(tile.textContent).toContain('5')
    fireEvent.click(document.querySelector('[data-slot="oa-tile-go"]'))
    await waitFor(() => expect(new URLSearchParams(window.location.search).get('ih_view')).toBe('actions'))
    await waitFor(() => expect(document.querySelector('[data-slot="oa-analysis"]')).not.toBeNull())
  })
})
