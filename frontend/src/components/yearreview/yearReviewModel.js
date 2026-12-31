/**
 * Yıl Özeti (`?tab=yearreview`, 2026-12-31) — SAF yardımcılar. Ekran, PDF ve PNG afişi AYNI kuralları buradan okur:
 * hangi bölüm hangi grupta, hangi rakam nasıl biçimlenir, bilinmeyen değer nasıl yazılır.
 *
 * Kurallar:
 *  - Bilinmeyen (null / sayı değil) değer "—" yazılır, asla 0 ya da yeşil değildir.
 *  - Ay serileri 12 noktadır; veri olmayan ay `null` kalır (grafikte boşluk), komşuları boş tek değer `lone` işaretlidir.
 *  - Sunucu metin sınırları (`TEXT_LIMITS`) `YearReviewTexts.java` ile aynıdır (test Java kaynağını okur).
 *  - Hiçbir işlev tarayıcı / ağ çağrısı yapmaz.
 */

export const URL_KEY = 'yr_y'

/** Bölüm anahtarları — sunucunun `sections` haritasındaki adlar (kalıcı). */
export const SECTION_KEYS = ['usage', 'screens', 'monitoring', 'alarms', 'notifications', 'certificates', 'processes', 'thanks', 'product']

/** Ekran / PDF grupları: başlık anahtarı `yr.group.<key>`. */
export const GROUPS = [
  { key: 'usage', sections: ['usage', 'screens'] },
  { key: 'monitoring', sections: ['monitoring', 'alarms', 'notifications', 'certificates'] },
  { key: 'processes', sections: ['processes', 'thanks'] },
  { key: 'product', sections: ['product'] },
]

/** Metin sınırları — sunucudaki `YearReviewTexts` sabitleriyle aynı. */
export const TEXT_LIMITS = { intro: 2000, thanks: 2000, invite: 1000, highlights: 15, highlightTitle: 80, highlightBody: 300 }
export const TEXT_FIELDS = ['intro', 'thanks', 'invite']

export const METHOD_KEYS = ['LDAP', 'LOCAL', 'OTP_PUSH', 'OTP_EMAIL', 'REMEMBER_ME', 'UNKNOWN']
export const LEVEL_KEYS = ['CRITICAL', 'HIGH', 'WARNING']
export const QUANTUM_KEYS = ['CRITICAL', 'RISK', 'PARTIAL', 'READY', 'UNKNOWN', 'NOT_APPLICABLE']
export const TLS_GRADE_ORDER = ['A+', 'A', 'B', 'C', 'D', 'F']
export const FEEDBACK_CATEGORIES = ['BLOCKER', 'ANNOYANCE', 'SUGGESTION', 'DOMAIN_TRANSFER', 'OTHER']
export const YEAR_STATES = ['live', 'frozen', 'pending_freeze']

/** İzleme türü → menü etiketi anahtarı (izleme sayfalarının adları). */
export const MONITOR_TYPE_KEYS = {
  http: 'nav.http', keyword: 'nav.keyword', page: 'nav.page', pagespeed: 'nav.pagespeed', ping: 'nav.ping', port: 'nav.port',
  dns: 'nav.dns', domain: 'nav.domainmon', scripted: 'nav.scripted', dbquery: 'nav.dbquery', heartbeat: 'nav.heartbeat',
  cert: 'yr.type.cert', uptime: 'yr.type.uptime',
}

// ── Sunucu yanıtı ──────────────────────────────────────────────────────────────

export function codeOf(res) {
  return res?.code || res?.errorInfo?.code || res?.error_code || null
}

export function statusOf(res) {
  const s = Number(res?.errorInfo?.status ?? res?.status)
  return Number.isFinite(s) ? s : 0
}

/**
 * Başarısız yanıtın türü: `forbidden` (403), `unsupported` (eski pod: 405 ya da kodu `YEAR_REVIEW_NOT_FOUND` olmayan 404),
 * `notFound` (geçersiz yıl), `busy` (503 `YEAR_REVIEW_BUSY`), yoksa `failed`.
 */
export function failureKind(res) {
  const status = statusOf(res)
  const code = codeOf(res)
  if (status === 403) return 'forbidden'
  if (status === 405) return 'unsupported'
  if (status === 404) return code === 'YEAR_REVIEW_NOT_FOUND' ? 'notFound' : 'unsupported'
  if (status === 503 && code === 'YEAR_REVIEW_BUSY') return 'busy'
  return 'failed'
}

