import { describe, it, expect } from 'vitest'
import { render, screen, fireEvent, within } from './test-utils.jsx'
import { HndlSummary, PriorityBadges, TeamRanking, ActionSortSwitch } from '../components/pqc/PqcPriorityParts.jsx'

/**
 * Kuantum geçişi paket G3 (2026-12-12): öncelik / hassasiyet / HNDL rozetleri, HNDL özeti ve takım sıralaması.
 * Bilinmeyen asla "düşük" ya da 0 değildir; eski sunucu (alan yok) hiçbir şey çizdirmez.
 */
const t = (k, ...a) => `${k}${a.length ? `(${a.join('|')})` : ''}`
const name = (r) => r.team_name || 'Takımsız'

describe('PriorityBadges', () => {
  it('eski sunucu (data_sensitivity anahtarı yok) → hiçbir şey', () => {
    const { container } = render(<PriorityBadges row={{ domain: 'a.example.com', level: 'CRITICAL' }} t={t} lang="tr" />)
    expect(container.querySelector('[data-slot="pqp-action-prio"]')).toBeNull()
  })

  it('HNDL riski: bant, hassasiyet ve HNDL rozeti; açıklama dokunmayla açılır', () => {
    render(<PriorityBadges t={t} lang="tr" row={{ domain: 'pay.example.com', level: 'RISK', reasons: ['NO_PQ_KEX'],
      data_sensitivity: 'SECRET', tier: 1, priority: 95, priority_band: 'P1', hndl: true }} />)
    const prio = document.querySelector('[data-slot="pqp-action-priority"]')
    expect(prio).toHaveAttribute('data-band', 'P1')
    expect(prio).toHaveAttribute('data-priority', '95')
    expect(document.querySelector('[data-slot="pqp-action-sens"]')).toHaveAttribute('data-sens', 'SECRET')
    expect(document.querySelector('[data-slot="pqp-action-hndl"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="pqp-action-hndl-unknown"]')).toBeNull()
    fireEvent.click(document.querySelector('[data-slot="pqp-action-hndl-trigger"]'))
    expect(screen.getByText('pqp.hndl.title')).toBeInTheDocument()
  })

  it('hassasiyet belirtilmemiş + açık uç → "bilinmiyor" rozeti, asla "risk yok"', () => {
    render(<PriorityBadges t={t} lang="tr" row={{ domain: 'b.example.com', level: 'RISK', reasons: ['NO_TLS13'],
      data_sensitivity: null, tier: null, priority: 47, priority_band: 'P3', hndl: null }} />)
    expect(document.querySelector('[data-slot="pqp-action-sens"]')).toHaveTextContent('pqc.sens.none')
    expect(document.querySelector('[data-slot="pqp-action-hndl-unknown"]')).not.toBeNull()
    expect(document.querySelector('[data-slot="pqp-action-hndl"]')).toBeNull()
  })
})

describe('HndlSummary', () => {
  it('risk + bilinmeyen ayrı sayılır; alan yoksa çizilmez', () => {
    const { rerender, container } = render(<HndlSummary t={t} lang="tr" data={{ hndl: { at_risk: 2, unknown_sensitivity: 3, exposed: 6 } }} />)
    const p = document.querySelector('[data-slot="pqp-hndl-summary"]')
    expect(p).toHaveAttribute('data-at-risk', '2')
    expect(p).toHaveTextContent('pqp.hndl.summary(2)')
    expect(p).toHaveTextContent('pqp.hndl.summaryUnknown(3)')
    rerender(<HndlSummary t={t} lang="tr" data={{ hndl: { at_risk: 0, unknown_sensitivity: 0 } }} />)
    expect(document.querySelector('[data-slot="pqp-hndl-summary"]')).toHaveTextContent('pqp.hndl.none')
    rerender(<HndlSummary t={t} lang="tr" data={{}} />)
    expect(container.querySelector('[data-slot="pqp-hndl-summary"]')).toBeNull()
  })
})

