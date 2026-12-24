import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, waitFor, fireEvent, act } from './test-utils.jsx'
import LevelChangesCard from '../components/pqc/levelChanges/LevelChangesCard.jsx'
import PqcLatestChange from '../components/pqc/levelChanges/PqcLatestChange.jsx'
import SslCheckerPanel from '../components/SslCheckerPanel.jsx'
import { healthyPreview } from './helpers/sslPreviewFixture.js'

/**
 * Kuantum seviye değişiklikleri (2026-12-24): Kuantum Geçişi kartı ve sertifika penceresinin "Son değişiklik" satırı.
 * Durumlar (yükleniyor / hazır / okunamadı + yeniden dene / boş / eski sunucu / yetki yok), tür süzgeci, alan adı
 * süzgeci (adresten ve açık sekmeye gelen olaydan), bilinmeyen hiçbir şey yeşil değil.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ pqc: { levelChanges: vi.fn() } }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'

const row = (over = {}) => ({
  id: 1, domain: 'odeme.example.com', team_id: 7, team_name: 'Dijital Kanallar', ug_team_id: null, ug_team_name: null,
  from_level: 'RISK', to_level: 'READY', kind: 'IMPROVE', changed_at: '2026-12-20T09:30:00',
  notify: { state: 'SENT', code: 'SENT', detailed: true, teams: [{ team_id: 7, team_name: 'Dijital Kanallar', mail: 'MEMBERS', members: 3, push: 3 }] },
  ...over,
})
const okRes = (rows, extra = {}) => ({ success: true, data: { rows, total: rows.length, truncated: false, ...extra } })

function navEvents() {
  const ev = []
  const h = (e) => ev.push(e.detail)
  window.addEventListener('sm:navigate', h)
  return { ev, off: () => window.removeEventListener('sm:navigate', h) }
}

const card = () => document.querySelector('[data-slot="pqp-level-changes"]')

describe('LevelChangesCard', () => {
  beforeEach(() => {
    api.pqc.levelChanges.mockReset()
    window.history.replaceState(null, '', '/?tab=quantum')
  })
  afterEach(() => {
    window.history.replaceState(null, '', '/')
  })

  it('satırları çizer: alan adı, takım, seviyeler, tür, bildirim ve takım sonucu; yalnız READY yeşil', async () => {
    api.pqc.levelChanges.mockResolvedValue(okRes([
      row(),
      row({ id: 2, domain: 'kart.example.com', from_level: 'READY', to_level: 'CRITICAL', kind: 'REGRESS',
        notify: { state: 'FAILED: x', code: 'FAILED', detailed: false, teams: [] } }),
    ]))
    render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(card()).toHaveAttribute('data-state', 'ok'))
    expect(api.pqc.levelChanges).toHaveBeenCalledWith(
      expect.objectContaining({ scope: 'mine', domain: null, kind: 'all', days: null, page: 0, size: 25 }),
      expect.objectContaining({ signal: expect.anything() }))
    const rows = document.querySelectorAll('[data-slot="pqp-lc-row"]')
    expect(rows).toHaveLength(2)
    expect(rows[0]).toHaveAttribute('data-kind', 'IMPROVE')
    expect(rows[0]).toHaveAttribute('data-notify', 'SENT')
    expect(rows[1]).toHaveAttribute('data-notify', 'FAILED')
    const levels = [...document.querySelectorAll('[data-slot="pqp-lc-level"]')]
    for (const b of levels) {
      if (b.getAttribute('data-level') === 'READY') expect(b.className).toMatch(/success/)
      else expect(b.className).not.toMatch(/success/)
    }
    // Düzelme rozeti yeşil değil (CRITICAL → RISK de düzelmedir); gerileme kırmızı
    const kinds = [...document.querySelectorAll('[data-slot="pqp-lc-kind"]')]
    expect(kinds[0].className).not.toMatch(/success/)
    expect(kinds[1].className).toMatch(/destructive/)
    expect(screen.getByText('Notified')).toBeInTheDocument()
    expect(document.querySelector('[data-slot="pqp-lc-team-notify"]'))
      .toHaveTextContent("no team address — e-mail sent to 3 members' personal addresses")
    // Eski satırın (ayrıntısız) takım cümlesi yok; başarısız bildirim kötü tonda
    expect(document.querySelectorAll('[data-slot="pqp-lc-team-notify"]')).toHaveLength(1)
    expect(document.querySelectorAll('[data-slot="pqp-lc-notify"]')[1]).toHaveAttribute('data-tone', 'bad')
  })

  it('alan adı sertifika penceresini açar', async () => {
    api.pqc.levelChanges.mockResolvedValue(okRes([row()]))
    render(<LevelChangesCard scope="mine" lang="en" />)
    const btn = await screen.findByRole('button', { name: 'Open the certificate window: odeme.example.com' })
    const { ev, off } = navEvents()
    try {
      fireEvent.click(btn)
      expect(ev.at(-1)).toEqual({ tab: 'dashboard', params: { domain: 'odeme.example.com', open: 'cert' } })
    } finally { off() }
  })

  it('tür süzgeci sunucuya gider ve adrese yazılır; boş tür metni ayrı', async () => {
    api.pqc.levelChanges.mockResolvedValueOnce(okRes([row()])).mockResolvedValue(okRes([]))
    render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(card()).toHaveAttribute('data-state', 'ok'))
    fireEvent.click(screen.getByRole('button', { name: 'Got worse' }))
    await waitFor(() => expect(api.pqc.levelChanges).toHaveBeenLastCalledWith(
      expect.objectContaining({ kind: 'regress', page: 0 }), expect.anything()))
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-lc-empty"]')).toBeTruthy())
    expect(document.querySelector('[data-slot="pqp-lc-empty"]')).toHaveTextContent('of this type')
    await waitFor(() => expect(window.location.search).toContain('pqp_lck=regress'))
  })

  it('okunamadı: "değişiklik yok" demez; yeniden dene tekrar okur', async () => {
    api.pqc.levelChanges.mockResolvedValueOnce({ success: false, status: 500 }).mockResolvedValue(okRes([row()]))
    render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(card()).toHaveAttribute('data-state', 'failed'))
    expect(screen.getByRole('alert')).toHaveTextContent("couldn't be read")
    expect(document.querySelector('[data-slot="pqp-lc-empty"]')).toBeNull()
    fireEvent.click(document.querySelector('[data-slot="pqp-lc-retry"]'))
    await waitFor(() => expect(card()).toHaveAttribute('data-state', 'ok'))
    expect(api.pqc.levelChanges).toHaveBeenCalledTimes(2)
  })

  it('ağ hatası da okunamadı sayılır', async () => {
    api.pqc.levelChanges.mockRejectedValue(new Error('net'))
    render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(card()).toHaveAttribute('data-state', 'failed'))
  })

  it.each([404, 405])('eski sunucu (%s): "bu sürümde yok", hata değil', async (status) => {
    api.pqc.levelChanges.mockResolvedValue({ success: false, status })
    render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(card()).toHaveAttribute('data-state', 'unsupported'))
    expect(screen.getByText('Not in this version')).toBeInTheDocument()
    expect(screen.queryByRole('alert')).toBeNull()
  })

  it('yetki yok (403) nötr bilgi', async () => {
    api.pqc.levelChanges.mockResolvedValue({ success: false, status: 403 })
    render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(card()).toHaveAttribute('data-state', 'forbidden'))
    expect(screen.queryByRole('alert')).toBeNull()
  })

  it('boş liste: son 90 gün metni; kesik sayım notu', async () => {
    api.pqc.levelChanges.mockResolvedValueOnce(okRes([]))
    const { unmount } = render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-lc-empty"]')).toHaveTextContent('last 90 days'))
    unmount()
    api.pqc.levelChanges.mockResolvedValueOnce(okRes([row()], { truncated: true, total: 10000 }))
    render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqp-lc-truncated"]')).toBeTruthy())
    expect(document.querySelector('[data-slot="pagination-bar"]')).toBeTruthy()
  })

  it('adresteki alan adı süzgeci: kapsam all + 400 gün, şerit kaldırılınca süzgeç düşer', async () => {
    window.history.replaceState(null, '', '/?tab=quantum&pqp_lcd=odeme.example.com')
    api.pqc.levelChanges.mockResolvedValue(okRes([row()]))
    render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(card()).toHaveAttribute('data-state', 'ok'))
    expect(api.pqc.levelChanges).toHaveBeenCalledWith(
      expect.objectContaining({ scope: 'all', domain: 'odeme.example.com', days: 400 }), expect.anything())
    expect(document.querySelector('[data-slot="pqp-lc-domain-filter"]')).toHaveTextContent('odeme.example.com')
    fireEvent.click(screen.getByRole('button', { name: 'Remove the domain filter' }))
    await waitFor(() => expect(api.pqc.levelChanges).toHaveBeenLastCalledWith(
      expect.objectContaining({ scope: 'mine', domain: null, days: null }), expect.anything()))
    expect(document.querySelector('[data-slot="pqp-lc-domain-filter"]')).toBeNull()
    await waitFor(() => expect(window.location.search).not.toContain('pqp_lcd'))
  })

  it('sekme açıkken gelen sm:tab-params olayı alan adı süzgecini kurar', async () => {
    api.pqc.levelChanges.mockResolvedValue(okRes([row()]))
    render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(card()).toHaveAttribute('data-state', 'ok'))
    act(() => { window.dispatchEvent(new CustomEvent('sm:tab-params', { detail: { pqp_lcd: 'kart.example.com' } })) })
    await waitFor(() => expect(api.pqc.levelChanges).toHaveBeenLastCalledWith(
      expect.objectContaining({ scope: 'all', domain: 'kart.example.com' }), expect.anything()))
    expect(document.querySelector('[data-slot="pqp-lc-domain-filter"]')).toHaveTextContent('kart.example.com')
  })

  it('geç gelen eski yanıt yeni süzgecin satırlarını ezmez', async () => {
    let resolveFirst
    api.pqc.levelChanges
      .mockImplementationOnce(() => new Promise((r) => { resolveFirst = r }))
      .mockResolvedValue(okRes([row({ id: 9, domain: 'yeni.example.com', kind: 'REGRESS', from_level: 'READY', to_level: 'RISK' })]))
    render(<LevelChangesCard scope="mine" lang="en" />)
    await waitFor(() => expect(api.pqc.levelChanges).toHaveBeenCalledTimes(1))
    fireEvent.click(screen.getByRole('button', { name: 'Got worse' }))
    await waitFor(() => expect(screen.getByText('yeni.example.com')).toBeInTheDocument())
    await act(async () => { resolveFirst(okRes([row({ domain: 'eski.example.com' })])) })
    expect(screen.queryByText('eski.example.com')).toBeNull()
    expect(screen.getByText('yeni.example.com')).toBeInTheDocument()
  })

  it('istemci ucu tanımıyorsa kart çizilmez', async () => {
    const saved = api.pqc.levelChanges
    try {
      api.pqc.levelChanges = undefined
      render(<LevelChangesCard scope="mine" lang="en" />)
      expect(card()).toBeNull()
    } finally { api.pqc.levelChanges = saved }
  })
})

describe('PqcLatestChange', () => {
  beforeEach(() => { api.pqc.levelChanges.mockReset() })

  it('son değişikliği, zamanı ve bildirim sonucunu söyler; bağlantı geçmişi süzülmüş açar', async () => {
    api.pqc.levelChanges.mockResolvedValue(okRes([row()]))
    const onLeave = vi.fn()
    render(<PqcLatestChange domain="odeme.example.com" onLeave={onLeave} />)
    const line = await waitFor(() => {
      const el = document.querySelector('[data-slot="pqc-cert-last-change"]')
      expect(el).toHaveAttribute('data-state', 'ok')
      return el
    })
    expect(api.pqc.levelChanges).toHaveBeenCalledWith(
      { scope: 'all', domain: 'odeme.example.com', size: 1, days: 400 }, expect.objectContaining({ signal: expect.anything() }))
    expect(line).toHaveTextContent('Last change:')
    expect(document.querySelector('[data-slot="pqc-cert-last-change-from"]')).toHaveAttribute('data-level', 'RISK')
    expect(document.querySelector('[data-slot="pqc-cert-last-change-to"]').className).toMatch(/success/)
    expect(document.querySelector('[data-slot="pqc-cert-last-change-notify"]')).toHaveAttribute('data-code', 'SENT')
    const { ev, off } = navEvents()
    try {
      fireEvent.click(document.querySelector('[data-slot="pqc-cert-last-change-open"]'))
      expect(onLeave).toHaveBeenCalledTimes(1)
      expect(ev.at(-1)).toEqual({ tab: 'quantum', params: { pqp_lcd: 'odeme.example.com' } })
    } finally { off() }
  })

  it('değişiklik yoksa söyler; okunamazsa "yok" demez; eski sunucu / yetki yok → hiçbir şey', async () => {
    api.pqc.levelChanges.mockResolvedValueOnce(okRes([]))
    const { unmount } = render(<PqcLatestChange domain="a.example.com" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqc-cert-last-change"]')).toHaveAttribute('data-state', 'none'))
    expect(document.querySelector('[data-slot="pqc-cert-last-change"]')).toHaveTextContent('400 days')
    unmount()

    api.pqc.levelChanges.mockResolvedValueOnce({ success: false, status: 502 })
    const r2 = render(<PqcLatestChange domain="a.example.com" />)
    await waitFor(() => expect(document.querySelector('[data-slot="pqc-cert-last-change"]')).toHaveAttribute('data-state', 'failed'))
    expect(document.querySelector('[data-slot="pqc-cert-last-change"]')).not.toHaveTextContent('400 days')
    r2.unmount()

    for (const status of [403, 404, 405]) {
      api.pqc.levelChanges.mockResolvedValueOnce({ success: false, status })
      const r = render(<PqcLatestChange domain="a.example.com" />)
      await waitFor(() => expect(api.pqc.levelChanges).toHaveBeenCalled())
      await waitFor(() => expect(document.querySelector('[data-slot="pqc-cert-last-change"]')).toBeNull())
      r.unmount()
    }
  })
})

describe('sertifika penceresi — Kuantum geçişi bölümündeki son değişiklik satırı', () => {
  beforeEach(() => { api.pqc.levelChanges.mockReset() })
  const line = () => document.querySelector('[data-slot="pqc-cert-last-change"]')

  it('pqcHistory verilince satır çizilir; verilmezse istek bile yok', async () => {
    api.pqc.levelChanges.mockResolvedValue(okRes([row()]))
    const data = healthyPreview({ domain: 'odeme.example.com', pqc_level: 'READY', pqc_reasons: [] })
    const { unmount } = render(<SslCheckerPanel data={data} pqcGuide pqcHistory={{ domain: 'odeme.example.com', onLeave: vi.fn() }} />)
    await waitFor(() => expect(line()).toHaveAttribute('data-state', 'ok'))
    expect(api.pqc.levelChanges).toHaveBeenCalledTimes(1)
    unmount()
    api.pqc.levelChanges.mockClear()
    render(<SslCheckerPanel data={data} pqcGuide />)
    expect(document.querySelector('[data-slot="pqc-cert-section"]')).not.toBeNull()
    expect(line()).toBeNull()
    expect(api.pqc.levelChanges).not.toHaveBeenCalled()
  })

  it('yüklenen sertifikada satır yok (ağ ölçümü değil)', () => {
    const data = healthyPreview({ domain: 'yuklenen-anahtar', via: 'upload', pqc_level: 'NOT_APPLICABLE', pqc_reasons: [] })
    render(<SslCheckerPanel data={data} pqcGuide pqcHistory={{ domain: 'yuklenen-anahtar' }} />)
    expect(line()).toBeNull()
    expect(api.pqc.levelChanges).not.toHaveBeenCalled()
  })
})
