import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react'
import { Switch } from '@/components/shadcn/switch'
import { useT } from '../../i18n/index.jsx'
import { useIsMobile } from '../../hooks/use-mobile.js'
import { useLatestCallback } from '../../hooks/useLatestCallback.js'
import { markActivity } from '../../utils/crossTabActivity.js'
import { imageFromDataTransfer, shortcutFamily } from '../techerror/capture/captureModel.js'
import { renameClipboardFile } from '../techerror/capture/clipboardImage.js'
import { shortcutKeys } from '../techerror/capture/SlotCapture.jsx'
import { SEQ_FOCUS_TRIES_MS, focusIsFree, insideOverlay, isEditableTarget } from '../techerror/ImageFill.jsx'
import { MAX_IMAGES_PER_PROBLEM } from './routineModel.js'

/**
 * NÖBET RUTİNİ "SIRALI DOLDUR" (2026-12-03) — kanal raporunun Sıralı doldur'unun (`techerror/ImageFill.jsx`, C2) sorun
 * görsellerine uyarlaması. Açıkken pencere düzeyindeki Ctrl/⌘+V (yazı alanı, açık pencere / menü dışında) panodaki görseli
 * ÇALIŞILAN sorunun boş görsel yerine yükler:
 * <ul>
 *   <li>hedef = açık sorun yazma kutusu (birden çoksa en son tıklanan / en son açılan), yoksa en son tıklanan / odaklanan
 *       sorun kartı;</li>
 *   <li>dolu (en çok {@link MAX_IMAGES_PER_PROBLEM}) ya da salt okunur hedefe ASLA yüklenmez, başka soruna kendiliğinden
 *       geçilmez — durum satırı nedenini ve ne yapılacağını söyler;</li>
 *   <li>yüklemeden sonra odak hedefin görsel alanına taşınır — yalnız kullanıcı başka bir yere geçmediyse (kanal raporunun
 *       `focusIsFree` kuralı).</li>
 * </ul>
 * Anahtar varsayılan KAPALI, kişi başına (`sm.or.seqfill`, kişisel depolama — çıkışta silinir); yalnız anahtarın GÖRÜNDÜĞÜ
 * yerde çalışır (masaüstü / tablet ya da Görsel paneli; telefonda anahtar yok, yapıştırma dinlenmez).
 *
 * <p>İki bağlam: {@link RoutineFillContext} SABİT (kayıt, etkinleştirme, yükleme bildirimi — kartlar yeniden çizilmez),
 * {@link RoutineFillStateContext} yalnız göstergeyi besler. Sağlayıcı yoksa görsel alanları bugünkü gibi davranır.
 */
export const RoutineFillContext = createContext(null)
export const RoutineFillStateContext = createContext(null)

export const ROUTINE_SEQFILL_KEY = 'sm.or.seqfill'

export function readRoutineSeqFill() {
  try { return globalThis.localStorage?.getItem(ROUTINE_SEQFILL_KEY) === '1' } catch { return false }
}

export function writeRoutineSeqFill(on) {
  try {
    if (on) globalThis.localStorage?.setItem(ROUTINE_SEQFILL_KEY, '1')
    else globalThis.localStorage?.removeItem(ROUTINE_SEQFILL_KEY)
  } catch { /* depolama yok / dolu */ }
}

/** Sıralı yapıştırmanın yüklenmeyen sonucunun cümlesi (`{0}` = hedefin adı). Yüklendiyse null. */
export const ROUTINE_SEQ_OUTCOME_KEYS = Object.freeze({
  failed: 'or.seq.failed', full: 'or.seq.full', busy: 'or.seq.busy', kept: 'or.seq.kept', readOnly: 'or.seq.readOnly',
  gone: 'or.seq.gone', notUploaded: 'or.seq.failed',
})
export function routineSeqOutcomeKey(r) {
  if (r?.status === 'done') return null
  if (r?.status === 'failed') return ROUTINE_SEQ_OUTCOME_KEYS.failed
  return ROUTINE_SEQ_OUTCOME_KEYS[r?.reason] || ROUTINE_SEQ_OUTCOME_KEYS.notUploaded
}

/**
 * Hedef seçimi (saf): `entries` = `[{ key, kind: 'composer'|'problem', order }]`, `lastActive` = en son etkinleşen anahtar.
 * Yazma kutusu varsa: en son etkinleşen yazma kutusu, yoksa en son açılan. Yoksa: en son etkinleşen sorun kartı (yoksa null).
 */
