/**
 * Açık aksiyon maddeleri analizi (2026-12-24, "Olay geçmişi görünürlük") — saf görünüm modeli.
 *
 * Kaynak: `GET /api/incidents/actions/open-series` (IncidentActionOpenSeriesService). Sunucu sözleşmesi:
 *   { months, from, to, days[], open[], open_now, teams[{key, team_id, team_name, open[], open_now, teams?}],
 *     teams_total, teams_folded, close_time{months[{month, resolved, mean_days, median_days}], overall{…}, teams[≤ 20],
 *     teams_total, unknown_duration}, over{threshold, count_total, by_directorate[…] | null, directorates_unreadable,
 *     items[…], items_total, truncated}, rows_read, capped, estimated_end, undated, team_names_unreadable? }
 *
 * Kurallar: BİLİNMEYEN sıfır gösterilmez (eksik / sayı olmayan değer null), boşluk grafikte boşluktur. Takım serileri en
 * çok 8 (+ "Diğer"); sunucu fazlasını zaten "other" anahtarında toplar — daha fazla takım gelirse (eski / farklı sunucu)
 * istemci de katlar (bir gün bilinmiyorsa toplam da bilinmiyor). Müdürlüğü belirsiz takım "unknown" anahtarıyla gelir.
 */

export const OA_MONTHS = Object.freeze([3, 6, 12])
export const OA_DEFAULT_MONTHS = 6
export const OA_THRESHOLDS = Object.freeze([30, 50, 90])
export const OA_DEFAULT_THRESHOLD = 50
/** Takım kırılımında ayrı çizilen en çok takım (sunucu `TOP_TEAMS` ile aynı). */
export const OA_MAX_TEAM_SERIES = 8
/** Eşik üstü listesi bu kap genişliğinden itibaren tablo, altında kart. */
export const OA_TABLE_MIN_PX = 860
/** Ekran okuyucu tablosunda gösterilen en çok satır (ilk ve son satır her zaman). */
export const OA_SR_MAX_ROWS = 31
export const OTHER_KEY = 'other'
export const NO_TEAM_KEY = 'none'
export const UNKNOWN_DIRECTORATE = 'unknown'
export const ALL_TEAMS = 'all'

const isNum = (v) => typeof v === 'number' && Number.isFinite(v)
const numOrNull = (v) => (isNum(v) ? v : null)
const str = (v) => (typeof v === 'string' && v.trim() ? v : null)

/** URL / seçici değeri → izinli ay sayısı (geçersiz → varsayılan). */
export function parseOaMonths(raw) {
  const n = Number(raw)
  return OA_MONTHS.includes(n) ? n : OA_DEFAULT_MONTHS
}

/** URL / seçici değeri → izinli eşik (geçersiz → varsayılan). */
export function parseOaThreshold(raw) {
  const n = Number(raw)
  return OA_THRESHOLDS.includes(n) ? n : OA_DEFAULT_THRESHOLD
}

/** Kapsam: 'all' | 'none' | pozitif takım id (metin). Geçersiz → 'all'. */
export function parseOaTeam(raw) {
  const s = String(raw ?? '').trim()
  if (!s || s.toLowerCase() === ALL_TEAMS) return ALL_TEAMS
  if (s.toLowerCase() === NO_TEAM_KEY) return NO_TEAM_KEY
  return /^[1-9]\d{0,17}$/.test(s) ? s : ALL_TEAMS
}

/** İstek parametreleri (api.incidents.actionsOpenSeries). */
export function oaRequestParams({ months, team, threshold } = {}) {
  return { months: parseOaMonths(months), team: parseOaTeam(team), days_over: parseOaThreshold(threshold) }
}

/** Sayı dizisi: sayı olmayan öğe null (bilinmiyor) — asla 0'a çevrilmez. */
function series(arr, n) {
  const out = new Array(n).fill(null)
  if (!Array.isArray(arr)) return out
  for (let i = 0; i < n && i < arr.length; i++) out[i] = numOrNull(arr[i])
  return out
}

/** İki seriyi gün gün toplar; bir taraf null ise sonuç null (bilinmeyen toplamı bilinemez). */
function addSeries(a, b) {
  return a.map((v, i) => (v == null || b[i] == null ? null : v + b[i]))
}

function teamRow(raw, n) {
  const key = String(raw?.key ?? (raw?.team_id != null ? raw.team_id : NO_TEAM_KEY))
  const open = series(raw?.open, n)
  return {
    key,
    teamId: raw?.team_id ?? null,
    teamName: str(raw?.team_name),
    open,
    openNow: numOrNull(raw?.open_now),
    folded: key === OTHER_KEY ? (Number.isInteger(raw?.teams) ? raw.teams : null) : 0,
    isOther: key === OTHER_KEY,
    isNoTeam: key === NO_TEAM_KEY,
  }
}

