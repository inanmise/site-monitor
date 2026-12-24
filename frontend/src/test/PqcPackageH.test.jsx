import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { lazy } from 'react'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'
import { pqcOverview, pqcSeries, pqcSimResult } from '../../e2e/support/pqcMocks.js'
import PqcPage from '../components/pqc/PqcPage.jsx'
import PqcSimulateCard from '../components/pqc/PqcSimulateCard.jsx'
import PqcVendorsView from '../components/pqc/vendors/PqcVendorsView.jsx'
import PqcCompatView from '../components/pqc/compat/PqcCompatView.jsx'
import PqcBulkView from '../components/pqc/bulk/PqcBulkView.jsx'
import PqcWatchView from '../components/pqc/bulk/PqcWatchView.jsx'
import { TrendCard } from '../components/pqc/PqcExtras.jsx'
import LazySection from '../components/ui/LazySection.jsx'

/**
 * Kuantum Geçişi paket H (2026-12-24) — sayfa düzeltmelerinin bileşen davranışı: kapsam değişimi başarısız olunca anahtar
 * ve önceki veri korunur (görünüm sessizce kaybolmaz), takım listesi sayfalanır, bilinmeyen neden ham anahtar basmaz,
 * tedarikçi görünümü kapsam hatasında önceki satırları korur, envanter etkisi 403'te "erişim yok", toplu tarama sürmekte
 * olan taramayı yeniden bağlar, tedarikçi sunucusu taraması vekil seçimini taşır, simülasyon seçimleri yenilenen veriyle
 * uzlaşır, eğilim grafiği açıklama + ekran okuyucu tablosu taşır, tembel görünüm kendi yedeğini gösterir.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({
    pqc: {
      overview: vi.fn(), series: vi.fn(), simulate: vi.fn(), vendorList: vi.fn(), vendorSave: vi.fn(),
      bulkList: vi.fn(), bulkGet: vi.fn(), bulkStart: vi.fn(), bulkCancel: vi.fn(), watchList: vi.fn(),
    },
    admin: { getTeams: vi.fn(), addInventory: vi.fn() },
  }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'

const lv = (o) => ({ CRITICAL: 0, RISK: 0, PARTIAL: 0, READY: 0, UNKNOWN: 0, NOT_APPLICABLE: 0, ...o })

beforeEach(() => {
  for (const f of Object.values(api.pqc)) f.mockReset?.()
  api.admin.getTeams.mockReset()
  api.admin.getTeams.mockResolvedValue({ success: true, data: [] })
  api.pqc.series.mockResolvedValue({ success: true, data: pqcSeries(30) })
})

describe('PqcPage — kapsam hatası', () => {
  it('tüm takımlar okunamazsa anahtar görünür kalır, önceki veri gösterilir ve bant ne olduğunu söyler; yeniden dene', async () => {
    api.pqc.overview.mockResolvedValueOnce({ success: true, data: pqcOverview() })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    api.pqc.overview.mockResolvedValueOnce({ success: false, status: 500 })
    const sw = document.querySelector('[data-slot="team-scope-switch"]')
    fireEvent.click(within(sw).getByRole('button', { name: /All teams/ }))
    const band = await waitFor(() => {
      const b = document.querySelector('[data-slot="pqp-scope-failed"]')
      expect(b).not.toBeNull()
      return b
    })
    expect(band).toHaveTextContent("The requested view (All teams) couldn't be read; the numbers shown are from the previous view (My teams).")
    expect(screen.getByText('94 days left')).toBeInTheDocument()
    expect(document.querySelector('[data-slot="pqp-page"]')).toHaveAttribute('data-scope', 'mine')
    const sw2 = document.querySelector('[data-slot="team-scope-switch"]')
    expect(sw2).not.toBeNull()
    expect(within(sw2).getByRole('button', { name: /My teams/ })).toHaveAttribute('aria-pressed', 'true')

    api.pqc.overview.mockResolvedValueOnce({ success: true, data: pqcOverview({ scope: 'all', days_left: 93 }) })
    fireEvent.click(document.querySelector('[data-slot="pqp-problem-retry"]'))
    await screen.findByText('93 days left')
    expect(api.pqc.overview).toHaveBeenLastCalledWith({ scope: 'all', fresh: true }, expect.anything())
    expect(document.querySelector('[data-slot="pqp-scope-failed"]')).toBeNull()
    expect(document.querySelector('[data-slot="pqp-page"]')).toHaveAttribute('data-scope', 'all')
  })

  it('takım listesi 25 satırdan uzunsa sayfalanır; bilinmeyen neden kodu ham anahtar değil tek genel cümle', async () => {
    const teams = Array.from({ length: 30 }, (_, i) => ({ team_id: 100 + i, team_name: `Takım ${i}`, total: 1,
      levels: lv({ RISK: 1 }) }))
    const base = pqcOverview()
    api.pqc.overview.mockResolvedValue({ success: true, data: { ...base, by_team: teams,
      top: [{ ...base.top[1], reasons: ['NO_TLS13', 'FUTURE_REASON_X'] }] } })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqp-team"]')).toHaveLength(25))
    const teamsCard = document.querySelector('[data-slot="pqp-teams"]')
    expect(teamsCard.querySelector('[data-slot="pagination-bar"]')).not.toBeNull()
    const why = document.querySelector('[data-slot="pqp-action-reasons"]').textContent
    expect(why).not.toContain('FUTURE_REASON_X')
    expect(why).not.toContain('pqc.reason')
    expect(why).toContain('A reason this version does not recognise')
  })

  it('kutucuk yüzdesi yerel biçimde ve erişilebilir adda', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview() })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    const tile = document.querySelector('[data-slot="pqp-tile"][data-level="RISK"]')
    expect(tile.querySelector('[data-slot="pqp-tile-pct"]')).toHaveTextContent('28.5%')
    expect(tile.getAttribute('aria-label')).toMatch(/12 certificates \(28\.5%\)/)
  })
})

describe('PqcSimulateCard — seçim uzlaştırma', () => {
  it('yenilenen veride olmayan CA / kayıt seçimi düşer; istek eski kapsamı göndermez', async () => {
    const d1 = pqcOverview()
    api.pqc.simulate.mockResolvedValue({ success: false, status: 500 })
    const { rerender } = render(<PqcSimulateCard data={d1} scope="mine" lang="en" />)
    const caSel = document.querySelector('[data-slot="pqp-sim-ca"]')
    fireEvent.change(caSel, { target: { value: d1.by_ca[1].name } })
    expect(caSel).toHaveValue(d1.by_ca[1].name)
    const d2 = { ...d1, by_ca: [{ name: 'CN=Yeni CA', count: 4 }] }
    rerender(<PqcSimulateCard data={d2} scope="mine" lang="en" />)
    expect(document.querySelector('[data-slot="pqp-sim-ca"]')).toHaveValue('CN=Yeni CA')
    fireEvent.click(document.querySelector('[data-slot="pqp-sim-run"]'))
    await waitFor(() => expect(api.pqc.simulate).toHaveBeenCalled())
    expect(api.pqc.simulate.mock.calls[0][0]).toMatchObject({ scope: 'mine', ca: 'CN=Yeni CA' })
  })

  it('uzlaştırma seçimi değiştirirse eski sonuç temizlenir (etiketsiz kalmaz); seçim aynıysa sonuç durur', async () => {
    const d1 = pqcOverview()
    api.pqc.simulate.mockResolvedValue({ success: true, data: pqcSimResult() })
    const { rerender } = render(<PqcSimulateCard data={d1} scope="mine" lang="en" />)
    fireEvent.click(document.querySelector('[data-slot="pqp-sim-run"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-sim"]')).toHaveAttribute('data-state', 'ok'))
    expect(document.querySelector('[data-slot="pqp-sim-result"]')).not.toBeNull()
    // aynı CA'lar yeni nesnede: seçim değişmez → sonuç kalır
    rerender(<PqcSimulateCard data={{ ...d1, by_ca: [...d1.by_ca] }} scope="mine" lang="en" />)
    expect(document.querySelector('[data-slot="pqp-sim-result"]')).not.toBeNull()
    // seçili CA yeni listede yok → seçim düşer, sonuç temizlenir
    rerender(<PqcSimulateCard data={{ ...d1, by_ca: [{ name: 'CN=Yeni CA', count: 4 }] }} scope="mine" lang="en" />)
    expect(document.querySelector('[data-slot="pqp-sim"]')).toHaveAttribute('data-state', 'idle')
    expect(document.querySelector('[data-slot="pqp-sim-result"]')).toBeNull()
  })

  it('süren istek uzlaştırmadan sonra dönerse yanıtı yok sayılır', async () => {
    const d1 = pqcOverview()
    let resolve
    api.pqc.simulate.mockImplementation(() => new Promise((r) => { resolve = r }))
    const { rerender } = render(<PqcSimulateCard data={d1} scope="mine" lang="en" />)
    fireEvent.click(document.querySelector('[data-slot="pqp-sim-run"]'))
    await waitFor(() => expect(api.pqc.simulate).toHaveBeenCalledTimes(1))
    expect(document.querySelector('[data-slot="pqp-sim"]')).toHaveAttribute('data-state', 'running')
    rerender(<PqcSimulateCard data={{ ...d1, by_ca: [{ name: 'CN=Yeni CA', count: 4 }] }} scope="mine" lang="en" />)
    expect(document.querySelector('[data-slot="pqp-sim"]')).toHaveAttribute('data-state', 'idle')
    resolve({ success: true, data: pqcSimResult() })
    await new Promise((r) => setTimeout(r, 20))
    expect(document.querySelector('[data-slot="pqp-sim"]')).toHaveAttribute('data-state', 'idle')
    expect(document.querySelector('[data-slot="pqp-sim-result"]')).toBeNull()
  })

  it('CA ile süren istek varken tür değişirse geç yanıt gösterilmez ve istek iptal edilir', async () => {
    const d1 = pqcOverview()
    let resolve
    let signal
    api.pqc.simulate.mockImplementation((_p, opts) => { signal = opts?.signal; return new Promise((r) => { resolve = r }) })
    render(<PqcSimulateCard data={d1} scope="mine" lang="en" />)
    fireEvent.click(document.querySelector('[data-slot="pqp-sim-run"]'))
    await waitFor(() => expect(api.pqc.simulate).toHaveBeenCalledTimes(1))
    expect(document.querySelector('[data-slot="pqp-sim"]')).toHaveAttribute('data-state', 'running')
    fireEvent.click(within(document.querySelector('[data-slot="pqp-sim-kind"]')).getByRole('button', { name: /team/i }))
    expect(document.querySelector('[data-slot="pqp-sim"]')).toHaveAttribute('data-state', 'idle')
    expect(signal?.aborted).toBe(true)
    resolve({ success: true, data: pqcSimResult() })
    await new Promise((r) => setTimeout(r, 20))
    expect(document.querySelector('[data-slot="pqp-sim"]')).toHaveAttribute('data-state', 'idle')
    expect(document.querySelector('[data-slot="pqp-sim-result"]')).toBeNull()
  })

  it('sonuç gösterilirken CA, hedef ya da süren istekte CA değişirse sonuç temizlenir / geç yanıt yok sayılır', async () => {
    const d1 = pqcOverview()
    api.pqc.simulate.mockResolvedValue({ success: true, data: pqcSimResult() })
    render(<PqcSimulateCard data={d1} scope="mine" lang="en" />)
    const run = () => fireEvent.click(document.querySelector('[data-slot="pqp-sim-run"]'))
    const stateOf = () => document.querySelector('[data-slot="pqp-sim"]').getAttribute('data-state')
    run()
    await waitFor(() => expect(stateOf()).toBe('ok'))
    fireEvent.change(document.querySelector('[data-slot="pqp-sim-ca"]'), { target: { value: d1.by_ca[1].name } })
    expect(stateOf()).toBe('idle')
    expect(document.querySelector('[data-slot="pqp-sim-result"]')).toBeNull()

    run()
    await waitFor(() => expect(stateOf()).toBe('ok'))
    const targetCtl = document.querySelector('[data-slot="pqp-sim-target"]').previousElementSibling
    const other = within(targetCtl).getAllByRole('button').find((b) => b.getAttribute('aria-pressed') !== 'true')
    fireEvent.click(other)
    expect(stateOf()).toBe('idle')
    expect(document.querySelector('[data-slot="pqp-sim-result"]')).toBeNull()

    let resolve
    api.pqc.simulate.mockImplementation(() => new Promise((r) => { resolve = r }))
    run()
    await waitFor(() => expect(stateOf()).toBe('running'))
    fireEvent.change(document.querySelector('[data-slot="pqp-sim-ca"]'), { target: { value: d1.by_ca[0].name } })
    expect(stateOf()).toBe('idle')
    resolve({ success: true, data: pqcSimResult() })
    await new Promise((r) => setTimeout(r, 20))
    expect(stateOf()).toBe('idle')
    expect(document.querySelector('[data-slot="pqp-sim-result"]')).toBeNull()
  })
})

describe('PqcVendorsView — kapsam hatası', () => {
  const item = { inventory_id: 1, domain: 'odeme.tedarikci.example', port: 443, level: 'CRITICAL', reasons: ['CHROME_P256_CA'],
    active_issue: true, can_edit: true, team_name: 'Ödeme', team_id: 7, request: null }
  it('tüm takımlar okunamazsa önceki satırlar ve anahtar kalır; yeniden deneme tek istek atar', async () => {
    api.pqc.vendorList.mockResolvedValueOnce({ success: true, data: { items: [item], today: '2026-12-12', scope: 'mine', visible_to_all: true } })
    render(<PqcVendorsView />)
    await screen.findByText('odeme.tedarikci.example')
    api.pqc.vendorList.mockResolvedValueOnce({ success: false, status: 500 })
    fireEvent.click(within(document.querySelector('[data-slot="team-scope-switch"]')).getByRole('button', { name: /All teams/ }))
    await waitFor(() => expect(document.querySelector('[data-slot="pqv-scope-failed"]')).not.toBeNull())
    expect(screen.getByText('odeme.tedarikci.example')).toBeInTheDocument()
    expect(api.pqc.vendorList).toHaveBeenCalledTimes(2)
    api.pqc.vendorList.mockResolvedValueOnce({ success: true, data: { items: [], today: '2026-12-12', scope: 'all', visible_to_all: true } })
    fireEvent.click(document.querySelector('[data-slot="pqv-problem-retry"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="pqv-scope-failed"]')).toBeNull())
    expect(api.pqc.vendorList).toHaveBeenCalledTimes(3)
    expect(api.pqc.vendorList.mock.calls[2][0]).toEqual({ scope: 'all' })
  })

  it('sunucu kapsamı düşürünce (scope=mine döner) ikinci istek atılmaz', async () => {
    api.pqc.vendorList.mockResolvedValue({ success: true, data: { items: [item], today: '2026-12-12', scope: 'mine', visible_to_all: false } })
    render(<PqcVendorsView />)
    await screen.findByText('odeme.tedarikci.example')
    await new Promise((r) => setTimeout(r, 30))
    expect(api.pqc.vendorList).toHaveBeenCalledTimes(1)
  })
})

describe('PqcCompatView — envanter etkisi durumları', () => {
  it('403 → erişim yok (hata değil); 404 → bu sürümde yok', async () => {
    api.pqc.overview.mockResolvedValueOnce({ success: false, status: 403, code: 'FORBIDDEN' })
    const { unmount } = render(<PqcCompatView />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqcc-impact-forbidden"]')).not.toBeNull())
    expect(screen.queryByText(/could not be read/)).toBeNull()
    unmount()
    api.pqc.overview.mockResolvedValueOnce({ success: false, status: 404, code: 'NOT_FOUND' })
    render(<PqcCompatView />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqcc-impact-unsupported"]')).not.toBeNull())
    expect(api.pqc.overview).toHaveBeenLastCalledWith({ scope: 'mine' }, expect.objectContaining({ signal: expect.anything() }))
  })
})

describe('PqcBulkView — sürmekte olan tarama ve ön doldurma', () => {
  const LIMITS = { max_hosts: 200, per_hour: 10, deadline_seconds: 900, host_cap_seconds: 90, keep_days: 30, watch_max_per_team: 200 }
  it('sayfa açılınca kişinin koşan taraması yeniden bağlanır (ilerleme görünür)', async () => {
    api.pqc.bulkList.mockResolvedValue({ success: true, data: { scans: [{ id: 12, status: 'RUNNING', total: 3, done: 1,
      created_at: '2026-12-24T09:00:00Z', heartbeat_age_ms: 100 }], limits: LIMITS, can_start: true } })
    api.pqc.bulkGet.mockResolvedValue({ success: true, data: { scan: { id: 12, status: 'RUNNING', total: 3, done: 1, heartbeat_age_ms: 100 },
      results: [], last_id: 0, complete: false, not_scanned: [] } })
    render(<PqcBulkView />)
    await waitFor(() => expect(api.pqc.bulkGet).toHaveBeenCalled())
    expect(api.pqc.bulkGet.mock.calls[0][0]).toBe(12)
    await waitFor(() => expect(document.querySelector('[data-slot="pqb-progress"]')).not.toBeNull())
  })

  it('karışık vekil seçimli ön doldurma: kutu işaretsiz + not; kutuya dokununca not gider', async () => {
    api.pqc.bulkList.mockResolvedValue({ success: true, data: { scans: [], limits: LIMITS, can_start: true } })
    const used = vi.fn()
    render(<PqcBulkView prefill={{ text: 'a.example\nb.example', useProxy: false, mixed: true, proxied: 1, total: 2 }} onPrefillUsed={used} />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqb-prefill-mixed"]')).not.toBeNull())
    expect(document.querySelector('[data-slot="pqb-prefill-mixed"]')).toHaveTextContent('1 of the 2 selected servers')
    expect(used).toHaveBeenCalled()
    const box = document.querySelector('[data-slot="pqb-proxy"]')
    expect(box).toHaveAttribute('aria-checked', 'false')
    fireEvent.click(box)
    expect(document.querySelector('[data-slot="pqb-prefill-mixed"]')).toBeNull()
  })
})

describe('PqcWatchView — tümünü ölç', () => {
  it('satırların vekil seçimini taşır', async () => {
    api.pqc.watchList.mockResolvedValue({ success: true, data: { today: '2026-12-11', history_days: 30, max_per_team: 200,
      can_edit: true, write_team_ids: [3], teams: [{ id: 3, name: 'Takım A' }], hosts: [
        { id: 1, team_id: 3, team_name: 'Takım A', host: 'a.partner.example', port: 443, use_proxy: true, can_edit: true, history: [] },
        { id: 2, team_id: 3, team_name: 'Takım A', host: 'b.partner.example', port: 8443, use_proxy: true, can_edit: true,
          history: [{ day: '2026-12-11', status: 'SCANNING', level: null }] },
      ] } })
    const onScanNow = vi.fn()
    render(<PqcWatchView onScanNow={onScanNow} />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="pqw-row"]')).toHaveLength(2))
    const cell = document.querySelectorAll('[data-slot="pqw-row"]')[1].querySelector('[data-day="2026-12-11"]')
    expect(cell).toHaveAttribute('data-kind', 'running')
    fireEvent.click(document.querySelector('[data-slot="pqw-scan-all"]'))
    expect(onScanNow).toHaveBeenCalledWith({ text: 'a.partner.example\nb.partner.example:8443', useProxy: true, mixed: false, proxied: 2, total: 2 })
  })
})

describe('TrendCard — erişilebilir grafik', () => {
  it('açıklama, yerel gün etiketli ekran okuyucu tablosu ve kart içi kapsayıcı', async () => {
    render(<TrendCard scope="mine" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-trend"]')).toHaveAttribute('data-state', 'ok'))
    const card = document.querySelector('[data-slot="pqp-trend"]')
    expect(card.className).toMatch(/@container\/pqtr/)
    const table = document.querySelector('[data-slot="pqp-trend-table"] table')
    expect(table).not.toBeNull()
    expect(table.querySelectorAll('tbody tr').length).toBeLessThanOrEqual(12)
    expect(table.querySelector('tbody tr td').textContent).toMatch(/^\d{1,2} [A-Z][a-z]{2} 2026$/)
    const heads = within(table).getAllByRole('columnheader').map((th) => th.textContent)
    expect(heads).toHaveLength(6)
    expect(heads[0]).toBe('Day')
  })
})

describe('LazySection — yedek', () => {
  let spy
  beforeEach(() => { spy = vi.spyOn(console, 'error').mockImplementation(() => {}) })
  afterEach(() => spy.mockRestore())
  it('verilen yedeği gösterir (iskelet yerine)', () => {
    const Never = lazy(() => new Promise(() => {}))
    render(<LazySection sectionKey="x" fallback={<p data-testid="own-fallback">bekleniyor</p>}><Never /></LazySection>)
    expect(screen.getByTestId('own-fallback')).toBeInTheDocument()
    expect(document.querySelector('[data-slot="lazy-section-loading"]')).toBeNull()
  })
})
