// Kuantum geçişi — yol haritası ve yönetişim (paket K-D, 2026-12-24): saf kurallar (React yok).
// Sunucu sözleşmesi: PqcTimeline (kilometre taşları), PqcExceptionService (kabul edilmiş risk kaydı),
// PqcTeamPace (takım hızı). Listeler Java kaynağıyla AYNI sırada (kapı: pqcRoadmapModel.test.js kaynağı okur).

/** Kilometre taşı anahtarları — PqcTimeline.MILESTONES sırası (kalıcı; metin `pqp.road.m.<KEY>.*`). */
export const ROADMAP_MILESTONE_KEYS = Object.freeze([
  'LIFETIME_200', 'CHROME_P256_CA', 'CRP_SERVER_AUTH_ONLY', 'LIFETIME_100', 'LIFETIME_47',
  'EU_CRITICAL_2030', 'NIST_DEPRECATE', 'NIST_DISALLOW',
])

/** Ömür kurallı taşlar: sayı K-C ömür özetinden gelir (kabul edilmiş risk uygulanmaz). */
export const LIFETIME_MILESTONES = Object.freeze(['LIFETIME_200', 'LIFETIME_100', 'LIFETIME_47'])

/** Takım hızı kararları — PqcTeamPace.VERDICTS sırası (kalıcı; metin `pqp.tpace.verdict.<kod>`). */
export const TEAM_PACE_VERDICTS = Object.freeze(['on_track', 'behind', 'done', 'zero_unknown', 'unknown', 'collecting', 'passed'])

/** İstisna kuralları — PqcExceptionService ile AYNI (kapı kaynağı okur). */
export const PQC_EXCEPTION_REASON_MAX = 500
export const PQC_EXCEPTION_MAX_YEARS = 2
export const PQC_EXCEPTION_EXPIRING_SOON_DAYS = 30

/** Hatırlatma: hedef günden kaç gün önce (paket K-D madde 5). */
export const REMINDER_LEAD_DAYS = 30

/** Bu sınırdan yakın ve sayısı > 0 olan taş tehlike tonunda. */
export const ROADMAP_DANGER_DAYS = 90

const DAY_RE = /^(\d{4})-(\d{2})-(\d{2})$/

/** Gerçek bir `yyyy-MM-dd` günü mü (2026-02-31 değil). Geçersiz → null; geçerli → UTC gece yarısı ms. */
export function dayMs(day) {
  if (typeof day !== 'string') return null
  const m = DAY_RE.exec(day.trim())
  if (!m) return null
  const y = Number(m[1]), mo = Number(m[2]), d = Number(m[3])
  const ms = Date.UTC(y, mo - 1, d)
  const back = new Date(ms)
  if (back.getUTCFullYear() !== y || back.getUTCMonth() !== mo - 1 || back.getUTCDate() !== d) return null
  return ms
}

