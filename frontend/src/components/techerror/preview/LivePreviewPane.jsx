import { memo, useEffect, useMemo, useState } from 'react'
import { ArrowDown, ArrowUp, Eye, Minus } from 'lucide-react'
import { api } from '../../../api/client'
import { useT } from '../../../i18n/index.jsx'
import { cn } from '@/lib/utils'
import { Badge } from '@/components/shadcn/badge'
import { RichText } from '../RichText.jsx'
import { BADGE_WRAP } from '../../ui/badgeWrap.js'
import { PREVIEW_SETTLE_MS, buildPreview } from './previewModel.js'

/** Değer `delay` ms değişmeyince döner (ilk değer hemen) — yazarken önizleme her tuşta yeniden kurulmaz. */
function useSettled(value, delay) {
  const [settled, setSettled] = useState(value)
  useEffect(() => {
    if (settled === value) return undefined
    const h = setTimeout(() => setSettled(value), delay)
    return () => clearTimeout(h)
  }, [value, delay, settled])
  return settled
}

const TONE_TEXT = { good: 'text-success', bad: 'text-destructive', neutral: 'text-muted-foreground', unknown: 'text-muted-foreground' }
const DIR_ICON = { up: ArrowUp, down: ArrowDown, flat: Minus }

function Tiles({ tiles, t }) {
  if (!tiles.length) return null
  return (
    <ul className="m-0 grid list-none grid-cols-2 gap-2 p-0" data-slot="te-live-tiles">
      {tiles.map((tile) => {
        const Icon = tile.dir ? DIR_ICON[tile.dir] : null
        return (
          <li key={tile.id} className="flex min-w-0 flex-col gap-0.5 rounded-lg border bg-background p-2" data-slot="te-live-tile"
            data-tone={tile.tone}>
            <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{tile.label}</span>
            <span className="text-base font-semibold [overflow-wrap:anywhere]">{tile.value}</span>
            {tile.delta && (
              <span className={cn('flex items-center gap-1 text-xs', TONE_TEXT[tile.tone] || TONE_TEXT.neutral)}>
                {Icon && <Icon className="size-3 shrink-0" aria-hidden="true" />}
                <span className="[overflow-wrap:anywhere]">{tile.delta}</span>
              </span>
            )}
            {tile.target && <span className="text-xs text-muted-foreground">{t('te.live.target', tile.target)}</span>}
          </li>
        )
      })}
    </ul>
  )
}

function Thumbs({ images, t, labelOf }) {
  if (!images.length) return null
  return (
    <ul className="m-0 grid list-none grid-cols-2 gap-2 p-0" data-slot="te-live-images">
      {images.map((img, i) => (
        <li key={img.image?.id ?? img.id ?? i} className="flex min-w-0 flex-col gap-1">
          <img src={api.techErrors.imageUrl(img.image?.id ?? img.id)} alt={labelOf(img, i) || t('te.live.image')}
            loading="lazy" className="h-auto w-full rounded-md border bg-muted object-contain" data-slot="te-live-image" />
          {labelOf(img, i) && <span className="text-xs text-muted-foreground [overflow-wrap:anywhere]">{labelOf(img, i)}</span>}
        </li>
      ))}
    </ul>
  )
}

