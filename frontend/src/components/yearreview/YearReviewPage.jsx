import { Suspense, lazy, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  CalendarHeart, Download, FileDown, ImageDown, Mail, MailCheck, MessageSquareHeart, PartyPopper, PenLine, RefreshCcw,
  RefreshCw, Settings2, Sparkles,
} from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuSeparator, DropdownMenuTrigger,
} from '@/components/shadcn/dropdown-menu'
import { Label } from '@/components/shadcn/label'
import { NativeSelect, NativeSelectOption } from '@/components/shadcn/native-select'
import { Skeleton } from '@/components/shadcn/skeleton'
import { api } from '../../api/client'
import { useUrlQuerySync } from '../../hooks/useUrlQuerySync.js'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { clientFailure, errorInfoOf } from '../../utils/errorMessages.js'
import { importWithDeadline } from '../../utils/importWithDeadline.js'
import { isUnsureResult } from '../../utils/unsureResult.js'
import { BADGE_TEXT, BADGE_WRAP } from '../ui/badgeWrap.js'
import { useDialog } from '../ui/Dialog.jsx'
import PageHeader from '../ui/PageHeader.jsx'
import StatusBlock from '../ui/StatusBlock.jsx'
import { useToast } from '../ui/Toast.jsx'
import { SectionCard } from './YearReviewSections.jsx'
import YearReviewTextsDialog from './YearReviewTextsDialog.jsx'
import {
  GROUPS, UNKNOWN, codeOf, defaultYear, failureKind, fmtNumber, fmtStamp, keyFigures, parseYearParam, periodText, pickYear,
  refreshedSectionsText, retryAfterSeconds, sourceText, testMailOutcome, urlMapping, yearList, yearStateOf,
} from './yearReviewModel.js'

const IssueReportModal = lazy(() => import('../IssueReportModal.jsx'))

/** Dışa aktarım modülü yalnız tıklamada (ya da menü açılınca) iner — jsPDF / tuval kodu ana pakette değil. */
const loadExport = () => importWithDeadline(() => import('./yearReviewExport.js'))

/**
 * Yıl Özeti ("yıl nasıl geçti?") — Raporlar grubu, yalnız ADMIN rolü (genel + takım kapsamlı müdür). Rakamlar kurum
 * genelidir; metin düzenleme, yeniden hesaplama ve .eml / test postası yalnız genel yönetici (`can_edit` / `can_recompute`).
 * Kurallar: okunamayan bölüm "okunamadı" der (0 / yeşil değil), eski pod (404 / 405) "bu sürümde yok", meşgul (503)
 * kendiliğinden yeniden denenmez — kullanıcı "Yeniden dene" der.
 */
