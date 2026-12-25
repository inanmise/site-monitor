import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within, act } from './test-utils.jsx'
import { channel, overview, reportResponse } from './helpers/techErrorFixtures.js'

// Hızlı ilerleme (2026-12-25, UX paketi A — kullanıcı onayı): düzenleyicide doluluk çubuğu, "sıradaki boş alan" (+ Alt+N)
// ve alan arama; kanal listesinde dönem raporunun doluluğu; "bu ayın tüm raporlarını aç" (isteğe bağlı geçen ayın metinleri).
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    techErrors: {
      overview: vi.fn(), template: vi.fn(), reports: vi.fn(), report: vi.fn(), saveReport: vi.fn(), send: vi.fn(),
      createReport: vi.fn(), createChannel: vi.fn(), updateChannel: vi.fn(), deleteChannel: vi.fn(), reorderChannels: vi.fn(),
      requestApproval: vi.fn(), decideApproval: vi.fn(), refreshTemplate: vi.fn(), downloadPdf: vi.fn(),
      imageUrl: (id) => `/api/tech-error-reports/images/${id}`,
    },
  }),
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import TechErrorReportsPage from '../components/techerror/TechErrorReportsPage.jsx'
import PeriodReadinessMeter from '../components/techerror/progress/PeriodReadinessMeter.jsx'
import { ReportProgress, NextEmptyButton, FieldSearch } from '../components/techerror/progress/ReportProgressParts.jsx'

const te = () => api.techErrors
const TITLE = 'Mobil Kanalı Teknik Hata Mesajları - Eylül 2026'
const SUMMARY = 'Mobil Kanalı — Eylül 2026 Özeti'

const progress = () => document.querySelector('[data-slot="te-progress"]')
const nextBtn = () => document.querySelector('[data-slot="te-next-empty"]')
const searchBtn = () => document.querySelector('[data-slot="te-field-search"]')
const meterOf = (row) => row?.querySelector('[data-slot="te-channel-readiness"]') ?? null
const rowOf = (id) => document.querySelector(`[data-slot="te-channel-row"][data-channel="${id}"]`)
const dialog = () => document.querySelector('[data-slot="te-bulkopen"]')
const rowsInDialog = () => [...document.querySelectorAll('[data-slot="te-bulkopen-row"]')]

