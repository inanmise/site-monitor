import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within, createEvent } from './test-utils.jsx'
import { channel, templateResponse, TEMPLATE, openAllSections } from './helpers/techErrorFixtures.js'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

// Şablon düzenleyici (paket D, 2026-12-25): bölüm, alan ve görsel yuvası sürükleyerek (yerel HTML5 sürükle-bırak) ya da
// klavyeyle (tutamakta Boşluk / Enter seç → ↑ / ↓ taşı → Boşluk / Enter bırak, Escape vazgeç) sıralanır, her adım
// `aria-live` ile duyurulur; alan / bölüm / yuva kopyası hemen arkaya YENİ kimlikle eklenir. Yalnız taslak değişir.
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
import { autoScrollStep, scrollParent, AUTO_SCROLL_EDGE_PX } from '../components/techerror/TemplateReorder.jsx'

const te = () => api.techErrors

const card = (id) => document.querySelector(`[data-slot="te-tpl-section"][data-section="${id}"]`)
const order = () => [...document.querySelectorAll('[data-slot="te-tpl-section"]')].map((el) => el.getAttribute('data-section'))
const handle = (key) => document.querySelector(`[data-reorder-handle="${key}"]`)
const item = (key) => document.querySelector(`[data-reorder-item="${key}"]`)
const live = () => document.querySelector('[data-slot="te-tpl-reorder-live"]')?.textContent.replace(/​/g, '') || ''
const fieldIds = (sectionId) => [...card(sectionId).querySelectorAll('[data-slot="te-tpl-field"]')]
  .map((el) => el.getAttribute('data-field').replace(/^field:/, ''))
const slotIds = (sectionId) => [...card(sectionId).querySelectorAll('[data-slot="te-tpl-slot"]')]
  .map((el) => el.getAttribute('data-field').replace(/^slot:/, ''))
const press = (el, key) => fireEvent.keyDown(el, { key })

/** jsdom'da DragEvent yok: genel olay + dataTransfer + clientY elle eklenir (React sentetik olayı yerel olaydan okur). */
function drag(type, el, { clientY, dt } = {}) {
  const ev = createEvent[type](el, { dataTransfer: dt || dataTransfer() })
  if (clientY !== undefined) Object.defineProperty(ev, 'clientY', { value: clientY })
  fireEvent(el, ev)
  return ev
}
function dataTransfer() {
  return { setData: vi.fn(), getData: vi.fn(), setDragImage: vi.fn(), effectAllowed: 'all', dropEffect: 'none', types: ['text/plain'] }
}
/** Hedefin dikey kutusu: üst 200, yükseklik 400 → orta çizgi 400. */
function boxAt(el) {
  el.getBoundingClientRect = () => ({ top: 200, bottom: 600, height: 400, left: 0, right: 600, width: 600, x: 0, y: 200 })
}

async function openEditor() {
  const view = render(<TechErrorReportsPage />)
  await screen.findByText('Rapor başlığı ve dili')
  await waitFor(() => expect(card('summary')).not.toBeNull())
  return view
}

beforeEach(() => {
  vi.clearAllMocks()
  window.history.replaceState({}, '', '/?tab=channelreports&te_view=channel&te_ch=10&te_tab=template')
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  openAllSections()
  te().reports.mockImplementation(async (id) => ({ success: true, data: { channel: channel(Number(id), 'Mobil'), reports: [],
    default_period: { year: 2026, month: 9 } } }))
  te().template.mockImplementation(async (id) => templateResponse(channel(Number(id), 'Mobil')))
  te().saveTemplate.mockImplementation(async (id, tpl) => ({ success: true, data: { template: tpl, version: 4 } }))
})