export function pickRoutineTarget(entries, lastActive) {
  const list = Array.isArray(entries) ? entries : []
  const composers = list.filter((e) => e.kind === 'composer')
  if (composers.length) {
    const active = composers.find((e) => e.key === lastActive)
    if (active) return active
    return composers.reduce((a, b) => (b.order > a.order ? b : a))
  }
  return list.find((e) => e.kind === 'problem' && e.key === lastActive) || null
}

/**
 * Sağlayıcı. `readOnly`: gün salt okunur / rutin silinmiş (anahtar ve yapıştırma kapalı), `inPanel`: Görsel paneli.
 * Görsel alanları (`ProblemImages`, `ProblemComposer`) {@link useRoutineFillZone} ile kaydolur.
 */
export function RoutineImageFillProvider({ readOnly = false, inPanel = false, children }) {
  const t = useT()
  const isMobile = useIsMobile()
  const active = inPanel || !isMobile
  const activeRef = useRef(active)
  activeRef.current = active
  const readOnlyRef = useRef(readOnly)
  readOnlyRef.current = readOnly
  const [enabled, setEnabledState] = useState(readRoutineSeqFill)
  const enabledRef = useRef(enabled)
  enabledRef.current = enabled
  const [msg, setMsg] = useState(null)
  const [lastActive, setLastActive] = useState(null)
  const lastActiveRef = useRef(null)
  const [zones, setZones] = useState(0)
  const [tick, setTick] = useState(0)            // gösterge yeniden hesaplansın (yükleme / kayıt sonrası)
  const registry = useRef(new Map())             // anahtar → { ref, order }
  const orderSeq = useRef(0)
  const pending = useRef(new Set())
  const startFocus = useRef(new Map())
  const timers = useRef(new Set())
  useEffect(() => () => {
    for (const h of timers.current) clearTimeout(h)
    timers.current.clear()
  }, [])

  const handleOf = (key) => registry.current.get(key)?.ref?.current || null
  const entries = () => [...registry.current.entries()]
    .map(([key, v]) => ({ key, kind: v.ref?.current?.kind || 'problem', order: v.order }))
  const labelOf = (key) => {
    try { return handleOf(key)?.label?.() || '' } catch { return '' }
  }
  const freeAfter = (key) => focusIsFree((el) => !!handleOf(key)?.ownsFocus?.(el), startFocus.current.get(key) || null)

  const register = useCallback((key, ref) => {
    registry.current.set(key, { ref, order: ++orderSeq.current })
    setZones(registry.current.size)
    setTick((n) => n + 1)
    return () => {
      if (registry.current.get(key)?.ref !== ref) return
      registry.current.delete(key)
      setZones(registry.current.size)
      setTick((n) => n + 1)
      if (lastActiveRef.current === key) { lastActiveRef.current = null; setLastActive(null) }
    }
  }, [])

  const activate = useCallback((key) => {
    if (!key || lastActiveRef.current === key) return
    lastActiveRef.current = key
    setLastActive(key)
  }, [])

  /** Hedefe odak (sınırlı deneme; her denemede odağın hâlâ boşta olduğu yeniden denetlenir). */
  const focusZone = useLatestCallback((key) => {
    let done = false
    for (const ms of SEQ_FOCUS_TRIES_MS) {
      const h = setTimeout(() => {
        timers.current.delete(h)
        if (done) return
        if (!freeAfter(key)) { done = true; return }
        done = !!handleOf(key)?.focus?.()
      }, ms)
      timers.current.add(h)
    }
  })

  /**
   * Bir görsel alanı yükledi (ya da yazma kutusu sıraya aldı): anahtar açıkken o alan hedef olur; yer kaldıysa ve odak boştaysa
   * odak alana taşınır, kalmadıysa söylenir.
   */
  const onUploaded = useLatestCallback((key) => {
    setTick((n) => n + 1)
    if (!enabledRef.current || readOnlyRef.current || !activeRef.current) return
    const h = handleOf(key)
    if (!h) return
    activate(key)
    const label = labelOf(key)
    const room = Math.max(0, Number(h.room?.()) || 0)
    if (h.kind === 'composer') {
      setMsg(room > 0 ? t('or.seq.queued', label, room) : t('or.seq.queuedFull', label, MAX_IMAGES_PER_PROBLEM))
      return
    }
    if (room <= 0) { setMsg(t('or.seq.nowFull', label, MAX_IMAGES_PER_PROBLEM)); return }
    if (!freeAfter(key)) { setMsg(t('or.seq.uploadedStay', label, room)); return }
    setMsg(t('or.seq.uploaded', label, room))
    focusZone(key)
  })

  /** Pencere düzeyindeki yapıştırma: dosya hedefin BOŞ görsel yerine — dolu / salt okunur hedefe asla. */
  const pasteNext = useLatestCallback(async (file, image) => {
    const target = pickRoutineTarget(entries(), lastActiveRef.current)
    if (!target) { setMsg(t('or.seq.noTargetPaste')); return }
    const key = target.key
    const h = handleOf(key)
    const label = labelOf(key)
    if (!h) { setMsg(t('or.seq.gone')); return }
    if (h.isReadOnly?.()) { setMsg(t('or.seq.readOnly', label)); return }
    if ((Number(h.room?.()) || 0) <= 0) { setMsg(t('or.seq.full', label, MAX_IMAGES_PER_PROBLEM)); return }
    if (pending.current.has(key) || h.isBusy?.()) { setMsg(t('or.seq.busy', label)); return }
    if (h.hasKept?.()) { setMsg(t('or.seq.kept', label)); return }
    setMsg(t('or.seq.pasting', label))
    markActivity()
    pending.current.add(key)
    let a = null
    try { a = document.activeElement } catch { /* yok */ }
    startFocus.current.set(key, a)
    let r
    try {
      r = await h.upload(image ? renameClipboardFile(file, 'sorun') : file)
    } catch (e) {
      r = { status: 'failed', message: e?.message || '' }
    } finally {
      pending.current.delete(key)
      // Odak denemeleri (≤ 250 ms) başlangıç öğesini okuyabilsin diye biraz sonra bırakılır
      const hh = setTimeout(() => { timers.current.delete(hh); if (startFocus.current.get(key) === a) startFocus.current.delete(key) },
        SEQ_FOCUS_TRIES_MS[SEQ_FOCUS_TRIES_MS.length - 1] + 50)
      timers.current.add(hh)
    }
    const k = routineSeqOutcomeKey(r)
    if (k) setMsg(t(k, label, MAX_IMAGES_PER_PROBLEM))
  })

  // Pencere düzeyinde Ctrl/⌘+V (yalnız açıkken, anahtar GÖRÜNÜRKEN ve en az bir görsel alanı varken): yazı alanı, açık
  // pencere / menü ya da alanın kendi yapıştırması (preventDefault) değil
  useEffect(() => {
    if (!enabled || readOnly || !active || zones === 0) return undefined
    const onPaste = (e) => {
      if (e.defaultPrevented) return
      const el = e.target
      if (isEditableTarget(el) || insideOverlay(el)) return
      const { file, image } = imageFromDataTransfer(e.clipboardData)
      if (!file) return
      e.preventDefault()
      pasteNext(file, image)
    }
    window.addEventListener('paste', onPaste)
    return () => window.removeEventListener('paste', onPaste)
  }, [enabled, readOnly, active, zones, pasteNext])

  const setEnabled = useCallback((on) => {
    setEnabledState(!!on)
    writeRoutineSeqFill(!!on)
    setMsg(null)
  }, [])

  const refresh = useCallback(() => setTick((n) => n + 1), [])
  const api = useMemo(() => ({ register, activate, onUploaded, refresh }), [register, activate, onUploaded, refresh])

  // Gösterge: şu anki hedef ve kalan yeri
  const target = useMemo(() => {
    const e = pickRoutineTarget(entries(), lastActive)
    if (!e) return null
    const h = handleOf(e.key)
    if (!h) return null
    return { key: e.key, label: labelOf(e.key), room: Math.max(0, Number(h.room?.()) || 0), readOnly: !!h.isReadOnly?.() }
    // `tick` kayıt / yükleme değişince yeniden hesaplatır
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [lastActive, tick, zones])
  const state = useMemo(() => ({ enabled, setEnabled, target, msg, readOnly: !!readOnly, zones }),
    [enabled, setEnabled, target, msg, readOnly, zones])

  return (
    <RoutineFillContext.Provider value={api}>
      <RoutineFillStateContext.Provider value={state}>
        {children}
      </RoutineFillStateContext.Provider>
    </RoutineFillContext.Provider>
  )
}

/**
 * Görsel alanının kaydı: `key` (ör. `problem:12`, `composer:<id>`), `handle` = `{ kind, label(), room(), isBusy(),
 * isReadOnly(), hasKept(), upload(file) → { status, reason? }, focus() → boolean, ownsFocus(el) → boolean }`. Her çizimde
 * güncel işleyici kullanılır (kayıt değişmez). `version` değişince (görsel sayısı, yazılabilirlik) gösterge yeniden hesaplanır.
 * Dönen `{ activate, uploaded }` — alana dokunulunca / alan yükleyince çağrılır.
 */
export function useRoutineFillZone(key, handle, version = '') {
  const fill = useContext(RoutineFillContext)
  const ref = useRef(handle)
  ref.current = handle
  useEffect(() => {
    if (!fill || !key) return undefined
    return fill.register(key, ref)
  }, [fill, key])
  // Alanın görsel sayısı / yazılabilirliği değişince (silme, eşitleme okuması, rutin silindi) gösterge yeniden hesaplanır
  const firstVersion = useRef(true)
  useEffect(() => {
    if (firstVersion.current) { firstVersion.current = false; return }
    if (fill && key) fill.refresh()
  }, [fill, key, version])
  const activate = useCallback(() => { fill?.activate(key) }, [fill, key])
  const uploaded = useCallback(() => { fill?.onUploaded(key) }, [fill, key])
  return { activate, uploaded, present: !!fill }
}

/** Sorun kartının etkinleştirme işleyicisi (kartın tamamına tıklama / odak hedefi seçer). Sağlayıcı yoksa no-op. */
export function useRoutineFillActivate(key) {
  const fill = useContext(RoutineFillContext)
  return useCallback(() => { if (key) fill?.activate(key) }, [fill, key])
}

/**
 * "Sıralı doldur" anahtarı + "Hedef: <sorun> (n görsel daha)" + son işlemin cümlesi. Klavye kısayoluyla çalıştığından
 * masaüstüne özgü (telefonda yok — ekrandan alma ve panel gibi); salt okunur günde yok.
 */
export function RoutineSeqFillBar({ inPanel = false }) {
  const s = useContext(RoutineFillStateContext)
  const t = useT()
  const isMobile = useIsMobile()
  if (!s || s.readOnly || (isMobile && !inPanel)) return null
  const id = inPanel ? 'or-seqfill-panel' : 'or-seqfill'
  const keys = shortcutKeys(shortcutFamily())
  const tg = s.target
  return (
    <div className="flex min-w-0 flex-col gap-1.5 rounded-lg border bg-muted/30 px-3 py-2" data-slot="or-seqfill"
      data-enabled={s.enabled ? 'true' : 'false'}>
      <div className="flex items-start gap-3">
        <Switch id={id} checked={s.enabled} onCheckedChange={(c) => s.setEnabled(c === true)} aria-describedby={`${id}-h`}
          className="mt-0.5" />
        <div className="flex min-w-0 flex-col gap-0.5">
          <label htmlFor={id} className="text-sm font-medium leading-snug">{t('or.seq.label')}</label>
          <p id={`${id}-h`} className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {t('or.seq.hint', keys.paste, MAX_IMAGES_PER_PROBLEM)}
          </p>
        </div>
      </div>
      {s.enabled && (
        <p className="m-0 text-sm font-medium [overflow-wrap:anywhere]" data-slot="or-seqfill-next"
          data-target={tg?.key || ''} data-room={tg ? tg.room : ''}>
          {!tg ? t('or.seq.noTarget')
            : tg.readOnly ? t('or.seq.targetReadOnly', tg.label)
              : tg.room > 0 ? t('or.seq.target', tg.label, tg.room) : t('or.seq.targetFull', tg.label, MAX_IMAGES_PER_PROBLEM)}
        </p>
      )}
      {/* Son işlemin cümlesi (görsel nereye gitti, neden gitmedi) — ekran okuyucuya da söylenir */}
      <p className={s.enabled && s.msg ? 'm-0 text-xs text-muted-foreground [overflow-wrap:anywhere]' : 'sr-only'}
        role="status" aria-live="polite" data-slot="or-seqfill-msg">{s.enabled ? s.msg || '' : ''}</p>
    </div>
  )
}
