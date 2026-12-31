/**
 * Nabız İzleme — "crontab'dan içe aktar" SAF kuralları (H1, 2026-12-25). Bileşen ve testler buradan okur.
 *
 * GİRDİ: yapıştırılan metin ya da dosya — en çok {@link CRONTAB_MAX_BYTES} (64 KB) ve {@link CRONTAB_MAX_LINES} (200)
 * satır; çözümleyici DOĞRUSAL (her satır bir kez taranır, kullanıcı metnine geri izleme yapan düzenli ifade yok).
 *
 * SATIR KURALLARI: boş ve `#` ile başlayan satırlar atlanır (sayılmaz), `AD=değer` ortam satırları atlanır (sayılır);
 * 5 alanlı cron ya da `@hourly|@daily|@midnight|@weekly|@monthly|@yearly|@annually`; `@reboot` ve çözülemeyen her şey
 * nedeniyle "atlandı" listesine girer. Sistem crontab biçiminde (`/etc/crontab`, `/etc/cron.d/*`) 6. belirteç kullanıcıdır.
 *
 * SARILMIŞ SATIR ({@link wrapLine}): özgün satır + sonda sinyal — işin çıkış kodu `X-Heartbeat-Exit-Code` başlığında,
 * sıfır değilse `/fail` yolu; anahtar izleme başına ortam değişkeninden (`HB_KEY_<GÜVENLİ_AD>`) okunur. Satıra güvenle
 * eklenemeyen komutlar SARILMAZ ve nedeni söylenir: kaçışsız `%` (cron onu satır sonu sayar — eklenen sinyal işin
 * girdisine karışırdı), sonda `&` (arka plan — `; rc=$?` sözdizimi hatası), tırnak dışı `#` (kabuk yorumu — eklenen
 * sinyal yorum olurdu).
 */
import { analyzeCron, graceForPeriod } from './quickSetupModel.js'
import { parseCron } from '../../dbquery/scheduleModel.js'
import { KEY_HEADER } from '../heartbeatModel.js'

export const CRONTAB_MAX_BYTES = 64 * 1024
export const CRONTAB_MAX_LINES = 200
/** Önerilen ad sınırı (sunucu 200 kabul eder; öneri kısa tutulur). */
export const SUGGEST_NAME_MAX = 120
/** Ortam değişkeni adındaki güvenli ad sınırı. */
export const ENV_NAME_MAX = 40
/** Atlanma nedenleri (i18n `hbm.ct.skip.<KOD>`). */
export const SKIP_REASONS = Object.freeze(['REBOOT', 'MACRO_UNKNOWN', 'FIELDS', 'NO_COMMAND', 'NO_USER', 'CRON_INVALID', 'NEVER_RUNS', 'TOO_FREQUENT'])
/** Satır uyarıları (i18n `hbm.ct.warn.<KOD>`). */
export const WARN_CODES = Object.freeze(['DOM_DOW_AND', 'UNVERIFIED', 'NO_WRAP_PERCENT', 'NO_WRAP_BACKGROUND', 'NO_WRAP_COMMENT',
  'TZ_DIFFERS', 'WRAP_PIPELINE'])
/** İstanbul saatine eşit sayılan saat dilimi adları (küçük harf; `TZ=:Europe/Istanbul` başındaki `:` atılır). */
export const ISTANBUL_ZONES = Object.freeze(['europe/istanbul', 'turkey', 'asia/istanbul'])
/** Ad önerisinde atlanan sarmalayıcı komutlar (taban adla karşılaştırılır). */
const WRAPPERS = new Set(['sudo', 'nice', 'ionice', 'nohup', 'timeout', 'flock', 'env', 'exec', 'time', 'chronic', 'run-one',
  'bash', 'sh', 'zsh', 'dash', 'ksh', 'python', 'python2', 'python3', 'perl', 'php', 'node', 'ruby', 'java', 'pwsh', 'powershell',
  'xargs', 'nocache', 'setsid', 'cronic', 'lckdo', 'su', 'runuser'])
