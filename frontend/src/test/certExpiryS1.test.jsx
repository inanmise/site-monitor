import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, fireEvent, within } from './test-utils.jsx'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
const noc = vi.hoisted(() => ({ answer: { nocNotify: false, done: () => {} } }))
vi.mock('../components/noc/forms/useNocSaveConfirm.jsx', () => ({
  useNocSaveConfirm: () => ({ ask: async () => noc.answer, dialog: null }),
}))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateOnly: (s) => String(s ?? '').slice(0, 10),
  api: withApiFallback({
    admin: { getRegistrableCoverage: vi.fn() },
    monitoring: { createDomainMonitor: vi.fn(), monitorDefaults: vi.fn() },
  }),
}))
import { api } from '../api/client'
import {
  BULK_MAX, coverageResult, createBody, defaultTeamOf, failureText, isUncovered, summaryTone, teamNameOf, visibleItems,
} from '../components/certexpiry/registrableCoverageModel.js'
import {
  STAT_KEYS, daysMeter, hasRenewBy, istanbulToday, matchesStat, renewByOf, startByOf, startsToday, summarise,
} from '../components/renewal/renewalModel.js'
import { lastKnownDays, reasonsOf, urgencyRank, sortItems, groupOf } from '../pages/warnings/warningsModel.js'
import { CertIntervalNote, CertLastKnownNote } from '../components/certcard/CertCardParts.jsx'
import { StartByLine } from '../components/renewal/AdviceParts.jsx'
import RegistrableCoverageCard from '../components/certexpiry/RegistrableCoverageCard.jsx'

beforeEach(() => {
  localStorage.setItem('site-monitor-lang', 'tr')
  vi.clearAllMocks()
})

// ── Madde 3: kayıt alanı kapsaması modeli ─────────────────────────────────────────────────────────────────────────

describe('registrableCoverageModel', () => {
  it('yanıt sınıfı: ok yalnız items dizisiyle; 404/405 eski sürüm, 403 yetkisiz, diğerleri okunamadı (asla "izleniyor")', () => {
    expect(coverageResult({ success: true, data: { items: [], summary: {} } }).status).toBe('ok')
    expect(coverageResult({ success: true, data: [] }).status).toBe('failed')
    expect(coverageResult({ success: false, status: 404 }).status).toBe('unsupported')
    expect(coverageResult({ success: false, status: 405 }).status).toBe('unsupported')
    expect(coverageResult({ success: false, status: 403 }).status).toBe('forbidden')
    expect(coverageResult({ success: false, status: 503, code: 'DB_UNAVAILABLE' }).status).toBe('failed')
    expect(coverageResult(null).status).toBe('failed')
  })

  it('özet tonu: bilinmeyen gri, boş envanter ayrı, izlenmeyen yoksa ok, en yakın ≤ 30 gün kritik', () => {
    expect(summaryTone(null)).toBe('unknown')
    expect(summaryTone({})).toBe('unknown')
    expect(summaryTone({ total: 0, unmonitored: 0 })).toBe('empty')
    expect(summaryTone({ total: 3, unmonitored: 0 })).toBe('ok')
    expect(summaryTone({ total: 3, unmonitored: 1, nearest_unmonitored_days: 30 })).toBe('bad')
    expect(summaryTone({ total: 3, unmonitored: 1, nearest_unmonitored_days: 31 })).toBe('warn')
    expect(summaryTone({ total: 3, unmonitored: 1, nearest_unmonitored_days: null })).toBe('warn')
  })

  it('görünür liste, varsayılan takım, takım adı', () => {
    const items = [{ registrable: 'a', state: 'none' }, { registrable: 'b', state: 'monitored' }, { registrable: 'c', state: 'paused' }]
    expect(visibleItems(items, false).map((i) => i.registrable)).toEqual(['a', 'c'])
    expect(visibleItems(items, true)).toHaveLength(3)
    expect(visibleItems(null, false)).toEqual([])
    expect(isUncovered({ state: 'monitored_other' })).toBe(false)
    expect(defaultTeamOf({ create_team_ids: [5, 7] })).toBe(5)
    expect(defaultTeamOf({ create_team_ids: [] })).toBeNull()
    expect(teamNameOf({ teams: [{ id: 5, name: 'Takım A' }] }, 5)).toBe('Takım A')
    expect(teamNameOf({ teams: [] }, 5)).toBeNull()
  })

  it('oluşturma gövdesi: mevcut alan adı ucunun sözleşmesi, varsayılanlar yalnız sayıysa', () => {
    const body = createBody({ registrable: 'ornek.com.tr' }, {
      teamId: 3, groupName: ' Ödeme ', tags: ' kayit-alani ', nocNotify: true,
      defaults: { intervalSeconds: 86400, warningDays: 30, criticalDays: 'x', thresholds: '60,30' },
    })
    expect(body).toEqual({
      name: 'ornek.com.tr', domain: 'ornek.com.tr', teamId: 3, groupName: 'Ödeme', tags: 'kayit-alani', nocNotify: true,
      intervalSeconds: 86400, warningDays: 30, thresholdsCsv: '60,30',
    })
    expect(createBody({ registrable: 'x.com' }, { teamId: 1, groupName: 'G', tags: 't' })).not.toHaveProperty('nocNotify')
    expect(failureText({ error: ' sunucu metni ' }, 'yedek')).toBe('sunucu metni')
    expect(failureText({}, 'yedek')).toBe('yedek')
    expect(BULK_MAX).toBe(50)
  })
})

