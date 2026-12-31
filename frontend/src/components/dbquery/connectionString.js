// Veritabanı Sorgu İzleme — "Bağlantı dizesi yapıştır" (2026-11-05, A1) SAF ayrıştırıcısı. İstemcide çalışır, sunucuya
// hiçbir şey gitmez. Desteklenen biçimler:
//   • jdbc:postgresql://h[:p][/db][?sslmode=…&user=…]          • postgres://user[:parola]@h[:p]/db[?sslmode=…]
//   • jdbc:sqlserver://h[\örnek][:p];databaseName=…;encrypt=…;trustServerCertificate=…   • jdbc:jtds:sqlserver://h[:p][/db][;…]
//   • jdbc:oracle:thin:[kullanıcı/parola]@//h:p/servis · @h:p:SID · @h:p/servis · @tcps://h:p/servis · @(DESCRIPTION=…)
//   • jdbc:mysql://h[:p][/db][?sslMode=…&user=…] · jdbc:mariadb://… · mysql://user@h[:p]/db (V-B, 2026-12-25)
//   • anahtar=değer; (ADO.NET / Npgsql / ODP.NET: Server=…;Database=…;User Id=…  ·  Host=…;Port=…;Database=…
//     · MySQL Connector/NET: Server=…;Port=3306;Database=…;Uid=…)
//   • h:p/db · h:p · h/db (tür yok — porttan TÜR ÖNERİSİ)
// V-A (2026-12-24): çoklu sunucu — PostgreSQL `h1:p1,h2:p2` (JDBC / URI / Npgsql Host) ve Oracle `(ADDRESS_LIST=…)` /
// `h1,h2:p/servis` ilk sunucuyu ana sunucuya, kalanları (en çok MAX_EXTRA_HOSTS) "Ek sunucular" alanına yazar;
// PostgreSQL `targetServerType` / `target_session_attrs` / Npgsql `Target Session Attributes` → hedef sunucu türü;
// SQL Server `applicationIntent` / `multiSubnetFailover` → iki anahtar.
// Kesin kural: dizedeki PAROLA asla alanlara taşınmaz (yalnız `hadPassword` bayrağı — çağıran uyarır ve kutuyu temizler).
// Doğrusal tarama: girdi önce `MAX_CONN_STRING` ile sınırlanır, iç içe nicelik içeren düzenli ifade yok.

import { DEFAULT_PORT, MAX_EXTRA_HOSTS, ORACLE_TCPS_PORT, PG_SSL_MODES, changeDbType, setOracleTcps, sslModesOf } from './connectionModel.js'

/** Yapıştırılan dizenin üst sınırı (karakter) — daha uzunu ayrıştırılmaz. */
export const MAX_CONN_STRING = 2000

/** Ayrıştırma hata kodları (`dbq.conn.paste.err.<KOD>`). */
/** `UNSAFE`: dize parola içeriyor (ya da içeriyor olabilir) ve parola alanlardan güvenle ayrılamadı — hiçbir alan doldurulmaz. */
export const PASTE_ERRORS = Object.freeze(['EMPTY', 'TOO_LONG', 'UNRECOGNIZED', 'NO_HOST', 'UNSAFE'])
/** Not kodları (`dbq.conn.paste.note.<KOD>`) — alan doldurulmadı ya da varsayıma gidildi. */
export const PASTE_NOTES = Object.freeze(['MULTI_HOST', 'SSL_MODE_IGNORED', 'PORT_INVALID', 'ENCRYPT_IGNORED', 'DESCRIPTION_PARTIAL',
  'INSTANCE_NEEDS_PORT', 'EXTRA_HOSTS_PARTIAL', 'TARGET_TYPE_IGNORED'])
/** Değer taşıyan notlar — değer güvenle gösterilemiyorsa (`value` null) metnin değersiz biçimi `dbq.conn.paste.noteNoValue.<KOD>`. */
export const VALUED_NOTES = Object.freeze(['PORT_INVALID', 'SSL_MODE_IGNORED', 'ENCRYPT_IGNORED'])

/** Doldurulabilen form alanları — "şunlar dolduruldu" listesinin sırası. */
export const FILLABLE = Object.freeze(['db_type', 'host', 'port', 'mssql_instance', 'database_name', 'oracle_mode', 'oracle_tcps',
  'username', 'ssl_mode', 'mssql_encrypt', 'mssql_trust_server_certificate', 'extra_hosts', 'pg_target_server_type',
  'mssql_read_only_intent', 'mssql_multi_subnet_failover'])

/** Porttan tür tahmini (yalnız ÖNERİ — tür değiştirilmez). */
const PORT_TYPE = { 5432: 'POSTGRESQL', 1433: 'MSSQL', 1521: 'ORACLE', [ORACLE_TCPS_PORT]: 'ORACLE', 3306: 'MYSQL' }

const HOST_OK = /^[A-Za-z0-9._-]+$/
const IPV6_OK = /^[0-9A-Fa-f:.]+$/

function result(over = {}) {
  return { ok: false, error: null, db_type: null, typeSource: null, fields: {}, hadPassword: false, notes: [], ...over }
}

function decode(s) {
  try { return decodeURIComponent(s) } catch { return s }
}

function stripQuotes(s) {
  if (s.length >= 2 && ((s[0] === '"' && s.at(-1) === '"') || (s[0] === "'" && s.at(-1) === "'"))) return s.slice(1, -1).trim()
  return s
}

/** Büyük / küçük harf duyarsız önek eşleşmesi. */
const startsI = (s, prefix) => s.slice(0, prefix.length).toLowerCase() === prefix

/**
 * Notlarda değer YALNIZ güvenli olduğu kesinse gösterilir (2026-11-05 hata avı D3): port notunda rakam (en çok 5), SSL kipi
 * notunda libpq'nun tanıdığı bir kip adı. Başka her şey (harfli "port", tanınmayan şifreleme değeri) — kimlik satırı
 * yanlışlıkla yapıştırıldığında (`app_user:S3cretPass`) ya da parolanın ayracı yanlış yerden kesildiğinde parola parçası
 * olabilir — GÖSTERİLMEZ: not değersiz düşer (`dbq.conn.paste.noteNoValue.<KOD>`).
 */
const SAFE_PORT_NOTE = /^\d{1,5}$/
/** libpq SSL kipleri — formun desteklemediği (allow, verify-ca) notta adıyla gösterilebilir (sabit sözcük, sır değil). */
const LIBPQ_SSL_MODES = new Set(['disable', 'allow', 'prefer', 'require', 'verify-ca', 'verify-full'])