export default function YearReviewPage({ globalAdmin = false }) {
  const t = useT()
  const { lang } = useLanguage()
  const toast = useToast()
  const { showConfirm } = useDialog()

  const tRef = useRef(t)
  tRef.current = t
  const toastRef = useRef(toast)
  toastRef.current = toast

  // Adres çubuğundaki yıl (yr_y) yalnız ilk açılışta okunur; sonra seçim durumu belirler.
  const requestedRef = useRef(null)
  if (requestedRef.current === null) requestedRef.current = parseYearParam(typeof window === 'undefined' ? '' : window.location.search) ?? undefined

  const [years, setYears] = useState({ state: 'loading', data: null, busy: null })
  const [year, setYear] = useState(null)
  const [view, setView] = useState({ state: 'idle', data: null, busy: null })
  const [refreshing, setRefreshing] = useState(false)
  const [action, setAction] = useState(null)
  const [textsOpen, setTextsOpen] = useState(false)
  const [inviteOpen, setInviteOpen] = useState(false)

  const yearsSeq = useRef(0)
  const yearsCtl = useRef(null)
  const dataSeq = useRef(0)
  const dataCtl = useRef(null)
  const yearRef = useRef(null)
  yearRef.current = year

  const loadYears = useCallback(async () => {
    const my = ++yearsSeq.current
    yearsCtl.current?.abort()
    const ctl = new AbortController()
    yearsCtl.current = ctl
    setYears((s) => ({ state: 'loading', data: s.data, busy: null }))
    let res
    try { res = await api.yearReview.years({ signal: ctl.signal }) } catch { res = { success: false, status: 0 } }
    if (my !== yearsSeq.current || ctl.signal.aborted) return
    if (res?.success && res.data) {
      const keep = yearRef.current ?? requestedRef.current
      setYears({ state: 'ok', data: res.data, busy: null })
      setYear(pickYear(res.data, keep ?? null))
      return
    }
    const kind = failureKind(res)
    setYears({ state: kind, data: null, busy: kind === 'busy' ? retryAfterSeconds(res) : null })
  }, [])

  const load = useCallback(async (y, { fresh = false, keep = false } = {}) => {
    const my = ++dataSeq.current
    dataCtl.current?.abort()
    const ctl = new AbortController()
    dataCtl.current = ctl
    if (keep) setRefreshing(true)
    else setView({ state: 'loading', data: null, busy: null })
    let res
    try { res = await api.yearReview.get(y, { fresh, lang }, { signal: ctl.signal }) } catch { res = { success: false, status: 0 } }
    if (my !== dataSeq.current || ctl.signal.aborted) return
    setRefreshing(false)
    if (res?.success && res.data) {
      setView({ state: 'ok', data: res.data, busy: null })
      return
    }
    const kind = failureKind(res)
    // Yenileme düşerse gösterilen rakamlar kalır (yalnız uyarı); yetki / yok cevabı ise ekranı değiştirir.
    if (keep && kind !== 'forbidden' && kind !== 'notFound' && kind !== 'unsupported') {
      const secs = kind === 'busy' ? retryAfterSeconds(res) : null
      const msg = kind === 'busy'
        ? (secs ? tRef.current('yr.busy', secs) : tRef.current('yr.busyPlain'))
        : (res?.error || tRef.current('yr.refreshProblem'))
      toastRef.current.error(msg, { details: errorInfoOf(res) })
      return
    }
    setView({ state: kind, data: null, busy: kind === 'busy' ? retryAfterSeconds(res) : null })
  }, [lang])

  useEffect(() => {
    loadYears()
    return () => { yearsCtl.current?.abort(); dataCtl.current?.abort() }
  }, [loadYears])

  useEffect(() => {
    if (year != null) load(year)
  }, [year, load])

  const def = useMemo(() => defaultYear(years.data), [years.data])
  useUrlQuerySync(urlMapping(year, def), { enabled: year != null })

  const list = useMemo(() => yearList(years.data), [years.data])
  const data = view.data
  const canEdit = (data?.can_edit ?? years.data?.can_edit ?? globalAdmin) === true
  const canRecompute = (data?.can_recompute ?? canEdit) === true
  const yearState = yearStateOf(years.data, year)

  const refresh = () => { if (year != null && !refreshing) load(year, { fresh: true, keep: view.state === 'ok' }) }

  const runExport = async (kind) => {
    if (action || !data) return
    setAction(kind)
    try {
      if (kind === 'eml') {
        let res
        try { res = await api.yearReview.downloadEml(year, lang) } catch { res = { success: false, status: 0 } }
        if (res?.success) return
        const k = failureKind(res)
        if (res?.code === 'DOWNLOAD_FAILED') toast.error(t('yr.export.notStarted'))
        else if (k === 'unsupported') toast.info(t('yr.unsupported'))
        else toast.error(res?.error || t('yr.export.problem'), { details: errorInfoOf(res) })
        return
      }
      const mod = await loadExport()
      const ok = kind === 'pdf' ? await mod.exportYearReviewPdf(data, t, lang) : await mod.exportYearReviewPng(data, t, lang)
      if (ok === false) toast.error(t('yr.export.notStarted'))
    } catch (e) {
      const f = clientFailure(e, { fallback: t('yr.export.problem'), chunk: t('yr.export.problem') })
      toast.error(f.message, { details: f.details })
    } finally { setAction(null) }
  }
  const prefetchExport = (open) => { if (open) loadExport().catch(() => {}) }

  const testMail = async () => {
    if (action || year == null) return
    setAction('mail')
    try {
      let res
      try { res = await api.yearReview.testMail(year, lang) } catch { res = { success: false, status: 0 } }
      if (res?.success) {
        const o = testMailOutcome(res.data?.result)
        const msg = t(o.key, res.data?.to || UNKNOWN)
        if (o.tone === 'success') toast.success(msg)
        else if (o.tone === 'danger') toast.error(msg)
        else toast.info(msg)
        return
      }
      if (res?.code === 'NO_EMAIL') { toast.error(t('yr.mail.noEmail')); return }
      if (res?.code === 'RATE_LIMITED' || res?.status === 429) {
        const s = retryAfterSeconds(res)
        toast.info(s ? t('yr.mail.rateLimited', s) : t('yr.mail.rateLimitedPlain'))
        return
      }
      if (failureKind(res) === 'busy') { toast.info(t('yr.busyPlain')); return }
      if (isUnsureResult(res)) { toast.info(t('yr.mail.unsure')); return }
      toast.error(res?.error || t('yr.mail.problem'), { details: errorInfoOf(res) })
    } finally { setAction(null) }
  }

  const recompute = async () => {
    if (action || year == null) return
    // Dondurulmuş yılda sunucu yalnız okunamayan / eksik bölümleri yeniler (saklama süresi dolan ham veri geri gelmez).
    const frozen = view.state === 'ok' && view.data?.source === 'snapshot'
    const ok = await showConfirm({
      title: t('yr.recompute.title', year), message: t(frozen ? 'yr.recompute.bodyFrozen' : 'yr.recompute.body'),
      confirmText: t('yr.recompute.confirm'), cancelText: t('yr.cancel'),
    })
    if (!ok) return
    setAction('recompute')
    try {
      let res
      try { res = await api.yearReview.recompute(year, lang) } catch { res = { success: false, status: 0 } }
      if (res?.success && res.data) {
        const { refreshed_sections: refreshed, ...data } = res.data
        setView({ state: 'ok', data, busy: null })
        if (Array.isArray(refreshed)) {
          if (refreshed.length) toast.success(t('yr.recompute.refreshed', refreshedSectionsText(refreshed, t)))
          else toast.info(t('yr.recompute.unchanged'))
        } else {
          toast.success(t('yr.recompute.done'))
        }
        loadYears()
        return
      }
      if (codeOf(res) === 'YEAR_REVIEW_FROZEN') { toast.info(res?.error || t('yr.recompute.frozen')); return }
      if (failureKind(res) === 'busy') { toast.info(t('yr.busyPlain')); return }
      if (isUnsureResult(res)) { toast.info(t('yr.recompute.unsure')); load(year, { keep: view.state === 'ok' }); return }
      toast.error(res?.error || t('yr.recompute.problem'), { details: errorInfoOf(res) })
    } finally { setAction(null) }
  }

  const onTextsSaved = useCallback((saved, savedLang) => {
    if (!saved || savedLang !== lang) return
    setView((v) => (v.data ? { ...v, data: { ...v.data, texts: saved, texts_error: false } } : v))
  }, [lang])

  const yearPicker = list.length > 0 && (
    <div className="flex min-w-0 items-center gap-2">
      <Label htmlFor="yr-year" className="shrink-0 text-sm">{t('yr.yearLabel')}</Label>
      <NativeSelect id="yr-year" data-slot="yr-year" value={year ?? ''} onChange={(e) => setYear(Number(e.target.value))}
        className="min-w-24 pointer-coarse:min-h-10">
        {list.map((y) => <NativeSelectOption key={y.year} value={y.year}>{y.year}</NativeSelectOption>)}
      </NativeSelect>
    </div>
  )

  const actions = years.state === 'ok' && list.length > 0 ? (
    <>
      {yearPicker}
      <Button variant="outline" data-slot="yr-refresh" onClick={refresh}
        disabled={year == null || refreshing || view.state === 'loading'} aria-busy={refreshing || undefined}>
        <RefreshCw aria-hidden="true" className={refreshing ? 'motion-safe:animate-spin' : undefined} />
        {refreshing ? t('yr.refreshing') : t('yr.refresh')}
      </Button>
      <DropdownMenu onOpenChange={prefetchExport}>
        <DropdownMenuTrigger asChild>
          <Button variant="outline" data-slot="yr-export" disabled={!data || !!action} aria-busy={action ? true : undefined}>
            <Download aria-hidden="true" />{t('yr.export.menu')}
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end">
          <DropdownMenuItem data-format="pdf" onSelect={() => runExport('pdf')}><FileDown aria-hidden="true" />{t('yr.export.pdf')}</DropdownMenuItem>
          <DropdownMenuItem data-format="png" onSelect={() => runExport('png')}><ImageDown aria-hidden="true" />{t('yr.export.png')}</DropdownMenuItem>
          {canEdit && (
            <>
              <DropdownMenuSeparator />
              <DropdownMenuItem data-format="eml" onSelect={() => runExport('eml')}><Mail aria-hidden="true" />{t('yr.export.eml')}</DropdownMenuItem>
            </>
          )}
        </DropdownMenuContent>
      </DropdownMenu>
      {canEdit && (
        <DropdownMenu>
          <DropdownMenuTrigger asChild>
            <Button variant="outline" data-slot="yr-admin" disabled={year == null || !!action} aria-busy={action ? true : undefined}>
              <Settings2 aria-hidden="true" />{t('yr.admin.menu')}
            </Button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            <DropdownMenuItem data-action="texts" onSelect={() => setTextsOpen(true)}><PenLine aria-hidden="true" />{t('yr.admin.editTexts')}</DropdownMenuItem>
            <DropdownMenuItem data-action="test-mail" onSelect={testMail}><MailCheck aria-hidden="true" />{t('yr.admin.testMail')}</DropdownMenuItem>
            {canRecompute && (
              <DropdownMenuItem data-action="recompute" onSelect={recompute}><RefreshCcw aria-hidden="true" />{t('yr.admin.recompute')}</DropdownMenuItem>
            )}
          </DropdownMenuContent>
        </DropdownMenu>
      )}
    </>
  ) : null

  const meta = yearState ? (
    <Badge variant={yearState === 'live' ? 'secondary' : 'outline'} data-slot="yr-year-state" data-state={yearState} className={BADGE_WRAP}>
      <span className={BADGE_TEXT}>{t(`yr.yearState.${yearState}`)}</span>
    </Badge>
  ) : null

  return (
    <div data-slot="yr-page" className="@container/yr flex min-w-0 flex-col gap-6">
      <PageHeader icon={CalendarHeart} title={t('yr.title')} description={t('yr.subtitle')} meta={meta} actions={actions} className="mb-0" />
      <Body years={years} list={list} view={view} year={year} data={data} t={t} lang={lang}
        onRetryYears={loadYears} onRetry={() => year != null && load(year)} onInvite={() => setInviteOpen(true)} />
      {canEdit && year != null && (
        <YearReviewTextsDialog open={textsOpen} year={year} initialLang={lang === 'en' ? 'en' : 'tr'}
          onClose={() => setTextsOpen(false)} onSaved={onTextsSaved} />
      )}
      {inviteOpen && (
        <Suspense fallback={null}>
          <IssueReportModal open onClose={() => setInviteOpen(false)} />
        </Suspense>
      )}
    </div>
  )
}

