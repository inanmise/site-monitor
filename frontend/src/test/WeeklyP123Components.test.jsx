import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useRef, useState } from 'react'
import { render, screen, fireEvent, waitFor, within, act } from './test-utils.jsx'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

// Haftalık rapor zenginleştirme paket 1 + 2 + 3 (2026-11-26) — bileşenler: görsel yapıştır / bırak / kalite / ekleme
// (MdField), görsele basınca büyük açılım, geçen haftanın notunu ekleme, öneri rozeti, alıcı önizlemesi, "Sistemden ekle",
// rapor görselleri paneli, bölüm araç satırı, yorum dizisindeki yeni sistem satırları.
const captured = { props: null }
vi.mock('../components/ui/mdEditor/LazyMdEditor.jsx', () => ({
  default: (props) => {
    captured.props = props
    return <textarea aria-label={props.textareaProps?.['aria-label'] || 'md'} value={props.value} onChange={(e) => props.onChange(e.target.value)} />
  },
}))
vi.mock('../components/ui/UserBadge.jsx', () => ({ default: ({ username }) => <span data-testid="ub">{username}</span> }))
vi.mock('../components/techerror/ImageLightbox.jsx', () => ({
  ImageLightbox: ({ open, label, onOpenChange }) => (open
    ? <div role="dialog" aria-label={`lightbox:${label}`}><button type="button" onClick={() => onOpenChange(false)}>kapat</button></div>
    : null),
}))
vi.mock('../api/client', async (importOriginal) => {
  const orig = await importOriginal()
  return {
    ...orig,
    api: {
      weeklyReports: {
        uploadImage: vi.fn(), recipients: vi.fn(), facts: vi.fn(), deleteImage: vi.fn(), comments: vi.fn(), addComment: vi.fn(),
      },
    },
  }
})
// Küçültme: seçilen kalitenin hedef baytına göre küçük dosya (kalite değişince boyut değişsin)
vi.mock('../utils/imageDownscale', () => ({
  downscaleImage: vi.fn(async (f, opts) => new File(['x'.repeat(Math.round((opts?.targetBytes || 1000) / 1024))], f.name, { type: f.type })),
}))

import { api } from '../api/client'
import { downscaleImage } from '../utils/imageDownscale'
import { MdField, MarkdownView } from '../components/weekly/WeeklyMdField.jsx'
import { PrevNoteToggle, SuggestBadge } from '../components/weekly/WeeklyListExtras.jsx'
import WeeklyRecipients from '../components/weekly/WeeklyRecipients.jsx'
import { WeeklyFactsButton } from '../components/weekly/WeeklyFactsDialog.jsx'
import WeeklyImagesPanel from '../components/weekly/WeeklyImagesPanel.jsx'
import WeeklySectionTools from '../components/weekly/WeeklySectionTools.jsx'
import WeeklyComments from '../components/weekly/WeeklyComments.jsx'
import { IMAGE_QUALITY } from '../components/weekly/weeklyImages.js'

const fmt = (s, a) => String(s).replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
/** Anahtarın TR ya da EN metni (tam eşleşme) — testler dil varsayılanına bağlı kalmaz. */
const L = (k, ...a) => new RegExp(`^(?:${esc(fmt(TR[k], a))}|${esc(fmt(EN[k], a))})$`)
/** Anahtarın TR ya da EN metni (içerir). */
const Lp = (k, ...a) => new RegExp(`(?:${esc(fmt(TR[k], a))}|${esc(fmt(EN[k], a))})`)
/** Bir anahtarın metnine AYNI dilden başka bir anahtarın metni gömülü (ör. 'Görseli büyüt: Adsız görsel'). */
const Lk = (k, argKey) => new RegExp(`^(?:${esc(fmt(TR[k], [TR[argKey]]))}|${esc(fmt(EN[k], [EN[argKey]]))})$`)

const png = (name = 'image.png', size = 3000) => new File(['x'.repeat(size)], name, { type: 'image/png' })
const slot = (s) => document.querySelector(`[data-slot="${s}"]`)

