import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { advisoryGroups, factText, linkFor } from '../components/dataquality/dataQualityModel.js'
import { DATA_QUALITY_ADVISORIES, DATA_QUALITY_RULES } from '../components/dataquality/dataQualityCodes.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({ dataQuality: { summary: vi.fn(), team: vi.fn() } }),
}))
const mobile = vi.hoisted(() => ({ value: false }))
vi.mock('../hooks/use-mobile.js', () => ({ useIsMobile: () => mobile.value }))
import { api } from '../api/client'
import DataQualityPage from '../components/dataquality/DataQualityPage.jsx'

/** Öneri 13 — danışma denetimleri: puandan AYRI "Öneriler" grubu, bilinmeyen asla temiz. */

const SUMMARY = { success: true, data: {
  generated_at: '2026-12-10T06:00:00',
  org: { score: 90, band: 'EXCELLENT', findings: 1, items: 10, delta_7d: null, trend: [], rules: [] },
  teams: [{ id: 1, name: 'Ödeme', score: 100, band: 'EXCELLENT', findings: 0, items: 10, delta_7d: null, trend: [], top_issues: [], advisory_count: 3 }],
  notes: [], catalog: [], config: {},
} }

const detail = (advisories) => ({ success: true, data: {
  generated_at: '2026-12-10T06:00:00', unassigned: false, org_score: 90, notes: [],
  team: { id: 1, name: 'Ödeme', score: 100, band: 'EXCELLENT', findings: 0, items: 10, delta_7d: null, trend: [] },
  rules: [{ code: 'TEAM_NO_MEMBERS', scope: 'TEAM', severity: 'HIGH', weight: 3, eligible: 1, failing: 0, points: 0, items: [], truncated: 0 }],
  ...(advisories === undefined ? {} : { advisories }),
} })

const ADV = [
  { code: 'MON_SILENT', scope: 'MONITOR', advisory: true, eligible: 4, failing: 1, truncated: 0,
    items: [{ kind: 'monitor', type: 'HTTP', id: 21, name: 'Sessiz API', target: 'https://silent.example.com', team_id: 1, facts: {}, can_edit: true }] },
  { code: 'INV_NO_RUNBOOK', scope: 'INVENTORY', advisory: true, eligible: 2, failing: 1, truncated: 0,
    items: [{ kind: 'inventory', type: 'SSL', id: 11, name: 'pay.example.com', target: 'pay.example.com', team_id: 1, facts: { tier: 1 }, can_edit: true }] },
  { code: 'TEAM_NO_ONCALL', scope: 'TEAM', advisory: true, unknown: true },
  { code: 'TEAM_ESCALATION_PASSIVE', scope: 'TEAM', advisory: true, eligible: 1, failing: 1, truncated: 0,
    items: [{ kind: 'team', type: 'TEAM', id: 1, name: 'Ödeme', target: null, team_id: 1, facts: { passive: 1, deleted: 2 }, can_edit: true }] },
]

describe('veri kalitesi önerileri — model (Öneri 13)', () => {
  it('danışma kodları kural kodlarıyla çakışmaz; TR + EN metinleri var', () => {
    for (const c of DATA_QUALITY_ADVISORIES) {
      expect(DATA_QUALITY_RULES).not.toContain(c)
      for (const s of ['title', 'why', 'fix']) {
        expect(TR[`dq.rule.${c}.${s}`], `TR ${c}.${s}`).toBeTruthy()
        expect(EN[`dq.rule.${c}.${s}`], `EN ${c}.${s}`).toBeTruthy()
      }
    }
  })

  it('advisoryGroups: bilinmeyen ayrı ve temiz sayılmaz; eski sunucu (alan yok) → null', () => {
    expect(advisoryGroups(undefined)).toBeNull()
    expect(advisoryGroups(null)).toBeNull()
    const g = advisoryGroups([...ADV, { code: 'X', eligible: 3, failing: 0 }, { code: 'Y', eligible: 0, failing: 0 }, null])
    expect(g.failing.map((a) => a.code)).toEqual(['MON_SILENT', 'INV_NO_RUNBOOK', 'TEAM_ESCALATION_PASSIVE'])
    expect(g.unknown.map((a) => a.code)).toEqual(['TEAM_NO_ONCALL'])
    expect(g.clean).toBe(1)
  })

  it('linkFor: sessiz izleme → izleme penceresi; kılavuz → Takımlar (ad süzgeçli, ad yoksa bağlantı yok); pasif kişi → Eskalasyon kişileri', () => {
    expect(linkFor('MON_SILENT', ADV[0].items[0])).toEqual({ tab: 'http', params: { monitor: 21 } })
    expect(linkFor('INV_NO_RUNBOOK', ADV[1].items[0], { teamName: 'Ödeme' }))
      .toEqual({ tab: 'admin', params: { g_tab: 'teams', g_q: 'Ödeme' } })
    expect(linkFor('INV_NO_RUNBOOK', ADV[1].items[0])).toBeNull()
    expect(linkFor('TEAM_NO_ONCALL', { kind: 'team', id: 1, name: 'Ödeme' }))
      .toEqual({ tab: 'admin', params: { g_tab: 'teams', g_q: 'Ödeme' } })
    expect(linkFor('TEAM_ESCALATION_PASSIVE', ADV[3].items[0]))
      .toEqual({ tab: 'admin', params: { g_tab: 'contacts', g_team: '1' } })
  })

  it('factText: katman, katman 1 sayısı ve pasif / silinmiş kişi sayısı', () => {
    expect(factText('INV_NO_RUNBOOK', { tier: 2 })).toEqual({ key: 'dq.fact.tier', args: [2] })
    expect(factText('TEAM_NO_ONCALL', { tier1: 3 })).toEqual({ key: 'dq.fact.tier1', args: [3] })
    expect(factText('TEAM_ESCALATION_PASSIVE', { passive: 1 })).toEqual({ key: 'dq.fact.escPassive', args: [1, 0] })
    expect(factText('TEAM_ESCALATION_PASSIVE', {})).toBeNull()
  })
})

