import { Hourglass, Pin, RefreshCcw } from 'lucide-react'
import { useElementWidth } from '../../hooks/useElementWidth.js'
import { usePagination } from '../../hooks/usePagination.js'
import { PAGINATION_PRESETS } from '../../hooks/paginationPresets.js'
import { navigateTo } from '../../utils/navigate.js'
import PaginationBar from '../ui/PaginationBar.jsx'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import { num } from './pqcPageModel.js'
import { GuidanceLine, kcDate } from './PqcGuidance.jsx'
import {
  LIFETIME_REGIMES, MANUAL_REASONS, lifetimeTone, lifetimeView, pinnedView, renewalsText, rowBadges, trapView,
} from './pqcRenewalModel.js'

export { GuidanceLine, kcDate }

/**
 * Kuantum geçişi paket K-C (2026-12-24): "Yenilendi, hâlâ etkilenen" kartı (yenileme tuzağı + veren CA rehberi +
 * sabitleme uyarısı), "Sertifika ömrü hazırlığı" kartı (200 / 100 / 47 gün) ve eylem satırı rozetleri. Sayılar sunucudan
 * (`/api/pqc/overview` `renewal_trap`, `lifetime`, `pinned_affected`); blok yoksa (eski sunucu) kart çizilmez.
 * Bilinmeyen asla 0 ya da yeşil değil; adlar sarar, kesilmez.
 *
 * <p>Test kancaları: `pqp-kc-trap` (+ `data-state` ok | unavailable | empty, `data-tone`), `pqp-kc-trap-count`,
 * `pqp-kc-trap-candidates`, `pqp-kc-trap-notrenewed`, `pqp-kc-trap-notlatest`, `pqp-kc-trap-unknown`, `pqp-kc-trap-empty`,
 * `pqp-kc-issuer` (+ `data-code`), `pqp-kc-cutoff` (+ `data-tone`), `pqp-kc-trap-row`, `pqp-kc-history`,
 * `pqp-kc-pinned`, `pqp-kc-pinned-row`, `pqp-kc-lifetime` (+ `data-tone`, `data-partial`, `data-layout`),
 * `pqp-kc-regime` (+ `data-key`), `pqp-kc-work` (+ `data-key`), `pqp-kc-manual`, `pqp-kc-team`, `pqp-kc-manual-row`,
 * `pqp-kc-manual-renewals`,
 * `pqp-action-trap`, `pqp-action-pinned`, `pqp-action-guide`.
 */

/** Ömür kartının takım tablosu bu kap genişliğinden itibaren tablo, altında kart (10 sütun). */
export const KC_TEAM_TABLE_MIN_PX = 900
/** Takım tablosu ve elle yenilenen listesi: sayfalama çubuğu yalnız bu satır sayısının üstünde çizilir (`panel` ön ayarı). */
const TEAM_PAGE_MIN = PAGINATION_PRESETS.panel.sizeOptions[0]

const TONE = {
  warning: 'border-warning/40 bg-warning/5',
  info: '',
  neutral: '',
}

function fmtNum(v, lang) {
  const n = num(v)
  return n == null ? '—' : n.toLocaleString(lang === 'en' ? 'en-GB' : 'tr-TR')
}

const teamName = (t, r) => (r.teamId == null ? t('pqp.teamNone') : (r.teamName || t('pqp.teamUnnamed')))

function Tile({ label, value, slot, tone = 'neutral', sub = null }) {
  return (
    <div data-slot={slot} data-tone={tone}
      className={cn('flex min-w-0 flex-col gap-0.5 rounded-lg border p-3', TONE[tone])}>
      <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{label}</span>
      <span className="text-xl font-semibold tabular-nums">{value}</span>
      {sub && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{sub}</span>}
    </div>
  )
}

const openCert = (domain) => navigateTo('dashboard', { domain, open: 'cert' })

