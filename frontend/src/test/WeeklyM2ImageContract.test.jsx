import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'
import { TR } from '../i18n/tr.js'
import { EN } from '../i18n/en.js'
import { readJavaMain } from './helpers/javaTable.js'

/**
 * Haftalık raporlar — arka ucun M2 sözleşmesi (2026-12-02), ön yüz:
 *  - `stripForeignImages` arka ucun `WeeklyReportService.stripForeignImages` / `imageNotCopiedText` kuralıyla BİREBİR
 *    (aynı tavanlar, aynı yer tutucu metni; arka ucun `m2_stripForeignImagesRule` vakaları burada da koşar, Java `trim()` /
 *    `isBlank()` farkları dahil),
 *  - görsel silme reddi (`WEEKLY_IMAGE_IN_USE` / `WEEKLY_IMAGE_USE_UNKNOWN` / 503): görsel listede KALIR, satırın altında
 *    sunucunun metni + kullanıldığı haftalar (bağlantı) ya da "doğrulanamadı — silinmedi" ya da "geçici sorun — tekrar dene";
 *    hiçbiri "silindi" demez.
 */
vi.mock('../api/client', async (importOriginal) => {
  const orig = await importOriginal()
  return { ...orig, api: { weeklyReports: { deleteImage: vi.fn() } } }
})

import { api } from '../api/client'
import WeeklyImagesPanel from '../components/weekly/WeeklyImagesPanel.jsx'
import {
  IMAGE_PATH, MAX_IMAGE_ALT, MAX_IMAGE_REFS, MAX_IMAGE_URL, javaTrim, notCopiedImageName, stripForeignImages,
} from '../components/weekly/weeklyCarry.js'
import { deleteRefusal, MAX_USED_BY, weeklyReportHref } from '../components/weekly/weeklyImages.js'

const fmt = (s, a) => String(s).replace(/\{(\d+)\}/g, (_, i) => String(a[Number(i)] ?? ''))
const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
const L = (k, ...a) => new RegExp(`^(?:${esc(fmt(TR[k], a))}|${esc(fmt(EN[k], a))})$`)
const slot = (s, root = document) => root.querySelector(`[data-slot="${s}"]`)
const slots = (s, root = document) => [...root.querySelectorAll(`[data-slot="${s}"]`)]

/** Arka ucun `imageNotCopiedText` (Türkçe) — sayfanın yer tutucusuyla aynı kural. */
const ph = (alt) => fmt(TR['wr.prevImageNotCopied'], [notCopiedImageName(alt) ?? TR['wr.img.zoomUntitled']])