function Body({ years, list, view, year, data, t, lang, onRetryYears, onRetry, onInvite }) {
  if (years.state === 'loading' && !years.data) return <PageSkeleton />
  if (years.state !== 'ok') return <Problem kind={years.state} busy={years.busy} t={t} onRetry={onRetryYears} slot="yr-years-problem" />
  if (list.length === 0) {
    return (
      <div data-slot="yr-no-years">
        <StatusBlock icon={CalendarHeart} title={t('yr.noYearsTitle')} description={t('yr.noYears')} />
      </div>
    )
  }
  if (view.state === 'loading' || view.state === 'idle') return <PageSkeleton />
  if (view.state !== 'ok' || !data) {
    return <Problem kind={view.state} busy={view.busy} t={t} onRetry={view.state === 'notFound' ? onRetryYears : onRetry} slot="yr-problem" />
  }
  return (
    <div data-slot="yr-content" data-year={year} className="flex min-w-0 flex-col gap-8">
      <Hero data={data} year={year} t={t} lang={lang} />
      {GROUPS.map((g) => (
        <section key={g.key} data-slot="yr-group" data-key={g.key} className="flex min-w-0 flex-col gap-4">
          <h2 id={`yr-group-${g.key}`} className="text-lg font-semibold tracking-tight [overflow-wrap:anywhere]">{t(`yr.group.${g.key}`)}</h2>
          <div className="grid min-w-0 gap-4">
            {g.sections.map((key) => (
              <SectionCard key={key} sectionKey={key} data={data} year={year} texts={data.texts_error ? null : data.texts} />
            ))}
            {g.key === 'processes' && (
              <InviteCard year={year} texts={data.texts_error ? null : data.texts} t={t} onInvite={onInvite} />
            )}
          </div>
        </section>
      ))}
    </div>
  )
}

