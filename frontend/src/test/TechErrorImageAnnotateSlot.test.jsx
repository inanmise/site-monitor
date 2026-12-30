import { describe, it, expect, vi, beforeEach, afterEach, afterAll } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { channel, overview, reportResponse, openAllSections } from './helpers/techErrorFixtures.js'

// Görsel düzenleme (2026-12-25, paket C) — yuva bütünleşmesi: "Düzenle" yalnız düzenleyebilene, ana eylem ızgarasının
// DIŞINDA; düzenleyici tembel parça olarak açılır, kayıt yuvanın OLAĞAN yükleme yolundan gider (tarayıcıda hazırlama +
// yükleme) ve asıl görsel için "Geri al" sunulur; kayıt olmazsa pencere AÇIK kalır. jsdom'da tuval yok: çözme / dışa
// aktarma taklit edilir (AnnotateError gerçek kalır).
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    techErrors: {
      overview: vi.fn(), reports: vi.fn(), report: vi.fn(), template: vi.fn(), saveReport: vi.fn(), uploadImage: vi.fn(),
      deleteImage: vi.fn(), imageUrl: (id) => `/api/tech-error-reports/images/${id}`,
    },
  }),
}))
vi.mock('../components/techerror/imagePrep.js', async (importOriginal) => {
  const mod = await importOriginal()
  return { ...mod, prepareImage: vi.fn() }
})
const { decodeMock, exportMock } = vi.hoisted(() => ({ decodeMock: vi.fn(), exportMock: vi.fn() }))
vi.mock('../components/techerror/annotate/annotateCanvas.js', async (importOriginal) => {
  const orig = await importOriginal()
  return { ...orig, decodeImage: decodeMock, exportImage: exportMock, makePreviewBase: () => null, drawPreview: () => {},
    measureText: () => null }
})
import { api } from '../api/client'
import { prepareImage } from '../components/techerror/imagePrep.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import TechErrorReportsPage from '../components/techerror/TechErrorReportsPage.jsx'

const te = () => api.techErrors
const TITLE = 'Mobil Kanalı Teknik Hata Mesajları - Eylül 2026'
const LABEL = 'Mobil Kanalı Ay Bazlı Toplam İşlem Adetleri'
const PNG = [0x89, 0x50, 0x4e, 0x47]
const IMG = { id: 501, slot_id: 'monthly-tx', file_name: 'eski-grafik.png', width: 800, height: 400, size_bytes: 4, content_type: 'image/png' }
const ok = (slotId, file, id) => ({ success: true, data: { id, slot_id: slotId, file_name: file.name, width: 800, height: 400, size_bytes: 4 } })
const slotEl = () => document.querySelector('[data-slot-id="monthly-tx"]')
const editBtn = () => slotEl()?.querySelector('[data-slot="te-image-edit"]') ?? null
const annDialog = () => document.querySelector('[data-slot="te-ann-dialog"]')
const undoButton = () => screen.queryByRole('button', { name: 'Geri al' })

let realFetch
beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  openAllSections()
  window.history.replaceState({}, '', '/?tab=channelreports&te_view=report&te_ch=10&te_rep=100')
  te().overview.mockResolvedValue(overview())
  te().reports.mockImplementation(async (id) => ({ success: true, data: { channel: channel(Number(id), 'Mobil'), reports: [],
    default_period: { year: 2026, month: 9 } } }))
  prepareImage.mockImplementation(async (file) => ({ file, info: {} }))
  decodeMock.mockImplementation(async () => ({ source: {}, width: 800, height: 400, close: () => {} }))
  exportMock.mockImplementation(async () => new File([new Uint8Array([9, 9, 9])], 'eski-grafik-duzenlendi.png', { type: 'image/png' }))
  realFetch = globalThis.fetch
  globalThis.fetch = vi.fn(async () => ({ ok: true, status: 200, blob: async () => new Blob([new Uint8Array(PNG)], { type: 'image/png' }) }))
})
afterEach(() => {
  globalThis.fetch = realFetch
})
// sonner kapanan bildirimi 200 ms sonra kaldırır; jsdom söküldükten sonra çalışmasın
afterAll(async () => { await new Promise((r) => setTimeout(r, 300)) })

async function openPage(response) {
  te().report.mockResolvedValue(response)
  render(<TechErrorReportsPage />)
  await screen.findByRole('heading', { name: TITLE })
}

