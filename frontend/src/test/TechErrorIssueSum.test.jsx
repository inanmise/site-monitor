import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { channel, overview, reportResponse, templateResponse, TEMPLATE, openAllSections } from './helpers/techErrorFixtures.js'

// Anomali konularından toplam (2026-12-25, kullanıcı isteği: "anormal artış gösteren hatalardaki kesinti kaynaklı konuların
// teknik hata adetleri toplanıp Kesinti kaynaklı teknik hata adedine otomatik yazılsın"). Kesinti kaynaklı konu yoksa alan
// elle girilir; adedi girilmemiş kesinti kaynaklı konu varsa değer boş kalır ve not konuyu adıyla anar.
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    techErrors: {
      overview: vi.fn(), template: vi.fn(), saveTemplate: vi.fn(), reports: vi.fn(), report: vi.fn(), saveReport: vi.fn(),
      imageUrl: (id) => `/api/tech-error-reports/images/${id}`,
    },
  }),
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import TechErrorReportsPage from '../components/techerror/TechErrorReportsPage.jsx'

const te = () => api.techErrors
const TITLE = 'Mobil Kanalı Teknik Hata Mesajları - Eylül 2026'
const SUM_LABEL = 'Kesinti kaynaklı teknik hata adedi'

const ISSUES = {
  id: 'issues', kind: 'issues', title: 'Anormal Artış Gösteren Hatalar', item_title: '{konu}: Hata Artışı',
  description_label: 'Ne oldu?', customers_label: 'Etkilenen müşteri sayısı', errors_label: 'Bu konudan kaynaklı teknik hata adedi',
  ask_outage: true, outage_label: 'Kesinti kaynaklı mı?', outage_id_label: 'Kesinti ID', ratio_of: 'error-count',
}
const TPL = {
  ...TEMPLATE,
  sections: [
    { id: 'summary', kind: 'metrics', title: 'Veriler', fields: [
      { id: 'total-tx', label: 'Toplam işlem adedi', type: 'number' },
      { id: 'error-count', label: 'Ay içindeki teknik hata adedi', type: 'number' },
      { id: 'had-outage', label: 'Dönemde kesinti oldu mu?', type: 'yesno' },
      { id: 'outage-errors', label: SUM_LABEL, type: 'number', skip_if_no: 'had-outage', calc: { kind: 'issue_sum' } },
    ] },
    { id: 'rates', kind: 'metrics', title: 'Oranlar (otomatik)', fields: [
      { id: 'error-rate-excl', label: 'Kesinti hariç teknik hata oranı', type: 'percent',
        calc: { kind: 'ratio', num: 'error-count', minus: 'outage-errors', den: 'total-tx' } },
      { id: 'outage-share', label: 'Kesinti kaynaklı hataların payı', type: 'percent',
        calc: { kind: 'ratio', num: 'outage-errors', den: 'error-count' } },
    ] },
    ISSUES,
  ],
}
const topic = (id, name, extra = {}) => ({ id, topic: name, title: '', title_auto: true, description: '', ...extra })
const respond = (issues, fields = {}, tpl = TPL) => reportResponse({ template: tpl,
  values: { fields: { 'total-tx': 10000, 'error-count': 5000, 'had-outage': true, ...fields }, issues: { issues }, texts: {} } })
const noteOf = (id) => document.querySelector(`[data-field="values.${id}"] [data-slot="te-calc-note"]`)
const cards = () => [...document.querySelectorAll('[data-slot="te-issue"]')]
const sumNote = (card) => card.querySelector('[data-slot="te-issue-sum-note"]')

beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  openAllSections()
  Object.defineProperty(document, 'visibilityState', { value: 'visible', configurable: true })
  te().overview.mockResolvedValue(overview())
  te().reports.mockImplementation(async (id) => ({ success: true, data: { channel: channel(Number(id), 'Mobil'), reports: [],
    default_period: { year: 2026, month: 9 } } }))
})

afterEach(() => { vi.restoreAllMocks() })

