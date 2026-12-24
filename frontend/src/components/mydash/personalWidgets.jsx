import { ExternalLink, Link2, StickyNote } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { useT } from '../../i18n/index.jsx'
import { safeHref } from '../../utils/safeHref.js'
import WidgetCard from './WidgetCard.jsx'
import { Empty, LINK_RESET, List, linkTo } from './widgetParts.jsx'
import { linkHost, linkTarget, normalizeLinks, normalizeNote } from './personalModel.js'

/**
 * Kişisel Panom — kişisel kutular (P-B, 2026-12-24): "Not" ve "Hızlı bağlantılar". Veri kutunun kendi tercih kaydında
 * (`note`, `links`; sunucu doğrular — geçersiz değer düşer). Uç okumaz, yükleme / hata durumu yok. Düzenleme kipinde kutunun
 * ayar düğmesinden değiştirilir. Not METİN olarak çizilir (satır sonları korunur, bağlantılar tıklanmaz). Bağlantılar:
 * uygulama sekmesi `linkTo` ile, dış adres yeni sekmede (`rel="noopener noreferrer"`); düzenleme kipinde ve TV'de düz metin.
 */

export function NoteWidget({ frame }) {
  const t = useT()
  const note = normalizeNote(frame.widget.note)
  return (
    <WidgetCard frame={frame} Icon={StickyNote} title={t('mydash.w.note')} tab={null} tone="muted">
      {note
        ? <p className={cn('m-0 whitespace-pre-wrap [overflow-wrap:anywhere]', frame.tv ? 'text-lg' : 'text-sm')} data-slot="mydash-note-text">{note}</p>
        : <Empty tone="muted" icon={StickyNote} text={t(frame.edit ? 'mydash.note.emptyEdit' : 'mydash.note.empty')} tv={frame.tv} />}
    </WidgetCard>
  )
}

const ROW_CLS = '-mx-2 my-0.5 flex w-[calc(100%+1rem)] min-h-10 items-start gap-2 rounded-md px-2 py-1.5 hover:bg-muted/70'

function LinkBody({ label, sub, external }) {
  return (
    <>
      {external
        ? <ExternalLink aria-hidden="true" className="mt-0.5 size-4 shrink-0 text-muted-foreground" />
        : <Link2 aria-hidden="true" className="mt-0.5 size-4 shrink-0 text-muted-foreground" />}
      <span className="block min-w-0 flex-1">
        <span className="block font-medium [overflow-wrap:anywhere]" data-slot="mydash-ql-label">{label}</span>
        {sub && <span className="block text-xs text-muted-foreground [overflow-wrap:anywhere]" data-slot="mydash-ql-sub">{sub}</span>}
      </span>
    </>
  )
}

export function QuickLinksWidget({ frame }) {
  const t = useT()
  const links = normalizeLinks(frame.widget.links) || []
  const interactive = !frame.edit && !frame.tv
  return (
    <WidgetCard frame={frame} Icon={Link2} title={t('mydash.w.quick_links')} tab={null} tone="muted">
      {links.length === 0
        ? <Empty tone="muted" icon={Link2} text={t(frame.edit ? 'mydash.ql.emptyEdit' : 'mydash.ql.empty')} tv={frame.tv} />
        : (
          <List slot="mydash-ql-list">
            {links.map((l, i) => {
              const target = linkTarget(l)
              const key = `${i}-${l.label}`
              if (target.kind === 'url') {
                const href = safeHref(target.href, ['http:', 'https:'])
                const sub = linkHost(target.href)
                return (
                  <li key={key} className="min-w-0 py-1" data-slot="mydash-ql-item" data-kind="url">
                    {interactive && href ? (
                      <a href={href} target="_blank" rel="noopener noreferrer" data-link="true"
                        aria-label={t('mydash.ql.openNewTab', l.label)}
                        className={cn(ROW_CLS, 'text-left text-foreground no-underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring')}>
                        <LinkBody label={l.label} sub={sub} external />
                      </a>
                    ) : <div className="flex min-w-0 items-start gap-2 py-1"><LinkBody label={l.label} sub={sub} external /></div>}
                  </li>
                )
              }
              const onClick = target.kind === 'tab' ? linkTo(frame, target.tab, target.params) : undefined
              const sub = target.kind === 'tab' ? null : t('mydash.ql.unavailable')
              return (
                <li key={key} className="min-w-0 py-1" data-slot="mydash-ql-item" data-kind={target.kind}>
                  {onClick ? (
                    <Button type="button" variant="ghost" onClick={onClick} data-link="true" className={cn(LINK_RESET, ROW_CLS)}>
                      <LinkBody label={l.label} />
                    </Button>
                  ) : <div className="flex min-w-0 items-start gap-2 py-1"><LinkBody label={l.label} sub={sub} /></div>}
                </li>
              )
            })}
          </List>
        )}
    </WidgetCard>
  )
}

export const PERSONAL_WIDGETS = {
  note:        { Icon: StickyNote, Component: NoteWidget },
  quick_links: { Icon: Link2,      Component: QuickLinksWidget },
}
