import { useCallback, useMemo, useState } from 'react'
import { CalendarClock, Eye, FileText, Hash, ImagePlus, ScrollText, Tag, TrendingUp, Users, X, Zap } from 'lucide-react'
import { useT } from '../../i18n/index.jsx'
import { Button } from '@/components/shadcn/button'
import { Badge } from '@/components/shadcn/badge'
import { Input } from '@/components/shadcn/input'
import { Textarea } from '@/components/shadcn/textarea'
import { ToggleGroup, ToggleGroupItem } from '@/components/shadcn/toggle-group'
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/shadcn/dialog'
import { cn } from '@/lib/utils'
import { BADGE_WRAP } from '../ui/badgeWrap.js'
import { CollapsibleCard, SectionOpenContext } from './SectionCollapse.jsx'
import { MetricsBlock, NumberInput, SummaryBlock, TableBlock, TextBlock } from './ReportSections.jsx'
import { RichText } from './RichText.jsx'
import {
  allFields, applyCalc, calcResultsWithSum, embeddedSections, formatPercent, hostOf, imageRows, issueLeadText,
  issueLegacy, issueOptions, issueShare, issueSumResult, outageAnswerConflict, resolveIssueTitle, resolvePlaceholders,
  resolveTextPlaceholders,
} from './techErrorModel.js'
import { sampleValues, topLevelSections } from './templateFormModel.js'

/**
 * ŞABLONUN FORM ÖNİZLEMESİ (2026-12-25, paket D): düzenleyicideki TASLAK şablonu rapor düzenleyicisinin çizdiği gibi
 * gösterir — gösterge alanları, otomatik hesaplar, özet cümleleri (örnek değerlerle), tablo, metin, görsel yuvaları,
 * anomali konusu kartı ve trend yeri. Girişler yalnız denemedir: hiçbir yere gitmez, pencere kapanınca silinir.
 * Rapor düzenleyicisinin blokları (`MetricsBlock`, `SummaryBlock`, `TableBlock`, `TextBlock`) aynen kullanılır; anomali
 * ve görsel bölümleri yükleme / kayıt yapan ağır bileşenler yerine sade kartlarla çizilir.
 *
 * Şablon düzenleyicinin bölüm açık / kapalı bağlamı portaldan buraya da ulaşır: önizleme `SectionOpenContext`'i boş
 * verir, kartlar her zaman açık çizilir (önizlemedeki tıklama düzenleyicinin bölümlerini açıp kapatmasın).
 */
const DIALOG = 'flex max-h-[92dvh] w-[calc(100vw-1.5rem)] flex-col gap-0 overflow-hidden p-0 sm:max-w-4xl'
const NO_ERRORS = Object.freeze({})

function seedValues(draft) {
  const base = sampleValues(draft)
  return { ...base, issues: {} }
}

export default function TemplateFormPreview({ open, onClose, draft, channelName, period, uiLang, returnFocusRef }) {
  const t = useT()
  return (
    <Dialog open={open} onOpenChange={(o) => { if (!o) onClose() }}>
      <DialogContent className={DIALOG} showCloseButton={false} data-slot="te-tplx-form-preview"
        onCloseAutoFocus={(e) => {
          if (returnFocusRef?.current) { e.preventDefault(); returnFocusRef.current.focus() }
        }}>
        <DialogClose asChild>
          <Button type="button" variant="ghost" size="icon" className="absolute top-2.5 right-2.5 size-8 pointer-coarse:size-10"
            aria-label={t('app.close')}>
            <X aria-hidden="true" />
          </Button>
        </DialogClose>
        <DialogHeader className="border-b p-4 pe-14 text-left">
          <DialogTitle className="flex items-center gap-2 [overflow-wrap:anywhere]">
            <Eye aria-hidden="true" className="size-5 shrink-0" /> {t('te.tplx.prev.title')}
          </DialogTitle>
          <DialogDescription className="[overflow-wrap:anywhere]">{t('te.tplx.prev.desc')}</DialogDescription>
        </DialogHeader>
        <div className="flex min-h-0 flex-1 flex-col gap-4 overflow-y-auto p-4" data-slot="te-tplx-prev-body">
          {open && draft && (
            <PreviewForm draft={draft} channelName={channelName} period={period} uiLang={uiLang} />
          )}
        </div>
      </DialogContent>
    </Dialog>
  )
}

