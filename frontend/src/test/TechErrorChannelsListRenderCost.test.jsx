import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'
import { channel, overview } from './helpers/techErrorFixtures.js'

// Kanal listesi yazım maliyeti (inceleme 2026-12-25, performans): 60 kanallı listede aramaya yazmak her tuşta 50 satırın
// TAMAMINI eşzamanlı yeniden çiziyordu (4× CPU'da 8 harf ≈ 15,7 sn uzun görev). Satırlar artık `memo` + kararlı satır
// işleyicileri; liste ertelenmiş arama değeriyle süzülür. Satır başına bir kez çizilen TeamBadge sayaçla izlenir: listede
// KALAN satırlar yazarken yeniden çizilmez.
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    techErrors: {
      overview: vi.fn(), createChannel: vi.fn(), updateChannel: vi.fn(), deleteChannel: vi.fn(), reorderChannels: vi.fn(),
      reports: vi.fn(), createReport: vi.fn(), report: vi.fn(),
    },
  }),
}))
const badge = vi.hoisted(() => ({ renders: 0 }))
vi.mock('../components/ui/TeamBadge.jsx', () => ({
  default: function TeamBadgeCounter({ teamName }) {
    badge.renders += 1
    return <span data-slot="team-badge-counter">{teamName}</span>
  },
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import TechErrorReportsPage from '../components/techerror/TechErrorReportsPage.jsx'

const te = () => api.techErrors
const rows = () => document.querySelectorAll('[data-slot="te-channel-row"]')

function manyChannels() {
  const out = []
  for (let i = 1; i <= 60; i++) out.push(channel(i, `Kanal ${String(i).padStart(2, '0')} Mobil`, { sort_order: i }))
  return out
}

beforeEach(() => {
  vi.clearAllMocks()
  badge.renders = 0
  window.history.replaceState({}, '', '/?tab=channelreports')
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  te().overview.mockResolvedValue(overview(manyChannels()))
})

describe('kanal listesi — yazım maliyeti (inceleme 2026-12-25)', () => {
  it('aramaya yazmak listede kalan satırları yeniden çizmez; daralan liste doğru süzülür, işlem düğmeleri çalışır', async () => {
    render(<TechErrorReportsPage />)
    await screen.findByText('60 / 60 kanal gösteriliyor')
    expect(rows()).toHaveLength(50)
    const search = document.querySelector('[data-slot="te-search"]')
    // Her harf 60 kanalın hepsiyle eşleşir: görünen 50 satır değişmez → hiçbiri yeniden çizilmez
    const before = badge.renders
    for (const v of ['k', 'ka', 'kan', 'kana', 'kanal']) fireEvent.change(search, { target: { value: v } })
    await screen.findByText('60 / 60 kanal gösteriliyor')
    expect(rows()).toHaveLength(50)
    expect(badge.renders - before).toBe(0)
    // Daralan arama: liste ertelenmiş değerle süzülür (sonuç doğru), yeni satır yalnız ilk kez çizilen için sayılır
    fireEvent.change(search, { target: { value: 'kanal 07' } })
    await waitFor(() => expect(rows()).toHaveLength(1))
    expect(screen.getByText('1 / 60 kanal gösteriliyor')).toBeInTheDocument()
    // Kararlı işleyici, satırın GÖSTERDİĞİ kanalla çalışır: "Tüm raporlar" o kanalı açar
    te().reports.mockResolvedValue({ success: true, data: { channel: channel(7, 'Kanal 07 Mobil'), reports: [], default_period: { year: 2026, month: 9 } } })
    fireEvent.click(screen.getByRole('button', { name: 'Kanal 07 Mobil' }))
    await waitFor(() => expect(te().reports).toHaveBeenCalled())
    expect(Number(te().reports.mock.calls[0][0])).toBe(7)
  })
})