describe('stripForeignImages — arka uçla birebir (M2)', () => {
  const java = readJavaMain('service/WeeklyReportService.java')

  it('tavanlar, görsel yolu ve yer tutucu metni Java kaynağıyla aynı', () => {
    expect(java).toContain(`static final String IMAGE_PATH = "${IMAGE_PATH}";`)
    expect(java).toContain(`static final int MAX_IMAGE_ALT = ${MAX_IMAGE_ALT};`)
    expect(java).toContain(`static final int MAX_IMAGE_URL = ${MAX_IMAGE_URL};`)
    expect(java).toContain(`static final int MAX_IMAGE_REFS = ${MAX_IMAGE_REFS.toLocaleString('en-US').replace(/,/g, '_')};`)
    expect(java).toContain(`Msg.t("${TR['wr.img.zoomUntitled']}", "${EN['wr.img.zoomUntitled']}")`)
    const [trHead, trTail] = TR['wr.prevImageNotCopied'].split('{0}')
    const [enHead, enTail] = EN['wr.prevImageNotCopied'].split('{0}')
    expect(java).toContain(`Msg.t("${trHead}" + name + "${trTail}", "${enHead}" + name + "${enTail}")`)
  })

  it('arka ucun m2_stripForeignImagesRule vakaları aynı sonucu verir', () => {
    const own = stripForeignImages(`a ![Grafik](${IMAGE_PATH}5) b`, new Set([5]), ph)
    expect(own).toEqual({ text: `a ![Grafik](${IMAGE_PATH}5) b`, removed: 0 })
    const foreign = stripForeignImages(`a ![Grafik](${IMAGE_PATH}7) b`, new Set([5]), ph)
    expect(foreign).toEqual({ text: 'a [Görsel kopyalanmadı: Grafik] b', removed: 1 })
    const all = stripForeignImages(`![](${IMAGE_PATH}5)\n![x](https://h.example${IMAGE_PATH}9?v=1)`, null, ph)
    expect(all).toEqual({ text: '[Görsel kopyalanmadı: Adsız görsel]\n[Görsel kopyalanmadı: x]', removed: 2 })
    for (const keep of [`[a](${IMAGE_PATH}7)`, '![b](https://example.com/x.png)', `![c](${IMAGE_PATH}x)`,
      `![d\ne](${IMAGE_PATH}7)`, `![f](${IMAGE_PATH}\n7)`, `![g] (${IMAGE_PATH}7)`]) {
      expect(stripForeignImages(keep, new Set(), ph), keep).toEqual({ text: keep, removed: 0 })
    }
    expect(stripForeignImages(`![${'a'.repeat(MAX_IMAGE_ALT)}](${IMAGE_PATH}7)`, null, ph).removed).toBe(0)
    expect(stripForeignImages(`![a](${IMAGE_PATH}7?${'q'.repeat(MAX_IMAGE_URL)})`, null, ph).removed).toBe(0)
    let many = ''
    for (let i = 0; i <= MAX_IMAGE_REFS; i++) many += `![](${IMAGE_PATH}${i + 1})`
    const capped = stripForeignImages(many, null, () => '#')
    expect(capped.removed).toBe(MAX_IMAGE_REFS)
    expect(capped.text.endsWith(`#![](${IMAGE_PATH}${MAX_IMAGE_REFS + 1})`)).toBe(true)
    expect(stripForeignImages('düz metin', null, ph).text).toBe('düz metin')
    expect(stripForeignImages(null, null, ph).text).toBe('')
  })

  it('alt metin Java trim() / isBlank() kuralıyla kırpılır (JS trim NBSP / U+2003 de atardı)', () => {
    expect(javaTrim('\t a \u0001')).toBe('a')
    expect(javaTrim(' x ')).toBe(' x ')
    const cases = [
      [' ', ' '],                // NBSP: Java'da boşluk değil → ad olarak kalır
      ['  x  ', ' x '], // trim yalnız ≤ U+0020 atar
      [' ', null],                    // isBlank (Java boşluğu) → "Adsız görsel"
      ['\u0001x\u0001', 'x'],              // denetim karakterleri trim ile gider
      ['\t', null],
      ['', null],
      ['  Grafik  ', 'Grafik'],
    ]
    for (const [alt, name] of cases) {
      expect(notCopiedImageName(javaTrim(alt)), JSON.stringify(alt)).toBe(name)
      const r = stripForeignImages(`![${alt}](${IMAGE_PATH}7)`, null, ph)
      expect(r.text, JSON.stringify(alt)).toBe(`[Görsel kopyalanmadı: ${name ?? 'Adsız görsel'}]`)
    }
  })
})

