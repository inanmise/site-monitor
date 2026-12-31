import { useState } from 'react'
import { BellRing, Heart, LayoutDashboard, Mail, Radar, Rocket, ShieldCheck, Users, Workflow } from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/shadcn/card'
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/shadcn/table'
import { cn } from '@/lib/utils'
import AlertBanner from '../ui/AlertBanner.jsx'
import { BADGE_TEXT, BADGE_WRAP } from '../ui/badgeWrap.js'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { Heatmap, MonthBars, MonthLine, ShareBars } from './YearReviewCharts.jsx'
import {
  FEEDBACK_CATEGORIES, LEVEL_KEYS, METHOD_KEYS, QUANTUM_KEYS, TLS_GRADE_ORDER, UNKNOWN,
  alertTypeName, categoryLabel, feedbackMap, figureSub, fmtDay, fmtNumber, fmtPct, formatFigure, isKnown,
  isNum, levelLabel, methodLabel, monitorTypeName, monthSeries, partialErrors, quantumLabel, screensPartial,
  sectionFigures, sectionOf, sectionState, shareRows, startsLate, tabName,
} from './yearReviewModel.js'

/*
 * Yıl Özeti bölüm kartları. Kurallar: okunamayan bölüm "okunamadı" der (asla 0 / yeşil), kapsam ya da dönem
 * kısıtı her zaman yazılır, adlar kesilmez (sararak tam), durum rengi kullanılmaz (bilinmeyen hiçbir zaman yeşil değil).
 */

const SECTION_ICONS = {
  usage: Users, screens: LayoutDashboard, monitoring: Radar, alarms: BellRing, notifications: Mail,
  certificates: ShieldCheck, processes: Workflow, thanks: Heart, product: Rocket,
}

/** Uzun listelerin ilk gösterimi (geri kalanı "Tümünü göster" ile açılır). */
const LIST_PREVIEW = 12
const BADGE_PREVIEW = 40

function Note({ children, slot }) {
  return <p data-slot={slot} className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{children}</p>
}

function Block({ title, children, slot, wide }) {
  return (
    <div data-slot={slot} className={cn('flex min-w-0 flex-col gap-2', wide && '@3xl:col-span-2')}>
      {title && <h4 className="text-sm font-medium [overflow-wrap:anywhere]">{title}</h4>}
      {children}
    </div>
  )
}

function ShowAll({ total, open, onToggle, slot }) {
  const t = useT()
  if (total <= 0) return null
  return (
    <Button type="button" variant="ghost" size="sm" data-slot={slot} aria-expanded={open}
      className="self-start pointer-coarse:h-10" onClick={onToggle}>
      {open ? t('yr.showLess') : t('yr.showAll', total)}
    </Button>
  )
}

/** Bölüm rakamları (tanım listesi). Bilinmeyen değer "—" ve soluk; hiçbir değer renkli değil. */
export function FigureGrid({ sectionKey, figures }) {
  const t = useT()
  const { lang } = useLanguage()
  if (!figures?.length) return null
  return (
    <dl data-slot="yr-figures" className="grid grid-cols-2 gap-3 @md:grid-cols-3 @3xl:grid-cols-4">
      {figures.map((f) => {
        const known = isKnown(f)
        const sub = known ? figureSub(f, t, lang) : ''
        return (
          <div key={f.id} data-slot="yr-figure" data-id={f.id} data-known={known ? 'true' : 'false'}
            className="flex min-w-0 flex-col gap-0.5 rounded-lg border bg-muted/30 p-3">
            <dt className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{t(`yr.f.${sectionKey}.${f.id}`)}</dt>
            <dd className={cn('text-xl font-semibold tabular-nums [overflow-wrap:anywhere]', !known && 'text-muted-foreground')}>
              {formatFigure(f, t, lang)}
            </dd>
            {sub && <dd className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{sub}</dd>}
          </div>
        )
      })}
    </dl>
  )
}