describe('şablon düzenleyici — saf yardımcılar', () => {
  it('kenara yaklaşınca kaydırma adımı: üstte eksi, altta artı, ortada 0, en çok 24 piksel', () => {
    expect(autoScrollStep(400, 0, 800)).toBe(0)
    expect(autoScrollStep(AUTO_SCROLL_EDGE_PX, 0, 800)).toBe(0)
    expect(autoScrollStep(40, 0, 800)).toBe(-10)
    expect(autoScrollStep(780, 0, 800)).toBe(15)
    expect(autoScrollStep(-500, 0, 800)).toBe(-24)
    expect(autoScrollStep(5000, 0, 800)).toBe(24)
    expect(autoScrollStep(Number.NaN, 0, 800)).toBe(0)
  })

  it('kayan kap bulunamazsa pencere', () => {
    const el = document.createElement('div')
    document.body.appendChild(el)
    expect(scrollParent(el)).toBe(window)
    expect(scrollParent(null)).toBe(window)
    el.remove()
  })
})

describe('şablon düzenleyici — klavyeyle sıralama', () => {
  it('Boşluk ile seç → ↑ ile taşı → Enter ile bırak; her adım duyurulur, kaydedince yeni sıra gider', async () => {
    await openEditor()
    expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    const h = handle('section:charts')
    expect(h).toHaveAttribute('aria-label', 'Sürükleyerek ya da klavyeyle taşı: Grafikler')
    expect(h).toHaveAttribute('aria-pressed', 'false')
    expect(h).toHaveAttribute('draggable', 'true')
    // Tutamak yardım metnine bağlı (ekran okuyucu kullanımı duyar)
    const help = document.getElementById(h.getAttribute('aria-describedby'))
    expect(help.textContent).toMatch(/Boşluk ya da Enter ile seçin/)

    h.focus()
    press(h, ' ')
    expect(live()).toBe('“Grafikler” taşınmak üzere seçildi (4/4). Yukarı ve aşağı oklarıyla taşıyın, Boşluk ya da Enter ile bırakın, Escape ile vazgeçin.')
    await waitFor(() => expect(handle('section:charts')).toHaveAttribute('aria-pressed', 'true'))
    expect(item('section:charts')).toHaveAttribute('data-reorder-state', 'picked')

    press(handle('section:charts'), 'ArrowUp')
    await waitFor(() => expect(order()).toEqual(['summary', 'issues', 'charts', 'trend-note']))
    expect(live()).toBe('“Grafikler” bölümü 3. sıraya taşındı (4 bölüm).')

    press(handle('section:charts'), 'Enter')
    expect(live()).toBe('“Grafikler” yerine bırakıldı.')
    await waitFor(() => expect(handle('section:charts')).toHaveAttribute('aria-pressed', 'false'))

    const save = document.querySelector('[data-slot="te-tpl-save"]')
    await waitFor(() => expect(save).not.toBeDisabled())
    fireEvent.click(save)
    await waitFor(() => expect(te().saveTemplate).toHaveBeenCalledTimes(1))
    const [, sent] = te().saveTemplate.mock.calls[0]
    expect(sent.sections.map((s) => s.id)).toEqual(['summary', 'issues', 'charts', 'trend-note'])
  })

  it('Escape seçimi iptal eder: taslak seçildiği andaki sıraya döner ve duyurulur', async () => {
    await openEditor()
    const h = handle('section:charts')
    h.focus()
    press(h, 'Enter')
    press(handle('section:charts'), 'ArrowUp')
    press(handle('section:charts'), 'ArrowUp')
    await waitFor(() => expect(order()).toEqual(['summary', 'charts', 'issues', 'trend-note']))
    press(handle('section:charts'), 'Escape')
    await waitFor(() => expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts']))
    expect(live()).toBe('Taşıma iptal edildi; “Grafikler” eski yerine döndü.')
    // Taslak eski hâline döndü → kaydedilecek değişiklik yok
    expect(document.querySelector('[data-slot="te-tpl-save"]')).toBeDisabled()
  })

  it('kenarda daha fazla taşınamaz: sıra değişmez, neden duyurulur; seçilmeden ok tuşu hiçbir şey yapmaz', async () => {
    await openEditor()
    const first = handle('section:summary')
    press(first, 'ArrowDown')   // seçili değil
    expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    expect(live()).toBe('')
    first.focus()
    press(first, ' ')
    press(handle('section:summary'), 'ArrowUp')
    expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    expect(live()).toMatch(/bu yönde daha fazla taşınamaz\.$/)
  })

  it('alan bölüm içinde, görsel yuvası kendi bölümünde klavyeyle taşınır; tek gösterge bölümünün sonundan öte gitmez', async () => {
    await openEditor()
    expect(fieldIds('summary')).toEqual(['error-rate', 'total-tx', 'sla-above'])
    const f = handle('fields:error-rate')
    expect(f).toHaveAttribute('aria-label', 'Sürükleyerek ya da klavyeyle taşı: Teknik hata oranı')
    f.focus()
    press(f, ' ')
    press(handle('fields:error-rate'), 'ArrowDown')
    await waitFor(() => expect(fieldIds('summary')).toEqual(['total-tx', 'error-rate', 'sla-above']))
    expect(live()).toMatch(/^“Teknik hata oranı”, “Mobil Kanalı — .+ Özeti” bölümünde 2\. sıraya taşındı \(3 öğe\)\.$/)
    press(handle('fields:error-rate'), 'ArrowDown')
    await waitFor(() => expect(fieldIds('summary')).toEqual(['total-tx', 'sla-above', 'error-rate']))
    press(handle('fields:error-rate'), 'ArrowDown')
    expect(fieldIds('summary')).toEqual(['total-tx', 'sla-above', 'error-rate'])
    expect(live()).toBe('“Teknik hata oranı” bu yönde daha fazla taşınamaz.')
    press(handle('fields:error-rate'), ' ')

    const s = handle('slots:daily-errors')
    s.focus()
    press(s, 'Enter')
    press(handle('slots:daily-errors'), 'ArrowUp')
    await waitFor(() => expect(slotIds('charts')).toEqual(['monthly-tx', 'daily-errors', 'tech-errors']))
  })

  it('fareyle tıklama seçimi değiştirmez (yalnız odaklar); ekran okuyucu etkinleştirmesi (detail 0) seçer', async () => {
    await openEditor()
    const h = handle('section:issues')
    fireEvent.click(h, { detail: 1 })
    expect(h).toHaveAttribute('aria-pressed', 'false')
    expect(live()).toBe('')
    fireEvent.click(h, { detail: 0 })
    await waitFor(() => expect(handle('section:issues')).toHaveAttribute('aria-pressed', 'true'))
    expect(live()).toMatch(/taşınmak üzere seçildi \(2\/4\)/)
  })
})

describe('şablon düzenleyici — fareyle sürükleme', () => {
  it('bölüm tutamaktan sürüklenir; hedefin üst yarısında "önüne" çizgisi, bırakınca yeni sıra ve duyuru', async () => {
    await openEditor()
    const dt = dataTransfer()
    drag('dragStart', handle('section:charts'), { dt })
    expect(dt.setData).toHaveBeenCalledWith('text/plain', 'section:charts')
    expect(dt.effectAllowed).toBe('move')
    await waitFor(() => expect(item('section:charts')).toHaveAttribute('data-reorder-state', 'dragging'))

    const target = item('section:summary')
    boxAt(target)
    const over = drag('dragOver', target, { clientY: 300, dt })
    expect(over.defaultPrevented).toBe(true)
    await waitFor(() => expect(target.querySelector('[data-slot="te-tpl-drop-indicator"]')).toHaveAttribute('data-position', 'before'))

    drag('drop', target, { clientY: 300, dt })
    await waitFor(() => expect(order()).toEqual(['charts', 'summary', 'issues', 'trend-note']))
    expect(live()).toBe('“Grafikler” bölümü 1. sıraya taşındı (4 bölüm).')
    expect(document.querySelector('[data-slot="te-tpl-drop-indicator"]')).toBeNull()
    expect(document.querySelector('[data-reorder-state]')).toBeNull()
    expect(document.querySelector('[data-slot="te-tpl-save"]')).not.toBeDisabled()
  })

  it('hedefin alt yarısı "arkasına": alan aynı bölümde sona taşınır', async () => {
    await openEditor()
    const dt = dataTransfer()
    drag('dragStart', handle('fields:error-rate'), { dt })
    const target = item('fields:sla-above')
    boxAt(target)
    drag('dragOver', target, { clientY: 500, dt })
    await waitFor(() => expect(target.querySelector('[data-slot="te-tpl-drop-indicator"]')).toHaveAttribute('data-position', 'after'))
    drag('drop', target, { clientY: 500, dt })
    await waitFor(() => expect(fieldIds('summary')).toEqual(['total-tx', 'sla-above', 'error-rate']))
  })

  it('farklı türe bırakılamaz: alan bir görsel yuvasının ya da bölüm kartının üstünde kabul edilmez, taslak değişmez', async () => {
    await openEditor()
    const dt = dataTransfer()
    drag('dragStart', handle('fields:error-rate'), { dt })
    const slot = item('slots:monthly-tx')
    boxAt(slot)
    const over = drag('dragOver', slot, { clientY: 300, dt })
    expect(over.defaultPrevented).toBe(false)
    expect(slot.querySelector('[data-slot="te-tpl-drop-indicator"]')).toBeNull()
    drag('drop', slot, { clientY: 300, dt })
    const sec = item('section:issues')
    boxAt(sec)
    expect(drag('dragOver', sec, { clientY: 300, dt }).defaultPrevented).toBe(false)
    drag('dragEnd', handle('fields:error-rate'), { dt })
    expect(fieldIds('summary')).toEqual(['error-rate', 'total-tx', 'sla-above'])
    expect(slotIds('charts')).toEqual(['monthly-tx', 'tech-errors', 'daily-errors'])
    expect(document.querySelector('[data-slot="te-tpl-save"]')).toBeDisabled()
  })

  it('kendi üstüne bırakmak sırayı değiştirmez; sürükleme bitince durum temizlenir', async () => {
    await openEditor()
    const dt = dataTransfer()
    drag('dragStart', handle('section:issues'), { dt })
    const own = item('section:issues')
    boxAt(own)
    drag('dragOver', own, { clientY: 300, dt })
    expect(own.querySelector('[data-slot="te-tpl-drop-indicator"]')).toBeNull()
    drag('drop', own, { clientY: 300, dt })
    expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    await waitFor(() => expect(document.querySelector('[data-reorder-state]')).toBeNull())
  })

  it('sürüklerken pencere kenarına yaklaşınca sayfa kayar; bırakınca dinleyici kalkar', async () => {
    await openEditor()
    const scrollBy = vi.fn()
    const old = window.scrollBy
    window.scrollBy = scrollBy
    try {
      const dt = dataTransfer()
      drag('dragStart', handle('section:charts'), { dt })
      drag('dragOver', document.body, { clientY: 10, dt })
      expect(scrollBy).toHaveBeenCalledTimes(1)
      expect(scrollBy.mock.calls[0][1]).toBeLessThan(0)
      drag('dragOver', document.body, { clientY: 400, dt })
      expect(scrollBy).toHaveBeenCalledTimes(1)
      drag('dragEnd', handle('section:charts'), { dt })
      drag('dragOver', document.body, { clientY: 10, dt })
      expect(scrollBy).toHaveBeenCalledTimes(1)
    } finally {
      window.scrollBy = old
    }
  })
})

describe('şablon düzenleyici — kopyalama', () => {
  it('bölüm kopyası hemen arkasına, YENİ kimlik ve " (kopya)" ekiyle eklenir; duyurulur, kaydedilene kadar taslak', async () => {
    await openEditor()
    const menu = within(card('trend-note')).getByRole('button', { name: 'Grafikler hakkında — İşlemler' })
    pressMenuTrigger(menu)
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Kopyasını oluştur' }))
    await waitFor(() => expect(order()).toHaveLength(5))
    const ids = order()
    expect(ids.slice(0, 3)).toEqual(['summary', 'issues', 'trend-note'])
    expect(ids[4]).toBe('charts')
    const copyId = ids[3]
    expect(copyId).not.toBe('trend-note')
    expect(within(card(copyId)).getByRole('textbox', { name: 'Bölüm başlığı' })).toHaveValue('Grafikler hakkında (kopya)')
    expect((await screen.findAllByText(/^“Grafikler hakkında” kopyalandı; kopya hemen arkasına eklendi/)).length).toBeGreaterThan(0)
    expect(live()).toBe('“Grafikler hakkında” kopyalandı; kopya hemen arkasına eklendi. Kaydedene kadar hiçbir şey değişmez.')
    expect(card(copyId)).toHaveAttribute('data-open', 'true')

    fireEvent.click(document.querySelector('[data-slot="te-tpl-save"]'))
    await waitFor(() => expect(te().saveTemplate).toHaveBeenCalledTimes(1))
    const [, sent] = te().saveTemplate.mock.calls[0]
    const copy = sent.sections[3]
    expect(copy).toMatchObject({ kind: 'text', title: 'Grafikler hakkında (kopya)', text: TEMPLATE.sections[2].text })
    expect(new Set(sent.sections.map((s) => s.id)).size).toBe(5)
  })

  it('alan kopyası alanın hemen arkasına yeni kimlikle; görsel yuvası kopyası da aynı', async () => {
    await openEditor()
    const field = item('fields:total-tx')
    pressMenuTrigger(within(field).getByRole('button', { name: 'Toplam işlem adedi — İşlemler' }))
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Kopyasını oluştur' }))
    await waitFor(() => expect(fieldIds('summary')).toHaveLength(4))
    const ids = fieldIds('summary')
    expect(ids[0]).toBe('error-rate')
    expect(ids[1]).toBe('total-tx')
    expect(ids[3]).toBe('sla-above')
    expect(ids[2]).not.toBe('total-tx')
    expect(within(item(`fields:${ids[2]}`)).getAllByDisplayValue('Toplam işlem adedi (kopya)').length).toBeGreaterThan(0)

    const slot = item('slots:daily-errors')
    pressMenuTrigger(within(slot).getByRole('button', { name: /Teknik Hata \(Günlük\) — İşlemler$/ }))
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Kopyasını oluştur' }))
    await waitFor(() => expect(slotIds('charts')).toHaveLength(4))
    expect(slotIds('charts').slice(0, 3)).toEqual(['monthly-tx', 'tech-errors', 'daily-errors'])
  })

  it('sınır doluysa kopya eklenmez, neden açıkça söylenir; başka kanaldan bölüm al düğmesi de kapalı', async () => {
    const full = { ...TEMPLATE, sections: Array.from({ length: 20 }, (_, i) => ({ id: `t${i}`, kind: 'text', title: `Metin ${i + 1}`, text: 'x' })) }
    te().template.mockImplementation(async (id) => ({ success: true, data: { channel: channel(Number(id), 'Mobil'), template: full, version: 3 } }))
    render(<TechErrorReportsPage />)
    await screen.findByText('Rapor başlığı ve dili')
    await waitFor(() => expect(card('t0')).not.toBeNull())
    expect(document.querySelector('[data-slot="te-tpl-import-section"]')).toBeDisabled()
    pressMenuTrigger(within(card('t0')).getByRole('button', { name: 'Metin 1 — İşlemler' }))
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Kopyasını oluştur' }))
    expect(await screen.findByText('Eklenemedi: şablonda en çok 20 bölüm olabilir. Önce kullanılmayan bir bölümü kaldırın.')).toBeInTheDocument()
    expect(order()).toHaveLength(20)
    expect(document.querySelector('[data-slot="te-tpl-save"]')).toBeDisabled()
  })
})

describe('şablon düzenleyici — salt okuyan', () => {
  it('düzenleyemeyen kullanıcıda tutamak, kopya menüsü, duyuru alanı ve bölüm al düğmesi yok', async () => {
    te().template.mockImplementation(async (id) => templateResponse(channel(Number(id), 'Mobil', { can_edit: false })))
    await openEditor()
    expect(document.querySelector('[data-slot="te-tpl-drag"]')).toBeNull()
    expect(document.querySelector('[data-slot="te-tpl-dup"]')).toBeNull()
    expect(document.querySelector('[data-slot="te-tpl-reorder-live"]')).toBeNull()
    expect(document.querySelector('[data-slot="te-tpl-import-section"]')).toBeNull()
    expect(document.querySelector('[data-reorder-item]')).toBeNull()
    // Form önizlemesi salt okuyana da açık
    expect(document.querySelector('[data-slot="te-tpl-form-preview"]')).not.toBeNull()
  })
})
