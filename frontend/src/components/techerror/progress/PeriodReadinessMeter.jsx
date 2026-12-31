/**
 * Kanal listesinde dönem raporunun doluluğu (2026-12-25, UX paketi A — kullanıcı onayı: "kanal listesinde hazırlık yüzdesi").
 * Veri sunucudan (`overview` → `period_report.readiness {filled, total}`, eklemeli; kural `TechErrorReadiness.java` = JS
 * `reportProgress`). Rapor yoksa / alan yoksa (eski sunucu) / ölçü bilinmezse HİÇBİR ŞEY çizilmez — "boş" ya da "tamam"
 * denmez. Çubuk her zaman NÖTR (`bg-primary`): dolu olmak raporun gönderilmeye hazır olduğu anlamına gelmez (uyarılar, alıcılar
 * burada bilinmez) — yeşil yalnız düzenleyicideki hazırlık çipinde.
 *
 * Test kancaları: `te-channel-readiness` (+ `data-percent`, `data-filled`, `data-total`), `te-channel-readiness-text`.
 */
import { memo } from 'react'
import { useT } from '../../../i18n/index.jsx'
import { Progress } from '@/components/shadcn/progress'
import { channelReadiness } from './progressModel.js'

function PeriodReadinessMeterImpl({ filled, total, percent, name }) {
  const t = useT()
  return (
    <div data-slot="te-channel-readiness" data-percent={percent} data-filled={filled} data-total={total}
      className="flex w-full min-w-0 max-w-56 flex-col gap-1">
      <span className="text-xs text-muted-foreground tabular-nums [overflow-wrap:anywhere]" data-slot="te-channel-readiness-text">
        {t('te.chr.text', percent, filled, total)}
      </span>
      <Progress value={percent} max={100} aria-label={t('te.chr.aria', name || '')} className="h-1.5 bg-muted"
        indicatorClassName="bg-primary" />
    </div>
  )
}
const PeriodReadinessMeterLeaf = memo(PeriodReadinessMeterImpl)

/** Satır / kart için sarmalayıcı: dönem raporunun doluluğu yoksa null. İlkel değerlerle yaprağı çağırır. */
export default function PeriodReadinessMeter({ ch }) {
  const r = channelReadiness(ch?.period_report)
  if (!r) return null
  return <PeriodReadinessMeterLeaf filled={r.filled} total={r.total} percent={r.percent} name={ch?.name} />
}
