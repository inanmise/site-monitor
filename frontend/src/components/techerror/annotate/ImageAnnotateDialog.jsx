/**
 * GÖRSEL DÜZENLEME penceresi (2026-12-25, paket C — kullanıcı onayı: "Yüklenen görselde bulanıklaştırma, kutu, ok ve
 * yazı ekleme. Hassas bilgiyi kapatmak için. İşlem tarayıcıda yapılır, görsel sunucuya düzenlenmiş hâliyle gider.").
 *
 * Yüklenmiş bir görsel yuvasından ("Düzenle") açılır; ayrı (lazy) parça — giriş paketine ve rapor düzenleyicisine
 * girmez. Pencere yalnız görseli düzenler ve sonucu `onSave(file)` ile geri verir; yükleme yuvanın OLAĞAN yolundan geçer
 * (hazırlama, kilit çakışması yeniden denemesi, öteki pencereye haber, "Geri al"). `onSave` `{ ok: true }` dönerse
 * pencereyi üst kapatır; `{ ok: false, message }` dönerse pencere AÇIK kalır ve düzenleme kaybolmaz.
 *
 * Araçlar: bulanıklaştır (iri bloklu pikselleştirme — kayıplı; parola / anahtar gibi bilgi için arayüz "Kapat"ı önerir),
 * düz kapat (siyah dolgu), kutu, ok, yazı, seç.
 * Seçili işaret taşınır / tutamakla boyutlandırılır / silinir; geri al – yinele (Ctrl/⌘+Z, Ctrl+Y, Ctrl+Shift+Z).
 * Klavye: sahnede Enter (ya da "Ortaya ekle") seçili araçla ortaya işaret ekler; ok tuşları taşır, Shift+Alt+ok boyutlandırır.
 * Önizleme kutuya sığar (büyütme yok); kaydedilen dosya ÖZGÜN çözünürlüktedir (PNG → PNG, JPEG → JPEG). JPEG sunucu sınırını
 * (5 MB) aşarsa kalite 0,95 → 0,8 adımlarıyla düşürülür; yine aşarsa (ya da PNG aşarsa) yuvanın hazırlama yolu boyutu
 * küçültür — pencere kaydederken bunu söyler.
 */
import { useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { EyeOff, Grid3x3, MousePointer2, MoveUpRight, RefreshCw, Redo2, Save, Square, SquarePlus, Trash2, Type, Undo2, X } from 'lucide-react'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/shadcn/dialog'
import { Button } from '@/components/shadcn/button'
import { Input } from '@/components/shadcn/input'
import { Switch } from '@/components/shadcn/switch'
import { Label } from '@/components/shadcn/label'
import { cn } from '@/lib/utils'
import { useT } from '../../../i18n/index.jsx'
import { useToast } from '../../ui/Toast.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import SegmentedControl from '../../ui/SegmentedControl.jsx'
import { PHONE_FULLSCREEN } from '../../ui/modalClasses.js'
import { DRAG_THRESHOLD, fitScale, toSourcePoint } from '../capture/captureModel.js'
import {
  COLORS, EDIT_MAX_BYTES, MAX_ANNOTATIONS, MAX_TEXT_CHARS, TEXT_SIZES, boundsOf, canRedo, canUndo, colorHex, createArrow,
  createCentered, createHistory, createRect, createText, defaultsFor, dropBlankText, exceedsUploadLimit, handleAt, handlesFor,
  hasChanges, hitTest, isBlankText, keyResize, keyStep, moveAnnotation, pushHistory, redoHistory, removeAnnotation, renderable,
  replaceAnnotation, resizeAnnotation, textSizeFor, undoHistory, updateText,
} from './annotateModel.js'
import { AnnotateError, decodeImage, drawPreview, exportImage, makePreviewBase, measureText } from './annotateCanvas.js'

const TOOL_ICONS = { pixelate: Grid3x3, cover: EyeOff, box: Square, arrow: MoveUpRight, text: Type, select: MousePointer2 }
const TOOL_ORDER = ['pixelate', 'cover', 'box', 'arrow', 'text', 'select']
const COLOR_KINDS = new Set(['box', 'arrow', 'text'])
const HANDLE_CURSOR = {
  nw: 'cursor-nwse-resize', se: 'cursor-nwse-resize', ne: 'cursor-nesw-resize', sw: 'cursor-nesw-resize',
  n: 'cursor-ns-resize', s: 'cursor-ns-resize', e: 'cursor-ew-resize', w: 'cursor-ew-resize',
  start: 'cursor-move', end: 'cursor-move',
}
const ARROW_KEYS = { ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1] }