/** Port metni → sayı (1–65535) ya da null; geçersizse not düşülür (değer yalnız rakamsa gösterilir — D3). */
function portOf(text, notes) {
  const s = String(text ?? '').trim()
  if (!s) return null
  if (/^\d{1,5}$/.test(s)) {
    const n = Number(s)
    if (n >= 1 && n <= 65535) return n
  }
  notes.push({ code: 'PORT_INVALID', value: SAFE_PORT_NOTE.test(s) ? s : null })
  return null
}

/** Sunucu adı / IP → geçerliyse temiz değer, değilse null. IPv6 köşeli ayraçsız saklanır. */
function hostOf(text) {
  let s = String(text ?? '').trim()
  if (s.startsWith('[') && s.endsWith(']')) s = s.slice(1, -1)
  if (!s || s.length > 253) return null
  if (HOST_OK.test(s) || (s.includes(':') && IPV6_OK.test(s))) return s
  return null
}

/**
 * "h[:p]" ya da "[v6]:p" → { host, port }. `sep` port ayıracı (':' — MSSQL ADO.NET için ',').
 * Çoklu sunucu ("h1:5432,h2:5432") → ilki + MULTI_HOST notu.
 */
function hostPort(text, notes, { sep = ':', multi = ',' } = {}) {
  let s = String(text ?? '').trim()
  if (multi && sep !== multi && s.includes(multi)) {
    notes.push({ code: 'MULTI_HOST' })
    s = s.slice(0, s.indexOf(multi))
  }
  if (s.startsWith('[')) {
    const close = s.indexOf(']')
    if (close < 0) return { host: null, port: null }
    const host = hostOf(s.slice(0, close + 1))
    const rest = s.slice(close + 1)
    return { host, port: rest.startsWith(sep) ? portOf(rest.slice(1), notes) : null }
  }
  const i = s.lastIndexOf(sep)
  if (i > 0 && (sep !== ':' || s.indexOf(':') === i)) {
    return { host: hostOf(s.slice(0, i)), port: portOf(s.slice(i + 1), notes) }
  }
  return { host: hostOf(s), port: null }
}

/**
 * V-A: virgülle ayrılmış sunucu listesi ("h1:5432,h2:5433", "[::1]:5432,db2") → ilk sunucu + en çok MAX_EXTRA_HOSTS ek
 * sunucu (`h[:p]`, IPv6 köşeli ayraçlı — sunucunun "Ek sunucular" biçimi). Okunamayan (geçersiz ad / port) ya da sınırı aşan
 * ek sunucu ALINMAZ ve `partial` işaretlenir (not `EXTRA_HOSTS_PARTIAL`; ek sunucuların port notları ana port notuyla
 * karışmasın diye ayrı tutulur). Doğrusal: girdi zaten MAX_CONN_STRING ile sınırlı.
 */
function splitHostList(text, notes) {
  const parts = String(text ?? '').split(',').map((p) => p.trim()).filter(Boolean)
  if (!parts.length) return { host: null, port: null, extras: [], partial: false }
  const first = hostPort(parts[0], notes, { multi: null })
  const extras = []
  let partial = false
  for (const part of parts.slice(1)) {
    if (extras.length >= MAX_EXTRA_HOSTS) { partial = true; break }
    const own = []
    const { host, port } = hostPort(part, own, { multi: null })
    if (!host || own.length) { partial = true; continue }
    const h = host.includes(':') ? `[${host}]` : host
    extras.push(port != null ? `${h}:${port}` : h)
  }
  return { host: first.host, port: first.port, extras, partial }
}

/** Ek sunucuları alanlara yazar (boş liste yazılmaz) ve okunamayan / fazla ek sunucu için not düşer. */
function applyExtras(r, list) {
  if (list.extras.length) r.fields.extra_hosts = list.extras.join(', ')
  if (list.partial) r.notes.push({ code: 'EXTRA_HOSTS_PARTIAL' })
}

/**
 * PostgreSQL hedef sunucu türü (pgjdbc `targetServerType`, libpq `target_session_attrs`, Npgsql `Target Session
 * Attributes`) → formun dört değerinden biri. Eşanlamlılar (master / read-write → primary, slave / standby / read-only →
 * secondary, preferSlave / prefer-standby → preferSecondary) çevrilir; karşılığı olmayan (preferPrimary …) ya da tanınmayan
 * değer alan doldurmaz, değersiz not düşülür (değer parola parçası olabilir — D3).
 */
const PG_TARGET_ALIASES = Object.freeze({
  any: 'any', primary: 'primary', master: 'primary', readwrite: 'primary',
  secondary: 'secondary', slave: 'secondary', standby: 'secondary', readonly: 'secondary',
  prefersecondary: 'preferSecondary', preferslave: 'preferSecondary', preferstandby: 'preferSecondary',
})
function pgTargetOf(v, notes) {
  const s = String(v ?? '').trim()
  if (!s) return undefined
  const key = s.toLowerCase().replace(/[-_\s]/g, '')
  if (Object.prototype.hasOwnProperty.call(PG_TARGET_ALIASES, key)) return PG_TARGET_ALIASES[key]
  notes.push({ code: 'TARGET_TYPE_IGNORED' })
  return undefined
}

/**
 * "a=b&c=d" ya da "a=b;c=d" → { anahtar(küçük harf, boşluksuz): değer }. Değer çözülmez (çağıran karar verir).
 * `;` ayraçlı (ADO.NET / JDBC özellikleri) değer tırnakla başlıyorsa TIRNAK SONUNA kadar tek değerdir (`""` = tırnak
 * karakteri; kapanmamış tırnak = dizenin sonuna kadar) — `Password="a;Database=X"` parolanın içindeki `Database=X`'i
 * alan sanmaz (Y1). Tek geçiş, doğrusal.
 */
function params(text, sep) {
  const out = {}
  const s = String(text || '')
  const n = s.length
  let i = 0
  while (i < n) {
    let j = i
    while (j < n && s[j] !== '=' && s[j] !== sep) j++
    if (j >= n || s[j] === sep) { i = j + 1; continue }   // '=' olmayan parça atlanır
    const key = s.slice(i, j).trim().toLowerCase().replace(/\s+/g, '')
    let v = j + 1
    while (v < n && s[v] === ' ') v++
    let value
    if (sep === ';' && v < n && (s[v] === '"' || s[v] === "'")) {
      const quote = s[v]
      let m = v + 1
      let buf = ''
      for (; m < n; m++) {
        if (s[m] === quote) {
          if (s[m + 1] === quote) { buf += quote; m++; continue }
          break
        }
        buf += s[m]
      }
      value = buf
      let e = m + 1
      while (e < n && s[e] !== sep) e++
      i = e + 1
    } else {
      let e = v
      while (e < n && s[e] !== sep) e++
      value = s.slice(v, e).trim()
      i = e + 1
    }
    if (key && !(key in out)) out[key] = value
  }
  return out
}