describe('deleteRefusal — silme reddi modeli (M2)', () => {
  it('IN_USE: en çok 5 geçerli rapor, yinelenen / bozuk kimlik atlanır, etiket yoksa #kimlik; fazlası usedMore', () => {
    const r = deleteRefusal({
      success: false, code: 'WEEKLY_IMAGE_IN_USE', error: 'Sunucu metni',
      used_by: [{ report_id: 4, week_label: '2026-W48' }, { report_id: 4, week_label: 'yinelenen' }, { report_id: 'x' },
        { report_id: 9 }, { report_id: 10, week_label: 'a' }, { report_id: 11, week_label: 'b' }, { report_id: 12, week_label: 'c' }],
      used_more: false,
    })
    expect(r).toEqual({ kind: 'in_use', text: 'Sunucu metni', usedMore: false, usedBy: [
      { reportId: 4, label: '2026-W48' }, { reportId: 9, label: '#9' }, { reportId: 10, label: 'a' },
      { reportId: 11, label: 'b' }, { reportId: 12, label: 'c' }] })
    expect(r.usedBy).toHaveLength(MAX_USED_BY)
    const more = deleteRefusal({ code: 'WEEKLY_IMAGE_IN_USE', used_by: [1, 2, 3, 4, 5, 6].map((id) => ({ report_id: id })) })
    expect(more.usedBy).toHaveLength(5)
    expect(more.usedMore).toBe(true)
    expect(deleteRefusal({ code: 'WEEKLY_IMAGE_IN_USE', used_by: [{ report_id: 1 }], used_more: true }).usedMore).toBe(true)
    expect(deleteRefusal({ code: 'WEEKLY_IMAGE_IN_USE' })).toEqual({ kind: 'in_use', text: null, usedBy: [], usedMore: false })
  })

  it('UNKNOWN, DB_UNAVAILABLE / LOCK_CONFLICT; kodsuz 503 (ağ geçidi) ve başka her yanıt null', () => {
    expect(deleteRefusal({ success: false, code: 'WEEKLY_IMAGE_USE_UNKNOWN', error: 'x' })).toEqual({ kind: 'unknown', text: 'x' })
    // Kodsuz 503 araya giren ağ geçidinden gelir — silme sunucuda olmuş olabilir: ret DEĞİL (çağıran listeyi yeniden okur)
    expect(deleteRefusal({ success: false, error: 'y' }, { status: 503 })).toBeNull()
    expect(deleteRefusal({ success: false, code: 'DB_UNAVAILABLE' })).toEqual({ kind: 'unavailable', text: null })
    expect(deleteRefusal({ success: false, error: 'k' }, { status: 503, code: 'LOCK_CONFLICT' })).toEqual({ kind: 'unavailable', text: 'k' })
    expect(deleteRefusal({ success: false, error: 'z' }, { status: 409 })).toBeNull()
    expect(deleteRefusal({ success: false, code: 'HTTP_500' }, { status: 500 })).toBeNull()
    expect(deleteRefusal({ success: true })).toBeNull()
    expect(deleteRefusal(null)).toBeNull()
  })

  it('rapor bağlantısı sekme + w_id taşır', () => {
    expect(weeklyReportHref(42)).toBe('?tab=weeklyreports&w_id=42')
  })
})

