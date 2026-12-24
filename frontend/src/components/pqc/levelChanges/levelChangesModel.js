/**
 * Kuantum geçişi seviye değişiklikleri geçmişi — saf model (2026-12-24, kullanıcı bildirimi: "PQ Risk → Hazır olunca push
 * geliyor ama geçmişte görünmüyor, e-posta gelmiyor"). Sunucu `GET /api/pqc/level-changes` (PqcLevelChangeService) satırları
 * `pqc_level_changes`'tan verir; burada yalnız sunum: tür süzgeci, seviye / tür rozet tonları, bildirim sonucunun sözcükleri.
 *
 * <p>Kurallar: bilinmeyen seviye ya da bildirim kodu ASLA yeşil değildir; yalnız READY seviye rozeti yeşil (pqcModel
 * `PQC_TONE`). Ham kod ekrana basılmaz — tanınmayan kod genel "bilinmiyor" metnine düşer.
 */
import { PQC_LEVELS, PQC_TONE } from '../pqcModel.js'
import { agoText, zonedMs } from '../../../utils/relativeTime.js'

/** Java `PqcLevelChangeService.KINDS` ile AYNI sıra (test Java kaynağını okur). */
export const LC_KINDS = ['all', 'regress', 'improve']

/** Java `PqcNotifyDetail.ROW_CODES` ile AYNI liste. */
export const LC_ROW_CODES = ['SENT', 'PARTIAL', 'FAILED', 'NO_RECIPIENT', 'NO_TEAM', 'NOTICES_OFF', 'RESULT_UNKNOWN',
  'PENDING', 'SENDING', 'NOT_NOTIFIED', 'SKIPPED', 'OTHER']

/** Java `PqcNotifyDetail.MAIL_CODES` ile AYNI liste (+ `OTHER` = `MAIL_OTHER`). */
export const LC_MAIL_CODES = ['TEAM', 'TEAM_QUEUED', 'MEMBERS', 'MEMBERS_QUEUED', 'TEAM_FAILED', 'MEMBERS_FAILED',
  'MAIL_SKIPPED', 'NO_RECIPIENT', 'MAIL_OFF', 'UNREADABLE', 'TEAM_INACTIVE', 'ERROR', 'OTHER']

/** Java varsayılanları (`PqcLevelChangeService.DEFAULT_DAYS` / `MAX_DAYS`). */
export const LC_DEFAULT_DAYS = 90
export const LC_MAX_DAYS = 400

/** Tablo ancak kapsayıcı bu genişlikteyse; altında kartlar (jsdom genişliği 0 → tablo). */
export const LC_TABLE_MIN_PX = 760

/** Alan adı süzgecinin URL anahtarı (sertifika penceresinden gelen bağlantı) ve tür süzgecininki. */
export const LC_DOMAIN_KEY = 'pqp_lcd'
export const LC_KIND_KEY = 'pqp_lck'

/** Bildirim sonucu tonu: yalnız SENT başarılı; ulaşmayan kötü; yarım / belirsiz uyarı; geri kalan nötr. */
const ROW_TONE = {
  SENT: 'ok',
  FAILED: 'bad',
  PARTIAL: 'warn',
  RESULT_UNKNOWN: 'warn',
  NO_RECIPIENT: 'warn',
  NO_TEAM: 'warn',
}

export const NOTIFY_TONE_CLASS = {
  ok: 'border-success/40 bg-success/10 text-success',
  bad: 'border-destructive/40 bg-destructive/10 text-destructive',
  warn: 'border-warning/40 bg-warning/10 text-warning',
  neutral: 'border-border bg-muted text-muted-foreground',
}

/** Tür rozeti: gerileme kırmızı; iyileşme nötr-birincil (CRITICAL → RISK gibi iyileşme hâlâ sorun — yeşil yalnız READY). */
export const KIND_TONE_CLASS = {
  REGRESS: 'border-destructive/40 bg-destructive/10 text-destructive',
  IMPROVE: 'border-primary/30 bg-primary/10 text-primary',
}

export function normalizeKind(v) {
  return LC_KINDS.includes(v) ? v : 'all'
}

/** Alan adı süzgeci: boşluk kırpılır, sunucunun 255 sınırı aşılırsa süzgeç yok sayılır. */
export function normalizeDomain(v) {
  if (typeof v !== 'string') return ''
  const s = v.trim()
  return s.length > 0 && s.length <= 255 ? s : ''
}

export function isLevel(l) {
  return PQC_LEVELS.includes(l)
}

/** Seviye rozeti metni; tanınmayan / boş seviye "bilinmiyor" (ham kod basılmaz). */
export function levelText(t, level) {
  return isLevel(level) ? t(`pqc.short.${level}`) : t('pqp.lc.levelUnknown')
}

/** Seviye rozeti tonu; tanınmayan seviye UNKNOWN tonunda (yeşil değil). */
export function levelTone(level) {
  return PQC_TONE[level] || PQC_TONE.UNKNOWN
}

/** `REGRESS` | `IMPROVE` | null. */
export function kindOf(row) {
  const k = row?.kind
  return k === 'REGRESS' || k === 'IMPROVE' ? k : null
}

