/**
 * "Sistemden ekle" (2026-11-26, P15): raporun takımının ISO haftasındaki olay kayıtları, kesintiler, bakım pencereleri
 * ve sertifika yenilemeleri — `GET /api/weekly-reports/{id}/facts?kind=…` yanıtını okur, seçilen satırlardan Markdown
 * tablosu üretir. Saf modül (React yok; metinler `t` ile).
 *
 * Yanıt: `{ kind, rows: [ {...} ], truncated }` (`items` de kabul). Satır alanları tür başına aşağıdaki sütun tanımlarından
 * okunur; her sütunun yedek anahtarları var (sunucu adlandırması küçük farklarla gelse de tablo boş kalmasın). Okuma hatası
 * çağıranda "okunamadı + yeniden dene" olur — asla "kayıt yok".
 */
import { istanbulStamp } from './weeklyModel.js'
import { alertTypeLabel } from '../../utils/alertTypeMeta.js'

export const FACT_KINDS = ['incidents', 'outages', 'maintenance', 'renewals']
/** Sunucunun satır tavanıyla aynı (≤ 50 + truncated). */
export const MAX_FACT_ROWS = 50

const INCIDENT_SEVERITIES = new Set(['CRITICAL', 'HIGH', 'MEDIUM', 'LOW'])
const INCIDENT_STATUSES = new Set(['OPEN', 'INVESTIGATING', 'MITIGATED', 'RESOLVED'])
const PM_STATUSES = new Set(['DRAFT', 'IN_REVIEW', 'PUBLISHED'])
const ALERT_LEVELS = new Set(['WARNING', 'HIGH', 'CRITICAL'])

/**
 * Sütun tanımları: `keys` = sırayla denenen alan adları (ilki sunucu sözleşmesindeki ad — haftalik-sapmalar.md P15);
 * `fmt` = biçim (date | dateOrOngoing | duration | bool | sev | incStatus | pmStatus | alertType | level | allMonitors |
 * text).
 */
export const FACT_COLUMNS = {
  incidents: [
    { id: 'title', label: 'wr.facts.col.title', keys: ['title', 'summary', 'name'] },
    { id: 'severity', label: 'wr.facts.col.severity', keys: ['severity'], fmt: 'sev' },
    { id: 'status', label: 'wr.facts.col.status', keys: ['status'], fmt: 'incStatus' },
    { id: 'occurred', label: 'wr.facts.col.occurred', keys: ['occurred_at', 'started_at', 'detected_at'], fmt: 'date' },
    { id: 'resolved', label: 'wr.facts.col.resolved', keys: ['resolved_at'], fmt: 'date' },
    { id: 'duration', label: 'wr.facts.col.duration', keys: ['duration_minutes'], fmt: 'duration' },
    { id: 'sla', label: 'wr.facts.col.sla', keys: ['sla_breached'], fmt: 'bool' },
    { id: 'postmortem', label: 'wr.facts.col.postmortem', keys: ['postmortem_status'], fmt: 'pmStatus' },
  ],
  outages: [
    { id: 'target', label: 'wr.facts.col.target', keys: ['target', 'monitor_name', 'name', 'domain'] },
    { id: 'type', label: 'wr.facts.col.type', keys: ['alert_type', 'type'], fmt: 'alertType' },
    { id: 'level', label: 'wr.facts.col.level', keys: ['level'], fmt: 'level' },
    { id: 'started', label: 'wr.facts.col.started', keys: ['started_at', 'opened_at', 'created_at'], fmt: 'date' },
    { id: 'ended', label: 'wr.facts.col.ended', keys: ['resolved_at', 'ended_at'], fmt: 'dateOrOngoing' },
    { id: 'duration', label: 'wr.facts.col.durationInWeek', keys: ['minutes_in_week', 'duration_minutes'], fmt: 'duration' },
  ],
  maintenance: [
    { id: 'title', label: 'wr.facts.col.title', keys: ['name', 'title', 'reason'] },
    { id: 'start', label: 'wr.facts.col.start', keys: ['start', 'starts_at', 'start_at'], fmt: 'date' },
    { id: 'end', label: 'wr.facts.col.end', keys: ['end', 'ends_at', 'end_at'], fmt: 'date' },
    { id: 'scope', label: 'wr.facts.col.scope', keys: ['all_monitors'], fmt: 'allMonitors' },
    { id: 'recurring', label: 'wr.facts.col.recurring', keys: ['recurring'], fmt: 'bool' },
  ],
  renewals: [
    { id: 'domain', label: 'wr.facts.col.domain', keys: ['domain', 'name', 'host'] },
    { id: 'renewed', label: 'wr.facts.col.renewed', keys: ['renewed_at', 'changed_at', 'seen_at'], fmt: 'date' },
    { id: 'oldExpiry', label: 'wr.facts.col.oldExpiry', keys: ['prev_not_after', 'old_not_after', 'previous_not_after'], fmt: 'date' },
    { id: 'newExpiry', label: 'wr.facts.col.newExpiry', keys: ['new_not_after', 'not_after'], fmt: 'date' },
  ],
}

