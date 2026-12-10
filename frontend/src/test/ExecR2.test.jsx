import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'

// R2 (2026-12-10): yöneticinin notu (kart + düzenleyici), gönderim öncesi gözden geçirme şeridi ve 12 aylık eğilim modeli.
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    executiveSummary: { note: vi.fn(), saveNote: vi.fn(), approveReview: vi.fn(), trend: vi.fn(), get: vi.fn(), getSettings: vi.fn(),
      teams: vi.fn(), team: vi.fn(), downloadPdf: vi.fn() },
  }),
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { ExecNoteCard, ExecNoteEditor, ExecReviewBanner } from '../components/executive/ExecNoteReview.jsx'
import { monthlyTrendPoints, teamToForm, teamToBody, TREND_METRICS } from '../components/executive/executiveModel.js'
import ExecutiveSummaryPage from '../components/executive/ExecutiveSummaryPage.jsx'
import { r2Response, NOTE_VIEW, SETTINGS, TEAMS, TEAM_DETAIL } from './helpers/executiveFixtures.js'

const ex = () => api.executiveSummary
const VIEW = { text: 'Eski not', version: 2, max_chars: 2000, locked: false, updated_by: 'Ayşe Yılmaz', updated_at: '2026-10-01T07:00:00Z' }

beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
})

describe('eğilim modeli', () => {
  it('veri yok ayı boşluk (null) olur, asla 0 değil; ölçüler sabit sırada', () => {
    const section = { tables: [{ code: 'months', rows: [
      { month: '2026-08', availability: 99.9, alarms: 4, source: 'snapshot' },
      { month: '2026-09', availability: null, alarms: null, source: 'none' },
      { month: 'bozuk' },
    ] }] }
    const pts = monthlyTrendPoints(section, 'availability', 'tr')
    expect(pts.map((p) => p.value)).toEqual([99.9, null])
    expect(pts[1].source).toBe('none')
    expect(monthlyTrendPoints(null, 'alarms')).toEqual([])
    expect(TREND_METRICS).toEqual(['availability', 'alarms', 'mttr'])
  })

  it('takım gözden geçirme anahtarı yalnız sunucu desteklerse gövdeye girer', () => {
    const f = teamToForm({ enabled: true, review_enabled: true, member_ids: [], extra_emails: [] })
    expect(f.reviewSupported).toBe(true)
    expect(f.reviewEnabled).toBe(true)
    expect(teamToBody({ ...f, reviewEnabled: false })).toMatchObject({ review_enabled: false })
    const old = teamToForm({ enabled: true, member_ids: [], extra_emails: [] })
    expect(old.reviewSupported).toBe(false)
    expect(teamToBody(old)).not.toHaveProperty('review_enabled')
  })
})

describe('yöneticinin notu', () => {
  it('kart: not varsa yazan + zaman ve zengin metin; boş not çizilmez', () => {
    const { container, rerender } = render(<ExecNoteCard note={{ text: 'Bu ay **iki** kesinti', updated_by: 'Ayşe Yılmaz', updated_at: '2026-10-01T07:00:00Z' }} />)
    expect(screen.getByRole('region', { name: 'Yöneticinin notu' })).toBeInTheDocument()
    expect(container.querySelector('[data-slot="ex-note-text"] strong')?.textContent).toBe('iki')
    expect(container.querySelector('[data-slot="ex-note-by"]').textContent).toContain('Ayşe Yılmaz')
    rerender(<ExecNoteCard note={{ text: '   ' }} />)
    expect(container.querySelector('[data-slot="ex-note"]')).toBeNull()
  })

  it('düzenleyici: değişmeyen metin kaydedilmez; değişen metin sürümle gider', async () => {
    ex().note.mockResolvedValue({ success: true, data: VIEW })
    ex().saveNote.mockResolvedValue({ success: true, data: { ...VIEW, text: 'Yeni not', version: 3 } })
    const { container } = render(<ExecNoteEditor month="2026-09" team={null} />)
    await waitFor(() => expect(container.querySelector('textarea')).not.toBeNull())
    const save = container.querySelector('[data-slot="ex-note-save"]')
    expect(save).toBeDisabled()
    fireEvent.change(container.querySelector('textarea'), { target: { value: 'Yeni not' } })
    expect(save).not.toBeDisabled()
    fireEvent.click(save)
    await waitFor(() => expect(ex().saveNote).toHaveBeenCalledWith({ month: '2026-09', team: null, text: 'Yeni not', version: 2 }))
  })

  it('düzenleyici: sürüm çakışması (409) notu yeniden okur; gönderilmiş ay kilitli', async () => {
    ex().note.mockResolvedValueOnce({ success: true, data: VIEW })
      .mockResolvedValueOnce({ success: true, data: { ...VIEW, text: 'Başkasının notu', version: 5 } })
    ex().saveNote.mockResolvedValue({ success: false, status: 409, code: 'CONCURRENT_MODIFICATION' })
    const { container } = render(<ExecNoteEditor month="2026-09" team="7" />)
    await waitFor(() => expect(container.querySelector('textarea')).not.toBeNull())
    fireEvent.change(container.querySelector('textarea'), { target: { value: 'Benim notum' } })
    fireEvent.click(container.querySelector('[data-slot="ex-note-save"]'))
    await waitFor(() => expect(container.querySelector('textarea').value).toBe('Başkasının notu'))
    expect(ex().note).toHaveBeenCalledTimes(2)
  })

  it('düzenleyici: kilitli ayda kaydet düğmesi yok, açıklama görünür; okuma hatası yeniden denenebilir', async () => {
    ex().note.mockResolvedValueOnce({ success: true, data: { ...VIEW, locked: true } })
    const { container, unmount } = render(<ExecNoteEditor month="2026-09" team={null} />)
    await waitFor(() => expect(container.querySelector('[data-slot="te-rich-readonly"]')).not.toBeNull())
    expect(container.querySelector('[data-slot="ex-note-save"]')).toBeNull()
    expect(container.querySelector('textarea')).toBeNull()
    expect(container.textContent).toContain('gönderildi')
    unmount()
    ex().note.mockResolvedValueOnce({ success: false, error: 'Okunamadı' }).mockResolvedValueOnce({ success: true, data: VIEW })
    render(<ExecNoteEditor month="2026-09" team={null} />)
    fireEvent.click(await screen.findByRole('button', { name: 'Tekrar dene' }))
    await waitFor(() => expect(ex().note).toHaveBeenCalledTimes(3))
  })
})

