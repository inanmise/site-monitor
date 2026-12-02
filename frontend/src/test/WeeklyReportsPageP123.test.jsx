import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from '@testing-library/react'
import { LangProvider } from '../i18n/index.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import { isoWeekInfo, shiftIsoWeek } from '../utils/isoWeek'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

/**
 * HAFTALIK RAPORLAR paket 1 + 2 + 3 (2026-11-26) — sayfa düzeyi akışlar:
 *  - P1 onay yetkisi (`can_approve`) + onaylayanlar bandı (adlar / "kimse yok" / "okunamadı" / sunucu göndermedi),
 *  - P3 onaydan geri çekme (başarı, iptal, 409 yarış, eski pod 404 / 405, sonuç bilinmiyor; Diğer menüsü varyantı),
 *  - P4 iade sonrası düzeltme süresi bandı + oluşturma ekranının hafta kuralı ve sunucunun `field=week` hatası,
 *  - P11 Ctrl+S, kaydedilmemiş değişiklikte "sayfadan ayrıl?" sorusu (beforeunload), kilit bırakma pagehide'da,
 *  - P12 gönderim / onay onayında alıcı önizlemesi gövdesi,
 *  - P14 SLA ihlali ve yayımlanmamış postmortem öneri rozetleri (olaylar okunamazsa rozet yok, uyarı var).
 * Eski sunucu (alan yok) her adımda bugünkü davranışı korur. Görsel değil AKIŞ testi: editör / KPI şeritleri mock.
 */
const confirmMock = vi.fn(() => Promise.resolve(true))
const toastMock = { success: vi.fn(), error: vi.fn(), info: vi.fn() }

vi.mock('@uiw/react-md-editor/nohighlight', () => ({
  default: ({ value }) => <textarea readOnly value={value ?? ''} />,
  commands: { bold: {}, italic: {}, group: () => ({}) },
}))
vi.mock('react-markdown', () => ({ default: ({ children }) => <div>{children}</div> }))
vi.mock('remark-gfm', () => ({ default: () => {} }))
vi.mock('../components/WeeklyKpiStrip.jsx', () => ({ default: () => <div data-testid="kpi" /> }))
vi.mock('../components/WeeklySummaryBrief.jsx', () => ({ default: () => <div data-testid="brief" /> }))
vi.mock('../components/WeeklyMonitoringStrip.jsx', () => ({ default: () => <div data-testid="mon" /> }))
vi.mock('../components/ui/Dialog.jsx', () => ({
  useDialog: () => ({ showConfirm: confirmMock }),
  DialogProvider: ({ children }) => children,
}))
vi.mock('../components/ui/Toast.jsx', () => ({
  useToast: () => toastMock,
  ToastProvider: ({ children }) => children,
}))

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))

vi.mock('../api/client', () => ({
  formatDate: (s) => String(s ?? ''),
  api: withApiFallback({
    weeklyReports: {
      years: vi.fn(), list: vi.fn(), get: vi.fn(), lock: vi.fn(), unlock: vi.fn(),
      save: vi.fn(), submit: vi.fn(), approve: vi.fn(), reject: vi.fn(), reopen: vi.fn(),
      resend: vi.fn(), remove: vi.fn(), kpis: vi.fn(), monitoringStats: vi.fn(),
      mails: vi.fn(), uploadImage: vi.fn(), transfer: vi.fn(), deadline: vi.fn(),
      withdraw: vi.fn(), recipients: vi.fn(), suggestions: vi.fn(), previous: vi.fn(),
      create: vi.fn(), thisWeek: vi.fn(), completion: vi.fn(),
    },
    admin: { getTeams: vi.fn() },
  }),
}))

import { api } from '../api/client'
import WeeklyReportsPage from '../components/WeeklyReportsPage.jsx'
import WeeklyReportCreate from '../components/weekly/WeeklyReportCreate.jsx'
import WeeklyRecipients from '../components/weekly/WeeklyRecipients.jsx'

const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
const fmt = (s, a) => a.reduce((acc, v, i) => acc.split(`{${i}}`).join(String(v)), s)
/** Etiket iki dilde birebir (dil sağlayıcısı varsayılanı ne olursa olsun). */
const L = (k, ...a) => new RegExp(`^(?:${esc(fmt(TR[k], a))}|${esc(fmt(EN[k], a))})$`)
/** Metin iki dilde (içerir). */
const Lp = (k, ...a) => new RegExp(`(?:${esc(fmt(TR[k], a))}|${esc(fmt(EN[k], a))})`)
const either = (k) => [TR[k], EN[k]]
const calledWithText = (mock, k) => mock.mock.calls.some(([m]) => either(k).includes(m))