/** Satır kimliğinin alanları (tür başına; seçim anahtarı + yineleme). */
const ROW_ID_KEYS = {
  incidents: ['id'],
  outages: ['alert_id', 'id'],
  maintenance: ['window_id', 'start'],
  renewals: ['domain', 'renewed_at'],
}

/**
 * Yanıt verisini okur: `{ rows, truncated }` ya da null (biçim tanınmadı → çağıran "okunamadı" der). Satır nesne olmalı,
 * en çok {@link MAX_FACT_ROWS} — fazlası kesilir ve `truncated` olur.
 */
export function readFacts(data) {
  if (!data || typeof data !== 'object' || Array.isArray(data)) return null
  // Bu türü görme yetkisi yok (sunucu `{kind, hidden: true, reason: "permission"}`) — "kayıt yok" DEĞİL; çağıran nötr
  // "bu bilgiyi görme yetkiniz yok" der (inceleme 2026-11-26)
  if (data.hidden === true) return { rows: [], truncated: false, partial: false, hidden: true, reason: String(data.reason ?? '') }
  const list = Array.isArray(data.rows) ? data.rows : Array.isArray(data.items) ? data.items : null
  if (!list) return null
  const rows = list.filter((r) => r && typeof r === 'object' && !Array.isArray(r))
  return {
    rows: rows.slice(0, MAX_FACT_ROWS),
    truncated: data.truncated === true || rows.length > MAX_FACT_ROWS,
    partial: data.coverage_note === 'partial',
  }
}

function pick(row, keys) {
  for (const k of keys) {
    if (row[k] !== undefined && row[k] !== null && row[k] !== '') return { key: k, value: row[k] }
  }
  return { key: null, value: null }
}

const toMs = (v) => {
  if (typeof v === 'number') return Number.isFinite(v) ? v : NaN
  if (typeof v !== 'string' || !v.trim()) return NaN
  return Date.parse(/[zZ]|[+-]\d\d:\d\d$/.test(v) ? v : (/T/.test(v) ? v + 'Z' : v))
}

/** Tarih hücresi: yalnız gün ("2026-11-20") olduğu gibi; zamanlı değer İstanbul saatine çevrilir; okunamazsa ''. */
function dateText(value) {
  if (typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value.trim())) return value.trim()
  const ms = toMs(value)
  return Number.isFinite(ms) ? istanbulStamp(new Date(ms)) : ''
}

/** Süre metni (dakika): "45 dk", "3 sa 12 dk", "2 g 5 sa". */
export function durationText(minutes, t) {
  if (!Number.isFinite(minutes) || minutes < 0) return ''
  const m = Math.round(minutes)
  if (m < 60) return t('wr.facts.dur.min', m)
  const h = Math.floor(m / 60)
  if (h < 48) return t('wr.facts.dur.hour', h, m % 60)
  return t('wr.facts.dur.day', Math.floor(h / 24), h % 24)
}

/**
 * Bilinmeyen kod (yeni sunucu sürümü yeni bir önem / durum gönderdi): ham kod tabloya yazılmaz, "Diğer" yazılır (L5).
 * Boş değer boş hücre kalır.
 */
function known(set, value, label, t) {
  const raw = String(value ?? '').trim()
  if (!raw) return ''
  const c = raw.toUpperCase()
  return set.has(c) ? label(c) : t('wr.facts.other')
}

