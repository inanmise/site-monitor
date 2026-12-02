import { describe, it, expect, vi, beforeEach } from 'vitest'
import { useRef, useState } from 'react'
import userEvent from '@testing-library/user-event'
import { render, screen, fireEvent, waitFor, within, act } from './test-utils.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'

/**
 * Haftalık raporlar — ön yüz inceleme düzeltmeleri (2026-11-26), bileşenler:
 *  - H1  görsel açıklaması klavyeyle yazılırken (keyup / mouseup) not alanının imleci KAYMAZ; açıklamaya yapıştırılan
 *        tablo / görsel ve pencereye bırakılan dosya notun alanına girmez,
 *  - M1  dışarıdan ekleme seçili metni SİLMEZ; değer dışarıdan değişince / rapor değişince eski imleç kullanılmaz; yükleme
 *        sürerken rapor değişince görsel başka raporun metnine yazılmaz,
 *  - L3  dosya seçicide 10'dan fazla dosya söylenir, L10 bağlantı içindeki görsel düğme değil, V1 yazdırma,
 *  - L4  görsel paneli kullanımı yazma durulunca hesaplar, silmeden önce EN SON içeriği denetler,
 *  - L5  alıcı önizlemesinde bilinmeyen kod ham gösterilmez (yalnız ipucunda), gizli tür "yetki yok",
 *  - M2 / L7  alan bölümünde geçen haftanın notu: başka raporun görseli çıkarılır, ileti nereye eklendiğini söyler.
 */
vi.mock('../components/ui/mdEditor/LazyMdEditor.jsx', () => ({
  default: (props) => (
    <textarea aria-label={props.textareaProps?.['aria-label'] || 'md'} value={props.value} onChange={(e) => props.onChange(e.target.value)} />
  ),
}))
vi.mock('../components/ui/UserBadge.jsx', () => ({ default: ({ username }) => <span>{username}</span> }))
vi.mock('../components/techerror/ImageLightbox.jsx', () => ({
  ImageLightbox: ({ open, label }) => (open ? <div role="dialog" aria-label={`lightbox:${label}`} /> : null),
}))
vi.mock('../api/client', async (importOriginal) => {
  const orig = await importOriginal()
  return {
    ...orig,
    api: { weeklyReports: { uploadImage: vi.fn(), recipients: vi.fn(), facts: vi.fn(), deleteImage: vi.fn() } },
  }
})
vi.mock('../utils/imageDownscale', () => ({
  downscaleImage: vi.fn(async (f) => new File(['x'], f.name, { type: f.type })),
}))

import { api } from '../api/client'
import { downscaleImage } from '../utils/imageDownscale'
import { MdField, MarkdownView } from '../components/weekly/WeeklyMdField.jsx'
import WeeklyRecipients from '../components/weekly/WeeklyRecipients.jsx'
import { WeeklyFactsButton } from '../components/weekly/WeeklyFactsDialog.jsx'
import WeeklyImagesPanel, { USAGE_SETTLE_MS } from '../components/weekly/WeeklyImagesPanel.jsx'
import { DomainWorkEditor } from '../components/weekly/WeeklyDomainSection.jsx'
import { stripForeignImages } from '../components/weekly/weeklyCarry.js'

const fmt = (s, a) => String(s).replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
const L = (k, ...a) => new RegExp(`^(?:${esc(fmt(TR[k], a))}|${esc(fmt(EN[k], a))})$`)
const Lp = (k, ...a) => new RegExp(`(?:${esc(fmt(TR[k], a))}|${esc(fmt(EN[k], a))})`)

const png = (name = 'image.png') => new File(['x'.repeat(2000)], name, { type: 'image/png' })
const slot = (s) => document.querySelector(`[data-slot="${s}"]`)
const deferred = () => { let resolve; const p = new Promise((r) => { resolve = r }); return { p, resolve } }

