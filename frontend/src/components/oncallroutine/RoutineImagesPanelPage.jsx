import { useCallback, useEffect, useRef, useState } from 'react'
import { CircleAlert, ExternalLink, ImageOff, Lock, X } from 'lucide-react'
import { api } from '../../api/client'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { localeFor } from '../../i18n/dateLocale.js'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Skeleton } from '@/components/shadcn/skeleton'
import AlertBanner from '../ui/AlertBanner.jsx'
import { useToast } from '../ui/Toast.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import { CaptureSessionChip, CaptureStopNotice, useCaptureScope } from '../techerror/capture/CaptureParts.jsx'
import { useFileDropGuard } from '../techerror/capture/useFileDropGuard.js'
import ProblemImages from './ProblemImages.jsx'
import { SeverityBadge } from './ProblemCard.jsx'
import { RoutineImageFillProvider, RoutineSeqFillBar, useRoutineFillActivate } from './RoutineImageFill.jsx'
import { onProblemsChanged, postProblemsChanged } from './routineImageSync.js'
import { openRoutineInMainWindow } from './routinePanelWindow.js'
import { longDate } from './routineDates.js'
import { MAX_IMAGES_PER_PROBLEM, sortProblems, thrownResult } from './routineModel.js'
import { serverText } from './routineUi.jsx'

/** Pencereye dönülünce (odak / görünür) gün en çok bu sıklıkla yeniden okunur — sorun çözüldü mü, rutin silindi mi. */
export const ROUTINE_PANEL_FOCUS_RELOAD_MS = 5000
/** Sessiz okuma sürerken bu panelde görsel değişirse okuma en çok bu kadar kez yeniden yapılır. */
export const ROUTINE_PANEL_SYNC_RETRY_MAX = 3

/**
 * NÖBET RUTİNİ GÖRSEL PANELİ (2026-12-03, kullanıcı isteği: kanal raporunun Görsel panelinin aynısı) —
 * `?tab=oncallroutines&or_view=images&or_team=<takım>&or_day=<gün>` adresinde App'in kenar çubuksuz kabuğunda açılır
 * (`window.open`, 520 × 900). Takımın AÇIK sorunları ve görsel alanları: Görsel yükle · Ekrandan al (kendi paylaşım
 * oturumu) · Panodan yapıştır, sürükle-bırak, silme + "Geri al", büyük görünüm, "Sıralı doldur". Sorun yazma, düzenleme,
 * çözme ana pencerededir ("Ana pencerede aç").
 *
 * <p>Yetki gün sayfasıyla aynıdır: sorun yazamayan (`can_work` yok) ya da rutini silinmiş takımda panel salt okunurdur.
 * Ana pencereyle eşitleme `routineImageSync` üzerinden (iki yönlü); pencereye dönünce de yeniden okunur (sorun ana pencerede
 * çözüldüyse panelden düşer).
 */
