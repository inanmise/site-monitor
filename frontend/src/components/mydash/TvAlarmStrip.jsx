import { useCallback, useEffect, useRef, useState } from 'react'
import { BellRing, TriangleAlert, Volume2, X } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import ToneBadge from '../admin/ToneBadge.jsx'
import { formatTime } from '../../api/client'
import { alertTypeLabel } from '../../utils/alertTypeMeta.js'
import { useOpenAlerts, useOpenAlertsFeed } from '../../hooks/useOpenAlerts.js'
import { dismissAlarm, emptyAlarmState, stepAlarms, visibleAlarms } from './tvAlarmModel.js'
import { playAlarmTone, soundReady } from './tvSound.js'

/** Yanıp sönme süresi (ms). Hareket azaltma tercihi olan izleyicide yanıp sönme hiç çizilmez (yalnız şerit). */
export const TV_FLASH_MS = 1800

function prefersReducedMotion() {
  try { return !!window.matchMedia?.('(prefers-reduced-motion: reduce)')?.matches } catch { return false }
}

function shortTime(iso) {
  const s = formatTime(iso)
  return /^\d\d:\d\d/.test(s) ? s.slice(0, 5) : s
}

/**
 * TV modu yeni kritik alarm akışı (P-D): menünün yoklamasını (ortak akış) okur; menü yoksa (yayıncı sayısı 0) kendi
 * dakikalık yoklamasını açar. Model saf (`tvAlarmModel.js`); bu kanca yalnız sırayı ve "yeni girdi" sayacını tutar.
 */
export function useTvAlarms() {
  const feed = useOpenAlertsFeed()
  const own = useOpenAlerts({ enabled: feed.publishers === 0, publish: false })
  const data = feed.publishers > 0 ? feed.data : own.raw
  const ref = useRef(emptyAlarmState())
  const [state, setState] = useState(ref.current)
  const [fresh, setFresh] = useState({ seq: 0, ids: [] })
  useEffect(() => {
    const r = stepAlarms(ref.current, data)
    if (r.state === ref.current) return
    ref.current = r.state
    setState(r.state)
    if (r.fresh.length) setFresh((f) => ({ seq: f.seq + 1, ids: r.fresh }))
  }, [data])
  const dismiss = useCallback((id) => {
    ref.current = dismissAlarm(ref.current, id)
    setState(ref.current)
  }, [])
  return { state, fresh, dismiss }
}

/**
 * Şerit + yanıp sönme + ses. Kişi adı yazılmaz: yalnız hedef · tür · saat ve düzey.
 * @param sound          TV ayarı (ses açık mı)
 * @param soundUnlocked  tarayıcı sesi açtı mı (bir tıklama gerekir)
 * @param soundAvailable bu tarayıcıda Web Audio var mı
 * @param onUnlock       "sesi açmak için tıklayın" düğmesi
 */
