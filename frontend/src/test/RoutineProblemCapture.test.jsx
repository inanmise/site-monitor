import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { useState } from 'react'
import { render, screen, fireEvent, waitFor, within, act } from './test-utils.jsx'

/**
 * Nöbet rutini SORUN GÖRSELLERİ — kanal raporunun görsel yaklaşımı (2026-12-03, kullanıcı isteği: "Teknik Hata Raporları
 * görsele nasıl bir yaklaşım yapıyorsa nöbet rutinleri sayfası da benzer bir yaklaşım sergilesin"). Pinlenenler:
 *  - kayıtlı sorun ve yeni sorun kutusu kanal raporu yuvasının AYNI üç eşit düğmesini AYNI sırada çizer (Görsel yükle ·
 *    Ekrandan al · Panodan yapıştır; aynı sınıflar, aynı ızgara);
 *  - alan odaklanabilir, Ctrl/⌘+V yüklenir; "Panodan yapıştır" panoyu okur, ret ham hata değil kısayolu söyler;
 *  - "Ekrandan al" paylaşımı başlatır, kırpma penceresinde seçilen alan `sorun-ekran-…png` adıyla AYNI yükleme yolundan gider;
 *    ikinci alan seçici açmadan o anki kareyi alır; Durdur paylaşımı kapatır;
 *  - salt okunur / telefon / desteklemeyen tarayıcı: bozuk düğme yok; dolu sorunda yapıştırma sınırı söyler.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: {
      uploadProblemImage: vi.fn(),
      deleteProblemImage: vi.fn(),
      createProblem: vi.fn(),
      problemImageUrl: (id, imageId) => `/api/oncall-routines/problems/${id}/images/${imageId}`,
    },
  }),
}))
vi.mock('../components/techerror/imagePrep.js', async (importOriginal) => {
  const mod = await importOriginal()
  return { ...mod, prepareImage: vi.fn() }
})
vi.mock('../components/techerror/capture/frameReader.js', async (importOriginal) => {
  const mod = await importOriginal()
  return {
    ...mod,
    attachVideo: vi.fn(async () => ({ pause: () => {}, srcObject: null })),
    readVideoFrame: vi.fn(),
    cropFrameToFile: vi.fn(),
    releaseFrame: vi.fn(),
    startLivePaint: vi.fn(() => () => {}),
    frameUniform: vi.fn(() => false),
  }
})
import { api } from '../api/client'
import { prepareImage } from '../components/techerror/imagePrep.js'
import { cropFrameToFile, readVideoFrame } from '../components/techerror/capture/frameReader.js'
import { captureSession } from '../components/techerror/capture/captureSession.js'
import { CaptureSessionChip } from '../components/techerror/capture/CaptureParts.jsx'
import { MAIN_ACTION_GRID, SLOT_ACTION_CLASS } from '../components/techerror/capture/SlotCapture.jsx'
import { emitSessionReset } from '../utils/sessionResetBus.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { TR } from '../i18n/tr.js'
import ProblemImages, {
  PROBLEM_CAPTURE_SLOTS, pasteKey, problemCaptureTexts, problemShortLabel, withImage,
} from '../components/oncallroutine/ProblemImages.jsx'
import { ProblemComposer } from '../components/oncallroutine/ProblemComposer.jsx'

const or = () => api.oncallRoutines
const tx = (key, ...args) => args.reduce((s, a, i) => s.split(`{${i}}`).join(String(a)), TR[key])
const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const slots = (name, root = document) => [...root.querySelectorAll(`[data-slot="${name}"]`)]
const png = (name = 'image.png') => new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], name, { type: 'image/png' })
const META = (id) => ({ id, width: 1200, height: 800, size_bytes: 182311, content_type: 'image/png' })
const imageItem = (file) => ({ kind: 'file', type: file.type, getAsFile: () => file })
const NOTE = 'Kart limit hatası Qlik panosunda arttı'
const LABEL = `${TR['or.prob.generalLabel']} — ${NOTE}`

function problem(extra = {}) {
  return { id: 55, can_edit: true, images: [], note: NOTE, ...extra }
}
function Harness({ initial, canWork = true, onChangeSpy }) {
  const [p, setP] = useState(initial)
  return (
    <>
      <CaptureSessionChip />
      <ProblemImages problem={p} canWork={canWork} onChange={(next) => { onChangeSpy?.(next); setP(next) }} />
    </>
  )
}
function renderImages({ initial = problem(), canWork = true } = {}) {
  const onChange = vi.fn()
  const view = render(<Harness initial={initial} canWork={canWork} onChangeSpy={onChange} />)
  return { ...view, onChange }
}
/** Ana eylem düğmelerinin görünen adları, DOM sırasıyla (ekran okuyucu eki atılır). */
function mainActions(root) {
  const row = slot('or-problem-image-main-actions', root)
  return [...row.querySelectorAll('button')].map((b) => b.textContent.split(':')[0].trim())
}

