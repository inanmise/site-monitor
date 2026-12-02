import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from '@testing-library/react'
import { LangProvider } from '../i18n/index.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

/**
 * Haftalık raporlar — arka ucun M2 sözleşmesi, sayfa (2026-12-02):
 *  - rapor oluştururken ("geçen haftanın notlarıyla") yanıtın `carry_images_removed` alanı > 0 ise kaç görselin
 *    kopyalanmadığı söylenir; 0 ya da alan YOK (eski pod) → hiçbir şey denmez,
 *  - görsel silme reddinde gösterilen hafta bağlantısı sayfanın rapor açma yolundan geçer (kaydedilmemiş değişiklik
 *    sorusu + kilit bırakma), o raporu açar.
 */
const confirmMock = vi.fn(() => Promise.resolve(true))
const toastMock = { success: vi.fn(), error: vi.fn(), info: vi.fn() }
vi.mock('@uiw/react-md-editor/nohighlight', () => ({ default: ({ value }) => <textarea readOnly value={value ?? ''} />, commands: { bold: {}, italic: {}, group: () => ({}) } }))
vi.mock('react-markdown', () => ({ default: ({ children }) => <div>{children}</div> }))
vi.mock('remark-gfm', () => ({ default: () => {} }))
vi.mock('../components/WeeklyKpiStrip.jsx', () => ({ default: () => <div data-testid="kpi" /> }))
vi.mock('../components/WeeklySummaryBrief.jsx', () => ({ default: () => <div data-testid="brief" /> }))
vi.mock('../components/WeeklyMonitoringStrip.jsx', () => ({ default: () => <div data-testid="mon" /> }))
vi.mock('../components/WeeklyCompletionBoard.jsx', () => ({ default: () => <div data-testid="board" /> }))
vi.mock('../components/ui/Dialog.jsx', () => ({ useDialog: () => ({ showConfirm: confirmMock }), DialogProvider: ({ children }) => children }))
vi.mock('../components/ui/Toast.jsx', () => ({ useToast: () => toastMock, ToastProvider: ({ children }) => children }))
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => String(s ?? ''),
  api: withApiFallback({
    weeklyReports: {
      years: vi.fn(), list: vi.fn(), get: vi.fn(), lock: vi.fn(), unlock: vi.fn(), save: vi.fn(), submit: vi.fn(),
      approve: vi.fn(), reject: vi.fn(), reopen: vi.fn(), resend: vi.fn(), remove: vi.fn(), kpis: vi.fn(), monitoringStats: vi.fn(),
      mails: vi.fn(), uploadImage: vi.fn(), transfer: vi.fn(), deadline: vi.fn(), thisWeek: vi.fn(), suggestions: vi.fn(), previous: vi.fn(),
      create: vi.fn(), deleteImage: vi.fn(),
    },
    admin: { getTeams: vi.fn() },
  }),
}))
import { api } from '../api/client'
import WeeklyReportsPage from '../components/WeeklyReportsPage.jsx'

const fmt = (s, a) => String(s).replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const isKey = (k, ...a) => (msg) => msg === fmt(TR[k], a) || msg === fmt(EN[k], a)
const infoCalls = () => toastMock.info.mock.calls.map((c) => c[0])

const CONTENT = JSON.stringify({ version: 1, item1: { total: 0, urgent: 0, high: 0, medium: 0, low: 0, notes_md: '' }, item2: { open_incidents: 0, problem_records: 0, postmortems: 0, notes_md: '' }, item3: { notes_md: '' }, item4: { channels: [] } })
const base = (o) => ({ team_id: 5, report_year: 2026, week_no: 37, week_label: '2026-W37', version: 1, content_json: CONTENT, updated_at: '2026-09-10T10:00:00', created_by: 'Ekip Üyesi', ...o })
const DRAFT = base({ id: 11, status: 'DRAFT', week_no: 36, week_label: '2026-W36' })
const SENT = base({ id: 12, status: 'APPROVED', sent_at: '2026-09-01T10:00:00', week_no: 35, week_label: '2026-W35' })
const THIS_WEEK = { year: 2026, week: 37, week_label: '2026-W37', due_at: '2099-01-01T12:00:00', is_past: false, deadline_day: 'FRI', deadline_time: '15:00',
  teams: [{ team_id: 5, team_name: 'SY-A', status: 'DRAFT', report_id: 11 }, { team_id: 6, team_name: 'SY-B', status: 'MISSING', report_id: null }] }

