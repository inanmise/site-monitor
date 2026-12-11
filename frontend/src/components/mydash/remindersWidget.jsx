import { AlarmClock, Flag } from 'lucide-react'
import { Button } from '@/components/shadcn/button'
import { cn } from '@/lib/utils'
import { useLanguage, useT } from '../../i18n/index.jsx'
import { api } from '../../api/client'
import ToneBadge from '../admin/ToneBadge.jsx'
import WidgetCard from './WidgetCard.jsx'
import { useWidgetData } from './useWidgetData.js'
import { Empty, LINK_RESET, List, More, linkTo, listLimit } from './widgetParts.jsx'
import { isActive, isDated, nowFrom, sortItems, stateOf } from '../reminders/reminderModel.js'
import { dueText, stateText } from '../reminders/reminderFormat.js'

/**
 * "Hatırlatmalarım" (2026-12-11) — görünen hatırlatmalarımdan gecikenler, bugün olanlar ve 7 gün içinde olanlar (en yakın
 * önce). Kaynak sayfayla AYNI uç (`/api/reminders`, sharedFetch ile tek uçuş). Satır kaydı açar (`rm_id`). Ton: geciken
 * varsa kırmızı, bugün olan varsa turuncu, yoksa nötr — "yaklaşan yok" yeşil değildir (kayıtlar hâlâ geleceğe kurulu).
 * Okunamadı / yetki yok / eski sunucu gri.
 */
export const fetchReminders = () => api.reminders.list()

const ROW_TONE = { overdue: 'danger', due_today: 'warning', due_soon: 'info' }

/** Özet: `{ known, overdue, today, soon, rows, more }` — rows gecikenler + bugün + 7 gün içinde, en yakın önce. */
export function remindersSummary(data, limit = 5) {
  if (!data || !Array.isArray(data.items)) return { known: false, overdue: 0, today: 0, soon: 0, rows: [], more: 0 }
  const now = nowFrom(data.server_now)
  const relevant = sortItems(data.items.filter((it) => isActive(it) && isDated(it)), 'due')
    .filter((it) => ['overdue', 'due_today', 'due_soon'].includes(stateOf(it, now)))
  let overdue = 0; let today = 0; let soon = 0
  for (const it of relevant) {
    const st = stateOf(it, now)
    if (st === 'overdue') overdue++
    else if (st === 'due_today') today++
    else soon++
  }
  return { known: true, now, overdue, today, soon, rows: relevant.slice(0, limit), more: Math.max(0, relevant.length - limit) }
}

export function RemindersWidget({ frame, refreshKey }) {
  const t = useT()
  const { lang } = useLanguage()
  const { data, loading, error, at, status } = useWidgetData(fetchReminders, { refreshKey })
  const hidden = status === 403
  const unsupported = status === 404 || status === 405
  const s = remindersSummary(hidden || unsupported ? null : data, Math.max(1, listLimit(frame.widget.size, frame.tv, 6)))
  const tone = hidden || unsupported || !s.known ? 'muted' : s.overdue > 0 ? 'danger' : s.today > 0 ? 'warning' : 'muted'
  const toneLabel = hidden ? t('mydash.noAccess')
    : unsupported ? t('mydash.rm.unsupportedShort')
    : !s.known ? null
    : s.overdue > 0 ? t('mydash.rm.overdue', s.overdue)
    : s.today > 0 ? t('mydash.rm.today', s.today)
    : t('mydash.rm.nothingDue')
  return (
    <WidgetCard frame={frame} Icon={AlarmClock} title={t('mydash.w.my_reminders')} tab="reminders"
      loading={loading} error={hidden || unsupported ? null : error} at={at} tone={tone} toneLabel={toneLabel}>
      {hidden ? <Empty tone="muted" text={t('mydash.noAccessBody')} tv={frame.tv} />
        : unsupported ? <Empty tone="muted" text={t('mydash.rm.unsupported')} tv={frame.tv} />
        : !s.known ? <Empty tone="muted" text={t('mydash.rm.unknown')} tv={frame.tv} />
        : s.rows.length === 0 ? <Empty icon={AlarmClock} tone="muted" text={t('mydash.rm.empty')} tv={frame.tv} />
        : (<>
          <List slot="mydash-rm-list">
            {s.rows.map((it) => {
              const st = stateOf(it, s.now)
              const onClick = linkTo(frame, 'reminders', { rm_id: String(it.id) })
              const inner = (
                <>
                  <span className="block min-w-0 flex-1">
                    <span className="flex min-w-0 items-start gap-1 font-medium [overflow-wrap:anywhere]" data-slot="mydash-rm-title">
                      {it.flagged && <Flag aria-hidden="true" className="mt-0.5 size-3.5 shrink-0 fill-current text-orange-600 dark:text-orange-400" />}
                      <span className="min-w-0">{it.title}</span>
                    </span>
                    <span className="block text-xs text-muted-foreground [overflow-wrap:anywhere]">
                      {dueText(it, s.now, t, lang)}{it.owner_type === 'TEAM' && it.team_name ? ` · ${it.team_name}` : ''}
                    </span>
                  </span>
                  <span className="flex max-w-[45%] shrink-0 justify-end">
                    <ToneBadge tone={ROW_TONE[st] || 'muted'} data-slot="mydash-rm-state" data-state={st}
                      className="h-auto overflow-visible rounded-md text-right whitespace-normal">{stateText(it, s.now, t)}</ToneBadge>
                  </span>
                </>
              )
              return (
                <li key={it.id} className="min-w-0 py-1" data-slot="mydash-rm-row" data-state={st}>
                  {onClick ? (
                    <Button type="button" variant="ghost" onClick={onClick} data-link="true"
                      className={cn(LINK_RESET, '-mx-2 my-0.5 flex w-[calc(100%+1rem)] min-h-10 items-start gap-2 rounded-md px-2 py-1.5 hover:bg-muted/70')}>
                      {inner}
                    </Button>
                  ) : <div className="flex min-w-0 items-start gap-2 py-1">{inner}</div>}
                </li>
              )
            })}
          </List>
          <More n={s.more} t={t} />
        </>)}
    </WidgetCard>
  )
}

export const REMINDER_WIDGETS = {
  my_reminders: { Icon: AlarmClock, Component: RemindersWidget },
}
