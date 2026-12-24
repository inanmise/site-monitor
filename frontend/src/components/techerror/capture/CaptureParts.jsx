import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react'
import { ArrowLeftRight, Check, CircleStop, PanelRightOpen, Plus, RefreshCw } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import { useT } from '../../../i18n/index.jsx'
import { useToast } from '../../ui/Toast.jsx'
import { useIsMobile } from '../../../hooks/use-mobile.js'
import { CaptureError, canCaptureScreen, captureSession, useCaptureState } from './captureSession.js'
import { markActivity } from '../../../utils/crossTabActivity.js'
import { openImagesPanel } from './panelWindow.js'
import { shortcutKeys } from './SlotCapture.jsx'
import { shortcutFamily } from './captureModel.js'
import { SharePreview, SurfaceIcon, sourceName, surfaceKind } from './shareSource.jsx'

/** Görünüm bağlıyken paylaşım oturumunu tutar; son görünüm ayrılınca paylaşım durur (rapordan / panelden çıkış). */
export function useCaptureScope() {
  useEffect(() => captureSession.retain(), [])
}

export { sourceName, surfaceKind, SurfaceIcon }

/**
 * Çubuğun zemini: temanın birincil renginden %10 ton + birincil kenarlık (durum rengi değil — "dikkat / hata" demez).
 * Yapışkanken altındaki içerik görünmesin diye ton OPAK karıştırılır. Sol renk şeridi YOK (proje kuralı).
 */
const BAR = 'flex min-w-0 flex-col gap-2 rounded-lg border border-primary/50 p-3 text-sm text-foreground shadow-sm'
  + ' bg-[color-mix(in_oklab,var(--primary)_10%,var(--background))]'
/**
 * Yapışkanlık (inceleme 2026-12-24, e2e ölçümü): çubuk tek paylaşımda bile ~140–250 px; dar ya da kısa ekranda yapışkan
 * kalırsa altındaki yuvaların düğmelerini örter (768 × 1024 ve 1280 × 800'de odaklanan "Ekrandan al" / "Panodan
 * yapıştır" çubuğun altında kalıyordu). Kural: rapor bölümlerinde (ve sorun paneli / not düzenleyicide) YALNIZ geniş ve
 * yüksek ekranda (≥ 1024 × 700) yapışkan; Görsel panelinde (≈ 520 px pencere) yalnız tek paylaşımda ve en az 480 × 700
 * pencerede (telefonda çubuk ekranın üçte birini kaplıyordu). Yapışkanken odak çubuğun altına düşerse içerik
 * kaydırılır (aşağıdaki `focusin` koruması).
 */
// Sınıflar düz metin yazılır (Tailwind kaynağı tarar; şablon dizesiyle birleştirilen sınıf üretilmez)
const STICKY_WIDE = '[@media(min-width:1024px)_and_(min-height:700px)]:sticky [@media(min-width:1024px)_and_(min-height:700px)]:top-2'
  + ' [@media(min-width:1024px)_and_(min-height:700px)]:z-20'
const STICKY_PANEL = '[@media(min-width:480px)_and_(min-height:700px)]:sticky [@media(min-width:480px)_and_(min-height:700px)]:top-2'
  + ' [@media(min-width:480px)_and_(min-height:700px)]:z-20'
/** Odaklanan öğenin çubuğun altından çıkarılırken bırakılan boşluk (px) */
const FOCUS_GAP_PX = 8

/** Çubuğun içinde durduğu kaydırma kabı (yoksa belge) */
function scrollerOf(el) {
  for (let n = el?.parentElement, i = 0; n && i < 64; n = n.parentElement, i++) {
    const oy = globalThis.getComputedStyle?.(n)?.overflowY || ''
    if (/(auto|scroll|overlay)/.test(oy) && n.scrollHeight > n.clientHeight) return n
  }
  return globalThis.document?.scrollingElement || null
}