/**
 * Takım satırlarını en çok `max` ayrı seri + "Diğer" olacak şekilde katlar. Sunucunun "other" satırı korunur ve katlanan
 * takımlar onunla toplanır; `folded` = Diğer'in kapsadığı takım sayısı (bilinmiyorsa null).
 */
export function foldTeams(rows, max = OA_MAX_TEAM_SERIES) {
  const list = Array.isArray(rows) ? rows : []
  const named = list.filter((r) => !r.isOther)
  let other = list.find((r) => r.isOther) || null
  if (named.length <= max) return other ? [...named, other] : named
  const keep = named.slice(0, max)
  const extra = named.slice(max)
  const n = extra[0]?.open?.length ?? other?.open?.length ?? 0
  let open = other ? other.open.slice() : new Array(n).fill(0)
  let openNow = other ? other.openNow : 0
  for (const r of extra) {
    open = addSeries(open, r.open)
    openNow = openNow == null || r.openNow == null ? null : openNow + r.openNow
  }
  const folded = other ? (other.folded == null ? null : other.folded + extra.length) : extra.length
  other = { key: OTHER_KEY, teamId: null, teamName: null, open, openNow, folded, isOther: true, isNoTeam: false }
  return [...keep, other]
}

function statOf(raw) {
  return {
    resolved: Number.isInteger(raw?.resolved) ? raw.resolved : null,
    mean: numOrNull(raw?.mean_days),
    median: numOrNull(raw?.median_days),
  }
}

function directorateRow(raw) {
  const key = String(raw?.key ?? UNKNOWN_DIRECTORATE)
  const name = str(raw?.name)
  return {
    key,
    name,
    unknown: key === UNKNOWN_DIRECTORATE || name == null,
    count: Number.isInteger(raw?.count) ? raw.count : null,
    meanAge: numOrNull(raw?.mean_age_days),
    maxAge: numOrNull(raw?.max_age_days),
    oldestCreatedAt: str(raw?.oldest_created_at),
    teams: Array.isArray(raw?.teams) ? raw.teams.filter((x) => typeof x === 'string' && x.trim()) : [],
    teamsTotal: Number.isInteger(raw?.teams_total) ? raw.teams_total : null,
  }
}

function itemRow(raw, dirsUnreadable) {
  const dirKey = raw?.directorate_key == null ? null : String(raw.directorate_key)
  const dirName = str(raw?.directorate_name)
  return {
    actionId: raw?.action_id ?? null,
    title: str(raw?.title),
    status: str(raw?.status),
    priority: str(raw?.priority),
    kind: str(raw?.kind),
    ownerName: str(raw?.owner_name),
    dueDate: str(raw?.due_date),
    overdue: raw?.overdue === true,
    ageDays: numOrNull(raw?.age_days),
    createdAt: str(raw?.created_at),
    incidentId: raw?.incident_id ?? null,
    incidentTitle: str(raw?.incident_title),
    incidentOccurredAt: str(raw?.incident_occurred_at),
    teamId: raw?.team_id ?? null,
    teamName: str(raw?.team_name),
    directorateKey: dirKey,
    directorateName: dirName,
    // null anahtar + okunamadı bayrağı = BİLİNMİYOR (okunamadı); "unknown" ya da adsız = belirlenemedi
    directorateUnread: dirKey == null && !!dirsUnreadable,
    directorateUnknown: dirKey === UNKNOWN_DIRECTORATE || (dirKey != null && dirName == null) || (dirKey == null && !dirsUnreadable),
  }
}

