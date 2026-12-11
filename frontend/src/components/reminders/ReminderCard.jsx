import { memo } from 'react'
import {
  Check, CheckCircle2, Circle, Clock, ExternalLink, Flag, ImageIcon, ListChecks, Repeat, Undo2, User, Users,
} from 'lucide-react'
import { Badge } from '@/components/shadcn/badge'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { safeHref } from '../../utils/safeHref.js'
import KebabMenu from '../ui/KebabMenu.jsx'
import { colorVars, stateOf, subtaskProgress } from './reminderModel.js'
import { PRIORITY_MARKS, dueText, repeatText, responsibleNote, stateText } from './reminderFormat.js'

/**
 * Hatırlatma kartı (2026-12-11). Sol şerit YOK: liste rengi kartın ÜST kenarında (3 px) ve liste noktasında; durum metinle
 * söylenir (rozet + `data-state`). Başlık kartı açan geniş düğmedir (`::after` tüm kartı kaplar); tamamla düğmesi, bağlantı ve
 * menü onun ÜSTÜNDE (`relative z-10`). Adlar, başlık ve etiketler kesilmez (sarar). `memo`: sayfa her tuşta yeniden çizilir,
 * kart yalnız kendi satırı / zamanı değişince.
 *
 * Props: `item`, `list` (liste satırı ya da null), `nowMs`, `onOpen(item)`, `onComplete(item)`, `onReopen(item)`,
 * `onValidity(item, 'keep'|'remove')`, `onDelete(item)`, `onIcs(item)`, `busy` (bu kartta bir işlem sürüyor).
 */
const STATE_BADGE = {
  overdue: 'bg-destructive/12 text-destructive border-destructive/30',
  due_today: 'bg-amber-500/15 text-amber-800 border-amber-500/30 dark:text-amber-300',
  due_soon: 'bg-blue-500/12 text-blue-800 border-blue-500/30 dark:text-blue-300',
  upcoming: 'bg-muted text-foreground border-border',
  undated: 'bg-muted text-muted-foreground border-border',
  done: 'bg-success/12 text-success border-success/30',
}

