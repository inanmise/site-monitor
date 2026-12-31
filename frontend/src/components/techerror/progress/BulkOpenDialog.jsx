import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { ChevronDown, FilePlus2 } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import ModalShell from '../../ui/ModalShell.jsx'
import { PHONE_FULLSCREEN } from '../../ui/modalClasses.js'
import AlertBanner from '../../ui/AlertBanner.jsx'
import { ProgressBar } from '../../ui/Progress.jsx'
import { useDialog } from '../../ui/Dialog.jsx'
import { Button } from '@/components/shadcn/button'
import { Checkbox } from '@/components/shadcn/checkbox'
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from '@/components/shadcn/collapsible'
import { cn } from '@/lib/utils'
import { periodLabel } from '../TechErrorParts.jsx'
import {
  BULK_OPEN_SKIP_REASONS, finishedCount, planBulkOpen, runBulkOpen, skipCounts, summarizeBulkOpen,
} from './bulkOpenModel.js'

/** Tekil / çoğul (projenin deseni: `<anahtar>.one` yalnız 1 için). */
const plural = (t, key, n, ...rest) => t(Number(n) === 1 ? `${key}.one` : key, ...rest)

/** Kanal listesinde düğmenin gösterilip gösterilmeyeceği (açılacak en az bir kanal varsa). */
export function bulkOpenCount(channels, period) {
  return planBulkOpen(channels, period).create.length
}

/**
 * "BU AYIN TÜM RAPORLARINI AÇ" penceresi (2026-12-25, A). Plan açılışta dondurulur (liste arada değişse de önizleme =
 * çalıştırılan). Akış: önizleme (açılacaklar + atlananlar ve nedenleri, "geçen ayın metinlerini de taşı") → çalışma (en çok
 * iki istek aynı anda, satır başına sonuç, "Durdur") → özet. Çalışırken kapatmak önce sorar; pencere kapanınca yeni satır
 * başlatılmaz (süren istek biter). Çalışma bitince liste yenilenir (`onFinished`).
 */