// ── Madde 10: en geç başlama günü ─────────────────────────────────────────────────────────────────────────────────

describe('renewalModel — en geç başlama günü', () => {
  it('İstanbul günü tarayıcı diliminden bağımsız (UTC 21:30 → ertesi gün)', () => {
    expect(istanbulToday(new Date('2026-12-03T21:30:00Z'))).toBe('2026-12-04')
    expect(istanbulToday(new Date('2026-12-03T20:59:59Z'))).toBe('2026-12-03')
  })

  it('renew_by okuma, başlama durumu ve özet sayısı', () => {
    const today = '2026-12-03'
    expect(renewByOf({ renew_by: '2026-12-10' })).toBe('2026-12-10')
    expect(renewByOf({ renew_by: '2026-12-10T00:00:00' })).toBe('2026-12-10')
    expect(renewByOf({ renew_by: 'bozuk' })).toBeNull()
    expect(renewByOf({})).toBeNull()
    expect(startByOf({ renew_by: '2026-12-01' }, today)).toEqual({ key: 'late', date: '2026-12-01' })
    expect(startByOf({ renew_by: today }, today)).toEqual({ key: 'today', date: today })
    expect(startByOf({ renew_by: '2026-12-20' }, today)).toEqual({ key: 'by', date: '2026-12-20' })
    expect(startByOf({}, today)).toBeNull()
    expect(startsToday({ renew_by: today }, today)).toBe(true)
    expect(startsToday({ renew_by: '2026-12-04' }, today)).toBe(false)
    expect(startsToday({}, today)).toBe(false)
    expect(STAT_KEYS).toContain('startToday')
    expect(matchesStat({ renew_by: '2026-11-30' }, 'startToday', new Map(), today)).toBe(true)
    const advice = [
      { domain: 'a', priority: 'HIGH', renew_by: '2026-12-01' },
      { domain: 'b', priority: 'MEDIUM', renew_by: '2026-12-25' },
      { domain: 'c', priority: 'LOW' },
    ]
    expect(summarise(advice, new Map(), today).startToday).toBe(1)
    expect(hasRenewBy(advice)).toBe(true)
    expect(hasRenewBy([{ domain: 'c' }])).toBe(false)
  })

  it('gün çubuğu satırın window_days değerini kullanır (60 altıysa 60)', () => {
    expect(daysMeter({ code: 'EXPIRING_INFO', days_remaining: 70, window_days: 90 }).max).toBe(90)
    expect(daysMeter({ code: 'EXPIRING_INFO', days_remaining: 70, window_days: 40 }).max).toBe(60)
    expect(daysMeter({ code: 'EXPIRING_INFO', days_remaining: 70 }).max).toBe(60)
    expect(daysMeter({ code: 'EXPIRING_INFO', days_remaining: 70, window_days: 90 }).value).toBe(70)
  })
})

// ── Madde 1: son görülen sertifika (Uyarılar modeli) ─────────────────────────────────────────────────────────────

