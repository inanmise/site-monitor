import { Atom } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import WidgetCard from './WidgetCard.jsx'
import { useWidgetData } from './useWidgetData.js'
import { Empty, Tile, fetchPqcOverview, linkTo } from './widgetParts.jsx'
import { pqcSummary } from './pqcSummaryModel.js'
import { allLink } from '../pqc/pqcPageModel.js'

const TILES = [
  { level: 'CRITICAL', key: 'critical', tone: (n) => (n ? 'danger' : 'muted') },
  { level: 'RISK', key: 'risk', tone: (n) => (n ? 'warning' : 'muted') },
  { level: 'PARTIAL', key: 'partial', tone: () => 'muted' },
  { level: 'READY', key: 'ready', tone: (n) => (n ? 'success' : 'muted') },
  { level: 'UNKNOWN', key: 'unknown', tone: () => 'muted' },
]

/**
 * "Kuantum geçişi" kutusu (2026-12-12, paket G1): kendi kapsamımdaki sertifikaların hazırlık seviyeleri ve kurala kalan gün.
 * Kaynak Kuantum Geçişi sayfasıyla aynı uç; kutucuk Tüm Sertifikalar'ı o seviyeyle açar (sayfanın bağlantı kuralı). Renkli
 * panel: kritik sertifika sayısı. Yetki yok / eski sürüm / kararlaştırılmış seviye yok → gri, asla yeşil.
 */
export function PqcSummaryWidget({ frame, refreshKey }) {
  const t = useT()
  const { data, loading, error, at } = useWidgetData(fetchPqcOverview, { refreshKey })
  const s = pqcSummary(data)
  const known = s.state === 'ok'
  const toneLabel = s.state === 'hidden' ? t('mydash.noAccess')
    : s.state === 'unsupported' ? t('mydash.or.unsupportedShort')
      : s.state === 'nodata' ? t('mydash.pqc.noData')
        : s.critical > 0 ? t('mydash.pqc.criticalCount', s.critical)
          : s.risk > 0 ? t('mydash.pqc.riskCount', s.risk)
            : t('mydash.pqc.noCritical')
  const open = linkTo(frame, 'quantum')
  return (
    <WidgetCard frame={frame} Icon={Atom} title={t('mydash.w.pqc_summary')} tab="quantum"
      loading={loading} error={error} at={at} tone={s.tone} toneLabel={toneLabel}
      stat={s.state === 'hidden' || s.state === 'unsupported' ? null : {
        value: known ? s.critical : '—', label: t('mydash.pqc.statLabel'),
        sub: known && s.daysLeft != null ? t('mydash.pqc.statSub', s.daysLeft, s.decided) : null,
        onClick: open, hint: t('mydash.linkHint'),
      }}>
      {s.state === 'hidden' ? <Empty tone="muted" text={t('mydash.noAccessBody')} tv={frame.tv} />
        : s.state === 'unsupported' ? <Empty tone="muted" text={t('mydash.pqc.unsupportedBody')} tv={frame.tv} />
          : (<>
            {s.daysLeft != null && (
              <p data-slot="mydash-pqc-days" className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">
                {s.daysLeft > 0 ? t('mydash.pqc.daysLeft', s.daysLeft) : t('mydash.pqc.ruleActive')}
              </p>
            )}
            <div className="grid min-w-0 grid-cols-2 gap-2 @md:grid-cols-5" data-slot="mydash-pqc-tiles">
              {TILES.map((x) => (
                <Tile key={x.level} value={known || x.level === 'UNKNOWN' ? s[x.key] : '—'} label={t(`mydash.pqc.lvl.${x.level}`)}
                  tone={known ? x.tone(s[x.key]) : 'muted'} tv={frame.tv} slot={`mydash-pqc-${x.key}`}
                  onClick={linkTo(frame, 'all', allLink({ level: x.level, scope: 'mine' }))} hint={t('mydash.linkHint')} />
              ))}
            </div>
            {s.state === 'nodata' && <Empty tone="muted" text={t('mydash.pqc.noDataBody')} tv={frame.tv} />}
          </>)}
    </WidgetCard>
  )
}

export const PQC_WIDGETS = {
  pqc_summary: { Icon: Atom, Component: PqcSummaryWidget },
}
