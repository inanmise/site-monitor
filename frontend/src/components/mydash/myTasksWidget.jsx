import { CircleAlert, ListTodo, RotateCw } from 'lucide-react'
import { api } from '../../api/client'
import { useT, useDateLocale } from '../../i18n/index.jsx'
import WidgetCard from './WidgetCard.jsx'
import { useWidgetData } from './useWidgetData.js'
import { Empty, List, More, Row, linkTo, listLimit } from './widgetParts.jsx'
import { dayText, isTaskItem, kindMeta, relativeTime, routineCountText, unreadableTaskNames } from '../inbox/inboxModel.js'
import { alertTypeLabel } from '../../utils/alertTypeMeta.js'
import { Button } from '@/components/shadcn/button'

/**
 * Bildirim kutusunun güncel listesi — kutuyla AYNI uç (`/api/me/inbox`; sharedFetch aynı getiriciyle tek uçuşta istek
 * yapar). Okuma kapıları sunucuda: her görev türü kendi izniyle üretilir, izni olmayana hiç gelmez.
 */
export const fetchMyInbox = () => Promise.resolve(api.me.inbox()).then(inboxForTasks)

/**
 * `/api/me/inbox` yanıtı → `{ items, unreadable }` (2026-12-10, D1 "bilinmeyen ≠ yok"): sunucu bazı görev türlerini
 * okuyamazsa `tasks_partial` + `tasks_unreadable` gönderir. Alan yoksa (eski sunucu, her şey okundu) `unreadable` boş —
 * bugünkü davranış. Başarısız yanıt olduğu gibi döner (kutu hata durumuna geçer).
 */
export function inboxForTasks(r) {
  if (!r || r.success === false || !Array.isArray(r.data)) return r
  const unreadable = r.tasks_partial === true && Array.isArray(r.tasks_unreadable)
    ? r.tasks_unreadable.filter((k) => typeof k === 'string') : []
  return { ...r, data: { items: r.data, unreadable } }
}

/**
 * Görevler + özet (saf): satırlar sunucu önceliğiyle, en çok `limit`. Liste okunamadıysa `known: false`. Girdi düz dizi
 * (eski biçim) ya da `{ items, unreadable }`; okunamayan tür varsa `partial: true` — "iş yok" DENMEZ.
 */
export function myTasks(data, limit) {
  const list = Array.isArray(data) ? data : Array.isArray(data?.items) ? data.items : null
  if (!list) return { known: false, partial: false, unreadable: [], total: 0, rows: [], more: 0 }
  const unreadable = Array.isArray(data?.unreadable) ? data.unreadable : []
  const tasks = list.filter(isTaskItem)
  return { known: true, partial: unreadable.length > 0, unreadable, total: tasks.length, rows: tasks.slice(0, limit),
    more: Math.max(0, tasks.length - limit) }
}

function subText(it, t, locale) {
  if (it.kind === 'forward_received') return it.sub ? alertTypeLabel(t, it.sub) : null
  if (it.kind === 'oncall_upcoming') return it.sub === 'override' ? t('inbox.oncallOverride') : null
  if (it.kind === 'approval_pending') return it.sub ? t('inbox.reportPeriod', it.sub) : null
  // Hatırlatmanın `sub`'ı bitiş GÜNÜ (yyyy-MM-dd) — ham ISO gösterilmez, dilde biçimlenir (2026-12-24)
  if (it.kind === 'reminder_due') return dayText(it.sub, locale) ? t('inbox.dueOn', dayText(it.sub, locale)) : null
  // Nöbet rutini (2026-12-25, N-C): `sub` görev sayısı, gün `at`ten
  if (it.kind === 'routine_assigned') {
    const day = dayText(it.at, locale)
    return [routineCountText(it.sub, t), day ? t('inbox.routineDay', day) : null].filter(Boolean).join(' · ') || null
  }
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
  const { data, loading, error, at, reload } = useWidgetData(fetchMyInbox, { refreshKey })
  const s = myTasks(data, listLimit(frame.widget.size, frame.tv, 6))
  const tone = !s.known ? 'muted' : s.total > 0 ? 'warning' : 'muted'
  // Okunamayan görev türü varken (2026-12-10) sıfır "iş yok" DEĞİL — "en az N" / "bazıları okunamadı"
  const toneLabel = !s.known ? t('mydash.tasks.unknown')
    : s.partial ? (s.total > 0 ? t('mydash.tasks.countPartial', s.total) : t('mydash.tasks.partial'))
      : s.total > 0 ? t('mydash.tasks.count', s.total) : t('mydash.tasks.none')
  const unreadableNames = unreadableTaskNames(t, s.unreadable)
  return (
    <WidgetCard frame={frame} Icon={ListTodo} title={t('mydash.w.my_tasks')} tab={null}
      loading={loading} error={error} at={at} tone={tone} toneLabel={toneLabel}
      stat={s.known && !(s.partial && s.total === 0)
        ? { value: s.total, label: t('mydash.tasks.statLabel'), sub: s.total > 0 ? null : t('mydash.tasks.none') } : null}>
      {s.partial && (
        <div data-slot="mydash-tasks-partial" className="flex flex-wrap items-center gap-2 text-sm text-muted-foreground">
          <CircleAlert aria-hidden="true" className="size-4 shrink-0" />
          <span className="min-w-0 flex-1 [overflow-wrap:anywhere]">{t('mydash.tasks.partialBody', unreadableNames)}</span>
          {!frame.tv && (
            <Button type="button" size="sm" variant="outline" className="pointer-coarse:h-10" data-action="tasks-retry"
              onClick={() => reload?.(true)}>
              <RotateCw aria-hidden="true" />{t('mydash.tasks.retry')}
            </Button>
          )}
        </div>
      )}
      {s.known && !s.partial && s.total === 0 && <Empty tone="muted" text={t('mydash.tasks.noneBody')} tv={frame.tv} />}
      {s.rows.length > 0 && (
        <List slot="mydash-tasks-list">
          {s.rows.map((it) => {
            const Icon = kindMeta(it.kind).icon
            const meta = [t(`inbox.kind.${it.kind}`), subText(it, t, locale), it.team_name].filter(Boolean).join(' · ')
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