/** Sunucunun önerdiği bekleme (sn) — gövde `retry_after_seconds`, yoksa `Retry-After` başlığı; bilinmiyorsa null. */
export function retryAfterSeconds(res) {
  const raw = res?.retry_after_seconds ?? res?.errorInfo?.retryAfter ?? res?.retryAfter
  const n = Number(raw)
  return Number.isFinite(n) && n > 0 ? Math.ceil(n) : null
}

export function sectionOf(data, key) {
  const s = data?.sections?.[key]
  return s && typeof s === 'object' ? s : null
}

/** `ok` | `unreadable` | `empty` | `missing` (eski sunucu ya da hiç gelmedi — bilinmiyor). */
export function sectionState(sec) {
  if (!sec) return 'missing'
  if (sec.state === 'unreadable') return 'unreadable'
  if (sec.state === 'empty') return 'empty'
  return 'ok'
}

/** Bölümün kısmen okunamayan alanları (`errors` haritasının anahtarları). */
export function partialErrors(sec) {
  const e = sec?.errors
  return e && typeof e === 'object' ? Object.keys(e) : []
}

// ── Biçimlendirme ──────────────────────────────────────────────────────────────

export const UNKNOWN = '—'

export function localeOf(lang) {
  return lang === 'en' ? 'en-GB' : 'tr-TR'
}

const NUM_FMT = new Map()
function numberFormat(lang, digits) {
  const key = `${lang}|${digits}`
  let f = NUM_FMT.get(key)
  if (!f) {
    f = new Intl.NumberFormat(localeOf(lang), { minimumFractionDigits: digits, maximumFractionDigits: digits })
    NUM_FMT.set(key, f)
  }
  return f
}

export function isNum(v) {
  return v != null && v !== '' && typeof v !== 'boolean' && Number.isFinite(Number(v))
}

export function fmtNumber(v, lang, digits = 0) {
  if (!isNum(v)) return UNKNOWN
  return numberFormat(lang, digits).format(Number(v))
}

/** Yüzde — TR "%99,87", EN "99.87%". */
export function fmtPct(v, lang, digits = 1) {
  if (!isNum(v)) return UNKNOWN
  const n = numberFormat(lang, digits).format(Number(v))
  return lang === 'en' ? `${n}%` : `%${n}`
}

function parseDay(day) {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(day || ''))
  if (!m) return null
  const d = new Date(Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3])))
  return Number.isNaN(d.getTime()) ? null : d
}

/** "2026-11-18" → "18 Kasım 2026" / "18 November 2026"; okunamazsa "—". */
export function fmtDay(day, lang) {
  const d = parseDay(day)
  if (!d) return UNKNOWN
  return new Intl.DateTimeFormat(localeOf(lang), { day: 'numeric', month: 'long', year: 'numeric', timeZone: 'UTC' }).format(d)
}

/** "2026-11" → kısa ("Kas") ya da uzun ("Kasım 2026") ay adı. */
export function fmtMonth(month, lang, style = 'short') {
  const m = /^(\d{4})-(\d{2})$/.exec(String(month || ''))
  if (!m) return UNKNOWN
  const d = new Date(Date.UTC(Number(m[1]), Number(m[2]) - 1, 1))
  const opts = style === 'long' ? { month: 'long', year: 'numeric', timeZone: 'UTC' } : { month: 'short', timeZone: 'UTC' }
  return new Intl.DateTimeFormat(localeOf(lang), opts).format(d).replace('.', '')
}

/** Sunucu damgası: bölgesiz değer UTC'dir (`yyyy-MM-ddTHH:mm:ss`) — yerel saat sanılmasın diye `Z` eklenir. */
export function parseStamp(iso) {
  if (!iso) return null
  let s = String(iso)
  if (/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d{1,9})?)?$/.test(s)) s += 'Z'
  const d = new Date(s)
  return Number.isNaN(d.getTime()) ? null : d
}

/** ISO an → İstanbul tarih + saat. */
export function fmtStamp(iso, lang) {
  if (!iso) return UNKNOWN
  const d = parseStamp(iso) ?? new Date(NaN)
  if (Number.isNaN(d.getTime())) return UNKNOWN
  return new Intl.DateTimeFormat(localeOf(lang), {
    day: 'numeric', month: 'long', year: 'numeric', hour: '2-digit', minute: '2-digit', timeZone: 'Europe/Istanbul',
  }).format(d)
}