function SimpleTable({ caption, columns, rows, slot }) {
  return (
    <Table data-slot={slot} className="text-sm">
      <TableCaption className="sr-only">{caption}</TableCaption>
      <TableHeader>
        <TableRow>
          {columns.map((c) => (
            <TableHead key={c.key} scope="col" className={cn('whitespace-normal [overflow-wrap:anywhere]', c.num && 'text-right')}>{c.label}</TableHead>
          ))}
        </TableRow>
      </TableHeader>
      <TableBody>
        {rows.map((r, i) => (
          <TableRow key={r.key ?? i} data-slot={`${slot}-row`}>
            {columns.map((c) => (
              <TableCell key={c.key} className={cn('whitespace-normal [overflow-wrap:anywhere]', c.num && 'text-right tabular-nums')}>{r[c.key]}</TableCell>
            ))}
          </TableRow>
        ))}
      </TableBody>
    </Table>
  )
}

// ── Bölüm ekleri ───────────────────────────────────────────────────────────────

function UsageExtras({ sec, year }) {
  const t = useT()
  const { lang } = useLanguage()
  const [allTeams, setAllTeams] = useState(false)
  const num = (v) => fmtNumber(v, lang)
  const methods = shareRows(sec.methods, METHOD_KEYS).map((r) => ({ ...r, label: methodLabel(t, r.key) }))
  const top = (Array.isArray(sec.top_users) ? sec.top_users : []).map((u, i) => ({
    key: i, user: u?.user || UNKNOWN, team: u?.team || t('yr.usage.noTeam'), sessions: isNum(u?.sessions) ? num(u.sessions) : UNKNOWN,
  }))
  const teams = Array.isArray(sec.teams) ? sec.teams : null
  const teamRows = (teams || []).map((tm, i) => ({
    key: `${i}`, label: tm?.team || t('yr.usage.noTeam'), value: isNum(tm?.pct) ? Number(tm.pct) : null, pct: null, raw: tm,
  }))
  const shownTeams = allTeams ? teamRows : teamRows.slice(0, LIST_PREVIEW)
  return (
    <>
      {startsLate(sec.audit_from, year) && <Note slot="yr-usage-audit-from">{t('yr.usage.auditFrom', fmtDay(sec.audit_from, lang))}</Note>}
      {sec.truncated === true && <Note slot="yr-usage-truncated">{t('yr.usage.truncated')}</Note>}
      <div className="grid gap-6 @3xl:grid-cols-2">
        <Block title={t('yr.usage.chartSessions')} slot="yr-usage-sessions">
          <MonthBars points={monthSeries(sec.monthly, year, 'sessions')} caption={t('yr.usage.chartSessions')}
            valueLabel={t('yr.chart.sessions')} format={num} />
        </Block>
        <Block title={t('yr.usage.chartUsers')} slot="yr-usage-users">
          <MonthLine points={monthSeries(sec.monthly, year, 'users')} caption={t('yr.usage.chartUsers')}
            valueLabel={t('yr.usage.users')} format={num} />
        </Block>
        <Block title={t('yr.usage.heatmap')} slot="yr-usage-heat" wide>
          <Heatmap matrix={sec.heatmap} caption={t('yr.usage.heatmap')} />
        </Block>
        <Block title={t('yr.usage.methods')} slot="yr-usage-methods">
          {sec.methods_estimated === true && <Note slot="yr-usage-methods-estimated">{t('yr.usage.methodsEstimated')}</Note>}
          <ShareBars rows={methods} caption={t('yr.usage.methods')} slot="yr-methods" />
        </Block>
        <Block title={t('yr.usage.topCaption')} slot="yr-usage-top">
          <Note slot="yr-usage-top-masked">{t('yr.usage.topMasked')}</Note>
          {top.length
            ? <SimpleTable slot="yr-top-users" caption={t('yr.usage.topCaption')} rows={top}
                columns={[{ key: 'user', label: t('yr.usage.topUser') }, { key: 'team', label: t('yr.usage.topTeam') },
                  { key: 'sessions', label: t('yr.usage.topSessions'), num: true }]} />
            : <Note>{t('yr.chart.noData')}</Note>}
        </Block>
        <Block title={t('yr.usage.teamsTitle')} slot="yr-usage-teams" wide>
          {teams == null
            ? <Note slot="yr-usage-teams-unknown">{t('yr.usage.teamsUnknown')}</Note>
            : (
              <>
                <ShareBars rows={shownTeams} caption={t('yr.usage.teamsTitle')} slot="yr-team-adoption" max={100}
                  valueText={(r) => t('yr.usage.teamActive', num(r.raw?.active), num(r.raw?.members), isNum(r.raw?.pct) ? fmtPct(r.raw.pct, lang, 0) : UNKNOWN)} />
                <ShowAll total={teamRows.length > LIST_PREVIEW ? teamRows.length : 0} open={allTeams}
                  onToggle={() => setAllTeams((v) => !v)} slot="yr-usage-teams-all" />
              </>
            )}
        </Block>
      </div>
    </>
  )
}