describe('raporda anomali konularından toplam', () => {
  beforeEach(() => {
    window.history.replaceState({}, '', '/?tab=channelreports&te_view=report&te_ch=10&te_rep=100')
  })

  it('kesinti kaynaklı konuların adedi toplanır (salt okunur, "Otomatik"); konu adedi değişince toplam ve oranlar anında değişir', async () => {
    te().report.mockResolvedValue(respond([
      topic('k1', 'Kart Limiti', { outage: true, outage_id: 'INC-1', errors: 170 }),
      topic('k2', 'Para Transferi', { outage: false, errors: 50 }),
    ]))
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    const out = () => screen.getByLabelText(SUM_LABEL)
    expect(out().tagName).toBe('OUTPUT')
    expect(out()).toHaveTextContent('170')
    expect(within(document.querySelector('[data-field="values.outage-errors"] [data-slot="te-calc"]')).getByText('Otomatik'))
      .toBeInTheDocument()
    expect(noteOf('outage-errors')).toHaveTextContent('Hesap: kesinti kaynaklı konunun teknik hata adedi (1 konu)')
    // Oranlar toplanan değeri girdi olarak görür: (5000 − 170) ÷ 10000 = %48,3; 170 ÷ 5000 = %3,4
    expect(screen.getByLabelText('Kesinti hariç teknik hata oranı')).toHaveTextContent('%48,3')
    expect(screen.getByLabelText('Kesinti kaynaklı hataların payı')).toHaveTextContent('%3,4')
    // Kesinti kaynaklı konunun adet girişinin altında "toplama eklenir" notu; diğerinde yok
    const [k1, k2] = cards()
    expect(sumNote(k1)).toHaveTextContent(`“${SUM_LABEL}” alanına otomatik eklenir.`)
    expect(within(k1).getByLabelText('Bu konudan kaynaklı teknik hata adedi'))
      .toHaveAttribute('aria-describedby', expect.stringContaining(sumNote(k1).id))
    expect(sumNote(k2)).toBeNull()

    fireEvent.change(within(k1).getByLabelText('Bu konudan kaynaklı teknik hata adedi'), { target: { value: '300' } })
    expect(out()).toHaveTextContent('300')
    expect(screen.getByLabelText('Kesinti kaynaklı hataların payı')).toHaveTextContent('%6')

    // İkinci konu da kesinti kaynaklı işaretlenince toplama girer (2 konu)
    fireEvent.click(within(k2.querySelector('[data-slot="te-issue-outage"]')).getByRole('radio', { name: 'Evet' }))
    await waitFor(() => expect(out()).toHaveTextContent('350'))
    expect(noteOf('outage-errors')).toHaveTextContent('Hesap: kesinti kaynaklı konuların teknik hata adetleri toplamı (2 konu)')
    expect(sumNote(cards()[1])).not.toBeNull()
  })

  it('kesinti kaynaklı konunun adedi yoksa toplam yazılmaz ("—"), not konuyu adıyla anar; kısmi toplam asla gösterilmez', async () => {
    te().report.mockResolvedValue(respond([
      topic('k1', 'Kart Limiti', { outage: true, outage_id: 'INC-1', errors: 170 }),
      topic('k2', 'Para Transferi', { outage: true, outage_id: 'INC-2' }),
    ]))
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    expect(screen.getByLabelText(SUM_LABEL)).toHaveTextContent('—')
    expect(noteOf('outage-errors')).toHaveTextContent(
      'Şu kesinti kaynaklı konuların teknik hata adedi girilmemiş: Para Transferi: Hata Artışı — adetler girilince toplam hesaplanır.')
    // Bağlı oranlar da hesaplanmaz (eksik girdi)
    expect(screen.getByLabelText('Kesinti kaynaklı hataların payı')).toHaveTextContent('—')
    fireEvent.change(within(cards()[1]).getByLabelText('Bu konudan kaynaklı teknik hata adedi'), { target: { value: '30' } })
    expect(screen.getByLabelText(SUM_LABEL)).toHaveTextContent('200')
    expect(screen.getByLabelText('Kesinti kaynaklı hataların payı')).toHaveTextContent('%4')
  })

  it('kesinti kaynaklı konu yoksa alan ELLE girilir (açık, nedeni altında) ve yazılan değer kayda gider; dönemde kesinti "Hayır" ise alan muaf', async () => {
    te().report.mockResolvedValue(respond([topic('k1', 'Kart Limiti', { outage: false, errors: 40 })], { 'outage-errors': 12 }))
    te().saveReport.mockImplementation(async (id, values, version) => ({ success: true,
      data: { ...respond([]).data.report, version: version + 1, values } }))
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    const input = screen.getByLabelText(SUM_LABEL)
    expect(input.tagName).toBe('INPUT')
    expect(input).toHaveValue('12')
    expect(noteOf('outage-errors')).toHaveTextContent('Kesinti kaynaklı işaretli anomali konusu yok — değeri elle girin.')
    expect(sumNote(cards()[0])).toBeNull()
    fireEvent.change(input, { target: { value: '25' } })
    fireEvent.click(screen.getByRole('button', { name: /^(Kaydet|Save)$/ }))
    await waitFor(() => expect(te().saveReport).toHaveBeenCalled())
    expect(te().saveReport.mock.calls[0][1].fields['outage-errors']).toBe(25)
  })

  it('anomali bölümü kesinti sorusunu sormuyorsa alan elle girilir ve nedeni söylenir', async () => {
    const tpl = JSON.parse(JSON.stringify(TPL))
    tpl.sections[2].ask_outage = false
    te().report.mockResolvedValue(respond([topic('k1', 'Kart Limiti', { errors: 40 })], { 'outage-errors': 7 }, tpl))
    render(<TechErrorReportsPage />)
    await screen.findByRole('heading', { name: TITLE })
    expect(screen.getByLabelText(SUM_LABEL).tagName).toBe('INPUT')
    expect(noteOf('outage-errors')).toHaveTextContent('Bu raporun anomali bölümü kesinti sorusunu sormuyor — değeri elle girin.')
  })
})