/** Dakika → "7 dk" / "2,5 sa" / "1,2 gün" (TR) — "7 min" / "2.5 h" / "1.2 d" (EN). */
export function fmtDuration(t, minutes, lang) {
  if (!isNum(minutes)) return UNKNOWN
  const m = Number(minutes)
  if (m < 60) return t('yr.dur.min', fmtNumber(m, lang, m < 10 && m % 1 !== 0 ? 1 : 0))
  if (m < 1440) return t('yr.dur.hour', fmtNumber(m / 60, lang, 1))
  return t('yr.dur.day', fmtNumber(m / 1440, lang, 1))
}

/** Haftanın günü (1 = Pazartesi … 7 = Pazar). */
export function weekdayName(n, lang, style = 'long') {
  const i = Number(n)
  if (!Number.isInteger(i) || i < 1 || i > 7) return UNKNOWN
  // 2024-01-01 bir Pazartesi'dir.
  const d = new Date(Date.UTC(2024, 0, i))
  return new Intl.DateTimeFormat(localeOf(lang), { weekday: style, timeZone: 'UTC' }).format(d)
}

/** Sekme kimliği → sayfa adı (pageMeta başlığı; yoksa kimliğin kendisi). */
export function tabName(t, id) {
  if (!id) return UNKNOWN
  const key = `meta.tab.${id}.title`
  const v = t(key)
  return v === key ? t('yr.otherPage') : v
}

export function monitorTypeName(t, type) {
  if (!type) return UNKNOWN
  const key = MONITOR_TYPE_KEYS[type]
  if (!key) return t('yr.otherType')
  const v = t(key)
  return v === key ? t('yr.otherType') : v
}

export function alertTypeName(t, type) {
  if (!type) return UNKNOWN
  const key = `incov.type.${type}`
  const v = t(key)
  return v === key ? String(type) : v
}

// ── Seriler ────────────────────────────────────────────────────────────────────

/** 12 aylık seri: `{month, index, value|null, lone}`. Eksik ay / sayı olmayan değer null'dır. */
export function monthSeries(rows, year, key) {
  const byMonth = new Map()
  if (Array.isArray(rows)) {
    for (const r of rows) {
      if (r && typeof r.month === 'string') byMonth.set(r.month, r[key])
    }
  }
  const out = []
  for (let i = 0; i < 12; i++) {
    const month = `${year}-${String(i + 1).padStart(2, '0')}`
    const raw = byMonth.get(month)
    out.push({ month, index: i, value: isNum(raw) ? Number(raw) : null, lone: false })
  }
  for (let i = 0; i < 12; i++) {
    const p = out[i]
    if (p.value == null) continue
    const prev = i > 0 ? out[i - 1].value : null
    const next = i < 11 ? out[i + 1].value : null
    p.lone = prev == null && next == null
  }
  return out
}

export function seriesMax(points) {
  let max = 0
  for (const p of points || []) if (p.value != null && p.value > max) max = p.value
  return max
}

export function hasSeriesData(points) {
  return (points || []).some((p) => p.value != null)
}

/** Isı haritası: 7 satır (Pzt…Paz) × 24 saat; `level` 0–4. Biçimi bozuk girdi → null. */
export function heatCells(matrix) {
  if (!Array.isArray(matrix) || matrix.length !== 7) return null
  let max = 0
  for (const row of matrix) {
    if (!Array.isArray(row) || row.length !== 24) return null
    for (const v of row) if (isNum(v) && Number(v) > max) max = Number(v)
  }
  return {
    max,
    rows: matrix.map((row, wi) => ({
      weekday: wi + 1,
      cells: row.map((v, hour) => {
        const value = isNum(v) ? Number(v) : 0
        const level = value <= 0 || max <= 0 ? 0 : Math.max(1, Math.ceil((value / max) * 4))
        return { hour, value, level }
      }),
    })),
  }
}

/** En yoğun saat dilimleri (ekran okuyucu özeti): en çok oturum olan ilk `n` hücre. */
export function busiestCells(heat, n = 3) {
  if (!heat) return []
  const all = []
  for (const r of heat.rows) for (const c of r.cells) if (c.value > 0) all.push({ weekday: r.weekday, hour: c.hour, value: c.value })
  all.sort((a, b) => b.value - a.value || a.weekday - b.weekday || a.hour - b.hour)
  return all.slice(0, n)
}

/**
 * Pay satırları: `{key, value, pct}` — sıralı anahtar listesine göre (listede olmayan anahtarlar sonda, adına göre).
 * `includeZero` false ise 0 değerli anahtarlar düşer. Toplam 0 ya da bilinmiyorsa pct null'dır.
 */
