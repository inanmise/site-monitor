// Şablon düzenleyicide sıralama ve kopyalama (paket D, 2026-12-25): bölüm, alan ve görsel yuvası sürükleyerek (yerel HTML5
// sürükle-bırak, yeni bağımlılık yok) ya da klavyeyle (tutamağa odaklan → Boşluk / Enter seç → ↑ / ↓ taşı → Boşluk / Enter
// bırak, Escape vazgeç) taşınır; her adım `aria-live` ile duyurulur. Dokunmatikte tutamak gizlenir, mevcut ↑ ↓ düğmeleri
// kalır. Kopyalama aynı bağlamdan: kopya hemen arkaya, YENİ kimliklerle (templateEditOps). Yalnız taslak değişir.
import { createContext, useContext, useEffect, useId, useRef, useState } from 'react'
import { Copy, GripVertical } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import KebabMenu from '../ui/KebabMenu.jsx'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { LIMITS } from './techErrorModel.js'
import {
  dropIndex, duplicateItem, duplicateSection, importSection, itemPosition, locateItem, moveItem, reorderSection, stepItem,
} from './templateEditOps.js'

export const TemplateOpsContext = createContext(null)

/** Kenara bu kadar piksel yaklaşınca sürükleme sırasında sayfa kayar. */
export const AUTO_SCROLL_EDGE_PX = 80
const AUTO_SCROLL_MAX_STEP = 24
const SCROLL_PARENT_MAX_DEPTH = 50
/** Klavye ile seçimden hemen sonra gelen sentetik tıklama (ekran okuyucu) ikinci kez seçim yapmasın. */
const KEY_CLICK_GUARD_MS = 400

const keyOf = (group, id) => `${group}:${id}`

/** Sürükleme sırasında kayacak en yakın kap (sınırlı yürüyüş); yoksa pencere. */
export function scrollParent(node) {
  let el = node?.parentElement || null
  for (let depth = 0; el && depth < SCROLL_PARENT_MAX_DEPTH; depth++, el = el.parentElement) {
    let oy = ''
    try { oy = window.getComputedStyle(el).overflowY } catch { oy = '' }
    if ((oy === 'auto' || oy === 'scroll' || oy === 'overlay') && el.scrollHeight > el.clientHeight) return el
  }
  return window
}

/** Kenara yakınlığa göre kaydırma adımı (piksel; 0 = kaydırma yok). */
export function autoScrollStep(y, top, bottom, edge = AUTO_SCROLL_EDGE_PX) {
  if (!Number.isFinite(y)) return 0
  let dy = 0
  if (y < top + edge) dy = -Math.ceil((top + edge - y) / 4)
  else if (y > bottom - edge) dy = Math.ceil((y - (bottom - edge)) / 4)
  return Math.max(-AUTO_SCROLL_MAX_STEP, Math.min(AUTO_SCROLL_MAX_STEP, dy))
}

/** Sınır / bulunamadı kodunun kullanıcı metni (`templateEditOps` hata kodları). */
export function limitMessage(t, code) {
  if (code === 'sections') return t('te.tplx.limitSections', LIMITS.sections)
  if (code === 'fields') return t('te.tplx.limitFields', LIMITS.fieldsPerSection)
  if (code === 'slots') return t('te.tplx.limitSlots', LIMITS.slots)
  if (code === 'size') return t('te.tplx.limitSize')
  return t('te.tplx.limitMissing')
}

/**
 * Düzenleyicinin sıralama / kopyalama denetleyicisi. TemplateEditor'da erken dönüşlerden ÖNCE çağrılır; dönen değer
 * `TemplateOpsContext` ile kartlara verilir. `draftRef.current` güncel taslak, `update(fn)` düzenleyicinin taslak
 * güncellemesi, `labelsRef.current = { section(s), item(list, it) }` duyurulacak adlar.
 */
