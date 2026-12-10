import { render, screen, waitFor, fireEvent } from './test-utils.jsx'
import { describe, it, expect, vi, beforeEach } from 'vitest'
import {
  alarmTone, availabilityTone, impactSummary, impactView, pctText, pointsText, responseTone, signedPct, windowParts,
} from '../components/history/changeImpactModel.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ monitoring: { getChangeImpact: vi.fn() } }),
  formatDateSec: (s) => s ?? '',
}))
import { api } from '../api/client'
import ChangeImpact from '../components/history/ChangeImpact.jsx'

const t = (k, ...a) => (a.length ? `${k}:${a.join('|')}` : k)
const measured = {
  state: 'measured', window_hours: 168,
  alarms: { before: 3, after: 1, change_pct: -67 },
  availability: { before_pct: 99.5, after_pct: 99.9, delta_points: 0.4, checks_before: 1000, checks_after: 1000, maintenance_excluded: true },
  response: { before_ms: 300, after_ms: 100, change_pct: -67 },
}

describe('changeImpactModel', () => {
  it('yanıt sınıfı: ölçüm / erken / desteklenmiyor / eski sunucu / okunamadı', () => {
    expect(impactView({ success: true, data: measured }).kind).toBe('measured')
    expect(impactView({ success: true, data: { state: 'early' } }).kind).toBe('early')
    expect(impactView({ success: true, data: { state: 'unsupported', reason: 'event' } }).kind).toBe('unsupported')
    expect(impactView({ success: false, status: 405 }).kind).toBe('old')
    expect(impactView({ success: false, status: 404, code: 'NOT_FOUND' }).kind).toBe('old')
    expect(impactView({ success: false, status: 404 }).kind).toBe('old')
    expect(impactView({ success: false, status: 500 }).kind).toBe('failed')
    expect(impactView({ success: true, data: null }).kind).toBe('failed')
    expect(impactView(null).kind).toBe('failed')
  })

  it('tonlar: bilinmeyen asla iyi değil; küçük farklar nötr', () => {
    expect(alarmTone({ before: 3, after: 1 })).toBe('better')
    expect(alarmTone({ before: 1, after: 3 })).toBe('worse')
    expect(alarmTone({ before: 2, after: 2 })).toBe('same')
    expect(alarmTone(null)).toBe('unknown')
    expect(availabilityTone({ before_pct: 99, after_pct: 99.5 })).toBe('better')
    expect(availabilityTone({ before_pct: 99.5, after_pct: 99.5 })).toBe('same')
    expect(availabilityTone({ before_pct: null, after_pct: 99.5 })).toBe('unknown')
    expect(responseTone({ before_ms: 100, after_ms: 103 })).toBe('same')
    expect(responseTone({ before_ms: 100, after_ms: 150 })).toBe('worse')
    expect(responseTone({ before_ms: null, after_ms: 150 })).toBe('unknown')
  })

  it('metinler: işaretli yüzde, puan, yüzde, pencere', () => {
    expect(signedPct(-67, 'tr')).toBe('−%67')
    expect(signedPct(12, 'en')).toBe('+12%')
    expect(signedPct(null, 'tr')).toBeNull()
    expect(pointsText(0.4, 'tr')).toBe('+0,40')
    expect(pctText(99.5, 'en')).toBe('99.50%')
    expect(pctText(null, 'tr')).toBe('—')
    expect(windowParts(168)).toEqual({ unit: 'days', n: 7 })
    expect(windowParts(30)).toEqual({ unit: 'hours', n: 30 })
    expect(windowParts(0)).toBeNull()
    expect(impactSummary(measured, 'tr')).toEqual({ kind: 'alarmPct', value: '−%67', tone: 'better' })
    expect(impactSummary({ alarms: { before: 0, after: 2, change_pct: null } }, 'tr')).toMatchObject({ kind: 'alarmCount', tone: 'worse' })
  })
})