export default function RoutineImagesPanelPage({ teamId, day = null }) {
  const t = useT()
  const toast = useToast()
  const { lang } = useLanguage()
  const [state, setState] = useState({ loading: true, error: null, status: null, res: null })
  const [data, setData] = useState(null)
  const [problems, setProblems] = useState([])
  const seq = useRef(0)
  // Bu paneldeki değişiklik sayacı: öteki pencerenin iletisiyle başlayan okuma, sürerken burada yapılan yüklemeyi ezmesin —
  // okuma yeniden yapılır (yeni okuma ikisini de görür)
  const localGen = useRef(0)
  const tRef = useRef(t)
  tRef.current = t
  useCaptureScope()
  // Görsel alanının dışına bırakılan dosya paneli o dosyaya götürmesin (panel ve ekran paylaşımı kaybolurdu)
  useFileDropGuard(true)

  const load = useCallback(async ({ quiet = false, attempt = 0 } = {}) => {
    const my = ++seq.current
    const gen = localGen.current
    if (!quiet) setState((s) => ({ ...s, loading: true }))
    let res
    try {
      res = await api.oncallRoutines.day(teamId, day || undefined)
    } catch (e) {
      res = thrownResult(e)
    }
    if (my !== seq.current) return
    if (res === null) return                                   // oturum bitti (401 yolu uygulamada)
    if (localGen.current !== gen && res?.success) {
      if (attempt < ROUTINE_PANEL_SYNC_RETRY_MAX) load({ quiet: true, attempt: attempt + 1 })
      return
    }
    if (res?.success && res.data) {
      setData(res.data)
      setProblems(sortProblems(Array.isArray(res.data.open_problems) ? res.data.open_problems : []))
      setState({ loading: false, error: null, status: null, res: null })
      return
    }
    const status = Number(res?.status) || 0
    setState({ loading: false, error: serverText(res, tRef.current, 'or.day.loadFailed'), status, res })
    // Takım / modül görünmez oldu: eski sorunlar gösterilmez
    if (status === 404 || status === 403) setData(null)
  }, [teamId, day])
  useEffect(() => { load() }, [load])

  // Öteki pencerenin değişikliği → sessiz yeniden okuma
  useEffect(() => onProblemsChanged(teamId, () => load({ quiet: true })), [teamId, load])

  // Pencereye dönülünce (ana pencerede sorun çözüldü / silindi, rutin silindi)
  useEffect(() => {
    let last = Date.now()
    const h = () => {
      if (document.visibilityState !== 'visible' || Date.now() - last < ROUTINE_PANEL_FOCUS_RELOAD_MS) return
      last = Date.now()
      load({ quiet: true })
    }
    window.addEventListener('focus', h)
    document.addEventListener('visibilitychange', h)
    return () => {
      window.removeEventListener('focus', h)
      document.removeEventListener('visibilitychange', h)
    }
  }, [load])

  /** Paneldeki görsel değişikliği: yalnız listede olan sorun güncellenir (çözülüp listeden düşen geri gelmez), duyurulur. */
  const onProblemChange = useCallback((p) => {
    if (!p || p.id == null) return
    localGen.current++
    setProblems((list) => list.map((x) => (x.id === p.id ? { ...x, ...p } : x)))
    postProblemsChanged(teamId)
  }, [teamId])

  if (state.loading && !data) {
    return (
      <div className="flex min-h-dvh flex-col gap-3 bg-background p-4" role="status" aria-live="polite" data-slot="or-panel-loading">
        <span className="sr-only">{t('or.cap.panelLoading')}</span>
        <Skeleton className="h-16 w-full rounded-xl motion-reduce:animate-none" />
        <Skeleton className="h-64 w-full rounded-xl motion-reduce:animate-none" />
      </div>
    )
  }
  if (!data) {
    const gone = state.status === 404 || state.status === 403
    return (
      <div className="flex min-h-dvh flex-col bg-background p-4" data-slot="or-panel" data-state={gone ? 'gone' : 'error'}>
        <StatusBlock tone={gone ? 'neutral' : 'danger'} icon={CircleAlert} details={state.res}
          title={gone ? t('or.cap.panelGoneTitle') : t('or.day.loadFailedTitle')} description={state.error}
          actions={gone ? null : (
            <Button type="button" variant="outline" className="pointer-coarse:min-h-10" data-slot="or-panel-retry" onClick={() => load()}>
              {t('or.retry')}
            </Button>
          )} />
      </div>
    )
  }

  const deleted = !!data.deleted
  const readOnly = !data.can_work || deleted
  const date = data.date || day
  // Ana pencere bugünü adrese yazmaz: bugünse gün GÖNDERİLMEZ (ana pencere bugündeyse yalnız öne gelir; gece yarısından sonra
  // eski güne çakılı kalmaz)
  const mainDay = data.today && date === data.today ? null : date
  const total = Math.max(Number(data.open_problems_total) || 0, problems.length)
  const canClose = (() => { try { return !!window.opener } catch { return false } })()
  const teamName = data.team_name || ''

  return (
    <RoutineImageFillProvider readOnly={readOnly} inPanel>
      <div className="flex min-h-dvh flex-col bg-background" data-slot="or-panel" data-team={teamId} data-state="ready"
        data-readonly={readOnly ? 'true' : 'false'}>
        {/* Dar pencere (520 px): başlık tam genişlikte, eylemler altında; paylaşım çipi aşağıda yapışkan */}
        <header className="flex flex-col gap-2 border-b bg-background px-4 py-3" data-slot="or-panel-header">
          <div className="flex min-w-0 flex-col gap-0.5">
            <p className="text-xs font-medium text-muted-foreground">{t('or.cap.panelKicker')}</p>
            <h1 className="text-base font-semibold leading-snug [overflow-wrap:anywhere]" data-slot="or-panel-title">
              {teamName || t('or.cap.panelTitleFallback')}
            </h1>
            <p className="text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="or-panel-day">
              {[date ? longDate(date, localeFor(lang)) : null, t('or.cap.panelOpenCount', total)].filter(Boolean).join(' · ')}
            </p>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <Button type="button" variant="outline" size="sm" className="pointer-coarse:min-h-10" data-slot="or-panel-main"
              onClick={async () => {
                // Ana pencerede açık pencere / kaydedilmemiş iş varsa gün açılmaz: ne yapılacağı söylenir
                const how = await openRoutineInMainWindow(teamId, mainDay)
                if (how === 'blocked') toast.info(t('or.cap.panelMainBusy'), 10000)
              }}>
              <ExternalLink aria-hidden="true" /> {t('te.cap.panelOpenMain')}
            </Button>
            {canClose && (
              <Button type="button" variant="ghost" size="sm" className="pointer-coarse:min-h-10" data-slot="or-panel-close"
                onClick={() => { try { window.close() } catch { /* yok */ } }}>
                <X aria-hidden="true" /> {t('te.cap.panelClose')}
              </Button>
            )}
          </div>
        </header>
        <main className="flex flex-col gap-4 p-4" data-slot="or-panel-body">
          <CaptureSessionChip className="sticky top-2 z-10 bg-background shadow-sm" />
          <CaptureStopNotice />
          {state.error && (
            <AlertBanner tone="danger" title={t('or.cap.panelReloadFailed')} details={state.res}
              actions={<Button type="button" size="sm" variant="outline" className="pointer-coarse:min-h-10" onClick={() => load({ quiet: true })}>{t('or.retry')}</Button>}>
              {state.error}
            </AlertBanner>
          )}
          {readOnly && (
            <div data-slot="or-panel-readonly" data-reason={deleted ? 'deleted' : 'permission'}>
              <AlertBanner tone="info" icon={Lock} title={t('or.cap.panelReadOnlyTitle')}>
                {deleted ? t('or.cap.panelDeleted') : t('or.cap.panelReadOnly')}
              </AlertBanner>
            </div>
          )}
          {!readOnly && <RoutineSeqFillBar inPanel />}
          {problems.length === 0 ? (
            <StatusBlock tone="neutral" icon={ImageOff} title={t('or.prob.noneOpen')} description={t('or.cap.panelNoProblemsBody')} />
          ) : (
            <>
              <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('or.cap.panelHint')}</p>
              <ul className="m-0 flex list-none flex-col gap-3 p-0" data-slot="or-panel-problems">
                {problems.map((p) => (
                  <li key={p.id} className="min-w-0">
                    <PanelProblem problem={p} readOnly={readOnly} onChange={onProblemChange} />
                  </li>
                ))}
              </ul>
              {total > problems.length && (
                <p className="m-0 text-xs text-muted-foreground" data-slot="or-panel-more">{t('or.prob.moreOpen', total - problems.length, problems.length)}</p>
              )}
            </>
          )}
        </main>
      </div>
    </RoutineImageFillProvider>
  )
}