describe('warningsModel.lastKnownDays', () => {
  it('yalnız hatalı satırda ve sayıysa; aksi bilinmiyor (null, asla 0)', () => {
    expect(lastKnownDays({ status: 'error', last_known_days: 5 })).toBe(5)
    expect(lastKnownDays({ status: 'error', last_known_days: -2 })).toBe(-2)
    expect(lastKnownDays({ status: 'valid', last_known_days: 5 })).toBeNull()
    expect(lastKnownDays({ status: 'error' })).toBeNull()
    expect(lastKnownDays({ status: 'error', last_known_days: '5' })).toBeNull()
  })

  it('gerekçe: hata + son görülen (gün, görüldüğü an, ton); dolmuş son görülen en acil kümede', () => {
    const r = { domain: 'down.example.com', status: 'error', last_known_days: 3, last_known_seen_at: '2026-11-28T08:00:00' }
    const reasons = reasonsOf(r, {})
    expect(reasons.map((x) => x.key)).toEqual(['error', 'lastKnown'])
    expect(reasons[1]).toMatchObject({ tone: 'bad', n: 3, seen: '2026-11-28T08:00:00' })
    expect(reasonsOf({ status: 'error', last_known_days: 20 }, {})[1]).toMatchObject({ key: 'lastKnown', tone: 'warn' })
    expect(reasonsOf({ status: 'error', last_known_days: 90 }, {})[1]).toMatchObject({ key: 'lastKnown', tone: 'info' })
    expect(reasonsOf({ status: 'error', last_known_days: -1 }, {})[1].key).toBe('lastKnownExpired1')
    expect(reasonsOf({ status: 'error', last_known_days: -4 }, {})[1]).toMatchObject({ key: 'lastKnownExpired', n: 4 })
    expect(reasonsOf({ status: 'error', last_known_days: 0 }, {})[1].key).toBe('lastKnownToday')
    expect(reasonsOf({ status: 'error' }, {}).map((x) => x.key)).toEqual(['error'])
    expect(groupOf(r, {})).toBe('now')
    expect(urgencyRank({ status: 'error', last_known_days: -2 }, {})).toBe(0)
    expect(urgencyRank({ status: 'error', last_known_days: 5 }, {})).toBe(1)
    expect(urgencyRank({ status: 'error', last_known_days: 8 }, {})).toBe(3)
    expect(urgencyRank({ status: 'error' }, {})).toBe(3)
  })

  it('gün sırası: hatalı satır son görülen sertifikanın gününe göre, bilinmeyen sonda', () => {
    const item = (domain, row) => ({ row: { domain, ...row }, group: 'now', rank: 3 })
    const items = [
      item('unknown.example.com', { status: 'error' }),
      item('later.example.com', { status: 'error', last_known_days: 40 }),
      item('ok.example.com', { status: 'valid', days_remaining: 10 }),
      item('soon.example.com', { status: 'error', last_known_days: 2 }),
    ]
    expect(sortItems(items, 'expiry').map((i) => i.row.domain))
      .toEqual(['soon.example.com', 'ok.example.com', 'later.example.com', 'unknown.example.com'])
  })
})

// ── Kart parçaları ──────────────────────────────────────────────────────────────────────────────────────────────