function DomainButton({ domain, port, slot }) {
  return (
    <Button variant="link" data-slot={slot}
      className="h-auto min-h-9 min-w-0 shrink pointer-coarse:min-h-10 justify-start whitespace-normal p-0 text-left font-mono text-sm [overflow-wrap:anywhere]"
      onClick={() => openCert(domain)}>
      {domain}{port && port !== 443 ? `:${port}` : ''}
    </Button>
  )
}

/** Yenileme tuzağı kartı (+ sabitleme uyarısı). Blok yoksa null. */
export function RenewalTrapCard({ data, lang, t }) {
  const v = trapView(data)
  const pin = pinnedView(data)
  if (!v) return null
  if (v.candidates === 0) {
    // Aday yok: sayaç kutuları anlamsız — kısa bir bilgi satırı (sabitleme uyarısı yine çizilir).
    return (
      <Card data-slot="pqp-kc-trap" data-state="empty" data-tone="neutral" className="min-w-0">
        <CardHeader>
          <CardTitle className="flex flex-wrap items-center gap-2 text-base">
            <RefreshCcw className="size-4" aria-hidden="true" />{t('pqp.kc.trapTitle')}
          </CardTitle>
        </CardHeader>
        <CardContent className="flex flex-col gap-4">
          <p data-slot="pqp-kc-trap-empty" className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">
            {t('pqp.kc.trapNoCandidates')}
          </p>
          {pin && (pin.count || 0) > 0 && <PinnedSection pin={pin} t={t} lang={lang} />}
        </CardContent>
      </Card>
    )
  }
  const state = v.unavailable ? 'unavailable' : 'ok'
  return (
    <Card data-slot="pqp-kc-trap" data-state={state} data-tone={v.tone} className={cn('min-w-0', TONE[v.tone])}>
      <CardHeader>
        <CardTitle className="flex flex-wrap items-center gap-2 text-base">
          <RefreshCcw className="size-4" aria-hidden="true" />{t('pqp.kc.trapTitle')}
        </CardTitle>
        <CardDescription>{t('pqp.kc.trapDesc')}</CardDescription>
        {v.historyDays != null && (
          <p data-slot="pqp-kc-history" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {t('pqp.kc.historyNote', fmtNum(v.historyDays, lang))}
          </p>
        )}
      </CardHeader>
      <CardContent className="flex flex-col gap-4">
        {v.unavailable && (
          <p role="status" data-slot="pqp-kc-trap-unavailable"
            className="m-0 rounded-md border bg-muted/40 px-3 py-2 text-sm text-muted-foreground [overflow-wrap:anywhere]">
            {t('pqp.kc.trapUnavailable', fmtNum(v.historyDays, lang))}
          </p>
        )}
        {/* Aday kutusu toplamdır; altındaki dört durum (yenilendi hâlâ etkilenen, yenilenmemiş, daha yeni görülen,
            bulunamayan) toplanınca adayı verir. */}
        <div className="grid min-w-0 grid-cols-2 gap-2 @3xl/pqp:grid-cols-5">
          <div className="col-span-2 grid min-w-0 @3xl/pqp:col-span-1">
            <Tile slot="pqp-kc-trap-candidates" label={t('pqp.kc.tileCandidates')} value={fmtNum(v.candidates, lang)} />
          </div>
          <Tile slot="pqp-kc-trap-count" label={t('pqp.kc.tileTraps')} value={fmtNum(v.count, lang)}
            tone={v.count == null ? 'neutral' : v.count > 0 ? 'warning' : 'neutral'} />
          <Tile slot="pqp-kc-trap-notrenewed" label={t('pqp.kc.tileNotRenewed')} value={fmtNum(v.notRenewed, lang)} />
          <Tile slot="pqp-kc-trap-notlatest" label={t('pqp.kc.tileNotLatest')} value={fmtNum(v.notLatest, lang)} />
          <Tile slot="pqp-kc-trap-unknown" label={t('pqp.kc.tileUnknown')} value={fmtNum(v.unknown, lang)} />
        </div>
        {v.count === 0 && v.candidates > 0 && (
          <p data-slot="pqp-kc-trap-none" className="m-0 text-sm text-muted-foreground">{t('pqp.kc.trapNone')}</p>
        )}
        {v.byIssuer.length > 0 && (
          <section className="flex min-w-0 flex-col gap-2" aria-labelledby="pqp-kc-issuers-title">
            <h3 id="pqp-kc-issuers-title" className="m-0 text-sm font-semibold">{t('pqp.kc.issuersTitle')}</h3>
            <ul className="m-0 grid list-none gap-2 p-0 @3xl/pqp:grid-cols-2">
              {v.byIssuer.map((r) => (
                <li key={r.key} data-slot="pqp-kc-issuer" data-code={r.guidance?.code || ''}
                  className="flex min-w-0 flex-col gap-1.5 rounded-lg border p-3">
                  <div className="flex min-w-0 items-start justify-between gap-3">
                    <span className="min-w-0 font-medium [overflow-wrap:anywhere]">{r.issuer || t('pqp.privUnknownCa')}</span>
                    <span className="shrink-0 text-xs tabular-nums text-muted-foreground">
                      {t('pqp.kc.issuerCounts', fmtNum(r.candidates, lang), fmtNum(r.traps, lang))}
                    </span>
                  </div>
                  <GuidanceLine guidance={r.guidance} t={t} lang={lang} />
                </li>
              ))}
            </ul>
            {v.byIssuerMore > 0 && (
              <p data-slot="pqp-kc-issuers-more" className="m-0 text-xs text-muted-foreground">{t('pqp.privMore', fmtNum(v.byIssuerMore, lang))}</p>
            )}
          </section>
        )}
        {v.top.length > 0 && (
          <section className="flex min-w-0 flex-col gap-2" aria-labelledby="pqp-kc-traps-title">
            <h3 id="pqp-kc-traps-title" className="m-0 text-sm font-semibold">{t('pqp.kc.trapListTitle')}</h3>
            <ul className="m-0 flex list-none flex-col divide-y p-0">
              {v.top.map((r) => (
                <li key={`${r.domain}:${r.port ?? ''}`} data-slot="pqp-kc-trap-row"
                  className="flex min-w-0 flex-col gap-1 py-2.5">
                  <div className="flex min-w-0 flex-wrap items-center gap-2">
                    <DomainButton domain={r.domain} port={r.port} slot="pqp-kc-trap-open" />
                    {r.pinned && (
                      <Badge variant="outline" data-slot="pqp-kc-trap-pinned"
                        className="h-auto overflow-visible rounded-md border-warning/40 whitespace-normal text-warning">
                        <Pin aria-hidden="true" />{t('pqp.kc.pinnedBadge')}
                      </Badge>
                    )}
                  </div>
                  <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                    {[teamName(t, r), r.tier != null ? t('pqp.tier', r.tier) : null, r.issuer].filter(Boolean).join(' · ')}
                  </span>
                  <span data-slot="pqp-kc-trap-renewed" className="text-xs [overflow-wrap:anywhere]">
                    {t('pqp.kc.renewedOn', kcDate(r.renewedAt, lang), kcDate(r.notAfter, lang))}
                  </span>
                  <GuidanceLine guidance={r.guidance} t={t} lang={lang} compact />
                </li>
              ))}
            </ul>
            {v.truncated && (
              <p data-slot="pqp-kc-trap-more" className="m-0 text-xs text-muted-foreground">
                {t('pqp.kc.listMore', fmtNum(v.top.length, lang), fmtNum(v.topTotal, lang))}
              </p>
            )}
          </section>
        )}
        {pin && (pin.count || 0) > 0 && <PinnedSection pin={pin} t={t} lang={lang} />}
      </CardContent>
    </Card>
  )
}

