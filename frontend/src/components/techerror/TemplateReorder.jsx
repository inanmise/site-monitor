// Şablon düzenleyicide sıralama ve kopyalama (paket D, 2026-12-25): bölüm, alan, görsel yuvası, renkli kutucuk, özet cümlesi,
// tablo sütunu ve tablo satırı tutamaktan BASILI TUTUP SÜRÜKLEYEREK (pointer olayları — fare, dokunmatik, kalem; Chromium,
// Firefox, Safari; yeni bağımlılık yok) ya da klavyeyle (tutamağa odaklan → Boşluk / Enter seç → ↑ / ↓ taşı → Boşluk / Enter
// bırak, Escape vazgeç) taşınır; her adım `aria-live` ile duyurulur. Tutamak dokunmatikte de görünür (40 px); mevcut ↑ ↓
// düğmeleri kalır. Sürükleme yalnız kendi listesine bırakır (bölüm → bölümler, alan → ölçü bölümlerinin alanları, kutucuk /
// cümle / sütun / satır → yalnız kendi listesi). Kopyalama aynı bağlamdan: kopya hemen arkaya, YENİ kimliklerle
// (templateEditOps). Yalnız taslak değişir.
import { createContext, useCallback, useContext, useEffect, useId, useLayoutEffect, useRef, useState } from 'react'
import { Copy, GripVertical } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { useToast } from '../ui/Toast.jsx'
import KebabMenu from '../ui/KebabMenu.jsx'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { LIMITS } from './techErrorModel.js'
import {
  dropIndex, duplicateItem, duplicateSection, importSection, itemPosition, locateItem, moveItem, moveTo, reorderSection, stepItem,
} from './templateEditOps.js'

export const TemplateOpsContext = createContext(null)

/** Kenara bu kadar piksel yaklaşınca sürükleme sırasında sayfa kayar. */
export const AUTO_SCROLL_EDGE_PX = 80
const AUTO_SCROLL_MAX_STEP = 24
const SCROLL_PARENT_MAX_DEPTH = 50
/** Klavye ile seçimden hemen sonra gelen sentetik tıklama (ekran okuyucu) ikinci kez seçim yapmasın. */
const KEY_CLICK_GUARD_MS = 400
/** Bu kadar piksel kıpırdamadan sürükleme başlamaz: dokunma / tıklama bugünkü gibi yalnız odaklar. */
export const DRAG_THRESHOLD_PX = 5
/** Bırakılmamış bir sürükleme en çok bu kadar sürer (kaybolan pointerup — sonsuz kaydırma döngüsü olmasın). */
export const DRAG_MAX_MS = 5 * 60 * 1000
const TARGET_MAX_DEPTH = 40
/** Taslak üzerinden taşınan gruplar; diğerleri (`tiles:<bölüm>` …) `useListReorder` ile kayıtlı listelerdir. */
const DRAFT_GROUPS = new Set(['section', 'fields', 'slots'])

const keyOf = (group, id) => `${group}:${id}`

/**
 * Noktanın altındaki, sürüklenen öğeyle AYNI gruptaki bırakma hedefi. Hedefler iç içe olabilir (alan bölümün içinde):
 * en yakın hedef başka gruptansa dıştakine yürünür (sınırlı). Yoksa null.
 */
export function reorderTargetAt(x, y, group) {
  if (typeof document === 'undefined' || typeof document.elementFromPoint !== 'function') return null
  if (!Number.isFinite(x) || !Number.isFinite(y)) return null
  let el = null
  try { el = document.elementFromPoint(x, y) } catch { el = null }
  for (let depth = 0; el && depth < TARGET_MAX_DEPTH; depth++) {
    const box = typeof el.closest === 'function' ? el.closest('[data-reorder-item]') : null
    if (!box) return null
    if (box.getAttribute('data-reorder-group') === group) return { el: box, id: box.getAttribute('data-reorder-id') }
    el = box.parentElement
  }
  return null
}