function Harness({ initial = '', reportId = 42 }) {
  const [v, setV] = useState(initial)
  const ref = useRef(null)
  return (
    <>
      <MdField value={v} onChange={setV} editable reportId={reportId} label="Notlar" insertRef={ref} />
      <output data-testid="v">{v}</output>
      <button type="button" onClick={() => { window.__inserted = ref.current?.('| a | b |') }}>dışarıdan ekle</button>
      <button type="button" onClick={() => setV('Başka raporun metni')}>değeri değiştir</button>
    </>
  )
}
const val = () => screen.getByTestId('v').textContent
const area = () => screen.getByRole('textbox', { name: 'Notlar' })
const insertBtn = (dlg) => within(dlg).getByRole('button', { name: L('wr.insertImage') })
const captionBox = (dlg) => within(dlg).getByRole('textbox')

beforeEach(() => {
  vi.clearAllMocks()
  window.__inserted = undefined
})

describe('H1 — açıklama penceresi not imlecine dokunmaz', () => {
  it('açıklama KLAVYEYLE yazılır (keyup) ve fareyle tıklanır (mouseup): görsel notun kayıtlı imlecine eklenir', async () => {
    api.weeklyReports.uploadImage.mockResolvedValue({ success: true, data: { id: 9 } })
    const initial = `Giriş paragrafı ${'x'.repeat(60)} SON`
    render(<Harness initial={initial} />)
    const ta = area()
    ta.setSelectionRange(initial.length, initial.length)
    fireEvent.keyUp(ta)
    fireEvent.paste(ta, { clipboardData: { getData: () => '', files: [png()] } })
    const dlg = await screen.findByRole('dialog')
    await waitFor(() => expect(insertBtn(dlg)).not.toBeDisabled())
    const user = userEvent.setup({ pointerEventsCheck: 0 })
    await user.type(captionBox(dlg), 'Ağ')                     // her tuş keyup → eskiden imleç {2, 2} olurdu
    fireEvent.mouseUp(captionBox(dlg))
    fireEvent.click(insertBtn(dlg))
    await waitFor(() => expect(val()).toContain('![Ağ](/api/weekly-reports/images/9)'))
    expect(val().startsWith(initial)).toBe(true)              // not başı bozulmadı; görsel sonda
    expect(val().indexOf('**Ağ**')).toBeGreaterThan(initial.length - 1)
  })

  it('iki görselli kuyruk, her açıklama klavyeyle: görseller imleçte ve SIRAYLA (ikincisi birincinin arkasında)', async () => {
    api.weeklyReports.uploadImage
      .mockResolvedValueOnce({ success: true, data: { id: 1 } })
      .mockResolvedValueOnce({ success: true, data: { id: 2 } })
    render(<Harness initial="ÖNCE SONRA" />)
    const ta = area()
    ta.setSelectionRange(5, 5)
    fireEvent.keyUp(ta)
    fireEvent.drop(ta, { dataTransfer: { types: ['Files'], files: [png('a.png'), png('b.png')] } })
    const user = userEvent.setup({ pointerEventsCheck: 0 })
    let dlg = await screen.findByRole('dialog')
    await waitFor(() => expect(insertBtn(dlg)).not.toBeDisabled())
    await user.type(captionBox(dlg), 'bir')
    fireEvent.click(insertBtn(dlg))
    await waitFor(() => expect(within(screen.getByRole('dialog')).getByText('b.png')).toBeInTheDocument())
    dlg = screen.getByRole('dialog')
    await waitFor(() => expect(insertBtn(dlg)).not.toBeDisabled())
    await user.type(captionBox(dlg), 'iki')
    fireEvent.click(insertBtn(dlg))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    const v = val()
    expect(v.startsWith('ÖNCE')).toBe(true)
    expect(v.endsWith('SONRA')).toBe(true)
    expect(v.indexOf('**bir**')).toBeGreaterThan(4)
    expect(v.indexOf('images/1')).toBeLessThan(v.indexOf('**iki**'))
    expect(v.indexOf('**iki**')).toBeLessThan(v.indexOf('images/2'))
    expect(v.indexOf('images/2')).toBeLessThan(v.indexOf('SONRA'))
  })

  it('açıklamaya yapıştırılan TABLO notu değiştirmez; açıklamaya yapıştırılan GÖRSEL ve pencereye bırakılan dosya sıraya girmez', async () => {
    render(<Harness initial="not metni" />)
    fireEvent.paste(area(), { clipboardData: { getData: () => '', files: [png('ilk.png')] } })
    const dlg = await screen.findByRole('dialog')
    await waitFor(() => expect(insertBtn(dlg)).not.toBeDisabled())
    fireEvent.paste(captionBox(dlg), { clipboardData: { getData: (k) => (k === 'text/plain' ? 'A\tB\n1\t2' : ''), files: [] } })
    expect(val()).toBe('not metni')
    fireEvent.paste(captionBox(dlg), { clipboardData: { getData: () => '', files: [png('ikinci.png')] } })
    fireEvent.drop(captionBox(dlg), { dataTransfer: { types: ['Files'], files: [png('ucuncu.png')] } })
    expect(slot('wr-img-queue')).toBeNull()                     // sırada tek dosya kaldı
    expect(downscaleImage).toHaveBeenCalledTimes(1)
  })
})