function PinnedSection({ pin, t, lang }) {
  return (
    <section data-slot="pqp-kc-pinned" aria-labelledby="pqp-kc-pinned-title"
      className="flex min-w-0 flex-col gap-2 rounded-lg border border-warning/40 bg-warning/5 p-3">
      <h3 id="pqp-kc-pinned-title" className="m-0 flex flex-wrap items-center gap-2 text-sm font-semibold text-warning">
        <Pin className="size-4" aria-hidden="true" />{t('pqp.kc.pinnedTitle', fmtNum(pin.count, lang))}
      </h3>
      <p className="m-0 text-xs leading-relaxed [overflow-wrap:anywhere]">{t('pqp.kc.pinnedBody')}</p>
      <ul className="m-0 flex list-none flex-col gap-1 p-0">
        {pin.top.map((r) => (
          <li key={`${r.domain}:${r.port ?? ''}`} data-slot="pqp-kc-pinned-row" className="flex min-w-0 flex-col gap-0.5">
            <DomainButton domain={r.domain} port={r.port} slot="pqp-kc-pinned-open" />
            <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
              {[teamName(t, r), r.issuer, ['INTERMEDIATE', 'ROOT', 'BOTH'].includes(r.link) ? t(`pqp.kc.ring.${r.link}`) : null].filter(Boolean).join(' · ')}
            </span>
          </li>
        ))}
      </ul>
      {pin.truncated && (
        <p className="m-0 text-xs text-muted-foreground">{t('pqp.kc.listMore', fmtNum(pin.top.length, lang), fmtNum(pin.count, lang))}</p>
      )}
    </section>
  )
}