/** Ad önerisinde komut ayıracı sayılan belirteçler. */
const OPERATORS = new Set(['&&', '||', ';', '|', '&', '>', '>>', '<', '2>', '2>>', '2>&1', '1>', '&>'])
const MACROS = new Set(['@hourly', '@daily', '@midnight', '@weekly', '@monthly', '@yearly', '@annually'])
const IDENT_START = (c) => (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c === '_'
const IDENT_PART = (c) => IDENT_START(c) || (c >= '0' && c <= '9')
const isSpace = (c) => c === ' ' || c === '\t'
// eslint-disable-next-line no-control-regex
const CONTROL = /[\u0000-\u001f\u007f]/g

/**
 * Satırı boşluklarla belirteçlere ayırır (doğrusal) — her belirteç `{ text, start, end }` (özgün satırdaki konum).
 * En çok `max` belirteç; geri kalan satır son belirtecin sonundan alınabilir.
 */
export function tokenize(line, max = 64) {
  const out = []
  const s = String(line ?? '')
  let i = 0
  while (i < s.length && out.length < max) {
    while (i < s.length && isSpace(s[i])) i++
    if (i >= s.length) break
    const start = i
    while (i < s.length && !isSpace(s[i])) i++
    out.push({ text: s.slice(start, i), start, end: i })
  }
  return out
}

/** `AD=değer` (ya da `AD = değer`) ortam satırı mı — cron satırının ilk alanı `=` içermez. */
export function isEnvLine(line) {
  const s = String(line ?? '').trimStart()
  if (!s || !IDENT_START(s[0])) return false
  let i = 1
  while (i < s.length && IDENT_PART(s[i])) i++
  while (i < s.length && isSpace(s[i])) i++
  return s[i] === '='
}

const isQuoteChar = (c) => c === '"' || c === "'"

/**
 * `AD=değer` ortam satırının adı ve değeri (değer kırpılır, çevreleyen tek tırnak çifti atılır) — değilse null.
 */
export function envAssignment(line) {
  const s = String(line ?? '').trim()
  if (!s || !IDENT_START(s[0])) return null
  let i = 1
  while (i < s.length && IDENT_PART(s[i])) i++
  const name = s.slice(0, i)
  while (i < s.length && isSpace(s[i])) i++
  if (s[i] !== '=') return null
  let value = s.slice(i + 1).trim()
  if (value.length >= 2 && isQuoteChar(value[0]) && value[value.length - 1] === value[0]) value = value.slice(1, -1)
  return { name, value }
}

/** Saat dilimi İstanbul saatine eşit mi (boş = sistem saati, eşit sayılır — bilinmez, uyarı verilmez). */
export function isIstanbulZone(zone) {
  let z = String(zone ?? '').trim().toLowerCase()
  if (z.startsWith(':')) z = z.slice(1)
  return !z || ISTANBUL_ZONES.includes(z)
}

/**
 * Sarılmış satırdaki `; rc=$?` yalnız SON komutun çıkış kodunu yakalar: tırnak ve komut ikamesi (`$( … )`, ters tırnak)
 * dışında tek `|` (boru hattı, `|&` dahil; `||` değil) ya da kaçışsız `;` (komut dizisi; sondaki `;` sarmada atılır)
 * varsa true. Doğrusal tek geçiş.
 */
export function pipelineRisk(command) {
  const s = String(command ?? '').trimEnd()
  let single = false
  let double = false
  let tick = false
  let depth = 0
  for (let i = 0; i < s.length; i++) {
    const c = s[i]
    if (single) { if (c === "'") single = false; continue }
    if (c === '\\') { i++; continue }
    if (c === '"') { double = !double; continue }
    if (double) {
      if (c === '$' && s[i + 1] === '(') { depth++; i++ }
      else if (c === ')' && depth > 0) depth--
      else if (c === '`') tick = !tick
      continue
    }
    if (c === "'") { single = true; continue }
    if (c === '`') { tick = !tick; continue }
    if (c === '$' && s[i + 1] === '(') { depth++; i++; continue }
    if (depth > 0) {
      if (c === '(') depth++
      else if (c === ')') depth--
      continue
    }
    if (tick) continue
    if (c === '|') {
      if (s[i + 1] === '|') { i++; continue }
      return true
    }
    if (c === ';') {
      let j = i + 1
      while (j < s.length && (isSpace(s[j]) || s[j] === ';')) j++
      if (j < s.length) return true
    }
  }
  return false
}

/**
 * Komutun satır sonuna güvenle sinyal eklenebilir mi → null (evet) ya da uyarı kodu.
 * Tırnakları izleyen tek geçiş; `\` kaçışını tanır.
 */
export function wrapBlocker(command) {
  const s = String(command ?? '')
  // cron `%`'yi kabuktan ÖNCE ve tırnaktan bağımsız işler; yalnız `\%` düz karakterdir.
  for (let i = 0; i < s.length; i++) {
    if (s[i] === '\\') { i++; continue }
    if (s[i] === '%') return 'NO_WRAP_PERCENT'
  }
  let single = false
  let double = false
  let prevSpace = true
  for (let i = 0; i < s.length; i++) {
    const c = s[i]
    if (c === '\\' && !single) { i++; prevSpace = false; continue }
    if (c === "'" && !double) single = !single
    else if (c === '"' && !single) double = !double
    else if (c === '#' && !single && !double && prevSpace) return 'NO_WRAP_COMMENT'
    prevSpace = isSpace(c)
  }
  const t = s.trimEnd()
  if (t.endsWith('&') && !t.endsWith('&&')) return 'NO_WRAP_BACKGROUND'
  return null
}

const isQuote = (c) => c === '"' || c === "'"
/** Baştaki / sondaki tırnakları atar (doğrusal — kullanıcı metninde geri izleme yapan düzenli ifade yok). */
const stripQuotes = (s) => {
  let a = 0
  let b = s.length
  while (a < b && isQuote(s[a])) a++
  while (b > a && isQuote(s[b - 1])) b--
  return s.slice(a, b)
}
const baseOf = (s) => {
  const t = stripQuotes(s)
  const i = Math.max(t.lastIndexOf('/'), t.lastIndexOf('\\'))
  return i >= 0 ? t.slice(i + 1) : t
}

/**
 * Kabuk kelimeleri (doğrusal, tek geçiş): tek / çift tırnak ve ters bölü kaçışı tanınır, tırnaklar atılır —
 * `"/opt/my app/x.sh"` tek kelimedir. En çok `max` kelime.
 */
export function shellWords(command, max = 50) {
  const s = String(command ?? '')
  const out = []
  let cur = ''
  let has = false
  let quote = ''
  for (let i = 0; i < s.length && out.length < max; i++) {
    const c = s[i]
    if (quote) {
      if (c === quote) quote = ''
      else if (c === '\\' && quote === '"' && i + 1 < s.length) cur += s[++i]
      else cur += c
      continue
    }
    if (isSpace(c)) {
      if (has) { out.push(cur); cur = ''; has = false }
      continue
    }
    has = true
    if (isQuote(c)) quote = c
    else if (c === '\\' && i + 1 < s.length) cur += s[++i]
    else cur += c
  }
  if (has && out.length < max) out.push(cur)
  return out
}

const isDigits = (s) => {
  if (!s) return false
  for (let i = 0; i < s.length; i++) if (s[i] < '0' || s[i] > '9') return false
  return true
}

/**
 * Kelimelerden ad adayı (bulunamazsa null). `depth` 0 iken `-c` ardından gelen tırnaklı komut (`bash -c "…"`) bir kez
 * içeriden okunur; boşluk içeren tırnaklı bir YOL (`"/opt/my app/x.sh"`) tek kelime sayılır.
 */
function nameCandidate(toks, depth) {
  let skipNext = 0
  let afterC = false
  for (let i = 0; i < toks.length; i++) {
    const tok = toks[i]
    const wasC = afterC
    afterC = tok === '-c'
    if (skipNext > 0) { skipNext--; continue }
    if (OPERATORS.has(tok) || tok.startsWith('>') || tok.startsWith('2>') || tok.startsWith('<')) continue
    if (tok === 'cd' || tok === 'timeout' || tok === 'flock' || tok === '-u' || tok === '-n' || tok === '-c') {
      if (tok === 'cd' || tok === 'timeout' || tok === 'flock' || tok === '-u') skipNext = 1
      continue
    }
    if (tok.startsWith('-') || isDigits(tok)) continue
    if (isEnvLine(tok) && !tok.includes('/')) continue
    if (depth === 0 && wasC && (tok.includes(' ') || tok.includes('\t'))) {
      const inner = nameCandidate(shellWords(tok, 50), 1)
      if (inner) return inner
    }
    const base = baseOf(tok)
    if (!base || WRAPPERS.has(base.toLowerCase())) continue
    return base
  }
  return null
}

/**
 * Komuttan ad önerisi: sarmalayıcılar (`sudo`, `nice`, `bash`, `python3` …), seçenekler (`-x`), sayılar, `AD=değer`
 * atamaları, `cd <dizin> &&` ve yönlendirmeler atlanır; kalan ilk kelimenin taban adı (`/opt/x/backup.sh` → `backup.sh`).
 * Bulunamazsa komutun başı. Denetim karakteri yok, boşluklar teke, en çok {@link SUGGEST_NAME_MAX}.
 */
export function suggestName(command) {
  const candidate = nameCandidate(shellWords(command, 50), 0)
  const raw = candidate || String(command ?? '').trim().slice(0, 60)
  const clean = raw.replace(CONTROL, ' ').replace(/\s+/g, ' ').trim()
  return clean.slice(0, SUGGEST_NAME_MAX).trim() || 'cron'
}

/**
 * Adı `taken` (küçük harfli küme) ve kendi içinde tekil yapar: "ad", "ad (2)", "ad (3)" … — her aday ≤ `max`.
 * Bulunan ad kümeye eklenir.
 */
export function uniqueName(base, taken, max = SUGGEST_NAME_MAX) {
  const b = String(base ?? '').trim() || 'cron'
  const fit = (s, suffix) => `${s.slice(0, Math.max(1, max - suffix.length)).trimEnd()}${suffix}`
  let name = fit(b, '')
  for (let n = 2; n <= 1000 && taken.has(name.toLowerCase()); n++) name = fit(b, ` (${n})`)
  taken.add(name.toLowerCase())
  return name
}

/**
 * Crontab metnini çözümler. `existingNames`: sunucudaki izleme adları (tekillik için).
 * → `{ error?: 'TOO_LARGE'|'TOO_MANY_LINES'|'EMPTY', rows: [...], skipped: [...], env: n, comments: n, tz }` —
 * `tz`: bir satıra uygulanan, İstanbul'a eşit OLMAYAN ilk `CRON_TZ` / `TZ` değeri (yoksa null).
 * Satır: `{ key, lineNo, line, expr, user, command, name, graceMinutes, period, warnings[], include }`.
 * Atlanan: `{ lineNo, line, reason }`.
 */
export function parseCrontab(text, { system = false, existingNames = [] } = {}) {
  const src = String(text ?? '')
  if (new Blob([src]).size > CRONTAB_MAX_BYTES) return { error: 'TOO_LARGE', rows: [], skipped: [], env: 0, comments: 0, tz: null }
  const lines = src.split('\n')
  if (lines.length > 0 && lines[lines.length - 1] === '') lines.pop()
  if (lines.length > CRONTAB_MAX_LINES) return { error: 'TOO_MANY_LINES', rows: [], skipped: [], env: 0, comments: 0, tz: null }
  const taken = new Set((existingNames || []).map((n) => String(n ?? '').trim().toLowerCase()).filter(Boolean))
  const rows = []
  const skipped = []
  let env = 0
  let comments = 0
  // CRON_TZ (cronie) zamanlamayı belirler; yalnız TZ varsa ona bakılır. Boş değer sıfırlar.
  let cronTz = ''
  let plainTz = ''
  let tz = null
  lines.forEach((rawLine, idx) => {
    const line = rawLine.endsWith('\r') ? rawLine.slice(0, -1) : rawLine
    const lineNo = idx + 1
    const trimmed = line.trim()
    if (!trimmed) return
    if (trimmed.startsWith('#')) { comments++; return }
    if (isEnvLine(trimmed)) {
      env++
      const a = envAssignment(trimmed)
      if (a?.name === 'CRON_TZ') cronTz = a.value
      else if (a?.name === 'TZ') plainTz = a.value
      return
    }
    const toks = tokenize(line, 8)
    let expr
    let cmdTokIdx
    if (toks[0].text.startsWith('@')) {
      const macro = toks[0].text.toLowerCase()
      if (macro === '@reboot') { skipped.push({ lineNo, line, reason: 'REBOOT' }); return }
      if (!MACROS.has(macro)) { skipped.push({ lineNo, line, reason: 'MACRO_UNKNOWN' }); return }
      expr = macro
      cmdTokIdx = 1
    } else {
      if (toks.length < 5) { skipped.push({ lineNo, line, reason: 'FIELDS' }); return }
      expr = toks.slice(0, 5).map((t) => t.text).join(' ')
      cmdTokIdx = 5
    }
    let user = null
    if (system) {
      if (toks.length <= cmdTokIdx) { skipped.push({ lineNo, line, reason: 'NO_USER' }); return }
      user = toks[cmdTokIdx].text
      cmdTokIdx++
    }
    if (toks.length <= cmdTokIdx) { skipped.push({ lineNo, line, reason: 'NO_COMMAND' }); return }
    const command = line.slice(toks[cmdTokIdx].start).trimEnd()
    const a = analyzeCron(expr)
    if (a.problem === 'invalid' || a.problem === 'required') { skipped.push({ lineNo, line, reason: 'CRON_INVALID' }); return }
    if (a.problem === 'neverRuns') { skipped.push({ lineNo, line, reason: 'NEVER_RUNS' }); return }
    if (a.problem === 'tooFrequent') { skipped.push({ lineNo, line, reason: 'TOO_FREQUENT' }); return }
    const warnings = []
    if (a.problem === 'unverified') warnings.push('UNVERIFIED')
    const c = a.problem ? null : parseCron(a.expr)
    if (c && !c.dom.any && !c.dow.any) warnings.push('DOM_DOW_AND')
    const blocker = wrapBlocker(command)
    if (blocker) warnings.push(blocker)
    else if (pipelineRisk(command)) warnings.push('WRAP_PIPELINE')
    const zone = cronTz || plainTz
    if (!isIstanbulZone(zone)) {
      warnings.push('TZ_DIFFERS')
      if (tz == null) tz = zone
    }
    rows.push({
      key: `l${lineNo}`,
      lineNo,
      line,
      expr: a.expr,
      user,
      command,
      name: uniqueName(suggestName(command), taken),
      graceMinutes: Math.round(graceForPeriod(a.period) / 60),
      period: a.period,
      warnings,
      include: true,
    })
  })
  if (rows.length === 0 && skipped.length === 0) return { error: 'EMPTY', rows, skipped, env, comments, tz }
  return { rows, skipped, env, comments, tz }
}

/**
 * Önizlemede ad değişti → tekillik yeniden: `rows` içindeki diğer SEÇİLİ satırlar + sunucu adları. Çakışan satır anahtarları
 * → `{ [key]: 'duplicate' }` (büyük-küçük harf duyarsız).
 */
export function duplicateNames(rows, existingNames = []) {
  const server = new Set((existingNames || []).map((n) => String(n ?? '').trim().toLowerCase()).filter(Boolean))
  const seen = new Map()
  const out = {}
  for (const r of rows || []) {
    if (!r.include) continue
    const k = String(r.name ?? '').trim().toLowerCase()
    if (!k) continue
    if (server.has(k)) out[r.key] = 'exists'
    if (seen.has(k)) { out[r.key] = 'duplicate'; out[seen.get(k)] ||= 'duplicate' } else seen.set(k, r.key)
  }
  return out
}

/** İzleme adından güvenli ortam değişkeni adı: `HB_KEY_<BÜYÜK_HARF_RAKAM_ALT_ÇİZGİ>` (Türkçe harfler ASCII'ye). */
export function envNameFor(name, taken = new Set()) {
  const ascii = String(name ?? '').toUpperCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '')
  let safe = ''
  let lastUnderscore = true
  for (const ch of ascii) {
    const ok = (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')
    if (ok) { safe += ch; lastUnderscore = false } else if (!lastUnderscore) { safe += '_'; lastUnderscore = true }
    if (safe.length >= ENV_NAME_MAX) break
  }
  safe = safe.replace(/_+$/, '')
  if (!safe) safe = 'JOB'
  let env = `HB_KEY_${safe}`
  for (let n = 2; n <= 1000 && taken.has(env); n++) env = `HB_KEY_${safe}_${n}`
  taken.add(env)
  return env
}

/** Kabuk için çift tırnak içine güvenli metin (`"`, `\`, `$`, `` ` `` kaçışlı). */
const dq = (s) => String(s ?? '').replace(/[\\"$`]/g, (c) => `\\${c}`)

/**
 * Sarılmış crontab satırı: özgün satır + `; rc=$?; curl … ` — çıkış kodu başlıkta, sıfır değilse `/fail`.
 * Güvenle sarılamayan satırda (bkz. {@link wrapBlocker}) null.
 */
export function wrapLine({ line, command }, { pingUrl, envName }) {
  if (wrapBlocker(command)) return null
  // Sondaki kaçışsız `;` atılır (`cmd;` + `; rc=$?` → `;;` kabukta sözdizimi hatası); `\;` (find -exec) korunur.
  let base = String(line ?? '').trimEnd()
  while (base.endsWith(';') && !base.endsWith('\\;')) base = base.slice(0, -1).trimEnd()
  const url = dq(String(pingUrl ?? '').replace(/\/+$/, ''))
  return `${base}; rc=$?; curl -fsS -m 10 --retry 2 -o /dev/null -X POST -H "${KEY_HEADER}: $${envName}" `
    + `-H "X-Heartbeat-Exit-Code: $rc" "${url}$([ "$rc" -eq 0 ] || echo /fail)"`
}

/**
 * Sonuç metni (kopyala / indir). `created`: `[{ row, envName, pingUrl, key }]` (key yalnız oluşturma yanıtından;
 * bileşen belleğinde). `includeKeys` açıkken başa gerçek `HB_KEY_…=` satırları; kapalıyken yorum satırı yer tutucu.
 * `texts`: `{ header, keyPlaceholder(env), noWrap(lineNo) }` — dil bileşenden gelir (saf kalır).
 */
export function wrappedOutput(created, { includeKeys = false, texts = {} } = {}) {
  const out = []
  if (texts.header) out.push(`# ${texts.header}`)
  for (const c of created || []) {
    if (includeKeys && c.key) out.push(`${c.envName}=${c.key}`)
    else out.push(`# ${c.envName}=${texts.keyPlaceholder ? texts.keyPlaceholder(c.envName) : '…'}`)
  }
  if (out.length) out.push('')
  for (const c of created || []) {
    const w = wrapLine(c.row, c)
    if (w) out.push(w)
    else {
      if (texts.noWrap) out.push(`# ${texts.noWrap(c.row.lineNo)}`)
      out.push(c.row.line)
    }
  }
  return `${out.join('\n')}\n`
}

/** Bir satırın oluşturma gövdesine giren alanları (uzun formun üstüne yazılır). */
export function rowQuickForm(r, { teamId, groupName, tags }) {
  return {
    name: String(r.name ?? '').trim(),
    teamId: teamId == null ? '' : String(teamId),
    groupName: String(groupName ?? '').trim(),
    tags: String(tags ?? '').trim(),
    preset: 'cron',
    cron: r.expr,
    time: '02:00',
    day: 1,
    graceMinutes: r.graceMinutes,
    graceTouched: true,
  }
}

/** Koşum sonucu durumları (i18n `hbm.ct.status.<durum>`). */
export const RUN_STATUSES = Object.freeze(['pending', 'running', 'done', 'rejected', 'unknown', 'skipped'])

/** Yeniden denenecek satırlar: yalnız reddedilen ve atlanan (durdurulan) — "sonuç bilinmiyor" ad ile çözülür. */
export function retryKeys(results) {
  return Object.entries(results || {}).filter(([, r]) => r?.status === 'rejected' || r?.status === 'skipped').map(([k]) => k)
}
