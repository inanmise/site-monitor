import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { TEMPLATE, channel, overview, reportResponse, openAllSections as openAll } from './helpers/techErrorFixtures.js'

// Karşılaştırma ve gözden geçirme (B, 2026-12-25): "Geçen ay | Bu ay" paneli, alan başına "son değiştiren", PO bölüm
// notları + "Değişiklik iste" ve geniş ekranda canlı önizleme bölmesi.
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    techErrors: {
      overview: vi.fn(), template: vi.fn(), reports: vi.fn(), report: vi.fn(), saveReport: vi.fn(),
      fieldAuthors: vi.fn(), reviewNotes: vi.fn(), addReviewNote: vi.fn(), deleteReviewNote: vi.fn(),
      resolveReviewNote: vi.fn(), requestChanges: vi.fn(),
      imageUrl: (id) => `/api/tech-error-reports/images/${id}`,
    },
  }),
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import TechErrorReportsPage from '../components/techerror/TechErrorReportsPage.jsx'
import CompareButton from '../components/techerror/compare/CompareButton.jsx'
import CompareSheet from '../components/techerror/compare/CompareSheet.jsx'
import FieldAuthorLine from '../components/techerror/review/FieldAuthorLine.jsx'
import { ReportReviewProvider, ReportReviewTools } from '../components/techerror/review/ReportReview.jsx'
import { FieldAuthorsContext } from '../components/techerror/review/reviewContext.js'
import PreviewLayout from '../components/techerror/preview/PreviewLayout.jsx'
import { PREVIEW_STORAGE_KEY } from '../components/techerror/preview/previewModel.js'

const te = () => api.techErrors
const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const slots = (name, root = document) => [...root.querySelectorAll(`[data-slot="${name}"]`)]

const RECENT = new Date(Date.now() - 2 * 3600 * 1000).toISOString()

function listing(extra = {}) {
  return {
    notes: [], open_count: 0, open_sections: 0, draft_count: 0, capped: false, is_approver: false,
    can_add: false, can_request_changes: false, can_resolve: false, max_note: 1000, max_drafts: 50, ...extra,
  }
}

const OPEN_NOTE = {
  id: 7, section_id: 'summary', field_id: 'error-rate', note: 'Oranı geçen ayın kaynağıyla karşılaştırın.',
  author_name: 'Mehmet Kaya (Bireysel Kanallar / Ürün Sahibi)', created_at: '2026-12-24T08:00:00Z',
  submitted_at: '2026-12-24T09:00:00Z', resolved_at: null, resolved_by_name: null, draft: false, own: false,
}
const DRAFT_NOTE = {
  id: 8, section_id: 'trend-note', field_id: null, note: 'Grafik açıklamasını güncelleyin.', author_name: 'Mehmet Kaya',
  created_at: '2026-12-24T08:30:00Z', submitted_at: null, resolved_at: null, resolved_by_name: null, draft: true, own: true,
}

beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr'); openAll() } catch { /* yok */ }
  window.history.replaceState({}, '', '/?tab=channelreports&te_view=report&te_ch=10&te_rep=100')
  te().overview.mockResolvedValue(overview([channel(10, 'Mobil')]))
  te().reports.mockResolvedValue({ success: true, data: { channel: channel(10, 'Mobil'), reports: [], default_period: { year: 2026, month: 9 } } })
  te().report.mockResolvedValue(reportResponse())
  te().fieldAuthors.mockResolvedValue({ success: true, data: { keys: {}, capped: false, recorded_since: null } })
  te().reviewNotes.mockResolvedValue({ success: true, data: listing() })
})

afterEach(() => {
  vi.restoreAllMocks()
  delete HTMLElement.prototype.clientWidth
})

/** Yalnız verilen data-slot'lu kapların genişliği ölçülür (useElementWidth clientWidth okur); öteki her şey 0. */
function stubWidths(map) {
  Object.defineProperty(HTMLElement.prototype, 'clientWidth', {
    configurable: true,
    get() { return map[this.getAttribute?.('data-slot')] ?? 0 },
  })
}