function Harness({ initial = '', editable = true, withRef = false, onUploaded }) {
  const [v, setV] = useState(initial)
  const ref = useRef(null)
  return (
    <>
      <MdField value={v} onChange={setV} editable={editable} reportId={42} label="Notlar"
        insertRef={withRef ? ref : undefined} onUploaded={onUploaded} />
      <output data-testid="v">{v}</output>
      {withRef && <button type="button" onClick={() => { window.__inserted = ref.current?.('| a | b |') }}>dışarıdan ekle</button>}
    </>
  )
}
const val = () => screen.getByTestId('v').textContent
const area = () => screen.getByRole('textbox', { name: 'Notlar' })
const insertBtn = (dlg) => within(dlg).getByRole('button', { name: L('wr.insertImage') })

beforeEach(() => {
  vi.clearAllMocks()
  captured.props = null
  window.__inserted = undefined
})

describe('MdField — P8 görsel yapıştır / sürükle-bırak', () => {
  it('panodaki adsız görsel: açıklama penceresi açılır, ad zaman damgalı olur, imlece eklenir; onUploaded meta', async () => {
    api.weeklyReports.uploadImage.mockResolvedValue({ success: true, data: { id: 9, caption: 'Pano' } })
    const onUploaded = vi.fn()
    render(<Harness initial="ön son" onUploaded={onUploaded} />)
    const ta = area()
    ta.setSelectionRange(3, 3)
    fireEvent.paste(ta, { clipboardData: { getData: () => '', files: [png('image.png')] } })
    const dlg = await screen.findByRole('dialog')
    await waitFor(() => expect(within(dlg).getByText(/^ekran-goruntusu-\d{8}-\d{6}\.png$/)).toBeInTheDocument())
    await waitFor(() => expect(insertBtn(dlg)).not.toBeDisabled())
    fireEvent.change(within(dlg).getByRole('textbox'), { target: { value: 'Pano' } })
    fireEvent.click(insertBtn(dlg))
    await waitFor(() => expect(val()).toContain('![Pano](/api/weekly-reports/images/9)'))
    expect(val().startsWith('ön ')).toBe(true)
    expect(val().endsWith('son')).toBe(true)
    expect(api.weeklyReports.uploadImage.mock.calls[0][1].name).toMatch(/^ekran-goruntusu-/)
    expect(onUploaded).toHaveBeenCalledWith(expect.objectContaining({ id: 9, caption: 'Pano', content_type: 'image/png' }))
  })

  it('panoda düz metin VARKEN görsel yok sayılır (Word metni görsele dönmez) — pencere açılmaz', () => {
    render(<Harness initial="" />)
    fireEvent.paste(area(), { clipboardData: { getData: (k) => (k === 'text/plain' ? 'Word metni' : ''), files: [png()] } })
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(downscaleImage).not.toHaveBeenCalled()
  })

  it('Excel hücre kopyası (tablo + PNG) tabloyu kazanır', async () => {
    render(<Harness initial="" />)
    fireEvent.paste(area(), { clipboardData: { getData: (k) => (k === 'text/plain' ? 'A\tB\n1\t2' : ''), files: [png()] } })
    expect(val()).toMatch(/\| A \| B \|/)
    expect(screen.queryByRole('dialog')).toBeNull()
  })

  it('iki dosya bırakılır: sıra "1 / 2", Bunu atla ikinciye geçer; Vazgeç hepsini bırakır', async () => {
    api.weeklyReports.uploadImage.mockResolvedValue({ success: true, data: { id: 5 } })
    render(<Harness initial="" />)
    const files = [png('bir.png'), png('iki.png')]
    fireEvent.dragOver(area(), { dataTransfer: { types: ['Files'], files } })
    expect(slot('wr-md-drop').dataset.drag).toBe('true')
    fireEvent.drop(area(), { dataTransfer: { types: ['Files'], files } })
    const dlg = await screen.findByRole('dialog')
    expect(slot('wr-md-drop').dataset.drag).toBeUndefined()
    await waitFor(() => expect(within(dlg).getByText('bir.png')).toBeInTheDocument())
    expect(slot('wr-img-queue').textContent).toMatch(L('wr.img.queuePos', 1, 2))
    fireEvent.click(within(dlg).getByRole('button', { name: L('wr.img.skip') }))
    await waitFor(() => expect(within(dlg).getByText('iki.png')).toBeInTheDocument())
    expect(slot('wr-img-queue').textContent).toMatch(L('wr.img.queuePos', 2, 2))
    expect(within(dlg).queryByRole('button', { name: L('wr.img.skip') })).toBeNull()   // sırada başka yok
    await waitFor(() => expect(insertBtn(dlg)).not.toBeDisabled())
    fireEvent.click(insertBtn(dlg))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(api.weeklyReports.uploadImage).toHaveBeenCalledTimes(1)
    expect(api.weeklyReports.uploadImage.mock.calls[0][1].name).toBe('iki.png')
  })

  it('iki görsel sırayla yüklenince ikincisi birincinin ARKASINA eklenir (aynı yere değil)', async () => {
    api.weeklyReports.uploadImage.mockResolvedValueOnce({ success: true, data: { id: 1 } }).mockResolvedValueOnce({ success: true, data: { id: 2 } })
    render(<Harness initial="A Z" />)
    const ta = area()
    ta.setSelectionRange(2, 2)
    fireEvent.drop(ta, { dataTransfer: { types: ['Files'], files: [png('a.png'), png('b.png')] } })
    let dlg = await screen.findByRole('dialog')
    await waitFor(() => expect(insertBtn(dlg)).not.toBeDisabled())
    fireEvent.click(insertBtn(dlg))
    await waitFor(() => expect(within(screen.getByRole('dialog')).getByText('b.png')).toBeInTheDocument())
    dlg = screen.getByRole('dialog')
    await waitFor(() => expect(insertBtn(dlg)).not.toBeDisabled())
    fireEvent.click(insertBtn(dlg))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    const v = val()
    expect(v.indexOf('images/1')).toBeGreaterThan(0)
    expect(v.indexOf('images/2')).toBeGreaterThan(v.indexOf('images/1'))
    expect(v.endsWith('Z')).toBe(true)
  })

  it('görsel olmayan bırakma: pencere yok, bilgi; 12 görsel: en çok 10 sıraya girer + bilgi', async () => {
    render(<Harness initial="" />)
    fireEvent.drop(area(), { dataTransfer: { types: ['Files'], files: [new File(['%PDF'], 'a.pdf', { type: 'application/pdf' })] } })
    expect(await screen.findByText(L('wr.img.dropNoImage'))).toBeInTheDocument()
    expect(screen.queryByRole('dialog')).toBeNull()
    const many = Array.from({ length: 12 }, (_, i) => png(`g${i}.png`))
    fireEvent.drop(area(), { dataTransfer: { types: ['Files'], files: many } })
    expect(await screen.findByText(L('wr.img.tooMany', 10, 2))).toBeInTheDocument()
    await screen.findByRole('dialog')
    expect(slot('wr-img-queue').textContent).toMatch(L('wr.img.queuePos', 1, 10))
  })

  it('metin sürüklemesi (Files yok) editörün işi: yakalanmaz', () => {
    render(<Harness initial="" />)
    fireEvent.dragOver(area(), { dataTransfer: { types: ['text/plain'] } })
    expect(slot('wr-md-drop').dataset.drag).toBeUndefined()
    fireEvent.drop(area(), { dataTransfer: { types: ['text/plain'], files: [] } })
    expect(screen.queryByRole('dialog')).toBeNull()
  })
})

