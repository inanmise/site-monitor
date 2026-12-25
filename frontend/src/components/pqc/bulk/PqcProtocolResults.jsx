import { memo, useMemo, useState } from 'react'
import { Download, FileSpreadsheet, FileText } from 'lucide-react'
import { useElementWidth } from '../../../hooks/useElementWidth.js'
import { importWithDeadline } from '../../../utils/importWithDeadline.js'
import { clientFailure } from '../../../utils/errorMessages.js'
import { downloadBlob } from '../../../utils/csvExport.js'
import { useToast } from '../../ui/Toast.jsx'
import { Button } from '@/components/shadcn/button'
import { DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuTrigger } from '@/components/shadcn/dropdown-menu'
import { Input } from '@/components/shadcn/input'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import {
  PROTO_KINDS, PROTO_VERDICTS, VERDICT_TONE, countVerdicts, filterProtocols, protocolCsv, protocolExportRows, verdictOf,
} from './pqcProtocolModel.js'
import { ProtoDetail, ProtoHost, ProtoKex, ProtoVerdict } from './PqcProtocolParts.jsx'

/** Tablo ancak kapsayıcı bu genişlikteyse; altında kartlar (jsdom genişliği 0 → tablo). */
export const PQP_PROTO_TABLE_MIN_PX = 760

function exportName(ext) {
  const d = new Date()
  const p = (n) => String(n).padStart(2, '0')
  return `quantum-ssh-mail-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}.${ext}`
}

/**
 * Kuantum geçişi paket K-B (2026-12-24) — toplu taramanın SSH ve e-posta (MX) sonuçları. Kendi kararları vardır; PQC
 * sertifika seviyesine karışmaz, envantere eklenmez. Süzgeç (tür / karar), arama, tablo ya da kart, ayrı CSV / Excel.
 */
