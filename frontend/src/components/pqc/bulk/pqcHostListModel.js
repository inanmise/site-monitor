// Kuantum geçişi paket B (2026-12-11) — toplu tarama satır ayrıştırıcısının ÖN YÜZ İKİZİ. Kural kaynağı sunucudaki
// `service/crypto/PqcHostList.java`; iki taraf `PqcHostListTest.TABLE` doğruluk tablosunu paylaşır
// (pqcHostListModel.test.js Java kaynağını okur). Ön izleme içindir — karar her zaman sunucunun.
// Doğrusal tarama, düzenli ifade yok; satır / girdi / ad sayısı sınırlı.
// Kırpma (2026-12-24, paket H): JS `trim()` ile Java `strip()` farklı kırpar — TEK küme `ipRanges.js cleanText` =
// Java `IpRanges.clean` (bölünmez boşluk, BOM, U+001C… iki tarafta aynı).

import { cleanText } from '../../dns/ipRanges.js'

export const MAX_HOSTS = 200
export const MAX_INPUT_CHARS = 64000
export const MAX_LINES = 2000
export const MAX_LINE_CHARS = 300
export const DEFAULT_PORT = 443
export const SSH_PORT = 22
export const SMTP_PORT = 25

// Paket K-B (2026-12-24): girdi türü — Java `PqcHostList.KINDS` (sıra kalıcı).
export const KIND_TLS = 'tls'
export const KIND_SSH = 'ssh'
export const KIND_MAIL = 'mail'
export const KINDS = [KIND_TLS, KIND_SSH, KIND_MAIL]

/** Tekrar anahtarı — Java `PqcHostList.keyOf`. */
export function keyOf(kind, host, port) {
  if (kind === KIND_SSH) return `ssh:${host}:${port}`
  if (kind === KIND_MAIL) return `mx:${host}`
  return `${host}:${port}`
}

export const E_INVALID_HOST = 'INVALID_HOST'
export const E_INVALID_PORT = 'INVALID_PORT'
export const E_IPV6 = 'IPV6_UNSUPPORTED'
export const E_WILDCARD = 'WILDCARD'
export const E_LINE_TOO_LONG = 'LINE_TOO_LONG'
export const E_LIMIT = 'LIMIT'
export const ERROR_CODES = [E_INVALID_HOST, E_INVALID_PORT, E_IPV6, E_WILDCARD, E_LINE_TOO_LONG, E_LIMIT]

const SKIP = Object.freeze({ host: null, port: 0, error: null, kind: null })
const err = (code) => ({ host: null, port: 0, error: code, kind: null })

function isIpv4Literal(h) {
  for (let i = 0; i < h.length; i++) {
    const c = h[i]
    if (c !== '.' && (c < '0' || c > '9')) return false
  }
  return true
}

function isAscii(s) {
  for (let i = 0; i < s.length; i++) if (s.charCodeAt(i) > 0x7f) return false
  return true
}

function unquote(s) {
  if (s.length >= 2 && ((s.startsWith('"') && s.endsWith('"')) || (s.startsWith("'") && s.endsWith("'")))) {
    return cleanText(s.slice(1, -1))
  }
  return s
}

export function validIpv4(h) {
  const parts = h.split('.')
  if (parts.length !== 4) return false
  for (const p of parts) {
    if (p === '' || p.length > 3) return false
    if (p.length > 1 && p[0] === '0') return false
    if (Number(p) > 255) return false
  }
  return true
}

/** Küçük harfli ASCII ad (ya da IPv4) geçerli mi — Java `validHostname`. */
export function validHostname(h) {
  if (!h || h.length > 253) return false
  let digitsAndDots = true
  for (let i = 0; i < h.length; i++) {
    const c = h[i]
    if (c !== '.' && (c < '0' || c > '9')) { digitsAndDots = false; break }
  }
  if (digitsAndDots) return validIpv4(h)
  if (h.indexOf('.') < 0) return false
  let start = 0
  for (let i = 0; i <= h.length; i++) {
    if (i === h.length || h[i] === '.') {
      const n = i - start
      if (n < 1 || n > 63) return false
      if (h[start] === '-' || h[i - 1] === '-') return false
      for (let k = start; k < i; k++) {
        const c = h[k]
        const ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c === '-'
        if (!ok) return false
      }
      start = i + 1
    }
  }
  return true
}

function toAscii(host) {
  if (isAscii(host)) return host.toLowerCase()
  try {
    const h = new URL(`http://${host}`).hostname
    return h && isAscii(h) ? h.toLowerCase() : null
  } catch {
    return null
  }
}