export function rowCodeOf(notify) {
  const c = notify?.code
  return LC_ROW_CODES.includes(c) ? c : 'OTHER'
}

export function notifyTone(code) {
  return ROW_TONE[code] || 'neutral'
}

function mailCodeOf(team) {
  const c = team?.mail
  return LC_MAIL_CODES.includes(c) ? c : 'OTHER'
}

function count(v) {
  const n = Number(v)
  return Number.isFinite(n) && n >= 0 ? Math.floor(n) : 0
}

/** Bir takımın e-posta + push sonucu tek cümle. */
export function teamNotifyText(t, team) {
  const mail = mailCodeOf(team)
  const members = count(team?.members)
  const mailText = mail === 'MEMBERS' || mail === 'MEMBERS_QUEUED'
    ? t(members === 1 ? `pqp.lc.mail.${mail}.one` : `pqp.lc.mail.${mail}`, members)
    : t(`pqp.lc.mail.${mail}`)
  const push = count(team?.push)
  const pushText = push > 0 ? t(push === 1 ? 'pqp.lc.push.one' : 'pqp.lc.push', push) : t('pqp.lc.pushNone')
  return `${mailText} · ${pushText}`
}

/**
 * Satırın bildirim görünümü: `{ code, tone, text, teams: [{ key, name, text }] }`. Takım satırları yalnız kodlu ayrıntı
 * (sürüm sonrası) varsa; eski satırın Türkçe metni yalnız satır koduna eşlenir (ham metin basılmaz).
 */
export function notifyView(t, notify) {
  const code = rowCodeOf(notify)
  const teams = Array.isArray(notify?.teams) && notify.detailed === true
    ? notify.teams.map((tm, i) => ({
      key: `${tm?.team_id ?? 'none'}-${i}`,
      name: tm?.team_id == null ? t('pqp.teamNone') : (tm.team_name || t('pqp.teamUnnamed')),
      text: teamNotifyText(t, tm),
    }))
    : []
  return { code, tone: notifyTone(code), text: t(`pqp.lc.row.${code}`), teams }
}

/** Takım metni: SY · UG (adsız takım "adı okunamayan", takımsız "Takımsız"). */
export function teamsText(t, row) {
  const name = (id, n) => (id == null ? null : (n || t('pqp.teamUnnamed')))
  const sy = name(row?.team_id, row?.team_name)
  const ug = name(row?.ug_team_id, row?.ug_team_name)
  if (sy && ug && ug !== sy) return `${sy} · ${ug}`
  return sy || ug || t('pqp.teamNone')
}

const ABS_FMT = new Map()

/** Mutlak zaman (Europe/Istanbul, tarayıcı bölgesinden bağımsız); çözülemezse null. */
export function istanbulText(iso, lang) {
  const ms = zonedMs(iso)
  if (!Number.isFinite(ms)) return null
  const loc = lang === 'en' ? 'en-GB' : 'tr-TR'
  let f = ABS_FMT.get(loc)
  if (!f) {
    try {
      f = new Intl.DateTimeFormat(loc, { timeZone: 'Europe/Istanbul', day: '2-digit', month: 'short', year: 'numeric', hour: '2-digit', minute: '2-digit' })
    } catch {
      return null
    }
    ABS_FMT.set(loc, f)
  }
  return f.format(new Date(ms))
}

/** Göreli + mutlak zaman: `{ ago, abs }` (ikisi de çözülemezse null'lar). */
export function changeTime(t, iso, lang, now = Date.now()) {
  const ms = zonedMs(iso)
  if (!Number.isFinite(ms)) return { ago: null, abs: null }
  return { ago: agoText(ms, t, now), abs: istanbulText(iso, lang) }
}

/** Eski pod: 404 / 405 → "bu sürümde yok" (bizim kodumuz bean yokken de 404 NOT_FOUND döner). */
export function isUnsupported(res) {
  const status = Number(res?.errorInfo?.status ?? res?.status)
  return status === 404 || status === 405
}

export function isForbidden(res) {
  return Number(res?.errorInfo?.status ?? res?.status) === 403
}

/**
 * Yanıtı ayrıştırır: `{ ok: true, rows, total, truncated }` ya da `{ ok: false, kind: 'unsupported'|'forbidden'|'failed' }`.
 * Satırsız / biçimsiz başarılı yanıt da "okunamadı" sayılır — "değişiklik yok" asla bilinmeyenden türetilmez.
 */
export function parseList(res) {
  if (res?.success && res.data && Array.isArray(res.data.rows)) {
    const total = Number(res.data.total)
    return {
      ok: true,
      rows: res.data.rows.filter((r) => r && typeof r === 'object'),
      total: Number.isFinite(total) && total >= 0 ? total : res.data.rows.length,
      truncated: res.data.truncated === true,
    }
  }
  if (isUnsupported(res)) return { ok: false, kind: 'unsupported' }
  if (isForbidden(res)) return { ok: false, kind: 'forbidden' }
  return { ok: false, kind: 'failed' }
}