describe('CertLastKnownNote / CertIntervalNote / StartByLine', () => {
  it('son görülen: hatalı satırda "son görülen" + görüldüğü gün; geçerli satırda ve gün yokken çizilmez; ton asla yeşil değil', () => {
    const { container, rerender } = render(<CertLastKnownNote cert={{ status: 'error', last_known_days: 3,
      last_known_not_after: '2026-12-06T10:00:00', last_known_seen_at: '2026-11-28T08:00:00' }} />)
    const note = container.querySelector('[data-slot="cert-last-known"]')
    expect(note).toHaveAttribute('data-days', '3')
    expect(note.textContent).toContain('Son görülen sertifika: 3 gün kaldı')
    expect(note.textContent).toMatch(/28.11.2026/)
    expect(note.className).not.toMatch(/success|green|emerald/)
    expect(note.className).toMatch(/destructive/)
    rerender(<CertLastKnownNote cert={{ status: 'error', last_known_days: -1 }} />)
    expect(container.textContent).toContain('1 gün önce doldu')
    rerender(<CertLastKnownNote cert={{ status: 'error', last_known_days: 0 }} />)
    expect(container.textContent).toContain('bugün bitiyor')
    rerender(<CertLastKnownNote cert={{ status: 'error', last_known_days: 120 }} />)
    expect(container.querySelector('[data-slot="cert-last-known"]').className).toMatch(/muted/)
    rerender(<CertLastKnownNote cert={{ status: 'valid', last_known_days: 3 }} />)
    expect(container.querySelector('[data-slot="cert-last-known"]')).toBeNull()
    rerender(<CertLastKnownNote cert={{ status: 'error' }} />)
    expect(container.querySelector('[data-slot="cert-last-known"]')).toBeNull()
  })

  it('sıklaştırma notu: bilinen nedenler; bilinmeyen neden ve tanımsız aralık ham anahtar basmaz', () => {
    const { container, rerender } = render(<CertIntervalNote cert={{ interval_tightened: 'expiry', check_interval_hours: 24 }} />)
    const n = container.querySelector('[data-slot="cert-interval-tightened"]')
    expect(n).toHaveAttribute('data-reason', 'expiry')
    expect(n.textContent).toContain('Yaklaşan bitiş nedeniyle saatlik kontrol ediliyor.')
    expect(n.textContent).toContain('kayıtlı sıklık')
    rerender(<CertIntervalNote cert={{ interval_tightened: 'error', check_interval_hours: 3 }} />)
    expect(container.textContent).toContain('Son kontrol hatalı')
    expect(container.textContent).not.toContain('inv.interval')
    expect(container.textContent).not.toContain('kayıtlı sıklık')
    rerender(<CertIntervalNote cert={{ interval_tightened: 'weird' }} />)
    expect(container.querySelector('[data-slot="cert-interval-tightened"]')).toBeNull()
    rerender(<CertIntervalNote cert={{}} />)
    expect(container.querySelector('[data-slot="cert-interval-tightened"]')).toBeNull()
  })

  it('en geç başlama satırı: durum ve gün; gün yoksa hiçbir şey', () => {
    const t = (k, d) => `${k}|${d}`
    const { container, rerender } = render(<StartByLine start={{ key: 'late', date: '2026-12-01' }} t={t} formatDay={(d) => `G:${d}`} />)
    const el = container.querySelector('[data-slot="rn-start-by"]')
    expect(el).toHaveAttribute('data-state', 'late')
    expect(el.textContent).toBe('renewal.startBy.late|G:2026-12-01')
    expect(el.className).toMatch(/destructive/)
    rerender(<StartByLine start={null} t={t} formatDay={(d) => d} />)
    expect(container.querySelector('[data-slot="rn-start-by"]')).toBeNull()
  })
})

// ── Kapsam kartı + oluşturma ────────────────────────────────────────────────────────────────────────────────────

const LONG_TEAM = 'Ödeme Kanalları ve Kurumsal Entegrasyon Hizmetleri (Uzun Bölüm Adı / Birim)'
const item = (registrable, extra = {}) => ({
  registrable, state: 'none', expiry: '2027-01-10T00:00:00', days: 38, registrar: 'Registrar A', host_count: 2,
  hosts: [{ id: 1, domain: `api.${registrable}`, team_id: 1 }, { id: 2, domain: `www.${registrable}`, team_id: 1 }],
  teams: [{ id: 1, name: LONG_TEAM, role: 'sy' }], create_team_ids: [1], can_create: true, default_group: 'Ödeme', ...extra,
})
const okCoverage = (items, summary = {}) => ({ success: true, data: { items, truncated: false, summary: {
  total: items.length, monitored: 0, monitored_other: 0, paused: 0, unmonitored: items.length,
  nearest_unmonitored_days: 12, nearest_unmonitored: items[0]?.registrable ?? null, unknown_expiry: 0, unresolvable_hosts: 0, ...summary,
} } })