function ScreensExtras({ sec, year }) {
  const t = useT()
  const { lang } = useLanguage()
  const num = (v) => fmtNumber(v, lang)
  const top = (Array.isArray(sec.top) ? sec.top : []).map((r, i) => ({
    key: r?.tab || i, screen: tabName(t, r?.tab), visits: isNum(r?.visits) ? num(r.visits) : UNKNOWN,
    hours: isNum(r?.hours) ? fmtNumber(r.hours, lang, 1) : UNKNOWN, people: isNum(r?.people) ? num(r.people) : UNKNOWN,
  }))
  return (
    <>
      {screensPartial(sec, year) && (
        <Note slot="yr-screens-partial">{t('yr.screens.partial', fmtDay(sec.covered_from, lang), fmtDay(sec.covered_to, lang))}</Note>
      )}
      <div className="grid gap-6 @3xl:grid-cols-2">
        <Block title={t('yr.screens.topCaption')} slot="yr-screens-top">
          {top.length
            ? <SimpleTable slot="yr-top-screens" caption={t('yr.screens.topCaption')} rows={top}
                columns={[{ key: 'screen', label: t('yr.screens.colScreen') }, { key: 'visits', label: t('yr.screens.colVisits'), num: true },
                  { key: 'hours', label: t('yr.screens.colHours'), num: true }, { key: 'people', label: t('yr.screens.colPeople'), num: true }]} />
            : <Note>{t('yr.chart.noData')}</Note>}
        </Block>
        <Block title={t('yr.screens.chartPeople')} slot="yr-screens-people">
          <MonthLine points={monthSeries(sec.monthly, year, 'people')} caption={t('yr.screens.chartPeople')}
            valueLabel={t('yr.screens.people')} format={num} />
        </Block>
      </div>
    </>
  )
}