describe('veri kalitesi önerileri — düzeltme listesi (Öneri 13)', () => {
  let events
  const on = (e) => events.push(e.detail)
  beforeEach(() => {
    vi.clearAllMocks()
    mobile.value = false
    events = []
    window.addEventListener('sm:navigate', on)
    window.history.replaceState({}, '', '/?tab=dataquality&dq_team=1')
    api.dataQuality.summary.mockResolvedValue(SUMMARY)
  })
  afterEach(() => window.removeEventListener('sm:navigate', on))

  it('Öneriler ayrı grupta; "puanı etkilemez" yazılı; puan başarı durumu yine görünür', async () => {
    api.dataQuality.team.mockResolvedValue(detail(ADV))
    render(<DataQualityPage />)
    const dialog = await screen.findByRole('dialog')
    const section = await waitFor(() => {
      const s = dialog.querySelector('[data-slot="dq-advisories"]')
      expect(s).not.toBeNull()
      return s
    })
    expect(within(section).getByText(/do not affect|etkilemez/)).toBeInTheDocument()
    expect([...section.querySelectorAll('[data-slot="dq-advisory"]')].map((n) => n.dataset.code))
      .toEqual(['MON_SILENT', 'INV_NO_RUNBOOK', 'TEAM_ESCALATION_PASSIVE', 'TEAM_NO_ONCALL'])
    // puan kuralları temiz → başarı durumu kurallar için; öneriler kural listesinde yok
    expect(dialog.querySelectorAll('[data-slot="dq-rule"]').length).toBe(0)
    // bilinmeyen öneri: "Denetlenemedi", temiz sayılmaz
    const unknown = section.querySelector('[data-slot="dq-advisory"][data-code="TEAM_NO_ONCALL"]')
    expect(unknown).toHaveAttribute('data-state', 'unknown')
    expect(within(unknown).getByText(/Could not be checked|Denetlenemedi/)).toBeInTheDocument()
    expect(section.querySelector('[data-slot="dq-advisory-clean"]')).toBeNull()
  })

  it('öneri kalemi derin bağlantıyla doğru yeri açar (kılavuz → Takımlar, ad süzgeçli)', async () => {
    api.dataQuality.team.mockResolvedValue(detail(ADV))
    render(<DataQualityPage />)
    const dialog = await screen.findByRole('dialog')
    const trigger = await within(dialog).findByRole('button', { name: /Critical record has no runbook|Kritik kaydın çalışma kılavuzu yok/ })
    fireEvent.click(trigger)
    const fix = await within(dialog).findByRole('button', { name: /pay\.example\.com/ })
    fireEvent.click(fix)
    expect(events.at(-1)).toEqual({ tab: 'admin', params: { g_tab: 'teams', g_q: 'Ödeme' } })
  })

  it('hepsi bilinir ve temizse nötr sayı satırı (yeşil değil); eski sunucu alanı yoksa grup hiç çizilmez', async () => {
    api.dataQuality.team.mockResolvedValue(detail([{ code: 'MON_SILENT', scope: 'MONITOR', advisory: true, eligible: 3, failing: 0, items: [], truncated: 0 }]))
    const { unmount } = render(<DataQualityPage />)
    let dialog = await screen.findByRole('dialog')
    const clean = await waitFor(() => {
      const c = dialog.querySelector('[data-slot="dq-advisory-clean"]')
      expect(c).not.toBeNull()
      return c
    })
    expect(clean.className).not.toMatch(/success/)
    unmount()
    api.dataQuality.team.mockResolvedValue(detail(undefined))
    render(<DataQualityPage />)
    dialog = await screen.findByRole('dialog')
    await waitFor(() => expect(dialog.querySelector('[data-slot="dq-detail"] section')).not.toBeNull())
    expect(dialog.querySelector('[data-slot="dq-advisories"]')).toBeNull()
  })
})