export function shareRows(map, order = [], { includeZero = false } = {}) {
  if (!map || typeof map !== 'object') return []
  const keys = Object.keys(map)
  const known = order.filter((k) => keys.includes(k))
  const rest = keys.filter((k) => !order.includes(k)).sort()
  let total = 0
  for (const k of keys) if (isNum(map[k])) total += Number(map[k])
  const rows = []
  for (const key of [...known, ...rest]) {
    const v = map[key]
    if (!isNum(v)) continue
    const value = Number(v)
    if (!includeZero && value === 0) continue
    rows.push({ key, value, pct: total > 0 ? Math.round((value / total) * 1000) / 10 : null })
  }
  return rows
}

/** Liste satırlarını paya çevirir (en büyüğe göre çubuk uzunluğu). */
export function barRows(rows, valueKey) {
  const list = Array.isArray(rows) ? rows.filter((r) => r && isNum(r[valueKey])) : []
  let max = 0
  for (const r of list) max = Math.max(max, Number(r[valueKey]))
  return list.map((r) => ({ ...r, ratio: max > 0 ? Number(r[valueKey]) / max : 0 }))
}

// ── Yıllar ve adres ─────────────────────────────────────────────────────────────

export function yearList(yearsData) {
  const arr = Array.isArray(yearsData?.years) ? yearsData.years : []
  return arr.filter((y) => Number.isInteger(Number(y?.year))).map((y) => ({ ...y, year: Number(y.year) }))
}

/**
 * Varsayılan yıl: Ocak ayında (yeni yılın ilk günleri) bir önceki yıl listedeyse o — "yıl nasıl geçti" sorusu biten yıla
 * aittir; aksi hâlde listenin ilki (en yeni).
 */
export function defaultYear(yearsData, now = new Date()) {
  const list = yearList(yearsData)
  if (!list.length) return null
  const current = Number(yearsData?.current_year) || now.getFullYear()
  const istanbulMonth = Number(new Intl.DateTimeFormat('en-GB', { month: 'numeric', timeZone: 'Europe/Istanbul' }).format(now))
  if (istanbulMonth === 1 && list.some((y) => y.year === current - 1)) return current - 1
  return list[0].year
}

export function parseYearParam(search) {
  try {
    const raw = new URLSearchParams(search || '').get(URL_KEY)
    if (!raw || !/^\d{4}$/.test(raw)) return null
    return Number(raw)
  } catch {
    return null
  }
}

/** URL'deki yıl listedeyse o, yoksa varsayılan. */
export function pickYear(yearsData, requested, now = new Date()) {
  const list = yearList(yearsData)
  if (requested != null && list.some((y) => y.year === requested)) return requested
  return defaultYear(yearsData, now)
}

export function urlMapping(year, def) {
  return { [URL_KEY]: year != null && year !== def ? String(year) : null }
}

export function yearStateOf(yearsData, year) {
  const y = yearList(yearsData).find((r) => r.year === year)
  return y && YEAR_STATES.includes(y.state) ? y.state : null
}

export function fileBase(year, lang) {
  return lang === 'en' ? `site-monitor-year-in-review-${year}` : `site-monitor-yil-ozeti-${year}`
}

// ── Rakamlar ───────────────────────────────────────────────────────────────────

/**
 * Bir bölümün rakam listesi: `{id, value, kind, sub?}` (`kind`: number | number1 | pct | pct2 | duration | day | text).
 * Etiket anahtarı `yr.f.<bölüm>.<id>`. Okunamayan bölüm → boş liste.
 */