describe('MdField — P9 kalite, P7/P15 dışarıdan ekleme', () => {
  it('varsayılan e-posta dostu; "Okunaklı" seçilince özgün dosya yeni hedefle yeniden küçültülür', async () => {
    render(<Harness initial="" />)
    fireEvent.change(document.querySelector('input[type="file"]'), { target: { files: [png('k.png', 400000)] } })
    const dlg = await screen.findByRole('dialog')
    await waitFor(() => expect(insertBtn(dlg)).not.toBeDisabled())
    expect(downscaleImage).toHaveBeenLastCalledWith(expect.any(File), IMAGE_QUALITY.mail)
    expect(slot('wr-img-upload').dataset.quality).toBe('mail')
    const radios = within(dlg).getAllByRole('radio')
    expect(radios).toHaveLength(2)
    fireEvent.click(within(dlg).getByRole('radio', { name: Lp('wr.img.quality.legible') }))
    await waitFor(() => expect(downscaleImage).toHaveBeenLastCalledWith(expect.any(File), IMAGE_QUALITY.legible))
    expect(downscaleImage.mock.calls.at(-1)[0].name).toBe('k.png')   // ÖZGÜN dosya yeniden küçültülür
    expect(slot('wr-img-upload').dataset.quality).toBe('legible')
  })

  it('insertRef: çağıran imlece Markdown ekler (caret); düzenlenemez alan bağ kurmaz', async () => {
    const { unmount } = render(<Harness initial="ab" withRef />)
    const ta = area()
    ta.setSelectionRange(1, 1)
    fireEvent.keyUp(ta)
    fireEvent.click(screen.getByRole('button', { name: 'dışarıdan ekle' }))
    expect(window.__inserted).toBe('caret')                         // imlece eklendi (L7: nereye eklendiğini söyler)
    expect(val()).toBe('a\n\n| a | b |\n\nb')
    unmount()
    render(<Harness initial="ab" withRef editable={false} />)
    fireEvent.click(screen.getByRole('button', { name: 'dışarıdan ekle' }))
    expect(window.__inserted).toBeUndefined()                         // bağ yok → çağrı yapılmaz
  })
})