/**
 * EKRAN PAYLAŞIMI ÇUBUĞU (2026-12-24, kullanıcı isteği: "paylaşılan sekme kısmını daha belirgin ve görünür yapalım. aynı
 * anda 2-3 ekrandan görüntü paylaşımı yapılabilir olsun. sekmeler arasında gezebileyim"). Paylaşım açıkken her görsel
 * bölümünün başında (yapışkan), panelde başlıkta: canlı göstergesi (yanıp sönen nokta; hareket azaltma tercihinde
 * durağan), "Ekran paylaşımı açık" + "n / 3 paylaşım", her canlı paylaşım için bir SATIR (sıra numarası, yüzey simgesi,
 * kaynak adı — sarar, kesilmez —, yüzey türü, "Etkin" işareti ya da "Kullan", "Durdur"), "Ekran ekle" (3'te kapalı ve
 * nedeni yazar) ve birden çok paylaşımda "Tümünü durdur". Seçici açıkken "seçiliyor". Kapalıyken hiçbir şey çizmez.
 *
 * <p>Paylaşılan sekmeye SiteMonitor'den geçilemez (tarayıcılarda paylaşım başladıktan sonra yakalanan sekmeye odak veren
 * güvenilir bir çağrı yok); "Kullan" yalnız "Ekrandan al"ın hangi paylaşımdan kare alacağını değiştirir — ipucu da yalnız
 * bunu söyler. Kök `data-slot="te-cap-chip"` (eski kancalar), satır `te-cap-share`.
 *
 * <p>`inPanel`: Görsel paneli penceresi (dar olsa da "Ekran ekle" görünür); `sticky={false}`: satır içi kullanım (görev
 * satırındaki küçük sorun formu).
 *
 * <p>Yapışkanlık: yukarıdaki `STICKY_WIDE` / `STICKY_PANEL`; yapışkan çubuğun altına düşen odak (Sekme / geri sekme,
 * programatik `focus()`) içerik kaydırılarak çubuğun altından çıkarılır — klavye kullanıcısı odaklanan düğmeyi görür.
 *
 * <p>Inceleme 2026-12-24: kök `role="group"` (çubuk birden çok bölümde çizilir — aynı adlı birden çok `region` yer imi
 * olmasın); her satırda paylaşımın kendi akışından küçük canlı önizleme; "Durdur" / "Tümünü durdur" sonrası odak gövdeye
 * düşmez — sonraki satırın "Durdur"una, satır kalmadıysa çubuk başlığına, çubuk kalktıysa en yakın "Ekrandan al"
 * düğmesine taşınır.
 */