export function sectionFigures(key, sec) {
  if (sectionState(sec) !== 'ok') return []
  const s = sec
  const lvl = s.by_level || {}
  const ren = s.renewals || {}
  // Yenileme sayıları sertifika geçmişinin saklama süresi dışına düştüyse sunucu null + errors.renewals = 'retention' yollar.
  const renRetention = s.errors?.renewals === 'retention' ? { retention: true } : null
  switch (key) {
    case 'usage':
      return [
        { id: 'users', value: s.users, kind: 'number' },
        { id: 'sessions', value: s.sessions, kind: 'number' },
        { id: 'avg_sessions', value: s.avg_sessions, kind: 'number1' },
        { id: 'new_users', value: s.new_users_total, kind: 'number', atLeast: s.new_users_truncated === true },
        { id: 'busiest_day', value: s.busiest_day?.day ?? null, kind: 'day', sub: s.busiest_day ? { sessions: s.busiest_day.sessions, weekday: s.busiest_day.weekday } : null },
      ]
    case 'screens':
      return [
        { id: 'screens_used', value: s.screens_used, kind: 'number' },
        { id: 'visits', value: s.visits, kind: 'number' },
        { id: 'hours', value: s.hours, kind: 'number1' },
        { id: 'peak_people', value: s.peak_people, kind: 'number' },
      ]
    case 'monitoring':
      return [
        { id: 'active', value: s.active, kind: 'number', sub: { total: s.total } },
        { id: 'checks', value: s.checks, kind: 'number' },
        { id: 'availability', value: s.availability_pct, kind: 'pct2' },
        { id: 'types', value: Array.isArray(s.types) ? s.types.filter((x) => isNum(x?.total) && Number(x.total) > 0).length : null, kind: 'number' },
      ]
    case 'alarms':
      return [
        { id: 'opened', value: s.opened, kind: 'number' },
        { id: 'closed', value: s.closed, kind: 'number' },
        { id: 'critical', value: lvl.CRITICAL ?? null, kind: 'number' },
        { id: 'mtta', value: s.mtta_minutes, kind: 'duration', sub: { sample: s.mtta_sample, avg: s.mtta_avg_minutes } },
        { id: 'mttr', value: s.mttr_minutes, kind: 'duration', sub: { sample: s.mttr_sample, avg: s.mttr_avg_minutes } },
      ]
    case 'notifications':
      return [
        { id: 'email', value: s.email, kind: 'number', sub: { from: s.email_from } },
        { id: 'push', value: s.push, kind: 'number', sub: { from: s.push_from } },
        { id: 'noc', value: s.noc, kind: 'number' },
        { id: 'storm_prevented', value: s.storm_prevented, kind: 'number', sub: { from: s.storm_from } },
      ]
    case 'certificates':
      return [
        { id: 'network', value: s.network, kind: 'number' },
        { id: 'uploaded', value: s.uploaded, kind: 'number' },
        { id: 'renewals', value: ren.renewals ?? null, kind: 'number', sub: renRetention },
        { id: 'before_expiry', value: ren.before_expiry ?? null, kind: 'number', sub: renRetention },
        { id: 'lapses', value: ren.lapses ?? null, kind: 'number', sub: renRetention },
      ]
    case 'processes':
      return [
        { id: 'incidents', value: s.incidents, kind: 'number' },
        { id: 'postmortems', value: s.postmortems, kind: 'number' },
        { id: 'actions_done', value: s.actions_done, kind: 'number', sub: { total: s.actions } },
        { id: 'weekly_reports', value: s.weekly_reports, kind: 'number' },
        { id: 'channel_reports', value: s.channel_reports, kind: 'number', sub: { channels: s.channel_report_channels } },
        { id: 'routine_days', value: s.routine_days, kind: 'number', sub: { teams: s.routine_teams } },
        { id: 'reminders_done', value: s.reminders_done, kind: 'number' },
        { id: 'teams', value: s.teams, kind: 'number' },
      ]
    case 'thanks':
      return [
        { id: 'feedback', value: s.feedback, kind: 'number', atLeast: s.feedback_truncated === true },
        { id: 'feedback_people', value: s.feedback_people, kind: 'number', atLeast: s.feedback_truncated === true },
        { id: 'team_count', value: s.team_count, kind: 'number', atLeast: s.teams_truncated === true },
      ]
    case 'product':
      return [
        { id: 'releases', value: s.releases, kind: 'number' },
        { id: 'feat', value: s.feat, kind: 'number' },
        { id: 'fix', value: s.fix, kind: 'number' },
        { id: 'perf', value: s.perf, kind: 'number' },
        { id: 'last_version', value: s.last_version || null, kind: 'text' },
      ]
    default:
      return []
  }
}

export function isKnown(fig) {
  if (!fig) return false
  if (fig.kind === 'text') return typeof fig.value === 'string' && fig.value.trim() !== ''
  if (fig.kind === 'day') return parseDay(fig.value) != null
  return isNum(fig.value)
}

/** Rakamın ekran / PDF metni. Okuma sınırına takılan sayı (`atLeast`) "en az N" yazılır. */
export function formatFigure(fig, t, lang) {
  if (!isKnown(fig)) return UNKNOWN
  if (fig.atLeast === true && (fig.kind === 'number' || fig.kind === undefined)) {
    return t('yr.atLeast', fmtNumber(fig.value, lang, 0))
  }
  switch (fig.kind) {
    case 'number1': return fmtNumber(fig.value, lang, 1)
    case 'pct': return fmtPct(fig.value, lang, 1)
    case 'pct2': return fmtPct(fig.value, lang, 2)
    case 'duration': return fmtDuration(t, fig.value, lang)
    case 'day': return fmtDay(fig.value, lang)
    case 'text': return String(fig.value)
    default: return fmtNumber(fig.value, lang, 0)
  }
}