async function openEditor() {
  render(<TechErrorReportsPage />)
  await waitFor(() => expect(te().report).toHaveBeenCalled())
  await waitFor(() => expect(slot('te-compare-open')).not.toBeNull())
}

describe('geçen ay | bu ay (B)', () => {
  it('panel: gösterge alanları yan yana, fark ve ton; boş taraf "—", ton yalnız yönü olan alanda', async () => {
    await openEditor()
    fireEvent.click(slot('te-compare-open'))
    const sheet = await waitFor(() => { const s = slot('te-compare'); expect(s).not.toBeNull(); return s })
    const body = slot('te-compare-body', sheet)
    expect(body).toHaveAttribute('data-layout', 'table')
    const group = slot('te-compare-group', sheet)
    expect(group).toHaveAttribute('data-section', 'summary')
    const rows = slots('te-compare-row', sheet)
    expect(rows.map((r) => r.getAttribute('data-field'))).toEqual(['error-rate', 'total-tx', 'sla-above'])
    const rate = rows[0]
    expect(rate).toHaveAttribute('data-tone', 'better')
    expect(slot('te-compare-prev', rate)).toHaveTextContent('%0,5')
    expect(slot('te-compare-cur', rate)).toHaveTextContent('%0,42')
    expect(slot('te-compare-diff', rate)).toHaveTextContent('iyileşme')
    const tx = rows[1]
    expect(slot('te-compare-cur', tx)).toHaveTextContent('—')
    expect(tx).toHaveAttribute('data-tone', 'neutral')
    expect(slot('te-compare-diff', tx)).toHaveTextContent('—')
    expect(slot('te-compare-summary', sheet)).toHaveTextContent('3 alan')
    // Geçen ayda olmayan alan sayılır (evet/hayır boş)
    expect(slot('te-compare-missing', sheet)).toHaveTextContent('1 alanın geçen ay değeri yok')
  })

  it('kaydedilmemiş taslak değeri karşılaştırmaya girer (açılış anındaki taslak)', async () => {
    await openEditor()
    const input = screen.getByLabelText('Toplam işlem adedi', { exact: true })
    fireEvent.change(input, { target: { value: '1100000' } })
    fireEvent.blur(input)
    fireEvent.click(slot('te-compare-open'))
    const sheet = await waitFor(() => { const s = slot('te-compare'); expect(s).not.toBeNull(); return s })
    const tx = slots('te-compare-row', sheet).find((r) => r.getAttribute('data-field') === 'total-tx')
    expect(slot('te-compare-cur', tx)).toHaveTextContent('1.100.000')
    expect(slot('te-compare-diff', tx)).toHaveTextContent('+100.000')
    // Adette yön tanımlı değil → nötr (yeşil yok)
    expect(tx).toHaveAttribute('data-tone', 'neutral')
  })

  it('geçen ayın raporu yoksa açık boş durum; alan hiç gelmediyse "bilinmiyor" (hiçbir zaman 0)', async () => {
    te().report.mockResolvedValue(reportResponse({ previous: null }))
    await openEditor()
    fireEvent.click(slot('te-compare-open'))
    const empty = await waitFor(() => { const e = slot('te-compare-empty'); expect(e).not.toBeNull(); return e })
    expect(empty).toHaveTextContent('geçen aya ait raporu yok')
    expect(slots('te-compare-row')).toHaveLength(0)
  })

  it('sunucu "previous" alanını göndermezse bilinmiyor durumu', () => {
    const data = reportResponse().data
    delete data.previous
    render(<CompareSheet open onClose={() => {}} template={TEMPLATE} data={data} values={data.values} resolve={(x) => x} uiLang="tr" />)
    expect(slot('te-compare-unknown')).not.toBeNull()
    expect(slot('te-compare-empty')).toBeNull()
  })

  it('dar kapta kart düzeni', () => {
    stubWidths({ 'te-compare-body': 400 })
    const data = reportResponse().data
    render(<CompareSheet open onClose={() => {}} template={TEMPLATE} data={data} values={data.values} resolve={(x) => x} uiLang="tr" />)
    expect(slot('te-compare-body')).toHaveAttribute('data-layout', 'cards')
    expect(slots('te-compare-row')).toHaveLength(3)
    expect(document.querySelector('table')).toBeNull()
  })

  it('karşılaştırılacak alanı olmayan şablonda düğme çizilmez', () => {
    const tpl = { v: 1, lang: 'tr', title: 'x', sections: [{ id: 'n', kind: 'text', title: 'Not', text: 'a' }] }
    render(<CompareButton template={tpl} data={reportResponse().data} getValues={() => ({})} resolve={(x) => x} uiLang="tr" />)
    expect(slot('te-compare-open')).toBeNull()
  })
})

