import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { channel, templateResponse, TEAMS, openAllSections } from './helpers/techErrorFixtures.js'

// Başka kanaldan tek bölüm al (paket D, 2026-12-25): düzenleyicinin "Bölüm ekle" satırındaki "Başka kanaldan bölüm al"
// okunabilen bir kanalı seçtirir, kaynak şablonu KATI okur (409 TEMPLATE_UNREADABLE gösterilir; 404 kanalı listeden çıkarır;
// 405 "bu sürümde yok"), TEK bölüm seçtirip içeriğini gösterir ve bölümü TASLAĞIN SONUNA yeni kimliklerle ekler. Bölüm içi
// bağlar kopyaya, dışarıya bağlar bu şablonda aynı kimlik + türde eş varsa ona yönelir (listelenir), yoksa kaldırılır
// (listelenir). Kaydedene kadar hiçbir şey değişmez.
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    techErrors: {
      overview: vi.fn(), createChannel: vi.fn(), updateChannel: vi.fn(), deleteChannel: vi.fn(), template: vi.fn(),
      saveTemplate: vi.fn(), defaultTemplate: vi.fn(), reports: vi.fn(), createReport: vi.fn(), report: vi.fn(),
      imageUrl: (id) => `/api/tech-error-reports/images/${id}`, templateVersions: vi.fn(), templateVersion: vi.fn(),
    },
  }),
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import TechErrorReportsPage from '../components/techerror/TechErrorReportsPage.jsx'

const te = () => api.techErrors

/** POS kanalının (İngilizce) şablonu: iç bağ, bu şablonda eşi olan dış bağ, eşi olmayan dış bağ ve özet kartı bağı. */
const POS_TEMPLATE = {
  v: 1,
  lang: 'en',
  title: '{channel} Technical Errors - {month} {year}',
  sections: [
    { id: 'pos-kpi', kind: 'metrics', title: '{channel} figures', host: 'exec-summary', fields: [
      { id: 'pos-count', label: 'Terminal count', type: 'number' },
      { id: 'pos-rate', label: 'Terminal error rate', type: 'percent', calc: { kind: 'ratio', num: 'pos-count', den: 'total-tx' } },
      { id: 'pos-ok', label: 'Terminals healthy?', type: 'yesno', skip_if_no: 'sla-above' },
      { id: 'pos-gap', label: 'Gap rate', type: 'percent', calc: { kind: 'ratio', num: 'pos-count', den: 'pos-all' } },
    ] },
    { id: 'exec-summary', kind: 'summary', title: 'Executive summary', lines: ['Terminal count {f:pos-count}.'] },
    // total-tx ve sla-above kaynakta da var (bölüm dışı, aynı tür) → bu şablondaki eşlerine bağlanır; pos-all bu şablonda yok →
    // hesap kaldırılır. Kaynakta hiç olmayan alana başvuru (2026-12-25 kuralı) bağlanmaz, kaldırılır.
    { id: 'pos-all-sec', kind: 'metrics', title: 'Totals', fields: [
      { id: 'pos-all', label: 'All terminals', type: 'number' },
      { id: 'total-tx', label: 'Total transactions', type: 'number' },
      { id: 'sla-above', label: 'Above SLA?', type: 'yesno' },
    ] },
    { id: 'pos-note', kind: 'text', title: 'POS notes', text: 'Card terminal notes.' },
  ],
}
/** ATM (Türkçe): 38 yuvalı görsel bölümü — bu şablonun 3 yuvasıyla 40 sınırını aşar. */
const ATM_TEMPLATE = {
  v: 1,
  lang: 'tr',
  title: '{kanal} - {ay} {yil}',
  sections: [
    { id: 'atm-shots', kind: 'images', title: 'ATM görselleri',
      slots: Array.from({ length: 38 }, (_, i) => ({ id: `atm-${i}`, label: `Görsel ${i + 1}`, width: 'half' })) },
    { id: 'atm-text', kind: 'text', title: 'ATM notu', text: 'Kısa not.' },
  ],
}
const POS_LABEL = `POS — ${TEAMS[0].name}`
const OVERVIEW = {
  success: true,
  data: { period: { year: 2026, month: 9 }, teams: TEAMS, can_create: true, channels: [
    channel(10, 'Mobil'),
    channel(20, 'POS', { lang: 'en' }),
    channel(30, 'ATM', { team_id: 2, team_name: 'Kurumsal Kanallar', can_edit: false, shared_access: true }),
    channel(40, 'Eski Kanal', { active: false }),
    channel(50, 'Silinen'),
    channel(60, 'Eski Pod'),
    channel(70, 'Bozuk'),
    channel(80, 'Boş'),
    channel(90, 'Hatalı'),
  ] },
}

