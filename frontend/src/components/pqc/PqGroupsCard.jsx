import { Radar } from 'lucide-react'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { cn } from '@/lib/utils'
import { groupsSummaryView } from './pqDeepModel.js'
import { pctOf } from './pqcPageModel.js'

/**
 * Kuantum Geçişi sayfası — anahtar değişimi grup matrisi dağılımı (paket K-A).
 * Sunucunun `pq_groups` özetinden; alan yoksa (eski sunucu) çizilmez. Bilinmeyen hiçbir zaman yeşil değildir:
 * yalnız "kabul etti" sayısı yeşil, "reddetti" / "bilinmiyor" nötr.
 */
function fmt(v, lang) {
  return v == null ? '—' : v.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR')
}

function GroupRow({ g, lang, t }) {
  const total = (g.yes ?? 0) + (g.no ?? 0) + (g.unknown ?? 0)
  const yesPct = pctOf(g.yes, total)
  const noPct = pctOf(g.no, total)
  return (
    <li data-slot="pqp-groups-row" data-group={g.name} className="flex min-w-0 flex-col gap-1">
      <div className="flex min-w-0 flex-wrap items-baseline justify-between gap-x-3 gap-y-0.5 text-sm">
        <span className="min-w-0 font-mono text-xs [overflow-wrap:anywhere]">{g.name}</span>
        <span className="min-w-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
          {t('pqp.pqg.counts', fmt(g.yes, lang), fmt(g.no, lang), fmt(g.unknown, lang))}
        </span>
      </div>
      <div className="flex h-1.5 w-full overflow-hidden rounded-full bg-muted" aria-hidden="true">
        {yesPct > 0 && <span className="block h-full bg-success" style={{ width: `${Math.max(1, yesPct)}%` }} />}
        {noPct > 0 && <span className="block h-full bg-muted-foreground/45" style={{ width: `${Math.max(1, noPct)}%` }} />}
      </div>
    </li>
  )
}

function Line({ slot, tone, children }) {
  return (
    <p data-slot={slot} className={cn('text-sm [overflow-wrap:anywhere]', tone === 'warning' ? 'text-warning' : tone === 'muted' && 'text-muted-foreground')}>
      {children}
    </p>
  )
}

export default function PqGroupsCard({ data, lang: langProp }) {
  const t = useT()
  const { lang: ctxLang } = useLanguage()
  const lang = langProp || ctxLang
  const v = groupsSummaryView(data)
  if (!v) return null
  const any = (v.measured ?? 0) + (v.stale ?? 0) > 0
  return (
    <Card data-slot="pqp-groups" className="min-w-0 @3xl/pqp:col-span-2">
      <CardHeader>
        <CardTitle className="flex items-center gap-2 text-base"><Radar className="size-4" aria-hidden="true" />{t('pqp.pqg.title')}</CardTitle>
        <CardDescription>{t('pqp.pqg.desc')}</CardDescription>
      </CardHeader>
      <CardContent className="flex flex-col gap-4">
        <p data-slot="pqp-groups-coverage" className="text-sm text-muted-foreground [overflow-wrap:anywhere]">
          {t('pqp.pqg.coverage', fmt(v.measured, lang), fmt(v.stale, lang), fmt(v.notMeasured, lang))}
        </p>
        {!any ? (
          <p data-slot="pqp-groups-none" className="text-sm text-muted-foreground">{t('pqp.pqg.none')}</p>
        ) : (
          <>
            <ul className="grid gap-3 @3xl/pqp:grid-cols-2">
              {v.groups.map((g) => <GroupRow key={g.name} g={g} lang={lang} t={t} />)}
            </ul>
            <div className="flex flex-col gap-1.5">
              {(v.noTls13 ?? 0) > 0 && (
                <Line slot="pqp-groups-notls13" tone="muted">{t('pqp.pqg.noTls13', fmt(v.noTls13, lang))}</Line>
              )}
              <Line slot="pqp-groups-draft" tone={(v.draft ?? 0) > 0 ? 'warning' : 'muted'}>
                {t('pqp.pqg.draft', fmt(v.draft, lang), fmt(v.draftOnly, lang))}
              </Line>
              <Line slot="pqp-groups-hrr" tone="muted">{t('pqp.pqg.hrr', fmt(v.hrr, lang))}</Line>
              <Line slot="pqp-groups-nodes" tone={(v.nodes.someRisk ?? 0) > 0 ? 'warning' : 'muted'}>
                {t('pqp.pqg.nodes', fmt(v.nodes.measured, lang), fmt(v.nodes.allReady, lang), fmt(v.nodes.someRisk, lang),
                  fmt(v.nodes.someUnknown, lang))}
              </Line>
              {(v.nodes.proxy ?? 0) > 0 && (
                <Line slot="pqp-groups-proxy" tone="muted">{t('pqp.pqg.proxy', fmt(v.nodes.proxy, lang))}</Line>
              )}
            </div>
          </>
        )}
      </CardContent>
    </Card>
  )
}