beforeEach(() => {
  try { localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
})

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('yapraklar (doğrudan çizim)', () => {
  it('doluluk çubuğu: bilinmiyorsa yüzde ve çubuk yok; kısmi nötr; tam ama hazır değil nötr; yalnız hazır yeşil', () => {
    const { rerender } = render(<ReportProgress state="unknown" percent={null} filled={null} total={null} />)
    expect(progress()).toHaveAttribute('data-state', 'unknown')
    expect(progress()).toHaveTextContent('Doluluk hesaplanamadı')
    expect(screen.queryByRole('progressbar')).toBeNull()
    expect(document.querySelector('[data-slot="te-progress-pct"]')).toBeNull()

    rerender(<ReportProgress state="partial" percent={66} filled={2} total={3} />)
    expect(progress()).toHaveTextContent('Doluluk: 2 / 3 dolu')
    expect(document.querySelector('[data-slot="te-progress-pct"]')).toHaveTextContent('%66')
    const bar = screen.getByRole('progressbar', { name: 'Raporun doluluk oranı' })
    expect(bar).toHaveAttribute('aria-valuenow', '66')
    expect(bar.querySelector('[data-slot="progress-indicator"]').className).toContain('bg-primary')
    expect(bar.querySelector('[data-slot="progress-indicator"]').className).not.toContain('bg-success')

    rerender(<ReportProgress state="full" percent={100} filled={3} total={3} />)
    expect(progress()).toHaveTextContent('Tüm alanlar dolu (3 / 3) — kontrol edilecek noktalar')
    expect(screen.getByRole('progressbar').querySelector('[data-slot="progress-indicator"]').className).not.toContain('bg-success')

    rerender(<ReportProgress state="ready" percent={100} filled={3} total={3} />)
    expect(progress()).toHaveTextContent('rapor hazır')
    expect(screen.getByRole('progressbar').querySelector('[data-slot="progress-indicator"]').className).toContain('bg-success')

    rerender(<ReportProgress state="empty" percent={null} filled={0} total={0} />)
    expect(progress()).toHaveTextContent('Bu şablonda doldurulacak alan yok')
    expect(screen.queryByRole('progressbar')).toBeNull()
  })

  it('sıradaki boş alan düğmesi: sayı rozeti (ekran okuyucuya cümle), sayı 0 iken rozet yok; Alt+N kısayolu duyurulur', () => {
    const onNext = vi.fn()
    const { rerender } = render(<NextEmptyButton count={5} onNext={onNext} />)
    expect(nextBtn()).toHaveAttribute('data-count', '5')
    expect(nextBtn()).toHaveAttribute('aria-keyshortcuts', 'Alt+N')
    expect(nextBtn()).toHaveAccessibleName(/Sıradaki boş alan.*5 boş alan/)
    fireEvent.click(nextBtn())
    expect(onNext).toHaveBeenCalledTimes(1)
    rerender(<NextEmptyButton count={0} onNext={onNext} />)
    expect(nextBtn()).toHaveAccessibleName('Sıradaki boş alan')
  })

  it('kanal doluluğu: yüzde + dolu / toplam + adlı çubuk; rapor yok / eski sunucu / bozuk ölçü → hiçbir şey', () => {
    const { rerender, container } = render(<PeriodReadinessMeter ch={{ id: 1, name: 'Mobil', period_report: { id: 9, readiness: { filled: 2, total: 3 } } }} />)
    const m = container.querySelector('[data-slot="te-channel-readiness"]')
    expect(m).toHaveAttribute('data-percent', '66')
    expect(m).toHaveTextContent('Doluluk %66 · 2 / 3')
    const bar = screen.getByRole('progressbar', { name: 'Mobil — bu dönemin raporunun doluluğu' })
    expect(bar).toHaveAttribute('aria-valuenow', '66')
    // Dolu olmak gönderilmeye hazır demek değil: çubuk asla yeşil değil
    expect(bar.querySelector('[data-slot="progress-indicator"]').className).not.toContain('bg-success')
    for (const ch of [
      { id: 1, name: 'A', period_report: null },
      { id: 1, name: 'A', period_report: { id: 9 } },
      { id: 1, name: 'A', period_report: { id: 9, readiness: { filled: 0, total: 0 } } },
      { id: 1, name: 'A', period_report: { id: 9, readiness: { filled: '1', total: 3 } } },
      { id: 1, name: 'A' },
    ]) {
      rerender(<PeriodReadinessMeter ch={ch} />)
      expect(container.querySelector('[data-slot="te-channel-readiness"]')).toBeNull()
    }
  })

  it('alan arama: açılışta liste bir kez alınır, Türkçe katlanmış eşleşir, seçim hedefi verir; eşleşme yoksa söyler', async () => {
    const entries = [
      { key: 's:summary', kind: 'section', label: 'Mobil Kanalı Özeti', section: null, fold: 'mobil kanali ozeti', target: { sectionId: 'summary', selector: '#a' } },
      { key: 'f:total', kind: 'field', label: 'İşlem adedi', section: 'Mobil Kanalı Özeti', fold: 'islem adedi', target: { sectionId: 'summary', selector: '#b' } },
    ]
    const getEntries = vi.fn(() => entries)
    const onPick = vi.fn()
    render(<FieldSearch getEntries={getEntries} onPick={onPick} />)
    fireEvent.click(searchBtn())
    const input = await screen.findByRole('combobox', { name: 'Raporda bölüm, alan, görsel ya da konu ara' })
    expect(getEntries).toHaveBeenCalledTimes(1)
    expect(document.querySelector('[data-slot="te-field-search-hint"]')).not.toBeNull()
    fireEvent.change(input, { target: { value: 'İŞLEM' } })
    const opt = await waitFor(() => {
      const o = document.querySelector('[data-slot="te-field-search-option"][data-key="f:total"]')
      expect(o).not.toBeNull()
      return o
    })
    expect(opt).toHaveAttribute('data-kind', 'field')
    expect(getEntries).toHaveBeenCalledTimes(1)
    fireEvent.click(opt)
    expect(onPick).toHaveBeenCalledWith({ sectionId: 'summary', selector: '#b' }, 'field')
    fireEvent.click(searchBtn())
    const input2 = await screen.findByRole('combobox')
    fireEvent.change(input2, { target: { value: 'yokböyle' } })
    await waitFor(() => expect(document.querySelector('[data-slot="te-field-search-none"]')).not.toBeNull())
  })
})

describe('düzenleyici: doluluk, sıradaki boş alan, alan arama', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
    Object.defineProperty(document, 'visibilityState', { value: 'visible', configurable: true })
    window.history.replaceState({}, '', '/?tab=channelreports&te_view=report&te_ch=10&te_rep=100')
    te().overview.mockResolvedValue(overview())
    te().reports.mockImplementation(async (id) => ({ success: true, data: { channel: channel(Number(id), 'Mobil'), reports: [],
      default_period: { year: 2026, month: 9 } } }))
    te().report.mockResolvedValue(reportResponse())
  })

  it('doluluk çubuğu fikstürden hesaplanır (1 / 6) ve yazınca güncellenir', async () => {
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    // error-rate dolu; total-tx + sla-above boş; 3 görsel yuvası boş → 1 / 6
    expect(progress()).toHaveAttribute('data-state', 'partial')
    expect(progress()).toHaveTextContent('Doluluk: 1 / 6 dolu')
    expect(document.querySelector('[data-slot="te-progress-pct"]')).toHaveTextContent('%16')
    expect(nextBtn()).toHaveAttribute('data-count', '5')
    fireEvent.click(screen.getByRole('button', { name: SUMMARY }))
    fireEvent.change(screen.getByRole('textbox', { name: 'Toplam işlem adedi' }), { target: { value: '1200000' } })
    expect(progress()).toHaveTextContent('Doluluk: 2 / 6 dolu')
    expect(nextBtn()).toHaveAttribute('data-count', '4')
  })

  it('"Sıradaki boş alan": kapalı bölümü açıp ilk boş alana odaklanır; Alt+N sıradakine geçer; sonda başa döner', async () => {
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    expect(screen.getByRole('button', { name: SUMMARY })).toHaveAttribute('aria-expanded', 'false')
    fireEvent.click(nextBtn())
    await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('textbox', { name: 'Toplam işlem adedi' })))
    expect(screen.getByRole('button', { name: SUMMARY })).toHaveAttribute('aria-expanded', 'true')
    // Yazı alanındayken Alt+N yutulmaz (giriş alanı kendi işini yapar)
    fireEvent.keyDown(document.activeElement, { key: 'n', code: 'KeyN', altKey: true })
    expect(document.activeElement).toBe(screen.getByRole('textbox', { name: 'Toplam işlem adedi' }))
    // Odak yazı alanı dışındayken Alt+N sıradakine (SLA sorusu)
    act(() => { document.activeElement.blur() })
    fireEvent.keyDown(document.body, { key: 'n', code: 'KeyN', altKey: true })
    await waitFor(() => expect(document.activeElement?.closest('[data-field="values.sla-above"]')).not.toBeNull())
    // Üç görsel yuvasından sonra başa döner
    for (const slotId of ['monthly-tx', 'tech-errors', 'daily-errors']) {
      act(() => { document.activeElement.blur() })
      fireEvent.click(nextBtn())
      await waitFor(() => expect(document.activeElement?.closest(`[data-slot="te-image-slot"][data-slot-id="${slotId}"]`)).not.toBeNull())
    }
    act(() => { document.activeElement.blur() })
    fireEvent.click(nextBtn())
    await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('textbox', { name: 'Toplam işlem adedi' })))
  })

  it('boş alan yoksa söyler: her şey dolu ama alıcı bilinmiyor → "denetlenemedi", asla "hazır" değil', async () => {
    const IMAGES = ['monthly-tx', 'tech-errors', 'daily-errors'].map((s, i) => ({ id: i + 1, slot_id: s, file_name: `${s}.png`,
      content_type: 'image/png', size_bytes: 10, width: 10, height: 10 }))
    te().report.mockResolvedValue(reportResponse({ values: { fields: { 'error-rate': 0.42, 'total-tx': 1000000, 'sla-above': true }, issues: {}, texts: {} },
      images: IMAGES, team_email_set: undefined, team_email_count: undefined }))
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    expect(nextBtn()).toHaveAttribute('data-count', '0')
    expect(progress()).toHaveAttribute('data-state', 'full')
    fireEvent.click(nextBtn())
    expect(await screen.findByText(/Boş alan bulunamadı; ama bazı bilgiler okunamadığı için hazırlık tam denetlenemedi/)).toBeInTheDocument()
  })

  it('alan arama: alan adını yazıp seçince bölüm açılır ve alana odaklanılır; görsel yuvası ve bölüm de bulunur', async () => {
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    fireEvent.click(searchBtn())
    const input = await screen.findByRole('combobox', { name: 'Raporda bölüm, alan, görsel ya da konu ara' })
    fireEvent.change(input, { target: { value: 'islem adedi' } })
    const opt = await waitFor(() => {
      const o = document.querySelector('[data-slot="te-field-search-option"][data-kind="field"]')
      expect(o).not.toBeNull()
      return o
    })
    expect(opt).toHaveTextContent('Toplam işlem adedi')
    fireEvent.click(opt)
    await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('textbox', { name: 'Toplam işlem adedi' })))
    fireEvent.click(searchBtn())
    const input2 = await screen.findByRole('combobox')
    fireEvent.change(input2, { target: { value: 'günlük' } })
    await waitFor(() => expect(document.querySelector('[data-slot="te-field-search-option"][data-kind="slot"]')).not.toBeNull())
  })
})

