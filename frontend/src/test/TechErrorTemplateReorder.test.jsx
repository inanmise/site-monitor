import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { channel, templateResponse, TEMPLATE, openAllSections } from './helpers/techErrorFixtures.js'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

// Şablon düzenleyici (paket D, 2026-12-25): bölüm, alan, görsel yuvası, renkli kutucuk, özet cümlesi, tablo sütunu ve satırı
// tutamaktan BASILI TUTUP SÜRÜKLEYEREK (pointer olayları — fare, dokunmatik, kalem) ya da klavyeyle (tutamakta Boşluk / Enter
// seç → ↑ / ↓ taşı → Boşluk / Enter bırak, Escape vazgeç) sıralanır, her adım `aria-live` ile duyurulur; sürükleme yalnız kendi
// listesine bırakır. Alan / bölüm / yuva kopyası hemen arkaya YENİ kimlikle eklenir. Yalnız taslak değişir.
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
import {
  autoScrollStep, scrollParent, dropPosition, reorderTargetAt, AUTO_SCROLL_EDGE_PX, DRAG_THRESHOLD_PX,
} from '../components/techerror/TemplateReorder.jsx'

const te = () => api.techErrors

const card = (id) => document.querySelector(`[data-slot="te-tpl-section"][data-section="${id}"]`)
const order = () => [...document.querySelectorAll('[data-slot="te-tpl-section"]')].map((el) => el.getAttribute('data-section'))
const handle = (key) => document.querySelector(`[data-reorder-handle="${key}"]`)
const item = (key) => document.querySelector(`[data-reorder-item="${key}"]`)
const live = () => document.querySelector('[data-slot="te-tpl-reorder-live"]')?.textContent.replace(/\u200b/g, '') || ''
const fieldIds = (sectionId) => [...card(sectionId).querySelectorAll('[data-slot="te-tpl-field"]')]
  .map((el) => el.getAttribute('data-field').replace(/^field:/, ''))
const slotIds = (sectionId) => [...card(sectionId).querySelectorAll('[data-slot="te-tpl-slot"]')]
  .map((el) => el.getAttribute('data-field').replace(/^slot:/, ''))
const tileIds = () => [...document.querySelectorAll('[data-slot="te-tpl-tile"]')].map((el) => el.getAttribute('data-tile'))
const lineIds = () => [...document.querySelectorAll('[data-slot="te-tpl-line"]')].map((el) => el.getAttribute('data-line-id'))
const colIds = () => [...document.querySelectorAll('[data-slot="te-tpl-column"]')].map((el) => el.getAttribute('data-item'))
const rowIds = () => [...document.querySelectorAll('[data-slot="te-tpl-row"]')].map((el) => el.getAttribute('data-item'))
const indicator = (el) => el.querySelector('[data-slot="te-tpl-drop-indicator"]')
const saveBtn = () => document.querySelector('[data-slot="te-tpl-save"]')
const press = (el, key) => fireEvent.keyDown(el, { key })

// ── Basılı tutup sürükleme yardımcıları (pointer olayları; jsdom'da elementFromPoint yok → saplanır) ─────────
const PTR = { pointerId: 1, isPrimary: true }
/** Tutamağa bas (sürükleme eşik aşılınca başlar). */
function down(el, { x = 10, y = 100, type = 'mouse' } = {}) {
  fireEvent.pointerDown(el, { ...PTR, pointerType: type, button: 0, buttons: 1, clientX: x, clientY: y })
}
/** İşaretçiyi taşı (pencere dinleyicisi). */
function moveTo(y, { x = 10, buttons = 1, type = 'mouse' } = {}) {
  fireEvent.pointerMove(window, { ...PTR, pointerType: type, buttons, clientX: x, clientY: y })
}
function up(y, { x = 10, type = 'mouse' } = {}) {
  fireEvent.pointerUp(window, { ...PTR, pointerType: type, button: 0, buttons: 0, clientX: x, clientY: y })
}
/** Noktanın altındaki öğe (jsdom yerleşim yapmaz). */
function pointAt(el) {
  document.elementFromPoint = vi.fn(() => el)
}
/** Hedefin dikey kutusu: üst 200, yükseklik 400 → orta çizgi 400 (300 = "önüne", 500 = "arkasına"). */
function boxAt(el) {
  el.getBoundingClientRect = () => ({ top: 200, bottom: 600, height: 400, left: 0, right: 600, width: 600, x: 0, y: 200 })
}
/** Tutamaktan hedefe sürükle ve bırak (`y` 300 önüne, 500 arkasına). Bırakmadan önceki çizgi konumunu döndürür. */
async function dragDrop(handleEl, target, { y = 300, point = target, type = 'mouse' } = {}) {
  boxAt(target)
  pointAt(point)
  down(handleEl, { type })
  moveTo(y, { type })
  await waitFor(() => expect(indicator(target)).not.toBeNull())
  const position = indicator(target).getAttribute('data-position')
  up(y, { type })
  return position
}