describe('son değiştiren (B)', () => {
  it('gösterge alanı ve metin bölümü altında son yazan; sistem yazarı "SiteMonitor"', async () => {
    te().fieldAuthors.mockResolvedValue({ success: true, data: {
      keys: {
        'f:error-rate': { by_name: 'Ayşe Yılmaz (Dijital Kanallar / Uzman)', at: RECENT, system: false },
        'x:trend-note': { by_name: null, at: RECENT, system: true },
        'f:unknown-field': { by_name: 'X', at: RECENT, system: false },
      },
      capped: false, recorded_since: '2026-10-01T00:00:00Z',
    } })
    await openEditor()
    const line = await waitFor(() => {
      const l = document.querySelector('[data-slot="te-field-author"][data-key="f:error-rate"]')
      expect(l).not.toBeNull()
      return l
    })
    expect(line).toHaveTextContent('Son değişiklik: Ayşe Yılmaz (Dijital Kanallar / Uzman)')
    expect(line).toHaveTextContent('sa önce')
    const sys = document.querySelector('[data-slot="te-field-author"][data-key="x:trend-note"]')
    expect(sys).toHaveAttribute('data-system', 'true')
    expect(sys).toHaveTextContent('Son değişiklik: SiteMonitor')
    // Yazarı bilinmeyen alanda satır yok
    expect(document.querySelector('[data-slot="te-field-author"][data-key="f:total-tx"]')).toBeNull()
    expect(te().fieldAuthors).toHaveBeenCalledWith('100', expect.objectContaining({ signal: expect.anything() }))
  })

  it('eski sunucu (404): hiçbir satır çizilmez, hata gösterilmez', async () => {
    te().fieldAuthors.mockResolvedValue({ success: false, status: 404, code: 'NOT_FOUND', error: 'yok' })
    await openEditor()
    await waitFor(() => expect(te().fieldAuthors).toHaveBeenCalled())
    expect(slots('te-field-author')).toHaveLength(0)
  })

  it('bağlam yoksa ya da zaman okunamazsa yaprak hiçbir şey çizmez', () => {
    const { container, rerender } = render(<FieldAuthorLine k="f:a" />)
    expect(container.querySelector('[data-slot="te-field-author"]')).toBeNull()
    rerender(
      <FieldAuthorsContext.Provider value={{ keys: { 'f:a': { by_name: 'A', at: 'çöp', system: false } }, uiLang: 'tr' }}>
        <FieldAuthorLine k="f:a" />
      </FieldAuthorsContext.Provider>,
    )
    expect(container.querySelector('[data-slot="te-field-author"]')).toBeNull()
  })
})