function PageSkeleton() {
  return (
    <div data-slot="yr-loading" aria-busy="true" className="flex min-w-0 flex-col gap-4">
      <Skeleton className="h-48 w-full" />
      <Skeleton className="h-64 w-full" />
      <Skeleton className="h-64 w-full" />
    </div>
  )
}

function Problem({ kind, busy, t, onRetry, slot }) {
  if (kind === 'forbidden') {
    return (
      <div data-slot={slot} data-kind={kind}>
        <StatusBlock title={t('yr.forbiddenTitle')} description={t('yr.forbidden')} />
      </div>
    )
  }
  if (kind === 'unsupported') {
    return (
      <div data-slot={slot} data-kind={kind}>
        <StatusBlock title={t('yr.unsupportedTitle')} description={t('yr.unsupported')} />
      </div>
    )
  }
  const title = kind === 'busy' ? t('yr.busyTitle') : kind === 'notFound' ? t('yr.notFoundTitle') : t('yr.loadProblemTitle')
  const description = kind === 'busy'
    ? (busy ? t('yr.busy', busy) : t('yr.busyPlain'))
    : kind === 'notFound' ? t('yr.notFound') : t('yr.loadProblem')
  return (
    <div data-slot={slot} data-kind={kind}>
      <StatusBlock tone={kind === 'busy' ? 'neutral' : 'danger'} role="alert" title={title} description={description}
        actions={<Button variant="outline" data-slot="yr-retry" onClick={onRetry}><RefreshCw aria-hidden="true" />{t('yr.retry')}</Button>} />
    </div>
  )
}

