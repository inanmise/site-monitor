import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within, act } from './test-utils.jsx'
import { EN } from '../i18n/en.js'

/**
 * Açık aksiyon maddeleri analizi bölümü + ana sayfa giriş kutucuğu (2026-12-24, "Olay geçmişi görünürlük").
 * Sunucu `GET /api/incidents/actions/open-series` (IncidentActionOpenSeriesService) gerçek yanıt biçimiyle.
 * Kilitlenen: durumlar (yükleniyor · okunamadı + yeniden dene · 404/405 bu sürüm gösteremiyor · 403 yetki yok), süzgeçler
 * isteğe gider ve adrese yazılır, tazeleme düşerse eldeki veri kalır, bilinmeyen "—", uzun müdürlük / takım adı sarar,
 * "Müdürlüğü belirsiz", olay bağlantısı ayrıntıyı açar, kap darsa kart düzeni.
 */
const { apiMock, width } = vi.hoisted(() => ({ apiMock: { incidents: { actionsOpenSeries: null } }, width: { v: 0 } }))
vi.mock('../api/client', () => ({ api: apiMock, formatDate: (s) => s ?? '' }))
vi.mock('../hooks/useElementWidth.js', () => ({
  useElementWidth: () => [() => {}, width.v],
  useElementWidthState: () => [width.v, () => {}],
}))

import OpenActionsAnalysis, { OpenActionsTile } from '../components/incidenthistory/postmortem/OpenActionsAnalysis.jsx'

const LONG_DIR = 'Dijital Kanallar ve Mobil Bankacılık Uygulama Geliştirme Müdürlüğü (Teknoloji / Kanal Yönetimi Direktörlüğü)'
const LONG_TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Kanal Yönetimi)'

const body = (over = {}) => ({
  months: 6, from: '2026-10-01', to: '2026-10-03', days: ['2026-10-01', '2026-10-02', '2026-10-03'],
  open: [4, 5, 6], open_now: 6,
  teams: [
    { key: '7', team_id: 7, team_name: LONG_TEAM, open: [3, 3, 4], open_now: 4 },
    { key: 'none', team_id: null, team_name: null, open: [1, 2, 2], open_now: 2 },
  ],
  teams_total: 2, teams_folded: 0,
  close_time: {
    months: [{ month: '2026-08', resolved: 0, mean_days: null, median_days: null }, { month: '2026-09', resolved: 3, mean_days: 12.345, median_days: 10 }],
    overall: { resolved: 3, mean_days: 12.3, median_days: 10 }, teams: [], teams_total: 0, unknown_duration: 0,
  },
  over: {
    threshold: 50, count_total: 2,
    by_directorate: [
      { key: '11', name: LONG_DIR, count: 1, mean_age_days: 90, max_age_days: 90, teams: ['Dijital'], teams_total: 1 },
      { key: 'unknown', name: null, count: 1, mean_age_days: 55, max_age_days: 55, teams: [], teams_total: 0 },
    ],
    items: [
      { action_id: 1, title: 'Sertifika yenileme süreci', status: 'OPEN', due_date: '2026-09-01', overdue: true, age_days: 90, incident_id: 42, incident_title: 'Kesinti', incident_occurred_at: '2026-06-30T08:00:00Z', team_id: 7, team_name: LONG_TEAM, directorate_key: '11', directorate_name: LONG_DIR },
      { action_id: 2, title: 'İzleme ekle', status: 'IN_PROGRESS', overdue: false, age_days: 55, team_id: null, team_name: null, directorate_key: 'unknown', directorate_name: null },
    ],
    items_total: 2, truncated: false,
  },
  rows_read: 120, capped: false, estimated_end: 0, undated: 0,
  ...over,
})

const ok = (over) => Promise.resolve({ success: true, data: body(over) })
const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const stateOf = () => slot('oa-analysis')?.getAttribute('data-state')

beforeEach(() => {
  width.v = 0
  localStorage.setItem('site-monitor-lang', 'en')
  window.history.replaceState({}, '', '/?tab=incident-history&ih_view=actions')
  apiMock.incidents.actionsOpenSeries = vi.fn(() => ok())
})
afterEach(() => {
  window.history.replaceState({}, '', '/')
  localStorage.removeItem('site-monitor-lang')
})

