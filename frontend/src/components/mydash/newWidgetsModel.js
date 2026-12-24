/**
 * Kişisel Panom — yeni veri kutularının SAF modeli (P-B, 2026-12-24). React yok; bileşenler (`newWidgets.jsx`) yalnız çizer.
 * Her kutu MEVCUT bir uçtan okur (yeni uç yok). Kural: bilinmeyen / okunamayan asla "sorun yok" (yeşil) değildir — özetler
 * `known: false` döner, bileşen gri çizer.
 *
 * Kutular: nabız gecikenler (`heartbeat_late`), haftalık rapor (`weekly_report`), bu haftanın yenileme planları
 * (`renewal_plans_week`), son değişiklikler (`recent_changes`), en gürültülü izlemeler (`noisy_monitors`), yaklaşan bakım
 * pencereleri (`maintenance_upcoming`).
 */
import { STATES as HB_STATES, stateOf as hbStateOf } from '../heartbeat/heartbeatModel.js'
import { activeToggle, detailKey, isDeleted, linkFor as changeLinkFor, resourceName } from '../admin/monitorchanges/changeModel.js'
import { noiseMonitorTarget } from '../admin/alerts/noiseModel.js'
import { zonedMs } from '../../utils/relativeTime.js'

/** Yavaş değişen ağır kaynaklar (gürültü analizi, yenileme takvimi, haftalık rapor geçmişi) en sık 5 dakikada bir okunur. */
export const SLOW_POLL_MS = 5 * 60_000

const DAY_MS = 86_400_000
/** Kurum saat dilimi (Europe/Istanbul) — sabit UTC+3, yaz saati yok. */
const IST_OFFSET_MS = 3 * 3_600_000

const asArray = (v) => (Array.isArray(v) ? v : null)
const str = (v) => (typeof v === 'string' ? v : v == null ? '' : String(v))

// ── Nabız gecikenler ────────────────────────────────────────────────────────────────────────────────

/** Listelenen sorun durumları — en kötüden: başarısız → süre aşımı → gecikti (STATES sırası). */
export const HB_PROBLEM_STATES = Object.freeze(['FAILED', 'OVERRUN', 'LATE'])

/**
 * Nabız izlemeleri özeti: `{ known, rows, problems, failed, active, unknownStates, silent, more }`.
 *  - rows: etkin izlemelerden durumu FAILED / OVERRUN / LATE olanlar, en kötü önce (aynı durumda en eski son süre önce);
 *  - unknownStates: etkin olup durumu bilinmeyen izleme sayısı (varsa "sorun yok" yeşili çizilmez);
 *  - silent: sunucu "alım sessiz" diyorsa (yeni GECİKTİ kararları tutuluyor) — yeşil çizilmez.
 */
export function heartbeatLateSummary(data, limit = 5) {
  const list = asArray(data?.rows)
  if (!list) return { known: false, rows: [], problems: 0, failed: 0, active: 0, unknownStates: 0, silent: false, more: 0 }
  const active = list.filter((m) => m && m.active !== false)
  const problems = active.filter((m) => HB_PROBLEM_STATES.includes(hbStateOf(m)))
  const rank = (m) => HB_STATES.indexOf(hbStateOf(m))
  const deadlineOf = (m) => { const v = zonedMs(m.deadline_at); return Number.isNaN(v) ? Number.POSITIVE_INFINITY : v }
  const sorted = problems.slice().sort((a, b) => rank(a) - rank(b) || deadlineOf(a) - deadlineOf(b)
    || str(a.name).localeCompare(str(b.name), 'tr'))
  const cap = Math.max(1, limit)
  return {
    known: true,
    rows: sorted.slice(0, cap),
    problems: problems.length,
    failed: problems.filter((m) => hbStateOf(m) === 'FAILED').length,
    active: active.length,
    unknownStates: active.filter((m) => hbStateOf(m) == null).length,
    silent: data?.silent === true,
    more: Math.max(0, sorted.length - cap),
  }
}