export default function TvAlarmStrip({ alarms, sound = false, soundUnlocked = false, soundAvailable = true, onUnlock }) {
  const t = useT()
  const { state, fresh, dismiss } = alarms
  const { shown, more } = visibleAlarms(state)
  const [flash, setFlash] = useState(false)
  const [announce, setAnnounce] = useState('')
  const lastSeq = useRef(0)

  useEffect(() => {
    if (!fresh.seq || fresh.seq === lastSeq.current) return undefined
    lastSeq.current = fresh.seq
    const first = state.entries.find((e) => fresh.ids.includes(e.id))
    if (first) setAnnounce(t('mydash.tv.alarm.announce', first.domain || '—', alertTypeLabel(t, first.alertType)))
    if (sound && soundReady()) playAlarmTone()
    if (prefersReducedMotion()) return undefined
    setFlash(true)
    const id = setTimeout(() => setFlash(false), TV_FLASH_MS)
    return () => clearTimeout(id)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [fresh.seq])

  const needUnlock = sound && soundAvailable && !soundUnlocked
  const noAudio = sound && !soundAvailable
  if (!shown.length && !needUnlock && !noAudio && !flash) {
    return <span className="sr-only" aria-live="assertive" data-slot="mydash-tv-alarm-live">{announce}</span>
  }
  return (
    <>
      <span className="sr-only" aria-live="assertive" data-slot="mydash-tv-alarm-live">{announce}</span>
      {flash && (
        <div aria-hidden="true" data-slot="mydash-tv-flash"
          className="pointer-events-none fixed inset-0 z-10 ring-[12px] ring-inset ring-destructive motion-safe:animate-pulse" />
      )}
      {(needUnlock || noAudio) && (
        <div role="status" data-slot="mydash-tv-sound-note"
          className="flex flex-wrap items-center gap-x-3 gap-y-2 border-b border-border bg-muted/60 px-4 py-2 sm:px-6">
          <Volume2 className="size-5 shrink-0 text-muted-foreground" aria-hidden="true" />
          {needUnlock ? (
            <>
              <span className="min-w-0 flex-1 text-base [overflow-wrap:anywhere]">{t('mydash.tv.sound.unlockHint')}</span>
              <Button type="button" variant="outline" className="h-10 min-w-10" onClick={onUnlock} data-slot="mydash-tv-sound-unlock">
                <Volume2 aria-hidden="true" /><span>{t('mydash.tv.sound.unlock')}</span>
              </Button>
            </>
          ) : (
            <span className="min-w-0 flex-1 text-base [overflow-wrap:anywhere]">{t('mydash.tv.sound.unsupported')}</span>
          )}
        </div>
      )}
      {shown.length > 0 && (
        <section aria-label={t('mydash.tv.alarm.region')} data-slot="mydash-tv-alarms" data-count={state.entries.length}
          className="flex flex-col gap-2 border-b border-destructive/40 bg-destructive/10 px-4 py-2 sm:px-6">
          <div className="flex flex-wrap items-center gap-x-3 gap-y-2">
            <BellRing className="size-5 shrink-0 text-destructive" aria-hidden="true" />
            <h2 className="m-0 min-w-0 flex-1 text-base font-semibold text-destructive [overflow-wrap:anywhere] sm:text-lg" data-slot="mydash-tv-alarms-title">
              {state.entries.length > 1 ? t('mydash.tv.alarm.titleMany', state.entries.length) : t('mydash.tv.alarm.title')}
            </h2>
            {state.entries.length > 1 && (
              <Button type="button" variant="outline" className="h-10 min-w-10" onClick={() => dismiss(null)} data-slot="mydash-tv-alarms-clear">
                <X aria-hidden="true" /><span>{t('mydash.tv.alarm.dismissAll')}</span>
              </Button>
            )}
          </div>
          <ul className="m-0 flex list-none flex-col gap-1.5 p-0">
            {shown.map((e) => (
              <li key={e.id} data-slot="mydash-tv-alarm" data-id={e.id} data-level={e.level}
                className="flex items-start gap-3 rounded-md bg-background/80 px-3 py-1.5">
                <TriangleAlert className="mt-1.5 size-5 shrink-0 text-destructive" aria-hidden="true" />
                <ToneBadge tone="danger" className="mt-1 h-auto shrink-0 rounded-md whitespace-normal">
                  {t(e.level === 'CRITICAL' ? 'mydash.lvl.critical' : 'mydash.lvl.high')}
                </ToneBadge>
                <span className="min-w-0 flex-1 self-center text-base [overflow-wrap:anywhere] sm:text-lg" data-slot="mydash-tv-alarm-text">
                  {[e.domain || '—', alertTypeLabel(t, e.alertType), shortTime(e.createdAt)].join(' · ')}
                </span>
                <Button type="button" variant="ghost" size="icon" className={cn('size-10 shrink-0')} onClick={() => dismiss(e.id)}
                  aria-label={t('mydash.tv.alarm.dismiss', e.domain || '—')} title={t('mydash.tv.alarm.dismiss', e.domain || '—')}
                  data-slot="mydash-tv-alarm-dismiss">
                  <X aria-hidden="true" />
                </Button>
              </li>
            ))}
          </ul>
          {more > 0 && (
            <p className="m-0 text-sm text-destructive [overflow-wrap:anywhere]" data-slot="mydash-tv-alarms-more">{t('mydash.tv.alarm.more', more)}</p>
          )}
        </section>
      )}
    </>
  )
}

/**
 * Kendi alarm durumunu tutan şerit (P-D): alarm yoklaması ve şerit durumu YALNIZ bu bileşeni yeniden çizer —
 * TV sayfası ve kutuları her alarm yenilemesinde çizilmez.
 */
export function TvAlarmStripLive(props) {
  const alarms = useTvAlarms()
  return <TvAlarmStrip alarms={alarms} {...props} />
}
