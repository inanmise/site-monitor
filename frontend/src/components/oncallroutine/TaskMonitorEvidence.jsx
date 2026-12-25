/**
 * Nöbet Rutinleri — izlemeye bağlı görev (N-B, 2026-12-25). Görev satırında:
 *  - bağlı izleme çipi (tür + ad; görünür izleme uygulama içinde açılır, gizli / silinmiş / okunamayan durum adıyla söylenir),
 *  - "Otomatik tamamlanır" rozeti (görev otomatik tamamlamaya katıldıysa),
 *  - "Şimdi kontrol et" (yalnız sunucu `can_check: true` dediğinde ve satır yazılabilirken; tetik ucunun izni / kapsamı
 *    sunucuda ayrıca denetlenir),
 *  - son kontrolün kanıtı (durum rozeti — bilinmeyen asla yeşil değil —, saat, kim, ayrıntı parçaları, maskeli özet).
 * Ayrıca `SignalsAtTick`: işaretleme anında kaydedilen sayaç değerleri ("İşaretlendiğinde: Açık alarm 3").
 */
import { useEffect, useRef, useState } from 'react'
import { Activity, ExternalLink, RefreshCw, Sparkles } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import { useT } from '../../i18n/index.jsx'
import { navigateTo } from '../../utils/navigate.js'
import {
  evidenceBits, evidenceBy, evidenceStatus, evidenceTone, monitorState, monitorTarget, monitorTypeText, signalsAtTick,
  whenText,
} from './monitorEvidenceModel.js'

const TONE = {
  ok: 'border-success/30 bg-success/10 text-success',
  warn: 'border-amber-300 bg-amber-50 text-amber-800 dark:border-amber-500/40 dark:bg-amber-500/10 dark:text-amber-200',
  bad: 'border-destructive/40 bg-destructive/10 text-destructive',
  neutral: 'border-border bg-muted/50 text-muted-foreground',
}

/** Bağlı izleme + "Şimdi kontrol et" + son kanıt. Bağ yoksa hiçbir şey çizmez. */
export default function TaskMonitorEvidence({ item, today, editable, onQuality }) {
  const t = useT()
  const mon = item?.monitor
  const st = monitorState(mon)
  const [busy, setBusy] = useState(false)
  const alive = useRef(true)
  // StrictMode bağla → sök → bağla yapar: bayrak KURULUMDA true yapılır, yoksa ikinci bağlamadan sonra düğme meşgul kalır
  useEffect(() => {
    alive.current = true
    return () => { alive.current = false }
  }, [])
  if (!st) return null

  const typeText = monitorTypeText(t, mon.type)
  const target = monitorTarget(mon)
  const name = typeof mon.name === 'string' && mon.name.trim() ? mon.name.trim() : null
  const canCheck = item.can_check === true && !!editable && typeof onQuality === 'function'
  const ev = item.evidence && typeof item.evidence === 'object' ? item.evidence : null

  const runCheck = async () => {
    if (busy) return
    setBusy(true)
    try {
      await onQuality(item, 'check')
    } finally {
      if (alive.current) setBusy(false)
    }
  }

  let monText
  if (st === 'hidden') monText = t('or.mon.hidden', typeText)
  else if (st === 'missing') monText = t('or.mon.missing', typeText)
  else if (st === 'unavailable') monText = t('or.mon.unavailable', typeText)
  else monText = name ? `${typeText}: ${name}` : typeText

  return (
    <div data-slot="or-task-monitor" data-state={st} data-type={mon.type}
      className="mt-2 flex flex-col gap-1.5 rounded-md border border-dashed border-border/80 px-2.5 py-2">
      <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
        <span className="sr-only">{t('or.mon.label')}</span>
        {target ? (
          <Button type="button" variant="link" size="sm" data-slot="or-task-monitor-open"
            aria-label={t('or.mon.open', monText)}
            onClick={() => navigateTo(target.tab, target.params)}
            className="h-auto min-h-7 max-w-full gap-1.5 p-0 text-left text-xs font-medium whitespace-normal pointer-coarse:min-h-10">
            <Activity aria-hidden="true" className="size-3.5 shrink-0" />
            <span className="[overflow-wrap:anywhere]">{monText}</span>
            <ExternalLink aria-hidden="true" className="size-3 shrink-0 opacity-70" />
          </Button>
        ) : (
          <span data-slot="or-task-monitor-text" className="inline-flex items-start gap-1.5 text-xs text-muted-foreground">
            <Activity aria-hidden="true" className="mt-px size-3.5 shrink-0" />
            <span className="[overflow-wrap:anywhere]">{monText}</span>
          </span>
        )}
        {st === 'paused' && (
          <Badge variant="outline" data-slot="or-task-monitor-paused"
            className="h-auto min-h-5 rounded-md px-1.5 text-[11px] font-normal whitespace-normal text-muted-foreground">
            {t('or.mon.paused')}
          </Badge>
        )}
        {mon.auto_complete && (
          <Badge variant="secondary" data-slot="or-task-auto" title={t('or.mon.autoHint')}
            className="h-auto min-h-5 gap-1 rounded-md px-1.5 text-[11px] font-normal whitespace-normal">
            <Sparkles aria-hidden="true" className="size-3 shrink-0" />
            {t('or.mon.auto')}
          </Badge>
        )}
        {canCheck && (
          <Button type="button" variant="outline" size="sm" data-slot="or-task-monitor-check"
            aria-busy={busy || undefined} disabled={busy}
            aria-label={t('or.mon.checkAria', monText)}
            onClick={runCheck}
            className="ml-auto h-8 gap-1.5 px-2.5 text-xs pointer-coarse:h-10">
            <RefreshCw aria-hidden="true" className={cn('size-3.5', busy && 'animate-spin')} />
            {busy ? t('or.mon.checking') : t('or.mon.check')}
          </Button>
        )}
      </div>
      <div aria-live="polite" data-slot="or-task-evidence-region">
        {ev && <EvidenceLine ev={ev} today={today} />}
      </div>
    </div>
  )
}