const renderPage = () => render(<LangProvider><WeeklyReportsPage systemRole="ADMIN" globalAdmin teamId={5} teamName="SY-A" /></LangProvider>)

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  confirmMock.mockResolvedValue(true)
  window.history.replaceState({}, '', '/?tab=weeklyreports')
  api.weeklyReports.years.mockResolvedValue({ success: true, data: [2026] })
  api.weeklyReports.list.mockResolvedValue({ success: true, data: [DRAFT, SENT] })
  api.weeklyReports.thisWeek.mockResolvedValue({ success: true, data: THIS_WEEK })
  api.weeklyReports.get.mockImplementation(async (id) => {
    const r = [DRAFT, SENT].find((x) => x.id === id)
    if (!r) return { success: false, error: 'yok' }
    return { success: true, data: { report: r, images: r.id === 11 ? [{ id: 2, caption: 'Grafik' }] : [] } }
  })
  api.weeklyReports.lock.mockResolvedValue({ success: true, data: { acquired: true } })
  api.weeklyReports.unlock.mockResolvedValue({ success: true })
  api.weeklyReports.kpis.mockResolvedValue({ success: true, data: null })
  api.weeklyReports.monitoringStats.mockResolvedValue({ success: true, data: null })
  api.weeklyReports.deadline.mockResolvedValue({ success: true, data: { day: 'FRI', time: '15:00', day_tr: 'Cuma', day_en: 'Friday' } })
  api.weeklyReports.suggestions.mockResolvedValue({ success: true, data: {} })
  api.weeklyReports.previous.mockResolvedValue({ success: true, data: null })
  api.admin.getTeams.mockResolvedValue({ success: true, data: [{ id: 5, name: 'SY-A' }, { id: 6, name: 'SY-B' }] })
})
afterEach(() => { window.history.replaceState({}, '', '/') })

async function createWithCarry() {
  renderPage()
  const strip = await screen.findByRole('region', { name: /^(Bu hafta|This week)$/ })
  fireEvent.click(strip.querySelector('[data-slot="collapsible-trigger"]'))
  fireEvent.click(within(strip).getByText(/^(Oluştur|Create)$/))
  await screen.findByRole('heading', { name: /Yeni Hafta Raporu|New Weekly Report/ })
  fireEvent.click(screen.getByLabelText(/Geçen haftanın notlarıyla|last week's notes/))
  const cta = screen.getByRole('button', { name: /^(Raporu oluştur|Create report)$/ })
  await waitFor(() => expect(cta).toBeEnabled())
  fireEvent.click(cta)
  await waitFor(() => expect(api.weeklyReports.create).toHaveBeenCalledWith(expect.objectContaining({ carry_notes: true })))
  await waitFor(() => expect(toastMock.success).toHaveBeenCalled())
}

describe('M2 — rapor oluştururken kopyalanmayan görseller', () => {
  it('carry_images_removed > 0: kaç görselin kopyalanmadığı söylenir', async () => {
    api.weeklyReports.create.mockResolvedValue({ success: true, data: { id: 11 }, carry_images_removed: 3 })
    await createWithCarry()
    await waitFor(() => expect(infoCalls().some(isKey('wr.carryImagesNotCopied', 3))).toBe(true))
  })

  it('carry_images_removed = 0: ileti yok', async () => {
    api.weeklyReports.create.mockResolvedValue({ success: true, data: { id: 11 }, carry_images_removed: 0 })
    await createWithCarry()
    expect(infoCalls().some((m) => isKey('wr.carryImagesNotCopied', 0)(m))).toBe(false)
    expect(infoCalls().filter((m) => /görsel|image/i.test(String(m)))).toEqual([])
  })

  it('alan YOK (eski pod): bilinmiyor — hiçbir şey denmez (0 sayılmaz)', async () => {
    api.weeklyReports.create.mockResolvedValue({ success: true, data: { id: 11 } })
    await createWithCarry()
    expect(infoCalls().filter((m) => /görsel|image/i.test(String(m)))).toEqual([])
  })
})

describe('M2 — silme reddindeki hafta bağlantısı', () => {
  it('başka raporda kullanılıyor: hafta bağlantısı o raporu sayfanın açma yolundan açar (kilit bırakılır)', async () => {
    window.history.replaceState({}, '', '/?tab=weeklyreports&w_id=11')
    api.weeklyReports.deleteImage.mockResolvedValue({
      success: false, code: 'WEEKLY_IMAGE_IN_USE', error: 'Bu görsel başka bir haftalık raporda da kullanılıyor (2026-W35).',
      used_by: [{ report_id: 12, week_label: '2026-W35' }], used_more: false,
    })
    renderPage()
    const toggle = await waitFor(() => { const b = document.querySelector('[data-slot="wr-images-toggle"]'); expect(b).not.toBeNull(); return b })
    fireEvent.click(toggle)
    fireEvent.click(document.querySelector('[data-slot="wr-image-delete"]'))
    const link = await waitFor(() => { const a = document.querySelector('[data-slot="wr-image-used-by-link"]'); expect(a).not.toBeNull(); return a })
    expect(link.textContent).toBe('2026-W35')
    expect(document.querySelectorAll('[data-slot="wr-image"]')).toHaveLength(1)
    expect(toastMock.success).not.toHaveBeenCalled()
    fireEvent.click(link)
    await waitFor(() => expect(api.weeklyReports.get).toHaveBeenCalledWith(12))
    expect(api.weeklyReports.unlock).toHaveBeenCalledWith(11)
    await waitFor(() => expect(window.location.search).toContain('w_id=12'))
  })
})