function PreviewForm({ draft, channelName, period, uiLang }) {
  const t = useT()
  const lang = draft?.lang === 'en' ? 'en' : 'tr'
  const year = period?.year
  const month = period?.month
  const [values, setValues] = useState(() => seedValues(draft))
  const [errors, setErrors] = useState(NO_ERRORS)

  const resolve = useCallback((p) => resolvePlaceholders(p, channelName, year, month, lang), [channelName, year, month, lang])
  const resolveText = useCallback((p) => resolveTextPlaceholders(p, channelName, year, month, lang), [channelName, year, month, lang])

  const onField = useCallback((id, v, exp) => setValues((d) => {
    const fields = { ...d.fields }
    if (v == null || v === '') delete fields[id]
    else fields[id] = v
    const units = { ...(d.units || {}) }
    if (exp && v != null) units[id] = exp
    else delete units[id]
    return { ...d, fields, units }
  }), [])
  const onFieldError = useCallback((key, msg) => setErrors((e) => {
    if (!msg && !(key in e)) return e
    const next = { ...e }
    if (msg) next[key] = msg
    else delete next[key]
    return next
  }), [])
  const onText = useCallback((sid, text) => setValues((d) => ({ ...d, texts: { ...d.texts, [sid]: text } })), [])
  const onClearText = useCallback((sid) => setValues((d) => {
    const texts = { ...d.texts }
    delete texts[sid]
    return { ...d, texts }
  }), [])
  const onCell = useCallback((sid, rid, cid, v, exp) => setValues((d) => {
    const sec = { ...(d.tables?.[sid] || {}) }
    const row = { ...(sec[rid] || {}) }
    if (v == null || v === '') delete row[cid]
    else row[cid] = v
    sec[rid] = row
    const units = { ...(d.units || {}) }
    const uk = `tables.${sid}.${rid}.${cid}`
    if (exp && v != null) units[uk] = exp
    else delete units[uk]
    return { ...d, tables: { ...d.tables, [sid]: sec }, units }
  }), [])
  const onTarget = useCallback((id, v) => setValues((d) => {
    const targets = { ...(d.targets || {}) }
    if (v == null || v === '') delete targets[id]
    else targets[id] = v
    return { ...d, targets }
  }), [])
  const noop = useCallback(() => {}, [])

  const templateFields = useMemo(() => allFields(draft), [draft])
  const issueSum = useMemo(() => issueSumResult(draft, values.issues), [draft, values.issues])
  const calc = useMemo(() => calcResultsWithSum(draft, values.fields, null, values.targets, issueSum),
    [draft, values.fields, values.targets, issueSum])
  const shownFields = useMemo(() => applyCalc(draft, values.fields, null, calc, values.targets), [draft, values.fields, calc, values.targets])
  const shownValues = useMemo(() => ({ ...values, fields: shownFields }), [values, shownFields])
  const outageConflict = useMemo(() => outageAnswerConflict(draft, values), [draft, values])
  const sections = topLevelSections(draft, hostOf)

  const setIssue = useCallback((sid, issue) => setValues((d) => ({ ...d, issues: { ...d.issues, [sid]: [issue] } })), [])

  const common = { resolve, uiLang, previous: null, readOnly: false, errors, onField, onFieldError, templateFields, calc, onTarget,
    outageConflict, onScaleOk: noop }

  return (
    <SectionOpenContext.Provider value={null}>
      <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot="te-tplx-prev-draft-note">
        {t('te.tplx.prev.draftNote')}
      </p>
      <h3 className="m-0 text-lg font-semibold [overflow-wrap:anywhere]" data-slot="te-tplx-prev-report-title">
        {resolve(draft.title || '')}
      </h3>
      {sections.length === 0 && (
        <p className="m-0 rounded-md border border-dashed p-4 text-sm text-muted-foreground" data-slot="te-tplx-prev-empty">
          {t('te.tplx.prev.empty')}
        </p>
      )}
      <div className="flex flex-col gap-4" data-slot="te-tplx-prev-sections">
        {sections.map((s) => {
          if (s.kind === 'metrics') {
            return <MetricsBlock key={s.id} section={s} values={values} {...common} />
          }
          if (s.kind === 'summary') {
            return (
              <SummaryBlock key={s.id} section={s} template={draft} values={shownValues} channelName={channelName} year={year} month={month}
                onText={onText} onClearText={onClearText} embedded={embeddedSections(draft, s.id)} fieldValues={values} {...common} />
            )
          }
          if (s.kind === 'table') {
            if (!(s.columns || []).length || !(s.rows || []).length) {
              return (
                <PreviewCard key={s.id} section={s} resolve={resolve} kind="table">
                  <Placeholder slot="te-tplx-prev-table-empty">{t('te.tplx.prev.tableEmpty')}</Placeholder>
                </PreviewCard>
              )
            }
            return (
              <TableBlock key={s.id} section={s} values={values} resolve={resolve} uiLang={uiLang} tplLang={lang} readOnly={false}
                errors={errors} onCell={onCell} onFieldError={onFieldError} />
            )
          }
          if (s.kind === 'text') {
            if (!String(s.text || '').trim() && values.texts[s.id] == null) {
              return (
                <PreviewCard key={s.id} section={s} resolve={resolve} kind="text">
                  <Placeholder slot="te-tplx-prev-text-empty">{t('te.tplx.prev.textEmpty')}</Placeholder>
                </PreviewCard>
              )
            }
            return (
              <TextBlock key={s.id} section={s} values={values} resolve={resolve} resolveText={resolveText} readOnly={false}
                errors={errors} onText={onText} />
            )
          }
          if (s.kind === 'images') return <ImagesPreview key={s.id} section={s} resolve={resolve} />
          if (s.kind === 'issues') {
            return (
              <IssuesPreview key={s.id} section={s} draft={draft} fields={shownFields} lang={lang} uiLang={uiLang} resolve={resolve}
                issue={values.issues[s.id]?.[0] || null} onIssue={setIssue} />
            )
          }
          if (s.kind === 'trend') return <TrendPreview key={s.id} section={s} resolve={resolve} fields={templateFields} />
          return null
        })}
      </div>
    </SectionOpenContext.Provider>
  )
}