export default function BulkOpenDialog({ channels, period, onClose, onFinished }) {
  const t = useT()
  const { showConfirm } = useDialog()
  const [plan] = useState(() => planBulkOpen(channels, period))
  const [carry, setCarry] = useState(false)
  const [phase, setPhase] = useState('preview')
  const [results, setResults] = useState(() => plan.create.map(() => ({ status: 'pending' })))
  const [stopping, setStopping] = useState(false)
  const stopRef = useRef(false)
  const runningRef = useRef(false)
  const aliveRef = useRef(true)
  const closedRef = useRef(false)
  const pLabel = periodLabel(period, t)

  useEffect(() => {
    aliveRef.current = true
    return () => {
      aliveRef.current = false
      // Pencere sökülünce (sekme değişti, çıkış) yeni satır başlatılmaz
      stopRef.current = true
    }
  }, [])

  const skipped = useMemo(() => skipCounts(plan.skipped), [plan])
  const total = plan.create.length
  const done = finishedCount(results)
  const summary = phase === 'done' ? summarizeBulkOpen(results) : null

  const start = useCallback(async () => {
    if (runningRef.current || total === 0) return
    runningRef.current = true
    stopRef.current = false
    setStopping(false)
    setPhase('running')
    try {
      await runBulkOpen({
        items: plan.create,
        api: api.techErrors,
        period,
        carry,
        shouldStop: () => stopRef.current,
        onUpdate: (i, r) => {
          if (!aliveRef.current) return
          setResults((prev) => {
            const next = prev.slice()
            next[i] = r
            return next
          })
        },
      })
    } finally {
      runningRef.current = false
      if (aliveRef.current) setPhase('done')
      // Liste yenilenir: pencere açıkken ya da kullanıcı onaylayıp kapattıysa (liste hâlâ ekranda). Kanal listesi
      // tümden söküldüyse (sekme değişti) istek atılmaz.
      if (aliveRef.current || closedRef.current) onFinished?.()
    }
  }, [carry, onFinished, period, plan.create, total])

  const stop = () => {
    stopRef.current = true
    setStopping(true)
  }

  const requestClose = useCallback(async () => {
    if (!runningRef.current) { onClose(); return }
    const ok = await showConfirm({
      title: t('te.bulkopen.closeTitle'),
      message: t('te.bulkopen.closeBody'),
      variant: 'warning',
      confirmText: t('te.bulkopen.closeConfirm'),
      cancelText: t('te.bulkopen.keepRunning'),
    })
    if (!ok || !aliveRef.current) return
    stopRef.current = true
    closedRef.current = true
    onClose()
  }, [onClose, showConfirm, t])

  const footer = phase === 'preview' ? (
    <div className="flex flex-wrap justify-end gap-2">
      <Button type="button" variant="outline" className="pointer-coarse:min-h-10" onClick={onClose}>{t('te.cancel')}</Button>
      <Button type="button" className="pointer-coarse:min-h-10" disabled={total === 0} onClick={start} data-slot="te-bulkopen-start">
        {plural(t, 'te.bulkopen.start', total, total)}
      </Button>
    </div>
  ) : phase === 'running' ? (
    <div className="flex flex-wrap justify-end gap-2">
      <Button type="button" variant="outline" className="pointer-coarse:min-h-10" disabled={stopping} onClick={stop}
        data-slot="te-bulkopen-stop">
        {stopping ? t('te.bulkopen.stopping') : t('te.bulkopen.stop')}
      </Button>
    </div>
  ) : (
    <div className="flex flex-wrap justify-end gap-2">
      <Button type="button" className="pointer-coarse:min-h-10" onClick={onClose} data-slot="te-bulkopen-close">{t('te.bulkopen.close')}</Button>
    </div>
  )

  return (
    <ModalShell open onClose={requestClose} title={t('te.bulkopen.title', pLabel)} icon={FilePlus2} size="lg" scrollBody
      dismissOnBackdrop={phase !== 'running'} className={PHONE_FULLSCREEN} footer={footer}>
      <div className="flex flex-col gap-4" data-slot="te-bulkopen" data-phase={phase}>
        {phase === 'preview' && (
          <>
            <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">
              {plural(t, 'te.bulkopen.intro', total, total, pLabel)}
            </p>
            <div className="flex min-w-0 items-start gap-3 rounded-lg border p-3" data-slot="te-bulkopen-carry">
              <Checkbox id="te-bulkopen-carry" checked={carry} onCheckedChange={(c) => setCarry(c === true)}
                aria-labelledby="te-bulkopen-carry-l" aria-describedby="te-bulkopen-carry-p" className="mt-0.5" />
              <div className="flex min-w-0 flex-1 flex-col gap-1">
                <label id="te-bulkopen-carry-l" htmlFor="te-bulkopen-carry" className="text-sm font-medium leading-snug [overflow-wrap:anywhere]">
                  {t('te.bulkopen.carryLabel')}
                </label>
                <p id="te-bulkopen-carry-p" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('te.bulkopen.carryHint')}</p>
              </div>
            </div>
            <section className="flex flex-col gap-2" aria-labelledby="te-bulkopen-create-h">
              <h3 id="te-bulkopen-create-h" className="m-0 text-sm font-semibold">{t('te.bulkopen.createHead', total)}</h3>
              <ul className="m-0 flex list-none flex-col gap-1.5 p-0" data-slot="te-bulkopen-create">
                {plan.create.map((ch) => (
                  <li key={ch.id} className="flex min-w-0 flex-wrap items-baseline gap-x-2 rounded-md border px-3 py-2 text-sm"
                    data-slot="te-bulkopen-create-item" data-channel={ch.id}>
                    <span className="min-w-0 font-medium [overflow-wrap:anywhere]">{ch.name}</span>
                    {ch.team_name && <span className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{ch.team_name}</span>}
                  </li>
                ))}
              </ul>
            </section>
            {plan.skipped.length > 0 && <SkippedList plan={plan} counts={skipped} t={t} />}
          </>
        )}
        {phase !== 'preview' && (
          <>
            <div className="flex flex-col gap-2" data-slot="te-bulkopen-progress" data-done={done} data-total={total}>
              <p className="m-0 text-sm [overflow-wrap:anywhere]" aria-live="polite">
                {phase === 'running' ? t('te.bulkopen.runningLine', done, total) : t('te.bulkopen.doneLine', done, total)}
              </p>
              <ProgressBar value={done} max={total} decorative size="sm" />
            </div>
            {summary && <SummaryBanner summary={summary} carry={carry} t={t} />}
            <ol className="m-0 flex list-none flex-col gap-2 p-0" aria-label={t('te.bulkopen.listLabel')}>
              {plan.create.map((ch, i) => (
                <ResultRow key={ch.id} ch={ch} result={results[i]} carry={carry} t={t} />
              ))}
            </ol>
          </>
        )}
      </div>
    </ModalShell>
  )
}

