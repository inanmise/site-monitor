import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, fireEvent, act } from './test-utils.jsx'

/**
 * S1 inceleme düzeltmeleri (2026-12-03) — ön yüz:
 * - M1: sertifika penceresinin SSL sekmesi "son görülen sertifika" notunu GERÇEK `/history/{domain}` yanıt biçiminden çizer
 *   (sunucu ilk hatalı satıra `last_known_*` koyar; eskiden geçmiş DTO'su bu alanları hiç taşımıyordu).
 * - L7: yüklü izin anlık görüntüsünde `inventory.list/view` yoksa kapsam kartı ucu hiç çağırmaz; bilinmiyorsa sorar.
 * - L8: duraklatılmış izlemesi olan kayıt alanı "oluştur" değil "duraklatılmış izleme var" der; yalnız paylaşımla yazılan
 *   takımda 7/24 sorusu sorulmaz ve gövde 7/24 açmaz.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
const hoisted = vi.hoisted(() => ({ perm: { current: undefined }, asked: [], answer: { nocNotify: false, done: () => {} } }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => hoisted.perm.current ?? ({
    loaded: true, failed: false, scope: null, perms: {}, refresh: () => {},
    canView: () => true, canEdit: () => false, canExecute: () => false,
  }),
  PermissionsProvider: ({ children }) => children,
}))
vi.mock('../components/noc/forms/useNocSaveConfirm.jsx', () => ({
  useNocSaveConfirm: () => ({ ask: async (opts) => { hoisted.asked.push(opts); return hoisted.answer }, dialog: null }),
}))
vi.mock('../api/client', () => ({
  formatDate: (s) => String(s ?? ''),
  formatDateSec: (s) => String(s ?? ''),
  formatDateOnly: (s) => String(s ?? '').slice(0, 10),
  formatTime: (s) => String(s ?? ''),
  api: withApiFallback({
    getHistory: vi.fn(),
    checkDomainPreview: vi.fn().mockResolvedValue({ success: true, data: null }),
    getDomainAlerts: vi.fn().mockResolvedValue({ success: true, data: [] }),
    admin: { getRegistrableCoverage: vi.fn(), getNotes: vi.fn().mockResolvedValue({ success: true, data: [] }) },
    monitoring: { createDomainMonitor: vi.fn(), monitorDefaults: vi.fn().mockResolvedValue({ success: false }) },
  }),
}))
import { api } from '../api/client'
import CertificateModal from '../components/CertificateModal.jsx'
import RegistrableCoverageCard from '../components/certexpiry/RegistrableCoverageCard.jsx'
import { canCreateItem, inventoryListDenied, lockedTeam } from '../components/certexpiry/registrableCoverageModel.js'
import { dateOnly } from '../components/certcard/certCardModel.js'

const snapshot = ({ loaded = true, perms = {} } = {}) => ({
  loaded, failed: false, scope: null, perms, refresh: () => {},
  canView: (r) => Boolean(perms?.[r]?.view), canEdit: (r) => Boolean(perms?.[r]?.edit), canExecute: (r) => Boolean(perms?.[r]?.execute),
})

const item = (registrable, extra = {}) => ({
  registrable, state: 'none', expiry: '2027-01-10T00:00:00', days: 38, registrar: 'Registrar A', host_count: 1,
  hosts: [{ id: 1, domain: `api.${registrable}`, team_id: 1 }],
  teams: [{ id: 1, name: 'Takım A', role: 'sy' }, { id: 5, name: 'Paylaşan Takım', role: 'ug' }],
  create_team_ids: [1], create_team_locked_ids: [], can_create: true, default_group: 'Ödeme', ...extra,
})
const okCoverage = (items) => ({ success: true, data: { items, truncated: false, summary: {
  total: items.length, monitored: 0, monitored_other: 0, paused: 0, unmonitored: items.length,
  nearest_unmonitored_days: 38, nearest_unmonitored: items[0]?.registrable ?? null, unknown_expiry: 0, unresolvable_hosts: 0,
} } })

beforeEach(() => {
  localStorage.setItem('site-monitor-lang', 'tr')
  vi.clearAllMocks()
  hoisted.perm.current = undefined
  hoisted.asked.length = 0
  hoisted.answer = { nocNotify: false, done: () => {} }
})

describe('M1 — SSL sekmesi son görülen sertifika notu gerçek /history biçiminden', () => {
  // CertificateServiceLastKnownTest.history_errorRowCarriesLastKnown'ın ürettiği gövdenin biçimi (snake_case anahtarlar)
  const REAL_HISTORY = {
    success: true,
    noc_notify: false,
    data: [{
      domain: 'down.example.com', port: 443, status: 'error', checked_at: '2026-12-03T07:00:00',
      error: 'connect timed out', error_class: 'NETWORK', days_remaining: null, not_after: null,
      last_known_not_after: '2027-01-12T23:59:59', last_known_days: 40, last_known_seen_at: '2026-11-28T09:00:00',
    }],
  }

  it('hatalı ilk satırda last_known_* varsa not çizilir ("son görülen" + gün + görüldüğü gün)', async () => {
    api.getHistory.mockResolvedValue(REAL_HISTORY)
    render(<CertificateModal domain="down.example.com" onClose={() => {}} currentUser="u" currentUserRole="USER" />)
    const note = await waitFor(() => {
      const n = document.querySelector('[data-slot="cert-last-known"]')
      expect(n).not.toBeNull()
      return n
    })
    expect(note).toHaveAttribute('data-days', '40')
    // Kartın öbür tarihleri gibi tarayıcının saat diliminde (dateOnly): İstanbul'da 13.01.2027, CI'nın UTC'sinde 12.01.2027
    expect(note.textContent).toContain(dateOnly('2027-01-12T23:59:59'))
    expect(note.textContent).toMatch(/1[23]\.01\.2027/)
    expect(note.textContent).toContain('28.11.2026')
    expect(api.getHistory).toHaveBeenCalledWith('down.example.com', { limit: 1 })
  })

  it('sunucu alanları göndermezse (eski sürüm / geçerli satır) not çizilmez', async () => {
    const { last_known_not_after, last_known_days, last_known_seen_at, ...row } = REAL_HISTORY.data[0]
    void last_known_not_after; void last_known_days; void last_known_seen_at
    api.getHistory.mockResolvedValue({ ...REAL_HISTORY, data: [row] })
    render(<CertificateModal domain="down.example.com" onClose={() => {}} currentUser="u" currentUserRole="USER" />)
    await screen.findByRole('dialog')
    await waitFor(() => expect(api.getHistory).toHaveBeenCalled())
    await act(async () => {})
    expect(document.querySelector('[data-slot="cert-last-known"]')).toBeNull()
  })
})

describe('L7 — kapsam kartı izin kapısı', () => {
  it('model: yalnız YÜKLÜ ve kaynağı taşıyan anlık görüntüde görüntüleme kapalıysa reddedilmiş sayılır', () => {
    expect(inventoryListDenied(snapshot({ perms: { 'inventory.list': { view: false } } }))).toBe(true)
    expect(inventoryListDenied(snapshot({ perms: { 'inventory.list': { view: true } } }))).toBe(false)
    expect(inventoryListDenied(snapshot({ loaded: false, perms: {} }))).toBe(false)
    expect(inventoryListDenied(snapshot({ perms: {} }))).toBe(false)   // eski sunucu / kaynaksız
    expect(inventoryListDenied(null)).toBe(false)
  })

  it('izin yok → uç çağrılmaz, kart çizilmez', async () => {
    hoisted.perm.current = snapshot({ perms: { 'inventory.list': { view: false } } })
    api.admin.getRegistrableCoverage.mockResolvedValue(okCoverage([item('a.com')]))
    const { container } = render(<RegistrableCoverageCard />)
    await act(async () => {})
    expect(api.admin.getRegistrableCoverage).not.toHaveBeenCalled()
    expect(container.querySelector('[data-slot="reg-coverage"]')).toBeNull()
  })

  it('anlık görüntü yüklenmemişken bugünkü gibi sorulur', async () => {
    hoisted.perm.current = snapshot({ loaded: false })
    api.admin.getRegistrableCoverage.mockResolvedValue(okCoverage([item('a.com')]))
    render(<RegistrableCoverageCard />)
    await waitFor(() => expect(api.admin.getRegistrableCoverage).toHaveBeenCalledTimes(1))
  })
})

describe('L8 — duraklatılmış izleme ve paylaşım takımı', () => {
  it('model: oluşturma yalnız none + can_create; kilitli takım listesi', () => {
    expect(canCreateItem(item('a.com'))).toBe(true)
    // eski sunucu duraklatılmış satırda can_create gönderse de önerilmez
    expect(canCreateItem(item('a.com', { state: 'paused', can_create: true }))).toBe(false)
    expect(canCreateItem(item('a.com', { can_create: false }))).toBe(false)
    expect(lockedTeam(item('a.com', { create_team_locked_ids: [5] }), 5)).toBe(true)
    expect(lockedTeam(item('a.com', { create_team_locked_ids: [5] }), 1)).toBe(false)
    expect(lockedTeam(item('a.com', { create_team_locked_ids: undefined }), 5)).toBe(false)
  })

  it('duraklatılmış izleme: oluştur yok, seçilemez; "duraklatılmış izleme var" + izlemeyi aç', async () => {
    api.admin.getRegistrableCoverage.mockResolvedValue(okCoverage([
      item('paused.com', { state: 'paused', can_create: true, monitor: { id: 12, name: 'Durdurulmuş', active: false, team_id: 1 } }),
    ]))
    render(<RegistrableCoverageCard defaultOpen />)
    const row = await waitFor(() => {
      const r = document.querySelector('[data-slot="reg-coverage-row"][data-registrable="paused.com"]')
      expect(r).not.toBeNull()
      return r
    })
    expect(row.querySelector('[data-slot="reg-coverage-create"]')).toBeNull()
    expect(row.querySelector('[data-slot="reg-coverage-select"]')).toBeNull()
    expect(row.querySelector('[data-slot="reg-coverage-paused-exists"]').textContent).toContain('duraklatılmış izlemesi var')
    expect(row.querySelector('[data-slot="reg-coverage-open"]')).not.toBeNull()
    expect(row.querySelector('[data-slot="reg-coverage-no-create"]')).toBeNull()
  })

  it('yalnız paylaşımla yazılan takım: 7/24 sorusu kilitli sorulur, gövde 7/24 açmaz', async () => {
    hoisted.answer = { nocNotify: true, done: () => {} }
    api.admin.getRegistrableCoverage.mockResolvedValue(okCoverage([item('shared.com', { create_team_ids: [5], create_team_locked_ids: [5] })]))
    api.monitoring.createDomainMonitor.mockResolvedValue({ success: true, data: { id: 77 } })
    render(<RegistrableCoverageCard defaultOpen />)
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
    await waitFor(() => expect(api.monitoring.createDomainMonitor).toHaveBeenCalledTimes(1))
    expect(hoisted.asked).toHaveLength(1)
    expect(hoisted.asked[0]).toMatchObject({ type: 'DOMAIN', locked: true })
    expect(api.monitoring.createDomainMonitor.mock.calls[0][0]).not.toHaveProperty('nocNotify')
    expect(api.monitoring.createDomainMonitor.mock.calls[0][0]).toMatchObject({ teamId: 5 })
  })

  it('karışık toplu oluşturma: soru sorulur (kilitsiz); kendi takımı 7/24 ile, paylaşım takımı 7/24sız + not', async () => {
    hoisted.answer = { nocNotify: true, done: () => {} }
    api.admin.getRegistrableCoverage.mockResolvedValue(okCoverage([
      item('own.com'),
      item('shared.com', { create_team_ids: [5], create_team_locked_ids: [5] }),
    ]))
    api.monitoring.createDomainMonitor.mockResolvedValue({ success: true, data: { id: 78 } })
    render(<RegistrableCoverageCard defaultOpen />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="reg-coverage-select"]')).toHaveLength(2))
    for (const cb of document.querySelectorAll('[data-slot="reg-coverage-select"]')) fireEvent.click(cb)
    fireEvent.click(await waitFor(() => {
      const b = document.querySelector('[data-slot="reg-coverage-bulk"]')
      expect(b).not.toBeNull()
      return b
    }))
    fireEvent.click(await waitFor(() => {
      const b = document.querySelector('[data-slot="reg-create-submit"]')
      expect(b).not.toBeNull()
      return b
    }))
    await waitFor(() => expect(api.monitoring.createDomainMonitor).toHaveBeenCalledTimes(2))
    expect(hoisted.asked[0]).toMatchObject({ locked: false })
    const bodies = api.monitoring.createDomainMonitor.mock.calls.map((c) => c[0])
    expect(bodies.find((b) => b.domain === 'own.com')).toMatchObject({ nocNotify: true, teamId: 1 })
    expect(bodies.find((b) => b.domain === 'shared.com')).not.toHaveProperty('nocNotify')
    const shared = await waitFor(() => {
      const r = document.querySelector('[data-slot="reg-create-result"][data-registrable="shared.com"]')
      expect(r).toHaveAttribute('data-state', 'done')
      return r
    })
    expect(shared.textContent).toContain('7/24 bildirimi açılmadı')
  })
})