/** Kutu tonu: başarısız varsa kırmızı, başka sorun turuncu; sorun yoksa YALNIZ her durum biliniyor ve alım sessiz değilse yeşil. */
export function heartbeatTone(s) {
  if (!s.known) return 'muted'
  if (s.failed > 0) return 'danger'
  if (s.problems > 0) return 'warning'
  if (s.active === 0 || s.unknownStates > 0 || s.silent) return 'muted'
  return 'success'
}

// ── ISO hafta yardımcıları (haftalık rapor) ─────────────────────────────────────────────────────────

/** Bir UTC gününün ISO haftası: `{ year, week }`. */
export function isoWeekOf(utcMs) {
  const d = new Date(utcMs)
  const day = (d.getUTCDay() + 6) % 7
  const thursday = Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate() - day + 3)
  const year = new Date(thursday).getUTCFullYear()
  const firstThursday = Date.UTC(year, 0, 4)
  const fd = (new Date(firstThursday).getUTCDay() + 6) % 7
  const week1Thursday = firstThursday - fd * DAY_MS + 3 * DAY_MS
  return { year, week: 1 + Math.round((thursday - week1Thursday) / (7 * DAY_MS)) }
}

/** ISO yılının hafta sayısı (52 ya da 53): 28 Aralık her zaman yılın son haftasındadır. */
export function isoWeeksInYear(year) {
  return isoWeekOf(Date.UTC(year, 11, 28)).week
}

/** Önceki ISO hafta; geçersiz girdi → null. */
export function previousIsoWeek(year, week) {
  const y = Number(year); const w = Number(week)
  if (!Number.isInteger(y) || !Number.isInteger(w) || w < 1 || w > 53) return null
  if (w > 1) return { year: y, week: w - 1 }
  return { year: y - 1, week: isoWeeksInYear(y - 1) }
}

// ── Haftalık rapor ──────────────────────────────────────────────────────────────────────────────────

/** Kutuda gösterilen takım sayısı tavanı — her takım için geçmiş satırları ayrı okunur (istek sayısı sınırlı kalsın). */
export const WEEKLY_TEAMS_MAX = 3

export const WEEKLY_STATUSES = Object.freeze(['MISSING', 'DRAFT', 'REJECTED', 'PENDING_APPROVAL', 'APPROVED'])

/** Takımın bu haftaki önceliği (küçük = önce): eksik / iade / taslak önce, onay bekleyen sonra, onaylı en son. */
export function weeklyRank(status) {
  const i = WEEKLY_STATUSES.indexOf(status)
  return i < 0 ? -1 : i
}

/** Bu hafta satırlarını en kötüden sıralar (aynı durumda takım adına göre). */
export function sortWeeklyTeams(teams) {
  return (asArray(teams) || []).slice().sort((a, b) => weeklyRank(a?.status) - weeklyRank(b?.status)
    || str(a?.team_name).localeCompare(str(b?.team_name), 'tr'))
}

/** Durum etiketi anahtarı (mevcut haftalık rapor sözlüğü); gönderilmiş onaylı rapor "Gönderildi". Bilinmeyen → null. */
export function weeklyStatusKey(status, sentAt) {
  switch (status) {
    case 'MISSING': return 'wr.tw.stMissing'
    case 'DRAFT': return 'wr.statusDraft'
    case 'PENDING_APPROVAL': return 'wr.statusPending'
    case 'REJECTED': return 'wr.statusRejected'
    case 'APPROVED': return sentAt ? 'wr.statusSent' : 'wr.statusApproved'
    default: return null
  }
}

/** Satır rozet tonu: eksik / iade → kırmızı (son giriş geçtiyse) ya da turuncu; taslak turuncu; onay bekleyen mavi; onaylı yeşil. */
export function weeklyStatusTone(status, isPast) {
  if (status === 'APPROVED') return 'success'
  if (status === 'PENDING_APPROVAL') return 'info'
  if (status === 'REJECTED') return 'danger'
  if (status === 'MISSING' || status === 'DRAFT') return isPast ? 'danger' : 'warning'
  return 'muted'
}

/** Raporu kimin ilerlettiği (görünen ad): onaylı → onaylayan, onay bekleyen → gönderen, diğerleri → son düzenleyen. */
export function weeklyWho(row) {
  if (!row) return null
  const pick = row.status === 'APPROVED' ? (row.approved_by || row.submitted_by)
    : row.status === 'PENDING_APPROVAL' ? row.submitted_by
      : (row.updated_by || row.created_by)
  const v = str(pick || row.updated_by || row.created_by).trim()
  return v || null
}

