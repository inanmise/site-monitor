import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'
import { pqcOverview, pqcOverviewF2, pqcSeries } from '../../e2e/support/pqcMocks.js'
import PqcPage from '../components/pqc/PqcPage.jsx'
import { TrendCard } from '../components/pqc/PqcExtras.jsx'
import {
  PaceCard, PriorityBubbleCard, ReasonImpactCard, TeamScoreTrendCard,
} from '../components/pqc/charts/PqcCharts.jsx'
import { dayIndex, dayOfIndex } from '../components/pqc/charts/pqcChartsModel.js'

/**
 * Kuantum Geçişi grafikleri (paket H, 2026-12-24): hız kartı durumları, neden etkisi, öncelik haritası, takım puanı
 * eğilimi (yükleme / okunamadı / sürümde yok / toplanıyor / tamam), takım ısı haritası, kutucuk kıvılcımı + haftalık
 * değişim ve eğilim kartının sayfa okumasını paylaşması. Bilinmeyen hiçbir durumda yeşil ya da 0 değil.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ pqc: { overview: vi.fn(), series: vi.fn(), teamScores: vi.fn() } }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'

const lv = (o) => ({ CRITICAL: 0, RISK: 0, PARTIAL: 0, READY: 0, UNKNOWN: 0, NOT_APPLICABLE: 0, ...o })

/** Günde 1 azalan 98 → 70 kritik, son gün 2027-01-04 (kural gününe 70 gün = 10 hafta) → yetişir. */
function onTrackSeries() {
  const base = dayIndex('2026-12-07')
  const points = Array.from({ length: 29 }, (_, i) => ({ day: dayOfIndex(base + i), ...lv({ CRITICAL: 98 - i }) }))
  return { points, deadline: '2027-03-15', today: '2027-01-04', collecting_since: '2026-12-07', days: 90 }
}

function navEvents() {
  const ev = []
  const h = (e) => ev.push(e.detail)
  window.addEventListener('sm:navigate', h)
  return { ev, off: () => window.removeEventListener('sm:navigate', h) }
}

function teamScoresData(over = {}) {
  return {
    days: 30, today: '2026-12-11', deadline: '2027-03-15', team_target: 90, scope: 'mine', collecting_since: '2026-12-01',
    teams: [
      { team_id: 41, team_name: 'Dijital Kanallar Uygulama Destek Takımı (7/24 Nöbet Grubu)',
        points: [{ day: '2026-12-09', score: 50 }, { day: '2026-12-10', score: null }, { day: '2026-12-11', score: 55 }] },
      { team_id: null, team_name: null, points: [{ day: '2026-12-09', score: 90 }, { day: '2026-12-10', score: 91 }, { day: '2026-12-11', score: 95 }] },
    ],
    teams_total: 3, truncated: true,
    ...over,
  }
}

beforeEach(() => {
  api.pqc.overview.mockReset()
  api.pqc.series.mockReset()
  api.pqc.teamScores.mockReset()
  window.history.replaceState(null, '', '/?tab=quantum')
})