function ReminderCard({ item, list = null, nowMs, onOpen, onComplete, onReopen, onValidity, onDelete, onIcs, busy = false }) {
  const t = useT()
  const { lang } = useLanguage()
  const st = stateOf(item, nowMs)
  const done = st === 'done'
  const canEdit = item.can_edit !== false
  const marks = PRIORITY_MARKS[item.priority] || 0
  const subs = subtaskProgress(item)
  const href = item.url ? safeHref(item.url) : null
  const repeat = repeatText(item, t)
  const respNote = responsibleNote(item, t)
  const images = Number(item.image_count) || 0
  const tags = Array.isArray(item.tags) ? item.tags : []
  const colorStyle = list ? colorVars(list.color) : undefined

  return (
    <article data-slot="rm-card" data-reminder-id={item.id} data-state={st} data-flagged={item.flagged ? 'true' : undefined}
      data-priority={item.priority || 'NONE'} style={colorStyle}
      className={cn(
        'relative flex min-w-0 flex-col gap-2.5 rounded-xl border bg-card p-3.5 text-card-foreground shadow-xs',
        list && '[--rm-c:var(--rm-cl)] dark:[--rm-c:var(--rm-cd)] border-t-[3px] border-t-(--rm-c)',
        done && 'opacity-85',
      )}>
      <div className="flex min-w-0 items-start gap-3">
        {/* Tamamla: büyük yuvarlak düğme (40 px, dokunmatikte de). Tamamlanmışta "yeniden aç". */}
        <Button type="button" variant="ghost" size="icon" disabled={!canEdit || busy}
          aria-label={done ? t('rm.card.reopenAria', item.title) : t('rm.card.completeAria', item.title)}
          aria-pressed={done}
          data-slot={done ? 'rm-card-reopen' : 'rm-card-complete'}
          onClick={() => (done ? onReopen(item) : onComplete(item))}
          className={cn('relative z-10 size-10 shrink-0 rounded-full p-0 [&_svg]:size-7',
            done ? 'text-success hover:text-success' : 'text-muted-foreground hover:text-primary')}>
          {done ? <CheckCircle2 aria-hidden="true" /> : <Circle aria-hidden="true" strokeWidth={1.75} />}
        </Button>
        <div className="flex min-w-0 flex-1 flex-col gap-1">
          <h3 className="min-w-0 text-base leading-snug font-semibold">
            <Button type="button" variant="ghost" data-slot="rm-card-open" onClick={() => onOpen(item)}
              className={cn('h-auto min-h-0 w-full min-w-0 justify-start rounded-none p-0 text-left text-base leading-snug font-semibold whitespace-normal',
                'hover:bg-transparent focus-visible:ring-0 [overflow-wrap:anywhere]',
                'after:absolute after:inset-0 after:rounded-xl after:content-[""] focus-visible:after:ring-[3px] focus-visible:after:ring-ring/50',
                done && 'text-muted-foreground line-through decoration-1')}>
              <span className="min-w-0">{item.title}</span>
            </Button>
          </h3>
          <div className="flex min-w-0 flex-wrap items-center gap-1.5 text-xs">
            <Badge variant="outline" data-slot="rm-card-state" data-state={st}
              className={cn('h-auto overflow-visible rounded-md whitespace-normal [overflow-wrap:anywhere]', STATE_BADGE[st])}>
              {stateText(item, nowMs, t)}
            </Badge>
            {!done && st !== 'undated' && (
              <span className="inline-flex min-w-0 items-center gap-1 text-muted-foreground [overflow-wrap:anywhere]" data-slot="rm-card-due">
                <Clock aria-hidden="true" className="size-3.5 shrink-0" />{dueText(item, nowMs, t, lang)}
              </span>
            )}
            {done && item.done_at && (
              <span className="text-muted-foreground [overflow-wrap:anywhere]" data-slot="rm-card-done-by">
                {item.done_by_name ? t('rm.card.doneBy', item.done_by_name) : t('rm.state.done')}
              </span>
            )}
            {repeat && (
              <span className="inline-flex items-center gap-1 text-muted-foreground" data-slot="rm-card-repeat">
                <Repeat aria-hidden="true" className="size-3.5 shrink-0" />{repeat}
              </span>
            )}
          </div>
        </div>
        {canEdit && (
          <div className="relative z-10 shrink-0">
            <KebabMenu label={t('rm.card.menu')} rowLabel={item.title} items={[
              { label: t('rm.card.edit'), onClick: () => onOpen(item) },
              { label: t('rm.card.ics'), onClick: () => onIcs(item), hidden: done || st === 'undated' },
              { label: t('rm.card.reopen'), icon: Undo2, onClick: () => onReopen(item), hidden: !done },
              { label: t('rm.card.delete'), onClick: () => onDelete(item), danger: true },
            ]} />
          </div>
        )}
      </div>

      {item.notes && (
        <p className="line-clamp-3 text-sm whitespace-pre-line text-muted-foreground [overflow-wrap:anywhere]" data-slot="rm-card-notes">
          {item.notes}
        </p>
      )}

      {(item.flagged || marks > 0 || tags.length > 0 || subs || images > 0 || list || href) && (
        <div className="flex min-w-0 flex-wrap items-center gap-1.5" data-slot="rm-card-badges">
          {item.flagged && (
            <Badge variant="outline" data-slot="rm-card-flag"
              className="border-orange-500/40 bg-orange-500/12 text-orange-800 dark:text-orange-300">
              <Flag aria-hidden="true" className="fill-current" />{t('rm.flagged')}
            </Badge>
          )}
          {marks > 0 && (
            <Badge variant="outline" data-slot="rm-card-priority" data-priority={item.priority}
              className={cn(marks === 3 ? 'border-destructive/40 text-destructive' : 'text-foreground')}>
              <span aria-hidden="true" className="font-bold tracking-tight">{'!'.repeat(marks)}</span>
              {t(`rm.prio.${item.priority}`)}
            </Badge>
          )}
          {list && (
            <Badge variant="outline" data-slot="rm-card-list" style={colorStyle}
              className="h-auto max-w-full overflow-visible rounded-md whitespace-normal [overflow-wrap:anywhere] [--rm-c:var(--rm-cl)] dark:[--rm-c:var(--rm-cd)]">
              <span aria-hidden="true" className="size-2 shrink-0 rounded-full bg-(--rm-c)" />
              <span className="min-w-0">{list.name}</span>
            </Badge>
          )}
          {subs && (
            <Badge variant="outline" data-slot="rm-card-subtasks" data-done={subs.done} data-total={subs.total}
              className={cn(subs.done === subs.total && 'border-success/40 text-success')}>
              <ListChecks aria-hidden="true" />
              <span className="tabular-nums">{subs.done}/{subs.total}</span>
              <span className="sr-only">{t('rm.card.subtasksSr', subs.done, subs.total)}</span>
            </Badge>
          )}
          {images > 0 && (
            <Badge variant="outline" data-slot="rm-card-images">
              <ImageIcon aria-hidden="true" /><span className="tabular-nums">{images}</span>
              <span className="sr-only">{t('rm.card.imagesSr', images)}</span>
            </Badge>
          )}
          {tags.map((tag) => (
            <Badge key={tag} variant="secondary" data-slot="rm-card-tag"
              className="h-auto max-w-full overflow-visible rounded-md whitespace-normal [overflow-wrap:anywhere]">
              #{tag}
            </Badge>
          ))}
          {href && (
            <a href={href} target="_blank" rel="noopener noreferrer" data-slot="rm-card-url"
              className="relative z-10 inline-flex min-h-6 items-center gap-1 rounded-md px-1 text-xs font-medium text-primary underline-offset-4 hover:underline pointer-coarse:min-h-10">
              <ExternalLink aria-hidden="true" className="size-3.5" />{t('rm.card.openLink')}
              <span className="sr-only">{t('rm.newTab')}</span>
            </a>
          )}
        </div>
      )}

      <div className="flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground">
        <span className="inline-flex min-w-0 items-center gap-1 [overflow-wrap:anywhere]" data-slot="rm-card-owner">
          {item.owner_type === 'TEAM'
            ? <><Users aria-hidden="true" className="size-3.5 shrink-0" />{item.team_name || t('rm.teamUnnamed')}</>
            : <><User aria-hidden="true" className="size-3.5 shrink-0" />{t('rm.personal')}</>}
        </span>
        {item.owner_type === 'TEAM' && item.responsible_name && (
          <span className="inline-flex min-w-0 items-center gap-1 [overflow-wrap:anywhere]" data-slot="rm-card-responsible">
            {t('rm.card.responsible', item.responsible_name)}
            {respNote && <span className="font-medium text-amber-800 dark:text-amber-300" data-slot="rm-card-resp-note">({respNote})</span>}
          </span>
        )}
      </div>

      {item.validity_due && !done && canEdit && (
        <div className="relative z-10 flex min-w-0 flex-col gap-2 rounded-lg border border-amber-500/30 bg-amber-500/10 p-2.5"
          data-slot="rm-card-validity">
          <p className="text-sm text-foreground [overflow-wrap:anywhere]">{t('rm.validity.question')}</p>
          <div className="flex flex-wrap gap-2">
            <Button type="button" size="sm" variant="outline" disabled={busy} className="pointer-coarse:min-h-10"
              data-slot="rm-card-validity-keep" onClick={() => onValidity(item, 'keep')}>
              <Check aria-hidden="true" />{t('rm.validity.keep')}
            </Button>
            <Button type="button" size="sm" variant="ghost" disabled={busy} className="pointer-coarse:min-h-10"
              data-slot="rm-card-validity-remove" onClick={() => onValidity(item, 'remove')}>
              {t('rm.validity.remove')}
            </Button>
          </div>
        </div>
      )}
    </article>
  )
}

export default memo(ReminderCard)