function SourceLine({ data, t, lang }) {
  if (data.source === 'snapshot') {
    // Ad yalnız genel yöneticiye gelir (sunucu diğerlerine göndermez); dışa aktarımlara hiç yazılmaz.
    return (
      <p data-slot="yr-source" data-source="snapshot" data-recomputed={data.recomputed === true ? 'true' : undefined}
        className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
        {sourceText(data, t, lang, { withName: true })}
      </p>
    )
  }
  return (
    <div className="flex min-w-0 flex-col gap-1">
      <p data-slot="yr-source" data-source="live" className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
        {t('yr.hero.computedAt', fmtStamp(data.computed_at, lang))}
      </p>
      {data.pending_freeze && (
        <p data-slot="yr-pending-freeze" className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('yr.hero.pendingFreeze')}</p>
      )}
    </div>
  )
}

function Hero({ data, year, t, lang }) {
  const figures = keyFigures(data)
  const intro = data.texts_error ? null : data.texts?.intro
  return (
    <Card data-slot="yr-hero" className="@container/yrh min-w-0 gap-5 bg-gradient-to-br from-primary/10 via-card to-card py-6">
      <CardHeader className="gap-2">
        <div className="flex min-w-0 items-start gap-3">
          <span aria-hidden="true" className="inline-flex size-11 shrink-0 items-center justify-center rounded-xl bg-primary/15 text-primary">
            <PartyPopper className="size-6" />
          </span>
          <div className="flex min-w-0 flex-col gap-1">
            <CardTitle className="text-xl leading-tight font-bold tracking-tight [overflow-wrap:anywhere] @md/yrh:text-2xl">{t('yr.hero.title', year)}</CardTitle>
            <CardDescription data-slot="yr-period" className="[overflow-wrap:anywhere]">{periodText(data, t, lang)}</CardDescription>
          </div>
        </div>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-5">
        {intro ? (
          <p data-slot="yr-intro" className="max-w-[78ch] text-sm leading-relaxed whitespace-pre-line [overflow-wrap:anywhere]">{intro}</p>
        ) : (
          <p data-slot="yr-intro-unavailable" className="text-sm text-muted-foreground">{t('yr.texts.unavailable')}</p>
        )}
        <div>
          <h3 className="mb-2 flex items-center gap-1.5 text-sm font-medium"><Sparkles className="size-4 text-primary" aria-hidden="true" />{t('yr.hero.keyTitle')}</h3>
          <ul data-slot="yr-keys" className="grid min-w-0 grid-cols-2 gap-3 @lg/yrh:grid-cols-3 @3xl/yrh:grid-cols-6">
            {figures.map((f) => (
              <li key={f.id} data-slot="yr-key" data-key={f.id} data-known={f.value != null ? 'true' : 'false'}
                className="flex min-w-0 flex-col gap-1 rounded-lg border bg-card/80 p-3">
                <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t(`yr.key.${f.id}`)}</span>
                <span className={f.value != null ? 'text-2xl font-semibold tabular-nums [overflow-wrap:anywhere]' : 'text-2xl font-semibold text-muted-foreground'}>
                  {f.value != null ? fmtNumber(f.value, lang) : UNKNOWN}
                </span>
              </li>
            ))}
          </ul>
        </div>
        <SourceLine data={data} t={t} lang={lang} />
      </CardContent>
    </Card>
  )
}

function InviteCard({ year, texts, t, onInvite }) {
  const next = Number(year) + 1
  return (
    <Card data-slot="yr-invite" className="min-w-0 gap-4 border-primary/30 bg-primary/5 py-5">
      <CardHeader className="gap-1">
        <CardTitle className="flex min-w-0 items-start gap-2 text-base [overflow-wrap:anywhere]">
          <MessageSquareHeart className="mt-0.5 size-5 shrink-0 text-primary" aria-hidden="true" />
          <span className="min-w-0">{t('yr.invite.title', next)}</span>
        </CardTitle>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col items-start gap-4">
        {texts?.invite ? (
          <p data-slot="yr-invite-text" className="max-w-[78ch] text-sm leading-relaxed whitespace-pre-line [overflow-wrap:anywhere]">{texts.invite}</p>
        ) : (
          <p data-slot="yr-invite-text-unavailable" className="text-sm text-muted-foreground">{t('yr.texts.unavailable')}</p>
        )}
        <Button data-slot="yr-invite-open" onClick={onInvite} className="max-w-full whitespace-normal">
          <MessageSquareHeart aria-hidden="true" />{t('yr.invite.button')}
        </Button>
      </CardContent>
    </Card>
  )
}