function PreviewCard({ section, resolve, kind, children }) {
  const t = useT()
  const title = String(resolve(section.title || '') ?? '').trim() || t('te.tpl.untitledSection')
  return (
    <CollapsibleCard sectionId={section.id} slot="te-tplx-prev-section" kind={kind} title={title} contentClassName="flex flex-col gap-4"
      cardProps={{ 'data-preview-kind': kind }}>
      {children}
    </CollapsibleCard>
  )
}

function Placeholder({ slot, children }) {
  return (
    <p className="m-0 rounded-md border border-dashed p-3 text-sm text-muted-foreground [overflow-wrap:anywhere]" data-slot={slot}>
      {children}
    </p>
  )
}

function ImagesPreview({ section, resolve }) {
  const t = useT()
  const slots = section.slots || []
  const rows = imageRows(slots)
  return (
    <PreviewCard section={section} resolve={resolve} kind="images">
      {slots.length === 0 && <Placeholder slot="te-tplx-prev-images-empty">{t('te.tplx.prev.slotEmpty')}</Placeholder>}
      {rows.map((row, ri) => (
        <div key={ri} className="grid gap-3 md:grid-cols-2">
          {row.map((slot, si) => {
            const full = slot.width === 'full'
            const label = String(resolve(slot.label || '') ?? '').trim() || t('te.tpl.slotN', slots.indexOf(slot) + 1)
            return (
              <div key={slot.id || si} data-slot="te-tplx-prev-slot" data-width={full ? 'full' : 'half'}
                className={cn('flex min-w-0 flex-col gap-2 rounded-lg border p-3', full && 'md:col-span-2')}>
                <p className="m-0 text-sm font-medium [overflow-wrap:anywhere]">{label}</p>
                <div className="flex min-h-24 flex-col items-center justify-center gap-1 rounded-md border border-dashed bg-muted/30 p-3 text-center text-sm text-muted-foreground">
                  <ImagePlus aria-hidden="true" className="size-5" />
                  <span>{t('te.tplx.prev.slotEmpty')}</span>
                  <span className="text-xs">{t(full ? 'te.tplx.prev.full' : 'te.tplx.prev.half')}</span>
                </div>
              </div>
            )
          })}
        </div>
      ))}
    </PreviewCard>
  )
}

