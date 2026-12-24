import { KeyRound, Mail, ShieldCheck } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { cn } from '@/lib/utils'
import {
  VERDICT_TONE, failureKey, failureOf, hostLabel, kindKey, kindOf, mxRowsOf, normalizeVerdict, verdictKey, verdictOf,
} from './pqcProtocolModel.js'
import { unmeasuredKey, whyKey } from './pqcBulkModel.js'

/**
 * Kuantum geçişi paket K-B (2026-12-24) — SSH ve e-posta (MX) denetim sonuçlarının ortak yapı taşları: karar rozeti, tür
 * etiketi, ayrıntı satırları. Bilinmeyen karar gri (asla yeşil değil); adlar sararak tam görünür (kesilmez).
 */

const KIND_ICON = { tls: ShieldCheck, ssh: KeyRound, mail: Mail }

/** Karar rozeti — `short` ise kısa ad (şerit / sayaç), değilse tam ad. */
export function VerdictBadge({ verdict, t, short = false, className = '' }) {
  const v = normalizeVerdict(verdict)
  return (
    <Badge variant="outline" data-slot="pqp-proto-verdict" data-verdict={v}
      className={cn('w-fit rounded-md overflow-visible whitespace-normal', VERDICT_TONE[v], className)}>
      {t(short ? `pqp.proto.short.${v}` : verdictKey(v))}
    </Badge>
  )
}

/** Denetim türü etiketi (TLS / SSH / E-posta). */
export function KindChip({ kind, t }) {
  const k = kindOf({ kind })
  const Icon = KIND_ICON[k] || ShieldCheck
  return (
    <Badge variant="outline" data-slot="pqp-proto-kind" data-kind={k}
      className="w-fit gap-1 rounded-md overflow-visible whitespace-normal border-border bg-muted text-foreground">
      <Icon aria-hidden="true" className="size-3" />{t(kindKey(k))}
    </Badge>
  )
}

/** Ana bilgisayar hücresi: tür etiketi + ad (varsayılan port yazılmaz, e-postada yalnız alan adı). */
export function ProtoHost({ r, t }) {
  return (
    <div className="flex min-w-0 flex-col items-start gap-1">
      <KindChip kind={r.kind} t={t} />
      <span className="font-medium [overflow-wrap:anywhere]" data-slot="pqp-proto-host">{hostLabel(r)}</span>
    </div>
  )
}

function listText(l) {
  return Array.isArray(l) ? l.filter((x) => typeof x === 'string' && x) : []
}

/** Ölçülemedi / taranmadı / zaman aşımı satırı (sunucunun nedeni + bizim başarısızlık kodu). */
export function ProtoProblem({ r, t }) {
  const f = failureOf(r)
  const key = unmeasuredKey(r)
  if (!f && !key) return null
  return (
    <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="pqp-proto-problem"
      data-failure={f || undefined} data-status={r.status}>
      {f ? t(failureKey(f)) : t(key)}{!f && r.reason ? ` — ${t(whyKey(r.reason))}` : ''}
    </p>
  )
}

/** Anahtar değişimi hücresi — SSH: hibrit adlar ya da "sunulmuyor"; e-posta: MX sunucuları satır satır. */
export function ProtoKex({ r, t }) {
  if (r.kind === 'mail') return <MxList r={r} t={t} />
  if (r.status !== 'ok' || failureOf(r)) return <span className="text-sm text-muted-foreground">—</span>
  const pq = listText(r.pq_kex)
  return (
    <div className="flex min-w-0 flex-col gap-0.5 text-sm" data-slot="pqp-proto-kex">
      {pq.length > 0
        ? <span className="[overflow-wrap:anywhere]" data-slot="pqp-proto-pq">{pq.join(', ')}</span>
        : <span className="text-warning" data-slot="pqp-proto-nopq">{t('pqp.proto.noPq')}</span>}
      {r.proto_version && <span className="text-xs text-muted-foreground">{t('pqp.proto.protoVersion', r.proto_version)}</span>}
    </div>
  )
}

/** E-posta: MX sunucuları (sunucu sırası, en çok 10) — her birinin kararı, grubu ya da neden ölçülemediği. */
export function MxList({ r, t }) {
  const mx = mxRowsOf(r)
  if (mx.length === 0) return <span className="text-sm text-muted-foreground">—</span>
  return (
    <ul className="m-0 flex list-none flex-col gap-1 p-0 text-sm" data-slot="pqp-proto-mx">
      {mx.map((m, i) => (
        <li key={`${m.host}-${i}`} className="flex min-w-0 flex-wrap items-center gap-1.5" data-slot="pqp-proto-mx-row"
          data-verdict={m.verdict}>
          <span className="min-w-0 [overflow-wrap:anywhere]">{m.host}</span>
          <VerdictBadge verdict={m.verdict} t={t} short className="text-[11px]" />
          {m.group && <span className="text-xs text-muted-foreground">{t('pqp.proto.mxGroup', m.group)}</span>}
          {m.tls13 === false && <span className="text-xs text-warning">{t('pqp.proto.mxNoTls13')}</span>}
          {(m.notScanned || m.failure) && (
            <span className="basis-full text-xs text-muted-foreground [overflow-wrap:anywhere]">
              {t(failureKey(m.notScanned || m.failure))}
            </span>
          )}
        </li>
      ))}
    </ul>
  )
}

/** Ayrıntı hücresi — SSH: yazılım, zayıf algoritmalar (bilgi); e-posta: ölçülen MX sayısı. Sorun satırı her iki türde. */
export function ProtoDetail({ r, t }) {
  const parts = []
  if (r.kind === 'ssh' && r.status === 'ok' && !failureOf(r)) {
    if (r.software) parts.push(<span key="sw" className="[overflow-wrap:anywhere]" data-slot="pqp-proto-software">{t('pqp.proto.software', r.software)}</span>)
    const weak = listText(r.weak)
    if (weak.length) {
      parts.push(<span key="weak" className="text-muted-foreground [overflow-wrap:anywhere]" data-slot="pqp-proto-weak">
        {t('pqp.proto.weak', weak.join(', '))}</span>)
    }
  }
  if (r.kind === 'mail' && Number.isFinite(r.mx_total) && r.mx_total > 0) {
    parts.push(<span key="mx" data-slot="pqp-proto-mx-count">
      {t(r.mx_truncated === true ? 'pqp.proto.mxMeasuredCut' : 'pqp.proto.mxMeasured', r.mx_measured ?? 0, r.mx_total)}</span>)
  }
  return (
    <div className="flex min-w-0 flex-col gap-0.5 text-sm">
      {parts}
      <ProtoProblem r={r} t={t} />
      {parts.length === 0 && !failureOf(r) && !unmeasuredKey(r) && <span className="text-muted-foreground">—</span>}
    </div>
  )
}

/** Satırın karar rozeti (tablo / kart). */
export function ProtoVerdict({ r, t }) {
  return <VerdictBadge verdict={verdictOf(r)} t={t} />
}