/** Rakamın alt satırı (bağlam) — yoksa ''. */
export function figureSub(fig, t, lang) {
  const s = fig?.sub
  if (!s) return ''
  if (s.retention === true) return t('yr.sub.retention')
  switch (fig.id) {
    case 'busiest_day':
      return isNum(s.sessions) ? t('yr.sub.busiestDay', weekdayName(s.weekday, lang), fmtNumber(s.sessions, lang)) : ''
    case 'active':
      return isNum(s.total) ? t('yr.sub.ofTotal', fmtNumber(s.total, lang)) : ''
    case 'actions_done':
      return isNum(s.total) ? t('yr.sub.ofActions', fmtNumber(s.total, lang)) : ''
    case 'mtta':
    case 'mttr':
      return isNum(s.sample) ? t('yr.sub.sample', fmtNumber(s.sample, lang), fmtDuration(t, s.avg, lang)) : ''
    case 'email':
    case 'push':
    case 'storm_prevented':
      return s.from ? t('yr.sub.since', fmtDay(s.from, lang)) : ''
    case 'channel_reports':
      return isNum(s.channels) ? t('yr.sub.channels', fmtNumber(s.channels, lang)) : ''
    case 'routine_days':
      return isNum(s.teams) ? t('yr.sub.teams', fmtNumber(s.teams, lang)) : ''
    default:
      return ''
  }
}

/** Ana rakamlar (kahraman kartı, PDF ilk tablo, PNG afişi). Okunamayan bölümün rakamı null'dır. */
export const KEY_FIGURES = [
  { id: 'users', section: 'usage', field: 'users' },
  { id: 'sessions', section: 'usage', field: 'sessions' },
  { id: 'monitors', section: 'monitoring', field: 'active' },
  { id: 'checks', section: 'monitoring', field: 'checks' },
  { id: 'alarms', section: 'alarms', field: 'opened' },
  { id: 'releases', section: 'product', field: 'releases' },
]

export function keyFigures(data) {
  return KEY_FIGURES.map((k) => {
    const sec = sectionOf(data, k.section)
    const value = sectionState(sec) === 'ok' && isNum(sec[k.field]) ? Number(sec[k.field]) : null
    return { id: k.id, section: k.section, value }
  })
}

/** Dönem cümlesi: biten yıl "1 Ocak – 31 Aralık 2026", canlı yıl "… – bugün". */
export function periodText(data, t, lang) {
  const p = data?.period
  if (!p) return UNKNOWN
  if (data.live) return t('yr.period.live', fmtDay(p.from, lang), fmtDay(p.through, lang))
  return t('yr.period.closed', fmtDay(p.from, lang), fmtDay(p.to, lang))
}

/**
 * Kaynak satırı: dondurulmuş özet "Donduruldu: <tarih>", yeniden hesaplanmışsa "Yeniden hesaplandı: <tarih>",
 * canlı özet "Hesaplandı: <tarih>". Kişi adı yalnız ekranda ve yalnız `withName` ile (sunucu adı yalnız genel
 * yöneticiye yollar); PDF, afiş ve e-posta adı hiç yazmaz.
 */
export function sourceText(data, t, lang, { withName = false } = {}) {
  if (data?.source === 'snapshot' && data.frozen_at) {
    const at = fmtStamp(data.frozen_at, lang)
    const name = withName && typeof data.frozen_by_name === 'string' && data.frozen_by_name.trim() ? data.frozen_by_name.trim() : null
    if (data.recomputed === true) return name ? t('yr.hero.recomputedAt', at, name) : t('yr.hero.recomputedAtPlain', at)
    return name ? t('yr.hero.frozenAt', at, name) : t('yr.hero.frozenAtPlain', at)
  }
  return data?.computed_at ? t('yr.hero.computedAt', fmtStamp(data.computed_at, lang)) : ''
}

/** Yeniden hesapta yenilenen bölümlerin adları ("Kullanım, Bildirimler"). Bilinmeyen anahtar atlanır. */
export function refreshedSectionsText(keys, t) {
  const names = (Array.isArray(keys) ? keys : [])
    .map((k) => { const key = `yr.sec.${k}`; const v = t(key); return v === key ? null : v })
    .filter(Boolean)
  return names.length ? names.join(', ') : UNKNOWN
}

/** Ekran kullanımı kısmi mi (yılın başından değil)? */
export function screensPartial(sec, year) {
  if (sectionState(sec) !== 'ok' || !sec.covered_from) return false
  return String(sec.covered_from) > `${year}-01-01`
}