function dayOfMs(ms) {
  const d = new Date(ms)
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getUTCFullYear()}-${p(d.getUTCMonth() + 1)}-${p(d.getUTCDate())}`
}

/** Europe/Istanbul günü (sabit UTC+3, yaz saati yok). */
export function istanbulToday(nowMs = Date.now()) {
  return dayOfMs(nowMs + 3 * 60 * 60 * 1000)
}

/**
 * Sunucunun gönderdiği İstanbul bugünü (`timeline.today`, `/api/pqc/target` `today`) — geçerli YYYY-AA-GG değilse
 * (eski sunucu, bozuk alan) yerel İstanbul günü. Tarayıcı saati yanlış olsa da sunucunun günü kullanılır.
 */
export function serverToday(day, nowMs = Date.now()) {
  return typeof day === 'string' && dayMs(day) != null && /^\d{4}-\d{2}-\d{2}$/.test(day) ? day : istanbulToday(nowMs)
}

/** Güne gün ekle (geçersiz gün → null). */
export function addDays(day, n) {
  const ms = dayMs(day)
  if (ms == null || !Number.isFinite(n)) return null
  return dayOfMs(ms + n * 86_400_000)
}

/** Güne yıl ekle (29 Şubat → 28 Şubat, Java LocalDate.plusYears gibi). */
export function addYears(day, n) {
  const ms = dayMs(day)
  if (ms == null) return null
  const d = new Date(ms)
  const y = d.getUTCFullYear() + n
  const mo = d.getUTCMonth()
  const last = new Date(Date.UTC(y, mo + 1, 0)).getUTCDate()
  return dayOfMs(Date.UTC(y, mo, Math.min(d.getUTCDate(), last)))
}

/** İki gün arası gün farkı (b − a); geçersiz → null. */
export function daysBetween(a, b) {
  const x = dayMs(a), y = dayMs(b)
  if (x == null || y == null) return null
  return Math.round((y - x) / 86_400_000)
}

const num = (v) => (typeof v === 'number' && Number.isFinite(v) ? v : null)

/**
 * Sunucunun `timeline.milestones` dizisini çizim satırlarına çevirir. Bilinmeyen anahtar (yeni sunucu) atlanır — metni
 * yok; alan yoksa (eski sunucu) null döner → kart hiç çizilmez. Sayı yoksa {@code count: null} = "—" (asla 0).
 */
export function roadmapRows(timeline) {
  const list = timeline && Array.isArray(timeline.milestones) ? timeline.milestones : null
  if (!list) return null
  const rows = []
  for (const m of list) {
    if (!m || !ROADMAP_MILESTONE_KEYS.includes(m.key) || dayMs(m.date) == null) continue
    rows.push({
      key: m.key,
      date: m.date,
      yearEnd: m.precision === 'YEAR_END',
      inForce: m.in_force === true,
      daysLeft: num(m.days_left),
      sourceUrl: typeof m.source_url === 'string' && /^https:\/\//.test(m.source_url) ? m.source_url : null,
      count: num(m.count),
      unknown: num(m.unknown),
      accepted: num(m.accepted),
      considered: num(m.considered),
      lifetime: LIFETIME_MILESTONES.includes(m.key),
    })
  }
  return rows
}

/**
 * Bir taşın tonu: sayı bilinmiyorsa `unknown` (gri); etkilenen varsa yakınlığa göre `danger` / `warning`; hiç etkilenen
 * ve ölçülemeyen yoksa `clear` (yalnız TAM bilindiğinde). Ölçülemeyen satır varken "temiz" asla değil → `partial`.
 */
export function milestoneTone(row) {
  if (!row || row.count == null) return 'unknown'
  if (row.count > 0) {
    if (row.inForce || (row.daysLeft != null && row.daysLeft <= ROADMAP_DANGER_DAYS)) return 'danger'
    return 'warning'
  }
  if (row.unknown == null) return 'unknown'
  if (row.unknown > 0) return 'partial'
  if (!row.lifetime && (row.considered == null || row.considered === 0)) return 'unknown'
  return 'clear'
}

/** Takım hızı görünümü: sunucu `team_pace` bloğundan bir takımın kaydı; yoksa null (eski sunucu → rozet çizilmez). */
export function teamPaceOf(teamPace, teamId) {
  if (!teamPace || typeof teamPace !== 'object') return null
  if (teamPace.status === 'unavailable') return { verdict: 'unknown', unavailable: true }
  if (teamPace.status !== 'ok' || !teamPace.teams || typeof teamPace.teams !== 'object') return null
  const key = teamId == null ? 'none' : String(teamId)
  const v = teamPace.teams[key]
  if (!v || typeof v !== 'object') return null
  const verdict = TEAM_PACE_VERDICTS.includes(v.verdict) ? v.verdict : 'unknown'
  return {
    verdict,
    current: num(v.current),
    requiredWeekly: num(v.required_weekly),
    actualWeekly: num(v.actual_weekly),
    daysLeft: num(v.days_left),
    haveDays: num(v.have_days),
    since: typeof v.since === 'string' ? v.since : null,
    zeroDay: typeof v.zero_day === 'string' ? v.zero_day : null,
    targetDate: typeof v.target_date === 'string' ? v.target_date : null,
    unavailable: false,
  }
}

/** Takım hızı tonu: yalnız "yetişiyor" ve "tamam" yeşil; geride uyarı; geri kalan her şey nötr (bilinmeyen asla yeşil). */
export function teamPaceTone(verdict) {
  if (verdict === 'on_track' || verdict === 'done') return 'success'
  if (verdict === 'behind') return 'warning'
  return 'neutral'
}

/** Düzenleme formu (yeni kayıtta boş). */
export function exceptionForm(item) {
  return {
    reason: typeof item?.reason === 'string' ? item.reason : '',
    owner_user_id: item?.owner_user_id == null ? '' : String(item.owner_user_id),
    end_date: typeof item?.end_date === 'string' ? item.end_date : '',
  }
}

function codePoints(s) {
  return Array.from(s || '').length
}

/**
 * İstemci kuralları = sunucu: gerekçe zorunlu ve ≤ 500 karakter, sorumlu zorunlu, bitiş günü gerçek gün, bugünden önce
 * değil, bugünden en çok 2 yıl sonra. YALNIZ değişen alanlar denetlenir (eski kayıttaki değer başka düzenlemeyi kilitlemez).
 */
export function exceptionProblems(form, base, today) {
  const isNew = !base
  const prev = exceptionForm(base)
  const out = {}
  const reason = (form.reason || '').trim()
  if (isNew || reason !== prev.reason.trim()) {
    if (!reason) out.reason = 'required'
    else if (codePoints(reason) > PQC_EXCEPTION_REASON_MAX) out.reason = 'tooLong'
  }
  if ((isNew || String(form.owner_user_id || '') !== prev.owner_user_id) && !form.owner_user_id) out.owner_user_id = 'required'
  const end = (form.end_date || '').trim()
  if (isNew || end !== prev.end_date) {
    if (!end) out.end_date = 'required'
    else if (dayMs(end) == null) out.end_date = 'invalid'
    else if (today && daysBetween(today, end) < 0) out.end_date = 'past'
    else if (today && daysBetween(addYears(today, PQC_EXCEPTION_MAX_YEARS), end) > 0) out.end_date = 'tooFar'
  }
  return out
}

/**
 * Gönderilecek gövde: yeni kayıtta üç alan; düzenlemede yalnız değişenler + okunan `version`. Değişen yoksa null
 * (istek atılmaz).
 */
export function exceptionBody(form, base) {
  const reason = (form.reason || '').trim()
  const end = (form.end_date || '').trim()
  const owner = form.owner_user_id === '' ? null : form.owner_user_id
  if (!base) return { reason, owner_user_id: owner, end_date: end }
  const prev = exceptionForm(base)
  const body = {}
  if (reason !== prev.reason.trim()) body.reason = reason
  if (String(form.owner_user_id || '') !== prev.owner_user_id) body.owner_user_id = owner
  if (end !== prev.end_date) body.end_date = end
  if (Object.keys(body).length === 0) return null
  body.version = base.version
  return body
}

/** Bitiş gününün durumu: süresi dolmuş, yakında (≤ 30 gün), etkin ya da bilinmiyor. */
export function exceptionState(item, today) {
  if (item?.expired === true) return 'expired'
  const left = num(item?.days_left) ?? (today && item?.end_date ? daysBetween(today, item.end_date) : null)
  if (left == null) return 'unknown'
  if (left < 0) return 'expired'
  if (left <= PQC_EXCEPTION_EXPIRING_SOON_DAYS) return 'soon'
  return 'active'
}

/**
 * K-D inceleme: istisna sorumlusunun durumu. Sunucu kişi bilgisini (sorumlu, gerekçe, değiştiren) yalnız kaydın
 * takımına gösterir (`people_hidden`, paylaşım ya da 7/24 okuyucusu); takım taşımasında sorumlu temizlenebilir
 * (atanmamış: liste ve özet satırında `owner_assigned` false). Atanmamış ya da gizli
 * kişi "adı okunamayan kişi · pasif" diye gösterilmez.
 */
export function exceptionOwnerState(item) {
  if (!item) return { kind: 'unnamed', status: null }
  if (item.people_hidden === true) return { kind: 'hidden', status: null }
  // Yalnız sunucunun açık alanı: owner_user_id kapsam dışı okuyana (silinmiş kişi dahil) null döner — "atanmamış" sayılmaz
  if (item.owner_assigned === false) return { kind: 'none', status: null }
  const status = item.owner_deleted === true ? 'deleted' : item.owner_active === false ? 'inactive' : null
  return { kind: item.owner_name ? 'named' : 'unnamed', status }
}

/** Sorumlu metni ("Sorumlu: {0}" içine): ad (+ pasif / silinmiş), "atanmamış" ya da "yalnız kaydın takımına görünür". */
export function exceptionOwnerText(item, t) {
  const s = exceptionOwnerState(item)
  if (s.kind === 'hidden') return t('pqx.f.ownerHidden')
  if (s.kind === 'none') return t('pqx.f.ownerNone')
  const name = item.owner_name || t('pqx.f.ownerUnnamed')
  if (s.status === 'deleted') return `${name} · ${t('pqx.f.ownerDeleted')}`
  if (s.status === 'inactive') return `${name} · ${t('pqx.f.ownerInactive')}`
  return name
}

/**
 * Kritik sertifikadan hatırlatma ön dolgusu: başlık (çağıran çevirir, {@code title}), bitiş = hedef gün − 30 gün (bugünden
 * önce değil), bağlantı = sertifika penceresi. Hedef gün okunamazsa Chrome kural günü.
 */
export function reminderPrefill({ domain, title, notes = null, targetDate, today, origin }) {
  const base = dayMs(targetDate) == null ? '2027-03-15' : targetDate
  let due = addDays(base, -REMINDER_LEAD_DAYS)
  if (today && dayMs(today) != null && daysBetween(today, due) < 0) due = today
  const o = typeof origin === 'string' && /^https?:\/\//.test(origin) ? origin.replace(/\/+$/, '') : null
  const url = o && domain ? `${o}/?tab=dashboard&domain=${encodeURIComponent(domain)}&open=cert` : ''
  return { title: String(title || '').slice(0, 200), notes: notes == null ? '' : String(notes).slice(0, 4000), url, due_date: due }
}

/**
 * Hatırlatmanın sahibi: kaydın takımı yazılabilirse TAKIM, yoksa kişisel. {@code teams} = `/api/reminders` yanıtının
 * takım listesi (`can_write`). Kaydın kendi takımı dışında bir takım ASLA seçilmez (başka takımın hatırlatması
 * olurdu); ikisi de olmuyorsa null — çağıran "oluşturamazsınız" der.
 */
export function reminderOwner(teamId, teams, canPersonal) {
  const writable = Array.isArray(teams) && teamId != null
    && teams.some((t) => String(t?.id) === String(teamId) && t?.can_write !== false)
  if (writable) return { owner_type: 'TEAM', team_id: teamId }
  if (canPersonal !== false) return { owner_type: 'USER', team_id: null }
  return null
}

/**
 * Eylem satırı için kabul edilebilir mi — sunucu kuralının (SessionScope.canWriteInventoryOwn = yönetir || üyedir) aynası:
 * genel yönetici her takım; aksi hâlde takım üye listesinde (paylaşım/grant ile gelmemiş) ya da kişinin yönettiği
 * takımlarda (`/me/permissions` scope.manage_team_ids). Takımsız kayıt yalnız genel yöneticiye.
 */
export function canAcceptRisk(teamId, writeTeams, globalAdmin = false, manageTeamIds = null) {
  if (globalAdmin) return true
  if (teamId == null) return false
  if (Array.isArray(manageTeamIds) && manageTeamIds.some((id) => String(id) === String(teamId))) return true
  if (!Array.isArray(writeTeams)) return false
  return writeTeams.some((t) => String(t?.id) === String(teamId) && t?.grant !== true)
}