/** Sunucu yanıtı → görünüm modeli. Tanınmayan gövde → null (çağıran "okunamadı" der). */
export function normalizeOpenSeries(data) {
  if (!data || typeof data !== 'object' || !Array.isArray(data.days)) return null
  const days = data.days.filter((d) => typeof d === 'string')
  const n = days.length
  const teams = foldTeams((Array.isArray(data.teams) ? data.teams : []).map((r) => teamRow(r, n)))
  const ct = data.close_time && typeof data.close_time === 'object' ? data.close_time : null
  const over = data.over && typeof data.over === 'object' ? data.over : null
  const dirsUnreadable = over?.directorates_unreadable === true || (over != null && over.by_directorate == null)
  return {
    months: numOrNull(data.months),
    from: str(data.from),
    to: str(data.to),
    days,
    open: series(data.open, n),
    openNow: numOrNull(data.open_now),
    teams,
    teamsTotal: Number.isInteger(data.teams_total) ? data.teams_total : null,
    teamsFolded: Number.isInteger(data.teams_folded) ? data.teams_folded : 0,
    closeTime: ct ? {
      months: (Array.isArray(ct.months) ? ct.months : []).filter((m) => typeof m?.month === 'string')
        .map((m) => ({ month: m.month, ...statOf(m) })),
      overall: statOf(ct.overall),
      teams: (Array.isArray(ct.teams) ? ct.teams : []).map((r) => ({
        key: String(r?.key ?? NO_TEAM_KEY), teamId: r?.team_id ?? null, teamName: str(r?.team_name), ...statOf(r),
      })),
      teamsTotal: Number.isInteger(ct.teams_total) ? ct.teams_total : null,
      unknownDuration: Number.isInteger(ct.unknown_duration) ? ct.unknown_duration : 0,
    } : null,
    over: over ? {
      threshold: numOrNull(over.threshold),
      countTotal: Number.isInteger(over.count_total) ? over.count_total : null,
      byDirectorate: dirsUnreadable ? null : (Array.isArray(over.by_directorate) ? over.by_directorate.map(directorateRow) : []),
      directoratesUnreadable: dirsUnreadable,
      items: (Array.isArray(over.items) ? over.items : []).map((r) => itemRow(r, dirsUnreadable)),
      itemsTotal: Number.isInteger(over.items_total) ? over.items_total : null,
      truncated: over.truncated === true,
    } : null,
    rowsRead: numOrNull(data.rows_read),
    capped: data.capped === true,
    estimatedEnd: Number.isInteger(data.estimated_end) ? data.estimated_end : 0,
    undated: Number.isInteger(data.undated) ? data.undated : 0,
    teamNamesUnreadable: data.team_names_unreadable === true,
  }
}

/** Takım serisi grafik anahtarı (CSS değişkeni olabilir — kimlikten bağımsız: s0…s8). */
export const seriesKey = (i) => `s${i}`

/**
 * Grafik satırları: [{day, total, s0…}] — `withTeams` iken takım serileri (Diğer dahil) eklenir. Boş değer null kalır.
 */
export function openChartRows(view, { withTeams = false } = {}) {
  if (!view) return []
  return view.days.map((day, i) => {
    const row = { day, total: view.open[i] ?? null }
    if (withTeams) view.teams.forEach((tm, j) => { row[seriesKey(j)] = tm.open[i] ?? null })
    return row
  })
}

/** Değer var ama iki komşusu boş → çizgi çizilemez, nokta olarak gösterilir. */
export function isLonePoint(rows, i, key) {
  const v = rows?.[i]?.[key]
  if (v == null) return false
  const prev = i > 0 ? rows[i - 1]?.[key] : null
  const next = i < rows.length - 1 ? rows[i + 1]?.[key] : null
  return prev == null && next == null
}

/** Uzun seriyi ekran okuyucu tablosu için seyreltir: ilk ve son satır korunur, aradakiler eşit aralıklı. */
export function sampleRows(rows, max = OA_SR_MAX_ROWS) {
  const list = Array.isArray(rows) ? rows : []
  if (list.length <= max || max < 2) return list
  const out = []
  const step = (list.length - 1) / (max - 1)
  let last = -1
  for (let k = 0; k < max; k++) {
    const idx = Math.round(k * step)
    if (idx !== last) out.push(list[idx])
    last = idx
  }
  return out
}

/** Ölçek için en büyük değer (yoksa 0). */
export function maxOf(rows, pick) {
  let m = 0
  for (const r of Array.isArray(rows) ? rows : []) {
    const v = pick(r)
    if (isNum(v) && v > m) m = v
  }
  return m
}

/** Çubuk yüzdesi (0–100); bilinmeyen değer null. */
export function barPct(v, max) {
  if (!isNum(v) || !isNum(max) || max <= 0) return v === 0 ? 0 : null
  return Math.max(0, Math.min(100, (v / max) * 100))
}

/** Aylık kapanma süresi grafiği satırları (boş ay null). */
export function closeTimeRows(view) {
  return (view?.closeTime?.months || []).map((m) => ({
    month: m.month, mean: m.mean, median: m.median, resolved: m.resolved,
  }))
}

/** Bir ondalıklı gün metni (null → null). */
export function roundDays(v) {
  return isNum(v) ? Math.round(v * 10) / 10 : null
}

