import { ArrowRight, Atom, CalendarClock, RefreshCw } from 'lucide-react'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Card } from '@/components/shadcn/card'
import { Skeleton } from '@/components/shadcn/skeleton'
import { cn } from '@/lib/utils'
import { PQC_TONE } from './pqcModel.js'
import { PQC_SUMMARY_LEVELS, QUANTUM_TAB_HREF } from '../../pages/publicTlsCheckModel.js'

const MUTED_TILE = 'border-border bg-card text-muted-foreground'

function fmtNum(v, lang) {
  return typeof v === 'number' && Number.isFinite(v) ? v.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR') : '—'
}

function fmtDate(iso, lang) {
  if (!iso) return '—'
  const [y, m, d] = String(iso).split('-').map(Number)
  if (!y || !m || !d) return '—'
  return new Intl.DateTimeFormat(lang === 'en' ? 'en-GB' : 'tr-TR', { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
    .format(new Date(Date.UTC(y, m - 1, d)))
}

/**
 * Herkese açık `/check` sayfasının "Kurumun kuantum geçişi durumu" kartı (2026-12-12). Sunucu özeti (`summary.state`):
 * `ok` → son tarihe kalan gün + beş seviye kutucuğu (yalnız sayılar); `loading` → iskelet; `failed` → "okunamadı" + yeniden
 * dene (asla sıfır); `hidden` (özellik kapalı / eski sunucu) → sayı yok, yalnız açıklama. Her durumda oturumlu Kuantum
 * Geçişi sayfasına (`/?tab=quantum`, aynı sekme — giriş yoksa önce giriş formu) bağlantı vardır.
 *
 * <p>Yalnız READY yeşil (sayısı > 0 iken); BİLİNMİYOR ve sıfır kutucuklar nötr.
 *
 * <p>Test kancaları: `data-slot="pcheck-pqc"` (+ `data-state`), `pcheck-pqc-days`, `pcheck-pqc-total`,
 * `pcheck-pqc-tile` (+ `data-level`, `data-count`), `pcheck-pqc-failed`, `pcheck-pqc-retry`, `pcheck-pqc-open`.
 */
export default function PublicPqcSummary({ summary, onRetry, headingId }) {
  const t = useT()
  const { lang } = useLanguage()
  const state = summary?.state || 'loading'
  const data = state === 'ok' ? summary.data : null
  const days = data?.daysLeft
  return (
    <Card data-slot="pcheck-pqc" data-state={state} className="flex min-w-0 flex-col gap-4 p-4 sm:p-5"
      role="region" aria-labelledby={headingId}>
      <div className="flex min-w-0 items-start gap-3">
        <span aria-hidden="true" className="flex size-10 shrink-0 items-center justify-center rounded-lg border bg-muted text-muted-foreground">
          <Atom className="size-5" />
        </span>
        <div className="flex min-w-0 flex-col gap-1">
          <h2 id={headingId} className="m-0 text-base font-semibold [overflow-wrap:anywhere]">{t('pcheck.pqc.title')}</h2>
          <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">
            {t(state === 'hidden' ? 'pcheck.pqc.bodyLinkOnly' : 'pcheck.pqc.body')}
          </p>
        </div>
      </div>

      {state === 'ok' && (
        <>
          <div className="flex min-w-0 flex-wrap items-center gap-x-4 gap-y-1">
            <span className="inline-flex items-center gap-2">
              <CalendarClock className="size-5 shrink-0 text-muted-foreground" aria-hidden="true" />
              <span data-slot="pcheck-pqc-days" className="text-xl font-semibold tabular-nums">
                {days == null ? '—' : days > 0 ? t('pqp.daysLeft', fmtNum(days, lang)) : days === 0 ? t('pqp.today') : t('pqp.passed', fmtNum(-days, lang))}
              </span>
            </span>
            <span className="text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('pqp.deadline', fmtDate(data.deadline, lang))}</span>
            <span data-slot="pcheck-pqc-total" className="text-sm text-muted-foreground">{t('pcheck.pqc.total', fmtNum(data.total, lang))}</span>
          </div>
          <ul data-slot="pcheck-pqc-tiles" className="m-0 grid list-none grid-cols-2 gap-2 p-0 sm:grid-cols-3 lg:grid-cols-5">
            {PQC_SUMMARY_LEVELS.map((level) => {
              const count = data.levels[level]
              const toned = level !== 'UNKNOWN' && typeof count === 'number' && count > 0
              return (
                <li key={level} data-slot="pcheck-pqc-tile" data-level={level} data-count={count ?? ''}
                  className={cn('flex min-h-16 min-w-0 flex-col justify-center gap-0.5 rounded-xl border p-3',
                    toned ? PQC_TONE[level] : MUTED_TILE)}>
                  <span aria-hidden="true" className="text-2xl font-semibold tabular-nums">{fmtNum(count, lang)}</span>
                  <span aria-hidden="true" className="text-xs font-medium [overflow-wrap:anywhere]">{t(`pqc.short.${level}`)}</span>
                  <span data-slot="pcheck-pqc-tile-sr" className="sr-only">
                    {t(count === 1 ? 'pcheck.pqc.tileAria.one' : 'pcheck.pqc.tileAria', t(`pqc.short.${level}`), fmtNum(count, lang))}
                  </span>
                </li>
              )
            })}
          </ul>
        </>
      )}

      {state === 'loading' && (
        <div className="grid grid-cols-2 gap-2 sm:grid-cols-3 lg:grid-cols-5" role="status" aria-label={t('pcheck.pqc.loading')}>
          {PQC_SUMMARY_LEVELS.map((l) => <Skeleton key={l} className="h-16 rounded-xl" />)}
        </div>
      )}

      {state === 'failed' && (
        <div data-slot="pcheck-pqc-failed" role="status"
          className="flex min-w-0 flex-col gap-2 rounded-lg border border-dashed p-3 sm:flex-row sm:items-center sm:justify-between">
          <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('pcheck.pqc.readFailed')}</p>
          {onRetry && (
            <Button type="button" variant="outline" size="sm" onClick={onRetry} data-slot="pcheck-pqc-retry"
              className="pointer-coarse:h-10 self-start sm:self-auto">
              <RefreshCw aria-hidden="true" />{t('pcheck.pqc.retry')}
            </Button>
          )}
        </div>
      )}

      <div className="flex min-w-0 flex-col gap-1 sm:flex-row sm:items-center sm:gap-3">
        <Button asChild variant="outline" className="h-auto min-h-10 self-start whitespace-normal text-left">
          <a href={QUANTUM_TAB_HREF} data-slot="pcheck-pqc-open">
            <ArrowRight aria-hidden="true" />
            <span className="[overflow-wrap:anywhere]">{t('pcheck.pqc.openPage')}</span>
          </a>
        </Button>
        <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t('pcheck.pqc.loginNote')}</span>
      </div>
    </Card>
  )
}
