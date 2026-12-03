import { ListTodo } from 'lucide-react'
import { api } from '../../api/client'
import { useT, useDateLocale } from '../../i18n/index.jsx'
import WidgetCard from './WidgetCard.jsx'
import { useWidgetData } from './useWidgetData.js'
import { Empty, List, More, Row, linkTo, listLimit } from './widgetParts.jsx'
import { isTaskItem, kindMeta, relativeTime } from '../inbox/inboxModel.js'
import { alertTypeLabel } from '../../utils/alertTypeMeta.js'

/**
 * Bildirim kutusunun güncel listesi — kutuyla AYNI uç (`/api/me/inbox`; sharedFetch aynı getiriciyle tek uçuşta istek
 * yapar). Okuma kapıları sunucuda: her görev türü kendi izniyle üretilir, izni olmayana hiç gelmez.
 */
export const fetchMyInbox = () => api.me.inbox()

/** Görevler + özet (saf): satırlar sunucu önceliğiyle, en çok `limit`. Liste okunamadıysa `known: false`. */
export function myTasks(data, limit) {
  if (!Array.isArray(data)) return { known: false, total: 0, rows: [], more: 0 }
  const tasks = data.filter(isTaskItem)
  return { known: true, total: tasks.length, rows: tasks.slice(0, limit), more: Math.max(0, tasks.length - limit) }
}

function subText(it, t) {
  if (it.kind === 'forward_received') return it.sub ? alertTypeLabel(t, it.sub) : null
  if (it.kind === 'oncall_upcoming') return it.sub === 'override' ? t('inbox.oncallOverride') : null
  if (it.kind === 'approval_pending') return it.sub ? t('inbox.reportPeriod', it.sub) : null
  return it.sub || null
}

/**
 * "Bana düşenler" (2026-12-03, D1): bildirim kutusunun "Görevlerim" satırları — onayımı bekleyen kanal raporu, geciken
 * aksiyonum, 24 saat içinde başlayan nöbetim, bana iletilen alarm ve haftalık rapor işleri. Yalnız "Kutu ekle"den
 * (varsayılan düzende ve hazır düzenlerde YOK). Hiç iş yoksa NÖTR (yeşil değil — eski sunucu görev türlerini hiç
 * üretmez, "her şey yolunda" demek yanıltırdı). Bağlantısız satır (nöbet / okuma kapsamı dışında iletilen alarm) tıklanmaz.
 */
export function MyTasksWidget({ frame, refreshKey }) {
  const t = useT()
  const locale = useDateLocale()
  const { data, loading, error, at } = useWidgetData(fetchMyInbox, { refreshKey })
  const s = myTasks(data, listLimit(frame.widget.size, frame.tv, 6))
  const tone = !s.known ? 'muted' : s.total > 0 ? 'warning' : 'muted'
  const toneLabel = !s.known ? t('mydash.tasks.unknown') : s.total > 0 ? t('mydash.tasks.count', s.total) : t('mydash.tasks.none')
  return (
    <WidgetCard frame={frame} Icon={ListTodo} title={t('mydash.w.my_tasks')} tab={null}
      loading={loading} error={error} at={at} tone={tone} toneLabel={toneLabel}
      stat={s.known ? { value: s.total, label: t('mydash.tasks.statLabel'), sub: s.total > 0 ? null : t('mydash.tasks.none') } : null}>
      {s.known && s.total === 0 && <Empty tone="muted" text={t('mydash.tasks.noneBody')} tv={frame.tv} />}
      {s.rows.length > 0 && (
        <List slot="mydash-tasks-list">
          {s.rows.map((it) => {
            const Icon = kindMeta(it.kind).icon
            const meta = [t(`inbox.kind.${it.kind}`), subText(it, t), it.team_name].filter(Boolean).join(' · ')
            const when = relativeTime(it.at || it.started_at, t, locale)
            return (
              <Row key={it.key} slot="mydash-task" title={it.title || '—'} meta={meta}
                lead={<Icon aria-hidden="true" className="size-4 text-muted-foreground" />}
                onClick={it.tab ? linkTo(frame, it.tab, it.params || undefined) : undefined} hint={t('mydash.linkDetail')}
                trail={when ? <span className="text-xs text-muted-foreground tabular-nums">{when}</span> : null} />
            )
          })}
        </List>
      )}
      <More n={s.more} t={t} />
    </WidgetCard>
  )
}

export const MY_TASKS_WIDGETS = {
  my_tasks: { Icon: ListTodo, Component: MyTasksWidget },
}
