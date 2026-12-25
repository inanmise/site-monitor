import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => String(s ?? ''),
  api: withApiFallback({ me: { today: vi.fn() }, admin: { getTeams: vi.fn().mockResolvedValue({ success: true, data: [] }) } }),
}))
import { api } from '../api/client'
import TodayPanel, { todayCards } from '../components/TodayPanel.jsx'

const EMPTY_MON = { flapping: { count: 0, items: [] }, slow: { count: 0, items: [] }, stale: { count: 0, paused: 0, items: [] }, domains: { count: 0, expired: 0, items: [] },
  notifications: { count: 0, email: 0, webhook: 0, push: 0, items: [] }, health: { count: 0, critical: 0, items: [] } }

const ZERO = { certs: { count: 0, items: [] }, alerts: { count: 0, items: [] }, ...EMPTY_MON, weekly: { count: 0, missing: 0, items: [] } }
const t = (k, ...a) => (a.length ? `${k}:${a.join(',')}` : k)

const head = () => screen.getByRole('button', { name: /Sizin için|For you/ })
const badge = () => document.querySelector('[data-slot="today-badge"]')
const chips = () => [...document.querySelectorAll('[data-slot="stats-chip"]')]

/**
 * "Sizin için — bugün" görünürlüğü (2026-12-25, kullanıcı: "sizin için bugün alanını da yine daha iyi görünür yapalım"):
 * seçim yoksa konu varken AÇIK / temizken kapalı; başlıkta en kötü tonu taşıyan sayı rozeti; kapalı başlıkta kart başına
 * çip; saklı seçim (`today-panel-open`) her zaman geçer.
 */