/** Bir tarih yılın ilk gününden sonraysa (veri o günden beri tutuluyor) true. */
export function startsLate(day, year) {
  return typeof day === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(day) && day > `${year}-01-01` && day.startsWith(String(year))
}

/**
 * PDF / dışa aktarım için bölüm satırları: `[{group, sections: [{key, state, rows: [[etiket, değer, alt]]}]}]`.
 */
export function exportGroups(data, t, lang) {
  return GROUPS.map((g) => ({
    key: g.key,
    title: t(`yr.group.${g.key}`),
    sections: g.sections.map((key) => {
      const sec = sectionOf(data, key)
      const state = sectionState(sec)
      const rows = sectionFigures(key, sec).map((f) => [t(`yr.f.${key}.${f.id}`), formatFigure(f, t, lang), figureSub(f, t, lang)])
      return { key, title: t(`yr.sec.${key}`), state, rows }
    }),
  }))
}

// ── Metin düzenleme ─────────────────────────────────────────────────────────────

export function normalizeHighlights(list) {
  return (Array.isArray(list) ? list : []).map((h) => ({ title: String(h?.title ?? ''), body: String(h?.body ?? '') }))
}

export function textsForm(texts) {
  return {
    intro: String(texts?.intro ?? ''),
    thanks: String(texts?.thanks ?? ''),
    invite: String(texts?.invite ?? ''),
    highlights: normalizeHighlights(texts?.highlights),
  }
}

function sameHighlights(a, b) {
  if (a.length !== b.length) return false
  return a.every((h, i) => h.title === b[i].title && h.body === b[i].body)
}

/** Yalnız değişen alanlar + `version`; değişiklik yoksa null. Boş vurgu satırları gönderilmez. */
export function textsDiff(form, base, version) {
  const body = {}
  for (const f of TEXT_FIELDS) {
    if ((form[f] ?? '') !== (base[f] ?? '')) body[f] = form[f] ?? ''
  }
  const cleaned = normalizeHighlights(form.highlights).filter((h) => h.title.trim() !== '' || h.body.trim() !== '')
  if (!sameHighlights(cleaned, normalizeHighlights(base.highlights))) body.highlights = cleaned
  if (!Object.keys(body).length) return null
  return { version: Number(version) || 0, ...body }
}

/**
 * "Son hâli yükle" (409 ya da sonucu bilinmeyen kayıt): sunucudaki güncel metinler yeni taban olur; kullanıcının ESKİ
 * tabana göre değiştirdiği alanlar bu güncel değerlerin üstüne yeniden konur (yazılan metin kaybolmaz). Değişmeyen
 * alanlar güncel değeri alır. `kept` = korunan alanlar (TEXT_FIELDS sırası, sonra 'highlights').
 */
export function rebaseTexts(form, oldBase, freshTexts) {
  const fresh = textsForm(freshTexts)
  const next = { ...fresh, highlights: fresh.highlights.map((h) => ({ ...h })) }
  const kept = []
  for (const f of TEXT_FIELDS) {
    if ((form?.[f] ?? '') !== (oldBase?.[f] ?? '')) {
      next[f] = String(form?.[f] ?? '')
      kept.push(f)
    }
  }
  const cleaned = normalizeHighlights(form?.highlights).filter((h) => h.title.trim() !== '' || h.body.trim() !== '')
  if (!sameHighlights(cleaned, normalizeHighlights(oldBase?.highlights))) {
    next.highlights = normalizeHighlights(form?.highlights)
    kept.push('highlights')
  }
  return { form: next, base: fresh, kept }
}

/** Sunucunun saydığı uzunluk: satır sonu tek karaktere indirilmiş, kırpılmış metnin kod noktası sayısı. */
export function textLength(value) {
  const s = String(value ?? '').replace(/\r\n?/g, '\n').trim()
  return Array.from(s).length
}

/** İstemci doğrulaması (sunucunun kuralı): `{alan: i18n anahtarı}` haritası; boş = geçerli. */
export function validateTexts(form) {
  const errors = {}
  if (textLength(form.intro) > TEXT_LIMITS.intro) errors.intro = 'yr.texts.tooLong'
  if (textLength(form.thanks) > TEXT_LIMITS.thanks) errors.thanks = 'yr.texts.tooLong'
  if (textLength(form.invite) > TEXT_LIMITS.invite) errors.invite = 'yr.texts.tooLong'
  const hs = normalizeHighlights(form.highlights)
  const filled = hs.filter((h) => h.title.trim() !== '' || h.body.trim() !== '')
  if (filled.length > TEXT_LIMITS.highlights) errors.highlights = 'yr.texts.tooManyHighlights'
  hs.forEach((h, i) => {
    const empty = h.title.trim() === '' && h.body.trim() === ''
    if (empty) return
    if (h.title.trim() === '') errors[`highlights[${i}].title`] = 'yr.texts.titleRequired'
    else if (textLength(h.title) > TEXT_LIMITS.highlightTitle) errors[`highlights[${i}].title`] = 'yr.texts.tooLong'
    if (textLength(h.body) > TEXT_LIMITS.highlightBody) errors[`highlights[${i}].body`] = 'yr.texts.tooLong'
  })
  return errors
}