export function useTemplateOps({ draftRef, update, canEdit, locked, openMany, labelsRef }) {
  const t = useT()
  const toast = useToast()
  const helpId = useId()
  const enabled = !!canEdit && !locked
  const [picked, setPicked] = useState(null)
  const [drag, setDrag] = useState(null)
  const [over, setOver] = useState(null)
  const [live, setLive] = useState('')
  const pickedRef = useRef(null)
  const dragRef = useRef(null)
  const overRef = useRef(null)
  const originRef = useRef(null)
  const movingRef = useRef(false)
  const flipRef = useRef(false)
  const lastKeyRef = useRef(0)
  const scrollStopRef = useRef(null)
  const focusTimerRef = useRef(null)

  useEffect(() => () => {
    scrollStopRef.current?.()
    if (focusTimerRef.current) clearTimeout(focusTimerRef.current)
  }, [])

  // Kayıt sürerken (kilit) seçim bırakılır: taslak değişmez, yalnız seçim kalkar
  useEffect(() => {
    if (enabled || !pickedRef.current) return
    pickedRef.current = null
    originRef.current = null
    setPicked(null)
  }, [enabled])

  const announce = (msg) => {
    flipRef.current = !flipRef.current
    setLive(`${msg}${flipRef.current ? '​' : ''}`)
  }

  const labels = () => labelsRef?.current || { section: (s) => s?.title || '', item: (_l, it) => it?.label || '' }

  const labelOf = (draft, group, id) => {
    const L = labels()
    if (group === 'section') {
      const s = (draft?.sections || []).find((x) => x.id === id)
      return s ? L.section(s) : ''
    }
    const pos = itemPosition(draft, group, id)
    return pos ? L.item(group, pos.section[group][pos.index]) : ''
  }

  const placeText = (draft, group, id) => {
    if (group === 'section') {
      const i = (draft?.sections || []).findIndex((s) => s.id === id)
      return i < 0 ? '' : t('te.tplx.sectionMoved', labelOf(draft, group, id), i + 1, draft.sections.length)
    }
    const pos = itemPosition(draft, group, id)
    if (!pos) return ''
    return t('te.tplx.itemMoved', labelOf(draft, group, id), labels().section(pos.section), pos.index + 1, pos.count)
  }

  const refusalText = (code, draft, group, id) => {
    const name = labelOf(draft, group, id)
    if (code === 'edge') return t('te.tplx.edge', name)
    if (code === 'last') return t('te.tplx.lastItem', name)
    if (code === 'full') return t('te.tplx.targetFull', LIMITS.fieldsPerSection)
    return t('te.tplx.moveRefused', name)
  }

  /** Bir taslak işlemi uygula: hesap güncel taslak üzerinden; arada taslak değiştiyse işlem yeniden kurulur. */
  const apply = (op) => {
    const src = draftRef.current
    if (!src) return null
    const res = op(src)
    if (!res?.draft || res.draft === src) return res
    update((d) => (d === src ? res.draft : (op(d)?.draft ?? d)))
    draftRef.current = res.draft
    return res
  }

  const focusHandle = (group, id) => {
    const key = keyOf(group, id)
    if (focusTimerRef.current) clearTimeout(focusTimerRef.current)
    focusTimerRef.current = setTimeout(() => {
      focusTimerRef.current = null
      const el = Array.from(document.querySelectorAll('[data-reorder-handle]'))
        .find((n) => n.getAttribute('data-reorder-handle') === key)
      if (el && document.activeElement !== el) { try { el.focus() } catch { /* odaklanamaz */ } }
      try { el?.scrollIntoView?.({ block: 'nearest' }) } catch { /* jsdom */ }
      movingRef.current = false
    }, 0)
  }

  /** Yeni eklenen bölümü (kopya / başka kanaldan) açar ve görünür alana getirir — odağı çalmaz. */
  const revealSection = (id) => {
    if (!id) return
    openMany?.([id])
    setTimeout(() => {
      const el = Array.from(document.querySelectorAll('[data-slot="te-tpl-section"]'))
        .find((n) => n.getAttribute('data-section') === id)
      try { el?.scrollIntoView?.({ block: 'nearest' }) } catch { /* jsdom */ }
    }, 0)
  }

  const clearPick = () => {
    pickedRef.current = null
    originRef.current = null
    setPicked(null)
  }

  const commit = () => {
    const p = pickedRef.current
    if (!p) return
    clearPick()
    announce(t('te.tplx.dropped', labelOf(draftRef.current, p.group, p.id)))
  }

  const cancel = () => {
    const p = pickedRef.current
    if (!p) return
    const origin = originRef.current
    clearPick()
    if (origin && origin !== draftRef.current) {
      movingRef.current = true
      update(() => origin)
      draftRef.current = origin
      if (p.group !== 'section') {
        const pos = itemPosition(origin, p.group, p.id)
        if (pos) openMany?.([pos.section.id])
      }
      focusHandle(p.group, p.id)
    }
    announce(t('te.tplx.cancelled', labelOf(origin || draftRef.current, p.group, p.id)))
  }

  const pick = (group, id) => {
    const src = draftRef.current
    if (!src) return
    pickedRef.current = { group, id }
    originRef.current = src
    setPicked({ group, id })
    let index = 0
    let count = 0
    if (group === 'section') {
      index = src.sections.findIndex((s) => s.id === id)
      count = src.sections.length
    } else {
      const pos = itemPosition(src, group, id)
      index = pos?.index ?? 0
      count = pos?.count ?? 0
    }
    announce(t('te.tplx.picked', labelOf(src, group, id), index + 1, count))
  }

  const togglePick = (group, id) => {
    const p = pickedRef.current
    if (p && p.group === group && p.id === id) { commit(); return }
    if (p) commit()
    pick(group, id)
  }

  const step = (group, id, delta) => {
    const src = draftRef.current
    if (!src) return
    let res
    if (group === 'section') {
      const i = src.sections.findIndex((s) => s.id === id)
      if (i < 0) return
      const j = i + delta
      if (j < 0 || j >= src.sections.length) { announce(refusalText('edge', src, group, id)); return }
      res = apply((d) => {
        const at = d.sections.findIndex((s) => s.id === id)
        return at < 0 ? { draft: d } : { draft: reorderSection(d, id, at + delta) }
      })
    } else {
      res = apply((d) => stepItem(d, group, id, delta))
      if (res?.error) { announce(refusalText(res.error, src, group, id)); return }
    }
    const next = res?.draft
    if (!next || next === src) return
    movingRef.current = true
    if (group !== 'section') {
      const pos = itemPosition(next, group, id)
      if (pos) openMany?.([pos.section.id])
    }
    announce(placeText(next, group, id))
    focusHandle(group, id)
  }

  const onHandleKeyDown = (group, id, e) => {
    if (!enabled) return
    const k = e.key
    if (k === 'Enter' || k === ' ' || k === 'Spacebar') {
      e.preventDefault()
      if (e.repeat) return
      lastKeyRef.current = Date.now()
      togglePick(group, id)
      return
    }
    const p = pickedRef.current
    if (!p || p.group !== group || p.id !== id) return
    if (k === 'ArrowUp' || k === 'ArrowDown') {
      e.preventDefault()
      step(group, id, k === 'ArrowUp' ? -1 : 1)
    } else if (k === 'Escape' || k === 'Esc') {
      e.preventDefault()
      e.stopPropagation()
      cancel()
    }
  }

  const onHandleKeyUp = (e) => {
    // Boşluk düğmede bırakılınca tıklama üretir; seçim keydown'da yapıldı
    if (e.key === ' ' || e.key === 'Spacebar') e.preventDefault()
  }

  const onHandleClick = (group, id, e) => {
    // Fare tıklaması yalnız odaklar; klavye / ekran okuyucu etkinleştirmesi (detail 0) seçimi değiştirir
    if (!enabled || e.detail !== 0) return
    if (Date.now() - lastKeyRef.current < KEY_CLICK_GUARD_MS) return
    togglePick(group, id)
  }

  const onHandleBlur = (group, id) => {
    if (movingRef.current) return
    const p = pickedRef.current
    if (p && p.group === group && p.id === id) commit()
  }

  // ── Fareyle sürükleme ─────────────────────────────────────────────────────────────────────────────────

  const setOverState = (v) => {
    overRef.current = v
    setOver(v)
  }

  const stopAutoScroll = () => {
    scrollStopRef.current?.()
    scrollStopRef.current = null
  }

  const startAutoScroll = (node) => {
    stopAutoScroll()
    if (typeof document === 'undefined') return
    const scroller = scrollParent(node)
    const onOver = (e) => {
      if (!dragRef.current) return
      if (e.clientX === 0 && e.clientY === 0) return
      let top = 0
      let bottom = window.innerHeight
      if (scroller !== window) {
        const r = scroller.getBoundingClientRect()
        top = r.top
        bottom = r.bottom
      }
      const dy = autoScrollStep(e.clientY, top, bottom)
      if (!dy) return
      try {
        if (scroller === window) window.scrollBy(0, dy)
        else scroller.scrollTop += dy
      } catch { /* kaydırılamaz */ }
    }
    document.addEventListener('dragover', onOver)
    scrollStopRef.current = () => document.removeEventListener('dragover', onOver)
  }

  const endDrag = () => {
    dragRef.current = null
    setDrag(null)
    setOverState(null)
    stopAutoScroll()
  }

  const onHandleDragStart = (group, id, e) => {
    if (!enabled) { e.preventDefault(); return }
    if (pickedRef.current) clearPick()
    dragRef.current = { group, id }
    setDrag({ group, id })
    try {
      e.dataTransfer.effectAllowed = 'move'
      e.dataTransfer.setData('text/plain', keyOf(group, id))
      const box = e.currentTarget?.closest?.('[data-reorder-item]')
      if (box && typeof e.dataTransfer.setDragImage === 'function') e.dataTransfer.setDragImage(box, 24, 16)
    } catch { /* eski tarayıcı */ }
    startAutoScroll(e.currentTarget)
  }

  const positionOf = (e) => {
    const r = e.currentTarget.getBoundingClientRect()
    return e.clientY < r.top + r.height / 2 ? 'before' : 'after'
  }

  const drop = (d, targetId, position) => {
    const src = draftRef.current
    if (!src) return
    let res
    if (d.group === 'section') {
      res = apply((x) => {
        const from = x.sections.findIndex((s) => s.id === d.id)
        const target = x.sections.findIndex((s) => s.id === targetId)
        if (from < 0 || target < 0) return { draft: x }
        return { draft: reorderSection(x, d.id, dropIndex(from, target, position)) }
      })
    } else {
      res = apply((x) => {
        const at = locateItem(x, d.group, d.id)
        const tg = itemPosition(x, d.group, targetId)
        if (!at || !tg) return { error: 'missing' }
        if (at.sectionIndex === tg.sectionIndex) {
          return moveItem(x, d.group, d.id, tg.section.id, dropIndex(at.index, tg.index, position))
        }
        return moveItem(x, d.group, d.id, tg.section.id, tg.index + (position === 'after' ? 1 : 0))
      })
    }
    if (res?.error) {
      const msg = refusalText(res.error, src, d.group, d.id)
      announce(msg)
      toast.info(msg)
      return
    }
    if (res?.draft && res.draft !== src) announce(placeText(res.draft, d.group, d.id))
  }

  const dropProps = (group, id) => {
    if (!enabled) return {}
    const key = keyOf(group, id)
    return {
      onDragOver: (e) => {
        const d = dragRef.current
        if (!d || d.group !== group) return
        e.preventDefault()
        try { e.dataTransfer.dropEffect = 'move' } catch { /* eski tarayıcı */ }
        if (d.id === id) {
          if (overRef.current) setOverState(null)
          return
        }
        const position = positionOf(e)
        const o = overRef.current
        if (!o || o.key !== key || o.position !== position) setOverState({ key, position })
      },
      onDragLeave: (e) => {
        const o = overRef.current
        if (!o || o.key !== key) return
        const rel = e.relatedTarget
        if (rel && e.currentTarget.contains(rel)) return
        setOverState(null)
      },
      onDrop: (e) => {
        const d = dragRef.current
        if (!d || d.group !== group) return
        e.preventDefault()
        const o = overRef.current
        const position = o?.key === key ? o.position : positionOf(e)
        endDrag()
        if (d.id !== id) drop(d, id, position)
      },
    }
  }

  const handleProps = (group, id, label) => ({
    draggable: enabled,
    disabled: !enabled,
    'aria-label': t('te.tplx.handle', label),
    'aria-pressed': !!(picked && picked.group === group && picked.id === id),
    'aria-describedby': helpId,
    'data-reorder-handle': keyOf(group, id),
    onKeyDown: (e) => onHandleKeyDown(group, id, e),
    onKeyUp: onHandleKeyUp,
    onClick: (e) => onHandleClick(group, id, e),
    onBlur: () => onHandleBlur(group, id),
    onDragStart: (e) => onHandleDragStart(group, id, e),
    onDragEnd: endDrag,
  })

  /** Öğenin görünür durumu: seçili (klavye), sürükleniyor ve üzerindeki bırakma çizgisi. */
  const stateOf = (group, id) => {
    const key = keyOf(group, id)
    return {
      picked: !!(picked && picked.group === group && picked.id === id),
      dragging: !!(drag && drag.group === group && drag.id === id),
      position: over?.key === key ? over.position : null,
    }
  }

  // ── Kopyalama ─────────────────────────────────────────────────────────────────────────────────────────

  const limitText = (code) => limitMessage(t, code)

  const duplicate = (group, id) => {
    if (!enabled) return
    const src = draftRef.current
    if (!src) return
    const name = labelOf(src, group, id)
    const op = group === 'section' ? (d) => duplicateSection(d, id) : (d) => duplicateItem(d, group, id)
    const res = op(src)
    if (res?.error) { toast.error(limitText(res.error)); return }
    update((d) => (d === src ? res.draft : (op(d)?.draft ?? d)))
    draftRef.current = res.draft
    if (group === 'section') revealSection(res.id)
    toast.success(t('te.tplx.dupDone', name))
    announce(t('te.tplx.dupDone', name))
  }

  // ── Başka kanaldan tek bölüm ────────────────────────────────────────────────────────────────────────────

  /** Kaynak şablondaki bir bölümü taslağın sonuna ekler (taze kimlikler); sonucu döndürür. */
  const importFrom = (tpl, sectionId, title) => {
    if (!enabled) return null
    const src = draftRef.current
    if (!src) return null
    const res = importSection(src, tpl, sectionId)
    if (res?.error) { toast.error(limitText(res.error)); return res }
    update((d) => (d === src ? res.draft : (importSection(d, tpl, sectionId)?.draft ?? d)))
    draftRef.current = res.draft
    revealSection(res.id)
    const msg = t('te.tplx.imp.done', title || '')
    toast.success(msg)
    if (res.dropped?.length) toast.info(t('te.tplx.imp.doneDropped', res.dropped.length))
    announce(msg)
    return res
  }

  return { canEdit: !!canEdit, enabled, helpId, live, handleProps, dropProps, stateOf, duplicate, importSection: importFrom }
}