async function openEditorAndDraw() {
  fireEvent.click(editBtn())
  const dlg = await screen.findByRole('dialog', { name: `Görseli düzenle: ${LABEL}` })
  const stage = await waitFor(() => {
    const el = dlg.querySelector('[data-slot="te-ann-stage"]')
    if (!el) throw new Error('sahne yok')
    return el
  })
  stage.getBoundingClientRect = () => ({ left: 0, top: 0, width: 800, height: 400, right: 800, bottom: 400, x: 0, y: 0 })
  const p = (x, y) => ({ clientX: x, clientY: y, pointerId: 1, pointerType: 'mouse', button: 0 })
  fireEvent.pointerDown(stage, p(100, 100))
  fireEvent.pointerMove(stage, p(200, 150))
  fireEvent.pointerUp(stage, p(300, 200))
  await waitFor(() => expect(stage).toHaveAttribute('data-count', '1'))
  return { dlg, stage }
}

describe('görsel yuvası — düzenle (C)', () => {
  it('"Düzenle" dolu yuvada görünür ama ana eylem ızgarasında DEĞİL; boş yuvada yok', async () => {
    await openPage(reportResponse({ images: [IMG] }))
    expect(editBtn()).not.toBeNull()
    expect(editBtn()).toHaveAccessibleName(`Düzenle: ${LABEL}`)
    const grid = slotEl().querySelector('[data-slot="te-image-main-actions"]')
    expect(grid).not.toBeNull()
    expect(grid.querySelector('[data-slot="te-image-edit"]')).toBeNull()
    // Başka (boş) yuva: düzenleme düğmesi yok
    const empty = document.querySelector('[data-slot-id="tech-errors"]')
    expect(empty).not.toBeNull()
    expect(empty.querySelector('[data-slot="te-image-edit"]')).toBeNull()
  })

  it('düzenle → kutu çiz → Kaydet: düzenlenmiş dosya olağan yoldan yüklenir; pencere kapanır, "Geri al" asıl görseli geri yükler', async () => {
    te().uploadImage.mockImplementationOnce(async (_r, slotId, file) => ok(slotId, file, 502))
      .mockImplementationOnce(async (_r, slotId, file) => ok(slotId, file, 503))
    await openPage(reportResponse({ images: [IMG] }))
    await openEditorAndDraw()
    // Asıl baytlar görselin kendi adresinden okundu, çözücüye o dosya verildi
    expect(globalThis.fetch).toHaveBeenCalledWith('/api/tech-error-reports/images/501', expect.anything())
    expect(decodeMock.mock.calls[0][0].name).toBe('eski-grafik.png')
    fireEvent.click(document.querySelector('[data-slot="te-ann-save"]'))
    await waitFor(() => expect(te().uploadImage).toHaveBeenCalledTimes(1))
    const [rid, slot, file] = te().uploadImage.mock.calls[0]
    expect([rid, slot, file.name, file.type]).toEqual(['100', 'monthly-tx', 'eski-grafik-duzenlendi.png', 'image/png'])
    expect(prepareImage).toHaveBeenCalledTimes(1)                        // normal yol: tarayıcıda hazırlanır
    expect(exportMock.mock.calls[0][2]).toEqual({ type: 'image/png', fileName: 'eski-grafik.png' })
    await waitFor(() => expect(annDialog()).toBeNull())
    expect(await screen.findByText(/yuvasındaki görsel değiştirildi\./)).toBeInTheDocument()
    fireEvent.click(undoButton())
    await waitFor(() => expect(te().uploadImage).toHaveBeenCalledTimes(2))
    expect(te().uploadImage.mock.calls[1][2].name).toBe('eski-grafik.png')
  })

  it('yükleme reddedilirse pencere AÇIK kalır ve sunucunun iletisi pencerede görünür; düzenleme kaybolmaz', async () => {
    te().uploadImage.mockResolvedValue({ success: false, error: 'Görsel reddedildi: dosya türü tanınmadı.', code: 'VALIDATION_FAILED' })
    await openPage(reportResponse({ images: [IMG] }))
    const { stage } = await openEditorAndDraw()
    fireEvent.click(document.querySelector('[data-slot="te-ann-save"]'))
    await waitFor(() => expect(te().uploadImage).toHaveBeenCalledTimes(1))
    const err = await waitFor(() => {
      const el = document.querySelector('[data-slot="te-ann-error"]')
      if (!el) throw new Error('hata yok')
      return el
    })
    expect(err).toHaveTextContent('Görsel reddedildi: dosya türü tanınmadı.')
    expect(annDialog()).not.toBeNull()
    expect(stage).toHaveAttribute('data-count', '1')
    expect(document.querySelector('[data-slot="toast-action"]')).toBeNull()   // geri alma bildirimi sunulmaz
  })

  it('ağ hatasında aynı düzenleme yeniden kaydedilince bekletilen dosya gider; düzenleme değiştiyse YENİ dosya gönderilir', async () => {
    const netErr = () => new Error('Sunucuya ulaşılamadı.')
    te().uploadImage.mockRejectedValueOnce(netErr()).mockRejectedValueOnce(netErr())
      .mockImplementationOnce(async (_r, slotId, file) => ok(slotId, file, 504))
    let n = 0
    exportMock.mockImplementation(async () => {
      n += 1
      return new File([new Uint8Array([n])], 'eski-grafik-duzenlendi.png', { type: 'image/png' })
    })
    await openPage(reportResponse({ images: [IMG] }))
    const { stage } = await openEditorAndDraw()
    const save = () => fireEvent.click(document.querySelector('[data-slot="te-ann-save"]'))
    const errorText = () => document.querySelector('[data-slot="te-ann-error"]')?.textContent || ''
    save()
    await waitFor(() => expect(errorText()).toContain('Sunucuya ulaşılamadı.'))
    const first = te().uploadImage.mock.calls[0][2]
    // Aynı düzenleme yeniden: bekletilen hazırlanmış dosya (yeniden hazırlama yok)
    save()
    await waitFor(() => expect(te().uploadImage).toHaveBeenCalledTimes(2))
    expect(te().uploadImage.mock.calls[1][2]).toBe(first)
    expect(prepareImage).toHaveBeenCalledTimes(1)
    await waitFor(() => expect(document.querySelector('[data-slot="te-ann-save"]')).not.toBeDisabled())
    expect(annDialog()).not.toBeNull()
    // Düzenleme değişti: yeni dışa aktarım olağan yoldan (yeniden hazırlanır) gider — eski bekletilen dosya DEĞİL
    const p = (x, y) => ({ clientX: x, clientY: y, pointerId: 2, pointerType: 'mouse', button: 0 })
    fireEvent.pointerDown(stage, p(500, 250))
    fireEvent.pointerMove(stage, p(600, 300))
    fireEvent.pointerUp(stage, p(700, 350))
    await waitFor(() => expect(stage).toHaveAttribute('data-count', '2'))
    save()
    await waitFor(() => expect(te().uploadImage).toHaveBeenCalledTimes(3))
    const third = te().uploadImage.mock.calls[2][2]
    expect(third).not.toBe(first)
    expect(exportMock).toHaveBeenCalledTimes(2)
    expect(prepareImage).toHaveBeenCalledTimes(2)
    await waitFor(() => expect(annDialog()).toBeNull())
  })

  it('baytlar okunamazsa düzenleyici açılmaz; yuva ne yapılacağını söyler', async () => {
    globalThis.fetch = vi.fn(async () => { throw new TypeError('Failed to fetch') })
    await openPage(reportResponse({ images: [IMG] }))
    fireEvent.click(editBtn())
    expect(await within(slotEl()).findByText(/Görsel düzenlemek için okunamadı/)).toBeInTheDocument()
    expect(annDialog()).toBeNull()
    expect(decodeMock).not.toHaveBeenCalled()
  })

  it('salt okunur raporda "Düzenle" yok', async () => {
    await openPage(reportResponse({ images: [IMG], can_edit: false }))
    expect(slotEl().querySelector('img')).not.toBeNull()
    expect(editBtn()).toBeNull()
  })

  it('onay sürecinde kilitli raporda "Düzenle" yok', async () => {
    const res = reportResponse({ images: [IMG] })
    res.data.channel = channel(10, 'Mobil', { approval_required: true, executive_count: 2, can_manage: false })
    res.data.report = { ...res.data.report, approval: { state: 'pending', raw_state: 'PENDING', stale: false,
      requested_at: '2026-10-13T09:00:00Z' } }
    res.data.approval_detail = { required: true, executive_count: 2, executive_emails: ['ceo@example.com'], approvers: [],
      requested_by_name: 'Ayşe Yılmaz', decided_by_name: null, can_request: false, is_approver: false, can_decide: false,
      can_send_executive: false }
    await openPage(res)
    await waitFor(() => expect(document.querySelector('[data-slot="te-approval-lock"]')).not.toBeNull())
    expect(slotEl().querySelector('img')).not.toBeNull()
    expect(editBtn()).toBeNull()
  })
})