/** Atlanan kanallar: neden başına sayı + açılır ad listesi (uzun listeler pencereyi doldurmasın). */
function SkippedList({ plan, counts, t }) {
  const [open, setOpen] = useState(false)
  return (
    <section className="flex flex-col gap-2" aria-labelledby="te-bulkopen-skip-h" data-slot="te-bulkopen-skipped">
      <h3 id="te-bulkopen-skip-h" className="m-0 text-sm font-semibold">{t('te.bulkopen.skipHead', plan.skipped.length)}</h3>
      <ul className="m-0 flex list-none flex-wrap gap-x-4 gap-y-1 p-0 text-xs text-muted-foreground">
        {BULK_OPEN_SKIP_REASONS.filter((r) => counts[r] > 0).map((r) => (
          <li key={r} data-slot="te-bulkopen-skip-count" data-reason={r}>{t(`te.bulkopen.skip.${r}`)}: {counts[r]}</li>
        ))}
      </ul>
      <Collapsible open={open} onOpenChange={setOpen}>
        <CollapsibleTrigger asChild>
          <Button type="button" variant="ghost" size="sm" className="h-auto min-h-8 self-start px-2 pointer-coarse:min-h-10"
            data-slot="te-bulkopen-skip-toggle">
            <ChevronDown className={cn('size-4 transition-transform motion-reduce:transition-none', open && 'rotate-180')} aria-hidden="true" />
            {open ? t('te.bulkopen.skipHide') : t('te.bulkopen.skipShow')}
          </Button>
        </CollapsibleTrigger>
        <CollapsibleContent>
          <ul className="m-0 mt-2 flex list-none flex-col gap-1.5 p-0">
            {plan.skipped.map(({ ch, reason }) => (
              <li key={ch.id} className="flex min-w-0 flex-wrap items-baseline gap-x-2 text-sm" data-slot="te-bulkopen-skip-item"
                data-channel={ch.id} data-reason={reason}>
                <span className="min-w-0 [overflow-wrap:anywhere]">{ch.name}</span>
                <span className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{t(`te.bulkopen.skip.${reason}`)}</span>
              </li>
            ))}
          </ul>
        </CollapsibleContent>
      </Collapsible>
    </section>
  )
}

/** Satırın sonuç cümlesi + (istendiyse) metin taşıma sonucu. */
function ResultRow({ ch, result, carry, t }) {
  const status = result?.status || 'pending'
  const tone = status === 'done' || status === 'exists' ? 'text-foreground'
    : status === 'failed' || status === 'denied' ? 'text-destructive'
      : status === 'unknown' ? 'text-warning' : 'text-muted-foreground'
  let line = t(`te.bulkopen.st.${status}`)
  if ((status === 'failed' || status === 'denied') && result?.message) line = `${line} ${result.message}`
  const cs = result?.carry?.state
  const carryLine = !carry || status !== 'done' ? null
    : result?.carrying ? t('te.bulkopen.carry.running')
      : cs === 'ok' ? plural(t, 'te.bulkopen.carry.ok', result.carry.count, result.carry.count, periodLabel(result.carry.from, t) || '—')
        : cs ? t(`te.bulkopen.carry.${cs}`) : null
  return (
    <li className="flex min-w-0 flex-col gap-1 rounded-lg border p-3" data-slot="te-bulkopen-row" data-channel={ch.id}
      data-state={status} data-carry={cs || ''}>
      <div className="flex flex-wrap items-baseline gap-x-2">
        <span className="min-w-0 text-sm font-medium [overflow-wrap:anywhere]">{ch.name}</span>
        {ch.team_name && <span className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">{ch.team_name}</span>}
      </div>
      <p className={cn('m-0 text-sm [overflow-wrap:anywhere]', tone)} data-slot="te-bulkopen-result">{line}</p>
      {carryLine && <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-bulkopen-carry-result">{carryLine}</p>}
    </li>
  )
}

/** Bitiş özeti: açılan / zaten vardı / bilinmiyor / hata / durduruldu (+ metin taşıma sorunları). */
function SummaryBanner({ summary: s, carry, t }) {
  const problems = s.failed + s.denied + s.unknown
  // Yeşil yalnız her şey açıldıysa: durdurulan ya da hiç açılmayan satır varken nötr bilgi
  const tone = s.unknown > 0 || (carry && s.carryProblems > 0) ? 'warning' : problems > 0 ? 'danger'
    : s.stopped > 0 || s.done === 0 ? 'info' : 'success'
  return (
    <AlertBanner tone={tone} title={t('te.bulkopen.summaryTitle')}>
      <span data-slot="te-bulkopen-summary" data-done={s.done} data-exists={s.exists} data-unknown={s.unknown}
        data-failed={s.failed + s.denied} data-stopped={s.stopped}>
        {t('te.bulkopen.summary', s.done, s.exists, s.failed + s.denied, s.unknown, s.stopped)}
        {carry ? ` ${t('te.bulkopen.summaryCarry', s.carried, s.carryProblems)}` : ''}
        {s.unknown > 0 ? ` ${t('te.bulkopen.summaryUnknown')}` : ''}
      </span>
    </AlertBanner>
  )
}
