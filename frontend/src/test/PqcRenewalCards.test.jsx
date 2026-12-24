import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, fireEvent } from './test-utils.jsx'
import { TR } from '../i18n/tr.js'

/**
 * Kuantum paket K-C (2026-12-24): "Yenilendi, hâlâ etkilenen" kartı, "Sertifika ömrü hazırlığı" kartı, eylem satırı
 * rozetleri ve sertifika penceresi satırları. Blok yoksa (eski sunucu) hiçbir şey çizilmez; bilinmeyen asla 0 ya da yeşil.
 */
const width = vi.hoisted(() => ({ value: 0 }))
vi.mock('../hooks/useElementWidth.js', async (orig) => {
  const real = await orig()
  return { ...real, useElementWidth: () => [() => {}, width.value] }
})
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  api: withApiFallback({ pqc: { certInsight: vi.fn() } }),
  formatDate: (s) => s || 'N/A',
  formatDateSec: (s) => s || '',
}))
import { api } from '../api/client'
import { LifetimeCard, RenewalRowBadges, RenewalTrapCard } from '../components/pqc/PqcRenewalCards.jsx'
import PqcCertInsight from '../components/pqc/PqcCertInsight.jsx'

const t = (k, ...a) => {
  const v = TR[k]
  if (typeof v !== 'string') return k
  return v.replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)]))
}
const slot = (s, root = document) => root.querySelector(`[data-slot="${s}"]`)
const slots = (s, root = document) => [...root.querySelectorAll(`[data-slot="${s}"]`)]

const LONG_TEAM = 'Dijital Kanallar ve Ödeme Sistemleri Uygulama Geliştirme Müdürlüğü (İstanbul)'