describe('M1 — dışarıdan ekleme ve imleç', () => {
  it('seçili metin SİLİNMEZ: ekleme seçimin arkasına girer', () => {
    render(<Harness initial="abc def" />)
    const ta = area()
    ta.setSelectionRange(0, 3)
    fireEvent.mouseUp(ta)
    fireEvent.click(screen.getByRole('button', { name: 'dışarıdan ekle' }))
    expect(window.__inserted).toBe('caret')
    expect(val()).toBe('abc\n\n| a | b |\n\n def')
  })

  it('değer dışarıdan değişince (son hâli yükle / yedek) eski imleç unutulur: sona eklenir', () => {
    render(<Harness initial="0123456789" />)
    const ta = area()
    ta.setSelectionRange(3, 3)
    fireEvent.keyUp(ta)
    fireEvent.click(screen.getByRole('button', { name: 'değeri değiştir' }))
    fireEvent.click(screen.getByRole('button', { name: 'dışarıdan ekle' }))
    expect(window.__inserted).toBe('end')
    expect(val()).toBe('Başka raporun metni\n\n| a | b |\n')
  })

  it('rapor değişince (aynı alan örneği) A raporunda kaydedilen imleç B raporunda kullanılmaz', () => {
    const { rerender } = render(<Harness initial="abcdef" reportId={42} />)
    const ta = area()
    ta.setSelectionRange(2, 2)
    fireEvent.keyUp(ta)
    rerender(<Harness initial="abcdef" reportId={43} />)
    fireEvent.click(screen.getByRole('button', { name: 'dışarıdan ekle' }))
    expect(window.__inserted).toBe('end')
    expect(val()).toBe('abcdef\n\n| a | b |\n')
  })

  it('yükleme sürerken rapor değişti: görsel YENİ raporun metnine yazılmaz, bekleyen pencere kapanır', async () => {
    const up = deferred()
    api.weeklyReports.uploadImage.mockReturnValue(up.p)
    const { rerender } = render(<Harness initial="abc" reportId={42} />)
    fireEvent.paste(area(), { clipboardData: { getData: () => '', files: [png()] } })
    const dlg = await screen.findByRole('dialog')
    await waitFor(() => expect(insertBtn(dlg)).not.toBeDisabled())
    fireEvent.click(insertBtn(dlg))
    expect(api.weeklyReports.uploadImage).toHaveBeenCalledWith(42, expect.any(File), null)
    rerender(<Harness initial="abc" reportId={43} />)
    await act(async () => { up.resolve({ success: true, data: { id: 77 } }) })
    expect(val()).toBe('abc')
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  })
})

