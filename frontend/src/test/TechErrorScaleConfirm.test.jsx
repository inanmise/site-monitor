import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { channel, overview, reportResponse, openAllSections as openAll } from './helpers/techErrorFixtures.js'

// B2 birim sorusunun onayı (2026-12-25, kullanıcı isteği: "geçen ay x idi bu ay y — doğru mu" sorusunu onaylayacak yer yok,
// rapor eksik varmış gibi görünüyor): "Evet, doğru" soruyu onaylı satıra çevirir, hazırlık özetleri onu saymaz, "Onayı geri al"
// soruyu geri getirir; değerlerden biri değişince onay tutmaz. Salt okunur / onay kilidinde düğme yok.
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    techErrors: {
      overview: vi.fn(), template: vi.fn(), reports: vi.fn(), report: vi.fn(), saveReport: vi.fn(), send: vi.fn(),
      requestApproval: vi.fn(), decideApproval: vi.fn(), refreshTemplate: vi.fn(), downloadPdf: vi.fn(),
      imageUrl: (id) => `/api/tech-error-reports/images/${id}`,
    },
  }),
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import TechErrorReportsPage from '../components/techerror/TechErrorReportsPage.jsx'

const te = () => api.techErrors
const TITLE = 'Mobil Kanalı Teknik Hata Mesajları - Eylül 2026'
const chip = () => document.querySelector('[data-slot="te-ready-chip"]')
const totalField = () => document.querySelector('[data-field="values.total-tx"]')
const q = (sel) => totalField()?.querySelector(sel) ?? null
const sectionBadge = (id) => document.querySelector(`[data-slot="te-report"] [data-section="${id}"] [data-slot="te-section-ready"]`)

async function typeTotal(value) {
  const total = screen.getByRole('textbox', { name: 'Toplam işlem adedi' })
  fireEvent.change(total, { target: { value } })
  return total
}

beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  Object.defineProperty(document, 'visibilityState', { value: 'visible', configurable: true })
  window.history.replaceState({}, '', '/?tab=channelreports&te_view=report&te_ch=10&te_rep=100')
  te().overview.mockResolvedValue(overview())
  te().reports.mockImplementation(async (id) => ({ success: true, data: { channel: channel(Number(id), 'Mobil'), reports: [],
    default_period: { year: 2026, month: 9 } } }))
  te().report.mockResolvedValue(reportResponse())
  te().saveReport.mockImplementation(async (id, values, version) => ({ success: true, data: { version: version + 1, changed: true,
    updated_at: '2026-10-16T09:00:00Z', updated_by_name: 'Ayşe Yılmaz', values } }))
})

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('B2 onayı — "Evet, doğru"', () => {
  it('onay soruyu onaylı satıra çevirir, çip uyarıyı saymaz; geri al soruyu getirir; kayıt scale_ok taşır', async () => {
    openAll()
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    const total = await typeTotal('1000')
    const btn = await waitFor(() => { const b = q('[data-slot="te-scale-confirm"]'); if (!b) throw new Error('btn'); return b })
    // Ekran okuyucu: düğme alan adıyla adlanır; alanın açıklaması soruyu (düğmeyi değil) okutur
    expect(btn).toHaveAccessibleName('Doğru, onaylıyorum: Toplam işlem adedi')
    expect(btn).toHaveTextContent('Evet, doğru')
    const warn = q('[data-slot="te-scale-warn"]')
    expect(total.getAttribute('aria-describedby')?.split(' ')).toContain(warn.id)
    expect(chip()).toHaveTextContent('Görsel 0/3 · 1 boş alan · 1 uyarı')

    fireEvent.click(btn)
    const done = await waitFor(() => { const d = q('[data-slot="te-scale-confirmed"]'); if (!d) throw new Error('done'); return d })
    expect(done).toHaveTextContent('Onaylandı: geçen ay 1.000.000, bu ay 1.000')
    expect(q('[data-slot="te-scale-warn"]')).toBeNull()
    expect(total.getAttribute('aria-describedby')?.split(' ')).toContain(done.id)
    expect(chip()).toHaveTextContent('Görsel 0/3 · 1 boş alan')
    expect(chip()).not.toHaveTextContent('uyarı')

    // Kayıt onayı taşır (kanonik metin)
    fireEvent.click(screen.getByRole('button', { name: 'Kaydet' }))
    await waitFor(() => expect(te().saveReport).toHaveBeenCalled())
    const sent = te().saveReport.mock.calls.at(-1)[1]
    expect(sent.scale_ok).toEqual({ 'total-tx': '1000|1000000' })
    expect(sent.fields['total-tx']).toBe(1000)

    // Geri al: soru geri gelir
    fireEvent.click(within(q('[data-slot="te-scale"]')).getByRole('button', { name: 'Onayı geri al' }))
    await waitFor(() => expect(q('[data-slot="te-scale-warn"]')).not.toBeNull())
    expect(q('[data-slot="te-scale-confirmed"]')).toBeNull()
    expect(chip()).toHaveTextContent('1 uyarı')
  })

  it('onaydan sonra değer değişirse onay düşer ve soru yeni değerle geri gelir', async () => {
    openAll()
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    await typeTotal('1000')
    fireEvent.click(await waitFor(() => { const b = q('[data-slot="te-scale-confirm"]'); if (!b) throw new Error('btn'); return b }))
    await waitFor(() => expect(q('[data-slot="te-scale-confirmed"]')).not.toBeNull())
    await typeTotal('2000')
    const warn = await waitFor(() => { const w = q('[data-slot="te-scale-warn"]'); if (!w) throw new Error('warn'); return w })
    expect(warn).toHaveTextContent('bu ay 2.000')
    expect(q('[data-slot="te-scale-confirmed"]')).toBeNull()
    expect(chip()).toHaveTextContent('1 uyarı')
    // Kayıtta artık onay yok (eski onay yeni değeri tutmuyor)
    fireEvent.click(screen.getByRole('button', { name: 'Kaydet' }))
    await waitFor(() => expect(te().saveReport).toHaveBeenCalled())
    expect('scale_ok' in te().saveReport.mock.calls.at(-1)[1]).toBe(false)
  })

  it('kapalı bölüm rozeti yalnız uyarı kalınca "kontrol edilecek" der; saklanan onayla rozet ve çip uyarısı yok', async () => {
    const fields = { 'error-rate': 0.42, 'total-tx': 1000, 'sla-above': true }
    te().report.mockResolvedValue(reportResponse({ values: { fields, issues: {}, texts: {} } }))
    const { unmount } = render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    expect(sectionBadge('summary')).toHaveTextContent(/^1 kontrol edilecek$/)
    expect(sectionBadge('summary')).toHaveAttribute('data-check', '1')
    expect(chip()).toHaveTextContent('1 uyarı')
    unmount()

    te().report.mockResolvedValue(reportResponse({ values: { fields, issues: {}, texts: {}, scale_ok: { 'total-tx': '1000|1000000' } } }))
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    expect(sectionBadge('summary')).toBeNull()
    expect(chip()).not.toHaveTextContent('uyarı')
  })

  it('salt okunur raporda ve onay kilidinde düğme yok; saklanan onay satırı yine görünür', async () => {
    openAll()
    const fields = { 'error-rate': 0.42, 'total-tx': 1000, 'sla-above': true }
    te().report.mockResolvedValue(reportResponse({ can_edit: false, values: { fields, issues: {}, texts: {} } }))
    const { unmount } = render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    await waitFor(() => expect(q('[data-slot="te-scale-warn"]')).not.toBeNull())
    expect(q('[data-slot="te-scale-confirm"]')).toBeNull()
    unmount()

    // Onay kilidi (PO onayında): soru / onay görünür, düğmeler yok
    const base = reportResponse({ values: { fields, issues: {}, texts: {}, scale_ok: { 'total-tx': '1000|1000000' } } })
    base.data.channel = channel(10, 'Mobil', { approval_required: true, executive_count: 1, executive_emails: 'ceo@example.com' })
    base.data.report = { ...base.data.report, approval: { state: 'pending', raw_state: 'PENDING', stale: false, requested_at: '2026-10-13T09:00:00Z' } }
    base.data.approval_detail = { required: true, executive_count: 1, executive_emails: ['ceo@example.com'],
      approvers: [{ name: 'Mehmet Kaya', has_email: true }], requested_by_name: 'Ayşe Yılmaz', decided_by_name: null,
      can_request: false, is_approver: false, can_decide: false, can_send_executive: false }
    te().report.mockResolvedValue(base)
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    expect(document.querySelector('[data-slot="te-approval-lock"]')).not.toBeNull()
    const done = await waitFor(() => { const d = q('[data-slot="te-scale-confirmed"]'); if (!d) throw new Error('done'); return d })
    expect(done).toHaveTextContent('Onaylandı: geçen ay 1.000.000, bu ay 1.000')
    expect(q('[data-slot="te-scale-unconfirm"]')).toBeNull()
    expect(q('[data-slot="te-scale-confirm"]')).toBeNull()
  })
})