describe('RegistrableCoverageCard', () => {
  it('okuma hatası "izleniyor" demez: okunamadı + yeniden dene; ikinci okuma başarılıysa özet', async () => {
    api.admin.getRegistrableCoverage
      .mockResolvedValueOnce({ success: false, status: 503, code: 'DB_UNAVAILABLE' })
      .mockResolvedValueOnce(okCoverage([item('ornek.com.tr')]))
    render(<RegistrableCoverageCard />)
    const card = await waitFor(() => {
      const c = document.querySelector('[data-slot="reg-coverage"]')
      expect(c).toHaveAttribute('data-state', 'failed')
      return c
    })
    expect(card).toHaveAttribute('data-tone', 'unknown')
    fireEvent.click(card.querySelector('[data-slot="reg-coverage-retry"]'))
    await waitFor(() => expect(card).toHaveAttribute('data-state', 'ok'))
    expect(card).toHaveAttribute('data-tone', 'bad')
    expect(card.querySelector('[data-slot="reg-coverage-summary"]').textContent).toContain('1 kayıt alanının kayıt bitişi izlenmiyor')
    expect(api.admin.getRegistrableCoverage).toHaveBeenLastCalledWith(true)
  })

  it('eski sunucu (404) ve yetkisizlik (403) kartı hiç çizmez', async () => {
    api.admin.getRegistrableCoverage.mockResolvedValueOnce({ success: false, status: 404 })
    const { container, unmount } = render(<RegistrableCoverageCard />)
    await waitFor(() => expect(api.admin.getRegistrableCoverage).toHaveBeenCalled())
    await waitFor(() => expect(container.querySelector('[data-slot="reg-coverage"]')).toBeNull())
    unmount()
    api.admin.getRegistrableCoverage.mockResolvedValueOnce({ success: false, status: 403 })
    const r2 = render(<RegistrableCoverageCard />)
    await waitFor(() => expect(r2.container.querySelector('[data-slot="reg-coverage"]')).toBeNull())
  })

  it('hepsi izleniyorsa ok tonu; ayrıntıda varsayılan yalnız izlenmeyenler', async () => {
    api.admin.getRegistrableCoverage.mockResolvedValueOnce(okCoverage(
      [item('a.com', { state: 'monitored', can_create: false, create_team_ids: [], monitor: { id: 9, name: 'A', active: true, team_id: 1 } })],
      { unmonitored: 0, monitored: 1, nearest_unmonitored_days: null, nearest_unmonitored: null }))
    render(<RegistrableCoverageCard defaultOpen />)
    const card = await waitFor(() => {
      const c = document.querySelector('[data-slot="reg-coverage"][data-state="ok"]')
      expect(c).not.toBeNull()
      return c
    })
    expect(card).toHaveAttribute('data-tone', 'ok')
    // Tek kayıt alanı: tekil metin ("hepsinin" / "domains" yazılmaz)
    expect(card.querySelector('[data-slot="reg-coverage-summary"]').textContent).toBe('1 kayıt alanının kayıt bitişi izleniyor.')
    expect(card.querySelectorAll('[data-slot="reg-coverage-row"]')).toHaveLength(0)
    fireEvent.click(card.querySelector('[data-slot="reg-coverage-show-all"]'))
    const row = await waitFor(() => {
      const r = card.querySelector('[data-slot="reg-coverage-row"]')
      expect(r).not.toBeNull()
      return r
    })
    expect(row).toHaveAttribute('data-state', 'monitored')
    expect(row.querySelector('[data-slot="reg-coverage-create"]')).toBeNull()
    expect(row.querySelector('[data-slot="reg-coverage-open"]')).not.toBeNull()
  })

  it('tek satır oluşturma: mevcut uca grup + etiket + takımla gider; başarıda kapsam yeniden okunur', async () => {
    api.admin.getRegistrableCoverage.mockResolvedValue(okCoverage([item('ornek.com.tr')]))
    api.monitoring.monitorDefaults.mockResolvedValue({ success: true, data: { domain: { intervalSeconds: 86400, warningDays: 30, criticalDays: 7, thresholds: '60,30,14,7,3,1' } } })
    api.monitoring.createDomainMonitor.mockResolvedValue({ success: true, data: { id: 55 } })
    const onCreated = vi.fn()
    render(<RegistrableCoverageCard defaultOpen onCreated={onCreated} />)
    const create = await waitFor(() => {
      const b = document.querySelector('[data-slot="reg-coverage-create"]')
      expect(b).not.toBeNull()
      return b
    })
    fireEvent.click(create)
    const dlg = await waitFor(() => {
      const d = document.querySelector('[data-slot="reg-create-dialog"]')
      expect(d).not.toBeNull()
      return d
    })
    expect(dlg.querySelector('[data-slot="reg-create-group"]').value).toBe('Ödeme')
    fireEvent.click(document.querySelector('[data-slot="reg-create-submit"]'))
    await waitFor(() => expect(api.monitoring.createDomainMonitor).toHaveBeenCalledTimes(1))
    expect(api.monitoring.createDomainMonitor).toHaveBeenCalledWith({
      name: 'ornek.com.tr', domain: 'ornek.com.tr', teamId: 1, groupName: 'Ödeme', tags: 'kayit-alani',
      intervalSeconds: 86400, warningDays: 30, criticalDays: 7, thresholdsCsv: '60,30,14,7,3,1',
    })
    await waitFor(() => expect(document.querySelector('[data-slot="reg-create-result"]')).toHaveAttribute('data-state', 'done'))
    expect(onCreated).toHaveBeenCalledTimes(1)
    await waitFor(() => expect(api.admin.getRegistrableCoverage).toHaveBeenLastCalledWith(true))
  })

  it('StrictMode (bağla → sök → bağla): oluşturma "durduruldu" diye atlanmaz, istek gider (e2e 2026-12-03 bulgusu)', async () => {
    api.admin.getRegistrableCoverage.mockResolvedValue(okCoverage([item('ornek.com.tr')]))
    api.monitoring.monitorDefaults.mockResolvedValue({ success: false })
    api.monitoring.createDomainMonitor.mockResolvedValue({ success: true, data: { id: 56 } })
    render(<RegistrableCoverageCard defaultOpen />, { reactStrictMode: true })
    fireEvent.click(await waitFor(() => {
      const b = document.querySelector('[data-slot="reg-coverage-create"]')
      expect(b).not.toBeNull()
      return b
    }))
    fireEvent.click(await waitFor(() => {
      const b = document.querySelector('[data-slot="reg-create-submit"]')
      expect(b).not.toBeNull()
      return b
    }))
    await waitFor(() => expect(document.querySelector('[data-slot="reg-create-result"]')).toHaveAttribute('data-state', 'done'))
    expect(api.monitoring.createDomainMonitor).toHaveBeenCalledTimes(1)
  })

  it('grup boşsa alanın altında hata; istek gitmez', async () => {
    api.admin.getRegistrableCoverage.mockResolvedValue(okCoverage([item('ornek.com.tr', { default_group: null })]))
    render(<RegistrableCoverageCard defaultOpen />)
    fireEvent.click(await screen.findByRole('button', { name: /ornek\.com\.tr/ }))
    const submit = await waitFor(() => {
      const b = document.querySelector('[data-slot="reg-create-submit"]')
      expect(b).not.toBeNull()
      return b
    })
    fireEvent.click(submit)
    await waitFor(() => expect(document.body.textContent).toContain('Grup boş bırakılamaz'))
    expect(api.monitoring.createDomainMonitor).not.toHaveBeenCalled()
  })

  it('toplu oluşturma tek tek, satır sonucu; bir satırın hatası diğerini durdurmaz; sonuç bilinmiyorsa liste yeniden okunur', async () => {
    api.admin.getRegistrableCoverage.mockResolvedValue(okCoverage([item('a.com'), item('b.com'), item('c.com')]))
    api.monitoring.monitorDefaults.mockResolvedValue({ success: false })
    api.monitoring.createDomainMonitor
      .mockResolvedValueOnce({ success: false, status: 400, error: 'Bu alan adı zaten izleniyor.' })
      .mockResolvedValueOnce({ success: false, status: 504 })
      .mockResolvedValueOnce({ success: true, data: { id: 3 } })
    const onCreated = vi.fn()
    render(<RegistrableCoverageCard defaultOpen onCreated={onCreated} />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="reg-coverage-select"]')).toHaveLength(3))
    for (const cb of document.querySelectorAll('[data-slot="reg-coverage-select"]')) fireEvent.click(cb)
    const bulk = await waitFor(() => {
      const b = document.querySelector('[data-slot="reg-coverage-bulk"]')
      expect(b).not.toBeNull()
      return b
    })
    fireEvent.click(bulk)
    fireEvent.click(await waitFor(() => {
      const b = document.querySelector('[data-slot="reg-create-submit"]')
      expect(b).not.toBeNull()
      return b
    }))
    await waitFor(() => expect(api.monitoring.createDomainMonitor).toHaveBeenCalledTimes(3))
    const result = (r) => document.querySelector(`[data-slot="reg-create-result"][data-registrable="${r}"]`)
    await waitFor(() => expect(result('c.com')).toHaveAttribute('data-state', 'done'))
    expect(result('a.com')).toHaveAttribute('data-state', 'failed')
    expect(result('a.com').textContent).toContain('Bu alan adı zaten izleniyor.')
    expect(result('b.com')).toHaveAttribute('data-state', 'failed')
    expect(result('b.com').textContent).toContain('Sonuç bilinmiyor')
    // monitorDefaults okunamadı: gövdede varsayılan alanı yok, sunucu kendi varsayılanını kullanır
    expect(api.monitoring.createDomainMonitor.mock.calls[0][0]).not.toHaveProperty('intervalSeconds')
    expect(onCreated).toHaveBeenCalledTimes(1)
    expect(within(document.body).getAllByText(LONG_TEAM, { exact: false }).length).toBeGreaterThan(0)
  })
})
