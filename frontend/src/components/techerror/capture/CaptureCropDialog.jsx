import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState } from 'react'
import { Keyboard, Maximize2, MousePointerClick, Pause, Play, Radio, RefreshCw, Upload, X } from 'lucide-react'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/shadcn/dialog'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import { useT } from '../../../i18n/index.jsx'
import AlertBanner from '../../ui/AlertBanner.jsx'
import SegmentedControl from '../../ui/SegmentedControl.jsx'
import { PHONE_FULLSCREEN } from '../../ui/modalClasses.js'
import {
  DRAG_THRESHOLD, HANDLES, clampRect, drawRect, fitScale, fullRect, isFullRect, keyRect, moveRect, pointInRect, resizeRect,
  sourceRect, toDisplayRect, toSourcePoint,
} from './captureModel.js'
import { mountFrame } from './frameReader.js'
import { SharePreview, SurfaceIcon, sourceName, surfaceKind } from './shareSource.jsx'

/** Tutamağın seçim kutusundaki yeri (yüzde) ve imleci. */
const HANDLE_POS = {
  nw: ['0%', '0%', 'cursor-nwse-resize'], n: ['50%', '0%', 'cursor-ns-resize'], ne: ['100%', '0%', 'cursor-nesw-resize'],
  e: ['100%', '50%', 'cursor-ew-resize'], se: ['100%', '100%', 'cursor-nwse-resize'], s: ['50%', '100%', 'cursor-ns-resize'],
  sw: ['0%', '100%', 'cursor-nesw-resize'], w: ['0%', '50%', 'cursor-ew-resize'],
}

/** Kaydırma durumu → durum satırının metni (canlıyken). Bilinmeyen durum nötr metne düşer. */
const SCROLL_TEXT = {
  on: 'te.cap.scrollOn',
  asking: 'te.cap.scrollAsking',
  ask: 'te.cap.scrollAsk',
  failed: 'te.cap.scrollFailed',
  denied: 'te.cap.scrollDenied',
  unsupported: 'te.cap.scrollUnsupported',
}

/**
 * Canlıyken "kaydırmak istiyorum" anlamına gelen tuşlar. Tarayıcı paylaşılan sekmeyi tuşla kaydırmaya izin vermez (yalnız
 * gerçek tekerlek / dokunmatik yüzey hareketi iletilir) — bu tuşlar görüntüyü dondurmaz, klavye ipucunu vurgular.
 */
export const LIVE_SCROLL_KEYS = new Set(['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight', 'PageUp', 'PageDown', 'Home', 'End', ' ', 'Spacebar'])