describe('WeeklyImagesPanel — silme reddi (M2)', () => {
  const images = [{ id: 2, caption: 'Grafik' }]
  const content = { item1: { notes_md: '' } }
  const saved = JSON.stringify({})
  const LONG = '2026-W48 · 23 Kasım – 29 Kasım 2026 · Dijital Kanallar Operasyon Takımı (Uzun Takım Adı Örneği)'
  const renderPanel = (props = {}) => render(
    <WeeklyImagesPanel images={images} content={content} savedJson={saved} editable onDeleted={vi.fn()} {...props} />)

  async function confirmDelete() {
    fireEvent.click(slot('wr-images-toggle'))
    fireEvent.click(slot('wr-image-delete'))
    fireEvent.click(await screen.findByRole('button', { name: L('wr.img.delete') }))
  }

  beforeEach(() => { vi.clearAllMocks() })

  it('IN_USE: sunucu metni + haftalar bağlantı; görsel listede kalır, "silindi" denmez; düz tık rapora gider, Ctrl tık gitmez', async () => {
    api.weeklyReports.deleteImage.mockResolvedValue({
      success: false, code: 'WEEKLY_IMAGE_IN_USE', error: 'Bu görsel başka bir haftalık raporda da kullanılıyor (2026-W48).',
      used_by: [{ report_id: 31, week_label: LONG }, { report_id: 32, week_label: '' }], used_more: true,
    })
    const onDeleted = vi.fn()
    const onOpenReport = vi.fn()
    renderPanel({ onDeleted, onOpenReport })
    await confirmDelete()
    const box = await waitFor(() => { const b = slot('wr-image-refusal'); expect(b).not.toBeNull(); return b })
    expect(box.dataset.kind).toBe('in_use')
    expect(box.textContent).toContain('Bu görsel başka bir haftalık raporda da kullanılıyor (2026-W48).')
    expect(box.textContent).toMatch(new RegExp(`${esc(TR['wr.img.inUseTitle'])}|${esc(EN['wr.img.inUseTitle'])}`))
    const links = slots('wr-image-used-by-link', box)
    expect(links.map((a) => a.textContent)).toEqual([LONG, '#32'])
    expect(links[0].getAttribute('href')).toBe('?tab=weeklyreports&w_id=31')
    expect(links[0].className).toContain('[overflow-wrap:anywhere]')   // uzun etiket sarılır, kesilmez
    expect(links[0].className).not.toMatch(/\btruncate\b/)
    expect(slot('wr-image-used-more', box).textContent).toMatch(L('wr.img.usedInMore'))
    expect(slots('wr-image')).toHaveLength(1)                         // görsel listede KALDI
    expect(slot('wr-image').dataset.refused).toBe('in_use')
    expect(slot('wr-image-used-elsewhere').textContent).toMatch(L('wr.img.usedElsewhere'))
    expect(onDeleted).not.toHaveBeenCalled()
    expect(screen.queryByText(L('wr.img.deleted'))).toBeNull()
    links[1].addEventListener('click', (e) => { if (e.ctrlKey) e.preventDefault() })   // jsdom gezinmesin (yeni sekme taklidi)
    fireEvent.click(links[1], { ctrlKey: true })
    expect(onOpenReport).not.toHaveBeenCalled()
    fireEvent.click(links[1])
    expect(onOpenReport).toHaveBeenCalledWith(32)
  })

  it('UNKNOWN: "doğrulanamadı — silinmedi"; sunucu metni yoksa istemci metni; tekrar dene YOK', async () => {
    api.weeklyReports.deleteImage.mockResolvedValue({ success: false, code: 'WEEKLY_IMAGE_USE_UNKNOWN' })
    renderPanel()
    await confirmDelete()
    const box = await waitFor(() => { const b = slot('wr-image-refusal'); expect(b).not.toBeNull(); return b })
    expect(box.dataset.kind).toBe('unknown')
    expect(box.textContent).toMatch(new RegExp(`${esc(TR['wr.img.useUnknownTitle'])}|${esc(EN['wr.img.useUnknownTitle'])}`))
    expect(box.textContent).toMatch(new RegExp(`${esc(TR['wr.img.useUnknownText'])}|${esc(EN['wr.img.useUnknownText'])}`))
    expect(slot('wr-image-retry')).toBeNull()
    expect(slots('wr-image')).toHaveLength(1)
  })

  it('503: geçici sorun + "Tekrar dene" (onay yeniden sorulmaz); ikinci deneme başarılıysa görsel çıkar, uyarı kalkar', async () => {
    const r503 = { success: false, error: 'Veritabanına şu an ulaşılamıyor.' }
    Object.defineProperty(r503, 'errorInfo', { value: { status: 503, code: 'DB_UNAVAILABLE' }, enumerable: false })
    api.weeklyReports.deleteImage.mockResolvedValueOnce(r503).mockResolvedValueOnce({ success: true })
    const onDeleted = vi.fn()
    renderPanel({ onDeleted })
    await confirmDelete()
    const box = await waitFor(() => { const b = slot('wr-image-refusal'); expect(b).not.toBeNull(); return b })
    expect(box.dataset.kind).toBe('unavailable')
    expect(box.textContent).toContain('Veritabanına şu an ulaşılamıyor.')
    expect(onDeleted).not.toHaveBeenCalled()
    fireEvent.click(slot('wr-image-retry'))
    await waitFor(() => expect(onDeleted).toHaveBeenCalledWith(2))
    expect(api.weeklyReports.deleteImage).toHaveBeenCalledTimes(2)
    expect(screen.queryAllByRole('button', { name: L('wr.img.delete') })).toHaveLength(0)   // onay penceresi YENİDEN açılmadı
    await waitFor(() => expect(slot('wr-image-refusal')).toBeNull())
  })

  it('eski pod / tanınmayan hata: bugünkü hata iletisi, satır altı uyarı yok', async () => {
    api.weeklyReports.deleteImage.mockResolvedValue({ success: false, error: 'Görsel silinemedi: eski sunucu metni.' })
    renderPanel()
    await confirmDelete()
    expect(await screen.findByText('Görsel silinemedi: eski sunucu metni.')).toBeInTheDocument()
    expect(slot('wr-image-refusal')).toBeNull()
  })

  it('başarılı silme: önceki ret uyarısı temizlenir, onDeleted çağrılır', async () => {
    api.weeklyReports.deleteImage
      .mockResolvedValueOnce({ success: false, code: 'WEEKLY_IMAGE_USE_UNKNOWN', error: 'x' })
      .mockResolvedValueOnce({ success: true })
    const onDeleted = vi.fn()
    renderPanel({ onDeleted })
    await confirmDelete()
    await waitFor(() => expect(slot('wr-image-refusal')).not.toBeNull())
    fireEvent.click(slot('wr-image-delete'))
    fireEvent.click(await screen.findByRole('button', { name: L('wr.img.delete') }))
    await waitFor(() => expect(onDeleted).toHaveBeenCalledWith(2))
    expect(slot('wr-image-refusal')).toBeNull()
  })
})