/** Hedefin dikey ortasına göre önüne mi arkasına mı bırakılır. */
export function dropPosition(y, rect) {
  if (!rect || !Number.isFinite(y)) return 'after'
  return y < rect.top + rect.height / 2 ? 'before' : 'after'
}

const requestFrame = (fn) => (typeof window !== 'undefined' && typeof window.requestAnimationFrame === 'function'
  ? window.requestAnimationFrame(fn) : setTimeout(fn, 16))
const cancelFrame = (id) => {
  if (typeof window !== 'undefined' && typeof window.cancelAnimationFrame === 'function') window.cancelAnimationFrame(id)
  else clearTimeout(id)
}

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
  const focusTimerRef = useRef(null)
  const gestureRef = useRef(null)
  const rafRef = useRef(0)
  const engineRef = useRef(null)
  const enabledRef = useRef(enabled)
  enabledRef.current = enabled
  // Kayıtlı listeler (kutucuk / özet cümlesi / tablo sütunu / satırı): grup → { current: adaptör } ref'i
  const [lists] = useState(() => new Map())
  const registerList = useCallback((group, ref) => {
    lists.set(group, ref)
    return () => { if (lists.get(group) === ref) lists.delete(group) }
  }, [lists])

  useEffect(() => () => {
    stopGesture(true)
    if (focusTimerRef.current) clearTimeout(focusTimerRef.current)
  }, [])

  // Kayıt sürerken (kilit) seçim bırakılır ve sürükleme iptal edilir: taslak değişmez
  useEffect(() => {
    if (enabled) return
    if (gestureRef.current) engineRef.current?.cancelDrag()
    if (!pickedRef.current) return
    pickedRef.current = null
    originRef.current = null
    setPicked(null)
  }, [enabled])

  const announce = (msg) => {
    flipRef.current = !flipRef.current
    setLive(`${msg}${flipRef.current ? '​' : ''}`)
  }

  const labels = () => labelsRef?.current || { section: (s) => s?.title || '', item: (_l, it) => it?.label || '' }

  const isList = (group) => !DRAFT_GROUPS.has(group)
  const listOf = (group) => lists.get(group)?.current || null
  const listIds = (group) => {
    try { return listOf(group)?.ids() || [] } catch { return [] }
  }

  const labelOf = (draft, group, id) => {
    if (isList(group)) {
      try { return String(listOf(group)?.itemLabel?.(id) ?? '') } catch { return '' }
    }
    const L = labels()
    if (group === 'section') {
      const s = (draft?.sections || []).find((x) => x.id === id)
      return s ? L.section(s) : ''
    }
    const pos = itemPosition(draft, group, id)
    return pos ? L.item(group, pos.section[group][pos.index]) : ''
  }

  /** Kayıtlı listede taşı (sınır kırpılır); duyuru metni için yeni sıra + adet döner, değişmezse null. */
  const moveInList = (group, id, toIndex) => {
    const ad = listOf(group)
    if (!ad) return null
    const ids = listIds(group)
    const from = ids.indexOf(id)
    if (from < 0) return null
    const to = Math.max(0, Math.min(ids.length - 1, toIndex))
    if (to === from) return null
    ad.onMoveTo(from, to)
    return { to, count: ids.length, listLabel: ad.listLabel || '' }
  }

  const listText = (name, moved) => t('te.tplx.listMoved', name, moved.listLabel, moved.to + 1, moved.count)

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

  // Listede öğenin adı sırasına göre değişebilir ("3. cümle"): seçim / sürükleme başındaki ad kullanılır
  const nameOf = (p, draft = draftRef.current) => (isList(p.group) && p.label ? p.label : labelOf(draft, p.group, p.id))

  const commit = () => {
    const p = pickedRef.current
    if (!p) return
    clearPick()
    announce(t('te.tplx.dropped', nameOf(p)))
  }

  const cancel = () => {
    const p = pickedRef.current
    if (!p) return
    const origin = originRef.current
    clearPick()
    if (isList(p.group)) {
      // Liste taslağın dışında kimlik tutabilir (özet cümleleri): taslak geri yüklenmez, öğe eski sırasına taşınır
      const cur = listIds(p.group).indexOf(p.id)
      if (cur >= 0 && p.originIndex >= 0 && cur !== p.originIndex) {
        movingRef.current = true
        moveInList(p.group, p.id, p.originIndex)
        focusHandle(p.group, p.id)
      }
      announce(t('te.tplx.cancelled', nameOf(p)))
      return
    }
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

  const pick = (group, id, label) => {
    const src = draftRef.current
    if (!src) return
    let index = 0
    let count = 0
    if (group === 'section') {
      index = src.sections.findIndex((s) => s.id === id)
      count = src.sections.length
    } else if (isList(group)) {
      const ids = listIds(group)
      index = ids.indexOf(id)
      count = ids.length
      if (index < 0) return
    } else {
      const pos = itemPosition(src, group, id)
      index = pos?.index ?? 0
      count = pos?.count ?? 0
    }
    const p = { group, id, label: isList(group) ? (label || labelOf(src, group, id)) : '', originIndex: index }
    pickedRef.current = p
    originRef.current = src
    setPicked({ group, id })
    announce(t('te.tplx.picked', nameOf(p, src), Math.max(0, index) + 1, count))
  }

  const togglePick = (group, id, label) => {
    const p = pickedRef.current
    if (p && p.group === group && p.id === id) { commit(); return }
    if (p) commit()
    pick(group, id, label)
  }

  const step = (group, id, delta) => {
    const src = draftRef.current
    if (!src) return
    if (isList(group)) {
      const p = pickedRef.current
      const name = p && p.group === group && p.id === id ? nameOf(p, src) : labelOf(src, group, id)
      const ids = listIds(group)
      const i = ids.indexOf(id)
      if (i < 0) return
      const j = i + delta
      if (j < 0 || j >= ids.length) { announce(t('te.tplx.edge', name)); return }
      movingRef.current = true
      const moved = moveInList(group, id, j)
      if (!moved) { movingRef.current = false; return }
      announce(listText(name, moved))
      focusHandle(group, id)
      return
    }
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

  const onHandleKeyDown = (group, id, label, e) => {
    if (!enabled) return
    const k = e.key
    // Sürükleme sürerken klavye seçimi başlamaz (Escape sürüklemeyi pencere dinleyicisinde iptal eder)
    if (gestureRef.current?.started) return
    if (k === 'Enter' || k === ' ' || k === 'Spacebar') {
      e.preventDefault()
      if (e.repeat) return
      lastKeyRef.current = Date.now()
      togglePick(group, id, label)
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

  const onHandleClick = (group, id, label, e) => {
    // Fare / dokunma tıklaması yalnız odaklar; klavye / ekran okuyucu etkinleştirmesi (detail 0) seçimi değiştirir
    if (!enabled || e.detail !== 0) return
    if (Date.now() - lastKeyRef.current < KEY_CLICK_GUARD_MS) return
    togglePick(group, id, label)
  }

  const onHandleBlur = (group, id) => {
    if (movingRef.current) return
    const p = pickedRef.current
    if (p && p.group === group && p.id === id) commit()
  }

  // ── Basılı tutup sürükleme (pointer olayları: fare, dokunmatik, kalem) ─────────────────────────────────
  // Akış: tutamakta pointerdown → eşik (DRAG_THRESHOLD_PX) aşılınca sürükleme başlar → hedef `elementFromPoint` ile
  // aynı gruptaki `[data-reorder-item]`; kenarda rAF döngüsü kaydırır → pointerup'ta bırakılır. pointercancel /
  // Escape / pencere odağı kaybı / sekme gizlenmesi / tutamağın DOM'dan çıkması / kilit / DRAG_MAX_MS = değişiklik yok.
  // Pencere dinleyicileri en güncel işlevleri `engineRef` üzerinden çağırır (eski render kapanışı kullanılmaz).

  const setOverState = (v) => {
    const o = overRef.current
    if (o === v) return
    if (o && v && o.key === v.key && o.position === v.position) return
    overRef.current = v
    setOver(v)
  }

  /** Hareketi bitirir (dinleyiciler, kaydırma döngüsü, zaman sınırı, gövde stili, işaretçi yakalama). `quiet` = durum yazma. */
  const stopGesture = (quiet = false) => {
    const g = gestureRef.current
    gestureRef.current = null
    if (rafRef.current) { cancelFrame(rafRef.current); rafRef.current = 0 }
    if (!g) return null
    try { g.detach?.() } catch { /* dinleyici zaten yok */ }
    if (g.timer) clearTimeout(g.timer)
    if (g.started && typeof document !== 'undefined' && document.body) {
      document.body.style.userSelect = g.prevUserSelect || ''
      document.body.style.cursor = g.prevCursor || ''
    }
    try {
      if (g.handle?.hasPointerCapture?.(g.pointerId)) g.handle.releasePointerCapture(g.pointerId)
    } catch { /* yakalama yok */ }
    dragRef.current = null
    overRef.current = null
    if (!quiet) {
      setDrag(null)
      setOver(null)
    }
    return g
  }

  /** Sürüklemeyi değişiklik yapmadan bırakır; başlamış bir sürükleme duyurulur. */
  const cancelDrag = () => {
    const g = stopGesture()
    if (g?.started) announce(t('te.tplx.cancelled', nameOf(g)))
  }

  const updateOver = (g) => {
    const target = reorderTargetAt(g.x, g.y, g.group)
    if (!target || target.id == null || target.id === g.id) { setOverState(null); return }
    let rect = null
    try { rect = target.el.getBoundingClientRect() } catch { rect = null }
    setOverState({ key: keyOf(g.group, target.id), id: target.id, position: dropPosition(g.y, rect) })
  }

  /** Kenar kaydırma + hedef tazeleme döngüsü; yalnız sürükleme sürerken çalışır. */
  const tick = () => {
    rafRef.current = 0
    const g = gestureRef.current
    if (!g?.started) return
    if (!g.handle?.isConnected || !enabledRef.current) { cancelDrag(); return }
    let top = 0
    let bottom = typeof window !== 'undefined' ? window.innerHeight : 0
    if (g.scroller && g.scroller !== window) {
      try {
        const r = g.scroller.getBoundingClientRect()
        top = r.top
        bottom = r.bottom
      } catch { /* ölçülemez */ }
    }
    const dy = autoScrollStep(g.y, top, bottom)
    if (dy) {
      try {
        if (!g.scroller || g.scroller === window) window.scrollBy(0, dy)
        else g.scroller.scrollTop += dy
      } catch { /* kaydırılamaz */ }
    }
    // Kaydırma (kenar ya da tekerlek) işaretçinin altındaki öğeyi değiştirir
    updateOver(g)
    rafRef.current = requestFrame(() => engineRef.current?.tick())
  }

  const beginDrag = (g) => {
    g.started = true
    if (pickedRef.current) clearPick()
    g.scroller = scrollParent(g.handle)
    if (typeof document !== 'undefined' && document.body) {
      g.prevUserSelect = document.body.style.userSelect
      g.prevCursor = document.body.style.cursor
      document.body.style.userSelect = 'none'
      document.body.style.cursor = 'grabbing'
    }
    dragRef.current = { group: g.group, id: g.id }
    setDrag({ group: g.group, id: g.id })
    if (!rafRef.current) rafRef.current = requestFrame(() => engineRef.current?.tick())
  }

  const moveGesture = (e) => {
    const g = gestureRef.current
    if (!g || e.pointerId !== g.pointerId) return
    if (Number.isFinite(e.clientX)) g.x = e.clientX
    if (Number.isFinite(e.clientY)) g.y = e.clientY
    // Fare tuşu pencere dışında bırakıldıysa (pointerup gelmedi) hareket biter
    const released = g.pointerType === 'mouse' && e.buttons === 0
    if (!g.started) {
      if (released) { stopGesture(); return }
      if (Math.hypot(g.x - g.x0, g.y - g.y0) < DRAG_THRESHOLD_PX) return
      if (!g.handle?.isConnected || !enabledRef.current) { stopGesture(); return }
      beginDrag(g)
    } else if (released) {
      cancelDrag()
      return
    }
    if (e.cancelable) e.preventDefault()
    updateOver(g)
  }

  const upGesture = (e) => {
    const g = gestureRef.current
    if (!g || e.pointerId !== g.pointerId) return
    // Eşik aşılmadı: dokunma / tıklama — bugünkü gibi yalnız odak, taşıma yok
    if (!g.started) { stopGesture(); return }
    if (Number.isFinite(e.clientX)) g.x = e.clientX
    if (Number.isFinite(e.clientY)) g.y = e.clientY
    // Taslak sürükleme sırasında değiştiyse (yükleme, içe alma, kayıt) tutamak DOM'dan çıkmıştır: bırakılmaz
    const alive = !!g.handle?.isConnected && enabledRef.current
    if (alive) updateOver(g)
    const o = overRef.current
    stopGesture()
    if (!alive || !o || o.id === g.id) { announce(t('te.tplx.cancelled', nameOf(g))); return }
    drop(g, o.id, o.position)
  }

  const onHandlePointerDown = (group, id, label, e) => {
    if (!enabledRef.current || gestureRef.current) return
    if (e.isPrimary === false) return
    // Yalnız birincil tuş (fare sol tuşu, dokunma, kalem ucu)
    if (typeof e.button === 'number' && e.button > 0) return
    if (typeof window === 'undefined') return
    const handle = e.currentTarget
    const g = {
      pointerId: e.pointerId,
      pointerType: e.pointerType || 'mouse',
      group,
      id,
      label: isList(group) ? (label || labelOf(draftRef.current, group, id)) : '',
      x0: e.clientX,
      y0: e.clientY,
      x: e.clientX,
      y: e.clientY,
      started: false,
      handle,
      scroller: null,
      timer: 0,
      detach: null,
    }
    try { handle?.setPointerCapture?.(e.pointerId) } catch { /* yakalanamaz: pencere dinleyicileri yeter */ }
    const onMove = (ev) => engineRef.current?.move(ev)
    const onUp = (ev) => engineRef.current?.up(ev)
    const onCancelEv = (ev) => { if (ev.pointerId === g.pointerId) engineRef.current?.cancelDrag() }
    const onKey = (ev) => {
      if (ev.key !== 'Escape' && ev.key !== 'Esc') return
      if (gestureRef.current?.started) {
        ev.preventDefault()
        ev.stopPropagation()
      }
      engineRef.current?.cancelDrag()
    }
    const onBlur = () => engineRef.current?.cancelDrag()
    const onVis = () => { if (document.visibilityState === 'hidden') engineRef.current?.cancelDrag() }
    const onMenu = (ev) => { if (gestureRef.current?.started) ev.preventDefault() }
    window.addEventListener('pointermove', onMove)
    window.addEventListener('pointerup', onUp)
    window.addEventListener('pointercancel', onCancelEv)
    window.addEventListener('keydown', onKey, true)
    window.addEventListener('blur', onBlur)
    window.addEventListener('contextmenu', onMenu, true)
    document.addEventListener('visibilitychange', onVis)
    g.detach = () => {
      window.removeEventListener('pointermove', onMove)
      window.removeEventListener('pointerup', onUp)
      window.removeEventListener('pointercancel', onCancelEv)
      window.removeEventListener('keydown', onKey, true)
      window.removeEventListener('blur', onBlur)
      window.removeEventListener('contextmenu', onMenu, true)
      document.removeEventListener('visibilitychange', onVis)
    }
    g.timer = setTimeout(() => engineRef.current?.cancelDrag(), DRAG_MAX_MS)
    gestureRef.current = g
  }

  const drop = (d, targetId, position) => {
    if (isList(d.group)) {
      const ids = listIds(d.group)
      const from = ids.indexOf(d.id)
      const target = ids.indexOf(targetId)
      const name = nameOf(d)
      if (from < 0 || target < 0) { announce(t('te.tplx.cancelled', name)); return }
      const moved = moveInList(d.group, d.id, dropIndex(from, target, position))
      if (moved) announce(listText(name, moved))
      return
    }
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

  engineRef.current = { move: moveGesture, up: upGesture, cancelDrag, tick }

  const handleProps = (group, id, label) => ({
    disabled: !enabled,
    'aria-label': t('te.tplx.handle', label),
    'aria-pressed': !!(picked && picked.group === group && picked.id === id),
    'aria-describedby': helpId,
    'data-reorder-handle': keyOf(group, id),
    onKeyDown: (e) => onHandleKeyDown(group, id, label, e),
    onKeyUp: onHandleKeyUp,
    onClick: (e) => onHandleClick(group, id, label, e),
    onBlur: () => onHandleBlur(group, id),
    onPointerDown: (e) => onHandlePointerDown(group, id, label, e),
    // Basılı tutunca dokunmatikte bağlam menüsü / metin seçimi açılmasın
    onContextMenu: (e) => { if (enabled) e.preventDefault() },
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

  return {
    canEdit: !!canEdit, enabled, helpId, live, handleProps, stateOf, duplicate, importSection: importFrom, registerList,
  }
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

/**
 * Sürükleme tutamağı: basılı tutup sürükle (fare / dokunmatik) ya da klavyeyle seç-taşı. Dokunmatikte de görünür
 * (40 px); `touch-none` sayfanın tutamaktan kaydırılmasını engeller, uzun basma bağlam menüsü açmaz.
 */
export function ReorderHandle({ group, id, label }) {
  const ops = useContext(TemplateOpsContext)
  if (!ops?.canEdit) return null
  const st = ops.stateOf(group, id)
  return (
    <Button type="button" variant="ghost" size="icon"
      className={cn('size-8 shrink-0 cursor-grab touch-none select-none text-muted-foreground [-webkit-touch-callout:none]',
        'active:cursor-grabbing pointer-coarse:size-10',
        st.picked && 'bg-primary/10 text-primary ring-2 ring-primary',
        st.dragging && 'cursor-grabbing bg-primary/10 text-primary')}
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
      'data-reorder-item': `${group}:${id}`,
      'data-reorder-group': group,
      'data-reorder-id': id,
      'data-reorder-state': state.picked ? 'picked' : state.dragging ? 'dragging' : undefined,
    },
  }
}

/**
 * Taslağın dışında tutulan sıralı listeyi (renkli kutucuklar, özet cümleleri, tablo sütun / satırları) sürükleme ve
 * klavye taşımasına bağlar. `group` bölüme özgü olmalı (`tiles:<bölüm>`): sürükleme yalnız kendi listesine bırakır.
 * `ids` dizi ya da dizi döndüren işlev; `onMoveTo(from, to)` mevcut taşıma işlevini çağırır; `itemLabel(id)` duyuru adı.
 */
export function useListReorder({ group, ids, onMoveTo, itemLabel, listLabel }) {
  const ops = useContext(TemplateOpsContext)
  const ref = useRef(null)
  // Dizi olarak verilen sıra bir sonraki render'a kadar eskidir: arka arkaya iki taşıma (hızlı ok tuşu) aynı eski sıradan
  // hesaplanmasın diye taşınan sıra o render'a dek burada tutulur (her render ref'i taze değerlerle yeniden kurar).
  const adapter = {
    pending: null,
    ids: () => {
      if (adapter.pending) return adapter.pending
      const v = typeof ids === 'function' ? ids() : ids
      return Array.isArray(v) ? v : []
    },
    onMoveTo: (from, to) => {
      const before = adapter.ids()
      onMoveTo(from, to)
      if (typeof ids !== 'function') adapter.pending = moveTo(before, from, to)
    },
    itemLabel,
    listLabel: listLabel || '',
  }
  ref.current = adapter
  const register = ops?.registerList
  useLayoutEffect(() => (register ? register(group, ref) : undefined), [register, group])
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