describe('gözden geçirme şeridi', () => {
  it('beklemiyorsa çizilmez; bekliyorsa onay sorulur, onaylanınca gönderilir ve sayfa yenilenir', async () => {
    const { container, rerender } = render(<ExecReviewBanner review={{ awaiting: false }} month="2026-09" team={null} />)
    expect(container.querySelector('[data-slot="ex-review"]')).toBeNull()
    const onDone = vi.fn()
    ex().approveReview.mockResolvedValue({ success: true, data: { status: 'SENT' } })
    rerender(<ExecReviewBanner review={{ awaiting: true, auto_send_at: '2026-10-04T06:00:05Z', auto_send_days: 3 }}
      month="2026-09" team={null} onDone={onDone} />)
    expect(container.querySelector('[data-slot="ex-review"]').textContent).toContain('3')
    fireEvent.click(container.querySelector('[data-slot="ex-review-approve"]'))
    const dlg = await screen.findByRole('dialog')
    fireEvent.click(within(dlg).getByRole('button', { name: 'Onayla ve gönder' }))
    await waitFor(() => expect(ex().approveReview).toHaveBeenCalledWith({ month: '2026-09', team: null }))
    await waitFor(() => expect(onDone).toHaveBeenCalled())
  })
})


describe('sayfa — R2 bölümleri, not, gözden geçirme, eğilim grafiği', () => {
  it('not kartı en üstte, gözden geçirme şeridi ve not düzenleyici; kesinti / alan adı / eğilim bölümleri sırasıyla', async () => {
    window.history.replaceState({}, '', '/?tab=executive')
    ex().get.mockResolvedValue(r2Response())
    ex().getSettings.mockResolvedValue({ success: true, data: SETTINGS })
    ex().teams.mockResolvedValue({ success: true, data: TEAMS })
    ex().team.mockResolvedValue({ success: true, data: TEAM_DETAIL })
    ex().note.mockResolvedValue({ success: true, data: NOTE_VIEW })
    const { container } = render(<ExecutiveSummaryPage globalAdmin />)
    await screen.findByRole('region', { name: 'Yöneticinin notu' })
    const keys = [...container.querySelectorAll('[data-slot="ex-section"]')].map((el) => el.getAttribute('data-key'))
    expect(keys).toEqual(['availability', 'outages', 'noise', 'expirations', 'domain-expirations', 'renewals', 'tls-grade',
      'crypto-readiness', 'data-quality', 'trend'])
    expect(container.querySelector('[data-slot="ex-review"]')).not.toBeNull()
    await waitFor(() => expect(container.querySelector('[data-slot="ex-note-editor"]')).not.toBeNull())
    expect(container.querySelector('[data-slot="ex-monthly-trend"]')).not.toBeNull()
    expect(container.querySelector('[data-slot="ex-section"][data-key="outages"]').textContent).toContain('Ayın kesintileri')
  })

  it('canlı hesapta not düzenleyici yok; yapılandırıcı değilse gözden geçirme şeridi yok', async () => {
    window.history.replaceState({}, '', '/?tab=executive')
    ex().get.mockResolvedValue(r2Response({ review: undefined, can_edit_note: false }))
    const { container } = render(<ExecutiveSummaryPage />)
    await screen.findByRole('region', { name: 'Yöneticinin notu' })
    expect(container.querySelector('[data-slot="ex-review"]')).toBeNull()
    expect(container.querySelector('[data-slot="ex-note-editor"]')).toBeNull()
  })
})