function fakeStream(label = 'Qlik Sense — Kanal Raporu') {
  const listeners = {}
  const track = {
    label, kind: 'video', stop: vi.fn(),
    addEventListener: (ev, fn) => { (listeners[ev] ||= []).push(fn) },
    getSettings: () => ({ displaySurface: 'window' }),
    fire: (ev) => (listeners[ev] || []).forEach((fn) => fn()),
  }
  return { track, getTracks: () => [track], getVideoTracks: () => [track] }
}

let stream
let md
beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  prepareImage.mockImplementation(async (file) => ({ file, info: {} }))
  or().uploadProblemImage.mockImplementation(async (_id, file) => ({ success: true, data: { image: { ...META(900), file_name: file.name } } }))
  stream = fakeStream()
  md = { getDisplayMedia: vi.fn(async () => stream) }
  Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: md })
  navigator.clipboard.read = vi.fn()
  readVideoFrame.mockImplementation(async () => ({ width: 1600, height: 900, canvas: document.createElement('canvas'), uniform: false }))
  cropFrameToFile.mockImplementation(async (_f, rect, name) => new File([new Uint8Array(rect.w)], name, { type: 'image/png' }))
})
afterEach(() => {
  captureSession.stop('test')
  delete navigator.mediaDevices
  delete navigator.clipboard.read
  window.innerWidth = 1024
})

describe('yardımcılar', () => {
  it('problemShortLabel: görevin adı ya da "Genel sorun" + notun ilk satırından kesit (48 karakter, "…")', () => {
    const t = (k) => TR[k]
    expect(problemShortLabel({ task_title: 'Qlik panosu', note: '' }, t)).toBe('Qlik panosu')
    expect(problemShortLabel({ note: '\n  İlk satır  \nikinci' }, t)).toBe(`${TR['or.prob.generalLabel']} — İlk satır`)
    const long = 'a'.repeat(60)
    expect(problemShortLabel({ task_title: 'X', note: long }, t)).toBe(`X — ${'a'.repeat(48)}…`)
  })

  it('withImage: aynı kimlik ikinci kez eklenmez (eşitleme okuması önce getirdiyse); yeni kimlik sona eklenir', () => {
    const list = [META(1)]
    expect(withImage(list, META(1))).toBe(list)
    expect(withImage(list, META(2)).map((i) => i.id)).toEqual([1, 2])
    expect(withImage(null, META(3)).map((i) => i.id)).toEqual([3])
    expect(withImage(list, null)).toBe(list)
  })

  it('problemCaptureTexts: "yuva" demez; dolu alanda meşgul metni sınırı söyler; data-slot adları kendi önekiyle', () => {
    const t = (k, ...a) => `${k}|${a.join(',')}`
    const keys = { paste: 'Ctrl+V', snip: 'Win+Shift+S' }
    let full = false
    const texts = problemCaptureTexts(() => full)
    expect(texts.zoneLabel(t, keys, 'L')).toBe('or.cap.zoneLabel|L,Ctrl+V')
    expect(texts.pasteBusy(t)).toBe('or.cap.pasteBusy|')
    full = true
    expect(texts.pasteBusy(t)).toBe('or.prob.imgLimit|4')
    expect(texts.snipUnsupported(t, keys)).toBe('or.cap.snipUnsupported|Win+Shift+S,Ctrl+V')
    for (const k of ['zoneLabel', 'pasteBusy', 'clipEmpty', 'clipDenied', 'clipFailed', 'snipUnsupported', 'pasteInline']) {
      expect(typeof texts[k]).toBe('function')
    }
    for (const v of Object.values(PROBLEM_CAPTURE_SLOTS)) expect(v.startsWith('or-problem-')).toBe(true)
    for (const k of ['or.cap.zoneLabel', 'or.cap.pasteBusy', 'or.cap.snipUnsupported', 'or.cap.pasteInline']) {
      expect(TR[k].toLocaleLowerCase('tr')).not.toContain('yuva')
    }
  })
})