/**
 * KIRPMA PENCERESİ (2026-10-18): paylaşılan yüzeyden alınan kare kutuya sığdırılır; kullanıcı yüklenecek alanı
 * sürükleyerek seçer (fare, kalem, dokunma), sekiz tutamakla boyutlandırır, içinden sürükleyerek taşır. Klavye: oklar
 * 1 px (Shift 10 px) taşır, Alt / Option + oklar boyutlandırır, Enter yükler. "Tümünü seç", canlı ölçü (kaynak
 * pikselleri), "Yeniden çek" (aynı paylaşımdan yeni kare — seçim korunur, yeni kareye sığdırılır), "Vazgeç", "Bu alanı
 * yükle". Seçim modelde (captureModel) kaynak pikselleriyle tutulur; yükleme tam sayı bölgeyle yapılır.
 *
 * <p>CANLI KİP (2026-11-19, kullanıcı isteği: "paylaşılan ekranda aşağı yukarı gidebilmeliyim, istediğim noktayı seçip
 * alabilmeliyim"): `live` iken sahnedeki tuval paylaşılan sekmeyi CANLI gösterir (çizimi çağıran yapar); sahnenin
 * üstündeki saydam katman (`te-cap-pad`, `onPad` ile çağırana verilir) fare tekerleğini / dokunmatik yüzey kaydırmasını
 * paylaşılan sekmeye iletir. Sahneye basmak (seçime başlamak) ya da "Dondur" görüntüyü dondurur (`onFreeze` —
 * eşzamanlı), sonra seçim bugünkü gibi yapılır. Canlıyken ok / sayfa tuşları (`LIVE_SCROLL_KEYS`) görüntüyü DONDURMAZ:
 * tarayıcı tuşla kaydırmaya izin vermediği için klavye ipucu (`te-cap-keys-hint`) vurgulanır ve sesli söylenir (2026-11-20). "Canlıya dön" (`onResume`) yeniden canlıya alır; seçim tüm kareye döner (kaydırınca eski seçimin
 * anlamı kalmaz). `canLive` yokken (pencere / tüm ekran paylaşımı) pencere bugünkü donuk kipte kalır ve `scrollHint` ile
 * nedenini söyler. Canlı özellikler verilmezse (eski çağrı) pencere bugünkü gibidir.
 *
 * <p>`onPad` KARARLI bir fonksiyon olmalıdır (ör. `setState`): `ref` olarak verilir; her çizimde değişen bir fonksiyon
 * katmanı her çizimde boş → öğe diye yeniden bildirir.
 *
 * <p>KAYNAK SEÇİCİ (2026-12-24, çoklu paylaşım): `shares` (oturumun canlı paylaşımları) birden çoksa — ya da açık karenin
 * paylaşımı kapanmış ve başka bir paylaşım açıksa — başlığın altında "Kaynak" seçicisi çizilir (`te-cap-source`): her
 * paylaşım sıra numarası, küçük canlı önizleme (paylaşımın kendi akışı), yüzey simgesi ve adıyla (ad sarar; adı olmayan
 * paylaşım "Sekme 2" gibi kalıcı numaralı ad alır). Seçim `onSwitchShare(kimlik)` çağırır; çağıran o paylaşımdan yeni
 * kare alır (sekmeyse canlı, değilse donuk — seçim yeni kareye sığdırılır). Sahne odaktayken DÜZ 1–9 tuşları aynı işi
 * görür (inceleme 2026-12-24: Alt + rakam Linux Chrome'da sekme değiştirme kısayoludur, tarayıcı önce alır). `shares`
 * verilmezse (eski çağrı) seçici yoktur.
 *
 * <p>YENİ KARE YÜKLENİRKEN (`switching` ya da `retaking`): onay, Enter, "Yeniden çek", "Canlıya dön", "Dondur", sahnede
 * seçim ve kaynak seçenekleri KAPALIDIR (görünür biçimde) ve durum satırı "Çekiliyor…" der — eski kare yüklenmez,
 * iki okuma yarışmaz.
 */