function MonitoringExtras({ sec, year }) {
  const t = useT()
  const { lang } = useLanguage()
  const num = (v) => fmtNumber(v, lang)
  const typeList = (Array.isArray(sec.types) ? sec.types : []).filter((x) => isNum(x?.total) && Number(x.total) > 0)
  const typeRows = typeList.map((x) => ({ key: x.type, label: monitorTypeName(t, x.type), value: Number(x.total), pct: null, raw: x }))
  const byType = (Array.isArray(sec.checks_by_type) ? sec.checks_by_type : []).map((x, i) => ({
    key: x?.type || i, type: monitorTypeName(t, x?.type), checks: isNum(x?.checks) ? num(x.checks) : UNKNOWN,
    availability: isNum(x?.availability_pct) ? fmtPct(x.availability_pct, lang, 2) : UNKNOWN,
  }))
  return (
    <>
      {sec.maintenance_excluded === true && <Note slot="yr-mon-maint">{t('yr.mon.maintExcluded')}</Note>}
      {sec.complete === false && <Note slot="yr-mon-incomplete">{t('yr.mon.incomplete')}</Note>}
      {sec.utc_days === true && <Note slot="yr-mon-utc">{t('yr.mon.utcDays')}</Note>}
      <div className="grid gap-6 @3xl:grid-cols-2">
        <Block title={t('yr.mon.typesTitle')} slot="yr-mon-types">
          <ShareBars rows={typeRows} caption={t('yr.mon.typesTitle')} slot="yr-mon-type"
            valueText={(r) => t('yr.mon.activeOfTotal', num(r.raw?.active), num(r.raw?.total))} />
        </Block>
        <Block title={t('yr.mon.chartChecks')} slot="yr-mon-checks">
          <MonthBars points={monthSeries(sec.checks_monthly, year, 'checks')} caption={t('yr.mon.chartChecks')}
            valueLabel={t('yr.f.monitoring.checks')} format={num} />
        </Block>
        <Block title={t('yr.mon.byTypeCaption')} slot="yr-mon-by-type" wide>
          {byType.length
            ? <SimpleTable slot="yr-checks-by-type" caption={t('yr.mon.byTypeCaption')} rows={byType}
                columns={[{ key: 'type', label: t('yr.mon.colType') }, { key: 'checks', label: t('yr.mon.colChecks'), num: true },
                  { key: 'availability', label: t('yr.mon.colAvailability'), num: true }]} />
            : <Note>{t('yr.chart.noData')}</Note>}
        </Block>
      </div>
    </>
  )
}

function AlarmsExtras({ sec, year }) {
  const t = useT()
  const { lang } = useLanguage()
  const num = (v) => fmtNumber(v, lang)
  const levels = shareRows(sec.by_level, LEVEL_KEYS).map((r) => ({ ...r, label: levelLabel(t, r.key) }))
  const types = (Array.isArray(sec.top_types) ? sec.top_types : [])
    .filter((x) => isNum(x?.count))
    .map((x) => ({ key: x.type, label: alertTypeName(t, x.type), value: Number(x.count), pct: null }))
  return (
    <>
      {startsLate(sec.covered_from, year) && <Note slot="yr-alarms-covered">{t('yr.alarms.coveredFrom', fmtDay(sec.covered_from, lang))}</Note>}
      {sec.truncated === true && <Note slot="yr-alarms-truncated">{t('yr.alarms.truncated')}</Note>}
      <div className="grid gap-6 @3xl:grid-cols-2">
        <Block title={t('yr.alarms.levelsTitle')} slot="yr-alarms-levels">
          <ShareBars rows={levels} caption={t('yr.alarms.levelsTitle')} slot="yr-alarm-level" />
        </Block>
        <Block title={t('yr.alarms.typesTitle')} slot="yr-alarms-types">
          <ShareBars rows={types} caption={t('yr.alarms.typesTitle')} slot="yr-alarm-type" valueText={(r) => num(r.value)} />
        </Block>
        <Block title={t('yr.alarms.chartOpened')} slot="yr-alarms-monthly" wide>
          <MonthBars points={monthSeries(sec.monthly, year, 'opened')} caption={t('yr.alarms.chartOpened')}
            valueLabel={t('yr.f.alarms.opened')} format={num} />
        </Block>
      </div>
    </>
  )
}

function NotificationsExtras({ sec, year }) {
  const t = useT()
  const late = [sec.email_from, sec.push_from, sec.storm_from].some((d) => startsLate(d, year))
  return late ? <Note slot="yr-notif-retention">{t('yr.notif.retention')}</Note> : null
}