const TRUE_WORDS = new Set(['true', 'yes', '1', 'mandatory', 'strict'])
const FALSE_WORDS = new Set(['false', 'no', '0', 'optional'])
function boolOf(v, notes) {
  const s = String(v ?? '').trim().toLowerCase()
  if (TRUE_WORDS.has(s)) return true
  if (FALSE_WORDS.has(s)) return false
  // Tanınmayan değer gösterilmez: ayraçsız `;` içeren parolanın parçası olabilir (D3)
  if (s) notes.push({ code: 'ENCRYPT_IGNORED', value: null })
  return undefined
}

/** PostgreSQL sslmode → formun dört kipinden biri; desteklenmeyen (verify-ca, allow …) not düşülür, alan doldurulmaz. */
function sslModeOf(v, notes) {
  const s = String(v ?? '').trim().toLowerCase().replace(/_/g, '-')
  if (!s) return undefined
  const norm = s === 'verifyfull' ? 'verify-full' : s
  if (PG_SSL_MODES.includes(norm)) return norm
  notes.push({ code: 'SSL_MODE_IGNORED', value: LIBPQ_SSL_MODES.has(norm) ? norm : null })
  return undefined
}

function setIf(fields, key, value) {
  if (value !== undefined && value !== null && value !== '') fields[key] = value
}

/** Bulunan parolayı (ham ve çözülmüş) güvenlik ağına kaydeder — alanlara ASLA yazılmaz, sonuçtan da silinir. */
function addSecret(r, value) {
  const v = String(value ?? '')
  if (!v) return
  r.hadPassword = true
  r.secrets?.push(v)
}

/** Kullanıcı adında olamayacak karakterler: parola ayracı ya da parola kalıntısı belirtisi (Y1). */
const USER_FROM_INFO_BAD = /[/:@?;=\s]/

// ── PostgreSQL ────────────────────────────────────────────────────────────────────────────────────────────────────

/**
 * Kullanıcı bilgisi (`kullanıcı[:parola]@`) nerede bitiyor? Yüzde kodlaması yapılmamış parolada `/ ? @ :` olabilir, bu yüzden
 * SON `@` esas alınır (Y1: `app:se/cret@db1` eskiden yolu `/`'tan kesip parolanın kuyruğunu veritabanı adına yazıyordu).
 * Tek istisna: son `@` sorgu parametresinin DEĞERİNDE ise (`?user=ad@sunucu` — Azure), kullanıcı bilgisi yalnız yetki
 * bölümünde (ilk `/` ya da `?`'den önce) aranır. Dönen: `{ info | null, rest }` — `rest` = sunucu[:port][/db][?…].
 */
function splitUserInfo(body) {
  const lastAt = body.lastIndexOf('@')
  if (lastAt < 0) return { info: null, rest: body }
  const after = body.slice(lastAt + 1)
  const cut = after.search(/[/?]/)
  const head = cut >= 0 ? after.slice(0, cut) : after
  const before = body.slice(0, lastAt)
  const q = before.lastIndexOf('?')
  // Son '@' bir sorgu değerinin içinde mi: son '?' (ya da '&') ile '@' arasındaki parça "anahtar=" içeriyor
  const segStart = Math.max(q, before.lastIndexOf('&'))
  const inQueryValue = q >= 0 && before.slice(segStart + 1).includes('=')
  if (!inQueryValue && hostPort(head, []).host) return { info: before, rest: after }
  // '@' var, sorgu değerinde değil ve ardından geçerli sunucu gelmiyor → nerede bittiği bilinemez (parola parçası alanlara
  // düşebilir) — hiç ayrıştırılmaz
  if (!inQueryValue) return { ambiguous: true }
  const firstSep = body.search(/[/?]/)
  const authority = firstSep >= 0 ? body.slice(0, firstSep) : body
  const at = authority.lastIndexOf('@')
  if (at < 0) return { info: null, rest: body }
  return { info: authority.slice(0, at), rest: body.slice(at + 1) }
}

/** "//[kullanıcı[:parola]@]h[:p][/db][?…]" (JDBC ve URI). */
function parsePgUrl(rest, r) {
  if (!rest.startsWith('//')) return result({ error: 'UNRECOGNIZED' })
  const split = splitUserInfo(rest.slice(2))
  if (split.ambiguous) return result({ error: 'UNSAFE', hadPassword: true })
  const { info, rest: target } = split
  let s = target
  const q = s.indexOf('?')
  const query = q >= 0 ? s.slice(q + 1) : ''
  if (q >= 0) s = s.slice(0, q)
  const slash = s.indexOf('/')
  const hp = slash >= 0 ? s.slice(0, slash) : s
  const db = slash >= 0 ? decode(s.slice(slash + 1)) : ''
  if (info != null) {
    const colon = info.indexOf(':')
    if (colon >= 0) addSecret(r, info.slice(colon + 1))
    const user = decode(colon >= 0 ? info.slice(0, colon) : info)
    // Kullanıcı bilgisinde parola ayracı / kalıntısı → güvenle ayrılamaz
    if (USER_FROM_INFO_BAD.test(user)) return result({ error: 'UNSAFE', hadPassword: true })
    setIf(r.fields, 'username', user)
  }
  const list = splitHostList(hp, r.notes)
  if (!list.host) return result({ error: 'NO_HOST', hadPassword: r.hadPassword })
  r.fields.host = list.host
  setIf(r.fields, 'port', list.port)
  applyExtras(r, list)
  setIf(r.fields, 'database_name', db)
  const p = params(query, '&')
  if ('password' in p) { r.hadPassword = true; addSecret(r, p.password) }
  if (p.user && !r.fields.username) setIf(r.fields, 'username', decode(p.user))
  const ssl = sslModeOf(p.sslmode ? decode(p.sslmode) : '', r.notes)
  if (ssl) r.fields.ssl_mode = ssl
  else if (!p.sslmode && (p.ssl === 'true' || p.ssl === '1')) r.fields.ssl_mode = 'require'
  const targetType = p.targetservertype ?? p.target_session_attrs
  if (targetType != null) setIf(r.fields, 'pg_target_server_type', pgTargetOf(decode(targetType), r.notes))
  return { ...r, ok: true, db_type: 'POSTGRESQL', typeSource: 'explicit' }
}

// ── MySQL / MariaDB (V-B, 2026-12-25) ─────────────────────────────────────────────────────────────────────────────