/** "en az N" (bilinmeyen kayıt varken iş yükü alt sınır) ya da düz sayı; bilinmiyor → "—". */
function workText(t, v, lang, lowerBound) {
  if (v == null) return '—'
  return lowerBound ? t('pqp.kc.atLeast', fmtNum(v, lang)) : fmtNum(v, lang)
}

/** Sertifika ömrü hazırlığı kartı. Blok yoksa null. */
export function LifetimeCard({ data, lang, t }) {
  const v = lifetimeView(data)
  const [ref, width] = useElementWidth()
  const rows = v ? v.byTeam : []
  const pager = usePagination(rows, { listKey: 'pqp-kc-teams', preset: 'panel', resetDeps: [data?.scope] })
  const manualRows = v ? v.top : []
  const manualPager = usePagination(manualRows, { listKey: 'pqp-kc-manual', preset: 'panel', resetDeps: [data?.scope] })
  if (!v) return null
  const tone = lifetimeTone(v)
  const table = !width || width >= KC_TEAM_TABLE_MIN_PX
  const paged = rows.length > TEAM_PAGE_MIN
  const regimeLabel = (r) => t(r.inForce ? 'pqp.kc.regimeInForce' : 'pqp.kc.regimeFrom', r.days, kcDate(r.from, lang))
  const w = v.workload
  return (
    <Card data-slot="pqp-kc-lifetime" data-tone={tone} data-partial={v.partial ? 'true' : 'false'} className={cn('min-w-0', TONE[tone])}>
      <CardHeader>
        <CardTitle className="flex flex-wrap items-center gap-2 text-base">
          <Hourglass className="size-4" aria-hidden="true" />{t('pqp.kc.lifeTitle')}
          <Badge variant="secondary" data-slot="pqp-kc-estimate" className="h-auto overflow-visible rounded-md whitespace-normal">
            {t('pqp.kc.estimate')}
          </Badge>
        </CardTitle>
        <CardDescription>{t('pqp.kc.lifeDesc')}</CardDescription>
        {v.historyDays != null && (
          <p data-slot="pqp-kc-history" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
            {t('pqp.kc.historyNote', fmtNum(v.historyDays, lang))}
          </p>
        )}
      </CardHeader>
      <CardContent ref={ref} data-layout={table ? 'table' : 'cards'} className="flex flex-col gap-4">
        {v.partial && (
          <p role="status" data-slot="pqp-kc-life-partial"
            className="m-0 rounded-md border bg-muted/40 px-3 py-2 text-sm text-muted-foreground [overflow-wrap:anywhere]">
            {t('pqp.kc.lifePartial')}
          </p>
        )}
        <p data-slot="pqp-kc-life-scope" className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
          {t('pqp.kc.lifeScope', fmtNum(v.considered, lang), fmtNum(v.unknown, lang),
            fmtNum(v.excludedPrivate, lang), fmtNum(v.excludedUploaded, lang))}
        </p>
        {!v.known ? (
          <p data-slot="pqp-kc-life-none" className="m-0 text-sm text-muted-foreground">{t('pqp.kc.lifeNone')}</p>
        ) : (
          <>
            <div className="grid min-w-0 gap-2 @3xl/pqp:grid-cols-3">
              {v.regimes.map((r) => (
                <div key={r.key} data-slot="pqp-kc-regime" data-key={r.key}
                  data-tone={(r.over || 0) > 0 ? 'warning' : 'neutral'}
                  className={cn('flex min-w-0 flex-col gap-1 rounded-lg border p-3', (r.over || 0) > 0 && r.key !== 'r47' && TONE.warning)}>
                  <span className="text-sm font-semibold [overflow-wrap:anywhere]">{regimeLabel(r)}</span>
                  <span className="text-xs tabular-nums [overflow-wrap:anywhere]">
                    {t('pqp.kc.regimeFits', fmtNum(r.fits, lang), fmtNum(r.over, lang))}
                  </span>
                </div>
              ))}
            </div>
            <section className="flex min-w-0 flex-col gap-2" aria-labelledby="pqp-kc-work-title">
              <h3 id="pqp-kc-work-title" className="m-0 text-sm font-semibold">{t('pqp.kc.workTitle')}</h3>
              <div className="grid min-w-0 grid-cols-2 gap-2 @3xl/pqp:grid-cols-4">
                <Tile slot="pqp-kc-work" label={t('pqp.kc.workCurrent')} value={workText(t, w?.current, lang, v.lowerBound)} />
                {LIFETIME_REGIMES.map((r) => (
                  <Tile key={r.key} slot="pqp-kc-work" label={t('pqp.kc.workRegime', r.days)}
                    value={workText(t, w?.[r.key], lang, v.lowerBound)} />
                ))}
              </div>
              <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
                {t('pqp.kc.workNote', fmtNum(v.cadenceHistory, lang), fmtNum(v.cadenceValidity, lang))}
              </p>
            </section>
            <section data-slot="pqp-kc-manual" className="flex min-w-0 flex-col gap-1" aria-labelledby="pqp-kc-manual-title">
              <h3 id="pqp-kc-manual-title" className="m-0 text-sm font-semibold">
                {t('pqp.kc.manualTitle', fmtNum(v.manual.count, lang))}
              </h3>
              <p className="m-0 text-xs leading-relaxed text-muted-foreground [overflow-wrap:anywhere]">{t('pqp.kc.manualDesc')}</p>
              <ul className="m-0 flex list-none flex-wrap gap-x-4 gap-y-1 p-0 text-xs">
                <li data-slot="pqp-kc-manual-reason" data-code="LONG_VALIDITY">{t('pqp.kc.reason.LONG_VALIDITY')}: <span className="tabular-nums">{fmtNum(v.manual.longValidity, lang)}</span></li>
                <li data-slot="pqp-kc-manual-reason" data-code="IRREGULAR">{t('pqp.kc.reason.IRREGULAR')}: <span className="tabular-nums">{fmtNum(v.manual.irregular, lang)}</span></li>
                <li data-slot="pqp-kc-manual-reason" data-code="NO_HISTORY">{t('pqp.kc.reason.NO_HISTORY')}: <span className="tabular-nums">{fmtNum(v.manual.noHistory, lang)}</span></li>
              </ul>
            </section>
            {v.buckets.some((b) => (b.count || 0) > 0) && (
              <ul data-slot="pqp-kc-buckets" className="m-0 flex list-none flex-wrap gap-2 p-0" aria-label={t('pqp.kc.bucketsLabel')}>
                {v.buckets.map((b) => (
                  <li key={b.key} data-slot="pqp-kc-bucket" data-key={b.key}
                    className="rounded-md border px-2 py-1 text-xs tabular-nums">
                    {t(`pqp.kc.bucket.${b.key}`)}: {fmtNum(b.count, lang)}
                  </li>
                ))}
              </ul>
            )}
          </>
        )}
        {rows.length > 0 && (
          <section className="flex min-w-0 flex-col gap-2" aria-labelledby="pqp-kc-teams-title">
            <h3 id="pqp-kc-teams-title" className="m-0 text-sm font-semibold">{t('pqp.kc.teamsTitle')}</h3>
            {table ? (
              <Table className="table-fixed">
                <TableHeader>
                  <TableRow>
                    <TableHead className="w-[22%] whitespace-normal">{t('pqp.colTeam')}</TableHead>
                    <TableHead className="w-[8%] whitespace-normal text-right">{t('pqp.kc.colTotal')}</TableHead>
                    {LIFETIME_REGIMES.map((r) => (
                      <TableHead key={r.key} className="w-[8%] whitespace-normal text-right">{t('pqp.kc.colFits', r.days)}</TableHead>
                    ))}
                    <TableHead className="w-[8%] whitespace-normal text-right">{t('pqp.kc.colManual')}</TableHead>
                    <TableHead className="w-[8%] whitespace-normal text-right">{t('pqp.kc.colWorkNow')}</TableHead>
                    {LIFETIME_REGIMES.map((r) => (
                      <TableHead key={r.key} className="w-[8%] whitespace-normal text-right">{t('pqp.kc.colWork', r.days)}</TableHead>
                    ))}
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {pager.pageItems.map((r) => (
                    <TableRow key={r.key} data-slot="pqp-kc-team" data-team={r.teamId ?? ''}>
                      <TableCell className="whitespace-normal [overflow-wrap:anywhere]">{teamName(t, r)}</TableCell>
                      <TableCell className="text-right tabular-nums">
                        {fmtNum(r.total, lang)}{(r.unknown || 0) > 0 && <span className="block text-xs text-muted-foreground">{t('pqp.kc.unknownShort', fmtNum(r.unknown, lang))}</span>}
                      </TableCell>
                      {LIFETIME_REGIMES.map((g) => (
                        <TableCell key={g.key} className="text-right tabular-nums">{fmtNum(r.fits?.[g.key], lang)}</TableCell>
                      ))}
                      <TableCell className="text-right tabular-nums">{fmtNum(r.manual, lang)}</TableCell>
                      <TableCell className="text-right tabular-nums">{workText(t, r.workload?.current, lang, r.lowerBound)}</TableCell>
                      {LIFETIME_REGIMES.map((g) => (
                        <TableCell key={g.key} className="text-right tabular-nums">{workText(t, r.workload?.[g.key], lang, r.lowerBound)}</TableCell>
                      ))}
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            ) : (
              <ul className="m-0 grid list-none gap-2 p-0 @xl/pqp:grid-cols-2">
                {pager.pageItems.map((r) => (
                  <li key={r.key} data-slot="pqp-kc-team" data-team={r.teamId ?? ''}
                    className="flex min-w-0 flex-col gap-1.5 rounded-lg border p-3 text-xs">
                    <div className="flex min-w-0 items-start justify-between gap-2">
                      <span className="min-w-0 text-sm font-medium [overflow-wrap:anywhere]">{teamName(t, r)}</span>
                      <span className="shrink-0 tabular-nums text-muted-foreground">{fmtNum(r.total, lang)}</span>
                    </div>
                    {(r.unknown || 0) > 0 && (
                      <span className="text-muted-foreground">{t('pqp.kc.unknownShort', fmtNum(r.unknown, lang))}</span>
                    )}
                    <span className="[overflow-wrap:anywhere]">
                      {LIFETIME_REGIMES.map((g) => `${t('pqp.kc.colFits', g.days)}: ${fmtNum(r.fits?.[g.key], lang)}`).join(' · ')}
                    </span>
                    <span className="[overflow-wrap:anywhere]">{t('pqp.kc.colManual')}: {fmtNum(r.manual, lang)}</span>
                    <span className="[overflow-wrap:anywhere]">
                      {[`${t('pqp.kc.colWorkNow')}: ${workText(t, r.workload?.current, lang, r.lowerBound)}`,
                        ...LIFETIME_REGIMES.map((g) => `${t('pqp.kc.colWork', g.days)}: ${workText(t, r.workload?.[g.key], lang, r.lowerBound)}`)].join(' · ')}
                    </span>
                  </li>
                ))}
              </ul>
            )}
            {paged && <PaginationBar {...pager} />}
          </section>
        )}
        {v.top.length > 0 && (
          <section className="flex min-w-0 flex-col gap-2" aria-labelledby="pqp-kc-manual-list-title">
            <h3 id="pqp-kc-manual-list-title" className="m-0 text-sm font-semibold">{t('pqp.kc.manualListTitle')}</h3>
            <ul className="m-0 flex list-none flex-col divide-y p-0">
              {manualPager.pageItems.map((r) => (
                <li key={`${r.domain}:${r.port ?? ''}`} data-slot="pqp-kc-manual-row" className="flex min-w-0 flex-col gap-0.5 py-2">
                  <DomainButton domain={r.domain} port={r.port} slot="pqp-kc-manual-open" />
                  <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                    {[teamName(t, r), r.tier != null ? t('pqp.tier', r.tier) : null,
                      r.validityDays != null ? t('pqp.kc.validityDays', fmtNum(r.validityDays, lang)) : null].filter(Boolean).join(' · ')}
                  </span>
                  {r.renewals && (
                    <span data-slot="pqp-kc-manual-renewals" className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
                      {renewalsText(t, r.renewals, (n) => fmtNum(n, lang))}
                    </span>
                  )}
                  <span className="flex min-w-0 flex-wrap gap-1">
                    {r.reasons.filter((x) => MANUAL_REASONS.includes(x)).map((x) => (
                      <Badge key={x} variant="outline" data-slot="pqp-kc-manual-badge" data-code={x}
                        className="h-auto overflow-visible rounded-md whitespace-normal">{t(`pqp.kc.reason.${x}`)}</Badge>
                    ))}
                  </span>
                </li>
              ))}
            </ul>
            {manualRows.length > TEAM_PAGE_MIN && <PaginationBar {...manualPager} />}
            {v.truncated && (
              <p data-slot="pqp-kc-manual-more" className="m-0 text-xs text-muted-foreground">
                {t('pqp.kc.listMore', fmtNum(v.top.length, lang), fmtNum(v.topTotal, lang))}
              </p>
            )}
          </section>
        )}
      </CardContent>
    </Card>
  )
}

/** Eylem satırı rozetleri: "Yenilendi, hâlâ etkilenen", sabitleme uyarısı, veren CA rehberi. Alan yoksa hiçbir şey. */
export function RenewalRowBadges({ row, t, lang }) {
  const b = rowBadges(row)
  if (!b.trap && !b.pinned && !b.guidance) return null
  return (
    <div className="flex min-w-0 flex-col gap-1">
      {(b.trap || b.pinned) && (
        <span className="flex min-w-0 flex-wrap items-center gap-1">
          {b.trap && (
            <Badge variant="outline" data-slot="pqp-action-trap"
              title={b.renewedAt ? t('pqp.kc.renewedAtTitle', kcDate(b.renewedAt, lang)) : undefined}
              className="h-auto overflow-visible rounded-md border-destructive/40 whitespace-normal text-destructive">
              <RefreshCcw aria-hidden="true" />{t('pqp.kc.trapBadge')}
            </Badge>
          )}
          {b.pinned && (
            <Badge variant="outline" data-slot="pqp-action-pinned"
              className="h-auto overflow-visible rounded-md border-warning/40 whitespace-normal text-warning">
              <Pin aria-hidden="true" />{t('pqp.kc.pinnedBadge')}
            </Badge>
          )}
        </span>
      )}
      {b.trap && b.renewedAt && (
        <span data-slot="pqp-action-renewed" className="text-xs text-muted-foreground [overflow-wrap:anywhere]">
          {t('pqp.kc.renewedAtTitle', kcDate(b.renewedAt, lang))}
        </span>
      )}
      {b.guidance && (
        <div data-slot="pqp-action-guide"><GuidanceLine guidance={b.guidance} t={t} lang={lang} compact /></div>
      )}
    </div>
  )
}
