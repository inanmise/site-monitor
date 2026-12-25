import { Bell, Siren, CheckCircle2, Wrench, CalendarDays, ClipboardX, FileCheck2, Undo2, ListTodo, UserRoundCheck, Forward, AlarmClock, ClipboardCheck } from 'lucide-react'

/**
 * Bildirim kutusu modeli (2026-09-26, v3 yeniden tasarım) — saf yardımcılar, React yok.
 *
 * - Tür → ikon + tonlu kutucuk (kartlarda sol şerit YOK; tür rengi yalnız ikon kutucuğunda).
 * - Okundu / temizlendi kümeleri localStorage'da, kullanıcı adına göre ayrık (v2 anahtarları KORUNDU:
 *   `inbox-seen:<kullanıcı>` / `inbox-dismissed:<kullanıcı>` — yeniden tasarım kullanıcının durumunu sıfırlamaz).
 * - Güne göre gruplama (Yaklaşan / Bugün / Dün / Daha önce) YEREL saatle; sunucu sırası grup içinde korunur.
 * - Göreli zaman Intl.RelativeTimeFormat ile (TR/EN yereli `useDateLocale`'den).
 */
export const KIND_META = {
  alert_open:         { icon: Siren,        tile: 'bg-destructive/10 text-destructive' },
  alert_resolved:     { icon: CheckCircle2, tile: 'bg-success/12 text-success' },
  maintenance_active: { icon: Wrench,       tile: 'bg-amber-500/15 text-amber-700 dark:text-amber-300' },
  maintenance_soon:   { icon: Wrench,       tile: 'bg-amber-500/15 text-amber-700 dark:text-amber-300' },
  weekly_due:         { icon: CalendarDays, tile: 'bg-primary/10 text-primary' },
  // Haftalık rapor (2026-11-26, P5): onayımı bekleyen rapor · iade edilmiş, hâlâ düzeltilebilir rapor
  weekly_approval:    { icon: FileCheck2,   tile: 'bg-primary/10 text-primary' },
  weekly_rejected:    { icon: Undo2,        tile: 'bg-amber-500/15 text-amber-700 dark:text-amber-300' },
  exception_expired:  { icon: ClipboardX,   tile: 'bg-orange-500/15 text-orange-700 dark:text-orange-300' },
  // Görevlerim (2026-12-03, D1): onayımı bekleyen kanal raporu · geciken aksiyonum · başlayacak nöbetim · bana iletilen alarm
  approval_pending:   { icon: FileCheck2,     tile: 'bg-primary/10 text-primary' },
  action_overdue:     { icon: ListTodo,       tile: 'bg-amber-500/15 text-amber-700 dark:text-amber-300' },
  oncall_upcoming:    { icon: UserRoundCheck, tile: 'bg-sky-500/15 text-sky-700 dark:text-sky-300' },
  forward_received:   { icon: Forward,        tile: 'bg-violet-500/15 text-violet-700 dark:text-violet-300' },
  // Hatırlatmalar (2026-12-11): günü gelen / geçen hatırlatmam
  reminder_due:       { icon: AlarmClock,     tile: 'bg-amber-500/15 text-amber-700 dark:text-amber-300' },
  // Nöbet rutini (2026-12-25, N-C): bugün bana atanmış, bekleyen rutin görevleri (`sub` = görev sayısı)
  routine_assigned:   { icon: ClipboardCheck, tile: 'bg-primary/10 text-primary' },
}

/**
 * Görev türleri (2026-12-03, D1) — sunucu `InboxTaskService.KINDS` ile AYNI sıra ve adlar (kapı `inboxTasks.test.js` Java
 * kaynağını okur). "Görevlerim" sekmesi / Panom "Bana düşenler" kutusu bunları ve kişiye düşen haftalık rapor işlerini
 * ({@link TASK_VIEW_KINDS}) listeler.
 */
export const TASK_KINDS = Object.freeze(['approval_pending', 'action_overdue', 'oncall_upcoming', 'forward_received', 'reminder_due', 'routine_assigned'])
/** "Görevlerim" görünümü: yeni görev türleri + haftalık rapor işleri (yazılacak / onayımı bekleyen / iade edilen). */
export const TASK_VIEW_KINDS = Object.freeze(new Set([...TASK_KINDS, 'weekly_due', 'weekly_approval', 'weekly_rejected']))
export const isTaskItem = (it) => Boolean(it && TASK_VIEW_KINDS.has(it.kind))
/** Bağlantısız (bilgi) satır mı — gidecek sekme yok (yaklaşan nöbet, okuma kapsamı dışında iletilen alarm). */
export const isInfoOnly = (it) => !it?.tab

/** Okunamayan görev türünün kısa adı (2026-12-10, D1 "bilinmeyen ≠ yok") — literal anahtarlar (sözlük kapısı görsün). */
export function taskKindName(t, kind) {
  switch (kind) {
    case 'approval_pending': return t('inbox.taskKind.approval_pending')
    case 'action_overdue': return t('inbox.taskKind.action_overdue')
    case 'oncall_upcoming': return t('inbox.taskKind.oncall_upcoming')
    case 'forward_received': return t('inbox.taskKind.forward_received')
    case 'reminder_due': return t('inbox.taskKind.reminder_due')
    case 'routine_assigned': return t('inbox.taskKind.routine_assigned')
    default: return t('inbox.taskKind.other')
  }
}
/** Rutin görev sayısı (`sub`) → "3 görev" / "1 görev"; okunamazsa yazılmaz. */
export function routineCountText(sub, t) {
  const n = Number.parseInt(String(sub ?? ''), 10)
  if (!Number.isFinite(n) || n < 1) return null
  return n === 1 ? t('inbox.routineTasks.one', n) : t('inbox.routineTasks', n)
}

