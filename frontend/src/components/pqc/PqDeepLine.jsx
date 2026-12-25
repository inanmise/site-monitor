import { cn } from '@/lib/utils'
import { deepParts } from './pqDeepModel.js'

const TONE = {
  warn: 'text-warning',
  ok: 'text-success',
  unknown: 'text-muted-foreground italic',
  muted: 'text-muted-foreground',
}

/**
 * Paket K-A — toplu tarama / tedarikçi satırında derin ölçümün tek satırlık özeti (kabul edilen PQ grupları, eski
 * taslak, HRR, düğümler). Veri yoksa (eski sunucu / ölçülmedi) hiçbir şey çizmez. Ad ve adresler sarılır, kesilmez.
 */
export default function PqDeepLine({ row, t, className }) {
  const parts = deepParts(row)
  if (parts.length === 0) return null
  return (
    <span data-slot="pq-deep-line" className={cn('flex min-w-0 flex-wrap gap-x-2 gap-y-0.5 text-xs [overflow-wrap:anywhere]', className)}>
      {parts.map((p) => (
        <span key={p.key} data-slot="pq-deep-part" data-key={p.key} data-tone={p.tone} className={TONE[p.tone] || TONE.muted}>
          {t(p.key, ...p.args)}
        </span>
      ))}
    </span>
  )
}