export default function PqcProtocolResults({ results, t }) {
  const toast = useToast()
  const [kind, setKind] = useState('all')
  const [verdict, setVerdict] = useState('all')
  const [q, setQ] = useState('')
  const [exporting, setExporting] = useState(false)
  const [wrapRef, width] = useElementWidth()
  const kinds = useMemo(() => PROTO_KINDS.filter((k) => results.some((r) => r.kind === k)), [results])
  const effKind = kind === 'all' || kinds.includes(kind) ? kind : 'all'
  const counts = useMemo(() => countVerdicts(results, effKind === 'all' ? null : effKind), [results, effKind])
  const rows = useMemo(() => filterProtocols(results, { kind: effKind, verdict, q }), [results, effKind, verdict, q])
  const table = width === 0 || width >= PQP_PROTO_TABLE_MIN_PX
  const kindTotal = effKind === 'all' ? results.length : results.filter((r) => r.kind === effKind).length

  const exportCsv = () => {
    const ok = downloadBlob(exportName('csv'), new Blob([protocolCsv(protocolExportRows(results, t))], { type: 'text/csv;charset=utf-8' }))
    if (ok === false) toast.error(t('pqb.x.failed'))
  }
  const exportXlsx = async () => {
    if (exporting) return
    setExporting(true)
    try {
      const mod = await importWithDeadline(() => import('./pqcBulkExport.js'))
      if (mod.exportProtocolXlsx(protocolExportRows(results, t), t) === false) toast.error(t('pqb.x.failed'))
    } catch (e) {
      toast.error(clientFailure(e, t).message)
    } finally {
      setExporting(false)
    }
  }

  return (
    <section ref={wrapRef} aria-labelledby="pqp-proto-title" className="flex min-w-0 flex-col gap-3 border-t pt-3" data-slot="pqp-proto">
      <div className="flex min-w-0 flex-col gap-1">
        <h3 id="pqp-proto-title" className="m-0 text-base font-semibold">{t('pqp.proto.title')}</h3>
        <p className="m-0 text-sm text-muted-foreground">{t('pqp.proto.desc')}</p>
      </div>
      {kinds.length > 1 && (
        <div className="flex flex-wrap gap-2" role="group" aria-label={t('pqp.proto.kindFilter')} data-slot="pqp-proto-kinds">
          {['all', ...kinds].map((k) => (
            <Button key={k} variant={effKind === k ? 'secondary' : 'outline'} size="sm" aria-pressed={effKind === k}
              data-slot="pqp-proto-kind-chip" data-kind={k} onClick={() => setKind(k)}
              className="h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10">
              {k === 'all' ? t('pqb.all') : t(`pqp.proto.kind.${k}`)} · {k === 'all' ? results.length : results.filter((r) => r.kind === k).length}
            </Button>
          ))}
        </div>
      )}
      <div className="flex flex-wrap gap-2" role="group" aria-label={t('pqp.proto.verdictFilter')} data-slot="pqp-proto-chips">
        {['all', ...PROTO_VERDICTS].map((v) => {
          const n = v === 'all' ? kindTotal : counts[v]
          if (v !== 'all' && n === 0) return null
          return (
            <Button key={v} variant={verdict === v ? 'secondary' : 'outline'} size="sm" aria-pressed={verdict === v}
              data-slot="pqp-proto-chip" data-verdict={v} onClick={() => setVerdict(v)}
              className={cn('h-auto min-h-8 whitespace-normal pointer-coarse:min-h-10', v !== 'all' && verdict === v && VERDICT_TONE[v])}>
              {v === 'all' ? t('pqb.all') : t(`pqp.proto.short.${v}`)} · {n}
            </Button>
          )
        })}
      </div>
      <div className="flex flex-wrap items-center gap-2">
        <Input type="search" value={q} onChange={(e) => setQ(e.target.value)} placeholder={t('pqp.proto.search')}
          aria-label={t('pqp.proto.search')} data-slot="pqp-proto-search" className="w-full sm:w-72" />
        <div className="ms-auto">
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button variant="outline" data-slot="pqp-proto-export" aria-busy={exporting || undefined}>
                <Download aria-hidden="true" />{t('pqb.export')}
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end">
              <DropdownMenuItem data-slot="pqp-proto-export-csv" onSelect={exportCsv}><FileText aria-hidden="true" />CSV</DropdownMenuItem>
              <DropdownMenuItem data-slot="pqp-proto-export-xlsx" onSelect={exportXlsx}><FileSpreadsheet aria-hidden="true" />Excel</DropdownMenuItem>
            </DropdownMenuContent>
          </DropdownMenu>
        </div>
      </div>
      {rows.length === 0 ? (
        <p className="m-0 text-sm text-muted-foreground" data-slot="pqp-proto-empty">{t('pqb.filterEmpty')}</p>
      ) : table ? (
        <Table data-slot="pqp-proto-table" className="table-fixed">
          <TableHeader>
            <TableRow>
              <TableHead className="w-[26%] whitespace-normal">{t('pqp.proto.col.host')}</TableHead>
              <TableHead className="w-[16%] whitespace-normal">{t('pqp.proto.col.verdict')}</TableHead>
              <TableHead className="w-[32%] whitespace-normal">{t('pqp.proto.col.kex')}</TableHead>
              <TableHead className="w-[26%] whitespace-normal">{t('pqp.proto.col.detail')}</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {rows.map((r) => <ProtoRow key={r.i} r={r} t={t} />)}
          </TableBody>
        </Table>
      ) : (
        <ul className="m-0 grid list-none gap-2 p-0 @xl/pqb:grid-cols-2" data-slot="pqp-proto-cards">
          {rows.map((r) => <ProtoCard key={r.i} r={r} t={t} />)}
        </ul>
      )}
    </section>
  )
}

const ProtoRow = memo(function ProtoRow({ r, t }) {
  return (
    <TableRow data-slot="pqp-proto-row" data-kind={r.kind} data-verdict={verdictOf(r)} data-status={r.status}>
      <TableCell className="whitespace-normal"><ProtoHost r={r} t={t} /></TableCell>
      <TableCell className="whitespace-normal"><ProtoVerdict r={r} t={t} /></TableCell>
      <TableCell className="whitespace-normal"><ProtoKex r={r} t={t} /></TableCell>
      <TableCell className="whitespace-normal"><ProtoDetail r={r} t={t} /></TableCell>
    </TableRow>
  )
})

const ProtoCard = memo(function ProtoCard({ r, t }) {
  return (
    <li data-slot="pqp-proto-card" data-kind={r.kind} data-verdict={verdictOf(r)} data-status={r.status}
      className="flex min-w-0 flex-col gap-2 rounded-lg border bg-card p-3">
      <div className="flex min-w-0 flex-wrap items-start justify-between gap-2">
        <ProtoHost r={r} t={t} />
        <ProtoVerdict r={r} t={t} />
      </div>
      <dl className="m-0 grid grid-cols-1 gap-y-1 text-sm">
        <dt className="text-xs text-muted-foreground">{t('pqp.proto.col.kex')}</dt>
        <dd className="m-0 min-w-0"><ProtoKex r={r} t={t} /></dd>
        <dt className="text-xs text-muted-foreground">{t('pqp.proto.col.detail')}</dt>
        <dd className="m-0 min-w-0"><ProtoDetail r={r} t={t} /></dd>
      </dl>
    </li>
  )
})
