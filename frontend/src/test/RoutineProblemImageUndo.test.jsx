import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { useState } from 'react'
import { render, screen, fireEvent, waitFor, act } from './test-utils.jsx'

/**
 * Nöbet rutini sorun görseli — "Geri al" (2026-12-03, kanal raporunun A3 kuralı): silmeden ÖNCE (onaydan sonra) eski
 * baytlar süre sınırlı okunur; silinince ~10 sn "Geri al" aynı baytları NORMAL yükleme yolundan geri yükler. Vazgeç'te
 * okuma / silme yok; okunamazsa silme yine olur ama geri alma sunulmaz; çıkışta (oturum sıfırlanınca) bildirim kapanır ve
 * baytlar bırakılır; alan salt okunur olunca açık bildirim kapanır; yükleme sürerken basılan "Geri al" kaybolmaz.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    oncallRoutines: {
      uploadProblemImage: vi.fn(),
      deleteProblemImage: vi.fn(),
      problemImageUrl: (id, imageId) => `/api/oncall-routines/problems/${id}/images/${imageId}`,
    },
  }),
}))
vi.mock('../components/techerror/imagePrep.js', async (importOriginal) => {
  const mod = await importOriginal()
  return { ...mod, prepareImage: vi.fn() }
})
import { api } from '../api/client'
import { prepareImage } from '../components/techerror/imagePrep.js'
import { pendingUndoCount } from '../components/techerror/imageUndo.js'
import { emitSessionReset } from '../utils/sessionResetBus.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { TR } from '../i18n/tr.js'
import ProblemImages from '../components/oncallroutine/ProblemImages.jsx'

const or = () => api.oncallRoutines
const tx = (key, ...args) => args.reduce((s, a, i) => s.split(`{${i}}`).join(String(a)), TR[key])
const slots = (name, root = document) => [...root.querySelectorAll(`[data-slot="${name}"]`)]
const META = (id, extra = {}) => ({ id, width: 1200, height: 800, size_bytes: 182311, content_type: 'image/png', ...extra })
const PNG = [0x89, 0x50, 0x4e, 0x47]
const NOTE = 'Kart limit hatası'
const LABEL = `${TR['or.prob.generalLabel']} — ${NOTE}`
const undoButton = () => screen.queryByRole('button', { name: TR['te.undo.action'] })
const confirmBtn = () => screen.getByRole('button', { name: TR['or.prob.imgDeleteConfirm'] })

function Harness({ initial, editable = true }) {
  const [p, setP] = useState(initial)
  return <ProblemImages problem={{ ...p, can_edit: editable }} canWork onChange={setP} />
}

let realFetch
beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  prepareImage.mockImplementation(async (file) => ({ file, info: {} }))
  or().deleteProblemImage.mockResolvedValue({ success: true, status: 200, data: {} })
  or().uploadProblemImage.mockImplementation(async (_id, file) => ({ success: true, data: { image: { ...META(901), file_name: file.name } } }))
  realFetch = globalThis.fetch
  globalThis.fetch = vi.fn(async () => ({ ok: true, status: 200, blob: async () => new Blob([new Uint8Array(PNG)], { type: 'image/png' }) }))
})
afterEach(() => {
  globalThis.fetch = realFetch
})

async function deleteFirst() {
  fireEvent.click(screen.getByRole('button', { name: tx('or.prob.imgDelete', 1) }))
  await waitFor(() => expect(confirmBtn()).toBeTruthy())
  await act(async () => { fireEvent.click(confirmBtn()) })
}

describe('sorun görseli — geri al', () => {
  it('onay metni geri almayı söyler; silmeden önce baytlar okunur, silinir; "Geri al" aynı baytları yeniden yükler', async () => {
    render(<Harness initial={{ id: 55, note: NOTE, images: [META(1, { file_name: 'kart.png' }), META(2)] }} />)
    fireEvent.click(screen.getByRole('button', { name: tx('or.prob.imgDelete', 1) }))
    await waitFor(() => expect(screen.getByText(tx('or.prob.imgDeleteBody', 1))).toBeTruthy())
    expect(TR['or.prob.imgDeleteBody']).toContain('Geri al')
    await act(async () => { fireEvent.click(confirmBtn()) })
    await waitFor(() => expect(or().deleteProblemImage).toHaveBeenCalledWith(55, 1))
    expect(globalThis.fetch).toHaveBeenCalledWith('/api/oncall-routines/problems/55/images/1', expect.anything())
    expect(globalThis.fetch.mock.invocationCallOrder[0]).toBeLessThan(or().deleteProblemImage.mock.invocationCallOrder[0])
    await waitFor(() => expect(slots('or-problem-image')).toHaveLength(1))
    expect(await screen.findByText(tx('or.imgUndo.removed', LABEL))).toBeInTheDocument()
    await act(async () => { fireEvent.click(undoButton()) })
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(1))
    const sent = or().uploadProblemImage.mock.calls[0][1]
    expect(sent.name).toBe('kart.png')
    expect(sent.type).toBe('image/png')
    await waitFor(() => expect(slots('or-problem-image')).toHaveLength(2))
  })

  it('Vazgeç: görsel okunmaz, silinmez, geri alma yok', async () => {
    render(<Harness initial={{ id: 55, note: NOTE, images: [META(1)] }} />)
    fireEvent.click(screen.getByRole('button', { name: tx('or.prob.imgDelete', 1) }))
    await waitFor(() => expect(confirmBtn()).toBeTruthy())
    fireEvent.click(screen.getByRole('button', { name: TR['or.prob.cancel'] }))
    await new Promise((r) => setTimeout(r, 20))
    expect(globalThis.fetch).not.toHaveBeenCalled()
    expect(or().deleteProblemImage).not.toHaveBeenCalled()
    expect(undoButton()).toBeNull()
  })

  it('baytlar okunamazsa (404) silme yine olur; geri alma sunulmaz', async () => {
    globalThis.fetch = vi.fn(async () => ({ ok: false, status: 404 }))
    render(<Harness initial={{ id: 55, note: NOTE, images: [META(1)] }} />)
    await deleteFirst()
    await waitFor(() => expect(or().deleteProblemImage).toHaveBeenCalledTimes(1))
    await waitFor(() => expect(slots('or-problem-image')).toHaveLength(0))
    await new Promise((r) => setTimeout(r, 20))
    expect(undoButton()).toBeNull()
  })

  it('5 MB üstü görselde baytlar hiç istenmez; silme olur, geri alma yok', async () => {
    render(<Harness initial={{ id: 55, note: NOTE, images: [META(1, { size_bytes: 6 * 1024 * 1024 })] }} />)
    await deleteFirst()
    await waitFor(() => expect(or().deleteProblemImage).toHaveBeenCalledTimes(1))
    expect(globalThis.fetch).not.toHaveBeenCalled()
    expect(undoButton()).toBeNull()
  })

  it('silme reddedilirse geri alma sunulmaz, görsel kalır', async () => {
    or().deleteProblemImage.mockResolvedValue({ success: false, status: 403, error: 'Bu sorunu düzenleyemezsiniz.' })
    render(<Harness initial={{ id: 55, note: NOTE, images: [META(1)] }} />)
    await deleteFirst()
    await waitFor(() => expect(screen.getByText('Bu sorunu düzenleyemezsiniz.')).toBeTruthy())
    expect(slots('or-problem-image')).toHaveLength(1)
    expect(undoButton()).toBeNull()
  })

  it('çıkış (oturum sıfırlama) açık "Geri al"ı kapatır ve kaydı bırakır', async () => {
    render(<Harness initial={{ id: 55, note: NOTE, images: [META(1)] }} />)
    const before = pendingUndoCount()
    await deleteFirst()
    await waitFor(() => expect(undoButton()).not.toBeNull())
    expect(pendingUndoCount()).toBe(before + 1)
    act(() => emitSessionReset())
    await waitFor(() => expect(undoButton()).toBeNull())
    expect(pendingUndoCount()).toBe(before)
  })

  it('alan salt okunur olunca (rutin silindi / yetki kalktı) açık "Geri al" kapanır', async () => {
    let setEditable
    function Toggle() {
      const [editable, se] = useState(true)
      setEditable = se
      return <Harness initial={{ id: 55, note: NOTE, images: [META(1)] }} editable={editable} />
    }
    render(<Toggle />)
    await deleteFirst()
    await waitFor(() => expect(undoButton()).not.toBeNull())
    act(() => setEditable(false))
    await waitFor(() => expect(undoButton()).toBeNull())
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
  })

  it('alan sökülünce (kart kapandı) açık "Geri al" kapanır', async () => {
    const view = render(<Harness initial={{ id: 55, note: NOTE, images: [META(1)] }} />)
    await deleteFirst()
    await waitFor(() => expect(undoButton()).not.toBeNull())
    view.unmount()
    await waitFor(() => expect(undoButton()).toBeNull())
  })

  it('yükleme sürerken basılan "Geri al" kaybolmaz: aynı baytlarla yeniden sunulur, sonra yüklenir', async () => {
    render(<Harness initial={{ id: 55, note: NOTE, images: [META(1)] }} />)
    await deleteFirst()
    await waitFor(() => expect(undoButton()).not.toBeNull())
    // Başka bir yükleme başlasın (hazırlama bekliyor)
    let finish
    prepareImage.mockImplementationOnce((file) => new Promise((r) => { finish = () => r({ file, info: {} }) }))
    const input = document.querySelector('[data-slot="or-problem-images"] input[type="file"]')
    await act(async () => { fireEvent.change(input, { target: { files: [new File([new Uint8Array(PNG)], 'yeni.png', { type: 'image/png' })] } }) })
    await act(async () => { fireEvent.click(undoButton()) })
    expect(await screen.findByText(tx('or.imgUndo.busy', LABEL))).toBeInTheDocument()
    // Yeniden sunuldu (kapanan eski bildirim çıkış canlandırması bitince DOM'dan düşer)
    await waitFor(() => expect(screen.getAllByRole('button', { name: TR['te.undo.action'] })).toHaveLength(1))
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
    await act(async () => { finish() })
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(1))
    await act(async () => { fireEvent.click(undoButton()) })
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(2))
    expect(or().uploadProblemImage.mock.calls[1][1].name).toBe('image-1.png')
  })
})