describe('OpenActionsAnalysis — veri', () => {
  it('varsayılan süzgeçle ister (6 ay, tüm takımlar, 50 gün); göstergeler, grafik tabloları ve liste çizilir', async () => {
    const onOpen = vi.fn()
    render(<OpenActionsAnalysis teams={[{ id: 7, name: LONG_TEAM }]} onOpenIncident={onOpen} />)
    await waitFor(() => expect(stateOf()).toBe('ok'))
    const fn = apiMock.incidents.actionsOpenSeries
    expect(fn).toHaveBeenCalledTimes(1)
    const [params, opts] = fn.mock.calls[0]
    expect(params).toEqual({ months: 6, team: 'all', days_over: 50, fresh: false })
    expect(opts.timeoutMs).toBeGreaterThan(0)
    expect(opts.signal).toBeDefined()

    const kpis = [...document.querySelectorAll('[data-slot="oa-kpi"]')]
    expect(kpis.map((k) => k.getAttribute('data-kind'))).toEqual(['open', 'over', 'mean', 'median'])
    expect(kpis[0].textContent).toContain('6')
    expect(kpis[1].textContent).toContain('2')
    // Grafiklerin ekran okuyucu tabloları
    expect(slot('oa-chart-open-table')).not.toBeNull()
    expect(slot('oa-chart-close-table')).not.toBeNull()
    expect(slot('oa-chart-dir-table')).not.toBeNull()
    // Uzun müdürlük adı kırpılmadan; müdürlüğü belirsiz satır
    const rows = [...document.querySelectorAll('[data-slot="oa-dir-row"]')]
    expect(rows).toHaveLength(2)
    expect(rows[0].textContent).toContain(LONG_DIR)
    expect(rows[1].getAttribute('data-unknown')).toBe('true')
    expect(rows[1].textContent).toContain(EN['oa.dirUnknown'])
    // Liste: kap ölçülemedi (jsdom 0) → tablo; gecikmiş rozeti; olay bağlantısı ayrıntıyı açar
    expect(slot('oa-over-list').getAttribute('data-layout')).toBe('table')
    const listRows = [...document.querySelectorAll('[data-slot="oa-over-row"]')]
    expect(listRows).toHaveLength(2)
    expect(listRows[0].textContent).toContain(LONG_TEAM)
    expect(listRows[0].querySelector('[data-slot="oa-overdue"]')).not.toBeNull()
    expect(listRows[1].querySelector('[data-slot="oa-overdue"]')).toBeNull()
    expect(listRows[1].textContent).toContain(EN['oa.dirUnknown'])
    fireEvent.click(within(listRows[0]).getByRole('button', { name: /Kesinti/ }))
    expect(onOpen).toHaveBeenCalledWith(42)
    // Bölüm ve kart kırpma sınıfı taşımaz
    expect(slot('oa-analysis').innerHTML).not.toMatch(/\btruncate\b/)
  })

  it('bilinmeyen kapanma süresi "—" (asla 0); dar kapta kart düzeni', async () => {
    width.v = 400
    apiMock.incidents.actionsOpenSeries = vi.fn(() => ok({
      close_time: { months: [], overall: { resolved: 0, mean_days: null, median_days: null }, teams: [], teams_total: 0, unknown_duration: 0 },
    }))
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('ok'))
    const mean = document.querySelector('[data-slot="oa-kpi"][data-kind="mean"]')
    expect(mean.textContent).toContain('—')
    expect(mean.textContent).not.toMatch(/\b0\b/)
    expect(slot('oa-over-list').getAttribute('data-layout')).toBe('cards')
    expect(document.querySelectorAll('[data-slot="oa-over-card"]')).toHaveLength(2)
  })

  it('eşik ve dönem değişimi yeni istek atar ve adrese yazılır; kapsam takıma süzer', async () => {
    render(<OpenActionsAnalysis teams={[{ id: 7, name: LONG_TEAM }]} />)
    await waitFor(() => expect(stateOf()).toBe('ok'))
    const fn = apiMock.incidents.actionsOpenSeries
    fireEvent.click(screen.getByRole('button', { name: EN['oa.thresholdN'].replace('{0}', '90') }))
    await waitFor(() => expect(fn.mock.calls.at(-1)[0]).toMatchObject({ days_over: 90 }))
    fireEvent.click(screen.getByRole('button', { name: EN['oa.monthsN'].replace('{0}', '12') }))
    await waitFor(() => expect(fn.mock.calls.at(-1)[0]).toMatchObject({ months: 12, days_over: 90 }))
    fireEvent.change(slot('oa-scope'), { target: { value: '7' } })
    await waitFor(() => expect(fn.mock.calls.at(-1)[0]).toMatchObject({ team: '7' }))
    await waitFor(() => {
      const q = new URLSearchParams(window.location.search)
      expect(q.get('ih_oad')).toBe('90')
      expect(q.get('ih_oam')).toBe('12')
      expect(q.get('ih_oat')).toBe('7')
    })
  })

  it('adresteki süzgeçle açılır', async () => {
    window.history.replaceState({}, '', '/?tab=incident-history&ih_view=actions&ih_oam=3&ih_oad=30&ih_oat=none')
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('ok'))
    expect(apiMock.incidents.actionsOpenSeries.mock.calls[0][0]).toMatchObject({ months: 3, days_over: 30, team: 'none' })
  })
})