const NOW = isoWeekInfo()
const OLD = { report_year: 2026, week_no: 32, week_label: '2026-W32' }
const CUR = { report_year: NOW.year, week_no: NOW.week, week_label: `${NOW.year}-W${NOW.week}` }
const BASE = {
  id: 10, team_id: 5, team_name: 'SY-A', ...OLD, status: 'PENDING_APPROVAL', version: 3,
  content_json: '{}', updated_at: '2026-08-10T10:00:00',
}

/** Liste + detay yanıtları: `row` rapor varlığı, `wrapper` GET /{id} sarmalayıcısındaki sunucu alanları. */
function arrange(row, wrapper = {}, listExtra = {}) {
  api.weeklyReports.list.mockResolvedValue({ success: true, data: [row], ...listExtra })
  api.weeklyReports.get.mockResolvedValue({ success: true, data: { report: row, images: [], ...wrapper } })
}

const renderPage = ({ role = 'ADMIN', global = true } = {}) =>
  render(<LangProvider><WeeklyReportsPage systemRole={role} globalAdmin={global} teamId={5} teamName="SY-A" /></LangProvider>)

async function openReport(opts) {
  renderPage(opts)
  await waitFor(() => expect(api.weeklyReports.list).toHaveBeenCalled())
  const row = await waitFor(() => {
    const tr = document.querySelector('tbody tr')
    if (!tr) throw new Error('rapor satırı henüz yok')
    return tr
  })
  fireEvent.click(row)
  await waitFor(() => expect(api.weeklyReports.get).toHaveBeenCalledWith(10))
}

/** Düzenleme kilidi alınıp alanlar açılana dek bekler; Acil alanını döndürür. */
async function editableUrgent() {
  return waitFor(() => {
    const inp = screen.getAllByLabelText(L('wr.urgent'))[0]
    expect(inp).not.toBeDisabled()
    return inp
  })
}

const futureIso = (days) => new Date(Date.now() + days * 86400000).toISOString()
const pastIso = (days) => new Date(Date.now() - days * 86400000).toISOString()

beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear() } catch { /* */ }
  confirmMock.mockResolvedValue(true)
  api.weeklyReports.years.mockResolvedValue({ success: true, data: [2026] })
  api.weeklyReports.lock.mockResolvedValue({ success: true, data: { acquired: true } })
  api.weeklyReports.unlock.mockResolvedValue({ success: true })
  api.weeklyReports.kpis.mockResolvedValue({ success: true, data: null })
  api.weeklyReports.monitoringStats.mockResolvedValue({ success: true, data: null })
  api.weeklyReports.mails.mockResolvedValue({ success: true, data: [] })
  api.weeklyReports.previous.mockResolvedValue({ success: true, data: null })
  api.weeklyReports.suggestions.mockResolvedValue({ success: true, data: null })
  api.weeklyReports.thisWeek.mockResolvedValue({ success: true, data: null })
  api.weeklyReports.completion.mockResolvedValue({ success: true, data: null })
  api.weeklyReports.recipients.mockResolvedValue({ success: true, data: { to: [], cc: [] } })
  api.weeklyReports.approve.mockResolvedValue({ success: true })
  api.weeklyReports.submit.mockResolvedValue({ success: true })
  api.weeklyReports.withdraw.mockResolvedValue({ success: true })
  api.weeklyReports.save.mockResolvedValue({ success: true, data: { version: 4 } })
  api.admin.getTeams.mockResolvedValue({ success: true, data: [{ id: 5, name: 'SY-A' }] })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('P1 onay yetkisi + P3 geri çekme düğmesinin yeri', () => {
  it('sunucu can_approve=false derse Onayla / İade YOK; can_withdraw=true ise eylem çubuğunda "Onaydan geri çek"', async () => {
    arrange(BASE, { can_approve: false, can_withdraw: true })
    await openReport()
    const btn = await screen.findByRole('button', { name: L('wr.withdraw') })
    expect(btn).toHaveAttribute('data-slot', 'wr-withdraw')
    expect(screen.queryByRole('button', { name: L('wr.approve') })).toBeNull()
    expect(screen.queryByRole('button', { name: L('wr.reject') })).toBeNull()
  })

  it('can_approve=true + can_withdraw=true: Onayla görünür, geri çekme yalnız Diğer menüsünde', async () => {
    arrange(BASE, { can_approve: true, can_withdraw: true })
    await openReport()
    await screen.findAllByRole('button', { name: L('wr.approve') })
    expect(document.querySelector('[data-slot="wr-withdraw"]')).toBeNull()
    pressMenuTrigger(screen.getAllByRole('button', { name: L('wr.ed.more') })[0])
    const item = await waitFor(() => {
      const el = document.querySelector('[data-slot="wr-withdraw-menu"]')
      if (!el) throw new Error('menü öğesi yok')
      return el
    })
    fireEvent.click(item)
    await waitFor(() => expect(api.weeklyReports.withdraw).toHaveBeenCalledWith(10, 3))
  })

  it('can_withdraw=false (sunucu) → hiçbir yerde geri çekme yok', async () => {
    arrange(BASE, { can_approve: true, can_withdraw: false })
    await openReport()
    await screen.findAllByRole('button', { name: L('wr.approve') })
    pressMenuTrigger(screen.getAllByRole('button', { name: L('wr.ed.more') })[0])
    await screen.findByRole('menu')
    expect(document.querySelector('[data-slot="wr-withdraw-menu"]')).toBeNull()
    expect(document.querySelector('[data-slot="wr-withdraw"]')).toBeNull()
  })

  it('eski sunucu (bayrak yok), takım üyesi, pencere DIŞI hafta: geri çekme sunulmaz; onay düğmeleri bugünkü gibi görünür', async () => {
    arrange(BASE)
    await openReport({ role: 'USER', global: false })
    await screen.findAllByRole('button', { name: L('wr.approve') })
    pressMenuTrigger(screen.getAllByRole('button', { name: L('wr.ed.more') })[0])
    await screen.findByRole('menu')
    expect(document.querySelector('[data-slot="wr-withdraw-menu"]')).toBeNull()
  })

  it('eski sunucu (bayrak yok), takım üyesi, bu hafta: bugünkü kuralla geri çekme Diğer menüsünde sunulur', async () => {
    arrange({ ...BASE, ...CUR })
    await openReport({ role: 'USER', global: false })
    await screen.findAllByRole('button', { name: L('wr.approve') })
    pressMenuTrigger(screen.getAllByRole('button', { name: L('wr.ed.more') })[0])
    await waitFor(() => expect(document.querySelector('[data-slot="wr-withdraw-menu"]')).not.toBeNull())
  })

  it('AUDIT asla onaylamaz ve geri çekmez (sunucu true dese bile)', async () => {
    arrange(BASE, { can_approve: true, can_withdraw: true })
    await openReport({ role: 'AUDIT', global: false })
    await waitFor(() => expect(api.weeklyReports.kpis).toHaveBeenCalled())
    expect(screen.queryByRole('button', { name: L('wr.approve') })).toBeNull()
    expect(screen.queryByRole('button', { name: L('wr.withdraw') })).toBeNull()
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('P3 onaydan geri çekme akışları', () => {
  beforeEach(() => arrange(BASE, { can_approve: false, can_withdraw: true }))

  const press = async () => fireEvent.click(await screen.findByRole('button', { name: L('wr.withdraw') }))

  it('onay diyaloğu sorar; İPTAL → uca istek GİTMEZ', async () => {
    confirmMock.mockResolvedValue(false)
    await openReport()
    await press()
    await waitFor(() => expect(confirmMock).toHaveBeenCalled())
    expect(confirmMock.mock.calls[0][0].title).toMatch(L('wr.withdrawTitle'))
    expect(api.weeklyReports.withdraw).not.toHaveBeenCalled()
  })

  it('başarı: doğru id, başarı bildirimi, rapor ve liste yeniden okunur', async () => {
    await openReport()
    const getBefore = api.weeklyReports.get.mock.calls.length
    const listBefore = api.weeklyReports.list.mock.calls.length
    await press()
    await waitFor(() => expect(api.weeklyReports.withdraw).toHaveBeenCalledWith(10, 3))
    await waitFor(() => expect(calledWithText(toastMock.success, 'wr.withdrawOk')).toBe(true))
    await waitFor(() => expect(api.weeklyReports.get.mock.calls.length).toBeGreaterThan(getBefore))
    expect(api.weeklyReports.list.mock.calls.length).toBeGreaterThan(listBefore)
  })

  it('409 WEEKLY_REPORT_STATE_CHANGED: sunucunun metni gösterilir, rapor yeniden okunur, başarı DENMEZ', async () => {
    api.weeklyReports.withdraw.mockResolvedValue({ success: false, status: 409, code: 'WEEKLY_REPORT_STATE_CHANGED', error: 'Rapor bu arada onaylandı.' })
    await openReport()
    const getBefore = api.weeklyReports.get.mock.calls.length
    await press()
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith('Rapor bu arada onaylandı.'))
    await waitFor(() => expect(api.weeklyReports.get.mock.calls.length).toBeGreaterThan(getBefore))
    expect(toastMock.success).not.toHaveBeenCalled()
    expect(api.weeklyReports.withdraw).toHaveBeenCalledTimes(1)
  })

  it('409 metinsiz → kendi açıklayıcı metnimiz', async () => {
    api.weeklyReports.withdraw.mockResolvedValue({ success: false, status: 409 })
    await openReport()
    await press()
    await waitFor(() => expect(calledWithText(toastMock.error, 'wr.withdrawLostText')).toBe(true))
  })

  it.each([404, 405])('eski pod (%i): "bu sürümde yok" — sonuç bilinmiyor DENMEZ', async (status) => {
    api.weeklyReports.withdraw.mockResolvedValue({ success: false, status, error: 'Not Found' })
    await openReport()
    await press()
    await waitFor(() => expect(calledWithText(toastMock.error, 'wr.withdrawUnsupported')).toBe(true))
    expect(calledWithText(toastMock.error, 'wr.resultUnknown')).toBe(false)
  })

  it.each([
    ['ağ geçidi 504', () => api.weeklyReports.withdraw.mockResolvedValue({ success: false, status: 504, error: 'Gateway Timeout' })],
    ['istemci zaman aşımı', () => api.weeklyReports.withdraw.mockResolvedValue({ success: false, status: 0, code: 'REQUEST_TIMEOUT', error: 'Zaman aşımı' })],
    ['ağ kopması', () => api.weeklyReports.withdraw.mockRejectedValue(Object.assign(new Error('Sunucuya ulaşılamadı'), { status: 0, code: 'NETWORK_ERROR' }))],
  ])('sonuç bilinmiyor (%s): "kontrol edin" metni + rapor yeniden okunur, körlemesine tekrar YOK', async (_n, setup) => {
    setup()
    await openReport()
    const getBefore = api.weeklyReports.get.mock.calls.length
    await press()
    await waitFor(() => expect(calledWithText(toastMock.error, 'wr.resultUnknown')).toBe(true))
    await waitFor(() => expect(api.weeklyReports.get.mock.calls.length).toBeGreaterThan(getBefore))
    expect(api.weeklyReports.withdraw).toHaveBeenCalledTimes(1)
    expect(toastMock.success).not.toHaveBeenCalled()
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('P1 onaylayanlar bandı', () => {
  const band = () => document.querySelector('[data-slot="wr-approvers"]')

  it('adlar + türler + "+N kişi daha" + global yönetici notu; uzun ad SARAR', async () => {
    const longName = 'Ayşe Yılmaz-Karaosmanoğlu (Dijital Kanallar Direktörlüğü / Ürün Sahibi Kıdemli Uzmanı)'
    arrange(BASE, {
      can_approve: true,
      approvers: [{ name: longName, kind: 'po' }, { name: 'Mehmet Demir', kind: 'team_admin' }, { name: '   ' }],
      approvers_total: 4,
    })
    await openReport()
    await waitFor(() => expect(band()).not.toBeNull())
    expect(band()).toHaveAttribute('data-state', 'ok')
    const items = band().querySelectorAll('[data-slot="wr-approver"]')
    expect(items).toHaveLength(2)
    expect(items[0]).toHaveAttribute('data-kind', 'po')
    expect(items[0].textContent).toContain(longName)
    expect(items[0].className).toMatch(/whitespace-normal/)
    expect(items[0].className).not.toMatch(/truncate/)
    expect(items[1]).toHaveAttribute('data-kind', 'team_admin')
    expect(within(band()).getByText(L('wr.approvers.more', 2))).toBeInTheDocument()
    expect(within(band()).getByText(L('wr.approvers.admins'))).toBeInTheDocument()
  })

  it('liste boş → "kimse listelenmedi" uyarısı (okunamadı DEĞİL)', async () => {
    arrange(BASE, { approvers: [] })
    await openReport()
    await waitFor(() => expect(band()).not.toBeNull())
    expect(band()).toHaveAttribute('data-state', 'none')
    expect(band().textContent).toMatch(Lp('wr.approvers.none'))
  })

  it('okunamadı → "okunamadı", asla "kimse yok"', async () => {
    arrange(BASE, { approvers_unreadable: true, approvers: [] })
    await openReport()
    await waitFor(() => expect(band()).not.toBeNull())
    expect(band()).toHaveAttribute('data-state', 'unreadable')
    expect(band().textContent).toMatch(Lp('wr.approvers.unreadable'))
    expect(band().textContent).not.toMatch(Lp('wr.approvers.none'))
  })

  it('eski sunucu (alan yok) → bant satırı hiç yok', async () => {
    arrange(BASE)
    await openReport()
    await screen.findAllByRole('button', { name: L('wr.approve') })
    expect(band()).toBeNull()
  })

  it('onay beklemeyen raporda bant yok (sunucu liste gönderse bile)', async () => {
    arrange({ ...BASE, ...CUR, status: 'DRAFT' }, { approvers: [{ name: 'X', kind: 'po' }] })
    await openReport()
    await editableUrgent()
    expect(band()).toBeNull()
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('P4 iade sonrası düzeltme süresi', () => {
  const banner = () => document.querySelector('[data-slot="wr-rejected-window"]')

  it('hafta kapanmış ama süre açık (sunucu edit_until): bant bitiş anını söyler, rapor düzenlenebilir, kilit alınır', async () => {
    const until = futureIso(3)
    arrange({ ...BASE, status: 'REJECTED' }, { rejected_edit_days: 7, edit_until: until })
    await openReport({ role: 'USER', global: false })
    await waitFor(() => expect(banner()).not.toBeNull())
    expect(banner().textContent).toContain(until.slice(0, 10))
    await waitFor(() => expect(api.weeklyReports.lock).toHaveBeenCalledWith(10))
    expect(screen.queryByText(L('wr.weekLockedBanner'))).toBeNull()
    await editableUrgent()
  })

  it('süre dolmuş → bant yok, "haftası kapalı" bandı, kilit ALINMAZ', async () => {
    arrange({ ...BASE, status: 'REJECTED' }, { rejected_edit_days: 7, edit_until: pastIso(1) })
    await openReport({ role: 'USER', global: false })
    await screen.findByText(L('wr.weekLockedBanner'))
    expect(banner()).toBeNull()
    expect(api.weeklyReports.lock).not.toHaveBeenCalled()
  })

  it('edit_until yok, gün sayısı LİSTE yanıtından + rejected_at → istemci süreyi hesaplar', async () => {
    const rejectedAt = pastIso(1).replace('Z', '')
    arrange({ ...BASE, status: 'DRAFT', rejected_at: rejectedAt }, {}, { rejected_edit_days: 7 })
    await openReport({ role: 'USER', global: false })
    await waitFor(() => expect(banner()).not.toBeNull())
    await waitFor(() => expect(api.weeklyReports.lock).toHaveBeenCalledWith(10))
  })

  it('eski sunucu (gün sayısı yok): süre UYGULANMAZ — bugünkü kural, hafta kapalı', async () => {
    arrange({ ...BASE, status: 'REJECTED', rejected_at: pastIso(1).replace('Z', '') })
    await openReport({ role: 'USER', global: false })
    await screen.findByText(L('wr.weekLockedBanner'))
    expect(banner()).toBeNull()
    expect(api.weeklyReports.lock).not.toHaveBeenCalled()
  })

  it('global yönetici için bant çıkmaz (her hafta zaten açık)', async () => {
    arrange({ ...BASE, status: 'REJECTED' }, { rejected_edit_days: 7, edit_until: futureIso(3) })
    await openReport()
    await editableUrgent()
    expect(banner()).toBeNull()
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('P11 Ctrl+S ve kaydedilmemiş değişiklik', () => {
  const DRAFT = { ...BASE, ...CUR, status: 'DRAFT' }
  let beacon

  beforeEach(() => {
    arrange(DRAFT)
    beacon = vi.fn(() => true)
    Object.defineProperty(navigator, 'sendBeacon', { value: beacon, configurable: true, writable: true })
  })
  afterEach(() => { delete navigator.sendBeacon })

  const ctrlS = () => fireEvent.keyDown(window, { key: 's', code: 'KeyS', ctrlKey: true })

  it('değişiklik varken Ctrl+S kaydeder (doğru id + sürüm), tarayıcının "sayfayı kaydet"i engellenir', async () => {
    await openReport()
    fireEvent.change(await editableUrgent(), { target: { value: '3' } })
    const notPrevented = ctrlS()
    expect(notPrevented).toBe(false)
    await waitFor(() => expect(api.weeklyReports.save).toHaveBeenCalledTimes(1))
    const [id, json, version] = api.weeklyReports.save.mock.calls[0]
    expect(id).toBe(10)
    expect(version).toBe(3)
    expect(JSON.parse(json).item1.urgent).toBe(3)
  })

  it('⌘+S (Mac) de kaydeder', async () => {
    await openReport()
    fireEvent.change(await editableUrgent(), { target: { value: '2' } })
    fireEvent.keyDown(window, { key: 's', code: 'KeyS', metaKey: true })
    await waitFor(() => expect(api.weeklyReports.save).toHaveBeenCalledTimes(1))
  })

  it('değişiklik yokken Ctrl+S "kaydedilecek değişiklik yok" der, istek GİTMEZ', async () => {
    await openReport()
    await editableUrgent()
    ctrlS()
    await waitFor(() => expect(calledWithText(toastMock.info, 'wr.saveNothing')).toBe(true))
    expect(api.weeklyReports.save).not.toHaveBeenCalled()
  })

  it('menü açıkken Ctrl+S hiçbir şey yapmaz', async () => {
    await openReport()
    fireEvent.change(await editableUrgent(), { target: { value: '3' } })
    pressMenuTrigger(screen.getAllByRole('button', { name: L('wr.ed.more') })[0])
    await screen.findByRole('menu')
    ctrlS()
    await new Promise((r) => setTimeout(r, 20))
    expect(api.weeklyReports.save).not.toHaveBeenCalled()
  })

  it('salt-okunur raporda Ctrl+S tarayıcıya bırakılır (engellenmez, bildirim yok)', async () => {
    arrange({ ...BASE, status: 'APPROVED' })
    await openReport({ role: 'AUDIT', global: false })
    await waitFor(() => expect(api.weeklyReports.kpis).toHaveBeenCalled())
    expect(ctrlS()).toBe(true)
    await new Promise((r) => setTimeout(r, 20))
    expect(toastMock.info).not.toHaveBeenCalled()
    expect(api.weeklyReports.save).not.toHaveBeenCalled()
  })

  it('kaydedilmemiş değişiklik varken sekme kapatma SORULUR (beforeunload engellenir); kilit orada BIRAKILMAZ', async () => {
    await openReport()
    fireEvent.change(await editableUrgent(), { target: { value: '5' } })
    const ev = new Event('beforeunload', { cancelable: true })
    // Chrome'da returnValue = '' soru açmaz; jsdom'un eski returnValue erişimcisi ise olayı iptal eder — gölgelenir ki
    // yalnız preventDefault() sayılsın
    Object.defineProperty(ev, 'returnValue', { value: undefined, writable: true })
    window.dispatchEvent(ev)
    expect(ev.defaultPrevented).toBe(true)
    expect(beacon).not.toHaveBeenCalled()
  })

  it('değişiklik yokken beforeunload sormaz', async () => {
    await openReport()
    await editableUrgent()
    const ev = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(ev)
    expect(ev.defaultPrevented).toBe(false)
  })

  it('pagehide kilidi bırakır (sendBeacon unlock)', async () => {
    await openReport()
    await editableUrgent()
    window.dispatchEvent(new Event('pagehide'))
    expect(beacon).toHaveBeenCalledWith('/api/weekly-reports/10/unlock')
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('P12 alıcı önizlemesi onay diyaloğunda', () => {
  it('Onaya gönder: onay gövdesi kind=submit alıcı önizlemesi; İPTAL → submit GİTMEZ', async () => {
    confirmMock.mockResolvedValue(false)
    arrange({ ...BASE, ...CUR, status: 'DRAFT' })
    await openReport()
    await editableUrgent()
    fireEvent.click(screen.getAllByRole('button', { name: L('wr.submit') })[0])
    await waitFor(() => expect(confirmMock).toHaveBeenCalled())
    const { body } = confirmMock.mock.calls[0][0]
    expect(body.type).toBe(WeeklyRecipients)
    expect(body.props).toMatchObject({ reportId: 10, kind: 'submit' })
    expect(api.weeklyReports.submit).not.toHaveBeenCalled()
  })

  it('İade et penceresi takıma gidecek postanın alıcılarını gösterir (kind=reject)', async () => {
    api.weeklyReports.recipients.mockResolvedValue({ success: true, data: { reject: { to: [{ name: 'SY-A', email: 'sy-a@example.com' }], passive_hidden: 0 } } })
    arrange(BASE, { can_approve: true })
    await openReport()
    fireEvent.click((await screen.findAllByRole('button', { name: L('wr.reject') }))[0])
    const rcp = await waitFor(() => {
      const el = document.querySelector('[data-slot="wr-recipients"][data-kind="reject"]')
      if (!el || el.getAttribute('data-state') !== 'ok') throw new Error('önizleme yok')
      return el
    })
    expect(api.weeklyReports.recipients).toHaveBeenCalledWith(10, expect.objectContaining({ signal: expect.any(AbortSignal) }))
    expect(rcp.textContent).toContain('sy-a@example.com')
  })

  it('Onayla: gövde kind=approve', async () => {
    confirmMock.mockResolvedValue(false)
    arrange(BASE, { can_approve: true })
    await openReport()
    fireEvent.click((await screen.findAllByRole('button', { name: L('wr.approve') }))[0])
    await waitFor(() => expect(confirmMock).toHaveBeenCalled())
    const { body } = confirmMock.mock.calls[0][0]
    expect(body.type).toBe(WeeklyRecipients)
    expect(body.props).toMatchObject({ reportId: 10, kind: 'approve' })
    expect(api.weeklyReports.approve).not.toHaveBeenCalled()
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('P14 SLA ihlali ve postmortem önerileri', () => {
  const DRAFT = { ...BASE, ...CUR, status: 'DRAFT' }
  const sla = () => document.querySelector('[data-slot="wr-suggest-sla"]')
  const pm = () => document.querySelector('[data-slot="wr-suggest-postmortems"]')

  it('SLA ihlali + yayımlanmamış postmortem rozetleri; "Uygula" alanı doldurur', async () => {
    arrange(DRAFT)
    api.weeklyReports.suggestions.mockResolvedValue({ success: true, data: { open_incidents: 4, sla_breached_incidents: 2, open_postmortems: 1 } })
    await openReport()
    await waitFor(() => expect(sla()).not.toBeNull())
    expect(sla().textContent).toMatch(Lp('wr.sug.slaBreached'))
    expect(sla().textContent).toContain('2')
    expect(pm().textContent).toMatch(Lp('wr.sug.openPostmortems'))
    fireEvent.click(within(sla()).getByRole('button'))
    const inp = screen.getAllByLabelText(L('wr.openIncidents'))[0]
    await waitFor(() => expect(inp).toHaveValue('2'))
  })

  it('olaylar okunamadı → SLA / postmortem rozeti YOK, "okunamadı" notu', async () => {
    arrange(DRAFT)
    api.weeklyReports.suggestions.mockResolvedValue({ success: true, data: { open_incidents: null, sla_breached_incidents: 0, open_postmortems: 0, incidents_error: true } })
    await openReport()
    await waitFor(() => expect(document.querySelector('[data-slot="wr-suggest-error"]')).not.toBeNull())
    expect(sla()).toBeNull()
    expect(pm()).toBeNull()
  })

  it('eski sunucu (alanlar yok) → yeni rozet yok, uyarı yok', async () => {
    arrange(DRAFT)
    api.weeklyReports.suggestions.mockResolvedValue({ success: true, data: { open_incidents: 4 } })
    await openReport()
    await waitFor(() => expect(document.querySelector('[data-slot="wr-suggest-incidents"]')).not.toBeNull())
    expect(sla()).toBeNull()
    expect(pm()).toBeNull()
    expect(document.querySelector('[data-slot="wr-suggest-error"]')).toBeNull()
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('P4 oluşturma ekranı: hafta kuralı ve sunucunun hafta hatası', () => {
  const old = shiftIsoWeek(NOW.year, NOW.week, -3)
  const renderCreate = (props) => render(
    <LangProvider>
      <WeeklyReportCreate initial={{ year: old.year, week: old.week, teamId: '5' }} isAdmin={false} teams={[]} teamId={5} teamName="SY-A"
        onCancel={() => {}} onCreate={vi.fn()} onOpenExisting={vi.fn()} {...props} />
    </LangProvider>,
  )
  const submitBtn = () => document.querySelector('[data-slot="wr-create-submit"]')

  beforeEach(() => api.weeklyReports.list.mockResolvedValue({ success: true, data: [] }))

  it('global olmayan kullanıcı pencere DIŞI hafta için rapor açamaz: neden yazılır, düğme kapalı', async () => {
    renderCreate()
    await waitFor(() => expect(document.querySelector('[data-slot="wr-new-outside"]')).not.toBeNull())
    expect(document.querySelector('[data-slot="wr-new-outside"]').textContent).toMatch(Lp('wr.new.outsideWindowBlocked'))
    await waitFor(() => expect(api.weeklyReports.list).toHaveBeenCalled())
    expect(submitBtn()).toBeDisabled()
  })

  it('o haftanın raporu varsa "aç" sunulur ve metin salt-okunur açılacağını söyler', async () => {
    api.weeklyReports.list.mockResolvedValue({ success: true, data: [{ id: 77, team_id: 5, report_year: old.year, week_no: old.week }] })
    const onOpenExisting = vi.fn()
    renderCreate({ onOpenExisting })
    await waitFor(() => expect(document.querySelector('[data-slot="wr-new-outside"]').textContent).toMatch(Lp('wr.new.outsideWindow')))
    expect(document.querySelector('[data-slot="wr-new-outside"]').textContent).not.toMatch(Lp('wr.new.outsideWindowBlocked'))
    fireEvent.click(screen.getByRole('button', { name: new RegExp(`${esc(TR['wr.new.openExisting'])}|${esc(EN['wr.new.openExisting'])}`) }))
    expect(onOpenExisting).toHaveBeenCalledWith(77)
  })

  it('global yönetici aynı haftayı açabilir', async () => {
    renderCreate({ isAdmin: true })
    await waitFor(() => expect(submitBtn()).not.toBeDisabled())
    expect(document.querySelector('[data-slot="wr-new-outside"]')).toBeNull()
  })

  it('sunucu field=week derse metin HAFTA adımının altında, alan işaretli; hafta değişince silinir', async () => {
    const onCreate = vi.fn(() => Promise.resolve({ field: 'week', error: 'Bu hafta için rapor açılamaz (sunucu).' }))
    render(
      <LangProvider>
        <WeeklyReportCreate initial={{ year: NOW.year, week: NOW.week, teamId: '5' }} isAdmin={false} teams={[]} teamId={5} teamName="SY-A"
          onCancel={() => {}} onCreate={onCreate} onOpenExisting={vi.fn()} />
      </LangProvider>,
    )
    await waitFor(() => expect(submitBtn()).not.toBeDisabled())
    fireEvent.click(submitBtn())
    const err = await waitFor(() => {
      const el = document.querySelector('[data-slot="wr-create-week-error"]')
      if (!el) throw new Error('hata yok')
      return el
    })
    expect(err.textContent).toContain('Bu hafta için rapor açılamaz (sunucu).')
    expect(err.closest('[data-field="week"]')).toHaveAttribute('data-invalid', 'true')
    fireEvent.click(screen.getByRole('button', { name: new RegExp(`${esc(TR['wr.new.lastWeek'])}|${esc(EN['wr.new.lastWeek'])}`) }))
    await waitFor(() => expect(document.querySelector('[data-slot="wr-create-week-error"]')).toBeNull())
  })

  it.each([
    ['field=week', { success: false, status: 400, code: 'VALIDATION_FAILED', field: 'week', error: 'Hafta kapalı (field).' }, 'Hafta kapalı (field).'],
    ['fields.week', { success: false, status: 400, code: 'VALIDATION_FAILED', fields: { week: 'Hafta kapalı (fields).' } }, 'Hafta kapalı (fields).'],
  ])('sayfa: create %s → hata oluşturma ekranında hafta adımının altında, ekran açık kalır', async (_n, answer, text) => {
    api.weeklyReports.list.mockResolvedValue({ success: true, data: [] })
    api.weeklyReports.create.mockResolvedValue(answer)
    renderPage({ role: 'USER', global: false })
    await waitFor(() => expect(api.weeklyReports.list).toHaveBeenCalled())
    fireEvent.click((await screen.findAllByRole('button', { name: new RegExp(`${esc(TR['wr.newReport'])}|${esc(EN['wr.newReport'])}`) }))[0])
    await waitFor(() => expect(submitBtn()).not.toBeDisabled())
    fireEvent.click(submitBtn())
    await waitFor(() => expect(api.weeklyReports.create).toHaveBeenCalled())
    const err = await waitFor(() => {
      const el = document.querySelector('[data-slot="wr-create-week-error"]')
      if (!el) throw new Error('hata yok')
      return el
    })
    expect(err.textContent).toContain(text)
    expect(document.querySelector('[data-slot="wr-create"]')).not.toBeNull()
    expect(toastMock.error).not.toHaveBeenCalled()
  })
})