function TrendPreview({ section, resolve, fields }) {
  const t = useT()
  const labels = (section.series || []).map((id) => {
    const f = fields.find((x) => x.id === id)
    return f ? String(resolve(f.label || '') ?? '').trim() || id : null
  }).filter(Boolean)
  return (
    <PreviewCard section={section} resolve={resolve} kind="trend">
      <div className="flex items-start gap-2 rounded-md border border-dashed p-3 text-sm text-muted-foreground" data-slot="te-tplx-prev-trend">
        <TrendingUp aria-hidden="true" className="mt-0.5 size-4 shrink-0" />
        <span className="[overflow-wrap:anywhere]">
          {labels.length ? t('te.tplx.prev.trend', labels.join(', ')) : t('te.tplx.prev.trendNone')}
        </span>
      </div>
      <p className="m-0 text-xs text-muted-foreground">{t('te.trend.hint')}</p>
    </PreviewCard>
  )
}

function Group({ icon: Icon, title, slot, children }) {
  return (
    <section className="flex min-w-0 flex-col gap-3 border-t pt-3 first:border-t-0 first:pt-0" data-slot={slot}>
      <h5 className="m-0 inline-flex items-center gap-1.5 text-sm font-semibold [overflow-wrap:anywhere]">
        <Icon aria-hidden="true" className="size-4 shrink-0 text-muted-foreground" /> {title}
      </h5>
      {children}
    </section>
  )
}

function YesNo({ labelledBy, value, onChange }) {
  const t = useT()
  return (
    <ToggleGroup type="single" variant="outline" value={value === true ? 'yes' : value === false ? 'no' : ''} aria-labelledby={labelledBy}
      className="w-fit" onValueChange={(x) => onChange(x === 'yes' ? true : x === 'no' ? false : null)}>
      <ToggleGroupItem value="yes" className="px-4 pointer-coarse:min-h-10">{t('te.yes')}</ToggleGroupItem>
      <ToggleGroupItem value="no" className="px-4 pointer-coarse:min-h-10">{t('te.no')}</ToggleGroupItem>
    </ToggleGroup>
  )
}