describe('kayıtlı sorun — üç eşit düğme', () => {
  it('kanal raporu yuvasının AYNI üç düğmesi AYNI sırada, aynı sınıflarla ve aynı ızgarayla', () => {
    renderImages()
    const root = slot('or-problem-images')
    expect(mainActions(root)).toEqual([TR['or.prob.imgAdd'], 'Ekrandan al', 'Panodan yapıştır'])
    expect(TR['or.prob.imgAdd']).toBe('Görsel yükle')
    for (const b of slot('or-problem-image-main-actions', root).querySelectorAll('button')) {
      for (const token of SLOT_ACTION_CLASS.split(' ')) expect(b.className.split(' ')).toContain(token)
    }
    const grid = slot('or-problem-image-main-actions', root)
    for (const token of MAIN_ACTION_GRID[3].split(' ')) expect(grid.className.split(' ')).toContain(token)
    expect(slot('or-problem-image-actions', root)).toHaveAttribute('data-count', '3')
    expect(slot('or-problem-image-snip', root)).not.toBeNull()
    expect(slot('or-problem-image-paste', root)).not.toBeNull()
    // Ekran okuyucu adı sorunu söyler
    expect(screen.getByRole('button', { name: `Ekrandan al: ${LABEL}` })).toBeInTheDocument()
  })

  it('alan odaklanabilir bir gruptur (adı sorunu ve kısayolu söyler); içindeki düğmeden yapıştırma da alana gelir', async () => {
    renderImages()
    const root = slot('or-problem-images')
    expect(root).toHaveAttribute('tabindex', '0')
    expect(screen.getByRole('group', { name: tx('or.cap.zoneLabel', LABEL, pasteKey()) })).toBe(root)
    const btn = slot('or-problem-image-add', root)
    fireEvent.paste(btn, { clipboardData: { items: [imageItem(png())], types: ['Files'] } })
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(1))
    const sent = prepareImage.mock.calls[0][0]
    expect(sent.name).toMatch(/^sorun-pano-\d{8}-\d{6}\.png$/)
    expect(or().uploadProblemImage).toHaveBeenCalledWith(55, sent, expect.anything())
    await waitFor(() => expect(slots('or-problem-image')).toHaveLength(1))
  })

  it('"Panodan yapıştır" panoyu okur ve yükler; izin yoksa kısayolu söyleyen not (ham tarayıcı hatası yok)', async () => {
    const file = png()
    navigator.clipboard.read = vi.fn(async () => [{ types: ['image/png'], getType: async () => file }])
    renderImages()
    await act(async () => { fireEvent.click(slot('or-problem-image-paste')) })
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(1))
    navigator.clipboard.read = vi.fn(async () => { throw Object.assign(new Error('Read permission denied.'), { name: 'NotAllowedError' }) })
    await act(async () => { fireEvent.click(slot('or-problem-image-paste')) })
    const note = await waitFor(() => {
      const n = slot('or-problem-capture-note')
      expect(n).not.toBeNull()
      return n
    })
    expect(note.textContent).toBe(tx('or.prob.clipDenied', 'Ctrl+V'))
    expect(note.textContent).not.toContain('permission denied')
  })

  it('"Ekrandan al": paylaşım başlar, çip görünür; kırpılan alan "sorun-ekran-…png" adıyla AYNI yükleme yolundan gider', async () => {
    renderImages()
    fireEvent.click(screen.getByRole('button', { name: `Ekrandan al: ${LABEL}` }))
    const dlg = await screen.findByRole('dialog', { name: `Ekrandan al: ${LABEL}` })
    expect(md.getDisplayMedia).toHaveBeenCalledTimes(1)
    // Paylaşım çubuğu: başlık + paylaşım satırı (kaynak adı)
    expect(slot('te-cap-chip')).toHaveTextContent('Ekran paylaşımı açık')
    expect(slot('te-cap-share-label')).toHaveTextContent('Qlik Sense — Kanal Raporu')
    fireEvent.click(within(dlg).getByRole('button', { name: /Bu alanı yükle/ }))
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(1))
    expect(cropFrameToFile).toHaveBeenCalledWith(expect.objectContaining({ width: 1600, height: 900 }),
      expect.objectContaining({ x: 0, y: 0, w: 1600, h: 900 }), expect.stringMatching(/^sorun-ekran-\d{8}-\d{6}\.png$/))
    expect(prepareImage.mock.calls[0][0].name).toMatch(/^sorun-ekran-/)
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    await waitFor(() => expect(slots('or-problem-image')).toHaveLength(1))
  })

  it('ikinci "Ekrandan al" seçici AÇMADAN o anki kareyi alır; Vazgeç yüklemez; Durdur paylaşımı kapatır, çip kalkar', async () => {
    renderImages()
    fireEvent.click(screen.getByRole('button', { name: /Ekrandan al/ }))
    let dlg = await screen.findByRole('dialog')
    fireEvent.click(within(dlg).getByRole('button', { name: 'Vazgeç' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    fireEvent.click(screen.getByRole('button', { name: /Ekrandan al/ }))
    dlg = await screen.findByRole('dialog')
    expect(md.getDisplayMedia).toHaveBeenCalledTimes(1)
    expect(readVideoFrame).toHaveBeenCalledTimes(2)
    fireEvent.click(within(dlg).getByRole('button', { name: 'Vazgeç' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
    fireEvent.click(screen.getAllByRole('button', { name: /Durdur/ })[0])
    expect(stream.track.stop).toHaveBeenCalled()
    await waitFor(() => expect(slot('te-cap-chip')).toBeNull())
  })

  it('çıkış / oturum sıfırlama paylaşımı kapatır', async () => {
    renderImages()
    fireEvent.click(screen.getByRole('button', { name: /Ekrandan al/ }))
    const dlg = await screen.findByRole('dialog')
    fireEvent.click(within(dlg).getByRole('button', { name: 'Vazgeç' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    act(() => emitSessionReset())
    expect(stream.track.stop).toHaveBeenCalled()
    await waitFor(() => expect(slot('te-cap-chip')).toBeNull())
  })

  it('4 görsel dolu: düğme satırı yok; Ctrl+V sınırı söyler, yüklemez (soruna asla 5. görsel gitmez)', async () => {
    renderImages({ initial: problem({ images: [META(1), META(2), META(3), META(4)] }) })
    expect(slot('or-problem-image-main-actions')).toBeNull()
    await act(async () => {
      fireEvent.paste(slot('or-problem-images'), { clipboardData: { items: [imageItem(png())], types: ['Files'] } })
    })
    await waitFor(() => expect(slot('or-problem-image-problem')?.textContent).toContain(tx('or.prob.imgLimit', 4)))
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
  })
})

describe('görünürlük', () => {
  it('salt okunur (can_edit false): düğme yok, alan odaklanmaz, yapıştırma yüklemez', async () => {
    renderImages({ initial: problem({ can_edit: false, images: [META(1)] }) })
    const root = slot('or-problem-images')
    expect(root).not.toHaveAttribute('tabindex')
    expect(screen.queryByRole('button', { name: /Ekrandan al|Panodan yapıştır|Görsel yükle/ })).toBeNull()
    fireEvent.paste(root, { clipboardData: { items: [imageItem(png())], types: ['Files'] } })
    await new Promise((r) => setTimeout(r, 20))
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
  })

  it('yazma yetkisi yoksa (canWork false) aynı: yalnız görüntüleme', () => {
    renderImages({ initial: problem({ images: [META(1)] }), canWork: false })
    expect(slot('or-problem-image-main-actions')).toBeNull()
    expect(slot('or-problem-images')).not.toHaveAttribute('tabindex')
  })

  it('telefonda "Ekrandan al" yok; pano arayüzü varsa "Panodan yapıştır" var (iki eşit düğme)', () => {
    window.innerWidth = 390
    renderImages()
    expect(screen.queryByRole('button', { name: /Ekrandan al/ })).toBeNull()
    expect(mainActions(slot('or-problem-images'))).toEqual([TR['or.prob.imgAdd'], 'Panodan yapıştır'])
    expect(slot('or-problem-image-actions')).toHaveAttribute('data-count', '2')
  })

  it('ekran paylaşımı ve pano arayüzü olmayan tarayıcı: bozuk düğme yok, yalnız "Görsel yükle"', () => {
    delete navigator.mediaDevices
    delete navigator.clipboard.read
    renderImages()
    expect(mainActions(slot('or-problem-images'))).toEqual([TR['or.prob.imgAdd']])
    expect(slot('or-problem-image-actions')).toHaveAttribute('data-count', '1')
  })
})

describe('yeni sorun kutusu', () => {
  function renderComposer(props = {}) {
    return render(<><CaptureSessionChip /><ProblemComposer teamId="7" date="2026-12-03" autoFocus={false} {...props} /></>)
  }

  it('aynı üç düğme aynı sırada; alana yapıştırılan görsel sıraya girer (kayıttan sonra yüklenir)', async () => {
    renderComposer()
    const zone = slot('or-problem-composer-images')
    expect(mainActions(zone)).toEqual([TR['or.prob.imgAdd'], 'Ekrandan al', 'Panodan yapıştır'])
    expect(zone).toHaveAttribute('tabindex', '0')
    await act(async () => {
      fireEvent.paste(zone, { clipboardData: { items: [imageItem(png())], types: ['Files'] } })
    })
    await waitFor(() => expect(slots('or-problem-queued-image')).toHaveLength(1))
    expect(prepareImage.mock.calls[0][0].name).toMatch(/^sorun-pano-/)
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
  })

  it('"Ekrandan al" ile kırpılan alan sıraya girer; adı görevin adını söyler', async () => {
    renderComposer({ item: { task_id: 3, period_kind: 'DAY', period_key: '2026-12-03', title: 'Qlik panosu', state: 'PENDING' } })
    const name = tx('or.cap.newProblem', 'Qlik panosu')
    fireEvent.click(screen.getByRole('button', { name: `Ekrandan al: ${name}` }))
    const dlg = await screen.findByRole('dialog', { name: `Ekrandan al: ${name}` })
    fireEvent.click(within(dlg).getByRole('button', { name: /Bu alanı yükle/ }))
    await waitFor(() => expect(slots('or-problem-queued-image')).toHaveLength(1))
    expect(prepareImage.mock.calls[0][0].name).toMatch(/^sorun-ekran-/)
  })

  it('4 görsel sıradayken düğmeler kapalı; alana yapıştırma sınırı söyler', async () => {
    renderComposer()
    const zone = slot('or-problem-composer-images')
    for (let i = 0; i < 4; i++) {
      await act(async () => {
        fireEvent.paste(zone, { clipboardData: { items: [imageItem(png(`g${i}.png`))], types: ['Files'] } })
      })
    }
    await waitFor(() => expect(slots('or-problem-queued-image')).toHaveLength(4))
    expect(slot('or-problem-image-add')).toBeDisabled()
    expect(screen.getByRole('button', { name: /Ekrandan al/ })).toBeDisabled()
    fireEvent.paste(zone, { clipboardData: { items: [imageItem(png())], types: ['Files'] } })
    await waitFor(() => expect(slot('or-problem-capture-note')?.textContent).toBe(tx('or.prob.imgLimit', 4)))
    expect(slots('or-problem-queued-image')).toHaveLength(4)
  })

  // İnceleme 2026-12-03: React olayları portaldan React ağacı boyunca kabarır — kırpma penceresindeki tuş / yapıştırma
  // yazma kutusunun işleyicilerine ulaşmamalı (pencere kutunun kardeşi + `inRoot` denetimi)
  it('kırpma penceresindeki Escape yalnız pencereyi kapatır; yazma kutusu açık kalır (kapatma istenmez)', async () => {
    const onClose = vi.fn()
    renderComposer({ onClose })
    fireEvent.click(screen.getByRole('button', { name: /^Ekrandan al/ }))
    const dlg = await screen.findByRole('dialog')
    fireEvent.keyDown(slot('te-cap-stage', dlg), { key: 'Escape' })
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
    await new Promise((r) => setTimeout(r, 20))
    expect(onClose).not.toHaveBeenCalled()
    expect(slot('or-problem-composer')).not.toBeNull()
    expect(screen.queryByText(TR['or.prob.discardTitle'])).toBeNull()
  })

  it('kırpma alanında Ctrl+Enter kırpmayı onaylar ama sorunu KAYDETMEZ (kırpılan görsel sıraya girer)', async () => {
    or().createProblem.mockResolvedValue({ success: true, data: { problem: { id: 77, images: [] } } })
    renderComposer()
    fireEvent.change(slot('or-problem-note'), { target: { value: 'Kart limit hatası arttı' } })
    fireEvent.click(screen.getByRole('button', { name: /^Ekrandan al/ }))
    const dlg = await screen.findByRole('dialog')
    fireEvent.keyDown(slot('te-cap-stage', dlg), { key: 'Enter', ctrlKey: true })
    await waitFor(() => expect(slots('or-problem-queued-image')).toHaveLength(1))
    await new Promise((r) => setTimeout(r, 20))
    expect(or().createProblem).not.toHaveBeenCalled()
    expect(slot('or-problem-composer')).toHaveAttribute('data-phase', 'form')
  })

  it('kırpma penceresinde yapılan yapıştırma yazma kutusunun sırasına görsel eklemez', async () => {
    renderComposer()
    fireEvent.click(screen.getByRole('button', { name: /^Ekrandan al/ }))
    const dlg = await screen.findByRole('dialog')
    await act(async () => {
      fireEvent.paste(slot('te-cap-stage', dlg), { clipboardData: { items: [imageItem(png())], types: ['Files'] } })
    })
    await new Promise((r) => setTimeout(r, 20))
    expect(slots('or-problem-queued-image')).toHaveLength(0)
    expect(prepareImage).not.toHaveBeenCalled()
  })

  it('yazı alanına yapıştırılan görsel de sıraya girer (alanın dışından), metin yapıştırması tarayıcıya bırakılır', async () => {
    renderComposer()
    const ta = slot('or-problem-note')
    await act(async () => {
      fireEvent.paste(ta, { clipboardData: { items: [imageItem(png())], files: [], types: ['Files'] } })
    })
    await waitFor(() => expect(slots('or-problem-queued-image')).toHaveLength(1))
  })
})
