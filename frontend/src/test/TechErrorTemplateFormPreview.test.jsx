import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { channel, templateResponse, openAllSections } from './helpers/techErrorFixtures.js'

// Şablonun FORM ÖNİZLEMESİ (paket D, 2026-12-25): düzenleyicideki TASLAK şablon rapor düzenleyicisinin çizdiği gibi
// gösterilir — örnek değerler, otomatik hesap, özet cümlesi, tablo, anomali konusu kartı, görsel yuvaları, trend yeri.
// Girişler yalnız denemedir: kaydedilmez, şablonu değiştirmez, pencere kapanınca silinir. Salt okunur kullanıcı da açar.
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    techErrors: {
      overview: vi.fn(), createChannel: vi.fn(), updateChannel: vi.fn(), deleteChannel: vi.fn(), template: vi.fn(),
      saveTemplate: vi.fn(), defaultTemplate: vi.fn(), reports: vi.fn(), createReport: vi.fn(), report: vi.fn(),
      imageUrl: (id) => `/api/tech-error-reports/images/${id}`,
    },
  }),
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import TechErrorReportsPage from '../components/techerror/TechErrorReportsPage.jsx'

const te = () => api.techErrors

const RICH = {
  v: 1,
  lang: 'tr',
  title: '{kanal} Kanalı Teknik Hata Raporu - {ay} {yil}',
  sections: [
    { id: 'exec', kind: 'summary', title: 'Yönetici Özeti', lines: ['Toplam işlem {f:tx} adettir.'] },
    { id: 'figures', kind: 'metrics', title: '{kanal} Verileri', fields: [
      { id: 'tx', label: 'Toplam işlem', type: 'number' },
      { id: 'errs', label: 'Teknik hata adedi', type: 'number' },
      { id: 'rate', label: 'Teknik hata oranı', type: 'percent', calc: { kind: 'ratio', num: 'errs', den: 'tx' } },
      { id: 'had-outage', label: 'Kesinti oldu mu?', type: 'yesno' },
      { id: 'outage-cnt', label: 'Kesinti kaynaklı hata', type: 'number', skip_if_no: 'had-outage' },
    ] },
    { id: 'tbl', kind: 'table', title: 'Kanal tablosu', columns: [{ id: 'c1', label: 'Adet', type: 'number' }],
      rows: [{ id: 'r1', label: 'Şube' }] },
    { id: 'iss', kind: 'issues', title: 'Anomali konuları', item_title: '{konu}: Hata Artışı',
      description_label: 'Ne oldu?', customers_label: 'Etkilenen müşteri', errors_label: 'Bu konudan kaynaklı hata',
      ask_time: true, ask_outage: true, ask_impact: true, allow_images: true, ratio_of: 'errs' },
    { id: 'shots', kind: 'images', title: 'Ekran görüntüleri', slots: [{ id: 'sla', label: '{kanal} SLA tablosu', width: 'full' }] },
    { id: 'trend', kind: 'trend', title: 'Trend', series: ['rate'] },
    { id: 'empty-text', kind: 'text', title: 'Boş not', text: '' },
  ],
}

const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const dialog = () => slot('te-tplx-form-preview')

async function openEditor() {
  render(<TechErrorReportsPage />)
  await screen.findByText('Rapor başlığı ve dili')
}

async function openPreview() {
  fireEvent.click(slot('te-tpl-form-preview'))
  await waitFor(() => expect(dialog()).not.toBeNull())
  await waitFor(() => expect(slot('te-tplx-prev-sections', dialog())).not.toBeNull())
  return dialog()
}

beforeEach(() => {
  vi.clearAllMocks()
  window.history.replaceState({}, '', '/?tab=channelreports&te_view=channel&te_ch=10&te_tab=template')
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  openAllSections()
  te().reports.mockImplementation(async (id) => ({ success: true, data: { channel: channel(Number(id), 'Mobil'), reports: [],
    default_period: { year: 2026, month: 9 } } }))
  te().template.mockImplementation(async (id) => templateResponse(channel(Number(id), 'Mobil'), 3, { template: RICH }))
  te().saveTemplate.mockImplementation(async (id, tpl) => ({ success: true, data: { template: tpl, version: 4 } }))
})

