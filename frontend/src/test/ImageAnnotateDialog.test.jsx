import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within, act } from './test-utils.jsx'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import ImageAnnotateDialog from '../components/techerror/annotate/ImageAnnotateDialog.jsx'
import { AnnotateError } from '../components/techerror/annotate/annotateCanvas.js'

// GÖRSEL DÜZENLEME penceresi (2026-12-25, paket C). jsdom'da tuval yok: çözme / dışa aktarma modülü taklit edilir
// (AnnotateError gerçek kalır). Sahne 800 × 400 (ölçek 1) — jsdom yerleşim yapmadığı için sahnenin kutusu verilir.

const { decodeMock, exportMock } = vi.hoisted(() => ({ decodeMock: vi.fn(), exportMock: vi.fn() }))

vi.mock('../components/techerror/annotate/annotateCanvas.js', async (importOriginal) => {
  const orig = await importOriginal()
  return {
    ...orig,
    decodeImage: decodeMock,
    exportImage: exportMock,
    makePreviewBase: () => null,
    drawPreview: () => {},
    measureText: () => null,
  }
})


const W = 800
const H = 400
const closeFn = vi.fn()

function decoded() {
  return { source: {}, width: W, height: H, close: closeFn }
}

const FILE = () => new File([new Uint8Array([1, 2, 3, 4])], 'aylik-grafik.png', { type: 'image/png' })
const IMAGE = { id: 501, slot_id: 'monthly-tx', file_name: 'aylik-grafik.png', content_type: 'image/png', width: W, height: H }

async function setup(props = {}) {
  const onSave = props.onSave || vi.fn(async () => ({ ok: true }))
  const onClose = vi.fn()
  const view = render(
    <ImageAnnotateDialog file={FILE()} image={IMAGE} label="Mobil Kanalı Ay Bazlı Toplam İşlem Adetleri (Son 12 Ay)"
      onSave={onSave} onClose={onClose} {...props} />,
  )
  await screen.findByRole('dialog', { name: 'Görseli düzenle: Mobil Kanalı Ay Bazlı Toplam İşlem Adetleri (Son 12 Ay)' })
  const stage = await waitFor(() => {
    const el = document.querySelector('[data-slot="te-ann-stage"]')
    if (!el) throw new Error('sahne yok')
    return el
  })
  stage.getBoundingClientRect = () => ({ left: 0, top: 0, width: W, height: H, right: W, bottom: H, x: 0, y: 0 })
  return { view, stage, onSave, onClose }
}

const at = (x, y, extra = {}) => ({ clientX: x, clientY: y, pointerId: 1, pointerType: 'mouse', button: 0, ...extra })

function drag(stage, from, to, extra = {}) {
  fireEvent.pointerDown(stage, at(from[0], from[1], extra))
  fireEvent.pointerMove(stage, at((from[0] + to[0]) / 2, (from[1] + to[1]) / 2, extra))
  fireEvent.pointerMove(stage, at(to[0], to[1], extra))
  fireEvent.pointerUp(stage, at(to[0], to[1], extra))
}

const toolButton = (name) => within(screen.getByRole('group', { name: 'Düzenleme aracı' })).getByRole('button', { name })
const saveButton = () => document.querySelector('[data-slot="te-ann-save"]')

beforeEach(() => {
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  decodeMock.mockReset()
  exportMock.mockReset()
  closeFn.mockReset()
  decodeMock.mockImplementation(async () => decoded())
  exportMock.mockImplementation(async (_d, _list, { fileName }) => new File([new Uint8Array([9, 9])], `out-${fileName}`, { type: 'image/png' }))
})