/**
 * MySQL Connector/J (`sslMode=DISABLED|PREFERRED|REQUIRED|VERIFY_CA|VERIFY_IDENTITY`), mysql istemcisi (`ssl-mode=`) ve
 * MariaDB Connector/J (`sslMode=disable|trust|verify-ca|verify-full`) TLS kipleri → formun dört kipinden biri. `PREFERRED`
 * formda yok (şifrelemeyi sunucuya bırakır) — alan doldurulmaz, not düşülür (form varsayılanı verify-full kalır).
 */
const MYSQL_SSL_ALIASES = Object.freeze({
  disable: 'disable', disabled: 'disable', trust: 'trust', required: 'trust', require: 'trust',
  verifyca: 'verify-ca', verifyfull: 'verify-full', verifyidentity: 'verify-full',
})
/** Notta adıyla gösterilebilecek (sabit sözcük, sır değil) ama formda karşılığı olmayan MySQL kipleri. */
const MYSQL_SSL_KNOWN = new Set(['preferred', 'prefer'])
function mysqlSslModeOf(v, notes) {
  const s = String(v ?? '').trim()
  if (!s) return undefined
  const key = s.toLowerCase().replace(/[-_\s]/g, '')
  if (Object.prototype.hasOwnProperty.call(MYSQL_SSL_ALIASES, key)) return MYSQL_SSL_ALIASES[key]
  notes.push({ code: 'SSL_MODE_IGNORED', value: MYSQL_SSL_KNOWN.has(key) ? key : null })
  return undefined
}

/**
 * Eski sürücü anahtarları (`useSSL` / `useSsl` / `ssl`, `verifyServerCertificate`, `trustServerCertificate`) → kip. Yalnız
 * `sslMode` yoksa sorulur. Şifreleme kapalı → disable; açık + doğrulama kapalı → trust; açık + doğrulama açık → verify-ca;
 * yalnız "açık" denmişse (doğrulama bilinmiyor) alan doldurulmaz.
 */
function mysqlLegacySsl(p, notes) {
  const use = p.usessl ?? p.ssl
  if (use == null) return undefined
  const on = boolOf(decode(use), notes)
  if (on === false) return 'disable'
  if (on !== true) return undefined
  const trust = p.trustservercertificate != null ? boolOf(decode(p.trustservercertificate), notes) : undefined
  const verify = p.verifyservercertificate != null ? boolOf(decode(p.verifyservercertificate), notes) : undefined
  if (trust === true || verify === false) return 'trust'
  if (verify === true) return 'verify-ca'
  return undefined
}

/** MySQL / MariaDB sürücü önekleri (yük dengeleme, kopya) — ilk sunucu alınır, çoklu sunucu notu düşülür. */
const MYSQL_PROTOCOL_PREFIX = /^(loadbalance|load-balance|replication|sequential|failover|aurora):/i

/** "//[kullanıcı[:parola]@]h[:p][,h2…][/db][?…]" — MySQL / MariaDB JDBC ve URI. */
function parseMysqlUrl(rest, r) {
  let body = rest
  const prefix = MYSQL_PROTOCOL_PREFIX.exec(body)
  if (prefix) body = body.slice(prefix[0].length)
  if (!body.startsWith('//')) return result({ error: 'UNRECOGNIZED' })
  const split = splitUserInfo(body.slice(2))
  if (split.ambiguous) return result({ error: 'UNSAFE', hadPassword: true })
  const { info, rest: target } = split
  let s = target
  const q = s.indexOf('?')
  const query = q >= 0 ? s.slice(q + 1) : ''
  if (q >= 0) s = s.slice(0, q)
  const slash = s.indexOf('/')
  const hp = slash >= 0 ? s.slice(0, slash) : s
  const db = slash >= 0 ? decode(s.slice(slash + 1)) : ''
  if (info != null) {
    const colon = info.indexOf(':')
    if (colon >= 0) addSecret(r, info.slice(colon + 1))
    const user = decode(colon >= 0 ? info.slice(0, colon) : info)
    if (USER_FROM_INFO_BAD.test(user)) return result({ error: 'UNSAFE', hadPassword: true })
    setIf(r.fields, 'username', user)
  }
  // MySQL'de ek sunucu alanı yok: çoklu sunucuda ilki alınır (MULTI_HOST notu hostPort'ta)
  const { host, port } = hostPort(hp, r.notes)
  if (!host) return result({ error: 'NO_HOST', hadPassword: r.hadPassword })
  r.fields.host = host
  setIf(r.fields, 'port', port)
  setIf(r.fields, 'database_name', db)
  const p = params(query, '&')
  if ('password' in p) { r.hadPassword = true; addSecret(r, p.password) }
  if (p.user && !r.fields.username) setIf(r.fields, 'username', decode(p.user))
  const mode = p.sslmode ?? p['ssl-mode']
  const ssl = mode != null ? mysqlSslModeOf(decode(mode), r.notes) : mysqlLegacySsl(p, r.notes)
  if (ssl) r.fields.ssl_mode = ssl
  return { ...r, ok: true, db_type: 'MYSQL', typeSource: 'explicit' }
}

/** MySQL Connector/NET / MySqlConnector anahtar=değer dizesi (`Server=…;Port=3306;Database=…;Uid=…;SslMode=…`). */
function parseMysqlKeyValue(p, server, r) {
  const { host, port } = hostPort(server, r.notes)
  if (!host) return result({ error: 'NO_HOST', hadPassword: r.hadPassword })
  r.fields.host = host
  setIf(r.fields, 'port', p.port ? portOf(p.port, r.notes) : port)
  setIf(r.fields, 'database_name', p.database ?? p.initialcatalog)
  setIf(r.fields, 'username', p.uid ?? p.userid ?? p.user ?? p.username)
  const mode = p.sslmode
  const ssl = mode != null ? mysqlSslModeOf(mode, r.notes) : undefined
  if (ssl) r.fields.ssl_mode = ssl
  return { ...r, ok: true, db_type: 'MYSQL', typeSource: 'explicit' }
}

// ── SQL Server ────────────────────────────────────────────────────────────────────────────────────────────────────