/** Okunamayan türlerin tekilleştirilmiş, okunur listesi. */
export const unreadableTaskNames = (t, kinds) => [...new Set((kinds || []).map((k) => taskKindName(t, k)))].join(', ')
const DEFAULT_META = { icon: Bell, tile: 'bg-muted text-muted-foreground' }
export const kindMeta = (kind) => KIND_META[kind] || DEFAULT_META

/** Uyarı seviyesi rozeti tonu (shadcn Badge secondary üstüne; açık/koyu temada okunur). */
export const LEVEL_TONE = {
  critical: 'bg-red-100 text-red-800 dark:bg-red-950 dark:text-red-300',
  high: 'bg-orange-100 text-orange-800 dark:bg-orange-950 dark:text-orange-300',
  warning: 'bg-yellow-100 text-yellow-800 dark:bg-yellow-950 dark:text-yellow-300',
}

export const STORE = (u) => `inbox-seen:${u || 'anon'}`
export const STORE_DISMISSED = (u) => `inbox-dismissed:${u || 'anon'}`
export function readSet(k) { try { return new Set(JSON.parse(localStorage.getItem(k) || '[]')) } catch { return new Set() } }
export function writeSet(k, set) { try { localStorage.setItem(k, JSON.stringify([...set].slice(-500))) } catch { /* yoksay */ } }

/** Sunucu zamanları çıplak UTC (`YYYY-MM-DDTHH:mm:ss`) gelir; 'Z' eklenerek okunur. */
export function toMs(iso) {
  if (!iso) return NaN
  return new Date(iso + (iso.endsWith('Z') ? '' : 'Z')).getTime()
}

/** Satırın olay zamanı: `at` (olay), yoksa başlangıç/bitiş. */
export function itemTime(it) {
  return it?.at || it?.started_at || it?.ended_at || it?.created_at || null
}

/** Süre metni: "12 dk" / "3 sa 12 dk" / "2 g 5 sa". */
export function fmtDuration(ms, t) {
  if (!Number.isFinite(ms) || ms < 0) return ''
  const m = Math.floor(ms / 60000)
  if (m < 60) return t('inbox.durMin', m)
  const h = Math.floor(m / 60)
  if (h < 48) return t('inbox.durHour', h, m % 60)
  return t('inbox.durDay', Math.floor(h / 24), h % 24)
}

const MIN = 60_000, HOUR = 3_600_000, DAY = 86_400_000

/** Göreli zaman: "az önce" / "12 dakika önce" / "3 saat önce" / "2 gün önce" / "3 saat sonra" (yerel Intl). */
/** Saf gün (`yyyy-MM-dd…`, saat yok) okunur tarihe — UTC'de biçimlenir, yerel saat dilimi günü kaydırmaz; geçersiz → null. */
export function dayText(iso, locale) {
  const d = String(iso || '').slice(0, 10)
  if (!/^\d{4}-\d{2}-\d{2}$/.test(d)) return null
  try { return new Date(`${d}T00:00:00Z`).toLocaleDateString(locale, { timeZone: 'UTC', day: '2-digit', month: 'short', year: 'numeric' }) } catch { return d }
}

export function relativeTime(iso, t, locale, now = Date.now()) {
  const ms = toMs(iso)
  if (!Number.isFinite(ms)) return ''
  const diff = ms - now
  const abs = Math.abs(diff)
  if (abs < MIN) return t('inbox.justNow')
  const [unitMs, unit] = abs < HOUR ? [MIN, 'minute'] : abs < DAY ? [HOUR, 'hour'] : abs < 30 * DAY ? [DAY, 'day']
    : abs < 365 * DAY ? [30 * DAY, 'month'] : [365 * DAY, 'year']
  // Yuvarlama mutlak değerde (Math.round(-1.5) = -1 → "1 ay önce" yerine "2 ay önce")
  const n = Math.round(abs / unitMs)
  try {
    return new Intl.RelativeTimeFormat(locale, { numeric: 'always' }).format(diff < 0 ? -n : n, unit)
  } catch {
    return ''
  }
}

export const GROUP_ORDER = ['upcoming', 'today', 'yesterday', 'earlier']

/** Yerel takvim gününe göre grup anahtarı. Gelecek (yaklaşan bakım, bugün ilerideki rapor saati) → 'upcoming'. */
export function dayGroup(iso, now = Date.now()) {
  const ms = toMs(iso)
  if (!Number.isFinite(ms)) return 'earlier'
  const startOf = (x) => { const d = new Date(x); return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime() }
  const days = Math.round((startOf(now) - startOf(ms)) / DAY)
  if (days < 0) return 'upcoming'
  if (days === 0) return ms > now ? 'upcoming' : 'today'
  if (days === 1) return 'yesterday'
  return 'earlier'
}

/** [{ key, items }] — yalnız dolu gruplar, GROUP_ORDER sırasıyla; grup içinde gelen sıra (sunucu önceliği) korunur. */
export function groupByDay(items, now = Date.now()) {
  const buckets = new Map(GROUP_ORDER.map((k) => [k, []]))
  for (const it of items || []) buckets.get(dayGroup(itemTime(it), now)).push(it)
  return GROUP_ORDER.map((key) => ({ key, items: buckets.get(key) })).filter((g) => g.items.length > 0)
}