/** Özet (cümle + kutucuk) ve tablo (sütun + satır) içeren şablon. */
const LIST_TEMPLATE = {
  ...TEMPLATE,
  sections: [
    { id: 'exec', kind: 'summary', title: 'Yönetici Özeti', tiles: ['error-rate', 'total-tx'], lines: [
      '{kanal} Kanalı {ay} {yil} teknik hata oranı {f:error-rate} olarak gerçekleşmiştir.',
      'Toplam işlem adedi {f:total-tx} olarak gerçekleşmiştir.',
    ] },
    TEMPLATE.sections[0],
    TEMPLATE.sections[1],
    { id: 'sla', kind: 'table', title: 'SLA Erişilebilirlik Tablosu', columns: [
      { id: 'functions', label: 'Fonksiyon adedi', type: 'number' },
      { id: 'availability', label: 'Erişilebilirlik', type: 'percent' },
      { id: 'note', label: 'Not', type: 'text' },
    ], rows: [
      { id: 'total', label: '{kanal} Kanalı Toplam', group: true },
      { id: 'critical', label: 'SLA dahil ve kritik' },
    ] },
  ],
}
const useListTemplate = (extra = {}) => te().template.mockImplementation(async (id) => ({
  success: true, data: { channel: channel(Number(id), 'Mobil', extra), template: LIST_TEMPLATE, version: 3 },
}))