export function CaptureSessionChip({ className = '', inPanel = false, sticky = true }) {
  const t = useT()
  const isMobile = useIsMobile()
  const st = useCaptureState()
  const titleId = useId()
  const limitId = useId()
  const [note, setNote] = useState(null)   // { tone: 'muted' | 'error', text }
  const [adding, setAdding] = useState(false)
  const alive = useRef(true)
  const rootRef = useRef(null)
  // "Durdur" basılınca: odağın taşınacağı yer bir sonraki çizimde bulunur ({ index, anchor })
  const focusAfter = useRef(null)
  useEffect(() => {
    alive.current = true
    return () => { alive.current = false }
  }, [])
  // Çubuk kapanınca eski not bir sonraki paylaşımda görünmesin
  useEffect(() => { if (st.status === 'off') setNote(null) }, [st.status])
  // Durdurulan satır kalkınca odak gövdeye düşmesin (yalnız odak gerçekten kaybolduysa taşınır)
  useLayoutEffect(() => {
    const want = focusAfter.current
    if (!want) return
    focusAfter.current = null
    const doc = globalThis.document
    const ae = doc?.activeElement
    if (ae && ae !== doc.body && ae.isConnected) return
    const root = rootRef.current
    if (root) {
      const stops = root.querySelectorAll('[data-slot="te-cap-stop"]')
      if (stops.length && want.index >= 0) { stops[Math.min(want.index, stops.length - 1)].focus(); return }
      const title = root.querySelector('[data-slot="te-cap-bar-title"]')
      if (title) { title.focus(); return }
    }
    // Çubuk tümüyle kalktı: en yakın kapsayıcıdaki "Ekrandan al" (sınırlı yukarı yürüyüş)
    let el = want.anchor
    for (let i = 0; el && i < 16; i++, el = el.parentElement) {
      const snip = el.querySelector?.('[data-capture-snip]:not([disabled])')
      if (snip) { snip.focus(); return }
    }
  }, [st.shares, st.status])
  // Yapışkan çubuğun altına düşen odak: çubuktan SONRA gelen (akışta altında duran) bir öğe çubuğun alt kenarının üstüne
  // çıktıysa çubuk yapışmış ve onu örtüyordur → kap, öğe çubuğun altında görünecek kadar yukarı kaydırılır. Tarayıcının
  // kendi "görünür yap" kaydırması bundan önce de sonra da gelse sonuç aynı (öğe artık görünürdür).
  const on = st.status !== 'off'
  useEffect(() => {
    if (!sticky || !on) return undefined
    const bar = rootRef.current
    const host = bar?.parentElement
    if (!bar || !host) return undefined
    const onFocusIn = (e) => {
      const target = e.target
      if (!target || typeof target.getBoundingClientRect !== 'function' || bar.contains(target)) return
      if (!(bar.compareDocumentPosition(target) & 4)) return   // Node.DOCUMENT_POSITION_FOLLOWING
      if (globalThis.getComputedStyle?.(bar)?.position !== 'sticky') return
      const b = bar.getBoundingClientRect()
      const r = target.getBoundingClientRect()
      if (r.top >= b.bottom || b.height <= 0) return
      const sc = scrollerOf(bar)
      if (sc) sc.scrollTop = Math.max(0, sc.scrollTop - (b.bottom + FOCUS_GAP_PX - r.top))
    }
    host.addEventListener('focusin', onFocusIn)
    return () => host.removeEventListener('focusin', onFocusIn)
  }, [sticky, on])
  if (st.status === 'off') return null
  const live = st.status === 'live'
  const multi = st.count > 1
  const full = st.count + (st.starting ? 1 : 0) >= st.max
  const canAdd = (inPanel || !isMobile) && canCaptureScreen()

  async function add() {
    if (adding) return
    setNote(null)
    markActivity()
    setAdding(true)
    try {
      // Tıklama olayının içinde: seçici açılır (getDisplayMedia ilk beklenen çağrı)
      await captureSession.addShare()
      markActivity()
    } catch (e) {
      if (!alive.current) return
      const kind = e instanceof CaptureError ? e.kind : 'failed'
      setNote(kind === 'denied' ? { tone: 'muted', text: t('te.cap.addDenied') }
        : kind === 'busy' ? { tone: 'muted', text: t('te.cap.snipBusy') }
          : kind === 'limit' ? { tone: 'muted', text: t('te.cap.addLimit', st.max) }
            : kind === 'ended' ? { tone: 'muted', text: t('te.cap.addEnded') }
              : { tone: 'error', text: t('te.cap.addFailed') })
    } finally {
      if (alive.current) setAdding(false)
    }
  }

  function stopRow(share, index) {
    focusAfter.current = { index, anchor: rootRef.current?.parentElement || null }
    captureSession.stopShare(share.id, 'user')
  }

  function stopAll() {
    focusAfter.current = { index: -1, anchor: rootRef.current?.parentElement || null }
    captureSession.stop('user')
  }

  return (
    <div ref={rootRef} role="group" aria-labelledby={titleId} data-slot="te-cap-chip" data-state={st.status} data-count={st.count}
      className={cn(BAR, sticky && (inPanel ? !multi && STICKY_PANEL : STICKY_WIDE), className)}>
      <div className="flex flex-wrap items-center gap-x-3 gap-y-2">
        <span aria-hidden="true" className="relative flex size-3 shrink-0" data-slot="te-cap-live-dot">
          {live && <span className="absolute inline-flex size-full animate-ping rounded-full bg-primary opacity-60 motion-reduce:hidden" />}
          <span className={cn('relative inline-flex size-3 rounded-full', live ? 'bg-primary' : 'bg-muted-foreground')} />
        </span>
        <p id={titleId} tabIndex={-1} className="m-0 min-w-0 flex-1 basis-40 font-semibold leading-snug outline-none [overflow-wrap:anywhere]"
          data-slot="te-cap-bar-title">
          {live ? t('te.cap.barTitle') : t('te.cap.chipStarting')}
        </p>
        {live && (
          <Badge variant="outline" className="shrink-0 overflow-visible rounded-md bg-background tabular-nums whitespace-normal"
            data-slot="te-cap-count">
            {t('te.cap.barCount', st.count, st.max)}
          </Badge>
        )}
        {live && (canAdd || multi) && (
          <div className="flex flex-wrap gap-2">
            {canAdd && (
              <Button type="button" size="sm" variant="outline" className="bg-background pointer-coarse:min-h-10"
                disabled={full || adding || st.starting} aria-describedby={full ? limitId : undefined} data-slot="te-cap-add"
                onClick={add}>
                {adding ? <RefreshCw aria-hidden="true" className="animate-spin motion-reduce:animate-none" /> : <Plus aria-hidden="true" />}
                {t('te.cap.add')}
              </Button>
            )}
            {multi && (
              <Button type="button" size="sm" variant="outline" className="bg-background pointer-coarse:min-h-10"
                data-slot="te-cap-stop-all" onClick={stopAll}>
                <CircleStop aria-hidden="true" /> {t('te.cap.stopAll')}
              </Button>
            )}
          </div>
        )}
      </div>
      {live && (
        <ul className="m-0 flex list-none flex-col gap-2 p-0" data-slot="te-cap-shares">
          {st.shares.map((s, i) => <ShareRow key={s.id} share={s} multi={multi} onStop={() => stopRow(s, i)} />)}
        </ul>
      )}
      {live && st.starting && (
        <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-cap-starting">{t('te.cap.chipStarting')}</p>
      )}
      {live && canAdd && full && !st.starting && (
        <p id={limitId} className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-cap-limit">
          {t('te.cap.addLimit', st.max)}
        </p>
      )}
      {live && multi && (
        <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-cap-bar-help">{t('te.cap.barHelp')}</p>
      )}
      {note && (
        <p className={cn('m-0 text-sm [overflow-wrap:anywhere]', note.tone === 'error' ? 'text-destructive' : 'text-muted-foreground')}
          role={note.tone === 'error' ? 'alert' : 'status'} data-slot="te-cap-add-note" data-tone={note.tone}>
          {note.text}
        </p>
      )}
    </div>
  )
}