const card = (id) => document.querySelector(`[data-slot="te-tpl-section"][data-section="${id}"]`)
const order = () => [...document.querySelectorAll('[data-slot="te-tpl-section"]')].map((el) => el.getAttribute('data-section'))
const dialogEl = () => document.querySelector('[data-slot="te-tplx-section-import"]')
const slot = (name) => dialogEl()?.querySelector(`[data-slot="${name}"]`)

async function openEditor() {
  render(<TechErrorReportsPage />)
  await screen.findByText('Rapor başlığı ve dili')
  await waitFor(() => expect(card('summary')).not.toBeNull())
}

async function openDialog() {
  fireEvent.click(document.querySelector('[data-slot="te-tpl-import-section"]'))
  await waitFor(() => expect(dialogEl()).not.toBeNull())
  return dialogEl()
}

async function pick(dlg, label) {
  const trigger = await within(dlg).findByRole('combobox', { name: 'Bölümün alınacağı kanal' })
  fireEvent.mouseDown(trigger)
  const option = await screen.findByRole('option', { name: label })
  fireEvent.mouseDown(option)
}

beforeEach(() => {
  vi.clearAllMocks()
  window.history.replaceState({}, '', '/?tab=channelreports&te_view=channel&te_ch=10&te_tab=template')
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  openAllSections()
  te().overview.mockResolvedValue(OVERVIEW)
  te().reports.mockImplementation(async (id) => ({ success: true, data: { channel: channel(Number(id), 'Mobil'), reports: [],
    default_period: { year: 2026, month: 9 } } }))
  te().template.mockImplementation(async (id, opts) => {
    const k = String(id)
    if (k === '20') return { success: true, data: { channel: channel(20, 'POS'), template: POS_TEMPLATE, version: 7 } }
    if (k === '30') return { success: true, data: { channel: channel(30, 'ATM'), template: ATM_TEMPLATE, version: 2 } }
    if (k === '50') return { success: false, status: 404, error: 'Kanal bulunamadı.' }
    if (k === '60') return { success: false, status: 405, code: 'METHOD_NOT_ALLOWED', error: 'Yöntem desteklenmiyor.' }
    if (k === '70' && opts?.strict) {
      return { success: false, status: 409, code: 'TEMPLATE_UNREADABLE', error: '“Bozuk” kanalının şablonu okunamadı; kayıt bozulmuş olabilir.' }
    }
    if (k === '80') return { success: true, data: { channel: channel(80, 'Boş'), template: { v: 1, lang: 'tr', title: 'x', sections: [] }, version: 1 } }
    if (k === '90') return { success: false, status: 500, code: 'INTERNAL_ERROR', error: 'Sunucuda beklenmeyen bir hata oluştu.' }
    return templateResponse(channel(Number(id), 'Mobil'), 3)
  })
  te().saveTemplate.mockImplementation(async (id, tpl) => ({ success: true, data: { template: tpl, version: 4 } }))
})