describe('TodayPanel görünürlük (2026-12-25)', () => {
  beforeEach(() => { vi.clearAllMocks(); try { localStorage.clear() } catch { /* yok */ } })

  it('seçim yok + konu var → AÇIK başlar; rozet en kötü ton (kritik alarm → danger)', async () => {
    api.me.today.mockResolvedValue({ success: true, data: { ...ZERO,
      certs: { count: 2, expired: 0, items: [{ domain: 'a.example.com', days: 5 }] },
      alerts: { count: 1, critical: 1, items: [{ id: 1, domain: 'b.example.com', type: 'HTTP_DOWN', level: 'CRITICAL' }] },
    } })
    render(<TodayPanel />)
    await screen.findByText(/3 konu ilgi bekliyor|3 items need attention/)
    expect(head()).toHaveAttribute('aria-expanded', 'true')
    expect(document.querySelector('[data-slot="today-grid"]')).not.toBeNull()
    expect(badge()).toHaveAttribute('data-tone', 'danger')
    expect(badge().textContent).toBe('3')
    // Açıkken başlıkta çip YOK (kartlar zaten görünür)
    expect(chips()).toHaveLength(0)
    // Çerçeve aynı görsel dil: açıkken data-state=open (birincil renk kenar)
    expect(document.querySelector('section.today')).toHaveAttribute('data-state', 'open')
  })

  it('saklı seçim "kapalı" → kapalı başlar; kart başına tonlu çip, başlık çipleri açıklama olarak okutur', async () => {
    try { localStorage.setItem('today-panel-open', 'false') } catch { /* yok */ }
    api.me.today.mockResolvedValue({ success: true, data: { ...ZERO,
      certs: { count: 4, expired: 1, items: [] },
      slow: { count: 2, items: [] },
    } })
    render(<TodayPanel />)
    await screen.findByText(/6 konu ilgi bekliyor|6 items need attention/)
    expect(head()).toHaveAttribute('aria-expanded', 'false')
    expect(document.querySelector('[data-slot="today-grid"]')).toBeNull()
    const list = chips()
    expect(list.map((c) => c.getAttribute('data-key'))).toEqual(['certs', 'slow'])
    expect(list[0]).toHaveAttribute('data-tone', 'danger')    // süresi dolmuş sertifika var
    expect(list[1]).toHaveAttribute('data-tone', 'warning')
    expect(list[0].textContent).toMatch(/4$/)
    expect(badge()).toHaveAttribute('data-tone', 'danger')
    const summary = document.querySelector('[data-slot="stats-toggle-summary"]')
    expect(head().getAttribute('aria-describedby')).toBe(summary.id)
    // Ad = başlık + özet cümlesi (çip metni ada karışmaz)
    expect(head()).toHaveAccessibleName(/^(Sizin için — bugün|For you — today)\s+(6 konu ilgi bekliyor|6 items need attention)$/)
    // Açınca çipler kalkar, seçim saklanır
    fireEvent.click(head())
    expect(head()).toHaveAttribute('aria-expanded', 'true')
    expect(chips()).toHaveLength(0)
    expect(localStorage.getItem('today-panel-open')).toBe('true')
  })

  it('saklı seçim "açık" → temizken de açık (seçim varsayılanı geçer)', async () => {
    try { localStorage.setItem('today-panel-open', 'true') } catch { /* yok */ }
    api.me.today.mockResolvedValue({ success: true, data: ZERO })
    render(<TodayPanel />)
    await screen.findByText(/Bugün ilgilenilecek bir şey yok|Nothing needs attention today/)
    expect(head()).toHaveAttribute('aria-expanded', 'true')
    expect(badge()).toHaveAttribute('data-tone', 'success')
  })

  it('yalnız bilgi tonlu kart (susturulmuş, uzun duraklatma yok) → rozet info; uyarı tonlu kart → warning', async () => {
    try { localStorage.setItem('today-panel-open', 'false') } catch { /* yok */ }
    api.me.today.mockResolvedValue({ success: true, data: { ...ZERO,
      quiet: { count: 1, maintenance: 1, paused: 0, paused_long: 0, exceptions: 0, items: [] },
    } })
    const { unmount } = render(<TodayPanel />)
    await screen.findByText(/1 konu ilgi bekliyor|1 items need attention/)
    expect(badge()).toHaveAttribute('data-tone', 'info')
    expect(chips()[0]).toHaveAttribute('data-tone', 'info')
    unmount()
    api.me.today.mockResolvedValue({ success: true, data: { ...ZERO, flapping: { count: 3, items: [] } } })
    render(<TodayPanel />)
    await screen.findByText(/3 konu ilgi bekliyor|3 items need attention/)
    expect(badge()).toHaveAttribute('data-tone', 'warning')
  })

  it('alarm okuma izni yok (alerts.visible=false) → alarm çipi YOK (bilinmeyen sayılmaz)', async () => {
    try { localStorage.setItem('today-panel-open', 'false') } catch { /* yok */ }
    api.me.today.mockResolvedValue({ success: true, data: { ...ZERO,
      alerts: { visible: false, count: 0, critical: 0, items: [] },
      stale: { count: 1, paused: 0, items: [] },
    } })
    render(<TodayPanel />)
    await screen.findByText(/1 konu ilgi bekliyor|1 items need attention/)
    expect(chips().map((c) => c.getAttribute('data-key'))).toEqual(['stale'])
  })

  it('todayCards: sıfır kart yok, haftalık eksik sayısı, izin yoksa alarm atlanır; veri yoksa boş', () => {
    expect(todayCards(null, t)).toEqual([])
    const cards = todayCards({ ...ZERO,
      alerts: { count: 2, critical: 0 },
      weekly: { count: 3, missing: 2, week: 37 },
      health: { count: 1, critical: 1 },
    }, t)
    expect(cards.map((c) => [c.key, c.count, c.tone])).toEqual([
      ['alerts', 2, 'warn'], ['health', 1, 'bad'], ['weekly', 2, 'warn'],
    ])
    expect(todayCards({ ...ZERO, alerts: { visible: false, count: 5 } }, t)).toEqual([])
  })
})