/** Anomali bölümü: tek örnek konu kartı — şablonun sorduğu soruların hepsiyle (tarih / saat, adet ve pay, kesinti, etki). */
function IssuesPreview({ section, draft, fields, lang, uiLang, resolve, issue, onIssue }) {
  const t = useT()
  const opts = issueOptions(section, lang)
  const legacy = issueLegacy(opts)
  const iss = issue || { id: `prev-${section.id}`, topic: '', title: '', title_auto: true, description: '', customers: null, errors: null }
  const patch = (p) => onIssue(section.id, { ...iss, ...p })
  const base = `te-tplx-prev-${section.id}`
  const [numErr, setNumErr] = useState({})
  const share = issueShare(section, iss, draft, fields)
  const totalField = opts.ratioOf ? allFields(draft).find((x) => x.id === opts.ratioOf) : null
  const title = iss.title_auto !== false ? resolveIssueTitle(section.item_title, iss.topic) : (iss.title || '')
  const lead = legacy ? '' : issueLeadText(section, iss, share?.status === 'OK' ? share.value : null, lang, resolve)
  const numberField = (key, rawLabel) => {
    const label = resolve(rawLabel || '')
    const id = `${base}-${key}`
    const err = numErr[key]
    return (
      <div className="flex min-w-0 flex-col gap-1.5">
        <label htmlFor={id} className="text-sm font-medium [overflow-wrap:anywhere]">{label}</label>
        <NumberInput id={id} value={iss[key] ?? null} lang={uiLang} invalid={err ? true : undefined}
          describedBy={err ? `${id}-e` : undefined}
          onChange={(n) => patch({ [key]: n })} onError={(k) => setNumErr((e) => ({ ...e, [key]: k ? t(k) : null }))} />
        {err && <p id={`${id}-e`} className="m-0 text-sm text-destructive" role="alert">{err}</p>}
      </div>
    )
  }
  return (
    <PreviewCard section={section} resolve={resolve} kind="issues">
      <p className="m-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{t('te.tplx.prev.topicHint')}</p>
      <article className="flex min-w-0 flex-col gap-3 rounded-lg border p-3" data-slot="te-tplx-prev-topic">
        <h4 className="m-0 text-base font-semibold [overflow-wrap:anywhere]">{title || t('te.issues.untitled')}</h4>
        <Group icon={Tag} title={t('te.iss.groupTopic')} slot="te-tplx-prev-topic-name">
          <div className="grid gap-3 sm:grid-cols-2">
            <div className="flex min-w-0 flex-col gap-1.5">
              <label htmlFor={`${base}-topic`} className="text-sm font-medium">{t('te.issues.topic')}</label>
              <Input id={`${base}-topic`} className="pointer-coarse:h-10" value={iss.topic || ''} placeholder={t('te.issues.topicPlaceholder')}
                onChange={(e) => patch({ topic: e.target.value })} />
            </div>
            <div className="flex min-w-0 flex-col gap-1.5">
              <span className="inline-flex flex-wrap items-center gap-2 text-sm font-medium">
                {t('te.issues.title')}
                <Badge variant="secondary" className={BADGE_WRAP}>{t('te.issues.auto')}</Badge>
              </span>
              <p className="m-0 min-h-9 rounded-md border bg-muted/30 px-3 py-1.5 text-sm [overflow-wrap:anywhere]" data-slot="te-tplx-prev-auto-title">
                {title || '—'}
              </p>
            </div>
          </div>
        </Group>

        {!legacy && opts.askTime && (
          <Group icon={CalendarClock} title={resolve(opts.timeLabel)} slot="te-tplx-prev-when">
            <div className="grid grid-cols-2 gap-3 sm:grid-cols-[minmax(0,1.5fr)_minmax(0,1fr)_minmax(0,1fr)]">
              <div className="col-span-2 flex min-w-0 flex-col gap-1.5 sm:col-span-1">
                <label htmlFor={`${base}-date`} className="text-sm font-medium">{t('te.iss.date')}</label>
                <Input id={`${base}-date`} type="date" className="pointer-coarse:h-10" value={iss.date || ''}
                  onChange={(e) => patch({ date: e.target.value || null })} />
              </div>
              <div className="flex min-w-0 flex-col gap-1.5">
                <label htmlFor={`${base}-start`} className="text-sm font-medium">{t('te.iss.start')}</label>
                <Input id={`${base}-start`} type="time" className="pointer-coarse:h-10" value={iss.start || ''}
                  onChange={(e) => patch({ start: e.target.value || null })} />
              </div>
              <div className="flex min-w-0 flex-col gap-1.5">
                <label htmlFor={`${base}-end`} className="text-sm font-medium">{t('te.iss.end')}</label>
                <Input id={`${base}-end`} type="time" className="pointer-coarse:h-10" value={iss.end || ''}
                  onChange={(e) => patch({ end: e.target.value || null })} />
              </div>
            </div>
          </Group>
        )}

        <Group icon={Hash} title={t('te.iss.groupCount')} slot="te-tplx-prev-count">
          <div className="grid gap-3 sm:grid-cols-2">
            {numberField('errors', section.errors_label)}
            {totalField && (
              <div className="flex min-w-0 flex-col gap-1.5" data-slot="te-tplx-prev-share">
                <span className="text-sm font-medium">{t('te.iss.share')}</span>
                <output className="min-h-9 rounded-md border border-dashed bg-muted/40 px-3 py-1.5 text-base font-semibold tabular-nums">
                  {share?.status === 'OK' ? formatPercent(share.value, uiLang) : '—'}
                </output>
                <p className="m-0 text-xs text-muted-foreground [overflow-wrap:anywhere]">
                  {t('te.tplx.prev.share', resolve(totalField.label || ''))}
                </p>
              </div>
            )}
            {(legacy || !opts.askImpact) && numberField('customers', section.customers_label)}
          </div>
        </Group>

        {!legacy && opts.askOutage && (
          <Group icon={Zap} title={t('te.iss.groupOutage')} slot="te-tplx-prev-outage">
            <span id={`${base}-outage-l`} className="text-sm font-medium [overflow-wrap:anywhere]">{resolve(opts.outageLabel)}</span>
            <YesNo labelledBy={`${base}-outage-l`} value={iss.outage} onChange={(v) => patch({ outage: v })} />
            {iss.outage === true && (
              <div className="flex min-w-0 flex-col gap-1.5 sm:max-w-md" data-slot="te-tplx-prev-outage-id">
                <span>
                  <label htmlFor={`${base}-oid`} className="text-sm font-medium [overflow-wrap:anywhere]">{resolve(opts.outageIdLabel)}</label>
                  <span aria-hidden="true" className="req-star ms-0.5">*</span>
                </span>
                <Input id={`${base}-oid`} className="pointer-coarse:h-10" aria-required="true" value={iss.outage_id || ''}
                  onChange={(e) => patch({ outage_id: e.target.value })} />
              </div>
            )}
          </Group>
        )}

        {!legacy && opts.askImpact && (
          <Group icon={Users} title={t('te.iss.groupImpact')} slot="te-tplx-prev-impact">
            <span id={`${base}-impact-l`} className="text-sm font-medium [overflow-wrap:anywhere]">{resolve(opts.impactLabel)}</span>
            <YesNo labelledBy={`${base}-impact-l`} value={iss.impact} onChange={(v) => patch({ impact: v })} />
            {iss.impact === true && <div className="grid gap-3 sm:max-w-md">{numberField('customers', section.customers_label)}</div>}
            {iss.impact === false && (
              <p className="m-0 rounded-md border border-dashed p-2.5 text-sm text-muted-foreground [overflow-wrap:anywhere]"
                data-slot="te-tplx-prev-noimpact" role="status">
                {t(opts.hideTopic ? 'te.iss.noImpactTopic' : 'te.iss.noImpactCount')}
              </p>
            )}
          </Group>
        )}

        <Group icon={FileText} title={resolve(section.description_label || '')} slot="te-tplx-prev-desc">
          <label htmlFor={`${base}-desc`} className="sr-only">{resolve(section.description_label || '')}</label>
          <Textarea id={`${base}-desc`} rows={3} value={iss.description || ''} placeholder={t('te.issues.descriptionPlaceholder')}
            onChange={(e) => patch({ description: e.target.value })} />
        </Group>

        {!legacy && (
          <div className="flex min-w-0 flex-col gap-1.5 rounded-lg border bg-muted/30 p-3" data-slot="te-tplx-prev-lead">
            <p className="m-0 inline-flex items-center gap-1.5 text-xs font-semibold text-muted-foreground">
              <ScrollText aria-hidden="true" className="size-3.5" /> {t('te.iss.lead')}
            </p>
            {lead ? <RichText text={lead} className="text-sm" /> : <p className="m-0 text-sm text-muted-foreground">—</p>}
          </div>
        )}

        {!legacy && opts.allowImages && (
          <div className="grid gap-3 sm:grid-cols-2" data-slot="te-tplx-prev-topic-images">
            {[1, 2].map((n) => (
              <div key={n} className="flex min-h-20 flex-col items-center justify-center gap-1 rounded-md border border-dashed bg-muted/30 p-3 text-center text-sm text-muted-foreground">
                <ImagePlus aria-hidden="true" className="size-5" />
                <span>{t('te.iss.imageN', n)}</span>
              </div>
            ))}
          </div>
        )}
      </article>
    </PreviewCard>
  )
}