describe('MarkdownView — P9 görsele basınca büyük açılım', () => {
  it('görsel bir düğmenin içinde; ad açıklamadan; basınca büyük görünüm, kapanır', async () => {
    render(<MarkdownView value={'![Aylık grafik](/api/weekly-reports/images/3)\n\n![](/api/weekly-reports/images/4)'} />)
    const btn = screen.getByRole('button', { name: L('wr.img.zoomOpen', 'Aylık grafik') })
    expect(btn.getAttribute('data-slot')).toBe('wr-md-image')
    expect(screen.getByRole('button', { name: Lk('wr.img.zoomOpen', 'wr.img.zoomUntitled') })).toBeInTheDocument()   // adsız görsel
    fireEvent.click(btn)
    expect(screen.getByRole('dialog', { name: 'lightbox:Aylık grafik' })).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'kapat' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  })
})

describe('PrevNoteToggle / SuggestBadge', () => {
  it('geçen haftanın notu Markdown çizilir; "Bu haftanın notuna ekle" çağrılır; boş not çizilmez', () => {
    const onInsert = vi.fn()
    const { rerender } = render(<PrevNoteToggle open onToggle={() => {}} note="**kalın** not" weekLabel="W47" onInsert={onInsert} />)
    expect(screen.getByText('kalın').tagName).toBe('STRONG')
    fireEvent.click(screen.getByRole('button', { name: L('wr.prevInsert') }))
    expect(onInsert).toHaveBeenCalledWith('**kalın** not')
    rerender(<PrevNoteToggle open onToggle={() => {}} note="not" weekLabel="W47" />)
    expect(slot('wr-prev-insert')).toBeNull()                          // salt okunur: düğme yok
    rerender(<PrevNoteToggle open onToggle={() => {}} note="   " weekLabel="W47" onInsert={onInsert} />)
    expect(slot('wr-prev-note')).toBeNull()
  })

  it('öneki olan rozet: değer + Uygula; aynı değerde Uygula yok; değer yoksa çizilmez', () => {
    const onApply = vi.fn()
    const { rerender, container } = render(
      <SuggestBadge value={3} current={1} prefix="SLA aşan:" label="Bu hafta SLA'sı aşılan" slot="wr-suggest-sla" onApply={onApply} />)
    const b = container.querySelector('[data-slot="wr-suggest-sla"]')
    expect(b.textContent).toContain('SLA aşan: 3')
    fireEvent.click(within(b).getByRole('button'))
    expect(onApply).toHaveBeenCalledWith(3)
    expect(within(b).getByRole('button').textContent).toContain("Bu hafta SLA'sı aşılan")   // ekran okuyucu adı
    rerender(<SuggestBadge value={3} current={3} prefix="SLA aşan:" slot="wr-suggest-sla" onApply={onApply} />)
    expect(container.querySelector('[data-slot="wr-suggest-sla"]').dataset.same).toBe('true')
    expect(container.querySelector('[data-slot="wr-suggest-apply"]')).toBeNull()
    rerender(<SuggestBadge value={null} current={3} onApply={onApply} />)
    expect(container.querySelector('[data-slot="wr-suggest"]')).toBeNull()
  })
})