describe('OpenActionsAnalysis — inceleme düzeltmeleri (2026-12-24)', () => {
  const withScope = (scope, ui) => {
    const Ctx = globalThis.__smPermissionsCtx
    return <Ctx.Provider value={{ perms: {}, scope }}>{ui}</Ctx.Provider>
  }
  const options = () => [...slot('oa-scope').querySelectorAll('option')].map((o) => o.value)

  it('kapsamlı kullanıcı "Takımsız" seçeneğini görmez (sunucu takımsız kaydı ona göstermez)', async () => {
    render(withScope({ monitoring_all: false, global_viewer: false }, <OpenActionsAnalysis teams={[{ id: 7, name: LONG_TEAM }]} />))
    await waitFor(() => expect(stateOf()).toBe('ok'))
    expect(options()).toEqual(['all', '7'])
  })

  it('kurum genelini gören, global görüntüleyici ve kapsamı bilinmeyen oturum "Takımsız"ı görür', async () => {
    const { unmount } = render(withScope({ monitoring_all: true }, <OpenActionsAnalysis teams={[]} />))
    await waitFor(() => expect(stateOf()).toBe('ok'))
    expect(options()).toContain('none')
    unmount()
    const r2 = render(withScope({ monitoring_all: false, global_viewer: true }, <OpenActionsAnalysis teams={[]} />))
    await waitFor(() => expect(stateOf()).toBe('ok'))
    expect(options()).toContain('none')
    r2.unmount()
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('ok'))
    expect(options()).toContain('none')
  })

  it('adresten "none" gelen kapsamlı kullanıcıda seçenek korunur (değer geçerli kalır)', async () => {
    window.history.replaceState({}, '', '/?tab=incident-history&ih_view=actions&ih_oat=none')
    render(withScope({ monitoring_all: false, global_viewer: false }, <OpenActionsAnalysis teams={[]} />))
    await waitFor(() => expect(stateOf()).toBe('ok'))
    expect(slot('oa-scope').value).toBe('none')
  })

  it('"N günü aşan" göstergesi sunucunun yanıtladığı eşiği yazar', async () => {
    apiMock.incidents.actionsOpenSeries = vi.fn(() => ok({ over: { ...body().over, threshold: 90 } }))
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('ok'))
    const over = document.querySelector('[data-slot="oa-kpi"][data-kind="over"]')
    expect(over.textContent).toContain(EN['oa.kpiOver'].replace('{0}', '90'))
  })

  it('takım adları okunamadı notu "Adı okunamayan takım" der, kimlik demez', async () => {
    apiMock.incidents.actionsOpenSeries = vi.fn(() => ok({ team_names_unreadable: true }))
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('ok'))
    expect(EN['oa.teamNamesUnreadable']).toContain(EN['oa.teamUnnamed'])
    expect(slot('oa-analysis').textContent).toContain(EN['oa.teamNamesUnreadable'])
  })
})