/**
 * Haftalık rapor kutusu özeti. `data` getiricinin birleşik yanıtı: `{ year, week, due_at, is_past, teams, prev, history }`.
 * history: `{ [teamId]: { ok: bool, rows: [] } }` (rapor listesi okunamayan takımda ok=false → geçen hafta "okunamadı").
 * Dönüş: `{ known, dueAt, isPast, rows: [{team_id, team_name, now:{status, who, reportId, sentAt}, last:{status|null,
 * who, reportId, unknown}}], more, attention, missing, approved, total }`.
 */
export function weeklySummary(data) {
  const teams = asArray(data?.teams)
  if (!teams) return { known: false, rows: [], more: 0, attention: 0, missing: 0, approved: 0, total: 0, dueAt: null, isPast: false }
  const isPast = data?.is_past === true
  const prev = data?.prev || null
  const history = data?.history || {}
  const sorted = sortWeeklyTeams(teams)
  const rows = sorted.slice(0, WEEKLY_TEAMS_MAX).map((tm) => {
    const h = history[String(tm.team_id)]
    const ok = h?.ok === true
    const list = ok ? (asArray(h.rows) || []) : []
    const nowRow = list.find((r) => Number(r.report_year) === Number(data.year) && Number(r.week_no) === Number(data.week)) || null
    const lastRow = prev ? list.find((r) => Number(r.report_year) === prev.year && Number(r.week_no) === prev.week) || null : null
    return {
      team_id: tm.team_id,
      team_name: tm.team_name,
      now: { status: tm.status, who: weeklyWho(nowRow), reportId: tm.report_id ?? nowRow?.id ?? null, sentAt: tm.sent_at ?? null },
      last: ok && prev
        ? { status: lastRow ? lastRow.status : 'MISSING', who: weeklyWho(lastRow), reportId: lastRow?.id ?? null, sentAt: lastRow?.sent_at ?? null, unknown: false }
        : { status: null, who: null, reportId: null, sentAt: null, unknown: true },
    }
  })
  const missing = teams.filter((tm) => tm.status === 'MISSING').length
  const approved = teams.filter((tm) => tm.status === 'APPROVED').length
  const attention = teams.filter((tm) => tm.status === 'REJECTED' || (isPast && (tm.status === 'MISSING' || tm.status === 'DRAFT'))).length
  return {
    known: true, dueAt: data?.due_at || null, isPast, rows,
    more: Math.max(0, sorted.length - rows.length), attention, missing, approved, total: teams.length,
  }
}

/** Kutu tonu: dikkat isteyen (iade / süresi geçmiş) kırmızı; eksik / taslak turuncu; TÜM takımlar onaylı yeşil; geri kalan nötr. */
export function weeklyTone(s) {
  if (!s.known || s.total === 0) return 'muted'
  if (s.attention > 0) return 'danger'
  const statuses = s.rows.map((r) => r.now.status)
  if (s.missing > 0 || statuses.some((st) => st === 'MISSING' || st === 'DRAFT')) return 'warning'
  if (s.approved === s.total) return 'success'
  return 'muted'
}

// ── Bu haftanın yenileme planları ───────────────────────────────────────────────────────────────────

/** Kurum gününün anahtarı ('yyyy-MM-dd', Europe/Istanbul). */
export function istanbulDayKey(ms) {
  return new Date(ms + IST_OFFSET_MS).toISOString().slice(0, 10)
}

/** İstanbul takvim haftası (pazartesi–pazar) gün anahtarları: `{ today, monday, sunday }`. */
export function istanbulWeek(now = Date.now()) {
  const d = new Date(now + IST_OFFSET_MS)
  const dow = (d.getUTCDay() + 6) % 7
  const today = Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate())
  const monday = today - dow * DAY_MS
  const key = (ms) => new Date(ms).toISOString().slice(0, 10)
  return { today: key(today), monday: key(monday), sunday: key(monday + 6 * DAY_MS) }
}