describe('PO bölüm notları ve "değişiklik iste" (B)', () => {
  it('takım: açık not özet bandında ve bölümün başında; "Çözüldü olarak işaretle" notu kapatır', async () => {
    te().reviewNotes.mockResolvedValue({ success: true, data: listing({ notes: [OPEN_NOTE], open_count: 1, open_sections: 1, can_resolve: true }) })
    te().resolveReviewNote.mockResolvedValue({ success: true, data: listing({
      notes: [{ ...OPEN_NOTE, resolved_at: '2026-12-25T08:00:00Z', resolved_by_name: 'Ayşe Yılmaz' }], can_resolve: true, changed: true,
    }) })
    await openEditor()
    const summary = await waitFor(() => { const s = slot('te-review-summary'); expect(s).not.toBeNull(); return s })
    expect(summary).toHaveAttribute('data-count', '1')
    expect(summary).toHaveTextContent('PO bir bölümde değişiklik istedi')
    expect(slot('te-review-jump', summary)).toHaveTextContent('(1 not)')
    // PO araç çubuğu yok (onaylayıcı değil)
    expect(slot('te-review-toolbar')).toBeNull()
    const sectionSlot = document.querySelector('[data-slot="te-section-review"][data-section="summary"]')
    const note = slot('te-review-note', sectionSlot)
    expect(note).toHaveTextContent('Mehmet Kaya (Bireysel Kanallar / Ürün Sahibi)')
    expect(slot('te-review-note-field', note)).toHaveTextContent('Alan: Teknik hata oranı')
    expect(slot('te-review-note-text', note)).toHaveTextContent('Oranı geçen ayın kaynağıyla karşılaştırın.')
    expect(slot('te-review-delete', note)).toBeNull()
    fireEvent.click(slot('te-review-resolve', note))
    await waitFor(() => expect(te().resolveReviewNote).toHaveBeenCalledWith('100', 7))
    await waitFor(() => expect(slot('te-review-note')).toBeNull())
    expect(slot('te-review-summary')).toBeNull()
    expect(await screen.findByText('Not çözüldü olarak işaretlendi.')).toBeInTheDocument()
  })

  it('kapalı bölümün başlığında not rozeti', async () => {
    localStorage.removeItem('sm.te.open.r.100')
    te().reviewNotes.mockResolvedValue({ success: true, data: listing({ notes: [OPEN_NOTE], can_resolve: true }) })
    await openEditor()
    const badge = await waitFor(() => { const b = slot('te-section-review-badge'); expect(b).not.toBeNull(); return b })
    expect(badge).toHaveAttribute('data-count', '1')
    expect(badge).toHaveTextContent('1 not')
  })

  it('PO: taslak not bölümde, araç çubuğu sayar; taslak silinir', async () => {
    te().reviewNotes.mockResolvedValue({ success: true, data: listing({
      notes: [DRAFT_NOTE], draft_count: 1, is_approver: true, can_add: true, can_request_changes: true,
    }) })
    te().deleteReviewNote.mockResolvedValue({ success: true, data: listing({ notes: [], is_approver: true, can_add: true, can_request_changes: true }) })
    await openEditor()
    const bar = await waitFor(() => { const b = slot('te-review-toolbar'); expect(b).not.toBeNull(); return b })
    expect(slot('te-review-draft-count', bar)).toHaveTextContent('1 taslak not henüz gönderilmedi.')
    expect(slot('te-review-request', bar)).toHaveTextContent('Değişiklik iste (1 not)')
    // Taslak bandı yok (gönderilmiş not yok); taslak kendi bölümünde rozetle
    expect(slot('te-review-summary')).toBeNull()
    const sectionSlot = document.querySelector('[data-slot="te-section-review"][data-section="trend-note"]')
    const note = slot('te-review-note', sectionSlot)
    expect(slot('te-review-draft-badge', note)).toHaveTextContent('Taslak')
    expect(slot('te-review-resolve', note)).toBeNull()
    // Her şablon bölümünde "Bu bölüme not ekle"
    expect(document.querySelector('[data-slot="te-section-review"][data-section="charts"] [data-slot="te-review-add-section"]')).not.toBeNull()
    fireEvent.click(slot('te-review-delete', note))
    await waitFor(() => expect(te().deleteReviewNote).toHaveBeenCalledWith('100', 8))
    await waitFor(() => expect(slot('te-review-note')).toBeNull())
    expect(slot('te-review-draft-count')).toBeNull()
  })

  it('PO: not ekleme penceresi — boş not alanın altında hata; alan seçilerek eklenir', async () => {
    te().reviewNotes.mockResolvedValue({ success: true, data: listing({ is_approver: true, can_add: true, can_request_changes: true }) })
    te().addReviewNote.mockResolvedValue({ success: true, data: listing({
      notes: [{ ...DRAFT_NOTE, id: 9, section_id: 'summary', field_id: 'total-tx', note: 'Adet eksik.' }],
      draft_count: 1, is_approver: true, can_add: true, can_request_changes: true,
    }) })
    await openEditor()
    const add = await waitFor(() => { const b = slot('te-review-add'); expect(b).not.toBeNull(); return b })
    fireEvent.click(add)
    const dlg = await waitFor(() => { const d = slot('te-review-add-dialog'); expect(d).not.toBeNull(); return d })
    expect(slot('te-review-section-select', dlg)).toHaveValue('summary')
    fireEvent.click(slot('te-review-add-confirm', dlg))
    expect(await within(dlg).findByText(/Not metnini yazın/)).toBeInTheDocument()
    expect(te().addReviewNote).not.toHaveBeenCalled()
    fireEvent.change(slot('te-review-field-select', dlg), { target: { value: 'total-tx' } })
    fireEvent.change(slot('te-review-note-input', dlg), { target: { value: '  Adet eksik.  ' } })
    fireEvent.click(slot('te-review-add-confirm', dlg))
    await waitFor(() => expect(te().addReviewNote).toHaveBeenCalledWith('100', { section_id: 'summary', field_id: 'total-tx', note: 'Adet eksik.' }))
    await waitFor(() => expect(slot('te-review-add-dialog')).toBeNull())
    const sectionSlot = document.querySelector('[data-slot="te-section-review"][data-section="summary"]')
    expect(slot('te-review-note', sectionSlot)).toHaveTextContent('Adet eksik.')
  })

  it('PO: "Değişiklik iste" taslakları gönderir; rapor yeniden okunur', async () => {
    te().reviewNotes.mockResolvedValue({ success: true, data: listing({
      notes: [DRAFT_NOTE], draft_count: 1, is_approver: true, can_add: true, can_request_changes: true,
    }) })
    te().requestChanges.mockResolvedValue({ success: true, data: {
      state: 'rejected', review_notes: 1, approval: { state: 'rejected' },
      review: listing({ notes: [{ ...DRAFT_NOTE, draft: false, submitted_at: '2026-12-25T09:00:00Z' }], is_approver: true }),
    } })
    await openEditor()
    const req = await waitFor(() => { const b = slot('te-review-request'); expect(b).not.toBeNull(); return b })
    const reportCalls = te().report.mock.calls.length
    fireEvent.click(req)
    const dlg = await waitFor(() => { const d = slot('te-review-request-dialog'); expect(d).not.toBeNull(); return d })
    expect(slot('te-review-request-drafts', dlg)).toHaveTextContent('1 taslak not gönderilecek')
    expect(slot('te-review-request-drafts', dlg)).toHaveTextContent('Grafikler hakkında')
    fireEvent.click(slot('te-review-request-confirm', dlg))
    await waitFor(() => expect(te().requestChanges).toHaveBeenCalledWith('100', { note: null }))
    expect(await screen.findByText('Değişiklik istendi; rapor notlarla birlikte takıma geri gönderildi.')).toBeInTheDocument()
    await waitFor(() => expect(te().report.mock.calls.length).toBeGreaterThan(reportCalls))
    // Gönderilmiş not artık özet bandında (PO da görür)
    await waitFor(() => expect(slot('te-review-summary')).not.toBeNull())
  })

  it('PO: taslak yokken açıklama zorunlu; sunucunun alan hatası alanın altında', async () => {
    te().reviewNotes.mockResolvedValue({ success: true, data: listing({ is_approver: true, can_add: true, can_request_changes: true }) })
    te().requestChanges.mockResolvedValue({ success: false, status: 400, code: 'VALIDATION_FAILED', field: 'note', error: 'Not çok uzun (sunucu).' })
    await openEditor()
    fireEvent.click(await waitFor(() => { const b = slot('te-review-request'); expect(b).not.toBeNull(); return b }))
    const dlg = await waitFor(() => { const d = slot('te-review-request-dialog'); expect(d).not.toBeNull(); return d })
    expect(slot('te-review-request-nodrafts', dlg)).not.toBeNull()
    fireEvent.click(slot('te-review-request-confirm', dlg))
    expect(await within(dlg).findByText(/kısa bir açıklama yazmanız gerekir/)).toBeInTheDocument()
    expect(te().requestChanges).not.toHaveBeenCalled()
    fireEvent.change(slot('te-review-request-note', dlg), { target: { value: 'Genel olarak gözden geçirin.' } })
    fireEvent.click(slot('te-review-request-confirm', dlg))
    await waitFor(() => expect(te().requestChanges).toHaveBeenCalledWith('100', { note: 'Genel olarak gözden geçirin.' }))
    expect(await within(dlg).findByText('Not çok uzun (sunucu).')).toBeInTheDocument()
    expect(slot('te-review-request-dialog')).not.toBeNull()
  })

  it('notlar okunamazsa band + yeniden dene; eski sunucu (404) hiçbir şey çizmez', async () => {
    te().reviewNotes.mockResolvedValueOnce({ success: false, status: 500, error: 'boom' })
    te().reviewNotes.mockResolvedValue({ success: true, data: listing({ notes: [OPEN_NOTE] }) })
    await openEditor()
    const failed = await waitFor(() => { const f = slot('te-review-failed'); expect(f).not.toBeNull(); return f })
    expect(failed).toHaveTextContent('PO değişiklik notları okunamadı')
    fireEvent.click(slot('te-review-retry', failed))
    await waitFor(() => expect(slot('te-review-summary')).not.toBeNull())
    expect(slot('te-review-failed')).toBeNull()
  })

  it('eski sunucu (404): araç ve not çizilmez', async () => {
    te().reviewNotes.mockResolvedValue({ success: false, status: 404, code: 'NOT_FOUND', error: 'yok' })
    await openEditor()
    await waitFor(() => expect(te().reviewNotes).toHaveBeenCalled())
    expect(slot('te-review-tools')).toBeNull()
    expect(slots('te-review-note')).toHaveLength(0)
    expect(slots('te-review-add-section')).toHaveLength(0)
  })
})

