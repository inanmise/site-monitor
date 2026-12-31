/**
 * Nabız İzleme — "Hızlı kur" sihirbazının SAF kuralları (H1, 2026-12-25). Sihirbaz bileşeni ve testler buradan okur.
 *
 * Adımlar: (1) ad + takım + grup + etiket, (2) zamanlama hazır seçenekleri + tolerans, (3) oluştur (mevcut oluşturma ucu,
 * `generate_key: true`), (4) anahtar + sinyal adresi + dil örnekleri, (5) "İlk sinyal bekleniyor" canlı paneli.
 *
 * TOLERANS KURALI ({@link graceForPeriod}): beklenen aralığın %20'si, dakikaya yuvarlanır, en az 1 dk en çok 60 dk —
 * her 5 dk → 1 dk, her 15 dk → 3 dk, saatte bir → 12 dk, günlük / iş günü / haftalık → 60 dk. Dönem bilinmiyorsa
 * (açıklanamayan cron) 5 dk. Kullanıcı toleransı elle değiştirince otomatik değer bir daha üzerine yazılmaz.
 * Sunucu sınırı 30 sn – 24 sa; sihirbaz dakika ister (1–1440 dk = 60 sn – 86 400 sn, sunucu aralığının içinde).
 *
 * CRON: istemci açıklama + sıklık denetimi için ifadeyi ÇÖZER (`dbquery/scheduleModel.parseCron`), karar sunucunundur.
 * Sunucu makrolardan yalnız `@hourly|@daily|@weekly|@monthly` tanır; `@midnight` ve `@yearly|@annually` gönderilmeden
 * önce 5 alanlı karşılıklarına çevrilir ({@link normalizeCron}). Spring cron'u ayın günü + haftanın günü ikisi de kısıtlıysa
 * İKİSİNİ BİRDEN arar (klasik cron "ya da" der) — simülasyon da öyle yapar.
 */
import { parseCron } from '../../dbquery/scheduleModel.js'
import { DEFAULT_SCHEDULE } from '../../dbquery/dbqueryPageModel.js'
import { GRACE_MIN, GRACE_MAX, GRACE_DEFAULT, NAME_MAX, isGracePreset } from '../heartbeatModel.js'

/** Adımlar (sıra kalıcı; i18n `hbm.qs.step.<ad>`). */
export const QS_STEPS = Object.freeze(['basics', 'schedule', 'create', 'key', 'signal'])
/** Zamanlama hazır seçenekleri (i18n `hbm.qs.preset.<ad>`). */
export const QS_PRESETS = Object.freeze(['every5', 'every15', 'hourly', 'daily', 'weekdays', 'weekly', 'cron'])
/** Aralık kipindeki hazır seçenekler (sn). */
export const PRESET_INTERVAL = Object.freeze({ every5: 300, every15: 900, hourly: 3600 })
/** İlk sinyal yoklaması: 3 sn arayla, en çok 15 dk. */
export const POLL_MS = 3000
export const POLL_MAX_MS = 15 * 60_000
/** Önerilen etiket (düzenlenebilir; sunucu en az bir etiket ister). */
export const DEFAULT_TAG = 'nabiz'
/** Tolerans kuralının sabitleri. */
export const GRACE_SHARE = 0.2
export const GRACE_AUTO_MIN = 60
export const GRACE_AUTO_MAX = 3600
/** Tolerans dakika sınırları (sunucu 30–86 400 sn aralığının içinde). */
export const GRACE_MINUTES_MIN = 1
export const GRACE_MINUTES_MAX = 1440
/** Cron ifadesi uzunluk sınırı (istemci açıklayıcısıyla aynı). */
export const CRON_MAX = 120
/** Sunucunun en kısa cron aralığı (sn) — iki tetik arası bundan kısaysa reddedilir. */
export const MIN_CRON_GAP = 60

const HHMM = /^([01]\d|2[0-3]):([0-5]\d)$/
export const isTime = (v) => HHMM.test(String(v || ''))
const pad2 = (n) => String(n).padStart(2, '0')

/** Dönem (sn) → önerilen tolerans (sn). */
export function graceForPeriod(periodSec) {
  const p = Number(periodSec)
  if (!Number.isFinite(p) || p <= 0) return GRACE_DEFAULT
  const raw = Math.round((p * GRACE_SHARE) / 60) * 60
  return Math.min(GRACE_AUTO_MAX, Math.max(GRACE_AUTO_MIN, raw))
}

/**
 * Cron ifadesini sunucuya gidecek biçime getirir: boşlukları teke indirir; sunucunun tanımadığı makroları çevirir;
 * `@reboot` ve bilinmeyen makrolar null. Çözümlemez — yalnız biçim (çözüm {@link analyzeCron}).
 */