const DAY_RE = /^\d{4}-\d{2}-\d{2}$/
const dayOf = (v) => { const s = str(v).slice(0, 10); return DAY_RE.test(s) ? s : null }

/**
 * Bu İstanbul haftasına tarihli yenileme planları: sertifikalar (`certs`, yenilemesi görülmüş `done` planlar hariç) ve alan
 * adı izlemeleri (`domains`). Dönüş `{ known, rows, more, past, total, week }`; satır `{ kind, key, name, day, team, by, past,
 * today }`, güne göre sıralı. Geçmiş gün (bu hafta, bugünden önce) planı yenilenmemişse `past`.
 */
export function renewalPlansSummary(data, now = Date.now(), limit = 6) {
  const certs = asArray(data?.certs)
  const domains = asArray(data?.domains)
  const week = istanbulWeek(now)
  if (!certs && !domains) return { known: false, rows: [], more: 0, past: 0, total: 0, week }
  const inWeek = (day) => day && day >= week.monday && day <= week.sunday
  const items = []
  for (const c of certs || []) {
    const day = dayOf(c?.renewal_planned_at)
    if (!inWeek(day) || c?.renewal_plan_state === 'done') continue
    items.push({ kind: 'cert', key: 'c:' + str(c.domain), name: str(c.domain), day, team: c.team_name || null,
      by: c.renewal_planned_by || null, domain: str(c.domain) })
  }
  for (const m of domains || []) {
    const day = dayOf(m?.renewal_planned_at)
    if (!inWeek(day)) continue
    items.push({ kind: 'domain', key: 'd:' + str(m.id), name: str(m.name || m.domain), sub: m.name && m.domain && m.name !== m.domain ? str(m.domain) : null,
      day, team: m.team_name || null, by: m.renewal_planned_by || null, id: m.id })
  }
  for (const it of items) { it.past = it.day < week.today; it.today = it.day === week.today }
  items.sort((a, b) => a.day.localeCompare(b.day) || a.name.localeCompare(b.name, 'tr'))
  const cap = Math.max(1, limit)
  return { known: true, rows: items.slice(0, cap), more: Math.max(0, items.length - cap), past: items.filter((i) => i.past).length, total: items.length, week }
}

/** Satırın hedefi: sertifika → Sertifika Panosu kart penceresi; alan adı izlemesi → izleme ayrıntısı. */
export function renewalTarget(row) {
  if (row.kind === 'cert' && row.domain) return { tab: 'dashboard', params: { domain: row.domain, open: 'cert' } }
  if (row.kind === 'domain' && row.id != null) return { tab: 'domain', params: { monitor: String(row.id) } }
  return null
}

/** Gün anahtarını okunur yazar (haftanın günü + gün + ay); saat dilimi kayması yok (yerel Date kurucusu). */
export function planDayText(day, lang) {
  if (!day) return '—'
  const [y, m, d] = day.split('-').map(Number)
  try {
    return new Date(y, m - 1, d).toLocaleDateString(lang === 'en' ? 'en-GB' : 'tr-TR', { weekday: 'short', day: 'numeric', month: 'short' })
  } catch {
    return day
  }
}

// ── Son değişiklikler ───────────────────────────────────────────────────────────────────────────────

export const RECENT_CHANGES_MAX = 10

/**
 * İzleme değişiklik geçmişinin en yeni satırları: `{ known, rows }` — satır `{ id, name, kind, event, actor, team, at,
 * deleted, target }`. Olay: duraklatma / sürdürme `active` alanından türetilir (konsolla aynı kural). Hedef izlemenin
 * Değişiklikler sekmesi; izleme silinmişse ya da sayfası yoksa İzleme Değişiklikleri konsolunda o satır.
 */
export function recentChangesSummary(data, limit = RECENT_CHANGES_MAX) {
  const list = asArray(data?.changes)
  if (!list) return { known: false, rows: [] }
  const rows = list.slice(0, Math.max(1, Math.min(limit, RECENT_CHANGES_MAX))).map((r) => {
    const link = changeLinkFor(r)
    const key = detailKey(r)
    return {
      id: `${str(r.kind)}-${str(r.resource_id)}-${str(r.seq)}`,
      name: resourceName(r),
      kind: str(r.kind).toLowerCase(),
      event: activeToggle(r.changes) || r.event_type || null,
      actor: r.actor_name || null,
      team: r.team_name || null,
      at: r.at || null,
      deleted: isDeleted(r),
      target: link ? { tab: link.tab, params: link.params } : key ? { tab: 'monitorchanges', params: { ch_id: key } } : null,
    }
  })
  return { known: true, rows }
}