function SectionPreview({ s, t }) {
  let body = null
  if (s.kind === 'summary') {
    body = (
      <>
        <Tiles tiles={s.tiles} t={t} />
        {s.manual ? <RichText text={s.text} slot="te-live-text" /> : s.blocks.map((b, i) => (b.kind === 'note' ? (
          <div key={i} className="flex flex-col gap-0.5" data-slot="te-live-note">
            <span className="text-xs font-semibold [overflow-wrap:anywhere]">{b.label}</span>
            <RichText text={b.text} slot="te-live-text" />
          </div>
        ) : <RichText key={i} text={b.text} slot="te-live-text" />))}
        {!s.manual && !s.blocks.length && !s.tiles.length && <p className="m-0 text-sm text-muted-foreground">{t('te.live.emptySummary')}</p>}
      </>
    )
  } else if (s.kind === 'metrics') {
    body = (
      <dl className="m-0 flex flex-col gap-1.5" data-slot="te-live-metrics">
        {s.rows.map((r) => (
          <div key={r.id} className={r.rich ? 'flex flex-col gap-0.5' : 'flex flex-wrap items-baseline justify-between gap-x-3'}
            data-slot="te-live-row" data-field={r.id}>
            <dt className="min-w-0 text-sm text-muted-foreground [overflow-wrap:anywhere]">{r.label}</dt>
            <dd className={cn('m-0 min-w-0 text-sm [overflow-wrap:anywhere]', r.empty ? 'text-muted-foreground' : 'font-medium')}>
              {r.rich ? <RichText text={r.rich} slot="te-live-text" /> : r.value}
            </dd>
          </div>
        ))}
        {s.more > 0 && <p className="m-0 text-xs text-muted-foreground">{t('te.live.more', s.more)}</p>}
      </dl>
    )
  } else if (s.kind === 'issues') {
    body = s.topics.length ? (
      <ol className="m-0 flex list-none flex-col gap-3 p-0" data-slot="te-live-topics">
        {s.topics.map((tp, i) => (
          <li key={tp.id} className="flex min-w-0 flex-col gap-1" data-slot="te-live-topic">
            <span className="text-sm font-semibold [overflow-wrap:anywhere]">{`${i + 1}. ${tp.title || t('te.iss.topicN', i + 1)}`}</span>
            {tp.lead && <RichText text={tp.lead} className="text-sm" slot="te-live-lead" />}
            {tp.description && <RichText text={tp.description} className="text-sm" slot="te-live-text" />}
            <Thumbs images={tp.images} t={t} labelOf={() => ''} />
          </li>
        ))}
        {s.more > 0 && <li className="text-xs text-muted-foreground">{t('te.live.moreTopics', s.more)}</li>}
      </ol>
    ) : <p className="m-0 text-sm text-muted-foreground">{t('te.live.noTopics')}</p>
    if (s.hidden > 0) {
      body = (
        <>
          {body}
          <p className="m-0 text-xs text-muted-foreground" data-slot="te-live-hidden">{t('te.live.hiddenTopics', s.hidden)}</p>
        </>
      )
    }
  } else if (s.kind === 'text') {
    body = <RichText text={s.text} className="text-sm" slot="te-live-text" />
  } else if (s.kind === 'table') {
    body = <p className="m-0 text-sm text-muted-foreground" data-slot="te-live-table">{t('te.live.tableFill', s.filled, s.total)}</p>
  } else if (s.kind === 'images') {
    body = s.images.length
      ? <Thumbs images={s.images} t={t} labelOf={(img) => img.label} />
      : <p className="m-0 text-sm text-muted-foreground">{t('te.live.noImages')}</p>
  } else if (s.kind === 'trend') {
    body = <p className="m-0 text-sm text-muted-foreground">{t('te.live.trendNote')}</p>
  }
  return (
    <section className="flex min-w-0 flex-col gap-2 border-t pt-3 first:border-t-0 first:pt-0" data-slot="te-live-section"
      data-kind={s.kind} data-section={s.id}>
      {s.title && <h3 className="m-0 text-sm font-semibold [overflow-wrap:anywhere]">{s.title}</h3>}
      {body}
    </section>
  )
}

/**
 * Canlı önizleme bölmesi (B, 2026-12-25; ayrı yığın). Taslak yazma durunca (`PREVIEW_SETTLE_MS`) yeniden kurulur;
 * yazılırken bir önceki görünüm kalır ve "güncelleniyor" der. PDF'in birebir kopyası değildir (rozet + not).
 */
const LivePreviewPane = memo(function LivePreviewPane({ values, template, previous, images, channelName, year, month, resolve,
  resolveText, title }) {
  const t = useT()
  const settled = useSettled(values, PREVIEW_SETTLE_MS)
  const model = useMemo(() => buildPreview({ template, values: settled, previous, images, channelName, year, month, resolve, resolveText }),
    [template, settled, previous, images, channelName, year, month, resolve, resolveText])
  const pending = settled !== values
  // Gövde yalnız model değişince yeniden kurulur: yazarken yalnız "güncelleniyor" satırı değişir
  const sectionsBody = useMemo(() => (model.sections.length
    ? model.sections.map((s) => <SectionPreview key={s.id} s={s} t={t} />)
    : <p className="m-0 text-sm text-muted-foreground" data-slot="te-live-empty">{t('te.live.empty')}</p>), [model, t])
  return (
    <div className="flex min-h-0 flex-col" data-slot="te-live" data-pending={pending ? 'true' : 'false'}>
      <div className="flex flex-col gap-1.5 border-b p-3">
        <div className="flex flex-wrap items-center gap-2">
          <Eye className="size-4 shrink-0 text-muted-foreground" aria-hidden="true" />
          <h2 className="m-0 text-sm font-semibold">{t('te.live.title')}</h2>
          <Badge variant="outline" className={BADGE_WRAP} data-slot="te-live-approx">{t('te.live.approx')}</Badge>
          {pending && <span className="text-xs text-muted-foreground" data-slot="te-live-pending">{t('te.live.updating')}</span>}
        </div>
        <p className="m-0 text-xs text-muted-foreground">{t('te.live.hint')}</p>
      </div>
      <div className="flex min-h-0 flex-col gap-3 overflow-y-auto p-3" data-slot="te-live-body">
        {title && <p className="m-0 text-base font-bold leading-tight [overflow-wrap:anywhere]" data-slot="te-live-title">{title}</p>}
        {sectionsBody}
      </div>
    </div>
  )
})

export default LivePreviewPane
