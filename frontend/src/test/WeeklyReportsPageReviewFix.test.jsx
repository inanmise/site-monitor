import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within, act } from '@testing-library/react'
import { LangProvider } from '../i18n/index.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import { isoWeekInfo } from '../utils/isoWeek'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'
import { restoreRealTimers } from './helpers/fakeTimers.js'

/**
 * Haftalık raporlar — ön yüz inceleme düzeltmeleri (2026-11-26), sayfa akışları:
 *  - LM1 onay / listeden onay / iade / tekrar gönder: açılan sürüm gövdede gider; 409 WEEKLY_REPORT_STATE_CHANGED →
 *        sunucu metni + rapor ve liste yeniden okunur (başka 409 kodu yeniden okutmaz),
 *  - L2  düzenlenebilir raporda kaydedilmemiş değişiklik varsa karar / geri çekmeden ÖNCE kaydedilir; kaydedilemezse
 *        eylem yapılmaz,
 *  - L8  geri çekmede 403 → metin + yeniden okuma,   L9  eylem düğmesi kaybolunca odak rapor başlığına,
 *  - L6  Ctrl/⌘+S pencere açıkken de tarayıcıyı durdurur; çakışmada ne yapılacağını söyler,
 *  - L1  not alanı dışına bırakılan dosya sayfayı terk ettirmez,
 *  - L11 iade sonrası süre sayfa açıkken dolar: kaydet + salt okunur / kaydedilemediyse bant; 403 sonrası otomatik kayıt
 *        durur,
 *  - M2 / L7  geçen haftanın notu başka raporun görselini getirmez; ileti nereye eklendiğini söyler.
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
      create: vi.fn(), thisWeek: vi.fn(), completion: vi.fn(), facts: vi.fn(),
    },
    admin: { getTeams: vi.fn() },
  }),
}))

import { api } from '../api/client'
import WeeklyReportsPage from '../components/WeeklyReportsPage.jsx'

const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
const fmt = (s, a) => a.reduce((acc, v, i) => acc.split(`{${i}}`).join(String(v)), s)
const L = (k, ...a) => new RegExp(`^(?:${esc(fmt(TR[k], a))}|${esc(fmt(EN[k], a))})$`)
const Lp = (k, ...a) => new RegExp(`(?:${esc(fmt(TR[k], a))}|${esc(fmt(EN[k], a))})`)
const either = (k, ...a) => [fmt(TR[k], a), fmt(EN[k], a)]
const calledWithText = (mock, k, ...a) => mock.mock.calls.some(([m]) => either(k, ...a).includes(m))

const NOW = isoWeekInfo()
const OLD = { report_year: 2026, week_no: 32, week_label: '2026-W32' }
const CUR = { report_year: NOW.year, week_no: NOW.week, week_label: `${NOW.year}-W${NOW.week}` }
const BASE = {
  id: 10, team_id: 5, team_name: 'SY-A', ...OLD, status: 'PENDING_APPROVAL', version: 3,
  content_json: '{}', updated_at: '2026-08-10T10:00:00',
}
const STATE_CHANGED = { success: false, status: 409, code: 'WEEKLY_REPORT_STATE_CHANGED', error: 'Rapor bu arada geri çekildi.' }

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

async function editableUrgent() {
  return waitFor(() => {
    const inp = screen.getAllByLabelText(L('wr.urgent'))[0]
    expect(inp).not.toBeDisabled()
    return inp
  })
}
const futureIso = (ms) => new Date(Date.now() + ms).toISOString()
const pastIso = (ms) => new Date(Date.now() - ms).toISOString()
const ctrlS = () => fireEvent.keyDown(window, { key: 's', code: 'KeyS', ctrlKey: true })
const getCount = () => api.weeklyReports.get.mock.calls.length
const listCount = () => api.weeklyReports.list.mock.calls.length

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
  api.weeklyReports.reject.mockResolvedValue({ success: true })
  api.weeklyReports.resend.mockResolvedValue({ success: true })
  api.weeklyReports.withdraw.mockResolvedValue({ success: true })
  api.weeklyReports.save.mockResolvedValue({ success: true, data: { version: 4, status: 'PENDING_APPROVAL' } })
  api.admin.getTeams.mockResolvedValue({ success: true, data: [{ id: 5, name: 'SY-A' }] })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('LM1 — karar uçları açılan sürümle; 409 "rapor değişti" yeniden okur', () => {
  it('Onayla: sürüm gövdede; 409 STATE_CHANGED → sunucu metni, rapor + liste yeniden okunur, başarı denmez', async () => {
    arrange(BASE, { can_approve: true, can_edit: false })
    api.weeklyReports.approve.mockResolvedValue(STATE_CHANGED)
    await openReport()
    const g = getCount()
    const l = listCount()
    fireEvent.click((await screen.findAllByRole('button', { name: L('wr.approve') }))[0])
    await waitFor(() => expect(api.weeklyReports.approve).toHaveBeenCalledWith(10, 3))
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith('Rapor bu arada geri çekildi.'))
    await waitFor(() => expect(getCount()).toBeGreaterThan(g))
    expect(listCount()).toBeGreaterThan(l)
    expect(toastMock.success).not.toHaveBeenCalled()
  })

  it('409 metinsiz → kendi açıklayıcı metnimiz; BAŞKA 409 kodu (yönetici eksik) yeniden okutmaz', async () => {
    arrange(BASE, { can_approve: true, can_edit: false })
    api.weeklyReports.approve.mockResolvedValueOnce({ success: false, status: 409, code: 'WEEKLY_REPORT_STATE_CHANGED' })
      .mockResolvedValueOnce({ success: false, status: 409, code: 'MANAGER_CONTACT_MISSING', error: 'Yönetici iletişimi eksik' })
    await openReport()
    const g0 = getCount()
    fireEvent.click((await screen.findAllByRole('button', { name: L('wr.approve') }))[0])
    await waitFor(() => expect(calledWithText(toastMock.error, 'wr.stateChangedReloading')).toBe(true))
    await waitFor(() => expect(getCount()).toBeGreaterThan(g0))
    await waitFor(() => expect(screen.getAllByRole('button', { name: L('wr.approve') })[0]).not.toBeDisabled())
    const g1 = getCount()
    fireEvent.click(screen.getAllByRole('button', { name: L('wr.approve') })[0])
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith('Yönetici iletişimi eksik'))
    await new Promise((r) => setTimeout(r, 30))
    expect(getCount()).toBe(g1)                                  // yalnız "rapor değişti" yeniden okutur
  })

  it('İade Et: not + sürüm gider; 409 → pencere kapanır, rapor yeniden okunur', async () => {
    arrange(BASE, { can_approve: true, can_edit: false })
    api.weeklyReports.reject.mockResolvedValue(STATE_CHANGED)
    await openReport()
    fireEvent.click((await screen.findAllByRole('button', { name: L('wr.reject') }))[0])
    const dlg = await screen.findByRole('dialog')
    fireEvent.change(within(dlg).getByRole('textbox'), { target: { value: 'eksik' } })
    const g = getCount()
    fireEvent.click(within(dlg).getByRole('button', { name: L('wr.reject') }))
    await waitFor(() => expect(api.weeklyReports.reject).toHaveBeenCalledWith(10, 'eksik', 3))
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith('Rapor bu arada geri çekildi.'))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    await waitFor(() => expect(getCount()).toBeGreaterThan(g))
  })

  it('Tekrar gönder: 409 → metin + yeniden okuma (posta gitmedi)', async () => {
    arrange({ ...BASE, status: 'APPROVED' }, { can_approve: true, can_edit: false })
    api.weeklyReports.resend.mockResolvedValue(STATE_CHANGED)
    await openReport()
    const g = getCount()
    fireEvent.click((await screen.findAllByRole('button', { name: Lp('wr.resend') }))[0])
    await waitFor(() => expect(api.weeklyReports.resend).toHaveBeenCalledWith(10))
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith('Rapor bu arada geri çekildi.'))
    await waitFor(() => expect(getCount()).toBeGreaterThan(g))
    expect(toastMock.success).not.toHaveBeenCalled()
  })

  it('listeden Onayla: liste satırının sürümü gider; 409 → liste yeniden okunur', async () => {
    arrange(BASE, { can_approve: true })
    api.weeklyReports.approve.mockResolvedValue(STATE_CHANGED)
    renderPage()
    const row = await waitFor(() => {
      const tr = document.querySelector('tbody tr')
      if (!tr) throw new Error('satır yok')
      return tr
    })
    const l = listCount()
    pressMenuTrigger(within(row).getByLabelText(/İşlemler|Actions/))
    fireEvent.click(await screen.findByRole('menuitem', { name: L('wr.approve') }))
    await waitFor(() => expect(api.weeklyReports.approve).toHaveBeenCalledWith(10, 3))
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith('Rapor bu arada geri çekildi.'))
    await waitFor(() => expect(listCount()).toBeGreaterThan(l))
  })

  it('eski satır (sürüm bilinmiyor): sürüm gönderilmez — bugünkü istek', async () => {
    const noVersion = { ...BASE }
    delete noVersion.version
    arrange(noVersion, { can_approve: true, can_edit: false })
    await openReport()
    fireEvent.click((await screen.findAllByRole('button', { name: L('wr.approve') }))[0])
    await waitFor(() => expect(api.weeklyReports.approve).toHaveBeenCalledWith(10, undefined))
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('L2 / L8 / L9 — geri çekme ve karar öncesi kayıt', () => {
  it('L2: yönetici PENDING raporda yazdı → geri çekmeden ÖNCE kaydedilir (yazılanlar kaybolmaz), sonra geri çekilir', async () => {
    arrange(BASE, { can_approve: false, can_withdraw: true, can_edit: true })
    await openReport()
    fireEvent.change(await editableUrgent(), { target: { value: '7' } })
    fireEvent.click(await screen.findByRole('button', { name: L('wr.withdraw') }))
    await waitFor(() => expect(api.weeklyReports.withdraw).toHaveBeenCalledWith(10, 4))   // kaydın yeni sürümü
    expect(api.weeklyReports.save).toHaveBeenCalledTimes(1)
    expect(JSON.parse(api.weeklyReports.save.mock.calls[0][1]).item1.urgent).toBe(7)
    expect(api.weeklyReports.save.mock.invocationCallOrder[0]).toBeLessThan(api.weeklyReports.withdraw.mock.invocationCallOrder[0])
  })

  it('L2: kayıt başarısız → geri çekme YAPILMAZ (eylem yazılanları silmez)', async () => {
    arrange(BASE, { can_approve: false, can_withdraw: true, can_edit: true })
    api.weeklyReports.save.mockResolvedValue({ success: false, error: 'Kayıt reddedildi' })
    await openReport()
    fireEvent.change(await editableUrgent(), { target: { value: '7' } })
    fireEvent.click(await screen.findByRole('button', { name: L('wr.withdraw') }))
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith('Kayıt reddedildi'))
    await new Promise((r) => setTimeout(r, 30))
    expect(api.weeklyReports.withdraw).not.toHaveBeenCalled()
  })

  it('L2: onaydan önce de kaydedilir (posta son kayıtla gider)', async () => {
    arrange(BASE, { can_approve: true, can_edit: true })
    await openReport()
    fireEvent.change(await editableUrgent(), { target: { value: '2' } })
    fireEvent.click((await screen.findAllByRole('button', { name: L('wr.approve') }))[0])
    await waitFor(() => expect(api.weeklyReports.approve).toHaveBeenCalledWith(10, 4))
    expect(api.weeklyReports.save.mock.invocationCallOrder[0]).toBeLessThan(api.weeklyReports.approve.mock.invocationCallOrder[0])
  })

  it('L8: geri çekme 403 → sunucu metni, rapor yeniden okunur (düğme bayrağın yeni hâline göre)', async () => {
    arrange(BASE, { can_approve: false, can_withdraw: true })
    api.weeklyReports.withdraw.mockResolvedValue({ success: false, status: 403, error: 'Hafta penceresi kapandı' })
    await openReport()
    const g = getCount()
    fireEvent.click(await screen.findByRole('button', { name: L('wr.withdraw') }))
    await waitFor(() => expect(toastMock.error).toHaveBeenCalledWith('Hafta penceresi kapandı'))
    await waitFor(() => expect(getCount()).toBeGreaterThan(g))
    expect(calledWithText(toastMock.error, 'wr.withdrawUnsupported')).toBe(false)
  })

  it('L9: başarılı geri çekmede düğme kaybolur → odak <body>\'ye düşmez, rapor başlığına gelir', async () => {
    arrange(BASE, { can_approve: false, can_withdraw: true })
    await openReport()
    const btn = await screen.findByRole('button', { name: L('wr.withdraw') })
    api.weeklyReports.get.mockResolvedValue({ success: true, data: { report: { ...BASE, status: 'DRAFT', version: 4 }, images: [], can_withdraw: false } })
    btn.focus()
    fireEvent.click(btn)
    const title = () => document.querySelector('[data-wr-editor-header] [data-slot="page-title"]')
    await waitFor(() => expect(screen.queryByRole('button', { name: L('wr.withdraw') })).toBeNull())
    await waitFor(() => expect(document.activeElement).toBe(title()))
    expect(title().getAttribute('tabindex')).toBe('-1')
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('L6 — Ctrl/⌘+S kenar durumları', () => {
  beforeEach(() => arrange({ ...BASE, ...CUR, status: 'DRAFT' }))

  it('menü açıkken: tarayıcının "sayfayı kaydet"i YİNE engellenir, kayıt yapılmaz', async () => {
    await openReport()
    fireEvent.change(await editableUrgent(), { target: { value: '3' } })
    pressMenuTrigger(screen.getAllByRole('button', { name: L('wr.ed.more') })[0])
    await screen.findByRole('menu')
    expect(ctrlS()).toBe(false)                                // preventDefault yapıldı
    await new Promise((r) => setTimeout(r, 20))
    expect(api.weeklyReports.save).not.toHaveBeenCalled()
  })

  it('çakışma bandı açıkken: ne yapılacağı söylenir, ikinci kayıt denenmez', async () => {
    api.weeklyReports.save.mockResolvedValue({ success: false, error: 'VERSION_CONFLICT: Ayşe kaydetti' })
    await openReport()
    fireEvent.change(await editableUrgent(), { target: { value: '3' } })
    fireEvent.click(screen.getAllByRole('button', { name: Lp('wr.saveDraft') })[0])
    await waitFor(() => expect(api.weeklyReports.save).toHaveBeenCalledTimes(1))
    await screen.findByText(Lp('wr.conflictBanner', 'Ayşe kaydetti'))
    ctrlS()
    await waitFor(() => expect(calledWithText(toastMock.error, 'wr.saveResolveConflict')).toBe(true))
    expect(api.weeklyReports.save).toHaveBeenCalledTimes(1)
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('L1 — not alanı dışına bırakılan dosya', () => {
  const fire = (type, types) => {
    const ev = new Event(type, { bubbles: true, cancelable: true })
    Object.defineProperty(ev, 'dataTransfer', { value: { types } })
    document.body.dispatchEvent(ev)
    return ev
  }

  it('rapor açıkken dosya bırakma engellenir (sayfa dosyaya gitmez) + "alana bırakın" denir; metin sürüklemesine dokunulmaz', async () => {
    arrange({ ...BASE, ...CUR, status: 'DRAFT' })
    await openReport()
    await editableUrgent()
    expect(fire('dragover', ['Files']).defaultPrevented).toBe(true)
    expect(fire('drop', ['Files']).defaultPrevented).toBe(true)
    expect(calledWithText(toastMock.info, 'wr.img.dropOutside')).toBe(true)
    expect(fire('drop', ['text/plain']).defaultPrevented).toBe(false)
  })

  it('liste görünümünde koruma yok (rapor açık değil)', async () => {
    arrange(BASE)
    renderPage()
    await waitFor(() => expect(document.querySelector('tbody tr')).not.toBeNull())
    expect(fire('drop', ['Files']).defaultPrevented).toBe(false)
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('L11 — iade sonrası düzeltme süresi sayfa açıkken doluyor', () => {
  const rejected = (untilMs) => arrange({ ...BASE, status: 'REJECTED' }, { rejected_edit_days: 7, edit_until: futureIso(untilMs) })

  it('süre dolunca kaydedilmemiş değişiklik kaydedilir, bilgi verilir, rapor yeniden okunur', async () => {
    rejected(2500)
    api.weeklyReports.save.mockResolvedValue({ success: true, data: { version: 4, status: 'REJECTED' } })
    await openReport({ role: 'USER', global: false })
    fireEvent.change(await editableUrgent(), { target: { value: '6' } })
    const g = getCount()
    await waitFor(() => expect(calledWithText(toastMock.info, 'wr.graceEnded')).toBe(true), { timeout: 6000 })
    expect(api.weeklyReports.save).toHaveBeenCalledTimes(1)
    expect(JSON.parse(api.weeklyReports.save.mock.calls[0][1]).item1.urgent).toBe(6)
    await waitFor(() => expect(getCount()).toBeGreaterThan(g))
  })

  it('süre dolunca kayıt reddedildi (403): bant + salt okunur editör + yerel yedek; her dakika tekrar denenmez', async () => {
    rejected(2500)
    api.weeklyReports.save.mockResolvedValue({ success: false, status: 403, error: 'Düzeltme süresi doldu' })
    await openReport({ role: 'USER', global: false })
    fireEvent.change(await editableUrgent(), { target: { value: '6' } })
    await waitFor(() => expect(document.querySelector('[data-slot="wr-grace-ended"]')).not.toBeNull(), { timeout: 6000 })
    expect(calledWithText(toastMock.error, 'wr.graceEndedUnsaved')).toBe(true)
    expect(screen.getAllByLabelText(L('wr.urgent'))[0]).toBeDisabled()
    expect(localStorage.getItem('wr.draft.10')).toContain('"urgent\\":6')
    expect(api.weeklyReports.save).toHaveBeenCalledTimes(1)
  })

  it('çok uzak bitiş (> 24,8 gün): zamanlayıcı 6 saatlik dilimle kurulur — setTimeout taşıp hemen ateşlemez', async () => {
    const spy = vi.spyOn(globalThis, 'setTimeout')
    try {
      rejected(30 * 86400000)
      await openReport({ role: 'USER', global: false })
      await editableUrgent()
      // tarayıcı 2^31 − 1 ms'den uzun gecikmeyi 1 ms sayar: süre beklenmeden "doldu" denirdi
      const MAX_DELAY = 2 ** 31 - 1
      expect(spy.mock.calls.filter(([, ms]) => typeof ms === 'number' && ms > MAX_DELAY).map(([, ms]) => ms)).toEqual([])
      expect(spy.mock.calls.some(([, ms]) => ms === 6 * 60 * 60 * 1000)).toBe(true)
      await new Promise((r) => setTimeout(r, 100))
      expect(calledWithText(toastMock.info, 'wr.graceEnded')).toBe(false)
      expect(document.querySelector('[data-slot="wr-grace-ended"]')).toBeNull()
    } finally {
      spy.mockRestore()
    }
  })

  it('süre dolunca kayıt uzun sürüp başarısız olursa (arada editör salt okunur çizilir) yerel yedek YİNE yazılır', async () => {
    // CI'da sayfanın açılması saniyeler sürebilir: süre bitimine değişiklikten önce yeterli pay kalsın
    const untilMs = Date.now() + 6000
    arrange({ ...BASE, status: 'REJECTED' }, { rejected_edit_days: 7, edit_until: new Date(untilMs).toISOString() })
    let resolveSave
    api.weeklyReports.save.mockImplementation(() => new Promise((r) => { resolveSave = r }))
    await openReport({ role: 'USER', global: false })
    const inp = await editableUrgent()
    // değişiklik süre bitimine 1,5 sn'den az kala: 1,5 sn'lik yerel yedek gecikmesi ATEŞLEMEDEN süre dolar
    const wait = untilMs - Date.now() - 600
    if (wait > 0) await new Promise((r) => setTimeout(r, wait))
    fireEvent.change(inp, { target: { value: '6' } })
    await waitFor(() => expect(api.weeklyReports.save).toHaveBeenCalledTimes(1), { timeout: 4000 })
    // kayıt sürerken sayfa yeniden çizildi: süre geçti → editör salt okunur (yerel yedek gecikmesi iptal)
    await waitFor(() => expect(screen.getAllByLabelText(L('wr.urgent'))[0]).toBeDisabled(), { timeout: 4000 })
    expect(localStorage.getItem('wr.draft.10')).toBeNull()
    await act(async () => { resolveSave({ success: false, status: 500, error: 'Sunucu geçici olarak yanıt vermiyor.' }) })
    await waitFor(() => expect(document.querySelector('[data-slot="wr-grace-ended"]')).not.toBeNull())
    expect(calledWithText(toastMock.error, 'wr.graceEndedUnsaved')).toBe(true)
    expect(localStorage.getItem('wr.draft.10')).toContain('"urgent\\":6')
  })

  it('zamanlayıcı bitiş milisaniyesinde uyansa da (Linux) editör salt okunur çizilir — kural bitiş anını açık sayar', async () => {
    // Saat bitişten sonraki 300 ms boyunca TAM bitiş anını gösterir: zamanlayıcı tam vaktinde uyanan bir sistemi taklit eder.
    // Eski kod o an ateşleyip editörü (now <= until → düzenlenebilir) açık bırakıyordu; düzeltme bitişten SONRAKİ ilk ms'yi bekler.
    const realNow = Date.now.bind(Date)
    const untilMs = realNow() + 3000   // değişiklikten sonraki 1,5 sn yerel yedek bitişten ÖNCE yazılsın (sonradan çizim olmasın)
    const spy = vi.spyOn(Date, 'now').mockImplementation(() => {
      const r = realNow()
      return r >= untilMs && r < untilMs + 300 ? untilMs : r
    })
    try {
      arrange({ ...BASE, status: 'REJECTED' }, { rejected_edit_days: 7, edit_until: new Date(untilMs).toISOString() })
      api.weeklyReports.save.mockImplementation(() => new Promise(() => {}))
      await openReport({ role: 'USER', global: false })
      const inp = await editableUrgent()
      fireEvent.change(inp, { target: { value: '7' } })
      await waitFor(() => expect(api.weeklyReports.save).toHaveBeenCalledTimes(1), { timeout: 4000 })
      await waitFor(() => expect(screen.getAllByLabelText(L('wr.urgent'))[0]).toBeDisabled(), { timeout: 4000 })
    } finally {
      spy.mockRestore()
    }
  })

  it('süre ZATEN dolmuşken sunucu "düzenlenebilir" dediyse (saat farkı) zamanlayıcı hemen ateşlemez — sunucu karar verir', async () => {
    arrange({ ...BASE, status: 'REJECTED' }, { can_edit: true, rejected_edit_days: 7, edit_until: pastIso(5000) })
    await openReport({ role: 'USER', global: false })
    await editableUrgent()
    await new Promise((r) => setTimeout(r, 200))
    expect(calledWithText(toastMock.info, 'wr.graceEnded')).toBe(false)
    expect(document.querySelector('[data-slot="wr-grace-ended"]')).toBeNull()
    expect(screen.getAllByLabelText(L('wr.urgent'))[0]).not.toBeDisabled()
  })
})

describe('L11 — 403 sonrası otomatik kayıt durur', () => {
  afterEach(() => restoreRealTimers())

  it('ilk otomatik kayıt 403 aldı → sonraki dakikalarda istek GİTMEZ', async () => {
    arrange({ ...BASE, ...CUR, status: 'DRAFT' })
    api.weeklyReports.save.mockResolvedValue({ success: false, status: 403, error: 'Yetki kalktı' })
    await openReport()
    const inp = await editableUrgent()
    vi.useFakeTimers({ shouldAdvanceTime: true })
    fireEvent.change(inp, { target: { value: '3' } })
    await act(async () => { await vi.advanceTimersByTimeAsync(60500) })
    await waitFor(() => expect(api.weeklyReports.save).toHaveBeenCalledTimes(1))
    await act(async () => { await vi.advanceTimersByTimeAsync(130000) })
    expect(api.weeklyReports.save).toHaveBeenCalledTimes(1)
  })
})

// ──────────────────────────────────────────────────────────────────────────────────────────────────────
describe('M2 / L7 — sayfa: geçen haftanın notu ve "Sistemden ekle"', () => {
  const PREV_NOTE = 'Bakım yapıldı ![Eski grafik](/api/weekly-reports/images/812) ve ![Kendi](/api/weekly-reports/images/5)'

  it('başka raporun görseli kopyalanmaz (yerine metin), kendi görseli kalır; ileti "sona eklendi" + alınmayan görsel sayısı', async () => {
    arrange({ ...BASE, ...CUR, status: 'DRAFT', content_json: JSON.stringify({ item3: { notes_md: 'bu hafta' } }) }, { images: [{ id: 5, caption: 'Kendi' }] })
    api.weeklyReports.get.mockResolvedValue({ success: true, data: { report: { ...BASE, ...CUR, status: 'DRAFT', content_json: JSON.stringify({ item3: { notes_md: 'bu hafta' } }) }, images: [{ id: 5, caption: 'Kendi' }] } })
    api.weeklyReports.previous.mockResolvedValue({ success: true, data: { week_label: '2026-W45', content_json: JSON.stringify({ item3: { notes_md: PREV_NOTE } }) } })
    api.weeklyReports.save.mockResolvedValue({ success: true, data: { version: 4, status: 'DRAFT' } })
    await openReport()
    await editableUrgent()
    fireEvent.click(await screen.findByRole('button', { name: Lp('wr.prevShow', '2026-W45') }))
    fireEvent.click(await waitFor(() => {
      const b = document.querySelector('[data-slot="wr-prev-insert"]')
      if (!b) throw new Error('ekle düğmesi yok')
      return b
    }))
    await waitFor(() => expect(calledWithText(toastMock.success, 'wr.prevInsertedEnd')).toBe(true))
    expect(calledWithText(toastMock.info, 'wr.prevImagesNotCopied', 1)).toBe(true)
    fireEvent.click(screen.getAllByRole('button', { name: Lp('wr.saveDraft') })[0])
    await waitFor(() => expect(api.weeklyReports.save).toHaveBeenCalledTimes(1))
    const notes = JSON.parse(api.weeklyReports.save.mock.calls[0][1]).item3.notes_md
    expect(notes.startsWith('bu hafta')).toBe(true)
    expect(notes).not.toContain('images/812')
    expect(notes).toContain('/api/weekly-reports/images/5')
    expect(either('wr.prevImageNotCopied', 'Eski grafik').some((s) => notes.includes(s))).toBe(true)
  })

  it('Sistemden ekle: tablo imleç bilinmeden eklenince ileti "notun sonuna" der', async () => {
    arrange({ ...BASE, ...CUR, status: 'DRAFT' })
    api.weeklyReports.facts.mockResolvedValue({ success: true, data: { kind: 'maintenance', rows: [{ window_id: 1, start: '2026-11-20T08:00:00', title: 'Bakım penceresi' }] } })
    await openReport()
    await editableUrgent()
    const tools = document.querySelector('[data-slot="wr-section-tools"][data-section="item3"]')
    fireEvent.click(tools.querySelector('[data-slot="wr-facts-open"]'))
    const box = await screen.findByRole('checkbox', { name: L('wr.facts.selectAll') })
    fireEvent.click(box)
    fireEvent.click(screen.getByRole('button', { name: L('wr.facts.insert', 1) }))
    await waitFor(() => expect(calledWithText(toastMock.success, 'wr.facts.insertedEnd')).toBe(true))
    expect(calledWithText(toastMock.success, 'wr.facts.inserted')).toBe(false)
  })
})