/** Duyuru alanı + tutamak yardım metni (bir kez, düzenleyicinin kökünde). */
export function TemplateOpsLive({ ops }) {
  const t = useT()
  if (!ops?.canEdit) return null
  return (
    <>
      <div role="status" aria-live="polite" aria-atomic="true" className="sr-only" data-slot="te-tpl-reorder-live">{ops.live}</div>
      <p id={ops.helpId} className="sr-only">{t('te.tplx.handleHelp')}</p>
    </>
  )
}

/** Sürükleme tutamağı (dokunmatikte gizli: orada ↑ ↓ düğmeleri). */
export function ReorderHandle({ group, id, label }) {
  const ops = useContext(TemplateOpsContext)
  if (!ops?.canEdit) return null
  const st = ops.stateOf(group, id)
  return (
    <Button type="button" variant="ghost" size="icon"
      className={cn('size-8 cursor-grab touch-none text-muted-foreground active:cursor-grabbing pointer-coarse:hidden',
        st.picked && 'bg-primary/10 text-primary ring-2 ring-primary')}
      data-slot="te-tpl-drag" {...ops.handleProps(group, id, label)}>
      <GripVertical aria-hidden="true" />
    </Button>
  )
}

/** Kopyala menüsü (tek öğe; dokunmatikte 40 px). */
export function DuplicateMenu({ group, id, label }) {
  const t = useT()
  const ops = useContext(TemplateOpsContext)
  if (!ops?.canEdit) return null
  return (
    <span data-slot="te-tpl-dup" data-dup={group} className="contents">
      <KebabMenu label={t('te.tplx.menu')} rowLabel={label} items={[{
        label: t('te.tplx.duplicate'),
        icon: <Copy aria-hidden="true" />,
        disabled: !ops.enabled,
        onClick: () => ops.duplicate(group, id),
      }]} />
    </span>
  )
}