/** Liste fikstürü: Mobil dolu raporlu, POS ve Web raporsuz, Kiosk pasif, Paylaşım yalnız paylaşımla, Salt yetkisiz. */
function listChannels() {
  return [
    channel(10, 'Mobil', { period_report: { id: 500, status: 'draft', readiness: { filled: 2, total: 3 } } }),
    channel(20, 'POS'),
    channel(30, 'Kiosk', { active: false }),
    channel(40, 'Web'),
    channel(50, 'Paylaşım', { shared_access: true }),
    channel(60, 'Salt', { can_edit: false }),
    channel(70, 'Eski', { period_report: { id: 501, status: 'draft' } }),
  ]
}

describe('kanal listesi: dönem doluluğu ve "tüm raporları aç"', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
    window.history.replaceState({}, '', '/?tab=channelreports')
    te().overview.mockResolvedValue(overview(listChannels()))
  })

  it('doluluk yalnız ölçüsü gelen raporda çizilir (raporsuz / eski sunucu satırında yok)', async () => {
    render(<TechErrorReportsPage />)
    await waitFor(() => expect(rowOf(10)).not.toBeNull())
    expect(meterOf(rowOf(10))).toHaveTextContent('Doluluk %66 · 2 / 3')
    expect(meterOf(rowOf(20))).toBeNull()
    expect(meterOf(rowOf(70))).toBeNull()
  })

  it('düğme açılabilir kanal sayısını söyler; önizleme açılacakları ve nedenleriyle atlananları listeler', async () => {
    render(<TechErrorReportsPage />)
    const open = await screen.findByRole('button', { name: 'Tüm Eylül 2026 raporlarını aç (2)' })
    expect(open).toHaveAttribute('data-count', '2')
    fireEvent.click(open)
    await waitFor(() => expect(dialog()).toHaveAttribute('data-phase', 'preview'))
    const create = [...document.querySelectorAll('[data-slot="te-bulkopen-create-item"]')].map((e) => e.getAttribute('data-channel'))
    expect(create).toEqual(['20', '40'])
    const counts = Object.fromEntries([...document.querySelectorAll('[data-slot="te-bulkopen-skip-count"]')]
      .map((e) => [e.getAttribute('data-reason'), e.textContent]))
    expect(counts).toEqual({
      inactive: 'Kanal pasif: 1', exists: 'Bu dönemin raporu zaten var: 2', shared: 'Yalnız paylaşımla erişiyorsunuz: 1',
      no_permission: 'Rapor açma yetkiniz yok: 1',
    })
    expect(document.querySelectorAll('[data-slot="te-bulkopen-skip-item"]')).toHaveLength(0)
    fireEvent.click(document.querySelector('[data-slot="te-bulkopen-skip-toggle"]'))
    await waitFor(() => expect(document.querySelectorAll('[data-slot="te-bulkopen-skip-item"]')).toHaveLength(5))
    expect(screen.getByRole('button', { name: '2 raporu aç' })).toBeEnabled()
    expect(te().createReport).not.toHaveBeenCalled()
  })

  it('çalıştırma: satır başına sonuç (açıldı / zaten vardı), özet, liste yenilenir; metin taşıma kapalıysa rapor okunmaz', async () => {
    te().createReport.mockImplementation(async (id) => (id === 20
      ? { success: true, data: { id: 700 } }
      : { success: false, code: 'REPORT_EXISTS', report_id: 701, error: 'Var' }))
    render(<TechErrorReportsPage />)
    fireEvent.click(await screen.findByRole('button', { name: 'Tüm Eylül 2026 raporlarını aç (2)' }))
    await waitFor(() => expect(dialog()).not.toBeNull())
    expect(te().overview).toHaveBeenCalledTimes(1)
    fireEvent.click(screen.getByRole('button', { name: '2 raporu aç' }))
    await waitFor(() => expect(dialog()).toHaveAttribute('data-phase', 'done'))
    expect(te().createReport).toHaveBeenCalledWith(20, 2026, 9)
    expect(te().createReport).toHaveBeenCalledWith(40, 2026, 9)
    expect(rowsInDialog().map((r) => [r.getAttribute('data-channel'), r.getAttribute('data-state')])).toEqual([['20', 'done'], ['40', 'exists']])
    const summary = document.querySelector('[data-slot="te-bulkopen-summary"]')
    expect(summary).toHaveTextContent('1 açıldı · 1 zaten vardı · 0 açılamadı · 0 bilinmiyor · 0 durduruldu.')
    expect(summary.closest('[data-slot="alert"]')).toHaveAttribute('data-tone', 'success')
    expect(te().report).not.toHaveBeenCalled()
    expect(te().saveReport).not.toHaveBeenCalled()
    await waitFor(() => expect(te().overview).toHaveBeenCalledTimes(2))
    fireEvent.click(document.querySelector('[data-slot="te-bulkopen-close"]'))
    await waitFor(() => expect(dialog()).toBeNull())
  })

  it('metin taşıma açık: yalnız bu çalışmada açılan rapora geçen ayın metinleri kaydedilir; sonuç satırda söylenir', async () => {
    const TPL = { v: 1, lang: 'tr', title: '{kanal}', sections: [
      { id: 'notes', kind: 'metrics', title: 'Notlar', fields: [{ id: 'note', label: 'Not', type: 'textarea' }, { id: 'cnt', label: 'Adet', type: 'number' }] },
      { id: 'trend-note', kind: 'text', title: 'Grafikler hakkında', text: 'Varsayılan metin' },
    ] }
    te().createReport.mockImplementation(async (id) => (id === 20 ? { success: true, data: { id: 700 } }
      : { success: false, code: 'REPORT_EXISTS', report_id: 701 }))
    te().report.mockImplementation(async (id) => {
      if (id === 700) {
        return { success: true, data: { report: { id: 700, year: 2026, month: 9, version: 1 }, channel: channel(20, 'POS'), template: TPL,
          values: { fields: {}, issues: {}, texts: {} }, previous: { id: 90, year: 2026, month: 8, fields: {} }, neighbors: { prev: { id: 90 } } } }
      }
      if (id === 90) {
        return { success: true, data: { report: { id: 90, year: 2026, month: 8, version: 5 }, channel: channel(20, 'POS'), template: TPL,
          values: { fields: { note: 'Geçen ayın notu', cnt: 12 }, issues: {}, texts: { 'trend-note': 'Geçen ayın özel metni' } } } }
      }
      return { success: false, status: 404, code: 'NOT_FOUND', error: 'Yok' }
    })
    te().saveReport.mockResolvedValue({ success: true, data: { report: { id: 700, version: 2 } } })
    render(<TechErrorReportsPage />)
    fireEvent.click(await screen.findByRole('button', { name: 'Tüm Eylül 2026 raporlarını aç (2)' }))
    await waitFor(() => expect(dialog()).not.toBeNull())
    fireEvent.click(screen.getByRole('checkbox', { name: 'Geçen ayın metinlerini de taşı' }))
    fireEvent.click(screen.getByRole('button', { name: '2 raporu aç' }))
    await waitFor(() => expect(dialog()).toHaveAttribute('data-phase', 'done'))
    expect(te().saveReport).toHaveBeenCalledTimes(1)
    const [rid, values, version] = te().saveReport.mock.calls[0]
    expect(rid).toBe(700)
    expect(version).toBe(1)
    expect(values.fields.note).toBe('Geçen ayın notu')
    expect(values.fields.cnt).toBeUndefined()
    expect(values.texts['trend-note']).toBe('Geçen ayın özel metni')
    // Zaten var olan rapora (701) dokunulmaz
    expect(te().report.mock.calls.map((c) => c[0])).not.toContain(701)
    const pos = rowsInDialog().find((r) => r.getAttribute('data-channel') === '20')
    expect(pos).toHaveAttribute('data-carry', 'ok')
    expect(within(pos).getByText('2 metin taşındı (Ağustos 2026 raporundan)')).toBeInTheDocument()
    expect(document.querySelector('[data-slot="te-bulkopen-summary"]')).toHaveTextContent('Metin taşınan: 1, sorunlu: 0.')
  })

  it('sonuç bilinmeyen istek (ağ kopması / 504) "bilinmiyor" sayılır, uyarı tonunda özet; 403 "yetki yok"', async () => {
    const netErr = Object.assign(new Error('Sunucuya ulaşılamadı'), {})
    Object.defineProperty(netErr, 'errorInfo', { value: { status: 0, code: 'NETWORK_ERROR' }, enumerable: false })
    te().createReport.mockImplementation(async (id) => {
      if (id === 20) throw netErr
      return { success: false, status: 403, code: 'FORBIDDEN', error: 'Bu kanal için yetkiniz yok.' }
    })
    render(<TechErrorReportsPage />)
    fireEvent.click(await screen.findByRole('button', { name: 'Tüm Eylül 2026 raporlarını aç (2)' }))
    await waitFor(() => expect(dialog()).not.toBeNull())
    fireEvent.click(screen.getByRole('button', { name: '2 raporu aç' }))
    await waitFor(() => expect(dialog()).toHaveAttribute('data-phase', 'done'))
    expect(rowsInDialog().map((r) => r.getAttribute('data-state'))).toEqual(['unknown', 'denied'])
    expect(rowsInDialog()[1]).toHaveTextContent('Yetki yok — açılamadı Bu kanal için yetkiniz yok.')
    expect(document.querySelector('[data-slot="te-bulkopen-summary"]').closest('[data-slot="alert"]')).toHaveAttribute('data-tone', 'warning')
  })

  it('"Durdur": süren istek biter, kalanlar açılmaz (durduruldu); özet nötr — yeşil değil', async () => {
    const many = [channel(20, 'POS'), channel(21, 'ATM'), channel(22, 'Çağrı Merkezi'), channel(23, 'Web')]
    te().overview.mockResolvedValue(overview(many))
    const gates = []
    te().createReport.mockImplementation(() => new Promise((resolve) => gates.push(() => resolve({ success: true, data: { id: 800 + gates.length } }))))
    render(<TechErrorReportsPage />)
    fireEvent.click(await screen.findByRole('button', { name: 'Tüm Eylül 2026 raporlarını aç (4)' }))
    await waitFor(() => expect(dialog()).not.toBeNull())
    fireEvent.click(screen.getByRole('button', { name: '4 raporu aç' }))
    await waitFor(() => expect(gates).toHaveLength(2))
    fireEvent.click(screen.getByRole('button', { name: 'Durdur' }))
    expect(screen.getByRole('button', { name: 'Durduruluyor…' })).toBeDisabled()
    await act(async () => { gates.forEach((g) => g()) })
    await waitFor(() => expect(dialog()).toHaveAttribute('data-phase', 'done'))
    expect(te().createReport).toHaveBeenCalledTimes(2)
    expect(rowsInDialog().map((r) => r.getAttribute('data-state'))).toEqual(['done', 'done', 'stopped', 'stopped'])
    expect(document.querySelector('[data-slot="te-bulkopen-summary"]').closest('[data-slot="alert"]')).toHaveAttribute('data-tone', 'info')
  })

  it('çalışırken kapatmak sorar: "Devam et" pencereyi açık bırakır; "Durdur ve kapat" kalanları atlar ve listeyi yeniler', async () => {
    const many = [channel(20, 'POS'), channel(21, 'ATM'), channel(22, 'Çağrı Merkezi')]
    te().overview.mockResolvedValue(overview(many))
    const gates = []
    te().createReport.mockImplementation(() => new Promise((resolve) => gates.push(() => resolve({ success: true, data: { id: 900 } }))))
    render(<TechErrorReportsPage />)
    fireEvent.click(await screen.findByRole('button', { name: 'Tüm Eylül 2026 raporlarını aç (3)' }))
    await waitFor(() => expect(dialog()).not.toBeNull())
    fireEvent.click(screen.getByRole('button', { name: '3 raporu aç' }))
    await waitFor(() => expect(gates).toHaveLength(2))
    fireEvent.keyDown(document.activeElement || document.body, { key: 'Escape' })
    const keep = await screen.findByRole('button', { name: 'Devam et' })
    fireEvent.click(keep)
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Devam et' })).toBeNull())
    expect(dialog()).toHaveAttribute('data-phase', 'running')
    fireEvent.keyDown(document.activeElement || document.body, { key: 'Escape' })
    fireEvent.click(await screen.findByRole('button', { name: 'Durdur ve kapat' }))
    await waitFor(() => expect(dialog()).toBeNull())
    const before = te().overview.mock.calls.length
    await act(async () => { gates.forEach((g) => g()) })
    // Süren iki istek bitti; üçüncü kanal hiç denenmedi; liste yenilendi
    expect(te().createReport).toHaveBeenCalledTimes(2)
    await waitFor(() => expect(te().overview.mock.calls.length).toBe(before + 1))
  })

  it('açılacak kanal yoksa düğme hiç gösterilmez', async () => {
    te().overview.mockResolvedValue(overview([channel(10, 'Mobil', { period_report: { id: 1, status: 'draft' } }), channel(30, 'Kiosk', { active: false })]))
    render(<TechErrorReportsPage />)
    await waitFor(() => expect(rowOf(10)).not.toBeNull())
    expect(document.querySelector('[data-slot="te-bulkopen-open"]')).toBeNull()
  })
})
