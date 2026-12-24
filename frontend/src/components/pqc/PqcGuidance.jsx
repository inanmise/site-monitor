import { CalendarClock } from 'lucide-react'
import { cn } from '@/lib/utils'
import { istanbulDay, num } from './pqcPageModel.js'
import { cutoffDaysText, cutoffTone, guidanceText } from './pqcRenewalModel.js'

/**
 * Kuantum paket K-C (2026-12-24): veren CA rehberi satırı + tarih biçimi — Kuantum Geçişi sayfası kartları, eylem satırları
 * ve sertifika penceresi (`PqcCertInsight`) ortak kullanır. Sertifika penceresinin parçası hafif kalsın diye kartlardan ayrı.
 * Test kancaları: `pqp-kc-guide` (+ `data-code`), `pqp-kc-cutoff` (+ `data-tone`).
 */

const CUTOFF_TONE = {
  danger: 'border-destructive/40 bg-destructive/5 text-destructive',
  warning: 'border-warning/40 bg-warning/10 text-warning',
  neutral: 'border-border bg-muted/40 text-foreground',
  // İlk güvenli gün geldi ya da geçti: yönlendirici, tehlike değil ('şimdi yenileyin').
  action: 'border-primary/40 bg-primary/5 text-primary',
}

function fmtNum(v, lang) {
  const n = num(v)
  return n == null ? '—' : n.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR')
}

/** YYYY-MM-DD ya da zaman damgası → Istanbul günü, uzun biçim; bilinmiyor → "—". */
export function kcDate(raw, lang) {
  const day = istanbulDay(typeof raw === 'string' ? raw : '')
  if (!/^\d{4}-\d{2}-\d{2}$/.test(day)) return '—'
  const [y, m, d] = day.split('-').map(Number)
  return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR',
    { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' })
}

/** Veren CA rehberi: cümle + (varsa) ilk güvenli yenileme günü ve ona kalan gün. */
export function GuidanceLine({ guidance, t, lang, compact = false }) {
  if (!guidance) return null
  const days = cutoffDaysText(t, guidance.daysLeft, (n) => fmtNum(n, lang))
  const tone = cutoffTone(guidance.daysLeft)
  return (
    <div data-slot="pqp-kc-guide" data-code={guidance.code} className="flex min-w-0 flex-col gap-1">
      <span className={cn('text-xs leading-relaxed [overflow-wrap:anywhere]', compact && 'text-muted-foreground')}>
        {guidanceText(t, guidance, (d) => kcDate(d, lang))}
      </span>
      {guidance.cutoff && days && (
        <span data-slot="pqp-kc-cutoff" data-tone={tone}
          className={cn('inline-flex w-fit max-w-full items-start gap-1.5 rounded-md border px-2 py-1 text-xs font-medium', CUTOFF_TONE[tone])}>
          <CalendarClock aria-hidden="true" className="mt-0.5 size-3.5 shrink-0" />
          <span className="[overflow-wrap:anywhere]">{t('pqp.kc.cutoffLine', kcDate(guidance.cutoff, lang), days)}</span>
        </span>
      )}
    </div>
  )
}