describe('PO notları — erişim yok (403), inceleme 2026-12-25', () => {
  const provider = (props) => (
    <ReportReviewProvider reportId="100" version={1} template={TEMPLATE} resolve={(x) => x} uiLang="tr" {...props}>
      <ReportReviewTools />
    </ReportReviewProvider>
  )

  it('403: eski sunucu gibi susmaz, "yetkiniz yok" notu; onay süreci değişince yeniden okunur', async () => {
    te().reviewNotes.mockResolvedValueOnce({ success: false, status: 403, code: 'FORBIDDEN', error: 'yok' })
    te().reviewNotes.mockResolvedValue({ success: true, data: listing({ notes: [OPEN_NOTE] }) })
    const { rerender } = render(provider({ approval: { state: 'none' } }))
    const note = await waitFor(() => { const n = slot('te-review-forbidden'); expect(n).not.toBeNull(); return n })
    expect(note).toHaveTextContent('PO değişiklik notlarını görme yetkiniz yok')
    expect(slot('te-review-failed')).toBeNull()
    const calls = te().reviewNotes.mock.calls.length
    rerender(provider({ approval: { state: 'pending', requested_at: '2026-12-25T08:00:00Z', rev: 3 } }))
    await waitFor(() => expect(te().reviewNotes.mock.calls.length).toBeGreaterThan(calls))
    await waitFor(() => expect(slot('te-review-summary')).not.toBeNull())
    expect(slot('te-review-forbidden')).toBeNull()
  })

  it('403: "son değiştiren" okuması kapanmaz, kayıttan sonra yeniden denenir', async () => {
    te().fieldAuthors.mockResolvedValue({ success: false, status: 403, code: 'FORBIDDEN', error: 'yok' })
    const { rerender } = render(provider({}))
    await waitFor(() => expect(te().fieldAuthors).toHaveBeenCalled())
    const calls = te().fieldAuthors.mock.calls.length
    rerender(provider({ version: 2 }))
    await waitFor(() => expect(te().fieldAuthors.mock.calls.length).toBeGreaterThan(calls), { timeout: 4000 })
  })

  it('eski sunucu (404) "son değiştiren" okumasını kapatır: kayıttan sonra yeniden sorulmaz', async () => {
    te().fieldAuthors.mockResolvedValue({ success: false, status: 404, code: 'NOT_FOUND', error: 'yok' })
    const { rerender } = render(provider({}))
    await waitFor(() => expect(te().fieldAuthors).toHaveBeenCalled())
    const calls = te().fieldAuthors.mock.calls.length
    rerender(provider({ version: 2 }))
    await new Promise((r) => setTimeout(r, 1800))
    expect(te().fieldAuthors.mock.calls.length).toBe(calls)
  })
})