/** Bırakma hedefi özellikleri + durum (öğenin dış öğesine yayılır). */
export function useDropTarget(group, id) {
  const ops = useContext(TemplateOpsContext)
  if (!ops?.canEdit) return { props: {}, state: { picked: false, dragging: false, position: null } }
  const state = ops.stateOf(group, id)
  return {
    state,
    props: {
      ...ops.dropProps(group, id),
      'data-reorder-item': `${group}:${id}`,
      'data-reorder-state': state.picked ? 'picked' : state.dragging ? 'dragging' : undefined,
    },
  }
}

/** Sürüklerken hedefin önüne / arkasına çizilen çizgi. */
export function DropIndicator({ position, gap = 'item' }) {
  if (!position) return null
  const off = gap === 'section' ? (position === 'before' ? '-top-2.5' : '-bottom-2.5') : (position === 'before' ? '-top-1.5' : '-bottom-1.5')
  return (
    <span aria-hidden="true" data-slot="te-tpl-drop-indicator" data-position={position}
      className={cn('pointer-events-none absolute inset-x-1 z-10 h-0.5 rounded-full bg-primary', off)} />
  )
}

/** Seçili / sürüklenen öğe görünümü. */
export function reorderItemClass(state) {
  return cn(state.picked && 'ring-2 ring-primary ring-offset-2 ring-offset-background', state.dragging && 'opacity-60')
}

/** Sıralanabilir alan / yuva satırı (`<li>`): bırakma hedefi + çizgi. Düzenleme yokken düz `<li>`. */
export function ReorderItem({ group, id, className, children, ...rest }) {
  const { props, state } = useDropTarget(group, id)
  return (
    <li className={cn('relative', className, reorderItemClass(state))} {...rest} {...props}>
      <DropIndicator position={state.position} />
      {children}
    </li>
  )
}

/** Sıralanabilir bölüm kartı sarmalayıcısı: bırakma hedefi + çizgi. */
export function ReorderSection({ id, children }) {
  const { props, state } = useDropTarget('section', id)
  return (
    <div className={cn('relative rounded-xl', reorderItemClass(state))} {...props}>
      <DropIndicator position={state.position} gap="section" />
      {children}
    </div>
  )
}