describe('başka kanaldan bölüm al — liste ve okuma durumları', () => {
  it('kanal listesi bu kanalı içermez, pasif kanal işaretli; şablon KATI okunur', async () => {
    await openEditor()
    const dlg = await openDialog()
    expect(within(dlg).getByRole('heading', { name: 'Başka kanaldan bölüm al' })).toBeInTheDocument()
    const trigger = await within(dlg).findByRole('combobox', { name: 'Bölümün alınacağı kanal' })
    fireEvent.mouseDown(trigger)
    const optionEls = await screen.findAllByRole('option')
    const options = optionEls.map((o) => o.textContent.trim())
    expect(options).toContain(POS_LABEL)
    expect(options).toContain(`Eski Kanal — ${TEAMS[0].name} (pasif)`)
    expect(options.some((o) => o.startsWith('Mobil'))).toBe(false)
    fireEvent.mouseDown(optionEls.find((o) => o.textContent.trim() === POS_LABEL))
    await waitFor(() => expect(te().template).toHaveBeenCalledWith(20, { strict: true }))
    expect(await within(dlg).findAllByRole('radio')).toHaveLength(4)
    // Ekle düğmesi bölüm seçilmeden kapalı
    expect(slot('te-tplx-imp-insert')).toBeDisabled()
  })

  it('409 TEMPLATE_UNREADABLE: sunucu iletisi gösterilir, bölüm listesi çıkmaz; başka kanal seçilince bant kalkar', async () => {
    await openEditor()
    const dlg = await openDialog()
    await pick(dlg, `Bozuk — ${TEAMS[0].name}`)
    await waitFor(() => expect(slot('te-tplx-imp-unreadable')).not.toBeNull())
    expect(slot('te-tplx-imp-unreadable').textContent).toBe('“Bozuk” kanalının şablonu okunamadı; kayıt bozulmuş olabilir.')
    expect(within(dlg).queryAllByRole('radio')).toHaveLength(0)
    expect(slot('te-tplx-imp-insert')).toBeDisabled()
    await pick(dlg, POS_LABEL)
    await waitFor(() => expect(within(dlg).getAllByRole('radio')).toHaveLength(4))
    expect(slot('te-tplx-imp-unreadable')).toBeNull()
  })

  it('404: kanal listeden çıkarılır ve söylenir', async () => {
    await openEditor()
    const dlg = await openDialog()
    await pick(dlg, `Silinen — ${TEAMS[0].name}`)
    await waitFor(() => expect(slot('te-tplx-imp-gone')).not.toBeNull())
    expect(slot('te-tplx-imp-gone').textContent).toMatch(/^“Silinen” kanalı artık yok/)
    const trigger = within(dlg).getByRole('combobox', { name: 'Bölümün alınacağı kanal' })
    fireEvent.mouseDown(trigger)
    await screen.findByRole('option', { name: POS_LABEL })
    expect(screen.queryByRole('option', { name: `Silinen — ${TEAMS[0].name}` })).toBeNull()
  })

  it('405 (eski sürüm): "bu sürümde yok" bandı, bölüm listesi yok', async () => {
    await openEditor()
    const dlg = await openDialog()
    await pick(dlg, `Eski Pod — ${TEAMS[0].name}`)
    await waitFor(() => expect(slot('te-tplx-imp-unsupported')).not.toBeNull())
    expect(slot('te-tplx-imp-unsupported').textContent).toBe('Bu sürüm başka kanaldan bölüm almayı desteklemiyor. Sayfayı yenileyip yeniden deneyin.')
    expect(within(dlg).queryAllByRole('radio')).toHaveLength(0)
  })

  it('başka bir okuma hatası: sunucu iletisi bildirim olarak çıkar, hiçbir şey seçilmez', async () => {
    await openEditor()
    const dlg = await openDialog()
    await pick(dlg, `Hatalı — ${TEAMS[0].name}`)
    expect(await screen.findByText('Sunucuda beklenmeyen bir hata oluştu.')).toBeInTheDocument()
    expect(within(dlg).queryAllByRole('radio')).toHaveLength(0)
    expect(slot('te-tplx-imp-insert')).toBeDisabled()
  })

  it('bölümü olmayan şablon "bölüm yok" der', async () => {
    await openEditor()
    const dlg = await openDialog()
    await pick(dlg, `Boş — ${TEAMS[0].name}`)
    await waitFor(() => expect(slot('te-tplx-imp-no-sections')).not.toBeNull())
    expect(slot('te-tplx-imp-no-sections').textContent).toBe('Bu kanalın şablonunda bölüm yok.')
  })

  it('kanal listesi okunamazsa "okunamadı" + Tekrar dene (asla "kanal yok" demez); ikinci deneme listeyi getirir', async () => {
    te().overview.mockResolvedValueOnce({ success: false, status: 503, error: 'Veritabanına şu an ulaşılamıyor.' })
    await openEditor()
    const dlg = await openDialog()
    expect(await within(dlg).findByText('Kanal listesi okunamadı')).toBeInTheDocument()
    expect(within(dlg).getByText('Veritabanına şu an ulaşılamıyor.')).toBeInTheDocument()
    expect(slot('te-tplx-imp-empty')).toBeNull()
    fireEvent.click(within(dlg).getByRole('button', { name: 'Tekrar dene' }))
    expect(await within(dlg).findByRole('combobox', { name: 'Bölümün alınacağı kanal' })).toBeInTheDocument()
  })

  it('okunabilen başka kanal yoksa bunu söyler', async () => {
    te().overview.mockResolvedValue({ ...OVERVIEW, data: { ...OVERVIEW.data, channels: [channel(10, 'Mobil')] } })
    await openEditor()
    await openDialog()
    await waitFor(() => expect(slot('te-tplx-imp-empty')).not.toBeNull())
    expect(slot('te-tplx-imp-empty').textContent).toMatch(/^Şablonunu alabileceğiniz başka kanal yok/)
  })
})