/** Paneldeki bir açık sorun: önem, görev, notun başı ve görsel alanı (kartın kendisi ana penceredeki sorun kartıdır). */
function PanelProblem({ problem, readOnly, onChange }) {
  const t = useT()
  const activate = useRoutineFillActivate(`problem:${problem.id}`)
  const images = Array.isArray(problem.images) ? problem.images.length : 0
  return (
    <article data-slot="or-panel-problem" data-id={problem.id} data-severity={problem.severity}
      onFocusCapture={activate} onPointerDownCapture={activate}
      className="flex min-w-0 flex-col gap-2 rounded-lg border bg-card p-3">
      <header className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
        <SeverityBadge severity={problem.severity} />
        <Badge variant="outline" className="rounded-md tabular-nums" data-slot="or-panel-problem-count">
          {t('or.cap.panelImageCount', images, MAX_IMAGES_PER_PROBLEM)}
        </Badge>
      </header>
      <h2 className="m-0 text-sm font-semibold [overflow-wrap:anywhere]" data-slot="or-panel-problem-title">
        {problem.task_title
          ? <>{problem.task_title}{problem.section_title && <span className="font-normal text-muted-foreground"> · {problem.section_title}</span>}</>
          : <span className="text-muted-foreground">{t('or.prob.generalLabel')}</span>}
      </h2>
      {problem.note && (
        <p className="m-0 text-sm whitespace-pre-wrap [overflow-wrap:anywhere]" data-slot="or-panel-problem-note">{problem.note}</p>
      )}
      <ProblemImages problem={problem} canWork={!readOnly} onChange={onChange} inPanel />
    </article>
  )
}