/** Tek satır → { host, port, error, kind } (host + error ikisi null = atlanan satır). */
export function parseLine(raw) {
  if (raw == null) return SKIP
  let s = cleanText(raw)
  if (s === '' || s.startsWith('#')) return SKIP
  if (s.length > MAX_LINE_CHARS) return err(E_LINE_TOO_LONG)
  if (s.includes(',') || s.includes(';') || s.includes('\t')) {
    let first = null
    let start = 0
    for (let i = 0; i <= s.length; i++) {
      if (i === s.length || s[i] === ',' || s[i] === ';' || s[i] === '\t') {
        const cell = unquote(cleanText(s.slice(start, i)))
        if (cell !== '') { first = cell; break }
        start = i + 1
      }
    }
    if (first == null) return SKIP
    s = first
  } else {
    s = unquote(s)
    if (s === '') return SKIP
  }
  const lower = s.toLowerCase()
  let kind = null // null = porta göre (22 → ssh, başka → tls)
  if (lower.startsWith('https://')) { s = s.slice(8); kind = KIND_TLS }
  else if (lower.startsWith('http://')) { s = s.slice(7); kind = KIND_TLS }
  else if (lower.startsWith('ssh://')) { s = s.slice(6); kind = KIND_SSH }
  else if (lower.startsWith('mx:')) { s = cleanText(s.slice(3)); kind = KIND_MAIL }
  else if (s.includes('://')) return err(E_INVALID_HOST)
  let cut = s.length
  for (const c of ['/', '?', '#']) {
    const i = s.indexOf(c)
    if (i >= 0) cut = Math.min(cut, i)
  }
  s = s.slice(0, cut)
  if (s === '') return err(E_INVALID_HOST)
  if (s.includes('@')) return err(E_INVALID_HOST)
  if (s.startsWith('[')) return err(E_IPV6)
  let colons = 0
  for (let i = 0; i < s.length; i++) if (s[i] === ':') colons++
  if (colons > 1) return err(E_IPV6)
  if (kind === KIND_MAIL && colons > 0) return err(E_INVALID_PORT)
  let port = kind === KIND_SSH ? SSH_PORT : kind === KIND_MAIL ? SMTP_PORT : DEFAULT_PORT
  let host = s
  if (colons === 1) {
    const c = s.indexOf(':')
    host = s.slice(0, c)
    const p = s.slice(c + 1)
    if (p === '' || p.length > 5) return err(E_INVALID_PORT)
    let v = 0
    for (let i = 0; i < p.length; i++) {
      const ch = p[i]
      if (ch < '0' || ch > '9') return err(E_INVALID_PORT)
      v = v * 10 + (ch.charCodeAt(0) - 48)
    }
    if (v < 1 || v > 65535) return err(E_INVALID_PORT)
    port = v
  }
  if (host.includes('*')) return err(E_WILDCARD)
  if (host.endsWith('.')) host = host.slice(0, -1)
  if (host === '') return err(E_INVALID_HOST)
  // Java IDN STD3: boşluk / alt çizgi gibi karakterler reddedilir — ASCII ad için doğrulama aynı denetimle yapılır
  const ascii = toAscii(host)
  if (!ascii || !validHostname(ascii)) return err(E_INVALID_HOST)
  if (kind === KIND_MAIL && isIpv4Literal(ascii)) return err(E_INVALID_HOST)
  if (kind == null) kind = port === SSH_PORT ? KIND_SSH : KIND_TLS
  return { host: ascii, port, error: null, kind }
}

/**
 * Bütün metin → { entries[{line, host, port, kind}], errors[{line, text, code}], duplicates, linesTruncated }.
 * Aynı ad:port bir kez; {@link MAX_HOSTS} sonrası `LIMIT`, {@link MAX_LINES} satırdan fazlası okunmaz.
 */
export function parseHostList(text) {
  const entries = []
  const errors = []
  let duplicates = 0
  let linesTruncated = false
  if (!text) return { entries, errors, duplicates, linesTruncated }
  const src = String(text)
  const seen = new Set()
  let pos = 0
  let lineNo = 0
  while (pos <= src.length) {
    const nl = src.indexOf('\n', pos)
    const end = nl < 0 ? src.length : nl
    lineNo++
    if (lineNo > MAX_LINES) { linesTruncated = pos < src.length; break }
    const raw = src.slice(pos, end)
    pos = end + 1
    const one = parseLine(raw)
    if (one.host == null && one.error == null) {
      if (nl < 0) break
      continue
    }
    const trimmed = cleanText(raw)
    const shown = trimmed.length <= 120 ? trimmed : `${trimmed.slice(0, 120)}…`
    if (one.error) {
      errors.push({ line: lineNo, text: shown, code: one.error })
    } else {
      const key = keyOf(one.kind, one.host, one.port)
      if (seen.has(key)) duplicates++
      else {
        seen.add(key)
        if (entries.length >= MAX_HOSTS) errors.push({ line: lineNo, text: shown, code: E_LIMIT })
        else entries.push({ line: lineNo, host: one.host, port: one.port, kind: one.kind })
      }
    }
    if (nl < 0) break
  }
  return { entries, errors, duplicates, linesTruncated }
}