/** `yyyy-MM-dd` (İstanbul günü) → yerel ayara göre gün metni; saat dilimsiz (UTC). Geçersiz → metnin kendisi. */
export function dayText(ymd, locale = 'tr-TR') {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(ymd ?? ''))
  if (!m) return ymd ? String(ymd) : null
  try {
    return new Intl.DateTimeFormat(locale, { day: '2-digit', month: '2-digit', year: 'numeric', timeZone: 'UTC' })
      .format(new Date(Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3]))))
  } catch {
    return String(ymd)
  }
}

/** Kısa gün etiketi (eksen): "16 Kas" / "16 Nov". */
export function shortDay(ymd, locale = 'tr-TR') {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(ymd ?? ''))
  if (!m) return String(ymd ?? '')
  try {
    return new Intl.DateTimeFormat(locale, { day: 'numeric', month: 'short', timeZone: 'UTC' })
      .format(new Date(Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3]))))
  } catch {
    return String(ymd)
  }
}

/**
 * Takım serisi renkleri: DURUM rengi olmayan tema jetonları (mavi, mor) ve karışımları — yeşil / amber / kırmızı bir
 * aksiyon ekranında "iyi / uyarı / kötü" okunurdu. Yığılı alanlarda komşu seriler ayrışsın diye koyu / açık sırayla.
 * "Diğer" her zaman nötr (ikincil metin rengi).
 */
export const OA_TEAM_COLORS = Object.freeze([
  'var(--chart-1)',
  'var(--chart-5)',
  'color-mix(in oklab, var(--chart-1) 55%, var(--foreground))',
  'color-mix(in oklab, var(--chart-5) 55%, var(--foreground))',
  'color-mix(in oklab, var(--chart-1) 45%, var(--card))',
  'color-mix(in oklab, var(--chart-5) 45%, var(--card))',
  'color-mix(in oklab, var(--chart-1) 50%, var(--chart-5))',
  'color-mix(in oklab, var(--chart-1) 30%, var(--foreground))',
])
export const OA_OTHER_COLOR = 'var(--muted-foreground)'

/** Takım serisinin rengi (sıra numarasıyla; Diğer nötr). */
export function teamColor(team, i) {
  return team?.isOther ? OA_OTHER_COLOR : OA_TEAM_COLORS[i % OA_TEAM_COLORS.length]
}

/** Takım serisinin görünen adı — ad yoksa ne olduğu söylenir (kimlik değil). */
export function teamLabelOf(team, t) {
  if (!team) return ''
  if (team.isOther) return team.folded ? t('oa.otherTeams', team.folded) : t('oa.otherTeamsPlain')
  if (team.isNoTeam) return t('oa.noTeam')
  return team.teamName || t('oa.teamUnnamed')
}

/** Madde satırının takım metni. */
export function itemTeamText(item, t) {
  if (item?.teamName) return item.teamName
  return item?.teamId == null ? t('oa.noTeam') : t('oa.teamUnnamed')
}

/** Madde satırının müdürlük metni: okunamadı → "—" (bilinmiyor), belirlenemedi → "Müdürlüğü belirsiz". */
export function itemDirectorateText(item, t) {
  if (item?.directorateUnread) return t('oa.unknown')
  if (item?.directorateUnknown || !item?.directorateName) return t('oa.dirUnknown')
  return item.directorateName
}

/**
 * Yanıt sınıflandırması → { status, view, error } | null (iptal edilmiş istek: çağıran yok sayar).
 *   ok          — tanınan gövde
 *   forbidden   — 403
 *   unsupported — 404 / 405 (eski sunucu: uç yok) ya da 400 INVALID_PARAMETER (eski sunucunun yol eşlemesi)
 *   failed      — geri kalan her şey (ağ, zaman aşımı, 5xx, tanınmayan gövde)
 */
export function classifyOpenSeries(res) {
  const code = res?.code ?? res?.errorInfo?.code
  if (code === 'REQUEST_ABORTED') return null
  if (res?.success) {
    const view = normalizeOpenSeries(res.data)
    return view ? { status: 'ok', view, error: null } : { status: 'failed', view: null, error: null }
  }
  const status = Number(res?.status ?? res?.errorInfo?.status) || 0
  if (status === 403) return { status: 'forbidden', view: null, error: res?.error || null }
  if (status === 404 || status === 405 || (status === 400 && code === 'INVALID_PARAMETER')) {
    return { status: 'unsupported', view: null, error: null }
  }
  return { status: 'failed', view: null, error: typeof res?.error === 'string' ? res.error : null }
}