describe('başka kanaldan bölüm al — seçim, uyarılar ve ekleme', () => {
  it('bölüm seçilince içerik, kaldırılacak ve yeniden bağlanacak bağlar, dil uyarısı listelenir', async () => {
    await openEditor()
    const dlg = await openDialog()
    await pick(dlg, POS_LABEL)
    const radio = await within(dlg).findByRole('radio', { name: /POS figures/ })
    expect(within(dlg).getByRole('radio', { name: /Executive summary/ })).toBeInTheDocument()
    fireEvent.click(radio)
    await waitFor(() => expect(slot('te-tplx-imp-preview')).not.toBeNull())
    const items = slot('te-tplx-imp-items')
    expect(within(items).getByText('Terminal count')).toBeInTheDocument()
    expect(within(items).getByText('Gap rate')).toBeInTheDocument()

    const dropped = [...slot('te-tplx-imp-dropped').querySelectorAll('li')]
    expect(dropped.map((li) => li.getAttribute('data-kind')).sort()).toEqual(['calc', 'host'])
    expect(dropped.map((li) => li.textContent)).toEqual(expect.arrayContaining([
      '“Gap rate”: “All terminals” alanını kullanan otomatik hesap',
      '“POS figures”: “Executive summary” özet kartında gösterim',
    ]))
    const relinked = [...slot('te-tplx-imp-relinked').querySelectorAll('li')].map((li) => li.textContent)
    expect(relinked).toEqual(expect.arrayContaining(['“Toplam işlem adedi” alanı', '“SLA hedefin üstünde mi?” alanı']))
    expect(slot('te-tplx-imp-lang').textContent).toMatch(/^Bu bölüm İngilizce bir şablondan geliyor; bu şablon Türkçe\./)
    expect(slot('te-tplx-imp-insert')).not.toBeDisabled()
  })

  it('"Bölümü ekle": bölüm taslağın sonuna yeni kimlikle eklenir, bağlar yeniden yazılır; pencere kapanır, kaydedince gider', async () => {
    await openEditor()
    const dlg = await openDialog()
    await pick(dlg, POS_LABEL)
    fireEvent.click(await within(dlg).findByRole('radio', { name: /POS figures/ }))
    await waitFor(() => expect(slot('te-tplx-imp-insert')).not.toBeDisabled())
    fireEvent.click(slot('te-tplx-imp-insert'))

    await waitFor(() => expect(order()).toHaveLength(5))
    expect(order().slice(0, 4)).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    const newId = order()[4]
    expect(newId).not.toBe('pos-kpi')
    expect((await screen.findAllByText(/^“POS figures” bölümü şablonun sonuna eklendi/)).length).toBeGreaterThan(0)
    expect(screen.getAllByText(/^Bu şablonda karşılığı olmayan 2 bağlantı kaldırıldı/).length).toBeGreaterThan(0)
    // Ekleme ekran okuyucuya da duyurulur
    expect(document.querySelector('[data-slot="te-tpl-reorder-live"]').textContent.replace(/\u200b/g, ''))
      .toMatch(/^“POS figures” bölümü şablonun sonuna eklendi/)
    await waitFor(() => expect(dialogEl()).toBeNull())

    const save = document.querySelector('[data-slot="te-tpl-save"]')
    await waitFor(() => expect(save).not.toBeDisabled())
    fireEvent.click(save)
    await waitFor(() => expect(te().saveTemplate).toHaveBeenCalledTimes(1))
    const sent = te().saveTemplate.mock.calls[0][1]
    const added = sent.sections[4]
    expect(added.id).toBe(newId)
    expect(added.kind).toBe('metrics')
    expect(added.title).toBe('{channel} figures')
    expect(added.host).toBeUndefined()
    const ids = added.fields.map((f) => f.id)
    expect(ids).not.toEqual(expect.arrayContaining(['pos-count', 'pos-rate', 'pos-ok', 'pos-gap']))
    expect(new Set(ids).size).toBe(4)
    const [count, rate, ok, gap] = added.fields
    expect(rate.calc).toEqual({ kind: 'ratio', num: count.id, den: 'total-tx' })
    expect(ok.skip_if_no).toBe('sla-above')
    expect(gap.calc).toBeUndefined()
    // Var olan bölümler aynen
    expect(sent.sections.slice(0, 4).map((s) => s.id)).toEqual(['summary', 'issues', 'trend-note', 'charts'])
  })

  it('sınır: bu şablonun 3 yuvasıyla 40 görsel yuvası aşılırsa sebep söylenir ve ekleme kapalı; aynı dilde uyarı yok', async () => {
    await openEditor()
    const dlg = await openDialog()
    await pick(dlg, 'ATM — Kurumsal Kanallar')
    fireEvent.click(await within(dlg).findByRole('radio', { name: /ATM görselleri/ }))
    await waitFor(() => expect(slot('te-tplx-imp-limit')).not.toBeNull())
    expect(slot('te-tplx-imp-limit').textContent).toBe('Eklenemedi: şablonda en çok 40 görsel yuvası olabilir. Önce kullanılmayan bir yuvayı kaldırın.')
    expect(slot('te-tplx-imp-insert')).toBeDisabled()
    expect(slot('te-tplx-imp-lang')).toBeNull()
    // Metin bölümüne geçince sınır kalkar
    fireEvent.click(within(dlg).getByRole('radio', { name: /ATM notu/ }))
    await waitFor(() => expect(slot('te-tplx-imp-limit')).toBeNull())
    expect(slot('te-tplx-imp-insert')).not.toBeDisabled()
    expect(slot('te-tplx-imp-preview').textContent).toMatch(/Metin: Kısa not\./)
  })

  it('Vazgeç: taslak değişmez, kaydet kapalı kalır', async () => {
    await openEditor()
    const dlg = await openDialog()
    await pick(dlg, POS_LABEL)
    fireEvent.click(await within(dlg).findByRole('radio', { name: /POS notes/ }))
    fireEvent.click(within(dlg).getByRole('button', { name: 'Vazgeç' }))
    await waitFor(() => expect(dialogEl()).toBeNull())
    expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    expect(document.querySelector('[data-slot="te-tpl-save"]')).toBeDisabled()
  })

  it('pencere yeniden açılınca önceki seçim temizlenir', async () => {
    await openEditor()
    let dlg = await openDialog()
    await pick(dlg, POS_LABEL)
    await within(dlg).findByRole('radio', { name: /POS notes/ })
    fireEvent.click(within(dlg).getByRole('button', { name: 'Vazgeç' }))
    await waitFor(() => expect(dialogEl()).toBeNull())
    dlg = await openDialog()
    await within(dlg).findByRole('combobox', { name: 'Bölümün alınacağı kanal' })
    expect(within(dlg).queryAllByRole('radio')).toHaveLength(0)
    expect(slot('te-tplx-imp-insert')).toBeDisabled()
  })
})