export function normalizeCron(raw) {
  const s = String(raw ?? '').trim().replace(/\s+/g, ' ')
  if (!s || s.length > CRON_MAX) return null
  if (!s.startsWith('@')) return s
  const m = s.toLowerCase()
  if (m === '@hourly' || m === '@daily' || m === '@weekly' || m === '@monthly') return m
  if (m === '@midnight') return '0 0 * * *'
  if (m === '@yearly' || m === '@annually') return '0 0 1 1 *'
  return null
}

const FULL = (lo, hi) => Array.from({ length: hi - lo + 1 }, (_, i) => lo + i)
const valuesOf = (f, lo, hi) => (f.any ? FULL(lo, hi) : f.values)
/** Simülasyonun sabit başlangıcı — bir Pazartesi (UTC); sonuç dönem / sıklık için kullanılır, gerçek an değil. */
const SIM_BASE = Date.UTC(2027, 0, 4)

/**
 * Çözülmüş cron'un ilk `limit` tetiğini (sn, başlangıçtan uzaklık) simüle eder; en çok `maxDays` gün taranır — sınırlı.
 * Spring kuralı: ay + ayın günü + haftanın günü ÜÇÜ de tutmalı.
 */
export function cronTimes(c, { limit = 24, maxDays = 800 } = {}) {
  if (!c) return []
  const secs = valuesOf(c.second, 0, 59)
  const mins = valuesOf(c.minute, 0, 59)
  const hours = valuesOf(c.hour, 0, 23)
  const out = []
  for (let d = 0; d < maxDays && out.length < limit; d++) {
    const dt = new Date(SIM_BASE + d * 86_400_000)
    const month = dt.getUTCMonth() + 1
    const dom = dt.getUTCDate()
    const dow = dt.getUTCDay()
    if (!c.month.any && !c.month.values.includes(month)) continue
    if (!c.dom.any && !c.dom.values.includes(dom)) continue
    if (!c.dow.any && !c.dow.values.includes(dow)) continue
    for (const h of hours) {
      for (const m of mins) {
        for (const s of secs) {
          out.push(d * 86400 + h * 3600 + m * 60 + s)
          if (out.length >= limit) return out
        }
      }
    }
  }
  return out
}