describe('PaceCard', () => {
  it('yükleniyor → iskelet; okunamadı → uyarı + yeniden dene; sürümde yok → nötr not', () => {
    const { rerender } = render(<PaceCard shared={{ state: 'loading' }} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-pace"]')).toHaveAttribute('data-state', 'loading')
    const reload = vi.fn()
    rerender(<PaceCard shared={{ state: 'failed', data: null, reload }} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-pace-failed"]')).toHaveAttribute('role', 'alert')
    fireEvent.click(document.querySelector('[data-slot="pqp-pace-retry"]'))
    expect(reload).toHaveBeenCalledTimes(1)
    rerender(<PaceCard shared={{ state: 'unsupported', data: null }} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-pace-unsupported"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="pqp-pace-badge"]')).toBeNull()
  })

  it('14 günden kısa geçmiş "toplanıyor" der, karar rozeti yok (asla yetişir / yeşil değil)', () => {
    render(<PaceCard shared={{ state: 'ok', data: pqcSeries(5) }} lang="en" />)
    const card = document.querySelector('[data-slot="pqp-pace"]')
    expect(card).toHaveAttribute('data-state', 'collecting')
    expect(document.querySelector('[data-slot="pqp-pace-collecting"]').textContent).toMatch(/at least 14 days/)
    expect(document.querySelector('[data-slot="pqp-pace-badge"]')).toBeNull()
  })

  it('yetişen hız: rozet, gereken / gerçek haftalık hız, sıfır günü cümlesi, grafik + ekran okuyucu tablosu', () => {
    render(<PaceCard shared={{ state: 'ok', data: onTrackSeries() }} lang="en" />)
    const card = document.querySelector('[data-slot="pqp-pace"]')
    expect(card).toHaveAttribute('data-state', 'ok')
    expect(card).toHaveAttribute('data-verdict', 'on_track')
    expect(document.querySelector('[data-slot="pqp-pace-badge"]')).toHaveTextContent('On track at this pace')
    const stat = (k) => document.querySelector(`[data-slot="pqp-pace-stat"][data-key="${k}"] dd`).textContent
    expect(stat('now')).toBe('70')
    expect(stat('required')).toBe('7 / week')
    expect(stat('actual')).toBe('7 / week')
    expect(stat('projected')).toBe('0')
    expect(document.querySelector('[data-slot="pqp-pace-verdict"]').textContent).toMatch(/15 Mar 2027/)
    expect(document.querySelector('[data-slot="pqp-pace-chart"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="pqp-pace-velocity"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="pqp-pace-velocity-flat"]')).toBeNull()   // haftada −7: çubuklar çizilir
    expect(within(document.querySelector('[data-slot="pqp-pace-table"]')).getAllByRole('row').length).toBeGreaterThan(5)
  })

  it('düz seri → yetişmez, kural gününde kalan izdüşüm; kural günü geçmiş → yalnız bilgi cümlesi', () => {
    const { rerender } = render(<PaceCard shared={{ state: 'ok', data: pqcSeries(90) }} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-pace"]')).toHaveAttribute('data-verdict', 'behind')
    expect(document.querySelector('[data-slot="pqp-pace-stat"][data-key="projected"] dd').textContent).toBe('3')
    expect(document.querySelector('[data-slot="pqp-pace-stat"][data-key="actual"] dd').textContent).toBe('0 / week')
    expect(document.querySelector('[data-slot="pqp-pace-velocity-flat"]').textContent).toMatch(/did not change in the last 8 weeks/)
    expect(document.querySelector('[data-slot="pqp-pace-verdict"]').textContent)
      .toMatch(/^At this pace 3 critical certificates remain on the rule date\. Catching up needs a drop of 0\.\d a week\.$/)
    const passed = pqcSeries(20, { today: '2027-04-01', deadline: '2027-03-15' })
    rerender(<PaceCard shared={{ state: 'ok', data: passed }} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-pace"]')).toHaveAttribute('data-state', 'passed')
    expect(document.querySelector('[data-slot="pqp-pace-passed"]')).not.toBeNull()
  })
  it('"şimdi" canlı sayıdır; kritik 0 + ölçülemeyen > 0 nötr (asla yeşil değil), ikisi de 0 → bitti', () => {
    const stat = (k) => document.querySelector(`[data-slot="pqp-pace-stat"][data-key="${k}"] dd`).textContent
    const card = () => document.querySelector('[data-slot="pqp-pace"]')
    const badge = () => document.querySelector('[data-slot="pqp-pace-badge"]')
    const verdict = () => document.querySelector('[data-slot="pqp-pace-verdict"]').textContent
    const { rerender } = render(<PaceCard shared={{ state: 'ok', data: onTrackSeries() }} lang="en" live={{ critical: 0, unknown: 4 }} />)
    expect(card()).toHaveAttribute('data-verdict', 'zero_unknown')
    expect(stat('now')).toBe('0')
    expect(badge()).toHaveTextContent('No critical seen, some unmeasured')
    expect(badge().className).not.toMatch(/success/)
    expect(verdict()).toMatch(/4 records could not be measured/)
    rerender(<PaceCard shared={{ state: 'ok', data: onTrackSeries() }} lang="en" live={{ critical: 0, unknown: 1 }} />)
    expect(verdict()).toMatch(/1 record could not be measured/)
    rerender(<PaceCard shared={{ state: 'ok', data: onTrackSeries() }} lang="en" live={{ critical: 0, unknown: null }} />)
    expect(card()).toHaveAttribute('data-verdict', 'zero_unknown')
    expect(verdict()).toMatch(/could not be read/)
    rerender(<PaceCard shared={{ state: 'ok', data: onTrackSeries() }} lang="en" live={{ critical: 0, unknown: 0 }} />)
    expect(card()).toHaveAttribute('data-verdict', 'done')
    expect(badge()).toHaveTextContent('No critical left')
    // canlı sayı son görüntüyü (70) ezer; gereken hız bugünden ve canlı sayıdan
    rerender(<PaceCard shared={{ state: 'ok', data: onTrackSeries() }} lang="en" live={{ critical: 35, unknown: 0 }} />)
    expect(card()).toHaveAttribute('data-verdict', 'on_track')
    expect(stat('now')).toBe('35')
    expect(document.querySelector('[data-slot="pqp-pace-stale"]')).toBeNull()
  })

  it('son görüntü dünden eskiyse not: canlıyken "şimdi canlı", canlı yokken "görüntünün sayısı"', () => {
    const s = onTrackSeries()
    const old = { ...s, points: s.points.slice(0, 24) }   // son görüntü 2026-12-30, bugün 2027-01-04
    const { rerender } = render(<PaceCard shared={{ state: 'ok', data: old }} lang="en" live={{ critical: 60, unknown: 0 }} />)
    const note = () => document.querySelector('[data-slot="pqp-pace-stale"]')
    expect(note()).toHaveAttribute('data-live', 'true')
    expect(note().textContent).toMatch(/30 Dec 2026/)
    expect(note().textContent).toMatch(/is live/)
    expect(document.querySelector('[data-slot="pqp-pace-stat"][data-key="now"] dd').textContent).toBe('60')
    rerender(<PaceCard shared={{ state: 'ok', data: old }} lang="en" />)
    expect(note()).toHaveAttribute('data-live', 'false')
    expect(note().textContent).toMatch(/today's state may differ/)
  })
})

describe('ReasonImpactCard', () => {
  it('eski sunucu (alan yok) → çizilmez', () => {
    const { container } = render(<ReasonImpactCard data={pqcOverview()} lang="en" />)
    expect(container.querySelector('[data-slot="pqp-impact"]')).toBeNull()
  })
  it('satırlar iyileşen ↓, sayılar metinde; yeniden kurulamayan not; hiç yoksa nötr cümle', () => {
    const data = pqcOverview({ reason_impact: { considered: 15, unsimulated: 2, items: [
      { reason: 'LEAF_P256', affected: 4, improved: 0, resolved: 0, from_critical: 0 },
      { reason: 'CHROME_P256_CA', affected: 3, improved: 3, resolved: 1, from_critical: 3 },
      { reason: 'NO_PQ_KEX', affected: 12, improved: 8, resolved: 4, from_critical: 0 },
    ] } })
    const { rerender } = render(<ReasonImpactCard data={data} lang="en" />)
    const rows = [...document.querySelectorAll('[data-slot="pqp-impact-row"]')]
    expect(rows.map((r) => r.getAttribute('data-reason'))).toEqual(['NO_PQ_KEX', 'CHROME_P256_CA', 'LEAF_P256'])
    expect(rows[0].textContent).toMatch(/8 improve · 4 become ready · 12 have it/)
    expect(document.querySelector('[data-slot="pqp-impact-unsimulated"]').textContent).toMatch(/2 certificates/)
    rerender(<ReasonImpactCard data={pqcOverview({ reason_impact: { considered: 0, unsimulated: 0, items: [] } })} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-impact-none"]')).not.toBeNull()
  })
})

describe('PriorityBubbleCard', () => {
  it('alan yoksa çizilmez; noktası olmayan "yok" der; bitişi bilinmeyen sayılır; ekran okuyucu tablosu', () => {
    const { container, rerender } = render(<PriorityBubbleCard data={pqcOverview()} lang="en" />)
    expect(container.querySelector('[data-slot="pqp-bubbles"]')).toBeNull()
    rerender(<PriorityBubbleCard data={pqcOverview({ top_by_priority: [] })} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-bubbles-none"]')).not.toBeNull()
    const top = [
      { domain: 'a.example', port: 443, days_remaining: 30, priority: 92, tier: 1, hndl: true, level: 'CRITICAL' },
      { domain: 'b.example', port: 8443, days_remaining: 140, priority: 60, tier: 2, hndl: false, level: 'RISK' },
      { domain: 'c.example', port: 443, days_remaining: null, priority: 70, tier: 3, hndl: false, level: 'RISK' },
    ]
    rerender(<PriorityBubbleCard data={pqcOverview({ top_by_priority: top })} lang="en" />)
    expect(document.querySelector('[data-slot="pqp-bubbles"]')).toHaveAttribute('data-count', '2')
    expect(document.querySelector('[data-slot="pqp-bubbles-unplotted"]').textContent).toMatch(/1 record is unknown/)
    const table = document.querySelector('[data-slot="pqp-bubbles-table"]')
    expect(within(table).getByText('a.example')).toBeInTheDocument()
    expect(within(table).queryByText('c.example')).toBeNull()
  })

  it('ekran okuyucu tablosu önceliğe göre ilk 20 kaydı listeler, başlık "ilk 20 / N" der', () => {
    const top = Array.from({ length: 25 }, (_, i) => ({
      domain: `d${String(i).padStart(2, '0')}.example`, port: 443, days_remaining: 10 + i, priority: 30 + i, tier: 2,
      hndl: false, level: 'RISK',
    }))
    render(<PriorityBubbleCard data={pqcOverview({ top_by_priority: top })} lang="en" />)
    const table = document.querySelector('[data-slot="pqp-bubbles-table"]')
    expect(table.textContent).toMatch(/first 20 of 25 by priority/)
    const rows = within(table).getAllByRole('row').slice(1)
    expect(rows).toHaveLength(20)
    expect(rows[0].textContent).toMatch(/d24\.example/)   // en yüksek öncelik ilk
    expect(within(table).queryByText('d04.example')).toBeNull()   // en düşük 5 dışarıda
  })
})

describe('TeamScoreTrendCard', () => {
  it('okur: tamam → grafik + ekran okuyucu tablosu + "+N takım daha"; aralık değişince yeniden okur', async () => {
    api.pqc.teamScores.mockResolvedValue({ success: true, data: teamScoresData() })
    render(<TeamScoreTrendCard scope="mine" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-team-scores"]')).toHaveAttribute('data-state', 'ok'))
    expect(api.pqc.teamScores).toHaveBeenCalledWith({ scope: 'mine', days: 30 }, expect.objectContaining({ signal: expect.anything() }))
    expect(document.querySelector('[data-slot="pqp-team-scores-more"]').textContent).toMatch(/\+1 more teams/)
    const table = document.querySelector('[data-slot="pqp-team-scores-table"]')
    expect(within(table).getByText('No team')).toBeInTheDocument()
    expect(within(table).getAllByText('—').length).toBeGreaterThan(0)   // puansız gün boş, 0 değil
    fireEvent.click(screen.getByRole('button', { name: '90 days' }))
    await waitFor(() => expect(api.pqc.teamScores).toHaveBeenLastCalledWith({ scope: 'mine', days: 90 }, expect.anything()))
  })

  it('okunamadı → "Tekrar dene" yeniden okur (sayfa yenileme istenmez)', async () => {
    api.pqc.teamScores.mockResolvedValueOnce({ success: false, status: 500 })
      .mockResolvedValueOnce({ success: true, data: teamScoresData() })
    render(<TeamScoreTrendCard scope="mine" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-team-scores"]')).toHaveAttribute('data-state', 'failed'))
    const failed = document.querySelector('[data-slot="pqp-team-scores-failed"]')
    expect(failed.textContent).not.toMatch(/refresh|reload/i)
    fireEvent.click(document.querySelector('[data-slot="pqp-team-scores-retry"]'))
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-team-scores"]')).toHaveAttribute('data-state', 'ok'))
    expect(api.pqc.teamScores).toHaveBeenCalledTimes(2)
  })

  it.each([[404, 'unsupported'], [405, 'unsupported'], [500, 'failed']])('HTTP %s → %s', async (status, state) => {
    api.pqc.teamScores.mockResolvedValue({ success: false, status })
    render(<TeamScoreTrendCard scope="all" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-team-scores"]')).toHaveAttribute('data-state', state))
    expect(document.querySelector(`[data-slot="pqp-team-scores-${state}"]`)).not.toBeNull()
  })

  it('ağ hatası → okunamadı; hiç puan yok → toplanıyor; takım yok → nötr', async () => {
    api.pqc.teamScores.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const { unmount } = render(<TeamScoreTrendCard scope="mine" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-team-scores"]')).toHaveAttribute('data-state', 'failed'))
    unmount()
    api.pqc.teamScores.mockResolvedValueOnce({ success: true, data: teamScoresData({ teams: [{ team_id: 1, team_name: 'X',
      points: [{ day: '2026-12-10', score: null }, { day: '2026-12-11', score: null }] }], teams_total: 1 }) })
    const second = render(<TeamScoreTrendCard scope="mine" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-team-scores"]')).toHaveAttribute('data-state', 'collecting'))
    second.unmount()
    api.pqc.teamScores.mockResolvedValueOnce({ success: true, data: teamScoresData({ teams: [], teams_total: 0 }) })
    render(<TeamScoreTrendCard scope="mine" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-team-scores-none"]')).not.toBeNull())
  })

  it('geç gelen eski yanıt düşer (sıra numarası)', async () => {
    let first
    api.pqc.teamScores.mockImplementationOnce(() => new Promise((r) => { first = r }))
    api.pqc.teamScores.mockResolvedValueOnce({ success: true, data: teamScoresData({ days: 90 }) })
    render(<TeamScoreTrendCard scope="mine" lang="en" />)
    fireEvent.click(screen.getByRole('button', { name: '90 days' }))
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-team-scores"]')).toHaveAttribute('data-state', 'ok'))
    first({ success: false, status: 500 })
    await new Promise((r) => setTimeout(r, 20))
    expect(document.querySelector('[data-slot="pqp-team-scores"]')).toHaveAttribute('data-state', 'ok')
  })
})

describe('TrendCard paylaşılan okuma', () => {
  it('90 günde sayfanın okumasını kullanır (kendi isteği yok); başka aralıkta kendisi okur', async () => {
    api.pqc.series.mockResolvedValue({ success: true, data: pqcSeries(30) })
    render(<TrendCard scope="mine" lang="en" shared={{ state: 'ok', data: pqcSeries(90) }} />)
    expect(document.querySelector('[data-slot="pqp-trend"]')).toHaveAttribute('data-state', 'ok')
    expect(api.pqc.series).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: '30 days' }))
    await waitFor(() => expect(api.pqc.series).toHaveBeenCalledWith({ scope: 'mine', days: 30 }, expect.anything()))
  })
  it('paylaşılan okuma başarısızsa kart "okunamadı" der', () => {
    render(<TrendCard scope="mine" lang="en" shared={{ state: 'failed', data: null }} />)
    expect(document.querySelector('[data-slot="pqp-trend-failed"]')).not.toBeNull()
  })
})

describe('PqcPage — paket H grafikleri', () => {
  it('tek seri okuması: hız kartı + kutucuk kıvılcımı + haftalık değişim (aria), eğilim kartı ikinci istek atmaz', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverviewF2() })
    api.pqc.series.mockResolvedValue({ success: true, data: pqcSeries(90) })
    api.pqc.teamScores.mockResolvedValue({ success: true, data: teamScoresData() })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-pace"]')).toHaveAttribute('data-state', 'ok'))
    expect(api.pqc.series).toHaveBeenCalledTimes(1)
    expect(api.pqc.series).toHaveBeenCalledWith({ scope: 'mine', days: 90 }, expect.anything())
    expect(document.querySelector('[data-slot="pqp-trend"]')).toHaveAttribute('data-state', 'ok')
    const tile = document.querySelector('[data-slot="pqp-tile"][data-level="READY"]')
    expect(tile.querySelector('[data-slot="pqp-tile-spark"]')).not.toBeNull()
    const delta = tile.querySelector('[data-slot="pqp-tile-delta"]')
    expect(delta).toHaveAttribute('data-tone', 'good')
    expect(delta.textContent).toBe('+2 this week')
    expect(tile.getAttribute('aria-label')).toMatch(/\+2 this week$/)
    // takım puanı eğilimi: puan taşıyan sunucuda kart çizilir ve kendi ucunu okur
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-team-scores"]')).toHaveAttribute('data-state', 'ok'))
  })

  it('seri okunamazsa kıvılcım / değişim yok (asla 0 değil); puansız sunucuda takım eğilimi kartı yok', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview() })
    api.pqc.series.mockResolvedValue({ success: false, status: 500 })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-pace"]')).toHaveAttribute('data-state', 'failed'))
    expect(document.querySelector('[data-slot="pqp-tile-spark"]')).toBeNull()
    expect(document.querySelector('[data-slot="pqp-tile-delta"]')).toBeNull()
    expect(document.querySelector('[data-slot="pqp-team-scores"]')).toBeNull()
    expect(api.pqc.teamScores).not.toHaveBeenCalled()
  })

  it('ısı haritası görünümü: adres satırında kalır, sayılı hücre Tüm Sertifikalar\'ı takım + seviyeyle açar', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview() })
    api.pqc.series.mockResolvedValue({ success: true, data: pqcSeries(90) })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    const teams = document.querySelector('[data-slot="pqp-teams"]')
    fireEvent.click(within(teams.querySelector('[data-slot="pqp-teams-view"]')).getByRole('button', { name: 'Heatmap' }))
    await waitFor(() => expect(teams).toHaveAttribute('data-view', 'heat'))
    expect(new URL(window.location.href).searchParams.get('pqp_tv')).toBe('heat')
    expect(teams.querySelectorAll('[data-slot="pqp-heat-row"]')).toHaveLength(3)
    const { ev, off } = navEvents()
    try {
      fireEvent.click(teams.querySelector('[data-slot="pqp-heat-row"][data-team="41"] [data-slot="pqp-heat-cell"][data-level="CRITICAL"]'))
      expect(ev.at(-1)).toEqual({ tab: 'all', params: { c_pq: 'CRITICAL', c_team: '41', c_scope: 'mine', c_sort: 'pqc|asc' } })
      const zero = teams.querySelector('[data-slot="pqp-heat-row"][data-team="41"] [data-slot="pqp-heat-cell"][data-level="NOT_APPLICABLE"]')
      expect(zero.tagName).toBe('SPAN')   // sıfır hücre tıklanmaz
      fireEvent.click(teams.querySelector('[data-slot="pqp-heat-row"][data-team=""] [data-slot="pqp-heat-cell"][data-level="RISK"]'))
      expect(ev.at(-1).params).toMatchObject({ c_team: '__none__', c_pq: 'RISK' })
    } finally { off() }
  })

  it('CA çubukları en büyüğe göre; puan taşımayan sunucuda da ısı haritası sunulur, sıralama sunulmaz', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview() })
    api.pqc.series.mockResolvedValue({ success: true, data: pqcSeries(90) })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    const bars = [...document.querySelectorAll('[data-slot="pqp-ca-bar"]')]
    expect(bars.map((b) => b.style.width)).toEqual(['100%', '50%'])
    const view = document.querySelector('[data-slot="pqp-teams-view"]')
    expect(within(view).queryByRole('button', { name: 'Ranking' })).toBeNull()
    expect(within(view).getByRole('button', { name: 'Heatmap' })).toBeInTheDocument()
  })
})