describe('TeamRanking', () => {
  const data = (baseline) => ({
    by_team: [
      { team_id: 1, team_name: 'Dijital Kanallar ve Uzun Adlı Bir Ekip (Platform / Altyapı Müdürlüğü)', score: 60, hndl_at_risk: 2 },
      { team_id: 2, team_name: 'Ödeme', score: 92, hndl_at_risk: 0 },
      { team_id: null, team_name: null, score: null, hndl_at_risk: 0 },
    ],
    team_baseline: baseline,
  })
  const score = (r) => <span data-testid={`s-${r.team_id ?? 'none'}`}>{r.score ?? '—'}</span>

  it('puana göre sıra, bilinmeyen sonda sırasız; değişim ve hedef altı', () => {
    render(<TeamRanking t={t} lang="tr" target={90} name={name} renderScore={score}
      data={data({ status: 'ok', day: '2026-11-12', scores: { 1: 40, 2: 92, none: null } })} />)
    const rows = [...document.querySelectorAll('[data-slot="pqp-rank-row"]')]
    expect(rows.map((r) => r.getAttribute('data-team'))).toEqual(['2', '1', ''])
    expect(rows.map((r) => r.getAttribute('data-rank'))).toEqual(['1', '2', ''])
    expect(rows[1]).toHaveAttribute('data-delta', '20')
    expect(rows[1]).toHaveAttribute('data-below', 'true')
    expect(within(rows[1]).getByText(/Platform \/ Altyapı/)).toBeInTheDocument()
    expect(document.querySelector('[data-slot="pqp-rank"]')).toHaveAttribute('data-baseline', 'ok')
  })

  it('karşılaştırma günü okunur tarihle yazılır (TR / EN), ham ISO değil', () => {
    const { unmount } = render(<TeamRanking t={t} lang="tr" target={90} name={name} renderScore={score}
      data={data({ status: 'ok', day: '2026-11-12', scores: { 1: 40, 2: 92 } })} />)
    expect(document.querySelector('[data-slot="pqp-rank-base"]')).toHaveTextContent('pqp.rank.baseDay(12 Kasım 2026)')
    unmount()
    render(<TeamRanking t={t} lang="en" target={90} name={name} renderScore={score}
      data={data({ status: 'ok', day: '2026-11-12', scores: { 1: 40, 2: 92 } })} />)
    expect(document.querySelector('[data-slot="pqp-rank-base"]')).toHaveTextContent('pqp.rank.baseDay(12 November 2026)')
    expect(document.querySelector('[data-slot="pqp-rank-base"]').textContent).not.toMatch(/2026-11-12/)
  })

  it('geçmiş okunamadı → "bilinmiyor", asla 0; süzgeçler', () => {
    render(<TeamRanking t={t} lang="tr" target={90} name={name} renderScore={score}
      data={data({ status: 'unavailable' })} />)
    const rows = [...document.querySelectorAll('[data-slot="pqp-rank-row"]')]
    rows.forEach((r) => expect(r).toHaveAttribute('data-delta-state', 'unknown'))
    expect(document.querySelector('[data-slot="pqp-rank-base"]')).toHaveTextContent('pqp.rank.baseUnknown')
    fireEvent.click(screen.getByRole('button', { name: 'pqp.rank.filter.improved' }))
    expect(document.querySelector('[data-slot="pqp-rank-empty"]')).toHaveTextContent('pqp.rank.emptyImproved')
    fireEvent.click(screen.getByRole('button', { name: 'pqp.rank.filter.below' }))
    expect([...document.querySelectorAll('[data-slot="pqp-rank-row"]')].map((r) => r.getAttribute('data-team'))).toEqual(['1'])
  })
})

describe('ActionSortSwitch', () => {
  it('öncelik seçilince açıklama görünür', () => {
    const { rerender } = render(<ActionSortSwitch value="level" onChange={() => {}} t={t} />)
    expect(document.querySelector('[data-slot="pqp-actions-sort-note"]')).toBeNull()
    rerender(<ActionSortSwitch value="priority" onChange={() => {}} t={t} />)
    expect(document.querySelector('[data-slot="pqp-actions-sort-note"]')).toHaveTextContent('pqp.sort.priorityNote')
  })
})