describe('WeeklyRecipients — P12', () => {
  const data = {
    submit: { to: [{ name: 'Ayşe Yılmaz (Dijital Kanallar / Ürün Sahibi)', email: 'ayse.yilmaz@ornek.com.tr' }], cc: [], passive_hidden: 1 },
    approve: { to: [], cc: [{ name: '', email: 'takim@ornek.com.tr' }], passive_hidden: 0 },
    reject: { unreadable: true, to: [] },
    problems: ['MANAGER_CONTACT_MISSING', 'YENI_KOD'],
  }

  it('ok: alıcı adları + adres (kesilmez), pasif sayısı; boş alıcı "kimseye gitmez" + sorun metni', async () => {
    api.weeklyReports.recipients.mockResolvedValue({ success: true, data })
    const { rerender } = render(<WeeklyRecipients reportId={7} kind="submit" />)
    await waitFor(() => expect(slot('wr-recipients').dataset.state).toBe('ok'))
    const to = slot('wr-recipients-to')
    expect(to.textContent).toContain('Ayşe Yılmaz (Dijital Kanallar / Ürün Sahibi) · ayse.yilmaz@ornek.com.tr')
    expect(to.querySelector('li').className).toContain('[overflow-wrap:anywhere]')
    expect(slot('wr-recipients-passive').textContent).toMatch(L('wr.rcp.passiveHidden', 1))
    expect(slot('wr-recipients-problems').textContent).toMatch(Lp('wr.rcp.problemOther'))   // bilinmeyen kod genel metin
    const other = slot('wr-recipients-problems').querySelector('[data-code="YENI_KOD"]')
    expect(other.textContent).not.toContain('YENI_KOD')                                  // ham kod metinde değil (L5)
    expect(other.getAttribute('title')).toBe('YENI_KOD')                                 // yalnız ipucunda
    rerender(<WeeklyRecipients reportId={7} kind="approve" />)
    await waitFor(() => expect(slot('wr-recipients').dataset.kind).toBe('approve'))
    await waitFor(() => expect(slot('wr-recipients-none')).not.toBeNull())
    expect(slot('wr-recipients-none').textContent).toMatch(L('wr.rcp.none.approve'))
    expect(slot('wr-recipients-cc').textContent).toContain('takim@ornek.com.tr')
    expect(slot('wr-recipients-problems').querySelector('[data-code="MANAGER_CONTACT_MISSING"]').textContent).toMatch(L('wr.rcp.problem.MANAGER_CONTACT_MISSING'))
  })

  it('okunamayan blok "okunamadı" (asla "alıcı yok") + Tekrar dene yeniden okur', async () => {
    api.weeklyReports.recipients.mockResolvedValue({ success: true, data })
    render(<WeeklyRecipients reportId={7} kind="reject" />)
    await waitFor(() => expect(slot('wr-recipients').dataset.state).toBe('unreadable'))
    expect(slot('wr-recipients-none')).toBeNull()
    expect(screen.getByText(L('wr.rcp.unreadable'))).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: L('wr.rcp.retry') }))
    await waitFor(() => expect(api.weeklyReports.recipients).toHaveBeenCalledTimes(2))
  })

  it('ağ hatası / 500 okunamadı; eski sürüm (404 / 405) "bu sürümde yok"', async () => {
    api.weeklyReports.recipients.mockRejectedValueOnce(new Error('ağ'))
    const { unmount } = render(<WeeklyRecipients reportId={7} kind="submit" />)
    await waitFor(() => expect(slot('wr-recipients').dataset.state).toBe('unreadable'))
    unmount()
    api.weeklyReports.recipients.mockResolvedValueOnce({ success: false, status: 404, code: 'NOT_FOUND' })
    render(<WeeklyRecipients reportId={7} kind="submit" />)
    await waitFor(() => expect(slot('wr-recipients').dataset.state).toBe('unsupported'))
    expect(screen.getByText(L('wr.rcp.unsupported'))).toBeInTheDocument()
  })
})

