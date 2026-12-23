import { useEffect, useId, useRef, useState } from 'react'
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
import { SurfaceIcon, sourceName, surfaceKind } from './shareSource.jsx'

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
/** Yapışkan: telefonda 56 px'lik üst çubuğun altında, masaüstünde bölümün en üstünde kalır. */
const STICKY = 'sticky top-16 z-20 md:top-2'
/**
 * Birden çok paylaşımda çubuk uzar (her satırda uzun bir kaynak adı): dar ya da kısa ekranda yapışkan kalırsa ekranın
 * yarısını kaplar ve altındaki yuvaların düğmelerini örter (e2e 768 × 1024'te ölçüldü: "Ekrandan al" tıklanamıyordu).
 * O zaman YALNIZ geniş ve yüksek ekranda (≥ 1024 × 700) yapışkan; daha küçükte bölümün başında kalır.
 */
const STICKY_MULTI = '[@media(min-width:1024px)_and_(min-height:700px)]:sticky [@media(min-width:1024px)_and_(min-height:700px)]:top-2'
  + ' [@media(min-width:1024px)_and_(min-height:700px)]:z-20'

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
  useEffect(() => {
    alive.current = true
    return () => { alive.current = false }
  }, [])
  // Çubuk kapanınca eski not bir sonraki paylaşımda görünmesin
  useEffect(() => { if (st.status === 'off') setNote(null) }, [st.status])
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

  return (
    <section aria-labelledby={titleId} data-slot="te-cap-chip" data-state={st.status} data-count={st.count}
      className={cn(BAR, sticky && (multi ? STICKY_MULTI : STICKY), className)}>
      <div className="flex flex-wrap items-center gap-x-3 gap-y-2">
        <span aria-hidden="true" className="relative flex size-3 shrink-0" data-slot="te-cap-live-dot">
          {live && <span className="absolute inline-flex size-full animate-ping rounded-full bg-primary opacity-60 motion-reduce:hidden" />}
          <span className={cn('relative inline-flex size-3 rounded-full', live ? 'bg-primary' : 'bg-muted-foreground')} />
        </span>
        <p id={titleId} className="m-0 min-w-0 flex-1 basis-40 font-semibold leading-snug [overflow-wrap:anywhere]"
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
                data-slot="te-cap-stop-all" onClick={() => captureSession.stop('user')}>
                <CircleStop aria-hidden="true" /> {t('te.cap.stopAll')}
              </Button>
            )}
          </div>
        )}
      </div>
      {live && (
        <ul className="m-0 flex list-none flex-col gap-2 p-0" data-slot="te-cap-shares">
          {st.shares.map((s) => <ShareRow key={s.id} share={s} multi={multi} />)}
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
    </section>
  )
}

/** Çubuktaki bir paylaşım satırı. Tek paylaşımda "Etkin" / "Kullan" gösterilmez (tek paylaşım zaten etkindir). */
function ShareRow({ share, multi }) {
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
          onClick={() => captureSession.stopShare(share.id, 'user')}>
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
    const name = remaining ? sourceName({ label: st.stoppedLabel, surface: st.stoppedSurface }, t) : ''
    if (st.stopReason === 'idle') toast.info(remaining ? t('te.cap.stoppedIdleOne', name) : t('te.cap.stoppedIdle'), 8000)
    else if (st.stopReason === 'ended') toast.info(remaining ? t('te.cap.stoppedEndedOne', name) : t('te.cap.stoppedEnded'), 6000)
    if (st.stopReason) captureSession.clearStopReason()
  }, [st.stopReason, st.stoppedAt, st.stoppedRemaining, st.stoppedLabel, st.stoppedSurface, t, toast])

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
      <Button asChild variant="link" size="sm" className="h-auto w-fit p-0">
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