function CertificatesExtras({ sec }) {
  const t = useT()
  const { lang } = useLanguage()
  const ren = sec.renewals || {}
  const grades = shareRows(sec.tls_grades, TLS_GRADE_ORDER).map((r) => ({ ...r, label: r.key }))
  const q = sec.quantum && typeof sec.quantum === 'object' ? sec.quantum : null
  const quantum = q ? shareRows(q, QUANTUM_KEYS).map((r) => ({ ...r, label: quantumLabel(t, r.key) })) : []
  return (
    <>
      {ren.clamped === true && (
        <Note slot="yr-cert-clamped">{t('yr.cert.renewalsClamped', isNum(ren.retention_days) ? fmtNumber(ren.retention_days, lang) : UNKNOWN, fmtDay(ren.from, lang))}</Note>
      )}
      <div className="grid gap-6 @3xl:grid-cols-2">
        <Block title={t('yr.cert.gradesTitle')} slot="yr-cert-grades">
          <ShareBars rows={grades} caption={t('yr.cert.gradesTitle')} slot="yr-tls-grade" />
        </Block>
        <Block title={t('yr.cert.quantumTitle')} slot="yr-cert-quantum">
          {q
            ? (
              <>
                <Note slot="yr-cert-quantum-day">{t('yr.cert.quantumDay', fmtDay(q.day, lang))}</Note>
                <ShareBars rows={quantum} caption={t('yr.cert.quantumTitle')} slot="yr-quantum" />
              </>
            )
            : <Note slot="yr-cert-quantum-none">{t('yr.cert.quantumNone')}</Note>}
        </Block>
      </div>
    </>
  )
}

function NameBadges({ names, slot, label }) {
  const [all, setAll] = useState(false)
  const list = (Array.isArray(names) ? names : []).filter((n) => typeof n === 'string' && n.trim())
  if (!list.length) return null
  const shown = all ? list : list.slice(0, BADGE_PREVIEW)
  return (
    <Block title={label} slot={slot} wide>
      <ul className="flex flex-wrap gap-1.5">
        {shown.map((n, i) => (
          <li key={`${n}-${i}`} className="min-w-0 max-w-full">
            <Badge variant="secondary" className={cn(BADGE_WRAP, 'min-h-6')}><span className={BADGE_TEXT}>{n}</span></Badge>
          </li>
        ))}
      </ul>
      <ShowAll total={list.length > BADGE_PREVIEW ? list.length : 0} open={all} onToggle={() => setAll((v) => !v)} slot={`${slot}-all`} />
    </Block>
  )
}

function ThanksExtras({ sec }) {
  const t = useT()
  const cats = shareRows(feedbackMap(sec.feedback_categories), FEEDBACK_CATEGORIES).map((r) => ({ ...r, label: categoryLabel(t, r.key) }))
  return (
    <>
      <div className="grid gap-6 @3xl:grid-cols-2">
        <Block title={t('yr.thanks.categories')} slot="yr-thanks-cats" wide>
          <ShareBars rows={cats} caption={t('yr.thanks.categories')} slot="yr-feedback-cat" />
        </Block>
        <NameBadges names={sec.feedback_teams} slot="yr-thanks-feedback-teams" label={t('yr.thanks.feedbackTeams')} />
        <NameBadges names={sec.teams} slot="yr-thanks-teams" label={t('yr.thanks.teams')} />
      </div>
    </>
  )
}

function ProductExtras({ sec, year, texts }) {
  const t = useT()
  const { lang } = useLanguage()
  const highlights = Array.isArray(texts?.highlights) ? texts.highlights.filter((h) => h && String(h.title || '').trim()) : []
  const hasVersions = sec.first_version && sec.last_version
  return (
    <>
      {hasVersions && (
        <Note slot="yr-product-versions">
          {t('yr.product.versions', sec.first_version, fmtDay(sec.first_at, lang), sec.last_version, fmtDay(sec.last_at, lang))}
        </Note>
      )}
      <div className="grid gap-6 @3xl:grid-cols-2">
        <Block title={t('yr.product.chartReleases')} slot="yr-product-releases">
          <MonthBars points={monthSeries(sec.monthly, year, 'releases')} caption={t('yr.product.chartReleases')}
            valueLabel={t('yr.f.product.releases')} format={(v) => fmtNumber(v, lang)} />
        </Block>
        <Block title={t('yr.product.highlights')} slot="yr-product-highlights">
          {texts == null
            ? <Note slot="yr-product-highlights-unavailable">{t('yr.texts.unavailable')}</Note>
            : highlights.length
              ? (
                <ol className="flex list-decimal flex-col gap-2 ps-5 text-sm">
                  {highlights.map((h, i) => (
                    <li key={i} data-slot="yr-highlight" className="min-w-0 [overflow-wrap:anywhere]">
                      <span className="font-medium">{h.title}</span>
                      {h.body && <span className="block whitespace-pre-line text-muted-foreground">{h.body}</span>}
                    </li>
                  ))}
                </ol>
              )
              : <Note slot="yr-product-highlights-none">{t('yr.product.noHighlights')}</Note>}
        </Block>
      </div>
    </>
  )
}