async function openEditor(first = 'summary') {
  const view = render(<TechErrorReportsPage />)
  await screen.findByText('Rapor başlığı ve dili')
  await waitFor(() => expect(card(first)).not.toBeNull())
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

afterEach(() => {
  delete document.elementFromPoint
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

  it('bırakma konumu hedefin dikey ortasına göre; ölçü yoksa "arkasına"', () => {
    const r = { top: 200, height: 400 }
    expect(dropPosition(399, r)).toBe('before')
    expect(dropPosition(400, r)).toBe('after')
    expect(dropPosition(300, null)).toBe('after')
    expect(dropPosition(Number.NaN, r)).toBe('after')
  })

  it('hedef aynı gruptan: iç içe öğede başka gruptaysa dıştakine yürünür; elementFromPoint yoksa null', () => {
    expect(reorderTargetAt(10, 10, 'section')).toBeNull()
    const outer = document.createElement('div')
    outer.setAttribute('data-reorder-item', 'section:a')
    outer.setAttribute('data-reorder-group', 'section')
    outer.setAttribute('data-reorder-id', 'a')
    const inner = document.createElement('div')
    inner.setAttribute('data-reorder-item', 'fields:x')
    inner.setAttribute('data-reorder-group', 'fields')
    inner.setAttribute('data-reorder-id', 'x')
    const leaf = document.createElement('span')
    inner.appendChild(leaf)
    outer.appendChild(inner)
    document.body.appendChild(outer)
    pointAt(leaf)
    expect(reorderTargetAt(10, 10, 'fields')).toMatchObject({ id: 'x' })
    expect(reorderTargetAt(10, 10, 'section')).toMatchObject({ id: 'a' })
    expect(reorderTargetAt(10, 10, 'slots')).toBeNull()
    expect(reorderTargetAt(Number.NaN, 10, 'fields')).toBeNull()
    outer.remove()
  })
})

describe('şablon düzenleyici — klavyeyle sıralama', () => {
  it('Boşluk ile seç → ↑ ile taşı → Enter ile bırak; her adım duyurulur, kaydedince yeni sıra gider', async () => {
    await openEditor()
    expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    const h = handle('section:charts')
    expect(h).toHaveAttribute('aria-label', 'Sürükleyerek ya da klavyeyle taşı: Grafikler')
    expect(h).toHaveAttribute('aria-pressed', 'false')
    // Yerel HTML5 sürükleme yok (Firefox / dokunmatikte çalışmıyordu): pointer olayları
    expect(h).not.toHaveAttribute('draggable')
    // Tutamak dokunmatikte de görünür ve 40 px; sayfa tutamaktan kaydırılmaz
    expect(h.className).toContain('pointer-coarse:size-10')
    expect(h.className).toContain('touch-none')
    expect(h.className).not.toContain('pointer-coarse:hidden')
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

    const save = saveBtn()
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
    expect(saveBtn()).toBeDisabled()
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

describe('şablon düzenleyici — basılı tutup sürükleme', () => {
  it('bölüm tutamaktan sürüklenir; hedefin üst yarısında "önüne" çizgisi, bırakınca yeni sıra ve duyuru', async () => {
    await openEditor()
    const target = item('section:summary')
    boxAt(target)
    // Noktanın altındaki öğe hedef kartın İÇİNDE (iç içe öğe): en yakın bölüm hedefine yürünür
    pointAt(within(card('summary')).getAllByRole('textbox')[0])
    down(handle('section:charts'))
    moveTo(300)
    await waitFor(() => expect(item('section:charts')).toHaveAttribute('data-reorder-state', 'dragging'))
    await waitFor(() => expect(indicator(target)).toHaveAttribute('data-position', 'before'))
    expect(document.body.style.userSelect).toBe('none')

    up(300)
    await waitFor(() => expect(order()).toEqual(['charts', 'summary', 'issues', 'trend-note']))
    expect(live()).toBe('“Grafikler” bölümü 1. sıraya taşındı (4 bölüm).')
    expect(document.querySelector('[data-slot="te-tpl-drop-indicator"]')).toBeNull()
    expect(document.querySelector('[data-reorder-state]')).toBeNull()
    expect(document.body.style.userSelect).toBe('')
    expect(saveBtn()).not.toBeDisabled()
  })

  it('hedefin alt yarısı "arkasına": alan aynı bölümde sona taşınır (dokunmatik işaretçiyle de)', async () => {
    await openEditor()
    const position = await dragDrop(handle('fields:error-rate'), item('fields:sla-above'), { y: 500, type: 'touch' })
    expect(position).toBe('after')
    await waitFor(() => expect(fieldIds('summary')).toEqual(['total-tx', 'sla-above', 'error-rate']))
    expect(live()).toMatch(/^“Teknik hata oranı”, “.+” bölümünde 3\. sıraya taşındı \(3 öğe\)\.$/)
  })

  it(`eşiğin (${DRAG_THRESHOLD_PX} px) altındaki dokunma / tıklama sürükleme değildir: sıra, durum ve duyuru değişmez`, async () => {
    await openEditor()
    const target = item('section:summary')
    boxAt(target)
    pointAt(target)
    down(handle('section:charts'), { y: 100 })
    moveTo(103)
    up(103)
    expect(document.querySelector('[data-reorder-state]')).toBeNull()
    expect(document.querySelector('[data-slot="te-tpl-drop-indicator"]')).toBeNull()
    expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    expect(live()).toBe('')
    // Dinleyiciler kalktı: sonraki hareket sürükleme başlatmaz
    moveTo(300)
    expect(document.querySelector('[data-reorder-state]')).toBeNull()
    expect(saveBtn()).toBeDisabled()
  })

  it('pointercancel, Escape, pencere odak kaybı ve pencere dışında bırakılan fare tuşu sürüklemeyi değişiklik yapmadan bitirir', async () => {
    await openEditor()
    const target = item('section:summary')
    boxAt(target)
    pointAt(target)
    const start = async () => {
      down(handle('section:charts'))
      moveTo(300)
      await waitFor(() => expect(item('section:charts')).toHaveAttribute('data-reorder-state', 'dragging'))
    }
    const expectCancelled = async () => {
      await waitFor(() => expect(document.querySelector('[data-reorder-state]')).toBeNull())
      expect(live()).toBe('Taşıma iptal edildi; “Grafikler” eski yerine döndü.')
      expect(document.querySelector('[data-slot="te-tpl-drop-indicator"]')).toBeNull()
      up(300)   // sonradan gelen bırakma hiçbir şey yapmaz
      expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    }

    await start()
    fireEvent.pointerCancel(window, { ...PTR, pointerType: 'touch' })
    await expectCancelled()

    await start()
    fireEvent.keyDown(document.body, { key: 'Escape' })
    await expectCancelled()

    await start()
    fireEvent.blur(window)
    await expectCancelled()

    await start()
    moveTo(320, { buttons: 0 })
    await expectCancelled()
    expect(saveBtn()).toBeDisabled()
  })

  it('başka listeye bırakılamaz: alan görsel yuvasının ya da bölüm kartının, sütun satırın üstünde kabul edilmez', async () => {
    await openEditor()
    const slot = item('slots:monthly-tx')
    boxAt(slot)
    pointAt(slot)
    down(handle('fields:error-rate'))
    moveTo(300)
    await waitFor(() => expect(item('fields:error-rate')).toHaveAttribute('data-reorder-state', 'dragging'))
    expect(indicator(slot)).toBeNull()
    // Bölüm kartının başlığı da alan için hedef değil
    pointAt(card('issues'))
    moveTo(320)
    expect(document.querySelector('[data-slot="te-tpl-drop-indicator"]')).toBeNull()
    up(320)
    await waitFor(() => expect(document.querySelector('[data-reorder-state]')).toBeNull())
    expect(live()).toBe('Taşıma iptal edildi; “Teknik hata oranı” eski yerine döndü.')
    expect(fieldIds('summary')).toEqual(['error-rate', 'total-tx', 'sla-above'])
    expect(slotIds('charts')).toEqual(['monthly-tx', 'tech-errors', 'daily-errors'])
    expect(saveBtn()).toBeDisabled()
  })

  it('kendi üstüne bırakmak sırayı değiştirmez; sürükleme bitince durum temizlenir', async () => {
    await openEditor()
    const own = item('section:issues')
    boxAt(own)
    pointAt(own)
    down(handle('section:issues'))
    moveTo(300)
    await waitFor(() => expect(own).toHaveAttribute('data-reorder-state', 'dragging'))
    expect(indicator(own)).toBeNull()
    up(300)
    expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    await waitFor(() => expect(document.querySelector('[data-reorder-state]')).toBeNull())
  })

  it('sürüklerken pencere kenarına yaklaşınca sayfa kayar; ortada ve bırakınca kayma durur', async () => {
    await openEditor()
    const scrollBy = vi.fn()
    const old = window.scrollBy
    window.scrollBy = scrollBy
    try {
      pointAt(document.body)
      down(handle('section:charts'))
      moveTo(10)
      await waitFor(() => expect(scrollBy).toHaveBeenCalled())
      expect(scrollBy.mock.calls[0][1]).toBeLessThan(0)
      moveTo(400)
      await new Promise((r) => setTimeout(r, 50))
      const n = scrollBy.mock.calls.length
      await new Promise((r) => setTimeout(r, 60))
      expect(scrollBy.mock.calls.length).toBe(n)
      moveTo(10)
      await waitFor(() => expect(scrollBy.mock.calls.length).toBeGreaterThan(n))
      up(10)
      const m = scrollBy.mock.calls.length
      await new Promise((r) => setTimeout(r, 80))
      expect(scrollBy.mock.calls.length).toBe(m)
      expect(order()).toEqual(['summary', 'issues', 'trend-note', 'charts'])
    } finally {
      window.scrollBy = old
    }
  })

  it('kayıt başlarsa (düzenleyici kilitlenir) sürükleme iptal edilir; sonradan bırakmak kaydedilen taslağı değiştirmez', async () => {
    let finish
    te().saveTemplate.mockImplementation((id, tpl) => new Promise((res) => {
      finish = () => res({ success: true, data: { template: tpl, version: 4 } })
    }))
    await openEditor()
    const h = handle('section:charts')
    h.focus()
    press(h, ' ')
    press(handle('section:charts'), 'ArrowUp')
    press(handle('section:charts'), 'Enter')
    await waitFor(() => expect(order()).toEqual(['summary', 'issues', 'charts', 'trend-note']))
    const target = item('section:summary')
    boxAt(target)
    pointAt(target)
    down(handle('section:trend-note'))
    moveTo(300)
    await waitFor(() => expect(indicator(target)).not.toBeNull())
    fireEvent.click(saveBtn())
    await waitFor(() => expect(document.querySelector('[data-reorder-state]')).toBeNull())
    expect(live()).toBe('Taşıma iptal edildi; “Grafikler hakkında” eski yerine döndü.')
    up(300)
    expect(order()).toEqual(['summary', 'issues', 'charts', 'trend-note'])
    expect(te().saveTemplate).toHaveBeenCalledTimes(1)
    expect(te().saveTemplate.mock.calls[0][1].sections.map((s) => s.id)).toEqual(['summary', 'issues', 'charts', 'trend-note'])
    finish()
    await waitFor(() => expect(handle('section:summary')).not.toBeDisabled())
    expect(order()).toEqual(['summary', 'issues', 'charts', 'trend-note'])
  })
})

describe('şablon düzenleyici — kutucuk, özet cümlesi, tablo sütunu ve satırı', () => {
  beforeEach(() => useListTemplate())

  it('renkli kutucuk sürüklenir ve klavyeyle taşınır; Escape seçim anındaki sıraya döner', async () => {
    await openEditor('exec')
    expect(tileIds()).toEqual(['error-rate', 'total-tx'])
    const h = handle('tiles:exec:total-tx')
    expect(h).toHaveAttribute('aria-label', 'Sürükleyerek ya da klavyeyle taşı: Toplam işlem adedi')
    // ↑ ↓ düğmeleri yerinde
    expect(within(item('tiles:exec:total-tx')).getByRole('button', { name: '“Toplam işlem adedi” yukarı taşı' })).toBeInTheDocument()

    const position = await dragDrop(h, item('tiles:exec:error-rate'), { y: 300 })
    expect(position).toBe('before')
    await waitFor(() => expect(tileIds()).toEqual(['total-tx', 'error-rate']))
    expect(live()).toBe('“Toplam işlem adedi”, “Renkli kutucuklar” listesinde 1. sıraya taşındı (2 öğe).')

    const k = handle('tiles:exec:total-tx')
    k.focus()
    press(k, ' ')
    expect(live()).toMatch(/^“Toplam işlem adedi” taşınmak üzere seçildi \(1\/2\)/)
    press(handle('tiles:exec:total-tx'), 'ArrowDown')
    await waitFor(() => expect(tileIds()).toEqual(['error-rate', 'total-tx']))
    expect(live()).toBe('“Toplam işlem adedi”, “Renkli kutucuklar” listesinde 2. sıraya taşındı (2 öğe).')
    press(handle('tiles:exec:total-tx'), 'ArrowDown')
    expect(live()).toBe('“Toplam işlem adedi” bu yönde daha fazla taşınamaz.')
    press(handle('tiles:exec:total-tx'), 'Escape')
    await waitFor(() => expect(tileIds()).toEqual(['total-tx', 'error-rate']))
    expect(live()).toBe('Taşıma iptal edildi; “Toplam işlem adedi” eski yerine döndü.')

    fireEvent.click(saveBtn())
    await waitFor(() => expect(te().saveTemplate).toHaveBeenCalledTimes(1))
    expect(te().saveTemplate.mock.calls[0][1].sections[0].tiles).toEqual(['total-tx', 'error-rate'])
  })

  it('özet cümlesi sürüklenir: cümle kimlikleri cümleyle birlikte taşınır (etiket, metin ve kayıt aynı sırada)', async () => {
    await openEditor('exec')
    const [l1, l2] = lineIds()
    const [first, second] = LIST_TEMPLATE.sections[0].lines
    const h = handle(`lines:exec:${l2}`)
    expect(h).toHaveAttribute('aria-label', 'Sürükleyerek ya da klavyeyle taşı: 2. cümle')
    await dragDrop(h, item(`lines:exec:${l1}`), { y: 300, type: 'touch' })
    await waitFor(() => expect(lineIds()).toEqual([l2, l1]))
    expect(live()).toBe('“2. cümle”, “Özet cümleleri” listesinde 1. sıraya taşındı (2 öğe).')
    expect(screen.getByLabelText('1. cümle')).toHaveValue(second)
    expect(screen.getByLabelText('2. cümle')).toHaveValue(first)
    // Taşınan cümlenin tutamağı yeni sırasının adını taşır
    expect(handle(`lines:exec:${l2}`)).toHaveAttribute('aria-label', 'Sürükleyerek ya da klavyeyle taşı: 1. cümle')

    // Klavyeyle geri: kimlik ve metin yine birlikte
    const k = handle(`lines:exec:${l2}`)
    k.focus()
    press(k, ' ')
    press(handle(`lines:exec:${l2}`), 'ArrowDown')
    await waitFor(() => expect(lineIds()).toEqual([l1, l2]))
    expect(screen.getByLabelText('1. cümle')).toHaveValue(first)
    press(handle(`lines:exec:${l2}`), 'Enter')
    expect(live()).toBe('“1. cümle” yerine bırakıldı.')
    // Cümle metni değişince doğru cümle değişir (kimlik konuma değil cümleye bağlı)
    fireEvent.change(screen.getByLabelText('2. cümle'), { target: { value: 'Yeni ikinci cümle' } })
    expect(screen.getByLabelText('1. cümle')).toHaveValue(first)
    fireEvent.click(saveBtn())
    await waitFor(() => expect(te().saveTemplate).toHaveBeenCalledTimes(1))
    expect(te().saveTemplate.mock.calls[0][1].sections[0].lines).toEqual([first, 'Yeni ikinci cümle'])
  })

  it('tablo sütunu fareyle, satırı klavyeyle taşınır; sütun satır listesine bırakılamaz', async () => {
    await openEditor('exec')
    expect(colIds()).toEqual(['functions', 'availability', 'note'])
    expect(rowIds()).toEqual(['total', 'critical'])

    const position = await dragDrop(handle('cols:sla:availability'), item('cols:sla:note'), { y: 500 })
    expect(position).toBe('after')
    await waitFor(() => expect(colIds()).toEqual(['functions', 'note', 'availability']))
    expect(live()).toBe('“Erişilebilirlik”, “Sütunlar” listesinde 3. sıraya taşındı (3 öğe).')

    // Sütun satırın üstünde: hedef yok, iptal
    const row = item('rows:sla:total')
    boxAt(row)
    pointAt(row)
    down(handle('cols:sla:functions'))
    moveTo(300)
    await waitFor(() => expect(item('cols:sla:functions')).toHaveAttribute('data-reorder-state', 'dragging'))
    expect(indicator(row)).toBeNull()
    up(300)
    await waitFor(() => expect(document.querySelector('[data-reorder-state]')).toBeNull())
    expect(colIds()).toEqual(['functions', 'note', 'availability'])
    expect(rowIds()).toEqual(['total', 'critical'])

    const r = handle('rows:sla:critical')
    expect(r).toHaveAttribute('aria-label', 'Sürükleyerek ya da klavyeyle taşı: SLA dahil ve kritik')
    r.focus()
    press(r, 'Enter')
    press(handle('rows:sla:critical'), 'ArrowUp')
    await waitFor(() => expect(rowIds()).toEqual(['critical', 'total']))
    expect(live()).toBe('“SLA dahil ve kritik”, “Satırlar” listesinde 1. sıraya taşındı (2 öğe).')
    press(handle('rows:sla:critical'), 'Enter')

    fireEvent.click(saveBtn())
    await waitFor(() => expect(te().saveTemplate).toHaveBeenCalledTimes(1))
    const sent = te().saveTemplate.mock.calls[0][1].sections[3]
    expect(sent.columns.map((c) => c.id)).toEqual(['functions', 'note', 'availability'])
    expect(sent.rows.map((x) => x.id)).toEqual(['critical', 'total'])
  })

  it('sürüklenen kutucuk sürükleme sırasında listeden çıkarsa bırakma bir şey yapmaz, iptal duyurulur', async () => {
    await openEditor('exec')
    const target = item('tiles:exec:error-rate')
    boxAt(target)
    pointAt(target)
    down(handle('tiles:exec:total-tx'))
    moveTo(300)
    await waitFor(() => expect(indicator(target)).not.toBeNull())
    fireEvent.click(within(item('tiles:exec:total-tx')).getByRole('button', { name: '“Toplam işlem adedi” kutucuğunu kaldır' }))
    await waitFor(() => expect(tileIds()).toEqual(['error-rate']))
    up(300)
    await waitFor(() => expect(live()).toBe('Taşıma iptal edildi; “Toplam işlem adedi” eski yerine döndü.'))
    expect(tileIds()).toEqual(['error-rate'])
    expect(document.querySelector('[data-reorder-state]')).toBeNull()
    expect(document.querySelector('[data-slot="te-tpl-drop-indicator"]')).toBeNull()
  })

  it('salt okuyan: kutucuk, cümle, sütun ve satırda tutamak ve bırakma hedefi yok; ↑ ↓ de yok', async () => {
    useListTemplate({ can_edit: false })
    await openEditor('exec')
    expect(document.querySelectorAll('[data-slot="te-tpl-tile"]').length).toBe(2)
    expect(document.querySelector('[data-slot="te-tpl-drag"]')).toBeNull()
    expect(document.querySelector('[data-reorder-item]')).toBeNull()
    expect(document.querySelector('[data-slot="te-tpl-reorder-live"]')).toBeNull()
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

    fireEvent.click(saveBtn())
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
    expect(saveBtn()).toBeDisabled()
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