describe('L3 / L10 / V1', () => {
  it('L3: dosya seçicide 12 görsel → en çok 10 sıraya girer ve SÖYLENİR', async () => {
    render(<Harness />)
    const files = Array.from({ length: 12 }, (_, i) => png(`g${i}.png`))
    fireEvent.change(document.querySelector('input[type="file"]'), { target: { files } })
    expect(await screen.findByText(L('wr.img.tooMany', 10, 2))).toBeInTheDocument()
    await screen.findByRole('dialog')
    expect(slot('wr-img-queue').textContent).toMatch(L('wr.img.queuePos', 1, 10))
  })

  it('L10: bağlantı içindeki görsel düğme DEĞİL (iç içe etkileşimli öğe yok); bağlantısız görsel büyütülebilir kalır', () => {
    render(<MarkdownView value={'[![Grafik](/api/weekly-reports/images/3)](https://ornek.com.tr/rapor)\n\n![Tek](/api/weekly-reports/images/4)'} />)
    const link = screen.getByRole('link')
    expect(link.querySelector('button')).toBeNull()
    expect(link.querySelector('img').getAttribute('alt')).toBe('Grafik')
    expect(screen.queryByRole('button', { name: L('wr.img.zoomOpen', 'Grafik') })).toBeNull()
    expect(screen.getByRole('button', { name: L('wr.img.zoomOpen', 'Tek') })).toBeInTheDocument()
  })

  it('V1: rapor görselleri tembel yüklenir; yazdırmadan hemen önce hepsi yüklenir', () => {
    render(<MarkdownView value={'![Bir](/api/weekly-reports/images/3)\n\n![İki](/api/weekly-reports/images/4)'} />)
    const imgs = [...document.querySelectorAll('img[data-wr-print-eager]')]
    expect(imgs).toHaveLength(2)
    expect(imgs.every((i) => i.getAttribute('loading') === 'lazy')).toBe(true)
    act(() => { window.dispatchEvent(new Event('beforeprint')) })
    expect(imgs.every((i) => i.getAttribute('loading') === 'eager')).toBe(true)
  })
})

describe('L4 — görsel paneli', () => {
  const images = [{ id: 2, caption: 'İki' }]
  const empty = { item1: { notes_md: '' } }
  const using = { item1: { notes_md: '![x](/api/weekly-reports/images/2)' } }
  const saved = JSON.stringify({})

  it('kullanım yazma DURULUNCA güncellenir; o arada silmeye basılırsa en son içerik denetlenir, silinmez', async () => {
    const { rerender } = render(<WeeklyImagesPanel images={images} content={empty} savedJson={saved} editable onDeleted={vi.fn()} />)
    fireEvent.click(slot('wr-images-toggle'))
    expect(slot('wr-image-delete')).not.toBeNull()
    rerender(<WeeklyImagesPanel images={images} content={using} savedJson={saved} editable onDeleted={vi.fn()} />)
    expect(slot('wr-image-delete')).not.toBeNull()              // henüz durulmadı: tuş başına yeniden hesap yok
    fireEvent.click(slot('wr-image-delete'))
    expect(await screen.findByText(L('wr.img.nowUsed'))).toBeInTheDocument()
    expect(api.weeklyReports.deleteImage).not.toHaveBeenCalled()
    await waitFor(() => expect(slot('wr-image-delete')).toBeNull(), { timeout: USAGE_SETTLE_MS * 10 })
    expect(slot('wr-image').dataset.used).toBe('true')
  })

  it('onay penceresi açıkken görsel metne eklendi: onaylansa da silinmez', async () => {
    const { rerender } = render(<WeeklyImagesPanel images={images} content={empty} savedJson={saved} editable onDeleted={vi.fn()} />)
    fireEvent.click(slot('wr-images-toggle'))
    fireEvent.click(slot('wr-image-delete'))
    const confirm = await screen.findByRole('button', { name: L('wr.img.delete') })
    rerender(<WeeklyImagesPanel images={images} content={using} savedJson={saved} editable onDeleted={vi.fn()} />)
    fireEvent.click(confirm)
    expect(await screen.findByText(L('wr.img.nowUsed'))).toBeInTheDocument()
    expect(api.weeklyReports.deleteImage).not.toHaveBeenCalled()
  })

  it('panel görselleri de yazdırmadan önce yüklenir (V1)', () => {
    render(<WeeklyImagesPanel images={images} content={empty} savedJson={saved} editable onDeleted={vi.fn()} />)
    fireEvent.click(slot('wr-images-toggle'))
    const img = slot('wr-image').querySelector('img')
    expect(img.getAttribute('loading')).toBe('lazy')
    act(() => { window.dispatchEvent(new Event('beforeprint')) })
    expect(img.getAttribute('loading')).toBe('eager')
  })
})