describe('WeeklyImagesPanel — sonucu bilinmeyen silme (yanıt yok / kodsuz ağ geçidi)', () => {
  const images = [{ id: 2, caption: 'Grafik' }]
  const content = { item1: { notes_md: '' } }
  const saved = JSON.stringify({})
  const renderPanel = (props = {}) => render(
    <WeeklyImagesPanel images={images} content={content} savedJson={saved} editable onDeleted={vi.fn()} {...props} />)
  async function confirmDelete() {
    fireEvent.click(slot('wr-images-toggle'))
    fireEvent.click(slot('wr-image-delete'))
    fireEvent.click(await screen.findByRole('button', { name: L('wr.img.delete') }))
  }
  const gateway503 = () => {
    const r = { success: false, error: '<html>Service Unavailable</html>' }
    Object.defineProperty(r, 'errorInfo', { value: { status: 503 }, enumerable: false })
    return r
  }
  beforeEach(() => { vi.clearAllMocks() })

  it('kodsuz 503: liste yeniden okunur; görsel gitmişse "silindiği doğrulandı", yeniden denenmez, ret uyarısı yok', async () => {
    api.weeklyReports.deleteImage.mockResolvedValue(gateway503())
    const onRecheck = vi.fn().mockResolvedValue([])
    const onDeleted = vi.fn()
    renderPanel({ onRecheck, onDeleted })
    await confirmDelete()
    expect(await screen.findByText(L('wr.img.deleteUnsureDone'))).toBeInTheDocument()
    expect(onRecheck).toHaveBeenCalledTimes(1)
    expect(api.weeklyReports.deleteImage).toHaveBeenCalledTimes(1)   // körlemesine tekrar YOK
    expect(slot('wr-image-refusal')).toBeNull()
    expect(screen.queryByText('<html>Service Unavailable</html>')).toBeNull()
  })

  it('istek reddedildi (ağ): liste yeniden okunur; görsel duruyorsa "hâlâ raporda", "silindi" denmez', async () => {
    api.weeklyReports.deleteImage.mockRejectedValue(new TypeError('Failed to fetch'))
    const onRecheck = vi.fn().mockResolvedValue([{ id: 2, caption: 'Grafik' }])
    renderPanel({ onRecheck })
    await confirmDelete()
    expect(await screen.findByText(L('wr.img.deleteUnsureKept'))).toBeInTheDocument()
    expect(screen.queryByText(L('wr.img.deleted'))).toBeNull()
    expect(screen.queryByText(L('wr.img.deleteUnsureDone'))).toBeNull()
    expect(screen.queryByText('Failed to fetch')).toBeNull()
  })

  it('REQUEST_TIMEOUT + liste okunamadı (null / istisna / onRecheck yok): "sonuç bilinmiyor", asla "silindi"', async () => {
    const timeout = { success: false, code: 'REQUEST_TIMEOUT', error: 'zaman aşımı' }
    for (const onRecheck of [vi.fn().mockResolvedValue(null), vi.fn().mockRejectedValue(new Error('x')), undefined]) {
      vi.clearAllMocks()
      api.weeklyReports.deleteImage.mockResolvedValue(timeout)
      const { unmount } = renderPanel({ onRecheck })
      await confirmDelete()
      expect(await screen.findByText(L('wr.img.deleteUnsureUnread'))).toBeInTheDocument()
      expect(screen.queryByText(L('wr.img.deleted'))).toBeNull()
      unmount()
    }
  })
})