describe('görsel düzenleme penceresi', () => {
  it('görsel çözülür, sahne özgün ölçüyü taşır, başlangıçta Kaydet kapalı; araç Bulanıklaştır', async () => {
    const { stage } = await setup()
    expect(stage).toHaveAttribute('data-source', '800x400')
    expect(stage).toHaveAttribute('data-count', '0')
    expect(stage).toHaveAttribute('data-tool', 'pixelate')
    expect(stage).toHaveAccessibleName('Düzenlenen görsel, 800 × 400 piksel')
    expect(saveButton()).toBeDisabled()
    expect(toolButton('Bulanıklaştır')).toHaveAttribute('aria-pressed', 'true')
    // Odak sahnede (klavyeyle hemen kullanılabilir)
    await waitFor(() => expect(document.activeElement).toBe(stage))
    expect(decodeMock).toHaveBeenCalledTimes(1)
    expect(decodeMock.mock.calls[0][0]).toBeInstanceOf(File)
    // Bulanıklaştırma görsele işlenir notu her zaman görünür
    // Bulanıklaştırma kayıplıdır ama "geri döndürülemez" denmez; hassas bilgi için "Kapat" önerilir
    const note = document.querySelector('[data-slot="te-ann-note"]')
    expect(note).toHaveTextContent('kayıplıdır')
    expect(note).toHaveTextContent('“Kapat”')
    expect(note).not.toHaveTextContent('geri çıkarılamaz')
  })

  it('sürükleyerek bulanıklaştırma alanı çizilir, seçilir; Kaydet açılır', async () => {
    const { stage } = await setup()
    drag(stage, [100, 100], [300, 200])
    expect(stage).toHaveAttribute('data-count', '1')
    expect(stage).toHaveAttribute('data-selected', 'pixelate')
    expect(stage).toHaveAttribute('data-selected-rect', '100,100,200,100')
    expect(document.querySelectorAll('[data-handle]')).toHaveLength(8)
    expect(saveButton()).toBeEnabled()
  })

  it('eşiğin altındaki dokunuş bir şey çizmez; boşa dokunuş seçimi kaldırır', async () => {
    const { stage } = await setup()
    fireEvent.pointerDown(stage, at(50, 50))
    fireEvent.pointerMove(stage, at(51, 51))
    fireEvent.pointerUp(stage, at(51, 51))
    expect(stage).toHaveAttribute('data-count', '0')
    drag(stage, [100, 100], [300, 200])
    expect(stage).toHaveAttribute('data-selected', 'pixelate')
    fireEvent.pointerDown(stage, at(600, 350))
    fireEvent.pointerUp(stage, at(600, 350))
    expect(stage).not.toHaveAttribute('data-selected')
    expect(stage).toHaveAttribute('data-count', '1')
  })

  it('Ctrl+Z geri alır, Ctrl+Y ve Ctrl+Shift+Z yineler; düğmeler aynı işi yapar', async () => {
    const { stage } = await setup()
    drag(stage, [100, 100], [300, 200])
    drag(stage, [400, 100], [500, 300])
    expect(stage).toHaveAttribute('data-count', '2')
    fireEvent.keyDown(stage, { key: 'z', ctrlKey: true })
    expect(stage).toHaveAttribute('data-count', '1')
    fireEvent.keyDown(stage, { key: 'Z', metaKey: true })
    expect(stage).toHaveAttribute('data-count', '0')
    expect(saveButton()).toBeDisabled()
    fireEvent.keyDown(stage, { key: 'y', ctrlKey: true })
    expect(stage).toHaveAttribute('data-count', '1')
    fireEvent.keyDown(stage, { key: 'z', ctrlKey: true, shiftKey: true })
    expect(stage).toHaveAttribute('data-count', '2')
    fireEvent.click(screen.getByRole('button', { name: /Geri al/ }))
    expect(stage).toHaveAttribute('data-count', '1')
    fireEvent.click(screen.getByRole('button', { name: /Yinele/ }))
    expect(stage).toHaveAttribute('data-count', '2')
  })

  it('Delete seçili işaretlemeyi siler; ok tuşu taşır (Shift 10 piksel)', async () => {
    const { stage } = await setup()
    drag(stage, [100, 100], [300, 200])
    fireEvent.keyDown(stage, { key: 'ArrowRight' })
    expect(stage).toHaveAttribute('data-selected-rect', '101,100,200,100')
    fireEvent.keyDown(stage, { key: 'ArrowDown', shiftKey: true })
    expect(stage).toHaveAttribute('data-selected-rect', '101,110,200,100')
    fireEvent.keyDown(stage, { key: 'Delete' })
    expect(stage).toHaveAttribute('data-count', '0')
    expect(stage).not.toHaveAttribute('data-selected')
    // Taşıma + silme tek tek geri alınabilir
    fireEvent.keyDown(stage, { key: 'z', ctrlKey: true })
    expect(stage).toHaveAttribute('data-count', '1')
  })

  it('klavye: sahnede Enter seçili araçla ortaya işaretleme ekler ve seçer; Shift+Alt+ok boyutlandırır', async () => {
    const { stage } = await setup()
    expect(stage.getAttribute('aria-describedby') || '').not.toBe('')
    fireEvent.keyDown(stage, { key: 'Enter' })
    expect(stage).toHaveAttribute('data-count', '1')
    expect(stage).toHaveAttribute('data-selected', 'pixelate')
    // Kısa kenarın dörtte biri (400 / 4 = 100), ortada
    expect(stage).toHaveAttribute('data-selected-rect', '350,150,100,100')
    expect(saveButton()).toBeEnabled()
    fireEvent.keyDown(stage, { key: 'ArrowRight', shiftKey: true, altKey: true })
    expect(stage).toHaveAttribute('data-selected-rect', '350,150,110,100')
    fireEvent.keyDown(stage, { key: 'ArrowDown', shiftKey: true, altKey: true })
    expect(stage).toHaveAttribute('data-selected-rect', '350,150,110,110')
    // Düz ok hâlâ taşır
    fireEvent.keyDown(stage, { key: 'ArrowLeft' })
    expect(stage).toHaveAttribute('data-selected-rect', '349,150,110,110')
    // Basılı tutulan Enter ikinci işaretleme eklemez; ikinci basış ekler
    fireEvent.keyDown(stage, { key: 'Enter', repeat: true })
    expect(stage).toHaveAttribute('data-count', '1')
    fireEvent.keyDown(stage, { key: 'Enter' })
    expect(stage).toHaveAttribute('data-count', '2')
    // Boyutlandırma tek adımda geri alınabilir
    fireEvent.keyDown(stage, { key: 'z', ctrlKey: true })
    expect(stage).toHaveAttribute('data-count', '1')
  })

  it('klavye: Seç aracında Enter bir şey eklemez; "Ortaya ekle" düğmesi aynı işi yapar ve Seç aracında kapalıdır', async () => {
    const { stage } = await setup()
    const addBtn = document.querySelector('[data-slot="te-ann-add-center"]')
    expect(addBtn).toHaveTextContent('Ortaya ekle')
    expect(addBtn).toBeEnabled()
    fireEvent.click(toolButton('Kutu'))
    fireEvent.click(addBtn)
    expect(stage).toHaveAttribute('data-count', '1')
    expect(stage).toHaveAttribute('data-selected', 'box')
    expect(stage).toHaveAttribute('data-selected-rect', '350,150,100,100')
    await waitFor(() => expect(document.activeElement).toBe(stage))
    fireEvent.click(toolButton('Seç'))
    expect(addBtn).toBeDisabled()
    fireEvent.keyDown(stage, { key: 'Enter' })
    expect(stage).toHaveAttribute('data-count', '1')
  })

  it('klavye: yazı aracında Enter ortaya yazı ekler ve dokunmadaki gibi yazı alanını açıp odaklar', async () => {
    const { stage } = await setup()
    fireEvent.click(toolButton('Yazı'))
    stage.focus()
    fireEvent.keyDown(stage, { key: 'Enter' })
    const input = await screen.findByRole('textbox', { name: 'Yazı' })
    await waitFor(() => expect(document.activeElement).toBe(input))
    expect(stage).toHaveAttribute('data-selected', 'text')
    fireEvent.change(input, { target: { value: 'Gizlendi' } })
    expect(stage).toHaveAttribute('data-count', '1')
    expect(saveButton()).toBeEnabled()
  })

  it('düzenlenmiş görsel 5 MB sınırını aşarsa kaydederken küçültüleceği söylenir', async () => {
    const big = { name: 'out-aylik-grafik.png', type: 'image/png', size: 6 * 1024 * 1024 }
    exportMock.mockImplementation(async () => big)
    const { stage, onSave } = await setup()
    drag(stage, [100, 100], [300, 200])
    await act(async () => { fireEvent.click(saveButton()) })
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1))
    expect(onSave.mock.calls[0][0]).toBe(big)
    await screen.findByText(/5 MB sınırını aşıyor; yüklenirken boyutu küçültülecek/)
  })

  it('5 MB altındaki görsel için küçültme notu çıkmaz', async () => {
    const { stage, onSave } = await setup()
    drag(stage, [100, 100], [300, 200])
    await act(async () => { fireEvent.click(saveButton()) })
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1))
    expect(screen.queryByText(/sınırını aşıyor/)).toBeNull()
  })

  it('kutu aracı renk seçenekleriyle çizer; seçili kutunun rengi değiştirilebilir; Seç aracıyla taşınır', async () => {
    const { stage } = await setup()
    expect(document.querySelector('[data-slot="te-ann-color"]')).toBeNull()
    fireEvent.click(toolButton('Kutu'))
    expect(stage).toHaveAttribute('data-tool', 'box')
    const colors = document.querySelector('[data-slot="te-ann-color"]')
    expect(colors).toHaveAttribute('data-color', 'red')
    drag(stage, [200, 100], [400, 300])
    expect(stage).toHaveAttribute('data-selected', 'box')
    fireEvent.click(within(colors).getByRole('button', { name: 'Mavi' }))
    expect(document.querySelector('[data-slot="te-ann-color"]')).toHaveAttribute('data-color', 'blue')
    fireEvent.click(toolButton('Seç'))
    expect(stage).toHaveAttribute('data-selected', 'box')
    drag(stage, [300, 200], [350, 220])
    expect(stage).toHaveAttribute('data-selected-rect', '250,120,200,200')
    // Boyutlandırma: güneydoğu tutamağından
    const se = document.querySelector('[data-handle="se"]')
    fireEvent.pointerDown(se, at(450, 320))
    fireEvent.pointerMove(se, at(500, 360))
    fireEvent.pointerUp(se, at(500, 360))
    expect(stage).toHaveAttribute('data-selected-rect', '250,120,250,240')
  })

  it('ok aracı ok çizer; çok kısa ok eklenmez', async () => {
    const { stage } = await setup()
    fireEvent.click(toolButton('Ok'))
    drag(stage, [100, 100], [105, 103])
    expect(stage).toHaveAttribute('data-count', '0')
    drag(stage, [100, 100], [400, 250])
    expect(stage).toHaveAttribute('data-count', '1')
    expect(stage).toHaveAttribute('data-selected', 'arrow')
    expect(document.querySelectorAll('[data-handle]')).toHaveLength(2)
  })

  it('yazı aracı: görsele dokununca yazı alanı açılır ve odaklanır; yazılan metin işaretlemeye girer; Escape yazmayı bitirir', async () => {
    const { stage, onClose } = await setup()
    fireEvent.click(toolButton('Yazı'))
    expect(document.querySelector('[data-slot="te-ann-text-hint"]')).not.toBeNull()
    fireEvent.pointerDown(stage, at(200, 150))
    fireEvent.pointerUp(stage, at(200, 150))
    const input = await screen.findByRole('textbox', { name: 'Yazı' })
    await waitFor(() => expect(document.activeElement).toBe(input))
    // Boş yazı henüz "değişiklik" sayılmaz
    expect(saveButton()).toBeDisabled()
    fireEvent.change(input, { target: { value: 'Müşteri adı gizlendi' } })
    expect(stage).toHaveAttribute('data-selected', 'text')
    expect(stage).toHaveAttribute('data-count', '1')
    expect(saveButton()).toBeEnabled()
    // Yazı alanındaki Ctrl+Z tarayıcının metin geri alması kalır (işaretlemeyi geri almaz)
    fireEvent.keyDown(input, { key: 'z', ctrlKey: true })
    expect(stage).toHaveAttribute('data-count', '1')
    fireEvent.keyDown(input, { key: 'Escape' })
    await waitFor(() => expect(document.activeElement).toBe(stage))
    expect(onClose).not.toHaveBeenCalled()
    expect(screen.getByRole('dialog')).toBeInTheDocument()
  })

  it('boş bırakılan yazı başka yere geçince iz bırakmadan düşer', async () => {
    const { stage } = await setup()
    fireEvent.click(toolButton('Yazı'))
    fireEvent.pointerDown(stage, at(200, 150))
    fireEvent.pointerUp(stage, at(200, 150))
    await screen.findByRole('textbox', { name: 'Yazı' })
    fireEvent.click(toolButton('Bulanıklaştır'))
    expect(stage).toHaveAttribute('data-count', '0')
    expect(screen.queryByRole('textbox', { name: 'Yazı' })).toBeNull()
    expect(screen.getByRole('button', { name: /Geri al/ })).toBeDisabled()
  })

  it('değişiklik yokken Vazgeç ve Escape doğrudan kapatır', async () => {
    const { stage, onClose } = await setup()
    fireEvent.click(document.querySelector('[data-slot="te-ann-cancel"]'))
    expect(onClose).toHaveBeenCalledTimes(1)
    fireEvent.keyDown(stage, { key: 'Escape' })
    expect(onClose).toHaveBeenCalledTimes(2)
  })

  it('değişiklik varken kapatmak onay ister: "Düzenlemeye dön" kalır, "Kaydetmeden çık" kapatır; Escape onayı kapatır', async () => {
    const { stage, onClose } = await setup()
    drag(stage, [100, 100], [300, 200])
    fireEvent.click(document.querySelector('[data-slot="te-ann-cancel"]'))
    const confirm = document.querySelector('[data-slot="te-ann-discard-confirm"]')
    expect(confirm).toHaveTextContent('Düzenleme kaydedilmedi')
    expect(onClose).not.toHaveBeenCalled()
    await waitFor(() => expect(document.activeElement).toBe(document.querySelector('[data-slot="te-ann-discard-keep"]')))
    // Onay açıkken kaydedilemez ve çizilemez
    expect(saveButton()).toBeDisabled()
    fireEvent.click(document.querySelector('[data-slot="te-ann-discard-keep"]'))
    expect(document.querySelector('[data-slot="te-ann-discard-confirm"]')).toBeNull()
    // Escape: önce onay açılır, ikinci Escape onayı kapatır
    fireEvent.keyDown(stage, { key: 'Escape' })
    expect(document.querySelector('[data-slot="te-ann-discard-confirm"]')).not.toBeNull()
    fireEvent.keyDown(document.activeElement, { key: 'Escape' })
    expect(document.querySelector('[data-slot="te-ann-discard-confirm"]')).toBeNull()
    expect(onClose).not.toHaveBeenCalled()
    // Kapat düğmesi de onay ister; "Kaydetmeden çık" kapatır
    fireEvent.click(screen.getByRole('button', { name: 'Düzenleyiciyi kapat' }))
    fireEvent.click(document.querySelector('[data-slot="te-ann-discard-yes"]'))
    expect(onClose).toHaveBeenCalledTimes(1)
  })

  it('Kaydet: özgün görsel + işaretlemeler dışa aktarılır, onSave File alır', async () => {
    const { stage, onSave } = await setup()
    drag(stage, [100, 100], [300, 200])
    fireEvent.click(toolButton('Kutu'))
    drag(stage, [400, 100], [600, 300])
    await act(async () => { fireEvent.click(saveButton()) })
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1))
    expect(exportMock).toHaveBeenCalledTimes(1)
    const [dec, list, opts] = exportMock.mock.calls[0]
    expect(dec.width).toBe(W)
    expect(list.map((a) => a.kind)).toEqual(['pixelate', 'box'])
    expect(list[0]).toMatchObject({ x: 100, y: 100, w: 200, h: 100 })
    expect(opts).toEqual({ type: 'image/png', fileName: 'aylik-grafik.png' })
    const sent = onSave.mock.calls[0][0]
    expect(sent).toBeInstanceOf(File)
    expect(sent.name).toBe('out-aylik-grafik.png')
    expect(document.querySelector('[data-slot="te-ann-error"]')).toBeNull()
  })

  it('yükleme başarısızsa pencere açık kalır, sunucu iletisi gösterilir, düzenleme kaybolmaz; yeniden kaydet aynı dosyayı yollar', async () => {
    const onSave = vi.fn()
      .mockResolvedValueOnce({ ok: false, message: 'Görsel yüklenemedi: kilit çakışması sürdü, birkaç saniye sonra yeniden deneyin.' })
      .mockResolvedValueOnce({ ok: false })
    const { stage, onClose } = await setup({ onSave })
    drag(stage, [100, 100], [300, 200])
    await act(async () => { fireEvent.click(saveButton()) })
    const err = await waitFor(() => {
      const el = document.querySelector('[data-slot="te-ann-error"]')
      if (!el) throw new Error('hata yok')
      return el
    })
    expect(err).toHaveTextContent('kilit çakışması sürdü')
    expect(onClose).not.toHaveBeenCalled()
    expect(stage).toHaveAttribute('data-count', '1')
    expect(saveButton()).toBeEnabled()
    await act(async () => { fireEvent.click(saveButton()) })
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(2))
    // İşaretlemeler değişmediği için dışa aktarım yinelenmez; aynı dosya yeniden gönderilir
    expect(exportMock).toHaveBeenCalledTimes(1)
    expect(onSave.mock.calls[1][0]).toBe(onSave.mock.calls[0][0])
    // İleti verilmeyen başarısızlıkta genel metin
    await waitFor(() => expect(document.querySelector('[data-slot="te-ann-error"]')).toHaveTextContent('düzenlemeniz bu pencerede duruyor'))
  })

  it('onSave hata fırlatırsa da pencere açık kalır', async () => {
    const onSave = vi.fn(async () => { throw new Error('ZQX-iç-ayrıntı') })
    const { stage, onClose } = await setup({ onSave })
    drag(stage, [100, 100], [300, 200])
    await act(async () => { fireEvent.click(saveButton()) })
    await waitFor(() => expect(document.querySelector('[data-slot="te-ann-error"]')).not.toBeNull())
    expect(onClose).not.toHaveBeenCalled()
    expect(document.querySelector('[data-slot="te-ann-error"]')).not.toHaveTextContent('ZQX')
  })

  it('bulanıklaştırma uygulanamazsa görsel gönderilmez ve neden söylenir', async () => {
    exportMock.mockImplementation(async () => { throw new AnnotateError('pixelate') })
    const { stage, onSave } = await setup()
    drag(stage, [100, 100], [300, 200])
    await act(async () => { fireEvent.click(saveButton()) })
    await waitFor(() => expect(document.querySelector('[data-slot="te-ann-error"]')).toHaveTextContent('hassas bilgi açıkta kalmasın'))
    expect(onSave).not.toHaveBeenCalled()
    expect(saveButton()).toBeEnabled()
  })

  it('kaydederken düğmeler kilitlenir ve ikinci basış yeni gönderim yapmaz', async () => {
    let finish
    const onSave = vi.fn(() => new Promise((r) => { finish = r }))
    const { stage } = await setup({ onSave })
    drag(stage, [100, 100], [300, 200])
    await act(async () => { fireEvent.click(saveButton()) })
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1))
    expect(document.querySelector('[data-slot="te-ann-dialog"]')).toHaveAttribute('data-saving', 'true')
    expect(saveButton()).toBeDisabled()
    expect(saveButton()).toHaveTextContent('Kaydediliyor')
    expect(document.querySelector('[data-slot="te-ann-cancel"]')).toBeDisabled()
    fireEvent.click(saveButton())
    // Kaydederken Escape kapatmaz
    fireEvent.keyDown(stage, { key: 'Escape' })
    expect(document.querySelector('[data-slot="te-ann-discard-confirm"]')).toBeNull()
    await act(async () => { finish({ ok: true }) })
    expect(onSave).toHaveBeenCalledTimes(1)
  })

  it('görsel çözülemezse hata söylenir, araç çubuğu gelmez; kapatmak onay istemez', async () => {
    decodeMock.mockImplementation(async () => { throw new AnnotateError('decode') })
    const onClose = vi.fn()
    render(<ImageAnnotateDialog file={FILE()} image={IMAGE} label="Grafik" onSave={vi.fn()} onClose={onClose} />)
    await waitFor(() => expect(document.querySelector('[data-slot="te-ann-decode-error"]')).toHaveTextContent('tarayıcıda açılamadı'))
    expect(document.querySelector('[data-slot="te-ann-toolbar"]')).toBeNull()
    expect(document.querySelector('[data-slot="te-ann-stage"]')).toBeNull()
    expect(saveButton()).toBeDisabled()
    fireEvent.click(screen.getByRole('button', { name: 'Düzenleyiciyi kapat' }))
    expect(onClose).toHaveBeenCalledTimes(1)
  })

  it('pencere kapanınca çözülen görsel bırakılır', async () => {
    const { view } = await setup()
    view.unmount()
    expect(closeFn).toHaveBeenCalled()
  })
})