describe('WeeklyFactsDialog — P15 sistemden ekle', () => {
  const incRows = [
    { id: 1, title: 'Ödeme API yavaş', severity: 'HIGH', status: 'RESOLVED', occurred_at: '2026-11-20T08:00:00', sla_breached: true, duration_minutes: 95, postmortem_status: null },
    { id: 2, title: 'Giriş hatası', severity: 'LOW', status: 'OPEN', occurred_at: '2026-11-21T08:00:00', sla_breached: false, postmortem_status: 'DRAFT' },
  ]
  const open = () => fireEvent.click(screen.getByRole('button', { name: Lp('wr.facts.open') }))

  it('tür seçilir (varsayılan tür), satırlar seçilir, seçilenler Markdown tablo olarak eklenir', async () => {
    api.weeklyReports.facts.mockImplementation(async (_id, kind) => (kind === 'incidents'
      ? { success: true, data: { kind, rows: incRows, truncated: false } }
      : { success: true, data: { kind, rows: [], truncated: false } }))
    const onInsert = vi.fn()
    render(<WeeklyFactsButton reportId={7} weekLabel="W47" defaultKind="outages" onInsert={onInsert} />)
    open()
    await waitFor(() => expect(slot('wr-facts').dataset.kind).toBe('outages'))
    await waitFor(() => expect(slot('wr-facts').dataset.state).toBe('ok'))
    expect(screen.getByText(L('wr.facts.none.outages'))).toBeInTheDocument()     // okunmuş ve boş → "yok"
    fireEvent.click(screen.getByRole('radio', { name: L('wr.facts.kind.incidents') }))
    await waitFor(() => expect(document.querySelectorAll('[data-slot="wr-facts-row"]')).toHaveLength(2))
    const insert = screen.getByRole('button', { name: L('wr.facts.insert', 0) })
    expect(insert).toBeDisabled()
    fireEvent.click(screen.getByRole('checkbox', { name: 'Ödeme API yavaş' }))
    fireEvent.click(screen.getByRole('button', { name: L('wr.facts.insert', 1) }))
    expect(onInsert).toHaveBeenCalledTimes(1)
    const md = onInsert.mock.calls[0][0]
    expect(md).toMatch(/^\*\*W47/)
    expect(md).toContain('Ödeme API yavaş')
    expect(md).not.toContain('Giriş hatası')
    expect(md).toContain('| --- |')
    await waitFor(() => expect(slot('wr-facts')).toBeNull())                    // ekleyince kapanır
    expect(api.weeklyReports.facts).toHaveBeenCalledWith(7, 'outages', expect.anything())
  })

  it('Tümünü seç; kesildi + kısmi notları', async () => {
    api.weeklyReports.facts.mockResolvedValue({ success: true, data: { kind: 'renewals', rows: [{ domain: 'a.com', renewed_at: '2026-11-20T00:00:00' }, { domain: 'b.com', renewed_at: '2026-11-21T00:00:00' }], truncated: true, coverage_note: 'partial' } })
    render(<WeeklyFactsButton reportId={7} weekLabel="W47" defaultKind="renewals" onInsert={vi.fn()} />)
    open()
    await waitFor(() => expect(slot('wr-facts').dataset.state).toBe('ok'))
    expect(slot('wr-facts-truncated')).not.toBeNull()
    expect(slot('wr-facts-partial').textContent).toMatch(L('wr.facts.partial'))
    fireEvent.click(screen.getByRole('checkbox', { name: L('wr.facts.selectAll') }))
    expect(screen.getByRole('button', { name: L('wr.facts.insert', 2) })).not.toBeDisabled()
  })

  it('okuma hatası "okunamadı" (asla "kayıt yok") + Tekrar dene; eski sürüm "bu sürümde yok"', async () => {
    api.weeklyReports.facts.mockResolvedValueOnce({ success: false, status: 503, code: 'DB_UNAVAILABLE', error: 'Veritabanı yanıt vermiyor' })
      .mockResolvedValueOnce({ success: true, data: { kind: 'incidents', rows: incRows } })
    render(<WeeklyFactsButton reportId={7} weekLabel="W47" onInsert={vi.fn()} />)
    open()
    await waitFor(() => expect(slot('wr-facts').dataset.state).toBe('unreadable'))
    expect(screen.queryByText(L('wr.facts.none.incidents'))).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: L('wr.facts.retry') }))
    await waitFor(() => expect(slot('wr-facts').dataset.state).toBe('ok'))
    expect(document.querySelectorAll('[data-slot="wr-facts-row"]')).toHaveLength(2)
  })

  it('eski sürüm (405) → "bu sürümde yok"; biçimi tanınmayan yanıt "okunamadı"', async () => {
    api.weeklyReports.facts.mockResolvedValueOnce({ success: false, status: 405 })
    const { unmount } = render(<WeeklyFactsButton reportId={7} weekLabel="W47" onInsert={vi.fn()} />)
    open()
    await waitFor(() => expect(slot('wr-facts').dataset.state).toBe('unsupported'))
    unmount()
    api.weeklyReports.facts.mockResolvedValueOnce({ success: true, data: { rows: 'bozuk' } })
    render(<WeeklyFactsButton reportId={7} weekLabel="W47" onInsert={vi.fn()} />)
    open()
    await waitFor(() => expect(slot('wr-facts').dataset.state).toBe('unreadable'))
  })
})

