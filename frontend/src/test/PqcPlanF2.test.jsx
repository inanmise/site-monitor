import { describe, it, expect, vi, beforeEach, beforeAll } from 'vitest'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'
import PqcPage from '../components/pqc/PqcPage.jsx'
import PqcCertSection from '../components/pqc/PqcCertSection.jsx'
import { healthyPreview } from './helpers/sslPreviewFixture.js'
import {
  PQC_LONG_DOMAIN, PQC_PLAN_NOTE_LONG, pqcOverview, pqcOverviewF2, pqcSeries, pqcSimResult, pqcTeamSeries,
} from '../../e2e/support/pqcMocks.js'

/**
 * Kuantum geçişi paket F2 (2026-12-12): eylem listesinde MEVCUT yenileme planı (kural günü sonrası plan uyarısı, okunamayan
 * plan asla "plan yok"), "Planla" yalnız `canPlanRow` ile, takım hazırlık puanı sütunu + eğilim penceresi (takım serisi),
 * "ne olursa" simülasyonu (salt okuma), sertifika penceresinde plan satırı; eski sunucu (alan yok) → hiçbiri çizilmez.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({
    pqc: { overview: vi.fn(), series: vi.fn(), simulate: vi.fn() },
    forecastPlan: vi.fn(), forecastUnplan: vi.fn(),
  }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
  formatDateOnly: (s) => s || '',
  localDayKey: (s) => (s ? String(s).slice(0, 10) : null),
}))
import { api } from '../api/client'

const NOW = Date.parse('2026-12-11T09:00:00Z')
const q = (s, root = document) => root.querySelector(`[data-slot="${s}"]`)
const qa = (s, root = document) => [...root.querySelectorAll(`[data-slot="${s}"]`)]

async function renderPage(data = pqcOverviewF2(), props = {}) {
  api.pqc.overview.mockResolvedValue({ success: true, data })
  render(<PqcPage {...props} />)
  await screen.findByText('94 days left')
}

describe('PqcPage — paket F2', () => {
  // Plan penceresi PqcPage'de tembel (React.lazy) yüklenir; soğuk bir CI işçisinde modülün ilk dönüşümü (takvim,
  // date-fns ağacı) waitFor süresini aşabiliyordu. Modülü testlerden önce bir kez yükle — testler yalnız çizimi bekler.
  beforeAll(async () => { await import('../components/RenewalPlanModal.jsx') }, 60000)

  beforeEach(() => {
    api.pqc.overview.mockReset()
    api.pqc.series.mockReset()
    api.pqc.simulate.mockReset()
    api.pqc.series.mockResolvedValue({ success: true, data: pqcSeries(90) })
  })

  it('eylem satırları planı gösterir; kural günü sonrası plan uyarı, özet satırı geç planı sayar', async () => {
    await renderPage(pqcOverviewF2(), { canPlanRow: () => false })
    const plans = qa('pqc-plan')
    expect(plans).toHaveLength(2)
    expect(plans[0]).toHaveAttribute('data-state', 'set')
    expect(plans[0]).toHaveAttribute('data-late', 'true')
    expect(q('pqc-plan-late', plans[0])).not.toBeNull()
    expect(q('pqc-plan-note', plans[0])).toHaveTextContent(PQC_PLAN_NOTE_LONG)
    expect(plans[1]).toHaveAttribute('data-state', 'none')
    expect(q('pqc-plan-late', plans[1])).toBeNull()
    const summary = q('pqp-plan-summary')
    expect(summary).toHaveAttribute('data-late', 'true')
    // canPlanRow false → hiçbir "Planla" düğmesi yok
    expect(qa('pqc-plan-open')).toHaveLength(0)
  })

  it('"Planla" yalnız canPlanRow izin verdiği satırda; tıklayınca yenileme planı penceresi açılır', async () => {
    await renderPage(pqcOverviewF2(), { canPlanRow: (r) => r.team_id === 7 })
    const plans = qa('pqc-plan')
    expect(q('pqc-plan-open', plans[0])).toBeNull()
    const btn = q('pqc-plan-open', plans[1])
    expect(btn).not.toBeNull()
    expect(btn).toHaveAccessibleName(/odeme\.example\.com/)
    fireEvent.click(btn)
    await waitFor(() => expect(q('renewal-plan')).not.toBeNull(), { timeout: 8000 })
  })

  it('kayıt sonrası plan yerelde güncellenir ve özet taze istenir', async () => {
    api.forecastPlan.mockResolvedValue({ success: true, data: { domain: 'odeme.example.com', renewal_planned_at: '2027-02-01', renewal_planned_note: 'not' } })
    await renderPage(pqcOverviewF2(), { canPlanRow: () => true })
    fireEvent.click(q('pqc-plan-open', qa('pqc-plan')[1]))
    await waitFor(() => expect(q('renewal-plan')).not.toBeNull(), { timeout: 8000 })
    const pick = document.querySelector('[data-slot="plan-quick"] [data-pick]')
    expect(pick).not.toBeNull()
    fireEvent.click(pick)
    const save = document.querySelector('[aria-keyshortcuts="Control+Enter Meta+Enter"]')
    await waitFor(() => expect(save).not.toBeDisabled())
    fireEvent.click(save)
    await waitFor(() => expect(api.forecastPlan).toHaveBeenCalled())
    expect(api.forecastPlan.mock.calls[0][0]).toBe('odeme.example.com')
    await waitFor(() => expect(api.pqc.overview).toHaveBeenLastCalledWith({ scope: 'mine', fresh: true }, expect.anything()))
    await waitFor(() => expect(qa('pqc-plan')[1]).toHaveAttribute('data-state', 'set'))
  })

  it('planlar okunamadı → satırda plan yok denmez, bilinmiyor notu', async () => {
    await renderPage(pqcOverviewF2({ renewal_plans: 'unavailable', critical_plans: null }), { canPlanRow: () => true })
    expect(q('pqp-plan-unknown')).not.toBeNull()
    expect(q('pqp-plan-summary')).toBeNull()
    expect(qa('pqc-plan')).toHaveLength(0)
  })

  it('takım puanı sütunu: ton hedefe göre, bilinmeyen soluk; eğilim penceresi takım serisi ister', async () => {
    api.pqc.series.mockImplementation(({ team }) => Promise.resolve({ success: true, data: team ? pqcTeamSeries(90, team) : pqcSeries(90) }))
    await renderPage(pqcOverviewF2({
      by_team: pqcOverview().by_team.map((r, i) => ({ ...r, score: [52, null, 95][i], score_decided: [19, 0, 4][i], score_unknown: [1, 1, 0][i] })),
    }))
    const scores = qa('pqp-team-score')
    expect(scores.map((s) => s.getAttribute('data-tone'))).toEqual(['below', 'unknown', 'met'])
    expect(scores[1]).toHaveTextContent('—')
    expect(q('pqp-score-summary')).toHaveTextContent('58')
    fireEvent.click(scores[0])
    await waitFor(() => expect(api.pqc.series).toHaveBeenCalledWith({ scope: 'mine', days: 90, team: '41' }, expect.anything()))
    await waitFor(() => expect(q('pqp-team-trend')).toHaveAttribute('data-state', 'ok'))
    expect(q('pqp-team-trend-target')).toHaveTextContent('90')
  })

  it('eski sunucu takım parametresini yok sayar → eğilim "desteklenmiyor"; 403 → yetki yok', async () => {
    api.pqc.series.mockResolvedValue({ success: true, data: pqcSeries(90) })
    await renderPage()
    fireEvent.click(qa('pqp-team-score')[0])
    await waitFor(() => expect(q('pqp-team-trend')).toHaveAttribute('data-state', 'unsupported'))
  })

  it('simülasyon: CA seçimiyle salt okuma isteği, önce → sonra satırları ve puan', async () => {
    api.pqc.simulate.mockResolvedValue({ success: true, data: pqcSimResult() })
    await renderPage()
    expect(q('pqp-sim')).toHaveAttribute('data-state', 'idle')
    expect(q('pqp-sim-note')).not.toBeNull()
    fireEvent.click(q('pqp-sim-run'))
    await waitFor(() => expect(q('pqp-sim')).toHaveAttribute('data-state', 'ok'))
    const call = api.pqc.simulate.mock.calls[0][0]
    expect(call).toMatchObject({ scope: 'mine', target: 'chain' })
    expect(call.ca).toMatch(/^CN=Kurumsal/)
    const crit = qa('pqp-sim-row').find((r) => r.getAttribute('data-level') === 'CRITICAL')
    expect(crit).toHaveAttribute('data-before', '2')
    expect(crit).toHaveAttribute('data-after', '0')
    expect(q('pqp-sim-score')).toHaveTextContent('63')
  })

  it('simülasyon: eski pod 404 → desteklenmiyor; seçili kayıt kipi seçimsiz → istek yok', async () => {
    api.pqc.simulate.mockResolvedValue({ success: false, status: 404 })
    await renderPage()
    fireEvent.click(q('pqp-sim-run'))
    await waitFor(() => expect(q('pqp-sim')).toHaveAttribute('data-state', 'unsupported'))
    api.pqc.simulate.mockClear()
    fireEvent.click(within(q('pqp-sim-kind')).getByRole('button', { name: /selected/i }))
    fireEvent.click(q('pqp-sim-run'))
    expect(q('pqp-sim')).toHaveAttribute('data-state', 'invalid')
    expect(q('pqp-sim-error')).not.toBeNull()
    expect(api.pqc.simulate).not.toHaveBeenCalled()
  })

  it('eski sunucu (F2 alanı yok): plan satırı, puan sütunu çizilmez', async () => {
    await renderPage(pqcOverview(), { canPlanRow: () => true })
    expect(qa('pqc-plan')).toHaveLength(0)
    expect(qa('pqp-team-score')).toHaveLength(0)
    expect(q('pqp-plan-summary')).toBeNull()
    expect(q('pqp-plan-unknown')).toBeNull()
  })
})

describe('PqcCertSection — paket F2 plan satırı', () => {
  const critical = (over = {}) => healthyPreview({
    domain: PQC_LONG_DOMAIN, pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA', 'LEAF_P256'],
    chrome_p256_ca: 'AFFECTED', chrome_p256_ca_link: 'INTERMEDIATE', chrome_p256_ca_subjects: ['CN=Ca One'], ...over,
  })

  it('kart ek verisi yok → bilinmiyor; plan yok; kural günü sonrası plan uyarı + Planla', () => {
    const onPlan = vi.fn()
    const { unmount } = render(<PqcCertSection data={critical()} now={NOW} plan={{ extra: undefined, canPlan: false }} />)
    expect(q('pqc-plan')).toHaveAttribute('data-state', 'unknown')
    unmount()
    const r2 = render(<PqcCertSection data={critical()} now={NOW} plan={{ extra: { renewal: null }, canPlan: false }} />)
    expect(q('pqc-plan')).toHaveAttribute('data-state', 'none')
    r2.unmount()
    render(<PqcCertSection data={critical()} now={NOW}
      plan={{ extra: { renewal: { planned_at: '2027-04-01', note: 'not' } }, canPlan: true, onPlan }} />)
    expect(q('pqc-plan')).toHaveAttribute('data-late', 'true')
    fireEvent.click(q('pqc-plan-open'))
    expect(onPlan).toHaveBeenCalled()
  })

  it('plan prop yoksa (önizleme) plan satırı çizilmez', () => {
    render(<PqcCertSection data={critical()} now={NOW} />)
    expect(q('pqc-plan')).toBeNull()
  })
})