describe('canlı önizleme (B)', () => {
  const values = { fields: { 'error-rate': 0.42, 'total-tx': 1250000 }, issues: {}, texts: {} }

  it('dar kapta anahtar yok, bölme yok; çocuklar her durumda çizilir', () => {
    render(<PreviewLayout values={values} template={TEMPLATE} previous={null} images={[]} channelName="Mobil" year={2026} month={9}
      resolve={(x) => x}><p>bölümler</p></PreviewLayout>)
    expect(slot('te-preview-layout')).toHaveAttribute('data-preview', 'off')
    expect(slot('te-preview-bar')).toBeNull()
    expect(slot('te-preview-pane')).toBeNull()
    expect(screen.getByText('bölümler')).toBeInTheDocument()
  })

  it('geniş kapta anahtar; açınca yaklaşık önizleme bölmesi ve tercih hatırlanır', async () => {
    stubWidths({ 'te-preview-layout': 1600 })
    render(<PreviewLayout values={values} template={TEMPLATE} previous={null} images={[]} channelName="Mobil" year={2026} month={9}
      resolve={(x) => x} title="Mobil Kanalı Teknik Hata Mesajları - Eylül 2026"><p>bölümler</p></PreviewLayout>)
    const toggle = await waitFor(() => { const s = slot('te-preview-toggle'); expect(s).not.toBeNull(); return s })
    expect(slot('te-preview-pane')).toBeNull()
    fireEvent.click(toggle)
    expect(localStorage.getItem(PREVIEW_STORAGE_KEY)).toBe('1')
    expect(slot('te-preview-layout')).toHaveAttribute('data-preview', 'on')
    const pane = slot('te-preview-pane')
    const live = await waitFor(() => { const l = slot('te-live', pane); expect(l).not.toBeNull(); return l })
    expect(slot('te-live-approx', live)).toHaveTextContent('Yaklaşık')
    expect(slot('te-live-title', live)).toHaveTextContent('Mobil Kanalı Teknik Hata Mesajları - Eylül 2026')
    await waitFor(() => expect(document.querySelector('[data-slot="te-live-row"][data-field="total-tx"]')).toHaveTextContent('1.250.000'))
    // Yeniden açılışta tercih okunur; kapatınca silinir
    fireEvent.click(slot('te-preview-toggle'))
    expect(localStorage.getItem(PREVIEW_STORAGE_KEY)).toBeNull()
    expect(slot('te-preview-pane')).toBeNull()
    expect(screen.getByText('bölümler')).toBeInTheDocument()
  })

  it('düzenleyicide genişlik ölçülemiyorsa (jsdom) anahtar görünmez', async () => {
    await openEditor()
    expect(slot('te-preview-layout')).not.toBeNull()
    expect(slot('te-preview-toggle')).toBeNull()
  })
})
