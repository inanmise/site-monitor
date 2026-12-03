import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { useState } from 'react'
import { render, screen, fireEvent, waitFor, act } from './test-utils.jsx'

/**
 * Nöbet rutini "Sıralı doldur" (2026-12-03, kanal raporunun C2 kuralı): anahtar varsayılan KAPALI, kişisel depoda
 * (`sm.or.seqfill`). Açıkken yazı alanı / açık pencere dışındaki Ctrl/⌘+V panodaki görseli ÇALIŞILAN soruna yükler: açık
 * yazma kutusu, yoksa en son tıklanan sorun kartı. Dolu / salt okunur / meşgul hedefe asla; hedef yoksa ne yapılacağını
 * söyler; telefonda anahtar ve dinleyici yok; salt okunur günde anahtar yok.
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
import { api } from '../api/client'
import { prepareImage } from '../components/techerror/imagePrep.js'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import { TR } from '../i18n/tr.js'
import { claimPersonalStorage, clearPersonalStorage } from '../utils/personalStorage.js'
import ProblemImages from '../components/oncallroutine/ProblemImages.jsx'
import { ProblemComposer } from '../components/oncallroutine/ProblemComposer.jsx'
import {
  ROUTINE_SEQFILL_KEY, RoutineImageFillProvider, RoutineSeqFillBar, pickRoutineTarget, readRoutineSeqFill,
  routineSeqOutcomeKey, useRoutineFillActivate, writeRoutineSeqFill,
} from '../components/oncallroutine/RoutineImageFill.jsx'

const or = () => api.oncallRoutines
const tx = (key, ...args) => args.reduce((s, a, i) => s.split(`{${i}}`).join(String(a)), TR[key])
const slot = (name, root = document) => root.querySelector(`[data-slot="${name}"]`)
const png = (name = 'image.png') => new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], name, { type: 'image/png' })
const META = (id) => ({ id, width: 1200, height: 800, size_bytes: 182311, content_type: 'image/png' })
const windowPaste = (target = document.body, file = png()) => fireEvent.paste(target, {
  clipboardData: { items: [{ kind: 'file', type: file.type, getAsFile: () => file }], types: ['Files'] },
})
const label = (note) => `${TR['or.prob.generalLabel']} — ${note}`

function Card({ initial, canWork = true }) {
  const [p, setP] = useState(initial)
  const activate = useRoutineFillActivate(`problem:${p.id}`)
  return (
    <article data-slot="or-problem" data-id={p.id} onFocusCapture={activate} onPointerDownCapture={activate}>
      <p data-slot="or-problem-note">{p.note}</p>
      <ProblemImages problem={p} canWork={canWork} onChange={setP} />
    </article>
  )
}
function renderDay({ problems, readOnly = false, composer = false, inPanel = false } = {}) {
  return render(
    <RoutineImageFillProvider readOnly={readOnly} inPanel={inPanel}>
      <RoutineSeqFillBar inPanel={inPanel} />
      {composer && <ProblemComposer teamId="7" date="2026-12-03" autoFocus={false} />}
      {problems.map((p) => <Card key={p.id} initial={p} canWork={!readOnly} />)}
      <input aria-label="arama" />
    </RoutineImageFillProvider>,
  )
}
const turnOn = () => act(() => { fireEvent.click(screen.getByRole('switch', { name: TR['or.seq.label'] })) })
const card = (id) => document.querySelector(`[data-slot="or-problem"][data-id="${id}"]`)
const msg = () => slot('or-seqfill-msg')?.textContent || ''

beforeEach(() => {
  vi.clearAllMocks()
  try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
  prepareImage.mockImplementation(async (file) => ({ file, info: {} }))
  let n = 900
  or().uploadProblemImage.mockImplementation(async () => ({ success: true, data: { image: META(++n) } }))
})
afterEach(() => { window.innerWidth = 1024 })

describe('saf kurallar', () => {
  it('pickRoutineTarget: yazma kutusu önce (en son etkinleşen, yoksa en son açılan); yoksa en son tıklanan sorun; yoksa null', () => {
    const p1 = { key: 'problem:1', kind: 'problem', order: 1 }
    const p2 = { key: 'problem:2', kind: 'problem', order: 2 }
    const c1 = { key: 'composer:a', kind: 'composer', order: 3 }
    const c2 = { key: 'composer:b', kind: 'composer', order: 4 }
    expect(pickRoutineTarget([p1, p2], null)).toBeNull()
    expect(pickRoutineTarget([p1, p2], 'problem:1')).toBe(p1)
    expect(pickRoutineTarget([p1, p2, c1], 'problem:1')).toBe(c1)
    expect(pickRoutineTarget([p1, c1, c2], 'problem:1')).toBe(c2)
    expect(pickRoutineTarget([p1, c1, c2], 'composer:a')).toBe(c1)
    expect(pickRoutineTarget(null, 'x')).toBeNull()
  })

  it('routineSeqOutcomeKey: yüklendiyse null; her neden kendi cümlesi; bilinmeyen neden "yüklenemedi"', () => {
    expect(routineSeqOutcomeKey({ status: 'done' })).toBeNull()
    expect(routineSeqOutcomeKey({ status: 'failed' })).toBe('or.seq.failed')
    for (const r of ['full', 'busy', 'kept', 'readOnly', 'gone']) {
      expect(routineSeqOutcomeKey({ status: 'skipped', reason: r })).toBe(`or.seq.${r}`)
    }
    expect(routineSeqOutcomeKey({ status: 'skipped', reason: 'tuhaf' })).toBe('or.seq.failed')
    expect(routineSeqOutcomeKey(undefined)).toBe('or.seq.failed')
  })

  it('anahtar kişisel depoda: yazılır / silinir; çıkışta (kişisel depo temizlenince) kapalıya döner', () => {
    claimPersonalStorage('zeynep.kaya')
    expect(readRoutineSeqFill()).toBe(false)
    writeRoutineSeqFill(true)
    expect(localStorage.getItem(ROUTINE_SEQFILL_KEY)).toBe('1')
    expect(readRoutineSeqFill()).toBe(true)
    clearPersonalStorage()
    expect(readRoutineSeqFill()).toBe(false)
    writeRoutineSeqFill(true)
    writeRoutineSeqFill(false)
    expect(localStorage.getItem(ROUTINE_SEQFILL_KEY)).toBeNull()
  })
})

describe('Sıralı doldur', () => {
  it('kapalıyken (varsayılan) pencere yapıştırması hiçbir şey yüklemez', async () => {
    renderDay({ problems: [{ id: 1, note: 'Bir', images: [] }] })
    expect(slot('or-seqfill')).toHaveAttribute('data-enabled', 'false')
    fireEvent.pointerDown(card(1))
    windowPaste()
    await new Promise((r) => setTimeout(r, 20))
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
  })

  it('açıkken hedef yoksa ne yapılacağını söyler; karta tıklanınca hedef olur ve yapıştırma ONA yüklenir', async () => {
    renderDay({ problems: [{ id: 1, note: 'Bir', images: [] }, { id: 2, note: 'İki', images: [META(5)] }] })
    turnOn()
    expect(localStorage.getItem(ROUTINE_SEQFILL_KEY)).toBe('1')
    expect(slot('or-seqfill-next').textContent).toBe(TR['or.seq.noTarget'])
    windowPaste()
    await waitFor(() => expect(msg()).toBe(TR['or.seq.noTargetPaste']))
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
    fireEvent.pointerDown(card(2))
    await waitFor(() => expect(slot('or-seqfill-next').textContent).toBe(tx('or.seq.target', label('İki'), 3)))
    expect(slot('or-seqfill-next')).toHaveAttribute('data-target', 'problem:2')
    windowPaste()
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(1))
    expect(or().uploadProblemImage.mock.calls[0][0]).toBe(2)
    expect(prepareImage.mock.calls[0][0].name).toMatch(/^sorun-pano-/)
    await waitFor(() => expect(slot('or-seqfill-next').textContent).toBe(tx('or.seq.target', label('İki'), 2)))
    await waitFor(() => expect(msg()).toMatch(new RegExp(`^${TR['or.seq.uploaded'].split('{0}')[0]}`)))
  })

  it('dolu hedefe asla yüklemez: başka karta kendiliğinden geçmez, nedenini söyler', async () => {
    renderDay({ problems: [{ id: 1, note: 'Bir', images: [] }, { id: 2, note: 'İki', images: [META(1), META(2), META(3), META(4)] }] })
    turnOn()
    fireEvent.pointerDown(card(2))
    await waitFor(() => expect(slot('or-seqfill-next').textContent).toBe(tx('or.seq.targetFull', label('İki'), 4)))
    windowPaste()
    await waitFor(() => expect(msg()).toBe(tx('or.seq.full', label('İki'), 4)))
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
    expect(prepareImage).not.toHaveBeenCalled()
    // Ön denetim: dolu hedef yükleme yoluna HİÇ girmez — kartın kendi hata satırı (görsel sınırı) açılmaz, durum satırı söyler
    expect(card(2).querySelector('[data-slot="or-problem-image-problem"]')).toBeNull()
  })

  it('yazı alanındaki yapıştırma, alanın kendi yapıştırması ve açık pencere içindeki yapıştırma pencereye alınmaz', async () => {
    renderDay({ problems: [{ id: 1, note: 'Bir', images: [] }] })
    turnOn()
    fireEvent.pointerDown(card(1))
    windowPaste(screen.getByRole('textbox', { name: 'arama' }))
    await new Promise((r) => setTimeout(r, 20))
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
    // Alanın kendi yapıştırması: tek yükleme (pencere dinleyicisi ikinci kez yüklemez)
    windowPaste(slot('or-problem-images', card(1)))
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(1))
    await new Promise((r) => setTimeout(r, 20))
    expect(or().uploadProblemImage).toHaveBeenCalledTimes(1)
    const dlg = document.createElement('div')
    dlg.setAttribute('role', 'dialog')
    document.body.appendChild(dlg)
    windowPaste(dlg)
    await new Promise((r) => setTimeout(r, 20))
    expect(or().uploadProblemImage).toHaveBeenCalledTimes(1)
    dlg.remove()
  })

  it('açık yazma kutusu kartlardan önce gelir: görsel kutunun sırasına girer, kayıtla yüklenecek', async () => {
    renderDay({ problems: [{ id: 1, note: 'Bir', images: [] }], composer: true })
    turnOn()
    fireEvent.pointerDown(card(1))
    await waitFor(() => expect(slot('or-seqfill-next')).toHaveAttribute('data-target', expect.stringMatching(/^composer:/)))
    windowPaste()
    await waitFor(() => expect(document.querySelectorAll('[data-slot="or-problem-queued-image"]')).toHaveLength(1))
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
    await waitFor(() => expect(msg()).toBe(tx('or.seq.queued', tx('or.cap.newProblem', TR['or.prob.generalLabel']), 3)))
  })

  it('anahtar açıkken yazma kutusunun görsel alanına / yazı alanına yapıştırma TEK kopya ekler (pencere dinleyicisi ikinci kez almaz)', async () => {
    renderDay({ problems: [{ id: 1, note: 'Bir', images: [] }], composer: true })
    turnOn()
    const queued = () => document.querySelectorAll('[data-slot="or-problem-queued-image"]')
    windowPaste(slot('or-problem-composer-images'), png('alan.png'))
    await waitFor(() => expect(queued()).toHaveLength(1))
    await new Promise((r) => setTimeout(r, 30))
    expect(queued()).toHaveLength(1)
    expect(prepareImage).toHaveBeenCalledTimes(1)
    // Yazı alanı: kutunun kendi yapıştırması alır, pencere dinleyicisi almaz
    windowPaste(slot('or-problem-note'), png('not.png'))
    await waitFor(() => expect(queued()).toHaveLength(2))
    await new Promise((r) => setTimeout(r, 30))
    expect(queued()).toHaveLength(2)
    expect(prepareImage).toHaveBeenCalledTimes(2)
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
  })

  it('salt okunur günde (rutin silindi / yetki yok) anahtar çizilmez ve yapıştırma dinlenmez', async () => {
    localStorage.setItem(ROUTINE_SEQFILL_KEY, '1')
    renderDay({ problems: [{ id: 1, note: 'Bir', images: [] }], readOnly: true })
    expect(slot('or-seqfill')).toBeNull()
    fireEvent.pointerDown(card(1))
    windowPaste()
    await new Promise((r) => setTimeout(r, 20))
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
  })

  it('telefonda anahtar yok ve kayıtlı "açık" tercihi de yapıştırmayı dinletmez; panelde (dar pencere) anahtar var', async () => {
    window.innerWidth = 390
    localStorage.setItem(ROUTINE_SEQFILL_KEY, '1')
    const view = renderDay({ problems: [{ id: 1, note: 'Bir', images: [] }] })
    expect(slot('or-seqfill')).toBeNull()
    fireEvent.pointerDown(card(1))
    windowPaste()
    await new Promise((r) => setTimeout(r, 20))
    expect(or().uploadProblemImage).not.toHaveBeenCalled()
    view.unmount()
    renderDay({ problems: [{ id: 1, note: 'Bir', images: [] }], inPanel: true })
    expect(slot('or-seqfill')).toHaveAttribute('data-enabled', 'true')
    fireEvent.pointerDown(card(1))
    windowPaste()
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(1))
  })

  it('yükleme bitince odak boştaysa hedefin alanına taşınır; kullanıcı başka yere geçtiyse dokunulmaz', async () => {
    renderDay({ problems: [{ id: 1, note: 'Bir', images: [] }] })
    turnOn()
    fireEvent.pointerDown(card(1))
    document.activeElement?.blur?.()
    windowPaste()
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(1))
    await waitFor(() => expect(document.activeElement).toBe(slot('or-problem-images', card(1))))
    // İkinci yapıştırma: yükleme sürerken kullanıcı arama kutusuna geçer → odak orada kalır
    let finish
    prepareImage.mockImplementationOnce((file) => new Promise((r) => { finish = () => r({ file, info: {} }) }))
    windowPaste(document.body)
    const search = screen.getByRole('textbox', { name: 'arama' })
    act(() => search.focus())
    await act(async () => { finish() })
    await waitFor(() => expect(or().uploadProblemImage).toHaveBeenCalledTimes(2))
    await new Promise((r) => setTimeout(r, 300))
    expect(document.activeElement).toBe(search)
    expect(msg()).toBe(tx('or.seq.uploadedStay', label('Bir'), 2))
  })
})