/** Sunucunun alan hataları: `fields` haritası, yoksa tek `field`. */
export function serverFieldErrors(res) {
  const out = {}
  const fields = res?.fields
  if (fields && typeof fields === 'object') {
    for (const [k, v] of Object.entries(fields)) if (typeof v === 'string' && v) out[k] = v
  }
  if (!Object.keys(out).length && typeof res?.field === 'string' && res.field) {
    out[res.field] = res?.error || res?.message || ''
  }
  return out
}

/**
 * Sunucu vurgu hatalarının sırası GÖNDERİLEN (boş satırları atılmış) listeye göredir; formdaki satıra çevrilir
 * (`highlights[N].title` → formdaki N'inci dolu satırın kimliği). Diğer anahtarlar olduğu gibi kalır.
 */
export function mapHighlightErrors(errors, form) {
  const filled = []
  normalizeHighlights(form?.highlights).forEach((h, i) => {
    if (h.title.trim() !== '' || h.body.trim() !== '') filled.push(i)
  })
  const out = {}
  for (const [k, v] of Object.entries(errors || {})) {
    const m = /^highlights\[(\d{1,3})\]\.(title|body)$/.exec(k)
    if (m) {
      const idx = filled[Number(m[1])]
      out[idx === undefined ? 'highlights' : `highlights[${idx}].${m[2]}`] = v
    } else {
      out[k] = v
    }
  }
  return out
}

// ── Test e-postası sonucu ──────────────────────────────────────────────────────

/** `{tone: success|info|danger, key}` — sunucunun `result` alanından. */
export function testMailOutcome(result) {
  switch (result) {
    case 'sent': return { tone: 'success', key: 'yr.mail.sent' }
    case 'queued': return { tone: 'info', key: 'yr.mail.queued' }
    case 'skipped': return { tone: 'info', key: 'yr.mail.skipped' }
    case 'failed': return { tone: 'danger', key: 'yr.mail.notDelivered' }
    default: return { tone: 'info', key: 'yr.mail.unknownResult' }
  }
}

// ── Kod → etiket ───────────────────────────────────────────────────────────────

function labelOr(t, key, fallback) {
  const v = t(key)
  return v === key ? String(fallback ?? UNKNOWN) : v
}

/** Giriş yöntemi (`LDAP` …) — `UNKNOWN` kendi anahtarıyla ("Belirlenemeyen"; "Bilinmeyen kullanıcı" değil). */
export function methodLabel(t, k) {
  if (k === 'UNKNOWN') return t('yr.method.unknown')
  return labelOr(t, `lm.stats.ch.${k}`, k)
}

export function levelLabel(t, k) {
  return labelOr(t, `alh.level.${String(k || '').toLowerCase()}`, k)
}

export function quantumLabel(t, k) {
  return labelOr(t, `pqc.short.${k}`, k)
}

const CATEGORY_KEYS = {
  BLOCKER: 'issue.catBlocker', ANNOYANCE: 'issue.catAnnoyance', SUGGESTION: 'issue.catSuggestion',
  DOMAIN_TRANSFER: 'issue.catDomainTransfer', OTHER: 'yr.cat.other',
}

/** Geri bildirim kategorisi — bilinmeyen kod "Diğer" olarak yazılır (ham kod gösterilmez). */
export function categoryLabel(t, k) {
  const key = CATEGORY_KEYS[k] || CATEGORY_KEYS.OTHER
  return labelOr(t, key, k)
}

/** Bilinmeyen geri bildirim kategorilerini "OTHER" altında toplar (ekranda iki ayrı "Diğer" satırı olmaz). */
export function feedbackMap(map) {
  if (!map || typeof map !== 'object') return null
  const out = {}
  for (const [k, v] of Object.entries(map)) {
    if (!isNum(v)) continue
    const key = CATEGORY_KEYS[k] && k !== 'OTHER' ? k : 'OTHER'
    out[key] = (out[key] || 0) + Number(v)
  }
  return out
}