describe('ChangeImpact', () => {
  beforeEach(() => { vi.clearAllMocks() })

  it('ölçüm: üç kutucuk, tonlar, bakım notu', async () => {
    api.monitoring.getChangeImpact.mockResolvedValue({ success: true, data: measured })
    render(<ChangeImpact t={t} kind="http" monitorId={11} seq={2} />)
    await waitFor(() => expect(document.querySelector('[data-slot="chg-impact"]')).toHaveAttribute('data-state', 'measured'))
    expect(api.monitoring.getChangeImpact).toHaveBeenCalledWith('http', 11, 2, expect.anything())
    const tiles = [...document.querySelectorAll('[data-slot="chg-impact-tile"]')]
    expect(tiles.map(x => x.dataset.kind)).toEqual(['alarms', 'availability', 'response'])
    expect(tiles.map(x => x.dataset.tone)).toEqual(['better', 'better', 'better'])
    expect(screen.getByText('chg.impact.maintExcluded')).toBeInTheDocument()
    expect(screen.getByText('chg.impact.windowDays:7')).toBeInTheDocument()
  })

  it('henüz erken / silinmiş / alarm izni yok / özetsiz tür', async () => {
    api.monitoring.getChangeImpact.mockResolvedValueOnce({ success: true, data: { state: 'early', min_hours: 24, measurable_at: '2026-12-02T11:00:00Z' } })
    const { unmount } = render(<ChangeImpact t={t} kind="http" monitorId={11} seq={2} />)
    expect(await screen.findByText('chg.impact.earlyAt:2026-12-02T11:00:00Z|24')).toBeInTheDocument()
    unmount()

    api.monitoring.getChangeImpact.mockResolvedValueOnce({ success: true, data: { state: 'unsupported', reason: 'monitor_gone' } })
    const r2 = render(<ChangeImpact t={t} kind="http" monitorId={11} seq={2} />)
    expect(await screen.findByText('chg.impact.gone')).toBeInTheDocument()
    r2.unmount()

    api.monitoring.getChangeImpact.mockResolvedValueOnce({ success: true, data: {
      ...measured, alarms_hidden: true, alarms: undefined, availability: { unavailable: 'no_rollup' }, response: undefined } })
    render(<ChangeImpact t={t} kind="dns" monitorId={11} seq={2} />)
    expect(await screen.findByText('chg.impact.alarmsHidden')).toBeInTheDocument()
    expect(screen.getByText('chg.impact.noRollup')).toBeInTheDocument()
    const tiles = [...document.querySelectorAll('[data-slot="chg-impact-tile"]')]
    expect(tiles.map(x => x.dataset.tone)).toEqual(['unknown', 'unknown'])
  })

  it('okunamayan bölüm "okunamadı" (asla 0); okuma hatası yeniden denenir', async () => {
    api.monitoring.getChangeImpact.mockResolvedValueOnce({ success: true, data: { ...measured, alarms: null, availability: null, response: null } })
    const { unmount } = render(<ChangeImpact t={t} kind="http" monitorId={11} seq={2} />)
    await waitFor(() => expect(screen.getAllByText('chg.impact.partUnread')).toHaveLength(3))
    for (const tile of document.querySelectorAll('[data-slot="chg-impact-tile"]')) expect(tile.dataset.tone).toBe('unknown')
    unmount()

    api.monitoring.getChangeImpact.mockRejectedValueOnce(new Error('ağ'))
    api.monitoring.getChangeImpact.mockResolvedValueOnce({ success: true, data: measured })
    render(<ChangeImpact t={t} kind="http" monitorId={11} seq={2} />)
    fireEvent.click(await screen.findByRole('button', { name: /chg.impact.retry/ }))
    await waitFor(() => expect(document.querySelector('[data-slot="chg-impact"]')).toHaveAttribute('data-state', 'measured'))
  })

  it('eski sunucu (404 NOT_FOUND) → "bu sürümde yok"', async () => {
    api.monitoring.getChangeImpact.mockResolvedValue({ success: false, status: 404, code: 'NOT_FOUND' })
    render(<ChangeImpact t={t} kind="http" monitorId={11} seq={2} />)
    expect(await screen.findByText('chg.impact.old')).toBeInTheDocument()
  })
})