/** Bilinen ay / gün adları çıkarıldıktan sonra Spring'e özgü bir belirteç (L, W, #) kaldı mı. */
function hasSpringOnlyToken(expr) {
  const stripped = expr.toUpperCase().replace(/\b(MON|TUE|WED|THU|FRI|SAT|SUN|JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC)\b/g, '')
  return /[LW#]/.test(stripped)
}

const median = (arr) => {
  if (!arr.length) return null
  const s = [...arr].sort((a, b) => a - b)
  return s[Math.floor(s.length / 2)]
}

/**
 * Cron denetimi → `{ expr, problem, period, minGap }`.
 *  - problem: null | 'required' | 'invalid' | 'unverified' (Spring'e özgü belirteç — sunucu karar verir, engellemez) |
 *    'neverRuns' | 'tooFrequent'
 *  - period: tetikler arası tipik süre (medyan, sn) — tolerans önerisi için; bilinmiyorsa null
 */
export function analyzeCron(raw) {
  const trimmed = String(raw ?? '').trim()
  if (!trimmed) return { expr: null, problem: 'required', period: null, minGap: null }
  const expr = normalizeCron(trimmed)
  if (!expr) return { expr: null, problem: 'invalid', period: null, minGap: null }
  const c = parseCron(expr)
  if (!c) {
    const parts = expr.split(' ')
    const shapeOk = (parts.length === 5 || parts.length === 6) && !expr.startsWith('@')
    return { expr, problem: shapeOk && hasSpringOnlyToken(expr) ? 'unverified' : 'invalid', period: null, minGap: null }
  }
  const times = cronTimes(c, { limit: 24 })
  if (times.length === 0) return { expr, problem: 'neverRuns', period: null, minGap: null }
  const gaps = []
  for (let i = 1; i < times.length; i++) gaps.push(times[i] - times[i - 1])
  const minGap = gaps.length ? Math.min(...gaps) : null
  const period = median(gaps)
  if (minGap != null && minGap < MIN_CRON_GAP) return { expr, problem: 'tooFrequent', period, minGap }
  return { expr, problem: null, period, minGap }
}

/** Haftalık hazır seçenekte gün (1 = Pazartesi … 7 = Pazar) → cron haftanın günü (0 = Pazar). */
const cronDow = (day) => (Number(day) === 7 ? 0 : Number(day))

/**
 * Sihirbaz durumundan sunucuya gidecek zamanlama alanları → `{ schedule, period }` ya da `{ problem }` (yalnız alan
 * hatası). Hazır seçenekler: aralık kipi (5 / 15 / 60 dk) ya da cron (günlük / iş günü / haftalık / özel).
 */
export function presetSchedule(s) {
  const preset = s?.preset
  if (PRESET_INTERVAL[preset] != null) {
    return { schedule: { ...DEFAULT_SCHEDULE, schedule_mode: 'INTERVAL', interval_seconds: PRESET_INTERVAL[preset] }, period: PRESET_INTERVAL[preset] }
  }
  if (preset === 'daily' || preset === 'weekdays' || preset === 'weekly') {
    if (!isTime(s.time)) return { problem: { time: 'time' } }
    const [h, m] = s.time.split(':').map(Number)
    if (preset === 'weekly') {
      const day = Number(s.day)
      if (!Number.isInteger(day) || day < 1 || day > 7) return { problem: { day: 'day' } }
      return { schedule: cronSchedule(`${m} ${h} * * ${cronDow(day)}`), period: 7 * 86400 }
    }
    return { schedule: cronSchedule(`${m} ${h} * * ${preset === 'weekdays' ? '1-5' : '*'}`), period: 86400 }
  }
  if (preset === 'cron') {
    const a = analyzeCron(s.cron)
    if (a.problem && a.problem !== 'unverified') return { problem: { cron_expression: a.problem } }
    return { schedule: cronSchedule(a.expr), period: a.period, unverified: a.problem === 'unverified' }
  }
  return { problem: { preset: 'required' } }
}

function cronSchedule(expr) {
  return { ...DEFAULT_SCHEDULE, schedule_mode: 'CRON', cron_expression: expr }
}

/** Saat:dakika metni (cron alanlarından) — açıklama için. */
export function hhmm(h, m) { return `${pad2(h)}:${pad2(m)}` }

/** Sihirbazın boş durumu. */
export function emptyQuickForm({ teamId = '', groupName = '', tags = DEFAULT_TAG } = {}) {
  return {
    name: '',
    teamId: teamId == null ? '' : String(teamId),
    groupName: groupName || '',
    tags: tags || '',
    preset: 'hourly',
    time: '02:00',
    day: 1,
    cron: '',
    graceMinutes: Math.round(graceForPeriod(PRESET_INTERVAL.hourly) / 60),
    graceTouched: false,
  }
}

/** Seçilen zamanlamanın dönemine göre toleransı (dakika) — kullanıcı elle değiştirmediyse. */
export function withAutoGrace(f) {
  if (f.graceTouched) return f
  const r = presetSchedule(f)
  const grace = Math.round(graceForPeriod(r.schedule ? r.period : null) / 60)
  return grace === f.graceMinutes ? f : { ...f, graceMinutes: grace }
}

/** Tolerans dakika denetimi → null | 'required' | 'range'. */
export function graceMinutesProblem(v) {
  if (v === '' || v == null) return 'required'
  const n = Number(v)
  if (!Number.isInteger(n) || n < GRACE_MINUTES_MIN || n > GRACE_MINUTES_MAX) return 'range'
  const sec = n * 60
  return sec < GRACE_MIN || sec > GRACE_MAX ? 'range' : null
}

/** Denetim karakteri (satır sonu dahil) — sunucu adla aynı kuralı uygular. */
// eslint-disable-next-line no-control-regex
const CONTROL = /[\u0000-\u001f\u007f]/

/** Ad denetimi → null | 'required' | 'tooLong' | 'control'. */
export function nameProblem(v) {
  const s = String(v ?? '').trim()
  if (!s) return 'required'
  if (s.length > NAME_MAX) return 'tooLong'
  if (CONTROL.test(s)) return 'control'
  return null
}

/**
 * Bir adımın istemci hataları → `{ alan: kod }` (boş = geçerli). Alan adları sunucu alan adlarıyla aynı
 * (`name`, `team_id`, `group_name`, `tags`, `cron_expression`, `grace_seconds` …) — sunucu hatası da aynı adıma döner.
 */
export function stepProblems(step, f, { teamRequired = true } = {}) {
  const out = {}
  if (step === 'basics') {
    const np = nameProblem(f.name)
    if (np) out.name = np
    if (teamRequired && !String(f.teamId ?? '').trim()) out.team_id = 'required'
    if (!String(f.groupName ?? '').trim()) out.group_name = 'required'
    if (!String(f.tags ?? '').trim()) out.tags = 'required'
  } else if (step === 'schedule') {
    const r = presetSchedule(f)
    if (r.problem) Object.assign(out, r.problem)
    const gp = graceMinutesProblem(f.graceMinutes)
    if (gp) out.grace_seconds = gp
  }
  return out
}

/** Sunucu / istemci alanı → sihirbaz adımı (bilinmeyen alan → oluşturma adımının bandı). */
export const FIELD_STEP = Object.freeze({
  name: 'basics', team_id: 'basics', teamId: 'basics', group_name: 'basics', groupName: 'basics', tags: 'basics',
  preset: 'schedule', time: 'schedule', day: 'schedule', cron_expression: 'schedule', interval_seconds: 'schedule',
  schedule: 'schedule', schedule_mode: 'schedule', windows: 'schedule', blackouts: 'schedule', skip_dates: 'schedule',
  grace_seconds: 'schedule', graceSeconds: 'schedule',
})

/** Alan hatalarını adıma göre gruplar → `{ basics: {...}, schedule: {...}, create: {...} }`. */
export function errorsByStep(errors) {
  const out = {}
  for (const [k, v] of Object.entries(errors || {})) {
    const step = FIELD_STEP[k] || 'create'
    ;(out[step] ||= {})[k] = v
  }
  return out
}

/** Sihirbaz sırası: bir adımın hatası varsa ilk hatalı adım (yoksa null). */
export function firstErrorStep(errors) {
  const by = errorsByStep(errors)
  return QS_STEPS.find((s) => by[s] && Object.keys(by[s]).length > 0) || null
}

/**
 * Uzun formun (sayfanın `newForm()` biçimi) üzerine sihirbaz değerleri — "Gelişmiş görünüm" hiçbir şey kaybetmez ve
 * oluşturma gövdesi uzun formun gövdesiyle aynı kural (`payloadFromForm`) ile kurulur.
 */
export function toLongForm(base, f) {
  const r = presetSchedule(f)
  const graceSeconds = graceMinutesProblem(f.graceMinutes) ? (base?.graceSeconds ?? GRACE_DEFAULT) : Number(f.graceMinutes) * 60
  return {
    ...base,
    name: String(f.name ?? '').trim(),
    teamId: f.teamId == null ? '' : String(f.teamId),
    groupName: String(f.groupName ?? '').trim(),
    tags: String(f.tags ?? '').trim(),
    // Yalnız kip + aralık + cron yazılır; uzun formdaki pencere / tatil / atlanan gün seçimleri korunur.
    schedule: r.schedule
      ? { ...(base?.schedule || DEFAULT_SCHEDULE), schedule_mode: r.schedule.schedule_mode, interval_seconds: r.schedule.interval_seconds, cron_expression: r.schedule.cron_expression }
      : (base?.schedule || { ...DEFAULT_SCHEDULE }),
    graceSeconds,
    graceCustom: !isGracePreset(graceSeconds),
  }
}

/** Sihirbazda dolu bir alan var mı (kapatırken "vazgeç?" sorusu). */
export function isQuickDirty(f, initial) {
  if (!f || !initial) return false
  return ['name', 'groupName', 'tags', 'preset', 'time', 'day', 'cron', 'graceMinutes', 'teamId']
    .some((k) => String(f[k] ?? '') !== String(initial[k] ?? ''))
}

/** Ada göre satır (ad tüm takımlarda tekil, büyük-küçük harf duyarsız) — belirsiz oluşturma sonrası okuma. */
export function findByName(rows, name) {
  const key = String(name ?? '').trim().toLowerCase()
  if (!key || !Array.isArray(rows)) return null
  return rows.find((r) => String(r?.name ?? '').trim().toLowerCase() === key) || null
}

/** Geçmiş satırlarından ilk gerçek sinyal (en yeni önce gelir) — SUCCESS / FAIL / START. */
const REAL_SIGNALS = new Set(['SUCCESS', 'FAIL', 'START'])
export function firstSignalOf(items) {
  if (!Array.isArray(items)) return null
  for (const it of items) {
    if (it && REAL_SIGNALS.has(String(it.signal || '').toUpperCase())) return it
  }
  return null
}

/**
 * İlk sinyal bekleyişinin sıradaki adımı (saf): `{ action: 'poll' | 'wait' | 'timeout' | 'done', delayMs }`.
 *  - found → 'done'; bütçe bitti → 'timeout'; gizli sekme → 'wait' (yoklama yok, görünür olunca devam); aksi 'poll'.
 */
export function waitStep({ found = false, startedAt, now, hidden = false }) {
  if (found) return { action: 'done', delayMs: 0 }
  if (Number.isFinite(startedAt) && Number.isFinite(now) && now - startedAt >= POLL_MAX_MS) return { action: 'timeout', delayMs: 0 }
  if (hidden) return { action: 'wait', delayMs: 0 }
  return { action: 'poll', delayMs: POLL_MS }
}