/** Çubuktaki bir paylaşım satırı. Tek paylaşımda "Etkin" / "Kullan" gösterilmez (tek paylaşım zaten etkindir). */
function ShareRow({ share, multi, onStop }) {
  const t = useT()
  const name = sourceName(share, t)
  return (
    <li data-slot="te-cap-share" data-share={share.id} data-active={share.active ? 'true' : 'false'} data-surface={share.surface || 'unknown'}
      className={cn('flex min-w-0 flex-wrap items-center gap-x-3 gap-y-2 rounded-md border bg-background px-2.5 py-2',
        multi && share.active && 'border-primary ring-1 ring-primary/40')}>
      <span className="flex min-w-0 flex-1 basis-48 items-start gap-2">
        {multi && (
          <span aria-hidden="true" className="flex size-6 shrink-0 items-center justify-center rounded-md bg-muted text-xs font-semibold tabular-nums"
            data-slot="te-cap-share-index">
            {share.index}
          </span>
        )}
        <SharePreview shareId={share.id} className="h-10 w-16" />
        <SurfaceIcon surface={share.surface} className="mt-1 size-4 shrink-0 text-primary" />
        <span className="flex min-w-0 flex-col">
          <span className="font-medium leading-snug [overflow-wrap:anywhere]" data-slot="te-cap-share-label">{name}</span>
          <span className="text-xs text-muted-foreground">{surfaceKind(share.surface, t)}</span>
        </span>
      </span>
      <span className="flex flex-wrap items-center gap-2">
        {multi && (share.active ? (
          <Badge className="shrink-0 gap-1 overflow-visible rounded-md whitespace-normal" data-slot="te-cap-active">
            <Check aria-hidden="true" /> {t('te.cap.active')}
          </Badge>
        ) : (
          <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-cap-use"
            onClick={() => { markActivity(); captureSession.setActive(share.id) }}>
            <ArrowLeftRight aria-hidden="true" /> {t('te.cap.use')}
            <span className="sr-only">{`: ${name}`}</span>
          </Button>
        ))}
        <Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" data-slot="te-cap-stop"
          onClick={onStop}>
          <CircleStop aria-hidden="true" /> {t('te.cap.stop')}
          <span className="sr-only">{`: ${name}`}</span>
        </Button>
      </span>
    </li>
  )
}