/** Ortak MSSQL özellikleri (JDBC / jTDS / ADO.NET) → alanlar. */
function applyMssqlProps(p, r) {
  if ('password' in p || 'pwd' in p) { r.hadPassword = true; addSecret(r, p.password); addSecret(r, p.pwd) }
  setIf(r.fields, 'database_name', p.databasename ?? p.database ?? p.initialcatalog)
  setIf(r.fields, 'username', p.user ?? p.username ?? p.userid ?? p.uid)
  if (p.instancename ?? p.instance) setIf(r.fields, 'mssql_instance', p.instancename ?? p.instance)
  if (p.encrypt != null) { const b = boolOf(p.encrypt, r.notes); if (b !== undefined) r.fields.mssql_encrypt = b }
  if (p.trustservercertificate != null) {
    const b = boolOf(p.trustservercertificate, r.notes)
    if (b !== undefined) r.fields.mssql_trust_server_certificate = b
  }
  // V-A: okuma amaçlı bağlantı (Always On okunabilir ikincil) ve çok alt ağlı yük devretme dinleyicisi
  const intent = String(p.applicationintent ?? '').trim().toLowerCase()
  if (intent === 'readonly') r.fields.mssql_read_only_intent = true
  else if (intent === 'readwrite') r.fields.mssql_read_only_intent = false
  if (p.multisubnetfailover != null) {
    const b = boolOf(p.multisubnetfailover, r.notes)
    if (b !== undefined) r.fields.mssql_multi_subnet_failover = b
  }
}

/**
 * Adlandırılmış örnek var ama ÖRNEĞİN KENDİ PORTU yok (2026-11-05 hata avı O2): sunucu sürücüye portu HER ZAMAN verir ve
 * sürücü port verildiğinde örnek adıyla yönlendirmez (SQL Browser sorulmaz) — formdaki varsayılan 1433 sessizce kalırsa izleme
 * VARSAYILAN örneğe bağlanır. Not düşülür ve `clearPort` işaretlenir: forma uygulanırken port varsayılandaysa boşaltılır
 * (kayıt boş portu alan hatasıyla durdurur — kullanıcı örneğin portunu yazar). jTDS'te örnek verilince URL portu yönlendirmede
 * kullanılmaz (Browser) — o port da örneğin portu sayılmaz.
 */
function markInstanceWithoutPort(r, { dropPort = false } = {}) {
  if (!r.fields.mssql_instance) return
  if (dropPort) delete r.fields.port
  if (r.fields.port != null) return
  r.clearPort = true
  r.notes.push({ code: 'INSTANCE_NEEDS_PORT' })
}