export default function CaptureCropDialog({
  open, frame, label, busy = false, retaking = false, error = null, onRetake, onConfirm, onCancel, returnFocusRef,
  live = false, canLive = false, scroll = 'off', scrollHint = false, liveEnded = false,
  onFreeze, onResume, onEnableScroll, onPad, onActivity,
  shares = null, shareId = null, switching = false, onSwitchShare,
}) {
  const t = useT()
  const W = frame?.width || 0
  const H = frame?.height || 0
  const [rect, setRect] = useState(() => fullRect(W, H))
  const rectRef = useRef(rect)
  rectRef.current = rect
  // Kutu ve kare yuvası DURUM olarak tutulur: içerik portal ile bir tur sonra bağlanır (ref ilk etkide boş kalırdı)
  const [boxEl, setBoxEl] = useState(null)
  const stageRef = useRef(null)
  const [hostEl, setHostEl] = useState(null)
  const drag = useRef(null)
  const [box, setBox] = useState({ w: 0, h: 0 })
  const keysId = useId()
  const liveRef = useRef(live)
  liveRef.current = live
  // Canlıyken basılan kaydırma tuşu sayısı: > 0 iken klavye ipucu vurgulanır ve ekran okuyucuya yeniden söylenir
  const [keyNote, setKeyNote] = useState(0)
  useEffect(() => { if (!live) setKeyNote(0) }, [live])

  // Yeni kare (yeniden çek): seçim korunur, yeni ölçüye sığdırılır. Canlıyken ölçü değişirse (paylaşılan pencere
  // boyutlandı, kaynak değişti) seçim tüm kare kalır
  const dims = useRef({ W, H })
  useEffect(() => {
    if (dims.current.W === W && dims.current.H === H) return
    dims.current = { W, H }
    setRect((r) => (liveRef.current ? fullRect(W, H) : clampRect(r, W, H)))
  }, [W, H])

  // Canlıya dönüş: seçim tüm kareye döner (kaydırılınca eski seçimin yeri anlamını yitirir)
  const wasLive = useRef(live)
  useEffect(() => {
    if (live && !wasLive.current) setRect(fullRect(dims.current.W, dims.current.H))
    wasLive.current = live
  }, [live])

  // Kutu ölçüsü (görüntü buna sığdırılır)
  useLayoutEffect(() => {
    const el = boxEl
    if (!el) return undefined
    const measure = () => setBox((b) => {
      const w = el.clientWidth
      const h = el.clientHeight
      return b.w === w && b.h === h ? b : { w, h }
    })
    measure()
    if (typeof ResizeObserver === 'undefined') return undefined
    const ro = new ResizeObserver(measure)
    ro.observe(el)
    return () => ro.disconnect()
  }, [boxEl])

  // Karenin kendi tuvali sahnede gösterilir (ikinci kopya yok)
  useLayoutEffect(() => { mountFrame(frame, hostEl) }, [frame, hostEl])

  const scale = fitScale(W, H, box.w, box.h)
  const dw = Math.max(1, Math.floor(W * scale))
  const dh = Math.max(1, Math.floor(H * scale))
  const shown = toDisplayRect(rect, dw / (W || 1))
  const out = sourceRect(rect, W, H)
  const full = isFullRect(rect, W, H)
  const sizeText = t('te.cap.size', out.w, out.h, W, H)

  // Ekran okuyucuya ölçü SÜRÜKLEME BİTİNCE söylenir (inceleme 2026-10-18): canlı bölge her işaretçi hareketinde
  // değişiyordu — sürükleme boyunca onlarca duyuru. Klavye, "Tümünü seç" ve yeni kare hemen söylenir.
  const [announced, setAnnounced] = useState(sizeText)
  const sizeRef = useRef(sizeText)
  sizeRef.current = sizeText
  useEffect(() => {
    if (!drag.current) setAnnounced(sizeText)
  }, [sizeText])

  const srcPoint = useCallback((e) => {
    const el = stageRef.current
    const b = el?.getBoundingClientRect?.() || { left: 0, top: 0, width: 0 }
    const s = b.width > 0 && W > 0 ? b.width / W : 1
    return toSourcePoint({ x: e.clientX - b.left, y: e.clientY - b.top }, s)
  }, [W])

  /**
   * Klavye odağını sahneye verir: "Kaydırmayı etkinleştir", "Dondur" ve "Canlıya dön" basılınca kalkar — odak gövdeye
   * düşmesin, oklar / Enter hemen çalışsın.
   */
  function focusStage() {
    stageRef.current?.focus?.({ preventScroll: true })
  }

  /** Canlıyken seçim başlamadan görüntü dondurulur: çizim eşzamanlı durur, seçilen pikseller görülen karedir. */
  function freezeIfLive() {
    if (!liveRef.current) return
    liveRef.current = false
    onFreeze?.()
  }

  // Yeni kare yükleniyor: eski karede seçim / onay anlamsız (yeni kare gelince değişir)
  const frameBusy = switching || retaking

  function onPointerDown(e) {
    if (busy || frameBusy || !W || !H) return
    if (e.pointerType === 'mouse' && e.button !== 0) return
    onActivity?.()
    freezeIfLive()
    const pt = srcPoint(e)
    const handle = e.target?.closest?.('[data-handle]')?.getAttribute('data-handle') || null
    const r = rectRef.current
    const mode = handle ? 'resize' : pointInRect(pt, r) && !isFullRect(r, W, H) ? 'move' : 'draw'
    drag.current = { mode, handle, start: pt, startRect: r, cx: e.clientX, cy: e.clientY, moved: false, id: e.pointerId }
    try { e.currentTarget.setPointerCapture?.(e.pointerId) } catch { /* jsdom */ }
    e.preventDefault()
    stageRef.current?.focus?.({ preventScroll: true })
  }

  function onPointerMove(e) {
    const d = drag.current
    if (!d) return
    if (!d.moved && Math.hypot(e.clientX - d.cx, e.clientY - d.cy) < DRAG_THRESHOLD) return
    d.moved = true
    const pt = srcPoint(e)
    const dx = pt.x - d.start.x
    const dy = pt.y - d.start.y
    if (d.mode === 'draw') setRect(drawRect(d.start, pt, W, H))
    else if (d.mode === 'move') setRect(moveRect(d.startRect, dx, dy, W, H))
    else setRect(resizeRect(d.startRect, d.handle, dx, dy, W, H))
  }

  function endDrag(e) {
    const d = drag.current
    if (!d) return
    drag.current = null
    try { e.currentTarget.releasePointerCapture?.(d.id) } catch { /* jsdom */ }
    setAnnounced(sizeRef.current)
  }

  // Kaynak seçici: birden çok canlı paylaşım, ya da karenin paylaşımı kapanmış ve başka biri açık
  const sourceList = Array.isArray(shares) ? shares : []
  const showSource = !!onSwitchShare
    && (sourceList.length > 1 || (sourceList.length === 1 && sourceList[0].id !== shareId))
  const sourceHintId = useId()

  function pickSource(id) {
    if (busy || frameBusy || id === shareId) return
    onActivity?.()
    onSwitchShare?.(id)
  }

  function onKeyDown(e) {
    // Düz 1–9: kaynak seçicideki sıradaki paylaşım. Sahne metin alanı değildir; değiştirici tuşla basılırsa (Alt + rakam
    // Linux Chrome'da tarayıcı sekmesi değiştirir, Shift + rakam simge yazar) dokunulmaz. Klavye düzeni rakamı başka
    // karakterle verirse (AZERTY) fiziksel tuş okunur
    if (showSource && !e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey) {
      const digit = /^[1-9]$/.test(e.key) ? e.key : /^(?:Digit|Numpad)([1-9])$/.exec(e.code || '')?.[1] || null
      if (digit) {
        const target = sourceList[Number(digit) - 1]
        if (target) {
          e.preventDefault()
          pickSource(target.id)
        }
        return
      }
    }
    if (e.key === 'Enter') {
      // Yeni kare yüklenirken Enter yüklemez (eski karenin pikselleri gitmesin)
      e.preventDefault()
      if (busy || frameBusy) return
      onConfirm?.(sourceRect(rectRef.current, W, H))
      return
    }
    if (liveRef.current) {
      // CANLIYKEN ok / sayfa tuşları (2026-11-20, kullanıcı isteği: "fare olmayan biri de aşağı yukarı gidebilmeli"):
      // kullanıcı büyük olasılıkla KAYDIRMAK istiyor. Tarayıcı paylaşılan sekmeyi buradan yalnız GERÇEK tekerlek /
      // dokunmatik yüzey hareketiyle kaydırır (gerçek Chromium 159'da ölçüldü: betikle üretilen wheel olayı iletilmez,
      // CaptureController'da kaydırma yöntemi yok) — tuşla kaydırılamaz. Görüntüyü sessizce dondurmak yerine klavyeyle
      // ne yapılacağı görünür ve sesli söylenir. Klavyeyle seçim: önce "Dondur", sonra oklar.
      if (!LIVE_SCROLL_KEYS.has(e.key)) return
      e.preventDefault()
      onActivity?.()
      setKeyNote((n) => n + 1)
      return
    }
    const next = keyRect(rectRef.current, e.key, { shift: e.shiftKey, alt: e.altKey }, W, H)
    if (!next) return
    e.preventDefault()
    onActivity?.()
    setRect(next)
  }

  // Canlı katman (pad): KARARLI ref — çağıranın `onPad`'i güncel okunur. Katmana pasif OLMAYAN tekerlek dinleyicisi
  // eklenir ve varsayılan engellenir (inceleme 2026-12-24): pencere gövdesi kayar (overflow-y-auto) — engellenmezse aynı
  // tekerlek hem paylaşılan sekmeyi hem pencereyi kaydırırdı. İletim kesilmez: tarayıcı engellenmiş tekerleği de
  // paylaşılan sekmeye iletir (gerçek Chromium 159'da ölçüldü)
  const onPadRef = useRef(onPad)
  onPadRef.current = onPad
  const padOff = useRef(null)
  const padRef = useCallback((node) => {
    padOff.current?.()
    padOff.current = null
    if (node) {
      const keepBodyStill = (ev) => { if (ev.cancelable) ev.preventDefault() }
      node.addEventListener('wheel', keepBodyStill, { passive: false })
      padOff.current = () => node.removeEventListener('wheel', keepBodyStill)
    }
    onPadRef.current?.(node)
  }, [])

  // Canlı kip çubuğu: yalnız canlı özellik kullanılıyorsa (eski çağrıda pencere bugünkü gibi)
  const showBar = live || canLive || scrollHint || liveEnded
  const canEnable = live && (scroll === 'ask' || scroll === 'failed')
  const statusText = live
    ? t(SCROLL_TEXT[scroll] || 'te.cap.liveNeutral')
    : liveEnded ? t('te.cap.liveEnded')
      : canLive ? t('te.cap.frozenHint')
        : scrollHint ? t('te.cap.scrollOther') : ''

  // Pencere gövdesi kayar (overflow-y-auto): dar / kısa ekranda kaynak seçicinin uzun adları satırlara sarılınca alt
  // düğmeler ekranın dışına itilmesin — sahne en az 160 px kalır, "Bu alanı yükle" kaydırılarak her zaman erişilir
  // (e2e 390 px panelde ölçüldü: önce düğme görünüm alanının dışında kalıyordu).
  return (
    <Dialog open={open} onOpenChange={(o) => { if (!o && !busy) onCancel?.() }}>
      <DialogContent showCloseButton={false} data-slot="te-cap-dialog"
        onCloseAutoFocus={(e) => { if (returnFocusRef?.current) { e.preventDefault(); returnFocusRef.current.focus() } }}
        onOpenAutoFocus={(e) => { e.preventDefault(); stageRef.current?.focus?.({ preventScroll: true }) }}
        className={cn('flex h-[92dvh] w-[96vw] max-w-[96vw] flex-col gap-3 overflow-y-auto overscroll-contain p-4 sm:max-w-[min(96vw,1400px)] max-sm:w-full', PHONE_FULLSCREEN)}>
        <div className="flex flex-wrap items-start justify-between gap-2">
          <DialogTitle className="min-w-0 flex-1 text-base leading-snug [overflow-wrap:anywhere] max-sm:basis-full">
            {t('te.cap.cropTitle', label)}
          </DialogTitle>
          <Button type="button" variant="outline" size="icon" aria-label={t('te.cap.cropClose')} disabled={busy}
            className="size-9 shrink-0 pointer-coarse:size-10" data-slot="te-cap-close" onClick={() => onCancel?.()}>
            <X aria-hidden="true" />
          </Button>
        </div>
        <DialogDescription className="text-sm text-muted-foreground [overflow-wrap:anywhere]">
          {/* Tekerlekle kaydırma yalnız GERÇEKTEN açıkken vaat edilir (izin yok / tarayıcı desteklemiyor iken durum satırı
              tersini söylerdi) */}
          {live ? t(scroll === 'on' ? 'te.cap.liveHelp' : 'te.cap.liveHelpPlain') : t('te.cap.cropHelp')}
        </DialogDescription>
        {showSource && (
          <div className="flex flex-col gap-1.5" data-slot="te-cap-source" data-busy={frameBusy ? 'true' : undefined}>
            <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
              <span className="text-sm font-medium" aria-hidden="true">{t('te.cap.sourceLabel')}</span>
              {frameBusy && (
                <span className="flex items-center gap-1 text-xs text-muted-foreground" role="status" data-slot="te-cap-source-busy">
                  <RefreshCw aria-hidden="true" className="size-3.5 animate-spin motion-reduce:animate-none" /> {t('te.cap.retaking')}
                </span>
              )}
            </div>
            <SegmentedControl value={shareId} onChange={pickSource} ariaLabel={t('te.cap.sourceSwitch')}
              className="flex w-full flex-wrap"
              itemClassName="h-auto min-h-8 max-w-full justify-start whitespace-normal py-1.5 text-left pointer-coarse:h-auto pointer-coarse:min-h-10"
              options={sourceList.map((s) => ({
                value: s.id,
                disabled: busy || frameBusy,
                label: (
                  <span className="flex min-w-0 items-start gap-1.5" data-slot="te-cap-source-option" data-share={s.id}>
                    <span className="tabular-nums" aria-hidden="true">{`${s.index}.`}</span>
                    <SharePreview shareId={s.id} className="h-8 w-14" />
                    <SurfaceIcon surface={s.surface} className="mt-0.5 size-3.5 shrink-0" />
                    <span className="min-w-0 [overflow-wrap:anywhere]">{sourceName(s, t)}</span>
                    {' '}<span className="sr-only">{`(${surfaceKind(s.surface, t)})`}</span>
                  </span>
                ),
              }))} />
            <p id={sourceHintId} className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-cap-source-hint">
              {t('te.cap.sourceHint')}
              {/* Tek seçenek kalınca klavye ipucu yok ("1–1" okunmasın) */}
              {sourceList.length > 1 && <>{' '}<span data-slot="te-cap-source-keys">{t('te.cap.sourceKeys', Math.min(sourceList.length, 9))}</span></>}
            </p>
          </div>
        )}
        {showBar && (
          <div className="flex flex-wrap items-center gap-x-3 gap-y-2" data-slot="te-cap-live-bar"
            data-live={live ? 'true' : 'false'} data-scroll={live ? scroll : 'off'}>
            {(live || canLive) && (
              <Badge variant={live ? 'default' : 'secondary'} data-slot="te-cap-live-badge"
                className="shrink-0 gap-1 overflow-visible rounded-md whitespace-normal">
                {live ? <Radio aria-hidden="true" /> : <Pause aria-hidden="true" />}
                {live ? t('te.cap.liveBadge') : t('te.cap.frozenBadge')}
              </Badge>
            )}
            <p className="min-w-0 flex-1 basis-64 text-sm text-muted-foreground [overflow-wrap:anywhere]" aria-live="polite"
              data-slot="te-cap-live-status">
              {statusText}
            </p>
            <div className="flex flex-wrap gap-2">
              {canEnable && (
                <Button type="button" className="pointer-coarse:min-h-10" disabled={busy} data-slot="te-cap-scroll-enable"
                  onClick={() => { onEnableScroll?.(); focusStage() }}>
                  <MousePointerClick aria-hidden="true" /> {t('te.cap.scrollEnable')}
                </Button>
              )}
              {live && (
                <Button type="button" variant="outline" className="pointer-coarse:min-h-10" disabled={busy || frameBusy}
                  onClick={() => { freezeIfLive(); focusStage() }} data-slot="te-cap-freeze">
                  <Pause aria-hidden="true" /> {t('te.cap.freeze')}
                </Button>
              )}
              {!live && canLive && (
                <Button type="button" variant="outline" className="pointer-coarse:min-h-10" disabled={busy || frameBusy}
                  onClick={() => { onResume?.(); focusStage() }} data-slot="te-cap-resume">
                  <Play aria-hidden="true" /> {t('te.cap.resume')}
                </Button>
              )}
            </div>
            {/* Fare olmadan kaydırma (2026-11-20): dokunmatik yüzey gerçek tekerlek olayı üretir (iletilir); klavyeyle
                paylaşılan sekmede kaydırılır. Canlıyken hep görünür; bir ok / sayfa tuşuna basılınca vurgulanır. */}
            {live && (
              <p className={cn('m-0 flex basis-full items-start gap-2 text-xs [overflow-wrap:anywhere]',
                keyNote > 0 ? 'rounded-md border border-ring bg-accent px-2 py-1.5 text-accent-foreground' : 'text-muted-foreground')}
                data-slot="te-cap-keys-hint" data-flash={keyNote > 0 ? 'true' : undefined}>
                <Keyboard aria-hidden="true" className="mt-0.5 size-4 shrink-0" />
                <span className="min-w-0">{t(scroll === 'on' ? 'te.cap.keysHint' : 'te.cap.keysHintPlain')}</span>
              </p>
            )}
            {/* Aynı tuşa yeniden basılınca da okunur (metin her basışta değişir) */}
            <span className="sr-only" aria-live="assertive" data-slot="te-cap-keys-live">
              {live && keyNote > 0 ? `${t('te.cap.keysBlocked')}${keyNote % 2 ? '' : '\u00a0'}` : ''}
            </span>
          </div>
        )}
        {frame?.uniform && !live && (
          <AlertBanner tone="warning" title={t('te.cap.uniformTitle')}>
            {canLive ? t('te.cap.uniformBodyLive') : t('te.cap.uniformBody')}
          </AlertBanner>
        )}
        <div ref={setBoxEl} className="relative flex min-h-40 min-w-0 flex-1 items-center justify-center overflow-hidden rounded-md border bg-muted/40"
          data-slot="te-cap-box">
          {/* Sahne: karenin ekrandaki kopyası değil kendisi (tuval); seçim kutusu karartmanın içinde boşluk bırakır */}
          <div ref={stageRef} tabIndex={0} role="group" aria-label={t('te.cap.stageLabel', out.w, out.h)} aria-describedby={showSource ? `${keysId} ${sourceHintId}` : keysId}
            data-slot="te-cap-stage" data-rect={`${out.x},${out.y},${out.w},${out.h}`} data-source={`${W}x${H}`}
            data-scale={(dw / (W || 1)).toFixed(4)} data-live={live ? 'true' : undefined}
            className="relative shrink-0 touch-none select-none overflow-hidden outline-none focus-visible:ring-2 focus-visible:ring-ring"
            style={{ width: dw, height: dh }}
            onPointerDown={onPointerDown} onPointerMove={onPointerMove} onPointerUp={endDrag} onPointerCancel={endDrag}
            onKeyDown={onKeyDown} onWheel={live ? () => onActivity?.() : undefined}>
            <span id={keysId} className="sr-only">
              {t('te.cap.stageKeys')}{live ? ` ${t('te.cap.stageKeysLive')}` : ''}
            </span>
            <div ref={setHostEl} className="absolute inset-0" data-slot="te-cap-frame-host" />
            <div data-slot="te-cap-selection"
              className={cn('absolute border-2 border-white shadow-[0_0_0_9999px_rgb(0_0_0/0.5)] outline outline-1 outline-black/70',
                full ? 'cursor-crosshair' : 'cursor-move')}
              style={{ left: shown.x, top: shown.y, width: shown.w, height: shown.h }}>
              {HANDLES.map((h) => {
                const [left, top, cursor] = HANDLE_POS[h]
                return (
                  <span key={h} data-handle={h} aria-hidden="true"
                    className={cn('absolute flex size-6 -translate-x-1/2 -translate-y-1/2 items-center justify-center pointer-coarse:size-10', cursor)}
                    style={{ left, top }}>
                    <span className="size-3 rounded-sm border-2 border-white bg-primary shadow-sm" />
                  </span>
                )
              })}
            </div>
            {/* Canlı kip katmanı: fare tekerleği buradan paylaşılan sekmeye iletilir (koordinatlar sahneyle aynı);
                basılınca olay sahneye çıkar — görüntü donar ve seçim başlar */}
            {live && <div ref={padRef} aria-hidden="true" data-slot="te-cap-pad" className="absolute inset-0 z-10 cursor-crosshair" />}
          </div>
        </div>
        <p className="text-sm tabular-nums text-muted-foreground [overflow-wrap:anywhere]" aria-hidden="true" data-slot="te-cap-size">
          {sizeText}
        </p>
        <span className="sr-only" aria-live="polite" data-slot="te-cap-size-live">{announced}</span>
        {error && <p className="text-sm text-destructive [overflow-wrap:anywhere]" role="alert" data-slot="te-cap-error">{error}</p>}
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex flex-wrap gap-2">
            <Button type="button" variant="outline" className="pointer-coarse:min-h-10" disabled={busy || full}
              onClick={() => setRect(fullRect(W, H))} data-slot="te-cap-select-all">
              <Maximize2 aria-hidden="true" /> {t('te.cap.selectAll')}
            </Button>
            {/* Sekme paylaşımında "Canlıya dön" aynı işi görür (yeni kare + kaydırma): iki düğme karışıklık olurdu */}
            {onRetake && !canLive && !live && (
              <Button type="button" variant="outline" className="pointer-coarse:min-h-10" disabled={busy || frameBusy}
                onClick={() => onRetake()} data-slot="te-cap-retake">
                <RefreshCw aria-hidden="true" className={retaking ? 'animate-spin motion-reduce:animate-none' : undefined} />
                {retaking ? t('te.cap.retaking') : t('te.cap.retake')}
              </Button>
            )}
          </div>
          <div className="flex flex-wrap gap-2">
            <Button type="button" variant="ghost" className="pointer-coarse:min-h-10" disabled={busy} onClick={() => onCancel?.()}
              data-slot="te-cap-cancel">
              {t('te.cancel')}
            </Button>
            <Button type="button" className="pointer-coarse:min-h-10" disabled={busy || frameBusy || !W || !H}
              onClick={() => onConfirm?.(sourceRect(rectRef.current, W, H))} data-slot="te-cap-confirm">
              {busy ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : <Upload aria-hidden="true" />}
              {busy ? t('te.img.preparing') : t('te.cap.confirm')}
            </Button>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  )
}
