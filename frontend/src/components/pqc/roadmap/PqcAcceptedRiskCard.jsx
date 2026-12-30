import { ClipboardList, ShieldCheck } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { cn } from '@/lib/utils'
import { navigateTo } from '../../../utils/navigate.js'
import { PQC_LEVELS, PQC_TONE } from '../pqcModel.js'
import { exceptionState } from './pqcRoadmapModel.js'
import { TONE_CLASS, fmtDay, fmtNum } from './roadmapFormat.js'

const STATE_TONE = { expired: 'warning', soon: 'warning', active: 'info', unknown: 'neutral' }

const n = (v) => (typeof v === 'number' && Number.isFinite(v) ? v : null)

/**
 * Kuantum geçişi paket K-D — kabul edilmiş risk özeti (2026-12-24). Özetin `accepted_risk` bloğu: bitmemiş istisnası
 * olan sertifikalar AYRI sayılır (nötr, asla yeşil / hazır değil), seviye dağılımı ölçülen seviyeyle, ilk 10 kayıt (bitişi
 * en yakın önce) sorumlu + bitiş günüyle. `exceptions_unavailable` → "okunamadı" (sayılar bilinmiyor); blok yoksa (eski
 * sunucu) kart çizilmez. "Kayıt defterini aç" tüm kayıtları açar.
 *
 * <p>Test kancaları: `pqp-accepted` (+ `data-state` ok | empty | unavailable), `pqp-accepted-count`, `pqp-accepted-item`
 * (+ `data-state`), `pqp-accepted-expired`, `pqp-accepted-ready`, `pqp-accepted-more`, `pqp-accepted-open`.
 */
export default function PqcAcceptedRiskCard({ data, lang, t, onOpenRegister }) {
  const unavailable = data?.exceptions_unavailable === true
  const block = data?.accepted_risk && typeof data.accepted_risk === 'object' ? data.accepted_risk : null
  if (!unavailable && !block) return null
  const count = unavailable ? null : n(block.count)
  const expired = unavailable ? null : n(block.expired)
  const ready = unavailable ? null : n(block.no_longer_needed)
  const items = !unavailable && Array.isArray(block.items) ? block.items : []
  const total = n(block?.items_total) ?? items.length
  const byLevel = !unavailable && block.by_level && typeof block.by_level === 'object' ? block.by_level : {}
  const empty = !unavailable && count === 0 && !expired && !ready
  const state = unavailable ? 'unavailable' : empty ? 'empty' : 'ok'
  const openBtn = onOpenRegister ? (
    <Button type="button" variant="outline" size="sm" data-slot="pqp-accepted-open"
      className="h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10" onClick={onOpenRegister}>
      <ClipboardList aria-hidden="true" />{t('pqx.card.open')}
    </Button>
  ) : null

  return (
    <Card data-slot="pqp-accepted" data-state={state} className="min-w-0">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base">
          <ShieldCheck className="size-5 text-muted-foreground" aria-hidden="true" />{t('pqx.card.title')}
        </CardTitle>
        <CardDescription className="[overflow-wrap:anywhere]">{t('pqx.card.desc')}</CardDescription>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-3">
        {unavailable && (
          <p role="status" className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('pqx.card.unavailable')}</p>
        )}
        {!unavailable && (
          <div className="flex min-w-0 flex-wrap items-center gap-x-4 gap-y-2">
            <span data-slot="pqp-accepted-count" className="text-2xl font-semibold tabular-nums">{fmtNum(count, lang)}</span>
            <span className="text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('pqx.card.countLabel')}</span>
            {PQC_LEVELS.filter((l) => n(byLevel[l]) > 0).map((l) => (
              <Badge key={l} variant="outline" className={cn('h-auto whitespace-normal rounded-md', PQC_TONE[l])}>
                {t(`pqc.short.${l}`)} · {fmtNum(byLevel[l], lang)}
              </Badge>
            ))}
          </div>
        )}
        {!unavailable && expired > 0 && (
          <p data-slot="pqp-accepted-expired" className="m-0 rounded-md border border-warning/40 bg-warning/10 px-3 py-2 text-sm text-warning [overflow-wrap:anywhere]">
            {t(expired === 1 ? 'pqx.card.expired.one' : 'pqx.card.expired', fmtNum(expired, lang))}
          </p>
        )}
        {!unavailable && ready > 0 && (
          <p data-slot="pqp-accepted-ready" className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">
            {t(ready === 1 ? 'pqx.card.ready.one' : 'pqx.card.ready', fmtNum(ready, lang))}
          </p>
        )}
        {empty && <p className="m-0 text-sm text-muted-foreground">{t('pqx.card.empty')}</p>}
        {items.length > 0 && (
          <ul className="m-0 flex list-none flex-col gap-2 p-0">
            {items.map((it) => {
              const st = exceptionState(it, null)
              return (
                <li key={String(it.inventory_id ?? it.domain)} data-slot="pqp-accepted-item" data-state={st}
                  className="flex min-w-0 flex-wrap items-start justify-between gap-2 rounded-lg border px-3 py-2">
                  <div className="flex min-w-0 flex-1 basis-56 flex-col gap-0.5">
                    <Button type="button" variant="link"
                      className="h-auto min-h-6 justify-start whitespace-normal p-0 text-left font-mono text-sm [overflow-wrap:anywhere] pointer-coarse:min-h-10"
                      onClick={() => navigateTo('dashboard', { domain: it.domain, open: 'cert' })}>
                      {it.domain}{it.port && it.port !== 443 ? `:${it.port}` : ''}
                    </Button>
                    <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                      {(it.team_name || t('pqx.teamless'))} · {t('pqx.card.owner', it.owner_name || t('pqx.f.ownerUnnamed'))}
                      {it.owner_active === false ? ` · ${t('pqx.f.ownerInactive')}` : ''}
                    </span>
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5">
                    {it.level && (
                      <Badge variant="outline" className={cn('h-auto whitespace-normal rounded-md', PQC_TONE[it.level])}>
                        {t(`pqc.short.${it.level}`)}
                      </Badge>
                    )}
                    <Badge variant="outline" className={cn('h-auto whitespace-normal rounded-md', TONE_CLASS[STATE_TONE[st]])}>
                      {t('pqx.card.until', fmtDay(it.end_date, lang))}
                    </Badge>
                  </div>
                </li>
              )
            })}
          </ul>
        )}
        {total > items.length && (
          <p data-slot="pqp-accepted-more" className="m-0 text-xs text-muted-foreground">
            {t('pqx.card.more', fmtNum(total - items.length, lang))}
          </p>
        )}
        {openBtn && <div className="flex flex-wrap gap-2">{openBtn}</div>}
      </CardContent>
    </Card>
  )
}