/** "h[\örnek][:p]" → alanlara. */
function applyMssqlServer(server, r, { sep = ':' } = {}) {
  let s = String(server || '').trim()
  if (startsI(s, 'tcp:')) s = s.slice(4)
  let instance = null
  const bs = s.indexOf('\\')
  if (bs > 0) {
    // "h\örnek:p" ya da "h\örnek,p"
    const after = s.slice(bs + 1)
    const cut = after.search(sep === ',' ? /,/ : /:/)
    instance = cut >= 0 ? after.slice(0, cut) : after
    s = s.slice(0, bs) + (cut >= 0 ? after.slice(cut) : '')
  }
  const { host, port } = hostPort(s, r.notes, { sep, multi: sep === ',' ? null : ',' })
  if (host) r.fields.host = host
  setIf(r.fields, 'port', port)
  if (instance && /^[A-Za-z0-9_$#-]{1,64}$/.test(instance)) r.fields.mssql_instance = instance
}

function parseMssqlJdbc(rest, r) {
  if (!rest.startsWith('//')) return result({ error: 'UNRECOGNIZED' })
  const s = rest.slice(2)
  const semi = s.indexOf(';')
  const server = semi >= 0 ? s.slice(0, semi) : s
  const p = params(semi >= 0 ? s.slice(semi + 1) : '', ';')
  applyMssqlServer(server || p.servername || '', r)
  if (!r.fields.host && p.servername) applyMssqlServer(p.servername, r)
  if (p.portnumber && r.fields.port == null) setIf(r.fields, 'port', portOf(p.portnumber, r.notes))
  applyMssqlProps(p, r)
  if (!r.fields.host) return result({ error: 'NO_HOST', hadPassword: r.hadPassword })
  markInstanceWithoutPort(r)
  return { ...r, ok: true, db_type: 'MSSQL', typeSource: 'explicit' }
}

function parseJtds(rest, r) {
  if (!rest.startsWith('//')) return result({ error: 'UNRECOGNIZED' })
  let s = rest.slice(2)
  const semi = s.indexOf(';')
  const p = params(semi >= 0 ? s.slice(semi + 1) : '', ';')
  if (semi >= 0) s = s.slice(0, semi)
  const slash = s.indexOf('/')
  if (slash >= 0) { setIf(r.fields, 'database_name', s.slice(slash + 1)); s = s.slice(0, slash) }
  applyMssqlServer(s, r)
  applyMssqlProps(p, r)
  if (!r.fields.host) return result({ error: 'NO_HOST', hadPassword: r.hadPassword })
  markInstanceWithoutPort(r, { dropPort: true })   // jTDS: örnek verilince URL portu kullanılmaz
  return { ...r, ok: true, db_type: 'MSSQL', typeSource: 'explicit' }
}

// ── Oracle ────────────────────────────────────────────────────────────────────────────────────────────────────────

/**
 * V-A: tanımdaki TÜM `(HOST=…)` adresleri, her biri kendinden sonraki ilk `(PORT=…)` ile (sonraki HOST'a kadar) — en çok
 * 1 + MAX_EXTRA_HOSTS + 1 adres okunur (fazlası yalnız "fazla var" bilgisidir). Doğrusal `indexOf` taraması.
 */
function oracleAddresses(s, up) {
  const out = []
  let at = up.indexOf('(HOST=')
  while (at >= 0 && out.length <= MAX_EXTRA_HOSTS + 1) {
    const from = at + 6
    const end = s.indexOf(')', from)
    if (end < 0) break
    const next = up.indexOf('(HOST=', end)
    const portAt = up.indexOf('(PORT=', end)
    let port = null
    if (portAt >= 0 && (next < 0 || portAt < next)) {
      const pe = s.indexOf(')', portAt + 6)
      if (pe > portAt + 6) port = s.slice(portAt + 6, pe)
    }
    out.push({ host: s.slice(from, end), port })
    at = next
  }
  return out
}

/**
 * "(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=h)(PORT=1521))(CONNECT_DATA=(SERVICE_NAME=s)))" → alanlar. İlk HOST / PORT
 * ana sunucudur; PROTOCOL ve SERVICE_NAME ya da SID okunur. V-A: birden çok ADDRESS (ADDRESS_LIST, FAILOVER) → servis adı
 * kipinde ve TCP'de kalanlar "Ek sunucular"a; SID ya da TCPS'te (sunucu ek sunucu kabul etmez) yalnız ilki + MULTI_HOST notu.
 */
function parseOracleDescriptor(desc, r) {
  const s = desc.replace(/\s+/g, '')
  const pick = (key) => {
    const at = s.toUpperCase().indexOf(`(${key}=`)
    if (at < 0) return null
    const from = at + key.length + 2
    const end = s.indexOf(')', from)
    return end > from ? s.slice(from, end) : null
  }
  const up = s.toUpperCase()
  const addresses = oracleAddresses(s, up)
  const host = hostOf(addresses[0]?.host ?? pick('HOST'))
  if (!host) return result({ error: 'NO_HOST', hadPassword: r.hadPassword })
  r.fields.host = host
  setIf(r.fields, 'port', portOf(addresses[0]?.port ?? pick('PORT'), r.notes))
  const proto = (pick('PROTOCOL') || '').toUpperCase()
  if (proto === 'TCPS') r.fields.oracle_tcps = true
  else if (proto === 'TCP') r.fields.oracle_tcps = false
  const service = pick('SERVICE_NAME')
  const sid = pick('SID')
  if (service) { r.fields.database_name = service; r.fields.oracle_mode = 'SERVICE' }
  else if (sid) { r.fields.database_name = sid; r.fields.oracle_mode = 'SID' }
  else r.notes.push({ code: 'DESCRIPTION_PARTIAL' })
  if (addresses.length > 1) {
    if (proto === 'TCPS' || !service) r.notes.push({ code: 'MULTI_HOST' })
    else {
      const list = addresses.slice(1).map((a) => (a.port != null ? `${a.host}:${a.port}` : a.host)).join(',')
      applyExtras(r, splitHostList(`${host},${list}`, []))
    }
  }
  return { ...r, ok: true, db_type: 'ORACLE', typeSource: 'explicit' }
}

/**
 * Oracle bağlantı hedefinin (`@`'den sonrası) başladığı yer: `@//`, `@(`, `@tcp(s)://` belirteçlerinin SONUNCUSU, yoksa son
 * `@`. Parolada `@` olabilir (`scott/p@ss@//h:1521/svc`) — ilk `@` parolanın ortasından keserdi (Y1).
 */
function oracleTargetAt(rest) {
  const lower = rest.toLowerCase()
  let best = -1
  for (const marker of ['@//', '@(', '@tcps://', '@tcp://']) best = Math.max(best, lower.lastIndexOf(marker))
  return best >= 0 ? best : rest.lastIndexOf('@')
}

function parseOracleThin(rest, r) {
  const at = oracleTargetAt(rest)
  if (at < 0) return result({ error: 'UNRECOGNIZED' })
  const cred = rest.slice(0, at)
  if (cred) {
    const slash = cred.indexOf('/')
    if (slash >= 0) addSecret(r, cred.slice(slash + 1))
    const user = slash >= 0 ? cred.slice(0, slash) : cred
    if (USER_FROM_INFO_BAD.test(user)) return result({ error: 'UNSAFE', hadPassword: true })
    setIf(r.fields, 'username', user)
  }
  let s = rest.slice(at + 1).trim()
  if (s.startsWith('(')) return parseOracleDescriptor(s, r)
  if (startsI(s, 'tcps://')) { r.fields.oracle_tcps = true; s = s.slice(7) }
  else if (startsI(s, 'tcp://')) { r.fields.oracle_tcps = false; s = s.slice(6) }
  else if (s.startsWith('//')) s = s.slice(2)
  const q = s.indexOf('?')
  if (q >= 0) s = s.slice(0, q)
  // "h:p/servis" · "h/servis" · "h:p:SID"
  const slash = s.indexOf('/')
  if (slash >= 0) {
    // EZConnect Plus "h1:1521,h2:1521/servis" (V-A): TCPS'te ek sunucu yok — yalnız ilki + MULTI_HOST notu
    const hostsText = s.slice(0, slash)
    const tcps = r.fields.oracle_tcps === true
    const list = tcps ? { ...hostPort(hostsText, r.notes), extras: [], partial: false } : splitHostList(hostsText, r.notes)
    if (!list.host) return result({ error: 'NO_HOST', hadPassword: r.hadPassword })
    r.fields.host = list.host
    setIf(r.fields, 'port', list.port)
    const service = s.slice(slash + 1).split(':')[0]
    if (service) { r.fields.database_name = service; r.fields.oracle_mode = 'SERVICE' }
    if (service) applyExtras(r, list)
    else if (list.extras.length) r.notes.push({ code: 'MULTI_HOST' })
  } else {
    const parts = s.split(':')
    const host = hostOf(parts[0])
    if (!host) return result({ error: 'NO_HOST', hadPassword: r.hadPassword })
    r.fields.host = host
    if (parts.length >= 2) setIf(r.fields, 'port', portOf(parts[1], r.notes))
    if (parts.length >= 3 && parts[2]) { r.fields.database_name = parts[2]; r.fields.oracle_mode = 'SID' }
  }
  return { ...r, ok: true, db_type: 'ORACLE', typeSource: 'explicit' }
}

// ── Anahtar=değer (ADO.NET / Npgsql / ODP.NET) ───────────────────────────────────────────────────────────────────────

function parseKeyValue(s, r) {
  const p = params(s, ';')
  if ('password' in p || 'pwd' in p) { r.hadPassword = true; addSecret(r, p.password); addSecret(r, p.pwd) }
  const server = p.server ?? p.datasource ?? p.address ?? p.addr ?? p.networkaddress
  if (p.host != null) {
    // Npgsql: Host=…;Port=…;Database=…;Username=…;SSL Mode=…
    const list = splitHostList(p.host, r.notes)
    if (!list.host) return result({ error: 'NO_HOST', hadPassword: r.hadPassword })
    r.fields.host = list.host
    setIf(r.fields, 'port', p.port ? portOf(p.port, r.notes) : list.port)
    applyExtras(r, list)
    setIf(r.fields, 'database_name', p.database)
    setIf(r.fields, 'username', p.username ?? p.userid ?? p.user ?? p.uid)
    const ssl = sslModeOf(p.sslmode, r.notes)
    if (ssl) r.fields.ssl_mode = ssl
    const targetType = p.targetsessionattributes ?? p.targetservertype
    if (targetType != null) setIf(r.fields, 'pg_target_server_type', pgTargetOf(targetType, r.notes))
    return { ...r, ok: true, db_type: 'POSTGRESQL', typeSource: 'explicit' }
  }
  if (server == null) return result({ error: 'UNRECOGNIZED', hadPassword: r.hadPassword })
  const sv = server.trim()
  // V-B: ayrı "Port=3306" anahtarı MySQL Connector/NET biçimidir (SQL Server ADO.NET portu "Server=h,1433" diye yazar)
  if (String(p.port ?? '').trim() === String(DEFAULT_PORT.MYSQL) && !sv.startsWith('(') && !sv.includes('\\')) {
    return parseMysqlKeyValue(p, sv, r)
  }
  if (sv.startsWith('(') || (sv.includes('/') && !sv.includes('\\') && !sv.includes(','))) {
    // ODP.NET: Data Source=h:p/servis ya da (DESCRIPTION=…)
    const res = sv.startsWith('(') ? parseOracleDescriptor(sv, r) : parseOracleThin(`@//${sv}`, r)
    if (res.ok) setIf(res.fields, 'username', p.userid ?? p.user ?? p.uid)
    return res
  }
  applyMssqlServer(server, r, { sep: ',' })
  applyMssqlProps(p, r)
  if (!r.fields.host) return result({ error: 'NO_HOST', hadPassword: r.hadPassword })
  markInstanceWithoutPort(r)
  return { ...r, ok: true, db_type: 'MSSQL', typeSource: 'explicit' }
}

// ── Türsüz: h:p/db ──────────────────────────────────────────────────────────────────────────────────────────────────

/** Kimlik bilgisiz dizede kullanıcı adı olabilecek metin (EZConnect / `kullanıcı@sunucu` biçimleri). */
const BARE_USER_OK = /^[A-Za-z0-9_.$#\\-]{1,128}$/

/**
 * Türsüz dize: `h:p/db` · `h:p` · `h/db`, ayrıca kimlik bilgili biçimler (Y1):
 *   • Oracle EZConnect / sqlplus `kullanıcı/parola@h[:p][/servis]` → tür ORACLE (açık), kullanıcı alınır, parola ALINMAZ;
 *   • `kullanıcı:parola@h[:p][/db]` ve `kullanıcı@h[:p][/db]` → kullanıcı alınır, tür porttan önerilir.
 * Ayrım SON `@`'ye göredir (parolada `@ / : # ?` ve boşluk olabilir); kullanıcı adı sade değilse dize reddedilir.
 */
function parseBare(s, r) {
  let rest = s
  let user = null
  let oracle = false
  const at = rest.lastIndexOf('@')
  if (at >= 0) {
    const cred = rest.slice(0, at)
    rest = rest.slice(at + 1)
    const slash = cred.indexOf('/')
    const colon = cred.indexOf(':')
    if (slash >= 0 && (colon < 0 || slash < colon)) {
      user = cred.slice(0, slash)
      addSecret(r, cred.slice(slash + 1))
      oracle = true
    } else if (colon >= 0) {
      user = cred.slice(0, colon)
      addSecret(r, cred.slice(colon + 1))
    } else user = cred
    if (!BARE_USER_OK.test(user)) return result({ error: r.hadPassword ? 'UNSAFE' : 'UNRECOGNIZED', hadPassword: r.hadPassword })
    if (oracle && rest.startsWith('//')) rest = rest.slice(2)
  }
  let db = ''
  const q = rest.indexOf('?')
  if (q >= 0) rest = rest.slice(0, q)
  const slash = rest.indexOf('/')
  if (slash >= 0) { db = rest.slice(slash + 1); rest = rest.slice(0, slash) }
  if (rest.includes('@') || /\s/.test(rest)) return result({ error: 'UNRECOGNIZED', hadPassword: r.hadPassword })
  const { host, port } = hostPort(rest, r.notes)
  if (!host) return result({ error: r.hadPassword ? 'UNSAFE' : 'UNRECOGNIZED', hadPassword: r.hadPassword })
  r.fields.host = host
  setIf(r.fields, 'port', port)
  setIf(r.fields, 'username', user)
  if (oracle) {
    if (db) { r.fields.database_name = db; r.fields.oracle_mode = 'SERVICE' }
    return { ...r, ok: true, db_type: 'ORACLE', typeSource: 'explicit' }
  }
  setIf(r.fields, 'database_name', db)
  const hinted = port != null ? PORT_TYPE[port] : null
  return { ...r, ok: true, db_type: hinted || null, typeSource: hinted ? 'port' : null }
}

/** Ayrıştırma başarısızken bile dizede parola var mı (uyarı + kutuyu temizleme için; sınırlı girdi). */
export function containsPassword(text) {
  const s = String(text || '').slice(0, MAX_CONN_STRING)
  if (/(^|[;?&\s])(password|pwd)\s*=/i.test(s)) return true
  if (/\/\/[^/@\s:]+:[^@\s]*@/.test(s)) return true
  if (/thin:[^@/\s]+\/[^@\s]+@/i.test(s)) return true
  // EZConnect / sqlplus `kullanıcı/parola@…` ve `kullanıcı:parola@…` (dizenin başında; şemalı dizede değil — `jdbc:…:@//`
  // parolasız Oracle dizesi yanlışlıkla "parola var" sayılmasın)
  if (startsI(s, 'jdbc:') || s.includes('://')) return false
  return /^[^/:@\s]+[/:][^@]*@/.test(s)
}

/** Parolanın alanlara / notlara sızdığını yakalayan güvenlik ağı için iğneler: parolanın kendisi ve ≥ 4 karakterlik parçaları. */
const SECRET_SPLIT = /[@/?:;#&=%\\\s"',]+/
function secretNeedles(secrets) {
  const out = new Set()
  for (const raw of secrets || []) {
    for (const sec of [raw, decode(raw)]) {
      if (sec.length >= 3) out.add(sec)
      for (const part of sec.split(SECRET_SPLIT)) if (part.length >= 4) out.add(part)
    }
  }
  return out
}

/**
 * Başarılı ayrıştırmanın son denetimi (Y1 güvenlik ağı): bir alan ya da not değeri parolayı ya da parolanın bir parçasını
 * içeriyorsa, ya da veritabanı / kullanıcı / örnek alanında `@` gibi kimlik bilgisi kalıntısı varsa sonuç KULLANILMAZ.
 */
function leaksCredential(out, secrets) {
  const f = out.fields || {}
  if (typeof f.database_name === 'string' && /[@]/.test(f.database_name)) return true
  if (typeof f.mssql_instance === 'string' && /[@/:]/.test(f.mssql_instance)) return true
  if (typeof f.username === 'string' && /[/:;]/.test(f.username)) return true
  if (typeof f.extra_hosts === 'string' && /[@/;]/.test(f.extra_hosts)) return true
  const values = [
    ...Object.values(f).filter((v) => typeof v === 'string'),
    ...(out.notes || []).map((n) => n?.value).filter((v) => typeof v === 'string' && v),
  ]
  if (!values.length) return false
  const needles = secretNeedles(secrets)
  for (const v of values) for (const nd of needles) if (v.includes(nd)) return true
  return false
}

/**
 * Bağlantı dizesi → `{ ok, error, db_type, typeSource ('explicit' | 'port' | null), fields, hadPassword, notes }`.
 * `fields` yalnız dizede bulunan alanları taşır; parola ASLA `fields`'e girmez.
 */
export function parseConnectionString(raw) {
  const text = String(raw ?? '')
  if (text.length > MAX_CONN_STRING) return result({ error: 'TOO_LONG', hadPassword: containsPassword(text) })
  const s = stripQuotes(text.replace(/[\r\n\t]+/g, ' ').trim())
  if (!s) return result({ error: 'EMPTY' })
  const r = result()
  const secrets = []
  r.secrets = secrets
  let out
  if (startsI(s, 'jdbc:postgresql:')) out = parsePgUrl(s.slice(16), r)
  else if (startsI(s, 'postgresql://')) out = parsePgUrl(s.slice(11), r)
  else if (startsI(s, 'postgres://')) out = parsePgUrl(s.slice(9), r)
  else if (startsI(s, 'jdbc:sqlserver:')) out = parseMssqlJdbc(s.slice(15), r)
  else if (startsI(s, 'jdbc:jtds:sqlserver:')) out = parseJtds(s.slice(20), r)
  else if (startsI(s, 'jdbc:oracle:thin:')) out = parseOracleThin(s.slice(17), r)
  else if (startsI(s, 'jdbc:mysql:')) out = parseMysqlUrl(s.slice(11), r)
  else if (startsI(s, 'jdbc:mariadb:')) out = parseMysqlUrl(s.slice(13), r)
  else if (startsI(s, 'mysql://')) out = parseMysqlUrl(s.slice(6), r)
  else if (startsI(s, 'mariadb://')) out = parseMysqlUrl(s.slice(8), r)
  // Tanınmayan şema (mysqlx://, jdbc:db2: …) — sunucu adı gibi okunup çöp doldurmasın
  else if (startsI(s, 'jdbc:') || s.includes('://')) out = result({ error: 'UNRECOGNIZED' })
  else if (s.includes('=') && (s.includes(';') || /^[A-Za-z ]+=/.test(s))) out = parseKeyValue(s, r)
  else out = parseBare(s, r)
  // Parola izi ayrıştırma BAŞARILI olsa da sorulur (uyarı + kutunun temizlenmesi) — Y1
  if (!out.hadPassword && containsPassword(s)) out = { ...out, hadPassword: true }
  // Güvenlik ağı: parola (ya da parçası) bir alana / nota sızdıysa sonuç hiç kullanılmaz
  if (out.ok && leaksCredential(out, secrets)) out = result({ error: 'UNSAFE', hadPassword: true })
  // Parola metni sonuçta TAŞINMAZ (çağıranın durumuna / belleğine girmesin)
  const clean = { ...out }
  delete clean.secrets
  return clean
}

/** Alanın hangi türe ait olduğu — türü tutmayan alan uygulanmaz. */
const FIELD_TYPE = {
  ssl_mode: ['POSTGRESQL', 'MYSQL'], mssql_instance: 'MSSQL', mssql_encrypt: 'MSSQL', mssql_trust_server_certificate: 'MSSQL',
  oracle_mode: 'ORACLE', oracle_tcps: 'ORACLE', pg_target_server_type: 'POSTGRESQL', mssql_read_only_intent: 'MSSQL',
  mssql_multi_subnet_failover: 'MSSQL', extra_hosts: ['POSTGRESQL', 'ORACLE'],
}
const fieldFitsType = (key, type) => {
  const ft = FIELD_TYPE[key]
  return !ft || (Array.isArray(ft) ? ft.includes(type) : ft === type)
}

/**
 * Ayrıştırma sonucunu forma uygular → `{ form, filled: [alan], typeChanged, suggestType }`.
 * Açık türlü dize (JDBC / URI / anahtar=değer) formun türünü değiştirir (port varsayılansa yeni türün varsayılanına
 * geçer); türsüz dizede porttan çıkan tür yalnız ÖNERİLİR (`suggestType`). Parola, `password_set` ve `password_clear`
 * hiçbir koşulda değişmez.
 */
export function applyConnectionString(form, parsed) {
  if (!parsed?.ok) return { form, filled: [], typeChanged: false, suggestType: null }
  let next = form
  const filled = []
  let typeChanged = false
  let suggestType = null
  if (parsed.db_type && parsed.db_type !== form.db_type) {
    if (parsed.typeSource === 'explicit') { next = changeDbType(next, parsed.db_type); typeChanged = true; filled.push('db_type') }
    else suggestType = parsed.db_type
  }
  const type = next.db_type
  const f = parsed.fields || {}
  if (type === 'ORACLE' && typeof f.oracle_tcps === 'boolean' && !!next.oracle_tcps !== f.oracle_tcps) {
    next = setOracleTcps(next, f.oracle_tcps)
    filled.push('oracle_tcps')
  }
  const patch = {}
  for (const key of FILLABLE) {
    if (key === 'db_type' || key === 'oracle_tcps' || !(key in f)) continue
    if (!fieldFitsType(key, type)) continue
    // TLS kipi türün kip listesinde olmalı (PostgreSQL `require` MySQL formuna, MySQL `trust` PostgreSQL formuna yazılmaz)
    if (key === 'ssl_mode' && !sslModesOf(type).includes(f[key])) continue
    const v = key === 'port' ? String(f.port) : f[key]
    patch[key] = v
    filled.push(key)
  }
  // Açık türlü dizede port yoksa ve tür değişmediyse port olduğu gibi kalır (changeDbType varsayılanı zaten taşır)
  // O2: adlandırılmış örnek portsuz geldi — varsayılan port (örneği değil varsayılan örneği hedefler) BOŞALTILIR; kayıt boş
  // portu alan hatasıyla durdurur. Elle yazılmış (varsayılan olmayan) port korunur; not yine uyarır.
  if (parsed.clearPort && type === 'MSSQL' && !('port' in patch)) {
    const current = String(next.port ?? '').trim()
    if (!current || current === String(DEFAULT_PORT.MSSQL)) patch.port = ''
  }
  // V-A: ek sunucusuz yeni hedef yapıştırıldı — eski sunucunun ek sunucuları yeni ana sunucuya ait değil, boşaltılır
  if ('host' in patch && !('extra_hosts' in patch) && fieldFitsType('extra_hosts', type) && String(next.extra_hosts ?? '').trim()) {
    patch.extra_hosts = ''
    filled.push('extra_hosts')
  }
  next = { ...next, ...patch }
  const order = (k) => FILLABLE.indexOf(k)
  return { form: next, filled: [...new Set(filled)].sort((a, b) => order(a) - order(b)), typeChanged, suggestType }
}

/** Önerilen türü uygular (porttan tahmin) — port varsayılansa yeni türün varsayılanına geçer. */
export function applySuggestedType(form, type) {
  return DEFAULT_PORT[type] ? changeDbType(form, type) : form
}