/**
 * Paylaşım kendiliğinden kapanınca (tarayıcıdan "Paylaşımı durdur", 10 dk kullanılmama) TEK bildirim — görünümde bir
 * kez bağlanır (rapordaki ilk görsel bölümü, panel). Kullanıcının kendi "Durdur"u, ayrılma ve çıkış söylenmez. Başka
 * paylaşım açık kaldıysa bildirim kapanan paylaşımın ADINI söyler.
 *
 * <p>Ekran okuyucu (2026-12-24): aynı yerde TEK bir `aria-live` bölgesi paylaşımın başladığını, kullanıcının
 * durdurduğunu ve etkin paylaşımın değiştiğini söyler (çubuk birden çok bölümde çizildiği için bölge çubukta değil
 * burada — aynı duyuru iki kez okunmaz). Kendiliğinden kapanmayı bildirim söyler; bölge tekrarlamaz.
 */
export function CaptureStopNotice() {
  const t = useT()
  const toast = useToast()
  const st = useCaptureState()
  const [announce, setAnnounce] = useState('')
  useEffect(() => {
    const remaining = st.stoppedRemaining > 0
    const name = remaining ? sourceName({ label: st.stoppedLabel, surface: st.stoppedSurface, ordinal: st.stoppedOrdinal }, t) : ''
    if (st.stopReason === 'idle') toast.info(remaining ? t('te.cap.stoppedIdleOne', name) : t('te.cap.stoppedIdle'), 8000)
    else if (st.stopReason === 'ended') toast.info(remaining ? t('te.cap.stoppedEndedOne', name) : t('te.cap.stoppedEnded'), 6000)
    if (st.stopReason) captureSession.clearStopReason()
  }, [st.stopReason, st.stoppedAt, st.stoppedRemaining, st.stoppedLabel, st.stoppedSurface, st.stoppedOrdinal, t, toast])

  // Önceki çizimdeki paylaşımlar: yeni gelen = başladı; kullanıcının durdurduğu = durduruldu; etkin değişti
  // İlk çizimde duyuru yok: görünüm açıkken zaten açık olan paylaşım "başladı" diye okunmaz
  const prev = useRef(null)
  useEffect(() => {
    const before = prev.current
    const ids = new Map(st.shares.map((s) => [s.id, s]))
    if (!before) { prev.current = { ids, activeId: st.activeId }; return }
    let text = ''
    const added = st.shares.find((s) => !before.ids.has(s.id))
    if (added) {
      text = t('te.cap.announceStart', sourceName(added, t), st.count, st.max)
    } else if (st.shares.length < before.ids.size && st.stopReason === 'user' && st.stoppedId != null) {
      const gone = before.ids.get(st.stoppedId)
      if (gone) text = t('te.cap.announceStop', sourceName(gone, t))
    } else if (st.activeId != null && before.activeId != null && st.activeId !== before.activeId && st.shares.length === before.ids.size) {
      const act = ids.get(st.activeId)
      if (act) text = t('te.cap.announceActive', sourceName(act, t))
    }
    prev.current = { ids, activeId: st.activeId }
    if (text) setAnnounce(text)
  }, [st.shares, st.activeId, st.count, st.max, st.stopReason, st.stoppedId, t])

  return <span className="sr-only" aria-live="polite" data-slot="te-cap-announce">{announce}</span>
}