/** Son kontrolün kanıtı. */
export function EvidenceLine({ ev, today }) {
  const t = useT()
  const status = evidenceStatus(ev)
  const tone = evidenceTone(ev)
  const when = whenText(ev.checked_at || ev.at, today)
  const by = evidenceBy(ev, t)
  const bits = evidenceBits(ev, t)
  const summary = !ev.hidden && typeof ev.summary === 'string' && ev.summary.trim() ? ev.summary.trim() : null
  return (
    <div data-slot="or-task-evidence" data-status={status} data-auto={ev.auto ? 'true' : undefined}
      className="flex flex-col gap-1 text-xs">
      <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
        <span className="text-muted-foreground">{t('or.mon.lastCheck')}</span>
        <Badge variant="outline" data-slot="or-task-evidence-status" data-tone={tone}
          className={cn('h-auto min-h-5 rounded-md px-1.5 text-[11px] whitespace-normal', TONE[tone])}>
          {t(`or.mon.status.${status}`)}
        </Badge>
        {when && <span className="tabular-nums text-muted-foreground">{when}</span>}
        {by && <span className="text-muted-foreground [overflow-wrap:anywhere]">· {by}</span>}
        {bits.map((b, i) => (
          <span key={i} data-slot="or-task-evidence-bit" className="tabular-nums text-muted-foreground">· {b}</span>
        ))}
        {ev.hidden && <span className="text-muted-foreground">· {t('or.mon.evidenceHidden')}</span>}
      </div>
      {summary && (
        <p data-slot="or-task-evidence-summary" className="m-0 whitespace-pre-wrap text-foreground/80 [overflow-wrap:anywhere]">
          {summary}
        </p>
      )}
    </div>
  )
}

/** İşaretleme anındaki sayaç değerleri ("İşaretlendiğinde: Açık alarm 3 · Çalışmayan izleme —"). */
export function SignalsAtTick({ list }) {
  const t = useT()
  const rows = signalsAtTick(list)
  if (!rows.length) return null
  return (
    <span data-slot="or-task-signals-at-tick" className="inline-flex flex-wrap items-center gap-x-1.5 gap-y-0.5">
      <span>{t('or.mon.atTick')}</span>
      {rows.map((r, i) => (
        <span key={r.key} data-slot="or-task-signal-at-tick" data-key={r.key} data-unknown={r.unknown ? 'true' : undefined}
          className="[overflow-wrap:anywhere]">
          {i > 0 && '· '}{t(`or.sig.${r.key}.label`)} <span className="tabular-nums font-medium text-foreground/80">{r.text}</span>
          {r.unknown && <span className="sr-only"> ({t('or.mon.atTickUnknown')})</span>}
        </span>
      ))}
    </span>
  )
}