const colorKeyOf = (hex) => COLORS.find((c) => c.hex === String(hex || '').toLowerCase())?.key || null

function isTextField(el) {
  const tag = el?.tagName
  return tag === 'INPUT' || tag === 'TEXTAREA' || el?.isContentEditable === true
}

export default function ImageAnnotateDialog({ file, image, label, onSave, onClose, returnFocusRef }) {
  const t = useT()
  const toast = useToast()
  const helpId = useId()
  const [decoded, setDecoded] = useState(null)
  const [decodeError, setDecodeError] = useState(null)
  const [hist, setHist] = useState(() => createHistory([]))
  const [live, setLive] = useState(null)
  const [selectedId, setSelectedId] = useState(null)
  const [tool, setTool] = useState('pixelate')
  const [color, setColor] = useState('red')
  const [textSize, setTextSize] = useState('m')
  const [textBg, setTextBg] = useState(true)
  const [confirmDiscard, setConfirmDiscard] = useState(false)
  const [saving, setSaving] = useState(false)
  const [saveError, setSaveError] = useState(null)
  const [limitHit, setLimitHit] = useState(false)
  const [boxEl, setBoxEl] = useState(null)
  const [box, setBox] = useState({ w: 0, h: 0 })
  const [base, setBase] = useState(null)
  const histRef = useRef(hist)
  histRef.current = hist
  const selectedRef = useRef(selectedId)
  selectedRef.current = selectedId
  const stageRef = useRef(null)
  const canvasRef = useRef(null)
  const textInputRef = useRef(null)
  const keepRef = useRef(null)
  const dragRef = useRef(null)
  const idRef = useRef(0)
  const aliveRef = useRef(true)
  const exportRef = useRef({ list: null, file: null })
  const savingRef = useRef(false)

  useEffect(() => {
    aliveRef.current = true
    return () => { aliveRef.current = false }
  }, [])

  // Görseli çöz (EXIF yönü uygulanır). Pencere kapanınca bitmap bırakılır.
  useEffect(() => {
    let cancelled = false
    let got = null
    setDecoded(null)
    setDecodeError(null)
    decodeImage(file).then(
      (d) => {
        if (cancelled) { try { d?.close?.() } catch { /* yok */ } return }
        got = d
        setDecoded(d)
      },
      (e) => { if (!cancelled) setDecodeError(e instanceof AnnotateError ? e.key : 'decode') },
    )
    return () => {
      cancelled = true
      try { got?.close?.() } catch { /* yok */ }
    }
  }, [file])

  // Sahne kutusu ölçüsü (pencere içeriği portalda bir tık sonra bağlanır — eleman state'te tutulur)
  useLayoutEffect(() => {
    if (!boxEl) return undefined
    const measure = () => setBox((b) => {
      const w = boxEl.clientWidth
      const h = boxEl.clientHeight
      return b.w === w && b.h === h ? b : { w, h }
    })
    measure()
    if (typeof ResizeObserver !== 'function') return undefined
    const ro = new ResizeObserver(measure)
    ro.observe(boxEl)
    return () => ro.disconnect()
  }, [boxEl])

  const W = decoded?.width || 0
  const H = decoded?.height || 0
  const defaults = useMemo(() => (W > 0 && H > 0 ? defaultsFor(W, H) : null), [W, H])
  const scale = W > 0 && H > 0 ? fitScale(W, H, box.w, box.h) : 1
  const dw = Math.max(1, Math.floor(W * scale))
  const dh = Math.max(1, Math.floor(H * scale))
  const dpr = typeof window !== 'undefined' ? Math.min(2, Math.max(1, window.devicePixelRatio || 1)) : 1
  const canvasW = Math.max(1, Math.round(dw * dpr))
  const canvasH = Math.max(1, Math.round(dh * dpr))

  const list = live || hist.present
  const selected = list.find((a) => a.id === selectedId) || null
  const changed = hasChanges(hist.present)
  const count = renderable(list).length

  // Önizleme tabanı (ölçeklenmiş kopya) — ölçü değişince yeniden; eskisi bırakılır
  useEffect(() => {
    if (!decoded) { setBase(null); return undefined }
    const b = makePreviewBase(decoded, canvasW, canvasH)
    setBase(b)
    return () => {
      if (b) { b.width = 0; b.height = 0 }
    }
  }, [decoded, canvasW, canvasH])

  // Önizleme çizimi: kare başına bir kez (sürüklerken olay hızından bağımsız)
  useEffect(() => {
    if (!base || !W) return undefined
    const draw = () => { drawPreview(canvasRef.current, base, list, canvasW / W) }
    if (typeof requestAnimationFrame !== 'function') { draw(); return undefined }
    const id = requestAnimationFrame(draw)
    return () => cancelAnimationFrame(id)
  }, [base, list, canvasW, W])

  const commit = useCallback((next, opts) => {
    setHist((h) => pushHistory(h, typeof next === 'function' ? next(h.present) : next, opts))
  }, [])

  /** Seçimi değiştirir; boş bırakılan yazı geçmişten düşer (iz bırakmaz). */
  const selectId = useCallback((next) => {
    const prev = selectedRef.current
    if (prev && prev !== next) setHist((h) => dropBlankText(h, prev))
    selectedRef.current = next
    setSelectedId(next)
  }, [])

  const nextId = () => {
    idRef.current += 1
    return `a${idRef.current}`
  }

  /** Yeni işareti listenin sonuna ekler ve seçer (önceki boş yazı iz bırakmadan düşer). */
  const appendSelected = (a, coalesce = null) => {
    const prev = selectedRef.current
    setHist((h) => {
      const cleaned = prev && prev !== a.id ? dropBlankText(h, prev) : h
      return pushHistory(cleaned, [...cleaned.present, a], { coalesce })
    })
    selectedRef.current = a.id
    setSelectedId(a.id)
  }

  const focusTextInputSoon = () => {
    // Yazı kutusu yeni çizilecek: odak bir sonraki karede
    setTimeout(() => { if (aliveRef.current) textInputRef.current?.focus?.() }, 0)
  }

  const srcPoint = (e) => {
    const b = stageRef.current?.getBoundingClientRect?.()
    const s = b && b.width > 0 && W > 0 ? b.width / W : (scale || 1)
    const local = { x: e.clientX - (b?.left || 0), y: e.clientY - (b?.top || 0) }
    const p = toSourcePoint(local, s)
    return { x: Math.min(W, Math.max(0, p.x)), y: Math.min(H, Math.max(0, p.y)) }
  }

  const interactive = !!decoded && !saving && !confirmDiscard

  const onPointerDown = (e) => {
    if (!interactive || !defaults) return
    if (e.pointerType === 'mouse' && e.button !== 0) return
    const pt = srcPoint(e)
    const coarse = e.pointerType === 'touch' || e.pointerType === 'pen'
    const tol = (coarse ? 18 : 8) / (scale || 1)
    const present = histRef.current.present
    const sel = present.find((a) => a.id === selectedRef.current) || null
    const handleEl = e.target?.closest?.('[data-handle]')
    let mode = null
    let handle = null
    let targetId = null
    if (sel && (handleEl || handleAt(sel, pt, tol))) {
      mode = 'resize'
      handle = handleEl?.getAttribute('data-handle') || handleAt(sel, pt, tol)
      targetId = sel.id
    } else if (tool === 'select') {
      const hit = hitTest(present, pt, tol)
      if (hit) { selectId(hit); mode = 'move'; targetId = hit } else { selectId(null) }
    } else if (tool === 'text') {
      const hit = hitTest(present.filter((a) => a.kind === 'text'), pt, tol)
      if (hit) { selectId(hit); mode = 'move'; targetId = hit } else { mode = 'text-new' }
    } else {
      mode = 'draw'
    }
    if (!mode) return
    dragRef.current = {
      mode, handle, targetId, start: pt, startList: present, cx: e.clientX, cy: e.clientY, moved: false,
      id: e.pointerId, tol,
    }
    try { stageRef.current?.setPointerCapture?.(e.pointerId) } catch { /* yok */ }
    e.preventDefault()
    stageRef.current?.focus?.({ preventScroll: true })
  }

  const onPointerMove = (e) => {
    const d = dragRef.current
    if (!d || d.id !== e.pointerId || !defaults) return
    if (!d.moved) {
      if (Math.abs(e.clientX - d.cx) < DRAG_THRESHOLD && Math.abs(e.clientY - d.cy) < DRAG_THRESHOLD) return
      d.moved = true
    }
    const pt = srcPoint(e)
    const dx = pt.x - d.start.x
    const dy = pt.y - d.start.y
    if (d.mode === 'move' || d.mode === 'resize') {
      const orig = d.startList.find((a) => a.id === d.targetId)
      if (!orig) return
      const next = d.mode === 'move'
        ? moveAnnotation(orig, dx, dy, W, H, defaults.minRect)
        : resizeAnnotation(orig, d.handle, dx, dy, W, H, defaults.minRect)
      d.live = replaceAnnotation(d.startList, next)
      setLive(d.live)
    } else if (d.mode === 'draw') {
      if (d.startList.length >= MAX_ANNOTATIONS) { setLimitHit(true); return }
      if (!d.newId) d.newId = nextId()
      const opts = { minRect: defaults.minRect, color: colorHex(color), stroke: defaults.stroke, block: defaults.block }
      const a = tool === 'arrow'
        ? createArrow(d.newId, d.start, pt, W, H, opts)
        : createRect(tool, d.newId, d.start, pt, W, H, opts)
      d.live = [...d.startList, a]
      setLive(d.live)
    }
  }

  const endDrag = (e, cancelled = false) => {
    const d = dragRef.current
    if (!d || (e && d.id !== e.pointerId)) return
    dragRef.current = null
    try { stageRef.current?.releasePointerCapture?.(d.id) } catch { /* yok */ }
    const shown = d.live || null
    setLive(null)
    if (cancelled) return
    if (!d.moved) {
      if (d.mode === 'text-new') {
        if (d.startList.length >= MAX_ANNOTATIONS) { setLimitHit(true); return }
        const id = nextId()
        const a = createText(id, d.start, '', W, H, {
          size: textSizeFor(defaults.textSize, textSize), color: colorHex(color), bg: textBg, measure: measureText,
        })
        appendSelected(a, `text:${id}`)
        focusTextInputSoon()
      } else if (d.mode === 'draw') {
        // Sürüklenmeden dokunuş: altındaki işareti seçer (silmek / taşımak için), boşa dokunuş seçimi kaldırır
        selectId(hitTest(d.startList, d.start, d.tol))
      }
      return
    }
    if (!shown) return
    if (d.mode === 'draw') {
      const a = shown[shown.length - 1]
      if (!a) return
      if (a.kind === 'arrow' && Math.hypot(a.x2 - a.x1, a.y2 - a.y1) < defaults.minRect) return
      commit(shown)
      selectId(a.id)
    } else {
      commit(shown)
    }
  }

  // ── Seçili işaretin özellikleri ────────────────────────────────────────────────────────────────
  const selColorKey = selected && COLOR_KINDS.has(selected.kind) ? colorKeyOf(selected.color) : null
  const showColors = COLOR_KINDS.has(tool) || (selected && COLOR_KINDS.has(selected.kind))
  const selectedText = selected?.kind === 'text' ? selected : null
  const showTextOptions = tool === 'text' || !!selectedText
  const sizeKeyOf = (a) => {
    if (!a || !defaults) return textSize
    let best = TEXT_SIZES[0].key
    let bestD = Infinity
    for (const s of TEXT_SIZES) {
      const d = Math.abs(textSizeFor(defaults.textSize, s.key) - a.size)
      if (d < bestD) { best = s.key; bestD = d }
    }
    return best
  }

  const pickColor = (key) => {
    setColor(key)
    const sel = histRef.current.present.find((a) => a.id === selectedRef.current)
    if (sel && COLOR_KINDS.has(sel.kind)) {
      commit((l) => replaceAnnotation(l, { ...sel, color: colorHex(key) }), { coalesce: `style:${sel.id}` })
    }
  }

  const pickSize = (key) => {
    setTextSize(key)
    const sel = histRef.current.present.find((a) => a.id === selectedRef.current)
    if (sel?.kind === 'text' && defaults) {
      commit((l) => replaceAnnotation(l, updateText(sel, { size: textSizeFor(defaults.textSize, key) }, W, H, measureText)),
        { coalesce: `style:${sel.id}` })
    }
  }

  const pickBg = (on) => {
    setTextBg(on)
    const sel = histRef.current.present.find((a) => a.id === selectedRef.current)
    if (sel?.kind === 'text') commit((l) => replaceAnnotation(l, { ...sel, bg: on }), { coalesce: `style:${sel.id}` })
  }

  const typeText = (value) => {
    const sel = histRef.current.present.find((a) => a.id === selectedRef.current)
    if (sel?.kind !== 'text') return
    commit((l) => replaceAnnotation(l, updateText(sel, { text: value }, W, H, measureText)), { coalesce: `text:${sel.id}` })
  }

  const deleteSelected = () => {
    const id = selectedRef.current
    if (!id) return
    commit((l) => removeAnnotation(l, id))
    selectedRef.current = null
    setSelectedId(null)
    stageRef.current?.focus?.({ preventScroll: true })
  }

  const undo = () => {
    if (!canUndo(histRef.current)) return
    setLive(null)
    dragRef.current = null
    setHist((h) => undoHistory(h))
  }

  const redo = () => {
    if (!canRedo(histRef.current)) return
    setLive(null)
    dragRef.current = null
    setHist((h) => redoHistory(h))
  }

  const pickTool = (next) => {
    setTool(next)
    setLimitHit(false)
    // Çizim aracına geçince seçim kalkar (yeni işaret çizilecek); yazı ve seç araçları seçimi korur
    if (next !== 'select' && next !== 'text') selectId(null)
    else if (next === 'text' && selected && selected.kind !== 'text') selectId(null)
  }

  /**
   * Klavye (Enter) ya da "Ortaya ekle" ile seçili araçta görselin ORTASINA işaret ekler ve seçer (WCAG 2.1.1).
   * Yazı aracında işaretçi yolundaki gibi yazı alanına odaklanılır. Dönüş: işaret eklendi mi.
   */
  const addCentered = () => {
    if (!interactive || !defaults || tool === 'select') return false
    if (histRef.current.present.length >= MAX_ANNOTATIONS) { setLimitHit(true); return false }
    const id = nextId()
    if (tool === 'text') {
      const opts = { size: textSizeFor(defaults.textSize, textSize), color: colorHex(color), bg: textBg, measure: measureText }
      const probe = createText(id, { x: 0, y: 0 }, '', W, H, opts)
      const a = createText(id, { x: Math.round((W - probe.w) / 2), y: Math.round((H - probe.h) / 2) }, '', W, H, opts)
      appendSelected(a, `text:${id}`)
      focusTextInputSoon()
      return true
    }
    const a = createCentered(tool, id, W, H,
      { minRect: defaults.minRect, color: colorHex(color), stroke: defaults.stroke, block: defaults.block })
    if (!a) return false
    appendSelected(a)
    return true
  }

  const addCenteredFromButton = () => {
    const added = addCentered()
    // Ok tuşları hemen işlesin diye odak sahneye (yazıda odak yazı alanına gider)
    if (added && tool !== 'text') stageRef.current?.focus?.({ preventScroll: true })
  }

  const onStageKeyDown = (e) => {
    if (!interactive) return
    if (e.key === 'Enter' && e.target === e.currentTarget && !e.ctrlKey && !e.metaKey && !e.altKey) {
      if (tool === 'select') return
      e.preventDefault()
      if (!e.repeat) addCentered()
      return
    }
    const sel = histRef.current.present.find((a) => a.id === selectedRef.current)
    if ((e.key === 'Delete' || e.key === 'Backspace') && sel) {
      e.preventDefault()
      deleteSelected()
      return
    }
    const dir = ARROW_KEYS[e.key]
    if (dir && sel && defaults && e.shiftKey && e.altKey && !e.ctrlKey && !e.metaKey) {
      e.preventDefault()
      const step = keyStep(scale, true)
      const next = keyResize(sel, dir[0] * step, dir[1] * step, W, H, defaults.minRect)
      if (next !== sel) commit((l) => replaceAnnotation(l, next), { coalesce: `key-resize:${sel.id}` })
      return
    }
    if (dir && sel && defaults && !e.ctrlKey && !e.metaKey && !e.altKey) {
      e.preventDefault()
      const step = keyStep(scale, e.shiftKey)
      const next = moveAnnotation(sel, dir[0] * step, dir[1] * step, W, H, defaults.minRect)
      commit((l) => replaceAnnotation(l, next), { coalesce: `key-move:${sel.id}` })
    }
  }

  const onContentKeyDown = (e) => {
    if (!(e.ctrlKey || e.metaKey) || e.altKey || isTextField(e.target) || !interactive) return
    const k = String(e.key || '').toLowerCase()
    if (k === 'z' && !e.shiftKey) { e.preventDefault(); undo() } else if ((k === 'z' && e.shiftKey) || k === 'y') { e.preventDefault(); redo() }
  }

  const requestClose = () => {
    if (savingRef.current) return
    if (hasChanges(histRef.current.present) && !decodeError) { setConfirmDiscard(true); return }
    onClose?.()
  }

  const onEscape = (e) => {
    e.preventDefault()
    if (savingRef.current) return
    if (confirmDiscard) { setConfirmDiscard(false); stageRef.current?.focus?.({ preventScroll: true }); return }
    // Yazı alanındayken Escape yazmayı bitirir (pencereyi kapatmaz)
    if (textInputRef.current && textInputRef.current === document.activeElement) {
      stageRef.current?.focus?.({ preventScroll: true })
      return
    }
    requestClose()
  }

  // Görsel çözülünce odak sahneye (kullanıcı o arada başka bir denetime geçmediyse)
  useEffect(() => {
    if (!decoded) return
    const st = stageRef.current
    if (!st) return
    const host = st.closest('[data-slot="te-ann-dialog"]')
    const active = document.activeElement
    if (!active || active === document.body || active === host) st.focus({ preventScroll: true })
  }, [decoded])

  // Vazgeç onayı açılınca odak "Düzenlemeye dön"e
  useEffect(() => {
    if (confirmDiscard) keepRef.current?.focus?.()
  }, [confirmDiscard])

  const save = async () => {
    if (!decoded || savingRef.current || !hasChanges(histRef.current.present)) return
    savingRef.current = true
    setSaving(true)
    setSaveError(null)
    const current = histRef.current.present
    let out = exportRef.current.list === current ? exportRef.current.file : null
    if (!out) {
      try {
        out = await exportImage(decoded, current, { type: file?.type || image?.content_type, fileName: image?.file_name || file?.name })
        exportRef.current = { list: current, file: out }
        // Özgün çözünürlük sunucu sınırını aşıyor: yuvanın hazırlama yolu küçültecek — kullanıcı önceden bilsin
        if (exceedsUploadLimit(out)) toast.info(t('te.ann.oversize', Math.round(EDIT_MAX_BYTES / (1024 * 1024))))
      } catch (e) {
        savingRef.current = false
        if (!aliveRef.current) return
        setSaving(false)
        setSaveError(t(`te.ann.err.${e instanceof AnnotateError ? e.key : 'export'}`))
        return
      }
    }
    let res
    try {
      res = await onSave?.(out)
    } catch {
      res = { ok: false }
    }
    savingRef.current = false
    if (!aliveRef.current) return
    setSaving(false)
    if (!res?.ok) setSaveError(res?.message || t('te.ann.saveFailed'))
  }

  // ── Çizim: seçim çerçevesi ve tutamaklar (ekran koordinatı) ──────────────────────────────────────────
  const selBounds = selected ? boundsOf(selected) : null
  const selRectAttr = selBounds
    ? [selBounds.x, selBounds.y, selBounds.w, selBounds.h].map((v) => Math.round(v)).join(',')
    : undefined
  const handles = selected && !live ? handlesFor(selected) : []
  const toolOptions = TOOL_ORDER.map((k) => ({
    value: k,
    icon: TOOL_ICONS[k],
    label: t(`te.ann.tool.${k}`),
    title: t(`te.ann.toolHint.${k}`),
  }))
  const colorValue = selColorKey || color
  const colorOptions = COLORS.map((c) => ({
    value: c.key,
    label: (
      <>
        <span aria-hidden="true" className="size-4 shrink-0 rounded-full border border-foreground/30" style={{ background: c.hex }} />
        <span className="sr-only">{t(`te.ann.color.${c.key}`)}</span>
      </>
    ),
    title: t(`te.ann.color.${c.key}`),
  }))
  const sizeOptions = TEXT_SIZES.map((s) => ({ value: s.key, label: t(`te.ann.size.${s.key}`) }))
  const cursor = tool === 'select' ? 'cursor-default' : tool === 'text' ? 'cursor-text' : 'cursor-crosshair'
  const title = label ? t('te.ann.titleFor', label) : t('te.ann.title')
  const decodeErrorKey = decodeError ? `te.ann.err.${decodeError}` : null

  return (
    <Dialog open onOpenChange={(o) => { if (!o) requestClose() }}>
      <DialogContent showCloseButton={false} data-slot="te-ann-dialog" data-saving={saving ? 'true' : undefined}
        onCloseAutoFocus={(e) => { if (returnFocusRef?.current) { e.preventDefault(); returnFocusRef.current.focus() } }}
        onOpenAutoFocus={(e) => {
          e.preventDefault()
          // Görsel henüz çözülmediyse odak pencerenin kendisinde bekler; çözülünce sahneye geçer (aşağıdaki etki)
          if (stageRef.current) stageRef.current.focus({ preventScroll: true })
          else if (e.target instanceof HTMLElement) e.target.focus({ preventScroll: true })
        }}
        onEscapeKeyDown={onEscape}
        onInteractOutside={(e) => e.preventDefault()}
        onKeyDown={onContentKeyDown}
        className={cn('flex h-[92dvh] w-[96vw] max-w-[96vw] flex-col gap-3 overflow-y-auto overscroll-contain p-4 sm:max-w-[min(96vw,1400px)] max-sm:w-full', PHONE_FULLSCREEN)}>
        <div className="flex flex-wrap items-start justify-between gap-2">
          <DialogTitle className="min-w-0 flex-1 text-base leading-snug [overflow-wrap:anywhere] max-sm:basis-full">
            {title}
          </DialogTitle>
          <Button type="button" variant="outline" size="icon" aria-label={t('te.ann.close')} disabled={saving}
            className="size-9 shrink-0 pointer-coarse:size-10" data-slot="te-ann-close" onClick={requestClose}>
            <X aria-hidden="true" />
          </Button>
        </div>
        <DialogDescription className="text-sm text-muted-foreground [overflow-wrap:anywhere]">
          {t('te.ann.help')}
        </DialogDescription>

        {decodeErrorKey && (
          <div data-slot="te-ann-decode-error">
            <AlertBanner tone="danger" role="alert" title={t('te.ann.decodeTitle')}>{t(decodeErrorKey)}</AlertBanner>
          </div>
        )}

        {!decodeErrorKey && (
          <div className="flex flex-col gap-2" data-slot="te-ann-toolbar">
            <div className="flex flex-wrap items-center gap-2">
              <div data-slot="te-ann-tool" data-tool={tool} className="min-w-0">
                <SegmentedControl value={tool} onChange={pickTool} options={toolOptions} ariaLabel={t('te.ann.tools')}
                  className="flex w-full flex-wrap" />
              </div>
              <div className="flex flex-wrap items-center gap-2">
                <Button type="button" variant="outline" size="sm" className="pointer-coarse:min-h-10"
                  disabled={!interactive || !canUndo(hist)} onClick={undo} data-slot="te-ann-undo" title={t('te.ann.undoKeys')}>
                  <Undo2 aria-hidden="true" /> {t('te.ann.undo')}
                </Button>
                <Button type="button" variant="outline" size="sm" className="pointer-coarse:min-h-10"
                  disabled={!interactive || !canRedo(hist)} onClick={redo} data-slot="te-ann-redo" title={t('te.ann.redoKeys')}>
                  <Redo2 aria-hidden="true" /> {t('te.ann.redo')}
                </Button>
                <Button type="button" variant="outline" size="sm" className="pointer-coarse:min-h-10"
                  disabled={!interactive || !selected} onClick={deleteSelected} data-slot="te-ann-delete">
                  <Trash2 aria-hidden="true" /> {t('te.ann.delete')}
                </Button>
                <Button type="button" variant="outline" size="sm" className="pointer-coarse:min-h-10"
                  disabled={!interactive || tool === 'select'} onClick={addCenteredFromButton}
                  data-slot="te-ann-add-center" title={t('te.ann.addCenterHint')}>
                  <SquarePlus aria-hidden="true" /> {t('te.ann.addCenter')}
                </Button>
              </div>
            </div>
            {(showColors || showTextOptions) && (
              <div className="flex flex-wrap items-center gap-x-4 gap-y-2" data-slot="te-ann-options">
                {showColors && (
                  <div className="flex flex-wrap items-center gap-2" data-slot="te-ann-color" data-color={colorValue}>
                    <span className="text-sm text-muted-foreground" aria-hidden="true">{t('te.ann.colorLabel')}</span>
                    <SegmentedControl value={colorValue} onChange={pickColor} options={colorOptions}
                      ariaLabel={t('te.ann.colorLabel')} className="flex flex-wrap" itemClassName="px-2" />
                  </div>
                )}
                {showTextOptions && (
                  <div className="flex flex-wrap items-center gap-2" data-slot="te-ann-size">
                    <span className="text-sm text-muted-foreground" aria-hidden="true">{t('te.ann.sizeLabel')}</span>
                    <SegmentedControl value={selectedText ? sizeKeyOf(selectedText) : textSize} onChange={pickSize}
                      options={sizeOptions} ariaLabel={t('te.ann.sizeLabel')} />
                  </div>
                )}
                {showTextOptions && (
                  <div className="flex items-center gap-2" data-slot="te-ann-bg">
                    <Switch id={`${helpId}-bg`} checked={selectedText ? !!selectedText.bg : textBg} onCheckedChange={pickBg} />
                    <Label htmlFor={`${helpId}-bg`} className="text-sm font-normal">{t('te.ann.textBg')}</Label>
                  </div>
                )}
              </div>
            )}
            {showTextOptions && (
              selectedText ? (
                <div className="flex flex-col gap-1">
                  <Label htmlFor={`${helpId}-text`} className="text-sm">{t('te.ann.textLabel')}</Label>
                  <Input id={`${helpId}-text`} ref={textInputRef} data-slot="te-ann-text-input" value={selectedText.text}
                    maxLength={MAX_TEXT_CHARS} placeholder={t('te.ann.textPlaceholder')} autoComplete="off"
                    className="pointer-coarse:h-10" disabled={!interactive}
                    onChange={(e) => typeText(e.target.value)}
                    onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); stageRef.current?.focus?.({ preventScroll: true }) } }} />
                </div>
              ) : (
                <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-ann-text-hint">{t('te.ann.textHint')}</p>
              )
            )}
          </div>
        )}

        {!decodeErrorKey && (
          <div ref={setBoxEl} data-slot="te-ann-box"
            className="relative flex min-h-40 min-w-0 flex-1 items-center justify-center overflow-hidden rounded-md border bg-muted/40">
            {!decoded && (
              <p className="flex items-center gap-2 text-sm text-muted-foreground" role="status" data-slot="te-ann-loading">
                <RefreshCw aria-hidden="true" className="size-4 animate-spin motion-reduce:animate-none" /> {t('te.ann.loading')}
              </p>
            )}
            {decoded && (
              <div ref={stageRef} tabIndex={0} role="group" aria-label={t('te.ann.stageLabel', W, H)} aria-describedby={helpId}
                data-slot="te-ann-stage" data-tool={tool} data-count={count} data-source={`${W}x${H}`}
                data-scale={(dw / (W || 1)).toFixed(4)} data-selected={selected ? selected.kind : undefined}
                data-selected-rect={selRectAttr}
                className={cn('relative shrink-0 touch-none select-none overflow-hidden outline-none focus-visible:ring-2 focus-visible:ring-ring', cursor)}
                style={{ width: dw, height: dh }}
                onPointerDown={onPointerDown} onPointerMove={onPointerMove}
                onPointerUp={(e) => endDrag(e)} onPointerCancel={(e) => endDrag(e, true)}
                onKeyDown={onStageKeyDown}>
                <span id={helpId} className="sr-only">{t('te.ann.stageKeys')}</span>
                <canvas ref={canvasRef} width={canvasW} height={canvasH} aria-hidden="true" data-slot="te-ann-canvas"
                  className="absolute inset-0 block size-full" />
                {selBounds && (
                  <div aria-hidden="true" data-slot="te-ann-selection"
                    className={cn('pointer-events-none absolute border-2 border-primary outline outline-1 outline-white/80',
                      (selected?.kind === 'arrow' || isBlankText(selected)) && 'border-dashed')}
                    style={{
                      left: selBounds.x * scale - 2, top: selBounds.y * scale - 2,
                      width: Math.max(4, selBounds.w * scale + 4), height: Math.max(4, selBounds.h * scale + 4),
                    }} />
                )}
                {handles.map((h) => (
                  <span key={h.key} data-handle={h.key} aria-hidden="true"
                    className={cn('absolute flex size-6 -translate-x-1/2 -translate-y-1/2 items-center justify-center pointer-coarse:size-10', HANDLE_CURSOR[h.key])}
                    style={{ left: h.x * scale, top: h.y * scale }}>
                    <span className="size-3 rounded-sm border-2 border-white bg-primary shadow-sm" />
                  </span>
                ))}
              </div>
            )}
          </div>
        )}

        {!decodeErrorKey && (
          <p className="text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-ann-note">
            {t('te.ann.note')}
          </p>
        )}
        {limitHit && (
          <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]" role="status" data-slot="te-ann-limit">
            {t('te.ann.limit', MAX_ANNOTATIONS)}
          </p>
        )}
        {saveError && (
          <div data-slot="te-ann-error">
            <AlertBanner tone="danger" role="alert" title={t('te.ann.saveFailedTitle')}>{saveError}</AlertBanner>
          </div>
        )}
        {confirmDiscard && (
          <div data-slot="te-ann-discard-confirm">
            <AlertBanner tone="warning" role="alert" title={t('te.ann.discardTitle')}
              actions={(
                <div className="flex flex-wrap gap-2">
                  <Button type="button" ref={keepRef} variant="outline" size="sm" className="pointer-coarse:min-h-10"
                    onClick={() => { setConfirmDiscard(false); stageRef.current?.focus?.({ preventScroll: true }) }}
                    data-slot="te-ann-discard-keep">
                    {t('te.ann.discardKeep')}
                  </Button>
                  <Button type="button" variant="destructive" size="sm" className="pointer-coarse:min-h-10"
                    onClick={() => onClose?.()} data-slot="te-ann-discard-yes">
                    {t('te.ann.discardYes')}
                  </Button>
                </div>
              )}>
              {t('te.ann.discardBody')}
            </AlertBanner>
          </div>
        )}

        <div className="flex flex-wrap items-center justify-end gap-2">
          <Button type="button" variant="ghost" className="pointer-coarse:min-h-10" disabled={saving} onClick={requestClose}
            data-slot="te-ann-cancel">
            {t('te.cancel')}
          </Button>
          <Button type="button" className="pointer-coarse:min-h-10" disabled={saving || !decoded || !changed || confirmDiscard}
            onClick={save} data-slot="te-ann-save">
            {saving ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : <Save aria-hidden="true" />}
            {saving ? t('te.ann.saving') : t('te.ann.save')}
          </Button>
        </div>
      </DialogContent>
    </Dialog>
  )
}