/** Açılır pencere engellenince bildirimdeki "yeni sekmede aç" bağlantısı (Nöbet rutini Görsel paneli de kullanır). */
export function PanelBlocked({ url }) {
  const t = useT()
  return (
    <span className="flex flex-col gap-1" data-slot="te-panel-blocked">
      <span>{t('te.cap.panelBlocked')}</span>
      <Button asChild variant="link" size="sm" className="h-auto w-fit p-0 pointer-coarse:min-h-10 pointer-coarse:px-2">
        <a href={url} target="_blank" rel="noopener noreferrer" data-slot="te-panel-blocked-link">{t('te.cap.panelOpenTab')}</a>
      </Button>
    </span>
  )
}

/** "Görsel paneli": raporun görsellerini ayrı pencerede açar (masaüstü genişliği, düzenleyebilen). */
export function ImagesPanelButton({ reportId }) {
  const t = useT()
  const toast = useToast()
  return (
    <Button type="button" size="sm" variant="outline" className="w-fit pointer-coarse:min-h-10" data-slot="te-images-panel-open"
      onClick={() => {
        const r = openImagesPanel(reportId)
        if (r.blocked) toast.info(<PanelBlocked url={r.url} />, 12000)
      }}>
      <PanelRightOpen aria-hidden="true" /> {t('te.cap.panelButton')}
    </Button>
  )
}

/**
 * İlk görsel bölümünün BAŞLIK satırındaki "Görsel paneli" düğmesi: bölüm kapalıyken de görünür (bölümler kapalı başlar).
 * Yalnız düzenleyebilen kullanıcıya ve masaüstü genişliğinde (≥ 768 px); telefonda ve panelin içinde yok.
 */
export function ImagesPanelHeaderButton({ reportId, readOnly = false }) {
  const isMobile = useIsMobile()
  if (readOnly || isMobile) return null
  return <ImagesPanelButton reportId={reportId} />
}

/**
 * Görsel bölümünün ipucu satırları (ilk görsel bölümünde): işletim sistemine göre yapıştırma kısayolu, ekrandan alma ve
 * gizlilik notu, Görsel panelinin ne işe yaradığı. Telefonda kısayol / ekrandan alma / panel yoktur.
 */
export function CaptureHint({ readOnly = false, inPanel = false }) {
  const t = useT()
  const isMobile = useIsMobile()
  if (readOnly) return null
  const desktop = inPanel || !isMobile
  if (!desktop) return null
  const family = shortcutFamily()
  const keys = shortcutKeys(family)
  const snip = canCaptureScreen()
  return (
    <div className="flex flex-col gap-1.5" data-slot="te-cap-hint">
      <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-cap-hint-paste" data-family={family}>
        {family === 'other' ? t('te.cap.hintOther', keys.paste) : t('te.cap.hintShortcut', keys.snip, keys.paste)}
      </p>
      {snip && (
        <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-cap-hint-snip">{t('te.cap.hintSnip')}</p>
      )}
      {!inPanel && (
        <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-cap-hint-panel">{t('te.cap.panelHint')}</p>
      )}
    </div>
  )
}