describe('OpenActionsAnalysis — durumlar', () => {
  it('yükleniyor: iskelet ve sr durum metni', async () => {
    let resolve
    apiMock.incidents.actionsOpenSeries = vi.fn(() => new Promise((r) => { resolve = r }))
    render(<OpenActionsAnalysis teams={[]} />)
    expect(stateOf()).toBe('loading')
    expect(slot('oa-loading')).not.toBeNull()
    await waitFor(() => expect(typeof resolve).toBe('function'))
    expect(stateOf()).toBe('loading')
    await act(async () => { resolve({ success: true, data: body() }) })
    await waitFor(() => expect(stateOf()).toBe('ok'))
  })

  it('okunamadı → tehlike bloğu + yeniden dene (fresh ile tekrar ister)', async () => {
    apiMock.incidents.actionsOpenSeries = vi.fn(() => Promise.resolve({ success: false, status: 500, error: 'Sunucu hatası oluştu, birazdan yeniden deneyin.' }))
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('failed'))
    expect(screen.getByRole('alert').textContent).toContain('Sunucu hatası oluştu')
    // Göstergeler 0 olarak çizilmez
    expect(slot('oa-kpis')).toBeNull()
    apiMock.incidents.actionsOpenSeries.mockImplementation(() => ok())
    fireEvent.click(slot('oa-retry'))
    await waitFor(() => expect(stateOf()).toBe('ok'))
    expect(apiMock.incidents.actionsOpenSeries.mock.calls.at(-1)[0].fresh).toBe(true)
  })

  it('tanınmayan başarılı gövde de "okunamadı" (asla boş grafik)', async () => {
    apiMock.incidents.actionsOpenSeries = vi.fn(() => Promise.resolve({ success: true, data: [] }))
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('failed'))
  })

  it.each([404, 405])('%i → bu sürüm gösteremiyor', async (status) => {
    apiMock.incidents.actionsOpenSeries = vi.fn(() => Promise.resolve({ success: false, status, code: 'NOT_FOUND' }))
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('unsupported'))
    expect(slot('oa-analysis').textContent).toContain(EN['oa.unsupported'])
    expect(slot('oa-retry')).toBeNull()
  })

  it('eski pod: 400 INVALID_PARAMETER da bu sürüm gösteremiyor', async () => {
    apiMock.incidents.actionsOpenSeries = vi.fn(() => Promise.resolve({ success: false, status: 400, code: 'INVALID_PARAMETER' }))
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('unsupported'))
  })

  it('403 → yetki yok', async () => {
    apiMock.incidents.actionsOpenSeries = vi.fn(() => Promise.resolve({ success: false, status: 403, code: 'FORBIDDEN' }))
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('forbidden'))
    expect(slot('oa-analysis').textContent).toContain(EN['oa.forbidden'])
  })

  it('tazeleme düşerse eldeki sayılar kalır, üstte okunamadı şeridi', async () => {
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(stateOf()).toBe('ok'))
    apiMock.incidents.actionsOpenSeries.mockImplementation(() => Promise.reject(new Error('Ağ bağlantısı kesildi, yeniden deneyin.')))
    fireEvent.click(slot('oa-refresh'))
    await waitFor(() => expect(slot('oa-refresh-failed')).not.toBeNull())
    expect(stateOf()).toBe('ok')
    expect(slot('oa-kpis')).not.toBeNull()
  })

  it('geç gelen eski yanıt yeni süzgecin sonucunu ezmez', async () => {
    const pending = []
    apiMock.incidents.actionsOpenSeries = vi.fn((params) => new Promise((r) => pending.push({ params, r })))
    render(<OpenActionsAnalysis teams={[]} />)
    await waitFor(() => expect(pending).toHaveLength(1))
    fireEvent.click(screen.getByRole('button', { name: EN['oa.thresholdN'].replace('{0}', '30') }))
    await waitFor(() => expect(pending).toHaveLength(2))
    // Yeni süzgecin yanıtı önce, eskisi sonra gelir
    await act(async () => { pending[1].r({ success: true, data: body({ open_now: 9, over: { ...body().over, threshold: 30 } }) }) })
    await act(async () => { pending[0].r({ success: true, data: body({ open_now: 1 }) }) })
    await waitFor(() => expect(stateOf()).toBe('ok'))
    expect(document.querySelector('[data-slot="oa-kpi"][data-kind="open"]').textContent).toContain('9')
  })
})

describe('OpenActionsTile', () => {
  it('özet satırı + "Analize git"', async () => {
    const onGo = vi.fn()
    render(<OpenActionsTile onGo={onGo} />)
    await waitFor(() => expect(slot('oa-tile-line')).not.toBeNull())
    expect(apiMock.incidents.actionsOpenSeries.mock.calls[0][0]).toMatchObject({ months: 3, team: 'all', days_over: 50 })
    expect(slot('oa-tile-line').textContent).toBe(EN['oa.tile.line'].replace('{0}', '6').replace('{1}', '50').replace('{2}', '2'))
    fireEvent.click(slot('oa-tile-go'))
    expect(onGo).toHaveBeenCalledTimes(1)
  })

  it('okunamadı → kısa not + yeniden dene', async () => {
    apiMock.incidents.actionsOpenSeries = vi.fn(() => Promise.resolve({ success: false, status: 503 }))
    render(<OpenActionsTile onGo={() => {}} />)
    await waitFor(() => expect(slot('oa-tile-retry')).not.toBeNull())
    expect(slot('oa-tile').textContent).toContain(EN['oa.tile.unread'])
    expect(slot('oa-tile-line')).toBeNull()
  })

  it.each([403, 404, 405])('%i → hiç çizilmez', async (status) => {
    apiMock.incidents.actionsOpenSeries = vi.fn(() => Promise.resolve({ success: false, status }))
    render(<OpenActionsTile onGo={() => {}} />)
    await waitFor(() => expect(apiMock.incidents.actionsOpenSeries).toHaveBeenCalled())
    await waitFor(() => expect(slot('oa-tile')).toBeNull())
  })
})