describe('WeeklyImagesPanel — P10', () => {
  const images = [{ id: 1, caption: 'Kullanılan', size_bytes: 2048 }, { id: 2, caption: null, size_bytes: 1024 }, { id: 3, caption: 'Kayıtlıda' }]
  const content = { item1: { notes_md: '![x](/api/weekly-reports/images/1)' } }
  const saved = JSON.stringify({ item1: { notes_md: '![x](/api/weekly-reports/images/3)' } })

  it('kullanılmayan işaretli + silinebilir; kullanılan / kayıtlı metinde geçen silinemez; görsel yoksa çizilmez', () => {
    const { rerender, container } = render(<WeeklyImagesPanel images={images} content={content} savedJson={saved} editable onDeleted={vi.fn()} />)
    expect(slot('wr-images').dataset.unused).toBe('1')
    fireEvent.click(slot('wr-images-toggle'))
    const rows = [...container.querySelectorAll('[data-slot="wr-image"]')]
    expect(rows.map((r) => r.dataset.used)).toEqual([undefined, 'true', 'true'])   // kullanılmayan önce
    expect(container.querySelectorAll('[data-slot="wr-image-delete"]')).toHaveLength(1)
    expect(rows[0].textContent).toMatch(Lp('wr.img.untitled', 2))
    rerender(<WeeklyImagesPanel images={images} content={content} savedJson={saved} editable={false} onDeleted={vi.fn()} />)
    expect(container.querySelector('[data-slot="wr-image-delete"]')).toBeNull()      // salt okunur: silme yok
    rerender(<WeeklyImagesPanel images={[]} content={content} savedJson={saved} editable onDeleted={vi.fn()} />)
    expect(slot('wr-images')).toBeNull()
  })

  it('silme onay ister; başarı → onDeleted; hata → sunucu metni, liste kalır', async () => {
    const onDeleted = vi.fn()
    api.weeklyReports.deleteImage.mockResolvedValueOnce({ success: false, error: 'Görsel raporda kullanılıyor' }).mockResolvedValueOnce({ success: true })
    render(<WeeklyImagesPanel images={images} content={content} savedJson={saved} editable onDeleted={onDeleted} />)
    fireEvent.click(slot('wr-images-toggle'))
    fireEvent.click(slot('wr-image-delete'))
    fireEvent.click(await screen.findByRole('button', { name: L('wr.img.delete') }))
    expect(await screen.findByText('Görsel raporda kullanılıyor')).toBeInTheDocument()
    expect(onDeleted).not.toHaveBeenCalled()
    fireEvent.click(slot('wr-image-delete'))
    fireEvent.click(await screen.findByRole('button', { name: L('wr.img.delete') }))
    await waitFor(() => expect(onDeleted).toHaveBeenCalledWith(2))
    expect(api.weeklyReports.deleteImage).toHaveBeenLastCalledWith(2)
  })
})

describe('WeeklySectionTools — P7 / P15', () => {
  const prev = { item2: { open_incidents: 3, problem_records: 0, postmortems: 0 } }

  it('düzenlenemezken ya da gösterecek bir şey yokken çizilmez', () => {
    const { container, rerender } = render(<WeeklySectionTools section="item2" editable={false} prevContent={prev} onCarry={vi.fn()} facts />)
    expect(container.firstChild).toBeNull()
    rerender(<WeeklySectionTools section="item2" editable prevContent={{ item2: {} }} onCarry={vi.fn()} facts={false} />)
    expect(container.firstChild).toBeNull()
  })

  it('geçen haftanın sayıları menüsü: boş alanlara / üzerine yaz; sistemden ekle düğmesi', async () => {
    const onCarry = vi.fn()
    render(<WeeklySectionTools section="item2" editable prevContent={prev} prevWeekLabel="W46" onCarry={onCarry} facts reportId={7} weekLabel="W47" onInsertFacts={vi.fn()} />)
    expect(slot('wr-section-tools').dataset.section).toBe('item2')
    expect(slot('wr-facts-open')).not.toBeNull()
    const trigger = slot('wr-carry-open')
    pressMenuTrigger(trigger)
    const item = await screen.findByRole('menuitem', { name: L('wr.carry.empty') })
    expect(screen.getByText(Lp('wr.carry.from', 'W46'))).toBeInTheDocument()
    fireEvent.click(item)
    expect(onCarry).toHaveBeenCalledWith('empty')
  })

  it('bölüm 3 (sayı yok): yalnız sistemden ekle', () => {
    render(<WeeklySectionTools section="item3" editable prevContent={prev} onCarry={vi.fn()} facts reportId={7} weekLabel="W47" onInsertFacts={vi.fn()} />)
    expect(slot('wr-carry-open')).toBeNull()
    expect(slot('wr-facts-open')).not.toBeNull()
  })
})