describe('şablonda anomali konularından toplam', () => {
  beforeEach(() => {
    window.history.replaceState({}, '', '/?tab=channelreports&te_view=channel&te_ch=10&te_tab=template')
  })

  it('kesinti sorusu soran anomali bölümü varken sayı alanında "Anomali konularından toplam" seçilir ve tanım kayda gider', async () => {
    const tpl = JSON.parse(JSON.stringify(TPL))
    delete tpl.sections[0].fields[3].calc
    te().template.mockResolvedValue(templateResponse(channel(10, 'Mobil'), 3, { template: tpl }))
    te().saveTemplate.mockResolvedValue({ success: true, data: { version: 4, template: tpl } })
    render(<TechErrorReportsPage />)
    await screen.findByText('Rapor başlığı ve dili')
    const box = document.querySelector('[data-field="calc:outage-errors"]')
    const select = within(box).getByLabelText('Otomatik hesap')
    const options = [...select.querySelectorAll('option')].map((o) => o.textContent)
    expect(options).toEqual(['Yok — raporda elle girilir', 'Anomali konularından toplam (kesinti kaynaklı)'])
    fireEvent.change(select, { target: { value: 'issue_sum' } })
    expect(within(box).getByText(/kesinti kaynaklı işaretli anomali konularının teknik hata adetleri toplanır/)).toBeInTheDocument()
    expect(box.querySelector('[data-slot="te-tpl-calc-issue-sum-warn"]')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'Şablonu kaydet' }))
    await waitFor(() => expect(te().saveTemplate).toHaveBeenCalled())
    const fields = te().saveTemplate.mock.calls[0][1].sections.flatMap((s) => s.fields || [])
    expect(fields.find((f) => f.id === 'outage-errors').calc).toEqual({ kind: 'issue_sum' })
    // Oranın payı / paydası toplanan alan olabilir (seçicide listelenir)
    expect(fields.find((f) => f.id === 'outage-share').calc).toEqual({ kind: 'ratio', num: 'outage-errors', den: 'error-count' })
  })

  it('kesinti sorusu soran bölüm yoksa: hesapsız sayı alanında kutu çıkmaz; tanımlı toplamın altında uyarı', async () => {
    const tpl = JSON.parse(JSON.stringify(TPL))
    tpl.sections[2].ask_outage = false
    te().template.mockResolvedValue(templateResponse(channel(10, 'Mobil'), 3, { template: tpl }))
    render(<TechErrorReportsPage />)
    await screen.findByText('Rapor başlığı ve dili')
    expect(document.querySelector('[data-field="calc:total-tx"]')).toBeNull()
    const box = document.querySelector('[data-field="calc:outage-errors"]')
    expect(box.querySelector('[data-slot="te-tpl-calc-issue-sum-warn"]')).toHaveTextContent(
      'Şablonda kesinti sorusunu soran bir anomali bölümü yok — bu alan raporda elle girilir.')
  })
})