// ── En gürültülü izlemeler ──────────────────────────────────────────────────────────────────────────

export const NOISY_MAX = 5

/** Gürültü analizinin (son 7 gün) en çok alarm açan hedefleri: `{ known, rows, total }`; hedef Alarm Geçmişi araması. */
export function noisySummary(data, limit = NOISY_MAX) {
  const top = asArray(data?.top)
  if (!top) return { known: false, rows: [], total: 0 }
  const rows = top.filter((r) => r && str(r.domain).trim()).slice(0, Math.max(1, Math.min(limit, NOISY_MAX))).map((r) => ({
    key: `${str(r.domain)}|${str(r.type)}`,
    domain: str(r.domain),
    type: r.type || null,
    monitorType: r.monitor_type || null,
    count: Number.isFinite(Number(r.count)) ? Number(r.count) : null,
    team: r.team_name || null,
  }))
  return { known: true, rows, total: top.length }
}

/** Satırın hedefi: Alarm Geçmişi'nde o hedefin alarmları (gürültü panelinin "alarmları göster" eylemiyle aynı). */
export function noisyTarget(row) {
  return row?.domain ? { tab: 'alerthistory', params: { q: row.domain } } : null
}

/** İzleme sayfası hedefi (ikincil): gürültü panelinin "İzlemeyi aç" kuralı. */
export function noisyMonitorTarget(row) {
  return noiseMonitorTarget({ monitorType: row?.monitorType, alertType: row?.type, domain: row?.domain })
}

// ── Yaklaşan bakım pencereleri ──────────────────────────────────────────────────────────────────────

export const MAINT_HORIZON_MS = 7 * DAY_MS

/**
 * 7 gün içinde BAŞLAYACAK bakım pencereleri (duraklatılmış / bitmiş hariç; sürmekte olanlar "Bakım" kutusunun işi):
 * `{ known, rows, more, total }` — satır `{ id, name, startMs, start, durationMinutes, allMonitors, targetCount }`, en yakın önce.
 */
export function maintenanceUpcomingSummary(list, now = Date.now(), limit = 6) {
  const rows = asArray(list)
  if (!rows) return { known: false, rows: [], more: 0, total: 0 }
  const items = []
  for (const w of rows) {
    if (!w || w.status === 'paused' || w.status === 'completed' || w.active === false) continue
    const startMs = zonedMs(w.next_occurrence)
    if (Number.isNaN(startMs) || startMs <= now || startMs > now + MAINT_HORIZON_MS) continue
    items.push({
      id: w.id, name: str(w.name) || '#' + str(w.id), startMs, start: w.next_occurrence,
      durationMinutes: Number.isFinite(Number(w.duration_minutes)) ? Number(w.duration_minutes) : null,
      allMonitors: w.all_monitors === true, targetCount: Number.isFinite(Number(w.target_count)) ? Number(w.target_count) : null,
    })
  }
  items.sort((a, b) => a.startMs - b.startMs || a.name.localeCompare(b.name, 'tr'))
  const cap = Math.max(1, limit)
  return { known: true, rows: items.slice(0, cap), more: Math.max(0, items.length - cap), total: items.length }
}

/** Süre metni: "45 dk" / "2 sa 30 dk" / "1 gün 2 sa" — çeviri anahtarlarıyla. */
export function durationParts(minutes) {
  const m = Number(minutes)
  if (!Number.isFinite(m) || m <= 0) return null
  const days = Math.floor(m / 1440); const hours = Math.floor((m % 1440) / 60); const mins = Math.round(m % 60)
  return { days, hours, mins }
}

/** "24 saat içinde" başlayacak mı (satır vurgusu). */
export function startsSoon(startMs, now = Date.now()) {
  return startMs - now <= DAY_MS
}