describe('WeeklyComments — P2 / P3 sistem satırları', () => {
  it('WITHDRAW ve RESEND kendi etiketiyle; bilinmeyen sistem türü genel etiket (ham anahtar değil)', async () => {
    api.weeklyReports.comments.mockResolvedValue({ success: true, data: [
      { id: 1, kind: 'WITHDRAW', author: 'ayse', created_at: '2026-11-20T08:00:00', text: '' },
      { id: 2, kind: 'RESEND', author: 'po', created_at: '2026-11-20T09:00:00', text: '' },
      { id: 3, kind: 'YENI_TUR', author: 'sys', created_at: '2026-11-20T10:00:00', text: 'x' },
      { id: 4, kind: 'APPROVE', author: 'Ayşe PO (e-posta bağlantısı)', created_at: '2026-11-20T11:00:00', text: '' },
    ] })
    render(<WeeklyComments reportId={7} canWrite={false} />)
    await waitFor(() => expect(document.querySelectorAll('[data-slot="wr-comment"]')).toHaveLength(4))
    const items = [...document.querySelectorAll('[data-slot="wr-comment"]')]
    expect(items[0].textContent).toMatch(Lp('wr.cm.kind.WITHDRAW'))
    expect(items[1].textContent).toMatch(Lp('wr.cm.kind.RESEND'))
    expect(items[2].textContent).toMatch(Lp('wr.cm.kindOther'))
    expect(items[2].textContent).not.toContain('wr.cm.kind')
    expect(items[3].textContent).toContain('Ayşe PO (e-posta bağlantısı)')       // bağlantıyla onaylayanın adı
    await act(async () => {})
  })
})

describe('StrictMode — açılış okuması tek istek (geliştirmede efekt iki kez koşar)', () => {
  it('alıcı önizlemesi: kök StrictMode tek istek atar; ilk yanıt (503) "okunamadı" olarak görünür', async () => {
    api.weeklyReports.recipients
      .mockResolvedValueOnce({ success: false, status: 503, error: 'Service Unavailable' })
      .mockResolvedValue({ success: true, data: { submit: { to: [{ name: 'PO', email: 'po@ornek.com.tr' }], cc: [] } } })
    render(<WeeklyRecipients reportId={7} kind="submit" />, { reactStrictMode: true })
    await waitFor(() => expect(slot('wr-recipients').dataset.state).toBe('unreadable'))
    expect(api.weeklyReports.recipients).toHaveBeenCalledTimes(1)
    fireEvent.click(screen.getByRole('button', { name: L('wr.rcp.retry') }))
    await waitFor(() => expect(slot('wr-recipients').dataset.state).toBe('ok'))
    expect(api.weeklyReports.recipients).toHaveBeenCalledTimes(2)
  })

  it('sistemden ekle: kök StrictMode tek istek atar; ilk yanıt (503) "okunamadı"; kapanınca istek iptal edilir', async () => {
    let signal = null
    api.weeklyReports.facts
      .mockImplementationOnce(async (_id, _kind, opts) => { signal = opts?.signal; return { success: false, status: 503, error: 'x' } })
      .mockImplementation(async (_id, kind, opts) => { signal = opts?.signal; return new Promise(() => {}) })
    render(<WeeklyFactsButton reportId={7} weekLabel="W47" defaultKind="incidents" onInsert={vi.fn()} />, { reactStrictMode: true })
    fireEvent.click(screen.getByRole('button', { name: Lp('wr.facts.open') }))
    await waitFor(() => expect(slot('wr-facts').dataset.state).toBe('unreadable'))
    expect(api.weeklyReports.facts).toHaveBeenCalledTimes(1)
    fireEvent.click(screen.getByRole('button', { name: L('wr.facts.retry') }))
    await waitFor(() => expect(api.weeklyReports.facts).toHaveBeenCalledTimes(2))
    expect(signal.aborted).toBe(false)
    fireEvent.click(screen.getByRole('button', { name: L('wr.cancel') }))
    await waitFor(() => expect(slot('wr-facts')).toBeNull())
    await waitFor(() => expect(signal.aborted).toBe(true))                         // bekleyen okuma kapanışta iptal
  })
})