describe('L5 / gizli tür', () => {
  it('alıcı önizlemesi: bilinmeyen sorun kodu metinde YOK, yalnız ipucunda', async () => {
    api.weeklyReports.recipients.mockResolvedValue({ success: true, data: { submit: { to: [], cc: [] }, problems: ['YENI_KOD_2027'] } })
    render(<WeeklyRecipients reportId={7} kind="submit" />)
    await waitFor(() => expect(slot('wr-recipients').dataset.state).toBe('ok'))
    const li = slot('wr-recipients-problems').querySelector('[data-code="YENI_KOD_2027"]')
    expect(li.textContent).toMatch(L('wr.rcp.problemOther'))
    expect(li.textContent).not.toContain('YENI_KOD_2027')
    expect(li.getAttribute('title')).toBe('YENI_KOD_2027')
  })

  it('Sistemden ekle: sunucu "yetki yok" (hidden) derse nötr "görme yetkiniz yok" — "kayıt yok" DEĞİL, yeniden sorulmaz', async () => {
    api.weeklyReports.facts.mockResolvedValue({ success: true, data: { kind: 'incidents', hidden: true, reason: 'permission' } })
    render(<WeeklyFactsButton reportId={7} weekLabel="W47" defaultKind="incidents" onInsert={vi.fn()} />)
    fireEvent.click(screen.getByRole('button', { name: Lp('wr.facts.open') }))
    await waitFor(() => expect(slot('wr-facts').dataset.state).toBe('hidden'))
    expect(slot('wr-facts-hidden').textContent).toMatch(Lp('wr.facts.hidden'))
    expect(screen.queryByText(L('wr.facts.none.incidents'))).toBeNull()
    expect(screen.queryByText(L('wr.facts.unreadable'))).toBeNull()
    expect(api.weeklyReports.facts).toHaveBeenCalledTimes(1)
  })
})

describe('M2 / L7 — alan bölümü (Madde 4) geçen haftanın notu', () => {
  function DomainHarness({ prepareNote }) {
    const [v, setV] = useState([{ id: 'a', name: 'Web', notes_md: 'mevcut' }])
    return (
      <>
        <DomainWorkEditor channels={v} onChange={setV} reportId={42} prepareNote={prepareNote}
          prevChannels={[{ name: 'Web', notes_md: '![Eski grafik](/api/weekly-reports/images/812) yeni akış\n\n![Kendi](/api/weekly-reports/images/5)' }]}
          prevWeekLabel="W46" />
        <output data-testid="dv">{v[0].notes_md}</output>
      </>
    )
  }

  it('başka raporun görseli metne alınmaz (yerine metin), kendi görseli kalır; ileti "sona eklendi" + kaç görsel alınmadı', async () => {
    const prepare = (n) => stripForeignImages(n, new Set([5]), (alt) => `[Görsel kopyalanmadı: ${alt}]`)
    render(<DomainHarness prepareNote={prepare} />)
    fireEvent.click(await screen.findByRole('button', { name: Lp('wr.prevShow', 'W46') }))
    fireEvent.click(await waitFor(() => {
      const b = slot('wr-prev-insert')
      if (!b) throw new Error('ekle düğmesi yok')
      return b
    }))
    const v = screen.getByTestId('dv').textContent
    expect(v.startsWith('mevcut')).toBe(true)
    expect(v).toContain('[Görsel kopyalanmadı: Eski grafik] yeni akış')
    expect(v).toContain('/api/weekly-reports/images/5')
    expect(v).not.toContain('images/812')
    expect(await screen.findByText(L('wr.prevInsertedEnd'))).toBeInTheDocument()
    expect(await screen.findByText(L('wr.prevImagesNotCopied', 1))).toBeInTheDocument()
  })

  it('imleç kayıtlıysa ileti "imlece eklendi" der (eskiden bu yolda hiç ileti yoktu)', async () => {
    render(<DomainHarness />)
    const ta = await screen.findByRole('textbox', { name: Lp('wr.ed.notesFor', 'Web') })
    ta.setSelectionRange(0, 0)
    fireEvent.keyUp(ta)
    fireEvent.click(screen.getByRole('button', { name: Lp('wr.prevShow', 'W46') }))
    fireEvent.click(await waitFor(() => {
      const b = slot('wr-prev-insert')
      if (!b) throw new Error('ekle düğmesi yok')
      return b
    }))
    expect(await screen.findByText(L('wr.prevInserted'))).toBeInTheDocument()
    expect(screen.getByTestId('dv').textContent.endsWith('mevcut')).toBe(true)
  })
})