const trapBlock = (over = {}) => ({
  status: 'ok', history_days: 180, candidates: 5, count: 2, unknown: 1, not_renewed: 2, not_latest: 0,
  by_issuer: [{ issuer: 'WE1', candidates: 4, traps: 2, guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12', cutoff_days_left: 19, next: 'WE6–WE10' } },
    { issuer: 'Kurumsal Ara CA', candidates: 1, traps: 0, guidance: { code: 'GENERIC' } }],
  by_issuer_total: 3,
  top: [{ domain: 'odeme.example.com', port: 8443, team_id: 1, team_name: LONG_TEAM, tier: 1, issuer_cn: 'WE1',
    renewed_at: '2026-11-01T08:00:00Z', previous_not_after: '2026-12-01T00:00:00Z', not_after: '2027-02-01T00:00:00Z',
    guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12', cutoff_days_left: 3 }, ssl_pinned: true }],
  top_total: 2, top_truncated: true,
  ...over,
})
const lifeBlock = (over = {}) => ({
  status: 'ok', history_days: 180, history_readable: true, considered: 10, unknown: 2, excluded_private: 1, excluded_uploaded: 0,
  buckets: { le_47: 0, le_100: 2, le_200: 1, le_398: 5, over_398: 0 },
  regimes: [
    { key: 'r200', days: 200, from: '2026-03-15', in_force: true, fits: 3, over: 5 },
    { key: 'r100', days: 100, from: '2027-03-15', in_force: false, fits: 2, over: 6 },
    { key: 'r47', days: 47, from: '2029-03-15', in_force: false, fits: 0, over: 8 },
  ],
  cadence: { history: 6, validity: 2 },
  manual_likely: { count: 5, long_validity: 5, irregular: 1, no_history: 0 },
  workload: { current: 12, r200: 16, r100: 32, r47: 64, lower_bound: true },
  by_team: [{ team_id: 1, team_name: LONG_TEAM, total: 6, unknown: 0, fits: { r200: 2, r100: 1, r47: 0 }, manual_likely: 3,
    workload: { current: 7, r200: 12, r100: 24, r47: 48 } },
  { team_id: 2, team_name: 'B', total: 2, unknown: 2, fits: { r200: 0, r100: 0, r47: 0 }, manual_likely: 0,
    workload: { current: 0, r200: 0, r100: 0, r47: 0 } }],
  top: [{ domain: 'm.example', port: 443, team_id: 1, team_name: 'A', tier: 2, validity_days: 397, bucket: 'le_398',
    cadence_days: 365, cadence_source: 'history', manual_reasons: ['LONG_VALIDITY'],
    renewals: { current: 1, r200: 2, r100: 4, r47: 8 } }],
  top_total: 5, top_truncated: true,
  ...over,
})

describe('RenewalTrapCard', () => {
  it('blok yoksa (eski sunucu) hiçbir şey çizilmez', () => {
    const { container } = render(<RenewalTrapCard data={{ levels: {} }} lang="tr" t={t} />)
    expect(container.innerHTML).toBe('')
  })

  it('sayılar, veren CA rehberi + kesim günü, tuzaklı kayıt satırı ve sabitleme uyarısı', () => {
    const data = {
      renewal_trap: trapBlock(),
      pinned_affected: { count: 1, top: [{ domain: 'pin.example.com', team_id: 1, team_name: 'A', issuer_cn: 'WE1', chrome_p256_ca_link: 'INTERMEDIATE' }], truncated: false },
    }
    render(<RenewalTrapCard data={data} lang="tr" t={t} />)
    const card = slot('pqp-kc-trap')
    expect(card.getAttribute('data-state')).toBe('ok')
    expect(card.getAttribute('data-tone')).toBe('warning')
    expect(slot('pqp-kc-trap-count').textContent).toContain('2')
    expect(slot('pqp-kc-trap-count').getAttribute('data-tone')).toBe('warning')
    expect(slot('pqp-kc-history').textContent).toContain('180')
    const issuers = slots('pqp-kc-issuer')
    expect(issuers.map((e) => e.getAttribute('data-code'))).toEqual(['GTS_WE_P256', 'GENERIC'])
    expect(issuers[0].textContent).toContain('WE6–WE10')
    expect(issuers[0].textContent).toContain('12 Ocak 2027')
    expect(issuers[0].textContent).toContain(t('pqp.kc.cutoffDays', '19'))
    expect(slot('pqp-kc-cutoff', issuers[0]).getAttribute('data-tone')).toBe('warning')
    expect(slot('pqp-kc-cutoff', issuers[1])).toBeNull()
    expect(slot('pqp-kc-issuers-more')).not.toBeNull()
    const row = slot('pqp-kc-trap-row')
    expect(slot('pqp-kc-trap-open', row).textContent).toBe('odeme.example.com:8443')
    expect(row.textContent).toContain(LONG_TEAM)
    expect(slot('pqp-kc-trap-pinned', row)).not.toBeNull()
    expect(slot('pqp-kc-cutoff', row).getAttribute('data-tone')).toBe('danger')
    expect(slot('pqp-kc-trap-renewed', row).textContent).toContain('1 Kasım 2026')
    expect(slot('pqp-kc-trap-more').textContent).toContain('2')
    const pin = slot('pqp-kc-pinned')
    expect(pin.textContent).toContain(t('pqp.kc.ring.INTERMEDIATE'))
    expect(slots('pqp-kc-pinned-row')).toHaveLength(1)
    // ham anahtar yok
    expect(card.textContent).not.toMatch(/pqp\.|undefined|NaN/)
  })

  it('kayıt düğmesi sertifika penceresini açar', () => {
    const seen = []
    const h = (e) => seen.push(e.detail)
    window.addEventListener('sm:navigate', h)
    render(<RenewalTrapCard data={{ renewal_trap: trapBlock() }} lang="tr" t={t} />)
    fireEvent.click(slot('pqp-kc-trap-open'))
    window.removeEventListener('sm:navigate', h)
    expect(seen.at(-1)).toMatchObject({ tab: 'dashboard', params: { domain: 'odeme.example.com', open: 'cert' } })
  })

  it('geçmiş okunamadı: sayılar "—" (asla 0), liste yok, ton nötr', () => {
    render(<RenewalTrapCard data={{ renewal_trap: trapBlock({ status: 'unavailable', count: 0 }) }} lang="tr" t={t} />)
    const card = slot('pqp-kc-trap')
    expect(card.getAttribute('data-state')).toBe('unavailable')
    expect(card.getAttribute('data-tone')).toBe('neutral')
    expect(slot('pqp-kc-trap-unavailable')).not.toBeNull()
    expect(slot('pqp-kc-trap-count').textContent).toContain('—')
    expect(slot('pqp-kc-trap-count').textContent).not.toMatch(/\b0\b/)
    expect(slot('pqp-kc-trap-row')).toBeNull()
  })

  it('beş kutu: aday toplamı + dört durum, durumlar toplanınca adayı verir (NOT_LATEST dahil)', () => {
    render(<RenewalTrapCard data={{ renewal_trap: trapBlock({ candidates: 6, count: 2, not_renewed: 2, not_latest: 1, unknown: 1 }) }}
      lang="tr" t={t} />)
    const val = (s) => Number(slot(s).querySelector('.text-xl').textContent)
    expect(slot('pqp-kc-trap-notlatest').textContent).toContain(t('pqp.kc.tileNotLatest'))
    const states = ['pqp-kc-trap-count', 'pqp-kc-trap-notrenewed', 'pqp-kc-trap-notlatest', 'pqp-kc-trap-unknown']
    expect(states.reduce((a, s) => a + val(s), 0)).toBe(val('pqp-kc-trap-candidates'))
    expect(val('pqp-kc-trap-notlatest')).toBe(1)
  })

  it('aday 0 → sayaç kutuları yok, kısa bilgi satırı; sabitleme uyarısı yine çizilir', () => {
    render(<RenewalTrapCard data={{
      renewal_trap: trapBlock({ candidates: 0, count: 0, not_renewed: 0, not_latest: 0, unknown: 0, by_issuer: [], top: [] }),
      pinned_affected: { count: 1, top: [{ domain: 'pin.example.com', team_id: 1, team_name: 'A' }], truncated: false },
    }} lang="tr" t={t} />)
    const card = slot('pqp-kc-trap')
    expect(card.getAttribute('data-state')).toBe('empty')
    expect(card.getAttribute('data-tone')).toBe('neutral')
    expect(slot('pqp-kc-trap-empty').textContent).toBe(t('pqp.kc.trapNoCandidates'))
    expect(slot('pqp-kc-trap-candidates')).toBeNull()
    expect(slot('pqp-kc-trap-count')).toBeNull()
    expect(slot('pqp-kc-pinned')).not.toBeNull()
    expect(card.textContent).not.toMatch(/pqp\.|undefined|NaN/)
  })

  it('aday var tuzak yok → "tuzak yok" notu, ton nötr (yeşil değil)', () => {
    render(<RenewalTrapCard data={{ renewal_trap: trapBlock({ count: 0, top: [], top_total: 0, top_truncated: false }) }} lang="tr" t={t} />)
    expect(slot('pqp-kc-trap').getAttribute('data-tone')).toBe('neutral')
    expect(slot('pqp-kc-trap-none')).not.toBeNull()
  })
})

describe('LifetimeCard', () => {
  beforeEach(() => { width.value = 0 })

  it('blok yoksa hiçbir şey çizilmez', () => {
    const { container } = render(<LifetimeCard data={{}} lang="tr" t={t} />)
    expect(container.innerHTML).toBe('')
  })

  it('aşamalar, iş yükü "en az", elle tahmini, takım tablosu, tahmin rozeti', () => {
    render(<LifetimeCard data={{ scope: 'mine', lifetime: lifeBlock() }} lang="tr" t={t} />)
    const card = slot('pqp-kc-lifetime')
    expect(card.getAttribute('data-tone')).toBe('warning')
    expect(card.getAttribute('data-partial')).toBe('false')
    expect(slot('pqp-kc-estimate')).not.toBeNull()
    expect(slots('pqp-kc-regime').map((e) => e.getAttribute('data-key'))).toEqual(['r200', 'r100', 'r47'])
    expect(slots('pqp-kc-regime')[0].textContent).toContain('15 Mart 2026')
    const work = slots('pqp-kc-work')
    expect(work).toHaveLength(4)
    expect(work[3].textContent).toContain(t('pqp.kc.atLeast', '64'))
    expect(slot('pqp-kc-manual').textContent).toContain('5')
    expect(slots('pqp-kc-manual-reason').map((e) => e.getAttribute('data-code'))).toEqual(['LONG_VALIDITY', 'IRREGULAR', 'NO_HISTORY'])
    expect(card.querySelector('[data-layout]').getAttribute('data-layout')).toBe('table')
    const teams = slots('pqp-kc-team')
    expect(teams).toHaveLength(2)
    expect(teams[0].textContent).toContain(LONG_TEAM)
    // takım B: tüm kayıtları bilinmiyor → sığma / iş yükü "—", asla 0
    const cellsB = [...teams[1].querySelectorAll('td')].map((c) => c.textContent)
    expect(cellsB.slice(2, 5)).toEqual(['—', '—', '—'])
    expect(cellsB.slice(6)).toEqual(['—', '—', '—', '—'])
    expect(slot('pqp-kc-manual-row')).not.toBeNull()
    expect(slot('pqp-kc-manual-more')).not.toBeNull()
    expect(card.textContent).not.toMatch(/pqp\.|undefined|NaN/)
  })

  it('dar kapta takımlar kart olur, adlar sarar', () => {
    width.value = 400
    render(<LifetimeCard data={{ scope: 'mine', lifetime: lifeBlock() }} lang="tr" t={t} />)
    expect(slot('pqp-kc-lifetime').querySelector('[data-layout]').getAttribute('data-layout')).toBe('cards')
    const teams = slots('pqp-kc-team')
    expect(teams[0].tagName).toBe('LI')
    expect(teams[0].textContent).toContain(LONG_TEAM)
  })

  it('hiç ölçülen kayıt yok: "ölçülemedi" notu, aşama / iş yükü bölümü yok, ton nötr', () => {
    render(<LifetimeCard data={{ lifetime: lifeBlock({ considered: 3, unknown: 3, by_team: [], top: [] }) }} lang="tr" t={t} />)
    expect(slot('pqp-kc-lifetime').getAttribute('data-tone')).toBe('neutral')
    expect(slot('pqp-kc-life-none')).not.toBeNull()
    expect(slot('pqp-kc-regime')).toBeNull()
    expect(slot('pqp-kc-work')).toBeNull()
  })

  it('kısmi (geçmiş okunamadı) uyarısı', () => {
    render(<LifetimeCard data={{ lifetime: lifeBlock({ status: 'partial' }) }} lang="tr" t={t} />)
    expect(slot('pqp-kc-lifetime').getAttribute('data-partial')).toBe('true')
    expect(slot('pqp-kc-life-partial')).not.toBeNull()
  })

  it('elle tahmini listesi standart sayfalı: 25 satıra kadar çubuk yok, üstünde ilk sayfa 25 + çubuk, kapsam değişince 1. sayfa', () => {
    localStorage.clear()
    const mk = (n) => Array.from({ length: n }, (_, i) => ({
      domain: `m${i}.example`, port: 443, team_id: 1, team_name: 'A', validity_days: 397, manual_reasons: ['LONG_VALIDITY'],
    }))
    const block = (top) => lifeBlock({ by_team: [], top, top_total: top.length, top_truncated: false })
    const { unmount } = render(<LifetimeCard data={{ scope: 'mine', lifetime: block(mk(25)) }} lang="tr" t={t} />)
    expect(slots('pqp-kc-manual-row')).toHaveLength(25)
    expect(slot('pagination-bar')).toBeNull()
    expect(slot('pqp-kc-manual-toggle')).toBeNull()
    unmount()
    const top = mk(30)
    const { rerender } = render(<LifetimeCard data={{ scope: 'mine', lifetime: block(top) }} lang="tr" t={t} />)
    expect(slots('pqp-kc-manual-row')).toHaveLength(25)
    expect(slot('pagination-bar')).not.toBeNull()
    fireEvent.click(screen.getByRole('button', { name: /sonraki|next/i }))
    expect(slots('pqp-kc-manual-row')).toHaveLength(5)
    expect(slot('pqp-kc-manual-open').textContent).toBe('m25.example')
    rerender(<LifetimeCard data={{ scope: 'all', lifetime: block(top) }} lang="tr" t={t} />)
    expect(slots('pqp-kc-manual-row')).toHaveLength(25)
    expect(slot('pqp-kc-manual-open').textContent).toBe('m0.example')
  })

  it('elle tahmini satırı yıllık yenileme haritasını okur (sayı olarak, asla "—" yerine 0 değil)', () => {
    render(<LifetimeCard data={{ scope: 'mine', lifetime: lifeBlock() }} lang="tr" t={t} />)
    expect(slot('pqp-kc-manual-renewals').textContent).toBe(t('pqp.kc.cert.renewals', '1', '2', '4', '8'))
  })

  it('aşama kutusu "sonraki yenilemede sığmayacak" der (yürürlükteki sınırda eski sertifikalar da sayılır)', () => {
    render(<LifetimeCard data={{ scope: 'mine', lifetime: lifeBlock() }} lang="tr" t={t} />)
    expect(slots('pqp-kc-regime')[0].textContent).toContain(t('pqp.kc.regimeFits', '3', '5'))
    expect(slots('pqp-kc-regime')[0].textContent).toContain('sonraki yenilemede sığmayacak')
  })

  it('100 gün sınırını aşan yoksa bilgi tonu (yeşil değil)', () => {
    const regimes = lifeBlock().regimes.map((r) => ({ ...r, over: 0 }))
    render(<LifetimeCard data={{ lifetime: lifeBlock({ regimes }) }} lang="tr" t={t} />)
    expect(slot('pqp-kc-lifetime').getAttribute('data-tone')).toBe('info')
  })
})

describe('RenewalRowBadges', () => {
  it('alan yoksa (eski sunucu) hiçbir şey', () => {
    const { container } = render(<RenewalRowBadges row={{ domain: 'x' }} t={t} lang="tr" />)
    expect(container.innerHTML).toBe('')
  })
  it('tuzak + sabitleme + rehber', () => {
    render(<RenewalRowBadges row={{ renewal_trap: true, renewed_at: '2026-11-01T08:00:00Z', ssl_pinned_affected: true,
      issuer_guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12', cutoff_days_left: 19 } }} t={t} lang="tr" />)
    expect(slot('pqp-action-trap').textContent).toContain(t('pqp.kc.trapBadge'))
    expect(slot('pqp-action-pinned')).not.toBeNull()
    expect(slot('pqp-action-renewed').textContent).toContain('1 Kasım 2026')
    expect(slot('pqp-kc-guide', slot('pqp-action-guide')).getAttribute('data-code')).toBe('GTS_WE_P256')
  })
})

describe('PqcCertInsight', () => {
  beforeEach(() => { api.pqc.certInsight.mockReset() })

  const insight = (over = {}) => ({
    success: true,
    data: {
      domain: 'odeme.example.com', port: 443,
      trap: { state: 'TRAP', renewed_at: '2026-11-01T08:00:00Z', issuer_cn: 'WE1',
        guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12', cutoff_days_left: 19 }, history_days: 180, history_readable: true },
      pinning: { pinned: true, affected: true },
      lifetime: { known: true, validity_days: 90, bucket: 'le_100', fits: { r200: true, r100: true, r47: false },
        cadence_days: 60, cadence_source: 'history', manual_reasons: [], renewals: { current: 6.1, r200: 2, r100: 4, r47: 8 } },
      ...over,
    },
  })

  it('tek okuma; tuzak hükmü, rehber, sabitleme ve ömür satırları', async () => {
    api.pqc.certInsight.mockResolvedValue(insight())
    render(<PqcCertInsight domain="odeme.example.com" port={443} />)
    expect(slot('pqc-cert-kc').getAttribute('data-state')).toBe('loading')
    await waitFor(() => expect(slot('pqc-cert-kc')?.getAttribute('data-state')).toBe('ok'))
    expect(api.pqc.certInsight).toHaveBeenCalledTimes(1)
    expect(api.pqc.certInsight.mock.calls[0][0]).toEqual({ scope: 'all', domain: 'odeme.example.com', port: 443 })
    expect(slot('pqc-cert-kc-trap').getAttribute('data-state')).toBe('TRAP')
    expect(slot('pqp-kc-guide').getAttribute('data-code')).toBe('GTS_WE_P256')
    expect(slot('pqc-cert-kc-pinned')).not.toBeNull()
    expect(slots('pqc-cert-kc-fit').map((e) => e.getAttribute('data-fits'))).toEqual(['true', 'true', 'false'])
    // Pencere uygulama dilinde çizilir (testte varsayılan EN): en-GB ondalık noktası.
    expect(slot('pqc-cert-kc-renewals').textContent).toBe('Renewals per year: today ~6.1 · at 200 days 2 · at 100 days 4 · at 47 days 8')
    expect(slot('pqc-cert-kc').textContent).not.toMatch(/pqp\.|undefined|NaN/)
  })

  it('StrictMode çift efekti ikinci okuma atmaz: sürene katılır', async () => {
    api.pqc.certInsight.mockResolvedValue(insight())
    render(<PqcCertInsight domain="tek.example.com" port={443} />, { reactStrictMode: true })
    await waitFor(() => expect(slot('pqc-cert-kc')?.getAttribute('data-state')).toBe('ok'))
    expect(api.pqc.certInsight).toHaveBeenCalledTimes(1)
  })

  it('geçmiş bilinmiyor → "bilinmiyor" hükmü (asla "yenilenmedi"), ömür bilinmeyen sığma "unknown"', async () => {
    api.pqc.certInsight.mockResolvedValue(insight({
      trap: { state: 'UNKNOWN', history_days: 180, history_readable: false },
      pinning: { pinned: false, affected: false },
      lifetime: { known: true, validity_days: null, fits: {} },
    }))
    render(<PqcCertInsight domain="odeme.example.com" />)
    await waitFor(() => expect(slot('pqc-cert-kc-trap')).not.toBeNull())
    expect(slot('pqc-cert-kc-trap').getAttribute('data-state')).toBe('UNKNOWN')
    expect(slot('pqc-cert-kc-pinned')).toBeNull()
    expect(slots('pqc-cert-kc-fit').every((e) => e.getAttribute('data-fits') === 'unknown')).toBe(true)
  })

  it('okunamadı → sessiz not (asla "yok")', async () => {
    api.pqc.certInsight.mockResolvedValue({ success: false, status: 503 })
    render(<PqcCertInsight domain="odeme.example.com" />)
    await waitFor(() => expect(slot('pqc-cert-kc')?.getAttribute('data-state')).toBe('failed'))
  })

  it('ağ hatası da okunamadı sayılır', async () => {
    api.pqc.certInsight.mockRejectedValue(new Error('Failed to fetch'))
    render(<PqcCertInsight domain="odeme.example.com" />)
    await waitFor(() => expect(slot('pqc-cert-kc')?.getAttribute('data-state')).toBe('failed'))
    expect(slot('pqc-cert-kc').textContent).not.toMatch(/Failed to fetch/)
  })

  it.each([
    ['kayıt yok', { success: false, status: 404, code: 'PQC_CERT_NOT_FOUND' }],
    ['eski pod', { success: false, status: 404, code: 'NOT_FOUND' }],
    ['eski pod 405', { success: false, status: 405 }],
    ['yetki yok', { success: false, status: 403 }],
  ])('%s → hiçbir şey çizilmez', async (_, res) => {
    api.pqc.certInsight.mockResolvedValue(res)
    render(<PqcCertInsight domain="odeme.example.com" />)
    await waitFor(() => expect(slot('pqc-cert-kc')).toBeNull())
    expect(api.pqc.certInsight).toHaveBeenCalledTimes(1)
  })

  it('gösterilecek bir şey yoksa (aday değil, sabitleme yok, ömür bilinmiyor) hiçbir şey', async () => {
    api.pqc.certInsight.mockResolvedValue(insight({
      trap: { state: 'NOT_CANDIDATE' }, pinning: { affected: false }, lifetime: { known: false },
    }))
    render(<PqcCertInsight domain="odeme.example.com" />)
    await waitFor(() => expect(slot('pqc-cert-kc')).toBeNull())
  })
})
