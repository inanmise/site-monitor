import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'
import PqcPage from '../components/pqc/PqcPage.jsx'
import { PQC_REASONS } from '../components/pqc/pqcModel.js'
import { pqcOverview } from '../../e2e/support/pqcMocks.js'

/**
 * Kuantum Geçişi analiz sayfası (paket D): yükleme / hata / yetki yok / boş durumları, kutucuk ve takım bağlantıları
 * Tüm Sertifikalar'ı aynı süzgeçle açar, kapsam anahtarı sunucuya gider, yenileme fresh ister, eski yanıt düşer.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ pqc: { overview: vi.fn() } }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'

function navEvents() {
  const ev = []
  const h = (e) => ev.push(e.detail)
  window.addEventListener('sm:navigate', h)
  return { ev, off: () => window.removeEventListener('sm:navigate', h) }
}

describe('PqcPage', () => {
  beforeEach(() => {
    api.pqc.overview.mockReset()
  })

  it('özeti çizer: geri sayım, hüküm, kutucuklar, nedenler, takımlar, eylem listesi', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview() })
    render(<PqcPage />)
    const page = await screen.findByText('94 days left')
    expect(page).toBeInTheDocument()
    expect(api.pqc.overview).toHaveBeenCalledWith({ scope: 'mine', fresh: false }, expect.objectContaining({ signal: expect.anything() }))
    const hero = document.querySelector('[data-slot="pqp-hero"]')
    expect(hero).toHaveAttribute('data-verdict', 'critical')
    expect(screen.getByText('Chrome P-256 CA rule: 15 March 2027')).toBeInTheDocument()
    const tiles = [...document.querySelectorAll('[data-slot="pqp-tile"]')]
    expect(tiles.map((t) => t.getAttribute('data-level'))).toEqual(['CRITICAL', 'RISK', 'PARTIAL', 'READY', 'UNKNOWN', 'NOT_APPLICABLE'])
    expect(tiles[0]).toHaveAttribute('data-count', '3')
    expect(document.querySelectorAll('[data-slot="pqp-reason"]')).toHaveLength(PQC_REASONS.length)
    expect(document.querySelectorAll('[data-slot="pqp-team"]')).toHaveLength(3)
    expect(screen.getByText('No team')).toBeInTheDocument()
    expect(document.querySelectorAll('[data-slot="pqp-action"]')).toHaveLength(2)
    expect(document.querySelector('[data-slot="pqp-actions-more"]')).toHaveTextContent('2')
    // Tüm takımlar anahtarı yalnız sunucu `visible_to_all` dediğinde
    expect(document.querySelector('[data-slot="team-scope-switch"]')).not.toBeNull()
  })

  it('kutucuk, takım ve "tümünü aç" Tüm Sertifikalar\'ı aynı süzgeçle açar', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview() })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    const { ev, off } = navEvents()
    try {
      fireEvent.click(document.querySelector('[data-slot="pqp-tile"][data-level="RISK"]'))
      expect(ev.at(-1)).toEqual({ tab: 'all', params: { c_pq: 'RISK', c_scope: 'mine', c_sort: 'pqc|asc' } })
      const links = document.querySelectorAll('[data-slot="pqp-team-link"]')
      fireEvent.click(links[0])
      expect(ev.at(-1)).toEqual({ tab: 'all', params: { c_team: '41', c_scope: 'mine', c_sort: 'pqc|asc' } })
      fireEvent.click(links[2])
      expect(ev.at(-1)).toEqual({ tab: 'all', params: { c_team: '__none__', c_scope: 'mine', c_sort: 'pqc|asc' } })
      fireEvent.click(document.querySelector('[data-slot="pqp-actions-all"]'))
      expect(ev.at(-1)).toEqual({ tab: 'all', params: { c_scope: 'mine', c_sort: 'pqc|asc' } })
      fireEvent.click(document.querySelectorAll('[data-slot="pqp-action-open"]')[1])
      expect(ev.at(-1)).toEqual({ tab: 'dashboard', params: { domain: 'odeme.example.com', open: 'cert' } })
      expect(document.querySelectorAll('[data-slot="pqp-action-open"]')[1]).toHaveTextContent('odeme.example.com:8443')
    } finally { off() }
  })

  it('kapsam anahtarı scope=all ister, bağlantılar c_scope taşır; yenile fresh ister', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview() })
    render(<PqcPage />)
    await screen.findByText('94 days left')
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview({ scope: 'all' }) })
    fireEvent.click(within(document.querySelector('[data-slot="team-scope-switch"]')).getByRole('button', { name: /All teams/ }))
    await waitFor(() => expect(api.pqc.overview).toHaveBeenLastCalledWith({ scope: 'all', fresh: false }, expect.anything()))
    await screen.findByText('94 days left')
    const { ev, off } = navEvents()
    try {
      fireEvent.click(document.querySelector('[data-slot="pqp-tile"][data-level="CRITICAL"]'))
      expect(ev.at(-1).params).toEqual({ c_pq: 'CRITICAL', c_scope: 'all', c_sort: 'pqc|asc' })
    } finally { off() }
    fireEvent.click(document.querySelector('[data-slot="pqp-refresh"]'))
    await waitFor(() => expect(api.pqc.overview).toHaveBeenLastCalledWith({ scope: 'all', fresh: true }, expect.anything()))
  })

  it('okunamayan yanıt → hata + yeniden dene; 403 → erişim yok; yenileme hatası eski veriyi uyarıyla korur', async () => {
    api.pqc.overview.mockResolvedValueOnce({ success: false, status: 500 })
    const { unmount } = render(<PqcPage />)
    expect(await screen.findByText("The quantum transition summary couldn't be read")).toBeInTheDocument()
    expect(document.querySelector('[data-slot="pqp-tile"]')).toBeNull()
    api.pqc.overview.mockResolvedValueOnce({ success: true, data: pqcOverview() })
    fireEvent.click(document.querySelector('[data-slot="pqp-retry"]'))
    await screen.findByText('94 days left')
    api.pqc.overview.mockResolvedValueOnce({ success: false, status: 0 })
    fireEvent.click(document.querySelector('[data-slot="pqp-refresh"]'))
    expect(await screen.findByText(/The last refresh failed/)).toBeInTheDocument()
    expect(screen.getByText('94 days left')).toBeInTheDocument()
    unmount()

    api.pqc.overview.mockResolvedValueOnce({ success: false, errorInfo: { status: 403 } })
    render(<PqcPage />)
    expect(await screen.findByText("You don't have access to this page")).toBeInTheDocument()
  })

  it('boş kapsam: kutucuklar sıfır, ayrıntı kartları yok, hiçbir şey yeşil değil', async () => {
    api.pqc.overview.mockResolvedValue({ success: true, data: pqcOverview({
      total: 0, network_total: 0, levels: { CRITICAL: 0, RISK: 0, PARTIAL: 0, READY: 0, UNKNOWN: 0, NOT_APPLICABLE: 0 },
      by_team: [], top: [], top_total: 0, top_truncated: false, visible_to_all: false }) })
    render(<PqcPage />)
    expect(await screen.findByText('No monitored certificates')).toBeInTheDocument()
    expect(document.querySelector('[data-slot="pqp-hero"]')).toHaveAttribute('data-verdict', 'empty')
    expect(document.querySelector('[data-slot="pqp-reasons"]')).toBeNull()
    const ready = document.querySelector('[data-slot="pqp-tile"][data-level="READY"]')
    expect(ready.className).not.toMatch(/text-success/)
    expect(document.querySelector('[data-slot="team-scope-switch"]')).toBeNull()
  })

  it('pqp_tv=rank adres satırında kalır: takım puanı henüz gelmemiş yanıt anahtarı silmez', async () => {
    window.history.replaceState(null, '', '/?tab=quantum&pqp_tv=rank')
    const base = pqcOverview()
    const unscored = { ...base, by_team: (base.by_team || []).map(({ score, score_decided, score_unknown, ...r }) => r) }
    api.pqc.overview.mockResolvedValue({ success: true, data: unscored })
    render(<PqcPage />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-page"]')).toHaveAttribute('data-state', 'ok'))
    await new Promise((r) => setTimeout(r, 20))
    expect(new URL(window.location.href).searchParams.get('pqp_tv')).toBe('rank')
    window.history.replaceState(null, '', '/')
  })

  it('geç gelen eski yanıt yenisini ezmez', async () => {
    let resolveFirst
    api.pqc.overview.mockImplementationOnce(() => new Promise((r) => { resolveFirst = r }))
    render(<PqcPage />)
    api.pqc.overview.mockResolvedValueOnce({ success: true, data: pqcOverview({ days_left: 50 }) })
    fireEvent.click(document.querySelector('[data-slot="pqp-refresh"]'))
    await screen.findByText('50 days left')
    resolveFirst({ success: true, data: pqcOverview({ days_left: 94 }) })
    await new Promise((r) => setTimeout(r, 20))
    expect(screen.getByText('50 days left')).toBeInTheDocument()
    expect(screen.queryByText('94 days left')).toBeNull()
  })
})