/** Hücre metni (Markdown kaçışı YOK — {@link cellMd} yapar). */
export function cellText(col, row, t) {
  const { key, value } = pick(row, col.keys)
  switch (col.fmt) {
    case 'date':
      return dateText(value)
    case 'dateOrOngoing':
      return value == null || row.open === true ? t('wr.facts.ongoing') : dateText(value)
    case 'duration': {
      if (value == null) return ''           // süre bilinmiyor — 0 dk DEĞİL
      const n = Number(value)
      if (!Number.isFinite(n)) return ''
      const minutes = key === 'duration_ms' ? n / 60000 : key === 'duration_seconds' ? n / 60 : n
      return durationText(minutes, t)
    }
    case 'bool':
      if (value === true) return t('wr.facts.yes')
      if (value === false) return t('wr.facts.no')
      return ''
    case 'sev':
      return known(INCIDENT_SEVERITIES, value, (c) => t(`inc.sev${c}`), t)
    case 'incStatus':
      return known(INCIDENT_STATUSES, value, (c) => t(`inc.st${c}`), t)
    case 'pmStatus': {
      // Sunucu alanı açıkça null gönderdiyse "postmortem yok"; alan hiç yoksa (eski / farklı yanıt) boş hücre
      if (value == null) return col.keys.some((k) => Object.prototype.hasOwnProperty.call(row, k) && row[k] === null) ? t('wr.facts.noPostmortem') : ''
      return known(PM_STATUSES, value, (c) => t(`pm.status.${c}`), t)
    }
    case 'alertType': {
      if (value == null || !String(value).trim()) return ''
      const code = String(value).trim()
      // Etiketi olmayan (yeni) alarm türü ham kodla değil "Diğer" ile yazılır
      return t(`incov.type.${code}`) === `incov.type.${code}` ? t('wr.facts.other') : alertTypeLabel(t, code)
    }
    case 'level':
      return known(ALERT_LEVELS, value, (c) => t(`alh.level.${c.toLowerCase()}`), t)
    case 'allMonitors':
      if (value === true) return t('wr.facts.allMonitors')
      if (value === false) return t('wr.facts.someMonitors')
      return ''
    default:
      return value == null ? '' : String(value)
  }
}

/** Markdown tablo hücresi: satır sonları boşluğa, `|` kaçışla; çok uzun hücre 300 karakterde kesilir. */
export function cellMd(text) {
  const s = String(text ?? '').replace(/\r?\n|\r/g, ' ').replace(/\|/g, '\\|').trim()
  return s.length > 300 ? `${s.slice(0, 299)}…` : s
}

/** Satırın kararlı anahtarı (seçim için): türün kimlik alanları varsa onlar, yoksa sıra numarası. */
export function factRowKey(row, index, kind) {
  const keys = ROW_ID_KEYS[kind] || ['id']
  const parts = keys.map((k) => row?.[k])
  if (parts.some((v) => v == null || v === '')) return `i:${index}`
  return `k:${parts.map(String).join('|')}`
}

/**
 * Seçilen satırlardan Markdown tablosu. Tamamen boş sütunlar (hiçbir seçili satırda değer yok) atılır; hiç satır yoksa ''.
 * `heading` verilirse tablonun üstüne kalın başlık satırı eklenir (ör. "Bu haftanın olay kayıtları").
 */
export function factsToMarkdown(kind, rows, t, heading) {
  const cols = FACT_COLUMNS[kind]
  const list = Array.isArray(rows) ? rows : []
  if (!cols || !list.length) return ''
  const cells = list.map((r) => cols.map((c) => cellMd(cellText(c, r, t))))
  const keep = cols.map((_, i) => cells.some((row) => row[i] !== ''))
  const used = cols.filter((_, i) => keep[i])
  if (!used.length) return ''
  const head = `| ${used.map((c) => cellMd(t(c.label))).join(' | ')} |`
  const sep = `| ${used.map(() => '---').join(' | ')} |`
  const body = cells.map((row) => `| ${row.filter((_, i) => keep[i]).join(' | ')} |`)
  const lines = [head, sep, ...body]
  return heading ? `**${cellMd(heading)}**\n\n${lines.join('\n')}` : lines.join('\n')
}

/** Listede satırın kısa özeti (seçim listesi için): ilk sütun + ikinci/üçüncü sütunlar. */
export function factSummary(kind, row, t) {
  const cols = FACT_COLUMNS[kind] || []
  const [first, ...rest] = cols.map((c) => cellText(c, row, t))
  return { title: first || t('wr.facts.untitled'), detail: rest.filter(Boolean).join(' · ') }
}