function SectionExtras({ sectionKey, sec, year, texts }) {
  switch (sectionKey) {
    case 'usage': return <UsageExtras sec={sec} year={year} />
    case 'screens': return <ScreensExtras sec={sec} year={year} />
    case 'monitoring': return <MonitoringExtras sec={sec} year={year} />
    case 'alarms': return <AlarmsExtras sec={sec} year={year} />
    case 'notifications': return <NotificationsExtras sec={sec} year={year} />
    case 'certificates': return <CertificatesExtras sec={sec} />
    case 'thanks': return <ThanksExtras sec={sec} />
    case 'product': return <ProductExtras sec={sec} year={year} texts={texts} />
    default: return null
  }
}

/** Bir bölüm kartı: başlık, açıklama, durum bandı, rakamlar ve ekler. */
export function SectionCard({ sectionKey, data, year, texts }) {
  const t = useT()
  const sec = sectionOf(data, sectionKey)
  const state = sectionState(sec)
  const Icon = SECTION_ICONS[sectionKey] || Users
  const partial = state === 'ok' ? partialErrors(sec) : []
  const headingId = `yr-sec-${sectionKey}`
  return (
    <Card data-slot="yr-section" data-key={sectionKey} data-state={state}
      className="@container min-w-0 gap-4 py-5">
      <CardHeader className="gap-1 px-4 sm:px-6">
        <CardTitle className="flex min-w-0 items-center gap-2">
          <span aria-hidden="true" className="inline-flex size-8 shrink-0 items-center justify-center rounded-md bg-muted text-foreground">
            <Icon className="size-4" />
          </span>
          <h3 id={headingId} className="min-w-0 text-base font-semibold [overflow-wrap:anywhere]">{t(`yr.sec.${sectionKey}`)}</h3>
        </CardTitle>
        <CardDescription className="[overflow-wrap:anywhere]">{t(`yr.desc.${sectionKey}`)}</CardDescription>
      </CardHeader>
      <CardContent className="flex min-w-0 flex-col gap-4 px-4 sm:px-6">
        {state === 'missing' && <Note slot="yr-section-missing">{t('yr.state.missing')}</Note>}
        {state === 'unreadable' && (
          <AlertBanner tone="danger" role="status" title={t('yr.state.unreadableTitle')}>{t('yr.state.unreadable')}</AlertBanner>
        )}
        {state === 'empty' && <Note slot="yr-section-empty">{t(sectionKey === 'screens' ? 'yr.screens.empty' : 'yr.state.empty')}</Note>}
        {partial.length > 0 && (
          <AlertBanner tone="warning" role="status" title={t('yr.state.partialTitle')}>{t('yr.state.partial')}</AlertBanner>
        )}
        {state === 'ok' && sectionKey === 'thanks' && (
          texts == null
            ? <Note slot="yr-thanks-text-unavailable">{t('yr.texts.unavailable')}</Note>
            : texts.thanks
              ? <p data-slot="yr-thanks-text" className="whitespace-pre-line text-sm [overflow-wrap:anywhere]">{texts.thanks}</p>
              : null
        )}
        {state === 'ok' && <FigureGrid sectionKey={sectionKey} figures={sectionFigures(sectionKey, sec)} />}
        {state === 'ok' && <SectionExtras sectionKey={sectionKey} sec={sec} year={year} texts={texts} />}
      </CardContent>
    </Card>
  )
}