describe('şablonun form önizlemesi', () => {
  it('düğme araç çubuğunda; pencere taslağı rapor formu gibi çizer (örnek değer, otomatik hesap, özet cümlesi)', async () => {
    await openEditor()
    const btn = slot('te-tpl-form-preview')
    expect(btn).toHaveTextContent('Form önizlemesi')
    const dlg = await openPreview()
    expect(within(dlg).getByRole('heading', { name: 'Form önizlemesi' })).toBeInTheDocument()
    expect(slot('te-tplx-prev-report-title', dlg).textContent).toMatch(/^Mobil Kanalı Teknik Hata Raporu - \S+ \d{4}$/)
    // Bölümler şablon sırasında; boş metin bölümü yer tutucuyla
    expect(within(dlg).getByText('Yönetici Özeti')).toBeInTheDocument()
    expect(within(dlg).getByText('Mobil Verileri')).toBeInTheDocument()
    expect(slot('te-tplx-prev-text-empty', dlg)).toHaveTextContent('Bu metin bölümü boş.')
    // Örnek değer: yalnız payda olan sayı büyük; özet cümlesi onunla dolar
    const tx = within(dlg).getByLabelText('Toplam işlem')
    expect(tx).toHaveValue('1.250.000')
    expect(within(dlg).getByLabelText('Teknik hata adedi')).toHaveValue('1.200')
    expect(dlg.textContent).toContain('Toplam işlem 1.250.000 adettir.')
    // Otomatik hesap: oran sorulmaz, hesaplanır (1.200 / 1.250.000 × 100 = 0,096 → 2 haneye yuvarlanır: %0,1)
    const rate = dlg.querySelector('output#te-v-rate')
    expect(rate).not.toBeNull()
    expect(rate.textContent).toBe('%0,1')
  })

  it('örnek değer değişince hesap ve cümle güncellenir; taslak değişmez, hiçbir şey kaydedilmez, kapatınca silinir', async () => {
    await openEditor()
    let dlg = await openPreview()
    const tx = within(dlg).getByLabelText('Toplam işlem')
    fireEvent.change(tx, { target: { value: '2.400.000' } })
    await waitFor(() => expect(dlg.textContent).toContain('Toplam işlem 2.400.000 adettir.'))
    expect(dlg.querySelector('output#te-v-rate').textContent).toBe('%0,05')
    // Evet / hayır "Hayır" → muaf alan raporda sorulmaz
    expect(within(dlg).getByLabelText('Kesinti kaynaklı hata')).toBeInTheDocument()
    const group = within(dlg).getByLabelText('Kesinti oldu mu?')
    fireEvent.click(within(group).getByRole('radio', { name: 'Hayır' }))
    await waitFor(() => expect(within(dlg).queryByLabelText('Kesinti kaynaklı hata')).toBeNull())
    // Pencereyi kapat: kayıt isteği yok, düzenleyici "kaydedilmemiş" demez
    fireEvent.click(within(dlg).getByRole('button', { name: 'Kapat' }))
    await waitFor(() => expect(dialog()).toBeNull())
    expect(te().saveTemplate).not.toHaveBeenCalled()
    // Yeniden açınca örnek değerler baştan
    dlg = await openPreview()
    expect(within(dlg).getByLabelText('Toplam işlem')).toHaveValue('1.250.000')
    expect(within(dlg).getByLabelText('Kesinti kaynaklı hata')).toBeInTheDocument()
  })

  it('anomali konusu kartı şablonun sorduğu soruları taşır; konu adı otomatik başlığı doldurur, kesinti Evet → ID sorulur', async () => {
    await openEditor()
    const dlg = await openPreview()
    const topic = slot('te-tplx-prev-topic', dlg)
    expect(topic).not.toBeNull()
    expect(slot('te-tplx-prev-when', topic)).not.toBeNull()
    expect(slot('te-tplx-prev-outage', topic)).not.toBeNull()
    expect(slot('te-tplx-prev-impact', topic)).not.toBeNull()
    expect(slot('te-tplx-prev-topic-images', topic)).not.toBeNull()
    // Pay alanı "Teknik hata adedi" alanından hesaplanır
    expect(slot('te-tplx-prev-share', topic)).toHaveTextContent('“Teknik hata adedi” alanından otomatik hesaplanır')
    fireEvent.change(within(topic).getByLabelText('Konu'), { target: { value: 'EFT' } })
    expect(slot('te-tplx-prev-auto-title', topic)).toHaveTextContent('EFT: Hata Artışı')
    expect(within(topic).getByRole('heading', { name: 'EFT: Hata Artışı' })).toBeInTheDocument()
    expect(slot('te-tplx-prev-outage-id', topic)).toBeNull()
    const outage = within(topic).getByLabelText('Kesinti kaynaklı mı?')
    fireEvent.click(within(outage).getByRole('radio', { name: 'Evet' }))
    expect(slot('te-tplx-prev-outage-id', topic)).not.toBeNull()
    // Hata adedi yazılınca pay hesaplanır (300 / 1.200 = %25)
    fireEvent.change(within(topic).getByLabelText('Bu konudan kaynaklı hata'), { target: { value: '300' } })
    await waitFor(() => expect(slot('te-tplx-prev-share', topic).querySelector('output').textContent).toMatch(/25/))
  })

  it('görsel yuvaları ve trend yeri bilgi olarak çizilir; tablo hücreleri girilebilir', async () => {
    await openEditor()
    const dlg = await openPreview()
    const slots = dlg.querySelectorAll('[data-slot="te-tplx-prev-slot"]')
    expect(slots).toHaveLength(1)
    expect(slots[0]).toHaveAttribute('data-width', 'full')
    expect(slots[0]).toHaveTextContent('Mobil SLA tablosu')
    expect(slot('te-tplx-prev-trend', dlg)).toHaveTextContent('Önceki ayların rakamlarından çizilecek grafikler: Teknik hata oranı')
    expect(within(dlg).getByText('Kanal tablosu')).toBeInTheDocument()
    expect(within(dlg).getByText('Şube')).toBeInTheDocument()
  })

  it('kaydedilmemiş şablon değişikliği önizlemede görünür', async () => {
    await openEditor()
    const title = document.getElementById('te-tpl-title')
    fireEvent.change(title, { target: { value: '{kanal} Aylık Rapor' } })
    const dlg = await openPreview()
    expect(slot('te-tplx-prev-report-title', dlg)).toHaveTextContent('Mobil Aylık Rapor')
    expect(slot('te-tplx-prev-draft-note', dlg)).toHaveTextContent('Kaydedilmemiş değişiklikler de önizlemede görünür.')
    expect(te().saveTemplate).not.toHaveBeenCalled()
  })

  it('salt okunur kullanıcı da önizlemeyi açar', async () => {
    te().template.mockImplementation(async (id) => templateResponse(channel(Number(id), 'Mobil', { can_edit: false }), 3, { template: RICH }))
    await openEditor()
    expect(screen.getByText('Şablonu yalnız görüntülüyorsunuz')).toBeInTheDocument()
    const dlg = await openPreview()
    expect(within(dlg).getByLabelText('Toplam işlem')).not.toBeDisabled()
    // Bölüm alma düğmesi salt okunurda yok
    expect(slot('te-tpl-import-section')).toBeNull()
  })

  it('bölümü olmayan şablon: boş durum', async () => {
    te().template.mockImplementation(async (id) => templateResponse(channel(Number(id), 'Mobil'), 3, {
      template: { v: 1, lang: 'tr', title: 'Boş', sections: [] },
    }))
    await openEditor()
    const dlg = await openPreview()
    expect(slot('te-tplx-prev-empty', dlg)).toHaveTextContent('Şablonda bölüm yok.')
  })
})
